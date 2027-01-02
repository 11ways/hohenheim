package be.elevenways.hohenheim.test.docker;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.auth.server.ApiKeyService;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.VariableDelivery;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.BuildOperationModel;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.cms.InstanceAttention;
import be.elevenways.hohenheim.server.cms.HostAttention;
import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.OperationStatus;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.application.ArtifactDeploys;
import be.elevenways.hohenheim.server.application.ReleaseEngine;
import be.elevenways.hohenheim.server.application.SourceMarks;
import be.elevenways.hohenheim.server.backup.BackupArchive;
import be.elevenways.hohenheim.server.backup.BackupCipher;
import be.elevenways.hohenheim.server.backup.BackupKeys;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.backup.BackupRun;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseContainerKind;
import be.elevenways.hohenheim.server.database.DatabaseEngines;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.DatabaseRestores;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.database.DumpForm;
import be.elevenways.hohenheim.server.database.DumpSource;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.database.TenantDatabases;
import be.elevenways.zenit.server.storage.LocalDiskStorageAdapter;
import be.elevenways.zenit.server.storage.LocalFolderStorageKind;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.DockerStreamConnection;
import be.elevenways.hohenheim.server.docker.DockerStreamTransport;
import be.elevenways.hohenheim.server.docker.DockerTransport;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.ReleaseKind;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.AreaData;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.server.backup.FoundBackups;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.InstanceSnapshots;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.ReleaseCopies;
import be.elevenways.hohenheim.server.instance.RestoreWaits;
import be.elevenways.hohenheim.server.instance.RuntimeImageBuilds;
import be.elevenways.hohenheim.server.instance.RuntimeImageSeeder;
import be.elevenways.hohenheim.server.instance.RuntimeImages;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.instance.WorkspaceUids;
import be.elevenways.hohenheim.server.instance.WriteOnceFolders;
import be.elevenways.hohenheim.server.runtime.ConsoleStreamSupport;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.FileStagingSupport;
import be.elevenways.hohenheim.server.runtime.ImageIdentity;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.test.instance.BackupLaneFixture;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.hohenheim.test.instance.ForwardingKindHandler;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.server.runtime.LinkNetworkSupport;
import be.elevenways.hohenheim.server.runtime.PreDeploySupport;
import be.elevenways.hohenheim.server.runtime.VolumeSnapshotSupport;
import be.elevenways.hohenheim.server.sandbox.SandboxFolders;
import be.elevenways.hohenheim.server.sandbox.SandboxKeys;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.ZenitPlacementSurface;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.database.DumpTargetFixture;
import be.elevenways.hohenheim.test.database.EngineHandles;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolver;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.protoblast.common.thread.ExecutionContext;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.task.record.StepFailurePolicy;
import be.elevenways.zenit.server.microcopy.ShippedCatalogs;
import be.elevenways.zenit.server.operation.OperationCall;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.orm.crypto.EncryptionKeyring;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.orm.SharedPostgres;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import be.elevenways.zenit.server.orm.seed.Seeds;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.server.task.record.RecordSchedules;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** Public backup/restore orchestration with real archive crypto and real HTTP health probes.
 * The fixture is deliberately stateless: bind-volume bytes and kernel quota enforcement remain
 * live-lane proof, not something this in-memory Docker runtime pretends to implement. */
class ApplicationBackupRecoveryTest {
    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** Every journey keeps its folders in a directory of its own, as a server of its own does on its own disk. */
    @BeforeEach
    void aStorageOfItsOwn() {
        Db.run(APP.database(), () -> {
            HostFixtures.newStorage(HostModel.localHostId());
            // The apps of the journey before lived on that journey's disk.
            Models.get(InstanceModel.class).find().where(InstanceModel.HOST_ID.eq(HostModel.localHostId()))
                .assign(InstanceModel.HOST_ID, null).updateAll();
        });
    }

    private static final String IMAGE = "sha256:" + "a".repeat(64);
    private static final byte[] IMAGE_BYTES = "immutable exported image fixture".getBytes(StandardCharsets.UTF_8);
    /** The Incus server on the app's own machine that keeps the app's folders (step 7). */
    private static final String FOLDER_SERVER = "backup-folders-incus";
    /** The storage the app's folder backups go to (step 7). */
    private static final String FOLDER_TARGET = "backup-folders-target";
    /** An application id no record holds, whose source fingerprint reads no variable and no database. */
    private static final int PINNED_APP = 987654;
    /**
     * The source fingerprint of {@code PINNED_APP} with the fixture settings of step 7a, as the build before allowances
     * were left out of it (76e946e86) computes it: ReleaseEngine.fingerprint's text, hashed.
     */
    private static final String PINNED_FINGERPRINT = "03e3fa712a2605ecd9b894c76ccc90276341fc5cb6e23b6673d9ebdad499c514";

    @Test
    void restoreSurvivesSourceAndImageLossAndFailedCaptureRestartsSameRelease(@TempDir Path tmp)
            throws Exception {
        var datasource = APP.database();
        FakeDockerDaemon daemon = new FakeDockerDaemon();
        daemon.install();
        SnapshotRuntime runtime = new SnapshotRuntime(daemon.runtime());
        InstanceKinds.replace(new SnapshotKind(runtime));
        ImageTransport transport = new ImageTransport(daemon);
        String priorData = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.DATA_PATH);
        DockerClient.overrideLocalTransportForTest(() -> transport);
        String priorStaging = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Backup.STAGING_PATH);
        String priorImages = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sandboxes.ALLOWED_IMAGES);
        String priorMainUrl = ServerSettings.VALUES.getValue(ServerSettings.Network.MAIN_URL);
        // The app is allowed sandboxes, so it holds its sandbox key and Hohenheim's address: neither may ride its
        // backup into the app restored from it.
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.ALLOWED_IMAGES,
            "fake/sandbox:1@sha256:" + "cd34".repeat(16));
        ServerSettings.VALUES.setValue(ServerSettings.Network.MAIN_URL, "https://backup-recovery.example");
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH, tmp.resolve("data").toString());
        FieldEncryption.installKeyring(EncryptionKeyring.loadOrCreate(tmp.resolve("ring.keys")));
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.STAGING_PATH, tmp.resolve("staging").toString());
        try {
            Db.run(datasource, () -> {
                HostFixtures.admitLocal();
                // An application is placed only where its data root can enforce a quota (the kind-on-host verdict
                // the restore below is judged by), so the local host carries one.
                HostFixtures.giveLocalVolumeQuota();
                try {
                    Row image = Models.get(RuntimeImageModel.class).createEmptyRow();
                    image.set(RuntimeImageModel.NAME, "backup-runtime");
                    image.set(RuntimeImageModel.DOCKER_IMAGE, "fake/runtime:1");
                    image.set(RuntimeImageModel.BUILD_CONTEXT, "images/java-25");
                    image.set(RuntimeImageModel.DEFAULT_COMMAND, "java -jar app.jar");
                    image.set(RuntimeImageModel.DEFAULT_PORT, 8080);
                    Models.get(RuntimeImageModel.class).save(image);
                    Row app = Models.get(InstanceModel.class).createEmptyRow();
                    app.set(InstanceModel.NAME, "backup-upload-app");
                    app.set(InstanceModel.KIND, "hohenheim:application");
                    app.set(InstanceModel.HOST_ID, HostModel.localHostId());
                    app.set(InstanceModel.RUNTIME_IMAGE_ID, image.get(RuntimeImageModel.ID));
                    // Its operator allows it sandboxes from the start, so it holds its key; its folder allowance comes
                    // after its release (step 7), as an operator gives one to a running app. Its process limit is
                    // above the server's default, which an operator's restore keeps (step 8).
                    app.set(InstanceModel.SETTINGS, Map.of(ApplicationKind.SANDBOXES.getName(), 1,
                        ApplicationKind.SANDBOX_MEMORY_MB.getName(), 128,
                        ApplicationKind.SANDBOXES_ALLOWED.getName(), 1,
                        ApplicationKind.SANDBOX_MEMORY_ALLOWED_MB.getName(), 128,
                        ApplicationKind.PROCESS_LIMIT.getName(), 2048));
                    Models.get(InstanceModel.class).save(app);
                    int appId = app.get(InstanceModel.ID);
                    // 0. (RB1) Its kept folder settings and its folder cache that is not kept, on its machine's storage
                    //    (directories here, Btrfs on a server): each backup holds settings still at one instant.
                    FakeHostVolumes volumes = FakeHostVolumes.install();
                    InstanceVolumes.declare(appId, "settings", "/data/settings", 8L << 20, false, false, null);
                    InstanceVolumes.markKept(InstanceVolumes.declare(appId, "cache", "/data/cache", null, false, false,
                        null), false);
                    String here = HostModel.nameOf(HostModel.localHostId());
                    new InstanceVariables().setValue(appId, null, "TOKEN",
                        InstanceVariableModel.KIND_SECRET, "secret-survives-host-loss");
                    ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.SANDBOXES, () -> SandboxKeys.reconcile());
                    String sandboxKey = systemHeld(appId, SandboxKeys.KEY_VARIABLE);
                    assertThat(sandboxKey).as("the allowed app holds its sandbox key").isNotBlank();
                    assertThat(SandboxKeys.appOf(ApiKeyService.presented(sandboxKey)))
                        .as("the key is the app's own").isNotNull()
                        .extracting(row -> row.get(InstanceModel.ID)).isEqualTo(appId);
                    assertThat(systemHeld(appId, SandboxKeys.ADDRESS_VARIABLE)).as("and Hohenheim's address")
                        .isEqualTo("https://backup-recovery.example");
                    Path jar = tmp.resolve("app.jar");
                    try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
                        zip.putNextEntry(new ZipEntry("app.txt"));
                        zip.write("uploaded-source".getBytes(StandardCharsets.UTF_8));
                        zip.closeEntry();
                    }
                    byte[] source = Files.readAllBytes(jar);
                    ArtifactDeploys.restoreSource(appId, jar);
                    int servingId = ApplicationReleases.restore(appId, onImage(image), ignored -> {}).instanceId();
                    Path settingsDir = Files.createDirectories(volumes.directoryOf(here,
                        InstanceVolumes.hostPathFor(appId, "settings")));
                    Path cacheDir = Files.createDirectories(volumes.directoryOf(here,
                        InstanceVolumes.hostPathFor(appId, "cache")));
                    Files.writeString(settingsDir.resolve("conf.txt"), "as backed up");
                    Files.writeString(cacheDir.resolve("temp.txt"), "cached");
                    String servingHandle = FakeDockerDaemon.handleOf(servingId);
                    assertThat(runtime.staged).as("the app's release is handed the key as its file")
                        .contains(servingHandle + " " + VariableDelivery.filePath(SandboxKeys.KEY_VARIABLE));
                    var target = new LocalDiskStorageAdapter(tmp.resolve("target"));
                    InstanceBackups backups = new InstanceBackups();

                    int stopsBeforeMismatch = daemon.callCount("stop:" + servingHandle);
                    new InstanceVariables().setValue(appId, null, "TOKEN",
                        InstanceVariableModel.KIND_SECRET, "unapplied-secret");
                    Throwable unappliedSecret = catchThrowable(() -> backups.backupNow(appId, null, target));
                    assertThat(unappliedSecret).isInstanceOf(Violations.class);
                    assertThat(unappliedSecret.toString()).doesNotContain("unapplied-secret");
                    assertThat(daemon.callCount("stop:" + servingHandle)).isEqualTo(stopsBeforeMismatch);
                    assertThat(new InstanceService().resolve(servingId).spec().env())
                        .containsEntry("TOKEN", "secret-survives-host-loss");
                    assertThat(Models.get(InstanceBackupModel.class).find()
                        .where(InstanceBackupModel.INSTANCE_ID.eq(appId)).count()).isZero();
                    // Returning to the running credentials makes the backup below coherent
                    // and, after source/image loss, demonstrably restorable.
                    new InstanceVariables().setValue(appId, null, "TOKEN",
                        InstanceVariableModel.KIND_SECRET, "secret-survives-host-loss");

                    runtime.failCapture = true;
                    assertThat(catchThrowable(() -> backups.backupNow(appId, null, target))).isNotNull();
                    assertThat(daemon.isRunning(servingHandle)).isTrue();
                    assertThat(ApplicationReleases.ownedServing(appId).get(InstanceModel.ID)).isEqualTo(servingId);
                    assertThat(Models.get(InstanceBackupModel.class).find()
                        .where(InstanceBackupModel.INSTANCE_ID.eq(appId))
                        .where(InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_COMPLETE)).count()).isZero();
                    assertThat(Models.get(InstanceBackupModel.class).find()
                        .where(InstanceBackupModel.INSTANCE_ID.eq(appId)).first()
                        .get(InstanceBackupModel.ERROR)).doesNotContain("secret-survives-host-loss");
                    runtime.failCapture = false;
                    int backupId = backups.backupNow(appId, null, target);
                    Row first = Models.get(InstanceBackupModel.class).findById(backupId);
                    assertThat(List.of(InstanceBackupModel.hostVolumesOf(first), InstanceBackupModel.notKeptOf(first)))
                        .as("step 0: THE ASSERTION, its kept folder rides the backup from its own instant, the other"
                            + " is named not kept")
                        .isEqualTo(List.of(List.of("settings"), List.of("cache")));
                    runtime.failStart = true;
                    assertThat(catchThrowable(() -> backups.backupNow(appId, null, target))).isNotNull();
                    assertThat(daemon.isRunning(servingHandle)).isFalse();
                    // Since 603c339f5 the row keeps the words unresolved (StoredRefusalWords), read in each reader's
                    // language, and the restart's reason is the deploy vocabulary's.
                    String restartPrefix = "The app could not be started again after the capture: ";
                    MessageResolver catalogs = new ShippedCatalogs();
                    assertThat(Models.get(InstanceBackupModel.class).find()
                        .where(InstanceBackupModel.INSTANCE_ID.eq(appId)).all().stream()
                        .map(row -> (String) row.get(InstanceBackupModel.ERROR))
                        .filter(Objects::nonNull)
                        .map(error -> HohenheimViolations.storedMessage(error).resolve(LocaleChain.ofTags("en"),
                            catalogs))
                        .filter(error -> error.startsWith(restartPrefix)
                            && error.length() > restartPrefix.length()))
                        .as("the failed row names the restart's own reason")
                        .hasSize(1);
                    assertThat(RecordedChanges.withFact(Models.get(InstanceModel.class), appId,
                            HohenheimActivityAction.BACKUP_FAILED).stream()
                        .map(recorded -> HohenheimViolations.storedText(String.valueOf(recorded.fact(
                            HohenheimActivityAction.BACKUP_FAILED).get(HohenheimActivityAction.REASON_KEY)))))
                        .as("the history names the failure with its reason")
                        .anyMatch(reason -> reason.contains("could not be started again after the capture: "));
                    runtime.failStart = false;
                    ApplicationReleases.inScopeUnchecked(appId, () -> new InstanceService().deploy(servingId));

                    // 7. The folders the app owns ride its backups and come back with them. A backup of an app
                    //    owning none names none: its manifest's shape is the one it had, its version 4 as before.
                    assertThat(InstanceBackupModel.foldersOf(Models.get(InstanceBackupModel.class).findById(backupId)))
                        .as("step 7: a backup of an app owning no folder names none").isEmpty();
                    Map<String, Object> plainSummary = RawValues.map((Object) Models.get(InstanceBackupModel.class)
                        .findById(backupId).get(InstanceBackupModel.SUMMARY));
                    assertThat(String.valueOf(plainSummary)).as("step 7: not even an empty list")
                        .doesNotContain("folders=");
                    assertThat(((Number) plainSummary.get("version")).intValue())
                        .as("step 7: THE ASSERTION, written as version 4, which a build before folders reads")
                        .isEqualTo(BackupManifest.VERSION_WITHOUT_FOLDERS);
                    // Its machine's Incus keeps the app's folders on a storage that keeps a size limit (one directory
                    // tree per host here); its backups go to a storage of its own.
                    Row incus = Models.get(HostModel.class).createEmptyRow();
                    incus.set(HostModel.NAME, FOLDER_SERVER);
                    incus.set(HostModel.MODE, HostModel.MODE_LOCAL);
                    incus.set(HostModel.RUNTIME, HostModel.RUNTIME_INCUS);
                    Models.get(HostModel.class).save(incus);
                    HostFixtures.giveVolumeQuota(incus.get(HostModel.ID));
                    Row storage = Models.get(BackupTargetModel.class).createEmptyRow();
                    storage.set(BackupTargetModel.NAME, FOLDER_TARGET);
                    storage.set(BackupTargetModel.KIND, LocalFolderStorageKind.ID.toString());
                    storage.set(BackupTargetModel.SETTINGS, Map.of(LocalFolderStorageKind.FOLDER.getName(),
                        Files.createDirectories(tmp.resolve("folder-target")).toString()));
                    Models.get(BackupTargetModel.class).save(storage);
                    Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(appId))
                        .assign(InstanceModel.BACKUP_TARGET_ID, storage.get(BackupTargetModel.ID)).updateAll();

                    // 7a. (review of 2026-12-08) Its operator allows it 64 MB of folders now, after its release: an
                    //     allowance is the operator's word, never part of what a release is made from, so no backup
                    //     is refused for it (7b) and the source fingerprint of an app with none set is the one its
                    //     releases recorded before allowances were left out, pinned here from that build.
                    //     (second review) A release a build before that recorded with an allowance set holds the
                    //     former form: it still backs up, and that backup records the new form on it, so the change
                    //     of the allowance that follows (48 to 64 MB) refuses no backup (7b).
                    allowFolders(appId, 48);
                    Row servingRow = ApplicationReleases.ownedServing(appId);
                    Row owner = Models.get(InstanceModel.class).findById(appId);
                    ReleaseEngine.SourceIdentity served = Objects.requireNonNull(
                        InstanceBackups.servingSource(owner, servingRow), "the source the release serves");
                    recordFingerprint(appId, servingRow.get(InstanceModel.ID), served.formerFingerprint());
                    assertThat(served.formerFingerprint()).as("step 7a: the former form differs, an allowance set")
                        .isNotEqualTo(served.fingerprint());
                    backups.backupNow(appId);
                    assertThat(ApplicationReleases.storedSettings(Models.get(InstanceModel.class)
                            .findById(servingRow.get(InstanceModel.ID))).get("source_fingerprint"))
                        .as("step 7a: THE ASSERTION, backed up, the release recording the new form from now on")
                        .isEqualTo(served.fingerprint());
                    allowFolders(appId, 64);
                    Map<String, Object> fixture = Map.of("image", "fixture/app:1", "container_port", 8080,
                        "environment_variables", Map.of("GREETING", "hello"));
                    Map<String, Object> allowed = new LinkedHashMap<>(fixture);
                    allowed.put(ApplicationKind.FOLDER_ALLOWED_MB.getName(), 64);
                    allowed.put(ApplicationKind.SANDBOXES_ALLOWED.getName(), 2);
                    assertThat(List.of(ReleaseEngine.sourceFingerprint(PINNED_APP, fixture),
                            ReleaseEngine.sourceFingerprint(PINNED_APP, allowed)))
                        .as("step 7a: THE ASSERTION, the pinned fingerprint, whatever the operator allows")
                        .isEqualTo(List.of(PINNED_FINGERPRINT, PINNED_FINGERPRINT));
                    // Two folders made through the app's own door, of 16 and 8 MB, each with a file in it; the
                    // operator takes the size limit of logs away (second review: it is backed up and made again so).
                    HttpResponse<String> made = call(sandboxKey, "POST", "/api/v1/sandbox-folders",
                        "{\"name\": \"notes\", \"quota_mb\": 16}");
                    assertThat(made.statusCode()).as("step 7a: made (%s)", made.body()).isEqualTo(201);
                    HttpResponse<String> madeLogs = call(sandboxKey, "POST", "/api/v1/sandbox-folders",
                        "{\"name\": \"logs\", \"quota_mb\": 8}");
                    assertThat(madeLogs.statusCode()).as("step 7a: made (%s)", madeLogs.body()).isEqualTo(201);
                    Row notes = ownedNamed(appId, "notes");
                    Row logs = ownedNamed(appId, "logs");
                    int group = notes.get(SharedFolderModel.GROUP_ID);
                    Path notesDir = volumes.directoryOf(FOLDER_SERVER, SharedFolders.hostPathOf(notes));
                    Path logsDir = volumes.directoryOf(FOLDER_SERVER, SharedFolders.hostPathOf(logs));
                    Files.writeString(notesDir.resolve("kept.txt"), "as backed up");
                    Files.writeString(logsDir.resolve("log.txt"), "logged");
                    limitFolder(logs, null);

                    // 7b. Its backup, the scheduled lane's own call, names them (by name, as the app lists them), the
                    //     app's release running on, the allowance changed since that release; it is version 5.
                    int withFolders = backups.backupNow(appId);
                    assertThat(InstanceBackupModel.foldersOf(Models.get(InstanceBackupModel.class)
                        .findById(withFolders))).as("step 7b: THE ASSERTION, the backup names the folders")
                        .containsExactly("logs", "notes");
                    assertThat(((Number) RawValues.map((Object) Models.get(InstanceBackupModel.class)
                            .findById(withFolders).get(InstanceBackupModel.SUMMARY)).get("version")).intValue())
                        .as("step 7b: carrying folders, version 5").isEqualTo(BackupManifest.VERSION_FOLDERS);
                    assertThat(daemon.isRunning(servingHandle)).as("step 7b: the app runs on").isTrue();

                    // 7c. A folder its server cannot read fails the backup in words naming it: the first it owns, past
                    //     its kept folder settings, which every backup holds first, at its own instant.
                    FakeHostVolumes.DURING_SNAPSHOT.set(() -> FakeHostVolumes.DURING_SNAPSHOT.set(() -> {
                        throw new IllegalStateException("the folder's disk is gone");
                    }));
                    Throwable unread = catchThrowable(() -> backups.backupNow(appId));
                    FakeHostVolumes.DURING_SNAPSHOT.set(null);
                    assertThat(unread instanceof Violations refused ? MicrocopyText.say(refused.all().getFirst()
                            .message()) : String.valueOf(unread))
                        .as("step 7c: THE ASSERTION, refused naming the folder and why")
                        .contains("logs").contains("the folder's disk is gone");

                    // 7d. (review of 2026-12-08) A standing folder whose size limit is now below what its backup
                    //     holds is never emptied for it: the restore is refused before anything changes, naming it
                    //     with both sizes.
                    Files.writeString(notesDir.resolve("kept.txt"), "changed since");
                    Files.writeString(notesDir.resolve("new.txt"), "written since");
                    long backupsBefore = backupCount(appId);
                    limitFolder(notes, 4L);
                    Throwable tooLarge = catchThrowable(() -> backups.restoreInPlace(withFolders, () -> { }));
                    assertThat(List.of(tooLarge instanceof Violations refused ? refused.all().getFirst().message()
                            .key() : String.valueOf(tooLarge), Files.readString(notesDir.resolve("kept.txt")),
                            backupCount(appId)))
                        .as("step 7d: THE ASSERTION, refused as too large, the folder and the backups as they were")
                        .isEqualTo(List.of("backup_folder_too_large", "changed since", backupsBefore));
                    assertThat(MicrocopyText.say(((Violations) tooLarge).all().getFirst().message()))
                        .as("step 7d: naming the folder and both sizes").contains("notes").contains("12")
                        .contains("4");
                    limitFolder(notes, 16L << 20);

                    // 7d2. (second review of 2026-12-08) A machine whose helper is older than the one that unpacks a
                    //      folder confined refuses the restore in the helper's too-old words, asked once more, before
                    //      anything changes.
                    int incusId = incus.get(HostModel.ID);
                    HostPreflight.storeCheck(Objects.requireNonNull(Models.get(HostModel.class).findById(incusId)),
                        PrivilegedHelperCheck.NAME, PrivilegedHelperCheck.of(new PrivilegedHelper.Standing(
                            PrivilegedHelper.CONFINED_WRITE_SINCE - 1), "the installer"));
                    HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
                    HostShell.Shells realShells = HostShell.SHELLS.require();
                    HostShell olderHelper = new HostShell() {
                        @Override
                        public HostShell.Result run(String script, long timeoutSeconds) {
                            return script.contains(PrivilegedHelper.Verb.HELPER_VERSION.token())
                                ? new HostShell.Result(0, (PrivilegedHelper.CONFINED_WRITE_SINCE - 1) + " 1")
                                : new HostShell.Result(1, "no other script runs here");
                        }

                        @Override
                        public boolean elevated() {
                            return false;
                        }
                    };
                    Throwable tooOld;
                    try {
                        HostShell.SHELLS.install(each -> each != null && Objects.equals(each.get(HostModel.ID), incusId)
                            ? olderHelper : realShells.of(each));
                        tooOld = catchThrowable(() -> backups.restoreInPlace(withFolders, () -> { }));
                    } finally {
                        HostShell.SHELLS.restoreInstalled(shellsBefore);
                        HostPreflight.storeCheck(Objects.requireNonNull(Models.get(HostModel.class).findById(incusId)),
                            PrivilegedHelperCheck.NAME, null);
                    }
                    String tooOldWords = said(tooOld);
                    assertThat(List.of(tooOldWords.startsWith("This needs version "
                            + PrivilegedHelper.CONFINED_WRITE_SINCE + " of the privileged helper of " + FOLDER_SERVER),
                            Files.readString(notesDir.resolve("kept.txt")), backupCount(appId)))
                        .as("step 7d2: THE ASSERTION, refused as too old (%s), the folder and the backups as they were",
                            tooOldWords)
                        .isEqualTo(List.of(true, "changed since", backupsBefore));

                    // 7e. (orchestrator's review of 2026-12-17) The second folder's fetch fails half way, after its
                    //     first file: refused before anything of the app changed, both folders whole as they were and
                    //     nothing left beside them.
                    Files.writeString(logsDir.resolve("log.txt"), "logged since");
                    FakeHostVolumes.RESTORE_FAILS.add(SharedFolders.hostPathOf(notes));
                    Throwable midway = catchThrowable(() -> backups.restoreInPlace(withFolders, () -> { }));
                    FakeHostVolumes.RESTORE_FAILS.clear();
                    assertThat(List.of(midway instanceof Violations refused ? refused.all().getFirst().message().key()
                            : String.valueOf(midway), Files.readString(logsDir.resolve("log.txt")),
                            Files.readString(notesDir.resolve("kept.txt")), Files.readString(notesDir.resolve("new.txt")),
                            beside(logsDir), beside(notesDir)))
                        .as("step 7e: THE ASSERTION, refused, the old folders whole, nothing beside them")
                        .isEqualTo(List.of("backup_folder_not_fetched", "logged since", "changed since",
                            "written since", List.of(), List.of()));
                    assertThat(said(midway)).as("step 7e: naming the folder and why")
                        .contains("The folder notes").contains("nothing of the app changed").contains("Cannot mknod");

                    // 7f. The second folder's swap fails: the first, swapped already, goes back from its way back;
                    //     every folder stands as it was and nothing is left beside them.
                    String notesPath = SharedFolders.hostPathOf(notes);
                    AtomicBoolean once = new AtomicBoolean(true);
                    FakeHostVolumes.DURING_REVERT.set(path -> {
                        if (path.equals(notesPath) && once.getAndSet(false)) {
                            throw new IllegalStateException("ERROR: cannot snapshot: No space left on device");
                        }
                    });
                    Throwable swap = catchThrowable(() -> backups.restoreInPlace(withFolders, () -> { }));
                    FakeHostVolumes.DURING_REVERT.set(null);
                    assertThat(List.of(swap instanceof Violations refused ? refused.all().getFirst().message().key()
                            : String.valueOf(swap), Files.readString(logsDir.resolve("log.txt")),
                            Files.readString(notesDir.resolve("kept.txt")), Files.readString(notesDir.resolve("new.txt")),
                            beside(logsDir), beside(notesDir)))
                        .as("step 7f: THE ASSERTION, refused, logs swapped back, both as they were, nothing beside")
                        .isEqualTo(List.of("backup_folder_not_put_back", "logged since", "changed since",
                            "written since", List.of(), List.of()));
                    assertThat(said(swap)).as("step 7f: naming the folder, that every folder stands as it was")
                        .contains("The folder notes").contains("stands as it was").contains("No space left");

                    // 7f2. Restored in place: what the folders held since is gone, what they held is back, and the
                    //      backup taken first is the way back.
                    Files.writeString(logsDir.resolve("log.txt"), "logged since");
                    Files.writeString(notesDir.resolve("kept.txt"), "changed since");
                    Files.writeString(notesDir.resolve("new.txt"), "written since");
                    InstanceBackups.InPlace back = backups.restoreInPlace(withFolders, () -> { });
                    assertThat(back.folders()).as("step 7f2: the folders put back")
                        .isEqualTo(new SandboxFolders.PutBackFolders(List.of("logs", "notes"), List.of()));
                    assertThat(List.of(Files.readString(notesDir.resolve("kept.txt")),
                            Files.exists(notesDir.resolve("new.txt")), Files.readString(logsDir.resolve("log.txt"))))
                        .as("step 7f2: THE ASSERTION, the folders hold what their backup held")
                        .isEqualTo(List.of("as backed up", false, "logged"));
                    assertThat(InstanceBackupModel.foldersOf(Models.get(InstanceBackupModel.class)
                        .findById(back.before()))).as("step 7f2: the backup taken first carries them too")
                        .containsExactly("logs", "notes");

                    // 7g. Removed by the app, they are made again within the allowance alone: under 16 MB of room the
                    //     restore is refused before anything changes; given the room, a group its machine holds for
                    //     another folder refuses it there before any folder is touched (review of 2026-12-08), the
                    //     folder made again before it removed and, its directory left on its server, named (second
                    //     review); that left directory refuses the next restore before anything changes, naming it
                    //     and what to do; once the settling removed it they are back, notes with its group and size
                    //     limit, logs with none, as it was.
                    String code = String.valueOf(json(made).get("id"));
                    String logsCode = String.valueOf(json(madeLogs).get("id"));
                    assertThat(List.of(call(sandboxKey, "DELETE", "/api/v1/sandbox-folders/" + code, null).statusCode(),
                            call(sandboxKey, "DELETE", "/api/v1/sandbox-folders/" + logsCode, null).statusCode()))
                        .as("step 7g: removed").isEqualTo(List.of(200, 200));
                    allowFolders(appId, 8);
                    Throwable past = catchThrowable(() -> backups.restoreInPlace(withFolders, () -> { }));
                    assertThat(past instanceof Violations refused ? String.valueOf(refused.all().getFirst().message()
                            .key()) : String.valueOf(past))
                        .as("step 7g: refused past the allowance").isEqualTo("backup_folders_past_allowance");
                    assertThat(Models.get(SharedFolderModel.class).findOwnedBy(List.of(appId)))
                        .as("step 7g: and nothing made").isEmpty();
                    allowFolders(appId, 64);
                    String elsewhere = SharedFolders.hostPathOf(notes).replace("/shared/", "/shared/other-install-");
                    FakeHostVolumes.SHARED_GROUPS.get(FOLDER_SERVER).put(elsewhere, group);
                    FakeHostVolumes.DESTROY_FAILS.add(SharedFolders.hostPathOf(logs));
                    Throwable held = catchThrowable(() -> backups.restoreInPlace(withFolders, () -> { }));
                    FakeHostVolumes.SHARED_GROUPS.get(FOLDER_SERVER).remove(elsewhere);
                    assertThat(List.of(held instanceof Violations refused ? String.valueOf(refused.all().getFirst()
                            .message().key()) : String.valueOf(held),
                            Models.get(SharedFolderModel.class).findOwnedBy(List.of(appId)).size()))
                        .as("step 7g: its machine's group refuses the make, the folder made before it removed")
                        .isEqualTo(List.of("backup_folder_not_made", 0));
                    assertThat(said(held)).as("step 7g: THE ASSERTION, naming the folder whose directory stays")
                        .contains("Still on its server until the daily settling of its folders removes them")
                        .endsWith(": logs");
                    long backupsLeft = backupCount(appId);
                    Throwable leftover = catchThrowable(() -> backups.restoreInPlace(withFolders, () -> { }));
                    assertThat(List.of(leftover instanceof Violations refused ? String.valueOf(refused.all()
                            .getFirst().message().key()) : String.valueOf(leftover), backupCount(appId)))
                        .as("step 7g: the directory left refuses the restore before anything changes")
                        .isEqualTo(List.of("backup_folder_left_standing", backupsLeft));
                    assertThat(said(leftover)).as("step 7g: THE ASSERTION, naming it, where, why and what to do")
                        .contains("The folder logs is not made again yet").contains(SharedFolders.hostPathOf(logs))
                        .contains("the server did not remove it").contains("restore again after that");
                    FakeHostVolumes.DESTROY_FAILS.clear();
                    SharedFolders.settleLedgers();
                    // 7h. (RB1) Its kept folder changed since goes back with them, unpacked beside it first, and what it
                    //     held is its way back; the folder it does not keep stays as it is.
                    Files.writeString(settingsDir.resolve("conf.txt"), "changed since");
                    Files.writeString(settingsDir.resolve("new.txt"), "written since");
                    assertThat(MicrocopyText.say(Objects.requireNonNull(InstanceBackups.restoreInPlaceWords(
                            Models.get(InstanceBackupModel.class).findById(withFolders)))))
                        .as("step 7h: the confirmation names the kept folder, the one not kept and no database")
                        .contains("its kept folders settings are put back").contains("(cache)")
                        .contains("databases (it uses none).");
                    // (2026-12-18) Its storage is a folder of this server: read where it lies, twice, so while each
                    // folder fills, staging holds no byte of the archive, no copy, no plaintext and no tar.
                    List<String> stagedWhileFilling = new ArrayList<>();
                    FakeHostVolumes.DURING_RESTORE.set(hostPath -> {
                        stagedWhileFilling.add("a folder fills");
                        try (Stream<Path> files = Files.walk(tmp.resolve("staging"))) {
                            files.filter(Files::isRegularFile).forEach(file -> stagedWhileFilling.add(file.toString()));
                        } catch (IOException unwalked) {
                            stagedWhileFilling.add(String.valueOf(unwalked));
                        }
                    });
                    InstanceBackups.InPlace keptBack;
                    try {
                        keptBack = backups.restoreInPlace(withFolders, () -> { });
                    } finally {
                        FakeHostVolumes.DURING_RESTORE.set(null);
                    }
                    assertThat(stagedWhileFilling).as("step 7h: THE ASSERTION, staging empty while its folders fill")
                        .isNotEmpty().containsOnly("a folder fills");
                    Row again = ownedNamed(appId, "notes");
                    Row logsAgain = ownedNamed(appId, "logs");
                    assertThat(List.of(again.get(SharedFolderModel.NAME), again.get(SharedFolderModel.QUOTA_BYTES),
                            again.get(SharedFolderModel.GROUP_ID), Files.readString(volumes.directoryOf(FOLDER_SERVER,
                                SharedFolders.hostPathOf(again)).resolve("kept.txt"))))
                        .as("step 7g: THE ASSERTION, made again with its name, size limit, group and content")
                        .isEqualTo(List.of(notes.get(SharedFolderModel.NAME), 16L << 20, group, "as backed up"));
                    assertThat(Arrays.asList(logsAgain.get(SharedFolderModel.QUOTA_BYTES), Files.readString(
                            volumes.directoryOf(FOLDER_SERVER, SharedFolders.hostPathOf(logsAgain)).resolve("log.txt"))))
                        .as("step 7g: THE ASSERTION, logs made again with no size limit, as it was, and its content")
                        .isEqualTo(Arrays.asList(null, "logged"));
                    assertThat(List.of(Files.readString(settingsDir.resolve("conf.txt")),
                            Files.exists(settingsDir.resolve("new.txt")), Files.readString(cacheDir.resolve("temp.txt")),
                            keptBack.kept()))
                        .as("step 7h: THE ASSERTION, settings as backed up, cache as it was")
                        .isEqualTo(List.of("as backed up", false, "cached", List.of("settings")));
                    Row wayBack = Models.get(InstanceSnapshotModel.class).findById(keptBack.wayBack());
                    String wayBackCopy = String.valueOf(((Map<?, ?>) ((Map<?, ?>) wayBack.get(
                        InstanceSnapshotModel.VOLUMES)).get("settings")).get("snapshot"));
                    assertThat(List.of(Files.readString(volumes.directoryOf(here, wayBackCopy).resolve("conf.txt")),
                            daemon.isRunning(FakeDockerDaemon.handleOf(ApplicationReleases.ownedServing(appId)
                                .get(InstanceModel.ID)))))
                        .as("step 7h: THE ASSERTION, its way back holds what it held, and it runs again")
                        .isEqualTo(List.of("changed since", true));

                    // 7h2. A folder whose files never change comes back too, in place and as a new app: what is gone or
                    //      different now, beside the files added since; each text that says what comes back names it.
                    //      Its backups remove none of those the steps after it read.
                    Integer keptBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Backup.RETENTION);
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, 0);
                    Row photos = InstanceVolumes.declare(appId, "photos", "/data/photos", null, false, false, null);
                    photos.set(InstanceVolumeModel.WRITE_ONCE, true);
                    Models.get(InstanceVolumeModel.class).save(photos);
                    InstanceVolumes.mountsFor(appId, here, null);
                    Path album = Files.createDirectories(volumes.directoryOf(here,
                        InstanceVolumes.hostPathFor(appId, "photos")));
                    Files.writeString(album.resolve("one.jpg"), "first photo");
                    Files.writeString(album.resolve("two.jpg"), "other photo");
                    Integer folderTarget = Models.get(InstanceBackupModel.class).findById(withFolders)
                        .get(InstanceBackupModel.TARGET_ID);
                    Row withPhotos = Models.get(InstanceBackupModel.class).findById(backups.backupNow(appId,
                        folderTarget, BackupStorages.forTarget(folderTarget)));
                    assertThat(MicrocopyText.say(Objects.requireNonNull(InstanceBackups.restoreInPlaceWords(withPhotos))))
                        .as("step 7h2: the confirmation says how it comes back").contains("its kept folders settings are put"
                            + " back").contains("Its folders whose files never change (photos) get back, beside what stands"
                            + " there, every file of the backup that is gone or different now; files added since stay.");
                    assertThat(MicrocopyText.say(Objects.requireNonNull(InstanceBackups.restoreToNewWords(withPhotos))))
                        .as("step 7h2: and so does that of a new app").contains("its kept folders (settings, photos)");
                    Files.delete(album.resolve("one.jpg"));
                    Files.writeString(album.resolve("two.jpg"), "other photo, retouched");
                    Files.writeString(album.resolve("three.jpg"), "third photo");
                    backups.restoreInPlace(withPhotos.get(InstanceBackupModel.ID), () -> { });
                    assertThat(List.of(Files.readString(album.resolve("one.jpg")),
                            Files.readString(album.resolve("two.jpg")), Files.readString(album.resolve("three.jpg"))))
                        .as("step 7h2: THE ASSERTION, both of the backup and the one added since")
                        .containsExactly("first photo", "other photo", "third photo");
                    //      Its record lost, a look through the storage finds it again, of this app and with that folder's
                    //      list, which its restore needs.
                    Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.ID.eq(
                        withPhotos.get(InstanceBackupModel.ID))).delete();
                    FoundBackups.look(Models.get(BackupTargetModel.class).findById(folderTarget), part -> { },
                        () -> false);
                    Row found = Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.REMOTE_KEY.eq(
                        withPhotos.get(InstanceBackupModel.REMOTE_KEY))).first();
                    assertThat(Arrays.asList(found.get(InstanceBackupModel.INSTANCE_ID),
                            InstanceBackupModel.hostVolumesOf(found), InstanceBackupModel.writeOnceNamesOf(found),
                            InstanceBackupModel.foldersOf(found), found.get(InstanceBackupModel.SIZE_BYTES)))
                        .as("step 7h2: THE ASSERTION, found with all it holds").isEqualTo(Arrays.asList(appId,
                            List.of("settings"), List.of("photos"), InstanceBackupModel.foldersOf(withPhotos),
                            withPhotos.get(InstanceBackupModel.SIZE_BYTES)));
                    assertThat(WriteOnceFolders.heldWords(found).stream().map(MicrocopyText::say).toList())
                        .as("step 7h2: as its page and read say").containsExactly("photos: 2 files");
                    Files.delete(album.resolve("one.jpg"));
                    backups.restoreInPlace(found.get(InstanceBackupModel.ID), () -> { });
                    assertThat(Files.readString(album.resolve("one.jpg"))).as("step 7h2: and it restores")
                        .isEqualTo("first photo");
                    Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.ID.eq(
                        photos.get(InstanceVolumeModel.ID))).delete();
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.RETENTION, keptBefore);

                    // 7i. (2026-12-18) Its stored archive damaged three ways, a row each: cut in the middle, one byte
                    //     flipped in the middle, a manifest naming one folder more than the archive holds. Each is
                    //     refused on its first read, where it lies, before the backup taken first and before anything
                    //     stops: the folders, the backups and staging as they were, the refusal saying the backup is
                    //     corrupt and its cause what was wrong.
                    Path artifact = tmp.resolve("folder-target").resolve(String.valueOf((Object) Models.get(
                        InstanceBackupModel.class).findById(withFolders).get(InstanceBackupModel.REMOTE_KEY)));
                    byte[] stored = Files.readAllBytes(artifact);
                    byte[] flippedMiddle = stored.clone();
                    flippedMiddle[stored.length / 2] ^= 0x01;
                    Map<String, Object[]> damages = new LinkedHashMap<>();
                    damages.put("cut in the middle", new Object[] {Arrays.copyOf(stored, stored.length / 2),
                        "refused whole"});
                    damages.put("a byte flipped in the middle", new Object[] {flippedMiddle, "refused whole"});
                    damages.put("one folder too many", new Object[] {oneFolderTooMany(artifact,
                        tmp.resolve("too-many")),
                        BackupArchive.FOLDER_PREFIX + "extra.tar is missing"});
                    Path notesAgain = volumes.directoryOf(FOLDER_SERVER, SharedFolders.hostPathOf(again));
                    try {
                        for (Map.Entry<String, Object[]> damage : damages.entrySet()) {
                            Files.write(artifact, (byte[]) damage.getValue()[0]);
                            long backupsNow = backupCount(appId);
                            Throwable corrupt = catchThrowable(() -> backups.restoreInPlace(withFolders, () -> { }));
                            String causes = Stream.iterate(corrupt, Objects::nonNull, Throwable::getCause)
                                .map(String::valueOf).collect(Collectors.joining(" | "));
                            List<String> staged;
                            try (Stream<Path> left = Files.list(tmp.resolve("staging"))) {
                                staged = left.map(path -> path.getFileName().toString())
                                    .filter(name -> name.startsWith("restore-in-place-")).toList();
                            }
                            assertThat(Arrays.asList(corrupt instanceof Violations refused ? refused.all().getFirst()
                                    .message().key() : String.valueOf(corrupt),
                                    causes.contains((String) damage.getValue()[1]),
                                    Files.readString(settingsDir.resolve("conf.txt")),
                                    Files.readString(notesAgain.resolve("kept.txt")), backupCount(appId), staged))
                                .as("step 7i: THE ASSERTION, %s: refused saying why (%s), the folders, the backups and"
                                    + " staging as they were", damage.getKey(), causes)
                                .isEqualTo(Arrays.asList("backup_corrupt", true, "as backed up", "as backed up",
                                    backupsNow, List.of()));
                        }
                    } finally {
                        Files.write(artifact, stored);
                    }

                    // 7f. The app's key reaches no backup: every route but its sandbox routes refuses it.
                    assertThat(call(sandboxKey, "GET", "/api/v1/instances/" + appId, null).statusCode())
                        .as("step 7f: the app's key reads no record of it").isIn(401, 403, 404);
                    // The restore as a new app below is of the backup carrying the folder.
                    Row backup = Models.get(InstanceBackupModel.class).findById(withFolders);
                    assertThat(MicrocopyText.say(Objects.requireNonNull(InstanceBackups.restoreToNewWords(backup))))
                        .as("step 8: the confirmation says what the new app gets, and that it gets no database")
                        .contains("its kept folders (settings)").contains("empty (cache)")
                        .contains("no database (it used none).");
                    Path sourcePath = ArtifactDeploys.acceptedArtifact(appId);
                    // The application is DESTROYED the way production destroys one: its
                    // releases go and the record is trashed, never hard-deleted -- a trashed
                    // row is what its backups, variables and artifact rows keep referencing
                    // under the enforced foreign keys.
                    new InstanceService().destroy(appId);
                    Files.deleteIfExists(sourcePath);
                    Files.delete(jar);
                    transport.hasImage = false;
                    // Since the backup its runtime image got another tag. On an image of the server's own that is
                    // another image and the restore is refused, nothing made; a built-in's tag counts the versions of
                    // one recipe (RuntimeImageSeeder), so the backup is still of that image and restores.
                    Row newer = Models.get(RuntimeImageModel.class).findById(image.get(RuntimeImageModel.ID));
                    newer.set(RuntimeImageModel.DOCKER_IMAGE, "fake/runtime:2");
                    Models.get(RuntimeImageModel.class).save(newer);
                    long appsBefore = Models.get(InstanceModel.class).find().count();
                    Throwable otherImage = catchThrowable(() -> backups.restoreToNew(backup,
                        BackupStorages.forTarget(backup.get(InstanceBackupModel.TARGET_ID)), "of-another-image",
                        HostModel.localHostId()));
                    assertThat(List.of(String.valueOf(otherImage).contains("differs from the backup"),
                            Models.get(InstanceModel.class).find().count()))
                        .as("step 8: another tag of the server's own image is refused: %s", otherImage)
                        .isEqualTo(List.of(true, appsBefore));
                    newer.set(RuntimeImageModel.BUILTIN, true);
                    Models.get(RuntimeImageModel.class).save(newer);
                    InstanceBackups.Restored restored = backups.restoreToNew(backup,
                        BackupStorages.forTarget(backup.get(InstanceBackupModel.TARGET_ID)),
                        "recovered-upload-app", HostModel.localHostId());
                    assertThat(restored.instanceId()).isNotEqualTo(appId);
                    assertThat(restored.complete()).as("step 8: THE ASSERTION, restored whole over a built-in's newer"
                        + " version; refused before 2026-12-24").isTrue();
                    assertThat(InstanceModel.settingsOf(Models.get(InstanceModel.class).findById(
                            restored.instanceId())))
                        .as("step 8: its process limit with it")
                        .containsEntry(ApplicationKind.PROCESS_LIMIT.getName(), 2048);
                    assertThat(restored.foldersLeft() == null ? null : MicrocopyText.say(restored.foldersLeft()))
                        .as("step 8: the folder it carries is named, not made: the new app holds no allowance")
                        .contains("notes");
                    assertThat(Models.get(SharedFolderModel.class).findOwnedBy(List.of(restored.instanceId())))
                        .as("step 8: the new app owns no folder").isEmpty();
                    assertThat(Files.readAllBytes(ArtifactDeploys.acceptedArtifact(restored.instanceId())))
                        .isEqualTo(source);
                    int restoredRelease = ApplicationReleases.ownedServing(restored.instanceId()).get(InstanceModel.ID);
                    assertThat(new InstanceService().liveStatus(restoredRelease).running()).isTrue();
                    // Until 2026-12-24 its release claimed the version here, so no deploy ever brought it.
                    assertThat(List.of(notLive(restored.instanceId()), servesAsMadeNow(restored.instanceId())))
                        .as("step 8: THE ASSERTION, it runs the version it was backed up on, the newer one waiting for"
                            + " its next deploy")
                        .isEqualTo(List.of(ApplicationReleases.NotLive.NEWER_RUNTIME_IMAGE, false));
                    int newId = restored.instanceId();
                    assertThat(List.of(Files.readString(volumes.directoryOf(here, InstanceVolumes.hostPathFor(newId,
                            "settings")).resolve("conf.txt")), Files.exists(volumes.directoryOf(here,
                            InstanceVolumes.hostPathFor(newId, "cache")).resolve("temp.txt"))))
                        .as("step 8: THE ASSERTION, its kept folder holds what it held, the other came back empty")
                        .isEqualTo(List.of("as backed up", false));
                    assertThat(new InstanceService().resolve(restoredRelease).spec().env())
                        .containsEntry("TOKEN", "secret-survives-host-loss");
                    Row secret = Models.get(InstanceVariableModel.class)
                        .findByInstanceId(restored.instanceId()).get(0);
                    assertThat(secret.get(InstanceVariableModel.KIND)).isEqualTo(InstanceVariableModel.KIND_SECRET);
                    assertThat(secret.get(InstanceVariableModel.PLAIN_VALUE)).isNull();
                    assertThat(transport.loaded).isEqualTo(IMAGE_BYTES);
                    assertThat(Models.get(InstanceVariableModel.class).findByInstanceId(restored.instanceId()))
                        .as("the restored app holds none of Hohenheim's own variables, its source's key and "
                            + "address included")
                        .extracting(row -> (String) row.get(InstanceVariableModel.KEY))
                        .containsExactly("TOKEN");
                    assertThat(new InstanceService().resolve(restoredRelease).spec().env())
                        .as("nor its release's environment the address")
                        .doesNotContainKey(SandboxKeys.ADDRESS_VARIABLE);
                    assertThat(runtime.staged).as("nor its release a key file")
                        .noneMatch(staged -> staged.startsWith(FakeDockerDaemon.handleOf(restoredRelease) + " "));
                    assertThat(SandboxKeys.appOf(ApiKeyService.presented(sandboxKey)))
                        .as("the source's key, revoked with its app, reaches no app").isNull();
                    String restoredHandle = FakeDockerDaemon.handleOf(restoredRelease);
                    int stopsBeforeDefaultChange = daemon.callCount("stop:" + restoredHandle);
                    Row changedRuntime = Models.get(RuntimeImageModel.class)
                        .findById(image.get(RuntimeImageModel.ID));
                    changedRuntime.set(RuntimeImageModel.DEFAULT_COMMAND, "java -jar unapplied.jar");
                    Models.get(RuntimeImageModel.class).save(changedRuntime);
                    assertThat(catchThrowable(() -> backups.backupNow(restored.instanceId(), null, target)))
                        .isInstanceOf(Violations.class);
                    assertThat(daemon.callCount("stop:" + restoredHandle)).isEqualTo(stopsBeforeDefaultChange);
                    assertThat(new InstanceService().liveStatus(restoredRelease).running()).isTrue();
                    assertThat(Models.get(InstanceBackupModel.class).find()
                        .where(InstanceBackupModel.INSTANCE_ID.eq(restored.instanceId())).count()).isZero();
                    ApplicationReleases.destroyFor(restored.instanceId());
                    Files.deleteIfExists(ArtifactDeploys.acceptedArtifact(restored.instanceId()));
                } catch (IOException failed) {
                    throw new IllegalStateException(failed);
                }
            });
        } finally {
            FakeHostVolumes.uninstall();
            daemon.close();
            FakeDockerDaemon.restore();
            FieldEncryption.installKeyring(null);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.STAGING_PATH, priorStaging);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH, priorData);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.ALLOWED_IMAGES, priorImages);
            ServerSettings.VALUES.setValue(ServerSettings.Network.MAIN_URL, priorMainUrl);
        }
    }

    /**
     * An app that runs as its own user is backed up and put back, as a new app and in place, and works: its files go
     * to the user of the app they land in, its folders are closed to this controller, and a program newer than what
     * it is given back runs its command before each deploy on that first (Gobelijn, 2026-12-24).
     */
    @Test
    void anAppThatRunsAsItsOwnUserComesBackBothWaysJourney(@TempDir Path tmp) throws Exception {
        onFakeHost(tmp, ProgramRuntime::new, (program, daemon) -> ownUserJourney(tmp, program));
    }

    /** What a journey does on the fake host, whose releases run on {@code runtime}. */
    private interface OnHost<R> {
        void run(R runtime, FakeDockerDaemon daemon) throws Exception;
    }

    private static <R extends SnapshotRuntime> void onFakeHost(Path tmp, Function<InstanceRuntime, R> runtimes,
                                                               OnHost<R> journey) throws Exception {
        FakeDockerDaemon daemon = new FakeDockerDaemon();
        daemon.install();
        R runtime = runtimes.apply(daemon.runtime());
        InstanceKinds.replace(new SnapshotKind(runtime));
        DockerTransport transport = new ImageTransport(daemon);
        DockerClient.overrideLocalTransportForTest(() -> transport);
        String priorData = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.DATA_PATH);
        String priorStaging = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Backup.STAGING_PATH);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH, tmp.resolve("data").toString());
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.STAGING_PATH, tmp.resolve("staging").toString());
        FieldEncryption.installKeyring(EncryptionKeyring.loadOrCreate(tmp.resolve("ring.keys")));
        try {
            Db.run(APP.database(), () -> {
                HostFixtures.admitLocal();
                HostFixtures.giveLocalVolumeQuota();
                try {
                    journey.run(runtime, daemon);
                } catch (Exception failed) {
                    throw new IllegalStateException(failed);
                }
            });
        } finally {
            FakeHostVolumes.uninstall();
            daemon.close();
            FakeDockerDaemon.restore();
            FieldEncryption.installKeyring(null);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.STAGING_PATH, priorStaging);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH, priorData);
        }
    }

    private static void ownUserJourney(Path tmp, ProgramRuntime program) throws IOException {
        FakeHostVolumes volumes = FakeHostVolumes.install();
        program.volumes = volumes;
        String here = HostModel.nameOf(HostModel.localHostId());
        Row image = Models.get(RuntimeImageModel.class).createEmptyRow();
        image.set(RuntimeImageModel.NAME, "own-user-runtime");
        image.set(RuntimeImageModel.DOCKER_IMAGE, "fake/runtime:1");
        image.set(RuntimeImageModel.BUILD_CONTEXT, "images/java-25");
        image.set(RuntimeImageModel.DEFAULT_COMMAND, "java -jar app.jar");
        image.set(RuntimeImageModel.DEFAULT_PORT, 8080);
        Models.get(RuntimeImageModel.class).save(image);
        Row storage = Models.get(BackupTargetModel.class).createEmptyRow();
        storage.set(BackupTargetModel.NAME, "own-user-target");
        storage.set(BackupTargetModel.KIND, LocalFolderStorageKind.ID.toString());
        storage.set(BackupTargetModel.SETTINGS, Map.of(LocalFolderStorageKind.FOLDER.getName(),
            Files.createDirectories(tmp.resolve("own-user-target")).toString()));
        Models.get(BackupTargetModel.class).save(storage);
        Row app = Models.get(InstanceModel.class).createEmptyRow();
        app.set(InstanceModel.NAME, "own-user-app");
        // No restart after a crash: it would hold a console session open, which this program has none of.
        app.set(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_NONE);
        app.set(InstanceModel.KIND, ApplicationKind.ID.toString());
        app.set(InstanceModel.HOST_ID, HostModel.localHostId());
        app.set(InstanceModel.RUNTIME_IMAGE_ID, image.get(RuntimeImageModel.ID));
        app.set(InstanceModel.BACKUP_TARGET_ID, storage.get(BackupTargetModel.ID));
        app.set(InstanceModel.SETTINGS, Map.of(ApplicationKind.RUNS_AS_OWN_USER.getName(), true,
            ApplicationKind.PRE_DEPLOY_COMMAND.getName(), "java -jar app.jar migrate"));
        Models.get(InstanceModel.class).save(app);
        int appId = app.get(InstanceModel.ID);
        int user = WorkspaceUids.forInstance(appId);
        InstanceVolumes.declare(appId, "data", "/home/site/data", 8L << 20, false, false, null);
        InstanceVolumes.declare(appId, "settings", "/home/site/settings", 8L << 20, false, false, null);
        InstanceVolumes.markKept(InstanceVolumes.declare(appId, "models", "/home/site/data/models", null, false,
            false, null), false);
        Path jar = tmp.resolve("own-user.jar");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            zip.putNextEntry(new ZipEntry("app.txt"));
            zip.closeEntry();
        }
        ArtifactDeploys.restoreSource(appId, jar);
        ApplicationReleases.restore(appId, onImage(image), ignored -> { });

        // 1. It runs as its own number, which owns its folders and a secret nobody else may read; a file of root's and
        //    one in a shared folder's group lie among its own. It is backed up, and a release's copy is taken.
        Path data = folderOf(volumes, here, appId, "data");
        Path settings = folderOf(volumes, here, appId, "settings");
        write(settings.resolve("host-network.dry"), "as backed up", user, user, 0600);
        write(data.resolve("root.txt"), "root's", 0, 0, 0644);
        write(data.resolve("shared.txt"), "shared", user, 8001, 0640);
        write(folderOf(volumes, here, appId, "models").resolve("large.bin"), "made again", user, user, 0644);
        InstanceBackups backups = new InstanceBackups();
        int backupId = backups.backupNow(appId);
        int copy = Objects.requireNonNull(ReleaseCopies.record(appId, here, 0,
            InstanceVolumes.snapshotAll(appId, here, ReleaseCopies.LABEL)));

        // 2. As a new app, which runs as another number: it starts on what it was given.
        Row backup = Models.get(InstanceBackupModel.class).findById(backupId);
        int newId = backups.restoreToNew(backup, BackupStorages.forTarget(backup.get(InstanceBackupModel.TARGET_ID)),
            "own-user-new", HostModel.localHostId()).instanceId();
        int newUser = WorkspaceUids.forInstance(newId);
        Path newData = folderOf(volumes, here, newId, "data");
        Path newSettings = folderOf(volumes, here, newId, "settings");
        Path newModels = folderOf(volumes, here, newId, "models");
        assertThat(newUser).as("step 2 anchor: another number").isNotEqualTo(user);
        assertThat(Arrays.asList(FakeHostVolumes.ownedOf(newSettings), FakeHostVolumes.ownedOf(newSettings
                .resolve("host-network.dry")), FakeHostVolumes.ownedOf(newData.resolve("shared.txt")),
                FakeHostVolumes.ownedOf(newData.resolve("root.txt")), FakeHostVolumes.ownedOf(newModels)))
            .as("step 2: THE ASSERTION, what its own user owned is the new app's, every other owner as archived")
            .containsExactly(new FakeHostVolumes.Owned(newUser, newUser, 0700),
                new FakeHostVolumes.Owned(newUser, newUser, 0600), new FakeHostVolumes.Owned(newUser, 8001, 0640),
                new FakeHostVolumes.Owned(0, 0, 0644), new FakeHostVolumes.Owned(newUser, newUser, 0700));
        assertThat(List.of(running(newId), Files.exists(newModels.resolve("large.bin")),
                program.did.contains("migrate")))
            .as("step 2: it runs, its folder that is not kept empty, no command run on the program's own data")
            .containsExactly(true, false, false);
        assertThat(List.of(notLive(newId), servesAsMadeNow(newId)))
            .as("step 2: THE ASSERTION, restored on the version it was backed up on, a deploy finds nothing to do")
            .isEqualTo(List.of(ApplicationReleases.NotLive.NOTHING, true));

        // 3. In place, into a folder this controller may not enter, under a program a version newer than the backup:
        //    its command runs on the data put back, then the app starts on it.
        program.needs = "2";
        Files.writeString(data.resolve("version"), "2");
        Files.writeString(settings.resolve("host-network.dry"), "changed since");
        InstanceBackups.InPlace back = backups.restoreInPlace(backupId, () -> { });
        assertThat(List.of(back.proven(), back.kept(), Files.readString(settings.resolve("host-network.dry")),
                Files.readString(data.resolve("version")), program.lastTwo(), running(appId)))
            .as("step 3: THE ASSERTION, put back, brought to the program's version, then started")
            .containsExactly(true, List.of("data", "settings"), "as backed up", "2", List.of("migrate", "start"), true);

        // 4. A command that fails there undoes the restore, in the words a deploy refuses with and its last lines.
        Files.writeString(settings.resolve("host-network.dry"), "changed again");
        program.failsToMigrate = true;
        assertThat(said(catchThrowable(() -> backups.restoreInPlace(backupId, () -> { }))))
            .as("step 4: THE ASSERTION, why, and that nothing changed")
            .contains("its data is as it was before the restore").contains("ended with exit code 1")
            .contains("migration 2 failed: disk full");
        program.failsToMigrate = false;
        assertThat(List.of(Files.readString(settings.resolve("host-network.dry")),
                Files.readString(data.resolve("version")), running(appId)))
            .as("step 4: as it was, running").containsExactly("changed again", "2", true);

        // 5. A release's copy put back is older than the program all the same; an app that was stopped too, whose next
        //    start runs no command, is left stopped with its data ready.
        new InstanceService().stop(appId);
        new InstanceSnapshots().restore(copy);
        assertThat(List.of(Files.readString(settings.resolve("host-network.dry")),
                Files.readString(data.resolve("version")), program.did.getLast(), running(appId)))
            .as("step 5: THE ASSERTION, put back and brought to the program's version, still stopped")
            .containsExactly("as backed up", "2", "migrate", false);
        new InstanceService().deploy(appId);
        assertThat(running(appId)).as("step 5: and it starts").isTrue();

        // 6. A new app whose program ends as it starts: the refusal says what it printed last, without the frames of
        //    its stack trace, and nothing of it is left.
        program.needs = "3";
        assertThat(said(catchThrowable(() -> backups.restoreToNew(backup, BackupStorages.forTarget(
                backup.get(InstanceBackupModel.TARGET_ID)), "own-user-late", HostModel.localHostId()))))
            .as("step 6: THE ASSERTION, the program's own words")
            .startsWith("Restore of own-user-late failed: ").contains("its container stopped as it started")
            .contains("the data is at 1, this program needs 3")
            .doesNotContain("at site.Main");
        assertThat(Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq("own-user-late")).count())
            .as("step 6: taken back").isZero();
        program.needs = "2";
        for (int each : List.of(appId, newId)) {
            ApplicationReleases.destroyFor(each);
            Files.deleteIfExists(ArtifactDeploys.acceptedArtifact(each));
        }
    }

    /**
     * A backup asked while the version a deploy just replaced winds down waits for its end, holding nothing and saying
     * so in its run, whoever asked: a schedule too. A person's call waits as long as a call may, then hears why.
     */
    @Test
    void aBackupWaitsUntilTheVersionBeforeHasStoppedJourney(@TempDir Path tmp) throws Exception {
        Duration offset = Now.offset();
        try {
            onFakeHost(tmp, SnapshotRuntime::new, (ignored, daemon) -> windDownJourney(tmp, offset));
        } finally {
            Now.setOffset(offset);
        }
    }

    private static void windDownJourney(Path tmp, Duration offset) throws Exception {
        FakeHostVolumes.install();
        Row image = Models.get(RuntimeImageModel.class).createEmptyRow();
        image.set(RuntimeImageModel.NAME, "wind-down-runtime");
        image.set(RuntimeImageModel.DOCKER_IMAGE, "fake/wind-down:1");
        image.set(RuntimeImageModel.BUILD_CONTEXT, "images/java-25");
        image.set(RuntimeImageModel.DEFAULT_COMMAND, "java -jar app.jar");
        image.set(RuntimeImageModel.DEFAULT_PORT, 8080);
        Models.get(RuntimeImageModel.class).save(image);
        Row storage = Models.get(BackupTargetModel.class).createEmptyRow();
        storage.set(BackupTargetModel.NAME, "wind-down-target");
        storage.set(BackupTargetModel.KIND, LocalFolderStorageKind.ID.toString());
        storage.set(BackupTargetModel.SETTINGS, Map.of(LocalFolderStorageKind.FOLDER.getName(),
            Files.createDirectories(tmp.resolve("wind-down-target")).toString()));
        Models.get(BackupTargetModel.class).save(storage);
        Row app = Models.get(InstanceModel.class).createEmptyRow();
        app.set(InstanceModel.NAME, "wind-down-app");
        app.set(InstanceModel.KIND, ApplicationKind.ID.toString());
        app.set(InstanceModel.HOST_ID, HostModel.localHostId());
        app.set(InstanceModel.RUNTIME_IMAGE_ID, image.get(RuntimeImageModel.ID));
        app.set(InstanceModel.BACKUP_TARGET_ID, storage.get(BackupTargetModel.ID));
        app.set(InstanceModel.SETTINGS, Map.of(ApplicationKind.DRAIN_SECONDS.getName(), 300));
        Models.get(InstanceModel.class).save(app);
        int appId = app.get(InstanceModel.ID);
        // A folder it keeps: the app stands still while its backup holds that folder.
        InstanceVolumes.declare(appId, "settings", "/data/settings", 8L << 20, false, false, null);
        Path jar = tmp.resolve("wind-down.jar");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            zip.putNextEntry(new ZipEntry("app.txt"));
            zip.closeEntry();
        }
        ArtifactDeploys.restoreSource(appId, jar);
        ApplicationReleases.restore(appId, onImage(image), ignored -> { });
        new HostService().clientFor(HostModel.localHostId()).ensureImage(RuntimeImageBuilds.reference(image), null);

        // 1. No version winds down: a backup waits for nothing.
        Said quiet = new Said();
        new InstanceBackups().backupNow(appId, quiet);
        assertThat(quiet.lines).as("step 1: nothing to wait for").noneMatch(line -> line.startsWith("Waits until"));

        // 2. A deploy just replaced the version before, which runs on for the app's own 300 seconds. The backup says
        //    what it waits for, writes nothing and leaves the app free; it is made once that version stopped.
        int before = replaced(appId, "two");
        Said run = new Said();
        CompletableFuture<Integer> asked = beside(() -> new InstanceBackups().backupNow(appId, run));
        Poll.until("step 2: the run says what it waits for", Duration.ofSeconds(10), Duration.ofMillis(20),
            () -> !run.lines.isEmpty());
        assertThat(List.of(run.lines.getFirst(), InstanceOperationLock.production().runIfIdle(appId, () -> { }),
                backupCount(appId), asked.isDone()))
            .as("step 2: THE ASSERTION, it waits, says so, and holds nothing")
            .isEqualTo(List.of("Waits until the previous version of wind-down-app finished its last requests and"
                + " stopped", true, 1L, false));
        Now.setOffset(offset.plusSeconds(301));
        Row made = Models.get(InstanceBackupModel.class).findById(asked.get(30, TimeUnit.SECONDS));
        assertThat(List.of(made.get(InstanceBackupModel.STATUS), new InstanceService().liveStatus(before).running()))
            .as("step 2: THE ASSERTION, made once that version stopped")
            .isEqualTo(List.of(InstanceBackupModel.STATUS_COMPLETE, false));

        // 3. A schedule's backup waits the same way.
        replaced(appId, "three");
        int nightly = BackupLaneFixture.schedule(appId, "wind-down nightly", StepFailurePolicy.ABORT, false);
        CompletableFuture<Row> fired = beside(() -> new RecordSchedules(APP.database()).runNow(nightly));
        Poll.never("step 3: nothing is made while that version runs", Duration.ofMillis(600),
            () -> backupCount(appId) != 2 || fired.isDone());
        Now.setOffset(offset.plusSeconds(610));
        fired.get(30, TimeUnit.SECONDS);
        assertThat(completeBackups(appId)).as("step 3: THE ASSERTION, the schedule's backup is made").isEqualTo(3);

        // 4. A person's call waits no longer than a call may; then it is refused in words, nothing written, and the
        //    version before still has its time.
        int last = replaced(appId, "four");
        CompletableFuture<Throwable> called = beside(() -> catchThrowable(() -> OperationPipeline.invoke(
            OperationRequest.of(InstanceOperations.BACKUP, ZenitPlacementSurface.HTTP_API)
                .caller(TenantConduits.operator())
                .subjects(List.of(Models.get(InstanceModel.class).findById(appId))))));
        Poll.never("step 4: it waits", Duration.ofMillis(600), called::isDone);
        Now.setOffset(offset.plusSeconds(640));
        assertThat(MicrocopyText.say(HohenheimViolations.wordsOf(called.get(30, TimeUnit.SECONDS))))
            .as("step 4: THE ASSERTION, why, in words")
            .contains("No backup of wind-down-app was made").contains("the previous one has not stopped yet");
        assertThat(List.of(backupCount(appId), new InstanceService().liveStatus(last).running()))
            .as("step 4: nothing written, nothing stopped").isEqualTo(List.of(3L, true));
        new InstanceService().stop(appId);
        ApplicationReleases.destroyFor(appId);
        ArtifactDeploys.discard(appId);
    }

    /**
     * A server is recovered: its Hohenheim's own database is put back on a machine with a new, empty disk, so it knows
     * apps whose folders and containers are nowhere. Nothing starts on empty folders, a person says once that the disk
     * is new, and the backup brings the app back; a disk that was only away is taken back with everything on it.
     */
    @Test
    void anAppComesBackFromItsBackupOnAServerWithANewDiskJourney(@TempDir Path tmp) throws Exception {
        onFakeHost(tmp, SnapshotRuntime::new, (ignored, daemon) -> newDiskJourney(tmp));
    }

    private static void newDiskJourney(Path tmp) throws Exception {
        FakeHostVolumes volumes = FakeHostVolumes.install();
        Row server = Models.get(HostModel.class).findById(HostModel.localHostId());
        String here = HostModel.nameOf(HostModel.localHostId());
        String root = StorageAreas.first(server).root();
        Row image = Models.get(RuntimeImageModel.class).createEmptyRow();
        image.set(RuntimeImageModel.NAME, "new-disk-runtime");
        image.set(RuntimeImageModel.DOCKER_IMAGE, "fake/new-disk:1");
        image.set(RuntimeImageModel.BUILD_CONTEXT, "images/java-25");
        image.set(RuntimeImageModel.DEFAULT_COMMAND, "java -jar app.jar");
        image.set(RuntimeImageModel.DEFAULT_PORT, 8080);
        Models.get(RuntimeImageModel.class).save(image);
        Row storage = Models.get(BackupTargetModel.class).createEmptyRow();
        storage.set(BackupTargetModel.NAME, "new-disk-target");
        storage.set(BackupTargetModel.KIND, LocalFolderStorageKind.ID.toString());
        storage.set(BackupTargetModel.SETTINGS, Map.of(LocalFolderStorageKind.FOLDER.getName(),
            Files.createDirectories(tmp.resolve("new-disk-target")).toString()));
        Models.get(BackupTargetModel.class).save(storage);
        int appId = appOf("new-disk-app", image, storage);
        InstanceVolumes.declare(appId, "settings", "/data/settings", 8L << 20, false, false, null);
        int filmsId = appOf("new-disk-films", image, storage);
        Row films = Models.get(SharedFolderModel.class).createEmptyRow();
        films.set(SharedFolderModel.NAME, "films");
        films.set(SharedFolderModel.SERVER_ID, HostModel.localHostId());
        Models.get(SharedFolderModel.class).save(films);
        Row use = Models.get(SharedFolderUseModel.class).createEmptyRow();
        use.set(SharedFolderUseModel.FOLDER_ID, films.get(SharedFolderModel.ID));
        use.set(SharedFolderUseModel.INSTANCE_ID, filmsId);
        use.set(SharedFolderUseModel.CONTAINER_PATH, "/films");
        use.set(SharedFolderUseModel.WRITES, true);
        Models.get(SharedFolderUseModel.class).save(use);
        int release = started(appId, image, tmp);
        int filmsRelease = started(filmsId, image, tmp);
        Path shared = volumes.directoryOf(here, SharedFolders.hostPathOf(films));
        Files.writeString(shared.resolve("film.txt"), "a film");
        Path settings = folderOf(volumes, here, appId, "settings");
        Files.writeString(Files.createDirectories(settings).resolve("conf.txt"), "as backed up");

        // 1. The server knows its data by its disk, and the app is backed up.
        AreaData.watch();
        assertThat(identityOf(server)).as("step 1: known by its disk").contains("volumes-of-" + here);
        InstanceBackups backups = new InstanceBackups();
        int backupId = backups.backupNow(appId);
        Row backup = Models.get(InstanceBackupModel.class).findById(backupId);

        // 2. Another machine, a new disk at the same place: neither the app nor its backup lands there unasked, and
        //    the attention list leads to the server with what to press.
        Path aside = tmp.resolve("the-old-disk");
        Files.move(settings, aside);
        Path sharedAside = tmp.resolve("the-old-films");
        Files.move(shared, sharedAside);
        FakeHostVolumes.FILE_SYSTEMS.put(root, "new-disk");
        new InstanceService().stop(release);
        new InstanceService().stop(filmsRelease);
        assertThat(List.of(said(catchThrowable(() -> new InstanceService().deploy(release)))
                .contains("another file system is there"), said(catchThrowable(() -> restoredAs(backups, backup,
                "new-disk-refused"))).contains("This disk is new and empty")))
            .as("step 2: both refused, the restore saying how to go on").containsExactly(true, true);
        assertThat(attention()).as("step 2: THE ASSERTION, on the attention list")
            .anyMatch(line -> line.contains("The data of the apps on " + here + " is not there")
                && line.contains("This disk is new and empty"));

        // 3. An empty disk is not taken by accident: only with the word that it is new. The app is not started on it.
        assertThat(said(catchThrowable(() -> AreaData.accept(server, root, false))))
            .as("step 3: THE ASSERTION, refused without that word").contains("none of its app folders is there");
        assertThat(identityOf(server)).as("step 3: nothing changed").contains("volumes-of-" + here);
        assertThat(MicrocopyText.say(AreaData.accept(server, root, true)))
            .as("step 3: taken").contains("2 apps had data on the old one");
        assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15))).as("step 3: settled").isTrue();
        String code = RecordCodes.codeUnjudged(InstanceBackupModel.MODEL_ID, String.valueOf(backupId));
        assertThat(attention()).as("step 3: the server is settled, the app names its backup")
            .noneMatch(line -> line.contains("The data of the apps on"))
            .anyMatch(line -> line.contains("new-disk-app waits for its data") && line.contains(code));
        assertThat(List.of(said(catchThrowable(() -> new InstanceService().deployTelling(release, DeployTrigger.API)))
                .contains("so it would run on empty ones"), said(catchThrowable(() -> backups.backupNow(appId)))
                .contains("its folders settings are not on the disk"), backupCount(appId), running(appId),
                Files.exists(settings)))
            .as("step 3: THE ASSERTION, not started by a person either, no empty copy made, no empty folder")
            .containsExactly(true, true, 1L, false, false);

        // 3a. An app that only uses a shared folder is held the same way, and says what to do; nobody's start and no
        //     size limit makes the folder, only the press that says so, which starts nothing.
        assertThat(attention()).as("step 3a: THE ASSERTION, on the attention list")
            .anyMatch(line -> line.contains("new-disk-films waits for a shared folder") && line.contains("films")
                && line.contains("Make this folder again"));
        assertThat(List.of(said(catchThrowable(() -> new InstanceService().deployTelling(filmsRelease,
                DeployTrigger.API))).contains("the shared folder films it uses is not on its disk"), running(filmsId),
                Files.exists(shared))).as("step 3a: THE ASSERTION, not started, no empty folder")
            .containsExactly(true, false, false);
        assertThat(MicrocopyText.say(SharedFolders.makeAgain(films))).as("step 3a: made").contains("again, empty");
        assertThat(List.of(Files.isDirectory(shared), running(filmsId), said(catchThrowable(() ->
                SharedFolders.makeAgain(films))).contains("is there already")))
            .as("step 3a: there, nothing started, not made twice").containsExactly(true, false, true);
        new InstanceService().deployTelling(filmsRelease, DeployTrigger.API);
        assertThat(List.of(running(filmsId), waits(filmsId))).as("step 3a: a person starts it")
            .containsExactly(true, false);
        new InstanceService().stop(filmsRelease);
        Files.delete(shared);

        // 4. THE ASSERTION: the archive in, the app and its data back, started.
        int newId = restoredAs(backups, backup, "new-disk-back");
        assertThat(List.of(running(newId), Files.readString(folderOf(volumes, here, newId, "settings")
                .resolve("conf.txt")))).as("step 4: back on the new disk").containsExactly(true, "as backed up");
        ApplicationReleases.destroyFor(newId);
        ArtifactDeploys.discard(newId);

        // 5. The disk was only away after all, and comes back: said once, the first app runs on its own folder again.
        Files.move(aside, settings);
        Files.move(sharedAside, shared);
        FakeHostVolumes.FILE_SYSTEMS.remove(root);
        assertThat(catchThrowable(() -> new InstanceService().deploy(release))).as("step 5: refused until said")
            .isInstanceOf(Violations.class);
        AreaData.accept(server, root, false);
        assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15))).as("step 5: settled").isTrue();
        new InstanceService().deployTelling(release, DeployTrigger.API);
        assertThat(List.of(running(appId), Files.readString(settings.resolve("conf.txt")), waits(appId)))
            .as("step 5: THE ASSERTION, nothing lost, nothing waits").containsExactly(true, "as backed up", false);
        ApplicationReleases.destroyFor(filmsId);
        ArtifactDeploys.discard(filmsId);
        ApplicationReleases.destroyFor(appId);
        ArtifactDeploys.discard(appId);
    }

    /**
     * The disk of a database server is replaced: the server is held by itself, on an install that knew its data by
     * nothing as well as after a person said that the disk is new, and an empty one is never made of it. Its databases
     * come back from their dumps on one new server, and the app that used them starts on what came back.
     */
    @Test
    void aDatabaseServerComesBackFromItsDumpsOnANewDiskJourney(@TempDir Path tmp) throws Exception {
        NightlyLedger engine = new NightlyLedger();
        try (DumpTargetFixture dumps = DumpTargetFixture.install("new-disk-dumps")) {
            onFakeHost(tmp, SnapshotRuntime::new, (ignored, daemon) -> {
                try {
                    newDatabaseDiskJourney(tmp, engine, daemon);
                } catch (Exception | AssertionError failed) {
                    // The rows it leaves are sealed with this journey's keys, which no other journey reads.
                    try {
                        engine.forgetServers();
                    } catch (Exception kept) {
                        failed.addSuppressed(kept);
                    }
                    throw failed;
                }
                engine.forgetServers();
            });
        } finally {
            engine.dropAll();
        }
    }

    private static void newDatabaseDiskJourney(Path tmp, NightlyLedger engine, FakeDockerDaemon daemon)
            throws Exception {
        daemon.installDatabaseKind();
        HostFixtures.makeLocalPlaceable(16L * 1024);
        FakeHostVolumes volumes = FakeHostVolumes.install();
        Row server = Models.get(HostModel.class).findById(HostModel.localHostId());
        String here = HostModel.nameOf(HostModel.localHostId());
        String root = StorageAreas.first(server).root();
        Row image = Models.get(RuntimeImageModel.class).createEmptyRow();
        image.set(RuntimeImageModel.NAME, "new-disk-database-runtime");
        image.set(RuntimeImageModel.DOCKER_IMAGE, "fake/new-disk:1");
        image.set(RuntimeImageModel.BUILD_CONTEXT, "images/java-25");
        image.set(RuntimeImageModel.DEFAULT_COMMAND, "java -jar app.jar");
        image.set(RuntimeImageModel.DEFAULT_PORT, 8080);
        Models.get(RuntimeImageModel.class).save(image);

        // 1. Two databases on the server's PostgreSQL, an app without a folder of its own on the first, and that
        //    night's dumps. The versions before recorded nothing of a disk that held database servers alone, which is
        //    what this one is put back to.
        int salesId = engine.madeOnServer("disk-sales");
        int stockId = engine.madeOnServer("disk-stock");
        Integer oldServer = Models.get(DatabaseModel.class).findById(salesId).get(DatabaseModel.ENGINE_ID);
        assertThat((Integer) Models.get(DatabaseModel.class).findById(stockId).get(DatabaseModel.ENGINE_ID))
            .as("step 1 anchor: one server holds both").isEqualTo(oldServer);
        int oldEngine = DatabaseInstances.owned(salesId).get(InstanceModel.ID);
        String oldHandle = FakeDockerDaemon.handleOf(oldEngine);
        Path data = folderOf(volumes, here, oldEngine, DatabaseContainerKind.DATA_FOLDER);
        Files.writeString(data.resolve("PG_VERSION"), "17");
        Row app = Models.get(InstanceModel.class).createEmptyRow();
        app.set(InstanceModel.NAME, "new-disk-shop");
        app.set(InstanceModel.KIND, ApplicationKind.ID.toString());
        app.set(InstanceModel.HOST_ID, HostModel.localHostId());
        app.set(InstanceModel.RUNTIME_IMAGE_ID, image.get(RuntimeImageModel.ID));
        Models.get(InstanceModel.class).save(app);
        int appId = app.get(InstanceModel.ID);
        Row link = Models.get(InstanceDatabaseModel.class).createEmptyRow();
        link.set(InstanceDatabaseModel.INSTANCE_ID, appId);
        link.set(InstanceDatabaseModel.DATABASE_ID, salesId);
        link.set(InstanceDatabaseModel.ENV_PREFIX, "DB");
        Models.get(InstanceDatabaseModel.class).save(link);
        int release = started(appId, image, tmp);
        new HostService().clientFor(HostModel.localHostId()).ensureImage(RuntimeImageBuilds.reference(image), null);
        engine.note(salesId, "sold that night");
        engine.note(stockId, "counted that night");
        List<Integer> dumps = new ArrayList<>();
        for (int id : List.of(salesId, stockId)) {
            dumps.add(DatabaseBackups.backUp(engine, Models.get(DatabaseModel.class).findById(id)
                .get(DatabaseModel.NAME)).get(DatabaseDumpModel.ID));
        }
        assertThat(identityOf(server)).as("step 1: THE ASSERTION, this version knows the disk since the server's start")
            .contains("volumes-of-" + here);
        HostFixtures.newStorage(HostModel.localHostId());

        // 2. The machine comes back with a new, empty disk and no container: the server is not started on it, by
        //    itself, by a database that needs it, or by a person, and no folder is made for it.
        new InstanceService().stop(release);
        Path aside = tmp.resolve("the-old-database-disk");
        Files.move(data, aside);
        FakeHostVolumes.FILE_SYSTEMS.put(root, "new-disk");
        daemon.removeOutside(oldHandle);
        daemon.removeOutside(FakeDockerDaemon.handleOf(release));
        assertThat(startsOf(oldEngine, oldServer)).as("step 2: THE ASSERTION, every way to start it is refused")
            .hasSize(4).allMatch(said -> said.contains("its data at " + root + " is not there yet"));
        assertThat(List.of(Files.exists(data), daemon.exists(oldHandle), running(appId)))
            .as("step 2: THE ASSERTION, no empty server, and no app without its database")
            .containsExactly(false, false, false);
        assertThat(attention()).as("step 2: on the attention list")
            .anyMatch(line -> line.contains("The data of the apps on " + here + " is not there"));

        // 3. A person says that the disk is new: the server stays held all the same, and says to restore its dumps.
        AreaData.accept(server, root, true);
        assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15))).as("step 3: settled").isTrue();
        assertThat(startsOf(oldEngine, oldServer)).as("step 3: THE ASSERTION, still refused, naming its folder")
            .hasSize(4).allMatch(said -> said.contains("postgres-local was not started or copied")
                && said.contains("Restore the newest dump of each of its databases"));
        assertThat(List.of(Files.exists(data), daemon.exists(oldHandle), running(appId)))
            .as("step 3: THE ASSERTION, still no empty server").containsExactly(false, false, false);
        assertThat(attention()).as("step 3: the server is on the attention list, with what brings its data back")
            .anyMatch(line -> line.startsWith("postgres-local waits for its data")
                && line.contains("restored as a new database"));

        // 4. Each dump restored as a new database, nothing chosen: the first on a new server, the second beside it.
        assertThat(MicrocopyText.say(DatabaseRestores.landingOf(Models.get(DatabaseDumpModel.class)
            .findById(dumps.getFirst()), null).words())).as("step 4: said before anything is made")
            .contains("on a new database server of its kind and version").contains("its data went with the disk");
        List<Integer> back = new ArrayList<>();
        for (int dumpId : dumps) {
            Row restored = DatabaseRestores.restoreToNew(engine, dumpId, "disk-back-" + dumpId).record();
            back.add(restored.get(DatabaseModel.ID));
        }
        List<Integer> servers = back.stream().map(id -> (Integer) Models.get(DatabaseModel.class).findById(id)
            .get(DatabaseModel.ENGINE_ID)).distinct().toList();
        assertThat(servers).as("step 4: THE ASSERTION, one server for both, not the one that lost its data")
            .hasSize(1).doesNotContain(oldServer);
        assertThat(List.of(engine.notes(back.getFirst()), engine.notes(back.getLast())))
            .as("step 4: THE ASSERTION, that night's data")
            .isEqualTo(List.of(List.of("sold that night"), List.of("counted that night")));

        // 5. The app is given the database that came back, and starts on it.
        link.set(InstanceDatabaseModel.DATABASE_ID, back.getFirst());
        Models.get(InstanceDatabaseModel.class).save(link);
        ApplicationReleases.converge(appId, Map.of());
        int serving = ApplicationReleases.ownedServing(appId).get(InstanceModel.ID);
        Map<String, String> env = daemon.envOf(FakeDockerDaemon.handleOf(serving));
        assertThat(List.of(running(appId), env.get("DB_HOST"), engine.notes(env.get("DB_NAME"))))
            .as("step 5: THE ASSERTION, it runs on that night's data")
            .containsExactly(true, DatabaseInstances.handleOf(back.getFirst()), List.of("sold that night"));

        // 6. The old disk turns up after all: said once, the first server starts on its own data.
        Files.move(aside, data);
        AreaData.accept(server, root, false);
        assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(15))).as("step 6: settled").isTrue();
        DatabaseEngines.redeploy(oldServer);
        assertThat(List.of(daemon.isRunning(oldHandle), Files.readString(data.resolve("PG_VERSION")), waits(oldEngine)))
            .as("step 6: THE ASSERTION, nothing lost").containsExactly(true, "17", false);
        ApplicationReleases.destroyFor(appId);
        ArtifactDeploys.discard(appId);
    }

    /** @return what each way to start a database server answers: its boot, a person, a deploy, a database on it */
    private static List<String> startsOf(int engineId, int databaseServer) {
        return List.of(said(catchThrowable(() -> new InstanceService().bringUp(engineId))),
            said(catchThrowable(() -> new InstanceService().start(engineId, DeployTrigger.MANUAL))),
            said(catchThrowable(() -> new InstanceService().deploy(engineId))),
            said(catchThrowable(() -> DatabaseEngines.redeploy(databaseServer)).getCause()));
    }

    private static int appOf(String name, Row image, Row storage) {
        Row app = Models.get(InstanceModel.class).createEmptyRow();
        app.set(InstanceModel.NAME, name);
        app.set(InstanceModel.KIND, ApplicationKind.ID.toString());
        app.set(InstanceModel.HOST_ID, HostModel.localHostId());
        app.set(InstanceModel.RUNTIME_IMAGE_ID, image.get(RuntimeImageModel.ID));
        app.set(InstanceModel.BACKUP_TARGET_ID, storage.get(BackupTargetModel.ID));
        Models.get(InstanceModel.class).save(app);
        return app.get(InstanceModel.ID);
    }

    /** @return the release serving the app, from a program of one file */
    private static int started(int appId, Row image, Path tmp) throws Exception {
        Path jar = tmp.resolve("new-disk-" + appId + ".jar");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            zip.putNextEntry(new ZipEntry("app.txt"));
            zip.closeEntry();
        }
        ArtifactDeploys.restoreSource(appId, jar);
        ApplicationReleases.restore(appId, onImage(image), ignored -> { });
        return ApplicationReleases.ownedServing(appId).get(InstanceModel.ID);
    }

    private static boolean waits(int appId) {
        return RestoreWaits.waiting().stream().anyMatch(row -> row.get(InstanceModel.ID).equals(appId));
    }

    private static int restoredAs(InstanceBackups backups, Row backup, String name) {
        return backups.restoreToNew(backup, BackupStorages.forTarget(backup.get(InstanceBackupModel.TARGET_ID)), name,
            HostModel.localHostId()).instanceId();
    }

    private static String identityOf(Row server) {
        return Models.get(StorageAreaModel.class).firstOf(server.get(HostModel.ID)).get(StorageAreaModel.DATA_IDENTITY);
    }

    /** @return what the attention list says of storage and of apps that wait, a line per item */
    private static List<String> attention() {
        List<AttentionItem> items = new ArrayList<>();
        HostAttention.storageInTrouble(items);
        InstanceAttention.restoredAppsWaiting(items);
        return items.stream().map(item -> MicrocopyText.say(item.title()) + ": "
            + (item.detail() == null ? "" : MicrocopyText.say(item.detail()))).toList();
    }

    /** @return the release that served, replaced by one of the same program with another variable */
    private static int replaced(int appId, String greeting) {
        int before = ApplicationReleases.ownedServing(appId).get(InstanceModel.ID);
        new InstanceVariables().setValue(appId, null, "GREETING", InstanceVariableModel.KIND_PLAIN, greeting);
        ApplicationReleases.converge(appId, Map.of());
        assertThat(Objects.requireNonNull(ReleaseEngine.windingDown(appId)).get(InstanceModel.ID))
            .as("the version before winds down").isEqualTo(before);
        return before;
    }

    private static long completeBackups(int appId) {
        return Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.INSTANCE_ID.eq(appId))
            .where(InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_COMPLETE)).count();
    }

    /** Asks {@code work} on a thread of its own, as this one's operator. */
    private static <T> CompletableFuture<T> beside(Supplier<T> work) {
        CompletableFuture<T> answer = new CompletableFuture<>();
        Thread.ofVirtual().start(ExecutionContext.wrap(() -> Db.run(APP.database(), () -> {
            try {
                answer.complete(work.get());
            } catch (RuntimeException | Error failed) {
                answer.completeExceptionally(failed);
            }
        })));
        return answer;
    }

    /** The run of a backup that keeps what it is told, in English. */
    private static final class Said implements BackupRun {
        final List<String> lines = new CopyOnWriteArrayList<>();
        @Override public void progress(@NonNull Microcopy line) { lines.add(MicrocopyText.say(line)); }
        @Override public void stepDone(@NonNull Microcopy detail) { }
        @Override public void stepSkipped() { }
        @Override public void stepUndone(@NonNull Microcopy why) { }
        @Override public void lead(@NonNull Microcopy lead) { }
        @Override public void outcome(@NonNull Microcopy outcome) { }
        @Override public Duration took() { return null; }
        @Override public OperationCall.@NonNull StopListening onStop(@NonNull Runnable listener) {
            return OperationCall.StopListening.NONE;
        }
        @Override public boolean stopAsked() { return false; }
        @Override public void following(int backupId) { }
    }

    /** @return the fixture's image as an archive carries it, built over {@code image} as it stands here */
    private static ApplicationReleases.CarriedImage onImage(Row image) {
        return new ApplicationReleases.CarriedImage(IMAGE, null, RuntimeImages.contextFingerprint(image));
    }

    /** @return what of the app its page says is not live */
    private static ApplicationReleases.NotLive notLive(int appId) {
        Row app = Models.get(InstanceModel.class).findById(appId);
        return ApplicationReleases.notLive(app, ApplicationReleases.PendingReads.among(List.of(app)),
            InstanceDevices.madeWithOf(appId));
    }

    /** @return whether a deploy of the app finds nothing to change */
    private static boolean servesAsMadeNow(int appId) {
        Row serving = ApplicationReleases.ownedServing(appId);
        return Objects.requireNonNull(InstanceBackups.servingSource(Models.get(InstanceModel.class).findById(appId),
            serving)).madeFrom(serving);
    }

    private static Path folderOf(FakeHostVolumes volumes, String server, int appId, String name) {
        return volumes.directoryOf(server, InstanceVolumes.hostPathFor(appId, name));
    }

    private static void write(Path file, String content, int uid, int gid, int mode) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        FakeHostVolumes.give(file, uid, gid, mode);
    }

    private static boolean running(int appId) {
        return Objects.requireNonNull(ApplicationReleases.liveStatus(appId)).running();
    }

    /**
     * RB2: the way from a night's dump and backup back to a working app, once the app and its database are gone. Its
     * database lives in the tests' real PostgreSQL; only the engine's dump program is a fixture's. That night comes
     * after an update of Hohenheim that brought a newer version of the app's built-in runtime image, the app running on.
     */
    @Test
    void anAppAndItsDatabaseComeBackFromTheirNightsDumpAndBackupJourney(@TempDir Path tmp) throws Exception {
        var datasource = APP.database();
        FakeDockerDaemon daemon = new FakeDockerDaemon();
        daemon.install();
        daemon.installDatabaseKind();
        SnapshotRuntime runtime = new SnapshotRuntime(daemon.runtime());
        InstanceKinds.replace(new SnapshotKind(runtime));
        ImageTransport transport = new ImageTransport(daemon);
        DockerClient.overrideLocalTransportForTest(() -> transport);
        String priorData = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.DATA_PATH);
        String priorStaging = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Backup.STAGING_PATH);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH, tmp.resolve("data").toString());
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.STAGING_PATH, tmp.resolve("staging").toString());
        FieldEncryption.installKeyring(EncryptionKeyring.loadOrCreate(tmp.resolve("ring.keys")));
        NightlyLedger engine = new NightlyLedger();
        try (DumpTargetFixture dumps = DumpTargetFixture.install("rb2-dumps")) {
            Db.run(datasource, () -> {
                HostFixtures.admitLocal();
                HostFixtures.giveLocalVolumeQuota();
                HostFixtures.makeLocalPlaceable(16L * 1024);
                try {
                    FakeHostVolumes volumes = FakeHostVolumes.install();
                    // 1. An app made of an uploaded file on a built-in runtime image, a kept folder, its database
                    //    "ledger" attached, and a variable of its own that reaches that database by its address, as a
                    //    person set it.
                    RuntimeImageModel images = Models.get(RuntimeImageModel.class);
                    Integer imageId = images.findByName("java-25-browsing").get(RuntimeImageModel.ID);
                    images.find().where(RuntimeImageModel.ID.eq(imageId))
                        .assign(RuntimeImageModel.DOCKER_IMAGE, EARLIER_IMAGE).updateAll();
                    Row app = Models.get(InstanceModel.class).createEmptyRow();
                    app.set(InstanceModel.NAME, "rb2-ledger-app");
                    app.set(InstanceModel.KIND, "hohenheim:application");
                    app.set(InstanceModel.HOST_ID, HostModel.localHostId());
                    app.set(InstanceModel.RUNTIME_IMAGE_ID, imageId);
                    Models.get(InstanceModel.class).save(app);
                    int appId = app.get(InstanceModel.ID);
                    String here = HostModel.nameOf(HostModel.localHostId());
                    InstanceVolumes.declare(appId, "settings", "/data/settings", 8L << 20, false, false, null);
                    int ledgerId = engine.made("ledger");
                    Row link = Models.get(InstanceDatabaseModel.class).createEmptyRow();
                    link.set(InstanceDatabaseModel.INSTANCE_ID, appId);
                    link.set(InstanceDatabaseModel.DATABASE_ID, ledgerId);
                    link.set(InstanceDatabaseModel.ENV_PREFIX, "DB");
                    Models.get(InstanceDatabaseModel.class).save(link);
                    String oldAddress = DatabaseInstances.handleOf(ledgerId);
                    new InstanceVariables().setValue(appId, null, "LEDGER_DSN", InstanceVariableModel.KIND_SECRET,
                        "postgres://ledger:" + NightlyLedger.PASSWORD + "@" + oldAddress + ":5432/ledger");
                    Path jar = tmp.resolve("app.jar");
                    try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
                        zip.putNextEntry(new ZipEntry("app.txt"));
                        zip.write("ledger-source".getBytes(StandardCharsets.UTF_8));
                        zip.closeEntry();
                    }
                    ArtifactDeploys.restoreSource(appId, jar);
                    int servingId = ApplicationReleases.restore(appId, onImage(images.findById(imageId)),
                        ignored -> {}).instanceId();
                    assertThat(daemon.envOf(FakeDockerDaemon.handleOf(servingId)))
                        .as("step 1: the app runs on its database").containsEntry("DB_NAME", engine.nameOf(ledgerId));
                    Path settings = Files.createDirectories(volumes.directoryOf(here,
                        InstanceVolumes.hostPathFor(appId, "settings")));

                    // 1a. (2026-12-24) Its release was made by a Hohenheim before this one, which recorded a hash of what
                    //     it was made of and nothing beside it. Somebody then edits how many dumps of its database are
                    //     kept, which writes that database's record and reaches no app: it is backed up as it runs.
                    var target = new LocalDiskStorageAdapter(tmp.resolve("target"));
                    InstanceBackups backups = new InstanceBackups();
                    madeBeforeMarks(appId, servingId, imageId);
                    stored(DatabaseModel.class, ledgerId, DatabaseModel.DUMPS_KEPT.getName(), 5);
                    backups.backupNow(appId, null, target);

                    // 1b. The same release, not backed up since: that Hohenheim is updated, and the first start of this
                    //     one moves the image's row to the version it carries. The app runs on, untouched, and later its
                    //     database's dump is marked overdue, which writes that database's record too.
                    madeBeforeMarks(appId, servingId, imageId);
                    Seeds.run(datasource, new RuntimeImageSeeder());
                    assertThat(images.findById(imageId).get(RuntimeImageModel.DOCKER_IMAGE))
                        .as("step 1b anchor: the image's row moved").isNotEqualTo(EARLIER_IMAGE);
                    Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(ledgerId))
                        .assign(DatabaseModel.BACKUP_OVERDUE_AT, Now.instant()).updateAll();
                    Row owner = Models.get(InstanceModel.class).findById(appId);
                    Row serving = Models.get(InstanceModel.class).findById(servingId);
                    assertThat(List.of(ApplicationReleases.notLive(owner, ApplicationReleases.PendingReads.among(
                            List.of(owner)), Map.of()), Objects.requireNonNull(InstanceBackups.servingSource(owner,
                            serving)).madeFrom(serving)))
                        .as("step 1b: nobody changed the app, and a deploy would take the newer image")
                        .isEqualTo(List.of(ApplicationReleases.NotLive.NEWER_RUNTIME_IMAGE, false));

                    // 1c. What somebody did change since still refuses its backup, each change alone, before anything
                    //     is written: it would pair the image that serves with what that image never ran with. The
                    //     refusal names it, a value never.
                    long backedUp = backupCount(appId);
                    Map<String, String> refusals = new LinkedHashMap<>();
                    changesSinceItsRelease(appId, ledgerId, link.get(InstanceDatabaseModel.ID), images)
                        .forEach((what, change) -> {
                            change.made().run();
                            refusals.put(what, said(catchThrowable(() -> backups.backupNow(appId, null, target))));
                            change.takenBack().run();
                        });
                    assertThat(refusals.values()).as("step 1c: THE ASSERTION, every real difference refused")
                        .hasSize(6).allMatch(said -> said.contains("does not match its serving release"));
                    assertThat(List.of(refusals.get("a variable").contains("variable LEDGER_DSN"),
                            refusals.get("a limit").contains("setting "),
                            refusals.get("its start command").contains("setting "),
                            refusals.get("another runtime image").contains("runtime image"),
                            refusals.get("its database's password").contains(
                                "database ledger (DATABASE_URL, DB_PASSWORD, DB_URL)"),
                            refusals.get("its database's variables").contains("database ledger (OTHER_HOST")))
                        .as("step 1c: THE ASSERTION, each named: %s", refusals).containsOnly(true);
                    assertThat(String.join(" ", refusals.values())).as("step 1c: and no value in any")
                        .doesNotContain("rotated-password-2").doesNotContain(NightlyLedger.PASSWORD)
                        .doesNotContain("postgres://").doesNotContain("other.jar");
                    assertThat(backupCount(appId)).as("step 1c: nothing written").isEqualTo(backedUp);

                    // 2. That night: data in both, the app's backup, which names the version of the image that serves,
                    //    then the database's dump.
                    Files.writeString(settings.resolve("conf.txt"), "that night");
                    engine.note(ledgerId, "booked that night");
                    int backupId = backups.backupNow(appId, null, target);
                    Row backup = Models.get(InstanceBackupModel.class).findById(backupId);
                    BackupArchive.Opened opened = BackupArchive.openVerified(tmp.resolve("target").resolve(String.valueOf(
                        (Object) backup.get(InstanceBackupModel.REMOTE_KEY))), Files.createDirectories(tmp.resolve(
                        "opened")), FieldEncryption.requireKeyring());
                    assertThat(Objects.requireNonNull(Objects.requireNonNull(opened.manifest().application())
                            .runtimeImage()))
                        .as("step 2: THE ASSERTION, backed up, naming the image that serves, not the newer one")
                        .containsEntry("name", "java-25-browsing").containsEntry("docker_image", EARLIER_IMAGE);
                    assertThat(Objects.requireNonNull(InstanceBackupModel.databasesOf(backup)))
                        .as("step 2: THE ASSERTION, the backup names the database the app used, by its address")
                        .containsExactly(new InstanceBackupModel.UsedDatabase(ledgerId, "ledger",
                            engine.nameOf(ledgerId), oldAddress));
                    int dumpId = DatabaseBackups.backUp(engine, "ledger").get(DatabaseDumpModel.ID);
                    // The day after: more data, which the way back must not bring.
                    Files.writeString(settings.resolve("conf.txt"), "the day after");
                    engine.note(ledgerId, "booked the day after");

                    // 3. The app and its database are deleted; the backup and the dump stay.
                    new InstanceService().destroy(appId);
                    engine.destroyById(ledgerId, true);
                    assertThat(List.of(Models.get(DatabaseModel.class).findById(ledgerId) == null,
                            DatabaseDumpModel.isRestorable(Models.get(DatabaseDumpModel.class).findById(dumpId))))
                        .as("step 3: the database is gone, its dump is not").containsExactly(true, true);

                    // 4. database_dump_restore: the dump into a new database.
                    int backId = DatabaseRestores.restoreToNew(engine, dumpId, "ledger-back").record()
                        .get(DatabaseModel.ID);
                    assertThat(engine.notes(backId)).as("step 4: the new database holds that night's data")
                        .containsExactly("booked that night");

                    // 5. backup_restore: the backup into a new app, which is made whole and NOT started: it waits for
                    //    its database, names the database it had and its nearest dump, and the variable that names
                    //    the database it came from by its key alone.
                    InstanceBackups.Restored restored = backups.restoreToNew(backup, target, "rb2-ledger-back",
                        HostModel.localHostId());
                    int newId = restored.instanceId();
                    Row made = Models.get(InstanceModel.class).findById(newId);
                    String waits = MicrocopyText.say(RestoreWaits.words(made, Objects.requireNonNull(
                        RestoreWaits.stored(made))));
                    String dumpCode = RecordCodes.codeUnjudged(DatabaseDumpModel.MODEL_ID, String.valueOf(dumpId));
                    assertThat(List.of(ApplicationReleases.ownedServing(newId) == null,
                            Files.readString(volumes.directoryOf(here, InstanceVolumes.hostPathFor(newId, "settings"))
                                .resolve("conf.txt")),
                            Files.readAllBytes(ArtifactDeploys.acceptedArtifact(newId)).length > 0))
                        .as("step 5: THE ASSERTION, made with its folder and its program, and not started")
                        .containsExactly(true, "that night", true);
                    assertThat(waits).as("step 5: what it waits for, in words")
                        .contains("rb2-ledger-back is made and not started").contains("ledger, whose nearest dump is "
                            + dumpCode).contains("LEDGER_DSN").doesNotContain(NightlyLedger.PASSWORD)
                        .doesNotContain(oldAddress);
                    assertThat(RestoreWaits.next(made, Objects.requireNonNull(RestoreWaits.stored(made))))
                        .as("step 5: the calls that follow").startsWith("database_dump_restore code=" + dumpCode)
                        .contains("app_database_set app=").endsWith("deploy code="
                            + RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(newId)));

                    // 6. Nothing but a person starts it: the system's deploy is refused in words.
                    assertThat(said(catchThrowable(() -> new InstanceService().deployTelling(newId,
                            DeployTrigger.SYSTEM))))
                        .as("step 6: THE ASSERTION, the system does not start it")
                        .contains("waits for its database").contains("only a person's deploy");

                    // 7. app_database_set: the restored database attached to it, an existing one. A person's deploy
                    //    is refused while its own variable still names the database of the app it came from.
                    Row attach = Models.get(InstanceDatabaseModel.class).createEmptyRow();
                    attach.set(InstanceDatabaseModel.INSTANCE_ID, newId);
                    attach.set(InstanceDatabaseModel.DATABASE_ID, backId);
                    attach.set(InstanceDatabaseModel.ENV_PREFIX, "DB");
                    Models.get(InstanceDatabaseModel.class).save(attach);
                    String refused = said(catchThrowable(() -> new InstanceService().deployTelling(newId,
                        DeployTrigger.API)));
                    assertThat(List.of(refused.contains("LEDGER_DSN"), refused.contains(NightlyLedger.PASSWORD),
                            ApplicationReleases.ownedServing(newId) == null))
                        .as("step 7: THE ASSERTION, refused naming the variable by its key, nothing started")
                        .containsExactly(true, false, true);

                    // 8. variable_set removes it; deploy: the app starts on the program of that night, against the new
                    //    database, and finds that night's data; it waits for nothing any more.
                    new InstanceVariables().unset(newId, "LEDGER_DSN");
                    new InstanceService().deployTelling(newId, DeployTrigger.API);
                    int release = ApplicationReleases.ownedServing(newId).get(InstanceModel.ID);
                    Map<String, String> env = daemon.envOf(FakeDockerDaemon.handleOf(release));
                    assertThat(List.of(new InstanceService().liveStatus(release).running(), env.get("DB_HOST"),
                            engine.notes(Objects.requireNonNull(env.get("DB_NAME"))),
                            Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(newId)).first()
                                .get(InstanceModel.RESTORE_WAITS) == null))
                        .as("step 8: THE ASSERTION, running against the restored database with that night's data")
                        .containsExactly(true, DatabaseInstances.handleOf(backId), List.of("booked that night"), true);
                    // The night's image was built of a recipe this Hohenheim no longer packages.
                    assertThat(List.of(notLive(newId), servesAsMadeNow(newId)))
                        .as("step 8: THE ASSERTION, the newer runtime image waits for its next deploy")
                        .isEqualTo(List.of(ApplicationReleases.NotLive.NEWER_RUNTIME_IMAGE, false));
                    ApplicationReleases.destroyFor(newId);
                    Files.deleteIfExists(ArtifactDeploys.acceptedArtifact(newId));
                    engine.destroyById(backId, true);
                } catch (IOException failed) {
                    throw new IllegalStateException(failed);
                } finally {
                    FakeHostVolumes.uninstall();
                }
            });
        } finally {
            Db.run(datasource, () -> Seeds.run(datasource, new RuntimeImageSeeder()));
            engine.dropAll();
            daemon.close();
            FakeDockerDaemon.restore();
            FieldEncryption.installKeyring(null);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Backup.STAGING_PATH, priorStaging);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH, priorData);
        }
    }

    /** The version of java-25-browsing the Hohenheim before the update carried. */
    private static final String EARLIER_IMAGE = "hohenheim/java-25-browsing:0";

    /** The digest of the recipe that version was built from, which no Hohenheim of today packages. */
    private static final String EARLIER_RECIPE = "0e".repeat(32);

    /**
     * Makes the app's release what the Hohenheim before 2026-12-24 left: its fingerprint holds the recipe its runtime
     * image had then and no marks stand beside it, and the image it stands on is built of that recipe, a later build of
     * the same image of another.
     */
    private static void madeBeforeMarks(int appId, int releaseId, Integer imageId) {
        String base = "sha256:" + "c".repeat(64);
        Row owner = Models.get(InstanceModel.class).findById(appId);
        Row release = Models.get(InstanceModel.class).findById(releaseId);
        Map<String, Object> source = new LinkedHashMap<>(Objects.requireNonNull(InstanceBackups.servingSource(owner,
            release), "the source the release serves").settings());
        source.put("runtime_image_content", EARLIER_RECIPE);
        Map.of(base, EARLIER_RECIPE, "sha256:" + "d".repeat(64), "1f".repeat(32)).entrySet().stream()
            .sorted(Map.Entry.comparingByKey()).forEach(built -> {
                Row build = Models.get(BuildOperationModel.class).createEmptyRow();
                build.set(BuildOperationModel.FOR_MODEL, RuntimeImageModel.MODEL_ID.toString());
                build.set(BuildOperationModel.FOR_ID, imageId);
                build.set(BuildOperationModel.BUILDER_KIND, BuildOperationModel.KIND_DOCKERFILE);
                build.set(BuildOperationModel.STATUS, BuildOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED));
                build.set(BuildOperationModel.IMAGE_ID, built.getKey());
                build.set(BuildOperationModel.SOURCE_REF, built.getValue());
                Models.get(BuildOperationModel.class).save(build);
            });
        String fingerprint = ReleaseEngine.sourceFingerprint(appId, source);
        ApplicationReleases.inScopeUnchecked(appId, () -> {
            Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(release));
            settings.put("source_fingerprint", fingerprint);
            settings.put(RuntimeImageBuilds.RELEASE_BASE, base);
            settings.remove(SourceMarks.KEY);
            release.set(InstanceModel.SETTINGS, settings);
            InstanceModel.saveConfiguration(release);
        });
    }

    /** A change somebody makes to an app after its release, and how it is taken back. */
    private record Changed(Runnable made, Runnable takenBack) {
    }

    /** @return what a backup beside the image that serves would hold and that image never ran with, by name */
    private static Map<String, Changed> changesSinceItsRelease(int appId, int databaseId, Integer linkId,
                                                               RuntimeImageModel images) {
        Row app = Models.get(InstanceModel.class).findById(appId);
        Object imageId = app.get(InstanceModel.RUNTIME_IMAGE_ID);
        String variable = new InstanceVariables().heldValue(appId, "LEDGER_DSN");
        Map<String, Changed> changes = new LinkedHashMap<>();
        changes.put("a variable", new Changed(() -> variable(appId, "postgres://elsewhere"),
            () -> variable(appId, variable)));
        changes.put("a limit", new Changed(() -> settings(appId, Map.of("memory_limit_mb", 768)),
            () -> settings(appId, InstanceModel.settingsOf(app))));
        changes.put("its start command", new Changed(() -> settings(appId, Map.of("command", "java -jar other.jar")),
            () -> settings(appId, InstanceModel.settingsOf(app))));
        changes.put("another runtime image", new Changed(
            () -> stored(InstanceModel.class, appId, InstanceModel.RUNTIME_IMAGE_ID.getName(),
                images.findByName("java-25-media").get(RuntimeImageModel.ID)),
            () -> stored(InstanceModel.class, appId, InstanceModel.RUNTIME_IMAGE_ID.getName(), imageId)));
        changes.put("its database's password", new Changed(
            () -> stored(DatabaseModel.class, databaseId, DatabaseModel.DB_PASSWORD.getName(), "rotated-password-2"),
            () -> stored(DatabaseModel.class, databaseId, DatabaseModel.DB_PASSWORD.getName(),
                NightlyLedger.PASSWORD)));
        changes.put("its database's variables", new Changed(
            () -> stored(InstanceDatabaseModel.class, linkId, InstanceDatabaseModel.ENV_PREFIX.getName(), "OTHER"),
            () -> stored(InstanceDatabaseModel.class, linkId, InstanceDatabaseModel.ENV_PREFIX.getName(), "DB")));
        return changes;
    }

    private static void variable(int appId, String value) {
        new InstanceVariables().setValue(appId, null, "LEDGER_DSN", InstanceVariableModel.KIND_SECRET, value);
    }

    private static void settings(int appId, Map<String, Object> settings) {
        stored(InstanceModel.class, appId, InstanceModel.SETTINGS.getName(), new LinkedHashMap<>(settings));
    }

    /** Saves one column of a record, as somebody's edit of it does. */
    private static <M extends Model> void stored(Class<M> model, Integer id, String column, Object value) {
        Row row = Models.get(model).findById(id);
        row.set(column, value);
        Models.get(model).save(row);
    }

    /**
     * Managed PostgreSQL databases whose data lives in the tests' shared PostgreSQL, each in a database of its own
     * named as its record's: a dump is the ledger table as SQL, a load runs it; nothing else of the engine is faked.
     */
    private static final class NightlyLedger extends DatabaseService {

        /** The password every ledger database signs in with. */
        static final String PASSWORD = "ledger-night-password-1";

        private final List<String> made = new CopyOnWriteArrayList<>();

        /** The test database that stands for each database made on a shared server, by the name it has there. */
        private final Map<String, String> stands = new ConcurrentHashMap<>();

        /** @return a running database of that name, its table made, as a provision makes it */
        int made(String name) throws IOException {
            Row row = Models.get(DatabaseModel.class).createEmptyRow();
            row.set(DatabaseModel.NAME, name);
            row.set(DatabaseModel.ENGINE, DatabaseModel.ENGINE_POSTGRES);
            row.set(DatabaseModel.PLACEMENT, DatabaseModel.PLACEMENT_DEDICATED);
            row.set(DatabaseModel.DB_USER, "ledger");
            row.set(DatabaseModel.DB_PASSWORD, PASSWORD);
            row.set(DatabaseModel.DB_NAME, SharedPostgres.newDatabaseName("rbledger"));
            row.set(DatabaseModel.HOST_ID, HostModel.localHostId());
            row.set(DatabaseModel.STATUS, DatabaseModel.STATUS_PROVISIONING);
            Models.get(DatabaseModel.class).save(row);
            provisionInserted(row);
            run(nameOf(row.get(DatabaseModel.ID)), "CREATE TABLE ledger (id serial PRIMARY KEY, note text)");
            return row.get(DatabaseModel.ID);
        }

        /** @return a running database on its host's shared PostgreSQL server, its table made */
        int madeOnServer(String name) throws IOException {
            Row row = insertRecord(name, ManagedDatabase.Engine.POSTGRES, null, TenantDatabases.userNameFor(name),
                PASSWORD, TenantDatabases.logicalNameFor(name), false, HostService.LOCAL_HOST_NAME,
                ResourceLimits.none(), DatabaseModel.STATUS_PROVISIONING);
            provisionInserted(row);
            run(nameOf(row.get(DatabaseModel.ID)), "CREATE TABLE ledger (id serial PRIMARY KEY, note text)");
            return row.get(DatabaseModel.ID);
        }

        /** Removes the database servers of this host with their databases: their passwords are sealed with its keys. */
        void forgetServers() throws IOException {
            for (Row server : Models.get(DatabaseEngineModel.class).find()
                    .where(DatabaseEngineModel.HOST_ID.eq(HostModel.localHostId())).all()) {
                int serverId = server.get(DatabaseEngineModel.ID);
                for (Row database : DatabaseEngines.databasesOn(serverId)) {
                    int id = database.get(DatabaseModel.ID);
                    Models.get(InstanceDatabaseModel.class).find().where(InstanceDatabaseModel.DATABASE_ID.eq(id))
                        .delete();
                    HardDeletes.byId(Models.get(DatabaseModel.class), id);
                }
                DatabaseEngines.destroy(serverId, true);
            }
        }

        /** @return the test database that stands for one of that name: a server's own names are no test database's */
        private String at(String database) {
            return this.stands.getOrDefault(database, database);
        }

        /** @return the name of the database a record keeps its data in */
        String nameOf(int databaseId) {
            return Models.get(DatabaseModel.class).findById(databaseId).get(DatabaseModel.DB_NAME);
        }

        void note(int databaseId, String note) throws IOException {
            run(nameOf(databaseId), "INSERT INTO ledger (note) VALUES ('" + note.replace("'", "''") + "')");
        }

        List<String> notes(int databaseId) throws IOException {
            return notes(nameOf(databaseId));
        }

        /** @return the ledger's notes in the database of that name, in the order they were booked */
        List<String> notes(String database) throws IOException {
            try (Connection connection = SharedPostgres.address(at(database)).connect(new Properties());
                 Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT note FROM ledger ORDER BY id")) {
                List<String> notes = new ArrayList<>();
                while (rows.next()) {
                    notes.add(rows.getString(1));
                }
                return notes;
            } catch (SQLException failed) {
                throw new IOException(failed);
            }
        }

        @Override
        public ManagedDatabase.Connection provisionInserted(@NonNull Row created) throws IOException {
            int id = created.get(DatabaseModel.ID);
            String database = created.get(DatabaseModel.DB_NAME);
            if (DatabaseModel.isShared(created)) {
                this.stands.put(database, SharedPostgres.newDatabaseName("rbserver"));
            }
            SharedPostgres.createDatabase(at(database), null);
            this.made.add(at(database));
            if (DatabaseModel.isShared(created)) {
                DatabaseEngines.ensureRunning(created.get(DatabaseModel.ENGINE_ID));
                Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(id))
                    .assign(DatabaseModel.STATUS, DatabaseModel.STATUS_ACTIVE).updateAll();
                return null;
            }
            EngineHandles.plant(id, String.valueOf((Object) created.get(DatabaseModel.NAME)),
                DatabaseModel.ENGINE_POSTGRES, InstanceModel.STATUS_STOPPED);
            new InstanceService().deploy(DatabaseInstances.owned(id).get(InstanceModel.ID));
            Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(id))
                .assign(DatabaseModel.STATUS, DatabaseModel.STATUS_ACTIVE).updateAll();
            return null;
        }

        @Override
        public Path backupToFile(Row database, Path directory, String baseName,
                                 InstanceOperationLock.@NonNull Contention contention, @NonNull DumpForm form)
                throws IOException {
            StringBuilder sql = new StringBuilder("CREATE TABLE ledger (id serial PRIMARY KEY, note text);\n");
            for (String note : notes(String.valueOf((Object) database.get(DatabaseModel.DB_NAME)))) {
                sql.append("INSERT INTO ledger (note) VALUES ('").append(note.replace("'", "''")).append("');\n");
            }
            Files.createDirectories(directory);
            Path dump = directory.resolve(baseName + ".sql" + form.suffix());
            form.writeFile(dump, database.get(DatabaseModel.NAME), ManagedDatabase.DumpBound.ROOM,
                plain -> plain.write(sql.toString().getBytes(StandardCharsets.UTF_8)));
            return dump;
        }

        @Override
        public @NonNull String restoreFromFile(Row database, DumpSource source,
                                               InstanceOperationLock.@NonNull Contention contention)
                throws IOException {
            String sql;
            try (InputStream in = source.open()) {
                sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            for (String statement : sql.split(";\n")) {
                if (!statement.isBlank()) {
                    run(database.get(DatabaseModel.DB_NAME), statement);
                }
            }
            return "";
        }

        @Override
        public void destroyById(int recordId, boolean removeData) throws IOException {
            Row database = Models.get(DatabaseModel.class).findById(recordId);
            if (database == null) {
                return;
            }
            Row owned = DatabaseInstances.owned(recordId);
            if (owned != null) {
                new InstanceService().stop(owned.get(InstanceModel.ID));
                EngineHandles.unplant(recordId, owned.get(InstanceModel.ID));
            }
            String name = database.get(DatabaseModel.DB_NAME);
            SharedPostgres.dropDatabase(name);
            this.made.remove(name);
            // Its attachments go with it, the trashed app's included.
            Models.get(InstanceDatabaseModel.class).find().where(InstanceDatabaseModel.DATABASE_ID.eq(recordId))
                .delete();
            HardDeletes.where(Models.get(DatabaseModel.class), DatabaseModel.ID.eq(recordId));
        }

        /** Drops every database this engine made and kept. */
        void dropAll() {
            this.made.forEach(SharedPostgres::dropDatabase);
            this.made.clear();
        }

        private void run(String database, String statement) throws IOException {
            try (Connection connection = SharedPostgres.address(at(database)).connect(new Properties());
                 Statement sql = connection.createStatement()) {
                sql.execute(statement);
            } catch (SQLException failed) {
                throw new IOException(failed);
            }
        }
    }

    /** @return what the app holds under {@code key}, read as the sandbox keys' own reader does */
    private static String systemHeld(int appId, String key) {
        return ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.SANDBOXES,
            () -> new InstanceVariables().heldValue(appId, key));
    }

    /**
     * @return the archive at {@code artifact} sealed again with its manifest naming one owned folder more than it
     *         holds: its first folder again, as "extra" in "extra.tar"
     */
    @SuppressWarnings("unchecked")
    private static byte[] oneFolderTooMany(Path artifact, Path work) throws IOException {
        EncryptionKeyring keyring = FieldEncryption.requireKeyring();
        BackupArchive.Opened opened = BackupArchive.openVerified(artifact, work, keyring);
        Map<String, Object> manifest = new LinkedHashMap<>((Map<String, Object>) opened.manifest().toMap());
        List<Object> folders = new ArrayList<>((List<?>) manifest.get("folders"));
        Map<Object, Object> extra = new LinkedHashMap<>((Map<?, ?>) folders.getFirst());
        extra.put("name", "extra");
        extra.put("file", "extra.tar");
        folders.add(extra);
        manifest.put("folders", folders);
        Path sealed = work.resolve("too-many.hib");
        try (ZipFile plain = new ZipFile(opened.zip().toFile())) {
            BackupCipher.encryptWriting(BackupArchive.MAGIC, sealed, BackupKeys.of(keyring), out -> {
                try (ZipOutputStream zip = new ZipOutputStream(out)) {
                    for (ZipEntry entry : Collections.list(plain.entries())) {
                        if (!entry.getName().equals(BackupArchive.MANIFEST_ENTRY)) {
                            zip.putNextEntry(new ZipEntry(entry.getName()));
                            try (InputStream in = plain.getInputStream(entry)) {
                                in.transferTo(zip);
                            }
                            zip.closeEntry();
                        }
                    }
                    zip.putNextEntry(new ZipEntry(BackupArchive.MANIFEST_ENTRY));
                    zip.write(Zenit.DRY.stringify(manifest).getBytes(StandardCharsets.UTF_8));
                    zip.closeEntry();
                }
            });
        }
        return Files.readAllBytes(sealed);
    }

    /** Allows the app that many MB of its own folders, one of them as large, as its operator does. */
    private static void allowFolders(int appId, int mb) {
        Row app = Models.get(InstanceModel.class).findById(appId);
        Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(app));
        settings.put(ApplicationKind.FOLDER_ALLOWED_MB.getName(), mb);
        settings.put(ApplicationKind.FOLDER_LARGEST_MB.getName(), mb);
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(appId))
            .assign(InstanceModel.SETTINGS, settings).updateAll();
    }

    /** @return the app's folder of that own name, as it stands now */
    private static Row ownedNamed(int appId, String name) {
        return Models.get(SharedFolderModel.class).findOwnedBy(List.of(appId)).stream()
            .filter(folder -> SharedFolders.ownedName(appId, name).equals(folder.get(SharedFolderModel.NAME)))
            .findFirst().orElseThrow();
    }

    /** Gives the folder another size limit, or none, as an operator's edit stores it. */
    private static void limitFolder(Row folder, Long bytes) {
        Models.get(SharedFolderModel.class).find().where(SharedFolderModel.ID.eq(folder.get(SharedFolderModel.ID)))
            .assign(SharedFolderModel.QUOTA_BYTES, bytes).updateAll();
    }

    /** @return how many backups the app has, whatever came of them */
    private static long backupCount(int appId) {
        return Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.INSTANCE_ID.eq(appId)).count();
    }

    /** Records on the app's release the source fingerprint given, as a build before this one recorded it. */
    private static void recordFingerprint(int appId, int releaseId, String fingerprint) {
        ApplicationReleases.inScopeUnchecked(appId, () -> {
            Row release = Models.get(InstanceModel.class).findById(releaseId);
            Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(release));
            settings.put("source_fingerprint", fingerprint);
            release.set(InstanceModel.SETTINGS, settings);
            InstanceModel.saveConfiguration(release);
        });
    }

    /** @return what lies beside a folder of the fake host: its copies, fetched or way back, by their names */
    private static List<String> beside(Path folder) throws IOException {
        try (Stream<Path> entries = Files.list(folder.getParent())) {
            return entries.map(entry -> entry.getFileName().toString())
                .filter(name -> name.startsWith(folder.getFileName() + "@")).sorted().toList();
        }
    }

    /** @return what a refusal says in English, or the throwable as it prints */
    private static String said(Throwable thrown) {
        return thrown instanceof Violations refused ? MicrocopyText.say(refused.all().getFirst().message())
            : String.valueOf(thrown);
    }

    /** @return the app's call with its sandbox key to Hohenheim's own API */
    private static HttpResponse<String> call(String key, String method, String path, String body) throws IOException {
        try {
            return APP.client().send(HttpRequest.newBuilder(URI.create(APP.baseUrl() + path))
                .timeout(Duration.ofSeconds(60))
                .header("Authorization", "Bearer " + key)
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(interrupted);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> json(HttpResponse<String> answer) {
        return (Map<String, Object>) Zenit.DRY.parseJsonTree(answer.body());
    }

    /** The fake daemon's runtime with a snapshot lane of its own; its link networks are the daemon's. */
    private static class SnapshotRuntime implements InstanceRuntime, VolumeSnapshotSupport, FileStagingSupport,
            LinkNetworkSupport {
        private final InstanceRuntime delegate;
        /** Every file staged, as {@code "<handle> <container path>"}: never its content. */
        final List<String> staged = new CopyOnWriteArrayList<>();
        boolean failCapture;
        SnapshotRuntime(InstanceRuntime delegate) { this.delegate = delegate; }
        public void stageFiles(String handle, List<StagedFile> files, Map<String, String> ownerLabels)
                throws IOException {
            files.forEach(file -> staged.add(handle + " " + file.containerPath()));
            ((FileStagingSupport) delegate).stageFiles(handle, files, ownerLabels);
        }
        public String create(InstanceSpec spec) throws IOException { return delegate.create(spec); }
        public void start(String handle) throws IOException {
            if (failStart) throw new IOException("scripted restart failure");
            delegate.start(handle);
        }
        public void stop(String handle, int grace) throws IOException { delegate.stop(handle, grace); }
        public void destroy(String handle) throws IOException { delegate.destroy(handle); }
        public InstanceStatus status(String handle) { return delegate.status(handle); }
        public ImageIdentity imageIdentity(InstanceSpec spec) { return new ImageIdentity(spec.image(), IMAGE); }
        boolean failStart;
        public List<CapturedVolume> captureVolumes(InstanceSpec spec, Map<String, String> logical,
                                                   Path directory, long max) throws IOException {
            if (status(spec.handle()).running()) throw new IOException("capture attempted while writer runs");
            if (failCapture) throw new IOException("scripted capture failure");
            if (!logical.isEmpty()) throw new IOException("fixture does not model volume bytes");
            return List.of();
        }
        public Long volumeBytes(InstanceSpec spec, Map<String, String> logical) throws IOException {
            if (!logical.isEmpty()) throw new IOException("fixture does not model volume bytes");
            return 0L;
        }
        public void restoreVolumes(InstanceSpec spec, Map<String, String> logical, Map<String, Path> files)
                throws IOException {
            if (status(spec.handle()).running()) throw new IOException("restore attempted after first start");
            if (!logical.isEmpty() || !files.isEmpty()) throw new IOException("fixture does not model volumes");
        }
        public void removeVolumesForRestore(InstanceSpec spec, Map<String, String> logical,
                                             Collection<String> names) throws IOException {
            throw new IOException("fixture never removes volumes");
        }
        public String ensureLinkNetwork(String linkHandle, Map<String, String> ownerLabels, Egress egress)
                throws IOException {
            return ((LinkNetworkSupport) delegate).ensureLinkNetwork(linkHandle, ownerLabels, egress);
        }
        public boolean connectToLinkNetwork(String linkHandle, String containerHandle, List<String> aliases)
                throws IOException {
            return ((LinkNetworkSupport) delegate).connectToLinkNetwork(linkHandle, containerHandle, aliases);
        }
        public void removeLinkNetwork(String linkHandle) throws IOException {
            ((LinkNetworkSupport) delegate).removeLinkNetwork(linkHandle);
        }
    }

    /**
     * A release whose program reads its folders as it starts, as the user it runs as: it ends on a file it may not
     * read and on data of another version than it needs, saying so; its command before each deploy brings the data to
     * that version.
     */
    private static final class ProgramRuntime extends SnapshotRuntime implements PreDeploySupport,
            ConsoleStreamSupport {
        private final Map<String, InstanceSpec> specs = new ConcurrentHashMap<>();
        private final Map<String, String> printed = new ConcurrentHashMap<>();
        /** {@code start} and {@code migrate}, as they were done. */
        final List<String> did = new CopyOnWriteArrayList<>();
        FakeHostVolumes volumes;
        String needs = "1";
        boolean failsToMigrate;
        ProgramRuntime(InstanceRuntime delegate) { super(delegate); }
        List<String> lastTwo() { return List.copyOf(did.subList(did.size() - 2, did.size())); }
        @Override public String create(InstanceSpec spec) throws IOException {
            specs.put(spec.handle(), spec);
            return super.create(spec);
        }
        @Override public void start(String handle) throws IOException {
            super.start(handle);
            did.add("start");
            String died = endsOn(specs.get(handle));
            printed.put(handle, died == null ? "listening\n" : "Exception in thread \"main\" " + died
                + "\n\tat site.Main.main(Main.java:12)\n\t... 3 more\n");
            if (died != null) super.stop(handle, 0);
        }
        /** @return what the program ends on, null when it runs */
        private String endsOn(InstanceSpec spec) throws IOException {
            for (String hostPath : spec.binds().keySet()) {
                Path folder = volumes.directoryOf(HostModel.nameOf(HostModel.localHostId()), hostPath);
                try (Stream<Path> files = Files.walk(folder)) {
                    for (Path file : files.toList()) {
                        FakeHostVolumes.Owned owned = FakeHostVolumes.ownedOf(file);
                        if (owned != null && (owned.mode() & 07) == 0 && owned.uid() != spec.runUser()) {
                            return "java.nio.file.AccessDeniedException: " + folder.relativize(file);
                        }
                    }
                }
            }
            Path version = versionOf(spec);
            if (!Files.exists(version)) write(version, needs, spec.runUser(), spec.runUser(), 0644);
            String at = Files.readString(version);
            return at.equals(needs) ? null : "java.lang.IllegalStateException: the data is at " + at
                + ", this program needs " + needs;
        }
        private Path versionOf(InstanceSpec spec) {
            String data = spec.binds().keySet().stream().filter(path -> path.endsWith("/data")).findFirst()
                .orElseThrow();
            return volumes.directoryOf(HostModel.nameOf(HostModel.localHostId()), data).resolve("version");
        }
        @Override public Outcome runPreDeploy(InstanceSpec spec, List<String> argv, Map<String, String> env,
                                              long timeoutMs, int tailLines, BeforeStart before) throws IOException {
            if (status(spec.handle()).running()) throw new IOException("the command ran beside the running app");
            did.add("migrate");
            if (failsToMigrate) return new Outcome(false, 1, "migration 2 failed: disk full\n");
            Files.writeString(versionOf(spec), needs);
            return new Outcome(false, 0, "migrated\n");
        }
        @Override public void endPreDeploy(InstanceSpec spec) { }
        @Override public Console openConsole(String handle) throws IOException {
            throw new IOException("no console is asked of this program");
        }
        @Override public String consoleTail(String handle, int lines) { return printed.getOrDefault(handle, ""); }
        @Override public Integer exitCode(String handle) {
            return consoleTail(handle, 1).startsWith("listening") ? null : 1;
        }
    }

    private static final class SnapshotKind extends ForwardingKindHandler {
        private final SnapshotRuntime runtime;
        SnapshotKind(SnapshotRuntime runtime) {
            super(new ReleaseKind());
            this.runtime = runtime;
        }
        @Override public InstanceRuntime runtimeFor(String server) { return runtime; }
    }

    private static final class ImageTransport implements DockerTransport, DockerStreamTransport {
        private final FakeDockerDaemon daemon;
        boolean hasImage = true;
        byte[] loaded;
        ImageTransport(FakeDockerDaemon daemon) { this.daemon = daemon; }
        public byte[] roundTrip(byte[] request, long timeout) throws IOException {
            String text = new String(request, StandardCharsets.ISO_8859_1);
            if (text.startsWith("POST /images/load?")) {
                loaded = java.util.Arrays.copyOfRange(request, text.indexOf("\r\n\r\n") + 4, request.length);
                if (!java.util.Arrays.equals(loaded, IMAGE_BYTES)) throw new IOException("wrong imported image bytes");
                hasImage = true;
                return response(200, "{}");
            }
            if (text.startsWith("GET /images/" + IMAGE + "/json")) {
                return hasImage ? response(200, "{\"Id\":\"" + IMAGE + "\"}")
                    : response(404, "{\"message\":\"image lost\"}");
            }
            return daemon.roundTrip(request, timeout);
        }
        public byte[] roundTrip(byte[] request, long timeout, long maximum) throws IOException {
            byte[] response = roundTrip(request, timeout);
            if (response.length > maximum) throw new IOException("fixture response exceeds cap");
            return response;
        }
        public DockerStreamConnection openStream(byte[] request, long timeout) throws IOException {
            String text = new String(request, StandardCharsets.ISO_8859_1);
            if (text.startsWith("POST /images/load?")) {
                // The load lane STREAMS its tar as a chunked body (it used to be buffered
                // into one roundTrip): the answer is only available once the body ends.
                return new LoadConnection();
            }
            if (!text.startsWith("GET /images/") || !text.contains("/get HTTP/")) {
                return daemon.openStream(request, timeout);
            }
            if (!hasImage) {
                throw new IOException("no exportable image");
            }
            ByteArrayInputStream bytes = new ByteArrayInputStream(response(200,
                new String(IMAGE_BYTES, StandardCharsets.UTF_8)));
            return new DockerStreamConnection() {
                private boolean closed;
                public int read(byte[] buffer, int offset, int length) { return bytes.read(buffer, offset, length); }
                public void write(byte[] data) throws IOException { throw new IOException("read-only export"); }
                public void close() { closed = true; }
                public boolean isReleased() { return closed; }
                public String diagnostics() { return ""; }
            };
        }
        /** Collects a chunked image-load body, verifies it, then answers like the daemon. */
        private final class LoadConnection implements DockerStreamConnection {
            private final java.io.ByteArrayOutputStream written = new java.io.ByteArrayOutputStream();
            private ByteArrayInputStream answer;
            private boolean closed;

            public synchronized int read(byte[] buffer, int offset, int length) throws IOException {
                while (answer == null && !closed) {
                    try {
                        wait();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted");
                    }
                }
                if (answer == null) {
                    throw new IOException("closed before the load body ended");
                }
                return answer.read(buffer, offset, length);
            }

            public synchronized void write(byte[] data) throws IOException {
                written.writeBytes(data);
                byte[] body = dechunked(written.toByteArray());
                if (body == null) {
                    return;
                }
                loaded = body;
                if (!java.util.Arrays.equals(loaded, IMAGE_BYTES)) {
                    closed = true;
                    notifyAll();
                    throw new IOException("wrong imported image bytes");
                }
                hasImage = true;
                answer = new ByteArrayInputStream(response(200, "{}"));
                notifyAll();
            }

            public synchronized void close() {
                closed = true;
                notifyAll();
            }

            public synchronized boolean isReleased() { return closed; }
            public String diagnostics() { return ""; }
        }

        /** The body of a COMPLETE chunked stream, or null while the zero chunk is missing. */
        private static byte[] dechunked(byte[] raw) {
            java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
            int position = 0;
            while (true) {
                int lineEnd = indexOfCrlf(raw, position);
                if (lineEnd < 0) {
                    return null;
                }
                int size = Integer.parseInt(new String(raw, position, lineEnd - position,
                    StandardCharsets.ISO_8859_1).trim(), 16);
                int start = lineEnd + 2;
                if (size == 0) {
                    return raw.length >= start + 2 ? body.toByteArray() : null;
                }
                if (raw.length < start + size + 2) {
                    return null;
                }
                body.write(raw, start, size);
                position = start + size + 2;
            }
        }

        private static int indexOfCrlf(byte[] raw, int from) {
            for (int i = from; i + 1 < raw.length; i++) {
                if (raw[i] == '\r' && raw[i + 1] == '\n') {
                    return i;
                }
            }
            return -1;
        }

        private static byte[] response(int status, String body) {
            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            byte[] header = ("HTTP/1.1 " + status + " OK\r\nContent-Length: " + payload.length
                + "\r\nContent-Type: application/json\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1);
            byte[] result = java.util.Arrays.copyOf(header, header.length + payload.length);
            System.arraycopy(payload, 0, result, header.length, payload.length);
            return result;
        }
    }
}
