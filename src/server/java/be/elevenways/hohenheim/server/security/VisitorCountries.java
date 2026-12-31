package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.hohenheim.server.DataDirectory;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.net.IpRangeSet;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.diagnostic.AtomicFiles;
import be.elevenways.spamservice.client.CountryNetworks;
import be.elevenways.spamservice.client.CountryTable;
import be.elevenways.spamservice.client.SpamserviceClient;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Supplier;

/**
 * THE country of a visitor's address while its request is there: every country's networks, read from the spam service
 * once a day, kept over a restart and held in memory; before they are here, what a look-up of the address said ({@link VisitorFacts}).
 *
 * AIDEV-NOTE: for telling, never for refusing: a rule that refuses a country is {@link CountryGate}'s, which reads its
 * few countries itself and lets known people in. An address no country has, and every
 * address while nothing was read, is answered null.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class VisitorCountries {

    private static final Duration DAILY = Duration.ofDays(1);

    /** Kosovo has networks and no code of the standard's own. */
    private static final String KOSOVO = "XK";

    /** Where a country's networks come from. */
    interface Source {
        @NonNull CountryNetworks read(@NonNull String code) throws IOException;
    }

    public static final VisitorCountries INSTANCE = new VisitorCountries(code -> {
        SpamserviceClient client = SpamserviceConnection.get().client();
        if (client == null) {
            throw new IOException("no spam service is set");
        }
        return client.countries(List.of(code));
    }, () -> DataDirectory.resolve("countries").resolve("every-country.txt"));

    private final Source source;
    private final JobRunner lane = JobRunner.createDaemonSerial("visitor-countries");
    private volatile @Nullable CountryTable table;
    private volatile @Nullable Instant readAt;
    private final Supplier<Path> file;

    VisitorCountries(@NonNull Source source, @NonNull Supplier<Path> file) {
        this.source = source;
        this.file = file;
    }

    /** @return the two-letter code of the country the address is in, null when that is not known */
    public @Nullable String of(@Nullable String ip) {
        CountryTable now = this.table;
        String country = now == null || ip == null ? null : now.countryOf(IpLiterals.parse(ip));
        if (country != null) {
            return country;
        }
        VisitorFacts.Facts known = VisitorFacts.INSTANCE.of(ip);
        return known == null ? null : known.country();
    }

    /** @return whether every country's networks are here, so an address without a country is in none of them */
    public boolean isKnown() {
        return this.table != null;
    }

    /** Reads the countries in the background when they are a day old or not here; one reading after another. */
    public void refresh() {
        if (this.isDue()) {
            this.lane.runAsync(() -> {
                this.readKept();
                if (this.isDue()) {
                    this.read();
                }
            });
        }
    }

    /**
     * Reads what no round could read before the spam service answered: these countries and those of {@link CountryGate}.
     *
     * AIDEV-NOTE: the round of the start (SecuritySweep) runs before the connection stands and the next one is up to
     * an hour away, so the connection asks for it itself, each time it is made.
     */
    public static void serviceAnswers() {
        if (HohenheimRoles.enabled(HohenheimRoles.Role.FIREWALL)) {
            INSTANCE.refresh();
            CountryGate.INSTANCE.readMissing();
        }
    }

    private boolean isDue() {
        Instant last = this.readAt;
        return last == null || !last.plus(DAILY).isAfter(Now.instant());
    }

    /** Takes what was kept before the program last stopped, so its first visitors have a country too. */
    void readKept() {
        Path kept = this.file.get();
        if (this.table != null || !Files.exists(kept)) {
            return;
        }
        try {
            this.table = CountryTable.of(CountryNetworks.parse(Files.readString(kept)).networks());
            this.readAt = Files.getLastModifiedTime(kept).toInstant();
        } catch (IOException | RuntimeException unreadable) {
            Blast.log("VISITOR COUNTRIES: what was kept could not be read -", unreadable.getMessage());
        }
    }

    /** Forgets every country's networks, as before the first reading. */
    void forget() {
        this.table = null;
        this.readAt = null;
    }

    /** Takes a new table only whole and of one edition; the one in use stays when a country cannot be read. */
    void read() {
        TreeSet<String> codes = new TreeSet<>(Arrays.asList(Locale.getISOCountries()));
        codes.add(KOSOVO);
        Map<String, IpRangeSet> networks = new TreeMap<>();
        Instant made = null;
        try {
            for (String code : codes) {
                CountryNetworks one = this.source.read(code);
                if (made != null && !made.equals(one.madeAt())) {
                    throw new IOException("the list was renewed while it was read");
                }
                made = one.madeAt();
                networks.put(code, one.networks().get(code));
            }
            this.table = CountryTable.of(networks);
            this.readAt = Now.instant();
        } catch (IOException | RuntimeException failure) {
            Blast.log("VISITOR COUNTRIES: the networks of every country could not be read -", failure.getMessage(),
                this.table == null ? "- there are none yet" : "- the former ones stay in use");
            return;
        }
        try {
            Files.createDirectories(this.file.get().toAbsolutePath().getParent());
            AtomicFiles.writeString(this.file.get(), new CountryNetworks(made, networks).text());
        } catch (IOException | RuntimeException notKept) {
            Blast.log("VISITOR COUNTRIES: they are in use but could not be kept -", notKept.getMessage());
        }
    }
}
