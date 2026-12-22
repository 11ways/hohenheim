package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Locale;

/**
 * How healthy one storage pool, array, filesystem or drive of a host is: THE one vocabulary every storage health read
 * answers in ({@link StorageHealthSource}), the server page's rows, the attention items and the alerts.
 *
 * AIDEV-NOTE: {@link #NOT_KNOWN} is no health: a tool that is not installed, a helper too old to ask, a drive that
 * gives no verdict. It is never read as healthy, and it raises nothing either: a host without smartmontools would
 * otherwise stand in the attention list for good. The stored token is part of the host record's format.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum StorageHealth implements HostAlerts.Judged {

    /** Every device answers and no error was counted. */
    HEALTHY,

    /** Nothing could say: the reason is on the device ({@link StorageDevice#reason}). */
    NOT_KNOWN,

    /** Still serving, with less redundancy than it should have or with errors counted. */
    DEGRADED,

    /** A drive's own SMART self-assessment says it is failing. */
    FAILING,

    /** No longer serving: the pool or array is unavailable. */
    FAULTED,

    /**
     * A drive whose telling counters stand above zero and have not risen since they were first read: said on its row,
     * never alerted.
     */
    WATCH,

    /** A drive whose telling counters rose since they were first read, or whose latest self-test failed. */
    REPLACE_SOON,

    /**
     * Still serving with no redundancy left (a disk pool that misses two drives): one more failure loses data, so it
     * alerts at error level although nothing has failed yet.
     */
    UNPROTECTED;

    /** @return the stored token */
    @Override
    public @NonNull String token() {
        return this.name().toLowerCase(Locale.ROOT);
    }

    /** @return the state in words */
    public @NonNull Microcopy label() {
        return HohenheimMicrocopy.STORAGE_HEALTH.of("health_" + this.token());
    }

    /** @return the severity an attention item about it raises, null when it raises none */
    @Override
    public @Nullable AttentionSeverity severity() {
        return switch (this) {
            case HEALTHY, NOT_KNOWN, WATCH -> null;
            case DEGRADED, REPLACE_SOON -> AttentionSeverity.WARNING;
            case FAILING, FAULTED, UNPROTECTED -> AttentionSeverity.ERROR;
        };
    }

    /** @return the member a stored token names; a token this build does not know fails closed as degraded */
    public static @NonNull StorageHealth ofToken(@Nullable String token) {
        StorageHealth known = StoredEnum.fromStored(values(), StorageHealth::token, token,
            "storage health", "a server's storage");
        return known != null ? known : DEGRADED;
    }
}
