# DEGIRO (`degiro` adapter)

> **Verification status:** built from headers described by public third-party sources and tested with synthetic rows. It has
> never read a real export.

## What to export

From the Inbox/Activity menu, both as **CSV**, from the opening of the account: **Transactions** (trades) and **Account
statement** (dividends and withholding tax). Import all files together. English, Dutch and Spanish headers are recognised
(Portuguese for the account statement); descriptions of dividends in English, Dutch, Spanish and Portuguese.

## Mapping

| Export | Row | Result |
|---|---|---|
| Transactions | execution | trade in the product's currency; all fee columns summed, in EUR; `GBX` becomes GBP |
| Transactions | sale and purchase with no order number and no fee, same time and value, same ISIN | split |
| Transactions | the same with different ISINs | UNSUPPORTED corporate action |
| Transactions | price 0 | UNSUPPORTED corporate action |
| Account | `Dividend`, `Fund Distribution`, `Dividend Tax` | `DividendPayment` per instrument, value date and currency |
| Account | interest | warning, not imported |
| Account | trades, fees, currency conversion, cash | skipped |
| Account | anything else | warning |
