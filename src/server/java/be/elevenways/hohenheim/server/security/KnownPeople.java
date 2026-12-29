package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.model.KnownAddressModel;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.model.ApiKeyPrincipal;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.conduit.ConduitAttributes;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.DatasourceDerived;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.security.ActingPrincipal;
import be.elevenways.zenit.common.security.Principal;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.server.http.Middleware;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.LocalDate;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The addresses somebody signed in from within the last {@link #REMEMBERED_DAYS} days: at this Hohenheim's own panel or
 * tools, or at a site it serves. An address is an IPv4 address or an IPv6 address's /64, as a ban names it.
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

    /**
     * The last days somebody signed in from an address, null for a way in nobody used.
     *
     * @param panel this Hohenheim's own panel or tools
     * @param site  a site served here
     */
    record Days(@Nullable LocalDate panel, @Nullable LocalDate site) {

        static final Days NONE = new Days(null, null);

        private Days with(boolean atPanel, @NonNull LocalDate day) {
            return atPanel ? new Days(day, this.site) : new Days(this.panel, day);
        }

        private @Nullable LocalDate at(boolean atPanel) {
            return atPanel ? this.panel : this.site;
        }

        /** The days that still speak: neither older than {@link #REMEMBERED_DAYS}. */
        private @NonNull Days since(@NonNull LocalDate oldest) {
            return new Days(this.panel == null || this.panel.isBefore(oldest) ? null : this.panel,
                this.site == null || this.site.isBefore(oldest) ? null : this.site);
        }
    }

    private final DatasourceDerived<Map<String, Days>> known = new DatasourceDerived<>(this);
    private final Set<String> queued = ConcurrentHashMap.newKeySet();
    private final Executor writer = BanService.backgroundWriter(JobRunner.createDaemonSerial("known-people"));

    private KnownPeople() {
    }

    /** Notes from now on who uses the panel and the tools while signed in, and reads what is remembered. */
    void boot() {
        Middleware.installOnce(MIDDLEWARE, HohenheimIds.id("known_people"), MIDDLEWARE_WEIGHT,
            (middlePath, conduit) -> {
                if (signedIn(conduit)) {
                    INSTANCE.note(conduit.getRemoteIp(), true);
                }
                return null;
            });
        this.remembered();
    }

    /** @return whether an account or an API key made the request; a link's bearer or a guest is nobody we know */
    private static boolean signedIn(@NonNull Conduit conduit) {
        Principal principal = conduit.getAttribute(ConduitAttributes.PRINCIPAL);
        return ActingPrincipal.accountBehind(principal) != null || principal instanceof ApiKeyPrincipal;
    }

    /** Notes that somebody got into a site served here from this address: an established sign-in, never an attempt. */
    public void signedInAtSite(@Nullable String ip) {
        this.note(ip, false);
    }

    private void note(@Nullable String ip, boolean atPanel) {
        String address = IpLiterals.isLiteral(ip) ? IpLiterals.subnetKey(ip) : null;
        if (address == null || !HohenheimRoles.enabled(HohenheimRoles.Role.FIREWALL) || !isStored()) {
            return;
        }
        LocalDate today = today();
        Map<String, Days> loaded = this.known.peek(source());
        if (loaded != null && today.equals(loaded.getOrDefault(address, Days.NONE).at(atPanel))) {
            return;
        }
        // The installation's own addresses are never banned anyway: nothing to remember of them.
        String key = (atPanel ? "panel " : "site ") + address;
        if (ProtectedVisitors.protects(ip) || !this.queued.add(key)) {
            return;
        }
        try {
            this.writer.execute(() -> {
                try {
                    this.remember(address, atPanel, today);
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

    private synchronized void remember(@NonNull String address, boolean atPanel, @NonNull LocalDate day) {
        Map<String, Days> loaded = this.remembered();
        Days days = loaded.getOrDefault(address, Days.NONE);
        if (day.equals(days.at(atPanel))) {
            return;
        }
        KnownAddressModel model = Models.get(KnownAddressModel.class);
        Row row = model.find().where(KnownAddressModel.ADDRESS.eq(address)).first();
        if (row == null) {
            row = model.createEmptyRow();
            row.set(KnownAddressModel.ADDRESS, address);
        }
        row.set(atPanel ? KnownAddressModel.PANEL_ON : KnownAddressModel.SITE_ON, day);
        model.save(row);
        loaded.put(address, days.with(atPanel, day));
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

    /** @return whether somebody signed in from here lately, at the panel, the tools or a site, from memory alone */
    boolean knows(@Nullable String ip) {
        Days days = this.inMemory(ip);
        return days.panel() != null || days.site() != null;
    }

    private @NonNull Days inMemory(@Nullable String ip) {
        Map<String, Days> loaded = isStored() ? this.known.peek(source()) : null;
        String address = loaded == null || loaded.isEmpty() ? null : IpLiterals.subnetKey(ip);
        return address == null ? Days.NONE : loaded.getOrDefault(address, Days.NONE).since(oldestDay());
    }

    /** Forgets the days over {@link #REMEMBERED_DAYS} days ago and every address left with none (the security sweep). */
    public synchronized void forget() {
        LocalDate oldest = oldestDay();
        KnownAddressModel model = Models.get(KnownAddressModel.class);
        model.find().where(KnownAddressModel.PANEL_ON.lt(oldest)).assign(KnownAddressModel.PANEL_ON, null).updateAll();
        model.find().where(KnownAddressModel.SITE_ON.lt(oldest)).assign(KnownAddressModel.SITE_ON, null).updateAll();
        model.find().where(Criteria.and(KnownAddressModel.PANEL_ON.isNull(), KnownAddressModel.SITE_ON.isNull()))
            .delete();
        this.known.refresh(source(), KnownPeople::load);
    }

    /** @return every address somebody signed in from, as a ban names it; may read the database */
    @NonNull Set<String> addresses() {
        return Set.copyOf(this.remembered().keySet());
    }

    private @NonNull Map<String, Days> remembered() {
        return this.known.get(source(), KnownPeople::load);
    }

    private static @NonNull Map<String, Days> load(@NonNull Datasource source) {
        return Db.supply(source, () -> {
            Map<String, Days> days = new ConcurrentHashMap<>();
            for (Row row : Models.get(KnownAddressModel.class).find().all()) {
                days.put(row.get(KnownAddressModel.ADDRESS),
                    new Days(row.get(KnownAddressModel.PANEL_ON), row.get(KnownAddressModel.SITE_ON)));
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
