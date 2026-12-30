package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.server.runtime.StatsReading;
import be.elevenways.hohenheim.server.traffic.HohenheimTraffic;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.traffic.common.TrafficGranularity;
import be.elevenways.zenit.traffic.server.TrafficQuery;
import be.elevenways.zenit.traffic.server.TrafficStore;
import be.elevenways.zenit.traffic.server.TrafficTotals;
import com.microsoft.playwright.Page;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Traffic the journeys count into stores of their own and read back, from the stores and from a Traffic chart.
 *
 * AIDEV-NOTE: a helper another test class calls lives on a class like this one, never on a test class: protoblast's
 * ClasspathReload refuses to reload an edited test class that another class file names.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class TrafficFixtures {

    /** How long a count may take to reach the stores. */
    public static final Duration WAIT = Duration.ofSeconds(15);

    private TrafficFixtures() {
    }

    /**
     * Points the data path, and so the stores, at a folder of the test's own and lets them count; the stores count
     * again where they did at the end.
     *
     * AIDEV-NOTE: the stores may be stopped when the test begins: a class earlier in the fork ran a server's stop step
     * (HohenheimTraffic.stop), and nothing counts until a start.
     */
    public static void countUnder(Deque<Runnable> cleanUp, String name) throws Exception {
        String dataPath = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.DATA_PATH);
        cleanUp.push(() -> {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH, dataPath);
            HohenheimTraffic.start();
        });
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH,
            Files.createTempDirectory("hh-traffic-" + name).toString());
        HohenheimTraffic.start();
    }

    /**
     * Has the proxy believe the test's own front, so a request can come from outside: one from this machine itself is
     * our own server's.
     *
     * @return the headers of a request from {@code visitor}, the {@code others} after them
     */
    static String[] from(Deque<Runnable> cleanUp, String visitor, String... others) {
        List<String> keys = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Proxy.TRUSTED_PROXY_KEYS);
        cleanUp.push(() -> Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.TRUSTED_PROXY_KEYS, keys));
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.TRUSTED_PROXY_KEYS, List.of("traffic-front"));
        List<String> headers = new ArrayList<>(List.of("X-Hohenheim-Key: traffic-front", "X-Real-IP: " + visitor));
        headers.addAll(List.of(others));
        return headers.toArray(String[]::new);
    }

    /** Leaves the store's loss marker even if no record of that day survived. */
    static void lost(HohenheimTraffic.Counted store, TrafficGranularity grain, Instant at) throws IOException {
        Path root = Path.of(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.DATA_PATH));
        Path directory = Files.createDirectories(store.directoryUnder(root).resolve(grain.storageKey()));
        Files.createFile(directory.resolve(LocalDate.ofInstant(at, OfficeZone.office()) + ".traffic.corrupt"));
    }

    /** @return the source's totals since the test began, once they hold at least this many requests */
    public static TrafficTotals counted(String source, long requests, Instant began) {
        return Poll.value(source + " counts " + requests, WAIT, () -> {
            TrafficTotals read = totalsOf(HohenheimTraffic.Counted.WEB, source, began);
            return read.requests() >= requests ? read : null;
        });
    }

    /** @return the source's totals of what the store counts, from a minute before the test began to a minute ahead */
    public static TrafficTotals totalsOf(HohenheimTraffic.Counted counted, String source, Instant began) {
        TrafficStore store = Objects.requireNonNull(HohenheimTraffic.store(counted), "the stores count");
        return store.reader().totals(TrafficQuery.of(source, began.minusSeconds(60), Now.instant().plusSeconds(60),
            TrafficGranularity.MINUTE));
    }

    /** @return a reading of cumulative counters at a moment, the stats lane's shape */
    public static StatsReading reading(long at, long rxBytes, long txBytes) {
        return new StatsReading(at, null, 1, 0, 0, rxBytes, txBytes);
    }

    /** @return the names of the points of the series a chart lists first, as its screen reader table lists them */
    public static List<String> pointNames(Page page, String chart) {
        List<String> rows = page.locator(chart + " pl-chart .sr-table th").allTextContents();
        assertThat(rows).as("the chart lists its points").isNotEmpty();
        String first = rows.getFirst().trim();
        String series = first.substring(0, first.indexOf(" - ") + 3);
        List<String> names = new ArrayList<>();
        for (String row : rows) {
            String trimmed = row.trim();
            if (trimmed.startsWith(series)) names.add(trimmed.substring(series.length()));
        }
        return names;
    }
}
