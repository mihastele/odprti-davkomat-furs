package si.opendavki.broker.revolut;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Parsing of the amount and date shapes used by the three known versions of the Revolut exports. */
final class RevolutValues {
    private static final Pattern AMOUNT = Pattern.compile(
            "(-)?\\s*(?:([A-Z]{3})\\s+|([$€£]))?\\s*(-)?\\s*(\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?|\\d+(?:\\.\\d+)?)(?:\\s*([A-Z]{3}))?");
    private static final DateTimeFormatter DAY_FIRST = DateTimeFormatter.ofPattern("dd/MM/uuuu HH:mm:ss").withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter MONTH_FIRST = DateTimeFormatter.ofPattern("MM/dd/uuuu HH:mm:ss").withResolverStyle(ResolverStyle.STRICT);
    private static final LocalDateTime SPREADSHEET_EPOCH = LocalDateTime.of(1899, 12, 30, 0, 0);

    private RevolutValues() {}

    /**
     * {@code $1,020.29}, {@code -$30.93}, {@code €88.94}, {@code USD -0.04}, {@code 0.09 USD} or a plain number.
     *
     * @param currency the row's currency; a different currency on the amount itself is refused
     * @return null for an empty cell
     */
    static BigDecimal amount(String cell, String currency) {
        String v = cell.trim();
        if (v.isEmpty()) return null;
        Matcher m = AMOUNT.matcher(v);
        if (!m.matches()) throw new IllegalArgumentException("unreadable amount '" + cell + "'");
        String symbol = m.group(3) == null ? null : switch (m.group(3)) { case "$" -> "USD"; case "€" -> "EUR"; default -> "GBP"; };
        for (String stated : new String[] {m.group(2), symbol, m.group(6)}) {
            if (stated != null && !stated.equals(currency)) {
                throw new IllegalArgumentException("amount '" + cell + "' is not in the row's currency " + currency);
            }
        }
        BigDecimal n = new BigDecimal(m.group(5).replace(",", ""));
        return m.group(1) != null || m.group(4) != null ? n.negate() : n;
    }

    /** Timestamps in UTC where the export says so, otherwise as written. */
    record Stamp(LocalDateTime time, boolean utc) {}

    /**
     * Reads a whole date column, because the old slash format does not say whether the day or the month comes first: the
     * order is taken from the column only if exactly one reading is valid and in time order.
     *
     * @return one entry per cell; null where the cell is not a date
     */
    static List<Stamp> stamps(List<String> cells) {
        List<String> slashed = cells.stream().map(String::trim).filter(c -> c.contains("/")).toList();
        DateTimeFormatter order = slashed.isEmpty() ? null : order(slashed);
        List<Stamp> out = new ArrayList<>();
        for (String cell : cells) out.add(stamp(cell.trim(), order));
        return out;
    }

    private static DateTimeFormatter order(List<String> slashed) {
        boolean day = ascending(slashed, DAY_FIRST), month = ascending(slashed, MONTH_FIRST);
        if (day && !month) return DAY_FIRST;
        if (month && !day) return MONTH_FIRST;
        // identical readings (e.g. 03/03) are not ambiguous
        if (day && slashed.stream().allMatch(c -> LocalDateTime.parse(c, DAY_FIRST).equals(LocalDateTime.parse(c, MONTH_FIRST)))) return DAY_FIRST;
        return null;
    }

    private static boolean ascending(List<String> cells, DateTimeFormatter format) {
        LocalDateTime previous = null;
        for (String c : cells) {
            LocalDateTime t;
            try {
                t = LocalDateTime.parse(c, format);
            } catch (DateTimeParseException e) {
                return false;
            }
            if (previous != null && t.isBefore(previous)) return false;
            previous = t;
        }
        return true;
    }

    private static Stamp stamp(String cell, DateTimeFormatter slashOrder) {
        try {
            if (cell.contains("/")) {
                return slashOrder == null ? null : new Stamp(LocalDateTime.parse(cell, slashOrder), false);
            }
            if (cell.contains("T")) {
                return new Stamp(OffsetDateTime.parse(cell).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime().truncatedTo(ChronoUnit.SECONDS), true);
            }
            if (cell.matches("\\d{5}(\\.\\d+)?")) { // a spreadsheet serial date
                long seconds = new BigDecimal(cell).multiply(BigDecimal.valueOf(Duration.ofDays(1).toSeconds()))
                        .setScale(0, RoundingMode.HALF_UP).longValueExact();
                return new Stamp(SPREADSHEET_EPOCH.plusSeconds(seconds), false);
            }
            return null;
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** {@code yyyy-mm-dd} or a spreadsheet serial, as used in the profit-and-loss statement. */
    static LocalDate day(String cell) {
        String v = cell.trim();
        if (v.matches("\\d{5}(\\.\\d+)?")) return SPREADSHEET_EPOCH.toLocalDate().plusDays(new BigDecimal(v).longValue());
        return LocalDate.parse(v);
    }
}
