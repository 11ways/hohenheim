package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.dns.DnsZoneSnapshot;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.hohenheim.test.DnsFixtures;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.tls.FakeAcmeServer;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.xbill.DNS.Name;
import org.xbill.DNS.Type;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.after;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.awaitSyncs;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.fork;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.link;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A linked server's certificate proven through its master's zone: Robbedoes here is the primary of a zone, Kuifje
 * forked and linked runs no DNS server of its own, and an app on Kuifje takes a certificate for a name under that zone
 * by DNS-01, its challenge record written and served on Robbedoes as a generated ACME row of a linked server and gone
 * after, at the order and at its renewal; every refusal names what is missing, and a row an order left is swept after
 * an hour, never before.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class LinkedServerCertificateJourneyTest {

    private static final String MASTER_HOST = "robbedoes.cluster.test";
    private static final String KUIFJE_HOST = "kuifje.cluster.test";

    /** A well-formed ACME DNS-01 value: 43 base64url letters. */
    private static final String LEFT_VALUE = "LeftByAnOrderThatNeverGotToRemoveItsOwnRow0";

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
    void anAppOnALinkedServerTakesACertificateOrderedAndRenewedThroughItsMastersZone() throws Exception {
        String tag = "lc" + Long.toString(System.nanoTime(), 36);
        String zone = tag + ".example";
        String name = "vpn." + zone;
        int zoneId = DnsFixtures.createZone(zone);
        DnsZoneStore.INSTANCE.reload();
        Duration offset = Now.offset();
        // What the CA found on Robbedoes at each validation: whether its name server served the challenge, and the row.
        List<String> found = new CopyOnWriteArrayList<>();
        try (FakeAcmeServer ca = new FakeAcmeServer()) {
            ca.validateDnsWith((token, identifier) -> {
                String seen = seenOnMaster(zoneId, zone, identifier);
                found.add(identifier + ": " + seen);
                return identifier.equals(name) && seen.startsWith("served ");
            });
            ForkedHohenheim kuifje = fork(directory, "Kuifje", KUIFJE_HOST, MASTER_HOST, APP.port(), OPENED);
            assertThat(kuifje.ask("acme " + ca.directoryUrl())).as("Kuifje orders from the CA").isEqualTo("ok");
            assertThat(kuifje.ask("proxy " + ClusterJourneys.closedPort())).as("Kuifje's proxy").startsWith("proxy ");
            String app = after("app ", kuifje.ask("order-app vpn-" + tag + " - -")).split(" ")[0];
            String handOver = "hand-cert " + app + " " + name + " /certs";

            // 1. Linked with no server yet, Kuifje answers no zone of the name: refused, saying no server is linked.
            assertThat(kuifje.ask(handOver)).as("step 1: no link").startsWith("refused ")
                .contains("holds no certificate for " + name)
                .contains("and it is linked with no other Hohenheim server whose zone could cover them");

            // 2. Linked: a name no zone of Robbedoes or Kuifje covers is refused naming both.
            link("Kuifje", KUIFJE_HOST, kuifje);
            awaitSyncs();
            String elsewhere = "vpn.elsewhere-" + zone;
            assertThat(kuifje.ask("hand-cert " + app + " " + elsewhere + " /certs")).as("step 2: no zone holds it")
                .contains("Neither this server nor Robbedoes answers a zone covering " + elsewhere + " as its primary");

            // 3. Robbedoes no longer knows the link: it refuses, and the words say so.
            Row kuifjeRow = Models.get(LinkedServerModel.class).find().noCache()
                .where(LinkedServerModel.NAME.eq("Kuifje")).first();
            Instant confirmed = kuifjeRow.get(LinkedServerModel.CONFIRMED_AT);
            kuifjeRow.set(LinkedServerModel.CONFIRMED_AT, null);
            Models.get(LinkedServerModel.class).save(kuifjeRow);
            try {
                assertThat(kuifje.ask(handOver)).as("step 3: the master refuses")
                    .contains("Robbedoes refused to take the challenge record for " + name);
            } finally {
                kuifjeRow.set(LinkedServerModel.CONFIRMED_AT, confirmed);
                Models.get(LinkedServerModel.class).save(kuifjeRow);
            }

            // 4. Robbedoes does not answer: refused, saying it is unknown whether its zone covers the name.
            assertThat(kuifje.ask("cut")).isEqualTo("ok");
            try {
                assertThat(kuifje.ask(handOver)).as("step 4: the master is silent")
                    .contains("Robbedoes did not answer, so whether its zone covers " + name + " is unknown");
            } finally {
                assertThat(kuifje.ask("mend")).isEqualTo("ok");
            }
            assertThat(kuifje.ask("hand-state " + app + " /certs")).as("steps 1-4: nothing was handed over")
                .isEqualTo("hand-state gone");

            // 5. Ordered for the app through Robbedoes's zone: the CA found the challenge served there, written as a
            //    generated ACME row of a linked server, gone once the order ended, and the app holds the chain.
            assertThat(kuifje.ask(handOver)).as("step 5: ordered").isEqualTo("handed " + name + " ordering true");
            Poll.until("step 5: the ordered certificate reached the app", Duration.ofSeconds(60),
                () -> asked(kuifje, "hand-state " + app + " /certs").matches("hand-state \\d+ true -"));
            assertThat(found).as("step 5: what the CA found on Robbedoes")
                .containsExactly(name + ": served acme/acme/hohenheim:linked_server");
            assertThat(challengeRows(zoneId)).as("step 5: the challenge is gone after the order").isEmpty();
            String chain = kuifje.ask("app-file " + app + " /certs/fullchain.pem");
            assertThat(chain).as("step 5: the app holds the chain").endsWith(" true");
            assertThat(kuifje.ask("app-file " + app + " /certs/privkey.pem")).as("step 5: and the key")
                .isNotEqualTo("app-file none");

            // 6. Renewed as the renewal sweep renews: the same way through Robbedoes, and the app takes the new chain.
            assertThat(kuifje.ask("renew-cert " + name)).as("step 6: renewed").isEqualTo("renewed true");
            Poll.until("step 6: the renewed chain reached the app", Duration.ofSeconds(60),
                () -> !asked(kuifje, "app-file " + app + " /certs/fullchain.pem").equals(chain));
            assertThat(found).as("step 6: the renewal's challenge on Robbedoes").containsExactly(
                name + ": served acme/acme/hohenheim:linked_server", name + ": served acme/acme/hohenheim:linked_server");
            assertThat(challengeRows(zoneId)).as("step 6: gone after the renewal").isEmpty();

            // 7. Only a well-formed challenge name is taken; a row a linked server's order left behind stays within
            //    the hour and is swept after it.
            assertThat(LinkedChallenges.answer(Map.of("op", LinkedChallenges.OP_PUBLISH,
                    "name", "_acme-challenge.bad name." + zone, "value", LEFT_VALUE)))
                .as("step 7: a malformed name is refused, nothing written").isNull();
            assertThat(LinkedChallenges.answer(Map.of("op", LinkedChallenges.OP_PUBLISH,
                    "name", "_acme-challenge.left." + zone, "value", LEFT_VALUE)))
                .as("step 7: written for a linked server").containsEntry("served", true);
            LinkedChallenges.sweep();
            assertThat(challengeRows(zoneId)).as("step 7: kept within the hour").hasSize(1);
            Now.setOffset(offset.plus(LinkedChallenges.LEFT_AFTER).plusMinutes(1));
            assertThat(LinkedChallenges.sweep()).as("step 7: swept after it").isPositive();
            assertThat(challengeRows(zoneId)).as("step 7: nothing is left").isEmpty();

            // 8. The link ends and the zone goes with it: renewed by HTTP-01, as Kuifje's own proxy answers the name.
            List<String> byHttp = new CopyOnWriteArrayList<>();
            ca.validateHttpWith((token, identifier) -> byHttp.add(identifier));
            assertThat(kuifje.ask("remove-master")).as("step 8: unlinked").startsWith("removed ");
            assertThat(kuifje.ask("renew-cert " + name)).as("step 8: renewed").isEqualTo("renewed true");
            assertThat(byHttp).as("step 8: over HTTP").containsExactly(name);
            assertThat(found).as("step 8: no zone was asked").hasSize(2);
        } finally {
            Now.setOffset(offset);
            HardDeletes.where(Models.get(DnsRecordModel.class), DnsRecordModel.ZONE_ID.eq(zoneId));
            HardDeletes.byId(Models.get(DnsZoneModel.class), zoneId);
            DnsZoneStore.INSTANCE.reload();
        }
    }

    /**
     * @return "served" or "unserved" for whether Robbedoes's name server serves a challenge of the identifier, then
     *         each row of it as {@code generated_by/managed_by/generated_for_model}
     */
    private static String seenOnMaster(int zoneId, String zone, String identifier) {
        String owner = "_acme-challenge." + identifier.substring(0, identifier.length() - zone.length() - 1);
        DnsZoneSnapshot snapshot = DnsZoneStore.INSTANCE.getZone(zone);
        boolean served;
        try {
            served = snapshot != null && snapshot.getRrset(Name.fromString(owner + "." + zone + "."), Type.TXT) != null;
        } catch (Exception unreadable) {
            served = false;
        }
        List<String> rows = new ArrayList<>();
        for (Row row : Models.get(DnsRecordModel.class).find().noCache().where(DnsRecordModel.ZONE_ID.eq(zoneId))
                .and(DnsRecordModel.NAME.eq(owner)).and(DnsRecordModel.TYPE.eq(DnsRecordModel.TYPE_TXT)).all()) {
            rows.add(row.get(DnsRecordModel.GENERATED_BY) + "/" + row.get(DnsRecordModel.MANAGED_BY) + "/"
                + row.get(DnsRecordModel.GENERATED_FOR_MODEL));
        }
        return (served ? "served " : "unserved ") + String.join(",", rows);
    }

    /** @return the challenge rows of the zone */
    private static List<Row> challengeRows(int zoneId) {
        return Models.get(DnsRecordModel.class).find().noCache().where(DnsRecordModel.ZONE_ID.eq(zoneId))
            .and(DnsRecordModel.TYPE.eq(DnsRecordModel.TYPE_TXT)).all();
    }

    /** @return the child's answer, for a poll that cannot throw */
    private static String asked(ForkedHohenheim child, String command) {
        try {
            return child.ask(command);
        } catch (Exception failed) {
            throw new IllegalStateException(failed);
        }
    }
}
