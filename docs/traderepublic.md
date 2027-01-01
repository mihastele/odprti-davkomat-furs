# Trade Republic (`traderepublic` adapter)

> **Verification status:** built from the layout described by public third-party sources and tested only with synthetic rows.
> It has never read a real export. Check every number against the app before filing.

## What to export

App: **Profile → Account statements → Transaction export → All transactions**. Both known header revisions (quoted with
commas, and semicolons) are read. Import the whole history.

## Mapping

| `type` | Result |
|---|---|
| `BUY`, `SELL`, `SAVINGS_PLAN_EXECUTED` on `STOCK`/`FUND` | trade; `shares x price` must give `amount`; negative `fee` is the fee |
| same on bonds, derivatives, crypto | warning, not imported |
| `DIVIDEND`, `DISTRIBUTION` | gross in the paying currency (`original_amount`); `tax` (euros) is turned back with `fx_rate` |
| reversal plus rebooking of a dividend | the rebooked amounts with the first booking's date (`DIVIDEND_CORRECTED`) |
| `MIGRATION` pair | skipped: not a sale |
| `INTEREST_PAYMENT` | warning, not imported: EU bank interest is not declared on Doh-Obr |
| rewards with shares | error `FREE_SHARES`; rewards in cash: warning |
| `DIVIDEND_EQUIVALENT_PAYMENT` | warning (return of capital) |
| other rows naming a security | UNSUPPORTED corporate action |
| card and cash movements, German tax rows | skipped |

Rows are dated by the `date` column. Rows of a child's (`JUNIOR`) account are left out when the file also has the adult's.
