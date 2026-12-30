package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.instance.MoveWork;
import be.elevenways.hohenheim.server.instance.SiteMoveFacts;
import be.elevenways.hohenheim.server.tls.CertificateCoverage;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.thread.ScheduledJob;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.protoblast.common.typed.TypedFormatException;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The forward a server keeps for the addresses of an app or of an address of its own that moved away from it: until
 * every DNS answer that still sends visitors here can have run out, its proxy passes each moved address on to the
 * server it is served on now.
 *
 * AIDEV-NOTE: the forward is the record the move left (an app's InstanceModel.FORWARD_UNTIL, FORWARD_TO; an
 * address's SiteMoveFacts of the same names) with its sites' addresses, trashed ones included; the proxy routes them
 * while the end lies ahead (RouteTableBuilder), and its end ends it for good: a timer at the nearest end, and every
 * boot, clear the record, drop the certificates that named only moved addresses and take the moved names off those
 * naming others too, all of which a move keeps here as they were until then for the forward's TLS and https dial
 * (MovedSites.retire). A move back and the leftover's delete for good end it at once. How
 * long: the TTL of each repointed name's records as the master reported them, counted from the repoint; a name
 * nothing repointed gets {@link #UNPOINTED}. Every step below is one for both subjects; only where the two facts are
 * stored differs ({@link MoveSubject}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class MoveForwards {

    /** How long a name whose records the cluster did not repoint is forwarded: no TTL of its old answer is known. */
    static final Duration UNPOINTED = Duration.ofHours(1);

    private static final JobRunnerGroup.Member ENDS =
        RuntimeJobs.GROUP.member("hh-move-forward-end", JobRunnerGroup.StopMode.DRAIN);

    private static final AtomicReference<ScheduledJob> NEXT_END = new AtomicReference<>();

    /** How long after a sweep in which an end failed the next one tries again, by the sweeps that failed in a row. */
    private static final Backoff END_RETRY = Backoff.exponential(Duration.ofSeconds(30), 2, Duration.ofHours(1));

    private static final AtomicInteger FAILED_SWEEPS = new AtomicInteger();

    /**
     * Whether a forward's end may lie ahead, as the timer last armed it: false once a sweep or start found none, so
     * an install where nothing moved reads no forward ({@link #active()}); null (read them) until one has looked.
     *
     * AIDEV-NOTE: set true BEFORE a forward is written (its save rebuilds the routes, which must see it), set false
     * only by {@link #schedule} from a read finding none ahead; a forward that ends early leaves it true, which costs
     * reads, never a forward unseen.
     */
    private static volatile @Nullable Boolean anyAhead;

    private MoveForwards() {
    }

    /**
     * One forward the proxy routes.
     *
     * @param sites the sites it forwards the addresses of, trashed ones included: an app's, or the address itself
     */
    public record Forward(@NonNull InetAddress address, @NonNull Instant until, @NonNull List<Row> sites) {
    }

    /**
     * What starting a forward said.
     *
     * @param words      the outcome's sentence of it, null when the app moved no address
     * @param forwarding whether the proxy forwards the addresses now
     */
    record Started(@Nullable Microcopy words, boolean forwarding) {
    }

    /**
     * @return every forward whose end lies ahead, with its sites, in three queries; none and no query once the timer
     *         knows none lies ahead ({@link #anyAhead})
     */
    public static @NonNull List<Forward> active() {
        List<Forward> forwards = new ArrayList<>();
        if (Boolean.FALSE.equals(anyAhead)) {
            return forwards;
        }
        List<Row> apps = Models.get(InstanceModel.class).find().withTrashed().noCache()
            .where(InstanceModel.FORWARD_UNTIL.gt(Now.instant())).all();
        if (!apps.isEmpty()) {
            List<Integer> ids = apps.stream().map(app -> (Integer) app.get(InstanceModel.ID)).toList();
            Map<Integer, List<Row>> sites = new HashMap<>();
            for (Row site : Models.get(SiteModel.class).find().withTrashed().noCache()
                    .where(SiteModel.INSTANCE_ID.in(ids)).all()) {
                sites.computeIfAbsent(site.get(SiteModel.INSTANCE_ID), app -> new ArrayList<>()).add(site);
            }
            for (Row app : apps) {
                InetAddress address = addressOf(app.get(InstanceModel.FORWARD_TO));
                int id = app.get(InstanceModel.ID);
                if (address != null) {
                    forwards.add(new Forward(address, app.get(InstanceModel.FORWARD_UNTIL),
                        List.copyOf(sites.getOrDefault(id, List.of()))));
                }
            }
        }
        for (Row site : forwardedAddresses()) {
            InetAddress address = addressOf(SiteMoveFacts.of(site, SiteMoveFacts.FORWARD_TO));
            Instant until = SiteMoveFacts.forwardUntil(site);
            if (address != null && until != null && until.isAfter(Now.instant())) {
                forwards.add(new Forward(address, until, List.of(site)));
            }
        }
        return forwards;
    }

    /**
     * The addresses of their own here that hold or held a forward: read once per process, then kept by every forward
     * started here, so a route build on an install where no address ever moved asks nothing more of the database.
     *
     * AIDEV-NOTE: never pruned (a forward's end may roll back with the transaction around it); an address whose
     * forward ended costs one more key in {@link #forwardedAddresses}'s one read, and only until the next process.
     */
    private static volatile @Nullable Set<Integer> addressForwards;

    /** @return the addresses of their own here that may hold a forward, read on first use */
    private static @NonNull Set<Integer> addressForwards() {
        Set<Integer> known = addressForwards;
        if (known != null) {
            return known;
        }
        synchronized (MoveForwards.class) {
            if (addressForwards == null) {
                Set<Integer> read = ConcurrentHashMap.newKeySet();
                for (Row site : Models.get(SiteModel.class).find().withTrashed().noCache()
                        .where(SiteModel.INSTANCE_ID.isNull()).all()) {
                    if (holdsForward(site)) {
                        read.add(site.get(SiteModel.ID));
                    }
                }
                addressForwards = read;
            }
            return Objects.requireNonNull(addressForwards);
        }
    }

    /** @return the addresses of their own here that hold a forward, its end passed or not; no read when none may */
    private static @NonNull List<Row> forwardedAddresses() {
        Set<Integer> ids = addressForwards();
        if (ids.isEmpty()) {
            return List.of();
        }
        List<Row> forwarded = new ArrayList<>();
        for (Row site : Models.get(SiteModel.class).find().withTrashed().noCache()
                .where(SiteModel.ID.in(List.copyOf(ids))).all()) {
            if (holdsForward(site)) {
                forwarded.add(site);
            }
        }
        return forwarded;
    }

    private static boolean holdsForward(@NonNull Row site) {
        return SiteMoveFacts.of(site, SiteMoveFacts.FORWARD_UNTIL) != null
            || SiteMoveFacts.of(site, SiteMoveFacts.FORWARD_TO) != null;
    }

    /**
     * Starts forwarding the moved addresses of the app {@code appId} to the server it landed on, before its sites here
     * are taken out of service, so no request meets neither.
     *
     * @param landed    the other server's word that it landed: its public {@code ipv4} and {@code ipv6}
     * @param hostnames the moved addresses
     * @param addresses what the master did of each, null when it did not say
     * @param settled   the master's settle answer, which reports the TTL in seconds of each repointed name's records
     * @param target    the name of the server the app runs on
     */
    static @NonNull Started start(@NonNull MoveSubject holder, @NonNull Map<String, Object> landed,
                                  @NonNull List<String> hostnames,
                                  @Nullable Map<String, Set<AppMoveRepoints.AddressChange>> addresses,
                                  @NonNull Map<String, Object> settled, @NonNull String target) {
        if (hostnames.isEmpty()) {
            return new Started(null, false);
        }
        Map<String, Integer> ttls;
        try {
            ttls = AppMoveRepoints.ttls(settled);
        } catch (TypedFormatException unreadable) {
            // Read as a master that reports none: each name is forwarded as one nothing repointed.
            Blast.log("MOVE: the master's TTLs of the moved addresses were not read -", unreadable.getMessage());
            ttls = Map.of();
        }
        String here = LinkedServers.ownName();
        String address = landed.get("ipv4") instanceof String v4 && addressOf(v4) != null ? v4
            : landed.get("ipv6") instanceof String v6 && addressOf(v6) != null ? v6 : null;
        if (address == null) {
            return new Started(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_not_forwarded")
                .withArg("here", here).withArg("server", target), false);
        }
        Duration longest = Duration.ZERO;
        for (String hostname : hostnames) {
            Set<AppMoveRepoints.AddressChange> changes = addresses == null ? null : addresses.get(hostname);
            Integer ttl = ttls.get(hostname);
            boolean repointed = changes != null && changes.stream().anyMatch(change -> change.repointed);
            Duration kept = repointed && ttl != null ? Duration.ofSeconds(ttl) : UNPOINTED;
            longest = kept.compareTo(longest) > 0 ? kept : longest;
        }
        Instant until = Now.instant().plus(longest);
        try {
            write(holder, until, address);
            if (holder instanceof MoveSubject.App app) {
                // The containers that moved with it are passed on as long, each on its own record (MovedFollowers).
                for (int follower : MovedFollowers.leavingIds(app.id())) {
                    write(new MoveSubject.App(follower), until, address);
                }
            }
            if (holder instanceof MoveSubject.Address moved) {
                // The addresses that moved with it as they share its names, each at its own path (MovedSharers).
                for (Row sharer : MovedSharers.leaving(moved.id())) {
                    write(new MoveSubject.Address(sharer.get(SiteModel.ID)), until, address);
                }
            }
            schedule(null);
        } catch (RuntimeException unwritten) {
            // It is served there whatever this says: its sites here go as a move without a forward lets them go.
            Blast.log("MOVE: the addresses of", holder, "are not forwarded -", HohenheimViolations.reasonOf(unwritten));
            return new Started(null, false);
        }
        Blast.log("MOVE: the addresses of", holder, "are forwarded to", target, "at", address, "until", until);
        return new Started(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_forwarding").withArg("here", here)
            .withArg("server", target).withArg("until", until), true);
    }

    /** @return whether the record of {@code holder} holds a forward whose end lies ahead: its retire keeps the TLS */
    static boolean forwards(@NonNull MoveSubject holder) {
        Row row = holder.row();
        if (row == null) {
            return false;
        }
        Instant until = switch (holder) {
            case MoveSubject.App app -> row.get(InstanceModel.FORWARD_TO) == null ? null
                : row.get(InstanceModel.FORWARD_UNTIL);
            case MoveSubject.Address address -> SiteMoveFacts.of(row, SiteMoveFacts.FORWARD_TO) == null ? null
                : SiteMoveFacts.forwardUntil(row);
        };
        return until != null && until.isAfter(Now.instant());
    }

    /**
     * Ends the forward of the app {@code appId}, if it holds one: the proxy stops passing its addresses on, the
     * certificates kept here only for them go, and those naming other addresses too lose the moved ones.
     */
    public static void end(int appId) {
        Row app = Models.get(InstanceModel.class).find().withTrashed().noCache()
            .where(InstanceModel.ID.eq(appId)).first();
        if (app == null || app.get(InstanceModel.FORWARD_UNTIL) == null && app.get(InstanceModel.FORWARD_TO) == null) {
            return;
        }
        end(new MoveSubject.App(appId), Models.get(SiteModel.class).find().withTrashed().noCache()
            .where(SiteModel.INSTANCE_ID.eq(appId)).all().stream().map(site -> (Integer) site.get(SiteModel.ID))
            .toList());
    }

    /** {@link #end(int)} of the address of its own {@code siteId}. */
    public static void endAddress(int siteId) {
        Row site = Models.get(SiteModel.class).find().withTrashed().noCache().where(SiteModel.ID.eq(siteId)).first();
        if (site == null || SiteMoveFacts.of(site, SiteMoveFacts.FORWARD_UNTIL) == null
                && SiteMoveFacts.of(site, SiteMoveFacts.FORWARD_TO) == null) {
            return;
        }
        end(new MoveSubject.Address(siteId), List.of(siteId));
    }

    /**
     * The names a forward of this server passes on now: every address of the sites of each forward whose end lies
     * ahead, less a name a living site here took again, read as that forward's end reads its moved names.
     *
     * AIDEV-NOTE: THE fact every writer of certificate rows reads before it touches a row naming one of them: while a
     * name is passed on, its rows stay as they are (MovedSites.retire) and only the forward's end deletes or narrows
     * them, so the daily orphan sweep keeps them (CleanOrphanCertificates) and the renewal look selects none of them,
     * whose HTTP-01 challenge the forward would carry to a server holding no token for it (AcmeService). Costs one
     * read of the forwards ({@link #active()}) and, only while one runs, a few reads of its sites and their addresses;
     * none at all once the timer knows no forward lies ahead. Read it only where a row is about to be touched.
     */
    public static @NonNull Set<String> passedOn() {
        List<Integer> sites = new ArrayList<>();
        for (Forward forward : active()) {
            for (Row site : forward.sites()) {
                sites.add(site.get(SiteModel.ID));
            }
        }
        return Set.copyOf(moved(sites).names());
    }

    /**
     * @return the certificate rows this server keeps only for the names its forwards pass on ({@link #passedOn()}):
     *         their code given up, deleted at the forward's end, a record of no address here; no list names them
     */
    public static @NonNull Set<Integer> keptCertificates() {
        Set<String> passed = passedOn();
        Set<Integer> kept = new HashSet<>();
        if (passed.isEmpty()) {
            return kept;
        }
        for (Row certificate : CertificateCoverage.candidates()) {
            List<String> names = CertificateCoverage.namesOf(certificate);
            if (!names.isEmpty() && passed.containsAll(names)) {
                kept.add(certificate.get(CertificateModel.ID));
            }
        }
        return kept;
    }

    /**
     * What a forward of the addresses of {@code sites} moved, read for its end and for {@link #passedOn()}.
     *
     * @param names  the moved names, lowercased, less those a living site here took again
     * @param spared the certificate rows a site still arriving here made for its own names
     */
    private record Moved(@NonNull Set<String> names, @NonNull Set<Integer> spared) {
    }

    /** @return the names the addresses of {@code sites} moved, as {@link Moved} reads them */
    private static @NonNull Moved moved(@NonNull List<Integer> sites) {
        Set<String> moved = new LinkedHashSet<>();
        if (!sites.isEmpty()) {
            for (Row domain : Models.get(SiteDomainModel.class).find().noCache()
                    .where(SiteDomainModel.SITE_ID.in(sites)).all()) {
                String hostname = domain.get(SiteDomainModel.HOSTNAME);
                if (hostname != null) {
                    moved.add(hostname.toLowerCase(Locale.ROOT));
                }
            }
        }
        // A name a living site here took again keeps every certificate that serves it. A site still arriving took
        // nothing yet (an address moving back lands arriving, and the end runs in its landing's last transaction):
        // the certificates its landing made are its own, and every other row's moved names go as they would.
        Set<Integer> spared = new HashSet<>();
        if (!moved.isEmpty()) {
            List<Row> taken = Models.get(SiteDomainModel.class).find().noCache()
                .where(SiteDomainModel.HOSTNAME.in(List.copyOf(moved))).all();
            List<Integer> holders = taken.stream().map(domain -> (Integer) domain.get(SiteDomainModel.SITE_ID))
                .filter(Objects::nonNull).toList();
            Set<Object> living = new LinkedHashSet<>();
            for (Row site : holders.isEmpty() ? List.<Row>of() : Models.get(SiteModel.class).find().noCache()
                    .where(SiteModel.ID.in(holders)).all()) {
                if (SiteMoveFacts.of(site, SiteMoveFacts.MOVE_FROM) == null) {
                    living.add(site.get(SiteModel.ID));
                } else {
                    spared.addAll(SiteMoveFacts.certificatesMade(site));
                }
            }
            for (Row domain : taken) {
                if (living.contains(domain.get(SiteDomainModel.SITE_ID))) {
                    moved.remove(String.valueOf((Object) domain.get(SiteDomainModel.HOSTNAME))
                        .toLowerCase(Locale.ROOT));
                }
            }
        }
        return new Moved(moved, spared);
    }

    /** Ends the forward stored on {@code holder}, whose moved names are the addresses of {@code sites}. */
    private static void end(@NonNull MoveSubject holder, @NonNull List<Integer> sites) {
        Moved moved = moved(sites);
        // A name another forward here still passes on, at another path, keeps its certificates until that one ends.
        List<Integer> others = active().stream().flatMap(forward -> forward.sites().stream())
            .map(site -> (Integer) site.get(SiteModel.ID)).filter(site -> !sites.contains(site)).toList();
        moved.names().removeAll(moved(others).names());
        // One commit: the route the forward answered and the certificates it kept go together, so no reload between
        // them routes a forward without its certificate, and a record read cleared holds no kept certificate.
        Models.get(InstanceModel.class).getResolvedDatasource().withTransaction(transaction -> {
            write(holder, null, null);
            MovedSites.retireCertificates(moved.names(), moved.spared());
        });
        Blast.log("MOVE: the forward of", holder, "ended");
    }

    /** Boot: ends every forward whose end passed while no process ran, and arms the timer for the next one. */
    static void recover() {
        addressForwards();
        endDue();
    }

    /**
     * The line a read of the app says of its forward, for the record a move away left here.
     *
     * @return line by app key, for the apps among {@code keys} that forward now
     */
    public static @NonNull Map<String, RecordReadLines.Line> lines(@NonNull Collection<String> keys,
                                                                  @NonNull AccessContext access) {
        Map<String, RecordReadLines.Line> lines = new HashMap<>();
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            try {
                ids.add(Integer.valueOf(key));
            } catch (NumberFormatException notAnApp) {
                // A key of no app here says nothing.
            }
        }
        if (ids.isEmpty()) {
            return lines;
        }
        for (Row app : Models.get(InstanceModel.class).find().withTrashed().noCache()
                .where(InstanceModel.ID.in(ids)).where(InstanceModel.FORWARD_UNTIL.gt(Now.instant())).all()) {
            lines.put(String.valueOf((Object) app.get(InstanceModel.ID)), new RecordReadLines.Line("forward",
                access.text(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_forward_line")
                    .withArg("server", InstanceModel.movedToName(app))
                    .withArg("until", app.get(InstanceModel.FORWARD_UNTIL)))));
        }
        return lines;
    }

    /** Stores the forward on its record, a move's own write; its save rebuilds the proxy's routes. */
    private static void write(@NonNull MoveSubject holder, @Nullable Instant until, @Nullable String address) {
        if (until != null) {
            // Under the lock schedule() decides "none ahead" in, so its read never overrules this forward.
            synchronized (MoveForwards.class) {
                anyAhead = true;
            }
        }
        switch (holder) {
            case MoveSubject.App app -> MoveWork.run(app.id(), () -> {
                Row row = Models.get(InstanceModel.class).find().withTrashed().noCache()
                    .where(InstanceModel.ID.eq(app.id())).first();
                if (row != null) {
                    row.set(InstanceModel.FORWARD_UNTIL, until);
                    row.set(InstanceModel.FORWARD_TO, address);
                    Models.get(InstanceModel.class).save(row);
                }
            });
            case MoveSubject.Address site -> {
                Map<String, Object> facts = new HashMap<>();
                facts.put(SiteMoveFacts.FORWARD_UNTIL, until);
                facts.put(SiteMoveFacts.FORWARD_TO, address);
                SiteMoveFacts.write(site.id(), facts);
                if (until != null) {
                    addressForwards().add(site.id());
                }
            }
        }
    }

    /** Ends every forward whose end passed, then arms the timer for the next, or for a retry of one that failed. */
    private static void endDue() {
        ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.APP_MOVE_SETTLE, () -> {
            boolean failed = false;
            for (Row app : Models.get(InstanceModel.class).find().withTrashed().noCache()
                    .where(InstanceModel.FORWARD_UNTIL.lte(Now.instant())).all()) {
                try {
                    end(app.get(InstanceModel.ID));
                } catch (RuntimeException refused) {
                    failed = true;
                    Blast.log("MOVE: the forward of app", app.get(InstanceModel.ID), "did not end -",
                        HohenheimViolations.reasonOf(refused));
                }
            }
            for (Row site : forwardedAddresses()) {
                Instant until = SiteMoveFacts.forwardUntil(site);
                if (until != null && until.isAfter(Now.instant())) {
                    continue;
                }
                try {
                    endAddress(site.get(SiteModel.ID));
                } catch (RuntimeException refused) {
                    failed = true;
                    Blast.log("MOVE: the forward of address", site.get(SiteModel.ID), "did not end -",
                        HohenheimViolations.reasonOf(refused));
                }
            }
            // A forward whose end failed routes nothing already (RouteEntry.until): its record is retried later.
            schedule(failed ? END_RETRY.nextAt(FAILED_SWEEPS.incrementAndGet()) : null);
            if (!failed) {
                FAILED_SWEEPS.set(0);
            }
        });
    }

    /**
     * Arms the timer for the nearest end of a forward still ahead, or {@code retryAt} when that comes first,
     * replacing the one armed before.
     */
    private static synchronized void schedule(@Nullable Instant retryAt) {
        Row next = Models.get(InstanceModel.class).find().withTrashed().noCache()
            .where(InstanceModel.FORWARD_UNTIL.gt(Now.instant()))
            .orderBy(InstanceModel.FORWARD_UNTIL, SortOrder.ASC).first();
        Instant due = next == null ? null : next.get(InstanceModel.FORWARD_UNTIL);
        for (Row site : forwardedAddresses()) {
            Instant until = SiteMoveFacts.forwardUntil(site);
            if (until != null && until.isAfter(Now.instant()) && (due == null || until.isBefore(due))) {
                due = until;
            }
        }
        // What this read found: a start writes its forward before it schedules, so its own call reads it here.
        anyAhead = due != null;
        if (retryAt != null && (due == null || retryAt.isBefore(due))) {
            due = retryAt;
        }
        ScheduledJob armed = due == null ? null : ENDS.get().scheduleAt(MoveForwards::endDue, due);
        ScheduledJob previous = NEXT_END.getAndSet(armed);
        if (previous != null) {
            previous.cancel();
        }
    }

    /** @return the address literal as an address, null for anything else: a forward never resolves a name */
    private static @Nullable InetAddress addressOf(@Nullable String literal) {
        byte[] bytes = literal == null ? null : IpRanges.parseLiteral(IpRanges.stripBrackets(literal.trim()));
        if (bytes == null) {
            return null;
        }
        try {
            return InetAddress.getByAddress(bytes);
        } catch (UnknownHostException impossible) {
            return null;
        }
    }
}
