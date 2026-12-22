package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * One storage pool, array, filesystem or drive of a host as its source read it ({@link StorageHealthSource}), and as
 * the host record stores it under {@link HostStorage#KEY}.
 *
 * AIDEV-NOTE: a device the latest reading could not judge keeps a state it was judged in before only when that state
 * is trouble, or when why it was not read keeps a judgement ({@link NotKnown#keepsJudgement}, a drive asleep): it is
 * then HELD, drawn with when it was read ({@link #heldFrom}). A healthy one is never held, so no reading that grew old
 * or failed claims health, and none makes trouble disappear.
 *
 * @param source     the source that read it
 * @param name       its name on the host (a pool, a label, an array, a disk); null for the source as a whole, which is
 *                   what a missing tool, or a pool source that did not answer in time, leaves to say
 * @param state      its health
 * @param errors     the errors its tool counted, null for a tool that counts none
 * @param scrubbedAt when its last scrub ended, null for none or a tool without scrubs
 * @param reason     why it is not known, or why a held or source-wide state was not read now; null when it was
 * @param tool       the tool a {@link NotKnown#TOOL_MISSING} reason names
 * @param heldFrom   when the state it holds was read, null for a state this reading judged
 * @param log        the parts of an NVMe drive's health log it is judged by, null for a device judged otherwise; kept
 *                   while it is not read, so the media errors it was accepted at survive a drive asleep
 * @param node       where the kernel put a drive at this reading ({@code sda}), or the UUID a btrfs filesystem named by
 *                   its label stands at; null for a device named where it is; a drive's name is what it is (its
 *                   serial), so a renumbered drive keeps its state and its latch
 * @param smart      the counters and self-tests an ATA drive is judged by, null for a device judged otherwise; kept
 *                   while it is not read, as {@code log} is
 * @param temperature a drive's temperature and the limit it is judged against, null for a device that reports none
 *                   or a drive not read now: a temperature is never kept from an earlier reading, except by a drive
 *                   out of use, as its last reading, which nothing follows or judges ({@link NotKnown#OUT_OF_USE})
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record StorageDevice(@NonNull Identifier source, @Nullable String name, @NonNull StorageHealth state,
                            @Nullable Long errors, @Nullable Instant scrubbedAt, @Nullable NotKnown reason,
                            @Nullable String tool, @Nullable Instant heldFrom, @Nullable HealthLog log,
                            @Nullable String node, @Nullable DriveSmart smart, @Nullable DriveTemperature temperature) {

    /**
     * The parts of an NVMe drive's SMART/Health Information log (log page 2) it is judged by, never its overall word.
     *
     * AIDEV-NOTE: the wear ({@link #used}, which passes 100) and the reliability flag (warning bit 2, which a worn
     * drive raises) judge nothing: the spare against its threshold, a read-only drive, any other warning and media
     * errors that grow do (Jelle and Hetzner, 2026-12-04). smartctl calls such a drive FAILED and sets its exit bit 3
     * from any warning bit; neither is read once these parts are. A warning bit the NVMe specification added later
     * fails closed. The temperature warning (bit 1) is said and judges nothing.
     *
     * @param spare     Available Spare, in percent
     * @param threshold Available Spare Threshold, in percent
     * @param used      Percentage Used, the wear
     * @param warning   the Critical Warning bits
     * @param accepted  the media error count the drive was accepted at: the first one read, lowered when the count
     *                  falls (another drive in its slot); a count above it judges the drive failing
     */
    public record HealthLog(int spare, int threshold, int used, int warning, long accepted) {

        /** Critical Warning bit 1: a temperature is past its threshold. */
        private static final int HOT = 1 << 1;

        /** Critical Warning bit 2: the reliability degraded, which wear alone raises. */
        private static final int WORN = 1 << 2;

        /** Critical Warning bit 3: the drive made itself read-only. */
        private static final int READ_ONLY = 1 << 3;

        /** Critical Warning bit 4: the volatile memory backup (its power-loss protection) failed. */
        private static final int BACKUP_FAILED = 1 << 4;

        /** The bits that are said in words of their own; bit 0 (spare below threshold) is said by the figures. */
        private static final int SAID = 1 | HOT | WORN | READ_ONLY | BACKUP_FAILED;

        /** @return the health these parts and {@code errors} media errors judge */
        public @NonNull StorageHealth health(long errors) {
            return this.spare <= this.threshold || (this.warning & ~(HOT | WORN)) != 0 || errors > this.accepted
                ? StorageHealth.FAILING : StorageHealth.HEALTHY;
        }

        /** @return the same parts, accepted at {@code count} media errors */
        public @NonNull HealthLog acceptedAt(long count) {
            return new HealthLog(this.spare, this.threshold, this.used, this.warning, count);
        }

        /** @return whether the drive warns that a temperature is past its threshold (Critical Warning bit 1) */
        public boolean hot() {
            return (this.warning & HOT) != 0;
        }

        /** @return {@code words} followed by the spare, the wear, the errors new since accepted and every warning */
        @NonNull Microcopy said(@NonNull Microcopy words, @Nullable Long errors) {
            Microcopy said = words;
            if (errors != null && errors > this.accepted) {
                said = HohenheimMicrocopy.STORAGE_HEALTH.of("drive_log_errors_new").withArg("words", said)
                    .withArg("new", errors - this.accepted);
            }
            said = HohenheimMicrocopy.STORAGE_HEALTH.of("drive_log").withArg("words", said)
                .withArg("spare", Percent.of(this.spare)).withArg("threshold", Percent.of(this.threshold))
                .withArg("wear", Percent.of(this.used));
            if ((this.warning & READ_ONLY) != 0) {
                said = HohenheimMicrocopy.STORAGE_HEALTH.of("drive_log_read_only").withArg("words", said);
            }
            if ((this.warning & BACKUP_FAILED) != 0) {
                said = HohenheimMicrocopy.STORAGE_HEALTH.of("drive_log_backup_failed").withArg("words", said);
            }
            if ((this.warning & ~SAID) != 0) {
                said = HohenheimMicrocopy.STORAGE_HEALTH.of("drive_log_other_warning").withArg("words", said);
            }
            if ((this.warning & HOT) != 0) {
                said = HohenheimMicrocopy.STORAGE_HEALTH.of("drive_log_hot").withArg("words", said);
            }
            return said;
        }

        /** @return the parts as the host record stores them */
        @NonNull Map<String, Object> toMap() {
            Map<String, Object> stored = new LinkedHashMap<>();
            stored.put("spare", this.spare);
            stored.put("threshold", this.threshold);
            stored.put("used", this.used);
            stored.put("warning", this.warning);
            stored.put("accepted", this.accepted);
            return stored;
        }

        /** @return the parts a stored value holds, null for none or one missing a part */
        static @Nullable HealthLog fromStored(@Nullable Object raw) {
            if (!(raw instanceof Map<?, ?> stored) || !(stored.get("spare") instanceof Number spare)
                    || !(stored.get("threshold") instanceof Number threshold)
                    || !(stored.get("used") instanceof Number used)
                    || !(stored.get("warning") instanceof Number warning)
                    || !(stored.get("accepted") instanceof Number accepted)) {
                return null;
            }
            return new HealthLog(spare.intValue(), threshold.intValue(), used.intValue(), warning.intValue(),
                accepted.longValue());
        }
    }

    /** Why a device's health was not read now. */
    public enum NotKnown {

        /** The tool that reads it is not installed on the host. */
        TOOL_MISSING,

        /** The privileged helper that reads it for an unprivileged controller is missing or older than the read. */
        HELPER,

        /** The tool answered and gave no verdict (a virtual disk has no SMART). */
        NO_VERDICT,

        /** The kernel does not report the counters (a btrfs older than its per-device error statistics). */
        UNREPORTED,

        /** Its source did not answer within {@link HostStorage#SOURCE_SECONDS} (a suspended pool hangs zpool). */
        TIMEOUT,

        /** Its tool printed what the source cannot read, or ended with an error. */
        UNREADABLE,

        /** Its tool was refused the permission to read it. */
        DENIED,

        /** A drive asleep, not woken to be asked ({@code smartctl -n standby}). */
        ASLEEP,

        /** The drive could not be opened ({@code smartctl} exit status bit 1). */
        NO_OPEN,

        /** {@code smartctl} could not ask it, such as behind a USB bridge it does not know (exit status bit 0). */
        NOT_RUN,

        /** smartctl was asked for an NVMe drive's health log and gave none (one older than 7.0 has no JSON). */
        NO_LOG,

        /** The host's last reading is older than the facts' freshness bound. */
        STALE,

        /** A drive an operator took out of use: never asked, so never woken (DrivesOutOfUse). */
        OUT_OF_USE;

        /** @return the stored token */
        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }

        /** @return whether a state judged before still stands while it is not read for this reason */
        public boolean keepsJudgement() {
            return switch (this) {
                case ASLEEP, OUT_OF_USE -> true;
                case TOOL_MISSING, HELPER, NO_VERDICT, UNREPORTED, TIMEOUT, UNREADABLE, DENIED, NO_OPEN, NO_LOG,
                     NOT_RUN, STALE -> false;
            };
        }

        /** @return the member a stored token names, null for none or one this build does not know */
        public static @Nullable NotKnown ofToken(@Nullable String token) {
            return StoredEnum.fromStored(values(), NotKnown::token, token,
                "unknown health reason", "a server's drives");
        }
    }

    public StorageDevice {
        Objects.requireNonNull(source, "source cannot be null");
        Objects.requireNonNull(state, "state cannot be null");
    }

    /** @return a device whose health its tool judged */
    public static @NonNull StorageDevice judged(@NonNull Identifier source, @Nullable String name,
                                                @NonNull StorageHealth state, @Nullable Long errors,
                                                @Nullable Instant scrubbedAt) {
        return new StorageDevice(source, name, state, errors, scrubbedAt, null, null, null, null, null, null, null);
    }

    /** @return an NVMe drive judged by the parts of its health log and its media error count */
    public static @NonNull StorageDevice ofLog(@NonNull Identifier source, @NonNull String name, long errors,
                                               @NonNull HealthLog log) {
        return new StorageDevice(source, name, log.health(errors), errors, null, null, null, null, log, null, null,
            null);
    }

    /** @return an ATA drive judged by its counters and self-tests */
    public static @NonNull StorageDevice ofSmart(@NonNull Identifier source, @NonNull String name,
                                                 @NonNull DriveSmart smart) {
        return new StorageDevice(source, name, smart.health(), null, null, null, null, null, null, null, smart, null);
    }

    /** @return a device whose health is not known, and why */
    public static @NonNull StorageDevice notKnown(@NonNull Identifier source, @Nullable String name,
                                                  @NonNull NotKnown reason, @Nullable String tool) {
        return new StorageDevice(source, name, StorageHealth.NOT_KNOWN, null, null, reason, tool, null, null, null,
            null, null);
    }

    /** @return the source as a whole judged in {@code state} for {@code reason}: a pool source that went silent */
    public static @NonNull StorageDevice sourceWide(@NonNull Identifier source, @NonNull StorageHealth state,
                                                    @NonNull NotKnown reason) {
        return new StorageDevice(source, null, state, null, null, reason, null, null, null, null, null, null);
    }

    /** @return the same device as it stands at {@code node} now, null for one named where it is */
    public @NonNull StorageDevice at(@Nullable String node) {
        return new StorageDevice(this.source, this.name, this.state, this.errors, this.scrubbedAt, this.reason,
            this.tool, this.heldFrom, this.log, node, this.smart, this.temperature);
    }

    /** @return the same device with the temperature read with it */
    public @NonNull StorageDevice withTemperature(@Nullable DriveTemperature read) {
        return new StorageDevice(this.source, this.name, this.state, this.errors, this.scrubbedAt, this.reason,
            this.tool, this.heldFrom, this.log, this.node, this.smart, read);
    }

    /**
     * @param readAt when the reading that judged it was made, for a device it judged
     * @return the device as a reading that could not read it now for {@code why} keeps it: held in trouble, or in
     *         a state {@code why} keeps; else not known, with when it was last read
     */
    public @NonNull StorageDevice keptFor(@NonNull NotKnown why, @Nullable String whyTool, @Nullable Instant readAt) {
        Instant read = this.heldFrom != null ? this.heldFrom : readAt;
        // AIDEV-NOTE: a drive out of use keeps its last temperature for its page's line (board FO187 screen 8); the
        // fans, the heat alerts and the temperatures' rows leave such a drive alone by its state, never by this value.
        DriveTemperature last = why == NotKnown.OUT_OF_USE ? this.temperature : null;
        if (this.state != StorageHealth.NOT_KNOWN && (this.state.severity() != null || why.keepsJudgement())) {
            return new StorageDevice(this.source, this.name, this.state, this.errors, this.scrubbedAt, why, whyTool,
                read, this.log, this.node, this.smart, last);
        }
        return new StorageDevice(this.source, this.name, StorageHealth.NOT_KNOWN, null, null, why, whyTool,
            this.state == StorageHealth.NOT_KNOWN ? this.heldFrom : read, this.log, this.node, this.smart, last);
    }

    /** @return whether this reading judged it now, so its state moves the alerts' latch */
    public boolean judgedNow() {
        return this.state != StorageHealth.NOT_KNOWN && this.heldFrom == null;
    }

    /** @return what identifies it from one reading to the next: its source and name */
    public @NonNull String key() {
        return this.source + "/" + Objects.toString(this.name, "");
    }

    /** @return the source's words for it with its name: "ZFS pool vms", or the source alone for an unnamed one */
    public @NonNull Microcopy label() {
        StorageHealthSource source = StorageHealthSources.REGISTRY.get(this.source);
        Microcopy kind = source != null ? source.label() : Microcopy.literal(this.source.toString());
        return this.name == null ? kind
            : HohenheimMicrocopy.STORAGE_HEALTH.of("device").withArg("source", kind).withArg("name", this.name);
    }

    /**
     * @return its state in words with what its tool counted and when it was last scrubbed, or why it is not known; a
     *         held state with when it was read and why it was not read now
     */
    public @NonNull Microcopy words() {
        if (this.state == StorageHealth.NOT_KNOWN) {
            Microcopy why = this.reasonWords(this.reason != null ? this.reason : NotKnown.NO_VERDICT);
            return this.heldFrom == null ? HohenheimMicrocopy.STORAGE_HEALTH.of("not_known").withArg("reason", why)
                : HohenheimMicrocopy.STORAGE_HEALTH.of("not_known_since").withArg("reason", why)
                    .withArg("read", this.heldFrom);
        }
        Microcopy words = this.stateWords();
        if (this.heldFrom != null) {
            return HohenheimMicrocopy.STORAGE_HEALTH.of("held").withArg("words", words).withArg("read", this.heldFrom)
                .withArg("reason", this.reasonWords(this.reason != null ? this.reason : NotKnown.STALE));
        }
        return this.reason == null ? words : HohenheimMicrocopy.STORAGE_HEALTH.of("judged_because")
            .withArg("words", words).withArg("reason", this.reasonWords(this.reason));
    }

    /**
     * @return its state in words with what its tool counted, as it was read, saying neither when nor why it was not
     *         read now; null for a state not known
     */
    public @Nullable Microcopy stateWords() {
        if (this.state == StorageHealth.NOT_KNOWN) {
            return null;
        }
        String key = this.errors != null && this.errors > 0
            ? this.scrubbedAt != null ? "row_errors_scrub" : "row_errors"
            : this.scrubbedAt != null ? "row_scrub" : "row";
        Microcopy words = HohenheimMicrocopy.STORAGE_HEALTH.of(key).withArg("state", this.state.label());
        if (this.errors != null && this.errors > 0) {
            words = words.withArg("errors", this.errors);
        }
        if (this.scrubbedAt != null) {
            words = words.withArg("scrubbed", this.scrubbedAt);
        }
        if (this.log != null) {
            words = this.log.said(words, this.errors);
        }
        if (this.smart != null) {
            words = this.smart.said(words);
        }
        if (this.temperature != null) {
            words = this.temperature.said(words);
        }
        return words;
    }

    private @NonNull Microcopy reasonWords(@NonNull NotKnown why) {
        return HohenheimMicrocopy.STORAGE_HEALTH.of("reason_" + why.token())
            .withArg("tool", Objects.toString(this.tool, "")).withArg("seconds", HostStorage.SOURCE_SECONDS);
    }

    /** @return the device as the host record stores it */
    public @NonNull Map<String, Object> toMap() {
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put("source", this.source.toString());
        stored.put("name", this.name);
        stored.put("state", this.state.token());
        stored.put("errors", this.errors);
        stored.put("scrubbed_at", this.scrubbedAt != null ? this.scrubbedAt.toString() : null);
        stored.put("reason", this.reason != null ? this.reason.token() : null);
        stored.put("tool", this.tool);
        stored.put("held_from", this.heldFrom != null ? this.heldFrom.toString() : null);
        stored.put("log", this.log != null ? this.log.toMap() : null);
        stored.put("node", this.node);
        stored.put("smart", this.smart != null ? this.smart.toMap() : null);
        stored.put("temperature", this.temperature != null ? this.temperature.toMap() : null);
        return stored;
    }

    /** @return the device a stored map holds, null for one that names no source */
    public static @Nullable StorageDevice fromMap(@NonNull Map<?, ?> stored) {
        Identifier source = Identifier.tryParse(Objects.toString(stored.get("source"), null));
        if (source == null) {
            return null;
        }
        Object name = stored.get("name");
        Object errors = stored.get("errors");
        return new StorageDevice(source, name != null ? String.valueOf(name) : null,
            StorageHealth.ofToken(Objects.toString(stored.get("state"), null)),
            errors instanceof Number count ? count.longValue() : null, instantOf(stored.get("scrubbed_at")),
            NotKnown.ofToken(Objects.toString(stored.get("reason"), null)),
            stored.get("tool") != null ? String.valueOf(stored.get("tool")) : null,
            instantOf(stored.get("held_from")), HealthLog.fromStored(stored.get("log")),
            stored.get("node") != null ? String.valueOf(stored.get("node")) : null,
            DriveSmart.fromStored(stored.get("smart")), DriveTemperature.fromStored(stored.get("temperature")));
    }

    private static @Nullable Instant instantOf(@Nullable Object raw) {
        if (raw == null) {
            return null;
        }
        try {
            return Instant.parse(String.valueOf(raw));
        } catch (DateTimeParseException unreadable) {
            return null;
        }
    }
}
