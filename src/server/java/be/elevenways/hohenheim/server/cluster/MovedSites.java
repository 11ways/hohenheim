package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.AccessListModel;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.ProtectedPathModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.SiteRedirectModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.auth.OperatorTrustedWrites;
import be.elevenways.hohenheim.server.cms.SiteOperationHandlers;
import be.elevenways.hohenheim.server.cms.SiteWrites;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * What a move between servers carries of the sites it moves (those serving the app, or the address of its own that
 * moves): the sites, their addresses, the certificates those are served with, their redirects and their protected
 * paths, each keeping its code.
 *
 * AIDEV-NOTE: every column a row stores travels (Schema.getFields), but its id, its timestamps, the keys renumbered
 * on the other server and the bookkeeping that server stamps itself (a site's quota bucket); a column added to one of
 * these models travels without an edit here. An encrypted column travels as its plaintext inside the move's
 * encrypted archive and is encrypted again by the receiving server's keyring at its save. A site's access list and
 * login are records of this server alone: the site lands without them, and the outcome names it. A protected path
 * cannot land without its access list (the column is required): it lands guarded by the access list of the same
 * name on the receiving server, as a backup target is found there by its name, and a move to a server holding no
 * list of that name is refused before anything changes, naming the list: the plan names the lists its paths need
 * ({@link #ACCESS_LISTS}) and the ticket answers which of those the server lacks ({@link #ACCESS_LISTS_LACKING}), so
 * no server learns another's other list names. Its
 * trusted-target mark travels as the reach this server gives it (OperatorTrustedWrites.carriedMark), never as the
 * mover's rank. A site's move facts (SiteMoveFacts) are this server's, never the copy's. Redirects and protected
 * paths are carried only to a server that says it takes them ({@link #CARRIES} in its ticket), so an older one never
 * drops them in silence.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class MovedSites {

    /** The ticket answer's key naming what of a site the server lands beside its record, names and certificates. */
    static final String CARRIES = "carries";

    /** The plan's key listing the names of the access lists the carried protected paths are guarded by. */
    static final String ACCESS_LISTS = "access_lists";

    /** The ticket answer's key listing which of the lists the plan named the receiving server holds none of. */
    static final String ACCESS_LISTS_LACKING = "access_lists_lacking";

    /** A protected path's wire key naming its access list here, which the receiving server binds it to by name. */
    private static final String PATH_LIST = "@access_list";

    /** What this build lands beside a site's record, names and certificates, as its ticket answers it. */
    static final List<String> CARRIED = List.of("redirects", "protected_paths");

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

    private MovedSites() {
    }

    /** @return the sites serving the app, as the move's archive carries them ({@link #carry(List)}) */
    static @NonNull Map<String, Object> carry(int appId) {
        return carry(Models.get(SiteModel.class).find().where(SiteModel.INSTANCE_ID.eq(appId)).all());
    }

    /**
     * @return the address of its own {@code siteId} as the move's archive carries it ({@link #carry(List)}), trashed
     *         or not: a retire the settle finishes reads the names of the record it took out of service
     */
    static @NonNull Map<String, Object> carrySite(int siteId) {
        Row site = StoredRows.byId(Models.get(SiteModel.class), siteId);
        return carry(site == null ? List.of() : List.of(site));
    }

    /**
     * @return the sites, their addresses and certificates, and the redirects and protected paths they have (those
     *         keys only when there are any, so a carry of sites without them is the shape it always was)
     */
    private static @NonNull Map<String, Object> carry(@NonNull List<Row> sites) {
        List<Integer> siteIds = sites.stream().map(site -> (Integer) site.get(SiteModel.ID)).toList();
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
        for (Row site : sites) {
            Map<String, Object> wire = wire(site, SiteModel.SCHEMA, SITE_KEPT_HERE);
            if (wire.containsKey(SiteModel.SETTINGS.getName())) {
                wire.put(SiteModel.SETTINGS.getName(), SiteMoveFacts.without(site.get(SiteModel.SETTINGS)));
            }
            wire.put(SiteModel.TARGET_TRUSTED.getName(), OperatorTrustedWrites.carriedMark(SiteModel.class, site));
            wire.put("@key", site.get(SiteModel.ID));
            wire.put("@code", RecordCodes.codeUnjudged(SiteModel.MODEL_ID, String.valueOf((Object) site.get(
                SiteModel.ID))));
            for (Row path : Models.get(ProtectedPathModel.class).find().noCache()
                    .where(ProtectedPathModel.SITE_ID.eq(site.get(SiteModel.ID))).all()) {
                Map<String, Object> part = part(path, ProtectedPathModel.SCHEMA, PATH_KEPT_HERE,
                    ProtectedPathModel.MODEL_ID, path.get(ProtectedPathModel.ID), site.get(SiteModel.ID));
                Row list = path.get(ProtectedPathModel.ACCESS_LIST_ID) == null ? null
                    : Models.get(AccessListModel.class).findById(path.get(ProtectedPathModel.ACCESS_LIST_ID));
                part.put(PATH_LIST, list == null ? null : list.get(AccessListModel.NAME));
                part.put("@site_name", site.get(SiteModel.NAME));
                pathWire.add(part);
            }
            for (Row redirect : Models.get(SiteRedirectModel.class).find().noCache()
                    .where(SiteRedirectModel.SITE_ID.eq(site.get(SiteModel.ID))).all()) {
                redirectWire.add(part(redirect, SiteRedirectModel.SCHEMA, REDIRECT_KEPT_HERE,
                    SiteRedirectModel.MODEL_ID, redirect.get(SiteRedirectModel.ID), site.get(SiteModel.ID)));
            }
            wire.put("@left_behind", site.get(SiteModel.ACCESS_LIST_ID) != null
                || site.get(SiteModel.AUTH_PROVIDER_ID) != null);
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
        return carried;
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
     * @return the words a move is refused in when its sites have redirects or protected paths and the server it goes
     *         to does not say it lands them (a build before it did), or a path's access list has no namesake there;
     *         null when it lands what the carry holds
     * @param lacking the ticket's list of the named access lists that server lacks ({@link #accessListsLacking})
     */
    static @Nullable Microcopy notCarried(@NonNull Map<String, Object> carried, @Nullable Object carries,
                                          @Nullable Object lacking, @NonNull String server) {
        for (String part : CARRIED) {
            if (carried.containsKey(part) && !(carries instanceof List<?> listed && listed.contains(part))) {
                return HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_target_keeps_" + part)
                    .withArg("server", server);
            }
        }
        for (Map<String, Object> wire : wires(carried, CARRIED.get(1))) {
            // A server that did not answer which lists it lacks is judged to lack them all: refused, never dropped.
            if (!(lacking instanceof List<?> lacks) || lacks.contains(wire.get(PATH_LIST))) {
                return listMissing(wire, server);
            }
        }
        return null;
    }

    /** @return the names of the access lists the carry's protected paths are guarded by here, each once */
    static @NonNull List<String> accessListsNeeded(@NonNull Map<String, Object> carried) {
        Set<String> names = new LinkedHashSet<>();
        for (Map<String, Object> wire : wires(carried, CARRIED.get(1))) {
            names.add(String.valueOf(wire.get(PATH_LIST)));
        }
        return List.copyOf(names);
    }

    /**
     * @return which of the access lists a plan named this server holds none of, as its ticket answers it; null when
     *         the plan named no readable list (a master that did not pass them on), which its source reads as every
     *         list lacking, so a path is refused before anything stops, never dropped
     */
    static @Nullable List<String> accessListsLacking(@Nullable Object needed) {
        if (!(needed instanceof List<?> listed)) {
            return null;
        }
        List<String> named = new ArrayList<>();
        listed.forEach(name -> named.add(String.valueOf(name)));
        List<String> lacking = new ArrayList<>(named);
        if (!named.isEmpty()) {
            for (Row list : Models.get(AccessListModel.class).find().noCache()
                    .where(AccessListModel.NAME.in(named)).all()) {
                lacking.remove(String.valueOf((Object) list.get(AccessListModel.NAME)));
            }
        }
        return lacking;
    }

    private static @NonNull Microcopy listMissing(@NonNull Map<String, Object> wire, @NonNull String server) {
        return HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_target_lacks_access_list")
            .withArg("server", server).withArg("list", String.valueOf(wire.get(PATH_LIST)))
            .withArg("path", String.valueOf(wire.get(ProtectedPathModel.PATH.getName())))
            .withArg("site", String.valueOf(wire.get("@site_name")));
    }

    /**
     * @return the addresses a carry moves, lowercased
     * @throws TypedFormatException for a carry this build does not read
     */
    static @NonNull List<String> hostnames(@NonNull Map<String, Object> carried) {
        return Tree.stringList(carried, "hostnames", "sites");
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
     * What a move's outcome says of each protected path it carried: the access list of the same name on the server it
     * landed on guards it now, a list of that server's own whose people may differ from this one's.
     *
     * @param server the name of the server it moved to
     * @param from   the name of the server it left
     * @throws TypedFormatException for a carry this build does not read
     */
    static @NonNull List<Microcopy> guardedPaths(@NonNull Map<String, Object> carried, @NonNull String server,
                                                 @NonNull String from) {
        List<Microcopy> lines = new ArrayList<>();
        for (Map<String, Object> wire : wires(carried, CARRIED.get(1))) {
            lines.add(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_path_guarded")
                .withArg("path", String.valueOf(wire.get(ProtectedPathModel.PATH.getName())))
                .withArg("site", String.valueOf(wire.get("@site_name")))
                .withArg("list", String.valueOf(wire.get(PATH_LIST)))
                .withArg("server", server).withArg("from", from));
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
     * @return the names of the sites that landed without their access list or login
     * @throws DomainRefusal (IN_USE) when another record here holds a code one of them carries, naming it
     */
    static @NonNull List<String> land(@NonNull Map<String, Object> carried, int appId, @Nullable Integer leftoverId) {
        List<Row> left = leftoverId == null ? List.of() : Models.get(SiteModel.class).find().withTrashed().noCache()
            .where(SiteModel.INSTANCE_ID.eq(leftoverId)).all();
        if (leftoverId != null) {
            // A move back ends the forward the move away left here, before anything of the app lands again.
            MoveForwards.end(leftoverId);
        }
        return land(carried, appId, left, Map.of(), null).leftBehind();
    }

    /**
     * What an address of its own's records left of its landing: the site landed arriving, the sites landed without
     * their access list or login, and what its landing's last transaction does once its files are here.
     *
     * @param finish ends the forward its leftover here kept and adopts every code it carries, its leftover's included
     */
    record AddressLanding(int siteId, @NonNull List<String> leftBehind, @NonNull List<Runnable> finish) {
    }

    /**
     * {@link #land(Map, int, Integer)} of an address of its own: it serves no app, what a move away left of it is its
     * own trashed record, and it lands arriving ({@code facts}, SiteMoveFacts.MOVE_FROM) until its files are here.
     *
     * AIDEV-NOTE: its codes are NOT adopted here: its files land between these records and the end of its arrival,
     * and a landing that fails there must cost no record its code. The leftover's codes, and the forward it keeps,
     * pass to the landed records only in the landing's last transaction ({@link AddressLanding#finish}), with the end
     * of the arrival, as an app's sites land in its last one. Only the leftover's slug is taken now (a slug is unique
     * among trashed sites too): a landing taken back gives it back ({@link #restoreSlug}).
     */
    static @NonNull AddressLanding landAddress(@NonNull Map<String, Object> carried, @Nullable Row leftover,
                                               @NonNull Map<String, Object> facts) {
        List<Runnable> finish = new ArrayList<>();
        if (leftover != null) {
            int leftId = leftover.get(SiteModel.ID);
            finish.add(() -> MoveForwards.endAddress(leftId));
        }
        Landed landed = SiteMoveFacts.byMove(() -> land(carried, null,
            leftover == null ? List.of() : List.of(leftover), facts, finish));
        if (landed.sites().size() != 1) {
            throw new IllegalStateException("An address lands as one site; the archive carried "
                + landed.sites().size());
        }
        return new AddressLanding(landed.sites().getFirst(), landed.leftBehind(), List.copyOf(finish));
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

    /** The sites a landing stored, by their new keys, and those that landed without their access list or login. */
    private record Landed(@NonNull List<String> leftBehind, @NonNull List<Integer> sites) {
    }

    /**
     * @param leftovers the trashed sites an earlier move away left of what lands: they give up their slugs and codes
     * @param facts     the move facts each landed site's settings take (SiteMoveFacts), none for an app's sites
     * @param later     where the code adoptions go to run in a later transaction; null adopts them here
     */
    private static @NonNull Landed land(@NonNull Map<String, Object> carried, @Nullable Integer appId,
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
            Integer leftApp = renamed.get(SiteModel.INSTANCE_ID);
            if (leftApp != null) {
                MoveWork.run(leftApp, () -> Models.get(SiteModel.class).save(renamed));
            } else {
                MoveWork.runSite(leftId, () -> Models.get(SiteModel.class).save(renamed));
            }
        }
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
        Map<Object, Integer> sites = new HashMap<>();
        List<Integer> landed = new ArrayList<>();
        List<String> leftBehind = new ArrayList<>();
        for (Map<String, Object> wire : wires(carried, "sites")) {
            Map<String, Object> keys = new HashMap<>();
            keys.put(SiteModel.INSTANCE_ID.getName(), appId);
            if (!facts.isEmpty()) {
                Map<String, Object> settings = SiteMoveFacts.without(wire.get(SiteModel.SETTINGS.getName()));
                settings.putAll(facts);
                // What a take-back of this landing deletes: the certificates it made, none that were here before.
                settings.put(SiteMoveFacts.MOVE_CERTIFICATES, List.copyOf(certificates.values()));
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
            if (Boolean.TRUE.equals(wire.get("@left_behind"))) {
                leftBehind.add(String.valueOf((Object) row.get(SiteModel.NAME)));
            }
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
            // Its access list is this server's namesake of the one it had there; none refuses the landing in words.
            Row list = wire.get(PATH_LIST) == null ? null : Models.get(AccessListModel.class).find().noCache()
                .where(AccessListModel.NAME.eq(String.valueOf(wire.get(PATH_LIST)))).first();
            if (list == null) {
                throw Violations.ofForm(listMissing(wire, here));
            }
            Map<String, Object> keys = new HashMap<>();
            keys.put(ProtectedPathModel.SITE_ID.getName(), sites.get(canonical(wire.get("@site"))));
            keys.put(ProtectedPathModel.ACCESS_LIST_ID.getName(), list.get(AccessListModel.ID));
            Row row = stored(Models.get(ProtectedPathModel.class), ProtectedPathModel.SCHEMA, PATH_KEPT_HERE, wire,
                keys);
            adopt(later, PATHS, row.get(ProtectedPathModel.ID), wire, here,
                held -> leftSites.contains(held.get(ProtectedPathModel.SITE_ID)));
        }
        return new Landed(leftBehind, landed);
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

    /**
     * Takes the site out of service here through the site delete every surface uses: in the trash, routed no more;
     * as the person whose move it is, or, for the settle the system runs, through the delete's own body.
     */
    static void takeOutOfService(@NonNull Row site, @Nullable AccessContext caller) {
        if (caller == null) {
            SiteOperationHandlers.deleteSite(site);
        } else {
            OperationPipeline.invoke(OperationRequest.of(SiteWrites.DELETE, CmsPlacementSurface.ADMIN_ACTION)
                .caller(caller).subjectKeys(List.of(String.valueOf((Object) site.get(SiteModel.ID))))).value();
        }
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
