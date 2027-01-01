package si.opendavki.broker.revolut;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import si.opendavki.broker.AdapterContext;
import si.opendavki.broker.EntryIds;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.SplitRatio;
import si.opendavki.broker.StatementSource;
import si.opendavki.ledger.CorporateAction;
import si.opendavki.ledger.Diagnostic;
import si.opendavki.ledger.DividendPayment;
import si.opendavki.ledger.Instrument;
import si.opendavki.ledger.Trade;

/**
 * Joins all Revolut files of one import: trades come from the account statement; ISIN, country, gross dividend and foreign
 * tax from the profit-and-loss statement, which is accepted only where its net amount agrees with the account statement.
 */
final class RevolutImport {
    private static final String BROKER = "revolut", ACCOUNT = "revolut";
    private static final BigDecimal CENT = new BigDecimal("0.01"), HALF_CENT = new BigDecimal("0.005");
    private static final BigDecimal SPLIT_TOLERANCE = new BigDecimal("0.00001");
    private static final String PNL_HINT = " Download the Profit and Loss statement for that year (Invest, More, Documents, "
            + "Stocks) and import it together with the account statement.";

    /** A row of the account statement. */
    private record Row(ImportResult.Builder out, int line, String id, RevolutValues.Stamp stamp, LocalDate date, String ticker,
                       String type, BigDecimal quantity, BigDecimal price, BigDecimal total, String currency) {
        LocalDate statementDate() { return stamp.time().toLocalDate(); }
    }

    /** A dividend row of the profit-and-loss statement. */
    private record Income(ImportResult.Builder out, int line, LocalDate date, String ticker, BigDecimal gross, BigDecimal tax,
                          BigDecimal net, String currency, String country) {}

    private record Security(String isin, String name, String file, int line) {}

    private final AdapterContext context;
    private final List<ImportResult.Builder> builders = new ArrayList<>();
    private final List<Integer> rowCounts = new ArrayList<>();
    private final List<Row> rows = new ArrayList<>();
    private final List<Income> incomes = new ArrayList<>();
    private final Map<String, Map<String, Security>> securities = new HashMap<>();
    private final Set<String> seen = new HashSet<>();
    private final Set<String> reportedTickers = new HashSet<>();
    private final EntryIds dividendIds = new EntryIds("rvd");

    RevolutImport(AdapterContext context) {
        this.context = context;
    }

    List<ImportResult> run(List<StatementSource> sources) {
        for (StatementSource source : sources) load(source);
        rows.sort(Comparator.comparing((Row r) -> r.stamp().time()));
        trades();
        dividends();
        leftoverIncome();
        List<ImportResult> results = new ArrayList<>();
        for (int i = 0; i < builders.size(); i++) results.add(builders.get(i).build(rowCounts.get(i)));
        return results;
    }

    // ---- reading ------------------------------------------------------------------------------------------------

    private void load(StatementSource source) {
        ImportResult.Builder out = ImportResult.builder(source, BROKER);
        builders.add(out);
        RevolutSheet sheet;
        try {
            sheet = RevolutSheet.read(source);
        } catch (IOException | IllegalArgumentException e) {
            out.diagnostic(Diagnostic.error("UNREADABLE_FILE", "Cannot read " + source.name() + ": " + e.getMessage(), out.ref(1)));
            rowCounts.add(0);
            return;
        }
        rowCounts.add(sheet.lines().size());
        List<RevolutSheet.Line> account = sheet.lines().stream().filter(l -> l.section() == RevolutSheet.Section.ACCOUNT).toList();
        List<RevolutValues.Stamp> stamps = RevolutValues.stamps(account.stream().map(l -> l.get("date")).toList());
        EntryIds ids = new EntryIds("rv"), incomeKeys = new EntryIds("rvp");
        int next = 0;
        for (RevolutSheet.Line line : sheet.lines()) {
            try {
                switch (line.section()) {
                    case ACCOUNT -> accountRow(out, line, stamps.get(next++), ids);
                    case SELLS -> {
                        security(source, line);
                        out.skipped(line.number(), "PNL_LOOKUP", "Realised sale summary; used only for the ISIN of " + line.get("symbol"));
                    }
                    case INCOME -> incomeRow(source, out, line, incomeKeys);
                    case CFD -> out.failed(line.number(), "CFD_EXPORT", "This is Revolut's CFD statement. CFDs are declared on "
                            + "Doh-IFI, which is not supported; import only the stock statements");
                    case UNKNOWN -> out.failed(line.number(), "UNKNOWN_LAYOUT", "No known header above this row");
                }
            } catch (IllegalArgumentException | java.time.DateTimeException | ArithmeticException e) {
                out.failed(line.number(), "BAD_ROW", "Cannot read the row: " + e.getMessage());
            }
        }
    }

    private void accountRow(ImportResult.Builder out, RevolutSheet.Line line, RevolutValues.Stamp stamp, EntryIds ids) {
        if (stamp == null) {
            String raw = line.get("date");
            throw new IllegalArgumentException(raw.contains("/")
                    ? "cannot tell whether '" + raw + "' is day/month or month/day; export a new account statement"
                    : "unreadable date '" + raw + "'");
        }
        String currency = line.get("currency");
        String type = line.get("type").toUpperCase(java.util.Locale.ROOT);
        String ticker = line.get("ticker");
        BigDecimal quantity = line.get("quantity").isEmpty() ? null : new BigDecimal(line.get("quantity"));
        BigDecimal price = RevolutValues.amount(line.get("price per share"), currency);
        BigDecimal total = RevolutValues.amount(line.get("total amount"), currency);
        String id = ids.derive(stamp.time().toString(), ticker, type.startsWith("BUY") ? "BUY" : type.startsWith("SELL") ? "SELL" : type,
                plain(quantity), plain(total), currency);
        if (!seen.add(id)) {
            out.skipped(line.number(), "DUPLICATE_ROW", "Same transaction as in another file of this import");
            return;
        }
        LocalDate date = stamp.utc() ? stamp.time().atOffset(ZoneOffset.UTC).atZoneSameInstant(context.zone()).toLocalDate() : stamp.time().toLocalDate();
        rows.add(new Row(out, line.number(), id, stamp, date, ticker, type, quantity, price, total, currency));
    }

    private void security(StatementSource source, RevolutSheet.Line line) {
        String ticker = line.get("symbol"), isin = line.get("isin");
        if (ticker.isEmpty() || !isin.matches("[A-Z]{2}[A-Z0-9]{9}\\d")) return;
        securities.computeIfAbsent(ticker, t -> new LinkedHashMap<>())
                .putIfAbsent(isin, new Security(isin, line.get("security name"), source.name(), line.number()));
    }

    private void incomeRow(StatementSource source, ImportResult.Builder out, RevolutSheet.Line line, EntryIds keys) {
        security(source, line);
        String currency = line.get("currency");
        BigDecimal gross = RevolutValues.amount(line.get("gross amount"), currency);
        BigDecimal tax = RevolutValues.amount(line.get("withholding tax"), currency);
        BigDecimal net = RevolutValues.amount(line.get("net amount"), currency);
        LocalDate date = RevolutValues.day(line.get("date"));
        if (gross == null || gross.signum() <= 0 || line.get("symbol").isEmpty()) {
            out.skipped(line.number(), "PNL_NOT_A_DIVIDEND", "No gross dividend on this profit-and-loss row");
            return;
        }
        if (tax == null) tax = BigDecimal.ZERO;
        if (net == null) net = gross.subtract(tax);
        if (tax.signum() < 0 || gross.subtract(tax).subtract(net).abs().compareTo(CENT) > 0) {
            throw new IllegalArgumentException("gross " + gross + " minus tax " + tax + " is not the net amount " + net);
        }
        if (!seen.add(keys.derive(date.toString(), line.get("symbol"), plain(gross), plain(tax), currency))) {
            out.skipped(line.number(), "DUPLICATE_ROW", "Same dividend as in another file of this import");
            return;
        }
        String country = line.get("country").matches("[A-Z]{2}") ? line.get("country") : null;
        incomes.add(new Income(out, line.number(), date, line.get("symbol"), gross, tax, net, currency, country));
    }

    // ---- trades and share movements -----------------------------------------------------------------------------

    private void trades() {
        Map<String, BigDecimal> position = new HashMap<>();
        for (Row r : rows) {
            try {
                trade(r, position);
            } catch (IllegalArgumentException e) {
                r.out().failed(r.line(), "BAD_ROW", "Cannot use the row: " + e.getMessage());
            }
        }
    }

    private void trade(Row r, Map<String, BigDecimal> position) {
        String type = r.type();
        if (type.equals("BUY") || type.startsWith("BUY - ") || type.equals("SELL") || type.startsWith("SELL - ")) {
            buyOrSell(r, type.startsWith("BUY") ? Trade.Side.BUY : Trade.Side.SELL, position);
        } else if (type.equals("STOCK SPLIT")) {
            split(r, position);
        } else if (type.startsWith("MERGER") || type.startsWith("SPIN") || type.equals("POSITION CLOSURE")
                || (type.equals("REWARD") && r.quantity() != null)) {
            if (r.quantity() != null) position.merge(r.ticker(), r.quantity(), BigDecimal::add);
            r.out().mapped(r.line(), new CorporateAction(r.id(), BROKER, ACCOUNT, r.date(), r.out().ref(r.line()), instrument(r),
                    CorporateAction.Type.UNSUPPORTED, null, null, "Revolut: " + type));
        } else if (type.equals("DIVIDEND") || type.startsWith("DIVIDEND TAX")) {
            // joined with the profit-and-loss statement afterwards
        } else if (type.startsWith("TRANSFER FROM REVOLUT") && type.endsWith("UAB")) {
            r.out().skipped(r.line(), "ENTITY_TRANSFER", "Move between Revolut companies; not a purchase or sale");
        } else if (type.equals("CASH TOP-UP") || type.equals("CASH WITHDRAWAL") || type.replace('_', ' ').startsWith("CUSTODY FEE")) {
            r.out().skipped(r.line(), "CASH_MOVEMENT", type + " is not a taxable event");
        } else if (type.equals("RETURN OF CAPITAL") || type.equals("BOND COUPON") || type.equals("REWARD")) {
            r.out().skipped(r.line(), type.equals("REWARD") ? "CASH_REWARD" : type.replace(' ', '_'),
                    type + " of " + plain(r.total()) + " " + r.currency() + " for " + r.ticker()
                            + " is not imported; check how it must be declared", Diagnostic.Severity.WARNING);
        } else {
            r.out().failed(r.line(), "UNKNOWN_TYPE", "Unknown transaction type '" + type + "'");
        }
    }

    private void buyOrSell(Row r, Trade.Side side, Map<String, BigDecimal> position) {
        if (r.quantity() == null || r.price() == null || r.total() == null) {
            throw new IllegalArgumentException("a trade needs quantity, price and total amount");
        }
        BigDecimal quantity = r.quantity().abs();
        BigDecimal value = quantity.multiply(r.price());
        BigDecimal extra = side == Trade.Side.BUY ? r.total().abs().subtract(value) : value.subtract(r.total().abs());
        // price and total are rounded to cents in the export, so a difference this small is not a fee
        BigDecimal tolerance = quantity.multiply(HALF_CENT).add(CENT);
        if (extra.compareTo(tolerance.negate()) < 0) {
            r.out().failed(r.line(), "AMOUNT_MISMATCH", "Quantity " + plain(quantity) + " x price " + plain(r.price())
                    + " does not fit the total amount " + plain(r.total()));
            return;
        }
        BigDecimal fee = extra.compareTo(tolerance) > 0 ? extra.setScale(2, RoundingMode.HALF_UP) : BigDecimal.ZERO;
        Trade trade = new Trade(r.id(), BROKER, ACCOUNT, r.date(), r.out().ref(r.line()), instrument(r), side, quantity,
                r.price(), r.currency(), fee, r.currency());
        position.merge(r.ticker(), side == Trade.Side.BUY ? quantity : quantity.negate(), BigDecimal::add);
        r.out().mapped(r.line(), trade);
        if (side == Trade.Side.SELL && trade.instrument().isin() == null && reportedTickers.add("missing " + r.ticker())) {
            r.out().diagnostic(Diagnostic.warning("ISIN_NEEDS_PNL", "No ISIN for the sold security " + r.ticker() + "." + PNL_HINT,
                    r.out().ref(r.line())));
        }
    }

    /** The statement gives the shares added (negative for a reverse split), so the ratio needs the position before it. */
    private void split(Row r, Map<String, BigDecimal> position) {
        BigDecimal before = position.getOrDefault(r.ticker(), BigDecimal.ZERO);
        BigDecimal after = r.quantity() == null ? BigDecimal.ZERO : before.add(r.quantity());
        if (before.signum() <= 0 || after.signum() <= 0) {
            r.out().failed(r.line(), "SPLIT_WITHOUT_POSITION", "The split of " + r.ticker() + " needs the shares held before it; "
                    + "export the account statement for the whole history");
            return;
        }
        SplitRatio ratio = SplitRatio.of(before, after, SPLIT_TOLERANCE);
        position.put(r.ticker(), after);
        r.out().mapped(r.line(), new CorporateAction(r.id(), BROKER, ACCOUNT, r.date(), r.out().ref(r.line()), instrument(r),
                CorporateAction.Type.SPLIT, ratio.newQuantity(), ratio.oldQuantity(), "Revolut stock split"));
    }

    private Instrument instrument(Row r) {
        Map<String, Security> known = securities.getOrDefault(r.ticker(), Map.of());
        if (known.size() > 1 && reportedTickers.add("ambiguous " + r.ticker())) {
            r.out().diagnostic(Diagnostic.error("TICKER_AMBIGUOUS", "Ticker " + r.ticker() + " stands for several ISINs "
                    + known.keySet() + "; add the right one with the instrument master", r.out().ref(r.line())));
        }
        if (known.size() != 1) return new Instrument(null, r.ticker(), r.ticker(), Instrument.AssetClass.OTHER);
        Security s = known.values().iterator().next();
        if (reportedTickers.add("isin " + r.ticker())) {
            r.out().diagnostic(Diagnostic.info("ISIN_FROM_PNL", "ISIN " + s.isin() + " of " + r.ticker() + " taken from " + s.file()
                    + " line " + s.line(), r.out().ref(r.line())));
        }
        String name = s.name().isEmpty() ? r.ticker() : s.name();
        return new Instrument(s.isin(), r.ticker(), name,
                name.matches("(?i).*\\bETF\\b.*") ? Instrument.AssetClass.ETF : Instrument.AssetClass.OTHER);
    }

    // ---- dividends ----------------------------------------------------------------------------------------------

    private void dividends() {
        List<Row> open = cancelCorrections(rows.stream().filter(r -> r.type().startsWith("DIVIDEND")).toList());
        Map<String, List<Row>> groups = new LinkedHashMap<>();
        for (Row r : open) {
            if (r.total() == null) r.out().failed(r.line(), "BAD_ROW", "A dividend row without an amount");
            else groups.computeIfAbsent(r.ticker() + "|" + r.statementDate() + "|" + r.currency(), k -> new ArrayList<>()).add(r);
        }
        groups.values().forEach(this::dividend);
    }

    /** Revolut often books a tax correction and its reversal within seconds; such pairs change nothing. */
    private List<Row> cancelCorrections(List<Row> dividends) {
        List<Row> open = new ArrayList<>(dividends);
        Set<Row> cancelled = new LinkedHashSet<>();
        for (Row a : dividends) {
            if (!a.type().startsWith("DIVIDEND TAX") || a.total() == null || cancelled.contains(a)) continue;
            dividends.stream().filter(b -> b != a && !cancelled.contains(b) && b.type().startsWith("DIVIDEND TAX")
                            && b.total() != null && b.ticker().equals(a.ticker()) && b.currency().equals(a.currency())
                            && b.statementDate().equals(a.statementDate()) && b.total().add(a.total()).signum() == 0)
                    .findFirst().ifPresent(b -> {
                        cancelled.add(a);
                        cancelled.add(b);
                    });
        }
        cancelled.forEach(r -> r.out().skipped(r.line(), "TAX_CORRECTION_CANCELLED", "Tax correction reversed on the same day"));
        open.removeAll(cancelled);
        return open;
    }

    private void dividend(List<Row> group) {
        Row first = group.get(0);
        if (group.stream().noneMatch(r -> r.type().equals("DIVIDEND"))) {
            fail(group, "UNMATCHED_TAX_CORRECTION", "A dividend tax correction for " + first.ticker() + " on " + first.statementDate()
                    + " has no dividend on that day; declare it by hand");
            return;
        }
        BigDecimal net = group.stream().map(Row::total).reduce(BigDecimal.ZERO, BigDecimal::add);
        List<Income> sameDay = incomeOn(first, first.statementDate());
        List<Income> match = sameDay;
        for (int shift : new int[] {-1, 1}) { // the two statements may disagree about the date around midnight
            if (match.isEmpty() && fits(incomeOn(first, first.statementDate().plusDays(shift)), net)) {
                match = incomeOn(first, first.statementDate().plusDays(shift));
            }
        }
        if (match.isEmpty()) {
            fail(group, "DIVIDEND_NEEDS_PNL", "The account statement shows only the net dividend of " + first.ticker() + " on "
                    + first.statementDate() + "; the gross amount and foreign tax are missing." + PNL_HINT);
            return;
        }
        if (!fits(match, net)) {
            fail(group, "DIVIDEND_NOT_RECONCILED", "Dividend of " + first.ticker() + " on " + first.statementDate() + ": the account "
                    + "statement shows " + plain(net) + " " + first.currency() + " net, the profit-and-loss statement something else");
            return;
        }
        pay(group, match);
    }

    private List<Income> incomeOn(Row row, LocalDate date) {
        return incomes.stream().filter(i -> i.ticker().equals(row.ticker()) && i.date().equals(date) && i.currency().equals(row.currency())).toList();
    }

    private static boolean fits(List<Income> match, BigDecimal net) {
        if (match.isEmpty()) return false;
        BigDecimal stated = match.stream().map(Income::net).reduce(BigDecimal.ZERO, BigDecimal::add);
        return stated.subtract(net).abs().compareTo(CENT.multiply(BigDecimal.valueOf(match.size()))) <= 0;
    }

    private void pay(List<Row> group, List<Income> match) {
        Row first = group.get(0);
        Income head = match.get(0);
        BigDecimal gross = match.stream().map(Income::gross).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal tax = match.stream().map(Income::tax).reduce(BigDecimal.ZERO, BigDecimal::add);
        String id = dividendIds.derive(head.date().toString(), head.ticker(), head.currency(), plain(gross), plain(tax));
        head.out().mapped(head.line(), new DividendPayment(id, BROKER, ACCOUNT, first.date(), head.out().ref(head.line()),
                instrument(first), gross, tax, head.currency(), head.country()));
        match.stream().skip(1).forEach(i -> i.out().merged(i.line(), head.line(), "DIVIDEND_PARTS", "Part of the same dividend"));
        for (Row r : group) {
            r.out().skipped(r.line(), "DIVIDEND_FROM_PNL", "Gross amount and tax taken from the profit-and-loss statement, line " + head.line());
        }
        incomes.removeAll(match);
    }

    private static void fail(List<Row> group, String code, String message) {
        group.forEach(r -> r.out().failed(r.line(), code, message));
    }

    /** Profit-and-loss dividends the account statements did not show. */
    private void leftoverIncome() {
        LocalDate from = rows.isEmpty() ? null : rows.get(0).statementDate();
        LocalDate to = rows.isEmpty() ? null : rows.get(rows.size() - 1).statementDate();
        for (Income i : incomes) {
            if (rows.isEmpty()) {
                i.out().failed(i.line(), "REVOLUT_STATEMENT_MISSING", "Import the account statement together with the profit-and-loss statement");
            } else if (i.date().isBefore(from) || i.date().isAfter(to)) {
                i.out().skipped(i.line(), "PNL_OUTSIDE_STATEMENT", "Dividend outside the period of the account statement",
                        Diagnostic.Severity.WARNING);
            } else {
                i.out().skipped(i.line(), "PNL_DIVIDEND_UNMATCHED", "Dividend of " + i.ticker() + " on " + i.date()
                        + " is not in the account statement and was not imported", Diagnostic.Severity.WARNING);
            }
        }
    }

    private static String plain(BigDecimal n) {
        return n == null ? "" : n.stripTrailingZeros().toPlainString();
    }
}
