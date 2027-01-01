package si.opendavki.broker.traderepublic;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.StatementSource;
import si.opendavki.ledger.*;

/** Synthetic rows following docs/traderepublic.md; expected values are computed by hand. */
class TradeRepublicAdapterTest {
    private static final String HEAD = "\"datetime\",\"date\",\"account_type\",\"category\",\"type\",\"asset_class\",\"name\",\"symbol\",\"shares\",\"price\","
            + "\"amount\",\"fee\",\"tax\",\"currency\",\"original_amount\",\"original_currency\",\"fx_rate\",\"description\",\"transaction_id\","
            + "\"counterparty_name\",\"counterparty_iban\",\"payment_reference\",\"mcc_code\"\n";
    private final TradeRepublicAdapter adapter = new TradeRepublicAdapter();

    /** when,date,account,category,type,class,symbol,shares,price,amount,fee,tax,origAmount,origCurrency,fx,id */
    private static String row(String... f) {
        String[] c = {f[0], f[1], f[2], f[3], f[4], f[5], "Name", f[6], f[7], f[8], f[9], f[10], f[11], "EUR", f[12], f[13], f[14], "", f[15], "", "", "", ""};
        return "\"" + String.join("\",\"", c) + "\"\n";
    }

    private static String dividend(String when, String date, String amount, String tax, String original, String id) {
        return row(when, date, "DEFAULT", "CASH", "DIVIDEND", "STOCK", "US3793782018", "181.6381060000", "", amount, "", tax, original, "USD", "0.857265", id);
    }

    private ImportResult read(String csv) {
        StatementSource s = StatementSource.ofText("tr.csv", csv);
        assertTrue(adapter.accepts(s));
        return adapter.read(s);
    }

    private static List<String> codes(ImportResult r) {
        return r.diagnostics().stream().filter(d -> d.severity() != Diagnostic.Severity.INFO).map(Diagnostic::code).toList();
    }

    private static void assertNum(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), "expected " + expected + " but was " + actual.toPlainString());
    }

    @Test void tradesUseThePrintedDateAndCarryTheFee() {
        ImportResult r = read(HEAD + row("2026-07-14T22:40:55.000Z", "2026-07-15", "DEFAULT", "TRADING", "SELL", "STOCK", "US0378331005",
                "-0.2702700000", "186.400000", "50.38", "-1.00", "", "", "", "", "a"));
        Trade t = (Trade) r.entries().get(0);
        assertEquals(Trade.Side.SELL, t.side());
        assertEquals(LocalDate.of(2026, 7, 15), t.date());
        assertNum("0.27027", t.quantity());
        assertNum("1", t.fee());
        assertEquals(List.of(), codes(r)); // 0.27027 x 186.4 = 50.378
    }

    @Test void aTradeWhoseAmountDoesNotFitIsRefused() {
        ImportResult r = read(HEAD + row("2026-01-01T10:00:00Z", "2026-01-01", "DEFAULT", "TRADING", "BUY", "STOCK", "US0378331005",
                "2", "100", "-150.00", "-1", "", "", "", "", "a"));
        assertEquals(List.of("AMOUNT_MISMATCH"), codes(r));
    }

    /** 34.51 USD x 0.857265 = 29.58 EUR; the 7.80 EUR of tax is 7.80 / 0.857265 = 9.098703 USD. */
    @Test void aCorrectedDividendKeepsItsFirstDateAndTheNewTax() {
        ImportResult r = read(HEAD + dividend("2025-07-17T09:43:05Z", "2025-07-17", "29.580000", "-7.56", "34.51", "1")
                + dividend("2026-03-28T12:17:08Z", "2026-03-27", "-29.580000", "7.56", "-34.51", "2")
                + dividend("2026-03-28T12:44:58Z", "2026-03-27", "29.580000", "-7.80", "34.51", "3"));
        assertEquals(1, r.entries().size());
        DividendPayment d = (DividendPayment) r.entries().get(0);
        assertEquals(LocalDate.of(2025, 7, 17), d.date());
        assertEquals("USD", d.currency());
        assertNum("34.51", d.gross());
        assertNum("9.098703", d.withholdingTax());
        assertEquals(List.of("DIVIDEND_CORRECTED"), codes(r));
    }

    @Test void aReversalWithoutItsBookingFails() {
        ImportResult r = read(HEAD + dividend("2026-03-28T12:17:08Z", "2026-03-27", "-29.58", "7.56", "-34.51", "2"));
        assertEquals(List.of("DIVIDEND_REVERSAL_UNMATCHED"), codes(r));
    }

    @Test void migrationsCashAndInterestProduceNoEntries() {
        ImportResult r = read(HEAD
                + row("2026-01-01T00:00:00Z", "2026-01-01", "DEFAULT", "CORPORATE_ACTION", "MIGRATION", "STOCK", "US0378331005", "-2", "", "", "", "", "", "", "", "m1")
                + row("2026-01-01T00:00:01Z", "2026-01-01", "DEFAULT", "CORPORATE_ACTION", "MIGRATION", "STOCK", "US0378331005", "2", "", "", "", "", "", "", "", "m2")
                + row("2026-01-02T00:00:00Z", "2026-01-02", "DEFAULT", "CASH", "CARD_TRANSACTION", "", "", "", "", "-5", "", "", "", "", "", "c")
                + row("2026-01-03T00:00:00Z", "2026-01-03", "DEFAULT", "CASH", "INTEREST_PAYMENT", "", "", "", "", "1.20", "", "", "", "", "", "i")
                + row("2026-01-04T00:00:00Z", "2026-01-04", "JUNIOR", "TRADING", "BUY", "FUND", "IE00B5BMR087", "1", "10", "-10", "", "", "", "", "", "j"));
        assertTrue(r.entries().isEmpty());
        assertEquals(5, r.stats().rowsSkipped());
        assertEquals(List.of("INTEREST_NOT_IMPORTED", "JUNIOR_ACCOUNT"), codes(r));
    }

    @Test void freeSharesAndUnknownTypesAreNotSilent() {
        ImportResult r = read(HEAD
                + row("2026-01-01T00:00:00Z", "2026-01-01", "DEFAULT", "CASH", "STOCKPERK", "STOCK", "US0378331005", "0.1", "", "", "", "", "", "", "", "a")
                + row("2026-01-02T00:00:00Z", "2026-01-02", "DEFAULT", "CASH", "NEW_THING", "", "", "", "", "1", "", "", "", "", "", "b"));
        assertEquals(List.of("FREE_SHARES", "UNKNOWN_TYPE"), codes(r));
    }

    @Test void theSemicolonRevisionIsRead() {
        String csv = "datetime;date;account_type;category;type;asset_class;name;symbol;shares;price;amount;fee;tax;currency;original_amount;original_currency;fx_rate;description;transaction_id;value_date;counterparty_name;counterparty_iban;payment_reference\n"
                + "2021-08-06T00:00:00.000000Z;2021-08-06;DEFAULT;TRADING;BUY;STOCK;Deutsche Telekom;DE0005557508;15.0000000000;17.664000;-264.96;-1.00;;EUR;;;;BUY, x;u1;2021-08-10;;;\n";
        Trade t = (Trade) read(csv).entries().get(0);
        assertNum("15", t.quantity());
    }
}
