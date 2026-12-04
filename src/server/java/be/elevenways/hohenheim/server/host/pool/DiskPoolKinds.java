package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.host.pool.DiskPoolPlanner;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.DiskPoolPartModel;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.StorageAreas;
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
        Models.get(HostDriveModel.class).find().where(HostDriveModel.SERVER_ID.eq(serverId))
            .where(HostDriveModel.SERIAL.eq(old)).assign(HostDriveModel.POOL_ID, null)
            .assign(HostDriveModel.POOL_ROLE, null).updateAll();
        if (!run.machine().disks().containsKey(old)) {
            return DiskPoolRun.words("pool_step_released_gone").withArg("serial", old);
        }
        run.arm(PrivilegedHelper.Verb.POOL_CLAIM, run.name(), old, "release");
        return DiskPoolRun.words("pool_step_released").withArg("serial", old);
    }

    // -- adding drives and growing --------------------------------------------------------------------------------

    private static @NonNull Microcopy extend(@NonNull DiskPoolRun run, int part) {
        run.arm(PrivilegedHelper.Verb.POOL_VOLUME, run.name(), "extend", String.valueOf(part),
            run.array(part).split(":", 2)[1]);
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
        if (!remade(run, number)) {
            String[] array = run.array(number).split(":", 2);
            run.await(unused -> {
                String said = run.arm(PrivilegedHelper.Verb.POOL_VOLUME, run.name(), "move", array[0], array[1])
                    .trim();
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

    private static @NonNull Microcopy remake(@NonNull DiskPoolRun run, int number) {
        Map<?, ?> widened = widened(run, number);
        String uuid = String.valueOf(widened.get("uuid"));
        List<String> members = stringsOf(widened.get("members"));
        if (!remade(run, number)) {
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
