<img src="frontend/public/logo.svg" alt="KaiPay logo" width="72" height="72">

# KaiPay

[![CI](https://github.com/KAIYI7/KaiPay/actions/workflows/ci.yml/badge.svg?branch=master)](https://github.com/KAIYI7/KaiPay/actions/workflows/ci.yml)
![Java 25](https://img.shields.io/badge/Java-25-orange.svg)
![Spring Boot 4.1](https://img.shields.io/badge/Spring%20Boot-4.1-green.svg)
![PostgreSQL 16](https://img.shields.io/badge/PostgreSQL-16-blue.svg)
![Apache Kafka 4.2](https://img.shields.io/badge/Apache%20Kafka-4.2-black.svg)
![React 18](https://img.shields.io/badge/React-18-61dafb.svg)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

KaiPay is a simulated payment platform: a shop takes payments, refunds them, and sees each one in a double-entry ledger. It is a portfolio project in Java and Spring Boot, with PostgreSQL, Kafka and React, and the bank is simulated too, so no real money moves.

**[Try the demo](https://kaipay.kybuilds.com)** without an account: one button gives you a made-up shop of your own. It runs on a single computer, so it can be offline, and everything in it is deleted every night.

**Watch:** [how it works inside (2:33)](https://youtu.be/PY0rIkNpsR0) · [paying a restaurant share from another app (1:22)](https://youtu.be/oS5BfM3TRqU) · [all videos and screenshots](docs/videos-and-screenshots.md)

![KaiPay's dashboard with a merchant's balance, fees, refunds and latest payments, all made up](docs/screenshots/dashboard.jpg)

## What is interesting here

1. **A request sent twice creates one payment.** Ten requests with the same idempotency key at the same moment still create only one.
   [Test](backend/src/test/java/com/lky/kaipay/payment/PaymentIntegrationTest.java)
2. **Refunds can't exceed the payment.** Ten refunds of RM20 at once on a payment of RM100: exactly five succeed, and debits equal credits in every journal.
   [Test](backend/src/test/java/com/lky/kaipay/ledger/service/LedgerFinancialInvariantsIntegrationTest.java) · [How the ledger works](docs/double-entry-ledger.md)
3. **A payment and its event are saved together.** One database transaction stores both (transactional outbox). If Kafka can't be reached, the event waits in PostgreSQL and is sent later.
   [Code: one transaction](backend/src/main/java/com/lky/kaipay/payment/service/PaymentService.java) · [Test: both are stored, or neither](backend/src/test/java/com/lky/kaipay/payment/PaymentIntegrationTest.java) · [Test: Kafka can't be reached](backend/src/test/java/com/lky/kaipay/outbox/service/OutboxRetryIntegrationTest.java)
4. **Payments that an outage interrupted are picked up again.** After three failed attempts, KaiPay sends the original event again, at most three times. If the simulated bank has not answered yet, it does so only within 24 hours, and no longer once the bank was asked three times.
   [Test: real outages](backend/src/test/java/com/lky/kaipay/integration/PaymentRecoveryOutageIntegrationTest.java) · [Test: the limits](backend/src/test/java/com/lky/kaipay/payment/recovery/PaymentRecoveryIntegrationTest.java) · [All rules](docs/failure-handling-and-retries.md#payments-that-stay-unfinished)
5. **Measured, not guessed.** On a laptop, a larger outbox batch (not the default) raised one instance from 14 to 27 payments per second. Adding a second instance instead gave about the same. In one run at 4 payments per second, one of two instances crashed: every accepted payment was still finished, the slowest after 49 seconds.
   [Results, method and limits](docs/load-testing.md)
6. **The tests are tested too.** Mutation testing puts small mistakes into the code. In eleven core classes, the unit tests now notice 291 of 323 (90%), up from 76%.
   [Results and what they don't show](docs/testing.md#do-the-tests-notice-mistakes)

Also here: a payment page for a merchant's own customers, API keys, signed webhooks, merchant applications that two administrators approve, simulated payouts, and merchant pages in English and Chinese.

## How it fits together

```mermaid
flowchart LR
    Merchant["Merchant's<br/>browser or server"] --> API
    API -->|"payment + event"| DB[("PostgreSQL")]
    DB --> Publisher["Outbox<br/>publisher"]
    Publisher --> Kafka[["Kafka"]]
    Kafka --> Consumer["Payment<br/>consumer"]
    Consumer <--> Bank["Simulated<br/>bank"]
    Consumer -->|"result"| DB
    %% Empty space, so that GitHub's zoom buttons don't cover the last box
    Bank ~~~ Space[" "]
    style Space fill:none,stroke:none
```

The API, the publisher, the consumer and the simulated bank are one Spring Boot application. The API answers as soon as the payment is stored. The bank is asked in the background, with up to three attempts. A capture or refund is saved together with its ledger entries. With Redis, which is optional, two instances share sign-ins and limits.

The [code map](docs/code-map.md) follows one payment through seven files. The [architecture page](docs/architecture-reality-check.md) has the details of each part.

## Run it

You need JDK 25, Node.js 22 or newer, and Docker.

```sh
git clone https://github.com/KAIYI7/KaiPay.git
cd KaiPay
docker compose up -d

cd backend
sh ./mvnw clean package -DskipTests
java -jar target/KaiPay-0.0.1-SNAPSHOT.jar --spring.profiles.active=local
```

There is no default login, so [create an account](docs/getting-started.md#3-create-an-account). Then start the pages in another terminal, from the root of the repository, and open `http://localhost:28081`:

```sh
cd frontend
npm ci
npm run dev
```

[Getting started](docs/getting-started.md) has the same steps with more detail: ports, versions, and what differs on Windows.

<a id="9-automated-testing-strategy"></a>

## How it is tested

Every pull request runs these tests:

- **Backend:** unit tests, and integration tests with real PostgreSQL, Kafka and Redis in containers.
- **Frontend:** the pages with mocked answers.
- **Browser:** the whole application in Chromium, and the main flows also in Firefox and WebKit.
- **Experimental bridge:** the [separate experiment with wallet notifications](experimental-bridge/README.md), which KaiPay does not use.

The load test and mutation testing run on request. [Testing](docs/testing.md) says how to run each of them, and which test proves what.

## Limits

- **The bank is simulated** and shares KaiPay's database. Nothing here shows how a real bank would behave.
- **Kafka can deliver an event twice.** KaiPay recognizes the repeat, so the payment is authorized once.
- **A payment can stay "processing".** If the simulated bank never answers, KaiPay doesn't guess the result.
- **The measurements are from one laptop**, with one database and one Kafka broker. They were made before two later fixes, for broken database connections and for unfinished payments.
- **API keys, webhooks and payment links are off by default.** Webhooks and payment links work only on the same computer.
- **The demo shows only payments, refunds and the ledger**, and it can be offline at any time.

## More

[All documents](docs/README.md) · [Security](docs/security.md) · [Failures and retries](docs/failure-handling-and-retries.md) · [API for merchants' servers](docs/integration-api.md) · [How the demo server runs](deploy/README.md) · [Trade-offs](docs/engineering-benchmark.md)

[MIT License](LICENSE)
