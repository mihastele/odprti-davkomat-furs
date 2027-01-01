package si.opendavki.broker.revolut;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import si.opendavki.broker.Csv;
import si.opendavki.broker.StatementSource;
import si.opendavki.broker.XlsxSheets;

/** One Revolut file (CSV or XLSX) cut into its sections; each data row keeps its line and is looked up by column name. */
record RevolutSheet(List<Line> lines) {
    enum Section { ACCOUNT, SELLS, INCOME, CFD, UNKNOWN }

    record Line(int number, Section section, Map<String, String> cells) {
        String get(String column) { return cells.getOrDefault(column.toLowerCase(Locale.ROOT), "").trim(); }
    }

    private static final String ACCOUNT_HEADER = "date,ticker,type,quantity,price per share,total amount,currency";
    private static final String CFD_HEADER = "date,symbol,type,quantity,price,total amount,margin";

    static RevolutSheet read(StatementSource source) throws IOException {
        List<Csv.Row> rows = new ArrayList<>();
        if (XlsxSheets.isXlsx(source.content())) {
            int offset = 0;
            for (List<List<String>> sheet : XlsxSheets.read(source.content()).values()) {
                for (int i = 0; i < sheet.size(); i++) rows.add(new Csv.Row(offset + i + 1, sheet.get(i)));
                offset += sheet.size();
            }
        } else {
            rows = Csv.parse(source.text(), ',');
        }
        return cut(rows);
    }

    private static RevolutSheet cut(List<Csv.Row> rows) {
        List<Line> lines = new ArrayList<>();
        Section section = Section.UNKNOWN, awaiting = null;
        List<String> header = null;
        for (Csv.Row row : rows) {
            List<String> cells = row.cells();
            if (cells.stream().allMatch(String::isBlank)) continue;
            String joined = String.join(",", cells).toLowerCase(Locale.ROOT);
            String first = cells.get(0).trim().toLowerCase(Locale.ROOT);
            boolean alone = cells.stream().skip(1).allMatch(String::isBlank);
            if (alone && (first.equals("income from sells") || first.equals("other income & fees"))) {
                awaiting = first.equals("income from sells") ? Section.SELLS : Section.INCOME;
                header = null;
            } else if (awaiting != null) {
                section = awaiting;
                header = cells;
                awaiting = null;
            } else if (joined.startsWith(ACCOUNT_HEADER) || joined.startsWith(CFD_HEADER)) {
                section = joined.startsWith(ACCOUNT_HEADER) ? Section.ACCOUNT : Section.CFD;
                header = cells;
            } else {
                Map<String, String> byName = new TreeMap<>();
                for (int i = 0; i < cells.size(); i++) {
                    String name = header != null && i < header.size() ? header.get(i).trim().toLowerCase(Locale.ROOT) : "column " + (i + 1);
                    byName.put(name, cells.get(i));
                }
                lines.add(new Line(row.line(), header == null ? Section.UNKNOWN : section, byName));
            }
        }
        return new RevolutSheet(lines);
    }

    /** True if the file has at least one header this adapter knows. */
    static boolean recognises(StatementSource source) {
        try {
            if (XlsxSheets.isXlsx(source.content())) {
                return XlsxSheets.read(source.content()).values().stream().flatMap(List::stream).anyMatch(r -> isHeader(String.join(",", r)));
            }
            return source.text().lines().anyMatch(RevolutSheet::isHeader);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static boolean isHeader(String line) {
        String l = line.replace("\"", "").toLowerCase(Locale.ROOT);
        return l.startsWith(ACCOUNT_HEADER) || l.startsWith(CFD_HEADER)
                || l.startsWith("date acquired,date sold,symbol,security name,isin")
                || l.startsWith("date,symbol,security name,isin,country,gross amount");
    }
}
