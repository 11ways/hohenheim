package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.task.TaskStart;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The tasks that are a server's heartbeat, each run reading every server of its tier with its storage, drives and
 * programs ({@code HostProbe.recordSuccess}): the Docker reconcile for a Docker server, the Incus reap for an Incus one.
 *
 * AIDEV-NOTE: a read of a server never does a heartbeat's work itself (shell calls of up to 20 s, the drives written,
 * a disk pool finished or taken apart): it asks the heartbeat that owns the server to run now, on the task service,
 * one run of it at a time (S2 review of S1).
 *
 * AIDEV-NOTE: an ask that meets a run under way is owed one more run, started once that run ended: the run under way
 * may have read the server before what asked (an install finished meanwhile, Starfleet 2026-12-05), and joining it
 * left the read saying the program was missing until the next hour (S3).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ServerHeartbeats {

    /** Every heartbeat task, in the order the boot asks them. */
    private static final List<Identifier> ALL = List.of(ReconcileDockerResources.ID, ReapIncusControllers.ID);

    private ServerHeartbeats() {
    }

    /** @return the heartbeat task that reads {@code server} */
    static @NonNull Identifier of(@NonNull Row server) {
        return HostModel.isIncus(server) ? ReapIncusControllers.ID : ReconcileDockerResources.ID;
    }

    /**
     * Asks the heartbeat that reads {@code server} to run now, off its schedule, or once the run under way ended; never
     * throws.
     *
     * @return whether a run of it that starts after this ask is under way or owed
     */
    public static boolean askNow(@NonNull Row server) {
        return OffScheduleRuns.startOrQueue(of(server), "to read a server again") != TaskStart.UNAVAILABLE;
    }

    /** Asks every heartbeat that runs on this node to run now: the server's first reading after its boot recovery. */
    public static void askAll() {
        for (Identifier heartbeat : ALL) {
            OffScheduleRuns.start(heartbeat, "as the first reading after the boot");
        }
    }
}
