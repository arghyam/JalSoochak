# Anomaly Flows

This document describes how anomalies are created, persisted, deduplicated, and exposed in JalSoochak V2. It also explains when anomaly creation leads to downstream escalation records.

---

## Purpose

Anomalies represent abnormal telemetry or reporting situations that require attention. They are generated automatically during reading ingestion, water-supply validation, and scheduled missed-submission processing.

At a high level, anomalies are used to:

- detect bad or suspicious meter-reading submissions
- detect supply and no-submission issues
- persist the issue for tenant-level operational tracking
- publish the issue into analytics for dashboards and reports
- optionally create escalation records for specific anomaly types

---

## Architecture Overview

```text
telemetry-service / tenant-service
          |
   anomaly detected
          |
          +-----------------------------+
          |                             |
 tenant schema anomaly_table      Kafka event / analytics ingest
          |                             |
          |                     analytics-service
          |                             |
          +---- operational record      +---- analytics_schema.fact_anomaly_table
                                        +---- optional fact_escalation_table row
```

There are two main anomaly creation paths:

- `telemetry-service` creates anomalies during reading and issue-report processing
- `tenant-service` creates no-submission anomalies during scheduled escalation checks

---

## Anomaly Types

The current anomaly type constants in `telemetry-service` are:

- `1` - `UNREADABLE_IMAGE`
- `2` - `MANUAL_OVERRIDE`
- `3` - `CONSECUTIVE_OVERRIDE_5_DAYS`
- `4` - `DUPLICATE_IMAGE_SUBMISSION`
- `5` - `READING_LESS_THAN_PREVIOUS`
- `6` - `NO_WATER_SUPPLY`
- `7` - `LOW_WATER_SUPPLY`
- `8` - `OVER_WATER_SUPPLY`
- `9` - `NO_SUBMISSION`
- `10` - `IMPLAUSIBLE_WATER_SUPPLY`
- `11` - `LOCATION_MISMATCH`
- `12` - `NO_METER_DETECTED` (the OCR provider found no meter in the photo; the submission is rejected with `NO_METER_DETECTED`)

Source: `telemetry-service` `AnomalyConstants`.

`10` is distinct from `8`: `OVER_WATER_SUPPLY` means "above the tenant's configured tolerance over
the norm", while `IMPLAUSIBLE_WATER_SUPPLY` means "more than this scheme's connected population could
physically consume". Its wire-facing rejection code is the deliberately vaguer `ABNORMAL_READING`,
which discloses no threshold.

A type-10 anomaly does not by itself mean the day is missing from analytics — that depends on which
of three situations produced it, and the anomaly's `reason` text says which:

- **A quarantined submission.** The reading is stored but **withheld from the warehouse**, so the
  scheme shows as non-reporting and the operator as absent for that day.
- **A correction refused over an already-published reading** (runbook case B). Nothing is written and
  the published value stands, so the day *is* counted. The anomaly records the refused attempt only.
- **A correction refused over a quarantined reading** (runbook case C). The day is still missing, for
  the same reason the original submission was withheld.

See [implausible-water-supply-runbook.md](implausible-water-supply-runbook.md) §5 before treating
such a gap as a pipeline fault, or a type-10 anomaly as evidence of one.

`11` is the only type that does **not** reject or withhold the reading. It records that a submission
was made farther from the scheme than the configured `LOCATION_AFFINITY_THRESHOLD` metres; the
reading itself is stored and counted normally. On the WhatsApp path the operator saw a warning and
chose to proceed, and on the state-IT reading API there is no interactive step at all. See
[location-affinity-check.md](location-affinity-check.md).

---

## 1. Reading-Time Anomalies

### Trigger

Reading-time anomalies are created in `BfmReadingService` while processing BFM/manual meter readings.

### Typical cases

#### Unreadable image

If OCR cannot extract a valid meter reading from the uploaded image:

- a tenant anomaly row is created for `UNREADABLE_IMAGE`
- an `ANOMALY_RECORDED` event is published
- the reading request returns a rejected response to the flow

An ELM photo the OCR provider asks to retake is also type 1, with its own reason text:

- the wrong screen, kVAh included: `Wrong screen. The meter was not showing its total kWh reading.`
  (rejected with `WRONG_METER_SCREEN`)
- no kWh label in view: `Unreadable image. The kWh label was not visible in the photo.` (rejected with
  `UNREADABLE_IMAGE`)

Mapping from the provider's answers: `docs/elm-pdu-reading-channels.md` §4.3.

#### Reading less than previous confirmed reading

A BFM or ELM meter's running total only stays level or rises until the meter is replaced, so a lower
reading is a misread or mistyped one. `ReadingBelowPreviousGuard` decides what happens to it, by the
tenant's mode:

| Mode | Lower reading |
| --- | --- |
| `OFF` (default) | Accepted unchecked. No baseline is read. |
| `AUDIT` | Accepted, then logged (WARN `reading_below_previous_would_reject`) and counted. No anomaly is recorded, so dashboards don't move. |
| `ENFORCE` | Rejected; nothing is stored. A `READING_LESS_THAN_PREVIOUS` anomaly is written with no `flow_reading_id`, `ANOMALY_RECORDED` is published with a fresh correlation id, and WARN `reading_below_previous_rejected` is logged. |

The anomaly's `reason` says what was refused. A submission's is `Submitted reading is less than previous
confirmed reading.`, which the continuous-schemes count and list treat as a reported day (it is matched
on that exact text in analytics' `SchemeRegularityRepository`). A correction (`whatsapp_update_previous`,
`api_correction`) gets `Correction rejected: less than previous confirmed reading. The stored reading is
unchanged.`, which doesn't count: the stored reading stands, and a correction is not a submission.

**Configuration.** The mode is the tenant's `TENANT_READING_BELOW_PREVIOUS_CHECK`, else the system's
`READING_BELOW_PREVIOUS_CHECK` (tenant 0), else `OFF`. Both take `{"value":"AUDIT"}` and are written
through `PUT /api/v1/tenants/{id}/config` and `PUT /api/v1/system/config` (Super User); tenant-service
refuses an unknown mode. A change is not a cutover: each telemetry replica caches the config for up to
`telemetry.cache.tenant-config.ttl-ms` (2 min) and judges readings by the old mode until then.
`TENANT_CONFIG_UPDATED` clears the cache only on the one replica that consumes it (replicas share a
consumer group), so allow the full TTL after a tenant or system change before relying on the new mode.
A stored value telemetry can't read means `OFF`, logged at WARN, and never falls back to the system's.

**Baseline.** The latest confirmed, non-quarantined, non-zero reading on the same scheme, channel and
register, strictly before the reading's day. An equal reading always passes. A correction is never
judged against the row it replaces, and the register is the one the value will be stored on. The day
is the one the value is stored on too: a typed reading written over a pending meter-change row keeps
that row's `reading_date`, which can be before today.

**Paths checked** (the metric's `path` tag):

| `path` | Entry point | Reply under `ENFORCE` |
| --- | --- | --- |
| `whatsapp_photo` | WhatsApp meter photo, after rollover resolution | Both values, in the operator's language where translated |
| `whatsapp_typed` | WhatsApp typed reading (`/manual-reading`) | Both values, in the operator's language where translated |
| `whatsapp_update_previous` | Operator's correction of their own earlier reading (`/update-previous-reading`) | Both values, in the operator's language where translated |
| `api_submission` | Partner API `POST /api/v1/telemetry/readings` | HTTP 400, `error_code` `READING_BELOW_PREVIOUS` |
| `api_correction` | Partner API `PUT /api/v1/telemetry/readings`, after the unit checks | HTTP 400, `error_code` `READING_BELOW_PREVIOUS` |

Only a WhatsApp operator is told the submitted and previous values (in `message` and
`lastConfirmedReading`). A partner API response carries neither; otherwise an API key could read any
scheme's last reading by submitting a tiny number. The WhatsApp reply has English, Hindi and Punjabi
text; Assamese falls back to English.

**Not checked:**

- PDU, IOT and MAN readings, which are not running totals
- a meter-replacement reading, or a reading whose baseline predates a meter replacement recorded by the
  end of its day, since that baseline is the old meter's
- officer corrections (`/staff`), quarantine release, backfill and reset: these are how a bad baseline
  gets fixed

Lenient-ingestion readings (`ingestion_source` other than NORMAL; see
[lenient-ingestion-missing-scheme-operator.md](lenient-ingestion-missing-scheme-operator.md)) are checked
like any other, on POST, PUT and the WhatsApp correction: otherwise a partner could get a lower reading in
by leaving out the phone. Any stored row can be the baseline, whatever its `ingestion_source`, so a
too-high lenient reading blocks the scheme's later readings until an officer corrects it.

Known gap: a meter change the operator reported but never sent a reading for stores their localized
reason, not `METER_REPLACED`, so it isn't detected and the old meter stays the baseline.

Known gap: the partner API can't report a meter replacement. `POST /readings` never marks a reading as
one, and only the WhatsApp meter-change flow writes `METER_REPLACED`. Under `ENFORCE`, a new meter's
first lower reading on a scheme with no WhatsApp meter change is refused, and so is every later one,
because the old meter's total stays the baseline. Until there is an API or officer way to record a
replacement, the only way in is to switch the tenant to `AUDIT` until the new meter has a reading from an
earlier day on every register it reports, since each register has its own baseline (an ELM's kWh and
kVAh). A reading on the same day, or on a register without one yet, is still judged against the old
meter's total. A later correction of such a reading needs `AUDIT` again, since it is judged on the
reading's own day.

**Metric.** Counter `reading_below_previous` (`reading_below_previous_total` on `/actuator/prometheus`),
tagged `mode`, `channel`, `path` and `outcome`: `accepted`, `no_baseline`, `skipped`, `would_reject`
(AUDIT) or `rejected` (ENFORCE). Nothing is counted under `OFF` or on a channel that isn't checked.

**Rollout.** Deploy tenant-service, then telemetry-service; with neither key set, nothing changes. Run a
tenant on `AUDIT` for about a week and review its `would_reject` lines, which name the scheme, operator
and both values. Correct each too-high earlier reading, then switch to `ENFORCE`. Roll back by writing
`OFF`. Fixing old values doesn't cover future meter replacements, so keep a tenant whose schemes report
only through the partner API on `AUDIT` (see the known gap above).

#### Duplicate image submission

If the extracted reading matches the previous confirmed reading and came from an image submission:

- a tenant anomaly row is created for `DUPLICATE_IMAGE_SUBMISSION`
- an `ANOMALY_RECORDED` event is published
- the reading is rejected

#### Low water supply

If the submitted reading is below the configured minimum threshold derived from tenant configs such as `WATER_NORM` and water-supply threshold settings:

- a tenant anomaly row is created for `LOW_WATER_SUPPLY`
- an `ANOMALY_RECORDED` event is published
- the reading is rejected

### Persistence at tenant level

`telemetry-service` writes a tenant operational anomaly row into:

- `<tenant_schema>.anomaly_table`

The row carries the same structured detail as the `ANOMALY_RECORDED` event published beside it,
so the tenant row and the `analytics_schema` row agree on what happened:

- `user_id`
- `scheme_id`
- `type`
- `reason`
- `status`
- `created_at`
- `ai_reading`
- `ai_confidence_percentage`
- `overridden_reading`
- `retries`
- `previous_reading`
- `previous_reading_date`
- `consecutive_days_overridden`

The structured columns are written only when the flow has a value for them and the tenant schema
has the column — a schema that predates V8 still takes the insert, under whichever of `reason` or
`detail` it has. `correlation_id` has no tenant column, and the tenant `uuid` is database-generated
rather than derived from the event's, so the two rows are matched on
`(user_id, scheme_id, type, created_at)` rather than by key.

`consecutive_days_overridden` counts an override run and is filled only by the
`CONSECUTIVE_OVERRIDE_5_DAYS` anomaly. It is not the event's `consecutive_days_missed`, which is a
different metric and has no tenant column.

---

## 2. Operator-Reported Supply / No-Submission Anomalies

### Trigger

During the WhatsApp chatbot's issue-report and meter workflow flows, the operator can report issues such as no water supply or no submission reasons.

These issues eventually produce anomaly or water-quantity side effects depending on the selected workflow branch and downstream processing.

### Typical cases

- `NO_WATER_SUPPLY`
- `NO_SUBMISSION`

These cases are important because they are not only operational anomaly signals, but can also feed escalation-style reporting in analytics.

---

## 3. Scheduled No-Submission Anomalies

### Trigger

`tenant-service` runs a scheduled escalation job per tenant using `EscalationSchedulerService`.

This job:

- loads tenant escalation config
- finds operators who have missed submissions for the configured number of days
- classifies them into level 1 or level 2 severity
- groups them by officer
- creates downstream escalation events

### Anomaly side effect

While processing each missed-submission operator, analytics ingestion creates an anomaly row representing the no-submission condition.

Typical anomaly reason values are:

- `No submission — operator has never uploaded a reading`
- `No submission for <N> consecutive days`

This means missed-submission operational escalations also become anomaly records in analytics.

---

## 4. Deduplication Behavior

Anomaly creation is not always naive append-only behavior.

### Same-day deduplication in telemetry-service

For certain image-related anomalies, `telemetry-service` first checks whether the same anomaly type already exists for the same user and scheme on the current date.

If one already exists:

- it updates or "touches" the latest anomaly row for today instead of creating endless duplicates
- it can still publish the anomaly event with updated retry information

This is used to avoid duplicate same-day unreadable-image style noise.

### UUID-based deduplication in analytics

When `analytics-service` ingests an `ANOMALY_RECORDED` event:

- it uses the anomaly `uuid` as the deduplication key
- if the UUID already exists, it updates the timestamp instead of inserting another row

This makes the analytics anomaly pipeline idempotent across retries or duplicate Kafka deliveries.

---

## 5. Kafka / Analytics Ingestion

### Event publishing

`telemetry-service` publishes anomaly events through `TelemetryEventPublisher.publishAnomalyRecorded(...)`.

The event type is:

- `ANOMALY_RECORDED`

Typical event payload fields include:

- `tenantId`
- `type`
- `userId`
- `schemeId`
- `aiReading`
- `aiConfidencePercentage`
- `overriddenReading`
- `retries`
- `previousReading`
- `previousReadingDate`
- `consecutiveDaysMissed`
- `reason`
- `status`
- `correlationId`
- `uuid`

### Analytics ingestion

`analytics-service` consumes `ANOMALY_RECORDED` from `telemetry-service-topic` and writes a row to:

- `analytics_schema.fact_anomaly_table`

This is the analytics-facing anomaly store used by reporting and list APIs.

Stored fields include:

- `uuid`
- `tenant_id`
- `scheme_id`
- `user_id`
- `type`
- `reason`
- `status`
- `correlation_id`
- `ai_reading`
- `ai_confidence_percentage`
- `overridden_reading`
- `previous_reading`
- `previous_reading_date`
- `consecutive_days_missed`
- `created_at`
- `updated_at`

---

## 6. Relationship Between Anomalies and Escalations

Not every anomaly becomes an escalation.

### Anomalies that remain anomalies only

Examples:

- unreadable image
- duplicate image submission
- reading less than previous

These are persisted and reported as anomalies, but they do not automatically create officer-facing escalation cases.

### Anomalies that also create escalation facts

For water-related anomaly types, analytics ingestion also creates a row in:

- `analytics_schema.fact_escalation_table`

This currently applies to water anomaly categories such as:

- `NO_WATER_SUPPLY`
- `LOW_WATER_SUPPLY`
- `OVER_WATER_SUPPLY`
- `NO_SUBMISSION` in the scheduled escalation path

This allows anomaly-driven operational issues to also appear in escalation analytics.

---

## 7. Lifecycle

The anomaly lifecycle is:

- an abnormal condition is detected
- the anomaly is persisted in the tenant operational schema and/or analytics schema
- an anomaly event is published for analytics ingestion when applicable
- repeated occurrences may be deduplicated or timestamp-touched
- the anomaly remains in the status model until acted on

The analytics status model currently exposes:

- `0` - `Unresolved`
- `1` - `In-Progress`
- `2` - `Resolved`

The data model includes fields such as:

- `status`
- `remarks`
- `resolved_by`
- `resolved_at`

This means the system is designed to support a full operational lifecycle, even where some update flows are lighter than the escalation status-update path.

---

## 8. Key Tables

### Tenant operational tables

- `<tenant_schema>.anomaly_table`
- `<tenant_schema>.flow_reading_table`

### Analytics tables

- `analytics_schema.fact_anomaly_table`
- `analytics_schema.fact_escalation_table`
- `analytics_schema.fact_meter_reading_table`
- `analytics_schema.fact_water_quantity_table`

---

## 9. Main Services Involved

### telemetry-service

- `BfmReadingService`
- `TelemetryEventPublisher`
- `TelemetryTenantRepository`
- `AnomalyConstants`

### tenant-service

- `EscalationSchedulerService`
- `NudgeRepository`

### analytics-service

- `AnalyticsKafkaConsumer`
- `FactServiceImpl`
- `AnomalyRepository`
- `FactEscalationRepository`

---

## 10. Summary

Anomalies in JalSoochak are system-detected operational exceptions created during reading ingestion, supply validation, and scheduled missed-submission checks. They are first captured as operational records, then ingested into analytics for reporting. Some anomaly types stay purely as anomalies, while water- and submission-related anomaly types can also generate escalation facts. The pipeline includes deduplication and status tracking so anomalies can be managed as ongoing operational cases rather than just raw error logs.
