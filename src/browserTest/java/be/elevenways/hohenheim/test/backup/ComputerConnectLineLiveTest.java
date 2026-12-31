package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.instance.ComputerConnecting;
import be.elevenways.hohenheim.model.BackupConnectLinkModel;
import be.elevenways.hohenheim.model.BackupConnectionModel;
import be.elevenways.hohenheim.model.BackupPlaceModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.backup.borg.BorgImage;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackups;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackupsKind;
import be.elevenways.hohenheim.server.backup.computers.ComputerConnectLinks;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.test.support.ServedApp;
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
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * One line pasted in a computer's terminal connects it to its place and makes its first backup: the script Hohenheim
 * serves, run by a real shell in a container that stands for the computer, a person's answers typed into it.
 */
@Tag("slow") // live lane: needs a Docker socket
class ComputerConnectLineLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String COMPUTER = "hh-pasted-" + UUID.randomUUID().toString().substring(0, 8);

    @TempDir(cleanup = CleanupMode.ON_SUCCESS)
    Path work;

    private int place;

    @Test
    void onePastedLineConnectsAComputerAndWhatItTellsCountsOnlyWhereItArrived() throws Exception {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.isWritable(Path.of(DockerClient.DEFAULT_SOCKET)),
            "no Docker socket here");
        String image = BorgImage.reference();
        assertThat(run(List.of("docker", "build", "-q", "-t", image, "images/borg")).code()).as("the image").isZero();
        String root = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.VOLUME_ROOT);
        Integer portBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sftp.PORT);
        String bindBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sftp.BIND_ADDRESS);
        String urlBefore = ServerSettings.VALUES.getValue(ServerSettings.Network.MAIN_URL);
        Path places = Files.createDirectories(this.work.resolve("places"));
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.PORT, probe.getLocalPort());
        }
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, places.toString());
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.BIND_ADDRESS, "127.0.0.1");
        ServerSettings.VALUES.setValue(ServerSettings.Network.MAIN_URL, "http://localhost:" + APP.port());
        HostFixtures.admitLocal();
        FakeHostVolumes.install();
        Row server = HohenheimSftp.localServer();
        try {
            server.set(HostModel.TAKES_BACKUPS, true);
            Models.get(HostModel.class).save(server);
            Poll.until("the port opens", Duration.ofSeconds(5), () -> HohenheimSftp.enabledPort() != null);
            Row app = Models.get(InstanceModel.class).createEmptyRow();
            app.set(InstanceModel.NAME, "Jelle's ThinkPad; echo 100% $HOME");
            app.set(InstanceModel.KIND, ComputerBackupsKind.ID.toString());
            app.set(InstanceModel.SETTINGS, Map.of(ComputerBackupsKind.SIZE_LIMIT_GB.getName(), 1,
                ComputerBackupsKind.SCOPE.getName(), "folders", ComputerBackupsKind.FOLDERS.getName(),
                "~/files\n/root/note\n/root/odd [1]*'s"));
            Models.get(InstanceModel.class).save(app);
            this.place = app.get(InstanceModel.ID);
            new InstanceService().deploy(this.place);
            Files.createDirectories(Path.of(InstanceVolumes.hostPathOf(
                InstanceVolumes.declaredFor(this.place).getFirst(), HostModel.LOCAL_HOST_NAME)));
            UUID owner = ApiSupport.user("pasted-" + COMPUTER + "@hohenheim.local", "Jelle");
            assertThat(run(List.of("docker", "run", "-d", "--init", "--name", COMPUTER, "--network", "host", "-e",
                "HOME=/root", "--entrypoint", "sleep", image, "600")).code()).as("the computer").isZero();
            this.on("mkdir /root/files && head -c 3000000 /dev/urandom > /root/files/photos && echo a > /root/note"
                + " && mkdir \"/root/odd [1]*'s\" && echo b > \"/root/odd [1]*'s/inside\"");

            // 1. The line works for whoever may connect the computer, and is shown to nobody else.
            String line = ComputerConnectLinks.make(app, owner);
            assertThat(this.state().line()).as("step 1").isEqualTo(line)
                .matches("curl -fsS http://localhost:\\d+/connect/\\w{4}-\\w{4}-\\w{4} \\| sh");
            assertThat(ComputerConnectLinks.stateOf(this.place, false).line()).as("step 1: a reader").isNull();

            // 2. Pasted: every step is seen, the passphrase stands on that computer alone, and the first backup counts
            //    once it arrived and the computer said so.
            Ran pasted = this.paste(line, "last-group");
            assertThat(pasted.code()).as("step 2: " + pasted.said()).isZero();
            assertThat(pasted.said()).as("step 2: its name is said, never run")
                .contains("connects Jelle's ThinkPad; echo 100% $HOME to its place", "Backup made: ", " files.")
                .doesNotContain("computer_backups", "%s");
            ComputerConnecting done = this.state();
            assertThat(done.finished()).as("step 2: " + done).isTrue();
            assertThat(done.steps()).as("step 2: line, opened, key, passphrase, backup").hasSize(5);
            Row first = this.connections().getLast();
            assertThat(first.get(BackupConnectionModel.OUTCOME)).as("step 2: arrived").isEqualTo("served");
            assertThat(first.get(BackupConnectionModel.TOLD)).as("step 2: told").isEqualTo("finished");
            assertThat(first.get(BackupConnectionModel.TOLD_FILES)).as("step 2: the folders, by their own names")
                .isEqualTo(3L);
            assertThat(this.lastBackup()).as("step 2: it counts").isEqualTo(first.get(BackupConnectionModel.ENDED_AT));
            assertThat(this.on("cat /etc/hohenheim-backup/settings").said()).as("step 2: nothing left that opens")
                .doesNotContain("CLAIM");
            assertThat(this.on("stat -c %a /etc/hohenheim-backup /etc/hohenheim-backup/key"
                + " /etc/hohenheim-backup/passphrase").said().split("\\s+")).as("step 2: its owner's alone")
                .containsExactly("700", "600", "600");

            // 3. The same line again, one whose hour is over and one nobody made: a script that says so, and no key.
            int known = this.connections().size();
            assertThat(this.on(line).said()).as("step 3: used").contains("This line does not work");
            String late = ComputerConnectLinks.make(app, owner);
            Models.get(BackupConnectLinkModel.class).find().where(BackupConnectLinkModel.KEY_AT.isNull())
                .assign(BackupConnectLinkModel.EXPIRES_AT, Now.instant().minusSeconds(1)).updateAll();
            assertThat(this.on(late).said()).as("step 3: expired").contains("This line does not work");
            assertThat(this.state().line()).as("step 3: nor shown").isNull();
            assertThat(this.on(line.replaceAll("/connect/\\S+", "/connect/AAAA-AAAA-AAAA")).said())
                .as("step 3: nobody's").contains("This line does not work");
            assertThat(this.on("curl -s -o /dev/null -w '%{http_code}' --data 'claim=x&public_key=y' "
                + line.replaceAll(".*(http://[^/]+/connect).*", "$1")).said()).as("step 3: a claim nobody was given")
                .isEqualTo("403");

            // 4. Told without seen is no backup, and the computer hears so; a failure told is recorded as that.
            Instant last = this.lastBackup();
            assertThat(this.on("cd /etc/hohenheim-backup && echo files=9 | ssh -F way-1 hohenheim-backup"
                + " 'hohenheim-tell finished'").code()).as("step 4: not taken for one").isEqualTo(1);
            assertThat(this.connections().getLast().get(BackupConnectionModel.OUTCOME)).as("step 4").isEqualTo("unseen");
            assertThat(this.lastBackup()).as("step 4: the last one stays").isEqualTo(last);

            // 5. Its hourly run makes none while the day's is there, and one that is due.
            known = this.connections().size();
            assertThat(this.on("hohenheim-backup due").code()).as("step 5: not due").isZero();
            assertThat(this.connections()).as("step 5").hasSize(known);
            Ran due = this.on("echo 1 > /etc/hohenheim-backup/last && hohenheim-backup due && hohenheim-backup status");
            assertThat(due.said()).as("step 5: made up").contains("Backup made: ", "Last backup 20");
            assertThat(this.lastBackup()).as("step 5: it counts").isAfter(last);

            // 5b. Its files come back beside the ones that are there, over none of them.
            String back = this.on("hohenheim-backup list | tail -n 1 | cut -c1-10").said().strip();
            Ran restored = this.on("cd /tmp && echo changed > /root/note && hohenheim-backup restore " + back
                + " note files && cat /tmp/restored-*/root/note /root/note"
                + " && cmp /tmp/restored-*/root/files/photos /root/files/photos && echo same");
            assertThat(restored.said()).as("step 5b").contains("Put back in /tmp/restored-" + back)
                .endsWith("a\nchanged\nsame\n");
            assertThat(this.on("hohenheim-backup restore 1999-01-01").said()).as("step 5b: none of that day")
                .contains("There is no backup of 1999-01-01");

            // 6. Another computer takes over with a new line and the passphrase of the backups that are there: a wrong
            //    one opens nothing, and the computer before it is told that its key was ended and stops asking.
            String phrase = this.on("cp -r /etc/hohenheim-backup /old && mv /etc/hohenheim-backup /etc/before"
                + " && cat /old/passphrase").said().strip();
            Ran over = this.paste(ComputerConnectLinks.make(app, owner), "wrong-one\\n" + phrase);
            assertThat(over.code()).as("step 6: " + over.said()).isZero();
            assertThat(over.said()).as("step 6").contains("not the passphrase", "Backup made: ");
            Ran before = this.on("rm -rf /etc/hohenheim-backup && mv /etc/before /etc/hohenheim-backup;"
                + " hohenheim-backup run; echo $?; hohenheim-backup due; echo $?");
            assertThat(before.said()).as("step 6: why").contains("key was ended in Hohenheim", "no longer makes backups")
                .endsWith("77\n0\n");
        } finally {
            run(List.of("docker", "rm", "-f", COMPUTER));
            FakeHostVolumes.uninstall();
            server.set(HostModel.TAKES_BACKUPS, false);
            Models.get(HostModel.class).save(server);
            ServerSettings.VALUES.setValue(ServerSettings.Network.MAIN_URL, urlBefore);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, root);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.PORT, portBefore);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.BIND_ADDRESS, bindBefore);
            HohenheimSftp.startIfEnabled();
            run(List.of("docker", "run", "--rm", "--network", "none", "-v", this.work + ":/work", "--entrypoint",
                "rm", image, "-rf", "/work/places"));
        }
    }

    private @NonNull ComputerConnecting state() {
        return ComputerConnectLinks.stateOf(this.place, true);
    }

    private @NonNull List<Row> connections() {
        return Models.get(BackupConnectionModel.class).find()
            .where(BackupConnectionModel.INSTANCE_ID.eq(this.place)).orderBy(BackupConnectionModel.ID, SortOrder.ASC).all();
    }

    private Instant lastBackup() {
        return Models.get(BackupPlaceModel.class).find().where(BackupPlaceModel.INSTANCE_ID.eq(this.place)).first()
            .get(BackupPlaceModel.LAST_BACKUP_AT);
    }

    /**
     * Pastes the line in a terminal of the computer.
     *
     * @param types what the person types, or "last-group" for the end of the passphrase the terminal shows
     */
    private @NonNull Ran paste(@NonNull String line, @NonNull String types) throws Exception {
        String typed = types.equals("last-group")
            ? "until grep -qE '^ +[a-z2-9]{5}(-[a-z2-9]{5}){4}' /tmp/screen 2>/dev/null; do sleep 0.1; done;"
                + " sed -nE 's/^ +.*-([a-z2-9]{5}).*$/\\1/p' /tmp/screen | head -n 1"
            : "until grep -q '^> ' /tmp/screen 2>/dev/null; do sleep 0.1; done; printf '" + types + "\\n'";
        return this.on("rm -f /tmp/screen; { " + typed + "; sleep 300 & echo $! >/tmp/held; wait; } |"
            + " { timeout 120 script -qfec \"" + line + "\" /tmp/screen; code=$?; kill $(cat /tmp/held); exit $code; }");
    }

    private record Ran(int code, @NonNull String said) {
    }

    private @NonNull Ran on(@NonNull String script) throws Exception {
        return run(List.of("docker", "exec", COMPUTER, "/bin/bash", "-c", script));
    }

    private static @NonNull Ran run(@NonNull List<String> command) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String said = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Ran(process.waitFor(), said);
    }
}
