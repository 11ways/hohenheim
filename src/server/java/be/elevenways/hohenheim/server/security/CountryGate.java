package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.security.CountryRules;
import be.elevenways.hohenheim.server.DataDirectory;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.hohenheim.server.traffic.StoppedVisitors;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.diagnostic.AtomicFiles;
import be.elevenways.spamservice.client.CountryNetworks;
import be.elevenways.spamservice.client.SpamserviceClient;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.protoblast.common.net.IpRangeSet;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.common.routing.RouteScope;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.setting.SettingDefinition;
import be.elevenways.zenit.server.microcopy.RegionChoices;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Which countries may open a connection: to SSH only those the operator names, to anything here all but those refused
 * entirely, and at one website all but those it refuses. The networks come from the shared spam service, kept on disk.
 *
 * AIDEV-NOTE: whoever is always let in ({@link #admitted}) is asked first, everywhere: so somebody abroad signs in at
 * the panel, and SSH opens for that address a moment later ({@link KnownPeople}). SSH closes only for a list that is
 * whole and of this season; without one it stays open and says so ({@link State}), as keys and bans still guard it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class CountryGate {

    /** From this age on nothing of an edition is in force; MaxMind makes one twice a week. */
    public static final Duration LET_GO = Duration.ofDays(60);

    private static final int DNS = 53;

    private static final Duration DAILY = Duration.ofDays(1);

    /** Under this many networks a country may halve overnight: a handful says nothing. */
    private static final int FEW = 20;

    /** Where the networks come from: one country asked, one country answered. */
    interface Source {
        @NonNull CountryNetworks read(@NonNull String code) throws IOException;
    }

    /** Why a rule that is set closes nothing. */
    public enum Problem {
        /** Blocking is switched off on this server, bans and countries alike. */
        BLOCKING_OFF,
        /** The firewall is switched off on this server. */
        NO_FIREWALL,
        /** The firewall refused the rules; the next round tries again. */
        NOT_TAKEN,
        /** The networks of a country it names were never read. */
        NO_NETWORKS,
        /** The networks are older than {@link #LET_GO}. */
        TOO_OLD
    }

    /**
     * One rule as a page shows it.
     *
     * @param countries how many it names, 0 for a rule that is not set
     * @param problem   why it closes nothing now, null while it does
     * @param networks  how many networks its countries have
     * @param stopped   what the kernel stopped, null where nothing was counted yet
     */
    public record Standing(int countries, @Nullable Problem problem, int networks, @Nullable StoppedPackets stopped) {
    }

    /**
     * @param madeAt when the edition in use was made, null for none
     * @param kernel whether this server's firewall is on, so not the websites alone refuse a country
     */
    public record State(@Nullable Instant madeAt, boolean kernel, @NonNull Map<CountryRules.Rule, Standing> rules) {
    }

    public static final CountryGate INSTANCE = new CountryGate(() -> DataDirectory.resolve("countries"), code -> {
        SpamserviceClient client = SpamserviceConnection.get().client();
        if (client == null) {
            throw new IOException("no spam service is set");
        }
        return client.countries(List.of(code));
    }, BanService.INSTANCE.nft());

    private final Supplier<Path> folder;
    private final Source source;
    private final NftService nft;
    private final CountryChains chains;

    private volatile @Nullable CountryNetworks edition;
    /** Whether the kernel last refused what it was given, so it may hold something else than this says. */
    private volatile boolean notTaken;
    private volatile IpRangeSet refused = IpRangeSet.of(List.of());
    private final Map<CountryRules.Rule, StoppedPackets> stopped = new ConcurrentHashMap<>();

    /** The countries some website refuses. */
    private final Set<String> forSites = ConcurrentHashMap.newKeySet();

    // Guarded by this object's monitor.
    private @Nullable List<Object> inTheKernel;
    private CountryChains.@Nullable Admitted admittedThere;
    private boolean read;

    CountryGate(@NonNull Supplier<Path> folder, @NonNull Source source, @NonNull NftService nft) {
        this.folder = folder;
        this.source = source;
        this.nft = nft;
        this.chains = new CountryChains(nft);
    }

    /** Answers the settings that name countries, from the boot on. */
    static final CountryRules RULES = new CountryRules() {
        @Override
        public @NonNull List<FieldOption<String>> offered(@NonNull AccessContext reader) {
            return RegionChoices.offered(reader);
        }

        @Override
        public @Nullable Microcopy shutsOut(@NonNull Rule rule, @Nullable List<String> countries) {
            Conduit conduit = RouteScope.currentConduit();
            return INSTANCE.shutsOut(rule, countries == null ? List.of() : countries,
                conduit == null ? null : conduit.getRemoteIp());
        }
    };

    private static @NonNull SettingDefinition<List<String>> settingOf(CountryRules.@NonNull Rule rule) {
        return switch (rule) {
            case SSH -> HohenheimSettings.Security.SSH_COUNTRIES;
            case REFUSED -> HohenheimSettings.Security.REFUSED_COUNTRIES;
        };
    }

    /** @return the countries a rule closes something for, none while blocking is switched off */
    private static @NonNull Set<String> namedBy(CountryRules.@NonNull Rule rule) {
        return HohenheimSettings.isOn(HohenheimSettings.Security.BANS_ENABLED) ? setFor(rule) : Set.of();
    }

    private static @NonNull Set<String> setFor(CountryRules.@NonNull Rule rule) {
        List<String> codes = Zenit.SETTINGS_VALUES.getValue(settingOf(rule));
        return codes == null ? Set.of() : new TreeSet<>(codes);
    }

    private @NonNull Path stoppedFile(CountryRules.@NonNull Rule rule) {
        return this.folder.get().resolve(switch (rule) {
            case SSH -> "stopped-ssh.txt";
            case REFUSED -> "stopped-refused.txt";
        });
    }

    private @NonNull Path listFile() {
        return this.folder.get().resolve("networks.txt");
    }

    // -----------------------------------------------------------------------
    // What is asked of it
    // -----------------------------------------------------------------------

    /** @return the countries whose connections the kernel refuses now, none while their networks are not known */
    public @NonNull Set<String> refusedNow() {
        return this.refused.isEmpty() || this.notTaken || !this.nft.isEnabled() ? Set.of() : Set.copyOf(namedBy(CountryRules.Rule.REFUSED));
    }

    /** @return whether a country refused entirely has the address; memory only, for every request at the proxy */
    boolean refuses(@NonNull String ip) {
        IpRangeSet now = this.refused;
        return !now.isEmpty() && now.contains(IpLiterals.parse(ip)) && !isAdmitted(ip);
    }

    /**
     * @param countries those a website refuses
     * @return whether one of them has the address: by the networks kept here, else by what the spam service said of it
     */
    public boolean refusesAt(@NonNull String ip, @NonNull Set<String> countries) {
        if (countries.isEmpty() || !HohenheimSettings.isOn(HohenheimSettings.Security.BANS_ENABLED)) {
            return false;
        }
        CountryNetworks now = this.usable();
        byte[] address = IpLiterals.parse(ip);
        boolean unread = false;
        for (String code : countries) {
            IpRangeSet networks = now == null ? null : now.networks().get(code);
            unread |= networks == null;
            if (networks != null && networks.contains(address)) {
                return !isAdmitted(ip);
            }
        }
        VisitorFacts.Facts facts = unread ? VisitorFacts.INSTANCE.of(ip) : null;
        return facts != null && facts.country() != null && countries.contains(facts.country()) && !isAdmitted(ip);
    }

    /** Has the networks of these countries kept too, for a website that refuses them; asked for in the background. */
    public void need(@NonNull Set<String> countries) {
        if (this.forSites.addAll(countries) && HohenheimRoles.enabled(HohenheimRoles.Role.FIREWALL)) {
            BanService.inBackground("country-networks", this::refresh, "COUNTRIES: a website's could not be read -");
        }
    }

    public @NonNull State state() {
        CountryNetworks now = this.edition;
        Map<CountryRules.Rule, Standing> rules = new EnumMap<>(CountryRules.Rule.class);
        for (CountryRules.Rule rule : CountryRules.Rule.values()) {
            Set<String> codes = setFor(rule);
            rules.put(rule, new Standing(codes.size(), codes.isEmpty() ? null : this.notTaken
                && this.problemOf(rule, codes) == null ? Problem.NOT_TAKEN : this.problemOf(rule, codes),
                now == null ? 0 : spans(now, codes), this.stopped.get(rule)));
        }
        return new State(now == null ? null : now.madeAt(), this.nft.isEnabled(), rules);
    }

    private @Nullable Problem problemOf(CountryRules.@NonNull Rule rule, @NonNull Set<String> codes) {
        if (!HohenheimSettings.isOn(HohenheimSettings.Security.BANS_ENABLED)) {
            return Problem.BLOCKING_OFF;
        }
        // The websites refuse a country without the kernel too; SSH has nothing else.
        if (rule == CountryRules.Rule.SSH && !this.nft.isEnabled()) {
            return Problem.NO_FIREWALL;
        }
        CountryNetworks now = this.edition;
        if (now != null && this.usable() == null) {
            return Problem.TOO_OLD;
        }
        return now == null || !now.networks().keySet().containsAll(codes) || spans(now, codes) == 0
            ? Problem.NO_NETWORKS : null;
    }

    /** @return the ports this server answers DNS for its domains at: the one the world asks, and its own; or none */
    private static @NonNull List<Integer> dnsPorts() {
        if (!HohenheimRoles.enabled(HohenheimRoles.Role.DNS) || !HohenheimSettings.isOn(HohenheimSettings.Dns.ENABLED)) {
            return List.of();
        }
        Integer own = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Dns.PORT);
        return own == null || own == DNS ? List.of(DNS) : List.of(DNS, own);
    }

    /** @return whether a country refused entirely may still ask this server about our domains */
    public static boolean answersDns() {
        return !dnsPorts().isEmpty();
    }

    private static int spans(@NonNull CountryNetworks edition, @NonNull Collection<String> codes) {
        return codes.stream().map(edition.networks()::get).mapToInt(held -> held == null ? 0 : held.spans()).sum();
    }

    private @Nullable CountryNetworks usable() {
        CountryNetworks now = this.edition;
        return now == null || now.madeAt().plus(LET_GO).isBefore(Now.instant()) ? null : now;
    }

    /**
     * @return whether an address may use the websites and everything else whatever countries are refused; from memory
     *         alone. SSH opens to fewer ({@link #admittedPast}).
     */
    private static boolean isAdmitted(@NonNull String ip) {
        return ProtectedVisitors.protects(ip) || KnownPeople.INSTANCE.knows(ip)
            || AddressUses.NETWORKS.holds(IpLiterals.parse(ip));
    }

    /**
     * @return everybody a rule never closes anything for, as the kernel takes it; may resolve names. SSH opens to nobody
     *         over a sign-in at a site alone: anybody may make an account at some of those
     */
    private static @NonNull List<String> admittedPast(CountryRules.@NonNull Rule rule) {
        List<IpRanges.Range> ranges = new ArrayList<>();
        for (Collection<String> entries : List.of(ProtectedVisitors.ranges(), peopleOf(rule))) {
            for (String entry : entries) {
                IpRanges.Range range = IpLiterals.entryRange(entry);
                if (range != null) {
                    ranges.add(range);
                }
            }
        }
        return IpRangeSet.union(List.of(IpRangeSet.of(ranges), AddressUses.NETWORKS.ranges())).texts();
    }

    /** @return whose sign-ins let them past a rule, by address; may read the database */
    private static @NonNull Set<String> peopleOf(CountryRules.@NonNull Rule rule) {
        return switch (rule) {
            case SSH -> KnownPeople.INSTANCE.houseAddresses();
            case REFUSED -> KnownPeople.INSTANCE.addresses();
        };
    }

    private static CountryChains.@NonNull Admitted admitted() {
        return new CountryChains.Admitted(admittedPast(CountryRules.Rule.SSH), admittedPast(CountryRules.Rule.REFUSED));
    }

    /** Whom a rule would shut out, before it is saved; may ask the spam service for the countries first. */
    @Nullable Microcopy shutsOut(CountryRules.@NonNull Rule rule, @NonNull List<String> countries,
                                 @Nullable String here) {
        if (countries.isEmpty()) {
            return null;
        }
        String name = switch (rule) {
            case SSH -> "ssh";
            case REFUSED -> "refused";
        };
        CountryNetworks now = this.readFor(countries);
        if (now == null) {
            return HohenheimMicrocopy.BAN.of("countries_" + name + "_unknown");
        }
        IpRangeSet named = IpRangeSet.union(countries.stream().map(now.networks()::get).toList());
        String mine = here == null ? null : ProtectedVisitors.keyOf(here);
        int others = 0;
        for (String address : peopleOf(rule)) {
            IpRanges.Range range = IpLiterals.entryRange(address);
            if (range != null && !address.equals(mine) && !ProtectedVisitors.protects(IpRanges.format(range.first()))
                && named.contains(range.first()) == (rule == CountryRules.Rule.REFUSED)) {
                others++;
            }
        }
        boolean me = here != null && IpLiterals.isLiteral(here) && !ProtectedVisitors.protects(here)
            && named.contains(IpLiterals.parse(here)) == (rule == CountryRules.Rule.REFUSED);
        if (!me && others == 0) {
            return null;
        }
        Microcopy said = HohenheimMicrocopy.BAN.of("countries_" + name + (me ? "_shuts_you" : "_shuts_others"))
            .withArg("count", others);
        return me ? said.withArg("ip", here) : said;
    }

    // -----------------------------------------------------------------------
    // Keeping it
    // -----------------------------------------------------------------------

    /** Puts the kept networks in force and reads what is missing, in the background. */
    void boot() {
        BanService.inBackground("country-networks", () -> {
            this.enforce();
            this.refresh();
        }, "COUNTRIES: the kept networks could not be put in force -");
    }

    /** Puts what is known in force whatever the kernel holds now: after a switch was turned or a port moved. */
    synchronized void enforce() {
        this.readKept();
        this.inTheKernel = null;
        this.reconcile();
    }

    /** Reads the countries where one is missing or the day is over, puts them in force and counts. Never throws. */
    public synchronized void refresh() {
        try {
            this.readKept();
            Set<String> codes = this.needed();
            if (!codes.isEmpty() && (this.lacks(codes) || this.isDayOld())) {
                this.fetch(codes);
            }
            this.reconcile();
            this.count();
        } catch (RuntimeException failure) {
            Blast.log("COUNTRIES: the round failed -", failure.getMessage());
        }
    }

    /** @return the countries a rule or a website refuses, or lets in alone */
    private @NonNull Set<String> needed() {
        Set<String> codes = new TreeSet<>(this.forSites);
        for (CountryRules.Rule rule : CountryRules.Rule.values()) {
            codes.addAll(namedBy(rule));
        }
        return codes;
    }

    /** Has a round of {@link #refresh} in the background where a country that is needed was never read. */
    void readMissing() {
        if (!this.needed().isEmpty()) {
            BanService.inBackground("country-networks", this::refreshWhereMissing,
                "COUNTRIES: they could not be read once the spam service answered -");
        }
    }

    private synchronized void refreshWhereMissing() {
        this.readKept();
        if (this.lacks(this.needed())) {
            this.refresh();
        }
    }

    /** @return an edition that has these countries, read now where the kept one lacks one; null when there is none */
    private @Nullable CountryNetworks readFor(@NonNull Collection<String> codes) {
        // Without the monitor first: a round that loads the kernel holds it for up to a minute, and a person waits here.
        CountryNetworks known = this.usable();
        return known != null && !this.lacks(codes) ? known : this.fetchFor(codes);
    }

    private synchronized @Nullable CountryNetworks fetchFor(@NonNull Collection<String> codes) {
        this.readKept();
        if (this.lacks(codes) || this.usable() == null) {
            Set<String> all = new TreeSet<>(codes);
            CountryNetworks now = this.edition;
            if (now != null) {
                all.addAll(now.networks().keySet());
            }
            this.fetch(all);
        }
        return this.lacks(codes) ? null : this.usable();
    }

    private boolean lacks(@NonNull Collection<String> codes) {
        CountryNetworks now = this.edition;
        return now == null || !now.networks().keySet().containsAll(codes);
    }

    private boolean isDayOld() {
        try {
            return Files.getLastModifiedTime(this.listFile()).toInstant().plus(DAILY).isBefore(Now.instant());
        } catch (IOException unreadable) {
            return true;
        }
    }

    private void readKept() {
        if (this.read) {
            return;
        }
        this.read = true;
        try {
            if (Files.exists(this.listFile())) {
                this.edition = CountryNetworks.parse(Files.readString(this.listFile()));
            }
            for (CountryRules.Rule rule : CountryRules.Rule.values()) {
                StoppedPackets kept = StoppedPackets.kept(this.stoppedFile(rule));
                if (kept != null) {
                    this.stopped.put(rule, kept);
                }
            }
        } catch (IOException | RuntimeException unreadable) {
            Blast.log("COUNTRIES: what is kept of them could not be read -", unreadable.getMessage());
        }
    }

    /** Takes a newer edition of these countries only whole, and only when none of them lost half of its networks. */
    private void fetch(@NonNull Set<String> codes) {
        CountryNetworks before = this.usable();
        try {
            Instant made = null;
            Map<String, IpRangeSet> found = new TreeMap<>();
            for (String code : codes) {
                CountryNetworks one = this.source.read(code);
                if (made != null && !made.equals(one.madeAt())) {
                    throw new IOException("the list was renewed while it was read");
                }
                made = one.madeAt();
                found.put(code, one.networks().get(code));
                IpRangeSet had = before == null ? null : before.networks().get(code);
                if (had != null && had.spans() >= FEW && one.networks().get(code).spans() * 2 < had.spans()) {
                    throw new IOException(code + " has " + one.networks().get(code).spans() + " networks where it had "
                        + had.spans());
                }
            }
            if (made == null || before != null && made.isBefore(before.madeAt())) {
                throw new IOException("the answer is of " + made + ", older than the one in use");
            }
            CountryNetworks next = new CountryNetworks(made, found);
            Files.createDirectories(this.listFile().toAbsolutePath().getParent());
            AtomicFiles.writeString(this.listFile(), next.text());
            this.edition = next;
        } catch (IOException | RuntimeException failure) {
            Blast.log("COUNTRIES: the networks of", String.join(", ", codes), "could not be read -", failure.getMessage(),
                "-", before == null ? "there are none yet" : "those of " + before.madeAt() + " stay in use");
        }
    }

    // -----------------------------------------------------------------------
    // Putting it in force
    // -----------------------------------------------------------------------

    /** Tells the kernel what changed: the lists, the ports of SSH, or who is always let in. */
    private void reconcile() {
        CountryNetworks now = this.usable();
        Set<String> sshCodes = namedBy(CountryRules.Rule.SSH);
        List<String> ssh = now == null || sshCodes.isEmpty()
            || this.problemOf(CountryRules.Rule.SSH, sshCodes) != null ? null : union(now, sshCodes).texts();
        this.refused = now == null ? IpRangeSet.of(List.of()) : union(now, namedBy(CountryRules.Rule.REFUSED));
        List<String> refusedNow = this.refused.texts();
        List<Integer> ports = NftService.configuredSshPorts();
        List<Integer> dns = dnsPorts();
        List<Object> wanted = new ArrayList<>(List.of(refusedNow, ports, dns));
        wanted.add(ssh);
        if (wanted.equals(this.inTheKernel)) {
            this.admittedChanged();
            return;
        }
        // The rules are made anew and count from nothing: what they counted so far is taken in first.
        this.count();
        CountryChains.Admitted letIn = admitted();
        this.inTheKernel = this.chains.apply(ssh, ports, refusedNow, dns, letIn) ? wanted : null;
        this.notTaken = this.inTheKernel == null;
        if (!this.notTaken) {
            this.stopped.replaceAll((rule, count) -> count.restarted());
        }
        this.admittedThere = this.inTheKernel == null ? null : letIn;
    }

    /** Lets in whom the lists may no longer close anything for: somebody signed in, or a protection was added. */
    synchronized void admittedChanged() {
        if (this.inTheKernel == null || this.refused.isEmpty() && namedBy(CountryRules.Rule.SSH).isEmpty()) {
            return;
        }
        CountryChains.Admitted letIn = admitted();
        if (!letIn.equals(this.admittedThere)) {
            this.admittedThere = this.chains.admit(letIn) ? letIn : null;
        }
    }

    private static @NonNull IpRangeSet union(@NonNull CountryNetworks edition, @NonNull Collection<String> codes) {
        List<IpRangeSet> sets = new ArrayList<>();
        for (String code : codes) {
            IpRangeSet held = edition.networks().get(code);
            if (held != null) {
                sets.add(held);
            }
        }
        return IpRangeSet.union(sets);
    }

    /** Counts what the kernel stopped until now, between two rounds. */
    public synchronized void countNow() {
        this.count();
    }

    /** Adds what the kernel stopped since the last count; rules something else took away are put back next round. */
    private void count() {
        if (!this.nft.isEnabled()) {
            return;
        }
        for (CountryRules.Rule rule : CountryRules.Rule.values()) {
            if (namedBy(rule).isEmpty()) {
                continue;
            }
            Map<String, Long> readings = switch (rule) {
                case SSH -> this.chains.sshPackets();
                case REFUSED -> this.chains.refusedPackets();
            };
            if (readings == null) {
                this.inTheKernel = null;
                return;
            }
            StoppedPackets before = this.stopped.get(rule);
            StoppedPackets after = StoppedPackets.after(before, readings);
            this.stopped.put(rule, after);
            StoppedVisitors.inKernel(StoppedVisitors.COUNTRIES, before == null ? 0 : after.packets() - before.packets());
            try {
                after.keep(this.stoppedFile(rule));
            } catch (IOException notKept) {
                Blast.log("COUNTRIES: the count of stopped packets could not be kept -", notKept.getMessage());
            }
        }
    }
}
