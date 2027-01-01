package si.opendavki.broker.n26;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.StatementSource;
import si.opendavki.ledger.*;

/** Synthetic settlements drawn as real PDFs, following the layout in docs/n26.md. */
class N26AdapterTest {
    private final N26Adapter adapter = new N26Adapter();

    private static final String GERMAN = """
            Wertpapierabrechnung
            Verkauf
            Abrechnungsnummer
            Max Muster 1a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d
            Wir haben für Sie verkauft Berlin, 07.05.2026
            Wertpapier ISIN
            VERIZON COMM. INC. DL-,10 US92343V1044
            Nominal/Anzahl Kurs Kurswert
            30,00000 Stück 40,31 EUR 1.209,15 EUR
            Handel
            Handelsdatum, Uhrzeit: 07.05.2026 09:02:34
            Abrechnung
            Kurswert: 1.209,15 EUR
            Kapitalertragssteuer: 3,83 EUR
            Solidaritätszuschlag: 0,21 EUR
            Kirchensteuer: 0,00 EUR
            Valuta Betrag zu Ihren Gunsten
            11.05.2026 1.205,11 EUR
            Upvest Securities GmbH
            """;
    private static final String ENGLISH_BUY = """
            Securities settlement
            Buy order
            Statement number
            Max Muster 00000000-0000-4000-8000-000000000002
            We have bought for you Berlin, 02.02.2026
            Security ISIN
            XTR.II EUR OV.RATE SW. 1C LU0290358497
            Nominal value / Quantity Price Market value
            2.60301 unit(s) 148.31 EUR 386.05 EUR
            Trade
            Trading date, time: 02.02.2026 15:05:46
            Settlement
            Market value: 386.05 EUR
            Third party fee: 1.00 EUR
            Value date Amount debited
            04.02.2026 387.05 EUR
            Upvest Securities GmbH
            """;

    private static byte[] pdf(String text) throws IOException {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(doc, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 10);
                content.newLineAtOffset(40, 750);
                for (String line : text.split("\n")) {
                    content.showText(line);
                    content.newLineAtOffset(0, -14);
                }
                content.endText();
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        }
    }

    private ImportResult read(String text) throws IOException {
        StatementSource s = new StatementSource("n26.pdf", pdf(text));
        assertTrue(adapter.accepts(s));
        return adapter.read(s);
    }

    private static List<String> codes(ImportResult r) {
        return r.diagnostics().stream().filter(d -> d.severity() != Diagnostic.Severity.INFO).map(Diagnostic::code).toList();
    }

    private static void assertNum(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), "expected " + expected + " but was " + actual.toPlainString());
    }

    @Test void eachFileIsOneOrderSoGapsBetweenFilesMeanNothing() {
        assertFalse(new N26Adapter().filesCoverPeriods());
    }

    @Test void aGermanSaleIsRead() throws IOException {
        ImportResult r = read(GERMAN);
        Trade t = (Trade) r.entries().get(0);
        assertEquals(Trade.Side.SELL, t.side());
        assertEquals(LocalDate.of(2026, 5, 7), t.date());
        assertEquals("US92343V1044", t.instrument().isin());
        assertEquals("VERIZON COMM. INC. DL-,10", t.instrument().name());
        assertNum("30", t.quantity());
        assertNum("40.31", t.price());
        assertNum("0", t.fee()); // 1209.15 - 3.83 - 0.21 = 1205.11
        assertEquals("1a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d", t.id());
        assertEquals(List.of("TAX_ON_TRADE"), codes(r));
    }

    @Test void anEnglishPurchaseWithAFeeIsRead() throws IOException {
        Trade t = (Trade) read(ENGLISH_BUY).entries().get(0);
        assertEquals(Trade.Side.BUY, t.side());
        assertNum("2.60301", t.quantity());
        assertNum("1", t.fee());
    }

    @Test void aDocumentThatDoesNotAddUpIsRefused() throws IOException {
        assertEquals(List.of("AMOUNT_MISMATCH"), codes(read(GERMAN.replace("1.205,11", "1.200,00"))));
        assertEquals(List.of("AMOUNT_MISMATCH"), codes(read(GERMAN.replace("30,00000 Stück", "3,00000 Stück"))));
    }

    @Test void otherDocumentsAreRefused() throws IOException {
        ImportResult r = read(GERMAN.replace("Verkauf\n", "Dividende\n"));
        assertEquals(List.of("UNSUPPORTED_DOCUMENT"), codes(r));
        assertTrue(r.entries().isEmpty());
    }

    @Test void aScanHasNoTextAndSaysSo() throws IOException {
        try (PDDocument doc = new PDDocument()) {
            doc.addPage(new PDPage());
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            StatementSource s = new StatementSource("scan.pdf", out.toByteArray());
            assertTrue(adapter.accepts(s));
            assertEquals(List.of("IMAGE_ONLY_PDF"), codes(adapter.read(s)));
        }
    }

    @Test void otherPdfsAndBrokenFilesAreNotAccepted() throws IOException {
        assertFalse(adapter.accepts(new StatementSource("a.pdf", pdf("Invoice from somebody else"))));
        assertFalse(adapter.accepts(StatementSource.ofText("b.pdf", "%PDF-nonsense")));
        assertFalse(adapter.accepts(StatementSource.ofText("c.csv", "a,b\n")));
    }
}
