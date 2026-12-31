package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BackupConnectionModel;
import be.elevenways.hohenheim.model.BackupPlaceModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.backup.borg.BorgImage;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackups;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackupsKind;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.protoblast.testsupport.time.Poll;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A computer backs up into its place here: a real Borg and OpenSSH, in a container that stands for the computer,
 * through Hohenheim's own SSH port to {@code borg serve} on this machine's Docker.
 */
@Tag("slow") // live lane: needs a Docker socket
class ComputerBackupsLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final long MB = 1024 * 1024;
    private static final String COMPUTER = "hh-computer-" + UUID.randomUUID().toString().substring(0, 8);

    @TempDir(cleanup = CleanupMode.ON_SUCCESS)
    Path work;

    private int place;

    @Test
    void aComputerAddsBackupsAndCanNeitherRemoveOneForGoodNorPassItsLimitNorBeginAgain() throws Exception {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.isWritable(Path.of(DockerClient.DEFAULT_SOCKET)),
            "no Docker socket here");
        // Built from the packaged context by the daemon itself: Hohenheim's own builder wants an admitted server.
        String image = BorgImage.reference();
        Ran built = run(List.of("docker", "build", "-q", "-t", image, "images/borg"));
        assertThat(built.code()).as("the Borg image: " + built.said()).isZero();
        String root = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.VOLUME_ROOT);
        Integer portBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sftp.PORT);
        String bindBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sftp.BIND_ADDRESS);
        Path places = Files.createDirectories(this.work.resolve("places"));
        int port;
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = probe.getLocalPort();
        }
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, places.toString());
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.PORT, port);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.BIND_ADDRESS, "127.0.0.1");
        HostFixtures.admitLocal();
        FakeHostVolumes.install();
        Row server = HohenheimSftp.localServer();
        try {
            // 1. A server takes no backups until somebody switches it on; that alone opens the port, and no files.
            assertThatThrownBy(() -> new ComputerBackupsKind().requirePlaceableOn(HostModel.LOCAL_HOST_NAME, Map.of(),
                false)).as("step 1: off everywhere").isInstanceOf(Violations.class);
            server.set(HostModel.TAKES_BACKUPS, true);
            Models.get(HostModel.class).save(server);
            Poll.until("the port opens", Duration.ofSeconds(5), () -> HohenheimSftp.enabledPort() != null);
            assertThat(HohenheimSftp.server()).as("step 1: files stay off").isNull();
            InstanceModel apps = Models.get(InstanceModel.class);
            Row app = apps.createEmptyRow();
            app.set(InstanceModel.NAME, "Jelle's ThinkPad");
            app.set(InstanceModel.KIND, ComputerBackupsKind.ID.toString());
            app.set(InstanceModel.SETTINGS, Map.of(ComputerBackupsKind.SIZE_LIMIT_GB.getName(), 1));
            apps.save(app);
            this.place = app.get(InstanceModel.ID);
            new InstanceService().deploy(this.place);
            assertThat(InstanceVolumes.declaredFor(this.place)).as("step 1: its one folder").hasSize(1);
            // The stand-in for the server's storage keeps folders elsewhere; Docker binds the real path.
            Path folder = Files.createDirectories(Path.of(InstanceVolumes.hostPathOf(
                InstanceVolumes.declaredFor(this.place).getFirst(), HostModel.LOCAL_HOST_NAME)));

            this.computer(image, port);
            UUID owner = ApiSupport.user("computer-" + COMPUTER + "@hohenheim.local", "Jelle");
            // 2. A key nobody gave the place opens nothing; connected, it does.
            this.on("ssh-keygen -q -t ed25519 -N '' -f ~/key && ssh-keygen -q -t ed25519 -N '' -f ~/other"
                + " && mkdir ~/files && head -c 12000000 /dev/urandom > ~/files/photos", 0);
            assertThat(this.on("borg init -e repokey $R").code()).as("step 2: a stranger's key").isNotZero();
            ComputerBackups.connect(app, owner, this.on("cat ~/key.pub", 0).said());
            this.on("borg init -e repokey $R && borg create $R::one ~/files", 0);
            this.settled(2);
            long first = this.held();
            assertThat(first).as("step 2: what arrived").isBetween(12 * 1_000_000L, 14 * 1_000_000L);

            // 3. A second one adds only what changed; a removal, its compact too, frees nothing.
            this.on("echo changed > ~/files/note && borg create $R::two ~/files", 0);
            this.settled(3);
            assertThat(this.held() - first).as("step 3: only the change").isBetween(1L, MB);
            this.on("borg delete $R::one && borg compact $R", 0);
            this.settled(5);
            assertThat(this.held()).as("step 3: nothing is freed").isGreaterThan(first);

            // 4. A computer that vanishes in its backup leaves no lock: the next one goes through.
            this.on("head -c 60000000 /dev/urandom > ~/files/video", 0);
            this.on("setsid borg create --upload-ratelimit 10000 $R::video ~/files >/dev/null 2>&1 & sleep 2;"
                + " kill -9 -$!", 0);
            this.settled(6);
            // Recorded before its helper is gone: until then the place is still busy with the dead computer.
            Poll.until("its helper is gone", Duration.ofSeconds(30), () -> this.helpers().isBlank());
            // The killed Borg's OWN lock on its cache, which is the computer's to clear, never Hohenheim's.
            this.on("rm -rf ~/.cache/borg/*/lock.*", 0);
            this.on("borg create --lock-wait 5 $R::video ~/files", 0);
            this.settled(7);

            // 5. Asked for anything else than Borg's own talk, it is Borg that answers, on this place alone.
            assertThat(this.on("ssh $SSH -p $P backup@127.0.0.1 'cat /etc/passwd' </dev/null").said())
                .as("step 5: no command of the computer's runs").doesNotContain("root:");
            this.settled(8);

            // 6. Stopped, it refuses in words and changes nothing; started, it goes on.
            new InstanceService().stop(this.place);
            assertThat(this.on("borg create $R::stopped ~/files").said()).as("step 6: why")
                .contains("This place is stopped in Hohenheim");
            new InstanceService().deploy(this.place);

            // 7. An emptied place is refused, for a new beginning too, and stays as it is.
            run(List.of("docker", "run", "--rm", "--network", "none", "-v", folder + ":/place", "--entrypoint", "mv",
                image, "/place/backups", "/place/away"));
            assertThat(this.on("borg init -e repokey $R").code()).as("step 7: not begun again").isNotZero();
            assertThat(folder.resolve("backups")).as("step 7: nothing was made").doesNotExist();

            // 8. Lost or stolen: its key is told so at once, and the page shows that it tried.
            ComputerBackups.disconnect(this.place);
            assertThat(this.on("borg list $R").said()).as("step 8: why").contains("key was ended in Hohenheim");
            assertThat(ComputerBackups.view(app).arrived().getFirst().served()).as("step 8: seen").isFalse();
            assertThat(ComputerBackups.view(app).key()).as("step 8: no key opens it").isNull();
            assertThat(this.helpers()).as("no helper is left").isBlank();
        } finally {
            run(List.of("docker", "rm", "-f", COMPUTER));
            FakeHostVolumes.uninstall();
            server.set(HostModel.TAKES_BACKUPS, false);
            Models.get(HostModel.class).save(server);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, root);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.PORT, portBefore);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.BIND_ADDRESS, bindBefore);
            HohenheimSftp.startIfEnabled();
            // The helper's root wrote these files, so a container of the same root takes them away.
            run(List.of("docker", "run", "--rm", "--network", "none", "-v", this.work + ":/work", "--entrypoint",
                "rm", image, "-rf", "/work/places"));
        }
    }

    private record Ran(int code, @NonNull String said) {
    }

    /** @return what the place held after its last connection */
    private long held() {
        return Models.get(BackupPlaceModel.class).find().where(BackupPlaceModel.INSTANCE_ID.eq(this.place)).first()
            .get(BackupPlaceModel.HELD_BYTES);
    }

    /** @return the helper containers that serve the place now */
    private @NonNull String helpers() {
        try {
            return run(List.of("docker", "ps", "-aq", "--filter", "label=hohenheim.borg-place=" + this.place)).said();
        } catch (IOException | InterruptedException failed) {
            throw new IllegalStateException(failed);
        }
    }

    /** Waits until Hohenheim recorded this many connections: it does so a moment after the client's end. */
    private void settled(int connections) {
        Poll.until("the connection is recorded", Duration.ofSeconds(20), () -> Models.get(BackupConnectionModel.class).find()
            .where(BackupConnectionModel.INSTANCE_ID.eq(this.place)).count() >= connections);
    }

    /** Starts "the computer": one container that stays, so each command costs its own time alone. */
    private void computer(@NonNull String image, int port) throws Exception {
        String ssh = "-i /root/key -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o LogLevel=ERROR";
        Ran started = run(List.of("docker", "run", "-d", "--init", "--name", COMPUTER, "--network", "host",
            "-e", "HOME=/root", "-e", "BORG_BASE_DIR=/root", "-e", "BORG_PASSPHRASE=a phrase of this test",
            "-e", "BORG_EXIT_CODES=modern", "-e", "BORG_DELETE_I_KNOW_WHAT_I_AM_DOING=YES", "-e", "SSH=" + ssh,
            "-e", "P=" + port, "-e", "BORG_RSH=ssh " + ssh, "-e",
            "R=ssh://backup@127.0.0.1:" + port + "/./backups", "--entrypoint", "sleep", image, "600"));
        assertThat(started.code()).as("the computer: " + started.said()).isZero();
    }

    private @NonNull Ran on(@NonNull String script) throws Exception {
        return run(List.of("docker", "exec", COMPUTER, "/bin/sh", "-c", script));
    }

    private @NonNull Ran on(@NonNull String script, int code) throws Exception {
        Ran ran = this.on(script);
        assertThat(ran.code()).as(script + ": " + ran.said()).isEqualTo(code);
        return ran;
    }

    private static @NonNull Ran run(@NonNull List<String> command) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(new ArrayList<>(command)).redirectErrorStream(true).start();
        String said = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Ran(process.waitFor(), said);
    }
}
