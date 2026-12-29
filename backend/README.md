# Backend authentication and local operation

KaiPay processes simulated payments. Browser API calls require individual accounts and server-side sessions. Administrators are created only with the account command below; merchant users are created with it or [invited by an administrator](#merchant-user-invitations). There is no public signup, shared default password, anonymous payment access, or administrator impersonation of merchants. Two exceptions are off by default. With a [private link](../docs/integration-api.md#payer-checkout), a payer can start one simulated payment without an account, on the same computer only. The [public demo mode](../docs/security.md#public-demo-mode) gives each visitor a sandbox without an account.

Use JDK 25. The committed Maven wrapper supplies Maven 3.9.16; a separate Maven installation is optional. Confirm its reported Java runtime is 25, setting `JAVA_HOME` if needed. Docker must be available for the PostgreSQL/Kafka integration tests. From `backend/` on Windows PowerShell:

```powershell
.\mvnw.cmd -version
.\mvnw.cmd verify
```

Run commands in `backend/`. Maven verification packages `target/KaiPay-0.0.1-SNAPSHOT.jar`. The current migration inventory is V1–V20; V7 introduces identities required for account provisioning, V8 durable simulator operations, V9 MYR defaults, V10 webhooks, V11 authorization reports, V12 simulated payouts, V13 merchant status history, V14 merchant applications, V15 merchant user invitations, V16 merchant integration keys, V17 merchant callbacks, V18 payer checkouts, V19 merchant return addresses and V20 events that were sent again. Starting the configured application applies pending migrations, so use a fresh disposable database for a demonstration and review compatibility before upgrading retained data. Migrations and application startup create no user accounts.

On Bash use `sh ./mvnw -version` and `sh ./mvnw verify`. For setup without the regression suite, `clean package -DskipTests` also builds the executable JAR; `spring-boot:run` alone does not.

### Upgrading an old database past V8

Stop all old application writers/listeners before applying the additive schema and starting the updated application; mixed old/new recovery writers are unsupported. Retain operations with their payments, and never reuse payment UUIDs or purge outcome rows independently. Existing final payments can be handled without inventing provider history; historical `PROCESSING` payments without a durable operation are quarantined for separate operator review. New `CREATED` payments can enter the durable path. Rolling back to the old memory-based simulator after new operations begin is unsafe.

## Configuration

Outside local development, inject `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, and `KAFKA_BOOTSTRAP_SERVERS` through the environment. Missing database/broker configuration prevents application startup. Never put deployment secrets in Git, command arguments, build artifacts, or logs.

The root `.env.example` is a reference, not an automatically loaded Spring configuration file. Neither Java/Maven nor the account CLI sources `.env`; Compose's own `.env` handling does not export variables into your terminal. Set variables separately in every terminal that needs them. No ignored secret file is required for the shipped local profile.

The default session cookie is Secure, HttpOnly, host-only, and SameSite=Strict. Idle expiry defaults to 20 minutes; `SESSION_IDLE_TIMEOUT` can change it to a positive duration of at least one minute. Only cookie session tracking is supported. By default sessions are in the memory of one instance: restarting the backend logs everyone out. Several instances can [share them](../docs/security.md#several-instances), which is off by default. Account disablement, deletion, password rotation, or role changes invalidate existing sessions on their next request. Merchant memberships and active merchant status are checked for each business operation.

For local HTTP development only, explicitly enable the `local` profile:

```powershell
$env:SPRING_PROFILES_ACTIVE = 'local'
java -jar target/KaiPay-0.0.1-SNAPSHOT.jar
```

This profile binds to loopback, permits an HTTP session cookie, and supplies development database/broker connection defaults. Authentication and CSRF remain mandatory. The application rejects a non-loopback local bind, insecure cookies outside local development, or mixing the local profile with deployment profiles. Do not deploy the local profile.

Prefer frontend and API on one HTTPS origin. `CORS_ALLOWED_ORIGINS`, when needed, is a comma-separated list of exact HTTPS origins without paths, wildcard hosts, credentials, or query strings. Its default is empty. The local profile allows the Vite origins `http://localhost:28081` and `http://127.0.0.1:28081`. A trusted reverse proxy, HTTPS forwarding configuration, infrastructure access controls and other hosting prerequisites require a separate deployment review; see [security guidance](../docs/security.md).

`PUBLIC_DEMO=true` turns the whole installation into a demo that anyone can try without an account. It is off by default. Never set it where anything but made-up data is stored. [Public demo mode](../docs/security.md#public-demo-mode) describes what it closes and its limits, which are under `kaipay.demo` in `application.yaml`.

## Metrics

Metrics are off by default: no management port is open, the database is not sampled and nothing is exported. To read them on your own computer, add the `metrics` profile:

```powershell
$env:SPRING_PROFILES_ACTIVE = 'local,metrics'
java -jar target/KaiPay-0.0.1-SNAPSHOT.jar
```

A second port, `127.0.0.1:28090` (`MANAGEMENT_PORT` changes it), then answers `GET /actuator/prometheus` in the Prometheus text format, without a password. It answers nothing else, and the application port never serves metrics. Startup fails if the management port is opened without this profile, is not on a loopback address, is the application port, or exposes any other endpoint.

| Metric | Meaning |
| --- | --- |
| `http_server_requests_seconds` | Request time by route template, method and status. Requests that end before routing, such as a sign-in or a 401, are `UNKNOWN`. |
| `kaipay_authorization_duration_seconds` | Time from creating a payment to authorized, declined or failed. At least ten minutes, and possibly days, for one that was finished only after its event was [sent again](../docs/failure-handling-and-retries.md#payments-that-stay-unfinished). |
| `kaipay_outbox_pending`, `kaipay_outbox_oldest_age_seconds` | Events that wait to be published, and the age of the oldest. The age counts from the creation of the event, so it jumps for a moment when an old event is [sent again](../docs/failure-handling-and-retries.md#payments-that-stay-unfinished). |
| `kaipay_outbox_quarantined`, `kaipay_dead_letters` | Events that were given up before and after Kafka |
| `kafka_consumer_fetch_manager_records_lag` | Events that wait to be consumed, by partition. Appears up to a minute after startup or after a partition moves. |
| `kaipay_shared_state_failures_total` | Redis calls that failed, or were skipped because Redis had not answered a moment ago. Only with [shared state](../docs/security.md#several-instances) |
| `hikaricp_connections…` | Database connection pool use |
| `process_cpu_usage`, `jvm_memory_used_bytes`, `jvm_gc_pause_seconds` | Process load |

[MetricsConfiguration](src/main/java/com/lky/kaipay/common/observability/MetricsConfiguration.java) lists the exported names; everything else is dropped. No label holds a merchant, user, payment, key or address. The outbox and dead-letter values are read from the database every five seconds and describe the whole database, so with several instances take their maximum and never their sum. They become `NaN` within 20 seconds if the database can't answer.

## Operator provisioning

Run the packaged account CLI from a trusted interactive terminal with `DB_URL`, `DB_USERNAME`, and `DB_PASSWORD` already supplied in the environment. The CLI starts no application server or workers. The operator needs database permission to manage identities and memberships. Password entry and confirmation are hidden; passwords are never accepted in command arguments. Choose an individual password of at least 12 characters and at most 72 UTF-8 bytes, without NUL characters. Only BCrypt hashes with cost 12 are stored. Login enforces the same byte and NUL restrictions; unsupported inputs cannot authenticate by matching a truncated or terminated password prefix.

First start the backend against your fresh database and wait for migration/startup completion. In a second interactive terminal, change to `backend/`. For the unmodified local Compose database, set the following in PowerShell 7 (enter the database password configured in your Compose file, not a browser account password):

```powershell
$env:DB_URL = 'jdbc:postgresql://localhost:25432/kaipay'
$env:DB_USERNAME = 'kaipay'
$env:DB_PASSWORD = Read-Host 'Local Compose database password' -MaskInput
```

Or on Bash:

```bash
export DB_URL=jdbc:postgresql://localhost:25432/kaipay
export DB_USERNAME=kaipay
read -r -s -p 'Local Compose database password: ' DB_PASSWORD
export DB_PASSWORD
```

Use your actual connection values if you changed Compose. The CLI deliberately requires explicit database variables even when the server uses the local profile. Do not pipe passwords or run it from an IDE/output-only console: it requires an interactive terminal for hidden account-password entry. Close the provisioning terminal afterwards to discard its environment credentials.

V2 seeds these active synthetic examples on a new database; no API key hash or legacy `webhook_url` in that migration is a browser credential or an enrolled webhook endpoint:

| Merchant | Merchant UUID | Owned customer UUID |
| --- | --- | --- |
| Acme E-Commerce Corp | `11111111-1111-1111-1111-111111111111` | `22222222-2222-2222-2222-222222222221` |
| Global Retailers Ltd | `33333333-3333-3333-3333-333333333333` | `44444444-4444-4444-4444-444444444441` |

Replace the example username and merchant UUID below with the intended individual account and an existing active synthetic merchant. Keep the quoted JVM property intact in PowerShell:

```powershell
java "-Dloader.main=com.lky.kaipay.security.DemoAccountCli" -cp target/KaiPay-0.0.1-SNAPSHOT.jar org.springframework.boot.loader.launch.PropertiesLauncher provision demo.alice MERCHANT 11111111-1111-1111-1111-111111111111
```

Append additional merchant UUIDs for explicitly assigned memberships. Without any UUID, the user has no merchant and can only [apply for one](#merchant-applications). Invalid or inactive merchants, duplicate accounts/memberships, and database errors roll back the entire provisioning operation. Administrators must have no merchant memberships:

```powershell
java "-Dloader.main=com.lky.kaipay.security.DemoAccountCli" -cp target/KaiPay-0.0.1-SNAPSHOT.jar org.springframework.boot.loader.launch.PropertiesLauncher provision operator.alice ADMIN
java "-Dloader.main=com.lky.kaipay.security.DemoAccountCli" -cp target/KaiPay-0.0.1-SNAPSHOT.jar org.springframework.boot.loader.launch.PropertiesLauncher rotate demo.alice
java "-Dloader.main=com.lky.kaipay.security.DemoAccountCli" -cp target/KaiPay-0.0.1-SNAPSHOT.jar org.springframework.boot.loader.launch.PropertiesLauncher disable demo.alice
```

Rotation replaces the hash and increments the credential version. Disablement also increments that version. Rotation does not re-enable a disabled account. Never share administrator credentials or expose this command's capabilities through an HTTP endpoint. The browser can only [invite merchant users](#merchant-user-invitations): it cannot create administrators, choose roles, rotate or disable accounts, or add memberships.

## Merchant lifecycle

[MerchantCli](src/main/java/com/lky/kaipay/merchant/cli/MerchantCli.java) creates simulated merchants, changes their status and revokes their API keys. It uses the same database environment as the account CLI, starts no server or worker, and has no HTTP route. Run it against a database that the application has already migrated. It collects no real business or identity details.

```text
java "-Dloader.main=com.lky.kaipay.merchant.cli.MerchantCli" -cp target/KaiPay-0.0.1-SNAPSHOT.jar org.springframework.boot.loader.launch.PropertiesLauncher <command>

create --name <name> --operator <name> --reason <CODE> [--allow-duplicate-name]
suspend --merchant <uuid> --operator <name> --reason <CODE>
reactivate --merchant <uuid> --from <SUSPENDED|INACTIVE> --operator <name> --reason <CODE>
deactivate --merchant <uuid> --from <ACTIVE|SUSPENDED> --operator <name> --reason <CODE>
revoke-keys --merchant <uuid> --operator <name> --reason <CODE>
```

`create` adds an `ACTIVE` merchant and one synthetic customer, then prints both UUIDs. The payment pages select this customer. A script needs its UUID, which `GET /v1/auth/me` also returns to the merchant's users. To give the merchant a browser account, provision one with the account CLI above; that CLI cannot add a merchant to an existing account.

| Status | Meaning | Can become |
| --- | --- | --- |
| `ACTIVE` | Transacts normally | `SUSPENDED`, `INACTIVE` |
| `SUSPENDED` | Temporary stop | `ACTIVE`, `INACTIVE` |
| `INACTIVE` | Closed; merchants are never deleted | `ACTIVE` |

A merchant that is not `ACTIVE` takes no new payments and gets no new [payout](../docs/payouts.md). Its users lose access to it, so they cannot capture or refund its existing payments either, and the integration API refuses it. A webhook delivery that comes due during that time is cancelled for good. Authorizations already in progress finish. The status is checked without a lock, so a payment or payout that passed the check just before a suspension still goes through.

Each change records the operator, reason code, old status and new status in `merchant_status_events`, in the same transaction. Events cannot be edited. The operator name is recorded as typed, not authenticated. For a merchant created by approving an [application](#merchant-applications), it is the account ID of the signed-in administrator who approved it, with the reason `ONBOARDING_APPROVED`. Direct SQL can change a status without an event. Merchants that existed before V13 have no event until their first change.

To read a merchant's history, oldest first:

```sql
SELECT from_status, to_status, actor, reason_code, created_at FROM merchant_status_events WHERE merchant_id = '<uuid>' ORDER BY id;
```

`--from` is the status you believe the merchant has. If its status is different when the command runs, the command refuses, so lifting a suspension cannot reopen a merchant that was closed meanwhile.

| Exit code | Meaning |
| --- | --- |
| 0 | Done |
| 1 | The command failed and its result is unknown. See below before running it again. |
| 2 | Refused, nothing changed: invalid arguments, an unknown merchant, a different current status, a name that already exists, or no active key to revoke |

`revoke-keys` revokes every active [portal key](../docs/integration-api.md#portal-keys) of the merchant, whatever its status, and prints the key IDs. Use it when a key may be in the wrong hands or its creator has left; disable that account first. Suspending the merchant alone is not enough: its keys work again when it is reactivated. Keys in the operator's configuration are not affected. It can be run again after exit code 1.

After exit code 1, a plain `create` can simply be run again: if the merchant exists, the command refuses and prints its UUIDs. With `--allow-duplicate-name` a repeat would add a second merchant, so first run it without that flag to list the merchants with that name. For a status change, read the history first, because someone may have changed the merchant since.

V13 rejects any other stored status. Before upgrading a retained database, check that this returns no rows:

```sql
SELECT status, count(*) FROM merchants WHERE status NOT IN ('ACTIVE', 'SUSPENDED', 'INACTIVE') GROUP BY status;
```

## Merchant applications

A merchant user can apply for a simulated merchant, and administrators review the application. Approval creates the merchant. There is no public signup: an operator creates the applicant, or an administrator invites them. No real business, identity or document is checked. The [onboarding guide](../docs/merchant-onboarding.md) walks through the pages; this section describes the API.

```text
SUBMITTED -> IN_REVIEW -> PENDING_APPROVAL -> APPROVED
IN_REVIEW or PENDING_APPROVAL -> CHANGES_REQUESTED -> SUBMITTED (resubmitted)
SUBMITTED, IN_REVIEW, PENDING_APPROVAL or CHANGES_REQUESTED -> REJECTED
SUBMITTED or CHANGES_REQUESTED -> WITHDRAWN
```

`APPROVED`, `REJECTED` and `WITHDRAWN` are final.

| Route | Who | Body |
| --- | --- | --- |
| `POST /v1/onboarding/applications` | MERCHANT | `details`, `detailsSynthetic`, `detailsComplete` |
| `GET /v1/onboarding/applications`, `GET .../{id}` | MERCHANT | |
| `POST .../{id}/resubmit` | MERCHANT | `version` and the submission body |
| `POST .../{id}/withdraw` | MERCHANT | `version` |
| `GET /v1/admin/onboarding/applications`, `GET .../{id}` | ADMIN | |
| `POST .../{id}/start-review`, `.../recommend` | ADMIN | `version` |
| `POST .../{id}/request-changes`, `.../reject` | ADMIN | `version`, `reasonCode` |
| `POST .../{id}/approve` | ADMIN | `version`, and `reasonCode` if the registry check did not match |

These routes take no `X-Merchant-Id`. Lists accept `page` (0–100) and `size` (1–100, default 20), newest first; the administrator list also accepts `status`.

`details` accepts made-up values only:

| Field | Rule |
| --- | --- |
| `legalName` | At most 100 characters. It becomes the merchant's name. |
| `businessType` | `RETAIL`, `FOOD_AND_BEVERAGE`, `PROFESSIONAL_SERVICES`, `DIGITAL_GOODS`, `EDUCATION`, `TRAVEL` or `OTHER` |
| `registrationNumber` | `SIM-` and 8 digits |
| `contactEmail` | On `example.com`, `example.net`, `example.org`, or a name ending in `.example`, `.invalid` or `.test` |
| `website` | Optional. `https://` on the same kind of domain, without a port, query or fragment. It is never opened. |
| `description` | At most 200 characters |

`detailsSynthetic` and `detailsComplete` must both be `true`: the applicant confirms that the details are made up and complete.

Rules:

- A user has at most one open application. A second submission gets 409 with the open application's ID.
- Every later action sends the `version` it last saw. If someone changed the application since, the answer is 409 and nothing happens. An action that the current status doesn't allow gets 422.
- The administrator who recommended the application cannot approve it. Approval therefore needs two ADMIN accounts; rejection needs one.
- The registry check is simulated. `SIM-40400000` gives `NOT_FOUND`, `SIM-40900000` gives `NAME_MISMATCH` and every other number gives `MATCH`. It decides nothing, but approving without a `MATCH` needs `NAME_VARIATION_ACCEPTED` or `REGISTRATION_CONFIRMED_MANUALLY` as the reason. With a `MATCH`, an approval takes no reason. A missing or unneeded reason gets 422; any other code gets 400.
- `request-changes` takes `LEGAL_NAME_UNCLEAR`, `REGISTRATION_NUMBER_INCORRECT` or `BUSINESS_DETAILS_UNCLEAR`. `reject` takes `REGISTRATION_NOT_VERIFIED`, `BUSINESS_NOT_SUPPORTED` or `DUPLICATE_APPLICATION`.
- An approval is refused with 409 when the applicant's account is disabled, when `kaipay.onboarding.max-active-merchants` (default 25) `ACTIVE` merchants exist, or when another change to merchants keeps it waiting for more than 5 seconds. The merchant command above is not limited.

Approval creates the `ACTIVE` merchant, its synthetic customer, its first status event and the applicant's membership in one transaction, so a failure leaves none of them. The applicant can use the merchant at once, without signing in again. Their view of the application then shows `merchantId` and `customerId`, which a payment request needs.

Applicants see only their own applications: the status, the reason for a rejection or a request for changes, and the times. They don't see the registry check result, an override or who reviewed. Administrators see everything, including other merchants with the same name.

Every change adds one row to `merchant_application_events` with the user, the statuses and any reason code. These rows cannot be edited. Resubmitting replaces the details and the old ones are not kept, but the history keeps each submission's registry check result.

## Merchant user invitations

An administrator invites a person, who then chooses their own password. The account is always an enabled `MERCHANT` without a merchant, and accepting does not sign in. The [security notes](../docs/security.md#merchant-user-invitations) explain the rules and what an inviting administrator can do.

| Route | Who | Body | Answer |
| --- | --- | --- | --- |
| `POST /v1/admin/invitations` | ADMIN | JSON `username` | 201 with `invitation` and the `setupCode`, shown only here |
| `GET /v1/admin/invitations` | ADMIN | | Invitations, newest first; `page` (0–100) and `size` (1–100, default 20) only |
| `POST /v1/admin/invitations/{id}/cancel` | ADMIN | | The cancelled invitation |
| `POST /v1/auth/accept-invitation` | anyone, with CSRF | URL-encoded `username`, `code`, `password` | 204 |

- A username has 3–50 lowercase letters, digits, dots, hyphens or underscores. Inviting is refused with 409 while an invitation for that name is open, or when an account of that name exists in any letter case.
- A code is valid for 24 hours. Cancelling a closed or expired invitation gets 409; an unknown ID gets 404. The list shows an open invitation past its time as `EXPIRED`.
- Accepting checks the form first: fields only in the body, exactly the three above plus an optional `_csrf`, otherwise 400 or 415. The password rules of the account command come next (400). A wrong username or code, and an expired, cancelled or used invitation, all get the same 422. If the name was taken meanwhile, the answer is 409. Accepting shares the sign-in limit, so it can also get 429.
- Each invitation records who invited and who cancelled. The table stores only the SHA-256 hash of the code.

## Browser contract

1. GET `/v1/auth/csrf` with session credentials. Its `data` contains the masked `token` and `headerName` (`X-CSRF-TOKEN`). Keep the token in memory.
2. POST `/v1/auth/login` using `application/x-www-form-urlencoded` fields `username` and `password`, the returned CSRF header, and session credentials. Successful login returns 204 and changes the session ID.
3. Fetch a fresh CSRF token after login. GET `/v1/auth/me` returns `data: {id, username, roles, merchants: [{id, name, customer}]}`. `customer` is the `{id, name}` of the synthetic customer created with the merchant, or null if there is none, as for the seeded merchants. Only server-provided merchant memberships may be selected.
4. Business calls send the selected `X-Merchant-Id` as requested context; [merchant applications](#merchant-applications) belong to the user and need none. Every mutation also sends the current CSRF header. The server independently checks membership and resource ownership before financial work or idempotent replies.
5. POST `/v1/auth/logout` with CSRF and session credentials. It returns 204 and invalidates the session. Clear identity-scoped frontend state and fetch a new CSRF token before a subsequent login.

401 means authentication is absent, expired, revoked, or invalid. 403 means an authenticated account lacks permission or its mutation has invalid/missing CSRF. Owned-resource lookup failures return 404 without granting access to another merchant. Default-deny rules protect unclassified routes and methods; `/login`, health/diagnostic endpoints and unknown APIs are not public.

MERCHANT accounts can use only assigned active merchants' payment, capture, refund, balance and journal resources. Null/global journals and foreign-account lines are denied. System balancing entries inside an owned journal retain the existing journal response contract. ADMIN accounts can read DLT/outbox diagnostics and global journals, with no `X-Merchant-Id` on journal requests, decide merchant applications and invite merchant users; they cannot perform merchant business operations.

The HTTP regression suite provisions persisted synthetic identities and performs actual session/CSRF exchanges. No test or development profile bypasses application authentication.
