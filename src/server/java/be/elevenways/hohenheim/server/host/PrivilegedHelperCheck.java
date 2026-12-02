package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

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
            return HostPreflight.Check.of(NAME, HostPreflight.STATUS_PASS, false,
                PreflightFinding.HELPER_LEVEL.with("installed", standing.installed()));
        }
        PreflightFinding.Found found = standing.missing()
            ? PreflightFinding.HELPER_MISSING.with("command", command)
            : PreflightFinding.HELPER_OLDER.with("installed", standing.installed(), "needed",
                PrivilegedHelper.VERSION, "command", command);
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
}
