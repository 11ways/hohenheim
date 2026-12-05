package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.model.GitProviderModel;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.resource.HeldRecords.Holder;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.ModelChanges;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.peer.PeerRecords;
import be.elevenways.zenit.server.peer.SharedRow;
import be.elevenways.zenit.server.peer.SharedStates;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The state kind of the Git connections a server holds a copy of: what it SAYS it holds, each copy by its code and
 * the version of its home's it holds, which its master reads as where a connection is used.
 *
 * AIDEV-NOTE: a home's held_by is the list of servers it may hand a renewal to, never the truth of who holds a copy:
 * a let-go it did not hear leaves a name too many there. Where a connection is used is what each server tells of its
 * own copies, read on the master at every sync like any state, so it follows a copy removed while its home was
 * silent at the next round. An entry carries the code and the version alone, never a value of the connection.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class GitConnectionHolds {

    /** The kind a server's held copies are offered and kept under. */
    public static final Identifier KIND = HohenheimIds.id("git_connection_held");

    private static final AtomicBoolean DECLARED = new AtomicBoolean();

    private GitConnectionHolds() {
    }

    /** Offers this server's held copies to its master, once however often the handlers install. */
    public static void declare() {
        if (DECLARED.compareAndSet(false, true)) {
            SharedStates.declare(KIND, GitConnectionHolds.class, GitConnectionHolds::entries);
            GitProviderModel connections = Models.get(GitProviderModel.class);
            ModelChanges.listenRows(connections, rows -> SharedStates.changed(KIND,
                connections.getResolvedDatasource()));
        }
    }

    /** @return one entry per copy held here, keyed by its code: one read of the copies and one of their codes */
    private static @NonNull List<SharedRow> entries() {
        GitProviderModel model = Models.get(GitProviderModel.class);
        Map<String, Object> versions = new LinkedHashMap<>();
        for (Row copy : model.find().noCache().where(GitProviderModel.HOME_TOKEN.isNotNull()).all()) {
            versions.put(String.valueOf((Object) copy.get(GitProviderModel.ID)), copy.get(GitProviderModel.HOME_VERSION));
        }
        List<SharedRow> entries = new ArrayList<>();
        if (versions.isEmpty()) {
            return entries;
        }
        RecordCodes.codesUnjudged(GitProviderModel.MODEL_ID, versions.keySet()).forEach((key, code) -> {
            Map<String, Object> told = new LinkedHashMap<>();
            told.put("version", versions.get(key));
            entries.add(new SharedRow(code, null, code, Zenit.DRY.toJson(told)));
        });
        return entries;
    }

    /**
     * @return the names of the servers this one manages that say they hold a copy of the connection {@code code},
     *         sorted; empty on a server that manages none, which hears no server's word
     */
    public static @NonNull List<String> usedOn(@NonNull String code) {
        return ClusterLists.perRequest("held_codes", KIND, GitConnectionHolds::readHolders)
            .getOrDefault(code, List.of());
    }

    /** {@link #usedOn(String)} of a connection or copy stored here: every code here read once per request. */
    static @NonNull List<String> usedOn(@NonNull Row connection) {
        if (ClusterLists.servers().isEmpty()) {
            return List.of();
        }
        String code = ClusterLists.perRequest("own_codes", KIND, GitConnectionHolds::readCodes)
            .get(String.valueOf((Object) connection.get(GitProviderModel.ID)));
        return code == null ? List.of() : usedOn(code);
    }

    /** @return per key of a connection or copy stored here, its code: one read of the keys and one of the codes */
    private static @NonNull Map<String, String> readCodes() {
        List<String> keys = new ArrayList<>();
        for (Row connection : Models.get(GitProviderModel.class).find().noCache().all()) {
            keys.add(String.valueOf((Object) connection.get(GitProviderModel.ID)));
        }
        return keys.isEmpty() ? Map.of() : RecordCodes.codesUnjudged(GitProviderModel.MODEL_ID, keys);
    }

    /** @return per code, the names of the servers saying they hold it; one read of every kept entry of the kind */
    private static @NonNull Map<String, List<String>> readHolders() {
        Map<String, Holder> servers = ClusterLists.servers();
        Map<String, TreeSet<String>> names = new HashMap<>();
        if (!servers.isEmpty()) {
            for (PeerRecords.PeerKept kept : PeerRecords.everyPeer(KIND)) {
                Holder server = servers.get(kept.peer());
                if (server != null) {
                    names.computeIfAbsent(kept.record().key(), code -> new TreeSet<>()).add(server.name());
                }
            }
        }
        Map<String, List<String>> holders = new HashMap<>();
        names.forEach((code, held) -> holders.put(code, List.copyOf(held)));
        return holders;
    }
}
