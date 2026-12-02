package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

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
 * AIDEV-NOTE: this probe is per DATA ROOT, not per host. Both live twins (daystrom,
 * nightstrom) run an ext4 root with a SEPARATE btrfs device, so a host-level answer would
 * be right about the machine and wrong about every volume on it.
 */
public final class VolumeBackends {

    /** The mount options that make an XFS project quota actually enforce. */
    private static final List<String> PRJQUOTA_OPTIONS = List.of("prjquota", "pquota");

    /** The stored check saying whether a btrfs volume root counts what its folders hold. */
    public static final String ACCOUNTING_CHECK = "volume_accounting";

    /** The probe line naming a btrfs root's accounting: {@code accounting=on} or {@code accounting=off}. */
    private static final String ACCOUNTING_LINE = "accounting=";

    /**
     * What a probe found, and the raw evidence it found it in.
     *
     * @param accounting whether a btrfs root's quota accounting is on, null where it was not read (another
     *                   filesystem, or a kernel that does not show it)
     */
    public record Detection(@NonNull VolumeBackend backend, @NonNull String root,
                            @NonNull String detail, @Nullable Boolean accounting) {

        /** A finding that says nothing of accounting. */
        public Detection(@NonNull VolumeBackend backend, @NonNull String root, @NonNull String detail) {
            this(backend, root, detail, null);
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
     * Store a finding on the host record, so placement never has to re-probe.
     *
     * AIDEV-NOTE: a probe's finding is bookkeeping, never activity: inside Check again it was the first of two saves
     * of one host, so the host page's Recent card said "Jelle checked local" twice per press (Starfleet's ten
     * identical rows were these plus the then-unrecorded heartbeat). HostModel captures none of these fields, so
     * this save records nothing; the preflight's report save records the act.
     */
    public static void store(@NonNull Row server, @NonNull Detection detection) {
        server.set(HostModel.VOLUME_BACKEND, detection.backend().token());
        server.set(HostModel.VOLUME_ROOT, detection.root());
        server.set(HostModel.VOLUME_BACKEND_DETAIL, detection.detail());
        server.set(HostModel.VOLUME_PROBED_AT, Now.instant());
        Models.get(HostModel.class).save(server);
    }

    /**
     * Read the filesystem type and mount options of this host's volume root.
     *
     * AIDEV-NOTE: an UNREADABLE root is {@link VolumeBackend#UNCHECKED} with the shell's own text as its detail, never
     * an exception and never {@link VolumeBackend#NONE}. It refuses workspaces like a host with no quota (throwing here
     * would take the whole preflight down over one unreachable machine), but the host page must not tell an operator
     * to mount btrfs on a host whose pool is btrfs and whose only fault was a refused SSH key (round r2o, daystrom).
     */
    public static @NonNull Detection probe(@NonNull Row server) {

        String root = volumeRoot();

        // stat -f answers even for a path that does not exist yet only if a parent does,
        // so probe the deepest existing ancestor: the volume root is created on first use.
        // A btrfs root's quota accounting is read off sysfs, which needs no root: its qgroups folder exists
        // exactly while accounting is on (R12 B2: a fresh root had it off, and a size limit then went unjudged).
        String script = "p=" + HostShell.quote(root) + "; "
            + "while [ ! -e \"$p\" ] && [ \"$p\" != \"/\" ]; do p=$(dirname \"$p\"); done; "
            + "echo \"$p\"; stat -f -c %T \"$p\"; findmnt -no OPTIONS --target \"$p\" || true; "
            + "if [ \"$(stat -f -c %T \"$p\")\" = btrfs ]; then u=$(findmnt -no UUID --target \"$p\" || true); "
            + "if [ -n \"$u\" ] && [ -d \"/sys/fs/btrfs/$u\" ]; then if [ -d \"/sys/fs/btrfs/$u/qgroups\" ];"
            + " then echo " + ACCOUNTING_LINE + "on; else echo " + ACCOUNTING_LINE + "off; fi; fi; fi";

        HostShell.Result result = HostShell.forHost(server).run(script);

        if (result.exitCode() != 0) {
            String said = result.text().strip();
            return new Detection(VolumeBackend.UNCHECKED, root,
                said.isEmpty() ? "exit " + result.exitCode() : said);
        }

        return classify(root, result.text());
    }

    /**
     * Turn the probe's output lines (probed path, filesystem type, mount options, and a btrfs root's accounting)
     * into a backend.
     *
     * @return {@link VolumeBackend#NONE} for anything unrecognised -- fail closed
     */
    public static @NonNull Detection classify(@NonNull String root, @NonNull String output) {

        List<String> lines = new ArrayList<>();
        Boolean accounting = null;

        for (String line : output.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith(ACCOUNTING_LINE)) {
                accounting = "on".equals(trimmed.substring(ACCOUNTING_LINE.length()));
            } else {
                lines.add(trimmed);
            }
        }

        String probed = lines.isEmpty() ? root : lines.get(0);
        String type = lines.size() > 1 ? lines.get(1).toLowerCase(Locale.ROOT) : "";
        String options = lines.size() > 2 ? lines.get(2).toLowerCase(Locale.ROOT) : "";
        String detail = "path=" + probed + " fstype=" + type + " options=" + options;

        if ("btrfs".equals(type)) {
            return new Detection(VolumeBackend.BTRFS, root, detail, accounting);
        }

        if ("zfs".equals(type)) {
            return new Detection(VolumeBackend.ZFS, root, detail);
        }

        if ("xfs".equals(type)) {
            for (String option : options.split(",")) {
                if (PRJQUOTA_OPTIONS.contains(option.trim())) {
                    return new Detection(VolumeBackend.XFS_PRJQUOTA, root, detail);
                }
            }
            return new Detection(VolumeBackend.NONE, root,
                detail + " (xfs without prjquota: mount it with prjquota to enforce quotas)");
        }

        return new Detection(VolumeBackend.NONE, root, detail);
    }

    /**
     * The check saying whether a btrfs volume root counts what its folders hold: off, a size limit cannot be judged
     * against a folder's use until Hohenheim's first limit switches it on, so the server's page and the attention list
     * say so with the command that switches it on.
     *
     * @return the check, null where it says nothing (another filesystem, or accounting the probe could not read)
     */
    public static HostPreflight.@Nullable Check accountingCheck(@NonNull Detection detection) {
        if (detection.backend() != VolumeBackend.BTRFS || detection.accounting() == null) {
            return null;
        }
        if (detection.accounting()) {
            return HostPreflight.Check.of(ACCOUNTING_CHECK, HostPreflight.STATUS_PASS, false,
                PreflightFinding.VOLUME_ACCOUNTING_ON.with("root", detection.root()));
        }
        return HostPreflight.Check.of(ACCOUNTING_CHECK, HostPreflight.STATUS_WARN, false,
            PreflightFinding.VOLUME_ACCOUNTING_OFF.with("root", detection.root(), "command",
                "sudo btrfs quota enable " + HostShell.quote(detection.root())));
    }

    /**
     * Refuse a host that cannot enforce a per-volume quota.
     *
     * @param kindLabel the kind's translated label, so the refusal names what was refused
     * @throws Violations {@code host_no_volume_quota}
     */
    public static void requireQuotaCapableHost(@NonNull String serverName,
                                               @NonNull Microcopy kindLabel) {

        Row server = Models.get(HostModel.class).findByName(serverName);
        VolumeBackend backend = server == null
            ? VolumeBackend.NONE : HostModel.volumeBackendOf(server);

        if (backend.supportsQuota()) {
            return;
        }

        throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("host_no_volume_quota")
            .withArg("name", serverName)
            .withArg("kind", kindLabel)
            .withArg("backend", backend.label()));
    }

}
