package si.opendavki.broker.etoro;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import si.opendavki.broker.EntryIds;
import si.opendavki.broker.ImportResult;
import si.opendavki.ledger.Diagnostic;
import si.opendavki.ledger.DividendPayment;
import si.opendavki.ledger.Instrument;
import si.opendavki.ledger.InterestPayment;
import si.opendavki.ledger.Trade;

/**
 * Reads one workbook. Sales and their purchases come from "Closed Positions"; purchases still open come from the
 * "Open Position" rows of "Account Activity", because first-in-first-out needs every purchase, not only the sold ones.
 */
final class EtoroImport {
    private static final DateTimeFormatter DAY_FIRST = DateTimeFormatter.ofPattern("dd/MM/uuuu").withResolverStyle(ResolverStyle.STRICT);
    private static final BigDecimal UNIT_TOLERANCE = new BigDecimal("0.00001");

    private record Row(int line, Map<String, String> cells) {
        String get(String... names) {
            for (String n : names) {
                String v = cells.get(n.toLowerCase(Locale.ROOT));
                if (v != null) return v.trim();
            }
            return "";
        }
        BigDecimal number(String... names) {
            String v = get(names).replace(",", "");
            if (v.isEmpty() || v.equals("-")) throw new IllegalArgumentException("no " + names[0]);
            return new BigDecimal(v);
        }
        LocalDate date(String name) {
            String v = get(name);
            if (v.matches("\\d{5}(\\.\\d+)?")) return LocalDate.of(1899, 12, 30).plusDays(new BigDecimal(v).longValue());
            if (v.matches("\\d{4}-\\d{2}-\\d{2}.*")) return LocalDate.parse(v.substring(0, 10));
            if (v.length() < 10) throw new IllegalArgumentException("no " + name);
            return LocalDate.parse(v.substring(0, 10), DAY_FIRST);
        }
    }

    private record Security(String symbol, String currency) {}

    private final ImportResult.Builder out;
    private final EntryIds ids = new EntryIds("etoro");
    private final Map<String, Security> positions = new HashMap<>(); // position id -> ticker and quote currency
    private final Map<String, String> isinByName = new HashMap<>();
    private final Map<String, BigDecimal> closedUnits = new HashMap<>();
    private final Map<String, String> closedSkipped = new HashMap<>(); // position id -> why it is not a real share
    private int nextLine = 1, rows;

    EtoroImport(ImportResult.Builder out) {
        this.out = out;
    }

    ImportResult run(Map<String, List<List<String>>> sheets) {
        List<Row> closed = table(sheets.get("Closed Positions"));
        List<Row> activity = table(sheets.get("Account Activity"));
        List<Row> dividends = table(sheets.get("Dividends"));
        for (Row a : activity) {
            String details = a.get("Details");
            if (!a.get("Position ID").isEmpty() && details.matches("[^/]+/[A-Z]{3}")) {
                positions.put(a.get("Position ID"), new Security(details.substring(0, details.indexOf('/')), details.substring(details.indexOf('/') + 1)));
            }
        }
        LocalDate from = activity.stream().map(a -> safeDate(a, "Date")).filter(d -> d != null).min(LocalDate::compareTo).orElse(null);
        Map<String, Row> opened = new LinkedHashMap<>();
        for (Row a : activity) {
            if (a.get("Type").equals("Open Position")) opened.putIfAbsent(a.get("Position ID"), a);
        }
        for (Row r : closed) guard(r, () -> closedPosition(r, opened, from));
        for (Row a : activity) guard(a, () -> activity(a, opened));
        dividends(dividends);
        return out.build(rows);
    }

    private void guard(Row r, Runnable work) {
        try {
            work.run();
        } catch (IllegalArgumentException | DateTimeParseException | ArithmeticException e) {
            out.failed(r.line(), "BAD_ROW", "Cannot use the row: " + e.getMessage());
        }
    }

    /** Rows of one sheet by column name; line numbers run on across sheets so that each row is unique. */
    private List<Row> table(List<List<String>> sheet) {
        List<Row> result = new ArrayList<>();
        if (sheet == null || sheet.isEmpty()) return result;
        List<String> header = sheet.get(0);
        for (int i = 1; i < sheet.size(); i++) {
            if (sheet.get(i).stream().allMatch(String::isBlank)) continue;
            Map<String, String> cells = new HashMap<>();
            for (int c = 0; c < header.size() && c < sheet.get(i).size(); c++) {
                cells.put(header.get(c).trim().toLowerCase(Locale.ROOT), sheet.get(i).get(c));
            }
            result.add(new Row(nextLine + i, cells));
        }
        nextLine += sheet.size();
        rows += result.size();
        return result;
    }

    /** Why a position is not a real share, or null if it is. */
    private static String derivative(Row r) {
        String type = r.get("Type");
        if (type.equalsIgnoreCase("Crypto")) return "crypto";
        if (!type.equals("Stocks") && !type.equals("ETF")) return "a " + type + " position";
        if (r.get("Long / Short").equalsIgnoreCase("Short") || r.get("Action").startsWith("Sell ")) return "a short position";
        if (!r.get("Leverage").isEmpty() && new BigDecimal(r.get("Leverage")).compareTo(BigDecimal.ONE) > 0) return "a leveraged position";
        return null;
    }

    private void closedPosition(Row r, Map<String, Row> opened, LocalDate from) {
        String position = r.get("Position ID");
        String why = derivative(r);
        if (why != null) {
            closedSkipped.put(position, why);
            out.skipped(r.line(), "DERIVATIVE_POSITION", "Position " + position + " (" + r.get("Action") + ") is " + why
                    + "; it is not declared on Doh-KDVP (derivatives go on Doh-IFI, which is not supported)", Diagnostic.Severity.WARNING);
            return;
        }
        BigDecimal units = r.number("Units / Contracts", "Units");
        LocalDate openDate = r.date("Open Date");
        Security security = positions.get(position);
        if (security == null) {
            out.failed(r.line(), "CURRENCY_UNKNOWN", "Account Activity does not name the currency of position " + position
                    + "; export the statement from the opening of the account");
            return;
        }
        if (from != null && openDate.isAfter(from) && !opened.containsKey(position)) {
            out.failed(r.line(), "PARTIAL_CLOSE_UNCLEAR", "Position " + position + " has no opening row of its own (a partial "
                    + "close?); enter this sale and its purchase by hand");
            return;
        }
        String name = r.get("Action").replaceFirst("^Buy ", "");
        if (!r.get("ISIN").isEmpty()) isinByName.put(name, r.get("ISIN"));
        Instrument instrument = instrument(r.get("ISIN"), security.symbol(), name, r.get("Type"));
        Trade buy = trade("O", position, openDate, instrument, Trade.Side.BUY, units, r.number("Open Rate"), security.currency(), r.line());
        Trade sell = trade("C", position, r.date("Close Date"), instrument, Trade.Side.SELL, units, r.number("Close Rate"), security.currency(), r.line());
        closedUnits.merge(position, units, BigDecimal::add);
        out.mapped(r.line(), buy, sell);
    }

    private Trade trade(String leg, String position, LocalDate date, Instrument instrument, Trade.Side side, BigDecimal units,
                        BigDecimal rate, String currency, int line) {
        if (currency.equals("GBX")) { // pence
            rate = rate.movePointLeft(2);
            currency = "GBP";
        }
        return new Trade(ids.derive(position, leg, date.toString(), units.stripTrailingZeros().toPlainString()), "etoro", "etoro", date,
                out.ref(line), instrument, side, units, rate, currency, BigDecimal.ZERO, currency);
    }

    private void activity(Row a, Map<String, Row> opened) {
        String type = a.get("Type");
        switch (type) {
            case "Open Position" -> openPosition(a, opened);
            case "Interest Payment" -> out.mapped(a.line(), new InterestPayment(
                    ids.derive("INT", a.date("Date").toString(), a.get("Amount")), "etoro", "etoro", a.date("Date"), out.ref(a.line()),
                    a.number("Amount"), BigDecimal.ZERO, "USD", "eToro", null, type));
            case "Position closed", "Dividend" -> out.skipped(a.line(), "DETAILED_ELSEWHERE", "Read from its own sheet");
            case "Overnight fee", "Overnight refund", "SDRT", "Withdraw Request", "Withdraw Fee", "Withdrawal Conversion Fee", "Deposit",
                    "Conversion Fee" -> out.skipped(a.line(), "CASH_MOVEMENT", type + " is not a taxable event");
            default -> out.skipped(a.line(), "UNKNOWN_TYPE", "Account activity '" + type + "' is not imported; check that it holds "
                    + "nothing to declare", Diagnostic.Severity.WARNING);
        }
    }

    /** What of an opening is still held. Its price is only known as eToro's US-dollar amount per unit. */
    private void openPosition(Row a, Map<String, Row> opened) {
        String position = a.get("Position ID");
        if (opened.get(position) != a) {
            out.skipped(a.line(), "ADDED_TO_POSITION", "Another opening row of position " + position + "; check its units",
                    Diagnostic.Severity.WARNING);
            return;
        }
        String assetType = a.get("Asset type");
        if (closedSkipped.containsKey(position) || !(assetType.equals("Stocks") || assetType.equals("ETF"))) {
            out.skipped(a.line(), "DERIVATIVE_POSITION", "Position " + position + " is " + closedSkipped.getOrDefault(position, assetType.isEmpty()
                    ? "of unknown type" : "a " + assetType + " position") + "; not declared on Doh-KDVP",
                    closedSkipped.containsKey(position) ? Diagnostic.Severity.INFO : Diagnostic.Severity.WARNING);
            return;
        }
        BigDecimal units = a.number("Units / Contracts", "Units");
        BigDecimal closed = closedUnits.getOrDefault(position, BigDecimal.ZERO);
        BigDecimal held = units.subtract(closed);
        if (held.abs().compareTo(UNIT_TOLERANCE) <= 0) {
            out.skipped(a.line(), "CLOSED_LATER", "Read from Closed Positions");
            return;
        }
        if (held.signum() < 0) {
            out.failed(a.line(), "UNITS_MISMATCH", "Position " + position + " closed more units than it opened (a split?); check it by hand");
            return;
        }
        Security security = positions.get(position);
        if (security == null) throw new IllegalArgumentException("no ticker for position " + position);
        BigDecimal price = a.number("Amount").abs().divide(units, 8, RoundingMode.HALF_UP);
        out.mapped(a.line(), trade("R", position, a.date("Date"), instrument("", security.symbol(), security.symbol(), assetType),
                Trade.Side.BUY, held, price, "USD", a.line()));
        out.diagnostic(Diagnostic.warning("PRICE_FROM_USD_AMOUNT", "Still held " + held.stripTrailingZeros().toPlainString() + " of "
                + security.symbol() + " from position " + position + ": the price is eToro's US-dollar amount per unit. It matters only "
                + "if these shares count as sold first; check it then", out.ref(a.line())));
    }

    private Instrument instrument(String isin, String symbol, String name, String type) {
        return new Instrument(isin.isEmpty() ? null : isin, symbol, name,
                type.equals("ETF") ? Instrument.AssetClass.ETF : Instrument.AssetClass.STOCK);
    }

    /** One payment per instrument and day: eToro lists a dividend once per position. Gross is net plus the tax withheld. */
    private void dividends(List<Row> dividends) {
        Map<String, List<Row>> groups = new LinkedHashMap<>();
        for (Row r : dividends) {
            guard(r, () -> {
                String type = r.get("Type");
                if (!(type.equals("Stocks") || type.equals("ETF"))) {
                    out.skipped(r.line(), "DERIVATIVE_DIVIDEND", "Dividend on a " + type + " position of " + r.get("Instrument Name")
                            + "; it belongs to derivatives (Doh-IFI), not Doh-Div", Diagnostic.Severity.WARNING);
                    return;
                }
                r.number("Net Dividend Received (USD)");
                r.number("Withholding Tax Amount (USD)");
                groups.computeIfAbsent(r.date("Date of Payment") + "|" + r.get("Instrument Name"), k -> new ArrayList<>()).add(r);
            });
        }
        for (List<Row> group : groups.values()) guard(group.get(0), () -> dividend(group));
    }

    private void dividend(List<Row> group) {
        Row first = group.get(0);
        BigDecimal net = BigDecimal.ZERO, tax = BigDecimal.ZERO;
        for (Row r : group) {
            net = net.add(r.number("Net Dividend Received (USD)"));
            tax = tax.add(r.number("Withholding Tax Amount (USD)"));
        }
        if (net.signum() < 0 || tax.signum() < 0) {
            group.forEach(r -> out.failed(r.line(), "NEGATIVE_DIVIDEND", "The dividend nets to a negative amount; handle it by hand"));
            return;
        }
        String name = first.get("Instrument Name");
        String isin = first.get("ISIN").isEmpty() ? isinByName.getOrDefault(name, "") : first.get("ISIN");
        LocalDate date = first.date("Date of Payment");
        out.mapped(first.line(), new DividendPayment(ids.derive("DIV", date.toString(), name, net.toPlainString()), "etoro", "etoro", date,
                out.ref(first.line()), instrument(isin, name, name, first.get("Type")), net.add(tax), tax, "USD",
                isin.matches("[A-Z]{2}.*") ? isin.substring(0, 2) : null));
        group.stream().skip(1).forEach(r -> out.merged(r.line(), first.line(), "DIVIDEND_ROWS_MERGED", "Same instrument and day"));
    }

    private static LocalDate safeDate(Row r, String column) {
        try {
            return r.date(column);
        } catch (IllegalArgumentException | DateTimeParseException e) {
            return null;
        }
    }
}
