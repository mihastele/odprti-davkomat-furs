package si.opendavki.broker.lightyear;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.List;
import si.opendavki.broker.BrokerAdapter;
import si.opendavki.broker.Csv;
import si.opendavki.broker.EntryIds;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.SheetTable;
import si.opendavki.broker.StatementSource;
import si.opendavki.ledger.Diagnostic;
import si.opendavki.ledger.DividendPayment;
import si.opendavki.ledger.Instrument;
import si.opendavki.ledger.InterestPayment;
import si.opendavki.ledger.Trade;

/** Lightyear's "Transaction report" CSV. See docs/lightyear.md. */
public final class LightyearAdapter implements BrokerAdapter {
    private static final List<String> HEADER = List.of("Date", "Reference", "Ticker", "ISIN", "Type", "Quantity", "CCY", "Price/share",
            "Gross Amount", "Fee", "Net Amt.", "Tax Amt.");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd/MM/uuuu").withResolverStyle(ResolverStyle.STRICT);
    private static final BigDecimal CENT = new BigDecimal("0.01");

    @Override public String id() { return "lightyear"; }

    @Override public String displayName() { return "Lightyear (transaction report CSV)"; }

    @Override public boolean accepts(StatementSource source) {
        String header = source.text().lines().findFirst().orElse("").replace("\"", "");
        return header.startsWith("Date,Reference,Ticker,ISIN,Type,Quantity,CCY,Price/share");
    }

    @Override public ImportResult read(StatementSource source) {
        ImportResult.Builder out = ImportResult.builder(source, id());
        List<List<String>> cells;
        List<Csv.Row> csv;
        try {
            csv = Csv.parse(source.text(), ',');
        } catch (IllegalArgumentException e) {
            out.diagnostic(Diagnostic.error("UNREADABLE_FILE", "Cannot read " + source.name() + ": " + e.getMessage(), out.ref(1)));
            return out.build(0);
        }
        cells = csv.stream().map(Csv.Row::cells).toList();
        SheetTable table = SheetTable.find(cells, HEADER).orElse(null);
        if (table == null) {
            out.diagnostic(Diagnostic.error("MISSING_COLUMNS", "Not a Lightyear transaction report", out.ref(1)));
            return out.build(0);
        }
        EntryIds ids = new EntryIds("lightyear");
        for (SheetTable.Row row : table.rows()) {
            int line = csv.get(row.line() - 1).line();
            try {
                row(out, ids, line, row);
            } catch (IllegalArgumentException | java.time.DateTimeException e) {
                out.failed(line, "BAD_ROW", "Cannot use the row: " + e.getMessage());
            }
        }
        return out.build(table.rows().size());
    }

    private void row(ImportResult.Builder out, EntryIds ids, int line, SheetTable.Row r) {
        String type = r.get("Type"), currency = r.get("CCY"), reference = r.get("Reference"), isin = r.get("ISIN");
        switch (type) {
            case "Buy", "Sell" -> {
                BigDecimal quantity = number(r, "Quantity").abs(), price = number(r, "Price/share");
                BigDecimal fee = r.get("Fee").isEmpty() ? BigDecimal.ZERO : number(r, "Fee").abs();
                out.mapped(line, new Trade(ids.derive(reference, type, isin, quantity.toPlainString()), id(), id(), date(r), out.ref(line),
                        instrument(r, Instrument.AssetClass.OTHER), type.equals("Buy") ? Trade.Side.BUY : Trade.Side.SELL, quantity, price,
                        currency, fee, currency));
            }
            case "Dividend", "Distribution" -> {
                if (isin.isEmpty()) throw new IllegalArgumentException("a dividend without an ISIN");
                BigDecimal gross = number(r, "Gross Amount"), net = number(r, "Net Amt.");
                BigDecimal tax = r.get("Tax Amt.").isEmpty() ? BigDecimal.ZERO : number(r, "Tax Amt.").abs();
                BigDecimal fee = r.get("Fee").isEmpty() ? BigDecimal.ZERO : number(r, "Fee").abs();
                if (gross.subtract(tax).subtract(fee).subtract(net).abs().compareTo(CENT) > 0) {
                    out.failed(line, "AMOUNT_MISMATCH", "Gross amount minus tax and fee is not the net amount");
                    return;
                }
                out.mapped(line, new DividendPayment(ids.derive(reference, type, isin, gross.toPlainString()), id(), id(), date(r), out.ref(line),
                        instrument(r, type.equals("Distribution") ? Instrument.AssetClass.FUND : Instrument.AssetClass.OTHER), gross, tax,
                        currency, isin.substring(0, 2)));
            }
            case "Interest" -> {
                BigDecimal gross = number(r, "Gross Amount");
                if (gross.signum() <= 0) {
                    out.skipped(line, "NOT_INCOME", "Interest that is not income");
                    return;
                }
                BigDecimal tax = r.get("Tax Amt.").isEmpty() ? BigDecimal.ZERO : number(r, "Tax Amt.").abs();
                out.mapped(line, new InterestPayment(ids.derive(reference, type, gross.toPlainString()), id(), id(), date(r), out.ref(line),
                        gross, tax, currency, "Lightyear", null, "Interest"));
            }
            case "Deposit", "Withdrawal", "Conversion" -> out.skipped(line, "CASH_MOVEMENT", type + " is not a taxable event");
            case "Reward" -> {
                if (!isin.isEmpty()) out.failed(line, "FREE_SHARES", "Shares received as a reward; enter their acquisition value by hand");
                else out.skipped(line, "CASH_REWARD", "A cash reward is not imported", Diagnostic.Severity.WARNING);
            }
            default -> out.failed(line, "UNKNOWN_TYPE", "Unknown transaction type '" + type + "'");
        }
    }

    private static BigDecimal number(SheetTable.Row r, String column) {
        String v = r.get(column).replace(",", "");
        if (v.isEmpty()) throw new IllegalArgumentException("no " + column);
        return new BigDecimal(v);
    }

    private static LocalDate date(SheetTable.Row r) {
        String v = r.get("Date");
        if (v.length() < 10) throw new IllegalArgumentException("no date");
        return LocalDate.parse(v.substring(0, 10), DATE);
    }

    private static Instrument instrument(SheetTable.Row r, Instrument.AssetClass assetClass) {
        String isin = r.get("ISIN"), ticker = r.get("Ticker");
        return new Instrument(isin.isEmpty() ? null : isin, ticker, ticker.isEmpty() ? isin : ticker, assetClass);
    }
}
