package si.opendavki.broker;

/**
 * A broker statement importer. Implementations live in their own module, are registered through
 * {@code META-INF/services/si.opendavki.broker.BrokerAdapter}, and depend only on core: contributors add a platform
 * without touching the tax engine.
 *
 * <p>Contract: never discard a row silently (see {@link ImportResult.Builder}), never guess missing tax-relevant data,
 * and give every entry a {@link si.opendavki.ledger.SourceRef} to the original line.
 */
public interface BrokerAdapter {
    /** Stable lowercase identifier, e.g. {@code ibkr}. */
    String id();

    String displayName();

    /** Cheap sniff of the file (header/columns) so the CLI can pick an adapter. Must not throw. */
    boolean accepts(StatementSource source);

    ImportResult read(StatementSource source);

    /**
     * Whether one file covers a period of time, so that a long hole between two files suggests a forgotten export. False
     * for brokers that issue one document per order.
     */
    default boolean filesCoverPeriods() {
        return true;
    }

    /** Like {@link #read(StatementSource)} with run settings; adapters that need none inherit this. */
    default ImportResult read(StatementSource source, AdapterContext context) {
        return read(source);
    }

    /**
     * Reads all of one import's files for this adapter, one result per source in the same order. Adapters whose broker
     * splits one history over several kinds of file (trades in one, identifiers or tax in another) override this to join
     * them; the others read each file on its own.
     */
    default java.util.List<ImportResult> readAll(java.util.List<StatementSource> sources, AdapterContext context) {
        return sources.stream().map(s -> read(s, context)).toList();
    }
}
