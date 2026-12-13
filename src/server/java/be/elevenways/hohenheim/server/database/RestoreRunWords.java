package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.OperationRunModel;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Projects old restore receipts without the client output, SQL or cleanup diagnostics they used to store.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class RestoreRunWords {
    private RestoreRunWords() {}

    /** Changes the returned row only, never the persisted receipt. */
    public static void read(@NonNull Row row) {
        if (row.has(OperationRunModel.ERROR)) row.set(OperationRunModel.ERROR, null);
        if (row.has(OperationRunModel.OUTCOME)) {
            String stored = row.get(OperationRunModel.OUTCOME);
            if (row.has(OperationRunModel.STATUS)
                    && OperationRunStatus.ABANDONED.storageKey().equals(row.get(OperationRunModel.STATUS))) {
                row.set(OperationRunModel.OUTCOME, StoredRefusalWords.line(interrupted(StoredRefusalWords.read(stored))));
            } else if (stored != null) {
                row.set(OperationRunModel.OUTCOME, StoredRefusalWords.line(outcome(StoredRefusalWords.read(stored))));
            }
        }
        if (!row.has(OperationRunModel.STEP_DETAILS)) return;
        String steps = row.get(OperationRunModel.STEP_DETAILS);
        if (steps == null) return;
        Map<String, Microcopy> safe = new LinkedHashMap<>();
        try {
            if (Zenit.DRY.parse(steps) instanceof Map<?, ?> details) {
                details.forEach((index, detail) -> {
                    if (index instanceof String key && key.matches("0|[1-9][0-9]{0,8}")
                            && detail instanceof Microcopy words) {
                        Microcopy completion = completion(words);
                        if (completion != null) safe.put(key, completion);
                    }
                });
            }
        } catch (RuntimeException malformed) {
            safe.clear();
        }
        row.set(OperationRunModel.STEP_DETAILS, safe.isEmpty() ? null : Zenit.DRY.stringify(safe));
    }

    private static final Microcopy CHECK = HohenheimMicrocopy.VIOLATIONS.of("database_restore_check");
    private static final Microcopy FETCHED = HohenheimMicrocopy.DATABASE_DUMP.of("dump_restore_file_fetched");

    private static @Nullable Microcopy completion(@NonNull Microcopy words) {
        if (words.isLiteral() || !words.filters().equals(FETCHED.filters())) return null;
        if (words.key().equals(FETCHED.key())) return FETCHED;
        boolean wrapped = words.key().equals("dump_restore_client_said");
        Object value = wrapped ? words.args().get("done") : words;
        if (!(value instanceof Microcopy done) || done.isLiteral() || !done.filters().equals(FETCHED.filters())
                || !(done.args().get("name") instanceof String name) || !DatabaseModel.isValidName(name)) return null;
        Microcopy clean;
        switch (done.key()) {
            case "dump_restored_new" -> clean = HohenheimMicrocopy.DATABASE_DUMP.of(done.key()).withArg("name", name);
            case "dump_restored_in_place" -> {
                if (!(done.args().get("before") instanceof Microcopy before)) return null;
                Microcopy title;
                if (before.isLiteral() && before.key().matches("#[1-9][0-9]{0,9}")) {
                    title = Microcopy.literal(before.key());
                } else if (!before.isLiteral() && before.filters().equals(FETCHED.filters())
                        && before.key().equals("dump_title_taken") && before.args().get("at") instanceof Instant at) {
                    title = HohenheimMicrocopy.DATABASE_DUMP.of(before.key()).withArg("at", at);
                } else {
                    return null;
                }
                clean = HohenheimMicrocopy.DATABASE_DUMP.of(done.key()).withArg("name", name).withArg("before", title);
            }
            default -> { return null; }
        }
        return wrapped && words.args().get("said") instanceof String said
            ? DatabaseRestores.completion(clean, said) : clean;
    }

    /** Keep only a recognized failure from the interrupted report, never a completion or stored diagnostics. */
    private static @NonNull Microcopy interrupted(@Nullable Microcopy stored) {
        Microcopy unknown = ZenitRefusalReason.OUTCOME_UNKNOWN.message();
        if (stored == null) return unknown;
        Microcopy detail = stored.isComposed() ? stored.parts().getFirst() : stored;
        if (detail.isLiteral()) return unknown;
        Microcopy safe = failure(detail);
        return safe == CHECK ? unknown : Microcopy.concat(List.of(safe, Microcopy.literal(" "), unknown));
    }

    private static @NonNull Microcopy outcome(@Nullable Microcopy words) {
        if (words == null || words.isLiteral()) return CHECK;
        Microcopy done = completion(words);
        return done != null ? done : failure(words);
    }

    private static @NonNull Microcopy failure(@NonNull Microcopy words) {
        if (!words.filters().equals(CHECK.filters())) return reason(words);
        String key = words.key();
        if (key.equals("database_dump_unusable_detail")) {
            return HohenheimMicrocopy.VIOLATIONS.of(key).withArg("reason", nested(words));
        }
        if (!(words.args().get("name") instanceof String name) || !DatabaseModel.isValidName(name)) {
            return reason(words);
        }
        for (ManagedDatabase.FailedLoad left : ManagedDatabase.FailedLoad.values()) {
            if (!left.wordsKey().equals(key)) continue;
            Microcopy failure = HohenheimMicrocopy.VIOLATIONS.of(key).withArg("name", name)
                .withArg("reason", nested(words));
            return left.namesPreRestoreDump() ? recovery(words, failure) : failure;
        }
        return switch (key) {
            // The quoted statement is the uploader's own dump, which the refusal quotes back so they can find it.
            case "database_dump_whole_server_detail" -> words.args().get("statement") instanceof String statement
                ? HohenheimMicrocopy.VIOLATIONS.of(key).withArg("name", name).withArg("statement", statement)
                : HohenheimMicrocopy.VIOLATIONS.of(key).withArg("name", name);
            case "database_restore_new_cleanup_failed_detail" -> HohenheimMicrocopy.VIOLATIONS.of(key)
                .withArg("name", name).withArg("reason", nested(words));
            case "database_dump_several_databases_detail" -> measured(words,
                HohenheimMicrocopy.VIOLATIONS.of(key).withArg("name", name), "count");
            case "database_restore_memory_short_detail", "database_restore_out_of_memory_detail" -> {
                if (!(words.args().get("setting") instanceof Microcopy setting) || setting.isLiteral()
                        || !setting.filters().equals(CHECK.filters())) yield CHECK;
                Microcopy limit;
                if (setting.key().equals("database_memory_setting_own")) {
                    limit = HohenheimMicrocopy.VIOLATIONS.of(setting.key());
                } else if (setting.key().equals("database_memory_setting_server")
                        && setting.args().get("server") instanceof String server && DatabaseModel.isValidName(server)) {
                    limit = HohenheimMicrocopy.VIOLATIONS.of(setting.key()).withArg("server", server);
                } else {
                    yield CHECK;
                }
                Microcopy failure = HohenheimMicrocopy.VIOLATIONS.of(key).withArg("name", name).withArg("setting", limit);
                yield key.equals("database_restore_memory_short_detail")
                    ? measured(words, failure, "cap", "size", "need", "needMb")
                    : recovery(words, measured(words, failure, "cap"));
            }
            default -> reason(words);
        };
    }

    private static @NonNull Microcopy recovery(@NonNull Microcopy words, @NonNull Microcopy failure) {
        if (failure == CHECK || !(words.args().get("before") instanceof Instant before)
                || !(words.args().get("dump") instanceof String id) || !id.matches("[1-9][0-9]{0,9}")) return CHECK;
        return failure.withArg("before", before).withArg("dump", id);
    }

    private static @NonNull Microcopy nested(@NonNull Microcopy words) {
        return words.args().get("reason") instanceof Microcopy why ? reason(why) : CHECK;
    }

    private static @NonNull Microcopy measured(@NonNull Microcopy words, @NonNull Microcopy copy,
                                               @NonNull String... counts) {
        Microcopy safe = DumpOverCap.measured(words, copy, counts);
        return safe == null ? CHECK : safe;
    }

    /** Rebuilds leaf reasons only: no stored fallback, extra argument or nested diagnostic survives. */
    private static @NonNull Microcopy reason(@NonNull Microcopy words) {
        Microcopy cap = DumpOverCap.stored(words);
        if (cap != null) return cap;
        if (words.isLiteral() || !words.filters().equals(CHECK.filters())) return CHECK;
        String key = words.key();
        if (InstanceOperationLock.refusedAsBusy(words)) return HohenheimMicrocopy.DATABASE_DUMP.of(key);
        return switch (key) {
            case "database_busy", "database_dump_source_gone", "database_dump_failed_check",
                 "database_dump_unusable", "database_dump_gzip_broken", "database_dump_whole_server",
                 "database_dump_kind_mismatch", "database_dump_mongo_name", "database_dump_not_mongodump",
                 "database_mongo_partial", "database_restore_failed", "database_restore_dump_changed",
                 "database_restore_backup_failed_check", "database_restore_dump_unreadable",
                 "database_restore_redis_not_taken", "database_restore_redis_not_started",
                 "database_staging_unsafe", "database_dump_interrupted" -> HohenheimMicrocopy.VIOLATIONS.of(key);
            case "database_staging_unsafe_detail" -> HohenheimMicrocopy.VIOLATIONS.of("database_staging_unsafe");
            case "database_dump_kind_mismatch_detail" -> HohenheimMicrocopy.VIOLATIONS.of("database_dump_kind_mismatch");
            case "database_restore_redis_kept_aside", "database_restore_redis_aside_remains" ->
                HohenheimMicrocopy.VIOLATIONS.of(key).withArg("file", ManagedDatabase.RDB_ASIDE)
                    .withArg("current", ManagedDatabase.RDB_CURRENT);
            case "database_dump_own_transaction" -> {
                // The statement or meta-command is the uploader's own dump's, quoted back so they can find it, and
                // only in a shape the scan itself names: a receipt is untrusted.
                if (!(words.args().get("statement") instanceof String statement)
                        || !PsqlInputScan.namesStatement(statement)) yield CHECK;
                yield measured(words, HohenheimMicrocopy.VIOLATIONS.of(key).withArg("statement", statement), "line");
            }
            case "database_dump_extensions_mixed" -> {
                if (words.args().get("provided") instanceof String provided
                        && words.args().get("others") instanceof String others) {
                    yield measured(words, HohenheimMicrocopy.VIOLATIONS.of(key).withArg("provided", provided)
                        .withArg("others", others), "line");
                }
                Microcopy counts = measured(words, HohenheimMicrocopy.VIOLATIONS.of(key), "line", "provided", "others");
                yield counts == CHECK ? measured(words,
                    HohenheimMicrocopy.VIOLATIONS.of("database_dump_extensions_split"), "line") : counts;
            }
            case "database_dump_psql_command", "database_dump_strings_not_standard", "database_dump_extensions_split" ->
                measured(words, HohenheimMicrocopy.VIOLATIONS.of(key), "line");
            case "database_dump_statement_head_long" ->
                measured(words, HohenheimMicrocopy.VIOLATIONS.of(key), "line", "limit");
            default -> CHECK;
        };
    }
}
