package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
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
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record StorageDevice(@NonNull Identifier source, @Nullable String name, @NonNull StorageHealth state,
                            @Nullable Long errors, @Nullable Instant scrubbedAt, @Nullable NotKnown reason,
                            @Nullable String tool, @Nullable Instant heldFrom) {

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

        /** The host's last reading is older than the facts' freshness bound. */
        STALE;

        /** @return the stored token */
        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }

        /** @return whether a state judged before still stands while it is not read for this reason */
        public boolean keepsJudgement() {
            return switch (this) {
                case ASLEEP -> true;
                case TOOL_MISSING, HELPER, NO_VERDICT, UNREPORTED, TIMEOUT, UNREADABLE, DENIED, NO_OPEN, NOT_RUN,
                     STALE -> false;
            };
        }

        /** @return the member a stored token names, null for none or one this build does not know */
        public static @Nullable NotKnown ofToken(@Nullable String token) {
            for (NotKnown reason : values()) {
                if (reason.token().equals(token)) {
                    return reason;
                }
            }
            return null;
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
        return new StorageDevice(source, name, state, errors, scrubbedAt, null, null, null);
    }

    /** @return a device whose health is not known, and why */
    public static @NonNull StorageDevice notKnown(@NonNull Identifier source, @Nullable String name,
                                                  @NonNull NotKnown reason, @Nullable String tool) {
        return new StorageDevice(source, name, StorageHealth.NOT_KNOWN, null, null, reason, tool, null);
    }

    /** @return the source as a whole judged in {@code state} for {@code reason}: a pool source that went silent */
    public static @NonNull StorageDevice sourceWide(@NonNull Identifier source, @NonNull StorageHealth state,
                                                    @NonNull NotKnown reason) {
        return new StorageDevice(source, null, state, null, null, reason, null, null);
    }

    /**
     * @param readAt when the reading that judged it was made, for a device it judged
     * @return the device as a reading that could not read it now for {@code why} keeps it: held in trouble, or in
     *         a state {@code why} keeps; else not known, with when it was last read
     */
    public @NonNull StorageDevice keptFor(@NonNull NotKnown why, @Nullable String whyTool, @Nullable Instant readAt) {
        Instant read = this.heldFrom != null ? this.heldFrom : readAt;
        if (this.state != StorageHealth.NOT_KNOWN && (this.state.severity() != null || why.keepsJudgement())) {
            return new StorageDevice(this.source, this.name, this.state, this.errors, this.scrubbedAt, why, whyTool,
                read);
        }
        return new StorageDevice(this.source, this.name, StorageHealth.NOT_KNOWN, null, null, why, whyTool,
            this.state == StorageHealth.NOT_KNOWN ? this.heldFrom : read);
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
        if (this.heldFrom != null) {
            return HohenheimMicrocopy.STORAGE_HEALTH.of("held").withArg("words", words).withArg("read", this.heldFrom)
                .withArg("reason", this.reasonWords(this.reason != null ? this.reason : NotKnown.STALE));
        }
        return this.reason == null ? words : HohenheimMicrocopy.STORAGE_HEALTH.of("judged_because")
            .withArg("words", words).withArg("reason", this.reasonWords(this.reason));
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
            instantOf(stored.get("held_from")));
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
