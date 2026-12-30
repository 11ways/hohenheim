package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.model.KnownAddressModel;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.spamservice.client.FailedLogins;
import be.elevenways.zenit.auth.model.ApiKeyPrincipal;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.conduit.ConduitAttributes;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.DatasourceDerived;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.security.ActingPrincipal;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.security.Principal;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.server.http.Middleware;
import be.elevenways.zenit.server.security.SecurityEvents;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * The addresses somebody signed in from within the last {@link #REMEMBERED_DAYS} days, by the door it was at
 * ({@link Door}). An address is an IPv4 address or an IPv6 address's /64, as a ban names it. For all but the sites it is
 * vouched for at the shared spam service too ({@link #vouch}).
 *
 * AIDEV-NOTE: a request only reads the memory and queues at most one write per address, way in and day, so noting a
 * sign-in never waits for the database. Whether a ban spares the address is {@link ProtectedVisitors#knownRefusal}'s.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class KnownPeople {

    public static final KnownPeople INSTANCE = new KnownPeople();

    /** How long a sign-in speaks for its address; an address gets other users. */
    static final int REMEMBERED_DAYS = 30;

    /** After zenit-auth's session (10) and key (12) resolvers, so the request's reader is known. */
    private static final int MIDDLEWARE_WEIGHT = 13;

    private static final AtomicReference<Middleware> MIDDLEWARE = new AtomicReference<>();

    /** Where somebody signed in: what an address may be let in to or spared over follows from it. */
    enum Door {

        /** This Hohenheim's own panel or tools, or this server's own SSH: people of the house. */
        PANEL(""),

        /** This server's SFTP: people the house gave an account. */
        SFTP("sftp "),

        /** A site served here. At some of those anybody makes an account, so it says nothing of who may use SSH. */
        SITE("");

        /**
         * What stands before the address in the stored row.
         *
         * AIDEV-TODO: a column of its own once a migration of ours is open; until then SFTP's day has a row of its own.
         */
        private final String rowPrefix;

        Door(@NonNull String rowPrefix) {
            this.rowPrefix = rowPrefix;
        }

        private boolean isOfTheHouse() {
            return switch (this) {
                case PANEL, SFTP -> true;
                case SITE -> false;
            };
        }

        private @NonNull DateField column() {
            return switch (this) {
                case PANEL -> KnownAddressModel.PANEL_ON;
                case SFTP, SITE -> KnownAddressModel.SITE_ON;
            };
        }
    }

    /** The last days somebody signed in from an address, null for a door nobody used. */
    record Days(@Nullable LocalDate panel, @Nullable LocalDate sftp, @Nullable LocalDate site) {

        static final Days NONE = new Days(null, null, null);

        private Days with(@NonNull Door door, @Nullable LocalDate day) {
            return switch (door) {
                case PANEL -> new Days(day, this.sftp, this.site);
                case SFTP -> new Days(this.panel, day, this.site);
                case SITE -> new Days(this.panel, this.sftp, day);
            };
        }

        private @Nullable LocalDate at(@NonNull Door door) {
            return switch (door) {
                case PANEL -> this.panel;
                case SFTP -> this.sftp;
                case SITE -> this.site;
            };
        }

        /** @return the last day somebody the house gave an account signed in, null when nobody did */
        @Nullable LocalDate house() {
            return this.panel == null || this.sftp != null && this.sftp.isAfter(this.panel) ? this.sftp : this.panel;
        }

        /** The days that still speak: none older than {@link #REMEMBERED_DAYS}. */
        private @NonNull Days since(@NonNull LocalDate oldest) {
            Days left = this;
            for (Door door : Door.values()) {
                LocalDate day = this.at(door);
                left = day != null && day.isBefore(oldest) ? left.with(door, null) : left;
            }
            return left;
        }
    }

    private final DatasourceDerived<Map<String, Days>> known = new DatasourceDerived<>(this);
    private final Set<String> queued = ConcurrentHashMap.newKeySet();
    private final Executor writer = BanService.backgroundWriter(JobRunner.createDaemonSerial("known-people"));

    /** The addresses vouched for since the start, each with the last day that was said of it. */
    private final Map<String, LocalDate> vouched = new ConcurrentHashMap<>();
    private final List<Runnable> whenNew = new CopyOnWriteArrayList<>();

    private KnownPeople() {
    }

    /** Runs {@code told} in the background each time somebody signs in from an address that opens more than it did. */
    void onNewAddress(@NonNull Runnable told) {
        this.whenNew.add(told);
    }

    /** Notes from now on who uses the panel and the tools while signed in, and reads what is remembered. */
    void boot() {
        Middleware.installOnce(MIDDLEWARE, HohenheimIds.id("known_people"), MIDDLEWARE_WEIGHT,
            (middlePath, conduit) -> {
                if (signedIn(conduit)) {
                    INSTANCE.note(conduit.getRemoteIp(), Door.PANEL, today());
                }
                return null;
            });
        // The spam service may have come after these signed in, or lost them: they are told again at each start.
        LocalDate oldest = oldestDay();
        this.remembered().forEach((address, days) -> {
            LocalDate day = days.since(oldest).house();
            if (day != null) {
                this.vouch(address, day);
            }
        });
    }

    /** @return whether an account or an API key made the request; a link's bearer or a guest is nobody we know */
    private static boolean signedIn(@NonNull Conduit conduit) {
        Principal principal = conduit.getAttribute(ConduitAttributes.PRINCIPAL);
        return ActingPrincipal.accountBehind(principal) != null || principal instanceof ApiKeyPrincipal;
    }

    /** Notes that somebody got into a site served here from this address: an established sign-in, never an attempt. */
    public void signedInAtSite(@Nullable String ip) {
        this.note(ip, Door.SITE, today());
    }

    /** Notes that somebody signed in at this server's SFTP. */
    void signedInOverSftp(@Nullable String ip) {
        this.note(ip, Door.SFTP, today());
    }

    /** Notes that somebody signed in at this server's own SSH just now. */
    void signedInAtServer(@Nullable String ip) {
        this.note(ip, Door.PANEL, today());
    }

    /**
     * Keeps who signed in at this server's own SSH on earlier days; known once this returns.
     *
     * @param lastDays the last day somebody did, by address
     * @throws RuntimeException when it could not be kept
     */
    void signedInAtServer(@NonNull Map<String, LocalDate> lastDays) {
        if (!isStored()) {
            throw new IllegalStateException("the database is not open yet");
        }
        ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.BAN_WRITER, () -> lastDays.forEach((ip, day) -> {
            String address = ProtectedVisitors.keyOf(ip);
            if (address != null && !day.isBefore(oldestDay()) && !ProtectedVisitors.protects(ip)) {
                this.vouch(address, day);
                this.remember(address, Door.PANEL, day);
            }
        }));
    }

    /**
     * Tells the servers sharing the spam service that somebody signed in from an address, once a day: the address and
     * the day and nothing else, also where this server's reports name nobody ({@link SharedReports}).
     *
     * AIDEV-NOTE: reported as of that day, never of today: a start says everything again, and an address nobody signs in
     * from any more would stay vouched for past its {@link #REMEMBERED_DAYS} days.
     */
    private void vouch(@NonNull String address, @NonNull LocalDate day) {
        if (isNoNews(this.vouched.get(address), day)) {
            return;
        }
        this.vouched.put(address, day);
        long at = day.equals(today()) ? Now.millis()
            : day.atTime(LocalTime.NOON).atZone(OfficeZone.office()).toInstant().toEpochMilli();
        SecurityEvents.report(FailedLogins.VOUCHED, BanService.addressOf(address),
            null, at);
    }

    private void note(@Nullable String ip, @NonNull Door door, @NonNull LocalDate day) {
        String address = ProtectedVisitors.keyOf(ip);
        if (address == null || !HohenheimRoles.enabled(HohenheimRoles.Role.FIREWALL) || !isStored()) {
            return;
        }
        if (door.isOfTheHouse() && !ProtectedVisitors.protects(ip)) {
            this.vouch(address, day);
        }
        Map<String, Days> loaded = this.known.peek(source());
        if (loaded != null && isNoNews(loaded.getOrDefault(address, Days.NONE).at(door), day)) {
            return;
        }
        // The installation's own addresses are never banned anyway: nothing to remember of them.
        String key = door + " " + address;
        if (ProtectedVisitors.protects(ip) || !this.queued.add(key)) {
            return;
        }
        try {
            this.writer.execute(() -> {
                try {
                    this.remember(address, door, day);
                } catch (RuntimeException failure) {
                    Blast.log("SECURITY: a sign-in's address could not be remembered -", failure.getMessage());
                } finally {
                    this.queued.remove(key);
                }
            });
        } catch (RejectedExecutionException full) {
            this.queued.remove(key);   // its next request notes it again
        }
    }

    private static boolean isNoNews(@Nullable LocalDate known, @NonNull LocalDate day) {
        return known != null && !known.isBefore(day);
    }

    private synchronized void remember(@NonNull String address, @NonNull Door door, @NonNull LocalDate day) {
        Map<String, Days> loaded = this.remembered();
        Days days = loaded.getOrDefault(address, Days.NONE);
        if (isNoNews(days.at(door), day)) {
            return;
        }
        KnownAddressModel model = Models.get(KnownAddressModel.class);
        String stored = door.rowPrefix + address;
        Row row = model.find().where(KnownAddressModel.ADDRESS.eq(stored)).first();
        if (row == null) {
            row = model.createEmptyRow();
            row.set(KnownAddressModel.ADDRESS, stored);
        }
        row.set(door.column(), day);
        model.save(row);
        loaded.put(address, days.with(door, day));
        Days before = days.since(oldestDay());
        if (!day.isBefore(oldestDay()) && (door.isOfTheHouse() ? before.house() == null : before.equals(Days.NONE))) {
            this.whenNew.forEach(Runnable::run);
        }
    }

    /**
     * @param address an IPv4 address or an IPv6 /64, as a ban stores it
     * @return the last days somebody signed in from it, those over {@link #REMEMBERED_DAYS} days ago left out; reads the
     *         database when this process has not yet, so never asked on a request
     */
    @NonNull Days daysOf(@NonNull String address) {
        return this.remembered().getOrDefault(address, Days.NONE).since(oldestDay());
    }

    /** @return whether somebody signed in used the panel or tools from here lately, from memory alone */
    boolean usesThePanel(@Nullable String ip) {
        return this.inMemory(ip).panel() != null;
    }

    /** @return whether somebody signed in from here lately, at whichever door, from memory alone */
    boolean knows(@Nullable String ip) {
        return !this.inMemory(ip).equals(Days.NONE);
    }

    private @NonNull Days inMemory(@Nullable String ip) {
        Map<String, Days> loaded = isStored() ? this.known.peek(source()) : null;
        String address = loaded == null || loaded.isEmpty() ? null : ProtectedVisitors.keyOf(ip);
        return address == null ? Days.NONE : loaded.getOrDefault(address, Days.NONE).since(oldestDay());
    }

    /** Forgets the days over {@link #REMEMBERED_DAYS} days ago and every address left with none (the security sweep). */
    public synchronized void forget() {
        LocalDate oldest = oldestDay();
        this.vouched.values().removeIf(day -> day.isBefore(oldest));
        KnownAddressModel model = Models.get(KnownAddressModel.class);
        model.find().where(KnownAddressModel.PANEL_ON.lt(oldest)).assign(KnownAddressModel.PANEL_ON, null).updateAll();
        model.find().where(KnownAddressModel.SITE_ON.lt(oldest)).assign(KnownAddressModel.SITE_ON, null).updateAll();
        model.find().where(Criteria.and(KnownAddressModel.PANEL_ON.isNull(), KnownAddressModel.SITE_ON.isNull()))
            .delete();
        this.known.refresh(source(), KnownPeople::load);
    }

    /**
     * @return every address somebody signed in from within {@link #REMEMBERED_DAYS} days, as a ban names it; may read
     *         the database
     */
    @NonNull Set<String> addresses() {
        return this.addressesWhere(days -> !days.equals(Days.NONE));
    }

    /** @return those of {@link #addresses} where it was somebody the house gave an account, so never a site's alone */
    @NonNull Set<String> houseAddresses() {
        return this.addressesWhere(days -> days.house() != null);
    }

    /**
     * How many addresses somebody signed in from within {@link #REMEMBERED_DAYS} days, by country: the ones a refused
     * country still lets in.
     *
     * AIDEV-NOTE: an address the never-ban list spares is never noted here, so of its country "nobody" is not known: it
     * stands there with null unless another address of it was noted.
     *
     * @return null when nobody's sign-in is noted here or the countries' networks are not known
     */
    public @Nullable Map<String, @Nullable Long> addressesByCountry() {
        if (!HohenheimRoles.enabled(HohenheimRoles.Role.FIREWALL) || !isStored()
                || !VisitorCountries.INSTANCE.isKnown()) {
            return null;
        }
        Map<String, @Nullable Long> counted = new HashMap<>();
        for (String spared : ProtectedVisitors.sparedByHand(NeverBanHostnames.INSTANCE.resolved())) {
            String country = VisitorCountries.INSTANCE.of(spared.split("/")[0]);
            if (country != null) {
                counted.put(country, null);
            }
        }
        for (String address : this.addresses()) {
            String country = VisitorCountries.INSTANCE.of(address.split("/")[0]);
            if (country != null) {
                counted.merge(country, 1L, Long::sum);
            }
        }
        return counted;
    }

    private @NonNull Set<String> addressesWhere(@NonNull Predicate<Days> wanted) {
        LocalDate oldest = oldestDay();
        Set<String> addresses = new HashSet<>();
        this.remembered().forEach((address, days) -> {
            if (wanted.test(days.since(oldest))) {
                addresses.add(address);
            }
        });
        return addresses;
    }

    private @NonNull Map<String, Days> remembered() {
        return this.known.get(source(), KnownPeople::load);
    }

    private static @NonNull Map<String, Days> load(@NonNull Datasource source) {
        return Db.supply(source, () -> {
            Map<String, Days> days = new ConcurrentHashMap<>();
            for (Row row : Models.get(KnownAddressModel.class).find().all()) {
                String stored = row.get(KnownAddressModel.ADDRESS);
                boolean sftp = stored.startsWith(Door.SFTP.rowPrefix);
                LocalDate panel = row.get(KnownAddressModel.PANEL_ON);
                LocalDate site = row.get(KnownAddressModel.SITE_ON);
                days.merge(sftp ? stored.substring(Door.SFTP.rowPrefix.length()) : stored,
                    sftp ? new Days(null, site, null) : new Days(panel, null, site),
                    (one, other) -> sftp ? one.with(Door.SFTP, site) : new Days(panel, one.sftp(), site));
            }
            return days;
        });
    }

    /** @return whether the database the addresses are kept in is open; an event may be told before it is */
    private static boolean isStored() {
        return Models.get(KnownAddressModel.class).resolvesDatasource();
    }

    private static @NonNull Datasource source() {
        return Models.get(KnownAddressModel.class).getResolvedDatasource();
    }

    private static @NonNull LocalDate today() {
        return LocalDate.ofInstant(Now.instant(), OfficeZone.office());
    }

    private static @NonNull LocalDate oldestDay() {
        return today().minusDays(REMEMBERED_DAYS);
    }

    /** Test seam: every sign-in noted so far is stored once this returns. */
    public void awaitPendingWrites() throws InterruptedException {
        CountDownLatch drained = new CountDownLatch(1);
        this.writer.execute(drained::countDown);
        if (!drained.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("the known people were not stored within 10s");
        }
    }
}
