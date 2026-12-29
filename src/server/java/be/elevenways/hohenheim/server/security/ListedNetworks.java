package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.server.DataDirectory;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.diagnostic.AtomicFiles;
import be.elevenways.zenit.common.net.IpRangeSet;
import be.elevenways.zenit.common.net.IpRanges;
import be.elevenways.zenit.server.net.FetchRequest;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import be.elevenways.zenit.server.net.PinnedFetcher;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * The networks run by criminals that Spamhaus names ({@link DropList}), refused before they try anything: every packet
 * in the kernel, and at the proxy too. They are no bans: no row, no count, no report to another server.
 *
 * AIDEV-NOTE: dropping what comes FROM a listed network also drops the answers to connections this server or an app
 * opens INTO one, which is meant ("every bit of packet"). So a network that holds an address somebody needs is left out
 * whole ({@link #inForceOf}), going by lists that are already here.
 *
 * AIDEV-NOTE: a new edition replaces the one in use only whole ({@link DropList#of}, {@link DropList#requireFollows}),
 * as {@code DeliveryNetworks} does. Unlike that one the program ships no copy: a network changes hands, so an edition
 * nobody confirmed for {@link #LET_GO} is let go, and Spamhaus says nowhere that a program may carry its list along.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ListedNetworks {

    /** From this age on the list in use is said to be old; still in force. */
    public static final Duration OLD = Duration.ofDays(7);

    /** From this age on nothing of a list is in force any more. */
    public static final Duration LET_GO = Duration.ofDays(30);

    private static final Duration DAILY = Duration.ofDays(1);

    /**
     * How long Spamhaus is not asked after a try, whatever became of it, over a restart too.
     *
     * AIDEV-NOTE: their words: "Automated downloads must be at least one hour apart", "should not be downloaded from
     * our website more than once per day", and "Excessive downloads may result in your IP being firewalled".
     */
    private static final Duration TRIED = Duration.ofHours(3);

    /** What Spamhaus answers at one address. */
    interface Source {
        @NonNull String read(@NonNull String url) throws IOException;
    }

    /** What is refused now, and what the list names but is not: each such network and why. */
    private record InForce(@NonNull IpRangeSet ranges, @NonNull List<String> networks,
                           @NonNull Map<String, Microcopy> leftOut) {
        static final InForce NOTHING = new InForce(IpRangeSet.of(List.of()), List.of(), Map.of());
    }

    /**
     * What the kernel stopped.
     *
     * @param since     from when on it is counted
     * @param packets   how many packets, over restarts of this server and of the machine
     * @param readings  what each chain's counters said when it was last read; they begin at nothing with every rule
     */
    public record Stopped(@NonNull Instant since, long packets, @NonNull Map<String, Long> readings) {

        /** AIDEV-NOTE: chain by chain, or the packets of a card that was taken out would be counted a second time. */
        private @NonNull Stopped with(@NonNull Map<String, Long> now) {
            long more = 0;
            Map<String, Long> read = new LinkedHashMap<>(this.readings);
            for (Map.Entry<String, Long> chain : now.entrySet()) {
                long before = Objects.requireNonNullElse(read.put(chain.getKey(), chain.getValue()), 0L);
                more += chain.getValue() >= before ? chain.getValue() - before : chain.getValue();
            }
            return new Stopped(this.since, this.packets + more, read);
        }

        private @NonNull String kept() {
            StringBuilder text = new StringBuilder().append(this.since).append(' ').append(this.packets).append('\n');
            this.readings.forEach((chain, reading) -> text.append(chain).append(' ').append(reading).append('\n'));
            return text.toString();
        }

        private static @NonNull Stopped of(@NonNull String kept) {
            String[] parts = kept.strip().split("\\s+");
            if (parts.length < 2 || parts.length % 2 != 0) {
                throw new IllegalArgumentException("not a count: " + kept.strip());
            }
            Map<String, Long> readings = new LinkedHashMap<>();
            for (int i = 2; i < parts.length; i += 2) {
                readings.put(parts[i], Long.parseLong(parts[i + 1]));
            }
            return new Stopped(Instant.parse(parts[0]), Long.parseLong(parts[1]), readings);
        }
    }

    /**
     * The list as a page shows it.
     *
     * @param publishedAt when Spamhaus made it; {@code takenAt} when this server last had it from there
     * @param networks    how many networks are refused
     * @param leftOut     the networks it names that are not, and why
     * @param kernel      whether this server's firewall drops them, not the websites alone
     * @param stopped     null where the kernel counts nothing: the firewall is off, or was not read yet
     */
    public record State(@NonNull Instant publishedAt, @NonNull Instant takenAt, @NonNull String copyright, int networks,
                        @NonNull Map<String, Microcopy> leftOut, boolean kernel, @Nullable Stopped stopped) {

        public boolean old() {
            return this.takenAt.plus(OLD).isBefore(Now.instant());
        }
    }

    /**
     * The network of the list an address lies in.
     *
     * @param spared why it is let in all the same, null when it is refused
     */
    public record Found(@NonNull String network, @NonNull String record, @Nullable Microcopy spared) {
    }

    /** The download, apart so that whoever only reads a list needs no way out. */
    private static final class Download {

        private static final PinnedFetcher FETCHER = PinnedFetcher.builder(OutboundUrlGuard.PUBLIC_INTERNET)
            .connectTimeout(Duration.ofSeconds(5))
            .deadline(Duration.ofSeconds(15))
            .maxBodyBytes(8 * 1024 * 1024)
            .build();

        private static @NonNull String read(@NonNull String url) throws IOException {
            return new String(FETCHER.fetch(FetchRequest.get(url)).requireSuccess("Reading " + url).body(),
                StandardCharsets.UTF_8);
        }
    }

    public static final ListedNetworks INSTANCE = new ListedNetworks(() -> DataDirectory.resolve("spamhaus-drop"),
        Download::read, BanService.INSTANCE.nft(),
        () -> HohenheimSettings.isOn(HohenheimSettings.Security.SPAMHAUS_DROP_ENABLED)
            && HohenheimSettings.isOn(HohenheimSettings.Security.BANS_ENABLED));

    private final Supplier<Path> folder;
    private final Source source;
    private final NftService nft;
    private final BooleanSupplier on;

    private volatile @Nullable DropList list;
    private volatile InForce inForce = InForce.NOTHING;
    private volatile @Nullable Stopped stopped;

    /** Whether the kernel may hold other networks than {@link #inForce}; guarded by this object's monitor. */
    private boolean kernelBehind = true;

    /** @param folder where the list, the last try and the count are kept, asked at each use */
    ListedNetworks(@NonNull Supplier<Path> folder, @NonNull Source source, @NonNull NftService nft,
                   @NonNull BooleanSupplier on) {
        this.folder = folder;
        this.source = source;
        this.nft = nft;
        this.on = on;
    }

    private @NonNull Path listFile() {
        return this.folder.get().resolve("list.txt");
    }

    private @NonNull Path triedFile() {
        return this.folder.get().resolve("tried.txt");
    }

    private @NonNull Path stoppedFile() {
        return this.folder.get().resolve("stopped.txt");
    }

    // -----------------------------------------------------------------------
    // What is asked of it
    // -----------------------------------------------------------------------

    /** @return whether a listed network has the address; memory only, for every request at the proxy */
    boolean refuses(@NonNull String ip) {
        InForce now = this.inForce;
        return !now.ranges().isEmpty() && this.on.getAsBoolean() && now.ranges().contains(IpLiterals.parse(ip))
            && !ProtectedVisitors.protects(ip);
    }

    /** @return the network of the list the address lies in, null for none or for text that is no address */
    public @Nullable Found find(@Nullable String ip) {
        DropList list = this.on.getAsBoolean() ? this.list : null;
        byte[] address = IpLiterals.parse(ip);
        if (list == null || address == null) {
            return null;
        }
        InForce now = this.inForce;
        Found spared = null;
        for (DropList.Listed listed : list.networks()) {
            if (listed.range().matches(address)) {
                Microcopy why = now.leftOut().get(listed.cidr());
                Found found = new Found(listed.cidr(), listed.record(), why);
                // A network inside one that is left out is refused all the same.
                if (why == null) {
                    return found;
                }
                spared = found;
            }
        }
        return spared;
    }

    /** @return the list in use, null while there is none or it is switched off */
    public @Nullable State state() {
        DropList list = this.on.getAsBoolean() ? this.list : null;
        InForce now = this.inForce;
        return list == null ? null : new State(list.publishedAt(), list.takenAt(), list.copyright(),
            now.networks().size(), now.leftOut(), this.nft.isEnabled(), this.nft.isEnabled() ? this.stopped : null);
    }

    public boolean isOn() {
        return this.on.getAsBoolean();
    }

    // -----------------------------------------------------------------------
    // Keeping it
    // -----------------------------------------------------------------------

    /** Puts the kept list in force, in the background: it resolves names and speaks to the kernel. */
    void boot() {
        BanService.inBackground("listed-networks", this::enforce,
            "DROP LIST: the kept list could not be put in force -");
    }

    /** Puts the list in use in force whatever the kernel holds now, after a switch was turned too. */
    synchronized void enforce() {
        this.readKept();
        this.kernelBehind = true;
        this.reconcile();
    }

    /** Asks Spamhaus where the list is a day old, puts it in force and counts; may take seconds. Never throws. */
    public synchronized void refresh() {
        try {
            if (this.on.getAsBoolean()) {
                this.readKept();
                this.fetchWhenDue();
            }
            this.reconcile();
            this.count();
        } catch (RuntimeException failure) {
            Blast.log("DROP LIST: the round failed -", failure.getMessage());
        }
    }

    /** Takes the kept list and count into use where nothing newer is; asks nobody. */
    private void readKept() {
        DropList now = this.list;
        try {
            DropList kept = Files.exists(this.listFile()) ? DropList.kept(Files.readString(this.listFile())) : null;
            if (kept != null && !isLetGo(kept, Now.instant()) && (now == null || kept.takenAt().isAfter(now.takenAt()))) {
                this.list = kept;
            }
            if (this.stopped == null && Files.exists(this.stoppedFile())) {
                this.stopped = Stopped.of(Files.readString(this.stoppedFile()));
            }
        } catch (IOException | RuntimeException unreadable) {
            Blast.log("DROP LIST: what is kept of it could not be read -", unreadable.getMessage());
        }
    }

    private void fetchWhenDue() {
        Instant now = Now.instant();
        DropList before = this.list;
        if (before != null && before.takenAt().plus(DAILY).isAfter(now) || this.triedLately(now)) {
            return;
        }
        try {
            this.keep(this.triedFile(), now + "\n");
            DropList found = DropList.of(this.source.read(DropList.Family.V4.url),
                this.source.read(DropList.Family.V6.url), now);
            // A list past its time says nothing any more of how many there should be.
            if (before != null && !isLetGo(before, now)) {
                found.requireFollows(before);
            }
            this.list = found;
            this.keep(this.listFile(), found.text());
        } catch (IOException | RuntimeException failure) {
            Blast.log("DROP LIST: Spamhaus's list could not be renewed -", failure.getMessage(), "-",
                before == null ? "there is none yet" : "the one of " + before.takenAt() + " stays in use");
        }
    }

    /** @return whether a try was made within {@link #TRIED}; a moment that cannot be read or is still to come is none */
    private boolean triedLately(@NonNull Instant now) {
        try {
            Instant tried = Files.exists(this.triedFile())
                ? Instant.parse(Files.readString(this.triedFile()).strip()) : null;
            return tried != null && !tried.isAfter(now) && tried.plus(TRIED).isAfter(now);
        } catch (IOException | DateTimeException unreadable) {
            return false;
        }
    }

    private void keep(@NonNull Path file, @NonNull String text) throws IOException {
        Files.createDirectories(file.toAbsolutePath().getParent());
        AtomicFiles.writeString(file, text);
    }

    private static boolean isLetGo(@NonNull DropList list, @NonNull Instant now) {
        return list.takenAt().plus(LET_GO).isBefore(now);
    }

    // -----------------------------------------------------------------------
    // Putting it in force
    // -----------------------------------------------------------------------

    /** Works out again what is refused, after a change of the list or of what is protected, and tells the kernel. */
    synchronized void reconcile() {
        DropList list = this.list;
        if (list != null && isLetGo(list, Now.instant())) {
            Blast.log("DROP LIST: the list of", list.takenAt(), "is let go, a month went by without a newer one");
            this.list = null;
            list = null;
        }
        InForce next = list == null || !this.on.getAsBoolean() ? InForce.NOTHING : inForceOf(list);
        boolean same = next.networks().equals(this.inForce.networks());
        if (!next.leftOut().keySet().equals(this.inForce.leftOut().keySet())) {
            next.leftOut().forEach((network, why) -> Blast.log("DROP LIST:", network, "is not refused -", why.key()));
        }
        this.inForce = next;
        if (!same || this.kernelBehind) {
            this.kernelBehind = !(next.networks().isEmpty() ? this.nft.admitListed()
                : this.nft.dropListed(next.networks()));
        }
    }

    /**
     * The networks to refuse: all but those that hold an address of this installation or of what it needs, a delivery
     * network's server, or an address somebody signed in from. Resolves names where none were within the hour.
     */
    private static @NonNull InForce inForceOf(@NonNull DropList list) {
        Map<Microcopy, IpRangeSet> spared = new LinkedHashMap<>();
        spared.put(HohenheimMicrocopy.BAN.of("listed_spared_own"), rangesOf(ProtectedVisitors.ranges()));
        spared.put(HohenheimMicrocopy.BAN.of("listed_spared_people"), rangesOf(KnownPeople.INSTANCE.addresses()));
        Map<String, Microcopy> leftOut = new LinkedHashMap<>();
        List<IpRanges.Range> refused = new ArrayList<>();
        for (DropList.Listed listed : list.networks()) {
            Microcopy why = AddressUses.NETWORKS.overlaps(listed.range())
                ? HohenheimMicrocopy.BAN.of("listed_spared_delivery") : null;
            for (Map.Entry<Microcopy, IpRangeSet> source : spared.entrySet()) {
                why = why == null && source.getValue().overlaps(listed.range()) ? source.getKey() : why;
            }
            if (why == null) {
                refused.add(listed.range());
            } else {
                leftOut.put(listed.cidr(), why);
            }
        }
        return new InForce(IpRangeSet.of(refused), widest(refused).stream().map(IpLiterals::cidr).toList(), leftOut);
    }

    private static @NonNull IpRangeSet rangesOf(@NonNull Collection<String> entries) {
        List<IpRanges.Range> ranges = new ArrayList<>();
        for (String entry : entries) {
            IpRanges.Range range = IpLiterals.entryRange(entry);
            if (range != null) {
                ranges.add(range);
            }
        }
        return IpRangeSet.of(ranges);
    }

    /** @return the networks that lie in no other one, IPv4 first: the kernel refuses a set of which two overlap */
    private static @NonNull List<IpRanges.Range> widest(@NonNull List<IpRanges.Range> networks) {
        List<IpRanges.Range> sorted = new ArrayList<>(networks);
        sorted.sort(Comparator.comparingInt((IpRanges.Range range) -> range.network().length)
            .thenComparing(IpRanges.Range::network, Arrays::compareUnsigned)
            .thenComparingInt(IpRanges.Range::prefixLength));
        List<IpRanges.Range> apart = new ArrayList<>();
        for (IpRanges.Range range : sorted) {
            if (apart.isEmpty() || !apart.getLast().matches(range.network())) {
                apart.add(range);
            }
        }
        return apart;
    }

    /** Adds what the kernel stopped since the last count; rules that are gone are put back by the same round. */
    private void count() {
        if (!this.nft.isEnabled() || this.inForce.networks().isEmpty()) {
            return;
        }
        Map<String, Long> readings = this.nft.packetsOfListed();
        if (readings == null) {
            // Something else emptied the kernel's tables, or it cannot be read now.
            this.kernelBehind = true;
            this.reconcile();
            return;
        }
        Stopped before = this.stopped;
        Stopped after = before == null ? new Stopped(Now.instant(), 0, readings) : before.with(readings);
        this.stopped = after;
        try {
            this.keep(this.stoppedFile(), after.kept());
        } catch (IOException notKept) {
            Blast.log("DROP LIST: the count of stopped packets could not be kept -", notKept.getMessage());
        }
    }
}
