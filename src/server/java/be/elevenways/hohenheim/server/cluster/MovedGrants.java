package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.model.RecordGrantModel;
import be.elevenways.zenit.auth.server.GrantableModel;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.peer.HeldRow;
import be.elevenways.zenit.common.peer.SharedModels;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.peer.PeerRecords;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The grants of this master on a thing that moves between servers, following it by its code, which a move keeps: rights
 * live on the master, which names a thing by the server it stands on.
 *
 * AIDEV-NOTE: the rule hangs on the thing LEAVING, never on a step of the move's protocol: no answer has to arrive for
 * it. A linked server's thing leaves when its record here goes ({@link PeerRecords.Departures}, in that transaction);
 * this server's own when a landed move takes it out of service ({@link #leaving}, before the trash revokes what is
 * given on it). Whatever moves along (an app's addresses, databases, containers and guards) leaves the same way.
 * AIDEV-NOTE: a right is never deleted while nobody knows where its thing stands. The new server may not have told of
 * it yet, so the grants wait under its code ({@link HeldRow#waitingKey}), giving nothing to anybody, until a sync of
 * any server brings the code ({@link #arrived}). A thing deleted on a linked server leaves here just as a moved one
 * does, so its grants wait too; restored there, it has them again. They end once {@link #WAITS} passed AND every
 * linked server is in step and has nothing under that code: then it is known to be gone.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class MovedGrants {

    /** How long the grants on a thing nobody told of wait at least: longer than any move takes. */
    static final Duration WAITS = Duration.ofDays(7);

    private MovedGrants() {
    }

    /** Listens for the things linked servers have no more. */
    static void install() {
        PeerRecords.Departures.SEAM.installSole((peer, model, records) -> {
            Map<String, String> codes = new LinkedHashMap<>();
            for (PeerRecords.KeptEntry record : records) {
                if (record.code() != null) {
                    codes.put(HeldRow.of(peer, record.key()).subjectKey(), record.code());
                }
            }
            follow(model, codes, true);
        });
    }

    /**
     * Records of this server that a landed move takes out of service here, before their delete and before they give up
     * their codes. On a server with a master the rights given on them are that master's to move; its own accounts'
     * end with the delete.
     */
    public static void leaving(@NonNull Identifier model, @NonNull Collection<?> keys) {
        if (LinkedServers.master() == null) {
            follow(model, RecordCodes.codesUnjudged(model, keys.stream().map(String::valueOf).toList()), false);
        }
    }

    /**
     * @param codes   by the key its grants name it by, the code of each thing that left there
     * @param perhaps whether one of them may stand on this server now
     */
    private static void follow(@NonNull Identifier model, @NonNull Map<String, String> codes, boolean perhaps) {
        // A kind no server tells its master of (a certificate) is never found again: its rights end where it did.
        if (codes.isEmpty() || !RecordGrants.isGrantable(model) || SharedModels.model(model) == null) {
            return;
        }
        ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.MOVED_GRANTS, () -> {
            Set<String> given = new HashSet<>();
            RecordGrants.listForRecords(model, codes.keySet())
                .forEach(grant -> given.add(grant.get(RecordGrantModel.RECORD_ID)));
            for (String left : given) {
                String code = codes.get(left);
                String here = perhaps ? standsHere(model, code) : null;
                String stands = here != null ? here : standsElsewhere(model, code);
                RecordGrants.moveToRecord(model, left, stands != null ? stands : HeldRow.waitingKey(code));
            }
        });
    }

    /**
     * After a sync: gives what waited to each thing some server has told of by now, and ends what waits for nothing.
     *
     * AIDEV-NOTE: a record of this server is looked at only once the wait is over: one that is leaving stands here still
     * until its delete, which would take the grants given back to it.
     */
    static void arrived() {
        ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.MOVED_GRANTS, () -> {
            Map<String, Instant> latest = new LinkedHashMap<>();
            Map<String, Identifier> models = new LinkedHashMap<>();
            for (Row grant : Models.get(RecordGrantModel.class).find().noCache()
                    .where(RecordGrantModel.RECORD_ID.startsWith(HeldRow.WAITING_PREFIX)).all()) {
                Identifier model = Identifier.tryParse(grant.get(RecordGrantModel.MODEL));
                String key = grant.get(RecordGrantModel.RECORD_ID);
                if (model != null) {
                    // A code is of one kind, so it names the model with it.
                    models.put(key, model);
                    latest.merge(key, grant.get(RecordGrantModel.CREATED_AT), (one, other) ->
                        one.isAfter(other) ? one : other);
                }
            }
            models.forEach((key, model) -> {
                String code = HeldRow.waitingCodeOf(key);
                boolean over = latest.get(key).plus(WAITS).isBefore(Now.instant());
                String elsewhere = standsElsewhere(model, code);
                String stands = elsewhere == null && over ? standsHere(model, code) : elsewhere;
                if (stands != null) {
                    RecordGrants.moveToRecord(model, key, stands);
                } else if (over && everyServerTells(model)) {
                    Blast.log("CLUSTER:", code, "stands on no server; the rights given on it end");
                    RecordGrants.revokeAllForRecord(model, key);
                }
            });
        });
    }

    /** @return whether each server this one manages answers, is in step and tells of that kind */
    private static boolean everyServerTells(@NonNull Identifier model) {
        for (Row server : LinkedServers.all()) {
            if (LinkedServers.roleOf(server) == LinkRole.MANAGES && (server.get(LinkedServerModel.IN_STEP_SINCE) == null
                    || server.get(LinkedServerModel.FAILING_SINCE) != null || ClusterRecords.wentBack(server)
                    || ClusterRecords.kinds(server.get(LinkedServerModel.SKIPPED)).contains(model))) {
                return false;
            }
        }
        return true;
    }

    /** @return the key of this server's own live record of that code, null for none */
    private static @Nullable String standsHere(@NonNull Identifier model, @NonNull String code) {
        String own = RecordCodes.keyOfCode(model, code);
        GrantableModel grantable = RecordGrants.grantableModel(model);
        return own != null && grantable != null && grantable.findLiveRow(own) != null ? own : null;
    }

    /** @return the key grants name the record of that code by on the linked server that has it, null for none */
    private static @Nullable String standsElsewhere(@NonNull Identifier model, @NonNull String code) {
        String peer = PeerRecords.holderOf(code);
        return peer == null ? null : PeerRecords.byCodes(peer, List.of(code)).stream()
            .filter(kept -> kept.model().equals(model)).findFirst()
            .map(kept -> HeldRow.of(peer, kept.key()).subjectKey()).orElse(null);
    }
}
