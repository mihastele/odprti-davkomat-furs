package si.opendavki.broker.xtb;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import si.opendavki.broker.BrokerAdapter;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.StatementSource;
import si.opendavki.broker.XlsxSheets;
import si.opendavki.ledger.Diagnostic;

/** XTB's history report workbook: real stock and ETF positions and the cash operations for income. See docs/xtb.md. */
public final class XtbAdapter implements BrokerAdapter {
    @Override public String id() { return "xtb"; }

    @Override public String displayName() { return "XTB (history report XLSX)"; }

    @Override public boolean accepts(StatementSource source) {
        if (!XlsxSheets.isXlsx(source.content())) return false;
        try {
            return XlsxSheets.read(source.content()).keySet().stream().anyMatch(n -> n.startsWith("CLOSED POSITION HISTORY"));
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    @Override public ImportResult read(StatementSource source) {
        ImportResult.Builder out = ImportResult.builder(source, id());
        Map<String, List<List<String>>> sheets;
        try {
            sheets = XlsxSheets.read(source.content());
        } catch (IOException e) {
            out.diagnostic(Diagnostic.error("UNREADABLE_FILE", "Cannot read " + source.name() + ": " + e.getMessage(), out.ref(1)));
            return out.build(0);
        }
        return new XtbImport(out).run(sheets);
    }
}
