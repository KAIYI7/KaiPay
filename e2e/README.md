# Browser tests

These tests click through the real KaiPay in a browser: the built pages, the backend, PostgreSQL and Kafka. Nothing is mocked. CI runs them for every pull request.

| Flow | Installation | Browsers |
| --- | --- | --- |
| Sign in, create a payment, see it authorized, capture it, refund a part, compare the ledger lines | Accounts | Chromium, Firefox, WebKit |
| Another merchant can't see that payment, not even with its address | Accounts | Chromium |
| An administrator sees the diagnostics and can't act as a merchant | Accounts | Chromium |
| After signing out, neither the back button nor an old tab shows data | Accounts | Chromium |
| Switch to Simplified Chinese and back, with an error message in both languages | Accounts | Chromium |
| A payer opens a private link on a small screen, pays once and goes back to the merchant's shop | Accounts | Chromium |
| Every page in the menu of a merchant, in both languages, and of an administrator can be used on a small screen | Accounts | Chromium |
| Public demo: one button gives a shop, then pay, refund, ledger. A second visitor has another shop. | Public demo | Chromium, Firefox, WebKit |
| The same demo on a screen as small as a phone's | Public demo | Chromium, Firefox, WebKit |

## Run them

You need JDK 25, Node.js 22 or newer, and Docker with about 1.2 GB of free memory. From the root of the repository:

```sh
cd backend && sh ./mvnw -DskipTests clean package
cd ../frontend && npm ci
cd ../e2e && npm ci
npm run browsers
npm test
```

On Windows, use `.\mvnw.cmd` instead of `sh ./mvnw`. On Linux, `npm run browsers -- --with-deps` also installs the system libraries that the browsers need. The browsers take about 0.9 GB in `e2e/.browsers`, which Git ignores.

| Command | Does |
| --- | --- |
| `npm test -- accounts` | Only the installation with accounts |
| `npm test -- demo --project=firefox` | Only the public demo in Firefox. Everything after the installation goes to Playwright. |
| `npm test -- clean` | Removes a stack that an interrupted run left behind |
| `npm run check` | Checks the types |

## How it works

- `run.mjs` builds the pages, starts the containers of `compose.yaml` with new random passwords, runs the tests, and removes the containers with their data. Then it does the same for the second installation. The ports are 28280 to 28282 on this computer only. It never touches the development stack.
- Each test makes its own merchants and users with the [operator commands](../backend/README.md#operator-provisioning), and each person in a test has a browser and a network address of their own. So KaiPay's sign-in and demo limits stay as they are, and tests don't share payments.
- The demo runs with the nginx files and the application settings of the [demo server](../deploy/README.md). A small nginx takes Cloudflare's place.
- `expectUsable` checks that a page isn't wider than the screen, and looks for accessibility mistakes with [axe](https://github.com/dequelabs/axe-core): poor contrast, missing names and labels, wrong roles.
- Tests wait for something visible, never for a fixed time. A failed test is not repeated.

## When a test fails

`results/` has a picture of each page, the requests with their status, the logs of the containers, and a recording for each person who signed in or opened the demo. Open one with `npx playwright show-trace results/accounts/tests/<test>/person-1.zip`. CI keeps this folder for seven days.

The results hold no passwords, cookies, keys or private links. Keep it so:

- Run every step with a password or a private link inside `withoutTraces`. The recordings start after the sign-in, and the payer has none, because a recording shows the address of the page.
- Don't call `expectUsable` in a recorded browser while the page shows a key, a code or a password. Its recording has parts of the page.
- Send the tests' own requests with `send`, and compare the status instead of using `toBeOK`. Playwright writes the headers of a failed request into its message.
- Don't switch on Playwright's own `trace` option or another reporter for a run whose results you share.

## What they don't show

- WebKit is the engine of Safari, not Safari itself, and a small screen in a desktop browser is not a phone.
- The certificate is made for the run. Cloudflare, the home connection and the restricted containers of the [public demo](https://kaipay.kybuilds.com) are not part of it.
- Playwright turns off the browsers' memory of whole pages (back/forward cache), so going back from another site always loads KaiPay's page again here.
- axe finds only what a program can see. It doesn't tell whether a page is easy to use with a keyboard or a screen reader.
- They show that these flows work, not that KaiPay is correct in every case. The [backend and frontend tests](../README.md#9-automated-testing-strategy) go further into detail.
