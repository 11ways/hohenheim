package be.elevenways.hohenheim.model;

import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.code.RecordModels;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;

import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import be.elevenways.zenit.common.text.Texts;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.*;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.query.SortOrder;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One portable, encrypted instance export written to a {@link BackupTargetModel}:
 * config, variables and volume data in a single checksummed archive, restorable to a
 * NEW instance or, as data only, in place. Distinct from {@link InstanceSnapshotModel} by design -- a snapshot
 * shares the instance's failure domain, a backup is what survives losing it.
 * AIDEV-NOTE: only a row whose {@link BackupStatus} is restorable AND that names its committed key is restorable
 * ({@link #isRestorable}), and a row is stamped complete only after the target confirmed the committed artifact
 * byte-for-byte (stored sha read back from the target, never from memory) -- an interrupted upload leaves a failed
 * row and no committed artifact, so nothing a later restore would accept.
 */
public class InstanceBackupModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("instance_backup");
    /** The instance backup model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<InstanceBackupModel> REF = ModelRef.of(InstanceBackupModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    /** THE short code a backup is named by in an assistant's tools: "BK12". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "BK"));

    static {
        AssistantNoun.declare(MODEL_ID, InstanceBackupModel.class, "backup");
    }

    public static final String STATUS_UPLOADING = BackupStatus.UPLOADING.key();
    public static final String STATUS_UNCHECKED = BackupStatus.UNCHECKED.key();
    public static final String STATUS_COMPLETE = BackupStatus.COMPLETE.key();
    public static final String STATUS_FAILED = BackupStatus.FAILED.key();

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The app the backup is of, which an assistant names by its code ({@code list kind=backup of=AP12}). */
    public static final IntegerField INSTANCE_ID = SCHEMA.addField(
        IntegerField.builder().name("instance_id")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("instance"))
            .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.supplied(() -> List.of(InstanceModel.MODEL_ID)))
            .build());

    public static final IntegerField TARGET_ID = SCHEMA.addField(
        IntegerField.builder().name("target_id")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("backup_target"))
            .build());

    public static final EnumField STATUS = SCHEMA.addField(BackupStatus.field());

    /** The committed key on the target (the .part staging key is never recorded). */
    public static final StringField REMOTE_KEY = SCHEMA.addField(
        StringField.builder().name("remote_key").filterable(false)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("remote_key"))
            .build());

    /** sha256 of the encrypted archive as re-read FROM THE TARGET after commit. */
    public static final StringField SHA256 = SCHEMA.addField(
        StringField.builder().name("sha256").filterable(false)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("sha256")).build());

    public static final LongField SIZE_BYTES = SCHEMA.addField(
        LongField.builder("size_bytes").filterable(false)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("size_bytes")).byteSize(ByteUnit.BYTE).build());

    /**
     * NON-sensitive manifest summary (name, kind, image, volume inventory with
     * checksums). The full manifest -- including instance settings and secret
     * variables -- lives ONLY inside the encrypted archive.
     */
    public static final SchemaField SUMMARY = SCHEMA.addField(
        SchemaField.builder("summary").build());

    public static final TextField ERROR = SCHEMA.addField(TextField.builder().name("error").build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("created_at")).build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** When the capture began, null on a row written before a backup kept it. */
    public static final DateTimeField STARTED_AT = SCHEMA.addField(DateTimeField.builder().name("started_at")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("started_at")).build());

    /** When the backup ended, completed or failed; null while it uploads and on a row written before. */
    public static final DateTimeField FINISHED_AT = SCHEMA.addField(DateTimeField.builder().name("finished_at")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("finished_at")).build());

    /**
     * When it was found in its storage without a record of making it (FoundBackups); null for one made here. Such a
     * backup no keep rule counts or removes.
     */
    public static final DateTimeField FOUND_AT = SCHEMA.addField(DateTimeField.builder().name("found_at").build());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("app backup", "app backups", Map.of(NounFact.ARTICLE, "an")),
        "nl", new Noun.Forms("app-back-up", "app-back-ups", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "InstanceBackup"; }
    @Override public String getTableName() { return "instance_backups"; }
    @Override public Schema getSchema() { return SCHEMA; }

    /**
     * Whether this backup can be restored: its status holds a committed archive and the row names its key; a row
     * without a status or a key never completed, whatever else it says.
     */
    public static boolean isRestorable(@NonNull Row backup) {
        return BackupStatus.restorable(backup.get(STATUS), backup.get(REMOTE_KEY));
    }

    /**
     * A backup is named by when it was taken, read on each reader's own clock.
     *
     * AIDEV-NOTE: never by its instance, which may be a trashed one the reader cannot read; it answers for every row,
     * so no page falls back to the model's class name ("InstanceBackup #1"). A plain method, not a schema display
     * field, because a display field is also the derived record source's SEARCH field.
     */
    public static @NonNull Microcopy title(@NonNull Row backup) {
        Instant taken = backup.get(CREATED_AT);
        return taken != null ? HohenheimMicrocopy.INSTANCE_BACKUP.of("title_taken").withArg("at", taken)
            : Microcopy.literal("#" + backup.get(ID));
    }

    /**
     * THE reading of a backup's time wherever "the newest backup" is said.
     *
     * AIDEV-NOTE: a found archive's row is written when a read finds it, long after Borg made it; its STARTED_AT
     * holds the archive's own start.
     *
     * @return when the backup was made: its capture's start, else when its row was written
     */
    public static @Nullable Instant madeAt(@NonNull Row backup) {
        Instant started = backup.get(STARTED_AT);
        return started != null ? started : backup.get(CREATED_AT);
    }

    /** @return how long the backup took, null for one still running or written before a backup kept its times */
    public static @Nullable Duration took(@NonNull Row backup) {
        Instant started = backup.get(STARTED_AT);
        Instant finished = backup.get(FINISHED_AT);
        return started == null || finished == null ? null : Duration.between(started, finished);
    }

    /** The summary key naming the data disks a backup carries, written by the manifest's summary. */
    public static final String SUMMARY_DISKS = "disks";

    /** The summary key naming the type of a guest a backup held whole (a container), absent for any other backup. */
    public static final String SUMMARY_GUEST = "guest";

    /**
     * The summary key naming the firmware variables and TPM state files a machine's backup holds below its guest
     * ({@code qemu.nvram}, {@code tpm.<device>/...}); absent for any other backup and for one written before it was
     * kept, which says nothing of them.
     */
    public static final String SUMMARY_GUEST_STATE = "guest_state";

    /** The summary key naming the host-directory volumes a backup carries, written by the manifest's summary. */
    public static final String SUMMARY_HOST_VOLUMES = "host_volumes";

    /**
     * The summary key naming where the app mounts each Docker volume a backup carries (an image's volume has no name a
     * person chose), written by the manifest's summary; absent for none.
     */
    public static final String SUMMARY_VOLUMES = "volumes";

    /** The summary key naming the folders the app owns that a backup carries; absent when it carries none. */
    public static final String SUMMARY_FOLDERS = "folders";

    /** The summary key of what a backup's host volumes and owned folders hold, in bytes; absent when it carries none. */
    public static final String SUMMARY_FOLDER_BYTES = "folder_bytes";

    /** The summary key naming how the app was held still for its folders' snapshot (SnapshotPause's token). */
    public static final String SUMMARY_SNAPSHOT = "snapshot";

    /** The summary key holding how long the app stood stopped for its backup, in milliseconds. */
    public static final String SUMMARY_STOPPED_MS = "stopped_ms";

    /**
     * The summary key saying the stop held its folders still for a copy, on an area that takes no instant snapshot,
     * rather than for a snapshot's instant.
     */
    public static final String SUMMARY_COPIED = "copied";

    /** The summary key naming the folders a backup left out because they are not kept; absent when there are none. */
    public static final String SUMMARY_NOT_KEPT = "not_kept";

    /**
     * The folders whose files never change, each a map of its name, the key of its list, its files and bytes, what of
     * them this backup sent and how many changed or went; absent when the app has none.
     */
    public static final String SUMMARY_WRITE_ONCE = "write_once";

    /** @return the summary as a map, empty for a backup that has none */
    public static @NonNull Map<String, Object> summaryOf(@NonNull Row backup) {
        return RawValues.map((Object) backup.get(SUMMARY));
    }

    /** @return the folders whose files never change as this backup holds them ({@link #SUMMARY_WRITE_ONCE}) */
    public static @NonNull List<Map<String, Object>> writeOnceOf(@NonNull Row backup) {
        List<Map<String, Object>> folders = new ArrayList<>();
        for (Object folder : RawValues.list(summaryOf(backup).get(SUMMARY_WRITE_ONCE))) {
            folders.add(RawValues.map(folder));
        }
        return folders;
    }

    /** @return the names of the folders of {@link #writeOnceOf}, which a restore brings back beside its host volumes */
    public static @NonNull List<String> writeOnceNamesOf(@NonNull Row backup) {
        return writeOnceOf(backup).stream().map(folder -> String.valueOf(folder.get("name"))).toList();
    }

    /**
     * The summary key naming the managed databases the app used when the backup was taken, each with the facts that
     * name it without a secret ({@link UsedDatabase}); absent in a backup of an older build, whose databases are not
     * known from it.
     */
    public static final String SUMMARY_DATABASES = "databases";

    /** The summary key holding what a backup needed beside what was free, by place (the server's BackupRoom). */
    public static final String SUMMARY_ROOM = "room";

    /** The summary key holding the id Borg gave a backup's archive, which its repository's list must name again. */
    public static final String SUMMARY_ARCHIVE_ID = "archive_id";

    /** The summary key holding the bytes a Borg backup added that its repository did not hold yet; absent unknown. */
    public static final String SUMMARY_ADDED_BYTES = "added_bytes";

    /** The summary key holding how many files a Borg backup read; absent when not known. */
    public static final String SUMMARY_FILES = "files";

    /** The summary key saying the archive was found in its repository with no record of Hohenheim making it. */
    public static final String SUMMARY_FOUND = "found";

    /** The summary key holding the lines Borg warned with while the backup was made (exit 1 or 100 to 127). */
    public static final String SUMMARY_WARNINGS = "warnings";

    /**
     * The summary key naming the principal (its key) a backup is attributed to, as the activity log names it: the
     * person who asked, or the system for system work nobody asked; absent where no identity named anyone.
     */
    public static final String SUMMARY_MADE_BY = "made_by";

    /** The summary key set true when a record schedule's step asked for the backup; absent for any other asker. */
    public static final String SUMMARY_MADE_BY_SCHEDULE = "made_by_schedule";

    /** The summary keys saying who asked for a backup, kept from its start through its completion. */
    public static final List<String> SUMMARY_ASKER = List.of(SUMMARY_MADE_BY, SUMMARY_MADE_BY_SCHEDULE);

    /**
     * The summary key journaling a Borg backup's run while it uploads: the server, its helper and the snapshots held
     * for it, written BEFORE each exists, so the boot settle follows or removes what a killed controller left.
     */
    public static final String SUMMARY_RUN = "borg_run";

    /**
     * A managed database an app used when its backup was taken, as its summary names it: its record, its name, the
     * database's own name on its engine and the address the app reached it at.
     */
    public record UsedDatabase(int id, @NonNull String name, @Nullable String dbName, @Nullable String host) {

        /** @return the summary's form of it */
        public @NonNull Map<String, Object> toSummary() {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", this.id);
            entry.put("name", this.name);
            entry.put("db_name", this.dbName);
            entry.put("host", this.host);
            return entry;
        }
    }

    /** @return the databases the app used when the backup was taken, null for a backup that did not note them */
    public static @Nullable List<UsedDatabase> databasesOf(@NonNull Row backup) {
        Map<String, Object> summary = RawValues.map((Object) backup.get(SUMMARY));
        if (!summary.containsKey(SUMMARY_DATABASES)) {
            return null;
        }
        List<UsedDatabase> used = new ArrayList<>();
        for (Object value : RawValues.list(summary.get(SUMMARY_DATABASES))) {
            Map<String, Object> entry = RawValues.map(value);
            String name = Texts.stringOrNull(entry.get("name"));
            if (entry.get("id") instanceof Number id && name != null) {
                used.add(new UsedDatabase(id.intValue(), name, Texts.stringOrNull(entry.get("db_name")),
                    Texts.stringOrNull(entry.get("host"))));
            }
        }
        return used;
    }

    /**
     * The data disks (device names) this backup carries, read off its stored summary: the one read every surface
     * naming them goes through.
     *
     * @return the names in capture order, empty for a backup without disks or written before disks were captured
     */
    public static @NonNull List<String> dataDisksOf(@NonNull Row backup) {
        return summaryNamesOf(backup, SUMMARY_DISKS);
    }

    /** @return the host volumes (names) this backup carries, empty for one written before they were captured */
    public static @NonNull List<String> hostVolumesOf(@NonNull Row backup) {
        return summaryNamesOf(backup, SUMMARY_HOST_VOLUMES);
    }

    /** @return the owned folders (the app's own names) this backup carries, empty for one that carries none */
    public static @NonNull List<String> foldersOf(@NonNull Row backup) {
        return summaryNamesOf(backup, SUMMARY_FOLDERS);
    }

    /**
     * @return the folders (names) this backup left out because they are not kept, empty when it left out none; a name
     *         its summary also lists as carried is said neither way, as a record that cannot know which held (LE9)
     */
    public static @NonNull List<String> notKeptOf(@NonNull Row backup) {
        List<String> notKept = summaryNamesOf(backup, SUMMARY_NOT_KEPT);
        notKept.removeAll(summaryNamesOf(backup, SUMMARY_HOST_VOLUMES));
        notKept.removeAll(summaryNamesOf(backup, SUMMARY_FOLDERS));
        return notKept;
    }

    private static @NonNull List<String> summaryNamesOf(@NonNull Row backup, @NonNull String key) {
        List<String> names = new ArrayList<>();
        for (Object value : RawValues.list(RawValues.map((Object) backup.get(SUMMARY)).get(key))) {
            String name = Texts.stringOrNull(value);
            if (name != null) {
                names.add(name);
            }
        }
        return names;
    }

    /**
     * This instance's newest backup, whatever its status: by id, never created_at, which two backups inside one second
     * share.
     *
     * @return the row, null when the instance has no backup
     */
    public @Nullable Row newestOf(int instanceId) {
        return this.newestOfEach(List.of(instanceId)).get(instanceId);
    }

    /** @return each listed instance's newest backup whatever its status, in one read; one without any is absent */
    public @NonNull Map<Integer, Row> newestOfEach(@NonNull Collection<Integer> instanceIds) {
        return this.find().orderBy(ID, SortOrder.DESC).firstOfEach(INSTANCE_ID, instanceIds);
    }

    /** @return each listed instance's newest completed backup, in one read; one without any is absent */
    public @NonNull Map<Integer, Row> newestCompleteOfEach(@NonNull Collection<Integer> instanceIds) {
        // By when it was made: a found one's record is younger than itself.
        return this.find().where(STATUS.eq(STATUS_COMPLETE)).orderBy(CREATED_AT, SortOrder.DESC)
            .orderBy(ID, SortOrder.DESC).firstOfEach(INSTANCE_ID, instanceIds);
    }

    /** @return each listed instance's completed backups made since, newest first, in one read */
    public @NonNull Map<Integer, List<Row>> completeSince(@NonNull Collection<Integer> instanceIds,
                                                          @NonNull Instant since) {
        Map<Integer, List<Row>> made = new LinkedHashMap<>();
        if (instanceIds.isEmpty()) {
            return made;
        }
        for (Row backup : this.find().where(INSTANCE_ID.in(List.copyOf(instanceIds))).where(STATUS.eq(STATUS_COMPLETE))
                .where(STARTED_AT.gte(since)).orderBy(ID, SortOrder.DESC).all()) {
            made.computeIfAbsent(backup.get(INSTANCE_ID), ignored -> new ArrayList<>()).add(backup);
        }
        return made;
    }

    /** A backup's change is filed on its instance. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .filedOn(InstanceModel.class, row -> row.get(INSTANCE_ID)));
}
