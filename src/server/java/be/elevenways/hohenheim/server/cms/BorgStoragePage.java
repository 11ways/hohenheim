package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimWidgets;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.backup.BorgStorageView;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.backup.HohenheimStorages;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.backup.borg.BorgChecks;
import be.elevenways.hohenheim.server.backup.borg.BorgImage;
import be.elevenways.hohenheim.server.backup.borg.BorgKeepWords;
import be.elevenways.hohenheim.server.backup.borg.BorgRepository;
import be.elevenways.hohenheim.server.backup.borg.BorgSheet;
import be.elevenways.hohenheim.server.backup.borg.BorgStorageKind;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.HistoryText;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.PrincipalRef;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.widget.common.WidgetInstance;
import be.elevenways.zenit.widget.common.WidgetTree;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * A Borg repository's page (board FO144 3a to 3c), drawn by {@link HohenheimWidgets#BORG_STORAGE}: its address and
 * keys, what it holds as its last whole read found, what keeps backups in it and, to an administrator, its passphrase
 * and key behind a press that is recorded.
 *
 * AIDEV-NOTE: the page reads no Borg server: every figure is what the last whole read kept on the storage
 * (BorgBackups.read), and opening the page starts the next read (BorgBackups.readForPage), whose figures the next
 * render shows. A figure no read said yet is said as not read yet, never as zero. Its reads are fixed in number: the
 * storage, its complete backups and dumps, and the names of their apps.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
final class BorgStoragePage {

    private BorgStoragePage() {
    }

    /** @return the page's one widget, read from the storage as stored: a page's record may come projected */
    static @NonNull WidgetTree widgets(@NonNull Row storage, @NonNull AccessContext access) {
        Row whole = Objects.requireNonNullElse(Models.get(BackupTargetModel.class).findById(
            storage.get(BackupTargetModel.ID)), storage);
        BorgBackups.readForPage(whole);
        return new WidgetTree(List.of(new WidgetInstance(HohenheimWidgets.BORG_STORAGE.id(), Map.of())
            .withData(view(whole, access))));
    }

    /** @return "Holds 86.4 GB" as the last whole read found it, "Not read yet" before one */
    static @NonNull String holds(@NonNull Row storage, @NonNull AccessContext access) {
        Object stored = RawValues.map(storage.get(BackupTargetModel.REPOSITORY)).get(BorgRepository.STORED_BYTES);
        return access.text(stored instanceof Number bytes
            ? words("borg_holds").withArg("bytes", bytes.longValue()) : unknownSize(storage));
    }


    /** @return "Not read yet" before the first whole read; "Size not known" after a read Borg said no size in */
    private static @NonNull Microcopy unknownSize(@NonNull Row storage) {
        return RawValues.map(storage.get(BackupTargetModel.REPOSITORY)).get(BorgRepository.READ_AT) == null
            ? words("borg_not_read_yet") : words("borg_size_unknown");
    }
    static @NonNull BorgStorageView view(@NonNull Row storage, @NonNull AccessContext access) {
        Map<String, Object> settings = HohenheimStorages.readableSettings(storage);
        Map<String, Object> repository = RawValues.map(storage.get(BackupTargetModel.REPOSITORY));
        boolean appendOnly = Boolean.TRUE.equals(settings.get(BorgStorageKind.APPEND_ONLY.getName()));
        Microcopy rule = BorgKeepWords.rule(BorgBackups.keepOf(settings), false);

        List<BorgStorageView.Fact> facts = new ArrayList<>();
        String address = BorgStorageKind.textOf(settings.get(BorgStorageKind.ADDRESS.getName()));
        if (address != null) {
            facts.add(fact("borg_fact_address", Microcopy.literal(address), true, null));
        }
        String hostKey = BorgStorageKind.textOf(settings.get(BorgStorageKind.HOST_KEY.getName()));
        if (hostKey != null) {
            facts.add(fact("borg_host_key", Microcopy.literal(BorgRepository.fingerprintOf(hostKey)), true, null));
        }
        facts.add(fact("borg_own_key", Microcopy.literal(BorgRepository.fingerprintOf(
            BorgStorageKind.ownPublicKey(settings))), true, words(appendOnly ? "borg_own_key_adds_only"
            : "borg_own_key_adds_and_removes")));
        Object mode = repository.get(BorgRepository.MODE);
        if (mode != null) {
            facts.add(fact("borg_encrypted", words("borg_encrypted_yes"), false, null));
        }
        BorgChecks.Facts checks = BorgChecks.factsOf(storage);
        facts.add(checked(checks));
        String version = BorgImage.version();
        if (version != null) {
            facts.add(fact("borg_version", words("borg_version_on").withArg("version", version)
                .withArg("server", ServerPrograms.nameOf(HostModel.LOCAL_HOST_NAME)), false, null));
        }

        Object stored = repository.get(BorgRepository.STORED_BYTES);
        Object data = repository.get(BorgRepository.DATA_BYTES);
        Object archives = repository.get(BorgRepository.ARCHIVES);
        Microcopy holds = stored instanceof Number bytes ? words("borg_holds_figure").withArg("bytes", bytes.longValue())
            : unknownSize(storage);
        Microcopy holdsLine = archives instanceof Number count && data instanceof Number dataBytes
            ? words("borg_holds_line").withArg("count", count.longValue()).withArg("data", dataBytes.longValue())
            : null;

        Integer id = storage.get(BackupTargetModel.ID);
        List<Row> backups = Models.get(InstanceBackupModel.class).find()
            .where(InstanceBackupModel.TARGET_ID.eq(id))
            .and(InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_COMPLETE)).all();
        List<Row> dumps = Models.get(DatabaseDumpModel.class).find()
            .where(DatabaseDumpModel.TARGET_ID.eq(id))
            .and(DatabaseDumpModel.STATUS.eq(BackupStatus.COMPLETE.key())).all();
        Row newest = null;
        Map<Integer, List<Row>> byApp = new LinkedHashMap<>();
        for (Row backup : backups) {
            Integer app = backup.get(InstanceBackupModel.INSTANCE_ID);
            if (app != null) {
                byApp.computeIfAbsent(app, ignored -> new ArrayList<>()).add(backup);
            }
            if (newest == null || later(backup, newest)) {
                newest = backup;
            }
        }
        Map<Integer, String> names = appNames(byApp.keySet());
        List<BorgStorageView.Fact> held = new ArrayList<>();
        held.add(fact("borg_keeps", words("borg_keeps_for_each").withArg("rule", rule), false, null));
        if (newest != null) {
            Integer app = newest.get(InstanceBackupModel.INSTANCE_ID);
            String name = app == null ? null : names.get(app);
            Instant at = InstanceBackupModel.madeAt(newest);
            if (at != null) {
                held.add(fact("column_last_backup", name == null ? words("borg_last_backup_at").withArg("at", at)
                    : words("borg_last_backup_of").withArg("at", at).withArg("name", name), false, null));
            }
        }
        checks.cache().forEach((server, bytes) -> held.add(new BorgStorageView.Fact(
            words("borg_working_files_on").withArg("server", ServerPrograms.nameOf(server)),
            words("borg_working_files").withArg("bytes", bytes), false, words("borg_working_files_detail"))));

        String panelSlug = CmsSupport.panelSlug(access.conduit());
        List<BorgStorageView.User> users = new ArrayList<>();
        byApp.forEach((app, rows) -> users.add(user("app-" + app, Objects.requireNonNullElseGet(names.get(app),
                () -> Objects.requireNonNullElse(RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(app)),
                    String.valueOf(app))),
            names.containsKey(app) ? CmsRoutes.open(panelSlug, HohenheimSlugs.INSTANCES, app).toUrl() : "",
            "borg_user_app", rows, InstanceBackupModel::madeAt)));
        Map<Integer, List<Row>> byDatabase = new LinkedHashMap<>();
        Map<Integer, String> databaseNames = new HashMap<>();
        for (Row dump : dumps) {
            Integer database = dump.get(DatabaseDumpModel.DATABASE_ID);
            if (database != null) {
                byDatabase.computeIfAbsent(database, ignored -> new ArrayList<>()).add(dump);
                databaseNames.putIfAbsent(database, dump.get(DatabaseDumpModel.DATABASE_NAME));
            }
        }
        byDatabase.forEach((database, rows) -> users.add(user("database-" + database,
            Objects.requireNonNullElse(databaseNames.get(database), String.valueOf(database)),
            CmsRoutes.open(panelSlug, HohenheimSlugs.DATABASES, database).toUrl(), "borg_user_database", rows,
            dump -> dump.get(DatabaseDumpModel.CREATED_AT))));

        Object silentSince = repository.get(BorgRepository.SILENT_SINCE);
        Instant silent = BorgBackups.instantText(silentSince);
        return new BorgStorageView(BackupTargetParts.added(storage, access),
            silent == null ? null : words("borg_silent_since").withArg("since", silent), facts, holds, holdsLine,
            held, users, HohenheimAccess.isAdmin(access) ? key(storage, repository, access) : null);
    }

    /**
     * @return the Checked row: the newest check and what it found, under it a standing damage, a check that gave no
     *         verdict, or the monthly read-back, in that order
     */
    private static BorgStorageView.@NonNull Fact checked(BorgChecks.@NonNull Facts checks) {
        BorgChecks.Ran checked = checks.checked();
        Microcopy value = checked == null ? words("borg_check_never")
            : words("borg_checked_at").withArg("at", checked.at()).withArg("verdict", verdict(checked));
        BorgChecks.Ran damage = checks.damage();
        BorgChecks.Ran readBack = checks.readBack();
        Microcopy detail;
        if (damage != null) {
            detail = BorgChecks.damageWords(damage);
        } else if (checks.unfinished() != null) {
            detail = BorgChecks.unfinishedWords(checks.unfinished(), checks.lastRan(checks.unfinished().kind()));
        } else if (readBack == null) {
            detail = words("borg_read_back_monthly_none");
        } else {
            detail = words("borg_read_back_monthly").withArg("at", readBack.at()).withArg("verdict", verdict(readBack));
        }
        return new BorgStorageView.Fact(words("borg_fact_checked"), value, false, detail);
    }

    private static @NonNull Microcopy verdict(BorgChecks.@NonNull Ran ran) {
        return words(switch (ran.verdict()) {
            case SOUND -> "borg_checked_sound";
            case DAMAGED -> "borg_checked_damaged";
        });
    }

    /** @return the Repository key panel: both reveals, the sheet, and who was last shown the passphrase */
    private static BorgStorageView.@NonNull Key key(@NonNull Row storage, @NonNull Map<String, Object> repository,
                                                    @NonNull AccessContext access) {
        Integer id = storage.get(BackupTargetModel.ID);
        Instant lastAt = BorgBackups.instantText(repository.get(BorgRepository.LAST_SHOWN_AT));
        PrincipalRef lastBy = PrincipalRef.fromKey(repository.get(BorgRepository.LAST_SHOWN_BY) instanceof String by
            ? by : null);
        Microcopy lastShown = lastAt == null ? null : lastBy == null
            ? words("borg_last_shown_at").withArg("at", lastAt)
            : words("borg_last_shown").withArg("at", lastAt).withArg("person", HistoryText.principal(lastBy, access));
        return new BorgStorageView.Key(HohenheimSecrets.BORG_PASSPHRASE.ref(id, "settings."
                + BorgStorageKind.PASSPHRASE.getName()),
            HohenheimSecrets.BORG_REPOSITORY_KEY.ref(id, "settings." + BorgStorageKind.REPOSITORY_KEY.getName()),
            HohenheimEndpoints.BORG_SHEET_DOWNLOAD.toUrl(Map.of(HohenheimEndpoints.BACKUP_TARGET_ID, id)),
            BorgSheet.neverShown(storage), lastShown, words("borg_shown_to").withArg("person",
                HistoryText.principal(access.principal().reference(), access)));
    }

    private static BorgStorageView.@NonNull User user(@NonNull String key, @NonNull String name, @NonNull String href,
                                                      @NonNull String kind, @NonNull List<Row> rows,
                                                      @NonNull Function<Row, @Nullable Instant> at) {
        Instant newest = null;
        for (Row row : rows) {
            Instant made = at.apply(row);
            if (made != null && (newest == null || made.isAfter(newest))) {
                newest = made;
            }
        }
        return new BorgStorageView.User(key, name, href, words(kind),
            words("borg_keeps_backups").withArg("count", rows.size()),
            newest == null ? null : words("borg_at").withArg("at", newest));
    }

    /** @return the names of the apps by id, in one read; an app no longer here is absent */
    private static @NonNull Map<Integer, String> appNames(@NonNull Collection<Integer> ids) {
        Map<Integer, String> names = new HashMap<>();
        if (ids.isEmpty()) {
            return names;
        }
        for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(List.copyOf(ids))).all()) {
            names.put(app.get(InstanceModel.ID), app.get(InstanceModel.NAME));
        }
        return names;
    }

    private static boolean later(@NonNull Row one, @NonNull Row other) {
        Instant a = InstanceBackupModel.madeAt(one);
        Instant b = InstanceBackupModel.madeAt(other);
        return a != null && (b == null || a.isAfter(b));
    }

    private static BorgStorageView.@NonNull Fact fact(@NonNull String label, @NonNull Microcopy value, boolean mono,
                                                      @Nullable Microcopy detail) {
        return new BorgStorageView.Fact(words(label), value, mono, detail);
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.BACKUP_TARGET.of(key);
    }
}
