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
