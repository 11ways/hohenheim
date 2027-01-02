package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.NotificationChannelModel;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.wording.Reader;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.text.InOrder;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.delivery.DeliveryChannel;
import be.elevenways.zenit.delivery.envelope.MailEnvelope;
import be.elevenways.zenit.delivery.server.Deliveries;
import be.elevenways.zenit.delivery.server.DeliveryModel;
import be.elevenways.zenit.delivery.server.DeliveryOutbox;
import be.elevenways.zenit.delivery.server.DeliveryRequest;
import be.elevenways.zenit.delivery.server.DeliveryStatus;
import be.elevenways.zenit.delivery.server.cms.DeliverySettingsLabels;
import be.elevenways.zenit.delivery.server.cms.MailWayResource;
import be.elevenways.zenit.delivery.server.transport.TransportNames;
import be.elevenways.zenit.delivery.server.ways.MailWayModel;
import be.elevenways.zenit.delivery.test.support.SmtpCatcher;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import be.elevenways.zenit.notifications.server.NotificationInboxOwners;
import be.elevenways.zenit.test.support.OutboundFixture;
import be.elevenways.zenit.test.support.StubHost;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static be.elevenways.hohenheim.test.ApiSupport.user;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The spam service Hohenheim uses and its notification channels through the real MCP endpoint as an administrator's
 * key: the service at an address checked, a word added, changed and removed, an address's reputation explained, and
 * every spam call refused while none is set; a channel made, read, changed, tested and deleted; each wrong call
 * refused by the argument it names, and a person who is no administrator refused.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
class HohenheimSpamNotificationToolsTest extends HohenheimHttpTestBase {

    private static final Pattern CHANNEL = Pattern.compile("NC\\d+");

    @Test
    void anAdministratorRunsTheSpamServiceAndItsChannelsByToolsAlone() throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        String tag = McpCalls.letters();
        McpHttpSession admin = McpCalls.presetSession(server, endpoint,
            TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
        String channel = null;
        try {
            // 1. The spam service and the channels are tools of their own; the one-per-button tools are gone, and so
            //    is the power tool: starting and stopping its own spam service are its app's tools.
            assertThat(admin.toolNames()).as("step 1: the tools")
                .contains("spam_service_set", "spam_service_test", "spam_word_set", "spam_reputation_read",
                    "notification_channel_set")
                .doesNotContain("spam_service_power", "spamservice_installation_start",
                    "spamservice_installation_test", "notification_channel_test");

            // 2. Against a running service: its status, a word added, changed, refused and removed, an address
            //    explained.
            String word = "relief" + tag;
            try (FakeSpamservice fake = FakeSpamservice.start(Map.of())) {
                McpHttpSession.Answer status = admin.call("spam_service_test", Map.of());
                assertThat(status.error()).as("step 2: " + status.text()).isFalse();
                assertThat(status.text()).as("step 2: the answer of the screen").contains("answers and accepts the key");

                McpHttpSession.Answer unscored = admin.call("spam_word_set", Map.of("word", word));
                assertThat(unscored.error()).as("step 2: a new word without a score: " + unscored.text()).isTrue();
                assertThat(unscored.text()).as("step 2: names what it needs").contains("score");
                McpHttpSession.Answer added = admin.call("spam_word_set", Map.of("word", word, "word_language", "nld",
                    "score", 40));
                assertThat(added.error()).as("step 2: " + added.text()).isFalse();
                assertThat(added.text()).as("step 2: added").contains(word + " added");
                McpHttpSession.Answer leet = admin.call("spam_word_set", Map.of("word", word, "word_language", "nld",
                    "leet", true));
                assertThat(leet.text()).as("step 2: the same word and language changes it").contains(word + " changed");
                Map<String, Object> stored = fake.words().values().iterator().next();
                assertThat(fake.words()).as("step 2: one entry").hasSize(1);
                assertThat(stored).as("step 2: the score left out stays, leet changed")
                    .containsEntry("score", 40).containsEntry("leet", true).containsEntry("language", "nld");
                assertThat(admin.call("spam_word_set", Map.of("word", word, "score", 5)).text())
                    .as("step 2: another language is another word").contains(word + " added");
                assertThat(fake.words()).as("step 2: two entries now").hasSize(2);
                McpHttpSession.Answer removed = admin.call("spam_word_set", Map.of("word", word, "word_language",
                    "nld", "remove", true));
                assertThat(removed.text()).as("step 2: removed").contains(word + " removed");
                assertThat(admin.call("spam_word_set", Map.of("word", word, "word_language", "nld", "remove", true))
                    .text()).as("step 2: removing it again finds nothing").contains("absent");

                McpHttpSession.Answer reputation = admin.call("spam_reputation_read", Map.of("ip", "203.0.113.9"));
                assertThat(reputation.error()).as("step 2: " + reputation.text()).isFalse();
                assertThat(reputation.text()).as("step 2: the address, its events and its net score")
                    .contains("203.0.113.9").contains("auth_failure").contains("net score:");
            }

            // 3. With no spam service set, its test and every spam write are refused in the screen's words.
            McpHttpSession.Answer unset = admin.call("spam_service_test", Map.of());
            assertThat(unset.error()).as("step 3: test: " + unset.text()).isTrue();
            assertThat(unset.text()).as("step 3: says none is set").contains("No spam service is set");
            assertThat(admin.call("spam_word_set", Map.of("word", word, "score", 1)).error())
                .as("step 3: no word while no spam service is set").isTrue();

            // 5. A channel: a create lacking its URL refused, then made, read without its URL, changed and refused.
            String hook = "http://127.0.0.1:1/hook-" + tag;
            McpHttpSession.Answer unaddressed = admin.call("notification_channel_set", Map.of("name", "ops " + tag,
                "format", "generic"));
            assertThat(unaddressed.error()).as("step 5: " + unaddressed.text()).isTrue();
            assertThat(unaddressed.text()).as("step 5: names what a create needs").contains("url");
            McpHttpSession.Answer made = admin.call("notification_channel_set", Map.of("name", "ops " + tag,
                "format", "generic", "url", hook));
            assertThat(made.error()).as("step 5: " + made.text()).isFalse();
            Matcher code = CHANNEL.matcher(made.text());
            assertThat(code.find()).as("step 5: answers the code: " + made.text()).isTrue();
            channel = code.group();
            String read = admin.call("read", Map.of("codes", List.of(channel))).text();
            assertThat(read).as("step 5: read back").contains("ops " + tag).doesNotContain(hook);
            assertThat(admin.call("list", Map.of("kind", "notification_channel", "search", tag)).text())
                .as("step 5: THE ASSERTION, found again by its code, its address never listed").contains(channel)
                .contains("ops " + tag).doesNotContain(hook);
            McpHttpSession.Answer changed = admin.call("notification_channel_set", Map.of("code", channel,
                "name", "alerts " + tag, "events", List.of("deploy_failed", "backup_failed")));
            assertThat(changed.error()).as("step 5: " + changed.text()).isFalse();
            Row row = Objects.requireNonNull(Models.get(NotificationChannelModel.class).find()
                .where(NotificationChannelModel.NAME.eq("alerts " + tag)).first(), "step 5: the changed channel");
            List<String> events = row.get(NotificationChannelModel.EVENTS);
            assertThat(events).as("step 5: its events").containsExactly("deploy_failed", "backup_failed");
            assertThat((String) row.get(NotificationChannelModel.FORMAT)).as("step 5: its format stays")
                .isEqualTo("generic");
            McpHttpSession.Answer unknown = admin.call("notification_channel_set", Map.of("code", channel,
                "events", List.of("no_such_event")));
            assertThat(unknown.error()).as("step 5: an unknown event: " + unknown.text()).isTrue();
            assertThat(unknown.text()).as("step 5: names the events").contains("events");

            // 6. Its test alert goes nowhere, and says so; its delete takes it away.
            McpHttpSession.Answer tested = admin.call("test", Map.of("code", channel));
            assertThat(tested.error()).as("step 6: " + tested.text()).isFalse();
            assertThat(tested.text()).as("step 6: whether it was sent").contains("test message: not sent");

            // 7. A person who is no administrator changes neither.
            McpHttpSession person = McpCalls.presetSession(server, endpoint,
                user("mcp-spam-" + tag + "@surface.test", "Mcp Spam"), "Mcp Spam");
            assertThat(person.call("spam_service_set", Map.of("use", "none")).error())
                .as("step 7: no spam service choice").isTrue();
            assertThat(person.call("notification_channel_set", Map.of("code", channel, "name", "taken " + tag))
                .error()).as("step 7: no channel change").isTrue();
            assertThat(person.call("list", Map.of("kind", "notification_channel")).text())
                .as("step 7: nor a list of them").doesNotContain(channel).doesNotContain("alerts " + tag);
            assertThat(person.call("list", Map.of("kind", "mail_way")).error()).as("step 7: nor of the ways").isTrue();

            McpHttpSession.Answer deleted = admin.call("delete", Map.of("code", channel));
            assertThat(deleted.error()).as("step 6: " + deleted.text()).isFalse();
            assertThat(Models.get(NotificationChannelModel.class).find()
                .where(NotificationChannelModel.NAME.eq("alerts " + tag)).first()).as("step 6: deleted").isNull();
            channel = null;
        } finally {
            if (channel != null) admin.call("delete", Map.of("code", channel));
        }
    }

    /**
     * How this installation's mail leaves, set by tools alone: a hub refused with a wrong token and kept with its own,
     * a mail server behind it, a mail through the hub, the next through the mail server while the hub is away and the
     * one after through the hub again, all kept over a restart; no secret is ever answered, and none goes to an address
     * it was not given for.
     */
    @Test
    void mailLeavesByTheNextWayWhileTheFirstIsAway() throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        String tag = McpCalls.letters();
        McpHttpSession admin = McpCalls.presetSession(server, endpoint,
            TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
        DeliveryOutbox before = Deliveries.outbox();
        String token = "zcm_right" + tag;
        try (StubHost hub = StubHost.startSecure("hub-" + tag + ".example.test");
             SmtpCatcher catcher = SmtpCatcher.start();
             OutboundFixture mailRoute = OutboundFixture.route("mail-" + tag + ".example.test", catcher.port())) {
            hub.serveBy("/zn/comms/hub/status", request -> request.headers().values().stream()
                    .anyMatch(("Bearer " + token)::equals) ? refusing(400, "invalid_request")
                : refusing(401, "invalid_token"));
            hub.serve("/zn/comms/hub/send", StubHost.Answer.ok("application/json", "{\"transaction_id\":\"ctx_1\"}"));
            Deliveries.install(DeliveryOutbox.fromSettings());

            // 1. No way yet: the settings page says so, and no mail can leave.
            assertThat(Deliveries.outbox().hasTransport(DeliveryChannel.MAIL)).as("step 1: no way").isFalse();
            assertThat(settingsPage()).as("step 1: the settings page says so")
                .contains("warnings reach the panel only");

            // 2. A hub with a wrong token is refused in words and stored nowhere, then accepted with its own.
            Map<String, Object> asked = Map.of("name", "Herald " + tag, "kind", "hub", "address", hub.host(),
                "port", hub.port(), "token", "zcm_wrong");
            McpHttpSession.Answer refused = admin.call("mail_way_set", asked);
            assertThat(refused.error()).as("step 2: " + refused.text()).isTrue();
            assertThat(refused.text()).as("step 2: why, never the token").contains("does not accept this token")
                .doesNotContain("zcm_wrong");
            HttpResponse<String> saved = adminPostForm("/admin/" + MailWayResource.SLUG + "/new", "name=Herald&kind=hub"
                + "&address=" + hub.host() + "&port=" + hub.port() + "&token=zcm_wrong");
            assertThat(rendered(saved.body())).as("step 2: the panel's own form refuses it alike")
                .contains("does not accept this token").doesNotContain("zcm_wrong");
            assertThat(Models.get(MailWayModel.class).find().count()).as("step 2: nothing stored").isZero();
            Map<String, Object> right = new HashMap<>(asked);
            right.put("token", token);
            String first = code(admin.call("mail_way_set", right), "step 2");

            // 3. A mail server that does not answer is refused; one that does stands behind the hub.
            Map<String, Object> mailServer = Map.of("name", "Own server " + tag, "kind", "server", "address",
                mailRoute.host(), "port", catcher.port(), "encryption", "none", "sender", "hh@example.test");
            Map<String, Object> dead = new HashMap<>(mailServer);
            dead.put("address", "nobody-" + tag + ".invalid");
            McpHttpSession.Answer unreachable = admin.call("mail_way_set", dead);
            assertThat(unreachable.error()).as("step 3: " + unreachable.text()).isTrue();
            assertThat(unreachable.text()).as("step 3: says it was tried").contains("it was tried and does not work");
            McpHttpSession.Answer inClear = admin.call("mail_way_set", Map.of("name", "Clear " + tag, "kind", "server",
                "address", mailRoute.host(), "port", catcher.port(), "encryption", "none", "username", "hh",
                "password", "never_in_clear", "sender", "hh@example.test"));
            assertThat(inClear.text()).as("step 3: a password never leaves unencrypted")
                .contains("never leaves without encryption").doesNotContain("never_in_clear");
            String second = code(admin.call("mail_way_set", mailServer), "step 3");
            assertThat(catcher.mails()).as("step 3: trying it sent nothing").isEmpty();
            assertThat(hub.hits("/zn/comms/hub/send")).as("step 3: nor did trying the hub").isZero();
            String read = admin.call("read", Map.of("codes", List.of(first, second))).text();
            assertThat(read).as("step 3: read without a secret").contains("Herald " + tag).contains("Own server " + tag)
                .doesNotContain(token);
            String listed = admin.call("list", Map.of("kind", "mail_way")).text();
            InOrder.assertThat(listed).as("step 3: THE ASSERTION, listed by their codes, the first tried first")
                .contains(first, second);
            assertThat(listed).as("step 3: by name, no secret").contains("Own server " + tag).doesNotContain(token);
            assertThat(settingsPage()).as("step 3: the settings page lists both by name and kind")
                .contains("Herald " + tag).contains("Notification hub").contains("Own server " + tag)
                .contains("Mail server").doesNotContain("warnings reach the panel only").doesNotContain(token);

            // 4. Its token goes to no other address, and a rename asks the hub nothing.
            McpHttpSession.Answer elsewhere = admin.call("mail_way_set", Map.of("code", first, "address",
                mailRoute.host()));
            assertThat(elsewhere.error()).as("step 4: " + elsewhere.text()).isTrue();
            assertThat(elsewhere.text()).as("step 4: says why")
                .contains("only to the address and port it was given for");
            int tried = hub.hits("/zn/comms/hub/status");
            assertThat(admin.call("mail_way_set", Map.of("code", first, "name", "Hub " + tag)).error())
                .as("step 4: renamed").isFalse();
            assertThat(hub.hits("/zn/comms/hub/status")).as("step 4: not tried again").isEqualTo(tried);

            // 4b. A test mail goes by the way it names alone, as the sender asked for, and a refusal is told in the hub's words.
            assertThat(admin.call("test", Map.of("code", second, "to", "ops@example.test", "sender",
                "abuse@example.test")).text()).as("step 4b: taken by the mail server").contains("handed off");
            assertThat(catcher.mails().getLast().header("From")).as("step 4b: as asked").isEqualTo("abuse@example.test");
            hub.serve("/zn/comms/hub/send", new StubHost.Answer(400, "application/json",
                "{\"error\":{\"type\":\"invalid_request\",\"message\":\"This project sends as hh@example.test\"}}"
                    .getBytes(UTF_8), Map.of()));
            String told = admin.call("test", Map.of("code", first, "to", "ops@example.test")).text();
            assertThat(told).as("step 4b: and the hub says why not").contains("not sent")
                .contains("This project sends as hh@example.test").doesNotContain(token);
            hub.serve("/zn/comms/hub/send", StubHost.Answer.ok("application/json", "{\"transaction_id\":\"ctx_1\"}"));

            // 5. A mail leaves by the hub; away, by the mail server, and says so; back, by the hub again. The ways are
            //    read from what is stored, by an outbox made anew as a restart makes it.
            assertThat(sentBy("one-" + tag)).as("step 5: by the first").isEqualTo("Hub " + tag);
            hub.serve("/zn/comms/hub/send", StubHost.Answer.status(503, Map.of()));
            Deliveries.install(DeliveryOutbox.fromSettings());
            assertThat(sentBy("two-" + tag)).as("step 5: by the second while the first is away")
                .isEqualTo("Own server " + tag);
            assertThat(catcher.mails()).as("step 5: the mail server took one more").hasSize(2);
            hub.serve("/zn/comms/hub/send", StubHost.Answer.ok("application/json", "{\"transaction_id\":\"ctx_2\"}"));
            assertThat(sentBy("three-" + tag)).as("step 5: the first is tried again").isEqualTo("Hub " + tag);

            // 6. Moved up, the mail server is first; deleted, both are gone.
            assertThat(admin.call("mail_way_move", Map.of("code", second, "direction", "up")).error())
                .as("step 6: moved").isFalse();
            InOrder.assertThat(admin.call("list", Map.of("kind", "mail_way")).text())
                .as("step 6: listed in its new order").contains(second, first);
            assertThat(sentBy("four-" + tag)).as("step 6: by the one now first").isEqualTo("Own server " + tag);
            // With no way answering a mail waits for its next try, it is not lost.
            assertThat(admin.call("delete", Map.of("code", second)).error()).as("step 6: deleted").isFalse();
            hub.serve("/zn/comms/hub/send", StubHost.Answer.status(503, Map.of()));
            Row waiting = sent("five-" + tag);
            assertThat((String) waiting.get(DeliveryModel.STATUS)).as("step 6: it waits")
                .isEqualTo(DeliveryStatus.QUEUED.getDbValue());
            assertThat(admin.call("delete", Map.of("code", first)).error()).as("step 6: deleted").isFalse();
            assertThat(Deliveries.outbox().hasTransport(DeliveryChannel.MAIL)).as("step 6: none left").isFalse();
        } finally {
            Deliveries.install(before);
            MailWayModel ways = Models.get(MailWayModel.class);
            for (Row way : ways.find().all()) ways.delete(way);
        }
    }

    /** @return a hub's refusal as its API words it */
    private static StubHost.Answer refusing(int status, String code) {
        return new StubHost.Answer(status, "application/json", ("{\"code\":\"" + code + "\"}").getBytes(UTF_8),
            Map.of());
    }

    /** @return Settings, Notifications as the administrator is served it */
    private String settingsPage() throws Exception {
        return rendered(httpGet("/admin/settings?section=" + DeliverySettingsLabels.MOUNT_KEY, sessionToken).body());
    }

    private static String code(McpHttpSession.Answer made, String step) {
        assertThat(made.error()).as(step + ": " + made.text()).isFalse();
        Matcher code = Pattern.compile("MW\\d+").matcher(made.text());
        assertThat(code.find()).as(step + ": answers the code: " + made.text()).isTrue();
        return code.group();
    }

    /** Sends a mail and answers what the delivery log calls the way that took it. */
    private static String sentBy(String key) {
        String through = sent(key).get(DeliveryModel.TRANSPORT);
        return TransportNames.of(through).resolve(LocaleChain.ofTags("en"), Zenit.getMessageResolver());
    }

    private static Row sent(String key) {
        Integer id = Deliveries.send(DeliveryRequest.of("test", DeliveryChannel.MAIL, "ops@example.test",
            new MailEnvelope().setSubject(key).setTextBody("A warning"),
            Reader.of(LocaleChain.ofTags("en"), Zenit.getMessageResolver())));
        assertThat(DeliveryOutbox.awaitKicksIdle(Duration.ofSeconds(10))).as(key + ": attempted").isTrue();
        return Objects.requireNonNull(Models.get(DeliveryModel.class).find().noCache()
            .where(DeliveryModel.ID.eq(id)).first(), key);
    }

    /**
     * A failed delivery retried and a delivered one refused, both listed by their codes; the caller's own inbox items
     * listed, read and marked read by theirs, by the record they are about, and all at once, a resent request answering
     * its first result; each wrong call refused by the argument it names, and someone without the delivery log's right
     * refused, as is a mark of another person's item.
     */
    @Test
    void anAdministratorRetriesADeliveryAndReadsTheInboxByToolsAlone() throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        String tag = McpCalls.letters();
        UUID operatorId = TenantConduits.operatorUser().get(UserModel.ID);
        McpHttpSession admin = McpCalls.presetSession(server, endpoint, operatorId, "Test Admin");
        AccessContext operator = TenantConduits.operator();
        DeliveryModel deliveries = Models.get(DeliveryModel.class);
        NotificationInboxModel inbox = Models.get(NotificationInboxModel.class);
        try {
            // 1. The retry is a tool, and both kinds are listed.
            assertThat(admin.toolNames()).as("step 1: the tools").contains("delivery_retry");
            Row failed = delivery("mcp.failed." + tag, DeliveryStatus.FAILED);
            Row sent = delivery("mcp.sent." + tag, DeliveryStatus.SENT);
            String failedCode = McpCalls.code(DeliveryModel.MODEL_ID, failed.get(DeliveryModel.ID), operator);
            String sentCode = McpCalls.code(DeliveryModel.MODEL_ID, sent.get(DeliveryModel.ID), operator);
            assertThat(failedCode).as("step 1: a delivery's code").matches("ND\\d+");
            McpHttpSession.Answer listed = admin.call("list", Map.of("kind", "delivery", "search", tag));
            assertThat(listed.error()).as("step 1: " + listed.text()).isFalse();
            assertThat(listed.text()).as("step 1: the failed delivery listed by its code").contains(failedCode);

            // 2. The failed one goes again; the delivered one is refused in the delivery log's words.
            McpHttpSession.Answer retried = admin.call("delivery_retry", Map.of("code", failedCode,
                "request", UUID.randomUUID().toString()));
            assertThat(retried.error()).as("step 2: " + retried.text()).isFalse();
            assertThat(retried.text()).as("step 2: whether it went").containsAnyOf("Delivery retried and sent.",
                "Delivery re-queued; the sweeper will retry it.");
            Row again = Objects.requireNonNull(deliveries.find().noCache().where(DeliveryModel.ID.eq(
                failed.get(DeliveryModel.ID))).first(), "step 2: the delivery");
            assertThat((Integer) again.get(DeliveryModel.ATTEMPT_COUNT)).as("step 2: attempted once more")
                .isGreaterThanOrEqualTo(1);
            McpHttpSession.Answer refused = admin.call("delivery_retry", Map.of("code", sentCode));
            assertThat(refused.error()).as("step 2: a delivered one: " + refused.text()).isTrue();
            assertThat(refused.text()).as("step 2: in its words").contains("Only failed deliveries can be retried.");
            assertThat(admin.call("delivery_retry", Map.of()).text()).as("step 2: the code is asked for")
                .contains("code");

            // 3. An item of the operator's own inbox: listed by code, read in its words.
            String owner = NotificationInboxOwners.userKey(operatorId);
            Row about = item(owner, "mcp about " + tag, null);
            String aboutCode = McpCalls.code(NotificationInboxModel.MODEL_ID, about.get(NotificationInboxModel.ID),
                operator);
            McpHttpSession.Answer items = admin.call("list", Map.of("kind", "notification_inbox_item"));
            assertThat(items.error()).as("step 3: " + items.text()).isFalse();
            assertThat(items.text()).as("step 3: the items listed by code").containsPattern("N\\d+");
            McpHttpSession.Answer item = admin.call("read", Map.of("codes", List.of(aboutCode)));
            assertThat(item.error()).as("step 3: " + item.text()).isFalse();
            assertThat(item.text()).as("step 3: its words").contains("mcp about " + tag);

            // 3b. One item marked read by its code; the same request again answers the first result, a new one says
            //     it was read already.
            Row one = item(owner, "mcp one " + tag, null);
            String oneCode = McpCalls.code(NotificationInboxModel.MODEL_ID, one.get(NotificationInboxModel.ID),
                operator);
            String request = UUID.randomUUID().toString();
            McpHttpSession.Answer marked = admin.call("notification_mark_read", Map.of("code", oneCode,
                "request", request));
            assertThat(marked.error()).as("step 3b: " + marked.text()).isFalse();
            assertThat(marked.text()).as("step 3b: one item").contains("marked read: 1 item");
            assertThat(admin.call("notification_mark_read", Map.of("code", oneCode, "request", request)).text())
                .as("step 3b: the resent request answers the first result").contains("marked read: 1 item");
            assertThat(admin.call("notification_mark_read", Map.of("code", oneCode)).text())
                .as("step 3b: a new call finds it read").contains("marked read: none, it was read already");
            assertThat(inbox.find().noCache().where(NotificationInboxModel.ID.eq(one.get(NotificationInboxModel.ID)))
                .first().get(NotificationInboxModel.READ_AT)).as("step 3b: stored read").isNotNull();

            // 3c. Every item about one record, by that record's code: the code says its kind.
            item(owner, "mcp delivery " + tag, failed);
            item(owner, "mcp delivery " + tag, failed);
            McpHttpSession.Answer aboutRead = admin.call("notification_mark_read", Map.of("about", failedCode,
                "request", UUID.randomUUID().toString()));
            assertThat(aboutRead.error()).as("step 3c: " + aboutRead.text()).isFalse();
            assertThat(aboutRead.text()).as("step 3c: both items about it").contains("marked read: 2 items");

            // A server he reads, no item about it: none to mark, and no word that he may not read it.
            McpHttpSession.Answer server3c = admin.call("notification_mark_read", Map.of("about",
                McpCalls.code(HostModel.MODEL_ID, Models.get(HostModel.class).find().first().get(HostModel.ID),
                    operator)));
            assertThat(server3c.error()).as("step 3c: a server: " + server3c.text()).isFalse();
            assertThat(server3c.text()).as("step 3c: nothing about it").contains("marked read: none");

            // 3d. Both record arguments, or the kind the code already says, are refused by name; the kind is offered
            //     nowhere.
            McpHttpSession.Answer both = admin.call("notification_mark_read", Map.of("code", oneCode,
                "about", failedCode));
            assertThat(both.error()).as("step 3d: both").isTrue();
            assertThat(both.text()).as("step 3d: in words").contains("Give only one of code, about.");
            McpHttpSession.Answer kind = admin.call("notification_mark_read", Map.of("about", failedCode,
                "model", DeliveryModel.MODEL_ID.toString()));
            assertThat(kind.error()).as("step 3d: model refused: " + kind.text()).isTrue();
            assertThat(kind.text()).as("step 3d: by its name").contains("model");
            Map<?, ?> marks = (Map<?, ?>) ((Map<?, ?>) admin.tools().stream()
                .filter(tool -> "notification_mark_read".equals(tool.get("name"))).findFirst().orElseThrow()
                .get("inputSchema")).get("properties");
            assertThat(marks.keySet().stream().map(String::valueOf).toList()).as("step 3d: the arguments")
                .containsExactlyInAnyOrder("code", "about", "request");

            // 3e. Neither marks every item of the caller read.
            McpHttpSession.Answer all = admin.call("notification_mark_read", Map.of("request",
                UUID.randomUUID().toString()));
            assertThat(all.error()).as("step 3e: " + all.text()).isFalse();
            assertThat(all.text()).as("step 3e: every item").contains("marked read: every item of yours");
            assertThat(inbox.find().noCache().where(NotificationInboxModel.RECIPIENT.eq(owner))
                .and(NotificationInboxModel.TITLE.in(List.of("mcp about " + tag, "mcp delivery " + tag)))
                .and(NotificationInboxModel.READ_AT.isNull()).count()).as("step 3e: none of them unread").isZero();

            // 4. Someone without the delivery log's right retries nothing, and reads no one else's inbox item.
            McpHttpSession person = McpCalls.presetSession(server, endpoint,
                user("mcp-delivery-" + tag + "@surface.test", "Mcp Delivery"), "Mcp Delivery");
            assertThat(person.call("delivery_retry", Map.of("code", failedCode)).error())
                .as("step 4: no retry").isTrue();
            assertThat(person.call("notification_mark_read", Map.of("about", failedCode)).error())
                .as("step 4: no mark by a record he may not read").isTrue();
            assertThat(person.call("read", Map.of("codes", List.of(aboutCode))).text())
                .as("step 4: not his item").doesNotContain("mcp about " + tag);
            Row unread = item(owner, "mcp one " + tag, null);
            McpHttpSession.Answer foreign = person.call("notification_mark_read", Map.of("code",
                McpCalls.code(NotificationInboxModel.MODEL_ID, unread.get(NotificationInboxModel.ID),
                    operator)));
            assertThat(foreign.error()).as("step 4: not his to mark: " + foreign.text()).isTrue();
            assertThat(inbox.find().noCache().where(NotificationInboxModel.ID.eq(unread.get(NotificationInboxModel.ID)))
                .first().get(NotificationInboxModel.READ_AT)).as("step 4: still unread").isNull();
        } finally {
            inbox.find().where(NotificationInboxModel.NOTIFICATION_KEY.eq("mcp.inbox"))
                .and(NotificationInboxModel.TITLE.in(List.of("mcp about " + tag, "mcp one " + tag,
                    "mcp delivery " + tag))).delete();
            deliveries.find().where(DeliveryModel.NOTIFICATION_KEY.in(List.of("mcp.failed." + tag, "mcp.sent." + tag)))
                .delete();
        }
    }

    /** @return a stored chat delivery of this key and status, as the outbox leaves one */
    private static Row delivery(String key, DeliveryStatus status) {
        DeliveryModel deliveries = Models.get(DeliveryModel.class);
        Row row = deliveries.createEmptyRow();
        row.set(DeliveryModel.NOTIFICATION_KEY, key);
        row.set(DeliveryModel.CHANNEL, DeliveryChannel.CHAT.getDbValue());
        row.set(DeliveryModel.STATUS, status.getDbValue());
        row.set(DeliveryModel.PAYLOAD, "{}");
        row.set(DeliveryModel.CREATED_AT, Now.instant());
        deliveries.save(row);
        return row;
    }

    /** @return an unread inbox item of the owner, about the delivery when one is given */
    private static Row item(String owner, String title, Row about) {
        NotificationInboxModel inbox = Models.get(NotificationInboxModel.class);
        Row item = inbox.createEmptyRow();
        item.set(NotificationInboxModel.RECIPIENT, owner);
        item.set(NotificationInboxModel.NOTIFICATION_KEY, "mcp.inbox");
        item.set(NotificationInboxModel.TITLE, title);
        if (about != null) {
            item.set(NotificationInboxModel.SUBJECT_MODEL, DeliveryModel.MODEL_ID.toString());
            item.set(NotificationInboxModel.SUBJECT_ID, String.valueOf((Object) about.get(DeliveryModel.ID)));
        }
        item.set(NotificationInboxModel.CREATED_AT, Now.instant());
        item.set(NotificationInboxModel.UPDATED_AT, Now.instant());
        inbox.save(item);
        return item;
    }
}
