package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.host.VolumeBackendRegistry;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * THE volume-backend probe: what the filesystem under a host's volume root can actually do,
 * read off the KERNEL on the host that would carry the bytes.
 *
 * AIDEV-NOTE: it reads the real host, never a daemon's opinion -- the HostPreflight stance.
 * {@code stat -f} names the filesystem type and {@code findmnt} names the mount options,
 * which is the only way to tell an XFS that can enforce a project quota from one that
 * cannot: both answer "xfs" to stat, and only the {@code prjquota}/{@code pquota} mount
 * option makes the quota real. Guessing there would hand a workspace a cap nothing enforces.
 *
 * AIDEV-NOTE: this probe is per ROOT, not per host. Daystrom's own root is ext4, and its Hohenheim volume root
 * (/opt/hohenheim/data/volumes) is a subvolume of a SEPARATE btrfs device that also holds the Incus pool (read there
 * 2026-12-07), so a host-level answer would be right about the machine and wrong about every volume on it; a server's
 * further storage areas are probed the same way, each at its own root ({@link #probeRoot}).
 *
 * AIDEV-NOTE: which kind a root is, the KINDS say ({@link VolumeBackendKind#recognises}): this class names no
 * filesystem.
 */
public final class VolumeBackends {

    /** The stored check saying whether a volume root counts what its folders hold. */
    public static final String ACCOUNTING_CHECK = "volume_accounting";

    /** The probe line naming a root's accounting: {@code accounting=on} or {@code accounting=off}. */
    private static final String ACCOUNTING_LINE = VolumeBackendKind.ACCOUNTING_LINE;

    /**
     * What a probe found, and the raw evidence it found it in.
     *
     * @param accounting  whether the root's quota accounting is on, null where it was not read (a kind with none to
     *                    switch, or a kernel that does not show it)
     * @param mountTarget the mount point the probed path lies on, null where the probe did not say
     */
    public record Detection(@NonNull VolumeBackend backend, @NonNull String root,
                            @NonNull String detail, @Nullable Boolean accounting, @Nullable String mountTarget) {

        /** A finding that says nothing of accounting or its mount point. */
        public Detection(@NonNull VolumeBackend backend, @NonNull String root, @NonNull String detail) {
            this(backend, root, detail, null, null);
        }

        /** A finding that says nothing of its mount point. */
        public Detection(@NonNull VolumeBackend backend, @NonNull String root, @NonNull String detail,
                         @Nullable Boolean accounting) {
            this(backend, root, detail, accounting, null);
        }

        /** @return whether the probed root is itself the mount point of its filesystem */
        public boolean mountedAt(@NonNull String path) {
            return path.equals(this.mountTarget);
        }
    }

    private VolumeBackends() {
    }

    /**
     * THE volume root: the explicit {@code storage.volume_root} when one is configured,
     * otherwise {@code <data_path>/volumes}.
     */
    public static @NonNull String volumeRoot() {
        String declared = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Storage.VOLUME_ROOT);
        if (declared != null && !declared.isBlank()) {
            String root = declared.trim();
            return root.endsWith("/") ? root.substring(0, root.length() - 1) : root;
        }
        String dataPath = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.DATA_PATH);
        String base = dataPath == null || dataPath.isBlank() ? "/opt/hohenheim/data" : dataPath.trim();
        return base.endsWith("/") ? base + "volumes" : base + "/volumes";
    }

    /**
     * Probe one inventoried host's volume root and STORE the finding on its record.
     *
     * @throws IllegalArgumentException when no such server exists
     */
    public static @NonNull Detection runAndStore(@NonNull String serverName) {

        Row server = Models.get(HostModel.class).findByName(serverName);

        if (server == null) {
            throw new IllegalArgumentException("No server named '" + serverName + "'");
        }

        Detection detection = probe(server);
        store(server, detection);
        return detection;
    }

    /**
     * Store a finding on the server's first storage area, its volume root, so placement never has to re-probe.
     *
     * AIDEV-NOTE: a probe's finding is bookkeeping, never activity: inside Check again it was the first of two saves
     * of one host, so the host page's Recent card said "Jelle checked local" twice per press (Starfleet's ten
     * identical rows were these plus the then-unrecorded heartbeat). HostModel captures none of these fields, so
     * this save records nothing; the preflight's report save records the act.
     */
    public static void store(@NonNull Row server, @NonNull Detection detection) {
        // Its room is measured where a read asks it (StorageAreas.readLines), never by a store a fixture or a check runs.
        StorageAreas.storeFirst(server, detection, null);
    }

    /**
     * Read the filesystem type and mount options of this host's volume root, its first storage area.
     *
     * AIDEV-NOTE: an UNREADABLE root is {@link VolumeBackend#UNCHECKED} with the shell's own text as its detail, never
     * an exception and never {@link VolumeBackend#NONE}. It refuses workspaces like a host with no quota (throwing here
     * would take the whole preflight down over one unreachable machine), but the host page must not tell an operator
     * to mount btrfs on a host whose pool is btrfs and whose only fault was a refused SSH key (round r2o, daystrom).
     */
    public static @NonNull Detection probe(@NonNull Row server) {
        return probeRoot(HostShell.forHost(server), volumeRoot(), false);
    }

    /**
     * Read the filesystem type and mount options under one root of a server.
     *
     * @param mountPoint whether the root must be the mount point itself (a storage area beside the first is one); a
     *                   root that is not reads as {@link VolumeBackend#NONE}, its detail saying so
     */
    public static @NonNull Detection probeRoot(@NonNull HostShell shell, @NonNull String root, boolean mountPoint) {

        // stat -f answers even for a path that does not exist yet only if a parent does, so probe the deepest existing
        // ancestor: the volume root is created on first use. Each kind adds its own lines for a root of its
        // filesystem (a btrfs root's accounting), guarded by the type the kind names.
        // The type is the mount's own (findmnt): stat -f names ext4 "ext2/ext3" (R18 D5); stat answers where findmnt
        // cannot.
        StringBuilder script = new StringBuilder("p=" + HostShell.quote(root) + "; "
            + "while [ ! -e \"$p\" ] && [ \"$p\" != \"/\" ]; do p=$(dirname \"$p\"); done; "
            + "echo \"$p\"; t=$(findmnt -no FSTYPE --target \"$p\" 2>/dev/null || true); "
            + "[ -n \"$t\" ] || t=$(stat -f -c %T \"$p\"); echo \"$t\"; findmnt -no OPTIONS --target \"$p\" || true; "
            + "echo \"target=$(findmnt -no TARGET --target \"$p\" || true)\"; ");
        for (VolumeBackend member : VolumeBackendRegistry.REGISTRY) {
            if (member instanceof VolumeBackendKind kind && !kind.probeLines().isEmpty()) {
                script.append("if [ \"$t\" = ").append(HostShell.quote(kind.filesystem())).append(" ]; then ")
                    .append(kind.probeLines()).append("; fi; ");
            }
        }

        HostShell.Result result = shell.run(script.toString());

        if (result.exitCode() != 0) {
            String said = result.text().strip();
            return new Detection(VolumeBackend.UNCHECKED, root,
                said.isEmpty() ? "exit " + result.exitCode() : said);
        }

        Detection detection = classify(root, result.text());
        if (mountPoint && !detection.mountedAt(root)) {
            return new Detection(VolumeBackend.NONE, root, detection.detail() + " (not a mount point: "
                + root + " is a folder of the filesystem mounted at " + detection.mountTarget() + ")",
                detection.accounting(), detection.mountTarget());
        }
        return detection;
    }

    /**
     * Turn the probe's output lines (probed path, filesystem type, mount options, mount target, and a kind's own
     * lines) into a kind: the first registered kind that recognises them.
     *
     * @return {@link VolumeBackend#NONE} for anything no kind recognises -- fail closed; its detail names the mount
     *         option a kind of that filesystem would need where one would
     */
    public static @NonNull Detection classify(@NonNull String root, @NonNull String output) {

        List<String> lines = new ArrayList<>();
        Boolean accounting = null;
        String target = null;

        for (String line : output.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith(ACCOUNTING_LINE)) {
                accounting = "on".equals(trimmed.substring(ACCOUNTING_LINE.length()));
            } else if (trimmed.startsWith(TARGET_LINE)) {
                target = trimmed.substring(TARGET_LINE.length());
            } else {
                lines.add(trimmed);
            }
        }

        String probed = lines.isEmpty() ? root : lines.get(0);
        String type = lines.size() > 1 ? lines.get(1).toLowerCase(Locale.ROOT) : "";
        String options = lines.size() > 2 ? lines.get(2).toLowerCase(Locale.ROOT) : "";
        String detail = "path=" + probed + " fstype=" + type + " options=" + options;
        Set<String> optionSet = new LinkedHashSet<>();
        for (String option : options.split(",")) {
            optionSet.add(option.trim());
        }

        String advice = null;
        for (VolumeBackend member : VolumeBackendRegistry.REGISTRY) {
            if (!(member instanceof VolumeBackendKind kind)) {
                continue;
            }
            if (kind.recognises(type, optionSet)) {
                return new Detection(kind, root, detail, accounting, target);
            }
            if (advice == null && kind.filesystem().equals(type) && !kind.mountOptions().isEmpty()) {
                advice = " (" + type + " without " + String.join(" or ", kind.mountOptions()) + ": mount it with "
                    + kind.mountOptions().getFirst() + " to enforce quotas)";
            }
        }

        return new Detection(VolumeBackend.NONE, root, advice == null ? detail : detail + advice, null, target);
    }

    /** The probe line naming the mount point the probed path lies on. */
    private static final String TARGET_LINE = "target=";

    /**
     * The check saying whether a volume root counts what its folders hold: off, a size limit cannot be judged against
     * a folder's use until Hohenheim's first limit switches it on, so the server's page and the attention list say so
     * with the command that switches it on.
     *
     * @return the check, null where it says nothing (a kind with no accounting to switch, or accounting the probe could
     *         not read)
     */
    public static HostPreflight.@Nullable Check accountingCheck(@NonNull Detection detection) {
        String command = detection.backend() instanceof VolumeBackendKind kind
            ? kind.accountingCommand(detection.root()) : null;
        if (command == null || detection.accounting() == null) {
            return null;
        }
        if (detection.accounting()) {
            return HostPreflight.Check.of(ACCOUNTING_CHECK, HostPreflight.STATUS_PASS, false,
                PreflightFinding.VOLUME_ACCOUNTING_ON.with("root", detection.root()));
        }
        return HostPreflight.Check.of(ACCOUNTING_CHECK, HostPreflight.STATUS_WARN, false,
            PreflightFinding.VOLUME_ACCOUNTING_OFF.with("root", detection.root(), "command", command));
    }

    /**
     * Refuse a host none of whose storage areas can enforce a per-folder quota.
     *
     * @param kindLabel the kind's translated label, so the refusal names what was refused
     * @throws Violations {@code host_no_volume_quota}
     */
    public static void requireQuotaCapableHost(@NonNull String serverName,
                                               @NonNull Microcopy kindLabel) {

        Row server = Models.get(HostModel.class).findByName(serverName);
        VolumeBackend backend = server == null
            ? VolumeBackend.NONE : HostModel.volumeBackendOf(server);

        if (server != null) {
            for (StorageAreas.Area area : StorageAreas.of(server)) {
                if (area.kind().supportsQuota()) {
                    return;
                }
            }
        }

        throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("host_no_volume_quota")
            .withArg("name", serverName)
            .withArg("kind", kindLabel)
            .withArg("backend", backend.label()));
    }

}
