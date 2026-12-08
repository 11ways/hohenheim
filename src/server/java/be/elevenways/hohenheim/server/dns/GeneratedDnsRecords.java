package be.elevenways.hohenheim.server.dns;

import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.server.orm.GeneratedRows;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The system-write scope for DNS records nothing operator-facing authored, and the write
 * invariant that makes its attribution DERIVED rather than submitted.
 *
 * A generated row records WHO made it ({@code generated_by}), WHICH record authorized it
 * ({@code generated_for_model} / {@code generated_for_id}) and WHEN. That is enough for the
 * reclaim doctrine {@code DockerReclaim} already states one seam over, transposed to rows:
 * a sweep may remove a generated row only when {@code generated_by} names a source THIS
 * codebase owns AND the declaring record is gone. A row with NO attribution is never swept
 * automatically -- it may just as well be an operator's, and an unattributable resource is
 * only ever reclaimed on an explicit operator action. There is deliberately no sweeper yet:
 * {@code InternalDnsTxtPublisher.cleanup} removes its own row by exact tuple, and
 * {@code GameDomains} reconciles its rows by exact attribution on every change.
 *
 * AIDEV-NOTE: attribution is NEVER a unique key. Two concurrent ACME orders for the same
 * name legitimately publish two TXT rows with identical attribution, and a unique key would
 * make the second order fail for the first order's benefit.
 *
 * AIDEV-NOTE: since game domains the scope itself lives in {@link GeneratedRows},
 * SHARED with GeneratedInstanceFiles -- one {@code as(...)} block covers a materialization
 * that writes config files AND DNS rows, and TenantWrites' system-scope bypass keeps
 * answering for both. This class remains the DNS face: its source tokens and the guard
 * installation on DnsRecordModel.
 *
 * @author Jelle De Loecker
 */
public final class GeneratedDnsRecords {

    /** {@code generated_by} token for the ACME DNS-01 publisher. */
    public static final String SOURCE_ACME = "acme";

    /** {@code generated_by} token for the game-domains materializer. */
    public static final String SOURCE_GAME_DOMAIN = "game_domain";

    /** {@code generated_by} token for a person's dev namespace's wildcard address rows. */
    public static final String SOURCE_DEV_NAMESPACE = "dev_namespace";

    /** {@code generated_by} token for the address rows of the apps on a network of one's own. */
    public static final String SOURCE_OWN_NETWORK = "own_network";

    /** {@code generated_by} token for the names of the VPN's devices, attributed to the VPN connection. */
    public static final String SOURCE_VPN_DEVICE = "vpn_device";

    /** {@code generated_by} token for the names of the apps on a server's local network, attributed to it. */
    public static final String SOURCE_LOCAL_NETWORK = "local_network";

    /** {@code generated_by} token for the names added by hand to a network of one's own, attributed to it. */
    public static final String SOURCE_NETWORK_NAME = "network_name";

    private static volatile boolean installed;

    private GeneratedDnsRecords() {
    }

    /**
     * What a generated row is, and what declared it.
     *
     * @param source   a token this codebase owns, e.g. {@link #SOURCE_ACME}
     * @param forModel model id of the DECLARING record, null when nothing declares it
     * @param forId    primary key of the declaring record
     */
    public record Attribution(@NonNull String source, @Nullable String forModel,
                              @Nullable Integer forId) {

        GeneratedRows.Attribution shared() {
            return new GeneratedRows.Attribution(this.source, this.forModel, this.forId);
        }
    }

    /** A scope body that may fail the way the write it wraps fails. */
    @FunctionalInterface
    public interface Body {
        void run() throws Exception;
    }

    /**
     * Run a generated write: every DNS record (and generated instance file) written inside
     * is stamped with {@code attribution}, whatever the caller staged.
     */
    public static void as(@NonNull Attribution attribution, @NonNull Body body) throws Exception {
        GeneratedRows.as(attribution.shared(), body::run);
    }

    /**
     * Run a system REMOVAL of generated rows without authoring any: the declaring container
     * is going away and takes its generated rows with it (a zone delete). It grants no
     * authority to write attribution, only to remove rows that already carry it.
     */
    public static void sweeping(@NonNull Runnable body) {
        GeneratedRows.sweeping(body);
    }

    /** @return true when a system scope over generated rows is active on this thread */
    public static boolean inSystemScope() {
        return GeneratedRows.inSystemScope();
    }

    /** Removes generated rows whose declaring record is going away, then bumps the primary zones they sat in. */
    public static void removeAll(@NonNull List<Row> owned) {
        if (owned.isEmpty()) {
            return;
        }
        DnsRecordModel records = Models.get(DnsRecordModel.class);
        Set<Integer> zones = new LinkedHashSet<>();
        sweeping(() -> {
            for (Row row : owned) {
                zones.add(row.get(DnsRecordModel.ZONE_ID));
                records.delete(row);
            }
        });
        bumpZones(zones);
    }

    /**
     * Keeps a declarer's generated address rows to exactly {@code wanted} (name to IPv4) in one zone, removing its rows
     * anywhere else, then bumps the zones that changed; nothing is written when they already match.
     *
     * @param owned every row the declarer holds now, in any zone
     * @param what  what the rows are, for the failure's message
     */
    public static void keepAddresses(@NonNull Attribution attribution, int zoneId, @NonNull Map<String, String> wanted,
                                     @NonNull List<Row> owned, @NonNull String what) {
        DnsRecordModel records = Models.get(DnsRecordModel.class);
        Map<String, String> missing = new LinkedHashMap<>(wanted);
        List<Row> gone = new ArrayList<>();
        for (Row row : owned) {
            String name = row.get(DnsRecordModel.NAME);
            if (Objects.equals(row.get(DnsRecordModel.ZONE_ID), zoneId) && name != null
                    && Objects.equals(missing.get(name), row.get(DnsRecordModel.VALUE))) {
                missing.remove(name);
            } else {
                gone.add(row);
            }
        }
        if (missing.isEmpty() && gone.isEmpty()) {
            return;
        }
        Set<Integer> others = new LinkedHashSet<>();
        try {
            as(attribution, () -> {
                for (Row row : gone) {
                    others.add(row.get(DnsRecordModel.ZONE_ID));
                    records.delete(row.get(DnsRecordModel.ID));
                }
                for (Map.Entry<String, String> want : missing.entrySet()) {
                    Row row = records.createEmptyRow();
                    row.set(DnsRecordModel.ZONE_ID, zoneId);
                    row.set(DnsRecordModel.NAME, want.getKey());
                    row.set(DnsRecordModel.TYPE, DnsRecordModel.TYPE_A);
                    row.set(DnsRecordModel.VALUE, want.getValue());
                    row.set(DnsRecordModel.ENABLED, true);
                    records.save(row);
                }
            });
        } catch (RuntimeException failed) {
            throw failed;
        } catch (Exception failed) {
            throw new IllegalStateException(what + " could not be written", failed);
        }
        others.remove(zoneId);
        DnsZoneStore.INSTANCE.bumpSerialAndReload(zoneId);
        bumpZones(others);
    }

    /**
     * Bumps and reloads every touched zone this controller is primary for.
     *
     * AIDEV-NOTE: a secondary is skipped even when a row was just swept out of it -- the
     * rows an older version wrongly wrote into a replica come down on the next reconcile,
     * and bumping the replica's serial for that would suppress its genuine transfers.
     */
    public static void bumpZones(@NonNull Collection<Integer> zoneIds) {
        DnsZoneModel zones = Models.get(DnsZoneModel.class);
        for (Integer zoneId : zoneIds) {
            if (zoneId == null) {
                continue;
            }
            Row zone = zones.findById(zoneId);
            if (zone != null && DnsZoneModel.ROLE_PRIMARY.equals(DnsZoneModel.roleOf(zone))) {
                DnsZoneStore.INSTANCE.bumpSerialAndReload(zoneId);
            }
        }
    }

    /**
     * Install the attribution invariant on the DnsRecordModel write pipeline.
     *
     * AIDEV-NOTE: the write pipeline, not the resource or the API handler, for the same
     * reason SiteDomainRouteInvariant.installRouteInvariant gives: the CMS form, the peer API, the
     * zone-file import and any direct model.save all pass here and nothing else does. A
     * caller-supplied marker is REFUSED rather than silently stripped -- a write that claims
     * system ownership must never look like it succeeded.
     */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        GeneratedRows.installGuards(DnsRecordModel.SCHEMA, DnsRecordModel.class,
            new GeneratedRows.Columns(DnsRecordModel.GENERATED_BY,
                DnsRecordModel.GENERATED_FOR_MODEL, DnsRecordModel.GENERATED_FOR_ID,
                DnsRecordModel.GENERATED_AT),
            "dns_generated_readonly", "dns_generated_attribution");
    }
}
