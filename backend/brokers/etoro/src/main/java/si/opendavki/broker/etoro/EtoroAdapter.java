package si.opendavki.broker.etoro;

import java.io.IOException;
import si.opendavki.broker.BrokerAdapter;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.StatementSource;
import si.opendavki.broker.XlsxSheets;
import si.opendavki.ledger.Diagnostic;

/** eToro's account statement workbook (English), real shares and ETFs only. See docs/etoro.md. */
public final class EtoroAdapter implements BrokerAdapter {
    @Override public String id() { return "etoro"; }

    @Override public String displayName() { return "eToro (account statement XLSX)"; }

    @Override public boolean accepts(StatementSource source) {
        if (!XlsxSheets.isXlsx(source.content())) return false;
        try {
            var sheets = XlsxSheets.read(source.content());
            return sheets.containsKey("Closed Positions") && sheets.containsKey("Account Activity");
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    @Override public ImportResult read(StatementSource source) {
        ImportResult.Builder out = ImportResult.builder(source, id());
        try {
            return new EtoroImport(out).run(XlsxSheets.read(source.content()));
        } catch (IOException e) {
            out.diagnostic(Diagnostic.error("UNREADABLE_FILE", "Cannot read " + source.name() + ": " + e.getMessage(), out.ref(1)));
            return out.build(0);
        }
    }
}
