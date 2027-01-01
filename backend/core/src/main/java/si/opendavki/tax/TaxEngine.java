package si.opendavki.tax;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import si.opendavki.fx.FxService;
import si.opendavki.fx.Rate;
import si.opendavki.fx.RateUnavailableException;
import si.opendavki.ledger.*;
import si.opendavki.model.*;

/**
 * Turns a ledger into the Doh-KDVP and Doh-Div inputs for one tax year. See docs/tax-engine.md for the rules.
 *
 * <p>Policy: nothing is guessed. An instrument that hits an error (missing purchase history, unsupported corporate
 * action, missing rate, unknown cost basis, ...) is left out of the report entirely and the result is marked incomplete.
 * Only instruments with a sale in the year are processed, so old data of unrelated holdings cannot cause errors.
 */
public final class TaxEngine {
    private static final int SCALE = 12;

    private final FxService fx;
    private final TaxOptions options;

    public TaxEngine(FxService fx, TaxOptions options) {
        this.fx = fx;
        this.options = options;
    }

    public TaxResult compute(Ledger ledger, int year, Taxpayer taxpayer) {
        return compute(ledger, year, taxpayer, List.of());
    }

    /** @param priorDiagnostics findings from before the computation (for example ignored entries), kept in the audit trail */
    public TaxResult compute(Ledger ledger, int year, Taxpayer taxpayer, List<Diagnostic> priorDiagnostics) {
        Run run = new Run(year);
        run.diagnostics.addAll(priorDiagnostics);
        LocalDate yearStart = LocalDate.of(year, 1, 1), yearEnd = LocalDate.of(year, 12, 31);

        Map<String, String> conversions = conversionTargets(run, ledger, yearEnd);
        Map<String, List<LedgerEntry>> byInstrument = new LinkedHashMap<>();
        Map<String, List<LedgerEntry>> afterYear = new HashMap<>(); // only the 30-day loss rule looks there
        for (LedgerEntry e : ledger.entries()) {
            if (e.instrument() != null) {
                Map<String, List<LedgerEntry>> target = e.date().isAfter(yearEnd) ? afterYear : byInstrument;
                target.computeIfAbsent(finalKey(e.instrument().key(), conversions), k -> new ArrayList<>()).add(e);
            }
        }

        List<KdvpItem> items = new ArrayList<>();
        for (Map.Entry<String, List<LedgerEntry>> group : byInstrument.entrySet()) {
            List<LedgerEntry> entries = group.getValue();
            boolean soldInYear = entries.stream().anyMatch(e -> e instanceof Trade t && t.side() == Trade.Side.SELL
                    && !t.date().isBefore(yearStart));
            if (soldInYear) {
                new InstrumentRun(run, entries, afterYear.getOrDefault(group.getKey(), List.of()), group.getKey(), yearStart)
                        .process().ifPresent(items::add);
            }
        }
        List<Dividend> dividends = dividends(run, ledger, yearStart, yearEnd);
        List<InterestRow> interest = interest(run, ledger, yearStart, yearEnd);

        KdvpReport kdvp = items.isEmpty() ? null : new KdvpReport(taxpayer, year, true, items);
        DivReport div = dividends.isEmpty() ? null : new DivReport(taxpayer, year, dividends);
        ObrReport obr = interest.isEmpty() ? null : new ObrReport(taxpayer, year, true, interest);
        run.diagnostics.addAll(DeclarationChecker.check(kdvp, div, obr));
        for (String adapter : run.adapters) {
            if (adapter.endsWith("-draft")) {
                run.diagnostics.add(Diagnostic.warning("DRAFT_SOURCE_USED", "The report contains data from the DRAFT importer '" + adapter
                        + "', which was written without a real statement. Verify every figure that comes from it against the broker's own documents.", null));
            }
        }
        boolean complete = run.diagnostics.stream().noneMatch(d -> d.severity() == Diagnostic.Severity.ERROR);
        return new TaxResult(year, kdvp, div, obr, List.copyOf(run.diagnostics), List.copyOf(run.matches), List.copyOf(run.rates), complete, options.includeFees());
    }

    /**
     * Old instrument key to the key it was converted into (explicit {@link CorporateAction.Type#CONVERSION} entries up to
     * the end of the year). An instrument converted into two different targets keeps its first target and raises an ERROR.
     */
    private static Map<String, String> conversionTargets(Run run, Ledger ledger, LocalDate yearEnd) {
        Map<String, String> next = new HashMap<>();
        for (LedgerEntry e : ledger.entries()) {
            if (!(e instanceof CorporateAction c) || c.type() != CorporateAction.Type.CONVERSION || c.date().isAfter(yearEnd)) continue;
            String previous = next.putIfAbsent(c.instrument().key(), c.target().key());
            if (previous != null && !previous.equals(c.target().key())) {
                run.diagnostics.add(Diagnostic.error("CONFLICTING_CONVERSION", c.instrument().key() + " is converted into both "
                        + previous + " and " + c.target().key() + "; the second conversion is ignored", c.source()));
            }
        }
        return next;
    }

    /** Follows conversions to the instrument holders end up with; a cycle stops at the key where it closes. */
    private static String finalKey(String key, Map<String, String> next) {
        Set<String> seen = new HashSet<>();
        String current = key;
        while (next.containsKey(current) && seen.add(current)) current = next.get(current);
        return current;
    }

    /** Shared mutable collectors for one computation. */
    private static final class Run {
        final int year;
        final List<Diagnostic> diagnostics = new ArrayList<>();
        final List<LotMatch> matches = new ArrayList<>();
        final List<RateUse> rates = new ArrayList<>();
        /** Adapters that produced entries which ended up in the report (draft ones are called out). */
        final Set<String> adapters = new java.util.TreeSet<>();
        Run(int year) { this.year = year; }

        /**
         * A rate source that cannot be reached fails every entry for the same reason; report that cause once and let the
         * per-instrument INSTRUMENT_EXCLUDED lines say what it affected.
         */
        void addOnce(Diagnostic d) {
            boolean repeatedCause = d.code().equals("RATE_UNAVAILABLE") && diagnostics.stream()
                    .anyMatch(x -> x.code().equals("RATE_UNAVAILABLE") && x.message().equals(d.message()));
            if (!repeatedCause) diagnostics.add(d);
        }
    }

    /** Signals the first problem of an instrument; the instrument is then excluded. */
    private static final class Failure extends RuntimeException {
        final Diagnostic diagnostic;
        Failure(String code, String message, SourceRef source) {
            super(message);
            this.diagnostic = Diagnostic.error(code, message, source);
        }
    }

    // ---- EUR conversion ---------------------------------------------------------------------------------------

    private BigDecimal eur(Run run, BigDecimal amount, String currency, LocalDate date, LedgerEntry e, String what) {
        Rate r;
        try {
            r = fx.rate(currency, date);
        } catch (RateUnavailableException ex) {
            throw new Failure("RATE_UNAVAILABLE", ex.getMessage(), e.source());
        }
        if (!currency.equals("EUR")) {
            run.rates.add(new RateUse(e.id(), e.source(), what, currency, r.requestedDate(), r.rateDate(), r.unitsPerEur(), r.source()));
            if (r.warning() != null) {
                run.diagnostics.add(Diagnostic.warning("RATE_JUMP", "Suspicious exchange rate: " + r.warning() + "; check the rate source file", e.source()));
            }
            if (r.isFallback()) {
                run.diagnostics.add(Diagnostic.info("RATE_FALLBACK", "No " + r.source() + " rate for " + currency + " on " + date
                        + "; used the rate of " + r.rateDate(), e.source()));
            }
        }
        return r.toEur(amount);
    }

    /** Unit price in EUR, including the fee share when configured (added for purchases, deducted for sales). */
    private BigDecimal unitEur(Run run, Trade t) {
        BigDecimal unit = eur(run, t.price(), t.currency(), t.date(), t, "price");
        if (options.includeFees() && t.fee().signum() > 0) {
            BigDecimal feePerUnit = eur(run, t.fee(), t.feeCurrency(), t.date(), t, "fee").divide(t.quantity(), SCALE, RoundingMode.HALF_UP);
            unit = t.side() == Trade.Side.BUY ? unit.add(feePerUnit) : unit.subtract(feePerUnit);
        }
        if (unit.signum() < 0) {
            throw new Failure("NEGATIVE_UNIT_VALUE", "Unit value after fees is negative (" + unit.toPlainString() + " EUR)", t.source());
        }
        return unit;
    }

    // ---- per-instrument FIFO ----------------------------------------------------------------------------------

    /** Gains on capital held this long are not taxed (sales from 2022 on). */
    private static final int EXEMPT_AFTER_YEARS = 15;
    /** "Vrsta dividende" codes of the FURS instructions for Doh-Div. */
    private static final String DIVIDEND = "1", FUND_DISTRIBUTION = "4";

    private record Split(LocalDate date, BigDecimal newQty, BigDecimal oldQty) {}

    private static final class Lot {
        final LocalDate date;
        BigDecimal qty;
        BigDecimal unitCost; // null: cost unknown (incoming transfer without basis)
        final SourceRef source;
        final String entryId;
        final long seq;
        /** Doh-KDVP acquisition type: "B" bought, "E" received in an exchange of capital (after a conversion). */
        String type = "B";
        Lot(LocalDate date, BigDecimal qty, BigDecimal unitCost, SourceRef source, String entryId, long seq) {
            this.date = date; this.qty = qty; this.unitCost = unitCost; this.source = source; this.entryId = entryId; this.seq = seq;
        }
    }

    private record Bought(Trade trade, BigDecimal unitCost) {}
    private record Sold(Trade trade, BigDecimal unitProceeds) {}
    /** A lot that entered the pool in the report year through an incoming transfer that carried its own date and cost. */
    private record Arrived(LocalDate acquired, LocalDate arrivedOn, BigDecimal qty, BigDecimal unitCost, SourceRef source) {}

    private final class InstrumentRun {
        private final Run run;
        private final List<LedgerEntry> entries;
        private final LocalDate yearStart;
        private final Instrument instrument;
        private final List<Lot> pool = new ArrayList<>();
        private final List<LotMatch> matches = new ArrayList<>();
        private final List<Bought> boughtInYear = new ArrayList<>();
        private final List<Sold> soldInYear = new ArrayList<>();
        private final List<Arrived> arrivedInYear = new ArrayList<>();
        private final List<Split> splitsInYear = new ArrayList<>();
        private final Set<String> appliedSplits = new HashSet<>();
        private final List<LocalDate> conversionsInYear = new ArrayList<>();
        private final Set<String> pairedTransfers;
        private final List<LedgerEntry> later;
        private final List<LossRule.Purchase> purchases = new ArrayList<>();
        private final List<LossRule.Sale> sales = new ArrayList<>();
        private final List<LossRule.Ratio> ratios = new ArrayList<>();
        private Map<String, LossRule.Outcome> losses = Map.of();
        private List<Lot> snapshot;
        private long seq;

        InstrumentRun(Run run, List<LedgerEntry> entries, List<LedgerEntry> later, String finalKey, LocalDate yearStart) {
            this.run = run;
            this.entries = entries;
            this.later = later;
            this.yearStart = yearStart;
            this.instrument = finalInstrument(entries, finalKey);
            this.pairedTransfers = TransferPairing.paired(entries);
        }

        /** The instrument the sheet is issued for: the latest description of the final key, else a conversion's target. */
        private static Instrument finalInstrument(List<LedgerEntry> entries, String finalKey) {
            Instrument latest = null, target = null;
            for (LedgerEntry e : entries) {
                if (e instanceof CorporateAction c && c.type() == CorporateAction.Type.CONVERSION) {
                    if (c.target().key().equals(finalKey)) target = c.target();
                } else if (e.instrument().key().equals(finalKey)) {
                    latest = e.instrument();
                }
            }
            return latest != null ? latest : target != null ? target : entries.get(0).instrument();
        }

        java.util.Optional<KdvpItem> process() {
            int rateStart = run.rates.size();
            try {
                requireIsin();
                for (LedgerEntry e : entries) {
                    if (snapshot == null && !e.date().isBefore(yearStart)) snapshot = copyPool();
                    apply(e);
                }
                if (snapshot == null) snapshot = copyPool();
                applyLossRule();
                KdvpItem item = buildSheet();
                run.matches.addAll(matches);
                entries.forEach(e -> run.adapters.add(e.source().adapter()));
                return java.util.Optional.of(item);
            } catch (Failure f) {
                // keep this instrument's INFO/WARNING trail but drop its rates and matches: nothing of it is reported
                run.addOnce(f.diagnostic);
                while (run.rates.size() > rateStart) run.rates.remove(run.rates.size() - 1);
                run.diagnostics.add(Diagnostic.error("INSTRUMENT_EXCLUDED", instrument.key()
                        + " is left out of the Doh-KDVP because of the error above", f.diagnostic.source()));
                return java.util.Optional.empty();
            }
        }

        private void requireIsin() {
            SourceRef ref = entries.get(0).source();
            if (instrument.isin() == null) {
                throw new Failure("MISSING_ISIN", "Sold instrument " + instrument.symbol() + " has no ISIN; Doh-KDVP needs it", ref);
            }
            if (!instrument.isin().matches("[A-Z]{2}[A-Z0-9]{9}\\d")) {
                throw new Failure("INVALID_ISIN", "Invalid ISIN '" + instrument.isin() + "'", ref);
            }
        }

        private boolean inYear(LocalDate d) { return !d.isBefore(yearStart); }

        private void apply(LedgerEntry e) {
            switch (e) {
                case Trade t when t.side() == Trade.Side.BUY -> buy(t);
                case Trade t -> sell(t);
                case CorporateAction c -> corporateAction(c);
                case SecurityTransfer s -> transfer(s);
                case DividendPayment d -> { /* dividends are handled separately */ }
                case InterestPayment i -> { /* interest is handled separately */ }
            }
        }

        private void buy(Trade t) {
            BigDecimal unitCost = unitEur(run, t);
            addLot(new Lot(t.date(), t.quantity(), unitCost, t.source(), t.id(), seq++));
            purchases.add(new LossRule.Purchase(t.id(), t.date(), t.quantity()));
            if (inYear(t.date())) boughtInYear.add(new Bought(t, unitCost));
        }

        private void sell(Trade t) {
            BigDecimal unitProceeds = unitEur(run, t);
            BigDecimal need = t.quantity();
            BigDecimal result = BigDecimal.ZERO;
            Map<String, LocalDate> consumed = new LinkedHashMap<>();
            List<LocalDate> exempt = new ArrayList<>();
            for (Lot lot : new ArrayList<>(pool)) {
                if (need.signum() == 0) break;
                if (lot.unitCost == null) {
                    throw new Failure("SALE_USES_UNKNOWN_COST", "Sale of " + instrument.key() + " on " + t.date()
                            + " consumes a lot with unknown cost (transfer from " + lot.source + " without cost basis)", t.source());
                }
                BigDecimal take = lot.qty.min(need);
                BigDecimal gain = take.multiply(unitProceeds.subtract(lot.unitCost));
                if (inYear(t.date())) {
                    matches.add(new LotMatch(instrument.key(), instrument.symbol(), t.id(), t.source(), t.date(),
                            lot.entryId, lot.source, lot.date, take, lot.unitCost, unitProceeds, gain));
                }
                result = result.add(gain);
                consumed.put(lot.entryId, lot.date);
                if (!lot.date.isAfter(t.date().minusYears(EXEMPT_AFTER_YEARS))) exempt.add(lot.date);
                lot.qty = lot.qty.subtract(take);
                need = need.subtract(take);
                if (lot.qty.signum() == 0) pool.remove(lot);
            }
            if (need.signum() > 0) {
                throw new Failure("MISSING_PURCHASE_HISTORY", "Sale of " + t.quantity().stripTrailingZeros().toPlainString() + " "
                        + instrument.key() + " on " + t.date() + " is short by " + need.stripTrailingZeros().toPlainString()
                        + ": a purchase or transfer-in is missing", t.source());
            }
            Map<String, BigDecimal> held = new HashMap<>();
            for (Lot lot : pool) held.merge(lot.entryId, lot.qty, BigDecimal::add);
            sales.add(new LossRule.Sale(t.id(), t.date(), t.quantity(), result.signum() < 0, consumed, held));
            if (!inYear(t.date())) return;
            soldInYear.add(new Sold(t, unitProceeds));
            if (!exempt.isEmpty()) {
                run.diagnostics.add(Diagnostic.warning("HOLDING_PERIOD_EXEMPT", "Sale of " + instrument.key() + " on " + t.date()
                        + " includes shares acquired on " + exempt.get(0) + ", held " + EXEMPT_AFTER_YEARS + " years or more; the "
                        + "gain on those is tax-free and they do not belong on the sheet", t.source()));
            }
        }

        /** Art. 97(5): which part of each loss sale of the year may not reduce the tax base (F10 = no). */
        private void applyLossRule() {
            List<LossRule.Purchase> all = new ArrayList<>(purchases);
            List<LossRule.Ratio> allRatios = new ArrayList<>(ratios);
            for (LedgerEntry e : later) {
                if (e instanceof Trade t && t.side() == Trade.Side.BUY) {
                    all.add(new LossRule.Purchase(t.id(), t.date(), t.quantity()));
                } else if (e instanceof CorporateAction c && c.type() != CorporateAction.Type.UNSUPPORTED
                        && appliedSplits.add(actionKey(c))) {
                    allRatios.add(new LossRule.Ratio(c.date(), c.newQuantity(), c.oldQuantity()));
                }
            }
            losses = LossRule.apply(all, sales, allRatios);
        }

        private void corporateAction(CorporateAction c) {
            if (c.type() == CorporateAction.Type.UNSUPPORTED) {
                throw new Failure("UNSUPPORTED_CORPORATE_ACTION", "Corporate action on " + instrument.key() + " (" + c.description()
                        + ") is not supported; positions and cost basis cannot be derived", c.source());
            }
            boolean conversion = c.type() == CorporateAction.Type.CONVERSION;
            // The same action is reported by every broker holding the instrument; apply it once.
            if (!appliedSplits.add(actionKey(c))) {
                run.diagnostics.add(Diagnostic.info(conversion ? "CONVERSION_DUPLICATE" : "SPLIT_DUPLICATE", (conversion ? "Conversion" : "Split")
                        + " of " + c.instrument().key() + " on " + c.date() + " already applied from another entry", c.source()));
                return;
            }
            for (Lot lot : pool) {
                lot.qty = lot.qty.multiply(c.newQuantity()).divide(c.oldQuantity(), SCALE, RoundingMode.HALF_UP);
                if (lot.unitCost != null) lot.unitCost = lot.unitCost.multiply(c.oldQuantity()).divide(c.newQuantity(), SCALE, RoundingMode.HALF_UP);
                if (conversion) lot.type = "E";
            }
            ratios.add(new LossRule.Ratio(c.date(), c.newQuantity(), c.oldQuantity()));
            if (inYear(c.date())) splitsInYear.add(new Split(c.date(), c.newQuantity(), c.oldQuantity()));
            if (conversion) {
                if (inYear(c.date())) conversionsInYear.add(c.date());
                run.diagnostics.add(Diagnostic.warning("CONVERSION_ASSUMED_TAX_NEUTRAL", c.instrument().key() + " is converted into "
                        + c.target().key() + " on " + c.date() + "; lots keep their acquisition dates and total cost (an exchange without "
                        + "cash), which is an unverified assumption", c.source()));
            }
        }

        private static String actionKey(CorporateAction c) {
            boolean conversion = c.type() == CorporateAction.Type.CONVERSION;
            return (conversion ? "CONVERSION|" + c.instrument().key() + "|" + c.target().key() + "|" : "SPLIT|") + c.date() + "|"
                    + c.newQuantity().stripTrailingZeros() + "|" + c.oldQuantity().stripTrailingZeros();
        }

        private void transfer(SecurityTransfer s) {
            if (pairedTransfers.contains(s.id())) {
                run.diagnostics.add(Diagnostic.info("TRANSFER_PAIRED", "Transfer of " + s.quantity().stripTrailingZeros().toPlainString()
                        + " " + instrument.key() + " between own accounts; lots keep their original date and cost", s.source()));
                return;
            }
            if (s.direction() == SecurityTransfer.Direction.IN) {
                BigDecimal cost = null;
                LocalDate date = s.acquisitionDate() != null ? s.acquisitionDate() : s.date();
                if (s.costBasisPerUnit() != null && s.acquisitionDate() != null) {
                    cost = eur(run, s.costBasisPerUnit(), s.costCurrency(), s.acquisitionDate(), s, "transfer cost basis");
                } else {
                    run.diagnostics.add(Diagnostic.warning("TRANSFER_BASIS_MISSING", "Incoming transfer of " + instrument.key()
                            + " has no acquisition date and cost basis; selling these shares will fail", s.source()));
                }
                Lot lot = new Lot(date, s.quantity(), cost, s.source(), s.id(), seq++);
                addLot(lot);
                if (inYear(s.date()) && cost != null) arrivedInYear.add(new Arrived(date, s.date(), s.quantity(), cost, s.source()));
            } else {
                run.diagnostics.add(Diagnostic.warning("TRANSFER_OUT_UNPAIRED", "Outgoing transfer of " + instrument.key()
                        + " has no matching incoming transfer; treated as leaving the portfolio (oldest lots first), not as a sale", s.source()));
                BigDecimal need = s.quantity();
                for (Lot lot : new ArrayList<>(pool)) {
                    if (need.signum() == 0) break;
                    BigDecimal take = lot.qty.min(need);
                    lot.qty = lot.qty.subtract(take);
                    need = need.subtract(take);
                    if (lot.qty.signum() == 0) pool.remove(lot);
                }
                if (need.signum() > 0) {
                    throw new Failure("MISSING_PURCHASE_HISTORY", "Transfer out of " + instrument.key() + " exceeds holdings by "
                            + need.stripTrailingZeros().toPlainString(), s.source());
                }
            }
        }

        /** Keeps the pool in FIFO order: acquisition date, then arrival. */
        private void addLot(Lot lot) {
            int i = 0;
            while (i < pool.size() && !pool.get(i).date.isAfter(lot.date)) i++;
            pool.add(i, lot);
        }

        private List<Lot> copyPool() {
            List<Lot> copy = new ArrayList<>();
            for (Lot l : pool) {
                Lot c = new Lot(l.date, l.qty, l.unitCost, l.source, l.entryId, l.seq);
                c.type = l.type;
                copy.add(c);
            }
            return copy;
        }

        // ---- sheet ----------------------------------------------------------------------------------------

        /**
         * One PLVP sheet: lots still open on 1 January (remaining quantity, original date and unit cost), then the
         * year's purchases and sales, all restated into the units valid after the year's splits so the running stock (F8)
         * is consistent.
         */
        private KdvpItem buildSheet() {
            List<SecurityEvent> events = new ArrayList<>();
            for (Lot l : snapshot) {
                if (l.unitCost == null || l.qty.signum() == 0) continue;
                events.add(purchaseEvent(l.date, l.date, l.qty, l.unitCost, l.type, l.source.toString() + " (carried into " + run.year + ")"));
            }
            for (Arrived a : arrivedInYear) {
                // The row keeps the original acquisition date; quantity and cost are as stated on the day the lot arrived.
                events.add(purchaseEvent(a.acquired(), a.arrivedOn(), a.qty(), a.unitCost(), "B", a.source() + " (transferred in)"));
            }
            for (Bought b : boughtInYear) events.add(purchaseEvent(b.trade().date(), b.trade().date(), b.trade().quantity(), b.unitCost(), "B", b.trade().source().toString()));
            for (Sold s : soldInYear) addSale(events, s);
            verifyBalance(events);

            boolean fund = instrument.assetClass() == Instrument.AssetClass.ETF || instrument.assetClass() == Instrument.AssetClass.FUND;
            String code = instrument.symbol() != null && instrument.symbol().length() <= 10 ? instrument.symbol() : null;
            String name = instrument.name() != null ? instrument.name() : instrument.symbol();
            if (name != null && name.length() > 100) {
                run.diagnostics.add(Diagnostic.warning("NAME_TRUNCATED", "Name of " + instrument.key() + " truncated to 100 characters",
                        entries.get(0).source()));
                name = name.substring(0, 100);
            }
            return KdvpItem.ofSecurity(SheetType.PLVP, new Security(instrument.isin(), code, name, fund, events));
        }

        /** One sale row, or two when only part of a loss may reduce the tax base; F10 is written on losses only. */
        private void addSale(List<SecurityEvent> events, Sold s) {
            Trade t = s.trade();
            LossRule.Outcome outcome = losses.get(t.id());
            boolean loss = sales.stream().anyMatch(x -> x.id().equals(t.id()) && x.loss());
            if (!loss) {
                addSaleRow(events, s, t.quantity(), null);
                return;
            }
            BigDecimal blocked = outcome.disallowed();
            if (blocked.signum() > 0) {
                addSaleRow(events, s, blocked, false);
                run.diagnostics.add(Diagnostic.warning("LOSS_NOT_DEDUCTIBLE", "The loss on "
                        + blocked.stripTrailingZeros().toPlainString() + " " + instrument.key() + " sold on " + t.date()
                        + " does not reduce the tax base: the same security was bought within " + LossRule.WINDOW_DAYS
                        + " days (art. 97(5) ZDoh-2)", t.source()));
            }
            if (blocked.compareTo(t.quantity()) < 0) addSaleRow(events, s, t.quantity().subtract(blocked), true);
            if (outcome.unsettled()) {
                run.diagnostics.add(Diagnostic.warning("LOSS_RULE_CHECK", "Sale of " + instrument.key() + " on " + t.date()
                        + " takes older shares and part of a recent purchase; FURS examples treat this differently, so the rest "
                        + "of that purchase was counted as replacing the sold shares. Check field F10", t.source()));
            }
            if (t.date().plusDays(LossRule.WINDOW_DAYS).getYear() > run.year) {
                run.diagnostics.add(Diagnostic.warning("LOSS_WINDOW_OPEN", "The loss on " + instrument.key() + " sold on "
                        + t.date() + " also depends on purchases up to " + t.date().plusDays(LossRule.WINDOW_DAYS)
                        + "; make sure the imported statements reach that date", t.source()));
            }
        }

        private void addSaleRow(List<SecurityEvent> events, Sold s, BigDecimal quantity, Boolean deductible) {
            Restated r = restate(s.trade().date(), quantity, s.unitProceeds());
            events.add(new SecurityEvent(SecurityEvent.Kind.SALE, s.trade().date(), r.qty, r.unit, null, null, null, deductible,
                    s.trade().source().toString()));
        }

        private record Restated(BigDecimal qty, BigDecimal unit) {}

        /** Units valid after the year's splits that happen after {@code date} (splits are effective at the start of their day). */
        private Restated restate(LocalDate date, BigDecimal qty, BigDecimal unit) {
            BigDecimal num = BigDecimal.ONE, den = BigDecimal.ONE;
            for (Split s : splitsInYear) {
                if (s.date().isAfter(date)) { num = num.multiply(s.newQty()); den = den.multiply(s.oldQty()); }
            }
            return new Restated(qty.multiply(num).divide(den, SCALE, RoundingMode.HALF_UP),
                    unit.multiply(den).divide(num, SCALE, RoundingMode.HALF_UP));
        }

        /** @param restateDate splits after this day are applied to quantity and price; {@code date} is what the row shows */
        private SecurityEvent purchaseEvent(LocalDate date, LocalDate restateDate, BigDecimal qty, BigDecimal unit, String baseType, String ref) {
            Restated r = restate(restateDate, qty, unit);
            // A row that predates a conversion of the year is shown as received in an exchange of capital ("E").
            boolean exchanged = baseType.equals("E") || conversionsInYear.stream().anyMatch(d -> d.isAfter(restateDate));
            return new SecurityEvent(SecurityEvent.Kind.PURCHASE, date, r.qty, r.unit, exchanged ? "E" : "B", ref);
        }

        /** The sheet's final stock must equal what the FIFO pool still holds (known-cost lots). */
        private void verifyBalance(List<SecurityEvent> events) {
            BigDecimal sheet = BigDecimal.ZERO;
            for (SecurityEvent e : events) sheet = e.kind() == SecurityEvent.Kind.PURCHASE ? sheet.add(e.quantity()) : sheet.subtract(e.quantity());
            BigDecimal held = pool.stream().filter(l -> l.unitCost != null).map(l -> l.qty).reduce(BigDecimal.ZERO, BigDecimal::add);
            if (sheet.subtract(held).abs().compareTo(new BigDecimal("0.000001")) > 0) {
                throw new Failure("INTERNAL_INCONSISTENCY", "Sheet stock " + sheet.toPlainString() + " differs from FIFO holdings "
                        + held.toPlainString() + " for " + instrument.key(), entries.get(0).source());
            }
        }
    }

    // ---- dividends --------------------------------------------------------------------------------------------

    private List<Dividend> dividends(Run run, Ledger ledger, LocalDate from, LocalDate to) {
        List<Dividend> out = new ArrayList<>();
        Set<String> noted = new HashSet<>();
        for (LedgerEntry e : ledger.entries()) {
            if (!(e instanceof DividendPayment d) || d.date().isBefore(from) || d.date().isAfter(to)) continue;
            try {
                if (d.sourceCountry() == null) {
                    throw new Failure("MISSING_COUNTRY", "Dividend of " + d.instrument().key() + " on " + d.date()
                            + " has no source country (needed for Doh-Div)", d.source());
                }
                BigDecimal gross = eur(run, d.gross(), d.currency(), d.date(), d, "gross dividend");
                BigDecimal tax = d.withholdingTax().signum() == 0 ? BigDecimal.ZERO
                        : eur(run, d.withholdingTax(), d.currency(), d.date(), d, "withholding tax");
                String name = d.instrument().name() != null ? d.instrument().name() : d.instrument().symbol();
                boolean fund = d.instrument().assetClass() == Instrument.AssetClass.ETF
                        || d.instrument().assetClass() == Instrument.AssetClass.FUND;
                out.add(new Dividend(d.date(), null, name, null, d.sourceCountry(), fund ? FUND_DISTRIBUTION : DIVIDEND, gross, tax,
                        d.sourceCountry(), null, d.source().toString()));
                run.adapters.add(d.source().adapter());
                if (noted.add(d.instrument().key())) {
                    if (fund) {
                        run.diagnostics.add(Diagnostic.warning("FUND_DISTRIBUTION", d.instrument().key() + " is treated as an "
                                + "investment fund (dividend type 4). If it distributes interest (a bond or money-market fund), "
                                + "declare it on Doh-Obr with interest type 7 instead", d.source()));
                    }
                    run.diagnostics.add(Diagnostic.warning("PAYER_DETAILS_MISSING", "Payer address and tax number of "
                            + d.instrument().key() + " are not in broker statements; complete them in eDavki", d.source()));
                }
            } catch (Failure f) {
                run.addOnce(f.diagnostic);
                run.diagnostics.add(Diagnostic.error("DIVIDEND_EXCLUDED", "Dividend of " + d.instrument().key() + " on " + d.date()
                        + " is left out of the Doh-Div because of the error above", d.source()));
            }
        }
        return out;
    }

    // ---- interest ---------------------------------------------------------------------------------------------

    /**
     * Interest of the year for Doh-Obr: each payment converted at its own date, gross and foreign tax separately. Payer country,
     * address and tax number are never invented; the interest type code comes from {@code OPENDAVKI_INTEREST_TYPE_CODE}.
     */
    private List<InterestRow> interest(Run run, Ledger ledger, LocalDate from, LocalDate to) {
        List<InterestRow> out = new ArrayList<>();
        Set<String> noted = new HashSet<>();
        for (LedgerEntry e : ledger.entries()) {
            if (!(e instanceof InterestPayment i) || i.date().isBefore(from) || i.date().isAfter(to)) continue;
            try {
                BigDecimal gross = eur(run, i.gross(), i.currency(), i.date(), i, "interest");
                BigDecimal tax = i.withholdingTax().signum() == 0 ? BigDecimal.ZERO : eur(run, i.withholdingTax(), i.currency(), i.date(), i, "withholding tax on interest");
                String payer = i.payer() != null ? i.payer() : i.broker();
                out.add(new InterestRow(i.date(), payer, null, i.sourceCountry(), options.interestTypeCode(), gross, tax, i.sourceCountry(), i.source().toString()));
                run.adapters.add(i.source().adapter());
                if (noted.add(payer)) {
                    run.diagnostics.add(Diagnostic.warning("INTEREST_PAYER_DETAILS_MISSING", "Payer address, tax number" + (i.sourceCountry() == null ? " and country" : "")
                            + " of '" + payer + "' are not in broker statements; complete them in eDavki", i.source()));
                }
            } catch (Failure f) {
                run.addOnce(f.diagnostic);
                run.diagnostics.add(Diagnostic.error("INTEREST_EXCLUDED", "Interest of " + i.date() + " is left out of the Doh-Obr because of the error above", i.source()));
            }
        }
        if (!out.isEmpty() && options.interestTypeCode() == null) {
            run.diagnostics.add(Diagnostic.warning("INTEREST_TYPE_CODE_UNSET", "The Doh-Obr interest type code is not set (OPENDAVKI_INTEREST_TYPE_CODE): the schema "
                    + "does not list the codes, so the field is left empty. The FURS instructions name 4 (similar financial claims) "
                    + "and 7 (investment fund income paid as interest); confirm which applies", null));
        }
        return out;
    }
}
