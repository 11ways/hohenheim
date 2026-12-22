package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.dns.DynamicDnsWay;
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
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.DatasourceProbe;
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
 * A server at a changing address keeps its name current on another Hohenheim (DynamicDnsClient), on afraid.org's
 * dyndns2 update address alike, and on afraid.org's own update address (a way of its own, DynamicDnsWays).
 *
 * Both servers are this app, as DnsZoneTakeOverTest has them: server A holds the zone, its apex address record with
 * its update token and a wildcard CNAME to it; server B is this app's own machine, set to keep that name current at
 * A's /nic/update through the assistant's tool. Between them stands the internet: a stub at a public-looking https
 * name relaying each report to A's real route, saying B's address as a proxy in front of A would
 * (X-Forwarded-For from the loopback, which A trusts), so B's address changes when the relay says another. No kernel
 * is involved: the protocol is HTTP and A's answer is its own name server's. The afraid.org steps play its dyndns2
 * update address as Dyn's documented dyndns2 API answers (help.dyn.com/remote-access-api: perform-update and
 * return-codes), and its own update address in the words afraid.org answers: the refusals exactly as afraid.org
 * answered a made-up token from archdev on 2026-12-16, the confirmations as ddclient and ddns-updater read them;
 * nothing calls afraid.org.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class DynamicDnsClientJourneyTest extends HohenheimHttpTestBase {

    private static final String FIRST = "198.51.100.10";
    private static final String SECOND = "198.51.100.20";

    /** A made-up afraid.org update token: its last four characters are what a list or an alert may show. */
    private static final String AFRAID_TOKEN = "U2VjcmV0QWZyYWlkVG9rZW5Gb3JIb2hlbmhlaW0x";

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
                .startsWith("Stopped (badauth) until its name, way, update address, username or token is"
                    + " changed. Why: the update address refused the username or token");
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
                .startsWith("Not confirmed since ").contains("no answer its way recognises came (HTTP 502");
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

            // 11. afraid.org's own update address: the whole address with its token, called as it is at the first
            //     report (as at start), without credentials or a name; "Updated ..." confirms it with the address it
            //     names. The server's read and the list show the address by its host and a shortened tail only.
            String homeName = "home-" + tag + ".mooo.com";
            String afraidPath = "/dynamic/update.php";
            String afraidAddress = afraid.url(afraidPath + "?" + AFRAID_TOKEN);
            String shown = "https://freedns.afraid.org/...aW0x";
            String updated = "Updated " + homeName + " to 203.0.113.9 in 0.123 seconds";
            AtomicReference<StubHost.Answer> afraidSays = new AtomicReference<>(plain(200, updated));
            afraid.serveBy(afraidPath, request -> afraidSays.get());
            Map<String, Object> byAddress = new HashMap<>();
            byAddress.put("code", serverCode);
            byAddress.put("hostname", homeName);
            byAddress.put("record_type", DnsRecordModel.TYPE_A);
            byAddress.put("way", "afraid_update_address");
            byAddress.put("update_url", afraidAddress);
            McpHttpSession.Answer setByAddress = admin.get().call("server_dyndns_set", byAddress);
            assertThat(setByAddress.error()).as("step 11: set by its update address: " + setByAddress.text())
                .isFalse();
            DynamicDnsClient.keep();
            assertThat(afraid.hits(afraidPath)).as("step 11: one report").isOne();
            StubHost.Request called = Objects.requireNonNull(afraid.last(afraidPath));
            assertThat(called.rawQuery()).as("step 11: the address as it is").isEqualTo(AFRAID_TOKEN);
            assertThat(called.headers().get("Authorization")).as("step 11: no credentials").isNull();
            Row home = nameOf(homeName);
            assertThat(home.get(DynamicDnsNameModel.LAST_ANSWER)).as("step 11: its own words").isEqualTo(updated);
            assertThat(home.get(DynamicDnsNameModel.ADDRESS)).as("step 11: the address").isEqualTo("203.0.113.9");
            assertThat(home.get(DynamicDnsNameModel.TOKEN)).as("step 11: no token of its own").isEmpty();
            assertThat(McpCalls.readLines(HostModel.MODEL_ID, serverId, TenantConduits.operator()))
                .as("step 11: the server's read").anySatisfy((label, value) -> {
                    assertThat(label).startsWith("Keeps " + homeName + " (A) current, DN");
                    assertThat(value).contains("the address in force is 203.0.113.9").contains("Reports to " + shown)
                        .doesNotContain(AFRAID_TOKEN);
                });
            McpHttpSession.Answer listed = admin.get().call("list", Map.of("kind", "dynamic_dns_name",
                "of", serverCode));
            assertThat(listed.error()).as("step 11: the list " + listed.text()).isFalse();
            assertThat(listed.text()).as("step 11: THE ASSERTION, the list row never holds the address whole")
                .contains(homeName).doesNotContain(AFRAID_TOKEN);

            // 12. On the timer, never before it, each of afraid.org's two words for an unchanged address confirms it.
            for (String unchanged : List.of("ERROR: Address 203.0.113.9 has not changed.",
                    "No IP change detected for " + homeName + " with IP 203.0.113.9, skipping update")) {
                afraidSays.set(plain(200, unchanged));
                int before = afraid.hits(afraidPath);
                DynamicDnsClient.keep();
                assertThat(afraid.hits(afraidPath)).as("step 12: not due yet").isEqualTo(before);
                clock = at(clock.plus(DynamicDnsClient.interval()));
                DynamicDnsClient.keep();
                assertThat(afraid.hits(afraidPath)).as("step 12: at its interval").isEqualTo(before + 1);
                home = nameOf(homeName);
                assertThat(home.get(DynamicDnsNameModel.LAST_ANSWER)).as("step 12: " + unchanged).isEqualTo(unchanged);
                assertThat(home.get(DynamicDnsNameModel.ADDRESS)).as("step 12: " + unchanged).isEqualTo("203.0.113.9");
                assertThat(home.get(DynamicDnsNameModel.UNCONFIRMED_SINCE)).as("step 12: confirmed").isNull();
            }

            // 13. Words its way does not read, and "Updated" without a 2xx, are unknown: never success, the last answer
            //     stands, tried again after 1, 2, 4, 8 and 16 minutes; past half an hour one attention item, whose
            //     words never hold the address whole.
            Duration unknownAt = clock.plus(DynamicDnsClient.interval());
            afraidSays.set(plain(200, "ERROR: Something unforeseen"));
            clock = at(unknownAt);
            DynamicDnsClient.keep();
            int hitsAt13 = afraid.hits(afraidPath);
            home = nameOf(homeName);
            assertThat(home.get(DynamicDnsNameModel.LAST_ANSWER)).as("step 13: the last answer stands")
                .startsWith("No IP change detected");
            assertThat(home.get(DynamicDnsNameModel.FAILURE)).as("step 13: why there was none")
                .isEqualTo("HTTP 200: ERROR: Something unforeseen");
            assertThat(say(DynamicDnsClient.stateOf(home))).as("step 13: not confirmed since")
                .startsWith("Not confirmed since ")
                .contains("no answer its way recognises came (HTTP 200: ERROR: Something unforeseen)");
            afraidSays.set(plain(503, updated));
            for (int minute : new int[] {0, 1, 2, 3, 7, 15, 29, 31}) {
                clock = at(unknownAt.plus(Duration.ofMinutes(minute)).plusSeconds(1));
                DynamicDnsClient.keep();
            }
            assertThat(afraid.hits(afraidPath) - hitsAt13).as("step 13: at 1, 3, 7, 15 and 31 minutes").isEqualTo(5);
            home = nameOf(homeName);
            assertThat(home.get(DynamicDnsNameModel.FAILURE)).as("step 13: Updated without a 2xx is no success")
                .isEqualTo("HTTP 503: " + updated);
            assertThat(home.get(DynamicDnsNameModel.LAST_ANSWER)).as("step 13: still not confirmed")
                .startsWith("No IP change detected");
            assertThat(itemsAbout(homeName)).as("step 13: one item past half an hour")
                .containsExactly("local cannot confirm " + homeName);
            assertThat(detailsAbout(homeName)).as("step 13: THE ASSERTION, the alert never holds the address whole")
                .hasSize(1).noneMatch(detail -> detail.contains(AFRAID_TOKEN));

            // 14. afraid.org's refusal of an unknown token stops the name with its own words: one attention item, no
            //     retry; the newer form's refusal alike, once a changed address starts the name afresh.
            afraidSays.set(plain(200, "ERROR: Invalid update URL (2)"));
            clock = at(clock.plus(Duration.ofHours(1)));
            DynamicDnsClient.keep();
            int hitsAt14 = afraid.hits(afraidPath);
            home = nameOf(homeName);
            assertThat(home.get(DynamicDnsNameModel.LAST_ANSWER)).as("step 14: its words")
                .isEqualTo("ERROR: Invalid update URL (2)");
            assertThat(say(DynamicDnsClient.stateOf(home))).as("step 14: stopped, and why").startsWith(
                "Stopped (ERROR: Invalid update URL (2)) until its name, way, update address, username or token is"
                    + " changed. Why: the update address knows no record by this address");
            assertThat(itemsAbout(homeName)).as("step 14: one attention item")
                .containsExactly("local stopped keeping " + homeName + " current");
            clock = at(clock.plus(Duration.ofHours(2)));
            DynamicDnsClient.keep();
            assertThat(afraid.hits(afraidPath)).as("step 14: no retry").isEqualTo(hitsAt14);
            String syncPath = "/u/" + AFRAID_TOKEN + "/";
            String notFound = "Couldn't find any matching DNS records via randomkey method!";
            afraid.serve(syncPath, plain(200, notFound));
            byAddress.put("update_url", afraid.url(syncPath));
            assertThat(admin.get().call("server_dyndns_set", byAddress).error()).as("step 14: the address changed")
                .isFalse();
            DynamicDnsClient.keep();
            assertThat(afraid.hits(syncPath)).as("step 14: reported at once").isOne();
            assertThat(say(DynamicDnsClient.stateOf(nameOf(homeName)))).as("step 14: stopped by the newer form")
                .startsWith("Stopped (" + notFound + ") until its name, way, update address, username or token is"
                    + " changed. Why: the update address knows no record by this address");
            assertThat(McpCalls.readLines(HostModel.MODEL_ID, serverId, TenantConduits.operator()))
                .as("step 14: the newer form shown shortened too").anySatisfy((label, value) -> {
                    assertThat(label).startsWith("Keeps " + homeName);
                    assertThat(value).contains("Reports to " + shown).doesNotContain(AFRAID_TOKEN);
                });

            // 15. A way this build does not carry out is refused at the write; a name holding one (written by a newer
            //     peer) is stopped with words before anything is sent, its address shortened; and a token-bearing
            //     address typed into the dyndns2 way is shortened too, only a plain /nic/update shown whole.
            Map<String, Object> pigeon = new HashMap<>(byAddress);
            pigeon.put("way", "carrier_pigeon");
            assertThat(admin.get().call("server_dyndns_set", pigeon).error()).as("step 15: refused").isTrue();
            Row unknownWay = nameOf(homeName);
            unknownWay.set(DynamicDnsNameModel.WAY, "hohenheim:carrier_pigeon");
            assertThat(DynamicDnsClient.stopped(unknownWay)).as("step 15: stopped").isTrue();
            assertThat(say(DynamicDnsClient.stateOf(unknownWay))).as("step 15: in words").isEqualTo(
                "Stopped: this server reports by no way named hohenheim:carrier_pigeon; it reports again once its way"
                    + " is changed");
            assertThat(DynamicDnsClient.shownAddress(unknownWay)).as("step 15: shortened").isEqualTo(shown);
            unknownWay.set(DynamicDnsNameModel.WAY, DynamicDnsWay.DYNDNS2.toString());
            assertThat(DynamicDnsClient.shownAddress(unknownWay)).as("step 15: shortened under dyndns2 too")
                .isEqualTo(shown);
            assertThat(DynamicDnsClient.shownAddress(nameOf(afraidName))).as("step 15: a plain /nic/update whole")
                .isEqualTo("https://freedns.afraid.org/nic/update");

            // 16. The names' reads, the attention items and the server's read, stay flat as names grow.
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(DynamicDnsNameModel.class)
                .getResolvedDatasource());
            Runnable reads = () -> {
                DynamicDnsClient.needingAttention();
                McpCalls.readLines(HostModel.MODEL_ID, serverId, TenantConduits.operator());
            };
            DatasourceProbe.Statements few = statementsOf(probe, reads);
            for (int i = 1; i <= 2; i++) {
                Map<String, Object> more = new HashMap<>(byAddress);
                more.put("hostname", "more-" + i + "-" + tag + ".mooo.com");
                assertThat(admin.get().call("server_dyndns_set", more).error()).as("step 16: one more").isFalse();
            }
            few.requireFlat(statementsOf(probe, reads), "step 16: THE ASSERTION, flat as names grow");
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

    /** @return the details of the attention items naming the name, in English */
    private static List<String> detailsAbout(String hostname) {
        return AttentionCollector.hosts().stream().filter(item -> say(item.title()).contains(hostname))
            .map(item -> say(Objects.requireNonNull(item.detail()))).toList();
    }

    /** @return an afraid.org answer: one line of plain text */
    private static StubHost.Answer plain(int status, String line) {
        return new StubHost.Answer(status, "text/plain", line.getBytes(StandardCharsets.UTF_8), Map.of());
    }

    /** @return the statements the work runs once warm, on this thread, the model caches' freshness checks left out */
    private static DatasourceProbe.Statements statementsOf(DatasourceProbe probe, Runnable work) {
        work.run();
        DatasourceProbe.Statements all;
        try (DatasourceProbe.Armed ignored = probe.measuringOnlyThisThread()) {
            all = probe.statementsOf(work);
        }
        return new DatasourceProbe.Statements(rowReads(all.prepared()), rowReads(all.executed()));
    }

    private static List<String> rowReads(List<String> statements) {
        return statements.stream().filter(sql -> !sql.contains("\"zenit_model_generations\"")).toList();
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
