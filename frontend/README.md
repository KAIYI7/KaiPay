# KaiPay frontend

From this directory:

```sh
npm ci
npm run dev
npm test
npm run build
```

The development server proxies `/v1` to the local backend on port 28080. Use the
backend's explicit `local` profile for HTTP development; the default server cookie
configuration requires HTTPS. Accounts are individual. The operator creates them, and an
administrator can also invite a merchant user under **Merchant users**; that person sets
a password at `/setup`, linked from the sign-in page. There is no public registration
or shared default account. The setup code stays in page state only, never in the
address, browser storage or the query cache.

The browser bootstraps an existing server session with `/v1/auth/csrf` and
`/v1/auth/me`. Login uses a CSRF-protected form POST. After login and logout it
refreshes the masked CSRF token. Cookies are sent on same-origin requests; no
password, authentication token, session secret or CSRF token is stored in localStorage.

Only memberships returned by the server appear in merchant selection. Every merchant
API call explicitly captures its requested merchant header. The backend verifies that
context and resource ownership. Administrator operational pages use no merchant
header and do not impersonate a merchant. Frontend route checks support usability;
backend authorization remains the security boundary.

Dependency security assessment (9 December 2026): the locked tree uses React Router
7.18.7, Vite 6.4.6, Vitest 4.1.12, ws 8.23.1 and selector-parser 6.1.5, and
`npm audit` reports no known advisories. The Router 7 upgrade clears the React Router
6 advisories, for which no 6.x fix exists. The app uses declarative `BrowserRouter`
with client rendering, absolute route paths and no `Suspense`, so the Router 7
defaults (state updates in `startTransition` and relative paths inside splat routes)
do not change its behaviour. Development and test servers should remain local; the
production build contains static assets. Run `npm audit` and `npm audit --omit=dev`
from this directory to recheck current advisories. Audit results depend on the
registry's current advisory data.

Payment/refund cache keys include merchant and resource identities. A separate query
client is allocated for each authenticated lifetime, even when accounts share a
merchant. Logout, expiry and identity changes clear cached private data, cancel reads
and fence late responses/mutation completions from earlier sessions. Same-origin
tabs exchange only transition-begin/completion notifications through
BroadcastChannel, clearing old private views before refreshing the server identity.
The channel contains no identity, credential or token data. When a hidden tab becomes
visible, private views are hidden and caches fenced immediately before CSRF/session
revalidation. When a window that stayed visible regains focus, the session is checked
first, for at most five seconds. The page stays if the same user still has the same role
and merchants, so the click that brought the focus back is not lost. Until the user is
confirmed it keeps its old CSRF token, which the server refuses in any other session.
Any other answer, or none, clears private data. Where BroadcastChannel is unavailable,
focus/visibility revalidation still applies. A
remote transition interrupted before completion requires a reload to reinitialize.
There is no cross-tab distributed lock; the server remains the authority.
The client does not replay saved credentials or renew sessions with a timer. A failed server logout is reported explicitly and still
clears private client views. Reload and retry logout before sharing the browser if
server invalidation could not be confirmed.

A merchant user without an active merchant sees only **Merchant applications**, where they can apply
for one. Application requests send no merchant header, because applications belong to the user.
The page keeps a half-filled application form in memory while the session of a hidden tab is
rechecked, gives it back only to the same user and form, and drops it on submission and at sign-out.
See the [onboarding guide](../docs/merchant-onboarding.md).

**Integration** lets a merchant user create and revoke API keys. The credential is shown once and,
like the setup code, stays in page state only: it is gone when the page is left, the merchant is
changed, the tab was hidden or the session is cleared. See [the API guide](../docs/integration-api.md#portal-keys).
The same page sets up a callback, whose signing secret is treated the same way. Administrators
decide about its address under **Merchant callbacks**. See
[the webhook guide](../docs/webhooks.md#callbacks-to-your-own-computer). It also asks for the address to
which the payer's page leads back, decided under **Return addresses**. See
[the way back](../docs/integration-api.md#the-way-back).

The payment pages offer the seeded customers of the sample merchants, and otherwise the
synthetic customer that KaiPay created with the merchant. Only a merchant without one
needs a customer UUID typed in. The backend validates ownership. Payments remain
simulated.

Component regressions exercise the real session/merchant contexts and query clients
with mock HTTP responses, including the CSRF request sequence, session transitions,
forbidden/unauthenticated errors, role routes and delayed cross-user requests. They
verify frontend behavior; real session cookies, authentication, CSRF enforcement,
merchant isolation and payment processing also require backend/browser integration
checks.

## Pages for the public demo

`VITE_PUBLIC_DEMO=true npm run build` builds the pages for the backend's
[public demo mode](../docs/security.md#public-demo-mode). Without it, which is the
default, the pages are the ordinary ones. In the demo pages a start page with one button
takes the place of the sign-in page, and only the pages that a visitor can use are left:
the checkout, payments, the dashboard and the ledger. Every page says that it is a demo
without real money. The switch only decides what is shown. What a visitor may do is
decided by the backend, so ordinary pages can't open anything there either.
