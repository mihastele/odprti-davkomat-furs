package si.opendavki.broker.ibkr;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.StatementSource;
import si.opendavki.ledger.*;

/** Synthetic rows in the Activity Statement CSV layout; expected values are computed by hand. */
class IbkrFixesTest {
    private static final String HEAD = "Statement,Data,BrokerName,Interactive Brokers Ireland Limited\n"
            + "Account Information,Header,Field Name,Field Value\nAccount Information,Data,Account,U1\n";
    private static final String TRADES = "Trades,Header,DataDiscriminator,Asset Category,Currency,Symbol,Date/Time,Quantity,T. Price,Comm/Fee,Code\n";

    private final IbkrActivityAdapter adapter = new IbkrActivityAdapter();

    private ImportResult read(String body) { return adapter.read(StatementSource.ofText("i.csv", HEAD + body)); }

    private static List<String> problems(ImportResult r) {
        return r.diagnostics().stream().filter(d -> d.severity() != Diagnostic.Severity.INFO).map(Diagnostic::code).toList();
    }

    private static void assertNum(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), "expected " + expected + " but was " + actual.toPlainString());
    }

    @Test void aCommissionRebateIsNotACost() {
        ImportResult r = read(TRADES + "Trades,Data,Order,Stocks,USD,AAPL,\"2024-03-01, 10:00:00\",1,100,0.35,O\n");
        assertNum("0", ((Trade) r.entries().get(0)).fee());
        assertEquals(List.of("COMMISSION_REBATE"), problems(r));
    }

    @Test void withholdingOnCreditInterestIsJoinedToTheInterestOfThatMonth() {
        ImportResult r = read("Interest,Header,Currency,Date,Description,Amount\n"
                + "Interest,Data,EUR,2024-02-05,EUR Credit Interest for Jan-2024,10.00\n"
                + "Interest,Data,EUR,2024-03-05,EUR Credit Interest for Feb-2024,20.00\n"
                + "Withholding Tax,Header,Currency,Date,Description,Amount,Code\n"
                + "Withholding Tax,Data,EUR,2024-02-05,Withholding @ 20% on Credit Interest for Jan-2024,-2.00,\n");
        List<InterestPayment> interest = r.entries().stream().map(InterestPayment.class::cast).toList();
        assertEquals(2, interest.size());
        assertNum("2.00", interest.get(0).withholdingTax());
        assertNum("0", interest.get(1).withholdingTax());
        assertEquals(List.of(), problems(r));
    }

    @Test void interestWithholdingWithoutItsInterestFails() {
        ImportResult r = read("Withholding Tax,Header,Currency,Date,Description,Amount,Code\n"
                + "Withholding Tax,Data,EUR,2024-02-05,Withholding @ 20% on Credit Interest for Jan-2024,-2.00,\n");
        assertEquals(List.of("WHT_WITHOUT_INTEREST"), problems(r));
    }

    @Test void anUnknownSectionIsAWarningAndAKnownSummaryIsNot() {
        ImportResult r = read("Transaction Fees,Header,Asset Category,Amount\nTransaction Fees,Data,Stocks,-1.00\n"
                + "Cash Report,Header,Currency Summary,Total\nCash Report,Data,Starting Cash,0\n");
        assertEquals(List.of("UNKNOWN_SECTION"), problems(r));
    }

    @Test void symbolAliasesAreResolvedToTheIsin() {
        ImportResult r = read(TRADES + "Trades,Data,Order,Stocks,EUR,VUSAz,\"2024-03-01, 10:00:00\",1,100,-1,O\n"
                + "Financial Instrument Information,Header,Asset Category,Symbol,Description,Security ID,Type\n"
                + "Financial Instrument Information,Data,Stocks,\"VUSA, VUSAz\",VANGUARD S&P 500,IE00B3XXRP09,ETF\n");
        Instrument i = r.entries().get(0).instrument();
        assertEquals("IE00B3XXRP09", i.isin());
        assertEquals(Instrument.AssetClass.ETF, i.assetClass());
    }
}
