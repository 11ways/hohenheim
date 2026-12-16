package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.model.DiskPoolMemberModel;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Waits on each pool whose type is watched (DiskPoolType.watchedThrough: a pool of drives as they are, a pool of one
 * drive) for a drive leaving or coming back and looks at that pool at once, so its apps stop within seconds of a loss
 * and the pool opens within seconds of the return, never at the server's next heartbeat (an hour on a Docker server).
 *
 * AIDEV-NOTE: the wait is the helper's ({@code <arm> <pool> watch}, the arm the type names): a pool's machine may be
 * reached over ssh, where no udev event reaches this controller, so the controller asks and the helper answers once
 * what the pool's place and its drives are differs from what it answered last. What follows is the narrow look the
 * heartbeat's own reading does for every pool (DiskPools.lookAt), for this pool alone; nothing is polled from here.
 * One virtual thread per pool, ended once the pool is gone; watching starts at boot ({@link #install}) and every look
 * at a pool makes sure it is watched ({@link #ensure}), so a pool made since is watched too.
 * ({@link #ensure}), so a pool made since is watched too.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class JoinedPoolWatch {

    /** How long one wait lasts on the machine before it answers that nothing changed. */
    static final long WAIT_SECONDS = 120;

    /** How long a watch whose wait was not answered (a server away, a helper too old) rests before it asks again. */
    private static final Duration REST = Duration.ofMinutes(1);

    /** What the wait is asked first: it differs from any answer, so the first wait answers at once. */
    static final String NEVER = "-";

    private static final JobRunnerGroup.Member WATCHING =
        RuntimeJobs.GROUP.member("hh-pool-watch", JobRunnerGroup.StopMode.CANCEL);

    /** The pools watched now, by server id and name. */
    private static final Set<String> WATCHED = ConcurrentHashMap.newKeySet();

    private static volatile boolean installed;

    private JoinedPoolWatch() {
    }

    /** Starts watching every watched pool this controller holds, and every one a look meets from now. */
    public static void install() {
        installed = true;
        for (Row pool : Models.get(DiskPoolModel.class).find().all()) {
            Row server = Models.get(HostModel.class).findById(pool.get(DiskPoolModel.SERVER_ID));
            if (server != null) {
                ensure(server, pool);
            }
        }
    }

    /** Watches {@code pool} unless it is watched already, is of a type nothing watches or watching was not installed. */
    static void ensure(@NonNull Row server, @NonNull Row pool) {
        if (!installed || armOf(pool) == null) {
            return;
        }
        int serverId = server.get(HostModel.ID);
        String name = pool.get(DiskPoolModel.NAME);
        String key = serverId + "/" + name;
        if (!WATCHED.add(key)) {
            return;
        }
        Datasource datasource = Db.currentOrDefault();
        try {
            WATCHING.get().startThread(() -> ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.HOST_PROBE,
                () -> Db.run(datasource, () -> follow(serverId, name, key))));
        } catch (RuntimeException stopping) {
            WATCHED.remove(key);
        }
    }

    /** Waits and looks, again and again, until the pool is gone or the runtime stops. */
    private static void follow(int serverId, @NonNull String name, @NonNull String key) {
        String known = NEVER;
        try {
            while (!Thread.currentThread().isInterrupted()) {
                Row server = Models.get(HostModel.class).findById(serverId);
                Row pool = server == null ? null : Models.get(DiskPoolModel.class).findNamed(serverId, name);
                if (server == null || pool == null || armOf(pool) == null) {
                    return;
                }
                String seen;
                try {
                    seen = once(server, pool, HostShell.forHost(server), known);
                } catch (RuntimeException unanswered) {
                    // A server whose shell cannot be opened (no lane yet) rests as one that did not answer.
                    Blast.log("POOLS: the watch of", name, "on", DiskPools.nameOf(server), "was not answered -",
                        unanswered.getMessage());
                    seen = null;
                }
                if (seen == null) {
                    Pace.sleep(REST);
                    known = NEVER;
                } else {
                    known = seen;
                }
            }
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
        } finally {
            WATCHED.remove(key);
        }
    }

    /**
     * Waits once on the machine for the pool's join or members to differ from {@code known}, and looks at the pool
     * when they do; a look that fails is logged and the watch goes on.
     *
     * @return what the join and the members are now, as the helper says it; null when the wait was not answered
     */
    static @Nullable String once(@NonNull Row server, @NonNull Row pool, @NonNull HostShell shell,
                                 @NonNull String known) {
        String name = pool.get(DiskPoolModel.NAME);
        PrivilegedHelper.Verb arm = armOf(pool);
        if (arm == null) {
            return null;
        }
        List<String> args = new ArrayList<>(List.of(name, "watch", String.valueOf(WAIT_SECONDS), known));
        for (Row member : DiskPools.poolMembers(pool)) {
            args.add(member.get(DiskPoolMemberModel.FS_UUID));
        }
        HostShell.Result result = shell.run(PrivilegedHelper.pool(shell, arm, args.toArray(String[]::new)),
            WAIT_SECONDS + HostShell.TIMEOUT_SECONDS);
        String seen = null;
        for (String line : result.text().split("\n")) {
            if (result.ok() && line.startsWith("@@watch ")) {
                seen = line.substring("@@watch ".length()).trim();
            }
        }
        if (seen != null && !seen.equals(known)) {
            try {
                new DiskPools().lookAt(server, pool, shell);
            } catch (RuntimeException failed) {
                Blast.log("POOLS: the look at", name, "on", DiskPools.nameOf(server), "after a change failed -",
                    failed.getMessage());
            }
        }
        return seen;
    }

    /** @return the arm a pool's type is watched through, null for a type nothing watches or one this build lacks */
    private static PrivilegedHelper.@Nullable Verb armOf(@NonNull Row pool) {
        DiskPoolType type = DiskPools.typeOf(pool);
        return type == null ? null : type.watchedThrough();
    }
}
