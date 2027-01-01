package si.opendavki.tax;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import si.opendavki.furs.FormType;
import si.opendavki.furs.KdvpXmlWriter;
import si.opendavki.furs.SchemaValidator;
import si.opendavki.fx.FxConfig;
import si.opendavki.fx.FxService;
import si.opendavki.ledger.*;
import si.opendavki.model.*;

/** The 30-day loss rule (F10), the 15-year exemption, fund distributions and the fee default. All amounts are EUR. */
class TaxRulesTest {
    private static final Instrument SHARE = new Instrument("US0378331005", "AAPL", "Apple Inc.", Instrument.AssetClass.STOCK);
    private static final Instrument FUND = new Instrument("IE00B3XXRP09", "VUSA", "Vanguard S&P 500", Instrument.AssetClass.ETF);
    private int seq;

    private SourceRef ref() { return new SourceRef("test", "t.csv", "00", ++seq); }

    private Trade trade(Trade.Side side, String date, String qty, String price, String fee) {
        return new Trade("t" + seq, "b", "a", LocalDate.parse(date), ref(), SHARE, side, new BigDecimal(qty), new BigDecimal(price),
                "EUR", new BigDecimal(fee), "EUR");
    }
    private Trade buy(String date, String qty, String price) { return trade(Trade.Side.BUY, date, qty, price, "0"); }
    private Trade sell(String date, String qty, String price) { return trade(Trade.Side.SELL, date, qty, price, "0"); }

    private static TaxResult run(LedgerEntry... entries) {
        FxService fx = new FxService(FxConfig.from(Map.of("OPENDAVKI_FX_SOURCE", "FILE", "OPENDAVKI_FX_FILE", "src/test/resources/fx/tax-rates.csv")));
        return new TaxEngine(fx, TaxOptions.defaults()).compute(Ledger.of(List.of(entries)), 2025, new Taxpayer("12345678", "FO"));
    }

    private static List<String> codes(TaxResult r) { return r.diagnostics().stream().map(Diagnostic::code).toList(); }

    private static List<String> sales(TaxResult r) {
        return r.kdvp().items().get(0).security().events().stream().filter(e -> e.kind() == SecurityEvent.Kind.SALE)
                .map(e -> e.quantity().stripTrailingZeros().toPlainString() + " " + e.art97Rule()).toList();
    }

    @Test void aLossIsSplitIntoItsBlockedAndDeductiblePart() {
        // sell 10 at a loss, buy 4 back ten days later: the loss on 4 is blocked, on 6 it counts
        TaxResult r = run(buy("2025-01-10", "10", "100"), sell("2025-06-02", "10", "80"), buy("2025-06-12", "4", "82"));
        assertTrue(r.complete(), r.diagnostics().toString());
        assertEquals(List.of("4 false", "6 true"), sales(r));
        assertTrue(codes(r).contains("LOSS_NOT_DEDUCTIBLE"));
        String xml = new KdvpXmlWriter().write(r.kdvp());
        assertTrue(xml.contains("<F10>false</F10>") && xml.contains("<F10>true</F10>"), xml);
        var validation = new SchemaValidator(Path.of("../../schemas")).validate(FormType.KDVP, xml);
        assertTrue(validation.valid(), validation.issues().toString());
    }

    @Test void aGainCarriesNoRuleFlag() {
        TaxResult r = run(buy("2025-01-10", "10", "100"), sell("2025-06-02", "10", "120"), buy("2025-06-12", "4", "82"));
        assertEquals(List.of("10 null"), sales(r));
    }

    @Test void aPurchaseInTheFollowingJanuaryBlocksALossOfDecember() {
        TaxResult r = run(buy("2025-01-10", "10", "100"), sell("2025-12-20", "10", "80"), buy("2026-01-05", "10", "81"));
        assertEquals(List.of("10 false"), sales(r));
        assertTrue(codes(r).contains("LOSS_WINDOW_OPEN"));
    }

    @Test void sharesHeldFifteenYearsAreFlagged() {
        TaxResult r = run(buy("2010-06-02", "1", "10"), sell("2025-06-02", "1", "80"));
        assertTrue(codes(r).contains("HOLDING_PERIOD_EXEMPT"), codes(r).toString());
        assertFalse(codes(run(buy("2010-06-03", "1", "10"), sell("2025-06-02", "1", "80"))).contains("HOLDING_PERIOD_EXEMPT"));
    }

    @Test void fundDistributionsAreDividendTypeFour() {
        TaxResult r = run(new DividendPayment("d1", "b", "a", LocalDate.parse("2025-05-02"), ref(), FUND, new BigDecimal("10"),
                BigDecimal.ZERO, "EUR", "IE"),
                new DividendPayment("d2", "b", "a", LocalDate.parse("2025-05-02"), ref(), SHARE, new BigDecimal("10"),
                        BigDecimal.ZERO, "EUR", "US"));
        assertEquals(List.of("4", "1"), r.div().dividends().stream().map(Dividend::type).toList());
        assertTrue(codes(r).contains("FUND_DISTRIBUTION"));
    }

    @Test void brokerFeesAreLeftOutByDefault() {
        TaxResult r = run(trade(Trade.Side.BUY, "2025-01-10", "10", "100", "5"), trade(Trade.Side.SELL, "2025-06-02", "10", "120", "5"));
        assertEquals(0, new BigDecimal("200").compareTo(r.lotMatches().get(0).gainEur())); // 10 x (120 - 100)
    }
}
