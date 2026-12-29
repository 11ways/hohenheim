package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.backup.BackupSchedules;
import be.elevenways.hohenheim.server.cms.DatabaseAttention;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.task.BackupDatabases;
import be.elevenways.hohenheim.server.task.CheckBackupsDue;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * The scheduled backups that fell due while an app's data was away and were refused for it (AreaData), taken once the
 * data is back instead of at the next scheduled moment.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class MissedBackups {

    private MissedBackups() {
    }

    /**
     * Backs up each app, and dumps each database served by one of them, whose backup was due after {@code since} and
     * not made; one that fails says so as every backup does and holds up no other.
     *
     * @param apps the apps whose data was away
     */
    static void take(@NonNull Collection<Integer> apps, @NonNull Instant since) {
        List<Integer> ids = List.copyOf(apps);
        if (ids.isEmpty()) {
            return;
        }
        takeApps(ids, since);
        takeDatabases(ids, since);
    }

    private static void takeApps(@NonNull List<Integer> ids, @NonNull Instant since) {
        Map<Integer, List<Row>> backing = BackupSchedules.of(ids);
        Map<Integer, Row> newest = Models.get(InstanceBackupModel.class).newestCompleteOfEach(ids);
        for (Map.Entry<Integer, List<Row>> app : backing.entrySet()) {
            Row last = newest.get(app.getKey());
            CheckBackupsDue.Late late = CheckBackupsDue.lateOf(
                later(since, last == null ? null : last.get(InstanceBackupModel.CREATED_AT)), app.getValue());
            if (late == null || late.due().isAfter(Now.instant())) {
                continue;
            }
            Blast.log("BACKUP: the data of instance", app.getKey(), "is back - taking the backup that was due at",
                late.due());
            try {
                new InstanceBackups(new InstanceService(), refused -> refused, InstanceOperationLock.Contention.QUEUE)
                    .backupNow(app.getKey());
            } catch (RuntimeException failed) {
                Blast.log("BACKUP: the missed backup of instance", app.getKey(), "was not made -",
                    failed.getMessage());
            }
        }
    }

    private static void takeDatabases(@NonNull List<Integer> ids, @NonNull Instant since) {
        List<Row> served = new ArrayList<>();
        for (Row database : DatabaseAttention.nightlyCovered()) {
            Row serving = DatabaseInstances.owned(database.get(DatabaseModel.ID));
            if (serving != null && ids.contains((Integer) serving.get(InstanceModel.ID))) {
                served.add(database);
            }
        }
        if (served.isEmpty()) {
            return;
        }
        Map<Integer, DatabaseBackups.Stored> newest = DatabaseBackups.newestOf(
            served.stream().map(database -> (Integer) database.get(DatabaseModel.ID)).toList());
        Function<Instant, @Nullable Instant> nextRuns = BackupDatabases.nextRuns();
        Set<String> missed = new LinkedHashSet<>();
        for (Row database : served) {
            DatabaseBackups.Stored last = newest.get((Integer) database.get(DatabaseModel.ID));
            Instant due = nextRuns.apply(later(since, last == null ? null : last.at()));
            if (due != null && !due.isAfter(Now.instant())) {
                missed.add(database.get(DatabaseModel.NAME));
            }
        }
        if (!missed.isEmpty()) {
            BackupDatabases.Outcome outcome = BackupDatabases.backupAll(new DatabaseService(), null, missed::contains);
            Blast.log("BACKUP: the data of databases", missed, "is back - their missed dumps:", outcome);
        }
    }

    private static @NonNull Instant later(@NonNull Instant since, @Nullable Instant last) {
        return last == null || last.isBefore(since) ? since : last;
    }
}
