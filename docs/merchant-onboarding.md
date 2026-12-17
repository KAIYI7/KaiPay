# Simulated merchant onboarding

A signed-in user can apply for a merchant, and two administrators decide. Approval creates a simulated merchant that can take simulated payments at once. No real business, identity or document is checked, nothing outside KaiPay is called, and there is no public signup: an operator provisions every account first.

## Who does what

| Person | Account | What they do |
| --- | --- | --- |
| Applicant | `MERCHANT`, with or without a merchant | Applies, corrects, withdraws, and uses the merchant after approval |
| First administrator | `ADMIN` | Starts the review, then recommends approval, asks for changes or rejects |
| Second administrator | a different `ADMIN` | Approves, asks for changes or rejects |

The administrator who recommended an application cannot approve it. [OnboardingReviewService](../backend/src/main/java/com/lky/kaipay/onboarding/service/OnboardingReviewService.java) refuses it, and so does a constraint in [V14](../backend/src/main/resources/db/migration/V14__create_merchant_applications.sql). The disabled button on the page is only a hint.

## Walkthrough

You need three accounts, each created with the [account command](../backend/README.md#operator-provisioning): one `MERCHANT` without any merchant UUID, and two `ADMIN`.

1. Sign in as the applicant. Without an active merchant, KaiPay opens **Merchant applications**. Fill in made-up details, tick both boxes and choose **Submit application**.
2. Sign in as the first administrator and open **Merchant applications**. Open the application, then choose **Start review** and **Recommend approval**.
3. Sign in as the second administrator, open the same application, choose **Approve** and confirm it.
4. Sign in as the applicant again and open **Merchant applications**. It now shows the merchant ID and the customer ID. Copy the customer ID, choose **Open the Checkout simulator** and paste it there for the first payment.

If the applicant stayed signed in during the approval, **Refresh** shows the result and **Load the merchant** adds it to the merchant list.

## What to try

| Try this | What happens |
| --- | --- |
| Registration number `SIM-40900000` | The simulated registry check says *Name mismatch*. Approving then needs a reason. |
| Registration number `SIM-40400000` | The check says *Not found*. Approving then needs a reason. |
| Any other `SIM-` number with 8 digits | The check says *Match*. |
| **Request changes** | The applicant sees the reason, corrects the details and sends them again. The review starts over. |
| Approve with the account that recommended | Not possible. |
| Two people act on the same application | The first one wins. The other is told that it changed, and sees the new status. |
| Suspend the merchant with the [merchant command](../backend/README.md#merchant-lifecycle) | It disappears from the applicant's merchant list. Reactivating it brings it back. |

The registry check decides nothing by itself. Applicants never see its result, an approval reason or who reviewed.

## Guarantees

| Guarantee | How | Test |
| --- | --- | --- |
| One application creates at most one merchant | The application row is locked and its version compared before every decision | [Concurrency](../backend/src/test/java/com/lky/kaipay/onboarding/OnboardingConcurrencyIntegrationTest.java) |
| A failed approval leaves nothing behind | Merchant, customer, first status event, membership and decision share one transaction | [Workflow](../backend/src/test/java/com/lky/kaipay/onboarding/OnboardingWorkflowIntegrationTest.java) |
| One open application per user | A partial unique index | [Concurrency](../backend/src/test/java/com/lky/kaipay/onboarding/OnboardingConcurrencyIntegrationTest.java) |
| Applicants see only their own applications | Every query is limited to the signed-in user | [Access](../backend/src/test/java/com/lky/kaipay/onboarding/OnboardingAccessIntegrationTest.java) |
| The history cannot be edited | A database trigger refuses updates to its rows | [Migration](../backend/src/test/java/com/lky/kaipay/onboarding/OnboardingMigrationIntegrationTest.java) |

Privileged database writes are outside these guarantees.

## Limits

- Merchants are suspended, reactivated and closed only with the operator command. There are no buttons for it.
- Nobody is notified. Applicants and administrators look at the page.
- There are no documents, no bank details and no fees or limits per merchant.
- At most 25 merchants can be active before approvals are refused. The operator can change the limit.
- A user can start any number of applications, one after another.

Routes, field rules, reason codes and error answers are in the [backend guide](../backend/README.md#merchant-applications).
