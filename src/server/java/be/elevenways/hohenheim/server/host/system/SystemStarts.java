package be.elevenways.hohenheim.server.host.system;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.ServerSystemModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Which start of a machine its last reading is of, and the restart ordered of it.
 *
 * AIDEV-NOTE: a start is named by the id its kernel makes at every start (boot_id), never by a clock: a machine that
 * comes up with its clock wrong, or a Hohenheim that restarts alone, is told apart by nothing else. A reading of an
 * earlier start is not the present state, whoever restarted the machine: until it is read again nothing of it claims
 * that a restart is needed (SystemSummary, SystemHeld) and no alert is judged by it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SystemStarts {

    /** Prints the id of the machine's present start. */
    public static final String ASK = "cat /proc/sys/kernel/random/boot_id";

    /** How long a restart may take before one that was ordered is no longer said to be under way. */
    static final Duration RESTARTS_WITHIN = Duration.ofMinutes(10);

    private static final int ASK_SECONDS = 20;

    private SystemStarts() {
    }

    /** @return the id a kernel's line holds, null for anything else */
    public static @Nullable String idOf(@Nullable String line) {
        String said = line == null ? "" : line.strip();
        return said.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}") ? said : null;
    }

    /** @return the id of the present start of the machine the shell runs on, null when it did not say */
    static @Nullable String ask(@NonNull HostShell shell) {
        HostShell.Result result = shell.run(ASK, ASK_SECONDS);
        return result.ok() ? idOf(result.text()) : null;
    }

    /** Looks at this Hohenheim's own machine: first thing after its boot, and every minute. */
    public static void lookHere() {
        lookHere(Models.get(HostModel.class).find().all());
    }

    /** @param all every server record */
    static void lookHere(@NonNull List<Row> all) {
        List<Row> records = all.stream().filter(row -> ServerMachines.LOCAL.equals(ServerMachines.keyOf(row))).toList();
        Row through = ServerMachines.shellRecord(records);
        if (through != null) {
            seen(through, ask(HostShell.forHost(through)));
        }
    }

    /**
     * Takes in which start a machine is in. One the last reading is not of is due to be read again at once
     * ({@link SystemUpdates#runDue}), and every record of the machine says so from here on.
     *
     * @param boot null when it was not said, which changes nothing
     */
    public static void seen(@NonNull Row server, @Nullable String boot) {
        if (boot == null) {
            return;
        }
        String unordered;
        String before;
        boolean started;
        synchronized (SystemUpdates.class) {
            Row stored = SystemUpdates.stored(ServerMachines.keyOf(server));
            started = stored != null && !boot.equals(stored.get(ServerSystemModel.SEEN_BOOT));
        }
        if (!started) {
            // What the register holds in a start seen already is what the next one is compared with.
            ResetReason.keep(server, boot, false, null);
            return;
        }
        synchronized (SystemUpdates.class) {
            Row stored = Objects.requireNonNull(SystemUpdates.stored(ServerMachines.keyOf(server)));
            before = stored.get(ServerSystemModel.SEEN_BOOT);
            if (boot.equals(before)) {
                return; // Another look took it in meanwhile, and tells it.
            }
            unordered = Objects.equals(before, stored.get(ServerSystemModel.RESTART_BOOT)) ? null : before;
            stored.set(ServerSystemModel.SEEN_BOOT, boot);
            stored.set(ServerSystemModel.RESTART_BOOT, null);
            stored.set(ServerSystemModel.RESTART_AT, null);
            if (stale(stored)) {
                // What an ask before this start came to says nothing of this one.
                stored.set(ServerSystemModel.TRIED_AT, null);
                stored.set(ServerSystemModel.TROUBLE, null);
            }
            Models.get(ServerSystemModel.class).save(stored);
        }
        SystemUpdates.sumUp(server);
        // Written down first, so each is asked and told once per start.
        ResetReason.keep(server, boot, true, before);
        if (unordered != null) {
            MachineStops.judge(server, unordered, ResetReason.words(server, boot));
        }
    }

    /**
     * Writes down that a restart of the machine is ordered now, before it is.
     *
     * @return false when one is under way already
     */
    public static boolean ordered(@NonNull Row server) {
        String boot = ask(HostShell.forHost(server));
        synchronized (SystemUpdates.class) {
            Row stored = SystemUpdates.storedOrNew(ServerMachines.keyOf(server));
            if (restartingSince(stored) != null) {
                return false;
            }
            if (boot != null) {
                stored.set(ServerSystemModel.SEEN_BOOT, boot);
            }
            stored.set(ServerSystemModel.RESTART_BOOT, stored.get(ServerSystemModel.SEEN_BOOT));
            stored.set(ServerSystemModel.RESTART_AT, Now.instant());
            Models.get(ServerSystemModel.class).save(stored);
        }
        SystemUpdates.sumUp(server);
        return true;
    }

    /** Takes the ordered restart back: it was refused, or its time passed with the machine still in the same start. */
    public static void notRestarting(@NonNull Row server) {
        synchronized (SystemUpdates.class) {
            Row stored = SystemUpdates.stored(ServerMachines.keyOf(server));
            if (stored == null || stored.get(ServerSystemModel.RESTART_AT) == null) {
                return;
            }
            stored.set(ServerSystemModel.RESTART_BOOT, null);
            stored.set(ServerSystemModel.RESTART_AT, null);
            Models.get(ServerSystemModel.class).save(stored);
        }
        SystemUpdates.sumUp(server);
    }

    /** @return whether what is stored was said before the machine's present start */
    static boolean stale(@Nullable Row stored) {
        return stored != null && stored.get(ServerSystemModel.READ_AT) != null
            && stored.get(ServerSystemModel.SEEN_BOOT) != null
            && !Objects.equals(stored.get(ServerSystemModel.READ_BOOT), stored.get(ServerSystemModel.SEEN_BOOT));
    }

    /** @return when the restart that is under way was ordered, null when none is */
    static @Nullable Instant restartingSince(@Nullable Row stored) {
        Instant at = stored == null ? null : stored.get(ServerSystemModel.RESTART_AT);
        return at != null && within(at)
            && Objects.equals(stored.get(ServerSystemModel.RESTART_BOOT), stored.get(ServerSystemModel.SEEN_BOOT))
            ? at : null;
    }

    /** @return whether a restart ordered then may still be under way */
    static boolean within(@NonNull Instant orderedAt) {
        return Now.instant().isBefore(orderedAt.plus(RESTARTS_WITHIN));
    }
}
