package be.elevenways.hohenheim.server.proxy;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.ReleasedRouteClaimModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.cms.SubjectTag;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.server.PermissionResolver;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.RemoveFromDatasource;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Accountability;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * THE release quarantine: remembers which owner gave up a route claim, and refuses a
 * DIFFERENT owner's claim on the same route for {@code security.release_quarantine_days}.
 *
 * AIDEV-NOTE: this exists because a released hostname is not a free hostname. A tenant that
 * served shop.example.com through hohenheim points a CNAME at us from a zone WE DO NOT HOST;
 * deleting the site does not retract that CNAME. If the next claimant is somebody else, the
 * still-live CNAME delivers the first tenant's visitors to the second tenant's content --
 * ordinary subdomain takeover. Refusing the claim is the ONLY lever available, because the
 * dangling pointer is outside our control.
 *
 * AIDEV-NOTE: every ledger write MUST happen on a beforeWrite/beforeRemove tier, never
 * afterSave. zenit-auth's RecordGrantCleanup revokes a deleted record's grants from an
 * AFTER_SAVE hook (RecordGrantCleanup.java:69, fired by Schema at :707); the route restamp
 * is a beforeWrite hook (SiteResource.java:200, fired at :693). Writing the ledger after the
 * save therefore races grant cleanup on pure registration order, captures an EMPTY subject
 * set, and every released hostname looks operator-owned -- the quarantine then never fires
 * for the exact tenant case it exists for, with every test still green. A test that asserts
 * only the refusal cannot see this; assert the STORED subject set.
 *
 * AIDEV-NOTE: re-saving a still-trashed row RE-FIRES grant cleanup and a restore never
 * resurrects grants, so the owner set is only knowable on a site's FIRST release. {@link #record}
 * is therefore idempotent-on-first-write PER SITE (that site's active row wins) and rows are
 * INSERT-only -- there is no update path that could overwrite a real owner with an empty set.
 * A release by ANOTHER site is ledgered beside the first, and a claim must pass every active row
 * on its key: otherwise a site that held the route before the latest holder would pass as "the
 * releasing site" and take back a route someone else served since.
 */
public final class ReleasedClaims {

    private ReleasedClaims() {
    }

    /** @return the configured quarantine window in days; 0 or less means disabled */
    public static int windowDays() {
        Integer days = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Security.RELEASE_QUARANTINE_DAYS);
        return days != null ? days : 0;
    }

    /**
     * Record that a domain row gave up the claim it was holding.
     *
     * Rows that hold NO claim record nothing: that is what makes every release path
     * idempotent on re-entry (a second save of an already-trashed site finds null keys) and
     * what keeps the three internal, same-owner releases out of the ledger -- RouteClaims'
     * intra-site swap and same-site duplicate loser both run on the claim-writing side, and
     * the migration backfill writes claims rather than releasing them.
     *
     * @param domain the STORED domain row as it was before the release
     */
    public static void recordReleaseOf(@Nullable Row domain) {
        if (domain == null) {
            return;
        }
        String key = domain.get(SiteDomainModel.LIVE_ROUTE_KEY);
        Integer siteId = domain.get(SiteDomainModel.SITE_ID);
        if (key == null || siteId == null) {
            return;
        }
        Object matchType = domain.get(SiteDomainModel.MATCH_TYPE);
        record(key, String.valueOf(domain.get(SiteDomainModel.HOSTNAME)),
            matchType != null ? String.valueOf(matchType) : null, siteId);
    }

    /** Record the release of every claim currently held by one site's domain rows. */
    public static void recordReleaseOfSite(int siteId) {
        for (Row domain : Models.get(SiteDomainModel.class).find()
                .where(SiteDomainModel.SITE_ID.eq(siteId))
                .and(SiteDomainModel.LIVE_ROUTE_KEY.isNotNull()).all()) {
            recordReleaseOf(domain);
        }
    }

    /**
     * Record the release of every claim the rows a pending DELETE will remove are holding.
     *
     * AIDEV-NOTE: a remove hook fires ONCE for the whole delete with a criteria-only context
     * whose row is null, so the doomed rows come from the context's own capture of the pending
     * delete ({@link RemoveFromDatasource#eachDoomedRow}). This is a beforeRemove hook and
     * needs no after-hook partner: it only READS what the delete is about to remove, and its
     * ledger insert rolls back with the delete's transaction.
     */
    public static void recordReleaseOfDoomedRows(@NonNull RemoveFromDatasource context) {
        context.eachDoomedRow(ReleasedClaims::recordReleaseOf);
    }

    /**
     * Write one ledger row, unless the releasing site already holds an ACTIVE row on the key --
     * a site's first release inside a window is its authoritative one.
     */
    private static void record(@NonNull String key, @NonNull String hostname,
                               @Nullable String matchType, int siteId) {
        if (windowDays() <= 0) {
            // Quarantine disabled: recording releases nobody will ever read is not free,
            // and a re-enabled window must not suddenly quarantine on stale history.
            return;
        }
        for (Row active : activeClaimsFor(key)) {
            if (Objects.equals(active.get(ReleasedRouteClaimModel.FORMER_SITE_ID), siteId)) {
                return;
            }
        }
        Set<String> subjects = HohenheimAccess.manageSubjectsOf(siteId);
        Model ledger = Models.get(ReleasedRouteClaimModel.class);
        Row row = ledger.createEmptyRow();
        row.set(ReleasedRouteClaimModel.CLAIM_KEY, key);
        row.set(ReleasedRouteClaimModel.HOSTNAME, hostname);
        // The claim key omits match type on purpose, so the ledger has to carry it: a
        // released regex is otherwise indistinguishable from a hostname that looks like one.
        row.set(ReleasedRouteClaimModel.MATCH_TYPE, matchType);
        row.set(ReleasedRouteClaimModel.FORMER_SITE_ID, siteId);
        // Unreadable grants become an UNMATCHABLE owner marker, never an empty set: an
        // empty set reads as "operator-owned" and would hand the hostname to anyone.
        row.set(ReleasedRouteClaimModel.FORMER_SUBJECTS,
            subjects != null ? join(subjects) : "unknown:unreadable");
        row.set(ReleasedRouteClaimModel.RELEASED_AT, Now.instant());
        ledger.save(row);
    }

    /**
     * The quarantine decision for a claim; who may take a route back is {@link #allows}.
     *
     * AIDEV-NOTE: the quarantine is a question about hostname SETS, exactly like the live
     * conflict scan (HostnamePatterns) -- never about claim-key equality. A wildcard row
     * routes a released exact hostname just as completely as an exact row does while
     * spelling a DIFFERENT key, so a key-only check leaves the whole takeover open through
     * one glob: release shop.example.com, claim *.example.com, and the dangling CNAME lands
     * on the new tenant. The exact key stays an INDEXED lookup and answers first; only when
     * it does not refuse does the overlap tier walk the ACTIVE ledger rows (bounded by the
     * window, and far smaller than the site/domain scans that already ran).
     *
     * AIDEV-NOTE: the set question includes the REGEX tier. A regex row spells a claim key
     * nothing can equal and carries no glob to walk, and for a released hostname "the regex
     * tier is consulted last" bounds nothing -- last is first when no other tier claims the
     * host. Both directions are decided by running the pattern over the concrete hostname
     * (HostnamePatterns.intersect), which is why the ledger stores the released row's match
     * type: the claim key deliberately does not carry one.
     *
     * @param matchType the pending row's match type; the RELEASED side is described by its
     *                  own stored match type, falling back to its hostname's shape for rows
     *                  ledgered before M076
     * @return the ledger row refusing this claim, or null when the claim is allowed
     */
    public static @Nullable Row refusalFor(@NonNull String claimKey, @Nullable String matchType,
                                           int claimantSiteId) {
        Set<String> claimant = HohenheimAccess.manageSubjectsOf(claimantSiteId);
        for (Row active : activeClaimsFor(claimKey)) {
            if (!allows(active, claimant, claimantSiteId)) {
                return active;
            }
        }
        return overlapRefusal(claimKey, matchType, claimant, claimantSiteId);
    }

    /**
     * Whether a claimant may take a released route back: the site that released it always may, the same owner always
     * may, and a grant-free site (a tenant's brand new one, or an operator's) is judged on the ACTOR.
     *
     * AIDEV-NOTE: the releasing site itself is never "another owner": a site trashed and then restored serves what it
     * served, for the hostname it held, so no dangling pointer reaches someone else's content. Its subjects cannot
     * say so, because the trash revoked its grants (RecordGrantCleanup) and a restore never resurrects them: judged by
     * subjects, an operator restoring a customer's site was refused "released by another owner". The rule answers for
     * ONE row: a site another site took the route from since has that site's release row to pass too (refusalFor).
     *
     * AIDEV-NOTE: an EMPTY claimant set means "no manage grants YET", which is both the
     * operator case and a tenant whose fresh site has not been granted anything yet (a
     * site's grant is applied AFTER the record exists). It may therefore never satisfy
     * "different owner" on its own -- the ACTOR is checked against the former subjects too,
     * so a tenant re-claiming through a new site is allowed while a stranger is not. Without
     * that lane, tenant self-service site creation would lock every tenant out of its own
     * released hostnames.
     */
    private static boolean allows(@NonNull Row claim, @Nullable Set<String> claimant, int claimantSiteId) {
        if (Objects.equals(claim.get(ReleasedRouteClaimModel.FORMER_SITE_ID), claimantSiteId)) {
            return true;
        }
        Set<String> former = parse(claim.get(ReleasedRouteClaimModel.FORMER_SUBJECTS));
        if (claimant != null && claimant.equals(former)) {
            return true;
        }
        return (claimant == null || claimant.isEmpty()) && actorIsAmong(former);
    }

    /**
     * The first active claim whose route INTERSECTS this one and whose former owner is not
     * the claimant. Path and listener set must match the way the live scan compares them --
     * a different path or a disjoint listener set is a genuinely different route.
     */
    private static @Nullable Row overlapRefusal(@NonNull String claimKey,
                                                @Nullable String matchType,
                                                @Nullable Set<String> claimant, int claimantSiteId) {
        int days = windowDays();
        if (days <= 0) {
            return null;
        }
        String hostname = RouteClaims.hostnameOf(claimKey);
        String path = RouteClaims.pathOf(claimKey);
        List<String> listeners = RouteClaims.listenersOf(claimKey);
        for (Row claim : Models.get(ReleasedRouteClaimModel.class).find()
                .where(ReleasedRouteClaimModel.RELEASED_AT
                    .gte(Now.instant().minus(Duration.ofDays(days))))
                .orderBy(ReleasedRouteClaimModel.RELEASED_AT, SortOrder.DESC)
                .orderBy(ReleasedRouteClaimModel.ID, SortOrder.DESC).all()) {
            String releasedKey = claim.get(ReleasedRouteClaimModel.CLAIM_KEY);
            if (releasedKey == null || releasedKey.equals(claimKey)) {
                // The identical key was already judged, by the indexed lookup above.
                continue;
            }
            if (!Objects.equals(path, RouteClaims.pathOf(releasedKey))
                || !ListenerAddressMatcher.overlap(listeners, RouteClaims.listenersOf(releasedKey))
                || !HostnamePatterns.intersect(hostname, matchType,
                    RouteClaims.hostnameOf(releasedKey),
                    claim.get(ReleasedRouteClaimModel.MATCH_TYPE))) {
                continue;
            }
            if (!allows(claim, claimant, claimantSiteId)) {
                return claim;
            }
        }
        return null;
    }

    /** @return whole days left on a quarantine row, at least 1 while it is still active */
    public static long remainingDays(@NonNull Row claim) {
        Instant releasedAt = claim.get(ReleasedRouteClaimModel.RELEASED_AT);
        if (releasedAt == null) {
            return windowDays();
        }
        long left = Duration.between(Now.instant(), releasedAt.plus(Duration.ofDays(windowDays())))
            .toDays();
        return Math.max(1, left + 1);
    }

    /**
     * The ledger rows still inside the window for a key, newest first -- an INDEXED lookup on the
     * claim key, never a scan (the two conflict scans beside this already walk every site
     * and every domain row per write; this must not add a third).
     */
    private static @NonNull List<Row> activeClaimsFor(@NonNull String claimKey) {
        int days = windowDays();
        if (days <= 0) {
            return List.of();
        }
        return Models.get(ReleasedRouteClaimModel.class).find()
            .where(ReleasedRouteClaimModel.CLAIM_KEY.eq(claimKey))
            .and(ReleasedRouteClaimModel.RELEASED_AT.gte(Now.instant().minus(Duration.ofDays(days))))
            .orderBy(ReleasedRouteClaimModel.RELEASED_AT, SortOrder.DESC)
            .orderBy(ReleasedRouteClaimModel.ID, SortOrder.DESC)
            .all();
    }

    /**
     * Whether the principal performing this write is one of the former owner's subjects.
     *
     * AIDEV-NOTE: a caller is judged by the subjects its grants are read through (PermissionResolver.grantSubjects),
     * never its account's own walk: at a project's door an account is only that project's member, so it never takes
     * back a route a project it belongs to elsewhere released. Work with no caller is judged by its attributed account.
     */
    private static boolean actorIsAmong(@NonNull Set<String> former) {
        if (former.isEmpty()) {
            return false;
        }
        try {
            for (PermissionResolver.Subject subject : actorSubjects()) {
                if (former.contains(new SubjectTag(subject.type(), subject.id()).token())) {
                    return true;
                }
            }
        } catch (RuntimeException unreadable) {
            // No auth layer (tools, minimal tests) or an unreadable grant store: fail closed.
            return false;
        }
        return false;
    }

    /**
     * @return the subjects the acting caller's grants are read through, with each group whose things its rights
     *         manage (a project's Manager through rights: the only role storing manage), or its attributed account's
     *         walk
     */
    private static @NonNull List<PermissionResolver.Subject> actorSubjects() {
        ExecutionIdentity identity = ExecutionIdentity.current();
        AccessContext caller = identity == null ? null
            : identity.onBehalfOfCaller() != null ? identity.onBehalfOfCaller() : ExecutionIdentity.currentCaller();
        if (caller != null) {
            PermissionResolver.Holding holding = PermissionResolver.holding(caller.principal());
            if (holding == null) {
                return List.of();
            }
            List<PermissionResolver.Subject> subjects = new ArrayList<>(holding.subjects());
            for (UUID group : holding.managedGroups()) {
                subjects.add(new PermissionResolver.Subject(GrantSubjectType.GROUP, group));
            }
            return subjects;
        }
        UUID accountId = Accountability.current().accountId();
        // System/unattended work, or an actor that is no account, has no subject to match: never "the former owner".
        return accountId == null ? List.of() : PermissionResolver.expandSubjects(GrantSubjectType.USER, accountId);
    }

    /** The ONE subject-set packing, shared with the quota bucket keys (HohenheimAccess). */
    private static @NonNull String join(@NonNull Set<String> subjects) {
        return HohenheimAccess.packSubjects(subjects);
    }

    private static @NonNull Set<String> parse(@Nullable Object stored) {
        return HohenheimAccess.parseSubjects(stored);
    }
}
