package si.opendavki.broker.degiro;

import static si.opendavki.broker.degiro.Values.cell;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import si.opendavki.broker.Csv;
import si.opendavki.broker.EntryIds;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.SplitRatio;
import si.opendavki.ledger.CorporateAction;
import si.opendavki.ledger.Diagnostic;
import si.opendavki.ledger.Instrument;
import si.opendavki.ledger.Trade;

/** The Transactions export: one row per execution. Fees are in euros; the price is in the product's currency. */
final class Transactions {
    private static final Pattern ORDER_ID = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    private record Row(int line, LocalDate date, String time, String isin, String product, BigDecimal quantity, BigDecimal price,
                       String currency, BigDecimal localValue, BigDecimal fee, String order) {}

    private final ImportResult.Builder out;
    private final List<String> header;
    private final EntryIds ids = new EntryIds("degiro");

    Transactions(ImportResult.Builder out, List<String> header) {
        this.out = out;
        this.header = header;
    }

    void read(List<Csv.Row> data) {
        List<Row> rows = new ArrayList<>();
        for (Csv.Row row : data) {
            try {
                rows.add(parse(row));
            } catch (IllegalArgumentException | java.time.DateTimeException e) {
                out.failed(row.line(), "BAD_ROW", "Cannot use the row: " + e.getMessage());
            }
        }
        // Splits and ISIN changes are booked as a sale and a purchase without an order or a fee.
        boolean ordersKnown = rows.stream().anyMatch(r -> !r.order().isEmpty());
        while (!rows.isEmpty()) {
            Row row = rows.remove(0);
            try {
                Row other = ordersKnown && orderless(row) ? counterpart(row, rows) : null;
                if (other != null) {
                    rows.remove(other);
                    exchange(row, other);
                } else if (row.price().signum() == 0) {
                    unsupported(row, "DEGIRO: shares booked at price 0");
                } else {
                    trade(row, ordersKnown);
                }
            } catch (IllegalArgumentException | ArithmeticException e) {
                out.failed(row.line(), "BAD_ROW", "Cannot use the row: " + e.getMessage());
            }
        }
    }

    private Row parse(Csv.Row row) {
        List<String> c = row.cells();
        int price = Values.required(header, "Price", "Koers", "Precio");
        int local = Values.required(header, "Local value", "Lokale waarde", "Valor local");
        String currency = cell(c, price + 1);
        BigDecimal fee = BigDecimal.ZERO;
        for (int i = 0; i < header.size(); i++) {
            String name = header.get(i).toLowerCase(Locale.ROOT);
            if (!(name.contains("fee") || name.contains("costs") || name.contains("kosten") || name.contains("costes"))) continue;
            if (cell(c, i).isEmpty()) continue;
            // older layouts give the currency in the unnamed column after the amount; newer ones name EUR in the header
            String feeCurrency = cell(c, i + 1);
            if (i + 1 < header.size() && header.get(i + 1).isBlank() && !feeCurrency.isEmpty() && !feeCurrency.equals("EUR")) {
                throw new IllegalArgumentException("fee in " + feeCurrency + " instead of EUR");
            }
            fee = fee.add(Values.number(cell(c, i)).abs());
        }
        String order = c.stream().map(String::trim).filter(v -> ORDER_ID.matcher(v).matches()).findFirst()
                .orElse(cell(c, Values.column(header, "Order ID", "ID Orden")));
        return new Row(row.line(), Values.date(cell(c, 0)), cell(c, 1), cell(c, Values.required(header, "ISIN")),
                cell(c, Values.required(header, "Product", "Producto")),
                Values.number(cell(c, Values.required(header, "Quantity", "Aantal", "Número"))), Values.number(cell(c, price)), currency,
                Values.number(cell(c, local)), fee, order);
    }

    private static boolean orderless(Row r) {
        return r.order().isEmpty() && r.fee().signum() == 0;
    }

    private static Row counterpart(Row row, List<Row> rows) {
        return rows.stream().filter(o -> orderless(o) && o.date().equals(row.date()) && o.time().equals(row.time())
                && o.quantity().signum() == -row.quantity().signum() && o.localValue().abs().compareTo(row.localValue().abs()) == 0)
                .findFirst().orElse(null);
    }

    /** Same ISIN: a split at the ratio of the quantities. Another ISIN: left to the user, its tax treatment is not known. */
    private void exchange(Row a, Row b) {
        Row removed = a.quantity().signum() < 0 ? a : b, added = removed == a ? b : a;
        if (removed.isin().equals(added.isin())) {
            SplitRatio ratio = SplitRatio.of(removed.quantity().abs(), added.quantity(), new BigDecimal("0.000001"));
            out.mapped(removed.line(), action(removed, CorporateAction.Type.SPLIT, ratio.newQuantity(), ratio.oldQuantity(),
                    "DEGIRO: split"));
            out.merged(added.line(), removed.line(), "SPLIT_PAIRED", "New shares of the split");
        } else {
            unsupported(removed, "DEGIRO: exchanged for " + added.isin());
            unsupported(added, "DEGIRO: received for " + removed.isin());
        }
    }

    private void unsupported(Row r, String description) {
        out.mapped(r.line(), action(r, CorporateAction.Type.UNSUPPORTED, null, null, description));
    }

    private CorporateAction action(Row r, CorporateAction.Type type, BigDecimal newQuantity, BigDecimal oldQuantity, String description) {
        return new CorporateAction(ids.derive("CA", r.date().toString(), r.isin(), r.quantity().toPlainString()), "degiro", "degiro",
                r.date(), out.ref(r.line()), Values.instrument(r.isin(), r.product()), type, newQuantity, oldQuantity, description);
    }

    private void trade(Row r, boolean ordersKnown) {
        if (r.quantity().signum() == 0) throw new IllegalArgumentException("quantity is 0");
        String currency = r.currency();
        BigDecimal price = r.price();
        if (currency.equals("GBX")) { // pence
            price = price.movePointLeft(2);
            currency = "GBP";
        }
        Instrument instrument = Values.instrument(r.isin(), r.product());
        String id = ids.derive(r.order(), r.date().toString(), r.time(), r.isin(), r.quantity().toPlainString(), r.price().toPlainString());
        out.mapped(r.line(), new Trade(id, "degiro", "degiro", r.date(), out.ref(r.line()), instrument,
                r.quantity().signum() > 0 ? Trade.Side.BUY : Trade.Side.SELL, r.quantity().abs(), price, currency,
                r.fee().setScale(Math.max(2, r.fee().scale()), RoundingMode.UNNECESSARY), "EUR"));
        if (ordersKnown && r.order().isEmpty()) {
            out.diagnostic(Diagnostic.warning("NO_ORDER_ID", "A transaction without an order number is read as a trade; check that it "
                    + "is not a corporate action", out.ref(r.line())));
        }
    }
}
