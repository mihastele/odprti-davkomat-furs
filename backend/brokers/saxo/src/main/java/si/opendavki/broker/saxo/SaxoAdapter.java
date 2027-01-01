package si.opendavki.broker.saxo;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import si.opendavki.broker.BrokerAdapter;
import si.opendavki.broker.EntryIds;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.SheetTable;
import si.opendavki.broker.StatementSource;
import si.opendavki.broker.XlsxSheets;
import si.opendavki.ledger.CorporateAction;
import si.opendavki.ledger.Diagnostic;
import si.opendavki.ledger.Instrument;
import si.opendavki.ledger.Trade;

/** Saxo's "Transactions" Excel export: trades only. Dividends fail, because how tax is shown is not known. See docs/saxo.md. */
public final class SaxoAdapter implements BrokerAdapter {
    private static final List<String> HEADER = List.of("Trade Date", "Type", "Instrument", "Instrument ISIN", "Instrument currency", "Event");
    private static final Pattern TRADE = Pattern.compile("(Buy|Sell) (-?[\\d,]+(?:\\.\\d+)?) @ ([\\d,]+(?:\\.\\d+)?) ([A-Z]{3})");
    private static final DateTimeFormatter DATE = new DateTimeFormatterBuilder().parseCaseInsensitive()
            .appendPattern("dd-MMM-uuuu").toFormatter(Locale.ENGLISH);

    @Override public String id() { return "saxo"; }

    @Override public String displayName() { return "Saxo (transactions XLSX, trades only)"; }

    @Override public boolean accepts(StatementSource source) {
        if (!XlsxSheets.isXlsx(source.content())) return false;
        try {
            return XlsxSheets.read(source.content()).values().stream().anyMatch(s -> SheetTable.find(s, HEADER).isPresent());
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    @Override public ImportResult read(StatementSource source) {
        ImportResult.Builder out = ImportResult.builder(source, id());
        SheetTable table;
        try {
            table = XlsxSheets.read(source.content()).values().stream().flatMap(s -> SheetTable.find(s, HEADER).stream()).findFirst()
                    .orElseThrow(() -> new IOException("not a Saxo transactions export"));
        } catch (IOException e) {
            out.diagnostic(Diagnostic.error("UNREADABLE_FILE", "Cannot read " + source.name() + ": " + e.getMessage(), out.ref(1)));
            return out.build(0);
        }
        EntryIds ids = new EntryIds("saxo");
        for (SheetTable.Row row : table.rows()) {
            try {
                row(out, ids, row);
            } catch (IllegalArgumentException | java.time.DateTimeException e) {
                out.failed(row.line(), "BAD_ROW", "Cannot use the row: " + e.getMessage());
            }
        }
        return out.build(table.rows().size());
    }

    private void row(ImportResult.Builder out, EntryIds ids, SheetTable.Row r) {
        String type = r.get("Type"), event = r.get("Event"), isin = r.get("Instrument ISIN");
        Matcher trade = TRADE.matcher(event);
        if (type.equals("Trade") && trade.matches()) {
            BigDecimal quantity = number(trade.group(2)).abs();
            Trade.Side side = trade.group(1).equals("Buy") ? Trade.Side.BUY : Trade.Side.SELL;
            out.mapped(r.line(), new Trade(ids.derive(r.get("Order ID"), date(r).toString(), isin, event), id(), id(), date(r), out.ref(r.line()),
                    instrument(r), side, quantity, number(trade.group(3)), trade.group(4), BigDecimal.ZERO, trade.group(4)));
        } else if (event.toLowerCase(Locale.ROOT).contains("dividend")) {
            out.failed(r.line(), "DIVIDEND_UNSUPPORTED", "Saxo dividend of " + r.get("Instrument") + " on " + r.get("Trade Date")
                    + " is not read (how its tax is shown is not known); declare it from Saxo's dividend statement");
        } else if (type.equals("Corporate action")) {
            out.mapped(r.line(), new CorporateAction(ids.derive("CA", date(r).toString(), isin, event), id(), id(), date(r), out.ref(r.line()),
                    instrument(r), CorporateAction.Type.UNSUPPORTED, null, null, "Saxo: " + event));
        } else if (type.equals("Cash amount")) {
            out.skipped(r.line(), "CASH_AMOUNT", "Cash amount '" + event + "' is not imported; check that it holds nothing to declare",
                    Diagnostic.Severity.WARNING);
        } else {
            out.failed(r.line(), "UNKNOWN_TYPE", "Cannot read '" + type + "' / '" + event + "'");
        }
    }

    private static Instrument instrument(SheetTable.Row r) {
        String isin = r.get("Instrument ISIN"), symbol = r.get("Instrument Symbol"), name = r.get("Instrument");
        return new Instrument(isin.isEmpty() ? null : isin, symbol.isEmpty() ? name : symbol, name, Instrument.AssetClass.OTHER);
    }

    private static LocalDate date(SheetTable.Row r) {
        String v = r.get("Trade Date");
        if (v.matches("\\d{5}(\\.\\d+)?")) return LocalDate.of(1899, 12, 30).plusDays(new BigDecimal(v).longValue());
        return LocalDate.parse(v, DATE);
    }

    private static BigDecimal number(String v) {
        return new BigDecimal(v.replace(",", ""));
    }
}
