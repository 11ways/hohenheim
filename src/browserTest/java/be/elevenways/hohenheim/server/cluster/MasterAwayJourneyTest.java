package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.ReleaseOperationModel;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.ProxyTestSupport;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.tls.FakeAcmeServer;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.operation.OperationRunModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.delivery.server.DeliveryModel;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import be.elevenways.zenit.server.peer.PeerRecords;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.after;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.awaitSyncs;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.fork;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.link;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.settle;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A linked server whose master is away and whose code numbers are used up: Kuifje, forked and linked to Robbedoes
 * here, still tells what is wrong, mails it, backs up, renews a certificate and deploys, each record written at once
 * without its code; when Robbedoes answers again every record has one, none twice in the cluster.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class MasterAwayJourneyTest {

    private static final String MASTER_HOST = "robbedoes.cluster.test";
    private static final String KUIFJE_HOST = "kuifje.cluster.test";

    /** The kinds of the records the steps make on Kuifje, each kind's code by its first letters. */
    private static final Map<Identifier, String> MADE = new LinkedHashMap<>();

    static {
        MADE.put(DeliveryModel.MODEL_ID, "ND");
        MADE.put(NotificationInboxModel.MODEL_ID, "N");
        MADE.put(InstanceBackupModel.MODEL_ID, "BK");
        MADE.put(CertificateModel.MODEL_ID, "C");
        MADE.put(ReleaseOperationModel.MODEL_ID, "RL");
        MADE.put(InstanceModel.MODEL_ID, "AP");
        MADE.put(OperationRunModel.MODEL_ID, "RUN");
    }

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app()
        .withSetting(HohenheimSettings.Cluster.NAME, "Robbedoes")
        .withSetting(ServerSettings.Network.MAIN_URL, "https://" + MASTER_HOST);

    @TempDir
    static Path directory;

    /** Everything opened here, closed newest first: an outbound fixture only closes while it is the newest. */
    private static final Deque<AutoCloseable> OPENED = new ArrayDeque<>();

    @AfterAll
    static void tearDown() throws Exception {
        while (!OPENED.isEmpty()) {
            OPENED.pop().close();
        }
        for (Row linked : Models.get(LinkedServerModel.class).find().all()) {
            ClusterRecords.forget(linked.get(LinkedServerModel.ID));
        }
        Models.get(LinkedServerModel.class).find().delete();
    }

    @Test
    void aServerOutOfNumbersStillAlertsBacksUpRenewsAndDeploysWhileItsMasterIsAway() throws Exception {
        String hostname = "shop.kuifje.example";
        Path backups = Files.createDirectories(directory.resolve("backups"));
        try (FakeAcmeServer ca = new FakeAcmeServer()) {
            ForkedHohenheim kuifje = fork(directory, "Kuifje", KUIFJE_HOST, MASTER_HOST, APP.port(), OPENED);
            assertThat(kuifje.ask("acme " + ca.directoryUrl())).as("Kuifje orders from the CA").isEqualTo("ok");
            int proxy = Integer.parseInt(after("proxy ", kuifje.ask("proxy " + ClusterJourneys.closedPort())));
            ca.validateHttpWith((token, name) -> name.equals(hostname) && answers(proxy, name, token));

            // 1. Kuifje as it runs on an ordinary day: linked, a site, an app with a storage for its backups, an app of
            //    releases and a mail address for its alerts. It holds numbers for hours: more than half a block of
            //    each kind, 25,000 runs (a busy server makes some 36,000 a day) and 500 deliveries at least.
            after("outside-site ", kuifje.ask("outside-site shop " + hostname));
            String ledger = after("app ", kuifje.ask("fake-app ledger")).split(" ")[0];
            assertThat(kuifje.ask("store-in " + ledger + " " + backups)).isEqualTo("ok");
            String shop = after("app ", kuifje.ask("image-app shop " + directory.resolve("data"))).split(" ")[0];
            assertThat(kuifje.ask("mail-ready ops@kuifje.example")).isEqualTo("ok");
            link("Kuifje", KUIFJE_HOST, kuifje);
            awaitSyncs();
            settle(kuifje);
            String peer = ClusterRecords.peerKey(Models.get(LinkedServerModel.class).find().noCache()
                .where(LinkedServerModel.NAME.eq("Kuifje")).first());
            assertThat(kuifje.ask("waiting")).as("step 1: every record has its code").isEqualTo("waiting -");
            assertThat(left(kuifje, "TR")).as("step 1: numbers for runs").isGreaterThan(25_000);
            assertThat(left(kuifje, "ND")).as("step 1: numbers for deliveries").isGreaterThan(500);

            // 2. Robbedoes falls silent and stays so until Kuifje's last number is given.
            assertThat(kuifje.ask("cut")).isEqualTo("ok");
            assertThat(after("no-numbers ", kuifje.ask("no-numbers"))).as("step 2: blocks used up").isNotEqualTo("0");
            assertThat(left(kuifje, "TR") + left(kuifje, "ND") + left(kuifje, "BK")).as("step 2: none left").isZero();

            // 3. An alert reaches the administrators' inboxes and the mail address.
            assertThat(kuifje.ask("alert robbedoes-is-away")).as("step 3: THE ASSERTION, told and mailed")
                .matches("alert [1-9]\\d* mailed robbedoes-is-away");

            // 4. The app's backup is made, its run read to its end, and its file lies in the storage.
            assertThat(kuifje.ask("press hohenheim:back_up_instance_now " + ledger))
                .as("step 4: THE ASSERTION, backed up").startsWith("pressed SUCCEEDED").doesNotContain("null");
            try (Stream<Path> files = Files.walk(backups)) {
                assertThat(files.filter(Files::isRegularFile).toList()).as("step 4: the backup's file").isNotEmpty();
            }

            // 5. A certificate ordered and renewed: the CA reads the challenge from Kuifje's own proxy.
            after("certificate ", kuifje.ask("certificate shop " + hostname));
            assertThat(kuifje.ask("renew-cert " + hostname)).as("step 5: THE ASSERTION, renewed")
                .isEqualTo("renewed true");

            // 6. The app of releases is deployed: a release of it, an app Kuifje makes by itself, serves.
            assertThat(kuifje.ask("press hohenheim:deploy_instance " + shop)).as("step 6: THE ASSERTION, deployed")
                .startsWith("pressed SUCCEEDED").doesNotContain("null");
            assertThat(kuifje.ask("serving shop")).as("step 6: its release serves the image")
                .endsWith(" " + FakeDockerDaemon.digestOf("fake/app:v1"));

            // 7. Each of those records is written, none has a code yet.
            Map<Identifier, String> keys = new LinkedHashMap<>();
            for (Identifier kind : MADE.keySet()) {
                String[] newest = after("newest ", kuifje.ask("newest " + kind)).split(" ");
                assertThat(newest).as("step 7: %s is written without its code", kind).hasSize(2).endsWith("none");
                keys.put(kind, newest[0]);
            }

            // 8. What a person makes under a name others keep from its first moment is refused in words.
            assertThat(kuifje.ask("app made-by-a-person")).as("step 8: an app").isEqualTo("refused No numbers are left"
                + " for new apps; this server gets more from its master when that answers.");

            // 9. Robbedoes answers again: its next check brings the blocks, every record here has a code of its kind,
            //    no code names two things in the cluster, and Robbedoes keeps the backup under the code it got.
            assertThat(kuifje.ask("mend")).isEqualTo("ok");
            assertThat(kuifje.ask("probe")).as("step 9: reached").startsWith("rows Robbedoes|managed_by|reachable|");
            assertThat(kuifje.ask("waiting")).as("step 9: THE ASSERTION, nothing waits").isEqualTo("waiting -");
            for (Map.Entry<Identifier, String> made : keys.entrySet()) {
                assertThat(kuifje.ask("code " + made.getKey() + " " + made.getValue()))
                    .as("step 9: the code of %s", made.getKey()).matches("code " + MADE.get(made.getKey()) + "\\d+");
            }
            List<String> there = List.of(after("codes ", kuifje.ask("codes")).split(";"));
            assertThat(there).as("step 9: no code twice on Kuifje").doesNotHaveDuplicates()
                .as("step 9: none of them Robbedoes's own").doesNotContainAnyElementsOf(
                    List.of(after("codes ", ForkedHohenheim.Child.answerHere("codes")).split(";")));
            settle(kuifje);
            String backup = keys.get(InstanceBackupModel.MODEL_ID);
            assertThat("code " + PeerRecords.read(peer, InstanceBackupModel.MODEL_ID, backup).code())
                .as("step 9: Robbedoes keeps the backup under its code")
                .isEqualTo(kuifje.ask("code " + InstanceBackupModel.MODEL_ID + " " + backup));
        }
    }

    /** @return the numbers of the prefix the server's blocks still hold */
    private static long left(ForkedHohenheim server, String prefix) throws Exception {
        return Long.parseLong(after("left ", server.ask("left " + prefix)));
    }

    /** @return whether the proxy on {@code port} answers the CA's read of the challenge for {@code name} */
    private static boolean answers(int port, String name, String token) {
        try {
            return ProxyTestSupport.rawRequest(port, name, "/.well-known/acme-challenge/" + token)
                .contains(token + ".");
        } catch (Exception unreachable) {
            return false;
        }
    }
}
