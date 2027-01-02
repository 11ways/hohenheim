package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.server.cli.HostInstallerCommand;
import be.elevenways.protoblast.common.util.BlastCollection;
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
 *
 * AIDEV-NOTE: since 15 the helper does its work in the machine's own mount namespace, decided once at its own start
 * (install-host.sh): the service runs under {@code ProtectSystem=full} and {@code PrivateTmp=true}, which hold /usr,
 * /boot and /etc read-only for every child of it, so a helper called by the service on its own machine could install
 * no package and write no LVM metadata or mount unit (Starfleet 2026-12-05), while over SSH it could. The verbs whose
 * work a helper 14 could not do from the service ({@link Verb#POOL_JOURNAL}, {@link Verb#POOL_VOLUME},
 * {@link Verb#PROGRAMS_INSTALL}) are since 15; a helper that cannot leave the sandbox refuses before any work.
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
    public static final int VERSION = 92;

    /** The helper version whose volume-files write takes the size, judging the room and the part's length first. */
    public static final int FILES_WRITE_SIZED = 65;

    /** The lowest group number a shared folder is given: the helper's {@code SHARED_GROUP_FIRST}. */
    public static final int SHARED_GROUP_FIRST = 8001;

    /** The highest group number a shared folder is given: the helper's {@code SHARED_GROUP_LAST}. */
    public static final int SHARED_GROUP_LAST = 8999;

    /** Where a shared folder of another machine is mounted, {@code <root>/sf<id>}: the helper's {@code REMOTE_ROOT}. */
    public static final String REMOTE_ROOT = "/srv/hohenheim/remote";

    /**
     * The helper version whose nft verbs take Hohenheim's own bridge-family tables (who may reach a card on the local
     * network): an older one refuses that family, so it never wrote one.
     */
    public static final int BRIDGE_TABLES = 20;

    /**
     * The list of cards a server leaves alone from its first moment, one {@code <address> <vendor>:<device>} per line,
     * written by {@link Verb#DEVICE_ASIDE} mode 0644: the service reads it as itself ({@code HostDevices}).
     */
    public static final String DEVICES_ASIDE_FILE = "/etc/hohenheim/devices-aside";

    /** GRUB's drop-in {@link Verb#DEVICE_START} writes, mode 0644, read by the service as itself. */
    public static final String DEVICES_START_FILE = "/etc/default/grub.d/hohenheim-devices.cfg";

    /** The kernel setting {@link Verb#DEVICE_START} writes: an Intel processor's kernel keeps cards apart with it. */
    public static final String DEVICES_START_PARAMETER = "intel_iommu=on";

    /**
     * The folder Hohenheim stages backups and dumps in on each storage area of its own machine, below the area's mount
     * point, made and given to the service by {@link Verb#STAGING_OWN}: a dot name, so no folder glob of the helper
     * ever takes it for an app's folder.
     */
    public static final String STAGING_FOLDER = ".hohenheim-staging";

    /**
     * The lowest helper version that keeps folders on more than one storage area: it confines each verb's path to the
     * configured root it lies under ({@code --area}) and carries the XFS project-quota branches. The first area's
     * btrfs and ZFS verbs keep their own minimums, so a server with one area runs on with an older helper.
     */
    public static final int AREAS_SINCE = 4;

    /**
     * The lowest helper version whose {@link Verb#INCUS_QUOTA} also takes a storage area of its machine by its root,
     * and waits until what was deleted on a btrfs filesystem is cleaned ({@code sync}).
     */
    public static final int QUOTA_AREAS_SINCE = 28;

    /**
     * The lowest helper version whose {@link Verb#VOLUME_GROUP} release takes a folder's mapping out of the machine's
     * subgid file before its ledger line, under shadow's lock: an older one dropped the ledger line first and then
     * failed on usermod, leaving the mapping with nothing to retry it, so it is never asked to release.
     */
    public static final int GROUP_RELEASE_SINCE = 28;

    /**
     * The lowest helper version whose {@link Verb#VOLUME_WRITE} takes {@link #CONFINED}: a shared folder's content, its
     * tenant's writing, unpacked without device nodes or set-id files. A folder's restore asks it, refused in the
     * too-old words below it before anything of the folder changes (SandboxFolders.planned).
     */
    public static final int CONFINED_WRITE_SINCE = 29;

    /** The last argument of {@link Verb#VOLUME_WRITE} asking a confined unpack ({@link #CONFINED_WRITE_SINCE}). */
    public static final String CONFINED = "confined";

    /**
     * The lowest helper version whose {@link Verb#STAGING_OWN} refuses a further area that is not mounted: an older one
     * would make the staging folder on the system disk beneath the empty mount point of a drive that is away, so an
     * area not established as there is never asked of it (DatabaseBackups.ownsAreaStaging).
     */
    public static final int MOUNT_JUDGED_STAGING = 59;

    /**
     * The lowest helper version whose XFS project-quota branches make a folder: version 4 ended without a word on a
     * folder that had no project yet, so no XFS area ever got one through it (Merlina, 2026-12-04).
     */
    public static final int XFS_SINCE = 5;

    /**
     * The lowest helper version whose {@link Verb#INCUS_QUOTA} reads a container's root disk on a btrfs pool of Incus
     * ({@code root <container>}): the pool's count, the root's limit on the pool and what it references, in one call.
     * Every write of a container root's size on a btrfs pool is judged by it (the save, a stopped container's deploy,
     * a repair); an older helper refuses a save in its too-old words before anything is written, and a deploy keeps
     * the root as it is and says why.
     */
    public static final int ROOT_LIMIT_SINCE = 30;

    /**
     * Since this version the volume-group arm maps an inner group of a folder on a pool of drives as they are
     * ({@code map <group>}); asked only for such a folder, so an older helper refuses that in its words.
     */
    public static final int INNER_GROUPS_SINCE = 33;

    /**
     * The lowest helper whose {@code network-route} arm takes a network's way out away ({@code none}): that form is the
     * one 19 answered, so an older helper still takes away what it wrote.
     */
    public static final int NETWORK_ROUTE_AWAY_SINCE = 19;

    /**
     * The lowest helper whose {@code network-route} arm writes the ranges a network reaches over the VPN: a network
     * that reaches none is written by an older one as before.
     */
    public static final int NETWORK_ROUTE_REACHES_SINCE = 75;

    /**
     * The lowest helper whose {@link Verb#VOLUME_OWN} gives a folder to the owner its declaration names
     * ({@code <path> <uid> <gid>}), and whose {@link Verb#VOLUME_GROUP} claim never hands out a number already owning
     * a top folder of the place the folder is made on.
     */
    public static final int DECLARED_OWNER_SINCE = 41;

    /**
     * The lowest helper whose {@link Verb#POOL_CHECK} checks one drive of a pool of drives as they are
     * ({@code scrub <uuid> start|resume|stop|status|findings}); asked only of a server holding such a pool, so an older
     * helper refuses that in its words and every other pool keeps its checks.
     */
    public static final int MEMBER_CHECK_SINCE = 42;

    /**
     * The lowest helper whose {@link Verb#SMART_HEALTH} asks each drive for its own temperature limit; an older one is
     * still asked, and its drives are judged against the assumed limit, so its read is no whole one.
     */
    public static final int TEMPERATURE_LIMIT_SINCE = 43;

    /**
     * The lowest helper whose {@link Verb#POOL_JOIN} {@code units} writes an open pool of drives as they are its units
     * again where they differ from its own text (the members' mount time limit), touching no mount; asked only of a
     * server holding such a pool, so an older helper refuses that in its words and the pool stays open as it is.
     */
    public static final int JOIN_UNITS_SINCE = 45;

    /**
     * The lowest helper whose {@link Verb#VOLUME_REPAIR} takes {@code <changed since>}, judging only what changed from
     * that epoch second on, and whose default ACLs never give others write; asked only by a folder keeping its own
     * access, so an older helper refuses that in words and the folder's read says so.
     */
    public static final int KEEP_ACCESS_SINCE = 49;

    /**
     * The lowest helper whose {@link Verb#VOLUME_REPAIR} takes {@code preview-close} and {@code repair-close}: others'
     * write taken away in the chmod that gives the group its rights. Asked only by an operator's Repair access (which
     * closes so unless asked not to) or the keeping of a folder last repaired so, never by a server's check: an older
     * helper refuses that in words and nothing is walked.
     */
    public static final int CLOSE_OTHERS_SINCE = 55;

    /**
     * The lowest helper whose {@link Verb#FILES_SERVE} opens folders by NFS too ({@code nfs} and {@code export} lines of
     * the served state), and whose joins keep what a computer holds of them (never-forget-nodes). Asked only where a
     * folder is opened by NFS; an older helper goes on serving over SMB and the NFS opening says so in words.
     */
    public static final int NFS_SINCE = 92;

    /**
     * The lowest helper whose {@link Verb#VPN_ROUTE} answers {@code read}: the interface its client was enrolled on and
     * that interface's own address and prefix. Asked only by a machine serving its folders that routes its local
     * network into the VPN; an older helper refuses it and its VPN's devices are not let in, failing closed.
     */
    public static final int VPN_READ_SINCE = 51;

    /**
     * The lowest helper whose {@link Verb#VOLUME_REPAIR} has every entry of a folder of several groups name them all
     * in its ACL (and every folder's default ACL), so a program holding any one changes all of it, and says so
     * ({@code @@every}); and whose join is mounted with posix_acl=true. An older helper's walk names none, which the
     * folder's read and a closing repair's preview say (FolderReach).
     */
    public static final int NAMES_EVERY_GROUP_SINCE = 57;

    /**
     * The lowest helper whose {@link Verb#VOLUME_REPAIR} has every entry name users beside the folder's groups, and
     * takes the names of users that left off again. Asked only of a folder with such an app, never by a server's check.
     */
    public static final int NAMES_USERS_SINCE = 85;

    /**
     * The folder Hohenheim keeps a storage's backups in on a storage area of its own machine, below the area's mount
     * point, made and given to the service by {@link Verb#BACKUPS_OWN}: a dot name, as {@link #STAGING_FOLDER}.
     */
    public static final String BACKUPS_FOLDER = ".hohenheim-backups";

    /**
     * The folder of one drive of a pool of drives as they are in which a folder stands whole on that drive, below the
     * drive's own mount point: a dot name, so the pool's count of folders outside it leaves it out, root's alone.
     */
    public static final String PLACES_FOLDER = ".hohenheim-places";

    /**
     * The lowest helper whose volume verbs take {@link #PLACES_FOLDER} of a pool's drive as a root, while the file
     * system mounted there is that drive's own, and refuse a size limit there.
     */
    public static final int DRIVE_PLACES_SINCE = 86;

    /** @return the lowest helper that confines the volume verbs to this root of a further area */
    static int rootSince(@NonNull String root) {
        return root.endsWith("/" + PLACES_FOLDER) ? DRIVE_PLACES_SINCE : AREAS_SINCE;
    }

    /** What a shell prints, to stderr, for a verb the installed helper does not answer yet. */
    public static final String TOO_OLD = "The privileged helper installed on this server is older than this Hohenheim"
        + " and cannot do this yet; nothing was changed. The server's page says how to bring it level.";

    /** What a shell prints, to stderr, for an operation that needs the helper on a server where none is installed. */
    public static final String MISSING = "No privileged helper is installed on this server, and this operation needs"
        + " one; nothing was changed. The server's page says how to install it.";

    /**
     * The lines the helper's {@code smart-health} arm runs, the very text a root shell runs itself: smartctl asked with
     * {@code -n standby}, so a drive asleep is not woken, and its exit status printed after each drive's answer. Every
     * drive is asked as JSON after a marker line in the same one read: an NVMe drive for its health log and its
     * capabilities ({@code -A -c -j}, the latter its warning temperature from smartctl 7.5), every other for its
     * identity, attributes, self-test log, SCT temperature status and history and its temperature statistics
     * ({@code -i -A -l selftest -l scttemp -l devstat,5 -j}), which say its own temperature limit. A drive whose serial
     * is one of the positional parameters (a drive out of use, since {@link Verb#DRIVE_STOP}) is never asked: its
     * section says {@code @@left} alone.
     *
     * AIDEV-NOTE: ONE text in two places, the controller's root lane and the helper's arm in install-host.sh;
     * {@code PrivilegedHelperDriftTest} binds the arm to this constant. POSIX and {@code set -eu} safe, as the helper
     * runs under {@code set -euo pipefail}: a failing smartctl ends in its status line, never in the helper's exit.
     * A helper 8 asks an ATA drive for its word alone, and that answer is judged by the word as before. A drive
     * without SCT or device statistics only sets smartctl's exit bit 2 (an optional command failed), which judges
     * nothing; a helper 42 or older asks for no limit, so its drives are judged against the assumed one.
     */
    public static final String SMART_HEALTH_LINES = "if command -v smartctl >/dev/null 2>&1; then"
        + " lsblk -dn -o NAME,TYPE,SERIAL | while read -r n t i; do [ \"$t\" = disk ] || continue;"
        + " case \"$n\" in ''|*[!A-Za-z0-9_-]*) continue ;; esac; echo \"== $n\"; o=;"
        + " for k in \"$@\"; do if [ \"$k\" = \"$i\" ]; then o=1; fi; done; if [ -n \"$o\" ]; then echo '"
        + StorageHealthSources.SmartDrives.LEFT + "'; continue; fi; s=0;"
        + " a='-i -A -l selftest -l scttemp -l devstat,5 -j';"
        + " case \"$n\" in nvme*) a='-A -c -j' ;; esac; echo '" + StorageHealthSources.SmartDrives.PARTS + "';"
        + " smartctl -n standby -H $a \"/dev/$n\" 2>&1 || s=$?; echo \"" + StorageHealthSources.SmartDrives.EXIT
        + "$s\"; done; else echo '" + StorageHealthSources.MISSING + "smartctl'; fi";

    /**
     * The whole disks an operator allowed a pool since install, one serial per line, which {@link Verb#POOL_ADMIT}
     * writes and the helper honours as it does the installer's {@code --pool-drive}; {@link #POOL_DRIVES_LINES} prints
     * them as {@code POOL_ADMITTED=(...)}.
     */
    public static final String POOL_ADMITTED_FILE = "/etc/hohenheim/pool-admitted";

    /**
     * The lines the helper's {@code pool-drives} arm runs, the very text a root shell runs itself: every block
     * device as {@code lsblk}'s JSON tree, the {@code /dev/disk/by-path} names, the enclosure slots, the
     * {@code /dev/md} links, the volume group of every LVM physical volume and the disks root allowed a pool at
     * install (the helper's own {@code POOL_*} lines) and an operator since ({@link #POOL_ADMITTED_FILE}), each part
     * after its own marker line ({@code HostDrives}).
     *
     * AIDEV-NOTE: read only. The helper runs with globbing off ({@code set -f}), so each glob runs in a subshell that
     * turns it on, and a part that finds nothing prints nothing; {@code pvs} is the one part only root may read. The
     * allowed disks are read from the helper's text, which a root shell and the helper itself both can.
     */
    public static final String POOL_DRIVES_LINES = "echo '@@lsblk'; lsblk -J -b -o"
        + " NAME,TYPE,SIZE,SERIAL,WWN,MODEL,ROTA,PHY-SEC,LOG-SEC,FSTYPE,LABEL,MOUNTPOINT;"
        + " echo '@@paths'; ( set +f; for l in /dev/disk/by-path/*; do if [ -L \"$l\" ]; then"
        + " printf '%s %s\\n' \"${l##*/}\" \"$(readlink -f \"$l\")\"; fi; done );"
        + " echo '@@slots'; ( set +f; for d in /sys/class/enclosure/*/*/device/block/*; do if [ -e \"$d\" ]; then"
        + " printf '%s\\t%s\\n' \"${d##*/}\" \"$(basename \"$(dirname \"$(dirname \"$(dirname \"$d\")\")\")\")\";"
        + " fi; done );"
        + " echo '@@md'; ( set +f; for l in /dev/md/*; do if [ -L \"$l\" ]; then"
        + " printf '%s %s\\n' \"${l##*/}\" \"$(readlink -f \"$l\")\"; fi; done );"
        + " echo '@@pvs'; if command -v pvs >/dev/null 2>&1; then pvs --noheadings -o pv_name,vg_name 2>/dev/null"
        + " || true; fi; echo '@@allowed'; grep -E '^POOL_(DRIVES|CONTROLLERS|FAST)=' " + PATH + " 2>/dev/null"
        + " || true; if [ -f " + POOL_ADMITTED_FILE + " ]; then printf 'POOL_ADMITTED=(%s)\\n' \"$(sed \"s/.*/'&'/\" "
        + POOL_ADMITTED_FILE + " | tr '\\n' ' ')\"; fi";

    /**
     * The lines the helper's {@code pool-health} arm runs with {@code serial} and {@code kind} set, the very text a
     * root shell runs after setting them: the one whole disk whose serial that is, read back before anything is asked
     * of it, starts its short or long SMART self-test; a self-test never writes the drive's data. Two disks reporting
     * one serial (some USB bridges) are refused: the helper never guesses which one is meant.
     */
    public static final String POOL_HEALTH_LINES = "case \"$kind\" in short|long) ;; *) echo 'hohenheim-helper:"
        + " refused: a self-test is short or long' >&2; exit 77 ;; esac; case \"$serial\" in ''|*[!A-Za-z0-9._-]*)"
        + " echo 'hohenheim-helper: refused: not a plain serial' >&2; exit 77 ;; esac;"
        + " d=$(lsblk -dnr -o NAME,SERIAL,TYPE | awk -v s=\"$serial\""
        + " '$2 == s && $3 == \"disk\" { n++; d = $1 } END { if (n == 1) print d }');"
        + " if [ -z \"$d\" ] || [ \"$(lsblk -dnr -o SERIAL \"/dev/$d\")\" != \"$serial\" ]; then"
        + " echo 'hohenheim-helper: refused: not exactly one whole disk has that serial' >&2; exit 77; fi;"
        + " smartctl -t \"$kind\" \"/dev/$d\"";

    /**
     * The lines the helper's {@code area-look} arm runs, the very text a controller runs itself as a root shell or
     * where no helper does it: with an area's root and the folders asked for as its parameters, the file system there,
     * where it is mounted, and which of the folders are in it ({@link RootFacts}).
     *
     * AIDEV-NOTE: POSIX and {@code set -eu} safe. A device's name (/dev/loop0, /dev/sdb1) is no identity: it changes
     * between two starts of a machine. A file system on a device whose UUID is not read (udev has not seen it yet, an
     * unprivileged container) therefore has no name here, which its reader takes as not known and never as another
     * file system. A type that lies on no device and has no UUID (a joined pool's mergerfs) is named by its type
     * alone, as its source lists its drives. The root is looked into first, so a mount made on first use (an
     * automount) is there when it is read.
     */
    public static final String AREA_LOOK_LINES = "p=\"$1\"; shift; ls -d \"$p/.\" >/dev/null 2>&1 || true; while [ ! -e \"$p\" ] && [ \"$p\" != / "
        + "]; do p=$(dirname \"$p\"); done; t=$(findmnt -no FSTYPE --target \"$p\" || true); u=$(findmnt "
        + "-no UUID --target \"$p\" || true); s=$(findmnt -no SOURCE --target \"$p\" || true); if [ -z "
        + "\"$u\" ]; then case \"$t:$s\" in *:/dev/*) ;; zfs:*) u=\"$s\" ;; *) u=\"$t\" ;; esac; fi; echo "
        + "\"type=$t\"; echo \"source=$u\"; echo \"mount=$(findmnt -no TARGET --target \"$p\" || true)\"; "
        + "for f in \"$@\"; do if [ -e \"$f\" ]; then echo \"seen=$f\"; else d=\"${f%/*}\"; while [ -n "
        + "\"$d\" ] && [ ! -e \"$d\" ]; do d=\"${d%/*}\"; done; [ -n \"$d\" ] || d=/; if [ -d \"$d\" ] && "
        + "[ -x \"$d\" ]; then echo \"gone=$f\"; fi; fi; done; true";

    /** Prints the version a helper's file declares, read without running it; nothing where it cannot be read. */
    static final String DECLARED_VERSION = "sed -n 's/^HELPER_VERSION=\\([0-9]*\\)$/\\1/p' " + HostShell.quote(PATH);

    /** Where Incus mounts each of its storage pools, {@code <root>/<pool>}: where {@link Verb#INCUS_QUOTA} acts. */
    public static final String INCUS_POOLS = "/var/lib/incus/storage-pools";

    /**
     * The lines the helper's {@code incus-quota} arm runs with {@code pool} and {@code action} set and the storage
     * areas of the machine as the positional parameters, the very text a root shell runs after setting them:
     * {@code state} prints {@code running yes|no|unknown} and {@code consistent yes|no|off|unknown} of the btrfs pool
     * Incus mounts at {@link #INCUS_POOLS}{@code /<pool>}, or of the btrfs filesystem a storage area's root
     * ({@code pool} starting with {@code /}) lies on; {@code rescan} starts the count of its quota groups again and
     * prints {@code started}; {@code sync} waits, two minutes at most, until every subvolume deleted there is cleaned
     * and prints {@code synced}; {@code root} (since {@link #ROOT_LIMIT_SINCE}, a pool only) prints what {@code state}
     * prints, then the quota group of the container {@code name} names: {@code referenced <bytes>} and
     * {@code limit <bytes>|none}, or {@code figures none} where the pool shows none (quotas off, no quota group). A
     * pool whose folder is not itself the mount point of a btrfs filesystem, a root that is none of the areas given,
     * or one not on btrfs, is refused.
     *
     * AIDEV-NOTE: the words matched are btrfs-progs' own, read on daystrom 2026-12-07 (v7.1): "rescan operation
     * running", "no rescan operation in progress", "WARNING: qgroup data inconsistent, rescan recommended" (stderr)
     * and "quotas not enabled". Each answer is captured whole before it is matched, never piped into an early-exiting
     * grep, as the helper runs under {@code set -o pipefail}. Fail closed: only a {@code qgroup show} that succeeded
     * without the inconsistency warning is {@code yes}; a read that failed for any other reason is {@code unknown},
     * which the controller counts as not counted. The mount is asked with {@code --mountpoint}, so a plain folder on a
     * btrfs root filesystem is no pool. The kernel marks the count inconsistent when the cleaner drops a deleted
     * subvolume whose quota group still holds numbers, seconds after the delete returned, hence {@code sync}.
     * AIDEV-NOTE: the known areas are the caller's positional parameters, so the helper (its configured roots) and a
     * root controller (its records, {@link QuotaCount#script}) judge a root by this one text (review of 2026-12-08).
     * Measured on daystrom 2026-12-08 on a loop btrfs with quotas never enabled: {@code rescan -s} says "no rescan
     * operation in progress" (exit 0) and {@code qgroup show} "quotas not enabled" (exit 1), so running no, consistent
     * off; mid-rescan {@code -s} says "rescan operation running (current key N)" and a second rescan "Operation now in
     * progress" (exit 1), which the rescan arm reads as started.
     * AIDEV-NOTE: {@code root} reads the pool itself because Incus does not: measured on daystrom 2026-12-08 (Incus 7.3),
     * the instance state's {@code disk.root.total} repeats its own config after the quota group's limit was cleared,
     * and the volume state's {@code used} is the EXCLUSIVE bytes (12 MB of a fresh Debian container) while the limit
     * counts the REFERENCED ones (418 MiB), so a lowering judged by Incus's figure would wedge the guest. The
     * container's folder must be a subvolume root (inode 256), so a plain folder never answers for the pool's own group.
     * The pool's count is printed in the same call because a limit judged on an inconsistent or running count may be
     * judged on figures that are not what the root holds (review of 2026-12-08). The pool's filesystem is synced
     * before the figures are read, and a sync that fails prints {@code figures none}: measured on daystrom 2026-12-08,
     * a root an Incus refresh had just written 611 MiB into read 267 MiB referenced until {@code btrfs filesystem
     * sync}, which a restore's judgement right after its stand-in landed would have trusted (second review). The sync
     * is bounded at 10 seconds, well inside a save's bound, and one that does not end reads as {@code figures none},
     * never as figures (third review).
     */
    public static final String INCUS_QUOTA_LINES = "case \"$pool\" in /*) k=''; for r in \"$@\"; do"
        + " [ \"$r\" != \"$pool\" ] || k=yes; done; if [ -z \"$k\" ]; then echo \"hohenheim-helper: refused: '$pool' is"
        + " no storage area of this machine\" >&2; exit 77; fi; m=\"$pool\"; if [ -L \"$m\" ] || [ \"$(stat"
        + " -f -c %T \"$m\" 2>/dev/null || true)\" != btrfs ]; then echo 'hohenheim-helper: refused: not a btrfs storage"
        + " area' >&2; exit 77; fi ;; ''|.*|-*|*[!A-Za-z0-9_.-]*) echo 'hohenheim-helper: refused: not a plain pool"
        + " name' >&2; exit 77 ;; *) m=\"" + INCUS_POOLS + "/$pool\"; if [ -L \"$m\" ] || [ \"$(findmnt -n -f -o"
        + " FSTYPE --mountpoint \"$m\" 2>/dev/null || true)\" != btrfs ]; then echo 'hohenheim-helper: refused: not a"
        + " mounted btrfs pool of Incus' >&2; exit 77; fi ;; esac;"
        + " case \"$action\" in root) case \"$pool\" in /*) echo 'hohenheim-helper: refused: a root disk is read on a"
        + " pool of Incus' >&2; exit 77 ;; esac; case \"${name:-}\" in ''|.*|-*|*[!A-Za-z0-9-]*) echo"
        + " 'hohenheim-helper: refused: not a plain container name' >&2; exit 77 ;; esac; v=\"$m/containers/$name\";"
        + " if [ -L \"$v\" ] || [ \"$(stat -c %i \"$v\" 2>/dev/null || true)\" != 256 ]; then echo"
        + " 'hohenheim-helper: refused: no root disk of that container on the pool' >&2; exit 77; fi ;; esac;"
        + " case \"$action\" in state|root) r=\"$(btrfs quota rescan -s \"$m\" 2>&1 || true)\";"
        + " case \"$r\" in *'operation running'*) echo 'running yes' ;; *'no rescan operation in progress'*) echo"
        + " 'running no' ;; *) echo 'running unknown' ;; esac;"
        + " if q=\"$(btrfs qgroup show \"$m\" 2>&1)\"; then case \"$q\" in *'not enabled'*) echo 'consistent off' ;;"
        + " *inconsistent*) echo 'consistent no' ;; *) echo 'consistent yes' ;; esac; else case \"$q\" in"
        + " *'not enabled'*) echo 'consistent off' ;; *) echo 'consistent unknown' ;; esac; fi ;; esac;"
        + " case \"$action\" in state) ;;"
        + " rescan) if ! btrfs quota rescan \"$m\" >/dev/null 2>&1; then"
        + " case \"$(btrfs quota rescan -s \"$m\" 2>&1 || true)\" in *'operation running'*) ;; *) echo"
        + " 'hohenheim-helper: refused: the count of the pool did not start' >&2; exit 77 ;; esac; fi; echo started ;;"
        + " sync) if ! timeout 120 btrfs subvolume sync \"$m\" >/dev/null 2>&1; then echo 'hohenheim-helper: refused:"
        + " what was deleted there was not cleaned within 120 seconds' >&2; exit 77; fi; echo synced ;;"
        + " root) if timeout 10 btrfs filesystem sync \"$m\" >/dev/null 2>&1"
        + " && q=\"$(btrfs qgroup show -rf --raw \"$v\" 2>&1)\"; then printf '%s\\n' \"$q\" | awk"
        + " '$1 ~ /^0\\/[0-9]+$/ { print \"referenced \" $2; print \"limit \" $4; f = 1 } END { if (!f) exit 1 }'"
        + " || echo 'figures none'; else echo 'figures none'; fi ;;"
        + " *) echo 'hohenheim-helper: refused: a quota action is state, rescan, sync or root' >&2; exit 77 ;; esac";

    /** The helper's verbs; the token is the first argument it is called with. */
    public enum Verb {

        /**
         * {@code <path>}: make the parent, then create the btrfs subvolume unless one exists; on XFS a folder, walked to
         * give its files its project only while its walk record does not stand (XfsVolumeOperations, since 63).
         */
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

        /**
         * {@code <path> <uid>}: give the volume directory itself to the uid, mode 0700; {@code <path> <uid> <gid>}
         * (since {@link #DECLARED_OWNER_SINCE}): to the owner its declaration names, mode 0770, never root nor a
         * number the machine's own accounts or groups hold.
         */
        VOLUME_OWN("volume-own", 1),

        /** {@code <snapshot>}: write a tar of one snapshot-tree copy to stdout, numeric owners and ACLs kept (61). */
        VOLUME_READ("volume-read", 1),

        /**
         * {@code <path> list [<below>]|read <since>|add}: a volume whose files never change, in use: its entries or a
         * folder's inside it listed, a tar of what changed since that second to stdout, or a tar from stdin unpacked as
         * the user owning the volume (since 87).
         */
        VOLUME_FIXED("volume-fixed", 87, false, true),

        /**
         * {@code <path> <below> <target> probe|fill <copy>|take [mirror]|back|clear}: a folder inside a volume becomes
         * the volume {@code target}: its files' data shared on one area and never copied, a copy on another (since 87).
         */
        VOLUME_SPLIT("volume-split", 87, false, true),

        /**
         * {@code <path> <uid|keep> [confined]}: unpack a tar from stdin into the empty volume, then give every entry to
         * the uid; confined ({@link #CONFINED_WRITE_SINCE}) with no device node and no file keeping a set-id bit.
         */
        VOLUME_WRITE("volume-write", 1),

        /**
         * {@code <path> <uid>}: what the number owning the folder itself owns in it, and every ACL entry naming that
         * number, given to the uid; every other owner stays (since 77). Asked only where an app that runs as its own
         * user is put back into another app, so an older helper refuses that alone, in words.
         */
        VOLUME_RENUMBER("volume-renumber", 77, false, true),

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
         * judged by smartctl's word as before, until the server's page has its helper brought level. Version 9 asks
         * every other drive for its attributes and self-test log as JSON too; a helper 8's answers are judged as before.
         * Since {@link #DRIVE_STOP} it takes the serials of the drives out of use, which it never asks.
         */
        SMART_HEALTH("smart-health", 7, false, true, false, true, TEMPERATURE_LIMIT_SINCE),

        /**
         * Print every whole disk of the host with what is on it ({@link #POOL_DRIVES_LINES}): the inventory of the
         * storage sweep, a read only. A helper older than it leaves the inventory unread (since 9).
         */
        POOL_DRIVES("pool-drives", 9, false, true, false, true),

        /**
         * {@code <serial> <short|long>}: start that drive's SMART self-test ({@link #POOL_HEALTH_LINES}). Asked by the
         * scheduled self-tests only, so a helper older than it leaves them not run and lacks nothing else (since 9).
         */
        POOL_HEALTH("pool-health", 9, false, true),

        /**
         * {@code <pool> <serial> <part>:<start MiB>:<size MiB>:<uuid>... | release}: wipe a disk root allowed a pool
         * and cut it into the pool's partitions, or leave one cut so as it is; release gives it back empty (since 11:
         * the UUID of each part's array, which no wipe touches).
         */
        POOL_CLAIM("pool-claim", 11, false, true, true),

        /**
         * {@code <pool> make <part> <MiB> | remove <part>}: a part's write journal on the fast group (since 15: LVM
         * writes its metadata archive under /etc, which a helper 14 called by the service could not).
         */
        POOL_JOURNAL("pool-journal", 15, false, true, true),

        /**
         * {@code <pool> make|remove <part> <uuid> <serial>... | fail|add <part> <uuid> <serial> | swap <part> <uuid>
         * <old> <new>}: a part as RAID 6 with its journal, known by its UUID: made, assembled, a member taken out, one
         * added to be rebuilt, or one copied onto a new drive in service (since 11).
         */
        POOL_PART("pool-part", 11, false, true, true),

        /**
         * {@code <pool> make|extend <part> <uuid> [<most bytes>] | join|move <part> <uuid> [<part>:<uuid>...] | shrink
         * <bytes> | remove <part>:<uuid>...}: the pool's volume, Btrfs, mount; since 12 extend keeps the volume at
         * most that large (a spare reserve) and a move goes onto the named parts; since 15 its LVM metadata, mount unit
         * and unmount reach the machine's own view also when the service calls it.
         */
        POOL_VOLUME("pool-volume", 15, false, true, true),

        /** {@code <pool> [<part>:<uuid>...]}: what the machine holds of the pool, foreign arrays apart (since 11). */
        POOL_READ("pool-read", 11, false, true, true),

        /**
         * {@code <pool> log <cursor> | file <root> <inode> <offset> | where <logical> | read <part> <uuid> <offset> |
         * write <part> <uuid> <offset> <slot> <sha256> <page>}: the kernel's checksum complaints about the pool, at
         * most 200 a look from the cursor on (since 14), a block mapped to one stripe of one part, its pages read, and
         * one page rewritten when both parities name it (since 12).
         */
        POOL_MEND("pool-mend", 14, false, true, true),

        /**
         * {@code <pool> scrub | check <part> <uuid>}: the weekly scrub and a part's monthly array check (since 12);
         * {@code <pool> scrub <uuid> start|resume|stop|status | findings <epoch>}: one drive of a pool of drives as
         * they are checked in a unit of its own, followed and stopped ({@link #MEMBER_CHECK_SINCE}).
         */
        POOL_CHECK("pool-check", 12, false, true, true),

        /**
         * {@code <pool> read|look <serial>... | state|conflicts <uuid>... | adopt <folder> <group|-> <uuid>... | open
         * <uuid>... | close | release <uuid>... | lost <uuid> | watch <seconds> <known|-> <uuid>...}: a pool of drives
         * as they are, its drives judged, mounted by their filesystems' UUIDs and joined (since 33); a member's leaving
         * marked by udev and the join closed while a reader still holds a file of it (since 34); the controller's wait
         * for a member leaving or coming back, each member's folder read in its state, the moves of an adoption
         * written out and each member given minutes to mount (since 37); read's one walk also sizing each top folder
         * and saying which drives each path on two of them lies on, and look judging without that walk (since 44);
         * {@code units <uuid>...} writing an open pool's units again where they differ ({@link #JOIN_UNITS_SINCE}).
         * Asked only of a server making or holding such a pool, so an older helper refuses it in words and no other
         * pool lacks it.
         */
        POOL_JOIN("pool-join", 44, false, true, false),

        /**
         * {@code <program>...}: install the package of each program named, every one a program of the installer's
         * table ({@code PROGRAM_PACKAGES}, written into the helper at install), and print {@code installed},
         * {@code present} or {@code failed <the package manager's last line>} with its name; a name outside the table
         * is refused before anything is installed. Asked only by an operator's Install what is missing, so an older
         * helper refuses that in words and lacks nothing else (since 15: a helper 13 or 14 called by the service on
         * its own machine met a read-only /usr and installed nothing).
         */
        PROGRAMS_INSTALL("programs-install", 15, false, true),

        /**
         * {@code add|remove <address> <vendor>:<device>}: the list of cards the server leaves alone from its first
         * moment, the initramfs hook and script that leave each to vfio-pci before any driver loads, and the
         * distribution's rebuild of every initramfs, read back; a card no driver holds goes to vfio-pci at once. Asked
         * only by an operator giving a card whole, so an older helper refuses that in words (since 16).
         */
        DEVICE_ASIDE("device-aside", 16, false, true),

        /**
         * The kernel setting ({@link #DEVICES_START_PARAMETER}) an Intel machine whose firmware offers to keep cards
         * apart needs, as GRUB's drop-in ({@link #DEVICES_START_FILE}) read back from GRUB's configuration; a machine
         * not started through GRUB is refused in words (since 16).
         */
        DEVICE_START("device-start", 16, false, true),

        /** Restarts the machine through systemd ten seconds on, read back from its timer; nothing else (since 16). */
        SERVER_RESTART("server-restart", 16, false, true),

        /**
         * Prints this machine's display connectors ({@code display <connector> <status> <first mode>}), what its own
         * screen shows and whether the unit drawing on it runs ({@code shows}, {@code unit}). The heartbeat asks it
         * only of a helper that answers it, so an older one leaves the screen's read unknown and lacks nothing else
         * (since 17).
         */
        SCREEN("screen-read", 17, false, true),

        /**
         * {@code console|page|nothing}, a page's address on stdin: what the machine's own screen shows, its unit
         * written, enabled and started or stopped, read back. Asked only by an operator's choice of what the screen
         * shows, so an older helper refuses that in words (since 17).
         */
        SCREEN_SHOW("screen-show", 17, false, true),

        /**
         * {@code <area root>}: the area's {@link #STAGING_FOLDER}, made when missing and given to the account sudo
         * names as its caller, mode 0700; a root that is none of the helper's areas or mounted pools is refused. Asked
         * only when an area has the most room for a dump, so an older helper leaves the dump staged elsewhere and
         * lacks nothing else (since 18).
         */
        STAGING_OWN("staging-own", 18, false, true),

        /**
         * {@code <bridge> <table> <gateway>|direct <own address> <block> [<way in> <range>...] | <bridge> <table>
         * none} (the way in and its ranges since 75, {@link #NETWORK_ROUTE_REACHES_SINCE}): the route table and rules
         * a network of one's own leaves through one of its apps by, the server's own DNS questions from the bridge's
         * address among them (since 38; the routes and the bridge's rule alone since 19), written again from nothing,
         * or taken away; only a network's bridge. Taking away is the form a helper 19 already answered. Since 68 it
         * keeps one rule of each kind, deleting the copies an earlier apply left, and refuses where it cannot read the
         * machine's rules; since 69 under the table's lock (OwnNetworkState.ROUTE_LOCK), keeping the first copy; since 70
         * under the machine's lock, each rule in front of every foreign one (OwnNetworkState.ROUTE_PLACE).
         */
        NETWORK_ROUTE("network-route", 38, false, true),

        /**
         * {@code <path> <group>}: a shared folder's group, setgid bit and default ACL on the folder itself; only
         * {@code <area>/shared/<name>}, a group of the shared window the host does not name and the one the machine's
         * ledger lets that folder hold, entered there once the folder has it (since 23). Asked when a shared folder is
         * made, so an older helper refuses that in words.
         */
        VOLUME_SHARE("volume-share", 23, false, true),

        /**
         * {@code up <management address> <peer name>}, a setup key on stdin, {@code | down}: the NetBird client the
         * programs-install arm brought enrolled as the server's own routing peer with forwarding on, or taken off the
         * VPN and removed with forwarding put back as it was found. Asked only while an operator has a server route its
         * local network into the VPN, so an older helper refuses that in words (since 22). {@code read}: the client's
         * interface and its own address, {@code through <interface> <address>/<prefix>}, while the route is up
         * ({@link #VPN_READ_SINCE}).
         */
        VPN_ROUTE("vpn-route", 22, false, true),

        /**
         * {@code <path> claim [<group>]|map|release}, or {@code list}: a shared folder's group number from the
         * machine's ledger, the one truth every Hohenheim installation on that machine shares: claim prints the number
         * the folder holds (a folder on disk without a line, by the group it carries), else enters and prints the
         * lowest one no other shared folder on the machine holds, and claim with a group enters exactly that one;
         * claim refuses a folder that is not there; map lets unprivileged guests map the folder's group through
         * {@code /etc/subgid} (shadow's usermod); release drops the folder's line and that mapping once the folder is
         * gone; list prints the ledger's lines of folders on the helper's own storage (since 23).
         */
        VOLUME_GROUP("volume-group", 23, false, true),

        /**
         * {@code <name> mount|read nfs|smb <machine> <folder> <version> <options|-> [<account>] | unmount}: a shared
         * folder of another machine at {@link #REMOTE_ROOT}{@code /<name>}, mounted over an empty immutable directory
         * (NFS by address, or SMB 3 encrypted with an account whose password comes on stdin; hard, nosuid, nodev),
         * read (whether it is mounted and answers, its room, owner and whether root may write) or unmounted; an NFS
         * machine given by name with {@code addr=} in its options is reached there and named so in the helper's own
         * block of the server's /etc/hosts while it is mounted (since 25). Asked only for such a folder, so an older
         * helper refuses that in words.
         */
        REMOTE_MOUNT("remote-mount", 25, false, true),

        /**
         * {@code set <realm> <domain> <kdc>[,<kdc>...] | read | clear}: the server's Kerberos for NFS, its host keytab
         * base64 on stdin; rpc.gssd pointed at a krb5.conf and keytab of Hohenheim's own, avoiding DNS (since 25). Since
         * 26 a set closes rpcbind (port 111) where Hohenheim installed nfs-common and nothing there uses or may use
         * rpcbind, recorded in a file of its own, and says so in a line {@code rpcbind closed | kept <why> [<detail>] |
         * untouched} (RemoteMounts.KerberosFacts); clear, and an NFS 3 mount, open it again only where that record is.
         */
        REMOTE_KERBEROS("remote-kerberos", 25, false, true),

        /**
         * {@code <name> <uid> <principal>}: the ticket of a Kerberos folder's principal in the server's ticket cache of
         * that number, which rpc.gssd hands the NFS client, from the keytab on stdin, renewed halfway (since 24).
         */
        REMOTE_TICKET("remote-ticket", 24, false, true),

        /**
         * {@code <pool>|<area root> state|rescan|sync}, or {@code <pool> root <container>}: whether the btrfs pool
         * Incus mounts under
         * {@link #INCUS_POOLS}, or the filesystem of a storage area of its machine, counts its quota groups now, start
         * that count again, or wait until what was deleted there is cleaned ({@link #INCUS_QUOTA_LINES}). A pool's
         * state and rescan are since 27; an area's root and sync since {@link #QUOTA_AREAS_SINCE}, which a caller asks
         * for by that version, so an older helper refuses them in words and lacks nothing else; a container's root
         * limit since {@link #ROOT_LIMIT_SINCE}, asked by that version too.
         */
        INCUS_QUOTA("incus-quota", 27, false, true),

        /**
         * {@code <percent>}, a whole number 1 to 100: the backlight of the display the machine's screen draws on set
         * to it, its power switched on first, read back; a display that cannot be dimmed is refused in words. Asked
         * only once an operator set a brightness, so an older helper leaves the backlight as it is (since 32).
         */
        SCREEN_BRIGHT("screen-bright", 32, false, true),

        /**
         * {@code <path> list <dir> <most> | stat|read|mkdir <path> | write <path> <mode> [<size>] | rename <from> <to>
         * | delete <path> [recursive] | mode <path> <octal> | time <path> <epoch>}: one verb on the files of a shared
         * folder of {@code <area>/shared/<name>}, its inside path the tree's own, run as the files account in the
         * folder's group (and its inner groups) alone (since 35). A write given its size judges the room first and
         * replaces the file only with a part of exactly that size (since 65, FILES_WRITE_SIZED). Asked
         * only when a person opens a shared folder over SFTP, so an older helper refuses that in words.
         */
        VOLUME_FILES("volume-files", 35, false, true),

        /**
         * {@code write}, the served state on stdin, {@code | read}: what a server serves its computers over SMB
         * (FolderServing), its accounts, shares and Samba's settings written whole, the shares whose accounts shrank
         * closed, and what is in force read back. Asked only of a server switched to serve its shared folders, so an
         * older helper refuses that in words (since 36). Since 46 Samba's own smb.conf is written whole too (Debian's
         * file kept beside it once) and the read names what is in force that the arm did not write
         * (ServedState#foreign), so a server that served on an older helper is put right by its first look after the
         * level.
         */
        FILES_SERVE("files-serve", 46, false, true),

        /**
         * {@code <path> preview|repair|preview-close|repair-close <top folder>|- <cursor>|- <most entries> <most
         * seconds> [<changed since>|- [<users>|- <users leaving>|-]]}: Repair access of a shared folder of {@code <area>/shared/<name>}, or of its one
         * top folder: every entry walked set as {@link #VOLUME_SHARE} gives a new folder, or with preview only
         * counted, at most so many entries and seconds a call, each printing where the next goes on (AccessWalk); with
         * a since (from {@link #KEEP_ACCESS_SINCE}) only what changed from then on; with {@code -close} (from
         * {@link #CLOSE_OTHERS_SINCE}) others' write taken away too. Asked only by an operator's repair or a folder
         * keeping its own access, so an older helper refuses that in words (since 40).
         */
        VOLUME_REPAIR("volume-repair", 40, false, true),

        /**
         * {@code <path> <changed before>|- <uid>:<gid>:<groups>...}: whether running programs may write in a shared
         * folder, its top folders and the folders directly in them, on every drive, asked of the kernel as each one;
         * changes nothing (AccessReach). An older helper leaves it not known (since 85).
         */
        VOLUME_REACH("volume-reach", 85, false, true),

        /**
         * {@code set <chip> <connector>:<pwm>... | release <chip> <connector>... | guard}: a fan connector of one fan
         * chip ThermalSources knows set to a speed (its mode taken by hand, the mode found kept), or given back in
         * the mode found; only {@code pwm<n>} and {@code pwm<n>_enable} of the one hwmon folder of that chip are
         * written. Each set is Hohenheim's last word: the machine's own unit, which set installs, sets every connector
         * taken to full at its start and while that word is older than ServerCooling.LAST_WORD_SECONDS ({@code guard}).
         * While that word is young, guard keeps the machine's highest temperatures since the last set in
         * ServerCooling.PEAK_FILE, which each set empties (since 54). Asked only once an operator gave a fan to the
         * drives or the processor, so an older helper refuses that in words (since 47).
         */
        FAN_CONTROL("fan-control", 47, false, true),

        /**
         * {@code <serial>}: one more whole disk allowed a pool, an operator's act (a making that named the drive under
         * confirm), refused while the system, a mount, an array or a volume holds it; kept in
         * {@link #POOL_ADMITTED_FILE}. Asked only by such a making, so an older helper refuses that in words (since 48).
         */
        POOL_ADMIT("pool-admit", 48, false, true),

        /**
         * {@code <pool> read <serial>... | make <serial> | state|open <uuid> | close | watch <seconds> <known|-> <uuid> |
         * release <serial> <uuid|->}: a pool of one whole drive erased and given one XFS filesystem with project
         * quotas, mounted at the pool's place by its own unit (since 48). Asked only of a server making or holding
         * such a pool, so an older helper refuses it in words and no other pool lacks it.
         */
        POOL_ONE("pool-one", 48, false, true, false),

        /**
         * {@code <serial>...}: each drive an operator took out of use asked whether it sleeps, which wakes none, and
         * stopped where it spins; one line each, {@code asleep}, {@code stopped}, {@code absent} or {@code failed}
         * with its serial (DrivesOutOfUse). Asked only for a drive taken out of use, so an older helper refuses that
         * in words (since 50).
         */
        DRIVE_STOP("drive-stop", 50, false, true),

        /**
         * {@code <new serial> <healthy serial>}: the server's own mirror of two drives given its second half on the
         * new drive, erased, cut as the healthy half, each mirror given its member there and the new half's boot entry
         * made; one {@code step <name>} line before each step that writes, {@code mirrored <serial>} at the end
         * (SystemMirror). Asked only of a server whose read found such a mirror, so an older helper refuses that in
         * words (since 52).
         */
        SYSTEM_MIRROR("system-mirror", 52, false, true),

        /**
         * {@code set <way> on|off}: the processor's boost set by one way of ProcessorBoost.WAYS (its files below
         * ProcessorBoost.CPU, written with that way's value and read back), printing {@code boost <way> on|off} as
         * the files say it after. Asked only of a machine an operator holds off, or one being given back, so an older
         * helper refuses that in words (since 53).
         */
        PROCESSOR_BOOST("processor-boost", 53, false, true),

        /**
         * {@code write <ranges>}: sshd's per-source penalties exempt those ranges (comma separated) through the one
         * drop-in SshPenalties.FILE, the whole configuration checked with {@code sshd -t} before sshd reloads and what
         * stood put back where the check or the reload fails; the interim file SshPenalties.INTERIM removed with it.
         * Prints {@code exempt <list>|none} as {@code sshd -T} answers after it and {@code foreign <file>} for each other
         * file setting the keyword; {@code sshd none} or {@code penalties none} (before OpenSSH 9.8) where there is
         * nothing to exempt, writing nothing. Asked of every server by its minute, so an older helper refuses that in
         * words and nothing else lacks it (since 56).
         */
        SSH_PENALTIES("ssh-penalties", 56, false, true),

        /**
         * {@code write on|off <after>} with the apps on stdin, or {@code state <after>}: the host's own services given
         * their part of the memory, and the guard switched that ends one process of the app farthest above its
         * reservation when the whole machine stands still for memory; prints what the cgroups say, whether the guard
         * runs and what it did after that moment (since 79).
         */
        MEMORY_GUARD("memory-guard", 79, false, true),

        /**
         * {@code write auto|on|off}: sshd asks for a password and refuses every one through a PAM service of its own,
         * a key proven to get in over a new connection before and after and what stood put back where any step fails;
         * auto writes nothing where somebody could still sign in with a password. Prints SshPasswords.Sshd's lines.
         * Asked of every server by its minute, so an older helper refuses it in words (since 83).
         */
        SSH_PASSWORDS("ssh-passwords", 83, false, true),

        /**
         * Every key that opens an account by the files sshd reads for it: its fingerprint, kind, whether it is limited,
         * when its file last changed and its own comment, never the line it stands in; beside them the keys
         * {@link #SSH_PASSWORDS} proved with ({@code SshKeys} reads it). Read only; asked of every server by its
         * minute, so an older helper refuses it in words (since 88).
         */
        SSH_KEYS("ssh-keys", 88, false, true),

        /**
         * {@code on|off|state}: Debian's auditd run in Hohenheim's own unit with its own rules, which writes what is
         * started after an SSH sign-in to files in memory the service may read ({@code SshRecording}). Prints how it
         * stands, whether it was brought back, and what the kernel dropped. Asked each minute where the recording is on
         * and once where it is not, so an older helper refuses it in words (since 89).
         */
        SSH_RECORDING("ssh-recording", 89, false, true),

        /**
         * {@code <area root> <volume>...}: what file system is at the root and which of the volumes are in it
         * ({@link #AREA_LOOK_LINES}), read as root, since an app's folder may be closed to the service (since 81).
         */
        AREA_LOOK("area-look", 81, false, true),

        /** Why the machine's processor last reset, in ResetReason's words; read only (since 82). */
        RESET_REASON("reset-reason", 82, false, true),

        /**
         * {@code <area root>}: the area's {@link #BACKUPS_FOLDER}, made when missing and given to the account sudo
         * names as its caller, mode 0700, as {@link #STAGING_OWN} makes its folder; a root that is none of the
         * helper's areas or mounted pools is refused, and so is a further area that is not mounted (since 59, as
         * staging-own since then): nothing is made on the system disk beneath an area whose drive is away. Asked only
         * when an operator puts a storage on an area, so an older helper refuses that in words.
         */
        BACKUPS_OWN("backups-own", 59, false, true),

        /**
         * {@code <copy>}: {@code btrfs qgroup show --raw -f} of one copy in the volume root's snapshot tree, read only,
         * no file walked: what a release's copy holds (since 60). Asked only to count such copies, so an older helper
         * leaves that count not known.
         */
        VOLUME_COPY_USAGE("volume-copy-usage", 60, false, true),

        /**
         * {@code <copy> <copy>...}: copies of one app in the volume root's snapshot tree, oldest first, compared by
         * {@code btrfs send --no-data}: a line of bytes per copy but the last, what it holds that no later one does
         * (since 90). Asked only to measure such copies together, so an older helper leaves that not known.
         */
        VOLUME_COPIES_APART("volume-copies-apart", 90, false, true),

        /**
         * {@code set <pci address> <vendor>:<device> <level>}: one graphics card's speed, one of CardSpeed.LEVELS
         * written to its CardSpeed.LEVEL_FILE below CardSpeed.PCI, only while the card at that address has those ids
         * and a driver of CardSpeed.DRIVERS, and read back; prints {@code card <address> <level>} as the file says it
         * after. Asked only of a machine an operator keeps a card slow on, or one being given back, so an older
         * helper refuses that in words (since 62).
         */
        CARD_SPEED("card-speed", 62, false, true),

        /**
         * {@code <machine>}: the name of the firmware variables file one virtual machine's qemu.nvram links to, read
         * in its folder on whichever pool of Incus below {@link #INCUS_POOLS} holds it; prints MachineFirmware.SAID
         * and that name, or MachineFirmware.NONE where no link names a plain file there. Only the link is read. Asked
         * only by the read of a machine that asks for Secure Boot, so an older helper leaves that not established
         * (since 64).
         */
        MACHINE_FIRMWARE("machine-firmware", 64, false, true),

        /**
         * {@code probe|reflink <machine> <pool> [<device>@<pool>...] [<state file>...]}: an in-place restore's swap
         * of a machine's images from its stand-in (GuestSwap). probe says whether each pool named clones a file
         * without writing its data, refusing a state file reflink would refuse and, once the stand-in stands,
         * judging its files as reflink does (since 67; an older probe refuses every state file, a refresh); reflink
         * clones the stopped stand-in's image, each data disk's and each state file named into the stopped machine,
         * every part checked before any is renamed over its file. Both folders are derived from the machine's name
         * below {@link #INCUS_POOLS}. Asked only by an in-place restore from a repository, so an older helper leaves
         * that swap a refresh (since 66). {@code measure|subvolume|drop <container> <pool>}: what a system
         * container's refresh writes (since 71); its folder's subvolume exchanged with a snapshot of its stopped
         * stand-in's carrying its backup.yaml, credentials and qgroup limits, and the old one dropped once the restore
         * stands (since 72; probe answers a container a subvolume swap, an older one a refresh). probe and measure
         * say a container's room against its root size limit (since 73; GuestSwap#probed refuses an older answer).
         * {@code back <container> <pool> <way back>}: the stopped container put back on the subvolume its way back was
         * taken of, exchanged back from aside, and drop awaits every subvolume removed before it (since 74; an older
         * helper's put back is Incus's restore of the way back, GuestSwap#back).
         */
        GUEST_SWAP("guest-swap", 66, false, true),

        /**
         * No argument: the loop device under the volume root and under each {@code --area} put on direct I/O, one line
         * a root in LoopDirectIo's words; a root on a real partition is left alone, a refusal changes nothing. Asked
         * only of a server whose minute reading finds such a root cached, so an older helper lacks nothing else and
         * its server's page says it is behind (since 76).
         */
        LOOP_DIRECT("loop-direct", 76, false, true),

        /**
         * What the machine says of its operating system and its packages, in the sections the package manager's own
         * reading takes apart ({@code packages}: every installed one). Asked once a day of a server that has it, so an
         * older helper leaves its updates not read, never "up to date" (since 78).
         */
        UPDATES_READ("updates-read", 78, false, true),

        /** Reads the package lists anew, naming each source that would not be read (since 78). */
        UPDATES_LISTS("updates-lists", 78, false, true),

        /** What an install of the names on stdin would do, from the package manager's own rehearsal (since 78). */
        UPDATES_REHEARSE("updates-rehearse", 78, false, true),

        /** Starts an install, a repair or the putting back of the package database in a unit of its own (since 78). */
        UPDATES_START("updates-start", 78, false, true),

        /** The install itself, run by that unit alone and refused to every other caller (since 78). */
        UPDATES_WORK("updates-work", 78, false, true),

        /** Where an install stands, read back from what it wrote down (since 78). */
        UPDATES_FOLLOW("updates-follow", 78, false, true),

        /** Whether Hohenheim does the machine's nightly updates instead of the machine itself (since 78). */
        UPDATES_OWN("updates-own", 78, false, true);

        private final String token;
        private final int since;
        private final boolean forAreas;

        private final boolean optional;

        private final boolean forPools;

        private final boolean heartbeat;

        private final int whole;

        Verb(@NonNull String token, int since) {
            this(token, since, false, false, false);
        }

        Verb(@NonNull String token, int since, boolean forAreas, boolean optional) {
            this(token, since, forAreas, optional, false);
        }

        Verb(@NonNull String token, int since, boolean forAreas, boolean optional, boolean forPools) {
            this(token, since, forAreas, optional, forPools, false);
        }

        Verb(@NonNull String token, int since, boolean forAreas, boolean optional, boolean forPools,
             boolean heartbeat) {
            this(token, since, forAreas, optional, forPools, heartbeat, since);
        }

        Verb(@NonNull String token, int since, boolean forAreas, boolean optional, boolean forPools,
             boolean heartbeat, int whole) {
            this.token = token;
            this.since = since;
            this.forAreas = forAreas;
            this.optional = optional;
            this.forPools = forPools;
            this.heartbeat = heartbeat;
            this.whole = Math.max(since, whole);
        }

        /**
         * @return the lowest helper version answering this verb whole, as this Hohenheim reads it now: above
         *         {@link #since} for a read an older helper still answers in part
         */
        public int whole() {
            return this.whole;
        }

        /**
         * @return whether every server's heartbeat asks this verb for what the server's read says (its drives and
         *         their health): an older helper leaves that not known, which its read must not call nothing
         */
        public boolean heartbeat() {
            return this.heartbeat;
        }

        /** @return whether a disk pool's work calls this verb: a server with a pool or a drive allowed one needs it */
        public boolean forPools() {
            return this.forPools;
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

        /**
         * @return whether only a read of the host's health or screen, a disk pool's operation, an operator's install
         *         of missing programs, card given whole, restart or choice of what the screen shows, or the restore of
         *         an app that runs as its own user into another app asks this verb: an older helper leaves the read
         *         unknown and the others refused in words, and no other work lacks it
         */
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
     * The lowest helper version that does every verb a disk pool's work calls: a server holding a pool or a drive
     * root allowed one needs it ({@code StorageAreas.helperNeeded}), so its read never calls an older helper level.
     */
    public static int poolNeeded() {
        int needed = 1;
        for (Verb verb : Verb.values()) {
            if (verb.forPools()) {
                needed = Math.max(needed, verb.since());
            }
        }
        return needed;
    }

    /**
     * The lowest helper version that does every verb a server's heartbeat asks for its read ({@link Verb#heartbeat}):
     * an older one leaves the server's drives and their health not known.
     */
    public static int heartbeatWanted() {
        int wanted = 1;
        for (Verb verb : Verb.values()) {
            if (verb.heartbeat()) {
                wanted = Math.max(wanted, verb.whole());
            }
        }
        return wanted;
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
        return localLane(verb, verb.since());
    }

    /** {@link #localLane(Verb)}, asking at least {@code minimum} of the helper, as the minimum's snippet does. */
    public static @NonNull Lane localLane(@NonNull Verb verb, int minimum) {
        Path helper = Path.of(PATH);
        if (!Files.isExecutable(helper)) {
            return Lane.LEGACY;
        }
        try {
            List<String> lines = Files.readAllLines(helper);
            return lines.contains(dispatchArm(verb)) && versionIn(lines) >= Math.max(verb.since(), minimum)
                ? Lane.HELPER : Lane.TOO_OLD;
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
     * AIDEV-NOTE: a granted helper that does not answer {@link Verb#HELPER_VERSION} (its call failed, or it predates the
     * verb) is read from the {@code HELPER_VERSION} its file declares, as the ungranted one is. Only a file this
     * controller reads that declares none reads as version 1. A file it cannot read is no version: sed's complaint
     * reaches the answer (HostShell merges stderr into the text), which then matches nothing, so this throws "did not
     * say" and the server keeps its last answer; the page never says an older number than the one installed.
     *
     * @return null for a root shell, which needs no helper and says nothing of one
     * @throws IllegalStateException when the server gave no answer: an unreachable server is no missing helper
     */
    public static @Nullable Standing standing(@NonNull HostShell shell) {
        if (shell.elevated()) {
            return null;
        }
        String helper = HostShell.quote(PATH);
        String declared = DECLARED_VERSION + " | head -n 1";
        HostShell.Result result = shell.run("if [ -x " + helper + " ]; then if sudo -n -l " + helper
            + " >/dev/null 2>&1; then echo \"$(sudo -n " + helper + " " + Verb.HELPER_VERSION.token()
            + " 2>/dev/null || " + declared + ") 1\"; else echo \"$(" + declared + ") 0\"; fi; else echo '0 1'; fi");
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
        return levelCommand(jar, new LevelArguments(volumeRoot, areas), sshTarget);
    }

    /** {@link #levelCommand(String, String, List, String)} for arguments a caller already holds. */
    public static @NonNull String levelCommand(@NonNull String jar, @NonNull LevelArguments arguments,
                                               @Nullable String sshTarget) {
        // A private file from mktemp, never a fixed /tmp name root would run; the jar's printout is complete and
        // checked before anything is copied or run.
        String install = " " + arguments.words();
        String printed = "f=$(mktemp) && java -jar " + HostShell.quote(jar) + " " + HostInstallerCommand.FLAG
            + " > \"$f\" && ";
        return sshTarget == null
            ? printed + "sudo bash \"$f\"" + install
            : printed + "ssh " + HostShell.quote(sshTarget) + " "
                + HostShell.quote("g=$(mktemp) && cat > \"$g\" && sudo bash \"$g\"" + install) + " < \"$f\"";
    }

    /**
     * THE arguments of the installer's {@code --helper-only} run that levels one server's helper: the page's command
     * ({@link #levelCommand}) and the deploy's ({@code --helper-level}) both take them from here.
     *
     * @param volumeRoot the first area's root, a plain absolute path, as the installer insists
     * @param areas      the roots of the server's areas beside its first, each a plain absolute path
     */
    public record LevelArguments(@NonNull String volumeRoot, @NonNull List<String> areas) {

        public LevelArguments {
            areas = List.copyOf(areas);
        }

        /** @return the arguments one by one, unquoted, as a program receives them */
        public @NonNull List<String> argv() {
            List<String> argv = new ArrayList<>(List.of("--helper-only", "--volume-root", this.volumeRoot));
            for (String area : this.areas) {
                argv.add("--area");
                argv.add(area);
            }
            return argv;
        }

        /**
         * @return {@link #argv} as shell words, as the page shows them: each root between double quotes (a plain
         *         absolute path holds no quote), each flag bare
         */
        public @NonNull String words() {
            List<String> words = new ArrayList<>();
            for (String argument : argv()) {
                words.add(argument.startsWith("--") ? argument : "\"" + argument + "\"");
            }
            return String.join(" ", words);
        }
    }

    /**
     * Reads the version of the helper installed on the machine this process runs on from its file, as
     * {@link #standing} does where sudo refuses it.
     *
     * @return 0 where none is installed
     * @throws IOException when the file is there and cannot be read
     */
    public static int installedHere() throws IOException {
        Path helper = Path.of(PATH);
        return Files.exists(helper) ? versionIn(Files.readAllLines(helper)) : 0;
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
        return guarded("sudo -n ", Math.max(verb.since(), minimum), verb, legacy, args);
    }

    /**
     * The script that runs one disk pool verb on the server a shell reaches: always through its helper, with
     * {@code sudo -n} unless the shell is root, refused in words where none is installed ({@link #MISSING}) or it is
     * older than the verb ({@link #TOO_OLD}).
     *
     * AIDEV-NOTE: a pool's verbs have no root-shell text of their own, unlike the reads above: which disks a pool may
     * erase is written into the helper alone at install, so a root controller runs the helper too and every refusal
     * of a disk root did not allow holds whoever calls.
     */
    public static @NonNull String pool(@NonNull HostShell shell, @NonNull Verb verb, @NonNull String... args) {
        return throughHelper(shell, verb.forPools() ? poolNeeded() : verb.since(), verb, args);
    }

    /**
     * The script that runs one verb on the server a shell reaches only through its helper, as {@link #pool} does: a
     * verb whose text exists nowhere but in the helper (the installer's table of programs and their packages).
     */
    public static @NonNull String throughHelper(@NonNull HostShell shell, @NonNull Verb verb,
                                                @NonNull String... args) {
        return throughHelper(shell, verb.since(), verb, args);
    }

    /** @return {@link #throughHelper(HostShell, Verb, String...)} for a form of the verb a later helper added */
    public static @NonNull String throughHelper(@NonNull HostShell shell, int since, @NonNull Verb verb,
                                                 @NonNull String... args) {
        return guarded(shell.sudo(), since, verb, "{ printf '%s\\n' " + HostShell.quote(MISSING) + " >&2; false; }",
            args);
    }

    /**
     * The script of a read this controller can also make itself, seeing less: through the helper where it does the verb
     * and sudo lets it, else the same lines as this controller's own account.
     *
     * @param lines the lines the verb's arm runs, reading {@code args} as its parameters
     */
    public static @NonNull String readAsRoot(@NonNull HostShell shell, @NonNull Verb verb, @NonNull String lines,
                                             @NonNull List<String> args) {
        String quoted = HostShell.quoteEach(args);
        String own = "set --" + quoted + "; " + lines;
        if (shell.elevated()) {
            return own;
        }
        return "if [ -x " + HostShell.quote(PATH) + " ] && " + answersTest(verb.since(), verb) + " && r=$(sudo -n "
            + HostShell.quote(PATH) + ' ' + verb.token() + quoted + " 2>/dev/null); then printf '%s\\n' \"$r\"; else "
            + own + "; fi";
    }

    private static @NonNull String guarded(@NonNull String prefix, int since, @NonNull Verb verb,
                                           @NonNull String legacy, @NonNull String... args) {
        StringBuilder call = new StringBuilder(prefix).append(HostShell.quote(PATH))
            .append(' ').append(verb.token());
        for (String arg : args) {
            call.append(' ').append(HostShell.quote(arg));
        }
        String helper = HostShell.quote(PATH);
        String answers = answersTest(since, verb);
        return "if [ -x " + helper + " ]; then if " + answers + "; then " + call + "; else { printf '%s\\n' "
            + HostShell.quote(TOO_OLD) + " >&2; false; }; fi; else " + legacy + "; fi";
    }

    /** @return the test that the helper's text answers {@code verb} at helper version {@code since} or later */
    private static @NonNull String answersTest(int since, @NonNull Verb verb) {
        String helper = HostShell.quote(PATH);
        String answers = "grep -qxF " + HostShell.quote(dispatchArm(verb)) + ' ' + helper;
        if (since > 1) {
            answers += " && [ \"$(" + DECLARED_VERSION + ")\" -ge " + since + " ] 2>/dev/null";
        }
        return answers;
    }

    /** What {@link #probe} prints of the helper of the machine it runs on. */
    public enum Probed {

        /** It does what the verb asks now. */
        ANSWERS,
        /** It is installed and older than the verb. */
        OLDER,
        /** None is installed. */
        MISSING;

        /** @return the member a probe printed, null for anything else (the machine did not answer) */
        public static @Nullable Probed of(@NonNull String printed) {
            return BlastCollection.first(values(), probed -> probed.name().equalsIgnoreCase(printed.trim()));
        }
    }

    /**
     * The script that says, without running it, whether the helper of the machine it runs on does what {@code verb}
     * asks now: what work through one verb asks before it writes anything elsewhere (VpnLanRoute).
     *
     * @return a script printing one {@link Probed} name, lowercased
     */
    public static @NonNull String probe(@NonNull Verb verb) {
        return "if [ -x " + HostShell.quote(PATH) + " ]; then if " + answersTest(verb.since(), verb)
            + "; then echo answers; else echo older; fi; else echo missing; fi";
    }

    /**
     * @param said what a script said, or what was kept of it without its final dot; null for nothing
     * @return whether it was refused for want of a helper that does the verb: none installed, or an older one
     */
    public static boolean lacks(@Nullable String said) {
        return said != null && (said.contains(TOO_OLD.substring(0, TOO_OLD.length() - 1))
            || said.contains(MISSING.substring(0, MISSING.length() - 1)));
    }

    /** @return what a helper's run said, as an operator reads it: its last line, without the helper's own prefix */
    public static @NonNull String saidBy(@NonNull String text) {
        String last = "";
        for (String line : text.split("\n")) {
            if (!line.isBlank()) {
                last = line.trim();
            }
        }
        return last.replaceFirst("^hohenheim-helper: refused: ", "");
    }

    /** The argv of one verb through {@code sudo -n}, for a caller that spawns no shell. */
    public static @NonNull List<String> argv(@NonNull Verb verb, @NonNull String... args) {
        List<String> argv = new ArrayList<>(List.of("/usr/bin/sudo", "-n", "--", PATH, verb.token()));
        argv.addAll(List.of(args));
        return List.copyOf(argv);
    }
}
