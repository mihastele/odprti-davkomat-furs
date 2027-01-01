# Ledger checks

`opendavki import` and `opendavki check` run `LedgerChecker` on the merged ledger. It never changes the ledger; every
finding is a diagnostic with the statement line it concerns.

| Code | Severity | Meaning |
|---|---|---|
| `MISSING_PURCHASE_HISTORY` | ERROR | A sale or outgoing transfer would make the position at that broker account negative: a purchase or transfer-in is missing. Splits and conversions are applied to positions first. |
| `MISSING_ISIN` | WARNING | Instrument without ISIN; Doh-KDVP needs it and cross-broker matching falls back to the symbol. |
| `CONVERSION_WITHOUT_POSITION` | WARNING | A conversion found no position of the old instrument at that account. |
| `UNSUPPORTED_CORPORATE_ACTION` | WARNING | Anything but a forward split; positions and cost basis may be wrong. |
| `TRANSFER_UNPAIRED` | WARNING | A transfer has no counterpart of the same quantity at another account within 10 days (`TransferPairing`). Import the other broker's statement or supply acquisition date and cost basis. |
| `SUSPICIOUS_PRICE` | WARNING | A trade price is more than 4× above or below the median split-adjusted price of the same instrument and currency (needs at least 3 trades; zero prices are skipped). Usually a split missing from the ledger or a price/quantity unit error. Thresholds are heuristic (BACKLOG L-12). |
| `STATEMENT_GAP` | WARNING | `import` only: two statements of one adapter leave more than 31 days between them (a forgotten export). Not for N26, which issues one document per order. |
| `DIVIDEND_WITHOUT_POSITION` | WARNING | A dividend on an instrument with no shares held at that broker account on that day (sold before the pay date, or a purchase is missing). |
| `POSSIBLE_DUPLICATE` | WARNING | The same trade (broker, instrument, day, side, quantity, price) appears in two statement files under different ids; if it is one fill exported twice, ignore one with the overrides file. |
| `QUANTITY_PRECISION` | WARNING | A quantity has more than 8 decimals, the most the declaration can carry. |

Merging adds `DUPLICATE_ENTRY` (WARNING, repeat dropped) and `CONFLICTING_DUPLICATE` (ERROR, same id but different content).
The tax engine adds its own diagnostics, see [tax-engine.md](tax-engine.md).

`import` also prints the period each statement covers and, with `--strict`, writes no ledger when an ERROR was found.
Ledger corrections: [instrument-master.md](instrument-master.md), [overrides.md](overrides.md).

The tax engine also warns `RATE_JUMP` when an exchange rate it uses differs by more than 25 % from the previous rate of that currency
(a sign of a broken rate file).
