package si.opendavki.broker.degiro;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.StatementSource;
import si.opendavki.ledger.*;

/** Synthetic rows following docs/degiro.md; expected values are computed by hand. */
class DegiroAdapterTest {
    private static final String TRADES = "Date,Time,Product,ISIN,Reference exchange,Venue,Quantity,Price,,Local value,,Value EUR,Exchange rate,AutoFX Fee,Transaction and/or third party fees EUR,Total EUR,Order ID,\n";
    private static final String ACCOUNT = "Date,Time,Value date,Product,ISIN,Description,FX,Change,,Balance,,Order Id\n";
    private static final String UUID = "0b1c2d3e-1111-4222-8333-944455556666";
    private final DegiroAdapter adapter = new DegiroAdapter();

    private ImportResult read(String csv) {
        StatementSource s = StatementSource.ofText("d.csv", csv);
        assertTrue(adapter.accepts(s));
        return adapter.read(s);
    }

    private static List<String> codes(ImportResult r) {
        return r.diagnostics().stream().filter(d -> d.severity() != Diagnostic.Severity.INFO).map(Diagnostic::code).toList();
    }

    private static void assertNum(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), "expected " + expected + " but was " + actual.toPlainString());
    }

    @Test void tradesSumBothFeeColumnsAndFindTheOrderIdInTheUnnamedColumn() {
        ImportResult r = read(TRADES + "05-03-2025,09:00,APPLE INC,US0378331005,NDQ,XNAS,10,\"130,50\",USD,\"-1305,00\",USD,\"-1200,00\",\"1,0875\",\"-3,00\",\"-2,00\",\"-1205,00\",," + UUID + "\n");
        Trade t = (Trade) r.entries().get(0);
        assertEquals(Trade.Side.BUY, t.side());
        assertNum("130.50", t.price());
        assertEquals("USD", t.currency());
        assertNum("5", t.fee());
        assertEquals("EUR", t.feeCurrency());
        assertEquals(List.of(), codes(r));
    }

    @Test void theDutchLayoutWithCurrencyColumnsIsRead() {
        ImportResult r = read("Datum,Tijd,Product,ISIN,Beurs,Uitvoeringsplaats,Aantal,Koers,,Lokale waarde,,Waarde,,Wisselkoers,Transactiekosten en/of kosten van derden,,Totaal,,Order ID\n"
                + "20-05-2025,14:00,APPLE INC,US0378331005,NASDAQ,XNAS,-3,175.25,USD,525.75,USD,478.43,EUR,,-0.50,EUR,477.93,EUR," + UUID + "\n");
        Trade t = (Trade) r.entries().get(0);
        assertEquals(Trade.Side.SELL, t.side());
        assertNum("3", t.quantity());
        assertNum("0.50", t.fee());
    }

    @Test void anOrderlessSaleAndPurchaseOfOneIsinIsASplit() {
        String row = "10-06-2025,07:00,NVIDIA,US67066G1040,NDQ,XNAS,%s,\"%s\",USD,\"%s\",USD,\"1,00\",\"1,1\",,,\"1,00\",%s,\n";
        ImportResult r = read(TRADES + String.format(row, "1", "100,00", "-100,00", UUID)
                + String.format(row, "-1", "1000,00", "1000,00", "") + String.format(row, "10", "100,00", "-1000,00", ""));
        CorporateAction split = (CorporateAction) r.entries().get(1);
        assertEquals(CorporateAction.Type.SPLIT, split.type());
        assertNum("10", split.newQuantity());
        assertNum("1", split.oldQuantity());
        assertEquals(2, r.entries().size());
    }

    @Test void dividendsComeFromTheAccountExportWithTheirTax() {
        ImportResult r = read(ACCOUNT
                + "15-05-2025,07:00,14-05-2025,APPLE INC,US0378331005,Dividend,,USD,\"0,60\",USD,\"0,60\",\n"
                + "15-05-2025,07:00,14-05-2025,APPLE INC,US0378331005,Dividend Tax,,USD,\"-0,09\",USD,\"0,51\",\n"
                + "16-05-2025,07:00,16-05-2025,,,FX Debit,,USD,\"-0,51\",USD,\"0,00\",\n"
                + "17-05-2025,07:00,17-05-2025,,,Flatex Interest Income,,EUR,\"0,10\",EUR,\"0,10\",\n");
        DividendPayment d = (DividendPayment) r.entries().get(0);
        assertNum("0.60", d.gross());
        assertNum("0.09", d.withholdingTax());
        assertEquals("2025-05-14", d.date().toString());
        assertEquals(List.of("INTEREST_NOT_IMPORTED"), codes(r));
        assertEquals(4, r.stats().rowsRead());
    }

    @Test void aReversalLeftOnItsOwnNeedsTheUser() {
        ImportResult r = read(ACCOUNT + "15-05-2025,07:00,14-05-2025,APPLE INC,US0378331005,Dividend,,USD,\"-0,60\",USD,\"0\",\n");
        assertEquals(List.of("DIVIDEND_NEEDS_REVIEW"), codes(r));
    }

    @Test void otherCsvFilesAreNotAccepted() {
        assertFalse(adapter.accepts(StatementSource.ofText("x.csv", "Date,Ticker,Type\n")));
    }
}
