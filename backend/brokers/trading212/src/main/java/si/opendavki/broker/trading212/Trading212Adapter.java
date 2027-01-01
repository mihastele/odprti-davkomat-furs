package si.opendavki.broker.trading212;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import si.opendavki.broker.AdapterContext;
import si.opendavki.broker.BrokerAdapter;
import si.opendavki.broker.Csv;
import si.opendavki.broker.EntryIds;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.SplitRatio;
import si.opendavki.broker.StatementSource;
import si.opendavki.ledger.*;
import si.opendavki.ledger.Diagnostic.Severity;

/**
 * Trading 212 <b>History export (CSV)</b>: one header row, one row per action. Columns are looked up by name.
 *
 * <p>Semantics (checked against a real export, see docs/trading212.md):
 * <ul>
 *   <li>Trades: {@code Price / share} is in {@code Currency (Price / share)} (GBX = pence, converted to GBP); the
 *       {@code Exchange rate} is price-currency units per EUR; {@code Total} is in the account currency and includes the
 *       conversion fee for buys and is net of it for sells. The adapter keeps the original price and currency (the tax
 *       engine converts with the configured rate source) and uses {@code Total} and the broker's rate only as a consistency
 *       check, reported as a WARNING.</li>
 *   <li>Dividends: {@code Price / share} is the dividend per share <b>after</b> withholding tax, {@code Withholding tax} is
 *       in the same currency, and gross = shares &times; per share + withholding. {@code Exchange rate} is EUR per
 *       dividend-currency unit or {@code Not available}.</li>
 *   <li>Splits: a {@code Stock split close} row (position before) and an {@code open} row (position after) of one
 *       instrument and time become one SPLIT.</li>
 * </ul>
 * Everything else is skipped with a diagnostic (WARNING when tax-relevant but unsupported).
 */
public final class Trading212Adapter implements BrokerAdapter {
    public static final String ID = "trading212";
    private static final String BROKER = "trading212";
    private static final String ACCOUNT = "default";

    private static final Pattern ISIN = Pattern.compile("[A-Z]{2}[A-Z0-9]{9}\\d");
    private static final Pattern TRADE = Pattern.compile("^(?:Market|Limit|Stop|Stop limit) (buy|sell)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern DIVIDEND = Pattern.compile("^Dividend \\((.+)\\)$");
    private static final Pattern ETF_NAME = Pattern.compile("\\((Acc|Dist)\\)\\s*$");

    private static final List<String> REQUIRED = List.of("Action", "ISIN", "Ticker", "No. of shares", "Price / share");
    private static final Set<String> DIVIDEND_LABELS = Set.of("dividend", "ordinary", "dividend manufactured payment",
            "dividends paid by us corporations", "dividends paid by foreign corporations");
    /** Share movements whose cost basis cannot be derived from the export: they block the instrument until entered by hand. */
    private static final Set<String> UNSUPPORTED_SHARE_ACTIONS = Set.of("stock distribution", "custom stock distribution",
            "spin off", "transfer in", "transfer out", "equity rights", "stock split");
    private static final List<String> COST_COLUMNS = List.of("Currency conversion fee", "Transaction fee", "Finra fee",
            "Stamp duty reserve tax", "Stamp duty", "French transaction tax", "PTM levy");
    /** Amount columns that old exports write with the currency in the header, for example {@code Total (EUR)}. */
    private static final Set<String> MONEY_COLUMNS = new java.util.HashSet<>(List.of("Total", "Result", "Charge amount",
            "Withholding tax", "Deposit fee"));
    private static final Set<String> KNOWN_COLUMNS = new java.util.HashSet<>(List.of("Action", "Time", "Time (UTC)", "ISIN",
            "Ticker", "Name", "Notes", "ID", "No. of shares", "Price / share", "Currency (Price / share)", "Exchange rate",
            "Currency conversion from amount", "Currency conversion to amount", "Merchant name", "Merchant category"));
    static {
        MONEY_COLUMNS.addAll(COST_COLUMNS);
        KNOWN_COLUMNS.addAll(MONEY_COLUMNS);
        for (String c : List.copyOf(KNOWN_COLUMNS)) KNOWN_COLUMNS.add("Currency (" + c + ")");
    }
    private static final Pattern SUFFIXED = Pattern.compile("^(.+) \\(([A-Z]{3})\\)$");
    private static final BigDecimal SPLIT_TOLERANCE = new BigDecimal("0.00000001");
    /** CASH_ACTIONS beyond the obvious ones: card and cash bookkeeping rows. */
    private static final Set<String> CASH_ACTIONS = Set.of("deposit", "withdrawal", "currency conversion", "card debit",
            "card credit", "card refund", "result adjustment", "spending cashback", "new card cost");

    private static final BigDecimal TRADE_TOTAL_TOLERANCE = new BigDecimal("0.02");
    private static final BigDecimal DIVIDEND_TOTAL_TOLERANCE = new BigDecimal("0.01");

    @Override public String id() { return ID; }

    @Override public String displayName() { return "Trading 212 (history CSV)"; }

    @Override public boolean accepts(StatementSource source) {
        try {
            List<Csv.Row> rows = Csv.parse(source.text(), ',');
            if (rows.isEmpty()) return false;
            List<String> header = rows.get(0).cells().stream().map(String::trim).toList();
            return header.containsAll(REQUIRED) && timeColumn(header) != null
                    || header.contains("RecordType") && header.contains("ISIN");
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static String timeColumn(List<String> header) {
        return header.contains("Time (UTC)") ? "Time (UTC)" : header.contains("Time") ? "Time" : null;
    }

    private static final class RowError extends RuntimeException {
        final String code;
        RowError(String code, String message) { super(message); this.code = code; }
    }

    /** A column's place and, for old exports that put it in the header, the currency of its amounts. */
    private record Column(int index, String currency) {}

    private static final class Fields {
        private final Csv.Row row;
        private final Map<String, Column> col;
        final int line;
        Fields(Csv.Row row, Map<String, Column> col) { this.row = row; this.col = col; this.line = row.line(); }

        String get(String name) {
            Column c = col.get(name);
            if (c != null) return row.cells().get(c.index()).trim();
            if (name.startsWith("Currency (") && name.endsWith(")")) {
                Column amount = col.get(name.substring(10, name.length() - 1));
                if (amount != null && amount.currency() != null && !row.cells().get(amount.index()).isBlank()) return amount.currency();
            }
            return "";
        }

        String require(String name) {
            String v = get(name);
            if (v.isEmpty()) throw new RowError("MISSING_FIELD", "'" + name + "' is empty or missing");
            return v;
        }

        BigDecimal number(String name, boolean required) {
            String v = required ? require(name) : get(name);
            if (v.isEmpty() || !required && v.equalsIgnoreCase("Not available")) return null;
            try {
                return new BigDecimal(v);
            } catch (NumberFormatException e) {
                throw new RowError("INVALID_NUMBER", "'" + name + "' is not a number: '" + v + "'");
            }
        }
    }

    @Override public ImportResult read(StatementSource source) {
        return read(source, AdapterContext.defaults());
    }

    @Override public ImportResult read(StatementSource source, AdapterContext context) {
        ImportResult.Builder out = ImportResult.builder(source, ID);
        List<Csv.Row> rows;
        try {
            rows = Csv.parse(source.text(), ',');
        } catch (IllegalArgumentException e) {
            out.diagnostic(Diagnostic.error("MALFORMED_CSV", e.getMessage(), out.ref(1)));
            return out.build(0);
        }
        List<String> header = rows.isEmpty() ? List.of() : rows.get(0).cells().stream().map(String::trim).toList();
        if (header.contains("RecordType")) {
            out.diagnostic(Diagnostic.error("CFD_EXPORT", "This is an export of the CFD account. CFDs are derivatives (D-IFI), "
                    + "which OpenDavki does not produce; import the Invest/ISA export instead", out.ref(1)));
            return out.build(0);
        }
        if (!header.containsAll(REQUIRED) || timeColumn(header) == null) {
            out.diagnostic(Diagnostic.error("MISSING_COLUMNS", "Header must contain " + REQUIRED + " and 'Time (UTC)'", out.ref(1)));
            return out.build(0);
        }
        Map<String, Column> col = new LinkedHashMap<>();
        for (int i = 0; i < header.size(); i++) {
            Matcher m = SUFFIXED.matcher(header.get(i));
            if (m.matches() && MONEY_COLUMNS.contains(m.group(1))) col.putIfAbsent(m.group(1), new Column(i, m.group(2)));
            else col.putIfAbsent(header.get(i), new Column(i, null));
        }
        List<String> unknownColumns = col.keySet().stream().filter(c -> !KNOWN_COLUMNS.contains(c)).toList();

        Map<String, Integer> idCounts = new HashMap<>();
        Column idColumn = col.get("ID");
        if (idColumn != null) {
            for (Csv.Row r : rows.subList(1, rows.size())) {
                if (r.cells().size() == header.size()) idCounts.merge(r.cells().get(idColumn.index()).trim(), 1, Integer::sum);
            }
        }

        State state = new State(out, new EntryIds("t212"), timeColumn(header), context.zone(), unknownColumns, idCounts,
                new LinkedHashMap<>());
        int read = 0;
        for (Csv.Row r : rows.subList(1, rows.size())) {
            read++;
            try {
                if (r.cells().size() != header.size()) {
                    throw new RowError("COLUMN_COUNT", "Expected " + header.size() + " columns, found " + r.cells().size());
                }
                handle(new Fields(r, col), state);
            } catch (RowError e) {
                out.failed(r.line(), e.code, e.getMessage());
            } catch (IllegalArgumentException e) {
                out.failed(r.line(), "INVALID_VALUE", e.getMessage());
            }
        }
        state.splits().values().forEach(rowsOfOne -> split(rowsOfOne, state));
        return out.build(read);
    }

    private record SplitRow(Fields fields, boolean open, Instrument instrument, LocalDate date, BigDecimal quantity) {}

    /** What one file's rows share. */
    private record State(ImportResult.Builder out, EntryIds ids, String timeColumn, ZoneId zone, List<String> unknownColumns,
                         Map<String, Integer> idCounts, Map<String, List<SplitRow>> splits) {}

    /** The export's own id when it is unique in the file, otherwise one derived from the row's content. */
    private static String entryId(Fields f, State s, String kind, String... content) {
        String id = f.get("ID");
        if (!id.isEmpty() && s.idCounts().getOrDefault(id, 0) <= 1) return id;
        String[] fields = new String[content.length + 2];
        fields[0] = kind;
        fields[1] = f.get(s.timeColumn());
        System.arraycopy(content, 0, fields, 2, content.length);
        return s.ids().derive(fields);
    }

    private static void reportUnknownColumns(Fields f, State s) {
        for (String column : s.unknownColumns()) {
            if (!f.get(column).isEmpty()) {
                s.out().diagnostic(Diagnostic.warning("UNKNOWN_COLUMN", "Column '" + column + "' has a value (" + f.get(column)
                        + ") that this adapter does not read; check that it changes nothing", s.out().ref(f.line)));
            }
        }
    }

    private void handle(Fields f, State s) {
        String action = f.require("Action");
        String lower = action.toLowerCase(Locale.ROOT);
        ImportResult.Builder out = s.out();

        Matcher trade = TRADE.matcher(action);
        if (trade.matches()) {
            trade(f, s, trade.group(1).equalsIgnoreCase("buy"));
        } else if (DIVIDEND.matcher(action) instanceof Matcher dividend && dividend.matches()) {
            dividend(f, s, dividend.group(1));
        } else if (lower.equals("interest on cash")) {
            interest(f, s);
        } else if (lower.equals("stock split open") || lower.equals("stock split close")) {
            Instrument ins = instrument(f);
            BigDecimal qty = f.number("No. of shares", true);
            if (qty.signum() <= 0) throw new RowError("INVALID_QUANTITY", "No. of shares must be positive, got " + qty.toPlainString());
            SplitRow row = new SplitRow(f, lower.endsWith("open"), ins, date(f, s), qty);
            s.splits().computeIfAbsent(ins.key() + "|" + f.get(s.timeColumn()), k -> new ArrayList<>()).add(row);
        } else if (CASH_ACTIONS.contains(lower)) {
            out.skipped(f.line, "CASH_MOVEMENT", "'" + action + "' moves cash only");
        } else if (lower.equals("stock distribution") && isZero(f.number("Price / share", false))) {
            distribution(f, s);
        } else if (UNSUPPORTED_SHARE_ACTIONS.contains(lower)) {
            unsupported(f, s, action, instrument(f), date(f, s));
        } else if (lower.contains("interest") || lower.equals("dividend adjustment")) {
            out.skipped(f.line, "UNSUPPORTED_ACTION", "'" + action + "' is not imported (lending income and adjustments need "
                    + "checking by hand)", Severity.WARNING);
        } else {
            throw new RowError("UNKNOWN_ACTION", "Action '" + action + "' is not recognised; nothing was imported for this row");
        }
    }

    private static boolean isZero(BigDecimal price) {
        return price != null && price.signum() == 0;
    }

    /**
     * Shares that arrive without payment (a spin-off or a dividend paid in shares). The export gives no value for them, so
     * they are acquired at zero: the largest possible gain on a later sale, never a smaller one.
     */
    private void distribution(Fields f, State s) {
        Instrument ins = instrument(f);
        BigDecimal qty = f.number("No. of shares", true);
        if (qty.signum() <= 0) throw new RowError("INVALID_QUANTITY", "No. of shares must be positive, got " + qty.toPlainString());
        String currency = f.require("Currency (Price / share)");
        currency = currency.equals("GBX") ? "GBP" : currency;
        String id = entryId(f, s, "D", ins.key(), qty.toPlainString(), "0");
        s.out().mapped(f.line, new Trade(id, BROKER, ACCOUNT, date(f, s), s.out().ref(f.line), ins, Trade.Side.BUY, qty,
                BigDecimal.ZERO, currency, BigDecimal.ZERO, currency));
        s.out().diagnostic(Diagnostic.warning("STOCK_DISTRIBUTION_ZERO_COST", ins.key() + ": " + qty.stripTrailingZeros().toPlainString()
                + " shares received without payment are taken as bought for 0, which gives the highest possible gain. Whether their "
                + "receipt is also taxable, and their real acquisition value, is not checked", s.out().ref(f.line)));
    }

    // ---- trades -----------------------------------------------------------------------------------------------

    private void trade(Fields f, State s, boolean buy) {
        ImportResult.Builder out = s.out();
        Instrument ins = instrument(f);
        LocalDate date = date(f, s);
        BigDecimal qty = f.number("No. of shares", true);
        if (qty.signum() <= 0) throw new RowError("INVALID_QUANTITY", "No. of shares must be positive, got " + qty.toPlainString());
        BigDecimal rawPrice = f.number("Price / share", true);
        if (!buy && rawPrice.signum() == 0) {
            throw new RowError("ZERO_PRICE_SALE", "A sale at price 0 is how Trading 212 books a takeover paid in shares or a "
                    + "write-off; enter the disposal with its market value and date by hand");
        }
        String rawCurrency = f.require("Currency (Price / share)");
        BigDecimal rate = f.number("Exchange rate", false);

        BigDecimal price = rawPrice;
        String currency = rawCurrency;
        if (rawCurrency.equals("GBX")) { // pence: 1 GBP = 100 GBX, and rates are published for GBP
            price = rawPrice.movePointLeft(2);
            currency = "GBP";
        }

        // One fee per trade in the ledger: add up the cost columns sharing the currency of the first one.
        BigDecimal fee = null;
        String feeCurrency = null;
        List<String> leftOut = new ArrayList<>();
        for (String column : COST_COLUMNS) {
            BigDecimal amount = f.number(column, false);
            if (amount == null || amount.signum() == 0) continue;
            String amountCurrency = f.require("Currency (" + column + ")");
            if (amountCurrency.equals("GBX")) {
                amount = amount.movePointLeft(2);
                amountCurrency = "GBP";
            }
            if (fee == null) {
                fee = amount;
                feeCurrency = amountCurrency;
            } else if (amountCurrency.equals(feeCurrency)) {
                fee = fee.add(amount);
            } else {
                leftOut.add(column + " " + amount.toPlainString() + " " + amountCurrency);
            }
        }

        String id = entryId(f, s, "T", ins.key(), qty.toPlainString(), rawPrice.toPlainString());
        Trade t = new Trade(id, BROKER, ACCOUNT, date, out.ref(f.line), ins, buy ? Trade.Side.BUY : Trade.Side.SELL,
                qty, price, currency, fee, feeCurrency);
        out.mapped(f.line, t);

        if (leftOut.isEmpty()) {
            checkTradeTotal(f, out, buy, qty, rawPrice, rate, fee, feeCurrency);
        } else {
            out.diagnostic(Diagnostic.warning("FEE_NOT_INCLUDED", "Costs in a second currency are not part of this trade's fee: "
                    + String.join(", ", leftOut), out.ref(f.line)));
        }
        reportUnknownColumns(f, s);
    }

    /** Trading 212's own arithmetic as a plausibility check of what we parsed; never changes the entry. */
    private void checkTradeTotal(Fields f, ImportResult.Builder out, boolean buy, BigDecimal qty, BigDecimal rawPrice,
                                 BigDecimal rate, BigDecimal fee, String feeCurrency) {
        BigDecimal total = f.get("Total").isEmpty() ? null : f.number("Total", true);
        String totalCurrency = f.get("Currency (Total)");
        if (total == null || rate == null || rate.signum() <= 0) return;
        if (fee != null && !totalCurrency.equals(feeCurrency)) return;
        BigDecimal gross = qty.multiply(rawPrice).divide(rate, 10, RoundingMode.HALF_UP);
        BigDecimal feeInTotal = fee == null ? BigDecimal.ZERO : fee;
        BigDecimal expected = buy ? gross.add(feeInTotal) : gross.subtract(feeInTotal);
        if (expected.subtract(total).abs().compareTo(TRADE_TOTAL_TOLERANCE) > 0) {
            out.diagnostic(Diagnostic.warning("TOTAL_MISMATCH", "Trading 212 reports a total of " + total.toPlainString() + " "
                    + totalCurrency + " but shares x price / exchange rate " + (buy ? "+" : "-") + " fee gives "
                    + expected.setScale(2, RoundingMode.HALF_UP).toPlainString() + "; check the row", out.ref(f.line)));
        }
    }

    // ---- dividends --------------------------------------------------------------------------------------------

    private void dividend(Fields f, State s, String label) {
        ImportResult.Builder out = s.out();
        int line = f.line;
        String lowerLabel = label.toLowerCase(Locale.ROOT);
        if (!DIVIDEND_LABELS.contains(lowerLabel)) {
            out.skipped(line, "UNSUPPORTED_DIVIDEND_TYPE", "Dividend type '" + label + "' is not imported (return of capital, bonus and "
                    + "similar may not be plain dividend income); declare it by hand", Severity.WARNING);
            return;
        }
        Instrument ins = instrument(f);
        LocalDate date = date(f, s);
        BigDecimal qty = f.number("No. of shares", true);
        BigDecimal perShare = f.number("Price / share", true);
        String rawCurrency = f.require("Currency (Price / share)");
        BigDecimal rate = f.number("Exchange rate", false);
        BigDecimal wht = f.number("Withholding tax", false);
        if (wht == null) wht = BigDecimal.ZERO;
        if (wht.signum() < 0) throw new RowError("NEGATIVE_WITHHOLDING", "Withholding tax " + wht.toPlainString()
                + " is negative (a refund?); handle manually");

        boolean pence = rawCurrency.equals("GBX");
        String currency = pence ? "GBP" : rawCurrency;
        BigDecimal net = qty.multiply(perShare);
        if (pence) net = net.movePointLeft(2);
        BigDecimal withholding = BigDecimal.ZERO;
        if (wht.signum() != 0) {
            String whtCurrency = f.get("Currency (Withholding tax)");
            boolean whtPence = whtCurrency.equals("GBX");
            if (!(whtPence ? "GBP" : whtCurrency).equals(currency)) {
                throw new RowError("WITHHOLDING_CURRENCY", "Withholding tax is in " + whtCurrency + " but the dividend is in "
                        + rawCurrency + ", so the gross dividend cannot be derived");
            }
            withholding = whtPence ? wht.movePointLeft(2) : wht;
        }

        String id = s.ids().derive("DIV", f.get(s.timeColumn()), ins.key(), qty.toPlainString(), perShare.toPlainString());
        DividendPayment d = new DividendPayment(id, BROKER, ACCOUNT, date, out.ref(line), ins, net.add(withholding), withholding,
                currency, ins.isin().substring(0, 2));
        out.mapped(line, d);

        checkDividendTotal(f, out, rawCurrency, qty.multiply(perShare), rate);
        if (lowerLabel.equals("dividend manufactured payment")) {
            out.diagnostic(Diagnostic.warning("PAYMENT_IN_LIEU", "Manufactured payment for " + ins.key()
                    + " (paid instead of a dividend on lent shares) is treated as a dividend; confirm its tax treatment", out.ref(line)));
        }
        reportUnknownColumns(f, s);
    }

    /** Total is the dividend paid (after withholding) in EUR, rate = EUR per unit of the dividend currency. */
    private void checkDividendTotal(Fields f, ImportResult.Builder out, String currency, BigDecimal net, BigDecimal rate) {
        if (currency.equals("GBX") || rate == null || f.get("Total").isEmpty() || !f.get("Currency (Total)").equals("EUR")) return;
        BigDecimal expected = net.multiply(rate);
        BigDecimal total = f.number("Total", true);
        if (expected.subtract(total).abs().compareTo(DIVIDEND_TOTAL_TOLERANCE) > 0) {
            out.diagnostic(Diagnostic.warning("TOTAL_MISMATCH", "Trading 212 reports a dividend total of " + total.toPlainString()
                    + " EUR but shares x dividend per share x exchange rate gives "
                    + expected.setScale(2, RoundingMode.HALF_UP).toPlainString() + "; check the row", out.ref(f.line)));
        }
    }

    // ---- interest ---------------------------------------------------------------------------------------------

    /** Interest on cash: the amount is the {@code Total} in the account currency; Trading 212 does not state the paying entity's country. */
    private void interest(Fields f, State s) {
        LocalDate date = date(f, s);
        BigDecimal total = f.number("Total", true);
        String currency = f.require("Currency (Total)");
        if (total.signum() < 0) throw new RowError("NEGATIVE_INTEREST", "Interest on cash is negative (" + total.toPlainString() + "); handle manually");
        String id = entryId(f, s, "INT", total.toPlainString(), currency);
        s.out().mapped(f.line, new InterestPayment(id, BROKER, ACCOUNT, date, s.out().ref(f.line), total, BigDecimal.ZERO,
                currency, "Trading 212", null, "Interest on cash"));
        reportUnknownColumns(f, s);
    }

    // ---- corporate actions ------------------------------------------------------------------------------------

    private void unsupported(Fields f, State s, String action, Instrument ins, LocalDate date) {
        String shares = f.get("No. of shares");
        String description = action + (shares.isEmpty() ? "" : " (" + shares + " shares)");
        CorporateAction a = new CorporateAction(s.ids().derive("CA", f.get(s.timeColumn()), ins.key(), action, shares), BROKER,
                ACCOUNT, date, s.out().ref(f.line), ins, CorporateAction.Type.UNSUPPORTED, null, null, description);
        s.out().mapped(f.line, a);
    }

    /** A close row (position before) and an open row (position after) make one split; anything else stays unsupported. */
    private void split(List<SplitRow> rows, State s) {
        List<SplitRow> open = rows.stream().filter(SplitRow::open).toList();
        List<SplitRow> close = rows.stream().filter(r -> !r.open()).toList();
        if (open.size() != 1 || close.size() != 1) {
            rows.forEach(r -> unsupported(r.fields(), s, r.fields().get("Action"), r.instrument(), r.date()));
            return;
        }
        SplitRow after = open.get(0), before = close.get(0);
        SplitRatio ratio = SplitRatio.of(before.quantity(), after.quantity(), SPLIT_TOLERANCE);
        CorporateAction a = new CorporateAction(s.ids().derive("CA", before.fields().get(s.timeColumn()), before.instrument().key(),
                "split", before.quantity().toPlainString(), after.quantity().toPlainString()), BROKER, ACCOUNT, before.date(),
                s.out().ref(before.fields().line), before.instrument(), CorporateAction.Type.SPLIT, ratio.newQuantity(), ratio.oldQuantity(),
                "Stock split: " + before.quantity().toPlainString() + " shares became " + after.quantity().toPlainString());
        s.out().mapped(before.fields().line, a);
        s.out().merged(after.fields().line, before.fields().line, "SPLIT_PAIRED", "Split ratio " + ratio.newQuantity().toPlainString() + " for "
                + ratio.oldQuantity().toPlainString() + " derived from the positions before and after");
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    private static Instrument instrument(Fields f) {
        String isin = f.get("ISIN").toUpperCase(Locale.ROOT);
        if (isin.isEmpty() || !ISIN.matcher(isin).matches()) {
            throw new RowError("INVALID_ISIN", "ISIN is empty or malformed: '" + f.get("ISIN") + "'");
        }
        String name = f.get("Name");
        Instrument.AssetClass cls = ETF_NAME.matcher(name).find() ? Instrument.AssetClass.ETF : Instrument.AssetClass.STOCK;
        return new Instrument(isin, f.get("Ticker").isEmpty() ? isin : f.get("Ticker"), name.isEmpty() ? null : name, cls);
    }

    private static LocalDate date(Fields f, State s) {
        return date(f.require(s.timeColumn()), s.timeColumn(), s.zone());
    }

    /**
     * The date of the action in {@code zone}. The export is in UTC (an offset such as +00:00 is honoured if present, a
     * timestamp without offset is taken as UTC); with the default zone UTC this is simply the statement's date.
     */
    private static LocalDate date(String raw, String column, ZoneId zone) {
        String s = raw.trim().replace(' ', 'T');
        try {
            if (s.length() > 19 && (s.endsWith("Z") || s.matches(".*[+-]\\d{2}:?\\d{2}$"))) {
                return OffsetDateTime.parse(s.matches(".*[+-]\\d{4}$") ? s.substring(0, s.length() - 2) + ":" + s.substring(s.length() - 2) : s)
                        .atZoneSameInstant(zone).toLocalDate();
            }
            if (s.length() >= 19) return LocalDateTime.parse(s.substring(0, 19)).atZone(ZoneId.of("UTC")).withZoneSameInstant(zone).toLocalDate();
            return LocalDate.parse(s.substring(0, 10));
        } catch (DateTimeParseException | StringIndexOutOfBoundsException e) {
            throw new RowError("INVALID_DATE", "'" + column + "' is not a valid timestamp: '" + raw + "'");
        }
    }
}
