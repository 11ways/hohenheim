package be.elevenways.hohenheim.server.network;

import be.elevenways.hohenheim.ControlPlaneFences;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.model.NetworkNameModel;
import be.elevenways.hohenheim.model.UniqueKey;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.DuplicateKeyException;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.lease.LeaseKeys;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * THE taken-check of the names added by hand to networks, a local network's and a network of one's own alike: both
 * land in the one inside zone of the ending, so one whole name is added once across them, judged by both writers
 * (LocalNetworks, OwnNetworkNames) and said in the same words when the unique index of one network wins a race.
 *
 * AIDEV-NOTE: a lost race on PostgreSQL aborts its transaction, so {@link #lostRace} reads nothing: its words come from
 * the whole name the writer already holds, as the check that would have refused it says them.
 *
 * AIDEV-NOTE: the two kinds' unique indexes cannot see each other (a local network's name against a network of one's
 * own's), so the check itself is the guarantee across them: it runs under ONE lease every added name's write takes
 * until its transaction ends ({@link #NAMES}, ControlPlaneFences), inside the save's own transaction
 * (NetworkNameModel saves atomically). A rival write of any kind waits for it, then reads the committed name.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class AddedNames {

    /** The unique index of a local network's added names (M025_SandboxesAndComputers). */
    static final UniqueKey LOCAL_KEY = UniqueKey.of(NetworkNameModel.class, "network_names_local_network_name",
        "local_network_id", "name");

    /** The unique index of a network of one's own's added names (M026_GuestAndNetworkNames). */
    static final UniqueKey OWN_KEY = UniqueKey.of(NetworkNameModel.class, "network_names_network_name", "network_id",
        "name");

    /** THE space every added name's taken-check and write serializes on, of either kind. */
    private static final LeaseKeys.Singleton NAMES = LeaseKeys.singleton(HohenheimIds.id("added_names"),
        "hohenheim_added_names");

    private AddedNames() {
    }

    /** @return the lease key every added name's write holds, which a journey racing two writers names */
    public static @NonNull String namesKey() {
        return NAMES.key();
    }

    /**
     * Refuses an added name whose whole name another added name already answers, on its own network or any other,
     * holding the added names' lease until the write's transaction ends.
     *
     * @param row   the row being written, its owner and name as its judge made them
     * @param whole the whole name it answers
     * @throws Violations on the name, in words naming where the other one was added
     */
    static void requireFree(@NonNull Row row, @NonNull String whole) {
        ControlPlaneFences.hold(Models.get(NetworkNameModel.class), NAMES.key());
        Object id = row.get(NetworkNameModel.ID);
        List<Row> others = new ArrayList<>();
        for (Row other : Models.get(NetworkNameModel.class).find().noCache().all()) {
            if (!Objects.equals(other.get(NetworkNameModel.ID), id)) {
                others.add(other);
            }
        }
        Map<Integer, String> labels = labelsOf(others);
        for (Row other : others) {
            if (whole.equals(wholeOf(other, labels))) {
                throw Violations.ofField(NetworkNameModel.NAME.getName(), row.get(NetworkNameModel.NAME),
                    takenWords(row, other, whole));
            }
        }
    }

    /**
     * The refusal of an added name that lost a race to its network's unique index: another write committed the same
     * name on the same network between this one's check and its insert.
     *
     * @param local whether the name was written on a local network, else on a network of one's own
     * @param whole the whole name it answers
     * @return the check's words for a name taken on its own network, null for a duplicate of another index
     */
    public static @Nullable Violations lostRace(@NonNull DuplicateKeyException lost, boolean local,
                                                @NonNull String whole) {
        if (!(local ? LOCAL_KEY : OWN_KEY).refused(lost)) {
            return null;
        }
        return Violations.ofField(NetworkNameModel.NAME.getName(), whole,
            HohenheimMicrocopy.VIOLATIONS.of(local ? "local_name_taken" : "added_name_taken").withArg("name", whole));
    }

    /** @return the whole name a stored added name answers, by the labels of the networks of one's own named */
    private static @Nullable String wholeOf(@NonNull Row name, @NonNull Map<Integer, String> labels) {
        if (name.get(NetworkNameModel.LOCAL_NETWORK_ID) != null) {
            return LocalNetworkNames.wholeOf(name.get(NetworkNameModel.NAME), PrivateNames.ending());
        }
        String label = name.get(NetworkNameModel.NETWORK_ID) instanceof Integer network ? labels.get(network) : null;
        return label == null ? null : OwnNetworkNames.wholeOf(name.get(NetworkNameModel.NAME), label);
    }

    /** @return the labels of the networks of one's own these names are on, by id, read at once */
    private static @NonNull Map<Integer, String> labelsOf(@NonNull List<Row> names) {
        List<Integer> ids = new ArrayList<>();
        for (Row name : names) {
            if (name.get(NetworkNameModel.NETWORK_ID) instanceof Integer network) {
                ids.add(network);
            }
        }
        Map<Integer, String> labels = new HashMap<>();
        if (!ids.isEmpty()) {
            for (Row network : Models.get(NetworkModel.class).find().noCache().where(NetworkModel.ID.in(ids)).all()) {
                labels.put(network.get(NetworkModel.ID), network.get(NetworkModel.LABEL));
            }
        }
        return labels;
    }

    /** @return the words for a name another added name holds: on the same network as its own judge says it */
    private static @NonNull Microcopy takenWords(@NonNull Row row, @NonNull Row other, @NonNull String whole) {
        Integer local = row.get(NetworkNameModel.LOCAL_NETWORK_ID);
        Integer otherLocal = other.get(NetworkNameModel.LOCAL_NETWORK_ID);
        Integer own = row.get(NetworkNameModel.NETWORK_ID);
        Integer otherOwn = other.get(NetworkNameModel.NETWORK_ID);
        if (local != null && local.equals(otherLocal)) {
            return HohenheimMicrocopy.VIOLATIONS.of("local_name_taken").withArg("name", whole);
        }
        if (own != null && own.equals(otherOwn)) {
            return HohenheimMicrocopy.VIOLATIONS.of("added_name_taken").withArg("name", whole);
        }
        if (otherLocal != null) {
            Row network = Models.get(LocalNetworkModel.class).findById(otherLocal);
            Row server = network == null ? null
                : Models.get(HostModel.class).findById(network.get(LocalNetworkModel.SERVER_ID));
            return HohenheimMicrocopy.VIOLATIONS.of("added_name_taken_local").withArg("name", whole)
                .withArg("server", server == null ? "" : String.valueOf((Object) server.get(HostModel.NAME)));
        }
        Row network = otherOwn == null ? null : Models.get(NetworkModel.class).findById(otherOwn);
        return HohenheimMicrocopy.VIOLATIONS.of("added_name_taken_network").withArg("name", whole)
            .withArg("network", network == null ? "" : String.valueOf((Object) network.get(NetworkModel.NAME)));
    }
}
