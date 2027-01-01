package si.opendavki.broker.degiro;

import java.util.List;
import java.util.Locale;
import si.opendavki.broker.BrokerAdapter;
import si.opendavki.broker.Csv;
import si.opendavki.broker.ImportResult;
import si.opendavki.broker.StatementSource;
import si.opendavki.ledger.Diagnostic;

/**
 * DEGIRO's two CSV exports: {@code Transactions} (trades) and {@code Account} (dividends and withholding tax). Both are
 * needed for a complete year. See docs/degiro.md.
 */
public final class DegiroAdapter implements BrokerAdapter {
    enum Kind { TRANSACTIONS, ACCOUNT }

    @Override public String id() { return "degiro"; }

    @Override public String displayName() { return "DEGIRO (Transactions and Account CSV)"; }

    @Override public boolean accepts(StatementSource source) {
        return kind(source.text().lines().findFirst().orElse("")) != null;
    }

    /** Which export a header line belongs to, in the languages whose headers are known; null if neither. */
    static Kind kind(String header) {
        String h = header.replace("\"", "").replace(';', ',').toLowerCase(Locale.ROOT);
        if (h.matches("(date,time|datum,tijd|fecha,hora),product[o]?,isin,(reference|beurs|bolsa).*")) return Kind.TRANSACTIONS;
        if (h.matches("(date,time,value date|datum,tijd,valutadatum|fecha,hora,fecha valor|data,hora,data valor),produ[a-z]*,isin,.*")) {
            return Kind.ACCOUNT;
        }
        return null;
    }

    @Override public ImportResult read(StatementSource source) {
        ImportResult.Builder out = ImportResult.builder(source, id());
        String text = source.text();
        String header = text.lines().findFirst().orElse("");
        Kind kind = kind(header);
        List<Csv.Row> rows;
        try {
            if (kind == null) throw new IllegalArgumentException("the header is not a DEGIRO Transactions or Account export");
            rows = Csv.parse(text, header.contains(";") ? ';' : ',');
        } catch (IllegalArgumentException e) {
            out.diagnostic(Diagnostic.error("UNREADABLE_FILE", "Cannot read " + source.name() + ": " + e.getMessage(), out.ref(1)));
            return out.build(0);
        }
        List<Csv.Row> data = rows.subList(1, rows.size());
        if (kind == Kind.TRANSACTIONS) new Transactions(out, rows.get(0).cells()).read(data);
        else new AccountStatement(out, rows.get(0).cells()).read(data);
        return out.build(data.size());
    }
}
