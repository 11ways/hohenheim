package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Which helper last refused a machine's verb for being older than it, so what waits after that refusal asks again as
 * soon as another helper is there.
 *
 * AIDEV-NOTE: a deploy boots the new version before it brings the helper level, so what asks in between is refused by
 * a helper that is replaced a minute later (2026-12-29: the memory guard waited 15 minutes, the updates an hour). The
 * version compared is the one the server's stored check names, or its last minute's reading where it is driven as root
 * (PrivilegedHelperCheck#installed), so waiting asks the machine nothing.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class HelperRefusals {

    /** The version known there when the verb was refused, 0 for none, by machine and verb. */
    private static final Map<String, Integer> REFUSED_BY = new ConcurrentHashMap<>();

    private HelperRefusals() {
    }

    /**
     * Takes in what an ask through one verb came to.
     *
     * @param said what the machine said where it did not do it, null where it did
     */
    public static void heard(@NonNull Row server, PrivilegedHelper.@NonNull Verb verb, @Nullable String said) {
        if (PrivilegedHelper.lacks(said)) {
            REFUSED_BY.put(keyOf(server, verb), PrivilegedHelperCheck.installed(server));
        } else {
            REFUSED_BY.remove(keyOf(server, verb));
        }
    }

    /**
     * @param said what is kept of the last refusal, which tells of one from before this Hohenheim started; null where
     *             nothing is kept
     * @return whether the last ask was refused by an older helper and the one there now does the verb
     */
    public static boolean outgrown(@NonNull Row server, PrivilegedHelper.@NonNull Verb verb, @Nullable String said) {
        int installed = PrivilegedHelperCheck.installed(server);
        Integer refusedBy = REFUSED_BY.get(keyOf(server, verb));
        return installed >= verb.since()
            && (refusedBy != null ? installed > refusedBy : PrivilegedHelper.lacks(said));
    }

    private static @NonNull String keyOf(@NonNull Row server, PrivilegedHelper.@NonNull Verb verb) {
        return server.get(HostModel.ID) + " " + verb.token();
    }
}
