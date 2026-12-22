package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.app.DashboardStat;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.NotificationChannelModel;
import be.elevenways.hohenheim.server.host.DriveTemperature;
import be.elevenways.hohenheim.server.host.HostProbe;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.HostStorage;
import be.elevenways.hohenheim.server.host.StorageDevice;
import be.elevenways.hohenheim.server.host.StorageHealth;
import be.elevenways.hohenheim.server.host.StorageHealthSources;
import be.elevenways.hohenheim.server.traffic.UsageCounting;
import be.elevenways.hohenheim.server.traffic.UsageTrouble;
import be.elevenways.hohenheim.test.AlertMails;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.TrafficFixtures;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.delivery.DeliveryChannel;
import be.elevenways.zenit.delivery.envelope.MailEnvelope;
import be.elevenways.zenit.delivery.server.transport.DsnOrigin;
import be.elevenways.zenit.delivery.server.transport.OutgoingMessage;
import be.elevenways.zenit.delivery.server.transport.TransportTypes;
import be.elevenways.zenit.delivery.test.support.FakeTransport;
import be.elevenways.zenit.notifications.server.NotificationDispatcher;
import be.elevenways.zenit.notifications.server.Notifications;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static be.elevenways.hohenheim.test.FixtureRows.application;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A server read once a minute through the four rules of trouble (board FO158, section D) and its drives' heat: its
 * processor busy for half an hour, its memory short (little available while work waits for it) for a quarter,
 * its processor too hot at its sensor's own limits,
 * its system disk nearly full and its drives close to and at their own limits, each entering with one mail naming
 * what it holds (a drive's heat one more when it rises to its limit), staying without a second while it is over its
 * leaving line, and leaving with one more; a gap in the readings, or a reading without its disks, moves no latch. The
 * dashboard's attention lines and its Servers tile say the same while it lasts.
 *
 * AIDEV-NOTE: the minutes are stamped two days ahead, an hour boundary at minute 60: the stores' periods only move
 * forward, so readings in the future are never folded into a period the stores' own ticks opened meanwhile.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
class ServerTroubleJourneyTest extends HohenheimHttpTestBase {

    private static final long GIB = 1024L * 1024 * 1024;

    private static final String ADDRESS = "ops@server-trouble.example.test";

    private static final String CALM_SENSOR = "k10temp 50000 85000 95000\n";

    private static final long ROOMY_KB = 8_192_000;

    /** 800 MB available of 15.6 GB: 5%. */
    private static final long SHORT_KB = 819_200;

    /** 12% available: over the 10% line, under the 15% it leaves at. */
    private static final long NEAR_KB = 1_966_080;

    /** A 1000 TB store, 90% full, growing by 1 GB an hour from minute 60: full past any date worth saying. */
    private static final long BIG = 1_000L * 1024 * GIB;

    @Test
    void eachRuleEntersOnceStaysQuietAndLeavesOnce() throws Exception {
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        FakeTransport.install();
        FakeTransport.reset();
        Notifications.install(new NotificationDispatcher(Map.of(DeliveryChannel.MAIL,
            List.of(TransportTypes.create("fake://ok", DsnOrigin.OPERATOR))), 1, true));
        cleanUp.push(() -> {
            Notifications.install(null);
            FakeTransport.reset();
        });
        try {
            TrafficFixtures.countUnder(cleanUp, "trouble-" + tag);
            Row channel = Models.get(NotificationChannelModel.class).createEmptyRow();
            channel.set(NotificationChannelModel.NAME, "trouble-" + tag);
            channel.set(NotificationChannelModel.KIND, NotificationChannelModel.KIND_MAIL);
            channel.set(NotificationChannelModel.ADDRESS, ADDRESS);
            channel.set(NotificationChannelModel.LOCALE, "en");
            Models.get(NotificationChannelModel.class).save(channel);
            cleanUp.push(() -> HardDeletes.row(Models.get(NotificationChannelModel.class), channel));
            String name = "trouble-" + tag;
            int server = HostFixtures.admittedDockerHost(name, 16_384);
            cleanUp.push(() -> HostFixtures.remove(server));
            cleanUp.push(() -> UsageCounting.retain(Set.of(), Set.of()));
            // An ssh server, a machine of its own (its own target, so memory, processor and heat are judged on it,
            // ServerMachines#shellRecord), read here minute by minute as the sampler would.
            Row row = Models.get(HostModel.class).findById(server);
            row.set(HostModel.MODE, HostModel.MODE_SSH);
            row.set(HostModel.SSH_TARGET, "root@" + name + ".test");
            Models.get(HostModel.class).save(row);
            int build = onServer(application(cleanUp, "trouble-build-" + tag), server);
            int photos = onServer(application(cleanUp, "trouble-photos-" + tag), server);
            // Every line opens the server by its name (board FO158 screens 5 and 6: "Open Lambik").
            String open = " -> /admin/" + HohenheimSlugs.HOSTS + "/" + server + "/open (Open " + name + ")";
            String page = "/admin/" + HohenheimSlugs.HOSTS + "/" + server + "/page/overview";
            Readings minutes = new Readings(server, build, photos,
                Now.instant().truncatedTo(ChronoUnit.HOURS).plus(Duration.ofDays(2)));
            int[] tileBefore = tile();

            // 0. Photos held 1 GB a day before the journey's hour; the first reading is only the counters' baseline,
            //    but a disk is judged at once: the big store at 90% mails, with no growth known yet.
            UsageCounting.AppSweep dayAgo = new UsageCounting.AppSweep();
            dayAgo.workload(photos, null, GIB);
            dayAgo.count(minutes.at(0).minus(Duration.ofDays(1)));
            minutes.read(0, 100, ROOMY_KB, CALM_SENSOR, 40);
            assertThat(mails()).as("step 0: one mail, the big store entering").singleElement().asString()
                .startsWith(ADDRESS + " | /srv/big of " + name + " is 90% full | ").doesNotContain("grew");
            assertThat(tile()[1] - tileBefore[1]).as("step 0: the tile counts it nearly full").isEqualTo(1);

            // 1. The processor above 90% from minute 1, and from minute 17 only 5% of memory available while work
            //    waits for memory a fifth of each minute: neither says anything before its window is whole (30 and 15
            //    minutes), the first reading has no processor at all.
            for (int k = 1; k <= 29; k++) {
                minutes.memoryWaiting = k >= 17 ? "20.00" : "0.00";
                minutes.read(k, 950, k >= 17 ? SHORT_KB : ROOMY_KB, CALM_SENSOR, 40);
            }
            assertThat(mails()).as("step 1: busy and short, neither yet for its whole window").isEmpty();
            assertThat(UsageTrouble.of(server(server), UsageTrouble.Rule.PROCESSOR)).as("step 1: none stored").isEmpty();

            // 2. The 30th busy minute fills its window: one mail naming the app using the most in the minute before,
            //    the attention line and the tile's busy count. Memory is short for 14 of its 15 minutes: nothing.
            minutes.read(30, 950, SHORT_KB, CALM_SENSOR, 40);
            assertThat(mails()).as("step 2: one mail, entering").containsExactly(ADDRESS
                + " | The processor of " + name + " has been above 90% for 30m | trouble-build-" + tag
                + " uses most of it: 71% of its 4 cores.");
            assertThat(lines(UsageTrouble.Rule.PROCESSOR, server)).as("step 2: its attention line")
                .singleElement().satisfies(line -> assertThat(line)
                    .startsWith("warning The processor of " + name + " has been above 90% for ")
                    .endsWith(" | trouble-build-" + tag + " uses most of it: 71% of its 4 cores." + open));
            assertThat(tile()[0] - tileBefore[0]).as("step 2: the tile counts it busy").isEqualTo(1);

            // 3. Memory's window is whole at minute 31: one mail naming the waiting, the app holding the most and how
            //    much more than a day ago; the processor staying busy adds none. The server's page tints its memory.
            minutes.read(31, 950, SHORT_KB, CALM_SENSOR, 40);
            assertThat(mails()).as("step 3: one mail, memory entering, none for the busy processor")
                .containsExactly(ADDRESS + " | " + name + " is short of memory | Less than 10% has been free for"
                    + " 15m: 800 MB of 15.6 GB now. Work waited for memory 20% of the last minute. trouble-photos-"
                    + tag + " holds the most, 5 GB: 4 GB more than yesterday at this hour.");
            assertThat(lines(UsageTrouble.Rule.MEMORY, server)).as("step 3: its attention line").singleElement()
                .satisfies(line -> assertThat(line).startsWith("warning " + name + " is short of memory | Less than"
                    + " 10% has been free for ").endsWith(": 800 MB of 15.6 GB now. Work waited for memory 20% of the"
                    + " last minute. trouble-photos-" + tag + " holds the most, 5 GB: 4 GB more than yesterday at this"
                    + " hour." + open));
            String shortPage = adminGet(page).body();
            assertThat(memoryNowTag(shortPage)).as("step 3: the page draws memory now in the warning tone")
                .contains("hh-usage-watch");
            assertThat(shortPage).as("step 3: a server the sampler reads, its memory measured as a real host's"
                + " heartbeat measures it, never says its Apps line has no memory reading")
                .doesNotContain("No memory reading yet").contains("data-hh-apps-reserved");

            // 4. Between a line and its leaving line both stay without a word: the processor at 85% (it leaves under
            //    80%), 12% of memory free (it leaves at 15%). Then each leaves with one mail.
            minutes.read(32, 850, NEAR_KB, CALM_SENSOR, 40);
            assertThat(mails()).as("step 4: hovering under a line is quiet").isEmpty();
            assertThat(lines(UsageTrouble.Rule.PROCESSOR, server)).as("step 4: still said").hasSize(1);
            minutes.read(33, 100, NEAR_KB, CALM_SENSOR, 40);
            assertThat(subjects()).as("step 4: one mail, the processor leaving")
                .containsExactly("The processor of " + name + " is below 80% again");
            assertThat(lines(UsageTrouble.Rule.PROCESSOR, server)).as("step 4: its line is gone").isEmpty();
            assertThat(tile()[0] - tileBefore[0]).as("step 4: and the tile's count").isZero();
            minutes.memoryWaiting = "0.00";
            minutes.read(34, 100, ROOMY_KB, CALM_SENSOR, 40);
            assertThat(subjects()).as("step 4: one mail, memory leaving")
                .containsExactly(name + " has memory to spare again");
            minutes.swapFreeKb = 409_600;
            for (int k = 35; k <= 39; k++) {
                minutes.read(k, 100, ROOMY_KB, CALM_SENSOR, 40);
            }

            // 5. At its sensor's own limit from minute 40: a warning after 10 minutes, an error at once at its
            //    critical limit, one mail each. Then two minutes unread: still hot after the gap is undecided, no
            //    mail and no line, until it is 5 degrees under its limit: one mail, cooled. Swap is 60% full from
            //    minute 35, with plenty available and no work waiting for memory: not short of memory, no mail.
            for (int k = 40; k <= 48; k++) {
                minutes.read(k, 100, ROOMY_KB, "k10temp 86000 85000 95000\n", 40);
            }
            assertThat(mails()).as("step 5: hot, not yet for its window").isEmpty();
            minutes.read(49, 100, ROOMY_KB, "k10temp 86000 85000 95000\n", 40);
            assertThat(mails()).as("step 5: one mail, entering").containsExactly(ADDRESS + " | " + name
                + " is too hot | Its processor has been at or above its own limit of 85 degrees for 10m: 86 degrees"
                + " now.");
            minutes.read(50, 100, ROOMY_KB, "k10temp 86000 85000 95000\n", 40);
            assertThat(mails()).as("step 5: staying is quiet").isEmpty();
            minutes.read(51, 100, ROOMY_KB, "k10temp 96000 85000 95000\n", 40);
            assertThat(mails()).as("step 5: its critical limit, one more mail").containsExactly(ADDRESS + " | "
                + name + " is too hot | Its processor is at 96 degrees, past its critical limit of 95 degrees. It may"
                + " switch itself off.");
            assertThat(lines(UsageTrouble.Rule.TEMPERATURE, server)).as("step 5: an error line").singleElement()
                .satisfies(line -> assertThat(line).startsWith("error " + name + " is too hot | "));
            assertThat(lines(UsageTrouble.Rule.MEMORY, server)).as("step 5: THE ASSERTION, swap 60% full for 17"
                + " minutes beside plenty available and no waiting is no shortage").isEmpty();
            for (int k = 54; k <= 57; k++) {
                minutes.read(k, 100, ROOMY_KB, "k10temp 92000 85000 95000\n", 40);
            }
            assertThat(mails()).as("step 5: after the gap, still hot: neither leaving nor entering").isEmpty();
            assertThat(lines(UsageTrouble.Rule.TEMPERATURE, server)).as("step 5: undecided, no line").isEmpty();
            minutes.read(58, 100, ROOMY_KB, "k10temp 79000 85000 95000\n", 40);
            assertThat(subjects()).as("step 5: one mail, leaving").containsExactly(name + " has cooled down again");
            minutes.read(59, 100, ROOMY_KB, CALM_SENSOR, 40);
            minutes.swapFreeKb = 1_024_000;

            // 6. The system disk at 88% from minute 60, an hour after it was kept at 40%: one mail saying what the week
            //    added and when it is full at that pace; its own page says it without its name. The big store grew
            //    1 GB: too slow for a date.
            minutes.read(60, 100, ROOMY_KB, CALM_SENSOR, 88);
            assertThat(mails()).as("step 6: one mail, entering").singleElement().asString()
                .startsWith(ADDRESS + " | The system disk of " + name + " is 88% full | 12 GB of 100 GB is left. It"
                    + " grew by 48 GB this week: at that pace it is full on ");
            assertThat(disk(server, "/")).as("step 6: full in 15 minutes")
                .satisfies(finding -> assertThat(finding.figures().get("full"))
                    .isEqualTo(minutes.at(60).plusSeconds(900).toString()));
            assertThat(disk(server, "/srv/big")).as("step 6: the big store grew, past any date")
                .satisfies(finding -> {
                    assertThat(((Number) finding.figures().get("added")).longValue()).isEqualTo(GIB);
                    assertThat(finding.figures()).doesNotContainKey("full");
                });
            assertThat(adminGet(page).body()).as("step 6: its own page leads with it, without its own name")
                .contains("The system disk is 88% full").doesNotContain("The system disk of " + name + " is 88%");

            // 7. A reading without its disks (df timed out) keeps every disk as it was: no mail, the line stays;
            //    then a minute unread: still 88% after it, quiet, its start the reading after the gap. Memory left
            //    at step 4: its figure on the page carries no tone.
            minutes.readWithoutDisks(61);
            assertThat(mails()).as("step 7: no disks read, nothing moves").isEmpty();
            assertThat(lines(UsageTrouble.Rule.DISK, server)).as("step 7: the system disk is still said")
                .anySatisfy(line -> assertThat(line).startsWith("warning The system disk of " + name + " is 88%"));
            minutes.read(62, 100, ROOMY_KB, CALM_SENSOR, 88);
            minutes.read(64, 100, ROOMY_KB, CALM_SENSOR, 88);
            assertThat(mails()).as("step 7: staying is quiet, across the gap too").isEmpty();
            assertThat(disk(server, "/").since()).as("step 7: the gap started it again").isEqualTo(minutes.at(64));
            assertThat(memoryNowTag(adminGet(page).body())).as("step 7: memory is no longer short: no tone")
                .doesNotContain("hh-usage-watch");

            // 8. 96% is critical, one more mail; 92% and 82% stay over its leaving lines (90%, 80%) quietly; roomy
            //    again, one more.
            minutes.read(65, 100, ROOMY_KB, CALM_SENSOR, 96);
            assertThat(mails()).as("step 8: critical, one more mail").singleElement().asString()
                .startsWith(ADDRESS + " | The system disk of " + name + " is 96% full | 4 GB of 100 GB is left.");
            minutes.read(66, 100, ROOMY_KB, CALM_SENSOR, 92);
            assertThat(lines(UsageTrouble.Rule.DISK, server)).as("step 8: still an error at 92%")
                .anySatisfy(line -> assertThat(line).startsWith("error The system disk of " + name + " is 92% full"));
            minutes.read(67, 100, ROOMY_KB, CALM_SENSOR, 82);
            assertThat(mails()).as("step 8: easing within its lines is quiet").isEmpty();
            minutes.read(68, 100, ROOMY_KB, CALM_SENSOR, 40);
            assertThat(subjects()).as("step 8: one mail, leaving")
                .containsExactly("The system disk of " + name + " has room again: 40% full");
            assertThat(UsageTrouble.of(server(server))).as("step 8: only the big store is still stored")
                .singleElement().satisfies(finding -> assertThat(finding.mount()).isEqualTo("/srv/big"));

            // 9. A server whose last probe failed counts as not answering on the tile.
            Row failed = server(server);
            failed.set(HostModel.LAST_ERROR_KIND, HostProbe.FailureKind.DOCKER_ABSENT.token);
            Models.get(HostModel.class).save(failed);
            assertThat(tile()[2] - tileBefore[2]).as("step 9: the tile counts it").isEqualTo(1);

            // 10. Its drives' heat, from the hourly storage reading, ZA19CECT stating a limit of 70 and ZA19D4TR none
            //     (60 assumed), ZA19NEVR asleep and never read throughout. a. ZA19CECT at 65, its limit minus 5: one
            //     mail, a warning, and the page's drive row says the heat. b. Both closer: quiet, still one warning
            //     naming both. c. ZA19CECT at its limit: one more mail, an error. d. Hotter, ZA19D4TR asleep (its heat
            //     kept as last read): quiet. e. ZA19CECT at 65, at the warning line: still an error, quiet. f. At 64
            //     under it: back to a warning without a mail. g. ZA19CECT at 60, 5 under the warning line, ZA19D4TR at
            //     49, more than 5 under its own: one drive left, quiet. h. ZA19CECT at 59: one mail, cooled, no line.
            String near = ". A few degrees more take a drive over its limit, where it wears out sooner and can fail; the"
                + " heat of a check reading every file, or a warm day, is enough for that.";
            String over = ". A drive this hot wears out sooner and can fail.";
            String advice = " Give the drives air: check that the case fans turn and blow across the drives, and that"
                + " nothing blocks the airflow.";
            String nearTitle = "A drive of " + name + " is close to its temperature limit";
            String bothNear = "warning 2 drives of " + name + " are close to their temperature limit | ";
            String assumedNear = " degrees, close to the 60 assumed as no limit of its own was read";
            drives(server, hot("ZA19CECT", 65, true), hot("ZA19D4TR", 50, false), asleep("ZA19NEVR"));
            minutes.read(70, 100, ROOMY_KB, CALM_SENSOR, 40);
            assertThat(mails()).as("step 10a: one mail, a warning").containsExactly(ADDRESS + " | " + nearTitle
                + " | ZA19CECT at 65 degrees, close to its own limit of 70" + near + advice);
            assertThat(lines(UsageTrouble.Rule.DRIVE_HEAT, server)).as("step 10a: one line for the server")
                .containsExactly("warning " + nearTitle + " | ZA19CECT at 65 degrees, close to its own limit of 70"
                    + near + advice + open);
            assertThat(adminGet(page).body()).as("step 10a: the drive's row says its heat")
                .contains("Healthy. 65 degrees, its own limit 70")
                .contains("Healthy. 50 degrees; no limit of its own read, 60 assumed");
            drives(server, hot("ZA19CECT", 69, true), hot("ZA19D4TR", 55, false), asleep("ZA19NEVR"));
            minutes.read(71, 100, ROOMY_KB, CALM_SENSOR, 40);
            assertThat(mails()).as("step 10b: closer is quiet").isEmpty();
            assertThat(lines(UsageTrouble.Rule.DRIVE_HEAT, server)).as("step 10b: one warning naming both")
                .containsExactly(bothNear + "ZA19CECT at 69 degrees, close to its own limit of 70 and ZA19D4TR at 55"
                    + assumedNear + near + advice + open);
            drives(server, hot("ZA19CECT", 70, true), hot("ZA19D4TR", 56, false), asleep("ZA19NEVR"));
            minutes.read(72, 100, ROOMY_KB, CALM_SENSOR, 40);
            String overBoth = " | ZA19CECT at 70 degrees, too hot for its own limit of 70 and ZA19D4TR at 56"
                + assumedNear + over + advice;
            assertThat(mails()).as("step 10c: one more mail, an error").containsExactly(ADDRESS + " | A drive of "
                + name + " is too hot" + overBoth);
            assertThat(lines(UsageTrouble.Rule.DRIVE_HEAT, server)).as("step 10c: the line is an error")
                .containsExactly("error A drive of " + name + " is too hot" + overBoth + open);
            drives(server, hot("ZA19CECT", 72, true), asleep("ZA19D4TR"), asleep("ZA19NEVR"));
            minutes.read(73, 100, ROOMY_KB, CALM_SENSOR, 40);
            assertThat(mails()).as("step 10d: hotter is quiet").isEmpty();
            assertThat(lines(UsageTrouble.Rule.DRIVE_HEAT, server)).as("step 10d: the asleep drive as last read")
                .containsExactly("error A drive of " + name + " is too hot | ZA19CECT at 72 degrees, too hot for its"
                    + " own limit of 70 and ZA19D4TR at 56" + assumedNear + ", as last read" + over + advice + open);
            drives(server, hot("ZA19CECT", 65, true), hot("ZA19D4TR", 52, false), asleep("ZA19NEVR"));
            minutes.read(74, 100, ROOMY_KB, CALM_SENSOR, 40);
            assertThat(mails()).as("step 10e: at the warning line, quiet").isEmpty();
            assertThat(lines(UsageTrouble.Rule.DRIVE_HEAT, server)).as("step 10e: still an error")
                .containsExactly("error A drive of " + name + " is too hot | ZA19CECT at 65 degrees, too hot for its"
                    + " own limit of 70 and ZA19D4TR at 52" + assumedNear + over + advice + open);
            drives(server, hot("ZA19CECT", 64, true), hot("ZA19D4TR", 50, false), asleep("ZA19NEVR"));
            minutes.read(75, 100, ROOMY_KB, CALM_SENSOR, 40);
            assertThat(mails()).as("step 10f: back to a warning, quiet").isEmpty();
            assertThat(lines(UsageTrouble.Rule.DRIVE_HEAT, server)).as("step 10f: a warning again")
                .containsExactly(bothNear + "ZA19CECT at 64 degrees, close to its own limit of 70 and ZA19D4TR at 50"
                    + assumedNear + near + advice + open);
            drives(server, hot("ZA19CECT", 60, true), hot("ZA19D4TR", 49, false), asleep("ZA19NEVR"));
            minutes.read(76, 100, ROOMY_KB, CALM_SENSOR, 40);
            assertThat(mails()).as("step 10g: one drive cooled, quiet").isEmpty();
            assertThat(lines(UsageTrouble.Rule.DRIVE_HEAT, server)).as("step 10g: the other one left")
                .containsExactly("warning " + nearTitle + " | ZA19CECT at 60 degrees, close to its own limit of 70"
                    + near + advice + open);
            drives(server, hot("ZA19CECT", 59, true), hot("ZA19D4TR", 49, false), asleep("ZA19NEVR"));
            minutes.read(77, 100, ROOMY_KB, CALM_SENSOR, 40);
            assertThat(subjects()).as("step 10h: one mail, cooled")
                .containsExactly("The drives of " + name + " have cooled down again");
            assertThat(lines(UsageTrouble.Rule.DRIVE_HEAT, server)).as("step 10h: no line").isEmpty();

            // 11. 5% of memory available for 16 minutes while the kernel says no work waits for it: it copes, nothing
            //     is said. Then a reading whose kernel has no pressure file: what is established is the available
            //     memory alone, short for the whole window, and that is said, without a word of waiting.
            for (int k = 80; k <= 95; k++) {
                minutes.read(k, 100, SHORT_KB, CALM_SENSOR, 40);
            }
            assertThat(mails()).as("step 11: little available and no waiting is quiet").isEmpty();
            assertThat(lines(UsageTrouble.Rule.MEMORY, server)).as("step 11: no line").isEmpty();
            minutes.memoryWaiting = null;
            minutes.read(96, 100, SHORT_KB, CALM_SENSOR, 40);
            assertThat(lines(UsageTrouble.Rule.MEMORY, server)).as("step 11: THE ASSERTION, the pressure unread,"
                + " available memory short for its window is said").singleElement()
                .satisfies(line -> assertThat(line).startsWith("warning " + name + " is short of memory | Less than"
                    + " 10% has been free for ").contains(": 800 MB of 15.6 GB now. trouble-photos-" + tag)
                    .doesNotContain("waited"));

            // 12. A second record of the same machine (its Incus daemon, over the same ssh lane) reads the same
            //     filesystems and drives; memory has room again first. a. Read in the minute the machine's own record
            //     read: the system disk at 96% and the big store (latched there since step 0, so no new mail) are the
            //     own record's; a mount only the second record holds is its own. b. The own record unread for four
            //     minutes: the second record says them itself, the unknown never dropped. c. The own record read
            //     again: the second record leaves them to it without a word.
            String secondName = name + "-incus";
            int second = HostFixtures.admittedDockerHost(secondName, 16_384);
            cleanUp.push(() -> HostFixtures.remove(second));
            Row secondRow = Models.get(HostModel.class).findById(second);
            secondRow.set(HostModel.MODE, HostModel.MODE_SSH);
            secondRow.set(HostModel.SSH_TARGET, "root@" + name + ".test");
            Models.get(HostModel.class).save(secondRow);
            minutes.read(97, 100, ROOMY_KB, CALM_SENSOR, 40);
            mails();
            String shared = 100 * GIB + " " + 96 * GIB + " /\n" + BIG + " " + (BIG / 10 * 9 + GIB) + " /srv/big\n";
            String ownMount = 100 * GIB + " " + 95 * GIB + " /var/lib/incus\n";
            minutes.read(98, 100, ROOMY_KB, CALM_SENSOR, 96);
            settle(second, minutes.at(98), shared + ownMount);
            assertThat(UsageTrouble.of(server(second), UsageTrouble.Rule.DISK)).as("step 12a: THE ASSERTION, a mount"
                + " the own record read now is not the second record's").extracting(UsageTrouble.Finding::mount)
                .containsExactly("/var/lib/incus");
            assertThat(subjects()).as("step 12a: the system disk said once, on the own record, the second's own mount")
                .hasSize(2).contains("The system disk of " + name + " is 96% full")
                .anySatisfy(subject -> assertThat(subject).startsWith("/var/lib/incus of "));
            settle(second, minutes.at(102), shared + ownMount);
            assertThat(UsageTrouble.of(server(second), UsageTrouble.Rule.DISK)).as("step 12b: THE ASSERTION, the own"
                    + " record's reading old, the second record says them").extracting(UsageTrouble.Finding::mount)
                .containsExactlyInAnyOrder("/", "/srv/big", "/var/lib/incus");
            mails();
            minutes.read(103, 100, ROOMY_KB, CALM_SENSOR, 96);
            settle(second, minutes.at(103), shared + ownMount);
            assertThat(UsageTrouble.of(server(second), UsageTrouble.Rule.DISK)).as("step 12c: left to the own record")
                .extracting(UsageTrouble.Finding::mount).containsExactly("/var/lib/incus");
            assertThat(subjects()).as("step 12c: without a word").isEmpty();

            // 13. A drive both records read too hot is said once, on the own record; the second record says only the
            //     drive it alone reads. The own record's storage reading grown old, the second record says both. Read
            //     fresh again, with the second record's own drive gone from its reading: the second record hands the
            //     shared drive back without a "cooled down" word.
            drives(server, hot("ZA19CECT", 70, true));
            drives(second, hot("ZA19CECT", 70, true), hot("ZA19INCS", 70, true));
            minutes.read(104, 100, ROOMY_KB, CALM_SENSOR, 96);
            settle(second, minutes.at(104), shared + ownMount);
            assertThat(lines(UsageTrouble.Rule.DRIVE_HEAT, server)).as("step 13: the own record says its drive")
                .singleElement().asString().contains("ZA19CECT").doesNotContain("ZA19INCS");
            assertThat(lines(UsageTrouble.Rule.DRIVE_HEAT, second)).as("step 13: THE ASSERTION, the second record"
                + " says only its own drive").singleElement().asString().contains("ZA19INCS")
                .doesNotContain("ZA19CECT");
            Row own = Models.get(HostModel.class).find().noCache().where(HostModel.ID.eq(server)).first();
            HostStorage.record(Objects.requireNonNull(own), List.of(hot("ZA19CECT", 70, true)),
                Now.instant().minus(Duration.ofDays(30)));
            Models.get(HostModel.class).save(own);
            settle(second, minutes.at(105), shared + ownMount);
            assertThat(lines(UsageTrouble.Rule.DRIVE_HEAT, second)).as("step 13: the own reading old, the second"
                + " record says both").singleElement().asString().contains("ZA19INCS").contains("ZA19CECT");
            mails();
            drives(server, hot("ZA19CECT", 70, true));
            drives(second, hot("ZA19CECT", 70, true));
            minutes.read(106, 100, ROOMY_KB, CALM_SENSOR, 96);
            settle(second, minutes.at(106), shared + ownMount);
            assertThat(lines(UsageTrouble.Rule.DRIVE_HEAT, second)).as("step 13: handed back").isEmpty();
            assertThat(subjects()).as("step 13: THE ASSERTION, handed back without a word, the own record still hot")
                .isEmpty();
            assertThat(lines(UsageTrouble.Rule.DRIVE_HEAT, server)).as("step 13: the own record says it")
                .singleElement().asString().contains("ZA19CECT");
        } finally {
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
        }
    }

    /** @return the server's stored finding of one filesystem */
    private static UsageTrouble.Finding disk(int server, String mount) {
        return UsageTrouble.of(server(server), UsageTrouble.Rule.DISK).stream()
            .filter(finding -> finding.mount().equals(mount)).findFirst().orElseThrow();
    }

    /** Records the server's storage reading of now: its drives as SMART read them, the heartbeat's way. */
    private static void drives(int server, StorageDevice... drives) {
        Row row = Models.get(HostModel.class).find().noCache().where(HostModel.ID.eq(server)).first();
        HostStorage.record(Objects.requireNonNull(row), List.of(drives), Now.instant());
        Models.get(HostModel.class).save(row);
    }

    /** @return a healthy drive at {@code celsius}, its limit 70 where it states it, else the 60 assumed */
    private static StorageDevice hot(String serial, int celsius, boolean stated) {
        return StorageDevice.judged(StorageHealthSources.SMART.id(), serial, StorageHealth.HEALTHY, null, null)
            .withTemperature(new DriveTemperature(celsius, stated ? 70 : DriveTemperature.ASSUMED_LIMIT, stated,
                false));
    }

    /** @return a drive asleep, not woken to be read: its temperature not known */
    private static StorageDevice asleep(String serial) {
        return StorageDevice.notKnown(StorageHealthSources.SMART.id(), serial, StorageDevice.NotKnown.ASLEEP, null);
    }

    /** Reads minute {@code at} of another record of the journey's machine, calm, holding these filesystems. */
    private static void settle(int record, Instant at, String disks) {
        UsageTrouble.settle(record, Objects.requireNonNull(HostReadings.parse(HostFixtures.minuteOutput(1_000, 0,
            8_000, 0, ROOMY_KB, 1_024_000, 1_000_000_000L, 0, 0, "86400.55", CALM_SENSOR, disks))), at);
    }

    /** The journey's server read once a minute, its processor counters running on, its apps swept after it. */
    private static final class Readings {

        private final int server;
        private final int build;
        private final int photos;
        private final Instant base;
        private long busy = 1_000;
        private long idle = 8_000;

        /** The share of the last minute work waited for memory, as the pressure file says it; null without it. */
        String memoryWaiting = "0.00";

        /** The swap left free, of 1024000 kB. */
        long swapFreeKb = 1_024_000;
        Readings(int server, int build, int photos, Instant base) {
            this.server = server;
            this.build = build;
            this.photos = photos;
            this.base = base;
        }

        Instant at(int minute) {
            return this.base.plus(Duration.ofMinutes(minute)).plusSeconds(10);
        }

        /**
         * Reads minute {@code k} as the sampler does: the server judged, then its apps swept.
         *
         * @param busyPerMil the processor's busy ticks of 1000
         * @param rootGib    the system disk's GB used of 100
         */
        void read(int k, int busyPerMil, long availableKb, String sensors, long rootGib) {
            long big = BIG / 10 * 9 + (k >= 60 ? GIB : 0);
            this.read(k, busyPerMil, availableKb, sensors,
                100 * GIB + " " + rootGib * GIB + " /\n" + BIG + " " + big + " /srv/big\n");
        }

        /** Reads minute {@code k}, calm, without its disks part. */
        void readWithoutDisks(int k) {
            this.read(k, 100, ROOMY_KB, CALM_SENSOR, "");
        }

        private void read(int k, int busyPerMil, long availableKb, String sensors, String disks) {
            this.busy += busyPerMil;
            this.idle += 1_000 - busyPerMil;
            Instant at = this.at(k);
            HostReadings.Reading reading = Objects.requireNonNull(HostReadings.parse(HostFixtures.minuteOutput(
                this.busy, 0, this.idle, 0, availableKb, this.swapFreeKb, 1_000_000_000L, 0, 0, "86400.55", sensors,
                disks, this.memoryWaiting)));
            UsageTrouble.settle(this.server, reading, at);
            UsageCounting.AppSweep sweep = new UsageCounting.AppSweep();
            sweep.workload(this.build, busyPerMil >= 900 ? 2.84 : 0.2, GIB);
            sweep.workload(this.photos, 0.1, 5 * GIB);
            sweep.count(at);
        }
    }

    private static Row server(int id) {
        return Models.get(HostModel.class).findById(id);
    }

    private static int onServer(int app, int server) {
        Row row = Models.get(InstanceModel.class).findById(app);
        row.set(InstanceModel.HOST_ID, server);
        Models.get(InstanceModel.class).save(row);
        return app;
    }

    /** @return the mails sent since the last call, as "address | subject | text" */
    private static List<String> mails() {
        List<String> mails = new ArrayList<>();
        for (OutgoingMessage sent : FakeTransport.sent()) {
            MailEnvelope mail = sent.messageAs(MailEnvelope.class);
            String text = AlertMails.text(mail).strip();
            mails.add(sent.route() + " | " + AlertMails.subject(mail) + (text.isEmpty() ? "" : " | " + text));
        }
        FakeTransport.reset();
        return mails;
    }

    /** @return the subjects of the mails sent since the last call */
    private static List<String> subjects() {
        List<String> subjects = new ArrayList<>();
        for (OutgoingMessage sent : FakeTransport.sent()) {
            subjects.add(AlertMails.subject(sent.messageAs(MailEnvelope.class)));
        }
        FakeTransport.reset();
        return subjects;
    }

    /**
     * @return the dashboard's attention lines of one rule about the server, as "severity title | detail -> target
     *         (action)"
     */
    private static List<String> lines(UsageTrouble.Rule rule, int server) {
        List<AttentionItem> items = new ArrayList<>();
        if (rule == UsageTrouble.Rule.DISK) {
            HostAttention.disksFillingUp(items, true, store -> null);
        } else {
            HostAttention.usageTrouble(items, rule);
        }
        LocaleChain reader = LocaleChain.ofTags("en");
        List<String> lines = new ArrayList<>();
        for (AttentionItem item : items) {
            String target = item.target() == null ? "" : item.target().toUrl();
            if (target.equals("/admin/" + HohenheimSlugs.HOSTS + "/" + server + "/open")) {
                lines.add(item.severity().key() + " " + item.title().resolve(reader, Zenit.getMessageResolver())
                    + " | " + Objects.requireNonNull(item.detail()).resolve(reader, Zenit.getMessageResolver())
                    + " -> " + target + " (" + Objects.requireNonNull(item.action())
                        .resolve(reader, Zenit.getMessageResolver()) + ")");
            }
        }
        return lines;
    }

    /** @return the opening tag of the page's memory figure now, which carries its tone */
    private static String memoryNowTag(String page) {
        Matcher matcher = Pattern.compile("<span[^>]*data-hh-usage-now=\"memory\"[^>]*>").matcher(page);
        assertThat(matcher.find()).as("the page draws memory now").isTrue();
        return matcher.group();
    }

    /** @return the Servers tile's counts of busy, nearly full and not answering servers */
    private static int[] tile() {
        Panel admin = Objects.requireNonNull(PanelRegistry.getBySlug(HohenheimSlugs.ADMIN), "the admin panel");
        AccessContext operator = TenantConduits.operator();
        DashboardStat servers = DashboardStats.read(admin, AppDirectory.read(admin, operator), operator).stream()
            .filter(stat -> stat.key().equals("servers")).findFirst().orElseThrow();
        String detail = Objects.requireNonNullElse(servers.detail(), "");
        return new int[] {count(detail, "busy"), count(detail, "nearly full"), count(detail, "do(?:es)? not answer")};
    }

    private static int count(String detail, String words) {
        Matcher matcher = Pattern.compile("(\\d+) " + words).matcher(detail);
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
    }
}
