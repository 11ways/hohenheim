package be.elevenways.hohenheim.server.security;

import be.elevenways.zenit.notifications.inbox.NotificationInboxItemView;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.ui.Regions;
import be.elevenways.hohenheim.server.cms.BanParts;
import be.elevenways.hohenheim.AlertWay;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cluster.ServerSight;
import be.elevenways.hohenheim.server.host.HeldSetting;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.host.ServerRecords;
import be.elevenways.hohenheim.server.host.SshKeys;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.time.OfficeZone;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Who signs in to this server over SSH: what is usual, and a message at once for a sign-in that is not, by a key never
 * used here, from a network nobody signed in from in {@link #PLACE_DAYS} days, or on an account nobody signed in on for
 * {@link #QUIET_DAYS}. What is usual is kept on the record this server is driven through.
 *
 * AIDEV-NOTE: the first reading of the server's own log learns and tells nothing. That log often reaches back days, not
 * months, so {@link Memory#since} says how far is known and every message says no more than that. What happened while
 * Hohenheim was away is read from the log at its next start and judged then, from {@link Memory#readTo} on; a crash
 * loses at most the counts {@link #KEEP_EVERY} holds back, which that reading brings back too.
 *
 * AIDEV-NOTE: a sign-in from one of our own addresses is never from a new place, but its key is judged like any other:
 * whoever takes one server goes on to the next from there. A message names no server kept to chosen people, whoever
 * reads it: the address alone is said, and a key's own words are left out where they hold such a name.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SshSignIns {

    public static final SshSignIns INSTANCE = new SshSignIns();

    static final String KEY = "ssh_sign_ins";

    /** The argument of a message's title that holds the address, which its sentence does not say. */
    private static final String ADDRESS = "address";

    /** How long a network stays usual after the last sign-in from it, and how many days sign-ins are counted over. */
    public static final int PLACE_DAYS = 30;
    public static final int QUIET_DAYS = 90;

    /** How long an ordinary sign-in may wait before it is stored; one that is new is stored at once. */
    private static final Duration KEEP_EVERY = Duration.ofMinutes(5);

    private static final int MOST_USES = 200;
    private static final int MOST_PLACES = 200;
    private static final int MOST_FROM = 5;
    private static final int MOST_WAITING = 5_000;

    /** What of a sign-in is new. */
    enum News {
        KEY, PLACE, ACCOUNT
    }

    /** One sign-in; {@code at} to the second where the log said it. */
    private record Arrival(SshAuthLine.@NonNull SignIn signIn, @NonNull Instant at) {
    }

    /**
     * One key as it opened one account.
     *
     * @param key  as {@link SshAuthLine.SignIn#key}
     * @param from the last addresses it came from, an IPv6 one as its /64, each with its last moment
     * @param days how many times on each of the last {@link #PLACE_DAYS} days
     */
    public record Use(@NonNull String account, @NonNull String key, @NonNull Instant last,
                      @NonNull Map<String, Instant> from, @NonNull Map<LocalDate, Integer> days) {

        /** @return how many times since {@link #PLACE_DAYS} days ago */
        public int lately() {
            LocalDate oldest = OfficeZone.today().minusDays(PLACE_DAYS);
            return this.days.entrySet().stream().filter(day -> !day.getKey().isBefore(oldest))
                .mapToInt(Map.Entry::getValue).sum();
        }
    }

    /**
     * What is usual here.
     *
     * @param since  how far back the sign-ins are known
     * @param readTo the last sign-in in it
     * @param places the networks somebody signed in from, our own left out, each with the last moment
     */
    public record Memory(@NonNull Instant since, @NonNull Instant readTo, @NonNull List<Use> uses,
                         @NonNull Map<String, Instant> places) {

        /** @return how this key opened this account, null for never as far as is known */
        public @Nullable Use of(@NonNull String account, @NonNull String key) {
            return this.uses.stream().filter(use -> use.account().equals(account) && use.key().equals(key))
                .findFirst().orElse(null);
        }

        /** @return the last sign-in on an account, null for none as far as is known */
        private @Nullable Instant lastOn(@NonNull String account) {
            return this.uses.stream().filter(use -> use.account().equals(account)).map(Use::last)
                .max(Comparator.naturalOrder()).orElse(null);
        }

        private @NonNull Set<News> newsOf(@NonNull Arrival arrival, @Nullable String place) {
            Set<News> news = EnumSet.noneOf(News.class);
            if (this.uses.stream().noneMatch(use -> use.key().equals(arrival.signIn().key()))) {
                news.add(News.KEY);
            }
            Instant seen = place == null ? null : this.places.get(place);
            if (place != null && (seen == null || seen.isBefore(arrival.at().minus(Duration.ofDays(PLACE_DAYS))))) {
                news.add(News.PLACE);
            }
            Instant last = this.lastOn(arrival.signIn().account());
            if (last == null || last.isBefore(arrival.at().minus(Duration.ofDays(QUIET_DAYS)))) {
                news.add(News.ACCOUNT);
            }
            return news;
        }

        private @NonNull Memory with(@NonNull Arrival arrival, @Nullable String place) {
            SshAuthLine.SignIn signIn = arrival.signIn();
            Use before = this.of(signIn.account(), signIn.key());
            LocalDate day = LocalDate.ofInstant(arrival.at(), OfficeZone.office());
            Map<LocalDate, Integer> days = new LinkedHashMap<>(before == null ? Map.of() : before.days());
            days.merge(day, 1, Integer::sum);
            days.keySet().removeIf(old -> old.isBefore(day.minusDays(PLACE_DAYS)));
            Map<String, Instant> from = new LinkedHashMap<>(before == null ? Map.of() : before.from());
            String address = IpLiterals.subnetKey(signIn.connection().ip());
            from.merge(address == null ? signIn.connection().ip() : address, arrival.at(), SshSignIns::later);
            List<Use> uses = new ArrayList<>(this.uses);
            uses.remove(before);
            uses.add(new Use(signIn.account(), signIn.key(), before == null ? arrival.at()
                : later(before.last(), arrival.at()), newest(from, MOST_FROM), days));
            uses.sort(Comparator.comparing(Use::last).reversed());
            Map<String, Instant> places = new LinkedHashMap<>(this.places);
            if (place != null) {
                places.merge(place, arrival.at(), SshSignIns::later);
                places.values().removeIf(last -> last.isBefore(arrival.at().minus(Duration.ofDays(PLACE_DAYS))));
            }
            return new Memory(this.since, later(this.readTo, arrival.at()),
                List.copyOf(uses.subList(0, Math.min(uses.size(), MOST_USES))), newest(places, MOST_PLACES));
        }
    }

    private final JobRunner lane = JobRunner.createDaemonSerial("ssh-sign-ins");

    /** What the log holds of before the start, a set as a reading that failed halfway is done over. */
    private final Set<Arrival> past = Collections.synchronizedSet(new LinkedHashSet<>());

    /** The earliest moment the log says anything of, null while it said nothing. */
    private final AtomicReference<@Nullable Instant> reaches = new AtomicReference<>();

    // What follows is the lane's alone.
    private final List<Arrival> waiting = new ArrayList<>();
    private boolean pastKnown;
    private @Nullable Memory memory;
    private Instant keptAt = Instant.EPOCH;

    private SshSignIns() {
    }

    /** The log holds something of this moment, so it reaches back at least that far. */
    void reaches(@NonNull Instant at) {
        this.reaches.accumulateAndGet(at, (known, other) -> known == null || other.isBefore(known) ? other : known);
    }

    /** Somebody signed in: judged at once where it was just now, and once all of before is read where it was not. */
    void signedIn(SshAuthLine.@NonNull SignIn signIn, @NonNull Instant at, boolean live) {
        Arrival arrival = new Arrival(signIn, at);
        if (!live) {
            this.past.add(arrival);
            this.reaches(at);
            return;
        }
        this.run(() -> {
            if (this.pastKnown) {
                this.judge(arrival, false);
            } else if (this.waiting.size() < MOST_WAITING) {
                this.waiting.add(arrival);
            }
        });
    }

    /** All the log holds of before the start is told. */
    void pastKnown() {
        this.run(this::settlePast);
    }

    private void run(@NonNull Runnable job) {
        try {
            this.lane.runAsync(() -> {
                try {
                    ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.SSH_SIGN_INS, job);
                } catch (RuntimeException failed) {
                    Blast.log("SSH SIGN-INS: a sign-in was not judged -", failed.getMessage());
                }
            });
        } catch (RejectedExecutionException closed) {
            // This process stops: the next one reads it from the log.
        }
    }

    private void settlePast() {
        Row server = server();
        this.memory = server == null ? null : memoryOf(server);
        boolean first = this.memory == null;
        if (first) {
            Instant since = Objects.requireNonNullElseGet(this.reaches.get(), Now::instant);
            this.memory = new Memory(since, since, List.of(), Map.of());
        }
        // The log says whole seconds, so the second read last is read again: a count too many, never a miss.
        Instant from = first ? Instant.EPOCH : this.memory.readTo().truncatedTo(ChronoUnit.SECONDS);
        List<Arrival> arrived = new ArrayList<>(List.copyOf(this.past).stream().filter(each -> !each.at().isBefore(from)).toList());
        List<Arrival> live = this.waiting.stream()
            .filter(each -> arrived.stream().noneMatch(read -> read.signIn().equals(each.signIn()))).toList();
        arrived.addAll(live);
        this.past.clear();
        this.waiting.clear();
        this.pastKnown = true;
        for (Arrival arrival : arrived) {
            if (first) {
                this.memory = this.memory.with(arrival, placeOf(arrival.signIn().connection().ip()));
            } else {
                this.judge(arrival, !live.contains(arrival));
            }
        }
        this.keep();
    }

    /** @param again whether the log was read once more for it, after a start */
    private void judge(@NonNull Arrival arrival, boolean again) {
        Memory before = this.memory;
        if (before == null) {
            return;
        }
        String place = placeOf(arrival.signIn().connection().ip());
        Set<News> news = before.newsOf(arrival, place);
        if (news.isEmpty()) {
            this.memory = before.with(arrival, place);
            record(arrival, "", again);
            if (!Now.instant().isBefore(this.keptAt.plus(KEEP_EVERY))) {
                this.keep();
            }
            return;
        }
        Row server = server();
        // A key nobody knows is looked up where it stands before anything is said: it may be gone in a moment.
        SshKeys.State keys = server == null || !news.contains(News.KEY) ? null : SshKeys.readNow(server);
        if (keys != null && keys.proofs().contains(arrival.signIn().key())) {
            return;   // Hohenheim's own proof that a key still gets in (SshPasswords)
        }
        this.memory = before.with(arrival, place);
        this.keep();
        UUID row = record(arrival, wordsOf(news), again);
        if (server != null && HohenheimSettings.isOn(HohenheimSettings.Security.SSH_SIGN_INS_TOLD)) {
            tell(server, arrival, news, before, keys, row);
        }
    }

    /**
     * Puts it in the list; what goes wrong there keeps nobody from being told.
     *
     * @return its row, null where it got none
     */
    private static @Nullable UUID record(@NonNull Arrival arrival, @NonNull String news, boolean again) {
        try {
            return SshRecords.INSTANCE.signedIn(arrival.signIn(), arrival.at(), news, keyName(arrival.signIn()), again);
        } catch (RuntimeException unkept) {
            Blast.log("SSH SIGN-INS: a sign-in could not be put in the list -", unkept.getMessage());
            return null;
        }
    }

    private static @NonNull String wordsOf(@NonNull Set<News> news) {
        return String.join(",", news.stream().map(each -> each.name().toLowerCase(Locale.ROOT)).toList());
    }

    /** @return what the key is called here: the name somebody gave it, else its own comment; null for neither */
    static @Nullable String keyName(SshAuthLine.@NonNull SignIn signIn) {
        Row server = server();
        String given = server == null ? null : SshKeys.nameOf(server, signIn.key());
        SshKeys.State keys = server == null || given != null ? null : SshKeys.stateOf(server);
        SshKeys.Key key = keys == null ? null : keys.of(signIn.account(), signIn.key());
        return given != null ? given : key == null || key.comment().isEmpty() ? null : key.comment();
    }

    /** @return whether the key may only run its one command here, by the file it stands in */
    static boolean limited(SshAuthLine.@NonNull SignIn signIn) {
        Row server = server();
        SshKeys.State keys = server == null ? null : SshKeys.stateOf(server);
        SshKeys.Key key = keys == null ? null : keys.of(signIn.account(), signIn.key());
        return key != null && key.limited();
    }

    // -- the message -------------------------------------------------------------------------------------------------

    private static void tell(@NonNull Row server, @NonNull Arrival arrival, @NonNull Set<News> news,
                             @NonNull Memory before, SshKeys.@Nullable State keys, @Nullable UUID row) {
        SshAuthLine.SignIn signIn = arrival.signIn();
        String name = ServerPrograms.nameOf(server, HostModel.localHostId());
        Instant lastOn = before.lastOn(signIn.account());
        String subject = news.contains(News.KEY) ? signIn.byKey() ? "ssh_sign_in_key" : "ssh_sign_in_other"
            : news.contains(News.ACCOUNT) ? "ssh_sign_in_account" : "ssh_sign_in_place";
        List<Microcopy> said = new ArrayList<>();
        said.add(whence(signIn.connection().ip()).withArg("at", arrival.at()));
        if (news.contains(News.PLACE)) {
            said.add(alert(before.since().isAfter(arrival.at().minus(Duration.ofDays(PLACE_DAYS)))
                ? "ssh_sign_in_place_since" : "ssh_sign_in_place_days").withArg("days", PLACE_DAYS)
                .withArg("since", before.since()));
        }
        if (news.contains(News.ACCOUNT)) {
            said.add((lastOn == null ? alert("ssh_sign_in_account_never").withArg("since", before.since())
                : alert("ssh_sign_in_account_last").withArg("last", lastOn)).withArg("account", signIn.account()));
        }
        List<Microcopy> ofKey = new ArrayList<>();
        if (signIn.byKey()) {
            ofKey.add(keyWords(server, signIn, keys));
        }
        if (news.contains(News.KEY)) {
            ofKey.add(whereItStands(signIn, keys));
            ofKey.add(alert("ssh_sign_in_known_since").withArg("since", before.since()));
        }
        ofKey.removeIf(Objects::isNull);
        Microcopy message = Microcopy.sentences(said);
        if (!ofKey.isEmpty()) {
            message = Microcopy.concat(List.of(message, Microcopy.literal("\n"), Microcopy.sentences(ofKey)));
        }
        Alerts.trySend(NotificationEvents.SSH_SIGN_IN_NEW, Alerts.about(HostModel.MODEL_ID, server.get(HostModel.ID))
                + ":" + signIn.account() + ":" + signIn.key() + ":" + placeOf(signIn.connection().ip()),
            alert(subject).withArg("server", name).withArg("account", signIn.account()).withArg("way", signIn.key())
                .withArg(ADDRESS, signIn.connection().ip()),
            message, row == null ? keysUrl(server) : SshChecks.urlOf(row));
    }

    private static @NonNull String keysUrl(@NonNull Row server) {
        return CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, server.get(HostModel.ID),
            HohenheimSlugs.Tab.SSH_KEYS).toUrl();
    }

    /** Where it came from: one of our own by its name, else the address with its country where that is known. */
    private static @NonNull Microcopy whence(@NonNull String ip) {
        String name = nameAt(ip);
        if (name != null && !namesKept(name)) {
            return alert("ssh_sign_in_from_server").withArg("ip", ip).withArg("server", name);
        }
        String country = VisitorCountries.INSTANCE.of(ip);
        return country == null ? alert("ssh_sign_in_from").withArg("ip", ip)
            : alert("ssh_sign_in_from_country").withArg("ip", ip).withArg("country", Regions.name(country));
    }

    /**
     * What a person may do from the message of a sign-in in the panel's inbox: open it, see the server's keys, and block
     * the address where a block of it would hold and there is none yet; from what a look at one found, open it.
     *
     * @return none for an item that tells no sign-in
     */
    public static @NonNull List<AlertWay> waysOf(@NonNull NotificationInboxItemView item, @NonNull AccessContext reader) {
        Microcopy title = item.title();
        if (title != null && title.key().equals("ssh_check_alarm") && item.url() != null) {
            return List.of(new AlertWay(reader.text(alert("ssh_sign_in_open")), item.url(), false));
        }
        if (title == null || !title.key().startsWith("ssh_sign_in_") || item.url() == null
                || !(title.args().get(ADDRESS) instanceof String ip)) {
            return List.of();
        }
        List<AlertWay> ways = new ArrayList<>();
        // A message from before the list was there, and one of a sign-in that got no row, leads to the keys alone.
        boolean opens = item.url().contains("/" + HohenheimSlugs.SSH_SIGN_INS + "/");
        Row server = opens ? server() : null;
        if (opens) {
            ways.add(new AlertWay(reader.text(alert("ssh_sign_in_open")), item.url(), false));
        }
        if (!opens || server != null) {
            ways.add(new AlertWay(reader.text(alert("ssh_sign_in_see_keys")), opens ? keysUrl(server) : item.url(), opens));
        }
        if (BanService.INSTANCE.refusalOf(ip, BanScope.EVERYTHING) == null && !BanService.INSTANCE.isBannedFromEverything(ip)) {
            ways.add(new AlertWay(reader.text(alert("ssh_sign_in_block")), BanParts.blockUrl(ip,
                reader.text(alert("ssh_sign_in_block_reason")
                    .withArg("account", String.valueOf(title.args().get("account"))))), true));
        }
        return ways;
    }

    private static @NonNull Microcopy alert(@NonNull String key) {
        return HohenheimMicrocopy.ALERT.of(key);
    }

    /** Whose key it is: the name a person gave it, else what stands behind it in the file, else that it has none. */
    private static @NonNull Microcopy keyWords(@NonNull Row server, SshAuthLine.@NonNull SignIn signIn,
                                               SshKeys.@Nullable State now) {
        String given = SshKeys.nameOf(server, signIn.key());
        SshKeys.State keys = now != null ? now : SshKeys.stateOf(server);
        SshKeys.Key key = keys == null ? null : keys.of(signIn.account(), signIn.key());
        if (given != null && !namesKept(given)) {
            return alert("ssh_sign_in_named").withArg("name", given).withArg("key", SshKeys.shortOf(signIn.key()));
        }
        return key == null || key.comment().isEmpty() || namesKept(key.comment())
            ? alert("ssh_sign_in_unnamed").withArg("key", SshKeys.shortOf(signIn.key()))
            : alert("ssh_sign_in_comment").withArg("key", SshKeys.shortOf(signIn.key())).withArg("comment", key.comment());
    }

    private static @Nullable Microcopy whereItStands(SshAuthLine.@NonNull SignIn signIn,
                                                     SshKeys.@Nullable State keys) {
        if (!signIn.byKey()) {
            return null;
        }
        if (keys == null || keys.unread().contains(signIn.account())) {
            return alert("ssh_sign_in_file_unknown");
        }
        SshKeys.Key key = keys.of(signIn.account(), signIn.key());
        if (key != null) {
            return key.added() == null
                ? alert("ssh_sign_in_file_changed").withArg("account", signIn.account()).withArg("at", key.fileChanged())
                : alert("ssh_sign_in_file_added").withArg("account", signIn.account()).withArg("at", key.added());
        }
        return keys.also().isEmpty() ? alert("ssh_sign_in_file_gone").withArg("account", signIn.account())
            : alert("ssh_sign_in_file_other").withArg("account", signIn.account());
    }

    /** @return whether words hold the name of a server not everybody may know of */
    private static boolean namesKept(@NonNull String words) {
        String lower = words.toLowerCase(Locale.ROOT);
        return ServerSight.hiddenNamesEver().stream().anyMatch(name -> lower.contains(name.toLowerCase(Locale.ROOT)));
    }

    /**
     * @return the linked server that signs in from this address, else the name on the never-ban list that stands there;
     *         null for neither and, the same, for a server kept to chosen people
     */
    public static @Nullable String nameAt(@NonNull String ip) {
        UUID id = LinkedServerHostnames.INSTANCE.serverAt(ip);
        if (id == null) {
            return LinkedServerHostnames.INSTANCE.nameless().contains(ip) ? null : NeverBanHostnames.INSTANCE.nameAt(ip);
        }
        return LinkedServers.all().stream().filter(server -> !ServerSight.kept(server)
            && id.equals(server.get(LinkedServerModel.ID))).map(server -> server.get(LinkedServerModel.NAME))
            .findFirst().orElse(null);
    }

    /**
     * The network a sign-in came from: an IPv4 /24 or an IPv6 /48, what a provider gives one home or office at most
     * and a phone keeps while it moves about little.
     *
     * @return null for one of our own addresses, which is never a new place, and for no address
     */
    private static @Nullable String placeOf(@NonNull String ip) {
        byte[] address = IpLiterals.parse(ip);
        if (address == null || ProtectedVisitors.protects(ip)) {
            return null;
        }
        int bits = address.length == 4 ? 24 : 48;
        return IpLiterals.cidr(new IpRanges.Range(new IpRanges.Range(address, bits).first(), bits));
    }

    // -- what is stored ----------------------------------------------------------------------------------------------

    private static @Nullable Row server() {
        return ServerMachines.shellRecord(ServerMachines.recordsOfMachine(ServerMachines.LOCAL));
    }

    private void keep() {
        Memory now = this.memory;
        Row server = server();
        if (now == null || server == null) {
            return;
        }
        List<Map<String, Object>> uses = new ArrayList<>();
        for (Use use : now.uses()) {
            Map<String, Object> each = new LinkedHashMap<>();
            each.put("account", use.account());
            each.put("key", use.key());
            each.put("last", use.last().toString());
            each.put("from", texts(use.from()));
            Map<String, Object> days = new LinkedHashMap<>();
            use.days().forEach((day, count) -> days.put(day.toString(), count));
            each.put("days", days);
            uses.add(each);
        }
        Map<String, Object> stored = Map.of("since", now.since().toString(), "read_to", now.readTo().toString(),
            "uses", uses, "places", texts(now.places()));
        ServerRecords.change(server.get(HostModel.ID), record ->
            HostPreflight.recordKeyed(record, Map.of(KEY, stored), Now.instant()));
        this.keptAt = Now.instant();
    }

    private static @NonNull Map<String, Object> texts(@NonNull Map<String, Instant> moments) {
        Map<String, Object> texts = new LinkedHashMap<>();
        moments.forEach((key, at) -> texts.put(key, at.toString()));
        return texts;
    }

    private static @NonNull Map<String, Instant> moments(@Nullable Object stored) {
        Map<String, Instant> moments = new LinkedHashMap<>();
        RawValues.map(stored).forEach((key, text) -> {
            Instant at = HeldSetting.instant(text);
            if (at != null) {
                moments.put(key, at);
            }
        });
        return moments;
    }

    /** @return what is usual on the server a record drives, null where its sign-ins were never read */
    public static @Nullable Memory memoryOf(@NonNull Row server) {
        Map<String, Object> stored = RawValues.map(HostPreflight.storedMap(server, null).get(KEY));
        Instant since = HeldSetting.instant(stored.get("since"));
        Instant readTo = HeldSetting.instant(stored.get("read_to"));
        if (since == null || readTo == null) {
            return null;
        }
        List<Use> uses = new ArrayList<>();
        for (Object each : RawValues.list(stored.get("uses"))) {
            Map<String, Object> use = RawValues.map(each);
            Instant last = HeldSetting.instant(use.get("last"));
            if (last != null) {
                Map<LocalDate, Integer> days = new LinkedHashMap<>();
                RawValues.map(use.get("days")).forEach((day, count) ->
                    days.put(LocalDate.parse(day), RawValues.intOr(count, 0)));
                uses.add(new Use(RawValues.trimmed(use.get("account")), RawValues.trimmed(use.get("key")), last,
                    moments(use.get("from")), days));
            }
        }
        return new Memory(since, readTo, uses, moments(stored.get("places")));
    }

    private static @NonNull Instant later(@NonNull Instant one, @NonNull Instant other) {
        return one.isAfter(other) ? one : other;
    }

    private static @NonNull Map<String, Instant> newest(@NonNull Map<String, Instant> moments, int most) {
        Map<String, Instant> newest = new LinkedHashMap<>();
        moments.entrySet().stream().sorted(Map.Entry.<String, Instant>comparingByValue().reversed()).limit(most)
            .forEach(each -> newest.put(each.getKey(), each.getValue()));
        return newest;
    }

    /** Test seam: every sign-in told so far is judged once this returns. */
    public void awaitJudged() throws InterruptedException {
        CountDownLatch judged = new CountDownLatch(1);
        this.lane.runAsync(judged::countDown);
        if (!judged.await(30, TimeUnit.SECONDS)) {
            throw new IllegalStateException("the sign-ins were not judged within 30s");
        }
    }

    /** Test seam: as after a restart, nothing read yet. */
    void forgetThisRun() throws InterruptedException {
        this.run(() -> {
            this.memory = null;
            this.pastKnown = false;
            this.reaches.set(null);
            this.past.clear();
            this.waiting.clear();
        });
        this.awaitJudged();
    }
}
