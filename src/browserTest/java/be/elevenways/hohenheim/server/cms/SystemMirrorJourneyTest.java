package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.NotificationChannelModel;
import be.elevenways.hohenheim.server.host.DiskSpace;
import be.elevenways.hohenheim.server.host.HostProbe;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.HostStorage;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.StorageHealthSource;
import be.elevenways.hohenheim.server.host.StorageHealthSources;
import be.elevenways.hohenheim.server.host.SystemMirror;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.hohenheim.server.host.pool.SystemMirrorHalf;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.AlertMails;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.delivery.DeliveryChannel;
import be.elevenways.zenit.delivery.envelope.MailEnvelope;
import be.elevenways.zenit.delivery.server.transport.DsnOrigin;
import be.elevenways.zenit.delivery.server.transport.OutgoingMessage;
import be.elevenways.zenit.delivery.server.transport.TransportTypes;
import be.elevenways.zenit.delivery.test.support.FakeTransport;
import be.elevenways.zenit.notifications.server.NotificationDispatcher;
import be.elevenways.zenit.notifications.server.Notifications;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The drives a server runs from (Jelle, 2026-12-16: "you seem sure that eventually Hohenheim will be able to do this
 * from the web ui?"): Gobelijn's system mirror of two NVMe drives in its five states as the storage sweep reads them,
 * said in the server's read with one attention item and one alert for its arrays; a second half refused by the erase
 * rule of a pool of one drive and by the mirror's own rules through server_pool_set, then given by the helper's
 * system-mirror arm and followed until in step; a failure half-way; and a server on no mirror or on a layout Hohenheim
 * does not recognise, which is offered nothing.
 *
 * AIDEV-NOTE: the machine's shell is a fake: the mirror's read answers sysfs and lsblk as a real machine printed them
 * (Daystrom's drill VM, 2026-12-16), the helper's arms as install-host.sh prints them; what md, sgdisk and the firmware
 * really do is SystemMirrorLiveTest's.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class SystemMirrorJourneyTest extends HohenheimHttpTestBase {

    private static final String HEALTHY = "MS150100TTS000023091";

    private static final String NEW = "MS150100TTS000023085";

    private static final String SMALL = "S5GXNX0T123456";

    private static final String BLANK = "S4EVNF0N654321";

    private static final String ADDRESS = "ops@mirror.example.test";

    /** Gobelijn's partitions in sectors: the EFI partition, /boot, and the volume group's. */
    private static final String PARTS = "1 2048 1048576\n2 1050624 2097152\n3 3147776 1997260800";

    private static final String DISK_SECTORS = "2000409264";

    @Test
    void theSystemMirrorIsReadGivenItsSecondHalfAndFollowedInStep() throws Exception {
        String tag = McpCalls.letters();
        String name = "mirror-gobelijn-" + tag;
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        NotificationChannelModel channels = Models.get(NotificationChannelModel.class);
        try {
            int gobelijn = CoolingWorld.machine(name, cleanUp);
            int other = CoolingWorld.machine(name + "-plain", cleanUp);
            Machine machine = new Machine();
            Machine plain = new Machine();
            HostShell.SHELLS.install(server -> server != null && Objects.equals(server.get(HostModel.ID), gobelijn)
                ? machine : server != null && Objects.equals(server.get(HostModel.ID), other) ? plain
                : real.of(server));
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
            channel.set(NotificationChannelModel.NAME, "mirror-" + tag);
            channel.set(NotificationChannelModel.KIND, NotificationChannelModel.KIND_MAIL);
            channel.set(NotificationChannelModel.ADDRESS, ADDRESS);
            channel.set(NotificationChannelModel.LOCALE, "en");
            channels.save(channel);
            cleanUp.push(() -> HardDeletes.row(channels, channel));
            CoolingWorld.drive(gobelijn, HEALTHY, "[{\"kind\":\"system\"}]", "1");
            CoolingWorld.drive(gobelijn, NEW, "[{\"kind\":\"filesystem\",\"name\":\"vms\",\"type\":\"zfs_member\"}]",
                "2");
            CoolingWorld.drive(gobelijn, SMALL, "[]", null);
            CoolingWorld.drive(gobelijn, BLANK, "[]", null);
            for (int id : List.of(gobelijn, other)) {
                cleanUp.push(() -> Models.get(HostDriveModel.class).find().where(HostDriveModel.SERVER_ID.eq(id))
                    .all().forEach(Models.get(HostDriveModel.class)::delete));
            }
            CoolingWorld.helperVersion(gobelijn, PrivilegedHelper.VERSION);
            AccessContext operator = TenantConduits.operator();
            McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
            McpHttpSession admin = McpCalls.presetSession(mcp, URI.create(baseUrl() + "/zn/mcp/"
                + HohenheimMcpModule.SERVER_NAME), TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            String code = McpCalls.code(HostModel.MODEL_ID, gobelijn, operator);
            String plainCode = McpCalls.code(HostModel.MODEL_ID, other, operator);
            machine.reads.put(HEALTHY, "@@disk " + HEALTHY + " 1024209543168 0\n@@table gpt\n@@part 1 536870912 - EFI"
                + " System\n@@sig 1 linux_raid_member gobelijn:0\n@@mount /\n@@mount /boot\n@@mount /boot/efi\n"
                + "@@held md0 \n");
            machine.reads.put(NEW, "@@disk " + NEW + " 1024209543168 0\n@@table gpt\n@@part 1 1024208494592 zfs"
                + " Solaris /usr & Apple ZFS\n@@sig 1 zfs_member vms\n");
            machine.reads.put(SMALL, "@@disk " + SMALL + " 500107862016 0\n@@table\n@@blank yes\n");
            machine.reads.put(BLANK, "@@disk " + BLANK + " 1024209543168 0\n@@table\n@@blank no\n");

            // 1. ONE HALF ONLY, as Gobelijn ran after the move: the read names the healthy half by serial and bay, one
            //    error on the dashboard and one mail, never one per array; a second sweep sends nothing again.
            machine.mirror = gobelijnMirror("idle", "none", "none", NEW_NONE);
            sweep(name, machine);
            sweep(name, machine);
            assertThat(read(gobelijn, operator)).as("step 1: the read")
                .contains("runs on ONE HALF ONLY of its mirror of two drives, " + HEALTHY + " (1): the other half is"
                    + " missing")
                .contains("system md2: md2 holds /: one half only. Its halves: " + HEALTHY + " (1) in step");
            assertThat(attention(name)).as("step 1: one item, the mirror's")
                .containsExactly(name + " runs on one half of its system drives");
            assertThat(mails(name)).as("step 1: one mail").hasSize(1).first().asString()
                .contains(name + " runs on one half of its system drives |");

            // 2. Refused, each in its own words, nothing written: the system's own drive, a drive holding what no read
            //    names, a drive holding something not named, named without its preview's reading, a drive too small.
            assertThat(said(admin, code, HEALTHY, null, null)).as("step 2: the system's drive")
                .contains("no second half is given").contains(HEALTHY);
            assertThat(said(admin, code, BLANK, null, null)).as("step 2: unknown content")
                .contains("The drive " + BLANK + " holds data no read can name");
            assertThat(said(admin, code, NEW, null, null)).as("step 2: not named")
                .containsIgnoringCase("The drive " + NEW + " holds a partition table with 1 partition")
                .contains("name " + NEW + " under confirm");
            assertThat(said(admin, code, SMALL, null, null)).as("step 2: too small")
                .contains("The drive " + SMALL + " holds ").contains(", less than the ")
                .contains(" the partitions of the healthy half " + HEALTHY + " need");
            Row server = CoolingWorld.server(gobelijn);
            assertThatThrownBy(() -> new SystemMirrorHalf(Duration.ZERO).give(server, request(NEW, null), machine,
                progress(new ArrayList<>()))).as("step 2: named without the reading")
                .satisfies(refused -> assertThat(said((Violations) refused))
                    .contains("preview it first and give the reading"));
            assertThat(machine.take("system-mirror")).as("step 2: nothing written").isEmpty();

            // 3. The preview names what the drive holds, what happens, and the reading it is confirmed against.
            String preview = said(admin, code, NEW, NEW, null);
            Matcher token = Pattern.compile("give reading ([0-9a-f]{12})").matcher(preview);
            assertThat(token.find()).as("step 3: the preview names its reading: " + preview).isTrue();
            assertThat(preview).as("step 3: the plan").contains("the drive " + NEW + " (")
                .containsIgnoringCase("holding a partition table with 1 partition")
                .contains("becomes the second half of the mirror it runs from beside " + HEALTHY)
                .contains("about an hour per terabyte").contains("Adding it ERASES everything on the drive");

            // 4. A failure half-way: the helper stops at the table; the run names that step and the healthy half.
            machine.arm = new HostShell.Result(77, "step erase\nstep table\nhohenheim-helper: refused: the partition"
                + " table could not be copied\n");
            String reading = token.group(1);
            assertThatThrownBy(() -> new SystemMirrorHalf(Duration.ZERO).give(server, request(NEW, reading), machine,
                progress(new ArrayList<>()))).as("step 4: stopped at the table")
                .satisfies(refused -> assertThat(said((Violations) refused)).contains("stopped at the step table: the"
                    + " partition table could not be copied. The server still runs on its healthy half " + HEALTHY));
            assertThat(machine.take("system-mirror")).as("step 4: the arm asked once, new then healthy")
                .containsExactly("system-mirror " + NEW + " " + HEALTHY);

            // 5. Given: the arm's steps, then the rebuild followed while md rebuilds (the read says how far and how
            //    long, and no new alert), until both halves are in step; then one mail that they are.
            machine.arm = new HostShell.Result(0, "step erase\nstep table\nstep add md2\nstep add md1\nstep add md0\n"
                + "step boot\nmirrored " + NEW + "\n");
            String rebuilding = gobelijnMirror("recover", "147200", "294400 / 1997260800", NEW_SPARE);
            machine.afterArm.addAll(List.of(rebuilding, rebuilding, gobelijnMirror("idle", "none", "none",
                NEW_IN_STEP)));
            FakeTransport.reset();
            List<String> stages = new ArrayList<>();
            Microcopy given = new SystemMirrorHalf(Duration.ZERO).give(server, request(NEW, reading), machine,
                progress(stages));
            assertThat(CoolingWorld.say(given)).as("step 5: in step")
                .isEqualTo(name + " runs from both halves again, " + HEALTHY + " and " + NEW + ", in step");
            assertThat(stages).as("step 5: the run's two stages").containsExactly(SystemMirrorHalf.HALF_STAGE,
                SystemMirrorHalf.REBUILD_STAGE);
            assertThat(machine.take("system-mirror")).containsExactly("system-mirror " + NEW + " " + HEALTHY);
            machine.armed = false;
            machine.afterArm.clear();
            machine.mirror = rebuilding;
            sweep(name, machine);
            assertThat(read(gobelijn, operator)).as("step 5: rebuilding, how far and how long")
                .contains("being rebuilt onto " + NEW + " (2) from " + HEALTHY + " (1): 0% done, about ")
                .contains("md2 holds /: being rebuilt, 0% done. Its halves: " + HEALTHY + " (1) in step")
                .contains(NEW + " (2) being rebuilt").contains("md0 holds /boot/efi: waiting to be rebuilt");
            assertThat(attention(name)).as("step 5: no item while it rebuilds").isEmpty();
            machine.mirror = gobelijnMirror("idle", "none", "none", NEW_IN_STEP);
            sweep(name, machine);
            assertThat(read(gobelijn, operator)).as("step 5: in step")
                .contains("runs from a mirror of two drives, " + HEALTHY + " (1) and " + NEW + " (2), in step");
            assertThat(mails(name)).as("step 5: one mail, in step again").hasSize(1).first().asString()
                .startsWith("The system drives of " + name + " are in step again |");

            // 6. A half fails: an error again, one mail; its replacement is offered as a replacement.
            FakeTransport.reset();
            machine.mirror = gobelijnMirror("idle", "none", "none", NEW_FAULTY);
            sweep(name, machine);
            assertThat(read(gobelijn, operator)).as("step 6: failed")
                .contains("the half on " + NEW + " (2) failed. Replace it with a new drive");
            assertThat(attention(name)).as("step 6: one item").containsExactly(name + " runs on one half of its"
                + " system drives");
            assertThat(mails(name)).as("step 6: one mail").hasSize(1);
            assertThat(said(admin, code, SMALL, null, null)).as("step 6: still too small").contains("less than");

            // 7. A server on no mirror, and one on a layout Hohenheim does not recognise: said as facts, nothing
            //    offered.
            plain.mirror = "@@efi yes\n@@mount / /dev/sda2\n@@under / sda2 part\n@@under / sda disk\n";
            sweep(name + "-plain", plain);
            assertThat(read(other, operator)).as("step 7: plain").contains("runs from no mirror of drives: its system"
                + " lies on " + SMALL + " (Not known) without a second half");
            assertThat(said(admin, plainCode, NEW, null, null)).as("step 7: plain refused")
                .contains("runs from no mirror of drives, so there is no half to add");
            plain.mirror = "@@efi yes\n@@mount / /dev/md5\n@@under / md5 raid5\n@@under / sda1 part\n"
                + "@@md md5 raid5 3 0 idle 100 none none\n";
            sweep(name + "-plain", plain);
            assertThat(read(other, operator)).as("step 7: unknown").contains("runs from a layout Hohenheim does not"
                + " recognise (/ lies on md5, a raid5 array, not a mirror)");
            assertThat(said(admin, plainCode, NEW, null, null)).as("step 7: unknown refused")
                .contains("so no drive is added to it");
            assertThat(plain.take("system-mirror")).as("step 7: nothing written").isEmpty();
        } finally {
            while (!cleanUp.isEmpty()) {
                cleanUp.pop().run();
            }
        }
    }

    /** The new half's members as md lists them: none, being rebuilt, in step, failed. */
    private static final String NEW_NONE = "";

    private static final String NEW_SPARE = "spare";

    private static final String NEW_IN_STEP = "in_sync";

    private static final String NEW_FAULTY = "faulty";

    /**
     * @param member the new half's members' state, empty for none
     * @return Gobelijn's mirror as its read prints it: the healthy half on nvme0n1 in every array, md2 in the state
     *         given, md0 and md1 waiting their turn while md2 rebuilds
     */
    private static String gobelijnMirror(String action, String speed, String completed, String member) {
        boolean has = !member.isEmpty();
        boolean whole = NEW_IN_STEP.equals(member);
        StringBuilder text = new StringBuilder("@@efi yes\n");
        Map<String, String> mounts = new LinkedHashMap<>();
        mounts.put("/", "md2 3");
        mounts.put("/boot", "md1 2");
        mounts.put("/boot/efi", "md0 1");
        mounts.forEach((mount, array) -> {
            String[] md = array.split(" ");
            text.append("@@mount ").append(mount).append(" /dev/").append(md[0]).append('\n');
            text.append("@@under ").append(mount).append(' ').append(md[0]).append(" raid1\n");
            text.append("@@under ").append(mount).append(" nvme0n1p").append(md[1]).append(" part\n");
            text.append("@@under ").append(mount).append(" nvme0n1 disk\n");
        });
        mounts.forEach((mount, array) -> {
            String[] md = array.split(" ");
            boolean first = "md2".equals(md[0]);
            text.append("@@md ").append(md[0]).append(" raid1 2 ").append(whole ? 0 : 1).append(' ')
                .append(has && !whole && !NEW_FAULTY.equals(member) ? "recover" : "idle").append(" 1997260800 ")
                .append(first ? speed : "none").append(' ')
                .append(first ? completed : has && !whole && !NEW_FAULTY.equals(member) ? "delayed" : "none")
                .append('\n');
            text.append("@@member ").append(md[0]).append(" nvme0n1p").append(md[1]).append(" in_sync nvme0n1\n");
            if (has) {
                text.append("@@member ").append(md[0]).append(" nvme1n1p").append(md[1]).append(' ').append(member)
                    .append(" nvme1n1\n");
            }
        });
        text.append("@@disk nvme0n1 ").append(DISK_SECTORS).append(' ').append(HEALTHY).append('\n');
        for (String part : PARTS.split("\n")) {
            text.append("@@part nvme0n1 ").append(part).append('\n');
        }
        if (has) {
            text.append("@@disk nvme1n1 ").append(DISK_SECTORS).append(' ').append(NEW).append('\n');
            for (String part : PARTS.split("\n")) {
                text.append("@@part nvme1n1 ").append(part).append('\n');
            }
        }
        return text.toString();
    }

    private static SystemMirrorHalf.Request request(String with, String reading) {
        return new SystemMirrorHalf.Request(with, List.of(with), reading, List.of());
    }

    private static DiskPools.Progress progress(List<String> stages) {
        return new DiskPools.Progress() {
            @Override
            public void stepDone(@NonNull String stage, @NonNull Microcopy words) {
                stages.add(stage);
            }

            @Override
            public void stepSkipped(@NonNull String stage) {
            }

            @Override
            public boolean stopRequested() {
                return false;
            }
        };
    }

    /** @return the preview of server_pool_set action mirror, as the tool answers it */
    private static String said(McpHttpSession admin, String code, String with, String confirm, String reading) {
        Map<String, Object> arguments = new LinkedHashMap<>();
        arguments.put("code", code);
        arguments.put("action", SystemMirrorHalf.ACTION);
        arguments.put("preview", true);
        arguments.put("with", with);
        if (confirm != null) {
            arguments.put("confirm", confirm);
        }
        if (reading != null) {
            arguments.put("reading", reading);
        }
        return admin.call("server_pool_set", arguments).text();
    }

    private static String said(Violations refused) {
        List<String> said = new ArrayList<>();
        for (Violation violation : refused.all()) {
            said.add(CoolingWorld.say(violation.message()));
        }
        return String.join(" ", said);
    }

    /** One storage sweep of the machine as the heartbeat runs it. */
    private static void sweep(String name, Machine machine) {
        HostProbe.recordSuccess(name, null, new DiskSpace(100L << 30, 50L << 30), null, HostStorage.read(name));
        assertThat(machine.sweeps).as("swept").isPositive();
    }

    /** @return the server's system lines of its read, as one text */
    private static String read(int serverId, AccessContext operator) {
        List<String> said = new ArrayList<>();
        for (RecordReadLines.Line line : SystemMirror.readLines(List.of(String.valueOf(serverId)), operator)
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
            if (mail.getSubject().contains(name) && !mail.getSubject().contains(name + "-plain")) {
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
            .filter(title -> title.contains(name) && !title.contains(name + "-plain")).toList();
    }

    /**
     * Gobelijn's shell: the storage sweep answered with its md arrays and its mirror's read, the mirror's own read,
     * pool-one's read of each drive and the system-mirror arm; every helper call kept as "verb args".
     */
    private static final class Machine implements HostShell {

        private static final Pattern CALL = Pattern.compile(Pattern.quote(PrivilegedHelper.PATH)
            + "' ([a-z]+(?:-[a-z]+)+)((?: '[^']*')*)");

        final List<String> calls = new CopyOnWriteArrayList<>();
        final Map<String, String> reads = new LinkedHashMap<>();
        final Deque<String> afterArm = new ArrayDeque<>();
        volatile int sweeps;
        volatile String mirror = "";
        volatile Result arm = new Result(1, "not asked");
        volatile boolean armed;

        /** @return the calls of one verb since the last take, and forgets every call */
        List<String> take(String verb) {
            List<String> taken = this.calls.stream().filter(call -> call.startsWith(verb + " ")).toList();
            this.calls.clear();
            return taken;
        }

        @Override
        public Result run(String script, long timeoutSeconds) {
            if (script.contains(HostStorage.MARK)) {
                this.sweeps++;
                return new Result(0, this.storage());
            }
            if (script.equals(SystemMirror.lines())) {
                if (this.armed && !this.afterArm.isEmpty()) {
                    this.mirror = this.afterArm.size() > 1 ? this.afterArm.poll() : this.afterArm.peek();
                }
                return new Result(0, this.mirror);
            }
            Matcher call = CALL.matcher(script);
            if (!call.find()) {
                return new Result(1, "not on this machine");
            }
            String verb = call.group(1);
            List<String> args = new ArrayList<>();
            for (String arg : call.group(2).trim().split(" ")) {
                if (!arg.isBlank()) {
                    args.add(arg.replace("'", ""));
                }
            }
            this.calls.add((verb + " " + String.join(" ", args)).trim());
            if (verb.equals(PrivilegedHelper.Verb.POOL_ONE.token()) && args.size() >= 3) {
                String read = this.reads.get(args.get(2));
                return read == null ? new Result(77, "hohenheim-helper: refused: not exactly one whole disk has serial "
                    + args.get(2)) : new Result(0, read);
            }
            if (verb.equals(PrivilegedHelper.Verb.SYSTEM_MIRROR.token())) {
                Result said = this.arm;
                if (said.ok()) {
                    this.armed = true;
                }
                return said;
            }
            return new Result(0, "");
        }

        /** @return the sweep's output: md's arrays as /proc/mdstat says them, the mirror's read, the rest empty */
        private String storage() {
            StringBuilder md = new StringBuilder("Personalities : [raid1]\n");
            SystemMirror.Layout layout = SystemMirror.parse(this.mirror);
            if (layout != null) {
                for (SystemMirror.Array array : layout.arrays()) {
                    md.append(array.kernel()).append(" : active raid1 nvme0n1p1[0]\n      100 blocks super 1.2 [2/")
                        .append(array.degraded() > 0 ? "1] [U_]" : "2] [UU]").append('\n');
                }
            }
            // The SMART read's own listing names the machine's drives, so the sweep keeps their rows present.
            StringBuilder smart = new StringBuilder();
            StringBuilder sections = new StringBuilder();
            for (String drive : List.of("nvme0n1=" + HEALTHY, "nvme1n1=" + NEW, "sda=" + SMALL, "sdb=" + BLANK)) {
                String[] parts = drive.split("=");
                smart.append("disk NAME=\"").append(parts[0]).append("\" TYPE=\"disk\" SERIAL=\"").append(parts[1])
                    .append("\" WWN=\"\"\n");
                sections.append("== ").append(parts[0]).append("\nSMART overall-health self-assessment test result:"
                    + " PASSED\n@@exit 0\n");
            }
            StringBuilder out = new StringBuilder();
            for (StorageHealthSource source : StorageHealthSources.REGISTRY) {
                out.append(HostStorage.MARK).append(source.id()).append('\n')
                    .append(source == StorageHealthSources.MD ? md.toString() : source == StorageHealthSources.SMART
                        ? smart.toString() + sections : "").append('\n')
                    .append(HostStorage.STATUS).append(0).append('\n');
            }
            out.append(HostStorage.MARK).append(SystemMirror.PART).append('\n').append(this.mirror).append('\n')
                .append(HostStorage.STATUS).append(0).append('\n');
            return out.append(HostStorage.MARK).append(HostStorage.END).append('\n').toString();
        }
    }
}
