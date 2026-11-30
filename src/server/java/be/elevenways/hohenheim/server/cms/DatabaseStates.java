package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.InstanceDatabaseLinks;
import be.elevenways.hohenheim.server.database.TenantDatabases;
import be.elevenways.hohenheim.server.project.Projects;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.peer.KeptRow;
import be.elevenways.zenit.server.peer.SharedRow;
import be.elevenways.zenit.server.peer.SharedStates;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * The state kind of managed databases: what this server tells its master of each of its databases, as the facts its
 * own Databases list draws (its state, the name it is shown by, its project, the apps using it and its newest backup).
 *
 * AIDEV-NOTE: an entry is the database's portable document of the columns its list reads ({@link #TOLD}), with this
 * process's verdict and those facts beside it, keyed by its id; the master revives it as a database row
 * (PeerRecords.rows) and draws each fact as told, never re-deriving a name, a project or a state from its own rows. The
 * newest backup is told as its moment and size: the master judges it overdue by its own clock, so the document stays
 * the same while nothing changes. A database is a shared model, so its commits tell the master at once; a container
 * stopping or a backup taken is seen at the minute compare.
 * AIDEV-NOTE: the kind is declared as describing databases (DatabaseModel.SCHEMA), so core tells every entry by the
 * one rule of what of a row may leave its owner (SharedStates): the password stays home whatever {@link #TOLD} says;
 * SharedKindsDriftTest probes each secret of the database against it.
 * AIDEV-NOTE: localized content: names (the shown name, the project's, the apps') are content; the verdict and the
 * reason a backup cannot run travel as copy (ToldFacts), worded by the master for its own reader.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DatabaseStates {

    /** The kind a database's state is offered and kept under. */
    public static final Identifier KIND = HohenheimIds.id("database_state");

    /** The columns the list draws or filters by, the only ones told. */
    private static final List<String> TOLD = List.of(DatabaseModel.ID.getName(), DatabaseModel.NAME.getName(),
        DatabaseModel.ENGINE.getName(), DatabaseModel.HOST_ID.getName(), DatabaseModel.ENGINE_ID.getName(),
        DatabaseModel.PLACEMENT.getName(), DatabaseModel.EPHEMERAL.getName(), DatabaseModel.STATUS.getName(),
        DatabaseModel.DB_NAME.getName());

    /** The name the database is shown by ({@link TenantDatabases#shownName}). */
    private static final String SHOWN_NAME = "shown_name";

    /** The name of the project it is made for, absent for none. */
    private static final String PROJECT = "project";

    /** The names of the apps using it, in its holder's order. */
    private static final String USED_BY = "used_by";

    /** Its newest complete dump: {@code at} (an ISO instant) and {@code bytes}; absent for none. */
    private static final String NEWEST_BACKUP = "newest_backup";

    /** Why it cannot be backed up now, as copy; absent when it can. */
    private static final String BACKUP_UNAVAILABLE = "backup_unavailable";

    private static final AtomicBoolean DECLARED = new AtomicBoolean();

    private DatabaseStates() {
    }

    /** Offers this server's databases' state to its master, once however often the handlers install. */
    public static void declare() {
        if (DECLARED.compareAndSet(false, true)) {
            SharedStates.declare(KIND, DatabaseStates.class, DatabaseModel.SCHEMA, DatabaseStates::entries);
        }
    }

    /**
     * @return one entry per database, its shown name as the title; the databases are judged together, each fact one
     *         read for them all
     */
    private static @NonNull List<SharedRow> entries() {
        DatabaseModel model = Models.get(DatabaseModel.class);
        Datasource datasource = model.getResolvedDatasource();
        List<Row> databases = model.find().noCache().all();
        List<Integer> ids = new ArrayList<>(databases.size());
        for (Row database : databases) {
            ids.add(database.get(DatabaseModel.ID));
        }
        Function<Row, DatabaseVerdict> verdicts = DatabaseVerdict.ofDatabases(databases);
        List<@Nullable String> shownNames = TenantDatabases.shownNames(databases);
        Map<String, Row> projects = Projects.projectsOf(DatabaseModel.MODEL_ID, ids);
        Map<Integer, List<Row>> users = InstanceDatabaseLinks.liveInstancesAmong(ids);
        Map<Integer, DatabaseBackups.Stored> newest = DatabaseBackups.newestOf(ids);
        List<@Nullable Microcopy> unavailable = DatabaseParts.backUpUnavailable(databases);
        List<SharedRow> entries = new ArrayList<>();
        for (int at = 0; at < databases.size(); at++) {
            Row database = databases.get(at);
            Integer id = database.get(DatabaseModel.ID);
            Map<String, Object> facts = new LinkedHashMap<>();
            facts.put(SHOWN_NAME, shownNames.get(at));
            Row project = projects.get(String.valueOf(id));
            if (project != null) {
                facts.put(PROJECT, String.valueOf((Object) project.get(ProjectModel.NAME)));
            }
            List<String> using = new ArrayList<>();
            for (Row app : users.getOrDefault(id, List.of())) {
                using.add(String.valueOf((Object) app.get(InstanceModel.NAME)));
            }
            facts.put(USED_BY, using);
            DatabaseBackups.Stored dump = newest.get(id);
            if (dump != null) {
                facts.put(NEWEST_BACKUP, Map.of("at", dump.at().toString(), "bytes", dump.bytes()));
            }
            Microcopy refused = unavailable.get(at);
            if (refused != null) {
                facts.put(BACKUP_UNAVAILABLE, ToldFacts.wired(refused));
            }
            DatabaseVerdict verdict = verdicts.apply(database);
            entries.add(ToldFacts.entry(model, database, datasource, TOLD, DatabaseModel.ID, DatabaseModel.NAME,
                verdict.cell(), verdict.health(), facts));
        }
        return entries;
    }

    /** @return the name a held database is shown by, as its server told it; its stored name when none was told */
    static @NonNull String shownName(@NonNull KeptRow database) {
        return database.told(SHOWN_NAME) instanceof String shown ? shown : database.title();
    }

    /** @return the name of the project a held database is made for, as its server told it; null for none */
    static @Nullable String project(@NonNull KeptRow database) {
        return database.told(PROJECT) instanceof String project ? project : null;
    }

    /** @return the names of the apps using a held database, as its server told them */
    static @NonNull List<String> usedBy(@NonNull KeptRow database) {
        List<String> names = new ArrayList<>();
        if (database.told(USED_BY) instanceof List<?> told) {
            for (Object name : told) {
                if (name instanceof String text) names.add(text);
            }
        }
        return names;
    }

    /**
     * @return the newest dump of a held database as its server told it, null for none
     * @throws ToldFacts.Unreadable for a told dump this build cannot read
     */
    static DatabaseBackups.@Nullable Stored newestBackup(@NonNull KeptRow database) {
        Object told = database.told(NEWEST_BACKUP);
        if (told == null) {
            return null;
        }
        if (!(told instanceof Map<?, ?> dump) || !(dump.get("at") instanceof String at)
                || !(dump.get("bytes") instanceof Number bytes)) {
            throw new ToldFacts.Unreadable("backup");
        }
        try {
            return new DatabaseBackups.Stored(0, Instant.parse(at), bytes.longValue());
        } catch (DateTimeParseException unreadable) {
            throw new ToldFacts.Unreadable("backup");
        }
    }

    /**
     * @return why a held database cannot be backed up now, as its server told it; null when it can
     * @throws ToldFacts.Unreadable for told words this build cannot read
     */
    static @Nullable Microcopy backupUnavailable(@NonNull KeptRow database) {
        return ToldFacts.readCopy(database.told(BACKUP_UNAVAILABLE), "backup");
    }
}
