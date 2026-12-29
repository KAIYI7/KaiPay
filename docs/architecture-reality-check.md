# KaiPay architecture reality check

KaiPay is a modular Spring Boot application for simulated payments. This guide maps current implementation to its limits; source and tests establish specific behavior, not production availability, bank integration or certification.

## Implemented boundaries

| Area | Implementation and source | Limits |
| --- | --- | --- |
| Platform | Java 25, Spring Boot 4.1.4 in [backend/pom.xml](../backend/pom.xml). | One backend deployment unit; no demonstrated production capacity target. |
| Access | Individual accounts, server sessions, CSRF and merchant membership/resource checks; see [security](security.md). | No public signup or shared demo account. Only the [public demo mode](security.md#public-demo-mode), off by default, gives visitors a sandbox without an account. Administrators can [invite merchant users](security.md#merchant-user-invitations), never administrators. Sessions are in one instance's memory unless [several instances share them](security.md#several-instances). ADMIN does not impersonate merchants. |
| Merchant applications | A merchant user applies, one administrator recommends and [another approves](../backend/src/main/java/com/lky/kaipay/onboarding/service/OnboardingReviewService.java), which creates the merchant and the membership in one transaction; see [rules and routes](../backend/README.md#merchant-applications). | [Walkthrough](merchant-onboarding.md). Simulated registry check; no KYC, documents, notifications or public signup. |
| API integration | A merchant user [creates API keys](../backend/src/main/java/com/lky/kaipay/integration/MerchantIntegrationService.java) for the [server-to-server API](integration-api.md). A payer can also start such a payment from [a private link](integration-api.md#payer-checkout), whose page leads back only to an [approved address](integration-api.md#the-way-back). Browser, machine and payer access use separate security chains. | Off by default. Create and read simulated authorizations only; no capture or refund. The payer page works on one computer only. |
| Payment creation | [PaymentService](../backend/src/main/java/com/lky/kaipay/payment/service/PaymentService.java) commits payment, idempotency response and initiation outbox record together. | A committed payment can remain queued when Kafka is unavailable. |
| Outbox | [Publisher](../backend/src/main/java/com/lky/kaipay/outbox/service/OutboxEventPublisher.java) claims due rows with `FOR UPDATE SKIP LOCKED`, waits for each broker acknowledgment, and persists publication/retry evidence. | Duplicate publication is possible after broker acceptance but before database commit. No global FIFO or eventual-delivery guarantee. |
| Authorization | [AuthorizationRecoveryService](../backend/src/main/java/com/lky/kaipay/payment/service/AuthorizationRecoveryService.java) separates payment preparation/finalization from an independently committed [simulator transaction](../backend/src/main/java/com/lky/kaipay/payment/service/acquirer/SimulatedAuthorizationTransactionService.java). | Simulator and application share PostgreSQL. Durable local simulation is not external-bank idempotency. |
| Retry/DLT | [PaymentProcessingConsumer](../backend/src/main/java/com/lky/kaipay/payment/consumer/PaymentProcessingConsumer.java) uses retry topics and persists dead-letter diagnostics. | DLT routing does not prove rejection or mutate payment state. No replay mutation API. |
| Unfinished payments | [PaymentRecovery](../backend/src/main/java/com/lky/kaipay/payment/recovery/PaymentRecovery.java) sends the original event of a payment that is still unfinished after ten minutes [again from the outbox](failure-handling-and-retries.md#payments-that-stay-unfinished), at most three times. | Without a stored answer only within 24 hours. A provider that never answers stays unresolved. |
| Capture/refund | Synchronous service transactions commit state, [ledger journals](../backend/src/main/java/com/lky/kaipay/ledger/service/LedgerService.java) and outbox notifications together. Refunds lock the parent payment. | Financial activity is simulated; no clearing or bank settlement. |
| Payouts | [PayoutService](../backend/src/main/java/com/lky/kaipay/payout/service/PayoutService.java) pays unpaid merchant journals as [itemized simulated payouts](payouts.md), one transaction per merchant and per completion. | An operator command runs it; no scheduler, bank transfer or payout webhook. Merchant/ADMIN views are read-only. |
| Currency | New payment/account/journal activity is MYR, with integer minor units (100 sen = RM1.00). | Retained non-MYR history is not converted or relabelled. |
| Correlation | [CorrelationContext](../backend/src/main/java/com/lky/kaipay/common/observability/CorrelationContext.java) carries validated HTTP/outbox/Kafka identifiers and MDC context. | Diagnostic correlation is not W3C distributed tracing or an authorization/idempotency mechanism. |
| Webhooks | Atomic notification intents, HMAC signing, bounded delivery engine, merchant callbacks with administrator approval and a proof of the secret, and delivery history; see [webhooks](webhooks.md). | Delivery is off by default. The only other mode sends to approved `127.0.0.1` addresses. External delivery remains inactive. |
| Authorization reconciliation | [Stored authorization reports](reconciliation.md) compare current payment and retained simulator evidence. | Operator creates runs; merchant/ADMIN pages read them. No accounting assessment or financial repair. |
| Internal accounting audit | [Standalone read-only CLI](internal-accounting-audit.md) checks retained capture/refund/payout/journal relationships. | Transient operator report; no UI, HTTP endpoint, persistent report tables or fee-allocation certification. |
| Languages | Merchant pages and the payer page in [English and Simplified Chinese](translation-glossary.md); administrator pages in English. | No Chinese reader has reviewed the translation yet. |

## Components

```mermaid
flowchart TD
    Client["Authenticated merchant<br/>(React dashboard / session API)"]

    subgraph SpringBoot["KaiPay Core Service"]
        API["Inbound REST Layer<br/>(PaymentController, RefundController, LedgerController)"]
        IdempCheck["PaymentService idempotency check<br/>(SHA-256 request fields; merchant/key scope)"]
        TxBoundary["Local Database Transaction (ACID)"]
        OutboxPoller["Transactional Outbox Poller<br/>(SELECT ... FOR UPDATE SKIP LOCKED)"]
        Consumer["Authorization Consumer<br/>(Tx1 / simulator commit / Tx2)"]
        DltHandler["DLT Poison Pill Handler<br/>(dead_letter_events audit table)"]
        LedgerCore["Double-Entry Ledger Engine<br/>(journals & ledger_entries)"]
        BankGateway["In-process Bank Simulator<br/>(PostgreSQL-backed outcomes)"]
    end

    subgraph Postgres["PostgreSQL 16 Storage"]
        PaymentsDB[("payments<br/>merchants<br/>customers")]
        OutboxDB[("payment_events_outbox")]
        DedupeDB[("consumed_events")]
        LedgerDB[("accounts<br/>journals<br/>ledger_entries<br/>refunds")]
        DltDB[("dead_letter_events")]
        SimulatorDB[("simulated_authorization_operations")]
    end

    subgraph KafkaBroker["Kafka: one broker"]
        MainTopic["kaipay.payment.requests<br/>(3 partitions; key=aggregateId)"]
        RetryTopic["kaipay.payment.requests-retry-*<br/>(Backoff: 1s, 2s)"]
        DltTopic["kaipay.payment.requests-dlt<br/>(Dead Letter Topic)"]
    end

    %% Flow connections
    Client -->|"POST /v1/payments (Idempotency-Key)"| API
    API --> TxBoundary
    TxBoundary --> IdempCheck
    IdempCheck -->|"New request: Insert Payment (CREATED)"| PaymentsDB
    TxBoundary -->|"Insert Envelope (PENDING)"| OutboxDB

    OutboxPoller -->|"Poll Batches (SKIP LOCKED)"| OutboxDB
    OutboxPoller -->|"Publish (acks=all)"| MainTopic

    MainTopic -->|"Consume (Manual Ack)"| Consumer
    Consumer -->|"Tx 1: PROCESSING + durable intent"| PaymentsDB
    Consumer -->|"Tx 1: Insert intent"| SimulatorDB
    Consumer -->|"After Tx1 commit: authorize outside payment Tx"| BankGateway
    BankGateway -->|"S: Independently committed outcome"| SimulatorDB

    Consumer -.->|"Retryable failure"| RetryTopic
    RetryTopic -->|"Retry Attempt"| Consumer
    Consumer -.->|"Retry exhausted / diagnostic rejection"| DltTopic
    DltTopic --> DltHandler
    DltHandler -->|"Save Quarantined Event"| DltDB

    BankGateway -->|"Approved / declined / no acceptance"| Consumer
    Consumer -->|"Tx 2: AUTHORIZED / DECLINED / FAILED"| PaymentsDB
    Consumer -->|"Tx 2: Insert (event_id, group)"| DedupeDB

    Client -->|"POST /v1/payments/{id}/capture"| API
    API -->|"Record 3-Way Journal"| LedgerCore
    LedgerCore -->|"Insert Immutable Entries"| LedgerDB

    Client -->|"POST /v1/payments/{id}/refunds"| API
    API -->|"Pessimistic Lock & Reversing Journal"| LedgerCore
```

The diagram focuses on payment execution. Capture and refund state, ledger rows and lifecycle outbox events commit synchronously; their Kafka notifications are acknowledged without another authorization call. The [webhook pipeline](webhooks.md) stores its notifications together with the change that causes them; the Kafka authorization consumer does not send them.

## Payment states

| State | Meaning | Next |
| --- | --- | --- |
| `CREATED` | Stored. The simulated bank has not been asked yet | `PROCESSING`, `FAILED` |
| `PROCESSING` | The simulated bank is being asked, has not answered, or its answer is not saved with the payment yet | `AUTHORIZED`, `DECLINED`, `FAILED` |
| `AUTHORIZED` | Approved | `CAPTURED`, `FAILED` |
| `CAPTURED` | Collected, with a journal in the ledger | `PARTIALLY_REFUNDED`, `REFUNDED`, `REFUND_PENDING` |
| `PARTIALLY_REFUNDED` | A part was given back | `PARTIALLY_REFUNDED`, `REFUNDED` |
| `REFUND_PENDING` | Not used today, because a refund is finished at once | `REFUNDED`, `CAPTURED` |
| `DECLINED`, `FAILED`, `REFUNDED` | Final | None |

[PaymentStatus](../backend/src/main/java/com/lky/kaipay/payment/domain/PaymentStatus.java) allows only these moves.

## Repeated requests

In the browser's API, creating a payment and refunding one need an `Idempotency-Key`. A key belongs to one merchant, and database constraints keep it unique, separately for payments and refunds.

- **The same request again** gets the first answer, for a payment within 24 hours. After that, its key gets a 409.
- **A different payment or refund with a used key** gets a 409.
- **The same request twice at the same moment:** one of them can get a 409 too. Sent again, it gets the first answer.

The same payment means the same amount, currency, customer, payment method and metadata, in the same order. KaiPay compares a SHA-256 of them. The same refund means the same payment, amount and reason.

In the [API for merchants' servers](integration-api.md#requests-and-responses), the `clientReference` takes the place of the key. The same reference and amount return the same payment with its current state, also after 24 hours. Another amount gets a 409.

## Payment and messaging lifecycle

```mermaid
sequenceDiagram
    actor Merchant
    participant API as Authenticated API
    participant DB as PostgreSQL
    participant Poller as Outbox poller
    participant Kafka
    participant Consumer as Authorization consumer
    Merchant->>API: Create simulated MYR payment
    API->>DB: Commit CREATED + initiation outbox + idempotency response
    Poller->>DB: Lock due outbox rows
    Poller->>Kafka: Publish with aggregateId key
    Poller->>DB: Commit publication or retry evidence
    Kafka->>Consumer: PaymentInitiatedEvent
    Consumer->>DB: Tx1: lock payment, create durable intent, PROCESSING
    Consumer->>DB: Simulator Tx: evaluate/reuse retained result
    Consumer->>DB: Tx2: final state + consumption marker + enrolled webhook intent
    Consumer->>Kafka: Acknowledge after completion
    Merchant->>API: Capture authorized payment / refund captured payment
    API->>DB: Commit state + journal + outbox + enrolled webhook intent
```

Preparation, simulator evaluation and finalization are separate transactions. A crash after the simulator result commits can leave the payment PROCESSING. A later valid delivery can reuse that result and finalize without creating another simulator outcome. An unresolved historical PROCESSING payment without durable intent is quarantined rather than guessed. Retry exhaustion alone leaves an unresolved authorization unresolved; see [failure handling](failure-handling-and-retries.md).

Capture/refund notifications share the Kafka transport but are acknowledged and skipped by the authorization consumer. Their accounting has already committed; they do not ask that consumer to post journals or authorize again. Refund events use the refund UUID as their partition key, so they need not share the payment's partition.

## Outbox scheduling and delivery evidence

The [repository query](../backend/src/main/java/com/lky/kaipay/outbox/repository/PaymentEventOutboxRepository.java) selects PENDING rows whose retry time is due, ordered by `COALESCE(next_attempt_at, created_at), created_at, id`. Defaults are a 500ms poll interval, batch size 20 and a 4-second per-send wait. Sends are sequential inside the poller transaction; this is not asynchronous batch publishing.

`SKIP LOCKED` skips rows held by competing transactions. It does not eliminate all database contention or impose global processing order. The [V6 partial index](../backend/src/main/resources/db/migration/V6__add_outbox_retry_scheduling.sql) supports due-row selection; it does not establish throughput at millions of rows. Retryable publication failures retain eligibility with exponential delay capped at 60 seconds by default. A record-too-large rejection is quarantined for operator remediation. An administrator sees the events under **Outbox Stream** or with `GET /v1/events/outbox`.

## Evidence and deployment status

Focused source-backed regressions include [durable authorization recovery](../backend/src/test/java/com/lky/kaipay/payment/AuthorizationRecoveryIntegrationTest.java), [gateway redelivery](../backend/src/test/java/com/lky/kaipay/payment/consumer/PaymentGatewayRedeliveryIntegrationTest.java), [partition progress](../backend/src/test/java/com/lky/kaipay/payment/consumer/PaymentHeadOfLinePartitionIntegrationTest.java), [outbox retries while Kafka can't be reached](../backend/src/test/java/com/lky/kaipay/outbox/service/OutboxRetryIntegrationTest.java) and [ledger invariants](../backend/src/test/java/com/lky/kaipay/ledger/service/LedgerFinancialInvariantsIntegrationTest.java). Their assertions cover bounded scenarios, not universal fault tolerance.

Flyway currently includes V1–V20: core schema, synthetic merchants, outbox, consumption/DLT records, ledger, outbox retry scheduling, identities, durable simulator operations, MYR defaults, webhooks, authorization reports, simulated payouts, merchant status history, merchant applications, merchant user invitations, merchant integration keys, merchant callbacks, payer checkouts, merchant return addresses and the record of events that were sent again. The transient internal accounting audit adds no migration. Inspect the [migration directory](../backend/src/main/resources/db/migration) for exact SQL.

The project has been demonstrated locally under operator supervision. Since 25 December 2026, a [public demo](https://kaipay.kybuilds.com) runs on a single computer with [files made only for it](../deploy/README.md). Its data is made up and deleted every night, and there is no availability claim. Any other deployment needs separate operational validation and authorization. DLT replay, real acquirer integration and settlement are not delivered capabilities.
