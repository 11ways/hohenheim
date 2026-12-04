package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.auth.OperatorTrustedWrites;
import be.elevenways.hohenheim.server.cms.SiteOperationHandlers;
import be.elevenways.hohenheim.server.cms.SiteWrites;
import be.elevenways.hohenheim.server.instance.MoveWork;
import be.elevenways.hohenheim.server.tls.CertificateCoverage;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.i18n.Microcopy;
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
 * What a move between servers carries of an app beside the app itself: the sites that serve it, their addresses and
 * the certificates those are served with, each keeping its code.
 *
 * AIDEV-NOTE: every column a row stores travels (Schema.getFields), but its id, its timestamps, the keys renumbered
 * on the other server and the bookkeeping that server stamps itself (a site's quota bucket); a column added to one of
 * these models travels without an edit here. An encrypted column travels as its plaintext inside the move's
 * encrypted archive and is encrypted again by the receiving server's keyring at its save. A site's access list and
 * login are records of this server alone: the site lands without them, and the outcome names it. Its trusted-target
 * mark travels as the reach this server gives it (OperatorTrustedWrites.carriedMark), never as the mover's rank.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class MovedSites {

    private static final Set<String> SITE_KEPT_HERE = Set.of("id", "created_at", "updated_at", "deleted_at",
        SiteModel.INSTANCE_ID.getName(), SiteModel.ACCESS_LIST_ID.getName(), SiteModel.AUTH_PROVIDER_ID.getName(),
        SiteModel.QUOTA_BUCKET.getName());

    private static final Set<String> DOMAIN_KEPT_HERE = Set.of("id", "created_at", "updated_at", "deleted_at",
        SiteDomainModel.SITE_ID.getName(), SiteDomainModel.CERTIFICATE_ID.getName());

    private static final Set<String> CERTIFICATE_KEPT_HERE = Set.of("id", "created_at", "updated_at", "deleted_at");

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

    private MovedSites() {
    }

    /** @return the sites serving the app, their addresses and certificates, as the move's archive carries them */
    static @NonNull Map<String, Object> carry(int appId) {
        List<Row> sites = Models.get(SiteModel.class).find().where(SiteModel.INSTANCE_ID.eq(appId)).all();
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
        for (Row site : sites) {
            Map<String, Object> wire = wire(site, SiteModel.SCHEMA, SITE_KEPT_HERE);
            wire.put(SiteModel.TARGET_TRUSTED.getName(), OperatorTrustedWrites.carriedMark(SiteModel.class, site));
            wire.put("@key", site.get(SiteModel.ID));
            wire.put("@code", RecordCodes.codeUnjudged(SiteModel.MODEL_ID, String.valueOf((Object) site.get(
                SiteModel.ID))));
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
        return carried;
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
        Set<String> moved = new HashSet<>(hostnames(carried));
        Set<Integer> leftSites = new HashSet<>();
        if (leftoverId != null) {
            // A move back ends the forward the move away left here, before anything of the app lands again.
            MoveForwards.end(leftoverId);
            // AIDEV-NOTE: a slug is unique among trashed sites too; the leftover is deleted for good once the landing
            // succeeded (AppMoveReceiver.replaceLeftover), and a landing that fails rolls this back with the rest.
            for (Row left : Models.get(SiteModel.class).find().withTrashed().noCache()
                    .where(SiteModel.INSTANCE_ID.eq(leftoverId)).all()) {
                leftSites.add(left.get(SiteModel.ID));
                left.set(SiteModel.SLUG, left.get(SiteModel.SLUG) + "-left-" + left.get(SiteModel.ID));
                MoveWork.run(leftoverId, () -> Models.get(SiteModel.class).save(left));
            }
        }
        String here = LinkedServers.ownName();
        Map<Object, Integer> certificates = new HashMap<>();
        for (Map<String, Object> wire : wires(carried, "certificates")) {
            Row row = stored(Models.get(CertificateModel.class), CertificateModel.SCHEMA, CERTIFICATE_KEPT_HERE, wire,
                Map.of());
            certificates.put(key(wire), row.get(CertificateModel.ID));
            if (Boolean.TRUE.equals(wire.get("@moves"))) {
                adopt(CERTIFICATES, row.get(CertificateModel.ID), wire, here, held -> false);
            } else {
                // A copy of a certificate that stays there too: it serves the moved names at once, and its renewal,
                // due now and ordered by this server as its own, orders only them; issued, it replaces the copy.
                narrow(row, CertificateCoverage.namesOf(row).stream().filter(moved::contains).toList());
                orderOwn(row);
            }
        }
        Map<Object, Integer> sites = new HashMap<>();
        List<String> leftBehind = new ArrayList<>();
        for (Map<String, Object> wire : wires(carried, "sites")) {
            Row row = stored(Models.get(SiteModel.class), SiteModel.SCHEMA, SITE_KEPT_HERE, wire,
                Map.of(SiteModel.INSTANCE_ID.getName(), appId));
            sites.put(key(wire), row.get(SiteModel.ID));
            adopt(SITES, row.get(SiteModel.ID), wire, here, held -> leftSites.contains(held.get(SiteModel.ID)));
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
            adopt(ADDRESSES, row.get(SiteDomainModel.ID), wire, here,
                held -> leftSites.contains(held.get(SiteDomainModel.SITE_ID)));
        }
        return leftBehind;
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
     * AIDEV-NOTE: while the addresses are forwarded (MoveForwards), a certificate naming only moved addresses stays,
     * renewing nothing: the forward answers TLS with it. Deleting it at once refused visitors whose DNS still sent
     * them here (a handshake without a certificate for the name, and no HTTPS at all where it was the last one). The
     * forward's end deletes it ({@link #retireCertificates}).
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
            List<String> domains = new ArrayList<>();
            for (Row domain : Models.get(SiteDomainModel.class).find()
                    .where(SiteDomainModel.SITE_ID.eq(site.get(SiteModel.ID))).all()) {
                domains.add(String.valueOf((Object) domain.get(SiteDomainModel.ID)));
            }
            String siteKey = String.valueOf((Object) site.get(SiteModel.ID));
            if (caller == null) {
                SiteOperationHandlers.deleteSite(site);
            } else {
                OperationPipeline.invoke(OperationRequest.of(SiteWrites.DELETE, CmsPlacementSurface.ADMIN_ACTION)
                    .caller(caller).subjectKeys(List.of(siteKey))).value();
            }
            forget(SiteDomainModel.CODE, Models.get(SiteDomainModel.class), domains);
            forget(SiteModel.CODE, Models.get(SiteModel.class), List.of(siteKey));
        }
        return certificates(moved, forwarding);
    }

    /** Deletes each certificate naming only moved addresses and takes the moved names off the others, at once. */
    static void retireCertificates(@NonNull Set<String> moved) {
        certificates(moved, false);
    }

    /**
     * @param keep whether a certificate naming only moved addresses stays, renewing nothing, its code given up
     * @return the certificates naming other addresses too, by name
     */
    private static @NonNull List<String> certificates(@NonNull Set<String> moved, boolean keep) {
        List<String> kept = new ArrayList<>();
        if (moved.isEmpty()) {
            return kept;
        }
        for (Row certificate : CertificateCoverage.candidates()) {
            List<String> names = CertificateCoverage.namesOf(certificate);
            if (names.stream().noneMatch(moved::contains)) {
                continue;
            }
            if (moved.containsAll(names)) {
                if (keep) {
                    certificate.set(CertificateModel.AUTO_RENEW, false);
                    Models.get(CertificateModel.class).save(certificate);
                } else {
                    Models.get(CertificateModel.class).delete(certificate);
                }
                forget(CertificateModel.CODE, Models.get(CertificateModel.class),
                    List.of(String.valueOf((Object) certificate.get(CertificateModel.ID))));
            } else {
                narrow(certificate, names.stream().filter(name -> !moved.contains(name)).toList());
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

    /** Adopts the code the wire carries for the stored record, taken from this app's leftover when that holds it. */
    private static void adopt(MoveWork.@NonNull Coded kind, int id, @NonNull Map<String, Object> wire,
                              @NonNull String here, @NonNull Predicate<Row> leftover) {
        if (wire.get("@code") instanceof String code && !code.isBlank()) {
            MoveWork.adoptCode(kind, id, code, leftover, here);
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
