package be.elevenways.hohenheim.test.instance;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import java.util.function.Supplier;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.zenit.server.storage.StorageKinds;
import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.ai.server.mcp.host.McpToolSurface;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.instance.InstanceSnapshots;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.hohenheim.test.RunWaits;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.GuestStoragePool;
import be.elevenways.hohenheim.instance.InstanceBackupOperations;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.*;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.backup.AreaStorages;
import be.elevenways.hohenheim.server.backup.BackupArchive;
import be.elevenways.hohenheim.server.backup.BackupCipher;
import be.elevenways.hohenheim.server.backup.BackupKeys;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.hohenheim.server.backup.UploadLedger;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.host.JoinedVolumeKind;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.server.instance.AreaData;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.zenit.common.task.record.StepFailurePolicy;
import be.elevenways.hohenheim.host.VolumeBackendRegistry;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.hohenheim.server.host.pool.SingleDrivePoolType;
import be.elevenways.zenit.server.http.RateLimitMiddleware;
import be.elevenways.zenit.server.storage.LocalFolderStorageKind;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstancePlacement;
import be.elevenways.hohenheim.server.instance.InstanceQuota;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.hohenheim.instance.GuestMacAddress;
import be.elevenways.hohenheim.instance.VariableKind;
import be.elevenways.hohenheim.server.instance.InstanceCopies;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.SystemVariables;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.LandingSupport;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.hohenheim.server.util.UtcStamp;
import be.elevenways.zenit.server.task.record.RecordSchedules;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.protoblast.testsupport.text.InOrder;
import be.elevenways.zenit.auth.model.GrantModel;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.cms.test.support.PanelResourceCalls;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.auth.server.GrantService;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Accountability;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.test.support.HistoryTestSupport;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.common.orm.history.RecordHistories;
import be.elevenways.zenit.delivery.server.DeliveryModel;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.operation.OperationRunOperations;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static be.elevenways.hohenheim.test.MicrocopyText.say;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.fail;

/**
 * The backup lane's honesty budget, daemon-free: the first hermetic coverage of
 * {@code InstanceBackups} at all -- the snapshot lanes had {@code
 * InstanceSnapshotRetentionTest} and the defect it exists to catch (two captures in one
 * second sharing one payload name) sat unfixed in the backup lane precisely because no
 * test could catch it there.
 *
 * What this class CANNOT prove: nothing here crosses a network or touches a real
 * daemon, so ssh-target semantics, real transfer interruption and true thread-level
 * interleaving of two captures stay with the live suites; the "same second" here is two
 * sequential captures inside one wall-clock second, not two racing threads.
 *
 * AIDEV-NOTE: this class was @Tag("slow") until 2026-08-13 for ONE of its eight
 * journeys -- the retention-over-an-undeletable-artifact case, which needs a filesystem
 * that can refuse a delete and therefore a non-root process, a {@code LiveLane} need.
 * The slow tag is a CLASS property, so that one gate was keeping seven hermetic journeys
 * out of the default lane. It now lives in
 * {@link InstanceBackupRetentionRefusalTest}; both classes install the SAME
 * {@link BackupLaneFixture}. Anything added here that needs a live capability belongs
 * there instead -- moving the tag back would cost the default lane the other seven again.
 */
class InstanceBackupsTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final long GIB = 1024L * 1024 * 1024;

    private static SqlDatasource datasource;
    private static int hostId;
    private static Path targetRoot;
    private static int targetId;
    private static StorageAdapter target;

    @BeforeAll
    static void setUp() throws Exception {
        BackupLaneFixture fixture = BackupLaneFixture.install(APP.database());
        datasource = fixture.datasource;
        hostId = fixture.hostId;
        targetRoot = fixture.targetRoot;
        targetId = fixture.targetId;
        target = fixture.target;
    }

    @AfterAll
    static void tearDown() {
        BackupLaneFixture.uninstall();
    }

    /** The restore journeys share the test operator's deploy bucket. */
    @BeforeEach
    void freshDeployBudget() {
        RateLimitMiddleware.limiter().clear();
    }

    /**
     * THE defect the snapshot lanes fixed and this lane did not: two backups of one
     * instance started inside the same wall-clock second must not share a remote key,
     * because retention deleting the older ROW would then remove the artifact the
     * SURVIVING row still points at -- a prune that reports success while destroying a
     * live backup.
     */
    @Test
    void twoBackupsInOneSecondNeverShareARemoteKeyAndRetentionNeverEatsTheSurvivor() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            InstanceBackups backups = new InstanceBackups();
            int instanceId = instanceRecord("backup-same-second", hostId);
            service.deploy(instanceId);

            // 1. TWO captures inside one second (retention off so nothing prunes yet).
            //    The stamp resolves to the second, so aligning both inside one is what
            //    reproduces the collision; a pair that straddles a boundary is retried.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 0);
            int older = 0;
            int newer = 0;
            boolean aligned = false;
            for (int attempt = 0; attempt < 5 && !aligned; attempt++) {
                long before = Now.instant().getEpochSecond();
                older = backups.backupNow(instanceId, targetId, target);
                newer = backups.backupNow(instanceId, targetId, target);
                aligned = Now.instant().getEpochSecond() == before;
                if (!aligned) {
                    backups.delete(older);
                    backups.delete(newer);
                }
            }
            if (!aligned) {
                fail("step 1: could not land two captures inside one second in 5 attempts;"
                    + " the collision window cannot be exercised on this machine");
            }

            String olderKey = remoteKeyOf(older);
            String newerKey = remoteKeyOf(newer);
            assertThat(newerKey)
                .as("step 1: two same-second captures of one instance must carry DISTINCT"
                    + " remote keys; a shared key makes the second upload silently"
                    + " overwrite the first artifact")
                .isNotEqualTo(olderKey);

            // 2. Retention of 1: the older row goes, the newer row STAYS -- and keeps a
            //    restorable artifact. Before the fix the shared key meant this delete
            //    removed the survivor's only payload while its row still read COMPLETE
            //    with a sha256.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 1);
            backups.pruneForRetention(instanceId);
            assertThat(Models.get(InstanceBackupModel.class).findById(older))
                .as("step 2: the older backup fell outside the window and its row is gone")
                .isNull();
            Row survivor = Models.get(InstanceBackupModel.class).findById(newer);
            assertThat(survivor)
                .as("step 2: the newer backup is inside the window and must survive")
                .isNotNull();
            assertThat((String) survivor.get(InstanceBackupModel.STATUS))
                .as("step 2: and it is COMPLETE").isEqualTo(InstanceBackupModel.STATUS_COMPLETE);
            try {
                assertThat(BackupStorages.exists(target, newerKey))
                    .as("step 2: THE POINT -- the surviving row's artifact is still on the"
                        + " target after the prune; a COMPLETE row whose payload the prune"
                        + " destroyed is a backup that cannot be restored")
                    .isTrue();
                assertThat(BackupStorages.storedSha256(target, newerKey))
                    .as("step 2: and it is byte-identical to what the row recorded")
                    .isEqualTo(survivor.get(InstanceBackupModel.SHA256));
            } catch (IOException unreadable) {
                fail("step 2: the surviving backup's artifact cannot be read: "
                    + unreadable.getMessage());
            }

            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 7);
            service.destroy(instanceId);
        });
    }

    /**
     * The capability gate must fire BEFORE the backup target resolves: a view-only
     * tenant asking for a backup gets the instance tier's uniform refusal, never a
     * violation naming the instance's backup-target configuration -- the
     * capability-oracle rule {@code HohenheimAccess.requireOperationCapability}
     * documents.
     */
    @Test
    void aViewOnlyTenantGetsTheUniformRefusalNotTheTargetConfiguration() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            InstanceBackups backups = new InstanceBackups();
            int instanceId = instanceRecord("backup-gate-order", hostId);
            // 0. Before its first deploy there is nothing to back up: refused in words an owner reads, never "the
            //    daemon", naming the deploy, and to a tool's caller the tool that does it (R7's R1).
            Violation absent = ((Violations) catchThrowable(() -> backups.backupNow(instanceId, targetId, target)))
                .all().getFirst();
            assertThat(absent.message().key()).as("step 0: refused by name").isEqualTo("instance_workload_absent");
            assertThat(say(absent.message())).as("step 0: THE ASSERTION, in an owner's words")
                .isEqualTo("backup-gate-order is not deployed, so there is nothing of it to back up or restore yet;"
                    + " deploy it first");
            assertThat(say(McpToolSurface.forTool(absent.message()))).as("step 0: and to a tool's caller, the tool")
                .endsWith("deploy it first with deploy");
            service.deploy(instanceId);
            // A MISCONFIGURED target (no directory): resolving it throws a violation that
            // NAMES the target and its configuration problem, which is operator information.
            // (A dangling pointer used to stand in here; backup_target_id is an enforced
            // foreign key now, so the reachable broken target is a real, unusable one.)
            Row broken = Models.get(BackupTargetModel.class).createEmptyRow();
            broken.set(BackupTargetModel.NAME, "backup-gate-misconfigured");
            broken.set(BackupTargetModel.KIND, "hohenheim:filesystem");
            broken.set(BackupTargetModel.SETTINGS, Map.of());
            Models.get(BackupTargetModel.class).save(broken);
            Models.get(InstanceModel.class).find()
                .where(InstanceModel.ID.eq(instanceId))
                .assign(InstanceModel.BACKUP_TARGET_ID, broken.get(BackupTargetModel.ID))
                .updateAll();
            UUID viewerId = ApiSupport.user("viewer@backup-gate.test", "Viewer");
            RecordGrants.grant(GrantSubjectType.USER, viewerId, InstanceModel.MODEL_ID, instanceId,
                HohenheimCapabilities.VIEW, true);
            UserPrincipal viewer = new UserPrincipal(viewerId, "Viewer");

            // 1. The tenant with only `view` asks for a backup: refused with the SAME
            //    text any unauthorized instance act gets. Before the fix the refusal was
            //    backup_target_missing -- the target's admission state leaked to a
            //    caller who holds no backup authority.
            Throwable[] thrown = new Throwable[1];
            TenantConduits.as(viewer, () ->
                thrown[0] = catchThrowable(() -> backups.backupNow(instanceId)));
            assertThat(violationKeys(thrown[0]))
                .as("step 1: a view-only tenant gets the uniform instance refusal, not a"
                    + " violation naming the backup-target configuration")
                .isEqualTo("instance_not_permitted ");

            // 2. No row was written: the refusal really fired before the lane did
            //    anything, not after a failed attempt.
            assertThat(Models.get(InstanceBackupModel.class).find()
                    .where(InstanceBackupModel.INSTANCE_ID.eq(instanceId)).count())
                .as("step 2: the refused request left no backup row behind")
                .isZero();

            // 3. The OPERATOR (no request in flight) still gets the real named refusal:
            //    hoisting the gate must not swallow the configuration diagnosis for the
            //    caller entitled to it.
            assertThat(violationKeys(catchThrowable(() -> backups.backupNow(instanceId))))
                .as("step 3: the operator's refusal still names the broken target")
                .isEqualTo("backup_target_invalid ");

            // 4. A staging disk without the reserve refuses the backup in words naming the folder and both sizes,
            //    judged before anything stops; one with room bounds each capture by half of what is left past the
            //    reserve when the archive is built there too (the tar, and the archive written encrypted as it goes, no
            //    plain zip beside them), by all of it when the archive is written in place on its storage, never by
            //    backup_max_archive_mb (2026-11-29: a 4.6 GB world failed under its 1 GB default, no cause anywhere).
            Row app = Models.get(InstanceModel.class).findById(instanceId);
            Path staging = Path.of("/srv/staging");
            Throwable noRoom = catchThrowable(() -> InstanceBackups.captureCap(app, staging, GIB, null, true));
            assertThat(violationKeys(noRoom)).as("step 4: refused by name, what is kept on that disk said in it")
                .isEqualTo("instance_backup_no_room ");
            assertThat(((Violations) noRoom).all().getFirst().message().args().asMap())
                .as("step 4: the folder, what is free and the reserve")
                .containsEntry("folder", staging.toAbsolutePath().toString()).containsEntry("free", GIB)
                .containsEntry("needed", 2 * GIB);
            assertThat(InstanceBackups.captureCap(app, staging, 20 * GIB, null, true))
                .as("step 4: room past the reserve, halved").isEqualTo(9 * GIB);
            assertThat(InstanceBackups.captureCap(app, staging, 20 * GIB, null, false))
                .as("step 4: whole when the archive is written in place").isEqualTo(18 * GIB);

            // 4b. Data counted before the stop is judged whole there (2026-11-30: three backups stopped a 4.6 GB world
            //     and wrote up to 3.8 GB before refusing), by what lands on the staging disk at its fullest; the
            //     figures in the words, how much is short among them (R7's R2: the owner subtracted 5.5 from 10.6
            //     himself), and one full stop between them and the kept sentence the refusal carries, never ".;"
            //     (R7's R2). Each row: what is captured into files, what folders are read straight into the archive,
            //     whether the archive is built there, and what it needs (RA1, 2026-12-17: 8.3 GB of folders took 14 GB
            //     there as tars and archive, and Jellyfin's 85 GB could not be backed up).
            InstanceBackups.Counted volumesOnly = new InstanceBackups.Counted(10 * GIB, 0);
            Throwable tooBig = catchThrowable(() -> InstanceBackups.captureCap(app, staging, 20 * GIB, volumesOnly,
                true));
            assertThat(violationKeys(tooBig)).as("step 4b: refused by name, in one refusal")
                .isEqualTo("instance_backup_no_room_for_data ");
            Microcopy tooBigWords = ((Violations) tooBig).all().getFirst().message();
            assertThat(tooBigWords.args().asMap())
                .as("step 4b: what the data is, what the backup needs and what is free")
                .containsEntry("data", 10 * GIB).containsEntry("needed", 22 * GIB).containsEntry("free", 20 * GIB)
                .containsEntry("reserve", 2 * GIB);
            assertThat(say(tooBigWords)).as("step 4b: THE ASSERTION, the shortfall said, one full stop before the kept"
                    + " sentence")
                .contains("20 GB is free there now: 2 GB short.", "(only they can change either). ")
                .doesNotContain(".;", "..");
            assertThat(InstanceBackups.captureCap(app, staging, 20 * GIB, new InstanceBackups.Counted(9 * GIB, 0),
                true)).as("step 4b: data that fits").isEqualTo(9 * GIB);
            for (Object[] row : new Object[][] {
                {"volumes staged, archive beside them", new InstanceBackups.Counted(10 * GIB, 0), true, 22 * GIB},
                {"folders streamed, archive staged once", new InstanceBackups.Counted(0, 10 * GIB), true, 12 * GIB},
                {"both, archive staged", new InstanceBackups.Counted(3 * GIB, 10 * GIB), true, 18 * GIB},
                {"47.7 GB of folders streamed elsewhere: the reserve", new InstanceBackups.Counted(0, 48 * GIB), false,
                    2 * GIB},
                {"folders streamed in place: the reserve", new InstanceBackups.Counted(0, 85 * GIB), false, 2 * GIB},
                {"volumes staged, archive in place", new InstanceBackups.Counted(3 * GIB, 85 * GIB), false,
                    5 * GIB}}) {
                assertThat(InstanceBackups.stagingRoom((InstanceBackups.Counted) row[1], (Boolean) row[2]))
                    .as("step 4b: " + row[0]).isEqualTo((long) row[3]);
            }
            assertThat(InstanceBackups.captureCap(app, staging, 20 * GIB, new InstanceBackups.Counted(0, 10 * GIB),
                true)).as("step 4b: THE ASSERTION, 10 GB of folders fit on 20 GB once they are no tars")
                .isEqualTo(9 * GIB);

            // 4c. A restore reading a pinned archive, at its fullest: R2's 2.8 GB archive of a 4.6 GB world over
            //     4.6 GB of data. (2026-12-18) An app's folders restored in place read a copy of the archive kept
            //     encrypted beside the fresh backup, never its plaintext or a folder's tar: the copy is added, never
            //     doubled; a stored file of this server is read where it lies, no copy at all; the files a container
            //     or machine takes whole are written once the fresh backup emptied staging, so the larger counts.
            long archive = 2_806_694_254L;
            long world = 4_630_000_000L;
            for (Object[] row : new Object[][] {
                {"app folders sent elsewhere, copied", archive, 0L, new InstanceBackups.Counted(0, world), false,
                    archive + 2 * GIB},
                {"app folders kept on that disk, copied", archive, 0L, new InstanceBackups.Counted(0, world), true,
                    archive + world + 2 * GIB},
                {"volumes sent elsewhere", 0L, 0L, new InstanceBackups.Counted(world, 0), false, world + 2 * GIB},
                {"volumes kept on that disk", 0L, 0L, new InstanceBackups.Counted(world, 0), true,
                    2 * world + 2 * GIB},
                {"a machine's 30 GB of files, copied", archive, 30 * GIB, new InstanceBackups.Counted(world, 0), true,
                    archive + 32 * GIB},
                {"a new app's kept files, copied", archive, world, new InstanceBackups.Counted(0, 0), false,
                    archive + world + 2 * GIB}}) {
                assertThat(InstanceBackups.pinnedRestoreRoom((Long) row[1], (Long) row[2],
                        (InstanceBackups.Counted) row[3], (Boolean) row[4]))
                    .as("step 4c: THE ASSERTION, %s", row[0]).isEqualTo((long) row[5]);
            }

            // 4d. The refusal names what this server keeps on that staging disk (the backups and dumps its records
            //     store in a folder there), largest first, each by its code and size, and how to delete them: each by
            //     its code, in words true on a screen and to a tool's caller alike (R10 Q2: a tool's caller was sent
            //     to "the Backups and Database backups lists"). Every one is named, never "and 2 more" (R10 Q2).
            Row beside = Models.get(BackupTargetModel.class).createEmptyRow();
            beside.set(BackupTargetModel.NAME, "backup-kept-beside");
            beside.set(BackupTargetModel.KIND, LocalFolderStorageKind.ID.toString());
            beside.set(BackupTargetModel.SETTINGS, Map.of(LocalFolderStorageKind.FOLDER.getName(),
                targetRoot.toAbsolutePath().toString()));
            Models.get(BackupTargetModel.class).save(beside);
            List<String> keptCodes = new ArrayList<>();
            for (long size : List.of(GIB, 2 * GIB, 3 * GIB, 4 * GIB, 5 * GIB, 6 * GIB)) {
                keptCodes.addFirst(keptBackup(instanceId, beside, size));
            }
            Violations roomless = (Violations) catchThrowable(() -> InstanceBackups.captureCap(app, targetRoot, GIB,
                null, true));
            assertThat(roomless.all()).as("step 4d: one refusal").hasSize(1);
            Violation keptSaid = roomless.all().getFirst();
            String onScreen = say(keptSaid.message());
            InOrder.assertThat(onScreen).as("step 4d: THE ASSERTION, the largest first, by code and size, and how to"
                    + " delete them")
                .contains("Free room there", keptCodes.get(0) + " (6 GB)", keptCodes.get(4) + " (2 GB)",
                    keptCodes.get(5) + " (1 GB)", "delete what is no longer needed, each by its code");
            assertThat(onScreen).as("step 4d: the sixth named, never \"1 more\"").doesNotContain("more");
            assertThat(say(McpToolSurface.forTool(keptSaid.message()))).as("step 4d: THE ASSERTION (R10 Q2), and to a"
                    + " tool's caller in the same words, never a screen's list")
                .contains(keptCodes.get(0) + " (6 GB)").contains("each by its code")
                .doesNotContain("Database backups lists");
            String seventh = keptBackup(instanceId, beside, GIB);
            Violations seventhRefused = (Violations) catchThrowable(() -> InstanceBackups.captureCap(app, targetRoot,
                GIB, null, true));
            assertThat(seventhRefused.all()).as("step 4d: a seventh, still one refusal").hasSize(1);
            String seventhSaid = say(seventhRefused.all().getFirst().message());
            assertThat(seventhSaid).as("step 4d: THE ASSERTION (R10 Q2), all seven named by their codes, none summed;"
                    + " red on eb5e8894 (\"2 more (2 GB)\")")
                .contains(keptCodes.get(4) + " (2 GB)", keptCodes.get(5) + " (1 GB)", seventh + " (1 GB)")
                .doesNotContain("more");
            Models.get(InstanceBackupModel.class).find()
                .where(InstanceBackupModel.TARGET_ID.eq(beside.get(BackupTargetModel.ID))).delete();
            Models.get(BackupTargetModel.class).delete(beside);

            service.destroy(instanceId);
        });
    }

    /**
     * A tenant restores a backup to a new instance through the create funnel's own gates: BACKUPS on the instance,
     * create authority and the instance's approved template, then the instance's own host and its creator owning the
     * copy. Each gate refuses by name and creates nothing.
     */
    @Test
    void aTenantRestoresToNewThroughTheCreateGatesAndOwnsTheCopy() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            InstanceBackups backups = new InstanceBackups();
            Row template = Models.get(InstanceTemplateModel.class).createEmptyRow();
            template.set(InstanceTemplateModel.NAME, "backup-tenant-template");
            template.set(InstanceTemplateModel.KIND, FakeNativeDaemons.FakeNativeKind.ID.toString());
            template.set(InstanceTemplateModel.APPROVED_AT, Now.instant());
            // The image the instance runs: the tenant image policy admits a restored copy only on its template's image.
            template.set(InstanceTemplateModel.SETTINGS, Map.of("image", "fake/image"));
            Models.get(InstanceTemplateModel.class).save(template);
            int instanceId = instanceRecord("backup-tenant-source", hostId);
            // An administrator raised its process limit above the server's default: their word on this app alone.
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
                .assign(InstanceModel.TEMPLATE_ID, template.get(InstanceTemplateModel.ID))
                .assign(InstanceModel.SETTINGS, Map.of("image", "fake/image", "process_limit", 2048)).updateAll();
            service.deploy(instanceId);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 0);
            Row backup = Models.get(InstanceBackupModel.class).findById(backups.backupNow(instanceId, targetId,
                target));
            UUID tenantId = ApiSupport.user("tenant@backup-restore.test", "Restoring Tenant");
            AccessContext tenant = AccessContext.of(TenantConduits.stubFor(new UserPrincipal(tenantId, "Tenant")));
            List<Integer> restored = new ArrayList<>();
            List<Row> grants = new ArrayList<>();
            try {
                // 1. Viewing the instance is not enough: the restore is refused in the instance tier's own words
                //    before any run, and nothing is made.
                RecordGrants.grant(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID, instanceId,
                    HohenheimCapabilities.VIEW, true);
                long before = Models.get(InstanceModel.class).find().count();
                Throwable unpermitted = catchThrowable(() -> OperationPipeline.invoke(tenantRestore(backup, tenant)));
                assertThat(unpermitted).as("step 1: refused").isInstanceOf(DomainRefusal.class);
                assertThat(((DomainRefusal) unpermitted).reason()).as("step 1: as not permitted")
                    .isEqualTo(HohenheimRefusalReason.INSTANCE_NOT_PERMITTED);

                // 2. With BACKUPS but no create authority, the run is refused by the create funnel's name.
                RecordGrants.grant(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID, instanceId,
                    HohenheimCapabilities.BACKUPS, true);
                OperationRun noCreate = restoreRun(tenantRestore(backup, tenant), tenant, "step 2");
                assertThat(noCreate.status()).as("step 2: refused").isEqualTo(OperationRunStatus.REFUSED);
                assertThat(noCreate.outcome()).as("step 2: without create authority").isNotNull()
                    .extracting(Microcopy::key).isEqualTo("instance_create_not_permitted");

                // 3. With create authority but the template unapproved, refused naming the template.
                grants.add(GrantService.createDirectGrant(GrantSubjectType.USER, tenantId,
                    HohenheimAccess.INSTANCES_CREATE.value(), true));
                Models.get(InstanceTemplateModel.class).find()
                    .where(InstanceTemplateModel.ID.eq(template.get(InstanceTemplateModel.ID)))
                    .assign(InstanceTemplateModel.APPROVED_AT, (Instant) null).updateAll();
                OperationRun unapproved = restoreRun(tenantRestore(backup, tenant), tenant, "step 3");
                assertThat(unapproved.status()).as("step 3: refused").isEqualTo(OperationRunStatus.REFUSED);
                assertThat(unapproved.outcome()).as("step 3: naming the unapproved template").isNotNull()
                    .extracting(Microcopy::key).isEqualTo("template_not_approved");
                assertThat(Models.get(InstanceModel.class).find().count())
                    .as("step 1-3: no refused restore made a record").isEqualTo(before);

                // 4. Approved again, the tenant is offered no host and its restore lands on the instance's own host,
                //    bound to the same template, owned by the tenant.
                Models.get(InstanceTemplateModel.class).find()
                    .where(InstanceTemplateModel.ID.eq(template.get(InstanceTemplateModel.ID)))
                    .assign(InstanceTemplateModel.APPROVED_AT, Now.instant()).updateAll();
                FormEntry pick = OperationPipeline.inputForm(tenantRestore(backup, tenant)).entries().stream()
                    .filter(entry -> entry.name().equals("host")).findFirst().orElseThrow();
                assertThat(((Select<?>) pick).options().resolve(EditContext.of(tenant)))
                    .as("step 4: a tenant is offered no host").isEmpty();
                int copy = restoredInstance(restoreRun(tenantRestore(backup, tenant), tenant, "step 4"), tenant,
                    "step 4");
                restored.add(copy);
                Row copied = Models.get(InstanceModel.class).findById(copy);
                assertThat((Integer) copied.get(InstanceModel.HOST_ID))
                    .as("step 4: on the instance's own host").isEqualTo(hostId);
                assertThat((Integer) copied.get(InstanceModel.TEMPLATE_ID))
                    .as("step 4: bound to the approved template").isEqualTo(template.get(InstanceTemplateModel.ID));
                assertThat(HohenheimAccess.canManageInstance(tenant, copy))
                    .as("step 4: and the tenant owns the copy").isTrue();
                assertThat(InstanceModel.settingsOf(copied)).as("step 4: THE ASSERTION, a tenant's copy starts at the"
                        + " server's default process limit, never the raised one of the app it is of")
                    .isEqualTo(Map.of("image", "fake/image"));
            } finally {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 7);
                restored.forEach(service::destroy);
                service.destroy(instanceId);
                grants.forEach(grant -> GrantService.deleteDirectGrant(GrantSubjectType.USER, tenantId,
                    grant.get(GrantModel.ID)));
                Models.get(InstanceTemplateModel.class).delete(template.get(InstanceTemplateModel.ID));
            }
        });
    }

    /**
     * Restore in place replaces the instance's volumes with the backup's (a REPLACE: what was written since is gone)
     * after taking a fresh backup that holds exactly what it replaced. It needs DESTROY on the instance; a whole-machine
     * export is restored in place onto the same workload, its way back gone once it stands; a system container's export
     * lands as a stand-in beside it and is swapped in by its subvolume where its helper offers it, else refreshed with
     * the room the refresh writes measured first.
     */
    @Test
    void restoreInPlaceTakesAFreshBackupFirstAndReplacesTheVolumes() throws Exception {
        try (FakeIncusSocket daemon = FakeIncusSocket.start()) {
        FakeHostVolumes storage = FakeHostVolumes.install();
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            InstanceBackups backups = new InstanceBackups();
            // A host whose daemon answers its storage pool, which the restore's capacity check asks.
            int volumeHost = HostFixtures.admittedIncusHost("in-place-host");
            Models.get(HostModel.class).find().where(HostModel.ID.eq(volumeHost))
                .assign(HostModel.INCUS_URL, daemon.url()).updateAll();
            int instanceId = volumeInstanceRecord("backup-in-place", volumeHost);
            service.deploy(instanceId);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 0);
            Map<String, String> data = FakeNativeDaemons.volumesOf(volumeHost)
                .get(FakeNativeDaemons.handleOf(instanceId) + "-data").data;
            int nativeId = instanceRecord("backup-in-place-native", volumeHost);
            try {
                data.put("note", "first");
                Row backup = Models.get(InstanceBackupModel.class).findById(backups.backupNow(instanceId, targetId,
                    target));
                data.put("note", "second");
                data.put("extra", "written later");

                // 1. A tenant holding BACKUPS but not DESTROY, and one holding DESTROY but not BACKUPS (the fresh
                //    backup is a backup), are each refused before anything is read or backed up.
                long backupsBefore = backupCountOf(instanceId);
                for (String held : List.of(HohenheimCapabilities.BACKUPS, HohenheimCapabilities.DESTROY)) {
                    UUID tenantId = ApiSupport.user("tenant-" + held + "@backup-in-place.test", "Holds " + held);
                    RecordGrants.grant(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID, instanceId, held,
                        true);
                    AccessContext tenant = AccessContext.of(TenantConduits.stubFor(new UserPrincipal(tenantId,
                        "Tenant")));
                    Throwable unpermitted = catchThrowable(() -> OperationPipeline.invoke(
                        inPlaceRequest(backup, tenant)));
                    assertThat(unpermitted).as("step 1 (%s only): refused", held).isInstanceOf(DomainRefusal.class);
                    assertThat(((DomainRefusal) unpermitted).reason()).as("step 1 (%s only): as not permitted", held)
                        .isEqualTo(HohenheimRefusalReason.INSTANCE_NOT_PERMITTED);
                }
                assertThat(backupCountOf(instanceId)).as("step 1: no backup was taken").isEqualTo(backupsBefore);
                assertThat(data).as("step 1: the data is untouched").containsEntry("note", "second");

                // 2. The fresh backup goes to the instance's own target: without one the restore is refused by name
                //    and nothing is touched.
                OperationRun untargeted = restoreRun(inPlaceRequest(backup, TenantConduits.operator()), "step 2");
                assertThat(untargeted.status()).as("step 2: refused").isEqualTo(OperationRunStatus.REFUSED);
                assertThat(untargeted.outcome()).as("step 2: naming the missing target").isNotNull()
                    .extracting(Microcopy::key).isEqualTo("instance_backup_target_none");
                assertThat(FakeNativeDaemons.volumesOf(volumeHost).get(FakeNativeDaemons.handleOf(instanceId) + "-data")
                    .data).as("step 2: the data is untouched").containsEntry("note", "second");

                // 2b. Its target set, but its data counted past the staging disk: the in-place restore is refused
                //     before anything is retrieved or stops, naming the whole sum, and so is a plain backup, which
                //     leaves no row (2026-11-30: three refusals each stopped the game and left a row with no cause)
                //     and no history line (R3: "You backed up april-r2" for a refused back_up).
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
                    .assign(InstanceModel.BACKUP_TARGET_ID, targetId).updateAll();
                FakeNativeDaemons.FakeVolume counted = FakeNativeDaemons.volumesOf(volumeHost)
                    .get(FakeNativeDaemons.handleOf(instanceId) + "-data");
                Object statusBefore = Models.get(InstanceModel.class).findById(instanceId).get(InstanceModel.STATUS);
                long rowsBefore = backupCountOf(instanceId);
                int linesBefore = RecordedChanges.of(Models.get(InstanceModel.class), instanceId).size();
                counted.countedBytes = 1L << 50;
                try {
                    OperationRun roomless = restoreRun(inPlaceRequest(backup, TenantConduits.operator()), "step 2b");
                    assertThat(roomless.status()).as("step 2b: refused").isEqualTo(OperationRunStatus.REFUSED);
                    assertThat(roomless.outcome()).as("step 2b: naming the whole sum").isNotNull()
                        .extracting(Microcopy::key).isEqualTo("backup_restore_pinned_no_room");
                    Throwable plain = catchThrowable(() -> backups.backupNow(instanceId, targetId, target));
                    assertThat(violationKeys(plain)).as("step 2b: a plain backup too")
                        .isEqualTo("instance_backup_no_room_for_data ");
                    // (RA1) Its archive is written in place on its folder storage, so staging holds the volume's tar
                    // alone; here that storage's folder lies on the work folder's own drive, where the archive is
                    // built from the tar while the tar is still there: the data twice and the reserve on that drive.
                    assertThat(((Violations) plain).all().getFirst().message().args().asMap())
                        .as("step 2b: with what it needs").containsEntry("data", 1L << 50)
                        .containsEntry("needed", 2 * (1L << 50) + 2 * GIB);
                } finally {
                    counted.countedBytes = null;
                }
                assertThat(backupCountOf(instanceId)).as("step 2b: no row for a refusal that wrote nothing")
                    .isEqualTo(rowsBefore);
                assertThat(RecordedChanges.of(Models.get(InstanceModel.class), instanceId))
                    .as("step 2b: and no history line: nothing happened").hasSize(linesBefore);
                assertThat((Object) Models.get(InstanceModel.class).findById(instanceId).get(InstanceModel.STATUS))
                    .as("step 2b: nothing stopped").isEqualTo(statusBefore);
                assertThat(data).as("step 2b: the data is untouched").containsEntry("note", "second");

                // 3. With its target, the operator restores in place: the data is the backup's, and what was written
                //    since is gone.
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
                    .assign(InstanceModel.BACKUP_TARGET_ID, targetId).updateAll();
                OperationRun run = restoreRun(inPlaceRequest(backup, TenantConduits.operator()), "step 3");
                assertThat(run.status()).as("step 3: the restore succeeded (%s)", run.outcome())
                    .isEqualTo(OperationRunStatus.SUCCEEDED);
                assertThat(Objects.requireNonNull(run.stepDetail(0), "step 3: the check's line").key())
                    .as("step 3: the check of the backup is its own step, said as read without unpacking (R3, H9)")
                    .isEqualTo("restore_in_place_checked");
                Map<String, String> restoredData = FakeNativeDaemons.volumesOf(volumeHost)
                    .get(FakeNativeDaemons.handleOf(instanceId) + "-data").data;
                assertThat(restoredData).as("step 3: the volume holds the backup's contents, replaced not merged")
                    .isEqualTo(Map.of("note", "first"));

                // 3b. The app's history, as a tool answer tells it, names the restored backup by its code, never its
                //     id (2026-11-30: "You restored backup App backup #11 in place" for BK5).
                String backupCode = RecordCodes.codeUnjudged(InstanceBackupModel.MODEL_ID,
                    String.valueOf((Object) backup.get(InstanceBackupModel.ID)));
                String told = RecordCodes.inToolAnswer(TenantConduits.operator(), () -> RecordHistories.tell(
                    Models.get(InstanceModel.class), instanceId, TenantConduits.operator(), null, 20)).toString();
                assertThat(told).as("step 3b: the restore names the backup by its code")
                    .contains(backupCode + " in place").doesNotContainPattern("backup #\\d");

                // 4. THE ASSERTION: the fresh backup taken first holds exactly what was replaced, so restoring it in
                //    place brings that back.
                Row fresh = Models.get(InstanceBackupModel.class).find()
                    .where(InstanceBackupModel.INSTANCE_ID.eq(instanceId))
                    .orderBy(InstanceBackupModel.ID, SortOrder.DESC).first();
                assertThat((Integer) fresh.get(InstanceBackupModel.ID)).as("step 4: a fresh backup was taken")
                    .isGreaterThan(backup.get(InstanceBackupModel.ID));
                assertThat(InstanceBackupModel.isRestorable(fresh)).as("step 4: and it is complete").isTrue();
                backups.restoreInPlace(fresh.get(InstanceBackupModel.ID), () -> { });
                assertThat(FakeNativeDaemons.volumesOf(volumeHost)
                        .get(FakeNativeDaemons.handleOf(instanceId) + "-data")
                        .data).as("step 4: restoring it brings back what the first restore replaced")
                    .isEqualTo(Map.of("note", "second", "extra", "written later"));

                // 5. A whole-machine export is offered the in-place restore too: the same workload holds the backup's
                //    data afterwards, and the way back the restore kept is gone once the restore stands.
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(nativeId))
                    .assign(InstanceModel.BACKUP_TARGET_ID, targetId).updateAll();
                service.deploy(nativeId);
                FakeNativeDaemons.FakeWorkload machine = FakeNativeDaemons.daemonOf(volumeHost)
                    .get(FakeNativeDaemons.handleOf(nativeId));
                machine.data.put("note", "first");
                // A system container: its refresh's room is judged on its root pool, the one this host's daemon answers.
                machine.storagePool = "default-pool";
                // 5a. A whole machine's data, as its daemon measures its export and its data disks, is judged against
                //     the staging disk before its capture as a volume's is (step 2b): refused by the same words,
                //     leaving no row; until 2026-12-07 a whole machine's export was bounded only as it went.
                long machineRowsBefore = backupCountOf(nativeId);
                machine.exportBytes = 1L << 50;
                try {
                    Throwable machineRoomless = catchThrowable(() -> backups.backupNow(nativeId, targetId, target));
                    assertThat(violationKeys(machineRoomless)).as("step 5a: refused before its capture")
                        .isEqualTo("instance_backup_no_room_for_data ");
                    assertThat(((Violations) machineRoomless).all().getFirst().message().args().asMap())
                        .as("step 5a: with the data its daemon measures").containsEntry("data", 1L << 50);
                } finally {
                    machine.exportBytes = null;
                }
                assertThat(backupCountOf(nativeId)).as("step 5a: no row").isEqualTo(machineRowsBefore);
                Row nativeBackup = Models.get(InstanceBackupModel.class).findById(backups.backupNow(nativeId,
                    targetId, target));
                machine.data.put("note", "second");
                assertThat(OperationPipeline.offer(InstanceBackupOperations.RESTORE_BACKUP_IN_PLACE,
                        TenantConduits.operator(), nativeBackup))
                    .as("step 5: offered").isNotInstanceOf(OperationPipeline.Offer.Hidden.class);
                // The restore records its way back on the app before it keeps it, held restoring by then. (2026-12-18)
                // By then its export stands in staging as a file taken from the second read, and no copy of the
                // archive: its storage is a folder of this server, read where it lies.
                String[] recorded = new String[2];
                List<String> staged = new ArrayList<>();
                FakeNativeDaemons.DURING_WAY_BACK.set(() -> {
                    Row during = freshRow(nativeId);
                    recorded[0] = during.get(InstanceModel.RESTORE_WAY_BACK);
                    recorded[1] = during.get(InstanceModel.STATUS);
                    try (Stream<Path> files = Files.walk(InstanceBackups.stagingRoot())) {
                        // What the restore writes lies in its own folder; staging's root holds the test keyring too.
                        files.filter(Files::isRegularFile)
                            .filter(file -> file.toString().contains("/restore-in-place-"))
                            .map(file -> file.getFileName().toString()).forEach(staged::add);
                    } catch (IOException unread) {
                        staged.add(String.valueOf(unread));
                    }
                });
                OperationRun machineRun = restoreRun(inPlaceRequest(nativeBackup, TenantConduits.operator()),
                    "step 5");
                assertThat(machineRun.status()).as("step 5: the restore succeeded (%s)", machineRun.outcome())
                    .isEqualTo(OperationRunStatus.SUCCEEDED);
                FakeNativeDaemons.FakeWorkload restoredMachine = FakeNativeDaemons.daemonOf(volumeHost)
                    .get(FakeNativeDaemons.handleOf(nativeId));
                assertThat(restoredMachine).as("step 5: the same workload, never a new one").isSameAs(machine);
                assertThat(restoredMachine.data).as("step 5: it holds the backup's data, replaced not merged")
                    .isEqualTo(Map.of("note", "first"));
                assertThat(restoredMachine.snapshots).as("step 5: the way back is gone once the restore stands")
                    .noneMatch(name -> name.startsWith("hib-restore-"));
                assertThat(List.of(String.valueOf(recorded[0]).startsWith("hib-restore-"), String.valueOf(recorded[1]),
                        String.valueOf((Object) freshRow(nativeId).get(InstanceModel.RESTORE_WAY_BACK))))
                    .as("step 5: its way back recorded on the app before it was kept, cleared once it stood")
                    .containsExactly(true, InstanceModel.STATUS_RESTORING, "null");
                assertThat(staged).as("step 5: THE ASSERTION, staging held its export taken whole and no archive")
                    .containsExactly("instance.tar");

                // 5b. A system container on a btrfs pool whose helper offers the swap (helper 72): its export lands as
                //     a stand-in beside it, swapped in by its subvolume, the old one dropped once it stands, no refresh;
                //     the entry Incus's quick check finds alike (its size and time equal) holds the backup's content.
                String nativeHandle = FakeNativeDaemons.handleOf(nativeId);
                String nativeStandIn = nativeHandle + NativeSnapshotSupport.STAND_IN_SUFFIX;
                FakeNativeDaemons.QUICK_CHECK_ALIKE.add("note");
                FakeNativeDaemons.SUBVOLUME_SWAP.set(true);
                try {
                    machine.data.put("note", "third");
                    FakeNativeDaemons.SWAPS.clear();
                    InstanceBackups.InPlace swapped = backups.restoreInPlace(nativeBackup.get(InstanceBackupModel.ID),
                        () -> { });
                    assertThat(List.of(Map.copyOf(machine.data), List.copyOf(FakeNativeDaemons.SWAPS),
                            List.copyOf(FakeNativeDaemons.ASIDE), FakeNativeDaemons.daemonOf(volumeHost)
                                .containsKey(nativeStandIn), swapped.notRestored()))
                        .as("step 5b: THE ASSERTION, the backup's every entry by the subvolume, the old one dropped")
                        .containsExactly(Map.of("note", "first"), List.of("subvolume " + nativeHandle, "drop "
                            + nativeHandle), List.of(), false, List.of());

                    // 5c. Its helper offers no swap: a refresh, judged before the container stops against what it
                    //     writes as measured from the landed stand-in: a pool without that room refuses, the container
                    //     as it was and no stand-in left.
                    FakeNativeDaemons.SUBVOLUME_SWAP.set(false);
                    machine.data.put("note", "third");
                    FakeNativeDaemons.SWAPS.clear();
                    FakeNativeDaemons.DURING_IMPORT.set(() ->
                        daemon.daemon.poolUsedBytes = daemon.daemon.poolTotalBytes);
                    Throwable roomless = catchThrowable(() -> backups.restoreInPlace(
                        nativeBackup.get(InstanceBackupModel.ID), () -> { }));
                    daemon.daemon.poolUsedBytes = 0;
                    assertThat(List.of(violationKeys(roomless), Map.copyOf(machine.data),
                            List.copyOf(FakeNativeDaemons.SWAPS), FakeNativeDaemons.daemonOf(volumeHost)
                                .containsKey(nativeStandIn), String.valueOf(((Violations) roomless).all().getFirst()
                                .message().args().asMap().get("reason")).contains("lacks capacity for this restore")))
                        .as("step 5c: THE ASSERTION, refused for the room its refresh writes, untouched")
                        .containsExactly("instance_restore_undone ", Map.of("note", "third"), List.of(), false, true);

                    // 5d. With that room: refreshed, and the run says what the refresh did not compare; the entry it
                    //     found alike keeps the container's own content, the gap the swap closes.
                    InstanceBackups.InPlace refreshed = backups.restoreInPlace(
                        nativeBackup.get(InstanceBackupModel.ID), () -> { });
                    assertThat(List.of(Map.copyOf(machine.data), List.copyOf(FakeNativeDaemons.SWAPS),
                            refreshed.notRestored()))
                        .as("step 5d: THE ASSERTION, refreshed, its uncompared files said")
                        .containsExactly(Map.of("note", "third"), List.of("refresh " + nativeHandle),
                            List.of(InstanceBackups.REFRESH_UNCOMPARED));

                    // 5e. The stand-in's ID mapping differs from the container's: a subvolume swapped in would keep
                    //     owners shifted for another mapping, so it is refreshed (its room measured) though the helper
                    //     offers the swap.
                    FakeNativeDaemons.SUBVOLUME_SWAP.set(true);
                    machine.idmap = "[{\"Isuid\":true,\"Hostid\":2000000,\"Nsid\":0,\"Maprange\":65536}]";
                    FakeNativeDaemons.SWAPS.clear();
                    InstanceBackups.InPlace remapped = backups.restoreInPlace(
                        nativeBackup.get(InstanceBackupModel.ID), () -> { });
                    machine.idmap = "[]";
                    assertThat(List.of(Map.copyOf(machine.data), List.copyOf(FakeNativeDaemons.SWAPS),
                            remapped.notRestored()))
                        .as("step 5e: THE ASSERTION, another ID mapping is refreshed, never swapped")
                        .containsExactly(Map.of("note", "third"), List.of("refresh " + nativeHandle),
                            List.of(InstanceBackups.REFRESH_UNCOMPARED));

                    // 5f. The swap's prelude fails once the stand-in landed (its way back refused): undone, the
                    //     container untouched and running, its stand-in taken back, nothing recorded or left.
                    FakeNativeDaemons.SWAPS.clear();
                    FakeNativeDaemons.DURING_WAY_BACK.set(() -> {
                        throw new IllegalStateException("the way back was refused");
                    });
                    Throwable prelude = catchThrowable(() -> backups.restoreInPlace(
                        nativeBackup.get(InstanceBackupModel.ID), () -> { }));
                    assertThat(List.of(violationKeys(prelude), Map.copyOf(machine.data), machine.running,
                            FakeNativeDaemons.daemonOf(volumeHost).containsKey(nativeStandIn),
                            String.valueOf((Object) freshRow(nativeId).get(InstanceModel.RESTORE_MADE)),
                            List.copyOf(FakeNativeDaemons.SWAPS)))
                        .as("step 5f: THE ASSERTION, refused before the swap, its stand-in taken back")
                        .containsExactly("instance_restore_undone ", Map.of("note", "third"), true, false, "null",
                            List.of());

                    // 5g. Its take-back refused too: the stand-in stays as what the restore left, by its journal's
                    //     line; the removal of old volumes takes it back, and a restore after it swaps, no stranger.
                    FakeNativeDaemons.DURING_WAY_BACK.set(() -> {
                        throw new IllegalStateException("the way back was refused");
                    });
                    FakeNativeDaemons.FAIL_TAKE_BACK.set(new IOException("the daemon refused to delete it"));
                    Throwable stuck = catchThrowable(() -> backups.restoreInPlace(
                        nativeBackup.get(InstanceBackupModel.ID), () -> { }));
                    assertThat(List.of(violationKeys(stuck), Map.copyOf(machine.data), machine.running,
                            FakeNativeDaemons.daemonOf(volumeHost).containsKey(nativeStandIn),
                            String.valueOf((Object) freshRow(nativeId).get(InstanceModel.RESTORE_MADE))))
                        .as("step 5g: THE ASSERTION, its stand-in kept as what the restore left")
                        .containsExactly("instance_restore_undone ", Map.of("note", "third"), true, true,
                            "left_stuck standin " + nativeStandIn);
                    var dropped = OperationPipeline.invoke(OperationRequest.of(InstanceOperations.DROP_OLD_VOLUMES,
                            CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
                        .subjects(List.of(freshRow(nativeId))));
                    if (dropped.run() != null) {
                        RunWaits.ended(dropped.run(), TenantConduits.operator(), "step 5g");
                    }
                    FakeNativeDaemons.SWAPS.clear();
                    InstanceBackups.InPlace afterStuck = backups.restoreInPlace(
                        nativeBackup.get(InstanceBackupModel.ID), () -> { });
                    assertThat(List.of(Map.copyOf(machine.data), List.copyOf(FakeNativeDaemons.SWAPS),
                            FakeNativeDaemons.daemonOf(volumeHost).containsKey(nativeStandIn),
                            String.valueOf((Object) freshRow(nativeId).get(InstanceModel.RESTORE_MADE)),
                            afterStuck.notRestored()))
                        .as("step 5g: THE ASSERTION, taken back by the removal, a restore after it swaps")
                        .containsExactly(Map.of("note", "first"), List.of("subvolume " + nativeHandle, "drop "
                            + nativeHandle), false, "null", List.of());

                    // 5h. Its server has no privileged helper and no Docker on its machine (a remote Incus server, as
                    //     nightstrom), and Incus declares it a root size: whether it fits once put back is not read,
                    //     so it is refused before it stops in words naming the missing helper; its stand-in is taken
                    //     back at once, as no helper of a restore of an export is left to end, nothing recorded.
                    FakeNativeDaemons.HELPER_MISSING.set(true);
                    machine.rootLimit = 1L << 30;
                    machine.data.put("note", "third");
                    FakeNativeDaemons.SWAPS.clear();
                    Models.get(HostModel.class).find().where(HostModel.ID.eq(volumeHost))
                        .assign(HostModel.SSH_TARGET, "root@nightstrom.invalid").updateAll();
                    Throwable helperless = catchThrowable(() -> backups.restoreInPlace(
                        nativeBackup.get(InstanceBackupModel.ID), () -> { }));
                    Models.get(HostModel.class).find().where(HostModel.ID.eq(volumeHost))
                        .assign(HostModel.SSH_TARGET, (Object) null).updateAll();
                    assertThat(List.of(violationKeys(helperless), Map.copyOf(machine.data), machine.running,
                            FakeNativeDaemons.daemonOf(volumeHost).containsKey(nativeStandIn),
                            String.valueOf((Object) freshRow(nativeId).get(InstanceModel.RESTORE_MADE)),
                            String.valueOf((Object) freshRow(nativeId).get(InstanceModel.RESTORE_SETTLED)),
                            List.copyOf(FakeNativeDaemons.SWAPS), String.valueOf(((Violations) helperless).all()
                                .getFirst().message().args().asMap().get("reason"))
                                .contains("its server has no privileged helper to read that size limit")))
                        .as("step 5h: THE ASSERTION, refused for the missing helper, its stand-in taken back at once")
                        .containsExactly("instance_restore_undone ", Map.of("note", "third"), true, false, "null",
                            "null", List.of(), true);

                    // 5i. Without a root size there is no limit to judge: the helper-less server refreshes it as it
                    //     did before the room was read, its room counted as the whole restore written once more.
                    machine.rootLimit = null;
                    InstanceBackups.InPlace unlimited = backups.restoreInPlace(
                        nativeBackup.get(InstanceBackupModel.ID), () -> { });
                    assertThat(List.of(List.copyOf(FakeNativeDaemons.SWAPS), unlimited.notRestored()))
                        .as("step 5i: THE ASSERTION, no root size, refreshed by the helper-less server, said so")
                        .containsExactly(List.of("refresh " + nativeHandle), List.of("the room its swap writes could"
                            + " not be measured, so it was counted as the whole restore written once more",
                            InstanceBackups.REFRESH_UNCOMPARED));
                } finally {
                    FakeNativeDaemons.SUBVOLUME_SWAP.set(false);
                    FakeNativeDaemons.HELPER_MISSING.set(false);
                    machine.rootLimit = null;
                    FakeNativeDaemons.QUICK_CHECK_ALIKE.clear();
                    FakeNativeDaemons.ASIDE.clear();
                    FakeNativeDaemons.DURING_IMPORT.set(null);
                    FakeNativeDaemons.DURING_WAY_BACK.set(null);
                    FakeNativeDaemons.FAIL_TAKE_BACK.set(null);
                    machine.idmap = "[]";
                    daemon.daemon.poolUsedBytes = 0;
                    machine.data.put("note", "first");
                }

                // 6. (round 2) Hohenheim dies in the middle of an in-place restore of the machine, at each point a
                //    process death can leave it: stopped with nothing kept yet; the way back kept; the root replaced;
                //    one of two data disks replaced; the definition put back; (G4) its folder replaced too. At boot
                //    the machine, its definition, both disks and its folder return to the way back, from one moment,
                //    the stand-in, the way back and the folder's rollback snapshot are removed, the app runs again as
                //    it did and its history says the restore was undone.
                InstanceService.Resolved resolvedMachine = service.resolve(nativeId);
                NativeSnapshotSupport support = (NativeSnapshotSupport) resolvedMachine.runtime();
                InstanceSpec machineSpec = resolvedMachine.spec();
                String machineHandle = FakeNativeDaemons.handleOf(nativeId);
                Map<String, FakeNativeDaemons.FakeVolume> hostVolumes = FakeNativeDaemons.volumesOf(volumeHost);
                Path cutExport = fakeFile("in-place-cut", "data note=backup\n");
                Map<String, Path> cutDisks = new LinkedHashMap<>();
                for (String device : List.of("data1", "data2")) {
                    FakeNativeDaemons.FakeVolume disk = new FakeNativeDaemons.FakeVolume();
                    disk.sizeGb = 1;
                    hostVolumes.put(machineHandle + "-" + device, disk);
                    machine.disks.put(device, machineHandle + "-" + device);
                    Path file = fakeFile("in-place-cut-" + device, "size 1\ndata marker=" + device + "-backup\n");
                    cutDisks.put(device, file);
                }
                // The machine holds a host folder on a btrfs area: its rollback snapshot is in the restore's journal.
                String volumeHostName = HostModel.nameOf(volumeHost);
                HostFixtures.setVolumeRootKind(volumeHost, HostFixtures.btrfs());
                InstanceVolumes.declare(nativeId, "home", "/home/dev", 512L * 1024 * 1024, true);
                InstanceVolumes.mountsFor(nativeId, volumeHostName, null);
                Path home = storage.directoryOf(volumeHostName, InstanceVolumes.hostPathFor(nativeId, "home"));
                int backupBefore = nativeBackup.get(InstanceBackupModel.ID);
                String[] cuts = {"nothing", "way back", "root", "disk", "definition", "folder"};
                for (String cut : cuts) {
                    List<String> standIn = new ArrayList<>();
                    String wayBack = cutOffRestore(support, machineSpec, machine, hostVolumes, cut, cutExport,
                        cutDisks, standIn);
                    String folderJournal = cutOffFolder(nativeId, volumeHostName, home, cut);
                    leftByADeadRestore(nativeId, wayBack, backupBefore, journalOf(folderJournal, standIn));
                    int undone = RecordedChanges.withFact(Models.get(InstanceModel.class), nativeId,
                        HohenheimActivityAction.RESTORE_UNDONE).size();
                    InstanceService.recoverInterrupted();
                    Row settled = freshRow(nativeId);
                    List<Object> disks = List.of(Map.copyOf(hostVolumes.get(machineHandle + "-data1").data),
                        Map.copyOf(hostVolumes.get(machineHandle + "-data2").data));
                    assertThat(List.of(String.valueOf((Object) settled.get(InstanceModel.STATUS)), machine.running,
                            Map.copyOf(machine.data), disks, String.valueOf(machine.definedFor),
                            FakeNativeDaemons.daemonOf(volumeHost).containsKey(machineHandle + "-restoring"),
                            hostVolumes.keySet().stream().anyMatch(name -> name.contains("-restoring")),
                            FakeNativeDaemons.FakeNativeRuntime.holdsWayBack(machineHandle, wayBack),
                            FakeNativeDaemons.FakeNativeRuntime.holdsWayBack(machineHandle + "-data1", wayBack),
                            String.valueOf((Object) settled.get(InstanceModel.RESTORE_WAY_BACK)),
                            RecordedChanges.withFact(Models.get(InstanceModel.class), nativeId,
                                HohenheimActivityAction.RESTORE_UNDONE).size(),
                            read(home.resolve("notes.txt")),
                            folderSnapshotKept(storage, volumeHostName, folderJournal),
                            String.valueOf((Object) settled.get(InstanceModel.RESTORE_MADE))))
                        .as("step 6 (cut off after %s): THE ASSERTION, put back whole from one moment, running", cut)
                        .containsExactly(InstanceModel.STATUS_RUNNING, true, Map.of("note", "before"),
                            List.of(Map.of("marker", "data1-before"), Map.of("marker", "data2-before")),
                            machineHandle, false, false, false, false, "null", undone + 1, "home-before", false,
                            "null");
                }

                // 6b. (round 3) Putting it back fails at boot, at each of those points: the app is held in error in
                //     words naming its way back and its folder's, which stay at the daemon, on the host and on the
                //     record, marked to put back, so nothing starts it; the next start of Hohenheim puts it back from
                //     one moment and runs it.
                for (String cut : cuts) {
                    List<String> standIn = new ArrayList<>();
                    String refusedWayBack = cutOffRestore(support, machineSpec, machine, hostVolumes, cut, cutExport,
                        cutDisks, standIn);
                    String folderJournal = cutOffFolder(nativeId, volumeHostName, home, cut);
                    leftByADeadRestore(nativeId, refusedWayBack, backupBefore, journalOf(folderJournal, standIn));
                    FakeNativeDaemons.FAIL_RETURN.set(true);
                    InstanceService.recoverInterrupted();
                    Row stranded = freshRow(nativeId);
                    Throwable started = catchThrowable(() -> service.deploy(nativeId));
                    assertThat(List.of(String.valueOf((Object) stranded.get(InstanceModel.STATUS)),
                            String.valueOf((Object) stranded.get(InstanceModel.STOPPAGE_CAUSE)),
                            FakeNativeDaemons.FakeNativeRuntime.holdsWayBack(machineHandle, refusedWayBack),
                            String.valueOf((Object) stranded.get(InstanceModel.RESTORE_WAY_BACK)),
                            Boolean.TRUE.equals(stranded.get(InstanceModel.RESTORE_PUT_BACK)), machine.running,
                            violationKeys(started), folderSnapshotKept(storage, volumeHostName, folderJournal),
                            String.valueOf((Object) stranded.get(InstanceModel.RESTORE_MADE))))
                        .as("step 6b (cut off after %s): in error for that cause, its way backs and the stand-in it"
                            + " noted kept and recorded, held", cut)
                        .containsExactly(InstanceModel.STATUS_ERROR,
                            HohenheimActivityAction.WORKLOAD_RESTORE_STRANDED.id().getPath(), !"nothing".equals(cut),
                            refusedWayBack, true, false, "instance_restore_held ", !"nothing".equals(cut),
                            journalOf(folderJournal, standIn));
                    assertThat(String.valueOf((Object) stranded.get(InstanceModel.STOPPAGE_DETAIL)))
                        .as("step 6b (cut off after %s): the words name the way backs and the backup taken before", cut)
                        .contains("its way back is the snapshot " + refusedWayBack)
                        .contains("nothing".equals(cut) ? "the backup" : "its folders' way back is the rollback"
                            + " snapshot of each, kept: {home=")
                        .contains("the backup taken just before the restore is " + RecordCodes.codeUnjudged(
                            InstanceBackupModel.MODEL_ID, String.valueOf(backupBefore)));
                    backdate(nativeId);
                    InstanceService.recoverInterrupted();
                    Row putBack = freshRow(nativeId);
                    assertThat(List.of(String.valueOf((Object) putBack.get(InstanceModel.STATUS)), machine.running,
                            Map.copyOf(machine.data),
                            List.of(Map.copyOf(hostVolumes.get(machineHandle + "-data1").data),
                                Map.copyOf(hostVolumes.get(machineHandle + "-data2").data)),
                            FakeNativeDaemons.FakeNativeRuntime.holdsWayBack(machineHandle, refusedWayBack),
                            String.valueOf((Object) putBack.get(InstanceModel.RESTORE_WAY_BACK)),
                            Boolean.TRUE.equals(putBack.get(InstanceModel.RESTORE_PUT_BACK)),
                            read(home.resolve("notes.txt")),
                            folderSnapshotKept(storage, volumeHostName, folderJournal),
                            FakeNativeDaemons.daemonOf(volumeHost).containsKey(machineHandle + "-restoring"),
                            hostVolumes.keySet().stream().anyMatch(name -> name.contains("-restoring"))))
                        .as("step 6b (cut off after %s): THE ASSERTION, the next boot put it back whole, took back the"
                            + " stand-in it noted and ran it", cut)
                        .containsExactly(InstanceModel.STATUS_RUNNING, true, Map.of("note", "before"),
                            List.of(Map.of("marker", "data1-before"), Map.of("marker", "data2-before")), false, "null",
                            false, "home-before", false, false, false);
                }
                // 6b2. (2026-12-18) One folder of a machine's backup alone, its folder carried: refused before the
                //      archive is read and before a fresh backup stops anything, a machine's backup restoring whole.
                //      Until then it took the disks, backed the machine up, then failed as a damaged backup.
                machine.data.put("note", "before-6b2");
                int carrying = backups.backupNow(nativeId, targetId, target);
                long rowsBefore6b2 = backupCountOf(nativeId);
                Throwable oneFolder = catchThrowable(() -> backups.restoreInPlace(carrying, "home", () -> { }));
                assertThat(List.of(InstanceBackupModel.hostVolumesOf(Objects.requireNonNull(
                            Models.get(InstanceBackupModel.class).findById(carrying))), violationKeys(oneFolder),
                        backupCountOf(nativeId), machine.running, Map.copyOf(machine.data),
                        String.valueOf((Object) freshRow(nativeId).get(InstanceModel.STATUS))))
                    .as("step 6b2: THE ASSERTION, its folder carried, refused as whole, no backup taken, running")
                    .containsExactly(List.of("home"), "backup_restore_machine_whole ", rowsBefore6b2, true,
                        Map.of("note", "before-6b2"), InstanceModel.STATUS_RUNNING);
                assertThat(TenantConduits.operator().text(StoredRefusalWords.wordsOf((Violations) oneFolder)))
                    .as("step 6b2: in words naming the folder").contains("home").contains("whole");
                // The folder served steps 6 and 6b; the steps after restore backups that carry none.
                InstanceVolumes.forget(nativeId, "home");
                machine.disks.clear();
                hostVolumes.keySet().removeIf(name -> name.startsWith(machineHandle + "-data"));

                // 6c. (round 3) In process, the restore's start fails and so does its put back: the restore answers
                //     so, the app is held in error with its way back kept and recorded, marked to put back, and
                //     nothing starts it; the next start of Hohenheim puts it back and runs it as it ran.
                machine.data.clear();
                machine.data.put("note", "before-6c");
                int undoneBefore = RecordedChanges.withFact(Models.get(InstanceModel.class), nativeId,
                    HohenheimActivityAction.RESTORE_UNDONE).size();
                FakeNativeDaemons.FAIL_RETURN.set(true);
                FakeNativeDaemons.DURING_START.set(() -> {
                    throw new IllegalStateException("the guest's init cannot run");
                });
                OperationRun stranded = restoreRun(inPlaceRequest(nativeBackup, TenantConduits.operator()), "step 6c");
                FakeNativeDaemons.DURING_START.set(null);
                Row heldRow = freshRow(nativeId);
                String heldWayBack = heldRow.get(InstanceModel.RESTORE_WAY_BACK);
                assertThat(stranded.status()).as("step 6c: a failed put-back cannot settle the restore")
                    .isEqualTo(OperationRunStatus.ABANDONED);
                List<Microcopy> report = Objects.requireNonNull(stranded.outcome()).parts();
                assertThat(report.getLast()).isEqualTo(ZenitRefusalReason.OUTCOME_UNKNOWN.message());
                assertThat(List.of(report.getFirst().key(), String.valueOf((Object) heldRow.get(InstanceModel.STATUS)),
                        String.valueOf((Object) heldRow.get(InstanceModel.STOPPAGE_CAUSE)),
                        String.valueOf(heldWayBack).startsWith("hib-restore-"),
                        Boolean.TRUE.equals(heldRow.get(InstanceModel.RESTORE_PUT_BACK)), machine.running,
                        FakeNativeDaemons.FakeNativeRuntime.holdsWayBack(machineHandle, String.valueOf(heldWayBack)),
                        violationKeys(catchThrowable(() -> service.deploy(nativeId)))))
                    .as("step 6c: THE ASSERTION, refused as stranded, held in error, its way back kept and recorded")
                    .containsExactly("instance_restore_stranded", InstanceModel.STATUS_ERROR,
                        HohenheimActivityAction.WORKLOAD_RESTORE_STRANDED.id().getPath(), true, true, false, true,
                        "instance_restore_held ");
                backdate(nativeId);
                InstanceService.recoverInterrupted();
                Row ranAgain = freshRow(nativeId);
                assertThat(List.of(String.valueOf((Object) ranAgain.get(InstanceModel.STATUS)), machine.running,
                        Map.copyOf(machine.data), String.valueOf((Object) ranAgain.get(InstanceModel.RESTORE_WAY_BACK)),
                        FakeNativeDaemons.FakeNativeRuntime.holdsWayBack(machineHandle, String.valueOf(heldWayBack)),
                        RecordedChanges.withFact(Models.get(InstanceModel.class), nativeId,
                            HohenheimActivityAction.RESTORE_UNDONE).size()))
                    .as("step 6c: the next boot put it back as it was before the restore and ran it")
                    .containsExactly(InstanceModel.STATUS_RUNNING, true, Map.of("note", "before-6c"), "null", false,
                        undoneBefore + 1);

                // 6d. (round 3) A restart falls after the restore handed the running machine back and before its
                //     start: at boot the restore stands, its way back goes and the machine is started again; when
                //     that start fails, the app's state and history say so.
                for (boolean starts : new boolean[] {true, false}) {
                    String standing = cutOffRestore(support, machineSpec, machine, hostVolumes, "way back", cutExport,
                        Map.of(), new ArrayList<>());
                    machine.data.put("note", "restored");
                    leftHandedBack(nativeId, standing, backupBefore);
                    int failedStarts = RecordedChanges.withFact(Models.get(InstanceModel.class), nativeId,
                        HohenheimActivityAction.WORKLOAD_START_FAILED).size();
                    if (!starts) {
                        FakeNativeDaemons.DURING_START.set(() -> {
                            throw new IllegalStateException("the guest's init cannot run");
                        });
                    }
                    InstanceService.recoverInterrupted();
                    FakeNativeDaemons.DURING_START.set(null);
                    Row handed = freshRow(nativeId);
                    assertThat(List.of(String.valueOf((Object) handed.get(InstanceModel.STATUS)),
                            Map.copyOf(machine.data),
                            FakeNativeDaemons.FakeNativeRuntime.holdsWayBack(machineHandle, standing),
                            String.valueOf((Object) handed.get(InstanceModel.RESTORE_WAY_BACK)),
                            RecordedChanges.withFact(Models.get(InstanceModel.class), nativeId,
                                HohenheimActivityAction.WORKLOAD_START_FAILED).size() > failedStarts))
                        .as("step 6d (start %s): THE ASSERTION, the restore stands, its way back gone, %s", starts
                            ? "works" : "fails", starts ? "running again" : "the failed start said")
                        .containsExactly(starts ? InstanceModel.STATUS_RUNNING : InstanceModel.STATUS_ERROR,
                            Map.of("note", "restored"), false, "null", !starts);
                }
                service.deploy(nativeId);

                // 6e. (G4) The volume lane's restore cut off by a restart: the named volume whose replace began is
                //     put back at boot from its whole copy, the copy's folder goes, the app runs as it ran and its
                //     history says the restore was undone; a volume whose replace never began keeps what it holds.
                for (boolean began : new boolean[] {true, false}) {
                    Path coldCopy = InstanceBackups.stagingRoot().resolve("restore-way-back-" + instanceId + "-cut")
                        .toAbsolutePath();
                    Map<String, String> named = FakeNativeDaemons.volumesOf(volumeHost)
                        .get(FakeNativeDaemons.handleOf(instanceId) + "-data").data;
                    Path copied = coldCopy.resolve("data.tar");
                    write(copied, began ? "note=before-6e\n" : "note=a-copy-never-read\n");
                    named.clear();
                    named.put("note", began ? "replaced-by-the-backup" : "live-6e");
                    int undoneBefore6e = RecordedChanges.withFact(Models.get(InstanceModel.class), instanceId,
                        HohenheimActivityAction.RESTORE_UNDONE).size();
                    leftByADeadRestore(instanceId, coldCopy.toString(), backupBefore, "volume data " + copied
                        + (began ? "\nbegan data" : ""));
                    InstanceService.recoverInterrupted();
                    Row namedRow = freshRow(instanceId);
                    assertThat(List.of(String.valueOf((Object) namedRow.get(InstanceModel.STATUS)),
                            Map.copyOf(FakeNativeDaemons.volumesOf(volumeHost)
                                .get(FakeNativeDaemons.handleOf(instanceId) + "-data").data),
                            Files.exists(coldCopy), String.valueOf((Object) namedRow.get(InstanceModel.RESTORE_WAY_BACK)),
                            RecordedChanges.withFact(Models.get(InstanceModel.class), instanceId,
                                HohenheimActivityAction.RESTORE_UNDONE).size()))
                        .as("step 6e (replace %s): THE ASSERTION, %s, its copy gone, running, undone", began
                            ? "began" : "never began", began ? "put back from its whole copy" : "kept as it was")
                        .containsExactly(InstanceModel.STATUS_RUNNING,
                            Map.of("note", began ? "before-6e" : "live-6e"), false, "null", undoneBefore6e + 1);
                }

                // 6f. (third review) A replace refused before anything of the machine is replaced, as the root's
                //     judgement refuses a backup that a size lowered since cannot hold, puts the machine back from the
                //     way back it kept: a machine that ran runs again on what it held, the answer the refusal's, and
                //     the way back goes (step 7b: a stopped one stays stopped).
                machine.data.clear();
                machine.data.put("note", "before-6f");
                FakeNativeDaemons.REFUSE_REPLACE.set(rootRestoreBelow());
                Throwable refusedRunning = catchThrowable(() -> backups.restoreInPlace(backupBefore, () -> { }));
                assertThat(List.of(violationKeys(refusedRunning), machine.running,
                        String.valueOf((Object) freshRow(nativeId).get(InstanceModel.STATUS)), Map.copyOf(machine.data),
                        machine.snapshots.stream().noneMatch(name -> name.startsWith("hib-restore-"))))
                    .as("step 6f: THE ASSERTION, refused, put back from its way back and running again")
                    .containsExactly("instance_restore_undone ", true, InstanceModel.STATUS_RUNNING,
                        Map.of("note", "before-6f"), true);

                // 7. A stopped machine restored in place is handed back stopped: nothing started it on the restored
                //    data, so its answer names the backup taken just before as the way back, and the daemon's way back
                //    goes with the restore, as every kind's does.
                service.stop(nativeId);
                machine.data.put("note", "stopped-before");
                OperationRun stoppedRun = restoreRun(inPlaceRequest(nativeBackup, TenantConduits.operator()),
                    "step 7");
                assertThat(List.of(stoppedRun.status(),
                        Objects.requireNonNull(stoppedRun.stepDetail(1), "step 7: the restore's line").key(),
                        machine.running, String.valueOf((Object) freshRow(nativeId).get(InstanceModel.STATUS)),
                        Map.copyOf(machine.data),
                        machine.snapshots.stream().noneMatch(name -> name.startsWith("hib-restore-"))))
                    .as("step 7: THE ASSERTION, restored, handed back stopped, its answer naming the backup before")
                    .containsExactly(OperationRunStatus.SUCCEEDED, "restored_in_place_unproven", false,
                        InstanceModel.STATUS_STOPPED, Map.of("note", "first"), true);

                // 7b. (third review) The same refused replace of a stopped machine: put back and handed back stopped,
                //     nothing started it.
                FakeNativeDaemons.REFUSE_REPLACE.set(rootRestoreBelow());
                Throwable refusedStopped = catchThrowable(() -> backups.restoreInPlace(backupBefore, () -> { }));
                assertThat(List.of(violationKeys(refusedStopped), machine.running,
                        String.valueOf((Object) freshRow(nativeId).get(InstanceModel.STATUS)),
                        Map.copyOf(machine.data)))
                    .as("step 7b: THE ASSERTION, refused, put back and still stopped")
                    .containsExactly("instance_restore_undone ", false, InstanceModel.STATUS_STOPPED,
                        Map.of("note", "first"));

                // 8. (G4) A restore of the volume lane's backup to a new app lands only under names nothing holds: a
                //    workload, a named volume or (SF2e) the volume its image keeps holding one refuses it naming it,
                //    the holder untouched (a create used to take the volume over and merge the backup into it, and a
                //    take-back would have removed what the landing never made), and no record stays.
                FakeNativeDaemons.FakeWorkload heldWorkload = new FakeNativeDaemons.FakeWorkload();
                FakeNativeDaemons.FakeVolume heldVolume = new FakeNativeDaemons.FakeVolume();
                heldVolume.data.put("note", "the holder's");
                String cache = DockerInstanceRuntime.keptImageLogical("/var/cache");
                for (String held : List.of("workload", "volume", "image volume")) {
                    String[] handle = new String[1];
                    String[] holds = new String[2];
                    FakeNativeDaemons.BEFORE_LANDING.set(spec -> {
                        handle[0] = spec.handle();
                        holds[0] = spec.handle() + "-" + ("image volume".equals(held) ? cache : "data");
                        if ("workload".equals(held)) {
                            FakeNativeDaemons.daemonOf(volumeHost).put(spec.handle(), heldWorkload);
                        } else {
                            if ("image volume".equals(held)) {
                                holds[1] = spec.image();
                                FakeNativeDaemons.IMAGE_VOLUMES.put(spec.image(), List.of("/var/cache"));
                            }
                            FakeNativeDaemons.volumesOf(volumeHost).put(holds[0], heldVolume);
                        }
                    });
                    long appsBefore = Models.get(InstanceModel.class).find().count();
                    Throwable refused;
                    try {
                        refused = catchThrowable(() -> backups.restoreToNew(backup.get(InstanceBackupModel.ID),
                            "in-place-held", volumeHost));
                        InstanceService.recoverInterrupted();
                    } finally {
                        if (holds[1] != null) {
                            FakeNativeDaemons.IMAGE_VOLUMES.remove(holds[1]);
                        }
                    }
                    assertThat(List.of(violationKeys(refused),
                            String.valueOf(((Violations) refused).all().getFirst().message().args().get("reason"))
                                .contains("already exists"),
                            Models.get(InstanceModel.class).find().count(),
                            FakeNativeDaemons.daemonOf(volumeHost).get(handle[0]) == ("workload".equals(held)
                                ? heldWorkload : null),
                            "workload".equals(held) || FakeNativeDaemons.volumesOf(volumeHost).get(holds[0])
                                == heldVolume,
                            Map.copyOf(heldVolume.data)))
                        .as("step 8 (a %s holds its name): THE ASSERTION, refused naming it, no record, the holder"
                            + " untouched (%s)", held, refused)
                        .containsExactly("instance_restore_failed ", true, appsBefore, true, true,
                            Map.of("note", "the holder's"));
                    FakeNativeDaemons.daemonOf(volumeHost).remove(handle[0]);
                    FakeNativeDaemons.volumesOf(volumeHost).remove(holds[0]);
                }

                // 9. (2026-12-18) A staging folder this server cannot make: a restore to a new app, which writes the
                //    files it takes whole there while it reads, is refused before anything exists in words naming
                //    staging, never as a damaged backup, and no record stays.
                String priorStaging = InstanceBackups.stagingRoot().toString();
                Path blocker = fakeFile("staging-blocker", "a file, no folder");
                long appsBeforeUnwritable = Models.get(InstanceModel.class).find().count();
                Throwable unwritable;
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.STAGING_PATH,
                    blocker.resolve("staging").toString());
                try {
                    unwritable = catchThrowable(() -> backups.restoreToNew(backup.get(InstanceBackupModel.ID),
                        "in-place-unwritable", volumeHost));
                } finally {
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.STAGING_PATH, priorStaging);
                }
                assertThat(List.of(violationKeys(unwritable), String.valueOf(((Violations) unwritable).all().getFirst()
                        .message().args().get("reason")).contains("staging-blocker"),
                        Models.get(InstanceModel.class).find().count()))
                    .as("step 9: THE ASSERTION, refused naming staging, no record (%s)", unwritable)
                    .containsExactly("backup_restore_staging_unwritable ", true, appsBeforeUnwritable);
            } finally {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 7);
                service.destroy(nativeId);
                service.destroy(instanceId);
                HostFixtures.remove(volumeHost);
                FakeHostVolumes.uninstall();
            }
        });
        }
    }

    /**
     * Restore ELSEWHERE, the replacement for HA after a dead host: the restore takes a host pick whose options are the
     * placement gate's own verdicts, its blank lets placement pick, and none of it touches the silent source host.
     */
    @Test
    void restoreToNewTakesAHostPickAndLandsElsewhereWhenTheSourceHostIsDead() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            InstanceBackups backups = new InstanceBackups();
            int instanceId = instanceRecord("backup-elsewhere", hostId);
            service.deploy(instanceId);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 0);
            int backupId = backups.backupNow(instanceId, targetId, target);
            Row backup = Models.get(InstanceBackupModel.class).findById(backupId);
            int spareId = HostFixtures.admittedIncusHost("backup-spare-host");
            Integer contactBound = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Hosts.CONTACT_MAX_AGE_MINUTES);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Hosts.CONTACT_MAX_AGE_MINUTES, 60);
            stampLastSeen(hostId, Now.instant().minus(Duration.ofDays(1)));
            List<Integer> restored = new ArrayList<>();
            try {
                // 1. The source host has gone silent. The restore's host pick offers the spare and shows the source
                //    disabled with the placement gate's own refusal, the words the Migrate page shows beside a host.
                FormSpec form = OperationPipeline.inputForm(restoreRequest(backup));
                FormEntry pick = form.entries().stream().filter(entry -> entry.name().equals("host"))
                    .findFirst().orElse(null);
                assertThat(pick).as("step 1: the restore asks for a host").isInstanceOf(Select.class);
                List<? extends FieldOption<?>> options = ((Select<?>) pick).options()
                    .resolve(EditContext.of(TenantConduits.operator()));
                assertThat(options).as("step 1: the dead source is shown, disabled, with the gate's refusal")
                    .anySatisfy(option -> {
                        assertThat(option.value()).isEqualTo(String.valueOf(hostId));
                        assertThat(option.disabled()).isTrue();
                        assertThat(option.disabledReason().key()).isEqualTo("host_contact_lapsed");
                    });
                assertThat(options).as("step 1: the spare host is offered")
                    .anySatisfy(option -> {
                        assertThat(option.value()).isEqualTo(String.valueOf(spareId));
                        assertThat(option.disabled()).isFalse();
                    });

                // 2. Naming the dead source is refused by name, and creates nothing.
                long instancesBefore = Models.get(InstanceModel.class).find().count();
                assertThat(violationKeys(catchThrowable(() -> backups.restoreToNew(backupId, "to-the-dead", hostId))))
                    .as("step 2: a restore onto the silent source is refused by the placement gate")
                    .isEqualTo("host_contact_lapsed ");
                assertThat(violationKeys(catchThrowable(() -> OperationPipeline.invoke(restoreRequest(backup)
                        .form(Map.of("host", String.valueOf(hostId)))))))
                    .as("step 2: and the form refuses the disabled host with the same named refusal, never the "
                        + "select's generic one").isEqualTo("host_contact_lapsed ");
                assertThat(Models.get(InstanceModel.class).find().count())
                    .as("step 2: no instance record was created").isEqualTo(instancesBefore);

                // 3. Left blank, placement picks: the restore lands on the spare host. The spare holds no copy of the
                //    image a NEW instance of this kind would be built from, which refuses a create there, but a
                //    restore imports the whole instance and never asks for the image.
                FakeNativeDaemons.FakeNativeKind.IMAGE_MISSING_ON.add("backup-spare-host");
                assertThat(violationKeys(catchThrowable(() -> InstancePlacement.chooseForBucket(
                        InstanceQuota.creationBucket(), InstancePlacement.Workload.of(
                            InstanceKinds.getHandler(FakeNativeDaemons.FakeNativeKind.ID.toString()), Map.of()),
                        null))))
                    .as("step 3: a new instance of the kind is not placed where its image is missing")
                    .isEqualTo("host_prepared_image_missing ");
                int picked = restoredInstance(restoreRun(restoreRequest(backup).form(Map.of()), "step 3"), "step 3");
                restored.add(picked);
                assertThat((Integer) Models.get(InstanceModel.class).findById(picked)
                        .get(InstanceModel.HOST_ID))
                    .as("step 3: picked for you lands on the host that accepts it, not the dead source")
                    .isEqualTo(spareId);

                // 4. Named explicitly through the form, the spare is honoured.
                int named = restoredInstance(restoreRun(restoreRequest(backup)
                    .form(Map.of("host", String.valueOf(spareId))), "step 4"), "step 4");
                restored.add(named);
                assertThat((Integer) Models.get(InstanceModel.class).findById(named)
                        .get(InstanceModel.HOST_ID))
                    .as("step 4: the picked host is where the restore lands").isEqualTo(spareId);
            } finally {
                FakeNativeDaemons.FakeNativeKind.IMAGE_MISSING_ON.clear();
                stampLastSeen(hostId, Now.instant());
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Hosts.CONTACT_MAX_AGE_MINUTES, contactBound);
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 7);
                restored.forEach(service::destroy);
                service.destroy(instanceId);
                HostFixtures.remove(spareId);
            }
        });
    }

    /**
     * A plain backup carries the instance's declared host-directory volumes with their contents, and a restore
     * declares them on the new record and lands them on the target host's volume storage, counted in the capacity
     * check before anything is created. An instance whose data is its host volumes alone is backed up and snapshotted
     * LIVE (each volume read from a snapshot taken for the read), and both restore in place as a replace. A variable the
     * instance authored under a name Hohenheim hands out, from before it handed it out, rides its backup and its copy. A
     * folder declared not kept rides as its declaration alone: named as left out, untouched by a restore in place.
     */
    @Test
    void aPlainBackupCarriesHostVolumesAndARestoreLandsThemOnTheTargetHost() throws Exception {
        FakeHostVolumes storage = FakeHostVolumes.install();
        try {
            Db.run(datasource, () -> {
                InstanceService service = new InstanceService();
                InstanceBackups backups = new InstanceBackups();
                int instanceId = instanceRecord("backup-host-volumes", hostId);
                service.deploy(instanceId);
                String hostName = HostModel.nameOf(hostId);
                // Its folders live on the host's first area, a btrfs one: an instant snapshot holds them (step 5).
                HostFixtures.setVolumeRootKind(hostId, HostFixtures.btrfs());
                // Its folder is one Hohenheim alone writes: the backup, its restore and a copy carry that fact.
                InstanceVolumes.markManaged(InstanceVolumes.declare(instanceId, "home", "/home/dev", 512L * 1024 * 1024,
                    true), true);
                InstanceVolumes.mountsFor(instanceId, hostName, null);
                Path sourceHome = storage.directoryOf(hostName, InstanceVolumes.hostPathFor(instanceId, "home"));
                int spareId = HostFixtures.admittedIncusHost("backup-volume-spare");
                List<Integer> restored = new ArrayList<>();
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 0);
                try {
                    try {
                        Files.writeString(sourceHome.resolve("notes.txt"), "kept in home");
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                    // Its own variable under Hohenheim's address's name, stored before any rule judged the name.
                    new InstanceVariables().setValue(instanceId, null, "LEGACY_URL", VariableKind.PLAIN.token(),
                        "https://legacy-machine.example");
                    Models.get(InstanceVariableModel.class).find()
                        .where(InstanceVariableModel.INSTANCE_ID.eq(instanceId))
                        .where(InstanceVariableModel.KEY.eq("LEGACY_URL"))
                        .assign(InstanceVariableModel.KEY, SystemVariables.URL).updateAll();

                    // 1. The backup names the host volume it carries.
                    int backupId = backups.backupNow(instanceId, targetId, target);
                    Row backup = Models.get(InstanceBackupModel.class).findById(backupId);
                    assertThat(List.<Object>copyOf(RawValues.list(RawValues.map((Object) backup.get(
                            InstanceBackupModel.SUMMARY)).get(InstanceBackupModel.SUMMARY_HOST_VOLUMES))))
                        .as("step 1: the backup carries the declared host volume").containsExactly("home");

                    // 1b. A person's Back up now (board FO144 4a) to this ordinary storage, the app's own choice: the
                    //     panel's button starts the background run the assistants' back_up starts, never the inline
                    //     backup. Its heading and its snapshot and send steps name the app's one folder and the storage
                    //     as they stood when it started, in the reader's language, in its page's words and its read's
                    //     alike; once done its heading says what it did, and the storage renamed, the ended run keeps
                    //     the name it started with. Its outcome says how long it took and names the backup.
                    Row app = Models.get(InstanceModel.class).findById(instanceId);
                    app.set(InstanceModel.BACKUP_TARGET_ID, targetId);
                    Models.get(InstanceModel.class).save(app);
                    Row storageRow = Objects.requireNonNull(Models.get(BackupTargetModel.class).findById(targetId));
                    String storageName = storageRow.get(BackupTargetModel.NAME);
                    SubjectType<Row> apps = Objects.requireNonNull(InstanceOperations.BACK_UP_NOW.subjectType());
                    int runsBefore = OperationRuns.recentFor(apps, String.valueOf(instanceId), 50,
                        TenantConduits.operator()).size();
                    PanelResourceCalls.Answer pressed = PanelResourceCalls.invoke(HohenheimSlugs.ADMIN,
                        HohenheimSlugs.INSTANCES, InstanceOperations.BACK_UP_NOW.id(), instanceId, Map.of(), null,
                        TenantConduits.operator());
                    assertThat(pressed.status()).as("step 1b: the button is answered, not refused").isLessThan(400);
                    List<OperationRun> runs = OperationRuns.recentFor(apps, String.valueOf(instanceId), 50,
                        TenantConduits.operator());
                    assertThat(runs).as("step 1b: THE ASSERTION, the button started one background run")
                        .hasSize(runsBefore + 1);
                    assertThat(Objects.requireNonNull(runs.get(0).operation()).id())
                        .as("step 1b: of Back up now's background run").isEqualTo(InstanceOperations.BACK_UP_NOW.id());
                    OperationRun backedUp = RunWaits.ended(runs.get(0).id(), TenantConduits.operator(), "step 1b");
                    assertThat(backedUp.status()).as("step 1b: backed up (%s)", backedUp.outcome())
                        .isEqualTo(OperationRunStatus.SUCCEEDED);
                    try {
                        storageRow.set(BackupTargetModel.NAME, storageName + " renamed");
                        Models.get(BackupTargetModel.class).save(storageRow);
                        OperationRun reread = Objects.requireNonNull(OperationRuns.of(backedUp.id(),
                            TenantConduits.operator()));
                        Map<String, String> told = new LinkedHashMap<>();
                        OperationRunOperations.lines(reread, TenantConduits.operator())
                            .forEach(line -> told.put(line.name(), line.value()));
                        assertThat(List.of(told.get("about"), told.get("step 1"), told.get("step 2")))
                            .as("step 1b: its run read names its folder and its storage as it started")
                            .containsExactly("backup-host-volumes is backed up to " + storageName,
                                "Take a snapshot of its folder (done): " + TenantConduits.operator().text(
                                    Objects.requireNonNull(reread.stepDetail(0))),
                                "Send the snapshot to " + storageName + " (done): " + TenantConduits.operator().text(
                                    Objects.requireNonNull(reread.stepDetail(1))));
                        assertThat(reread.stepLabels().subList(0, 2).stream().map(words -> words.resolve(
                                LocaleChain.ofTags("nl"), Zenit.getMessageResolver())).toList())
                            .as("step 1b: in Dutch").containsExactly("Een snapshot van de map maken",
                                "De snapshot naar " + storageName + " sturen");
                        assertThat(told.get("step 3")).as("step 1b: a step naming nothing reads as declared")
                            .startsWith("Find the backup in the storage (done)");
                        assertThat(told.get("outcome")).as("step 1b: how long it took, and the backup by its code")
                            .startsWith("It took ").contains(" The backup is BK");
                    } finally {
                        storageRow.set(BackupTargetModel.NAME, storageName);
                        Models.get(BackupTargetModel.class).save(storageRow);
                    }

                    // 1c. The same button, asked to stop while its folder is copied for the snapshot (this kind's
                    //     folders are copied before the archive is written): no Stop is offered then, since nothing
                    //     there acts on one, yet the stop asked ends it once its archive is written. The run ends
                    //     STOPPED (never failed) halted on its send step, no partial file is left on the storage, no
                    //     row of it is kept (so none counts as failed), its activity says it was stopped, never that
                    //     it failed, and no alert is sent.
                    long stoppedRowsBefore = Models.get(InstanceBackupModel.class).find()
                        .where(InstanceBackupModel.INSTANCE_ID.eq(instanceId)).count();
                    long alertsBefore = Models.get(DeliveryModel.class).find().where(DeliveryModel.NOTIFICATION_KEY
                        .eq(HohenheimIds.id(NotificationEvents.BACKUP_FAILED.token()).toString())).count();
                    int failedBefore = RecordedChanges.withFact(Models.get(InstanceModel.class), instanceId,
                        HohenheimActivityAction.BACKUP_FAILED).size();
                    List<String> whileWritten = new CopyOnWriteArrayList<>();
                    FakeHostVolumes.whileArchiving = () -> Db.run(datasource, () -> {
                        OperationRun writing = OperationRuns.recentFor(apps, String.valueOf(instanceId), 1,
                            TenantConduits.operator()).get(0);
                        whileWritten.add(String.valueOf(writing.stopOffered(TenantConduits.operator()) != null));
                        OperationRuns.requestStop(writing.id(), TenantConduits.operator());
                    });
                    OperationRun stopped;
                    try {
                        PanelResourceCalls.invoke(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES,
                            InstanceOperations.BACK_UP_NOW.id(), instanceId, Map.of(), null, TenantConduits.operator());
                        stopped = RunWaits.ended(OperationRuns.recentFor(apps, String.valueOf(instanceId), 1,
                            TenantConduits.operator()).get(0).id(), TenantConduits.operator(), "step 1c");
                    } finally {
                        FakeHostVolumes.whileArchiving = null;
                    }
                    assertThat(whileWritten).as("step 1c: while its folder was copied, no Stop was offered")
                        .isNotEmpty().containsOnly("false");
                    assertThat(List.of(stopped.status(), stopped.stepState(0), stopped.stepState(1),
                            stopped.stepState(3)))
                        .as("step 1c: THE ASSERTION, stopped on its send step, never failed").containsExactly(
                            OperationRunStatus.STOPPED, OperationRun.StepState.DONE, OperationRun.StepState.HALTED,
                            OperationRun.StepState.UNREACHED);
                    assertThat(TenantConduits.operator().text(Objects.requireNonNull(stopped.outcome())))
                        .as("step 1c: in its words").contains("Nothing of it was kept");
                    assertThat(partialsUnder(targetRoot)).as("step 1c: no partial file left").isEmpty();
                    assertThat(Models.get(InstanceBackupModel.class).find()
                        .where(InstanceBackupModel.INSTANCE_ID.eq(instanceId)).count())
                        .as("step 1c: no row of it, so none counts as failed").isEqualTo(stoppedRowsBefore);
                    assertThat(RecordedChanges.withFact(Models.get(InstanceModel.class), instanceId,
                            HohenheimActivityAction.BACKUP_STOPPED))
                        .as("step 1c: its activity says it was stopped").hasSize(1);
                    assertThat(RecordedChanges.withFact(Models.get(InstanceModel.class), instanceId,
                            HohenheimActivityAction.BACKUP_FAILED))
                        .as("step 1c: and never that it failed").hasSize(failedBefore);
                    assertThat(Models.get(DeliveryModel.class).find().where(DeliveryModel.NOTIFICATION_KEY
                        .eq(HohenheimIds.id(NotificationEvents.BACKUP_FAILED.token()).toString())).count())
                        .as("step 1c: no alert").isEqualTo(alertsBefore);

                    // 2. A target host whose volume storage cannot hold it refuses by name and creates nothing.
                    long instancesBefore = Models.get(InstanceModel.class).find().count();
                    FakeHostVolumes.availableBytes = 1;
                    assertThat(violationKeys(catchThrowable(() -> backups.restoreToNew(backupId, "hv-full", spareId))))
                        .as("step 2: the host volumes count in the restore's capacity check")
                        .isEqualTo("restore_capacity ");
                    assertThat(Models.get(InstanceModel.class).find().count())
                        .as("step 2: no instance record was created").isEqualTo(instancesBefore);

                    // 3. Restored elsewhere, the new record declares the volume, still one Hohenheim alone writes, and
                    //    its host holds the contents. The
                    //    target's room is judged on the area its first folder is placed on, never its first area
                    //    alone: with the first area still full, a second area offering the snapshots the kind asks
                    //    takes it.
                    String spareArea = "/srv/spare-snapshots";
                    int spareAreaId = HostFixtures.plantArea(spareId, "Spare", spareArea, HostFixtures.btrfs());
                    FakeHostVolumes.FREE_UNDER.put(spareArea, Long.MAX_VALUE / 4);
                    int newId = backups.restoreToNew(backupId, "hv-restored", spareId).instanceId();
                    restored.add(newId);
                    List<Row> declared = InstanceVolumes.declaredFor(newId);
                    assertThat(declared).as("step 3: the restored record declares the host volume").hasSize(1);
                    assertThat(List.of(String.valueOf((Object) declared.get(0).get(InstanceVolumeModel.CONTAINER_PATH)),
                            Boolean.TRUE.equals(declared.get(0).get(InstanceVolumeModel.MANAGED))))
                        .as("step 3: at its captured path, written by Hohenheim alone").containsExactly("/home/dev", true);
                    assertThat((Object) declared.get(0).get(InstanceVolumeModel.AREA_ID))
                        .as("step 3: on the area with room that offers what its kind asks").isEqualTo(spareAreaId);
                    FakeHostVolumes.availableBytes = Long.MAX_VALUE / 4;
                    assertThat(storage.directoryOf("backup-volume-spare",
                            InstanceVolumes.hostPathOrPlacement(newId, "home")).resolve("notes.txt"))
                        .as("step 3: the target host's volume storage holds the captured contents")
                        .hasContent("kept in home");
                    assertThat(sourceHome.resolve("notes.txt"))
                        .as("step 3: the source keeps its own copy").hasContent("kept in home");
                    assertThat(legacyUrlOf(newId)).as("step 3: the restore carries the variable the app authored")
                        .isEqualTo("https://legacy-machine.example");

                    // 3b. A copy of the running instance beside it carries the same fact on its own folder.
                    int copiedId = new InstanceCopies().copy(instanceId, "hv-copied").instanceId();
                    restored.add(copiedId);
                    assertThat(InstanceVolumes.declaredFor(copiedId)).as("step 3b: its folder, written by Hohenheim"
                            + " alone").singleElement().satisfies(folder -> assertThat(List.of(
                                String.valueOf((Object) folder.get(InstanceVolumeModel.NAME)),
                                Boolean.TRUE.equals(folder.get(InstanceVolumeModel.MANAGED))))
                            .containsExactly("home", true));
                    assertThat(legacyUrlOf(copiedId)).as("step 3b: so does the copy")
                        .isEqualTo("https://legacy-machine.example");

                    // 4. An instance whose data is its host volumes alone, saying nothing of how it is held still, is
                    //    stopped for its folders' snapshot instant alone: the snapshot is taken while it stands
                    //    stopped, it starts again, and only then is the snapshot read; the backup says so. Restored in
                    //    place, the backup replaces the volume: a file written since is gone.
                    int liveId = volumeInstanceRecord("backup-host-live", hostId, Map.of("image", "fake/image"));
                    restored.add(liveId);
                    service.deploy(liveId);
                    Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(liveId))
                        .assign(InstanceModel.BACKUP_TARGET_ID, targetId).updateAll();
                    InstanceVolumes.declare(liveId, "data", "/data", null, false);
                    InstanceVolumes.mountsFor(liveId, hostName, null);
                    Path world = storage.directoryOf(hostName, InstanceVolumes.hostPathFor(liveId, "data"))
                        .resolve("world.dat");
                    Path later = world.resolveSibling("later.dat");
                    String handle = FakeNativeDaemons.handleOf(liveId);
                    String data = InstanceVolumes.hostPathFor(liveId, "data");
                    write(world, "first");
                    watchInstant(handle);
                    int liveBackup = backups.backupNow(liveId, targetId, target);
                    assertThat(instantSeen())
                        .as("step 4: snapshotted while stopped, started again, and only then the snapshot read")
                        .containsExactly("stopped", "snapshot " + data, "start", "archive " + data + "@");
                    assertThat((Object) Models.get(InstanceModel.class).findById(liveId).get(InstanceModel.STATUS))
                        .as("step 4: it is running as before").isEqualTo(InstanceModel.STATUS_RUNNING);
                    assertThat(McpCalls.readLines(InstanceBackupModel.MODEL_ID, liveBackup,
                            TenantConduits.operator()).get("snapshot"))
                        .as("step 4: the backup's read says it was stopped for the snapshot")
                        .startsWith("It was stopped for").endsWith("for the snapshot, then started again.");
                    write(world, "second");
                    write(later, "written later");
                    backups.restoreInPlace(liveBackup, () -> { });
                    assertThat(world).as("step 4: the restore brought the backup's contents back").hasContent("first");
                    assertThat(later).as("step 4: replaced, not merged").doesNotExist();

                    // 4c. (RA1) A backup of folders reads them straight into its archive. To its folder storage the
                    //     archive is written where it stays, under its key's partial name: while the folder is read the
                    //     staging disk holds nothing of it and the storage one partial file; read back whole, its key
                    //     alone. To a storage elsewhere (the same folder, named by no record) it is sent as it is
                    //     written: nothing of it lies here, no tar and no archive (2026-12-30: 47.7 GB needed as much
                    //     again on the server's own disk).
                    Path stagingRoot = InstanceBackups.stagingRoot();
                    List<List<String>> whileRead = new CopyOnWriteArrayList<>();
                    FakeHostVolumes.whileArchiving = () -> whileRead.add(List.of(
                        String.join(",", filesUnder(stagingRoot)), String.join(",", partialsUnder(targetRoot))));
                    int streamed;
                    try {
                        write(world, "streamed");
                        streamed = backups.backupNow(liveId, targetId, target);
                        String inPlaceKey = Models.get(InstanceBackupModel.class).findById(streamed)
                            .get(InstanceBackupModel.REMOTE_KEY);
                        assertThat(whileRead).as("step 4c: THE ASSERTION, in place: nothing staged, one partial")
                            .containsExactly(List.of("", inPlaceKey + BackupStorages.PARTIAL_SUFFIX));
                        assertThat(List.of(Files.exists(targetRoot.resolve(inPlaceKey)), partialsUnder(targetRoot),
                                filesUnder(stagingRoot)))
                            .as("step 4c: then its key alone, nothing staged")
                            .containsExactly(true, List.of(), List.of());
                        whileRead.clear();
                        Row sent = Models.get(InstanceBackupModel.class).findById(
                            backups.backupNow(liveId, null, target));
                        assertThat(whileRead).as("step 4c: THE ASSERTION, elsewhere: nothing staged at all")
                            .containsExactly(List.of("", ""));
                        assertThat(filesUnder(stagingRoot)).as("step 4c: and nothing after").isEmpty();
                        assertThat(readBack(targetRoot.resolve((String) sent.get(InstanceBackupModel.REMOTE_KEY))))
                            .as("step 4c: it reads back whole as the hash its row keeps")
                            .isEqualTo(sent.get(InstanceBackupModel.SHA256));
                    } finally {
                        FakeHostVolumes.whileArchiving = null;
                    }
                    // 4d. What was read straight in restores: the folder comes back as it was read; and the same
                    //     archive rewritten with its manifest first, as every backup before RA1 wrote it, restores on
                    //     this build too.
                    write(world, "after");
                    backups.restoreInPlace(streamed, () -> { });
                    assertThat(world).as("step 4d: the streamed folder restored").hasContent("streamed");
                    manifestFirst(streamed);
                    write(world, "after");
                    backups.restoreInPlace(streamed, () -> { });
                    assertThat(world).as("step 4d: THE ASSERTION, an archive written the old way restored")
                        .hasContent("streamed");
                    // The folder holds what step 5's snapshot is to bring back.
                    write(world, "first");

                    // 5. A snapshot of it holds it still the same way and keeps the folder's own snapshot, never a copy
                    //    of its files; its restore puts the volume back from it.
                    InstanceSnapshots snapshots = new InstanceSnapshots();
                    watchInstant(handle);
                    int snapshotId = snapshots.create(liveId, null);
                    assertThat(instantSeen()).as("step 5: stopped for the snapshot's instant alone, nothing archived")
                        .containsExactly("stopped", "snapshot " + data, "start");
                    write(world, "third");
                    write(later, "written later");
                    snapshots.restore(snapshotId);
                    assertThat(world).as("step 5: the snapshot's contents are back").hasContent("first");
                    assertThat(later).as("step 5: replaced, not merged").doesNotExist();

                    // 5b. Set to be backed up while it runs, it is never stopped for its backup nor its snapshot, and
                    //     the backup and the app's read say so. Its folder then on storage that takes no instant
                    //     snapshot, it is stopped again and its read says which folder is why; there the setting is
                    //     refused to an app without it, in words. Off, it is stopped as before.
                    Map<String, Object> asWas = InstanceModel.settingsOf(Models.get(InstanceModel.class)
                        .findById(liveId));
                    backUpWhileRunning(liveId, true);
                    watchInstant(handle);
                    int whileRunning = backups.backupNow(liveId, targetId, target);
                    assertThat(instantSeen()).as("step 5b: THE ASSERTION, the backup never stopped it")
                        .containsExactly("running", "snapshot " + data, "archive " + data + "@");
                    assertThat(McpCalls.readLines(InstanceBackupModel.MODEL_ID, whileRunning,
                            TenantConduits.operator()).get("snapshot")).as("step 5b: the backup says how it was taken")
                        .isEqualTo("Its folders were snapshotted while it ran, each at one instant, as its own setting"
                            + " asks.");
                    assertThat(McpCalls.readLines(InstanceModel.MODEL_ID, liveId, TenantConduits.operator())
                            .get("backups taken")).as("step 5b: and so does the app")
                        .isEqualTo("Backups and snapshots copy its folders while it runs, each as it was at one"
                            + " instant, as its own setting asks; Docker volumes its image keeps of its own still stop"
                            + " it.");
                    watchInstant(handle);
                    snapshots.create(liveId, null);
                    assertThat(instantSeen()).as("step 5b: nor did a snapshot stop it")
                        .containsExactly("running", "snapshot " + data);
                    HostFixtures.setVolumeRootKind(hostId, HostFixtures.xfs());
                    try {
                        watchInstant(handle);
                        int copied = backups.backupNow(liveId, targetId, target);
                        assertThat(instantSeen()).as("step 5b: on XFS it is stopped again").startsWith("stopped")
                            .contains("start");
                        assertThat(McpCalls.readLines(InstanceBackupModel.MODEL_ID, copied,
                                TenantConduits.operator()).get("snapshot")).as("step 5b: and the backup says why")
                            .startsWith("It was stopped for").contains("takes no instant snapshot");
                        assertThat(McpCalls.readLines(InstanceModel.MODEL_ID, liveId, TenantConduits.operator())
                                .get("backups taken")).as("step 5b: as the app does, naming the folder")
                            .contains("although it is set to be backed up while it runs: folder data lies on");
                        backUpWhileRunning(liveId, false);
                        assertThat(catchThrowable(() -> backUpWhileRunning(liveId, true)))
                            .as("step 5b: refused where it cannot count").isInstanceOfSatisfying(Violations.class,
                                refused -> assertThat(TenantConduits.operator().text(refused.all().getFirst()
                                    .message())).startsWith("Folder data lies on"));
                    } finally {
                        HostFixtures.setVolumeRootKind(hostId, HostFixtures.btrfs());
                    }
                    assertThat(InstanceModel.settingsOf(Models.get(InstanceModel.class).findById(liveId)))
                        .as("step 5b: off again, nothing else of its settings changed").containsAllEntriesOf(asWas)
                        .containsEntry(InstanceKindFields.BACKUP_WHILE_RUNNING, false);

                    // 6. A snapshot that fails leaves the instance running and nothing of the backup behind.
                    long rowsBefore = Models.get(InstanceBackupModel.class).find()
                        .where(InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_COMPLETE)).count();
                    FakeHostVolumes.DURING_SNAPSHOT.set(() -> {
                        throw new IllegalStateException("the host refused the snapshot");
                    });
                    assertThat(catchThrowable(() -> backups.backupNow(liveId, targetId, target)))
                        .as("step 6: the backup fails").isInstanceOf(Violations.class);
                    assertThat((Object) Models.get(InstanceModel.class).findById(liveId).get(InstanceModel.STATUS))
                        .as("step 6: it was started again").isEqualTo(InstanceModel.STATUS_RUNNING);
                    assertThat(Models.get(InstanceBackupModel.class).find()
                            .where(InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_COMPLETE)).count())
                        .as("step 6: no backup completed").isEqualTo(rowsBefore);

                    // 7. A folder declared not kept rides no backup: its declaration does, none of its files, and no
                    //    snapshot holds it. The backup names it as left out; a restore in place leaves it as it is, and
                    //    a restore as a new instance makes it again, empty and still not kept.
                    Row cache = InstanceVolumes.declare(liveId, "cache", "/cache", null, false);
                    InstanceVolumes.markKept(cache, false);
                    InstanceVolumes.mountsFor(liveId, hostName, null);
                    Path transcode = storage.directoryOf(hostName, InstanceVolumes.hostPathFor(liveId, "cache"))
                        .resolve("transcode.part");
                    write(transcode, "half a transcode");
                    watchInstant(handle);
                    int leftOut = backups.backupNow(liveId, targetId, target);
                    assertThat(instantSeen()).as("step 7: only the kept folder is held still and read")
                        .containsExactly("stopped", "snapshot " + data, "start", "archive " + data + "@");
                    Row leftOutRow = Models.get(InstanceBackupModel.class).findById(leftOut);
                    assertThat(List.of(InstanceBackupModel.hostVolumesOf(leftOutRow),
                            InstanceBackupModel.notKeptOf(leftOutRow)))
                        .as("step 7: it carries data and names cache as left out")
                        .containsExactly(List.of("data"), List.of("cache"));
                    assertThat(McpCalls.readLines(InstanceBackupModel.MODEL_ID, leftOut, TenantConduits.operator())
                            .get(InstanceBackupModel.SUMMARY_NOT_KEPT))
                        .as("step 7: its read says what it left out")
                        .isEqualTo("left out, not kept: cache; a restore makes these folders again, empty");
                    write(transcode, "a later transcode");
                    backups.restoreInPlace(leftOut, () -> { });
                    assertThat(transcode).as("step 7: a restore in place leaves it as it is")
                        .hasContent("a later transcode");
                    int remade = backups.restoreToNew(leftOut, "hv-not-kept", spareId).instanceId();
                    restored.add(remade);
                    assertThat(InstanceVolumes.declaredFor(remade).stream().map(folder ->
                            folder.get(InstanceVolumeModel.NAME) + "=" + InstanceVolumes.kept(folder)).toList())
                        .as("step 7: restored as a new instance, both declared, cache not kept")
                        .containsExactly("cache=false", "data=true");
                    assertThat(storage.directoryOf("backup-volume-spare",
                            InstanceVolumes.hostPathOrPlacement(remade, "cache")).resolve("transcode.part"))
                        .as("step 7: and empty").doesNotExist();

                    // 7b. A folder whose files never change, sent beside the archive, new files alone.
                    writeOnceSteps(backups, liveId, spareId, targetId, target, storage, hostName, restored);

                    // 8. (LE9) A folder its app keeps on another area of its server, the heavy writer's slow disposable
                    //    one: a restore as a new app on that server puts it back there, beside a kept folder placed as
                    //    its kind asks; restored on a server without that area, it goes where a new folder goes and the
                    //    restore says so by name.
                    String rustyRoot = "/srv/le9-rusty";
                    int rustyId = HostFixtures.plantArea(hostId, "Rusty", rustyRoot, HostFixtures.xfs());
                    FakeHostVolumes.FREE_UNDER.put(rustyRoot, Long.MAX_VALUE / 4);
                    InstanceVolumes.declareOnHost(liveId, "analysis", "/analysis", null, false, null, null, null,
                        "Rusty", false);
                    int heavy = backups.backupNow(liveId, targetId, target);
                    //    (LE9) Its folders are host volumes: it says nothing of volume bytes, and what its folders
                    //    hold under folder bytes. An old record naming a folder both carried and left out says neither.
                    Row heavyRow = Models.get(InstanceBackupModel.class).findById(heavy);
                    Map<String, Object> heavySummary = new LinkedHashMap<>(RawValues.map(
                        (Object) heavyRow.get(InstanceBackupModel.SUMMARY)));
                    assertThat(List.of(heavySummary.containsKey("volume_bytes"),
                            heavySummary.get(InstanceBackupModel.SUMMARY_FOLDER_BYTES) instanceof Number))
                        .as("step 8: no volume bytes said, its folders' bytes said").containsExactly(false, true);
                    assertThat(InstanceBackupModel.notKeptOf(heavyRow)).as("step 8: as taken, both left out")
                        .containsExactly("analysis", "cache");
                    heavySummary.put(InstanceBackupModel.SUMMARY_HOST_VOLUMES, List.of("data", "analysis"));
                    heavyRow.set(InstanceBackupModel.SUMMARY, heavySummary);
                    assertThat(InstanceBackupModel.notKeptOf(heavyRow))
                        .as("step 8: an old record that held analysis does not say it left it out")
                        .containsExactly("cache");
                    InstanceBackups.Restored beside = backups.restoreToNew(heavy, "hv-heavy", hostId);
                    restored.add(beside.instanceId());
                    assertThat(InstanceVolumes.declaredFor(beside.instanceId()).stream().map(folder ->
                            folder.get(InstanceVolumeModel.NAME) + "="
                                + Objects.equals(rustyId, folder.get(InstanceVolumeModel.AREA_ID))).sorted().toList())
                        .as("step 8: analysis back on Rusty, data on the area its kind asks")
                        .containsExactly("analysis=true", "cache=false", "data=false");
                    assertThat(beside.foldersPlaced()).as("step 8: every folder where its source's lies, nothing said")
                        .isEmpty();
                    InstanceBackups.Restored away = backups.restoreToNew(heavy, "hv-heavy-away", spareId);
                    restored.add(away.instanceId());
                    assertThat(away.foldersPlaced().stream().map(words -> words.resolve(LocaleChain.ofTags("en"),
                            Zenit.getMessageResolver())).filter(said -> said.startsWith("Folder analysis is on ")))
                        .as("step 8: THE ASSERTION, elsewhere it is said by name where analysis went and why")
                        .singleElement().satisfies(said -> assertThat(said).endsWith(": the Rusty area ("
                            + rustyRoot + "), where its source's lies, is not on this server."));

                    // 9. A server with an area of that name, however it is written, takes analysis there by the name
                    //    its area is carried under, nothing said; and with the source's own row of it gone, the
                    //    backup's manifest says that name, so it comes back on Rusty still.
                    String spareRusty = "/srv/le9-spare-rusty";
                    int spareRustyId = HostFixtures.plantArea(spareId, "rusty", spareRusty, HostFixtures.xfs());
                    FakeHostVolumes.FREE_UNDER.put(spareRusty, Long.MAX_VALUE / 4);
                    InstanceBackups.Restored named = backups.restoreToNew(heavy, "hv-heavy-named", spareId);
                    restored.add(named.instanceId());
                    assertThat(InstanceVolumes.declaredFor(named.instanceId()).stream().filter(folder ->
                            "analysis".equals(folder.get(InstanceVolumeModel.NAME)))
                            .map(folder -> folder.get(InstanceVolumeModel.AREA_ID)).toList())
                        .as("step 9: on the other server's area of the same name").containsExactly(spareRustyId);
                    assertThat(named.foldersPlaced().stream().map(words -> words.resolve(LocaleChain.ofTags("en"),
                            Zenit.getMessageResolver())).filter(said -> said.startsWith("Folder analysis ")))
                        .as("step 9: where its source's lies by name, nothing said").isEmpty();
                    InstanceVolumes.forget(liveId, "analysis");
                    InstanceBackups.Restored remembered = backups.restoreToNew(heavy, "hv-heavy-gone", hostId);
                    restored.add(remembered.instanceId());
                    assertThat(InstanceVolumes.declaredFor(remembered.instanceId()).stream().filter(folder ->
                            "analysis".equals(folder.get(InstanceVolumeModel.NAME)))
                            .map(folder -> folder.get(InstanceVolumeModel.AREA_ID)).toList())
                        .as("step 9: THE ASSERTION, its source's row gone, the manifest's name puts it back on Rusty")
                        .containsExactly(rustyId);
                    assertThat(remembered.foldersPlaced()).as("step 9: nothing said").isEmpty();

                    awayDataIsNeverBackedUp(backups, instanceId, sourceHome);
                } finally {
                    FakeHostVolumes.availableBytes = Long.MAX_VALUE / 4;
                    HostFixtures.setVolumeRootKind(hostId, VolumeBackend.UNCHECKED);
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 7);
                    restored.forEach(service::destroy);
                    service.destroy(instanceId);
                    HostFixtures.remove(spareId);
                }
            });
        } finally {
            FakeHostVolumes.uninstall();
        }
    }

    /**
     * Step 10 of the host volumes' journey: the drive with its folder is away. Nothing is copied, removed or pruned,
     * and the scheduled backup that fell due meanwhile is taken once the data is back.
     */
    private static void awayDataIsNeverBackedUp(InstanceBackups backups, int instanceId, Path sourceHome) {
        String hostName = HostModel.nameOf(hostId);
        StorageAreas.Area area = StorageAreas.first(Models.get(HostModel.class).findById(hostId));
        InstanceBackupModel stored = Models.get(InstanceBackupModel.class);
        Models.get(StorageAreaModel.class).find().where(StorageAreaModel.ID.eq(area.id()))
            .assign(StorageAreaModel.DATA_IDENTITY, "btrfs volumes-of-" + hostName + " " + area.root()).updateAll();
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
            .assign(InstanceModel.BACKUP_TARGET_ID, targetId).updateAll();
        int nightly = BackupLaneFixture.schedule(instanceId, "hv nightly", StepFailurePolicy.ABORT, false);
        Models.get(RecordScheduleModel.class).find().where(RecordScheduleModel.ID.eq(nightly))
            .assign(RecordScheduleModel.CREATED_AT, Now.instant().minus(Duration.ofDays(3))).updateAll();
        stored.find().where(InstanceBackupModel.INSTANCE_ID.eq(instanceId))
            .assign(InstanceBackupModel.CREATED_AT, Now.instant().minus(Duration.ofDays(3))).updateAll();
        Object good = stored.newestCompleteOfEach(List.of(instanceId)).get(instanceId).get(InstanceBackupModel.ID);
        long kept = stored.find().where(InstanceBackupModel.INSTANCE_ID.eq(instanceId)).count();
        Object status = Models.get(InstanceModel.class).findById(instanceId).get(InstanceModel.STATUS);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 1);
        try {
            FakeHostVolumes.UNMOUNTED.add(area.root());
            assertThatThrownBy(() -> backups.backupNow(instanceId, targetId, target))
                .as("step 10: refused, in words").isInstanceOf(Violations.class)
                .hasMessageContaining("instance_data_not_there {app=backup-host-volumes, folder=home");
            assertThat(stored.newestCompleteOfEach(List.of(instanceId)).get(instanceId).get(InstanceBackupModel.ID))
                .as("step 10: THE ASSERTION, the good backup is still the newest").isEqualTo(good);
            assertThat(stored.find().where(InstanceBackupModel.INSTANCE_ID.eq(instanceId)).count())
                .as("step 10: and none was pruned").isEqualTo(kept);
            assertThat((Object) Models.get(InstanceModel.class).findById(instanceId).get(InstanceModel.STATUS))
                .as("step 10: the app was not touched").isEqualTo(status);
            assertThatThrownBy(() -> InstanceVolumes.hold(instanceId, hostName)).as("step 10: no copy of its folders")
                .isInstanceOf(Violations.class).hasMessageContaining("area_data_not_there");
            assertThatThrownBy(() -> InstanceVolumes.destroyAll(instanceId, hostName))
                .as("step 10: not there is not gone").isInstanceOf(Violations.class);
            assertThat(InstanceVolumes.declaresAny(instanceId)).as("step 10: its folders stay declared").isTrue();
            assertThat(InstanceVolumes.usedBytesAll(instanceId, hostName)).as("step 10: its use is not known").isNull();

            // Two nights later the drive is back.
            Models.get(StorageAreaModel.class).find().where(StorageAreaModel.ID.eq(area.id()))
                .assign(StorageAreaModel.AWAY_SINCE, Now.instant().minus(Duration.ofDays(2))).updateAll();
            FakeHostVolumes.UNMOUNTED.clear();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 0);
            AreaData.watch();
            assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15))).as("step 10: settled").isTrue();
            assertThat(stored.newestCompleteOfEach(List.of(instanceId)).get(instanceId).get(InstanceBackupModel.ID))
                .as("step 10: THE ASSERTION, the missed backup was taken").isNotEqualTo(good);
            assertThat(Files.exists(sourceHome)).as("step 10: its folder is there").isTrue();
        } finally {
            FakeHostVolumes.UNMOUNTED.clear();
            Models.get(StorageAreaModel.class).find().where(StorageAreaModel.ID.eq(area.id()))
                .assign(StorageAreaModel.DATA_IDENTITY, null).assign(StorageAreaModel.AWAY_SINCE, null).updateAll();
            Models.get(RecordScheduleModel.class).find().where(RecordScheduleModel.ID.eq(nightly))
                .assign(RecordScheduleModel.ENABLED, false).updateAll();
        }
    }

    /**
     * Restore-to-new beside its original: each fixed host port the host already holds becomes one the host picks
     * itself, a free fixed port stays, and the result and the copy's activity say which ports changed; an in-place
     * (snapshot) restore keeps the record's ports as they were.
     */
    @Test
    void aCopyBesideItsOriginalGetsAFreeHostPortWhereTheFixedOneIsHeld() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            InstanceBackups backups = new InstanceBackups();
            int instanceId = instanceRecord("ports-original", hostId);
            Row original = Models.get(InstanceModel.class).findById(instanceId);
            Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(original));
            Map<String, String> declared = new LinkedHashMap<>();
            declared.put("game", "30410:25565/tcp");
            declared.put("query", "30411:25565/udp");
            settings.put(PublishedPort.FIELD, declared);
            original.set(InstanceModel.SETTINGS, settings);
            Models.get(InstanceModel.class).save(original);
            // The original holds its game port on this host; the query port's number is free.
            PortLedger.claim(hostId, "", 30410, PublishedPort.TCP, InstanceModel.MODEL_ID, instanceId, "original");
            List<Integer> copies = new ArrayList<>();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 0);
            try {
                service.deploy(instanceId);

                // 1. In place, a snapshot restore keeps the record's ports as they were.
                InstanceSnapshots snapshots = new InstanceSnapshots();
                snapshots.restore(snapshots.create(instanceId, "ports"));
                assertThat(PublishedPort.of(InstanceModel.settingsOf(Models.get(InstanceModel.class)
                        .findById(instanceId))))
                    .extracting(PublishedPort::spec).as("step 1: an in-place restore keeps both fixed ports")
                    .containsExactly("30410:25565/tcp", "30411:25565/udp");

                // 2. A copy on the same host: the held game port becomes one the host picks, the free one stays.
                int backupId = backups.backupNow(instanceId, targetId, target);
                InstanceBackups.Restored copy = backups.restoreToNew(backupId, "ports-copy", hostId);
                copies.add(copy.instanceId());
                assertThat(copy.movedPorts()).as("step 2: THE ASSERTION -- the result names the moved port")
                    .containsExactly("game 30410/tcp");
                assertThat(PublishedPort.of(InstanceModel.settingsOf(Models.get(InstanceModel.class)
                        .findById(copy.instanceId()))))
                    .extracting(PublishedPort::spec).as("step 2: game on a free port, query as it was")
                    .containsExactly("25565/tcp", "30411:25565/udp");

                // 3. The copy's history says which ports changed.
                List<RecordedChanges.Recorded> restores = RecordedChanges.withFact(Models.get(InstanceModel.class),
                    copy.instanceId(), HohenheimActivityAction.RESTORED_BACKUP);
                assertThat(restores).as("step 3: the restore is recorded on the copy").isNotEmpty();
                assertThat(String.valueOf(restores.get(0).fact(HohenheimActivityAction.RESTORED_BACKUP)
                        .get(HohenheimActivityAction.MOVED_PORTS_KEY)))
                    .as("step 3: naming the moved port").contains("game 30410/tcp");

                // 4. The original keeps its own fixed ports.
                assertThat(PublishedPort.of(InstanceModel.settingsOf(Models.get(InstanceModel.class)
                        .findById(instanceId))))
                    .extracting(PublishedPort::spec).as("step 4: the original is untouched")
                    .containsExactly("30410:25565/tcp", "30411:25565/udp");

                // 5. (round 2) A copy made by InstanceCopies of the running original, which now holds a fixed MAC, a
                //    plain and a secret variable of its own and a schedule: the held game port is replaced and said,
                //    the MAC the original holds is dropped and said, both variables are carried as they were, and the
                //    schedule is said to stay with the original.
                String mac = "bc:24:11:00:0a:01";
                Map<String, Object> withMac = new LinkedHashMap<>(InstanceModel.settingsOf(
                    Models.get(InstanceModel.class).findById(instanceId)));
                withMac.put(GuestMacAddress.SETTING, mac);
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
                    .assign(InstanceModel.SETTINGS, withMac).bypassBehaviours().updateAll();
                InstanceVariables variables = new InstanceVariables();
                variables.setValue(instanceId, null, "COPY_PLAIN", VariableKind.PLAIN.token(), "carried plainly");
                variables.setValue(instanceId, null, "COPY_SECRET", VariableKind.SECRET.token(),
                    "a fixture secret long enough to keep");
                new RecordSchedules(datasource).armOnce(InstanceModel.MODEL_ID, instanceId, "copy-probe",
                    Instant.parse("2099-01-01T00:00:00Z"), InstanceOperations.BACKUP.id(), null, null);
                InstanceBackups.Restored made = new InstanceCopies().copy(instanceId, "ports-made");
                copies.add(made.instanceId());
                Row madeRow = Models.get(InstanceModel.class).findById(made.instanceId());
                Map<String, String> madeKinds = new LinkedHashMap<>();
                for (Row variable : Models.get(InstanceVariableModel.class).findByInstanceId(made.instanceId())) {
                    madeKinds.put(variable.get(InstanceVariableModel.KEY), variable.get(InstanceVariableModel.KIND));
                }
                assertThat(List.of(made.movedPorts(),
                        PublishedPort.of(InstanceModel.settingsOf(madeRow)).stream().map(PublishedPort::spec).toList(),
                        String.valueOf(GuestMacAddress.of(InstanceModel.settingsOf(madeRow))),
                        variables.ownValuesFor(made.instanceId()), madeKinds,
                        String.valueOf((Object) madeRow.get(InstanceModel.STATUS)),
                        Boolean.TRUE.equals(madeRow.get(InstanceModel.LANDING))))
                    .as("step 5: THE ASSERTION, port replaced, MAC dropped, both variables carried, landed and running")
                    .containsExactly(List.of("game 30410/tcp"), List.of("25565/tcp", "30411:25565/udp"), "null",
                        Map.of("COPY_PLAIN", "carried plainly", "COPY_SECRET", "a fixture secret long enough to keep"),
                        Map.of("COPY_PLAIN", InstanceVariableModel.KIND_PLAIN,
                            "COPY_SECRET", InstanceVariableModel.KIND_SECRET),
                        InstanceModel.STATUS_RUNNING, false);
                assertThat(made.notRestored()).as("step 5: and it says what it gave up or left with the original")
                    .anyMatch(line -> line.startsWith("fixed MAC address " + mac + ": ports-original holds it"))
                    .anyMatch(line -> line.startsWith("1 schedule(s) of the app it was made of"));

                // 6. A copy the daemon fails once its machine exists leaves no record and nothing at the daemon.
                long appsBefore = Models.get(InstanceModel.class).find().count();
                Set<String> workloadsBefore = Set.copyOf(FakeNativeDaemons.daemonOf(hostId).keySet());
                Set<String> volumesBefore = Set.copyOf(FakeNativeDaemons.volumesOf(hostId).keySet());
                FakeNativeDaemons.FAIL_COPY.set(true);
                Throwable failedCopy = catchThrowable(() -> new InstanceCopies().copy(instanceId, "ports-failed"));
                assertThat(List.of(failedCopy != null, Models.get(InstanceModel.class).find().count(),
                        Set.copyOf(FakeNativeDaemons.daemonOf(hostId).keySet()),
                        Set.copyOf(FakeNativeDaemons.volumesOf(hostId).keySet())))
                    .as("step 6: THE ASSERTION, refused, no record, no workload or volume left (%s)", failedCopy)
                    .containsExactly(true, appsBefore, workloadsBefore, volumesBefore);

                // 6b. (round 3) A workload or a data disk volume that holds one of the copy's names before it refuses
                //     the copy naming it, and the take-back removes only what the copy made: the holder is untouched,
                //     the disk the copy made before it is gone, no record stays and no boot finds one to settle.
                FakeNativeDaemons.FakeWorkload source = FakeNativeDaemons.daemonOf(hostId)
                    .get(FakeNativeDaemons.handleOf(instanceId));
                Map<String, FakeNativeDaemons.FakeVolume> hostVolumes = FakeNativeDaemons.volumesOf(hostId);
                for (String device : List.of("data1", "data2")) {
                    FakeNativeDaemons.FakeVolume disk = new FakeNativeDaemons.FakeVolume();
                    disk.sizeGb = 1;
                    disk.data.put("marker", device);
                    hostVolumes.put(FakeNativeDaemons.handleOf(instanceId) + "-copy-" + device, disk);
                    source.disks.put(device, FakeNativeDaemons.handleOf(instanceId) + "-copy-" + device);
                }
                FakeNativeDaemons.FakeWorkload strangerWorkload = new FakeNativeDaemons.FakeWorkload();
                FakeNativeDaemons.FakeVolume strangerVolume = new FakeNativeDaemons.FakeVolume();
                for (String held : List.of("workload", "volume")) {
                    String[] handle = new String[1];
                    FakeNativeDaemons.BEFORE_COPY.set(spec -> {
                        handle[0] = spec.handle();
                        if ("workload".equals(held)) {
                            FakeNativeDaemons.daemonOf(hostId).put(spec.handle(), strangerWorkload);
                        } else {
                            hostVolumes.put(spec.handle() + "-data2", strangerVolume);
                        }
                    });
                    long appsBeforeHeld = Models.get(InstanceModel.class).find().count();
                    Throwable refusedCopy = catchThrowable(() -> new InstanceCopies().copy(instanceId, "ports-held"));
                    InstanceService.recoverInterrupted();
                    assertThat(List.of(violationKeys(refusedCopy),
                            String.valueOf(((Violations) refusedCopy).all().getFirst().message().args().get("reason"))
                                .contains("already exists"),
                            Models.get(InstanceModel.class).find().count(),
                            FakeNativeDaemons.daemonOf(hostId).get(handle[0]) == ("workload".equals(held)
                                ? strangerWorkload : null),
                            hostVolumes.get(handle[0] + "-data2") == ("volume".equals(held) ? strangerVolume : null),
                            hostVolumes.containsKey(handle[0] + "-data1")))
                        .as("step 6b (a %s holds its name): THE ASSERTION, refused naming it, no record, the holder"
                            + " untouched, what the copy made gone", held)
                        .containsExactly("instance_copy_failed ", true, appsBeforeHeld, true, true, false);
                    FakeNativeDaemons.daemonOf(hostId).remove(handle[0]);
                    hostVolumes.remove(handle[0] + "-data2");
                }
                source.disks.clear();
                hostVolumes.keySet().removeIf(name -> name.startsWith(FakeNativeDaemons.handleOf(instanceId)
                    + "-copy-"));

                // 7. A restart of Hohenheim cuts off the making of a new app, a copy's and a restore-to-new's: the
                //    boot settle takes each back whole, its record and its workload at the daemon, the copy's by what
                //    it noted it made.
                String[] noted = new String[1];
                FakeNativeDaemons.DURING_COPY.set(() -> noted[0] = Models.get(InstanceModel.class).find().noCache()
                    .where(InstanceModel.NAME.eq("ports-cut-copy")).first().get(InstanceModel.LANDING_MADE));
                int cutCopy = new InstanceCopies().copy(instanceId, "ports-cut-copy").instanceId();
                int cutRestore = backups.restoreToNew(backupId, "ports-cut-restore", hostId).instanceId();
                assertThat(noted[0]).as("step 7: the copy noted its workload before the daemon made it")
                    .contains(FakeNativeDaemons.handleOf(cutCopy));
                leftHalfMade(cutCopy, noted[0]);
                leftHalfMade(cutRestore, null);
                InstanceService.recoverInterrupted();
                for (int cut : List.of(cutCopy, cutRestore)) {
                    assertThat(List.of(Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(cut)).count(),
                            FakeNativeDaemons.daemonOf(hostId).containsKey(FakeNativeDaemons.handleOf(cut))))
                        .as("step 7: THE ASSERTION, the half-made app %s is taken back at boot", cut)
                        .containsExactly(0L, false);
                }
            } finally {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 7);
                copies.forEach(service::destroy);
                service.destroy(instanceId);
            }
        });
    }

    /**
     * A copy decides its storage pool where it lands (InstancePlacement.poolOnArrival): on its own server and on one
     * holding the pool it keeps it; on a server whose Incus lacks it, it lands on that server's default pool, the
     * setting is cleared and the outcome says which pool it was and which it is now.
     */
    @Test
    void aCopyOnAServerWithoutItsPoolLandsOnThatServersDefaultPool() throws Exception {
        try (FakeIncusSocket lacking = FakeIncusSocket.start(); FakeIncusSocket holding = FakeIncusSocket.start()) {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            InstanceBackups backups = new InstanceBackups();
            // The pool is chosen when the machine is made: a later write changing it is refused.
            Row original = Models.get(InstanceModel.class).createEmptyRow();
            original.set(InstanceModel.NAME, "pool-original");
            original.set(InstanceModel.KIND, FakeNativeDaemons.FakeNativeKind.ID.toString());
            original.set(InstanceModel.SETTINGS, Map.of("image", "fake/image",
                GuestStoragePool.SETTING, FakeIncusTransport.SECOND_POOL));
            original.set(InstanceModel.HOST_ID, hostId);
            Models.get(InstanceModel.class).save(original);
            int instanceId = original.get(InstanceModel.ID);
            List<Integer> copies = new ArrayList<>();
            List<Integer> servers = new ArrayList<>();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 0);
            try {
                lacking.daemon.secondPoolHeld = false;
                int lackingId = incusServerAt("pool-lacking-" + McpCalls.letters(), lacking.url());
                int holdingId = incusServerAt("pool-holding-" + McpCalls.letters(), holding.url());
                servers.add(lackingId);
                servers.add(holdingId);
                service.deploy(instanceId);
                int backupId = backups.backupNow(instanceId, targetId, target);

                // 1. Onto a server whose Incus lacks the pool: the copy lands on that server's default pool, the
                //    setting is cleared, and the outcome names the pool it was and the one it is now.
                InstanceBackups.Restored moved = backups.restoreToNew(backupId, "pool-moved", lackingId);
                copies.add(moved.instanceId());
                assertThat(moved.poolMoved()).as("step 1: the outcome says the pool changed").isNotNull();
                assertThat(moved.poolMoved().key()).as("step 1: in its own words")
                    .isEqualTo("storage_pool_on_arrival");
                assertThat(say(moved.poolMoved())).as("step 1: naming the pool it was and the one it is now")
                    .contains(FakeIncusTransport.SECOND_POOL).contains("default-pool");
                assertThat(InstanceModel.settingsOf(Models.get(InstanceModel.class).findById(moved.instanceId())))
                    .as("step 1: the copy's setting is cleared").doesNotContainKey(GuestStoragePool.SETTING);
                assertThat(FakeNativeDaemons.daemonOf(lackingId).get(FakeNativeDaemons.handleOf(moved.instanceId()))
                    .storagePool).as("step 1: imported naming no pool, so on the daemon's default").isNull();

                // 2. Onto a server holding the pool: kept, and nothing said.
                InstanceBackups.Restored kept = backups.restoreToNew(backupId, "pool-kept", holdingId);
                copies.add(kept.instanceId());
                assertThat(kept.poolMoved()).as("step 2: nothing to say").isNull();
                assertThat(GuestStoragePool.declaredIn(InstanceModel.settingsOf(Models.get(InstanceModel.class)
                        .findById(kept.instanceId())))).as("step 2: the pool is kept")
                    .isEqualTo(FakeIncusTransport.SECOND_POOL);

                // 3. Onto its own server the named pool stays required: kept, never cleared on a guess.
                InstanceBackups.Restored beside = backups.restoreToNew(backupId, "pool-beside", hostId);
                copies.add(beside.instanceId());
                assertThat(beside.poolMoved()).as("step 3: nothing to say").isNull();
                assertThat(GuestStoragePool.declaredIn(InstanceModel.settingsOf(Models.get(InstanceModel.class)
                        .findById(beside.instanceId())))).as("step 3: the pool is kept on its own server")
                    .isEqualTo(FakeIncusTransport.SECOND_POOL);
            } finally {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 7);
                copies.forEach(service::destroy);
                service.destroy(instanceId);
                servers.forEach(HostFixtures::remove);
            }
        });
        }
    }

    /** @return an admitted Incus server whose daemon answers at {@code url} */
    private static int incusServerAt(String name, String url) {
        int id = HostFixtures.admittedIncusHost(name);
        Row server = Models.get(HostModel.class).findById(id);
        server.set(HostModel.MODE, HostModel.MODE_LOCAL);
        server.set(HostModel.INCUS_URL, url);
        Models.get(HostModel.class).save(server);
        return id;
    }

    /**
     * A machine backed up with install media in its drive imports only where that ISO exists, so the backup names its
     * media and a host that lacks them is refused by name, in the pick and in the write; without the media the same
     * host takes the restore.
     */
    @Test
    void aBackupWithInstallMediaRestoresOnlyWhereTheMediaAre() throws Exception {
        try (FakeIncusSocket holding = FakeIncusSocket.start(); FakeIncusSocket lacking = FakeIncusSocket.start()) {
            holding.daemon.customVolumes.put("alpine.iso", Map.of("name", "alpine.iso", "content_type", "iso"));
            Db.run(datasource, () -> {
                InstanceService service = new InstanceService();
                InstanceBackups backups = new InstanceBackups();
                int instanceId = instanceRecord("backup-with-media", hostId);
                service.deploy(instanceId);
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 0);
                Row drive = Models.get(InstanceDeviceModel.class).createEmptyRow();
                drive.set(InstanceDeviceModel.INSTANCE_ID, instanceId);
                drive.set(InstanceDeviceModel.TYPE, InstanceDeviceModel.TYPE_CDROM);
                drive.set(InstanceDeviceModel.NAME, "cdrom2");
                drive.set(InstanceDeviceModel.SOURCE_MEDIA, "alpine.iso");
                Models.get(InstanceDeviceModel.class).save(drive);
                // The workload holds the drive too, under a name no derivation would pick: an import keeps it.
                FakeNativeDaemons.daemonOf(hostId).get(FakeNativeDaemons.handleOf(instanceId)).cdroms
                    .put("cdrom2", "alpine.iso");
                List<Integer> restored = new ArrayList<>();
                int holdingId = HostFixtures.admittedIncusHost("media-holding-host");
                int lackingId = HostFixtures.admittedIncusHost("media-lacking-host");
                Models.get(HostModel.class).find().where(HostModel.ID.eq(holdingId))
                    .assign(HostModel.INCUS_URL, holding.url()).updateAll();
                Models.get(HostModel.class).find().where(HostModel.ID.eq(lackingId))
                    .assign(HostModel.INCUS_URL, lacking.url()).updateAll();
                try {
                    // 1. The backup names the ISO in the machine's drive on its row.
                    int withMedia = backups.backupNow(instanceId, targetId, target);
                    Row backup = Models.get(InstanceBackupModel.class).findById(withMedia);
                    assertThat(RawValues.map((Object) backup.get(InstanceBackupModel.SUMMARY)).get("install_media"))
                        .as("step 1: the backup names its install media").isEqualTo(List.of("alpine.iso"));

                    // 2. The restore pick offers the host holding the ISO and refuses the other by name, saying what
                    //    to do about it.
                    Map<Integer, InstanceBackups.Destination> picks = destinationsById(backup);
                    assertThat(picks.get(holdingId).refusal()).as("step 2: the host holding the ISO is offered")
                        .isNull();
                    assertThat(picks.get(lackingId).refusal()).as("step 2: the host without it is refused")
                        .isNotNull().extracting(Microcopy::key).isEqualTo("restore_install_media_missing");
                    assertThat(ApiSupport.shippedText(picks.get(lackingId).refusal()))
                        .as("step 2: naming the ISO and the way out")
                        .contains("alpine.iso").contains("media-lacking-host").contains("Detach");

                    // 3. The write refuses the same host with the same words, and creates nothing.
                    long instancesBefore = Models.get(InstanceModel.class).find().count();
                    assertThat(violationKeys(catchThrowable(() -> backups.restoreToNew(withMedia, "media-copy",
                            lackingId))))
                        .as("step 3: the restore onto the host without the ISO is refused by name")
                        .isEqualTo("restore_install_media_missing ");
                    assertThat(Models.get(InstanceModel.class).find().count())
                        .as("step 3: no instance record was created").isEqualTo(instancesBefore);

                    // 4. Onto the host that holds the ISO the restore imports the machine WITH its drive, and the new
                    //    record has the device row for it under the name the daemon holds it, so its Devices tab
                    //    shows what the machine carries and the deploy's reconcile adds no second drive.
                    int copyId = backups.restoreToNew(withMedia, "media-copy", holdingId).instanceId();
                    restored.add(copyId);
                    assertThat(Models.get(InstanceDeviceModel.class).find()
                            .where(InstanceDeviceModel.INSTANCE_ID.eq(copyId)).all())
                        .as("step 4: the restored record has the drive's row").singleElement().satisfies(row -> {
                            assertThat((String) row.get(InstanceDeviceModel.NAME)).isEqualTo("cdrom2");
                            assertThat((String) row.get(InstanceDeviceModel.TYPE))
                                .isEqualTo(InstanceDeviceModel.TYPE_CDROM);
                            assertThat((String) row.get(InstanceDeviceModel.SOURCE_MEDIA)).isEqualTo("alpine.iso");
                        });
                    assertThat(FakeNativeDaemons.daemonOf(holdingId).get(FakeNativeDaemons.handleOf(copyId)).cdroms)
                        .as("step 4: and the restored machine holds that one drive").containsExactly(
                            Map.entry("cdrom2", "alpine.iso"));

                    // 5. With the ISO out of the drive, a new backup names no media and that host takes it.
                    Models.get(InstanceDeviceModel.class).delete(drive.get(InstanceDeviceModel.ID));
                    FakeNativeDaemons.daemonOf(hostId).get(FakeNativeDaemons.handleOf(instanceId)).cdroms.clear();
                    Row without = Models.get(InstanceBackupModel.class)
                        .findById(backups.backupNow(instanceId, targetId, target));
                    assertThat(RawValues.map((Object) without.get(InstanceBackupModel.SUMMARY)).get("install_media"))
                        .as("step 5: a backup without media names none").isEqualTo(List.of());
                    assertThat(destinationsById(without).get(lackingId).refusal())
                        .as("step 5: so the host without the ISO is offered").isNull();
                } finally {
                    Models.get(InstanceDeviceModel.class).find().where(InstanceDeviceModel.INSTANCE_ID.eq(instanceId))
                        .all().forEach(row -> Models.get(InstanceDeviceModel.class).delete(row.get(InstanceDeviceModel.ID)));
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 7);
                    restored.forEach(service::destroy);
                    service.destroy(instanceId);
                    HostFixtures.remove(holdingId);
                    HostFixtures.remove(lackingId);
                }
            });
        }
    }

    /**
     * An imported export brings every device its definition carries: an extra network interface gets its device row
     * on the new record from the same read that lands install media, and a data disk comes back with its contents on
     * a volume of the new record's own naming, counted at its size by the capacity check. A backup an older build
     * wrote (its export names the disk, nothing carries the volume) still holds the restore in error by name.
     */
    @Test
    void aRestoredMachineGetsEachDeviceItsExportCarriesAndItsDataDisksWithTheirContents() throws Exception {
        try (FakeIncusSocket landing = FakeIncusSocket.start()) {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            InstanceBackups backups = new InstanceBackups();
            int instanceId = instanceRecord("backup-with-nic", hostId);
            service.deploy(instanceId);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 0);
            Row nic = Models.get(InstanceDeviceModel.class).createEmptyRow();
            nic.set(InstanceDeviceModel.INSTANCE_ID, instanceId);
            nic.set(InstanceDeviceModel.TYPE, InstanceDeviceModel.TYPE_NIC);
            nic.set(InstanceDeviceModel.NAME, "eth1");
            Models.get(InstanceDeviceModel.class).save(nic);
            FakeNativeDaemons.FakeWorkload source = FakeNativeDaemons.daemonOf(hostId)
                .get(FakeNativeDaemons.handleOf(instanceId));
            source.nics.add("eth1");
            Map<String, FakeNativeDaemons.FakeVolume> sourceVolumes = FakeNativeDaemons.volumesOf(hostId);
            Set<Integer> restored = new LinkedHashSet<>();
            int landingId = HostFixtures.admittedIncusHost("device-landing-host");
            Models.get(HostModel.class).find().where(HostModel.ID.eq(landingId))
                .assign(HostModel.INCUS_URL, landing.url()).updateAll();
            try {
                // 1. The restored record has the interface's row under the name the daemon holds it by. The landing
                //    host never held one of this controller's extra interfaces, so the bridge they sit on does not
                //    exist there: the restore ensures it before the import, as attach and deploy do.
                assertThat(FakeNativeDaemons.EXTRA_BRIDGES).as("step 1: the landing host has no extra bridge yet")
                    .doesNotContain("device-landing-host");
                int withNic = backups.backupNow(instanceId, targetId, target);
                int copyId = backups.restoreToNew(withNic, "nic-copy", landingId).instanceId();
                restored.add(copyId);
                assertThat(FakeNativeDaemons.EXTRA_BRIDGES).as("step 1: the restore ensured the bridge first")
                    .contains("device-landing-host");
                assertThat(Models.get(InstanceDeviceModel.class).find()
                        .where(InstanceDeviceModel.INSTANCE_ID.eq(copyId)).all())
                    .as("step 1: the restored record has the interface's row").singleElement().satisfies(row -> {
                        assertThat((String) row.get(InstanceDeviceModel.NAME)).isEqualTo("eth1");
                        assertThat((String) row.get(InstanceDeviceModel.TYPE)).isEqualTo(InstanceDeviceModel.TYPE_NIC);
                    });
                assertThat(FakeNativeDaemons.daemonOf(landingId).get(FakeNativeDaemons.handleOf(copyId)).nics)
                    .as("step 1: and the restored machine holds that one interface").containsExactly("eth1");

                // 2. A data disk travels with the backup: the restored machine's disk is a volume of its own holding
                //    what the source's held, attributed to the new record, and the record has the disk's row at the
                //    captured size.
                FakeNativeDaemons.FakeVolume disk = new FakeNativeDaemons.FakeVolume();
                disk.data.put("marker", "disk-v1");
                disk.sizeGb = 3;
                sourceVolumes.put("source-data1", disk);
                source.disks.put("data1", "source-data1");
                int withDisk = backups.backupNow(instanceId, targetId, target);
                int diskCopyId = backups.restoreToNew(withDisk, "disk-copy", landingId).instanceId();
                restored.add(diskCopyId);
                FakeNativeDaemons.FakeWorkload diskCopy = FakeNativeDaemons.daemonOf(landingId)
                    .get(FakeNativeDaemons.handleOf(diskCopyId));
                String copyVolume = FakeNativeDaemons.handleOf(diskCopyId) + "-data1";
                assertThat(diskCopy.disks).as("step 2: the restored disk points at a volume of the copy's own naming")
                    .containsExactly(Map.entry("data1", copyVolume));
                assertThat(FakeNativeDaemons.volumesOf(landingId).get(copyVolume))
                    .as("step 2: that volume holds the source disk's contents, owned by the copy").satisfies(volume -> {
                        assertThat(volume.data).containsEntry("marker", "disk-v1");
                        assertThat(volume.ownerId).isEqualTo(diskCopy.ownerId);
                    });
                assertThat(Models.get(InstanceDeviceModel.class).find()
                        .where(InstanceDeviceModel.INSTANCE_ID.eq(diskCopyId))
                        .where(InstanceDeviceModel.TYPE.eq(InstanceDeviceModel.TYPE_DISK)).all())
                    .as("step 2: the copy has the disk's row at the captured size").singleElement().satisfies(row -> {
                        assertThat((String) row.get(InstanceDeviceModel.NAME)).isEqualTo("data1");
                        assertThat((Integer) row.get(InstanceDeviceModel.SIZE_GB)).isEqualTo(3);
                    });
                assertThat(RawValues.map((Object) Models.get(InstanceBackupModel.class).findById(withDisk)
                        .get(InstanceBackupModel.SUMMARY)).get("disks"))
                    .as("step 2: the backup row names the disk it carries").isEqualTo(List.of("data1"));

                // 3. Capacity counts the disk at its declared size, not its archive's: a landing pool of 2 GiB holds
                //    the export but not a 3 GB disk, and the restore is refused before any record exists.
                landing.daemon.poolTotalBytes = 2L * 1024 * 1024 * 1024;
                long beforeFull = Models.get(InstanceModel.class).find().count();
                Throwable full = catchThrowable(() -> restored.add(
                    backups.restoreToNew(withDisk, "disk-full", landingId).instanceId()));
                landing.daemon.poolTotalBytes = 100L * 1024 * 1024 * 1024;
                assertThat(full).as("step 3: the restore is refused").isInstanceOf(Violations.class);
                assertThat(((Violations) full).all()).as("step 3: for capacity").anySatisfy(violation ->
                    assertThat(violation.message().key()).isEqualTo("restore_capacity"));
                assertThat(Models.get(InstanceModel.class).find().count()).as("step 3: and nothing was created")
                    .isEqualTo(beforeFull);

                // 3b. The same refusal through the operation: its background run ends REFUSED in the same words, and
                //     once the pool has room the dialog's submit, asked again, runs the restore.
                Row diskBackup = Models.get(InstanceBackupModel.class).findById(withDisk);
                landing.daemon.poolTotalBytes = 2L * 1024 * 1024 * 1024;
                OperationRun noRoom = restoreRun(restoreRequest(diskBackup)
                    .form(Map.of("host", String.valueOf(landingId))), "step 3b");
                assertThat(noRoom.status()).as("step 3b: the operation's run is refused").isEqualTo(
                    OperationRunStatus.REFUSED);
                assertThat(noRoom.outcome()).as("step 3b: for capacity").isNotNull()
                    .extracting(Microcopy::key).isEqualTo("restore_capacity");
                landing.daemon.poolTotalBytes = 100L * 1024 * 1024 * 1024;
                int retried = restoredInstance(restoreRun(restoreRequest(diskBackup)
                    .form(Map.of("host", String.valueOf(landingId))), "step 3b"), "step 3b");
                restored.add(retried);
                assertThat((Integer) Models.get(InstanceModel.class).findById(retried)
                        .get(InstanceModel.HOST_ID))
                    .as("step 3b: asked again, the restore ran").isEqualTo(landingId);

                // 4. A backup an older build wrote names the disk but carries no volume: the restore is refused naming
                //    the disk, and it leaves no half-made record (one in error offered Restart) and no volume behind.
                FakeNativeDaemons.EXPORTS_DISKS.set(false);
                int legacy = backups.backupNow(instanceId, targetId, target);
                FakeNativeDaemons.EXPORTS_DISKS.set(true);
                long before = Models.get(InstanceModel.class).find().count();
                Set<String> volumesBefore = Set.copyOf(FakeNativeDaemons.volumesOf(landingId).keySet());
                Throwable refused = catchThrowable(() -> restored.add(
                    backups.restoreToNew(legacy, "legacy-copy", landingId).instanceId()));
                Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq("legacy-copy")).all()
                    .forEach(row -> restored.add(row.get(InstanceModel.ID)));
                assertThat(refused).as("step 4: the restore is refused").isInstanceOf(Violations.class);
                assertThat(((Violations) refused).all()).as("step 4: naming the data disk").anySatisfy(violation ->
                    assertThat(ApiSupport.shippedText(violation.message())).contains("data1"));
                assertThat(Models.get(InstanceModel.class).find().count())
                    .as("step 4: the failed restore leaves no record behind").isEqualTo(before);
                assertThat(FakeNativeDaemons.volumesOf(landingId).keySet())
                    .as("step 4: nor a volume it landed").isEqualTo(volumesBefore);

                // 5. (G4) A restore to a new app takes itself back by what it noted it made: a workload or a data
                //    disk volume that holds one of its names refuses the restore naming it, the holder is untouched,
                //    the disk it landed before it is gone and no record stays (the ordinary destroy used to remove the
                //    workload at its handle).
                FakeNativeDaemons.FakeVolume second = new FakeNativeDaemons.FakeVolume();
                second.data.put("marker", "disk-2");
                second.sizeGb = 1;
                sourceVolumes.put("source-data2", second);
                source.disks.put("data2", "source-data2");
                int twoDisks = backups.backupNow(instanceId, targetId, target);
                FakeNativeDaemons.FakeWorkload strangerWorkload = new FakeNativeDaemons.FakeWorkload();
                FakeNativeDaemons.FakeVolume strangerVolume = new FakeNativeDaemons.FakeVolume();
                Map<String, FakeNativeDaemons.FakeVolume> landingVolumes = FakeNativeDaemons.volumesOf(landingId);
                for (String held : List.of("workload", "volume")) {
                    String[] handle = new String[1];
                    FakeNativeDaemons.BEFORE_LANDING.set(spec -> {
                        handle[0] = spec.handle();
                        if ("workload".equals(held)) {
                            FakeNativeDaemons.daemonOf(landingId).put(spec.handle(), strangerWorkload);
                        } else {
                            landingVolumes.put(spec.handle() + "-data2", strangerVolume);
                        }
                    });
                    long appsBeforeHeld = Models.get(InstanceModel.class).find().count();
                    Throwable refusedRestore = catchThrowable(() -> backups.restoreToNew(twoDisks, "held-restore",
                        landingId));
                    InstanceService.recoverInterrupted();
                    assertThat(List.of(violationKeys(refusedRestore),
                            String.valueOf(refusedRestore instanceof Violations violations
                                ? violations.all().getFirst().message().args().get("reason") : refusedRestore)
                                .contains("already exists"),
                            Models.get(InstanceModel.class).find().count(),
                            handle[0] != null && FakeNativeDaemons.daemonOf(landingId).get(handle[0])
                                == ("workload".equals(held) ? strangerWorkload : null),
                            handle[0] != null && landingVolumes.get(handle[0] + "-data2")
                                == ("volume".equals(held) ? strangerVolume : null),
                            handle[0] != null && landingVolumes.containsKey(handle[0] + "-data1")))
                        .as("step 5 (a %s holds its name): THE ASSERTION, refused naming it, no record, the holder"
                            + " untouched, what the restore made gone (%s)", held, refusedRestore)
                        .containsExactly("instance_restore_failed ", true, appsBeforeHeld, true, true, false);
                    if (handle[0] != null) {
                        FakeNativeDaemons.daemonOf(landingId).remove(handle[0]);
                        landingVolumes.remove(handle[0] + "-data2");
                    }
                }
            } finally {
                FakeNativeDaemons.EXPORTS_DISKS.set(true);
                FakeNativeDaemons.EXTRA_BRIDGES.remove("device-landing-host");
                source.disks.clear();
                source.nics.clear();
                sourceVolumes.remove("source-data1");
                sourceVolumes.remove("source-data2");
                Models.get(InstanceDeviceModel.class).find().where(InstanceDeviceModel.INSTANCE_ID.eq(instanceId))
                    .all().forEach(row -> Models.get(InstanceDeviceModel.class).delete(row.get(InstanceDeviceModel.ID)));
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 7);
                // Every record a restore created on the landing host, a held one included, so a failed step reports
                // its own assertion rather than the host's in-use refusal.
                Models.get(InstanceModel.class).find().where(InstanceModel.HOST_ID.eq(landingId)).all()
                    .forEach(row -> restored.add(row.get(InstanceModel.ID)));
                restored.forEach(service::destroy);
                service.destroy(instanceId);
                HostFixtures.remove(landingId);
            }
        });
        }
    }

    private static Map<Integer, InstanceBackups.Destination> destinationsById(Row backup) {
        Map<Integer, InstanceBackups.Destination> byId = new HashMap<>();
        InstanceBackups.destinationsFor(backup).forEach(destination -> byId.put(destination.serverId(), destination));
        return byId;
    }

    private static OperationRequest<Row, ?, ?> restoreRequest(Row backup) {
        return OperationRequest.of(InstanceBackupOperations.RESTORE_BACKUP, CmsPlacementSurface.ADMIN_ACTION)
            .caller(TenantConduits.operator()).subjects(List.of(backup));
    }

    /** An operator's restore asked through its operation, waited until its background run ended. */
    private static OperationRun restoreRun(OperationRequest<Row, ?, ?> request, String step) {
        return restoreRun(request, TenantConduits.operator(), step);
    }

    /**
     * A restore asked through its operation, waited until its background run ended.
     *
     * AIDEV-NOTE: the run is read as {@code caller}, the request's own caller: a run is read by its starter alone
     * unless its subject declares readers, and backups and instances declare none, so an operator never sees a
     * tenant's run.
     */
    private static OperationRun restoreRun(OperationRequest<Row, ?, ?> request, AccessContext caller, String step) {
        Long run = OperationPipeline.invoke(request).run();
        assertThat(run).as(step + ": the restore is a background run").isNotNull();
        return RunWaits.ended(run, caller, step);
    }

    /** The instance an operator's succeeded restore-to-new run made. */
    private static int restoredInstance(OperationRun run, String step) {
        return restoredInstance(run, TenantConduits.operator(), step);
    }

    /**
     * The instance a succeeded restore-to-new run made: the one record its finished step names, read as the newest;
     * {@code caller} started the run, so it is the one who reads it.
     */
    private static int restoredInstance(OperationRun run, AccessContext caller, String step) {
        assertThat(run.status()).as(step + ": the restore run succeeded (%s)", run.outcome())
            .isEqualTo(OperationRunStatus.SUCCEEDED);
        assertThat(OperationRuns.recentFor(InstanceOperations.INSTANCE, String.valueOf(newestInstanceId()), 5,
                caller)).extracting(OperationRun::id)
            .as(step + ": the run is attached to the instance it made").contains(run.id());
        return newestInstanceId();
    }

    private static int newestInstanceId() {
        return Models.get(InstanceModel.class).find().orderBy(InstanceModel.ID, SortOrder.DESC).first()
            .get(InstanceModel.ID);
    }

    /** Restore-to-new as the tenant, its form left blank as a tenant's offers nothing. */
    private static OperationRequest<Row, ?, ?> tenantRestore(Row backup, AccessContext tenant) {
        return OperationRequest.of(InstanceBackupOperations.RESTORE_BACKUP, CmsPlacementSurface.ADMIN_ACTION)
            .caller(tenant).subjects(List.of(backup)).form(Map.of());
    }

    private static OperationRequest<Row, ?, ?> inPlaceRequest(Row backup, AccessContext caller) {
        return OperationRequest.of(InstanceBackupOperations.RESTORE_BACKUP_IN_PLACE, CmsPlacementSurface.ADMIN_ACTION)
            .caller(caller).subjects(List.of(backup));
    }

    /** A temp file holding {@code content} in the fake daemon's export or disk format. */
    private static Path fakeFile(String prefix, String content) {
        try {
            Path file = Files.createTempFile(prefix, ".fake");
            Files.writeString(file, content);
            return file;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The refusal a root's judgement gives a backup a size lowered since cannot hold, as IncusDeviceLane words it. */
    private static Violations rootRestoreBelow() {
        return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("root_disk_restore_below")
            .withArg("used", 3L << 30).withArg("size", 2L << 30).withArg("smallest", 4L << 30));
    }

    /**
     * Does what an in-place restore of the machine does up to {@code cut} and no further, as a process death leaves
     * it: the machine and its data disks hold "before", the app is stopped, the way back is kept, then the replace
     * runs to its cut ({@link FakeNativeDaemons#CUT_OFF_AFTER}); "nothing" stops before the way back is kept, "way
     * back" before the replace.
     *
     * @return the way back's name
     */
    private static String cutOffRestore(NativeSnapshotSupport support, InstanceSpec spec,
                                        FakeNativeDaemons.FakeWorkload machine,
                                        Map<String, FakeNativeDaemons.FakeVolume> volumes, String cut, Path export,
                                        Map<String, Path> disks, List<String> standIn) {
        machine.data.clear();
        machine.data.put("note", "before");
        for (String device : disks.keySet()) {
            Map<String, String> data = volumes.get(spec.handle() + "-" + device).data;
            data.clear();
            data.put("marker", device + "-before");
        }
        machine.running = false;
        String wayBack = "hib-restore-cut-" + cut.replace(' ', '-');
        try {
            if ("nothing".equals(cut)) {
                return wayBack;
            }
            support.keepWayBack(spec, wayBack);
            if (!"way back".equals(cut)) {
                FakeNativeDaemons.CUT_OFF_AFTER.set(cut);
                support.replaceFromBackup(spec, export, disks, false, standInNotes(standIn));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return wayBack;
    }

    /** Puts back by hand a way back a boot settle could not, and removes it, as an operator would. */
    private static void putBackByHand(NativeSnapshotSupport support, InstanceSpec spec, String wayBack) {
        try {
            support.returnTo(spec, wayBack);
            support.forgetWayBack(spec, wayBack);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Notes a replace's stand-in into {@code lines} as the restore's journal keeps them ("standin HANDLE",
     * "standin_volume NAME"), withdrawn once removed.
     */
    private static LandingSupport.Made standInNotes(List<String> lines) {
        return new LandingSupport.Made() {
            @Override
            public void workload(String handle) {
                lines.add("standin " + handle);
            }

            @Override
            public void volume(LandingSupport.MadeVolume volume) {
                lines.add("standin_volume " + volume.name());
            }

            @Override
            public void notWorkload(String handle) {
                lines.remove("standin " + handle);
            }

            @Override
            public void notVolume(LandingSupport.MadeVolume volume) {
                lines.remove("standin_volume " + volume.name());
            }
        };
    }

    /** @return the restore's journal: the folder's line, then what the stand-in left noted */
    private static String journalOf(String folderJournal, List<String> standIn) {
        List<String> lines = new ArrayList<>();
        if (!folderJournal.isEmpty()) {
            lines.add(folderJournal);
        }
        lines.addAll(standIn);
        return String.join("\n", lines);
    }

    /**
     * Does what an in-place restore does to the machine's folder up to {@code cut}: from "way back" on its rollback
     * snapshot is taken and written to the journal, and once the replace began the folder holds the backup's file.
     *
     * @return the restore's journal as the restore wrote it, empty when nothing was taken
     */
    private static String cutOffFolder(int instanceId, String serverName, Path home, String cut) {
        write(home.resolve("notes.txt"), "home-before");
        if ("nothing".equals(cut)) {
            return "";
        }
        InstanceVolumes.RollbackPoint point = InstanceVolumes.RollbackPoint.plan(instanceId, serverName,
            List.of("home"));
        point.takeCopies();
        String journal = "folder home " + point.snapshots().get("home");
        if (!"way back".equals(cut)) {
            write(home.resolve("notes.txt"), "home-backup");
        }
        return journal;
    }

    /** @return whether the folder's rollback snapshot the journal names is still on its host */
    private static boolean folderSnapshotKept(FakeHostVolumes storage, String serverName, String journal) {
        return !journal.isEmpty() && Files.isDirectory(storage.directoryOf(serverName,
            journal.substring("folder home ".length())));
    }

    /** Leaves the record as a process that died in the middle of an in-place restore left it, its journal so. */
    private static void leftByADeadRestore(int instanceId, String wayBack, int backupBefore, String journal) {
        leftRestoring(instanceId, InstanceModel.STATUS_RESTORING, wayBack, backupBefore, journal);
    }

    /**
     * Leaves the record as a process that died after its in-place restore handed the running machine back stopped
     * and before it started it again.
     */
    private static void leftHandedBack(int instanceId, String wayBack, int backupBefore) {
        leftRestoring(instanceId, InstanceModel.STATUS_STOPPED, wayBack, backupBefore, "");
    }

    private static void leftRestoring(int instanceId, String status, String wayBack, int backupBefore,
                                      String journal) {
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
            .assign(InstanceModel.STATUS, status)
            .assign(InstanceModel.RESTORE_WAY_BACK, wayBack)
            .assign(InstanceModel.RESTORE_SETTLED, InstanceModel.STATUS_STOPPED)
            .assign(InstanceModel.RESTORE_RESTART, true)
            .assign(InstanceModel.RESTORE_BACKUP_ID, backupBefore)
            .assign(InstanceModel.RESTORE_PUT_BACK, false)
            .assign(InstanceModel.RESTORE_MADE, journal)
            .assign(InstanceModel.UPDATED_AT, Instant.parse("2020-01-01T00:00:00Z")).bypassBehaviours().updateAll();
    }

    /** Leaves a new app half made, as a process that died while a restore or a copy was landing it left it. */
    private static void leftHalfMade(int instanceId, String journal) {
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
            .assign(InstanceModel.STATUS, InstanceModel.STATUS_RESTORING)
            .assign(InstanceModel.LANDING, true)
            .assign(InstanceModel.LANDING_MADE, journal)
            .assign(InstanceModel.UPDATED_AT, Instant.parse("2020-01-01T00:00:00Z")).bypassBehaviours().updateAll();
    }

    /** Dates the record's last write before this process, as one an earlier process wrote. */
    private static void backdate(int instanceId) {
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
            .assign(InstanceModel.UPDATED_AT, Instant.parse("2020-01-01T00:00:00Z")).bypassBehaviours().updateAll();
    }

    /** The record as stored now, past any cache. */
    private static Row freshRow(int instanceId) {
        return Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(instanceId)).first();
    }

    /** @return the archive read back whole ({@link BackupArchive#readBack}) under this lane's keyring */
    private static String readBack(Path archive) {
        try {
            return BackupArchive.readBack(archive, BackupKeys.of(FieldEncryption.requireKeyring()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static long backupCountOf(int instanceId) {
        return Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.INSTANCE_ID.eq(instanceId))
            .count();
    }

    /** Write a file of a fake host volume or of a restore's copy, as its writer would, its folder made first. */
    private static void write(Path file, String content) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** @return every file in a backup's staging folder below {@code root}, relative to it, in name order */
    private static List<String> filesUnder(Path root) {
        return relativeFiles(root, name -> name.startsWith("backup-"));
    }

    /** @return every partial object on the storage at {@code root}, relative to it, in name order */
    private static List<String> partialsUnder(Path root) {
        return relativeFiles(root, name -> name.endsWith(BackupStorages.PARTIAL_SUFFIX));
    }

    private static List<String> relativeFiles(Path root, java.util.function.Predicate<String> kept) {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile).map(file -> root.relativize(file).toString()).filter(kept)
                .sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Rewrites a backup's archive with its manifest as the first entry, as every archive before RA1 was written, and
     * records the hash it has then.
     */
    private static void manifestFirst(int backupId) {
        Path archive = targetRoot.resolve((String) Models.get(InstanceBackupModel.class).findById(backupId)
            .get(InstanceBackupModel.REMOTE_KEY));
        BackupKeys keys = BackupKeys.of(FieldEncryption.requireKeyring());
        try {
            Path work = Files.createTempDirectory("hh-manifest-first");
            BackupArchive.Opened opened = BackupArchive.openVerified(archive, work, keys);
            Path rewritten = work.resolve("rewritten.hib");
            BackupCipher.encryptWriting(BackupArchive.MAGIC, rewritten, keys, plain -> {
                try (ZipFile zip = new ZipFile(opened.zip().toFile());
                     ZipOutputStream out = new ZipOutputStream(plain)) {
                    List<ZipEntry> entries = new ArrayList<>(Collections.list(zip.entries()));
                    assertThat(entries.getLast().getName()).as("written now, its manifest is last")
                        .isEqualTo(BackupArchive.MANIFEST_ENTRY);
                    entries.sort(Comparator.comparing(entry -> !entry.getName().equals(BackupArchive.MANIFEST_ENTRY)));
                    for (ZipEntry entry : entries) {
                        out.putNextEntry(new ZipEntry(entry.getName()));
                        try (InputStream in = zip.getInputStream(entry)) {
                            in.transferTo(out);
                        }
                        out.closeEntry();
                    }
                }
            });
            Files.move(rewritten, archive, StandardCopyOption.REPLACE_EXISTING);
            FileTrees.deleteQuietly(work);
            Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.ID.eq(backupId))
                .assign(InstanceBackupModel.SHA256, BackupArchive.sha256Of(archive)).updateAll();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** An instance of the VOLUME-lane fake kind, with one logical volume declared. */
    private static int volumeInstanceRecord(String name, int serverId) {
        return volumeInstanceRecord(name, serverId, Map.of("image", "fake/image", "volumes", Map.of("data", "/var/data")));
    }

    /** Saves the app's own setting to be backed up while it runs, as a person's save does. */
    private static void backUpWhileRunning(int instanceId, boolean on) {
        Row app = Models.get(InstanceModel.class).findById(instanceId);
        Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(app));
        settings.put(InstanceKindFields.BACKUP_WHILE_RUNNING, on);
        app.set(InstanceModel.SETTINGS, settings);
        Models.get(InstanceModel.class).save(app);
    }

    /** An instance of the VOLUME-lane fake kind with these settings. */
    private static int volumeInstanceRecord(String name, int serverId, Map<String, Object> settings) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, FakeNativeDaemons.FakeVolumeSnapshotKind.ID.toString());
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.HOST_ID, serverId);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    private static void stampLastSeen(int serverId, Instant at) {
        Models.get(HostModel.class).find().where(HostModel.ID.eq(serverId))
            .assign(HostModel.LAST_SEEN_AT, at).updateAll();
    }

    /** A backup whose instance row is gone (its id cleared) still deletes: the operator governs it alone. */
    @Test
    void aBackupWhoseInstanceIsGoneDeletesCleanly() {
        // 1. A failed backup row naming no instance (no artifact, so no target is asked).
        Row row = Models.get(InstanceBackupModel.class).createEmptyRow();
        row.set(InstanceBackupModel.INSTANCE_ID, (Integer) null);
        row.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_FAILED);
        Models.get(InstanceBackupModel.class).save(row);
        int id = row.get(InstanceBackupModel.ID);

        // 2. The delete runs as system work and removes the row instead of failing on the missing instance.
        new InstanceBackups().delete(id);
        assertThat(Models.get(InstanceBackupModel.class).findById(id))
            .as("step 2: the orphan backup row is gone").isNull();
    }

    /**
     * Restore is offered for, and accepted from, only a backup its status calls committed and that names the
     * committed key: a row still uploading, failed, without a status, or complete without a key never completed.
     */
    @Test
    void onlyACommittedBackupOffersItsRestore() {
        List<Integer> rows = new ArrayList<>();
        try {
            // 1. Every never-completed shape hides the Restore and refuses a direct restore by name.
            Object[][] neverCompleted = {
                {InstanceBackupModel.STATUS_UPLOADING, "backups/uploading.hib"},
                {InstanceBackupModel.STATUS_FAILED, "backups/failed.hib"},
                {null, null},
                {InstanceBackupModel.STATUS_COMPLETE, null},
            };
            for (Object[] shape : neverCompleted) {
                Row row = backupRow((String) shape[0], (String) shape[1]);
                rows.add(row.get(InstanceBackupModel.ID));
                String step = "status " + shape[0] + ", key " + shape[1] + ": ";
                assertThat(OperationPipeline.offer(InstanceBackupOperations.RESTORE_BACKUP, TenantConduits.operator(),
                        row))
                    .as("step 1 " + step + "the Restore is not offered")
                    .isInstanceOf(OperationPipeline.Offer.Hidden.class);
                assertThat(violationKeys(catchThrowable(() -> new InstanceBackups().restoreToNew(
                        row.get(InstanceBackupModel.ID), null, null))))
                    .as("step 1 " + step + "a direct restore is refused as not restorable")
                    .contains("backup_not_restorable");
            }

            // 2. A complete backup naming its committed key offers its Restore.
            Row committed = backupRow(InstanceBackupModel.STATUS_COMPLETE, "backups/committed.hib");
            rows.add(committed.get(InstanceBackupModel.ID));
            assertThat(OperationPipeline.offer(InstanceBackupOperations.RESTORE_BACKUP, TenantConduits.operator(),
                    committed))
                .as("step 2: a committed backup offers its Restore")
                .isNotInstanceOf(OperationPipeline.Offer.Hidden.class);
        } finally {
            rows.forEach(id -> Models.get(InstanceBackupModel.class).delete(id));
        }
    }

    /** @return a saved instance-less backup row of this status and remote key, both possibly null */
    private static Row backupRow(String status, String key) {
        Row row = Models.get(InstanceBackupModel.class).createEmptyRow();
        row.set(InstanceBackupModel.INSTANCE_ID, (Integer) null);
        row.set(InstanceBackupModel.REMOTE_KEY, key);
        Models.get(InstanceBackupModel.class).save(row);
        // The status is stamped after the save: a null one would otherwise take the field's default.
        Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.ID.eq(row.get(InstanceBackupModel.ID)))
            .assign(InstanceBackupModel.STATUS, status).updateAll();
        return Models.get(InstanceBackupModel.class).findById(row.get(InstanceBackupModel.ID));
    }

    /**
     * The explicit-target flow (null target id: tests, future re-target flows) must not
     * produce rows retention can never remove: re-resolving a null TARGET_ID throws, so
     * the sweep run by the completing backup uses the target IT HOLDS for rows written
     * to that same target. Before this, such a row was kept forever ("kept for a later
     * sweep", every sweep) while its artifact stayed on the target.
     */
    @Test
    void retentionCanPruneRowsWhoseTargetIdCannotBeReResolved() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            InstanceBackups backups = new InstanceBackups();
            int instanceId = instanceRecord("backup-null-target", hostId);
            service.deploy(instanceId);

            // 1. Two explicit-target backups with NO target record id; the second one's
            //    completion sweep (retention 1) must remove the first, row AND artifact.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 1);
            int older = backups.backupNow(instanceId, null, target);
            String olderKey = remoteKeyOf(older);
            int newer = backups.backupNow(instanceId, null, target);
            assertThat(Map.of(
                    "olderRow", String.valueOf(
                        Models.get(InstanceBackupModel.class).findById(older) != null),
                    "olderArtifact", String.valueOf(
                        Files.exists(targetRoot.resolve(olderKey)))))
                .as("step 1: the in-hand target prunes the same-lane row a null target id"
                    + " would otherwise strand forever")
                .isEqualTo(Map.of("olderRow", "false", "olderArtifact", "false"));
            assertThat(Models.get(InstanceBackupModel.class).findById(newer))
                .as("step 1: the completing backup itself survives").isNotNull();

            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 7);
            service.destroy(instanceId);
        });
    }

    /**
     * Boot settle of interrupted uploads: a row left {@code uploading} by a DEAD
     * controller becomes FAILED and its possibly-committed artifact is removed; a row a
     * LIVE upload is writing right now is never touched (the process-start fence); an
     * unreachable target keeps the key named in the error instead of losing it.
     */
    @Test
    void bootSettleFailsDeadUploadsRemovesTheirArtifactsAndLeavesLiveUploadsAlone() throws IOException {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            int instanceId = instanceRecord("backup-boot-settle", hostId);
            service.deploy(instanceId);
            Instant beforeThisProcess = Instant.ofEpochMilli(
                ManagementFactory.getRuntimeMXBean().getStartTime())
                .minusSeconds(3600);

            // 1. THREE uploading rows: a dead one whose artifact committed, a dead one
            //    whose target cannot be resolved, and a LIVE one (written "now", i.e.
            //    by this very process).
            String deadKey = ControllerIdentity.token() + "/instance-" + instanceId
                + "/test-dead-upload.hib";
            int dead = uploadingRow(instanceId, targetId, deadKey, beforeThisProcess);
            try {
                Files.createDirectories(targetRoot.resolve(deadKey).getParent());
                Files.writeString(targetRoot.resolve(deadKey), "committed-mid-crash");
                // (RA1) What a backup cut off in the middle leaves: its archive half written in place under the key's
                // partial name, and an earlier process's staging folder; one this process stages now stays.
                Files.writeString(targetRoot.resolve(deadKey + BackupStorages.PARTIAL_SUFFIX), "half an archive");
                Path cut = Files.createDirectories(InstanceBackups.stagingRoot().resolve("backup-" + instanceId
                    + "-cut"));
                Files.writeString(cut.resolve("archive.hib"), "half an archive");
                Files.setLastModifiedTime(cut, FileTime.from(beforeThisProcess));
                Files.createDirectories(InstanceBackups.stagingRoot().resolve("backup-" + instanceId + "-live"));
            } catch (IOException impossible) {
                throw new IllegalStateException(impossible);
            }
            String orphanKey = ControllerIdentity.token() + "/instance-" + instanceId
                + "/test-orphan-upload.hib";
            int orphan = uploadingRow(instanceId, null, orphanKey, beforeThisProcess);
            int live = uploadingRow(instanceId, targetId, ControllerIdentity.token()
                + "/instance-" + instanceId + "/test-live-upload.hib", null);

            // 2. The settle.
            InstanceBackups.recoverInterrupted();

            Row deadRow = Models.get(InstanceBackupModel.class).findById(dead);
            assertThat(Map.of(
                    "status", String.valueOf((Object) deadRow.get(InstanceBackupModel.STATUS)),
                    "artifact", String.valueOf(Files.exists(targetRoot.resolve(deadKey)))))
                .as("step 2: the dead upload is FAILED and its half-orphaned artifact is"
                    + " gone from the target -- it was never verified, so nothing may"
                    + " ever restore from it")
                .isEqualTo(Map.of("status", InstanceBackupModel.STATUS_FAILED,
                    "artifact", "false"));
            assertThat(List.of(Files.exists(targetRoot.resolve(deadKey + BackupStorages.PARTIAL_SUFFIX)),
                    Files.exists(InstanceBackups.stagingRoot().resolve("backup-" + instanceId + "-cut")),
                    Files.exists(InstanceBackups.stagingRoot().resolve("backup-" + instanceId + "-live"))))
                .as("step 2: THE ASSERTION (RA1), the cut-off archive's partial and its staging are gone, a live"
                    + " staging folder stays")
                .containsExactly(false, false, true);
            FileTrees.deleteQuietly(InstanceBackups.stagingRoot().resolve("backup-" + instanceId + "-live"));

            Row orphanRow = Models.get(InstanceBackupModel.class).findById(orphan);
            assertThat(String.valueOf((Object) orphanRow.get(InstanceBackupModel.STATUS)))
                .as("step 2: the unresolvable-target row is FAILED too, not stuck forever")
                .isEqualTo(InstanceBackupModel.STATUS_FAILED);
            assertThat(String.valueOf((Object) orphanRow.get(InstanceBackupModel.ERROR)))
                .as("step 2: and its error NAMES the possibly-surviving key -- the"
                    + " evidence must not lose the pointer")
                .contains(orphanKey);

            assertThat((String) Models.get(InstanceBackupModel.class).findById(live)
                    .get(InstanceBackupModel.STATUS))
                .as("step 2: the row written by THIS process is a live upload and stays"
                    + " untouched -- settling it would destroy a backup in flight")
                .isEqualTo(InstanceBackupModel.STATUS_UPLOADING);

            service.destroy(instanceId);
        });
    }

    /**
     * A storage that stops answering costs no backup and no second sending: a short break is waited out, after a long
     * one the backup waits for its check, and only what the storage answered then ends it.
     */
    @Test
    void aStorageThatStopsAnsweringIsAskedAgainAndABackupItHoldsIsNeverThrownAwayUnseen() throws IOException {
        AwayStorageKind kind = new AwayStorageKind();
        StorageKinds.register(kind);
        Path folder = Files.createTempDirectory("away-storage");
        Duration offset = Now.offset();
        try {
            Db.run(datasource, () -> {
                InstanceService service = new InstanceService();
                InstanceBackups backups = new InstanceBackups();
                InstanceBackupModel ledger = Models.get(InstanceBackupModel.class);
                int instanceId = instanceRecord("backup-away", hostId);
                service.deploy(instanceId);
                Row storage = Models.get(BackupTargetModel.class).createEmptyRow();
                storage.set(BackupTargetModel.NAME, "away-nas");
                storage.set(BackupTargetModel.KIND, AwayStorageKind.ID.toString());
                storage.set(BackupTargetModel.SETTINGS, new LinkedHashMap<>(Map.of("folder", folder.toString())));
                Models.get(BackupTargetModel.class).save(storage);
                int storageId = storage.get(BackupTargetModel.ID);
                Supplier<Integer> backUp = () -> backups.backupNow(instanceId, storageId,
                    BackupStorages.forTarget(storageId));

                // 1. Two unanswered reads while it is read back: asked again, complete, sent once.
                kind.unansweredReads = 2;
                Row waited = Objects.requireNonNull(ledger.findById(backUp.get()));
                assertThat((String) waited.get(InstanceBackupModel.STATUS)).as("step 1: complete")
                    .isEqualTo(InstanceBackupModel.STATUS_COMPLETE);
                assertThat(kind.puts).as("step 1: sent once").isEqualTo(1);
                assertThat(kind.archivesStaged).as("step 1: THE ASSERTION, no archive lay here while it was sent")
                    .isZero();

                // 2. Gone past the wait once the archive landed: neither made nor failed, and nothing is removed.
                kind.leavesAfterPut = true;
                Throwable unknown = catchThrowable(backUp::get);
                assertThat(unknown).as("step 2: its outcome is not known").isInstanceOfSatisfying(DomainRefusal.class,
                    refusal -> {
                        assertThat(refusal.is(ZenitRefusalReason.OUTCOME_UNKNOWN)).isTrue();
                        assertThat(refusal.words().key()).isEqualTo("back_up_unchecked");
                        assertThat(refusal.words().args().get("storage")).isEqualTo("away-nas");
                    });
                Row unchecked = Objects.requireNonNull(newestBackup(instanceId));
                Path held = folder.resolve(String.valueOf((Object) unchecked.get(InstanceBackupModel.REMOTE_KEY)));
                assertThat((String) unchecked.get(InstanceBackupModel.STATUS)).as("step 2: it waits for its check")
                    .isEqualTo(InstanceBackupModel.STATUS_UNCHECKED);
                assertThat(InstanceBackupModel.isRestorable(unchecked)).as("step 2: no restore reads it").isFalse();
                assertThat(held).as("step 2: what was sent stays").exists();

                // 3. Looked at while it is still away: nothing is decided.
                InstanceBackups.settleSent();
                assertThat((String) ledger.findById(unchecked.get(InstanceBackupModel.ID))
                    .get(InstanceBackupModel.STATUS)).as("step 3").isEqualTo(InstanceBackupModel.STATUS_UNCHECKED);

                // 4. It answers again: read back whole, the backup is made, without being sent again.
                kind.away = false;
                InstanceBackups.settleSent();
                Row made = Objects.requireNonNull(ledger.findById(unchecked.get(InstanceBackupModel.ID)));
                assertThat((String) made.get(InstanceBackupModel.STATUS)).as("step 4: complete")
                    .isEqualTo(InstanceBackupModel.STATUS_COMPLETE);
                assertThat((Object) made.get(InstanceBackupModel.ERROR)).as("step 4: nothing left to say").isNull();
                assertThat(kind.puts).as("step 4: two backups, two sendings").isEqualTo(2);

                // 5. What it holds is not what was sent: failed then, removed, and its key forgotten.
                kind.leavesAfterPut = true;
                catchThrowable(backUp::get);
                Row torn = Objects.requireNonNull(newestBackup(instanceId));
                Path tornFile = folder.resolve(String.valueOf((Object) torn.get(InstanceBackupModel.REMOTE_KEY)));
                writeOver(tornFile);
                kind.away = false;
                InstanceBackups.settleSent();
                Row lost = Objects.requireNonNull(ledger.findById(torn.get(InstanceBackupModel.ID)));
                assertThat((String) lost.get(InstanceBackupModel.STATUS)).as("step 5: failed")
                    .isEqualTo(InstanceBackupModel.STATUS_FAILED);
                assertThat((String) lost.get(InstanceBackupModel.ERROR)).as("step 5: why")
                    .contains("back_up_not_whole");
                assertThat(tornFile).as("step 5: removed").doesNotExist();
                assertThat((Object) lost.get(InstanceBackupModel.REMOTE_KEY)).as("step 5: no key left").isNull();

                // 6. A sending it refused, away before the leftover could be removed: failed at once, and the leftover
                //    is removed once it answers.
                kind.refusesPut = true;
                assertThat(catchThrowable(backUp::get)).as("step 6: failed").isInstanceOf(Violations.class);
                Row refused = Objects.requireNonNull(newestBackup(instanceId));
                Path leftover = folder.resolve(String.valueOf((Object) refused.get(InstanceBackupModel.REMOTE_KEY)));
                assertThat((String) refused.get(InstanceBackupModel.STATUS)).as("step 6: failed")
                    .isEqualTo(InstanceBackupModel.STATUS_FAILED);
                assertThat(leftover).as("step 6: its leftover could not be removed").exists();
                kind.away = false;
                InstanceBackups.settleSent();
                assertThat(leftover).as("step 6: removed once it answered").doesNotExist();
                assertThat((Object) Objects.requireNonNull(ledger.findById(refused.get(InstanceBackupModel.ID)))
                    .get(InstanceBackupModel.REMOTE_KEY)).as("step 6: its key forgotten").isNull();

                ledger.find().where(InstanceBackupModel.INSTANCE_ID.eq(instanceId)).delete();
                Models.get(BackupTargetModel.class).delete((Object) storageId);
                service.destroy(instanceId);
            });
        } finally {
            Now.setOffset(offset);
            FileTrees.deleteQuietly(folder);
        }
    }

    private static @Nullable Row newestBackup(int instanceId) {
        return Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.INSTANCE_ID.eq(instanceId))
            .orderBy(InstanceBackupModel.ID, SortOrder.DESC).first();
    }

    private static void writeOver(@NonNull Path file) {
        try {
            Files.writeString(file, "torn");
        } catch (IOException failed) {
            throw new IllegalStateException(failed);
        }
    }

    /**
     * The stamps a backup writes outside any request name who did the work: the completion an operator's backup
     * records once the instance's claim is let go names that operator, and the boot settle of a dead upload names the
     * system's boot work, never an anonymous writer or an account.
     */
    @Test
    void offRequestBackupStampsNameWhoDidTheWorkJourney() {
        Db.run(datasource, () -> {
            assertThat(HistoryTestSupport.recordsOptional())
                .as("optional history must be recording or this test proves nothing")
                .isTrue();
            InstanceService service = new InstanceService();
            int instanceId = instanceRecord("backup-attribution", hostId);
            service.deploy(instanceId);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 0);

            // 1. An operator's backup: its completion is written after the claim is let go, still as that operator.
            UUID operatorId = Uuids.v7();
            int[] backupId = new int[1];
            Accountability.runAs(RecordedChanges.operator(operatorId),
                () -> backupId[0] = new InstanceBackups().backupNow(instanceId, targetId, target));
            assertThat(RecordedChanges.lastUpdateOf(Models.get(InstanceBackupModel.class), backupId[0],
                    InstanceBackupModel.STATUS.getName()).actedBy())
                .as("step 1: the completion stamp names the operator who asked for the backup")
                .isEqualTo(RecordedChanges.operatorWork(operatorId));

            // 2. A dead upload settled at boot, under the identity ServerMain declares for its boot recovery jobs.
            Instant beforeThisProcess = Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime())
                .minusSeconds(3600);
            int dead = uploadingRow(instanceId, targetId, ControllerIdentity.token() + "/instance-" + instanceId
                + "/test-attributed-dead-upload.hib", beforeThisProcess);
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.BOOT, InstanceBackups::recoverInterrupted);
            assertThat(RecordedChanges.lastUpdateOf(Models.get(InstanceBackupModel.class), dead,
                    InstanceBackupModel.STATUS.getName()).attribution())
                .as("step 2: the boot settle is the system's boot work")
                .isEqualTo(RecordedChanges.systemWork(HohenheimSystemPurposes.BOOT));

            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 7);
            service.destroy(instanceId);
        });
    }

    /**
     * Deleting a backup target used to succeed while COMPLETE rows still pointed at it,
     * so the restore failed at USE ({@code backup_target_missing}) instead of the delete
     * failing at the point of decision. The guard refuses -- a COMPLETE row is the
     * user's recovery asset and a config-page delete must never silently strand it.
     */
    @Test
    void deletingABackupTargetRefusesWhileAnythingStillPointsAtIt() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            InstanceBackups backups = new InstanceBackups();
            Row guard = Models.get(BackupTargetModel.class).createEmptyRow();
            guard.set(BackupTargetModel.NAME, "delete-guard-target");
            guard.set(BackupTargetModel.KIND, "hohenheim:filesystem");
            guard.set(BackupTargetModel.SETTINGS,
                Map.of("path", targetRoot.toAbsolutePath().toString()));
            Models.get(BackupTargetModel.class).save(guard);
            int guardTargetId = guard.get(BackupTargetModel.ID);
            int instanceId = instanceRecord("target-delete-guard", hostId);
            service.deploy(instanceId);

            // 1. A COMPLETE backup lands on the target.
            int backupId = backups.backupNow(instanceId, guardTargetId, target);
            assertThat((String) Models.get(InstanceBackupModel.class).findById(backupId)
                    .get(InstanceBackupModel.STATUS))
                .as("step 1: the backup completed onto the guarded target")
                .isEqualTo(InstanceBackupModel.STATUS_COMPLETE);

            // 2. THE REFUSAL, at the point of decision: the delete names what still
            //    depends on the target, and both rows survive.
            assertThat(violationKeys(catchThrowable(() ->
                    Models.get(BackupTargetModel.class).delete((Object) guardTargetId))))
                .as("step 2: deleting a target with a COMPLETE backup refuses by name")
                .isEqualTo("backup_target_in_use ");
            assertThat(Models.get(BackupTargetModel.class).findById(guardTargetId))
                .as("step 2: the refused delete left the target row in place")
                .isNotNull();

            // 3. The backup row is gone, but a live INSTANCE still declares the target
            //    as its destination: still refused.
            backups.delete(backupId);
            Models.get(InstanceModel.class).find()
                .where(InstanceModel.ID.eq(instanceId))
                .assign(InstanceModel.BACKUP_TARGET_ID, guardTargetId)
                .updateAll();
            assertThat(violationKeys(catchThrowable(() ->
                    Models.get(BackupTargetModel.class).delete((Object) guardTargetId))))
                .as("step 3: a target an instance backs up to refuses deletion too")
                .isEqualTo("backup_target_in_use ");

            // 4. The CONTROL-PLANE setting names targets by NAME, not id -- an
            //    id-column-only guard would miss it (the third reference lane).
            Models.get(InstanceModel.class).find()
                .where(InstanceModel.ID.eq(instanceId))
                .assign(InstanceModel.BACKUP_TARGET_ID, (Object) null)
                .updateAll();
            Zenit.SETTINGS_VALUES.setValue(
                HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET,
                "delete-guard-target");
            try {
                assertThat(violationKeys(catchThrowable(() ->
                        Models.get(BackupTargetModel.class).delete((Object) guardTargetId))))
                    .as("step 4: the control-plane destination refuses with its own name")
                    .isEqualTo("backup_target_control_plane ");
            } finally {
                Zenit.SETTINGS_VALUES.setValue(
                    HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, null);
            }

            // 5. FAILED rows deliberately do NOT block: they are evidence, and counting
            //    them would make a target with only junk rows undeletable for nothing.
            int junk = uploadingRow(instanceId, guardTargetId, null, null);
            Models.get(InstanceBackupModel.class).find()
                .where(InstanceBackupModel.ID.eq(junk))
                .assign(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_FAILED)
                .updateAll();
            Models.get(BackupTargetModel.class).delete((Object) guardTargetId);
            assertThat(Models.get(BackupTargetModel.class).findById(guardTargetId))
                .as("step 5: with only a FAILED row left, the delete goes through")
                .isNull();

            // 6. THE STRAND THE GUARD PREVENTS, shown on the other side: a row whose
            //    target is genuinely gone fails at use, by name -- this is what used to
            //    happen to COMPLETE rows.
            assertThat(violationKeys(catchThrowable(() ->
                    BackupStorages.forTarget(guardTargetId))))
                .as("step 6: resolving the deleted target fails at use, which is exactly"
                    + " the late failure the refusal moves to the point of decision")
                .isEqualTo("backup_target_missing ");

            Models.get(InstanceBackupModel.class).find()
                .where(InstanceBackupModel.ID.eq(junk)).delete();
            service.destroy(instanceId);
        });
    }

    /**
     * A controller killed mid-capture or mid-restore used to BRICK the instance:
     * {@code capturing}/{@code restoring} are cleared only by the in-process outcome
     * paths, so deploy, stop, backup and snapshot refused forever and destroy was the
     * only escape. The boot settle rides the same process-start fence as the backup and
     * snapshot settles: a status stamped before this process existed is a corpse, one
     * this process stamped is a live operation and untouchable.
     */
    @Test
    void bootSettleRecoversInstancesADeadControllerLeftCapturingOrRestoring() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            InstanceBackups backups = new InstanceBackups();
            Instant deadStamp = Instant.ofEpochMilli(
                ManagementFactory.getRuntimeMXBean().getStartTime()).minusSeconds(3600);

            // 1. THE BRICK, reproduced: a dead controller's CAPTURING stamp makes every
            //    operation refuse by name, and nothing in the product ever cleared it.
            int bricked = instanceRecord("settle-dead-capture", hostId);
            service.deploy(bricked);
            stampStatusAt(bricked, InstanceModel.STATUS_CAPTURING, deadStamp);
            assertThat(violationKeys(catchThrowable(() -> service.deploy(bricked))))
                .as("step 1: deploy refuses the dead controller's capture stamp by name")
                .isEqualTo("instance_busy ");
            assertThat(violationKeys(catchThrowable(() -> service.stop(bricked))))
                .as("step 1: stop refuses it too")
                .isEqualTo("instance_busy ");
            assertThat(violationKeys(catchThrowable(() ->
                    backups.backupNow(bricked, targetId, target))))
                .as("step 1: and so does a new backup -- the brick, verbatim")
                .isEqualTo("instance_busy ");

            // 2. A capture THIS process is running right now: same status, live stamp.
            int liveCapture = instanceRecord("settle-live-capture", hostId);
            service.deploy(liveCapture);
            stampStatusAt(liveCapture, InstanceModel.STATUS_CAPTURING, null);

            // 3. A dead controller's interrupted RESTORE: the payload may be
            //    half-written, so no daemon answer can vouch for it.
            int restoring = instanceRecord("settle-dead-restore", hostId);
            service.deploy(restoring);
            stampStatusAt(restoring, InstanceModel.STATUS_RESTORING, deadStamp);

            // 4. A dead controller's backup that had stopped its running app for the snapshot (BG2d): cut off
            //    inside its window (capturing), and cut off after its window, before its start (stopped); and an app
            //    an operator stopped before its backup, cut off inside the window, which owes it no start.
            int cutInWindow = stoppedByADeadBackup(service, "settle-capture-stopped", deadStamp,
                InstanceModel.STATUS_CAPTURING, true);
            int cutBeforeStart = stoppedByADeadBackup(service, "settle-capture-unstarted", deadStamp,
                InstanceModel.STATUS_STOPPED, true);
            int stoppedBefore = stoppedByADeadBackup(service, "settle-capture-was-stopped", deadStamp,
                InstanceModel.STATUS_CAPTURING, false);
            FakeNativeDaemons.STARTS.clear();

            // 5. The boot settle (what ServerMain runs at every INSTANCES-role boot).
            InstanceService.recoverInterrupted();

            // 6. The bricked one settled from DAEMON truth: the workload kept running
            //    through the killed native-lane capture, so the record says running.
            assertThat(statusOf(bricked))
                .as("step 6: a dead capture settles to what the daemon reports (running)")
                .isEqualTo(InstanceModel.STATUS_RUNNING);

            // 7. And it is OPERABLE again, proven end-to-end: a real backup runs.
            int recovered = backups.backupNow(bricked, targetId, target);
            assertThat((String) Models.get(InstanceBackupModel.class).findById(recovered)
                    .get(InstanceBackupModel.STATUS))
                .as("step 7: the recovered instance completes a whole new backup")
                .isEqualTo(InstanceBackupModel.STATUS_COMPLETE);

            // 8. The LIVE capture is untouched -- settling it would let a rival
            //    operation loose on data the running capture is reading.
            assertThat(statusOf(liveCapture))
                .as("step 8: a capture stamped by THIS process stays protected")
                .isEqualTo(InstanceModel.STATUS_CAPTURING);
            assertThat(violationKeys(catchThrowable(() -> service.deploy(liveCapture))))
                .as("step 8: and still refuses rival operations")
                .isEqualTo("instance_busy ");

            // 9. The interrupted restore settles to ERROR: operable (an operator can
            //    re-restore or redeploy), but loudly not "fine".
            assertThat(statusOf(restoring))
                .as("step 9: a dead restore settles to error, never to a clean status")
                .isEqualTo(InstanceModel.STATUS_ERROR);

            // 10. THE ASSERTION of BG2d's boot half: each app a dead backup stopped runs again and owes nothing more;
            //     the one stopped before it stays stopped and is never started. (Which container it starts is the
            //     driver's: a Docker one it was stopped in, BorgStandstillLiveTest.)
            for (int owed : List.of(cutInWindow, cutBeforeStart)) {
                Row settled = Models.get(InstanceModel.class).findById(owed);
                assertThat((String) settled.get(InstanceModel.STATUS)).as("step 10: %s runs again",
                    (Object) settled.get(InstanceModel.NAME)).isEqualTo(InstanceModel.STATUS_RUNNING);
                assertThat((Boolean) settled.get(InstanceModel.CAPTURE_RESTART)).as("step 10: and owes no start")
                    .isFalse();
            }
            assertThat(FakeNativeDaemons.STARTS).as("step 10: each started once, the one stopped before not")
                .containsExactlyInAnyOrder(FakeNativeDaemons.handleOf(cutInWindow),
                    FakeNativeDaemons.handleOf(cutBeforeStart));
            assertThat(statusOf(stoppedBefore)).as("step 10: an app stopped before its backup stays stopped")
                .isEqualTo(InstanceModel.STATUS_STOPPED);

            for (int made : List.of(bricked, liveCapture, restoring, cutInWindow, cutBeforeStart, stoppedBefore)) {
                service.destroy(made);
            }
        });
    }

    /**
     * An app a dead controller's backup left: deployed, its workload stopped in its daemon, its status and the start
     * that backup owed it written back-dated as that controller wrote them.
     */
    private static int stoppedByADeadBackup(InstanceService service, String name, Instant deadStamp, String status,
                                            boolean owesStart) {
        int app = instanceRecord(name, hostId);
        service.deploy(app);
        FakeNativeDaemons.daemonOf(hostId).get(FakeNativeDaemons.handleOf(app)).running = false;
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(app))
            .assign(InstanceModel.CAPTURE_RESTART, owesStart).updateAll();
        stampStatusAt(app, status, deadStamp);
        return app;
    }

    /** The instance row's current status. */
    private static String statusOf(int instanceId) {
        return Models.get(InstanceModel.class).findById(instanceId)
            .get(InstanceModel.STATUS);
    }

    /**
     * Stamp a status the way a controller would, back-dated to {@code writtenAt} --
     * null keeps a fresh stamp (a live operation's write).
     */
    private static void stampStatusAt(int instanceId, String status, Instant writtenAt) {
        if (writtenAt == null) {
            Models.get(InstanceModel.class).find()
                .where(InstanceModel.ID.eq(instanceId))
                .assign(InstanceModel.STATUS, status)
                .assign(InstanceModel.UPDATED_AT, Now.instant())
                .updateAll();
            return;
        }
        Models.get(InstanceModel.class).find()
            .where(InstanceModel.ID.eq(instanceId))
            .assign(InstanceModel.STATUS, status)
            .assign(InstanceModel.CREATED_AT, writtenAt)
            .assign(InstanceModel.UPDATED_AT, writtenAt)
            .updateAll();
    }

    /** An {@code uploading} row; {@code writtenAt} null keeps the save-time stamps (a live row). */
    private static int uploadingRow(int instanceId, Integer rowTargetId, String key,
                                    Instant writtenAt) {
        Row row = Models.get(InstanceBackupModel.class).createEmptyRow();
        row.set(InstanceBackupModel.INSTANCE_ID, instanceId);
        row.set(InstanceBackupModel.TARGET_ID, rowTargetId);
        row.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_UPLOADING);
        row.set(InstanceBackupModel.REMOTE_KEY, key);
        Models.get(InstanceBackupModel.class).save(row);
        int id = row.get(InstanceBackupModel.ID);
        if (writtenAt != null) {
            Models.get(InstanceBackupModel.class).find()
                .where(InstanceBackupModel.ID.eq(id))
                .assign(InstanceBackupModel.CREATED_AT, writtenAt)
                .assign(InstanceBackupModel.UPDATED_AT, writtenAt)
                .updateAll();
        }
        return id;
    }

    /**
     * A backup of a container that takes its image from an app is refused a restore to a NEW record, in words and
     * before anything is made: the copy would be a second container of that app.
     */
    @Test
    void aBackupOfAContainerTakingAnAppsImageIsNeverRestoredBesideIt() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            InstanceBackups backups = new InstanceBackups();
            int instanceId = instanceRecord("backup-follower", hostId);
            service.deploy(instanceId);
            // The reference written past the write guards (a hook-free update), so this lane's native kind carries
            // it into the backup's profile; what the restore judges is the profile alone.
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
                .assign(InstanceModel.IMAGE_APP_ID, Integer.MAX_VALUE).updateAll();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 0);
            try {
                int backupId = backups.backupNow(instanceId, targetId, target);
                long before = Models.get(InstanceModel.class).find().withTrashed().count();

                // 1. Refused by name, and no record was made (none created and destroyed either).
                assertThat(violationKeys(catchThrowable(() -> backups.restoreToNew(backupId, "follower-copy",
                    hostId)))).as("step 1: a copy of a follower is refused").isEqualTo("restore_follows_app ");
                assertThat(Models.get(InstanceModel.class).find().withTrashed().count())
                    .as("step 1: no instance record was made").isEqualTo(before);
            } finally {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 7);
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
                    .assign(InstanceModel.IMAGE_APP_ID, (Integer) null).updateAll();
                service.destroy(instanceId);
            }
        });
    }

    /**
     * A storage on a storage area of this machine follows its area (B1, Gobelijn's backups off the drives of the
     * data). 1. Put on the area by its name: a folder storage whose folder Hohenheim made there, the service's own;
     * an area of shared folders only, a second storage on the same area and an unknown area refused in words, nothing
     * made, and its folder never moved off the area. 2. Two backups land in that folder, and the area keeps it: giving
     * the area up is refused naming the storage; their work (the guest's export) lies in the area's own work folder,
     * never in staging_path, during and after. 3. The area's drive away (its mount point empty, the folders gone from
     * beneath it): the next backup is refused in words before a row is written or the guest is touched, a restore and
     * a retention prune are refused too, every row kept, and NOTHING is made beneath the mount point; an upload an
     * earlier process left there stays not known. 4. Its pool closed: refused in the pool's words. 5. The drive back:
     * the next backup lands and settles that upload, and the first restores as a new app, both working on the area.
     * 6. A storage too small for a backup is refused before anything stops, naming what is free and what is needed.
     * 7. A storage on no area works in staging_path. 8. What a cut-off run left in the area's work folder and in
     * staging_path (a backup's, a restore's as a new app and in place) is swept at boot; what this process works on,
     * an in-place restore's way back, what a restore still recorded names and a name no restore writes stay.
     */
    @Test
    void aStorageOnAStorageAreaFollowsItsArea() throws Exception {
        Path root = Files.createTempDirectory("b1-rusty");
        Path tardis = Files.createTempDirectory("b1-tardis");
        Path aside = Files.createTempDirectory("b1-aside").resolve("folder");
        Path stagingAside = Files.createTempDirectory("b1-aside-staging").resolve("folder");
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            InstanceBackups backups = new InstanceBackups();
            int local = HostModel.localHostId();
            int rusty = HostFixtures.plantArea(local, "b1rusty", root.toString(), HostFixtures.xfs());
            int joined = HostFixtures.plantArea(local, "b1tardis", tardis.toString(),
                VolumeBackendRegistry.require(JoinedVolumeKind.ID));
            int instanceId = instanceRecord("backup-on-area", hostId);
            List<Integer> storages = new ArrayList<>();
            List<Integer> restored = new ArrayList<>();
            Row pool = Models.get(DiskPoolModel.class).createEmptyRow();
            try {
                // 1. Put on the area by its name: its folder made there, the storage's folder the area's.
                Row storage = Models.get(BackupTargetModel.class).createEmptyRow();
                storage.set(BackupTargetModel.NAME, "b1-on-rusty");
                AreaStorages.putOn(storage, "b1rusty");
                Models.get(BackupTargetModel.class).save(storage);
                int storageId = storage.get(BackupTargetModel.ID);
                storages.add(storageId);
                Path folder = root.resolve(PrivilegedHelper.BACKUPS_FOLDER);
                assertThat(String.valueOf((Object) storage.get(BackupTargetModel.KIND)) + " "
                        + RawValues.map(storage.get(BackupTargetModel.SETTINGS)).get("folder"))
                    .as("step 1: a folder on this server, the area's").isEqualTo(LocalFolderStorageKind.ID + " " + folder);
                assertThat(Files.isDirectory(folder) && Files.isWritable(folder))
                    .as("step 1: made there, the service's own").isTrue();
                for (Map.Entry<String, String> refused : Map.of("b1tardis", "backup_target_area_shared_only",
                        "b1rusty", "backup_target_area_taken", "b1nowhere", "storage_area_unknown").entrySet()) {
                    Row other = Models.get(BackupTargetModel.class).createEmptyRow();
                    other.set(BackupTargetModel.NAME, "b1-other");
                    assertThat(violationKeys(catchThrowable(() -> AreaStorages.putOn(other, refused.getKey()))))
                        .as("step 1: " + refused.getKey() + " refused in words").isEqualTo(refused.getValue() + " ");
                }
                assertThat(entries(tardis)).as("step 1: nothing made on the area of shared folders").isEmpty();
                Row elsewhere = Models.get(BackupTargetModel.class).findById(storageId);
                elsewhere.set(BackupTargetModel.SETTINGS, Map.of("folder", tardis.toString()));
                assertThat(violationKeys(catchThrowable(() -> AreaStorages.requireStays(elsewhere))))
                    .as("step 1: (B2) its folder does not leave the area: its backups would stay behind")
                    .isEqualTo("backup_target_area_stays ");

                // 2. Two backups land in that folder; the area keeps the storage, so it is not given up. Their work
                //    lies in the area's own work folder: none in staging_path while the export is written, nor after.
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
                    .assign(InstanceModel.BACKUP_TARGET_ID, storageId).updateAll();
                service.deploy(instanceId);
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 7);
                Path work = DatabaseBackups.areaWorkRoot(root);
                Path installation = InstanceBackups.stagingRoot();
                String own = "backup-" + instanceId + "-";
                List<String> during = new ArrayList<>();
                FakeNativeDaemons.WORK_PATHS.clear();
                FakeNativeDaemons.DURING_EXPORT.set(() -> during.add(startingWith(installation, own) + " "
                    + startingWith(work, own)));
                int first = backups.backupNow(instanceId);
                backups.backupNow(instanceId);
                assertThat(Files.exists(folder.resolve(remoteKeyOf(first)))).as("step 2: in the area's folder").isTrue();
                assertThat(during).as("step 2: while the export is written, none in staging_path, one on the area")
                    .containsExactly("0 1");
                assertThat(FakeNativeDaemons.WORK_PATHS).as("step 2: every export written in the area's work folder")
                    .isNotEmpty().allMatch(path -> path.startsWith(work) && !path.startsWith(installation));
                assertThat(startingWith(installation, own) + " " + startingWith(work, own))
                    .as("step 2: nothing of it left in either after").isEqualTo("0 0");
                assertThat(violationKeys(catchThrowable(() -> StorageAreas.requireUnused(HostModel.localHostRow(),
                    root.toString())))).as("step 2: the area keeps the storage").isEqualTo("storage_area_backups ");

                // 3. The drive away: its folder gone from beneath the empty mount point. The next backup, a restore and
                //    a prune are refused in words; every row stays, and nothing is made where the drive was.
                Path stagingFolder = root.resolve(PrivilegedHelper.STAGING_FOLDER);
                moved(folder, aside);
                moved(stagingFolder, stagingAside);
                FakeNativeDaemons.WORK_PATHS.clear();
                long rows = Models.get(InstanceBackupModel.class).find()
                    .where(InstanceBackupModel.INSTANCE_ID.eq(instanceId)).count();
                Throwable away = catchThrowable(() -> backups.backupNow(instanceId));
                assertThat(violationKeys(away)).as("step 3: the backup is refused").isEqualTo("backup_target_area_away ");
                assertThat(((Violations) away).all().getFirst().message().resolve(LocaleChain.ofTags("en"),
                        Zenit.getMessageResolver()))
                    .as("step 3: saying the storage is closed and why").contains("b1-on-rusty is closed")
                    .contains("is not there: the area's drive is away");
                assertThat(violationKeys(catchThrowable(() -> backups.restoreToNew(first, "b1-away", hostId))))
                    .as("step 3: a restore is refused, never read as no backup").isEqualTo("backup_target_area_away ");
                assertThat(violationKeys(catchThrowable(() -> PanelResourceCalls.create(HohenheimSlugs.ADMIN,
                        HohenheimSlugs.BACKUP_TARGETS, Map.of("name", "b1-typed", "kind",
                            LocalFolderStorageKind.ID.toString(), "settings",
                            Map.of("folder", root.resolve("typed").toString())), TenantConduits.operator()))))
                    .as("step 3: a new storage typed onto it is refused before its check makes the folder")
                    .isEqualTo("backup_target_area_choose ");
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 1);
                catchThrowable(() -> backups.pruneForRetention(instanceId));
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 7);
                assertThat(Models.get(InstanceBackupModel.class).find()
                        .where(InstanceBackupModel.INSTANCE_ID.eq(instanceId)).count())
                    .as("step 3: no row written, none pruned").isEqualTo(rows);
                assertThat(entries(root)).as("step 3: NOTHING beneath the mount point").isEmpty();
                assertThat(FakeNativeDaemons.WORK_PATHS).as("step 3: the guest never touched: nothing exported")
                    .isEmpty();

                // 3b. (B2) An upload an earlier process left on it, its copy maybe written: while the storage is closed
                //     the boot settle cannot read that, so the row stays uploading and says so, never FAILED on absence.
                String interruptedKey = "b2-interrupted-" + instanceId + ".hib";
                try {
                    Files.writeString(aside.resolve(interruptedKey), "committed-mid-crash");
                } catch (IOException impossible) {
                    throw new UncheckedIOException(impossible);
                }
                int interrupted = uploadingRow(instanceId, storageId, interruptedKey, Instant.ofEpochMilli(
                    ManagementFactory.getRuntimeMXBean().getStartTime()).minusSeconds(3600));
                InstanceBackups.recoverInterrupted();
                Row unsettled = Models.get(InstanceBackupModel.class).findById(interrupted);
                assertThat(unsettled.get(InstanceBackupModel.STATUS) + " " + unsettled.get(InstanceBackupModel.ERROR))
                    .as("step 3b: not known, not failed").isEqualTo(InstanceBackupModel.STATUS_UPLOADING + " "
                        + UploadLedger.UNKNOWN);

                // 4. Its pool closed: refused in the pool's words, its folder there or not.
                moved(aside, folder);
                moved(stagingAside, stagingFolder);
                pool.set(DiskPoolModel.SERVER_ID, local);
                pool.set(DiskPoolModel.NAME, "b1rusty");
                pool.set(DiskPoolModel.MOUNT_POINT, root.toString());
                pool.set(DiskPoolModel.TYPE, SingleDrivePoolType.ID.getPath());
                pool.set(DiskPoolModel.STATE, DiskPools.State.NOT_MOUNTED.token());
                pool.set(DiskPoolModel.PART_MIB, 256L);
                pool.set(DiskPoolModel.JOURNAL_MIB, 64L);
                Models.get(DiskPoolModel.class).save(pool);
                Throwable closed = catchThrowable(() -> backups.backupNow(instanceId));
                assertThat(((Violations) closed).all().getFirst().message().resolve(LocaleChain.ofTags("en"),
                        Zenit.getMessageResolver()))
                    .as("step 4: in the pool's words").contains("b1rusty is closed: one of its drives is not there");

                // 5. The drive back: the next backup lands, and the first restores as a new app.
                pool.set(DiskPoolModel.STATE, DiskPools.State.READY.token());
                Models.get(DiskPoolModel.class).save(pool);
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 7);
                FakeNativeDaemons.WORK_PATHS.clear();
                int next = backups.backupNow(instanceId);
                assertThat(Files.exists(folder.resolve(remoteKeyOf(next)))).as("step 5: the next one lands").isTrue();
                // 5b. Opened again by that backup, the storage settles the interrupted upload: FAILED, its copy gone.
                Row settled = Models.get(InstanceBackupModel.class).findById(interrupted);
                assertThat(settled.get(InstanceBackupModel.STATUS) + " " + Files.exists(folder.resolve(interruptedKey)))
                    .as("step 5b: settled once the storage is open").isEqualTo(InstanceBackupModel.STATUS_FAILED
                        + " false");
                int copy = backups.restoreToNew(first, "b1-restored", hostId).instanceId();
                restored.add(copy);
                assertThat(copy).as("step 5: the first restored, as a new app").isNotEqualTo(instanceId);
                assertThat(Models.get(InstanceModel.class).findById(copy)).as("step 5: and there").isNotNull();
                assertThat(FakeNativeDaemons.WORK_PATHS).as("step 5: the backup's export and the restore's import on"
                    + " the area's work folder").hasSizeGreaterThanOrEqualTo(2).allMatch(path -> path.startsWith(work));

                // 6. A storage too small for the backup: refused before anything stops, in words.
                Row owner = Models.get(InstanceModel.class).findById(instanceId);
                Throwable small = catchThrowable(() -> InstanceBackups.judgeTargetRoom(owner, "b1-on-rusty",
                    3L * 1024 * 1024 * 1024, 2L * 1024 * 1024 * 1024));
                assertThat(violationKeys(small)).as("step 6: refused").isEqualTo("instance_backup_no_target_room ");
                var said = ((Violations) small).all().getFirst().message().args();
                assertThat(String.valueOf(said.get("free")) + " " + said.get("needed") + " " + said.get("storage"))
                    .as("step 6: what is free and what is needed").isEqualTo("3221225472 4294967296 b1-on-rusty");

                // 7. A storage on no storage area works in staging_path, as before.
                FakeNativeDaemons.WORK_PATHS.clear();
                backups.backupNow(instanceId, targetId, target);
                assertThat(FakeNativeDaemons.WORK_PATHS).as("step 7: its export written in staging_path")
                    .isNotEmpty().allMatch(path -> path.startsWith(installation));

                // 8. What a backup or a restore cut off in the middle left in the area's work folder and in
                //    staging_path is swept by the boot sweep; what this process works on now, an in-place restore's way
                //    back (a restart puts back from it), what a restore still recorded names and a name no restore
                //    writes stay.
                Path cut = work.resolve("backup-" + instanceId + "-cut");
                Path live = work.resolve("restore-" + instanceId + "-" + UtcStamp.now());
                try {
                    Files.createDirectories(cut);
                    Files.writeString(cut.resolve("instance.tar"), "half an export");
                    Files.createDirectories(live);
                } catch (IOException impossible) {
                    throw new UncheckedIOException(impossible);
                }
                leftEarlier(cut);
                Path cutRestore = leftEarlier(installation.resolve("restore-9-20261201-101010"));
                Path cutInPlace = leftEarlier(installation.resolve("restore-in-place-9-20261201-101010"));
                Path wayBack = leftEarlier(installation.resolve("restore-way-back-" + instanceId + "-20261201-101010"));
                Path recorded = leftEarlier(installation.resolve("restore-in-place-8-20261201-101010"));
                Path notOne = leftEarlier(installation.resolve("restore-notes"));
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
                    .assign(InstanceModel.RESTORE_SETTLED, InstanceModel.STATUS_STOPPED)
                    .assign(InstanceModel.RESTORE_MADE, "volume data " + recorded.toAbsolutePath().resolve("data.tar"))
                    .bypassBehaviours().updateAll();
                try {
                    InstanceBackups.recoverInterrupted();
                } finally {
                    Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
                        .assign(InstanceModel.RESTORE_SETTLED, (Object) null)
                        .assign(InstanceModel.RESTORE_MADE, (Object) null).bypassBehaviours().updateAll();
                }
                assertThat(Files.exists(cut) + " " + Files.exists(cutRestore) + " " + Files.exists(cutInPlace))
                    .as("step 8: the cut-off backup's and restores' leftovers swept").isEqualTo("false false false");
                assertThat(Files.exists(live) + " " + Files.exists(wayBack) + " " + Files.exists(recorded) + " "
                        + Files.exists(notOne))
                    .as("step 8: the live one, the way back, the recorded one and another name kept")
                    .isEqualTo("true true true true");
                List.of(live, wayBack, recorded, notOne).forEach(FileTrees::deleteQuietly);
            } finally {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 7);
                restored.forEach(service::destroy);
                Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.INSTANCE_ID.eq(instanceId))
                    .delete();
                service.destroy(instanceId);
                if (pool.get(DiskPoolModel.ID) != null) {
                    HardDeletes.row(Models.get(DiskPoolModel.class), pool);
                }
                Models.get(BackupTargetModel.class).find().where(BackupTargetModel.ID.in(storages)).delete();
                Models.get(StorageAreaModel.class).find().where(StorageAreaModel.ID.in(List.of(rusty, joined)))
                    .delete();
            }
        });
    }

    /** @return the names in a folder */
    private static List<String> entries(Path folder) {
        try (var listed = Files.list(folder)) {
            return listed.map(entry -> entry.getFileName().toString()).toList();
        } catch (IOException unread) {
            throw new UncheckedIOException(unread);
        }
    }

    /** @return how many names in a folder start with {@code prefix}, none for a folder that is not there */
    private static long startingWith(Path folder, String prefix) {
        if (!Files.isDirectory(folder)) {
            return 0;
        }
        return entries(folder).stream().filter(name -> name.startsWith(prefix)).count();
    }

    /** Moves a folder, as a drive taken away and put back moves what its mount point shows. */
    private static void moved(Path from, Path to) {
        try {
            Files.move(from, to);
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }

    /** @return a folder made as an earlier process left it, written before this one started */
    private static Path leftEarlier(Path folder) {
        try {
            Files.createDirectories(folder);
            Files.setLastModifiedTime(folder, FileTime.from(Instant.ofEpochMilli(
                ManagementFactory.getRuntimeMXBean().getStartTime()).minusSeconds(3600)));
        } catch (IOException impossible) {
            throw new UncheckedIOException(impossible);
        }
        return folder;
    }

    // -- fixtures -------------------------------------------------------------

    private static String remoteKeyOf(int backupId) {
        return BackupLaneFixture.remoteKeyOf(backupId);
    }

    /** @return the code of a backup of the instance stored in the target's folder, of the given size */
    private static String keptBackup(int instanceId, Row target, long size) {
        Row kept = Models.get(InstanceBackupModel.class).createEmptyRow();
        kept.set(InstanceBackupModel.INSTANCE_ID, instanceId);
        kept.set(InstanceBackupModel.TARGET_ID, target.get(BackupTargetModel.ID));
        kept.set(InstanceBackupModel.REMOTE_KEY, "kept-beside-" + Uuids.v7());
        kept.set(InstanceBackupModel.SIZE_BYTES, size);
        Models.get(InstanceBackupModel.class).save(kept);
        return RecordCodes.codeUnjudged(InstanceBackupModel.MODEL_ID, String.valueOf((Object) kept.get(
            InstanceBackupModel.ID)));
    }

    /**
     * Notes, among the host's volume acts, whether the workload stood stopped at the next snapshot and when it is next
     * started.
     */
    private static void watchInstant(String handle) {
        FakeNativeDaemons.STOP_GRACES.remove(handle);
        FakeHostVolumes.SEEN.clear();
        FakeHostVolumes.DURING_SNAPSHOT.set(() -> FakeHostVolumes.SEEN.add(
            FakeNativeDaemons.STOP_GRACES.containsKey(handle) ? "stopped" : "running"));
        FakeNativeDaemons.DURING_START.set(() -> FakeHostVolumes.SEEN.add("start"));
    }

    /** @return what {@link #watchInstant} saw, a snapshot's own name cut after its "@" */
    private static List<String> instantSeen() {
        return FakeHostVolumes.SEEN.stream().map(seen -> seen.replaceAll("@.*", "@")).toList();
    }

    private static String violationKeys(Throwable thrown) {
        assertThat(thrown).as("a Violations refusal was thrown").isInstanceOf(Violations.class);
        StringBuilder keys = new StringBuilder();
        for (var violation : ((Violations) thrown).all()) {
            keys.append(violation.message().key()).append(' ');
        }
        return keys.toString();
    }

    /** @return the plain value an app holds under Hohenheim's address's name as its own, null when it holds none */
    private static String legacyUrlOf(int instanceId) {
        Row row = Models.get(InstanceVariableModel.class).find()
            .where(InstanceVariableModel.INSTANCE_ID.eq(instanceId))
            .where(InstanceVariableModel.KEY.eq(SystemVariables.URL)).first();
        return row == null || SystemVariables.isMarked(row) ? null : row.get(InstanceVariableModel.PLAIN_VALUE);
    }

    private static int instanceRecord(String name, int serverId) {
        return BackupLaneFixture.instanceRecord(name, serverId);
    }

    /** Step 7b of the journey above, on the same app. */
    private static void writeOnceSteps(@NonNull InstanceBackups backups, int liveId, int spareId, int targetId,
                                       @NonNull StorageAdapter target, @NonNull FakeHostVolumes storage,
                                       @NonNull String hostName, @NonNull List<Integer> restored) {
        try {
            UUID admin = ApiSupport.user("photos-admin-" + UUID.randomUUID() + "@hohenheim.local", "Photos Admin");
            GrantService.createDirectGrant(GrantSubjectType.USER, admin, HohenheimSources.ADMIN_ACCESS.value(), true);
            // 7b. A folder whose files never change: its files are sent beside the archive, which names their list, and
            //     the next backup sends the new ones alone.
            Row photos = InstanceVolumes.declare(liveId, "photos", "/photos", null, false);
            photos.set(InstanceVolumeModel.WRITE_ONCE, true);
            Models.get(InstanceVolumeModel.class).save(photos);
            Long archived = InstanceVolumes.usedBytesAll(liveId, hostName);
            InstanceVolumes.mountsFor(liveId, hostName, null);
            Path album = storage.directoryOf(hostName, InstanceVolumes.hostPathFor(liveId, "photos"));
            write(album.resolve("2026/12/aa11"), "first photo");
            write(album.resolve("2026/12/bb22"), "other photo");
            write(album.resolve("empty"), "");
            assertThat(InstanceVolumes.usedBytesAll(liveId, hostName))
                .as("step 7b: they ask no room where the archive is built").isEqualTo(archived);
            int firstPhotos = backups.backupNow(liveId, targetId, target);
            write(album.resolve("2026/12/cc33"), "third photo");
            //     A second name of a file is a file of its own there, never a link the archive's reader leaves out; its
            //     bytes are sent once.
            Files.createLink(album.resolve("2026/12/cc33-again"), album.resolve("2026/12/cc33"));
            int secondPhotos = backups.backupNow(liveId, targetId, target);
            assertThat(List.of(photosSent(firstPhotos), photosSent(secondPhotos)))
                .as("step 7b: THE ASSERTION, files held, sent, gone and changed of each night; the first says of"
                    + " neither, as it has nothing to compare with")
                .containsExactly("3 3 null null", "5 1 0 0");
            assertThat(InstanceBackupModel.notKeptOf(Models.get(InstanceBackupModel.class)
                .findById(secondPhotos))).as("step 7b: photos is not said to be left out")
                .containsExactly("cache");
            //     A file changed and one gone after all are counted, and the backup before still holds both: a
            //     restore in place puts back what is missing or differs and leaves the later file.
            write(album.resolve("2026/12/aa11"), "first photo, retouched");
            Files.delete(album.resolve("2026/12/bb22"));
            write(album.resolve("2026/12/dd44"), "fourth photo");
            //     The app adds a photo each time the folder is looked at: those of the first two looks are sent, the last
            //     one is the next backup's, and the new time of the folder it lies in fails nothing.
            int[] look = new int[1];
            FakeHostVolumes.DURING_LIST.set(() -> write(album.resolve("later-" + ++look[0]), "later " + look[0]));
            int thirdPhotos = backups.backupNow(liveId, targetId, target);
            FakeHostVolumes.DURING_LIST.set(null);
            assertThat(List.of(photosSent(thirdPhotos), alerted(liveId)))
                .as("step 7b: THE ASSERTION, one gone and one changed are said, and alerted once")
                .containsExactly("7 4 1 1", "1 Files that should never change did");
            backups.restoreInPlace(secondPhotos, "photos", () -> { });
            assertThat(List.of(Files.readString(album.resolve("2026/12/aa11")),
                    Files.readString(album.resolve("2026/12/bb22")),
                    Files.readString(album.resolve("2026/12/dd44"))))
                .as("step 7b: THE ASSERTION, put back beside the later file")
                .containsExactly("first photo", "other photo", "fourth photo");
            //     A restore as a new app brings the photos of that night with it, the mark too.
            int withPhotos = backups.restoreToNew(secondPhotos, "hv-photos", spareId).instanceId();
            restored.add(withPhotos);
            Path album2 = storage.directoryOf("backup-volume-spare",
                InstanceVolumes.hostPathOrPlacement(withPhotos, "photos"));
            assertThat(List.of(Files.readString(album2.resolve("2026/12/aa11")),
                    Files.readString(album2.resolve("2026/12/cc33")),
                    Files.readString(album2.resolve("2026/12/cc33-again")),
                    Files.exists(album2.resolve("2026/12/dd44")), Files.size(album2.resolve("empty")),
                    InstanceVolumes.writeOnceFor(withPhotos).size()))
                .as("step 7b: THE ASSERTION, the photos of that backup and no later one")
                .containsExactly("first photo", "third photo", "third photo", false, 0L, 1);
            //     Folders inside it that are an exception: one left out holds even a link and comes back empty, one whose
            //     files do change is held as it is, and no file of either that changed or went is told.
            write(album.resolve("tmp/half"), "ha");
            Files.createSymbolicLink(album.resolve("tmp/link"), Path.of("half"));
            write(album.resolve("derived/small"), "small");
            write(album.resolve("derived/old"), "old");
            Row mixed = InstanceVolumes.writeOnceFor(liveId).getFirst();
            mixed.set(InstanceVolumeModel.LEFT_OUT, List.of("tmp"));
            mixed.set(InstanceVolumeModel.CHANGING, List.of("derived"));
            Models.get(InstanceVolumeModel.class).save(mixed);
            backups.backupNow(liveId, targetId, target);
            assertThat(alerted(liveId)).as("step 7b: the photo the restore put back differs from the night before")
                .isEqualTo("2 Files that should never change did");
            write(album.resolve("derived/small"), "small, made anew");
            Files.delete(album.resolve("derived/old"));
            Files.delete(album.resolve("tmp/half"));
            int mixedPhotos = backups.backupNow(liveId, targetId, target);
            assertThat(List.of(photosSent(mixedPhotos).endsWith(" 1 0 0"), alerted(liveId)))
                .as("step 7b: THE ASSERTION, sent anew and nothing to tell")
                .containsExactly(true, "2 Files that should never change did");
            int withMixed = backups.restoreToNew(mixedPhotos, "hv-mixed", spareId).instanceId();
            restored.add(withMixed);
            Path album3 = storage.directoryOf("backup-volume-spare",
                InstanceVolumes.hostPathOrPlacement(withMixed, "photos"));
            assertThat(List.of(Files.readString(album3.resolve("derived/small")),
                    Files.isDirectory(album3.resolve("tmp")), Files.exists(album3.resolve("tmp/link")),
                    InstanceVolumes.writeOnceFor(withMixed).getFirst().get(InstanceVolumeModel.LEFT_OUT)))
                .as("step 7b: THE ASSERTION, as it was, the folder left out empty and said again")
                .containsExactly("small, made anew", true, false, List.of("tmp"));
            appDeletesSteps(backups, liveId, targetId, target, album);
            //     A move and a copy would lose them: refused in words. One object missing refuses the restore.
            assertThat(Objects.requireNonNull(InstanceBackups.moveRefusal(Models.get(InstanceModel.class)
                .findById(liveId))).key()).as("step 7b: no move without them")
                .isEqualTo("volume_write_once_move");
            String photoList = String.valueOf(InstanceBackupModel.writeOnceOf(Models.get(
                InstanceBackupModel.class).findById(secondPhotos)).getFirst().get("key"));
            String objects = photoList.substring(0, photoList.lastIndexOf("/lists/")) + "/objects/";
            int held = target.list(objects).size();
            write(album.resolve("a-link-stands-here"), "x");
            Files.delete(album.resolve("a-link-stands-here"));
            Files.createSymbolicLink(album.resolve("a-link-stands-here"), Path.of("empty"));
            assertThat(catchThrowable(() -> backups.backupNow(liveId, targetId, target)))
                .as("step 7b: a link is no file it can hold: refused, never left out unsaid")
                .isInstanceOf(Violations.class);
            Files.delete(album.resolve("a-link-stands-here"));
            assertThat(target.list(objects)).as("step 7b: and a failed backup takes nothing away").hasSize(held);
            target.delete(target.list(objects).iterator().next());
            assertThat(catchThrowable(() -> {
                backups.restoreInPlace(firstPhotos, "photos", () -> { });
                backups.restoreInPlace(secondPhotos, "photos", () -> { });
            })).as("step 7b: THE ASSERTION, a missing object refuses the restore naming its file").isNotNull();
            Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.INSTANCE_ID.eq(liveId))
                .where(InstanceVolumeModel.NAME.eq("photos")).delete();
        } catch (IOException unexpected) {
            throw new UncheckedIOException(unexpected);
        }
    }

    /** Step 7c: the app of those photos deletes files of its own. */
    private static void appDeletesSteps(@NonNull InstanceBackups backups, int liveId, int targetId,
                                        @NonNull StorageAdapter target, @NonNull Path album) throws IOException {
        // 7c. Said of the volume, a vanished file is ordinary: counted on the backup's own line and told by its run,
        //     alerted to nobody, and the backup before still brings it back.
        Row photos = InstanceVolumes.writeOnceFor(liveId).getFirst();
        photos.set(InstanceVolumeModel.APP_DELETES, true);
        Models.get(InstanceVolumeModel.class).save(photos);
        for (int n = 0; n < 12; n++) write(album.resolve("films/" + n), "film " + n);
        int whole = backups.backupNow(liveId, targetId, target);
        int held = photosHeld(whole);
        Files.delete(album.resolve("2026/12/bb22"));
        Files.delete(album.resolve("2026/12/dd44"));
        int[] deleted = new int[1];
        assertThat(toldKeys(() -> deleted[0] = backups.backupNow(liveId, targetId, target)))
            .as("step 7c: its run says it").contains("volume_write_once_gone")
            .doesNotContain("volume_write_once_differs");
        assertThat(List.of(photosSent(deleted[0]), alerted(liveId), McpCalls.readLinesNamed(
                InstanceBackupModel.MODEL_ID, deleted[0], TenantConduits.operator(), "write_once")))
            .as("step 7c: THE ASSERTION, two gone, counted and not alerted")
            .containsExactly(held - 2 + " 0 2 0", "2 Files that should never change did", List.of("photos: "
                + (held - 2) + " files; 0 sent with this backup, 2 gone and 0 changed since the backup before"));
        // Packed: every film goes and another file takes its place, more than a quarter of the folder in one night.
        for (int n = 0; n < 12; n++) {
            Files.delete(album.resolve("films/" + n));
            write(album.resolve("films/" + n + ".packed"), "packed " + n);
        }
        int packed = backups.backupNow(liveId, targetId, target);
        assertThat(List.of(photosSent(packed), alerted(liveId)))
            .as("step 7c: THE ASSERTION, twelve gone and twelve came: nothing was lost")
            .containsExactly(held - 2 + " 12 12 0", "2 Files that should never change did");
        // A file that changed is told as ever, one that went beside it is not blamed.
        write(album.resolve("2026/12/aa11"), "first photo, written over by its app");
        Files.delete(album.resolve("2026/12/cc33"));
        int changed = backups.backupNow(liveId, targetId, target);
        assertThat(List.of(photosSent(changed), alerted(liveId)))
            .as("step 7c: THE ASSERTION, a changed file alerts")
            .containsExactly(held - 3 + " 1 1 1", "3 Files that should never change did");
        // Ten of the films at once and nothing in their place, a quarter of the folder and more.
        for (int n = 0; n < 10; n++) Files.delete(album.resolve("films/" + n + ".packed"));
        int lost = backups.backupNow(liveId, targetId, target);
        assertThat(List.of(photosSent(lost), alerted(liveId)))
            .as("step 7c: THE ASSERTION, so many at once alert").containsExactly(held - 13 + " 0 10 0",
                "4 Very many files went from a folder at once");
        backups.restoreInPlace(changed, "photos", () -> { });
        assertThat(Files.readString(album.resolve("films/9.packed"))).as("step 7c: the backup before holds them")
            .isEqualTo("packed 9");
        // The list of the backup before (the one the restore took first) cannot be read: what changed or went is said
        // to be not known, never none.
        Row newest = Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.INSTANCE_ID.eq(liveId))
            .orderBy(InstanceBackupModel.ID, SortOrder.DESC).first();
        assertThat(newest.get(InstanceBackupModel.ID)).as("step 7c: the restore's own backup").isGreaterThan(lost);
        target.delete(String.valueOf(InstanceBackupModel.writeOnceOf(newest).getFirst().get("key")));
        int[] blind = new int[1];
        assertThat(toldKeys(() -> blind[0] = backups.backupNow(liveId, targetId, target)))
            .as("step 7c: its run says so").contains("volume_write_once_not_compared");
        assertThat(List.of(photosSent(blind[0]).endsWith(" null null"), alerted(liveId).charAt(0),
                McpCalls.readLinesNamed(InstanceBackupModel.MODEL_ID, blind[0], TenantConduits.operator(), "write_once")
                    .getFirst().endsWith("sent with this backup, not compared with an earlier one")))
            .as("step 7c: THE ASSERTION, no count claimed").containsExactly(true, '4', true);
        // Down to nothing at all is told however few they were.
        for (Path file : allFiles(album)) Files.delete(file);
        backups.backupNow(liveId, targetId, target);
        write(album.resolve("2027/01/ee55"), "fifth photo");
        backups.backupNow(liveId, targetId, target);
        Files.delete(album.resolve("2027/01/ee55"));
        backups.backupNow(liveId, targetId, target);
        assertThat(alerted(liveId)).as("step 7c: THE ASSERTION, an emptied folder alerts, its one file too")
            .isEqualTo("6 Very many files went from a folder at once");
        photos.set(InstanceVolumeModel.APP_DELETES, false);
        Models.get(InstanceVolumeModel.class).save(photos);
        write(album.resolve("empty"), "");
    }

    private static @NonNull List<Path> allFiles(@NonNull Path folder) throws IOException {
        try (Stream<Path> files = Files.walk(folder)) {
            return files.filter(file -> !Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)).toList();
        }
    }

    private static @NonNull List<String> toldKeys(@NonNull Runnable work) {
        return OperationTold.around(() -> {
            work.run();
            return null;
        }).told().stream().map(Microcopy::key).toList();
    }

    /** @return how often an administrator was alerted about the app's folders and the headline of the last time */
    private static @NonNull String alerted(int instanceId) {
        Row item = Models.get(NotificationInboxModel.class).find().noCache()
            .where(NotificationInboxModel.REPEAT_KEY.eq(NotificationEvents.WRITE_ONCE_DIFFERS.token() + ":"
                + Alerts.about(InstanceModel.MODEL_ID, instanceId))).first();
        return item == null ? "none" : item.get(NotificationInboxModel.REPEATS) + " "
            + item.get(NotificationInboxModel.TITLE);
    }

    private static int photosHeld(int backupId) {
        return ((Number) InstanceBackupModel.writeOnceOf(Models.get(InstanceBackupModel.class).findById(backupId))
            .getFirst().get("files")).intValue();
    }

    /** @return the files a backup holds of its write-once folder, those it sent, and those gone and changed */
    private static @NonNull String photosSent(int backupId) {
        Map<String, Object> folder = InstanceBackupModel.writeOnceOf(Models.get(InstanceBackupModel.class)
            .findById(backupId)).getFirst();
        return folder.get("files") + " " + folder.get("sent") + " " + folder.get("gone") + " " + folder.get("changed");
    }
}
