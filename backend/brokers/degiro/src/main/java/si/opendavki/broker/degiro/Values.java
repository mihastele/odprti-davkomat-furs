package si.opendavki.broker.degiro;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.List;
import java.util.Locale;
import si.opendavki.ledger.Instrument;

/** Cell access and parsing shared by both exports. Numbers follow the account's language: 1.234,56 or 1,234.56. */
final class Values {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd-MM-uuuu").withResolverStyle(ResolverStyle.STRICT);

    private Values() {}

    static String cell(List<String> cells, int i) {
        return i >= 0 && i < cells.size() ? cells.get(i).trim() : "";
    }

    /** Index of the first header cell that is one of the names, or -1. */
    static int column(List<String> header, String... names) {
        for (int i = 0; i < header.size(); i++) {
            for (String n : names) {
                if (header.get(i).trim().equalsIgnoreCase(n)) return i;
            }
        }
        return -1;
    }

    static int required(List<String> header, String... names) {
        int i = column(header, names);
        if (i < 0) throw new IllegalArgumentException("no column '" + names[0] + "'");
        return i;
    }

    /** With both separators the last one is the decimal mark; a single comma is a decimal comma. */
    static BigDecimal number(String text) {
        String v = text.replace("\u00a0", "").replace(" ", "");
        if (v.isEmpty()) throw new IllegalArgumentException("an amount is missing");
        int comma = v.lastIndexOf(','), dot = v.lastIndexOf('.');
        if (comma > dot) v = v.replace(".", "").replace(',', '.');
        else if (comma >= 0) v = v.replace(",", "");
        return new BigDecimal(v);
    }

    static LocalDate date(String text) {
        return LocalDate.parse(text, DATE);
    }

    static Instrument instrument(String isin, String product) {
        String name = product.isEmpty() ? isin : product;
        boolean etf = name.toUpperCase(Locale.ROOT).matches(".*\\b(ETF|UCITS)\\b.*");
        return new Instrument(isin.matches("[A-Z]{2}[A-Z0-9]{9}\\d") ? isin : null, product.isEmpty() ? isin : product, name,
                etf ? Instrument.AssetClass.ETF : Instrument.AssetClass.OTHER);
    }
}
