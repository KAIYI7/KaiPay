# Code map

Where to find what in KaiPay. Each row names the file to open first and a test that shows the behavior.

## The short tour

Read these seven files in this order to follow one payment from the request to the ledger.

1. [PaymentController](../backend/src/main/java/com/lky/kaipay/payment/api/PaymentController.java): the HTTP requests of a merchant.
2. [PaymentService](../backend/src/main/java/com/lky/kaipay/payment/service/PaymentService.java): `createPayment` stores the payment, its event and the answer for a repeated request in one transaction. `capturePayment` is here too.
3. [OutboxEventPublisher](../backend/src/main/java/com/lky/kaipay/outbox/service/OutboxEventPublisher.java): sends stored events to Kafka.
4. [PaymentProcessingConsumer](../backend/src/main/java/com/lky/kaipay/payment/consumer/PaymentProcessingConsumer.java): receives the event and asks the simulated bank. The retry rules and the dead letter handler are here.
5. [AuthorizationRecoveryService](../backend/src/main/java/com/lky/kaipay/payment/service/AuthorizationRecoveryService.java): the two short transactions before and after the bank's answer.
6. [LedgerService](../backend/src/main/java/com/lky/kaipay/ledger/service/LedgerService.java): balanced journals for captures, refunds and payouts.
7. [RefundService](../backend/src/main/java/com/lky/kaipay/refund/service/RefundService.java): refunds, with a lock on the payment.

## By question

In the test names, `IntegrationTest` means real PostgreSQL, and Kafka where the test needs it, in containers.

| Question | Open first | Test |
| --- | --- | --- |
| Which states can a payment have? | [PaymentStatus](../backend/src/main/java/com/lky/kaipay/payment/domain/PaymentStatus.java) | [PaymentStateMachineUnitTest](../backend/src/test/java/com/lky/kaipay/payment/domain/PaymentStateMachineUnitTest.java) |
| What happens when a request is sent twice? | [IdempotencyService](../backend/src/main/java/com/lky/kaipay/payment/service/IdempotencyService.java) | [PaymentIntegrationTest](../backend/src/test/java/com/lky/kaipay/payment/PaymentIntegrationTest.java) |
| What if Kafka is away? | [OutboxEventPublisher](../backend/src/main/java/com/lky/kaipay/outbox/service/OutboxEventPublisher.java) | [OutboxKafkaOutageIntegrationTest](../backend/src/test/java/com/lky/kaipay/outbox/service/OutboxKafkaOutageIntegrationTest.java) |
| What if an event arrives twice? | [AuthorizationRecoveryService](../backend/src/main/java/com/lky/kaipay/payment/service/AuthorizationRecoveryService.java) | [PaymentDeduplicationIntegrationTest](../backend/src/test/java/com/lky/kaipay/payment/consumer/PaymentDeduplicationIntegrationTest.java) |
| How does the simulated bank decide? | [SimulatedAuthorizationOperation](../backend/src/main/java/com/lky/kaipay/payment/service/acquirer/SimulatedAuthorizationOperation.java) | [MockBankAcquirerClientUnitTest](../backend/src/test/java/com/lky/kaipay/payment/service/acquirer/MockBankAcquirerClientUnitTest.java) |
| What if all attempts are used up? | [PaymentRecovery](../backend/src/main/java/com/lky/kaipay/payment/recovery/PaymentRecovery.java) | [PaymentRecoveryOutageIntegrationTest](../backend/src/test/java/com/lky/kaipay/integration/PaymentRecoveryOutageIntegrationTest.java) |
| How do debits and credits stay equal? | [LedgerService](../backend/src/main/java/com/lky/kaipay/ledger/service/LedgerService.java) | [LedgerFinancialInvariantsIntegrationTest](../backend/src/test/java/com/lky/kaipay/ledger/service/LedgerFinancialInvariantsIntegrationTest.java) |
| Can two refunds together exceed the payment? | [RefundService](../backend/src/main/java/com/lky/kaipay/refund/service/RefundService.java) | [LedgerFinancialInvariantsIntegrationTest](../backend/src/test/java/com/lky/kaipay/ledger/service/LedgerFinancialInvariantsIntegrationTest.java) |
| Who may call which address? | [SecurityConfiguration](../backend/src/main/java/com/lky/kaipay/security/SecurityConfiguration.java) for the browser, [IntegrationSecurityConfiguration](../backend/src/main/java/com/lky/kaipay/integration/IntegrationSecurityConfiguration.java) for API keys and payer links | [DemoSecurityIntegrationTest](../backend/src/test/java/com/lky/kaipay/security/DemoSecurityIntegrationTest.java) |
| What keeps merchants apart? | [ResourceAccess](../backend/src/main/java/com/lky/kaipay/security/ResourceAccess.java), called by [MerchantApplicationService](../backend/src/main/java/com/lky/kaipay/security/MerchantApplicationService.java) | [DemoSecurityIntegrationTest](../backend/src/test/java/com/lky/kaipay/security/DemoSecurityIntegrationTest.java) |
| How do two instances share sessions? | [SharedStateConfiguration](../backend/src/main/java/com/lky/kaipay/sharedstate/SharedStateConfiguration.java) | [SharedStateIntegrationTest](../backend/src/test/java/com/lky/kaipay/sharedstate/SharedStateIntegrationTest.java) |
| How does a merchant's server use the API? | [IntegrationPaymentController](../backend/src/main/java/com/lky/kaipay/integration/IntegrationPaymentController.java) | [IntegrationPaymentIntegrationTest](../backend/src/test/java/com/lky/kaipay/integration/IntegrationPaymentIntegrationTest.java) |
| How are webhooks signed and sent? | [WebhookWorker](../backend/src/main/java/com/lky/kaipay/webhook/delivery/WebhookWorker.java), [WebhookSigner](../backend/src/main/java/com/lky/kaipay/webhook/delivery/WebhookSigner.java) | [webhook/delivery](../backend/src/test/java/com/lky/kaipay/webhook/delivery) |
| Which pages does the dashboard have? | [App.tsx](../frontend/src/App.tsx) | [Browser tests](../e2e/README.md) of the main flows |

## Backend packages

All are below [`backend/src/main/java/com/lky/kaipay`](../backend/src/main/java/com/lky/kaipay). Most are divided by business area and then into `api`, `domain`, `repository` and `service`.

| Package | Contains |
| --- | --- |
| `payment` | Payments, idempotency, the Kafka consumer, the simulated bank (`service/acquirer`) and the search for unfinished payments (`recovery`) |
| `outbox`, `consumer`, `dlt` | Events on their way to Kafka, markers of events that were handled, and dead letters |
| `ledger`, `refund`, `payout` | Accounts and journals, refunds, and simulated payouts |
| `merchant`, `customer`, `onboarding` | Merchants, their customers, and applications that two administrators approve |
| `integration` | API keys, the API for merchants' servers, and the payer's private payment link. Not integration tests |
| `webhook` | Signed messages to a merchant's server, and the approval of its address |
| `reconciliation` | Reports that compare payments with the simulated bank's records |
| `security` | Sign-in, sessions, roles, invitations and the public demo mode |
| `sharedstate` | Sessions and limits in Redis for several instances. Off by default |
| `common` | Error answers, configuration, metrics and the event envelope |

The database schema is in [`db/migration`](../backend/src/main/resources/db/migration), one numbered file for each change.

## Other folders

| Folder | Contains |
| --- | --- |
| [`frontend/src`](../frontend/src) | `pages` (one folder for each page), `components`, `api` (calls to the backend), `models` (types), `i18n` (English and Chinese) |
| [`e2e`](../e2e/README.md) | Browser tests against the real application |
| [`load-test`](../load-test/README.md) | Load test and the checks after it. [Results](load-testing.md) |
| [`deploy`](../deploy/README.md) | The public demo server |
| [`.github/workflows`](../.github/workflows) | The checks of every pull request: backend, frontend and browser tests |
| [`scripts`](../scripts) | The launcher of the local demo and its tests. [How it works](demo-launcher-policy.md) |
| [`docs`](.) | The documents, listed in [the README](../README.md#11-public-documentation-catalog) |
| [`experimental-bridge`](../experimental-bridge/README.md), [`android-bridge`](../android-bridge/README.md) | A separate experiment with wallet notifications. The payment application doesn't use it |
