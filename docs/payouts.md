# Simulated merchant payouts

KaiPay can pay out a merchant's unpaid balance as an itemized, simulated payout. There is no bank, transfer file or real money: marking a payout `PAID` is a simulated step run by an operator. Amounts are MYR integer sen (100 sen = RM1.00).

## Lifecycle and journals

One payout covers one merchant and one cutoff. Its items are the ledger journals that changed the merchant's liability account, were posted before the cutoff and are not in an earlier payout: captures (+), refunds (−) and returned payouts (+). Platform fees are already netted into each line.

| Step | Status | Debit | Credit |
| --- | --- | --- | --- |
| Create | `PENDING` | `2000-MERCHANT-{UUID}-LIABILITY` | `2100-PAYOUTS-IN-TRANSIT` |
| Complete | `PAID` | `2100-PAYOUTS-IN-TRANSIT` | `1000-CUSTOMER-RECEIVABLE` |
| Fail | `FAILED` | `2100-PAYOUTS-IN-TRANSIT` | `2000-MERCHANT-{UUID}-LIABILITY` |

`PAID` and `FAILED` are final. A failed payout is never edited or retried; the returned amount is a new journal, which a later payout picks up as its own line.

## Rules

- **The cutoff is exclusive and identifies the cycle.** Activity posted at or after it waits for a later payout. Running the same cutoff again returns the existing payout.
- **A zero or negative total creates no payout.** A refund after its capture was paid out can make the balance negative. The items stay unpaid and the next payout nets them.
- **Merchants that are not `ACTIVE` are held.** A `SUSPENDED` or `INACTIVE` merchant gets no new payout. Its balance carries forward and is paid after it becomes `ACTIVE` again. A payout that is already `PENDING` still completes.
- **Only MYR liability accounts are paid.** Historical accounts in another currency are skipped and reported, never converted.

## Invariants

The [lifecycle](../backend/src/test/java/com/lky/kaipay/payout/PayoutLifecycleIntegrationTest.java) and [concurrency](../backend/src/test/java/com/lky/kaipay/payout/PayoutConcurrencyIntegrationTest.java) tests check these against PostgreSQL:

- A merchant's liability balance equals the sum of its unpaid items.
- The in-transit account equals the sum of `PENDING` payouts.
- A payout equals the sum of its items and the amount of its create journal.
- Every payout journal balances.

[V12](../backend/src/main/resources/db/migration/V12__create_payouts.sql) adds database guards: a journal belongs to at most one payout, a merchant has at most one payout per cutoff, and the status decides which completion journal exists. [PayoutService](../backend/src/main/java/com/lky/kaipay/payout/service/PayoutService.java) creates each merchant's payout in its own transaction under a lock on the merchant's liability account, and completes each payout under a lock on its row. One failure does not roll back the others. Privileged database writes are outside these guarantees.

Payouts don't wait for any reconciliation. The read-only [internal accounting audit](internal-accounting-audit.md) checks them afterwards: each payout against its items and journals, and each payout journal against its payout. It reports problems and repairs nothing.

## Operator command

Payouts run only from [PayoutCli](../backend/src/main/java/com/lky/kaipay/payout/cli/PayoutCli.java). There is no scheduler, startup task or HTTP route that creates or completes one. Unlike the reconciliation and audit commands, this one writes financial records. Supply `DB_URL`, `DB_USERNAME` and `DB_PASSWORD` in the operator environment, never as arguments. Run it against a database that the application has already migrated:

```text
java -cp KaiPay-0.0.1-SNAPSHOT.jar "-Dloader.main=com.lky.kaipay.payout.cli.PayoutCli" org.springframework.boot.loader.launch.PropertiesLauncher <command>

create [--cutoff <instant>]
settle --cutoff <instant> [--fail <payoutId>]...
```

`create` defaults to the latest 00:00 Asia/Kuala_Lumpur, so a capture is normally paid the next day. A cutoff is a UTC ISO-8601 instant in whole seconds, at least five minutes in the past. `settle` marks the cycle's `PENDING` payouts `PAID`, except those named with `--fail`, which become `FAILED`.

The output is one line of JSON with identifiers, results and amounts.

| Exit code | Meaning |
| --- | --- |
| 0 | Done. Carried-forward, skipped and held merchants are normal results. |
| 1 | Something was not done. Committed payouts are kept; run the same command again. If the output shows `ALREADY_PAID` for a `--fail` payout, that payout is final and running it again changes nothing. |
| 2 | Refused before any change: invalid arguments, or a `--fail` payout from another cycle. |

If the process stops between the two commands, the payouts stay `PENDING` and a later `settle` finishes them.

## Read-only API

MERCHANT sessions read their selected merchant's payouts:

- `GET /v1/payouts`
- `GET /v1/payouts/{payoutId}`
- `GET /v1/payouts/{payoutId}/items`

ADMIN sessions use `/v1/admin/payouts` with the same suffixes and an explicit `merchantId` query parameter on every request. Lists accept `page` (0–100) and `size` (1–100, default 20). Payouts are ordered by newest cutoff, items by posting time. Another merchant's payout returns the same `404` as a missing one.

`GET /v1/ledger/balance` reports `availableBalanceCents`, the balance not yet paid out, which can be negative, and `inTransitCents`, the merchant's `PENDING` payouts. The dashboard's **Payouts** page shows the history and each payout's lines, and has no action that changes a payout.

## Limits

There are no merchant webhooks or domain events for payouts, per-merchant schedules, holding periods, minimum amounts, payout fees or manual adjustments. [Authorization reconciliation](reconciliation.md) does not cover payouts.
