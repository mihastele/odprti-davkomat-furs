package si.opendavki.tax;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The worked examples of the FURS note "Dobiček iz kapitala – pravilo navidezne odsvojitve kapitala" (1st edition, January
 * 2015). Events are "P date quantity" and "O date quantity", every sale at a loss; the expected values are the quantities
 * the note marks NE (loss not recognised), in the order of the sales.
 */
class LossRuleTest {

    /** Runs FIFO over the events to build what the rule needs. */
    private static List<String> disallowed(String... events) {
        record Lot(String id, LocalDate date, BigDecimal[] left) {}
        List<Lot> lots = new ArrayList<>();
        List<LossRule.Purchase> purchases = new ArrayList<>();
        List<LossRule.Sale> sales = new ArrayList<>();
        List<String> order = new ArrayList<>();
        int n = 0;
        for (String event : events) {
            String[] p = event.split(" ");
            LocalDate date = LocalDate.parse(p[1]);
            BigDecimal qty = new BigDecimal(p[2]);
            String id = p[0] + n++;
            if (p[0].equals("P")) {
                lots.add(new Lot(id, date, new BigDecimal[] {qty}));
                purchases.add(new LossRule.Purchase(id, date, qty));
                continue;
            }
            Map<String, LocalDate> consumed = new LinkedHashMap<>();
            BigDecimal need = qty;
            for (Lot l : lots) {
                if (need.signum() == 0 || l.left()[0].signum() == 0) continue;
                BigDecimal take = l.left()[0].min(need);
                l.left()[0] = l.left()[0].subtract(take);
                need = need.subtract(take);
                consumed.put(l.id(), l.date());
            }
            Map<String, BigDecimal> held = new LinkedHashMap<>();
            lots.forEach(l -> held.put(l.id(), l.left()[0]));
            sales.add(new LossRule.Sale(id, date, qty, true, consumed, held));
            order.add(id);
        }
        Map<String, LossRule.Outcome> outcome = LossRule.apply(purchases, sales, List.of());
        return order.stream().map(id -> outcome.get(id).disallowed().stripTrailingZeros().toPlainString()).toList();
    }

    @Test void aLossWithoutReplacementIsRecognised() { // examples 1, 6, 7, 22, 23
        assertEquals(List.of("0"), disallowed("P 2007-12-12 50", "O 2008-01-05 50"));
        assertEquals(List.of("0"), disallowed("P 2007-12-12 50", "O 2008-01-05 25"));
        assertEquals(List.of("0"), disallowed("P 2008-02-01 100", "O 2008-02-03 100", "P 2008-04-10 10"));
    }

    @Test void sharesBoughtWithin30DaysAfterBlockThatManyUnits() { // examples 8, 9, 3 (first sale), 12
        assertEquals(List.of("25"), disallowed("P 2007-12-12 50", "O 2008-01-05 25", "P 2008-01-31 50"));
        assertEquals(List.of("50"), disallowed("P 2007-12-12 50", "O 2008-01-05 50", "P 2008-01-31 50"));
        assertEquals(List.of("20"), disallowed("P 2007-12-12 50", "O 2008-01-05 25", "P 2008-01-31 20"));
        assertEquals(List.of("100"), disallowed("P 2008-01-01 200", "O 2008-03-10 200", "P 2008-03-15 100"));
    }

    @Test void anUntouchedRecentPurchaseBlocksToo() { // examples 5, 10, 13, 15
        assertEquals(List.of("100"), disallowed("P 2008-01-01 100", "P 2008-04-01 100", "O 2008-04-15 100"));
        assertEquals(List.of("10"), disallowed("P 2007-02-01 50", "P 2007-12-12 10", "O 2008-01-05 40"));
        assertEquals(List.of("50"), disallowed("P 2008-01-01 50", "P 2008-03-31 50", "P 2008-04-02 50", "O 2008-04-10 50"));
        assertEquals(List.of("75"), disallowed("P 2007-09-24 100", "P 2007-12-18 50", "P 2007-12-26 25", "O 2008-01-06 100"));
    }

    @Test void sellingEverythingBoughtRecognisesTheWholeLoss() { // examples 14, 18
        assertEquals(List.of("0"), disallowed("P 2007-09-01 100", "P 2007-09-17 100", "P 2007-09-18 100", "P 2008-02-04 100",
                "P 2008-02-05 100", "O 2008-02-05 500"));
        assertEquals(List.of("0"), disallowed("P 2008-07-25 120", "P 2008-07-26 20", "P 2008-08-02 400", "P 2008-08-02 400",
                "P 2008-08-08 600", "O 2008-08-17 1540"));
    }

    @Test void onlyPurchasesInsideTheWindowCount() { // examples 4, 19, 20, 21
        assertEquals(List.of("20"), disallowed("P 2007-12-12 50", "P 2008-01-05 50", "P 2008-02-05 50", "P 2008-03-05 50",
                "O 2008-04-15 100", "P 2008-05-05 20"));
        assertEquals(List.of("100", "0"), disallowed("P 2008-02-01 500", "O 2008-03-10 100", "O 2008-03-15 100", "P 2008-03-20 100"));
        assertEquals(List.of("100"), disallowed("P 2007-09-24 100", "O 2008-02-03 100", "P 2008-02-10 50", "P 2008-02-11 50"));
        assertEquals(List.of("40"), disallowed("P 2007-09-24 100", "O 2008-02-03 100", "P 2008-02-10 10", "P 2008-02-11 10",
                "P 2008-02-12 10", "P 2008-02-13 10"));
    }

    @Test void replacementUnitsAreUsedOnceInOrderOfSale() { // examples 11, 16, 17
        assertEquals(List.of("100", "0"), disallowed("P 2008-01-01 200", "O 2008-03-10 100", "O 2008-03-15 100", "P 2008-03-20 100"));
        assertEquals(List.of("550", "0", "0", "0", "0"), disallowed("P 2008-09-24 600", "P 2008-09-24 350", "P 2008-09-24 50",
                "P 2008-09-24 500", "O 2008-11-15 600", "O 2008-11-19 350", "O 2008-11-19 50", "O 2008-11-21 500",
                "P 2008-12-05 550", "O 2008-12-12 550"));
        assertEquals(List.of("3", "2", "8", "0"), disallowed("P 2008-05-29 10", "P 2008-05-29 4", "P 2008-05-29 10",
                "O 2008-06-18 22", "O 2008-07-10 2", "P 2008-07-16 3", "P 2008-07-19 5", "O 2008-08-06 8", "P 2008-08-08 10",
                "O 2008-09-18 10"));
    }

    @Test void aSplitBetweenPurchaseAndSaleIsTakenIntoAccount() {
        // 10 bought, sold at a loss, then a 2-for-1 split and 10 bought back: those 10 replace 5 of the units sold.
        Map<String, LossRule.Outcome> r = LossRule.apply(
                List.of(new LossRule.Purchase("p1", LocalDate.parse("2025-01-01"), new BigDecimal("10")),
                        new LossRule.Purchase("p2", LocalDate.parse("2025-06-20"), new BigDecimal("10"))),
                List.of(new LossRule.Sale("s", LocalDate.parse("2025-06-01"), new BigDecimal("10"), true,
                        Map.of("p1", LocalDate.parse("2025-01-01")), Map.of())),
                List.of(new LossRule.Ratio(LocalDate.parse("2025-06-10"), new BigDecimal("2"), BigDecimal.ONE)));
        assertEquals(0, new BigDecimal("5").compareTo(r.get("s").disallowed()));
    }
}
