package be.elevenways.hohenheim.server.host.pool;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Random;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * One page of a RAID 6 stripe judged by its two parities: each row damages a stripe the way the watcher meets it and
 * says what the judge decides and what it would write.
 *
 * AIDEV-NOTE: the stripe is E9's (stripe 51 of six members: P on slot 2, Q on 3, data blocks 0 to 3 on slots 4, 5, 0
 * and 1; E9's damaged block 2 was on slot 0) and its parities are computed here by md's rule with a bitwise GF(2^8)
 * multiply, independent of the judge's own log tables: a judge sharing an error with its oracle proves nothing.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class StripeRepairTest {

    private static final long STRIPE = 51;

    private static final int DISKS = 6;

    private static final int P = 2;

    private static final int Q = 3;

    private static final int[] DATA = {4, 5, 0, 1};

    /** Each row: what is done to the stripe, what is found, the slot named (-1 none), whether a page is given. */
    static Stream<Arguments> damages() {
        return Stream.of(
            Arguments.of("nothing", StripeRepair.Finding.CONSISTENT, -1),
            Arguments.of("a data page damaged", StripeRepair.Finding.ONE_WRONG, 0),
            Arguments.of("the P page damaged", StripeRepair.Finding.ONE_WRONG, P),
            Arguments.of("the Q page damaged", StripeRepair.Finding.ONE_WRONG, Q),
            Arguments.of("a member missing, another damaged", StripeRepair.Finding.MEMBER_MISSING, -1),
            Arguments.of("two members damaged", StripeRepair.Finding.UNDECIDED, -1));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("damages")
    void aPageOfAStripeIsJudgedByItsTwoParities(String damage, StripeRepair.Finding finding, int slot) {
        byte[][] whole = stripe();
        byte[][] pages = new byte[DISKS][];
        for (int at = 0; at < DISKS; at++) {
            pages[at] = whole[at].clone();
        }
        Random noise = new Random(damage.hashCode());

        // 1. The layout is md's: block 2 of stripe 51 lies on slot 0, where E9 found it.
        assertThat(StripeRepair.dataSlot(STRIPE, DISKS, 2)).as("step 1: E9's slot").isZero();

        // 2. The damage, as the watcher meets it.
        switch (damage) {
            case "a data page damaged" -> scramble(pages[0], noise);
            case "the P page damaged" -> scramble(pages[P], noise);
            case "the Q page damaged" -> scramble(pages[Q], noise);
            case "a member missing, another damaged" -> {
                pages[5] = null;
                scramble(pages[0], noise);
            }
            case "two members damaged" -> {
                scramble(pages[0], noise);
                scramble(pages[4], noise);
            }
            default -> {
            }
        }

        // 3. The judgement: only one named member is ever given a page, and that page is what it held.
        StripeRepair.Judged judged = StripeRepair.judge(STRIPE, StripeRepair.LEFT_SYMMETRIC, pages);
        assertThat(judged.finding()).as("step 3: found").isEqualTo(finding);
        assertThat(judged.slot()).as("step 3: the member named").isEqualTo(slot);
        if (slot < 0) {
            assertThat(judged.page()).as("step 3: nothing to write").isNull();
        } else {
            assertThat(judged.page()).as("step 3: the page it held").isEqualTo(whole[slot]);
        }
    }

    /** @return a stripe page of random data with P and Q by md's rule */
    private static byte @NonNull [] @NonNull [] stripe() {
        Random data = new Random(STRIPE);
        byte[][] pages = new byte[DISKS][StripeRepair.PAGE];
        for (int slot : DATA) {
            data.nextBytes(pages[slot]);
        }
        for (int at = 0; at < StripeRepair.PAGE; at++) {
            int p = 0;
            int q = 0;
            for (int block = 0; block < DATA.length; block++) {
                int value = pages[DATA[block]][at] & 0xff;
                p ^= value;
                q ^= times(value, power(block));
            }
            pages[P][at] = (byte) p;
            pages[Q][at] = (byte) q;
        }
        return pages;
    }

    /** Scrambles every byte of {@code page}: a whole block of random bytes, as E9 wrote one. */
    private static void scramble(byte @NonNull [] page, @NonNull Random noise) {
        for (int at = 0; at < page.length; at++) {
            page[at] ^= (byte) (1 + noise.nextInt(255));
        }
    }

    /** @return g to the {@code exponent}, g = 2 */
    private static int power(int exponent) {
        int value = 1;
        for (int step = 0; step < exponent; step++) {
            value = times(value, 2);
        }
        return value;
    }

    /** @return {@code a} times {@code b} in GF(2^8) over 0x11d, shift and add */
    private static int times(int a, int b) {
        int product = 0;
        while (b != 0) {
            if ((b & 1) != 0) {
                product ^= a;
            }
            a <<= 1;
            if ((a & 0x100) != 0) {
                a ^= 0x11d;
            }
            b >>= 1;
        }
        return product;
    }
}
