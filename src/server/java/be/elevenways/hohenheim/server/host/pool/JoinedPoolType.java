package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.DiskPoolJournalModel;
import be.elevenways.hohenheim.model.DiskPoolMemberModel;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.server.host.DriveTemperature;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.HostStorage;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.ProgramUse;
import be.elevenways.hohenheim.server.host.ProgramUses;
import be.elevenways.hohenheim.server.host.ServerProgram;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.StorageDevice;
import be.elevenways.hohenheim.server.host.StorageHealth;
import be.elevenways.hohenheim.server.host.StorageHealthSources;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.RemoteFolders;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The pool of drives as they are (design D1 2A, board FO184): Btrfs drives taken with the files they hold, nothing
 * erased and nothing copied, each mounted by its filesystem's UUID and joined by mergerfs at the pool's place, its top
 * folders moved (renamed, on each drive) into one shared folder named after the pool. It protects against nothing.
 *
 * AIDEV-NOTE: closed and open. A member away (at start or lost in use) closes the pool: the join is unmounted, its
 * mount point empty and immutable, so nothing lands on the system disk and no app takes the missing files for deleted
 * (its apps wait: DiskPools.placeAway); one alert names the drive. Back, the pool opens by itself and the apps refused
 * meanwhile start (RemoteFolders.startWaiting, the one wait of a folder whose place is away). "Open without it" is the
 * operator's own choice, confirmed by the drive's label (its serial when it has none): the member is left out, the
 * pool opens degraded, and once the drive is back it joins again LAST at runtime, so what apps saw meanwhile keeps
 * showing, and the paths now on two drives are counted.
 *
 * AIDEV-NOTE: nothing is walked at adoption (RULINGS): owners, groups and modes inside the top folders stay as they
 * are; the folder's own group is the lowest number of the shared window its top folders carry and the others are its
 * inner groups, which its writers run in too. What a top folder holds is not known without reading every file.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class JoinedPoolType implements DiskPoolType {

    public static final Identifier ID = HohenheimIds.id("joined");

    /** How long a drive that joined again is said beside the pool's health: a week, as a mended block is. */
    static final Duration BACK_SAID = DiskPools.DAMAGE_KEPT;

    /** The most loose files a preview names. */
    private static final int LOOSE_NAMED = 20;

    /**
     * How long one member may take to mount: the helper's JOIN_MOUNT_TIMEOUT, its mount unit's own limit. A 20 TB
     * Btrfs drive 98% full with the old free-space cache took 63 s (Gobelijn, 2026-12-16); an arm that mounts several
     * is given this for each, beside every arm's own time.
     */
    static final long MOUNT_SECONDS = 900;

    /** @return how long an arm that mounts {@code drives} members, one after another, may take */
    static long armSeconds(int drives) {
        return DiskPools.ARM_SECONDS + drives * MOUNT_SECONDS;
    }

    @Override
    public @NonNull Identifier id() {
        return ID;
    }

    @Override
    public int leastDrives() {
        return 1;
    }

    @Override
    public int mayFail() {
        return 0;
    }

    /** Its own arm as it answers now, each member's check in a unit of its own, and its units brought level. */
    @Override
    public int helperNeeded() {
        return Math.max(Math.max(PrivilegedHelper.Verb.POOL_JOIN.since(), PrivilegedHelper.MEMBER_CHECK_SINCE),
            PrivilegedHelper.JOIN_UNITS_SINCE);
    }

    @Override
    public boolean erasesDrives() {
        return false;
    }

    @Override
    public boolean hasPage() {
        return true;
    }

    @Override
    public @NonNull ProgramUse programs() {
        return ProgramUses.JOINED_POOLS;
    }

    @Override
    public @NonNull List<DiskPoolVerbs.Verb> verbs() {
        return List.of(DiskPoolVerbs.MAKE, DiskPoolVerbs.OPEN_WITHOUT, DiskPoolVerbs.TAKE_APART, DiskPoolVerbs.CHECK,
            DiskPoolVerbs.STOP_CHECK);
    }

    @Override
    public @NonNull List<DiskPoolSteps.Work> works() {
        return List.of(DiskPoolWorks.ADOPT, DiskPoolWorks.TAKE_APART);
    }

    @Override
    public DiskPoolSteps.@NonNull Work making() {
        return DiskPoolWorks.ADOPT;
    }

    // -- what the helper reads ------------------------------------------------------------------------------------

    /**
     * One top folder of a drive.
     *
     * @param mode its permission bits, octal as stat prints them
     */
    record Top(@NonNull String name, int uid, int gid, int mode) {

        /** @return who may write in it, as the board says it in a sentence: anyone, a group, its owner or root */
        @NonNull Microcopy writtenBy() {
            return DiskPools.words(this.writtenByKey()).withArg("group", String.valueOf(this.gid))
                .withArg("user", String.valueOf(this.uid));
        }

        /** @return who may write in it, as a cell of its own says it, its first word raised */
        @NonNull Microcopy writtenByAlone() {
            return DiskPools.words(this.writtenByKey() + "_alone").withArg("group", String.valueOf(this.gid))
                .withArg("user", String.valueOf(this.uid));
        }

        private @NonNull String writtenByKey() {
            if ((this.mode & 0002) != 0) {
                return "pool_join_by_anyone";
            }
            if ((this.mode & 0020) != 0) {
                return "pool_join_by_group";
            }
            return this.uid == 0 ? "pool_join_by_root" : "pool_join_by_user";
        }

        /** @return what a making confirmed against a reading compares of it */
        @NonNull String fingerprint() {
            return this.name + ":" + this.uid + ":" + this.gid + ":" + Integer.toOctalString(this.mode);
        }
    }

    /** One drive as pool-join read it: its filesystem, what it holds and what lies beside its top folders. */
    static final class Drive {
        final String serial;
        int partition;
        String type = "-";
        long size;
        String uuid;
        String label;
        long fsSize;
        long used;
        final Set<String> snapshots = new LinkedHashSet<>();
        final Set<String> subvolumes = new LinkedHashSet<>();
        final List<Top> tops = new ArrayList<>();
        /** The bytes under each top folder, as the read's walk summed them; empty from a look. */
        final Map<String, Long> topBytes = new LinkedHashMap<>();
        int loose;
        final List<String> looseNames = new ArrayList<>();

        Drive(@NonNull String serial) {
            this.serial = serial;
        }

        /**
         * @return what a making confirmed against a reading compares: its filesystem, label, subvolumes and top folders
         *         with their owners and modes; what it holds may change, its shape may not
         */
        @NonNull String fingerprint() {
            return String.join("|", String.valueOf(this.partition), this.type, String.valueOf(this.uuid),
                String.valueOf(this.label), String.join(",", this.snapshots), String.join(",", this.subvolumes),
                String.join(",", this.tops.stream().map(Top::fingerprint).toList()));
        }
    }

    /**
     * The paths with other content on exactly these drives: by drive, which copy it holds (drives of one class hold
     * the same copy).
     */
    record Overlap(long count, @NonNull Map<String, Integer> copies) {

        /** @return whether its paths differ among {@code drives}: two of them hold it, in two copies */
        boolean differsAmong(@NonNull Collection<String> drives) {
            Set<Integer> classes = new TreeSet<>();
            int on = 0;
            for (Map.Entry<String, Integer> copy : this.copies.entrySet()) {
                if (drives.contains(copy.getKey())) {
                    on++;
                    classes.add(copy.getValue());
                }
            }
            return on > 1 && classes.size() > 1;
        }
    }

    /**
     * The drives pool-join read, in the order asked, and the paths on two of them with other content.
     *
     * @param overlaps by the drives they lie on, the paths with other content on two of them; a read's alone
     * @param sized    whether its walk said the overlaps and the top folders' bytes: a read's, never a look's
     */
    record Reading(@NonNull List<Drive> drives, int conflicts, @NonNull List<Overlap> overlaps, boolean sized) {

        /** @return how many paths are on two of {@code drives} with other content, without walking again */
        long conflictsAmong(@NonNull Collection<String> drives) {
            if (!this.sized) {
                return this.conflicts;
            }
            long count = 0;
            for (Overlap overlap : this.overlaps) {
                if (overlap.differsAmong(drives)) {
                    count += overlap.count();
                }
            }
            return count;
        }

        /** @return the drive read of a serial, null for one not read */
        @Nullable Drive drive(@NonNull String serial) {
            for (Drive drive : this.drives) {
                if (drive.serial.equals(serial)) {
                    return drive;
                }
            }
            return null;
        }
    }

    /**
     * @return what pool-join's read or look printed, line by line ({@code @@drive}, {@code @@fs}, ...
     *         {@code @@conflicts}, {@code @@overlap}, {@code @@topsize})
     */
    static @NonNull Reading parseReading(@NonNull String text) {
        Map<String, Drive> drives = new LinkedHashMap<>();
        int conflicts = 0;
        List<Overlap> overlaps = new ArrayList<>();
        boolean sized = false;
        for (String line : text.split("\n")) {
            String[] word = line.trim().split(" ", 6);
            if (word.length < 2 || !word[0].startsWith("@@")) {
                continue;
            }
            if (word[0].equals("@@conflicts")) {
                conflicts = Integer.parseInt(word[1]);
                continue;
            }
            if (word[0].equals("@@overlap")) {
                sized = true;
                Map<String, Integer> copies = new LinkedHashMap<>();
                for (String copy : word[2].split(",")) {
                    int at = copy.lastIndexOf('=');
                    copies.put(copy.substring(0, at), Integer.parseInt(copy.substring(at + 1)));
                }
                overlaps.add(new Overlap(Long.parseLong(word[1]), copies));
                continue;
            }
            Drive drive = drives.computeIfAbsent(word[1], Drive::new);
            switch (word[0]) {
                case "@@drive" -> {
                    drive.partition = Integer.parseInt(word[2]);
                    drive.type = word[3];
                    drive.size = Long.parseLong(word[4]);
                }
                case "@@fs" -> {
                    drive.uuid = word[2];
                    drive.label = rest(word, 3);
                }
                case "@@space" -> {
                    drive.fsSize = Long.parseLong(word[2]);
                    drive.used = Long.parseLong(word[3]);
                }
                case "@@subvolume" -> (word[2].equals("snapshot") ? drive.snapshots : drive.subvolumes)
                    .add(rest(word, 3));
                case "@@top" -> drive.tops.add(new Top(rest(word, 5), Integer.parseInt(word[2]),
                    Integer.parseInt(word[3]), Integer.parseInt(word[4], 8)));
                case "@@topsize" -> {
                    sized = true;
                    drive.topBytes.merge(Objects.requireNonNull(rest(word, 3)), Long.parseLong(word[2]), Long::sum);
                }
                case "@@loosefile" -> drive.looseNames.add(rest(word, 2));
                case "@@loose" -> drive.loose = Integer.parseInt(word[2]);
                default -> {
                }
            }
        }
        for (Drive drive : drives.values()) {
            drive.subvolumes.removeAll(drive.snapshots);
        }
        return new Reading(List.copyOf(drives.values()), conflicts, List.copyOf(overlaps), sized);
    }

    /** @return the words of a split line from {@code from} on, the line's last words joined again; null for none */
    private static @Nullable String rest(String @NonNull [] words, int from) {
        if (words.length <= from || words[from].isEmpty()) {
            return null;
        }
        return String.join(" ", List.of(words).subList(from, words.length));
    }

    /**
     * One member as pool-join's state read it.
     *
     * @param present whether its filesystem's device is there
     * @param mounted whether it is mounted at its place
     * @param outside how many folders lie at its root beside the pool's own, null when it was not read mounted
     */
    record Member(boolean present, boolean mounted, @Nullable Long size, @Nullable Long used,
                  @Nullable Integer outside) {
    }

    /**
     * The pool's machine as pool-join's state read it.
     *
     * @param members     each member by its filesystem's UUID
     * @param joined      whether the join is mounted at the pool's place
     * @param passthrough what the mounted join says of FUSE passthrough ({@code rw} when it is on), null when closed
     * @param lost        each member a udev mark says left while the join was in use, with when, by UUID
     */
    record State(@NonNull Map<String, Member> members, boolean joined, @Nullable String passthrough,
                 @NonNull Map<String, Instant> lost) {
    }

    /** @return what pool-join's state printed */
    static @NonNull State parseState(@NonNull String text) {
        Map<String, Member> members = new LinkedHashMap<>();
        Map<String, long[]> spaces = new LinkedHashMap<>();
        Map<String, Integer> outside = new LinkedHashMap<>();
        boolean joined = false;
        String passthrough = null;
        Map<String, Instant> lost = new LinkedHashMap<>();
        for (String line : text.split("\n")) {
            String[] word = line.trim().split(" ");
            switch (word[0]) {
                case "@@member" -> members.put(word[1], new Member("present".equals(word[2]),
                    "mounted".equals(word[3]), null, null, null));
                case "@@space" -> spaces.put(word[1], new long[] {Long.parseLong(word[2]), Long.parseLong(word[3])});
                case "@@outside" -> {
                    if (word.length == 3 && word[2].matches("[0-9]{1,9}")) {
                        outside.put(word[1], Integer.parseInt(word[2]));
                    }
                }
                case "@@join" -> joined = "mounted".equals(word[1]);
                case "@@passthrough" -> passthrough = word.length > 1 ? word[1] : null;
                case "@@lost" -> {
                    if (word.length == 3 && word[2].matches("[0-9]{1,12}")) {
                        lost.put(word[1], Instant.ofEpochSecond(Long.parseLong(word[2])));
                    }
                }
                default -> {
                }
            }
        }
        members.replaceAll((uuid, member) -> {
            long[] space = spaces.get(uuid);
            return new Member(member.present(), member.mounted(), space == null ? null : space[0],
                space == null ? null : space[1], member.mounted() ? outside.get(uuid) : null);
        });
        return new State(members, joined, passthrough, lost);
    }

    /** @return the state of the pool's machine now, null when the server did not answer it */
    static @Nullable State readState(@NonNull HostShell shell, @NonNull String name, @NonNull List<Row> members) {
        List<String> args = new ArrayList<>(List.of(name, "state"));
        for (Row member : members) {
            args.add(member.get(DiskPoolMemberModel.FS_UUID));
        }
        HostShell.Result result = shell.run(PrivilegedHelper.pool(shell, PrivilegedHelper.Verb.POOL_JOIN,
            args.toArray(String[]::new)));
        return result.ok() ? parseState(result.text()) : null;
    }

    // -- making -----------------------------------------------------------------------------------------------------

    /** @return the making judged from the server's rows and what pool-join reads of its drives now, nothing touched */
    @NonNull JoinedPoolPreview judge(@NonNull Row server, DiskPools.@NonNull Request request,
                                     @NonNull HostShell shell) {
        List<String> readable = JoinedPoolPreview.readable(server, request.drives());
        Reading reading = new Reading(List.of(), 0, List.of(), false);
        Microcopy unread = null;
        if (!readable.isEmpty()) {
            HostShell.Result result = readDrives(shell, request.name(), "read", readable);
            if (!result.ok()) {
                unread = helperWords(result.text());
            } else {
                reading = parseReading(result.text());
            }
        }
        return JoinedPoolPreview.of(server, request.name(), request.drives(), null, reading, unread);
    }

    /**
     * @return the making confirmed against the server's kept reading ({@link JoinedPoolReadings}): its drives looked at
     *         now without the walk, each refused in words where its filesystem, label, subvolumes or top folders
     *         changed since; the paths on two of them as that reading counted them
     */
    private @NonNull JoinedPoolPreview judgeAgainst(@NonNull Row server, DiskPools.@NonNull Request request,
                                                    @NonNull String token, @NonNull HostShell shell) {
        JoinedPoolReadings.Kept kept = JoinedPoolReadings.of(server);
        if (kept == null || !kept.token().equals(token)) {
            throw Violations.ofForm(DiskPools.sentences(List.of(DiskPools.words("pool_join_reading_gone"))));
        }
        Reading read = parseReading(kept.text());
        List<String> readable = JoinedPoolPreview.readable(server, request.drives());
        Reading now = new Reading(List.of(), 0, List.of(), false);
        Microcopy unread = null;
        if (!readable.isEmpty()) {
            HostShell.Result result = readDrives(shell, request.name(), "look", readable);
            if (!result.ok()) {
                unread = helperWords(result.text());
            } else {
                now = parseReading(result.text());
            }
        }
        List<Microcopy> changed = new ArrayList<>();
        // Only when the look answered: an unanswered look is the judgement's own refusal (unread) below.
        for (String serial : unread == null ? readable : List.<String>of()) {
            Drive before = read.drive(serial);
            Drive drive = now.drive(serial);
            if (before == null || drive == null || !before.fingerprint().equals(drive.fingerprint())) {
                changed.add(DiskPools.words("pool_join_drive_changed").withArg("serial", serial));
            }
        }
        if (!changed.isEmpty()) {
            throw Violations.ofForm(DiskPools.sentences(changed));
        }
        // The drives as they are now, the paths on two of them as the reading's one walk counted them.
        return JoinedPoolPreview.of(server, request.name(), request.drives(), null,
            new Reading(now.drives(), read.conflicts(), read.overlaps(), read.sized()), unread);
    }

    /** @return pool-join's read (the walk too) or look of the drives, given minutes for each to mount */
    private static HostShell.@NonNull Result readDrives(@NonNull HostShell shell, @NonNull String name,
                                                        @NonNull String action, @NonNull List<String> serials) {
        List<String> args = new ArrayList<>(List.of(DiskPools.NAME.matcher(name).matches() ? name : DiskPools.PROBE,
            action));
        args.addAll(serials);
        return shell.run(PrivilegedHelper.pool(shell, PrivilegedHelper.Verb.POOL_JOIN, args.toArray(String[]::new)),
            armSeconds(serials.size()));
    }

    /**
     * Reads every drive of the server a pool of drives as they are may take, nothing touched, and keeps the reading
     * for the make page ({@link JoinedPoolReadings}): the slow walk over every file runs here, once.
     *
     * @return how many drives were read
     * @throws Violations why they could not be read: a program the server lacks, or the helper's own words
     */
    public static @NonNull Microcopy readCandidates(@NonNull Row server, @NonNull HostShell shell,
                                                    DiskPools.@NonNull Progress progress) {
        DiskPools.refreshDrives(server, shell);
        if (DiskPools.missingPrograms(ProgramUses.JOINED_POOLS, shell).contains(ServerPrograms.BTRFS)) {
            throw Violations.ofForm(DiskPools.programWords(server, ServerPrograms.BTRFS));
        }
        List<String> candidates = candidatesOf(server);
        List<String> readable = JoinedPoolPreview.readable(server, candidates);
        String text = "";
        if (!readable.isEmpty()) {
            HostShell.Result result = readDrives(shell, DiskPools.PROBE, "read", readable);
            if (!result.ok()) {
                throw Violations.ofForm(helperWords(result.text()));
            }
            text = result.text();
        }
        JoinedPoolReadings.keep(server, candidates, text);
        Microcopy words = DiskPools.words("pool_join_read_done").withArg("count", readable.size())
            .withArg("server", DiskPools.nameOf(server));
        progress.stepDone(READ_STAGE, words);
        return words;
    }

    /** The one stage of reading the drives: the walk over every file is most of it. */
    public static final String READ_STAGE = "read";

    /**
     * @return the server's drives a pool may take, by serial, in the order of its drives: allowed for a pool at
     *         install, there now and in no pool yet
     */
    public static @NonNull List<String> candidatesOf(@NonNull Row server) {
        List<String> candidates = new ArrayList<>();
        for (Map.Entry<String, Row> drive : DiskPools.driveRows(server.get(HostModel.ID)).entrySet()) {
            if (mayTake(drive.getValue())) {
                candidates.add(drive.getKey());
            }
        }
        return candidates;
    }

    /** @return whether a pool may take a drive of the server's rows: allowed at install, there now, in no pool yet */
    public static boolean mayTake(@NonNull Row drive) {
        return drive.get(HostDriveModel.SERIAL) != null && JoinedPoolPreview.barred(drive) == null;
    }

    /**
     * @param ticked the drives the page ticks, null for every candidate that may be taken
     * @return the server's kept reading judged for the make page, the ticked drives taken; null where none is kept
     */
    public static @Nullable JoinedPoolPreview previewKept(@NonNull Row server, @Nullable Collection<String> ticked) {
        JoinedPoolReadings.Kept kept = JoinedPoolReadings.of(server);
        if (kept == null) {
            return null;
        }
        Reading reading = parseReading(kept.text());
        if (ticked != null) {
            return JoinedPoolPreview.of(server, null, kept.serials(), ticked, reading, null);
        }
        // Every drive that may be taken is ticked at first.
        return JoinedPoolPreview.of(server, null, kept.serials(), kept.serials(), reading, null);
    }

    /** @return why pool-join could not answer: a helper too old for it, or its own words */
    private static @NonNull Microcopy helperWords(@NonNull String text) {
        return text.contains(PrivilegedHelper.TOO_OLD) || text.contains(PrivilegedHelper.MISSING)
            ? DiskPools.words("pool_helper_needed").withArg("version", PrivilegedHelper.Verb.POOL_JOIN.since())
            : DiskPools.words("pool_helper_unanswered").withArg("detail", Microcopy.literal(text.trim()));
    }

    @Override
    public @NonNull Microcopy preview(@NonNull DiskPools pools, @NonNull Row server,
                                      DiskPools.@NonNull Request request, @NonNull HostShell shell) {
        DiskPools.refreshDrives(server, shell);
        List<ServerProgram> lacking = DiskPools.missingPrograms(this.programs(), shell);
        for (ServerProgram program : lacking) {
            if (!program.installedBy().installs()) {
                return DiskPools.refusedWords(DiskPoolVerbs.MAKE, request.name(),
                    DiskPools.programWords(server, program));
            }
        }
        Microcopy installs = lacking.isEmpty() ? null : DiskPools.words("pool_join_installs_first")
            .withArg("programs", String.join(", ", lacking.stream().map(ServerProgram::command).toList()))
            .withArg("server", ServerPrograms.nameOf(server));
        if (lacking.contains(ServerPrograms.BTRFS)) {
            // Without btrfs no drive can be judged (its subvolumes and snapshots unread): said, judged once installed.
            return DiskPools.words("pool_join_preview_installs").withArg("name", request.name())
                .withArg("installs", Objects.requireNonNull(installs));
        }
        JoinedPoolPreview judged = this.judge(server, request, shell);
        if (!judged.refusals().isEmpty()) {
            return DiskPools.words("pool_preview_refused").withArg("name", request.name())
                .withArg("refusals", DiskPools.sentences(judged.refusals()));
        }
        List<Microcopy> drives = new ArrayList<>();
        for (Drive drive : judged.taken()) {
            drives.add(DiskPools.words("pool_join_preview_drive").withArg("serial", drive.serial)
                .withArg("label", labelWords(drive.label)).withArg("size", drive.fsSize).withArg("used", drive.used));
        }
        List<Microcopy> folders = new ArrayList<>();
        judged.folders().forEach(folder -> folders.add(DiskPools.words("pool_join_preview_folder")
            .withArg("folder", folder.name()).withArg("bytes", folder.bytes()).withArg("by", folder.by())));
        List<Microcopy> more = new ArrayList<>();
        if (installs != null) {
            more.add(installs);
        }
        more.add(judged.group() == null ? DiskPools.words("pool_join_becomes_new").withArg("name", request.name())
            : judged.inner().isEmpty() ? DiskPools.words("pool_join_becomes").withArg("name", request.name())
                .withArg("group", String.valueOf(judged.group()))
            : DiskPools.words("pool_join_becomes_inner").withArg("name", request.name())
                .withArg("group", String.valueOf(judged.group())).withArg("inner", numbers(judged.inner())));
        if (!judged.owning().isEmpty()) {
            more.add(DiskPools.words("pool_join_numbers_owning").withArg("numbers", numbers(judged.owning())));
        }
        if (judged.conflicts() > 0) {
            more.add(DiskPools.words("pool_join_conflicts").withArg("count", judged.conflicts()));
        }
        if (judged.loose() > 0) {
            List<String> named = judged.looseNames();
            more.add(DiskPools.words("pool_join_loose").withArg("count", judged.loose())
                .withArg("names", String.join(", ", named.subList(0, Math.min(LOOSE_NAMED, named.size())))));
        }
        return DiskPools.words("pool_join_preview").withArg("name", request.name())
            .withArg("count", judged.count()).withArg("size", judged.sizeBytes()).withArg("used", judged.usedBytes())
            .withArg("free", judged.freeBytes()).withArg("drives", Microcopy.list(drives))
            .withArg("folders", folders.isEmpty() ? DiskPools.words("pool_join_no_folders") : Microcopy.list(folders))
            .withArg("more", DiskPools.sentences(more));
    }

    @Override
    public DiskPools.@NonNull Made make(@NonNull DiskPools pools, @NonNull Row server,
                                        DiskPools.@NonNull Request request, @NonNull HostShell shell,
                                        DiskPools.@NonNull Progress progress) {
        // A first pool of its kind brings its programs, as the work that runs them does elsewhere (RemoteFolders).
        DiskPools.programsFirst(server, this.programs(), shell);
        DiskPools.refreshDrives(server, shell);
        // Confirmed against the page's reading, its drives only looked at again; else read whole now, as the tool asks.
        JoinedPoolPreview judged = request.reading() == null ? this.judge(server, request, shell)
            : this.judgeAgainst(server, request, request.reading(), shell);
        if (!judged.refusals().isEmpty()) {
            throw Violations.ofForm(DiskPools.sentences(judged.refusals()));
        }
        // The pool's rows, its members and its journal in one transaction: a pool without its journal reads as made.
        Row[] written = Models.get(DiskPoolModel.class).getResolvedDatasource().inTransaction(() -> {
            long size = judged.sizeBytes();
            Row pool = DiskPools.newPool(server, request.name(), this);
            pool.set(DiskPoolModel.PLANNED_BYTES, size);
            pool.set(DiskPoolModel.PART_MIB, 0L);
            pool.set(DiskPoolModel.JOURNAL_MIB, 0L);
            pool.set(DiskPoolModel.CONFLICTS, (long) judged.conflicts());
            Models.get(DiskPoolModel.class).save(pool);
            int poolId = pool.get(DiskPoolModel.ID);
            int number = 0;
            List<String> serials = new ArrayList<>();
            for (Drive drive : judged.taken()) {
                Row member = Models.get(DiskPoolMemberModel.class).createEmptyRow();
                member.set(DiskPoolMemberModel.POOL_ID, poolId);
                member.set(DiskPoolMemberModel.NUMBER, ++number);
                member.set(DiskPoolMemberModel.SERIAL, drive.serial);
                member.set(DiskPoolMemberModel.PARTITION, drive.partition);
                member.set(DiskPoolMemberModel.FS_UUID, drive.uuid);
                member.set(DiskPoolMemberModel.LABEL, drive.label);
                member.set(DiskPoolMemberModel.STATE, DiskPoolMemberModel.STATE_IN);
                member.set(DiskPoolMemberModel.SIZE_BYTES, drive.fsSize);
                member.set(DiskPoolMemberModel.USED_BYTES, drive.used);
                member.set(DiskPoolMemberModel.LOOSE, drive.loose);
                Models.get(DiskPoolMemberModel.class).save(member);
                serials.add(drive.serial);
            }
            Models.get(HostDriveModel.class).find().where(HostDriveModel.SERVER_ID.eq(server.get(HostModel.ID)))
                .where(HostDriveModel.SERIAL.in(serials)).assign(HostDriveModel.POOL_ID, poolId)
                .assign(HostDriveModel.POOL_ROLE, DiskPools.Role.MEMBER.token()).updateAll();
            Map<String, Object> plan = new LinkedHashMap<>();
            plan.put("drives", serials);
            plan.put("folder", request.name());
            plan.put("group", judged.group() == null ? "-" : String.valueOf(judged.group()));
            plan.put("inner", judged.inner().stream().map(String::valueOf).toList());
            Row journal = Models.get(DiskPoolJournalModel.class).createEmptyRow();
            journal.set(DiskPoolJournalModel.POOL_ID, poolId);
            journal.set(DiskPoolJournalModel.OPERATION, DiskPoolWorks.ADOPT.token());
            journal.set(DiskPoolJournalModel.PHASE, DiskPoolSteps.Phase.FORWARD.token());
            journal.set(DiskPoolJournalModel.STEP, DiskPoolKinds.ADOPT.token());
            journal.set(DiskPoolJournalModel.PLAN, Zenit.DRY.toJson(plan));
            journal.set(DiskPoolJournalModel.BEFORE, DiskPools.before(null, serials));
            Models.get(DiskPoolJournalModel.class).save(journal);
            return new Row[] {pool, journal};
        });
        // Its drives are pooled now: the page's reading of them says nothing true of them any more.
        JoinedPoolReadings.forget(server);
        DiskPoolRun run = new DiskPoolRun(pools, server, written[0], written[1], shell, progress, true);
        Microcopy words = pools.forward(run, DiskPoolWorks.ADOPT);
        return new DiskPools.Made(Objects.requireNonNull(Models.get(DiskPoolModel.class)
            .findById(written[0].get(DiskPoolModel.ID))), words);
    }

    /** The adoption itself: units written, members mounted, their top folders moved into the folder, joined. */
    static @NonNull Microcopy adopt(@NonNull DiskPoolRun run, int unused) {
        List<String> args = new ArrayList<>(List.of(run.name(), "adopt", Objects.requireNonNull(run.planned("folder")),
            Objects.requireNonNull(run.planned("group"))));
        List<String> uuids = uuidsOf(run.pool());
        args.addAll(uuids);
        run.arm(armSeconds(uuids.size()), PrivilegedHelper.Verb.POOL_JOIN, args.toArray(String[]::new));
        return DiskPools.words("pool_join_step_adopted").withArg("count", uuids.size()).withArg("mount", run.mount());
    }

    /**
     * The pool's one shared folder made over its drives' top folders, as any shared folder is made (SharedFolders'
     * rules claim its group from its top, share it and keep its inner groups); one there already is kept.
     */
    static @NonNull Microcopy folder(@NonNull DiskPoolRun run, int unused) {
        Row server = run.server();
        String name = Objects.requireNonNull(run.planned("folder"));
        SharedFolderModel folders = Models.get(SharedFolderModel.class);
        if (folders.findNamed(server.get(HostModel.ID), name) == null) {
            StorageAreas.Area area = null;
            for (StorageAreas.Area known : StorageAreas.of(server)) {
                if (known.root().equals(run.mount())) {
                    area = known;
                }
            }
            if (area == null) {
                throw new IllegalStateException(run.mount() + " is no storage area of " + run.serverName());
            }
            Row folder = folders.createEmptyRow();
            folder.set(SharedFolderModel.SERVER_ID, server.get(HostModel.ID));
            folder.set(SharedFolderModel.NAME, name);
            folder.set(SharedFolderModel.AREA_ID, area.id());
            List<Integer> inner = new ArrayList<>();
            for (String group : run.plannedList("inner")) {
                inner.add(Integer.parseInt(group));
            }
            folder.set(SharedFolderModel.INNER_GROUPS, inner.isEmpty() ? null : Zenit.DRY.toJson(inner));
            folders.save(folder);
        }
        return DiskPools.words("pool_join_step_folder").withArg("folder", name);
    }

    // -- taking apart -----------------------------------------------------------------------------------------------

    /**
     * Unmounts the join and its members and takes their units and mount points away, what serves the place let go of
     * first; every file stays on its drive, the top folders inside the folder they were moved into.
     */
    @Override
    public void takeApart(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool, @Nullable Row journal,
                          @NonNull HostShell shell, DiskPoolSteps.@NonNull Work work) {
        String name = pool.get(DiskPoolModel.NAME);
        String mount = pool.get(DiskPoolModel.MOUNT_POINT);
        Row undo = journal;
        if (undo == null) {
            undo = Models.get(DiskPoolJournalModel.class).createEmptyRow();
            undo.set(DiskPoolJournalModel.POOL_ID, pool.get(DiskPoolModel.ID));
            undo.set(DiskPoolJournalModel.OPERATION, work.token());
            undo.set(DiskPoolJournalModel.STEP, DiskPoolKinds.ADOPT.token());
            undo.set(DiskPoolJournalModel.PLAN, "{}");
        }
        List<String> uuids = new ArrayList<>();
        for (Row member : DiskPools.poolMembers(pool)) {
            uuids.add(member.get(DiskPoolMemberModel.FS_UUID));
        }
        undo.set(DiskPoolJournalModel.PHASE, DiskPoolSteps.Phase.UNDO.token());
        undo.set(DiskPoolJournalModel.ABOUT, "release " + mount + " and " + String.join(" ", uuids));
        Models.get(DiskPoolJournalModel.class).save(undo);
        pool.set(DiskPoolModel.STATE, DiskPools.State.TAKING_APART.token());
        Models.get(DiskPoolModel.class).save(pool);
        DiskPoolUnmountHook.runBefore(server, pool, mount);
        List<String> args = new ArrayList<>(List.of(name, "release"));
        args.addAll(uuids);
        DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_JOIN, args.toArray(String[]::new));
        // The machine let go of the place and its folders' numbers (the release drops their ledger lines): the folders
        // are forgotten as any is, their files staying on the drives, then the area itself.
        for (Row folder : DiskPoolState.foldersOf(server, pool)) {
            Models.get(SharedFolderModel.class).delete(folder);
        }
        DiskPools.giveUpArea(server, mount);
    }

    // -- the machine ----------------------------------------------------------------------------------------------

    /**
     * Reads the pool back and keeps it closed or open as its members are: a member in it that is away closes it
     * (what serves its place let go of first) and no app keeps running on its folders; every member there opens it,
     * and its apps start, those that ran across the closing restarted on the place opened now; a member left out that
     * is back joins again last and the paths now on two drives are counted. A member whose folders lie at its root,
     * outside the pool's own, keeps it from reading healthy. The change of health is alerted once.
     *
     * AIDEV-NOTE: on real hardware the join is gone before any look: systemd unmounts a member's mount unit with its
     * device and the join with it (it Requires the members), so a look finds the join closed and only the udev mark
     * says the drive was lost in use (Gobelijn, 2026-12-16 02:38). Whether the apps stop never hangs on the join being
     * mounted; whether the join is closed hangs on it having been open (this look's or the last one's).
     */
    @Override
    public @NonNull Row observe(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool,
                                @NonNull HostShell shell) {
        String name = pool.get(DiskPoolModel.NAME);
        List<Row> members = DiskPools.poolMembers(pool);
        State state = readState(shell, name, members);
        if (state == null || members.stream().anyMatch(member -> !state.members().containsKey(
                (String) member.get(DiskPoolMemberModel.FS_UUID)))) {
            // A member the read did not answer for is not known, neither there nor away: nothing is decided.
            return pool;
        }
        Instant now = Now.instant();
        Map<String, Long> counted = countedBy(server);
        boolean wasOpen = DiskPools.State.ofToken(pool.get(DiskPoolModel.STATE)) == DiskPools.State.READY;
        Instant closedSince = null;
        List<Row> in = new ArrayList<>();
        List<Row> back = new ArrayList<>();
        List<Row> returned = new ArrayList<>();
        boolean away = false;
        for (Row member : members) {
            String uuid = member.get(DiskPoolMemberModel.FS_UUID);
            Member read = state.members().get(uuid);
            boolean present = read != null && read.present();
            Instant since = member.get(DiskPoolMemberModel.AWAY_SINCE);
            boolean isIn = DiskPoolMemberModel.STATE_IN.equals(member.get(DiskPoolMemberModel.STATE));
            if (isIn && since != null && (closedSince == null || since.isBefore(closedSince))) {
                closedSince = since;
            }
            // Away since its udev mark when one is there (the moment the drive left), else since the look that found
            // it; a drive away before is away since then.
            Instant mark = state.lost().get(uuid);
            member.set(DiskPoolMemberModel.AWAY_SINCE, present ? null : since != null ? since
                : Objects.requireNonNullElse(mark, now));
            // Lost in use: its udev mark says so, or the look found it away with the join still mounted; a drive away
            // when the pool was closed (at boot, once closed) is not.
            Instant lost = member.get(DiskPoolMemberModel.LOST_AT);
            if (present) {
                lost = null;
            } else if (isIn && lost == null && (state.joined() || mark != null)) {
                lost = Objects.requireNonNullElse(mark, now);
            }
            member.set(DiskPoolMemberModel.LOST_AT, lost);
            if (read != null && read.mounted() && read.size() != null) {
                member.set(DiskPoolMemberModel.SIZE_BYTES, read.size());
                member.set(DiskPoolMemberModel.USED_BYTES, read.used());
            }
            if (read != null && read.outside() != null) {
                member.set(DiskPoolMemberModel.OUTSIDE, read.outside());
            }
            if (counted.containsKey(uuid)) {
                member.set(DiskPoolMemberModel.ERRORS_READ, counted.get(uuid));
            }
            Models.get(DiskPoolMemberModel.class).save(member);
            if (isIn) {
                in.add(member);
                away |= !present;
                if (present && since != null) {
                    returned.add(member);
                }
            } else if (present) {
                back.add(member);
            }
        }
        boolean joined = state.joined();
        boolean opened = false;
        if (away) {
            // A member away: no app keeps running on the pool's folders (a media library would take the drive's files
            // for deleted, and an app running on a closed place holds a place that is gone), whether this look closes
            // the join or systemd closed it already.
            stopUsers(server, pool);
            if (joined || wasOpen) {
                // What serves the place lets go, and the join is unmounted, or found unmounted and left closed: its
                // place empty and immutable, its members whose drive is gone let go of.
                DiskPoolUnmountHook.runBefore(server, pool, pool.get(DiskPoolModel.MOUNT_POINT));
                DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_JOIN, name, "close");
                joined = false;
                Blast.log("POOLS: a drive of", name, "on", DiskPools.nameOf(server), "went away; it is closed");
            }
        } else {
            if (!joined) {
                open(shell, name, in);
                joined = true;
                opened = true;
                UNITS_LEVEL.add(pool.get(DiskPoolModel.ID));
            } else if (UNITS_LEVEL.add(pool.get(DiskPoolModel.ID))) {
                unitsLevel(shell, name, in);
            }
            if (!back.isEmpty()) {
                this.joinAgain(shell, pool, in, back, now);
            }
        }
        List<Row> after = DiskPools.poolMembers(pool);
        boolean leftOut = after.stream().anyMatch(member -> !DiskPoolMemberModel.STATE_IN.equals(
            member.get(DiskPoolMemberModel.STATE)));
        boolean outside = after.stream().anyMatch(JoinedPoolType::holdsOutside);
        // What its checks found, or errors its drives' counters counted since: errors counted, so never healthy.
        boolean found = after.stream().anyMatch(member -> DiskPoolMemberModel.STATE_IN.equals(member.get(
            DiskPoolMemberModel.STATE)) && troubled(DiskPoolState.Drive.of(member, Map.of())));
        StorageHealth health = !joined ? StorageHealth.FAULTED : leftOut || outside || found ? StorageHealth.DEGRADED
            : StorageHealth.HEALTHY;
        long size = 0;
        for (Row member : after) {
            if (DiskPoolMemberModel.STATE_IN.equals(member.get(DiskPoolMemberModel.STATE))
                    && member.get(DiskPoolMemberModel.AWAY_SINCE) == null) {
                size += Objects.requireNonNullElse(member.get(DiskPoolMemberModel.SIZE_BYTES), 0L);
            }
        }
        pool.set(DiskPoolModel.STATE, (joined ? DiskPools.State.READY : DiskPools.State.NOT_MOUNTED).token());
        pool.set(DiskPoolModel.HEALTH, health.token());
        pool.set(DiskPoolModel.BUILT_BYTES, size);
        pool.set(DiskPoolModel.READ_AT, now);
        Models.get(DiskPoolModel.class).save(pool);
        Map<String, Row> drives = DiskPools.driveRows(server.get(HostModel.ID));
        List<Microcopy> said = new ArrayList<>(List.of(this.health(health, pool, new DiskPools.Recorded(List.of(),
            after, List.of(), null, drives))));
        if (opened) {
            // The drives that closed it are back: said once, with the change of health the latch alerts.
            for (Row member : returned) {
                said.add(DiskPools.words("pool_join_back_opened").withArg("drive", driveWords(member, drives))
                    .withArg("name", name).withArg("at", now));
            }
        }
        DiskPools.alert(server, name, health, DiskPools.sentences(said));
        if (opened) {
            // An app that ran across the closing holds the place let go of, never the one opened now: stopped as its
            // place closes, it starts again with those that waited.
            stopUsers(server, pool);
            startWaiting(server, pool, closedSince != null ? closedSince : now);
            // What let go of the place before it closed takes it back (its served folders' shares).
            DiskPoolUnmountHook.runAfterMount(server, pool, pool.get(DiskPoolModel.MOUNT_POINT));
        }
        JoinedPoolWatch.ensure(server, pool);
        return pool;
    }

    /** @return whether a member in the pool held folders at its root, outside the pool's own, when last read */
    private static boolean holdsOutside(@NonNull Row member) {
        Integer outside = member.get(DiskPoolMemberModel.OUTSIDE);
        return DiskPoolMemberModel.STATE_IN.equals(member.get(DiskPoolMemberModel.STATE)) && outside != null
            && outside > 0;
    }

    /** @return whether a drive's last check found damage, or its filesystem counted errors since */
    static boolean troubled(DiskPoolState.@NonNull Drive drive) {
        return drive.damaged() || drive.errorsSince() > 0;
    }

    /**
     * @return the errors each Btrfs filesystem of the server counted, by its UUID, as the server's storage was last
     *         read (the Btrfs health source's one reading); empty where it was never read
     */
    private static @NonNull Map<String, Long> countedBy(@NonNull Row server) {
        Map<String, Long> counted = new LinkedHashMap<>();
        HostStorage.Reading reading = HostStorage.storedOf(server);
        if (reading == null) {
            return counted;
        }
        for (StorageDevice device : reading.devices()) {
            if (device.source().equals(StorageHealthSources.BTRFS.id()) && device.node() != null
                    && device.errors() != null && device.heldFrom() == null) {
                counted.put(device.node(), device.errors());
            }
        }
        return counted;
    }

    /** Joins the members {@code in} at the pool's place, in their order. */
    private static void open(@NonNull HostShell shell, @NonNull String name, @NonNull List<Row> in) {
        List<String> args = new ArrayList<>(List.of(name, "open"));
        for (Row member : in) {
            args.add(member.get(DiskPoolMemberModel.FS_UUID));
        }
        DiskPools.arm(shell, armSeconds(in.size()), PrivilegedHelper.Verb.POOL_JOIN, args.toArray(String[]::new));
    }

    /** The pools whose units this process brought to its helper's text, or opened with them: asked once per process. */
    private static final Set<Integer> UNITS_LEVEL = ConcurrentHashMap.newKeySet();

    /**
     * Writes an open pool's units again where they differ from the helper's text, never touching a mount, so a pool
     * made by an older helper gains its members' mount time limit before its next boot, not at it.
     *
     * AIDEV-NOTE: once per process and pool (the first look that finds it open, after a restart that came with a newer
     * helper too); an older helper refuses in its words, logged once, and the pool stays open as it is.
     */
    private static void unitsLevel(@NonNull HostShell shell, @NonNull String name, @NonNull List<Row> in) {
        List<String> args = new ArrayList<>(List.of(name, "units"));
        for (Row member : in) {
            args.add(member.get(DiskPoolMemberModel.FS_UUID));
        }
        HostShell.Result result = shell.run(PrivilegedHelper.throughHelper(shell, PrivilegedHelper.JOIN_UNITS_SINCE,
            PrivilegedHelper.Verb.POOL_JOIN, args.toArray(String[]::new)), armSeconds(in.size()));
        Blast.log("POOLS: the units of", name, result.ok() ? "-" : "were not brought level -", result.text().trim());
    }

    /** Forgets which pools' units this process brought level, as a restart does, for a journey. */
    static void forgetUnitsLevelForTest() {
        UNITS_LEVEL.clear();
    }

    /**
     * Joins members that were left out and are back, after every other (numbered last, joined last at runtime), and
     * counts the paths now on two drives with other content.
     */
    private void joinAgain(@NonNull HostShell shell, @NonNull Row pool, @NonNull List<Row> in,
                           @NonNull List<Row> back, @NonNull Instant now) {
        int last = 0;
        for (Row member : DiskPools.poolMembers(pool)) {
            last = Math.max(last, member.get(DiskPoolMemberModel.NUMBER));
        }
        List<Row> joined = new ArrayList<>(in);
        for (Row member : back) {
            member.set(DiskPoolMemberModel.NUMBER, ++last);
            member.set(DiskPoolMemberModel.STATE, DiskPoolMemberModel.STATE_IN);
            member.set(DiskPoolMemberModel.LEFT_OUT_AT, null);
            member.set(DiskPoolMemberModel.BACK_AT, now);
            joined.add(member);
        }
        String name = pool.get(DiskPoolModel.NAME);
        open(shell, name, joined);
        Models.get(DiskPoolMemberModel.class).getResolvedDatasource().inTransaction(() -> {
            for (Row member : back) {
                Models.get(DiskPoolMemberModel.class).save(member);
            }
            return null;
        });
        List<String> args = new ArrayList<>(List.of(name, "conflicts"));
        for (Row member : joined) {
            args.add(member.get(DiskPoolMemberModel.FS_UUID));
        }
        String counted = DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_JOIN, args.toArray(String[]::new));
        Reading reading = parseReading(counted);
        pool.set(DiskPoolModel.CONFLICTS, (long) reading.conflicts());
        Blast.log("POOLS:", back.size(), "drive(s) joined", name, "again;", reading.conflicts(), "paths on two drives");
    }

    /**
     * Starts the apps whose start was refused, or which a drive lost in use stopped, while the pool was closed, as a
     * folder that came back starts them.
     */
    private static void startWaiting(@NonNull Row server, @NonNull Row pool, @NonNull Instant since) {
        for (Row folder : DiskPoolState.foldersOf(server, pool)) {
            RemoteFolders.startWaiting(folder, server, since);
        }
    }

    /**
     * Stops every running app that uses a shared folder of the pool, as its place closes under it; one that cannot be
     * stopped is logged and the pool closes all the same (its files are gone from it either way).
     */
    private static void stopUsers(@NonNull Row server, @NonNull Row pool) {
        InstanceService instances = new InstanceService();
        for (Row folder : DiskPoolState.foldersOf(server, pool)) {
            for (Row use : Models.get(SharedFolderUseModel.class).findOf(folder.get(SharedFolderModel.ID))) {
                if (use.get(SharedFolderUseModel.TAKEN_AWAY_AT) != null) {
                    continue;
                }
                int appId = use.get(SharedFolderUseModel.INSTANCE_ID);
                try {
                    if (instances.stopAsItsPlaceCloses(appId)) {
                        Blast.log("POOLS: stopped app", appId, "on", DiskPools.nameOf(server), "- a drive of",
                            pool.get(DiskPoolModel.NAME), "went away");
                    }
                } catch (RuntimeException failed) {
                    Blast.log("POOLS: app", appId, "on", DiskPools.nameOf(server), "was not stopped -",
                        HohenheimViolations.reasonOf(failed));
                }
            }
        }
    }

    @Override
    public void tend(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool, @NonNull HostShell shell) {
        // Its drives' checks are the hourly task's (startDue); the listing of what each holds is a later wave's.
    }

    @Override
    public @NonNull List<String> startDue(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool,
                                          @NonNull HostShell shell, @NonNull Instant now) {
        return JoinedPoolChecks.runDue(pools, server, pool, shell, now);
    }

    @Override
    public @NonNull Microcopy check(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool,
                                    @NonNull String drive, @NonNull HostShell shell) {
        return JoinedPoolChecks.start(server, pool, drive, shell);
    }

    @Override
    public @NonNull Microcopy stopCheck(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool,
                                        @NonNull String drive, @NonNull HostShell shell) {
        return JoinedPoolChecks.stop(server, pool, drive, shell);
    }

    @Override
    public @Nullable Collection<String> present(@NonNull Row server, @NonNull Row pool, @NonNull HostShell shell) {
        return DiskPools.presentSerials(shell);
    }

    // -- open without a drive ---------------------------------------------------------------------------------------

    @Override
    public @NonNull Microcopy openWithout(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool,
                                          @NonNull String drive, @Nullable String typed, boolean preview,
                                          @NonNull HostShell shell) {
        String name = pool.get(DiskPoolModel.NAME);
        List<Row> members = DiskPools.poolMembers(pool);
        Map<String, Row> drives = DiskPools.driveRows(server.get(HostModel.ID));
        Row target = null;
        List<Row> others = new ArrayList<>();
        for (Row member : members) {
            if (drive.equals(member.get(DiskPoolMemberModel.SERIAL))) {
                target = member;
            } else if (DiskPoolMemberModel.STATE_IN.equals(member.get(DiskPoolMemberModel.STATE))) {
                others.add(member);
            }
        }
        if (target == null) {
            throw Violations.ofForm(DiskPools.words("pool_join_not_member").withArg("name", name)
                .withArg("serial", drive));
        }
        Microcopy named = driveWords(target, drives);
        List<Microcopy> refusals = new ArrayList<>();
        if (DiskPools.State.ofToken(pool.get(DiskPoolModel.STATE)) != DiskPools.State.NOT_MOUNTED) {
            refusals.add(DiskPools.words("pool_join_not_closed").withArg("name", name));
        } else if (!DiskPoolMemberModel.STATE_IN.equals(target.get(DiskPoolMemberModel.STATE))) {
            refusals.add(DiskPools.words("pool_join_left_out_already").withArg("name", name).withArg("drive", named));
        } else if (target.get(DiskPoolMemberModel.AWAY_SINCE) == null) {
            refusals.add(DiskPools.words("pool_join_drive_there").withArg("name", name).withArg("drive", named));
        }
        List<Microcopy> missing = new ArrayList<>();
        for (Row other : others) {
            if (other.get(DiskPoolMemberModel.AWAY_SINCE) != null) {
                missing.add(driveWords(other, drives));
            }
        }
        if (!missing.isEmpty()) {
            refusals.add(DiskPools.words("pool_join_others_away").withArg("name", name)
                .withArg("drives", Microcopy.list(missing)));
        }
        if (!refusals.isEmpty()) {
            throw Violations.ofForm(DiskPools.sentences(refusals));
        }
        String expected = Objects.requireNonNullElse(target.get(DiskPoolMemberModel.LABEL),
            target.get(DiskPoolMemberModel.SERIAL));
        if (preview) {
            return DiskPools.words("pool_join_open_without_preview").withArg("name", name).withArg("drive", named)
                .withArg("used", Objects.requireNonNullElse(target.get(DiskPoolMemberModel.USED_BYTES), 0L))
                .withArg("typed", expected);
        }
        if (!expected.equals(typed)) {
            throw Violations.ofForm(DiskPools.words("pool_join_type_to_open").withArg("typed", expected)
                .withArg("name", name));
        }
        Instant since = target.get(DiskPoolMemberModel.AWAY_SINCE);
        // Joined first: the drive is recorded left out only once the pool opened without it.
        open(shell, name, others);
        target.set(DiskPoolMemberModel.STATE, DiskPoolMemberModel.STATE_LEFT_OUT);
        target.set(DiskPoolMemberModel.LEFT_OUT_AT, Now.instant());
        Models.get(DiskPoolMemberModel.class).save(target);
        pools.observeOne(server, pool, shell);
        startWaiting(server, pool, Objects.requireNonNull(since));
        Blast.log("POOLS:", name, "on", DiskPools.nameOf(server), "is open without", drive, "on request");
        return DiskPools.words("pool_join_opened_without").withArg("name", name).withArg("drive", named);
    }

    // -- words ------------------------------------------------------------------------------------------------------

    @Override
    public @NonNull Microcopy read(@NonNull Row pool, DiskPools.@NonNull Recorded recorded) {
        DiskPoolState state = DiskPoolState.of(pool, recorded);
        DiskPools.State made = DiskPools.State.ofToken(pool.get(DiskPoolModel.STATE));
        String health = pool.get(DiskPoolModel.HEALTH);
        List<Microcopy> members = new ArrayList<>();
        for (DiskPoolState.Drive drive : state.drives()) {
            members.add(DiskPools.words("pool_join_read_member")
                .withArg("serial", drive.serial())
                .withArg("label", labelWords(drive.label()))
                .withArg("state", presenceWords(drive.presence())).withArg("used", drive.usedBytes())
                .withArg("size", drive.sizeBytes())
                .withArg("checked", checkWords(drive, recorded.hot().get(drive.serial()))));
        }
        List<String> folders = new ArrayList<>();
        state.folders().forEach(folder -> folders.add(folder.get(SharedFolderModel.NAME)));
        List<Microcopy> more = new ArrayList<>();
        if (state.conflicts() > 0) {
            more.add(DiskPools.words("pool_join_conflicts").withArg("count", state.conflicts()));
        }
        if (state.loose() > 0) {
            more.add(DiskPools.words("pool_join_loose_kept").withArg("count", state.loose()));
        }
        if (state.checked()) {
            more.add(lastChecks(state, "pool_check_last_"));
        }
        return DiskPools.words("pool_join_read").withArg("mount", state.mount())
            .withArg("state", DiskPools.words("pool_state_" + (made == null ? "unknown" : made.token())))
            .withArg("health", health == null ? DiskPools.words("pool_health_unread")
                : this.health(StorageHealth.ofToken(health), state))
            .withArg("type", this.words()).withArg("used", state.usedBytes(false))
            .withArg("size", state.sizeBytes(false))
            .withArg("folders", folders.isEmpty() ? DiskPools.words("pool_join_no_folders")
                : Microcopy.literal(String.join(", ", folders)))
            .withArg("more", more.isEmpty() ? Microcopy.literal("") : DiskPools.sentences(more))
            .withArg("members", Microcopy.list(members));
    }

    @Override
    public @NonNull Microcopy health(@NonNull StorageHealth health, @NonNull Row pool,
                                     DiskPools.@NonNull Recorded recorded) {
        return this.health(health, DiskPoolState.of(pool, recorded));
    }

    /** @return the pool's recorded health in words, as its attention item and its read say it */
    private @NonNull Microcopy health(@NonNull StorageHealth health, @NonNull DiskPoolState state) {
        String name = state.name();
        List<Microcopy> said = new ArrayList<>();
        switch (health) {
            case FAULTED -> {
                for (DiskPoolState.Drive drive : state.drives(DiskPoolState.Presence.AWAY)) {
                    said.add(DiskPools.words("pool_join_closed").withArg("drive", driveWords(drive))
                        .withArg("since", Objects.requireNonNull(drive.awaySince())));
                    if (drive.lostInUse()) {
                        said.add(DiskPools.words("pool_join_lost_in_use").withArg("name", name));
                    }
                    said.add(putBack(drive));
                }
                said.add(DiskPools.words("pool_join_closed_wait").withArg("name", name));
            }
            case DEGRADED, UNPROTECTED -> {
                List<DiskPoolState.Drive> leftOut = state.drives(DiskPoolState.Presence.LEFT_OUT);
                for (DiskPoolState.Drive drive : leftOut) {
                    said.add(DiskPools.words("pool_join_without").withArg("drive", driveWords(drive))
                        .withArg("since", Objects.requireNonNullElse(drive.leftOutAt(), Instant.EPOCH))
                        .withArg("name", name));
                    said.add(putBack(drive));
                }
                for (DiskPoolState.Drive drive : state.drives(DiskPoolState.Presence.THERE)) {
                    if (drive.outside() > 0) {
                        said.add(DiskPools.words("pool_join_outside").withArg("drive", driveWords(drive))
                            .withArg("count", drive.outside()).withArg("name", name));
                    }
                }
                if (!leftOut.isEmpty()) {
                    said.add(DiskPools.words("pool_join_rejoins"));
                }
                for (DiskPoolState.Drive drive : state.damaged()) {
                    said.add(foundWords(drive, state));
                }
                if (!state.damaged().isEmpty()) {
                    said.add(DiskPools.words("pool_check_no_copy"));
                }
                for (DiskPoolState.Drive drive : state.counting()) {
                    said.add(DiskPools.words(drive.checkedAt() != null ? "pool_check_counting"
                        : "pool_check_counting_never").withArg("drive", driveWords(drive))
                        .withArg("count", drive.errorsSince()));
                }
            }
            case HEALTHY, NOT_KNOWN, WATCH, FAILING, REPLACE_SOON -> {
                said.add(DiskPools.words("pool_join_healthy").withArg("count", state.drives().size()));
                for (DiskPoolState.Drive drive : state.backSince(Now.instant().minus(BACK_SAID))) {
                    said.add(DiskPools.words("pool_join_back").withArg("drive", driveWords(drive))
                        .withArg("name", name).withArg("at", Objects.requireNonNull(drive.backAt())));
                }
            }
        }
        return DiskPools.sentences(said);
    }

    /**
     * @param hot the drive's heat while it is too hot to be checked, null while it is not
     * @return what a drive's check says in the server's read: running, when it last read every file, and a check due
     *         that waits while the drive is too hot
     */
    private static @NonNull Microcopy checkWords(DiskPoolState.@NonNull Drive drive, @Nullable DriveTemperature hot) {
        if (drive.checking()) {
            return DiskPools.words("pool_join_checking").withArg("since", Objects.requireNonNull(drive.checkStarted()))
                .withArg("percent", Objects.requireNonNullElse(drive.checkPercent(), 0));
        }
        Microcopy said = checkedWords(drive);
        return hot == null || drive.presence() != DiskPoolState.Presence.THERE
            || !JoinedPoolChecks.dueAt(drive.checkStarted(), Now.instant()) ? said
            : DiskPools.words("pool_join_check_waits_hot").withArg("last", said).withArg("celsius", hot.celsius());
    }

    /** @return when a drive's check last read every file, and how its last one ended where it did not */
    private static @NonNull Microcopy checkedWords(DiskPoolState.@NonNull Drive drive) {
        Microcopy last = drive.checkedAt() == null ? DiskPools.words("pool_join_never_checked")
            : DiskPools.words("pool_join_checked").withArg("at", drive.checkedAt());
        if (drive.check() == null || DiskPoolMemberModel.CHECK_DONE.equals(drive.check())
                || drive.checkStarted() == null) {
            return last;
        }
        return DiskPools.words(DiskPoolMemberModel.CHECK_STOPPED.equals(drive.check()) ? "pool_join_check_stopped"
            : "pool_join_check_unfinished").withArg("last", last).withArg("since", drive.checkStarted());
    }

    /**
     * @param key the words' key before {@code damaged}, {@code blocks} or {@code clean}: the read's, or the page's
     * @return the pool's last checks in one line: no errors, or how many files they found damaged
     */
    public static @NonNull Microcopy lastChecks(@NonNull DiskPoolState state, @NonNull String key) {
        long files = 0;
        long blocks = 0;
        for (DiskPoolState.Drive drive : state.damaged()) {
            JoinedPoolChecks.Found found = Objects.requireNonNull(drive.found());
            files += found.files().size();
            blocks += found.files().isEmpty() ? found.blocks() : found.unnamed();
        }
        return files > 0 ? DiskPools.words(key + "damaged").withArg("count", files)
            : blocks > 0 ? DiskPools.words(key + "blocks").withArg("count", blocks)
            : DiskPools.words(key + "clean");
    }

    /** @return what a drive's last check found, the files by name: said in the pool's health and its one alert */
    private static @NonNull Microcopy foundWords(DiskPoolState.@NonNull Drive drive, @NonNull DiskPoolState state) {
        JoinedPoolChecks.Found found = Objects.requireNonNull(drive.found());
        Instant at = Objects.requireNonNullElse(drive.checkedAt(), Instant.EPOCH);
        Microcopy said = found.files().isEmpty()
            ? DiskPools.words("pool_check_found_blocks").withArg("count", found.blocks())
            : DiskPools.words("pool_check_found").withArg("count", found.files().size())
                .withArg("files", JoinedPoolChecks.filesWords(found, state.name()));
        return said.withArg("at", at).withArg("drive", driveWords(drive));
    }

    /** @return how a member's drive is named: its label and bay, whichever it has, else its serial */
    static @NonNull Microcopy driveWords(@NonNull Row member, @NonNull Map<String, Row> drives) {
        return driveWords(DiskPoolState.Drive.of(member, drives));
    }

    /** @return how a drive is named: its label and bay, whichever it has, else its serial */
    public static @NonNull Microcopy driveWords(DiskPoolState.@NonNull Drive drive) {
        Microcopy bay = drive.bay();
        if (drive.label() != null) {
            return bay == null ? DiskPools.words("pool_join_drive_label").withArg("label", drive.label())
                : DiskPools.words("pool_join_drive_label_bay").withArg("label", drive.label()).withArg("bay", bay);
        }
        return bay == null ? DiskPools.words("pool_join_drive_serial").withArg("serial", drive.serial())
            : DiskPools.words("pool_join_drive_bay").withArg("bay", bay);
    }

    /** @return how a drive is named short: its label, else its bay, else its serial */
    public static @NonNull Microcopy shortDriveWords(DiskPoolState.@NonNull Drive drive) {
        if (drive.label() != null) {
            return DiskPools.words("pool_join_drive_label").withArg("label", drive.label());
        }
        return drive.bay() == null ? DiskPools.words("pool_join_drive_serial").withArg("serial", drive.serial())
            : DiskPools.words("pool_join_drive_bay").withArg("bay", drive.bay());
    }

    /** @return where to put a drive back: its bay where one is known, and its serial */
    private static @NonNull Microcopy putBack(DiskPoolState.@NonNull Drive drive) {
        return drive.bay() == null ? DiskPools.words("pool_join_put_back").withArg("serial", drive.serial())
            : DiskPools.words("pool_join_put_back_bay").withArg("serial", drive.serial()).withArg("bay", drive.bay());
    }

    /** @return a drive's place in words: there, away, or left out */
    private static @NonNull Microcopy presenceWords(DiskPoolState.@NonNull Presence presence) {
        return DiskPools.words(switch (presence) {
            case THERE -> "pool_join_member_in";
            case AWAY -> "pool_join_member_away";
            case LEFT_OUT -> "pool_join_member_left_out";
        });
    }

    /** @return a filesystem's label, never translated, or that it has none */
    private static @NonNull Microcopy labelWords(@Nullable String label) {
        return label == null ? DiskPools.words("pool_join_no_label") : Microcopy.literal(label);
    }

    /** @return group numbers as one text, never formatted as an amount */
    private static @NonNull String numbers(@NonNull List<Integer> groups) {
        return String.join(", ", groups.stream().map(String::valueOf).toList());
    }

    @Override
    public @NonNull Set<String> speaksFor(@NonNull Row pool) {
        return Set.of();
    }

    /** @return the filesystems of all its drives, in it or left out: the pool says their counters */
    @Override
    public @NonNull Set<String> filesystemsOf(@NonNull Row pool, @NonNull List<Row> members) {
        Set<String> uuids = new LinkedHashSet<>();
        members.forEach(member -> uuids.add(member.get(DiskPoolMemberModel.FS_UUID)));
        return uuids;
    }

    @Override
    public boolean holdsDamage(@NonNull Row pool, @NonNull List<Row> members) {
        return members.stream().anyMatch(member -> DiskPoolMemberModel.STATE_IN.equals(member.get(
            DiskPoolMemberModel.STATE)) && DiskPoolState.Drive.of(member, Map.of()).damaged());
    }

    /** @return the filesystem UUIDs of the pool's members in it, in the join's order */
    static @NonNull List<String> uuidsOf(@NonNull Row pool) {
        List<String> uuids = new ArrayList<>();
        for (Row member : DiskPools.poolMembers(pool)) {
            if (DiskPoolMemberModel.STATE_IN.equals(member.get(DiskPoolMemberModel.STATE))) {
                uuids.add(member.get(DiskPoolMemberModel.FS_UUID));
            }
        }
        return uuids;
    }

    /** @return the inner groups a folder's row keeps, empty for none */
    public static @NonNull List<Integer> innerGroupsOf(@NonNull Row folder) {
        List<Integer> groups = new ArrayList<>();
        String stored = folder.get(SharedFolderModel.INNER_GROUPS);
        if (stored != null && Zenit.DRY.parseJsonTree(stored) instanceof List<?> listed) {
            for (Object group : listed) {
                if (group instanceof Number number) {
                    groups.add(number.intValue());
                }
            }
        }
        return groups;
    }
}
