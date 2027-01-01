package si.opendavki.broker.ibkr;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.stream.XMLStreamException;
import si.opendavki.broker.EntryIds;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.StatementSource;
import si.opendavki.ledger.CorporateAction;
import si.opendavki.ledger.Diagnostic;
import si.opendavki.ledger.DividendPayment;
import si.opendavki.ledger.Instrument;
import si.opendavki.ledger.InterestPayment;
import si.opendavki.ledger.SecurityTransfer;
import si.opendavki.ledger.Trade;

/** One import of Flex Query files: each record becomes an entry, is joined to one, is skipped with a reason or fails. */
final class FlexImport {
    private static final String BROKER = "ibkr";
    private static final Pattern SPLIT = Pattern.compile("(?i)SPLIT (\\d+(?:\\.\\d+)?) FOR (\\d+(?:\\.\\d+)?)");
    private static final Pattern WHT_COUNTRY = Pattern.compile("-\\s*([A-Z]{2})\\s+TAX\\b");
    private static final Pattern INTEREST_MONTH = Pattern.compile("(?i)\\bFOR\\s+([A-Z]{3}-\\d{4})");
    /** Sections that only describe the account or repeat what trades and cash already say. */
    private static final Set<String> IGNORED_SECTIONS = Set.of("AccountInformation", "SecuritiesInfo", "OpenPositions", "CashReport",
            "EquitySummaryInBase", "MTMPerformanceSummaryInBase", "FIFOPerformanceSummaryInBase", "ConversionRates",
            "ChangeInDividendAccruals", "OpenDividendAccruals", "StmtFunds", "MTDYTDPerformanceSummary");

    private record Item(ImportResult.Builder out, int record, FlexXml.Rec rec) {
        String get(String name) { return rec.get(name); }
        String account() { return rec.account(); }
        si.opendavki.ledger.SourceRef ref() { return out.ref(record); }
    }

    private final List<ImportResult.Builder> builders = new ArrayList<>();
    private final List<Integer> counts = new ArrayList<>();
    private final Set<String> seen = new HashSet<>();
    private final Map<String, String> issuerCountries = new HashMap<>();
    private final EntryIds ids = new EntryIds("ibkr-flex");
    private final List<Item> dividends = new ArrayList<>(), taxes = new ArrayList<>(), interest = new ArrayList<>();
    private final Map<String, List<Item>> actions = new LinkedHashMap<>();

    List<ImportResult> run(List<StatementSource> sources) {
        for (StatementSource source : sources) load(source);
        dividends();
        interest();
        actions.values().forEach(this::corporateAction);
        List<ImportResult> results = new ArrayList<>();
        for (int i = 0; i < builders.size(); i++) results.add(builders.get(i).build(counts.get(i)));
        return results;
    }

    private void load(StatementSource source) {
        ImportResult.Builder out = ImportResult.builder(source, IbkrFlexAdapter.ID);
        builders.add(out);
        List<FlexXml.Rec> records;
        try {
            records = FlexXml.read(source.content());
        } catch (XMLStreamException e) {
            out.diagnostic(Diagnostic.error("UNREADABLE_FILE", "Cannot read " + source.name() + " as Flex Query XML: " + e.getMessage(), out.ref(1)));
            counts.add(0);
            return;
        }
        counts.add(records.size());
        out.recordLines(n -> records.isEmpty() ? n : records.get(n - 1).line());
        for (FlexXml.Rec r : records) {
            if (r.section().equals("SecuritiesInfo") && !r.get("issuerCountryCode").isEmpty()) issuerCountries.put(r.get("isin"), r.get("issuerCountryCode"));
        }
        Set<String> withExecutions = new HashSet<>();
        for (FlexXml.Rec r : records) {
            if (r.element().equals("Trade") && (r.get("levelOfDetail").isEmpty() || r.get("levelOfDetail").equals("EXECUTION"))) {
                withExecutions.add(r.account());
            }
        }
        Set<String> unknownSections = new HashSet<>();
        for (int i = 0; i < records.size(); i++) {
            Item item = new Item(out, i + 1, records.get(i));
            try {
                record(item, withExecutions.contains(item.account()), unknownSections);
            } catch (IllegalArgumentException | DateTimeParseException e) {
                out.failed(item.record(), "BAD_ROW", "Cannot use the record: " + e.getMessage());
            }
        }
    }

    private void record(Item item, boolean hasExecutions, Set<String> unknownSections) {
        FlexXml.Rec r = item.rec();
        String element = r.element();
        String transaction = r.get("transactionID");
        boolean summary = r.get("levelOfDetail").equals("SUMMARY");
        if (!transaction.isEmpty() && !summary && !element.equals("Lot")
                && !seen.add(item.account() + "|" + element + "|" + transaction + "|" + r.get("levelOfDetail"))) {
            item.out().skipped(item.record(), "DUPLICATE_ROW", "Transaction " + transaction + " already read from another file");
            return;
        }
        switch (element) {
            case "Trade" -> trade(item, hasExecutions);
            case "Lot" -> item.out().skipped(item.record(), "LOT_DETAIL", "Lot detail; lots are rebuilt by the FIFO engine");
            case "CashTransaction" -> cash(item);
            case "CorporateAction" -> {
                String group = r.get("actionID").isEmpty() ? "row " + System.identityHashCode(r) : r.get("actionID") + "|" + r.get("type");
                actions.computeIfAbsent(item.account() + "|" + group, k -> new ArrayList<>()).add(item);
            }
            case "Transfer" -> transfer(item);
            default -> {
                if (IGNORED_SECTIONS.contains(r.section())) {
                    item.out().skipped(item.record(), "METADATA", "Section " + r.section() + " produces no entry");
                } else {
                    item.out().skipped(item.record(), "UNKNOWN_SECTION_ROW", "Record of section " + r.section());
                    if (unknownSections.add(r.section())) {
                        item.out().diagnostic(Diagnostic.warning("UNKNOWN_SECTION", "Section '" + r.section() + "' is not known to this "
                                + "importer; check that it holds nothing to declare", item.ref()));
                    }
                }
            }
        }
    }

    // ---- trades ---------------------------------------------------------------------------------------------------

    private void trade(Item item, boolean hasExecutions) {
        FlexXml.Rec r = item.rec();
        String level = r.get("levelOfDetail");
        if (!level.isEmpty() && !level.equals("EXECUTION")) {
            if (hasExecutions) item.out().skipped(item.record(), "SUMMARY_ROW", level + " row; the executions are imported");
            else item.out().failed(item.record(), "NEEDS_EXECUTIONS", "Only " + level + " rows; in the Flex Query tick 'Executions' for Trades");
            return;
        }
        String category = r.get("assetCategory");
        if (category.equals("CASH")) {
            item.out().skipped(item.record(), "FOREX_TRADE", "Currency conversion; not a security disposal");
            return;
        }
        if (!category.equals("STK") && !category.equals("FUND")) {
            item.out().skipped(item.record(), "UNSUPPORTED_ASSET_CATEGORY", "'" + category + "' trades are not supported (separate tax "
                    + "treatment): " + r.get("symbol"), Diagnostic.Severity.WARNING);
            return;
        }
        if (r.get("buySell").contains("(Ca.)") || r.get("transactionType").equals("TradeCancel")) {
            item.out().failed(item.record(), "CANCELLED_TRADE", "A cancellation of a trade of " + r.get("symbol") + "; remove it and the "
                    + "cancelled trade with an overrides file");
            return;
        }
        BigDecimal quantity = number(r, "quantity");
        if (quantity.signum() == 0) throw new IllegalArgumentException("quantity is 0");
        String currency = r.get("currency");
        BigDecimal commission = optional(r, "ibCommission");
        String feeCurrency = r.get("ibCommissionCurrency").isEmpty() ? currency : r.get("ibCommissionCurrency");
        BigDecimal fee = commission.signum() < 0 ? commission.negate() : BigDecimal.ZERO;
        BigDecimal transactionTax = optional(r, "taxes").abs();
        BigDecimal uncountedTax = BigDecimal.ZERO;
        if (transactionTax.signum() > 0) {
            if (fee.signum() == 0) { fee = transactionTax; feeCurrency = currency; }
            else if (feeCurrency.equals(currency)) fee = fee.add(transactionTax);
            else uncountedTax = transactionTax;
        }
        String id = r.get("transactionID").isEmpty()
                ? ids.derive(item.account(), r.get("symbol"), r.get("dateTime"), quantity.toPlainString(), r.get("tradePrice"))
                : r.get("transactionID");
        item.out().mapped(item.record(), new Trade(id, BROKER, item.account(), date(r, "tradeDate", "dateTime"), item.ref(), instrument(r),
                quantity.signum() > 0 ? Trade.Side.BUY : Trade.Side.SELL, quantity.abs(), number(r, "tradePrice"), currency, fee, feeCurrency));
        if (commission.signum() > 0) {
            item.out().diagnostic(Diagnostic.warning("COMMISSION_REBATE", "Commission of " + commission.toPlainString() + " " + feeCurrency
                    + " was credited to you; the trade is recorded with no commission", item.ref()));
        }
        if (uncountedTax.signum() > 0) {
            item.out().diagnostic(Diagnostic.warning("FEE_NOT_INCLUDED", "Transaction tax of " + uncountedTax.toPlainString() + " " + currency
                    + " is not in the fee, which is in " + feeCurrency, item.ref()));
        }
    }

    // ---- cash -----------------------------------------------------------------------------------------------------

    private void cash(Item item) {
        FlexXml.Rec r = item.rec();
        if (r.get("levelOfDetail").equals("SUMMARY")) {
            item.out().skipped(item.record(), "SUMMARY_ROW", "Summary of the detail rows");
            return;
        }
        String type = r.get("type");
        switch (type) {
            case "Dividends", "Payment In Lieu Of Dividends" -> dividends.add(item);
            case "Withholding Tax" -> taxes.add(item);
            case "Broker Interest Received" -> interest.add(item);
            case "Broker Interest Paid", "Other Fees", "Advisor Fees", "Deposits/Withdrawals", "Deposits & Withdrawals", "Deposits" ->
                    item.out().skipped(item.record(), "NOT_INCOME", type + " is not taxable income");
            default -> item.out().skipped(item.record(), "UNSUPPORTED_CASH_TYPE", "'" + type + "' of " + r.get("amount") + " " + r.get("currency")
                    + " is not imported; check whether it must be declared: " + r.get("description"), Diagnostic.Severity.WARNING);
        }
    }

    private static String dividendKey(Item i) {
        String security = i.get("isin").isEmpty() ? i.get("symbol") : i.get("isin");
        return i.account() + "|" + security + "|" + date(i.rec(), "dateTime", "settleDate") + "|" + i.get("currency");
    }

    private void dividends() {
        Map<String, List<Item>> paid = new LinkedHashMap<>(), withheld = new LinkedHashMap<>();
        for (Item d : dividends) group(paid, d);
        for (Item t : taxes) {
            if (t.get("symbol").isEmpty() && t.get("isin").isEmpty()) continue; // tax on interest
            group(withheld, t);
        }
        paid.forEach((key, rows) -> dividend(rows, withheld.remove(key)));
        withheld.values().forEach(rows -> rows.forEach(t -> t.out().failed(t.record(), "WHT_WITHOUT_DIVIDEND", "No dividend to attach this "
                + "withholding tax to; also import the file of the year the dividend was paid")));
    }

    private static void group(Map<String, List<Item>> groups, Item item) {
        try {
            number(item.rec(), "amount");
            groups.computeIfAbsent(dividendKey(item), k -> new ArrayList<>()).add(item);
        } catch (IllegalArgumentException | DateTimeParseException e) {
            item.out().failed(item.record(), "BAD_ROW", "Cannot use the record: " + e.getMessage());
        }
    }

    private void dividend(List<Item> rows, List<Item> taxRows) {
        Item first = rows.get(0);
        List<Item> tax = taxRows == null ? List.of() : taxRows;
        BigDecimal gross = sum(rows), withheld = sum(tax).negate();
        if (gross.signum() < 0 || (gross.signum() > 0 && withheld.signum() < 0)) {
            fail(rows, "DIVIDEND_NEEDS_REVIEW", "Dividends and tax of " + first.get("symbol") + " net to " + gross.toPlainString() + " and "
                    + withheld.toPlainString() + " (a reversal of an earlier payment?); handle manually");
            fail(tax, "DIVIDEND_NEEDS_REVIEW", "Belongs to a reversed dividend");
            return;
        }
        if (gross.signum() == 0) {
            if (withheld.signum() != 0) {
                fail(tax, "DIVIDEND_NEEDS_REVIEW", "Withholding tax remains on a reversed dividend of " + first.get("symbol"));
            } else {
                tax.forEach(i -> i.out().skipped(i.record(), "DIVIDEND_REVERSED", "Tax of a reversed dividend"));
            }
            rows.forEach(i -> i.out().skipped(i.record(), "DIVIDEND_REVERSED", "Dividend and its reversal cancel out"));
            return;
        }
        FlexXml.Rec r = first.rec();
        String isin = r.get("isin");
        String country = r.get("issuerCountryCode").isEmpty() ? issuerCountries.getOrDefault(isin, "") : r.get("issuerCountryCode");
        for (Item t : tax) {
            Matcher m = WHT_COUNTRY.matcher(t.get("description"));
            if (m.find()) country = m.group(1);
        }
        if (!country.matches("[A-Z]{2}")) country = isin.matches("[A-Z]{2}.*") ? isin.substring(0, 2) : null;
        String id = r.get("transactionID").isEmpty() ? ids.derive(dividendKey(first), gross.toPlainString()) : r.get("transactionID");
        first.out().mapped(first.record(), new DividendPayment(id, BROKER, first.account(), date(r, "dateTime", "settleDate"), first.ref(),
                instrument(r), gross, withheld, r.get("currency"), country));
        rows.stream().skip(1).forEach(i -> merge(i, first, "DIVIDEND_ROWS_MERGED", "Same instrument, date and currency"));
        tax.forEach(i -> merge(i, first, "WITHHOLDING_JOINED", "Withholding tax joined to its dividend"));
        if (rows.stream().anyMatch(i -> i.get("type").startsWith("Payment"))) {
            first.out().diagnostic(Diagnostic.warning("PAYMENT_IN_LIEU", "Payment in lieu of dividend for " + r.get("symbol")
                    + " is treated as a dividend; confirm its tax treatment", first.ref()));
        }
    }

    /** A row joined to an entry that may come from another file, whose line number would mean nothing here. */
    private static void merge(Item item, Item into, String code, String note) {
        if (item.out() == into.out()) item.out().merged(item.record(), into.ref().line(), code, note);
        else item.out().skipped(item.record(), code, note + " (joined to " + into.ref().file() + " line " + into.ref().line() + ")");
    }

    private void interest() {
        Map<String, List<Item>> taxByKey = new LinkedHashMap<>();
        for (Item t : taxes) {
            if (t.get("symbol").isEmpty() && t.get("isin").isEmpty()) taxByKey.computeIfAbsent(interestKey(t), k -> new ArrayList<>()).add(t);
        }
        for (Item i : interest) {
            try {
                interest(i, taxByKey);
            } catch (IllegalArgumentException | DateTimeParseException e) {
                i.out().failed(i.record(), "BAD_ROW", "Cannot use the record: " + e.getMessage());
            }
        }
        taxByKey.values().forEach(rows -> fail(rows, "WHT_WITHOUT_INTEREST", "No credit interest to attach this withholding tax to"));
    }

    private static String interestKey(Item i) {
        Matcher m = INTEREST_MONTH.matcher(i.get("description"));
        return i.account() + "|" + i.get("currency") + "|" + (m.find() ? m.group(1).toUpperCase(java.util.Locale.ROOT) : i.get("dateTime"));
    }

    private void interest(Item item, Map<String, List<Item>> taxByKey) {
        FlexXml.Rec r = item.rec();
        BigDecimal amount = number(r, "amount");
        if (amount.signum() <= 0) {
            item.out().skipped(item.record(), "NOT_INCOME", "Interest that is not income: " + r.get("description"));
            return;
        }
        List<Item> tax = taxByKey.getOrDefault(interestKey(item), List.of());
        BigDecimal withheld = sum(tax).negate();
        if (withheld.signum() < 0) {
            withheld = BigDecimal.ZERO; // a net refund stays in taxByKey and fails there
            tax = List.of();
        }
        String entity = r.statement().getOrDefault("ibEntity", "");
        String id = r.get("transactionID").isEmpty() ? ids.derive(interestKey(item), amount.toPlainString()) : r.get("transactionID");
        item.out().mapped(item.record(), new InterestPayment(id, BROKER, item.account(), date(r, "dateTime", "settleDate"), item.ref(), amount,
                withheld, r.get("currency"), entity.isEmpty() ? "Interactive Brokers" : "Interactive Brokers (" + entity + ")", null,
                r.get("description")));
        if (!tax.isEmpty()) {
            taxByKey.remove(interestKey(item));
            tax.forEach(t -> merge(t, item, "WITHHOLDING_JOINED", "Withholding tax joined to its interest"));
        }
    }

    // ---- corporate actions and transfers ----------------------------------------------------------------------------

    /** IBKR writes an ISIN-changing split as two rows with one actionID: the old shares removed, the new ones added. */
    private void corporateAction(List<Item> rows) {
        try {
            Item first = rows.get(0);
            String type = first.get("type");
            String category = first.get("assetCategory");
            if (!category.isEmpty() && !category.equals("STK") && !category.equals("FUND")) {
                rows.forEach(i -> i.out().skipped(i.record(), "UNSUPPORTED_ASSET_CATEGORY", "Corporate action on '" + category
                        + "' is not supported", Diagnostic.Severity.WARNING));
                return;
            }
            Matcher ratio = SPLIT.matcher(first.get("description"));
            if ((type.equals("FS") || type.equals("RS") || type.equals("FI")) && ratio.find()) {
                List<String> isins = rows.stream().map(i -> i.get("isin")).distinct().toList();
                BigDecimal newQuantity = new BigDecimal(ratio.group(1)), oldQuantity = new BigDecimal(ratio.group(2));
                if (isins.size() == 1) {
                    apply(rows, first, CorporateAction.Type.SPLIT, newQuantity, oldQuantity, null);
                    return;
                }
                Item removed = rows.stream().filter(i -> number(i.rec(), "quantity").signum() < 0).findFirst().orElse(null);
                Item added = rows.stream().filter(i -> number(i.rec(), "quantity").signum() > 0).findFirst().orElse(null);
                if (isins.size() == 2 && removed != null && added != null) {
                    apply(rows, removed, CorporateAction.Type.CONVERSION, newQuantity, oldQuantity, instrument(added.rec()));
                    return;
                }
            }
            for (Item i : rows) apply(List.of(i), i, CorporateAction.Type.UNSUPPORTED, null, null, null);
        } catch (IllegalArgumentException | DateTimeParseException e) {
            fail(rows, "BAD_ROW", "Cannot use the corporate action: " + e.getMessage());
        }
    }

    private void apply(List<Item> rows, Item from, CorporateAction.Type type, BigDecimal newQuantity, BigDecimal oldQuantity, Instrument target) {
        String id = from.get("transactionID").isEmpty()
                ? ids.derive(from.account(), "CA", from.get("isin"), from.get("dateTime"), from.get("description"))
                : from.get("transactionID");
        from.out().mapped(from.record(), new CorporateAction(id, BROKER, from.account(), date(from.rec(), "dateTime", "reportDate"),
                from.ref(), instrument(from.rec()), type, newQuantity, oldQuantity, from.get("description"), target));
        rows.stream().filter(i -> i != from).forEach(i -> merge(i, from, "ACTION_LEG", "Other side of the same corporate action"));
    }

    private void transfer(Item item) {
        FlexXml.Rec r = item.rec();
        String category = r.get("assetCategory");
        if (!category.equals("STK") && !category.equals("FUND")) {
            item.out().skipped(item.record(), "UNSUPPORTED_ASSET_CATEGORY", "Transfer of '" + category + "' is not a security transfer");
            return;
        }
        SecurityTransfer.Direction direction = SecurityTransfer.Direction.valueOf(r.get("direction"));
        String id = r.get("transactionID").isEmpty()
                ? ids.derive(item.account(), "TR", r.get("isin"), r.get("date"), r.get("quantity"), r.get("direction"))
                : r.get("transactionID");
        item.out().mapped(item.record(), new SecurityTransfer(id, BROKER, item.account(), date(r, "date", "dateTime"), item.ref(),
                instrument(r), direction, number(r, "quantity").abs(), null, null, null, r.get("company").isEmpty() ? null : r.get("company")));
    }

    // ---- values -----------------------------------------------------------------------------------------------------

    private static Instrument instrument(FlexXml.Rec r) {
        String symbol = r.get("symbol").replaceFirst("\\.OLD$", "");
        String isin = r.get("isin");
        Instrument.AssetClass assetClass = switch (r.get("subCategory")) {
            case "COMMON", "ADR" -> Instrument.AssetClass.STOCK;
            case "ETF" -> Instrument.AssetClass.ETF;
            default -> r.get("assetCategory").equals("FUND") ? Instrument.AssetClass.FUND : Instrument.AssetClass.OTHER;
        };
        String name = r.get("description").isEmpty() || r.element().equals("CashTransaction") || r.element().equals("CorporateAction")
                ? symbol : r.get("description");
        return new Instrument(isin.isEmpty() ? null : isin, symbol, name, assetClass);
    }

    /** The first of the named attributes that is filled, as {@code yyyyMMdd} or {@code yyyy-MM-dd}, with or without a time. */
    private static LocalDate date(FlexXml.Rec r, String... names) {
        for (String name : names) {
            String v = r.get(name);
            if (v.isEmpty()) continue;
            if (v.matches("\\d{8}([;, T].*)?")) return LocalDate.parse(v.substring(0, 8), DateTimeFormatter.BASIC_ISO_DATE);
            if (v.matches("\\d{4}-\\d{2}-\\d{2}([;, T].*)?")) return LocalDate.parse(v.substring(0, 10));
            throw new IllegalArgumentException("date '" + v + "'; set the Flex Query's date format back to the default (yyyyMMdd)");
        }
        throw new IllegalArgumentException("no " + names[0]);
    }

    private static BigDecimal number(FlexXml.Rec r, String name) {
        String v = r.get(name);
        if (v.isEmpty()) throw new IllegalArgumentException("no " + name);
        return new BigDecimal(v);
    }

    private static BigDecimal optional(FlexXml.Rec r, String name) {
        return r.get(name).isEmpty() ? BigDecimal.ZERO : number(r, name);
    }

    private static BigDecimal sum(List<Item> items) {
        return items.stream().map(i -> number(i.rec(), "amount")).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static void fail(List<Item> rows, String code, String message) {
        rows.forEach(i -> i.out().failed(i.record(), code, message));
    }
}
