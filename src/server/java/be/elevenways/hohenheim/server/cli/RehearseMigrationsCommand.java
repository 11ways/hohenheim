package be.elevenways.hohenheim.server.cli;

import be.elevenways.hohenheim.server.HohenheimDatabase;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.migration.MigrationRunnerResult;
import be.elevenways.zenit.server.cli.OfflineCommand;
import be.elevenways.zenit.server.cli.OfflineCommandContext;
import be.elevenways.zenit.server.cli.OfflineCommandException;
import be.elevenways.zenit.server.orm.DatabaseEngine;
import be.elevenways.zenit.server.orm.DatasourceFactory;
import be.elevenways.zenit.server.orm.SchemaDriftChecker;
import be.elevenways.zenit.server.orm.migration.MigrationRunner;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;

/**
 * Deploy rehearsal: run the pending migrations against a COPY of the database, so an operator can prove a new jar's
 * migration chain before touching the real one. On SQLite the copy is a byte copy of the file the operator names; on
 * any other engine it is an EMPTY scratch database the operator names by its JDBC url, which the live database is
 * copied into (a fresh recovery archive restored into it, {@link ControlPlaneBackups#copyInto}).
 *
 * AIDEV-NOTE: exists because the hand-rolled rehearsal was proven false on 2026-09-01. The
 * installer then seeded an ABSOLUTE {@code database.path} (a fresh install now writes zenit's equally absolute
 * {@code database.url}), so "copy the tree to a scratch
 * directory and run {@code --run-migrations} from there" read the copied settings and then
 * migrated the LIVE file anyway -- the rehearsal reported "1 applied" while the real swap
 * reported "0 applied", which is exactly backwards. This lane takes the copy EXPLICITLY,
 * opens its own unregistered datasource on it, and REFUSES a target that resolves to the
 * configured live database (a file by identity, symlinks included; a server database by its url, and by holding
 * tables at all), so pointing it at production is an error message, never a silent live migration.
 *
 * AIDEV-NOTE: it needs the SETTINGS, never the host's datasource ({@link Needs#SETTINGS}): the settings name the live
 * database it refuses (zenit's {@code database.url}, else hohenheim's deprecated {@code database.path}) and carry what
 * a migration's data step may read (the encryption keyring), but opening the configured datasource opened the LIVE
 * database during every deploy's rehearsal (seen on starfleet, 2026-10-14) although only the copy is migrated. On a
 * server engine the copy is made here, so the live database is opened for one read, its snapshot, and closed.
 *
 * @author Jelle De Loecker
 * @since 0.7.0
 */
public final class RehearseMigrationsCommand implements OfflineCommand {

    public static final String FLAG = "--rehearse-migrations";

    @Override
    public @NonNull String flag() {
        return FLAG;
    }

    @Override
    public @NonNull Needs needs() {
        return Needs.SETTINGS;
    }

    @Override
    public @NonNull String describe() {
        return "<db-copy|empty-db-url>  run the pending migrations against a byte copy of the SQLite database, or"
            + " against an empty scratch database the live one is copied into; refuses the live database, never"
            + " registers the copy as a datasource";
    }

    @Override
    public void run(@NonNull OfflineCommandContext context) {
        String pointer = context.require(FLAG);
        DatasourceFactory.Resolution live = HohenheimDatabase.resolution();
        String copy;
        SqlDatasource rehearsal;
        if (DatabaseEngine.forUrl(live.url()) == DatabaseEngine.SQLITE) {
            Path file = pathOf(pointer);
            if (!Files.isRegularFile(file)) {
                throw new OfflineCommandException("Not a database file: " + file
                    + " -- make a byte copy first (sqlite3 <live> \".backup <copy>\").");
            }
            refuseTheLiveFile(file);
            copy = file.toString();
            String url = "jdbc:sqlite:" + file;
            rehearsal = DatasourceFactory.create(DatabaseEngine.resolve("sqlite", url), url, null, null);
        } else {
            copy = "the scratch database";
            rehearsal = copyOfLive(pointer, live);
        }
        try {
            MigrationRunnerResult result = new MigrationRunner(rehearsal).migrate();
            if (!result.isSuccess()) {
                result.getResults().forEach(r -> context.print("migration " + r.getVersion()
                    + (r.isSuccess() ? " OK" : " FAILED: " + r.getError())));
                throw new OfflineCommandException(
                    "Rehearsal FAILED against " + copy + "; the live database was not touched.");
            }
            // A copy the migrations leave without what this build's models declare fails at the first write after the
            // swap: an edited migration whose new column a re-recorded ledger never ran, say. Refused here instead.
            List<String> drift = SchemaDriftChecker.findDrift(rehearsal);
            if (!drift.isEmpty()) {
                drift.forEach(finding -> context.print("drift: " + finding));
                throw new OfflineCommandException("Rehearsal FAILED against " + copy + ": the migrated copy lacks "
                    + drift.size() + " table(s) or column(s) this build declares; the live database was not touched.");
            }
            context.print("Rehearsal complete: " + result.getAppliedCount()
                + " applied against " + copy + ", no schema drift; the live database was not touched.");
        } finally {
            rehearsal.close();
        }
    }

    /**
     * The live server database copied into the empty scratch database {@code pointer} names, with the live one's
     * credentials.
     *
     * @throws OfflineCommandException when the pointer is no JDBC url, names the live database, or names one that is
     *         not empty or not of the live engine; the live database is never written
     */
    private static @NonNull SqlDatasource copyOfLive(@NonNull String pointer,
                                                     DatasourceFactory.@NonNull Resolution live) {
        if (!pointer.startsWith("jdbc:")) {
            throw new OfflineCommandException("On " + DatabaseEngine.forUrl(live.url()) + " name an EMPTY scratch"
                + " database by its JDBC url (" + FLAG + " jdbc:postgresql://<host>/<scratch>); the live database is"
                + " copied into it.");
        }
        if (withoutQuery(pointer).equalsIgnoreCase(withoutQuery(live.url()))) {
            throw new OfflineCommandException("Refusing to rehearse against the LIVE database; name an empty scratch"
                + " database instead.");
        }
        SqlDatasource scratch = DatasourceFactory.create(pointer, live.username(), live.password());
        SqlDatasource source = live.create();
        try {
            ControlPlaneBackups.copyInto(source, scratch);
            return scratch;
        } catch (IOException | IllegalStateException refused) {
            scratch.close();
            throw new OfflineCommandException("The live database could not be copied into the scratch database: "
                + refused.getMessage() + " -- the live database was not touched.");
        } finally {
            source.close();
        }
    }

    /** @return the url without its query, where a JDBC url carries options that name no other database */
    private static @NonNull String withoutQuery(@NonNull String url) {
        int query = url.indexOf('?');
        return query < 0 ? url : url.substring(0, query);
    }

    /**
     * @throws OfflineCommandException when the copy IS the configured live file
     */
    private static void refuseTheLiveFile(@NonNull Path copy) {
        Path live = ControlPlaneBackups.databaseFile();
        try {
            if (Files.exists(live) && Files.isSameFile(copy, live)) {
                throw new OfflineCommandException("Refusing to rehearse against the LIVE"
                    + " database (" + live.toRealPath() + "); pass a byte copy instead.");
            }
        } catch (IOException unreadable) {
            throw new OfflineCommandException("Could not compare " + copy
                + " against the configured database file: " + unreadable.getMessage());
        }
    }

    private static @NonNull Path pathOf(@NonNull String pointer) {
        try {
            return Path.of(pointer);
        } catch (InvalidPathException notAPath) {
            throw new OfflineCommandException("Not a filesystem path: " + pointer);
        }
    }
}
