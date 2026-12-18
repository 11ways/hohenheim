package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.backup.BorgBackupsLead;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.backup.HohenheimStorages;
import be.elevenways.hohenheim.server.backup.borg.BorgAddress;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.backup.borg.BorgKeepWords;
import be.elevenways.hohenheim.server.backup.borg.BorgRepository;
import be.elevenways.hohenheim.server.backup.borg.BorgStorageKind;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.CellMapper;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.HistoryText;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.peer.HeldRow;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.PrincipalRef;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * An app's Backups tab while its backups go to a Borg repository (board FO144 4a, 4c): the backups' own columns
 * (when, with a mark where the repository and Hohenheim disagree; the app's data; what it added; the app meanwhile;
 * who made it) and the words around the list.
 *
 * AIDEV-NOTE: the tab never waits for the repository: it draws the rows known now, starts a whole read
 * (BorgBackups.readForPage) and the read's rows join when it settled them. Every figure is said only as a row or a
 * read established it: an unknown size is an empty cell, never zero.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
final class BorgBackupsTab {

    /** The tab's columns for a Borg repository's backups. */
    static final String BACKUP_COLUMN = "borg_backup";
    static final String MARK_COLUMN = "borg_mark";
    static final String DATA_COLUMN = "borg_data";
    static final String ADDED_COLUMN = "borg_added";
    static final String MEANWHILE_COLUMN = "borg_meanwhile";
    static final String MADE_BY_COLUMN = "borg_made_by";

    /** The columns a Borg repository's backups draw and no other storage's do. */
    static final String[] COLUMNS = {BACKUP_COLUMN, MARK_COLUMN, DATA_COLUMN, ADDED_COLUMN, MEANWHILE_COLUMN,
        MADE_BY_COLUMN};

    private BorgBackupsTab() {
    }

    /** @return the storage the app's backups go to when it is a Borg repository, else null */
    static @Nullable Row borgTargetOf(@NonNull Row instance) {
        // A linked server's workload names another server's storages: never one of this server's.
        if (instance instanceof HeldRow) {
            return null;
        }
        InstanceBackups.Target target = InstanceBackups.targetOf(instance);
        Row storage = target == null ? null : Models.get(BackupTargetModel.class).findById(target.id());
        return BorgBackups.isBorg(storage) ? storage : null;
    }

    /** @return whether the app's backups go to a Borg repository */
    static boolean goesToBorg(@NonNull Row instance) {
        return borgTargetOf(instance) != null;
    }

    static @NonNull ColumnSpec backupColumn() {
        return ColumnSpec.virtual(BACKUP_COLUMN, words("borg_column_backup")).dateTime()
            .dateStyle(ColumnSpec.DateStyle.RECENT_AT).subtext(MARK_COLUMN).build();
    }

    static @NonNull ColumnSpec markColumn() {
        return ColumnSpec.virtual(MARK_COLUMN, words("borg_column_mark")).hidden().build();
    }

    static @NonNull ColumnSpec dataColumn() {
        return ColumnSpec.virtual(DATA_COLUMN, words("borg_column_data")).byteSize().build();
    }

    static @NonNull ColumnSpec addedColumn() {
        return ColumnSpec.virtual(ADDED_COLUMN, words("borg_column_added")).byteSize().build();
    }

    static @NonNull ColumnSpec meanwhileColumn() {
        return ColumnSpec.virtual(MEANWHILE_COLUMN, words("borg_column_meanwhile")).build();
    }

    static @NonNull ColumnSpec madeByColumn() {
        return ColumnSpec.virtual(MADE_BY_COLUMN, words("borg_column_made_by")).build();
    }

    /** @return when the backup was made: when Borg began it, for a found one when its archive says it began */
    static @Nullable Instant when(@NonNull Row backup) {
        return InstanceBackupModel.madeAt(backup);
    }

    /**
     * @return the row's mark: where the repository and Hohenheim disagree (found without a record, or gone), else why
     *         it failed as the reader may read it (the tab draws no failure column for a Borg repository)
     */
    static @Nullable String mark(@NonNull Row backup, @NonNull AccessContext access) {
        if (Boolean.TRUE.equals(summary(backup).get(InstanceBackupModel.SUMMARY_FOUND))) {
            return access.text(words("borg_mark_found"));
        }
        if (BackupStatus.GONE.key().equals(String.valueOf((Object) backup.get(InstanceBackupModel.STATUS)))) {
            return access.text(HohenheimMicrocopy.VIOLATIONS.of("borg_backup_gone"));
        }
        String error = backup.get(InstanceBackupModel.ERROR);
        if (error == null || error.isBlank() || access.conduit() == null) {
            return null;
        }
        String shown = WithheldFailure.of(Objects.requireNonNull(access.conduit())).shown(error);
        return shown.isEmpty() ? null : shown;
    }

    /** @return what the backup added to the repository as Borg counted it, null when it did not count it */
    static @Nullable Long added(@NonNull Row backup) {
        return summary(backup).get(InstanceBackupModel.SUMMARY_ADDED_BYTES) instanceof Number bytes
            ? bytes.longValue() : null;
    }

    /** @return "Kept running", "Stopped for 14s"; null where the backup does not say (a found one) */
    static @Nullable String meanwhile(@NonNull Row backup, @NonNull AccessContext access) {
        Map<String, Object> summary = summary(backup);
        if (Boolean.TRUE.equals(summary.get(InstanceBackupModel.SUMMARY_FOUND))) {
            return null;
        }
        if (summary.get(InstanceBackupModel.SUMMARY_STOPPED_MS) instanceof Number stopped && stopped.longValue() > 0) {
            return access.text(words("borg_stopped_for").withArg("seconds",
                Math.max(1, Math.round(stopped.longValue() / 1000.0))));
        }
        return summary.containsKey(InstanceBackupModel.SUMMARY_SNAPSHOT)
            || summary.containsKey(InstanceBackupModel.SUMMARY_ARCHIVE_ID) ? access.text(words("borg_kept_running"))
            : null;
    }

    /** @return who asked for the backup: a person, the system, "Schedule" for a schedule's step, or "Not known" */
    static @NonNull String madeBy(@NonNull Row backup, @NonNull AccessContext access) {
        return madeBy(backup, HistoryText.principals(makers(List.of(backup)), access), access);
    }

    /**
     * @return the page's Made by cells, every person named in one read however many people made its rows; null for
     *         every other column, which the list answers as before
     */
    static @NonNull CellMapper<Row> madeByCells(@NonNull List<Row> backups, @NonNull AccessContext access) {
        Map<PrincipalRef, String> names = HistoryText.principals(makers(backups), access);
        return (backup, column) -> MADE_BY_COLUMN.equals(column.name())
            ? CellMapper.Computed.orEmpty(madeBy(backup, names, access)) : null;
    }

    /** @return the people who asked for these backups, each once; a schedule's step names nobody */
    private static @NonNull Set<PrincipalRef> makers(@NonNull List<Row> backups) {
        Set<PrincipalRef> people = new LinkedHashSet<>();
        for (Row backup : backups) {
            Map<String, Object> summary = summary(backup);
            PrincipalRef by = Boolean.TRUE.equals(summary.get(InstanceBackupModel.SUMMARY_MADE_BY_SCHEDULE)) ? null
                : PrincipalRef.fromKey(summary.get(InstanceBackupModel.SUMMARY_MADE_BY) instanceof String key ? key
                    : null);
            if (by != null) {
                people.add(by);
            }
        }
        return people;
    }

    private static @NonNull String madeBy(@NonNull Row backup, @NonNull Map<PrincipalRef, String> names,
                                          @NonNull AccessContext access) {
        Map<String, Object> summary = summary(backup);
        if (Boolean.TRUE.equals(summary.get(InstanceBackupModel.SUMMARY_MADE_BY_SCHEDULE))) {
            return access.text(words("borg_made_by_schedule"));
        }
        PrincipalRef by = PrincipalRef.fromKey(summary.get(InstanceBackupModel.SUMMARY_MADE_BY)
            instanceof String key ? key : null);
        String named = by == null ? null : names.get(by);
        // A backup that recorded nobody (made before the system named itself, or by work no identity names) is
        // said not known, never left empty and never credited to anyone.
        return named != null ? named : access.text(words("borg_made_by_unknown"));
    }

    /**
     * The words around the list, and the start of the whole read that brings the repository's list.
     *
     * @return null when the app's backups go to no Borg repository
     */
    static @Nullable BorgBackupsLead lead(@NonNull Row instance, @NonNull String panelSlug,
                                          @NonNull AccessContext access) {
        Row storage = borgTargetOf(instance);
        if (storage == null) {
            return null;
        }
        BorgBackups.readForPage(storage);
        Map<String, Object> settings = HohenheimStorages.readableSettings(storage);
        Map<String, Object> repository = RawValues.map(storage.get(BackupTargetModel.REPOSITORY));
        String name = String.valueOf((Object) storage.get(BackupTargetModel.NAME));
        String appName = String.valueOf((Object) instance.get(InstanceModel.NAME));
        int app = instance.get(InstanceModel.ID);
        Microcopy removes = null;
        List<String> dates = new ArrayList<>();
        for (Row removed : BorgBackups.removedByNext(storage, app, Now.instant())) {
            Instant at = when(removed);
            if (at != null) {
                dates.add(access.text(HohenheimMicrocopy.INSTANCE.of("back_up_removed_at").withArg("at", at)));
            }
        }
        if (!dates.isEmpty()) {
            removes = words("borg_next_removes").withArg("count", dates.size())
                .withArg("dates", String.join(", ", dates));
        }
        Instant silent = BorgBackups.instantText(repository.get(BorgRepository.SILENT_SINCE));
        Instant read = BorgBackups.instantText(repository.get(BorgRepository.READ_AT));
        long count = Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.INSTANCE_ID.eq(app))
            .and(InstanceBackupModel.TARGET_ID.eq(storage.get(BackupTargetModel.ID)))
            .and(InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_COMPLETE)).count();
        Microcopy footer = silent != null
            ? read == null ? words("borg_list_silent_never") : words("borg_list_silent").withArg("at", read)
            : read == null ? null : words("borg_list_read").withArg("count", count).withArg("app", appName)
                .withArg("storage", name).withArg("at", read);
        String host = BorgStorageKind.textOf(settings.get(BorgStorageKind.ADDRESS.getName()));
        String hostName = host == null ? name : hostOf(host);
        String href = HohenheimAccess.isAdmin(access) ? CmsRoutes.subpage(panelSlug, HohenheimSlugs.BACKUP_TARGETS,
            storage.get(BackupTargetModel.ID), RecordOverview.SLUG).toUrl() : "";
        return new BorgBackupsLead(words("borg_backups_go_to"), name, href,
            words("borg_backups_keep").withArg("rule", BorgKeepWords.rule(BorgBackups.keepOf(settings), true)),
            removes,
            silent == null ? null : words("borg_silent_title").withArg("storage", name),
            silent == null ? null : words("borg_silent_body").withArg("host", hostName).withArg("since", silent)
                .withArg("app", appName),
            silent == null ? null : words("borg_silent_after"),
            footer);
    }

    private static @NonNull String hostOf(@NonNull String address) {
        try {
            return BorgAddress.parse(address).host();
        } catch (IllegalArgumentException unreadable) {
            return address;
        }
    }

    private static @NonNull Map<String, Object> summary(@NonNull Row backup) {
        return RawValues.map(backup.get(InstanceBackupModel.SUMMARY));
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.INSTANCE_BACKUP.of(key);
    }
}
