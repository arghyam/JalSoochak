# Notification Flows

This document covers the six WhatsApp notification pipelines in JalSoochak V2: nudges, escalations, welcome messages, login OTPs, daily situation reports, and weekly situation reports.

> the daily report goes to **Section Officers only**, covers **today 00:00 up to the cron time**
> (default 16:00 IST), and the weekly report goes to **both SOs and SDOs** on the tenant's configured
> weekly cron (default Monday 09:00 IST) covering the last complete week beginning on the tenant's
> configured `weekStartDay` (default Monday, i.e. the previous full Mon–Sun week). Both land in their own storage buckets
> (`daily-water-reports`, `weekly-water-reports`) under role and period folders. All six flows share the same Kafka transport layer — events are published to `common-topic` and consumed by `message-service`, which routes them to the WhatsApp provider's API.

---

## Architecture Overview

```text
tenant-service          user-service           (external / telemetry)
      |                       |                         |
  [cron jobs]           [bulk upload]             [OTP trigger]
      |                       |                         |
      +----------+------------+-------------------------+
                 |
          Kafka: common-topic
                 |
          message-service
          NotificationEventRouter
                 |
   WhatsAppChannel / WhatsAppSender (port)
                 |
     GlificWhatsAppSender (adapter)
                 |
     GlificGraphQLClient (WebClient)
                 |
     WhatsApp provider API (GraphQL)
                 |
           WhatsApp (operator/officer)
```

**Provider authentication** (`GlificAuthService`) logs in on service startup via `POST /api/v1/session`, stores an `access_token` and `renewal_token`, and auto-refreshes on 401 responses. The `GlificGraphQLClient` enforces a minimum interval between requests (`whatsapp.request-interval-ms`, default 500 ms) and retries up to three times on 429 rate-limit responses using exponential back-off (5 s → 10 s → 20 s with ±1 s jitter).

---

## 1. Nudges

### Purpose

Sends a WhatsApp nudge to every pump operator who has not submitted a flow reading for the current day. The message arrives as an interactive chatbot flow with clickable buttons rather than a plain text HSM.

### Trigger

`NotificationJobScheduler` ticks once a minute in the **Asia/Kolkata** timezone on every tenant-service pod. Each tick re-reads the nudge hour and minute (`PUMP_OPERATOR_REMINDER_NUDGE_TIME` in `common_schema.tenant_config_master_table`) for every tenant except INACTIVE, SUSPENDED, ARCHIVED and REGISTERED ones. A missing row or an out-of-range value falls back to the application default (18:00 IST).

- **Due window.** The job is due from its slot on today's IST date until the slot plus `notification-scheduler.grace` (default 15 minutes), which covers a restart or a rolling deploy. A slot missed by more than the grace is skipped for the day.
- **Once per period.** A due job is claimed with an `INSERT … ON CONFLICT DO NOTHING` into `common_schema.scheduled_job_run_table`, keyed on job type, tenant and period (the IST date). Only the pod whose insert lands runs the job, and it records `SUCCEEDED` or `FAILED` on the row. A failed run, or one left `RUNNING` by a pod that died, is not retried.
- **Lost publishes.** An event Kafka doesn't accept doesn't fail the run, which is still recorded `SUCCEEDED`. The event is logged at ERROR (`[Kafka] Publish to topic [common-topic] failed`, without its payload) and counted by `spring_kafka_template_seconds_count{result="failure", topic="common-topic"}`; alert on that. With the broker unreachable, a publish holds the job's thread for at most 5 seconds (`max.block.ms`) and is reported failed within 30 more (`delivery.timeout.ms`).
- **Config changes** reach every pod within a minute, without a restart. A failed config read skips the job for that tick without claiming it; the next tick in the window retries.
- **Kill switch.** `NOTIFICATION_SCHEDULER_ENABLED=false` stops all four scheduled jobs (nudge, escalation, daily and weekly report) on that pod.

### tenant-service: NudgeSchedulerService

`processNudgesForTenant(schema, tenantId, runDate)` is called by the scheduler with the slot's IST date.

**Database query** (`NudgeRepository.streamUsersWithNoUploadToday`):

```sql
SELECT u.id, u.title, u.phone_number, u.language_id,
       u.whatsapp_connection_id, usm.scheme_id
FROM <schema>.user_scheme_mapping_table usm
JOIN <schema>.user_table u ON u.id = usm.user_id
JOIN common_schema.user_type_master_table ut ON ut.id = u.user_type
LEFT JOIN <schema>.flow_reading_table fr
    ON fr.scheme_id = usm.scheme_id
    AND fr.created_by = u.id
    AND fr.reading_date = <today>
WHERE usm.status = 1
  AND UPPER(ut.c_name) = 'PUMP_OPERATOR'
  AND fr.id IS NULL
```

Uses a server-side cursor (fetch size 500) to avoid materialising large result sets into heap.

**Kafka event** published to `common-topic` for each matching operator:

```json
{
  "eventType": "NUDGE",
  "recipientPhone": "<phone in E.164>",
  "operatorName": "<user_table.title>",
  "schemeId": "<scheme_id>",
  "tenantId": 42,
  "languageId": 2,
  "userId": 1001,
  "whatsappConnectionId": 98765,
  "tenantSchema": "tenant_mp"
}
```

Operators who have neither a phone nor a stored `whatsapp_connection_id` are silently skipped.

### message-service: handleNudge

1. Reads `recipientPhone` and `whatsappConnectionId` from the event.
2. **Contact ID resolution**:
   - If `whatsappConnectionId > 0` — use it directly (fast path, no provider API call).
   - Otherwise — call `WhatsAppSender.optIn(phone)` to register or look up the contact with the provider, then publish a `WHATSAPP_CONTACT_REGISTERED` event back to `common-topic` so tenant-service can persist the new contact ID.
3. Calls `WhatsAppChannel.sendNudgeViaFlow(contactId, operatorName, todayDate)`.
4. This triggers `WhatsAppSender.startNudgeFlow`, which executes the `startContactFlow` GraphQL mutation:

   ```graphql
   mutation startContactFlow(
     $flowId: ID!
     $contactId: ID!
     $defaultResults: Json!
   ) {
     startContactFlow(
       flowId: $flowId
       contactId: $contactId
       defaultResults: $defaultResults
     ) {
       success
       errors {
         key
         message
       }
     }
   }
   ```

   The `defaultResults` JSON carries `{"name": "<operatorName>", "date": "<dd MMMM yyyy>"}`. These values are available as flow variables inside the nudge flow.

**Config required** (`whatsapp.flow.nudge-id`): the provider's flow ID. The service fails to start if this is blank.

### WHATSAPP_CONTACT_REGISTERED feedback loop

When `optIn` is called (first nudge for a new operator), message-service publishes:

```json
{
  "eventType": "WHATSAPP_CONTACT_REGISTERED",
  "tenantSchema": "tenant_mp",
  "userId": 1001,
  "contactId": 98765
}
```

tenant-service `KafkaConsumer` receives this and calls `NudgeRepository.updateWhatsAppConnectionId`, persisting the provider contact ID into `user_table.whatsapp_connection_id`. Subsequent nudges skip the `optIn` call.

---

## 2. Escalations

### Purpose

Sends a PDF report via WhatsApp document HSM to the responsible officer when pump operators under their supervision have missed consecutive days of readings. Two escalation levels exist:

- **Level 1** — operator missed ≥ `level1Days` days → notifies the section officer (default: `SECTION_OFFICER`).
- **Level 2** — operator missed ≥ `level2Days` days, or has **never** uploaded → notifies the district officer (default: `DISTRICT_OFFICER`). Never-uploaded operators always go straight to level 2.

Both thresholds and officer role names are read from tenant config at job execution time.

### Trigger

Same `NotificationJobScheduler`, due window and run table as nudges (§1, Trigger), with its own slot from the `FIELD_STAFF_ESCALATION_RULES` config key (default 18:00 IST).

### tenant-service: EscalationSchedulerService

`processEscalationsForTenant(schema, tenantId, runDate)` runs the following steps:

1. Loads escalation config from `TenantConfigService` (`level1Days`, `level2Days`, `level1OfficerType`, `level2OfficerType`).
2. Pre-loads officer rows for both levels in two bulk queries (`NudgeRepository.findAllOfficersByUserType`) to avoid N+1 lookups inside the operator stream.
3. Streams all operators who have missed ≥ `level1Days` days (or never uploaded) via `NudgeRepository.streamUsersWithMissedDays`.
4. For each operator, determines the escalation level and groups them by officer using the key `"LEVEL_<n>|<officerPhone>"`.
5. After streaming, publishes **one `EscalationEvent` per officer group** to `common-topic`.

**Operator correlation IDs** are deterministic UUID v3 values derived from `schema:schemeId:userId:NO_SUBMISSION:<streakStart>`, enabling idempotent downstream deduplication.

**Kafka event** published to `common-topic`:

```json
{
  "eventType": "ESCALATION",
  "escalationLevel": 1,
  "officerPhone": "<phone>",
  "officerName": "<name>",
  "officerUserType": "SECTION_OFFICER",
  "officerLanguageId": 1,
  "officerId": 500,
  "officerWhatsappConnectionId": 11111,
  "tenantId": 42,
  "tenantSchema": "tenant_mp",
  "correlationId": "<uuid>",
  "operators": [
    {
      "name": "Ramesh Kumar",
      "phoneNumber": "<phone>",
      "schemeName": "Scheme A",
      "schemeId": "101",
      "soName": "Section Officer Name",
      "consecutiveDaysMissed": 4,
      "lastRecordedBfmDate": "2026-03-20",
      "lastConfirmedReading": 12.5,
      "userId": 1001,
      "correlationId": "<uuid>"
    }
  ]
}
```

`consecutiveDaysMissed` is `null` for never-uploaded operators; `lastRecordedBfmDate` is `"Never"` for them.

### message-service: handleEscalation

1. Parses the `EscalationEvent` and the nested operator list.
2. **PDF generation** (`EscalationPdfService`): generates an A4 PDF using Apache PDFBox, listing each operator's name, phone, scheme name, scheme ID, SO name, days missed, and last BFM date. Multi-page pagination is automatic. File is saved to `escalation.report.dir` (default: `/tmp/escalation-reports/`) as `escalation_L<level>_<officerName>_<date>-<uuid>.pdf`.
3. **Storage upload** (`ReportPublisher`): uploads the PDF to the store of record and builds its public URL (`<storage.public-base-url>/<bucket>/<filename>`). With the external delivery store enabled it also copies the PDF there and hands out that copy's URL instead (see the note on the external delivery store below). The local file is deleted only after every upload returns successfully; if an upload throws, an error is logged, the local file is retained for manual recovery, and the exception is rethrown.
4. **Contact ID resolution** (same logic as nudge): uses `officerWhatsappConnectionId` if set, otherwise calls `optIn` and publishes `WHATSAPP_CONTACT_REGISTERED`.
5. **Document HSM** — Java entry point: `WhatsAppChannel.sendDocument(contactId, documentUrl)`, which calls `WhatsAppSender.sendEscalationHsm`. Internally two GraphQL mutations are executed in sequence:
   - Step 1 (`uploadMedia` helper → `createMessageMedia` GraphQL mutation): registers the PDF's public URL with the provider (`url`, `source_url`, `caption`, `thumbnail`, `isTemplateMedia=true`) and receives a `mediaId`.
   - Step 2 (`createAndSendMessage` GraphQL mutation): sends the HSM with `templateId`, `receiverId`, `isHsm=true`, and the `mediaId` from Step 1 as the document header attachment. The params list is empty because the body text is baked into the template.

**Config required**:

- `whatsapp.template.escalation-id`: the provider's template ID for the document HSM.
- `storage.*`: endpoint, access key, secret key, bucket, public base URL.
- `app.base-url`: publicly reachable URL; a warning is logged at startup if it resolves to localhost.

---

## 3. Welcome Messages

### Purpose

Starts the provider's welcome flow for newly onboarded pump operators. The flow sends an approved WhatsApp template that introduces the Jalmitra application, in the operator's language. The companion `UPDATE_USER_LANGUAGE` event sets that language on their WhatsApp contact first, because the provider picks the template's language from the contact's.

The welcome must be a template: an operator who has not messaged the bot in the last 24 hours cannot receive plain text, and a template sent before plain text does not open that window.

### Trigger

Both triggers are in `user-service`. Each event carries up to 100 phones (`MAX_PHONES_PER_EVENT`) and is keyed by the tenant code. The shared key puts an operator's language update and their welcome on one partition, so message-service sets the language before it starts the welcome flow.

**Bulk upload** (`UserEventPublisher.publishPumpOperatorOnboardedAfterCommit`), after a pump-operator upload commits:

1. `UPDATE_USER_LANGUAGE` for the operators with no language chosen in the chatbot. The upload gives them the tenant's first language, in `user_table.language_id` and `user_language_preference`. A language the operator chose is kept, in the database and at the provider: after the commit, just before publishing, the upload reads these operators' languages again and leaves out any who chose another meanwhile (if that read fails, no language update is sent).
2. `SEND_WELCOME_MESSAGE` for the pump operators the upload created. An operator who already existed is not welcomed again, even when the upload maps them to a new scheme: a re-upload soft-deletes and re-inserts every mapping, so a new mapping cannot tell a new operator from a re-uploaded one.

**Admin endpoint** `POST /api/v1/tenant/user/welcome?tenantCode=<code>` (`SUPER_USER`, or `STATE_ADMIN` for their own state), with body `{"type": "welcome_template", "roles": [...], "onboardedAfter": ..., "onboardedBefore": ...}`. It welcomes every active (`status = 1`), non-deleted user of the roles, optionally only those created in the window (ISO-8601 instants or `yyyy-MM-dd` dates, UTC). Use it to welcome operators again, for example after the welcome template changes. For each batch of 1000 users, `WelcomeMessageServiceImpl` publishes:

1. `UPDATE_USER_LANGUAGE` for the batch's pump operators, one event per language: each operator's saved chatbot language, or for one with none, the tenant's first language, which is also saved, as the upload does. A saved language missing from the catalog is not sent (WARN with a count), so the provider keeps the contact's current language. Officers get no language update, so their report templates keep their language.
2. `SEND_WELCOME_MESSAGE_ADMIN` for every user in the batch.

The admin endpoint reads the languages once, with no re-check before publishing: an operator who chooses a language in that instant can still be sent the default.

**Batch sizing.** message-service takes one event per poll (`max-poll-records: 1`) and must finish it within `max.poll.interval.ms` (600 s), or the poll is delivered, and the welcomes sent, again. Each phone costs up to two provider calls (an opt-in, then the language update or the flow), spaced at least `whatsapp.request-interval-ms` (500 ms) apart: 100 × 2 × 0.5 s = 100 s at best, so a call can average about 3 s before an event runs over. Change `max-poll-records`, `MAX_PHONES_PER_EVENT` or the request interval only with this sum in mind. A pod that stops mid-event still has that event delivered again, re-sending its welcomes.

### Kafka event

```json
{
  "eventType": "SEND_WELCOME_MESSAGE",
  "tenantCode": "mp",
  "tenantId": 42,
  "whatsappLanguageId": "3",
  "pumpOperatorPhones": ["919876543210", "919876543211"]
}
```

`SEND_WELCOME_MESSAGE_ADMIN` has the same shape, with `whatsappLanguageId` null.

### message-service: handleSendWelcomeMessage

For each phone in the batch:

1. **Contact resolution** (`resolveContact`): finds the operator in `<tenantSchema>.user_table` by phone hash, then by plain phone, and uses its `whatsapp_connection_id`. An operator without one is opted in by phone (`WhatsAppSender.optIn`), and the new contact ID is published as `WHATSAPP_CONTACT_REGISTERED` so tenant-service stores it. A phone with no user in the tenant is not opted in. The `tenantCode` must match `[a-z0-9_]+` before it is interpolated into the `tenantSchema` used in the SQL, so a crafted code cannot escape the schema prefix.
2. If there is still no contact, the phone is routed to the dead-letter topic `welcome-message-dlt` — reason `user_not_found`, or `optin_failed` when the opt-in returned none (as in a dry run) — and the batch continues.
3. Calls `WhatsAppSender.startWelcomeFlow`, which triggers the `startContactFlow` mutation with the tenant's welcome flow ID (see Flow ID below) and `defaultResults` `{"name": "<operatorName>", "state": "<stateName>"}`. The state name is the tenant's `state_name` config, else its `tenant_master_table.title`, else blank.

`handleSendWelcomeMessageAdmin` does the same, except that it opts in any phone without a contact, user or not, and does not publish `WHATSAPP_CONTACT_REGISTERED`.

The ledger records a started flow as `acceptedUntracked("flow_started")`: it cannot see the provider reject the template inside the flow.

Failures for individual phones are dead-lettered rather than thrown, preventing a single bad record from causing Kafka to retry the entire batch (which would re-send welcome messages to already-succeeded phones).

**Dead-letter record** (`welcome-message-dlt`):

```json
{
  "retryId": "<deterministic-uuid-v3>",
  "eventType": "SEND_WELCOME_MESSAGE_RETRY",
  "tenantSchema": "tenant_mp",
  "failedAt": "2026-03-24T08:00:00Z",
  "errorMessage": "user_not_found",
  "phone": "<phone>"
}
```

`errorMessage` is `user_not_found`, `optin_failed`, `blank_phone`, or the send failure's message. The `retryId` is a deterministic UUID v3 derived from `"SEND_WELCOME_MESSAGE_RETRY:<tenantSchema>:<phone>"` for idempotent downstream reprocessing.

### Flow ID

A tenant's `welcome_flow_id` row in `common_schema.tenant_config_master_table` overrides `whatsapp.flow.welcome-id` (`WHATSAPP_WELCOME_FLOW_ID`). The service fails to start if the env value is blank. Don't rely on its default, `38949`: set the row or the env var to the tenant's own flow.

### Provider welcome flow

The flow the ID points to sends the welcome template, filling its variables from `@results.name` and `@results.state`, then waits for any reply and enters the tenant's main chatbot flow. `nudge_action` is not set, so the main flow takes its normal start. The flow needs no keyword. Give the template every language the tenant supports: the provider sends the one matching the contact's language.

Punjab's template, `jalsoochak_punjab_prod_welcome`, is the chatbot's `conversation.welcome` text: `{{1}}` name, `{{2}}` state, and `{{3}}` the start keyword `startpb`, written in the flow node rather than sent by the backend. The keyword must equal telemetry-service's `WHATSAPP_START_KEYWORD`.

**Rollout checklist:**

- Meta has approved the template.
- The flow is imported, its template node points at the approved template, and it is published.
- The flow ID is set, in the tenant's row or the env var.
- `NOTIFICATIONS_WHATSAPP_DRY_RUN=false`. A dry run skips the language update and the flow, and drops them rather than deferring them.
- The tenant's state name is not blank.
- Test with a number that has not messaged the bot in the last 24 hours.

### UPDATE_USER_LANGUAGE (companion event)

message-service is the only service that sets a contact's language with the provider. Two services publish this event, keyed by the tenant code, with `whatsappLanguageId` set to the language's `common_schema.language_master` id:

- **user-service**, ahead of `SEND_WELCOME_MESSAGE` and `SEND_WELCOME_MESSAGE_ADMIN` (see Trigger above).
- **telemetry-service** (`OperatorLanguageEventPublisher`), for one operator, when they choose a language in the chatbot, or when their first message (`OperatorContextService.ensureOperatorLanguage`) finds no saved language and saves the resolved one. A language missing from the catalog is not published.

`handleUpdateUserLanguage`:

1. For each phone, resolves the contact as the welcome does, opting in an operator who has none. A phone with no user, or an opt-in that returned no contact, is skipped, not retried; a lookup that fails is a failure, not "no user".
2. Calls `WhatsAppSender.updateContactLanguage(contactId, whatsappLanguageId)` (`updateContact` GraphQL mutation).
3. Unlike welcome messages, a failure rethrows the whole Kafka message (triggering retry/DLT), because opt-in and `updateContactLanguage` are both idempotent — re-setting the same language on a contact that already has it is harmless.

---

## 4. Login OTP (Send OTP)

### Purpose

Delivers a one-time password to an officer via WhatsApp HSM. This is used for phone-based authentication of officers who log into the system.

### Trigger

Any upstream service publishes a `SEND_LOGIN_OTP` event to `common-topic`. The event producer is responsible for generating the OTP and including it in the payload.

### Kafka event

```json
{
  "eventType": "SEND_LOGIN_OTP",
  "officerName": "Suresh Sharma",
  "OTP": "482931",
  "whatsapp_contact_id": "98765",
  "officerPhoneNumber": "919876543210"
}
```

Either `whatsapp_contact_id` or `officerPhoneNumber` must be present. If both are provided, `whatsapp_contact_id` takes priority.

### message-service: handleSendLoginOtp

1. **Contact ID resolution**:
   - If `whatsapp_contact_id` is a valid positive integer — use it directly.
   - If `whatsapp_contact_id` is absent — call `WhatsAppSender.optIn(officerPhoneNumber)` to register or look up the contact.
   - If neither is present or both are invalid — log and skip.
2. Calls `WhatsAppChannel.sendLoginOtp(contactId, otp)`.
3. This invokes `WhatsAppSender.sendLoginOtpHsm`, which sends a `sendHsmMessage` mutation:

   ```graphql
   mutation sendHsmMessage(
     $templateId: ID!
     $receiverId: ID!
     $parameters: [String]
   ) {
     sendHsmMessage(
       templateId: $templateId
       receiverId: $receiverId
       parameters: $parameters
     ) {
       message {
         id
         body
         isHSM
       }
       errors {
         key
         message
       }
     }
   }
   ```

   `parameters[0]` = OTP string (template variable `{{1}}`).

4. On failure, throws `IllegalStateException` so the Kafka container applies its retry/back-off policy.

**Config required** (`whatsapp.template.login-otp-id`): the provider's HSM template ID for OTP delivery. The service fails to start if this is blank.

---

## Configuration Reference

All WhatsApp provider and storage properties can be overridden via environment variables.

| Property                                              | Env var                                               | Required                          | Description                                                                                                                                                                                                                                                                                                                                                       |
| ----------------------------------------------------- | ----------------------------------------------------- | --------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `whatsapp.auth-url`                                   | `WHATSAPP_AUTH_URL`                                   | No                                | Defaults to `https://api.arghyam.glific.com/api/v1/session`                                                                                                                                                                                                                                                                                                       |
| `whatsapp.username`                                   | `WHATSAPP_USERNAME`                                   | Yes                               | Provider login phone                                                                                                                                                                                                                                                                                                                                              |
| `whatsapp.password`                                   | `WHATSAPP_PASSWORD`                                   | Yes                               | Provider login password                                                                                                                                                                                                                                                                                                                                           |
| `whatsapp.api-url`                                    | `WHATSAPP_API_URL`                                    | Yes                               | GraphQL endpoint                                                                                                                                                                                                                                                                                                                                                  |
| `whatsapp.flow.nudge-id`                              | `WHATSAPP_NUDGE_FLOW_ID`                              | Yes                               | Provider flow ID for the nudge interactive flow                                                                                                                                                                                                                                                                                                                   |
| `whatsapp.flow.welcome-id`                            | `WHATSAPP_WELCOME_FLOW_ID`                            | Yes                               | Default provider flow ID for the welcome flow; a tenant's `welcome_flow_id` config row overrides it                                                                                                                                                                                                                                                               |
| `whatsapp.template.escalation-id`                     | `WHATSAPP_ESCALATION_TEMPLATE_ID`                     | Yes                               | Provider HSM template ID for escalation document                                                                                                                                                                                                                                                                                                                  |
| `whatsapp.template.login-otp-id`                      | `WHATSAPP_LOGIN_OTP_TEMPLATE_ID`                      | Yes                               | Provider HSM template ID for login OTP                                                                                                                                                                                                                                                                                                                            |
| `whatsapp.request-interval-ms`                        | `WHATSAPP_REQUEST_INTERVAL_MS`                        | No                                | Min ms between provider API calls (default: 500)                                                                                                                                                                                                                                                                                                                  |
| `storage.endpoint`                                    | `STORAGE_ENDPOINT`                                    | Yes                               | **Internal** URL of the S3-compatible store this service uploads to; startup fails when blank                                                                                                                                                                                                                                                                     |
| `storage.access-key`                                  | `STORAGE_ACCESS_KEY`                                  | Yes                               | Store access key; startup fails when blank                                                                                                                                                                                                                                                                                                                        |
| `storage.secret-key`                                  | `STORAGE_SECRET_KEY`                                  | Yes                               | Store secret key; startup fails when blank                                                                                                                                                                                                                                                                                                                        |
| `storage.region`                                      | `STORAGE_REGION`                                      | No                                | Signing region (default: `us-east-1`)                                                                                                                                                                                                                                                                                                                             |
| `storage.bucket`                                      | `STORAGE_BUCKET`                                      | No                                | Escalation bucket (default: `escalation-reports`). The daily and weekly reports go to `daily-water-reports` and `weekly-water-reports`. Each bucket is created on first upload if missing                                                                                                                                                                         |
| `storage.public-base-url`                             | `STORAGE_PUBLIC_BASE_URL`                             | Yes                               | **Public** prefix of the URL handed to the WhatsApp provider — Meta downloads it from the public internet. Prod: `https://jalsoochak.jjmbrain.in/minio`. Startup fails when it is unset or not an absolute http(s) URL                                                                                                                                            |
| `storage.enabled`                                     | `STORAGE_ENABLED`                                     | No                                | Default `true`. Every report needs the store, so the service does not start with it `false`                                                                                                                                                                                                                                                                       |
| `storage.delivery.enabled`                            | `STORAGE_DELIVERY_ENABLED`                            | No                                | Default `false`. Copies every report sent as a WhatsApp document to the external delivery store and sends that copy's URL, for a deployment whose store of record Meta cannot download from. See the note below |
| `storage.delivery.endpoint`                           | `STORAGE_DELIVERY_ENDPOINT`                           | When the delivery store is enabled | URL of the external S3-compatible store; startup fails when blank |
| `storage.delivery.region`                             | `STORAGE_DELIVERY_REGION`                             | When the delivery store is enabled | Signing region, no default; startup fails when blank |
| `storage.delivery.access-key`                         | `STORAGE_DELIVERY_ACCESS_KEY`                         | When the delivery store is enabled | Store access key; startup fails when blank |
| `storage.delivery.secret-key`                         | `STORAGE_DELIVERY_SECRET_KEY`                         | When the delivery store is enabled | Store secret key; startup fails when blank |
| `storage.delivery.bucket`                             | `STORAGE_DELIVERY_BUCKET`                             | When the delivery store is enabled | The one bucket every copy goes to. Never created by this service: pre-create it (see the note below) |
| `storage.delivery.public-base-url`                    | `STORAGE_DELIVERY_PUBLIC_BASE_URL`                    | When the delivery store is enabled | **Public** prefix of the copies' URLs, which Meta downloads. Startup fails when it is unset or not an absolute http(s) URL |
| `app.base-url`                                        | `APP_BASE_URL`                                        | No                                | Public URL of message-service itself                                                                                                                                                                                                                                                                                                                              |
| `escalation.report.dir`                               | —                                                     | No                                | Local PDF output directory (default: `/tmp/escalation-reports/`)                                                                                                                                                                                                                                                                                                  |
| `notifications.whatsapp.dry-run`                      | `NOTIFICATIONS_WHATSAPP_DRY_RUN`                      | No                                | Master WhatsApp guard. Set `true` to suppress the shared-account provider calls (login OTP, welcome flow, language update). Every purpose flag below defaults to this value when its own flag is unset, so `true` still mutes everything                                                                                                                          |
| `notifications.nudge.dry-run`                         | `NOTIFICATIONS_NUDGE_DRY_RUN`                         | No                                | Set `true` to suppress only operator nudges (defaults to `notifications.whatsapp.dry-run`)                                                                                                                                                                                                                                                                        |
| `notifications.escalation.dry-run`                    | `NOTIFICATIONS_ESCALATION_DRY_RUN`                    | No                                | Set `true` to suppress only officer (SO/SDO) escalation documents (defaults to `notifications.whatsapp.dry-run`). Set `false` to deliver escalations while nudges stay muted                                                                                                                                                                                      |
| `notifications.weekly-report.dry-run`                 | `NOTIFICATIONS_WEEKLY_REPORT_DRY_RUN`                 | No                                | Defaults to `false` (live) and, unlike the other purpose flags, does not follow `notifications.whatsapp.dry-run`. Startup refuses to proceed while it is `false` and the SO template its delivery mode sends is blank. Set `true` to suppress delivery until the weekly Meta templates are approved; the PDFs are still generated and uploaded, so the pipeline stays verifiable end to end |
| `notifications.weekly-report.delivery-mode`           | `NOTIFICATIONS_WEEKLY_REPORT_DELIVERY_MODE`           | No                                | `LINK` by default, also when the property is absent. `DOCUMENT` sends the weekly PDF as an attachment named `<caption> <week start> to <week end>` (`dd-MM-yyyy`, caption from `whatsapp.media.weekly-report-caption`), which Meta downloads as it does a daily one. Each mode has its own templates below |
| `whatsapp.template.weekly-report-so-id`               | `WHATSAPP_WEEKLY_REPORT_SO_TEMPLATE_ID`               | Only in weekly `DOCUMENT` mode    | SECTION_OFFICER weekly document template; must be numeric |
| `whatsapp.template.weekly-report-sdo-id`              | `WHATSAPP_WEEKLY_REPORT_SDO_TEMPLATE_ID`              | No                                | SUB_DIVISIONAL_OFFICER weekly document template; numeric, falls back to the SO one when blank |
| `whatsapp.template.weekly-report-so-link-id`          | `WHATSAPP_WEEKLY_REPORT_SO_LINK_TEMPLATE_ID`          | Only in weekly `LINK` mode        | SECTION_OFFICER weekly link template                                                                                                                                                                                                                                                                                                                              |
| `whatsapp.template.weekly-report-sdo-link-id`         | `WHATSAPP_WEEKLY_REPORT_SDO_LINK_TEMPLATE_ID`         | No                                | SUB_DIVISIONAL_OFFICER weekly link template; falls back to the SO one when blank                                                                                                                                                                                                                                                                                  |
| `notifications.daily-report.dry-run`                  | `NOTIFICATIONS_DAILY_REPORT_DRY_RUN`                  | No                                | Set `true` to suppress only the officer Daily Water Service Situation Report (defaults to `notifications.whatsapp.dry-run`). Set `false` to deliver daily reports while everything else stays muted. A suppressed report is logged as `result=SUPPRESSED`, never as `result=SENT`                                                                                 |
| `notifications.daily-report.delivery-mode`            | `NOTIFICATIONS_DAILY_REPORT_DELIVERY_MODE`            | No                                | `LINK` by default (`application.yml`; the code's fallback when the property is absent is `DOCUMENT`). `DOCUMENT` sends the report as a PDF attachment, which Meta downloads itself: from `storage.public-base-url`, or from the delivery store when `storage.delivery.enabled=true`. `LINK` sends a text HSM whose "View Report" button carries the report's path, so Meta fetches nothing and the officer's phone opens the PDF — the way past the India-only firewall that makes the attachment fail with `(#131053)`. See the note below |
| `whatsapp.template.daily-report-so-link-id`           | `WHATSAPP_DAILY_REPORT_SO_LINK_TEMPLATE_ID`           | Only in `LINK` mode               | SECTION_OFFICER link template. Startup fails without it when daily reports are live and the mode is `LINK`                                                                                                                                                                                                                                                        |
| `whatsapp.template.daily-report-sdo-link-id`          | `WHATSAPP_DAILY_REPORT_SDO_LINK_TEMPLATE_ID`          | No                                | SUB_DIVISIONAL_OFFICER link template; falls back to the SO link template when blank                                                                                                                                                                                                                                                                               |
| `daily-report.link.button-base-url`                   | `DAILY_REPORT_LINK_BUTTON_BASE_URL`                   | No                                | Mirror of the URL prefix frozen into the approved link template, e.g. `https://jalsoochak.jjmbrain.in/minio/`. When set it must equal `storage.public-base-url` + `/` or startup fails                                                                                                                                                                                     |
| `notifications.sms.dry-run`                           | `NOTIFICATIONS_SMS_DRY_RUN`                           | No                                | Set `true` to suppress SMSCountry OTP delivery (login OTPs will not reach users)                                                                                                                                                                                                                                                                                  |
| `whatsapp.status.reconcile.enabled`                   | `WHATSAPP_STATUS_RECONCILE_ENABLED`                   | No                                | Default `false`. Turns on the daily-report delivery-status reconciliation — see the note below                                                                                                                                                                                                                                                                    |
| `whatsapp.status.reconcile.interval-ms`               | `WHATSAPP_STATUS_RECONCILE_INTERVAL_MS`               | No                                | Default `1800000` (30 min) between passes                                                                                                                                                                                                                                                                                                                         |
| `whatsapp.status.reconcile.initial-delay-ms`          | `WHATSAPP_STATUS_RECONCILE_INITIAL_DELAY_MS`          | No                                | Default `600000` (10 min) after startup                                                                                                                                                                                                                                                                                                                           |
| `whatsapp.status.reconcile.window-hours`              | `WHATSAPP_STATUS_RECONCILE_WINDOW_HOURS`              | No                                | Default `6`. Rolling look-back, **not** a fixed hour — the daily-report cron is per-tenant configurable, so no single hour suits every tenant. Keep it tight: a wide window costs pages of unrelated traffic                                                                                                                                                      |
| `whatsapp.status.reconcile.page-size`                 | `WHATSAPP_STATUS_RECONCILE_PAGE_SIZE`                 | No                                | Default `250` messages requested per page. The provider caps a page at **50** whatever is asked, and the reader pages in 50s                                                                                                                                                                                                                                                                                                                          |
| `whatsapp.status.reconcile.max-pages`                 | `WHATSAPP_STATUS_RECONCILE_MAX_PAGES`                 | No                                | Default `40`. The floor of each status's page budget, which is sized from the provider's own count (`ceil(count/50) + 1`). Hitting it logs a `WARN` — truncated results would silently under-report delivery                                                                                                                                                                  |
| `whatsapp.status.reconcile.max-pages-cap` | `WHATSAPP_STATUS_RECONCILE_MAX_PAGES_CAP` | No | Default `400`. Hard stop per status so a pathological window cannot consume the whole provider throttle budget. A read short of the provider's count logs `complete=false` |
| `whatsapp.status.reconcile.date-column`               | `WHATSAPP_STATUS_RECONCILE_DATE_COLUMN`               | No                                | Default blank: the status reader's send-time column. A column that moves on every status change would let a message drift out of its send window                                                                                                                                                                                                                  |
| `whatsapp.status.reconcile.template-ids`              | `WHATSAPP_STATUS_RECONCILE_TEMPLATE_IDS`              | No                                | Blank = derive from the `whatsapp.template.daily-report-*` ids. `MessageFilter` has no `templateId`, so daily reports are separated from nudges/OTPs **client-side** against this list                                                                                                                                                                            |
| `whatsapp.status.reconcile.account-level-error-codes` | `WHATSAPP_STATUS_RECONCILE_ACCOUNT_LEVEL_ERROR_CODES` | No                                | Default `9999` ("low balance"). Codes that are properties of the WhatsApp provider **account**, not of a recipient — reported on their own `ACCOUNT-LEVEL FAILURE` line and excluded from every per-officer and per-tenant tally, rather than counted as N officer failures                                                                                       |

> **`storage.endpoint` and `storage.public-base-url` are different addresses.** The endpoint is where this
> service uploads (internal is correct). The base URL is what the WhatsApp provider registers and Meta
> fetches from its own network, so it must be publicly reachable _and_ anonymously readable. An
> internal value uploads fine, returns a provider media id, and then fails inside Meta with
> `(#131053) Media upload error … blocked by a destination filter` — the officer receives a document
> that will not open, and nothing on our side reports a failure.
>
> The service refuses to start when a live purpose hands out URLs on a private, loopback or
> single-label address (`PublicUrlValidator`), and `uploadMedia` refuses such a URL at send time. Each
> purpose is checked against the base it actually hands out: documents (escalations, and daily or weekly
> reports in `DOCUMENT` mode) against `storage.delivery.public-base-url` when the delivery store is enabled
> and `storage.public-base-url` otherwise; links (daily or weekly reports in `LINK` mode) always against
> `storage.public-base-url`.
> Grant anonymous read on the bucket (`mc anonymous set download <alias>/escalation-reports`; never
> `public`, which also allows listing) and verify from outside the network with
> `curl -sSI https://jalsoochak.jjmbrain.in/minio/escalation-reports/<uuid>/<file>.pdf` before enabling
> delivery — a public hostname with a private bucket trades Meta's 403 for the store's. Every report is
> stored under a random `<uuid>/` folder before its filename, since the rest of the key is guessable.

> **External delivery store (`storage.delivery.*`).** For a deployment whose store of record Meta cannot
> download from, such as a State Data Centre. The store of record keeps every report under its own random key.
> A report sent as a document (every escalation, and a daily or weekly report in its `DOCUMENT` mode) is also
> copied to the delivery store as `<record bucket>/<random UUID>/<file>.pdf`, and that copy's URL is
> what the provider registers and Meta fetches. Link sends keep the store-of-record URL their approved
> template is frozen to, and a report suppressed by its dry-run flag is not copied. Both uploads finish
> before the send, and a failure of either is recorded as `FAILED_UPLOAD` and retried like any upload
> failure. Escalations switch to the copy as soon as the store is enabled.
>
> The service never creates the delivery bucket. Pre-create it in an Indian region with anonymous
> `GET` on objects, **no** anonymous listing, and a lifecycle rule that expires objects after a few
> days. The copies carry officer and Jal Mitra phone numbers, and only the random path segment keeps
> them from being found: the store-of-record keys are built from an officer id and a date.

> **Delivery-status reconciliation.** `result=SENT` only means the provider _accepted_ our API call;
> the provider's BSP and Meta act afterwards and report delivery status back to the provider alone. A report
> sent to a number with no WhatsApp account is therefore counted as sent exactly like one that
> arrived. `WhatsAppDeliveryReconciliationService` polls the provider on a rolling window, maps each
> recipient back to an officer via `user_table.whatsapp_connection_id`, and logs per-message,
> per-tenant and platform-wide lines under the `[WhatsAppStatus]` prefix — including the officer ids
> behind every failure, grouped by error code. Off by default because each pass shares the 500 ms
> provider throttle with live sends.
>
> The provider returns at most 50 messages per page, so the reader pages in 50s up to the provider's own
> count of each status. With `NOTIFICATIONS_LEDGER_ENABLED`, each pass also writes what it reads to the
> delivery ledger, for every outbound template message rather than reports only; see
> [notification-delivery-ledger.md](notification-delivery-ledger.md).

> **Daily report `LINK` mode.** The link template's button URL is a fixed prefix plus a variable Meta
> appends to it, e.g. `https://jalsoochak.jjmbrain.in/minio/{{1}}` with
> `{{1}} = escalation-reports/daily_report_SECTION_OFFICER_16714_2026-08-19.pdf`. The prefix is frozen
> at template approval, so it must equal `storage.public-base-url` + `/`, and **staging and production need
> their own approved template** (different hosts). The bucket travels inside the variable, so renaming
> the bucket stays a configuration change. Body variables are `{{1}}` officer name and `{{2}}` report
> date (`dd-MM-yyyy`, the day the data covers), with the URL suffix passed last —
> `parameters = [name, date, suffix]`. `STORAGE_PUBLIC_BASE_URL` must still be publicly reachable and
> anonymously readable in this mode: it is what the officer's phone opens.

> **Contact opt-in is not gated by `notifications.whatsapp.dry-run`.** `optinContact` sends the
> recipient nothing — it registers the contact and returns the provider contact id that every delivery
> needs as its `receiverId`. Gating it on the master flag meant a configuration like
> `NOTIFICATIONS_WHATSAPP_DRY_RUN=true` + `NOTIFICATIONS_DAILY_REPORT_DRY_RUN=false` sent reports with
> `receiverId=0`, which the provider rejects as `Receiver does not exist`. Opt-in is therefore suppressed
> only when _every_ purpose above is muted — which a lone `NOTIFICATIONS_WHATSAPP_DRY_RUN=true` still
> does, since each purpose flag defaults to it.

---

## Dead-Letter Topics

| Topic                 | Published by    | Consumed by                      |
| --------------------- | --------------- | -------------------------------- |
| `welcome-message-dlt` | message-service | External ops/monitoring consumer |

The DLT is not consumed by message-service itself — doing so would create an unbounded retry loop. Each record carries a deterministic `retryId` (UUID v3) for idempotent replay. Configure alerting (e.g., Kafka consumer-lag alerts) on this topic to detect delivery failures.

---

## Privacy Rules

Phone numbers are PII. They must never appear in `INFO`, `WARN`, or `ERROR` log lines. All phone logging is done at `DEBUG` level only. This applies to application code, tests, and any helper utilities.
