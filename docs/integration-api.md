# Synthetic authorization API

This optional server-to-server API creates and observes **simulated authorizations only**. It does not capture, refund, reimburse or settle money. It reuses the ordinary payment transaction, outbox, Kafka consumer and simulator. Browser payment APIs keep their existing session and CSRF contracts.

## Two ways to get a key

| | Portal key | Operator binding |
| --- | --- | --- |
| Who makes it | A user of the merchant, on the **Integration** page | An operator, in private server configuration |
| Switch | `kaipay.integrations.merchant-managed=true` | `kaipay.integrations.enabled=true` |
| Merchant | An active merchant created by [onboarding](merchant-onboarding.md) or the operator command. People can sign in to it. | A dedicated merchant that nobody can sign in to |
| Changes apply | At once | After a restart |

Both switches are off by default and don't depend on each other. Requests, responses and limits are the same for both.

## Portal keys

- The demo launcher starts the backend with both switches off and ignores `KAIPAY_*` environment variables. To try portal keys, add [`-IntegrationPort <port>`](demo-launcher-policy.md#merchant-api-keys-callbacks-and-payer-links-optional) to its Start, or start the backend [by hand](../README.md#8-running-the-project) with `--kaipay.integrations.merchant-managed=true`.
- The first key also creates the merchant's integration: an integration ID, bound for good to the merchant and its default customer. The seeded sample merchants have no default customer, so they can't have keys.
- The credential is shown once. KaiPay stores only the SHA-256 of its 32 random bytes. If it is lost, revoke the key and create another.
- At most two keys are active, so a new one can be tried before the old one is revoked. Revoking is final and takes effect with the next request. A request that is already being processed finishes.
- **A key outlives its creator.** Disabling an account or changing its password does not stop a key that person made. Any user of the merchant can revoke it, and the page shows who created it. An operator can revoke all keys of a merchant, also a suspended one, with [`revoke-keys`](../backend/README.md#merchant-lifecycle). Disable the account first, or its user can create another key.
- A merchant with an operator binding can't have portal keys. Key IDs from the portal start with `m_`; configuration that uses this prefix is refused at startup.

| Route (merchant session, `X-Merchant-Id`, CSRF for POST) | Answer |
| --- | --- |
| `GET /v1/merchant-integration` | Both states of the switch and binding, the IDs, all active keys and the latest revoked ones, 20 in total |
| `POST /v1/merchant-integration/keys` | 201 with the key, the integration ID and the `credential`, shown only here. 409 when two keys are active, the switch is off, an operator manages the integration, or the merchant has no default customer |
| `POST /v1/merchant-integration/keys/{keyId}/revoke` | The revoked key. 409 if it already was, 404 for another merchant's or an unknown key |

People and the integration share the merchant, so three rules keep their payments apart, for every merchant:

1. A browser request can't create a payment whose `Idempotency-Key` starts with `int1:` (400). Otherwise one such payment, made under another merchant's integration ID, would block that integration: its ID would seem to belong to two merchants.
2. A browser request can't capture or refund a payment that an integration created (409). It stays `AUTHORIZED` and never reaches the ledger or a payout.
3. A key creates and reads only payments under its own integration ID.

Rule 1 does not remove payments made before it existed. They can't affect portal keys, whose integration ID is new and random. If an operator binding answers 403 although its merchant is active and has no users, look for payments with its prefix `int1:<integrationId>:` under another merchant.

To be told about results instead of asking, set up a [signed callback](webhooks.md#callbacks-to-your-own-computer). Keep asking as a fallback: a callback can be late, repeated or lost.

## Operator bindings

An operator can supply `kaipay.integrations.enabled=true` and a `kaipay.integrations.bindings` list in private server configuration. Each entry contains:

| Property | Meaning |
| --- | --- |
| `enabled` | Explicit activation of this binding |
| `integration-id` | Stable installation/integration UUID, retained across restart and credential rotation |
| `merchant-id` | Existing active dedicated synthetic merchant, with no browser memberships |
| `customer-id` | Existing synthetic customer owned by that merchant |
| `keys` | One or two entries containing `key-id` and `sha256` |

Configuration supports up to 16 bindings; integration IDs, merchant IDs and key IDs must be unique. Missing enabled configuration or malformed binding data fails closed. No API adds or changes these bindings, and integrations cannot create accounts. Never rebind an integration to another merchant/customer. Retained namespace records with another binding are rejected.

Send `Authorization: Bearer kp_int_<keyId>.<secret>`; portal keys use the same form. A configured `keyId` is 1–32 ASCII letters, digits, `_` or `-`, not starting with `m_`. Generate 32 cryptographically random secret bytes and encode them as canonical base64url without padding (43 characters). `sha256` is the lowercase hexadecimal SHA-256 digest of the **decoded 32 bytes**, not the encoded text. For a configured key, only the verifier belongs in KaiPay's private configuration; the client holds the raw credential. Secret comparison is constant time. Two verifier slots allow bounded overlap during rotation; apply configuration with a controlled restart, preserving the integration ID and binding. Disable/remove a verifier to revoke it.

Keep configuration and credentials out of source, browser bundles, URLs and logs. Provision dedicated synthetic fixtures separately. Configure a fixed trusted destination, no redirects or ambient proxy forwarding; use HTTPS with normal certificate and hostname checks off-host. Plain HTTP is suitable only for a supervised loopback demonstration. This feature does not configure ingress or authorize public exposure.

## Requests and responses

`PUT /v1/integrations/payments/{clientReference}` creates or replays one immutable request. `clientReference` is a canonical lowercase UUID. Send `Content-Type: application/json` and exactly:

```json
{"amountCents":1234,"currency":"MYR"}
```

`amountCents` means integer MYR sen and must be 1–1,000,000,000. Fractions, numeric strings, zero, unknown/duplicate fields and bodies above 1 KiB are rejected. Do not send merchant/customer headers, a separate idempotency header, payment methods, metadata, participant credentials or personal data. The server fixes merchant/customer from the binding and fixes method to null and metadata to an empty object.

`GET /v1/integrations/payments/{clientReference}` reads the current retained payment and never creates one. Both methods return 200 on success, including first creation and concurrent equivalent replay:

```json
{
  "success": true,
  "data": {
    "clientReference": "27b7b67c-4b28-5980-9590-323b95d1fe33",
    "paymentId": "250d3eba-40eb-4f48-afcf-5a13131ac544",
    "amountCents": 1234,
    "currency": "MYR",
    "status": "CREATED",
    "version": 0,
    "simulation": true,
    "updatedAt": "2026-10-28T04:00:00Z"
  }
}
```

The response also includes the standard success message/timestamp. Cache headers are `no-store`. Status and version come from retained payment state, including after the ordinary 24-hour response cache expires. Store and compare payment identity and version when applying observations; reject a changed identity or equal-version conflicting state, and ignore older versions. `AUTHORIZED`, `DECLINED` and definitive `FAILED` are distinct payment outcomes. `CREATED`/`PROCESSING` may remain unresolved, and can still become final hours later when KaiPay [sends the event again](failure-handling-and-retries.md#payments-that-stay-unfinished); a timeout or exhausted delivery is not evidence of rejection. Unexpected capture/refund states require investigation, not a settlement update.

The retained key is `int1:<integrationId>:<clientReference>`. Equivalent requests return the same payment ID; an immutable mismatch returns 409 without a second payment. Payment/cache existence is read in one consistent PostgreSQL statement. Recognized concurrent creation losers are recovered only after transaction rollback; every successful core return is followed by a fresh retained-state validation. Stable orphan-cache state fails closed. No external exactly-once guarantee or cross-project atomic transaction is implied.

| HTTP | `code` | Meaning |
| --- | --- | --- |
| 400 | `INVALID_REQUEST` | Malformed or unsupported request |
| 401 | `UNAUTHORIZED` | Missing/invalid/disabled credential (includes `WWW-Authenticate: Bearer`) |
| 403 | `FORBIDDEN` | Inactive binding, a merchant that is not active, or disallowed route/method |
| 404 | `NOT_FOUND` | No own-reference payment on GET |
| 409 | `IDEMPOTENCY_CONFLICT` | Immutable request differs |
| 409 | `RECOVERY_REQUIRED` | Retained identity/cache requires operator recovery |
| 429 | `RATE_LIMITED` | Honor `Retry-After` |
| 503 | `TEMPORARILY_UNAVAILABLE` | Dependency or transaction uncertainty; preserve reference/body |

Errors contain `success:false`, numeric `status`, stable `code` and a sanitized `message`. The browser API has [its own codes](error-codes.md). Network uncertainty must be recovered with GET or an explicit identical PUT; never generate a fresh reference to bypass it. After a database restore, disable writes until both sides' retained identities and namespace have been reconciled. A 404 cannot establish that a payment never existed after history loss.

## Payer checkout

Instead of creating a payment itself, the merchant's server can ask for a private link. A payer opens it without an account, sees the merchant, the amount and a reference, and presses **Pay**. Only then does the payment exist. It is the same simulated authorization that `PUT /v1/integrations/payments/{clientReference}` would have created, with the same reference, events and callback. **No real money moves, and the page asks for no card, wallet, bank or personal details.**

It is off by default and runs on one computer only. To switch it on, start the backend [by hand](../README.md#8-running-the-project) with the `local` profile, `--kaipay.integrations.merchant-managed=true` and `--kaipay.checkout.page-origin=http://localhost:28081`. The value must be exactly `http://localhost:<port>` of the frontend and also be listed in `kaipay.security.allowed-origins`, as it is in the local profile. The backend must listen on a loopback address. Anything else stops the start. The demo launcher does all this with [`-IntegrationPort <port>`](demo-launcher-policy.md#merchant-api-keys-callbacks-and-payer-links-optional).

### The merchant's server

`PUT /v1/integrations/checkouts/{clientReference}` takes the same credential, reference and body as the payment route, and counts towards the same limits.

```json
{
  "success": true,
  "data": {
    "clientReference": "27b7b67c-4b28-5980-9590-323b95d1fe33",
    "amountCents": 4800,
    "currency": "MYR",
    "checkoutUrl": "http://localhost:28081/pay#<43 characters>",
    "expiresAt": "2026-12-23T12:30:00Z",
    "payment": null,
    "simulation": true
  }
}
```

| Situation | Answer |
| --- | --- |
| New reference | 200 with a link that can be paid for 30 minutes |
| Same reference and amount, not paid | 200 with a **new** link and 30 new minutes. The earlier link stops working. |
| The payment exists | 200 with `checkoutUrl` and `expiresAt` null, and `payment` as the GET of the payment returns it |
| Another amount than the checkout or the payment has | 409 `IDEMPOTENCY_CONFLICT` |
| The reference needs operator recovery | 409 `RECOVERY_REQUIRED`, as on the payment route |
| Switched off, or an operator binding | 404 `CHECKOUT_UNAVAILABLE` |

- Ask for a link when a payer wants to pay, not in advance, and send the payer there at once. Don't store or log the link: whoever has it can see the amount and press Pay.
- KaiPay keeps only the SHA-256 of the link's 32 random bytes, so it can't show a link again.
- The link never tells the merchant's server anything. Read the result with `GET /v1/integrations/payments/{clientReference}` or receive the [signed callback](webhooks.md#callbacks-to-your-own-computer). A 404 there means that no payment has arrived yet.
- `PUT /v1/integrations/payments/{clientReference}` still works for a reference with a checkout. Whoever comes first creates the one payment, and the other gets that same payment, or 409 if the amounts differ.
- Pressing Pay shows that somebody had the link. It does not prove who it was.

### The payer's page

The page is at `/pay` of the frontend and uses two routes of its own. They accept only `Authorization: Bearer <token>`, the part of the link after `#`.

| Route | Answer |
| --- | --- |
| `GET /v1/checkout` | `state`, `merchantName`, `amountCents`, `currency`, the first part of the `reference`, `expiresAt`, `secondsLeft`, `changedAt`, `returnUrl` and `simulation` |
| `POST /v1/checkout/pay`, no body | The same, after creating the payment. If it exists already, its status. Never a second payment. |

`state` is `READY`, `PROCESSING`, `APPROVED`, `DECLINED` or `FAILED`, or `EXPIRED`, `CLOSED`, `AMOUNT_CHANGED` or `UNCLEAR` when nothing can be paid with this link. An existing payment is always shown first, also when the link has expired or the merchant was suspended since. The result stays visible until 24 hours after the link expired.

| HTTP | `code` | Meaning |
| --- | --- | --- |
| 404 | `CHECKOUT_NOT_FOUND` | Unknown, replaced or long-expired link, or the feature is off. All look the same. |
| 409 | `CHECKOUT_EXPIRED` | The 30 minutes are over and no payment has arrived |
| 409 | `CHECKOUT_CLOSED` | The merchant is not active or all its keys are revoked, and no payment has arrived |
| 409 | `CHECKOUT_AMOUNT_CHANGED` | A payment with another amount exists for this reference |
| 409 | `CHECKOUT_UNCLEAR` | The reference needs operator recovery, so it is not certain whether it was paid |
| 429 | `RATE_LIMITED` | Honor `Retry-After` |
| 503 | `TEMPORARILY_UNAVAILABLE` | Read the status before pressing Pay again |

"No payment has arrived" describes that moment. A Pay sent just before can still finish, so the merchant's server should ask for the result once more before it offers another way to pay.

### The way back

Without a return address the page tells payers to close it and go back to the merchant. With one, it shows a button "Back to" with the merchant's name, before and after Pay. Nobody is sent there automatically.

1. The operator lists the servers that may be used: `kaipay.checkout.return-origins`, up to four, comma-separated, each exactly `http://127.0.0.1:<port>` and not a port of KaiPay itself. It needs `page-origin`. The demo launcher's `-IntegrationPort` sets it to that port.
2. A user of the merchant asks for one address on the **Integration** page: a listed server and a path of letters, digits, `_`, `-` and `/`. A query, a fragment or another host is refused.
3. An administrator approves or rejects it under **Return addresses**.

The button opens the approved address with `?reference=<clientReference>` added, so the merchant's page can find its order. The merchant's server can't name an address when it asks for a link.

**Coming back proves nothing.** Anyone can open that address with any reference, before, after or without paying. Never mark an order as paid because of it, and don't show an order just because the reference is right: ask KaiPay for the payment, and check in your own application who may see the order.

A merchant has at most one approved address and one open request. An earlier approved address stays in use until an administrator approves the new one. Every change also reaches links that are already open, the next time the page asks for the status. A page that has already shown its final result doesn't ask again.

| Route | Answer |
| --- | --- |
| `GET /v1/merchant-integration/return-url` (merchant session, `X-Merchant-Id`) | Whether return addresses are on, the allowed servers, the approved address, whether payers see it, the open request, and the last refusal by an administrator |
| `POST /v1/merchant-integration/return-url` with `{"url"}` | 201 with the request. 400 for an address that isn't allowed, 409 when a request is open or the address is already approved |
| `POST …/return-url/{id}/withdraw`, `/remove` | Ends that open request or approved address. 409 if it no longer is one. `/remove` also works while return addresses are off. |
| `GET /v1/admin/return-urls`, `POST /v1/admin/return-urls/{id}/approve`, `/reject`, `/revoke` | For administrators. `/reject` and `/revoke` need a `reasonCode`: `WRONG_ADDRESS`, `NOT_RECOGNIZED` or `SECURITY_CONCERN` |

If the merchant is suspended, payers still get the button until an administrator revokes the address.

## Security and operational bounds

A separate stateless security chain accepts only `PUT` and `GET` for payments and `PUT` for checkouts, and loads/saves no browser session context. Cookie and Origin headers are rejected; there is no browser CORS access. Machine credentials cannot borrow browser authority or call list, capture/refund, ledger, diagnostics, webhook or reconciliation APIs. Browser sessions alone cannot call this API.

Per-process admission allows 30 PUT and 120 GET requests per binding per minute, four simultaneous machine requests, 240 admitted requests per peer per minute and 2,000 total, with at most 4,096 retained peer budgets. Limits reset on restart and are not a distributed quota. Snapshot queries have a two-second database statement timeout. Apply normal ingress connection/body time bounds before any separately authorized hosting. Poll with a bounded schedule, stop after terminal outcomes and distinguish stale observations from new evidence. Keep payment/simulator identities and namespace together for retention and recovery; do not purge/reuse reference keys.
