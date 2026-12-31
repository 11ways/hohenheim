package be.elevenways.hohenheim.test.database;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.LogLines;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.zenit.test.support.ServedAppBinding;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.NotificationChannelModel;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cms.DatabaseParts;
import be.elevenways.hohenheim.server.host.HostProbe;
import be.elevenways.hohenheim.server.notification.AlertNotification;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.database.DumpForm;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.WorkloadLiveness;
import be.elevenways.hohenheim.server.task.BackupDatabases;
import be.elevenways.zenit.common.task.DefaultTaskContext;
import be.elevenways.zenit.common.task.TaskStatus;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.BlastLog;
import be.elevenways.zenit.auth.model.GrantModel;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.delivery.server.transport.DsnOrigin;
import be.elevenways.zenit.delivery.server.transport.TransportTypes;
import be.elevenways.zenit.delivery.DeliveryChannel;
import be.elevenways.zenit.notifications.AdHocRecipient;
import be.elevenways.zenit.notifications.NotificationRecipient;
import be.elevenways.zenit.delivery.DeliverySettings;
import be.elevenways.zenit.delivery.envelope.ChatEnvelope;
import be.elevenways.zenit.delivery.envelope.MailEnvelope;
import be.elevenways.zenit.delivery.test.support.FakeTransport;
import be.elevenways.zenit.delivery.server.DeliveryModel;
import be.elevenways.zenit.notifications.server.NotificationDispatcher;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import be.elevenways.zenit.notifications.server.NotificationInboxOwners;
import be.elevenways.zenit.notifications.server.Notifications;
import be.elevenways.zenit.common.orm.history.ChangeModel;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.server.ServerZenitRuntime;
import be.elevenways.zenit.server.setting.DrySettingsWriter;
import be.elevenways.zenit.server.setting.PrivateNetworkBoot;
import be.elevenways.zenit.test.support.OutboundFixture;
import com.sun.net.httpserver.HttpServer;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Platform alerting through zenit-notifications: channel-row-to-recipient mapping,
 * event subscriptions, durable delivery rows, and the generic webhook envelope.
 */
// Solo: private-network host declarations are process-global, sealed at boot and have no reset.
@Tag("solo")
class AlertsTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app().with(new LanWebhookAuthority());

    /** The test host declares its LAN webhook authority before the runtime seals boot declarations. */
    private static final class LanWebhookAuthority implements ServedAppBinding {

        @Override
        public void beforeBoot(@NonNull SqlDatasource database) {
            ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.BOOT, () -> {
                new DrySettingsWriter(ServerZenitRuntime.settingsFile(PrivateNetworkBoot.FILE))
                    .setPath(DeliverySettings.Webhook.ALLOW_PRIVATE_NETWORKS.configurationPath(), true).persist();
                DeliverySettings.Webhook.ALLOW_PRIVATE_NETWORKS.declareAtBoot(true);
            });
        }

        @Override
        public void bind(@NonNull SqlDatasource database) {
        }
    }

    @BeforeAll
    static void boot() {
        HohenheimEndpoints.init();
    }

    @BeforeEach
    void cleanSlate() {
        Models.get(NotificationChannelModel.class).find().delete();
        Models.get(DeliveryModel.class).find().delete();
        Models.get(NotificationInboxModel.class).find().delete();
        // The inbox fanout is driven by who holds the admin permission, so every
        // method decides that for itself instead of inheriting the previous one's.
        Models.get(GrantModel.class).find().delete();
        Models.get(UserModel.class).find().delete();
        // Inline webhook-only dispatcher: assertions run right after send().
        Notifications.install(new NotificationDispatcher(Map.of(
            DeliveryChannel.WEBHOOK, List.of(TransportTypes.create("webhook://default", DsnOrigin.OPERATOR))), 1, true));
    }

    @AfterEach
    void restoreDispatcher() {
        Notifications.install(null);
    }

    private static Row addChannel(String name, String format, String url, List<String> events) {
        NotificationChannelModel channels = Models.get(NotificationChannelModel.class);
        Row row = channels.createEmptyRow();
        row.set(NotificationChannelModel.NAME, name);
        row.set(NotificationChannelModel.KIND, NotificationChannelModel.KIND_WEBHOOK);
        row.set(NotificationChannelModel.FORMAT, format);
        row.set(NotificationChannelModel.URL, url);
        row.set(NotificationChannelModel.EVENTS, events);
        channels.save(row);
        return row;
    }

    @Test
    void slackAndDiscordRowsMapToDsnChatRoutes() {
        Row slack = addChannel("ops", NotificationChannelModel.FORMAT_SLACK,
            "https://hooks.slack.com/services/T0/B0/XYZ", null);
        Row discord = addChannel("disc", NotificationChannelModel.FORMAT_DISCORD,
            "https://discord.com/api/webhooks/1234/tok-en", null);
        Row generic = addChannel("gen", NotificationChannelModel.FORMAT_GENERIC,
            "https://example.com/hook", null);

        NotificationRecipient slack_recipient = Alerts.recipientFor(slack);
        assertThat(slack_recipient).isNotNull();
        assertThat(slack_recipient.routeFor(DeliveryChannel.CHAT))
            .isEqualTo("slack://hooks.slack.com/services/T0/B0/XYZ");

        NotificationRecipient discord_recipient = Alerts.recipientFor(discord);
        assertThat(discord_recipient).isNotNull();
        assertThat(discord_recipient.routeFor(DeliveryChannel.CHAT))
            .isEqualTo("discord://1234/tok-en");

        NotificationRecipient generic_recipient = Alerts.recipientFor(generic);
        assertThat(generic_recipient).isNotNull();
        assertThat(generic_recipient.routeFor(DeliveryChannel.WEBHOOK))
            .isEqualTo("https://example.com/hook");
        assertThat(generic_recipient.routeFor(DeliveryChannel.CHAT)).isNull();
    }

    @Test
    void unmappableRowsAreSkippedNotCrashed() {
        Row bad_slack = addChannel("bad", NotificationChannelModel.FORMAT_SLACK,
            "http://insecure.example.com/hook", null);
        assertThat(Alerts.recipientFor(bad_slack)).isNull();

        Row bad_discord = addChannel("bad2", NotificationChannelModel.FORMAT_DISCORD,
            "https://discord.com/not-a-webhook", null);
        assertThat(Alerts.recipientFor(bad_discord)).isNull();

        // A send with only unmappable channels queues nothing and does not throw.
        assertThat(Alerts.send(NotificationEvents.BACKUP_FAILED, Alerts.INSTALLATION, lit("s"), lit("m"))).isZero();
    }

    @Test
    void eventRoutingRespectsChannelSubscriptions() throws Exception {
        Receiver receiver = Receiver.start();
        try {
            addChannel("everything", NotificationChannelModel.FORMAT_GENERIC,
                receiver.url("/all"), null);
            addChannel("deploys-only", NotificationChannelModel.FORMAT_GENERIC,
                receiver.url("/deploys"), List.of(NotificationEvents.DEPLOY_FAILED.token()));

            // A backup event reaches only the receive-all channel.
            assertThat(Alerts.send(NotificationEvents.BACKUP_FAILED, Alerts.INSTALLATION, lit("Backup"), lit("boom")))
                .isEqualTo(1);
            assertThat(receiver.lastPath.get()).isEqualTo("/all");

            // A deploy event reaches both.
            assertThat(Alerts.send(NotificationEvents.DEPLOY_FAILED, Alerts.INSTALLATION, lit("Deploy"), lit("boom")))
                .isEqualTo(2);

            // Every queued delivery ended up SENT in the durable outbox.
            List<Row> rows = Models.get(DeliveryModel.class).find().all();
            assertThat(rows).hasSize(3);
            for (Row row : rows) {
                assertThat((String) row.get(DeliveryModel.STATUS))
                    .as("delivery error: " + row.get(DeliveryModel.ERROR))
                    .isEqualTo("sent");
            }
        } finally {
            receiver.close();
        }
    }

    @Test
    void genericWebhookCarriesTheAlertEnvelope() throws Exception {
        Receiver receiver = Receiver.start();
        try {
            addChannel("gen", NotificationChannelModel.FORMAT_GENERIC, receiver.url("/g"), null);

            Alerts.send(NotificationEvents.CERT_EXPIRING, Alerts.INSTALLATION, lit("Expiring"), lit("cert x is old"));

            String body = receiver.lastBody.get();
            assertThat(body)
                .contains("\"key\":\"hohenheim:cert_expiring\"")
                .contains("\"event\":\"cert_expiring\"")
                .contains("\"server\":\"" + LinkedServers.ownName() + "\"")
                .contains("\"subject\":\"" + LinkedServers.ownName() + ": Expiring\"")
                .contains("\"message\":\"cert x is old\"");
        } finally {
            receiver.close();
        }
    }

    @Test
    void testChannelReportsTheInlineOutcome() throws Exception {
        Receiver receiver = Receiver.start();
        try {
            Row good = addChannel("good", NotificationChannelModel.FORMAT_GENERIC,
                receiver.url("/t"), null);
            boolean outcome = Alerts.testChannel(good, lit("Test"), lit("hello"));
            Row delivery = Models.get(DeliveryModel.class).find().first();
            assertThat(outcome)
                .as("delivery row: " + (delivery == null ? "(none)"
                    : delivery.get(DeliveryModel.STATUS) + " / " + delivery.get(DeliveryModel.ERROR)))
                .isTrue();
            assertThat(receiver.lastPath.get()).isEqualTo("/t");

            receiver.stop();
            assertThat(Alerts.testChannel(good, lit("Test"), lit("hello"))).isFalse();
        } finally {
            receiver.stopQuietly();
        }
    }

    /** Who reads the alerts of several servers reads which one sent each: by mail and in a chat, in its language. */
    @Test
    void whatLeavesThisServerNamesIt() {
        FakeTransport.install();
        FakeTransport.reset();
        Notifications.install(new NotificationDispatcher(Map.of(
            DeliveryChannel.MAIL, List.of(TransportTypes.create("fake://ok", DsnOrigin.OPERATOR))), 1, true));
        String own = LinkedServers.ownName();
        Row mail = Models.get(NotificationChannelModel.class).createEmptyRow();
        mail.set(NotificationChannelModel.NAME, "named-mail");
        mail.set(NotificationChannelModel.KIND, NotificationChannelModel.KIND_MAIL);
        mail.set(NotificationChannelModel.ADDRESS, "alerts@example.be");
        Models.get(NotificationChannelModel.class).save(mail);
        Microcopy subject = HohenheimMicrocopy.NOTIFICATION_CHANNEL.of("test_subject");
        Microcopy text = HohenheimMicrocopy.NOTIFICATION_CHANNEL.of("test_body");

        // 1. A channel's test is a mail that says where it comes from, before its subject and under its text.
        assertThat(Alerts.testChannel(mail, subject, text)).as("step 1: sent").isTrue();
        MailEnvelope tested = FakeTransport.sent().getLast().messageAs(MailEnvelope.class);
        assertThat(tested.getSubject()).as("step 1: the subject").isEqualTo(own + ": Hohenheim test");
        assertThat(tested.getTextBody()).as("step 1: the text").isEqualTo(
            "If you can read this, the channel works.\n\nSent by Hohenheim on " + own + ".");

        // 2. A channel that reads Dutch gets the whole of it in Dutch.
        mail.set(NotificationChannelModel.LOCALE, "nl");
        assertThat(Alerts.testChannel(mail, subject, text)).as("step 2: sent").isTrue();
        MailEnvelope dutch = FakeTransport.sent().getLast().messageAs(MailEnvelope.class);
        assertThat(dutch.getSubject()).as("step 2: the subject").isEqualTo(own + ": Hohenheim-test");
        assertThat(dutch.getTextBody()).as("step 2: the text").isEqualTo(
            "Als je dit kan lezen, werkt het kanaal.\n\nVerstuurd door Hohenheim op " + own + ".");

        // 3. An alert without a text says its headline there, and a chat's title names the server too. A chat's route
        //    is its own transport, so its envelope is read here and nothing is sent to Slack.
        Alerts.send(NotificationEvents.BACKUP_FAILED, Alerts.INSTALLATION, lit("Backup failed"), null);
        assertThat(FakeTransport.sent().getLast().messageAs(MailEnvelope.class).getTextBody())
            .as("step 3: the mail").isEqualTo("Backup failed\n\nSent by Hohenheim on " + own + ".");
        ChatEnvelope chat = new AlertNotification(NotificationEvents.BACKUP_FAILED.token(), Alerts.INSTALLATION,
            lit("Backup failed"), null, null).toChat(new AdHocRecipient());
        assertThat(chat.getTitle()).as("step 3: the chat").isEqualTo(own + ": Backup failed");
    }

    /**
     * An alert reaches every administrator's panel inbox with NOTHING configured.
     *
     * AIDEV-NOTE: this is the production defect. All three installations had zero
     * notification_channels rows, so every alert took the "reached nobody" branch and
     * was discarded -- silently, for months. The inbox is a LOCAL channel: no
     * transport, no DSN, no credential, so it is the one lane that cannot be off.
     */
    @Test
    void alertsAlwaysReachEveryAdministratorsInbox() {
        // 1. One enabled administrator and one disabled one, and NOT ONE channel row.
        UUID admin = seedUser("inbox-admin@hohenheim.local", true, true);
        UUID disabled = seedUser("inbox-disabled@hohenheim.local", false, true);
        UUID bystander = seedUser("inbox-bystander@hohenheim.local", true, false);

        assertThat(Alerts.administrators())
            .as("only the enabled holder of the admin permission is an alert recipient")
            .hasSize(1);
        assertThat(Alerts.administrators().get(0).routeFor(DeliveryChannel.INBOX))
            .isEqualTo(NotificationInboxOwners.userKey(admin));

        // 2. The alert is queued for that inbox, and reports it as reached.
        assertThat(Alerts.send(NotificationEvents.BACKUP_FAILED, Alerts.INSTALLATION, lit("Backup failed"),
            lit("disk full")))
            .as("an alert with no configured channel still reaches the administrator")
            .isEqualTo(1);

        // 3. The delivery row is a real, local, terminal delivery.
        Row delivery = Models.get(DeliveryModel.class).find().first();
        assertThat(delivery).isNotNull();
        assertThat((String) delivery.get(DeliveryModel.CHANNEL))
            .isEqualTo(DeliveryChannel.INBOX.getDbValue());
        assertThat((String) delivery.get(DeliveryModel.STATUS))
            .as("a local channel is delivered here, so it really is sent")
            .isEqualTo("sent");
        assertThat((String) delivery.get(DeliveryModel.RECIPIENT))
            .isEqualTo(NotificationInboxOwners.userKey(admin));

        // 4. And the item the administrator will actually read exists, badged.
        List<Row> items = Models.get(NotificationInboxModel.class).find().all();
        assertThat(items).hasSize(1);
        assertThat((String) items.get(0).get(NotificationInboxModel.RECIPIENT))
            .as("neither the disabled account (" + disabled + ") nor the bystander ("
                + bystander + ") receives one")
            .isEqualTo(NotificationInboxOwners.userKey(admin));
        assertThat((String) items.get(0).get(NotificationInboxModel.TITLE)).isEqualTo("Backup failed");
        assertThat((String) items.get(0).get(NotificationInboxModel.IMPORTANCE)).isEqualTo("high");

        // 5. The catalog lane: an alert composed of Microcopy (resolved per reader, never
        //    pre-rendered English) is queued the same way, through the one never-throwing
        //    helper every failure path uses.
        assertThat(Alerts.trySend(NotificationEvents.BACKUP_FAILED, Alerts.about(DatabaseModel.MODEL_ID, "shop"),
                HohenheimMicrocopy.ALERT.of("database_backup_failed_subject")
                    .withArg("name", "shop"),
                HohenheimMicrocopy.ALERT.of("database_backup_failed_body")
                    .withArg("name", "shop").withArg("reason", "disk full")))
            .as("step 5: a Microcopy alert reaches the administrator's inbox too")
            .isEqualTo(1);
        assertThat(Models.get(NotificationInboxModel.class).find().all())
            .as("step 5: as a second inbox item").hasSize(2);

        // 6. A host that stops answering is worded for a person, its technical detail after the words, and its
        //    repeats fold into the one item the administrator still holds: event and subject are its repeat key.
        String phoenix = Alerts.about(HostModel.MODEL_ID, 41);
        for (int occurrence = 0; occurrence < 3; occurrence++) {
            Alerts.send(NotificationEvents.HOST_UNREACHABLE, phoenix,
                HohenheimMicrocopy.ALERT.of("host_unreachable_subject").withArg("name", "phoenix"),
                HohenheimMicrocopy.ALERT.of("host_unreachable_body")
                    .withArg("failure", HostProbe.FailureKind.UNREACHABLE.label())
                    .withArg("detail", "kex_exchange_identification: read: Connection reset by peer"));
        }
        List<Row> hostItems = Models.get(NotificationInboxModel.class).find()
            .where(NotificationInboxModel.REPEAT_KEY.eq("host_unreachable:" + phoenix)).all();
        assertThat(hostItems).as("step 6: three occurrences about one host are one item").hasSize(1);
        assertThat((Integer) hostItems.get(0).get(NotificationInboxModel.REPEATS))
            .as("step 6: which says how often it came").isEqualTo(3);
        assertThat((String) hostItems.get(0).get(NotificationInboxModel.TITLE))
            .as("step 6: the headline names the host in words, no token in brackets")
            .isEqualTo("phoenix stopped answering");
        assertThat((String) hostItems.get(0).get(NotificationInboxModel.BODY))
            .as("step 6: the raw ssh error stays available as the detail after the words")
            .endsWith(": kex_exchange_identification: read: Connection reset by peer");

        // 7. The same event about another host is its own item, and an alert changes no record of Hohenheim's: what it
        //    records is the notifications module's own bookkeeping (its inbox item and delivery rows, OPTIONAL as that
        //    module declares them), never a change on the host it is about.
        ChangeModel changes = new ChangeModel(Models.get(HostModel.class).getResolvedDatasource());
        Row newest = changes.find().orderBy(ChangeModel.ID, SortOrder.DESC).first();
        long before = newest == null ? 0L : newest.get(ChangeModel.ID);
        Alerts.send(NotificationEvents.HOST_UNREACHABLE, Alerts.about(HostModel.MODEL_ID, 42),
            HohenheimMicrocopy.ALERT.of("host_unreachable_subject").withArg("name", "kumulus"), null);
        assertThat(Models.get(NotificationInboxModel.class).find().all())
            .as("step 7: another host's alert stands beside it").hasSize(4);
        assertThat(changes.find().where(ChangeModel.ID.gt(before)).all().stream()
                .map(change -> (String) change.get(ChangeModel.MODEL)).toList())
            .as("step 7: sending it changed no record but the notifications module's own")
            .isSubsetOf(NotificationInboxModel.MODEL_ID.toString(), DeliveryModel.MODEL_ID.toString());
    }

    /**
     * A nightly dump past {@code database.max_dump_mb} is a backup all the same, bounded by its disk's and its
     * storage's room; a nightly dump that fails reaches the administrator in words, and the database's read says when
     * its last backup succeeded and that the newest failed, and why.
     *
     * AIDEV-NOTE: found on Feeny 2026-12-05: the nightly backup of a database past the setting failed every night at
     * its cap, so it had no current backup; the setting bounds a dump a person takes away or brings
     * (RedisDumpMagicTest proves that refusal and its words).
     */
    @Test
    void aNightlyDumpIsBoundedByItsRoomAndAFailedOneIsAlertedAndRead() throws Exception {
        // The MCP reader is also the sole inbox recipient throughout the journey.
        AccessContext operator = TenantConduits.operator();
        Integer previous = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.MAX_DUMP_MB);
        Duration clock = Now.offset();
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.MAX_DUMP_MB, 1);
        try (DumpTargetFixture target = DumpTargetFixture.install("cap-alert-target")) {
            Row shop = DumpTargetFixture.databaseRow("shop", DatabaseModel.ENGINE_POSTGRES);
            // The service's own dump of a backup, over a daemon whose dump is half a megabyte past the setting, or
            // refused by the engine as often as a refusal is staged. The server of "offline" stays silent for as long
            // as a pass waits for it, which a look at it takes from the clock.
            ScriptedDumpDocker docker = new ScriptedDumpDocker(new byte[(int) (ByteUnit.MEGABYTE.factor() * 3 / 2)]);
            Queue<IOException> refusals = new ConcurrentLinkedQueue<>();
            DatabaseService service = new DatabaseService() {
                @Override
                public List<Summary> summaries() {
                    return List.of(engine("offline", ContainerState.UNREACHABLE, false),
                        engine("temporary", ContainerState.UNREACHABLE, true),
                        engine("stopped", ContainerState.STOPPED, false),
                        engine("shop", ContainerState.RUNNING, false));
                }

                @Override
                public Look look(String name, LookRound round) {
                    if (name.equals("shop")) {
                        return Look.SERVES;
                    }
                    Now.setOffset(Now.offset().plusMinutes(2));
                    return Look.DOWN;
                }

                @Override
                public Path backupToFile(Row database, Path directory, String baseName,
                                         InstanceOperationLock.@NonNull Contention contention,
                                         @NonNull DumpForm form) throws IOException {
                    String name = database.get(DatabaseModel.NAME);
                    IOException refused = refusals.poll();
                    if (refused != null) {
                        throw refused;
                    }
                    Path dump = directory.resolve(baseName + ".sql" + form.suffix());
                    new ManagedDatabase(docker).backupToFile("db-" + name, ManagedDatabase.Engine.POSTGRES, "user",
                        "secret", name, dump, ManagedDatabase.DumpBound.ROOM, form);
                    return dump;
                }
            };

            // 1. THE ASSERTION: the 1.5 MB dump is stored past the 1 MB setting, and nobody is alerted. Red before:
            //    refused at the cap ("exceeds the configured cap"), the database left with no backup.
            assertThat(DatabaseBackups.attempt(service, "shop", InstanceOperationLock.Contention.QUEUE))
                .as("step 1: THE ASSERTION, the nightly dump past the setting is stored").isNull();
            assertThat(DatabaseBackups.newestOf(List.of((Integer) shop.get(DatabaseModel.ID)))
                    .get((Integer) shop.get(DatabaseModel.ID)))
                .as("step 1: as its newest backup").isNotNull();
            assertThat(Models.get(NotificationInboxModel.class).find().all()).as("step 1: no alert").isEmpty();

            // 2. The next night's dump fails: the administrator reads why in words, the server log too, and a credential
            //    the client quoted is redacted from all of them.
            String marker = "synthetic-redis-credential";
            IOException refusal = new IOException("redis-cli: Could not connect to Redis at redis://user:" + marker
                + "@fixture");
            refusals.add(refusal);
            List<String> logged = new CopyOnWriteArrayList<>();
            BlastLog.LogSink previousSink = BlastLog.getLogSink();
            String shopFailure;
            LogLines.captureInto(logged);
            try {
                shopFailure = DatabaseBackups.attempt(service, "shop", InstanceOperationLock.Contention.QUEUE).told();
            } finally {
                BlastLog.setLogSink(previousSink);
            }
            assertThat(shopFailure).as("step 2: the run names the failure").startsWith("shop: ")
                .contains("Could not connect to Redis").doesNotContain(marker);
            assertThat(String.join("\n", logged)).as("step 2: the log names the cause")
                .contains("BACKUP: database shop failed:").contains("Could not connect to Redis").doesNotContain(marker);
            List<Row> items = Models.get(NotificationInboxModel.class).find().all();
            assertThat(items).as("step 2: one inbox item").hasSize(1);
            String shopAlert = items.get(0).get(NotificationInboxModel.BODY);
            assertThat(shopAlert).as("step 2: the reason in words")
                .startsWith("The scheduled backup of database shop failed")
                .contains("Could not connect to Redis").doesNotContain(marker);

            // 3. THE ASSERTION: the database's read says its newest backup failed and why, and when the last one that
            //    succeeded was taken. Red before: the read said nothing of its backups.
            String said = McpCalls.readLines(DatabaseModel.MODEL_ID, shop.get(DatabaseModel.ID), operator)
                .get(DatabaseParts.BACKUP_LINE);
            assertThat(said).as("step 3: THE ASSERTION, the read's backup line")
                .startsWith("Last backup failed: ").contains("Could not connect to Redis").doesNotContain(marker)
                .contains("the last backup that succeeded was taken");

            // 4. A probe that cannot answer leaves a partial run without costing the healthy database its dump.
            int previousDump = DatabaseBackups.newest(shop.get(DatabaseModel.ID)).id();
            BackupDatabases.Outcome outcome = BackupDatabases.backupAll(service);
            assertThat(outcome.backedUp()).isOne();
            assertThat(DatabaseBackups.newest(shop.get(DatabaseModel.ID)).id()).isGreaterThan(previousDump);
            String unreachable = "Database offline cannot be reached";
            assertThat(outcome.failures()).as("step 4: stopped and temporary databases do not count")
                .containsExactly(unreachable);
            BackupDatabases mixed = new BackupDatabases();
            outcome.reportTo(new DefaultTaskContext(mixed));
            mixed.markCompleted(null);
            assertThat(mixed.getStatus()).isEqualTo(TaskStatus.PARTIAL);
            assertThat(mixed.getReports()).containsExactly(unreachable, mixed.partialReason());
            assertThat(operator.text(mixed.partialReason()))
                .isEqualTo("Databases backed up: 1. Failed: 1. " + unreachable);
            String offlineAlert = "The scheduled backup of database offline failed: " + unreachable;
            assertThat(Models.get(NotificationInboxModel.class).find().all())
                .as("step 4: just the prior alert and the unreachable persistent engine")
                .extracting(item -> (String) item.get(NotificationInboxModel.BODY))
                .containsExactlyInAnyOrder(shopAlert, offlineAlert);

            // 5. If neither eligible database can be backed up the task still fails.
            //    Its second try is refused as its first was, and each is alerted once, for how it ended.
            refusals.addAll(List.of(refusal, refusal));
            BackupDatabases.Outcome failed = BackupDatabases.backupAll(service);
            assertThat(failed.backedUp()).isZero();
            assertThat(failed.failures()).containsExactly(shopFailure, unreachable);
            assertThat(refusals).as("step 5: it was tried twice").isEmpty();
            BackupDatabases allFailed = new BackupDatabases();
            assertThatThrownBy(() -> failed.reportTo(new DefaultTaskContext(allFailed)))
                .isInstanceOfSatisfying(Violations.class, violations ->
                    assertThat(operator.text(violations.all().getFirst().message()))
                        .contains("Databases backed up: 0. Failed: 2.", unreachable, shopFailure));
            assertThat(allFailed.getReports()).containsExactly(shopFailure, unreachable);
            assertThat(Models.get(NotificationInboxModel.class).find().all())
                .as("step 5: each eligible database alerted once more")
                .allSatisfy(item -> assertThat((Integer) item.get(NotificationInboxModel.REPEATS)).isEqualTo(2))
                .extracting(item -> (String) item.get(NotificationInboxModel.BODY))
                .containsExactlyInAnyOrder(shopAlert, offlineAlert);
        } finally {
            Now.setOffset(clock);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.MAX_DUMP_MB, previous);
            HardDeletes.where(Models.get(DatabaseModel.class), DatabaseModel.NAME.eq("shop"));
        }
    }

    private static DatabaseService.Summary engine(String name, ContainerState state, boolean ephemeral) {
        boolean running = state == ContainerState.RUNNING;
        return new DatabaseService.Summary(name, DatabaseModel.ENGINE_POSTGRES, "", "appdb", "appuser",
            ephemeral, "local", DatabaseModel.STATUS_ACTIVE, running, state, state != ContainerState.STOPPED, null,
            running ? WorkloadLiveness.SERVING : WorkloadLiveness.UNKNOWN, DatabaseModel.PLACEMENT_DEDICATED, null);
    }

    private static Microcopy lit(String text) {
        return Microcopy.literal(text);
    }

    /**
     * Creates a user and, when asked, grants it the panel admin permission.
     *
     * @return the new user's id
     */
    private static UUID seedUser(@NonNull String email, boolean enabled, boolean administrator) {
        Row user = Models.get(UserModel.class).createEmptyRow();
        user.set(UserModel.EMAIL, email);
        user.set(UserModel.DISPLAY_NAME, email);
        user.set(UserModel.ENABLED, enabled);
        user.set(UserModel.CREATED_AT, Now.instant());
        user.set(UserModel.UPDATED_AT, Now.instant());
        Models.get(UserModel.class).save(user);

        UUID id = user.get(UserModel.ID);

        if (administrator) {
            Row grant = Models.get(GrantModel.class).createEmptyRow();
            grant.set(GrantModel.SUBJECT_TYPE, GrantSubjectType.USER.key());
            grant.set(GrantModel.SUBJECT_ID, id);
            grant.set(GrantModel.PERMISSION, HohenheimSources.ADMIN_ACCESS.value());
            grant.set(GrantModel.VALUE, true);
            Models.get(GrantModel.class).save(grant);
        }
        return id;
    }

    /** Tiny loopback HTTP server that records the last POST. */
    private static final class Receiver implements AutoCloseable {
        final HttpServer server;
        final int port;
        final AtomicReference<String> lastPath = new AtomicReference<>();
        final AtomicReference<String> lastBody = new AtomicReference<>();
        private boolean stopped = false;
        private OutboundFixture outbound;

        private Receiver(HttpServer server, int port) {
            this.server = server;
            this.port = port;
        }

        static Receiver start() throws IOException {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            Receiver receiver = new Receiver(server, server.getAddress().getPort());
            server.createContext("/", exchange -> {
                receiver.lastPath.set(exchange.getRequestURI().getPath());
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                exchange.getRequestBody().transferTo(buf);
                receiver.lastBody.set(buf.toString());
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
            });
            server.start();
            receiver.outbound = OutboundFixture.routeResolved("alerts-lan.example.test",
                InetAddress.getByAddress(new byte[] {10, 0, 0, 7}), receiver.port);
            return receiver;
        }

        String url(String path) {
            return "http://" + this.outbound.host() + ":" + this.port + path;
        }

        void stop() {
            if (!this.stopped) {
                this.stopped = true;
                this.server.stop(0);
            }
        }

        void stopQuietly() {
            close();
        }

        @Override
        public void close() {
            stop();
            this.outbound.close();
        }
    }
}
