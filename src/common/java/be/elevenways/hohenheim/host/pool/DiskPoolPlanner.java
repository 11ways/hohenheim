package be.elevenways.hohenheim.host.pool;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * THE layout rule of a disk pool with two drives of protection: drives in, the slices, their parts, every drive's
 * partitions, the usable and waiting space and, for a change of a pool that exists, the ordered work it implies.
 *
 * AIDEV-NOTE: a pure rule (design 2.2), asked nothing of any machine, so it draws the plan screen's preview too. A
 * drive's usable size is its size in whole units less one unit (room for the partition table and a replacement of the
 * same printed size that is a few MB smaller); the unit is a GiB ({@link #UNIT_MIB}), smaller only for a drill on small
 * virtual disks, which keeps the very rule at a smaller scale. A slice reached by fewer than four drives is WAITING:
 * its space is on the drives and in no array, as Synology's SHR-2 leaves space above the fourth-largest drive unused.
 * A planned slice is cut into equal parts of at most {@link #PART_GIB} GiB, each one array when it is needed; a change
 * of a pool always answers with the plan a NEW pool of the same drives gets, and its work touches only the parts
 * already built.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DiskPoolPlanner {

    /** The height of a part: the one constant of the layout (a 32 TB drive stays within 128 partitions). */
    public static final long PART_GIB = 256;

    /** The fewest drives that reach a planned slice: two-drive protection is RAID 6, which needs four. */
    public static final int LEAST_DRIVES = 4;

    /** The drives one slice of protection sets aside. */
    public static final int PROTECTION = 2;

    /** The unit a drive's usable size is counted in: a GiB, as the rule's room of one unit at each drive's end is. */
    public static final long UNIT_MIB = 1024;

    private static final long MIB_PER_GIB = 1024;

    private static final long BYTES_PER_MIB = 1024L * 1024;

    /**
     * One drive the planner lays out.
     *
     * @param id        what the drive is known by (its serial), never where the kernel put it
     * @param sizeBytes its size as the drive reports it
     */
    public record Drive(@NonNull String id, long sizeBytes) {

        public Drive {
            Objects.requireNonNull(id, "id cannot be null");
        }

        /** @return its usable size in MiB: its whole units of {@code unitMib} less one, never below zero */
        public long usableMib(long unitMib) {
            return Math.max(0, this.sizeBytes / (unitMib * BYTES_PER_MIB) - 1) * unitMib;
        }
    }

    /**
     * A range of every drive that reaches it, from one boundary to the next.
     *
     * @param loMib   where it starts on each drive
     * @param hiMib   where it ends
     * @param members the drives that reach it, by id
     * @param planned whether enough drives reach it to protect it; else its space waits
     */
    public record Slice(long loMib, long hiMib, @NonNull List<String> members, boolean planned) {

        /** @return its height on each drive */
        public long heightMib() {
            return this.hiMib - this.loMib;
        }

        /** @return what it gives the pool, in MiB: zero for a waiting slice */
        public long usableMib() {
            return this.planned ? this.heightMib() * (this.members.size() - PROTECTION) : 0;
        }
    }

    /**
     * One part of a planned slice: one array when it is built, one partition on each of its members.
     *
     * @param number  its number in the volume's order, from 1
     * @param loMib   where it starts on each member
     * @param hiMib   where it ends
     * @param members its drives, by id
     */
    public record Part(int number, long loMib, long hiMib, @NonNull List<String> members) {

        /** @return its height on each member */
        public long heightMib() {
            return this.hiMib - this.loMib;
        }

        /** @return what it gives the pool, in MiB */
        public long usableMib() {
            return this.heightMib() * (this.members.size() - PROTECTION);
        }
    }

    /**
     * What one drive holds in a plan.
     *
     * @param drive      the drive's id
     * @param parts      the numbers of the parts it carries a partition of, in order
     * @param waitingMib the space on it that is in no part
     */
    public record Layout(@NonNull String drive, @NonNull List<Integer> parts, long waitingMib) {
    }

    /**
     * A plan of drives as a new pool, or why there is none.
     *
     * @param refusal    why no pool is made of these drives, null for a plan
     * @param slices     every slice, planned and waiting, from the bottom of the drives up
     * @param parts      every part of the planned slices, in the volume's order
     * @param layouts    per drive, in the order given, what it holds
     * @param usableMib  what the pool offers before its filesystem
     * @param waitingMib the space on the drives no part uses yet
     * @param waiting    each waiting slice's reason in words
     */
    public record Plan(@Nullable Microcopy refusal, @NonNull List<Slice> slices, @NonNull List<Part> parts,
                       @NonNull List<Layout> layouts, long usableMib, long waitingMib,
                       @NonNull List<Microcopy> waiting) {

        /** @return whether these drives make a pool */
        public boolean made() {
            return this.refusal == null;
        }

        /** @return the slices that are built as RAID 6 */
        public @NonNull List<Slice> planned() {
            return this.slices.stream().filter(Slice::planned).toList();
        }
    }

    /** What one step of a change does to a part that is built. */
    public enum WorkKind {

        /** A failed drive's place in the part is filled by its replacement; the part has less protection meanwhile. */
        REPAIR,

        /** A healthy drive's place is copied onto its larger replacement while the old one stays in service. */
        COPY,

        /** The part is moved aside and made anew over more drives, or cut where a new boundary runs through it. */
        WIDEN
    }

    /**
     * One step of a change, on one part that is built.
     *
     * @param kind    what is done to it
     * @param part    the part's number before the change
     * @param sizeMib the data the step moves at most: the part's height on one drive for a repair or copy, the part's
     *                whole usable space for a widening
     * @param members the drives the part has afterwards
     */
    public record Work(@NonNull WorkKind kind, int part, long sizeMib, @NonNull List<String> members) {
    }

    /**
     * A change of a pool that exists.
     *
     * @param refusal why the change is not made, null when it is
     * @param after   the plan a new pool of the drives afterwards gets; null when refused
     * @param work    the steps on built parts, in the order they run
     */
    public record Change(@Nullable Microcopy refusal, @Nullable Plan after, @NonNull List<Work> work) {

        static @NonNull Change refused(@NonNull Microcopy why) {
            return new Change(why, null, List.of());
        }
    }

    private DiskPoolPlanner() {
    }

    /** @return the layout a new pool of {@code drives} gets, or its refusal */
    public static @NonNull Plan plan(@NonNull List<Drive> drives) {
        return plan(drives, PART_GIB * MIB_PER_GIB);
    }

    /** {@link #plan(List, long, long)} with drives counted in GiB. */
    public static @NonNull Plan plan(@NonNull List<Drive> drives, long partMib) {
        return plan(drives, partMib, UNIT_MIB);
    }

    /**
     * {@link #plan(List)} with parts of at most {@code partMib} in place of {@link #PART_GIB} and drives counted in
     * units of {@code unitMib}: the one rule, at the scale a drill on small virtual disks takes it down to.
     */
    public static @NonNull Plan plan(@NonNull List<Drive> drives, long partMib, long unitMib) {
        if (drives.size() < LEAST_DRIVES) {
            return new Plan(HohenheimMicrocopy.DISK_POOL.of("pool_too_few_drives").withArg("count", drives.size())
                .withArg("least", LEAST_DRIVES), List.of(), List.of(), List.of(), 0, 0, List.of());
        }
        TreeSet<Long> bounds = new TreeSet<>();
        for (Drive drive : drives) {
            bounds.add(drive.usableMib(unitMib));
        }
        List<Slice> slices = new ArrayList<>();
        List<Part> parts = new ArrayList<>();
        List<Microcopy> waiting = new ArrayList<>();
        long lo = 0;
        long usable = 0;
        long waits = 0;
        for (long hi : bounds) {
            if (hi <= lo) {
                continue;
            }
            List<String> members = new ArrayList<>();
            for (Drive drive : drives) {
                if (drive.usableMib(unitMib) >= hi) {
                    members.add(drive.id());
                }
            }
            boolean planned = members.size() >= LEAST_DRIVES;
            Slice slice = new Slice(lo, hi, List.copyOf(members), planned);
            slices.add(slice);
            if (planned) {
                usable += slice.usableMib();
                long count = (slice.heightMib() + partMib - 1) / partMib;
                long height = slice.heightMib() / count;
                for (long index = 0; index < count; index++) {
                    long start = lo + index * height;
                    parts.add(new Part(parts.size() + 1, start, start + height, slice.members()));
                }
            } else {
                waits += slice.heightMib() * members.size();
                waiting.add(HohenheimMicrocopy.DISK_POOL.of("pool_waiting_reason")
                    .withArg("space", slice.heightMib() * members.size() * BYTES_PER_MIB)
                    .withArg("drives", members.size())
                    .withArg("more", LEAST_DRIVES - members.size())
                    .withArg("size", hi * BYTES_PER_MIB));
            }
            lo = hi;
        }
        List<Layout> layouts = new ArrayList<>();
        for (Drive drive : drives) {
            List<Integer> on = new ArrayList<>();
            for (Part part : parts) {
                if (part.members().contains(drive.id())) {
                    on.add(part.number());
                }
            }
            long inParts = 0;
            for (Slice slice : slices) {
                if (slice.planned() && slice.members().contains(drive.id())) {
                    inParts += slice.heightMib();
                }
            }
            layouts.add(new Layout(drive.id(), List.copyOf(on), drive.usableMib(unitMib) - inParts));
        }
        return new Plan(null, List.copyOf(slices), List.copyOf(parts), List.copyOf(layouts), usable, waits,
            List.copyOf(waiting));
    }

    /** {@link #add(Plan, List, int, List, long, long)} with parts of {@link #PART_GIB}, drives counted in GiB. */
    public static @NonNull Change add(@NonNull Plan before, @NonNull List<Drive> drives, int built,
                                      @NonNull List<Drive> added) {
        return add(before, drives, built, added, PART_GIB * MIB_PER_GIB, UNIT_MIB);
    }

    /**
     * Adds drives to a pool: the plan a new pool of all its drives gets, and every built part made anew wider or cut.
     *
     * @param built   how many parts of {@code before} are built, from the first: a pool fills from the front
     * @param partMib the part height the pool was planned with
     * @param unitMib the unit its drives were counted in
     */
    public static @NonNull Change add(@NonNull Plan before, @NonNull List<Drive> drives, int built,
                                      @NonNull List<Drive> added, long partMib, long unitMib) {
        // A pool always has parts; a refused plan has none, and every drive is measured against no part.
        long smallest = before.parts().isEmpty() ? 0 : Long.MAX_VALUE;
        for (Part part : before.parts()) {
            smallest = Math.min(smallest, part.heightMib());
        }
        for (Drive drive : added) {
            if (drive.usableMib(unitMib) < smallest) {
                return Change.refused(HohenheimMicrocopy.DISK_POOL.of("pool_drive_below_part")
                    .withArg("size", drive.sizeBytes()).withArg("part", smallest * BYTES_PER_MIB));
            }
        }
        List<Drive> all = new ArrayList<>(drives);
        all.addAll(added);
        Plan after = plan(all, partMib, unitMib);
        List<Work> work = new ArrayList<>();
        for (Part was : before.parts().subList(0, Math.min(built, before.parts().size()))) {
            Part now = matching(after, was.loMib(), was.hiMib());
            if (now == null || !new LinkedHashSet<>(now.members()).equals(new LinkedHashSet<>(was.members()))) {
                work.add(new Work(WorkKind.WIDEN, was.number(), was.usableMib(),
                    now != null ? now.members() : covering(after, was).members()));
            }
        }
        return new Change(null, after, List.copyOf(work));
    }

    /** {@link #replace(Plan, List, int, String, Drive, boolean, long, long)} with parts of {@link #PART_GIB}. */
    public static @NonNull Change replace(@NonNull Plan before, @NonNull List<Drive> drives, int built,
                                          @NonNull String old, @NonNull Drive with, boolean failed) {
        return replace(before, drives, built, old, with, failed, PART_GIB * MIB_PER_GIB, UNIT_MIB);
    }

    /**
     * Replaces one drive of a pool by another: refused unless the new drive reaches the top of the highest planned
     * slice the old one was in; then each built part it was in is repaired (a failed drive) or copied (a healthy one).
     *
     * @param partMib the part height the pool was planned with
     * @param unitMib the unit its drives were counted in
     */
    public static @NonNull Change replace(@NonNull Plan before, @NonNull List<Drive> drives, int built,
                                          @NonNull String old, @NonNull Drive with, boolean failed, long partMib,
                                          long unitMib) {
        long needed = 0;
        for (Slice slice : before.planned()) {
            if (slice.members().contains(old)) {
                needed = Math.max(needed, slice.hiMib());
            }
        }
        if (with.usableMib(unitMib) < needed) {
            return Change.refused(HohenheimMicrocopy.DISK_POOL.of("pool_replacement_too_small")
                .withArg("size", with.sizeBytes()).withArg("needed", (needed + unitMib) * BYTES_PER_MIB));
        }
        List<Drive> all = new ArrayList<>();
        for (Drive drive : drives) {
            all.add(drive.id().equals(old) ? with : drive);
        }
        Plan after = plan(all, partMib, unitMib);
        List<Work> work = new ArrayList<>();
        for (Part was : before.parts().subList(0, Math.min(built, before.parts().size()))) {
            if (!was.members().contains(old)) {
                continue;
            }
            List<String> members = new ArrayList<>();
            for (String member : was.members()) {
                members.add(member.equals(old) ? with.id() : member);
            }
            work.add(new Work(failed ? WorkKind.REPAIR : WorkKind.COPY, was.number(), was.heightMib(),
                List.copyOf(members)));
        }
        // Repairs run on the parts that hold data first, which the volume's order is.
        work.sort(Comparator.comparingInt(Work::part));
        return new Change(null, after, List.copyOf(work));
    }

    /**
     * What a spare reserve costs a plan: the space a pool keeps free so a failed drive is rebuilt onto it by itself.
     *
     * AIDEV-NOTE: RAID 6 needs one member per drive and every drive that reaches a slice is a member of its parts, so
     * no rebuilt member can go anywhere: a part that loses a drive is made anew one narrower over the drives left, its
     * data moved through the free space first, and a part left with fewer than four drives is emptied and given back.
     * So the reserve is the space the worst single failure takes away, plus the largest narrowed part (a move needs
     * free space elsewhere as large as the part it empties), and it may exceed the biggest drive where a slice has
     * only four or five members.
     *
     * @param usableMib  what the plan offers without a reserve
     * @param keptMib    what it offers with one: the most its volume may hold
     * @param reserveMib what the reserve sets aside
     * @param worst      the drive whose failure takes the most
     */
    public record Reserve(long usableMib, long keptMib, long reserveMib, @Nullable String worst) {
    }

    /** @return the spare reserve of {@code plan}: nothing can be kept where one failure leaves no part */
    public static @NonNull Reserve reserve(@NonNull Plan plan) {
        return reserve(plan.parts());
    }

    /**
     * @return the spare reserve of a pool of {@code parts}, every drive one of their members; a part with fewer than
     *         four members (given back after a failure) offers nothing
     */
    public static @NonNull Reserve reserve(@NonNull List<Part> all) {
        List<Part> parts = all.stream().filter(part -> part.members().size() >= LEAST_DRIVES).toList();
        long usable = 0;
        Set<String> drives = new LinkedHashSet<>();
        for (Part part : parts) {
            usable += part.usableMib();
            drives.addAll(part.members());
        }
        long kept = Long.MAX_VALUE;
        String worst = null;
        for (String drive : drives) {
            long after = 0;
            long largest = 0;
            for (Part part : parts) {
                int members = part.members().size();
                if (!part.members().contains(drive)) {
                    after += part.usableMib();
                } else if (members - 1 >= LEAST_DRIVES) {
                    long narrowed = part.heightMib() * (members - 1 - PROTECTION);
                    after += narrowed;
                    largest = Math.max(largest, narrowed);
                }
            }
            long left = Math.max(0, after - largest);
            if (left < kept) {
                kept = left;
                worst = drive;
            }
        }
        if (worst == null) {
            kept = 0;
        }
        return new Reserve(usable, kept, usable - kept, worst);
    }

    /**
     * @return what a part that loses {@code failed} becomes: its members without it, or null when fewer than four
     *         remain and it is given back
     */
    public static @Nullable List<String> narrowed(@NonNull List<String> members, @NonNull String failed) {
        List<String> left = new ArrayList<>(members);
        left.remove(failed);
        return left.size() >= LEAST_DRIVES ? List.copyOf(left) : null;
    }

    /** @return the part of {@code plan} over exactly that range, null for none */
    private static @Nullable Part matching(@NonNull Plan plan, long loMib, long hiMib) {
        for (Part part : plan.parts()) {
            if (part.loMib() == loMib && part.hiMib() == hiMib) {
                return part;
            }
        }
        return null;
    }

    /** @return the part of {@code plan} where the old part starts: a part a new boundary cut is made anew there */
    private static @NonNull Part covering(@NonNull Plan plan, @NonNull Part was) {
        for (Part part : plan.parts()) {
            if (part.loMib() <= was.loMib() && was.loMib() < part.hiMib()) {
                return part;
            }
        }
        throw new IllegalStateException("a built part lies where the new plan has none: " + was);
    }
}
