package si.opendavki.broker.trading212;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.StatementSource;
import si.opendavki.ledger.*;

/** Synthetic rows following the export shapes described in docs/trading212.md; expected values are computed by hand. */
class Trading212FixesTest {
    private static final String HEAD = "Action,Time (UTC),ISIN,Ticker,Name,Notes,ID,No. of shares,Price / share,Currency (Price / share),Exchange rate,Total,Currency (Total),Withholding tax,Currency (Withholding tax)\n";
    private final Trading212Adapter adapter = new Trading212Adapter();

    private ImportResult read(String csv) { return adapter.read(StatementSource.ofText("t.csv", csv)); }

    private static List<String> codes(ImportResult r) { return r.diagnostics().stream().map(Diagnostic::code).toList(); }

    private static void assertNum(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), "expected " + expected + " but was " + actual.toPlainString());
    }

    /** The exported price is net: 10 x 1.105 = 11.05 paid out, plus 1.95 withheld = 13.00 gross (10 x 1.30 declared). */
    @Test void dividendGrossIsNetPriceTimesSharesPlusWithholding() {
        ImportResult r = read(HEAD + "Dividend (Dividend),2025-12-28 12:00:00+00:00,US9078181081,UNP,Union Pacific,,,10,1.105000,USD,0.90000000,9.95,EUR,1.95,USD\n");
        DividendPayment d = (DividendPayment) r.entries().get(0);
        assertNum("13.00", d.gross());
        assertNum("1.95", d.withholdingTax());
        assertEquals(List.of(), codes(r));
    }

    @Test void dividendExchangeRateNotAvailableIsAccepted() {
        ImportResult r = read(HEAD + "Dividend (Ordinary),2024-03-01 12:00:00+00:00,US0378331005,AAPL,Apple,,,2,0.204,USD,Not available,0.38,EUR,0.07,USD\n");
        assertNum("0.478", ((DividendPayment) r.entries().get(0)).gross()); // 2 x 0.204 + 0.07
    }

    @Test void usAndForeignCorporationDividendsAreDividends() {
        ImportResult r = read(HEAD + "Dividend (Dividends paid by us corporations),2025-03-01 12:00:00+00:00,US0378331005,AAPL,Apple,,,1,0.85,USD,Not available,0.80,EUR,0.15,USD\n");
        assertNum("1.00", ((DividendPayment) r.entries().get(0)).gross());
    }

    @Test void oldExportsWithCurrencyInTheHeaderAreRead() {
        String csv = "Action,Time,ISIN,Ticker,Name,No. of shares,Price / share,Currency (Price / share),Exchange rate,Total (EUR),Stamp duty (GBP),Currency conversion fee (EUR),ID,Notes\n"
                + "Market buy,2022-03-01 10:00:00,US0378331005,AAPL,Apple,2,100,USD,1.25,160.24,,0.24,EOF1,\n"
                + "Interest on cash,2022-04-01 00:00:00,,,,,,,,0.12,,,U1,\n";
        ImportResult r = read(csv);
        Trade t = (Trade) r.entries().get(0);
        assertNum("0.24", t.fee());
        assertEquals("EUR", t.feeCurrency());
        assertNum("0.12", ((InterestPayment) r.entries().get(1)).gross());
        assertEquals("EUR", ((InterestPayment) r.entries().get(1)).currency());
        assertEquals(List.of(), codes(r)); // 2 x 100 / 1.25 + 0.24 = 160.24
    }

    @Test void costColumnsInOneCurrencyAreAddedUp() {
        String csv = "Action,Time (UTC),ISIN,Ticker,No. of shares,Price / share,Currency (Price / share),Exchange rate,Total,Currency (Total),Currency conversion fee,Currency (Currency conversion fee),French transaction tax,Currency (French transaction tax)\n"
                + "Market buy,2025-03-03 10:00:00+00:00,FR0000121014,MC,1,600,EUR,1,602.70,EUR,0.90,EUR,1.80,EUR\n";
        ImportResult r = read(csv);
        assertNum("2.70", ((Trade) r.entries().get(0)).fee());
        assertEquals(List.of(), codes(r));
    }

    @Test void costInASecondCurrencyIsReported() {
        String csv = "Action,Time (UTC),ISIN,Ticker,No. of shares,Price / share,Currency (Price / share),Exchange rate,Total,Currency (Total),Currency conversion fee,Currency (Currency conversion fee),Stamp duty reserve tax,Currency (Stamp duty reserve tax)\n"
                + "Market buy,2025-03-03 10:00:00+00:00,GB00BN7SWP63,GSK,10,1800,GBX,0.86,211.00,EUR,0.31,EUR,0.90,GBP\n";
        ImportResult r = read(csv);
        assertNum("0.31", ((Trade) r.entries().get(0)).fee());
        assertTrue(codes(r).contains("FEE_NOT_INCLUDED"), codes(r).toString());
    }

    @Test void anUnknownColumnWithAValueIsReported() {
        ImportResult r = read("Action,Time (UTC),ISIN,Ticker,No. of shares,Price / share,Currency (Price / share),Mystery levy\n"
                + "Market buy,2025-03-03 10:00:00+00:00,US0378331005,AAPL,1,100,USD,0.50\n");
        assertTrue(codes(r).contains("UNKNOWN_COLUMN"), codes(r).toString());
    }

    /** 29.80478 shares become 7.451195: exactly 1 for 4. */
    @Test void splitCloseAndOpenRowsBecomeOneSplitWithAReducedRatio() {
        ImportResult r = read(HEAD
                + "Stock split close,2025-06-02 07:00:00+00:00,US0378331005,AAPL,Apple,,EOF1,29.80478,1,USD,1,29.80,EUR,,\n"
                + "Stock split open,2025-06-02 07:00:00+00:00,US0378331005,AAPL,Apple,,EOF2,7.451195,4,USD,1,29.80,EUR,,\n");
        assertEquals(1, r.entries().size());
        CorporateAction a = (CorporateAction) r.entries().get(0);
        assertEquals(CorporateAction.Type.SPLIT, a.type());
        assertNum("1", a.newQuantity());
        assertNum("4", a.oldQuantity());
        assertEquals(2, r.stats().rowsMapped());
    }

    /** 3 for 2 with a rounded position: 10 shares become 15. */
    @Test void forwardSplitRatioIsNewOverOld() {
        ImportResult r = read(HEAD
                + "Stock split open,2025-06-02 07:00:00+00:00,US0378331005,AAPL,Apple,,EOF2,15,1,USD,1,15,EUR,,\n"
                + "Stock split close,2025-06-02 07:00:00+00:00,US0378331005,AAPL,Apple,,EOF1,10,1.5,USD,1,15,EUR,,\n");
        CorporateAction a = (CorporateAction) r.entries().get(0);
        assertNum("3", a.newQuantity());
        assertNum("2", a.oldQuantity());
    }

    @Test void aSaleAtPriceZeroIsAnError() {
        ImportResult r = read(HEAD + "Market sell,2025-03-03 10:00:00+00:00,US0378331005,AAPL,Apple,,EOF1,1,0E-10,USD,,0.00,EUR,,\n");
        assertEquals(0, r.entries().size());
        assertEquals(List.of("ZERO_PRICE_SALE"), codes(r));
        assertTrue(r.hasErrors());
    }

    @Test void anUnknownActionIsAnError() {
        ImportResult r = read(HEAD + "Frobnicate,2025-03-03 10:00:00+00:00,,,,,,,,,,1,EUR,,\n");
        assertTrue(r.hasErrors());
        assertEquals(List.of("UNKNOWN_ACTION"), codes(r));
    }

    @Test void stockDistributionIsAcquiredAtZeroCostWithAWarning() {
        ImportResult r = read(HEAD + "Stock distribution,2025-03-03 10:00:00+00:00,US0378331005,AAPL,Apple,,EOF1,1,0E-10,USD,,0.00,EUR,,\n");
        Trade t = (Trade) r.entries().get(0);
        assertEquals(Trade.Side.BUY, t.side());
        assertEquals(0, t.price().signum());
        assertEquals(List.of("STOCK_DISTRIBUTION_ZERO_COST"), codes(r));
    }

    @Test void aSpinOffStillBlocksTheInstrument() {
        ImportResult r = read(HEAD + "Spin off,2025-03-03 10:00:00+00:00,US0378331005,AAPL,Apple,,EOF1,1,0E-10,USD,,0.00,EUR,,\n");
        assertEquals(CorporateAction.Type.UNSUPPORTED, ((CorporateAction) r.entries().get(0)).type());
    }

    @Test void cfdExportsAreRefused() {
        ImportResult r = read("Action,Time (UTC),ISIN,Ticker,No. of shares,Price / share,RecordType\nx,y,z,w,1,2,ORDER\n");
        assertTrue(r.hasErrors());
        assertEquals(List.of("CFD_EXPORT"), codes(r));
    }

    @Test void repeatedOrderIdsGetDistinctEntryIds() {
        String row = "Market buy,2025-03-0%d 10:00:00+00:00,US0378331005,AAPL,Apple,,EOF1,1,100,USD,1,100.00,EUR,,\n";
        ImportResult r = read(HEAD + String.format(row, 3) + String.format(row, 4));
        assertNotEquals(r.entries().get(0).id(), r.entries().get(1).id());
    }
}
