package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.backup.borg.BorgHelper;
import be.elevenways.hohenheim.server.backup.borg.BorgKeys;
import be.elevenways.hohenheim.server.backup.borg.BorgRestores;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.RestoreCapacity;
import be.elevenways.hohenheim.server.instance.UnfinishedDestroys;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.GuestSwap;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.docker.ContainerFolderRemoval;
import be.elevenways.hohenheim.test.instance.FakeIncusSocket;
import be.elevenways.hohenheim.test.instance.FakeIncusTransport;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.hohenheim.test.instance.FakeNativeDaemons;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Retry;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.McpCalls;
import java.net.URI;
import java.time.Instant;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.millisSince;

/**
 * A backup in a Borg repository restored (design BG0 module 3), against the real {@code borg serve} of
 * BorgRepositoryJourneyTest's server, every fetch a real helper of Hohenheim's Borg image: an older backup as a new
 * app, its files as its archive lists them; in place with the fetch killed half way and the app found as it was, then
 * one folder alone beside the app's scheduled backup, and all of them; hostile manifests refused before anything is
 * made, an archive Borg warns of while it fetches refused in Borg's lines, foreign owners and set-id bits put back as
 * a file storage puts them back; and a world that knows only the repository's address and passphrase finding every
 * backup and restoring it.
 *
 * AIDEV-NOTE: the folders here lie on FakeHostVolumes' real paths, whose copies are Java file copies (no owners,
 * links followed): owners, modes, times, links and sparse files are compared between Borg's own list of the archive
 * and the folder a restore wrote, never through such a copy. A real filesystem's copies are BorgRestoreLiveTest's.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@Tag("slow") // live lane: needs the Docker socket and internet for the image build; runs via `zenit-dev test --all`
class BorgRestoreJourneyTest extends HohenheimHttpTestBase {

    private static final String SERVER = be.elevenways.hohenheim.model.HostModel.LOCAL_HOST_NAME;

    private static final Duration WAIT = Duration.ofMinutes(3);

    /**
     * What the app's kept folder holds before its first backup: owners, modes, times, links and a sparse file; every
     * mode readable by others, as the fake host's copies are read by this process.
     */
    private static final String RICH = "cd /data && printf one > notes.txt && chown 1234:5678 notes.txt"
        + " && chmod 0604 notes.txt && touch -d '2020-01-02 03:04:05' notes.txt && mkdir -p sub && printf deep"
        + " > sub/deep.txt && chmod 0705 sub && ln notes.txt hard.txt && ln -s notes.txt soft.txt"
        + " && dd if=/dev/zero of=sparse.bin bs=1 count=0 seek=8388608 2>/dev/null && printf end >> sparse.bin";

    @AfterAll
    static void stopTheServer() throws IOException {
        BorgRepositoryJourneyTest.stopTheServer();
    }

    /**
     * An older backup as a new app: its folders as the archive lists them (owners by number, modes, times, links, a
     * sparse file's size), the folder not kept made empty, the app it came from untouched.
     */
    @Test
    void anOlderBackupComesBackAsANewAppWithItsFilesAsTheyWere() throws Exception {
        BorgRepositoryJourneyTest.Attached world = BorgRepositoryJourneyTest.attach(baseUrl(), "restore");
        InstanceBackups backups = new InstanceBackups();
        try {
            int app = world.app();
            inApp(app, RICH);
            // 1. Two backups, the folder changed between them.
            int first = backups.backupNow(app);
            inApp(app, "printf two > /data/notes.txt && rm /data/sub/deep.txt");
            backups.backupNow(app);
            String archive = remoteKey(first);
            String listed = archiveListing(world, archive);
            System.out.println("BG3 STEP 1: " + archive + "\n" + listed);

            // 2. The older one as a new app: every entry as Borg lists it, the bytes of the first backup.
            long started = System.nanoTime();
            InstanceBackups.Restored restored = backups.restoreToNew(first, "bg3-new-" + world.tag(), null);
            world.apps().add(restored.instanceId());
            System.out.println("BG3 STEP 2: new app in " + (System.nanoTime() - started) / 1_000_000 + " ms");
            assertThat(folderListing(restored.instanceId(), "data")).as("step 2: THE ASSERTION, as the archive lists it")
                .isEqualTo(listed);
            assertThat(inApp(restored.instanceId(), "cat /data/notes.txt && cat /data/sub/deep.txt"))
                .as("step 2: the older bytes").isEqualTo("onedeep");
            assertThat(inApp(restored.instanceId(), "ls -A /cache")).as("step 2: not kept, made empty").isEmpty();
            assertThat(inApp(app, "cat /data/notes.txt")).as("step 2: the source untouched").isEqualTo("two");
        } finally {
            BorgRepositoryJourneyTest.detach(world);
        }
    }

    /**
     * A system container held whole comes back as a NEW guest (design BG8 2e, wave 2a): made empty, filled by a real
     * helper from its archive and started, its files as they were held; a new guest whose ID mapping differs is
     * refused in words and never started; a hostile guest section is refused with nothing made. In place (wave 2b): a
     * stand-in filled beside the running guest swapped in, the guest running under its own handle; a stand-in the
     * guard refuses leaves the guest as it was and running and no stand-in; one a killed run left is found by its note
     * and taken back by the boot's settle.
     */
    @Test
    void aGuestComesBackAsANewGuestAndInPlace() throws Exception {
        BorgRepositoryJourneyTest.Attached world = BorgRepositoryJourneyTest.attach(baseUrl(), "guestnew");
        String guestName = "bg8-guest-" + world.tag();
        int guest = BorgRepositoryJourneyTest.guestApp(guestName, world.storageId());
        int incus = Objects.requireNonNull(Models.get(InstanceModel.class).findById(guest)).get(InstanceModel.HOST_ID);
        String incusName = HostModel.nameOf(incus);
        Map<String, FakeNativeDaemons.FakeWorkload> daemon = FakeNativeDaemons.daemonOf(incus);
        AccessContext operator = TenantConduits.operator();
        InstanceBackups backups = new InstanceBackups();
        List<Integer> made = new ArrayList<>();
        long began = System.nanoTime();
        // The new guest's room is judged on its pool before anything is made: its server's Incus answers what is free.
        FakeIncusSocket pools = FakeIncusSocket.start();
        Row incusRow = Objects.requireNonNull(Models.get(HostModel.class).findById(incus));
        incusRow.set(HostModel.MODE, HostModel.MODE_LOCAL);
        incusRow.set(HostModel.INCUS_URL, pools.url());
        Models.get(HostModel.class).save(incusRow);
        try {
            int backup = backups.backupNow(guest);

            // 1. Restored as a new guest on its server: made empty, filled whole by the helper, started.
            long restoring = System.nanoTime();
            InstanceBackups.Restored restored = backups.restoreToNew(backup, guestName + "-new", incus);
            made.add(restored.instanceId());
            System.out.println("BG8 STEP 1: new guest in " + (System.nanoTime() - restoring) / 1_000_000 + " ms");
            String handle = FakeNativeDaemons.handleOf(restored.instanceId());
            Path folder = FakeNativeDaemons.GUEST_FOLDERS.resolve(incusName).resolve(handle);
            Row landed = Objects.requireNonNull(Models.get(InstanceModel.class).find().noCache()
                .where(InstanceModel.ID.eq(restored.instanceId())).first());
            assertThat(List.of(String.valueOf((Object) landed.get(InstanceModel.STATUS)), daemon.get(handle).running,
                    Files.readString(folder.resolve("rootfs/hostname")), Files.readString(folder.resolve("backup.yaml")),
                    restored.notRestored()))
                .as("step 1: THE ASSERTION, running, its files as held, the daemon's own file kept, nothing left out")
                .containsExactly(InstanceModel.STATUS_RUNNING, true, guestName, "name: " + handle + "\n", List.of());

            // 2. A new guest the daemon would start under another ID mapping: refused in words, nothing kept.
            String shifted = "[{\"Isuid\":true,\"Isgid\":true,\"Hostid\":1000000,\"Nsid\":0,\"Maprange\":65536}]";
            FakeNativeDaemons.EMPTY_IDMAP.set(shifted);
            int workloads = daemon.size();
            Throwable idmap = catchThrowable(() -> backups.restoreToNew(backup, guestName + "-idmap", incus));
            assertThat(List.of(operator.text(StoredRefusalWords.wordsOf((Violations) idmap)), daemon.size(),
                    String.valueOf(Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq(guestName
                        + "-idmap")).first())))
                .as("step 2: THE ASSERTION, refused in words, no guest and no record left")
                .containsExactly(guestName + "-idmap was not filled and not started: the new guest would start under"
                    + " the ID mapping " + shifted + ", its backup was taken under [], and its files' owners would be"
                    + " shifted a second time at its first start.", workloads, "null");

            // 3. A hostile guest section, in an archive of Hohenheim's name form no row made: refused, nothing made.
            String archive = remoteKey(backup);
            Map<String, Object> manifest = new LinkedHashMap<>(RawValues.map(new Dry().parse(
                BorgRepositoryJourneyTest.borg(world.path(), world.passphrase(), "extract", "--stdout",
                    BorgHelper.ARCHIVE_PREFIX + archive, BackupManifest.BORG_MANIFEST_PATH).output())));
            Map<String, Object> hostileGuest = new LinkedHashMap<>(RawValues.map(manifest.get("guest")));
            hostileGuest.put("pool", "../../etc");
            manifest.put("guest", hostileGuest);
            String hostile = "hohenheim-" + ControllerIdentity.token() + "-AP991001-20261201T000000Z-991001";
            plant(BorgRepositoryJourneyTest.server(), world, hostile, new Dry().toJson(manifest));
            BorgBackups.read(Objects.requireNonNull(BorgRepositoryJourneyTest.named(world.name())));
            Throwable refused = catchThrowable(() -> backups.restoreToNew(row(hostile).get(InstanceBackupModel.ID),
                guestName + "-hostile", incus));
            assertThat(List.of(refused instanceof Violations told ? told.all().getFirst().message().key()
                    : String.valueOf(refused), daemon.size(), String.valueOf(Models.get(InstanceModel.class).find()
                    .where(InstanceModel.NAME.eq(guestName + "-hostile")).first())))
                .as("step 3: THE ASSERTION, refused, nothing made")
                .containsExactly("borg_restore_manifest_refused", workloads, "null");

            // 4a. In place, the guest running and changed, its pool with room for ONE restore's worth before anything
            //     (the stand-in; a container's refresh writes only what differs, so it is judged once that stands):
            //     once the stand-in is filled, one byte short of the room for what the refresh writes (headroom
            //     included), measured as the files of the stand-in that differ from the guest's (its hostname):
            //     refused after the fill and before the stop,
            //     in the room words naming that figure, the guest untouched and running, never stopped and started
            //     again, the stand-in taken back, nothing recorded, nothing swapped.
            String guestHandle = FakeNativeDaemons.handleOf(guest);
            String standIn = guestHandle + NativeSnapshotSupport.STAND_IN_SUFFIX;
            Path standInFolder = FakeNativeDaemons.GUEST_FOLDERS.resolve(incusName).resolve(standIn);
            FakeNativeDaemons.FakeWorkload live = daemon.get(guestHandle);
            live.running = true;
            live.storagePool = "default-pool";
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(guest))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING).updateAll();
            live.data.put("hostname", "changed");
            BorgRestores.Opened opened = BorgRestores.open(Objects.requireNonNull(
                Models.get(InstanceBackupModel.class).findById(backup)));
            long once = RestoreCapacity.withHeadroom(opened.restoreBytes());
            long differs = RestoreCapacity.withHeadroom(guestName.length());
            pools.daemon.poolUsedBytes = pools.daemon.poolTotalBytes - once;
            FakeNativeDaemons.AFTER_EMPTY.set(() -> pools.daemon.poolUsedBytes = pools.daemon.poolTotalBytes
                - (differs - 1));
            FakeNativeDaemons.SWAPS.clear();
            int startsBeforeShort = FakeNativeDaemons.STARTS.size();
            Throwable refreshShort = catchThrowable(() -> backups.restoreInPlace(backup, () -> { }));
            assertThat(List.of(operator.text(StoredRefusalWords.wordsOf((Violations) refreshShort)).contains(
                    operator.text(HohenheimMicrocopy.VIOLATIONS.of("restore_capacity")
                        .withArg("server", HostModel.labelOf(incus)).withArg("needed", differs)
                        .withArg("available", differs - 1))), differs < once, live.data, live.running,
                    FakeNativeDaemons.STARTS.size() - startsBeforeShort, guestStatus(guest),
                    daemon.containsKey(standIn),
                    Files.exists(standInFolder), String.valueOf(restoreRecorded(guest)),
                    List.copyOf(FakeNativeDaemons.SWAPS)))
                .as("step 4a: THE ASSERTION, the measured refresh one byte short: refused after the fill, untouched")
                .containsExactly(true, true, Map.of("hostname", "changed"), true, 0, InstanceModel.STATUS_RUNNING,
                    false, false, "null", List.of());

            // 4. The same pool, exactly what the refresh writes free once the stand-in stands: the stand-in filled
            //    beside the guest and swapped in, the guest running under its own handle holding the files as held, no
            //    stand-in left, the run saying what the swap does not put back.
            pools.daemon.poolUsedBytes = pools.daemon.poolTotalBytes - once;
            FakeNativeDaemons.AFTER_EMPTY.set(() -> pools.daemon.poolUsedBytes = pools.daemon.poolTotalBytes - differs);
            FakeNativeDaemons.SWAPS.clear();
            long swapping = System.nanoTime();
            InstanceBackups.InPlace inPlace = backups.restoreInPlace(backup, () -> { });
            System.out.println("BG8 STEP 4: in place in " + (System.nanoTime() - swapping) / 1_000_000 + " ms");
            assertThat(List.of(daemon.get(guestHandle) == live, live.data, live.running, guestStatus(guest),
                    daemon.containsKey(standIn), Files.exists(standInFolder), inPlace.notRestored()))
                .as("step 4: THE ASSERTION, the same guest running, its files as held, no stand-in, the lines")
                .containsExactly(true, Map.of("hostname", guestName), true, InstanceModel.STATUS_RUNNING, false,
                    false, List.of(InstanceBackups.REFRESH_UNCOMPARED, "the guest's own snapshots were kept as they"
                        + " were: each holds it as it stood before this restore, none comes from the backup"));
            assertThat(List.copyOf(FakeNativeDaemons.SWAPS)).as("step 4: swapped by Incus's refresh")
                .containsExactly("refresh " + guestHandle);
            pools.daemon.poolUsedBytes = 0;

            // 5. Cut off before the swap: a stand-in the daemon would start under another ID mapping is refused in
            //    words, the guest as it was and running, the stand-in taken back, no restore left recorded.
            live.data.put("hostname", "changed again");
            FakeNativeDaemons.EMPTY_IDMAP.set(shifted);
            Throwable guarded = catchThrowable(() -> backups.restoreInPlace(backup, () -> { }));
            assertThat(List.of(operator.text(StoredRefusalWords.wordsOf((Violations) guarded)), live.data,
                    live.running, guestStatus(guest), daemon.containsKey(standIn), Files.exists(standInFolder),
                    String.valueOf(restoreRecorded(guest))))
                .as("step 5: THE ASSERTION, refused in words, untouched and running, no stand-in, nothing recorded")
                .containsExactly("Restore of " + guestName + " failed, so its data is as it was before the restore and"
                    + " it runs again if it ran: " + guestName + " was left as it is: it would start under the ID"
                    + " mapping " + shifted + ", its backup was taken under [], and its files' owners would be shifted"
                    + " a second time at its next start.", Map.of("hostname", "changed again"), true,
                    InstanceModel.STATUS_RUNNING, false, false, "null");

            // 6. A run killed once its stand-in was made (a process death, nothing of it caught): the stand-in is
            //    found by its note and taken back by the boot's settle, the guest as it was and running.
            FakeNativeDaemons.AFTER_EMPTY.set(() -> {
                throw new AssertionError("the process died here");
            });
            Throwable died = catchThrowable(() -> backups.restoreInPlace(backup, () -> { }));
            boolean leftBehind = daemon.containsKey(standIn) && restoreRecorded(guest) != null;
            BorgRestoreLiveTest.settledAsABootDoes(guest);
            assertThat(List.of(String.valueOf(died).contains("the process died here"), leftBehind,
                    daemon.containsKey(standIn), Files.exists(standInFolder), String.valueOf(restoreRecorded(guest)),
                    live.data, live.running))
                .as("step 6: THE ASSERTION, left by the death, taken back by the settle, the guest as it was")
                .containsExactly(true, true, false, false, "null", Map.of("hostname", "changed again"), true);

            // 7. The refresh not measured (a helper older than 71, a pool that is not btrfs): counted as the whole
            //    restore written once more, the bound a refresh never exceeds. One byte short of that once the
            //    stand-in stands: refused before the stop in the room words naming it, untouched and running, the
            //    stand-in taken back; with exactly that free: refreshed in, the run saying the swap was counted whole.
            FakeNativeDaemons.REFRESH_UNMEASURED.set(true);
            FakeNativeDaemons.AFTER_EMPTY.set(() -> pools.daemon.poolUsedBytes = pools.daemon.poolTotalBytes
                - (once - 1));
            int startsBeforeWhole = FakeNativeDaemons.STARTS.size();
            Throwable wholeShort = catchThrowable(() -> backups.restoreInPlace(backup, () -> { }));
            assertThat(List.of(operator.text(StoredRefusalWords.wordsOf((Violations) wholeShort)).contains(
                    operator.text(HohenheimMicrocopy.VIOLATIONS.of("restore_capacity")
                        .withArg("server", HostModel.labelOf(incus)).withArg("needed", once)
                        .withArg("available", once - 1))), live.data, live.running,
                    FakeNativeDaemons.STARTS.size() - startsBeforeWhole, daemon.containsKey(standIn),
                    Files.exists(standInFolder), String.valueOf(restoreRecorded(guest))))
                .as("step 7: THE ASSERTION, not measured: counted whole, one byte short refused before the stop")
                .containsExactly(true, Map.of("hostname", "changed again"), true, 0, false, false, "null");
            pools.daemon.poolUsedBytes = pools.daemon.poolTotalBytes - once;
            FakeNativeDaemons.AFTER_EMPTY.set(() -> pools.daemon.poolUsedBytes = pools.daemon.poolTotalBytes - once);
            InstanceBackups.InPlace counted = backups.restoreInPlace(backup, () -> { });
            assertThat(List.of(live.data, live.running, guestStatus(guest), daemon.containsKey(standIn),
                    counted.notRestored()))
                .as("step 7: THE ASSERTION, with the whole restore's room: refreshed in, the run saying so")
                .containsExactly(Map.of("hostname", guestName), true, InstanceModel.STATUS_RUNNING, false, List.of(
                    "the room its swap writes could not be measured, so it was counted as the whole restore written"
                        + " once more", InstanceBackups.REFRESH_UNCOMPARED, "the guest's own snapshots were kept as"
                        + " they were: each holds it as it stood before this restore, none comes from the backup"));

            System.out.println("BG8 COST aGuestComesBackAsANewGuestAndInPlace: "
                + (System.nanoTime() - began) / 1_000_000 + " ms");
        } finally {
            FakeNativeDaemons.EMPTY_MACHINE_BYTES.set(0);
            FakeNativeDaemons.REFRESH_UNMEASURED.set(false);
            FakeNativeDaemons.AFTER_EMPTY.set(null);
            try {
                if (!made.isEmpty()) {
                    Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.INSTANCE_ID.in(made))
                        .delete();
                    Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(made)).delete();
                }
                BorgRepositoryJourneyTest.removeGuest(guest);
                ContainerFolderRemoval.remove(FakeNativeDaemons.GUEST_FOLDERS.resolve(incusName));
                pools.close();
            } finally {
                BorgRepositoryJourneyTest.detach(world);
            }
        }
    }

    /**
     * A system container restored in place on a btrfs pool whose helper offers it swaps its subvolume (helper 72): the
     * backup's every file comes back, one the refresh's size and time check would skip included, with the room of one
     * restore; a failure before the exchange leaves it untouched and one after puts it back, the old subvolume
     * dropped each time. Hohenheim dying before or after the exchange is put back at boot, what lies aside dropped by
     * its journal's line; one cut off once the guest was handed back, its journal unreadable, keeps the old subvolume
     * as what the restore left, named in the guest's read, removed by the tool's removal of old volumes.
     */
    @Test
    void aContainerInPlaceSwapsItsSubvolume() throws Exception {
        BorgRepositoryJourneyTest.Attached world = BorgRepositoryJourneyTest.attach(baseUrl(), "guestsub");
        String guestName = "bg8-sub-" + world.tag();
        int guest = BorgRepositoryJourneyTest.guestApp(guestName, world.storageId());
        int incus = Objects.requireNonNull(Models.get(InstanceModel.class).findById(guest)).get(InstanceModel.HOST_ID);
        String incusName = HostModel.nameOf(incus);
        Map<String, FakeNativeDaemons.FakeWorkload> daemon = FakeNativeDaemons.daemonOf(incus);
        InstanceBackups backups = new InstanceBackups();
        long began = System.nanoTime();
        FakeIncusSocket pools = FakeIncusSocket.start();
        Row incusRow = Objects.requireNonNull(Models.get(HostModel.class).findById(incus));
        incusRow.set(HostModel.MODE, HostModel.MODE_LOCAL);
        incusRow.set(HostModel.INCUS_URL, pools.url());
        Models.get(HostModel.class).save(incusRow);
        String guestHandle = FakeNativeDaemons.handleOf(guest);
        String standIn = guestHandle + NativeSnapshotSupport.STAND_IN_SUFFIX;
        String kept = "the guest's own snapshots were kept as they were: each holds it as it stood before this"
            + " restore, none comes from the backup";
        try {
            int backup = backups.backupNow(guest);
            FakeNativeDaemons.FakeWorkload live = daemon.get(guestHandle);
            live.running = true;
            live.storagePool = "default-pool";
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(guest))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING).updateAll();
            List<String> snapshots = List.copyOf(live.snapshots);
            BorgRestores.Opened opened = BorgRestores.open(Objects.requireNonNull(
                Models.get(InstanceBackupModel.class).findById(backup)));
            long once = RestoreCapacity.withHeadroom(opened.restoreBytes());
            FakeNativeDaemons.SUBVOLUME_SWAP.set(true);
            // The guest's hostname differs from the backup's where Incus's quick check finds it alike (its size and
            // time equal): a refresh would keep it, so only a swap that brings every file in passes this row.
            FakeNativeDaemons.QUICK_CHECK_ALIKE.add("hostname");

            // 1. Room for ONE restore and nothing beside once the stand-in stands (a refresh's room would be refused):
            //    swapped by its subvolume, the old one dropped once the guest runs, the backup's hostname back, the
            //    same guest running with its own snapshots, no stand-in, nothing recorded, no refresh.
            live.data.put("hostname", "changed");
            pools.daemon.poolUsedBytes = pools.daemon.poolTotalBytes - once;
            FakeNativeDaemons.AFTER_EMPTY.set(() -> pools.daemon.poolUsedBytes = pools.daemon.poolTotalBytes);
            FakeNativeDaemons.SWAPS.clear();
            long swapping = System.nanoTime();
            InstanceBackups.InPlace inPlace = backups.restoreInPlace(backup, () -> { });
            System.out.println("BG8 SUBVOLUME STEP 1: in place in " + (System.nanoTime() - swapping) / 1_000_000
                + " ms");
            assertThat(List.of(daemon.get(guestHandle) == live, live.data, live.running, guestStatus(guest),
                    List.copyOf(live.snapshots), daemon.containsKey(standIn), String.valueOf(restoreRecorded(guest)),
                    List.copyOf(FakeNativeDaemons.SWAPS), List.copyOf(FakeNativeDaemons.ASIDE), inPlace.notRestored()))
                .as("step 1: THE ASSERTION, the backup's every file by the subvolume, one restore's room, dropped")
                .containsExactly(true, Map.of("hostname", guestName), true, InstanceModel.STATUS_RUNNING, snapshots,
                    false, "null", List.of("subvolume " + guestHandle, "drop " + guestHandle), List.of(),
                    List.of(kept));
            pools.daemon.poolUsedBytes = 0;
            FakeNativeDaemons.AFTER_EMPTY.set(null);

            // 2. The exchange fails (helper exit 5): undone in words, the guest as it was and running, nothing aside;
            //    put back by its helper's back, which finds it holding its own subvolume, never by Incus's restore.
            live.data.put("hostname", "changed again");
            FakeNativeDaemons.SWAPS.clear();
            FakeNativeDaemons.FAIL_SUBVOLUME.set("before");
            Throwable before = catchThrowable(() -> backups.restoreInPlace(backup, () -> { }));
            assertThat(List.of(before instanceof Violations told ? told.all().getFirst().message().key()
                    : String.valueOf(before), live.data, live.running, guestStatus(guest), daemon.containsKey(standIn),
                    String.valueOf(restoreRecorded(guest)), List.copyOf(FakeNativeDaemons.SWAPS),
                    List.copyOf(FakeNativeDaemons.ASIDE)))
                .as("step 2: THE ASSERTION, refused before the exchange, untouched and running, nothing aside")
                .containsExactly("instance_restore_undone", Map.of("hostname", "changed again"), true,
                    InstanceModel.STATUS_RUNNING, false, "null", List.of("back " + guestHandle), List.of());

            // 3. A failure once the exchange was made: put back by exchanging the old subvolume back (never Incus's
            //    restore of the way back), running again, what lay aside dropped, the guest's snapshots its own.
            FakeNativeDaemons.SWAPS.clear();
            FakeNativeDaemons.FAIL_SUBVOLUME.set("after");
            Throwable after = catchThrowable(() -> backups.restoreInPlace(backup, () -> { }));
            assertThat(List.of(after instanceof Violations told ? told.all().getFirst().message().key()
                    : String.valueOf(after), live.data, live.running, guestStatus(guest), List.copyOf(live.snapshots),
                    daemon.containsKey(standIn), String.valueOf(restoreRecorded(guest)),
                    List.copyOf(FakeNativeDaemons.SWAPS), List.copyOf(FakeNativeDaemons.ASIDE)))
                .as("step 3: THE ASSERTION, failed after the exchange: put back whole, the old subvolume dropped")
                .containsExactly("instance_restore_undone", Map.of("hostname", "changed again"), true,
                    InstanceModel.STATUS_RUNNING, snapshots, false, "null",
                    List.of("subvolume " + guestHandle, "back " + guestHandle, "drop " + guestHandle), List.of());

            // 4. Hohenheim dies in the middle, planted as a dead process leaves it (no finally runs): its journal noted
            //    what the swap leaves aside before the exchange. (a) Before the exchange, the part beside it holding
            //    the stand-in's snapshot; (b) after it, the start never confirmed. At boot each is put back on its old
            //    subvolume and running again, what lay aside dropped, the guest's snapshots its own, nothing recorded.
            InstanceService service = new InstanceService();
            InstanceService.Resolved resolved = service.resolve(guest);
            NativeSnapshotSupport support = (NativeSnapshotSupport) resolved.runtime();
            for (String cut : List.of("before", "after")) {
                live.data.put("hostname", "own " + cut);
                String wayBack = "hib-restore-bg8sub-" + cut;
                live.running = false;
                support.keepWayBack(resolved.spec(), wayBack);
                if ("after".equals(cut)) {
                    live.data.put("hostname", guestName);
                }
                FakeNativeDaemons.ASIDE.add(guestHandle);
                FakeNativeDaemons.SWAPS.clear();
                leftRestoring(guest, InstanceModel.STATUS_RESTORING, wayBack, backup, "swap_aside " + guestHandle);
                InstanceService.recoverInterrupted();
                assertThat(List.of(live.data, live.running, guestStatus(guest), List.copyOf(live.snapshots),
                        String.valueOf(restoreRecorded(guest)), List.copyOf(FakeNativeDaemons.SWAPS),
                        List.copyOf(FakeNativeDaemons.ASIDE)))
                    .as("step 4 (%s the exchange): THE ASSERTION, put back running, what lay aside dropped", cut)
                    .containsExactly(Map.of("hostname", "own " + cut), true, InstanceModel.STATUS_RUNNING, snapshots,
                        "null", List.of("back " + guestHandle, "drop " + guestHandle), List.of());
            }

            // 4c. Cut off once the guest was handed back, its journal unreadable (a line no reader knows): whether its
            //     restore stands is not established, so the old subvolume aside is neither dropped nor forgotten: the
            //     guest runs again, the subvolume is kept as what the restore left and its read names it, its outcome
            //     unknown; the tool's removal of old volumes then drops it and the read is quiet.
            live.data.put("hostname", guestName);
            live.running = false;
            support.keepWayBack(resolved.spec(), "hib-restore-bg8sub-unread");
            FakeNativeDaemons.ASIDE.add(guestHandle);
            FakeNativeDaemons.SWAPS.clear();
            leftRestoring(guest, InstanceModel.STATUS_STOPPED, "hib-restore-bg8sub-unread", backup, "swap_aside "
                + guestHandle + "\ngarbled by a cut-off write");
            InstanceService.recoverInterrupted();
            McpHttpSession admin = McpCalls.presetSession(Objects.requireNonNull(McpHostServers.routed(
                    HohenheimMcpModule.SERVER_NAME)),
                URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME),
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            String code = RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(guest));
            String read = admin.call("read", Map.of("codes", List.of(code))).text();
            System.out.println("BG8 SUBVOLUME STEP 4c: " + read);
            assertThat(List.of(live.running, List.copyOf(FakeNativeDaemons.SWAPS),
                    List.copyOf(FakeNativeDaemons.ASIDE), String.valueOf(restoreRecorded(guest)), restoreJournal(guest),
                    read.contains("whose outcome could not be established"),
                    read.contains(guestHandle + GuestSwap.PART)))
                .as("step 4c: THE ASSERTION, running, the old subvolume kept and named, its outcome unknown")
                .containsExactly(true, List.of(), List.of(guestHandle), "null", "left_kept swap_aside " + guestHandle,
                    true, true);
            McpHttpSession.Answer dropped = admin.call("delete", Map.of("code", code, "old_volumes", true));
            assertThat(List.of(dropped.error(), List.copyOf(FakeNativeDaemons.SWAPS),
                    List.copyOf(FakeNativeDaemons.ASIDE), restoreJournal(guest), admin.call("read",
                        Map.of("codes", List.of(code))).text().contains(guestHandle + GuestSwap.PART)))
                .as("step 4c: THE ASSERTION, removed by the tool: " + dropped.text())
                .containsExactly(false, List.of("drop " + guestHandle), List.of(), "null", false);

            // 5. The swap's prelude fails once the stand-in stands filled (the way back refused): undone in words, the
            //    guest untouched and running, the stand-in taken back, nothing recorded or left, no swap.
            live.data.put("hostname", "own prelude");
            FakeNativeDaemons.SWAPS.clear();
            FakeNativeDaemons.REFUSE_RESTORE_WAY_BACK.set(new IllegalStateException("the way back was refused"));
            Throwable prelude = catchThrowable(() -> backups.restoreInPlace(backup, () -> { }));
            assertThat(List.of(prelude instanceof Violations told ? told.all().getFirst().message().key()
                    : String.valueOf(prelude), live.data, live.running, guestStatus(guest), daemon.containsKey(standIn),
                    String.valueOf(restoreRecorded(guest)), restoreJournal(guest),
                    List.copyOf(FakeNativeDaemons.SWAPS)))
                .as("step 5: THE ASSERTION, refused before the swap: untouched, running, its stand-in taken back")
                .containsExactly("instance_restore_undone", Map.of("hostname", "own prelude"), true,
                    InstanceModel.STATUS_RUNNING, false, "null", "null", List.of());

            // 5a. Its take-back refused too: the stand-in stays as what the restore left, by its journal's line, named
            //     in the guest's read; the tool's removal of old volumes takes it back, and a restore after it is not
            //     refused for a stranger: it swaps as step 1 did.
            FakeNativeDaemons.REFUSE_RESTORE_WAY_BACK.set(new IllegalStateException("the way back was refused"));
            FakeNativeDaemons.FAIL_TAKE_BACK.set(new IOException("the daemon refused to delete it"));
            Throwable stuck = catchThrowable(() -> backups.restoreInPlace(backup, () -> { }));
            String stuckRead = admin.call("read", Map.of("codes", List.of(code))).text();
            assertThat(List.of(stuck instanceof Violations told ? told.all().getFirst().message().key()
                    : String.valueOf(stuck), live.data, live.running, daemon.containsKey(standIn),
                    String.valueOf(restoreRecorded(guest)), restoreJournal(guest),
                    stuckRead.contains("not removed when it ended: " + standIn)))
                .as("step 5a: THE ASSERTION, its stand-in kept as what the restore left, named: " + stuckRead)
                .containsExactly("instance_restore_undone", Map.of("hostname", "own prelude"), true, true, "null",
                    "left_stuck standin " + standIn, true);
            McpHttpSession.Answer removed = admin.call("delete", Map.of("code", code, "old_volumes", true));
            assertThat(List.of(removed.error(), daemon.containsKey(standIn), restoreJournal(guest), admin.call("read",
                    Map.of("codes", List.of(code))).text().contains(standIn)))
                .as("step 5a: THE ASSERTION, taken back by the tool: " + removed.text())
                .containsExactly(false, false, "null", false);
            FakeNativeDaemons.SWAPS.clear();
            InstanceBackups.InPlace after5a = backups.restoreInPlace(backup, () -> { });
            assertThat(List.of(live.data, live.running, daemon.containsKey(standIn), restoreJournal(guest),
                    List.copyOf(FakeNativeDaemons.SWAPS), after5a.notRestored()))
                .as("step 5a: THE ASSERTION, a restore after it swaps, no stranger in its way")
                .containsExactly(Map.of("hostname", guestName), true, false, "null",
                    List.of("subvolume " + guestHandle, "drop " + guestHandle), List.of(kept));

            System.out.println("BG8 COST aContainerInPlaceSwapsItsSubvolume: "
                + (System.nanoTime() - began) / 1_000_000 + " ms");
        } finally {
            FakeNativeDaemons.SUBVOLUME_SWAP.set(false);
            FakeNativeDaemons.REFUSE_RESTORE_WAY_BACK.set(null);
            FakeNativeDaemons.FAIL_TAKE_BACK.set(null);
            FakeNativeDaemons.FAIL_SUBVOLUME.set(null);
            FakeNativeDaemons.QUICK_CHECK_ALIKE.clear();
            FakeNativeDaemons.ASIDE.clear();
            FakeNativeDaemons.AFTER_EMPTY.set(null);
            try {
                BorgRepositoryJourneyTest.removeGuest(guest);
                ContainerFolderRemoval.remove(FakeNativeDaemons.GUEST_FOLDERS.resolve(incusName));
                pools.close();
            } finally {
                BorgRepositoryJourneyTest.detach(world);
            }
        }
    }

    /**
     * A system container restored in place by its subvolume is judged against its root size limit once its stand-in
     * is filled, before it stops (helper 73): content within the limit and the room to start swaps; one byte more is
     * refused naming both figures, and figures that could not be read are refused too, the container untouched and
     * running each time and its stand-in taken back.
     */
    @Test
    void aContainerOverItsRootSizeIsRefusedBeforeItStops() throws Exception {
        BorgRepositoryJourneyTest.Attached world = BorgRepositoryJourneyTest.attach(baseUrl(), "guestroot");
        String guestName = "bg8-root-" + world.tag();
        int guest = BorgRepositoryJourneyTest.guestApp(guestName, world.storageId());
        int incus = Objects.requireNonNull(Models.get(InstanceModel.class).findById(guest)).get(InstanceModel.HOST_ID);
        String incusName = HostModel.nameOf(incus);
        Map<String, FakeNativeDaemons.FakeWorkload> daemon = FakeNativeDaemons.daemonOf(incus);
        InstanceBackups backups = new InstanceBackups();
        long began = System.nanoTime();
        FakeIncusSocket pools = FakeIncusSocket.start();
        Row incusRow = Objects.requireNonNull(Models.get(HostModel.class).findById(incus));
        incusRow.set(HostModel.MODE, HostModel.MODE_LOCAL);
        incusRow.set(HostModel.INCUS_URL, pools.url());
        Models.get(HostModel.class).save(incusRow);
        String guestHandle = FakeNativeDaemons.handleOf(guest);
        String standIn = guestHandle + NativeSnapshotSupport.STAND_IN_SUFFIX;
        long limit = 100_000_000L;
        try {
            int backup = backups.backupNow(guest);
            FakeNativeDaemons.FakeWorkload live = daemon.get(guestHandle);
            live.running = true;
            live.storagePool = "default-pool";
            live.rootLimit = limit;
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(guest))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING).updateAll();
            FakeNativeDaemons.SUBVOLUME_SWAP.set(true);

            // 1. The filled stand-in references its limit less the room to start exactly: swapped by its subvolume,
            //    the backup's hostname back, running, no stand-in, nothing recorded.
            long fits = limit - GuestSwap.START_ROOM;
            live.data.put("hostname", "changed");
            FakeNativeDaemons.AFTER_EMPTY.set(() -> daemon.get(standIn).referenced = fits);
            FakeNativeDaemons.SWAPS.clear();
            backups.restoreInPlace(backup, () -> { });
            assertThat(List.of(live.data, live.running, guestStatus(guest), daemon.containsKey(standIn),
                    String.valueOf(restoreRecorded(guest)), List.copyOf(FakeNativeDaemons.SWAPS)))
                .as("step 1: THE ASSERTION, within its limit and the room to start: swapped")
                .containsExactly(Map.of("hostname", guestName), true, InstanceModel.STATUS_RUNNING, false, "null",
                    List.of("subvolume " + guestHandle, "drop " + guestHandle));

            // 2. One byte more: refused before it stops in words naming what it would hold, what it needs and its
            //    limit; untouched and running, its stand-in taken back, nothing recorded, no swap.
            // 3. Its stand-in's size not read: refused before it stops in words saying it was not established; its
            //    pool, asked, says it counts, so no count is asked.
            // 4. Its pool's count not kept (inconsistent), so its helper read none of its root figures: refused in
            //    words saying Hohenheim counts the pool again, never a command; that count asked ONCE.
            record Refusal(String key, @Nullable Long referenced, @Nullable String cause, boolean uncounted) {}
            int step = 2;
            for (Refusal row : List.of(new Refusal("guest_swap_over_root_size", fits + 1, null, false),
                    new Refusal("guest_swap_root_size_unknown", null, "unread", false),
                    new Refusal("guest_swap_root_size_unknown", fits, "counting", true))) {
                live.data.put("hostname", "own " + step);
                FakeNativeDaemons.AFTER_EMPTY.set(() -> daemon.get(standIn).referenced = row.referenced());
                FakeNativeDaemons.SWAPS.clear();
                FakeNativeDaemons.POOL_UNCOUNTED.set(row.uncounted());
                FakeNativeDaemons.POOL_RECOUNTS.set(0);
                Throwable refused = catchThrowable(() -> backups.restoreInPlace(backup, () -> { }));
                FakeNativeDaemons.POOL_UNCOUNTED.set(false);
                Microcopy words = HohenheimMicrocopy.VIOLATIONS.of(row.key());
                if (row.cause() == null) {
                    words = words.withArg("held", row.referenced()).withArg("needed", limit + 1)
                        .withArg("limit", limit);
                } else {
                    words = words.withArg("cause", row.cause()).withArg("needed", GuestSwap.ROOM_SINCE);
                }
                assertThat(List.of(refused instanceof Violations told ? told.all().getFirst().message().key()
                        : String.valueOf(refused), refused instanceof Violations told ? String.valueOf(told.all()
                        .getFirst().message().args().asMap().get("reason")) : "-", live.data, live.running,
                        guestStatus(guest), daemon.containsKey(standIn), String.valueOf(restoreRecorded(guest)),
                        restoreJournal(guest), List.copyOf(FakeNativeDaemons.SWAPS),
                        FakeNativeDaemons.POOL_RECOUNTS.get()))
                    .as("step %s: THE ASSERTION, %s (%s) refused before the stop, untouched and running", step,
                        row.key(), row.cause())
                    .containsExactly("instance_restore_undone", HohenheimViolations.reasonOf(Violations.ofForm(words)),
                        Map.of("hostname", "own " + step), true, InstanceModel.STATUS_RUNNING, false, "null", "null",
                        List.of(), row.uncounted() ? 1 : 0);
                step++;
            }
            String counting = HohenheimViolations.reasonOf(Violations.ofForm(HohenheimMicrocopy.VIOLATIONS
                .of("guest_swap_root_size_unknown").withArg("cause", "counting")));
            assertThat(counting).as("step 4: THE ASSERTION, the recount said, no command")
                .contains("Hohenheim is counting the pool again: try again shortly").doesNotContain("btrfs");
            System.out.println("BG8 COST aContainerOverItsRootSizeIsRefusedBeforeItStops: "
                + (System.nanoTime() - began) / 1_000_000 + " ms");
        } finally {
            FakeNativeDaemons.POOL_UNCOUNTED.set(false);
            FakeNativeDaemons.SUBVOLUME_SWAP.set(false);
            FakeNativeDaemons.AFTER_EMPTY.set(null);
            FakeNativeDaemons.ASIDE.clear();
            try {
                BorgRepositoryJourneyTest.removeGuest(guest);
                ContainerFolderRemoval.remove(FakeNativeDaemons.GUEST_FOLDERS.resolve(incusName));
                pools.close();
            } finally {
                BorgRepositoryJourneyTest.detach(world);
            }
        }
    }

    /**
     * A virtual machine held whole comes back as a NEW machine (BG8 wave 3b): made empty at its root size, filled by a
     * real helper before its first start, then started; hostile machine sections and a missing TPM state are refused
     * with nothing made.
     */
    @Test
    void aMachineComesBackAsANewMachine() throws Exception {
        try (BackedUpMachine m = BackedUpMachine.of(baseUrl(), "aMachineComesBackAsANewMachine")) {
            // 1. The machine of BackedUpMachine (it ran, its image 16 times longer than its declared root size, as a
            //    Windows template's was: run 291, 24 GiB under a 10 GiB root) restored as a new machine, made empty at
            //    its root size, its image, firmware variables and TPM state in its folder BEFORE its first start, then
            //    started.
            // 1a. Its room counts what its image writes, not the image's length nor its declared size: Borg's list of
            //     guest/ less the image's length plus its written blocks. A pool short by one byte of that refuses it
            //     in the room words, nothing made; one short of the figure the declared size gave (Borg's list less
            //     the declared size plus the written blocks) but with room for what it writes takes it (the restore
            //     below, and in place in aMachineComesBackInPlace).
            FakeNativeDaemons.FakeWorkload live = m.live;
            long writtenRoot = (long) live.data.size() * BorgBackups.MACHINE_BLOCK;
            long writes = RestoreCapacity.withHeadroom(m.machineOpened.restoreBytes());
            long declaredFigure = RestoreCapacity.withHeadroom(m.machineOpened.guestBytes() - live.rootBytes
                + writtenRoot);
            int workloadsBefore = m.daemon.size();
            m.pools.daemon.poolUsedBytes = m.pools.daemon.poolTotalBytes - (writes - 1);
            Throwable shortOfRoom = catchThrowable(() -> m.backups.restoreToNew(m.machineBackup,
                m.guestName + "-vmshort", m.incus));
            Violation room = ((Violations) shortOfRoom).all().getFirst();
            assertThat(List.of(room.message().key(), String.valueOf(room.message().args().get("needed")),
                    String.valueOf(room.message().args().get("available")), m.machineOpened.restoreBytes(),
                    writes < declaredFigure - 1, m.daemon.size(), String.valueOf(Models.get(InstanceModel.class).find()
                        .where(InstanceModel.NAME.eq(m.guestName + "-vmshort")).first())))
                .as("step 1a: THE ASSERTION, refused for room for what it writes, nothing made")
                .containsExactly("restore_capacity", String.valueOf(writes), String.valueOf(writes - 1),
                    m.machineOpened.guestBytes() - live.imageBytes + writtenRoot, true, workloadsBefore, "null");
            m.pools.daemon.poolUsedBytes = m.pools.daemon.poolTotalBytes - (declaredFigure - 1);
            long restoring = System.nanoTime();
            InstanceBackups.Restored machine = m.backups.restoreToNew(m.machineBackup, m.guestName + "-vm", m.incus);
            m.made.add(machine.instanceId());
            System.out.println("BG8 STEP 1: new machine in " + (System.nanoTime() - restoring) / 1_000_000 + " ms");
            String vmHandle = FakeNativeDaemons.handleOf(machine.instanceId());
            Path vmFolder = FakeNativeDaemons.GUEST_FOLDERS.resolve(m.incusName).resolve(vmHandle);
            FakeNativeDaemons.FakeWorkload vm = m.daemon.get(vmHandle);
            assertThat(List.of(guestStatus(machine.instanceId()), vm.running, List.copyOf(vm.stateAtStart),
                    Files.readString(vmFolder.resolve("tpm.hohtpm/tpm2-00.permall")),
                    Files.readString(vmFolder.resolve("qemu.nvram")), new String(Files.readAllBytes(
                        vmFolder.resolve("root.img")), 0, ("hostname=" + m.guestName).length(),
                        StandardCharsets.UTF_8),
                    Files.size(vmFolder.resolve("root.img")), Files.readString(vmFolder.resolve("backup.yaml")),
                    machine.notRestored()))
                .as("step 1: THE ASSERTION, running, its state in place at its first start, its image as held")
                .containsExactly(InstanceModel.STATUS_RUNNING, true, List.of("qemu.nvram",
                    "tpm.hohtpm/tpm2-00.permall"), "tpm state of " + m.guestHandle, "firmware variables of "
                    + m.guestHandle, "hostname=" + m.guestName, live.imageBytes, "name: " + vmHandle + "\n",
                    List.of());

            // 2. Hostile machine sections, in archives of Hohenheim's name form no row made: a data disk named with a
            //    path, an absurd root size, state files named with a path or with a control character (the names a
            //    swap's helper is given). Each refused in words before anything is made, the guest running on.
            String machineArchive = remoteKey(m.machineBackup);
            Map<String, Object> machineManifest = new LinkedHashMap<>(RawValues.map(new Dry().parse(
                BorgRepositoryJourneyTest.borg(m.world.path(), m.world.passphrase(), "extract", "--stdout",
                    BorgHelper.ARCHIVE_PREFIX + machineArchive, BackupManifest.BORG_MANIFEST_PATH).output())));
            List<String> hostileKeys = new ArrayList<>();
            int machineWorkloads = m.daemon.size();
            // Rows from 991010 on: the steps below plant 991004 to 991007 under names of their own.
            int row = 991010;
            for (Map.Entry<String, Object> hostileRow : List.of(
                    Map.entry("disks", (Object) List.of(Map.of("device", "../../etc", "size_gb", 1))),
                    Map.entry("root_bytes", (Object) Long.MAX_VALUE),
                    Map.entry("image_lengths", (Object) Map.of("root", 1)),
                    Map.entry("image_lengths", (Object) Map.of("root", live.imageBytes + 0.5)),
                    Map.entry("state_files", (Object) List.of("tpm.hohtpm/../../../etc/shadow")),
                    Map.entry("state_files", (Object) List.of("tpm.hoh\ttpm/" + NativeSnapshotSupport.TPM_STATE)))) {
                Map<String, Object> section = new LinkedHashMap<>(RawValues.map(machineManifest.get("guest")));
                section.put(hostileRow.getKey(), hostileRow.getValue());
                Map<String, Object> told = new LinkedHashMap<>(machineManifest);
                told.put("guest", section);
                String name = "hohenheim-" + ControllerIdentity.token() + "-AP" + row + "-20261201T000000Z-" + row++;
                plant(BorgRepositoryJourneyTest.server(), m.world, name, new Dry().toJson(told));
                BorgBackups.read(Objects.requireNonNull(BorgRepositoryJourneyTest.named(m.world.name())));
                Throwable thrown = catchThrowable(() -> m.backups.restoreToNew(row(name).get(InstanceBackupModel.ID),
                    m.guestName + "-vmhostile", m.incus));
                hostileKeys.add(thrown instanceof Violations said ? said.all().getFirst().message().key()
                    : String.valueOf(thrown));
            }
            assertThat(List.of(hostileKeys, m.daemon.size(), String.valueOf(Models.get(InstanceModel.class).find()
                    .where(InstanceModel.NAME.eq(m.guestName + "-vmhostile")).first()), live.running))
                .as("step 2: THE ASSERTION, each refused (a disk named with a path, an absurd root size, a length below"
                    + " what its image writes, a length that is no whole number, a state file named with a path or a"
                    + " control character), nothing made, the guest running")
                .containsExactly(Collections.nCopies(6, "borg_restore_manifest_refused"), machineWorkloads, "null",
                    true);

            // 2b. An archive whose figure claims less than its image writes: admitted by that figure, its fill ended
            //     once the image holds more than the room judged from it, in words; nothing made.
            Map<String, Object> underSection = new LinkedHashMap<>(RawValues.map(machineManifest.get("guest")));
            underSection.put("written_bytes", Map.of("root", 0));
            Map<String, Object> under = new LinkedHashMap<>(machineManifest);
            under.put("guest", underSection);
            String underName = "hohenheim-" + ControllerIdentity.token() + "-AP991005-20261201T000000Z-991005";
            plantMachine(BorgRepositoryJourneyTest.server(), m.world, machineArchive, underName,
                new Dry().toJson(under));
            BorgBackups.read(Objects.requireNonNull(BorgRepositoryJourneyTest.named(m.world.name())));
            Throwable overrun = catchThrowable(() -> m.backups.restoreToNew(row(underName).get(InstanceBackupModel.ID),
                m.guestName + "-vmunder", m.incus));
            assertThat(List.of(m.operator.text(StoredRefusalWords.wordsOf((Violations) overrun)).contains(
                    "the images hold more than the 0 bytes this restore judged room for"), m.daemon.size(),
                    String.valueOf(Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq(m.guestName
                        + "-vmunder")).first())))
                .as("step 2b: THE ASSERTION, the fill ended in words, nothing made")
                .containsExactly(true, machineWorkloads, "null");

            // 2c. The archive records its image's length; a length that is not the one Borg lists is refused in
            //     words, nothing made; an archive without a recorded length (made before it was recorded) takes the
            //     length Borg lists, restored with its image whole.
            Map<String, Object> lengthSection = new LinkedHashMap<>(RawValues.map(machineManifest.get("guest")));
            String recordedLength = String.valueOf(lengthSection.get("image_lengths"));
            lengthSection.put("image_lengths", Map.of("root", live.imageBytes + BorgBackups.MACHINE_BLOCK));
            Map<String, Object> lying = new LinkedHashMap<>(machineManifest);
            lying.put("guest", lengthSection);
            String lyingName = "hohenheim-" + ControllerIdentity.token() + "-AP991006-20261201T000000Z-991006";
            plantMachine(BorgRepositoryJourneyTest.server(), m.world, machineArchive, lyingName,
                new Dry().toJson(lying));
            BorgBackups.read(Objects.requireNonNull(BorgRepositoryJourneyTest.named(m.world.name())));
            Throwable lied = catchThrowable(() -> m.backups.restoreToNew(row(lyingName).get(InstanceBackupModel.ID),
                m.guestName + "-vmlying", m.incus));
            Map<String, Object> olderSection = new LinkedHashMap<>(RawValues.map(machineManifest.get("guest")));
            olderSection.remove("image_lengths");
            Map<String, Object> older = new LinkedHashMap<>(machineManifest);
            older.put("guest", olderSection);
            String olderName = "hohenheim-" + ControllerIdentity.token() + "-AP991007-20261201T000000Z-991007";
            plantMachine(BorgRepositoryJourneyTest.server(), m.world, machineArchive, olderName,
                new Dry().toJson(older));
            BorgBackups.read(Objects.requireNonNull(BorgRepositoryJourneyTest.named(m.world.name())));
            InstanceBackups.Restored olderRestored = m.backups.restoreToNew(
                row(olderName).get(InstanceBackupModel.ID), m.guestName + "-vmolder", m.incus);
            m.made.add(olderRestored.instanceId());
            Path olderFolder = FakeNativeDaemons.GUEST_FOLDERS.resolve(m.incusName)
                .resolve(FakeNativeDaemons.handleOf(olderRestored.instanceId()));
            assertThat(List.of(recordedLength, m.operator.text(StoredRefusalWords.wordsOf((Violations) lied))
                        .contains("its images' lengths {root=" + (live.imageBytes + BorgBackups.MACHINE_BLOCK)
                            + "} are not those Borg lists, {root=" + live.imageBytes + "}"),
                    String.valueOf(Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq(m.guestName
                        + "-vmlying")).first()),
                    guestStatus(olderRestored.instanceId()), Files.size(olderFolder.resolve("root.img"))))
                .as("step 2c: THE ASSERTION, the length recorded, a lying one refused, an older archive restored"
                    + " (stopped, as every found archive's app waits for a person's deploy: RestoreWaits)")
                .containsExactly("{root=" + live.imageBytes + "}", true, "null", InstanceModel.STATUS_STOPPED,
                    live.imageBytes);

            // 3. An archive of the machine whose TPM state its manifest names but which lacks it (Borg recreates it
            //    without the file): refused in words, the machine never started, nothing kept.
            String lacking = "hohenheim-" + ControllerIdentity.token() + "-AP991004-20261201T000000Z-991004";
            BorgRepositoryJourneyTest.borg(m.world.path(), m.world.passphrase(), "recreate", "--target", lacking,
                "--exclude", "guest/tpm.hohtpm/tpm2-00.permall", BorgHelper.ARCHIVE_PREFIX + machineArchive);
            BorgBackups.read(Objects.requireNonNull(BorgRepositoryJourneyTest.named(m.world.name())));
            int startsBefore = FakeNativeDaemons.STARTS.size();
            int lackingWorkloads = m.daemon.size();
            Throwable unconfirmed = catchThrowable(() -> m.backups.restoreToNew(
                row(lacking).get(InstanceBackupModel.ID), m.guestName + "-vmlacking", m.incus));
            assertThat(List.of(m.operator.text(StoredRefusalWords.wordsOf((Violations) unconfirmed)), m.daemon.size(),
                    FakeNativeDaemons.STARTS.size() - startsBefore, String.valueOf(Models.get(InstanceModel.class)
                        .find().where(InstanceModel.NAME.eq(m.guestName + "-vmlacking")).first())))
                .as("step 3: THE ASSERTION, refused in words, never started, nothing kept")
                .containsExactly(m.guestName + "-vmlacking was filled from " + m.world.name() + " but not started: its"
                    + " backup names tpm.hohtpm/tpm2-00.permall, which the fill could not confirm, and a virtual"
                    + " machine started without its firmware variables or TPM state gets new ones, which loses the"
                    + " keys a disk encryption keeps there.", lackingWorkloads, 0, "null");
        }
    }

    /**
     * A virtual machine held whole comes back IN PLACE: swapped in from a filled stand-in by reflink where its helper
     * says its pool clones, else refreshed in, the same machine running either way.
     */
    @Test
    void aMachineComesBackInPlace() throws Exception {
        try (BackedUpMachine m = BackedUpMachine.of(baseUrl(), "aMachineComesBackInPlace")) {
            FakeNativeDaemons.FakeWorkload live = m.live;
            m.inItsPool();
            // 4a. In place, on a pool its helper says clones without writing, with room for ONE restore's worth (the
            //      stand-in's fill) and no more: the stand-in filled beside it, then its image, firmware variables and
            //      TPM state cloned into the stopped machine by the helper, nothing refreshed; the same machine
            //      running under its own handle holding its image as held, its own snapshots as they were, no
            //      stand-in, no way back, no part left in its folder, the lines.
            live.data.put("hostname", "changed");
            m.pools.daemon.poolUsedBytes = m.pools.daemon.poolTotalBytes - m.once();
            List<String> snapshotsBefore = List.copyOf(live.snapshots);
            FakeNativeDaemons.SWAPS.clear();
            long swapping = System.nanoTime();
            InstanceBackups.InPlace reflinked = m.backups.restoreInPlace(m.machineBackup, () -> { });
            System.out.println("BG8 STEP 4a: machine in place by reflink in " + (System.nanoTime() - swapping)
                / 1_000_000 + " ms");
            List<String> keptLine = List.of("the machine's own snapshots were kept as they were: each holds it as it"
                + " stood before this restore, none comes from the backup; its data disks were put back with it");
            assertThat(List.of(m.daemon.get(m.guestHandle) == live, live.data, live.running, guestStatus(m.guest),
                    m.daemon.containsKey(m.standIn), Files.exists(m.standInFolder),
                    List.copyOf(FakeNativeDaemons.SWAPS), List.copyOf(live.snapshots), partsIn(m.guestFolder),
                    reflinked.notRestored()))
                .as("step 4a: THE ASSERTION, one restore's room swaps by reflink: the same machine, its snapshots")
                .containsExactly(true, Map.of("hostname", m.guestName), true, InstanceModel.STATUS_RUNNING, false,
                    false, List.of("reflink root.img", "reflink qemu.nvram", "reflink tpm.hohtpm/tpm2-00.permall"),
                    snapshotsBefore, List.of(), keptLine);

            // 4. Refreshed (its helper says its pool cannot clone), the machine running and changed, its pool with
            //    room for both: a stand-in machine filled beside it and refreshed in, the machine running under its
            //    own handle holding its image as held, no stand-in left, no way back left, the lines.
            live.data.put("hostname", "changed");
            FakeNativeDaemons.CANNOT_REFLINK.set(true);
            m.pools.daemon.poolUsedBytes = 0;
            FakeNativeDaemons.SWAPS.clear();
            swapping = System.nanoTime();
            InstanceBackups.InPlace machineInPlace = m.backups.restoreInPlace(m.machineBackup, () -> { });
            System.out.println("BG8 STEP 4: machine in place in " + (System.nanoTime() - swapping) / 1_000_000
                + " ms");
            assertThat(List.of(m.daemon.get(m.guestHandle) == live, live.data, live.running, guestStatus(m.guest),
                    m.daemon.containsKey(m.standIn), Files.exists(m.standInFolder), machineInPlace.notRestored(),
                    live.snapshots.stream().noneMatch(name -> name.startsWith("hib-restore-")),
                    List.copyOf(FakeNativeDaemons.SWAPS)))
                .as("step 4: THE ASSERTION, the same machine running, its image as held, no stand-in, the lines")
                .containsExactly(true, Map.of("hostname", m.guestName), true, InstanceModel.STATUS_RUNNING, false,
                    false, keptLine, true, List.of("refresh " + m.guestHandle));
        }
    }

    /**
     * A virtual machine held whole, in place, NOT swapped: refused before it stops where its pool cannot hold both the
     * stand-in and a refresh's second write of the image, put back whole when the swap fails, untouched when its
     * stand-in is not the archive's size.
     */
    @Test
    void aMachineInPlaceRefusedOrPutBackWhole() throws Exception {
        try (BackedUpMachine m = BackedUpMachine.of(baseUrl(), "aMachineInPlaceRefusedOrPutBackWhole")) {
            FakeNativeDaemons.FakeWorkload live = m.live;
            m.inItsPool();
            long twice = RestoreCapacity.withHeadroom(Math.multiplyExact(m.machineOpened.restoreBytes(), 2));
            // 4b. Room for ONE restore's worth, each row a reason the swap is a refresh decided before anything stops:
            //      a pool its helper says cannot clone without writing, a state file the manifest names that its
            //      helper's probe refuses as its reflink would after the stop, a root disk not the archive's size, a
            //      root disk size its daemon does not answer (an unknown is no refusal: the refresh needs no disk's
            //      size), a probe not answered. A refresh writes the image a second time beside the way back's snapshot
            //      (run 302: the refresh's dd ran the pool full after 8.05 GB), so each is refused in the room words
            //      for twice the restore before anything stops: the machine untouched and running, never stopped and
            //      started again, no stand-in, nothing recorded, nothing swapped.
            m.pools.daemon.poolUsedBytes = m.pools.daemon.poolTotalBytes - m.once();
            long liveRoot = live.rootBytes;
            Map<String, Runnable> refreshRows = new LinkedHashMap<>();
            refreshRows.put("a pool that cannot clone", () -> FakeNativeDaemons.CANNOT_REFLINK.set(true));
            refreshRows.put("a state file its helper refuses",
                () -> FakeNativeDaemons.REFUSED_STATE.set("tpm.hohtpm/tpm2-00.permall"));
            refreshRows.put("a root disk not the archive's size", () -> live.rootBytes = liveRoot + 65536);
            refreshRows.put("a root disk size not answered", () -> FakeNativeDaemons.SIZE_UNREAD.set("root"));
            refreshRows.put("a probe not answered", () -> FakeNativeDaemons.PROBE_UNANSWERED.set(true));
            for (Map.Entry<String, Runnable> refreshRow : refreshRows.entrySet()) {
                refreshRow.getValue().run();
                live.data.put("hostname", "changed");
                FakeNativeDaemons.SWAPS.clear();
                int startsBeforeRow = FakeNativeDaemons.STARTS.size();
                Throwable oneRestore = catchThrowable(() -> m.backups.restoreInPlace(m.machineBackup, () -> { }));
                Violation short1 = oneRestore instanceof Violations said ? said.all().getFirst() : null;
                assertThat(List.of(short1 == null ? String.valueOf(oneRestore) : short1.message().key(),
                        String.valueOf(short1 == null ? null : short1.message().args().get("needed")), live.data,
                        live.running, FakeNativeDaemons.STARTS.size() - startsBeforeRow, guestStatus(m.guest),
                        m.daemon.containsKey(m.standIn), Files.exists(m.standInFolder), String.valueOf(
                            restoreRecorded(m.guest)),
                        List.copyOf(FakeNativeDaemons.SWAPS)))
                    .as("step 4b, " + refreshRow.getKey() + ": THE ASSERTION, a refresh needs the room of the stand-in"
                        + " AND the swap: refused before anything stops, untouched")
                    .containsExactly("restore_capacity", String.valueOf(twice), Map.of("hostname", "changed"), true, 0,
                        InstanceModel.STATUS_RUNNING, false, false, "null", List.of());
                FakeNativeDaemons.CANNOT_REFLINK.set(false);
                FakeNativeDaemons.REFUSED_STATE.set(null);
                FakeNativeDaemons.SIZE_UNREAD.set(null);
                FakeNativeDaemons.PROBE_UNANSWERED.set(false);
                live.rootBytes = liveRoot;
            }

            // 4c. Room for twice what the archive writes and a helper saying a reflink, but the FILLED stand-in's files
            //      refused by its probe asked again before the machine stops (its firmware variables link naming no
            //      firmware variables file, which the reflink would refuse only after the stop): the swap turns a
            //      refresh, whose room is what it writes of the filled stand-in, every 16 MiB block of its image that
            //      holds data, read from its extents by the helper. Refused in the room words, the stand-in taken
            //      back, untouched and running, never stopped and started again, nothing swapped.
            FakeNativeDaemons.STAND_IN_REFUSED.set("the stand-in's qemu.nvram names no firmware variables file");
            m.pools.daemon.poolUsedBytes = m.pools.daemon.poolTotalBytes - twice;
            FakeNativeDaemons.SWAPS.clear();
            int startsBeforeFill = FakeNativeDaemons.STARTS.size();
            Throwable swapShort = catchThrowable(() -> m.backups.restoreInPlace(m.machineBackup, () -> { }));
            assertThat(List.of(m.operator.text(StoredRefusalWords.wordsOf((Violations) swapShort))
                        .contains("lacks capacity for this restore"), twice < RestoreCapacity.withHeadroom(Math.min(
                        live.imageBytes, NativeSnapshotSupport.SWAP_BLOCK)), live.data, live.running,
                    FakeNativeDaemons.STARTS.size() - startsBeforeFill, guestStatus(m.guest),
                    m.daemon.containsKey(m.standIn), Files.exists(m.standInFolder),
                    String.valueOf(restoreRecorded(m.guest)), List.copyOf(FakeNativeDaemons.SWAPS)))
                .as("step 4c: THE ASSERTION, the filled stand-in refused before the stop turns the swap a refresh,"
                    + " judged by its room, refused, untouched")
                .containsExactly(true, true, Map.of("hostname", "changed"), true, 0, InstanceModel.STATUS_RUNNING,
                    false, false, "null", List.of());
            FakeNativeDaemons.STAND_IN_REFUSED.set(null);
            FakeNativeDaemons.CANNOT_REFLINK.set(true);
            m.pools.daemon.poolUsedBytes = 0;

            // 4d. The refresh fails half way (the pool ran full under Incus's refresh): the machine is put back
            //      from the way back kept before the copy began, NOT left half overwritten, and started again as it
            //      ran; the stand-in and the way back gone, the restore undone in words, nothing left recorded.
            live.data.put("hostname", "changed");
            FakeNativeDaemons.FAIL_SWAP.set(true);
            Throwable swapFailed = catchThrowable(() -> m.backups.restoreInPlace(m.machineBackup, () -> { }));
            assertThat(List.of(((Violations) swapFailed).all().getFirst().message().key(),
                    String.valueOf(swapFailed.getCause()).contains("No space left on device") || m.operator.text(
                        StoredRefusalWords.wordsOf((Violations) swapFailed)).contains("No space left on device"),
                    live.data, live.running, guestStatus(m.guest), m.daemon.containsKey(m.standIn),
                    Files.exists(m.standInFolder), live.snapshots.stream().noneMatch(name -> name.startsWith(
                        "hib-restore-")), String.valueOf(restoreRecorded(m.guest))))
                .as("step 4d: THE ASSERTION, put back whole from the way back and running, nothing left")
                .containsExactly("instance_restore_undone", true, Map.of("hostname", "changed"), true,
                    InstanceModel.STATUS_RUNNING, false, false, true, "null");
            FakeNativeDaemons.CANNOT_REFLINK.set(false);

            // 4e. By reflink, a clone fails before the first rename: every part removed, the machine as it was and
            //      running again, the restore undone in words, no stand-in, no way back, nothing recorded or swapped.
            // 4f. By reflink, the clones renamed in, then a failure: put back whole from the way back, running.
            for (String failing : List.of("before", "after")) {
                live.data.put("hostname", "changed");
                FakeNativeDaemons.SWAPS.clear();
                FakeNativeDaemons.FAIL_REFLINK.set(failing);
                Throwable reflinkFailed = catchThrowable(() -> m.backups.restoreInPlace(m.machineBackup, () -> { }));
                assertThat(List.of(((Violations) reflinkFailed).all().getFirst().message().key(), live.data,
                        live.running, guestStatus(m.guest), m.daemon.containsKey(m.standIn),
                        Files.exists(m.standInFolder), partsIn(m.guestFolder), live.snapshots.stream().noneMatch(
                            name -> name.startsWith("hib-restore-")), String.valueOf(restoreRecorded(m.guest)),
                        FakeNativeDaemons.SWAPS.size()))
                    .as("step 4" + ("before".equals(failing) ? "e" : "f") + ": THE ASSERTION, a reflink failing "
                        + failing + " its renames leaves the machine as it was and running, nothing left")
                    .containsExactly("instance_restore_undone", Map.of("hostname", "changed"), true,
                        InstanceModel.STATUS_RUNNING, false, false, List.of(), true, "null",
                        "before".equals(failing) ? 0 : 3);
            }

            // 5. Cut off before the swap: a stand-in whose root disk differs from the archive's is refused in
            //     words, the machine as it was and running, the stand-in taken back, no restore left recorded.
            live.data.put("hostname", "changed again");
            FakeNativeDaemons.EMPTY_MACHINE_BYTES.set(live.rootBytes + 65536);
            Throwable sized = catchThrowable(() -> m.backups.restoreInPlace(m.machineBackup, () -> { }));
            assertThat(List.of(m.operator.text(StoredRefusalWords.wordsOf((Violations) sized)), live.data,
                    live.running, guestStatus(m.guest), m.daemon.containsKey(m.standIn), Files.exists(m.standInFolder),
                    String.valueOf(restoreRecorded(m.guest))))
                .as("step 5: THE ASSERTION, refused in words, untouched and running, no stand-in, nothing recorded")
                .containsExactly("Restore of " + m.guestName + " failed, so its data is as it was before the restore"
                    + " and it runs again if it ran: " + m.guestName + " was not filled and not started: its backup's"
                    + " root disk holds " + live.rootBytes + " bytes and the new machine's " + (live.rootBytes + 65536)
                    + "; its definition would then not say the size it runs with.",
                    Map.of("hostname", "changed again"), true, InstanceModel.STATUS_RUNNING, false, false, "null");
            FakeNativeDaemons.EMPTY_MACHINE_BYTES.set(live.rootBytes);

            // 6. As 4d, the refresh failing half way, and the refresh dropped the machine's way back as well (as a
            //    copy that syncs the source's snapshots over the target's would): nothing can put it back, so the run
            //    claims neither "as it was" nor done but an outcome unknown, in words saying the way back is gone and
            //    naming the backup taken before; the machine stays stopped, held in error for a failed restore with
            //    those words, never started again; the stand-in taken back, no restore left recorded.
            FakeNativeDaemons.CANNOT_REFLINK.set(true);
            FakeNativeDaemons.FAIL_SWAP.set(true);
            FakeNativeDaemons.DROP_WAY_BACK.set(true);
            int startsBeforeGone = FakeNativeDaemons.STARTS.size();
            Throwable gone = catchThrowable(() -> m.backups.restoreInPlace(m.machineBackup, () -> { }));
            Row held = Objects.requireNonNull(Models.get(InstanceModel.class).find().noCache()
                .where(InstanceModel.ID.eq(m.guest)).first());
            String goneWords = gone instanceof DomainRefusal refusal ? m.operator.text(refusal.words())
                : String.valueOf(gone);
            assertThat(List.of(gone instanceof DomainRefusal refusal && refusal.is(ZenitRefusalReason.OUTCOME_UNKNOWN),
                    goneWords.contains("its way back is gone, so what it holds now is not established"),
                    goneWords.contains("as it was before the restore"), live.running,
                    FakeNativeDaemons.STARTS.size() - startsBeforeGone, String.valueOf((Object) held.get(
                        InstanceModel.STATUS)), String.valueOf((Object) held.get(InstanceModel.STOPPAGE_CAUSE)),
                    m.daemon.containsKey(m.standIn), Files.exists(m.standInFolder),
                    String.valueOf(restoreRecorded(m.guest))))
                .as("step 6: THE ASSERTION, a way back gone is said as such, never put back as it was, held stopped")
                .containsExactly(true, true, false, false, 0, InstanceModel.STATUS_ERROR,
                    HohenheimActivityAction.WORKLOAD_RESTORE_FAILED.id().getPath(), false, false, "null");
            assertThat(String.valueOf((Object) held.get(InstanceModel.STOPPAGE_DETAIL)))
                .as("step 6: its error names what is gone and the backup taken before")
                .contains("is gone (the snapshot hib-restore-")
                .contains("the backup taken just before the restore is ");
            FakeNativeDaemons.CANNOT_REFLINK.set(false);
        }
    }

    /**
     * A virtual machine held whole with a data disk: its room counts the disk's image, with the archive's figures or
     * without them, a length not the one Borg lists is refused, and it comes back as a new machine with the disk
     * filled. In place the disk decides before anything stops whether the swap is a reflink, which clones its image
     * on its own pool, or a refresh, whose room is judged on the disk's own pool.
     */
    @Test
    void aMachineWithADataDiskComesBackWithIt() throws Exception {
        try (BackedUpMachine m = BackedUpMachine.withDataDisk(baseUrl(), "aMachineWithADataDiskComesBackWithIt")) {
            FakeNativeDaemons.FakeWorkload live = m.live;
            FakeNativeDaemons.FakeVolume disk = Objects.requireNonNull(m.disk);
            String data = BackedUpMachine.DATA_DISK;
            long writtenRoot = (long) live.data.size() * BorgBackups.MACHINE_BLOCK;
            long writtenDisk = (long) disk.data.size() * BorgBackups.MACHINE_BLOCK;
            long diskBytes = (long) BackedUpMachine.DATA_DISK_GB << 30;
            BackupManifest.GuestEntry held = Objects.requireNonNull(m.machineOpened.manifest().guest());
            // 6. Its archive records what each image writes and each image's length, the data disk's at disks/1
            //    beside guest/, which Borg's list of guest/ leaves out: its room is that list less the root image's
            //    length plus what both images write. A pool short by one byte of that refuses it in the room words,
            //    nothing made.
            long writes = RestoreCapacity.withHeadroom(m.machineOpened.restoreBytes());
            int workloadsBefore = m.daemon.size();
            m.pools.daemon.poolUsedBytes = m.pools.daemon.poolTotalBytes - (writes - 1);
            Throwable shortOfRoom = catchThrowable(() -> m.backups.restoreToNew(m.machineBackup,
                m.guestName + "-vmshort", m.incus));
            Violation room = ((Violations) shortOfRoom).all().getFirst();
            assertThat(List.of(Objects.requireNonNull(held.written()), Objects.requireNonNull(held.lengths()),
                    m.machineOpened.restoreBytes(), room.message().key(),
                    String.valueOf(room.message().args().get("needed")), m.daemon.size(), String.valueOf(
                        Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq(m.guestName + "-vmshort"))
                            .first())))
                .as("step 6: THE ASSERTION, both images counted at what they write, refused for room, nothing made")
                .containsExactly(Map.of("root", writtenRoot, data, writtenDisk),
                    Map.of("root", live.imageBytes, data, diskBytes),
                    m.machineOpened.guestBytes() - live.imageBytes + writtenRoot + writtenDisk, "restore_capacity",
                    String.valueOf(writes), workloadsBefore, "null");

            // 6a. With room, it comes back as a new machine with its data disk: recorded at the archive's size, a new
            //     volume of that size filled from disks/1, the machine running.
            m.pools.daemon.poolUsedBytes = 0;
            InstanceBackups.Restored machine = m.backups.restoreToNew(m.machineBackup, m.guestName + "-vm", m.incus);
            m.made.add(machine.instanceId());
            InstanceService.Resolved restored = new InstanceService().resolve(machine.instanceId());
            Path restoredImage = Path.of(Objects.requireNonNull(((NativeSnapshotSupport) restored.runtime())
                .guestFolder(restored.spec()).disks().get(data))).resolve(NativeSnapshotSupport.MACHINE_IMAGE);
            assertThat(List.of(guestStatus(machine.instanceId()), InstanceDevices.diskSizesOf(machine.instanceId()),
                    startOf(restoredImage, ("marker=" + m.guestName).length()), Files.size(restoredImage),
                    machine.notRestored()))
                .as("step 6a: THE ASSERTION, a new machine running with its data disk as held")
                .containsExactly(InstanceModel.STATUS_RUNNING, Map.of(data, BackedUpMachine.DATA_DISK_GB),
                    "marker=" + m.guestName, diskBytes, List.of());

            // 6b. A recorded data disk length that is not the one Borg lists is refused in words, nothing made.
            String machineArchive = remoteKey(m.machineBackup);
            Map<String, Object> machineManifest = new LinkedHashMap<>(RawValues.map(new Dry().parse(
                BorgRepositoryJourneyTest.borg(m.world.path(), m.world.passphrase(), "extract", "--stdout",
                    BorgHelper.ARCHIVE_PREFIX + machineArchive, BackupManifest.BORG_MANIFEST_PATH).output())));
            Map<String, Object> lyingSection = new LinkedHashMap<>(RawValues.map(machineManifest.get("guest")));
            Map<String, Object> lyingLengths = new LinkedHashMap<>();
            lyingLengths.put("root", live.imageBytes);
            lyingLengths.put(data, diskBytes + BorgBackups.MACHINE_BLOCK);
            lyingSection.put("image_lengths", lyingLengths);
            Map<String, Object> lying = new LinkedHashMap<>(machineManifest);
            lying.put("guest", lyingSection);
            String lyingName = "hohenheim-" + ControllerIdentity.token() + "-AP991020-20261201T000000Z-991020";
            plantMachine(BorgRepositoryJourneyTest.server(), m.world, machineArchive, lyingName,
                new Dry().toJson(lying));
            // 6c. An archive without the figures (made before they were recorded): its data disk counted at its
            //     length as Borg lists it, a block volume's declared size, beside Borg's list of guest/; a pool short
            //     by one byte of that refuses it, nothing made.
            Map<String, Object> olderSection = new LinkedHashMap<>(RawValues.map(machineManifest.get("guest")));
            olderSection.remove("written_bytes");
            olderSection.remove("image_lengths");
            Map<String, Object> older = new LinkedHashMap<>(machineManifest);
            older.put("guest", olderSection);
            String olderName = "hohenheim-" + ControllerIdentity.token() + "-AP991021-20261201T000000Z-991021";
            plantMachine(BorgRepositoryJourneyTest.server(), m.world, machineArchive, olderName,
                new Dry().toJson(older));
            BorgBackups.read(Objects.requireNonNull(BorgRepositoryJourneyTest.named(m.world.name())));
            Throwable lied = catchThrowable(() -> m.backups.restoreToNew(row(lyingName).get(InstanceBackupModel.ID),
                m.guestName + "-vmlying", m.incus));
            String liedWords = m.operator.text(StoredRefusalWords.wordsOf((Violations) lied));
            BorgRestores.Opened olderOpened = BorgRestores.open(row(olderName));
            long olderWrites = RestoreCapacity.withHeadroom(olderOpened.restoreBytes());
            m.pools.daemon.poolUsedBytes = m.pools.daemon.poolTotalBytes - (olderWrites - 1);
            Throwable olderShort = catchThrowable(() -> m.backups.restoreToNew(
                row(olderName).get(InstanceBackupModel.ID), m.guestName + "-vmolder", m.incus));
            Violation olderRoom = ((Violations) olderShort).all().getFirst();
            m.pools.daemon.poolUsedBytes = 0;
            assertThat(List.of(liedWords.contains("are not those Borg lists, {root=" + live.imageBytes + ", " + data
                    + "=" + diskBytes + "}"), liedWords.contains(data + "=" + (diskBytes + BorgBackups.MACHINE_BLOCK)),
                    olderOpened.restoreBytes() - olderOpened.guestBytes(), olderRoom.message().key(),
                    String.valueOf(olderRoom.message().args().get("needed")), String.valueOf(
                        Models.get(InstanceModel.class).find().where(InstanceModel.NAME.in(List.of(
                            m.guestName + "-vmlying", m.guestName + "-vmolder"))).first())))
                .as("step 6b and 6c: THE ASSERTION, a lying length refused; without figures the disk counted at its"
                    + " length, refused for room; nothing made")
                .containsExactly(true, true, diskBytes, "restore_capacity", String.valueOf(olderWrites), "null");

            // 7. In place, room for ONE restore's worth: each row a reason the data disk makes the swap a refresh,
            //    decided before anything stops (a disk on another pool than its stand-in's, under another volume's
            //    name, not the archive's size, or whose size its daemon does not answer), so each is refused in the
            //    room words for twice the restore: untouched and running, its disk too, no stand-in, nothing swapped.
            m.inItsPool();
            long twice = RestoreCapacity.withHeadroom(Math.multiplyExact(m.machineOpened.restoreBytes(), 2));
            m.pools.daemon.poolUsedBytes = m.pools.daemon.poolTotalBytes - m.once();
            Map<String, FakeNativeDaemons.FakeVolume> volumes = FakeNativeDaemons.volumesOf(m.incus);
            String diskVolume = m.guestHandle + "-" + data;
            Map<String, Runnable> refreshRows = new LinkedHashMap<>();
            refreshRows.put("a data disk on another pool than its stand-in's",
                () -> disk.pool = FakeIncusTransport.SECOND_POOL);
            refreshRows.put("a data disk under another volume's name", () -> {
                live.disks.put(data, diskVolume + "-moved");
                volumes.put(diskVolume + "-moved", volumes.remove(diskVolume));
            });
            refreshRows.put("a data disk not the archive's size", () -> disk.sizeGb = BackedUpMachine.DATA_DISK_GB + 1);
            refreshRows.put("a data disk size not answered", () -> FakeNativeDaemons.SIZE_UNREAD.set(data));
            for (Map.Entry<String, Runnable> refreshRow : refreshRows.entrySet()) {
                refreshRow.getValue().run();
                live.data.put("hostname", "changed");
                disk.data.put("marker", "changed");
                FakeNativeDaemons.SWAPS.clear();
                int startsBeforeRow = FakeNativeDaemons.STARTS.size();
                Throwable oneRestore = catchThrowable(() -> m.backups.restoreInPlace(m.machineBackup, () -> { }));
                Violation refusal = oneRestore instanceof Violations said ? said.all().getFirst() : null;
                assertThat(List.of(refusal == null ? String.valueOf(oneRestore) : refusal.message().key(),
                        String.valueOf(refusal == null ? null : refusal.message().args().get("needed")), live.data,
                        disk.data, live.running, FakeNativeDaemons.STARTS.size() - startsBeforeRow,
                        guestStatus(m.guest), m.daemon.containsKey(m.standIn),
                        volumes.containsKey(m.standIn + "-" + data), String.valueOf(restoreRecorded(m.guest)),
                        List.copyOf(FakeNativeDaemons.SWAPS)))
                    .as("step 7, " + refreshRow.getKey() + ": THE ASSERTION, a refresh decided before anything stops,"
                        + " refused for the room of twice the restore, untouched")
                    .containsExactly("restore_capacity", String.valueOf(twice), Map.of("hostname", "changed"),
                        Map.of("marker", "changed"), true, 0, InstanceModel.STATUS_RUNNING, false, false, "null",
                        List.of());
                disk.pool = null;
                disk.sizeGb = BackedUpMachine.DATA_DISK_GB;
                FakeNativeDaemons.SIZE_UNREAD.set(null);
                if (volumes.containsKey(diskVolume + "-moved")) {
                    live.disks.put(data, diskVolume);
                    volumes.put(diskVolume, volumes.remove(diskVolume + "-moved"));
                }
            }

            // 8. Its data disk on its stand-in's pool under the name the stand-in's is derived from, of the archive's
            //    size, the same room: swapped by reflink, the helper cloning the disk's image on that pool beside the
            //    machine's own files; the machine and its disk as held, running, no stand-in or its disk left.
            live.data.put("hostname", "changed");
            disk.data.put("marker", "changed");
            FakeNativeDaemons.SWAPS.clear();
            InstanceBackups.InPlace reflinked = m.backups.restoreInPlace(m.machineBackup, () -> { });
            assertThat(List.of(m.daemon.get(m.guestHandle) == live, live.data, disk.data, live.running,
                    guestStatus(m.guest), m.daemon.containsKey(m.standIn), volumes.containsKey(m.standIn + "-" + data),
                    List.copyOf(FakeNativeDaemons.SWAPS), partsIn(m.guestFolder), reflinked.notRestored().size()))
                .as("step 8: THE ASSERTION, the data disk's image cloned on its own pool (the fake's own, default)")
                .containsExactly(true, Map.of("hostname", m.guestName), Map.of("marker", m.guestName), true,
                    InstanceModel.STATUS_RUNNING, false, false, List.of("reflink root.img", "reflink default/"
                        + diskVolume + "/root.img", "reflink qemu.nvram", "reflink tpm.hohtpm/tpm2-00.permall"),
                    List.of(), 1);

            // 9. Its data disk on another pool (a refresh), its root pool with room for twice the restore and more,
            //    the disk's pool short by one byte of what the swap writes of the filled stand-in's disk image (its
            //    one 16 MiB block holding data): refused once the stand-in is filled, before the machine stops, in the
            //    room words naming that pool's figures; untouched and running, no stand-in, nothing swapped.
            disk.pool = FakeIncusTransport.SECOND_POOL;
            live.data.put("hostname", "changed");
            disk.data.put("marker", "changed");
            m.pools.daemon.poolUsedBytes = 0;
            long diskSwap = RestoreCapacity.withHeadroom(NativeSnapshotSupport.SWAP_BLOCK);
            m.pools.daemon.secondPoolUsedBytes = m.pools.daemon.secondPoolTotalBytes - (diskSwap - 1);
            FakeNativeDaemons.SWAPS.clear();
            int startsBeforeSwap = FakeNativeDaemons.STARTS.size();
            Throwable diskShort = catchThrowable(() -> m.backups.restoreInPlace(m.machineBackup, () -> { }));
            String poolWords = m.operator.text(HohenheimMicrocopy.VIOLATIONS.of("restore_capacity")
                .withArg("server", HostModel.labelOf(m.incus)).withArg("needed", diskSwap)
                .withArg("available", diskSwap - 1));
            assertThat(List.of(m.operator.text(StoredRefusalWords.wordsOf((Violations) diskShort)).contains(poolWords),
                    live.data, disk.data, live.running, FakeNativeDaemons.STARTS.size() - startsBeforeSwap,
                    guestStatus(m.guest), m.daemon.containsKey(m.standIn), volumes.containsKey(m.standIn + "-" + data),
                    String.valueOf(restoreRecorded(m.guest)), List.copyOf(FakeNativeDaemons.SWAPS)))
                .as("step 9: THE ASSERTION, the data disk's own pool judged for the refresh before the stop, refused")
                .containsExactly(true, Map.of("hostname", "changed"), Map.of("marker", "changed"), true, 0,
                    InstanceModel.STATUS_RUNNING, false, false, "null", List.of());

            // 10. That pool with room: refreshed in, the machine and its data disk as held, running, no stand-in.
            m.pools.daemon.secondPoolUsedBytes = 0;
            InstanceBackups.InPlace refreshed = m.backups.restoreInPlace(m.machineBackup, () -> { });
            assertThat(List.of(m.daemon.get(m.guestHandle) == live, live.data, disk.data, live.running,
                    guestStatus(m.guest), m.daemon.containsKey(m.standIn), volumes.containsKey(m.standIn + "-" + data),
                    List.copyOf(FakeNativeDaemons.SWAPS), refreshed.notRestored().size()))
                .as("step 10: THE ASSERTION, refreshed with its data disk")
                .containsExactly(true, Map.of("hostname", m.guestName), Map.of("marker", m.guestName), true,
                    InstanceModel.STATUS_RUNNING, false, false, List.of("refresh " + m.guestHandle), 1);
        }
    }

    /**
     * The guest of BorgRestoreJourneyTest's machine journeys: a virtual machine that ran, on a fake Incus server whose
     * pools a FakeIncusSocket answers for, backed up whole to a fresh repository; closed, everything it made is
     * removed and the fake daemons' switches are off again.
     */
    private static final class BackedUpMachine implements AutoCloseable {

        final BorgRepositoryJourneyTest.@NonNull Attached world;
        final @NonNull String guestName;
        final int guest;
        final int incus;
        final @NonNull String incusName;
        final @NonNull Map<String, FakeNativeDaemons.FakeWorkload> daemon;
        final @NonNull AccessContext operator = TenantConduits.operator();
        final @NonNull InstanceBackups backups = new InstanceBackups();
        final @NonNull List<Integer> made = new ArrayList<>();
        final @NonNull FakeIncusSocket pools;
        final @NonNull String guestHandle;
        final @NonNull String standIn;
        final @NonNull Path standInFolder;
        final @NonNull Path guestFolder;
        final FakeNativeDaemons.@NonNull FakeWorkload live;
        /** Its data disk's volume, null for a machine without one ({@link #withDataDisk}). */
        final FakeNativeDaemons.@Nullable FakeVolume disk;
        final int machineBackup;
        final BorgRestores.@NonNull Opened machineOpened;

        /** The device of the data disk of {@link #withDataDisk}. */
        static final String DATA_DISK = "data";

        /** Its declared size, in GiB. */
        static final int DATA_DISK_GB = 1;
        private final @NonNull String journey;
        private final long began = System.nanoTime();

        private BackedUpMachine(@NonNull String baseUrl, @NonNull String journey, boolean withDataDisk)
                throws Exception {
            this.journey = journey;
            this.world = BorgRepositoryJourneyTest.attach(baseUrl, "machinenew");
            this.guestName = "bg8-vm-" + this.world.tag();
            this.guest = BorgRepositoryJourneyTest.guestApp(this.guestName, this.world.storageId());
            this.incus = Objects.requireNonNull(Models.get(InstanceModel.class).findById(this.guest))
                .get(InstanceModel.HOST_ID);
            this.incusName = HostModel.nameOf(this.incus);
            this.daemon = FakeNativeDaemons.daemonOf(this.incus);
            // The new guest's room is judged on its pool before anything is made: its server's Incus answers what is
            // free.
            this.pools = FakeIncusSocket.start();
            Row incusRow = Objects.requireNonNull(Models.get(HostModel.class).findById(this.incus));
            incusRow.set(HostModel.MODE, HostModel.MODE_LOCAL);
            incusRow.set(HostModel.INCUS_URL, this.pools.url());
            Models.get(HostModel.class).save(incusRow);
            this.guestHandle = FakeNativeDaemons.handleOf(this.guest);
            this.standIn = this.guestHandle + NativeSnapshotSupport.STAND_IN_SUFFIX;
            this.standInFolder = FakeNativeDaemons.GUEST_FOLDERS.resolve(this.incusName).resolve(this.standIn);
            this.guestFolder = FakeNativeDaemons.GUEST_FOLDERS.resolve(this.incusName).resolve(this.guestHandle);
            this.live = this.daemon.get(this.guestHandle);
            try {
                // The same guest turned a virtual machine that ran (BG8 wave 3b), its image 16 times longer than its
                // declared root size, as a Windows template's was (run 291: 24 GiB under a 10 GiB root), backed up.
                this.live.running = true;
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(this.guest))
                    .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING).updateAll();
                this.live.machine = true;
                this.live.poolDriver = "btrfs";
                this.live.data.put("hostname", this.guestName);
                this.live.imageBytes = this.live.rootBytes * 16;
                // Its data disk attached as an operator attaches one, held at disks/1 of its archive.
                if (withDataDisk) {
                    new InstanceDevices().attachDisk(this.guest, DATA_DISK, DATA_DISK_GB);
                    this.disk = Objects.requireNonNull(FakeNativeDaemons.volumesOf(this.incus)
                        .get(this.guestHandle + "-" + DATA_DISK));
                    this.disk.data.put("marker", this.guestName);
                } else {
                    this.disk = null;
                }
                this.machineBackup = this.backups.backupNow(this.guest);
                FakeNativeDaemons.EMPTY_MACHINE_BYTES.set(this.live.rootBytes);
                this.machineOpened = BorgRestores.open(Objects.requireNonNull(
                    Models.get(InstanceBackupModel.class).findById(this.machineBackup)));
            } catch (Exception | Error notBackedUp) {
                close();
                throw notBackedUp;
            }
        }

        /** @return the machine backed up, not yet in its pool (inItsPool); close it after its journey */
        static @NonNull BackedUpMachine of(@NonNull String baseUrl, @NonNull String journey) throws Exception {
            return new BackedUpMachine(baseUrl, journey, false);
        }

        /** @return {@link #of} the machine with a data disk of its own, in the fake's own pool */
        static @NonNull BackedUpMachine withDataDisk(@NonNull String baseUrl, @NonNull String journey)
                throws Exception {
            return new BackedUpMachine(baseUrl, journey, true);
        }

        /** The machine lies in the pool its server's Incus answers for: a swap's room is judged on its own pool. */
        void inItsPool() {
            this.live.storagePool = "default-pool";
        }

        /** @return the room one restore of the machine needs, the stand-in's fill */
        long once() {
            return RestoreCapacity.withHeadroom(this.machineOpened.restoreBytes());
        }

        @Override
        public void close() throws Exception {
            System.out.println("BG8 COST " + this.journey + ": " + (System.nanoTime() - this.began) / 1_000_000
                + " ms");
            FakeNativeDaemons.EMPTY_MACHINE_BYTES.set(0);
            FakeNativeDaemons.CANNOT_REFLINK.set(false);
            FakeNativeDaemons.FAIL_REFLINK.set(null);
            FakeNativeDaemons.REFUSED_STATE.set(null);
            FakeNativeDaemons.PROBE_UNANSWERED.set(false);
            FakeNativeDaemons.SIZE_UNREAD.set(null);
            FakeNativeDaemons.STAND_IN_REFUSED.set(null);
            try {
                if (!this.made.isEmpty()) {
                    Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.INSTANCE_ID.in(this.made))
                        .delete();
                    Models.get(InstanceDeviceModel.class).find().where(InstanceDeviceModel.INSTANCE_ID.in(this.made))
                        .delete();
                    Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(this.made)).delete();
                }
                BorgRepositoryJourneyTest.removeGuest(this.guest);
                ContainerFolderRemoval.remove(FakeNativeDaemons.GUEST_FOLDERS.resolve(this.incusName));
                this.pools.close();
            } finally {
                BorgRepositoryJourneyTest.detach(this.world);
            }
        }
    }

    /** @return the guest's status as stored now */
    private static @NonNull String guestStatus(int guest) {
        return Objects.requireNonNull(Models.get(InstanceModel.class).find().noCache()
            .where(InstanceModel.ID.eq(guest)).first()).get(InstanceModel.STATUS);
    }

    /** @return what the guest records of an in-place restore under way, null for none */
    private static @Nullable Object restoreRecorded(int guest) {
        return Objects.requireNonNull(Models.get(InstanceModel.class).find().noCache()
            .where(InstanceModel.ID.eq(guest)).first()).get(InstanceModel.RESTORE_SETTLED);
    }

    /** @return the guest's restore journal as stored now, "null" for none */
    private static @NonNull String restoreJournal(int guest) {
        return String.valueOf((Object) Objects.requireNonNull(Models.get(InstanceModel.class).find().noCache()
            .where(InstanceModel.ID.eq(guest)).first()).get(InstanceModel.RESTORE_MADE));
    }

    /** Leaves the guest's record as a process that died in the middle of an in-place restore left it. */
    private static void leftRestoring(int guest, @NonNull String status, @NonNull String wayBack, int backupBefore,
                                      @NonNull String journal) {
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(guest))
            .assign(InstanceModel.STATUS, status)
            .assign(InstanceModel.RESTORE_WAY_BACK, wayBack)
            .assign(InstanceModel.RESTORE_SETTLED, InstanceModel.STATUS_STOPPED)
            .assign(InstanceModel.RESTORE_RESTART, true)
            .assign(InstanceModel.RESTORE_BACKUP_ID, backupBefore)
            .assign(InstanceModel.RESTORE_PUT_BACK, false)
            .assign(InstanceModel.RESTORE_MADE, journal)
            .assign(InstanceModel.UPDATED_AT, Instant.parse("2020-01-01T00:00:00Z")).bypassBehaviours().updateAll();
    }

    /** @return the parts a swap by reflink left in a guest's folder, by name; none where the folder is absent */
    private static @NonNull List<String> partsIn(@NonNull Path folder) throws IOException {
        if (!Files.isDirectory(folder)) {
            return List.of();
        }
        try (var files = Files.walk(folder)) {
            return files.map(file -> folder.relativize(file).toString())
                .filter(name -> name.endsWith(GuestSwap.PART)).sorted().toList();
        }
    }

    /** @return the first {@code length} bytes of a file as text, the rest never read */
    private static @NonNull String startOf(@NonNull Path file, int length) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return new String(in.readNBytes(length), StandardCharsets.UTF_8);
        }
    }

    /**
     * In place: a fetch killed half way leaves the app as it was, running, nothing beside its folders; a folder the
     * backup keeps none of is refused naming the ones it keeps.
     */
    @Test
    void inPlaceAKilledFetchLeavesTheAppAsItWasAndAnUnknownFolderIsRefused() throws Exception {
        BorgRepositoryJourneyTest.Attached world = BorgRepositoryJourneyTest.attach(baseUrl(), "killed");
        InstanceBackups backups = new InstanceBackups();
        try {
            int app = world.app();
            inApp(app, "head -c 33554432 /dev/urandom > /data/big.bin && printf old > /logs/app.log");
            int first = backups.backupNow(app);
            inApp(app, "printf new > /data/notes.txt && printf new > /logs/app.log");

            // 1. A fetch killed half way: refused, the app as it was and running, nothing left beside its folders.
            long started = System.nanoTime();
            CompletableFuture<Integer> killed = BorgRepositoryJourneyTest.inBackground(() ->
                backups.restoreInPlace(first, () -> { }).before());
            String helper = Retry.of(Backoff.fixed(Duration.ofMillis(100)), 1800).run(() -> fetching(app));
            new HostService().clientFor(SERVER).stopContainer(helper, 0);
            Throwable failed = catchThrowable(killed::join);
            System.out.println("BG3 STEP 1: " + failed + " after " + (System.nanoTime() - started) / 1_000_000 + " ms");
            assertThat(failed).as("step 1: killed").isNotNull();
            assertThat(inApp(app, "cat /data/notes.txt /logs/app.log")).as("step 1: THE ASSERTION, as it was")
                .isEqualTo("newnew");
            assertThat(BorgRepositoryJourneyTest.heldCopies(world.root())).as("step 1: nothing beside").isEmpty();
            Row stood = Objects.requireNonNull(Models.get(InstanceModel.class).findById(app));
            assertThat((Object) stood.get(InstanceModel.RESTORE_SETTLED)).as("step 1: no restore recorded").isNull();

            // 2. A folder it keeps none of by that name is refused in words naming the ones it keeps.
            Throwable unknown = catchThrowable(() -> backups.restoreInPlace(first, "nothing", () -> { }));
            assertThat(String.valueOf(unknown)).as("step 2: refused").contains("nothing");
        } finally {
            BorgRepositoryJourneyTest.detach(world);
        }
    }

    /**
     * In place, one folder alone: logs back as backed up, data as it stands; a scheduled backup of the same app that
     * arrives while the restore holds the app waits for the app holding no turn of the repository, so the restore's
     * fresh backup takes the turn and neither waits for the other.
     */
    @Test
    void inPlaceOneFolderAloneComesBackBesideAScheduledBackup() throws Exception {
        BorgRepositoryJourneyTest.Attached world = BorgRepositoryJourneyTest.attach(baseUrl(), "onefolder");
        InstanceBackups backups = new InstanceBackups();
        try {
            int app = world.app();
            inApp(app, "printf old > /logs/app.log");
            int first = backups.backupNow(app);
            inApp(app, "printf new > /data/notes.txt && printf new > /logs/app.log");

            // 1. One folder alone; once the restore holds the app (its check passed), the app's scheduled backup
            //    arrives and waits for the app with the turn given back. The restore's fresh backup then takes the
            //    turn under the restore's own claim: both end, the scheduled one made after the restore.
            AtomicReference<CompletableFuture<Integer>> scheduled = new AtomicReference<>();
            long started = System.nanoTime();
            CompletableFuture<Integer> restoring = BorgRepositoryJourneyTest.inBackground(() ->
                backups.restoreInPlace(first, "logs", () -> {
                    scheduled.set(BorgRepositoryJourneyTest.inBackground(() -> backups.backupNow(app)));
                    try {
                        Retry.of(Backoff.fixed(Duration.ofMillis(100)), 1200).run(() -> {
                            if (!InstanceOperationLock.production().isQueued(app) || scheduled.get().isDone()) {
                                throw new IOException("the scheduled backup does not wait for the app yet; done "
                                    + scheduled.get().isDone());
                            }
                            return true;
                        });
                    } catch (Exception notWaiting) {
                        throw new IllegalStateException(notWaiting);
                    }
                }).before());
            int before = restoring.get(WAIT.toSeconds(), TimeUnit.SECONDS);
            System.out.println("BG3 STEP 1: one folder in " + (System.nanoTime() - started) / 1_000_000 + " ms");
            int made = scheduled.get().get(WAIT.toSeconds(), TimeUnit.SECONDS);
            Row madeRow = Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(made));
            assertThat(List.of((String) madeRow.get(InstanceBackupModel.STATUS), made > before))
                .as("step 1: THE ASSERTION, no lock: the scheduled backup made after the restore's fresh one")
                .isEqualTo(List.of("complete", true));
            assertThat(inApp(app, "cat /data/notes.txt /logs/app.log")).as("step 1: logs alone")
                .isEqualTo("newold");
            assertThat(BorgRepositoryJourneyTest.heldCopies(world.root())).as("step 1: nothing beside").isEmpty();
        } finally {
            BorgRepositoryJourneyTest.detach(world);
        }
    }

    /** In place, every folder: what the folders held since is gone, the bytes as the backup held them. */
    @Test
    void inPlaceEveryFolderComesBack() throws Exception {
        BorgRepositoryJourneyTest.Attached world = BorgRepositoryJourneyTest.attach(baseUrl(), "inplace");
        InstanceBackups backups = new InstanceBackups();
        try {
            int app = world.app();
            inApp(app, "head -c 8388608 /dev/urandom > /data/big.bin && printf old > /logs/app.log");
            int first = backups.backupNow(app);
            String backedUp = inApp(app, "ls /data && cat /data/notes.txt /logs/app.log"
                + " && sha256sum /data/big.bin | cut -c1-64");
            inApp(app, "printf new > /data/notes.txt && printf new > /logs/app.log && touch /data/since.txt"
                + " && head -c 1024 /dev/urandom > /data/big.bin");

            // 1. Every folder, its bytes as the backup held them, nothing left beside; how long it took.
            long started = System.nanoTime();
            backups.restoreInPlace(first, () -> { });
            System.out.println("BG3 STEP 1: every folder in " + (System.nanoTime() - started) / 1_000_000 + " ms");
            assertThat(inApp(app, "ls /data && cat /data/notes.txt /logs/app.log"
                + " && sha256sum /data/big.bin | cut -c1-64")).as("step 1: THE ASSERTION, all as backed up")
                .isEqualTo(backedUp);
            assertThat(BorgRepositoryJourneyTest.heldCopies(world.root())).as("step 1: nothing beside").isEmpty();
        } finally {
            BorgRepositoryJourneyTest.detach(world);
        }
    }

    /**
     * Archives no row made: a hostile manifest (a name upwards, an absolute one, a name twice) is refused before
     * anything is made and a size that lies is Borg's own; Borg's warnings refuse a fetch; owners this Hohenheim never
     * gave and a set-user-id file come back as a file storage's restore puts them back; then a world knowing only the
     * repository's address and passphrase lists every backup and restores it as a new app.
     */
    @Test
    void foundArchivesAreCheckedAndAFreshWorldRestoresFromAddressAndPassphrase() throws Exception {
        BorgRepositoryJourneyTest.Attached world = BorgRepositoryJourneyTest.attach(baseUrl(), "found");
        InstanceBackups backups = new InstanceBackups();
        AccessContext operator = TenantConduits.operator();
        BorgServer repositories = BorgRepositoryJourneyTest.server();
        try {
            int app = world.app();
            int made = backups.backupNow(app);
            // Its archive's name, read while its row stands: step 2 deletes every row of the storage.
            String madeArchive = remoteKey(made);
            String real = BorgRepositoryJourneyTest.borg(world.path(), world.passphrase(), "extract", "--stdout",
                BorgHelper.ARCHIVE_PREFIX + madeArchive, BackupManifest.BORG_MANIFEST_PATH).output();
            Map<String, Object> manifest = RawValues.map(new Dry().parse(real));

            // 1. Hostile manifests, each in an archive of Hohenheim's name form no row made: refused in words.
            Map<String, String> hostile = new LinkedHashMap<>();
            hostile.put("upwards", hostileManifest(manifest, "..", 1));
            hostile.put("absolute", hostileManifest(manifest, "/etc", 1));
            hostile.put("twice", twice(manifest));
            hostile.put("lies", hostileManifest(manifest, "data", 1));
            int serial = 990000;
            Map<String, String> names = new LinkedHashMap<>();
            for (Map.Entry<String, String> each : hostile.entrySet()) {
                String name = "hohenheim-" + ControllerIdentity.token() + "-AP" + (++serial)
                    + "-20261201T000000Z-" + serial;
                names.put(each.getKey(), name);
                plant(repositories, world, name, each.getValue());
            }
            // An archive whose data folder holds a character device, which a helper may not make: Borg warns.
            String warns = "hohenheim-" + ControllerIdentity.token() + "-AP" + (++serial) + "-20261201T000000Z-"
                + serial;
            names.put("warns", warns);
            plantTar(repositories, world, warns, new Dry().toJson(manifest), List.of(
                new TarItem("data/data/notes.txt", '0', 0644, 0, 0, "x"),
                new TarItem("data/data/null", '3', 0644, 0, 0, "")));
            // Archives of owners this Hohenheim never gave and a set-user-id file: one with kept folders alone, one
            // with a folder the app owns too, fetched into an empty folder of the app (one a helper may bind).
            InstanceVolumes.declare(app, "owned", "/owned", null, false);
            Path ownedInto = Files.createDirectories(Path.of(InstanceVolumes.hostPathFor(app, "owned")));
            String foreign = "hohenheim-" + ControllerIdentity.token() + "-AP" + (++serial) + "-20261201T000000Z-"
                + serial;
            names.put("foreign", foreign);
            TarItem setUserId = new TarItem("data/data/suid", '0', 04755, 4242, 4243, "#!/bin/sh\n");
            plantTar(repositories, world, foreign, new Dry().toJson(manifest), List.of(setUserId));
            String owning = "hohenheim-" + ControllerIdentity.token() + "-AP" + (++serial) + "-20261201T000000Z-"
                + serial;
            names.put("owning", owning);
            plantTar(repositories, world, owning, new Dry().toJson(BackupManifest.fromMap(manifest).withFolders(
                List.of(new BackupManifest.FolderEntry("files", null, null, List.of(),
                    new BackupManifest.PayloadEntry("files", "", 1L), null))).toMap()), List.of(setUserId,
                new TarItem("shared/files/", '5', 0755, 0, 0, ""),
                new TarItem("shared/files/suid", '0', 04755, 4242, 4243, "#!/bin/sh\n")));
            BorgBackups.read(Objects.requireNonNull(BorgRepositoryJourneyTest.named(world.name())));
            for (String kind : List.of("upwards", "absolute", "twice")) {
                Row found = row(names.get(kind));
                Throwable refused = catchThrowable(() -> backups.restoreToNew(found.get(InstanceBackupModel.ID),
                    "bg3-hostile-" + kind + "-" + world.tag(), null));
                System.out.println("BG3 STEP 1 " + kind + ": " + refused);
                assertThat(refused).as("step 1: " + kind + " refused").isNotNull();
                assertThat(Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq("bg3-hostile-" + kind
                    + "-" + world.tag())).first()).as("step 1: " + kind + ", nothing made").isNull();
            }
            BorgRestores.Opened lies = BorgRestores.open(row(names.get("lies")));
            assertThat(lies.manifest().hostVolumes().getFirst().payload().size())
                .as("step 1: THE ASSERTION, a size that lies is Borg's own").isEqualTo(lies.bytes().get("data"))
                .isGreaterThan(2_000_000L);
            // 1b. Borg's warnings are no success: the new app is refused in the lines Borg warned of, nothing made.
            Throwable warned = catchThrowable(() -> backups.restoreToNew(row(warns).get(InstanceBackupModel.ID),
                "bg3-warns-" + world.tag(), null));
            System.out.println("BG3 STEP 1b: " + warned);
            assertThat(List.of(warned instanceof Violations told ? told.all().getFirst().message().key()
                    : String.valueOf(warned), String.valueOf(Models.get(InstanceModel.class).find()
                    .where(InstanceModel.NAME.eq("bg3-warns-" + world.tag())).first())))
                .as("step 1b: THE ASSERTION, refused as warned, no app made")
                .isEqualTo(List.of("borg_restore_warned", "null"));
            assertThat(TenantConduits.operator().text(StoredRefusalWords.wordsOf((Violations) warned)))
                .as("step 1b: naming what Borg warned of").contains("data/data/null");

            // 1c. Owners by number and set-id bits as a file storage's restore puts them back (the helper's
            //     volume-write arm): a kept folder as archived; a folder an app owns, its tenant's writing, confined,
            //     no file keeping a set-user or set-group bit.
            InstanceBackups.Restored kept = backups.restoreToNew(row(foreign).get(InstanceBackupModel.ID),
                "bg3-foreign-" + world.tag(), null);
            world.apps().add(kept.instanceId());
            // A Borg filler writes through a helper of its own, never through the area's operations.
            BorgRestores.ownedFiller(BorgRestores.open(row(owning)), app, SERVER).fill("files", ownedInto.toString(),
                null);
            String keptMode = modeAndOwners(Path.of(InstanceVolumes.hostPathFor(kept.instanceId(), "data"))
                .resolve("suid"));
            String owned = modeAndOwners(ownedInto.resolve("suid"));
            System.out.println("BG3 STEP 1c: kept " + keptMode + ", owned " + owned);
            assertThat(List.of(keptMode, owned))
                .as("step 1c: THE ASSERTION, kept as archived, owned without its set-user-id bit")
                .isEqualTo(List.of("4755 4242:4243", "755 4242:4243"));

            // 2. A fresh world: the apps, their rows and the storage gone; only the address and passphrase given.
            String folder = inApp(app, "cat /data/notes.txt");
            for (int each : List.of(app, kept.instanceId())) {
                new InstanceService().destroy(each, be.elevenways.hohenheim.server.instance.UnfinishedDestroys.Policy
                    .REQUESTED);
                world.apps().remove((Integer) each);
            }
            int storage = world.storageId();
            Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.TARGET_ID.eq(storage)).delete();
            Models.get(BackupTargetModel.class).find().where(BackupTargetModel.ID.eq(storage)).delete();
            repositories.authorize(BorgKeys.pendingPublicKey().fileLine());
            String fresh = world.name() + " again";
            assertThat(world.admin().call("backup_target_set", Map.of("name", fresh, "kind", "borg",
                "private_addresses_allowed", true, "settings", Map.of("address", repositories.address("root",
                    world.path()), "host_key", repositories.hostKey(), "passphrase", world.passphrase()))).error())
                .as("step 2: attached by address and passphrase").isFalse();
            int again = Objects.requireNonNull(BorgRepositoryJourneyTest.named(fresh)).get(BackupTargetModel.ID);
            List<Row> listed = Retry.of(Backoff.fixed(Duration.ofMillis(500)), 240).run(() -> {
                List<Row> rows = Models.get(InstanceBackupModel.class).find().noCache()
                    .where(InstanceBackupModel.TARGET_ID.eq(again)).all();
                if (rows.size() < 1 + names.size()) {
                    throw new IOException("read " + rows.size() + " backups so far");
                }
                return rows;
            });
            assertThat(listed).as("step 2: every archive a row, found").allMatch(each -> Boolean.TRUE.equals(
                RawValues.map(each.get(InstanceBackupModel.SUMMARY)).get(InstanceBackupModel.SUMMARY_FOUND)));
            Row ours = row(madeArchive);
            long started = System.nanoTime();
            InstanceBackups.Restored back = backups.restoreToNew(ours.get(InstanceBackupModel.ID),
                "bg3-fresh-" + world.tag(), null);
            world.apps().add(back.instanceId());
            System.out.println("BG3 STEP 2: fresh restore in " + (System.nanoTime() - started) / 1_000_000 + " ms");
            // A found backup cannot say which databases its app used, so the new app waits for a person's deploy
            // (RestoreWaits, RB2): its folder is read where it lies.
            String restoredNotes = Files.readString(Path.of(InstanceVolumes.hostPathFor(back.instanceId(), "data"))
                .resolve("notes.txt"));
            Row waiting = Objects.requireNonNull(Models.get(InstanceModel.class).findById(back.instanceId()));
            assertThat(List.of(restoredNotes, String.valueOf((Object) waiting.get(InstanceModel.STATUS))))
                .as("step 2: THE ASSERTION, restored, and waiting stopped")
                .isEqualTo(List.of(folder, InstanceModel.STATUS_STOPPED));
        } catch (Violations told) {
            throw new AssertionError(TenantConduits.operator().text(StoredRefusalWords.wordsOf(told)), told);
        } finally {
            BorgRepositoryJourneyTest.detach(world);
        }
    }

    /**
     * An app's Docker volumes come back as a NEW app (design BG8 2e, wave 4b): the volume its image declares made
     * EMPTY under the new app's own name, filled by a real helper before its first start and counted back, the app
     * running with its files, owners and modes as they were held; hostile manifests (a volume's position out of range,
     * one volume more than the definition) refused with nothing made. Then IN PLACE (wave 4c): filled beside the
     * running app, swapped by proven copies while it stood stopped, every entry as held and nothing left beside; a
     * backup it cannot start on swapped in, not seen running, and its old contents put back; a restore cut off after it
     * handed the app back, its journal unreadable, whose copy the boot settle keeps and the app's read names, removed
     * through the tool only once nothing holds it;
     * a leftover whose volume went behind Hohenheim's back taken off the record as gone; and the app deleted with its
     * data, its restore's leftovers going with it.
     */
    @Test
    void anAppsDockerVolumesComeBackAsANewApp() throws Exception {
        long began = System.nanoTime();
        BorgRepositoryJourneyTest.Attached world = BorgRepositoryJourneyTest.attach(baseUrl(), "volumesback");
        DockerClient docker = new HostService().clientFor(SERVER);
        LiveLane.requireImage(docker, "redis:7-alpine");
        String appName = "bg8-vback-" + world.tag();
        // The world's own app goes: this server holds the memory of two apps, the volume app and its new copy.
        new InstanceService().destroy(world.app(), UnfinishedDestroys.Policy.REQUESTED);
        world.apps().remove(Integer.valueOf(world.app()));
        int app = BorgRepositoryJourneyTest.volumeApp(appName, world.storageId());
        world.apps().add(app);
        List<String> volumes = new ArrayList<>();
        InstanceBackups backups = new InstanceBackups();
        AccessContext operator = TenantConduits.operator();
        try {
            new InstanceService().deploy(app);
            String handle = new InstanceService().resolve(app).spec().handle();
            volumes.add(DockerInstanceRuntime.keptImageVolumeName(handle, "/data"));
            BorgRepositoryJourneyTest.inVolume(docker, handle, "cd /data && printf one > notes.txt"
                + " && chown 1234:5678 notes.txt && chmod 0604 notes.txt && mkdir -p sub && printf deep > sub/deep.txt"
                + " && chown -R 4321:8765 sub && chmod 0750 sub && ln -s notes.txt soft.txt");
            int backup = backups.backupNow(app);
            String held = volumeListing(docker, handle);
            System.out.println("BG8R 0 (" + millisSince(began) + " ms): held\n" + held);

            // 1. As a new app: its volume made empty under its own name, filled before its first start, and running.
            long started = System.nanoTime();
            InstanceBackups.Restored restored = backups.restoreToNew(backup, "bg8-vnew-" + world.tag(), null);
            world.apps().add(restored.instanceId());
            String newHandle = new InstanceService().resolve(restored.instanceId()).spec().handle();
            volumes.add(DockerInstanceRuntime.keptImageVolumeName(newHandle, "/data"));
            System.out.println("BG8R 1: new app in " + millisSince(started) + " ms");
            assertThat(BorgRepositoryJourneyTest.running(docker, newHandle)).as("step 1: it runs").isTrue();
            assertThat(volumeListing(docker, newHandle)).as("step 1: THE ASSERTION, owners and modes as held")
                .isEqualTo(held);
            assertThat(docker.exec(newHandle, List.of("cat", "/data/notes.txt", "/data/sub/deep.txt")).output())
                .as("step 1: its bytes").isEqualTo("onedeep");

            // 2. Hostile manifests in archives of Hohenheim's name form no row made: refused, nothing made. The new
            //    app goes first: the server holds the memory of two apps, and a refusal must be the manifest's.
            new InstanceService().destroy(restored.instanceId(), UnfinishedDestroys.Policy.REQUESTED);
            world.apps().remove(Integer.valueOf(restored.instanceId()));
            Map<String, Object> manifest = new LinkedHashMap<>(RawValues.map(new Dry().parse(
                BorgRepositoryJourneyTest.borg(world.path(), world.passphrase(), "extract", "--stdout",
                    BorgHelper.ARCHIVE_PREFIX + remoteKey(backup), BackupManifest.BORG_MANIFEST_PATH).output())));
            Map<String, Object> own = RawValues.map(RawValues.list(manifest.get("volumes")).getFirst());
            Map<String, Object> outOfRange = new LinkedHashMap<>(own);
            outOfRange.put("file", "2");
            Map<String, Object> extra = new LinkedHashMap<>(own);
            extra.put("name", "bg8extra");
            extra.put("path", "/extra");
            extra.put("file", "2");
            Map<String, List<Object>> hostile = new LinkedHashMap<>();
            hostile.put("borg_restore_manifest_refused", List.of(outOfRange));
            hostile.put("borg_restore_volumes_differ", List.of(own, extra));
            int serial = 992000;
            Map<String, String> names = new LinkedHashMap<>();
            for (Map.Entry<String, List<Object>> each : hostile.entrySet()) {
                Map<String, Object> told = new LinkedHashMap<>(manifest);
                told.put("volumes", each.getValue());
                String name = "hohenheim-" + ControllerIdentity.token() + "-AP" + (++serial) + "-20261201T000000Z-"
                    + serial;
                names.put(each.getKey(), name);
                plant(BorgRepositoryJourneyTest.server(), world, name, new Dry().toJson(told), "volumes",
                    "mkdir -p volumes/1 volumes/2 && printf x > volumes/1/x && printf y > volumes/2/y");
            }
            BorgBackups.read(Objects.requireNonNull(BorgRepositoryJourneyTest.named(world.name())));
            long apps = Models.get(InstanceModel.class).find().noCache().count();
            for (Map.Entry<String, String> each : names.entrySet()) {
                Throwable refused = catchThrowable(() -> backups.restoreToNew(row(each.getValue())
                    .get(InstanceBackupModel.ID), "bg8-vhostile-" + world.tag(), null));
                System.out.println("BG8R 3 " + each.getKey() + ": " + BorgRepositoryJourneyTest.refusalWords(operator,
                    refused));
                assertThat(refused instanceof Violations told ? told.all().getFirst().message().key()
                    : String.valueOf(refused)).as("step 2: THE ASSERTION, refused").isEqualTo(each.getKey());
            }
            assertThat(Models.get(InstanceModel.class).find().noCache().count()).as("step 2: nothing made")
                .isEqualTo(apps);

            // 3. In place: what is said before; a file changed and one added after the backup are as held again,
            //    every entry as the backup's, the app running, no volume filled beside it and no copy left.
            String volume = volumes.getFirst();
            volumes.add(volume + "-unpack-bk" + backup);
            volumes.add(volume + "-kept-bk" + backup);
            Row heldRow = Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(backup));
            assertThat(operator.text(Objects.requireNonNull(InstanceBackups.restoreInPlaceWords(heldRow))))
                .as("step 3: said before").contains(appName + " stands stopped only while they are swapped");
            assertThat(operator.text(Objects.requireNonNull(InstanceBackups.inPlaceStepOf(heldRow))))
                .as("step 3: its step").isEqualTo("Back up the app, fill its Docker volumes beside it, then swap them"
                    + " while it stands stopped");
            BorgRepositoryJourneyTest.inVolume(docker, handle, "cd /data && printf changed > notes.txt"
                + " && printf added > added.txt");
            started = System.nanoTime();
            InstanceBackups.InPlace inPlace = backups.restoreInPlace(backup, () -> { });
            System.out.println("BG8R 3: in place in " + millisSince(started) + " ms");
            assertThat(BorgRepositoryJourneyTest.running(docker, handle)).as("step 3: it runs").isTrue();
            assertThat(volumeListing(docker, handle)).as("step 3: THE ASSERTION, every entry as held").isEqualTo(held);
            assertThat(docker.exec(handle, List.of("cat", "/data/notes.txt", "/data/sub/deep.txt")).output())
                .as("step 3: its bytes").isEqualTo("onedeep");
            assertThat(List.of(inPlace.proven(), inPlace.unconfirmed())).as("step 3: its start established")
                .isEqualTo(List.of(true, List.of()));
            assertThat(volumesOf(docker, volume)).as("step 3: nothing beside, no copy").containsExactly(volume);

            // 4. A backup the app cannot start on (a dump redis refuses to load): swapped in, the start not seen
            //    running, so the old contents are put back and it runs as before, nothing beside and no copy left.
            String broken = "hohenheim-" + ControllerIdentity.token() + "-"
                + RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(app)) + "-20261201T000000Z-993001";
            plant(BorgRepositoryJourneyTest.server(), world, broken, new Dry().toJson(manifest), "volumes",
                "mkdir -p volumes/1 && printf garbage > volumes/1/dump.rdb && printf bad > volumes/1/notes.txt");
            BorgBackups.read(Objects.requireNonNull(BorgRepositoryJourneyTest.named(world.name())));
            int brokenId = row(broken).get(InstanceBackupModel.ID);
            volumes.add(volume + "-unpack-bk" + brokenId);
            volumes.add(volume + "-kept-bk" + brokenId);
            started = System.nanoTime();
            Throwable undone = catchThrowable(() -> backups.restoreInPlace(brokenId, () -> { }));
            System.out.println("BG8R 4 (" + millisSince(started) + " ms): " + BorgRepositoryJourneyTest.refusalWords(
                operator, undone));
            assertThat(undone instanceof Violations told ? told.all().getFirst().message().key()
                : String.valueOf(undone)).as("step 4: undone").isEqualTo("instance_restore_undone");
            assertThat(BorgRepositoryJourneyTest.running(docker, handle)).as("step 4: it runs again").isTrue();
            assertThat(volumeListing(docker, handle)).as("step 4: THE ASSERTION, its old contents back")
                .isEqualTo(held);
            assertThat(volumesOf(docker, volume)).as("step 4: nothing beside, no copy").containsExactly(volume);

            // 5. Cut off after it handed the app back, its restore journal unreadable (a line no reader knows): the boot
            //    settle keeps the copy of its volume, which may hold the only old contents, and the app's read names
            //    it kept, its outcome not established.
            String copy = volume + "-kept-bk994001";
            volumes.add(copy);
            docker.createVolume(copy, new InstanceService().resolve(app).spec().ownerLabels());
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(app))
                .assign(InstanceModel.RESTORE_SETTLED, InstanceModel.STATUS_STOPPED)
                .assign(InstanceModel.RESTORE_RESTART, true)
                .assign(InstanceModel.RESTORE_BACKUP_ID, backup)
                .assign(InstanceModel.RESTORE_PUT_BACK, false)
                .assign(InstanceModel.RESTORE_MADE, "copy_volume " + copy + "\nvolume_copy " + volume + " " + copy
                    + "\nswapping " + volume + "\nswapped " + volume + "\ngarbled by a cut-off write")
                .assign(InstanceModel.UPDATED_AT, Instant.parse("2020-01-01T00:00:00Z")).bypassBehaviours().updateAll();
            InstanceService.recoverInterrupted();
            assertThat(volumesOf(docker, volume)).as("step 5: THE ASSERTION, the copy kept").containsExactly(volume,
                copy);
            URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
            McpHttpSession admin = McpCalls.presetSession(Objects.requireNonNull(McpHostServers.routed(
                HohenheimMcpModule.SERVER_NAME)), endpoint, TenantConduits.operatorUser().get(UserModel.ID),
                "Test Admin");
            String code = RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(app));
            String read = admin.call("read", Map.of("codes", List.of(code))).text();
            System.out.println("BG8R 5: " + read);
            assertThat(read).as("step 5: its read names it kept, the outcome unknown")
                .contains("whose outcome could not be established").contains(copy);

            // 6. Removed through the tool while a container still holds it: refused, the copy and its line stay in the
            //    read; once nothing holds it the same call removes it, and the read names it no more.
            String holder = docker.createContainer("bg8-hold-" + world.tag(), Map.of("Image", "redis:7-alpine",
                "HostConfig", Map.of("Mounts", List.of(Map.of("Type", "volume", "Source", copy, "Target", "/held")))),
                ContainerHardening.STRICT);
            McpHttpSession.Answer inUse = admin.call("delete", Map.of("code", code, "old_volumes", true));
            System.out.println("BG8R 6 held: " + inUse.text());
            docker.removeContainer(holder, true);
            assertThat(List.of(inUse.error(), inUse.text().contains(copy))).as("step 6: refused, naming it")
                .isEqualTo(List.of(true, true));
            assertThat(admin.call("read", Map.of("codes", List.of(code))).text()).as("step 6: THE ASSERTION, still read")
                .contains("whose outcome could not be established").contains(copy);
            McpHttpSession.Answer dropped = admin.call("delete", Map.of("code", code, "old_volumes", true));
            assertThat(dropped.error()).as("step 6: removed: " + dropped.text()).isFalse();
            assertThat(volumesOf(docker, volume)).as("step 6: gone").containsExactly(volume);
            assertThat(admin.call("read", Map.of("codes", List.of(code))).text()).as("step 6: the read quiet")
                .doesNotContain(copy);

            // 7. A leftover on record whose volume went behind Hohenheim's back: the daemon answers it does not
            //    exist, so the same call takes it off the record as gone, and the read names it no more.
            String vanished = volume + "-kept-bk996001";
            volumes.add(vanished);
            docker.createVolume(vanished, new InstanceService().resolve(app).spec().ownerLabels());
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(app))
                .assign(InstanceModel.RESTORE_MADE, "left_stuck copy_volume " + vanished).bypassBehaviours()
                .updateAll();
            assertThat(admin.call("read", Map.of("codes", List.of(code))).text()).as("step 7: named before")
                .contains(vanished);
            docker.removeVolume(vanished, true);
            McpHttpSession.Answer goneAnswer = admin.call("delete", Map.of("code", code, "old_volumes", true));
            assertThat(goneAnswer.error()).as("step 7: THE ASSERTION, removed: " + goneAnswer.text()).isFalse();
            assertThat(admin.call("read", Map.of("codes", List.of(code))).text()).as("step 7: the read quiet")
                .doesNotContain(vanished);

            // 8. Deleted WITH its data while a restore left a kept copy and a volume filled beside: they go with its
            //    data through the same remover, and no volume of it is left on the daemon.
            String keptCopy = volume + "-kept-bk997001";
            String filledBeside = volume + "-unpack-bk997001";
            volumes.add(keptCopy);
            volumes.add(filledBeside);
            docker.createVolume(keptCopy, new InstanceService().resolve(app).spec().ownerLabels());
            docker.createVolume(filledBeside, new InstanceService().resolve(app).spec().ownerLabels());
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(app))
                .assign(InstanceModel.RESTORE_MADE, "left_kept copy_volume " + keptCopy
                    + "\nleft_stuck beside_volume " + filledBeside).bypassBehaviours().updateAll();
            assertThat(volumesOf(docker, volume)).as("step 8: planted").containsExactly(volume, keptCopy,
                filledBeside);
            List<String> removedData = new InstanceService().destroyWithData(app);
            world.apps().remove(Integer.valueOf(app));
            System.out.println("BG8R 8: " + removedData);
            assertThat(volumesOf(docker, volume)).as("step 8: THE ASSERTION, no volume of it left").isEmpty();
            assertThat(removedData).as("step 8: what it removed names them").contains(keptCopy, filledBeside);
            System.out.println("BG8C COST anAppsDockerVolumesComeBackAsANewApp: " + millisSince(began) + " ms");
        } finally {
            BorgRepositoryJourneyTest.detach(world);
            for (String volume : volumes) {
                try {
                    docker.removeVolume(volume, true);
                } catch (IOException gone) {
                    System.out.println("BG8R CLEANUP: " + volume + " " + gone.getMessage());
                }
            }
        }
    }

    /** @return the daemon's volumes whose names start with {@code volume}'s, sorted */
    private static @NonNull List<String> volumesOf(@NonNull DockerClient docker, @NonNull String volume)
            throws IOException {
        return docker.volumeSizes().keySet().stream().filter(name -> name.startsWith(volume)).sorted().toList();
    }

    /** @return each entry of the container's /data with its mode, owners and kind, sorted, redis's own dump left out */
    private static @NonNull String volumeListing(@NonNull DockerClient docker, @NonNull String handle)
            throws IOException {
        DockerClient.ExecResult listed = docker.exec(handle, List.of("sh", "-c",
            "cd /data && find . ! -name dump.rdb -exec stat -c '%n %a %u %g %F %s' {} +"));
        if (listed.exitCode() != 0) {
            throw new IOException("the volume of " + handle + " could not be listed: " + listed.output());
        }
        return sorted(listed.output());
    }

    /** @return what the command printed in the app's container, which must exit 0 */
    static @NonNull String inApp(int app, @NonNull String script) throws IOException {
        String handle = new InstanceService().resolve(app).spec().handle();
        DockerClient.ExecResult result = new HostService().clientFor(SERVER).exec(handle,
            List.of("sh", "-c", script));
        if (result.exitCode() != 0) {
            throw new IOException(script + " exited " + result.exitCode() + ": " + result.output());
        }
        return result.stdout().strip();
    }

    /** @return each entry of a folder of the app: path, owner and group by number, mode, mtime, type, link target */
    static @NonNull String folderListing(int app, @NonNull String folder) throws IOException {
        return sorted(inApp(app, "cd /" + folder + " && find . -mindepth 1 | while read -r f; do printf '%s %s\\n'"
            + " \"$(stat -c '%n %u %g %a %Y %F' \"$f\")\" \"$(readlink \"$f\" || true)\"; done"));
    }

    /** @return a file's permission bits, set-id bits included, in octal, then its owner and group by number */
    private static @NonNull String modeAndOwners(@NonNull Path file) throws IOException {
        return Integer.toOctalString((Integer) Files.getAttribute(file, "unix:mode") & 07777) + " "
            + Files.getAttribute(file, "unix:uid") + ":" + Files.getAttribute(file, "unix:gid");
    }

    /** @return the lines, each stripped, in order */
    private static @NonNull String sorted(@NonNull String lines) {
        List<String> each = new ArrayList<>();
        for (String line : lines.split("\n")) {
            each.add(line.strip());
        }
        each.sort(null);
        return String.join("\n", each);
    }

    /** @return the same, as Borg lists the folder {@code data} in the archive */
    private static @NonNull String archiveListing(BorgRepositoryJourneyTest.@NonNull Attached world,
                                                  @NonNull String archive) throws IOException {
        return archiveListing(world, archive, "data/data");
    }

    /** @return the same, as Borg lists the entries below {@code under} in the archive, relative to it */
    static @NonNull String archiveListing(BorgRepositoryJourneyTest.@NonNull Attached world, @NonNull String archive,
                                          @NonNull String under) throws IOException {
        String listed = BorgRepositoryJourneyTest.borg(world.path(), world.passphrase(), "list", "--format",
            "{path}\t{uid}\t{gid}\t{mode}\t{mtime:%s}\t{type}\t{source}{NL}", BorgHelper.ARCHIVE_PREFIX + archive,
            under).output();
        List<String> lines = new ArrayList<>();
        for (String line : listed.split("\n")) {
            String[] parts = line.split("\t", -1);
            if (parts.length < 7 || parts[0].equals(under)) {
                continue;
            }
            String type = switch (parts[5]) {
                case "d" -> "directory";
                case "l" -> "symbolic link";
                default -> "regular file";
            };
            lines.add("./" + parts[0].substring(under.length() + 1) + " " + parts[1] + " " + parts[2] + " "
                + modeBits(parts[3]) + " " + parts[4] + " " + type + " " + ("l".equals(parts[5]) ? parts[6] : ""));
        }
        return sorted(String.join("\n", lines));
    }

    /** @return the permission bits of {@code ls}'s mode text ({@code -rw-r-----}) in octal digits */
    private static String modeBits(@NonNull String mode) {
        int bits = 0;
        for (int at = 1; at < 10; at++) {
            bits = bits * 2 + (mode.charAt(at) == '-' ? 0 : 1);
        }
        return Integer.toOctalString(bits);
    }

    /** @return the helper fetching a folder of the app now, once one runs */
    private static @NonNull String fetching(int app) throws IOException {
        for (Object entry : new HostService().clientFor(SERVER).listContainers(false)) {
            if (entry instanceof Map<?, ?> summary && summary.get("Labels") instanceof Map<?, ?> labels
                    && String.valueOf(app).equals(labels.get(BorgHelper.RESTORE_LABEL))
                    && summary.get("Names") instanceof List<?> named && !named.isEmpty()) {
                return String.valueOf(named.getFirst()).replaceFirst("^/", "");
            }
        }
        throw new IOException("no helper fetches a folder of app " + app + " yet");
    }

    /** @return the manifest with its one kept folder renamed and its size said as {@code size} */
    private static @NonNull String hostileManifest(@NonNull Map<String, Object> manifest, @NonNull String name,
                                                   long size) {
        Map<String, Object> copy = new LinkedHashMap<>(manifest);
        List<Object> volumes = new ArrayList<>();
        for (Object each : RawValues.list(manifest.get("host_volumes"))) {
            Map<String, Object> volume = new LinkedHashMap<>(RawValues.map(each));
            if ("data".equals(volume.get("name"))) {
                volume.put("name", name);
                volume.put("file", name);
                volume.put("size", size);
            }
            volumes.add(volume);
        }
        copy.put("host_volumes", volumes);
        return new Dry().toJson(copy);
    }

    /** @return the manifest naming its first kept folder twice */
    private static @NonNull String twice(@NonNull Map<String, Object> manifest) {
        Map<String, Object> copy = new LinkedHashMap<>(manifest);
        List<Object> volumes = new ArrayList<>(RawValues.list(manifest.get("host_volumes")));
        volumes.add(volumes.getFirst());
        copy.put("host_volumes", volumes);
        return new Dry().toJson(copy);
    }

    /** Makes an archive of that name on the repository's own server: the manifest given and a small data folder. */
    private static void plant(@NonNull BorgServer repositories, BorgRepositoryJourneyTest.@NonNull Attached world,
                              @NonNull String name, @NonNull String manifest) throws IOException {
        plant(repositories, world, name, manifest, "data", "mkdir -p data/data data/logs && head -c 2097152"
            + " /dev/urandom > data/data/big.bin && printf x > data/logs/app.log");
    }

    /**
     * Makes an archive of that name on the repository's own server: the manifest given and the folder {@code top},
     * which the shell line {@code fill} makes in the archive's root.
     */
    private static void plant(@NonNull BorgServer repositories, BorgRepositoryJourneyTest.@NonNull Attached world,
                              @NonNull String name, @NonNull String manifest, @NonNull String top,
                              @NonNull String fill) throws IOException {
        repositories.exec("sh", "-c", "set -e; rm -rf /tmp/bg3 && mkdir -p /tmp/bg3/hohenheim && cd /tmp/bg3"
            + " && printf '%s' \"$1\" > hohenheim/manifest.json && " + fill
            + " && BORG_PASSPHRASE=\"$2\" BORG_UNKNOWN_UNENCRYPTED_REPO_ACCESS_IS_OK=yes"
            + " /usr/local/bin/borg create \"$3::$4\" hohenheim " + top, "plant", manifest, world.passphrase(),
            world.path(), name);
    }

    /**
     * Makes an archive of that name on the repository's own server from {@code source}'s files, its manifest replaced
     * by the one given, cut as a machine's archive is.
     */
    private static void plantMachine(@NonNull BorgServer repositories, BorgRepositoryJourneyTest.@NonNull Attached world,
                                     @NonNull String source, @NonNull String name, @NonNull String manifest)
            throws IOException {
        repositories.exec("sh", "-c", "set -e; rm -rf /tmp/bg8m && mkdir -p /tmp/bg8m && cd /tmp/bg8m"
            + " && export BORG_PASSPHRASE=\"$2\" BORG_UNKNOWN_UNENCRYPTED_REPO_ACCESS_IS_OK=yes"
            + " && /usr/local/bin/borg extract --sparse \"$3::$5\" && chmod u+w hohenheim/manifest.json"
            + " && printf '%s' \"$1\" > hohenheim/manifest.json && /usr/local/bin/borg create --sparse"
            + " --chunker-params " + BorgBackups.MACHINE_CHUNKER + " \"$3::$4\" hohenheim guest"
            + " $(ls -d disks 2>/dev/null || true) && cd / && rm -rf /tmp/bg8m", "plant", manifest,
            world.passphrase(), world.path(), name, source);
    }

    static @NonNull String remoteKey(int backupId) {
        return String.valueOf((Object) Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(backupId))
            .get(InstanceBackupModel.REMOTE_KEY));
    }

    private static @NonNull Row row(@NonNull String archive) {
        return Objects.requireNonNull(Models.get(InstanceBackupModel.class).find().noCache()
            .where(InstanceBackupModel.REMOTE_KEY.eq(archive)).first(), "a row of " + archive);
    }

    /**
     * One entry of a planted tar: a directory ({@code 5}), a file ({@code 0}) or the character device 1:3
     * ({@code 3}), with its permission bits and owners by number.
     */
    private record TarItem(@NonNull String name, char type, int mode, int uid, int gid, @NonNull String content) {
    }

    /**
     * Makes an archive of that name on the repository's own server from a tar written here (no capability is needed
     * for a device or a foreign owner: the tar is imported): the manifest given, a data folder holding the items
     * given, and a logs folder.
     */
    private static void plantTar(@NonNull BorgServer repositories, BorgRepositoryJourneyTest.@NonNull Attached world,
                                 @NonNull String name, @NonNull String manifest, @NonNull List<TarItem> items)
            throws IOException {
        ByteArrayOutputStream tar = new ByteArrayOutputStream();
        List<TarItem> all = new ArrayList<>(List.of(new TarItem("hohenheim/", '5', 0755, 0, 0, ""),
            new TarItem("hohenheim/manifest.json", '0', 0644, 0, 0, manifest),
            new TarItem("data/", '5', 0755, 0, 0, ""), new TarItem("data/data/", '5', 0755, 0, 0, ""),
            new TarItem("data/logs/", '5', 0755, 0, 0, ""), new TarItem("data/logs/app.log", '0', 0644, 0, 0, "x")));
        all.addAll(items);
        for (TarItem item : all) {
            tarEntry(tar, item);
        }
        tar.write(new byte[1024], 0, 1024);
        repositories.exec("sh", "-c", "set -e; printf '%s' \"$1\" | base64 -d > /tmp/bg3.tar"
            + " && BORG_PASSPHRASE=\"$2\" /usr/local/bin/borg import-tar \"$3::$4\" /tmp/bg3.tar && rm /tmp/bg3.tar",
            "plant", Base64.getEncoder().encodeToString(tar.toByteArray()), world.passphrase(), world.path(), name);
    }

    /** Writes one ustar entry. */
    private static void tarEntry(@NonNull ByteArrayOutputStream tar, @NonNull TarItem item) {
        byte[] content = item.content().getBytes(StandardCharsets.UTF_8);
        char type = item.type();
        byte[] header = new byte[512];
        byte[] named = item.name().getBytes(StandardCharsets.UTF_8);
        System.arraycopy(named, 0, header, 0, named.length);
        octal(header, 100, 8, item.mode());
        octal(header, 108, 8, item.uid());
        octal(header, 116, 8, item.gid());
        octal(header, 124, 12, content.length);
        octal(header, 136, 12, 1764547200L);
        header[156] = (byte) type;
        System.arraycopy("ustar\00000".getBytes(StandardCharsets.US_ASCII), 0, header, 257, 8);
        octal(header, 329, 8, type == '3' ? 1 : 0);
        octal(header, 337, 8, type == '3' ? 3 : 0);
        Arrays.fill(header, 148, 156, (byte) ' ');
        long sum = 0;
        for (byte each : header) {
            sum += each & 0xff;
        }
        byte[] checksum = String.format("%06o\0 ", sum).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(checksum, 0, header, 148, 8);
        tar.write(header, 0, 512);
        tar.write(content, 0, content.length);
        int pad = (512 - content.length % 512) % 512;
        tar.write(new byte[pad], 0, pad);
    }

    /** Writes {@code value} as a tar header's octal field of {@code length} bytes, its last a NUL. */
    private static void octal(byte @NonNull [] header, int at, int length, long value) {
        byte[] digits = String.format("%0" + (length - 1) + "o", value).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(digits, 0, header, at, length - 1);
        header[at + length - 1] = 0;
    }
}
