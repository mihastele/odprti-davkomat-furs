# Interactive Brokers adapters (`ibkr-flex`, `ibkr`)

Use **one** of the two formats for all files of an import; mixing them is an error (`IBKR_FORMATS_MIXED`), because they
number transactions differently and the same trade would be counted twice. Flex Query XML is the better one: it has ISINs.

## Flex Query XML (`ibkr-flex`)

> **Verification status: not validated against a real statement**; built from IBKR's attribute names as described by public
> third-party sources and tested with synthetic files.

Client Portal: Performance & Reports → Flex Queries → new **Activity Flex Query**, format XML, default date format.
Sections (all fields): Account Information, Trades (**Executions**), Corporate Actions, Cash Transactions (detail),
Financial Instrument Information, Transfers. One query covers at most 365 days: run it for **every year** since the account
was opened, include closed and migrated accounts, and import all files together.

| Record | Result |
|---|---|
| Trade, `EXECUTION`, asset `STK`/`FUND` | trade; fee = commission plus transaction taxes; a credit is `COMMISSION_REBATE`; id = `transactionID` |
| Trade, `CASH` / other assets / cancellations | skipped (forex) / warning / error `CANCELLED_TRADE` |
| CashTransaction dividends and withholding | joined by account, ISIN, pay date and currency, across files |
| CashTransaction broker interest and its withholding | `InterestPayment`, joined by account, currency and month |
| CorporateAction `FS`, `RS`, `FI` | split; with a new ISIN, a conversion (rows paired by `actionID`), ratio from "SPLIT a FOR b" |
| other CorporateAction types | UNSUPPORTED |
| Transfer of securities | `SecurityTransfer` without cost basis |

## Activity Statement CSV (`ibkr`)

Reads the **Activity Statement in CSV format** (IBKR Client Portal: Performance & Reports → Statements → Activity → CSV).
PDF and HTML statements are not supported.

> **Verification status: not validated against a real statement.** The adapter was written from IBKR's documented
> layout and the fixture `backend/brokers/ibkr/src/test/resources/fixtures/activity-basic.csv` is synthetic. Before
> relying on it, run it on your own statements and compare every trade, dividend and withholding line; send anonymized
> real samples so they become regression fixtures (see [BACKLOG.md](BACKLOG.md), I-02).

## Format handling

Lines look like `Section,RowType,...`. A `Header` row names the columns of the `Data` rows after it, so every field is
looked up **by column name**; column order and extra columns do not matter. A row whose cell count does not match its
header fails with `COLUMN_COUNT` (relevant sections) rather than being guessed at.

## Mapping

| Section | Result |
|---|---|
| Trades, asset category `Stocks` (stocks and ETFs) | `Trade`. Sign of `Quantity` gives BUY/SELL, `T. Price` is the unit price, `Comm/Fee` the fee in the trade currency (IBKR writes charges as negative numbers; a positive value is a rebate, recorded as no fee with WARNING `COMMISSION_REBATE`). Date is the trade date (time dropped). Thousands separators in quantities (`1,000`) are accepted. |
| Trades, `DataDiscriminator` `Order` | mapped. `Trade` (execution) rows are skipped as `EXECUTION_DETAIL` **only if** the file also has `Order` rows (avoids double counting); `ClosedLot`/`Wash Sale` rows are `LOT_DETAIL`. |
| Trades, `Forex` | skipped, `FOREX_TRADE` (INFO) |
| Trades, other categories (options, futures, bonds, CFDs, ...) | skipped with WARNING `UNSUPPORTED_ASSET_CATEGORY` |
| Trade with code `Ca` | mapped, WARNING `CANCELLED_TRADE` |
| Dividends / Payment In Lieu Of Dividends | `DividendPayment`. Rows with the same instrument, date and currency are summed into one entry (extra rows: `DIVIDEND_ROWS_MERGED`). Payments in lieu add WARNING `PAYMENT_IN_LIEU`. Net-negative or net-zero groups fail / are skipped explicitly. |
| Withholding Tax | joined to the dividend with the same instrument, date and currency (`WITHHOLDING_JOINED`). No matching dividend → ERROR `WHT_WITHOUT_DIVIDEND`; net refund → ERROR `WHT_NET_REFUND`. |
| Corporate Actions, forward split (`Split N for M`, N > M, quantity > 0) | `CorporateAction` SPLIT |
| Corporate Actions, anything else (reverse split, merger, spin-off, ISIN change, ...) | `CorporateAction` UNSUPPORTED; `LedgerChecker` warns |
| Transfers, `Stocks` | `SecurityTransfer` IN/OUT; incoming transfers get WARNING `TRANSFER_IN_NO_COST_BASIS` |
| Interest (credit lines) | `InterestPayment` for Doh-Obr, payer = broker name from the Statement section; debit interest skipped (INFO `DEBIT_INTEREST`); Total rows skipped. `Withholding Tax` lines "on Credit Interest" are joined to the interest of the same currency and month; without it they fail (`WHT_WITHOUT_INTEREST`). Fixture is synthetic: unverified against a real statement |
| Summaries, balances, legends | skipped, INFO `NOT_TAX_RELEVANT` |
| any other section | skipped, WARNING `UNKNOWN_SECTION` |
| Securities lending, grants | skipped, WARNING `UNSUPPORTED_SECTION` (separate tax forms) |
| `Total` / `SubTotal` rows | skipped, `TOTAL_ROW` |
| Everything else (NAV, cash report, open positions, ...) | skipped, `NOT_TAX_RELEVANT`; `Statement`, `Account Information`, `Financial Instrument Information` are `METADATA` |

Instrument identity: ISIN from `Financial Instrument Information` (`Security ID`) or from the `SYMBOL(ISIN)` prefix of
dividend/corporate-action descriptions. Statements from US entities may carry CUSIPs instead; those instruments stay
without ISIN and the checker warns `MISSING_ISIN`.

Dividend source country: from `- XX Tax` in the withholding description, else the first two letters of the ISIN
(country of issue, which is a proxy, not the paying country). Trade and dividend ids are derived from content (IBKR
Activity Statements carry no transaction id), so re-importing an overlapping statement de-duplicates.

Every line of the file ends as mapped, skipped (reason in a diagnostic) or failed (ERROR); the adapter cannot return a
result that lost a row.
