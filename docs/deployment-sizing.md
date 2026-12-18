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
3. **Producer close.** Spring Kafka closes its producer, which flushes the buffered events.

**Worst case:** 28s for telemetry (15 + 8 + 5) and 25s for user-service (15 + 10). Both fit Kubernetes'
default `terminationGracePeriodSeconds` of 30s. Step 3 is quick only while the broker is reachable.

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
  - **`kafkaPublisherExecutor` and `userEventExecutor`:** the caller's thread publishes the event itself. No
    event is lost, but the request is slower. telemetry's wait is bounded by the producer's `max.block.ms`.
  - **`whatsAppSyncExecutor`:** the image is rejected, so the chatbot webhook answers 500 and the flow takes
    its error branch.
- `reason="shutdown"` means a task arrived after its executor was drained, and that task was lost. Alert on
  any increase.

## Database connections

All services share one PostgreSQL server, so their Hikari pools share its `max_connections`. They must fit:

```text
Σ (maxPool × replicas)  +  largest (maxPool × surge)  +  spare  ≤  max_connections − superuser_reserved_connections
```

- **surge:** the extra pods a rolling update runs next to the old ones (Kubernetes' default `maxSurge` of 25%
  rounds up to 1 pod).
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
- **Every replica adds its whole pool.** Before adding replicas, raise `max_connections` or shrink pools to fit
  the formula.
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
- **Open in view:** every service runs with `spring.jpa.open-in-view` on. After a request's first `@Transactional`
  call, it keeps that connection until the response is written. Keep slow external calls out of request paths
  that run a transaction first.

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
