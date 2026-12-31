package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.backup.borg.BorgImage;
import be.elevenways.hohenheim.server.backup.borg.BorgPlaceServe;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.sftp.server.SshHost;
import be.elevenways.zenit.sftp.server.SshHostConfig;
import be.elevenways.zenit.sftp.server.SshHostKey;
import be.elevenways.zenit.sftp.server.SshOfferedKey;
import be.elevenways.zenit.sftp.server.SshPeer;
import be.elevenways.zenit.sftp.server.SshProgram;
import be.elevenways.zenit.sftp.server.SshRequest;
import be.elevenways.zenit.sftp.server.SshService;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A computer backing up into a place here, on this machine's real daemon: its own Borg and OpenSSH in a container of
 * the Borg image, through the SSH server of our own, to {@code borg serve} in a helper container.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@Tag("slow") // live lane: needs a Docker socket
class BorgPlaceServeLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final int PLACE = 990_304;
    private static final long MB = 1024 * 1024;

    @TempDir(cleanup = CleanupMode.ON_SUCCESS)
    Path work;

    private final BlockingQueue<BorgPlaceServe.Received> seen = new LinkedBlockingQueue<>();
    private long limitMb = 40;
    private @Nullable String repositoryId;
    private String image;
    private int port;

    @Test
    void aComputerAddsBackupsAndCanNeitherRemoveOneForGoodNorPassItsLimitNorBeginAgain() throws Exception {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.isWritable(Path.of(DockerClient.DEFAULT_SOCKET)),
            "no Docker socket here");
        // Built from the packaged context by the daemon itself: Hohenheim's own builder wants an admitted server.
        this.image = BorgImage.reference();
        Ran built = run(List.of("docker", "build", "-q", "-t", this.image, "images/borg"));
        assertThat(built.code()).as("the Borg image: " + built.said()).isZero();
        String root = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.VOLUME_ROOT);
        Path places = Files.createDirectories(this.work.resolve("places"));
        Path folder = Files.createDirectories(places.resolve(PLACE + "/backups"));
        Path home = Files.createDirectories(this.work.resolve("home"));
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, places.toString());
        SshHost host = SshHost.on(new SshHostConfig("127.0.0.1", 0, null, 10, 1, SshHostConfig.FILE_BUFFER, 3,
                Duration.ofSeconds(30), Duration.ofMinutes(10)))
            .hostKey(SshHostKey.ofFile(this.work.resolve("host_key"))).service(new Places(folder)).start();
        this.port = host.port();
        try {
            assertThat(this.computer("ssh-keygen -q -t ed25519 -N '' -f ~/key").code()).as("the key is made").isZero();

            // 1. The first backup begins the place and arrives whole; Hohenheim saw its Borg id and its size.
            this.computer("mkdir ~/files && head -c 12000000 /dev/urandom > ~/files/photos");
            assertThat(this.computer("borg init -e repokey $R")).as("step 1: the place is begun")
                .satisfies(ran -> assertThat(ran.code()).as(ran.said()).isZero());
            BorgPlaceServe.Received begun = this.next();
            assertThat(begun.repositoryId()).as("step 1: its Borg id").matches("[0-9a-f]{64}");
            this.repositoryId = begun.repositoryId();
            this.backUp("one", 0);
            BorgPlaceServe.Received first = this.next();
            assertThat(first.exitCode()).as("step 1: Borg ended well").isZero();
            assertThat(first.bytes()).as("step 1: its size").isBetween(12 * 1_000_000L, 14 * 1_000_000L);

            // 2. A second one adds only what changed.
            this.computer("echo changed > ~/files/note");
            this.backUp("two", 0);
            assertThat(this.next().bytes() - first.bytes()).as("step 2: only the change").isBetween(1L, MB);

            // 3. A removal, its compact too, is taken and frees nothing.
            assertThat(this.computer("borg delete $R::one && borg delete $R::two && borg compact $R").code())
                .as("step 3: the computer's own removal").isZero();
            for (int connection = 0; connection < 3; connection++) {
                assertThat(this.next().bytes()).as("step 3: nothing is freed").isGreaterThan(first.bytes());
            }

            // 4. Past the limit a backup is refused by Borg, what is there stays; a raised limit lets the next through.
            this.backUp("kept", 0);
            this.next();
            this.computer("head -c 60000000 /dev/urandom > ~/files/film");
            Ran over = this.computer("borg create $R::film ~/files");
            assertThat(over.code()).as("step 4: over its limit; " + over.said()).isEqualTo(20);
            this.next();
            assertThat(this.computer("borg list --short $R").said()).as("step 4: what is there is readable")
                .contains("kept").doesNotContain("film");
            this.next();
            this.limitMb = 400;
            this.backUp("film", 0);
            this.next();

            // 5. A computer that vanishes in its backup leaves no helper and no lock: the next one goes through.
            this.computer("head -c 150000000 /dev/urandom > ~/files/video");
            Process vanishing = this.start("vanishing", "borg create $R::video ~/files");
            for (int look = 0; look < 60 && this.sizeOf(folder) < 110 * MB; look++) {
                Pace.sleep(Duration.ofMillis(200));
            }
            run(List.of("docker", "kill", "bg-place-vanishing"));
            vanishing.waitFor(30, TimeUnit.SECONDS);
            this.next();
            // The computer's OWN cache lock: a real one's Borg sees that its process is dead; here each run is a
            // container whose process numbers begin again, so it cannot.
            this.computer("rm -rf ~/.cache/borg/*/lock.*");
            long begin = System.nanoTime();
            this.backUp("video", 0);
            System.out.println("BORG PLACE: 150 MB in " + (System.nanoTime() - begin) / 1_000_000 + " ms");
            this.next();
            assertThat(run(List.of("docker", "ps", "-aq", "--filter", "label=hohenheim.borg-place=" + PLACE)).said())
                .as("step 5: no helper is left").isBlank();

            // 6. Asked for anything else than Borg's own talk, it is Borg that answers, on this place alone.
            assertThat(this.computer("ssh $SSH -p $P backup@127.0.0.1 'cat /etc/passwd' </dev/null").said())
                .as("step 6: no command of the computer's runs").doesNotContain("root:");
            this.next();

            // 7. An emptied place is refused, for a new beginning too, and stays as it is.
            run(List.of("docker", "run", "--rm", "--network", "none", "-v", folder + ":/place", "--entrypoint", "mv",
                this.image, "/place/backups", "/place/away"));
            assertThat(this.computer("borg create $R::again ~/files/note").code()).as("step 7: refused").isNotZero();
            assertThat(this.computer("borg init -e repokey $R").code()).as("step 7: nor begun again").isNotZero();
            assertThat(folder.resolve("backups")).as("step 7: nothing was made").doesNotExist();
        } finally {
            host.stop();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, root);
            // The helper's root wrote these files, so a container of the same root takes them away.
            run(List.of("docker", "run", "--rm", "--network", "none", "-v", this.work + ":/work", "--entrypoint",
                "rm", this.image, "-rf", "/work/places", "/work/home"));
        }
    }

    /** The one service: a computer's key opens the one place. */
    private final class Places implements SshService {

        private final Path folder;

        Places(@NonNull Path folder) {
            this.folder = folder;
        }

        @Override
        public boolean claims(@NonNull String loginName) {
            return "backup".equals(loginName);
        }

        @Override
        public boolean password(@NonNull SshPeer peer, @NonNull String loginName, @NonNull String password) {
            return false;
        }

        @Override
        public boolean key(@NonNull SshPeer peer, @NonNull String loginName, @NonNull SshOfferedKey key) {
            return true;
        }

        @Override
        public boolean signedIn(@NonNull SshPeer peer) {
            return true;
        }

        @Override
        public @Nullable SshProgram open(@NonNull SshPeer peer, @NonNull SshRequest request) {
            return !(request instanceof SshRequest.Command) ? null : new BorgPlaceServe(new BorgPlaceServe.Place(PLACE,
                HostModel.LOCAL_HOST_NAME, this.folder.toString(), BorgPlaceServeLiveTest.this.limitMb,
                BorgPlaceServeLiveTest.this.repositoryId), BorgPlaceServeLiveTest.this.seen::add);
        }
    }

    private record Ran(int code, @NonNull String said) {
    }

    private void backUp(@NonNull String name, int code) throws Exception {
        Ran ran = this.computer("borg create --lock-wait 5 $R::" + name + " ~/files");
        assertThat(ran.code()).as("backup " + name + ": " + ran.said()).isEqualTo(code);
    }

    private BorgPlaceServe.@NonNull Received next() throws InterruptedException {
        BorgPlaceServe.Received received = this.seen.poll(60, TimeUnit.SECONDS);
        assertThat(received).as("Hohenheim saw the connection").isNotNull();
        return received;
    }

    private @NonNull Ran computer(@NonNull String script) throws Exception {
        Process process = this.start("computer", script);
        String said = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Ran(process.waitFor(), said);
    }

    /** Starts a script on "the computer": a container that knows its own home and the way to the SSH port. */
    private @NonNull Process start(@NonNull String name, @NonNull String script) throws IOException {
        String ssh = "-i /home/me/key -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o LogLevel=ERROR";
        List<String> command = new ArrayList<>(List.of("docker", "run", "--rm", "--name", "bg-place-" + name,
            "--network", "host", "-v", this.work.resolve("home") + ":/home/me", "-e", "HOME=/home/me",
            "-e", "BORG_BASE_DIR=/home/me", "-e", "BORG_PASSPHRASE=a phrase of this test", "-e",
            "BORG_EXIT_CODES=modern", "-e", "BORG_DELETE_I_KNOW_WHAT_I_AM_DOING=YES", "-e", "SSH=" + ssh, "-e",
            "P=" + this.port, "-e", "BORG_RSH=ssh " + ssh, "-e",
            "R=ssh://backup@127.0.0.1:" + this.port + "/./backups", "--entrypoint", "/bin/sh", this.image, "-c", script));
        return new ProcessBuilder(command).redirectErrorStream(true).start();
    }

    private static @NonNull Ran run(@NonNull List<String> command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String said = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Ran(process.waitFor(), said);
    }

    /** @return what the place holds, as the daemon's root sees it */
    private long sizeOf(@NonNull Path folder) {
        try {
            return Long.parseLong(run(List.of("docker", "run", "--rm", "--network", "none", "-v", folder + ":/place:ro",
                "--entrypoint", "sh", this.image, "-c", "du -sb /place | cut -f1")).said().strip());
        } catch (Exception unread) {
            return 0;
        }
    }
}
