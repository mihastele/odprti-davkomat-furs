# eToro (`etoro` adapter)

> **Verification status:** built from column lists described by public third-party sources and tested with a synthetic
> workbook. It has never read a real statement. eToro has changed these columns often.

## What to export

Portfolio → History → gear → **Account statement**, **from the day the account was opened** to today, as **XLSX**, with the
app in **English**.

## Mapping

- `Closed Positions`: each real share or ETF position gives a purchase (`Open Date`, `Open Rate`) and a sale (`Close Date`,
  `Close Rate`), in the currency `Account Activity` names for the position (`AAPL/USD`).
- Positions still open (`Open Position` rows not closed) are purchases too, because first-in-first-out may count them as sold
  first. Their price is eToro's US-dollar amount per unit (`PRICE_FROM_USD_AMOUNT`).
- `Dividends`: one payment per instrument and day; gross = net + withholding (US dollars).
- `Interest Payment`: Doh-Obr interest.
- CFD, short, leveraged and crypto positions and their dividends are left out with a warning: derivatives belong on Doh-IFI,
  which this tool does not produce.
- A sale with no opening row of its own inside the statement period (likely a partial close) is an error.
- eToro's own FX rates and profit columns are not used.
