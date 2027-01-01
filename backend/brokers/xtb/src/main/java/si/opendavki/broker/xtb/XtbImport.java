package si.opendavki.broker.xtb;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import si.opendavki.broker.EntryIds;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.SheetTable;
import si.opendavki.ledger.Diagnostic;
import si.opendavki.ledger.DividendPayment;
import si.opendavki.ledger.Instrument;
import si.opendavki.ledger.InterestPayment;
import si.opendavki.ledger.Trade;

/**
 * Trades come from the position sheets (price in the instrument's currency), income from the cash operations (amounts in
 * the account currency). The workbook names no ISIN and no instrument currency, so the currency follows the exchange
 * suffix of the symbol and anything ambiguous is refused.
 */
final class XtbImport {
    private static final Map<String, String> CURRENCIES = Map.ofEntries(Map.entry("US", "USD"), Map.entry("DE", "EUR"),
            Map.entry("FR", "EUR"), Map.entry("NL", "EUR"), Map.entry("ES", "EUR"), Map.entry("IT", "EUR"), Map.entry("BE", "EUR"),
            Map.entry("FI", "EUR"), Map.entry("PT", "EUR"), Map.entry("PL", "PLN"), Map.entry("CH", "CHF"), Map.entry("SE", "SEK"),
            Map.entry("NO", "NOK"), Map.entry("DK", "DKK"), Map.entry("CZ", "CZK"));
    private static final DateTimeFormatter DOTTED = DateTimeFormatter.ofPattern("dd.MM.uuuu").withResolverStyle(ResolverStyle.STRICT);
    private static final Pattern TAX_RATE = Pattern.compile("\\bWHT\\b");

    private record Cash(int line, String type, LocalDate date, String symbol, BigDecimal amount) {}

    private final ImportResult.Builder out;
    private final EntryIds ids = new EntryIds("xtb");
    private int offset, rows;
    private String accountCurrency;

    XtbImport(ImportResult.Builder out) {
        this.out = out;
    }

    ImportResult run(Map<String, List<List<String>>> sheets) {
        for (Map.Entry<String, List<List<String>>> sheet : sheets.entrySet()) {
            String name = sheet.getKey().trim();
            if (name.startsWith("CLOSED POSITION HISTORY") && !name.endsWith(" MT")) positions(sheet.getValue(), true);
            else if (name.startsWith("OPEN POSITION")) positions(sheet.getValue(), false);
            else if (name.equals("CASH OPERATION HISTORY")) cash(sheet.getValue());
            offset += sheet.getValue().size();
        }
        return out.build(rows);
    }

    private void positions(List<List<String>> sheet, boolean closed) {
        SheetTable table = SheetTable.find(sheet, List.of("Position", "Symbol", "Type", "Volume", "Open time", "Open price")).orElse(null);
        if (table == null) return;
        for (SheetTable.Row r : table.rows()) {
            if (r.get("Symbol").isEmpty()) continue; // totals line
            int line = offset + r.line();
            rows++;
            try {
                position(line, r, closed);
            } catch (IllegalArgumentException | java.time.DateTimeException e) {
                out.failed(line, "BAD_ROW", "Cannot use the row: " + e.getMessage());
            }
        }
    }

    private void position(int line, SheetTable.Row r, boolean closed) {
        String symbol = r.get("Symbol");
        if (!r.get("Type").equalsIgnoreCase("BUY") || positive(r, "Margin") || !positive(r, "Purchase value")) {
            out.skipped(line, "DERIVATIVE_POSITION", symbol + " is a CFD or short position; derivatives go on Doh-IFI, which is not "
                    + "supported", Diagnostic.Severity.WARNING);
            return;
        }
        String suffix = suffix(symbol);
        String currency = CURRENCIES.get(suffix);
        if (currency == null) {
            out.failed(line, "CURRENCY_UNKNOWN", "The price currency of " + symbol + " cannot be told from its exchange; enter it by hand");
            return;
        }
        BigDecimal volume = number(r, "Volume");
        String position = r.get("Position");
        LocalDate opened = date(r.get("Open time"));
        Instrument instrument = new Instrument(null, symbol, symbol, Instrument.AssetClass.OTHER);
        Trade buy = new Trade(ids.derive(position, "O", opened.toString(), volume.stripTrailingZeros().toPlainString()), "xtb", "xtb", opened,
                out.ref(line), instrument, Trade.Side.BUY, volume, number(r, "Open price"), currency, BigDecimal.ZERO, currency);
        if (!closed) {
            out.mapped(line, buy);
            return;
        }
        LocalDate date = date(r.get("Close time"));
        Trade sell = new Trade(ids.derive(position, "C", date.toString(), volume.stripTrailingZeros().toPlainString()), "xtb", "xtb", date,
                out.ref(line), instrument, Trade.Side.SELL, volume, number(r, "Close price"), currency, BigDecimal.ZERO, currency);
        out.mapped(line, buy, sell);
    }

    // ---- income ---------------------------------------------------------------------------------------------------

    private void cash(List<List<String>> sheet) {
        SheetTable table = SheetTable.find(sheet, List.of("ID", "Type", "Time", "Comment", "Symbol", "Amount")).orElse(null);
        if (table == null) return;
        accountCurrency = accountCurrency(sheet.subList(0, table.headerIndex()));
        Map<String, List<Cash>> dividends = new LinkedHashMap<>(), interest = new LinkedHashMap<>();
        for (SheetTable.Row r : table.rows()) {
            if (r.get("Type").isEmpty()) continue;
            int line = offset + r.line();
            rows++;
            try {
                cashRow(line, r, dividends, interest);
            } catch (IllegalArgumentException | java.time.DateTimeException e) {
                out.failed(line, "BAD_ROW", "Cannot use the row: " + e.getMessage());
            }
        }
        dividends.values().forEach(this::dividend);
        interest.values().forEach(this::interest);
    }

    /** The banner above the table holds a "Currency" heading with its value next to or below it. */
    private static String accountCurrency(List<List<String>> banner) {
        for (int i = 0; i < banner.size(); i++) {
            for (int c = 0; c < banner.get(i).size(); c++) {
                if (!banner.get(i).get(c).trim().equalsIgnoreCase("Currency")) continue;
                if (c + 1 < banner.get(i).size() && banner.get(i).get(c + 1).trim().matches("[A-Z]{3}")) return banner.get(i).get(c + 1).trim();
                if (i + 1 < banner.size() && c < banner.get(i + 1).size() && banner.get(i + 1).get(c).trim().matches("[A-Z]{3}")) {
                    return banner.get(i + 1).get(c).trim();
                }
            }
        }
        return null;
    }

    private void cashRow(int line, SheetTable.Row r, Map<String, List<Cash>> dividends, Map<String, List<Cash>> interest) {
        String type = r.get("Type").toLowerCase(Locale.ROOT);
        boolean dividend = type.equals("divident") || type.equals("dividend") || type.equals("withholding tax");
        boolean interestRow = type.startsWith("free-funds interest") || type.startsWith("free funds interest");
        if (dividend || interestRow) {
            Cash c = new Cash(line, type, date(r.get("Time")), r.get("Symbol"), number(r, "Amount"));
            if (dividend) dividends.computeIfAbsent(c.date() + "|" + c.symbol(), k -> new ArrayList<>()).add(c);
            else interest.computeIfAbsent(c.date().toString(), k -> new ArrayList<>()).add(c);
        } else if (type.matches("(stocks?(/etf)? (purchase|sale))|close trade|deposit|withdrawal|transfer|sec fee|swap|tax iftt|"
                + "inactivity fee|profit/loss.*")) {
            out.skipped(line, "NOT_INCOME", "Trades come from the position sheets; " + type + " produces no entry");
        } else {
            out.skipped(line, "UNKNOWN_TYPE", "Cash operation '" + r.get("Type") + "' is not imported; check that it holds nothing to declare",
                    Diagnostic.Severity.WARNING);
        }
    }

    private void dividend(List<Cash> group) {
        List<Cash> paid = group.stream().filter(c -> !c.type().equals("withholding tax")).toList();
        BigDecimal gross = sum(paid), tax = sum(group).subtract(gross).negate();
        Cash first = paid.isEmpty() ? group.get(0) : paid.get(0);
        if (accountCurrency == null) {
            group.forEach(c -> out.failed(c.line(), "ACCOUNT_CURRENCY_UNKNOWN", "The report does not state the account currency of its amounts"));
        } else if (gross.signum() <= 0 || tax.signum() < 0) {
            group.forEach(c -> out.failed(c.line(), "DIVIDEND_NEEDS_REVIEW", "Dividend rows of " + first.symbol() + " net to "
                    + gross.toPlainString() + " with tax " + tax.toPlainString() + "; handle them by hand"));
        } else {
            String country = suffix(first.symbol()).matches("[A-Z]{2}") ? suffix(first.symbol()) : null;
            out.mapped(first.line(), new DividendPayment(ids.derive("DIV", first.date().toString(), first.symbol(), gross.toPlainString()),
                    "xtb", "xtb", first.date(), out.ref(first.line()), new Instrument(null, first.symbol(), first.symbol(),
                    Instrument.AssetClass.OTHER), gross, tax, accountCurrency, country));
            group.stream().filter(c -> c != first).forEach(c -> out.merged(c.line(), first.line(), "DIVIDEND_ROWS_MERGED", "Same symbol and day"));
            out.diagnostic(Diagnostic.warning("BROKER_CONVERTED_DIVIDEND", "The dividend of " + first.symbol() + " is taken as XTB booked it in "
                    + accountCurrency + " (XTB's own exchange rate); compare with the paid amount in its currency", out.ref(first.line())));
        }
    }

    private void interest(List<Cash> group) {
        List<Cash> paid = group.stream().filter(c -> !c.type().endsWith("tax")).toList();
        BigDecimal gross = sum(paid), tax = sum(group).subtract(gross).negate();
        if (accountCurrency == null || gross.signum() <= 0 || tax.signum() < 0) {
            group.forEach(c -> out.failed(c.line(), "INTEREST_NEEDS_REVIEW", "Interest rows that cannot be read as income with its tax"));
            return;
        }
        Cash first = paid.get(0);
        out.mapped(first.line(), new InterestPayment(ids.derive("INT", first.date().toString(), gross.toPlainString()), "xtb", "xtb", first.date(),
                out.ref(first.line()), gross, tax, accountCurrency, "XTB", null, "Free-funds interest"));
        group.stream().filter(c -> c != first).forEach(c -> out.merged(c.line(), first.line(), "INTEREST_ROWS_MERGED", "Same day"));
    }

    // ---- values ---------------------------------------------------------------------------------------------------

    private static String suffix(String symbol) {
        Matcher m = Pattern.compile("\\.([A-Z]{2})$").matcher(symbol);
        return m.find() ? m.group(1) : "";
    }

    private static boolean positive(SheetTable.Row r, String column) {
        return !r.get(column).isEmpty() && new BigDecimal(r.get(column)).signum() > 0;
    }

    private static BigDecimal number(SheetTable.Row r, String column) {
        String v = r.get(column);
        if (v.isEmpty()) throw new IllegalArgumentException("no " + column);
        return new BigDecimal(v);
    }

    private static BigDecimal sum(List<Cash> rows) {
        return rows.stream().map(Cash::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static LocalDate date(String v) {
        if (v.matches("\\d{5}(\\.\\d+)?")) return LocalDate.of(1899, 12, 30).plusDays(new BigDecimal(v).longValue());
        if (v.length() < 10) throw new IllegalArgumentException("no date");
        return LocalDate.parse(v.substring(0, 10), DOTTED);
    }
}
