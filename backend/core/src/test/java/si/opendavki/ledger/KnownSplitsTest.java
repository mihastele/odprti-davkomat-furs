package si.opendavki.ledger;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class KnownSplitsTest {
    private static final Instrument NVDA = new Instrument("US67066G1040", "NVDA", "Nvidia", Instrument.AssetClass.STOCK);

    private static Trade buy(String broker, LocalDate date) {
        return new Trade("t" + date + broker, broker, "default", date, new SourceRef(broker, "a.csv", "x", 2), NVDA,
                Trade.Side.BUY, BigDecimal.ONE, BigDecimal.TEN, "USD", BigDecimal.ZERO, "USD");
    }

    @Test void addsTheSplitForSharesHeldBeforeIt() {
        KnownSplits.Result r = KnownSplits.apply(Ledger.of(List.of(buy("trading212", LocalDate.of(2024, 1, 2)))));
        CorporateAction split = (CorporateAction) r.ledger().entries().stream().filter(e -> e instanceof CorporateAction).findFirst().orElseThrow();
        assertEquals(LocalDate.of(2024, 6, 10), split.date());
        assertEquals(0, new BigDecimal("10").compareTo(split.newQuantity()));
        assertEquals("SPLIT_ADDED", r.diagnostics().get(0).code());
    }

    @Test void leavesLaterPurchasesOtherBrokersAndListedSplitsAlone() {
        assertTrue(KnownSplits.apply(Ledger.of(List.of(buy("trading212", LocalDate.of(2024, 7, 1))))).diagnostics().isEmpty());
        assertTrue(KnownSplits.apply(Ledger.of(List.of(buy("ibkr", LocalDate.of(2024, 1, 2))))).diagnostics().isEmpty());
        List<LedgerEntry> listed = new ArrayList<>(List.of(buy("trading212", LocalDate.of(2024, 1, 2))));
        listed.add(new CorporateAction("s", "trading212", "default", LocalDate.of(2024, 6, 7), new SourceRef("trading212", "a.csv", "x", 3),
                NVDA, CorporateAction.Type.SPLIT, BigDecimal.TEN, BigDecimal.ONE, "split"));
        assertTrue(KnownSplits.apply(Ledger.of(listed)).diagnostics().isEmpty());
    }
}
