package be.elevenways.hohenheim.traffic.map;

/**
 * Counts per second over a window of the last seconds, a second leaving as another enters.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class SecondCounts {

    private final int[] counts;
    private long latest = Long.MIN_VALUE;
    private long sum;

    SecondCounts(int seconds) {
        this.counts = new int[seconds];
    }

    /** Moves the window up to the second, forgetting what fell out of it. */
    void reach(long second) {
        if (this.latest == Long.MIN_VALUE) {
            this.latest = second;
            return;
        }
        long steps = Math.min(second - this.latest, this.counts.length);
        for (long step = 0; step < steps; step++) {
            int at = this.at(second - step);
            this.sum -= this.counts[at];
            this.counts[at] = 0;
        }
        this.latest = Math.max(this.latest, second);
    }

    void add(long second, long count) {
        this.reach(second);
        this.counts[this.at(this.latest)] += (int) count;
        this.sum += count;
    }

    /** @return what the window holds, once it {@link #reach}ed the second */
    long sum(long second) {
        this.reach(second);
        return this.sum;
    }

    private int at(long second) {
        return (int) Math.floorMod(second, (long) this.counts.length);
    }
}
