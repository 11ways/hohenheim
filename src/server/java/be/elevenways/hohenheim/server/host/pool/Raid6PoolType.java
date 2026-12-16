package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.host.pool.DiskPoolPlanner;
import be.elevenways.hohenheim.model.DiskPoolJournalModel;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.DiskPoolPartModel;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostDrives;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.ProgramUse;
import be.elevenways.hohenheim.server.host.ProgramUses;
import be.elevenways.hohenheim.server.host.ServerProgram;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.StorageHealth;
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

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The RAID 6 pool (design 2.3): drives erased and cut into slices, each slice's parts md RAID 6 arrays with write
 * journals on the fast drives, one LVM volume with Btrfs over the built parts; two drives may fail.
 *
 * AIDEV-NOTE: the first type, carrying as facts what was hard-wired before types existed, with no change of
 * behaviour: its layout rule is DiskPoolPlanner's (LEAST_DRIVES, PROTECTION), its programs ProgramUses.DISK_POOLS.
 * Its mechanics still partly live where they were written, reached only through this type: DiskPools' part and
 * health helpers (healthOf, healthWords, moreWords, missingOf, the reserve's capBytes and recordOntoReserve, the
 * damage record), DiskPoolGrowth (add), DiskPoolMending (mend, the checks), every step kind and work, PoolMachine.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class Raid6PoolType implements DiskPoolType {

    public static final Identifier ID = HohenheimIds.id("raid6");

    @Override
    public @NonNull Identifier id() {
        return ID;
    }

    @Override
    public int leastDrives() {
        return DiskPoolPlanner.LEAST_DRIVES;
    }

    @Override
    public int mayFail() {
        return DiskPoolPlanner.PROTECTION;
    }

    @Override
    public int helperNeeded() {
        return PrivilegedHelper.poolNeeded();
    }

    @Override
    public boolean erasesDrives() {
        return true;
    }

    @Override
    public boolean hasPage() {
        // FO146 draws its pool's screens with its parts and reserve, which DiskPoolState does not hold: not built.
        return false;
    }

    @Override
    public boolean onKindChoice() {
        return true;
    }

    /** Its arrays report a drive gone at the heartbeat's look; md itself keeps serving meanwhile. */
    @Override
    public PrivilegedHelper.@Nullable Verb watchedThrough() {
        return null;
    }

    @Override
    public @NonNull ProgramUse programs() {
        return ProgramUses.DISK_POOLS;
    }

    @Override
    public @NonNull List<DiskPoolVerbs.Verb> verbs() {
        return List.of(DiskPoolVerbs.MAKE, DiskPoolVerbs.REPLACE, DiskPoolVerbs.ADD, DiskPoolVerbs.TAKE_APART,
            DiskPoolVerbs.RESERVE);
    }

    @Override
    public @NonNull List<DiskPoolSteps.Work> works() {
        return List.of(DiskPoolWorks.MAKE, DiskPoolWorks.REPLACE, DiskPoolWorks.TAKE_APART, DiskPoolWorks.ADD,
            DiskPoolWorks.ONTO_RESERVE, DiskPoolWorks.AHEAD);
    }

    @Override
    public DiskPoolSteps.@NonNull Work making() {
        return DiskPoolWorks.MAKE;
    }

    // -- making ---------------------------------------------------------------------------------------------------

    /**
     * Judges a request from what the server's rows and its machine say, touching nothing.
     *
     * @param machine what the helper's {@code pool-read} said now, null when it could not be read
     * @param helper  why it could not be read, in words; null when it was
     */
    public DiskPools.@NonNull Judged judge(@NonNull DiskPools pools, @NonNull Row server,
                                          DiskPools.@NonNull Request request, @Nullable PoolMachine machine,
                                          @Nullable Microcopy helper) {
        int serverId = server.get(HostModel.ID);
        List<Microcopy> refusals = new ArrayList<>();
        if (machine == null) {
            refusals.add(helper != null ? helper : DiskPools.words("pool_helper_unanswered").withArg("detail", "-"));
        }
        String name = request.name();
        refusals.addAll(DiskPools.nameRefusals(server, name));
        if (machine != null && !machine.foreign().isEmpty()) {
            refusals.add(DiskPools.words("pool_name_clash").withArg("name", name)
                .withArg("found", String.join(", ", machine.foreign())));
        }
        Map<String, Row> rows = DiskPools.driveRows(serverId);
        Set<String> seen = new LinkedHashSet<>();
        List<DiskPoolPlanner.Drive> drives = new ArrayList<>();
        for (String serial : request.drives()) {
            if (!seen.add(serial)) {
                refusals.add(DiskPools.words("pool_drive_twice").withArg("serial", serial));
                continue;
            }
            Long size = usableDrive(server, rows.get(serial), serial, machine, request.confirmed(), refusals);
            if (size != null) {
                drives.add(new DiskPoolPlanner.Drive(serial, size));
            }
        }
        DiskPools.Sizing sizing = pools.sizing();
        DiskPoolPlanner.Plan plan = DiskPoolPlanner.plan(drives, sizing.partMib(), sizing.unitMib());
        if (plan.refusal() != null) {
            refusals.add(plan.refusal());
        }
        int built = Math.min(DiskPools.BUILT_AHEAD, plan.parts().size());
        long journalBytes = built * sizing.journalMib() * DiskPools.MIB;
        Long fastFree = machine == null ? null : machine.fastFree();
        if (machine != null && machine.fastSize() == null) {
            refusals.add(DiskPools.words("pool_fast_missing").withArg("server", DiskPools.nameOf(server)));
        } else if (fastFree != null && fastFree < journalBytes) {
            refusals.add(DiskPools.words("pool_fast_short").withArg("needed", journalBytes).withArg("free", fastFree));
        }
        return new DiskPools.Judged(plan, List.copyOf(drives), List.copyOf(refusals), built, journalBytes, fastFree);
    }

    /**
     * Judges one drive a pool is to take: known on the server and present, allowed at install, in no pool, and empty
     * or named to be erased; each reason it may not is added to {@code refusals}.
     *
     * @return its size, null for a drive the server does not have
     */
    static @Nullable Long usableDrive(@NonNull Row server, @Nullable Row row, @NonNull String serial,
                                      @Nullable PoolMachine machine, @NonNull List<String> confirmed,
                                      @NonNull List<Microcopy> refusals) {
        PoolMachine.Disk disk = machine == null ? null : machine.disks().get(serial);
        if (row == null || row.get(HostDriveModel.MISSING_SINCE) != null || machine != null && disk == null) {
            refusals.add(DiskPools.words("pool_drive_unknown").withArg("serial", serial)
                .withArg("server", DiskPools.nameOf(server)));
            return null;
        }
        if (!Boolean.TRUE.equals(row.get(HostDriveModel.POOL_ALLOWED))) {
            refusals.add(DiskPools.words("pool_drive_not_allowed").withArg("serial", serial));
        }
        refusals.addAll(holdings(server, row, serial, confirmed));
        return disk != null ? disk.sizeBytes() : Objects.requireNonNullElse(row.get(HostDriveModel.SIZE_BYTES), 0L);
    }

    @Override
    public @NonNull Microcopy preview(@NonNull DiskPools pools, @NonNull Row server,
                                      DiskPools.@NonNull Request request, @NonNull HostShell shell) {
        DiskPools.refreshDrives(server, shell);
        ServerProgram lacking = DiskPools.missingProgram(this.programs(), shell);
        if (lacking != null) {
            return DiskPools.words("pool_preview_refused").withArg("name", request.name())
                .withArg("refusals", DiskPools.programWords(server, lacking));
        }
        DiskPools.Read read = DiskPools.read(shell, DiskPools.NAME.matcher(request.name()).matches()
            ? request.name() : null, List.of());
        DiskPools.Judged judged = this.judge(pools, server, request, read.machine(), read.refusal());
        return judged.refused() ? DiskPools.words("pool_preview_refused").withArg("name", request.name())
            .withArg("refusals", DiskPools.sentences(judged.refusals()))
            : this.previewWords(pools, request.name(), judged);
    }

    /** @return what a plan that is made says: usable, protection, what waits and why, and the fast drives' share */
    @NonNull Microcopy previewWords(@NonNull DiskPools pools, @NonNull String name, DiskPools.@NonNull Judged judged) {
        long protection = 0;
        for (DiskPoolPlanner.Slice slice : judged.plan().planned()) {
            protection += slice.heightMib() * DiskPoolPlanner.PROTECTION;
        }
        return DiskPools.words("pool_preview").withArg("name", name)
            .withArg("usable", judged.plan().usableMib() * DiskPools.MIB)
            .withArg("protection", protection * DiskPools.MIB)
            .withArg("waiting", DiskPools.waitingWords(judged.plan()))
            .withArg("now", judged.journalBytes())
            .withArg("all", judged.plan().parts().size() * pools.sizing().journalMib() * DiskPools.MIB)
            .withArg("parts", judged.plan().parts().size()).withArg("built", judged.built());
    }

    @Override
    public DiskPools.@NonNull Made make(@NonNull DiskPools pools, @NonNull Row server,
                                        DiskPools.@NonNull Request request, @NonNull HostShell shell,
                                        DiskPools.@NonNull Progress progress) {
        DiskPools.requirePrograms(server, this.programs(), shell);
        DiskPools.refreshDrives(server, shell);
        DiskPools.Read read = DiskPools.read(shell, request.name(), List.of());
        DiskPools.Judged judged = this.judge(pools, server, request, read.machine(), read.refusal());
        if (judged.refused()) {
            throw Violations.ofForm(DiskPools.sentences(judged.refusals()));
        }
        PoolMachine machine = Objects.requireNonNull(read.machine());
        // The pool's rows and its journal in one transaction: a pool without its journal would read as made.
        Row[] written = Models.get(DiskPoolModel.class).getResolvedDatasource().inTransaction(() -> {
            Row pool = this.record(pools, server, request, judged);
            Row journal = Models.get(DiskPoolJournalModel.class).createEmptyRow();
            journal.set(DiskPoolJournalModel.POOL_ID, pool.get(DiskPoolModel.ID));
            journal.set(DiskPoolJournalModel.OPERATION, DiskPoolWorks.MAKE.token());
            journal.set(DiskPoolJournalModel.PHASE, DiskPoolSteps.Phase.FORWARD.token());
            journal.set(DiskPoolJournalModel.STEP, DiskPoolWorks.making(judged.built()).get(0).token());
            journal.set(DiskPoolJournalModel.PLAN, this.planText(pools, request, judged));
            journal.set(DiskPoolJournalModel.BEFORE, DiskPools.before(machine, request.drives()));
            Models.get(DiskPoolJournalModel.class).save(journal);
            return new Row[] {pool, journal};
        });
        DiskPoolRun run = new DiskPoolRun(pools, server, written[0], written[1], shell, progress, true);
        Microcopy words = pools.forward(run, DiskPoolWorks.MAKE);
        return new DiskPools.Made(Objects.requireNonNull(Models.get(DiskPoolModel.class)
            .findById(written[0].get(DiskPoolModel.ID))), words);
    }

    /** Writes a pool about to be made: its row, every planned part with the UUID its array gets, its drives' role. */
    private @NonNull Row record(@NonNull DiskPools pools, @NonNull Row server, DiskPools.@NonNull Request request,
                                DiskPools.@NonNull Judged judged) {
        DiskPools.Sizing sizing = pools.sizing();
        Row pool = DiskPools.newPool(server, request.name(), this);
        pool.set(DiskPoolModel.PLANNED_BYTES, judged.plan().usableMib() * DiskPools.MIB);
        pool.set(DiskPoolModel.PART_MIB, sizing.partMib());
        pool.set(DiskPoolModel.JOURNAL_MIB, sizing.journalMib());
        pool.set(DiskPoolModel.UNIT_MIB, sizing.unitMib());
        Models.get(DiskPoolModel.class).save(pool);
        int poolId = pool.get(DiskPoolModel.ID);
        DiskPoolPartModel parts = Models.get(DiskPoolPartModel.class);
        for (DiskPoolPlanner.Part part : judged.plan().parts()) {
            DiskPoolPlanner.Slice slice = DiskPools.sliceOf(judged.plan(), part);
            Row row = parts.createEmptyRow();
            row.set(DiskPoolPartModel.POOL_ID, poolId);
            row.set(DiskPoolPartModel.NUMBER, part.number());
            row.set(DiskPoolPartModel.SLICE_LO_MIB, slice.loMib());
            row.set(DiskPoolPartModel.SLICE_HI_MIB, slice.hiMib());
            row.set(DiskPoolPartModel.LO_MIB, part.loMib());
            row.set(DiskPoolPartModel.HI_MIB, part.hiMib());
            row.set(DiskPoolPartModel.MEMBERS, Zenit.DRY.toJson(part.members()));
            row.set(DiskPoolPartModel.BUILT, false);
            row.set(DiskPoolPartModel.ARRAY_UUID, DiskPools.newArrayUuid());
            parts.save(row);
        }
        Models.get(HostDriveModel.class).find().where(HostDriveModel.SERVER_ID.eq(server.get(HostModel.ID)))
            .where(HostDriveModel.SERIAL.in(request.drives())).assign(HostDriveModel.POOL_ID, poolId)
            .assign(HostDriveModel.POOL_ROLE, DiskPools.Role.MEMBER.token()).updateAll();
        return pool;
    }

    /** @return the whole plan as the journal keeps it: the drives by serial and size, the names confirmed, the sizes */
    private @NonNull String planText(@NonNull DiskPools pools, DiskPools.@NonNull Request request,
                                     DiskPools.@NonNull Judged judged) {
        List<Map<String, Object>> drives = new ArrayList<>();
        for (DiskPoolPlanner.Drive drive : judged.drives()) {
            drives.add(Map.of("serial", drive.id(), "size", drive.sizeBytes()));
        }
        DiskPools.Sizing sizing = pools.sizing();
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("drives", drives);
        plan.put("confirmed", request.confirmed());
        plan.put("part_mib", sizing.partMib());
        plan.put("journal_mib", sizing.journalMib());
        plan.put("unit_mib", sizing.unitMib());
        plan.put("built", judged.built());
        return Zenit.DRY.toJson(plan);
    }

    /** @return the refusals of a drive that holds something: never its system or another pool, else unless named */
    private static @NonNull List<Microcopy> holdings(@NonNull Row server, @NonNull Row drive, @NonNull String serial,
                                                     @NonNull List<String> confirmed) {
        String stored = drive.get(HostDriveModel.HOLDS);
        if (stored == null) {
            return List.of(DiskPools.words("pool_drive_unread").withArg("serial", serial));
        }
        List<HostDrives.Holding> holds = HostDrives.holdsOf(stored);
        if (holds.isEmpty()) {
            return List.of();
        }
        Microcopy said = HostDrives.holds(server, drive, StorageAreas.of(server));
        for (HostDrives.Holding holding : holds) {
            if (holding.kind() == HostDrives.Holds.SYSTEM || holding.kind() == HostDrives.Holds.POOL) {
                return List.of(DiskPools.words("pool_drive_in_use").withArg("serial", serial).withArg("holds", said));
            }
        }
        return confirmed.contains(serial) ? List.of()
            : List.of(DiskPools.words("pool_drive_holds").withArg("serial", serial).withArg("holds", said));
    }

    // -- replacing a drive ----------------------------------------------------------------------------------------

    /**
     * Judges a replacement from the pool's rows and what its machine holds now, touching nothing: the pool ready and
     * free, the old drive one of its members, the new one allowed, present, in no pool, empty or named, and large
     * enough for every part the old one carries (the planner's rule), no built part stopped.
     *
     * @param machine what pool-read said now, null when it could not be read
     * @param helper  why it could not be read, in words
     */
    public DiskPools.@NonNull Judgement judge(@NonNull Row server, DiskPools.@NonNull Replacement asked,
                                              @Nullable PoolMachine machine, @Nullable Microcopy helper) {
        List<Microcopy> refusals = new ArrayList<>();
        int serverId = server.get(HostModel.ID);
        Row pool = DiskPools.NAME.matcher(asked.name()).matches()
            ? Models.get(DiskPoolModel.class).findNamed(serverId, asked.name()) : null;
        if (pool == null) {
            refusals.add(DiskPools.words("pool_unknown").withArg("name", asked.name())
                .withArg("server", DiskPools.nameOf(server)));
            return new DiskPools.Judgement(List.copyOf(refusals), null, null, false, List.of(), List.of());
        }
        if (machine == null) {
            refusals.add(helper != null ? helper : DiskPools.words("pool_helper_unanswered").withArg("detail", "-"));
        }
        Row journal = Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID));
        if (journal != null) {
            refusals.add(DiskPools.words("pool_busy").withArg("name", asked.name()));
        } else if (DiskPools.State.ofToken(pool.get(DiskPoolModel.STATE)) != DiskPools.State.READY) {
            refusals.add(DiskPools.words("pool_not_ready").withArg("name", asked.name())
                .withArg("state", DiskPools.words("pool_state_"
                    + Objects.toString(pool.get(DiskPoolModel.STATE), "unknown"))));
        }
        List<Row> parts = Models.get(DiskPoolPartModel.class).findByPoolId(pool.get(DiskPoolModel.ID));
        List<Integer> carries = new ArrayList<>();
        Set<String> members = new LinkedHashSet<>();
        for (Row part : parts) {
            members.addAll(DiskPools.membersOf(part));
            if (DiskPools.membersOf(part).contains(asked.old())) {
                carries.add(part.get(DiskPoolPartModel.NUMBER));
            }
        }
        if (carries.isEmpty()) {
            refusals.add(DiskPools.words("pool_drive_no_member").withArg("serial", asked.old())
                .withArg("name", asked.name()));
        }
        Map<String, Row> rows = DiskPools.driveRows(serverId);
        Long size = null;
        if (asked.with().equals(asked.old())) {
            refusals.add(DiskPools.words("pool_drive_twice").withArg("serial", asked.with()));
        } else if (members.contains(asked.with()) || rows.get(asked.with()) != null
                && rows.get(asked.with()).get(HostDriveModel.POOL_ID) != null) {
            refusals.add(DiskPools.words("pool_drive_in_pool").withArg("serial", asked.with()));
        } else {
            size = usableDrive(server, rows.get(asked.with()), asked.with(), machine, asked.confirmed(), refusals);
        }
        // The built parts it carries, the least protected first; one that has stopped refuses everything.
        Map<Integer, Integer> missing = new HashMap<>();
        boolean swap = machine != null && machine.disks().containsKey(asked.old());
        List<Integer> order = new ArrayList<>();
        for (Row part : parts) {
            int number = part.get(DiskPoolPartModel.NUMBER);
            if (!Boolean.TRUE.equals(part.get(DiskPoolPartModel.BUILT)) || !carries.contains(number)) {
                continue;
            }
            PoolMachine.Array array = machine == null ? null : machine.arrays().get(number);
            if (machine != null && (array == null || "inactive".equals(array.state()))) {
                refusals.add(DiskPools.words("pool_part_stopped").withArg("number", number)
                    .withArg("name", asked.name()));
                continue;
            }
            order.add(number);
            if (array != null) {
                missing.put(number, Math.max(array.degraded(), DiskPools.missingOf(part, array).size()));
                swap &= array.members().contains(asked.old());
            }
        }
        order.sort(Comparator.comparing((Integer number) -> -missing.getOrDefault(number, 0))
            .thenComparing(number -> number));
        DiskPoolPlanner.Plan after = null;
        if (size != null && !carries.isEmpty()) {
            List<DiskPoolPlanner.Drive> drives = new ArrayList<>();
            for (String serial : members) {
                PoolMachine.Disk disk = machine == null ? null : machine.disks().get(serial);
                Row row = rows.get(serial);
                drives.add(new DiskPoolPlanner.Drive(serial, disk != null ? disk.sizeBytes()
                    : row == null ? 0L : Objects.requireNonNullElse(row.get(HostDriveModel.SIZE_BYTES), 0L)));
            }
            long partMib = pool.get(DiskPoolModel.PART_MIB);
            long unitMib = DiskPools.unitOf(pool);
            DiskPoolPlanner.Change change = DiskPoolPlanner.replace(DiskPoolPlanner.plan(drives, partMib, unitMib),
                drives, order.size(), asked.old(), new DiskPoolPlanner.Drive(asked.with(), size), !swap, partMib,
                unitMib);
            if (change.refusal() != null) {
                refusals.add(change.refusal());
            }
            after = change.after();
        }
        return new DiskPools.Judgement(List.copyOf(refusals), pool, after, swap, List.copyOf(order),
            List.copyOf(carries));
    }

    /** @return a replacement judged against what the machine holds of its pool now */
    private DiskPools.@NonNull Judgement judgeNow(@NonNull Row server, DiskPools.@NonNull Replacement asked,
                                                  @NonNull HostShell shell) {
        DiskPools.Read read = DiskPools.readNamed(server, asked.name(), shell);
        return this.judge(server, asked, read.machine(), read.refusal());
    }

    @Override
    public @NonNull Microcopy previewReplace(@NonNull DiskPools pools, @NonNull Row server,
                                             DiskPools.@NonNull Replacement asked, @NonNull HostShell shell) {
        DiskPools.refreshDrives(server, shell);
        ServerProgram lacking = DiskPools.missingProgram(this.programs(), shell);
        if (lacking != null) {
            return DiskPools.words("pool_replace_refused").withArg("name", asked.name())
                .withArg("refusals", DiskPools.programWords(server, lacking));
        }
        DiskPools.Judgement judged = this.judgeNow(server, asked, shell);
        if (judged.refused()) {
            return DiskPools.words("pool_replace_refused").withArg("name", asked.name())
                .withArg("refusals", DiskPools.sentences(judged.refusals()));
        }
        return DiskPools.words(judged.swap() ? "pool_replace_preview_swap" : "pool_replace_preview_rebuild")
            .withArg("name", asked.name()).withArg("old", asked.old()).withArg("with", asked.with())
            .withArg("parts", judged.order().size())
            .withArg("usable", Objects.requireNonNull(judged.after()).usableMib() * DiskPools.MIB)
            .withArg("waiting", DiskPools.waitingWords(judged.after()));
    }

    /**
     * Replaces a drive of a pool: judged first, every refusal said before anything is touched; then its journal
     * written and its steps run, each recorded before it acts: the new drive cut, each built part rebuilt onto it (or
     * copied while the old one serves), the least protected first, and the old drive released.
     *
     * @throws Violations every refusal, a stop, or a failure; a replacement is never undone, and one that failed
     *                    while its new drive is there goes on at the server's next contact
     */
    @Override
    public @NonNull Microcopy replace(@NonNull DiskPools pools, @NonNull Row server,
                                      DiskPools.@NonNull Replacement asked, @NonNull HostShell shell,
                                      DiskPools.@NonNull Progress progress) {
        DiskPools.requirePrograms(server, this.programs(), shell);
        DiskPools.refreshDrives(server, shell);
        DiskPools.Judgement judged = this.judgeNow(server, asked, shell);
        if (judged.refused()) {
            throw Violations.ofForm(DiskPools.sentences(judged.refusals()));
        }
        Row pool = Objects.requireNonNull(judged.pool());
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("old", asked.old());
        plan.put("with", asked.with());
        plan.put("swap", judged.swap());
        plan.put("order", judged.order());
        plan.put("carries", judged.carries());
        plan.put("confirmed", asked.confirmed());
        Row journal = Models.get(DiskPoolJournalModel.class).createEmptyRow();
        journal.set(DiskPoolJournalModel.POOL_ID, pool.get(DiskPoolModel.ID));
        journal.set(DiskPoolJournalModel.OPERATION, DiskPoolWorks.REPLACE.token());
        journal.set(DiskPoolJournalModel.PHASE, DiskPoolSteps.Phase.FORWARD.token());
        journal.set(DiskPoolJournalModel.STEP, DiskPoolKinds.CLAIM_DRIVE.token());
        journal.set(DiskPoolJournalModel.PLAN, Zenit.DRY.toJson(plan));
        journal.set(DiskPoolJournalModel.BEFORE, DiskPools.before(DiskPools.read(shell, asked.name(), List.of())
            .machine(), List.of(asked.old(), asked.with())));
        Models.get(DiskPoolJournalModel.class).save(journal);
        return pools.forward(new DiskPoolRun(pools, server, pool, journal, shell, progress, true),
            DiskPoolWorks.REPLACE);
    }

    // -- adding drives --------------------------------------------------------------------------------------------

    @Override
    public @NonNull Microcopy previewAdd(@NonNull DiskPools pools, @NonNull Row server,
                                         DiskPools.@NonNull Request asked, @NonNull HostShell shell) {
        return new DiskPoolGrowth(pools).preview(server, asked, shell);
    }

    @Override
    public @NonNull Microcopy add(@NonNull DiskPools pools, @NonNull Row server, DiskPools.@NonNull Request asked,
                                  @NonNull HostShell shell, DiskPools.@NonNull Progress progress) {
        return new DiskPoolGrowth(pools).add(server, asked, shell, progress);
    }

    // -- the spare reserve ----------------------------------------------------------------------------------------

    /**
     * Previews or switches a pool's spare reserve: on, the volume is shrunk to what one failure leaves (refused, with
     * what is missing, when its filesystem holds more); off, the volume grows over every built part again.
     *
     * @throws Violations every refusal, before anything is touched
     */
    @Override
    public @NonNull Microcopy reserve(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool, boolean keep,
                                      boolean preview, @NonNull HostShell shell) {
        String name = pool.get(DiskPoolModel.NAME);
        if (Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID)) != null) {
            throw Violations.ofForm(DiskPools.words("pool_busy").withArg("name", name));
        }
        if (DiskPools.State.ofToken(pool.get(DiskPoolModel.STATE)) != DiskPools.State.READY) {
            throw Violations.ofForm(DiskPools.words("pool_not_ready").withArg("name", name).withArg("state",
                DiskPools.words("pool_state_" + Objects.toString(pool.get(DiskPoolModel.STATE), "unknown"))));
        }
        DiskPools.requirePrograms(server, this.programs(), shell);
        List<Row> parts = DiskPools.partsOf(pool);
        DiskPools.Read read = DiskPools.read(shell, name, DiskPools.arraysOf(parts));
        if (read.machine() == null) {
            throw Violations.ofForm(Objects.requireNonNull(read.refusal()));
        }
        PoolMachine machine = read.machine();
        DiskPoolPlanner.Reserve planned = DiskPoolPlanner.reserve(DiskPools.plannedParts(parts));
        long cap = DiskPools.capBytes(parts, machine);
        long volume = Objects.requireNonNullElse(machine.groupSize(), 0L)
            - Objects.requireNonNullElse(machine.groupFree(), 0L);
        if (!keep) {
            Microcopy off = DiskPools.words("pool_reserve_off").withArg("name", name)
                .withArg("usable", planned.usableMib() * DiskPools.MIB);
            if (!preview) {
                Row last = null;
                for (Row part : parts) {
                    if (machine.arrays().get((int) part.get(DiskPoolPartModel.NUMBER)) != null) {
                        last = part;
                    }
                }
                // The volume grows first and the record follows: a refused growth leaves the reserve as it was.
                if (last != null) {
                    DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_VOLUME, name, "extend",
                        String.valueOf((int) last.get(DiskPoolPartModel.NUMBER)),
                        last.get(DiskPoolPartModel.ARRAY_UUID));
                }
                pool.set(DiskPoolModel.RESERVE, false);
                pool.set(DiskPoolModel.RESERVE_MISSING, null);
                Models.get(DiskPoolModel.class).save(pool);
                pools.observeOne(server, pool, shell);
            }
            return off;
        }
        if (planned.keptMib() <= 0) {
            throw Violations.ofForm(DiskPools.words("pool_reserve_none").withArg("name", name));
        }
        long shrink = Math.max(0, volume - cap);
        Long least = machine.filesystemMin();
        if (shrink > 0 && (least == null || least > cap)) {
            throw Violations.ofForm(DiskPools.words("pool_reserve_short").withArg("name", name)
                .withArg("missing", least == null ? shrink : least - cap));
        }
        Microcopy on = DiskPools.words("pool_reserve_on").withArg("name", name)
            .withArg("reserve", planned.reserveMib() * DiskPools.MIB).withArg("kept", planned.keptMib() * DiskPools.MIB)
            .withArg("usable", planned.usableMib() * DiskPools.MIB);
        Microcopy said = shrink <= 0 ? on : DiskPools.sentences(List.of(on,
            DiskPools.words("pool_reserve_shrinks").withArg("bytes", shrink)));
        if (!preview) {
            if (shrink > 0) {
                DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_VOLUME, name, "shrink", String.valueOf(cap));
            }
            pool.set(DiskPoolModel.RESERVE, true);
            pool.set(DiskPoolModel.RESERVE_MISSING, 0L);
            Models.get(DiskPoolModel.class).save(pool);
            pools.observeOne(server, pool, shell);
        }
        return said;
    }

    // -- taking apart ---------------------------------------------------------------------------------------------

    /**
     * Takes apart what a pool's operation made, last made first: its area given up, its volume, arrays and journals
     * removed, and every drive it cut given back empty; a drive it never cut keeps what it holds. The layout is the
     * pool's stored parts, every planned one with its array UUID, so it is the same however far the making came, and
     * only the pool's own arrays are touched.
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
            undo.set(DiskPoolJournalModel.STEP, DiskPoolKinds.CLAIM.token());
            undo.set(DiskPoolJournalModel.PLAN, "{}");
        }
        undo.set(DiskPoolJournalModel.PHASE, DiskPoolSteps.Phase.UNDO.token());
        undo.set(DiskPoolJournalModel.ABOUT, "take apart hoh_" + name + " and the arrays " + String.join(" ",
            DiskPools.arraysOf(DiskPools.partsOf(pool))));
        Models.get(DiskPoolJournalModel.class).save(undo);
        pool.set(DiskPoolModel.STATE, DiskPools.State.TAKING_APART.token());
        Models.get(DiskPoolModel.class).save(pool);
        List<Row> parts = new ArrayList<>(DiskPools.partsOf(pool));
        List<String> volume = new ArrayList<>(List.of(name, "remove"));
        volume.addAll(DiskPools.arraysOf(parts));
        // AIDEV-NOTE: the area is given up only after the arm unmounted the pool: a mount the machine keeps (something
        // holds it open) refuses here and the area stays registered with its folders' rules intact.
        DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_VOLUME, volume.toArray(String[]::new));
        DiskPools.giveUpArea(server, mount);
        PoolMachine machine = Objects.requireNonNull(DiskPools.read(shell, name, DiskPools.arraysOf(parts)).machine(),
            "the server stopped answering");
        Collections.reverse(parts);
        Set<String> drives = new LinkedHashSet<>();
        for (Row part : parts) {
            int number = part.get(DiskPoolPartModel.NUMBER);
            List<String> args = new ArrayList<>(List.of(name, "remove", String.valueOf(number),
                part.get(DiskPoolPartModel.ARRAY_UUID)));
            for (String serial : DiskPools.membersOf(part)) {
                drives.add(serial);
                PoolMachine.Disk disk = machine.disks().get(serial);
                if (disk != null && disk.partitions().containsValue(DiskPools.PREFIX + name + "-p" + number)) {
                    args.add(serial);
                }
            }
            DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_PART, args.toArray(String[]::new));
            if (machine.fastSize() != null) {
                DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_JOURNAL, name, "remove", String.valueOf(number));
            }
        }
        // A drive that left the pool while it was gone (a replaced one plugged in again) still carries the pool's
        // partitions under its own UUIDs: given back empty too. One with a partition of another array of the same
        // name (foreign) is never touched.
        for (PoolMachine.Disk disk : machine.disks().values()) {
            boolean ours = disk.partitions().values().stream()
                .anyMatch(label -> label.startsWith(DiskPools.PREFIX + name + "-p"));
            boolean foreign = machine.foreign().stream()
                .anyMatch(found -> disk.partitions().containsKey(found.substring(found.lastIndexOf(' ') + 1)));
            if (ours && !foreign) {
                drives.add(disk.serial());
            }
        }
        List<String> released = new ArrayList<>(drives);
        Collections.sort(released);
        for (String serial : released) {
            if (machine.disks().containsKey(serial)) {
                DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_CLAIM, name, serial, "release");
            }
        }
    }

    // -- the machine ----------------------------------------------------------------------------------------------

    /**
     * Reads one pool back from the machine and records what it holds: the pool's state, health and size, each part's.
     * A member whose drive is gone is taken out of every part that still lists it (an idle part notices nothing by
     * itself); a member whose drive came back is put in again and rebuilt, said as such, never as a replacement.
     */
    @Override
    public @NonNull Row observe(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool,
                                @NonNull HostShell shell) {
        String name = pool.get(DiskPoolModel.NAME);
        List<Row> parts = DiskPools.partsOf(pool);
        PoolMachine machine = DiskPools.read(shell, name, DiskPools.arraysOf(parts)).machine();
        if (machine == null) {
            return pool;
        }
        Map<Integer, List<String>> back = new HashMap<>();
        boolean acted = false;
        for (Row part : parts) {
            int number = part.get(DiskPoolPartModel.NUMBER);
            PoolMachine.Array array = machine.arrays().get(number);
            if (array == null || "inactive".equals(array.state())) {
                continue;
            }
            String uuid = part.get(DiskPoolPartModel.ARRAY_UUID);
            List<String> came = new ArrayList<>(DiskPools.stateOf(part, "back"));
            List<String> missing = DiskPools.missingOf(part, array);
            if (!missing.isEmpty() && (!array.faulty().isEmpty()
                    || !machine.disks().keySet().containsAll(array.members()))) {
                // A member md marked faulty, or whose drive is gone while md still lists it, is taken out; the arm
                // takes out every member md calls failed or detached, whichever missing serial names the part.
                DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_PART, name, "fail", String.valueOf(number), uuid,
                    missing.get(0));
                acted = true;
            }
            for (String serial : missing) {
                PoolMachine.Disk disk = machine.disks().get(serial);
                // Only a drive the last look found GONE and that is here again came back; one md threw out where it
                // stands (errors) never left the machine, and only a person replaces it.
                if (disk != null && DiskPools.stateOf(part, "gone").contains(serial)
                        && !array.faulty().contains(serial)
                        && disk.partitions().containsValue(DiskPools.PREFIX + name + "-p" + number)) {
                    DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_PART, name, "add", String.valueOf(number), uuid,
                        serial);
                    Blast.log("POOLS:", serial, "came back to part", number, "of", name, "on",
                        DiskPools.nameOf(server), "and is rebuilt");
                    came.add(serial);
                    acted = true;
                }
            }
            back.put(number, came);
        }
        if (acted) {
            machine = Objects.requireNonNull(DiskPools.read(shell, name, DiskPools.arraysOf(parts)).machine(),
                "the server stopped answering");
        }
        DiskPoolPartModel partModel = Models.get(DiskPoolPartModel.class);
        for (Row part : parts) {
            int number = part.get(DiskPoolPartModel.NUMBER);
            PoolMachine.Array array = machine.arrays().get(number);
            String journal = DiskPools.PREFIX + name + "-j" + number;
            part.set(DiskPoolPartModel.BUILT, Boolean.TRUE.equals(part.get(DiskPoolPartModel.BUILT)) || array != null);
            part.set(DiskPoolPartModel.STATE, array == null ? null : array.state());
            part.set(DiskPoolPartModel.SYNC, array == null ? null : array.sync());
            part.set(DiskPoolPartModel.JOURNAL_VOLUME, machine.journals().containsKey(journal) ? journal : null);
            if (array == null) {
                part.set(DiskPoolPartModel.MEMBER_STATE, null);
            } else {
                List<String> rebuilt = new ArrayList<>();
                for (String serial : back.getOrDefault(number, List.of())) {
                    if (array.sync() != null && array.members().contains(serial)) {
                        rebuilt.add(serial);
                    }
                }
                Map<String, Object> state = new LinkedHashMap<>();
                state.put("missing", DiskPools.missingOf(part, array));
                state.put("back", rebuilt);
                List<String> gone = new ArrayList<>();
                for (String serial : DiskPools.missingOf(part, array)) {
                    if (!machine.disks().containsKey(serial)) {
                        gone.add(serial);
                    }
                }
                state.put("gone", gone);
                state.put("degraded", array.degraded());
                part.set(DiskPoolPartModel.MEMBER_STATE, Zenit.DRY.toJson(state));
            }
            partModel.save(part);
        }
        DiskPoolMending.recordMismatches(pool, parts, machine);
        StorageHealth health = DiskPools.healthOf(parts);
        pool.set(DiskPoolModel.STATE, (machine.mounted() && Objects.equals(machine.mount(),
            pool.get(DiskPoolModel.MOUNT_POINT)) ? DiskPools.State.READY : DiskPools.State.NOT_MOUNTED).token());
        pool.set(DiskPoolModel.HEALTH, health.token());
        pool.set(DiskPoolModel.BUILT_BYTES, machine.groupSize());
        pool.set(DiskPoolModel.READ_AT, Now.instant());
        if (Boolean.TRUE.equals(pool.get(DiskPoolModel.RESERVE))) {
            pool.set(DiskPoolModel.RESERVE_MISSING, DiskPools.reserveMissing(parts, machine));
        }
        Models.get(DiskPoolModel.class).save(pool);
        // A drive lost with the reserve kept: its rebuild onto the reserve is written now, so the one alert of this
        // look already says so, and it starts at once.
        String failed = DiskPools.failedOntoReserve(pool, parts, machine, health);
        Row ontoReserve = failed == null ? null : pools.recordOntoReserve(pool, parts, machine, failed);
        if (ontoReserve != null) {
            Blast.log("POOLS:", failed, "of", name, "on", DiskPools.nameOf(server),
                "failed; rebuilding onto the reserve");
        }
        DiskPools.alert(server, name, health, DiskPools.healthWords(health, parts,
            DiskPools.driveRows(server.get(HostModel.ID)), DiskPools.moreWords(pool, ontoReserve, parts)));
        if (ontoReserve != null) {
            try {
                pools.forward(new DiskPoolRun(pools, server, pool, ontoReserve, shell, DiskPools.Progress.NONE,
                    false), DiskPoolWorks.ONTO_RESERVE);
            } catch (DiskPoolRun.NotYet waiting) {
                // The kernel works on a step: the next contact goes on from its journal.
            } catch (Violations stopped) {
                Blast.log("POOLS: the rebuild of", name, "onto its reserve waits for the next contact -",
                    stopped.getMessage());
            }
            return Objects.requireNonNull(Models.get(DiskPoolModel.class).findById(pool.get(DiskPoolModel.ID)));
        }
        return pool;
    }

    /** Mends what the kernel complained of and builds the next part ahead of the data, each failure only logged. */
    @Override
    public void tend(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool, @NonNull HostShell shell) {
        try {
            DiskPoolMending.mend(pool, shell);
        } catch (RuntimeException unread) {
            Blast.log("POOLS: the watcher of", pool.get(DiskPoolModel.NAME), "did not read -", unread.getMessage());
        }
        try {
            this.buildAhead(pools, server, pool, shell);
        } catch (RuntimeException unbuilt) {
            Blast.log("POOLS: the next part of", pool.get(DiskPoolModel.NAME), "was not built ahead -",
                unbuilt.getMessage());
        }
    }

    /**
     * Builds the next part of a pool its data reaches: two built parts are kept beyond the last one that holds a Btrfs
     * chunk (design 2.3 B), one part per look, through its own journalled work.
     *
     * AIDEV-NOTE: Btrfs's least size (min-dev-size) is where its last chunk ends on the volume, so the volume beyond
     * it is what the built parts still hold for new chunks. A pool is made with two parts built; without this look it
     * never offers more than those two, whatever its plan promised.
     *
     * @return the part built, null when none was due
     */
    @Nullable Integer buildAhead(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool,
                                 @NonNull HostShell shell) {
        List<Row> parts = DiskPools.partsOf(pool);
        if (DiskPools.healthOf(parts) != StorageHealth.HEALTHY) {
            return null;
        }
        Row next = null;
        for (Row part : parts) {
            if (!Boolean.TRUE.equals(part.get(DiskPoolPartModel.BUILT))) {
                next = part;
                break;
            }
        }
        if (next == null) {
            return null;
        }
        PoolMachine machine = DiskPools.read(shell, pool.get(DiskPoolModel.NAME), DiskPools.arraysOf(parts))
            .machine();
        if (machine == null || machine.groupSize() == null || machine.filesystemMin() == null) {
            return null;
        }
        long volume = machine.groupSize() - Objects.requireNonNullElse(machine.groupFree(), 0L);
        List<String> members = DiskPools.membersOf(next);
        if (!machine.disks().keySet().containsAll(members)) {
            // A part is never built short of a member from its birth: it waits until its drives are all there.
            return null;
        }
        long partBytes = ((long) next.get(DiskPoolPartModel.HI_MIB) - (long) next.get(DiskPoolPartModel.LO_MIB))
            * (members.size() - DiskPoolPlanner.PROTECTION) * DiskPools.MIB;
        if (volume - machine.filesystemMin() >= DiskPools.BUILT_AHEAD * partBytes) {
            return null;
        }
        int number = next.get(DiskPoolPartModel.NUMBER);
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("part", number);
        plan.put("members", members);
        Row journal = Models.get(DiskPoolJournalModel.class).createEmptyRow();
        journal.set(DiskPoolJournalModel.POOL_ID, pool.get(DiskPoolModel.ID));
        journal.set(DiskPoolJournalModel.OPERATION, DiskPoolWorks.AHEAD.token());
        journal.set(DiskPoolJournalModel.PHASE, DiskPoolSteps.Phase.FORWARD.token());
        journal.set(DiskPoolJournalModel.STEP, DiskPoolKinds.BUILD.token() + ":" + number);
        journal.set(DiskPoolJournalModel.PLAN, Zenit.DRY.toJson(plan));
        journal.set(DiskPoolJournalModel.BEFORE, DiskPools.before(machine, members));
        Models.get(DiskPoolJournalModel.class).save(journal);
        Blast.log("POOLS: the data of", pool.get(DiskPoolModel.NAME), "on", DiskPools.nameOf(server),
            "reaches its built parts; building part", number, "ahead");
        pools.forward(new DiskPoolRun(pools, server, pool, journal, shell, DiskPools.Progress.NONE, false),
            DiskPoolWorks.AHEAD);
        return number;
    }

    @Override
    public @NonNull List<String> startDue(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool,
                                          @NonNull HostShell shell, @NonNull Instant now) {
        return DiskPoolMending.startDue(pool, shell, now);
    }

    // -- words ----------------------------------------------------------------------------------------------------

    @Override
    public @NonNull Microcopy read(@NonNull Row pool, DiskPools.@NonNull Recorded recorded) {
        List<Row> parts = recorded.parts();
        Row journal = recorded.journal();
        List<Microcopy> built = new ArrayList<>();
        int waiting = 0;
        for (Row part : parts) {
            if (Boolean.TRUE.equals(part.get(DiskPoolPartModel.BUILT))) {
                String sync = part.get(DiskPoolPartModel.SYNC);
                built.add(DiskPools.words(sync == null ? "pool_read_part" : "pool_read_part_sync")
                    .withArg("number", (int) part.get(DiskPoolPartModel.NUMBER))
                    .withArg("state", Objects.toString(part.get(DiskPoolPartModel.STATE), "-"))
                    .withArg("sync", Objects.toString(sync, "")));
            } else {
                waiting++;
            }
        }
        DiskPools.State state = DiskPools.State.ofToken(pool.get(DiskPoolModel.STATE));
        String health = pool.get(DiskPoolModel.HEALTH);
        Long size = pool.get(DiskPoolModel.BUILT_BYTES);
        Long planned = pool.get(DiskPoolModel.PLANNED_BYTES);
        Microcopy line = DiskPools.words(journal == null ? "pool_read_line" : "pool_read_line_work")
            .withArg("mount", pool.get(DiskPoolModel.MOUNT_POINT))
            .withArg("state", DiskPools.words("pool_state_" + (state == null ? "unknown" : state.token())))
            .withArg("health", health == null ? DiskPools.words("pool_health_unread")
                : this.health(StorageHealth.ofToken(health), pool, recorded))
            .withArg("built", size == null ? 0L : size).withArg("planned", planned == null ? 0L : planned)
            .withArg("parts", built.isEmpty() ? DiskPools.words("pool_read_no_parts") : Microcopy.list(built))
            .withArg("waiting", waiting).withArg("type", this.words());
        return journal == null ? line : line.withArg("work", DiskPools.workWords(journal, parts));
    }

    @Override
    public @NonNull Microcopy health(@NonNull StorageHealth health, @NonNull Row pool,
                                     DiskPools.@NonNull Recorded recorded) {
        return DiskPools.healthWords(health, recorded.parts(), recorded.drives(), DiskPools.moreWords(pool,
            recorded.journal(), recorded.parts()));
    }

    @Override
    public @Nullable Collection<String> present(@NonNull Row server, @NonNull Row pool, @NonNull HostShell shell) {
        PoolMachine machine = DiskPools.read(shell, pool.get(DiskPoolModel.NAME),
            DiskPools.arraysOf(DiskPools.partsOf(pool))).machine();
        return machine == null ? null : machine.disks().keySet();
    }

    /** @return the prefix of its parts' md arrays, {@code hoh-<pool>-p}: the pool alerts for them itself */
    @Override
    public @NonNull Set<String> speaksFor(@NonNull Row pool) {
        return Set.of(DiskPools.PREFIX + pool.get(DiskPoolModel.NAME) + "-p");
    }
}
