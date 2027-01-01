package si.opendavki.broker.ibkr;

import java.nio.charset.StandardCharsets;
import java.util.List;
import si.opendavki.broker.AdapterContext;
import si.opendavki.broker.BrokerAdapter;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.StatementSource;

/**
 * Interactive Brokers <b>Activity Flex Query in XML format</b>. All files of one import are read together, so that a
 * withholding correction in a later year's file can join its dividend. See docs/ibkr.md.
 */
public final class IbkrFlexAdapter implements BrokerAdapter {
    public static final String ID = "ibkr-flex";

    @Override public String id() { return ID; }

    @Override public String displayName() { return "Interactive Brokers (Flex Query XML)"; }

    @Override public boolean accepts(StatementSource source) {
        byte[] c = source.content();
        String start = new String(c, 0, Math.min(c.length, 2000), StandardCharsets.UTF_8);
        return start.contains("<FlexQueryResponse");
    }

    @Override public ImportResult read(StatementSource source) {
        return readAll(List.of(source), AdapterContext.defaults()).get(0);
    }

    /** Dates in Flex files are IBKR's own trade and pay dates, so the context's time zone is not applied. */
    @Override public List<ImportResult> readAll(List<StatementSource> sources, AdapterContext context) {
        return new FlexImport().run(sources);
    }
}
