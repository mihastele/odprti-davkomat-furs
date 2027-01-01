package si.opendavki.broker;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/** A table found inside a sheet that may carry a banner above its header and start in any column. */
public record SheetTable(int headerIndex, List<Row> rows) {

    /** @param line 1-based row number within the sheet */
    public record Row(int line, Map<String, String> cells) {
        /** The cell under the first of these headings that exists (case ignored), trimmed; empty if none does. */
        public String get(String... columns) {
            for (String c : columns) {
                String v = cells.get(c.toLowerCase(Locale.ROOT));
                if (v != null) return v.trim();
            }
            return "";
        }
    }

    /**
     * The table whose header is the first row holding all the {@code required} headings; every later row with a
     * non-blank cell under the header belongs to it.
     */
    public static Optional<SheetTable> find(List<List<String>> sheet, Collection<String> required) {
        if (sheet == null) return Optional.empty();
        for (int h = 0; h < sheet.size(); h++) {
            List<String> header = sheet.get(h).stream().map(c -> c.trim().toLowerCase(Locale.ROOT)).toList();
            if (!required.stream().allMatch(r -> header.contains(r.toLowerCase(Locale.ROOT)))) continue;
            List<Row> rows = new ArrayList<>();
            for (int i = h + 1; i < sheet.size(); i++) {
                Map<String, String> cells = new HashMap<>();
                boolean any = false;
                for (int c = 0; c < header.size() && c < sheet.get(i).size(); c++) {
                    if (header.get(c).isEmpty()) continue;
                    cells.put(header.get(c), sheet.get(i).get(c));
                    any |= !sheet.get(i).get(c).isBlank();
                }
                if (any) rows.add(new Row(i + 1, cells));
            }
            return Optional.of(new SheetTable(h, rows));
        }
        return Optional.empty();
    }
}
