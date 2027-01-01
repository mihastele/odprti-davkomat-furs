# Tax engine (`si.opendavki.tax`)

`TaxEngine.compute(ledger, year, taxpayer)` turns a ledger into the Doh-KDVP and Doh-Div inputs for one tax year and
an audit trail. CLI: `opendavki report ledger.json --year 2024 --tax-number 12345678`.

> **Verification status:** tested with synthetic cases worked out by hand and, for the 30-day loss rule, with FURS's own
> examples. No result has been compared with eDavki or an assessed declaration. Rules marked *assumption* are not verified
> (see [BACKLOG.md](BACKLOG.md), T-xx, X-xx).
> eDavki computes the declared gains itself from the sheet rows; the gains we print are an audit cross-check.

## Sources

Read on 2027-01-01 from the FURS instructions linked on eDavki and fu.gov.si:

| Rule | Source |
|---|---|
| Foreign amounts are converted at the Banka Slovenije rate of the day of acquisition, disposal or receipt | *Navodilo* for Doh-KDVP, Doh-Div and Doh-Obr; ZDoh-2 arts. 16(6), 98(8), 99(3) |
| F10 (column 10) is "DA" when the loss may reduce the tax base, "NE" when the 30-day rule blocks it | *Navodilo* for Doh-KDVP |
| Which quantities the 30-day rule blocks | FURS, *Dobiček iz kapitala – pravilo navidezne odsvojitve kapitala* (2015) |
| Costs are a flat 1 % of acquisition value plus 1 % of disposal value | ZDoh-2 arts. 98(7), 99(2) (unofficial consolidated text); FURS page on selling securities |
| Gains are tax-free after 15 years of holding (sales from 2022) | eDavki page for Doh-KDVP |
| Dividend type 1 = dividend, 4 = investment fund distribution (other than interest) | *Navodilo* for Doh-Div |
| Interest type codes: 3 = deposits in non-EU banks, 4 = similar financial claims, 7 = fund income paid as interest | *Navodilo* for Doh-Obr |

## What it does

1. **Scope.** Entries after 31 December of the year are ignored. Only instruments with at least one sale in the year are
   processed, so unrelated old data cannot cause errors. Dividends of the year are always processed.
2. **One FIFO pool per instrument (ISIN)**, across all brokers, accounts and years. Lots are ordered by acquisition date.
   Sales consume the oldest lots first; every slice becomes a `LotMatch` (sale line, lot line, quantity, unit cost,
   unit proceeds, gain).
3. **EUR conversion** per entry with the rate of the transaction date from the configured source, Banka Slovenije by default (`docs/fx.md`; weekends
   use the previous rate and say so). Every rate used is recorded (`RateUse`). Gains and unit values keep 12 decimals.
4. **Fees** (`OPENDAVKI_INCLUDE_FEES`, default `false`): left out, because eDavki applies the flat 1 % + 1 % itself and the
   law lists no actual commissions. When switched on, the fee share per unit is added to the purchase cost and deducted from
   the sale value.
5. **Splits, reverse splits and conversions** restate lots (quantity x new/old, unit cost / (new/old)); conversions also move them to the new instrument and carry dates and total cost over. The same action reported by several brokers is applied once. See [corporate-actions.md](corporate-actions.md).
6. **Transfers.** An outgoing and an incoming transfer of the same quantity between different accounts within 10 days are
   paired and change nothing (lots keep their original date and cost). An unpaired incoming transfer needs acquisition
   date and cost basis (`SecurityTransfer.acquisitionDate/costBasisPerUnit`) or its lot has unknown cost and a sale that
   reaches it fails. An unpaired outgoing transfer removes the oldest lots and warns; it is not treated as a sale.
7. **Doh-KDVP sheet** (type `PLVP`, one per sold instrument): lots still open on 1 January (remaining quantity, original
   acquisition date and unit cost), lots that arrived in the year by transfer, the year's purchases and the year's sales,
   all restated into the units valid after the year's splits so the running stock (F8) stays consistent. The sheet's
   final stock is checked against the FIFO pool (`INTERNAL_INCONSISTENCY` if they differ). *Representation is an
   assumption (T-03).*
8. **Doh-Div**: each dividend converted at its payment date, gross and foreign tax separately, never netted with gains.
   Country = source country of the payment (withholding country, else ISIN prefix). Type `4` for instruments classed as ETF
   or fund (WARNING `FUND_DISTRIBUTION`: interest distributions belong on Doh-Obr), otherwise `1`.
9. **30-day rule (art. 97(5))**: a loss does not reduce the tax base as far as the same security was bought within 30 days
   before or after the sale (purchases after year end count). Each replacement share blocks one sold share, in order of sale.
   Loss sales carry F10; a partly blocked sale becomes two rows (`false` and `true`), with WARNING `LOSS_NOT_DEDUCTIBLE`.
   `LOSS_WINDOW_OPEN` asks for statements up to 30 days after a late-December loss. `LOSS_RULE_CHECK` marks the one case the
   FURS examples disagree on (older shares and part of a recent purchase sold together). Not checked: rights and obligations
   to buy, and disposals to family members or to a company you hold 25 % of.
10. **15 years**: a sale that takes shares held that long raises WARNING `HOLDING_PERIOD_EXEMPT`; the rows are not removed.

## Failure behaviour

The first error of an instrument excludes that instrument from the report (`INSTRUMENT_EXCLUDED`); the same for a
dividend (`DIVIDEND_EXCLUDED`). The result is then `complete = false` and the CLI refuses to write XML unless
`--allow-incomplete` is given. Errors: `MISSING_PURCHASE_HISTORY`, `SALE_USES_UNKNOWN_COST`, `UNSUPPORTED_CORPORATE_ACTION`,
`RATE_UNAVAILABLE`, `MISSING_ISIN`, `INVALID_ISIN`, `NEGATIVE_UNIT_VALUE`, `MISSING_COUNTRY`, `CONFLICTING_CONVERSION`, `INTERNAL_INCONSISTENCY`.
Declaration checks (`DeclarationChecker`, run on the finished report): ERRORs `DUPLICATE_SHEET`, `FIELD_TOO_LONG`, `SALE_OUTSIDE_PERIOD`, `SALE_BEFORE_ANY_PURCHASE`, `PURCHASE_AFTER_PERIOD`, `DIVIDEND_OUTSIDE_PERIOD`; WARNINGs `SHEET_WITHOUT_SALE`, `FOREIGN_TAX_EXCEEDS_GROSS`, `FOREIGN_TAX_HIGH`.
Warnings: `CONVERSION_ASSUMED_TAX_NEUTRAL`, `TRANSFER_BASIS_MISSING`, `TRANSFER_OUT_UNPAIRED`, `PAYER_DETAILS_MISSING`, `NAME_TRUNCATED`.

## Outputs of `report`

`kdvp-<year>.xml`, `div-<year>.xml` (validated against the XSDs), `audit-<year>.json` with every lot match, every rate
used, every dividend and every diagnostic, and `audit-<year>.md`, the same trail as a readable report: status banner,
per-instrument summary, each sale with the lots it consumed and the statement line of each, every row of every Doh-KDVP sheet with its stock after the row and statement line (including lots that stay open), dividends, every exchange
rate with its transaction date and rate date, and all errors and warnings. `opendavki audit audit-<year>.json` renders
the Markdown again from the JSON. Money is rounded to cents (`HALF_UP`) and unit values to 8 decimals for reading only;
the JSON keeps 12 decimals.

## Not covered

Other sheet types, per-item foreign tax, loss transfer, time-of-day ordering, corporate actions other than forward
splits, payer address/tax number: see BACKLOG.

## Interest (Doh-Obr)

`InterestPayment` entries of the report year are converted to EUR at the payment date's rate (same lookback rules as dividends) and
written as one `Interest` row each in `obr-<year>.xml`, validated against `Doh_Obr_2.xsd`. Amounts are not netted against dividends
or gains. `OPENDAVKI_INTEREST_TYPE_CODE` fills the optional type field; unset means omitted plus WARNING `INTEREST_TYPE_CODE_UNSET`.
Payer country/address are not on broker statements: WARNING `INTEREST_PAYER_DETAILS_MISSING`. A conversion failure excludes the row
(ERROR `INTEREST_EXCLUDED`, result incomplete). Whether and how this interest must be declared is unverified (BACKLOG D-12).
