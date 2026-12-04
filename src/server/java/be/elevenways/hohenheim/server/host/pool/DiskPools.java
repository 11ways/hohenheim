package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.host.pool.DiskPoolPlanner;
import be.elevenways.hohenheim.model.DiskPoolJournalModel;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.DiskPoolPartModel;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostDrives;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.HostStorage;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolver;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.CmsMicrocopy;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.lease.Lease;
import be.elevenways.zenit.common.orm.lease.LeaseKeys;
import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * THE disk pools of a server (design 2.3): a pool judged and previewed before anything is touched, made as ordered,
 * re-entrant steps over the privileged helper's pool arms with its journal written before each step, finished or taken
 * apart after a restart or a power cut by that journal and the machine, and its state read back from the machine.
 *
 * AIDEV-NOTE: the truth is the machine's: every step's arm asks it whether the step is done already, a settle decides
 * by DiskPoolSteps.decide over what the machine holds now, and a pool's state and its parts' are what pool-read last
 * said (observe), never what an operation assumed it made. One lease per pool: a making, a settle and a later change of
 * the same pool never interleave, here or on a rival controller. A making that fails while the server answers takes
 * itself apart at once; one whose server stops answering (a power cut) leaves its journal, and the storage sweep's
 * next contact settles it.
 *
 * AIDEV-NOTE: seams for the next wave: the watcher builds part {@code n} with the same two steps a making runs
 * ({@code PART n}, then {@code EXTEND n}) through {@link #forward}; adding, replacing and growing are further journal
 * operations beside {@link Work#MAKE} with their own step lists; the stored parts carry every planned part, built or
 * not.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DiskPools {

    /** The part and journal sizes of a real pool: parts of {@link DiskPoolPlanner#PART_GIB}, journals of 1 GiB. */
    public static final Sizing STANDARD = new Sizing(DiskPoolPlanner.PART_GIB * 1024, 1024);

    /** How many parts a new pool builds before its files arrive; the watcher keeps as many ahead later. */
    public static final int BUILT_AHEAD = 2;

    /** Where a pool's filesystem is mounted: {@code /srv/pool/<name>}, as the helper's {@code POOL_MOUNTS} says. */
    public static final String MOUNTS = "/srv/pool";

    /**
     * What a pool may be called, as the helper's {@code pool_name} spells it: the {@code hoh-<name>-p<part>} of its
     * arrays and the {@code hoh_<name>} of its volume group stay unambiguous.
     */
    public static final String NAME_RULE = "^[a-z][a-z0-9]{0,15}$";

    private static final Pattern NAME = Pattern.compile(NAME_RULE);

    private static final LeaseKeys KEYS = LeaseKeys.declare(HohenheimIds.id("disk_pool"), "hohenheim_disk_pool_");

    private static final long MIB = 1024L * 1024;

    private static final long GIB = 1024L * MIB;

    /** How long one helper arm may take: a claim cuts a disk, a volume's making formats it. */
    private static final long ARM_SECONDS = 600;

    /** The read line of a server's pool, followed by its name. */
    public static final String READ_LINE = "pool ";

    /**
     * The name a read asks the helper of when the request names no valid pool: what the fast volume group holds is
     * read the same, and a pool of this name, if one exists, is only read.
     */
    private static final String PROBE = "probe";

    /** A pool's state. */
    public enum State {

        /** An operation makes it; its journal says how far. */
        MAKING,

        /** Its filesystem is mounted where it belongs. */
        READY,

        /** It exists and its filesystem is not mounted: its arrays did not come up, or its mount failed. */
        NOT_MOUNTED,

        /** What an operation made of it is being taken apart. */
        TAKING_APART;

        /** @return the stored token */
        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }

        /** @return the state a stored token names, null for one this build does not know */
        public static @Nullable State ofToken(@Nullable String token) {
            for (State state : values()) {
                if (state.token().equals(token)) {
                    return state;
                }
            }
            return null;
        }
    }

    /** A drive's role in a pool. */
    public enum Role {

        /** A member of the pool's parts. */
        MEMBER;

        /** @return the stored token */
        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }
    }

    /** What a journal's operation does. */
    public enum Work {

        /** A new pool made (design 2.3 A). */
        MAKE;

        /** @return the stored token */
        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * The sizes a pool is laid out with.
     *
     * @param partMib    the height of a part at most, on each member
     * @param journalMib the size of each part's write journal
     */
    public record Sizing(long partMib, long journalMib) {
    }

    /**
     * What a caller asks for.
     *
     * @param name      the pool's name
     * @param drives    its drives, by serial
     * @param confirmed the drives that hold something which the caller names to have them erased
     */
    public record Request(@NonNull String name, @NonNull List<String> drives, @NonNull List<String> confirmed) {
    }

    /** What a making reports between its steps, and whether its caller asked it to stop. */
    public interface Progress {

        /** A progress that reports nowhere and is never stopped: a settle's. */
        Progress NONE = new Progress() {
            @Override
            public void stepDone(DiskPoolSteps.@NonNull Stage stage, @NonNull Microcopy words) {
            }

            @Override
            public boolean stopRequested() {
                return false;
            }
        };

        /** One stage of the run is done, in words: called once per stage, in their order. */
        void stepDone(DiskPoolSteps.@NonNull Stage stage, @NonNull Microcopy words);

        /** @return whether the caller asked the making to stop; it is then taken apart */
        boolean stopRequested();
    }

    /**
     * A request judged before anything is touched: the plan the preview shows and every reason it is refused.
     *
     * @param plan         the planner's layout of the drives
     * @param drives       the drives it was laid out from, by serial and size
     * @param refusals     every reason the pool is not made, empty when it is
     * @param built        how many parts the making builds
     * @param journalBytes what the built parts' journals take of the fast volume group now
     * @param fastFree     what is free there, null when it was not read
     */
    public record Judged(DiskPoolPlanner.@NonNull Plan plan, @NonNull List<DiskPoolPlanner.Drive> drives,
                         @NonNull List<Microcopy> refusals, int built, long journalBytes, @Nullable Long fastFree) {

        /** @return whether the pool is not made */
        public boolean refused() {
            return !this.refusals.isEmpty();
        }
    }

    /**
     * A pool made.
     *
     * @param pool  its row
     * @param words what the making says
     */
    public record Made(@NonNull Row pool, @NonNull Microcopy words) {
    }

    private final @NonNull Sizing sizing;

    public DiskPools() {
        this(STANDARD);
    }

    /** @param sizing the part and journal sizes: {@link #STANDARD}, or smaller for a drill on small virtual disks */
    public DiskPools(@NonNull Sizing sizing) {
        this.sizing = sizing;
    }

    // -- judging --------------------------------------------------------------------------------------------------

    /**
     * Judges a request from what the server's rows and its machine say, touching nothing.
     *
     * @param machine what the helper's {@code pool-read} said now, null when it could not be read
     * @param helper  why it could not be read, in words; null when it was
     */
    public @NonNull Judged judge(@NonNull Row server, @NonNull Request request, @Nullable PoolMachine machine,
                                 @Nullable Microcopy helper) {
        int serverId = server.get(HostModel.ID);
        List<Microcopy> refusals = new ArrayList<>();
        if (machine == null) {
            refusals.add(helper != null ? helper : words("pool_helper_unanswered").withArg("detail", "-"));
        }
        String name = request.name();
        if (!NAME.matcher(name).matches()) {
            refusals.add(words("pool_name_invalid").withArg("name", name));
        } else if (Models.get(DiskPoolModel.class).findNamed(serverId, name) != null) {
            refusals.add(words("pool_name_in_use").withArg("name", name));
        } else {
            for (StorageAreas.Area area : StorageAreas.of(server)) {
                if (area.root().equals(mountOf(name))) {
                    refusals.add(words("pool_name_in_use").withArg("name", name));
                }
            }
        }
        Map<String, Row> rows = new LinkedHashMap<>();
        for (Row drive : Models.get(HostDriveModel.class).findByServerId(serverId)) {
            if (drive.get(HostDriveModel.SERIAL) instanceof String serial) {
                rows.put(serial, drive);
            }
        }
        Set<String> seen = new LinkedHashSet<>();
        List<DiskPoolPlanner.Drive> drives = new ArrayList<>();
        for (String serial : request.drives()) {
            if (!seen.add(serial)) {
                refusals.add(words("pool_drive_twice").withArg("serial", serial));
                continue;
            }
            Row row = rows.get(serial);
            PoolMachine.Disk disk = machine == null ? null : machine.disks().get(serial);
            if (row == null || row.get(HostDriveModel.MISSING_SINCE) != null || machine != null && disk == null) {
                refusals.add(words("pool_drive_unknown").withArg("serial", serial).withArg("server", nameOf(server)));
                continue;
            }
            if (!Boolean.TRUE.equals(row.get(HostDriveModel.POOL_ALLOWED))) {
                refusals.add(words("pool_drive_not_allowed").withArg("serial", serial));
            }
            refusals.addAll(holdings(server, row, serial, request.confirmed()));
            long size = disk != null ? disk.sizeBytes()
                : Objects.requireNonNullElse(row.get(HostDriveModel.SIZE_BYTES), 0L);
            drives.add(new DiskPoolPlanner.Drive(serial, size));
        }
        DiskPoolPlanner.Plan plan = DiskPoolPlanner.plan(drives, this.sizing.partMib());
        if (plan.refusal() != null) {
            refusals.add(plan.refusal());
        }
        int built = Math.min(BUILT_AHEAD, plan.parts().size());
        long journalBytes = built * this.sizing.journalMib() * MIB;
        Long fastFree = machine == null ? null : machine.fastFree();
        if (machine != null && machine.fastSize() == null) {
            refusals.add(words("pool_fast_missing").withArg("server", nameOf(server)));
        } else if (fastFree != null && fastFree < journalBytes) {
            refusals.add(words("pool_fast_short").withArg("needed", journalBytes).withArg("free", fastFree));
        }
        return new Judged(plan, List.copyOf(drives), List.copyOf(refusals), built, journalBytes, fastFree);
    }

    /**
     * Previews a pool: the request judged against the server's machine read now, nothing touched.
     *
     * @return what the plan screen and the tool say: the plan, or every reason it is refused
     */
    public @NonNull Microcopy preview(@NonNull Row server, @NonNull Request request, @NonNull HostShell shell) {
        refreshDrives(server, shell);
        Read read = read(shell, NAME.matcher(request.name()).matches() ? request.name() : null);
        Judged judged = judge(server, request, read.machine(), read.refusal());
        return judged.refused() ? words("pool_preview_refused").withArg("name", request.name())
            .withArg("refusals", sentences(judged.refusals())) : previewWords(request.name(), judged);
    }

    /** @return what a plan that is made says: usable, protection, what waits and why, and the fast drives' share */
    @NonNull Microcopy previewWords(@NonNull String name, @NonNull Judged judged) {
        long protection = 0;
        for (DiskPoolPlanner.Slice slice : judged.plan().planned()) {
            protection += slice.heightGib() * DiskPoolPlanner.PROTECTION;
        }
        Microcopy waiting = judged.plan().waiting().isEmpty() ? words("pool_preview_nothing_waits")
            : sentences(judged.plan().waiting());
        return words("pool_preview").withArg("name", name).withArg("usable", judged.plan().usableGib() * GIB)
            .withArg("protection", protection * GIB).withArg("waiting", waiting)
            .withArg("now", judged.journalBytes())
            .withArg("all", judged.plan().parts().size() * this.sizing.journalMib() * MIB)
            .withArg("parts", judged.plan().parts().size()).withArg("built", judged.built());
    }

    // -- making ---------------------------------------------------------------------------------------------------

    /**
     * Makes a pool: judged first, every refusal said before anything is touched; then its rows and journal written and
     * its steps run, each recorded before it acts.
     *
     * @throws Violations every refusal, the pool being busy, or the making's failure: taken apart when the server
     *                    answered, left to the journal when it stopped answering
     */
    public @NonNull Made make(@NonNull Row server, @NonNull Request request, @NonNull HostShell shell,
                              @NonNull Progress progress) {
        if (!NAME.matcher(request.name()).matches()) {
            throw Violations.ofForm(words("pool_name_invalid").withArg("name", request.name()));
        }
        Lease lease = leases().acquireReentrant(keyOf(server, request.name()), 0);
        if (lease == null) {
            throw Violations.ofForm(words("pool_busy").withArg("name", request.name()));
        }
        try {
            refreshDrives(server, shell);
            Read read = read(shell, request.name());
            Judged judged = judge(server, request, read.machine(), read.refusal());
            if (judged.refused()) {
                throw Violations.ofForm(sentences(judged.refusals()));
            }
            // The pool's rows and its journal in one transaction: a pool without its journal would read as made.
            Row[] written = Models.get(DiskPoolModel.class).getResolvedDatasource().inTransaction(() -> {
                Row pool = record(server, request, judged);
                Row journal = Models.get(DiskPoolJournalModel.class).createEmptyRow();
                journal.set(DiskPoolJournalModel.POOL_ID, pool.get(DiskPoolModel.ID));
                journal.set(DiskPoolJournalModel.OPERATION, Work.MAKE.token());
                journal.set(DiskPoolJournalModel.PHASE, DiskPoolSteps.Phase.FORWARD.token());
                journal.set(DiskPoolJournalModel.STEP, DiskPoolSteps.making(judged.built()).get(0).token());
                journal.set(DiskPoolJournalModel.PLAN, this.planText(request, judged));
                journal.set(DiskPoolJournalModel.BEFORE, Objects.requireNonNull(read.output()));
                Models.get(DiskPoolJournalModel.class).save(journal);
                return new Row[] {pool, journal};
            });
            Row pool = written[0];
            Row journal = written[1];
            return this.forward(server, pool, journal, DiskPoolSteps.making(judged.built()), shell, progress);
        } finally {
            lease.release();
        }
    }

    /**
     * Runs {@code steps} of a pool's journal in order, the journal written before each acts; a failure takes the pool
     * apart when the server still answers, and leaves the journal for the next settle when it does not.
     */
    @NonNull Made forward(@NonNull Row server, @NonNull Row pool, @NonNull Row journal,
                          @NonNull List<DiskPoolSteps.Step> steps, @NonNull HostShell shell,
                          @NonNull Progress progress) {
        String name = pool.get(DiskPoolModel.NAME);
        Planned planned = planned(journal);
        try {
            for (DiskPoolSteps.Step step : steps) {
                if (progress.stopRequested()) {
                    throw new IllegalStateException("its caller asked it to stop");
                }
                journal.set(DiskPoolJournalModel.STEP, step.token());
                journal.set(DiskPoolJournalModel.ABOUT, about(name, step, planned));
                Models.get(DiskPoolJournalModel.class).save(journal);
                Microcopy done = this.run(server, pool, step, planned, shell);
                if (DiskPoolSteps.closesStage(steps, step)) {
                    progress.stepDone(step.kind().stage(), done);
                }
            }
        } catch (RuntimeException failed) {
            if (!answers(shell)) {
                Blast.log("POOLS: the making of", name, "on", nameOf(server), "stopped at", journal.get(
                    DiskPoolJournalModel.STEP), "while the server stopped answering; its journal settles it -",
                    failed.getMessage());
                throw Violations.ofForm(words("pool_failed_waiting").withArg("name", name)
                    .withArg("server", nameOf(server)));
            }
            Blast.log("POOLS: the making of", name, "on", nameOf(server), "failed at", journal.get(
                DiskPoolJournalModel.STEP), "; taking it apart -", failed.getMessage());
            try {
                this.takeApart(server, pool, journal, shell);
            } catch (RuntimeException stuck) {
                Blast.log("POOLS: could not take apart", name, "on", nameOf(server), "; its journal settles it -",
                    stuck.getMessage());
                throw Violations.ofForm(words("pool_failed_stuck").withArg("name", name)
                    .withArg("server", nameOf(server)).withArg("error", Microcopy.literal(Objects.toString(
                        failed.getMessage(), failed.getClass().getSimpleName()))));
            }
            throw Violations.ofForm(words("pool_failed_undone").withArg("name", name)
                .withArg("error", failed instanceof Violations refused ? wordsOf(refused)
                    : Microcopy.literal(Objects.toString(failed.getMessage(), failed.getClass().getSimpleName()))));
        }
        Models.get(DiskPoolJournalModel.class).delete(journal);
        Row made = observeOne(server, Objects.requireNonNull(Models.get(DiskPoolModel.class)
            .findById(pool.get(DiskPoolModel.ID))), shell);
        Long built = made.get(DiskPoolModel.BUILT_BYTES);
        return new Made(made, words("pool_made").withArg("name", name).withArg("server", nameOf(server))
            .withArg("usable", built == null ? 0L : built).withArg("mount", made.get(DiskPoolModel.MOUNT_POINT)));
    }

    /** Runs one step through the helper; every arm asks the machine first, so a repeated step changes nothing. */
    private @NonNull Microcopy run(@NonNull Row server, @NonNull Row pool, DiskPoolSteps.@NonNull Step step,
                                   @NonNull Planned planned, @NonNull HostShell shell) {
        String name = pool.get(DiskPoolModel.NAME);
        String mount = pool.get(DiskPoolModel.MOUNT_POINT);
        switch (step.kind()) {
            case CLAIM -> {
                for (DiskPoolPlanner.Layout layout : planned.plan().layouts()) {
                    List<String> args = new ArrayList<>(List.of(name, layout.drive()));
                    for (DiskPoolPlanner.Part part : planned.plan().parts()) {
                        if (layout.parts().contains(part.number())) {
                            args.add(part.number() + ":" + part.loMib() + ":" + part.heightMib());
                        }
                    }
                    arm(shell, PrivilegedHelper.Verb.POOL_CLAIM, args.toArray(String[]::new));
                }
                return words("pool_step_claimed").withArg("count", planned.plan().layouts().size())
                    .withArg("parts", planned.plan().parts().size());
            }
            case PART -> {
                DiskPoolPlanner.Part part = planned.plan().parts().get(step.part() - 1);
                arm(shell, PrivilegedHelper.Verb.POOL_JOURNAL, name, "make", String.valueOf(part.number()),
                    String.valueOf(planned.journalMib()));
                List<String> args = new ArrayList<>(List.of(name, "make", String.valueOf(part.number())));
                args.addAll(part.members());
                arm(shell, PrivilegedHelper.Verb.POOL_PART, args.toArray(String[]::new));
                return words("pool_step_part").withArg("number", part.number())
                    .withArg("members", part.members().size());
            }
            case VOLUME -> {
                arm(shell, PrivilegedHelper.Verb.POOL_VOLUME, name, "make", "1");
                return words("pool_step_volume").withArg("mount", mount);
            }
            case EXTEND -> {
                arm(shell, PrivilegedHelper.Verb.POOL_VOLUME, name, "extend", String.valueOf(step.part()));
                return words("pool_step_extended").withArg("number", step.part());
            }
            case REGISTER -> {
                StorageAreas.Area area = null;
                for (StorageAreas.Area known : StorageAreas.of(server)) {
                    if (known.root().equals(mount)) {
                        area = known;
                    }
                }
                if (area == null) {
                    area = StorageAreas.register(server, name, mount, shell);
                }
                return words("pool_step_registered").withArg("area", area.words());
            }
        }
        throw new IllegalStateException("no step " + step);
    }

    /**
     * Takes apart what a pool's operation made, last made first, and forgets the pool: its area given up, its volume,
     * arrays and journals removed, and every drive it cut given back empty; a drive it never cut keeps what it holds.
     * The layout is the pool's stored parts, every planned one, so it is the same however far the making came.
     *
     * AIDEV-NOTE: the seam "take a pool apart on request" of the next wave: called without a journal, it writes one
     * going back first, so a power cut in its middle is settled the same way (the drill resets between rows by it).
     *
     * @param journal the operation's journal, null for a pool no operation works on
     */
    void takeApart(@NonNull Row server, @NonNull Row pool, @Nullable Row journal, @NonNull HostShell shell) {
        String name = pool.get(DiskPoolModel.NAME);
        String mount = pool.get(DiskPoolModel.MOUNT_POINT);
        Row undo = journal;
        if (undo == null) {
            undo = Models.get(DiskPoolJournalModel.class).createEmptyRow();
            undo.set(DiskPoolJournalModel.POOL_ID, pool.get(DiskPoolModel.ID));
            undo.set(DiskPoolJournalModel.OPERATION, Work.MAKE.token());
            undo.set(DiskPoolJournalModel.STEP, DiskPoolSteps.making(1).get(0).token());
            undo.set(DiskPoolJournalModel.PLAN, "{}");
        }
        undo.set(DiskPoolJournalModel.PHASE, DiskPoolSteps.Phase.UNDO.token());
        undo.set(DiskPoolJournalModel.ABOUT, "take apart hoh_" + name + " and every hoh-" + name + "-p array");
        Models.get(DiskPoolJournalModel.class).save(undo);
        pool.set(DiskPoolModel.STATE, State.TAKING_APART.token());
        Models.get(DiskPoolModel.class).save(pool);
        for (StorageAreas.Area area : StorageAreas.of(server)) {
            if (area.root().equals(mount)) {
                StorageAreas.unregister(server, mount);
            }
        }
        arm(shell, PrivilegedHelper.Verb.POOL_VOLUME, name, "remove");
        PoolMachine machine = Objects.requireNonNull(read(shell, name).machine(), "the server stopped answering");
        List<Row> parts = new ArrayList<>(Models.get(DiskPoolPartModel.class).findByPoolId(pool.get(DiskPoolModel.ID)));
        Collections.reverse(parts);
        Set<String> drives = new LinkedHashSet<>();
        for (Row part : parts) {
            int number = part.get(DiskPoolPartModel.NUMBER);
            List<String> args = new ArrayList<>(List.of(name, "remove", String.valueOf(number)));
            for (String serial : membersOf(part)) {
                drives.add(serial);
                PoolMachine.Disk disk = machine.disks().get(serial);
                if (disk != null && disk.partitions().containsValue("hoh-" + name + "-p" + number)) {
                    args.add(serial);
                }
            }
            arm(shell, PrivilegedHelper.Verb.POOL_PART, args.toArray(String[]::new));
            if (machine.fastSize() != null) {
                arm(shell, PrivilegedHelper.Verb.POOL_JOURNAL, name, "remove", String.valueOf(number));
            }
        }
        List<String> released = new ArrayList<>(drives);
        Collections.sort(released);
        for (String serial : released) {
            if (machine.disks().containsKey(serial)) {
                arm(shell, PrivilegedHelper.Verb.POOL_CLAIM, name, serial, "release");
            }
        }
        forget(pool);
        Blast.log("POOLS: took apart", name, "on", nameOf(server));
    }

    /** @return a stored part's members, by serial */
    private static @NonNull List<String> membersOf(@NonNull Row part) {
        List<String> members = new ArrayList<>();
        if (Zenit.DRY.parseJsonTree(part.get(DiskPoolPartModel.MEMBERS)) instanceof List<?> listed) {
            for (Object serial : listed) {
                members.add(String.valueOf(serial));
            }
        }
        return members;
    }

    /** Records the server's drives as its helper's inventory reads them now, so a judgement stands on fresh facts. */
    private static void refreshDrives(@NonNull Row server, @NonNull HostShell shell) {
        HostShell.Result result = shell.run(HostDrives.lines(shell));
        List<HostDrives.Listed> listed = HostDrives.parse(result.text(), result.exitCode());
        if (listed != null) {
            HostDrives.record(server, new HostStorage.Read(Map.of(), listed), Now.instant());
        }
    }

    // -- coming back ----------------------------------------------------------------------------------------------

    /**
     * Settles every pool of a server an operation left in its middle (a restart of Hohenheim or of the server, a power
     * cut): by its journal and what the machine holds now, each is finished or taken apart; a pool another holder
     * works on, or a server that does not answer, waits for the next call.
     *
     * AIDEV-NOTE: a making that is finished runs ALL its steps again, never only those from the journal's step on:
     * every arm asks the machine first, so a done step changes nothing, and a part built before the cut may not have
     * been assembled by the boot (its journal volume came after its members), which only its own step assembles again.
     *
     * @return what each settled pool says
     */
    public @NonNull List<Microcopy> settle(@NonNull Row server, @NonNull HostShell shell) {
        List<Microcopy> settled = new ArrayList<>();
        int serverId = server.get(HostModel.ID);
        for (Row pool : Models.get(DiskPoolModel.class).findByServerId(serverId)) {
            Row journal = Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID));
            if (journal == null || !leases().canAcquireHere()) {
                continue;
            }
            String name = pool.get(DiskPoolModel.NAME);
            Lease lease = leases().acquireReentrant(keyOf(server, name), 0);
            if (lease == null) {
                continue;
            }
            try {
                PoolMachine machine = read(shell, name).machine();
                if (machine == null) {
                    continue;
                }
                boolean forward = DiskPoolSteps.Phase.ofToken(journal.get(DiskPoolJournalModel.PHASE))
                    == DiskPoolSteps.Phase.FORWARD;
                Planned planned = forward ? planned(journal) : null;
                DiskPoolSteps.Decision decision = DiskPoolSteps.decide(journal.get(DiskPoolJournalModel.PHASE),
                    journal.get(DiskPoolJournalModel.STEP), planned == null ? List.of() : planned.serials(),
                    machine.disks().keySet());
                Blast.log("POOLS: settling the operation on", name, "on", nameOf(server), "at", journal.get(
                    DiskPoolJournalModel.STEP), "->", decision);
                if (decision == DiskPoolSteps.Decision.FINISH && planned != null) {
                    settled.add(this.forward(server, pool, journal, DiskPoolSteps.making(planned.built()), shell,
                        Progress.NONE).words());
                } else {
                    this.takeApart(server, pool, journal, shell);
                    settled.add(words("pool_settled_taken_apart").withArg("name", name)
                        .withArg("server", nameOf(server)));
                }
            } catch (Violations failed) {
                settled.add(wordsOf(failed));
            } catch (RuntimeException stuck) {
                // One pool that could not be settled (its helper failed while the server answers) leaves the others
                // to be settled; its journal stays for the next contact.
                Blast.log("POOLS: could not settle", name, "on", nameOf(server), "-", stuck.getMessage());
                settled.add(words("pool_failed_stuck").withArg("name", name).withArg("server", nameOf(server))
                    .withArg("error", Microcopy.literal(Objects.toString(stuck.getMessage(),
                        stuck.getClass().getSimpleName()))));
            } finally {
                lease.release();
            }
        }
        return settled;
    }

    /**
     * What the storage sweep asks of a server on every contact: its interrupted pools settled, then every pool's
     * state and its parts' read back from the machine; a server without pools is asked nothing.
     */
    public static void observe(@NonNull Row server) {
        if (Models.get(DiskPoolModel.class).findByServerId(server.get(HostModel.ID)).isEmpty()) {
            return;
        }
        HostShell shell = HostShell.forHost(server);
        try {
            DiskPools pools = new DiskPools();
            pools.settle(server, shell);
            for (Row pool : Models.get(DiskPoolModel.class).findByServerId(server.get(HostModel.ID))) {
                if (Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID)) == null) {
                    pools.observeOne(server, pool, shell);
                }
            }
        } catch (RuntimeException unread) {
            Blast.log("POOLS: could not read the pools of", nameOf(server), "-", unread.getMessage());
        }
    }

    /** Reads one pool back from the machine and records what it holds: the pool's state and size, each part's. */
    @NonNull Row observeOne(@NonNull Row server, @NonNull Row pool, @NonNull HostShell shell) {
        PoolMachine machine = read(shell, pool.get(DiskPoolModel.NAME)).machine();
        if (machine == null) {
            return pool;
        }
        String name = pool.get(DiskPoolModel.NAME);
        DiskPoolPartModel parts = Models.get(DiskPoolPartModel.class);
        for (Row part : parts.findByPoolId(pool.get(DiskPoolModel.ID))) {
            int number = part.get(DiskPoolPartModel.NUMBER);
            PoolMachine.Array array = machine.arrays().get(number);
            String journal = "hoh-" + name + "-j" + number;
            part.set(DiskPoolPartModel.BUILT, array != null);
            part.set(DiskPoolPartModel.STATE, array == null ? null : array.degraded() > 0 ? "degraded"
                : array.state());
            part.set(DiskPoolPartModel.SYNC, array == null ? null : array.sync());
            part.set(DiskPoolPartModel.JOURNAL_VOLUME, machine.journals().containsKey(journal) ? journal : null);
            parts.save(part);
        }
        pool.set(DiskPoolModel.STATE, (machine.mounted() && Objects.equals(machine.mount(),
            pool.get(DiskPoolModel.MOUNT_POINT)) ? State.READY : State.NOT_MOUNTED).token());
        pool.set(DiskPoolModel.BUILT_BYTES, machine.groupSize());
        pool.set(DiskPoolModel.READ_AT, Now.instant());
        Models.get(DiskPoolModel.class).save(pool);
        return pool;
    }

    // -- reading --------------------------------------------------------------------------------------------------

    /**
     * What the helper's pool-read said.
     *
     * @param machine what it holds of the pool, null when it could not be read
     * @param output  the printed text, null when it could not be read
     * @param refusal why it could not be read, in words; null when it was
     */
    public record Read(@Nullable PoolMachine machine, @Nullable String output, @Nullable Microcopy refusal) {
    }

    /** @param name the pool's name, null for one that has none yet a read can name (an invalid one) */
    public static @NonNull Read read(@NonNull HostShell shell, @Nullable String name) {
        HostShell.Result result = shell.run(PrivilegedHelper.pool(shell, PrivilegedHelper.Verb.POOL_READ,
            name == null ? PROBE : name), ARM_SECONDS);
        if (!result.ok()) {
            String text = result.text();
            boolean old = text.contains(PrivilegedHelper.TOO_OLD) || text.contains(PrivilegedHelper.MISSING);
            return new Read(null, null, old
                ? words("pool_helper_needed").withArg("version", PrivilegedHelper.VERSION)
                : words("pool_helper_unanswered").withArg("detail", Microcopy.literal(text)));
        }
        return new Read(PoolMachine.parse(result.text()), result.text(), null);
    }

    /**
     * The read lines of servers' pools: one per pool, where it is mounted, its state, built and planned size and its
     * parts; two queries however many pools and parts there are.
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
        List<Row> pools = Models.get(DiskPoolModel.class).find().where(DiskPoolModel.SERVER_ID.in(ids)).all();
        if (pools.isEmpty()) {
            return lines;
        }
        List<Integer> poolIds = new ArrayList<>();
        for (Row pool : pools) {
            poolIds.add(pool.get(DiskPoolModel.ID));
        }
        Map<Integer, List<Row>> partsOf = new LinkedHashMap<>();
        for (Row part : Models.get(DiskPoolPartModel.class).find().where(DiskPoolPartModel.POOL_ID.in(poolIds))
                .orderBy(DiskPoolPartModel.NUMBER, be.elevenways.zenit.common.orm.query.SortOrder.ASC).all()) {
            partsOf.computeIfAbsent(part.get(DiskPoolPartModel.POOL_ID), unused -> new ArrayList<>()).add(part);
        }
        LocaleChain locales = access.getLocales();
        MessageResolver resolver = access.getMessageResolver();
        for (Row pool : pools) {
            lines.computeIfAbsent(String.valueOf((Object) pool.get(DiskPoolModel.SERVER_ID)),
                unused -> new ArrayList<>()).add(new RecordReadLines.Line(READ_LINE + pool.get(DiskPoolModel.NAME),
                    words(pool, partsOf.getOrDefault(pool.get(DiskPoolModel.ID), List.of())).resolve(locales,
                        resolver)));
        }
        return lines;
    }

    /** @return one pool as a read says it */
    public static @NonNull Microcopy words(@NonNull Row pool, @NonNull List<Row> parts) {
        List<Microcopy> built = new ArrayList<>();
        int waiting = 0;
        for (Row part : parts) {
            if (Boolean.TRUE.equals(part.get(DiskPoolPartModel.BUILT))) {
                String sync = part.get(DiskPoolPartModel.SYNC);
                built.add(words(sync == null ? "pool_read_part" : "pool_read_part_sync")
                    .withArg("number", (int) part.get(DiskPoolPartModel.NUMBER))
                    .withArg("state", Objects.toString(part.get(DiskPoolPartModel.STATE), "-"))
                    .withArg("sync", Objects.toString(sync, "")));
            } else {
                waiting++;
            }
        }
        State state = State.ofToken(pool.get(DiskPoolModel.STATE));
        Long size = pool.get(DiskPoolModel.BUILT_BYTES);
        Long planned = pool.get(DiskPoolModel.PLANNED_BYTES);
        return words("pool_read_line").withArg("mount", pool.get(DiskPoolModel.MOUNT_POINT))
            .withArg("state", words("pool_state_" + (state == null ? "unknown" : state.token())))
            .withArg("built", size == null ? 0L : size).withArg("planned", planned == null ? 0L : planned)
            .withArg("parts", built.isEmpty() ? words("pool_read_no_parts") : Microcopy.list(built))
            .withArg("waiting", waiting);
    }

    // -- the pool's records ---------------------------------------------------------------------------------------

    /** Writes a pool about to be made: its row, every planned part and its drives' role. */
    private @NonNull Row record(@NonNull Row server, @NonNull Request request, @NonNull Judged judged) {
        Instant now = Now.instant();
        DiskPoolModel pools = Models.get(DiskPoolModel.class);
        Row pool = pools.createEmptyRow();
        pool.set(DiskPoolModel.SERVER_ID, server.get(HostModel.ID));
        pool.set(DiskPoolModel.NAME, request.name());
        pool.set(DiskPoolModel.MOUNT_POINT, mountOf(request.name()));
        pool.set(DiskPoolModel.STATE, State.MAKING.token());
        pool.set(DiskPoolModel.PLANNED_BYTES, judged.plan().usableGib() * GIB);
        pool.set(DiskPoolModel.BUILT_BYTES, 0L);
        pool.set(DiskPoolModel.PART_MIB, this.sizing.partMib());
        pool.set(DiskPoolModel.JOURNAL_MIB, this.sizing.journalMib());
        pool.set(DiskPoolModel.READ_AT, now);
        pools.save(pool);
        int poolId = pool.get(DiskPoolModel.ID);
        DiskPoolPartModel parts = Models.get(DiskPoolPartModel.class);
        for (DiskPoolPlanner.Part part : judged.plan().parts()) {
            DiskPoolPlanner.Slice slice = sliceOf(judged.plan(), part);
            Row row = parts.createEmptyRow();
            row.set(DiskPoolPartModel.POOL_ID, poolId);
            row.set(DiskPoolPartModel.NUMBER, part.number());
            row.set(DiskPoolPartModel.SLICE_LO_GIB, slice.loGib());
            row.set(DiskPoolPartModel.SLICE_HI_GIB, slice.hiGib());
            row.set(DiskPoolPartModel.LO_MIB, part.loMib());
            row.set(DiskPoolPartModel.HI_MIB, part.hiMib());
            row.set(DiskPoolPartModel.MEMBERS, Zenit.DRY.toJson(part.members()));
            row.set(DiskPoolPartModel.BUILT, false);
            parts.save(row);
        }
        Models.get(HostDriveModel.class).find().where(HostDriveModel.SERVER_ID.eq(server.get(HostModel.ID)))
            .where(HostDriveModel.SERIAL.in(request.drives())).assign(HostDriveModel.POOL_ID, poolId)
            .assign(HostDriveModel.POOL_ROLE, Role.MEMBER.token()).updateAll();
        return pool;
    }

    /** Forgets a pool taken apart, in one transaction: its drives' role, its parts and journal with its row. */
    private static void forget(@NonNull Row pool) {
        int poolId = pool.get(DiskPoolModel.ID);
        Models.get(DiskPoolModel.class).getResolvedDatasource().inTransaction(() -> {
            Models.get(HostDriveModel.class).find().where(HostDriveModel.POOL_ID.eq(poolId))
                .assign(HostDriveModel.POOL_ID, null).assign(HostDriveModel.POOL_ROLE, null).updateAll();
            Models.get(DiskPoolJournalModel.class).find().where(DiskPoolJournalModel.POOL_ID.eq(poolId)).delete();
            Models.get(DiskPoolPartModel.class).find().where(DiskPoolPartModel.POOL_ID.eq(poolId)).delete();
            Models.get(DiskPoolModel.class).find().where(DiskPoolModel.ID.eq(poolId)).delete();
            return null;
        });
    }

    /**
     * A journal's plan read back: the planner asked again with the drives and sizes it was written with, the one
     * rule, so the layout a settle follows is the one the making followed.
     *
     * @param plan       the layout
     * @param serials    the plan's drives
     * @param built      how many parts the making builds
     * @param journalMib each part's journal size
     */
    record Planned(DiskPoolPlanner.@NonNull Plan plan, @NonNull List<String> serials, int built, long journalMib) {
    }

    /** @return the whole plan as the journal keeps it: the drives by serial and size, the names confirmed, the sizes */
    private @NonNull String planText(@NonNull Request request, @NonNull Judged judged) {
        List<Map<String, Object>> drives = new ArrayList<>();
        for (DiskPoolPlanner.Drive drive : judged.drives()) {
            drives.add(Map.of("serial", drive.id(), "size", drive.sizeBytes()));
        }
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("drives", drives);
        plan.put("confirmed", request.confirmed());
        plan.put("part_mib", this.sizing.partMib());
        plan.put("journal_mib", this.sizing.journalMib());
        plan.put("built", judged.built());
        return Zenit.DRY.toJson(plan);
    }

    /** @return what refused, as sentences */
    private static @NonNull Microcopy wordsOf(@NonNull Violations violations) {
        List<Microcopy> said = new ArrayList<>();
        for (Violation violation : violations.all()) {
            said.add(violation.message());
        }
        return CmsMicrocopy.sentences(said);
    }

    /** @return clauses said as sentences, each closed with its stop, one after another */
    static @NonNull Microcopy sentences(@NonNull List<Microcopy> clauses) {
        List<Microcopy> said = new ArrayList<>();
        for (Microcopy clause : clauses) {
            said.add(words("pool_sentence").withArg("words", clause));
        }
        return CmsMicrocopy.sentences(said);
    }

    static @NonNull Planned planned(@NonNull Row journal) {
        Object parsed = Zenit.DRY.parseJsonTree(journal.get(DiskPoolJournalModel.PLAN));
        if (!(parsed instanceof Map<?, ?> plan) || !(plan.get("drives") instanceof List<?> drives)) {
            throw new IllegalStateException("the journal's plan cannot be read: " + journal.get(
                DiskPoolJournalModel.PLAN));
        }
        List<DiskPoolPlanner.Drive> listed = new ArrayList<>();
        List<String> serials = new ArrayList<>();
        for (Object entry : drives) {
            if (entry instanceof Map<?, ?> drive) {
                String serial = String.valueOf(drive.get("serial"));
                listed.add(new DiskPoolPlanner.Drive(serial, ((Number) drive.get("size")).longValue()));
                serials.add(serial);
            }
        }
        return new Planned(DiskPoolPlanner.plan(listed, ((Number) plan.get("part_mib")).longValue()),
            List.copyOf(serials), ((Number) plan.get("built")).intValue(),
            ((Number) plan.get("journal_mib")).longValue());
    }

    /** @return what a step is about to change, in the helper's names */
    private static @NonNull String about(@NonNull String name, DiskPoolSteps.@NonNull Step step,
                                         @NonNull Planned planned) {
        return switch (step.kind()) {
            case CLAIM -> "erase and cut " + String.join(" ", planned.serials());
            case PART -> "make hoh-" + name + "-j" + step.part() + " and hoh-" + name + "-p" + step.part() + " over "
                + String.join(" ", planned.plan().parts().get(step.part() - 1).members());
            case VOLUME -> "make hoh_" + name + "/data over hoh-" + name + "-p1, Btrfs on it, mounted at "
                + mountOf(name);
            case EXTEND -> "join hoh-" + name + "-p" + step.part() + " to hoh_" + name;
            case REGISTER -> "register " + mountOf(name) + " as a storage area";
        };
    }

    private static DiskPoolPlanner.@NonNull Slice sliceOf(DiskPoolPlanner.@NonNull Plan plan,
                                                          DiskPoolPlanner.@NonNull Part part) {
        for (DiskPoolPlanner.Slice slice : plan.planned()) {
            if (slice.loGib() * 1024 <= part.loMib() && part.hiMib() <= slice.hiGib() * 1024) {
                return slice;
            }
        }
        throw new IllegalStateException("part " + part.number() + " lies in no planned slice");
    }

    /** @return the refusals of a drive that holds something: never its system or another pool, else unless named */
    private static @NonNull List<Microcopy> holdings(@NonNull Row server, @NonNull Row drive, @NonNull String serial,
                                                     @NonNull List<String> confirmed) {
        String stored = drive.get(HostDriveModel.HOLDS);
        if (stored == null) {
            return List.of(words("pool_drive_unread").withArg("serial", serial));
        }
        List<HostDrives.Holding> holds = HostDrives.holdsOf(stored);
        if (holds.isEmpty()) {
            return List.of();
        }
        Microcopy said = HostDrives.holds(server, drive, StorageAreas.of(server));
        for (HostDrives.Holding holding : holds) {
            if (holding.kind() == HostDrives.Holds.SYSTEM || holding.kind() == HostDrives.Holds.POOL) {
                return List.of(words("pool_drive_in_use").withArg("serial", serial).withArg("holds", said));
            }
        }
        return confirmed.contains(serial) ? List.of()
            : List.of(words("pool_drive_holds").withArg("serial", serial).withArg("holds", said));
    }

    /** Runs one pool arm on the server. */
    private static @NonNull String arm(@NonNull HostShell shell, PrivilegedHelper.@NonNull Verb verb,
                                       @NonNull String... args) {
        HostShell.Result result = shell.run(PrivilegedHelper.pool(shell, verb, args), ARM_SECONDS);
        if (!result.ok()) {
            throw new IllegalStateException(verb.token() + " " + String.join(" ", args) + ": " + result.text());
        }
        return result.text();
    }

    /** @return whether the server answers at all: a failure it answered is the pool's, one it did not is the power's */
    private static boolean answers(@NonNull HostShell shell) {
        return shell.run("true").ok();
    }

    private static @NonNull String keyOf(@NonNull Row server, @NonNull String name) {
        return KEYS.key(server.get(HostModel.ID) + "_" + name);
    }

    /** @return where a pool of that name is mounted */
    public static @NonNull String mountOf(@NonNull String name) {
        return MOUNTS + "/" + name;
    }

    private static @NonNull Leases leases() {
        return Leases.of(Models.get(DiskPoolModel.class).getResolvedDatasource());
    }

    private static @NonNull String nameOf(@NonNull Row server) {
        return String.valueOf((Object) server.get(HostModel.NAME));
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.DISK_POOL.of(key);
    }
}
