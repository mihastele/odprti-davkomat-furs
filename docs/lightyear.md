# Lightyear (`lightyear` adapter)

> **Verification status:** built from the columns described by public third-party sources, tested with synthetic rows only.

Export: app or web **Activities → download → CSV** ("Transaction report"), from the opening of the account.

| `Type` | Result |
|---|---|
| `Buy`, `Sell` | trade at `Price/share` in `CCY`, `Fee` as fee |
| `Dividend`, `Distribution` | gross `Gross Amount`, tax `Tax Amt.`; gross − tax − fee must give `Net Amt.` |
| `Interest` | Doh-Obr interest |
| `Deposit`, `Withdrawal`, `Conversion` | skipped |
| `Reward` | shares: error; cash: warning |
