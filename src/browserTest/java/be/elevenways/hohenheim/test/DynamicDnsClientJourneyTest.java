package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.DynamicDnsNameModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.cms.AttentionCollector;
import be.elevenways.hohenheim.server.dns.DnsResponder;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.hohenheim.server.dns.DynamicDnsClient;
import be.elevenways.hohenheim.server.dns.DynamicDnsService;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.StubHost;
import org.junit.jupiter.api.Test;
import org.xbill.DNS.ARecord;
import org.xbill.DNS.DClass;
import org.xbill.DNS.Message;
import org.xbill.DNS.Name;
import org.xbill.DNS.Record;
import org.xbill.DNS.Section;
import org.xbill.DNS.Type;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A server at a changing address keeps its name current on another Hohenheim (DynamicDnsClient), and on afraid.org's
 * dyndns2 update address alike.
 *
 * Both servers are this app, as DnsZoneTakeOverTest has them: server A holds the zone, its apex address record with
 * its update token and a wildcard CNAME to it; server B is this app's own machine, set to keep that name current at
 * A's /nic/update through the assistant's tool. Between them stands the internet: a stub at a public-looking https
 * name relaying each report to A's real route, saying B's address as a proxy in front of A would
 * (X-Forwarded-For from the loopback, which A trusts), so B's address changes when the relay says another. No kernel
 * is involved: the protocol is HTTP and A's answer is its own name server's. The afraid.org step plays its update
 * address as Dyn's documented dyndns2 API answers (help.dyn.com/remote-access-api: perform-update and return-codes);
 * nothing calls afraid.org.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class DynamicDnsClientJourneyTest extends HohenheimHttpTestBase {

    private static final String FIRST = "198.51.100.10";
    private static final String SECOND = "198.51.100.20";

    @Test
    void aServerKeepsItsNameCurrentOnAnotherHohenheimAndAtAfraid() throws Exception {
        String tag = McpCalls.letters();
        String origin = "loeckout-" + tag + ".ddns.test";
        int zoneId = DnsFixtures.createZone(origin);
        int apex = DnsFixtures.record(zoneId, "@", DnsRecordModel.TYPE_A, "192.0.2.1");
        DnsFixtures.record(zoneId, "*", DnsRecordModel.TYPE_CNAME, origin + ".");
        String token = DynamicDnsService.mintFor(apex);
        DnsZoneStore.INSTANCE.reload();
        Row local = Objects.requireNonNull(Models.get(HostModel.class).find()
            .where(HostModel.NAME.eq(HostModel.LOCAL_HOST_NAME)).first(), "the world has this machine's server");
        int serverId = local.get(HostModel.ID);
        String serverCode = McpCalls.code(HostModel.MODEL_ID, serverId, TenantConduits.operator());
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        // A session is opened at each call: the journey's clock runs past an idle session's life.
        Supplier<McpHttpSession> admin = () -> McpCalls.presetSession(mcp, endpoint,
            TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
        AtomicReference<String> seenAs = new AtomicReference<>(FIRST);
        AtomicBoolean aDown = new AtomicBoolean(false);
        Duration clock = Duration.ZERO;
        try (StubHost internet = StubHost.startSecure("a-" + tag + ".ddns.peer.test");
             StubHost afraid = StubHost.startSecure("freedns.afraid.org")) {
            internet.serveBy("/nic/update", request -> aDown.get()
                ? new StubHost.Answer(502, "text/html", "<html>Bad Gateway</html>".getBytes(StandardCharsets.UTF_8),
                    Map.of())
                : DnsFixtures.relayed(requestTo("/nic/update?" + Objects.requireNonNullElse(request.rawQuery(), ""))
                    .header("Authorization", Objects.requireNonNullElse(request.headers().get("Authorization"), ""))
                    .header("X-Forwarded-For", seenAs.get())));

            // 1. The operator sets B to keep A's apex current at A's /nic/update with A's token, through the tool;
            //    nothing is reported yet and the server's read says so.
            McpHttpSession.Answer set = admin.get().call("server_dyndns_set", setting(serverCode, origin,
                internet.url("/nic/update"), token));
            assertThat(set.error()).as("step 1: the tool sets the name: " + set.text()).isFalse();
            assertThat(set.text()).as("step 1: by its code").contains("DN");
            Row name = nameOf(origin);
            assertThat(say(DynamicDnsClient.stateOf(name))).as("step 1: not reported yet")
                .isEqualTo("Not reported yet; the first report goes out within a minute");

            // 2. The first report: good, A's record holds B's address, the wildcard name answers it through A's own
            //    responder; the report named the name, no address, and the token as the Basic password.
            long serialBefore = serialOf(zoneId);
            DynamicDnsClient.keep();
            assertThat(internet.hits("/nic/update")).as("step 2: one report").isOne();
            StubHost.Request sent = Objects.requireNonNull(internet.last("/nic/update"));
            assertThat(sent.rawQuery()).as("step 2: the name alone, no myip").isEqualTo("hostname=" + origin);
            assertThat(new String(Base64.getDecoder().decode(Objects.requireNonNull(sent.headers().get(
                "Authorization")).substring("Basic ".length())), StandardCharsets.UTF_8))
                .as("step 2: the token as the password").isEqualTo("hohenheim:" + token);
            name = nameOf(origin);
            assertThat(name.get(DynamicDnsNameModel.LAST_ANSWER)).as("step 2: good").isEqualTo("good");
            assertThat(name.get(DynamicDnsNameModel.ADDRESS)).as("step 2: the address in force").isEqualTo(FIRST);
            assertThat(recordValue(apex)).as("step 2: A's record holds B's address").isEqualTo(FIRST);
            assertThat(serialOf(zoneId)).as("step 2: A's zone moved on").isGreaterThan(serialBefore);
            assertThat(answered("www." + origin)).as("step 2: the wildcard name answers it").containsExactly(FIRST);
            assertThat(McpCalls.readLines(HostModel.MODEL_ID, serverId, TenantConduits.operator()))
                .as("step 2: the server's read says where it stands")
                .anySatisfy((label, value) -> {
                    assertThat(label).startsWith("Keeps " + origin + " (A) current, DN");
                    assertThat(value).contains("(good); the address in force is " + FIRST)
                        .contains("Reports to " + internet.url("/nic/update"));
                });

            // 3. Not due before its interval; at it, unchanged: nochg, and nothing written on A.
            DynamicDnsClient.keep();
            assertThat(internet.hits("/nic/update")).as("step 3: not due yet").isOne();
            long serialAt3 = serialOf(zoneId);
            clock = at(clock.plus(DynamicDnsClient.interval()));
            DynamicDnsClient.keep();
            assertThat(internet.hits("/nic/update")).as("step 3: reported at its interval").isEqualTo(2);
            assertThat(nameOf(origin).get(DynamicDnsNameModel.LAST_ANSWER)).as("step 3: nochg").isEqualTo("nochg");
            assertThat(serialOf(zoneId)).as("step 3: no write on A").isEqualTo(serialAt3);

            // 4. B's address changes: the next report says it, A's record follows, and the wildcard name with it.
            seenAs.set(SECOND);
            clock = at(clock.plus(DynamicDnsClient.interval()));
            DynamicDnsClient.keep();
            name = nameOf(origin);
            assertThat(name.get(DynamicDnsNameModel.LAST_ANSWER)).as("step 4: good").isEqualTo("good");
            assertThat(name.get(DynamicDnsNameModel.ADDRESS)).as("step 4: the new address").isEqualTo(SECOND);
            assertThat(recordValue(apex)).as("step 4: A's record follows").isEqualTo(SECOND);
            assertThat(answered("www." + origin)).as("step 4: and the wildcard name").containsExactly(SECOND);

            // 5. A wrong token: badauth at once (a changed setting starts afresh), B stops that name and says why, one
            //    attention item, and no report follows however long it waits.
            assertThat(admin.get().call("server_dyndns_set", setting(serverCode, origin,
                internet.url("/nic/update"), "hdyn_wrongwrongwrongwrong")).error()).as("step 5: the token changed")
                .isFalse();
            DynamicDnsClient.keep();
            int hitsAt5 = internet.hits("/nic/update");
            name = nameOf(origin);
            assertThat(name.get(DynamicDnsNameModel.LAST_ANSWER)).as("step 5: badauth").isEqualTo("badauth");
            assertThat(say(DynamicDnsClient.stateOf(name))).as("step 5: stopped, and why")
                .startsWith("Stopped (badauth): the update address refused the username or token");
            assertThat(itemsAbout(origin)).as("step 5: one attention item")
                .containsExactly("local stopped keeping " + origin + " current");
            clock = at(clock.plus(Duration.ofHours(2)));
            DynamicDnsClient.keep();
            assertThat(internet.hits("/nic/update")).as("step 5: no retry").isEqualTo(hitsAt5);
            assertThat(recordValue(apex)).as("step 5: A's record untouched").isEqualTo(SECOND);

            // 6. The right token again: reported at once, nochg, and the item is gone.
            admin.get().call("server_dyndns_set", setting(serverCode, origin, internet.url("/nic/update"), token));
            DynamicDnsClient.keep();
            assertThat(nameOf(origin).get(DynamicDnsNameModel.LAST_ANSWER)).as("step 6: nochg").isEqualTo("nochg");
            assertThat(itemsAbout(origin)).as("step 6: nothing needs a person").isEmpty();

            // 7. A unreachable (its proxy answers 502): not confirmed, neither good nor refused; tried again after
            //    1, 2, 4, 8 and 16 minutes, never in between; past half an hour ONE attention item.
            aDown.set(true);
            Duration downAt = clock.plus(DynamicDnsClient.interval());
            clock = at(downAt);
            DynamicDnsClient.keep();
            int hitsAt7 = internet.hits("/nic/update");
            name = nameOf(origin);
            assertThat(name.get(DynamicDnsNameModel.LAST_ANSWER)).as("step 7: the last answer stands")
                .isEqualTo("nochg");
            assertThat(name.get(DynamicDnsNameModel.FAILURE)).as("step 7: why there was none")
                .isEqualTo("HTTP 502: <html>Bad Gateway</html>");
            assertThat(say(DynamicDnsClient.stateOf(name))).as("step 7: not confirmed since")
                .startsWith("Not confirmed since ").contains("no dyndns2 answer came (HTTP 502");
            assertThat(itemsAbout(origin)).as("step 7: not yet an item").isEmpty();
            for (int minute : new int[] {0, 1, 2, 3, 4, 6, 7, 10, 14, 15, 20, 29, 30, 31}) {
                clock = at(downAt.plus(Duration.ofMinutes(minute)).plusSeconds(1));
                DynamicDnsClient.keep();
            }
            assertThat(internet.hits("/nic/update") - hitsAt7).as("step 7: at 1, 3, 7, 15 and 31 minutes")
                .isEqualTo(5);
            assertThat(itemsAbout(origin)).as("step 7: THE ASSERTION, one item past half an hour")
                .containsExactly("local cannot confirm " + origin);

            // 8. A answers again: the next try confirms it by itself and the item goes.
            aDown.set(false);
            clock = at(downAt.plus(Duration.ofMinutes(63)).plusSeconds(1));
            DynamicDnsClient.keep();
            assertThat(internet.hits("/nic/update") - hitsAt7).as("step 8: the next try went out").isEqualTo(6);
            name = nameOf(origin);
            assertThat(name.get(DynamicDnsNameModel.LAST_ANSWER)).as("step 8: confirmed").isEqualTo("nochg");
            assertThat(name.get(DynamicDnsNameModel.UNCONFIRMED_SINCE)).as("step 8: since nothing").isNull();
            assertThat(itemsAbout(origin)).as("step 8: recovered").isEmpty();

            // 9. A revokes the token: B's next report is badauth and the name stops.
            DynamicDnsService.revokeFor(apex);
            clock = at(clock.plus(DynamicDnsClient.interval()));
            DynamicDnsClient.keep();
            int hitsAt9 = internet.hits("/nic/update");
            assertThat(nameOf(origin).get(DynamicDnsNameModel.LAST_ANSWER)).as("step 9: badauth")
                .isEqualTo("badauth");
            clock = at(clock.plus(Duration.ofHours(1)));
            DynamicDnsClient.keep();
            assertThat(internet.hits("/nic/update")).as("step 9: ended").isEqualTo(hitsAt9);

            // 10. afraid.org's shape: its account username and the record's update key as Basic credentials, its
            //     answers good then nochg with the address it read; a refused key would be badauth.
            String afraidName = "gobelijn-" + tag + ".mooo.com";
            AtomicInteger asked = new AtomicInteger();
            afraid.serveBy("/nic/update", request -> {
                String auth = Objects.requireNonNullElse(request.headers().get("Authorization"), "");
                boolean known = auth.equals("Basic " + Base64.getEncoder().encodeToString(
                    "jelle:afraid-key-0123456789".getBytes(StandardCharsets.UTF_8)));
                String line = !known ? "badauth" : asked.incrementAndGet() == 1 ? "good 203.0.113.7"
                    : "nochg 203.0.113.7";
                return new StubHost.Answer(200, "text/plain", line.getBytes(StandardCharsets.UTF_8), Map.of());
            });
            Map<String, Object> afraidSetting = setting(serverCode, afraidName,
                "https://freedns.afraid.org/nic/update", "afraid-key-0123456789");
            afraidSetting.put("username", "jelle");
            assertThat(admin.get().call("server_dyndns_set", afraidSetting).error()).as("step 10: set").isFalse();
            DynamicDnsClient.keep();
            StubHost.Request toAfraid = Objects.requireNonNull(afraid.last("/nic/update"));
            assertThat(toAfraid.rawQuery()).as("step 10: the dyndns2 request").isEqualTo("hostname=" + afraidName);
            assertThat(toAfraid.headers().get("User-Agent")).as("step 10: the client says who it is")
                .startsWith("Hohenheim");
            Row atAfraid = nameOf(afraidName);
            assertThat(atAfraid.get(DynamicDnsNameModel.LAST_ANSWER)).as("step 10: good").isEqualTo("good");
            assertThat(atAfraid.get(DynamicDnsNameModel.ADDRESS)).as("step 10: its address").isEqualTo("203.0.113.7");
            clock = at(clock.plus(DynamicDnsClient.interval()));
            DynamicDnsClient.keep();
            assertThat(nameOf(afraidName).get(DynamicDnsNameModel.LAST_ANSWER)).as("step 10: nochg")
                .isEqualTo("nochg");
        } finally {
            Now.setOffset(Duration.ZERO);
            for (Row name : Models.get(DynamicDnsNameModel.class).find()
                    .where(DynamicDnsNameModel.SERVER_ID.eq(serverId)).all()) {
                Models.get(DynamicDnsNameModel.class).delete(name);
            }
        }
    }

    /** @return the tool's arguments setting one A name under the server */
    private static Map<String, Object> setting(String server, String hostname, String url, String token) {
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("code", server);
        arguments.put("hostname", hostname);
        arguments.put("record_type", DnsRecordModel.TYPE_A);
        arguments.put("update_url", url);
        arguments.put("token", token);
        return arguments;
    }

    /** Moves the clock to {@code offset} past now. */
    private static Duration at(Duration offset) {
        Now.setOffset(offset);
        return offset;
    }

    private static Row nameOf(String hostname) {
        return Objects.requireNonNull(Models.get(DynamicDnsNameModel.class).find()
            .where(DynamicDnsNameModel.HOSTNAME.eq(hostname)).first(), hostname + " is kept current");
    }

    private static String say(Microcopy words) {
        return words.resolve(LocaleChain.ofTags("en"), Zenit.getMessageResolver());
    }

    /** @return the titles of the attention items naming the name */
    private static List<String> itemsAbout(String hostname) {
        return AttentionCollector.hosts().stream().map(AttentionItem::title).map(DynamicDnsClientJourneyTest::say)
            .filter(title -> title.contains(hostname)).toList();
    }

    /** @return the IPv4 addresses A's own responder answers for the name */
    private static List<String> answered(String name) throws Exception {
        Message answer = new DnsResponder(DnsZoneStore.INSTANCE).respond(Message.newQuery(
            Record.newRecord(Name.fromString(name + "."), Type.A, DClass.IN)));
        return Objects.requireNonNull(answer).getSection(Section.ANSWER).stream()
            .filter(record -> record instanceof ARecord).map(record -> ((ARecord) record).getAddress()
                .getHostAddress()).toList();
    }

    private static String recordValue(int recordId) {
        return Models.get(DnsRecordModel.class).find().noCache().where(DnsRecordModel.ID.eq(recordId)).first()
            .get(DnsRecordModel.VALUE);
    }

    private static long serialOf(int zoneId) {
        Integer serial = Models.get(DnsZoneModel.class).find().noCache().where(DnsZoneModel.ID.eq(zoneId)).first()
            .get(DnsZoneModel.SERIAL);
        return serial == null ? 0 : serial;
    }
}
