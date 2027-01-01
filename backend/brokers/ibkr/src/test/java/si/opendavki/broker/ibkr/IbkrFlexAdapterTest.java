package si.opendavki.broker.ibkr;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import si.opendavki.broker.AdapterContext;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.StatementSource;
import si.opendavki.ledger.*;

/** Synthetic Flex Query files following the layout in docs/ibkr.md; expected values are computed by hand. */
class IbkrFlexAdapterTest {
    private final IbkrFlexAdapter adapter = new IbkrFlexAdapter();

    private static String flex(String body) {
        return "<FlexQueryResponse queryName=\"q\" type=\"AF\"><FlexStatements count=\"1\">\n"
                + "<FlexStatement accountId=\"U1\" fromDate=\"20250101\" toDate=\"20251231\">\n" + body
                + "\n</FlexStatement></FlexStatements></FlexQueryResponse>\n";
    }

    private List<ImportResult> read(String... files) {
        List<StatementSource> sources = new ArrayList<>();
        for (int i = 0; i < files.length; i++) sources.add(StatementSource.ofText("f" + i + ".xml", files[i]));
        sources.forEach(s -> assertTrue(adapter.accepts(s)));
        return adapter.readAll(sources, AdapterContext.defaults());
    }

    private static List<String> codes(ImportResult r) {
        return r.diagnostics().stream().filter(d -> d.severity() != Diagnostic.Severity.INFO).map(Diagnostic::code).toList();
    }

    private static void assertNum(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), "expected " + expected + " but was " + actual.toPlainString());
    }

    private static final String SELL = "<Trades>\n<Trade currency=\"USD\" assetCategory=\"STK\" subCategory=\"COMMON\" symbol=\"AAPL\" isin=\"US0378331005\" "
            + "dateTime=\"20250210;101502\" tradeDate=\"20250210\" quantity=\"-4\" tradePrice=\"230\" ibCommission=\"-1\" "
            + "ibCommissionCurrency=\"USD\" taxes=\"-0.5\" buySell=\"SELL\" transactionID=\"7\" levelOfDetail=\"EXECUTION\" />\n"
            + "<Lot symbol=\"AAPL\" quantity=\"4\" transactionID=\"1\" levelOfDetail=\"CLOSED_LOT\" />\n"
            + "<Trade assetCategory=\"CFD\" symbol=\"SAP\" quantity=\"10\" transactionID=\"8\" levelOfDetail=\"EXECUTION\" />\n</Trades>";

    @Test void executionsBecomeTradesAndEveryRecordIsAccountedFor() {
        ImportResult r = read(flex(SELL)).get(0);
        assertEquals(3, r.stats().rowsRead());
        Trade t = (Trade) r.entries().get(0);
        assertEquals(Trade.Side.SELL, t.side());
        assertNum("4", t.quantity());
        assertNum("1.5", t.fee()); // commission 1 + transaction tax 0.5
        assertEquals("7", t.id());
        assertEquals("U1", t.account());
        assertEquals(4, t.source().line());
        assertEquals(List.of("UNSUPPORTED_ASSET_CATEGORY"), codes(r));
    }

    private static final String KO = "<CashTransaction currency=\"USD\" symbol=\"KO\" isin=\"US1912161007\" dateTime=\"20251215;202000\" ";

    @Test void withholdingFromALaterFileJoinsItsDividend() {
        var r = read(flex("<CashTransactions>\n" + KO + "amount=\"15.9\" type=\"Dividends\" transactionID=\"1\" levelOfDetail=\"DETAIL\" />\n"
                        + KO + "amount=\"-2.39\" type=\"Withholding Tax\" description=\"KO - US TAX\" transactionID=\"2\" levelOfDetail=\"DETAIL\" />\n</CashTransactions>"),
                flex("<CashTransactions>\n" + KO + "amount=\"0.80\" type=\"Withholding Tax\" transactionID=\"3\" levelOfDetail=\"DETAIL\" />\n"
                        + KO + "amount=\"-2.39\" type=\"Withholding Tax\" transactionID=\"2\" levelOfDetail=\"DETAIL\" />\n</CashTransactions>"));
        DividendPayment d = (DividendPayment) r.get(0).entries().get(0);
        assertNum("15.9", d.gross());
        assertNum("1.59", d.withholdingTax()); // 2.39 - 0.80, the repeated row counts once
        assertEquals("US", d.sourceCountry());
        assertTrue(r.get(1).entries().isEmpty());
        assertEquals(2, r.get(1).stats().rowsRead());
    }

    @Test void interestAndItsTaxAreJoinedByMonth() {
        ImportResult r = read(flex("<CashTransactions>\n"
                + "<CashTransaction currency=\"EUR\" dateTime=\"20250403\" amount=\"10\" type=\"Broker Interest Received\" description=\"EUR CREDIT INT FOR MAR-2025\" transactionID=\"1\" />\n"
                + "<CashTransaction currency=\"EUR\" dateTime=\"20250404\" amount=\"-2\" type=\"Withholding Tax\" description=\"WITHHOLDING ON CREDIT INT FOR MAR-2025\" transactionID=\"2\" />\n"
                + "<CashTransaction currency=\"EUR\" dateTime=\"20250404\" amount=\"-3\" type=\"Broker Interest Paid\" transactionID=\"3\" />\n"
                + "</CashTransactions>")).get(0);
        InterestPayment i = (InterestPayment) r.entries().get(0);
        assertNum("10", i.gross());
        assertNum("2", i.withholdingTax());
        assertEquals(List.of(), codes(r));
    }

    @Test void anIsinChangingReverseSplitIsOneConversion() {
        ImportResult r = read(flex("<CorporateActions>\n"
                + "<CorporateAction symbol=\"ACME\" isin=\"US00000ACMN2\" description=\"ACME(US00000ACME1) SPLIT 1 FOR 10 (ACME, ACME, US00000ACMN2)\" quantity=\"5\" type=\"RS\" actionID=\"9\" transactionID=\"1\" dateTime=\"20250519;202500\" />\n"
                + "<CorporateAction symbol=\"ACME.OLD\" isin=\"US00000ACME1\" description=\"ACME(US00000ACME1) SPLIT 1 FOR 10 (ACME.OLD, ACME, US00000ACME1)\" quantity=\"-50\" type=\"RS\" actionID=\"9\" transactionID=\"2\" dateTime=\"20250519;202500\" />\n"
                + "</CorporateActions>")).get(0);
        assertEquals(1, r.entries().size());
        CorporateAction a = (CorporateAction) r.entries().get(0);
        assertEquals(CorporateAction.Type.CONVERSION, a.type());
        assertEquals("US00000ACME1", a.instrument().isin());
        assertEquals("US00000ACMN2", a.target().isin());
        assertNum("1", a.newQuantity());
        assertNum("10", a.oldQuantity());
        assertEquals(LocalDate.of(2025, 5, 19), a.date());
    }

    @Test void mergersStayUnsupported() {
        ImportResult r = read(flex("<CorporateActions>\n<CorporateAction symbol=\"X\" isin=\"US0000000001\" description=\"MERGED\" quantity=\"-5\" type=\"TC\" actionID=\"1\" transactionID=\"1\" dateTime=\"20250519\" />\n</CorporateActions>")).get(0);
        assertEquals(CorporateAction.Type.UNSUPPORTED, ((CorporateAction) r.entries().get(0)).type());
    }

    @Test void transfersKeepTheirDirectionAndHaveNoCost() {
        ImportResult r = read(flex("<Transfers>\n<Transfer assetCategory=\"STK\" symbol=\"AAPL\" isin=\"US0378331005\" direction=\"IN\" quantity=\"3\" date=\"20250301\" transactionID=\"5\" />\n</Transfers>")).get(0);
        SecurityTransfer t = (SecurityTransfer) r.entries().get(0);
        assertEquals(SecurityTransfer.Direction.IN, t.direction());
        assertNull(t.costBasisPerUnit());
    }

    @Test void orderRowsWithoutExecutionsAreAnError() {
        ImportResult r = read(flex("<Trades>\n<Trade assetCategory=\"STK\" symbol=\"A\" transactionID=\"1\" levelOfDetail=\"ORDER\" />\n</Trades>")).get(0);
        assertEquals(List.of("NEEDS_EXECUTIONS"), codes(r));
    }

    @Test void anOtherDateFormatIsRefused() {
        ImportResult r = read(flex(SELL.replace("tradeDate=\"20250210\"", "tradeDate=\"02/10/2025\""))).get(0);
        assertTrue(codes(r).contains("BAD_ROW"), codes(r).toString());
    }

    @Test void documentTypeDeclarationsAreRefused() {
        var source = StatementSource.ofText("x.xml", "<?xml version=\"1.0\"?><!DOCTYPE FlexQueryResponse [<!ENTITY e SYSTEM \"file:///etc/passwd\">]>"
                + "<FlexQueryResponse>&e;</FlexQueryResponse>");
        ImportResult r = adapter.read(source);
        assertEquals(List.of("UNREADABLE_FILE"), codes(r));
    }

    @Test void severalRecordsOnOneLineAreAllCounted() {
        ImportResult r = read(flex(SELL.replace("\n", ""))).get(0);
        assertEquals(3, r.stats().rowsRead());
    }
}
