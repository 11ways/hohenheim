package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.migration.Migration;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * Base for this module's migrations: ONE declared version stream, so out-of-order
 * drift detection can never fragment from package placement.
 *
 * AIDEV-NOTE: zenit chains every stream in version order (a115be18), so a migration declares
 * only its cross-stream edges, never its predecessor. The stream starts with ONE baseline, M001_HohenheimBaseline,
 * which squashed 001..019 on 2026-10-21 and is published (kuifje, robbedoes). The last published version is
 * M035_BackupPlaces (the coordinator's word of 2027-01-01: all seven live servers run origin a707aa8e7, which
 * carries it, since 21:38; pinned with the digest Robbedoes' ledger records, read that day), after
 * M034_KeptServers (applied by the live servers on 2026-12-31; pinned with the digest Robbedoes' ledger records), after
 * M033_SystemUpdates and
 * M032_BansOverEverything (the live servers take it on 2026-12-29 with origin b1b2c6c61, the coordinator's word;
 * pinned with the digest that commit's snapshot names), after
 * M031_UploadRefusals (applied by the six live servers on 2026-12-25 with origin cd7698031; pinned with the digest the
 * deployed jar prints and Merlina's ledger records, read that day), after
 * M030_VpnReaches (applied by the six live servers and Gobelijn on 2026-12-22 with origin 46667772; pinned with the
 * digest the deployed jar prints and Merlina's ledger records, read 2026-12-23), after
 * M029_UnansweredServers (applied on servers on 2026-12-22, the coordinator's word; pinned with the digest its origin
 * commit's snapshot names), after
 * M028_KnownAddresses (applied by the six live servers and daystrom on 2026-12-22, the orchestrator's word; pinned with
 * the digest its origin code computes and Daystrom's ledger records, read that day), after
 * M027_SpeedMeasurements (applied by the six live servers, which run origin 7d0fc997 since 2026-12-22 02:26, the
 * orchestrator's word; pinned with the digest that commit's snapshot names), after
 * M026_GuestAndNetworkNames (applied by the eight installs, which run origin d57919242, and the test pair, which runs
 * a83149676, both holding it unchanged; pinned with the digest Daystrom's ledger records for 2026_12_09_000001, read
 * 2026-12-15), after M025_SandboxesAndComputers (applied on all live servers on 2026-12-08; pinned with the digest the
 * deployed jar of origin 930161f5d prints with --migration-checksums, read 2026-12-08), after
 * M024_RemoteFoldersAndRoutedLans (origin 7ac7f702f, which carries it, runs on all seven live servers and Kumulus since
 * 2026-12-07; pinned with the digest that commit's snapshot names, and Daystrom's ledger records, read 2026-12-08),
 * after M023_KeptDatabases (the deploy coordinator's word of 2026-12-07: origin a7f44daa8, which carries it, runs on all
 * seven live servers since 2026-12-06; pinned with the digest that commit's pin names, and Daystrom's ledger records),
 * after
 * M022_GuestRestoreJournal (the migration session's report of 2026-12-04 14:18: origin a86ea6070, which carries it,
 * runs on feeny, merlina, kuifje and robbedoes since 13:47; pinned with the digest that pushed jar computes), after
 * M021_AppMoves (the migration session's word of 2026-12-04 10:24: it installs origin 1b57ff542, which carries it, on
 * merlina, feeny, kuifje and robbedoes; pinned with the digest that pushed jar computes), after
 * M020_FirstAreaOfEveryServer (the migration session's report of 2026-12-04: origin 86818211, which carries it, runs
 * on merlina, feeny, kuifje and robbedoes; pinned with the digest the pushed jar of origin 058e48bd1 computes), after
 * M019_SharedSnapshots (applied by every install of origin efb253d11: feeny, robbedoes and kuifje, and merlina's
 * fresh install of 2026-12-03; pinned with the digest its unchanged code computes), after
 * M018_StorageAreas (the coordinator's word of 2026-12-03: applied on daystrom at 04:17; pinned with the digest its
 * origin code computes), after
 * M017_AppLinks (the coordinator's word of 2026-12-02: the live servers apply it that night with an urgent fix from
 * origin's head; pinned with the digest its origin code computes), after
 * M016_SpamServiceAtAnAddress (the coordinator's word of 2026-12-02: M010 to M016 are published and untouchable), after
 * M015_FolderFirstFill (the coordinator's word of 2026-12-02: applied on daystrom that morning; pinned with the digest
 * its unchanged code computes), after M014_ContainerVolumesOnHostFolders (the coordinator's word of 2026-12-02: applied
 * on daystrom on 2026-12-01; pinned with the digest its unchanged code computes), after M013_KeptRowsRetakenWithBases
 * (its owner's word of 2026-12-01: applied on its servers since 2026-11-30 and live from origin 4ea9c85bf), after
 * M012_ProjectDatabaseSwitch (the coordinator's word of 2026-11-30: M010, M011 and M012 are published; pinned at that
 * day's join), after M011_SharedRowsRetakenWithoutSecrets, which two test servers applied with
 * M010_GamePagesAndProjects on 2026-11-29 (M009_StorageChoices, Jelle's approval of 2026-11-28, starfleet applied on
 * 2026-11-28 12:52); robbedoes and kuifje still hold M001 to M008 and apply the rest at their next deploy.
 * No migration is open: the next schema change starts M036, which stays open until a live deploy publishes it.
 * MigrationIntegrityTest pins the list and that a migration at or below MigrationIntegrityTest.DEPLOYED_THROUGH is
 * never edited: a deploy that applies a new open migration raises PUBLISHED and pins it in the same commit, or the
 * open migration stays editable while installs already recorded it.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public abstract class HohenheimMigration extends Migration {

    /** The version-stream token every migration of this module declares. */
    @NonNull
    public static final String STREAM = "be.elevenways.hohenheim";

    /** The version a Hohenheim host recorded last (M035, on the live servers since 2027-01-01). */
    @NonNull
    public static final String PUBLISHED = "2026_12_31_000001";

    protected HohenheimMigration(@NonNull String version, @NonNull String name) {
        super(version, name);
    }

    protected HohenheimMigration(@NonNull String version, @NonNull String name, boolean requiresTransaction) {
        super(version, name, requiresTransaction);
    }

    @Override
    @NonNull
    public final String getVersionStream() {
        return STREAM;
    }

    @Override
    @NonNull
    public final String getPublishedVersion() {
        return PUBLISHED;
    }
}
