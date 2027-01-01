package si.opendavki.broker.etoro;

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
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.StatementSource;
import si.opendavki.ledger.*;

/** A synthetic workbook following docs/etoro.md; expected values are computed by hand. */
class EtoroAdapterTest {
    private static final String[] CLOSED_HEAD = {"Position ID", "Action", "Long / Short", "Amount", "Units / Contracts", "Open Date",
            "Close Date", "Leverage", "Open Rate", "Close Rate", "Type", "ISIN"};
    private static final String[] ACTIVITY_HEAD = {"Date", "Type", "Details", "Amount", "Units / Contracts", "Position ID", "Asset type"};
    private static final String[] DIVIDEND_HEAD = {"Date of Payment", "Instrument Name", "Net Dividend Received (USD)",
            "Withholding Tax Amount (USD)", "Position ID", "Type", "ISIN"};

    private final EtoroAdapter adapter = new EtoroAdapter();

    private static final String[][] CLOSED = {CLOSED_HEAD,
            {"1", "Buy Apple", "Long", "500", "2.5", "03/02/2025 15:31:07", "14/07/2025 16:02:44", "1", "200", "220", "Stocks", "US0378331005"},
            {"3", "Buy NVIDIA", "Long", "100", "2", "02/06/2025 15:45:00", "09/06/2025 15:45:00", "5", "250", "257.5", "CFD", "US67066G1040"}};
    private static final String[][] ACTIVITY = {ACTIVITY_HEAD,
            {"01/01/2025 10:00:00", "Deposit", "", "1000", "", "", ""},
            {"03/02/2025 15:31:07", "Open Position", "AAPL/USD", "500", "2.5", "1", "Stocks"},
            {"04/03/2025 15:31:07", "Open Position", "AAPL/USD", "210", "1", "2", "Stocks"},
            {"14/07/2025 16:02:44", "Position closed", "AAPL/USD", "550", "2.5", "1", "Stocks"},
            {"15/07/2025 00:00:00", "Interest Payment", "", "1.25", "", "", ""}};
    private static final String[][] DIVIDENDS = {DIVIDEND_HEAD,
            {"15/05/2025", "Apple", "0.51", "0.09", "1", "Stocks", "US0378331005"},
            {"15/05/2025", "Apple", "0.17", "0.03", "2", "Stocks", "US0378331005"}};

    private ImportResult read(String[][] closed, String[][] activity, String[][] dividends) throws IOException {
        StatementSource s = new StatementSource("e.xlsx", workbook(closed, activity, dividends));
        assertTrue(adapter.accepts(s));
        return adapter.read(s);
    }

    private static void assertNum(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), "expected " + expected + " but was " + actual.toPlainString());
    }

    @Test void closedAndStillOpenPositionsAreAllPurchases() throws IOException {
        ImportResult r = read(CLOSED, ACTIVITY, DIVIDENDS);
        List<Trade> trades = r.entries().stream().filter(e -> e instanceof Trade).map(e -> (Trade) e).toList();
        assertEquals(3, trades.size()); // position 1 bought and sold, position 2 still held; the CFD is left out
        assertEquals(LocalDate.of(2025, 7, 14), trades.get(1).date());
        assertNum("220", trades.get(1).price());
        assertEquals(Trade.Side.SELL, trades.get(1).side());
        assertNum("210", trades.get(2).price()); // 210 USD for 1 unit
        assertEquals(9, r.stats().rowsRead());
        assertTrue(r.diagnostics().stream().anyMatch(d -> d.code().equals("DERIVATIVE_POSITION")));
        assertTrue(r.diagnostics().stream().anyMatch(d -> d.code().equals("PRICE_FROM_USD_AMOUNT")));
    }

    @Test void dividendsArePerDayAndGrossIsNetPlusTax() throws IOException {
        ImportResult r = read(CLOSED, ACTIVITY, DIVIDENDS);
        DividendPayment d = (DividendPayment) r.entries().stream().filter(e -> e instanceof DividendPayment).findFirst().orElseThrow();
        assertNum("0.80", d.gross()); // 0.51 + 0.17 + 0.09 + 0.03
        assertNum("0.12", d.withholdingTax());
        assertEquals("US", d.sourceCountry());
    }

    @Test void aSaleWithoutItsOpeningRowInsideThePeriodIsRefused() throws IOException {
        String[][] activity = {ACTIVITY_HEAD, {"01/01/2025 10:00:00", "Deposit", "", "1000", "", "", ""},
                {"14/07/2025 16:02:44", "Position closed", "AAPL/USD", "550", "2.5", "1", "Stocks"}};
        ImportResult r = read(new String[][] {CLOSED_HEAD, CLOSED[1]}, activity, new String[][] {DIVIDEND_HEAD});
        assertTrue(r.entries().isEmpty());
        assertTrue(r.diagnostics().stream().anyMatch(d -> d.code().equals("PARTIAL_CLOSE_UNCLEAR")));
    }

    @Test void otherWorkbooksAreNotAccepted() {
        assertFalse(adapter.accepts(StatementSource.ofText("a.csv", "x")));
    }

    private static byte[] workbook(String[][]... sheets) throws IOException {
        String[] names = {"Closed Positions", "Account Activity", "Dividends"};
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            StringBuilder book = new StringBuilder("<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" "
                    + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"><sheets>");
            StringBuilder rels = new StringBuilder("<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">");
            for (int s = 0; s < sheets.length; s++) {
                book.append("<sheet name=\"").append(names[s]).append("\" sheetId=\"").append(s + 1).append("\" r:id=\"rId").append(s + 1).append("\"/>");
                rels.append("<Relationship Id=\"rId").append(s + 1).append("\" Type=\"x\" Target=\"worksheets/sheet").append(s + 1).append(".xml\"/>");
                StringBuilder sheet = new StringBuilder("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>");
                for (int r = 0; r < sheets[s].length; r++) {
                    sheet.append("<row r=\"").append(r + 1).append("\">");
                    for (int c = 0; c < sheets[s][r].length; c++) {
                        sheet.append("<c r=\"").append((char) ('A' + c)).append(r + 1).append("\" t=\"inlineStr\"><is><t>")
                                .append(sheets[s][r][c]).append("</t></is></c>");
                    }
                    sheet.append("</row>");
                }
                part(zip, "xl/worksheets/sheet" + (s + 1) + ".xml", sheet.append("</sheetData></worksheet>").toString());
            }
            part(zip, "xl/workbook.xml", book.append("</sheets></workbook>").toString());
            part(zip, "xl/_rels/workbook.xml.rels", rels.append("</Relationships>").toString());
        }
        return bytes.toByteArray();
    }

    private static void part(ZipOutputStream zip, String name, String xml) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(xml.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
