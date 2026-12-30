# JalSoochak V2 — API Endpoints Reference

Every endpoint the services expose, per service, with who may call it. Interactive docs: the gateway's
aggregated Swagger UI at `/swagger-ui.html` (each service's OpenAPI document is at `/v3/api-docs`).

---

## Conventions

### Reaching a service

All paths are `/api/v1/...`. Through the api-gateway (port 8080) each one is reachable two ways: flat
(`/api/v1/...`) or prefixed with the service slug (`/user`, `/tenant`, `/scheme`, `/telemetry`,
`/message`, `/analytics`), which the gateway strips. The gateway also maps `/api/v1/tenant/staff` and
`/api/v1/tenant/staff/counts/by-role` onto user-service's `/api/v1/tenant/user/staff...`.

The gateway checks the JWT on every path the owning service doesn't publish anonymously, and denies
`/<service>/actuator/**` to everyone. With `RATE_LIMIT_ENABLED=true` it rate-limits per user, or per IP
for anonymous callers: `/auth/staff/otp*` at 1 req/s (burst 5), the rest of `/auth/**` at 2 req/s
(burst 10), everything else at 20 req/s (burst 40).

Ingress routes telemetry-service's webhook, partner and operations traffic straight to the service, so
those routes have their own credentials (see *Telemetry*). Don't assume a path is behind the gateway.

### Auth column

| Value | Meaning |
|-------|---------|
| Public | No token |
| JWT | Any valid Keycloak token (`jalsoochak-realm`) |
| SU / SA / SSA | Roles `SUPER_USER` / `STATE_ADMIN` / `SUPER_STATE_ADMIN` |
| SO/SDO | `user_type` `SECTION_OFFICER` or `SUB_DIVISIONAL_OFFICER` |
| own tenant | The tenant named in the request must be the token's `tenant_state_code`; `SUPER_USER` may name any |
| `X-Webhook-Token` / `X-Api-Key` / `X-Internal-Token` | Telemetry credentials, not a JWT |

### Response envelopes

| Service | Success body |
|---------|--------------|
| user, tenant | `{ status, message, data }`; errors `ApiErrorResponseDTO` (with `fieldErrors` on validation) |
| scheme | The DTO itself (pages as `PageResponseDTO`) |
| analytics | `{ success, data }`; `/escalations` and `/anomalies` return `{ success, page, limit, totalCount, escalations \| anomalies }` |
| telemetry | `{ success, data }` (webhooks return the chatbot's message payload) |

Pages (`PageResponseDTO`) are `{ content, totalElements, totalPages, size, number }`.

### Pagination

| Where | Parameters | Rules |
|-------|------------|-------|
| user-service | `page` (0-based, default `0`), `size` (default `20`) | Validated: `page >= 0`, `size` 1–100, else `400` naming the parameter. `/tenant/user/staff` calls it `limit`. `/pump-operators/by-scheme` paginates only when `page` or `size` is sent; `/pump-operators/by-scheme/reading-compliance` caps `page` at 50 |
| tenant-service `GET /tenants` | `page` (default `0`), `size` (default `10`) | Validated: `size` 1–100 |
| scheme-service `/scheme/schemes*` | `page` (default `0`), `limit` (default `20`) | Clamped, not rejected: `page >= 0`, `limit` 1–100, answering `200` |
| analytics `/escalations`, `/anomalies`, `/schemes/dashboard` | `page_number` (1-based, default `1`), `limit` (default `10`) | `/schemes/region-report` uses `page_number` + `count`; `/critical-schemes` and `/continuous-schemes` take `page` + `limit` with `list=true` |

---

## Auth & Users (`user-service` · port 8082)

### Authentication

| Method | Endpoint | Auth | Description |
|--------|----------|------|-------------|
| POST | `/api/v1/auth/login` | Public | Email + password (+ optional `captchaToken`). Body `data`: `access_token`, `token_type`, `expires_in`, `tenant_id`, `tenant_code`, `user_role`, `person_id`, `name`, `phone_number` (null fields omitted); the refresh token is set as the HttpOnly `refresh_token` cookie |
| POST | `/api/v1/auth/refresh` | Public | New access token from the `refresh_token` cookie |
| POST | `/api/v1/auth/logout` | Public | Revoke the `refresh_token` cookie |
| GET | `/api/v1/auth/invites?token=` | Public | Invite token metadata |
| POST | `/api/v1/auth/invites/activate` | Public | Activate an account from an invite; returns tokens |
| POST | `/api/v1/auth/forgot-password` | Public | Send the reset-password email |
| POST | `/api/v1/auth/reset-password` | Public | Reset the password with the emailed token |
| POST | `/api/v1/auth/staff/otp` | Public | Request a staff login OTP (`phoneNumber`, `tenantCode`, optional `captchaToken`), sent on WhatsApp; returns the OTP length. `400` for an admin's number (admins sign in with email). `404` for an unknown number, tenant or unavailable tenant (identical); ineligible accounts get the same `200` as success |
| POST | `/api/v1/auth/staff/otp/verify` | Public | Verify the OTP; returns tokens |

### Users (admin accounts)

| Method | Endpoint | Auth | Description |
|--------|----------|------|-------------|
| GET | `/api/v1/users/me` | JWT | Own profile |
| PATCH | `/api/v1/users/me` | JWT | Update own first name, last name, phone |
| PATCH | `/api/v1/users/me/password` | JWT | Change own password |
| POST | `/api/v1/users/invitations` | SU, SA | Invite a `SUPER_USER` or `STATE_ADMIN` by email |
| GET | `/api/v1/users/super-users?status=&page=&size=` | SU | List super users |
| GET | `/api/v1/users/state-admins?tenantCode=&status=&name=&page=&size=` | SU, SA | List state admins (`tenantCode` optional for SU) |
| GET | `/api/v1/users/{id}` | SU, SA (own tenant) | User by id |
| PATCH | `/api/v1/users/{id}` | SU, SA (own tenant) | Update user by id |
| POST | `/api/v1/users/{id}/deactivate` | SU, SA (own tenant) | Deactivate |
| POST | `/api/v1/users/{id}/activate` | SU, SA (own tenant) | Activate |
| POST | `/api/v1/users/{id}/invitations` | SU, SA (own tenant) | Resend the invite email |

### Tenant staff

| Method | Endpoint | Auth | Description |
|--------|----------|------|-------------|
| GET | `/api/v1/tenant/user/staff?tenantCode=&page=&limit=&sortBy=&sortDir=&role=&status=&name=` | SU, SA, SSA (own tenant) | List staff |
| GET | `/api/v1/tenant/user/staff/counts/by-role?tenantCode=&status=&name=` | SU, SA, SSA (own tenant) | Staff counts per role |
| PUT | `/api/v1/tenant/user/staff/{id}/role` | SA | Change a staff member's role (`{tenantCode, newRole}`) |
| POST | `/api/v1/tenant/user/staff/{id}/deactivate?tenantCode=` | SU, SA | Deactivate a staff member |
| POST | `/api/v1/tenant/user/staff/{id}/activate?tenantCode=` | SU, SA | Reactivate a staff member |
| POST | `/api/v1/tenant/user/staff/reports?tenantCode=&format=CSV` | SA (own tenant) | Staff export; optional body `{roles, status, name}` (the list's filters), cached per data version |
| POST | `/api/v1/tenant/user/welcome?tenantCode=` | SU, SA | Queue WhatsApp welcome messages: `{roles, type, onboardedAfter?, onboardedBefore?}` |

### Bulk upload

Multipart `file`. The gateway and Spring Security require a valid token; `UploadAuthService` then requires
`STATE_ADMIN` or `SUPER_STATE_ADMIN`, and a `tenant_state_code` claim matching `X-Tenant-Code`.

| Method | Endpoint | Auth | Description |
|--------|----------|------|-------------|
| POST | `/api/v1/state-admin/pump-operators/upload` | SA, SSA | Bulk upload pump operators (CSV/XLSX) |
| POST | `/api/v1/state-admin/user-scheme-mappings/upload` | SA, SSA | Bulk upload user–scheme mappings (CSV/XLSX) |

### Pump operators and officer scope

Three `GET`s are public for the village dashboard. Every other route needs a JWT and is scoped by
`PumpOperatorAccessGuard`: the tenant comes from the token (a different `tenantCode` is `403`; only
SU/SSA may name one), tenant admins see the whole tenant, a staff officer sees only their own schemes,
those schemes' operators and their own person record, and pump operators are refused. Out-of-scope ids
answer `404`, not `403`.

| Method | Endpoint | Auth | Description |
|--------|----------|------|-------------|
| GET | `/api/v1/pumpoperator/pump-operators/by-uuid/{uuid}?tenantCode=&schemeId=&startDate=&endDate=` | Public | Operator detail by UUID |
| GET | `/api/v1/pumpoperator/pump-operators/by-scheme?tenantCode=&schemeId=&schemeIds=&schemeName=&page=&size=` | Public | Operators grouped by scheme (at most 25 `schemeIds`) |
| GET | `/api/v1/pumpoperator/pump-operators/by-scheme/reading-compliance?tenantCode=&schemeId=&pumpOperatorId=&startDate=&endDate=&page=&size=` | Public | Reading compliance within a scheme |
| GET | `/api/v1/pumpoperator/pump-operators/{id}?schemeId=&startDate=&endDate=` | JWT, scoped | Operator detail by id |
| GET | `/api/v1/pumpoperator/pump-operators/{id}/reading-compliance` | JWT, scoped | One operator's reading compliance |
| GET | `/api/v1/pumpoperator/pump-operators/{id}/details-with-compliance` | JWT, scoped | Detail + compliance |
| GET | `/api/v1/pumpoperator/pump-operators/{id}/readings?page=&size=&sortBy=&sortDir=&schemeName=` | JWT, scoped | One operator's readings |
| GET | `/api/v1/pumpoperator/pump-operators/reading-compliance?page=&size=` | Tenant admin | Compliance for every operator in the tenant |
| GET | `/api/v1/pumpoperator/person/{personId}/schemes?page=&size=&sortBy=&sortDir=&schemeName=` | JWT, scoped | Schemes assigned to an officer |
| GET | `/api/v1/pumpoperator/person/{personId}/schemes/count?schemeName=` | JWT, scoped | Count of those schemes |
| GET | `/api/v1/pumpoperator/person/{personId}/pump-operators?page=&size=&sortBy=&sortDir=&name=&status=&durationDays=&start_date=&end_date=` | JWT, scoped | Operators on an officer's schemes, with metrics |
| GET | `/api/v1/pumpoperator/schemes/{schemeId}/details` | JWT, scoped | Scheme details with reporting |
| GET | `/api/v1/pumpoperator/schemes/{schemeId}/reading-submissions?page=&size=` | JWT, scoped | A scheme's reading submissions |

---

## Tenants (`tenant-service` · port 8081)

"own tenant" here is the path's `{tenantId}`: SU, or SA of that tenant.

### Tenant lifecycle

| Method | Endpoint | Auth | Description |
|--------|----------|------|-------------|
| POST | `/api/v1/tenants` | SU | Create a tenant and provision its schema (refused for a second tenant in single-tenant mode) |
| GET | `/api/v1/tenants?page=&size=&status=&search=` | Public | Paginated tenant list; `status` is a `TenantStatusEnum` name, `search` a partial name |
| GET | `/api/v1/tenants/summary` | SU | Counts by status |
| PUT | `/api/v1/tenants/{tenantId}` | SU | Update the tenant's status |
| POST | `/api/v1/tenants/{tenantId}/deactivate` | SU | Set the tenant `INACTIVE` |
| POST | `/api/v1/tenants/api-token` | SA | Issue (create-or-replace) the caller's tenant's partner-ingestion `X-Api-Key` |

### Configuration, branding and locations

| Method | Endpoint | Auth | Description |
|--------|----------|------|-------------|
| GET | `/api/v1/tenants/{tenantId}/config?keys=` | SU, SA (own tenant) | Tenant config, optionally only `keys` |
| PUT | `/api/v1/tenants/{tenantId}/config` | SU, SA (own tenant) | Set config keys (validated per key, e.g. `DASHBOARD_LAYOUT`, `SITUATION_REPORT_LAYOUT`) |
| GET | `/api/v1/tenants/{tenantId}/config/status` | SU, SA (own tenant) | Which required keys are configured |
| GET | `/api/v1/tenants/{tenantId}/config/public` | Public | The public subset of the config |
| PUT | `/api/v1/tenants/{tenantId}/logo` | SU, SA (own tenant) | Set the logo: multipart `file` or `url`, exactly one |
| GET | `/api/v1/tenants/{tenantId}/logo` | Public | The logo, proxied from object storage |
| GET | `/api/v1/tenants/{tenantId}/location-hierarchy/{hierarchyType}` | Public | Hierarchy levels (`LGD` or `DEPARTMENT`) |
| GET | `/api/v1/tenants/{tenantId}/location-hierarchy/{hierarchyType}/edit-constraints` | SU, SA (own tenant) | Whether levels may be added or removed |
| PUT | `/api/v1/tenants/{tenantId}/location-hierarchy/{hierarchyType}` | SU, SA (own tenant) | Update the hierarchy levels |
| GET | `/api/v1/tenants/{tenantId}/locations/{hierarchyType}?parentId=` | Public | Child locations of `parentId` (root when omitted) |

### Messaging providers

`{channel}` is `EMAIL` or `SMS`. Credentials are stored only through `/secrets` and never returned.

| Method | Endpoint | Auth | Description |
|--------|----------|------|-------------|
| PUT | `/api/v1/tenants/{tenantId}/messaging-providers` | SU, SA (own tenant) | Set provider settings; a channel left out keeps its settings |
| GET | `/api/v1/tenants/{tenantId}/messaging-providers` | SU, SA (own tenant) | Settings and secret status |
| DELETE | `/api/v1/tenants/{tenantId}/messaging-providers/{channel}` | SU, SA (own tenant) | Delete a channel's settings |
| PUT | `/api/v1/tenants/{tenantId}/messaging-providers/{channel}/secrets` | SU, SA (own tenant) | Set a channel's secrets |
| GET | `/api/v1/tenants/{tenantId}/messaging-providers/{channel}/secrets` | SU, SA (own tenant) | Which secrets are set (never the values) |
| DELETE | `/api/v1/tenants/{tenantId}/messaging-providers/{channel}/secrets` | SU, SA (own tenant) | Delete a channel's secrets |

### System

| Method | Endpoint | Auth | Description |
|--------|----------|------|-------------|
| GET | `/api/v1/system/config?keys=` | SU | Platform-wide defaults |
| PUT | `/api/v1/system/config` | SU | Set platform-wide defaults |
| GET | `/api/v1/system/channels` | SU, SA | Channel codes enabled platform-wide, for tenant configuration |
| POST | `/api/v1/system/messaging-secrets/rewrap` | SU | Re-wrap every tenant's data key under the current master key |
| POST | `/api/v1/system/messaging-secrets/tenants/{tenantId}/rotate` | SU | Rotate one tenant's data key |

---

## Schemes (`scheme-service` · port 8086)

| Method | Endpoint | Auth | Description |
|--------|----------|------|-------------|
| GET | `/api/v1/scheme/schemes?tenantCode=&page=&limit=&sortBy=&sortDir=&stateSchemeId=&schemeName=&workStatus=&operatingStatus=` | JWT (own tenant) | Schemes; the status filters take repeated or comma-separated values |
| GET | `/api/v1/scheme/schemes/mappings?tenantCode=&page=&limit=&sortBy=&sortDir=&schemeName=&workStatus=&operatingStatus=&villageLgdCode=&subDivisionName=` | JWT (own tenant) | Scheme–village mappings |
| GET | `/api/v1/scheme/schemes/counts/by-status?tenantCode=` | JWT (own tenant) | Total plus work- and operating-status breakdowns |
| GET | `/api/v1/scheme/schemes/yesterday-final-readings?tenantCode=&page=&limit=&schemeName=` | JWT (own tenant) | Each scheme's previous-day closing reading |
| GET | `/api/v1/scheme/schemes/{schemeId}/statuses?tenantId=` | JWT (own tenant) | A scheme's work and operating status |
| PATCH | `/api/v1/scheme/schemes/{schemeId}/status?tenantCode=` | SA (own tenant) | Update work and/or operating status |
| POST | `/api/v1/scheme/schemes/upload` | SA, SSA | Bulk upload schemes (multipart `file`); tenant from `X-Tenant-Code` |
| POST | `/api/v1/scheme/schemes/mappings/upload` | SA, SSA | Bulk upload scheme mappings; tenant from `X-Tenant-Code` |
| GET | `/api/v1/scheme/schemes/download` | SA, SSA | Link to the schemes report; tenant from `X-Tenant-Code` |
| GET | `/api/v1/scheme/schemes/mappings/download` | SA, SSA | Link to the mappings report; tenant from `X-Tenant-Code` |
| POST | `/api/v1/scheme/schemes/analytics-resync` | SA, SSA | Re-publish the `X-Tenant-Code` tenant's schemes to analytics |
| GET | `/api/v1/public/schemes/{schemeId}?tenantCode=` | JWT (own tenant) | One scheme. Authenticated despite the `public` prefix; no other parameter is read |

### State master-data sync

SU / SA / SSA, own tenant. Off unless `STATE_SYNC_ENABLED=true`: the two POSTs then answer `409`. See
`docs/jjm-brain-sync-plan.md`.

| Method | Endpoint | Description |
|--------|----------|-------------|
| GET | `/api/v1/scheme/state-sync/config?tenantCode=` | Effective flag, mode (`DRY_RUN`/`APPLY`) and crons. Always `200`: `"configured": false` (and no crons) when `STATE_SYNC_TENANT_CODE` is unset or names another tenant, the case where the other state-sync endpoints answer `404` |
| POST | `/api/v1/scheme/state-sync/runs?tenantCode=&kind={FULL\|DELTA}` | Start a run in the background → `202 {runId}`; `409` while another run holds the lock |
| POST | `/api/v1/scheme/state-sync/schemes/refresh?tenantCode=&ref={SCH-code\|IMIS id}` | Re-pull and reconcile one scheme now; returns the run's counts and issues |
| GET | `/api/v1/scheme/state-sync/runs?tenantCode=&limit=20` | Run history, newest first |
| GET | `/api/v1/scheme/state-sync/issues?tenantCode=&runId=&category=&limit=100&offset=0` | What a run declined to write (conflicts, unmatched villages, spared archives …) |
| GET | `/api/v1/scheme/state-sync/unmatched-schemes?tenantCode=&format={json\|csv}` | Our schemes the last successful full run did not find upstream: `NOT_IN_JJM` (never matched) and `NO_LONGER_LISTED` (code missing from the full list), with name, JJM code, IMIS / SMT ids and last reading date. `csv` downloads a file to review with the JJM team |

### Scheme status values

| `work_status` | | `operating_status` | |
|---|---|---|---|
| `1` | Ongoing | `0` | Non-Operative |
| `2` | Completed | `1` | Operative |
| `3` | Not Started | `2` | Partially Operative |
| `4` | Handed Over | | |

---

## Analytics (`analytics-service` · port 8087)

All `GET`. Dates are `yyyy-MM-dd`. `scale` is `day`, `week`, `month`, `quarter` or `year`. Region filters
are `lgd_id` / `department_id` (a region) or `parent_lgd_id` / `parent_department_id` (a parent and its
children), at most one of each pair. `scope` defaults to `current`.

### Public dashboard (anonymous)

| Endpoint | Parameters | Description |
|----------|------------|-------------|
| `/api/v1/analytics/schemes/dashboard` | `tenant_id`, `start_date`, `end_date`, parent region, `page_number`, `limit`, `sort_by`, `sort_dir` | Scheme counts by status plus the top schemes by reporting rate |
| `/api/v1/analytics/schemes/dashboard/download` | as above, no paging | The same as CSV |
| `/api/v1/analytics/critical-schemes` | `tenant_id`, region, `list`, `page`, `limit` | Schemes with no supply in the last N days |
| `/api/v1/analytics/continuous-schemes` | `tenant_id`, region, `start_date`, `end_date`, `list`, `page`, `limit` | Schemes that reported in the range |
| `/api/v1/analytics/scheme-regularity/average` | `tenant_id`, parent region, `scope`, `start_date`, `end_date` | Average scheme regularity |
| `/api/v1/analytics/scheme-regularity/periodic` | `tenant_id`, `start_date`, `end_date`, `scale`, region | Regularity per period |
| `/api/v1/analytics/scheme-regularity/periodic/national` | `start_date`, `end_date`, `scale` | National regularity per period; each bucket carries `totalSuppliedFhtcDays`¹ (`403` in single-tenant mode) |
| `/api/v1/analytics/reading-submission-rate` | `tenant_id`, parent region, `scope`, `start_date`, `end_date` | Reading submission rate |
| `/api/v1/analytics/submission-status` | `tenant_id`, `start_date`, `end_date`, region | Submission status summary |
| `/api/v1/analytics/submission-activity/hourly` | `tenant_id`, `start_date`, `end_date`, region | Submissions by hour of day |
| `/api/v1/analytics/water-quantity/region-wise` | `tenant_id`, `start_date`, `end_date`, parent region | Water quantity per child region |
| `/api/v1/analytics/water-quantity/periodic` | `tenant_id`, `start_date`, `end_date`, `scale`, region | Water quantity per period; each bucket carries `totalSuppliedFhtcDays`¹ |
| `/api/v1/analytics/water-supply/average-per-region` | `tenant_id`, parent region, `scope`, `start_date`, `end_date` | Average supply; `childRegions[]` and `currentRegion` carry `totalSuppliedFhtcDays`¹ |
| `/api/v1/analytics/outage-reasons` | `tenant_id`, `start_date`, `end_date`, parent region | Schemes per outage reason |
| `/api/v1/analytics/outage-reasons/periodic` | `tenant_id`, `start_date`, `end_date`, `scale`, region | Outage reasons per period |
| `/api/v1/analytics/tenant_data` | `tenant_id`, parent region, `start_date`, `end_date` | Tenant details for a parent area |
| `/api/v1/analytics/tenant_boundaries` | `tenant_id`, parent region | Boundary GeoJSON for a parent and its children |
| `/api/v1/analytics/onboarded-regions` | `tenant_id`, exactly one parent | A parent's onboarded children (phased rollout²) |
| `/api/v1/analytics/national/dashboard` | `start_date`, `end_date` | National aggregates; `stateWiseQuantityPerformance[]` carries `totalSuppliedFhtcDays`¹ |
| `/api/v1/analytics/national/dashboard/boundary` | — | State boundaries (GeoJSON) for the national map |
| `/api/v1/analytics/national/dashboard/boundary/district` | — | National outline + district boundaries (GeoJSON) |
| `/api/v1/analytics/national/onboarded-districts` | — | Every tenant's onboarded districts (phased rollout²) |

Every `national/*` route answers `403` in single-tenant mode.

### Authenticated (any JWT)

| Endpoint | Parameters | Description |
|----------|------------|-------------|
| `/api/v1/analytics/national/dashboard/district` | `start_date`, `end_date` (optional) | National dashboard per district; `districts[]` carries `totalSuppliedFhtcDays`¹ |
| `/api/v1/analytics/schemes/status-count` | `tenant_id`, region | Scheme counts by work and operating status |
| `/api/v1/analytics/schemes/region-report` | `tenant_id`, `start_date`, `end_date`, parent region, `page_number`, `count`, `output_format` (`json`/`csv`) | Every scheme with status, regularity, submission rate and days |
| `/api/v1/analytics/non-submission-reasons` | `tenant_id`, `start_date`, `end_date`, parent region | Schemes per non-submission reason |
| `/api/v1/analytics/tenant_performance_score` | `tenant_id`, parent region, `start_date`, `end_date` | Average performance score for a boundary |
| `/api/v1/analytics/operator-attendance` | `uuid`, `start_date`, `end_date` | A pump operator's day-wise attendance |
| `/api/v1/analytics/escalations/statuses` | — | Escalation status values |
| `/api/v1/analytics/anomalies/statuses` | — | Anomaly status values |
| `/api/v1/analytics/meter-readings` | `tenant_id`, `scheme_id`, `start_date`, `end_date` | Raw meter-reading facts for one scheme; note `start_date` must be **after** `end_date` |
| `/api/v1/analytics/scheme-performance` | `tenant_id`, `schemeId` | Raw scheme-performance facts |
| `/api/v1/analytics/schemes` | `tenantId` | Raw scheme dimension rows (all tenants when omitted) |
| `/api/v1/analytics/tenants` | — | Raw tenant dimension rows |

### Section / Sub-Divisional Officer

Scoped to the schemes mapped to the caller (from the token's `sub`).

| Endpoint | Parameters | Description |
|----------|------------|-------------|
| `/api/v1/analytics/officer/dashboard` | `start_date`, `end_date` | Escalation, anomaly, scheme and water totals |
| `/api/v1/analytics/escalations` | `page_number`, `limit`, `escalation_type`, `scheme_id`, `scheme_name`, `resolution_status`, `start_date`, `end_date` | Paginated escalations |
| `/api/v1/analytics/anomalies` | `page_number`, `limit`, `start_date`, `end_date`, `anomaly_type`, `scheme_name`, `status` | Paginated anomalies |
| `/api/v1/analytics/critical-schemes/user` | `list`, `page`, `limit` | Critical schemes |
| `/api/v1/analytics/continuous-schemes/user` | `start_date`, `end_date`, `list`, `page`, `limit` | Continuous schemes |
| `/api/v1/analytics/submission-status/user` | `start_date`, `end_date` | Submission status |
| `/api/v1/analytics/non-submission-reasons/user` | `start_date`, `end_date` | Non-submission reasons |
| `/api/v1/analytics/outage-reasons/user` | `start_date`, `end_date` | Outage reasons |

¹ `totalSuppliedFhtcDays` is the LPCD denominator: each scheme's achieved FHTC summed over the days it
supplied water. LPCD = litres ÷ (`totalSuppliedFhtcDays` × persons per household), so schemes that did not
supply add no households. `totalAchievedFhtcCount` is still the region's household total.

² Phased rollout, off unless `PHASED_ROLLOUT_ENABLED=true`. With it on, any `/api/v1/analytics/**` request
whose `lgd_id`, `parent_lgd_id`, `department_id` or `parent_department_id` names a region that isn't
onboarded returns `404` with `{timestamp, status, error, message: "Region not found"}`, the
`GlobalExceptionHandler` shape rather than the `{success, data}` envelope. Responses for onboarded regions
are unchanged. `onboarded-regions` returns `{tenantId, parentLgdId, parentDepartmentId, phasedRollout,
onboardedChildIds}`: with the switch off, `phasedRollout` is `false` and `onboardedChildIds` is `null`,
meaning every region is onboarded. Its `400` uses the same handler shape: not exactly one parent or, with
the switch on, a parent the tenant doesn't have. With the switch off the parent isn't looked up, so an
unknown one gets `200`. `national/onboarded-districts` returns `{phasedRollout, tenants: [{tenantId,
onboardedDistrictIds}]}`: each state's `onboarded-regions` answer for its districts, in one request. A
tenant that isn't listed has none; with the switch off, `tenants` is `null`. Swagger lists the `404` on
every operation that takes one of the four region params. Rule and runbook: `docs/phased-rollout.md`.

---

## Telemetry (`telemetry-service` · port 8084)

Ingress routes these straight to the service, and the gateway passes `/api/v1/telemetry/**` through
without a JWT check except `/staff/**`. Each family has its own credential:

| Family | Credential |
|--------|------------|
| Partner ingestion (`/readings`, `/readings/formats/{format}`, `/readings/reset-latest`) | `X-Api-Key`, issued per tenant by `POST /api/v1/tenants/api-token` |
| Chatbot webhooks (28 routes, listed in `WebhookRoutes`) | `X-Webhook-Token` |
| SO/SDO corrections (`/staff/**`) | The officer's JWT, checked by the service |
| Operations (`/internal/**`) | `X-Internal-Token` + `X-Tenant-Code` |

### Partner ingestion

| Method | Endpoint | Description |
|--------|----------|-------------|
| POST | `/api/v1/telemetry/readings` | Submit a reading |
| PUT | `/api/v1/telemetry/readings` | Correct a submitted reading |
| POST | `/api/v1/telemetry/readings/formats/{format}` | Submit a reading in a registered partner format (`canonical` is the built-in one) |
| POST | `/api/v1/telemetry/readings/reset-latest` | Reset the operator's latest reading, whatever its date (`{contactId}`) |

#### The optional `channel` parameter

`POST /readings` and `POST /readings/formats/{format}` accept an optional `channel` on the request body:
`BFM`, `ELM`, `PDU`, `IOT` or `MAN`, case-insensitive, blank treated as absent. It names the equipment the
reading came from and overrides the submitting operator's stored channel preference; omitted, the
preference decides and falls back to `BFM`, which is what every caller did before the field existed.

An unsupported value returns `400` with `errorCode: CHANNEL_NOT_SUPPORTED`. `PUT /readings` and
`PATCH /staff/schemes/{id}/yesterday-final-reading` do not take it — a correction keeps the channel
recorded when the reading was first submitted.

#### The optional `reading_unit` parameter

`POST /readings`, `POST /readings/formats/{format}` and `PUT /readings` accept an optional `reading_unit`
(`PUT` also accepts `readingUnit`): the unit `confirmed_reading` is given in. The value is converted to the
channel's standard unit before it is stored, except a kVAh value (below). Omitted or blank,
`confirmed_reading` is taken to be in the standard unit, which is what every caller sent before the field
existed.

| Channel | Accepted `reading_unit` | Also accepted | Standard unit |
|---------|-------------------------|---------------|---------------|
| BFM | `m3`, `kL`, `L` | `m³` for `m3`; `litre`, `liter` for `L` | `m3` |
| ELM | `kW.h`, `kV.A.h` | `kWh` for `kW.h`; `kVAh` for `kV.A.h` | `kW.h` |
| PDU | `min`, `h` | `hr` for `h` | `min` |
| IOT, MAN | none | none | none |

Only these spellings are accepted. An alternative spelling is stored as the unit it stands for, so `kWh`
is stored as `kW.h` and `kVAh` as `kV.A.h`. Case and surrounding whitespace are ignored, but other
spellings, such as plurals like `litres` or `hrs`, are rejected rather than guessed at. The channel is the
one the reading is recorded under: on `POST`, the declared `channel` or else the operator's stored
preference; on `PUT`, the channel of the reading being corrected.
`PATCH /staff/schemes/{id}/yesterday-final-reading` does not take a unit; its value is always in `m3`.

**kVAh readings.** An electricity meter may show apparent energy (kVAh) instead of, or as well as, active
energy (kWh). Each is its own running total, or register, so a kVAh value is stored in kVAh as the meter
shows it, and analytics turns the day's kVAh increase into kWh with the scheme's pumps' power factor. A
reading is compared only with earlier readings on the same register. The day a scheme moves from one
register to the other is treated like a new meter's first day: its water is what another channel measured
that day, or else 0.

**Corrections.** A `PUT` with no `reading_unit` is in the unit the corrected reading is stored in: kVAh for
a kVAh reading, and the channel's standard unit for every other, so a BFM reading sent in `L` is corrected
in `m3`. A declared `reading_unit` wins, except that a reading read from a photo can't be moved to the
other register: its OCR value stays in the unit the photo was read in.

**Photos.** A photo sent without `confirmed_reading` is stored in the unit OCR read it in: `m3` for BFM,
and `kW.h` or `kV.A.h` for ELM, whichever the meter shows. A `reading_unit` sent with it may only be one of
those units, and on ELM it must be the one the photo shows.

**Responses.** `meterReading` and `lastConfirmedReading` are in the unit the reading is stored in, so kVAh
for a kVAh reading; the response does not name it. `GET /api/v1/analytics/meter-readings` returns each
reading's `submittedUnit`, the unit it was sent in (null when none was recorded); its `confirmedReading`
and `extractedReading` are in kVAh when that is `kV.A.h`, and in the channel's standard unit otherwise.

Both errors below return `400`:

- `READING_UNIT_NOT_SUPPORTED` — `reading_unit` is not one of the channel's units (any value, for IOT and
  MAN), or a photo sent without `confirmed_reading` names a unit OCR doesn't read (`L` or `kL`), or one
  other than the unit the photo shows. The last is found only after the photo is read. On `PUT`, also a
  unit on the other register from a reading read from a photo.
- `IMAGE_NOT_SUPPORTED_FOR_CHANNEL` — `POST` only. A photo (`reading_url`) sent without
  `confirmed_reading`, on a channel that can't read photos: PDU, IOT and MAN, and ELM when no OCR provider
  is configured for the tenant's electric meters. A photo sent with `confirmed_reading` is accepted on
  every channel; the photo is kept and not read.

#### PDU limits

A PDU reading is how long the pumps ran, and a day has 1,440 minutes. On `POST /readings`,
`POST /readings/formats/{format}` and `PUT /readings`, and on WhatsApp, a PDU value is refused when:

- it is longer than 1,440 minutes on its own, or
- the scheme's PDU readings on that day would add up to more than 1,440 minutes with it. A `PUT` replaces
  the corrected reading's old value, so only the scheme's other readings that day count.

Both return `400` with `errorCode: ABNORMAL_READING`, and nothing is stored.

### Chatbot webhooks

Called by the WhatsApp chatbot platform at each flow step, never by the frontend. Every one is a `POST`
and needs `X-Webhook-Token`; a missing or wrong token gets `401 {"success":false,"message":"Unauthorized"}`.
The accepted tokens are configured as comma-separated SHA-256 hex hashes in
`TELEMETRY_WEBHOOK_AUTH_TOKEN_HASHES`. `TELEMETRY_WEBHOOK_AUTH_MODE` is `ENFORCE` by default (it refuses to start with no token configured);
`AUDIT` is the kill switch and `OFF` is for local development. Adding a route to a `@WebhookRoute`
controller without listing it in `WebhookRoutes` fails the build (`WebhookRouteCoverageTest`).

| Endpoint | Description |
|----------|-------------|
| `/api/v1/telemetry/intro` | Flow entry: resolve the contact, send the intro |
| `/api/v1/telemetry/closing` | Closing message |
| `/api/v1/telemetry/trigger-welcome-message` | Onboarding message for a newly registered operator |
| `/api/v1/telemetry/language/selection` | Language menu |
| `/api/v1/telemetry/selected/language` | Save the chosen language |
| `/api/v1/telemetry/channel/selection` | Channel menu |
| `/api/v1/telemetry/selected/channel` | Save the chosen channel |
| `/api/v1/telemetry/schemes` | The schemes the operator is mapped to |
| `/api/v1/telemetry/scheme/selected` | Save the chosen scheme |
| `/api/v1/telemetry/item/selection` | Item menu |
| `/api/v1/telemetry/selected/item` | Save the chosen item |
| `/api/v1/telemetry/take-meter-reading` | Take-meter-reading prompt |
| `/api/v1/telemetry/readings/whatsapp` | Meter photo submission; answers with a job ack, OCR runs asynchronously |
| `/api/v1/telemetry/manual-reading` | Typed meter reading |
| `/api/v1/telemetry/location` | Geotag the reading; the response carries `locationMismatch` ([location-affinity-check.md](../docs/location-affinity-check.md)) |
| `/api/v1/telemetry/update-previous-reading` | Correct the previous reading |
| `/api/v1/telemetry/reject-latest-reading` | The operator rejects the value read from their photo; resets only today's reading |
| `/api/v1/telemetry/meter-change` | Meter-change prompt |
| `/api/v1/telemetry/meter/meter-change` | Meter-change reasons (JSON list) |
| `/api/v1/telemetry/meter/meter-change/submit` | Save the meter-change reason |
| `/api/v1/telemetry/issue-report` | Issue-report prompt |
| `/api/v1/telemetry/issue-report/reason-types` | The nudge flow's reason menu: 1 no reading submission, 2 no water supply (fixed order) |
| `/api/v1/telemetry/issue-report/submit` | Save the issue report |
| `/api/v1/telemetry/issue-report/telemetry` | Telemetry issue-report prompt |
| `/api/v1/telemetry/issue-report/telemetry/submit` | Save the telemetry issue report |
| `/api/v1/telemetry/meter/issue-report` | Telemetry issue-report reasons (JSON list) |
| `/api/v1/telemetry/others` | "Other issue" prompt |
| `/api/v1/telemetry/others/submitted` | Save the "other issue" text |

### SO/SDO Fix-readings save

`PATCH /api/v1/telemetry/staff/schemes/{schemeId}/yesterday-final-reading[?date=yyyy-MM-dd]`

Takes `Authorization: Bearer <token>` from a section or sub-divisional officer
(`USER_TYPE_SECTION_OFFICER`, `USER_TYPE_SUB_DIVISIONAL_OFFICER`), validated by telemetry-service against
`KEYCLOAK_ISSUER_URI`. That defaults to the production realm: set it to the environment's own realm
everywhere else, or every call gets `401`. The tenant comes from the token's
`tenant_state_code` and the officer from its `sub`, which must be the `user_table.uuid` of an active,
undeleted user mapped to the scheme. The body is `{ "reading": <m3, greater than 0> }`; `date` targets
that day's latest BFM reading instead of the scheme's latest. The corrected row is recorded as reported via
`WEB` (`channel_master_table` id 10, V66).

| Status | When | Body |
|--------|------|------|
| `200` | Corrected | `{ success, schemeId, readingDate, finalReading, message }` |
| `400` | Invalid or malformed body, or a value the BFM capture rules refuse | The same envelope, `success: false` |
| `401` | No token, or an invalid one | None; `WWW-Authenticate: Bearer` |
| `403` | Not a section or sub-divisional officer | None |
| `403` | Unknown tenant claim, no active user for `sub`, or not mapped to the scheme | The envelope |
| `404` | No submitted BFM reading to correct | The envelope |

### Operations: republishing ELM and PDU readings

`POST /api/v1/telemetry/internal/readings/republish` sends a tenant's stored ELM and PDU readings to
analytics again, so their water quantities are recalculated from the formula and pump data configured now.
Use it after setting up a tenant's ELM formula or a scheme's pumps or `k_factor`: readings stored before
that have no water quantity, and saving the configuration doesn't recalculate them.

Headers:

- `X-Internal-Token`: the operations token. Configure its SHA-256 hex hash, not the token, in
  `TELEMETRY_INTERNAL_AUTH_TOKEN_HASH`. While that is unset, the route is disabled and every call gets
  `401`. The gateway routes `/api/v1/telemetry/**` publicly, so this token is the only thing in front of it.
- `X-Tenant-Code`: the tenant's state code, in any case, such as `AS`. The run covers only that tenant.

| Field | Required | Description |
|-------|----------|-------------|
| `fromDate`, `toDate` | yes | Reading dates (`yyyy-MM-dd`), both included, at most 31 days |
| `stateSchemeId`, `centreSchemeId` | no | One scheme, found as on `POST /readings`: the state id first, then the centre id. Left out, every scheme |
| `channel` | no | `ELM` or `PDU`, case-insensitive. Left out, both |

`from_date`, `to_date`, `state_scheme_id` and `centre_scheme_id` are accepted too. A scheme created
automatically for an unknown scheme id can't be named; leave the scheme out to include it.

```json
{"success": true, "data": {"republishedCount": 42, "withheldCount": 1}}
```

`republishedCount` is the number of readings sent to analytics. Each is sent before the response, and
Kafka acknowledges it before the next one goes; the dashboards update once analytics has processed them.
`withheldCount` is the number of quarantined readings, which aren't sent, as on every other path. Readings
go oldest first, and sending the same range again is safe: analytics updates the reading it already holds
instead of adding another.

With `ANALYTICS_READ_FROM_AGGREGATES` on, the dashboards read pre-aggregated tables, which the nightly job
rebuilds only for the last `ANALYTICS_AGG_DAILY_LOOKBACK_DAYS` days (3 by default). After republishing
older dates, re-aggregate them: restart analytics-service with `ANALYTICS_AGG_BACKFILL_ENABLED=true` and
`ANALYTICS_AGG_BACKFILL_START_DATE` set to the earliest `fromDate`, then turn it off again once its log
shows `[aggregation-backfill] DONE`.

Failures return `success: false` with a code in `data.errorCode`:

- `400 VALIDATION_FAILED`: `X-Tenant-Code` or a date is missing, `toDate` is before `fromDate`, or the
  range is longer than 31 days.
- `400 MALFORMED_REQUEST`: the body isn't JSON, or a date isn't `yyyy-MM-dd`.
- `400 CHANNEL_NOT_SUPPORTED`: a channel other than ELM or PDU. BFM readings can't be republished: their
  water quantity doesn't depend on configuration, and older ones would be counted twice.
- `401`, with the body `{"success": false, "message": "Unauthorized"}` and no `data`: the token is missing
  or wrong, or no token is configured.
- `404 TENANT_NOT_FOUND`: no tenant has that state code.
- `404 SCHEME_NOT_FOUND`: the scheme id matches none of the tenant's schemes.
- `503 PROCESSING_FAILED`: Kafka stopped acknowledging readings part-way, so the run stopped.
  `republishedCount` and `withheldCount` count the readings before it stopped, and `notSentCount` the ones
  not sent. Send the same range again.
- `500 PROCESSING_FAILED`: safe to retry.

#### Before the first run

ELM and PDU readings that reached analytics before its V56 have fact rows with no source reading id.
Republishing one adds a second fact row instead of updating the first, so the submission counts twice.
Once both telemetry-service and analytics-service from this release are deployed, find them:

```sql
SELECT tenant_id, channel, COUNT(*), MIN(reading_date), MAX(reading_date)
FROM analytics_schema.fact_meter_reading_table
WHERE channel IN (2, 3) AND source_reading_id IS NULL
GROUP BY tenant_id, channel;
```

Channel `2` is ELM and `3` is PDU. For each tenant it returns, delete those rows, then straight away
republish the tenant from its earliest `MIN` to its latest `MAX`, in calls of at most 31 days. Its
dashboards miss those readings until the run finishes.

```sql
DELETE FROM analytics_schema.fact_meter_reading_table
WHERE tenant_id = :tenantId AND channel IN (2, 3) AND source_reading_id IS NULL;
```

Only readings telemetry still holds are sent again, so a fact row whose reading has since been deleted
doesn't come back. Don't link the old rows to their readings by `correlation_id` instead: the WhatsApp
flows share one correlation id across several readings (analytics V48).

### Operations: releasing quarantined readings

`POST /api/v1/telemetry/internal/readings/quarantine/release` assesses a tenant's quarantined BFM readings
again with the implausible-supply check as it stands, and releases the ones it accepts: their quarantine
marker is cleared and they are sent to analytics for the first time. Readings it still finds implausible
stay quarantined. Use it for readings quarantined under an earlier rule, or after correcting a scheme's
connection counts. Details and caveats:
[`docs/implausible-water-supply-runbook.md`](../docs/implausible-water-supply-runbook.md) §4.

Same headers as the republish route. The body:

| Field | Required | Description |
|-------|----------|-------------|
| `fromDate`, `toDate` | yes | Reading dates (`yyyy-MM-dd`), both included, at most 31 days |
| `stateSchemeId`, `centreSchemeId` | no | One scheme, found as on `POST /readings`. Left out, every scheme |
| `dryRun` | no | `true` to get the counts a release would give, with nothing changed or sent. Default `false` |

`from_date`, `to_date`, `state_scheme_id`, `centre_scheme_id` and `dry_run` are accepted too.

```json
{"success": true, "data": {"dryRun": false, "releasedCount": 42, "stillQuarantinedCount": 3}}
```

Readings go oldest first, each released before the next is assessed, so release ranges in date order.
Releasing the same range again is safe: released readings are no longer quarantined. With
`ANALYTICS_READ_FROM_AGGREGATES` on, re-aggregate older dates afterwards, as after a republish.

Failures are those of the republish route, without `CHANNEL_NOT_SUPPORTED`. On `503 PROCESSING_FAILED`,
`releasedCount` and `stillQuarantinedCount` count the readings before Kafka stopped acknowledging, and
`notSentCount` the ones left quarantined. Release the same range again.

---

## Message (`message-service` · port 8085)

| Method | Endpoint | Auth | Description |
|--------|----------|------|-------------|
| POST | `/api/v1/message/delivery-receipts/{providerId}` | Public | Provider delivery-status push (`sendgrid`, `smscountry`); each adapter checks its signature or shared secret → `200`, `400`, `401`, or `404` for an unknown provider |

message-service has no endpoint that sends a message: every message starts as a Kafka event.

---

## Recently removed endpoints

Removed from message-service on 9 Dec 2026 (not yet on `main`). Calls now fail: `401` without a token, `404` with one. Nothing in the
repository or the chatbot flows calls them; anything outside that still does should switch as below.

| Removed | Instead |
|---------|---------|
| `POST /api/v1/message/notifications` | None. Every message starts as a Kafka event |
| `POST /api/v1/message/events` | None. Services publish their own Kafka events |
| `POST /api/v1/message/trigger-welcome-message` | telemetry-service's `POST /api/v1/telemetry/trigger-welcome-message` (`X-Webhook-Token`) |
