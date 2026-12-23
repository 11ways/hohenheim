package be.elevenways.hohenheim.test.migration;

import be.elevenways.hohenheim.migration.HohenheimMigration;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.server.migration.M001_AuthBaseline;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.migration.M001_ZenitBaseline;
import be.elevenways.zenit.common.orm.migration.M002_ZenitPostSquash;
import be.elevenways.zenit.common.orm.migration.Migration;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import be.elevenways.zenit.common.orm.migration.MigrationDirection;
import be.elevenways.zenit.common.orm.migration.MigrationKey;
import be.elevenways.zenit.common.orm.migration.MigrationState;
import be.elevenways.zenit.common.orm.migration.operation.MigrationOperation;
import be.elevenways.zenit.server.orm.SqliteDatasource;
import be.elevenways.zenit.server.orm.migration.MigrationChecksum;
import be.elevenways.zenit.server.orm.migration.MigrationRunner;
import be.elevenways.zenit.server.security.SecureTokens;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.test.support.TestSqliteFiles;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Builds the database an install that applied Hohenheim's migrations only up to one version is in.
 *
 * AIDEV-NOTE: an older install is built by migrating the DISCOVERED set whole, then rolling the Hohenheim migrations
 * above the version back through their own down() (a rollback removes its ledger row): the history a real install
 * that never applied them holds. Running a partial set instead is refused by core once a
 * migration above the cut is the stream's published version (a chain must hold its published migration), and
 * deleting a MIDDLE applied row produces a history no real install can have (a migration pending behind applied ones
 * of its own stream), which the strict integrity check rightly refuses as out of order. Other streams (zenit core,
 * the modules) stay whole: they number independently and are not what an upgrade of this app's jar moves.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class InstallsAt {

    private InstallsAt() {
    }

    /**
     * Migrate a new SQLite file at the path as far as an install that applied Hohenheim's stream
     * up to, but not including, {@code version}, closing the datasource afterwards.
     *
     * @throws IllegalStateException when that partial migration does not succeed
     */
    public static void migrateBelow(@NonNull Path file, @NonNull String version) {
        migrate(file, own -> own.compareTo(version) < 0);
    }

    /**
     * Migrate a new SQLite file at the path as far as an install that applied Hohenheim's stream
     * up to and including {@code version}, closing the datasource afterwards.
     *
     * @throws IllegalStateException when that partial migration does not succeed
     */
    public static void migrateThrough(@NonNull Path file, @NonNull String version) {
        migrate(file, own -> own.compareTo(version) <= 0);
    }

    private static void migrate(@NonNull Path file, @NonNull Predicate<String> keepsOwnVersion) {
        SqliteDatasource datasource = new SqliteDatasource(TestSqliteFiles.url(file));
        try {
            new MigrationRunner(datasource).migrate().requireSuccess();
            List<MigrationKey> above = hohenheimMigrations(datasource.getDatasourceIdentifier()).stream()
                .filter(migration -> !keepsOwnVersion.test(migration.getVersion())).map(MigrationKey::of).toList();
            if (!above.isEmpty()) {
                new MigrationRunner(datasource).rollback(above).requireSuccess();
            }
        } finally {
            datasource.close();
        }
    }

    /**
     * Migrate a new SQLite file at the path as an install that ran an EARLIER body of the open migration
     * {@code open}, closing the datasource afterwards.
     *
     * AIDEV-NOTE: an open migration grows block by block at its end, so an earlier body is a prefix of today's
     * operations: the stream is migrated below {@code open}, the prefix up to and including the first operation
     * {@code lastKept} matches is applied as the executor applies a migration's (MigrationBuilder.applyTo's
     * posture), and its ledger row carries the checksum that install recorded. The prefix's own digest must BE that
     * checksum (the digest of its canonical text, MigrationChecksum's form for a body without a function default),
     * so the database is exactly the one the earlier body left, never an approximation. An operation of that prefix
     * edited since (a column widened, which the open migration's reconcile applies) is put back as it shipped by
     * {@code shipped}, which answers every other operation unchanged.
     *
     * @param shipped          an operation of today's prefix as the earlier body had it
     * @param recordedChecksum the checksum the earlier body's installs recorded, as its build's pin names it
     * @throws IllegalStateException when the prefix is not that body
     */
    public static void migrateWithEarlierBody(@NonNull Path file, @NonNull Migration open,
                                              @NonNull Predicate<MigrationOperation> lastKept,
                                              @NonNull UnaryOperator<MigrationOperation> shipped,
                                              @NonNull String recordedChecksum) {
        MigrationBuilder body = new MigrationBuilder();
        open.up(body);
        List<MigrationOperation> kept = new ArrayList<>();
        for (MigrationOperation operation : body.getOperations()) {
            kept.add(shipped.apply(operation));
            if (lastKept.test(operation)) {
                break;
            }
        }
        String digest = SecureTokens.sha256Hex(MigrationChecksum.canonicalText(kept));
        if (!digest.equals(recordedChecksum)) {
            throw new IllegalStateException("The first " + kept.size() + " operations of " + MigrationKey.of(open)
                + " digest to " + digest + ", not to the earlier body's " + recordedChecksum);
        }
        migrateBelow(file, open.getVersion());
        SqliteDatasource datasource = new SqliteDatasource(TestSqliteFiles.url(file));
        try {
            Instant start = Now.instant();
            datasource.withMigrationExecution(kept, () -> datasource.applyMigrationOperations(kept));
            datasource.recordMigration(MigrationKey.of(open), open.getName(), MigrationDirection.UP, start,
                Now.instant(), recordedChecksum, MigrationState.APPLIED);
        } finally {
            datasource.close();
        }
    }

    /**
     * @return this app's discovered migrations, oldest first (the stream's versions are zero-padded,
     *         so text order is version order)
     */
    public static @NonNull List<Migration> hohenheimMigrations(@NonNull String datasourceIdentifier) {
        List<Migration> own = new ArrayList<>();
        for (Supplier<Migration> supplier : MigrationRunner.discoverMigrations(datasourceIdentifier)) {
            Migration migration = supplier.get();
            if (isHohenheim(migration)) {
                own.add(migration);
            }
        }
        own.sort(Comparator.comparing(Migration::getVersion));
        return own;
    }

    /**
     * This app's own chain with only the migrations of core and zenit-auth its members depend on beside it, for a
     * database that holds no other module's tables.
     */
    static @NonNull List<Supplier<Migration>> ownChain() {
        List<Supplier<Migration>> chain = new ArrayList<>(List.of(M001_ZenitBaseline::new, M002_ZenitPostSquash::new,
            M001_AuthBaseline::new));
        for (Supplier<Migration> supplier : MigrationRunner.discoverMigrations("default")) {
            if (isHohenheim(supplier.get())) {
                chain.add(supplier);
            }
        }
        return chain;
    }

    /** @return the keys of this app's migrations from {@code oldest} on, what a rollback to before it names */
    static @NonNull List<MigrationKey> ownKeysFrom(@NonNull Migration oldest) {
        return hohenheimMigrations("default").stream()
            .filter(migration -> migration.getVersion().compareTo(oldest.getVersion()) >= 0)
            .map(MigrationKey::of).toList();
    }

    /**
     * Upgrade the datasource under the strict integrity posture the hosts run, then roll back every Hohenheim
     * migration after {@code version}, so the caller reads the schema that version leaves whatever came after it.
     *
     * @return how many migrations the upgrade applied, and how many of those were the version's successors
     */
    public static @NonNull Upgrade upgradeTo(@NonNull SqlDatasource datasource, @NonNull String version) {
        List<MigrationKey> later = hohenheimMigrations(datasource.getDatasourceIdentifier()).stream()
            .filter(migration -> migration.getVersion().compareTo(version) > 0).map(MigrationKey::of).toList();
        int[] applied = new int[1];
        withIntegrityMode("fail", () -> applied[0] = new MigrationRunner(datasource).migrate().requireSuccess()
            .getAppliedCount());
        if (!later.isEmpty()) {
            new MigrationRunner(datasource).rollback(later).requireSuccess();
        }
        return new Upgrade(applied[0], later.size());
    }

    /**
     * @param applied how many migrations the upgrade applied
     * @param later   how many of them came after the version it was asked for, rolled back since
     */
    public record Upgrade(int applied, int later) {
    }

    /** Run a body under a temporary {@code database.migration_integrity} mode, restoring the previous one. */
    public static void withIntegrityMode(@NonNull String mode, @NonNull Runnable body) {
        String previous = ServerSettings.VALUES.getValue(ServerSettings.Database.MIGRATION_INTEGRITY);
        ServerSettings.VALUES.setValue(ServerSettings.Database.MIGRATION_INTEGRITY, mode);
        try {
            body.run();
        } finally {
            ServerSettings.VALUES.setValue(ServerSettings.Database.MIGRATION_INTEGRITY, previous);
        }
    }

    private static boolean isHohenheim(@NonNull Migration migration) {
        return HohenheimMigration.STREAM.equals(migration.getVersionStream());
    }
}
