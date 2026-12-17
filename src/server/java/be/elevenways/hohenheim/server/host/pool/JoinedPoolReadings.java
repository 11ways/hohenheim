package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The last reading of each server's drives a pool of drives as they are may take, kept so the make page shows it once
 * its slow walk is done and a making is confirmed against exactly what it showed.
 *
 * AIDEV-NOTE: kept in this process only, the newest per server: a restart forgets it and the page offers the reading
 * again, which costs its walk once more and nothing else (a making always looks at its drives again before it acts).
 * It is the helper's own text, judged anew on every page view against the rows as they are then.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class JoinedPoolReadings {

    /** server_pool_set's action that reads the drives, as the make page's Read the drives does. */
    public static final String ACTION = "read";

    /** The key of a server's read line naming its kept reading. */
    static final String READ_LINE = "pool drives read";

    /**
     * One kept reading.
     *
     * @param token   what a making names it by: a newer reading of the server is another
     * @param readAt  when the walk ended
     * @param serials every drive asked, in the server's order, a refused one too
     * @param text    what pool-join's read printed of the readable ones
     */
    public record Kept(@NonNull String token, @NonNull Instant readAt, @NonNull List<String> serials,
                       @NonNull String text) {
    }

    private static final Map<Integer, Kept> KEPT = new ConcurrentHashMap<>();

    private JoinedPoolReadings() {
    }

    /** Keeps a reading of a server's drives in place of its last. */
    static void keep(@NonNull Row server, @NonNull List<String> serials, @NonNull String text) {
        Instant at = Now.instant();
        int id = server.get(HostModel.ID);
        KEPT.put(id, new Kept(UUID.randomUUID().toString(), at, List.copyOf(serials), text));
    }

    /** @return the server's kept reading, null for none */
    public static @Nullable Kept of(@NonNull Row server) {
        int id = server.get(HostModel.ID);
        return of(id);
    }

    /** @return the kept reading of the server with this id, null for none */
    static @Nullable Kept of(int serverId) {
        return KEPT.get(serverId);
    }

    /** Forgets a server's kept reading: its drives changed hands. */
    static void forget(@NonNull Row server) {
        int id = server.get(HostModel.ID);
        KEPT.remove(id);
    }
}
