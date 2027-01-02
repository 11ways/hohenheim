package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.backup.FoundBackups;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.test.instance.FakeNativeDaemons;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.storage.s3.server.S3StorageKind;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** What a forked Hohenheim answers of the backups it has a record of ({@link ForkedHohenheim}'s commands). */
final class StoredBackups {

    private StoredBackups() {
    }

    /** @return each record of an app's backup, then each of a dump, in the order they were made */
    static @NonNull String all() {
        List<String> said = new ArrayList<>();
        for (Row backup : Models.get(InstanceBackupModel.class).find().noCache()
                .orderBy(InstanceBackupModel.CREATED_AT, SortOrder.ASC).all()) {
            Integer app = backup.get(InstanceBackupModel.INSTANCE_ID);
            said.add("app " + (app == null ? "none" : Models.get(InstanceModel.class).findById(app)
                .get(InstanceModel.NAME)) + state(backup.get(InstanceBackupModel.STATUS),
                backup.get(InstanceBackupModel.FOUND_AT)));
        }
        // The one without an app is of 2027-01-01, before those this run makes: it reads last, as the newest found.
        said.sort((a, b) -> Boolean.compare(a.startsWith("app none"), b.startsWith("app none")));
        for (Row dump : Models.get(DatabaseDumpModel.class).find().noCache()
                .orderBy(DatabaseDumpModel.CREATED_AT, SortOrder.ASC).all()) {
            said.add("dump " + dump.get(DatabaseDumpModel.DATABASE_NAME) + state(dump.get(DatabaseDumpModel.STATUS),
                dump.get(DatabaseDumpModel.FOUND_AT)));
        }
        return "stored-backups " + String.join("; ", said);
    }

    private static @NonNull String state(@NonNull Object status, Object found) {
        return " " + BackupStatus.parse(String.valueOf(status)).key() + (found == null ? "" : " found");
    }

    /** @return each file a look could not open, with why, over every storage */
    static @NonNull String unopened() {
        List<String> said = new ArrayList<>();
        // By why: the names of two Hohenheims sort either way.
        for (Row storage : Models.get(BackupTargetModel.class).find().noCache()
                .orderBy(BackupTargetModel.ID, SortOrder.ASC).all()) {
            Objects.requireNonNull(FoundBackups.Looked.of(storage), "every storage was looked through").unopened()
                .forEach(file -> said.add(file.why().key() + " " + file.key()));
        }
        said.sort(null);
        return "unopened-files " + String.join("; ", said);
    }

    /** Backs the app up once more with one to keep; @return the app's records after it, in the order made */
    static @NonNull String nightAfter(@NonNull String name) {
        FakeNativeDaemons.register();
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 1);
        int app = app(name);
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(app)).assign(InstanceModel.BACKUP_TARGET_ID,
            Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.INSTANCE_ID.eq(app)).first()
                .get(InstanceBackupModel.TARGET_ID)).updateAll();
        new InstanceService().deploy(app);
        new InstanceBackups().backupNow(app);
        List<String> said = new ArrayList<>();
        for (Row backup : Models.get(InstanceBackupModel.class).find().noCache()
                .where(InstanceBackupModel.INSTANCE_ID.eq(app)).orderBy(InstanceBackupModel.CREATED_AT, SortOrder.DESC)
                .all()) {
            said.add(state(backup.get(InstanceBackupModel.STATUS), backup.get(InstanceBackupModel.FOUND_AT)).strip());
        }
        return "night-after " + String.join("; ", said);
    }

    /** Restores the app's found backup as a new app on the app's own server. */
    static @NonNull String restoreFound(@NonNull String name, @NonNull String newName) {
        int app = app(name);
        Row found = Models.get(InstanceBackupModel.class).find().noCache().where(InstanceBackupModel.INSTANCE_ID.eq(app))
            .where(InstanceBackupModel.FOUND_AT.isNotNull()).first();
        return "restored " + new InstanceBackups().restoreToNew(found.get(InstanceBackupModel.ID), newName,
            Models.get(InstanceModel.class).findById(app).get(InstanceModel.HOST_ID)).instanceId();
    }

    private static int app(@NonNull String name) {
        return Models.get(InstanceModel.class).find().noCache().where(InstanceModel.NAME.eq(name)).first()
            .get(InstanceModel.ID);
    }

    /** A bucket this server's recovery archive of 2027-01-01 went to, opened with the secret key {@code secret}. */
    static @NonNull String recoveryStorage(@NonNull String bucket, @NonNull String secret) {
        BackupTargetModel storages = Models.get(BackupTargetModel.class);
        Row storage = storages.createEmptyRow();
        storage.set(BackupTargetModel.NAME, bucket);
        storage.set(BackupTargetModel.KIND, S3StorageKind.ID.toString());
        storage.set(BackupTargetModel.SETTINGS, Map.of(S3StorageKind.ADDRESS.getName(), "https://s3.example.test",
            S3StorageKind.REGION.getName(), "eu", S3StorageKind.BUCKET.getName(), bucket,
            S3StorageKind.ACCESS_KEY.getName(), "access-1", S3StorageKind.SECRET_KEY.getName(), secret));
        storage.set(BackupTargetModel.PRIVATE_ADDRESSES_ALLOWED, true);
        storage.set(BackupTargetModel.RECOVERY_KEY, "control-plane/control-plane-20270101-033000.zrec");
        storage.set(BackupTargetModel.RECOVERY_MADE_AT, Instant.parse("2027-01-01T03:30:00Z"));
        storage.set(BackupTargetModel.RECOVERY_SEALED, false);
        storages.save(storage);
        return "ok";
    }
}
