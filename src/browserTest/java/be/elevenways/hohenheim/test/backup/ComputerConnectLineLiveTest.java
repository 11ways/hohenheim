package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.instance.ComputerConnecting;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.BackupConnectLinkModel;
import be.elevenways.hohenheim.model.BackupConnectionModel;
import be.elevenways.hohenheim.model.BackupPlaceCopyModel;
import be.elevenways.hohenheim.model.BackupPlaceKeyModel;
import be.elevenways.hohenheim.model.BackupPlaceModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.backup.borg.BorgImage;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackups;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackupsKind;
import be.elevenways.hohenheim.server.backup.computers.ComputerCare;
import be.elevenways.hohenheim.server.host.BtrfsVolumeKind;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.backup.computers.ComputerConnectLinks;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.ZenitPlacementSurface;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.test.support.HistoryTestSupport;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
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
import java.time.LocalTime;
import java.time.Instant;
import java.util.HashMap;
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

    /** What kind the storage was before this said that it makes copies. */
    private @Nullable String kindBefore;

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
            // The storage says that it makes instant copies; the fake one copies the files.
            StorageAreas.first(server);
            this.kindOfStorage(server, BtrfsVolumeKind.ID.toString());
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
            Row first = this.connections().stream().filter(row -> row.get(BackupConnectionModel.TOLD) != null).findFirst()
                .orElseThrow();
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

            // 5c. After a backup Hohenheim keeps an instant copy and reads every stored block, never in the quiet hours.
            this.owe();
            this.tend(LocalTime.of(4, 0));
            assertThat(this.known(BackupPlaceModel.CHECKED_AT)).as("step 5c: not at night").isNull();
            assertThat(this.known(BackupPlaceModel.CHECK_SINCE)).as("step 5c: it waits").isNotNull();
            // After two days it no longer waits for whoever reads the drive, which this machine's builds do.
            this.write(BackupPlaceModel.CHECK_SINCE, Now.instant().minus(Duration.ofDays(3)));
            this.tend(LocalTime.NOON);
            assertThat(this.known(BackupPlaceModel.CHECKED_AT)).as("step 5c: read whole, sound").isNotNull();
            assertThat(this.copies()).as("step 5c: one copy").isEqualTo(1);
            String had = this.on("hohenheim-backup list").said();

            // 5d. A thief removes everything: it is told at once, and all of it comes back; the computer forgets the
            //     newer place by itself and goes on.
            Ran thief = this.on("cd /etc/hohenheim-backup && export BORG_BASE_DIR=$PWD BORG_REPO=ssh://hohenheim-backup/./backups"
                + " BORG_RSH='ssh -F /etc/hohenheim-backup/way-1' BORG_PASSCOMMAND='cat /etc/hohenheim-backup/passphrase'"
                + " && borg delete --glob-archives '*' && borg compact");
            assertThat(thief.code()).as("step 5d: " + thief.said()).isZero();
            assertThat(this.on("hohenheim-backup list").said()).as("step 5d: gone for the computer").isBlank();
            this.owe();
            this.tend(LocalTime.NOON);
            Long removed = this.known(BackupPlaceModel.REMOVED_BYTES);
            assertThat(removed).as("step 5d: told").isGreaterThan(2_500_000L);
            assertThat((Long) this.known(BackupPlaceModel.HELD_BYTES)).as("step 5d: freed").isLessThan(1_000_000L);
            Instant sound = this.firstCopy();
            FakeHostVolumes.DURING_REVERT.set(path -> this.files("rm -rf /work/places && cp -a /work/copy-1 /work/places"));
            OperationPipeline.invoke(OperationRequest.of(InstanceOperations.PUT_PLACE_BACK,
                    ZenitPlacementSurface.HTTP_API).caller(TenantConduits.operator())
                .subjects(List.of(Models.get(InstanceModel.class).findById(this.place))).form(Map.of()));
            FakeHostVolumes.DURING_REVERT.set(null);
            assertThat(HistoryTestSupport.changesOf(Models.get(InstanceModel.class), this.place).stream()
                .flatMap(change -> HistoryTestSupport.factsOf(Models.get(InstanceModel.class).getResolvedDatasource(),
                    change).keySet().stream())).as("step 5d: in the history")
                .contains(HohenheimActivityAction.PLACE_PUT_BACK.id().toString());
            assertThat((Instant) this.known(BackupPlaceModel.PUT_BACK_TO)).as("step 5d: from before the removal")
                .isEqualTo(sound);
            assertThat((Object) this.known(BackupPlaceModel.REMOVED_AT)).as("step 5d: answered").isNull();
            Ran again = this.on("hohenheim-backup list");
            assertThat(again.said()).as("step 5d: everything is there").endsWith(had).contains("was put back to an earlier day");
            assertThat(this.on("hohenheim-backup list").said()).as("step 5d: said once").isEqualTo(had);

            // 5e. It thins its own by the rules set in the panel, and says how many went.
            app = Models.get(InstanceModel.class).findById(this.place);
            app.set(InstanceModel.SETTINGS, with(InstanceModel.settingsOf(app), Map.of("keep_daily", 1,
                "keep_weekly", 0, "keep_monthly", 0)));
            Models.get(InstanceModel.class).save(app);
            assertThat(this.on("hohenheim-backup run").code()).as("step 5e").isZero();
            assertThat(this.on("hohenheim-backup list").said().lines()).as("step 5e: one a day").hasSize(1);
            assertThat(this.connections().stream().map(row -> row.get(BackupConnectionModel.TOLD_REMOVED)))
                .as("step 5e: said beside its backup").anyMatch(count -> count != null && count >= 2);

            // 5f. Another computer only gets files back, beside the place's own, which goes on.
            String word = this.on("cat /etc/hohenheim-backup/passphrase").said().strip();
            Ran files = this.paste(ComputerConnectLinks.make(app, owner, true), word);
            assertThat(files.code()).as("step 5f: " + files.said()).isZero();
            assertThat(this.on("hohenheim-files list").said().lines()).as("step 5f: the same backups").hasSize(1);
            assertThat(this.on("head -c 20000000 /dev/urandom > /tmp/large && cd /etc/hohenheim-files && BORG_BASE_DIR=$PWD BORG_REPO=ssh://hohenheim-backup/./backups"
                + " BORG_RSH='ssh -F /etc/hohenheim-files/way-1' BORG_PASSCOMMAND='cat /etc/hohenheim-files/passphrase'"
                + " borg create ::sneaked /tmp/large").code()).as("step 5f: nor can it add one").isNotZero();
            assertThat(this.on("hohenheim-files list").said().lines()).as("step 5f: nothing added").hasSize(1);
            assertThat(this.on("hohenheim-files run").code()).as("step 5f: it makes none").isEqualTo(1);
            assertThat(this.on("hohenheim-backup run").code()).as("step 5f: the computer goes on").isZero();
            Models.get(BackupPlaceKeyModel.class).find().where(BackupPlaceKeyModel.FILES_UNTIL.isNotNull())
                .assign(BackupPlaceKeyModel.FILES_UNTIL, Now.instant().minusSeconds(1)).updateAll();
            assertThat(this.on("hohenheim-files list").said()).as("step 5f: after its days").contains("key was ended");

            // 5g. Full: a new backup is refused in words, what is there is read all the same.
            Long held = this.known(BackupPlaceModel.HELD_BYTES);
            this.write(BackupPlaceModel.HELD_BYTES, 985_000_000L);
            Ran full = this.on("hohenheim-backup run");
            assertThat(full.code()).as("step 5g: not now").isEqualTo(75);
            assertThat(full.said()).as("step 5g").contains("is full, so no new one is made");
            assertThat(this.on("hohenheim-backup list").code()).as("step 5g: read").isZero();
            this.write(BackupPlaceModel.HELD_BYTES, held);

            // 5h. Silence is told once, and its end once.
            Instant later = Now.instant().plus(Duration.ofDays(8));
            ComputerCare.tellSilence(later);
            Instant told = this.known(BackupPlaceModel.SILENT_TOLD_AT);
            assertThat(told).as("step 5h: seven days for one that is often off").isNotNull();
            ComputerCare.tellSilence(later.plusSeconds(60));
            assertThat((Instant) this.known(BackupPlaceModel.SILENT_TOLD_AT)).as("step 5h: once").isEqualTo(told);
            this.write(BackupPlaceModel.SILENT_TOLD_AT, Now.instant().minusSeconds(3600));
            ComputerCare.tellSilence(Now.instant());
            assertThat((Object) this.known(BackupPlaceModel.SILENT_TOLD_AT)).as("step 5h: back").isNull();

            // 5i. A damaged block is found by the check.
            this.damage(image);
            this.write(BackupPlaceModel.CARE_DUE_AT, null);
            this.write(BackupPlaceModel.CHECK_SINCE, Now.instant().minus(Duration.ofDays(3)));
            ComputerCare.tend(this.place, LocalTime.NOON);
            assertThat((Object) this.known(BackupPlaceModel.DAMAGED_AT)).as("step 5i").isNotNull();
            this.damage(image);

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
            this.kindOfStorage(server, this.kindBefore);
            FakeHostVolumes.uninstall();
            server.set(HostModel.TAKES_BACKUPS, false);
            Models.get(HostModel.class).save(server);
            ServerSettings.VALUES.setValue(ServerSettings.Network.MAIN_URL, urlBefore);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, root);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.PORT, portBefore);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.BIND_ADDRESS, bindBefore);
            HohenheimSftp.startIfEnabled();
            run(List.of("docker", "run", "--rm", "--network", "none", "-v", this.work + ":/work", "--entrypoint",
                "sh", image, "-c", "rm -rf /work/places /work/copy-*"));
        }
    }

    private void kindOfStorage(@NonNull Row server, @Nullable String kind) {
        Row first = Models.get(StorageAreaModel.class).firstOf(server.get(HostModel.ID));
        if (first != null) {
            this.kindBefore = first.get(StorageAreaModel.KIND);
            Models.get(StorageAreaModel.class).find().where(StorageAreaModel.ID.eq(first.get(StorageAreaModel.ID)))
                .assign(StorageAreaModel.KIND, kind).updateAll();
        }
    }

    private void owe() {
        this.write(BackupPlaceModel.CARE_DUE_AT, Now.instant());
    }

    /**
     * Tends the place as a sweep does. The fake storage keeps a tree of its own, so the copy of the files Borg wrote is
     * made here at the moment it is asked for; that Btrfs itself copies and puts back is JoinedPoolLiveTest's.
     */
    private void tend(@NonNull LocalTime now) {
        FakeHostVolumes.DURING_SNAPSHOT.set(() -> this.files("n=1; while [ -e /work/copy-$n ]; do n=$((n + 1)); done;"
            + " cp -a /work/places /work/copy-$n"));
        ComputerCare.tend(this.place, now);
        FakeHostVolumes.DURING_SNAPSHOT.set(null);
    }

    private void files(@NonNull String script) {
        try {
            this.inPlaces(BorgImage.reference(), script);
        } catch (Exception failed) {
            throw new IllegalStateException(failed);
        }
    }

    private Instant firstCopy() {
        return Models.get(BackupPlaceCopyModel.class).find().where(BackupPlaceCopyModel.INSTANCE_ID.eq(this.place))
            .orderBy(BackupPlaceCopyModel.ID, SortOrder.ASC).first().get(BackupPlaceCopyModel.TAKEN_AT);
    }

    /** Turns one byte of the largest segment over, and back the second time. */
    private void damage(@NonNull String image) throws Exception {
        this.inPlaces(image, "f=$(find /work/places -path '*/data/0/*' -not -path '*/.snapshots/*' -type f -printf '%s %p\\n' | sort -n"
            + " | tail -n 1 | cut -d' ' -f2-); b=$(dd if=$f bs=1 skip=5000 count=1 2>/dev/null | od -An -tu1 | tr -d ' ');"
            + " printf \"\\\\$(printf %03o $((b ^ 255)))\" | dd of=$f bs=1 seek=5000 conv=notrunc");
    }

    private void inPlaces(@NonNull String image, @NonNull String script) throws Exception {
        Ran ran = run(List.of("docker", "run", "--rm", "--network", "none", "-v", this.work + ":/work", "--entrypoint",
            "/bin/bash", image, "-c", script));
        assertThat(ran.code()).as(ran.said()).isZero();
    }

    private int copies() {
        return (int) Models.get(BackupPlaceCopyModel.class).find()
            .where(BackupPlaceCopyModel.INSTANCE_ID.eq(this.place)).count();
    }

    private <T> T known(@NonNull Field<T, ?> field) {
        return Models.get(BackupPlaceModel.class).find().noCache().where(BackupPlaceModel.INSTANCE_ID.eq(this.place)).first()
            .get(field);
    }

    private <T> void write(@NonNull Field<T, ?> field, T value) {
        Models.get(BackupPlaceModel.class).find().where(BackupPlaceModel.INSTANCE_ID.eq(this.place)).assign(field, value)
            .updateAll();
    }

    private static @NonNull Map<String, Object> with(@NonNull Map<String, Object> settings,
                                                     @NonNull Map<String, Object> more) {
        Map<String, Object> all = new HashMap<>(settings);
        all.putAll(more);
        return all;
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
