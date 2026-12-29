# Videos and screenshots

## Videos

The first three show KaiPay's simulated payments. The last two show a separate [experiment with wallet notifications](../experimental-bridge/README.md), which the payment application doesn't use.

### [Simulated Payments Engineering Demo (2:33)](https://youtu.be/PY0rIkNpsR0)

A narrated engineering walkthrough of KaiPay's Java/Spring Boot payment platform, covering asynchronous authorization, idempotency, capture/refunds, double-entry accounting, Kafka outbox/DLT processing, and reconciliation.

All payment processing demonstrated in this video is simulated; no real funds are moved.

### [Pay with KaiPay: Paying a Restaurant Share in SettleTable (1:22)](https://youtu.be/oS5BfM3TRqU)

A narrated walkthrough of [KaiPay's payment page](integration-api.md#payer-checkout) used by a separate app. A diner opens the page from a SettleTable bill, pays and returns; another pays and closes the tab, and the organizer still sees the result; a third payment is declined. The merchant's view shows the three payments and the signed message sent for each.

All payments are simulated and both apps run on one laptop; no real funds are moved. Creating the bill, connecting the two apps, inviting the diners, opening two of the payment pages and sign-ins are off camera.

### [KaiPay × SettleTable: From Invitation to First Payment (2:01)](https://youtu.be/RmRTkgyOd9A)

A narrated walkthrough of [merchant onboarding](merchant-onboarding.md) and a merchant's own integration. An administrator invites a user, who applies for a merchant; one administrator reviews the application and a second one approves it. The merchant then creates an API key, connects SettleTable through an approved callback address, and receives its first signed payment result while its page is closed. A second payment shows a retry after an outage.

All payments are simulated and both apps run on one laptop; no real funds are moved. Codes and secrets are hidden. Waiting times are cut, and sign-ins, SettleTable's settings, entering the bill, restarting KaiPay and the outage before the last step are off camera.

### [End-to-End Checkout Flow Demo (1:07)](https://youtu.be/t3pWQdXFhso)

A narrated demonstration of KaiPay's experimental checkout interface, featuring a synthetic RM12.34 request, automatic notification-evidence matching, explicit receiver verification, manual confirmation, and automatic payer status updates.

Separately validated through one supervised RM0.01 ShopeePay-to-TNG transfer, with receipt independently verified by the owner. This is not a production payment-provider or bank-settlement integration.

### [SettleTable × KaiPay Observed Wallet Notification (1:55)](https://youtu.be/8ehPvtxuEzE)

A captioned screen recording (excerpts, cuts marked) of the [experimental notification-observation bridge](../experimental-bridge/README.md) working with SettleTable through its integration API. SettleTable requests one RM0.01 checkout; the owner makes one real RM0.01 transfer between their own two e-wallets off camera; the Android companion's text-free candidate is matched automatically about 0.4 s after the phone sees the notification; the organizer checks their own wallet history and confirms manually.

The notification remains unverified evidence: it does not prove settlement, payer identity or intent, the named diner in the test meal did not pay, and SettleTable balances stay unchanged. KaiPay does not move or hold any money.

## Screenshots

Taken on 29 December 2026 from commit [`1f39afe`](https://github.com/KAIYI7/KaiPay/commit/1f39afe), in a disposable copy with made-up data. The pictures are not edited, and a few show only a part of the page. They show KaiPay running locally, not the public demo, which has fewer pages.

### Dashboard

![A merchant's dashboard with balance, captured volume, fees, refunds and the latest payments](screenshots/dashboard.jpg)

Three captured payments and one refund of RM40.00. The balance is what was captured, less refunds and fees: RM247.40 − RM40.00 − RM6.92 = RM200.48.

### One payment

![A payment of RM120.00 with its four steps and a refund of RM40.00](screenshots/payment-details.jpg)

Authorized, captured and partly refunded. **Query** reads the payment from KaiPay again. It doesn't contact a real bank.

### Ledger

![The journal of the refund: three lines whose debits and credits are both RM40.00](screenshots/double-entry-ledger.jpg)

The same refund in the ledger. The merchant gives back RM38.84 and the platform RM1.16 of its fee. [How the fee is calculated](double-entry-ledger.md#capture-and-refund-examples).

### Payer's page

![The page on which a payer without an account pays RM48.00 to Demo Coffee Shop](screenshots/payer-page.jpg)

A payer opens it from a [private link](integration-api.md#payer-checkout), without an account. It is off by default.

### Checkout simulator

![The merchant chooses an amount and what the simulated bank answers, beside a preview of the payer's view](screenshots/checkout-simulator.jpg)

A merchant tries out what the simulated bank can answer. Each answer except approval has [a fixed amount](failure-handling-and-retries.md#deterministic-synthetic-scenarios).

### Reconciliation

![A stored report that compares payments with the simulated bank's records](screenshots/reconciliation.jpg)

Six of the seven payments agree with the simulated bank's records. The seventh never got an answer, so the report calls it unresolved. An operator creates [these reports](reconciliation.md); they change nothing.

### Outbox

![Events with type, status, number of retries, and when each was created and published](screenshots/outbox-stream.jpg)

For administrators: the events of the payments above and when each was sent to Kafka. The browser never gets their content.

### Dead letters

![Two events that ended in the dead letter topic](screenshots/dlt-explorer.jpg)

Two on purpose: a payment that the simulated bank rejected, and one that it never answered. A dead letter alone doesn't change a payment. The picture is older than the count in the Retries column, so both show 0. Today the payment that was never answered shows 2, because it was tried three times. The rejected one was tried once and still shows 0.

### Unfinished payments

![One payment without an answer from the simulated bank, and the reason why it is not tried again](screenshots/unfinished-payments.jpg)

The payment that never got an answer. KaiPay doesn't guess, so it stays "processing". [What happens to unfinished payments](failure-handling-and-retries.md#payments-that-stay-unfinished).
