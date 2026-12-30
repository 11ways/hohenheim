package be.elevenways.hohenheim.server.instance;

import be.elevenways.constateur.Json;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceBackupModel.UsedDatabase;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.database.DatabaseEnvInjection;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.KnownValueRedactor;
import be.elevenways.zenit.common.text.Texts;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.orm.query.SortOrder;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * What a new app restored from a backup waits for before its first start ({@link InstanceModel#RESTORE_WAITS}): the
 * databases the app it came from used, and its own variables that name a database this Hohenheim manages.
 *
 * AIDEV-NOTE: the one home of the rule that a restored app never starts by itself against the database of the app it
 * came from (RB2, 2026-12-17). Its restore makes it whole and leaves it stopped (InstanceBackups.landRestore); while
 * the mark stands only a person's deploy starts it, and that deploy is refused while one of its own variables still
 * names a database that is not attached to it ({@link #declineToStart}, asked by DeployStartPolicy); the first start
 * lifts the mark ({@link #end}). A variable is named by its key, never its value. Unknown databases (a backup of an
 * older build whose app is gone) hold the app as known ones do: not knowing is no evidence of none.
 *
 * The same mark holds an app whose kept folders were on storage that was replaced ({@link #lose}): it is started by
 * nobody until they are there again, which AreaData looks at on each start and backup ({@link #found}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class RestoreWaits {

    /** The read's line naming what the app waits for. */
    public static final String WAITS_LINE = "waits";

    /** The read's line naming the calls that follow, in order. */
    public static final String NEXT_LINE = "next";

    private RestoreWaits() {
    }

    /**
     * What one restored app waits for.
     *
     * @param backupId  the backup it was restored from
     * @param taken     when that backup was taken, what each database's nearest dump is judged against
     * @param databases the databases the app it came from used, null when that is not known
     * @param variables the keys of its own variables naming a database this Hohenheim manages
     * @param image     the program it ran then, as its imported image and what that was built over (an application's),
     *                  which its first deploy runs;
     *                  null for every other kind
     * @param lost      whether its kept folders were not on the storage that took the place of theirs; an app that is
     *                  only that was restored from nothing, its {@code backupId} 0
     * @param shared    the shared folders it uses that were not on that storage either
     */
    public record Waits(int backupId, @Nullable Instant taken, @Nullable List<UsedDatabase> databases,
                        @NonNull List<String> variables, ApplicationReleases.@Nullable CarriedImage image,
                        boolean lost, @NonNull List<String> shared) {

        private static final Waits NOTHING = new Waits(0, null, List.of(), List.of(), null, false, List.of());

        private @NonNull Waits withLost(boolean own, @NonNull List<String> sharedOnes) {
            return new Waits(this.backupId, this.taken, this.databases, this.variables, this.image, own, sharedOnes);
        }

        /** @return whether folders it uses went with the storage they were on */
        public boolean lostFolders() {
            return this.lost || !this.shared.isEmpty();
        }

        /** @return whether a database holds the app: it used one, may have, or a variable of its own names one */
        public boolean holds() {
            return this.databases == null || !this.databases.isEmpty() || !this.variables.isEmpty();
        }
    }

    /** @return the managed databases an app uses now, as a backup's summary notes them */
    public static @NonNull List<UsedDatabase> usedBy(int appId) {
        List<UsedDatabase> used = new ArrayList<>();
        for (Row link : Models.get(InstanceDatabaseModel.class).findByInstanceId(appId)) {
            Integer databaseId = link.get(InstanceDatabaseModel.DATABASE_ID);
            Row database = databaseId == null ? null : Models.get(DatabaseModel.class).findById(databaseId);
            if (database != null) {
                used.add(new UsedDatabase(databaseId, String.valueOf((Object) database.get(DatabaseModel.NAME)),
                    database.get(DatabaseModel.DB_NAME), DatabaseInstances.handleOf(databaseId)));
            }
        }
        return used;
    }

    /** @return the summary's form of {@link #usedBy} */
    public static @NonNull List<Map<String, Object>> summaryOf(int appId) {
        return usedBy(appId).stream().map(UsedDatabase::toSummary).toList();
    }

    /**
     * Judges what a new app restored from {@code backup} waits for, once its variables are written.
     *
     * @param sourceId the app the backup was made of, null when unknown
     * @param image    the imported image an application's first deploy runs, null for another kind
     */
    static @NonNull Waits judge(@NonNull Row backup, @Nullable Integer sourceId, int newId,
                                ApplicationReleases.@Nullable CarriedImage image) {
        List<UsedDatabase> databases = InstanceBackupModel.databasesOf(backup);
        if (databases == null && sourceId != null) {
            // A backup of an older build names none: the app it came from says, while its record (trashed or not) is
            // there; its links go with its purge, and then it is not known.
            Row source = Models.get(InstanceModel.class).find().withTrashed().where(InstanceModel.ID.eq(sourceId))
                .first();
            databases = source == null ? null : usedBy(sourceId);
        }
        Instant taken = backup.get(InstanceBackupModel.STARTED_AT);
        return new Waits(backup.get(InstanceBackupModel.ID), taken, databases,
            namingVariables(newId, databases == null ? List.of() : databases, Set.of()), image, false, List.of());
    }

    /** Marks the app as waiting for {@code waits}; it never starts by itself from here on. */
    static void begin(int appId, @NonNull Waits waits) {
        Map<String, Object> mark = new LinkedHashMap<>();
        mark.put("backup", waits.backupId());
        mark.put("taken", waits.taken() == null ? null : waits.taken().toString());
        mark.put("databases", waits.databases() == null ? null
            : waits.databases().stream().map(UsedDatabase::toSummary).toList());
        mark.put("variables", waits.variables());
        mark.put("lost", waits.lost());
        mark.put("shared", waits.shared());
        mark.put("image", waits.image() == null ? null : waits.image().id());
        mark.put("image_reference", waits.image() == null ? null : waits.image().reference());
        mark.put("image_recipe", waits.image() == null ? null : waits.image().recipe());
        Models.get(InstanceModel.class).find().withTrashed().where(InstanceModel.ID.eq(appId))
            .assign(InstanceModel.RESTORE_WAITS, Json.line(mark)).updateAll();
    }

    /**
     * Marks the app as having lost folders with the storage they were on, beside what it waits for already.
     *
     * @param own    whether kept folders of its own are gone
     * @param shared the names of the shared folders it uses that are gone
     */
    static void lose(int appId, boolean own, @NonNull List<String> shared) {
        Row app = Models.get(InstanceModel.class).find().noCache().withTrashed().where(InstanceModel.ID.eq(appId))
            .first();
        Waits before = app == null ? null : of(app);
        Waits waits = before == null ? Waits.NOTHING : before;
        Set<String> names = new LinkedHashSet<>(waits.shared());
        names.addAll(shared);
        begin(appId, waits.withLost(own || waits.lost(), List.copyOf(names)));
    }

    /** @return the shared folders apps of a server wait for since their storage was replaced, as stored */
    public static @NonNull Set<String> sharedLostOn(int serverId) {
        Set<String> names = new HashSet<>();
        for (Row app : waiting()) {
            if (Objects.equals(app.get(InstanceModel.HOST_ID), serverId) && lost(app)) {
                Waits waits = stored(app);
                names.addAll(waits == null ? List.of() : waits.shared());
            }
        }
        return names;
    }

    /** Lifts {@link #lose}: its folders are there; what else it waits for stays. */
    static void found(int appId) {
        Row app = Models.get(InstanceModel.class).findById(appId);
        Waits waits = app == null ? null : stored(app);
        if (waits != null && waits.backupId() != 0) {
            begin(appId, waits.withLost(false, List.of()));
        } else if (waits != null) {
            end(appId);
        }
    }

    /** @return whether the app's folders were lost with their storage; an unreadable mark holds it by itself */
    static boolean lost(@NonNull Row app) {
        try {
            Waits waits = stored(app);
            return waits != null && waits.lostFolders();
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    /** @return the ids of the {@code model} records (a shared database server's) whose engine lost its data so */
    public static @NonNull Set<Integer> ownersThatLost(@NonNull Identifier model) {
        Set<Integer> owners = new HashSet<>();
        for (Row app : waiting()) {
            if (model.toString().equals(app.get(InstanceModel.GENERATED_FOR_MODEL)) && lost(app)) {
                owners.add(app.get(InstanceModel.GENERATED_FOR_ID));
            }
        }
        return owners;
    }

    /** Lifts the mark: the app has started once. */
    public static void end(int appId) {
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(appId))
            .where(InstanceModel.RESTORE_WAITS.isNotNull()).assign(InstanceModel.RESTORE_WAITS, null).updateAll();
    }

    /**
     * @return what the app waits for, null for one that waits for nothing
     * @throws IllegalStateException for a mark it cannot read: a mark that cannot be read still holds the app
     */
    public static @Nullable Waits of(@NonNull Row app) {
        String stored = app.get(InstanceModel.RESTORE_WAITS);
        if (stored == null || stored.isBlank()) {
            return null;
        }
        Map<String, Object> mark = RawValues.map(Json.parse(stored));
        if (!(mark.get("backup") instanceof Number backup)) {
            throw new IllegalStateException("the restore mark of app " + app.get(InstanceModel.ID) + " is unreadable");
        }
        String taken = Texts.stringOrNull(mark.get("taken"));
        List<UsedDatabase> databases = null;
        if (mark.get("databases") != null) {
            Row stand = Models.get(InstanceBackupModel.class).createEmptyRow();
            stand.set(InstanceBackupModel.SUMMARY, Map.of(InstanceBackupModel.SUMMARY_DATABASES,
                mark.get("databases")));
            databases = InstanceBackupModel.databasesOf(stand);
        }
        List<String> variables = new ArrayList<>();
        for (Object key : RawValues.list(mark.get("variables"))) {
            String text = Texts.stringOrNull(key);
            if (text != null) {
                variables.add(text);
            }
        }
        // A mark of before 2026-12-24 tells nothing of what the image was built over: not known, then.
        String image = Texts.stringOrNull(mark.get("image"));
        return new Waits(backup.intValue(), taken == null ? null : Instant.parse(taken), databases, variables,
            image == null ? null : new ApplicationReleases.CarriedImage(image,
                Texts.stringOrNull(mark.get("image_reference")), Texts.stringOrNull(mark.get("image_recipe"))),
            Boolean.TRUE.equals(mark.get("lost")), RawValues.list(mark.get("shared")).stream()
                .map(Texts::stringOrNull).filter(Objects::nonNull).toList());
    }

    /**
     * @return what the app waits for as its stored row says now, read past any cache: a start is judged on what was
     *         written, never on a row read before
     */
    public static @Nullable Waits stored(@NonNull Row app) {
        Row now = Models.get(InstanceModel.class).find().noCache().withTrashed()
            .where(InstanceModel.ID.eq(app.get(InstanceModel.ID))).first();
        return now == null ? null : of(now);
    }

    /** @return the program an application that waits runs at its first deploy, null for any other app */
    public static ApplicationReleases.@Nullable CarriedImage heldImage(@NonNull Row app) {
        Waits waits = stored(app);
        return waits == null ? null : waits.image();
    }

    /**
     * The refusal of a deploy of a waiting app, or null where it may go on: anything but a person's deploy is refused,
     * and a person's while one of its own variables names a database that is not attached to it.
     */
    public static @Nullable Microcopy declineToStart(@NonNull DeployTrigger trigger, @NonNull Row app) {
        Waits waits;
        try {
            waits = stored(app);
        } catch (RuntimeException unreadable) {
            Blast.log("RESTORE: the restore mark of app", app.get(InstanceModel.ID), "is unreadable; it stays held -",
                unreadable.getMessage());
            return HohenheimMicrocopy.VIOLATIONS.of("restore_waits_start").withArg("name", nameOf(app));
        }
        // One that only lost its folders is refused by the look for them, which names them (AreaData).
        if (waits == null || waits.backupId() == 0) {
            return null;
        }
        if (!trigger.pressedByPerson()) {
            return HohenheimMicrocopy.VIOLATIONS.of("restore_waits_start").withArg("name", nameOf(app));
        }
        int appId = app.get(InstanceModel.ID);
        Set<Integer> attached = new HashSet<>();
        for (Row link : Models.get(InstanceDatabaseModel.class).findByInstanceId(appId)) {
            attached.add(link.get(InstanceDatabaseModel.DATABASE_ID));
        }
        List<String> naming = namingVariables(appId, waits.databases() == null ? List.of() : waits.databases(),
            attached);
        return naming.isEmpty() ? null : HohenheimMicrocopy.VIOLATIONS.of("restore_waits_variables")
            .withArg("name", nameOf(app)).withArg("keys", String.join(", ", naming));
    }

    /**
     * @return the keys of the app's own variables, and the paths of its config files, whose value holds the address or
     *         the password of a database this Hohenheim manages, or the address of one the app it came from used, none
     *         of them among {@code attached}; what its kept folders hold is not read
     */
    private static @NonNull List<String> namingVariables(int appId, @NonNull List<UsedDatabase> recorded,
                                                         @NonNull Set<Integer> attached) {
        List<Set<String>> marks = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        for (Row database : Models.get(DatabaseModel.class).find().all()) {
            int id = database.get(DatabaseModel.ID);
            seen.add(id);
            if (!attached.contains(id)) {
                Set<String> marksOf = new HashSet<>();
                addMark(marksOf, DatabaseInstances.handleOf(id));
                String password = database.get(DatabaseModel.DB_PASSWORD);
                addMark(marksOf, password);
                addMark(marksOf, DatabaseEnvInjection.urlEncoded(password));
                marks.add(marksOf);
            }
        }
        // One the app it came from used and that is gone since is named by the address it was reached at.
        for (UsedDatabase used : recorded) {
            if (!seen.contains(used.id()) && !attached.contains(used.id())) {
                Set<String> marksOf = new HashSet<>();
                addMark(marksOf, used.host());
                marks.add(marksOf);
            }
        }
        List<String> keys = new ArrayList<>();
        new InstanceVariables().ownValuesFor(appId).forEach((key, value) -> {
            if (value != null && marks.stream().anyMatch(each -> each.stream().anyMatch(value::contains))) {
                keys.add(key);
            }
        });
        // Its config files too, each by its path: a file can hold an address as a variable can.
        for (Row file : Models.get(InstanceFileModel.class).find().where(InstanceFileModel.INSTANCE_ID.eq(appId))
                .all()) {
            String content = file.get(InstanceFileModel.CONTENT);
            if (content != null && marks.stream().anyMatch(each -> each.stream().anyMatch(content::contains))) {
                keys.add(String.valueOf((Object) file.get(InstanceFileModel.CONTAINER_PATH)));
            }
        }
        return keys;
    }

    /** Adds a value that names a database where it is long enough to name nothing else by chance. */
    private static void addMark(@NonNull Set<String> marks, @Nullable String value) {
        if (value != null && value.length() >= KnownValueRedactor.MIN_LENGTH) {
            marks.add(value);
        }
    }

    /** @return what the app waits for in words, its databases with each one's nearest dump */
    public static @NonNull Microcopy words(@NonNull Row app, @NonNull Waits waits) {
        return words(app, waits, waits.lost() ? newestBackup(app) : null);
    }

    /** {@link #words(Row, Waits)} for a list, which read the newest backups of its apps at once. */
    public static @NonNull Microcopy words(@NonNull Row app, @NonNull Waits waits, @Nullable Row backup) {
        String name = nameOf(app);
        if (waits.lost()) {
            return backup == null ? HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_waits_lost").withArg("name", name)
                : HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_waits_lost_backup").withArg("name", name)
                    .withArg("backup", codeOf(backup));
        }
        if (!waits.shared().isEmpty()) {
            return HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_waits_shared").withArg("name", name)
                .withArg("folders", String.join(", ", waits.shared()));
        }
        Microcopy databases;
        if (waits.databases() == null) {
            databases = HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_waits_unknown").withArg("name", name);
        } else if (waits.databases().isEmpty()) {
            databases = HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_waits_none").withArg("name", name);
        } else {
            List<Microcopy> each = new ArrayList<>();
            for (UsedDatabase used : waits.databases()) {
                each.add(ApplicationFolderRestore.databaseWord(used.id(), used.name(), waits.taken()));
            }
            databases = HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_waits_databases").withArg("name", name)
                .withArg("count", each.size()).withArg("each", Microcopy.list(each));
        }
        return HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_waits").withArg("databases", databases)
            .withArg("variables", waits.variables().isEmpty() ? Microcopy.literal("")
                : HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_waits_own_variables").withArg("count",
                    waits.variables().size()).withArg("keys", String.join(", ", waits.variables())));
    }

    /**
     * @return the calls that follow, in order, as an assistant gives them: each database's nearest dump restored as a
     *         new database, that database attached, the app deployed
     */
    public static @NonNull String next(@NonNull Row app, @NonNull Waits waits) {
        if (waits.lost()) {
            Row backup = newestBackup(app);
            return backup == null ? "database_dump_restore of its newest dump, for a database"
                : "backup_restore code=" + codeOf(backup);
        }
        if (!waits.shared().isEmpty()) {
            return "shared_folder_set make_again=empty for " + String.join(", ", waits.shared())
                + ", then its files copied back, then deploy";
        }
        String code = RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf((Object) app.get(
            InstanceModel.ID)));
        String appCode = code == null ? "#" + app.get(InstanceModel.ID) : code;
        List<String> calls = new ArrayList<>();
        for (UsedDatabase used : waits.databases() == null ? List.<UsedDatabase>of() : waits.databases()) {
            Row dump = ApplicationFolderRestore.nearestDump(used.id(), waits.taken());
            if (dump != null) {
                calls.add("database_dump_restore code=" + ApplicationFolderRestore.dumpCode(dump));
            }
            calls.add("app_database_set app=" + appCode + " database=<the database restored for " + used.name()
                + ">");
        }
        if (!waits.variables().isEmpty()) {
            calls.add("variable_set for " + String.join(", ", waits.variables()) + " on " + appCode);
        }
        calls.add("deploy code=" + appCode);
        return String.join(", then ", calls);
    }

    /** @return per waiting app among {@code apps}, its two read lines; one whose mark cannot be read says so */
    static @NonNull Map<String, List<RecordReadLines.Line>> lines(@NonNull List<Row> apps,
                                                                 @NonNull AccessContext reader) {
        Map<String, List<RecordReadLines.Line>> lines = new HashMap<>();
        for (Row app : apps) {
            Waits waits;
            try {
                waits = of(app);
            } catch (RuntimeException unreadable) {
                waits = null;
            }
            if (waits != null) {
                lines.put(String.valueOf((Object) app.get(InstanceModel.ID)), List.of(
                    new RecordReadLines.Line(WAITS_LINE, reader.text(words(app, waits))),
                    new RecordReadLines.Line(NEXT_LINE, next(app, waits))));
            }
        }
        return lines;
    }

    private static @Nullable Row newestBackup(@NonNull Row app) {
        int id = app.get(InstanceModel.ID);
        return Models.get(InstanceBackupModel.class).newestCompleteOfEach(List.of(id)).get(id);
    }

    private static @NonNull String codeOf(@NonNull Row backup) {
        int id = backup.get(InstanceBackupModel.ID);
        return Objects.requireNonNullElse(RecordCodes.codeUnjudged(InstanceBackupModel.MODEL_ID, String.valueOf(id)),
            "#" + id);
    }

    /** @return the apps that wait, oldest first */
    public static @NonNull List<Row> waiting() {
        return Models.get(InstanceModel.class).find().where(InstanceModel.RESTORE_WAITS.isNotNull())
            .orderBy(InstanceModel.ID, SortOrder.ASC).all();
    }

    /** @return the name its reader knows it by: a database server's own, never its engine's */
    public static @NonNull String nameOf(@NonNull Row app) {
        return app.get(InstanceModel.GENERATED_FOR_MODEL) == null ? String.valueOf((Object) app.get(InstanceModel.NAME))
            : OwnedInstances.knownAs(app).name();
    }
}
