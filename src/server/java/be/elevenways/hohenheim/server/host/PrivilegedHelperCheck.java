package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * The host check that says whether a server's privileged helper does what this controller asks of it: asked at start
 * of the controller's own machine and with every Check again, stored beside the battery's checks, read on the
 * server's page and in the attention list.
 *
 * AIDEV-NOTE: a deploy swaps the jar and never the root-owned helper, so after an upgrade the helper may be older than
 * the controller or absent (R10 N0). The check never updates it: a missing or older one is a warning carrying the one
 * command that brings it level from the deployed jar ({@link PrivilegedHelper#levelCommand}), and a verb it cannot do
 * is refused in words where it is called ({@link PrivilegedHelper#snippet}). A root controller needs no helper, and
 * the check says nothing there: its entry is taken away.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class PrivilegedHelperCheck {

    /** The check's stored name. */
    public static final String NAME = "privileged_helper";

    private PrivilegedHelperCheck() {
    }

    /**
     * @param standing what the server's helper answered, null for a root shell
     * @return the check of a server with one storage area, null where it says nothing (a root shell)
     */
    public static HostPreflight.@Nullable Check of(PrivilegedHelper.@Nullable Standing standing,
                                                   @NonNull String command) {
        return of(standing, command, PrivilegedHelper.needed());
    }

    /**
     * @param needed the helper version the server needs ({@link StorageAreas#helperNeeded}): more for one keeping
     *               folders on areas beside its first or on a kind that came with a later helper
     * @return the check, null where it says nothing (a root shell)
     */
    public static HostPreflight.@Nullable Check of(PrivilegedHelper.@Nullable Standing standing,
                                                   @NonNull String command, int needed) {
        return of(standing, command, needed, List.of());
    }

    /**
     * @param lacking the roots of the server's areas beside its first that its level helper does not confine its
     *                verbs to (it was installed without them), each refused there until it is installed with them
     * @return the check, null where it says nothing (a root shell)
     */
    public static HostPreflight.@Nullable Check of(PrivilegedHelper.@Nullable Standing standing,
                                                   @NonNull String command, int needed,
                                                   @NonNull List<String> lacking) {
        if (standing == null) {
            return null;
        }
        if (standing.level(needed) && !lacking.isEmpty()) {
            // A helper as new as needed that lost an area (an install run by hand without its --area) refuses every
            // folder verb there: said like an older one, with the command that names every area again.
            return HostPreflight.Check.of(NAME, HostPreflight.STATUS_WARN, false,
                PreflightFinding.HELPER_WITHOUT_AREAS.with("installed", standing.installed(),
                    "areas", String.join(", ", lacking), "command", command));
        }
        if (standing.level(needed)) {
            // A helper that lacks nothing this server uses is no finding to act on: a newer text drops what this
            // Hohenheim no longer calls or adds arms this server has no use for (disk pool arms count only where a pool
            // or a drive allowed one is, StorageAreas.helperNeeded), so it is a quiet line with the command (R13).
            return HostPreflight.Check.of(NAME, HostPreflight.STATUS_PASS, false, standing.newerExists(needed)
                ? PreflightFinding.HELPER_UPDATE_AVAILABLE.with("installed", standing.installed(), "newest",
                    PrivilegedHelper.VERSION, "command", command)
                : PreflightFinding.HELPER_LEVEL.with("installed", standing.installed()));
        }
        PreflightFinding.Found found = standing.missing()
            ? PreflightFinding.HELPER_MISSING.with("command", command)
            : standing.ungranted() ? PreflightFinding.HELPER_UNGRANTED.with("command", command)
            : PreflightFinding.HELPER_OLDER.with("installed", standing.installed(), "needed", needed,
                "newest", PrivilegedHelper.VERSION, "command", command);
        return HostPreflight.Check.of(NAME, HostPreflight.STATUS_WARN, false, found);
    }

    /** @return the command that brings this server's helper level, run on the controller's machine */
    public static @NonNull String levelCommand(@NonNull Row server) {
        return PrivilegedHelper.levelCommand(PrivilegedHelper.runningJar(), VolumeBackends.volumeRoot(),
            StorageAreas.registeredRoots(server),
            HostModel.hasSshLane(server) ? server.get(HostModel.SSH_TARGET) : null);
    }

    /** Asks the server's helper and stores the answer; never throws, an unreachable server keeps its last answer. */
    public static void askAndStore(@NonNull Row server) {
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        try {
            HostShell shell = HostShell.forHost(server);
            PrivilegedHelper.Standing standing = PrivilegedHelper.standing(shell);
            int needed = StorageAreas.helperNeeded(server);
            HostPreflight.Check check = of(standing, levelCommand(server), needed,
                standing != null && standing.level(needed) ? lacking(shell, server) : List.of());
            Row fresh = Models.get(HostModel.class).findByName(name);
            if (fresh != null) {
                HostPreflight.storeCheck(fresh, NAME, check);
            }
        } catch (RuntimeException unasked) {
            Blast.log("HOSTS: could not ask the privileged helper of", name, "-", unasked.getMessage());
        }
    }

    /**
     * @return the roots of the server's areas beside its first that its helper does not confine its verbs to, every
     *         one of them when it did not say which it does; none for a server keeping folders on its first area only
     */
    private static @NonNull List<String> lacking(@NonNull HostShell shell, @NonNull Row server) {
        List<String> registered = StorageAreas.registeredRoots(server);
        if (registered.isEmpty()) {
            return List.of();
        }
        List<String> kept = PrivilegedHelper.roots(shell);
        List<String> lacking = new ArrayList<>();
        for (String root : registered) {
            if (kept == null || !kept.contains(root)) {
                lacking.add(root);
            }
        }
        return lacking;
    }

    /**
     * The boot's question: the helper of the controller's own machine; never throws, a database or shell failure is
     * logged and the server keeps its last answer.
     */
    public static void askLocal() {
        try {
            Row local = Models.get(HostModel.class).findById(HostModel.localHostId());
            if (local != null) {
                askAndStore(local);
            }
        } catch (RuntimeException unasked) {
            Blast.log("HOSTS: could not ask the privileged helper of this controller's machine -",
                unasked.getMessage());
        }
    }

    /** The name of a server read's line saying its storage and programs are being read again. */
    public static final String READING_AGAIN_LINE = "storage and programs";

    /** The name of a server read's line saying what its helper does. */
    public static final String READ_LINE = "privileged helper";

    /**
     * What a server's read says of its helper: its stored check, asked again first, through the one ask Check
     * again runs ({@link #askAndStore}), when it is older than the host facts' freshness
     * ({@code capacity.facts_max_age_hours}, {@link HostPreflight#measuredRecently}), was never asked (F37: the read
     * said the answer of the last start), did not pass: a helper installed since is read at once, never after the
     * facts' age (R14 P1: the read said "no privileged helper" after its install until admission was run), or said a
     * newer helper exists: one brought level since is read at once too (C3, Starfleet 2026-12-05: the read kept
     * saying "version 11 ... update it" a minute after the operator ran the command it gave).
     * AIDEV-NOTE: a helper this ask finds level where the stored check said it was not (an older, missing or ungranted
     * one; never a server that was never asked) asks {@code askHeartbeat} for that server's heartbeat to run now, and
     * the read says its storage, drives and programs are being read again: what the last heartbeat read with the older
     * helper ("not known: the privileged helper ... is missing or too old", no drives, no programs) is not kept past
     * the next heartbeat (S1, Starfleet 2026-12-04: an hour). The read never reads them itself: that is a heartbeat's
     * work, shell calls of up to 20 s that write the drives and may settle a disk pool, never a page's (S2).
     *
     * @param askHeartbeat asks the heartbeat of a server to run now; whether a run of it is under way
     * @return per server key its lines; a root controller's server says nothing of a helper
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access,
                                                                            @NonNull Predicate<Row> askHeartbeat) {
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) {
                ids.add(id);
            }
        }
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return lines;
        }
        for (Row server : Models.get(HostModel.class).find().where(HostModel.ID.in(ids)).all()) {
            Row read = server;
            Instant asked = HostPreflight.storedCheckAt(server, NAME);
            boolean wasNotLevel = asked != null && !HostPreflight.storedPassed(server, NAME);
            boolean saidNewer = HostPreflight.storedFindingOf(server, NAME) == PreflightFinding.HELPER_UPDATE_AVAILABLE;
            boolean readingAgain = false;
            if (asked == null || wasNotLevel || saidNewer || !HostPreflight.measuredRecently(asked)) {
                askAndStore(server);
                Row fresh = Models.get(HostModel.class).findById(server.get(HostModel.ID));
                read = fresh == null ? server : fresh;
                readingAgain = wasNotLevel && fresh != null && HostPreflight.storedPassed(fresh, NAME)
                    && askHeartbeat.test(fresh);
            }
            List<RecordReadLines.Line> said = new ArrayList<>();
            Microcopy finding = HostPreflight.storedFinding(read, NAME);
            if (finding != null) {
                said.add(new RecordReadLines.Line(READ_LINE, access.text(finding)));
            }
            if (readingAgain) {
                said.add(new RecordReadLines.Line(READING_AGAIN_LINE,
                    access.text(HohenheimMicrocopy.HOST_CHECK.of("helper_level_reading_again"))));
            }
            if (!said.isEmpty()) {
                lines.put(String.valueOf((Object) server.get(HostModel.ID)), List.copyOf(said));
            }
        }
        return lines;
    }
}
