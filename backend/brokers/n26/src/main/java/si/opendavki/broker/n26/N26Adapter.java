package si.opendavki.broker.n26;

import java.io.IOException;
import si.opendavki.broker.BrokerAdapter;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.PdfText;
import si.opendavki.broker.StatementSource;

/**
 * N26 Stocks and ETFs: one PDF settlement per order, issued by Upvest Securities, in German or English. One file is one
 * row; a document that is not a buy or sell settlement of the known layout fails as a whole. See docs/n26.md.
 */
public final class N26Adapter implements BrokerAdapter {
    @Override public String id() { return "n26"; }

    @Override public String displayName() { return "N26 Stocks and ETFs (order settlement PDF)"; }

    @Override public boolean filesCoverPeriods() { return false; }

    @Override public boolean accepts(StatementSource source) {
        if (!PdfText.isPdf(source.content())) return false;
        try {
            String text = String.join("\n", PdfText.pages(source.content()));
            // a scanned document is claimed too, so that the user is told why it cannot be read
            return text.isBlank() || (text.contains("Upvest Securities")
                    && (text.contains("Wertpapierabrechnung") || text.contains("Securities settlement")));
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    @Override public ImportResult read(StatementSource source) {
        ImportResult.Builder out = ImportResult.builder(source, id());
        try {
            String text = String.join("\n", PdfText.pages(source.content()));
            if (text.isBlank()) {
                out.failed(1, "IMAGE_ONLY_PDF", "This PDF holds no text (a scan or a photo); download the original document from N26");
            } else {
                Settlement.read(text, out);
            }
        } catch (IOException e) {
            out.failed(1, "UNREADABLE_FILE", "Cannot read the PDF: " + e.getMessage());
        }
        return out.build(1);
    }
}
