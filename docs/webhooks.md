# Merchant webhooks

KaiPay produces simulated MYR lifecycle notifications for enrolled merchants:

| Type | Meaning |
| --- | --- |
| `payment.authorized` | Durable simulated authorization approved. |
| `payment.declined` | Durable simulated authorization declined. |
| `payment.failed` | Definitive simulator rejection without acceptance. A timeout or dead-letter event does not imply this result. |
| `payment.captured` | Capture and its journal committed. |
| `refund.completed` | One refund and its reversal journal committed; the snapshot includes the resulting partial/full refund payment status. |

Enrollment is forward-only. Existing merchant webhook URLs are inert. Events before enrollment are not backfilled, and replay of an already-completed financial operation does not generate another notification. New events use MYR integer minor units: `amount_cents` or `refund_amount_cents` denotes sen, with 100 sen = RM1.00.

`kaipay.webhooks.mode` decides whether anything is sent. Any other value fails startup:

| Mode | What it sends |
| --- | --- |
| `disabled` (default) | Nothing. Events for an active endpoint are still recorded. After a switch to `local-demo`, those of callbacks that are less than 24 hours old are sent. |
| `local-demo` | Events of [callbacks that merchants set up](#callbacks-to-your-own-computer), to `http://127.0.0.1:<port>` addresses that the operator listed. Endpoints [enrolled by an operator](#operator-configuration-boundary) stay untouched. |

No mode sends to another computer. That needs a separate operational change with verified destination ownership, certificate/secret configuration, approved public address pins and independent outbound network restrictions. There is no manual redrive API.

## Payload and authenticity

The JSON envelope contains `id`, `type`, `version: 1`, `occurred_at`, `merchant_id` and `data`. Payment data contains payment ID, integer amount, currency and status. Refund data contains refund/payment IDs, refund amount, currency, refund status and payment status at that transition. The payload excludes customer details, metadata, idempotency keys, refund reasons and gateway messages.

Each delivery retains exact UTF-8 bytes and a stable event UUID. Capture/refund reuse the committed internal lifecycle event UUID; authorization outcomes have a distinct notification UUID. `occurred_at` is the transition hook time, not an exact database commit timestamp. Events may arrive late or out of order; fetch the current owned payment through the authenticated payment API when current state matters.

Requests use POST with `Content-Type: application/json` and these headers:

```text
Webhook-Id: <event UUID, also in signed body>
Webhook-Delivery-Id: <stable delivery UUID; diagnostic only>
Webhook-Signature: t=<Unix seconds>,kid=<key UUID>,v1=<lowercase hex MAC>
```

The signing input is the concatenation of this ASCII prefix and the unchanged raw body bytes:

```text
"v1\n" + kid + "\n" + t + "\n" + raw_body_bytes
```

`v1` is HMAC-SHA256 using the endpoint revision's own 32-byte secret. A retry keeps the same event/body/delivery IDs and uses a fresh timestamp/signature. Never verify against parsed-and-reserialized JSON.

Receivers must reject unsupported/ambiguous signature headers, verify the MAC in constant time with their configured merchant/key, enforce an absolute timestamp difference of at most 300 seconds (including future timestamps), and verify signed merchant ownership and Webhook-Id/body-ID agreement. The diagnostic delivery header is not authenticated and must not authorize processing.

After verification, atomically deduplicate by `(merchant_id, event_id)` together with receiver processing. Return 2xx for a previously accepted duplicate. Keep deduplication evidence through at least the 24-hour delivery horizon plus clock tolerance; longer retention is prudent. A timestamp window alone permits replay within that window. A valid signature authenticates a KaiPay notification; it does not authorize payments or establish real financial finality.

### Test event

`webhook.test` is sent only when a merchant user tests a callback, once, without a retry. It has no payment, and its `data` holds only a random `challenge` of 32 hexadecimal characters. Check the signature as for every other event. Then answer 2xx with a header that proves that the server has the secret:

```text
Webhook-Test-Proof: v1=<lowercase hex HMAC-SHA256(secret, "test-v1\n" + kid + "\n" + challenge)>
```

Answer without a proof when the signature is wrong. Don't put the challenge into anything else that you sign.

### Example to check your code against

Secret: the 32 bytes `00 01 02 … 1f`, in the portal's format `AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8`. Key ID: `11111111-2222-4333-8444-555555555555`. Timestamp: `1798000000`. Each body is one line without a line break at the end.

```text
{"id":"aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee","type":"payment.authorized","version":1,"occurred_at":"2026-12-23T00:00:00Z","merchant_id":"99999999-8888-4777-8666-555555555555","data":{"payment_id":"12345678-1234-4234-8234-123456789abc","amount_cents":863,"currency":"MYR","status":"AUTHORIZED"}}
v1=d946af1342f2adf2ba3a682557dd38e0767892f3b8241c9700a95878bfe240fd

{"id":"bbbbbbbb-cccc-4ddd-8eee-ffffffffffff","type":"webhook.test","version":1,"occurred_at":"2026-12-23T00:00:00Z","merchant_id":"99999999-8888-4777-8666-555555555555","data":{"challenge":"00112233445566778899aabbccddeeff"}}
v1=b4606b1447f583659ca9e4180fd232e3c84e5b7496d0afd04853c42084119777
Webhook-Test-Proof: v1=a7d8eaa63b5e1c40753ed7d837199ccbf3003737510a305167cadabc9c1fa706
```

## Callbacks to your own computer

A merchant user sets up the callback on the **Integration** page, and one administrator decides about the address under **Merchant callbacks**:

1. The user enters an address. It must be one of the listed origins and a path of letters, digits, `_`, `-` and `/`, at most 255 characters. No other spelling of the same address is accepted.
2. An administrator approves or rejects it. The page says who invited the requester, because that administrator could control the account. Nothing is sent before the approval.
3. The user creates the signing secret. It is shown once, as 43 characters of base64url for the 32 bytes. If it is lost, create it again; that makes a new key ID, and the lost secret never works.
4. The user chooses **Test and activate**. KaiPay sends one test event. The callback becomes active only if the answer is 2xx with the right proof and nothing changed in the meantime.

From then on every new event of the merchant goes there. Earlier events are not sent. A merchant has at most one active callback and one being set up. An address that an operator enrolled can't be changed or replaced here.

| Action | Effect |
| --- | --- |
| Send a test | One test event, at most one every ten seconds |
| Replace the signing secret | A new secret for the same address, without another approval. The old one stays in use until the new one is activated. |
| Disable | KaiPay stops sending. The address can be set up again without another approval. |
| Revoke (administrator) | KaiPay stops sending, also for a suspended merchant. The address needs a new approval. A disabled callback can be revoked too. |

Events that were not delivered yet are cancelled when a callback is disabled or revoked, or when a new secret or address is activated. Ask for the payment status after such a change. A user can also disable a callback while the mode is `disabled`.

| Route | Answer |
| --- | --- |
| `GET /v1/merchant-integration/callback` | Whether callbacks are on, the allowed origins, the active callback, the latest request, the address that `/rotate` would continue with, and the last five tests |
| `POST /v1/merchant-integration/callback` with `{"url"}` | 201 with the request. 400 for an address that isn't allowed, 409 when a request is open |
| `POST …/callback/secret`, `/activate`, `/test`, `/rotate`, `/withdraw`, `/disable` | The new state; `/secret` is the only answer with the secret. 409 says why it isn't possible |
| `GET /v1/admin/callbacks`, `POST /v1/admin/callbacks/{id}/approve`, `/reject`, `/revoke` | For administrators. `/reject` and `/revoke` need a `reasonCode`: `WRONG_ADDRESS`, `NOT_RECOGNIZED` or `SECURITY_CONCERN` |

The merchant routes need a session, membership in `X-Merchant-Id`, and a CSRF token for POST. Tests are not listed in the delivery history.

### Switching it on

With the demo launcher, add [`-IntegrationPort <port>`](demo-launcher-policy.md#merchant-api-keys-callbacks-and-payer-links-optional). It also switches portal keys on and creates the key file. Without that option the launcher passes `disabled`. If you start the backend by hand, use the `local` profile and a loopback address:

```text
--kaipay.webhooks.mode=local-demo
--kaipay.webhooks.local-demo.origins=http://127.0.0.1:9000
```

In both cases:

- By hand you can list up to four origins, separated by commas; the launcher lists one. Only `http://127.0.0.1:<port>` is accepted, and not KaiPay's own port. Whoever can use a listed port on this computer receives the events, so list only ports of servers you run.
- The secret directory must hold a file `portal-master.key` with exactly 32 random bytes. By hand, name the directory in `WEBHOOK_SECRET_DIRECTORY`. The directory and the file need the same restricted permissions as [operator secrets](#operator-configuration-boundary). Startup fails without them.
- KaiPay calculates every signing secret from this file, the merchant ID and the key ID, and stores none of them. Whoever can read the file can sign events for every merchant. To make all secrets useless, replace the file and restart: nothing is signed with the new file until each merchant has created a new secret, and events that come due before that fail for good.
- The connection is plain HTTP, which stays inside this computer. Redirects and proxies are not followed. The limits for time and attempts below apply as well.

## Delivery and troubleshooting

A durable notification intent commits atomically with its financial transition. Local intent persistence failure rolls back that transition. HTTP runs later, without a database transaction, and its outcome cannot change payment/accounting state.

The delivery engine permits at most eight started attempts within 24 hours of the event. Backoff after failures is 5 seconds, 30 seconds, 2 minutes, 10 minutes, 30 minutes, 2 hours and 6 hours, plus 0–20% positive jitter. Due times and attempt evidence persist across restarts. Attempt claims expire after 30 seconds; abandoned work records UNKNOWN before a bounded retry. Each request has a 10-second absolute deadline, shorter connect/TLS and inactivity limits, bounded headers and no response-body consumption.

Any 2xx is an acknowledgement. Transport ambiguity, 408/425/429 and 5xx are retryable. Other 3xx/4xx, unsafe destinations, TLS validation and configuration errors are terminal; redirects and Retry-After are not followed. Endpoint retirement or merchant inactivity cancels unsent work. A request already dispatched cannot be recalled. No pending event is moved to a replacement endpoint/key.

Response loss or a crash after receiver acceptance can duplicate requests. Bounded durable attempts do not guarantee eventual delivery, ordering, exactly-once receiver effects or receiver durability. The merchant Webhooks page shows the endpoint, delivery IDs/types/states, attempts, due/expiry/delivery times and safe failure categories. Its read-only endpoints are `/v1/webhooks/endpoint`, `/v1/webhooks/deliveries` and `/v1/webhooks/deliveries/{id}`, using the existing authenticated merchant session and membership checks. Lists support bounded pagination and state/payment filters. No raw payload, endpoint URL, pin, secret, signature or receiver response is exposed.

## Operator configuration boundary

`WebhookEndpointCli` is an explicit offline command, separate from Spring startup. Stop the application/dispatch before provisioning, retiring or rotating configuration, then restart with validated immutable mappings. Enrollment accepts only canonical HTTPS/443 hostnames with a fixed simple path and one to four public IPv4 pins. It never resolves a merchant-controlled URL or performs an ownership challenge. The transport uses only those address bytes, preserves the original hostname for TLS/SNI verification, validates its connected peer and disables redirects, proxies, hidden retries, cookies, authentication, decompression, connection reuse and HTTP/2 coalescing. DNS changes cannot change the selected connection address; pin changes require a new revision. IPv6 and nonpublic/special-use addresses are rejected.

Provide `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` and an ACL-restricted `WEBHOOK_SECRET_DIRECTORY` through the operator environment. Generate each secret file from 32 cryptographically random bytes outside the repository; its filename is an opaque alphanumeric/underscore/hyphen alias. Restrict both directory and file to the owning operator/service account (and system administrators where required). Never put secret material in command arguments, logs, public artifacts or browser storage. The alias and key UUID may be command arguments; the secret bytes may not.

```text
WebhookEndpointCli enroll <merchantUUID> <operatorId> <REASON_CODE> <canonicalHttpsUrl> <ipv4PinsCommaSeparated> <keyUUID> <secretAlias>
WebhookEndpointCli retire <endpointUUID> <operatorId> <REASON_CODE>
```

Configuration rows preserve actor/reason evidence. Aliases and key IDs are unique; startup rejects shared secret bytes across active bindings. Missing/insecure secrets make the endpoint unavailable and do not enable fallback. Secrets load once per process and are bound to merchant/revision/key. Rotation retires the old revision and cancels unsent events; new events use the new revision. Receivers may retain an old key briefly for already-dispatched requests, but compromise requires immediate revocation. There is no seamless drain, automatic redrive, secrets platform or automatic retention scheduler. Operator maintenance may remove terminal evidence after seven days, preserving live work and required reference records.

The commands refuse to retire a merchant's own callback, and aliases that start with `portal-v1_` belong to those. Revoke such a callback as an administrator instead.

These commands do not enable network delivery. Tests generate disposable receiver keys/certificates and receipts at runtime; production has no allow-private or trust-all setting. Verify real deployment egress controls separately before any nonlocal activation.
