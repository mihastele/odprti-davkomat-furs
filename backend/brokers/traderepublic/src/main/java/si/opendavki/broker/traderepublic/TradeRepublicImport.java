package si.opendavki.broker.traderepublic;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import si.opendavki.broker.Csv;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.StatementSource;
import si.opendavki.ledger.CorporateAction;
import si.opendavki.ledger.Diagnostic;
import si.opendavki.ledger.DividendPayment;
import si.opendavki.ledger.Instrument;
import si.opendavki.ledger.Trade;

/** One import of Trade Republic exports, read together so that a correction can find the booking it restates. */
final class TradeRepublicImport {
    private static final String BROKER = "traderepublic";
    private static final BigDecimal TWO_CENTS = new BigDecimal("0.02");

    private record Row(ImportResult.Builder out, int line, Map<String, String> cells) {
        String get(String column) { return cells.getOrDefault(column, "").trim(); }
        String type() { return get("type"); }
        String isin() { return get("symbol"); }
        String id() { return get("transaction_id"); }
        boolean security() { return !isin().isEmpty(); }
        String account() { return get("account_type").toLowerCase(java.util.Locale.ROOT); }
        si.opendavki.ledger.SourceRef ref() { return out.ref(line); }
        BigDecimal number(String column) {
            String v = get(column);
            if (v.isEmpty()) throw new IllegalArgumentException("no " + column);
            return new BigDecimal(v);
        }
        BigDecimal optional(String column) { return get(column).isEmpty() ? BigDecimal.ZERO : number(column); }
        LocalDate date() { return LocalDate.parse(get("date")); }
    }

    /** A dividend as it stands after any corrections; {@code date} stays that of the first booking. */
    private record Booking(Row row, LocalDate date) {}

    private final List<ImportResult.Builder> builders = new ArrayList<>();
    private final List<Integer> counts = new ArrayList<>();
    private final List<Row> rows = new ArrayList<>();

    List<ImportResult> run(List<StatementSource> sources) {
        Set<String> seen = new HashSet<>();
        for (StatementSource source : sources) load(source, seen);
        rows.sort(Comparator.comparing((Row r) -> r.get("datetime")));
        boolean adult = rows.stream().anyMatch(r -> !r.account().equals("junior"));
        List<Row> dividends = new ArrayList<>(), migrations = new ArrayList<>();
        for (Row r : rows) {
            try {
                if (adult && r.account().equals("junior")) {
                    r.out().skipped(r.line(), "JUNIOR_ACCOUNT", "A child's account is declared under the child's own tax number; "
                            + "it is left out", Diagnostic.Severity.WARNING);
                } else {
                    row(r, dividends, migrations);
                }
            } catch (IllegalArgumentException | java.time.DateTimeException | ArithmeticException e) {
                r.out().failed(r.line(), "BAD_ROW", "Cannot use the row: " + e.getMessage());
            }
        }
        dividends(dividends);
        migrations(migrations);
        List<ImportResult> results = new ArrayList<>();
        for (int i = 0; i < builders.size(); i++) results.add(builders.get(i).build(counts.get(i)));
        return results;
    }

    private void load(StatementSource source, Set<String> seen) {
        ImportResult.Builder out = ImportResult.builder(source, BROKER);
        builders.add(out);
        String text = source.text();
        char delimiter = text.lines().findFirst().orElse("").contains(";") ? ';' : ',';
        List<Csv.Row> lines;
        try {
            lines = Csv.parse(text, delimiter);
        } catch (IllegalArgumentException e) {
            out.diagnostic(Diagnostic.error("UNREADABLE_FILE", "Cannot read " + source.name() + ": " + e.getMessage(), out.ref(1)));
            counts.add(0);
            return;
        }
        counts.add(Math.max(0, lines.size() - 1));
        for (Csv.Row line : lines.stream().skip(1).toList()) {
            if (line.cells().size() != lines.get(0).cells().size()) {
                out.failed(line.line(), "COLUMN_COUNT", "The row does not have as many cells as the header");
                continue;
            }
            Map<String, String> cells = new HashMap<>();
            for (int i = 0; i < line.cells().size(); i++) cells.put(lines.get(0).cells().get(i), line.cells().get(i));
            Row row = new Row(out, line.line(), cells);
            if (row.id().isEmpty()) out.failed(line.line(), "BAD_ROW", "No transaction_id");
            else if (!seen.add(row.id())) out.skipped(line.line(), "DUPLICATE_ROW", "Transaction already read from another file");
            else rows.add(row);
        }
    }

    private void row(Row r, List<Row> dividends, List<Row> migrations) {
        String type = r.type();
        switch (type) {
            case "BUY", "SELL", "SAVINGS_PLAN_EXECUTED" -> trade(r, type.equals("SELL") ? Trade.Side.SELL : Trade.Side.BUY);
            case "DIVIDEND", "DISTRIBUTION" -> dividends.add(r);
            case "MIGRATION" -> migrations.add(r);
            case "INTEREST_PAYMENT" -> r.out().skipped(r.line(), "INTEREST_NOT_IMPORTED", "Interest of " + r.get("amount") + " "
                    + r.get("currency") + " is not imported: interest on an EU bank account is declared separately from Doh-Obr",
                    Diagnostic.Severity.WARNING);
            case "DIVIDEND_EQUIVALENT_PAYMENT" -> r.out().skipped(r.line(), "RETURN_OF_CAPITAL", "Capital distribution of "
                    + r.get("amount") + " " + r.get("currency") + " for " + r.isin() + " is not imported", Diagnostic.Severity.WARNING);
            case "BENEFITS_SAVEBACK", "STOCKPERK", "BONUS", "GIFT" -> {
                if (r.security() && r.optional("shares").signum() != 0) {
                    r.out().failed(r.line(), "FREE_SHARES", "Shares received as a reward (" + r.isin() + "); their acquisition value "
                            + "must be entered by hand");
                } else {
                    r.out().skipped(r.line(), "CASH_REWARD", type + " of " + r.get("amount") + " " + r.get("currency")
                            + " is not imported", Diagnostic.Severity.WARNING);
                }
            }
            case "TAX_OPTIMIZATION", "EARNINGS", "PRE_DETERMINED_TAX_BASE" ->
                    r.out().skipped(r.line(), "GERMAN_TAX_ROW", "German tax bookkeeping; produces no entry");
            default -> other(r);
        }
    }

    private void other(Row r) {
        String type = r.type();
        if (!r.security() && (type.startsWith("CUSTOMER_") || type.startsWith("TRANSFER_") || type.startsWith("CARD_"))) {
            r.out().skipped(r.line(), "CASH_MOVEMENT", type + " is not a taxable event");
        } else if (r.security()) {
            unsupported(r, "Trade Republic: " + type);
        } else {
            r.out().failed(r.line(), "UNKNOWN_TYPE", "Unknown transaction type '" + type + "'");
        }
    }

    private void unsupported(Row r, String description) {
        r.out().mapped(r.line(), new CorporateAction(r.id(), BROKER, r.account(), r.date(), r.ref(), instrument(r),
                CorporateAction.Type.UNSUPPORTED, null, null, description));
    }

    private void trade(Row r, Trade.Side side) {
        String assetClass = r.get("asset_class");
        if (!assetClass.equals("STOCK") && !assetClass.equals("FUND")) {
            r.out().skipped(r.line(), "UNSUPPORTED_ASSET_CATEGORY", "'" + assetClass + "' is not supported (separate tax treatment): "
                    + r.get("name"), Diagnostic.Severity.WARNING);
            return;
        }
        BigDecimal quantity = r.number("shares").abs();
        BigDecimal price = r.number("price");
        BigDecimal amount = r.number("amount").abs();
        if (quantity.multiply(price).subtract(amount).abs().compareTo(TWO_CENTS) > 0) {
            r.out().failed(r.line(), "AMOUNT_MISMATCH", "shares x price does not give the amount " + amount.toPlainString());
            return;
        }
        BigDecimal charge = r.optional("fee"); // a charge is negative
        BigDecimal fee = charge.signum() < 0 ? charge.negate() : BigDecimal.ZERO;
        String currency = r.get("currency");
        r.out().mapped(r.line(), new Trade(r.id(), BROKER, r.account(), r.date(), r.ref(), instrument(r), side, quantity, price,
                currency, fee, currency));
        if (r.optional("tax").signum() != 0) {
            r.out().diagnostic(Diagnostic.warning("TAX_ON_TRADE", "Trade Republic took " + r.get("tax") + " " + currency
                    + " of tax on this trade; it is not credited in the declaration", r.ref()));
        }
    }

    // ---- dividends --------------------------------------------------------------------------------------------------

    /**
     * A correction arrives as a reversal of the old booking followed by a new one, up to a year later. The old pair cancels
     * and the new booking takes the old date: that is when the dividend was received.
     */
    private void dividends(List<Row> dividends) {
        List<Booking> booked = new ArrayList<>();
        List<Booking> reversed = new ArrayList<>();
        for (Row r : dividends) {
            try {
                if (r.number("amount").signum() < 0) {
                    Booking original = original(booked, r);
                    if (original == null) {
                        r.out().failed(r.line(), "DIVIDEND_REVERSAL_UNMATCHED", "Reversal of a dividend of " + r.isin() + " that is not "
                                + "in the imported files; export the whole history");
                        continue;
                    }
                    booked.remove(original);
                    reversed.add(original);
                    original.row().out().skipped(original.row().line(), "DIVIDEND_REVERSED", "Reversed later by a correction");
                    r.out().skipped(r.line(), "DIVIDEND_REVERSAL", "Reverses an earlier booking");
                } else {
                    Booking old = reversed.stream().filter(b -> sameDividend(b.row(), r)).findFirst().orElse(null);
                    if (old != null) {
                        reversed.remove(old);
                        r.out().diagnostic(Diagnostic.warning("DIVIDEND_CORRECTED", "Dividend of " + r.isin() + " was rebooked on "
                                + r.date() + "; it keeps the date " + old.date() + " of the first booking", r.ref()));
                    }
                    booked.add(new Booking(r, old == null ? r.date() : old.date()));
                }
            } catch (IllegalArgumentException | java.time.DateTimeException e) {
                r.out().failed(r.line(), "BAD_ROW", "Cannot use the row: " + e.getMessage());
            }
        }
        for (Booking b : reversed) {
            b.row().out().diagnostic(Diagnostic.warning("DIVIDEND_CANCELLED", "A dividend of " + b.row().isin() + " on " + b.date()
                    + " was reversed and not booked again", b.row().ref()));
        }
        for (Booking b : booked) {
            try {
                pay(b);
            } catch (IllegalArgumentException | ArithmeticException e) {
                b.row().out().failed(b.row().line(), "BAD_ROW", "Cannot use the row: " + e.getMessage());
            }
        }
    }

    private static Booking original(List<Booking> booked, Row reversal) {
        for (int i = booked.size() - 1; i >= 0; i--) {
            Row r = booked.get(i).row();
            if (r.isin().equals(reversal.isin()) && r.number("amount").add(reversal.number("amount")).signum() == 0
                    && r.optional("tax").add(reversal.optional("tax")).signum() == 0) {
                return booked.get(i);
            }
        }
        return null;
    }

    private static boolean sameDividend(Row a, Row b) {
        return a.isin().equals(b.isin()) && a.optional("shares").compareTo(b.optional("shares")) == 0
                && a.get("original_currency").equals(b.get("original_currency"))
                && a.optional("original_amount").compareTo(b.optional("original_amount")) == 0;
    }

    /**
     * Gross is taken in the currency it was paid in, so the declaration converts it with Banka Slovenije's rate. Tax is only
     * given in euros and is turned back with Trade Republic's own rate ({@code fx_rate}, euros per unit).
     */
    private void pay(Booking b) {
        Row r = b.row();
        BigDecimal grossEur = r.number("amount");
        BigDecimal taxEur = r.optional("tax").negate();
        String currency = r.get("currency");
        BigDecimal gross = grossEur, tax = taxEur;
        if (!r.get("original_currency").isEmpty() && !r.get("original_currency").equals(currency)) {
            BigDecimal rate = r.number("fx_rate");
            gross = r.number("original_amount");
            if (gross.multiply(rate).subtract(grossEur).abs().compareTo(TWO_CENTS) > 0) {
                r.out().failed(r.line(), "AMOUNT_MISMATCH", "original_amount x fx_rate does not give the amount " + grossEur.toPlainString());
                return;
            }
            tax = taxEur.divide(rate, 6, RoundingMode.HALF_UP);
            currency = r.get("original_currency");
        }
        if (tax.signum() < 0) {
            r.out().failed(r.line(), "TAX_REFUND", "The tax on this dividend is a refund; handle it by hand");
            return;
        }
        String isin = r.isin();
        r.out().mapped(r.line(), new DividendPayment(r.id(), BROKER, r.account(), b.date(), r.ref(), instrument(r), gross, tax, currency,
                isin.matches("[A-Z]{2}.*") ? isin.substring(0, 2) : null));
    }

    // ---- migrations -----------------------------------------------------------------------------------------------

    /** Moving a holding inside Trade Republic is booked as shares out and the same shares in; it is not a sale. */
    private void migrations(List<Row> migrations) {
        List<Row> open = new ArrayList<>(migrations);
        while (!open.isEmpty()) {
            Row a = open.remove(0);
            try {
                Row b = open.stream().filter(o -> o.isin().equals(a.isin()) && o.account().equals(a.account())
                        && o.number("shares").add(a.number("shares")).signum() == 0).findFirst().orElse(null);
                if (b == null) {
                    unsupported(a, "Trade Republic: migration without its counterpart");
                } else {
                    open.remove(b);
                    a.out().skipped(a.line(), "MIGRATION", "Holding of " + a.isin() + " moved; not a sale");
                    b.out().skipped(b.line(), "MIGRATION", "Holding of " + b.isin() + " moved; not a purchase");
                }
            } catch (IllegalArgumentException | java.time.DateTimeException e) {
                a.out().failed(a.line(), "BAD_ROW", "Cannot use the row: " + e.getMessage());
            }
        }
    }

    private static Instrument instrument(Row r) {
        String isin = r.isin().matches("[A-Z]{2}[A-Z0-9]{9}\\d") ? r.isin() : null;
        String name = r.get("name").isEmpty() ? r.isin() : r.get("name");
        Instrument.AssetClass assetClass = switch (r.get("asset_class")) {
            case "STOCK" -> Instrument.AssetClass.STOCK;
            case "FUND" -> Instrument.AssetClass.FUND;
            default -> Instrument.AssetClass.OTHER;
        };
        return new Instrument(isin, isin == null ? r.isin() : null, name, assetClass);
    }
}
