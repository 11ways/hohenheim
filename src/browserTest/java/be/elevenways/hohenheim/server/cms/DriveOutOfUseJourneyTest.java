package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.NotificationChannelModel;
import be.elevenways.hohenheim.server.host.DiskSpace;
import be.elevenways.hohenheim.server.host.DriveSelfTests;
import be.elevenways.hohenheim.server.host.DriveSmart;
import be.elevenways.hohenheim.server.host.DriveTemperature;
import be.elevenways.hohenheim.server.host.HostAlerts;
import be.elevenways.hohenheim.server.host.HostDrives;
import be.elevenways.hohenheim.server.host.HostProbe;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.HostStorage;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.ServerCooling;
import be.elevenways.hohenheim.server.host.StorageDevice;
import be.elevenways.hohenheim.server.host.StorageHealthSource;
import be.elevenways.hohenheim.server.host.StorageHealthSources;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.traffic.UsageCounting;
import be.elevenways.hohenheim.test.AlertMails;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.TrafficFixtures;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.time.Now;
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
import be.elevenways.zenit.delivery.server.transport.DsnOrigin;
import be.elevenways.zenit.delivery.server.transport.OutgoingMessage;
import be.elevenways.zenit.delivery.server.transport.TransportTypes;
import be.elevenways.zenit.delivery.test.support.FakeTransport;
import be.elevenways.zenit.notifications.server.NotificationDispatcher;
import be.elevenways.zenit.notifications.server.Notifications;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A drive taken out of use (Jelle, 2026-12-16: "When a drive is stopped, we should not wake it again just to get
 * information"): Gobelijn's failing drive argon taken out of use through server_set, its motor stopped through the
 * privileged helper's drive-stop arm and never asked anything else; the SMART read leaves it alone, no self-test
 * starts on it, the fans hand over to the next drive, it is stopped again when found spinning, pulled without an
 * alert, and put back in use.
 *
 * AIDEV-NOTE: the machine's shell is a fake that keeps every helper call and every storage sweep: what it answers is
 * what the helper prints (drive-stop's lines, smart-health's {@code @@left}); the helper's own text is bound by
 * PrivilegedHelperDriftTest, and smartctl's behaviour on a real sleeping drive is not proven here.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class DriveOutOfUseJourneyTest extends HohenheimHttpTestBase {

    private static final String ARGON = "Z8414GCY";

    private static final String BOTANY = "ZA19CECT";

    private static final String MEMBER = "ZVT291ZC";

    private static final String SYSTEM = "MS150100TTS000023091";

    private static final long GIB = 1024L * 1024 * 1024;

    private static final String ADDRESS = "ops@drives-out.example.test";

    /** Gobelijn's three fans, each turning, as the minute's reading prints them. */
    private static final String FANS = "nct6799 2 994 125 5\nnct6799 5 1229 255 0\nnct6799 7 1235 255 0\n";

    @Test
    void aDriveTakenOutOfUseIsStoppedNeverWokenAndLeavesWithoutAnAlert() throws Exception {
        String tag = McpCalls.letters();
        String name = "drives-gobelijn-" + tag;
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        NotificationChannelModel channels = Models.get(NotificationChannelModel.class);
        try {
            TrafficFixtures.countUnder(cleanUp, "drives-" + tag);
            int gobelijn = CoolingWorld.machine(name, cleanUp);
            cleanUp.push(() -> UsageCounting.retain(Set.of(), Set.of()));
            Machine machine = new Machine();
            HostShell.SHELLS.install(server -> server != null && Objects.equals(server.get(HostModel.ID), gobelijn)
                ? machine : real.of(server));
            cleanUp.push(() -> HostShell.SHELLS.restoreInstalled(shellsBefore));
            FakeTransport.install();
            FakeTransport.reset();
            Notifications.install(new NotificationDispatcher(Map.of(DeliveryChannel.MAIL,
                List.of(TransportTypes.create("fake://ok", DsnOrigin.OPERATOR))), 1, true));
            cleanUp.push(() -> {
                Notifications.install(null);
                FakeTransport.reset();
            });
            Row channel = channels.createEmptyRow();
            channel.set(NotificationChannelModel.NAME, "drives-out-" + tag);
            channel.set(NotificationChannelModel.KIND, NotificationChannelModel.KIND_MAIL);
            channel.set(NotificationChannelModel.ADDRESS, ADDRESS);
            channel.set(NotificationChannelModel.LOCALE, "en");
            channels.save(channel);
            cleanUp.push(() -> HardDeletes.row(channels, channel));
            CoolingWorld.drive(gobelijn, ARGON, "[{\"kind\":\"filesystem\",\"name\":\"argon\",\"type\":\"btrfs\"}]",
                null);
            CoolingWorld.drive(gobelijn, BOTANY, "[{\"kind\":\"filesystem\",\"name\":\"botany\",\"type\":\"ext4\","
                + "\"mount\":\"/srv/botany\"}]", null);
            CoolingWorld.drive(gobelijn, MEMBER, "[{\"kind\":\"pool\",\"name\":\"tardis\"}]", null);
            CoolingWorld.drive(gobelijn, SYSTEM, "[{\"kind\":\"system\"}]", null);
            cleanUp.push(() -> Models.get(HostDriveModel.class).find().where(HostDriveModel.SERVER_ID.eq(gobelijn))
                .all().forEach(Models.get(HostDriveModel.class)::delete));
            AccessContext operator = TenantConduits.operator();
            McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
            McpHttpSession admin = McpCalls.presetSession(mcp, URI.create(baseUrl() + "/zn/mcp/"
                + HohenheimMcpModule.SERVER_NAME), TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            String code = McpCalls.code(HostModel.MODEL_ID, gobelijn, operator);
            CoolingWorld.Minutes minutes = new CoolingWorld.Minutes(Now.instant().truncatedTo(ChronoUnit.HOURS)
                .plus(Duration.ofDays(2)));

            // 1. Refused, each saying which rule holds, and nothing is sent to the machine: the system's own drive, a
            //    drive of a pool, a drive holding a mounted filesystem, a drive the server does not have, a state
            //    that is none.
            assertThat(admin.call("server_set", Map.of("code", code, "drives", SYSTEM + "=out_of_use")).text())
                .as("step 1: the system's drive").contains(name + " runs from the drive " + SYSTEM);
            assertThat(admin.call("server_set", Map.of("code", code, "drives", MEMBER + "=out_of_use")).text())
                .as("step 1: a pool's drive").contains("The drive " + MEMBER + " is part of tardis, a pool or set");
            assertThat(admin.call("server_set", Map.of("code", code, "drives", BOTANY + "=out_of_use")).text())
                .as("step 1: mounted").contains("holds a filesystem mounted at /srv/botany: unmount it first");
            assertThat(admin.call("server_set", Map.of("code", code, "drives", "NOPE=out_of_use")).text())
                .as("step 1: no such drive").contains(name + " has no drive NOPE");
            assertThat(admin.call("server_set", Map.of("code", code, "drives", ARGON + "=asleep")).text())
                .as("step 1: no such state").contains("'" + ARGON + "=asleep' names no drive and what to do");
            assertThat(machine.calls).as("step 1: nothing sent").isEmpty();

            // 2. In use, as today: a sweep reads every drive (argon latched healthy); the fans given to the drives
            //    follow argon, 7 under its 55: pwm 235. No drive is out of use, so the minute asks no drive anything.
            sweep(name, machine, "sda=" + BOTANY, "sdb=" + ARGON, "sdc=" + MEMBER, "nvme0n1=" + SYSTEM);
            assertThat(HostAlerts.of(CoolingWorld.server(gobelijn)).judged(StorageHealthSources.SMART.id() + "/" + ARGON))
                .as("step 2: argon latched").isEqualTo("healthy");
            minutes.read(gobelijn, 0, 62, FANS);
            assertThat(admin.call("server_set", Map.of("code", code, "fans", "5=drives,7=drives")).error())
                .as("step 2: fans chosen").isFalse();
            CoolingWorld.drives(gobelijn, Now.instant(), CoolingWorld.gobelijnHeat(60, 48, 49));
            minutes.read(gobelijn, 1, 62, FANS);
            assertThat(machine.take()).as("step 2: only the fans").containsExactly("fan-control set nct6799 5:235 7:235");

            // 3. argon taken out of use: stopped at once through the helper, the only thing sent; the first stop is
            //    no waking. The read says it, with its last reading.
            machine.stop = "stopped " + ARGON + "\n";
            McpHttpSession.Answer out = admin.call("server_set", Map.of("code", code, "drives", ARGON + "=out_of_use"));
            assertThat(out.error()).as("step 3: taken out: " + out.text()).isFalse();
            assertThat(machine.take()).as("step 3: stopped, nothing else").containsExactly("drive-stop " + ARGON);
            Row argon = drive(gobelijn, ARGON);
            assertThat(argon.get(HostDriveModel.OUT_OF_USE_SINCE)).as("step 3: since").isNotNull();
            assertThat(argon.get(HostDriveModel.STOPPED_AT)).as("step 3: stopped").isNotNull();
            assertThat(argon.get(HostDriveModel.WOKEN_COUNT)).as("step 3: the first stop counts nothing").isNull();
            assertThat(read(gobelijn, operator)).as("step 3: the read, its times in the house form")
                .containsPattern("Out of use since \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}, stopped\\. Last read"
                    + " \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}: Healthy");

            // 4. The next minutes: the helper finds it asleep; the fans follow botany, 10 under its 70: pwm 204; the
            //    temperatures say argon out of use, not followed. Nothing else is sent to the machine.
            machine.stop = "asleep " + ARGON + "\n";
            minutes.read(gobelijn, 2, 62, FANS);
            minutes.read(gobelijn, 3, 62, FANS);
            assertThat(machine.take()).as("step 4: asked whether it sleeps, the fans set; nothing else")
                .containsExactly("drive-stop " + ARGON, "fan-control set nct6799 5:204 7:204", "drive-stop " + ARGON,
                    "fan-control set nct6799 5:204 7:204");
            assertThat(cooling(gobelijn, operator)).as("step 4: the fans hand over")
                .contains("follow botany now: at 60 degrees").contains("argon out of use since ")
                .doesNotContain("argon 48");
            assertThat(drive(gobelijn, ARGON).get(HostDriveModel.STOPPED_AT)).as("step 4: stopped since step 3")
                .isEqualTo(argon.get(HostDriveModel.STOPPED_AT));

            // 5. The self-tests: due on both, started on botany alone, even while the reading still judges argon now.
            //    The reading holds argon's temperature, its last before the sweep leaves it alone.
            List<String> asked = new ArrayList<>();
            HostShell tests = (script, timeoutSeconds) -> {
                asked.add(script);
                return new HostShell.Result(0, "");
            };
            CoolingWorld.drives(gobelijn, Now.instant(), smart(ARGON).withTemperature(new DriveTemperature(48, 55,
                true, false)), smart(BOTANY));
            assertThat(DriveSelfTests.runDue(CoolingWorld.server(gobelijn), tests, Now.instant())).as("step 5: botany's")
                .isEqualTo(new DriveSelfTests.Started(BOTANY, DriveSelfTests.Kind.LONG));
            assertThat(String.join("\n", asked)).as("step 5: argon never asked").contains(BOTANY).doesNotContain(ARGON);

            // 6. The sweep names argon to the SMART read, which leaves it alone: its last reading is held with when it
            //    was read, its temperature with it, which the temperatures keep on its row and no fan follows; no
            //    self-test starts on it.
            sweep(name, machine, "sda=" + BOTANY, "sdb=" + ARGON, "sdc=" + MEMBER, "nvme0n1=" + SYSTEM);
            assertThat(machine.sweeps.getLast()).as("step 6: the SMART read told to leave argon alone")
                .contains(ARGON);
            assertThat(read(gobelijn, operator)).as("step 6: held as last read, never a fresh healthy")
                .containsPattern("stopped\\. Last read \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}: Healthy")
                .doesNotContain("not read now");
            ServerCooling.Temperature last = ServerCooling.of(CoolingWorld.server(gobelijn)).temperatures().stream()
                .filter(temperature -> ARGON.equals(temperature.drive())).findFirst().orElseThrow();
            assertThat(last.celsius() + "/" + last.limit() + " out=" + (last.out() != null) + " near=" + last.near())
                .as("step 6: its last temperature kept, out of use, never near").isEqualTo("48/55 out=true near=false");
            assertThat(Objects.requireNonNull(last.out()).lastRead()).as("step 6: read when the reading was made")
                .isNotNull();
            asked.clear();
            DriveSelfTests.runDue(CoolingWorld.server(gobelijn), tests, Now.instant());
            assertThat(String.join("\n", asked)).as("step 6: still no self-test on argon").doesNotContain(ARGON);

            // 7. Found spinning (a bus reset spun it up): stopped again and counted, said in words.
            machine.take();
            machine.stop = "stopped " + ARGON + "\n";
            minutes.read(gobelijn, 4, 62, FANS);
            assertThat(machine.take("drive-stop")).as("step 7: stopped again").containsExactly("drive-stop " + ARGON);
            assertThat(drive(gobelijn, ARGON).get(HostDriveModel.WOKEN_COUNT)).as("step 7: counted").isEqualTo(1);
            assertThat(read(gobelijn, operator)).as("step 7: said once, in the house form").containsPattern(
                "stopped; found spinning and stopped again once, at \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}(?!:)");

            // 8. Pulled from its bay: no mail, no attention item, its latch forgotten quietly; the read says it went
            //    as expected, and the minute asks nothing.
            FakeTransport.reset();
            sweep(name, machine, "sda=" + BOTANY, "sdc=" + MEMBER, "nvme0n1=" + SYSTEM);
            assertThat(mails(name)).as("step 8: no mail").isEmpty();
            assertThat(attention(name)).as("step 8: no attention item").isEmpty();
            assertThat(HostAlerts.of(CoolingWorld.server(gobelijn)).judged(StorageHealthSources.SMART.id() + "/" + ARGON))
                .as("step 8: latch gone").isNull();
            assertThat(read(gobelijn, operator)).as("step 8: as expected")
                .containsPattern("not there since \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}, as expected");
            minutes.read(gobelijn, 5, 62, FANS);
            assertThat(machine.take("drive-stop")).as("step 8: nothing asked of a drive not there").isEmpty();

            // 9. Back in its bay: the first sweep that finds it already leaves it alone. Put back in use: nothing sent
            //    to stop it; the next sweep asks it again and the read says its fresh state; the minute asks nothing.
            sweep(name, machine, "sda=" + BOTANY, "sdb=" + ARGON, "sdc=" + MEMBER, "nvme0n1=" + SYSTEM);
            assertThat(machine.sweeps.getLast()).as("step 9: back, still left alone").contains(ARGON);
            assertThat(read(gobelijn, operator)).as("step 9: still out of use").contains("Out of use since ");
            assertThat(admin.call("server_set", Map.of("code", code, "drives", ARGON + "=in_use")).error())
                .as("step 9: put back").isFalse();
            assertThat(drive(gobelijn, ARGON).get(HostDriveModel.OUT_OF_USE_SINCE)).as("step 9: in use").isNull();
            sweep(name, machine, "sda=" + BOTANY, "sdb=" + ARGON, "sdc=" + MEMBER, "nvme0n1=" + SYSTEM);
            assertThat(machine.sweeps.getLast()).as("step 9: asked again").doesNotContain(ARGON);
            assertThat(read(gobelijn, operator)).as("step 9: read again").doesNotContain("Out of use")
                .contains("serial " + ARGON + ". Holds: A filesystem called argon. Healthy.");
            minutes.read(gobelijn, 6, 62, FANS);
            assertThat(machine.take("drive-stop")).as("step 9: no look").isEmpty();
        } finally {
            while (!cleanUp.isEmpty()) {
                cleanUp.pop().run();
            }
        }
    }

    private static Row drive(int serverId, String serial) {
        return Models.get(HostDriveModel.class).find().noCache().where(HostDriveModel.SERVER_ID.eq(serverId))
            .where(HostDriveModel.IDENTITY.eq(serial)).first();
    }

    /** @return an ATA drive judged now by its counters, none of its self-tests in its log */
    private static StorageDevice smart(String serial) {
        return StorageDevice.ofSmart(StorageHealthSources.SMART.id(), serial,
            new DriveSmart(Map.of(), Map.of(), null, null, null, null));
    }

    /**
     * One storage sweep of the machine as the heartbeat runs it, each drive given as {@code node=serial}: the SMART
     * read answers it by its word, or, where the sweep's script names its serial to leave alone, as the helper does.
     */
    private static void sweep(String name, Machine machine, String... drives) {
        machine.drives = List.of(drives);
        HostProbe.recordSuccess(name, null, new DiskSpace(100 * GIB, 50 * GIB), null, HostStorage.read(name));
    }

    /** @return the server's drive lines of its read, as one text */
    private static String read(int serverId, AccessContext operator) {
        List<String> said = new ArrayList<>();
        for (RecordReadLines.Line line : HostDrives.readLines(List.of(String.valueOf(serverId)), operator)
                .getOrDefault(String.valueOf(serverId), List.of())) {
            said.add(line.name() + ": " + line.value());
        }
        return String.join("\n", said);
    }

    /** @return the server's temperatures and fans lines of its read, as one text */
    private static String cooling(int serverId, AccessContext operator) {
        List<String> said = new ArrayList<>();
        for (RecordReadLines.Line line : ServerCooling.readLines(List.of(String.valueOf(serverId)), operator)
                .getOrDefault(String.valueOf(serverId), List.of())) {
            said.add(line.name() + ": " + line.value());
        }
        return String.join("\n", said);
    }

    /** @return every mail the outbox sent about the server, as "subject | text" */
    private static List<String> mails(String name) {
        List<String> mails = new ArrayList<>();
        for (OutgoingMessage sent : FakeTransport.sent()) {
            MailEnvelope mail = sent.messageAs(MailEnvelope.class);
            if (mail.getSubject().contains(name)) {
                mails.add(AlertMails.subject(mail) + " | " + AlertMails.text(mail));
            }
        }
        return mails;
    }

    /** @return the storage items on the dashboard about the server, by title */
    private static List<String> attention(String name) {
        List<AttentionItem> items = new ArrayList<>();
        HostAttention.storageInTrouble(items);
        return items.stream().map(item -> item.title().resolve(LocaleChain.ofTags("en"), Zenit.getMessageResolver()))
            .filter(title -> title.contains(name)).toList();
    }

    /** Gobelijn's shell: every helper call kept as "verb args", every storage sweep kept whole. */
    private static final class Machine implements HostShell {

        private static final Pattern CALL = Pattern.compile(Pattern.quote(PrivilegedHelper.PATH)
            + "' ([a-z]+(?:-[a-z]+)+)((?: '[^']*')*)");

        final List<String> calls = new CopyOnWriteArrayList<>();
        final List<String> sweeps = new CopyOnWriteArrayList<>();
        volatile List<String> drives = List.of();
        volatile String stop = "";

        /** @return the calls since the last take, and forgets them */
        List<String> take() {
            List<String> taken = List.copyOf(this.calls);
            this.calls.clear();
            return taken;
        }

        /** @return the calls of one verb since the last take, and forgets every call */
        List<String> take(String verb) {
            return this.take().stream().filter(call -> call.startsWith(verb + " ")).toList();
        }

        @Override
        public Result run(String script, long timeoutSeconds) {
            if (script.contains(HostStorage.MARK)) {
                this.sweeps.add(script);
                return new Result(0, this.storage(script));
            }
            Matcher call = CALL.matcher(script);
            if (!call.find()) {
                return new Result(1, "not on this machine");
            }
            this.calls.add((call.group(1) + " " + call.group(2).replace("'", "").trim()).trim());
            return new Result(0, call.group(1).equals(PrivilegedHelper.Verb.DRIVE_STOP.token()) ? this.stop : "");
        }

        /** @return the storage sweep's output: the SMART listing and each drive's section, every other source empty */
        private String storage(String script) {
            StringBuilder smart = new StringBuilder();
            StringBuilder sections = new StringBuilder();
            for (String drive : this.drives) {
                String[] parts = drive.split("=");
                smart.append("disk NAME=\"").append(parts[0]).append("\" TYPE=\"disk\" SERIAL=\"").append(parts[1])
                    .append("\" WWN=\"\"\n");
                sections.append("== ").append(parts[0]).append('\n').append(script.contains(parts[1]) ? "@@left\n"
                    : "SMART overall-health self-assessment test result: PASSED\n@@exit 0\n");
            }
            StringBuilder out = new StringBuilder();
            for (StorageHealthSource source : StorageHealthSources.REGISTRY) {
                out.append(HostStorage.MARK).append(source.id()).append('\n')
                    .append(source == StorageHealthSources.SMART ? smart.toString() + sections : "").append('\n')
                    .append(HostStorage.STATUS).append(0).append('\n');
            }
            return out.append(HostStorage.MARK).append(HostStorage.END).append('\n').toString();
        }
    }
}
