package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.server.util.PosixPaths;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The btrfs member's operations: one subvolume per volume, a qgroup limit per subvolume,
 * read-only snapshots beside it.
 *
 * AIDEV-NOTE: every command is idempotent BY CONSTRUCTION rather than by probing first --
 * a create over an existing subvolume, a destroy of an absent one and a quota re-apply all
 * succeed. A probe-then-act pair over a host shell is two round trips with a race between
 * them, and the loser of that race is a deploy that refuses over a directory that exists.
 *
 * AIDEV-NOTE: {@code btrfs quota enable} is run before every limit. It is a no-op on a
 * filesystem that already has quotas on, and without it {@code qgroup limit} fails on a
 * freshly carved filesystem -- the first workspace on a new host is exactly the case
 * nobody would have tested by hand.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class BtrfsVolumeOperations extends ShellVolumeOperations {

    /** How long the shell may take to compare copies: the helper's own bound of 120 seconds, and the round. */
    private static final long COMPARE_SECONDS = 150;

    BtrfsVolumeOperations(@NonNull VolumeBackend kind, @NonNull HostShell shell, int helperMinimum) {
        super(kind, shell, helperMinimum);
    }

    @Override
    public boolean create(@NonNull String hostPath) {
        String quoted = HostShell.quote(hostPath);
        // A plain directory left by an earlier backend is NOT silently adopted: it would
        // take no quota and no snapshot, which is the failure this whole tier exists to
        // make impossible. Only an absent path or an existing subvolume is acceptable.
        return runCreate("[ -e " + quoted + " ]", privileged(PrivilegedHelper.Verb.VOLUME_CREATE,
            this.placesMade(hostPath) + this.sudo + "mkdir -p " + HostShell.quote(PosixPaths.parentOf(hostPath))
                + " && { " + isSubvolume(quoted)
                + " || " + this.sudo + "btrfs subvolume create " + quoted + "; }", hostPath), hostPath);
    }

    /** @return what makes the places folder of a pool's drive, root's alone, before a folder in it; empty elsewhere */
    private @NonNull String placesMade(@NonNull String hostPath) {
        int at = hostPath.indexOf("/" + PrivilegedHelper.PLACES_FOLDER + "/");
        if (at < 0) {
            return "";
        }
        // Never with its parents: a drive that is away has an immutable mount point, where this fails.
        String places = HostShell.quote(hostPath.substring(0, at + 1) + PrivilegedHelper.PLACES_FOLDER);
        return "{ [ -d " + places + " ] || " + this.sudo + "mkdir -m 0700 " + places + "; } && ";
    }

    /**
     * AIDEV-NOTE: the limit is given to the subvolume's quota group by its id on the volume root, never by the
     * subvolume's path: btrfs opens a transaction charged to the subvolume a path names, so on a folder over its limit
     * every change of it failed with "Disk quota exceeded", raising and removing it included (R10 N2). The id form
     * works on such a folder. The helper's {@code volume-quota} verb runs the same commands.
     */
    @Override
    public void setQuota(@NonNull String hostPath, @Nullable Long bytes) {
        if (bytes != null && bytes > 0) {
            requireCounted(hostPath);
        }
        writeLimit(hostPath, bytes);
    }

    /** Writes the limit, accounting switched on first where it is off; a null or non-positive limit takes it away. */
    private void writeLimit(@NonNull String hostPath, @Nullable Long bytes) {
        String quoted = HostShell.quote(hostPath);
        String root = HostShell.quote(mountpointOf(hostPath));
        String limit = bytes == null || bytes <= 0 ? "none" : String.valueOf(bytes);
        run(privileged(PrivilegedHelper.Verb.VOLUME_QUOTA,
            this.sudo + "btrfs quota enable " + root + " >/dev/null 2>&1;"
                + " " + this.sudo + "btrfs subvolume show " + quoted + " >/dev/null"
                + " && qgroup=$(" + this.sudo + "btrfs inspect-internal rootid " + quoted + ")"
                + " && " + this.sudo + "btrfs qgroup limit " + limit + " \"0/$qgroup\" " + root, hostPath, limit),
            "volume_quota_failed", hostPath);
    }

    /**
     * Makes sure a size limit about to be given will hold, BEFORE it is written: the kernel's own flag, read off sysfs
     * without root in one round, and only where that does not say counted the state through the helper; a root whose
     * accounting is off is switched on first, which counts what it holds. One that is not counted is counted again by
     * Hohenheim in the background ({@link #countAgain}), waited for {@link #RECOUNT_WAIT} at most and read again: the
     * limit is written once it reads counted, else refused.
     *
     * AIDEV-NOTE: a filesystem whose state can be read neither off sysfs nor through its helper (one older than
     * {@link PrivilegedHelper#QUOTA_AREAS_SINCE}) gets its limit as before that helper, logged: refusing there would
     * stop every existing server's limits, and its check says it is not known whether they hold
     * (VolumeBackends.Counted.NOT_KNOWN). One whose flag says inconsistent and whose helper cannot count it is refused
     * in the helper's words, nothing started.
     *
     * AIDEV-NOTE: the wait is one rule for every caller (a deploy, a restore, a move, an operator): a recount on these
     * machines ends within a second, so a deploy that met a filesystem counting again goes on as before the refusal
     * existed (ruling of 2026-12-20); only one that does not end within the wait is refused.
     *
     * @throws Violations {@code volume_quota_uncounted}, naming why and what the filesystem said, before the limit was
     *                    written
     */
    private void requireCounted(@NonNull String hostPath) {
        requireCounted(hostPath, true);
    }

    /** @param waits whether a filesystem not counted is counted again and waited for once before it is refused */
    private void requireCounted(@NonNull String hostPath, boolean waits) {
        String root = mountpointOf(hostPath);
        Boolean flagged = inconsistent(root);
        if (Boolean.FALSE.equals(flagged)) {
            return;
        }
        QuotaCount count = count(root);
        QuotaCount.Asked asked = count.ask();
        if (asked.state() != null && "off".equals(asked.state().consistent())) {
            writeLimit(hostPath, null);
            asked = count.ask();
        }
        QuotaCount.State state = asked.state();
        if (state == null) {
            if (flagged == null) {
                Blast.log("VOLUMES: whether", root, "keeps its size limits is not known -", asked.said(),
                    "- the limit of", hostPath, "is given as before");
                return;
            }
            String cause = switch (asked.cannot() == null ? QuotaCount.Cause.COUNT : asked.cannot()) {
                case HELPER_MISSING -> "helper_missing";
                case HELPER_OLDER -> "helper_older";
                case COUNT, NO_LANE -> "unread";
            };
            throw uncounted(hostPath, cause, asked.said());
        }
        switch (standingOf(state, flagged)) {
            case COUNTED -> {
                // Counted: the limit is written.
            }
            case COUNTING, INCONSISTENT -> {
                if (!waits) {
                    throw uncounted(hostPath, UNFINISHED.contains(key(root)) ? "unfinished" : "counting",
                        state.said());
                }
                if (!awaited(recount(root), root)) {
                    throw uncounted(hostPath, "counting", state.said());
                }
                requireCounted(hostPath, false);
            }
            case OFF -> throw uncounted(hostPath, "off", state.said());
            case UNKNOWN -> Blast.log("VOLUMES: whether", root, "keeps its size limits is not known -", state.said(),
                "- the limit of", hostPath, "is given as before");
        }
    }

    /** @return where the count stands, one the helper could not judge taken as inconsistent where the kernel says so */
    private static QuotaCount.@NonNull Standing standingOf(QuotaCount.@NonNull State state, @Nullable Boolean flagged) {
        QuotaCount.Standing standing = state.standing();
        return standing == QuotaCount.Standing.UNKNOWN && Boolean.TRUE.equals(flagged)
            ? QuotaCount.Standing.INCONSISTENT : standing;
    }

    /**
     * The areas whose count Hohenheim started again and that did not end counted within {@link #VOLUME_BUDGET}, by
     * machine and root ({@link #key}), until a later count ends counted: what a refusal there says.
     */
    private static final Set<String> UNFINISHED = ConcurrentHashMap.newKeySet();

    /**
     * Asked after a delete, by a refusal that says the area is not counted and by every sweep (StorageAreas#countAgain):
     * one job per filesystem at a time with the pool's counts ({@link QuotaCount#afterDelete}); a count is started only
     * where the area reads inconsistent and none runs, never where it reads counted, off or unknown.
     *
     * AIDEV-NOTE: every round waits first until what a delete left is cleaned, as the pool's does: a request folds
     * into the round of the one before it, so a sweep's request may stand in for a delete's.
     */
    @Override
    public void countAgain(@NonNull String root) {
        recount(root);
    }

    /** @return completed once the round that ran this request ended ({@link QuotaCount#afterDelete}) */
    private @NonNull CompletableFuture<Void> recount(@NonNull String root) {
        String machine = this.shell.machine();
        return QuotaCount.afterDelete(machine, this.shell, root, () -> QuotaCount.machineRecorded(machine),
            () -> countAgainNow(root));
    }

    /** The longest a limit given waits for the recount it asked before it reads the filesystem again. */
    static final Duration RECOUNT_WAIT = Duration.ofSeconds(30);

    /** @return false only where the wait was interrupted; a recount still running at the bound is read as it stands */
    private static boolean awaited(@NonNull CompletableFuture<Void> recount, @NonNull String root) {
        try {
            recount.get(RECOUNT_WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException late) {
            Blast.log("VOLUMES: the count of", root, "still runs after", RECOUNT_WAIT, "- it is read as it stands");
        } catch (ExecutionException failed) {
            Blast.log("VOLUMES: the count of", root, "failed -", failed.getMessage());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
        return true;
    }

    /**
     * One round of {@link #countAgain}: the cleaning awaited, the filesystem asked, counted again where it is not. A
     * count that cannot run is logged; one that did not end counted is remembered for the refusal's words, and the next
     * sweep asks again.
     */
    private void countAgainNow(@NonNull String root) {
        QuotaCount count = count(root);
        String unsynced = count.sync();
        if (unsynced != null) {
            Blast.log("VOLUMES: what was deleted on", root, "was not waited for -", unsynced);
        }
        String key = key(root);
        Boolean flagged = inconsistent(root);
        if (Boolean.FALSE.equals(flagged)) {
            UNFINISHED.remove(key);
            return;
        }
        QuotaCount.Asked asked = count.ask();
        QuotaCount.Standing standing = asked.state() == null ? QuotaCount.Standing.UNKNOWN
            : standingOf(asked.state(), flagged);
        switch (standing) {
            case COUNTED -> {
                UNFINISHED.remove(key);
                return;
            }
            case OFF, UNKNOWN -> {
                // Unknown stays unknown: nothing is started and nothing is claimed of it, counted or not.
                return;
            }
            case COUNTING, INCONSISTENT -> Blast.log("VOLUMES:", root, "is not counted (", asked.said(),
                "): Hohenheim counts it again");
        }
        try {
            QuotaCount.State settled = count.settle(asked, false);
            UNFINISHED.remove(key);
            Blast.log("VOLUMES:", root, "is counted again:", settled.said());
        } catch (QuotaCount.Uncounted failed) {
            if (failed.reason() == QuotaCount.Cause.COUNT) {
                UNFINISHED.add(key);
            }
            Blast.log("VOLUMES:", root, "is not counted yet -", failed.getMessage());
        } catch (InterruptedIOException interrupted) {
            Thread.currentThread().interrupt();
            Blast.log("VOLUMES: the count of", root, "was interrupted");
        }
    }

    /** @return the key of the area's {@code root} on this machine in {@link #UNFINISHED} */
    private @NonNull String key(@NonNull String root) {
        return this.shell.machine() + "\t" + root;
    }

    /** @return whether the kernel says the filesystem's count is inconsistent, null where its flag cannot be read */
    private @Nullable Boolean inconsistent(@NonNull String root) {
        return QuotaCount.filesystem(this.shell, root).inconsistent();
    }

    private @NonNull QuotaCount count(@NonNull String root) {
        return new QuotaCount(this.shell, root, PrivilegedHelper.QUOTA_AREAS_SINCE, VOLUME_BUDGET,
            () -> Blast.log("VOLUMES: counting", root, "again: no size limit there holds until it ends"),
            () -> Blast.log("VOLUMES: still counting", root));
    }

    /** The longest one background count waits for its filesystem before the next request or sweep asks again. */
    static final Duration VOLUME_BUDGET = Duration.ofMinutes(2);

    /** @param cause why, as {@code volume_quota_uncounted} words it */
    private @NonNull Violations uncounted(@NonNull String hostPath, @NonNull String cause, @NonNull String said) {
        return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_quota_uncounted")
            .withArg("path", hostPath).withArg("backend", backend().label()).withArg("said", said)
            .withArg("cause", cause).withArg("minutes", VOLUME_BUDGET.toMinutes()));
    }

    /**
     * AIDEV-NOTE: the no-copy-on-write attribute ({@code chattr +C}) on the subvolume's own directory, which every
     * file made in it inherits. The mark is read first: a directory that carries it is left as it is, an empty one is
     * marked, and one that holds files without it is refused, since btrfs leaves files already there copy-on-write. A
     * snapshot still works: each block is copied once, the first time it changes after one.
     */
    @Override
    public void overwriteInPlace(@NonNull String hostPath) {
        String quoted = HostShell.quote(hostPath);
        run(privileged(PrivilegedHelper.Verb.VOLUME_IN_PLACE,
            "if " + this.sudo + "lsattr -d " + quoted + " | cut -d' ' -f1 | grep -q C; then :; elif [ -n \"$("
                + this.sudo + "ls -A " + quoted + ")\" ]; then echo " + HostShell.quote(hostPath
                + " already holds files") + " >&2; false; else " + this.sudo + "chattr +C " + quoted + "; fi",
            hostPath), "volume_in_place_failed", hostPath);
    }

    @Override
    public long usage(@NonNull String hostPath) {
        HostShell.Result result = this.shell.run(privileged(PrivilegedHelper.Verb.VOLUME_USAGE,
            this.sudo + "btrfs qgroup show --raw -f " + HostShell.quote(hostPath), hostPath));
        if (!result.ok()) {
            Blast.log("VOLUMES: btrfs could not report usage of", hostPath, "-", result.text());
            return -1;
        }
        return referencedBytes(result.text());
    }

    /**
     * Measures the folder, its filesystem's accounting switched on first where it is off: the helper's quota verb
     * switches it on and gives the folder the limit it holds already, so nothing of its limit changes.
     *
     * AIDEV-NOTE: btrfs counts a filesystem's existing files by a rescan the kernel starts when accounting is switched
     * on; until it ends, qgroup show says its numbers may be wrong, which {@link #referencedBytes} reads as unknown, so
     * a folder measured during it is never judged on a partial count (R12 B2).
     */
    @Override
    public long measure(@NonNull String hostPath, @Nullable Long heldLimit) {
        long used = usage(hostPath);
        if (used >= 0) {
            return used;
        }
        try {
            writeLimit(hostPath, heldLimit);
        } catch (Violations unswitched) {
            // A host that refused to switch accounting on leaves the use unknown, said in words by the caller.
            Blast.log("VOLUMES: btrfs accounting could not be switched on for", hostPath, "-",
                unswitched.getMessage());
            return -1;
        }
        return usage(hostPath);
    }

    /**
     * Parse the referenced-bytes column out of {@code btrfs qgroup show --raw -f}.
     *
     * AIDEV-NOTE: package-visible so the unit test reads the SAME parser the host lane
     * does. The header lines vary between btrfs-progs releases, so the parser keys on the
     * first line whose first field looks like a qgroup id, never on a line number. A rescan still running, or
     * accounting the filesystem itself calls inconsistent, makes the count unknown: btrfs prints its numbers
     * anyway, short of what the folder holds.
     */
    static long referencedBytes(@NonNull String output) {
        String lower = output.toLowerCase(Locale.ROOT);
        if (lower.contains("rescan is running") || lower.contains("qgroup data inconsistent")) {
            return -1;
        }
        for (String line : output.split("\n")) {
            String[] fields = line.trim().split("\\s+");
            if (fields.length >= 2 && fields[0].matches("\\d+/\\d+")) {
                try {
                    return Long.parseLong(fields[1]);
                } catch (NumberFormatException notANumber) {
                    return -1;
                }
            }
        }
        return -1;
    }

    /** Reads the copy's quota group: its referenced and exclusive bytes, through the helper's read-only verb. */
    @Override
    public @Nullable CopyRoom copyRoom(@NonNull String copyPath) {
        HostShell.Result result = this.shell.run(privileged(PrivilegedHelper.Verb.VOLUME_COPY_USAGE,
            this.sudo + "btrfs qgroup show --raw -f " + HostShell.quote(copyPath), copyPath));
        if (!result.ok()) {
            Blast.log("VOLUMES: btrfs could not count copy", copyPath, "-", result.text());
            return null;
        }
        return copyRoomOf(result.text());
    }

    /**
     * Parses the referenced and exclusive columns out of {@code btrfs qgroup show --raw -f}, as
     * {@link #referencedBytes} reads the first; a count btrfs calls unsure is none.
     */
    static @Nullable CopyRoom copyRoomOf(@NonNull String output) {
        long referenced = referencedBytes(output);
        if (referenced < 0) {
            return null;
        }
        for (String line : output.split("\n")) {
            String[] fields = line.trim().split("\\s+");
            if (fields.length >= 3 && fields[0].matches("\\d+/\\d+")) {
                try {
                    return new CopyRoom(referenced, Long.parseLong(fields[2]));
                } catch (NumberFormatException notANumber) {
                    return null;
                }
            }
        }
        return null;
    }

    /** Through the helper alone, whose arm fails where a comparison broke off: half a comparison is no measure. */
    @Override
    public @Nullable List<Long> copiesApart(@NonNull List<String> copyPaths) {
        HostShell.Result result = this.shell.run(PrivilegedHelper.throughHelper(this.shell,
            PrivilegedHelper.Verb.VOLUME_COPIES_APART, copyPaths.toArray(new String[0])), COMPARE_SECONDS);
        List<Long> apart = result.ok() ? apartOf(result.text(), copyPaths.size() - 1) : null;
        if (apart == null) {
            Blast.log("VOLUMES: btrfs could not compare copies", copyPaths, "-", result.text());
        }
        return apart;
    }

    /** @return the bytes a comparison printed, null unless it printed exactly {@code count} numbers, one a line */
    static @Nullable List<Long> apartOf(@NonNull String output, int count) {
        List<Long> apart = new ArrayList<>();
        for (String line : output.strip().split("\n")) {
            if (!line.strip().matches("\\d{1,18}")) {
                return null;
            }
            apart.add(Long.valueOf(line.strip()));
        }
        return apart.size() == count ? apart : null;
    }

    @Override
    protected @NonNull String snapshotAt(@NonNull String hostPath, @NonNull String target) {
        run(privileged(PrivilegedHelper.Verb.VOLUME_SNAPSHOT,
            this.sudo + "mkdir -p " + HostShell.quote(PosixPaths.parentOf(target))
                + " && " + this.sudo + "btrfs subvolume snapshot -r " + HostShell.quote(hostPath) + " "
                + HostShell.quote(target), hostPath, target),
            "volume_snapshot_failed", hostPath);
        return target;
    }

    @Override
    public void revert(@NonNull String hostPath, @NonNull String snapshotPath) {
        String volume = HostShell.quote(hostPath);
        String snapshot = HostShell.quote(snapshotPath);
        run(privileged(PrivilegedHelper.Verb.VOLUME_REVERT,
            "{ " + isSubvolume(snapshot) + " || { echo "
                + HostShell.quote(snapshotPath + " is gone") + " >&2; false; }; } && { if "
                + isSubvolume(volume) + "; then " + this.sudo + "btrfs subvolume delete "
                + volume + "; else " + this.sudo + "rm -rf " + volume + "; fi; } && " + this.sudo
                + "btrfs subvolume snapshot " + snapshot + " " + volume, hostPath, snapshotPath),
            "volume_revert_failed", hostPath);
    }

    /**
     * Destroys a snapshot, then its instance's folder of the snapshot tree once that holds nothing: a backup's
     * snapshot is its folder's only content, so its delete otherwise left an empty {@code .snapshots/<id>} behind.
     */
    @Override
    public void deleteSnapshot(@NonNull String snapshotPath) {
        deleteSubvolume(snapshotPath);
        pruneMirrorOf(snapshotPath);
    }

    /** Answers once the subvolume is deleted; the count after it runs in the background ({@link #countAgain}). */
    @Override
    public void destroy(@NonNull String hostPath) {
        deleteSubvolume(hostPath);
        countAgain(mountpointOf(hostPath));
    }

    /**
     * Deletes the subvolume, or the plain folder an older backend left.
     *
     * AIDEV-NOTE: a read-only copy is made writable first: its owner may delete only a writable subvolume (measured on
     * archdev 2026-12-16: "Read-only file system" until then), which the legacy commands run as on a server without
     * sudo; root deletes either, so the flip changes nothing there. A delete that fails after the flip makes the copy
     * read-only again, so a failure leaves it as it was unless that flip fails too (the delete's failure is reported
     * either way); a subvolume whose flag could not be read is not flipped.
     */
    private void deleteSubvolume(@NonNull String hostPath) {
        String quoted = HostShell.quote(hostPath);
        String delete = this.sudo + "btrfs subvolume delete " + quoted;
        run(privileged(PrivilegedHelper.Verb.VOLUME_DESTROY,
            "if " + isSubvolume(quoted) + "; then"
                + " if [ \"$(" + this.sudo + "btrfs property get -ts " + quoted + " ro)\" = ro=true ]; then "
                + this.sudo + "btrfs property set -ts " + quoted + " ro false && { " + delete
                + " || { hohenheim_d=$?; " + this.sudo + "btrfs property set -ts " + quoted + " ro true;"
                + " (exit $hohenheim_d); }; }; else " + delete + "; fi; else " + this.sudo + "rm -rf " + quoted
                + "; fi",
            hostPath),
            "volume_destroy_failed", hostPath);
    }

    /**
     * The shell test that a path is a subvolume: its inode is 256, the number btrfs gives every subvolume's root.
     *
     * AIDEV-NOTE: never {@code btrfs subvolume show}, which needs root ("Could not search B-tree: Operation not
     * permitted", measured on archdev 2026-12-16): the legacy commands a server without sudo runs as itself took every
     * subvolume for a plain folder, recreating one that existed and removing a read-only copy with rm.
     */
    private static @NonNull String isSubvolume(@NonNull String quoted) {
        return "[ \"$(stat -c %i " + quoted + " 2>/dev/null)\" = 256 ]";
    }

    /** A copy btrfs makes is a read-only subvolume: a plain folder of the same name is no copy of Hohenheim's. */
    @Override
    protected @NonNull String copyMadeTest(@NonNull String quoted) {
        return isSubvolume(quoted);
    }

    @Override
    public void pruneOwner(@NonNull String ownerPath) {
        pruneTree(ownerPath);
    }

    /** The btrfs filesystem a path lives on; the whole area root is one filesystem. */
    private static @NonNull String mountpointOf(@NonNull String hostPath) {
        return rootOf(hostPath);
    }

}
