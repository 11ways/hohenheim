package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.value.Percent;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * What an ATA drive's SMART read says of its health beside its own verdict: the five telling counters now and as they
 * were accepted at, its newest short and long self-test, and a self-test that runs.
 *
 * AIDEV-NOTE: the NVMe twin is {@link StorageDevice.HealthLog} and the rule is the same: a counter is ACCEPTED at its
 * first reading (lowered when it falls), so a drive bought with three bad sectors is Watch and never alerts, and a
 * counter above what it was accepted at is Replace soon, which stays until the counter falls back. A failed newest
 * self-test of either kind is Replace soon too. One judging per kind of drive: an NVMe drive never reaches this.
 *
 * @param counters what each counter reads now; a counter the drive does not report is absent
 * @param accepted what each counter was accepted at
 * @param since    when the counters were first accepted, null before {@link #acceptedFrom} placed them
 * @param lastShort the newest short self-test in the drive's log, null for none
 * @param lastLong  the newest long self-test in the drive's log, null for none
 * @param running   the percent a running self-test still has to go, null when none runs
 * @param unclear   the raw value of each counter this does not know how to read: shown, and never judged
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record DriveSmart(@NonNull Map<DriveCounter, Long> counters, @NonNull Map<DriveCounter, Long> accepted,
                         @Nullable Instant since, @Nullable SelfTest lastShort, @Nullable SelfTest lastLong,
                         @Nullable Integer running, @NonNull Map<DriveCounter, Long> unclear) {

    /**
     * One self-test as the drive's log holds it.
     *
     * @param passed whether it completed without error
     * @param at     how far over the drive it came, in percent: 100 for one that completed
     */
    public record SelfTest(boolean passed, int at) {

        @NonNull Map<String, Object> toMap() {
            Map<String, Object> stored = new LinkedHashMap<>();
            stored.put("passed", this.passed);
            stored.put("at", this.at);
            return stored;
        }

        static @Nullable SelfTest fromStored(@Nullable Object raw) {
            if (!(raw instanceof Map<?, ?> stored) || !(stored.get("passed") instanceof Boolean passed)
                    || !(stored.get("at") instanceof Number at)) {
                return null;
            }
            return new SelfTest(passed, at.intValue());
        }
    }

    public DriveSmart {
        counters = Map.copyOf(counters);
        accepted = Map.copyOf(accepted);
        unclear = Map.copyOf(unclear);
    }

    /** Every counter of the drive was read. */
    public DriveSmart(@NonNull Map<DriveCounter, Long> counters, @NonNull Map<DriveCounter, Long> accepted,
                      @Nullable Instant since, @Nullable SelfTest lastShort, @Nullable SelfTest lastLong,
                      @Nullable Integer running) {
        this(counters, accepted, since, lastShort, lastLong, running, Map.of());
    }

    /** @return the health these figures judge */
    public @NonNull StorageHealth health() {
        if (this.failedTest() != null || this.risen() != null) {
            return StorageHealth.REPLACE_SOON;
        }
        return this.standing() != null ? StorageHealth.WATCH : StorageHealth.HEALTHY;
    }

    /**
     * AIDEV-NOTE: a counter whose stored value is a packed number was misread, and what it was accepted at with it: it
     * is accepted anew, so the alert that misreading gave takes itself back.
     *
     * @param before what was stored of the drive before, null for a drive never read
     * @param now    the moment of this reading, which a first reading is accepted at
     * @return the same reading with its counters accepted as the drive was first read, lowered where one fell
     */
    public @NonNull DriveSmart acceptedFrom(@Nullable DriveSmart before, @NonNull Instant now) {
        if (before == null) {
            return new DriveSmart(this.counters, this.counters, now, this.lastShort, this.lastLong, this.running,
                this.unclear);
        }
        Map<DriveCounter, Long> accepted = new EnumMap<>(DriveCounter.class);
        this.counters.forEach((counter, value) -> {
            boolean misread = !counter.isOneCount(before.counters.getOrDefault(counter, 0L));
            accepted.put(counter, misread ? value : Math.min(value, before.accepted.getOrDefault(counter, value)));
        });
        this.unclear.keySet().stream().filter(before.accepted::containsKey)
            .forEach(counter -> accepted.put(counter, before.accepted.get(counter)));
        return new DriveSmart(this.counters, accepted, before.since != null ? before.since : now, this.lastShort,
            this.lastLong, this.running, this.unclear);
    }

    /** @return {@code words} followed by the one reason the health was judged by, else by a counter nobody can read */
    @NonNull Microcopy said(@NonNull Microcopy words) {
        String failed = this.failedTest();
        if (failed != null) {
            SelfTest test = Objects.requireNonNull("long".equals(failed) ? this.lastLong : this.lastShort);
            return HohenheimMicrocopy.STORAGE_HEALTH.of("drive_" + failed + "_test_failed").withArg("words", words)
                .withArg("at", Percent.of(test.at()));
        }
        DriveCounter risen = this.risen();
        if (risen != null) {
            return HohenheimMicrocopy.STORAGE_HEALTH.of("drive_counter_rose").withArg("words", words)
                .withArg("counter", risen.label()).withArg("from", this.accepted.get(risen))
                .withArg("to", this.counters.get(risen)).withArg("since", this.since);
        }
        DriveCounter standing = this.standing();
        if (standing != null) {
            return HohenheimMicrocopy.STORAGE_HEALTH.of("drive_counter_stands").withArg("words", words)
                .withArg("counter", standing.label()).withArg("count", this.counters.get(standing))
                .withArg("since", this.since);
        }
        for (DriveCounter counter : DriveCounter.values()) {
            if (this.unclear.containsKey(counter)) {
                return HohenheimMicrocopy.STORAGE_HEALTH.of("drive_counter_unclear").withArg("words", words)
                    .withArg("counter", counter.label()).withArg("raw", this.unclear.get(counter));
            }
        }
        return words;
    }

    /** @return "long" or "short" for the kind whose newest self-test failed, the long one first; null for none */
    private @Nullable String failedTest() {
        if (this.lastLong != null && !this.lastLong.passed()) {
            return "long";
        }
        return this.lastShort != null && !this.lastShort.passed() ? "short" : null;
    }

    /** @return the first counter above what it was accepted at, null for none */
    private @Nullable DriveCounter risen() {
        for (DriveCounter counter : DriveCounter.values()) {
            Long now = this.counters.get(counter);
            if (now != null && now > this.accepted.getOrDefault(counter, now)) {
                return counter;
            }
        }
        return null;
    }

    /** @return the first counter above zero, null for none */
    private @Nullable DriveCounter standing() {
        for (DriveCounter counter : DriveCounter.values()) {
            Long now = this.counters.get(counter);
            if (now != null && now > 0) {
                return counter;
            }
        }
        return null;
    }

    /** @return the figures as the host record stores them */
    @NonNull Map<String, Object> toMap() {
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put("counters", counterMap(this.counters));
        stored.put("accepted", counterMap(this.accepted));
        stored.put("since", this.since != null ? this.since.toString() : null);
        stored.put("short", this.lastShort != null ? this.lastShort.toMap() : null);
        stored.put("long", this.lastLong != null ? this.lastLong.toMap() : null);
        stored.put("running", this.running);
        stored.put("unclear", counterMap(this.unclear));
        return stored;
    }

    /** @return the figures a stored value holds, null for none or one without its counters */
    static @Nullable DriveSmart fromStored(@Nullable Object raw) {
        if (!(raw instanceof Map<?, ?> stored) || !(stored.get("counters") instanceof Map<?, ?> counters)
                || !(stored.get("accepted") instanceof Map<?, ?> accepted)) {
            return null;
        }
        Instant since;
        try {
            since = stored.get("since") == null ? null : Instant.parse(String.valueOf(stored.get("since")));
        } catch (DateTimeParseException unreadable) {
            since = null;
        }
        return new DriveSmart(countersOf(counters), countersOf(accepted), since,
            SelfTest.fromStored(stored.get("short")), SelfTest.fromStored(stored.get("long")),
            stored.get("running") instanceof Number running ? running.intValue() : null,
            stored.get("unclear") instanceof Map<?, ?> unclear ? countersOf(unclear) : Map.of());
    }

    private static @NonNull Map<String, Object> counterMap(@NonNull Map<DriveCounter, Long> counters) {
        Map<String, Object> stored = new LinkedHashMap<>();
        for (DriveCounter counter : DriveCounter.values()) {
            if (counters.containsKey(counter)) {
                stored.put(String.valueOf(counter.attribute()), counters.get(counter));
            }
        }
        return stored;
    }

    private static @NonNull Map<DriveCounter, Long> countersOf(@NonNull Map<?, ?> stored) {
        Map<DriveCounter, Long> counters = new EnumMap<>(DriveCounter.class);
        stored.forEach((key, value) -> {
            DriveCounter counter = String.valueOf(key).matches("\\d{1,3}")
                ? DriveCounter.ofAttribute(Integer.parseInt(String.valueOf(key))) : null;
            if (counter != null && value instanceof Number number) {
                counters.put(counter, number.longValue());
            }
        });
        return counters;
    }
}
