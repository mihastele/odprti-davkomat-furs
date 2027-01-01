package si.opendavki.broker.n26;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import si.opendavki.broker.ImportResult;
import si.opendavki.ledger.Diagnostic;
import si.opendavki.ledger.Instrument;
import si.opendavki.ledger.Trade;

/**
 * One Upvest buy or sell settlement. The trade is accepted only if the document agrees with itself twice: quantity x price
 * gives the market value, and market value with the listed charges gives the amount paid or credited.
 */
final class Settlement {
    private static final Pattern UUID = Pattern.compile("\\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\b");
    private static final Pattern ISIN_LINE = Pattern.compile("^(.*?)\\s*\\b([A-Z]{2}[A-Z0-9]{9}\\d)$");
    private static final Pattern QUANTITY_LINE =
            Pattern.compile("^([\\d.,]+) (?:Stück|unit\\(s\\)) ([\\d.,]+) ([A-Z]{3}) ([\\d.,]+) ([A-Z]{3})$");
    private static final Pattern TRADE_DATE =
            Pattern.compile("^(?:Handelsdatum, Uhrzeit|Trading date, time): (\\d{2}\\.\\d{2}\\.\\d{4})\\b.*");
    private static final Pattern CHARGE_LINE = Pattern.compile("^(.+?): (-?[\\d.,]+) ([A-Z]{3})$");
    private static final Pattern TOTAL_LINE = Pattern.compile("^\\d{2}\\.\\d{2}\\.\\d{4} (-?[\\d.,]+) ([A-Z]{3})$");
    private static final Pattern FEE_LABEL = Pattern.compile("(?i).*(gebühr|provision|entgelt|kosten|fee|commission|cost).*");
    private static final Pattern TAX_LABEL = Pattern.compile("(?i).*(steuer|solidarit|tax|surcharge).*");
    private static final Pattern GERMAN_NUMBER = Pattern.compile("-?(\\d{1,3}(\\.\\d{3})+|\\d+)(,\\d+)?");
    private static final Pattern ENGLISH_NUMBER = Pattern.compile("-?(\\d{1,3}(,\\d{3})+|\\d+)(\\.\\d+)?");

    private static final class Refused extends RuntimeException {
        private final String code;
        Refused(String code, String message) { super(message); this.code = code; }
    }

    private final List<String> lines;
    private final boolean german;

    private Settlement(List<String> lines, boolean german) {
        this.lines = lines;
        this.german = german;
    }

    static void read(String text, ImportResult.Builder out) {
        List<String> lines = text.lines().map(String::trim).toList();
        try {
            boolean german = lines.contains("Wertpapierabrechnung"), english = lines.contains("Securities settlement");
            if (german == english) throw new Refused("UNKNOWN_LAYOUT", "This is not a German or English securities settlement");
            new Settlement(lines, german).trade(out);
        } catch (Refused e) {
            out.failed(1, e.code, e.getMessage());
        } catch (IllegalArgumentException | java.time.DateTimeException e) {
            out.failed(1, "UNKNOWN_LAYOUT", "Cannot read the document: " + e.getMessage());
        }
    }

    private void trade(ImportResult.Builder out) {
        Trade.Side side = side();
        String id = statementNumber();

        int header = indexOf(german ? "Wertpapier ISIN" : "Security ISIN");
        int isinAt = header + 1;
        StringBuilder name = new StringBuilder();
        Matcher isin = ISIN_LINE.matcher(line(isinAt));
        while (!isin.matches() && isinAt < header + 3) {
            name.append(line(isinAt)).append(' ');
            isin = ISIN_LINE.matcher(line(++isinAt));
        }
        if (!isin.matches()) throw new Refused("UNKNOWN_LAYOUT", "No ISIN below the security heading");
        name.append(isin.group(1));

        Matcher position = first(QUANTITY_LINE).orElseThrow(() -> new Refused("UNKNOWN_LAYOUT", "No quantity and price line"));
        String currency = position.group(3);
        BigDecimal quantity = number(position.group(1)), price = number(position.group(2)), value = number(position.group(4));
        sameCurrency(currency, position.group(5));
        // the price is printed to cents (or finer), so the product may be off by half a cent per share
        if (quantity.signum() <= 0 || quantity.multiply(price).subtract(value).abs()
                .compareTo(quantity.multiply(new BigDecimal("0.005")).add(new BigDecimal("0.01"))) > 0) {
            throw new Refused("AMOUNT_MISMATCH", "Quantity x price does not give the market value " + value.toPlainString());
        }

        BigDecimal fee = BigDecimal.ZERO, tax = BigDecimal.ZERO;
        int from = indexOf(german ? "Abrechnung" : "Settlement");
        int to = indexStartingWith(german ? "Valuta" : "Value date", from);
        for (String row : lines.subList(from + 1, to)) {
            if (row.isEmpty()) continue;
            Matcher charge = CHARGE_LINE.matcher(row);
            if (!charge.matches()) throw new Refused("UNKNOWN_LAYOUT", "Unreadable settlement line '" + row + "'");
            sameCurrency(currency, charge.group(3));
            String label = charge.group(1);
            BigDecimal amount = number(charge.group(2)).abs();
            if (label.equals(german ? "Kurswert" : "Market value")) {
                if (amount.compareTo(value) != 0) throw new Refused("AMOUNT_MISMATCH", "The two market values differ");
            } else if (TAX_LABEL.matcher(label).matches()) {
                tax = tax.add(amount);
            } else if (FEE_LABEL.matcher(label).matches()) {
                fee = fee.add(amount);
            } else if (amount.signum() != 0) {
                throw new Refused("UNKNOWN_SETTLEMENT_LINE", "Unknown settlement line '" + label + "'");
            }
        }
        Matcher total = TOTAL_LINE.matcher(line(to + 1));
        if (!total.matches()) throw new Refused("UNKNOWN_LAYOUT", "No settled amount below the value date heading");
        sameCurrency(currency, total.group(2));
        BigDecimal settled = number(total.group(1)).abs();
        BigDecimal expected = side == Trade.Side.BUY ? value.add(fee).add(tax) : value.subtract(fee).subtract(tax);
        if (settled.compareTo(expected.abs()) != 0) {
            throw new Refused("AMOUNT_MISMATCH", "Market value with fees and tax gives " + expected.toPlainString()
                    + " but the document settles " + settled.toPlainString());
        }

        Matcher date = first(TRADE_DATE).orElseThrow(() -> new Refused("UNKNOWN_LAYOUT", "No trading date"));
        Instrument instrument = new Instrument(isin.group(2), null, name.toString().trim(), Instrument.AssetClass.OTHER);
        out.mapped(1, new Trade(id, "n26", "n26", LocalDate.parse(date.group(1), DateTimeFormatter.ofPattern("dd.MM.yyyy")), out.ref(isinAt + 1),
                instrument, side, quantity, price, currency, fee, currency));
        out.diagnostic(Diagnostic.info("ASSET_CLASS_UNKNOWN", "The document does not say whether " + instrument.name() + " is a fund; "
                + "if it is (an ETF), set it in the instrument master", out.ref(isinAt + 1)));
        if (tax.signum() != 0) {
            out.diagnostic(Diagnostic.warning("TAX_ON_TRADE", "Tax of " + tax.toPlainString() + " " + currency
                    + " was withheld on this trade; it is not credited in the declaration", out.ref(1)));
        }
    }

    /** The title and the sentence "We have bought/sold for you" must agree. */
    private Trade.Side side() {
        boolean buy = lines.contains(german ? "Kauf" : "Buy order");
        boolean sell = lines.contains(german ? "Verkauf" : "Sell order");
        String verb = german ? "Wir haben für Sie " : "We have ";
        boolean bought = lines.stream().anyMatch(l -> l.startsWith(verb + (german ? "gekauft" : "bought for you")));
        boolean sold = lines.stream().anyMatch(l -> l.startsWith(verb + (german ? "verkauft" : "sold for you")));
        if (buy && bought && !sell && !sold) return Trade.Side.BUY;
        if (sell && sold && !buy && !bought) return Trade.Side.SELL;
        throw new Refused("UNSUPPORTED_DOCUMENT", "Only buy and sell settlements are read; no sample of other documents "
                + "(dividends, corporate actions) is known");
    }

    private String statementNumber() {
        int heading = indexStartingWith(german ? "Abrechnungsnummer" : "Statement number", -1);
        for (String row : lines.subList(heading, Math.min(heading + 4, lines.size()))) {
            Matcher m = UUID.matcher(row);
            if (m.find()) return m.group();
        }
        throw new Refused("UNKNOWN_LAYOUT", "No statement number");
    }

    private Optional<Matcher> first(Pattern pattern) {
        return lines.stream().map(pattern::matcher).filter(Matcher::matches).findFirst();
    }

    private String line(int i) {
        if (i >= lines.size()) throw new Refused("UNKNOWN_LAYOUT", "The document ends too early");
        return lines.get(i);
    }

    private int indexOf(String exact) {
        int i = lines.indexOf(exact);
        if (i < 0) throw new Refused("UNKNOWN_LAYOUT", "Missing '" + exact + "'");
        return i;
    }

    private int indexStartingWith(String start, int after) {
        for (int i = after + 1; i < lines.size(); i++) {
            if (lines.get(i).startsWith(start)) return i;
        }
        throw new Refused("UNKNOWN_LAYOUT", "Missing '" + start + "'");
    }

    private BigDecimal number(String s) {
        if (!(german ? GERMAN_NUMBER : ENGLISH_NUMBER).matcher(s).matches()) throw new IllegalArgumentException("unreadable number '" + s + "'");
        return new BigDecimal(german ? s.replace(".", "").replace(',', '.') : s.replace(",", ""));
    }

    private static void sameCurrency(String expected, String actual) {
        if (!expected.equals(actual)) throw new Refused("MIXED_CURRENCIES", "The document mixes " + expected + " and " + actual);
    }
}
