package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.async.AsyncFailures;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;

/**
 * A managed-database dump refused for its size: over {@code database.max_dump_mb}, or more than its disk has room for.
 *
 * AIDEV-NOTE: typed so a reader that gives the operator words (the BACKUP_FAILED alert) reads {@link #words()}, where
 * the sizes are values worded through :bytes in the reader's locale. The message stays the technical English the log,
 * a stored failure reason and the tests key on, and it names no size: a size is worded for its reader, never spelled
 * into text by hand. The number it does name is the setting's own value to raise it to.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DumpOverCap extends IOException {
    private static final Microcopy SIZED = HohenheimMicrocopy.ALERT.of("dump_over_cap");
    private static final Microcopy CUT = HohenheimMicrocopy.ALERT.of("dump_cut_off");
    private static final Microcopy UNPACKED = HohenheimMicrocopy.ALERT.of("dump_unpacked_over_cap");
    private static final Microcopy STAGING = HohenheimMicrocopy.ALERT.of("dump_no_room");
    private static final Microcopy SHORT = HohenheimMicrocopy.ALERT.of("dump_ran_short");
    private static final Microcopy TARGET = HohenheimMicrocopy.ALERT.of("dump_target_no_room");

    /** Rebuilds the known byte counts only; a historical staging path is never a trusted argument. */
    static @Nullable Microcopy stored(@NonNull Microcopy words) {
        if (!words.filters().equals(SIZED.filters()) || words.isLiteral()) return null;
        String key = words.key();
        if (key.equals(SIZED.key())) return measured(words, SIZED, "size", "cap");
        if (key.equals(CUT.key())) return measured(words, CUT, "cap");
        if (key.equals(UNPACKED.key())) return measured(words, UNPACKED, "packed", "cap");
        if (key.equals(TARGET.key())) return measured(words, TARGET, "free", "needed");
        if (!key.equals(STAGING.key()) && !key.equals(SHORT.key())) return null;
        Microcopy disk = key.equals(STAGING.key()) ? STAGING : SHORT;
        return measured(words, disk.withArg("folder", HohenheimMicrocopy.VIOLATIONS.of("database_dump_staging")),
            "free", "needed");
    }

    static @Nullable Microcopy measured(@NonNull Microcopy words, @NonNull Microcopy copy,
                                        @NonNull String... counts) {
        for (String count : counts) {
            Object value = words.args().get(count);
            if (!(value instanceof Long || value instanceof Integer) || ((Number) value).longValue() < 0) return null;
            copy = copy.withArg(count, (Number) value);
        }
        return copy;
    }

    private final transient Microcopy words;

    private DumpOverCap(@NonNull String message, @NonNull Microcopy words, @Nullable Throwable cause) {
        super(message, cause);
        this.words = words;
    }

    /**
     * A dump sized before any byte was transferred.
     *
     * @param dumpBytes the dump's size
     * @param capBytes  the cap it exceeds
     */
    static @NonNull DumpOverCap sized(@NonNull String handle, long dumpBytes, long capBytes) {
        long needed = Math.ceilDiv(dumpBytes, ByteUnit.MEGABYTE.factor());
        return new DumpOverCap("Dump of '" + handle + "' is over the configured cap (setting database.max_dump_mb);"
            + " set database.max_dump_mb to at least " + needed + " (nothing was transferred)",
            SIZED.withArg("size", dumpBytes).withArg("cap", capBytes), null);
    }

    /**
     * A dump cut off at the cap while it streamed (or inflated), its whole size unknown.
     *
     * @param capBytes the cap it grew past
     * @param cause    the transfer's own cap failure, null when the writer counted the bytes itself
     */
    static @NonNull DumpOverCap cutOff(@NonNull String handle, long capBytes, @Nullable Throwable cause) {
        return new DumpOverCap("Dump of '" + handle + "' exceeds the configured cap (setting database.max_dump_mb);"
            + " the partial file was deleted", CUT.withArg("cap", capBytes),
            cause);
    }

    /**
     * A gzip dump refused while it unpacked, as the cap bounds the dump a restore loads, never the file it came in.
     *
     * @param packedBytes the gzip file's own size
     * @param capBytes    the cap its unpacked dump grew past
     */
    static @NonNull DumpOverCap unpackedPast(@NonNull String handle, long packedBytes, long capBytes) {
        return new DumpOverCap("Dump of '" + handle + "' unpacks past the configured cap (setting"
            + " database.max_dump_mb), which counts the unpacked dump; the unpacked part was deleted",
            UNPACKED.withArg("packed", packedBytes)
                .withArg("cap", capBytes), null);
    }

    /**
     * A dump refused before it started because its staging disk has too little room for it: the disk would fill, and a
     * full disk takes the engines on it down with the dump.
     *
     * @param folder      the staging folder whose disk was measured
     * @param freeBytes   what the staging disk has free
     * @param neededBytes what the dump needs there, the reserve kept free included
     */
    static @NonNull DumpOverCap noRoom(@NonNull String name, @NonNull String folder, long freeBytes,
                                       long neededBytes) {
        return new DumpOverCap("Dump of database '" + name + "' refused: its staging disk (" + folder + ") has too"
            + " little free space for it (nothing was written)", STAGING
            .withArg("folder", folder).withArg("free", freeBytes).withArg("needed", neededBytes), null);
    }

    /**
     * A dump stopped while it was written because its staging disk ran short of the reserve kept free there; what it
     * had written is deleted by its writer.
     *
     * @param folder      the staging folder whose disk was measured
     * @param freeBytes   what the staging disk had free when it was read
     * @param neededBytes what had to stay free there for the next chunk, the reserve included
     */
    static @NonNull DumpOverCap ranShort(@NonNull String name, @NonNull String folder, long freeBytes,
                                         long neededBytes) {
        return new DumpOverCap("Dump of database '" + name + "' stopped: its staging disk (" + folder + ") ran short"
            + " of free space while it was written; the partial file was deleted",
            SHORT.withArg("folder", folder).withArg("free", freeBytes)
                .withArg("needed", neededBytes), null);
    }

    /**
     * A dump refused before it was stored because its backup target has too little room for it.
     *
     * @param freeBytes   what the target has free
     * @param neededBytes what the dump needs there, the reserve kept free included
     */
    static @NonNull DumpOverCap noTargetRoom(@NonNull String name, long freeBytes, long neededBytes) {
        return new DumpOverCap("Dump of database '" + name + "' refused: its backup target has too little free space"
            + " for it (nothing was stored)", TARGET
            .withArg("free", freeBytes).withArg("needed", neededBytes), null);
    }

    /** @return the refusal in the operator's words, its sizes worded for the reader */
    public @NonNull Microcopy words() {
        return this.words;
    }

    /** @return the words of the refusal a failure is, or was caused by, null for any other failure */
    public static @Nullable Microcopy wordsOf(@Nullable Throwable failure) {
        DumpOverCap refusal = failure == null ? null : AsyncFailures.first(failure, DumpOverCap.class);
        return refusal == null ? null : refusal.words();
    }
}
