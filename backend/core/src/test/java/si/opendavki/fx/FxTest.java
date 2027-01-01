package si.opendavki.fx;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FxTest {
    private static final Path ECB_FILE = Path.of("src/test/resources/fx/ecb-sample.xml");
    private static final LocalDate MAR1 = LocalDate.parse("2024-03-01"), SAT = LocalDate.parse("2024-03-02");

    /** Tests must never read or write the user's real rate cache, so an unset cache dir gets a throw-away one. */
    private static FxConfig cfg(Map<String, String> env) {
        if (env.containsKey("OPENDAVKI_FX_CACHE_DIR")) return FxConfig.from(env);
        try {
            var withCache = new java.util.HashMap<>(env);
            withCache.put("OPENDAVKI_FX_CACHE_DIR", Files.createTempDirectory("odv-fx-test").toString());
            return FxConfig.from(withCache);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @Test void defaultSourceIsBankaSlovenijeWithDocumentedDefaults() {
        FxConfig c = FxConfig.defaults();
        assertEquals(FxSource.BSI, c.source());
        assertEquals(FxConfig.MissingDayPolicy.PREVIOUS, c.missingDay());
        assertEquals(7, c.maxLookbackDays());
        assertEquals(FxConfig.DEFAULT_ECB_URL, c.ecbUrl());
        assertEquals(FxConfig.DEFAULT_BSI_URL, c.bsiUrl());
    }

    @Test void configRejectsUnknownValues() {
        assertThrows(IllegalArgumentException.class, () -> cfg(Map.of("OPENDAVKI_FX_SOURCE", "XE")));
        assertThrows(IllegalArgumentException.class, () -> cfg(Map.of("OPENDAVKI_FX_MISSING_DAY", "GUESS")));
        assertThrows(IllegalArgumentException.class, () -> cfg(Map.of("OPENDAVKI_FX_MAX_LOOKBACK_DAYS", "-1")));
    }

    @Test void dotEnvFileOverridesDefaultsAndRealEnvironmentWins(@TempDir Path dir) throws IOException {
        Path env = dir.resolve(".env");
        Files.writeString(env, "# comment\nexport OPENDAVKI_FX_SOURCE=file\nOPENDAVKI_FX_FILE=\"/x/rates.csv\"  \nOPENDAVKI_FX_MAX_LOOKBACK_DAYS=3 # days\n");
        var m = DotEnv.read(env);
        FxConfig c = FxConfig.from(m);
        assertEquals(FxSource.FILE, c.source());
        assertEquals(Path.of("/x/rates.csv"), c.file());
        assertEquals(3, c.maxLookbackDays());
        assertTrue(DotEnv.read(dir.resolve("missing")).isEmpty());
    }

    @Test void ecbXmlIsParsedExactlyAndConvertedToEur() throws Exception {
        FxService s = new FxService(cfg(Map.of()), uri -> Files.readAllBytes(ECB_FILE));
        Rate r = s.rate("USD", MAR1);
        assertEquals(0, new BigDecimal("1.0834").compareTo(r.unitsPerEur()));
        assertFalse(r.isFallback());
        assertEquals(new BigDecimal("92.302012183866"), r.toEur(new BigDecimal("100")));
        assertEquals(FxSource.BSI, r.source());
    }

    @Test void eurNeedsNoRate() {
        Rate r = new FxService(cfg(Map.of()), uri -> { throw new IOException("offline"); }).rate("EUR", MAR1);
        assertEquals(0, BigDecimal.ONE.compareTo(r.unitsPerEur()));
    }

    @Test void weekendUsesPreviousPublishedRateAndSaysSo() throws Exception {
        FxService s = new FxService(cfg(Map.of()), uri -> Files.readAllBytes(ECB_FILE));
        Rate r = s.rate("USD", SAT);
        assertTrue(r.isFallback());
        assertEquals(MAR1, r.rateDate());
        assertEquals(SAT, r.requestedDate());
    }

    @Test void failPolicyAndLookbackLimitRefuseToGuess() {
        var failing = new FxService(cfg(Map.of("OPENDAVKI_FX_MISSING_DAY", "FAIL")), uri -> Files.readAllBytes(ECB_FILE));
        assertThrows(RateUnavailableException.class, () -> failing.rate("USD", SAT));
        var shortLookback = new FxService(cfg(Map.of("OPENDAVKI_FX_MAX_LOOKBACK_DAYS", "0")), uri -> Files.readAllBytes(ECB_FILE));
        assertThrows(RateUnavailableException.class, () -> shortLookback.rate("USD", SAT));
        var unknownCurrency = new FxService(cfg(Map.of()), uri -> Files.readAllBytes(ECB_FILE));
        assertThrows(RateUnavailableException.class, () -> unknownCurrency.rate("JPY", MAR1));
    }

    @Test void csvFileSourceWorksOffline() {
        FxService s = new FxService(cfg(Map.of("OPENDAVKI_FX_SOURCE", "FILE", "OPENDAVKI_FX_FILE", "src/test/resources/fx/rates.csv")),
                uri -> { throw new IOException("must not download"); });
        assertEquals(0, new BigDecimal("1.0849").compareTo(s.rate("USD", LocalDate.parse("2024-03-04")).unitsPerEur()));
        assertEquals(FxSource.FILE, s.rate("USD", MAR1).source());
    }

    @Test void fileSourceWithoutFileExplainsItself() {
        assertTrue(assertThrows(RateUnavailableException.class,
                () -> new FxService(cfg(Map.of("OPENDAVKI_FX_SOURCE", "FILE"))).rate("USD", MAR1)).getMessage().contains("OPENDAVKI_FX_FILE"));
    }

    /** The layout of Banka Slovenije's dtecbs-l.xml; rates are units per EUR. */
    @Test void bankaSlovenijeXmlIsParsed() throws IOException {
        byte[] xml = ("<?xml version=\"1.0\"?><DtecBS xmlns=\"http://www.bsi.si\">"
                + "<tecajnica datum=\"2024-03-01\"><tecaj oznaka=\"USD\" sifra=\"840\">1.0834</tecaj>"
                + "<tecaj oznaka=\"GBP\" sifra=\"826\">0.85570</tecaj></tecajnica></DtecBS>").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        RateTable t = RateTable.parse(xml);
        assertEquals(new BigDecimal("1.0834"), t.exact("USD", MAR1).orElseThrow());
        assertEquals(new BigDecimal("0.85570"), t.exact("GBP", MAR1).orElseThrow());
        assertEquals(1, t.days());
    }

    @Test void bsiSourceReadsConfiguredUrlInEcbOrCsvLayout() {
        var xml = new FxService(cfg(Map.of("OPENDAVKI_FX_SOURCE", "BSI", "OPENDAVKI_FX_BSI_URL", "https://example.invalid/x")),
                uri -> Files.readAllBytes(ECB_FILE));
        assertEquals(FxSource.BSI, xml.rate("GBP", MAR1).source());
        var csv = new FxService(cfg(Map.of("OPENDAVKI_FX_SOURCE", "BSI", "OPENDAVKI_FX_BSI_URL", "https://example.invalid/x", "OPENDAVKI_FX_CACHE_DIR", "target/fx-test-csv")),
                uri -> Files.readAllBytes(Path.of("src/test/resources/fx/rates.csv")));
        assertEquals(0, new BigDecimal("1.0834").compareTo(csv.rate("USD", MAR1).unitsPerEur()));
    }

    @Test void downloadsAreCachedAndStaleCacheSurvivesOutage(@TempDir Path dir) throws Exception {
        FxConfig c = cfg(Map.of("OPENDAVKI_FX_CACHE_DIR", dir.toString()));
        AtomicInteger downloads = new AtomicInteger();
        new FxService(c, uri -> { downloads.incrementAndGet(); return Files.readAllBytes(ECB_FILE); }).rate("USD", MAR1);
        new FxService(c, uri -> { downloads.incrementAndGet(); return Files.readAllBytes(ECB_FILE); }).rate("USD", MAR1);
        assertEquals(1, downloads.get(), "second service must use the cache");
        // date newer than the cache forces a refresh attempt; the outage falls back to the cache and then fails by lookback
        FxService offline = new FxService(c, uri -> { throw new IOException("offline"); });
        assertThrows(RateUnavailableException.class, () -> offline.rate("USD", LocalDate.parse("2024-06-01")));
        assertEquals(MAR1, offline.rate("USD", SAT).rateDate());
    }

    @Test void aFreshCacheThatStopsBeforeTheNeededDateIsRefreshed(@TempDir Path dir) throws Exception {
        // regression: a just-written sample file ending 2024-03-04 hid every 2026 rate for 12 hours
        Files.copy(ECB_FILE, dir.resolve("ecb-hist.xml"));
        String newer = "date,currency,rate\n2026-01-16,USD,1.1600\n";
        AtomicInteger downloads = new AtomicInteger();
        FxService fx = new FxService(cfg(Map.of("OPENDAVKI_FX_CACHE_DIR", dir.toString())),
                uri -> { downloads.incrementAndGet(); return newer.getBytes(java.nio.charset.StandardCharsets.UTF_8); });
        assertEquals(new BigDecimal("1.1600"), fx.rate("USD", LocalDate.parse("2026-01-16")).unitsPerEur());
        assertEquals(1, downloads.get());
    }

    @Test void downloadFailureWithoutCacheIsReportedAndCorruptDataIsNeverCached(@TempDir Path dir) {
        FxConfig c = cfg(Map.of("OPENDAVKI_FX_CACHE_DIR", dir.toString()));
        assertThrows(RateUnavailableException.class, () -> new FxService(c, uri -> { throw new IOException("offline"); }).rate("USD", MAR1));
        assertThrows(RateUnavailableException.class, () -> new FxService(c, uri -> "<html>captcha</html>".getBytes()).rate("USD", MAR1));
        assertFalse(Files.exists(dir.resolve("ecb-hist.xml")));
    }

    @Test void unreachableSourceIsTriedOncePerService(@TempDir Path dir) {
        AtomicInteger attempts = new AtomicInteger();
        FxService s = new FxService(cfg(Map.of("OPENDAVKI_FX_CACHE_DIR", dir.toString())), uri -> { attempts.incrementAndGet(); throw new IOException("offline"); });
        for (int i = 0; i < 5; i++) assertThrows(RateUnavailableException.class, () -> s.rate("USD", MAR1));
        assertEquals(1, attempts.get());
    }

    @Test void conflictingDuplicateRatesAreRejected() {
        assertThrows(IOException.class, () -> RateTable.parseCsv("date,currency,rate\n2024-03-01,USD,1.08\n2024-03-01,USD,1.09\n"));
        assertThrows(IOException.class, () -> RateTable.parseCsv("a,b,c\n"));
        assertThrows(IOException.class, () -> RateTable.parseCsv("date,currency,rate\n2024-03-01,USD,0\n"));
    }

    /** 1.10 -> 1.40 is +27.27 %: over the 25 % threshold. 1.10 -> 1.20 is +9.09 %: normal. */
    @Test void aJumpInTheRateFileIsFlaggedOnTheRateThatUsesIt() throws Exception {
        String csv = "date,currency,rate\n2024-03-01,USD,1.10\n2024-03-04,USD,1.40\n2024-03-05,USD,1.50\n2024-03-06,USD,1.65\n";
        FxService s = new FxService(cfg(Map.of("OPENDAVKI_FX_SOURCE", "FILE", "OPENDAVKI_FX_FILE", writeTemp(csv).toString())));
        assertNull(s.rate("USD", MAR1).warning());                                         // first rate: nothing to compare with
        String warning = s.rate("USD", LocalDate.parse("2024-03-04")).warning();
        assertNotNull(warning);
        assertTrue(warning.contains("27.3 %"), warning);                                   // 1.40 / 1.10 - 1 = 0.272727
        assertNull(s.rate("USD", LocalDate.parse("2024-03-05")).warning());                // +7.14 %
        assertNull(s.rate("USD", LocalDate.parse("2024-03-06")).warning());                // +10 %
        assertNotNull(s.rate("USD", LocalDate.parse("2024-03-04")).toEur(BigDecimal.TEN));  // the conversion itself is unchanged
    }

    private static Path writeTemp(String content) throws IOException {
        Path f = Files.createTempFile("rates", ".csv");
        f.toFile().deleteOnExit();
        Files.writeString(f, content);
        return f;
    }
}
