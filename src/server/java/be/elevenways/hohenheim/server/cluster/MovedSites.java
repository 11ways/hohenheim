package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.AccessListModel;
import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.FreeNames;
import be.elevenways.hohenheim.model.ProtectedPathModel;
import be.elevenways.hohenheim.model.SiteAuthProviderModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.SiteRedirectModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.auth.OperatorTrustedWrites;
import be.elevenways.hohenheim.server.auth.SiteAuthGates;
import be.elevenways.hohenheim.server.cms.SiteOperationHandlers;
import be.elevenways.hohenheim.server.cms.SiteWrites;
import be.elevenways.hohenheim.server.dns.DnsClaimReleases;
import be.elevenways.hohenheim.server.instance.MoveWork;
import be.elevenways.hohenheim.server.instance.SiteMoveFacts;
import be.elevenways.hohenheim.server.tls.CertificateCoverage;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.typed.Tree;
import be.elevenways.protoblast.common.typed.TypedFormatException;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * What a move between servers carries of the sites it moves (those serving the app, or the address of its own that
 * moves): the sites, their addresses, the certificates those are served with, their redirects, their protected
 * paths and what guards them, each keeping its code.
 *
 * AIDEV-NOTE: every column a row stores travels (Schema.getFields), but its id, its timestamps, the keys renumbered
 * on the other server and the bookkeeping that server stamps itself (a site's quota bucket); a column added to one of
 * these models travels without an edit here. An encrypted column travels as its plaintext inside the move's
 * encrypted archive and is encrypted again by the receiving server's keyring at its save. Its
 * trusted-target mark travels as the reach this server gives it (OperatorTrustedWrites.carriedMark), never as the
 * mover's rank. A site's move facts (SiteMoveFacts) are this server's, never the copy's. Redirects, protected paths
 * and access lists are carried only to a server that says it takes them ({@link #CARRIES} in its ticket), so an older
 * one never drops them in silence.
 *
 * AIDEV-NOTE: what guards a site or a path moves with it, or the move does not start. An access list that only the
 * moving sites and their paths name (no other site here, trashed ones included, and no other path:
 * {@link #namedOnlyBy}) moves along: its record, its rules in their order and nesting, their data as stored (a signed
 * link's secrets, the old one in its grace time too, encrypted again there; a password's hash), its shared flag and
 * their codes; a tenant's grant on it does not follow (the record is the operator's there, as every landed record is,
 * docs/cluster.md). Which lists move along is decided once, while the move holds its record, and stored on it before
 * the carry that is sent is made from it ({@link #carryHeld}, SiteMoveFacts.MOVE_ACCESS_LISTS); while that move
 * goes on here they are held still (SiteMoveFacts.listRefusal); once it landed, the retire deletes exactly those here
 * with their rules, and the leftover holds no guard ({@link #retireGuards}): a list holds secrets and has no trash, and
 * the leftover is never restored. A list other
 * records here name too stays here: the moving site or path lands on the list of the same name there, as a backup
 * target is found there by its name, and a move to a server holding no list of that name is refused before anything
 * changes, naming it: the plan names the lists ({@link #ACCESS_LISTS}) and the ticket answers which of those that
 * server lacks ({@link #ACCESS_LISTS_LACKING}), so no server learns another's other list names; a server holding
 * several of a name refuses the ticket ({@link #namesakesAmbiguous}). A sign-in provider (a site's own, or one a
 * moving rule names) holds an outside party's client secret and lands on its namesake there the same way
 * ({@link #AUTH_PROVIDERS}, {@link #AUTH_PROVIDERS_LACKING}). A reference to a record missing here travels as false,
 * which no name equals: refused before the other server is asked for a ticket ({@link #guardMissing}), never landed
 * open. To a server of a build before access lists moved, the carry goes without them ({@link #landedBy}): a path
 * lands on the namesake as that build lands it, and a
 * site with a guard of its own is refused. From a source of such a build, a site marked "@left_behind" is refused
 * ({@link #refuseUnguarded}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class MovedSites {

    /** The ticket answer's key naming what of a site the server lands beside its record, names and certificates. */
    static final String CARRIES = "carries";

    /** The plan's key listing the names of the access lists the carried sites and protected paths are guarded by. */
    static final String ACCESS_LISTS = "access_lists";

    /** The ticket answer's key listing which of the lists the plan named the receiving server holds none of. */
    static final String ACCESS_LISTS_LACKING = "access_lists_lacking";

    /** The plan's key listing the names of the sign-in providers the carried sites and rules sign visitors in with. */
    static final String AUTH_PROVIDERS = "auth_providers";

    /** The ticket answer's key listing which of the providers the plan named the receiving server holds none of. */
    static final String AUTH_PROVIDERS_LACKING = "auth_providers_lacking";

    /**
     * The plan's key listing the names of the access lists that move along, bound there by key, never by name: the
     * other server judges a namesake only for the names the plan lists beside them ({@link #namesakesAmbiguous}).
     */
    static final String ACCESS_LISTS_MOVING = "access_lists_moving";

    /**
     * Test seam: false carries the sites as a build before what guards them moved did: no list, rule or provider,
     * each site guarded by one of its own marked "@left_behind", which this build refuses to land.
     */
    static volatile boolean sendsGuards = true;

    /** A site's or a protected path's wire key naming its access list here, which a namesake there may guard it by. */
    private static final String LIST = "@access_list";

    /** A site's or a protected path's wire key naming the key of its access list here when that list moves along. */
    private static final String LIST_KEY = "@access_list_key";

    /** A site's or an access rule's wire key naming its sign-in provider here, which its namesake there replaces. */
    private static final String PROVIDER = "@auth_provider";

    /**
     * What this build lands beside a site's record, names and certificates, as its ticket answers it; each is also
     * the carry's key of those records, but for the last, {@link #SHARERS}.
     */
    static final List<String> CARRIED = List.of("redirects", "protected_paths", "access_lists", "sharers");

    /** The carry's key of the access lists that move along. */
    static final String LISTS = CARRIED.get(2);

    /**
     * The carry's and the plan's key of the codes of the addresses of their own that go along with the one the move
     * was asked for, as they serve its names too (MovedSharers); none, and no key, for an address that shares none.
     */
    static final String SHARERS = CARRIED.get(3);

    /** The plan's key of what each moved name routes ({@link #routes}). */
    static final String ROUTES = "routes";

    /** The plan's key of the slugs a visitor's permission may be named by ({@link #guardedSlugs}). */
    static final String SLUGS = "slugs";

    /** A site's wire key naming the slug it gave up where another address holds it (SiteMoveFacts.OWN_SLUG). */
    private static final String OWN_SLUG = "@own_slug";

    /** The landed answer's key of the slug each landed site has there, by its code ({@link #landedSlugs}). */
    static final String LANDED_SLUGS = "landed_slugs";

    /** The carry's key of the rules of the access lists that move along, parents before their children. */
    private static final String RULES = "access_rules";

    private static final Set<String> SITE_KEPT_HERE = Set.of("id", "created_at", "updated_at", "deleted_at",
        SiteModel.INSTANCE_ID.getName(), SiteModel.ACCESS_LIST_ID.getName(), SiteModel.AUTH_PROVIDER_ID.getName(),
        SiteModel.QUOTA_BUCKET.getName());

    private static final Set<String> DOMAIN_KEPT_HERE = Set.of("id", "created_at", "updated_at", "deleted_at",
        SiteDomainModel.SITE_ID.getName(), SiteDomainModel.CERTIFICATE_ID.getName());

    private static final Set<String> CERTIFICATE_KEPT_HERE = Set.of("id", "created_at", "updated_at", "deleted_at");

    private static final Set<String> REDIRECT_KEPT_HERE = Set.of("id", "created_at", "updated_at",
        SiteRedirectModel.SITE_ID.getName());

    private static final Set<String> PATH_KEPT_HERE = Set.of("id", "created_at", "updated_at",
        ProtectedPathModel.SITE_ID.getName(), ProtectedPathModel.ACCESS_LIST_ID.getName());

    private static final Set<String> LIST_KEPT_HERE = Set.of("id", "created_at", "updated_at");

    /** A rule's search text is derived at its save there (AccessRuleModel), so it is not carried. */
    private static final Set<String> RULE_KEPT_HERE = Set.of("id", "created_at", "updated_at",
        AccessRuleModel.ACCESS_LIST_ID.getName(), AccessRuleModel.PARENT_ID.getName(),
        AccessRuleModel.SEARCH_TEXT.getName());

    private static final MoveWork.Coded SITES = new MoveWork.Coded(SiteModel.CODE, Models.get(SiteModel.class),
        MovedSites::siteInTrash, site -> HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_holder_site")
            .withArg("name", String.valueOf((Object) site.get(SiteModel.NAME))));

    private static final MoveWork.Coded ADDRESSES = new MoveWork.Coded(SiteDomainModel.CODE,
        Models.get(SiteDomainModel.class), domain -> {
            Row site = Models.get(SiteModel.class).find().withTrashed().noCache()
                .where(SiteModel.ID.eq(domain.get(SiteDomainModel.SITE_ID))).first();
            return site == null || siteInTrash(site);
        }, domain -> HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_holder_address")
            .withArg("name", String.valueOf((Object) domain.get(SiteDomainModel.HOSTNAME))));

    /** A certificate has no trash: a retired one is deleted for good, and only a gone one's code is taken. */
    private static final MoveWork.Coded CERTIFICATES = new MoveWork.Coded(CertificateModel.CODE,
        Models.get(CertificateModel.class), certificate -> false, certificate -> HohenheimMicrocopy.INSTANCE_MIGRATE
            .of("move_server_holder_certificate").withArg("name", String.valueOf((Object) certificate.get(
                CertificateModel.NICE_NAME))));

    private static final MoveWork.Coded REDIRECTS = new MoveWork.Coded(SiteRedirectModel.CODE,
        Models.get(SiteRedirectModel.class), redirect -> siteGoneOrTrashed(redirect.get(SiteRedirectModel.SITE_ID)),
        redirect -> HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_holder_redirect")
            .withArg("name", String.valueOf((Object) redirect.get(SiteRedirectModel.FROM_PATH))));

    private static final MoveWork.Coded PATHS = new MoveWork.Coded(ProtectedPathModel.CODE,
        Models.get(ProtectedPathModel.class), path -> siteGoneOrTrashed(path.get(ProtectedPathModel.SITE_ID)),
        path -> HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_holder_protected_path")
            .withArg("name", String.valueOf((Object) path.get(ProtectedPathModel.PATH))));

    /** An access list has no trash: a moved one is deleted for good here, and only a gone one's code is taken. */
    private static final MoveWork.Coded LIST_CODES = new MoveWork.Coded(AccessListModel.CODE,
        Models.get(AccessListModel.class), list -> false, list -> HohenheimMicrocopy.INSTANCE_MIGRATE
            .of("move_server_holder_access_list").withArg("name", String.valueOf((Object) list.get(
                AccessListModel.NAME))));

    private static final MoveWork.Coded RULE_CODES = new MoveWork.Coded(AccessRuleModel.CODE,
        Models.get(AccessRuleModel.class), rule -> false, rule -> HohenheimMicrocopy.INSTANCE_MIGRATE
            .of("move_server_holder_access_rule").withArg("name", RecordCodes.nameUnjudged(AccessRuleModel.MODEL_ID,
                String.valueOf((Object) rule.get(AccessRuleModel.ID)))));

    private MovedSites() {
    }

    /** @return the sites serving the app, as a move's plan reads them before anything is held */
    static @NonNull Map<String, Object> carry(int appId) {
        return carry(liveSites(appId), null);
    }

    /**
     * @return the address of its own {@code siteId} as a move's plan reads it before anything is held, with those that
     *         go along with it ({@link MovedSharers#along})
     */
    static @NonNull Map<String, Object> carrySite(int siteId) {
        Row site = StoredRows.byId(Models.get(SiteModel.class), siteId);
        return site == null ? carry(List.of(), null) : carryGroup(MovedSharers.group(site, MovedSharers.along(site)),
            null);
    }

    /** @return the carry of addresses of their own that move as one, the one the move was asked for first */
    private static @NonNull Map<String, Object> carryGroup(@NonNull List<Row> group,
                                                           @Nullable Collection<Integer> stored) {
        Map<String, Object> carried = carry(group, stored);
        if (group.size() > 1) {
            carried.put(SHARERS, group.stream().skip(1).map(MovedSharers::codeOf).toList());
        }
        return carried;
    }

    /**
     * Stores on the app's sites which access lists its move sends along, decided here once, its sites held by the move
     * (MoveWork.hold), and makes from that set the carry that is sent; its trashed sites, which do not travel, hold
     * no set.
     *
     * @param carries the other server's ticket answer of what it lands ({@link #CARRIES}): one that lands no access
     *                list is sent none, and the set is empty
     */
    static @NonNull Map<String, Object> carryHeld(int appId, @Nullable Object carries) {
        List<Row> sites = liveSites(appId);
        List<Integer> travelling = travelling(sites, carries);
        Set<Integer> live = new HashSet<>(keys(sites));
        MoveWork.run(appId, () -> {
            for (Integer siteId : sitesOf(appId)) {
                Map<String, Object> fact = new HashMap<>();
                fact.put(SiteMoveFacts.MOVE_ACCESS_LISTS, live.contains(siteId) ? travelling : null);
                SiteMoveFacts.write(siteId, fact);
            }
        });
        return carry(sites, travelling);
    }

    /** {@link #carryHeld(int, Object)} of the address of its own {@code siteId} and those that leave with it. */
    static @NonNull Map<String, Object> carryHeldSite(int siteId, @Nullable Object carries) {
        Row site = Objects.requireNonNull(StoredRows.byId(Models.get(SiteModel.class), siteId), "the moving address");
        List<Row> group = MovedSharers.group(site, MovedSharers.leaving(siteId));
        List<Integer> travelling = travelling(group, carries);
        Map<String, Object> fact = new HashMap<>();
        fact.put(SiteMoveFacts.MOVE_ACCESS_LISTS, travelling);
        keys(group).forEach(key -> SiteMoveFacts.write(key, fact));
        return carryGroup(group, travelling);
    }

    /** Takes the set {@link #carryHeld(int, Object)} stored off every site of the app: its move did not leave. */
    static void unhold(int appId) {
        Map<String, Object> fact = new HashMap<>();
        fact.put(SiteMoveFacts.MOVE_ACCESS_LISTS, null);
        MoveWork.run(appId, () -> {
            for (Integer siteId : sitesOf(appId)) {
                SiteMoveFacts.write(siteId, fact);
            }
        });
    }

    /**
     * @return what the move of the app sent, read again from what it stored: its sites holding a travelling set, in
     *         the trash or not (an interrupted retire took them out of service), with that set; the live sites when
     *         none holds one (a move an earlier build started stored none)
     */
    static @NonNull Map<String, Object> carried(int appId) {
        List<Row> sent = new ArrayList<>();
        List<Row> live = new ArrayList<>();
        Set<Integer> travelling = new LinkedHashSet<>();
        for (Row site : Models.get(SiteModel.class).find().withTrashed().noCache()
                .where(SiteModel.INSTANCE_ID.eq(appId)).all()) {
            if (SiteMoveFacts.holdsAccessLists(site)) {
                sent.add(site);
                travelling.addAll(SiteMoveFacts.accessListsOf(site));
            } else if (!SiteModel.SOFT_DELETE.isTrashed(site)) {
                live.add(site);
            }
        }
        return sent.isEmpty() ? carry(live, null) : carry(sent, travelling);
    }

    /** {@link #carried(int)} of the address of its own {@code siteId} and those that left with it, trashed or not. */
    static @NonNull Map<String, Object> carriedSite(int siteId) {
        Row site = StoredRows.byId(Models.get(SiteModel.class), siteId);
        return site == null ? carry(List.of(), null) : carryGroup(MovedSharers.group(site,
            MovedSharers.leaving(siteId)), SiteMoveFacts.holdsAccessLists(site) ? SiteMoveFacts.accessListsOf(site)
            : null);
    }

    private static @NonNull List<Row> liveSites(int appId) {
        return Models.get(SiteModel.class).find().noCache().where(SiteModel.INSTANCE_ID.eq(appId)).all();
    }

    private static @NonNull List<Integer> keys(@NonNull List<Row> sites) {
        return sites.stream().map(site -> (Integer) site.get(SiteModel.ID)).toList();
    }

    /**
     * @return the keys of the access lists that only {@code sites} and their protected paths name here
     *         ({@link #namedOnlyBy}): those that move along with them; none to a server that lands no access list
     *         ({@code carries}), or as a build before they moved sends them ({@link #sendsGuards})
     */
    private static @NonNull List<Integer> travelling(@NonNull List<Row> sites, @Nullable Object carries) {
        if (!takes(carries, LISTS) || !sendsGuards) {
            return List.of();
        }
        return List.copyOf(namedOnlyBy(listsOf(named(sites, new HashMap<>())).keySet(), new HashSet<>(keys(sites))));
    }

    /** @return the keys of the access lists the sites and their paths name; those paths go in {@code pathsOf} */
    private static @NonNull Set<Integer> named(@NonNull List<Row> sites, @NonNull Map<Integer, List<Row>> pathsOf) {
        Set<Integer> named = new LinkedHashSet<>();
        for (Row site : sites) {
            List<Row> paths = Models.get(ProtectedPathModel.class).find().noCache()
                .where(ProtectedPathModel.SITE_ID.eq(site.get(SiteModel.ID))).all();
            pathsOf.put(site.get(SiteModel.ID), paths);
            addKey(named, site.get(SiteModel.ACCESS_LIST_ID));
            paths.forEach(path -> addKey(named, path.get(ProtectedPathModel.ACCESS_LIST_ID)));
        }
        return named;
    }

    /** @return the access lists of those keys that are here, by key */
    private static @NonNull Map<Integer, Row> listsOf(@NonNull Set<Integer> keys) {
        Map<Integer, Row> lists = new LinkedHashMap<>();
        for (Row list : keys.isEmpty() ? List.<Row>of() : Models.get(AccessListModel.class).find().noCache()
                .where(AccessListModel.ID.in(List.copyOf(keys))).all()) {
            lists.put(list.get(AccessListModel.ID), list);
        }
        return lists;
    }

    /**
     * @param stored the keys of the access lists the move stored as sent along, those of them still here moving with
     *               the sites; null to judge which do ({@link #namedOnlyBy}), as a plan does
     * @return the sites, their addresses and certificates, and the redirects and protected paths they have and the
     *         access lists that move with them (those keys only when there are any, so a carry of sites without them
     *         is the shape it always was)
     */
    private static @NonNull Map<String, Object> carry(@NonNull List<Row> sites,
                                                      @Nullable Collection<Integer> stored) {
        List<Integer> siteIds = keys(sites);
        List<Row> domains = siteIds.isEmpty() ? List.of()
            : Models.get(SiteDomainModel.class).find().where(SiteDomainModel.SITE_ID.in(siteIds)).all();
        Set<String> hostnames = new LinkedHashSet<>();
        Map<Integer, Row> certificates = new LinkedHashMap<>();
        List<Map<String, Object>> domainWire = new ArrayList<>();
        for (Row domain : domains) {
            String hostname = domain.get(SiteDomainModel.HOSTNAME);
            Integer certificateId = domain.get(SiteDomainModel.CERTIFICATE_ID);
            Row certificate = certificateId != null
                ? Models.get(CertificateModel.class).findById(certificateId)
                : CertificateCoverage.coveringCertificate(hostname);
            if (certificate != null) {
                certificates.putIfAbsent(certificate.get(CertificateModel.ID), certificate);
            }
            if (hostname != null) {
                hostnames.add(hostname.toLowerCase(Locale.ROOT));
            }
            Map<String, Object> wire = wire(domain, SiteDomainModel.SCHEMA, DOMAIN_KEPT_HERE);
            wire.put("@key", domain.get(SiteDomainModel.ID));
            wire.put("@code", RecordCodes.codeUnjudged(SiteDomainModel.MODEL_ID,
                String.valueOf((Object) domain.get(SiteDomainModel.ID))));
            wire.put("@site", domain.get(SiteDomainModel.SITE_ID));
            wire.put("@certificate", certificateId);
            domainWire.add(wire);
        }
        List<Map<String, Object>> siteWire = new ArrayList<>();
        List<Map<String, Object>> redirectWire = new ArrayList<>();
        List<Map<String, Object>> pathWire = new ArrayList<>();
        Map<Integer, List<Row>> pathsOf = new HashMap<>();
        Map<Integer, Row> lists = listsOf(named(sites, pathsOf));
        Set<Integer> travelling = new LinkedHashSet<>();
        if (stored == null) {
            travelling.addAll(namedOnlyBy(lists.keySet(), new HashSet<>(siteIds)));
        } else {
            stored.stream().filter(lists::containsKey).forEach(travelling::add);
        }
        for (Row site : sites) {
            Map<String, Object> wire = wire(site, SiteModel.SCHEMA, SITE_KEPT_HERE);
            if (wire.containsKey(SiteModel.SETTINGS.getName())) {
                wire.put(SiteModel.SETTINGS.getName(), SiteMoveFacts.without(site.get(SiteModel.SETTINGS)));
            }
            wire.put(SiteModel.TARGET_TRUSTED.getName(), OperatorTrustedWrites.carriedMark(SiteModel.class, site));
            wire.put("@key", site.get(SiteModel.ID));
            wire.put("@code", RecordCodes.codeUnjudged(SiteModel.MODEL_ID, String.valueOf((Object) site.get(
                SiteModel.ID))));
            for (Row path : pathsOf.getOrDefault((Integer) site.get(SiteModel.ID), List.of())) {
                Map<String, Object> part = part(path, ProtectedPathModel.SCHEMA, PATH_KEPT_HERE,
                    ProtectedPathModel.MODEL_ID, path.get(ProtectedPathModel.ID), site.get(SiteModel.ID));
                guard(part, path.get(ProtectedPathModel.ACCESS_LIST_ID), lists, travelling);
                part.put("@site_name", site.get(SiteModel.NAME));
                pathWire.add(part);
            }
            for (Row redirect : Models.get(SiteRedirectModel.class).find().noCache()
                    .where(SiteRedirectModel.SITE_ID.eq(site.get(SiteModel.ID))).all()) {
                redirectWire.add(part(redirect, SiteRedirectModel.SCHEMA, REDIRECT_KEPT_HERE,
                    SiteRedirectModel.MODEL_ID, redirect.get(SiteRedirectModel.ID), site.get(SiteModel.ID)));
            }
            guard(wire, site.get(SiteModel.ACCESS_LIST_ID), lists, travelling);
            wire.put(PROVIDER, providerName(site.get(SiteModel.AUTH_PROVIDER_ID)));
            siteWire.add(wire);
        }
        List<Map<String, Object>> certificateWire = new ArrayList<>();
        for (Row certificate : certificates.values()) {
            Map<String, Object> wire = wire(certificate, CertificateModel.SCHEMA, CERTIFICATE_KEPT_HERE);
            wire.put("@key", certificate.get(CertificateModel.ID));
            wire.put("@code", RecordCodes.codeUnjudged(CertificateModel.MODEL_ID,
                String.valueOf((Object) certificate.get(CertificateModel.ID))));
            // A certificate naming only addresses that move goes with them; one naming others stays here too.
            wire.put("@moves", hostnames.containsAll(CertificateCoverage.namesOf(certificate)));
            certificateWire.add(wire);
        }
        Map<String, Object> carried = new LinkedHashMap<>();
        carried.put("sites", siteWire);
        carried.put("domains", domainWire);
        carried.put("certificates", certificateWire);
        carried.put("hostnames", List.copyOf(hostnames));
        if (!redirectWire.isEmpty()) {
            carried.put(CARRIED.get(0), redirectWire);
        }
        if (!pathWire.isEmpty()) {
            carried.put(CARRIED.get(1), pathWire);
        }
        if (!travelling.isEmpty()) {
            carryLists(carried, lists, travelling);
        }
        carryOwnSlugs(carried, sites, siteWire);
        return sendsGuards ? carried : asEarlierBuild(carried);
    }

    /** @return the carry as a build before what guards a site moved sent it ({@link #sendsGuards}) */
    private static @NonNull Map<String, Object> asEarlierBuild(@NonNull Map<String, Object> carried) {
        Map<String, Object> earlier = new LinkedHashMap<>(carried);
        earlier.remove(LISTS);
        earlier.remove(RULES);
        List<Map<String, Object>> sites = new ArrayList<>();
        for (Map<String, Object> wire : wires(carried, "sites")) {
            Map<String, Object> site = new LinkedHashMap<>(wire);
            site.put("@left_behind", site.remove(LIST) != null | site.remove(PROVIDER) != null);
            site.remove(LIST_KEY);
            sites.add(site);
        }
        earlier.put("sites", sites);
        if (carried.containsKey(CARRIED.get(1))) {
            List<Map<String, Object>> paths = new ArrayList<>();
            for (Map<String, Object> wire : wires(carried, CARRIED.get(1))) {
                Map<String, Object> path = new LinkedHashMap<>(wire);
                path.remove(LIST_KEY);
                paths.add(path);
            }
            earlier.put(CARRIED.get(1), paths);
        }
        return earlier;
    }

    /** Puts the access lists that move along into the carry, each with its rules, parents before their children. */
    private static void carryLists(@NonNull Map<String, Object> carried, @NonNull Map<Integer, Row> lists,
                                   @NonNull Set<Integer> travelling) {
        List<Map<String, Object>> listWire = new ArrayList<>();
        List<Map<String, Object>> ruleWire = new ArrayList<>();
        for (Integer listId : travelling) {
            Map<String, Object> wire = wire(lists.get(listId), AccessListModel.SCHEMA, LIST_KEPT_HERE);
            wire.put("@key", listId);
            wire.put("@code", RecordCodes.codeUnjudged(AccessListModel.MODEL_ID, String.valueOf(listId)));
            listWire.add(wire);
            Map<Object, List<Row>> children = new HashMap<>();
            for (Row rule : Models.get(AccessRuleModel.class).findForAccessList(listId)) {
                children.computeIfAbsent(rule.get(AccessRuleModel.PARENT_ID), parent -> new ArrayList<>()).add(rule);
            }
            List<Row> ordered = new ArrayList<>();
            treeOrder(children, null, ordered);
            for (Row rule : ordered) {
                Map<String, Object> part = wire(rule, AccessRuleModel.SCHEMA, RULE_KEPT_HERE);
                part.put("@key", rule.get(AccessRuleModel.ID));
                part.put("@code", RecordCodes.codeUnjudged(AccessRuleModel.MODEL_ID,
                    String.valueOf((Object) rule.get(AccessRuleModel.ID))));
                part.put("@list", listId);
                part.put("@parent", rule.get(AccessRuleModel.PARENT_ID));
                if (AccessRuleModel.TYPE_AUTH_PROVIDER.equals(rule.get(AccessRuleModel.TYPE))) {
                    part.put(PROVIDER, providerName(RawValues.parsedInt(AccessRuleModel.dataOf(rule).get(
                        AccessRuleModel.PROVIDER_ID.getName()))));
                }
                ruleWire.add(part);
            }
        }
        carried.put(LISTS, listWire);
        carried.put(RULES, ruleWire);
    }

    /** Adds the rules under {@code parent} to {@code ordered}, each followed by its own, in their order. */
    private static void treeOrder(@NonNull Map<Object, List<Row>> children, @Nullable Object parent,
                                  @NonNull List<Row> ordered) {
        for (Row rule : children.getOrDefault(parent, List.of())) {
            ordered.add(rule);
            treeOrder(children, rule.get(AccessRuleModel.ID), ordered);
        }
    }

    /**
     * @return those of {@code lists} that no site here but {@code sites} names (trashed ones included: a restore would
     *         bring one back) and no protected path but theirs; every reader of a list reads it through these two
     *         columns and its own rules
     */
    static @NonNull Set<Integer> namedOnlyBy(@NonNull Collection<Integer> lists, @NonNull Set<Integer> sites) {
        Set<Integer> only = new LinkedHashSet<>(lists);
        if (only.isEmpty()) {
            return only;
        }
        List<Integer> asked = List.copyOf(only);
        for (Row site : Models.get(SiteModel.class).find().withTrashed().noCache()
                .where(SiteModel.ACCESS_LIST_ID.in(asked)).all()) {
            if (!sites.contains((Integer) site.get(SiteModel.ID))) {
                only.remove((Integer) site.get(SiteModel.ACCESS_LIST_ID));
            }
        }
        for (Row path : Models.get(ProtectedPathModel.class).find().noCache()
                .where(ProtectedPathModel.ACCESS_LIST_ID.in(asked)).all()) {
            if (!sites.contains((Integer) path.get(ProtectedPathModel.SITE_ID))) {
                only.remove((Integer) path.get(ProtectedPathModel.ACCESS_LIST_ID));
            }
        }
        return only;
    }

    private static void addKey(@NonNull Set<Integer> keys, @Nullable Integer key) {
        if (key != null) {
            keys.add(key);
        }
    }

    /**
     * Names on a site's or a path's wire the access list it is guarded by here, and that list's key when it moves
     * along; a list missing here as false, which no name equals: refused before the other server is asked for a
     * ticket ({@link #guardMissing}).
     */
    private static void guard(@NonNull Map<String, Object> wire, @Nullable Integer listId,
                              @NonNull Map<Integer, Row> lists, @NonNull Set<Integer> travelling) {
        if (listId == null) {
            return;
        }
        Row list = lists.get(listId);
        wire.put(LIST, list == null ? Boolean.FALSE : list.get(AccessListModel.NAME));
        if (travelling.contains(listId)) {
            wire.put(LIST_KEY, listId);
        }
    }

    /** @return the name of the sign-in provider {@code providerId} here, false for one missing; null for none */
    private static @Nullable Object providerName(@Nullable Integer providerId) {
        if (providerId == null) {
            return null;
        }
        Row provider = Models.get(SiteAuthProviderModel.class).find().noCache()
            .where(SiteAuthProviderModel.ID.eq(providerId)).first();
        return provider == null ? Boolean.FALSE : String.valueOf((Object) provider.get(SiteAuthProviderModel.NAME));
    }

    /** @return a redirect's or a protected path's wire: its columns, key, code and the site it belongs to */
    private static @NonNull Map<String, Object> part(@NonNull Row row, @NonNull Schema schema,
                                                     @NonNull Set<String> keptHere, @NonNull Identifier model,
                                                     @NonNull Object key, @NonNull Object site) {
        Map<String, Object> wire = wire(row, schema, keptHere);
        wire.put("@key", key);
        wire.put("@code", RecordCodes.codeUnjudged(model, String.valueOf(key)));
        wire.put("@site", site);
        return wire;
    }

    /**
     * @return the carry as the server it goes to lands it: whole for one that says it lands access lists, else
     *         without them, each path then guarded there by the list of the same name, as a build before this one
     *         moved it (a site with a guard of its own is refused to it by {@link #notCarried})
     */
    static @NonNull Map<String, Object> landedBy(@NonNull Map<String, Object> carried, @Nullable Object carries) {
        if (!carried.containsKey(LISTS) || takes(carries, LISTS)) {
            return carried;
        }
        Map<String, Object> narrowed = new LinkedHashMap<>(carried);
        narrowed.remove(LISTS);
        narrowed.remove(RULES);
        for (String part : List.of("sites", CARRIED.get(1))) {
            if (carried.containsKey(part)) {
                List<Map<String, Object>> without = new ArrayList<>();
                for (Map<String, Object> wire : wires(carried, part)) {
                    Map<String, Object> copy = new LinkedHashMap<>(wire);
                    copy.remove(LIST_KEY);
                    without.add(copy);
                }
                narrowed.put(part, without);
            }
        }
        return narrowed;
    }

    /**
     * @return the words a move is refused in when the server it goes to would land a site or path unguarded or drop
     *         a part (a build before it took them, or a guard with no namesake there); null when it lands what the
     *         carry holds ({@link #landedBy} narrowed for it)
     * @param listsLacking     the ticket's list of the named access lists that server lacks
     * @param providersLacking the ticket's list of the named sign-in providers that server lacks
     */
    static @Nullable Microcopy notCarried(@NonNull Map<String, Object> carried, @Nullable Object carries,
                                          @Nullable Object listsLacking, @Nullable Object providersLacking,
                                          @NonNull String server) {
        for (String part : CARRIED) {
            if (carried.containsKey(part) && !takes(carries, part)) {
                return HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_target_keeps_" + part)
                    .withArg("server", server);
            }
        }
        Microcopy missing = guardMissing(carried, server);
        if (missing != null) {
            return missing;
        }
        // A server that did not answer which names it lacks is judged to lack them all: refused, never dropped.
        for (Map<String, Object> site : wires(carried, "sites")) {
            String name = String.valueOf(site.get(SiteModel.NAME.getName()));
            if (!takes(carries, LISTS) && (site.get(LIST) != null || site.get(PROVIDER) != null)) {
                return HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_target_keeps_site_guard")
                    .withArg("server", server).withArg("site", name);
            }
            if (site.get(LIST) != null && site.get(LIST_KEY) == null && lacks(listsLacking, site.get(LIST))) {
                return siteListMissing(name, site.get(LIST), server);
            }
            if (site.get(PROVIDER) != null && lacks(providersLacking, site.get(PROVIDER))) {
                return siteProviderMissing(name, site.get(PROVIDER), server);
            }
        }
        for (Map<String, Object> wire : wires(carried, CARRIED.get(1))) {
            if (wire.get(LIST_KEY) == null && lacks(listsLacking, wire.get(LIST))) {
                return listMissing(wire, server);
            }
        }
        Map<Object, Object> listNames = listNames(carried);
        for (Map<String, Object> rule : wires(carried, RULES)) {
            if (rule.get(PROVIDER) != null && lacks(providersLacking, rule.get(PROVIDER))) {
                return ruleProviderMissing(listNames.get(canonical(rule.get("@list"))), rule.get(PROVIDER), server);
            }
        }
        return null;
    }

    /**
     * @return the words a move is refused in before the other server, of whatever build, is asked for a ticket, when a
     *         carried site, path or rule names a guard this server no longer holds (carried as false, {@link #guard},
     *         which no name equals); null when none does
     */
    static @Nullable Microcopy guardMissing(@NonNull Map<String, Object> carried, @NonNull String server) {
        for (Map<String, Object> site : wires(carried, "sites")) {
            if (Boolean.FALSE.equals(site.get(LIST)) || Boolean.FALSE.equals(site.get(PROVIDER))) {
                return guardMissingHere(String.valueOf(site.get(SiteModel.NAME.getName())), server);
            }
        }
        for (Map<String, Object> wire : wires(carried, CARRIED.get(1))) {
            if (Boolean.FALSE.equals(wire.get(LIST))) {
                return guardMissingHere(wire.get(ProtectedPathModel.PATH.getName()) + " (" + wire.get("@site_name")
                    + ")", server);
            }
        }
        Map<Object, Object> listNames = listNames(carried);
        for (Map<String, Object> rule : wires(carried, RULES)) {
            if (Boolean.FALSE.equals(rule.get(PROVIDER))) {
                return guardMissingHere(String.valueOf(listNames.get(canonical(rule.get("@list")))), server);
            }
        }
        return null;
    }

    /** @return the names of the access lists that move along with the carry, by their key there */
    private static @NonNull Map<Object, Object> listNames(@NonNull Map<String, Object> carried) {
        Map<Object, Object> listNames = new HashMap<>();
        for (Map<String, Object> list : wires(carried, LISTS)) {
            listNames.put(key(list), list.get(AccessListModel.NAME.getName()));
        }
        return listNames;
    }

    /** @return whether a ticket's {@code carries} says its server lands {@code part} */
    private static boolean takes(@Nullable Object carries, @NonNull String part) {
        return carries instanceof List<?> listed && listed.contains(part);
    }

    /** @return whether a ticket's list of lacking names names {@code name}; no list lacks every name */
    private static boolean lacks(@Nullable Object lacking, @Nullable Object name) {
        return !(lacking instanceof List<?> lacks) || lacks.contains(name);
    }

    /** @return the names of the access lists the carry's sites and protected paths are guarded by here, each once */
    static @NonNull List<String> accessListsNeeded(@NonNull Map<String, Object> carried) {
        return namesOf(carried, LIST, "sites", CARRIED.get(1));
    }

    /** @return the names of the access lists that move along with the carry, each once */
    static @NonNull List<String> accessListsMoving(@NonNull Map<String, Object> carried) {
        return namesOf(carried, AccessListModel.NAME.getName(), LISTS);
    }

    /** @return the names of the sign-in providers the carry's sites and rules sign visitors in with, each once */
    static @NonNull List<String> authProvidersNeeded(@NonNull Map<String, Object> carried) {
        return namesOf(carried, PROVIDER, "sites", RULES);
    }

    /** @return the names under {@code key} of the wires of {@code parts}, each once; a missing marker names none */
    private static @NonNull List<String> namesOf(@NonNull Map<String, Object> carried, @NonNull String key,
                                                 @NonNull String... parts) {
        Set<String> names = new LinkedHashSet<>();
        for (String part : parts) {
            for (Map<String, Object> wire : wires(carried, part)) {
                if (wire.get(key) instanceof String name) {
                    names.add(name);
                }
            }
        }
        return List.copyOf(names);
    }

    /**
     * @return which of the access lists a plan named this server holds none of, as its ticket answers it; null when
     *         the plan named no readable list (a master that did not pass them on), which its source reads as every
     *         list lacking, so a guard is refused before anything stops, never dropped
     */
    static @Nullable List<String> accessListsLacking(@Nullable Object needed) {
        return lacking(Models.get(AccessListModel.class), AccessListModel.NAME, needed);
    }

    /** {@link #accessListsLacking} of the sign-in providers a plan named. */
    static @Nullable List<String> authProvidersLacking(@Nullable Object needed) {
        return lacking(Models.get(SiteAuthProviderModel.class), SiteAuthProviderModel.NAME, needed);
    }

    private static @Nullable List<String> lacking(@NonNull Model model, @NonNull StringField name,
                                                  @Nullable Object needed) {
        if (!(needed instanceof List<?> listed)) {
            return null;
        }
        List<String> named = new ArrayList<>();
        listed.forEach(each -> named.add(String.valueOf(each)));
        List<String> lacking = new ArrayList<>(named);
        if (!named.isEmpty()) {
            for (Row held : model.find().noCache().where(name.in(named)).all()) {
                lacking.remove(String.valueOf((Object) held.get(name)));
            }
        }
        return lacking;
    }

    /**
     * A kind of record a carried site, path or rule lands on by its name there: the one row of that name, never one
     * of several.
     *
     * @param ambiguous the words a name held more than once here is refused in
     */
    private record Namesakes(@NonNull Model model, @NonNull StringField name, @NonNull String ambiguous) {

        /** @return the rows of that name here */
        @NonNull List<Row> named(@NonNull Object value) {
            return this.model.find().noCache().where(this.name.eq(String.valueOf(value))).all();
        }

        /** @return the words a name held {@code count} times here is refused in */
        @NonNull Microcopy ambiguous(@NonNull Object value, int count) {
            return HohenheimMicrocopy.INSTANCE_MIGRATE.of(this.ambiguous).withArg("name", String.valueOf(value))
                .withArg("count", count).withArg("server", LinkedServers.ownName());
        }
    }

    private static final Namesakes LIST_NAMESAKES = new Namesakes(Models.get(AccessListModel.class),
        AccessListModel.NAME, "move_server_namesake_list_ambiguous");

    private static final Namesakes PROVIDER_NAMESAKES = new Namesakes(Models.get(SiteAuthProviderModel.class),
        SiteAuthProviderModel.NAME, "move_server_namesake_provider_ambiguous");

    /**
     * @return the words a ticket is refused in, before anything stops, when this server holds more than one access
     *         list or sign-in provider of a name a carried site, path or rule lands on by that name; null when each is
     *         one or none (a lacking one the source refuses itself). A list that moves along is bound by its key and
     *         lands beside a namesake: its name is not judged.
     * @param listsNamed     the plan's {@link #ACCESS_LISTS}
     * @param listsMoving    the plan's {@link #ACCESS_LISTS_MOVING}, null from a source or master of an earlier build
     * @param providersNamed the plan's {@link #AUTH_PROVIDERS}
     */
    static @Nullable Microcopy namesakesAmbiguous(@Nullable Object listsNamed, @Nullable Object listsMoving,
                                                  @Nullable Object providersNamed) {
        Set<Object> moving = listsMoving instanceof List<?> listed ? new HashSet<>(listed) : Set.of();
        for (Object name : listsNamed instanceof List<?> listed ? listed : List.of()) {
            if (!moving.contains(name)) {
                int held = LIST_NAMESAKES.named(name).size();
                if (held > 1) {
                    return LIST_NAMESAKES.ambiguous(name, held);
                }
            }
        }
        for (Object name : providersNamed instanceof List<?> listed ? listed : List.of()) {
            int held = PROVIDER_NAMESAKES.named(name).size();
            if (held > 1) {
                return PROVIDER_NAMESAKES.ambiguous(name, held);
            }
        }
        return null;
    }

    private static @NonNull Microcopy guardMissingHere(@NonNull String guarded, @NonNull String server) {
        return HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_guard_missing_here").withArg("guarded", guarded)
            .withArg("here", LinkedServers.ownName()).withArg("server", server);
    }

    private static @NonNull Microcopy listMissing(@NonNull Map<String, Object> wire, @NonNull String server) {
        return HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_target_lacks_access_list")
            .withArg("server", server).withArg("list", String.valueOf(wire.get(LIST)))
            .withArg("path", String.valueOf(wire.get(ProtectedPathModel.PATH.getName())))
            .withArg("site", String.valueOf(wire.get("@site_name")));
    }

    private static @NonNull Microcopy siteListMissing(@NonNull String site, @Nullable Object list,
                                                      @NonNull String server) {
        return HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_target_lacks_site_access_list")
            .withArg("server", server).withArg("list", String.valueOf(list)).withArg("site", site);
    }

    private static @NonNull Microcopy siteProviderMissing(@NonNull String site, @Nullable Object provider,
                                                          @NonNull String server) {
        return HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_target_lacks_auth_provider")
            .withArg("server", server).withArg("provider", String.valueOf(provider)).withArg("site", site);
    }

    private static @NonNull Microcopy ruleProviderMissing(@Nullable Object list, @Nullable Object provider,
                                                          @NonNull String server) {
        return HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_target_lacks_rule_provider")
            .withArg("server", server).withArg("provider", String.valueOf(provider))
            .withArg("list", String.valueOf(list));
    }

    /**
     * @return the addresses a carry moves, lowercased
     * @throws TypedFormatException for a carry this build does not read
     */
    static @NonNull List<String> hostnames(@NonNull Map<String, Object> carried) {
        return Tree.stringList(carried, "hostnames", "sites");
    }

    /**
     * @return what each carried address routes, for the server that lands it to judge against what it serves by its
     *         own rule of two routes (AppMoveRepoints.Routes)
     */
    static @NonNull List<Map<String, Object>> routes(@NonNull Map<String, Object> carried) {
        List<Map<String, Object>> routes = new ArrayList<>();
        for (Map<String, Object> domain : wires(carried, "domains")) {
            Map<String, Object> route = new LinkedHashMap<>();
            for (String part : ROUTE_PARTS) {
                route.put(part, domain.get(part));
            }
            routes.add(route);
        }
        return routes;
    }

    /** @return the address record {@code route} of {@link #routes} describes, stored nowhere */
    static @NonNull Row routeOf(@NonNull Map<String, Object> route) {
        Row domain = Models.get(SiteDomainModel.class).createEmptyRow();
        for (String part : ROUTE_PARTS) {
            domain.set(part, route.get(part));
        }
        return domain;
    }

    /** The columns of an address's record that say what it routes (SiteDomainRouteInvariant.sameRoute). */
    private static final List<String> ROUTE_PARTS = List.of(SiteDomainModel.HOSTNAME.getName(),
        SiteDomainModel.PATH.getName(), SiteDomainModel.LISTEN_ON.getName());

    /**
     * @return each carried site a sign-in provider or an access list guards, with its name and the slug it lands
     *         under, for the server that lands it to judge whether that slug names a visitor's permission there
     *         ({@link #requireSlugs})
     */
    static @NonNull List<Map<String, Object>> guardedSlugs(@NonNull Map<String, Object> carried) {
        return wires(carried, "sites").stream().map(site -> guardedSlug(carried, site)).filter(Objects::nonNull)
            .toList();
    }

    /**
     * @return the carried site's entry in {@link #guardedSlugs}: the names of the providers of the site and of the
     *         rules moving along that name no permission, and of the lists that guard it or a path of it there by name;
     *         null for a site nothing guards
     */
    private static @Nullable Map<String, Object> guardedSlug(@NonNull Map<String, Object> carried,
                                                            @NonNull Map<String, Object> site) {
        Set<Object> providers = new LinkedHashSet<>();
        Set<Object> lists = new LinkedHashSet<>();
        if (site.get(PROVIDER) != null) {
            providers.add(site.get(PROVIDER));
        }
        List<Map<String, Object>> guards = new ArrayList<>(List.of(site));
        wires(carried, CARRIED.get(1)).stream()
            .filter(path -> Objects.equals(canonical(path.get("@site")), key(site))).forEach(guards::add);
        for (Map<String, Object> guard : guards) {
            if (guard.get(LIST_KEY) != null) {
                wires(carried, RULES).stream()
                    .filter(rule -> Objects.equals(canonical(rule.get("@list")), canonical(guard.get(LIST_KEY)))
                        && rule.get(PROVIDER) != null
                        && !Boolean.FALSE.equals(rule.get(AccessRuleModel.ENABLED.getName()))
                        && namesNoPermission(RawValues.map(rule.get(AccessRuleModel.DATA.getName()))))
                    .forEach(rule -> providers.add(rule.get(PROVIDER)));
            } else if (guard.get(LIST) != null) {
                lists.add(guard.get(LIST));
            }
        }
        String slug = landingSlug(site);
        if (slug == null || providers.isEmpty() && lists.isEmpty()) {
            return null;
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put(SiteModel.NAME.getName(), site.get(SiteModel.NAME.getName()));
        entry.put(SiteModel.SLUG.getName(), slug);
        entry.put(AUTH_PROVIDERS, List.copyOf(providers));
        entry.put(ACCESS_LISTS, List.copyOf(lists));
        return entry;
    }

    /** @return the slug a carried site lands under where it is free: the one it gave up before, else the one it has */
    private static @Nullable String landingSlug(@NonNull Map<String, Object> site) {
        return site.get(OWN_SLUG) instanceof String gaveUp ? gaveUp
            : site.get(SiteModel.SLUG.getName()) instanceof String slug ? slug : null;
    }

    /**
     * Puts into the wire of each site the slug it gave up where another address held it, which it takes again where it
     * is free; not when the slug it has now names its visitors' permission here, nor when another site of the carry
     * lands under the one it gave up: then the slug it has now is its own.
     *
     * @param wires the carry's sites, in the order of {@code sites}
     */
    private static void carryOwnSlugs(@NonNull Map<String, Object> carried, @NonNull List<Row> sites,
                                      @NonNull List<Map<String, Object>> wires) {
        Set<Object> landing = new HashSet<>();
        wires.forEach(wire -> landing.add(wire.get(SiteModel.SLUG.getName())));
        for (int index = 0; index < wires.size(); index++) {
            String gaveUp = SiteMoveFacts.of(sites.get(index), SiteMoveFacts.OWN_SLUG);
            if (gaveUp == null) {
                continue;
            }
            Map<String, Object> guarded = guardedSlug(carried, wires.get(index));
            if ((guarded == null || !slugNamesPermission(guarded)) && landing.add(gaveUp)) {
                wires.get(index).put(OWN_SLUG, gaveUp);
            }
        }
    }

    private static boolean namesNoPermission(@NonNull Map<String, Object> ruleData) {
        return !(ruleData.get(AccessRuleModel.PROVIDER_REQUIRED_PERMISSION.getName()) instanceof String named)
            || named.isBlank();
    }

    /**
     * Refuses a site whose slug names the permission its visitors need here (SiteAuthGates.effectivePermission) when
     * another address here holds that slug: landed under another one, everybody who may sign in there is shut out.
     *
     * AIDEV-NOTE: a slug is unique among trashed sites too, and only that permission depends on it: everything else
     * reads a site by its key, so any other site lands under the next free slug ({@link #land}).
     *
     * @param plan what names the sites under {@link #SLUGS}; an earlier build's plan names none, and its landing
     *             judges them
     * @param own  the sites here that are the moving subject's own leftovers, which give up their slugs
     * @return the slugs that must land as they are
     * @throws Violations naming the address that holds one, and its code
     */
    static @NonNull Set<String> requireSlugs(@NonNull Map<String, Object> plan, @NonNull Set<Integer> own) {
        Set<String> kept = new HashSet<>();
        for (Map<String, Object> site : wires(plan, SLUGS)) {
            if (!slugNamesPermission(site)) {
                continue;
            }
            String slug = String.valueOf(site.get(SiteModel.SLUG.getName()));
            Row holder = slugHolder(slug);
            if (holder != null && !own.contains(holder.get(SiteModel.ID))) {
                String code = RecordCodes.codeUnjudged(SiteModel.MODEL_ID, String.valueOf((Object) holder.get(
                    SiteModel.ID)));
                String name = String.valueOf((Object) holder.get(SiteModel.NAME));
                throw Violations.ofForm(HohenheimMicrocopy.INSTANCE_MIGRATE.of(SiteModel.SOFT_DELETE.isTrashed(holder)
                        ? "move_server_slug_in_trash" : "move_server_slug_taken")
                    .withArg("site", String.valueOf(site.get(SiteModel.NAME.getName()))).withArg("slug", slug)
                    .withArg("holder", code == null ? name : name + " (" + code + ")")
                    .withArg("server", LinkedServers.ownName()));
            }
            kept.add(slug);
        }
        return kept;
    }

    /** @return whether a provider here of a guarded site ({@link #guardedSlugs}) asks a permission its slug names */
    private static boolean slugNamesPermission(@NonNull Map<String, Object> site) {
        for (Object provider : Tree.optionalList(site, AUTH_PROVIDERS, SLUGS)) {
            for (Row held : PROVIDER_NAMESAKES.named(provider)) {
                if (SiteAuthGates.slugNamesPermission(held, null)) {
                    return true;
                }
            }
        }
        for (Object list : Tree.optionalList(site, ACCESS_LISTS, SLUGS)) {
            for (Row held : LIST_NAMESAKES.named(list)) {
                for (Row rule : Models.get(AccessRuleModel.class).findForAccessList(held.get(AccessListModel.ID))) {
                    Map<String, Object> data = AccessRuleModel.dataOf(rule);
                    if (AccessRuleModel.TYPE_AUTH_PROVIDER.equals(rule.get(AccessRuleModel.TYPE))
                            && !Boolean.FALSE.equals(rule.get(AccessRuleModel.ENABLED)) && namesNoPermission(data)
                            && SiteAuthGates.slugNamesPermission(StoredRows.byId(
                                Models.get(SiteAuthProviderModel.class), RawValues.parsedInt(data.get(
                                    AccessRuleModel.PROVIDER_ID.getName()))), null)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** @return the site here holding the slug, in the trash or not; null for a free one */
    private static @Nullable Row slugHolder(@NonNull String slug) {
        return Models.get(SiteModel.class).find().withTrashed().noCache().where(SiteModel.SLUG.eq(slug)).first();
    }

    /** @return the slug of each of those sites that is live here, by its code: what a landed answer says of them */
    static @NonNull Map<String, Object> landedSlugs(@NonNull Set<Integer> siteIds) {
        Map<String, Object> slugs = new LinkedHashMap<>();
        for (Row site : siteIds.isEmpty() ? List.<Row>of() : Models.get(SiteModel.class).find().noCache()
                .where(SiteModel.ID.in(List.copyOf(siteIds))).all()) {
            String code = RecordCodes.codeUnjudged(SiteModel.MODEL_ID, String.valueOf((Object) site.get(
                SiteModel.ID)));
            if (code != null) {
                slugs.put(code, site.get(SiteModel.SLUG));
            }
        }
        return slugs;
    }

    /**
     * What a move's outcome says of each site it carried whose slug where it landed is not the one it had here.
     *
     * @param landed the landed answer's {@link #LANDED_SLUGS}; an earlier build's names none, and nothing is said
     * @param server the name of the server it moved to
     * @param from   the name of the server it left
     */
    static @NonNull List<Microcopy> slugsChanged(@NonNull Map<String, Object> carried, @Nullable Object landed,
                                                 @NonNull String server, @NonNull String from) {
        Map<String, Object> slugs = RawValues.map(landed);
        List<Microcopy> lines = new ArrayList<>();
        for (Map<String, Object> wire : wires(carried, "sites")) {
            if (slugs.get(String.valueOf(wire.get("@code"))) instanceof String slug
                    && !slug.equals(wire.get(SiteModel.SLUG.getName()))) {
                lines.add(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_slug_changed")
                    .withArg("site", String.valueOf(wire.get(SiteModel.NAME.getName()))).withArg("slug", slug)
                    .withArg("before", String.valueOf(wire.get(SiteModel.SLUG.getName())))
                    .withArg("server", server).withArg("from", from));
            }
        }
        return lines;
    }

    /**
     * What a move's outcome says of each certificate the carry copies for names that stay here too: the other server
     * serves the moved names with the copy until its own certificate replaces it ({@link #land}).
     *
     * @param server the name of the server the app moved to
     * @throws TypedFormatException for a carry this build does not read
     */
    static @NonNull List<Microcopy> carriedCopies(@NonNull Map<String, Object> carried, @NonNull String server) {
        Set<String> moved = new LinkedHashSet<>(hostnames(carried));
        List<Microcopy> lines = new ArrayList<>();
        for (Map<String, Object> wire : wires(carried, "certificates")) {
            if (Boolean.TRUE.equals(wire.get("@moves"))
                    || !(wire.get(CertificateModel.EXPIRES_ON.getName()) instanceof String expires)) {
                continue;
            }
            String names = String.valueOf(wire.get(CertificateModel.DOMAIN_NAMES_TEXT.getName()));
            List<String> copied = List.of(names.split(",")).stream().map(name -> name.trim().toLowerCase(Locale.ROOT))
                .filter(moved::contains).toList();
            lines.add(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_certificate_carried")
                .withArg("server", server).withArg("addresses", String.join(", ", copied))
                .withArg("certificate", String.valueOf(wire.get(CertificateModel.NICE_NAME.getName())))
                .withArg("until", Instant.parse(expires)));
        }
        return lines;
    }

    /**
     * What a move's outcome says of what guards the sites it carried: each access list that moved along, and each site
     * and protected path the list of the same name on the server it landed on guards now, a list of that server's own
     * whose people may differ from this one's.
     *
     * @param server the name of the server it moved to
     * @param from   the name of the server it left
     * @throws TypedFormatException for a carry this build does not read
     */
    static @NonNull List<Microcopy> guards(@NonNull Map<String, Object> carried, @NonNull String server,
                                           @NonNull String from) {
        List<Microcopy> lines = new ArrayList<>();
        for (Map<String, Object> wire : wires(carried, LISTS)) {
            lines.add(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_list_moved")
                .withArg("list", String.valueOf(wire.get(AccessListModel.NAME.getName()))).withArg("server", server));
        }
        for (Map<String, Object> wire : wires(carried, "sites")) {
            if (wire.get(LIST) != null && wire.get(LIST_KEY) == null) {
                lines.add(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_site_guarded")
                    .withArg("site", String.valueOf(wire.get(SiteModel.NAME.getName())))
                    .withArg("list", String.valueOf(wire.get(LIST))).withArg("server", server).withArg("from", from));
            }
        }
        for (Map<String, Object> wire : wires(carried, CARRIED.get(1))) {
            if (wire.get(LIST_KEY) == null) {
                lines.add(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_path_guarded")
                    .withArg("path", String.valueOf(wire.get(ProtectedPathModel.PATH.getName())))
                    .withArg("site", String.valueOf(wire.get("@site_name")))
                    .withArg("list", String.valueOf(wire.get(LIST)))
                    .withArg("server", server).withArg("from", from));
            }
        }
        return lines;
    }

    /**
     * Stores what {@link #carry} carried for the app {@code appId} landed here, each record keeping its code where it
     * leaves the other server; the caller's transaction takes all of it back on a failure.
     *
     * @param leftoverId what an earlier move away left of this app in the trash here, null for none: its sites give
     *                   up their slugs to the ones landing, and it and its sites, addresses and certificates the codes
     *                   they still hold (MoveWork.adoptCode), inside the same transaction
     * @throws DomainRefusal (IN_USE) when another record here holds a code one of them carries, naming it
     */
    static void land(@NonNull Map<String, Object> carried, int appId, @Nullable Integer leftoverId) {
        List<Row> left = leftoverId == null ? List.of() : Models.get(SiteModel.class).find().withTrashed().noCache()
            .where(SiteModel.INSTANCE_ID.eq(leftoverId)).all();
        if (leftoverId != null) {
            // A move back ends the forward the move away left here, before anything of the app lands again.
            MoveForwards.end(leftoverId);
        }
        SiteMoveFacts.byMove(() -> land(carried, appId, left, Map.of(), null));
    }

    /**
     * Refuses, before anything of it lands here, a carry whose source marked a site "@left_behind": a source of a
     * build before what guards a site moved, which sends a site without its own access list or sign-in provider.
     * Landed, it would be open to anyone here.
     *
     * @throws Violations naming the site and what to do, there
     */
    static void refuseUnguarded(@NonNull Map<String, Object> carried) {
        for (Map<String, Object> wire : wires(carried, "sites")) {
            if (Boolean.TRUE.equals(wire.get("@left_behind"))) {
                throw Violations.ofForm(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_source_sends_unguarded")
                    .withArg("site", String.valueOf(wire.get(SiteModel.NAME.getName())))
                    .withArg("here", LinkedServers.ownName()));
            }
        }
    }

    /**
     * What the records of addresses of their own left of their landing: the sites landed arriving, and what their
     * landing's last transaction does once their files are here.
     *
     * @param siteIds the landed sites by their code, in the carry's order: the address the move was asked for first
     * @param finish  ends the forward each one's leftover here kept and adopts every code carried, a leftover's included
     */
    record AddressLanding(@NonNull Map<String, Integer> siteIds, @NonNull List<Runnable> finish) {
    }

    /**
     * {@link #land(Map, int, Integer)} of an address of its own and those that move with it: they serve no app, what
     * a move away left of each is its own trashed record, and they land arriving ({@code facts},
     * SiteMoveFacts.MOVE_FROM) until their files are here.
     *
     * AIDEV-NOTE: their codes are NOT adopted here: their files land between these records and the end of their
     * arrival, and a landing that fails there must cost no record its code. A leftover's codes, and the forward it
     * keeps, pass to the landed records only in the landing's last transaction ({@link AddressLanding#finish}), with
     * the end of the arrival, as an app's sites land in its last one. Only a leftover's slug is taken now (a slug is
     * unique among trashed sites too): a landing taken back gives it back ({@link #restoreSlug}).
     *
     * @param codes the code of each address the carry holds, in its order
     */
    static @NonNull AddressLanding landAddress(@NonNull Map<String, Object> carried, @NonNull List<String> codes,
                                               @NonNull List<Row> leftovers, @NonNull Map<String, Object> facts) {
        List<Runnable> finish = new ArrayList<>();
        // They arrive from here on: the gates of what a move carries read again (MoveWork.anyInMove).
        MoveWork.marking();
        for (Row leftover : leftovers) {
            int leftId = leftover.get(SiteModel.ID);
            finish.add(() -> MoveForwards.endAddress(leftId));
        }
        List<Integer> landed = SiteMoveFacts.byMove(() -> land(carried, null, leftovers, facts, finish));
        if (landed.size() != codes.size()) {
            throw new IllegalStateException("The archive carried " + landed.size() + " addresses and named "
                + codes.size());
        }
        Map<String, Integer> siteIds = new LinkedHashMap<>();
        for (int index = 0; index < codes.size(); index++) {
            siteIds.put(codes.get(index), landed.get(index));
        }
        return new AddressLanding(siteIds, List.copyOf(finish));
    }

    /**
     * Gives the leftover of an address back the slug a landing that was taken back took from it: its slug without the
     * suffix the landing gave it ({@link #land}); one without it is left as it is, so asking again changes nothing.
     */
    static void restoreSlug(@NonNull Row leftover) {
        int leftId = leftover.get(SiteModel.ID);
        Row stored = StoredRows.byId(Models.get(SiteModel.class), leftId);
        String slug = stored == null ? null : stored.get(SiteModel.SLUG);
        String suffix = LEFT_SLUG + leftId;
        if (slug != null && slug.endsWith(suffix)) {
            stored.set(SiteModel.SLUG, slug.substring(0, slug.length() - suffix.length()));
            MoveWork.runSite(leftId, () -> Models.get(SiteModel.class).save(stored));
        }
    }

    /** What a leftover's slug ends in, with its key, while a site landing here again holds its slug. */
    private static final String LEFT_SLUG = "-left-";

    /** Serves the site that landed arriving as its carry said: enabled, or not, as it was there. */
    private static void enable(int siteId, boolean enabled) {
        Row site = StoredRows.byId(Models.get(SiteModel.class), siteId);
        if (site != null) {
            site.set(SiteModel.ENABLED, enabled);
            MoveWork.runSite(siteId, () -> Models.get(SiteModel.class).save(site));
        }
    }

    /**
     * @param leftovers the trashed sites an earlier move away left of what lands: they give up their slugs and codes
     * @param facts     the move facts each landed site's settings take (SiteMoveFacts), none for an app's sites
     * @param later     where the code adoptions go to run in a later transaction; null adopts them here
     */
    private static @NonNull List<Integer> land(@NonNull Map<String, Object> carried, @Nullable Integer appId,
                                        @NonNull List<Row> leftovers, @NonNull Map<String, Object> facts,
                                        @Nullable List<Runnable> later) {
        Set<String> moved = new HashSet<>(hostnames(carried));
        Set<Integer> leftSites = new HashSet<>();
        // AIDEV-NOTE: a slug is unique among trashed sites too; the leftover is deleted for good once the landing
        // succeeded (AppMoveReceiver.replaceLeftover), and a landing that fails rolls this back with the rest.
        for (Row left : leftovers) {
            int leftId = left.get(SiteModel.ID);
            leftSites.add(leftId);
            Row renamed = Models.get(SiteModel.class).find().withTrashed().noCache().where(SiteModel.ID.eq(leftId))
                .first();
            if (renamed == null) {
                continue;
            }
            String slug = left.get(SiteModel.SLUG);
            // Once, however often a landing was taken back before: a repeated move there and back adds no second.
            renamed.set(SiteModel.SLUG, slug.endsWith(LEFT_SLUG + leftId) ? slug : slug + LEFT_SLUG + leftId);
            saveLeftover(renamed);
        }
        Set<String> keptSlugs = requireSlugs(Map.of(SLUGS, guardedSlugs(carried)), leftSites);
        String here = LinkedServers.ownName();
        Map<Object, Integer> certificates = new HashMap<>();
        for (Map<String, Object> wire : wires(carried, "certificates")) {
            Row row = stored(Models.get(CertificateModel.class), CertificateModel.SCHEMA, CERTIFICATE_KEPT_HERE, wire,
                Map.of());
            certificates.put(key(wire), row.get(CertificateModel.ID));
            if (Boolean.TRUE.equals(wire.get("@moves"))) {
                adopt(later, CERTIFICATES, row.get(CertificateModel.ID), wire, here, held -> false);
            } else {
                // A copy of a certificate that stays there too: it serves the moved names at once, and its renewal,
                // due now and ordered by this server as its own, orders only them; issued, it replaces the copy.
                narrow(row, CertificateCoverage.namesOf(row).stream().filter(moved::contains).toList());
                orderOwn(row);
            }
        }
        // The access lists that move along, then their rules, parents first, each under its list and parent here.
        Map<Object, Integer> lists = new HashMap<>();
        for (Map<String, Object> wire : wires(carried, LISTS)) {
            Row row = stored(Models.get(AccessListModel.class), AccessListModel.SCHEMA, LIST_KEPT_HERE, wire, Map.of());
            lists.put(key(wire), row.get(AccessListModel.ID));
            adopt(later, LIST_CODES, row.get(AccessListModel.ID), wire, here, held -> false);
        }
        Map<Object, Integer> rules = new HashMap<>();
        for (Map<String, Object> wire : wires(carried, RULES)) {
            Object list = lists.get(canonical(wire.get("@list")));
            if (list == null) {
                throw new IllegalStateException("The archive carried a rule of no list it carried: " + key(wire));
            }
            Map<String, Object> keys = new HashMap<>();
            keys.put(AccessRuleModel.ACCESS_LIST_ID.getName(), list);
            keys.put(AccessRuleModel.PARENT_ID.getName(), wire.get("@parent") == null ? null
                : rules.get(canonical(wire.get("@parent"))));
            if (wire.get(PROVIDER) != null) {
                // Its provider is this server's namesake of the one it named there.
                Map<String, Object> data = new LinkedHashMap<>(RawValues.map(wire.get(AccessRuleModel.DATA.getName())));
                data.put(AccessRuleModel.PROVIDER_ID.getName(), namesakeKey(PROVIDER_NAMESAKES, wire.get(PROVIDER),
                    () -> ruleProviderMissing(wireOf(carried, LISTS, wire.get("@list")).get(
                        AccessListModel.NAME.getName()), wire.get(PROVIDER), here)));
                keys.put(AccessRuleModel.DATA.getName(), data);
            }
            Row row = stored(Models.get(AccessRuleModel.class), AccessRuleModel.SCHEMA, RULE_KEPT_HERE, wire, keys);
            rules.put(key(wire), row.get(AccessRuleModel.ID));
            adopt(later, RULE_CODES, row.get(AccessRuleModel.ID), wire, here, held -> false);
        }
        Map<Object, Integer> sites = new HashMap<>();
        List<Integer> landed = new ArrayList<>();
        for (Map<String, Object> wire : wires(carried, "sites")) {
            Map<String, Object> keys = new HashMap<>();
            keys.put(SiteModel.INSTANCE_ID.getName(), appId);
            String siteName = String.valueOf(wire.get(SiteModel.NAME.getName()));
            keys.put(SiteModel.ACCESS_LIST_ID.getName(), guardOf(wire, lists,
                () -> siteListMissing(siteName, wire.get(LIST), here)));
            keys.put(SiteModel.AUTH_PROVIDER_ID.getName(), wire.get(PROVIDER) == null ? null
                : namesakeKey(PROVIDER_NAMESAKES, wire.get(PROVIDER),
                    () -> siteProviderMissing(siteName, wire.get(PROVIDER), here)));
            Map<String, Object> settings = SiteMoveFacts.without(wire.get(SiteModel.SETTINGS.getName()));
            String own = landingSlug(wire);
            if (own != null) {
                // The next free one where another address holds its own; one that names its visitors' permission here
                // is free (requireSlugs), and no other site of the carry takes it.
                String free = FreeNames.firstFree(own, "-", candidate -> slugHolder(candidate) != null
                    || keptSlugs.contains(candidate) && !candidate.equals(own));
                keys.put(SiteModel.SLUG.getName(), free);
                if (!free.equals(own)) {
                    settings.put(SiteMoveFacts.OWN_SLUG, own);
                    keys.put(SiteModel.SETTINGS.getName(), settings);
                }
            }
            if (!facts.isEmpty()) {
                settings.putAll(facts);
                // What a take-back of this landing deletes: the certificates and access lists it made, none that
                // were here before.
                settings.put(SiteMoveFacts.MOVE_CERTIFICATES, List.copyOf(certificates.values()));
                settings.put(SiteMoveFacts.MOVE_ACCESS_LISTS, List.copyOf(lists.values()));
                keys.put(SiteModel.SETTINGS.getName(), settings);
                // Not served until its files are here, by this build or one that knows no move facts: no build
                // routes a disabled site (RouteTableBuilder reads findEnabled). The last transaction enables it.
                keys.put(SiteModel.ENABLED.getName(), false);
            }
            Row row = stored(Models.get(SiteModel.class), SiteModel.SCHEMA, SITE_KEPT_HERE, wire, keys);
            sites.put(key(wire), row.get(SiteModel.ID));
            if (!facts.isEmpty() && later != null) {
                int landedId = row.get(SiteModel.ID);
                boolean enabled = !Boolean.FALSE.equals(wire.get(SiteModel.ENABLED.getName()));
                later.add(() -> enable(landedId, enabled));
            }
            landed.add(row.get(SiteModel.ID));
            adopt(later, SITES, row.get(SiteModel.ID), wire, here, held -> leftSites.contains(held.get(SiteModel.ID)));
        }
        for (Map<String, Object> wire : wires(carried, "domains")) {
            Map<String, Object> keys = new HashMap<>();
            keys.put(SiteDomainModel.SITE_ID.getName(), sites.get(canonical(wire.get("@site"))));
            keys.put(SiteDomainModel.CERTIFICATE_ID.getName(), wire.get("@certificate") == null ? null
                : certificates.get(canonical(wire.get("@certificate"))));
            Row row = stored(Models.get(SiteDomainModel.class), SiteDomainModel.SCHEMA, DOMAIN_KEPT_HERE, wire, keys);
            adopt(later, ADDRESSES, row.get(SiteDomainModel.ID), wire, here,
                held -> leftSites.contains(held.get(SiteDomainModel.SITE_ID)));
        }
        for (Map<String, Object> wire : wires(carried, CARRIED.get(0))) {
            Row row = stored(Models.get(SiteRedirectModel.class), SiteRedirectModel.SCHEMA, REDIRECT_KEPT_HERE, wire,
                Map.of(SiteRedirectModel.SITE_ID.getName(), sites.get(canonical(wire.get("@site")))));
            adopt(later, REDIRECTS, row.get(SiteRedirectModel.ID), wire, here,
                held -> leftSites.contains(held.get(SiteRedirectModel.SITE_ID)));
        }
        for (Map<String, Object> wire : wires(carried, CARRIED.get(1))) {
            // Its access list moved along, or it is this server's namesake of the one it had there; none refuses the
            // landing in words.
            Map<String, Object> keys = new HashMap<>();
            keys.put(ProtectedPathModel.SITE_ID.getName(), sites.get(canonical(wire.get("@site"))));
            keys.put(ProtectedPathModel.ACCESS_LIST_ID.getName(), guardOf(wire, lists, () -> listMissing(wire, here)));
            Row row = stored(Models.get(ProtectedPathModel.class), ProtectedPathModel.SCHEMA, PATH_KEPT_HERE, wire,
                keys);
            adopt(later, PATHS, row.get(ProtectedPathModel.ID), wire, here,
                held -> leftSites.contains(held.get(ProtectedPathModel.SITE_ID)));
        }
        return landed;
    }

    /**
     * @return the key here of the access list guarding a carried site or path: the one that moved along, or this
     *         server's namesake of the one it had there; null for none
     * @throws Violations in {@code missing}'s words when this server holds no namesake
     */
    private static @Nullable Integer guardOf(@NonNull Map<String, Object> wire, @NonNull Map<Object, Integer> lists,
                                             @NonNull Supplier<Microcopy> missing) {
        if (wire.get(LIST_KEY) != null) {
            Integer landed = lists.get(canonical(wire.get(LIST_KEY)));
            if (landed == null) {
                throw new IllegalStateException("The archive carried no access list " + wire.get(LIST_KEY));
            }
            return landed;
        }
        return wire.get(LIST) == null ? null
            : (Integer) namesakeKey(LIST_NAMESAKES, wire.get(LIST), missing);
    }

    /**
     * @return the key of the one row of {@code kind} named {@code value} here
     * @throws Violations in {@code missing}'s words when there is none (a reference missing there, carried as false,
     *                    names none), and in the kind's words when there are several
     */
    private static @NonNull Object namesakeKey(@NonNull Namesakes kind, @NonNull Object value,
                                               @NonNull Supplier<Microcopy> missing) {
        List<Row> held = value instanceof String ? kind.named(value) : List.of();
        if (held.isEmpty()) {
            throw Violations.ofForm(missing.get());
        }
        if (held.size() > 1) {
            throw Violations.ofForm(kind.ambiguous(value, held.size()));
        }
        return kind.model().getPrimaryKeyValue(held.getFirst());
    }

    /** @return the wire of {@code part} whose key is {@code key}, empty for none */
    private static @NonNull Map<String, Object> wireOf(@NonNull Map<String, Object> carried, @NonNull String part,
                                                       @Nullable Object key) {
        for (Map<String, Object> wire : wires(carried, part)) {
            if (Objects.equals(key(wire), canonical(key))) {
                return wire;
            }
        }
        return Map.of();
    }

    /** @return whether the site {@code siteId} is gone, in the trash or a move away's leftover */
    private static boolean siteGoneOrTrashed(@Nullable Integer siteId) {
        Row site = siteId == null ? null : Models.get(SiteModel.class).find().withTrashed().noCache()
            .where(SiteModel.ID.eq(siteId)).first();
        return site == null || siteInTrash(site);
    }

    /**
     * Takes out of service here what moved away, once it runs on the other server: the sites still serving the app
     * through the site delete every surface uses, then each certificate naming only moved addresses, and the moved
     * names out of each certificate naming others too, so its renewal here orders only the names served here. Each
     * step reads what is left first, so a retire asked again finishes what one before left.
     *
     * AIDEV-NOTE: a settle retires sites with no person behind it, and that is no bypass: the move's own gate (the
     * operator's move-to-server capability, asked when the move was asked) authorized the whole move, sites included,
     * and the settle only finishes it. System work holds no capability on a site (the record walk answers a context
     * without an account ANONYMOUS), so the scoped read of the delete would refuse it; the settle runs the delete's
     * own body instead.
     *
     * AIDEV-NOTE: while the addresses are forwarded (MoveForwards), every certificate row naming a moved address stays
     * as it is, names included: the forward answers TLS with it (the store indexes a certificate by its own SANs, so a
     * narrowed row whose material loads still answered, but a renewal would issue without the moved name), and its
     * https dial is decided by the names the rows here declare (CertificateCoverage.heldNames, fail-closed for a row
     * whose material is not loaded). A certificate naming only moved addresses stops renewing and gives up its code;
     * one naming others too keeps renewing all its names for the forward's short life. Deleting or narrowing at once
     * refused visitors whose DNS still sent them here, or dialled a certified name plain. The forward's end deletes
     * the one and narrows the other in its one transaction ({@link #retireCertificates}).
     *
     * @param moved the addresses that moved, lowercased
     * @param caller the person whose move this is; null for the settle the system runs
     * @param forwarding whether the addresses are forwarded to the server the app runs on now
     * @return the certificates kept here because they name other addresses too, by name
     * @throws RuntimeException when a delete was refused; what was done before stays done
     */
    static @NonNull List<String> retire(int appId, @NonNull Set<String> moved, @Nullable AccessContext caller,
                                        boolean forwarding) {
        for (Row site : Models.get(SiteModel.class).find().where(SiteModel.INSTANCE_ID.eq(appId)).all()) {
            Codes codes = codesOf(site);
            takeOutOfService(site, caller);
            codes.forget();
        }
        return certificates(moved, forwarding);
    }

    /** @return the keys of every site of the app {@code appId} here, trashed ones included */
    static @NonNull Set<Integer> sitesOf(int appId) {
        Set<Integer> sites = new LinkedHashSet<>();
        for (Row site : Models.get(SiteModel.class).find().withTrashed().noCache()
                .where(SiteModel.INSTANCE_ID.eq(appId)).all()) {
            sites.add(site.get(SiteModel.ID));
        }
        return sites;
    }

    /**
     * Ends what guards the leftover a landed move left here, its retire's last step, in one transaction a retire asked
     * again finishes: the leftover is no holder of any guard (its protected paths go, its own list and provider are let
     * go), and each access list the move stored as sent along ({@link #carryHeld}, never a carry made again) is
     * deleted for good with its rules and codes. A list a live record here names stays, said in the returned words:
     * only a build without the gate of a carried list (SiteMoveFacts.listRefusal) lets one be pointed at it meanwhile.
     *
     * AIDEV-NOTE: called only once the other server confirmed the landing (the evidence its retire waits for); a list
     * has no trash and holds secrets (a signed link's), and a leftover is never restored here, so nothing here needs
     * it; the forward passes visitors on by name and reads no list. A move back lands it again from the other
     * server's carry, under the same codes. A leftover naming a list that stays would make that list undeletable
     * ("it protects /private") and judge it in use by a move that ended, which is why its paths go too. The stored set
     * stays on the leftover: it is what the retire asked again, and the settle reading what was sent, read.
     *
     * @param sites  the leftover's sites: the address, or every site of the app, trashed ones included
     * @param server the name of the server it moved to
     * @return what the outcome says of a list kept here
     */
    static @NonNull List<Microcopy> retireGuards(@NonNull Set<Integer> sites, @NonNull String server) {
        List<Microcopy> kept = new ArrayList<>();
        if (sites.isEmpty()) {
            return kept;
        }
        Models.get(SiteModel.class).getResolvedDatasource().withTransaction(transaction -> SiteMoveFacts.byMove(() -> {
            List<Integer> left = List.copyOf(sites);
            Set<Integer> sent = new LinkedHashSet<>();
            for (Row site : Models.get(SiteModel.class).find().withTrashed().noCache().where(SiteModel.ID.in(left))
                    .all()) {
                sent.addAll(SiteMoveFacts.accessListsOf(site));
                if (site.get(SiteModel.ACCESS_LIST_ID) != null || site.get(SiteModel.AUTH_PROVIDER_ID) != null) {
                    site.set(SiteModel.ACCESS_LIST_ID, null);
                    site.set(SiteModel.AUTH_PROVIDER_ID, null);
                    saveLeftover(site);
                }
            }
            Models.get(ProtectedPathModel.class).find().where(ProtectedPathModel.SITE_ID.in(left)).delete();
            Set<Integer> unheld = namedOnlyBy(sent, Set.of());
            for (Integer listId : sent) {
                Row list = Models.get(AccessListModel.class).find().noCache().where(AccessListModel.ID.eq(listId))
                    .first();
                if (list == null) {
                    continue;
                }
                if (!unheld.contains(listId)) {
                    kept.add(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_list_kept")
                        .withArg("list", String.valueOf((Object) list.get(AccessListModel.NAME)))
                        .withArg("here", LinkedServers.ownName()).withArg("server", server));
                    continue;
                }
                List<String> rules = new ArrayList<>();
                for (Row rule : Models.get(AccessRuleModel.class).find().noCache()
                        .where(AccessRuleModel.ACCESS_LIST_ID.eq(listId)).all()) {
                    rules.add(String.valueOf((Object) rule.get(AccessRuleModel.ID)));
                }
                forget(AccessRuleModel.CODE, Models.get(AccessRuleModel.class), rules);
                MovedGrants.leaving(AccessListModel.MODEL_ID, List.of(listId));
                forget(AccessListModel.CODE, Models.get(AccessListModel.class), List.of(String.valueOf(listId)));
                Models.get(AccessListModel.class).delete(list);
            }
            return null;
        }));
        return kept;
    }

    /** Saves what a move away left of a site here, as a step of its app's move or of its own. */
    private static void saveLeftover(@NonNull Row site) {
        Integer app = site.get(SiteModel.INSTANCE_ID);
        if (app != null) {
            MoveWork.run(app, () -> Models.get(SiteModel.class).save(site));
        } else {
            MoveWork.runSite(site.get(SiteModel.ID), () -> Models.get(SiteModel.class).save(site));
        }
    }

    /**
     * Takes the site out of service here through the site delete every surface uses: in the trash, routed no more;
     * as the person whose move it is, or, for the settle the system runs, through the delete's own body. Its names are
     * handed on to the server it moved to, never released here (DnsClaimReleases.handingOn): each still serves there.
     */
    static void takeOutOfService(@NonNull Row site, @Nullable AccessContext caller) {
        MovedGrants.leaving(SiteModel.MODEL_ID, List.of(site.get(SiteModel.ID)));
        DnsClaimReleases.handingOn(() -> {
            if (caller == null) {
                SiteOperationHandlers.deleteSite(site);
            } else {
                OperationPipeline.invoke(OperationRequest.of(SiteWrites.DELETE, CmsPlacementSurface.ADMIN_ACTION)
                    .caller(caller).subjectKeys(List.of(String.valueOf((Object) site.get(SiteModel.ID))))).value();
            }
        });
    }

    /** The codes a site and its addresses, redirects and protected paths hold here, by key, read while they are. */
    record Codes(@NonNull String site, @NonNull List<String> domains, @NonNull List<String> redirects,
                 @NonNull List<String> paths) {

        /** Gives them up: they name the copies that landed on the other server ({@link MovedSites#forget}). */
        void forget() {
            MovedSites.forget(SiteDomainModel.CODE, Models.get(SiteDomainModel.class), this.domains);
            MovedSites.forget(SiteRedirectModel.CODE, Models.get(SiteRedirectModel.class), this.redirects);
            MovedSites.forget(ProtectedPathModel.CODE, Models.get(ProtectedPathModel.class), this.paths);
            MovedSites.forget(SiteModel.CODE, Models.get(SiteModel.class), List.of(this.site));
        }
    }

    /** @return the codes the site's records hold here; its addresses, redirects and paths stay with it in the trash */
    static @NonNull Codes codesOf(@NonNull Row site) {
        List<String> domains = new ArrayList<>();
        for (Row domain : Models.get(SiteDomainModel.class).find()
                .where(SiteDomainModel.SITE_ID.eq(site.get(SiteModel.ID))).all()) {
            domains.add(String.valueOf((Object) domain.get(SiteDomainModel.ID)));
        }
        List<String> redirects = new ArrayList<>();
        for (Row redirect : Models.get(SiteRedirectModel.class).find().noCache()
                .where(SiteRedirectModel.SITE_ID.eq(site.get(SiteModel.ID))).all()) {
            redirects.add(String.valueOf((Object) redirect.get(SiteRedirectModel.ID)));
        }
        List<String> paths = new ArrayList<>();
        for (Row path : Models.get(ProtectedPathModel.class).find().noCache()
                .where(ProtectedPathModel.SITE_ID.eq(site.get(SiteModel.ID))).all()) {
            paths.add(String.valueOf((Object) path.get(ProtectedPathModel.ID)));
        }
        return new Codes(String.valueOf((Object) site.get(SiteModel.ID)), domains, redirects, paths);
    }

    /**
     * Deletes each certificate naming only moved addresses and takes the moved names off the others, at once.
     *
     * @param spared certificate rows left as they are: those a landing still arriving here made for its own names
     */
    static void retireCertificates(@NonNull Set<String> moved, @NonNull Set<Integer> spared) {
        certificates(moved, false, spared);
    }

    /**
     * @param forwarding whether the moved addresses are forwarded: a certificate naming only them stays, renewing
     *                   nothing, its code given up, and one naming others too stays as it is, names included
     * @return the certificates naming other addresses too, by name
     */
    static @NonNull List<String> certificates(@NonNull Set<String> moved, boolean forwarding) {
        return certificates(moved, forwarding, Set.of());
    }

    private static @NonNull List<String> certificates(@NonNull Set<String> moved, boolean forwarding,
                                                      @NonNull Set<Integer> spared) {
        List<String> kept = new ArrayList<>();
        if (moved.isEmpty()) {
            return kept;
        }
        for (Row certificate : CertificateCoverage.candidates()) {
            List<String> names = CertificateCoverage.namesOf(certificate);
            if (names.stream().noneMatch(moved::contains) || spared.contains(certificate.get(CertificateModel.ID))) {
                continue;
            }
            if (moved.containsAll(names)) {
                if (forwarding) {
                    certificate.set(CertificateModel.AUTO_RENEW, false);
                    Models.get(CertificateModel.class).save(certificate);
                } else {
                    Models.get(CertificateModel.class).delete(certificate);
                }
                forget(CertificateModel.CODE, Models.get(CertificateModel.class),
                    List.of(String.valueOf((Object) certificate.get(CertificateModel.ID))));
            } else {
                if (!forwarding) {
                    narrow(certificate, names.stream().filter(name -> !moved.contains(name)).toList());
                }
                kept.add(String.valueOf((Object) certificate.get(CertificateModel.NICE_NAME)));
            }
        }
        return kept;
    }

    /** Stores {@code names} as the certificate's names, the ones its renewal orders. */
    private static void narrow(@NonNull Row certificate, @NonNull List<String> names) {
        certificate.set(CertificateModel.DOMAIN_NAMES_TEXT, String.join(",", names));
        Models.get(CertificateModel.class).save(certificate);
    }

    /**
     * Has this server order its own certificate for the names the row serves, by the renewal it holds due now
     * (AcmeService.findRenewalCandidates), as its own unattended order: the requester is a person of the other server.
     */
    private static void orderOwn(@NonNull Row certificate) {
        certificate.set(CertificateModel.REQUESTED_BY_USER_ID, null);
        certificate.set(CertificateModel.REQUESTED_BY_KIND, null);
        certificate.set(CertificateModel.NEXT_ATTEMPT_AT, Now.instant());
        Models.get(CertificateModel.class).save(certificate);
    }

    /** @return every column the row stores but those kept here, an instant as its ISO text, as a move carries it */
    static @NonNull Map<String, Object> wire(@NonNull Row row, @NonNull Schema schema,
                                            @NonNull Set<String> keptHere) {
        Map<String, Object> wire = new LinkedHashMap<>();
        for (Field<?, ?> field : schema.getFields().values()) {
            if (!field.storesOwnColumn() || keptHere.contains(field.getName())) {
                continue;
            }
            Object value = field.getValue(row);
            wire.put(field.getName(), value instanceof Instant instant ? instant.toString() : value);
        }
        return wire;
    }

    /** @return the row a carried wire stores here, with {@code keys} set over it, saved */
    static @NonNull Row stored(@NonNull Model model, @NonNull Schema schema, @NonNull Set<String> keptHere,
                               @NonNull Map<String, Object> wire, @NonNull Map<String, Object> keys) {
        return storedInto(model.createEmptyRow(), model, schema, keptHere, wire, keys);
    }

    /** @return {@code row}, new or stored here already, holding what the wire carries and {@code keys}, saved */
    static @NonNull Row storedInto(@NonNull Row row, @NonNull Model model, @NonNull Schema schema,
                                   @NonNull Set<String> keptHere, @NonNull Map<String, Object> wire,
                                   @NonNull Map<String, Object> keys) {
        for (Map.Entry<String, Object> entry : wire.entrySet()) {
            Field<?, ?> field = schema.getField(entry.getKey());
            if (field == null || !field.storesOwnColumn() || keptHere.contains(field.getName())) {
                continue;
            }
            Object value = entry.getValue();
            row.set(field.getName(), field instanceof DateTimeField && value instanceof String text
                ? Instant.parse(text) : value);
        }
        keys.forEach(row::set);
        model.save(row);
        return row;
    }

    /**
     * Gives up the codes the records held here: they name the copies that landed on the other server.
     *
     * AIDEV-NOTE: as the app's own code (AppMoves.forgetCode), so what a move away leaves in the trash never holds a
     * code the app coming back adopts again; a retired spelling still names the leftover until then.
     */
    private static void forget(RecordCodeBehaviour.@NonNull Allocated codes, @NonNull Model model,
                               @NonNull List<String> keys) {
        if (!keys.isEmpty()) {
            codes.forget(model, model.getResolvedDatasource(), keys);
        }
    }

    /** @return whether the site is in the trash, or serves an app that is: a move away's leftover */
    private static boolean siteInTrash(@NonNull Row site) {
        if (SiteModel.SOFT_DELETE.isTrashed(site)) {
            return true;
        }
        Integer appId = site.get(SiteModel.INSTANCE_ID);
        Row app = appId == null ? null : Models.get(InstanceModel.class).find().withTrashed().noCache()
            .where(InstanceModel.ID.eq(appId)).first();
        return app != null && InstanceModel.SOFT_DELETE.isTrashed(app);
    }

    /**
     * Adopts the code the wire carries for the stored record, taken from this app's leftover when that holds it: now,
     * or in {@code later}'s transaction.
     */
    private static void adopt(@Nullable List<Runnable> later, MoveWork.@NonNull Coded kind, int id,
                              @NonNull Map<String, Object> wire, @NonNull String here,
                              @NonNull Predicate<Row> leftover) {
        if (wire.get("@code") instanceof String code && !code.isBlank()) {
            if (later == null) {
                MoveWork.adoptCode(kind, id, code, leftover, here);
            } else {
                later.add(() -> MoveWork.adoptCode(kind, id, code, leftover, here));
            }
        }
    }

    private static @Nullable Object key(@NonNull Map<String, Object> wire) {
        return canonical(wire.get("@key"));
    }

    private static @Nullable Object canonical(@Nullable Object key) {
        return Row.canonicalKey(key);
    }

    /** @throws TypedFormatException when the carry's {@code key} is not a list of records */
    private static @NonNull List<Map<String, Object>> wires(@NonNull Map<String, Object> carried,
                                                            @NonNull String key) {
        List<Object> entries = Tree.optionalList(carried, key, "sites");
        List<Map<String, Object>> wires = new ArrayList<>(entries.size());
        for (int index = 0; index < entries.size(); index++) {
            wires.add(Tree.map(entries.get(index), Tree.index("sites." + key, index)));
        }
        return wires;
    }
}
