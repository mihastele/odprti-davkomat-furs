package si.opendavki.cli;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import si.opendavki.model.Dividend;
import si.opendavki.tax.LotMatch;
import si.opendavki.tax.TaxResult;

/**
 * Totals of a computed year for reading and charting: EUR, rounded to cents after summing. They cover only what was
 * computed; {@code leftOut} names the securities an error removed.
 */
public record Statistics(BigDecimal gains, BigDecimal losses, BigDecimal net, int sales, BigDecimal dividends,
                         BigDecimal dividendTax, int dividendCount, BigDecimal interest, BigDecimal interestTax,
                         List<Amount> dividendsByCountry, List<String> leftOut) {

    public record Amount(String label, BigDecimal value) {}

    /** {@code losses} is a positive number: the sum of the lot matches that lost money. */
    static Statistics of(TaxResult result) {
        BigDecimal gains = BigDecimal.ZERO, losses = BigDecimal.ZERO;
        for (LotMatch m : result.lotMatches()) {
            if (m.gainEur().signum() > 0) gains = gains.add(m.gainEur());
            else losses = losses.add(m.gainEur().negate());
        }
        List<Dividend> paid = result.div() == null ? List.of() : result.div().dividends();
        BigDecimal dividends = BigDecimal.ZERO, dividendTax = BigDecimal.ZERO;
        Map<String, BigDecimal> countries = new TreeMap<>();
        for (Dividend d : paid) {
            dividends = dividends.add(d.grossValue());
            dividendTax = dividendTax.add(d.foreignTax());
            countries.merge(d.sourceCountry(), d.grossValue(), BigDecimal::add);
        }
        BigDecimal interest = BigDecimal.ZERO, interestTax = BigDecimal.ZERO;
        if (result.obr() != null) {
            for (var row : result.obr().interest()) {
                interest = interest.add(row.value());
                interestTax = interestTax.add(row.foreignTax());
            }
        }
        List<Amount> byCountry = countries.entrySet().stream().map(e -> new Amount(e.getKey(), cents(e.getValue())))
                .sorted(Comparator.comparing(Amount::value).reversed()).toList();
        List<String> leftOut = result.diagnostics().stream().filter(d -> d.code().equals("INSTRUMENT_EXCLUDED"))
                .map(d -> d.message().split(" is left out", 2)[0]).distinct().toList();
        int sales = (int) result.lotMatches().stream().map(LotMatch::saleEntryId).distinct().count();
        return new Statistics(cents(gains), cents(losses), cents(gains.subtract(losses)), sales, cents(dividends), cents(dividendTax),
                paid.size(), cents(interest), cents(interestTax), byCountry, leftOut);
    }

    private static BigDecimal cents(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }

    /** Amounts as text, so the page shows exactly what was computed. */
    public Map<String, Object> toJson() {
        return Map.ofEntries(Map.entry("gains", gains.toPlainString()), Map.entry("losses", losses.toPlainString()),
                Map.entry("net", net.toPlainString()), Map.entry("sales", sales), Map.entry("dividends", dividends.toPlainString()),
                Map.entry("dividendTax", dividendTax.toPlainString()), Map.entry("dividendCount", dividendCount),
                Map.entry("interest", interest.toPlainString()), Map.entry("interestTax", interestTax.toPlainString()),
                Map.entry("dividendsByCountry", dividendsByCountry.stream()
                        .map(a -> Map.of("label", a.label(), "value", a.value().toPlainString())).toList()),
                Map.entry("leftOut", leftOut));
    }
}
