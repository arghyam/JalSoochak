# Deployment sizing

What a deployment must allow for each backend service.

## Shutdown grace period

On SIGTERM, every service shuts down in this order:

1. **Web drain.** It stops taking requests and waits for in-flight ones (`server.shutdown: graceful`), for at
   most `spring.lifecycle.timeout-per-shutdown-phase` (15s).
2. **Executor drain** (telemetry and user-service only). `ExecutorDrainLifecycle` runs each executor's queued
   tasks. The database and the Kafka producer are still up at this point.

   | Service   | Executor                 | Drain timeout | Drained |
   |-----------|--------------------------|---------------|---------|
   | telemetry | `whatsAppSyncExecutor`   | 8s            | first: its tasks publish events through the next one |
   | telemetry | `kafkaPublisherExecutor` | 5s            | second |
   | user      | `userEventExecutor`      | 10s           | — |

   Tasks still queued when an executor's timeout runs out are abandoned, and running tasks are interrupted.
   The service logs a WARN with the count.
3. **Producer close.** Spring Kafka closes its producer, which waits up to 30s (its default close timeout)
   for the buffered events to reach the broker.

**Worst case:** steps 1 and 2 take up to 28s for telemetry (15 + 8 + 5) and 25s for user-service (15 + 10),
which leaves 2s and 5s of Kubernetes' default 30s `terminationGracePeriodSeconds` for step 3. That is enough
while the broker is reachable. If it isn't, the pod is killed during step 3 and the buffered events are lost:
a drained executor has handed its events to the producer, which doesn't mean Kafka has them. Two other phases
are normally instant but can each take up to 15s: telemetry's Kafka listener finishing its current record
(before step 1), and user-service's scheduler finishing a running OTP cleanup (before step 2).

**Requirements:**

- **Grace period of at least 30s.** `docker stop` waits only 10s by default, so use `--stop-timeout 30`, or
  `stop_grace_period: 30s` in Compose.
- **preStop sleep adds to the budget.** Kubernetes removes a pod from its Service at the same moment it sends
  SIGTERM, so a few requests can still arrive while the pod stops. A `preStop` sleep avoids that, but it
  counts against the grace period. Raise the grace period by the length of the sleep.
- **Longer web drain.** With a longer grace period you can give step 1 more time. Set
  `SPRING_LIFECYCLE_TIMEOUTPERSHUTDOWNPHASE`; no rebuild is needed.

## Rejected async tasks

`executor_rejected_total{name, reason}` counts the tasks an executor turned away.

- `reason="queue_full"` means the executor is saturated:
  - **`kafkaPublisherExecutor` and `userEventExecutor`:** the caller's thread publishes the event itself, so
    the task isn't dropped, but the request is slower: each send can block for up to the producer's
    `max.block.ms` (60s). For `userEventExecutor` the caller is an upload whose chunk has already committed,
    and one task is a language re-check and up to 20 sends, so a broker outage can hold the upload, and its
    database connection, for minutes. Delivery is still best-effort. A send that fails is only logged (ERROR
    `[kafka:publish] FAILED`), so alert on that log as well as on this counter.
  - **`whatsAppSyncExecutor`:** the image is rejected, so the chatbot webhook answers 500 and the flow takes
    its error branch.
- `reason="shutdown"` means a task arrived after its executor was drained, and that task was lost. Alert on
  any increase.

## Database connections

All services share one PostgreSQL server, so their Hikari pools share its `max_connections`. They must fit:

```text
Σ (maxPool × replicas)  +  largest (maxPool × (surge + terminating))  +  spare  ≤  max_connections − superuser_reserved_connections
```

- **surge:** the extra pods a rolling update runs next to the old ones. Kubernetes' default `maxSurge` of 25%
  rounds up, to `ceil(replicas × 0.25)`: 1 pod for 1–4 replicas.
- **terminating:** old pods still shutting down. Kubernetes doesn't count them against `maxSurge`, and each
  keeps its pool until it exits (up to the grace period). Within one rollout, at most `replicas − 1` when
  `maxSurge` is at least 1, so 0 with one replica: the surge pod already covers the old and new pair. With
  `maxSurge: 0`, each old pod terminates while its replacement starts, so count `replicas`.
- **spare:** every other client of the server: psql sessions, the `tenant-service-db` Flyway job, exporters.

| Service   | Max pool | Min idle | Leak detection | What draws on the pool                                                                           |
|-----------|----------|----------|----------------|--------------------------------------------------------------------------------------------------|
| telemetry | 15       | 2        | 30s            | chatbot webhooks, partner API, 4 `whatsAppSyncExecutor` threads, 1 Kafka listener                |
| analytics | 15       | 2        | 10 min         | 7 Kafka listeners, the aggregation refresh queue, the scheduler, dashboard reads on a cache miss |
| user      | 15       | 2        | 30s            | login, the SO console, anonymous village-dashboard reads (no cache)                              |
| tenant    | 10       | 2        | 30s            | config reads, 1 Kafka listener, the notification scheduler                                       |
| scheme    | 6        | 2        | 10 min         | admin requests and uploads; a state-sync run takes 2 (its transaction and its heartbeat)         |
| message   | 6        | 2        | 30s            | 2 Kafka listeners, the scheduler, delivery-receipt webhooks                                      |
| anomaly   | 2        | 1        | 30s            | 2 Kafka listeners; only user create/update events write                                          |
| **Total** | **69**   |          |                |                                                                                                  |

With one replica per service and PostgreSQL's defaults (`max_connections` 100, 3 reserved): 69 + 15 + 10 spare
= 94 ≤ 97.

**Requirements:**

- **Roll out one service at a time.** The formula allows one service's surge. If every service rolls out at once
  with full pools, the total can reach 138.
- **Wait for terminating pods to exit.** Start the next rollout or rollback, of any service, only once the
  previous one's old pods are gone. A pod left terminating from an earlier rollout still holds its pool, and
  the formula doesn't count it.
- **Every replica adds its whole pool.** Before adding replicas, raise `max_connections` or shrink pools to fit
  the formula.
- **Old pods count at their own pool size.** The first rollout of these sizes, and a rollback past them, runs
  old pods with the old maxima: user 50, analytics 30, and Hikari's default 10 for telemetry, scheme, message
  and anomaly. Those total 130, which is over the budget before the rollout starts, and replacing services
  without overlap doesn't make each step fit: with only user-service replaced, it's 95 + 10 spare = 105 > 97.
  - **First rollout:** raise `max_connections` for the transition until the formula holds with the old pools
    (130 + 10 spare, plus 15 for a rolling update's surge pod), or use `Recreate` for every service, user-service and analytics first, at low
    traffic. The total then never exceeds today's, and fits once those two run the new sizes (80 + 10 spare).
  - **Rollback:** set `SPRING_DATASOURCE_HIKARI_MAXIMUMPOOLSIZE` to the new size in the rollback itself, so the
    old version starts with the new pool.
- **PgBouncer needs session mode.** tenant, user, analytics and anomaly set session state through
  `connection-init-sql` (`search_path`, `statement_timeout`). Transaction mode would drop that state, unless it
  moves to `ALTER ROLE … SET`.

**Tuning per environment**, with no rebuild: `SPRING_DATASOURCE_HIKARI_MAXIMUMPOOLSIZE`,
`SPRING_DATASOURCE_HIKARI_MINIMUMIDLE`, `SPRING_DATASOURCE_HIKARI_LEAKDETECTIONTHRESHOLD`.

**Signals:**

- **`hikaricp_connections_pending` above 0 for a sustained period:** the pool is too small. Requests wait up to
  `connection-timeout` (30s) and then fail.
- **WARN `Connection leak detection triggered`:** a connection was out longer than the threshold. That is either
  a leak, or a legitimate long hold that is followed by an INFO when the connection is returned.
- **Open in view:** `spring.jpa.open-in-view` is off in user, analytics, scheme and telemetry, so a connection
  goes back to the pool when its transaction ends. The other services still have it on: there, a request that
  runs a `@Transactional` call keeps that connection until the response is written. In every service, keep slow
  external calls out of transactions.

## Memory

When `JAVA_OPTS` is unset, `build/maven/start.sh` starts every service with
`-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError`:

- **Heap:** 75% of the container's memory limit. The remaining 25% is for metaspace, thread stacks and direct
  buffers (Kafka, Netty in the gateway).
- **Out of memory:** the JVM exits on its first `OutOfMemoryError`, so the orchestrator restarts the pod instead
  of leaving it half-working.

**Requirements:**

- **Set a memory limit on every container.** Without one, the JVM sizes its heap from the node's RAM, so each
  service can claim 75% of the host.
- **Setting `JAVA_OPTS` replaces the default entirely.** Include `-XX:+ExitOnOutOfMemoryError` in it.
- **Size limits from `jvm_memory_used_bytes{area="heap"}`** on `/actuator/prometheus`, under real load.

## Scraping metrics

The metrics in this guide come from `/actuator/prometheus`, which Prometheus must scrape on the pods: the
gateway denies `/<service>/actuator/**`. telemetry serves it without authentication; tenant, user, message,
scheme, anomaly and analytics answer 401 without a Keycloak bearer token. The local stack's
`backend/logger/prometheus/prometheus.yml` sends none, so those six fail to scrape there.

Give Prometheus a client-credentials client in the realm, and add an `oauth2` block to each of those six
scrape jobs, keeping the job's targets or service discovery. Keep the secret in a mounted file, never in the
config:

```yaml
- job_name: user-service
  metrics_path: /actuator/prometheus
  # the job's existing static_configs or kubernetes_sd_configs, unchanged
  oauth2:
    client_id: prometheus
    client_secret_file: /etc/prometheus/secrets/keycloak-client-secret
    token_url: <KEYCLOAK_ISSUER_URI>/protocol/openid-connect/token
```

**The token isn't limited to metrics.** None of the six services checks the audience, so all of them
authenticate it, and it passes any endpoint that requires only a login, such as anomaly-service's
`GET /api/v1/anomalies`. Give the client's service account no application roles, and guard its secret like
any service credential.

**Encrypt the scrape.** The services serve plain HTTP, Prometheus's default scheme, so this job alone sends the
token in the clear on every scrape. `token_url` must be HTTPS too: it carries the client secret. Either:

- **Service mesh with mTLS:** the services' listener stays as it is.
- **`server.ssl` on the services:** add `scheme: https` with a `tls_config.ca_file` to the job (never
  `insecure_skip_verify`). This moves every caller to HTTPS, not just Prometheus, and api-gateway's single
  `*_SERVICE_URI` can't reach both old HTTP and new HTTPS pods during a rolling update. So switch each service
  blue/green: run the HTTPS version as a separate Deployment and Service, and once it's ready, point the
  gateway's URI at it with `https://` and the CA trusted. Then remove the HTTP one. To roll back, point the URI
  back. The second copy counts as that service's surge in the connection formula. HTTP health probes need
  `scheme: HTTPS` too.
