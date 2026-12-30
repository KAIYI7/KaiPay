# Testing

Which tests KaiPay has, what each kind shows, and how to run them. [CI](../.github/workflows/ci.yml) runs the backend, frontend and browser tests for every pull request, and those of the separate [experimental bridge](../experimental-bridge/README.md).

| Kind | Uses | Shows |
| --- | --- | --- |
| Backend unit tests (`*UnitTest`) | Nothing outside the JVM | Rules for payment states, fees, ledger entries, sign-in limits |
| Backend integration tests (`*IntegrationTest`) | PostgreSQL 16, and Kafka 4.2.2 or Redis where the test needs it, in containers | Transactions, locks, repeated and competing requests, outages |
| Frontend tests | A simulated browser with mocked answers | Pages, roles, sessions, languages |
| [Browser tests](../e2e/README.md) | The built pages, the backend, PostgreSQL and Kafka, in Chromium. The main flows also in Firefox and WebKit | That the parts work together for a person who clicks |
| [Load test](../load-test/README.md), on request | A disposable copy of everything | [How many payments a laptop finishes](load-testing.md), and that each accepted one is correct afterwards |
| [Mutation tests](#do-the-tests-notice-mistakes), on request | The backend unit tests | Whether the tests notice a mistake |

## Where to find the proof

| Behavior | Tests |
| --- | --- |
| Ten identical requests at once create one payment | [PaymentIntegrationTest](../backend/src/test/java/com/lky/kaipay/payment/PaymentIntegrationTest.java) |
| A payment and its event are saved together or not at all | [PaymentIntegrationTest](../backend/src/test/java/com/lky/kaipay/payment/PaymentIntegrationTest.java) |
| Competing refunds never exceed the payment (ten at once in the first test), and every journal is balanced | [LedgerFinancialInvariantsIntegrationTest](../backend/src/test/java/com/lky/kaipay/ledger/service/LedgerFinancialInvariantsIntegrationTest.java), [RefundIntegrationTest](../backend/src/test/java/com/lky/kaipay/refund/RefundIntegrationTest.java) |
| An event waits in the outbox while Kafka can't be reached, and an event can be sent twice | [OutboxRetryIntegrationTest](../backend/src/test/java/com/lky/kaipay/outbox/service/OutboxRetryIntegrationTest.java) |
| An event that arrives twice has one effect, also at the same moment | [PaymentDeduplicationIntegrationTest](../backend/src/test/java/com/lky/kaipay/payment/consumer/PaymentDeduplicationIntegrationTest.java), [AuthorizationRecoveryIntegrationTest](../backend/src/test/java/com/lky/kaipay/payment/AuthorizationRecoveryIntegrationTest.java) |
| A payment's result and the marker that its event was handled are saved together or not at all | [PaymentAuthorizationTransactionIntegrationTest](../backend/src/test/java/com/lky/kaipay/payment/consumer/PaymentAuthorizationTransactionIntegrationTest.java) |
| The simulated bank's answer survives a crash and is used again | [SimulatedAuthorizationOperationIntegrationTest](../backend/src/test/java/com/lky/kaipay/payment/service/acquirer/SimulatedAuthorizationOperationIntegrationTest.java) |
| A broken database connection is tried again | [DatabaseConnectionLossIntegrationTest](../backend/src/test/java/com/lky/kaipay/DatabaseConnectionLossIntegrationTest.java) |
| An outage uses up all attempts, and the payment is finished later, once | [PaymentRecoveryOutageIntegrationTest](../backend/src/test/java/com/lky/kaipay/integration/PaymentRecoveryOutageIntegrationTest.java), [PaymentRecoveryIntegrationTest](../backend/src/test/java/com/lky/kaipay/payment/recovery/PaymentRecoveryIntegrationTest.java) |
| A message that KaiPay can't use is saved as a dead letter, also a broken one, and doesn't hold up the next | [PaymentPoisonPillAndDltIntegrationTest](../backend/src/test/java/com/lky/kaipay/payment/consumer/PaymentPoisonPillAndDltIntegrationTest.java) |
| Merchants can't see or change each other's data | [DemoSecurityIntegrationTest](../backend/src/test/java/com/lky/kaipay/security/DemoSecurityIntegrationTest.java) |
| Two instances share sessions and limits, and what happens while Redis is away | [SharedStateIntegrationTest](../backend/src/test/java/com/lky/kaipay/sharedstate/SharedStateIntegrationTest.java) |
| Webhooks are signed, tried again, and reach only allowed addresses | [webhook/delivery](../backend/src/test/java/com/lky/kaipay/webhook/delivery) |
| Payouts, also competing and interrupted ones | [payout](../backend/src/test/java/com/lky/kaipay/payout) |
| Reconciliation reports and the accounting audit | [reconciliation](../backend/src/test/java/com/lky/kaipay/reconciliation), [ledger/audit](../backend/src/test/java/com/lky/kaipay/ledger/audit) |
| Every page in the menus fits on a phone's screen, and axe finds no accessibility mistakes there | [phone.spec.ts](../e2e/tests/accounts/phone.spec.ts) |

## Run them

The backend needs JDK 25 and Docker. On Windows, use `.\mvnw.cmd` instead of `sh ./mvnw`.

```sh
cd backend
sh ./mvnw verify
```

The frontend needs Node.js 22 or newer. The build also checks the types.

```sh
cd frontend
npm ci
npm test
npm run build
```

The browser tests and the load test have their own guides: [e2e](../e2e/README.md#run-them) and [load-test](../load-test/README.md).

## Do the tests notice mistakes?

A green run shows that the tests pass, not that they would fail if the code were wrong. [PIT](https://pitest.org) checks that: it changes the code in small ways, one at a time, and lists each change that no test notices.

Eleven classes are measured: the rules for payment states, ledger entries, balances, payouts, authorization reports and sign-in limits. Only the unit tests run, so it needs no containers.

| 29 December 2026 | Before | After new tests |
| --- | --- | --- |
| Changes made | 323 | 323 |
| Noticed by a unit test | 246 (76%) | 291 (90%) |
| Reached by a test, but not noticed | 34 | 16 |
| Not reached by a unit test | 43 | 16 |

The code itself was right. Only tests were missing: for example, no test would have noticed a ledger line of zero. Before is commit [`2192fcb`](https://github.com/KAIYI7/KaiPay/commit/2192fcb), after is [`cf2b39f`](https://github.com/KAIYI7/KaiPay/commit/cf2b39f).

```sh
cd backend
sh ./mvnw -Pmutation test-compile pitest:mutationCoverage
```

The report is `backend/target/pit-reports/index.html`. It runs only on request, not in CI, and no score is required.

- The percentage is for these eleven classes, not for KaiPay as a whole.
- `RefundService` and `PayoutService` are left out, because only integration tests check them. Those tests may also notice a change that PIT lists.
- PIT makes small changes. It doesn't find a rule that is missing.

## What the tests don't show

- The bank is simulated, so no test says anything about a real one.
- Mocked answers, real containers and a real browser are three different kinds of evidence. The table at the top says which is which.
- The [load test](load-testing.md#limits-of-these-numbers) measures one laptop, not what KaiPay would reach elsewhere.
- The webhook tests use receivers on the same computer. They don't show that sending to the internet would be safe.
