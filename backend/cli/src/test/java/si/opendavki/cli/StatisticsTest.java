package si.opendavki.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import si.opendavki.ledger.Diagnostic;
import si.opendavki.tax.LotMatch;
import si.opendavki.tax.TaxResult;

class StatisticsTest {
    private static LotMatch match(String sale, String gain) {
        LocalDate day = LocalDate.of(2025, 1, 1);
        return new LotMatch("X", "X", sale, null, day, "lot", null, day, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, new BigDecimal(gain));
    }

    @Test void splitsGainsFromLossesAndRoundsAfterSumming() {
        TaxResult result = new TaxResult(2025, null, null, null,
                List.of(Diagnostic.error("INSTRUMENT_EXCLUDED", "NL0000009538 is left out of the Doh-KDVP because of the error above", null)),
                List.of(match("a", "1.004"), match("a", "1.004"), match("b", "-0.5")), List.of(), false, false);
        Statistics s = Statistics.of(result);
        assertEquals("2.01", s.gains().toPlainString());
        assertEquals("0.50", s.losses().toPlainString());
        assertEquals("1.51", s.net().toPlainString());
        assertEquals(2, s.sales());
        assertEquals(List.of("NL0000009538"), s.leftOut());
    }
}
