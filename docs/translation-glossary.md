# Languages and glossary

KaiPay's merchant pages and the payer page are available in English and Simplified Chinese. English is the default. The switch is on the sign-in page, on the start page of the public demo, on the setup page, on the payer page and in the top bar, and the choice stays on the device. Administrator pages are in English only.

No Chinese reader has reviewed the translation yet.

## What stays as it is

- Amounts: the same digits, in ringgit (`RM 50.00`).
- Status codes, identifiers, API field and header names, and codes such as `AUTHORIZED` or `INSUFFICIENT_FUNDS`.
- What is stored with a payment or in the ledger: journal descriptions, account names, refund reasons and merchant names.
- The raw API answers in the testing sandbox and the checkout simulator.

Errors are translated by their [stable code](error-codes.md). An error without a known code shows the server's English message.

## Terms

Use one Chinese term for each English one.

| English | Simplified Chinese | Note |
|---|---|---|
| payment | 支付 | |
| merchant | 商户 | |
| customer | 客户 | |
| authorize | 授权 | |
| capture | 请款 | Taking an authorized amount |
| refund | 退款 | |
| payout | 出款 | From KaiPay to the merchant |
| balance | 余额 | |
| in transit | 在途 | |
| fee | 手续费 | |
| ledger | 账本 | |
| journal | 日记账 | |
| debit | 借方 | |
| credit | 贷方 | |
| reconciliation | 对账 | |
| bank settlement | 银行结算 | Only used to say that there is none |
| simulated | 模拟 | Never left out |
| synthetic | 虚构 | Made-up test data |
| decline | 拒绝 | Not 拒付, which means a chargeback |
| reject (by the gateway) | 不受理 | The simulated gateway never accepted the payment |
| gateway | 网关 | |
| acquirer | 收单机构 | |
| checkout | 收银台 | The page. One run through it is 结账 |
| sandbox | 沙箱 | |
| demo | 演示 | The public demo |
| shop | 商店 | Only in the demo's texts for visitors. Elsewhere it is a merchant, 商户 |
| dashboard | 仪表盘 | |
| idempotency key | 幂等键 | |
| conflict | 冲突 | |
| callback | 回调 | |
| return address | 返回地址 | Where the payer's page leads back to |
| delivery | 投递 | Of a webhook |
| endpoint | 端点 | |
| API key | API 密钥 | |
| signing secret | 签名密钥 | |
| credential | 凭据 | |
| revoke (a key) | 吊销 | |
| revoke (an approved address) | 撤销 | |
| withdraw (a request) | 撤回 | |
| reject (a request) | 驳回 | |
| approve | 批准 | |
| administrator | 管理员 | |
| operator | 运维人员 | Runs the KaiPay installation |
| tenant | 租户 | |
| transaction (a payment) | 交易 | |
| transaction (in the database) | 事务 | |
| ringgit | 令吉 | |
| sen | 仙 | |

## Notices about the simulation

These must mean the same in every language.

| English | Simplified Chinese |
|---|---|
| Simulated payments only. | 仅限模拟支付。 |
| No real money movement | 没有真实资金流动 |
| No real money moves | 不会有真实资金流动 |
| No bank transfer and no real money. | 没有银行转账，也没有真实资金。 |
| No bank settlement | 不涉及银行结算 |

## Changing or adding a language

The texts are in `frontend/src/i18n`. `en.tsx` is the source, and its type is the contract: a language with a missing or extra text does not compile. The tests also compare the values inside each text, the error codes and the notices above.

To add a language, write its two files next to `zh-CN.tsx` and `server-zh-CN.ts`, then add it to the lists in `language.tsx` and `frontend/src/utils/formatters.ts`.
