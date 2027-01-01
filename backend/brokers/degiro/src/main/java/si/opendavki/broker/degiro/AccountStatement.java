package si.opendavki.broker.degiro;

import static si.opendavki.broker.degiro.Values.cell;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import si.opendavki.broker.Csv;
import si.opendavki.broker.EntryIds;
import si.opendavki.broker.ImportResult;
import si.opendavki.ledger.Diagnostic;
import si.opendavki.ledger.DividendPayment;

/** The Account export: only dividends and the tax withheld on them are taken; trades come from Transactions. */
final class AccountStatement {
    private static final Pattern TAX = Pattern.compile("(dividend tax|dividendbelasting|retención del dividendo|imposto sobre dividendo)");
    private static final Pattern DIVIDEND = Pattern.compile("(dividend|dividendo|fund distribution)");
    /** Descriptions that are never income to declare: trades, fees, currency conversion and moves of cash. */
    private static final Pattern NOT_INCOME = Pattern.compile("(buy|sell|koop|verkoop|compra|venta|venda) .*|.*(fee|kosten|costes|custos|comisión|"
            + "fx |valuta |deposit|withdrawal|ideal|sofort|cash sweep|money market|transfer|flatex deposit).*|fx (credit|debit)");

    private record Row(int line, LocalDate date, String isin, String product, String description, String currency, BigDecimal amount) {}

    private final ImportResult.Builder out;
    private final List<String> header;
    private final EntryIds ids = new EntryIds("degiro-div");

    AccountStatement(ImportResult.Builder out, List<String> header) {
        this.out = out;
        this.header = header;
    }

    void read(List<Csv.Row> data) {
        Map<String, List<Row>> dividends = new LinkedHashMap<>();
        for (Csv.Row row : data) {
            try {
                row(row, dividends);
            } catch (IllegalArgumentException | java.time.DateTimeException e) {
                out.failed(row.line(), "BAD_ROW", "Cannot use the row: " + e.getMessage());
            }
        }
        dividends.values().forEach(this::dividend);
    }

    private void row(Csv.Row row, Map<String, List<Row>> dividends) {
        List<String> c = row.cells();
        int change = Values.required(header, "Change", "Mutatie", "Variación", "Mudança");
        int description = Values.required(header, "Description", "Omschrijving", "Descripción", "Descrição");
        if (cell(c, 0).isEmpty()) {
            if (!cell(c, change + 1).isEmpty()) throw new IllegalArgumentException("an amount without a date");
            out.skipped(row.line(), "CONTINUATION", "Text wrapped from the row above");
            return;
        }
        String text = cell(c, description);
        String lower = text.toLowerCase(Locale.ROOT);
        boolean tax = TAX.matcher(lower).matches();
        if (tax || DIVIDEND.matcher(lower).matches()) {
            Row r = new Row(row.line(), Values.date(cell(c, 2)), cell(c, Values.required(header, "ISIN")),
                    cell(c, Values.required(header, "Product", "Producto", "Produto")), lower, cell(c, change),
                    Values.number(cell(c, change + 1)));
            dividends.computeIfAbsent(r.date() + "|" + r.isin() + "|" + r.currency(), k -> new ArrayList<>()).add(r);
        } else if (lower.contains("interest") || lower.contains("rente") || lower.contains("interés")) {
            out.skipped(row.line(), "INTEREST_NOT_IMPORTED", "'" + text + "' is not imported: bank interest is declared separately",
                    Diagnostic.Severity.WARNING);
        } else if (NOT_INCOME.matcher(lower).matches()) {
            out.skipped(row.line(), "NOT_INCOME", "Not income: trades are read from the Transactions export");
        } else {
            out.skipped(row.line(), "UNKNOWN_DESCRIPTION", "'" + text + "' is not imported; check that it holds nothing to declare",
                    Diagnostic.Severity.WARNING);
        }
    }

    private void dividend(List<Row> rows) {
        List<Row> paid = rows.stream().filter(r -> !TAX.matcher(r.description()).matches()).toList();
        BigDecimal gross = sum(paid);
        BigDecimal withheld = sum(rows).subtract(gross).negate();
        Row first = paid.isEmpty() ? rows.get(0) : paid.get(0);
        if (gross.signum() == 0 && withheld.signum() == 0) {
            rows.forEach(r -> out.skipped(r.line(), "DIVIDEND_REVERSED", "Dividend and its reversal cancel out"));
        } else if (gross.signum() <= 0 || withheld.signum() < 0) {
            rows.forEach(r -> out.failed(r.line(), "DIVIDEND_NEEDS_REVIEW", "Dividend rows of " + first.product() + " net to "
                    + gross.toPlainString() + " with tax " + withheld.toPlainString() + " (a correction of an earlier day?); handle it by hand"));
        } else {
            String id = ids.derive(first.date().toString(), first.isin(), first.currency(), gross.toPlainString(), withheld.toPlainString());
            out.mapped(first.line(), new DividendPayment(id, "degiro", "degiro", first.date(), out.ref(first.line()),
                    Values.instrument(first.isin(), first.product()), gross, withheld, first.currency(),
                    first.isin().matches("[A-Z]{2}.*") ? first.isin().substring(0, 2) : null));
            rows.stream().filter(r -> r != first).forEach(r -> out.merged(r.line(), first.line(), "DIVIDEND_ROWS_MERGED",
                    "Same instrument, day and currency"));
        }
    }

    private static BigDecimal sum(List<Row> rows) {
        return rows.stream().map(Row::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}
