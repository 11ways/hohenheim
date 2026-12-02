package be.elevenways.hohenheim.server.host;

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
     * @return the check, null where it says nothing (a root shell)
     */
    public static HostPreflight.@Nullable Check of(PrivilegedHelper.@Nullable Standing standing,
                                                   @NonNull String command) {
        if (standing == null) {
            return null;
        }
        if (standing.level()) {
            // A helper that lacks nothing is no finding to act on: a newer text only drops what this Hohenheim no
            // longer calls, so it is a quiet line with the command, never the attention list (R13: version 2 read
            // "behind" a version 3 that only removed a verb).
            return HostPreflight.Check.of(NAME, HostPreflight.STATUS_PASS, false, standing.newerExists()
                ? PreflightFinding.HELPER_UPDATE_AVAILABLE.with("installed", standing.installed(), "newest",
                    PrivilegedHelper.VERSION, "command", command)
                : PreflightFinding.HELPER_LEVEL.with("installed", standing.installed()));
        }
        PreflightFinding.Found found = standing.missing()
            ? PreflightFinding.HELPER_MISSING.with("command", command)
            : standing.ungranted() ? PreflightFinding.HELPER_UNGRANTED.with("command", command)
            : PreflightFinding.HELPER_OLDER.with("installed", standing.installed(), "needed",
                PrivilegedHelper.needed(), "command", command);
        return HostPreflight.Check.of(NAME, HostPreflight.STATUS_WARN, false, found);
    }

    /** @return the command that brings this server's helper level, run on the controller's machine */
    public static @NonNull String levelCommand(@NonNull Row server) {
        return PrivilegedHelper.levelCommand(PrivilegedHelper.runningJar(), VolumeBackends.volumeRoot(),
            HostModel.hasSshLane(server) ? server.get(HostModel.SSH_TARGET) : null);
    }

    /** Asks the server's helper and stores the answer; never throws, an unreachable server keeps its last answer. */
    public static void askAndStore(@NonNull Row server) {
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        try {
            HostPreflight.Check check = of(PrivilegedHelper.standing(HostShell.forHost(server)), levelCommand(server));
            Row fresh = Models.get(HostModel.class).findByName(name);
            if (fresh != null) {
                HostPreflight.storeCheck(fresh, NAME, check);
            }
        } catch (RuntimeException unasked) {
            Blast.log("HOSTS: could not ask the privileged helper of", name, "-", unasked.getMessage());
        }
    }

    /** The boot's question: the helper of the controller's own machine. */
    public static void askLocal() {
        Row local = Models.get(HostModel.class).findById(HostModel.localHostId());
        if (local != null) {
            askAndStore(local);
        }
    }

    /** The name of a server read's line saying what its helper does. */
    public static final String READ_LINE = "privileged helper";

    /**
     * What a server's read says of its helper: its stored check, asked again first, through the one ask Check
     * again runs ({@link #askAndStore}), when it is older than the host facts' freshness
     * ({@code capacity.facts_max_age_hours}, {@link HostPreflight#measuredRecently}), was never asked (F37: the read
     * said the answer of the last start), or did not pass: a helper installed since is read at once, never after the
     * facts' age (R14 P1: the read said "no privileged helper" after its install until admission was run).
     * @return per server key its line; a root controller's server says nothing of a helper
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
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
            if (asked == null || !HostPreflight.measuredRecently(asked)
                    || !HostPreflight.storedPassed(server, NAME)) {
                askAndStore(server);
                Row fresh = Models.get(HostModel.class).findById(server.get(HostModel.ID));
                read = fresh == null ? server : fresh;
            }
            Microcopy finding = HostPreflight.storedFinding(read, NAME);
            if (finding != null) {
                lines.put(String.valueOf((Object) server.get(HostModel.ID)),
                    List.of(new RecordReadLines.Line(READ_LINE, access.text(finding))));
            }
        }
        return lines;
    }
}
