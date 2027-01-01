package si.opendavki.broker.lightyear;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.StatementSource;
import si.opendavki.ledger.*;

/** Synthetic rows following docs/lightyear.md; expected values are computed by hand. */
class LightyearAdapterTest {
    private static final String HEAD = "Date,Reference,Ticker,ISIN,Type,Quantity,CCY,Price/share,Gross Amount,FX Rate,Fee,Net Amt.,Tax Amt.\n";

    private static ImportResult read(String rows) {
        StatementSource s = StatementSource.ofText("l.csv", HEAD + rows);
        LightyearAdapter adapter = new LightyearAdapter();
        assertTrue(adapter.accepts(s));
        return adapter.read(s);
    }

    private static void assertNum(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), "expected " + expected + " but was " + actual.toPlainString());
    }

    @Test void tradesDividendsAndInterestAreMapped() {
        ImportResult r = read("14/07/2025 10:00:00,OR-1,AAPL,US0378331005,Buy,2.000000000,USD,190.00,380.00,,0.35,380.35,\n"
                + "15/08/2025 10:00:00,DD-1,AAPL,US0378331005,Dividend,,USD,,1.00,,,0.85,0.15\n"
                + "31/08/2025 10:00:00,IN-1,,,Interest,,EUR,,2.50,,,2.50,\n"
                + "01/09/2025 10:00:00,CN-1,,,Conversion,,EUR,,100,1.1,0.35,99.65,\n");
        assertNum("0.35", ((Trade) r.entries().get(0)).fee());
        DividendPayment d = (DividendPayment) r.entries().get(1);
        assertNum("1.00", d.gross());
        assertNum("0.15", d.withholdingTax());
        assertNum("2.50", ((InterestPayment) r.entries().get(2)).gross());
        assertEquals(4, r.stats().rowsRead());
        assertFalse(r.hasErrors());
    }

    @Test void aDividendThatDoesNotAddUpAndUnknownTypesFail() {
        ImportResult r = read("15/08/2025 10:00:00,DD-1,AAPL,US0378331005,Dividend,,USD,,1.00,,,0.70,0.15\n"
                + "15/08/2025 10:00:00,X,,,Mystery,,USD,,1,,,1,\n");
        assertTrue(r.entries().isEmpty());
        assertEquals(List.of("AMOUNT_MISMATCH", "UNKNOWN_TYPE"), r.diagnostics().stream().map(Diagnostic::code).toList());
    }
}
