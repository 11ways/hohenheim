package be.elevenways.hohenheim.host.pool;

import be.elevenways.hohenheim.host.pool.DiskPoolPlanner.Change;
import be.elevenways.hohenheim.host.pool.DiskPoolPlanner.Drive;
import be.elevenways.hohenheim.host.pool.DiskPoolPlanner.Plan;
import be.elevenways.hohenheim.host.pool.DiskPoolPlanner.Slice;
import be.elevenways.hohenheim.host.pool.DiskPoolPlanner.Work;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The disk pool's layout rule against the design's two tables (DESIGN-disk-pool.md 2.2): every row a new pool or a
 * change, with Synology's own calculator for SHR-2 in the last columns of the first table.
 *
 * AIDEV-NOTE: sizes read in TB and are laid out in GiB: a drive of "8" is 8 x 1024 GiB plus the one GiB the rule keeps
 * back, so its usable size is exactly 8 x 1024 GiB and every figure compares exactly. The Synology columns were
 * computed with its calculator's own arithmetic on 2026-12-04 (design 1.1, [S3]); a row holds when that calculator's
 * available space is usable x 1000 - 10 GB per drive + 8 and its unused space is the waiting space x 1000, which is
 * the calculator's system partitions and its 4 GB per protection drive, taken off Synology's figure, not ours.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class DiskPoolPlannerTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final long GIB = 1024L * 1024 * 1024;

    private static final LocaleChain ENGLISH = LocaleChain.ofTags("en");

    /** Each row: the drives (TB), the built slices, usable and waiting (TB), parts, and Synology's SHR-2 figures. */
    static Stream<Arguments> newPools() {
        return Stream.of(
            Arguments.of("8, 8, 8", "refused", 0, 0, 0, 0, 0),
            Arguments.of("4, 4, 8, 8", "0-4 x4", 8, 8, 16, 7968, 8000),
            Arguments.of("8, 8, 8, 8", "0-8 x4", 16, 0, 32, 15968, 0),
            Arguments.of("4, 8, 8, 8", "0-4 x4", 8, 12, 16, 7968, 12000),
            Arguments.of("8 x6, 16 x2", "0-8 x8", 48, 16, 32, 47928, 16000),
            Arguments.of("8 x4, 16 x3", "0-8 x7", 40, 24, 32, 39938, 24000),
            Arguments.of("8 x4, 16 x4", "0-8 x8, 8-16 x4", 64, 0, 64, 63928, 0),
            Arguments.of("3, 4, 6, 8, 8, 8", "0-3 x6, 3-4 x5, 4-6 x4", 19, 6, 24, 18948, 6000),
            Arguments.of("2, 2, 8, 8, 8, 8", "0-2 x6, 2-8 x4", 20, 0, 32, 19948, 0),
            Arguments.of("4, 6, 8, 10, 12, 14", "0-4 x6, 4-6 x5, 6-8 x4", 26, 12, 32, 25948, 12000),
            Arguments.of("4, 4, 4, 4, 16", "0-4 x5", 12, 12, 16, 11958, 12000),
            Arguments.of("14 x6", "0-14 x6", 56, 0, 56, 55948, 0),
            Arguments.of("14 x8", "0-14 x8", 84, 0, 56, 83928, 0),
            // Jelle's server (2026-12-04): four drives of 20 and three of 8, then two, three and four more of 20; his
            // sum of all drives less the two largest (64, 84, 104, 124) is the planner's to the unit.
            Arguments.of("20 x4, 8 x3", "0-8 x7, 8-20 x4", 64, 0, 80, 63938, 0),
            Arguments.of("20 x5, 8 x3", "0-8 x8, 8-20 x5", 84, 0, 80, 83928, 0),
            Arguments.of("20 x6, 8 x3", "0-8 x9, 8-20 x6", 104, 0, 80, 103918, 0),
            Arguments.of("20 x7, 8 x3", "0-8 x10, 8-20 x7", 124, 0, 80, 123908, 0));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("newPools")
    void aNewPoolIsLaidOutAsSynologysShr2(String sizes, String built, int usable, int waiting, int parts,
                                          int synologyAvailable, int synologyUnused) {
        List<Drive> drives = drives("d", sizes);
        Plan plan = DiskPoolPlanner.plan(drives);

        // 1. Fewer than four drives make no pool, and say why.
        if ("refused".equals(built)) {
            assertThat(plan.made()).as("step 1: refused").isFalse();
            assertThat(words(plan.refusal())).as("step 1: the reason in words")
                .isEqualTo("A pool needs at least 4 drives; 3 were chosen");
            return;
        }

        // 2. The slices built as RAID 6, with how many drives each.
        assertThat(slices(plan)).as("step 2: the built slices").isEqualTo(built);

        // 3. Usable and waiting space, to the GiB.
        assertThat(plan.usableMib()).as("step 3: usable").isEqualTo(usable * 1024L * 1024);
        assertThat(plan.waitingMib()).as("step 3: waiting").isEqualTo(waiting * 1024L * 1024);

        // 4. Synology's calculator agrees: its available space is ours less its own overheads, its unused space our
        //    waiting space.
        assertThat(synologyAvailable).as("step 4: Synology available")
            .isEqualTo(usable * 1000 - 10 * drives.size() + 8);
        assertThat(synologyUnused).as("step 4: Synology unused").isEqualTo(waiting * 1000);

        // 5. The parts: equal heights of at most 256 GiB, numbered in the volume's order, and every drive carries a
        //    partition of each part of every planned slice it reaches; what is left of it waits.
        assertThat(plan.parts()).as("step 5: the parts").hasSize(parts)
            .allSatisfy(part -> assertThat(part.heightMib()).isLessThanOrEqualTo(DiskPoolPlanner.PART_GIB * 1024));
        for (int index = 0; index < plan.parts().size(); index++) {
            assertThat(plan.parts().get(index).number()).as("step 5: numbered in order").isEqualTo(index + 1);
        }
        long waitingOnDrives = 0;
        for (DiskPoolPlanner.Layout layout : plan.layouts()) {
            waitingOnDrives += layout.waitingMib();
            assertThat(layout.parts()).as("step 5: %s holds a partition of each part it reaches", layout.drive())
                .containsExactlyElementsOf(plan.parts().stream()
                    .filter(part -> part.members().contains(layout.drive())).map(DiskPoolPlanner.Part::number)
                    .toList());
        }
        assertThat(waitingOnDrives).as("step 5: the drives' waiting space is the pool's").isEqualTo(waiting * 1024L
            * 1024);

        // 6. Each waiting slice says why it waits.
        assertThat(plan.waiting()).as("step 6: one reason per waiting slice")
            .hasSize((int) plan.slices().stream().filter(slice -> !slice.planned()).count());
        if (!plan.waiting().isEmpty()) {
            assertThat(words(plan.waiting().get(plan.waiting().size() - 1))).as("step 6: in words")
                .contains(" more drives of at least ").contains(" waits for ");
        }
    }

    /**
     * Each row: the drives (TB), usable without and with a spare reserve (GiB), and the drive whose failure costs the
     * most. The user's server (2026-12-05): four of 20 and three of 8 keep only 31 TB, since the slice above 8 has four
     * drives and is given back after a failure (a spare 20 TB drive set aside gives 32: the same, less one part); from
     * eight drives on the reserve is the biggest drive plus one part to move through (21.25, 21.5, 21.75 TB).
     */
    static Stream<Arguments> reserves() {
        return Stream.of(
            Arguments.of("8, 8, 8, 8", 16384, 0, "d1"),
            Arguments.of("14 x6", 57344, 42240, "d1"),
            Arguments.of("20 x4, 8 x3", 65536, 31744, "d1"),
            Arguments.of("20 x5, 8 x3", 86016, 64256, "d1"),
            Arguments.of("20 x6, 8 x3", 106496, 84480, "d1"),
            Arguments.of("20 x7, 8 x3", 126976, 104704, "d1"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("reserves")
    void aSpareReserveKeepsWhatTheWorstFailureLeaves(String sizes, long usableGib, long keptGib, String worst) {
        DiskPoolPlanner.Reserve reserve = DiskPoolPlanner.reserve(DiskPoolPlanner.plan(drives("d", sizes)));

        // 1. Usable without a reserve is the plan's own.
        assertThat(reserve.usableMib() / 1024).as("step 1: usable").isEqualTo(usableGib);

        // 2. With it, what the worst failure leaves less one narrowed part; set aside the difference.
        assertThat(reserve.keptMib() / 1024).as("step 2: kept").isEqualTo(keptGib);
        assertThat(reserve.reserveMib()).as("step 2: set aside").isEqualTo(reserve.usableMib() - reserve.keptMib());
        assertThat(reserve.worst()).as("step 2: the costliest failure is of the biggest drive").isEqualTo(worst);
    }

    /**
     * Each row: one round of the user's move (design 2.6, his order: three new drives of 20 TB and an emptied 8 TB
     * one, then 8, 8, 20, 20, 20, 20 TB, one at a time) at the drill's scale, drives counted in units of 256 MiB with
     * the small drive 3 units and the big one 6 (usable 2 and 5: his 8 and 20), parts of 256 MiB; his usable TB, the
     * slices and how many parts. Usable is his TB to the unit, 64 MiB for each TB: the shape kept, the size scaled.
     */
    static Stream<Arguments> roundsOfTheMove() {
        return Stream.of(
            Arguments.of("1: 20 x3, 8", 3, 1, 16, "0-512 x4", 2),
            Arguments.of("2: 20 x3, 8 x2", 3, 2, 24, "0-512 x5", 2),
            Arguments.of("3: 20 x3, 8 x3", 3, 3, 32, "0-512 x6", 2),
            Arguments.of("4: 20 x4, 8 x3", 4, 3, 64, "0-512 x7, 512-1280 x4", 5),
            Arguments.of("5: 20 x5, 8 x3", 5, 3, 84, "0-512 x8, 512-1280 x5", 5),
            Arguments.of("6: 20 x6, 8 x3", 6, 3, 104, "0-512 x9, 512-1280 x6", 5),
            Arguments.of("7: 20 x7, 8 x3", 7, 3, 124, "0-512 x10, 512-1280 x7", 5));
    }

    @ParameterizedTest(name = "round {0}")
    @MethodSource("roundsOfTheMove")
    void theRoundsOfTheUsersMoveKeepTheirShapeAtTheDrillsScale(String round, int big, int small, int usableTb,
                                                               String slices, int parts) {
        List<Drive> drives = new ArrayList<>();
        for (int index = 0; index < big + small; index++) {
            drives.add(new Drive("m" + (index + 1), (index < big ? 6 : 3) * 256L * 1024 * 1024));
        }
        Plan plan = DiskPoolPlanner.plan(drives, 256, 256);

        // 1. The slices and parts, in MiB of each drive.
        List<String> built = new ArrayList<>();
        for (Slice slice : plan.planned()) {
            built.add(slice.loMib() + "-" + slice.hiMib() + " x" + slice.members().size());
        }
        assertThat(String.join(", ", built)).as("step 1: the slices").isEqualTo(slices);
        assertThat(plan.parts()).as("step 1: the parts").hasSize(parts);

        // 2. Usable is his TB at 64 MiB each.
        assertThat(plan.usableMib()).as("step 2: usable").isEqualTo(usableTb * 64L);
    }

    /** Each row: the pool before, the change, the slices and usable and waiting TB after, and the work by kind. */
    static Stream<Arguments> changes() {
        return Stream.of(
            Arguments.of("4 x4 (usable 8), add 8", "0-4 x5", 12, 4, "widen 1-16"),
            Arguments.of("4 x4, 8, replace a 4 by an 8 three times", "0-4 x5, 4-8 x4", 20, 0, "copy 1-16"),
            Arguments.of("4, 4, 8 x4 (0-4 x6, 4-8 x4, usable 24), add 6", "0-4 x7, 4-6 x5, 6-8 x4", 30, 0,
                "widen 1-24"),
            Arguments.of("any pool, add a drive smaller than one part", "refused", 0, 0, ""),
            Arguments.of("8 x6, 16 x2, a 16 fails: a 7 is refused, an 8 repairs", "0-8 x8", 48, 8, "repair 1-32"),
            Arguments.of("8 x6, 16 x2 (usable 48), add 16 then another 16", "0-8 x10, 8-16 x4", 80, 0,
                "widen 1-32"),
            Arguments.of("3, 4, 6, 8, 8, 8, the 3 fails: a 4 repairs it and gains nothing yet", "0-4 x6, 4-6 x4", 20, 6,
                "repair 1-12"),
            Arguments.of("3, 4, 6, 8, 8, 8, add an 8: every built part made wider", "0-3 x7, 3-4 x6, 4-6 x5, 6-8 x4",
                29, 0, "widen 1-24"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("changes")
    void aChangeLeadsToThePlanOfANewPoolOfTheSameDrives(String row, String after, int usable, int waiting,
                                                         String work) {
        Change change = switch (row.substring(0, 6)) {
            case "4 x4 (" -> {
                List<Drive> drives = drives("d", "4 x4");
                yield DiskPoolPlanner.add(DiskPoolPlanner.plan(drives), drives, 16, drives("n", "8"));
            }
            case "4 x4, " -> {
                List<Drive> drives = drives("d", "4 x4, 8");
                Change last = null;
                for (int round = 1; round <= 3; round++) {
                    Plan before = DiskPoolPlanner.plan(drives);
                    Drive larger = new Drive("n" + round, size(8));
                    last = DiskPoolPlanner.replace(before, drives, before.parts().size(), "d" + round, larger,
                        false);
                    assertThat(last.refusal()).as("round %s: a larger drive is taken", round).isNull();
                    List<Drive> next = new ArrayList<>();
                    for (Drive drive : drives) {
                        next.add(drive.id().equals("d" + round) ? larger : drive);
                    }
                    drives = next;
                }
                yield last;
            }
            case "4, 4, " -> {
                List<Drive> drives = drives("d", "4, 4, 8 x4");
                Plan before = DiskPoolPlanner.plan(drives);
                assertThat(slices(before)).as("before: the pool").isEqualTo("0-4 x6, 4-8 x4");
                yield DiskPoolPlanner.add(before, drives, before.parts().size(), drives("n", "6"));
            }
            case "any po" -> {
                List<Drive> drives = drives("d", "4 x4");
                yield DiskPoolPlanner.add(DiskPoolPlanner.plan(drives), drives, 16,
                    List.of(new Drive("small", 129 * GIB)));
            }
            case "8 x6, " -> {
                List<Drive> drives = drives("d", "8 x6, 16 x2");
                Plan before = DiskPoolPlanner.plan(drives);
                if (row.contains("fails")) {
                    Change seven = DiskPoolPlanner.replace(before, drives, 32, "d7", new Drive("n7", size(7)), true);
                    assertThat(words(seven.refusal())).as("a 7 is refused, with the size it must reach")
                        .startsWith("The replacement must be at least ");
                    yield DiskPoolPlanner.replace(before, drives, 32, "d7", new Drive("n8", size(8)), true);
                }
                Change first = DiskPoolPlanner.add(before, drives, 32, drives("n", "16"));
                assertThat(slices(first.after())).as("first 16: one drive wider").isEqualTo("0-8 x9");
                assertThat(first.after().usableMib()).as("first 16: usable 56").isEqualTo(56 * 1024L * 1024);
                assertThat(first.after().waitingMib()).as("first 16: waiting 24").isEqualTo(24 * 1024L * 1024);
                List<Drive> nine = new ArrayList<>(drives);
                nine.addAll(drives("n", "16"));
                yield DiskPoolPlanner.add(first.after(), nine, 32, drives("m", "16"));
            }
            case "3, 4, " -> {
                List<Drive> drives = drives("d", "3, 4, 6, 8, 8, 8");
                Plan before = DiskPoolPlanner.plan(drives);
                assertThat(slices(before)).as("before: the pool").isEqualTo("0-3 x6, 3-4 x5, 4-6 x4");
                yield row.contains("fails")
                    ? DiskPoolPlanner.replace(before, drives, before.parts().size(), "d1", new Drive("n1", size(4)),
                        true, DiskPoolPlanner.PART_GIB * 1024, DiskPoolPlanner.UNIT_MIB)
                    : DiskPoolPlanner.add(before, drives, before.parts().size(), drives("n", "8"),
                        DiskPoolPlanner.PART_GIB * 1024, DiskPoolPlanner.UNIT_MIB);
            }
            default -> throw new IllegalArgumentException(row);
        };

        // 1. A change that cannot be made says so and makes no plan.
        if ("refused".equals(after)) {
            assertThat(change.after()).as("step 1: no plan").isNull();
            assertThat(words(change.refusal())).as("step 1: why")
                .startsWith("A drive smaller than one part of the pool cannot join it");
            return;
        }

        // 2. The plan afterwards is a new pool's plan of the same drives.
        assertThat(change.refusal()).as("step 2: made").isNull();
        assertThat(slices(change.after())).as("step 2: the slices after").isEqualTo(after);
        assertThat(change.after().usableMib()).as("step 2: usable after").isEqualTo(usable * 1024L * 1024);
        assertThat(change.after().waitingMib()).as("step 2: waiting after").isEqualTo(waiting * 1024L * 1024);

        // 3. The work: only parts that are built, in the volume's order, nothing lost.
        assertThat(summary(change.work())).as("step 3: the work").isEqualTo(work);
    }

    /** @return drives named {@code prefix}1, 2, ... of the sizes "4, 8 x3" lists, each exactly that many TB usable */
    private static List<Drive> drives(String prefix, String sizes) {
        List<Drive> drives = new ArrayList<>();
        for (String entry : sizes.split(",\\s*")) {
            String[] parts = entry.trim().split(" x");
            int count = parts.length > 1 ? Integer.parseInt(parts[1]) : 1;
            for (int index = 0; index < count; index++) {
                drives.add(new Drive(prefix + (drives.size() + 1), size(Integer.parseInt(parts[0]))));
            }
        }
        return drives;
    }

    /** @return the size of a drive of {@code tb} TB as the test reads TB: 1024 GiB each, and the GiB kept back */
    private static long size(int tb) {
        return (tb * 1024L + 1) * GIB;
    }

    /** @return the planned slices as "0-4 x6, 4-8 x4", in TB */
    private static String slices(Plan plan) {
        List<String> slices = new ArrayList<>();
        for (Slice slice : plan.planned()) {
            slices.add(slice.loMib() / 1024 / 1024 + "-" + slice.hiMib() / 1024 / 1024 + " x"
                + slice.members().size());
        }
        return String.join(", ", slices);
    }

    /** @return the work as runs of one kind over consecutive parts, "widen 1-16, copy 3-4" */
    private static String summary(List<Work> work) {
        List<String> runs = new ArrayList<>();
        int index = 0;
        while (index < work.size()) {
            Work first = work.get(index);
            int end = index;
            while (end + 1 < work.size() && work.get(end + 1).kind() == first.kind()
                    && work.get(end + 1).part() == work.get(end).part() + 1) {
                end++;
            }
            runs.add(first.kind().name().toLowerCase() + " " + first.part() + "-" + work.get(end).part());
            index = end + 1;
        }
        return String.join(", ", runs);
    }

    private static String words(Microcopy words) {
        return words.resolve(ENGLISH, Zenit.getMessageResolver());
    }
}
