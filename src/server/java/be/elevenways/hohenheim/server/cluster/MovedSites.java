package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.cms.SiteOperationHandlers;
import be.elevenways.hohenheim.server.cms.SiteWrites;
import be.elevenways.hohenheim.server.tls.CertificateCoverage;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.model.Schema;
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

/**
 * What a move between servers carries of an app beside the app itself: the sites that serve it, their addresses and
 * the certificates those are served with, each keeping its code.
 *
 * AIDEV-NOTE: every column a row stores travels (Schema.getFields), but its id, its timestamps, the keys renumbered
 * on the other server and the bookkeeping that server stamps itself (a site's quota bucket); a column added to one of
 * these models travels without an edit here. An encrypted column travels as its plaintext inside the move's
 * encrypted archive and is encrypted again by the receiving server's keyring at its save. A site's access list and
 * login are records of this server alone: the site lands without them, and the outcome names it.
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

    /** @return the addresses a carry moves, lowercased */
    static @NonNull List<String> hostnames(@NonNull Map<String, Object> carried) {
        return strings(carried.get("hostnames"));
    }

    /**
     * Stores what {@link #carry} carried for the app {@code appId} landed here, each record keeping its code where it
     * leaves the other server; the caller's transaction takes all of it back on a failure.
     *
     * @return the names of the sites that landed without their access list or login
     */
    static @NonNull List<String> land(@NonNull Map<String, Object> carried, int appId) {
        Set<String> moved = new HashSet<>(hostnames(carried));
        Map<Object, Integer> certificates = new HashMap<>();
        for (Map<String, Object> wire : maps(carried.get("certificates"))) {
            Row row = stored(Models.get(CertificateModel.class), CertificateModel.SCHEMA, CERTIFICATE_KEPT_HERE, wire,
                Map.of());
            certificates.put(key(wire), row.get(CertificateModel.ID));
            if (Boolean.TRUE.equals(wire.get("@moves"))) {
                adopt(CertificateModel.CODE, Models.get(CertificateModel.class), row.get(CertificateModel.ID), wire);
            } else {
                // A copy of a certificate that stays there too: its renewal here orders only the names served here.
                narrow(row, CertificateCoverage.namesOf(row).stream().filter(moved::contains).toList());
            }
        }
        Map<Object, Integer> sites = new HashMap<>();
        List<String> leftBehind = new ArrayList<>();
        for (Map<String, Object> wire : maps(carried.get("sites"))) {
            Row row = stored(Models.get(SiteModel.class), SiteModel.SCHEMA, SITE_KEPT_HERE, wire,
                Map.of(SiteModel.INSTANCE_ID.getName(), appId));
            sites.put(key(wire), row.get(SiteModel.ID));
            adopt(SiteModel.CODE, Models.get(SiteModel.class), row.get(SiteModel.ID), wire);
            if (Boolean.TRUE.equals(wire.get("@left_behind"))) {
                leftBehind.add(String.valueOf((Object) row.get(SiteModel.NAME)));
            }
        }
        for (Map<String, Object> wire : maps(carried.get("domains"))) {
            Map<String, Object> keys = new HashMap<>();
            keys.put(SiteDomainModel.SITE_ID.getName(), sites.get(canonical(wire.get("@site"))));
            keys.put(SiteDomainModel.CERTIFICATE_ID.getName(), wire.get("@certificate") == null ? null
                : certificates.get(canonical(wire.get("@certificate"))));
            Row row = stored(Models.get(SiteDomainModel.class), SiteDomainModel.SCHEMA, DOMAIN_KEPT_HERE, wire, keys);
            adopt(SiteDomainModel.CODE, Models.get(SiteDomainModel.class), row.get(SiteDomainModel.ID), wire);
        }
        return leftBehind;
    }

    /**
     * Takes out of service here what moved away, once it runs on the other server: the sites still serving the app
     * through the site delete every surface uses, then each certificate naming only moved addresses, and the moved
     * names out of each certificate naming others too, so its renewal here orders only the names served here. Each
     * step reads what is left first, so a retire asked again finishes what one before left.
     *
     * AIDEV-NOTE: a settle after a restart has no caller. System work holds no capability on a site (the record
     * walk answers a context without an account ANONYMOUS), so the scoped read of the delete refuses it; the settle
     * runs the delete's own body instead, the move it settles having been authorized when it was asked.
     *
     * @param moved the addresses that moved, lowercased
     * @param caller the person whose move this is; null for the settle the system runs
     * @return the certificates kept here because they name other addresses too, by name
     * @throws RuntimeException when a delete was refused; what was done before stays done
     */
    static @NonNull List<String> retire(int appId, @NonNull Set<String> moved, @Nullable AccessContext caller) {
        for (Row site : Models.get(SiteModel.class).find().where(SiteModel.INSTANCE_ID.eq(appId)).all()) {
            if (caller == null) {
                SiteOperationHandlers.deleteSite(site);
                continue;
            }
            OperationPipeline.invoke(OperationRequest.of(SiteWrites.DELETE, CmsPlacementSurface.ADMIN_ACTION)
                .caller(caller).subjectKeys(List.of(String.valueOf((Object) site.get(SiteModel.ID))))).value();
        }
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
                Models.get(CertificateModel.class).delete(certificate);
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

    private static @NonNull Map<String, Object> wire(@NonNull Row row, @NonNull Schema schema,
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

    private static @NonNull Row stored(@NonNull Model model, @NonNull Schema schema, @NonNull Set<String> keptHere,
                                       @NonNull Map<String, Object> wire, @NonNull Map<String, Object> keys) {
        Row row = model.createEmptyRow();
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

    private static void adopt(RecordCodeBehaviour.@NonNull Allocated codes, @NonNull Model model, @NonNull Object id,
                              @NonNull Map<String, Object> wire) {
        if (wire.get("@code") instanceof String code && !code.isBlank()) {
            codes.adopt(model, String.valueOf(id), code);
        }
    }

    private static @Nullable Object key(@NonNull Map<String, Object> wire) {
        return canonical(wire.get("@key"));
    }

    private static @Nullable Object canonical(@Nullable Object key) {
        return Row.canonicalKey(key);
    }

    @SuppressWarnings("unchecked")
    private static @NonNull List<Map<String, Object>> maps(@Nullable Object value) {
        List<Map<String, Object>> maps = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object entry : list) {
                if (entry instanceof Map<?, ?> map) {
                    maps.add((Map<String, Object>) map);
                }
            }
        }
        return maps;
    }

    static @NonNull List<String> strings(@Nullable Object value) {
        List<String> strings = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object entry : list) {
                strings.add(String.valueOf(entry));
            }
        }
        return strings;
    }
}
