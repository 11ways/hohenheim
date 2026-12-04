package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.server.dns.DnsNames;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.CallerChannel;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The addresses of a moved app on the name servers of the cluster: every address record of a zone a server here is
 * the primary of that names a moved address and points at the server the app left now points at the one it runs on.
 *
 * AIDEV-NOTE: each server repoints only the zones it owns (a secondary copy follows its primary's transfer), through
 * the same write the dynamic DNS update makes (save, then the zone's serial bumped and reloaded). A record pointing
 * anywhere else is left alone: it was not the move's to change. The master asks every server it manages and itself;
 * a name none repointed is the operator's to change, and the move's outcome says where it must point.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class AppMoveRepoints {

    private AppMoveRepoints() {
    }

    /**
     * Refuses an address this server already routes: the move would land a second claim on it.
     *
     * @throws Violations naming the address
     */
    static void requireAddressFree(@NonNull String hostname) {
        if (Models.get(SiteDomainModel.class).find().where(SiteDomainModel.HOSTNAME.eq(hostname)).count() > 0) {
            throw Violations.ofForm(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_address_taken")
                .withArg("address", hostname));
        }
    }

    /**
     * Repoints this server's records of the moved addresses, as the person the master speaks for.
     *
     * @param body {@code names}, {@code from_v4}, {@code from_v6}, {@code to_v4}, {@code to_v6}
     * @return {@code repointed}: the names whose records here now point at the new server
     */
    static @NonNull Map<String, Object> here(@NonNull Map<String, Object> body, @NonNull AccessContext person) {
        Set<String> names = new LinkedHashSet<>();
        for (String name : MovedSites.strings(body.get("names"))) {
            names.add(DnsNames.canonicalName(name));
        }
        Map<String, String> moves = new HashMap<>();
        put(moves, text(body.get("from_v4")), text(body.get("to_v4")));
        put(moves, text(body.get("from_v6")), text(body.get("to_v6")));
        List<String> repointed = ExecutionIdentity.supply(ExecutionIdentity.caller(person, CallerChannel.of(person)),
            () -> repoint(names, moves));
        return Map.of("repointed", repointed);
    }

    private static @NonNull List<String> repoint(@NonNull Set<String> names, @NonNull Map<String, String> moves) {
        List<String> repointed = new ArrayList<>();
        if (names.isEmpty() || moves.isEmpty()) {
            return repointed;
        }
        DnsRecordModel records = Models.get(DnsRecordModel.class);
        Map<Integer, Row> zones = new HashMap<>();
        for (Row record : records.find().where(DnsRecordModel.VALUE.in(List.copyOf(moves.keySet()))).all()) {
            if (!DnsRecordModel.isAddressType(record.get(DnsRecordModel.TYPE))) {
                continue;
            }
            Integer zoneId = record.get(DnsRecordModel.ZONE_ID);
            Row zone = zones.computeIfAbsent(zoneId, id -> Models.get(DnsZoneModel.class).findById(id));
            if (zone == null || DnsZoneModel.ROLE_SECONDARY.equals(DnsZoneModel.roleOf(zone))) {
                continue;
            }
            String name = DnsNames.canonicalName(DnsNames.absolute(zone.get(DnsZoneModel.ORIGIN),
                record.get(DnsRecordModel.NAME)));
            String to = moves.get(record.get(DnsRecordModel.VALUE));
            if (!names.contains(name) || to == null) {
                continue;
            }
            record.set(DnsRecordModel.VALUE, to);
            records.save(record);
            DnsZoneStore.INSTANCE.bumpSerialAndReload(zoneId);
            Blast.log("DNS: a moved app's address", name, "->", to);
            if (!repointed.contains(name)) {
                repointed.add(name);
            }
        }
        return repointed;
    }

    private static void put(@NonNull Map<String, String> moves, @Nullable String from, @Nullable String to) {
        if (from != null && to != null && !from.equals(to)) {
            moves.put(from, to);
        }
    }

    private static @Nullable String text(@Nullable Object value) {
        return value instanceof String text && !text.isBlank() ? text : null;
    }
}
