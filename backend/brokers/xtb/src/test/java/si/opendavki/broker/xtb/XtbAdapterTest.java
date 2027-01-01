package si.opendavki.broker.xtb;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.StatementSource;
import si.opendavki.ledger.*;

/** A synthetic workbook following docs/xtb.md; expected values are computed by hand. */
class XtbAdapterTest {
    private static ImportResult read(String sheet, String[][] rows) throws IOException {
        StatementSource s = new StatementSource("x.xlsx", workbook(sheet, rows));
        XtbAdapter adapter = new XtbAdapter();
        if (sheet.startsWith("CLOSED")) assertTrue(adapter.accepts(s));
        return adapter.read(s);
    }

    private static void assertNum(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), "expected " + expected + " but was " + actual.toPlainString());
    }

    @Test void closedPositionsGiveAPurchaseAndASaleAndCfdsAreLeftOut() throws IOException {
        ImportResult r = read("CLOSED POSITION HISTORY", new String[][] {
                {"XTB report"},
                {"Position", "Symbol", "Type", "Volume", "Open time", "Open price", "Close time", "Close price", "Purchase value", "Margin"},
                {"1", "AAPL.US", "BUY", "3", "03.02.2025 15:31:07", "190.00", "14.07.2025 15:40:55", "217.00", "540.00", "0"},
                {"2", "US500", "BUY", "1", "03.02.2025 15:31:07", "5000", "14.07.2025 15:40:55", "5100", "0", "250"},
                {"3", "VUSA.UK", "BUY", "1", "03.02.2025 15:31:07", "80", "14.07.2025 15:40:55", "90", "95", "0"}});
        assertEquals(2, r.entries().size());
        Trade sell = (Trade) r.entries().get(1);
        assertEquals("USD", sell.currency());
        assertNum("217", sell.price());
        assertNull(sell.instrument().isin());
        assertEquals(List.of("DERIVATIVE_POSITION", "CURRENCY_UNKNOWN"), r.diagnostics().stream().map(Diagnostic::code).toList());
    }

    @Test void dividendsUseTheAccountCurrencyOfTheBanner() throws IOException {
        String[] head = {"ID", "Type", "Time", "Comment", "Symbol", "Amount"};
        String[] dividend = {"1", "DIVIDENT", "15.05.2025 10:02:11", "AAPL.US USD 0.2600/ SHR", "AAPL.US", "0.67"};
        String[] tax = {"2", "Withholding Tax", "15.05.2025 10:02:11", "AAPL.US USD WHT 15%", "AAPL.US", "-0.10"};
        ImportResult r = read("CASH OPERATION HISTORY", new String[][] {{"Currency", "EUR"}, head, dividend, tax});
        DividendPayment d = (DividendPayment) r.entries().get(0);
        assertNum("0.67", d.gross());
        assertNum("0.10", d.withholdingTax());
        assertEquals("EUR", d.currency());
        ImportResult without = read("CASH OPERATION HISTORY", new String[][] {head, dividend, tax});
        assertTrue(without.entries().isEmpty());
        assertEquals(2, without.stats().rowsFailed());
    }

    private static byte[] workbook(String name, String[][] rows) throws IOException {
        StringBuilder sheet = new StringBuilder("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>");
        for (int r = 0; r < rows.length; r++) {
            sheet.append("<row r=\"").append(r + 1).append("\">");
            for (int c = 0; c < rows[r].length; c++) {
                sheet.append("<c r=\"").append((char) ('A' + c)).append(r + 1).append("\" t=\"inlineStr\"><is><t>").append(rows[r][c]).append("</t></is></c>");
            }
            sheet.append("</row>");
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            part(zip, "xl/workbook.xml", "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" "
                    + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"><sheets><sheet name=\"" + name
                    + "\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>");
            part(zip, "xl/_rels/workbook.xml.rels", "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    + "<Relationship Id=\"rId1\" Type=\"x\" Target=\"worksheets/sheet1.xml\"/></Relationships>");
            part(zip, "xl/worksheets/sheet1.xml", sheet.append("</sheetData></worksheet>").toString());
        }
        return bytes.toByteArray();
    }

    private static void part(ZipOutputStream zip, String name, String xml) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(xml.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
