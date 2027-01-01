package si.opendavki.broker.revolut;

import java.util.List;
import si.opendavki.broker.AdapterContext;
import si.opendavki.broker.BrokerAdapter;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.StatementSource;

/** Revolut stocks: account statement plus profit-and-loss statement, CSV or XLSX. See docs/revolut.md. */
public final class RevolutAdapter implements BrokerAdapter {
    @Override public String id() { return "revolut"; }

    @Override public String displayName() { return "Revolut (account and profit-and-loss statements)"; }

    @Override public boolean accepts(StatementSource source) {
        return RevolutSheet.recognises(source);
    }

    @Override public ImportResult read(StatementSource source) {
        return read(source, AdapterContext.defaults());
    }

    @Override public ImportResult read(StatementSource source, AdapterContext context) {
        return readAll(List.of(source), context).get(0);
    }

    @Override public List<ImportResult> readAll(List<StatementSource> sources, AdapterContext context) {
        return new RevolutImport(context).run(sources);
    }
}
