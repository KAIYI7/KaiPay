# Browser API error codes

Every error that KaiPay's browser API writes has a stable `code`. Programs should decide by `code` and `status`. The English `message` is for people, may contain details such as a limit or a status, and can change.

```json
{
  "status": 409,
  "error": "Conflict",
  "code": "TOO_MANY_API_KEYS",
  "message": "There are already 2 active keys. Revoke one first",
  "path": "/v1/merchant-integration/keys",
  "timestamp": "2026-12-23T07:00:00Z"
}
```

- A code keeps its meaning and its one HTTP status. New codes can be added, so treat an unknown code by its status.
- A code never tells more than the message does. Signing in with a wrong password, with an unknown name or to a disabled account gives the same `UNAUTHORIZED` as a missing session. Every mismatch of username and setup code gives `INVITATION_REFUSED`.
- The [integration API](integration-api.md) under `/v1/integrations` and the [payer's routes](integration-api.md#the-payers-page) under `/v1/checkout` have their own error format and codes. A browser API request that carries an integration key is also refused in that format.
- Two kinds of answer have no code: a browser request from an origin that is not allowed gets a plain-text 403, and an answer that KaiPay did not write, for example from a proxy, may have no body.

[ErrorCode](../backend/src/main/java/com/lky/kaipay/common/exception/ErrorCode.java) is the source of this list. [A test](../backend/src/test/java/com/lky/kaipay/common/api/ErrorCodeContractUnitTest.java) fails if the two differ.

## Any request

| Code | Status | Meaning |
| --- | --- | --- |
| `VALIDATION_FAILED` | 400 | One or more fields are not acceptable. See [fields](#fields). There is no list of fields if a text contains a character that can't be stored (NUL), or if a payment's `metadata` is larger than 4,096 bytes as JSON or has more than 10 levels. |
| `MALFORMED_REQUEST_BODY` | 400 | The body is missing, is not valid JSON or has a value of the wrong type |
| `UNSUPPORTED_BODY_TYPE` | 415 | The request body was not sent as `application/json` |
| `INVALID_PARAMETER` | 400 | A path, query or header value has the wrong type, is not one of the allowed values, is blank, or is too long |
| `MISSING_HEADER` | 400 | A required header is missing |
| `UNSUPPORTED_QUERY_PARAMETER` | 400 | A query parameter is unknown, or empty where that is refused |
| `PAGE_OUT_OF_RANGE` | 400 | The page number or page size is outside the allowed range |
| `ROUTE_NOT_FOUND` | 404 | There is nothing at this address, for example because of a slash at its end |
| `UNAUTHORIZED` | 401 | Not signed in, the session ended, the credentials are wrong, or the CSRF token is missing or wrong in a request without a session |
| `FORBIDDEN` | 403 | Signed in, but not allowed to do this, or the CSRF token is missing or wrong |
| `RATE_LIMITED` | 429 | Too many attempts to sign in or to use a setup code. `Retry-After` says when to try again. |
| `INTERNAL_ERROR` | 500 | An unexpected failure, sometimes caused by a mistake in the request that KaiPay does not recognize. The operation may or may not have taken effect. |
| `TEMPORARILY_UNAVAILABLE` | 503 | KaiPay cannot tell who is asking. It cannot reach the store in which its instances share sessions and sign-in limits, or the database with the users. At sign-in this says nothing about the username or the password. `Retry-After` says when to try again. No payment, capture, refund or other record was made. A sign-in or sign-out may have ended the old session. |

## Setting a password with a setup code

| Code | Status | Meaning |
| --- | --- | --- |
| `INVALID_FORM` | 400 | The form can't be read, or doesn't have exactly the expected fields in the body. A sign-in gets it too if the username or password is in the address. |
| `UNSUPPORTED_FORM_TYPE` | 415 | The request is not a URL-encoded form |
| `PASSWORD_NOT_ACCEPTED` | 400 | The password breaks the password rules. The setup code was neither checked nor used. |
| `INVITATION_REFUSED` | 422 | The username and setup code don't match an open invitation, for whatever reason |
| `USERNAME_UNAVAILABLE` | 409 | The code matched, but an account with this username has been created since |

## Payments and refunds

| Code | Status | Meaning |
| --- | --- | --- |
| `MERCHANT_NOT_FOUND` | 404 | The merchant doesn't exist |
| `PAYMENT_MERCHANT_NOT_ACTIVE` | 400 | The merchant is not active and can't take payments |
| `CUSTOMER_NOT_FOUND` | 404 | The merchant has no such customer |
| `PAYMENT_METHOD_NOT_FOUND` | 404 | The customer has no such payment method |
| `PAYMENT_METHOD_NOT_ACTIVE` | 400 | The payment method can't be used |
| `PAYMENT_NOT_FOUND` | 404 | The merchant has no such payment |
| `UNSUPPORTED_CURRENCY` | 400 | New financial activity must be in MYR |
| `PAYMENT_NOT_CAPTURABLE` | 400 | The payment's status doesn't allow a capture |
| `PAYMENT_NOT_REFUNDABLE` | 400 | The payment's status doesn't allow a refund |
| `REFUND_EXCEEDS_BALANCE` | 400 | The refund is larger than the amount that can still be refunded |
| `REFUND_CURRENCY_CONFLICT` | 400 | A stored refund has another currency than its payment |
| `ACCOUNT_CURRENCY_CONFLICT` | 400 | A ledger account has another currency than MYR |
| `INVALID_PAYMENT_TRANSITION` | 422 | The payment can't move from its status to the requested one |
| `INTEGRATION_PAYMENT_READ_ONLY` | 409 | The payment belongs to the merchant's API integration, so the browser can't change it |
| `RESERVED_IDEMPOTENCY_KEY` | 400 | The idempotency key starts with a prefix that is reserved for the integration API |
| `IDEMPOTENCY_CONFLICT` | 409 | The idempotency key was already used for a different request |
| `CONCURRENT_REQUEST` | 409 | Another request came first: it changed the same payment at the same moment, or it used this idempotency key and is in progress or has completed. A payment key that was used more than 24 hours ago always gives this code. This request changed nothing. |

## Ledger, payouts, reconciliation and webhook deliveries

| Code | Status | Meaning |
| --- | --- | --- |
| `INVALID_JOURNAL` | 400 | A journal or an account breaks a ledger rule. Nothing was posted. |
| `UNBALANCED_JOURNAL` | 422 | A journal's debits and credits differ. Nothing was posted. |
| `JOURNAL_NOT_FOUND` | 404 | There is no such journal, or it is not the merchant's |
| `PAYOUT_NOT_FOUND` | 404 | There is no such payout, or it is not the merchant's |
| `RECONCILIATION_RUN_NOT_FOUND` | 404 | There is no such report, or it is not the merchant's |
| `UNSUPPORTED_RECONCILIATION_CLASS` | 400 | The filter names an unknown result class |
| `WEBHOOK_DELIVERY_NOT_FOUND` | 404 | There is no such delivery, or it is not the merchant's |
| `UNSUPPORTED_DELIVERY_STATE` | 400 | The filter names an unknown delivery state |

## API keys, callback and return address

| Code | Status | Meaning |
| --- | --- | --- |
| `MERCHANT_NOT_ACTIVE` | 409 | The merchant is not active, so this can't be changed |
| `API_KEYS_SWITCHED_OFF` | 409 | This KaiPay installation doesn't offer API keys |
| `INTEGRATION_OPERATOR_MANAGED` | 409 | An operator manages the merchant's integration |
| `MERCHANT_HAS_NO_DEFAULT_CUSTOMER` | 409 | The merchant has no default customer, so it can't have API keys |
| `TOO_MANY_API_KEYS` | 409 | The limit of active keys is reached. Revoke one first. |
| `API_KEY_NOT_FOUND` | 404 | The merchant has no such key |
| `API_KEY_ALREADY_REVOKED` | 409 | The key was revoked before |
| `CALLBACKS_SWITCHED_OFF` | 409 | This KaiPay installation doesn't offer callbacks |
| `CALLBACK_OPERATOR_MANAGED` | 409 | An operator manages the merchant's callback |
| `CALLBACK_ADDRESS_NOT_ALLOWED` | 400 | The address is not an allowed server with a plain path |
| `CALLBACK_ADDRESS_WITHDRAWN` | 409 | The operator doesn't allow this address any more |
| `CALLBACK_ALREADY_OPEN` | 409 | There is already an open request. Withdraw it first. |
| `CALLBACK_ALREADY_ACTIVE` | 409 | The address is already in use. Create a new secret for it instead. |
| `CALLBACK_NOTHING_TO_ROTATE` | 409 | There is no approved address to continue with |
| `CALLBACK_NONE_OPEN` | 409 | There is no open request |
| `CALLBACK_NONE_APPROVED` | 409 | There is no approved request |
| `CALLBACK_NONE_ACTIVE` | 409 | There is no active callback |
| `CALLBACK_SECRET_MISSING` | 409 | Create the signing secret first |
| `CALLBACK_SECRET_UNUSABLE` | 409 | The operator changed the master key. Create a new signing secret. |
| `CALLBACK_TEST_TOO_SOON` | 409 | Wait ten seconds between two tests |
| `RETURN_URLS_SWITCHED_OFF` | 409 | This KaiPay installation doesn't offer return addresses |
| `RETURN_URL_NOT_ALLOWED` | 400 | The address is not an allowed server with a plain path |
| `RETURN_URL_ALREADY_OPEN` | 409 | There is already an open request. Withdraw it first. |
| `RETURN_URL_ALREADY_APPROVED` | 409 | The address is already approved |
| `RETURN_URL_NOT_OPEN` | 409 | This request is no longer open |
| `RETURN_URL_NOT_APPROVED` | 409 | This address is no longer approved |

## Merchant applications

| Code | Status | Meaning |
| --- | --- | --- |
| `APPLICATION_ALREADY_OPEN` | 409 | The user already has an open application |
| `APPLICATION_NOT_FOUND` | 404 | There is no such application, or it is another user's |
| `APPLICATION_CHANGED` | 409 | Someone changed the application since this version. Reload it. |
| `INVALID_APPLICATION_TRANSITION` | 422 | The application's status doesn't allow this step |

## Public demo mode

Only while the [demo mode](security.md#public-demo-mode) is on. With 429, `Retry-After` says when trying again may help.

| Code | Status | Meaning |
| --- | --- | --- |
| `DEMO_FULL` | 429 | All places are taken, or too many sandboxes were started in the last hour |
| `DEMO_VISITOR_LIMIT` | 429 | This network has as many sandboxes as one visitor may have, or started too many in the last hour. A visitor who already has a sandbox keeps it. Also the answer to everybody if the proxy doesn't name the visitor's address. |
| `DEMO_ACTIONS_USED_UP` | 422 | The sandbox has reached its number of payments, captures and refunds. This request changed nothing. An earlier one whose answer was lost may still have succeeded, so read the payment. |

## Administrators only

| Code | Status | Meaning |
| --- | --- | --- |
| `MERCHANT_REQUIRED` | 400 | An administrator must name the merchant |
| `INVALID_REVIEW_REASON` | 400 | The reason is missing, or doesn't fit the decision |
| `REVIEW_REASON_MISMATCH` | 422 | The approval needs a reason because the registry check did not match, or takes none because it did |
| `SECOND_ADMINISTRATOR_REQUIRED` | 422 | The administrator who recommended the application can't approve it |
| `APPLICANT_NOT_ELIGIBLE` | 409 | The applicant's account is disabled or is not a merchant user |
| `MERCHANT_CHANGE_IN_PROGRESS` | 409 | Another change to merchants is still running. Nothing was approved. |
| `ACTIVE_MERCHANT_LIMIT_REACHED` | 409 | The limit of active merchants is reached |
| `INVALID_USERNAME` | 400 | The username for the invitation has the wrong form |
| `USERNAME_TAKEN` | 409 | An account with this username exists |
| `INVITATION_ALREADY_OPEN` | 409 | There is an open invitation for this username |
| `INVITATION_NOT_FOUND` | 404 | There is no such invitation |
| `INVITATION_CLOSED` | 409 | The invitation was already accepted, cancelled or marked expired |
| `INVITATION_EXPIRED` | 409 | The invitation has expired |
| `CALLBACK_NOT_FOUND` | 404 | There is no such callback request |
| `CALLBACK_STATE_CHANGED` | 409 | The callback's state doesn't allow this decision |
| `RETURN_URL_NOT_FOUND` | 404 | There is no such return address |
| `RETURN_URL_STATE_CHANGED` | 409 | The return address's state doesn't allow this decision |
| `RETURN_URL_NO_LONGER_ALLOWED` | 409 | The operator doesn't allow this address any more |

## Fields

A `VALIDATION_FAILED` error usually lists the fields in `validationErrors`, each with `field`, `code` and `message`.

| Field code | Meaning |
| --- | --- |
| `REQUIRED` | The value is missing or blank |
| `TOO_LONG` | The value has too many characters |
| `INVALID_FORMAT` | The value doesn't have the expected form |
| `NOT_POSITIVE` | The number must be greater than zero |
| `NOT_CONFIRMED` | The box must be ticked |
| `INVALID` | The value breaks another rule |
