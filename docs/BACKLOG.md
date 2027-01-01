# Limitations and backlog

Everything known to be missing, simplified or unverified. Nothing here is hidden behaviour: where the code can detect
the situation it reports a diagnostic or refuses to continue. Items are grouped by area; `Planned` names the ticket
that is meant to close it (tickets beyond ODV-003 are provisional). Update this file whenever a gap is found or closed.

**Blocked items** (they need a decision, a document, a file or network access) are collected, with exact steps for the maintainer,
in [BLOCKERS.md](BLOCKERS.md).

**Housekeeping rule:** when a gap is fixed, delete its row here *and* its line in the README's "Known limitations"
section in the same change. When a new gap is found, add it to both.

**Verification summary:** XML output is validated against the official XSDs (`schemas/`) but has never been imported
into eDavki. No importer has been run on a real broker statement. The tax engine computes gains and unit values, but only synthetic cases checked by hand have been run through it; none of its output has been compared with a real declaration or eDavki's own calculation.

## Declarations (ODV-001)

| ID | Gap | Planned |
|---|---|---|
| D-01 | Generated Doh-KDVP/Doh-Div files have never been imported into eDavki or compared with a hand-prepared declaration. Schema-valid ≠ accepted ≠ correct. | ODV-007 (golden files) |
| D-04 | Only the original filing is produced (`DocumentWorkflowID` = `O`). Corrections, self-reports and late submissions are only partly modelled (Doh-Div `selfReport`, `SubseqSubmission` pass-through). | ODV-007 |
| D-06 | Country handling is raw: KDVP wants 3-digit FURS country codes, Doh-Div free-text ISO alpha-2. No code tables or lookup. Whether FURS expects `EL` rather than `GR` for Greece is unconfirmed; `GR` is written. | ODV-004 |
| D-07 | Same-day ordering: purchases are placed before sales because the model has only dates, not times. True FIFO order within a day may differ. | ODV-004 |
| D-09 | Not generated: other eDavki forms (derivatives/CFD Doh-IFI/D_IFI, crypto, rent, ...). Only Doh-KDVP, Doh-Div and Doh-Obr are produced. | ODV-0xx |
| D-12 | Doh-Obr: `OPENDAVKI_INTEREST_TYPE_CODE` has no default. The FURS instructions list 4 (similar financial claims) but do not name broker cash interest (BLOCKERS B2); payer country/address/tax number are not on broker statements and are left out (WARNING INTEREST_PAYER_DETAILS_MISSING). Interest on EU bank deposits belongs on another form (Doh-DHO), which is not produced. | ODV-0xx |
| D-10 | Non-resident filers, partial-year periods and exemption claims (`Remission`) are modelled but untested against real cases. | ODV-007 |
| D-11 | No signing or submission to eDavki; the output is an import file only. Intentional. | — |

## Ledger and adapter framework (ODV-002)

| ID | Gap | Planned |
|---|---|---|
| L-12 | The `SUSPICIOUS_PRICE` thresholds (4× the median split-adjusted price, at least 3 trades) and the 10-day transfer pairing window are heuristics chosen without data; they may miss real errors or flag normal moves. | ODV-005 |
| L-04 | Corporate actions: splits (forward and reverse) and explicit conversions are applied. Mergers with cash, spin-offs, stock dividends, rights, return of capital and the cash for fractional shares after a reverse split are not; they exclude a sold instrument (see C-03). | ODV-0xx |
| L-05 | The instrument master is a user-maintained file (M-01); there is no automatic detection of renamed symbols or changed ISINs, so a conversion must be entered by hand (C-04). | ODV-0xx |
| L-06 | No cash, fee or FX entries in the ledger (only trades, dividends, interest, corporate actions, transfers). | ODV-0xx |
| L-08 | Generic CSV: no decimal comma and no time of day (dates may be `yyyy-MM-dd` or `dd.MM.yyyy`). Decimal commas are ambiguous (`1,234`), so they are not guessed. | when needed |
| L-09 | Statement hashes use raw bytes; fixtures depend on LF line endings (`.gitattributes` enforces it for `*.csv`/`*.json`). | — |
| L-10 | The CI workflow runs and passes (build, tests, browser smoke and a four-artifact app-image matrix); there is still no LICENSE file. | ODV-008 (licence decision, BLOCKERS B5) |

## Interactive Brokers adapter (ODV-003)

| ID | Gap | Planned |
|---|---|---|
| I-01 | IBKR PDF and HTML statements are unsupported; the Flex Query must use XML and the default date format. Cancelled trades in Flex files must be removed by hand. | ODV-003b |
| I-02 | **Neither IBKR adapter has run on a real statement.** Section, column and attribute names come from documented layouts and third-party descriptions; fixtures are synthetic. Anonymized real samples are needed. | with a real file |
| I-03 | Execution rows (`DataDiscriminator` = `Trade`) are skipped when `Order` rows exist; if a real statement differs, trades could be missed or doubled. | with I-02 |
| I-04 | Options, futures, bonds, CFDs, warrants, structured products are skipped with a WARNING (separate tax treatment, not implemented). Forex conversions are ignored. | ODV-0xx |
| I-05 | IBKR corporate-action rows other than forward splits (reverse splits, mergers, spin-offs, ISIN changes) become UNSUPPORTED entries; IBKR's paired removal/addition rows are not translated into SPLIT or CONVERSION. Enter them by hand (docs/corporate-actions.md). | ODV-0xx |
| I-06 | Withholding tax is joined to dividends only by instrument + date + currency. Late reclassifications/refunds fail loudly (`WHT_WITHOUT_DIVIDEND`, `WHT_NET_REFUND`); negative dividend reversals fail (`NEGATIVE_DIVIDEND`). | with I-02 |
| I-07 | Dividend source country falls back to the ISIN prefix, which is the country of issue, not necessarily the paying country. | with I-02 |
| I-08 | Incoming IBKR transfers carry no cost basis or acquisition date. Transfers between two imported accounts are paired automatically (T-04); for a sender that is not imported, the basis can only be added by editing the ledger JSON. No override mechanism exists. | ODV-005 |
| I-09 | Several accounts in one statement: all entries use the first account number (WARNING `MULTIPLE_ACCOUNTS`). | with I-02 |
| I-10 | Securities lending income, debit interest and grant activity are skipped with a WARNING/INFO (other forms or not income). The wording IBKR uses for withholding on credit interest and the list of ignorable sections are not checked against a real statement. | ODV-0xx |
| I-11 | Time of day is dropped; the trade date, not the settlement date, is used. | ODV-004 (D-07) |
| I-12 | US-entity statements identify securities by CUSIP, not ISIN: those instruments stay without ISIN (`MISSING_ISIN`) until the user maps the symbol to an ISIN in the instrument master. No CUSIP/ISIN database. | ODV-0xx |
| I-13 | Trades flagged cancelled (`Ca`) are mapped with a WARNING; matching cancel/rebook pairs are not netted automatically. | with I-02 |
| I-14 | Payment-in-lieu is treated as a dividend with a WARNING; its Slovenian tax treatment is unconfirmed. | ODV-005 |
| I-15 | IBKR's own `Realized P/L` and `Basis` columns are ignored; they could serve as an independent cross-check of our FIFO result. | ODV-005 |

## Exchange rates (ODV-004 groundwork)

| ID | Gap | Planned |
|---|---|---|
| X-04 | The FURS instructions settle the source (Banka Slovenije) and the date (acquisition, disposal, receipt). Not confirmed: using the previous published rate on days without one, and rounding (conversion keeps 12 decimals, unit values are rounded to 8 only when written). | maintainer decision |
| X-05 | The "third source" is a user-supplied CSV (`FILE`), chosen as an assumption (ECB and BSI were the two sources discussed); replace if a different third source was intended. | decision needed |

## Tax engine (ODV-004)

| ID | Gap | Planned |
|---|---|---|
| T-02 | Verified only on synthetic cases computed by hand; never compared with a real broker statement, a real filed declaration, or eDavki's own gain calculation. | ODV-007 |
| T-03 | Sheet representation is an assumption: lots open on 1 January appear as purchase rows with their *remaining* quantity and original date/cost, prior-year sales are omitted, and in-year splits restate all rows into post-split units. Not confirmed to be what FURS expects. | ODV-007 |
| T-04 | Transfer pairing is a heuristic (same quantity, different account, within 10 days). Unpaired outgoing transfers are assumed to leave the portfolio without a taxable event. | ODV-005 |
| T-06 | Doh-Div rows lack payer address and tax number (not in broker statements); payer country is the source-country proxy; the type is 1, or 4 for instruments classed as ETF or fund (the class is a guess, T-08), and interest distributions of funds are not told apart. | ODV-005 |
| T-07 | Only `PLVP` sheets are produced for sold instruments. No short/contract/share/capital-reduction sheets, no per-item foreign tax, no loss transfer; `HasForeignTax` is always false. | ODV-0xx |
| T-08 | `IsFond` is true for ETFs and funds, false for other instruments. Adapters guess the asset class (IBKR: ETF from the instrument type; Trading 212: name suffix); the instrument master overrides it per ISIN. Assumption. | ODV-007 |
| T-09 | Unit values are written with 8 decimals (schema maximum), so quantity × unit value can differ from the exact total by fractions of a cent (e.g. splits or fee shares that do not divide evenly). | ODV-007 |
| T-10 | The first error of an instrument stops processing it, so several independent problems in one instrument need several runs. Prior-year sales of an instrument only matter if it also sells in the report year. | ODV-005 |
| T-11 | 30-day rule: rights and obligations to buy and acquisitions by family members or own companies are not seen, transfers in are not counted as purchases, and one case where the FURS examples disagree is only flagged. Shares held 15 years are flagged (`HOLDING_PERIOD_EXEMPT`) but stay on the sheet. No loss carry-over. | ODV-0xx |

## Audit report (ODV-005)

| ID | Gap | Planned |
|---|---|---|
| A-01 | The audit report is Markdown only and English only; the web interface shows it as plain text. No HTML/PDF, no localisation. | ODV-0xx |

## Sample data

| ID | Gap | Planned |
|---|---|---|
| S-01 | Only one real sample has been seen (a Trading 212 export, not committed); no other broker has a real or officially documented sample. Importers are tested on synthetic fixtures; see docs/sample-data.md for how to obtain verified samples (paper/demo accounts, anonymised donations, open-source test files). | ongoing |

## Trading 212 adapter

| ID | Gap | Planned |
|---|---|---|
| R-01 | Checked against one real export (one EUR account, Jan to Apr 2026), before the dividend, split, fee-column and old-header handling was written: those follow third-party descriptions and synthetic tests only. The net-of-tax reading of `Price / share` on dividends has not been checked against a tax certificate. Other account currencies are untested. | with more real exports |
| R-02 | Trading 212 dates default to the UTC date. `OPENDAVKI_TIMEZONE` converts them (for example `Europe/Ljubljana`), but which zone FURS regards as decisive for a trade near midnight is not confirmed, so the default is unchanged. Maintainer decision, see docs/BLOCKERS.md. | maintainer decision |
| R-03 | Trading 212's own exchange rates and `Total`/`Result` are used only for a plausibility warning; the tax figures use the configured rate source (Banka Slovenije by default). They differ slightly by design. | decision with X-04 |
| R-04 | Gross dividend = shares x price paid + withholding tax, both as exported (rounded), so gross and foreign tax can be off by about a cent per payment. | ODV-007 |
| R-05 | ETF detection for Trading 212 is a name heuristic (`(Acc)`/`(Dist)`); funds without that suffix (for example physical gold ETCs) are treated as shares until corrected in the instrument master (T-08). | ODV-0xx |
| R-06 | Stock distributions, spin-offs, transfers, takeovers paid in shares (sale at 0), return of capital, bonus, demerger and other special dividend types and lending interest are not imported: they block the instrument, fail the row or warn. Sub-unit currencies other than GBX (for example ILA, ZAC) are not converted. | ODV-0xx |

## Corporate actions and instrument master (ODV-006)

| ID | Gap | Planned |
|---|---|---|
| C-01 | A conversion is treated as tax-neutral: lots keep acquisition date and total cost, rows are typed `E`. Not verified against ZDoh-2 or FURS instructions. | ODV-007 |
| C-02 | The sheet of a converted instrument is issued for the final ISIN only. FURS may expect a separate sheet for the old ISIN or different row types. | ODV-007 |
| C-03 | No cash components: mergers with cash, spin-offs, stock dividends, rights, return of capital and cash for fractional shares are not modelled. | ODV-0xx |
| C-04 | Conversions are never inferred and only the generic CSV adapter can express them; no broker adapter translates its own corporate-action rows into them. | ODV-0xx |
| M-01 | The instrument master matches exact ISINs or symbols and is maintained by hand; no instrument database, no fuzzy matching, no per-broker rules. | ODV-0xx |

## Broker profiles (draft importers)

| ID | Gap | Planned |
|---|---|---|
| P-01 | DEGIRO has only met synthetic rows: fee columns, corporate-action pairs (recognised by a missing order number) and description texts are as third parties describe them; German and other headers are not recognised. | with real files |
| P-02 | The profile engine handles one-row-per-event CSV only: no joined files, no multi-row events, no spreadsheets, no PDFs, no values parsed out of free text. | Java adapters per broker |
| P-04 | Brokers without an importer: among others Freedom24, Scalable, Freetrade, flatex and Bitpanda. | docs/BLOCKERS.md |
| P-03 | Revolut has only met synthetic files built from public descriptions: gross dividends need the profit-and-loss statement and are refused without it; a fee is derived from total minus quantity x price; return of capital, bond coupons and cash rewards are warned about and not imported; mergers, position closures and reward shares are UNSUPPORTED; CFDs are refused; P&L statements converted to a base currency do not reconcile. | with a real file |
| P-06 | Trade Republic has only met synthetic rows: tax on a dividend is turned back from euros with the export's own rate (approximate to the cent); what that tax contains for a Slovenian resident is unknown; interest, bonds, derivatives, crypto, free shares and corporate actions other than migrations are not imported. | with a real file |
| P-07 | N26 (Upvest) PDFs: only buy and sell settlements in the layout of two public sale samples; no buy, dividend or corporate-action sample exists here; whether a security is a fund is not stated. | with real files |
| P-08 | eToro has only met a synthetic workbook: still-open positions are priced from eToro's US-dollar amount; partial closes, splits and the translated workbook are refused or not read; CFD, short, leveraged and crypto positions are left out (Doh-IFI is not supported). | with a real file |
| T-12 | Splits missing from Trading 212 exports are added from a built-in list of three (Walmart 2024, NVIDIA 2024, Sony ADR 2024). Any other unlisted split shows up only as `MISSING_PURCHASE_HISTORY`, or not at all while the shares are not sold. | a correction file for splits |
| T-13 | A Trading 212 `Stock distribution` is taken as bought for 0. Whether its receipt is taxable and what its acquisition value is under ZDoh-2 is unverified; scrip dividends that the export does not list cannot be recovered. | confirm with FURS |
| P-09 | Lightyear has only met synthetic rows; whether its interest and fund distributions belong on Doh-Obr / Doh-Div as mapped is unverified. | with a real file |
| P-10 | XTB has only met a synthetic workbook: no ISINs (instrument master needed), `.UK` symbols refused, dividends in XTB's account-currency conversion, overlapping exports may double a partly sold position. | with a real file |
| P-11 | Saxo: trades only, no fees, dividends refused, only the `Trade Date`/`Event` variant of the export. | with a real file |
| P-05 | `describe` can read PDF statements (masked text layout) but there are no PDF adapters; writing one needs a sample layout. PDFBox prints font-cache warnings on first use. | with a PDF layout |

## Web interface (ODV-009)

| ID | Gap | Planned |
|---|---|---|
| U-01 | The interface switches between English and Slovenian, but the audit report and diagnostics from the Java core remain English, and accessibility has not been audited beyond labels, roles and keyboard use. | ODV-0xx |
| U-03 | The browser test (`frontend/e2e/smoke.cjs`) runs in CI with Playwright's Chromium and passes, but only Chromium has been tried; the 64 MB request limit still has no test. | ODV-0xx (remaining: request-limit test) |
| U-05 | App images are unsigned: Windows SmartScreen and macOS Gatekeeper warn on first launch. Code signing/notarization needs certificates and accounts. | when certificates exist |
| U-06 | Only portable app images are produced (zip/tar.gz); no MSI, DMG, deb/rpm, auto-update or desktop-menu installer. | ODV-011 follow-up |
| U-07 | Both browser and JavaFX app images are built and smoke-tested by CI (`paths` for the browser client, the JavaFX smoke flow for the desktop client, Linux under Xvfb), but nobody has opened either UI manually on a real macOS or Linux desktop yet; only the Windows images were smoke-tested locally. | ODV-011/013 verification |
| U-08 | `jpackage` uses its default icon; there is no project logo/icon yet. A third-party notices file is included in the app images. | when the logo is decided |
| U-09 | The JavaFX shell is packaged and smoke-tested on Linux, but real desktop interaction and Linux tray/window-manager behaviour are unverified. The browser client remains the fallback. | ODV-013 verification |
| U-10 | Saved broker profiles live in the settings directory and are listed there, but the import screen still requires choosing a profile file for each import; there is no saved-profile picker. | ODV-0xx |
