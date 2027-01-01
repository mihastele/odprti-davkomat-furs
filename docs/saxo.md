# Saxo (`saxo` adapter)

> **Verification status:** built from the column list described by public third-party sources, tested with a synthetic
> workbook only.

Export: Profile → **Transaction overview → Export → Excel**, whole history. **Trades only.**

- `Trade` rows with an `Event` such as `Buy 3 @ 190.00 USD` become trades (no fee is listed).
- Dividends are an error (`DIVIDEND_UNSUPPORTED`): how Saxo shows the tax on them is not known. Declare them by hand.
- Corporate actions are UNSUPPORTED; cash amounts warn.
