package si.opendavki.broker.traderepublic;

import java.util.List;
import si.opendavki.broker.AdapterContext;
import si.opendavki.broker.BrokerAdapter;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.StatementSource;

/** Trade Republic's "Transaction export" CSV, both header revisions. See docs/traderepublic.md. */
public final class TradeRepublicAdapter implements BrokerAdapter {
    @Override public String id() { return "traderepublic"; }

    @Override public String displayName() { return "Trade Republic (transaction export CSV)"; }

    @Override public boolean accepts(StatementSource source) {
        String header = source.text().lines().findFirst().orElse("").replace("\"", "").replace(';', ',');
        return header.startsWith("datetime,date,account_type,category,type,asset_class,name,symbol,shares,price,amount,fee,tax,currency");
    }

    @Override public ImportResult read(StatementSource source) {
        return readAll(List.of(source), AdapterContext.defaults()).get(0);
    }

    /** Rows are dated by the export's own {@code date} column (Central European time), so the context's zone is not applied. */
    @Override public List<ImportResult> readAll(List<StatementSource> sources, AdapterContext context) {
        return new TradeRepublicImport().run(sources);
    }
}
