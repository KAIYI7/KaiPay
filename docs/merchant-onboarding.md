# Simulated merchant onboarding

A signed-in user can apply for a merchant, and two administrators decide. Approval creates a simulated merchant that can take simulated payments at once. No real business, identity or document is checked, nothing outside KaiPay is called, and there is no public signup: an operator creates every administrator, and a merchant user is created by an operator or invited by an administrator.

## Who does what

| Person | Account | What they do |
| --- | --- | --- |
| Applicant | `MERCHANT`, with or without a merchant | Applies, corrects, withdraws, and uses the merchant after approval |
| First administrator | `ADMIN` | Starts the review, then recommends approval, asks for changes or rejects |
| Second administrator | a different `ADMIN` | Approves, asks for changes or rejects |

The administrator who recommended an application cannot approve it. [OnboardingReviewService](../backend/src/main/java/com/lky/kaipay/onboarding/service/OnboardingReviewService.java) refuses it, and so does a constraint in [V14](../backend/src/main/resources/db/migration/V14__create_merchant_applications.sql). The disabled button on the page is only a hint.

An administrator who [invites](security.md#merchant-user-invitations) the applicant knows the setup code, so they could control the applicant's account. One person could then invite, accept, apply and recommend. A second administrator must still approve. The review page shows who invited the applicant, and warns when that administrator also recommended the application.

## Walkthrough

You need two `ADMIN` accounts, created with the [account command](../backend/README.md#operator-provisioning), and a merchant user without a merchant. Create that user with the same command, without a merchant UUID, or invite one:

- Sign in as the first administrator, open **Merchant users**, enter a username and choose **Create invitation**. Copy the setup code: it is shown once.
- In a second browser profile or a private window, open the sign-in page and choose **Set your password**. Enter the username, the code and a new password. All tabs of one browser profile share a session, and a signed-in browser can't open this page.

Then:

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
| Use a setup code a second time, or after cancelling it | The same refusal as a wrong code |
| Recommend an application whose applicant you invited | The approver sees a warning |
| Suspend the merchant with the [merchant command](../backend/README.md#merchant-lifecycle) | It disappears from the applicant's merchant list. Reactivating it brings it back. |

The registry check decides nothing by itself. Applicants never see its result, an approval reason or who reviewed.

## Guarantees

| Guarantee | How | Test |
| --- | --- | --- |
| One application creates at most one merchant | The application row is locked and its version compared before every decision | [Concurrency](../backend/src/test/java/com/lky/kaipay/onboarding/OnboardingConcurrencyIntegrationTest.java) |
| A failed approval leaves nothing behind | Merchant, customer, first status event, membership and decision share one transaction | [Workflow](../backend/src/test/java/com/lky/kaipay/onboarding/OnboardingWorkflowIntegrationTest.java) |
| One open application per user | A partial unique index | [Concurrency](../backend/src/test/java/com/lky/kaipay/onboarding/OnboardingConcurrencyIntegrationTest.java) |
| Applicants see only their own applications | Every query is limited to the signed-in user | [Access](../backend/src/test/java/com/lky/kaipay/onboarding/OnboardingAccessIntegrationTest.java) |
| One invitation creates at most one account | The invitation row is locked and closed in the transaction that creates the account | [Invitation races](../backend/src/test/java/com/lky/kaipay/security/InvitationConcurrencyIntegrationTest.java) |
| The history cannot be edited | A database trigger refuses updates to its rows | [Migration](../backend/src/test/java/com/lky/kaipay/onboarding/OnboardingMigrationIntegrationTest.java) |

Privileged database writes are outside these guarantees.

## Limits

- Merchants are suspended, reactivated and closed only with the operator command. There are no buttons for it.
- Nobody is notified. Applicants and administrators look at the page.
- There are no documents, no bank details and no fees or limits per merchant.
- At most 25 merchants can be active before approvals are refused. The operator can change the limit.
- A user can start any number of applications, one after another.
- API keys for the new merchant are off by default. When the operator switches them on, its users create them on the [Integration page](integration-api.md#portal-keys). The same page asks for a [callback](webhooks.md#callbacks-to-your-own-computer), which is off by default too and needs its own approval by an administrator. So does the [return address](integration-api.md#the-way-back) for payers.
- There is no limit on invitations. Disabling users and changing passwords happen only with the operator command.

Routes, field rules, reason codes and error answers are in the [backend guide](../backend/README.md#merchant-applications).
