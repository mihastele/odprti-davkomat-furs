# Trading 212 adapter (`trading212`)

Reads the **History export (CSV)** from Trading 212 (History → Export). One file covers at most one year; import several
files together with `opendavki import a.csv b.csv -o ledger.json` (overlaps are de-duplicated by the export's order ids).
Other formats (PDF statements, API) are not supported.

> **Verification status.** The layout and the arithmetic below were checked against one real export (217 rows, one EUR
> account, January to April 2026, stocks and ETFs on several exchanges). All 217 rows were accounted for, and for every one
> of the 205 trades and 11 dividends Trading 212's own `Total` agreed with the adapter's reading. That file is *not* in the
> repository (it is real personal data); `backend/brokers/trading212/src/test/resources/fixtures/history-basic.csv` is a
> synthetic file with the same structure and quirks. Tax outcomes (FIFO, rates, fees) are as unverified as for any broker,
> see [tax-engine.md](tax-engine.md).
>
> **Dividend rule corrected (2027-01).** The adapter used to take shares × price as the gross dividend. That price is net of
> withholding tax, so gross was understated. The check against the real file could not see this, because `Total` is net
> too. The net-price rule comes from third-party parsers and notes on real exports and from comparing public export rows
> with the declared dividend (Union Pacific Q4 2023: declared 1.30 USD, exported 1.11 = 1.30 × 0.85, rounded). It has not
> been checked against a broker tax certificate. Older export layouts, split pairing and the extra fee columns are built
> from the same third-party descriptions and have only synthetic tests.

## Columns

Looked up by name, so order and extra columns do not matter: `Action`, `Time (UTC)` (or `Time`), `ISIN`, `Ticker`, `Name`,
`Notes`, `ID`, `No. of shares`, `Price / share`, `Currency (Price / share)`, `Exchange rate`, `Result`, `Currency (Result)`,
`Total`, `Currency (Total)`, `Withholding tax`, `Currency (Withholding tax)`, `Currency conversion fee`,
`Currency (Currency conversion fee)`, and the cost columns `Transaction fee`, `Finra fee`, `Stamp duty reserve tax`,
`Stamp duty`, `French transaction tax`, `PTM levy`. Old exports that put the currency in the header (`Total (EUR)`) are read
too. Any other column holding a value raises WARNING `UNKNOWN_COLUMN`.

## Mapping

| Action | Result |
|---|---|
| `Market/Limit/Stop/Stop limit buy/sell` | `Trade`. Price and currency stay as in the export (the tax engine converts with the configured rate source, not Trading 212's rate); fee = the cost columns added up (a second currency: WARNING `FEE_NOT_INCLUDED`); id = the export's `ID`, or derived from the content when the id is empty or repeated. A sale at price 0 is an ERROR `ZERO_PRICE_SALE`. |
| `Dividend (Dividend)`, `(Ordinary)`, `(Dividends paid by us corporations)`, `(Dividends paid by foreign corporations)` | `DividendPayment`: gross = shares × `Price / share` (paid per share, after tax) **+** `Withholding tax`, both in the dividend currency; source country = ISIN prefix. |
| `Dividend (Dividend manufactured payment)` | same, plus WARNING `PAYMENT_IN_LIEU` (paid instead of a dividend on lent shares). |
| other `Dividend (...)` (return of capital, bonus, ...) | skipped, WARNING `UNSUPPORTED_DIVIDEND_TYPE` |
| `Deposit`, `Withdrawal`, `Currency conversion`, `Card debit/credit/refund`, `Result adjustment`, `Spending cashback`, `New card cost` | skipped, INFO `CASH_MOVEMENT` |
| `Interest on cash` | `InterestPayment` (Doh-Obr) from `Total`, payer "Trading 212"; negative amount fails the row (`NEGATIVE_INTEREST`) |
| other `interest` actions (lending), `Dividend adjustment` | skipped, WARNING `UNSUPPORTED_ACTION` |
| `Stock split close` + `Stock split open` | one `SPLIT`; the close row is the position before, the open row the position after. An unpaired row is `CorporateAction` UNSUPPORTED |
| `Stock distribution` (price 0) | purchase at 0, WARNING (see below) |
| `Spin off`, `Transfer in/out`, `Equity rights` | `CorporateAction` UNSUPPORTED: the tax engine excludes a sold instrument |
| any other action | ERROR `UNKNOWN_ACTION` |

Semantics found in the real file:

- **Trades.** `Exchange rate` is price-currency units per EUR. `Total` (account currency) is shares × price / rate **plus**
  the conversion fee for buys and **minus** it for sells. The adapter recomputes this as a plausibility check and raises
  WARNING `TOTAL_MISMATCH` if it differs by more than 0.02; it never changes the entry.
- **Pence.** `GBX` prices are pence; the adapter converts to `GBP` (÷ 100) because rates are published for GBP.
- **Dividends.** `Price / share` is what was paid per share after withholding tax. `Exchange rate` is EUR per
  dividend-currency unit (the inverse of the trade convention) or `Not available`; `Total` is the **paid** (net) dividend in
  EUR, checked within 0.01 when a rate is given (WARNING `TOTAL_MISMATCH`). `Withholding tax` is in the dividend currency and
  appears rounded to cents, so gross can differ from the declared amount by about a cent. A non-zero negative value or a
  different currency fails the row (`NEGATIVE_WITHHOLDING`, `WITHHOLDING_CURRENCY`).
- **Instruments** are identified by ISIN. One ISIN can appear under several tickers and listing currencies (for example a
  fund listed in GBP and EUR); they are one instrument. Names ending in `(Acc)` or `(Dist)` are treated as ETFs.
- **Dates** are the UTC date of the `Time (UTC)` column.
- CFD account exports (a `RecordType` column) are refused with `CFD_EXPORT`.

## Partial exports

A file that covers only part of your history will fail the ledger check `MISSING_PURCHASE_HISTORY` for every sale whose
purchase is in an earlier export. That is intended: import all exports from the first purchase onwards before running
`report`.

## Gaps in the export that are filled in

- **Unlisted splits:** some exports (2024) list no splits. Walmart (3:1, 2024-02-26), NVIDIA (10:1, 2024-06-10) and the Sony
  ADR (5:1, 2024-10-08) are added when the file holds an earlier trade of the share (`SPLIT_ADDED`).
- **`Stock distribution`:** the shares are taken as bought for 0 (`STOCK_DISTRIBUTION_ZERO_COST`). This is conservative for
  the gain and unverified for the tax treatment of receiving them.
