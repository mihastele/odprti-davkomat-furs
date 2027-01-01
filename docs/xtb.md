# XTB (`xtb` adapter)

> **Verification status:** built from the workbook layout described by public third-party sources, tested with a synthetic
> workbook only.

Export: **Account history → Excel** report covering everything since the account was opened. Import only the newest full
export (overlapping old exports can count a still-open position twice after part of it is sold).

- `CLOSED POSITION HISTORY` gives a purchase and a sale per position, `OPEN POSITION …` the purchases still held.
- XTB names **no ISIN**: add one per symbol with the [instrument master](instrument-master.md) (`match` = `AAPL.US`).
- The price currency follows the exchange suffix (`.US` USD, `.DE` EUR, `.PL` PLN, …). `.UK` is ambiguous and refused.
- CFDs and short positions are left out with a warning (Doh-IFI is not supported).
- Dividends, withholding tax and free-funds interest come from `CASH OPERATION HISTORY`, in the **account currency** as XTB
  converted them (`BROKER_CONVERTED_DIVIDEND`). The banner must state that currency.
