package si.opendavki.ledger;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * Stock splits that some Trading 212 exports do not list at all (seen in exports covering 2024). Without the split, later
 * sales are larger than the recorded purchases. A split is added only when the file holds an earlier trade of that share
 * and no split of it lies near the date, and every addition is reported with its source.
 */
public final class KnownSplits {
    private record Split(String isin, LocalDate date, int newQuantity, String source) {}

    private static final List<Split> SPLITS = List.of(
            new Split("US9311421039", LocalDate.of(2024, 2, 26), 3,
                    "https://corporate.walmart.com/news/2024/01/30/walmart-announces-3-for-1-stock-split"),
            new Split("US67066G1040", LocalDate.of(2024, 6, 10), 10,
                    "https://fortune.com/2024/06/10/nvidia-stock-split-10-for-1-rally-3-trillion-market-cap-ai-chips/"),
            new Split("US8356993076", LocalDate.of(2024, 10, 8), 5,
                    "https://www.sec.gov/Archives/edgar/data/313838/000110465924060803/tm2414258d1_6k.htm"));

    private KnownSplits() {}

    public record Result(Ledger ledger, List<Diagnostic> diagnostics) {}

    public static Result apply(Ledger ledger) {
        List<LedgerEntry> entries = new ArrayList<>(ledger.entries());
        List<Diagnostic> diags = new ArrayList<>();
        for (Split s : SPLITS) {
            Trade held = ledger.entries().stream()
                    .filter(e -> e instanceof Trade t && t.broker().equals("trading212") && s.isin().equals(t.instrument().isin())
                            && t.date().isBefore(s.date()))
                    .map(e -> (Trade) e).findFirst().orElse(null);
            boolean listed = ledger.entries().stream().anyMatch(e -> e instanceof CorporateAction c
                    && s.isin().equals(c.instrument().isin()) && Math.abs(ChronoUnit.DAYS.between(c.date(), s.date())) <= 45);
            if (held == null || listed) continue;
            String description = s.newQuantity() + " for 1 split, not listed in the export";
            entries.add(new CorporateAction("known-split-" + s.isin() + "-" + s.date(), held.broker(), held.account(), s.date(),
                    held.source(), held.instrument(), CorporateAction.Type.SPLIT, BigDecimal.valueOf(s.newQuantity()),
                    BigDecimal.ONE, description));
            diags.add(Diagnostic.warning("SPLIT_ADDED", held.instrument().key() + ": added the " + description + ", effective "
                    + s.date() + " (source: " + s.source() + "); check it against your broker", held.source()));
        }
        return new Result(Ledger.of(entries), diags);
    }
}
