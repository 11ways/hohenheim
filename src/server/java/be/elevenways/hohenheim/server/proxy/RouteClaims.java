package be.elevenways.hohenheim.server.proxy;

import be.elevenways.hohenheim.ControlPlaneFences;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.zenit.common.orm.datasource.DuplicateKeyException;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.lease.LeaseKeys;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * THE live-route claim: the derived key a domain row holds in
 * {@link SiteDomainModel#LIVE_ROUTE_KEY} while its site actually routes traffic, and the
 * stamp/release pass that keeps that column honest.
 *
 * AIDEV-NOTE: route ownership is a transactionally SERIALIZED claim registry. Every
 * claim-writing path runs its conflict scan and its claim write inside ONE write
 * transaction (SiteModel.save and SiteDomainModel.save declare the wrap; restamp runs
 * inside the site save's transaction), and every claim decision first takes THE claim
 * space's lease until that transaction ends ({@link #serializeClaims}): zenit's
 * {@code Leases.holdUntilTransactionEnds}, which on PostgreSQL makes a rival claim wait
 * until the holder committed (its scan then reads the holder's rows, READ COMMITTED) and
 * on SQLite is the engine's own single-writer transaction. So a scan can never go stale
 * between read and write on either engine. That serialization is what refuses OVERLAPPING
 * claims, in BOTH dimensions a key
 * cannot spell: listener sets (an empty restriction listens everywhere) and hostname sets
 * (an exact host falling under another row's wildcard -- see HostnamePatterns). Overlap-
 * but-not-equal claims spell DIFFERENT keys, so no unique index can refuse them, only the
 * serialized scan can; that is the WHOLE guarantee, and it is why the scan may never move
 * out of the write transaction or ahead of the lease. The UNIQUE index on this
 * column stays as the equality backstop: identical keys are
 * refused by storage itself even if a future writer bypasses the transaction discipline.
 * The releases (ReleasedClaims' three paths) take the same lease, so a quarantine is
 * written before any rival can judge the released name. The scans also produce the
 * specific, localized refusal an operator can act on: they are diagnosis AND, under
 * serialization, the overlap guarantee.
 *
 * AIDEV-NOTE: the claim space is ONE key for the whole installation, not one per hostname:
 * an overlap is a question about SETS (a wildcard against every exact host under it), so no
 * per-name key could put two overlapping claimants on the same lease. Claim writes are rare
 * (an operator editing a site or a domain), so serializing them all costs nothing measurable.
 * The commit is FENCED: zenit pins the lease into the claiming transaction on PostgreSQL (its row stays locked
 * until that transaction ends), so a holder stalled past the lease's TTL still keeps every rival claimant out
 * until it committed or rolled back, and a lease lost before the pin refuses the claim.
 *
 * AIDEV-NOTE: the port ledger (PortLedger/port_allocations) deliberately did NOT reuse
 * this claim-key-column shape: a managed-process port is owned by a process INSTANCE,
 * not a record, so there is no row to hang the column on -- the second spelling of an
 * exclusive claim in this repo is a decided fork, not drift.
 *
 * @author Jelle De Loecker
 */
public final class RouteClaims {

    /**
     * Field separator inside the key. A newline can occur in no part of a route tuple
     * (hostnames, paths and listener lists are all single-line), so the parts can never
     * be re-cut into a different tuple that renders as the same key.
     */
    private static final String SEPARATOR = "\n";

    /** THE claim space every route-claim decision and release serializes on. */
    private static final LeaseKeys.Singleton CLAIM_SPACE = LeaseKeys.singleton(HohenheimIds.id("route_claims"),
        "hohenheim_route_claims");

    private RouteClaims() {
    }

    /**
     * Holds the claim space until the calling thread's write transaction ends, so the claim decision and write that
     * follow exclude every rival claimant on every engine; reentrant, so each hook of one save may ask again.
     *
     * @throws DomainRefusal {@code IN_PROGRESS} when another claimant kept the space past the lease wait
     */
    public static void serializeClaims() {
        ControlPlaneFences.hold(Models.get(SiteDomainModel.class), CLAIM_SPACE.key());
    }

    /** @return the claim space's lease key, which a journey racing another process for it names */
    public static @NonNull String claimSpaceKey() {
        return CLAIM_SPACE.key();
    }

    /**
     * A claim the unique index refused, carrying the contested key -- the driver
     * exception names only the column, and a refusal that cannot name the hostname and
     * the winning site is not a refusal an operator can act on.
     */
    public static final class ClaimConflict extends RuntimeException {

        private final @NonNull String key;

        ClaimConflict(@NonNull String key, @NonNull Throwable cause) {
            super("The live route " + key.replace(SEPARATOR, " | ") + " is already claimed", cause);
            this.key = key;
        }

        public @NonNull String getKey() {
            return this.key;
        }
    }

    /** @return true when this site's domain rows are in the dispatcher's live route table */
    public static boolean isLive(@Nullable Row site) {
        return site != null
            && Boolean.TRUE.equals(site.get(SiteModel.ENABLED))
            && !SiteModel.SOFT_DELETE.isTrashed(site);
    }

    /**
     * THE claim key: the route tuple spelled exactly as the dispatcher resolves it --
     * hostname per {@link SiteDomainModel#canonicalHostname}, path per
     * {@link SiteDispatcher#normalizeRoutePath}, listeners per
     * {@link ListenerAddressMatcher#parse}. Match type is deliberately absent: an exact
     * and a wildcard row spelling the same literal hostname shadow each other in the
     * tiered lookup, so they are one contested route, not two.
     *
     * AIDEV-NOTE: this key spells the LITERAL hostname, so it can only ever arbitrate
     * IDENTICAL routes. Rows whose hostname sets merely INTERSECT (foo.example.com under
     * *.example.com) spell different keys on purpose -- they are refused by the serialized
     * conflict scan in SiteDomainRouteInvariant, never by this key or its unique index.
     *
     * AIDEV-NOTE: a REGEX source folds to lowercase HERE (only here -- the stored pattern
     * keeps its case, see HostnameRegex): matching is case-insensitive, so "^App\." and
     * "^app\." route the SAME hosts and must be ONE claim the unique index can refuse.
     * Metacharacter case folds too (\S and \s spell one key), which can only produce a
     * FALSE conflict -- and a whitespace class in a hostname pattern matches nothing real.
     */
    public static @NonNull String keyOf(@Nullable Object hostname, @Nullable Object matchType,
                                        @Nullable Object path, @Nullable Object listenOn) {
        String matchTypeText = matchType != null ? String.valueOf(matchType) : null;
        String canonicalHostname = SiteDomainModel.canonicalHostname(
            hostname != null ? String.valueOf(hostname) : null, matchTypeText);
        if (canonicalHostname != null && SiteDomainModel.MATCH_REGEX.equals(
                SiteDomainModel.effectiveMatchType(canonicalHostname, matchTypeText))) {
            canonicalHostname = BlastString.lower(canonicalHostname);
        }
        String canonicalPath = SiteDispatcher.normalizeRoutePath(
            path != null ? String.valueOf(path) : null);
        List<String> listeners = ListenerAddressMatcher.parse(
            listenOn != null ? String.valueOf(listenOn) : null);
        return (canonicalHostname != null ? canonicalHostname : "")
            + SEPARATOR + (canonicalPath != null ? canonicalPath : "")
            + SEPARATOR + String.join(",", listeners);
    }

    /** The claim key of a FULLY loaded domain row. */
    public static @NonNull String keyOf(@NonNull Row domain) {
        return keyOf(domain.get(SiteDomainModel.HOSTNAME), domain.get(SiteDomainModel.MATCH_TYPE),
            domain.get(SiteDomainModel.PATH), domain.get(SiteDomainModel.LISTEN_ON));
    }

    /**
     * The claim key of a row about to be written, judged on the values a partial CMS update will end up with.
     *
     * @param stored the persisted domain row, null on a create
     */
    public static @NonNull String keyOfPendingWrite(@NonNull Row domain, @Nullable Row stored) {
        return keyOf(domain.afterWrite(SiteDomainModel.HOSTNAME, stored),
            domain.afterWrite(SiteDomainModel.MATCH_TYPE, stored),
            domain.afterWrite(SiteDomainModel.PATH, stored),
            domain.afterWrite(SiteDomainModel.LISTEN_ON, stored));
    }

    /**
     * Claim or release every route of one site, as the atomic set-based update -- NEVER
     * {@code model.save}, which would re-enter the domain write hook and recompute the key
     * from the site's not-yet-written state.
     *
     * @param siteId The site whose domain rows are being restamped
     * @param live Whether the site will route traffic after the write that triggered this
     * @throws ClaimConflict when another live site already holds one of the routes
     */
    public static void restamp(int siteId, boolean live) {
        serializeClaims();
        Model domains = Models.get(SiteDomainModel.class);
        if (!live) {
            // RELEASE PATH 1 of 3 (the other two are in SiteDomainRouteInvariant): the site stops
            // routing -- soft delete, disable, or a hard delete cascading through.
            // AIDEV-NOTE: the ledger write rides THIS hook (beforeWrite) and may never move
            // to afterSave: zenit-auth's RecordGrantCleanup revokes the deleted site's
            // grants from an afterSave hook, so an afterSave writer would capture an EMPTY
            // owner set and quarantine nothing. See ReleasedClaims. Rows already holding no
            // claim record nothing, which is what makes a re-save of an already-trashed row
            // (which re-fires grant cleanup) incapable of overwriting the real owner.
            ReleasedClaims.recordReleaseOfSite(siteId);
            domains.find().where(SiteDomainModel.SITE_ID.eq(siteId))
                .assign(SiteDomainModel.LIVE_ROUTE_KEY, null)
                .updateAll();
            return;
        }
        List<Row> rows = domains.find().where(SiteDomainModel.SITE_ID.eq(siteId))
            .orderBy(SiteDomainModel.ID, SortOrder.ASC).all();
        Set<String> claimed = new HashSet<>();
        Map<Integer, String> targets = new HashMap<>();
        for (Row domain : rows) {
            String key = keyOf(domain);
            // Lowest id wins a route contested WITHIN one site, exactly like the migration
            // heal: a same-site duplicate must not lock the site out of every future save.
            targets.put(domain.get(SiteDomainModel.ID), claimed.add(key) ? key : null);
        }
        // Release before claiming, in two passes: a site that SWAPS two hostnames would
        // otherwise collide with its own outgoing key halfway through the rewrite.
        for (Row domain : rows) {
            Integer id = domain.get(SiteDomainModel.ID);
            if (!Objects.equals(targets.get(id), domain.get(SiteDomainModel.LIVE_ROUTE_KEY))) {
                write(domains, id, null);
            }
        }
        for (Row domain : rows) {
            Integer id = domain.get(SiteDomainModel.ID);
            String target = targets.get(id);
            if (target != null && !Objects.equals(target, domain.get(SiteDomainModel.LIVE_ROUTE_KEY))) {
                write(domains, id, target);
            }
        }
    }

    private static void write(@NonNull Model domains, @NonNull Integer domainId, @Nullable String key) {
        try {
            domains.find().where(SiteDomainModel.ID.eq(domainId))
                .assign(SiteDomainModel.LIVE_ROUTE_KEY, key)
                .updateAll();
        } catch (DuplicateKeyException conflict) {
            throw new ClaimConflict(key != null ? key : "", conflict);
        }
    }

    /**
     * The SITE currently holding a claim key, for the refusal message (which decides for
     * itself whether the reader may learn its name).
     *
     * @return the owning site, or null when the winner vanished between the refusal and
     *         this lookup
     */
    public static @Nullable Row holderSiteOf(@NonNull String key) {
        Row domain = Models.get(SiteDomainModel.class).find()
            .where(SiteDomainModel.LIVE_ROUTE_KEY.eq(key)).first();
        if (domain == null) {
            return null;
        }
        return Models.get(SiteModel.class).findById(domain.get(SiteDomainModel.SITE_ID));
    }

    /** The hostname a claim key was built from, for the refusal message. */
    public static @NonNull String hostnameOf(@NonNull String key) {
        return partOf(key, 0);
    }

    /**
     * The canonical route path a claim key was built from, null for the catch-all -- so a
     * released claim can be compared to a pending one on the two components that are not
     * the hostname (the hostname itself is a SET question, see HostnamePatterns).
     */
    public static @Nullable String pathOf(@NonNull String key) {
        String path = partOf(key, 1);
        return path.isEmpty() ? null : path;
    }

    /** The listener restriction a claim key was built from; empty means every address. */
    public static @NonNull List<String> listenersOf(@NonNull String key) {
        return ListenerAddressMatcher.parse(partOf(key, 2));
    }

    private static @NonNull String partOf(@NonNull String key, int index) {
        String[] parts = key.split(SEPARATOR, -1);
        return index < parts.length ? parts[index] : "";
    }
}
