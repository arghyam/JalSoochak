# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

JalSoochak V2 is a water management platform built as a multi-module Spring Boot microservices system using Java 21. The backend serves multi-tenant water utility organizations across Indian states.

## Prerequisites

- Java 21 (Eclipse Temurin)
- Maven 3.9+
- Docker & Docker Compose
- PostgreSQL 16
- Apache Kafka (KRaft mode preferred)

## Common Commands

### Build

> **Important:** If your system Maven uses a JDK newer than 21 (e.g. Homebrew OpenJDK 25),
> Lombok annotation processing will fail with `TypeTag :: UNKNOWN`. Always point Maven at Java 21
> by setting `JAVA_HOME` to your local JDK 21 path and adding it to your shell profile.

```bash
# Build a single service (skip tests)
cd backend/<service-name>
mvn clean package -DskipTests

# Run a service locally
mvn spring-boot:run

# Run via JAR
java -jar target/<service-name>-*.jar
```

### Tests

```bash
# Run tests for a service
mvn test -pl backend/<service-name>

# Run a single test class
mvn test -Dtest=ClassName

# Run a single test method
mvn test -Dtest=ClassName#methodName
```

### Infrastructure Setup

```bash
# Start PostgreSQL
docker run -d --name postgres -p 5432:5432 \
  -e POSTGRES_DB=jalsoochak_db \
  -e POSTGRES_USER=postgres \
  -e POSTGRES_PASSWORD=password@1123 \
  postgres:16-alpine

# Start Kafka (KRaft mode)
# Follow backend/README.md for Kafka setup steps
```

### Service Startup Order

Services must start in this order:

1. PostgreSQL (database)
2. Kafka broker
3. All services (any order): `api-gateway` (8080), `tenant-service` (8081), `user-service` (8082), `anomaly-service` (8083), `telemetry-service` (8084), `message-service` (8085), `scheme-service` (8086), `analytics-service` (8087)

`service-discovery` (Eureka, port 8762) is optional — see Service Communication.

## Architecture

### Multi-Tenancy Model

The system uses **schema-per-tenant** multi-tenancy in PostgreSQL:

- `common_schema` — shared tenant metadata, admin users, and LGD (Local Government Directory) location types
- `tenant_<state_code>` — dynamically created per tenant (e.g., `tenant_mp`, `tenant_up`) via a PL/pgSQL function in `database/V2__create_tenant_schema_function.sql`

`tenant-service` runs the Flyway migrations in `backend/database/` on startup (history table in `common_schema`; a `V<n>__*.sql.conf` beside a file runs it outside Flyway's transaction). CI also builds them into a `tenant-service-db` Flyway image (`backend/database/Dockerfile`). `analytics-service` runs its own migrations (`src/main/resources/db/migration`) in `analytics_schema`.

### Single Tenant Mode (`SINGLE_TENANT_MODE`)

Defaults to `false`. Bound as `app.single-tenant-mode` in tenant/user/scheme, but
`analytics.single-tenant-mode` in analytics — same env var, different prefix.

When on: user/scheme `JwtAuthConverter` expands `SUPER_STATE_ADMIN` → `SUPER_USER` +
`STATE_ADMIN`; `createTenant` refuses a second tenant; analytics national endpoints return 403.

**Startup invariant:** tenant/user/scheme each refuse to boot if more than one tenant is ACTIVE
(`status = 3`), or if the tenant table is unreadable — see `SingleTenantModeStartupValidator` in
each `config/` package. All three check independently, since login and the role expansion live
outside tenant-service. DEGRADED tenants are loginable but only WARN. A `@SpringBootTest` with the
flag on needs ≤1 ACTIVE tenant or `@MockBean` on the validator.

### Phased rollout (`PHASED_ROLLOUT_ENABLED`)

analytics-service only, bound as `analytics.phased-rollout.enabled`, default `false`. Off: no extra
query, and `GET /api/v1/analytics/onboarded-regions` answers `phasedRollout: false`.

When on, a region below the state (LGD or department) is onboarded when `dim_scheme_table` holds one of
its schemes whose district has `is_onboarded = TRUE` in `analytics_schema.dim_lgd_location_table` (V62:
districts only, by CHECK; `FALSE` by default, so a district stays hidden until ops flag it).
`RegionOnboardingService` evaluates this live, so a flag change needs no re-aggregation or cache flush.
`DimLgdLocation` deliberately doesn't map the column, so JPA upserts can't overwrite it.

`RegionOnboardingInterceptor` checks `lgd_id`, `parent_lgd_id`, `department_id` and
`parent_department_id` on every `/api/v1/analytics/**` request and answers 404 "Region not found" (the
`GlobalExceptionHandler` shape, logged at WARN) before the controller and its cache run. Metric responses
are unchanged; the dashboard hides the rest through `onboarded-regions`. The interceptor isn't a bean:
`PhasedRolloutWebMvcConfig` (`@ConditionalOnProperty`) registers it, so `@WebMvcTest` slices need
`RegionOnboardingService` only when they set the property.

**Trade-off:** scheme upload isn't gated, so schemes in a non-onboarded district still count in
state-level KPIs and scheme lists. Upload a district's schemes only when, or shortly before, onboarding
it. Runbook: `docs/phased-rollout.md`.

### Service Communication

- **Synchronous:** none between services — they share the database and Kafka. Eureka is optional: most services default `EUREKA_ENABLED` to `false` (anomaly and scheme have no switch), and the gateway routes to configured URIs, not through the registry
- **Asynchronous:** Apache Kafka — each service produces to its own topic (`<service-name>-topic`); `common-topic` (notification events) is consumed by tenant, message and analytics

### Standard Package Layout (per service)

```text
src/main/java/org/arghyam/jalsoochak/<service>/
├── config/        # Spring configuration beans
├── controller/    # REST endpoints
├── service/       # Business logic
├── repository/    # repositories (JdbcTemplate in tenant-service)
├── entity/        # JPA entities
├── dto/           # Request/response DTOs
├── exception/     # Custom exceptions
└── kafka/         # Kafka producers and consumers
```

### Message Service

The `message-service` (port 8085) is Spring MVC, calling external notification APIs with WebFlux's `WebClient`. Channels:

- Webhook (generic)
- Email via SendGrid or SMTP, and SMS — provider selectable per tenant
- WhatsApp via the `WhatsAppSender` port (adapter: `GlificWhatsAppSender`)

### Configuration

All services use `src/main/resources/application.yml`. Key environment variables that override defaults:

- `SPRING_DATASOURCE_URL`
- `SPRING_DATASOURCE_USERNAME`
- `SPRING_DATASOURCE_PASSWORD`
- `EUREKA_ENABLED` — set to `false` to run a service standalone
- `EUREKA_URL` — defaults to `http://localhost:8761/eureka/`

Note: Several `application.yml` files contain hardcoded credentials (development defaults). Use environment variables for any non-local deployment.

## Notification Pipeline (nudge-escalation)

`NotificationJobScheduler` in `tenant-service` ticks every minute (IST), re-reads each tenant's
configured times, and claims each due run in `common_schema.scheduled_job_run_table` (V62), so a run
happens once per tenant per period across pods and is never retried. The jobs publish Kafka events;
`message-service` consumes and delivers via WhatsApp.

### Flow

- Nudge (`NudgeSchedulerService`, at the tenant's `PUMP_OPERATOR_REMINDER_NUDGE_TIME`): **one** `NUDGE`
  event per operator who still has a scheme with nothing recorded today by _any_ operator on it
- Escalation (`EscalationSchedulerService`, at the tenant's configured time): operators with missed days ≥ threshold → `ESCALATION` Kafka event
- `message-service` (`NotificationEventRouter`): routes events → WhatsApp through the `WhatsAppSender` port (adapter: `GlificWhatsAppSender`, GraphQL HSM API)

### Language resolution

No notification text comes from `tenant_config_master_table`: the nudge flow and the escalation and
report HSMs carry only names, dates and links, and their wording is the provider's approved template.

- `user_table.language_id` — the chosen `LANGUAGE_SELECTION` option's `order` (for an option without a
  positive order, its position in the options sorted by `order`), or for a tenant without template options,
  the language's position in its `language_N` list
- The chatbot answers in the first found of (`OperatorContextService.resolveOperatorLanguage`, which saves
  nothing): the saved `user_language_preference`; `language_id`, read as a menu option's id, or as a
  `language_N` position for a tenant with no menu; the tenant's first language (its first menu option, else
  `language_1`); English. The welcome and the trigger word's first reply call `ensureOperatorLanguage`
  instead: when nothing is saved, it saves the resolved language (and `language_id`, when that is the
  tenant's first language) and publishes `UPDATE_USER_LANGUAGE`. It never overwrites a chosen language, and
  a failure only logs a WARN
- `whatsappLanguageId` — the language's `common_schema.language_master` id (the provider's language id);
  user-service and telemetry put it on `UPDATE_USER_LANGUAGE`, and message-service, the only service that
  sets a contact's language, opts the contact in if needed and sets it
- The chatbot's language menu is the `LANGUAGE_SELECTION` options for the tenant's `SUPPORTED_LANGUAGES`,
  matched through the catalog (`LanguageMenuService`). A pump-operator upload gives each operator with no
  chosen language the first option, in `user_table.language_id`, `user_language_preference` and the
  provider (`WhatsAppPreferredLanguageService`); a chosen language is kept

### Object storage + WhatsApp provider

- Escalation PDFs are generated locally (PDFBox), uploaded to the S3-compatible store through
  `ReportPublisher` (over `ObjectStorageService`), then the PDF's public URL is registered with the
  WhatsApp provider via `createMessageMedia` to get a `mediaId`
- External delivery store (`STORAGE_DELIVERY_*`, off by default), for a deployment Meta cannot download
  from (a State Data Centre): a live document send (every escalation; daily or weekly in `DOCUMENT` mode) is also
  copied to one pre-created external bucket as `<record bucket>/<random UUID>/<file>.pdf`, and that URL is sent.
  The store of record keeps every report, and link sends keep its URL. Never auto-create that bucket
- Nudge: `WhatsAppSender.startNudgeFlow` starts the provider's nudge flow (`WHATSAPP_NUDGE_FLOW_ID`) with `{name, date}`;
  the flow sends the HSM (`{{1}}` name, `{{2}}` date) and enters the main flow with `nudge_action`.
  Retried only when the start certainly did not happen (`NudgeSendOutcome`) — a retry re-sends the HSM.
- WhatsApp template for escalation (two-step):
  1. `createMessageMedia(url, source_url)` → `mediaId`
  2. `createAndSendMessage(input: {templateId, receiverId, isHsm: true, params: [], mediaId})` — the
     document header attachment is provided via `mediaId`, set only when the upload returned one; the
     template body takes no parameters
- Required env vars: `WHATSAPP_API_URL`, `WHATSAPP_USERNAME`, `WHATSAPP_PASSWORD`,
  `WHATSAPP_NUDGE_TEMPLATE_ID`, `WHATSAPP_ESCALATION_TEMPLATE_ID`, `STORAGE_ENDPOINT`, `STORAGE_ACCESS_KEY`,
  `STORAGE_SECRET_KEY`, `STORAGE_BUCKET`, `STORAGE_PUBLIC_BASE_URL`

### Daily and weekly report delivery mode (DOCUMENT | LINK)

`NOTIFICATIONS_DAILY_REPORT_DELIVERY_MODE` — both paths in
`GlificWhatsAppSender.sendDailyReportHsm`, behind the `WhatsAppSender` port. `storage.public-base-url`
must be public and anonymously readable either way.

- `DOCUMENT` (the Java fallback; `application.yml` sets `LINK`) — two-step media send with
  `params = [officerName, reportDate]` (weekly: the week start), unlike the escalation's `[]`. Meta fetches
  `storage.public-base-url` itself, which
  the India-only firewall in front of the production object store blocks, unless the external delivery
  store is enabled, in which case Meta fetches that store's copy.
- `LINK` (the configured default) — one `sendHsmMessage` with a "View Report" button, no media step. `parameters =
[officerName, reportDate (dd-MM-yyyy), urlSuffix]` — the URL suffix must come **last**. The
  button's prefix is frozen at Meta approval and must equal `storage.public-base-url` + `/`, so each
  environment needs its own approved template (`WHATSAPP_DAILY_REPORT_SO_LINK_TEMPLATE_ID`); set
  `DAILY_REPORT_LINK_BUTTON_BASE_URL` to have that checked at startup.
- Weekly: the same two modes in `sendWeeklyReportHsm`, by `NOTIFICATIONS_WEEKLY_REPORT_DELIVERY_MODE` (default
  `LINK`, also the Java fallback), with their own templates (`WHATSAPP_WEEKLY_REPORT_SO_TEMPLATE_ID` /
  `_SO_LINK_TEMPLATE_ID`). LINK's `{{2}}` is the week start; the document is named `<caption> <weekStart> to <weekEnd>`.

### Delivery ledger

Every outbound message is recorded in `<tenant>.notification_table` (or `common_schema.notification_table`
when it has no tenant) by `NotificationLedger` — V63 reshaped the table. A send opens its row before
calling the provider and closes it with the answer; provider status arrives by pull (WhatsApp reconcile,
`NotificationStatusSweepService`) and push (`POST /api/v1/message/delivery-receipts/{providerId}`).
The ledger never throws into a send, stores no address or message text, and is off unless
`NOTIFICATIONS_LEDGER_ENABLED`. A new send path must record itself — `NotificationEventRouterTest`
fails until it does. Details: `docs/notification-delivery-ledger.md`.

### Situation report layouts (`SITUATION_REPORT_LAYOUT`)

A GENERIC tenant config key, written through `PUT /api/v1/tenants/{id}/config` and validated by
tenant-service's `SituationReportLayoutValidator`, sets who receives the daily and weekly reports
(`TenantConfigService.findReportRecipientRoles`) and what each role's PDF shows (message-service
`ReportLayoutResolver` → `LayoutPdfRenderer`). No row, or no block for a report, means the env roles and the
built-in layouts in `message-service/src/main/resources/report-layouts/`. A role without a layout is skipped
(`SKIPPED_NO_LAYOUT`); an unusable row falls back to the built-ins (ERROR + `report.layout.fallback`). Deploy
analytics → message → tenant. Details: `docs/situation-report-layouts.md`.

### Privacy rule

Phone numbers are PII — log them only at `DEBUG` level. Never include raw phone numbers in
`INFO`/`WARN`/`ERROR` log statements.

## Reading-below-previous check (`TENANT_READING_BELOW_PREVIOUS_CHECK`)

telemetry-service's `ReadingBelowPreviousGuard`: a BFM or ELM reading lower than the scheme's last
confirmed reading before its day (same channel and register). Mode `OFF` | `AUDIT` | `ENFORCE`: the
tenant's key, else the system's `READING_BELOW_PREVIOUS_CHECK`, else `OFF`; an unreadable value means
`OFF`. `AUDIT` only logs and counts `reading_below_previous`; `ENFORCE` rejects and files
`READING_LESS_THAN_PREVIOUS`. Checked on WhatsApp photo, typed and update-previous readings and partner API
POST and PUT, lenient-ingestion readings included; skipped for meter replacements. Officer corrections, quarantine release,
backfill and reset are never checked: they fix bad baselines. Only WhatsApp replies may carry the values,
never an API response. `@InjectMocks` tests of `BfmReadingService` or `MeterReadingConversationService`
need `@Mock ReadingBelowPreviousGuard`. Details: `docs/anomaly-flows.md`.

## Public dashboard layouts (`DASHBOARD_LAYOUT`)

A GENERIC, **public** tenant config key: per dashboard level (`LGD_1..6`, `DEPARTMENT_1..6`), which
widgets the public dashboard shows, in rows of 1-3 columns, with a few options. Written through
`PUT /api/v1/tenants/{id}/config`, read anonymously through `GET .../config/public`, drawn by the frontend.
No row, a level left out, or `{"useDefault": true}` means the frontend's built-in layout; PUT
`{"version": 1}` to reset. tenant-service's `DashboardLayoutValidator` lists every problem it finds in one
400 (but at most 50 unknown properties, and a wrong-type value fails binding first, alone, so a fixed PUT
can still show new problems) and accepts a level only if the tenant's `location_config_master_table` has
it (no tenant has a level 6 today).
Widget types and options stay strings and JSON in the DTOs, so a stored value an older tenant-service
doesn't know still binds and never breaks the tenant's public config. The catalogue
(`enums/dashboardlayout`) has a copy in the frontend: add to the frontend and deploy it first. Shared
fixtures: `tenant-service/src/test/resources/dashboard-layouts/`. Details: `docs/dashboard-layouts.md`.

## State master-data sync (JJM Brain)

`scheme-service` package `statesync` pulls the state's master data and reconciles it into the tenant
schema. Off unless `STATE_SYNC_ENABLED=true`; `STATE_SYNC_MODE=DRY_RUN` (default) rolls every write back
and only records counts + issues. Crons (`STATE_SYNC_DELTA_CRON` hourly, `STATE_SYNC_FULL_CRON` nightly,
IST) fire on every replica; the RUNNING row in `common_schema.state_sync_run_table` (partial unique
index, V64) is the cross-pod lock, so exactly one runs. Upstream sits behind the `StateMasterDataSource`
port (adapter `JjmBrainClient`). LGD nodes are matched, never created (no national `lgd_code` upstream);
department nodes are created/re-parented. Nothing is hard-deleted: links JJM drops are retired, and a coded
scheme missing from two full runs is retired only with `STATE_SYNC_RETIRE_MISSING_SCHEMES=true`. Plan, JJM's
answers and what is still open: `docs/jjm-brain-sync-plan.md`.

## Testing Approach

**Always follow Test-Driven Development (TDD)** for all new code in this repository.

### Rules

1. **Write tests before or alongside implementation** — no production code ships without a corresponding test.
2. **Integration tests use Testcontainers** — use `org.testcontainers:postgresql` for real database assertions;
   never mock the database in integration tests.
3. **Unit tests use Mockito only** — no Spring context for pure business-logic tests
   (`@ExtendWith(MockitoExtension.class)`); fast and side-effect-free.
4. **External HTTP APIs use WireMock** — use `spring-cloud-contract-wiremock` to stub the WhatsApp
   provider and any other HTTP dependencies; never call real external services in tests.
5. **Disable infrastructure in test application.properties** — set `spring.flyway.enabled=false`,
   `eureka.client.enabled=false`, `spring.kafka.admin.fail-fast=false` and override datasource via
   `@DynamicPropertySource` from the Testcontainer.
6. **Suppress `@PostConstruct` side effects** — use `@MockBean` for beans that perform network calls on
   startup (e.g. `GlificAuthService`) in tests that don't exercise those beans.
7. **Privacy in tests** — test phone numbers must use the `91XXXXXXXXXX` format but must not be real numbers;
   do not log them at INFO level even in test helpers.

### Test structure per service

```text
src/test/
├── java/org/arghyam/jalsoochak/<service>/
│   ├── repository/    # @SpringBootTest + Testcontainers (JdbcTemplate/SQL queries)
│   ├── service/       # Mockito unit tests + Testcontainers where real DB needed
│   └── channel/       # Mockito unit tests + WireMock for HTTP clients
└── resources/
    ├── application.properties   # overrides that disable external dependencies
    └── sql/test-schema.sql      # minimal schema for Testcontainer init script
```

### Running tests

```bash
# Run all tests for a service (requires Docker for Testcontainers)
cd backend/<service-name>
mvn test

# Run a single test class
mvn test -Dtest=NudgeRepositoryIntegrationTest
```
