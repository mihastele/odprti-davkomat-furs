package si.opendavki.tax;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Art. 97(5) ZDoh-2, first indent: a loss does not reduce the tax base as far as the same capital was acquired within 30
 * days before or after the disposal. Quantities are matched as in the FURS note "pravilo navidezne odsvojitve kapitala":
 * each replacement unit blocks the loss on one unit sold, losses are matched in order of sale, and a purchase blocks nothing
 * with the units the same sale takes from it.
 *
 * <p>One case is not settled by that note (its examples disagree): a sale that takes older shares and only part of a recent
 * purchase. What is left of the recent purchase is then counted, which errs towards paying more, and flagged.
 * Disposals to family members or to one's own company (second indent) cannot be seen in broker data and are not checked.
 */
final class LossRule {
    static final int WINDOW_DAYS = 30;
    private static final int SCALE = 16;

    private LossRule() {}

    record Purchase(String id, LocalDate date, BigDecimal quantity) {}

    /** A split or conversion: {@code newQuantity} units for every {@code oldQuantity}, effective at the start of its day. */
    record Ratio(LocalDate date, BigDecimal newQuantity, BigDecimal oldQuantity) {}

    /**
     * @param consumed  acquisition date of every lot the sale took shares from, by lot id
     * @param heldAfter units still held of each lot right after the sale, by lot id, in the units of the sale day
     */
    record Sale(String id, LocalDate date, BigDecimal quantity, boolean loss, Map<String, LocalDate> consumed,
                Map<String, BigDecimal> heldAfter) {}

    /** @param disallowed units of the sale whose loss does not reduce the tax base (0 for a sale without a loss) */
    record Outcome(BigDecimal disallowed, boolean unsettled) {}

    static Map<String, Outcome> apply(List<Purchase> purchases, List<Sale> sales, List<Ratio> ratios) {
        List<Purchase> ordered = purchases.stream().sorted(Comparator.comparing(Purchase::date)).toList();
        Map<String, BigDecimal> used = new HashMap<>(); // per purchase, in its own units
        Map<String, Outcome> out = new HashMap<>();
        for (Sale sale : new ArrayList<>(sales).stream().sorted(Comparator.comparing(Sale::date)).toList()) {
            BigDecimal open = sale.loss() ? sale.quantity() : BigDecimal.ZERO;
            boolean unsettled = false;
            for (Purchase p : ordered) {
                if (open.signum() == 0) break;
                if (p.date().isBefore(sale.date().minusDays(WINDOW_DAYS)) || p.date().isAfter(sale.date().plusDays(WINDOW_DAYS))) continue;
                boolean taken = sale.consumed().containsKey(p.id());
                if (taken && sale.consumed().values().stream().noneMatch(d -> d.isBefore(p.date()))) continue;
                BigDecimal factor = factor(ratios, p.date(), sale.date());
                BigDecimal available = p.quantity().subtract(used.getOrDefault(p.id(), BigDecimal.ZERO)).multiply(factor);
                if (!p.date().isAfter(sale.date())) available = available.min(sale.heldAfter().getOrDefault(p.id(), BigDecimal.ZERO));
                if (available.signum() <= 0) continue;
                BigDecimal take = available.min(open);
                used.merge(p.id(), take.divide(factor, SCALE, RoundingMode.HALF_UP), BigDecimal::add);
                open = open.subtract(take);
                unsettled |= taken;
            }
            out.put(sale.id(), new Outcome(sale.loss() ? sale.quantity().subtract(open) : BigDecimal.ZERO, unsettled));
        }
        return out;
    }

    /** What one unit of the purchase day is worth in units of the sale day. */
    private static BigDecimal factor(List<Ratio> ratios, LocalDate purchase, LocalDate sale) {
        BigDecimal num = BigDecimal.ONE, den = BigDecimal.ONE;
        for (Ratio r : ratios) {
            if (r.date().isAfter(purchase) && !r.date().isAfter(sale)) {
                num = num.multiply(r.newQuantity());
                den = den.multiply(r.oldQuantity());
            } else if (r.date().isAfter(sale) && !r.date().isAfter(purchase)) {
                num = num.multiply(r.oldQuantity());
                den = den.multiply(r.newQuantity());
            }
        }
        return num.divide(den, SCALE, RoundingMode.HALF_UP);
    }
}
