package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.server.cli.HostInstallerCommand;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * THE root surface of an unprivileged controller: the one helper {@code tools/install-host.sh}
 * installs and grants through sudoers, and the verbs the volume and nftables lanes call it with.
 *
 * AIDEV-NOTE: this replaced {@code NOPASSWD: /usr/bin/chown, /usr/bin/chmod, /usr/bin/rm,
 * /usr/bin/mkdir, /usr/bin/btrfs} with no argument restriction, which was root for anyone who
 * could run a command as the service user ({@code chmod 4755 /bin/sh}). The helper validates
 * every path against the volume root, refuses any symlink on the way, pins its working
 * directory to the verified parent before acting, and refuses a
 * volume owner below {@link #MIN_OWNER_UID}. The script itself lives in install-host.sh;
 * {@code PrivilegedHelperDriftTest} binds its path, its verbs and its uid floor to this class.
 * The nft verbs replaced a bare {@code NOPASSWD: /usr/sbin/nft}, whose {@code -f <file>} read
 * any file as root and loaded any ruleset: they take the ruleset on stdin only and refuse it
 * whole unless every command stays inside an {@code inet hohenheim_*} table.
 *
 * AIDEV-NOTE: a call site keeps the LEGACY command only for a host with NO helper installed (a pre-helper host
 * whose broad grant still stands). A host whose helper is installed but older than the verb asks (its arm is
 * missing, or its {@link #VERSION} predates what the verb does now) is refused in words before anything runs: the
 * installer swapped the broad grant for the narrow one, so the legacy commands would fail half way (R10 N0). The
 * helper says its version ({@link Verb#HELPER_VERSION}); the host's check ({@link #standing}) says a missing or
 * older one on the server's page and in the attention list, with the command that brings it level.
 * @author Jelle De Loecker
 * @since 0.1.0
 */
public final class PrivilegedHelper {

    /** Where install-host.sh installs the helper; the sudoers grant names exactly this file. */
    public static final String PATH = "/usr/local/libexec/hohenheim/hohenheim-helper";

    /**
     * The lowest uid the helper hands a volume to: below it are the host's own accounts, and
     * a volume owned by one of them is a path into that account's files.
     */
    public static final int MIN_OWNER_UID = 100000;

    /**
     * The version of the helper this controller calls: the script's {@code HELPER_VERSION}, raised with every change
     * of what a verb does ({@code PrivilegedHelperDriftTest} binds the two, and the script's text to the number).
     */
    public static final int VERSION = 8;

    /**
     * The lowest helper version that keeps folders on more than one storage area: it confines each verb's path to the
     * configured root it lies under ({@code --area}) and carries the XFS project-quota branches. The first area's
     * btrfs and ZFS verbs keep their own minimums, so a server with one area runs on with an older helper.
     */
    public static final int AREAS_SINCE = 4;

    /**
     * The lowest helper version whose XFS project-quota branches make a folder: version 4 ended without a word on a
     * folder that had no project yet, so no XFS area ever got one through it (Merlina, 2026-12-04).
     */
    public static final int XFS_SINCE = 5;

    /** What a shell prints, to stderr, for a verb the installed helper does not answer yet. */
    public static final String TOO_OLD = "The privileged helper installed on this server is older than this Hohenheim"
        + " and cannot do this yet; nothing was changed. The server's page says how to bring it level.";

    /** What a shell prints, to stderr, for an operation that needs the helper on a server where none is installed. */
    public static final String MISSING = "No privileged helper is installed on this server, and this operation needs"
        + " one; nothing was changed. The server's page says how to install it.";

    /**
     * The lines the helper's {@code smart-health} arm runs, the very text a root shell runs itself: smartctl asked with
     * {@code -n standby}, so a drive asleep is not woken, and its exit status printed after each drive's answer. An
     * NVMe drive is asked for its health log as JSON in the same one read ({@code -A -j}), after a marker line.
     *
     * AIDEV-NOTE: ONE text in two places, the controller's root lane and the helper's arm in install-host.sh;
     * {@code PrivilegedHelperDriftTest} binds the arm to this constant. POSIX and {@code set -eu} safe, as the helper
     * runs under {@code set -euo pipefail}: a failing smartctl ends in its status line, never in the helper's exit.
     * Every other drive is asked exactly as helper 7 asked it ({@code $a} is empty and splits into nothing).
     */
    public static final String SMART_HEALTH_LINES = "if command -v smartctl >/dev/null 2>&1; then"
        + " lsblk -dn -o NAME,TYPE | while read -r n t; do [ \"$t\" = disk ] || continue;"
        + " case \"$n\" in ''|*[!A-Za-z0-9_-]*) continue ;; esac; echo \"== $n\"; s=0; a='';"
        + " case \"$n\" in nvme*) a='-A -j'; echo '" + StorageHealthSources.SmartDrives.PARTS + "' ;; esac;"
        + " smartctl -n standby -H $a \"/dev/$n\" 2>&1 || s=$?; echo \"" + StorageHealthSources.SmartDrives.EXIT
        + "$s\"; done; else echo '" + StorageHealthSources.MISSING + "smartctl'; fi";

    /** The helper's verbs; the token is the first argument it is called with. */
    public enum Verb {

        /** {@code <path>}: make the parent, then create the btrfs subvolume unless one exists. */
        VOLUME_CREATE("volume-create", 1),

        /**
         * {@code <path> <bytes|none>}: enable quotas on the volume root, then limit the subvolume's quota group by its
         * id on the volume root (since 2: by its path before, which a folder over its limit refused).
         */
        VOLUME_QUOTA("volume-quota", 2),

        /** {@code <path>}: mark the empty btrfs subvolume's directory no-copy-on-write; refused on ZFS. */
        VOLUME_IN_PLACE("volume-in-place", 1),

        /** {@code <path>}: print {@code btrfs qgroup show --raw -f} for the subvolume. */
        VOLUME_USAGE("volume-usage", 1),

        /** {@code <path> <target>}: a read-only snapshot under the volume root's snapshot tree. */
        VOLUME_SNAPSHOT("volume-snapshot", 1),

        /** {@code <path> <snapshot>}: make the volume again as one of its snapshots holds it, writable. */
        VOLUME_REVERT("volume-revert", 1),

        /** {@code <path>}: delete the subvolume, or the plain directory a stray one left. */
        VOLUME_DESTROY("volume-destroy", 1),

        /** {@code <instance folder>}: remove it, and its snapshot-tree mirror, when they hold nothing. */
        VOLUME_PRUNE("volume-prune", 1),

        /** {@code <path> <uid>}: give the volume directory itself to the uid, mode 0700. */
        VOLUME_OWN("volume-own", 1),

        /** {@code <snapshot>}: write a tar of one snapshot-tree copy to stdout, numeric owners kept. */
        VOLUME_READ("volume-read", 1),

        /** {@code <path> <uid|keep>}: unpack a tar from stdin into the volume, then give every entry to the uid. */
        VOLUME_WRITE("volume-write", 1),

        /**
         * Apply the nft ruleset on stdin, one command per line, refused whole unless every line
         * adds, flushes or deletes a table, chain, set, rule or element of an {@code inet
         * hohenheim_*} table.
         */
        NFT_APPLY("nft-apply", 1),

        /** {@code table inet <t> | chain inet <t> <chain> | table bridge incus}: list one of them. */
        NFT_LIST("nft-list", 1),

        /** Print the helper's {@code HELPER_VERSION}; a helper that predates it answers with its usage. */
        HELPER_VERSION("helper-version", 2),

        /**
         * Print every root the helper confines its volume verbs to, one per line: the first area's, then each area's.
         * Asked only of a server keeping folders on further areas.
         */
        HELPER_ROOTS("helper-roots", AREAS_SINCE, true, false),

        /**
         * Print the SMART verdict of every whole disk, each after a {@code == <disk>} line and followed by smartctl's exit
         * status, never waking a drive asleep ({@link #SMART_HEALTH_LINES}), or {@code missing smartctl}. A read of
         * health only: a helper older than it leaves the drives' health not known and lacks nothing an operation needs,
         * so it never counts towards {@link #needed} (since 7: version 6 woke sleeping drives and dropped the status).
         * Version 8 also asks an NVMe drive for its health log; a helper 7 is still asked, and its NVMe answers are
         * judged by smartctl's word as before, until the server's page has its helper brought level.
         */
        SMART_HEALTH("smart-health", 7, false, true);

        private final String token;
        private final int since;
        private final boolean forAreas;

        private final boolean optional;

        Verb(@NonNull String token, int since) {
            this(token, since, false, false);
        }

        Verb(@NonNull String token, int since, boolean forAreas, boolean optional) {
            this.token = token;
            this.since = since;
            this.forAreas = forAreas;
            this.optional = optional;
        }

        public @NonNull String token() {
            return this.token;
        }

        /** @return the lowest helper version that does what this verb asks now */
        public int since() {
            return this.since;
        }

        /** @return whether only a server keeping folders on areas beside its first is asked this verb */
        public boolean forAreas() {
            return this.forAreas;
        }

        /** @return whether only a read of the host's health asks this verb, which an older helper leaves unknown */
        public boolean optional() {
            return this.optional;
        }
    }

    /**
     * The lowest helper version that does every verb this controller calls of a server with one storage area: the
     * highest {@link Verb#since} of the verbs neither {@link Verb#forAreas} nor {@link Verb#optional}. A helper at it
     * {@link #VERSION} may be newer (a version raised only to drop a verb no longer used, or for further areas).
     */
    public static int needed() {
        int needed = 1;
        for (Verb verb : Verb.values()) {
            if (!verb.forAreas() && !verb.optional()) {
                needed = Math.max(needed, verb.since());
            }
        }
        return needed;
    }

    /**
     * Where a non-root controller stands with the helper of one server.
     *
     * @param installed the installed helper's version: 0 for none, 1 for one that predates {@link Verb#HELPER_VERSION}
     * @param granted   whether sudo lets this controller run it: an installed helper without its sudoers grant does
     *                  nothing, whatever its version
     */
    public record Standing(int installed, boolean granted) {

        /** A helper sudo runs, of that version. */
        public Standing(int installed) {
            this(installed, true);
        }

        /**
         * @return whether the installed helper does all this controller asks of a server with one storage area: no
         *         verb it calls needs more ({@link #needed}), whatever newer text exists
         */
        public boolean level() {
            return level(needed());
        }

        /** @return whether the installed helper is granted and at least the version a server needs */
        public boolean level(int needed) {
            return this.granted && this.installed >= needed;
        }

        /** @return whether it does all this controller asks and a newer helper text still exists */
        public boolean newerExists() {
            return newerExists(needed());
        }

        /** @return whether it does all a server needs and a newer helper text still exists */
        public boolean newerExists(int needed) {
            return level(needed) && this.installed < VERSION;
        }

        public boolean missing() {
            return this.installed == 0;
        }

        /** @return whether it is installed and sudo refuses to run it: its grant is missing, not its version */
        public boolean ungranted() {
            return this.installed > 0 && !this.granted;
        }
    }

    /** How the controller's own machine runs one verb ({@link #localLane}): the three arms of {@link #snippet}. */
    public enum Lane {

        /** Through its helper, which does what the verb asks now. */
        HELPER,

        /** Refused in words ({@link #TOO_OLD}): a helper is installed and older than the verb, or unreadable. */
        TOO_OLD,

        /** Through the legacy grant of a machine with no helper installed. */
        LEGACY
    }

    private PrivilegedHelper() {
    }

    /**
     * The line of the helper's dispatch that answers one verb; an installed helper that lacks it
     * predates the verb (its installer was not re-run since the upgrade).
     */
    public static @NonNull String dispatchArm(@NonNull Verb verb) {
        return "    " + verb.token() + ")";
    }

    /**
     * How the controller's own machine runs a verb, the local twin of {@link #snippet}: a helper that does what the
     * verb asks runs it, one installed and older refuses in words before anything runs, and only a machine with none
     * keeps the legacy grant (F37: the local lanes fell back to the legacy argv, which an installer had revoked).
     */
    public static @NonNull Lane localLane(@NonNull Verb verb) {
        Path helper = Path.of(PATH);
        if (!Files.isExecutable(helper)) {
            return Lane.LEGACY;
        }
        try {
            List<String> lines = Files.readAllLines(helper);
            return lines.contains(dispatchArm(verb)) && versionIn(lines) >= verb.since() ? Lane.HELPER : Lane.TOO_OLD;
        } catch (IOException unreadable) {
            return Lane.TOO_OLD;
        }
    }

    /** @return the {@code HELPER_VERSION} a helper's text declares, 1 for one that declares none */
    static int versionIn(@NonNull List<String> lines) {
        for (String line : lines) {
            if (line.matches("HELPER_VERSION=\\d{1,6}")) {
                return Integer.parseInt(line.substring("HELPER_VERSION=".length()));
            }
        }
        return 1;
    }

    /**
     * Asks the helper of the server a shell reaches for its version, and whether sudo lets this controller run it: a
     * helper sudo refuses answers with the version its file declares, read without it.
     *
     * @return null for a root shell, which needs no helper and says nothing of one
     * @throws IllegalStateException when the server gave no answer: an unreachable server is no missing helper
     */
    public static @Nullable Standing standing(@NonNull HostShell shell) {
        if (shell.elevated()) {
            return null;
        }
        String helper = HostShell.quote(PATH);
        HostShell.Result result = shell.run("if [ -x " + helper + " ]; then if sudo -n -l " + helper
            + " >/dev/null 2>&1; then echo \"$(sudo -n " + helper + " " + Verb.HELPER_VERSION.token()
            + " 2>/dev/null || echo 1) 1\"; else echo \"$(sed -n 's/^HELPER_VERSION=\\([0-9]*\\)$/\\1/p' " + helper
            + " | head -n 1) 0\"; fi; else echo '0 1'; fi");
        String answer = result.text().trim();
        if (!result.ok() || !answer.matches("(\\d{1,6})? ?[01]")) {
            throw new IllegalStateException("the server did not say which helper it has: " + answer);
        }
        String[] parts = answer.split(" ");
        int installed = parts.length == 2 && !parts[0].isEmpty() ? Integer.parseInt(parts[0]) : 1;
        return new Standing(installed, "1".equals(parts[parts.length - 1]));
    }

    /**
     * Asks a granted helper of version {@link #AREAS_SINCE} or later which roots it confines its volume verbs to.
     *
     * @return the roots, the first area's first; null when the helper did not answer them
     */
    public static @Nullable List<String> roots(@NonNull HostShell shell) {
        HostShell.Result result = shell.run("sudo -n " + HostShell.quote(PATH) + " " + Verb.HELPER_ROOTS.token());
        if (!result.ok()) {
            return null;
        }
        return List.of(result.text().split("\n")).stream().map(String::trim).filter(root -> !root.isEmpty())
            .toList();
    }

    /**
     * The command an operator runs on the controller's machine to install or update one server's helper from the jar
     * this controller runs: the jar carries its installer ({@code --host-installer}), whose {@code --helper-only}
     * installs the helper and its sudoers grant and nothing else.
     *
     * @param volumeRoot a plain absolute path, as the installer insists
     * @param sshTarget  the server's ssh target, null for the controller's own machine
     */
    public static @NonNull String levelCommand(@NonNull String jar, @NonNull String volumeRoot,
                                               @Nullable String sshTarget) {
        return levelCommand(jar, volumeRoot, List.of(), sshTarget);
    }

    /**
     * {@link #levelCommand(String, String, String)} for a server keeping folders on further areas too.
     *
     * @param areas the roots of the server's areas beside its volume root, each a plain absolute path
     */
    public static @NonNull String levelCommand(@NonNull String jar, @NonNull String volumeRoot,
                                               @NonNull List<String> areas, @Nullable String sshTarget) {
        // A private file from mktemp, never a fixed /tmp name root would run; the jar's printout is complete and
        // checked before anything is copied or run.
        StringBuilder install = new StringBuilder(" --helper-only --volume-root \"" + volumeRoot + "\"");
        for (String area : areas) {
            install.append(" --area \"").append(area).append('"');
        }
        String printed = "f=$(mktemp) && java -jar " + HostShell.quote(jar) + " " + HostInstallerCommand.FLAG
            + " > \"$f\" && ";
        return sshTarget == null
            ? printed + "sudo bash \"$f\"" + install
            : printed + "ssh " + HostShell.quote(sshTarget) + " "
                + HostShell.quote("g=$(mktemp) && cat > \"$g\" && sudo bash \"$g\"" + install) + " < \"$f\"";
    }

    /** @return the file this controller runs from: its jar on a server */
    public static @NonNull String runningJar() {
        try {
            return Path.of(PrivilegedHelper.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                .toString();
        } catch (URISyntaxException | RuntimeException unlocated) {
            return "hohenheim-server.jar";
        }
    }

    /**
     * A shell snippet running one verb through {@code sudo -n} where the helper on the host the snippet runs on does
     * what the verb asks, refusing in words ({@link #TOO_OLD}) where it is installed and older, and running the legacy
     * command where no helper is installed.
     *
     * @param legacy the pre-helper script, already elevated with {@code sudo -n}
     * @param args   the verb's arguments, unquoted
     */
    public static @NonNull String snippet(@NonNull Verb verb, @NonNull String legacy,
                                          @NonNull String... args) {
        return snippet(verb, 0, legacy, args);
    }

    /**
     * {@link #snippet(Verb, String, String...)}, asking at least {@code minimum} of the helper beside the verb's own
     * {@link Verb#since}: a folder on a further area, or of a kind whose branch a verb gained later.
     */
    public static @NonNull String snippet(@NonNull Verb verb, int minimum, @NonNull String legacy,
                                          @NonNull String... args) {
        int since = Math.max(verb.since(), minimum);
        StringBuilder call = new StringBuilder("sudo -n ").append(HostShell.quote(PATH))
            .append(' ').append(verb.token());
        for (String arg : args) {
            call.append(' ').append(HostShell.quote(arg));
        }
        String helper = HostShell.quote(PATH);
        String answers = "grep -qxF " + HostShell.quote(dispatchArm(verb)) + ' ' + helper;
        if (since > 1) {
            answers += " && [ \"$(sed -n 's/^HELPER_VERSION=\\([0-9]*\\)$/\\1/p' " + helper + ")\" -ge "
                + since + " ] 2>/dev/null";
        }
        return "if [ -x " + helper + " ]; then if " + answers + "; then " + call + "; else { printf '%s\\n' "
            + HostShell.quote(TOO_OLD) + " >&2; false; }; fi; else " + legacy + "; fi";
    }

    /** The argv of one verb through {@code sudo -n}, for a caller that spawns no shell. */
    public static @NonNull List<String> argv(@NonNull Verb verb, @NonNull String... args) {
        List<String> argv = new ArrayList<>(List.of("/usr/bin/sudo", "-n", "--", PATH, verb.token()));
        argv.addAll(List.of(args));
        return List.copyOf(argv);
    }
}
