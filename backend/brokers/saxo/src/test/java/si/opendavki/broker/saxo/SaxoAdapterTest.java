package si.opendavki.broker.saxo;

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

/** A synthetic workbook following docs/saxo.md; expected values are computed by hand. */
class SaxoAdapterTest {
    @Test void tradesAreReadFromTheEventTextAndDividendsFail() throws IOException {
        StatementSource s = new StatementSource("s.xlsx", workbook("Transactions", new String[][] {
                {"Client ID", "Trade Date", "Type", "Instrument", "Instrument ISIN", "Instrument currency", "Instrument Symbol", "Event", "Order ID"},
                {"1", "03-Feb-2025", "Trade", "Apple Inc.", "US0378331005", "USD", "AAPL:xnas", "Buy 3 @ 1,190.50 USD", "77"},
                {"1", "05-May-2025", "Cash amount", "Apple Inc.", "US0378331005", "USD", "AAPL:xnas", "Cash dividend", ""}}));
        SaxoAdapter adapter = new SaxoAdapter();
        assertTrue(adapter.accepts(s));
        ImportResult r = adapter.read(s);
        Trade t = (Trade) r.entries().get(0);
        assertEquals(0, new BigDecimal("1190.50").compareTo(t.price()));
        assertEquals("2025-02-03", t.date().toString());
        assertEquals(List.of("DIVIDEND_UNSUPPORTED"), r.diagnostics().stream().map(Diagnostic::code).toList());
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
