# Exchange rates

Foreign-currency amounts must be converted to EUR for the Slovenian declarations. The source is chosen in `.env`
(see [`.env.example`](../.env.example)); real environment variables override the file.

| `OPENDAVKI_FX_SOURCE` | Data | Status |
|---|---|---|
| `BSI` (**default**) | Banka Slovenije's daily list (`dtecbs-l.xml`, from 2007), cached on disk | downloaded live on 2027-01-01 and compared with ECB on sample dates |
| `ECB` | ECB euro foreign exchange reference rates, full history XML (`eurofxref-hist.xml`, from 1999) | downloaded live on 2027-01-01 |
| `FILE` | your CSV with header `date,currency,rate` (rate = foreign units per 1 EUR), path in `OPENDAVKI_FX_FILE` | works offline; the rates are your responsibility |

Rates are "foreign units per 1 EUR"; `Rate.toEur` divides and keeps 12 decimals, leaving rounding to the declaration.
If the source has no rate for a date, `OPENDAVKI_FX_MISSING_DAY=PREVIOUS` (default) uses the latest earlier rate within
`OPENDAVKI_FX_MAX_LOOKBACK_DAYS` (default 7) and the `Rate` records that it did so (`isFallback`, `rateDate`);
`FAIL` stops instead. Downloads are cached in `OPENDAVKI_FX_CACHE_DIR` (refreshed after 12 h or when a newer date is
needed; a stale cache is used if the download fails; data that cannot be parsed is never cached).

```
java -jar backend/cli/target/opendavki.jar fx USD 2024-03-01 100
```

## Why Banka Slovenije is the default

The FURS instructions for Doh-KDVP, Doh-Div and Doh-Obr convert foreign amounts "po tečaju, ki ga objavlja Banka
Slovenije", on the day of acquisition, disposal or receipt. Banka Slovenije republishes the ECB reference rates, so the two
sources agree, with rare exceptions: for NOK on 2025-10-23 it lists 11.8529 where the ECB lists 11.5829. The default
follows the list the instructions name.

Purchases before 2007 are outside the Banka Slovenije history (the tolar was used then): use `ECB` or `FILE` for those.

Still open: the rule for days without a rate (the previous published rate is used) and the rounding rule (BACKLOG X-04).
