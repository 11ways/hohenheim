package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.hohenheim.server.host.pool.JoinedPoolType;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.SftpTestClient;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.protoblast.server.process.Termination;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.ApiKeyService;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A shared folder opened over SFTP on real kernel code: one throwaway Incus virtual machine on the test server holding
 * a Btrfs storage area and two Btrfs drives joined as a pool of drives as they are, the REAL helper installed into it
 * by install-host.sh, Hohenheim's own SFTP server in this JVM reaching the machine's folders through the helper's
 * files arm over the machine's shell; a person given read and write uploads into both folders, the files land on disk
 * as an app's writes land, and an app's Docker container reads them at once. One file of 1 GiB is uploaded and
 * downloaded through SFTP and copied plainly on the same disk, the seconds of each printed.
 *
 * AIDEV-NOTE: the machine and its volumes are named {@code s1-<random>} and deleted at the end, also when a step fails.
 * The drives are sparse; the two pool drives are 20 GiB so the join's 15 GiB minimum free room still takes new files.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class FolderSftpLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** The drives, by their device name in the machine: the Btrfs area's, then the pool's two. */
    private static final List<String> DRIVES = List.of("b1", "j1", "j2");

    private static final String MUSIC = "/srv/hoh-volumes/shared/music";
    private static final String TARDIS = "/srv/pool/tardis/shared/tardis";
    private static final long GIB = 1L << 30;

    private static LiveIncusHost daystrom;
    private static String vm;
    private static final List<String> SECONDS = new ArrayList<>();

    @Test
    void aFolderOpenedOverSftpTakesFilesAsAnAppsWriteOnRealKernelCode() throws Exception {
        daystrom = LiveIncusHost.requirePrimary();
        vm = "s1-" + UUID.randomUUID().toString().substring(0, 8);
        for (String drive : DRIVES) {
            daystrom.hostCommand(120, "incus", "storage", "volume", "create", "default", vm + "-" + drive,
                "--type=block", "size=" + ("b1".equals(drive) ? "8GiB" : "20GiB"));
        }
        daystrom.hostCommand(900, "incus", "init", "images:debian/13", vm, "--vm", "-c", "limits.cpu=2", "-c",
            "limits.memory=1GiB", "-c", "security.secureboot=false");
        for (String drive : DRIVES) {
            daystrom.hostCommand(120, "incus", "storage", "volume", "attach", "default", vm + "-" + drive, vm, drive);
        }
        daystrom.hostCommand(120, "incus", "start", vm);
        daystrom.hostCommand(330, "timeout", "300", "incus", "wait", vm, "agent", "--interval", "2");
        in("apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends"
            + " btrfs-progs gdisk sudo acl attr e2fsprogs curl ca-certificates docker.io docker-cli fuse3 >/dev/null"
            + " && docker pull -q alpine:3.21 >/dev/null", 900);

        // 1. The Btrfs area on b1; j1 and j2 hold top folders with the groups Gobelijn's drives carry; the real
        //    installer allows the two, and mergerfs comes from its pinned release through the helper.
        in("set -e; d() { lsblk -dnr -o NAME,SERIAL | awk -v s=incus_$1 '$2 == s { print $1 }'; };"
            + " mkfs.btrfs -q -f /dev/$(d b1); mkdir -p /srv/hoh-volumes; mount /dev/$(d b1) /srv/hoh-volumes;"
            + " for n in j1 j2; do mkfs.btrfs -q -f /dev/$(d $n); m=/mnt/p/$n; mkdir -p $m; mount /dev/$(d $n) $m;"
            + " mkdir $m/videos $m/audio; chown 8001:8002 $m/videos; chmod 2775 $m/videos; chown 8001:8003 $m/audio;"
            + " chmod 2775 $m/audio; echo $n > $m/videos/on-$n.txt; umount $m; done", 120);
        HostShell.Result pushed = daystrom.hostCommandGiving(Files.readString(HostFixtures.INSTALLER), 120, "incus",
            "exec", vm, "-T", "--", "sh", "-c", HostShell.quote("cat > /root/install-host.sh"));
        assertThat(pushed.exitCode()).as("the installer pushed into the machine: " + pushed.text()).isZero();
        in("useradd --system --user-group --shell /usr/sbin/nologin hohenheim && bash /root/install-host.sh"
            + " --helper-only --volume-root /srv/hoh-volumes --pool-drive incus_j1 --pool-drive incus_j2"
            + " >/dev/null", 300);
        assertThat(in(PrivilegedHelper.throughHelper(SHELL, PrivilegedHelper.Verb.PROGRAMS_INSTALL, "mergerfs",
            "rsync", "setfattr", "getfattr", "fusermount3"), 300)).as("step 1: mergerfs from its release")
            .contains("installed mergerfs");
        lap("machine");

        HostShell.Shells before = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        HostShell.SHELLS.install(row -> row != null && vm.equals(row.get(HostModel.NAME)) ? SHELL : real.of(row));
        // The first area's root is the storage.volume_root setting (StorageAreas.first), its kind what the probe stores.
        String savedVolumeRoot = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.VOLUME_ROOT);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, "/srv/hoh-volumes");
        List<Runnable> restore = new ArrayList<>();
        try {
            Db.run(APP.database(), () -> {
                Row server = Models.get(HostModel.class).createEmptyRow();
                server.set(HostModel.NAME, vm);
                server.set(HostModel.MODE, HostModel.MODE_SSH);
                Models.get(HostModel.class).save(server);
                HostFixtures.setVolumeRootKind(server.get(HostModel.ID), HostFixtures.btrfs());
                try {
                    journey(Models.get(HostModel.class).findByName(vm), restore);
                } catch (IOException failed) {
                    throw new IllegalStateException(failed);
                }
            });
        } finally {
            HohenheimSftp.stop();
            restore.forEach(Runnable::run);
            HostShell.SHELLS.restoreInstalled(before);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, savedVolumeRoot);
        }
    }

    private static void journey(@NonNull Row server, @NonNull List<Runnable> restore) throws IOException {
        // 2. A folder on the Btrfs area and the pool of the two drives, made as an operator makes them: each its group
        //    from the machine's ledger, the pool's folder its inner group beside it.
        Row music = Models.get(SharedFolderModel.class).createEmptyRow();
        music.set(SharedFolderModel.SERVER_ID, server.get(HostModel.ID));
        music.set(SharedFolderModel.NAME, "music");
        Models.get(SharedFolderModel.class).save(music);
        music = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(server.get(HostModel.ID),
            "music"));
        int musicGroup = music.get(SharedFolderModel.GROUP_ID);
        assertThat(in("stat -c '%a %g' " + MUSIC, 30)).as("step 2: the Btrfs folder, its group")
            .isEqualTo("2775 " + musicGroup);
        DiskPools.Made made = new DiskPools().make(server, new DiskPools.Request("tardis", List.of("incus_j1",
            "incus_j2"), List.of(), JoinedPoolType.ID.getPath()), SHELL, DiskPools.Progress.NONE);
        assertThat(made.pool().get(DiskPoolModel.STATE) + "").as("step 2: the pool is made").isEqualTo("ready");
        Row tardis = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(server.get(HostModel.ID),
            "tardis"));
        assertThat(tardis.get(SharedFolderModel.GROUP_ID) + " " + tardis.get(SharedFolderModel.INNER_GROUPS))
            .as("step 2: the pool's folder, its group and its inner group").isEqualTo("8002 [8003]");
        lap("folders");

        // 3. Roel may read and write both; he signs in with his own file password over Hohenheim's SFTP.
        UUID roel = ApiSupport.user("s1-roel@live.test", "Roel");
        for (Row folder : List.of(music, tardis)) {
            RecordGrants.grant(GrantSubjectType.USER, roel, SharedFolderModel.MODEL_ID,
                (Integer) folder.get(SharedFolderModel.ID), HohenheimCapabilities.FILES_WRITE, true);
        }
        AccessContext holder = AccessContext.detached(new UserPrincipal(roel, "Roel"));
        String password = ApiKeyService.create(holder, roel, "laptop", InstanceSftpRealm.passwordScopes(holder, true),
            null).plaintext();
        int port = SftpTestClient.startServer(restore);
        String musicCode = InstanceSftpRealm.mountNameOf(FileRoot.folder(music.get(SharedFolderModel.ID)));
        String tardisCode = InstanceSftpRealm.mountNameOf(FileRoot.folder(tardis.get(SharedFolderModel.ID)));
        Path work = Files.createTempDirectory("s1-sftp");
        try (SftpTestClient client = SftpTestClient.start();
             SftpTestClient.Connection toMusic = client.signIn(port, InstanceSftpRealm.username("s1-roel@live.test",
                 musicCode), password);
             SftpTestClient.Connection toTardis = client.signIn(port, InstanceSftpRealm.username("s1-roel@live.test",
                 tardisCode), password)) {

            // 4. His uploads land as an app's writes land: the folder's group (a top folder of the pool keeps its own,
            //    its inner group, by its set-group bit), group-writable, and an app's container reads them at once.
            SftpTestClient.writeBytes(toMusic.sftp(), "/hello.txt", "hello".getBytes());
            SftpTestClient.writeBytes(toTardis.sftp(), "/hello.txt", "hello".getBytes());
            SftpTestClient.writeBytes(toTardis.sftp(), "/audio/song.flac", "la".getBytes());
            assertThat(in("stat -c '%A %g' " + MUSIC + "/hello.txt " + TARDIS + "/hello.txt " + TARDIS
                + "/audio/song.flac", 30)).as("step 4: on disk, rw-rw-r--, each in its folder's group")
                .isEqualTo("-rw-rw-r-- " + musicGroup + "\n-rw-rw-r-- 8002\n-rw-rw-r-- 8003");
            assertThat(in("docker run --rm --group-add " + musicGroup + " -v " + MUSIC + ":/m:ro -v " + TARDIS
                + ":/t:ro alpine:3.21 cat /m/hello.txt /t/audio/song.flac", 120))
                .as("step 4: an app's container reads them at once").isEqualTo("hellola");
            assertThat(SftpTestClient.names(toTardis.sftp(), "/videos")).as("step 4: he lists the drives' files")
                .contains("on-j1.txt", "on-j2.txt");
            lap("uploads");

            // 5. One file of 1 GiB into each folder: up and down through SFTP, then a plain copy of it on the same
            //    disk that copies the bytes (no shared extents).
            Path big = work.resolve("big.bin");
            writeRandom(big, GIB);
            Path back = work.resolve("back.bin");
            for (Map.Entry<String, SftpTestClient.Connection> folder : Map.of("Btrfs folder", toMusic, "pool folder",
                    toTardis).entrySet()) {
                String onDisk = folder.getValue() == toMusic ? MUSIC : TARDIS;
                long started = System.nanoTime();
                try (OutputStream out = folder.getValue().sftp().write("/big.bin");
                     InputStream in = Files.newInputStream(big)) {
                    in.transferTo(out);
                }
                SECONDS.add(folder.getKey() + " sftp upload 1 GiB: " + seconds(started) + " s");
                started = System.nanoTime();
                try (InputStream in = folder.getValue().sftp().read("/big.bin");
                     OutputStream out = Files.newOutputStream(back)) {
                    in.transferTo(out);
                }
                SECONDS.add(folder.getKey() + " sftp download 1 GiB: " + seconds(started) + " s");
                assertThat(Files.mismatch(big, back)).as("step 5: the same bytes came back").isEqualTo(-1L);
                SECONDS.add(folder.getKey() + " plain copy on the same disk: " + in("s=$(date +%s%N); cp"
                    + " --reflink=never " + onDisk + "/big.bin " + onDisk + "/big.copy && sync; e=$(date +%s%N);"
                    + " echo $(( (e - s) / 1000000 )) ms; rm -f " + onDisk + "/big.copy " + onDisk + "/big.bin", 600));
            }
            lap("speed");
        } finally {
            for (String name : List.of("big.bin", "back.bin")) {
                Files.deleteIfExists(work.resolve(name));
            }
            Files.deleteIfExists(work);
        }
        HardDeletes.row(Models.get(HostModel.class), server);
    }

    @AfterAll
    static void tearDown() {
        if (vm == null) {
            return;
        }
        System.out.println("S1 SECONDS " + vm + ": " + String.join(", ", SECONDS));
        quietly("incus", "delete", "--force", vm);
        for (String drive : DRIVES) {
            quietly("incus", "storage", "volume", "delete", "default", vm + "-" + drive);
        }
        try {
            String left = daystrom.hostCommand("incus", "list", "-f", "csv", "-c", "n") + "\n"
                + daystrom.hostCommand("incus", "storage", "volume", "list", "default", "-f", "csv", "-c", "n");
            System.out.println("S1 LEFT " + vm + ": " + (left.contains(vm) ? "SOMETHING: " + left : "nothing"));
        } catch (IOException unread) {
            System.out.println("S1 LEFT " + vm + ": not read - " + unread.getMessage());
        }
    }

    private static void writeRandom(@NonNull Path file, long bytes) throws IOException {
        Random random = new Random(1);
        byte[] block = new byte[1 << 20];
        try (OutputStream out = Files.newOutputStream(file)) {
            for (long written = 0; written < bytes; written += block.length) {
                random.nextBytes(block);
                out.write(block);
            }
        }
    }

    private static String seconds(long started) {
        return String.format("%.1f", (System.nanoTime() - started) / 1e9);
    }

    private static void lap(@NonNull String what) {
        SECONDS.add(what + " at " + Now.instant());
    }

    private static void quietly(@NonNull String... command) {
        try {
            daystrom.hostCommand(300, command);
        } catch (IOException ignored) {
            System.out.println("S1 cleanup: " + String.join(" ", command) + " - " + ignored.getMessage());
        }
    }

    /** @return what a command printed in the machine, as root; the test fails naming it when it fails */
    private static @NonNull String in(@NonNull String script, long timeoutSeconds) {
        HostShell.Result result = SHELL.run(script, timeoutSeconds);
        assertThat(result.exitCode()).as("in " + vm + ": " + script.substring(0, Math.min(160, script.length()))
            + " -> " + result.text()).isZero();
        return result.text();
    }

    /**
     * The machine's root shell through {@code incus exec} on the test server, streaming a payload both ways as the
     * process shell does: Hohenheim's HostShell seam, as the folder's files arm is reached.
     */
    private static final HostShell SHELL = new HostShell() {

        private List<String> argv(@NonNull String script) {
            return List.of("ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=10", "--", daystrom.trustTarget(),
                "incus", "exec", vm, "-T", "--", "sh", "-c", HostShell.quote(script));
        }

        @Override
        public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
            return outcome(Subprocess.of(argv(script)).stdin(new byte[0]).mergeStderr().collectStdout(1 << 20),
                timeoutSeconds, false);
        }

        @Override
        public @NonNull Result runReading(@NonNull String script, @NonNull Path target, long maxBytes,
                                          long timeoutSeconds) {
            try (OutputStream sink = Files.newOutputStream(target)) {
                return outcome(Subprocess.of(argv(script)).stdin(new byte[0]).stdoutTo(sink).stderrLimit(1 << 20),
                    timeoutSeconds, true);
            } catch (IOException failed) {
                return new Result(1, String.valueOf(failed.getMessage()));
            }
        }

        @Override
        public @NonNull Result runFeeding(@NonNull String script, @NonNull Path source, long timeoutSeconds) {
            try (InputStream input = Files.newInputStream(source)) {
                return outcome(Subprocess.of(argv(script)).stdin(input).mergeStderr().collectStdout(1 << 20),
                    timeoutSeconds, false);
            } catch (IOException failed) {
                return new Result(1, String.valueOf(failed.getMessage()));
            }
        }

        private Result outcome(@NonNull Subprocess process, long timeoutSeconds, boolean stderrText) {
            try {
                ProcessOutcome result = process.timeout(Duration.ofSeconds(timeoutSeconds + 30)).runChecked();
                if (result.termination() == Termination.TIMED_OUT) {
                    return new Result(1, "the command timed out");
                }
                return new Result(result.exitCode(), (stderrText ? result.stderr() : result.stdout()).text().trim());
            } catch (IOException failed) {
                return new Result(1, String.valueOf(failed.getMessage()));
            }
        }
    };
}
