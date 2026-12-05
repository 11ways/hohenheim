package be.elevenways.hohenheim.server.host.pool;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Arrays;
import java.util.zip.CRC32C;

/**
 * THE judge of one page of a RAID 6 stripe: from its members' pages, which one holds wrong bytes, decided by md's two
 * parities alone, and what it must hold instead (design 2.3 G1, the method mdadm's raid6check proved in E9).
 *
 * AIDEV-NOTE: md's own layout and syndrome: left-symmetric (layout 2, mdadm's default for RAID 6), P on slot
 * {@code n - 1 - stripe % n}, Q after it, data block k on slot {@code (P + 2 + k) % n}, Q the sum of g^k times data
 * block k in GF(2^8) over 0x11d with g = 2 (lib/raid6). A page is mended only when both parities name ONE member; a
 * page with a member missing or not in sync is never judged, since one parity cannot tell which member is wrong.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class StripeRepair {

    /** md's left-symmetric layout, the only one judged. */
    public static final int LEFT_SYMMETRIC = 2;

    /** A page of a stripe. */
    public static final int PAGE = 4096;

    private static final int[] EXP = new int[512];

    private static final int[] LOG = new int[256];

    static {
        int value = 1;
        for (int power = 0; power < 255; power++) {
            EXP[power] = value;
            LOG[value] = power;
            value <<= 1;
            if (value >= 256) {
                value ^= 0x11d;
            }
        }
        for (int power = 255; power < EXP.length; power++) {
            EXP[power] = EXP[power - 255];
        }
    }

    /** What a page of a stripe is found to be. */
    public enum Finding {

        /** Both parities match the data: nothing is wrong there. */
        CONSISTENT,

        /** Both parities name one member: it is rewritten. */
        ONE_WRONG,

        /** A member is missing or not in sync: one parity cannot tell which member is wrong. */
        MEMBER_MISSING,

        /** The parities name no single member: more than one is wrong, or the layout is not md's. */
        UNDECIDED
    }

    /**
     * The judgement of one page.
     *
     * @param finding what was found
     * @param slot    the slot of the member that holds wrong bytes, -1 when none is named
     * @param page    what that member must hold, null when none is named
     */
    public record Judged(@NonNull Finding finding, int slot, byte @Nullable [] page) {
    }

    private StripeRepair() {
    }

    /** @return the slot of P of {@code stripe} in an array of {@code disks} members */
    public static int pSlot(long stripe, int disks) {
        return (int) (disks - 1 - stripe % disks);
    }

    /** @return the slot of data block {@code block} of {@code stripe} */
    public static int dataSlot(long stripe, int disks, int block) {
        return (pSlot(stripe, disks) + 2 + block) % disks;
    }

    /**
     * Judges one page of stripe {@code stripe}.
     *
     * @param pages each slot's page, null for a member missing or not in sync
     */
    public static @NonNull Judged judge(long stripe, int layout, byte @Nullable [] @NonNull [] pages) {
        int disks = pages.length;
        if (layout != LEFT_SYMMETRIC || disks < 4) {
            return new Judged(Finding.UNDECIDED, -1, null);
        }
        for (byte[] page : pages) {
            if (page == null || page.length != PAGE) {
                return new Judged(Finding.MEMBER_MISSING, -1, null);
            }
        }
        int p = pSlot(stripe, disks);
        int q = (p + 1) % disks;
        byte[] pDelta = pages[p].clone();
        byte[] qDelta = pages[q].clone();
        for (int block = 0; block < disks - 2; block++) {
            byte[] data = pages[dataSlot(stripe, disks, block)];
            for (int at = 0; at < PAGE; at++) {
                int value = data[at] & 0xff;
                pDelta[at] ^= (byte) value;
                qDelta[at] ^= (byte) multiply(value, EXP[block]);
            }
        }
        boolean pZero = zero(pDelta);
        boolean qZero = zero(qDelta);
        if (pZero && qZero) {
            return new Judged(Finding.CONSISTENT, -1, null);
        }
        if (qZero) {
            return new Judged(Finding.ONE_WRONG, p, xor(pages[p], pDelta));
        }
        if (pZero) {
            return new Judged(Finding.ONE_WRONG, q, xor(pages[q], qDelta));
        }
        // A data block z is wrong by some delta D: P is off by D and Q by g^z times D, so every byte gives the same z.
        int named = -1;
        for (int at = 0; at < PAGE; at++) {
            int pd = pDelta[at] & 0xff;
            int qd = qDelta[at] & 0xff;
            if (pd == 0 && qd == 0) {
                continue;
            }
            if (pd == 0 || qd == 0) {
                return new Judged(Finding.UNDECIDED, -1, null);
            }
            int z = (LOG[qd] - LOG[pd] + 255) % 255;
            if (named >= 0 && z != named) {
                return new Judged(Finding.UNDECIDED, -1, null);
            }
            named = z;
        }
        if (named < 0 || named >= disks - 2) {
            return new Judged(Finding.UNDECIDED, -1, null);
        }
        int slot = dataSlot(stripe, disks, named);
        return new Judged(Finding.ONE_WRONG, slot, xor(pages[slot], pDelta));
    }

    /**
     * @return whether {@code page} has the checksum Btrfs printed ({@code expected csum 0x...}): crc32c, said in either
     *         byte order, since the kernel prints the stored bytes
     */
    public static boolean matchesBtrfs(byte @NonNull [] page, @NonNull String expected) {
        String hex = expected.startsWith("0x") ? expected.substring(2) : expected;
        if (!hex.matches("[0-9a-f]{8}")) {
            return false;
        }
        CRC32C crc = new CRC32C();
        crc.update(page);
        long value = crc.getValue();
        long swapped = Integer.toUnsignedLong(Integer.reverseBytes((int) value));
        long said = Long.parseLong(hex, 16);
        return said == value || said == swapped;
    }

    /** @return {@code a} times {@code b} in GF(2^8) over 0x11d */
    static int multiply(int a, int b) {
        return a == 0 || b == 0 ? 0 : EXP[LOG[a] + LOG[b]];
    }

    private static boolean zero(byte @NonNull [] bytes) {
        for (byte value : bytes) {
            if (value != 0) {
                return false;
            }
        }
        return true;
    }

    private static byte @NonNull [] xor(byte @NonNull [] page, byte @NonNull [] delta) {
        byte[] fixed = Arrays.copyOf(page, page.length);
        for (int at = 0; at < fixed.length; at++) {
            fixed[at] ^= delta[at];
        }
        return fixed;
    }
}
