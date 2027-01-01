# Revolut (`revolut` adapter)

> **Verification status:** built from public third-party descriptions of the exports and tested only with synthetic files.
> It has never read a real Revolut statement. Check every number against the Revolut app before filing.

## What to export

In the app: **Invest → More → Documents → Stocks**. Download both and import them **together**:

1. **Account statement**, Excel (CSV or XLSX), period **All time**. It has the trades.
2. **Profit and Loss statement**, Excel, for the tax year. It has the ISIN, country, gross dividend and foreign tax.

The consolidated statement and the CFD statement are not read.

## How the two files are joined

- Trades, splits and share movements come from the account statement.
- The ISIN of a ticker comes from any profit-and-loss row that names it (`ISIN_FROM_PNL` records file and line). A ticker
  with several ISINs is an error; a sold ticker with none warns `ISIN_NEEDS_PNL` and the report needs the ISIN from this file
  or the [instrument master](instrument-master.md).
- A dividend is taken from the profit-and-loss row only if ticker, date (or the neighbouring day) and net amount agree with
  the account statement. The entry points at the profit-and-loss line. Without it: `DIVIDEND_NEEDS_PNL`; a different net
  amount: `DIVIDEND_NOT_RECONCILED`. Nothing is estimated.

## Mapping

| Account statement `Type` | Result |
|---|---|
| `BUY - *`, `SELL - *` (older exports `BUY`, `SELL`) | trade at `Price per share`; a fee is the difference between `Total Amount` and quantity × price beyond cent rounding |
| `STOCK SPLIT` | split; `Quantity` is the shares added, so the ratio is computed from the shares held before (needs the full history) |
| `DIVIDEND`, `DIVIDEND TAX (CORRECTION)` | joined as above; a correction and its reversal on one day cancel out |
| `MERGER - *`, `SPIN*`, `POSITION CLOSURE`, `REWARD` with shares | UNSUPPORTED corporate action (the security is left out of the report with an error) |
| `RETURN OF CAPITAL`, `BOND COUPON`, cash `REWARD` | warning, not imported |
| `TRANSFER FROM REVOLUT … UAB` | skipped: a move between Revolut companies |
| `CASH TOP-UP`, `CASH WITHDRAWAL`, `CUSTODY FEE` (and reversal) | skipped |
| anything else | error |

Timestamps ending in `Z` are turned into dates with `OPENDAVKI_TIMEZONE`. Old `dd/mm/yyyy` files are read only if the order of
day and month is certain from the file. Revolut's own `FX Rate` is ignored. Identical rows in overlapping files count once.
