package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.instance.ComputerBackupsView;
import be.elevenways.hohenheim.model.BackupConnectionModel;
import be.elevenways.hohenheim.model.BackupPlaceModel;
import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.hohenheim.server.backup.borg.BorgImage;
import be.elevenways.hohenheim.server.backup.borg.BorgPlaceServe;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackups;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackupsKind;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceStatusReconciler;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.proxy.ProxyProtocolV2;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.server.security.BanService;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TlsCertificateTest;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.security.SecurityEvent;
import be.elevenways.zenit.server.security.SecurityEventSink;
import be.elevenways.zenit.server.security.SecurityEvents;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.sftp.server.SshHost;
import be.elevenways.zenit.sftp.server.SshHostConfig;
import be.elevenways.zenit.sftp.server.SshHostKey;
import be.elevenways.zenit.sftp.server.SshOfferedKey;
import be.elevenways.zenit.sftp.server.SshPeer;
import be.elevenways.zenit.sftp.server.SshProgram;
import be.elevenways.zenit.sftp.server.SshRequest;
import be.elevenways.zenit.sftp.server.SshService;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.protoblast.testsupport.time.Poll;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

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

    /** Where the computer is when it comes in over HTTPS, and where one that holds other keys is. */
    private static final String HOTEL = "203.0.113.9";
    private static final String CAFE = "203.0.113.11";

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
        Integer other = null;
        Integer httpBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Proxy.HTTP_PORT);
        Integer httpsBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Proxy.HTTPS_PORT);
        ProxyServer web = null;
        Row certificate = null;
        List<SecurityEvent> events = new CopyOnWriteArrayList<>();
        // The ones of this journey's own far addresses: the served app has visitors too.
        SecurityEventSink told = event -> {
            if (HOTEL.equals(event.remoteIp()) || CAFE.equals(event.remoteIp())) {
                events.add(event);
            }
        };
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

            this.computer(image, port, places);
            UUID owner = ApiSupport.user("computer-" + COMPUTER + "@hohenheim.local", "Jelle");
            // 2. A key nobody gave the place opens nothing; connected, it does.
            this.on("ssh-keygen -q -t ed25519 -N '' -f ~/key && ssh-keygen -q -t ed25519 -N '' -f ~/other"
                + " && mkdir ~/files && head -c 12000000 /dev/urandom > ~/files/photos", 0);
            assertThat(this.on("ssh $SSH -p $P backup@127.0.0.1 borg </dev/null").code()).as("step 2: a stranger's key")
                .isEqualTo(255);
            ComputerBackups.connect(app, owner, this.on("cat ~/key.pub", 0).said());
            this.on("ssh $SSH -p $P backup@127.0.0.1 borg </dev/null");
            this.on("borg init -e repokey $R && borg create $R::one ~/files", 0);
            this.settled(3);
            // Whoever only looked at the empty place, and its beginning, put nothing in it; the one after that did.
            assertThat(this.outcomes()).as("step 2").containsExactly("looked", "looked", "served");
            assertThat(this.page(app).arrived()).as("step 2: what its page lists").hasSize(1);
            // The status sweep takes the place's own word and doubts nothing of the server it stands on.
            new InstanceStatusReconciler().sweep();
            assertThat(HohenheimSftp.localServer().get(HostModel.UNANSWERED_SINCE)).as("step 2: its server answers")
                .isNull();
            long first = this.held();
            assertThat(first).as("step 2: what arrived").isBetween(12 * 1_000_000L, 14 * 1_000_000L);

            // 3. A second one adds only what changed; a removal, its compact too, frees nothing.
            this.on("echo changed > ~/files/note && borg create $R::two ~/files", 0);
            this.settled(4);
            assertThat(this.held() - first).as("step 3: only the change").isBetween(1L, MB);
            this.on("borg delete $R::one && borg compact $R", 0);
            this.settled(6);
            assertThat(this.held()).as("step 3: nothing is freed").isGreaterThan(first);

            // 4. Past its limit a backup is refused by Borg and what is there stays; under a higher one it goes on (5).
            this.on("head -c 40000000 /dev/urandom > ~/files/video", 0);
            BorgPlaceServe.Place small = new BorgPlaceServe.Place(this.place, HostModel.LOCAL_HOST_NAME,
                folder.toString(), 20, null);
            SshHost narrow = SshHost.on(new SshHostConfig("127.0.0.1", 0, null, 2, 1, SshHostConfig.FILE_BUFFER, 6,
                Duration.ofSeconds(30), Duration.ofMinutes(1))).hostKey(SshHostKey.ofFile(this.work.resolve("narrow-key")))
                .service(new SmallPlace(small)).start();
            try {
                Ran over = this.on("borg create ssh://backup@127.0.0.1:" + narrow.port() + "/./backups::over ~/files");
                assertThat(over.code()).as("step 4: over its limit; " + over.said()).isEqualTo(20);
            } finally {
                narrow.stop();
            }

            // 5. A computer that vanishes in its backup is recorded as gone, what arrived with it, and leaves no lock.
            Instant last = this.lastBackup();
            assertThat(last).as("step 3: the last backup is known").isNotNull();
            this.slow("video");
            this.on("kill -9 -$(cat /tmp/pid)", 0);
            this.settled(7);
            Row vanished = this.connections().getLast();
            assertThat(vanished.get(BackupConnectionModel.OUTCOME)).as("step 5: it was not whole").isEqualTo("cut_off");
            assertThat(vanished.get(BackupConnectionModel.ADDED_BYTES)).as("step 5: what arrived of it")
                .isGreaterThan(500_000L);
            // Hohenheim's own care may have one of its own for a moment.
            Poll.until("step 5: its helper is gone", Duration.ofSeconds(30), () -> this.helpers().isBlank());

            // 5b. A Borg that is killed alone lets its ssh end in order, which says nothing: it was never finished, so
            //     it is no backup either. Then one goes through.
            this.slow("video");
            this.on("kill -9 $(cat /tmp/pid)", 0);
            this.settled(8);
            assertThat(this.outcomes().getLast()).as("step 5b: not taken for a backup").isEqualTo("cut_off");
            assertThat(this.lastBackup()).as("step 5b: the last one is the one before").isEqualTo(last);
            this.on("rm -rf ~/.cache/borg/*/lock.* && borg create --lock-wait 5 $R::video ~/files", 0);
            this.settled(9);
            Row good = this.connections().getLast();
            assertThat(good.get(BackupConnectionModel.OUTCOME)).as("step 5b: finished").isEqualTo("served");
            assertThat(good.get(BackupConnectionModel.EXIT_CODE)).as("step 5b: it ended well").isZero();
            assertThat(good.get(BackupConnectionModel.ADDED_BYTES)).as("step 5b: all it brought, though what the killed"
                + " one left went first").isGreaterThan(40_000_000L);
            assertThat(this.lastBackup()).as("step 5b: now the last one").isAfter(last);

            // 6. Asked for anything else than Borg's own talk, it is Borg that answers, on this place alone.
            assertThat(this.on("ssh $SSH -p $P backup@127.0.0.1 'cat /etc/passwd' </dev/null").said())
                .as("step 6: no command of the computer's runs").doesNotContain("root:");
            this.settled(10);
            assertThat(this.outcomes().getLast()).as("step 6: it only looked").isEqualTo("looked");

            // 7. While a backup arrives another connection of the computer is told so, and a second server that starts
            //    taking backups cuts nothing. Stopped, the place lets go of it first, then refuses in words; started,
            //    it goes on.
            this.on("head -c 40000000 /dev/urandom > ~/files/more", 0);
            this.slow("more");
            assertThat(this.on("ssh $SSH -p $P backup@127.0.0.1 borg </dev/null").said()).as("step 7: busy")
                .contains("Another backup of this computer is still running");
            other = HostFixtures.admittedDockerHost("attic-" + COMPUTER, 4096);
            Row second = Models.get(HostModel.class).findById(other);
            second.set(HostModel.TAKES_BACKUPS, true);
            Models.get(HostModel.class).save(second);
            assertThat(this.helpers()).as("step 7: it goes on").isNotBlank();
            int known = this.connections().size();
            new InstanceService().stop(this.place);
            assertThat(this.helpers()).as("step 7: nothing writes there any more").isBlank();
            this.settled(known + 1);
            assertThat(this.outcomes().getLast()).as("step 7: cut short").isEqualTo("cut_off");
            this.on("while kill -0 $(cat /tmp/pid) 2>/dev/null; do sleep 0.05; done", 0);
            assertThat(this.on("ssh $SSH -p $P backup@127.0.0.1 borg </dev/null").said()).as("step 7: why")
                .contains("This place is stopped in Hohenheim");
            new InstanceService().deploy(this.place);

            // 8. An emptied place is refused, for a new beginning too, and stays as it is.
            this.inPlace(image, folder, "mv /place/backups /place/away");
            Ran again = this.on("borg init -e repokey $R");
            assertThat(again.code()).as("step 8: not begun again").isNotZero();
            assertThat(again.said()).as("step 8: why").contains("not where they were");
            assertThat(folder.resolve("backups")).as("step 8: nothing was made").doesNotExist();
            this.inPlace(image, folder, "mv /place/away /place/backups");

            // 8b. From where no port but the panel's HTTPS is reached: the two lines its page gives bring the same
            //     Borg to the same place, under the computer's own address, which SSH is not opened to for it.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.HTTP_PORT, 0);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.HTTPS_PORT, 0);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.PROXY_PROTOCOL_TRUSTED_SOURCES,
                List.of("127.0.0.1/32"));
            certificate = TlsCertificateTest.saveCert("The panel of " + COMPUTER, "localhost");
            web = new ProxyServer();
            web.start();
            SecurityEvents.addSink(told);
            this.on("mkdir -p ~/.ssh && printf 'IdentityFile ~/key\\nIdentitiesOnly yes\\nBatchMode yes\\n"
                + "StrictHostKeyChecking accept-new\\n' > ~/.ssh/config && echo far > ~/files/far", 0);
            known = this.connections().size();
            try (ServerSocket hotel = cameFrom(HOTEL, web.getHttpsAddress().getPort())) {
                String lines = linesFor(hotel);
                // Its own file alone: what step 9 sends slowly must not be here yet.
                this.on(lines + "borg create ::far ~/files/far", 0);
                this.settled(known + 1);
                Row far = this.connections().getLast();
                assertThat(far.get(BackupConnectionModel.OUTCOME)).as("step 8b: a backup").isEqualTo("served");
                assertThat(far.get(BackupConnectionModel.ADDRESS)).as("step 8b: from where it came").isEqualTo(HOTEL);
                assertThat(events).as("step 8b: nobody is known at a hotel for it").isEmpty();

                // Its key opens no files there and no other sign-in. One that was tried so is a failed sign-in, which
                // SSH is closed for a while over, and so is this door.
                String over = "eval ssh ${BORG_RSH#ssh} -p " + hotel.getLocalPort();
                assertThat(this.on(lines + over + " -s backup@localhost sftp </dev/null").code())
                    .as("step 8b: no files").isNotZero();
                assertThat(events).as("step 8b: it did sign in").isEmpty();
                assertThat(this.on(lines + over + " jelle.ap1@localhost </dev/null").code())
                    .as("step 8b: a login of the port's own").isEqualTo(255);
                Poll.until("SSH is closed to it", Duration.ofSeconds(5),
                    () -> BanService.INSTANCE.isBannedFromSsh(HOTEL));
                assertThat(events).as("step 8b: told as one at SSH").extracting(SecurityEvent::type)
                    .containsExactlyInAnyOrder(SecurityEventTypes.SSH_INVALID_USER, BanScope.SSH_UNKNOWN_NAME);
                known = this.connections().size();
                assertThat(this.on(lines + "borg list").code()).as("step 8b: nor its own key opens it").isNotZero();
                assertThat(this.connections()).as("step 8b: it never came to the place").hasSize(known);
            }

            // 8c. An SSH client offers every key it holds, the right one last: a sign-in like any other. One that holds
            //     no right one is a failed try once, however many it offered, and the third of those is the ban.
            events.clear();
            try (ServerSocket cafe = cameFrom(CAFE, web.getHttpsAddress().getPort())) {
                this.on("ssh-keygen -q -t ed25519 -N '' -f ~/another", 0);
                String agent = linesFor(cafe) + "eval ssh ${BORG_RSH#ssh} -p " + cafe.getLocalPort()
                    + " -F /dev/null -o IdentitiesOnly=yes -o StrictHostKeyChecking=no -o BatchMode=yes"
                    + " -i /root/other -i /root/another";
                known = this.connections().size();
                assertThat(this.on(agent + " -i /root/key backup@localhost borg </dev/null").code())
                    .as("step 8c: the third key opens it").isNotEqualTo(255);
                this.settled(known + 1);
                assertThat(events).as("step 8c: the two before it count for nothing").isEmpty();
                for (int tried = 1; tried <= 3; tried++) {
                    assertThat(BanService.INSTANCE.blockingNow(CAFE)).as("step 8c: after %s", tried - 1).isEmpty();
                    assertThat(this.on(agent + " backup@localhost </dev/null").code()).as("step 8c: no key of it")
                        .isEqualTo(255);
                    int heard = 2 * tried;
                    Poll.until("it is counted", Duration.ofSeconds(5), () -> events.size() >= heard);
                    assertThat(events.subList(heard - 2, heard)).as("step 8c: try %s, two keys", tried)
                        .extracting(SecurityEvent::type).containsExactlyInAnyOrder(
                            SecurityEventTypes.SSH_PUBLICKEY_FAILED, BanScope.SSH_SERVER_LOGIN_FAILED);
                }
                Poll.until("it is refused", Duration.ofSeconds(5), () -> BanService.INSTANCE.isBannedFromSsh(CAFE));
                assertThat(BanService.INSTANCE.blockingNow(CAFE)).as("step 8c: from everything").singleElement()
                    .satisfies(ban -> assertThat(ban.get(BanModel.SCOPE)).isEqualTo(BanScope.EVERYTHING.token()));
            }

            // 9. The account of whoever connected it closed: told so. Lost or stolen: the backup that arrives now is cut,
            //    the next is told, and the page shows that it tried.
            this.enabled(owner, false);
            assertThat(this.on("ssh $SSH -p $P backup@127.0.0.1 borg </dev/null").said()).as("step 9: the account")
                .contains("connected this computer is closed");
            this.enabled(owner, true);
            this.slow("more");
            known = this.connections().size();
            ComputerBackups.disconnect(this.place);
            this.settled(known + 1);
            assertThat(this.outcomes().getLast()).as("step 9: cut short").isEqualTo("cut_off");
            this.on("while kill -0 $(cat /tmp/pid) 2>/dev/null; do sleep 0.05; done", 0);
            assertThat(this.on("borg list $R").said()).as("step 9: why").contains("key was ended in Hohenheim");
            assertThat(this.page(app).arrived().getFirst().served()).as("step 9: seen").isFalse();
            assertThat(this.page(app).key()).as("step 9: no key opens it").isNull();
            assertThat(this.helpers()).as("no helper is left").isBlank();

            // 10. Over HTTPS an ended key hears the same. Where no server takes backups that way in is not there: what
            //     answers is the panel's HTTPS, for which this is no request.
            try (ServerSocket home = cameFrom("203.0.113.10", web.getHttpsAddress().getPort())) {
                known = this.connections().size();
                assertThat(this.on(linesFor(home) + "borg list").said()).as("step 10: why")
                    .contains("key was ended in Hohenheim");
                this.settled(++known);
                // Its place in the trash, nobody claims that its backups are still there.
                Models.get(InstanceModel.class).delete(Models.get(InstanceModel.class).findById(this.place));
                assertThat(this.on(linesFor(home) + "borg list").said()).as("step 10: the place is gone")
                    .contains("no longer here").doesNotContain("still there");
                known = this.connections().size();
                for (int serverId : List.of(server.get(HostModel.ID), other)) {
                    Row taking = Models.get(HostModel.class).findById(serverId);
                    taking.set(HostModel.TAKES_BACKUPS, false);
                    Models.get(HostModel.class).save(taking);
                }
                assertThat(HohenheimSftp.takesComputers()).as("step 10: off").isFalse();
                assertThat(this.on(linesFor(home) + "borg list").said()).as("step 10: no word of the place")
                    .doesNotContain("Hohenheim");
                assertThat(this.connections()).as("step 10: nothing came in").hasSize(known);
            }
        } finally {
            run(List.of("docker", "rm", "-f", COMPUTER));
            SecurityEvents.removeSink(told);
            if (web != null) {
                web.stop();
            }
            if (certificate != null) {
                Models.get(CertificateModel.class).delete(certificate);
            }
            for (String guesser : List.of(HOTEL, CAFE)) {
                BanService.INSTANCE.blockingNow(guesser).forEach(ban -> Models.get(BanModel.class).delete(ban));
            }
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.HTTP_PORT, httpBefore);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.HTTPS_PORT, httpsBefore);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.PROXY_PROTOCOL_TRUSTED_SOURCES, List.of());
            FakeHostVolumes.uninstall();
            if (other != null) {
                HostFixtures.remove(other);
            }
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

    /** The same place with a smaller limit than the form offers, open to whoever comes: 1 GB is too much to send here. */
    private record SmallPlace(BorgPlaceServe.@NonNull Place place) implements SshService {

        @Override
        public boolean claims(@NonNull String loginName) {
            return ComputerBackups.LOGIN.equals(loginName);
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
        public @NonNull SshProgram open(@NonNull SshPeer peer, @NonNull SshRequest request) {
            return new BorgPlaceServe(this.place.instanceId(), () -> new BorgPlaceServe.Admission.Admitted(this.place),
                String::valueOf, received -> { }, () -> { });
        }
    }

    private record Ran(int code, @NonNull String said) {
    }

    /** @return the lines the page gives a computer, for a Hohenheim that is reached at that socket */
    private static @NonNull String linesFor(@NonNull ServerSocket door) {
        String before = ServerSettings.VALUES.getValue(ServerSettings.Network.MAIN_URL);
        ServerSettings.VALUES.setValue(ServerSettings.Network.MAIN_URL, "https://localhost:" + door.getLocalPort());
        try {
            return ComputerBackups.overHttps() + "\n";
        } finally {
            ServerSettings.VALUES.setValue(ServerSettings.Network.MAIN_URL, before);
        }
    }

    /**
     * @return where what connects reaches the proxy as a visitor from {@code address}, as through a server that stands
     *         in front of Hohenheim; closing it leaves what is connected
     */
    private static @NonNull ServerSocket cameFrom(@NonNull String address, int httpsPort) throws IOException {
        ServerSocket door = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
        byte[] header = ProxyProtocolV2.encode(new InetSocketAddress(address, 4242),
            new InetSocketAddress("198.51.100.8", 443));
        Thread.startVirtualThread(() -> {
            while (!door.isClosed()) {
                try {
                    Socket client = door.accept();
                    Socket proxy = new Socket(InetAddress.getLoopbackAddress(), httpsPort);
                    proxy.getOutputStream().write(header);
                    Thread.startVirtualThread(() -> pour(client, proxy));
                    Thread.startVirtualThread(() -> pour(proxy, client));
                } catch (IOException closed) {
                    // The step ended, or the proxy did.
                }
            }
        });
        return door;
    }

    private static void pour(@NonNull Socket from, @NonNull Socket to) {
        try (from; to) {
            from.getInputStream().transferTo(to.getOutputStream());
        } catch (IOException closed) {
            // One end left.
        }
    }

    /** @return what the place held after its last connection */
    private long held() {
        return Models.get(BackupPlaceModel.class).find().where(BackupPlaceModel.INSTANCE_ID.eq(this.place)).first()
            .get(BackupPlaceModel.HELD_BYTES);
    }

    /** @return when the last finished backup arrived, null for none */
    private @Nullable Instant lastBackup() {
        return Models.get(BackupPlaceModel.class).find().where(BackupPlaceModel.INSTANCE_ID.eq(this.place)).first()
            .get(BackupPlaceModel.LAST_BACKUP_AT);
    }

    /** @return what became of each connection, oldest first */
    private @NonNull List<String> outcomes() {
        return this.connections().stream().map(row -> row.get(BackupConnectionModel.OUTCOME)).toList();
    }

    /** Starts a backup of the computer that takes seconds (its process id in /tmp/pid), and waits until some arrived. */
    private void slow(@NonNull String name) throws Exception {
        this.on("rm -rf ~/.cache/borg/*/lock.*; held=$(du -sk /seen | cut -f1);"
            + " setsid borg create --lock-wait 5 --upload-ratelimit 10000 $R::" + name + " ~/files >/tmp/said 2>&1 &"
            + " echo $! > /tmp/pid; while [ $(du -sk /seen | cut -f1) -lt $((held + 1000)) ]; do sleep 0.05; done", 0);
    }

    private void enabled(@NonNull UUID account, boolean enabled) {
        Models.get(UserModel.class).find().where(UserModel.ID.eq(account)).assign(UserModel.ENABLED, enabled)
            .updateAll();
    }

    /** Moves something in the place itself, as the root its helpers are. */
    private void inPlace(@NonNull String image, @NonNull Path folder, @NonNull String command) throws Exception {
        assertThat(run(List.of("docker", "run", "--rm", "--network", "none", "-v", folder + ":/place", "--entrypoint",
            "sh", image, "-c", command)).code()).as(command).isZero();
    }

    /**
     * @return the helper containers that serve the place now; of this test's own Hohenheim alone, as another live test
     *         beside it has a place with the same number
     */
    private @NonNull String helpers() {
        try {
            return run(List.of("docker", "ps", "-a", "--no-trunc", "--format", "{{.Names}} {{.Status}} {{.Command}}",
                "--filter", "label=hohenheim.borg-place=" + this.place, "--filter", "name=" + ControllerScope.handle(
                    ControllerScope.KIND_BORG, HostModel.localHostId() + "-in" + this.place + "-"))).said();
        } catch (IOException | InterruptedException failed) {
            throw new IllegalStateException(failed);
        }
    }

    /** @return the place's page as somebody reads it who may press nothing on it */
    private @NonNull ComputerBackupsView page(@NonNull Row app) {
        return ComputerBackups.view(app, null, () -> null, null, "", null, false, String::valueOf,
            ComputerBackups.Presses.NONE);
    }

    /** @return the connections of the place, oldest first */
    private @NonNull List<Row> connections() {
        return Models.get(BackupConnectionModel.class).find()
            .where(BackupConnectionModel.INSTANCE_ID.eq(this.place)).orderBy(BackupConnectionModel.ID, SortOrder.ASC).all();
    }

    /** Waits until Hohenheim recorded this many connections: it does so a moment after the client's end. */
    private void settled(int connections) {
        Poll.until("the connection is recorded", Duration.ofSeconds(20),
            () -> this.connections().size() >= connections);
    }

    /** Starts "the computer": one container that stays, so each command costs its own time alone. */
    private void computer(@NonNull String image, int port, @NonNull Path places) throws Exception {
        String ssh = "-i /root/key -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o LogLevel=ERROR";
        Ran started = run(List.of("docker", "run", "-d", "--init", "--name", COMPUTER, "--network", "host",
            // For the test alone: how much of a backup has arrived while it still runs.
            "-v", places + ":/seen:ro",
            // Step 4 reaches the same place by another port, which Borg takes for a repository that moved.
            "-e", "BORG_RELOCATED_REPO_ACCESS_IS_OK=yes", "-e", "HOME=/root", "-e", "BORG_BASE_DIR=/root", "-e", "BORG_PASSPHRASE=a phrase of this test",
            "-e", "BORG_EXIT_CODES=modern", "-e", "BORG_DELETE_I_KNOW_WHAT_I_AM_DOING=YES", "-e", "SSH=" + ssh,
            "-e", "P=" + port, "-e", "BORG_RSH=ssh " + ssh, "-e",
            "R=ssh://backup@127.0.0.1:" + port + "/./backups", "--entrypoint", "sleep", image, "600"));
        assertThat(started.code()).as("the computer: " + started.said()).isZero();
    }

    private @NonNull Ran on(@NonNull String script) throws Exception {
        long began = System.nanoTime();
        Ran ran = run(List.of("docker", "exec", COMPUTER, "/bin/sh", "-c", script));
        System.out.println((System.nanoTime() - began) / 1_000_000 + " ms: " + script);
        return ran;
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
