package be.elevenways.hohenheim.server;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.server.ServerZenitRuntime;
import be.elevenways.zenit.server.orm.DatabaseEngine;
import be.elevenways.zenit.server.orm.DatasourceFactory;
import be.elevenways.zenit.server.orm.PostgresDatasource;
import be.elevenways.zenit.server.orm.SqliteDatasource;
import be.elevenways.zenit.server.orm.migration.MigrationRunner;
import be.elevenways.zenit.server.setting.ServerSettings;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Database initialization and datasource management, on SQLite or PostgreSQL: {@code init()} refuses to construct
 * a datasource of any other engine, which no Hohenheim suite proves.
 *
 * AIDEV-NOTE: the datasource is zenit's DEFAULT datasource, resolved by the framework:
 * {@code database.url} (settings/local.dry, or ZENIT__DATABASE__URL) wins, and the
 * hohenheim settings only supply the FALLBACK url ({@link #fallbackUrl}). The hohenheim
 * key {@code database.url} is a deprecated app-owned spelling still honoured as that
 * fallback. Its sibling {@code database.path} (which the installer seeded until 2026-09-24,
 * relative on the oldest hosts) is RETIRED: boot moves it to zenit's database.url, a relative
 * path resolved against the settings root (HohenheimRetiredNames), so an upgraded server
 * opens the same file; only its default, or a test lane's in-process value, still reaches
 * the fallback here.
 *
 * AIDEV-NOTE: FOREIGN KEYS ARE ON, deliberately. zenit opens every SQLite url with
 * foreign_keys=on unless the url says otherwise (zenit 8a86d3c2, 2026-09-22), and
 * hohenheim does not opt out: the schema declares its references and a delete that would
 * orphan rows is a defect to refuse, not a state to accumulate. The production database
 * ran with enforcement off until then, so orphans may already exist; {@link #init}
 * reports them loudly at boot, the {@code CheckForeignKeys} task keeps reporting them to
 * an operator until they are repaired, and {@code --foreign-key-orphans} is the offline
 * repair. Nothing here ever deletes one on its own.
 */
public class HohenheimDatabase {

    private static SqlDatasource datasource;

    /**
     * Opens the datasource and migrates it; migrations are auto-discovered from the classpath
     * (hohenheim's single M001_HohenheimBaseline plus zenit-auth auth_* and zenit system_task*),
     * never hand-listed. Stored ids are reconciled in the same step (the framework's shared upgrade step), so a row
     * stored under a renamed id reads under today's spelling to every query.
     */
    public static void init() {
        openDatasource();
        new MigrationRunner(datasource).migrateAndReconcile().requireSuccess();
        reportForeignKeyViolations();
        // Mint/read the namespace token every daemon resource name carries, so it is in
        // the boot log before anything can be deployed under it.
        ControllerIdentity.resolve();
    }

    /**
     * How long an offline command waits for a lock the running server holds: a start writes for longer than the five
     * seconds a server waits for another program's write.
     */
    private static final int OFFLINE_LOCK_WAIT_MILLIS = 60_000;

    /**
     * {@link #openDatasource()} for an offline command beside a server that may be starting: it waits a minute for the
     * file's lock, unless the address of the database says another time, and then fails as before.
     */
    public static SqlDatasource openOfflineDatasource() {
        return openDatasource(true);
    }

    /** @return the address a SQLite file is opened at by an offline command, any other address as it is */
    public static @NonNull String offlineUrl(@NonNull String url) {
        return !url.startsWith("jdbc:sqlite:") || url.contains("busy_timeout=") ? url
            : url + (url.contains("?") ? "&" : "?") + "busy_timeout=" + OFFLINE_LOCK_WAIT_MILLIS;
    }

    /**
     * Builds the datasource and registers it as the framework default, without
     * migrating: the migration-CLI path supplies it to ServerZenitRuntime, which owns
     * the run and closes it afterwards.
     *
     * @return the registered default datasource
     * @throws IllegalStateException when the resolved url is neither SQLite nor PostgreSQL; nothing was built
     */
    public static SqlDatasource openDatasource() {
        return openDatasource(false);
    }

    private static SqlDatasource openDatasource(boolean offline) {
        String fallback = fallbackUrl();
        DatasourceFactory.Resolution resolved = resolution(fallback);
        requireProvenEngine(DatabaseEngine.forUrl(resolved.url()), resolved);
        requireDurableFile(resolved.url(), ServerZenitRuntime.SETTINGS_ROOT);
        // Make this the framework's default datasource so model singletons resolve it. Done here
        // (not just at boot) so test classes that re-init with a fresh DB stay in sync. The
        // framework resolves the SAME inputs again, so what it opens is what was checked.
        // AIDEV-NOTE: a re-init supersedes only the datasource THIS class opened before: the default registry
        // refuses any other binding of the name, so a datasource someone else bound fails the boot loudly.
        if (datasource != null) {
            Datasources.unregister(Datasources.DEFAULT, datasource);
        }
        String waiting = offline ? offlineUrl(resolved.url()) : resolved.url();
        if (waiting.equals(resolved.url())) {
            datasource = ServerZenitRuntime.registerDefaultDatasource(fallback);
        } else {
            SqliteDatasource file = new SqliteDatasource(waiting);
            Datasources.register(Datasources.DEFAULT, file);
            datasource = file;
        }
        return datasource;
    }

    /**
     * Opens a database file that is not this machine's own as the default datasource and brings it to this program's
     * schema: the copy a recovery archive was opened to (ArchivedStorages), in an offline command's process.
     */
    public static void openApart(@NonNull Path file) {
        if (datasource != null) {
            Datasources.unregister(Datasources.DEFAULT, datasource);
        }
        SqliteDatasource apart = new SqliteDatasource("jdbc:sqlite:" + file);
        Datasources.register(Datasources.DEFAULT, apart);
        datasource = apart;
        new MigrationRunner(apart).migrateAndReconcile().requireSuccess();
    }

    /**
     * THE resolution of the control-plane database url: zenit's precedence over hohenheim's
     * fallback. The file a restore replaces and the file a rehearsal refuses are read from
     * here too, so they can never name a different database than the one the server opens.
     */
    public static DatasourceFactory.@NonNull Resolution resolution() {
        return resolution(fallbackUrl());
    }

    private static DatasourceFactory.@NonNull Resolution resolution(@NonNull String fallback) {
        ServerZenitRuntime.loadDefaultSettings();
        return DatasourceFactory.resolve(ServerSettings.VALUES, fallback);
    }

    /**
     * The url the framework falls back to when {@code database.url} is not configured:
     * the deprecated hohenheim {@code database.url} when set, else the SQLite file at the
     * hohenheim {@code database.path} (no settings source carries it past boot, see the class note).
     */
    static @NonNull String fallbackUrl() {
        String legacyUrl = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.URL);
        if (legacyUrl != null && !legacyUrl.isBlank()) {
            Blast.log("Datasource: hohenheim database.url is deprecated; move it to zenit's"
                + " database.url (settings/local.dry or ZENIT__DATABASE__URL)");
            return legacyUrl.trim();
        }
        return "jdbc:sqlite:" + Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.PATH);
    }

    /** Where HotSpot keeps its performance-data folders, whatever java.io.tmpdir says. */
    private static final Path PERF_DATA_PARENT = Path.of("/tmp");

    /** The name prefix of a performance-data folder. */
    private static final String PERF_DATA_FOLDER = "hsperfdata_";

    /**
     * Refuses a SQLite control database this process would lose or cannot write; every other url passes.
     *
     * AIDEV-NOTE: HotSpot's perf-data setup changes into /tmp/hsperfdata_<user> and cannot change back when the folder
     * the JVM started in is not readable by its user (it saves that folder with open(".")), so user.dir, zenit's
     * settings root and a relative SQLite file all land there, local.dry is not found and the fallback database is made
     * in a temporary folder: under the unit's PrivateTmp it is gone at the next restart (R15, 2026-12-02: a pre-mounted,
     * root-owned 0711 /opt/hohenheim; reproduced on JDK 25 with a 0311 working directory). Refused here, before
     * anything is opened, never quietly served.
     *
     * @param settingsRoot the settings root this process resolved ({@link ServerZenitRuntime#SETTINGS_ROOT})
     * @throws IllegalStateException naming the file, the reason and the repair
     */
    public static void requireDurableFile(@NonNull String url, @NonNull Path settingsRoot) {
        Path file = sqliteFile(url);
        if (file == null) {
            return;
        }
        file = file.toAbsolutePath().normalize();
        String user = System.getProperty("user.name");
        Path drifted = perfDataFolder(settingsRoot.toAbsolutePath().normalize());
        if (drifted == null) {
            drifted = perfDataFolder(file);
        }
        if (drifted != null) {
            throw new IllegalStateException("Hohenheim's settings and control database would be read from " + drifted
                + ", the JVM's own performance-data folder (the control database " + file + "). The JVM moves there"
                + " as it starts when the folder it was started in cannot be read by its user (" + user + "), and a"
                + " database there is lost at the next restart. Nothing was opened. Give the folder the service starts"
                + " in (the unit's WorkingDirectory, the install prefix) to " + user + " (chown " + user + ":" + user
                + " <folder>, chmod 0711 <folder>), then start it again.");
        }
        Path folder = file.getParent();
        String reason = null;
        if (folder == null || !Files.isDirectory(folder)) {
            reason = "its folder " + folder + " does not exist";
        } else if (!Files.isWritable(folder)) {
            reason = "its folder " + folder + " is owned by " + ownerOf(folder) + " and " + user + " cannot write"
                + " there";
        } else if (Files.exists(file) && !Files.isWritable(file)) {
            reason = "the file is owned by " + ownerOf(file) + " and " + user + " cannot write it";
        }
        if (reason != null) {
            throw new IllegalStateException("Hohenheim cannot write its control database " + file + ": " + reason
                + ". Nothing was opened. Make that folder and the file " + user + "'s (chown " + user + ":" + user
                + "), or point database.url in settings/local.dry at a file " + user + " can write, then start it"
                + " again.");
        }
    }

    /**
     * The file of a SQLite file url (a {@code file:} URI's path too), its query left out, relative as written.
     *
     * @return null for any other engine or an in-memory database
     */
    public static @Nullable Path sqliteFile(@NonNull String url) {
        String prefix = "jdbc:sqlite:";
        if (!url.startsWith(prefix)) {
            return null;
        }
        String path = url.substring(prefix.length());
        String query = "";
        int mark = path.indexOf('?');
        if (mark >= 0) {
            query = path.substring(mark + 1);
            path = path.substring(0, mark);
        }
        if (path.startsWith("file:")) {
            if (("&" + query).contains("&mode=memory")) {
                return null;
            }
            path = path.substring("file:".length());
            if (path.startsWith("//")) {
                int slash = path.indexOf('/', 2);
                path = slash < 0 ? "" : path.substring(slash);
            }
        }
        if (path.isBlank() || path.startsWith(":")) {
            return null;
        }
        return Path.of(path);
    }

    /** @return the performance-data folder directly in {@link #PERF_DATA_PARENT} that {@code path} is or lies in */
    private static @Nullable Path perfDataFolder(@NonNull Path path) {
        for (Path at = path; at != null; at = at.getParent()) {
            Path name = at.getFileName();
            if (name != null && name.toString().startsWith(PERF_DATA_FOLDER) && PERF_DATA_PARENT.equals(at.getParent())) {
                return at;
            }
        }
        return null;
    }

    /** @return the owner of {@code path}, or "an owner that cannot be read" */
    private static @NonNull String ownerOf(@NonNull Path path) {
        try {
            return Files.getOwner(path).getName();
        } catch (IOException | UnsupportedOperationException unreadable) {
            return "an owner that cannot be read";
        }
    }

    public static SqlDatasource datasource() {
        return datasource;
    }

    /**
     * Closes the opened datasource; idempotent, so an offline command may close it EARLY
     * and the dispatcher's own finally block can still close unconditionally.
     *
     * AIDEV-NOTE: the reference is deliberately kept rather than nulled. Every offline
     * command reaches the database through {@link #datasource()} (ControlPlaneBackups does),
     * and the pre-existing shape after a CLI invocation was exactly "closed, still
     * referenced, process about to exit". Nulling it would turn that into an NPE instead
     * of the driver's own "closed" refusal, which says less.
     */
    public static void closeDatasource() {
        SqlDatasource open = datasource;
        if (open != null) {
            open.close();
        }
    }

    /**
     * One row violating a declared foreign key, as SQLite's {@code foreign_key_check}
     * reports it.
     *
     * @param table  the referencing (child) table
     * @param rowId  the child row's rowid, or null for a WITHOUT ROWID table
     * @param parent the referenced table the row points into
     */
    public record ForeignKeyViolation(@NonNull String table, @Nullable Long rowId, @NonNull String parent) {
    }

    /**
     * Every row of the open control-plane database that violates a declared foreign key.
     *
     * @return the violations in the order SQLite reports them; empty for a clean database
     */
    public static @NonNull List<ForeignKeyViolation> foreignKeyViolations() {
        return foreignKeyViolations(datasource);
    }

    /**
     * {@link #foreignKeyViolations()} over an explicit datasource.
     *
     * AIDEV-NOTE: only SQLite can HOLD a violating row (its enforcement is a connection switch, and the production
     * database ran with it off until 2026-09-22); PostgreSQL checks every declared key on each write and no Hohenheim
     * migration adds one NOT VALID, so there the answer is empty without a read. Any other engine fails closed.
     *
     * @throws IllegalStateException on an engine other than SQLite or PostgreSQL
     */
    public static @NonNull List<ForeignKeyViolation> foreignKeyViolations(@NonNull SqlDatasource source) {
        if (source instanceof PostgresDatasource) {
            return List.of();
        }
        if (!(source instanceof SqliteDatasource)) {
            throw new IllegalStateException("Foreign-key violations can be listed on SQLite and PostgreSQL only, not on "
                + source.getClass().getSimpleName());
        }
        List<ForeignKeyViolation> violations = new ArrayList<>();
        for (Row row : source.rawQuery("PRAGMA foreign_key_check")) {
            Object rowId = row.get("rowid");
            violations.add(new ForeignKeyViolation(String.valueOf(row.get("table")),
                rowId instanceof Number number ? number.longValue() : null,
                String.valueOf(row.get("parent"))));
        }
        return violations;
    }

    /**
     * The per-(table, parent) counts of a violation list, one line each, for a log or an
     * alert.
     */
    public static @NonNull List<String> summarize(@NonNull List<ForeignKeyViolation> violations) {
        Map<String, Integer> counts = new TreeMap<>();
        for (ForeignKeyViolation violation : violations) {
            counts.merge(violation.table() + " -> " + violation.parent(), 1, Integer::sum);
        }
        List<String> lines = new ArrayList<>();
        counts.forEach((pair, count) -> lines.add(pair + ": " + orphanedRows(count)));
        return lines;
    }

    /** @return "1 orphaned row", "5 orphaned rows": the technical detail line counts in a real plural */
    public static @NonNull String orphanedRows(long count) {
        return count == 1 ? "1 orphaned row" : count + " orphaned rows";
    }

    /**
     * Log every foreign-key violation at boot, loudly: an orphaned row makes the next write
     * that touches its table fail now that enforcement is on.
     */
    private static void reportForeignKeyViolations() {
        List<ForeignKeyViolation> violations;
        try {
            violations = foreignKeyViolations();
        } catch (RuntimeException unreadable) {
            Blast.log("DATABASE INTEGRITY: foreign_key_check could not run -", unreadable.getMessage());
            return;
        }
        if (violations.isEmpty()) {
            return;
        }
        Blast.log("DATABASE INTEGRITY:", orphanedRows(violations.size()), "violate a declared foreign key;"
            + " writes touching them will fail. Inspect with --foreign-key-orphans <database-file>:", summarize(violations));
    }

    /**
     * Refuses any engine but SQLite and PostgreSQL before a datasource exists, naming the url only in its log form.
     *
     * @throws IllegalStateException when the resolved engine is neither
     */
    // AIDEV-NOTE: this guard used to refuse everything but SQLite, because RouteClaims' overlap refusal rode SQLite's
    // single-writer transaction serialization (overlapping, not equal, route claims spell different keys, so no
    // unique index can refuse them). The claim space is now serialized by a zenit lease held until the claiming
    // transaction ends (RouteClaims.serializeClaims), which holds with concurrent writers too, and the migration
    // chain applies on PostgreSQL (zenit's CreationOrder), so PostgreSQL is a supported engine; both are what the
    // suites prove. Every other engine stays refused until a suite proves it: fail closed, never a config flag.
    private static void requireProvenEngine(DatabaseEngine engine, DatasourceFactory.@NonNull Resolution resolved) {
        if (engine == DatabaseEngine.SQLITE || engine == DatabaseEngine.POSTGRES) {
            return;
        }
        throw new IllegalStateException(
            "Hohenheim's own database must be SQLite or PostgreSQL, but database.url resolved to "
            + engine + " (" + resolved.loggableUrl() + "). Only those two engines are proven to keep the control"
            + " plane's guarantees, the route-claim registry's overlap refusal among them."
            + " Point database.url at a jdbc:sqlite: file or a jdbc:postgresql: database instead.");
    }
}
