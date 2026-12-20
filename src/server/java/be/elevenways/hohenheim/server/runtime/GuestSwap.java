package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * How the swap of an in-place restore writes a filled stand-in's images into its STOPPED machine
 * ({@link NativeSnapshotSupport#replaceFromStandIn}), decided once before anything stops; the room the restore needs
 * and the swap itself both read it.
 *
 * AIDEV-NOTE: measured on Daystrom 2026-12-19 (Incus 7.3, btrfs, kernel 7.1): {@code cp --reflink=always} of a
 * 10 GiB root.img from one stopped VM's folder into another's took 0.11 s and left the pool's free bytes as they
 * were; the target booted with the copied disk, kept its MAC, uuid and snapshots, and a snapshot taken before the
 * clone restored its old disk. Every VM folder and its files carry the NOCOW flag ({@code C}); btrfs refuses to clone
 * between files whose flag differs (EINVAL), so the helper gives each part the flag of the file it clones.
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
public final class GuestSwap {

    /** The way a swap takes; each says how many more copies of the restore it writes beside the stand-in's. */
    public enum Way {

        /** Each image the backup carries cloned from the stand-in into the guest's folder: no data written again. */
        REFLINK("reflink", 0),

        /**
         * A system container's folder on btrfs, one subvolume, exchanged with a snapshot of the stand-in's carrying the
         * container's own backup.yaml, credentials and qgroup limits ({@link #subvolume}): no data written again, and
         * every file the stand-in holds comes in, never one skipped by a size and time check.
         */
        SUBVOLUME("subvolume", 0),

        /**
         * Incus refreshes the guest from the stand-in: a machine's every image written once more beside the way back's,
         * a system container's every file whose size or modification time differs ({@link #refreshBytes}).
         *
         * AIDEV-NOTE: a container's refresh is rsync without --checksum (measured, Incus 7.3): a file whose content
         * differs from the stand-in's at equal size and modification time keeps the guest's content. Incus offers no
         * switch for it, so a container that swaps this way is told so in its run's lines.
         */
        REFRESH("refresh", 1);

        private final @NonNull String word;
        private final int copies;

        Way(@NonNull String word, int copies) {
            this.word = word;
            this.copies = copies;
        }

        /** @return the word the helper's probe says it in */
        public @NonNull String word() {
            return this.word;
        }

        /** @return the copies of what the restore writes that the swap writes once more */
        public int copies() {
            return this.copies;
        }
    }

    /** What the helper's arm prints before its answer. */
    public static final String SAID = "swap ";

    /** What a file cloned beside its destination adds to its name until it is renamed over it. */
    public static final String PART = ".hohenheim-part";
    /** What the helper's measure says, after {@link #SAID}, before the bytes a container's refresh writes. */
    public static final String WRITTEN = "written";
    /** What the helper's drop says, after {@link #SAID}, once no subvolume is left aside. */
    public static final String DROPPED = "dropped";
    /** What the helper's probe and measure say, after {@link #SAID}, before a container's room figures (since 73). */
    public static final String ROOM = "room";
    /** What the helper's back says, after {@link #SAID}, once it exchanged the container's old subvolume back. */
    public static final String RETURNED = "returned";
    /** What the helper's back says, after {@link #SAID}, where the container already holds its old subvolume. */
    public static final String HELD = "held";

    /**
     * What a system container needs free above its root's referenced bytes, within its root size limit, to start.
     *
     * AIDEV-NOTE: measured on Daystrom 2026-12-20 (Incus 7.3, btrfs): a container whose subvolume references exactly
     * its referenced limit does not start (Incus cannot make its credentials folder); 1 MiB above it starts and writes.
     * One OVER its limit cannot even be given a higher one by Incus (btrfs charges the change to the subvolume: EDQUOT),
     * so it stays stopped until its limit is lifted by hand: a swap past the limit is refused, never tried.
     */
    public static final long START_ROOM = 1L << 20;

    /** The helper version whose probe and measure say a container's {@link #ROOM}. */
    public static final int ROOM_SINCE = 73;

    /** The helper version whose guest-swap puts a container back on its old subvolume ({@link #back}). */
    public static final int BACK_SINCE = 74;


    /** The helper's exit when a reflink or subvolume swap failed before its first rename: the guest as it was. */
    public static final int UNTOUCHED_EXIT = 5;

    /** How long the helper may take: a few clones, which write no data, and two daemon reads. */
    private static final long HELPER_SECONDS = 120;

    private GuestSwap() {
    }

    /**
     * One data disk of the machine as its daemon declares it, beside the one the archive carries for its device.
     *
     * @param pool  the pool its volume lies in
     * @param named whether its volume has the name the stand-in's is derived from (IncusInstanceRuntime#volumeNameOf)
     * @param bytes its declared size, null where it declares none
     */
    public record HeldDisk(@NonNull String pool, boolean named, @Nullable Long bytes) {
    }

    /**
     * Judges what a swap by reflink needs of the machine itself before its helper is asked: its root pool keeps it as
     * a folder, its root disk is the archive's size, and each data disk the archive carries is attached under the
     * name and on the pool its stand-in's will have (so both lie on one pool), of the archive's size.
     *
     * @param keepsFolders whether the machine's root pool keeps it as a folder
     * @param root         the machine's root disk size as its daemon declares it, null for none
     * @param rootBytes    the archive's root disk size
     * @param disksGb      the archive's data disks by device, each in GiB
     * @param attached     the machine's data disks by device
     * @param standInPool  the pool the stand-in's data disks are made in
     * @return why the swap is a refresh, null when the helper's probe decides it
     */
    public static @Nullable String refreshWhy(boolean keepsFolders, @Nullable Long root, long rootBytes,
                                              @NonNull Map<String, Integer> disksGb,
                                              @NonNull Map<String, HeldDisk> attached, @NonNull String standInPool) {
        if (!keepsFolders) {
            return "its pool keeps no folder";
        }
        if (root == null) {
            return "its root disk's size is not known";
        }
        if (root != rootBytes) {
            return "its root disk is not the archive's size";
        }
        for (Map.Entry<String, Integer> held : disksGb.entrySet()) {
            HeldDisk disk = attached.get(held.getKey());
            if (disk == null || !disk.named() || !disk.pool().equals(standInPool)) {
                return "data disk " + held.getKey() + " lies elsewhere than its stand-in's";
            }
            if (disk.bytes() == null) {
                return "data disk " + held.getKey() + "'s size is not known";
            }
            if (disk.bytes() != ((long) held.getValue() << 30)) {
                return "data disk " + held.getKey() + " is not the archive's size";
            }
        }
        return null;
    }

    /** The guest's pool, asked where its helper said root figures it could not read. */
    @FunctionalInterface
    public interface PoolCount {

        /**
         * @return whether the pool says its count is not kept (inconsistent, or a count runs), so it was asked to be
         *         counted again ({@link IncusRootDiskCount#countsAgain}); false where it says otherwise or nothing
         */
        boolean countsAgain();
    }

    /** One disk's size as its daemon is asked for it. */
    @FunctionalInterface
    public interface SizeRead {

        /** @return the size in bytes, null where it declares none */
        @Nullable Long read() throws IOException;
    }

    /**
     * Reads one disk's size for {@link #refreshWhy}, a read its daemon does not answer taken as unknown.
     *
     * AIDEV-NOTE: an unknown size is neither a reflink nor a refusal: it makes the swap a refresh, decided before
     * anything stops. The refresh needs no disk's declared size (its room is measured from the filled stand-in,
     * InstanceBackups.requireSwapRoom), so refusing the restore here would only cost the operator the proven way.
     *
     * @param guest the guest's handle in the log line
     * @param disk  the disk's name in the log line
     * @param read  the daemon's answer
     * @return the size, null where it declares none or was not read
     */
    public static @Nullable Long sizeOf(@NonNull String guest, @NonNull String disk, @NonNull SizeRead read) {
        try {
            return read.read();
        } catch (IOException unread) {
            Blast.log("GUEST SWAP: guest", guest, "has no known size of its", disk, "-", unread.getMessage());
            return null;
        }
    }

    /**
     * Asks the server's helper whether every pool the swap writes into clones a file without writing its data, and
     * whether it takes every state file the archive names, as its reflink will be asked them (once the stand-in
     * stands, also whether the stand-in's files are the ones its reflink clones). An older helper, or one that does
     * not answer, leaves the swap a refresh: never an unknown taken as a clone.
     *
     * AIDEV-NOTE: a helper older than 67 refuses any state file named to its probe (exit 77), so it answers a machine
     * that ran as a refresh; it answers a reflink only for a machine without state files, where no name is judged.
     * For a system container (no disks, no state files) a helper since 72 answers a subvolume swap; an older one
     * finds no machine's folder and answers a refresh.
     *
     * @param offered    the way the guest's kind swaps by when its helper agrees: a machine's reflink, a container's
     *                   subvolume; any other answer is a refresh
     * @param diskPools  each data disk's pool by device, beside the guest's root pool
     * @param stateFiles the state files the machine's archive names (NativeSnapshotSupport.GuestFacts#stateFiles)
     * @param sized      whether Incus declares a root size for a container ({@code size} of its expanded root device)
     * @param poolCount  the guest's pool, asked where the helper said root figures it could not read
     */
    static @NonNull Way probe(@Nullable String serverName, @NonNull String guest, @NonNull String pool,
                              @NonNull Map<String, String> diskPools, @NonNull Collection<String> stateFiles,
                              @NonNull Way offered, boolean sized, @NonNull PoolCount poolCount) {
        List<String> arguments = arguments("probe", guest, pool, diskPools, stateFiles);
        HostShell.Result result;
        try {
            result = helper(serverName, arguments);
        } catch (IOException | RuntimeException unasked) {
            Blast.log("GUEST SWAP: guest", guest, "swaps by refresh, its helper was not asked -", unasked.getMessage());
            return Way.REFRESH;
        }
        return probed(guest, result.ok(), result.text(), offered, sized, poolCount);
    }

    /**
     * The way a probe's answer leaves the swap ({@link #answered}), a container's subvolume swap judged against its root
     * size limit by the room its helper says (since {@link #ROOM_SINCE}): the limit read before the stand-in stands,
     * and once it stands its referenced bytes and {@link #START_ROOM} within the limit. A probe that answers a refresh
     * leaves the judgement to the refresh's measure ({@link #measured}), which judges what the refresh writes.
     *
     * @param text  the helper's whole answer
     * @param sized whether Incus declares a root size for the container ({@code size} of its expanded root device)
     * @param pool  the guest's pool, asked where the helper said root figures it could not read
     * @throws Violations {@code guest_swap_over_root_size} or {@code guest_swap_root_size_unknown}, before anything
     *                    stops
     */
    public static @NonNull Way probed(@NonNull String guest, boolean ok, @NonNull String text, @NonNull Way offered,
                                      boolean sized, @NonNull PoolCount pool) {
        Way way = answered(guest, ok, PrivilegedHelper.saidBy(text), offered);
        if (way == Way.SUBVOLUME) {
            Room room = Room.of(text);
            requireRoom(guest, room, room != null && room.standing() ? room.standIn() : null,
                room == null || room.standing(), text, sized, pool);
        }
        return way;
    }

    /**
     * @param ok      whether the probe ended well
     * @param said    its last line, a refusal's reason without its prefix
     * @param offered the way the guest's kind swaps by when its helper agrees
     * @return the way a probe's answer leaves the swap: {@code offered} only for the helper's own word for it,
     *         anything else (a pool that does not clone, a name refused, its reason logged) a refresh
     */
    public static @NonNull Way answered(@NonNull String guest, boolean ok, @NonNull String said, @NonNull Way offered) {
        if (ok && offered != Way.REFRESH && said.equals(SAID + offered.word())) {
            return offered;
        }
        Blast.log("GUEST SWAP: guest", guest, "swaps by refresh -", said);
        return Way.REFRESH;
    }

    /**
     * Clones the stopped stand-in's image, each data disk's and each state file named into the stopped guest by the
     * server's helper: each beside its destination first, its length checked, then all renamed over theirs.
     *
     * @param stateFiles the state files the machine's archive names (NativeSnapshotSupport.GuestFacts#stateFiles)
     * @throws IOException naming what the helper said; {@link #UNTOUCHED_EXIT} says the guest is as it was
     */
    static void reflink(@Nullable String serverName, @NonNull String guest, @NonNull String pool,
                        @NonNull Map<String, String> diskPools, @NonNull Collection<String> stateFiles)
            throws IOException {
        HostShell.Result result = helper(serverName, arguments("reflink", guest, pool, diskPools, stateFiles));
        if (!result.ok()) {
            throw new IOException("The swap of " + guest + " by reflink failed (exit " + result.exitCode()
                + (result.exitCode() == UNTOUCHED_EXIT ? ", nothing of it replaced" : "") + "): "
                + PrivilegedHelper.saidBy(result.text()));
        }
        Blast.log("GUEST SWAP: guest", guest, "-", PrivilegedHelper.saidBy(result.text()));
    }

    /**
     * Exchanges the stopped system container's subvolume with a snapshot of its stopped stand-in's by the server's
     * helper, the container's backup.yaml, credentials and qgroup limits carried into it; its old subvolume is left
     * aside under its folder's name and {@link #PART} until {@link #drop}.
     *
     * @throws IOException naming what the helper said; {@link #UNTOUCHED_EXIT} says the container is as it was
     */
    static void subvolume(@Nullable String serverName, @NonNull String guest, @NonNull String pool)
            throws IOException {
        HostShell.Result result = helper(serverName, List.of(Way.SUBVOLUME.word(), guest, pool));
        if (!result.ok() || !PrivilegedHelper.saidBy(result.text()).equals(SAID + Way.SUBVOLUME.word())) {
            throw new IOException("The swap of " + guest + " by its subvolume failed (exit " + result.exitCode()
                + (result.exitCode() == UNTOUCHED_EXIT ? ", nothing of it replaced" : "") + "): "
                + PrivilegedHelper.saidBy(result.text()));
        }
        Blast.log("GUEST SWAP: guest", guest, "-", PrivilegedHelper.saidBy(result.text()));
    }

    /**
     * Removes the old subvolume a {@link #subvolume} swap left aside of the container, by the server's helper; none
     * standing is nothing to do.
     *
     * @throws IOException naming what the helper said: the subvolume may still stand
     */
    static void drop(@Nullable String serverName, @NonNull String guest, @NonNull String pool) throws IOException {
        HostShell.Result result = helper(serverName, List.of("drop", guest, pool));
        if (!result.ok() || !PrivilegedHelper.saidBy(result.text()).equals(SAID + DROPPED)) {
            throw new IOException("The subvolume " + guest + PART + " left aside by its swap was not removed (exit "
                + result.exitCode() + "): " + PrivilegedHelper.saidBy(result.text()));
        }
    }

    /**
     * Puts the stopped system container back on the subvolume its way back was taken of, by the server's helper: the
     * old one a {@link #subvolume} swap left aside exchanged back, or kept where no exchange was made; never Incus's
     * restore of the way back.
     *
     * AIDEV-NOTE: measured on Daystrom 2026-12-20 (kernel 7.1.5, Incus 7.3): Incus's restore makes the container a
     * snapshot of its way back, and the way back and the old subvolume (itself born a snapshot, a snapshot of it
     * standing) then dropped marked the pool's qgroups inconsistent, so no root size was read after (run 340).
     *
     * @return false where the helper is older than {@link #BACK_SINCE} (refused in its words, nothing run): the caller
     *         restores the way back as before
     * @throws IOException naming what the helper said: nothing was exchanged
     */
    static boolean back(@Nullable String serverName, @NonNull String guest, @NonNull String pool,
                        @NonNull String wayBack) throws IOException {
        HostShell.Result result = helper(serverName, BACK_SINCE, List.of("back", guest, pool, wayBack));
        String said = PrivilegedHelper.saidBy(result.text());
        if (!result.ok() && result.text().contains(PrivilegedHelper.TOO_OLD)) {
            Blast.log("GUEST SWAP: guest", guest, "falls back to Incus's restore of its way back, its helper is"
                + " older than", BACK_SINCE);
            return false;
        }
        if (!result.ok() || !(said.equals(SAID + RETURNED) || said.equals(SAID + HELD))) {
            throw new IOException("The container " + guest + " was not put back on its old subvolume (exit "
                + result.exitCode() + "): " + said);
        }
        Blast.log("GUEST SWAP: guest", guest, "-", said);
        return true;
    }

    /**
     * Measures, by the server's helper, what Incus's refresh of a system container from its filled stand-in on
     * {@code pool} writes: the bytes of every file rsync's dry run, with the flags the refresh gives it, would write.
     *
     * AIDEV-NOTE: measured on Daystrom 2026-12-19 (Incus 7.3, btrfs): the refresh is {@code rsync -a -HA --sparse
     * --devices --delete --numeric-ids --modify-window=-1 --xattrs}, which skips a file whose size and mtime match and
     * writes every other WHOLE as a new file (new inode); the pool grew by the dry run's "Total transferred file size"
     * and 0.1 to 1.6 % of metadata, within RestoreCapacity's headroom. What it replaces or deletes stays held by the
     * way back's snapshot, so nothing is freed until that goes. The guest still runs while this is measured: a file it
     * changes between the measure and its stop is not in the figure.
     *
     * @param poolCount the guest's pool, asked where the helper said root figures it could not read
     * @return the bytes, null where the helper did not measure them (an older helper, a pool not btrfs, a folder
     *         holding no root, its reason logged): an unknown is never taken as nothing written
     */
    static @Nullable Long refreshBytes(@Nullable String serverName, @NonNull String guest, @NonNull String pool,
                                       boolean btrfs, boolean sized, @NonNull PoolCount poolCount) {
        HostShell.Result result;
        try {
            result = helper(serverName, List.of("measure", guest, pool));
        } catch (IOException | RuntimeException unasked) {
            Blast.log("GUEST SWAP: the refresh of guest", guest, "was not measured -", unasked.getMessage());
            result = new HostShell.Result(-1, "");
        }
        return measured(guest, result.ok(), result.text(), btrfs, sized, poolCount);
    }

    /**
     * The bytes a measure names ({@link #written}), a container on a btrfs pool judged against its root size limit by
     * the room its helper says (since {@link #ROOM_SINCE}): what it holds now and what the refresh writes, an upper
     * bound since what the refresh replaces is freed only as it goes, with {@link #START_ROOM}, within the limit.
     *
     * @param text  the helper's whole answer
     * @param btrfs whether the container's pool is btrfs, the only one whose root size limit is judged
     * @param sized whether Incus declares a root size for the container ({@code size} of its expanded root device)
     * @param pool  the guest's pool, asked where the helper said root figures it could not read
     * @throws Violations {@code guest_swap_over_root_size} or {@code guest_swap_root_size_unknown}, before anything
     *                    stops
     */
    public static @Nullable Long measured(@NonNull String guest, boolean ok, @NonNull String text, boolean btrfs,
                                          boolean sized, @NonNull PoolCount pool) {
        Long bytes = written(guest, ok, PrivilegedHelper.saidBy(text));
        if (btrfs) {
            Room room = Room.of(text);
            requireRoom(guest, room, room == null || room.own() == null || bytes == null ? null
                : Math.addExact(room.own(), bytes), true, text, sized, pool);
        }
        return bytes;
    }

    /**
     * @param ok   whether the measure ended well
     * @param said its last line, a refusal's reason without its prefix
     * @return the bytes the helper's own words for a measure name, null for anything else (its reason logged)
     */
    public static @Nullable Long written(@NonNull String guest, boolean ok, @NonNull String said) {
        String prefix = SAID + WRITTEN + " ";
        String digits = said.startsWith(prefix) ? said.substring(prefix.length()) : "";
        if (ok && !digits.isEmpty() && digits.length() <= 18 && digits.chars().allMatch(c -> c >= '0' && c <= '9')) {
            return Long.parseLong(digits);
        }
        Blast.log("GUEST SWAP: the refresh of guest", guest, "was not measured -", said);
        return null;
    }

    /**
     * A container's root as its helper read it for a swap ({@link #ROOM}), each figure null where it was not read.
     *
     * @param standing whether the stand-in stood when it was read
     * @param standIn  the referenced bytes of the stand-in's subvolume
     * @param own      the referenced bytes of the container's own
     * @param limited  whether its pool keeps quotas, so the container may have a root size limit
     * @param limit    its referenced limit, null for none where {@code limited} is false
     */
    record Room(boolean standing, @Nullable Long standIn, @Nullable Long own, boolean limited, @Nullable Long limit) {

        /** @return the room the helper's answer says, null where it says none (a helper older than 73) */
        static @Nullable Room of(@NonNull String text) {
            String prefix = SAID + ROOM + " ";
            for (String line : text.split("\n")) {
                String[] figures = line.trim().startsWith(prefix)
                    ? line.trim().substring(prefix.length()).split(" ") : new String[0];
                if (figures.length == 3) {
                    return new Room(!"-".equals(figures[0]), figure(figures[0]), figure(figures[1]),
                        !"none".equals(figures[2]), figure(figures[2]));
                }
            }
            return null;
        }

        private static @Nullable Long figure(@NonNull String word) {
            return !word.isEmpty() && word.length() <= 18 && word.chars().allMatch(c -> c >= '0' && c <= '9')
                ? Long.parseLong(word) : null;
        }
    }

    /**
     * Refuses a container's swap whose root would not fit its root size limit, or where that is not established.
     *
     * AIDEV-NOTE: an unknown is refused, not taken as fitting: past its limit a container neither starts nor can be
     * given a higher one by Incus (measured, START_ROOM), and a refresh would hit the same limit half way. Only a
     * helper that says no room (none installed, one before {@link #ROOM_SINCE}) leaves Incus's word: a container whose
     * expanded root device declares no size has no limit, so it goes ahead as before the room was read. Incus's own
     * figures never judge a declared size: its root {@code usage} is the subvolume's EXCLUSIVE bytes (measured on
     * Daystrom 2026-12-20: 315105280 against 325918720 referenced, the limit's measure), short by every extent the
     * container shares with its base image and its snapshots, so no fixed margin bounds it; and Incus offers no sync,
     * so a stand-in just filled may not be counted yet.
     *
     * @param room   the room the helper said, null for none
     * @param held   what the container's root would reference, null where not read
     * @param judged whether {@code held} is to be judged now: false while no stand-in stands, when only the limit is
     * @param text   the helper's whole answer, which says why it said no room
     * @param sized  whether Incus declares a root size for the container
     * @param pool   the guest's pool, asked where the helper said figures it could not read: one whose count is not
     *               kept is counted again, and the refusal says so
     */
    private static void requireRoom(@NonNull String guest, @Nullable Room room, @Nullable Long held, boolean judged,
                                    @NonNull String text, boolean sized, @NonNull PoolCount pool) {
        if (room != null && !room.limited()) {
            return;
        }
        if (room == null && !sized) {
            Blast.log("GUEST SWAP: guest", guest, "declares no root size, so no limit is judged; its helper said no"
                + " room -", PrivilegedHelper.saidBy(text));
            return;
        }
        Long limit = room == null ? null : room.limit();
        if (limit == null || judged && held == null) {
            String cause = room == null ? causeOf(text) : pool.countsAgain() ? COUNTING : UNREAD;
            Blast.log("GUEST SWAP: guest", guest, "is refused, its root size limit or what it would hold was not read"
                + " (" + cause + ") -", room == null ? "its helper said no room" : room);
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("guest_swap_root_size_unknown")
                .withArg("cause", cause).withArg("needed", ROOM_SINCE));
        }
        if (!judged) {
            return;
        }
        long needed = Math.addExact(Objects.requireNonNull(held), START_ROOM);
        Blast.log("GUEST SWAP: guest", guest, "would hold", held, "bytes, needs", needed, "within its limit of", limit);
        if (needed > limit) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("guest_swap_over_root_size")
                .withArg("held", held).withArg("needed", needed).withArg("limit", limit));
        }
    }

    /** The cause of {@code guest_swap_root_size_unknown} where the helper said figures it could not read. */
    private static final String UNREAD = "unread";

    /** The cause of {@code guest_swap_root_size_unknown} where they were not read as the pool is counted again. */
    private static final String COUNTING = "counting";

    /**
     * @param text the helper's whole answer, without its room
     * @return why it said no room, as {@code guest_swap_root_size_unknown} words it: no helper installed, one older
     *         than {@link #ROOM_SINCE} (it refused the verb, or answered in its own words without a room), else unread
     */
    static @NonNull String causeOf(@NonNull String text) {
        if (text.contains(PrivilegedHelper.MISSING)) {
            return "helper_missing";
        }
        for (String line : text.split("\n")) {
            if (line.contains(PrivilegedHelper.TOO_OLD) || line.trim().startsWith(SAID)) {
                return "helper_older";
            }
        }
        return UNREAD;
    }

    /** @return the helper's arguments, the same names for its probe as for its reflink */
    private static @NonNull List<String> arguments(@NonNull String mode, @NonNull String guest, @NonNull String pool,
                                                   @NonNull Map<String, String> diskPools,
                                                   @NonNull Collection<String> stateFiles) {
        List<String> arguments = new ArrayList<>(List.of(mode, guest, pool));
        diskPools.forEach((device, diskPool) -> arguments.add(device + "@" + diskPool));
        arguments.addAll(new LinkedHashSet<>(stateFiles));
        return arguments;
    }

    private static HostShell.@NonNull Result helper(@Nullable String serverName, @NonNull List<String> arguments)
            throws IOException {
        return helper(serverName, PrivilegedHelper.Verb.GUEST_SWAP.since(), arguments);
    }

    /** @param since the helper version the asked form of the verb needs; an older helper refuses in its words */
    private static HostShell.@NonNull Result helper(@Nullable String serverName, int since,
                                                    @NonNull List<String> arguments) throws IOException {
        Row server = serverName == null ? null : Models.get(HostModel.class).findByName(serverName);
        if (server == null) {
            throw new IOException("No server named '" + serverName + "' holds the daemon");
        }
        HostShell shell = HostShell.forHost(server);
        return shell.run(PrivilegedHelper.throughHelper(shell, since, PrivilegedHelper.Verb.GUEST_SWAP,
            arguments.toArray(String[]::new)), HELPER_SECONDS);
    }
}
