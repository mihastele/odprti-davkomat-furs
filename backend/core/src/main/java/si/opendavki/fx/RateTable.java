package si.opendavki.fx;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;
import javax.xml.XMLConstants;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/** All known rates by date. Parses Banka Slovenije's {@code DtecBS} XML, the ECB {@code Cube} XML or a {@code date,currency,rate} CSV. */
public final class RateTable {
    private final NavigableMap<LocalDate, Map<String, BigDecimal>> byDate = new TreeMap<>();

    public Optional<BigDecimal> exact(String currency, LocalDate date) {
        Map<String, BigDecimal> day = byDate.get(date);
        return day == null ? Optional.empty() : Optional.ofNullable(day.get(currency));
    }

    /** Latest date with a rate for the currency on or before {@code date}, no earlier than {@code earliest}. */
    public Optional<LocalDate> latestOnOrBefore(String currency, LocalDate date, LocalDate earliest) {
        for (LocalDate d : byDate.subMap(earliest, true, date, true).descendingKeySet()) {
            if (byDate.get(d).containsKey(currency)) return Optional.of(d);
        }
        return Optional.empty();
    }

    /**
     * The relative change from the previous rate of this currency if it is larger than {@code threshold} (for example 0.25 =
     * 25 %), else empty. ECB reference rates move by a few percent a day at most, so a big jump is a sign of a broken source file.
     */
    public Optional<BigDecimal> jumpAt(String currency, LocalDate date, BigDecimal threshold) {
        BigDecimal now = byDate.getOrDefault(date, Map.of()).get(currency);
        if (now == null) return Optional.empty();
        for (LocalDate d : byDate.headMap(date, false).descendingKeySet()) {
            BigDecimal before = byDate.get(d).get(currency);
            if (before != null) {
                BigDecimal change = now.divide(before, 6, java.math.RoundingMode.HALF_UP).subtract(BigDecimal.ONE).abs();
                return change.compareTo(threshold) > 0 ? Optional.of(change) : Optional.empty();
            }
        }
        return Optional.empty();
    }

    public Optional<LocalDate> lastDate() {
        return byDate.isEmpty() ? Optional.empty() : Optional.of(byDate.lastKey());
    }

    public int days() { return byDate.size(); }

    private void put(LocalDate d, String currency, BigDecimal rate) {
        if (rate.signum() <= 0) throw new IllegalArgumentException("rate must be > 0 for " + currency + " on " + d);
        BigDecimal old = byDate.computeIfAbsent(d, k -> new HashMap<>()).put(currency, rate);
        if (old != null && old.compareTo(rate) != 0) {
            throw new IllegalArgumentException("conflicting rates for " + currency + " on " + d + ": " + old + " vs " + rate);
        }
    }

    /** Auto-detects XML (starts with '&lt;') versus CSV. */
    public static RateTable parse(byte[] content) throws IOException {
        String head = new String(content, 0, Math.min(content.length, 64), StandardCharsets.UTF_8).stripLeading();
        if (head.startsWith("﻿")) head = head.substring(1).stripLeading();
        return head.startsWith("<") ? parseXml(content) : parseCsv(new String(content, StandardCharsets.UTF_8));
    }

    /**
     * ECB layout {@code <Cube time="2024-03-01"><Cube currency="USD" rate="1.0834"/>} or Banka Slovenije layout
     * {@code <tecajnica datum="2024-03-01"><tecaj oznaka="USD">1.0834</tecaj>}; both are units per EUR.
     */
    public static RateTable parseXml(byte[] xml) throws IOException {
        RateTable t = new RateTable();
        try {
            XMLInputFactory f = XMLInputFactory.newFactory();
            f.setProperty(XMLInputFactory.SUPPORT_DTD, false);
            f.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            XMLStreamReader r = f.createXMLStreamReader(new ByteArrayInputStream(xml));
            LocalDate day = null;
            while (r.hasNext()) {
                if (r.next() != XMLStreamConstants.START_ELEMENT) continue;
                if (r.getLocalName().equals("tecajnica")) {
                    day = LocalDate.parse(r.getAttributeValue(null, "datum"));
                    continue;
                }
                if (r.getLocalName().equals("tecaj")) {
                    if (day == null) throw new IOException("rate element outside a dated tecajnica");
                    t.put(day, r.getAttributeValue(null, "oznaka"), new BigDecimal(r.getElementText().trim()));
                    continue;
                }
                if (!r.getLocalName().equals("Cube")) continue;
                String time = r.getAttributeValue(null, "time");
                String currency = r.getAttributeValue(null, "currency");
                if (time != null) {
                    day = LocalDate.parse(time);
                } else if (currency != null) {
                    if (day == null) throw new IOException("rate element outside a dated Cube");
                    t.put(day, currency, new BigDecimal(r.getAttributeValue(null, "rate")));
                }
            }
        } catch (XMLStreamException | RuntimeException e) {
            throw new IOException("cannot parse rate XML: " + e.getMessage(), e);
        }
        if (t.byDate.isEmpty()) throw new IOException("rate XML contains no rates");
        return t;
    }

    /** CSV with header {@code date,currency,rate}; rate = foreign units per 1 EUR. */
    public static RateTable parseCsv(String text) throws IOException {
        RateTable t = new RateTable();
        String[] lines = text.split("\\R");
        int n = 0;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (n++ == 0) {
                if (!line.toLowerCase(java.util.Locale.ROOT).replace(" ", "").equals("date,currency,rate")) {
                    throw new IOException("rate CSV must start with the header 'date,currency,rate'");
                }
                continue;
            }
            String[] c = line.split(",");
            if (c.length != 3) throw new IOException("line " + (i + 1) + ": expected date,currency,rate");
            try {
                t.put(LocalDate.parse(c[0].trim()), c[1].trim().toUpperCase(java.util.Locale.ROOT), new BigDecimal(c[2].trim()));
            } catch (RuntimeException e) {
                throw new IOException("line " + (i + 1) + ": " + e.getMessage(), e);
            }
        }
        if (t.byDate.isEmpty()) throw new IOException("rate CSV contains no rates");
        return t;
    }
}
