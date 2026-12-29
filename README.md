<img src="frontend/public/logo.svg" alt="KaiPay logo" width="72" height="72">

# KaiPay: Simulated Payments & Double-Entry Ledger

[![CI](https://github.com/KAIYI7/KaiPay/actions/workflows/ci.yml/badge.svg?branch=master)](https://github.com/KAIYI7/KaiPay/actions/workflows/ci.yml)
[![Java 25](https://img.shields.io/badge/Java-25-orange.svg)](https://openjdk.org/projects/jdk/25/)
[![Spring Boot 4.1](https://img.shields.io/badge/Spring%20Boot-4.1.4-green.svg)](https://spring.io/projects/spring-boot)
[![Apache Kafka](https://img.shields.io/badge/Apache%20Kafka-3.8.0%20(KRaft)-black.svg)](https://kafka.apache.org/)
[![PostgreSQL 16](https://img.shields.io/badge/PostgreSQL-16-blue.svg)](https://www.postgresql.org/)
[![Testcontainers](https://img.shields.io/badge/Testcontainers-2.0.5-red.svg)](https://testcontainers.com/)
[![React 18](https://img.shields.io/badge/React-18.3.1-61dafb.svg)](https://react.dev/)
[![Tailwind CSS](https://img.shields.io/badge/Tailwind-3.4.19-38bdf8.svg)](https://tailwindcss.com/)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](https://opensource.org/licenses/MIT)

KaiPay is a portfolio payment simulation built with **Java 25**, **Spring Boot 4.1.4**, **PostgreSQL 16** and **Kafka**, with a React merchant dashboard and separate administrator diagnostics. One backend application demonstrates asynchronous authorization, idempotent requests, durable simulator recovery and double-entry capture/refund accounting. New activity uses **MYR, in integer sen** (100 sen = RM1.00).

### ▶️ Public Demo

**[Try KaiPay in your browser](https://kaipay.kybuilds.com)**, without an account. One button gives you a made-up shop of your own: pay a simulated order, refund it, and look at the ledger entries. No real money moves, and everything is deleted every night. The demo runs on a single computer, so it can be offline. The videos below don't depend on it.

### 🎬 Video Demonstrations

**1. [End-to-End Checkout Flow Demo (1:07)](https://youtu.be/t3pWQdXFhso)**

A narrated demonstration of KaiPay's experimental checkout interface, featuring a synthetic RM12.34 request, automatic notification-evidence matching, explicit receiver verification, manual confirmation, and automatic payer status updates.

Separately validated through one supervised RM0.01 ShopeePay-to-TNG transfer, with receipt independently verified by the owner. This is not a production payment-provider or bank-settlement integration.

**2. [Simulated Payments Engineering Demo (2:33)](https://youtu.be/PY0rIkNpsR0)**

A narrated engineering walkthrough of KaiPay's Java/Spring Boot payment platform, covering asynchronous authorization, idempotency, capture/refunds, double-entry accounting, Kafka outbox/DLT processing, and reconciliation.

All payment processing demonstrated in this video is simulated; no real funds are moved.

**3. [SettleTable × KaiPay Observed Wallet Notification (1:55)](https://youtu.be/8ehPvtxuEzE)**

A captioned screen recording (excerpts, cuts marked) of the [experimental notification-observation bridge](experimental-bridge/README.md) working with SettleTable through its integration API. SettleTable requests one RM0.01 checkout; the owner makes one real RM0.01 transfer between their own two e-wallets off camera; the Android companion's text-free candidate is matched automatically about 0.4 s after the phone sees the notification; the organizer checks their own wallet history and confirms manually.

The notification remains unverified evidence: it does not prove settlement, payer identity or intent, the named diner in the test meal did not pay, and SettleTable balances stay unchanged. KaiPay does not move or hold any money.

**4. [KaiPay × SettleTable: From Invitation to First Payment (2:01)](https://youtu.be/RmRTkgyOd9A)**

A narrated walkthrough of [merchant onboarding](docs/merchant-onboarding.md) and a merchant's own integration. An administrator invites a user, who applies for a merchant; one administrator reviews the application and a second one approves it. The merchant then creates an API key, connects SettleTable through an approved callback address, and receives its first signed payment result while its page is closed. A second payment shows a retry after an outage.

All payments are simulated and both apps run on one laptop; no real funds are moved. Codes and secrets are hidden. Waiting times are cut, and sign-ins, SettleTable's settings, entering the bill, restarting KaiPay and the outage before the last step are off camera.

**5. [Pay with KaiPay: Paying a Restaurant Share in SettleTable (1:22)](https://youtu.be/oS5BfM3TRqU)**

A narrated walkthrough of [KaiPay's payment page](docs/integration-api.md#payer-checkout) used by a separate app. A diner opens the page from a SettleTable bill, pays and returns; another pays and closes the tab, and the organizer still sees the result; a third payment is declined. The merchant's view shows the three payments and the signed message sent for each.

All payments are simulated and both apps run on one laptop; no real funds are moved. Creating the bill, connecting the two apps, inviting the diners, opening two of the payment pages and sign-ins are off camera.

---

## 1. Project Overview

KaiPay is a **simulated-payment demo**: no real provider or money movement is supported. Browser and API access requires individual accounts, server-side sessions and CSRF protection. Merchants are limited to assigned merchants; separate administrators can read operational diagnostics and review merchant applications, without impersonating merchants. Merchants' servers use API keys, and a payer can use a [private link](docs/integration-api.md#payer-checkout) without an account; both are off by default. Only the [public demo mode](docs/security.md#public-demo-mode), also off by default, gives visitors a sandbox without an account. See [demo authentication and access](docs/security.md) for the session handshake, roles and hosting prerequisites.

**Current availability:** the [public demo](https://kaipay.kybuilds.com) opened on 25 December 2026. It offers simulated payments, captures, refunds and the ledger, and refuses everything else. It is emptied every night at 05:00 Malaysian time. A supervised local demonstration has also exercised role boundaries and stored authorization reports. External webhook delivery remains disabled. This project does not move real money, integrate with a bank, or establish throughput, availability or security-certification guarantees.

| Capability | Current boundary | Evidence / guide |
| :--- | :--- | :--- |
| Merchant workflows | Implemented; individual accounts made by an operator or, for merchant users, invited by an administrator; assigned merchants; session/CSRF protection | [Access model](docs/security.md), [frontend routes](frontend/src/App.tsx) |
| Authorization and recovery | Durable local simulator; three attempts, then the original event is sent again from the outbox at most three times | [Recovery service](backend/src/main/java/com/lky/kaipay/payment/service/AuthorizationRecoveryService.java), [failure handling](docs/failure-handling-and-retries.md) |
| Capture, refunds and MYR ledger | Implemented synchronous local accounting; no bank settlement | [Accounting model](docs/double-entry-ledger.md) |
| Merchant onboarding | Simulated application with admin review; a second administrator approves, which creates the merchant. Administrators can invite the applicant. No KYC or public signup | [Onboarding guide](docs/merchant-onboarding.md) |
| Merchant payouts | Simulated, itemized payouts run by an operator command; merchant/admin read-only views, no bank transfer | [Payout contract](docs/payouts.md) |
| Signed webhooks | Durable signed notifications, callbacks that merchants set up and administrators approve, and merchant history; delivery is off by default and possible only to servers on the same computer | [Webhook contract](docs/webhooks.md) |
| Payer checkout | A merchant's server asks for a private link; a payer without an account opens it, presses Pay and can go back to an address that an administrator approved. Simulated money, no payment details, off by default, on the same computer only | [Payer checkout](docs/integration-api.md#payer-checkout) |
| Authorization reconciliation | Manual operator-created, stored reports; merchant/admin read-only views | [Reconciliation contract](docs/reconciliation.md) |
| Languages | Merchant pages and the payer page in English and Simplified Chinese; administrator pages in English. No Chinese reader has reviewed the translation yet | [Languages and glossary](docs/translation-glossary.md), [error codes](docs/error-codes.md) |
| Internal accounting audit | Standalone read-only operator CLI; transient JSON, no API/UI or repair | [Accounting audit contract](docs/internal-accounting-audit.md) |

For a first visit, open the [public demo](https://kaipay.kybuilds.com). To see the other features, follow the [local demonstration walkthrough](docs/local-demo.md). To read the code, start with the [code map](docs/code-map.md). For transaction boundaries and limits, see the [source-linked architecture review](docs/architecture-reality-check.md).

KaiPay demonstrates production-style solutions to these engineering challenges:

- **Transactional Outbox**: Commits payment changes and event intent together, then relays to Kafka using PostgreSQL row locks (`SELECT ... FOR UPDATE SKIP LOCKED`). Broker acceptance and the published marker are separate commits; duplicates remain possible.
- **Durable Simulated Authorization**: One retained operation per payment validates request equivalence and preserves the simulator outcome across competing calls and restarts. Payment completion and its consumer marker commit atomically. Calls may repeat; this is a simulated-provider guarantee, not a guarantee about real bank charges.
- **Non-Blocking Multi-Topic Retries**: Moves retryable failures to delayed retry topics (1s, 2s; three delivery attempts), allowing the primary partition to continue after a failed call. The synchronous call itself still occupies its listener thread; retry topics can reorder messages. Exhausted deliveries reach `kaipay.payment.requests-dlt`.
- **Double-Entry Financial Ledger**: Capture/refund workflows append journals and validate balanced entries ($\sum \text{Debits} = \sum \text{Credits}$) using integer minor units (MYR sen; `BIGINT amount_cents`). Privileged database writes remain outside that application invariant.
- **Pessimistic Locking on Financial Aggregates**: Guards against concurrent partial and full refund race conditions (`SELECT ... FOR UPDATE`) to prevent over-refunding.
- **Two-Person Merchant Approval**: One administrator recommends an application and another must approve it. The merchant, its access and the decision commit together, so a failed or repeated approval leaves no extra merchant.
- **Role-Scoped Visibility**: Merchants see their payments, ledger, simulated payouts, webhook history and stored authorization reports, and set up API keys, a callback and a return address for their own server. Administrators approve callback and return addresses and read outbox/DLT diagnostics, unfinished payments, global journals and explicitly scoped payouts and authorization reports. Browser diagnostics omit raw payloads and exception details.

---

## 2. System Architecture

```mermaid
flowchart TD
    Client["Authenticated merchant<br/>(React dashboard / session API)"]
    
    subgraph SpringBoot["KaiPay Core Service (Port 28080)"]
        API["Inbound REST Layer<br/>(PaymentController, RefundController, LedgerController)"]
        IdempCheck["PaymentService idempotency check<br/>(SHA-256 request fields; merchant/key scope)"]
        TxBoundary["Local Database Transaction (ACID)"]
        OutboxPoller["Transactional Outbox Poller<br/>(SELECT ... FOR UPDATE SKIP LOCKED)"]
        Consumer["Authorization Consumer<br/>(Tx1 / simulator commit / Tx2)"]
        DltHandler["DLT Poison Pill Handler<br/>(dead_letter_events audit table)"]
        LedgerCore["Double-Entry Ledger Engine<br/>(journals & ledger_entries)"]
        BankGateway["In-process Bank Simulator<br/>(PostgreSQL-backed outcomes)"]
    end

    subgraph Postgres["PostgreSQL 16 Storage (Port 25432)"]
        PaymentsDB[("payments<br/>merchants<br/>customers")]
        OutboxDB[("payment_events_outbox")]
        DedupeDB[("consumed_events")]
        LedgerDB[("accounts<br/>journals<br/>ledger_entries<br/>refunds")]
        DltDB[("dead_letter_events")]
        SimulatorDB[("simulated_authorization_operations")]
    end

    subgraph KafkaBroker["Single local Kafka 3.8 broker (Port 29092, KRaft)"]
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

The diagram focuses on payment execution. Capture/refund state, ledger rows and lifecycle outbox events commit synchronously; their Kafka notifications are acknowledged without another authorization call. Payment events use payment ID, refund events use refund ID: there is no shared payment/refund partition-order guarantee. The separate [webhook pipeline](docs/webhooks.md) stores notification intent atomically with eligible lifecycle transitions; it is not dispatched by this Kafka authorization consumer. Both read-only assessment tools are described in the capability table above.

---

## 3. Key Technical Decisions

| # | Technical Challenge | Implemented Approach | Tradeoff Considered |
| :- | :--- | :--- | :--- |
| **1** | **Distributed Dual-Write Problem** | **Transactional Outbox Pattern** with PostgreSQL row-level polling using `SELECT ... FOR UPDATE SKIP LOCKED`. Payment aggregate mutations and event envelopes commit atomically within the local ACID boundary. | Default 500ms fixed delay is configuration, not a latency guarantee. Sends wait synchronously while DB locks are held; retries can reorder delivery and a crash after broker acceptance can duplicate events. |
| **2** | **Consumer Crash Window & Redeliveries** | Short preparation transaction, independently committed durable simulator operation, then atomic payment completion and `consumed_events` marker. Replays validate identity, payload and terminal eligibility. | Repeated calls share one immutable simulated outcome. When all attempts are used up or Kafka lost the event, a [search once a minute](docs/failure-handling-and-retries.md#payments-that-stay-unfinished) sends the original event again, at most three times. A provider that never answers stays unresolved. |
| **3** | **Consumer Head-of-Line (HoL) Blocking** | **Non-Blocking Multi-Topic Retries** using Spring Kafka `@RetryableTopic` with exponential backoff (1s, 2s, max 3 attempts) and automated Dead Letter Topic (`kaipay.payment.requests-dlt`) routing. | Delayed retries free the primary listener after failure; a slow synchronous call still blocks it until the call returns. Retry topics require more resources and relax original ordering. |
| **4** | **Financial Balance Integrity** | **Double-Entry Ledger** validates generated capture/refund journals before posting; balances are projected from retained entries. | Aggregate queries cost reads. Balanced entries alone do not prove correct ownership, source relationships or fees; the separate operator audit checks structural relationships without certifying fee policy. |
| **5** | **Concurrent Over-Refund Race Conditions** | **Pessimistic Write Locking (`PESSIMISTIC_WRITE`)** on parent payment records (`SELECT ... FOR UPDATE`) during refund calculation and persistence. | Serializes concurrent refunds for the exact same payment, but prevents concurrent refund requests from exceeding the original captured transaction amount. |

---

## 4. Technology Stack

| Layer / Component | Technology | Version | Purpose & Architectural Rationale |
| :--- | :--- | :--- | :--- |
| **Language** | Java | 25 (LTS) | Virtual threads readiness, pattern matching, record classes, strong type safety |
| **Framework** | Spring Boot | 4.1.4 | Portfolio-grade DI container, Spring Data JPA, Spring Kafka, declarative transactions |
| **Message Broker** | Apache Kafka | Client 4.2.2; dev broker 3.8.0 (KRaft) | High-throughput distributed log, partition ordering, KRaft consensus (ZooKeeper-less) |
| **Database** | PostgreSQL | 16-alpine | ACID relational integrity, `SKIP LOCKED` row queuing, partial indexes, atomic constraints |
| **Schema Migration**| Flyway | 12.4.0 | Version-controlled relational database migrations (V1 through V20) |
| **Integration Testing**| Testcontainers | 2.0.5 | Ephemeral Docker containers for PostgreSQL 16 and Kafka 4.2.2 |
| **Frontend Framework**| React | 18.3.1 | Declarative component UI for operational payments, double-entry ledger, outbox & DLT views |
| **Build Tool** | Vite | 6.4.3 (lockfile) | Development server and production bundling |
| **Type System** | TypeScript | 5.9.3 (lockfile) | Type checking for API contracts, event payloads, and ledger journal models |
| **Styling** | Tailwind CSS | 3.4.19 (lockfile) | Utility-first CSS design system |
| **Icons** | Lucide React | 0.475.0 | Clean financial and operational telemetry icon set |

Versions come from [backend dependency management](backend/pom.xml), the [frontend lockfile](frontend/package-lock.json) and [local Compose](docker-compose.yml). Spring Boot 4.1.4 manages Spring Framework 7.0.12, Security 7.1.4, Spring Kafka 4.1.4 and Hibernate 7.4.18.Final; Kafka clients are 4.2.2. The [migration inventory](backend/src/main/resources/db/migration) is **V1–V20**: V6 outbox retry scheduling, V7 identities, V8 durable simulator, V9 MYR defaults, V10 webhooks, V11 authorization reports, V12 simulated payouts, V13 merchant status history, V14 merchant applications, V15 merchant user invitations, V16 merchant integration keys, V17 merchant callbacks, V18 payer checkouts, V19 merchant return addresses and V20 events that were sent again. The standalone accounting audit adds no migration. Boot's Jackson 2 compatibility module preserves existing JSON contracts and will require future migration. The development Compose broker remains 3.8.0; it is not a hosting recommendation.

---

## 5. Core Features

- **Payment Lifecycle**: Finite state machine supporting `CREATED`, `PROCESSING`, `AUTHORIZED`, `CAPTURED`, `REFUND_PENDING`, `PARTIALLY_REFUNDED`, `REFUNDED`, `DECLINED`, and `FAILED`. DLT routing alone does not fail a payment or establish a business decline.
- **Request Idempotency**: Payment creation uses merchant/key-scoped records and SHA-256 over amount, currency, customer, payment method and metadata representation; matching retries return the stored creation response. Refund replay compares payment, amount and reason semantically. SHA-256 fingerprints are not authentication credentials.
- **Transactional Outbox Worker**: Default 500ms fixed delay, batch size 20, due-time retries with bounded exponential backoff and oversized-record quarantine. Broker sends wait up to 4s each while the transaction holds row locks; ordinary failures retain retry eligibility.
- **Resilient Kafka Processing**: Routing by aggregate ID, manual immediate consumer offset acknowledgment, and delayed retry topics. Authorization handles initiation events only; capture/refund notifications do not repeat financial work.
- **Poison Pill & Failure Simulation**: Deterministic amount-based triggers in `MockBankAcquirerClient`:
  - **`RM8,888.00`**: Transient gateway timeout on attempts 1 & 2, succeeds on attempt 3 via retry topic.
  - **`RM7,777.00`**: Persistent gateway timeout exhausting the delivery's 3 attempts and routing to DLT; payment remains `PROCESSING` with unresolved durable evidence.
  - **`RM6,666.00`**: Durable definitive no-acceptance result; atomically finalizes `FAILED` and a consumer marker before non-retryable diagnostic routing to DLT.
  - **`RM9,999.00`**: Business decline (`INSUFFICIENT_FUNDS`), transitioning payment to `DECLINED`.
- **Double-Entry Financial Ledger**: Multi-tenant chart of accounts, capture and reversing refund journals, percentage fee reversal and a fixed capture component that is not explicitly reversed. A refund in parts gives back the same fee as one full refund.
- **Merchant Access**: Persisted user memberships authorize requested merchant context; resource ownership checks scope payments, refunds, balances and journals. Administrators have separate diagnostic access.
- **Interactive UI**: Merchant dashboards and lifecycle controls, plus separate administrator outbox/DLT inspectors and a list of unfinished payments. Outbox/DLT views poll periodically and omit raw payloads and exception details.

Simulator outcomes and evaluation counts live in PostgreSQL; a retry, event ID or consumer group cannot create a second authorization identity for a payment. New simulated financial activity supports only MYR using integer sen (100 sen = RM1.00). The existing `amountCents` / `amount_cents` names mean sen for MYR. Currency must exactly match the stored payment. Authorization recovery never captures, refunds or posts ledger entries. DLT is evidence-only; there is no automatic DLT replay, terminal-state reopening or real-provider integration.

Historical financial rows retain their original currency and amount; they are never converted or relabeled. Exact stored idempotent responses and historical authorization evidence remain replayable without new activity. New capture/refund, authorization intent and unresolved simulator evaluation require MYR. A conflicting historical account is preserved and blocks new posting through that identity; no automatic account migration is provided. Balance KPI projections cover MYR only; journal/payment/refund history displays its original units, and mixed-currency journal totals are unavailable. Legacy deliveries without currency retain their original USD interpretation and must match stored evidence. V9 changes only defaults for future omitted account/entry/refund currencies; apply upgrades separately under operator control.

**V8 upgrade compatibility:** stop all old application writers/listeners before applying the additive schema and starting the updated application; mixed old/new recovery writers are unsupported. Retain operations with their payments, and never reuse payment UUIDs or purge outcome rows independently. Existing final payments can be handled without inventing provider history; historical `PROCESSING` payments without a durable operation are quarantined for separate operator review. New `CREATED` payments can enter the durable path. Rolling back to the old memory-based simulator after new operations begin is unsafe. Source publication does not apply a migration or deploy the application.

---

## 6. System Flows & Accounting Model

### 6.1. Payment Processing Lifecycle Flow

```
1. Client submits POST /v1/payments (with Idempotency-Key & X-Merchant-Id).
2. Authenticated merchant context and resource access are checked.
3. PaymentService starts Local DB Tx:
   - Checks merchant/key-scoped idempotency_records using a hash of request fields; matching replay returns the original creation response.
   - Persists Payment aggregate (status = CREATED).
   - Persists EventEnvelope<PaymentInitiatedEvent> in payment_events_outbox (status = PENDING).
   - Commits Local DB Tx.
4. OutboxEventPublisher polls pending events using SELECT ... FOR UPDATE SKIP LOCKED:
   - Emits message to Kafka topic 'kaipay.payment.requests' (partition key = paymentId).
   - Updates outbox record (status = PUBLISHED, published_at = NOW()).
5. PaymentProcessingConsumer receives event:
   - Validates the delivery against stored payment identity, amount, currency and retained evidence.
   - Tx1: Locks the payment; creates durable simulator intent and transitions CREATED to PROCESSING atomically, or validates recovery eligibility.
   - After Tx1 commits, calls MockBankAcquirerClient.authorize(...) outside a payment transaction.
   - S: The simulator independently commits its operation evaluation/outcome before returning or throwing a timeout.
   - Tx2: Validates the definitive stored outcome; commits AUTHORIZED (approval), DECLINED (business decline), or FAILED (definitive no acceptance), with consumed_events atomically.
   - An unresolved timeout leaves PROCESSING and has no completion marker; Kafka drives the retries. After three timeouts the payment is left alone. One that an outage interrupted earlier can be sent again from the outbox. DLT records diagnostic evidence only.
   - Manually acknowledges Kafka consumer offset.
```

---

### 6.2. Double-Entry Accounting Model (Capture & Refund)

KaiPay enforces the strict double-entry balance invariant:
$$\sum \text{Debits} = \sum \text{Credits}$$

#### Chart of Accounts
- **`1000-CUSTOMER-RECEIVABLE`** (Type: `ASSET`): Represents simulated customer funds receivable.
- **`2000-MERCHANT-{ID}-LIABILITY`** (Type: `LIABILITY`): Represents simulated platform liability to the merchant.
- **`2100-PAYOUTS-IN-TRANSIT`** (Type: `LIABILITY`): Simulated payouts created but not yet completed.
- **`4000-PLATFORM-FEE-REVENUE`** (Type: `REVENUE`): Platform transaction fee revenue.

#### Capture Fee Policy
- $\text{FeeCents} = \min\big(\text{GrossAmount}, \; \text{round}(\text{GrossAmount} \times 2.9\%) + 30\big)$
- $\text{NetMerchantCents} = \text{GrossAmount} - \text{FeeCents}$

#### Refund Fee Policy
- Variable processing fee (2.9%) is refunded proportionally and rounded on the total: $\text{FeeRefundCents} = \text{round}(\text{RefundedSoFar} \times 2.9\%) - \text{FeeAlreadyReturned}$, at least 0 and at most the refund itself. $\text{RefundedSoFar}$ includes this refund. Any split ends at the fee of one full refund.
- The fixed simulated fee (30 sen / RM0.30) is retained on refunds. This is a demonstration formula, not actual Malaysian provider, interchange or network pricing.
- In the example below, full refund leaves the merchant at -RM0.30 and platform at +RM0.30. Small captures cap the original fee at gross. Fixed-fee retention is not a universal net-balance formula.

#### Exact Capture & Refund Journal Entries (RM120.00 Capture, RM40.00 Partial Refund, RM80.00 Remaining Refund)

```
====================================================================================================
1. Payment Capture (RM120.00 MYR)
   - Gross Amount: RM120.00 | Fee (2.9% + RM0.30): RM3.78 | Net Merchant: RM116.22
----------------------------------------------------------------------------------------------------
Account                                    Type        Debit (MYR)         Credit (MYR)
----------------------------------------------------------------------------------------------------
1000-CUSTOMER-RECEIVABLE                   ASSET       RM 120.00            -
2000-MERCHANT-LIABILITY                    LIABILITY   -                   RM 116.22
4000-PLATFORM-FEE-REVENUE                  REVENUE     -                   RM   3.78
----------------------------------------------------------------------------------------------------
SUBTOTAL:                                              RM 120.00            RM 120.00 (BALANCED)

====================================================================================================
2. Partial Refund (RM40.00 MYR)
   - Refund Amount: RM40.00 | Fee Refund (2.9%): RM1.16 | Net Merchant Debit: RM38.84
----------------------------------------------------------------------------------------------------
Account                                    Type        Debit (MYR)         Credit (MYR)
----------------------------------------------------------------------------------------------------
2000-MERCHANT-LIABILITY                    LIABILITY   RM  38.84            -
4000-PLATFORM-FEE-REVENUE                  REVENUE     RM   1.16            -
1000-CUSTOMER-RECEIVABLE                   ASSET       -                   RM  40.00
----------------------------------------------------------------------------------------------------
SUBTOTAL:                                              RM  40.00            RM  40.00 (BALANCED)

====================================================================================================
3. Full Remaining Refund (RM80.00 MYR)
   - Refund Amount: RM80.00 | Fee Refund (2.9%): RM2.32 | Net Merchant Debit: RM77.68
----------------------------------------------------------------------------------------------------
Account                                    Type        Debit (MYR)         Credit (MYR)
----------------------------------------------------------------------------------------------------
2000-MERCHANT-LIABILITY                    LIABILITY   RM  77.68            -
4000-PLATFORM-FEE-REVENUE                  REVENUE     RM   2.32            -
1000-CUSTOMER-RECEIVABLE                   ASSET       -                   RM  80.00
----------------------------------------------------------------------------------------------------
SUBTOTAL:                                              RM  80.00            RM  80.00 (BALANCED)

====================================================================================================
FINAL LIFECYCLE RECONCILIATION
- Total Customer Receivable Debits (RM120.00) == Total Customer Receivable Credits (RM40.00 + RM80.00) = RM0.00
- Merchant Payable Balance: Credit RM116.22 - Debit RM38.84 - Debit RM77.68 = -RM0.30 (Fixed fee retained)
- Platform Revenue Balance: Credit RM3.78 - Debit RM1.16 - Debit RM2.32 = +RM0.30 (Platform earned revenue)
====================================================================================================
```

---

## 7. Visual Portfolio Assets

Fresh desktop browser captures of the real local application. Sections 7.2 and 7.8 were captured at source revision [73ab7d7](https://github.com/KAIYI7/KaiPay/commit/73ab7d7201f4b4c35f5a80c3b60afdb4b73dde6d); the others at [5b26214](https://github.com/KAIYI7/KaiPay/commit/5b26214a6d4ba4f3af0b4e461a12cfd7ce0dc2ca). All identities, identifiers and financial data are disposable synthetic examples. Merchant transactions below were executed through authenticated application APIs; the reconciliation mismatch is a separate, deliberately constructed fixture. These native JPEG captures have no pixel edits; no interface content or financial results were altered for the images. They show the local application, not the public demo. External webhook dispatch remains disabled. See the [local walkthrough](docs/local-demo.md).

### 7.1. Merchant MYR Dashboard
![KaiPay Financial Overview Dashboard](docs/screenshots/dashboard.jpg)
*Five application-created synthetic payments in the assigned merchant workspace. Two captures and a partial refund produce RM164.37 merchant balance, RM209.90 captured volume, RM5.53 net fees and RM40.00 refunds. These are simulated ledger projections, captured before simulated payouts were added.*

---

### 7.2. Payment State Machine & Lifecycle Management
![KaiPay Payment Lifecycle & Idempotency Stepper](docs/screenshots/payment-details.jpg)
*An actual local application flow: an RM120.00 sale from the checkout simulator (7.8), authorized and captured, followed by a completed RM40.00 partial refund with RM80.00 remaining. Query re-reads the payment, its refunds and its webhook deliveries from KaiPay; it does not contact a real gateway. The displayed customer UUID, request key and simulator reference are synthetic. Capture/refund records local accounting, not bank settlement.*

---

### 7.3. Double-Entry Financial Ledger & Balanced Journals
![KaiPay Double-Entry Ledger Explorer](docs/screenshots/double-entry-ledger.jpg)
*The RM40.00 refund journal from an equivalent RM120.00 sale and RM40.00 refund captured at 5b26214: RM38.84 merchant-liability debit plus RM1.16 fee-revenue debit equals RM40.00 customer-receivable credit. The journal balances; this view is separate from the operator-only accounting consistency audit.*

---

### 7.4. Transactional Outbox Stream Monitor
![KaiPay Transactional Outbox Buffer Monitor](docs/screenshots/outbox-stream.jpg)
*Separate ADMIN diagnostics show eight published initiation, capture and refund events from the synthetic application operations. Raw payloads and error details are omitted. Publication is asynchronous and may duplicate; the screenshot does not establish exactly-once delivery or throughput.*

---

### 7.5. Dead Letter Topic (DLT) & Poison Pill Graveyard
![KaiPay Dead Letter Topic Explorer](docs/screenshots/dlt-explorer.jpg)
*One real local diagnostic from the RM6,666.00 definitive-no-acceptance simulator scenario. The application finalized `FAILED` before diagnostic DLT routing; the DLT itself did not change payment state. Browser payload/exception omissions remain visible. No replay action is offered.*

---

### 7.6. Authorization Reconciliation — Constructed Mismatch
![Stored authorization report showing a constructed synthetic request mismatch](docs/screenshots/reconciliation.jpg)
*A separate merchant named “Synthetic Mismatch Fixture” contains a deliberately inserted RM50.01 payment versus RM50.00 simulator request, with no initiation event. The actual operator CLI produced this stored `REQUEST_MISMATCH` report; the UI displays its evidence without repair. This fixture illustrates detection, not a failure observed in the application-created payments or a capture/refund accounting assessment.*

---

### 7.7. Webhooks — Unenrolled Delivery History
![Merchant webhook page with no enrolled endpoint and empty delivery history](docs/screenshots/webhooks.jpg)
*The real merchant view shows no enrolled endpoint, no historical backfill and an empty delivery history. Runtime dispatch was separately verified disabled, with zero endpoints, deliveries or attempts. This image demonstrates the unenrolled view, not successful webhook delivery.*

---

### 7.8. Checkout Simulator — Simulated Payer View
![KaiPay checkout simulator with merchant test controls and a simulated payer view of an approved RM120.00 sale](docs/screenshots/checkout-simulator.jpg)
*The merchant-side checkout simulator. The left panel picks an order amount and a simulator outcome; each outcome uses the amount that KaiPay's simulated acquirer reacts to (RM9,999.00 insufficient funds, RM6,666.00 rejection, RM8,888.00 approval after two timeouts, RM7,777.00 no answer). The right panel previews the payer view inside the signed-in merchant session; it is not a public payment page. This RM120.00 Approve sale is the payment shown in 7.2. No card, wallet or bank details are collected and no real money moves.*

---

## 8. Running the Project

### Dedicated Port Map

The development configuration uses these conventional ports. Compose data/management ports and the local backend bind to loopback; distinct port numbers alone do not establish isolation.

| Service | Container / Process | Host Port | Internal Port | Environment / Connection String |
| :--- | :--- | :--- | :--- | :--- |
| **KaiPay Backend API** | Spring Boot | **`28080`** | `28080` | `http://localhost:28080` |
| **KaiPay Frontend UI** | Vite / React | **`28081`** | `28081` | `http://localhost:28081` |
| **KaiPay PostgreSQL** | Docker (`postgres:16-alpine`) | **`25432`** | `5432` | `jdbc:postgresql://localhost:25432/kaipay` |
| **KaiPay Apache Kafka** | Docker (`apache/kafka:3.8.0`) | **`29092`** | `9094` | `localhost:29092` (containers use `kafka:9092`) |
| **KaiPay Kafka-UI** | Docker (`provectuslabs/kafka-ui`) | **`28048`** | `8080` | `http://localhost:28048` |

---

### Prerequisites
- **JDK 25** installed.
- **Git** and internet access for the clone and initial Maven/npm dependencies and Docker images. Set `JAVA_HOME` to JDK 25 if another JDK is selected; check `java -version` and the runtime reported by the Maven wrapper.
- **Node.js 22+** and **npm** recommended for the locked frontend toolchain; use `npm ci`.
- **Docker** and **Docker Compose** running.

Obtain the public source, then run infrastructure commands from its root:

```bash
git clone https://github.com/KAIYI7/KaiPay.git
cd KaiPay
docker compose version
node --version
npm --version
```

The commands below assume the listed ports are free and the Compose containers and database belong to this checkout. Inspect `docker compose ps -a` and `docker volume ls` first: a new clone does not imply a new database. Compose uses fixed `kaipay-*` container names and a persistent PostgreSQL volume. For a parallel checkout, use distinct container names, host ports and a unique Compose project/volume; `-p` alone does not change fixed names or host ports. Update backend connection variables and the frontend proxy if changing ports. Never reset an existing dataset to complete this walkthrough.

The explicit `local` profile supplies the shipped Compose connection defaults; no ignored local file is required. Copying `.env.example` to `.env` does **not** export variables to Java, Maven or the account CLI. Set overrides in the terminal that starts each process; see [backend configuration](backend/README.md#configuration).

---

### Step 1: Start Infrastructure (PostgreSQL, Kafka, Kafka-UI)
From the repository root:
```bash
docker compose up -d
```
Verify container status:
```bash
docker compose ps
```

---

### Step 2: Package & Start Backend Application

In a new terminal, from the repository root, package the executable JAR needed by both the server and account CLI. On Bash:

```bash
cd backend
sh ./mvnw -version
sh ./mvnw clean package -DskipTests
java -jar target/KaiPay-0.0.1-SNAPSHOT.jar --spring.profiles.active=local
```

On Windows PowerShell:

```powershell
cd backend
.\mvnw.cmd -version
.\mvnw.cmd clean package -DskipTests
java -jar target/KaiPay-0.0.1-SNAPSHOT.jar --spring.profiles.active=local
```

This compiles and packages source while skipping test execution; run the separate [verification commands](#9-automated-testing-strategy) for regression coverage. A system Maven installation is optional: the committed wrapper selects Maven 3.9.16. `spring-boot:run` alone does not create the packaged JAR.

Wait for the backend's `Started KaiPayApplication` log. The explicit local profile binds the API to loopback on port `28080` for HTTP development, while keeping authentication and CSRF enabled. Flyway applies V1–V20 to a new database and seeds synthetic merchants/customers, with no login accounts. In a second terminal, follow [operator provisioning](backend/README.md#operator-provisioning), including its database environment setup, to create separate individual MERCHANT and ADMIN accounts before signing in. Review compatibility before upgrading retained data. Ordinary deployment configuration requires explicit database/broker settings and Secure cookies.

---

### Step 3: Start Frontend Dashboard

In another terminal, from the repository root:

```bash
cd frontend
npm ci
npm run dev
```
*The management dashboard will be available at `http://localhost:28081`.*

Sign in with the individual account just provisioned. Follow the [merchant walkthrough](docs/local-demo.md#merchant-walkthrough) for authorization, capture, partial/full refund and balanced journals. Reconciliation displays manually generated reports; external webhook dispatch remains disabled.

---

### Step 4: Verify Live Operational Endpoints
- **Frontend Dashboard**: [http://localhost:28081](http://localhost:28081)
- **Kafka-UI Management Console**: [http://localhost:28048](http://localhost:28048)
- **Merchant Balance Endpoint**: `GET http://localhost:28080/v1/ledger/balance` (requires an authenticated merchant session and assigned `X-Merchant-Id`)
- **Transactional Outbox Event Stream**: `GET http://localhost:28080/v1/events/outbox` (ADMIN session)
- **Dead Letter Topic (DLT) Events**: `GET http://localhost:28080/v1/events/dlt` (ADMIN session)
- **Unfinished Payments**: `GET http://localhost:28080/v1/events/unfinished` (ADMIN session)

Kafka advertises separate host and container listeners so both the local backend and Kafka-UI can connect. These local management ports are unauthenticated; keep them on loopback. Sign out and stop the frontend/backend with Ctrl+C when finished. From the same repository root/project, `docker compose down` stops its infrastructure while retaining PostgreSQL data. Remove volumes only after confirming they are disposable and task-owned; never use a broad Docker prune for this walkthrough.

---

## 9. Automated Testing Strategy

The repository contains unit, component and real PostgreSQL/Kafka integration tests. Counts and run times vary by revision and environment; this overview does not present an old test transcript as a current result.

| Behavior | Source evidence |
| :--- | :--- |
| Atomic authorization completion, redelivery and durable simulator outcomes | [Transaction tests](backend/src/test/java/com/lky/kaipay/payment/consumer/PaymentAuthorizationTransactionIntegrationTest.java), [recovery tests](backend/src/test/java/com/lky/kaipay/payment/AuthorizationRecoveryIntegrationTest.java), [simulator tests](backend/src/test/java/com/lky/kaipay/payment/service/acquirer/SimulatedAuthorizationOperationIntegrationTest.java) |
| Refund concurrency and ledger invariants | [Refund integration tests](backend/src/test/java/com/lky/kaipay/refund/RefundIntegrationTest.java), [ledger tests](backend/src/test/java/com/lky/kaipay/ledger) |
| Outbox broker outage and retries | [Outage integration tests](backend/src/test/java/com/lky/kaipay/outbox/service/OutboxKafkaOutageIntegrationTest.java) |
| Signed delivery, guarded transport, sender crash and receiver restart | [Webhook delivery tests](backend/src/test/java/com/lky/kaipay/webhook/delivery) — isolated fixtures, not evidence of deployed egress safety |
| Authorization report classification, replay and visibility | [Reconciliation tests](backend/src/test/java/com/lky/kaipay/reconciliation) |
| Simulated payout lifecycle, competing runs, crash recovery and visibility | [Payout tests](backend/src/test/java/com/lky/kaipay/payout) |
| Read-only structural accounting checks and HTTP nonexposure | [Accounting audit tests](backend/src/test/java/com/lky/kaipay/ledger/audit) |
| Browser role/session isolation, historical currency and report views | [Frontend tests](frontend/src) — mocked HTTP component evidence, distinct from a live browser/backend demonstration |
| Payment, refund and ledger, separate merchants, sign-out, languages, the payer's page and the public demo in a real browser | [Browser tests](e2e/README.md) — the real pages, backend, PostgreSQL and Kafka in Chromium, and the main flows also in Firefox and WebKit |

Run backend verification with **JDK 25**, Maven and working Docker/Testcontainers:

```bash
cd backend
sh ./mvnw verify
```

On Windows use `.\mvnw.cmd verify` from `backend/`. The wrapper requires JDK 25 and internet access on first use; subsequent builds may reuse dependency/image caches.

[PIT](https://pitest.org) tests the tests: it changes the code in small ways and lists each change that no unit test notices. It runs only on request, not in CI, and needs no Docker:

```bash
cd backend
sh ./mvnw -Pmutation test-compile pitest:mutationCoverage
```

It covers the rules for payment states, ledger entries, balances, payouts, authorization reports and sign-in limits, as far as tests without containers reach them. `RefundService` and `PayoutService` are left out, because only the integration tests check them. Those tests may also notice a change that PIT lists. The report is `backend/target/pit-reports/index.html`.

Run frontend checks separately:

```bash
cd frontend
npm ci
npm test
npm run build
```

The frontend build includes TypeScript checking. Testcontainers uses PostgreSQL 16 and Kafka 4.2.2 fixtures; the development Compose broker is 3.8.0. Passing these tests does not establish real-bank behavior, a load benchmark or hosting readiness.

---

## 10. Project Directory Layout

The [code map](docs/code-map.md) says which file to open for which question.

```
KaiPay/
├── backend/                             # Spring Boot 4.1.4 application (Java 25)
│   ├── src/main/java/com/lky/kaipay/
│   │   ├── common/                      # EventEnvelope, Base DTOs, Kafka & DB Config
│   │   ├── consumer/                    # Deduplication service & consumed_events tracking
│   │   ├── customer/                    # Customer entity & repository
│   │   ├── dlt/                         # DLT admin controller, entity & repository
│   │   ├── integration/                 # API keys, API for merchants' servers, payer's payment link
│   │   ├── ledger/                      # Double-entry ledger service, journals, accounts
│   │   ├── merchant/                    # Merchant tenant entity and controller
│   │   ├── onboarding/                  # Merchant applications, admin review & atomic approval
│   │   ├── outbox/                      # Transactional outbox publisher & admin controller
│   │   ├── payment/                     # Payment aggregate, FSM, consumer, acquirer client & recovery
│   │   ├── refund/                      # Refund service, controller, and pessimistic locking
│   │   ├── security/                    # Identities, invitations, sessions, CSRF, memberships
│   │   ├── sharedstate/                 # Optional Redis: sessions and limits for several instances
│   │   ├── webhook/                     # Durable signed notification infrastructure
│   │   ├── payout/                      # Simulated itemized payouts: operator command and read-only APIs
│   │   └── reconciliation/              # Manual authorization reports and read-only APIs
│   ├── src/main/resources/
│   │   ├── application.yaml             # Dedicated ports & Kafka/Postgres config
│   │   └── db/migration/                # Flyway migrations V1 through V20
│   └── src/test/java/                   # Unit and real PostgreSQL/Kafka integration tests
├── frontend/                            # React 18 / TypeScript Operational Dashboard
│   ├── src/
│   │   ├── api/                         # Typed REST API clients (payment, ledger, outbox, dlt)
│   │   ├── components/                  # Navigation layout, sidebar, modal inspectors
│   │   ├── models/                      # TypeScript models for payments, ledger, outbox, dlt
│   │   ├── pages/                       # Dashboard, Payment Details, Ledger, Outbox, DLT
│   │   ├── App.tsx                      # Route declarations
│   │   └── main.tsx                     # React root & TanStack Query client setup
│   ├── package.json                     # React 18.3, Vite 6.4 (locked), Tailwind CSS 3.4
│   └── vite.config.ts                   # Port 28081 configuration & proxy rules
├── docker-compose.yml                   # Postgres 16 (25432), Kafka 3.8 (29092), Kafka-UI (28048)
├── load-test/                           # Repeatable load test on its own disposable stack
├── e2e/                                 # Browser tests on their own disposable stack
├── deploy/                              # Files of the public demo server
├── scripts/                             # Launcher of the local demo, and its tests
├── experimental-bridge/                 # Separate experiment: receiver of wallet notifications
├── android-bridge/                      # Separate experiment: its Android app
├── .github/workflows/                   # CI: backend, frontend and browser tests
├── docs/                                # Technical documentation suite
│   ├── code-map.md                      # Which file to open for which question
│   ├── architecture-reality-check.md    # Source-linked implementation review
│   ├── event-catalog.md                 # Domain event schemas and topic topology
│   ├── failure-handling-and-retries.md  # Non-blocking retries, DLT, and deduplication
│   ├── double-entry-ledger.md           # Accounting proofs and balance projections
│   ├── merchant-onboarding.md           # Simulated merchant applications and two-person approval
│   ├── engineering-benchmark.md         # Architectural tradeoffs and improvement proposals
│   ├── engineering-journal-...md        # Engineering post-mortem & distributed systems lessons
│   └── screenshots/                     # Current synthetic merchant/admin browser captures
├── .env.example                         # Environment variable configuration template
├── .gitignore                           # Git hygiene configuration
└── LICENSE                              # MIT License
```

---

## 11. Public Documentation Catalog

The [merchant webhook contract](docs/webhooks.md) covers signed lifecycle notifications, receiver deduplication, delivery visibility and retry limits. Delivery is off by default. A local mode sends to approved addresses on the same computer; the application cannot send to any other address.

The [simulated authorization reconciliation contract](docs/reconciliation.md) describes bounded manual comparison of durable simulator outcomes with payment evidence, immutable reports and read-only merchant/admin visibility. Reconciliation never changes financial records; capture/refund accounting and real bank clearing are outside its assessed scope.

The [internal accounting consistency audit](docs/internal-accounting-audit.md) provides a bounded, standalone read-only operator report of capture/refund/payout source relationships, journal balance, ownership and currency. It creates no persistent reports or HTTP surface and does not assess fee policy, provider outcomes or bank settlement.

The [simulated payout contract](docs/payouts.md) describes itemized merchant payouts: lifecycle journals, invariants, the operator command and read-only views. No bank transfer takes place.

For implementation reviews, event contracts, accounting models, and engineering tradeoffs, refer to the public documents in [`docs/`](docs/):

| Document | Description |
| :--- | :--- |
| **[Code Map](docs/code-map.md)** | Which file to open for which question, a short tour, and what each package contains. |
| **[Architecture Reality Check](docs/architecture-reality-check.md)** | Source-linked review of implementation behavior, transaction boundaries, and limitations. |
| **[Domain Event Catalog](docs/event-catalog.md)** | Formal schema specifications for `EventEnvelope<T>`, domain events, topic topologies, and serialization rules. |
| **[Failure Handling & Non-Blocking Retries](docs/failure-handling-and-retries.md)** | Failure taxonomy, Spring Kafka `@RetryableTopic` + `@DltHandler` mechanics, and consumer deduplication algorithms. |
| **[Double-Entry Financial Ledger](docs/double-entry-ledger.md)** | Chart of accounts, mathematical balance proofs ($\sum \text{Debits} = \sum \text{Credits}$), 3-way journals, and balance queries. |
| **[Security and Access](docs/security.md)** | Sign-in, sessions, roles, separation between merchants, limits, several instances and the public demo mode. |
| **[Integration API](docs/integration-api.md)** | How a merchant's own server creates payments, and the payer's private link. |
| **[Merchant Onboarding](docs/merchant-onboarding.md)** | Simulated merchant applications and their approval by two administrators. |
| **[Error Codes](docs/error-codes.md)** | The codes in error answers and what they mean. |
| **[Languages and Glossary](docs/translation-glossary.md)** | How the English and Chinese pages are translated. |
| **[Local Demo](docs/local-demo.md)** and **[Demo Launcher](docs/demo-launcher-policy.md)** | A walkthrough on your own computer, and the rules of the script that starts it. |
| **[Load Testing](docs/load-testing.md)** | Measured throughput and waiting times on a laptop, what limits them, a second instance against a larger batch, and what happens when an instance or Redis fails. |
| **[Public Demo Server](deploy/README.md)** | How the public demo runs behind a Cloudflare Tunnel, its nightly reset, its limits, and what it keeps. |
| **[Engineering Benchmark](docs/engineering-benchmark.md)** | Architectural tradeoffs, current limitations, and proposed improvements. |
| **[Engineering Journal & Lessons Learned](docs/engineering-journal-lessons-learned.md)** | Detailed engineering post-mortem on dual-write traps, `SKIP LOCKED` tuning, and consumer crash recovery. |

---

## 12. License

This project is licensed under the MIT License. See [LICENSE](LICENSE) for details.
