package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.async.AsyncFailures;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.List;

/**
 * A dump a restore refuses, or a load that stopped, in the operator's words.
 *
 * AIDEV-NOTE: typed as {@link DumpOverCap} is: the message is the technical English of the log, {@link #words} what a
 * refusal shows. {@link #wordsOf} finds it anywhere among a failure's causes, so an exec that failed on its input
 * ({@code DockerClient.execWithStdin}) still reads in the words of the dump that failed it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class RestoreFailure extends IOException {

    static @NonNull RestoreFailure partialMongo(@NonNull String handle) {
        return new RestoreFailure("mongorestore reported failed documents for " + handle,
            HohenheimMicrocopy.VIOLATIONS.of("database_mongo_partial"), null, true);
    }

    /** A psql connection loss (exit 2) is not a script error (exit 3) and can follow COMMIT. */
    public static @NonNull IOException clientExit(@NonNull String handle, ManagedDatabase.@NonNull Engine engine,
                                                 int exit) {
        String message = "Database restore of '" + handle + "' failed (exit " + exit + ")";
        return engine == ManagedDatabase.Engine.POSTGRES && exit == 3
            ? new RestoreFailure(message, HohenheimMicrocopy.VIOLATIONS.of("database_restore_check"), null, true)
            : new IOException(message);
    }

    private final boolean confirmed;

    boolean confirmed() {
        return this.confirmed;
    }

    private final transient Microcopy words;

    private RestoreFailure(@NonNull String message, @NonNull Microcopy words, @Nullable Throwable cause) {
        this(message, words, cause, false);
    }

    private RestoreFailure(@NonNull String message, @NonNull Microcopy words, @Nullable Throwable cause,
                           boolean confirmed) {
        super(message, cause);
        this.confirmed = confirmed;
        this.words = words;
    }

    /** A source that ended before the length its load was told, or ran past it: it changed under the load. */
    static @NonNull RestoreFailure changed(@NonNull String source, long size, long read, boolean longer) {
        return new RestoreFailure("Dump " + source + " " + (longer ? "runs past" : "ends before") + " the " + size
            + " bytes its load was told (" + (longer ? "more than " : "") + read + " read); the load was stopped",
            HohenheimMicrocopy.VIOLATIONS.of("database_restore_dump_changed"), null);
    }

    /** A stored dump's artifact that failed its checksum, tag or compressed end in a restore's first pass. */
    static @NonNull RestoreFailure failedCheck(@NonNull IOException cause) {
        return new RestoreFailure(String.valueOf(cause.getMessage()),
            HohenheimMicrocopy.VIOLATIONS.of("database_dump_failed_check"), cause);
    }

    /** A source that failed while its load read it: a sealed one its check, a file its read. */
    static @NonNull RestoreFailure stoppedLoading(@NonNull String source, boolean sealed, @NonNull IOException cause) {
        return new RestoreFailure("Dump " + source + " failed while it was loaded: " + cause.getMessage(),
            HohenheimMicrocopy.VIOLATIONS.of(sealed ? "database_restore_backup_failed_check"
                : "database_restore_dump_unreadable"), cause);
    }

    /**
     * A plain SQL dump that runs its own transaction control or a psql meta-command, which the one transaction a
     * PostgreSQL load runs in cannot hold.
     *
     * @param statement the statement's keyword or the meta-command, as psql would read it
     * @param line      the line it starts on, from one
     */
    static @NonNull RestoreFailure ownTransaction(@NonNull String statement, long line) {
        return new RestoreFailure("Dump runs " + statement + " on line " + line + ", which breaks the one transaction"
            + " its load runs in; refused before loading", HohenheimMicrocopy.VIOLATIONS.of(
                "database_dump_own_transaction").withArg("statement", statement).withArg("line", line), null);
    }

    /**
     * A plain SQL dump that drops an extension Hohenheim provides in one statement with others: a load leaves out a
     * statement whole, never part of one.
     *
     * @param line the line the statement starts on, from one
     */
    static @NonNull RestoreFailure extensionsMixed(long line, @NonNull List<String> provided,
                                                   @NonNull List<String> others) {
        return new RestoreFailure("Dump drops " + String.join(", ", provided) + " together with " + String.join(", ",
            others) + " in the statement on line " + line + "; refused before loading", HohenheimMicrocopy.VIOLATIONS
                .of("database_dump_extensions_mixed").withArg("line", line)
                .withArg("provided", String.join(", ", provided)).withArg("others", String.join(", ", others)), null);
    }

    /**
     * A plain SQL dump whose statement runs past {@code limit} bytes before its first words tell what it does.
     *
     * @param line the line the statement starts on, from one
     */
    static @NonNull RestoreFailure headTooLong(long line, int limit) {
        return new RestoreFailure("Dump statement on line " + line + " runs past " + limit + " bytes before its first"
            + " words tell what it does; refused before loading", HohenheimMicrocopy.VIOLATIONS.of(
                "database_dump_statement_head_long").withArg("line", line).withArg("limit", (long) limit), null);
    }

    /**
     * A plain SQL dump that sets standard_conforming_strings to anything but on, under which its strings read
     * otherwise than a load's scan reads them.
     *
     * @param line the line the statement starts on, from one
     */
    static @NonNull RestoreFailure stringsNotStandard(long line) {
        return new RestoreFailure("Dump sets standard_conforming_strings otherwise than on, on line " + line
            + "; refused before loading", HohenheimMicrocopy.VIOLATIONS.of("database_dump_strings_not_standard")
                .withArg("line", line), null);
    }

    /** A Redis restore that failed before the restored RDB replaced the data: the data is as it was. */
    static @NonNull RestoreFailure redisNotTaken(@NonNull String handle, @NonNull Throwable cause) {
        return new RestoreFailure("redis restore of '" + handle + "' did not put the RDB in place; its data is as it"
            + " was: " + cause.getMessage(), HohenheimMicrocopy.VIOLATIONS.of("database_restore_redis_not_taken"),
            cause);
    }

    /** A Redis that did not come back on the restored RDB; its previous one is kept aside as {@code aside}. */
    static @NonNull RestoreFailure redisKeptAside(@NonNull String handle, @NonNull String aside,
                                                  @NonNull String current, @NonNull Throwable cause) {
        return new RestoreFailure("redis restore of '" + handle + "' did not start on the restored RDB; its previous"
            + " RDB is kept as " + aside + ": " + cause.getMessage(),
            HohenheimMicrocopy.VIOLATIONS.of("database_restore_redis_kept_aside").withArg("file", aside)
                .withArg("current", current), cause);
    }

    /** A Redis that did not come back on the restored RDB, where it had no data file before. */
    static @NonNull RestoreFailure redisNotStarted(@NonNull String handle, @NonNull Throwable cause) {
        return new RestoreFailure("redis restore of '" + handle + "' did not start on the restored RDB: "
            + cause.getMessage(), HohenheimMicrocopy.VIOLATIONS.of("database_restore_redis_not_started"), cause);
    }

    /** A Redis restore refused because an earlier one left the data Redis had aside as {@code aside}. */
    static @NonNull RestoreFailure redisAsideRemains(@NonNull String handle, @NonNull String aside,
                                                     @NonNull String current) {
        return new RestoreFailure("redis restore of '" + handle + "' refused: " + aside + " of an earlier restore is"
            + " still there; nothing was changed", HohenheimMicrocopy.VIOLATIONS.of(
                "database_restore_redis_aside_remains").withArg("file", aside).withArg("current", current), null, true);
    }

    /** @return the failure in the operator's words */
    public @NonNull Microcopy words() {
        return this.words;
    }

    /** @return the words of the restore failure a failure is, or was caused by, null for any other failure */
    public static @Nullable Microcopy wordsOf(@Nullable Throwable failure) {
        RestoreFailure refusal = failure == null ? null : AsyncFailures.first(failure, RestoreFailure.class);
        return refusal == null ? null : refusal.words();
    }
}
