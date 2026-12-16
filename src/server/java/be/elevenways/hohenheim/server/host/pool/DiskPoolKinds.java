package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.host.pool.DiskPoolPlanner;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.DiskPoolPartModel;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.registry.Registry;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;

/**
 * THE kinds of step an operation on a disk pool is made of, each re-entrant: it asks the machine (through the helper's
 * arms, which answer "already" for what is done) before it acts, so a step repeated after a cut changes nothing.
 *
 * AIDEV-NOTE: a growing vocabulary (adding and growing a pool bring their own kinds): one registry, each member
 * carrying its stage, its journal line and its act; a stored token this build does not know is no kind at all.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public final class DiskPoolKinds {

    public static final Registry<DiskPoolSteps.Kind> REGISTRY =
        Registry.autoLoaded(HohenheimIds.id("disk_pool_step"));

    /** Every drive of a new pool wiped and cut into its partitions (design 2.3 A2, A3). */
    public static final DiskPoolSteps.Kind CLAIM = declare("claim", "claim",
        (run, part) -> "erase and cut " + String.join(" ", DiskPools.planned(run.journal()).serials()),
        DiskPoolKinds::claim);

    /** One part's write journal made and its array built under the UUID its row holds (B1, B2). */
    public static final DiskPoolSteps.Kind PART = declare("part", "parts",
        (run, part) -> "make hoh-" + run.name() + "-j" + part + " and hoh-" + run.name() + "-p" + part + " ("
            + run.array(part) + ") over " + String.join(" ", run.members(part)),
        DiskPoolKinds::part);

    /** The volume group over the first part, its volume, the Btrfs filesystem and its mount (A5, A6). */
    public static final DiskPoolSteps.Kind VOLUME = declare("volume", "volume",
        (run, part) -> "make hoh_" + run.name() + "/data over " + run.array(1) + ", Btrfs on it, mounted at "
            + run.mount(),
        (run, part) -> {
            String[] array = run.array(1).split(":", 2);
            run.arm(PrivilegedHelper.Verb.POOL_VOLUME, run.name(), "make", array[0], array[1]);
            return DiskPoolRun.words("pool_step_volume").withArg("mount", run.mount());
        });

    /** A further built part joined to the volume and the filesystem grown over it (B3). */
    public static final DiskPoolSteps.Kind EXTEND = declare("extend", "volume",
        (run, part) -> "join " + run.array(part) + " to hoh_" + run.name(), DiskPoolKinds::extend);

    /** The mount point registered as a storage area of the Btrfs kind (A7). */
    public static final DiskPoolSteps.Kind REGISTER = declare("register", "register",
        (run, part) -> "register " + run.mount() + " as a storage area", DiskPoolKinds::register);

    /** The replacement drive cut into the partitions of every part the drive it replaces carries (D). */
    public static final DiskPoolSteps.Kind CLAIM_DRIVE = declare("claim_drive", "claim",
        (run, part) -> "erase and cut " + run.planned("with") + " for parts "
            + String.join(" ", run.plannedList("carries")),
        DiskPoolKinds::claimDrive);

    /** One part rebuilt onto the replacement: the old member out, the new one in, the kernel's rebuild awaited (D). */
    public static final DiskPoolSteps.Kind REBUILD = declare("rebuild", "rebuild",
        (run, part) -> "take " + run.planned("old") + " out of " + run.array(part) + ", rebuild it onto "
            + run.planned("with"),
        DiskPoolKinds::rebuild);

    /** One part's member copied onto the replacement while it stays in service: protection never drops (D). */
    public static final DiskPoolSteps.Kind SWAP = declare("swap", "rebuild",
        (run, part) -> "copy " + run.planned("old") + " onto " + run.planned("with") + " in " + run.array(part),
        DiskPoolKinds::swap);

    /** The replaced drive leaves the pool's records, and is given back empty when it still answers (D). */
    public static final DiskPoolSteps.Kind RELEASE = declare("release", "release",
        (run, part) -> "move every part from " + run.planned("old") + " to " + run.planned("with") + ", give "
            + run.planned("old") + " back empty if it answers",
        DiskPoolKinds::release);

    /** Every drive of a growing pool cut into the partitions its new plan gives it, a drive in use online (C). */
    public static final DiskPoolSteps.Kind CLAIM_MORE = declare("claim_more", "claim",
        (run, part) -> "cut " + String.join(" ", layouts(run).keySet()) + " for the parts of the grown pool",
        DiskPoolKinds::claimMore);

    /** A part not built yet built at the pool's new width and joined to its volume group as free space (C2). */
    public static final DiskPoolSteps.Kind BUILD = declare("build", "build",
        (run, part) -> "make hoh-" + run.name() + "-j" + part + " and hoh-" + run.name() + "-p" + part + " ("
            + run.array(part) + ") over " + String.join(" ", run.members(part)) + ", join hoh_" + run.name(),
        DiskPoolKinds::build);

    /** The filesystem and its volume give back what the first move lacks, when the new parts do not hold it (C3). */
    public static final DiskPoolSteps.Kind SHRINK = declare("shrink", "move",
        (run, part) -> "shrink the filesystem of hoh_" + run.name() + " by what the first move lacks",
        DiskPoolKinds::shrink);

    /** A built part's data moved onto the other parts by LVM and the part taken out of the volume group (C4). */
    public static final DiskPoolSteps.Kind MOVE = declare("move", "move",
        (run, part) -> "move the data of " + run.array(part) + " onto the other parts, take it out of hoh_"
            + run.name(), DiskPoolKinds::move);

    /** A part LVM no longer uses stopped and made anew over its new members, then joined again (C4). */
    public static final DiskPoolSteps.Kind REMAKE = declare("remake", "move",
        (run, part) -> "make hoh-" + run.name() + "-p" + part + " anew as " + widened(run, part).get("uuid")
            + " over " + String.join(" ", stringsOf(widened(run, part).get("members"))),
        DiskPoolKinds::remake);

    /** The volume and the filesystem grown over all the free space, last (C5). */
    public static final DiskPoolSteps.Kind GROW = declare("grow", "grow",
        (run, part) -> "grow hoh_" + run.name() + "/data and its filesystem over every part", DiskPoolKinds::grow);

    /** A part a failed drive was in, its data moved onto the healthy parts where they hold it (N4). */
    public static final DiskPoolSteps.Kind NARROW_MOVE = declare("narrow_move", "narrow",
        (run, part) -> "move the data of " + run.array(part) + " onto the parts " + run.planned("failed")
            + " is no member of where they hold it, else any, take it out of hoh_" + run.name(),
        (run, part) -> move(run, part, true));

    /** That part stopped and made anew one narrower over the drives left, then joined again (N4). */
    public static final DiskPoolSteps.Kind NARROW = declare("narrow", "narrow",
        (run, part) -> "make hoh-" + run.name() + "-p" + part + " anew as " + widened(run, part).get("uuid")
            + " over " + String.join(" ", stringsOf(widened(run, part).get("members"))),
        DiskPoolKinds::remake);

    /** A part left with fewer than four drives: emptied by its move, stopped and given back, its row unbuilt (N4). */
    public static final DiskPoolSteps.Kind RETIRE = declare("retire", "narrow",
        (run, part) -> "stop hoh-" + run.name() + "-p" + part + " (" + widened(run, part).get("was_uuid")
            + ") and give it back: too few drives are left for it", DiskPoolKinds::retire);

    /** The failed drive leaves the pool's records, and is given back empty when it still answers (N4). */
    public static final DiskPoolSteps.Kind LET_GO = declare("let_go", "let_go",
        (run, part) -> run.planned("failed") + " leaves the pool's records, given back empty if it answers",
        DiskPoolKinds::letGo);

    /** A pool of drives as they are: its members mounted, their top folders moved into its folder, joined (D1 2A). */
    public static final DiskPoolSteps.Kind ADOPT = declare("adopt", "adopt",
        (run, part) -> "mount and join " + String.join(" ", JoinedPoolType.uuidsOf(run.pool())) + " at "
            + run.mount() + ", their top folders moved into shared/" + run.name(), JoinedPoolType::adopt);

    /** The one shared folder a pool of drives as they are is made with, over its drives' top folders. */
    public static final DiskPoolSteps.Kind FOLDER = declare("folder", "folder",
        (run, part) -> "make the shared folder " + run.name() + " at " + run.mount() + "/shared/" + run.name(),
        JoinedPoolType::folder);

    /** A pool of one drive: the drive erased, its one XFS filesystem made and mounted at the pool's place. */
    public static final DiskPoolSteps.Kind FORMAT = declare("format", "format",
        (run, part) -> "erase " + String.join(" ", run.plannedList("drives")) + ", make XFS on it and mount it at "
            + run.mount(), SingleDrivePoolType::format);

    private DiskPoolKinds() {
    }

    /** @return the kind a stored token names, null for one this build does not know */
    public static DiskPoolSteps.@Nullable Kind ofToken(@Nullable String token) {
        return token == null || !token.matches("[a-z_]{1,32}") ? null : REGISTRY.get(HohenheimIds.id(token));
    }

    private static DiskPoolSteps.@NonNull Kind declare(@NonNull String path, @NonNull String stage,
                                                       @NonNull BiFunction<DiskPoolRun, Integer, String> about,
                                                       @NonNull BiFunction<DiskPoolRun, Integer, Microcopy> act) {
        DiskPoolSteps.Kind kind = new Declared(HohenheimIds.id(path), stage, about, act);
        REGISTRY.add(kind.id(), DiskPoolKinds.class, kind);
        return kind;
    }

    /** A kind declared here: its stage, its journal line and its act. */
    private record Declared(@NonNull Identifier id, @NonNull String stage,
                            @NonNull BiFunction<DiskPoolRun, Integer, String> aboutOf,
                            @NonNull BiFunction<DiskPoolRun, Integer, Microcopy> acts) implements DiskPoolSteps.Kind {

        @Override
        public @NonNull String about(@NonNull DiskPoolRun run, int part) {
            return this.aboutOf.apply(run, part);
        }

        @Override
        public @NonNull Microcopy act(@NonNull DiskPoolRun run, int part) {
            return this.acts.apply(run, part);
        }
    }

    // -- making ---------------------------------------------------------------------------------------------------

    private static @NonNull Microcopy claim(@NonNull DiskPoolRun run, int unused) {
        DiskPoolPlanner.Plan plan = DiskPools.planned(run.journal()).plan();
        for (DiskPoolPlanner.Layout layout : plan.layouts()) {
            List<String> args = new ArrayList<>(List.of(run.name(), layout.drive()));
            for (int number : layout.parts()) {
                args.add(cut(run, number));
            }
            run.arm(PrivilegedHelper.Verb.POOL_CLAIM, args.toArray(String[]::new));
        }
        return DiskPoolRun.words("pool_step_claimed").withArg("count", plan.layouts().size())
            .withArg("parts", plan.parts().size());
    }

    private static @NonNull Microcopy part(@NonNull DiskPoolRun run, int number) {
        String[] array = run.array(number).split(":", 2);
        List<String> members = run.members(number);
        run.arm(PrivilegedHelper.Verb.POOL_JOURNAL, run.name(), "make", array[0],
            String.valueOf((long) run.pool().get(DiskPoolModel.JOURNAL_MIB)));
        List<String> args = new ArrayList<>(List.of(run.name(), "make", array[0], array[1]));
        args.addAll(members);
        run.arm(PrivilegedHelper.Verb.POOL_PART, args.toArray(String[]::new));
        return DiskPoolRun.words("pool_step_part").withArg("number", number).withArg("members", members.size());
    }

    private static @NonNull Microcopy register(@NonNull DiskPoolRun run, int unused) {
        StorageAreas.Area area = null;
        for (StorageAreas.Area known : StorageAreas.of(run.server())) {
            if (known.root().equals(run.mount())) {
                area = known;
            }
        }
        if (area == null) {
            area = StorageAreas.register(run.server(), run.name(), run.mount(), run.shell());
        }
        return DiskPoolRun.words("pool_step_registered").withArg("area", area.words());
    }

    /** @return part {@code number} as pool-claim cuts it: {@code <part>:<start MiB>:<size MiB>:<uuid>} */
    private static @NonNull String cut(@NonNull DiskPoolRun run, int number) {
        Row part = run.part(number);
        long lo = part.get(DiskPoolPartModel.LO_MIB);
        long hi = part.get(DiskPoolPartModel.HI_MIB);
        return number + ":" + lo + ":" + (hi - lo) + ":" + part.get(DiskPoolPartModel.ARRAY_UUID);
    }

    // -- replacing a drive ----------------------------------------------------------------------------------------

    private static @NonNull Microcopy claimDrive(@NonNull DiskPoolRun run, int unused) {
        List<String> args = new ArrayList<>(List.of(run.name(), Objects.requireNonNull(run.planned("with"))));
        List<String> carries = run.plannedList("carries");
        for (String number : carries) {
            args.add(cut(run, Integer.parseInt(number)));
        }
        run.arm(PrivilegedHelper.Verb.POOL_CLAIM, args.toArray(String[]::new));
        return DiskPoolRun.words("pool_step_claimed_drive").withArg("serial", run.planned("with"))
            .withArg("parts", carries.size());
    }

    private static @NonNull Microcopy rebuild(@NonNull DiskPoolRun run, int number) {
        String old = Objects.requireNonNull(run.planned("old"));
        String with = Objects.requireNonNull(run.planned("with"));
        if (!run.members(number).contains(with)) {
            String uuid = run.array(number).split(":", 2)[1];
            run.arm(PrivilegedHelper.Verb.POOL_PART, run.name(), "fail", String.valueOf(number), uuid, old);
            run.arm(PrivilegedHelper.Verb.POOL_PART, run.name(), "add", String.valueOf(number), uuid, with);
            List<String> after = new ArrayList<>();
            for (String member : run.members(number)) {
                after.add(member.equals(old) ? with : member);
            }
            run.await(machine -> DiskPools.rebuildLeft(machine, number, after, with));
            run.replaceMember(number, old, with);
        }
        return DiskPoolRun.words("pool_step_rebuilt").withArg("number", number).withArg("serial", with);
    }

    private static @NonNull Microcopy swap(@NonNull DiskPoolRun run, int number) {
        String old = Objects.requireNonNull(run.planned("old"));
        String with = Objects.requireNonNull(run.planned("with"));
        if (!run.members(number).contains(with)) {
            String uuid = run.array(number).split(":", 2)[1];
            run.arm(PrivilegedHelper.Verb.POOL_PART, run.name(), "swap", String.valueOf(number), uuid, old, with);
            run.await(machine -> DiskPools.copyLeft(machine, number, with));
            // The copy is done: md marked the old member faulty, and this takes it out.
            run.arm(PrivilegedHelper.Verb.POOL_PART, run.name(), "swap", String.valueOf(number), uuid, old, with);
            run.replaceMember(number, old, with);
        }
        return DiskPoolRun.words("pool_step_copied").withArg("number", number).withArg("serial", with);
    }

    private static @NonNull Microcopy release(@NonNull DiskPoolRun run, int unused) {
        String old = Objects.requireNonNull(run.planned("old"));
        String with = Objects.requireNonNull(run.planned("with"));
        // The old drive is given back first: a records change before its arm ran would say a drive left the pool
        // that still carries its partitions; repeated after a cut, the arm answers "untouched" and the records follow.
        boolean present = run.machine().disks().containsKey(old);
        if (present) {
            run.arm(PrivilegedHelper.Verb.POOL_CLAIM, run.name(), old, "release");
        }
        for (Row part : run.parts()) {
            if (DiskPools.membersOf(part).contains(old)) {
                run.replaceMember(part.get(DiskPoolPartModel.NUMBER), old, with);
            }
        }
        int poolId = run.pool().get(DiskPoolModel.ID);
        int serverId = run.server().get(HostModel.ID);
        Models.get(HostDriveModel.class).find().where(HostDriveModel.SERVER_ID.eq(serverId))
            .where(HostDriveModel.SERIAL.eq(with)).assign(HostDriveModel.POOL_ID, poolId)
            .assign(HostDriveModel.POOL_ROLE, DiskPools.Role.MEMBER.token()).updateAll();
        forgetDrive(run, old);
        return DiskPoolRun.words(present ? "pool_step_released" : "pool_step_released_gone").withArg("serial", old);
    }

    /** The records of a drive that left the pool: it holds no role in it any more. */
    private static void forgetDrive(@NonNull DiskPoolRun run, @NonNull String serial) {
        Models.get(HostDriveModel.class).find().where(HostDriveModel.SERVER_ID.eq((int) run.server().get(HostModel.ID)))
            .where(HostDriveModel.SERIAL.eq(serial)).assign(HostDriveModel.POOL_ID, null)
            .assign(HostDriveModel.POOL_ROLE, null).updateAll();
    }

    // -- adding drives and growing --------------------------------------------------------------------------------

    private static @NonNull Microcopy extend(@NonNull DiskPoolRun run, int part) {
        List<String> args = new ArrayList<>(List.of(run.name(), "extend", String.valueOf(part),
            run.array(part).split(":", 2)[1]));
        if (Boolean.TRUE.equals(run.pool().get(DiskPoolModel.RESERVE))) {
            // A pool keeping a reserve grows its volume only up to what one failure leaves.
            args.add(String.valueOf(DiskPools.capBytes(run.parts(), run.machine())));
        }
        run.arm(PrivilegedHelper.Verb.POOL_VOLUME, args.toArray(String[]::new));
        return DiskPoolRun.words("pool_step_extended").withArg("number", part);
    }

    private static @NonNull Microcopy grow(@NonNull DiskPoolRun run, int part) {
        extend(run, part);
        return DiskPoolRun.words("pool_step_grown").withArg("mount", run.mount());
    }

    private static @NonNull Microcopy claimMore(@NonNull DiskPoolRun run, int unused) {
        Map<String, List<String>> layouts = layouts(run);
        for (Map.Entry<String, List<String>> layout : layouts.entrySet()) {
            List<String> args = new ArrayList<>(List.of(run.name(), layout.getKey()));
            for (String number : layout.getValue()) {
                args.add(cut(run, Integer.parseInt(number)));
            }
            run.arm(PrivilegedHelper.Verb.POOL_CLAIM, args.toArray(String[]::new));
        }
        return DiskPoolRun.words("pool_step_claimed_more").withArg("count", layouts.size());
    }

    private static @NonNull Microcopy build(@NonNull DiskPoolRun run, int number) {
        Microcopy made = part(run, number);
        String[] array = run.array(number).split(":", 2);
        run.arm(PrivilegedHelper.Verb.POOL_VOLUME, run.name(), "join", array[0], array[1]);
        return made;
    }

    private static @NonNull Microcopy shrink(@NonNull DiskPoolRun run, int unused) {
        PoolMachine machine = run.machine();
        List<long[]> moves = new ArrayList<>();
        for (Map<?, ?> widened : widenedAll(run)) {
            int number = ((Number) widened.get("part")).intValue();
            PoolMachine.Array array = machine.arrays().get(number);
            if (remade(run, number) || array == null || array.pvSize() == null) {
                continue;
            }
            moves.add(new long[] {array.pvSize(), DiskPoolGrowth.wider(array.pvSize(),
                stringsOf(widened.get("was_members")).size(), stringsOf(widened.get("members")).size())});
        }
        long shrink = DiskPoolGrowth.shortfall(Objects.requireNonNullElse(machine.groupFree(), 0L), moves);
        if (shrink <= 0) {
            return DiskPoolRun.words("pool_step_room");
        }
        List<Microcopy> lacking = DiskPoolGrowth.roomFor(run.name(), machine, shrink);
        if (!lacking.isEmpty()) {
            throw Violations.ofForm(lacking.get(0));
        }
        long volume = Objects.requireNonNull(machine.groupSize()) - Objects.requireNonNull(machine.groupFree());
        run.arm(PrivilegedHelper.Verb.POOL_VOLUME, run.name(), "shrink", String.valueOf(volume - shrink));
        return DiskPoolRun.words("pool_step_shrunk").withArg("bytes", shrink);
    }

    private static @NonNull Microcopy move(@NonNull DiskPoolRun run, int number) {
        return move(run, number, false);
    }

    /**
     * @param steer whether the data goes onto the parts the failed drive of the plan is no member of, when their free
     *              space holds it: moved onto a part that is itself degraded it would only be moved again
     */
    private static @NonNull Microcopy move(@NonNull DiskPoolRun run, int number, boolean steer) {
        if (!remade(run, number)) {
            String[] array = run.array(number).split(":", 2);
            List<String> onto = steer ? healthyRoom(run, number) : List.of();
            run.await(unused -> {
                List<String> args = new ArrayList<>(List.of(run.name(), "move", array[0], array[1]));
                args.addAll(onto);
                String said = run.arm(PrivilegedHelper.Verb.POOL_VOLUME, args.toArray(String[]::new)).trim();
                if (said.startsWith("moved")) {
                    return null;
                }
                // LVM says how far as a percentage: said as md's "done / total" so the one progress wording reads it.
                String percent = said.startsWith("moving ") ? said.substring("moving ".length()).trim() : "";
                return DiskPools.progressWords(number, percent.matches("\\d{1,3}(\\.\\d+)?")
                    ? "move " + Math.round(Double.parseDouble(percent) * 100) + " / 10000" : null);
            });
        }
        return DiskPoolRun.words("pool_step_moved").withArg("number", number);
    }

    /**
     * @return the built parts in the volume group the plan's failed drive is no member of, as {@code <part>:<uuid>},
     *         when their free space holds what part {@code number} uses; none otherwise (LVM then takes any)
     */
    private static @NonNull List<String> healthyRoom(@NonNull DiskPoolRun run, int number) {
        String failed = run.planned("failed");
        PoolMachine machine = run.machine();
        PoolMachine.Array moving = machine.arrays().get(number);
        long needed = moving == null ? 0 : Objects.requireNonNullElse(moving.pvUsed(), 0L);
        long free = 0;
        List<String> onto = new ArrayList<>();
        for (Row part : run.parts()) {
            int other = part.get(DiskPoolPartModel.NUMBER);
            PoolMachine.Array array = machine.arrays().get(other);
            if (other == number || array == null || array.pvSize() == null || array.pvUsed() == null
                    || DiskPools.membersOf(part).contains(failed)) {
                continue;
            }
            free += array.pvSize() - array.pvUsed();
            onto.add(DiskPools.arrayOf(part));
        }
        return free >= needed && !onto.isEmpty() ? onto : List.of();
    }

    private static @NonNull Microcopy remake(@NonNull DiskPoolRun run, int number) {
        Map<?, ?> widened = widened(run, number);
        String uuid = String.valueOf(widened.get("uuid"));
        List<String> members = stringsOf(widened.get("members"));
        if (!remade(run, number)) {
            // Every drive the part is made anew over must be there before the old array is stopped: one gone (a second
            // failure during the rebuild onto a reserve) leaves the moved part as it was, back in the volume group.
            List<String> gone = new ArrayList<>(members);
            gone.removeAll(run.machine().disks().keySet());
            if (!gone.isEmpty()) {
                run.arm(PrivilegedHelper.Verb.POOL_VOLUME, run.name(), "join", String.valueOf(number),
                    String.valueOf(widened.get("was_uuid")));
                throw new IllegalStateException("part " + number + " cannot be made anew: " + String.join(", ", gone)
                    + " is gone");
            }
            // The new array's UUID and members are the part's before anything is touched: a cut from here on leaves
            // a part the records name by its new array, whatever of the old one the machine still holds.
            Row part = run.part(number);
            part.set(DiskPoolPartModel.ARRAY_UUID, uuid);
            part.set(DiskPoolPartModel.MEMBERS, Zenit.DRY.toJson(members));
            Models.get(DiskPoolPartModel.class).save(part);
        }
        List<String> remove = new ArrayList<>(List.of(run.name(), "remove", String.valueOf(number),
            String.valueOf(widened.get("was_uuid"))));
        remove.addAll(stringsOf(widened.get("was_members")));
        run.arm(PrivilegedHelper.Verb.POOL_PART, remove.toArray(String[]::new));
        part(run, number);
        run.arm(PrivilegedHelper.Verb.POOL_VOLUME, run.name(), "join", String.valueOf(number), uuid);
        return DiskPoolRun.words("pool_step_remade").withArg("number", number).withArg("members", members.size());
    }

    private static @NonNull Microcopy retire(@NonNull DiskPoolRun run, int number) {
        Map<?, ?> widened = widened(run, number);
        if (!remade(run, number)) {
            // The old array goes first and the row follows: a row naming the new UUID before the arm ran would leave
            // the old array running under a UUID no record holds.
            List<String> remove = new ArrayList<>(List.of(run.name(), "remove", String.valueOf(number),
                String.valueOf(widened.get("was_uuid"))));
            remove.addAll(stringsOf(widened.get("was_members")));
            run.arm(PrivilegedHelper.Verb.POOL_PART, remove.toArray(String[]::new));
            run.arm(PrivilegedHelper.Verb.POOL_JOURNAL, run.name(), "remove", String.valueOf(number));
            Row part = run.part(number);
            part.set(DiskPoolPartModel.ARRAY_UUID, String.valueOf(widened.get("uuid")));
            part.set(DiskPoolPartModel.MEMBERS, Zenit.DRY.toJson(stringsOf(widened.get("members"))));
            part.set(DiskPoolPartModel.BUILT, false);
            part.set(DiskPoolPartModel.STATE, null);
            part.set(DiskPoolPartModel.SYNC, null);
            part.set(DiskPoolPartModel.JOURNAL_VOLUME, null);
            part.set(DiskPoolPartModel.MEMBER_STATE, null);
            Models.get(DiskPoolPartModel.class).save(part);
        }
        return DiskPoolRun.words("pool_step_retired").withArg("number", number);
    }

    private static @NonNull Microcopy letGo(@NonNull DiskPoolRun run, int unused) {
        String failed = Objects.requireNonNull(run.planned("failed"));
        PoolMachine.Disk disk = run.machine().disks().get(failed);
        boolean emptied = false;
        if (disk != null && disk.partitions().values().stream()
                .anyMatch(label -> label.startsWith(DiskPools.PREFIX + run.name() + "-p"))) {
            try {
                run.arm(PrivilegedHelper.Verb.POOL_CLAIM, run.name(), failed, "release");
                emptied = true;
            } catch (IllegalStateException refused) {
                // A failing drive may refuse to be wiped: it is out of every part already, and a person takes it out.
                Blast.log("POOLS:", failed, "could not be emptied -", refused.getMessage());
            }
        }
        forgetDrive(run, failed);
        return DiskPoolRun.words(emptied ? "pool_step_let_go_emptied" : "pool_step_let_go").withArg("serial", failed);
    }

    /** @return whether part {@code number} is made anew already: its row names the new array */
    private static boolean remade(@NonNull DiskPoolRun run, int number) {
        return String.valueOf(widened(run, number).get("uuid")).equals(run.part(number).get(
            DiskPoolPartModel.ARRAY_UUID));
    }

    /** @return per drive of the grown pool, the parts it carries, as the journal's plan holds them */
    static @NonNull Map<String, List<String>> layouts(@NonNull DiskPoolRun run) {
        Map<String, List<String>> layouts = new LinkedHashMap<>();
        if (run.plan().get("layouts") instanceof Map<?, ?> listed) {
            listed.forEach((serial, parts) -> layouts.put(String.valueOf(serial), stringsOf(parts)));
        }
        return layouts;
    }

    /** @return every widened part as the journal's plan holds it: its number, old and new array and members */
    static @NonNull List<Map<?, ?>> widenedAll(@NonNull DiskPoolRun run) {
        List<Map<?, ?>> widened = new ArrayList<>();
        if (run.plan().get("widen") instanceof List<?> listed) {
            for (Object entry : listed) {
                if (entry instanceof Map<?, ?> part) {
                    widened.add(part);
                }
            }
        }
        return widened;
    }

    /** @return widened part {@code number} as the journal's plan holds it */
    private static @NonNull Map<?, ?> widened(@NonNull DiskPoolRun run, int number) {
        for (Map<?, ?> part : widenedAll(run)) {
            if (part.get("part") instanceof Number listed && listed.intValue() == number) {
                return part;
            }
        }
        throw new IllegalStateException("the journal's plan does not widen part " + number);
    }

    /** @return a plan's list as text, whole numbers without a fraction */
    static @NonNull List<String> stringsOf(@Nullable Object listed) {
        List<String> strings = new ArrayList<>();
        if (listed instanceof List<?> values) {
            for (Object value : values) {
                strings.add(value instanceof Number number ? String.valueOf(number.longValue()) : String.valueOf(value));
            }
        }
        return strings;
    }
}
