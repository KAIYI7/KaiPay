# Demo authentication and access

KaiPay processes simulated payments. It does not move real money or integrate a real payment provider. Every account belongs to one person. Administrators are created only by an operator; a merchant user is created by an operator or [invited by an administrator](#merchant-user-invitations). There is no public registration or shared administrator password.

The backend uses Spring Security and server-side sessions. Passwords are stored as encoded hashes. Sessions use host-only HttpOnly, Secure, SameSite=Strict cookies by default and a configurable 20-minute idle timeout. Sessions live in one backend instance's memory: restarting it logs users out. Several instances can [share them](#several-instances), which is off by default. Persistent sessions and cookie Domain overrides are rejected.

`MERCHANT` accounts can request only active merchants assigned to them in the database. An account may have no merchant yet; it can then only apply for one and see its own applications. Another user's application gives the same 404 as a missing one. `X-Merchant-Id` selects requested context; the server validates membership before accessing payments, refunds, balances or journals. Foreign payment and journal IDs do not grant access. A merchant user can also create and revoke [API keys](integration-api.md#portal-keys) for their merchant, without an administrator: a key can only create and read simulated authorizations, which is less than the user can do in the browser. But it keeps working after the user's session, password or account ends, until someone revokes it. Merchant journal views retain the balancing entries of their own transactions; global and system-only journals are unavailable to merchants.

`ADMIN` is a separately provisioned operator identity. It may read global journal diagnostics, outbox and dead-letter events, and the unfinished payments of all merchants, without amounts or customer data. It may also review [merchant applications](merchant-onboarding.md) and invite merchant users; these are the only ADMIN routes that change anything. Approving one creates a simulated merchant and gives the applicant access to it. The administrator who recommended an application cannot approve it; the service and a database constraint both enforce this by account ID, so use separate individual accounts. An `ADMIN` cannot create, capture or refund payments, access merchant balances, or use a merchant header to impersonate a merchant. These limits apply to the account, not the person: an administrator who invites a merchant user knows the setup code and could use it, so one person could hold an `ADMIN` and a `MERCHANT` account. A merchant still needs a second administrator's approval, and the review page shows who invited the applicant. Unknown API routes and methods are denied by default. No public diagnostic endpoint is exposed.

Outbox and dead-letter browser responses omit raw payloads, exception text/classes and arbitrary headers, using `[REDACTED]` for present values. They retain operational IDs, status, attempts, timestamps, broker coordinates and validated correlation metadata. Raw evidence remains in the database and Kafka for existing processing and recovery; browser redaction does not sanitize stored data. Restrict database/broker/operator access and use synthetic data only, including metadata, refund reasons and idempotency keys. Correlation identifiers must be opaque and contain no secrets.

Application failure logs omit caller idempotency keys, request hashes, payloads and exception messages/stack traces; they retain operation IDs, failure types, validated SQLSTATE and correlation. Specific framework loggers that print raw records, SQL row details or exception chains are disabled by default. Keep that configuration when hosting and review any diagnostic logging overrides. Error answers carry [stable codes](error-codes.md) that tell no more than their messages. Security diagnostics record login/logout outcomes, admission rejection, revoked sessions, denied access and administrator authorization with a trusted account UUID when available. Failed logins omit submitted usernames. These are operational logs, with no durable audit store, delivery guarantee or retention policy. Operator CLI/configuration changes still need attributable host-level evidence and approved access/retention procedures.

Payment, journal, outbox, dead-letter, unfinished-payment and webhook-delivery list requests require a non-negative page and a size between 1 and 100; invalid values return 400, and so does a page that starts after more than 2,147,483,647 rows. This bounds individual result pages, not total records, request rate, JSON body size or account/storage quotas.

Browser authentication uses the following same-origin API sequence:

1. `GET /v1/auth/csrf` obtains a session-bound masked CSRF token and its header name.
2. `POST /v1/auth/login` submits URL-encoded `username` and `password`, with the CSRF header. Successful login returns 204 and changes the session identifier. With the username or password in the address, the request is refused with 400 before anything is checked.
3. Fetch a fresh CSRF token, then `GET /v1/auth/me` for the authenticated identity, role and permitted merchant memberships.
4. Send the current CSRF header with state-changing requests, including `POST /v1/auth/logout`. Logout invalidates the session; fetch a new token before another login.

Authentication failures return sanitized 401 responses. Authenticated permission failures return 403; foreign resources within a valid merchant context return 404. If the database cannot be reached to check a signed-in user, the answer is 503 `TEMPORARILY_UNAVAILABLE` and the session stays. A sign-in then gets the same 503, whatever the username, and not the 401 of a wrong password. The React application holds the CSRF token in memory, uses cookies for authentication, and creates a separate query cache for each authenticated lifetime. No password, authentication token or session secret is stored in localStorage. Frontend route restrictions improve usability; backend authorization enforces access.

Login admission is limited in one backend instance's memory, or [by all instances together](#several-instances), and accepting an invitation draws on the same budget: by default, 10 starts per direct network peer and 120 total starts per minute, with at most four concurrent login requests. Every admitted attempt counts, including a successful login. The only exception is a sign-in that gets a 503 because the database cannot be reached, since it tested no password; a count shared through Redis keeps it until the window ends. Admission is checked after CSRF and before password verification. Saturation returns a generic 429 with `Retry-After`; fetch a fresh CSRF token before retrying, because rejected login attempts invalidate any existing session. Rejections do not extend the fixed window. There is no username-based account lockout; account rotation and disable remain operator actions. Disabled accounts still perform password verification before generic rejection, and unknown usernames retain the framework's dummy password verification.

By default, the limiter retains at most 4096 peer records, removes expired records lazily and refuses new peers at capacity without evicting active budgets. Settings under `kaipay.security.login` (`peer-attempts`, `total-attempts`, `concurrent-attempts`, `peer-capacity`, `window`) must stay within startup-validated bounds. Restart clears budgets; fixed windows allow boundary bursts. Shared NAT/proxy peers share one budget, and an attacker can exhaust the coarse global budget. This limits credential guessing and concurrent password work; public ingress still needs connection, session-creation, slow-client and request-size controls. URL-encoded form parsing is capped at 8KB, and KaiPay never reads an upload or a form sent with PUT, PATCH or DELETE. A payment's `metadata` may have at most 4,096 bytes as JSON without spaces and 10 nested levels; more is refused with 400. Payments stored before this limit are not changed. The size of a whole JSON request remains a deployment decision.

Forwarded headers are ignored explicitly, including on automatically detected cloud platforms. Startup rejects native/framework forwarding and native remote-IP/protocol header overrides until a trusted ingress configuration has been reviewed. `Forwarded`, `X-Forwarded-For` and `X-Real-IP` cannot select a login budget. A reverse proxy therefore shares its direct-peer budget, unless it is [the one trusted proxy](#the-address-of-a-client). The development Compose dependency ports bind to loopback; the included development credentials and management UI are unsuitable for public hosting.

Same-origin tabs send generic authentication-transition notifications to clear private caches and revalidate the shared cookie. A tab that was hidden hides old private views before it checks the current server identity. A window that stayed visible and regains focus checks first, for at most five seconds: its data was on screen already, and hiding it would lose the user's click. It clears the page if the user, their role or their merchants have changed, the session has ended, or the check fails or takes too long. Until the user is confirmed it keeps the old CSRF token, so the server refuses a change sent from a page of an earlier session. During that short check the old page can still be used to read, and what it reads belongs to whoever holds the current session. These notifications contain no credentials or session identifiers. Browsers without BroadcastChannel rely on focus/visibility checks; an interrupted transition in another tab may require a reload. This does not provide a distributed lock for simultaneous tab logins.

V7 adds users and merchant memberships to the existing V1–V6 schema. It does not seed login accounts or reinterpret the synthetic merchant API-key fixture fields as credentials. Existing header-only scripts must adopt session login and CSRF. Payment/refund idempotency and ledger/outbox processing contracts remain unchanged.

Hosting an installation with accounts publicly requires a separately approved deployment: HTTPS and trusted reverse-proxy configuration, private database/broker access, individual admin access protected by a perimeter and MFA, ingress abuse controls, demo quotas and synthetic data retention/reset policy, logging/privacy review, dependency review and rollback rehearsal. Use the explicit local profile only for loopback HTTP development. Public registration, an MFA provider and a deployment platform are not implemented. Guest sandboxes exist only in the [public demo mode](#public-demo-mode). Simulated authorization recovery uses durable database outcomes within the retained Kafka delivery/redelivery boundary; it is not real-provider recovery or an automatic replay service.

## Merchant user invitations

An administrator invites a merchant user with `POST /v1/admin/invitations` and a username of 3–50 lowercase letters, digits, dots, hyphens or underscores. The answer, and only that answer, carries a setup code: 128 random bits shown as 32 hexadecimal characters. KaiPay stores only its SHA-256 hash. The code works once, for 24 hours by the database clock, and an administrator can cancel it before then. An invitation is refused with 409 while another is open for that username, or when an account with that name exists in any letter case.

The person then sends `POST /v1/auth/accept-invitation` with a CSRF token from `GET /v1/auth/csrf`. The route needs no sign-in, and a signed-in caller keeps their own session unless the sign-in limit answers 429; the page for it is shown only while signed out. The body is a URL-encoded form with exactly `username`, `code` and `password`; spaces, hyphens and letter case in the code are ignored. A query string, another content type, or a missing, repeated or unknown field is refused with 400 or 415 before anything is checked. The password rules come first and give 400. A wrong username or code, and an expired, cancelled or used invitation, all give the same 422. Success returns 204 and creates an enabled `MERCHANT` account with no merchant. It does not sign in.

An invitation cannot create an administrator, choose a role or name a merchant: the role is fixed in the code, and administrators still come only from the operator command. The invitation row is locked while the account is created, so one invitation makes at most one account. Security diagnostics record `INVITATION_ACCEPTED` and `INVITATION_REFUSED` without the username or code; the database row records who invited and who cancelled.

## Machine credentials

The [synthetic authorization API](integration-api.md) has its own stateless security chain. It refuses any request with a `Cookie` or `Origin` header and never reads a session. The browser routes refuse any request with a machine credential, even next to a valid session. The routes that manage keys are browser routes, so a key cannot create or revoke keys.

An unknown, wrong or revoked key gets the same 401. A key of a merchant that is not active gets 403, and 503 means that KaiPay could not check the key. The key table holds hashes, never credentials; the log names the key ID, merchant and account of each creation and revocation.

## Payer links

The [payer's page](integration-api.md#payer-checkout) is the only part of KaiPay that shows and starts a payment without an account. It is off by default, and startup refuses it unless the backend uses the `local` profile and a loopback address.

- A link has 32 random bytes. KaiPay stores only their SHA-256, for one reference and amount. They stand after the `#`, so the browser sends them to no server when it opens the page, and in no `Referer`. The page then sends them as a header to its own origin.
- **Whoever has the link can use it.** They see the merchant's name, the amount, the start of the reference and the result, and can press Pay for 30 minutes. They can't see a customer, another payment or an ID of KaiPay. If the merchant has a return address, it contains the whole reference. The link stays in the browser's history. This is acceptable for simulated payments on one computer; review it before any other use.
- The two routes have their own stateless security chain. It never uses, changes or ends a session, so a merchant signed in on the same browser stays signed in, and a cookie gives a payer nothing. The page starts no sign-in code and sends no cookies. A link opens no other route.
- `localhost` is required instead of `127.0.0.1`. Browsers share cookies between all ports of a host, so a page at `127.0.0.1` would also receive the cookies of a merchant's own site there.
- Suspending the merchant or revoking all its keys stops open links at once. A result stays visible.
- KaiPay admits 240 requests a minute per address and 2,000 in total, and each process four at a time. [Several instances](#several-instances) count together, as for API keys. Behind the development server all payers share one address.
- [The way back](integration-api.md#the-way-back) leads only to the one address that an administrator approved for the merchant, on a server that the operator listed. It comes from the database on every read, never from the link, the page's address or the merchant's request, so a stolen API key can't send payers elsewhere. KaiPay itself sends nothing there, so nobody has to prove that they own it: the approval is the only check. The browser sends no `Referer`, and the address carries nothing but the reference.
- The development server sends `X-Frame-Options: DENY`, so no other site can put the page in a frame, and `Referrer-Policy: no-referrer`. A real host would also need a content security policy.

## Several instances

By default KaiPay is one process that keeps sessions and limits in its memory. With `SHARED_STATE=redis` (`kaipay.shared-state.mode`), several instances share both through one Redis server. A user then stays signed in on every instance, and a limit counts the attempts on all of them.

**What Redis decides.** Redis knows which account a session cookie belongs to. PostgreSQL still decides on every request whether that account exists, is enabled and has its role, so disabling an account ends its sessions on every instance. Payments, idempotency, balances and events never use Redis; [a test](../backend/src/test/java/com/lky/kaipay/sharedstate/SharedStateBoundaryUnitTest.java) keeps it that way.

**What Redis holds.** A session: user ID, username, role, credential version, CSRF token and three times, for at most 20 minutes after its last use. A limit: a client address or integration ID with a count, for at most its window. Never a password, a password hash, an API key or payment data. Values are plain fields in a fixed format, and reading one never loads a class that the data names. One exception to the 20 minutes: if Redis hangs while a new session is being stored, the entry can stay without an expiry until Redis restarts.

**Protect it like the sessions themselves.** Whoever can read this Redis can take over a session, and whoever can write to it can create one. KaiPay therefore starts only with a user and a password and with Redis on a loopback address, because the connection is not encrypted. Turn the default user off, keep nothing on disk, and give KaiPay's user only this:

```text
user default off
user kaipay on ><password> ~kaipay:* -@all +client|setinfo +hgetall +hmset +exists +del +rename +pexpireat +eval +evalsha +get +incr +pexpire +pttl
```

Use `maxmemory` with `noeviction`: a full Redis then refuses new sessions, while an evicting one would silently drop limits or sign users out.

**When Redis fails**

| | Result |
| --- | --- |
| Browser request, sign-in or sign-out | 503 `TEMPORARILY_UNAVAILABLE` with `Retry-After`. Never a 401, which would look like an expired session |
| API key or payer link | Works. Each instance's own count still applies, so the limits are at most multiplied by the number of instances. When Redis starts to hang instead of refusing, some requests of about the first second can get a 429 with `Retry-After`, because each holds one of the instance's four places while it waits |
| Payment that was already committed | Its answer is delivered. Only the time of the session's last use is lost |
| Events, authorization, webhooks | Not affected |
| Redis restarts | Everyone signs in again |
| Redis is full | Signed-in users continue until their session expires. New sessions get the 503 |

Sign-in is refused because its limit slows down password guessing. An API key and a payer link have 256 random bits, so their limits protect capacity and not the secret, and refusing payments for a missing count would be the worse failure. The limit on concurrent requests always counts in one instance, because it protects that instance's processor. KaiPay waits at most half a second for each Redis command, and a request needs several. After a timeout an instance leaves Redis alone for one second, and then one request at a time tries it again. The others do not wait for the result, so requests do not queue up behind a Redis that hangs.

### The address of a client

Behind a proxy every request comes from the proxy, and all users would share one budget for signing in. `TRUSTED_PROXY` (`kaipay.security.trusted-proxy`) names the one exact IP address whose `X-KaiPay-Client-Address` header KaiPay believes, only for these limits and those of the [demo mode](#public-demo-mode). The proxy must replace that header with the address it sees, for example `proxy_set_header X-KaiPay-Client-Address $remote_addr;` in nginx, and clients must not reach KaiPay without it. The header is ignored from every other sender. If the trusted proxy sends none, several or anything but one IP address, the attempt is refused.

## Public demo mode

`PUBLIC_DEMO=true` (`kaipay.demo.enabled`) turns an installation into a demo that strangers can try without an account. It is off by default, and then nothing of it exists: its address is refused like any unknown one. Never switch it on where anything but made-up data is stored. KaiPay's own [public demo](https://kaipay.kybuilds.com) runs in this mode, with the files in [`deploy`](../deploy/README.md).

- **A sandbox for each visitor.** `POST /v1/demo/start`, with a CSRF token, creates a merchant with a made-up name, its synthetic customer and one user, and signs the visitor in with a new session. It asks for nothing. The user has no usable password, so the session is the only way in. The ordinary access checks keep visitors apart.
- **Everything else is closed.** [One filter](../backend/src/main/java/com/lky/kaipay/security/DemoModeFilter.java), before anything reads the request, lets through payments, captures, refunds, the ledger, the session and the start. Password sign-in, invitations, applications, keys, webhooks, payouts and every administrator route get a 403, whatever accounts the database has. A request body may have at most 2 KB.
- **Limits.** 60 sandboxes at the same time and 3 for each visitor. 600 starts an hour and 5 for each visitor. 50 payments, captures and refunds in each sandbox, refused and repeated ones included. There is no limit for a day, because one person could use it up for everybody. The settings are under `kaipay.demo`.
- **The end of a sandbox.** It ends after 20 minutes without a request (`SESSION_IDLE_TIMEOUT`), after two hours in any case, or when its visitor signs out or starts a new one. Then its place is free. Closing the browser tab doesn't end it.
- **One visitor** is one IPv4 address or one IPv6 network of 64 bits. People who share an address share the limits. Behind a proxy, `TRUSTED_PROXY` is needed, or all visitors count as one.
- **What it can't prevent.** Someone with many addresses can take all places for as long as they keep trying. Twenty are enough, and one home connection can have 256 IPv6 networks of 64 bits.
- **What the operator must add.** KaiPay doesn't limit reading or asking for CSRF tokens, and each token without a session creates one, which lasts two minutes. So the proxy must limit the requests of each address. KaiPay deletes no data, and the limits allow up to 30,000 payments, captures and refunds an hour. So watch the disk, and empty the database regularly.
- **It runs alone.** KaiPay refuses to start if the demo mode is combined with API keys, payer links, webhooks or shared state. The limits count in one process, and a restart ends all sandboxes.

[Tests](../backend/src/test/java/com/lky/kaipay/security/DemoModeIntegrationTest.java) cover the demo mode, and [others](../backend/src/test/java/com/lky/kaipay/security/DemoModeOffIntegrationTest.java) check that an ordinary installation has none of it.

## Callback addresses

A [callback](webhooks.md#callbacks-to-your-own-computer) makes the server send requests to an address that a user typed, so it is limited in several ways:

- It is off by default, and with it on, only `http://127.0.0.1:<port>` origins that the operator listed can be reached. The address is compared as text, never resolved, and checked again before every request. Redirects are not followed.
- An administrator must approve the address, and the receiver must prove that it has the signing secret before it gets an event. An administrator who invited the requester could control both sides, so the page says so.
- The user learns only the result category, the HTTP status and whether the proof was right. A proof header that the server sent is compared, not stored or shown.
- The secret is in one answer with `Cache-Control: no-store`, never in the database or the log. It is calculated from a master key file that only the operator can read.
