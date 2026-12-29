# Failure handling, retries and authorization recovery

KaiPay uses durable local simulator evidence, retry topics and dead-letter diagnostics to handle bounded failure scenarios. It does not connect to a real acquirer or promise lossless delivery, zero latency or exactly-once external effects.

## Durable authorization boundary

The [consumer](../backend/src/main/java/com/lky/kaipay/payment/consumer/PaymentProcessingConsumer.java) handles initiation in three committed steps:

1. [Preparation](../backend/src/main/java/com/lky/kaipay/payment/service/AuthorizationRecoveryService.java) locks and validates the payment, creates its durable authorization intent and transitions CREATED to PROCESSING in one transaction.
2. The [simulator transaction](../backend/src/main/java/com/lky/kaipay/payment/service/acquirer/SimulatedAuthorizationTransactionService.java) locks the retained operation, evaluates or reuses its definitive result and commits independently of payment finalization. The caller has no surrounding payment transaction; the simulator itself does use a short database transaction.
3. Finalization validates the retained result and commits AUTHORIZED, DECLINED or definitive FAILED, the consumption marker and any enrolled webhook intent together. Only then does normal processing acknowledge Kafka.

The simulator and KaiPay share PostgreSQL. This is a durable simulation with a shared database failure boundary, not an independent provider or bank guarantee. The operation is keyed by payment ID and bound to merchant, amount, currency, namespace and contract version. Repeated deliveries may reevaluate an unresolved operation, but an existing definitive simulator result is reused.

## Deterministic synthetic scenarios

The [simulator model](../backend/src/main/java/com/lky/kaipay/payment/service/acquirer/SimulatedAuthorizationOperation.java) defines these MYR inputs. `amountCents` is the API's integer-sen field.

| Input | Simulator behavior | Payment result |
| --- | --- | --- |
| RM8,888.00 (`888800`) | First two durable evaluations remain unresolved; third approves. | AUTHORIZED after successful retry/finalization. |
| RM7,777.00 (`777700`) | Every evaluation remains unresolved and the caller reports timeout. | PROCESSING after retry exhaustion; DLT is diagnostic. |
| RM6,666.00 (`666600`) | Commits REJECTED_NO_ACCEPTANCE. | FAILED with `SIMULATED_NO_ACCEPTANCE`, then diagnostic DLT routing. |
| RM9,999.00 or more (`>=999900`) | Commits a business decline. | DECLINED; normal acknowledgment. |
| Other positive supported amounts | Commits approval. | AUTHORIZED after finalization. |

These triggers describe simulator evaluation, not transport timing guarantees. Use synthetic customers assigned to the authenticated merchant; no real funds move.

## Retry topology and ordering

`@RetryableTopic` allows three total attempts with 1-second initial backoff and multiplier 2. It includes `GatewayTimeoutException`, `GatewayUnavailableException` and `AuthorizationPersistenceException`. The last one covers a database connection that breaks or cannot be opened, and failures that Spring classifies as transient, such as a lock conflict. It also covers a connection that breaks inside a transaction so that the rollback fails too; Spring then reports only the failed rollback, as a `JpaSystemException` without an SQLSTATE. Not every database error is retried: a violated constraint, for example, takes the fatal/DLT path at once, and so do programming errors, unsupported events and malformed initiation data.

When a connection breaks during a commit, KaiPay cannot know whether the commit took effect. The next attempt reads what the database kept, so the payment still gets one authorization, one consumption marker and at most one webhook intent.

The three attempts bridge a short interruption, not a long outage. Each waits up to 30 seconds for a database connection. If the last one fails too, the event goes to the DLT and the payment keeps its last committed state. That is CREATED or PROCESSING, or already the final state if only the answer to the last commit was lost. KaiPay then usually [finishes the payment later](#payments-that-stay-unfinished).

```text
Initiation topic -> preparation -> simulator -> finalization -> acknowledge
       |
       +-> retry topic(s), with backoff -> retry processing
                                      |
                                      +-> exhausted/fatal -> DLT diagnostics
```

Retry topics let later main-topic records progress without waiting through the failed record's retry backoff. The initial handler and infrastructure can still take time, and retrying records can be overtaken. There is no zero-delay or cross-topic ordering guarantee. Exact generated retry topic names are managed by Spring Kafka; the source configures `-retry` and `-dlt` suffixes, rather than a manually provisioned production topology. See the [event catalog](event-catalog.md).

Capture/refund notifications are acknowledged and skipped by this authorization consumer; their state and journals already committed in synchronous service transactions.

## Crash windows and limits

| Interruption | Recovery behavior on a later valid delivery |
| --- | --- |
| Before preparation commits | The CREATED payment has no committed new intent; preparation can begin again. |
| After preparation, before definitive simulator outcome | PROCESSING and its durable intent remain; evaluation can resume. |
| After simulator outcome commits, before finalization | The retained result is reused; finalization can complete. |
| After finalization, before acknowledgment | Final-state/result/consumption evidence is validated; no new simulator authorization is created. |
| Historical PROCESSING with no durable operation | Ambiguous legacy activity is quarantined; no provider outcome is invented. |

The later delivery comes from Kafka or, once the attempts are used up, from the search below. [Authorization reconciliation](reconciliation.md) can report outstanding finalization but never performs it.

## Payments that stay unfinished

Once a minute, [PaymentRecovery](../backend/src/main/java/com/lky/kaipay/payment/recovery/PaymentRecovery.java) looks for payments that are still CREATED or PROCESSING long after their event was sent, usually because an outage used up all three attempts. It sends their original event again. It does not finish them itself. It sets the payment's own outbox row back to PENDING, and the publisher and the consumer then do what they always do, with the same event ID and the same provider record. So there is no second way to authorize a payment, and a delivery that arrives twice is as harmless as any other duplicate. It also helps when Kafka lost an event that was already published, because it needs no dead letter.

| Rule | Value |
| --- | --- |
| Waiting time after the event was last sent | 10 minutes, then 1 hour, then 6 hours |
| How often | At most three times. `kaipay.recovery.max-resends` changes that, and `0` switches the search off. |
| The provider's answer is stored, only the payment is not finished | Sent again at any age |
| No answer yet | Sent again only within 24 hours after the payment was created, so that no authorization appears days after the customer left |
| Provider asked three times without an answer (RM7,777.00) | Left alone. Silence is not a refusal. |
| Records from before the durable simulator, or without an answer and not in MYR | Left alone |

Each time is recorded in `payment_event_resends`, whose rows can't be changed later, and logged as a warning with the payment ID. Several instances can search at once: the row in the outbox is locked, and the others pass it by.

Administrators see every payment without a final state under **Unfinished payments**, or with `GET /v1/events/unfinished` (`page`, and `size` up to 100), the oldest first. Each has its state, what is known of the provider's answer, how often its event was sent again, and what happens next:

| `next` | Meaning |
| --- | --- |
| `IN_OUTBOX` | The event waits to be sent to Kafka |
| `SEND_AGAIN` | If the payment is still unfinished at `nextAt`, its event is sent again then, or later if more than 20 are due: each instance sends at most 20 a minute. Without an answer only while it is younger than 24 hours. |
| `NO_ANSWER` | No further try: the provider was asked at least three times and never answered |
| `TOO_OLD` | No further try: no answer, and it is older than 24 hours, or will be when its next turn comes |
| `USED_UP` | No further try: sent again as often as allowed. The last delivery may still be on its way. |
| `SWITCHED_OFF` | No further try: the setting is `0` |
| `UNCLEAR_RECORD` | No further try: an old record, or records that contradict each other |
| `NO_EVENT` | No further try: the event is missing or incomplete, or was given up before Kafka |

The list only shows them. It has no amounts and no customer data, and nothing on it sends an event. [A test](../backend/src/test/java/com/lky/kaipay/payment/recovery/UnfinishedPaymentsIntegrationTest.java) compares it with the search for 5,376 combinations.

Limits:

- A payment can become final hours late. The merchant sees CREATED or PROCESSING until then.
- The 24 hours are checked when the event goes back into the outbox. If Kafka is away for longer after that, the authorization comes later still.
- A payment that is unfinished after three more times stays so, and so does one without an answer after 24 hours. KaiPay has no outcome "expired". After a defect was fixed, a higher `kaipay.recovery.max-resends` gives such payments another time, within the same rules.
- The search can't tell a lost event from one that still waits in Kafka because the consumer is stopped or behind. Sending that one again does no harm, but uses up one of the three times.
- An event that KaiPay can never process adds a dead letter each time, so up to four for one payment.
- It must not hide a defect, so the [load test](../load-test/README.md) fails if any event had to be sent again.

There is no DLT replay. A dead letter can be missing, repeated or broken, while the original event is stored together with its payment.

## Dead-letter diagnostics and outbox failures

`handleDltMessage` persists diagnostic payload/header/exception evidence and acknowledges only after persistence succeeds. It does **not** mark a payment FAILED. Timeout, DLT routing and consumption evidence are transport observations, not financial truth. Definitive FAILED comes from the persisted simulator rejection and normal finalization. Malformed or conflicting messages cannot safely establish a payment outcome.

ADMIN can read `/v1/events/dlt` and filter by payment ID. Browser responses redact payload/exception text and expose only an allowlisted correlation header; see [DltAdminController](../backend/src/main/java/com/lky/kaipay/dlt/api/DltAdminController.java). There is no replay/repair mutation endpoint.

`retryCount` says how often the event was tried again before it became a dead letter: 2 after three attempts, 0 if the first one was final. It counts one delivery, so an event that is [sent again](#payments-that-stay-unfinished) starts at 0. Failed attempts to save the dead letter itself don't count. Dead letters from before KaiPay counted this keep 0.

A dead letter that can't be saved goes back to its topic and is tried again until it is saved. That is right while the database is away. A message that PostgreSQL itself refuses would never be saved. It would grow with every round, because the error text repeats the failed save, until it is too large to send and blocks the dead letters behind it. So a message that PostgreSQL refuses as JSON is saved as text: an empty one, for example, or one with text behind the JSON. PostgreSQL can't store a NUL character, so KaiPay saves `�` in its place.

The separate [outbox publisher](../backend/src/main/java/com/lky/kaipay/outbox/service/OutboxEventPublisher.java) retains retryable publication failures with due times and capped exponential backoff. Record-too-large failures are quarantined. A crash after Kafka accepts but before the outbox database commit can publish a duplicate. `SKIP LOCKED` avoids waiting on already-claimed rows; it does not eliminate all contention or guarantee FIFO. See [architecture reality check](architecture-reality-check.md) for scheduling details.

Source-backed regressions cover [recovery](../backend/src/test/java/com/lky/kaipay/payment/AuthorizationRecoveryIntegrationTest.java), [redelivery](../backend/src/test/java/com/lky/kaipay/payment/consumer/PaymentGatewayRedeliveryIntegrationTest.java), [main-partition progress](../backend/src/test/java/com/lky/kaipay/payment/consumer/PaymentHeadOfLinePartitionIntegrationTest.java), [broken database connections](../backend/src/test/java/com/lky/kaipay/DatabaseConnectionLossIntegrationTest.java), [outages that use up all attempts](../backend/src/test/java/com/lky/kaipay/integration/PaymentRecoveryOutageIntegrationTest.java), [the search for unfinished payments](../backend/src/test/java/com/lky/kaipay/payment/recovery/PaymentRecoveryIntegrationTest.java) and [DLT persistence failure](../backend/src/test/java/com/lky/kaipay/payment/consumer/DltPersistenceRecoveryIntegrationTest.java). These establish the tested scenarios, not production availability.
