package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.host.pool.DiskPoolPlanner;
import be.elevenways.hohenheim.model.DiskPoolJournalModel;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.DiskPoolPartModel;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.ServerProgram;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.CmsMicrocopy;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.lease.Lease;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Adds drives to a disk pool and grows it over them: the parts not built yet built at the new width, each built part
 * moved aside and made anew over more drives one at a time, the filesystem grown last (design 2.3 C).
 *
 * AIDEV-NOTE: never a reshape (a write journal forbids one). A built part's data moves with pvmove onto the free space
 * of the other parts, all RAID 6, so its data is protected by two drives at every moment of the move; only a part
 * LVM no longer uses is stopped and made anew. The room for the first move comes from the parts built first; when
 * that does not hold the part to be moved, the filesystem gives back the shortfall first, which the preview refuses
 * with the amount missing when the filesystem cannot give it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DiskPoolGrowth {

    /** LVM's extent: a shrink is rounded up to whole extents, and one more kept spare. */
    static final long EXTENT = 4 * DiskPools.MIB;

    private final DiskPools pools;

    /** @param pools the pools' sizing and their run of works */
    public DiskPoolGrowth(@NonNull DiskPools pools) {
        this.pools = pools;
    }

    /**
     * An addition judged.
     *
     * @param refusals    every reason it is refused, in words; empty when it may run
     * @param pool        the pool, null when there is none of that name
     * @param after       the plan of the pool with the drives added, null when refused before planning
     * @param build       the parts built at the new width first, by number
     * @param widen       the built parts moved aside and made anew wider, by number, in the order they move
     * @param shrinkBytes what the filesystem gives back before the first move, 0 when the new parts make the room
     * @param usableNow   what the pool offers now, by its plan
     */
    public record Judged(@NonNull List<Microcopy> refusals, @Nullable Row pool, DiskPoolPlanner.@Nullable Plan after,
                         @NonNull List<Integer> build, @NonNull List<Integer> widen, long shrinkBytes,
                         long usableNow) {

        /** @return whether it may not run */
        public boolean refused() {
            return !this.refusals.isEmpty();
        }
    }

    /**
     * Judges adding {@code asked.drives()} to pool {@code asked.name()}: the pool ready and idle with every built part
     * whole and quiet, each new drive allowed, present, in no pool and empty or named, no part cut in two by a new
     * size, room on the fast drives for the new parts' journals and in the filesystem for the first move.
     *
     * @param machine what pool-read said now, null when it could not be read
     * @param helper  why it could not be read, in words
     */
    public @NonNull Judged judge(@NonNull Row server, DiskPools.@NonNull Request asked, @Nullable PoolMachine machine,
                                 @Nullable Microcopy helper) {
        List<Microcopy> refusals = new ArrayList<>();
        int serverId = server.get(HostModel.ID);
        Row pool = DiskPools.NAME.matcher(asked.name()).matches()
            ? Models.get(DiskPoolModel.class).findNamed(serverId, asked.name()) : null;
        if (pool == null) {
            refusals.add(DiskPools.words("pool_unknown").withArg("name", asked.name())
                .withArg("server", DiskPools.nameOf(server)));
            return new Judged(List.copyOf(refusals), null, null, List.of(), List.of(), 0, 0);
        }
        if (machine == null) {
            refusals.add(helper != null ? helper : DiskPools.words("pool_helper_unanswered").withArg("detail", "-"));
        }
        if (Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID)) != null) {
            refusals.add(DiskPools.words("pool_busy").withArg("name", asked.name()));
        } else if (DiskPools.State.ofToken(pool.get(DiskPoolModel.STATE)) != DiskPools.State.READY) {
            refusals.add(DiskPools.words("pool_not_ready").withArg("name", asked.name())
                .withArg("state", DiskPools.words("pool_state_"
                    + Objects.toString(pool.get(DiskPoolModel.STATE), "unknown"))));
        }
        List<Row> parts = DiskPools.partsOf(pool);
        Set<String> members = new LinkedHashSet<>();
        int built = 0;
        for (Row part : parts) {
            members.addAll(DiskPools.membersOf(part));
            if (!Boolean.TRUE.equals(part.get(DiskPoolPartModel.BUILT))) {
                continue;
            }
            built++;
            int number = part.get(DiskPoolPartModel.NUMBER);
            PoolMachine.Array array = machine == null ? null : machine.arrays().get(number);
            if (machine != null && (array == null || "inactive".equals(array.state()) || array.degraded() > 0
                    || array.sync() != null || array.pvSize() == null)) {
                refusals.add(DiskPools.words("pool_add_unhealthy").withArg("name", asked.name())
                    .withArg("number", number));
            }
        }
        Map<String, Row> rows = DiskPools.driveRows(serverId);
        List<DiskPoolPlanner.Drive> current = new ArrayList<>();
        for (String serial : members) {
            PoolMachine.Disk disk = machine == null ? null : machine.disks().get(serial);
            Row row = rows.get(serial);
            current.add(new DiskPoolPlanner.Drive(serial, disk != null ? disk.sizeBytes()
                : row == null ? 0L : Objects.requireNonNullElse(row.get(HostDriveModel.SIZE_BYTES), 0L)));
        }
        List<DiskPoolPlanner.Drive> added = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (asked.drives().isEmpty()) {
            refusals.add(DiskPools.words("pool_add_none").withArg("name", asked.name()));
        }
        for (String serial : asked.drives()) {
            if (!seen.add(serial)) {
                refusals.add(DiskPools.words("pool_drive_twice").withArg("serial", serial));
            } else if (members.contains(serial) || rows.get(serial) != null
                    && rows.get(serial).get(HostDriveModel.POOL_ID) != null) {
                refusals.add(DiskPools.words("pool_drive_in_pool").withArg("serial", serial));
            } else {
                Long size = this.pools.usableDrive(server, rows.get(serial), serial, machine, asked.confirmed(),
                    refusals);
                if (size != null) {
                    added.add(new DiskPoolPlanner.Drive(serial, size));
                }
            }
        }
        long partMib = pool.get(DiskPoolModel.PART_MIB);
        long unitMib = DiskPools.unitOf(pool);
        DiskPoolPlanner.Plan before = DiskPoolPlanner.plan(current, partMib, unitMib);
        if (added.isEmpty()) {
            return new Judged(List.copyOf(refusals), pool, null, List.of(), List.of(), 0, before.usableMib()
                * DiskPools.MIB);
        }
        DiskPoolPlanner.Change change = DiskPoolPlanner.add(before, current, built, added, partMib, unitMib);
        DiskPoolPlanner.Plan after = change.after();
        if (change.refusal() != null || after == null) {
            refusals.add(Objects.requireNonNullElse(change.refusal(), DiskPools.words("pool_add_none")
                .withArg("name", asked.name())));
            return new Judged(List.copyOf(refusals), pool, null, List.of(), List.of(), 0, before.usableMib()
                * DiskPools.MIB);
        }
        // Every part the pool has keeps its place: a new size that cuts through one is refused, never cut in two.
        Map<Integer, Row> byNumber = new LinkedHashMap<>();
        for (Row part : parts) {
            int number = part.get(DiskPoolPartModel.NUMBER);
            byNumber.put(number, part);
            DiskPoolPlanner.Part now = partOf(after, number);
            if (now == null || now.loMib() != (long) part.get(DiskPoolPartModel.LO_MIB)
                    || now.hiMib() != (long) part.get(DiskPoolPartModel.HI_MIB)) {
                refusals.add(DiskPools.words("pool_add_cuts_part").withArg("name", asked.name())
                    .withArg("number", number));
            }
        }
        List<Integer> build = new ArrayList<>();
        List<Integer> widen = new ArrayList<>();
        for (DiskPoolPlanner.Part part : after.parts()) {
            Row row = byNumber.get(part.number());
            if (row == null || !Boolean.TRUE.equals(row.get(DiskPoolPartModel.BUILT))) {
                build.add(part.number());
            } else if (!new HashSet<>(DiskPools.membersOf(row)).equals(new HashSet<>(part.members()))) {
                widen.add(part.number());
            }
        }
        long journalBytes = build.size() * (long) pool.get(DiskPoolModel.JOURNAL_MIB) * DiskPools.MIB;
        long shrink = 0;
        if (machine != null && machine.fastFree() != null && machine.fastFree() < journalBytes) {
            refusals.add(DiskPools.words("pool_fast_short").withArg("needed", journalBytes)
                .withArg("free", machine.fastFree()));
        }
        if (machine != null && refusals.isEmpty()) {
            // The new parts' room is the planner's estimate here; the run's shrink step decides on the real sizes.
            long free = Objects.requireNonNullElse(machine.groupFree(), 0L);
            for (int number : build) {
                free += estimate(Objects.requireNonNull(partOf(after, number)).usableMib() * DiskPools.MIB);
            }
            List<long[]> moves = new ArrayList<>();
            for (int number : widen) {
                PoolMachine.Array array = Objects.requireNonNull(machine.arrays().get(number));
                long size = Objects.requireNonNull(array.pvSize());
                moves.add(new long[] {size, wider(size, DiskPools.membersOf(byNumber.get(number)).size(),
                    Objects.requireNonNull(partOf(after, number)).members().size())});
            }
            shrink = shortfall(free, moves);
            refusals.addAll(roomFor(asked.name(), machine, shrink));
        }
        return new Judged(List.copyOf(refusals), pool, after, List.copyOf(build), List.copyOf(widen), shrink,
            before.usableMib() * DiskPools.MIB);
    }

    /**
     * Previews adding drives: judged against the machine read now, nothing touched.
     *
     * @return what the pool gains now and after growing and how it grows, or every reason it is refused
     */
    public @NonNull Microcopy preview(@NonNull Row server, DiskPools.@NonNull Request asked,
                                      @NonNull HostShell shell) {
        DiskPools.refreshDrives(server, shell);
        ServerProgram lacking = DiskPools.missingProgram(shell);
        if (lacking != null) {
            return DiskPools.words("pool_add_refused").withArg("name", asked.name())
                .withArg("refusals", DiskPools.programWords(server, lacking));
        }
        Judged judged = this.judgeNow(server, asked, shell);
        if (judged.refused()) {
            return DiskPools.words("pool_add_refused").withArg("name", asked.name())
                .withArg("refusals", DiskPools.sentences(judged.refusals()));
        }
        DiskPoolPlanner.Plan after = Objects.requireNonNull(judged.after());
        Microcopy words = DiskPools.words("pool_add_preview").withArg("name", asked.name())
            .withArg("drives", String.join(", ", asked.drives())).withArg("now", judged.usableNow())
            .withArg("usable", after.usableMib() * DiskPools.MIB).withArg("build", judged.build().size())
            .withArg("widen", judged.widen().size()).withArg("waiting", DiskPools.waitingWords(after));
        // The preview is whole sentences already, its last one the waiting space's: only the shrink is made one.
        return judged.shrinkBytes() <= 0 ? words : CmsMicrocopy.sentences(List.of(words, DiskPools.sentences(List.of(
            DiskPools.words("pool_add_preview_shrink").withArg("bytes", judged.shrinkBytes())))));
    }

    /**
     * Adds drives to a pool and grows it: judged first, every refusal said before anything is touched; then the new
     * parts' rows, the drives' roles and the journal written in one transaction, and the steps run, each recorded
     * before it acts.
     *
     * @throws Violations every refusal, the pool being busy, a stop, or a failure; a growth is never undone, and one
     *                    that stopped goes on at the server's next contact
     */
    public @NonNull Microcopy add(@NonNull Row server, DiskPools.@NonNull Request asked, @NonNull HostShell shell,
                                  DiskPools.@NonNull Progress progress) {
        if (!DiskPools.NAME.matcher(asked.name()).matches()) {
            throw Violations.ofForm(DiskPools.words("pool_name_invalid").withArg("name", asked.name()));
        }
        Lease lease = DiskPools.leases().acquireReentrant(DiskPools.keyOf(server, asked.name()), 0);
        if (lease == null) {
            throw Violations.ofForm(DiskPools.words("pool_busy").withArg("name", asked.name()));
        }
        try {
            DiskPools.requirePrograms(server, shell);
            DiskPools.refreshDrives(server, shell);
            Judged judged = this.judgeNow(server, asked, shell);
            if (judged.refused()) {
                throw Violations.ofForm(DiskPools.sentences(judged.refusals()));
            }
            Row pool = Objects.requireNonNull(judged.pool());
            DiskPoolPlanner.Plan after = Objects.requireNonNull(judged.after());
            PoolMachine machine = DiskPools.read(shell, asked.name(), DiskPools.arraysOf(DiskPools.partsOf(pool)))
                .machine();
            Row journal = Models.get(DiskPoolModel.class).getResolvedDatasource().inTransaction(() ->
                this.record(server, pool, asked, judged, after, machine));
            return this.pools.forward(new DiskPoolRun(this.pools, server, pool, journal, shell, progress, true),
                DiskPoolWorks.ADD);
        } finally {
            lease.release();
        }
    }

    /**
     * Writes what the addition intends before any command: rows for the new parts and the new members of the parts
     * not built yet, the drives' roles, the planned size, and the journal with every drive's parts, the parts to build,
     * and each widened part's array as it is and as it is made anew.
     *
     * @return the journal
     */
    private @NonNull Row record(@NonNull Row server, @NonNull Row pool, DiskPools.@NonNull Request asked,
                                @NonNull Judged judged, DiskPoolPlanner.@NonNull Plan after,
                                @Nullable PoolMachine machine) {
        int poolId = pool.get(DiskPoolModel.ID);
        DiskPoolPartModel partModel = Models.get(DiskPoolPartModel.class);
        Map<Integer, Row> byNumber = new LinkedHashMap<>();
        for (Row part : DiskPools.partsOf(pool)) {
            byNumber.put(part.get(DiskPoolPartModel.NUMBER), part);
        }
        for (int number : judged.build()) {
            DiskPoolPlanner.Part planned = Objects.requireNonNull(partOf(after, number));
            Row row = byNumber.get(number);
            if (row == null) {
                DiskPoolPlanner.Slice slice = DiskPools.sliceOf(after, planned);
                row = partModel.createEmptyRow();
                row.set(DiskPoolPartModel.POOL_ID, poolId);
                row.set(DiskPoolPartModel.NUMBER, number);
                row.set(DiskPoolPartModel.SLICE_LO_MIB, slice.loMib());
                row.set(DiskPoolPartModel.SLICE_HI_MIB, slice.hiMib());
                row.set(DiskPoolPartModel.LO_MIB, planned.loMib());
                row.set(DiskPoolPartModel.HI_MIB, planned.hiMib());
                row.set(DiskPoolPartModel.BUILT, false);
                row.set(DiskPoolPartModel.ARRAY_UUID, DiskPools.newArrayUuid());
            }
            row.set(DiskPoolPartModel.MEMBERS, Zenit.DRY.toJson(planned.members()));
            partModel.save(row);
        }
        List<Map<String, Object>> widen = new ArrayList<>();
        for (int number : judged.widen()) {
            Row row = Objects.requireNonNull(byNumber.get(number));
            Map<String, Object> part = new LinkedHashMap<>();
            part.put("part", number);
            part.put("was_uuid", row.get(DiskPoolPartModel.ARRAY_UUID));
            part.put("was_members", DiskPools.membersOf(row));
            part.put("uuid", DiskPools.newArrayUuid());
            part.put("members", Objects.requireNonNull(partOf(after, number)).members());
            widen.add(part);
        }
        Map<String, List<Integer>> layouts = new LinkedHashMap<>();
        for (DiskPoolPlanner.Layout layout : after.layouts()) {
            layouts.put(layout.drive(), layout.parts());
        }
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("added", asked.drives());
        plan.put("confirmed", asked.confirmed());
        plan.put("layouts", layouts);
        plan.put("build", judged.build());
        plan.put("widen", widen);
        plan.put("grow", after.parts().get(after.parts().size() - 1).number());
        pool.set(DiskPoolModel.PLANNED_BYTES, after.usableMib() * DiskPools.MIB);
        Models.get(DiskPoolModel.class).save(pool);
        Models.get(HostDriveModel.class).find().where(HostDriveModel.SERVER_ID.eq(server.get(HostModel.ID)))
            .where(HostDriveModel.SERIAL.in(asked.drives())).assign(HostDriveModel.POOL_ID, poolId)
            .assign(HostDriveModel.POOL_ROLE, DiskPools.Role.MEMBER.token()).updateAll();
        Row journal = Models.get(DiskPoolJournalModel.class).createEmptyRow();
        journal.set(DiskPoolJournalModel.POOL_ID, poolId);
        journal.set(DiskPoolJournalModel.OPERATION, DiskPoolWorks.ADD.token());
        journal.set(DiskPoolJournalModel.PHASE, DiskPoolSteps.Phase.FORWARD.token());
        journal.set(DiskPoolJournalModel.STEP, DiskPoolKinds.CLAIM_MORE.token());
        journal.set(DiskPoolJournalModel.PLAN, Zenit.DRY.toJson(plan));
        journal.set(DiskPoolJournalModel.BEFORE, DiskPools.before(machine, asked.drives()));
        Models.get(DiskPoolJournalModel.class).save(journal);
        return journal;
    }

    /** @return an addition judged against what the machine holds of its pool now */
    private @NonNull Judged judgeNow(@NonNull Row server, DiskPools.@NonNull Request asked, @NonNull HostShell shell) {
        Row pool = DiskPools.NAME.matcher(asked.name()).matches()
            ? Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), asked.name()) : null;
        if (pool == null) {
            return this.judge(server, asked, null, null);
        }
        DiskPools.Read read = DiskPools.read(shell, asked.name(), DiskPools.arraysOf(DiskPools.partsOf(pool)));
        return this.judge(server, asked, read.machine(), read.refusal());
    }

    /**
     * @return why the filesystem cannot give back {@code shrink} bytes for the first move (how much is missing), none
     *         when it can or needs not
     */
    static @NonNull List<Microcopy> roomFor(@NonNull String name, @NonNull PoolMachine machine, long shrink) {
        if (shrink <= 0) {
            return List.of();
        }
        long volume = Objects.requireNonNullElse(machine.groupSize(), 0L)
            - Objects.requireNonNullElse(machine.groupFree(), 0L);
        Long least = machine.filesystemMin();
        if (least == null) {
            return List.of(DiskPools.words("pool_add_short").withArg("name", name).withArg("missing", shrink));
        }
        long missing = least - (volume - shrink);
        return missing <= 0 ? List.of()
            : List.of(DiskPools.words("pool_add_short").withArg("name", name).withArg("missing", missing));
    }

    /**
     * What the filesystem must give back before the first move: moving a part needs free space elsewhere as large as
     * the part itself (its own free space cannot take its data), and each part made anew wider brings back more than
     * it took.
     *
     * @param free  the volume group's free space once the new parts are built
     * @param moves each part to move, in order: its size as a physical volume now and once made anew
     * @return the bytes to give back, in whole extents with one spare; 0 when none
     */
    static long shortfall(long free, @NonNull List<long[]> moves) {
        long need = 0;
        long room = free;
        for (long[] move : moves) {
            need = Math.max(need, move[0] - room);
            room = room - move[0] + move[1];
        }
        return need <= 0 ? 0 : ((need + EXTENT - 1) / EXTENT + 1) * EXTENT;
    }

    /**
     * @return a part's size as a physical volume once made anew over {@code to} drives from {@code from}: its members
     *         keep their size, so its data grows by the data drives' ratio, less the extent LVM keeps
     */
    static long wider(long size, int from, int to) {
        long data = from - DiskPoolPlanner.PROTECTION;
        return data <= 0 ? 0 : (size + EXTENT) / data * (to - DiskPoolPlanner.PROTECTION) - EXTENT;
    }

    /**
     * @return a new part's planned size less what md and LVM keep of it (md's superblock area, LVM's metadata): an
     *         estimate on the safe side, a twentieth
     */
    static long estimate(long plannedBytes) {
        return plannedBytes - plannedBytes / 20;
    }

    /** @return the part of {@code plan} numbered {@code number}, null when it has none */
    static DiskPoolPlanner.@Nullable Part partOf(DiskPoolPlanner.@NonNull Plan plan, int number) {
        for (DiskPoolPlanner.Part part : plan.parts()) {
            if (part.number() == number) {
                return part;
            }
        }
        return null;
    }
}
