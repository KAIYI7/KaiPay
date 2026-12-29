# KaiPay's documents

New here? Read the [README](../README.md) first, then the [code map](code-map.md).

## See it and run it

| Document | Contains |
| --- | --- |
| [Videos and screenshots](videos-and-screenshots.md) | Five short videos and the main pages |
| [Run KaiPay on your computer](getting-started.md) | What you need, four steps, ports, versions |
| [Walkthrough](local-demo.md) | What to click as a merchant and as an administrator, and which amounts cause which failure |
| [Demo launcher](demo-launcher-policy.md) | The Windows script that starts a local demo, and its rules |

## How it works

| Document | Contains |
| --- | --- |
| [Code map](code-map.md) | A tour of one payment in seven files, and which file answers which question |
| [Architecture](architecture-reality-check.md) | Each part, its source and its limits, with diagrams |
| [Failures and retries](failure-handling-and-retries.md) | Retries, dead letters, and payments that stay unfinished |
| [Ledger](double-entry-ledger.md) | Accounts, fees and balanced entries, with examples |
| [Events](event-catalog.md) | Kafka topics and the content of each event |
| [Security](security.md) | Sign-in, sessions, roles, separation of merchants, limits, several instances, the public demo mode |
| [Error codes](error-codes.md) | The codes in error answers |
| [Trade-offs](engineering-benchmark.md) | Why it is built this way, and what each choice costs |
| [Lessons learned](engineering-journal-lessons-learned.md) | Six problems of distributed systems and how KaiPay handles them |

## Features

| Document | Contains |
| --- | --- |
| [Merchant onboarding](merchant-onboarding.md) | An application that two administrators approve |
| [API for merchants' servers](integration-api.md) | API keys, payments and the payer's page |
| [Webhooks](webhooks.md) | Signed messages to a merchant's server, and how they are tried again |
| [Payouts](payouts.md) | Simulated payouts, item by item |
| [Reconciliation](reconciliation.md) | Reports that compare payments with the simulated bank's records |
| [Accounting audit](internal-accounting-audit.md) | A read-only command that checks the ledger's structure |
| [Languages](translation-glossary.md) | English and Simplified Chinese, and the glossary |

## Evidence

| Document | Contains |
| --- | --- |
| [Testing](testing.md) | The kinds of tests, where to find the proof of a behavior, and mutation testing |
| [Load testing](load-testing.md) | Payments per second on a laptop, what limits them, and what happens when an instance or Redis fails |

## Guides beside the code

[Backend](../backend/README.md) · [Frontend](../frontend/README.md) · [Browser tests](../e2e/README.md) · [Load test](../load-test/README.md) · [Public demo server](../deploy/README.md) · [Experiment with wallet notifications](../experimental-bridge/README.md)
