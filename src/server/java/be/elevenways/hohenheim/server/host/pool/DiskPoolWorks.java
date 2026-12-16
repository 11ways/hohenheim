package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.DiskPoolPartModel;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.registry.Registry;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * THE kinds of work an operation on a disk pool does: making a pool, replacing one of its drives, taking it apart;
 * each its stages, its steps and how a settle judges it after a cut.
 *
 * AIDEV-NOTE: a growing vocabulary (adding a drive and growing come next), one registry. Only a making is taken apart
 * when it fails or a drive it needs is gone: it holds no data yet. A replacement is never undone (the parts it rebuilt
 * are the pool's): it goes on while its new drive is there and is dropped where it stands when that drive is gone.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public final class DiskPoolWorks {

    public static final Registry<DiskPoolSteps.Work> REGISTRY = Registry.autoLoaded(HohenheimIds.id("disk_pool_work"));

    /** A new pool made (design 2.3 A). */
    public static final DiskPoolSteps.Work MAKE = register(new Make());

    /** One drive of a pool replaced by another, rebuilt onto it or copied while it serves (design 2.3 D). */
    public static final DiskPoolSteps.Work REPLACE = register(new Replace());

    /** A pool taken apart on request, its drives given back empty (design 2.3 I). */
    public static final DiskPoolSteps.Work TAKE_APART = register(new TakeApart());

    /** Drives added to a pool and the pool grown over them, part by part (design 2.3 C). */
    public static final DiskPoolSteps.Work ADD = register(new Add());

    /** A failed drive's parts made anew one narrower over the drives left, through the pool's reserve (N4). */
    public static final DiskPoolSteps.Work ONTO_RESERVE = register(new OntoReserve());

    /** The next part built ahead of the data that reaches the built ones (design 2.3 B). */
    public static final DiskPoolSteps.Work AHEAD = register(new Ahead());

    /** A pool of drives as they are made: its drives joined as they are, its area and its shared folder (D1 2A). */
    public static final DiskPoolSteps.Work ADOPT = register(new Adopt());

    /** A pool of one drive made: the drive erased, given its filesystem and mounted, then its storage area. */
    public static final DiskPoolSteps.Work FORMAT = register(new Format());

    private DiskPoolWorks() {
    }

    /** @return the work a stored token names, null for one this build does not know */
    public static DiskPoolSteps.@Nullable Work ofToken(@Nullable String token) {
        return token == null || !token.matches("[a-z_]{1,32}") ? null : REGISTRY.get(HohenheimIds.id(token));
    }

    /** @return the steps that make a pool whose first {@code built} parts are built now, in order */
    public static @NonNull List<DiskPoolSteps.Step> making(int built) {
        List<DiskPoolSteps.Step> steps = new ArrayList<>();
        steps.add(new DiskPoolSteps.Step(DiskPoolKinds.CLAIM, 0));
        for (int part = 1; part <= built; part++) {
            steps.add(new DiskPoolSteps.Step(DiskPoolKinds.PART, part));
        }
        steps.add(new DiskPoolSteps.Step(DiskPoolKinds.VOLUME, 0));
        for (int part = 2; part <= built; part++) {
            steps.add(new DiskPoolSteps.Step(DiskPoolKinds.EXTEND, part));
        }
        steps.add(new DiskPoolSteps.Step(DiskPoolKinds.REGISTER, 0));
        return List.copyOf(steps);
    }

    /**
     * @param swap  whether the old drive serves on while it is copied ({@code --replace}), else it is rebuilt
     * @param order the built parts in the order they are done, the least protected first
     * @return the steps that replace a drive, in order
     */
    public static @NonNull List<DiskPoolSteps.Step> replacing(boolean swap, @NonNull List<Integer> order) {
        List<DiskPoolSteps.Step> steps = new ArrayList<>();
        steps.add(new DiskPoolSteps.Step(DiskPoolKinds.CLAIM_DRIVE, 0));
        for (int part : order) {
            steps.add(new DiskPoolSteps.Step(swap ? DiskPoolKinds.SWAP : DiskPoolKinds.REBUILD, part));
        }
        steps.add(new DiskPoolSteps.Step(DiskPoolKinds.RELEASE, 0));
        return List.copyOf(steps);
    }

    private static DiskPoolSteps.@NonNull Work register(DiskPoolSteps.@NonNull Work work) {
        REGISTRY.add(work.id(), DiskPoolWorks.class, work);
        return work;
    }

    /** @return the pool as stored now */
    private static @NonNull Row stored(@NonNull DiskPoolRun run) {
        return Objects.requireNonNull(Models.get(DiskPoolModel.class).findById(run.pool().get(DiskPoolModel.ID)));
    }

    private static final class Make implements DiskPoolSteps.Work {

        @Override public @NonNull Identifier id() { return HohenheimIds.id("make"); }

        @Override
        public @NonNull List<String> stages() {
            return List.of("claim", "parts", "volume", "register");
        }

        @Override
        public @NonNull List<DiskPoolSteps.Step> steps(@NonNull DiskPoolRun run) {
            return making(DiskPools.planned(run.journal()).built());
        }

        /** Finished when its journal names a known step and every drive of its plan is there; else taken apart. */
        @Override
        public DiskPoolSteps.@NonNull Decision decide(DiskPoolSteps.@Nullable Step reached, @NonNull Map<?, ?> plan,
                                                      @NonNull Collection<String> present) {
            if (reached == null) {
                return DiskPoolSteps.Decision.TAKE_APART;
            }
            List<String> serials = new ArrayList<>();
            if (plan.get("drives") instanceof List<?> drives) {
                for (Object drive : drives) {
                    if (drive instanceof Map<?, ?> listed) {
                        serials.add(String.valueOf(listed.get("serial")));
                    }
                }
            }
            return !serials.isEmpty() && present.containsAll(serials) ? DiskPoolSteps.Decision.FINISH
                : DiskPoolSteps.Decision.TAKE_APART;
        }

        @Override public boolean undoneOnFailure() { return true; }

        @Override
        public @NonNull Microcopy finished(@NonNull DiskPoolRun run) {
            Row pool = stored(run);
            Long built = pool.get(DiskPoolModel.BUILT_BYTES);
            return DiskPoolRun.words("pool_made").withArg("name", run.name()).withArg("server", run.serverName())
                .withArg("usable", built == null ? 0L : built).withArg("mount", pool.get(DiskPoolModel.MOUNT_POINT));
        }
    }

    private static final class Replace implements DiskPoolSteps.Work {

        @Override public @NonNull Identifier id() { return HohenheimIds.id("replace"); }

        @Override
        public @NonNull List<String> stages() {
            return List.of("claim", "rebuild", "release");
        }

        @Override
        public @NonNull List<DiskPoolSteps.Step> steps(@NonNull DiskPoolRun run) {
            List<Integer> order = new ArrayList<>();
            for (String part : run.plannedList("order")) {
                order.add(Integer.parseInt(part));
            }
            return replacing(Boolean.parseBoolean(run.planned("swap")), order);
        }

        /** Goes on while the new drive is there; a step this build does not know is held for a person. */
        @Override
        public DiskPoolSteps.@NonNull Decision decide(DiskPoolSteps.@Nullable Step reached, @NonNull Map<?, ?> plan,
                                                      @NonNull Collection<String> present) {
            if (reached == null) {
                return DiskPoolSteps.Decision.HOLD;
            }
            return present.contains(String.valueOf(plan.get("with"))) ? DiskPoolSteps.Decision.FINISH
                : DiskPoolSteps.Decision.DROP;
        }

        @Override public boolean undoneOnFailure() { return false; }

        @Override
        public @NonNull Microcopy finished(@NonNull DiskPoolRun run) {
            return DiskPoolRun.words("pool_replaced").withArg("name", run.name()).withArg("old", run.planned("old"))
                .withArg("with", run.planned("with"));
        }
    }

    private static final class TakeApart implements DiskPoolSteps.Work {

        @Override public @NonNull Identifier id() { return HohenheimIds.id("take_apart"); }

        @Override
        public @NonNull List<String> stages() {
            return List.of("take_apart");
        }

        /** Its one step is the taking apart itself, which a journal going back runs ({@link DiskPools#takeApart}). */
        @Override
        public @NonNull List<DiskPoolSteps.Step> steps(@NonNull DiskPoolRun run) {
            return List.of();
        }

        @Override
        public DiskPoolSteps.@NonNull Decision decide(DiskPoolSteps.@Nullable Step reached, @NonNull Map<?, ?> plan,
                                                      @NonNull Collection<String> present) {
            return DiskPoolSteps.Decision.HOLD;
        }

        @Override public boolean undoneOnFailure() { return true; }

        @Override
        public @NonNull Microcopy finished(@NonNull DiskPoolRun run) {
            return DiskPoolRun.words("pool_taken_apart").withArg("name", run.name())
                .withArg("server", run.serverName());
        }
    }

    private static final class Add implements DiskPoolSteps.Work {

        @Override public @NonNull Identifier id() { return HohenheimIds.id("add"); }

        @Override
        public @NonNull List<String> stages() {
            return List.of("claim", "build", "move", "grow");
        }

        /** Claim, the new parts built, room made when it lacks, each widened part moved and made anew, grown last. */
        @Override
        public @NonNull List<DiskPoolSteps.Step> steps(@NonNull DiskPoolRun run) {
            List<DiskPoolSteps.Step> steps = new ArrayList<>();
            steps.add(new DiskPoolSteps.Step(DiskPoolKinds.CLAIM_MORE, 0));
            for (String part : run.plannedList("build")) {
                steps.add(new DiskPoolSteps.Step(DiskPoolKinds.BUILD, Integer.parseInt(part)));
            }
            List<Map<?, ?>> widened = DiskPoolKinds.widenedAll(run);
            if (!widened.isEmpty()) {
                steps.add(new DiskPoolSteps.Step(DiskPoolKinds.SHRINK, 0));
            }
            for (Map<?, ?> part : widened) {
                int number = ((Number) part.get("part")).intValue();
                steps.add(new DiskPoolSteps.Step(DiskPoolKinds.MOVE, number));
                steps.add(new DiskPoolSteps.Step(DiskPoolKinds.REMAKE, number));
            }
            steps.add(new DiskPoolSteps.Step(DiskPoolKinds.GROW, Integer.parseInt(Objects.requireNonNull(
                run.planned("grow")).replaceAll("\\.0$", ""))));
            return List.copyOf(steps);
        }

        /** Goes on while every added drive is there; one that is gone, or a step this build does not know, is held. */
        @Override
        public DiskPoolSteps.@NonNull Decision decide(DiskPoolSteps.@Nullable Step reached, @NonNull Map<?, ?> plan,
                                                      @NonNull Collection<String> present) {
            if (reached == null || !(plan.get("added") instanceof List<?> added)) {
                return DiskPoolSteps.Decision.HOLD;
            }
            for (Object serial : added) {
                if (!present.contains(String.valueOf(serial))) {
                    return DiskPoolSteps.Decision.HOLD;
                }
            }
            return DiskPoolSteps.Decision.FINISH;
        }

        @Override public boolean undoneOnFailure() { return false; }

        @Override
        public @NonNull Microcopy finished(@NonNull DiskPoolRun run) {
            Row pool = stored(run);
            return DiskPoolRun.words("pool_grown").withArg("name", run.name())
                .withArg("drives", String.join(", ", run.plannedList("added")))
                .withArg("usable", Objects.requireNonNullElse(pool.get(DiskPoolModel.BUILT_BYTES), 0L));
        }
    }

    private static final class OntoReserve implements DiskPoolSteps.Work {

        @Override public @NonNull Identifier id() { return HohenheimIds.id("onto_reserve"); }

        @Override
        public @NonNull List<String> stages() {
            return List.of("build", "narrow", "let_go");
        }

        /**
         * The parts not built yet built over the drives left first (room for the moves), then each built part the
         * failed drive was in, the emptiest first: moved aside, made anew one narrower or given back; the drive last.
         */
        @Override
        public @NonNull List<DiskPoolSteps.Step> steps(@NonNull DiskPoolRun run) {
            List<DiskPoolSteps.Step> steps = new ArrayList<>();
            for (String part : run.plannedList("build")) {
                steps.add(new DiskPoolSteps.Step(DiskPoolKinds.BUILD, Integer.parseInt(part)));
            }
            for (Map<?, ?> part : DiskPoolKinds.widenedAll(run)) {
                int number = ((Number) part.get("part")).intValue();
                steps.add(new DiskPoolSteps.Step(DiskPoolKinds.NARROW_MOVE, number));
                steps.add(new DiskPoolSteps.Step(Boolean.TRUE.equals(part.get("retire")) ? DiskPoolKinds.RETIRE
                    : DiskPoolKinds.NARROW, number));
            }
            steps.add(new DiskPoolSteps.Step(DiskPoolKinds.LET_GO, 0));
            return List.copyOf(steps);
        }

        /**
         * Goes on while every drive the parts are made anew over is there; one more gone (a second failure during
         * the rebuild) drops it where it stands: what it made anew is the pool's, the rest waits for a person.
         */
        @Override
        public DiskPoolSteps.@NonNull Decision decide(DiskPoolSteps.@Nullable Step reached, @NonNull Map<?, ?> plan,
                                                      @NonNull Collection<String> present) {
            if (reached == null) {
                return DiskPoolSteps.Decision.HOLD;
            }
            return present.containsAll(DiskPoolKinds.stringsOf(plan.get("survivors")))
                ? DiskPoolSteps.Decision.FINISH : DiskPoolSteps.Decision.DROP;
        }

        @Override public boolean undoneOnFailure() { return false; }

        @Override
        public @NonNull Microcopy finished(@NonNull DiskPoolRun run) {
            return DiskPoolRun.words("pool_reserve_rebuilt").withArg("name", run.name())
                .withArg("failed", run.planned("failed"));
        }

        /**
         * Joins back into the volume group every part a move emptied that was not made anew yet: dropped between its
         * move and its remake, it would stay built and outside the pool's volume. Says how many drives are gone: the
         * failed one and every survivor the machine no longer holds.
         */
        @Override
        public @NonNull Microcopy dropped(@NonNull DiskPoolRun run) {
            Collection<String> present = run.machine().disks().keySet();
            int gone = 1;
            for (String survivor : DiskPoolKinds.stringsOf(run.plan().get("survivors"))) {
                if (!present.contains(survivor)) {
                    gone++;
                }
            }
            for (Map<?, ?> part : DiskPoolKinds.widenedAll(run)) {
                int number = ((Number) part.get("part")).intValue();
                String was = String.valueOf(part.get("was_uuid"));
                if (was.equals(run.part(number).get(DiskPoolPartModel.ARRAY_UUID))
                        && run.machine().arrays().get(number) != null) {
                    try {
                        run.arm(PrivilegedHelper.Verb.POOL_VOLUME, run.name(), "join", String.valueOf(number), was);
                    } catch (IllegalStateException unjoined) {
                        // A part that lost more drives than it may (a third drive gone) cannot be joined: the drop
                        // goes on, and the pool's health says the part stopped.
                        Blast.log("POOLS: part", number, "of", run.name(), "could not join its volume group again -",
                            unjoined.getMessage());
                    }
                }
            }
            return DiskPoolRun.words("pool_reserve_dropped").withArg("name", run.name()).withArg("gone", gone);
        }
    }

    private static final class Ahead implements DiskPoolSteps.Work {

        @Override public @NonNull Identifier id() { return HohenheimIds.id("ahead"); }

        @Override
        public @NonNull List<String> stages() {
            return List.of("build", "grow");
        }

        /** The part built over its members and joined, then the volume and its filesystem grown over it. */
        @Override
        public @NonNull List<DiskPoolSteps.Step> steps(@NonNull DiskPoolRun run) {
            int part = Integer.parseInt(Objects.requireNonNull(run.planned("part")).replaceAll("\\.0$", ""));
            return List.of(new DiskPoolSteps.Step(DiskPoolKinds.BUILD, part),
                new DiskPoolSteps.Step(DiskPoolKinds.GROW, part));
        }

        /** Goes on while every member of the part is there; one gone, or a step this build does not know, is held. */
        @Override
        public DiskPoolSteps.@NonNull Decision decide(DiskPoolSteps.@Nullable Step reached, @NonNull Map<?, ?> plan,
                                                      @NonNull Collection<String> present) {
            if (reached == null) {
                return DiskPoolSteps.Decision.HOLD;
            }
            return present.containsAll(DiskPoolKinds.stringsOf(plan.get("members"))) ? DiskPoolSteps.Decision.FINISH
                : DiskPoolSteps.Decision.HOLD;
        }

        @Override public boolean undoneOnFailure() { return false; }

        @Override
        public @NonNull Microcopy finished(@NonNull DiskPoolRun run) {
            Row pool = stored(run);
            return DiskPoolRun.words("pool_built_ahead").withArg("name", run.name())
                .withArg("number", Integer.parseInt(Objects.requireNonNull(run.planned("part"))
                    .replaceAll("\\.0$", "")))
                .withArg("usable", Objects.requireNonNullElse(pool.get(DiskPoolModel.BUILT_BYTES), 0L));
        }
    }

    private static final class Adopt implements DiskPoolSteps.Work {

        @Override public @NonNull Identifier id() { return HohenheimIds.id("adopt"); }

        @Override
        public @NonNull List<String> stages() {
            return List.of("adopt", "register", "folder");
        }

        @Override
        public @NonNull List<DiskPoolSteps.Step> steps(@NonNull DiskPoolRun run) {
            return List.of(new DiskPoolSteps.Step(DiskPoolKinds.ADOPT, 0),
                new DiskPoolSteps.Step(DiskPoolKinds.REGISTER, 0), new DiskPoolSteps.Step(DiskPoolKinds.FOLDER, 0));
        }

        /**
         * Finished when its journal names a known step and every drive of its plan is there; else taken apart, which
         * unmounts and forgets and leaves every file on its drive.
         */
        @Override
        public DiskPoolSteps.@NonNull Decision decide(DiskPoolSteps.@Nullable Step reached, @NonNull Map<?, ?> plan,
                                                      @NonNull Collection<String> present) {
            return whileDrivesThere(reached, plan, present);
        }

        @Override public boolean undoneOnFailure() { return true; }

        @Override
        public @NonNull Microcopy finished(@NonNull DiskPoolRun run) {
            return DiskPoolRun.words("pool_join_made").withArg("name", run.name())
                .withArg("server", run.serverName()).withArg("mount", run.mount());
        }
    }

    private static final class Format implements DiskPoolSteps.Work {

        @Override public @NonNull Identifier id() { return HohenheimIds.id("format"); }

        @Override
        public @NonNull List<String> stages() {
            return List.of("format", "register");
        }

        @Override
        public @NonNull List<DiskPoolSteps.Step> steps(@NonNull DiskPoolRun run) {
            return List.of(new DiskPoolSteps.Step(DiskPoolKinds.FORMAT, 0),
                new DiskPoolSteps.Step(DiskPoolKinds.REGISTER, 0));
        }

        /**
         * Finished when its journal names a known step and its drive is there (the helper finds a filesystem it made
         * already as it is); else taken apart, which gives the drive back empty.
         */
        @Override
        public DiskPoolSteps.@NonNull Decision decide(DiskPoolSteps.@Nullable Step reached, @NonNull Map<?, ?> plan,
                                                      @NonNull Collection<String> present) {
            return whileDrivesThere(reached, plan, present);
        }

        @Override public boolean undoneOnFailure() { return true; }

        @Override
        public @NonNull Microcopy finished(@NonNull DiskPoolRun run) {
            return DiskPoolRun.words("pool_one_made").withArg("name", run.name())
                .withArg("server", run.serverName()).withArg("mount", run.mount());
        }
    }

    /**
     * @return a making that holds no data yet, judged after a cut: finished when its journal names a known step and
     *         every drive of its plan is there, else taken apart
     */
    private static DiskPoolSteps.@NonNull Decision whileDrivesThere(DiskPoolSteps.@Nullable Step reached,
                                                                     @NonNull Map<?, ?> plan,
                                                                     @NonNull Collection<String> present) {
        List<String> drives = DiskPoolKinds.stringsOf(plan.get("drives"));
        return reached != null && !drives.isEmpty() && present.containsAll(drives)
            ? DiskPoolSteps.Decision.FINISH : DiskPoolSteps.Decision.TAKE_APART;
    }
}
