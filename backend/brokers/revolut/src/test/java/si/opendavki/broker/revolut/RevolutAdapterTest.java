package si.opendavki.broker.revolut;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import si.opendavki.broker.AdapterContext;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.StatementSource;
import si.opendavki.ledger.*;

/** Synthetic rows following the export shapes in docs/revolut.md; expected values are computed by hand. */
class RevolutAdapterTest {
    private static final String HEAD = "Date,Ticker,Type,Quantity,Price per share,Total Amount,Currency,FX Rate\n";
    private static final String PNL = "Income from Sells\n"
            + "Date acquired,Date sold,Symbol,Security name,ISIN,Country,Quantity,Cost basis,Gross proceeds,Gross PnL,Currency\n"
            + "2025-01-10,2025-06-20,AAPL,Apple,US0378331005,US,1,185.67,208.33,22.66,USD\n"
            + "\n"
            + "Other income & fees\n"
            + "Date,Symbol,Security name,ISIN,Country,Gross amount,Withholding tax,Net Amount,Currency\n";
    private final RevolutAdapter adapter = new RevolutAdapter();

    private List<ImportResult> read(String... files) {
        List<StatementSource> sources = new java.util.ArrayList<>();
        for (int i = 0; i < files.length; i++) sources.add(StatementSource.ofText("f" + i + ".csv", files[i]));
        sources.forEach(s -> assertTrue(adapter.accepts(s), s.name()));
        return adapter.readAll(sources, AdapterContext.defaults());
    }

    private static List<String> codes(ImportResult r) {
        return r.diagnostics().stream().filter(d -> d.severity() != Diagnostic.Severity.INFO).map(Diagnostic::code).toList();
    }

    private static void assertNum(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), "expected " + expected + " but was " + actual.toPlainString());
    }

    @Test void tradesTakeTheIsinFromTheProfitAndLossStatement() {
        var r = read(HEAD + "2025-01-10T10:00:00.123456Z,AAPL,BUY - MARKET,2,\"$1,000.50\",\"$2,002.00\",USD,1.05\n"
                + "2025-06-20T10:00:00Z,AAPL,SELL - LIMIT,1,USD 1100,USD 1099.98,USD,1.10\n", PNL);
        Trade buy = (Trade) r.get(0).entries().get(0), sell = (Trade) r.get(0).entries().get(1);
        assertEquals("US0378331005", buy.instrument().isin());
        assertNum("1000.50", buy.price());
        assertNum("1.00", buy.fee());      // 2002.00 - 2 x 1000.50
        assertNum("0.02", sell.fee());     // 1100 - 1099.98, above the rounding tolerance of 0.015
        assertEquals(LocalDate.of(2025, 6, 20), sell.date());
        assertEquals(List.of(), codes(r.get(0)));
    }

    @Test void aRoundingDifferenceIsNotAFee() {
        var r = read(HEAD + "2025-01-10T10:00:00Z,AAPL,BUY - MARKET,0.01234567,USD 515.00,USD 6.36,USD,1.05\n");
        assertNum("0", ((Trade) r.get(0).entries().get(0)).fee()); // 0.01234567 x 515 = 6.358
    }

    @Test void aTotalBelowTheValueOfABuyIsRefused() {
        var r = read(HEAD + "2025-01-10T10:00:00Z,AAPL,BUY - MARKET,10,USD 100,USD 900,USD,1.05\n");
        assertEquals(List.of("AMOUNT_MISMATCH"), codes(r.get(0)));
        assertTrue(r.get(0).entries().isEmpty());
    }

    @Test void dividendGrossAndTaxComeFromTheProfitAndLossStatement() {
        var r = read(HEAD + "2025-06-11T09:19:41Z,AAPL,DIVIDEND,,,USD 0.51,USD,1.14\n"
                + "2025-07-02T20:17:03.017Z,AAPL,DIVIDEND TAX (CORRECTION),,,USD -0.37,USD,1.18\n"
                + "2025-07-02T20:17:03.087Z,AAPL,DIVIDEND TAX (CORRECTION),,,USD 0.37,USD,1.18\n",
                PNL + "2025-06-11,AAPL,Apple,US0378331005,US,0.60,0.09 USD,0.51 USD,USD\n");
        DividendPayment d = (DividendPayment) r.get(1).entries().get(0);
        assertNum("0.60", d.gross());
        assertNum("0.09", d.withholdingTax());
        assertEquals("US", d.sourceCountry());
        assertEquals("f1.csv", d.source().file());
        assertTrue(r.get(0).entries().isEmpty());
        assertEquals(List.of(), codes(r.get(0)));
        assertEquals(List.of(), codes(r.get(1)));
    }

    @Test void aDividendWithoutTheProfitAndLossStatementIsAnError() {
        var r = read(HEAD + "2025-06-11T09:19:41Z,AAPL,DIVIDEND,,,USD 0.51,USD,1.14\n");
        assertEquals(List.of("DIVIDEND_NEEDS_PNL"), codes(r.get(0)));
        assertTrue(r.get(0).entries().isEmpty());
    }

    @Test void aDividendWhoseNetDiffersIsNotUsed() {
        var r = read(HEAD + "2025-06-11T09:19:41Z,AAPL,DIVIDEND,,,USD 0.40,USD,1.14\n",
                PNL + "2025-06-11,AAPL,Apple,US0378331005,US,0.60,0.09 USD,0.51 USD,USD\n");
        assertEquals(List.of("DIVIDEND_NOT_RECONCILED"), codes(r.get(0)));
        assertTrue(r.get(1).entries().isEmpty());
        assertEquals(List.of("PNL_DIVIDEND_UNMATCHED"), codes(r.get(1)));
    }

    @Test void splitRowsCarryTheAddedShares() {
        var r = read(HEAD + "2025-01-10T10:00:00Z,ACME,BUY - MARKET,0.75,USD 2400,USD 1800,USD,1.05\n"
                + "2025-08-20T05:13:05Z,ACME,STOCK SPLIT,14.25,,USD 0,USD,1.16\n"
                + "2025-09-01T05:00:00Z,ACME,STOCK SPLIT,-7.5,,USD 0,USD,1.16\n");
        CorporateAction split = (CorporateAction) r.get(0).entries().get(1), reverse = (CorporateAction) r.get(0).entries().get(2);
        assertNum("20", split.newQuantity());   // 0.75 -> 15
        assertNum("1", split.oldQuantity());
        assertNum("1", reverse.newQuantity()); // 15 -> 7.5
        assertNum("2", reverse.oldQuantity());
    }

    @Test void overlappingFilesDoNotCountATradeTwice() {
        String buy = "2025-01-10T10:00:00.123456Z,AAPL,BUY - MARKET,1,USD 100,USD 100,USD,1.05\n";
        var r = read(HEAD + buy + buy, HEAD + buy.replace(".123456Z", ".123Z"));
        assertEquals(2, r.get(0).entries().size()); // two identical fills in one file are two trades
        assertTrue(r.get(1).entries().isEmpty());
    }

    @Test void oldSlashDatesAreReadOnlyWhenTheOrderIsCertain() {
        var ok = read(HEAD + "10/03/2020 17:48:01,AAPL,BUY,1,30.00,30.00,USD,1.1\n25/03/2020 10:00:00,AAPL,SELL,1,31.00,31.00,USD,1.1\n");
        assertEquals(LocalDate.of(2020, 3, 10), ok.get(0).entries().get(0).date());
        var unclear = read(HEAD + "10/03/2020 17:48:01,AAPL,BUY,1,30.00,30.00,USD,1.1\n");
        assertEquals(List.of("BAD_ROW"), codes(unclear.get(0)));
    }

    @Test void cashEntityAndCorporateRowsAreAllAccountedFor() {
        var r = read(HEAD + "2023-08-06T09:15:38Z,MSFT,TRANSFER FROM REVOLUT TRADING LTD TO REVOLUT SECURITIES EUROPE UAB,2.4,,USD 0,USD,1.1\n"
                + "2024-01-01T00:00:00Z,,CASH TOP-UP,,,USD 100,USD,1.1\n"
                + "2024-01-02T00:00:00Z,,CUSTODY FEE REVERSAL,,,USD 1,USD,1.1\n"
                + "2025-11-02T05:27:50Z,OLDCO,MERGER - CASH,,,USD 1409.20,USD,1.15\n"
                + "2025-11-03T05:27:50Z,ACME,RETURN OF CAPITAL,,,USD 3,USD,1.15\n"
                + "2025-11-04T05:27:50Z,ACME,SOMETHING NEW,,,USD 3,USD,1.15\n").get(0);
        assertEquals(6, r.stats().rowsRead());
        assertEquals(CorporateAction.Type.UNSUPPORTED, ((CorporateAction) r.entries().get(0)).type());
        assertEquals(List.of("RETURN_OF_CAPITAL", "UNKNOWN_TYPE"), codes(r));
    }

    @Test void soldSecuritiesWithoutAnIsinSayWhichFileIsNeeded() {
        var r = read(HEAD + "2025-01-10T10:00:00Z,ZZZ,SELL - MARKET,1,USD 100,USD 100,USD,1.05\n").get(0);
        assertNull(((Trade) r.entries().get(0)).instrument().isin());
        assertEquals(List.of("ISIN_NEEDS_PNL"), codes(r));
    }

    @Test void cfdStatementsAreRefused() {
        var r = read("Date,Symbol,Type,Quantity,Price,Total Amount,Margin,Fees,Currency,FX Rate\n"
                + "2025-01-10T10:00:00Z,NVDA:CFD,BUY - MARKET,1,USD 100,USD 100,USD 10,USD 0,USD,1.05\n").get(0);
        assertEquals(List.of("CFD_EXPORT"), codes(r));
    }

    @Test void excelExportsWithSerialDatesAreRead() throws IOException {
        StatementSource source = new StatementSource("a.xlsx", xlsx(new String[][] {
                {"Date", "Ticker", "Type", "Quantity", "Price per share", "Total Amount", "Currency", "FX Rate"},
                {"45667.5", "AAPL", "BUY - MARKET", "2", "100", "200", "USD", "1.05"}}));
        assertTrue(adapter.accepts(source));
        Trade t = (Trade) adapter.read(source).entries().get(0);
        assertEquals(LocalDate.of(2025, 1, 10), t.date()); // serial 45667 = 2025-01-10
        assertNum("2", t.quantity());
    }

    @Test void otherBrokersFilesAreNotAccepted() {
        assertFalse(adapter.accepts(StatementSource.ofText("x.csv", "Action,Time,ISIN\n")));
        assertFalse(adapter.accepts(new StatementSource("x.bin", new byte[] {'P', 'K', 3, 4, 0, 1})));
    }

    private static byte[] xlsx(String[][] rows) throws IOException {
        StringBuilder sheet = new StringBuilder("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>");
        for (int r = 0; r < rows.length; r++) {
            sheet.append("<row r=\"").append(r + 1).append("\">");
            for (int c = 0; c < rows[r].length; c++) {
                sheet.append("<c r=\"").append((char) ('A' + c)).append(r + 1).append("\" t=\"inlineStr\"><is><t>").append(rows[r][c]).append("</t></is></c>");
            }
            sheet.append("</row>");
        }
        sheet.append("</sheetData></worksheet>");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            part(zip, "xl/workbook.xml", "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" "
                    + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"><sheets><sheet name=\"S\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>");
            part(zip, "xl/_rels/workbook.xml.rels", "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    + "<Relationship Id=\"rId1\" Type=\"x\" Target=\"worksheets/sheet1.xml\"/></Relationships>");
            part(zip, "xl/worksheets/sheet1.xml", sheet.toString());
        }
        return bytes.toByteArray();
    }

    private static void part(ZipOutputStream zip, String name, String xml) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(xml.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
