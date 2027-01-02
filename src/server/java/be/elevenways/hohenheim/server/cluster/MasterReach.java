package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.cluster.CarriedCallRefusal;
import be.elevenways.hohenheim.cluster.ClusterEndpoints;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.peer.HeldRow;
import be.elevenways.zenit.common.routing.Endpoint;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What a master may do on a server it manages: everything, or only look
 * ({@link HohenheimSettings.Cluster#MASTER_ONLY_LOOKS}, the managed server's own choice, off by default).
 *
 * AIDEV-NOTE: the managed server decides, because whoever runs its master's machine can take the key that master
 * presents and say to be anybody. So the refusal stands on the managed server, before a call is read, and is no matter
 * of who asks. Only the calls named in {@link #LOOKS} are answered then: a call added later is refused until somebody
 * decides it shows and changes nothing. What the master knows of it ({@link #onlyLooksAt}) only saves it from offering
 * what would be refused.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class MasterReach {

    /** The key of the status answer that tells a master it may only look. */
    static final String KEY = "only_look";

    /**
     * What is answered to a master that may only look, beside join, status and leave: what this server has and how it
     * does, the code numbers both count by, and how a move that was under way ended.
     */
    private static final Set<Endpoint<Object>> LOOKS = Set.of(ClusterEndpoints.GENERATIONS, ClusterEndpoints.ROWS,
        ClusterEndpoints.CODES_GRANTED, ClusterEndpoints.TRAFFIC, ClusterEndpoints.MOVE_LANDING,
        ClusterEndpoints.MOVE_ABORT);

    /** The servers this one manages that said so in their last answer; a restart forgets it, their next answer tells. */
    private static final Set<UUID> ONLY_LOOKED_AT = ConcurrentHashMap.newKeySet();

    private MasterReach() {
    }

    /** @return whether this server lets its master only look; false for a server without a master */
    public static boolean onlyLooks() {
        return HohenheimSettings.isOn(HohenheimSettings.Cluster.MASTER_ONLY_LOOKS) && LinkedServers.master() != null;
    }

    /**
     * Whether this server's master does for it what a master does for the servers it manages: it leads the round of
     * checks over its addresses and writes the VPN's rules. One that may only look does neither, so a server that lets
     * it goes on doing both itself, as a server without a master.
     *
     * @return whether that work is its master's
     */
    public static boolean masterDoes() {
        return LinkedServers.master() != null && !HohenheimSettings.isOn(HohenheimSettings.Cluster.MASTER_ONLY_LOOKS);
    }

    /** @return whether a call of the link is refused here now, whatever it asks */
    static boolean refuses(@NonNull Endpoint<Object> call) {
        return onlyLooks() && !LOOKS.contains(call);
    }

    /** @return whether a server this one manages lets it only look, as it last said */
    public static boolean onlyLooksAt(@NonNull Row server) {
        return ONLY_LOOKED_AT.contains(server.get(LinkedServerModel.ID));
    }

    /** @return whether the server holding a record lets this one only look, as it last said, whoever reads the record */
    public static boolean onlyLooksAt(@NonNull HeldRow record) {
        return ONLY_LOOKED_AT.stream().anyMatch(id -> id.toString().equals(record.peer()));
    }

    /** Takes what a server this one manages says of it in its status answer; a build from before this says nothing. */
    static void heard(@NonNull Row server, @NonNull Map<String, Object> status) {
        UUID id = server.get(LinkedServerModel.ID);
        if (Boolean.TRUE.equals(status.get(KEY))) {
            ONLY_LOOKED_AT.add(id);
        } else {
            ONLY_LOOKED_AT.remove(id);
        }
    }

    /** @return whether a server's answer refuses a call because this one may only look there, remembered from now on */
    static boolean refusedBy(@NonNull Row server, LinkCalls.@Nullable Answer answer) {
        boolean refused = answer instanceof LinkCalls.Answered answered && answered.status() == 422
            && CarriedCallRefusal.byToken(answered.body().get("refusal")) == CarriedCallRefusal.ONLY_LOOK;
        if (refused) {
            ONLY_LOOKED_AT.add(server.get(LinkedServerModel.ID));
        }
        return refused;
    }
}
