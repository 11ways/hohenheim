package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.DriveTemperature;
import be.elevenways.hohenheim.server.host.HostAlerts;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.HostStorage;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.ServerCooling;
import be.elevenways.hohenheim.server.host.StorageDevice;
import be.elevenways.hohenheim.server.host.StorageHealth;
import be.elevenways.hohenheim.server.host.StorageHealthSources;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.traffic.UsageCounting;
import be.elevenways.hohenheim.server.traffic.UsageTrouble;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.TrafficFixtures;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.test.support.DatasourceProbe;
import org.junit.jupiter.api.Test;

import java.net.URI;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A machine's temperatures and fans (board FO187) walked minute by minute on Gobelijn's own hwmon tree
 * (FACTS-gobelijn-hwmon, 2026-12-16): read as found, its fans given to the drives through server_set, set by the rule
 * through the privileged helper's fan-control arm, a fan that stands still, a helper that refuses, the fans given
 * back, and Lambik, whose fans run themselves.
 *
 * AIDEV-NOTE: the minutes are stamped two days ahead, as in ServerTroubleJourneyTest: the kept levels only move forward.
 * The servers are machines of their own (an ssh target each), so each is driven through its own record.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class ServerCoolingJourneyTest extends HohenheimHttpTestBase {

    /** Gobelijn's hwmon temperatures as the minute's script prints them, the processor's Tccd1 left to each minute. */
    private static final String GOBELIJN_SENSORS = String.join("\n",
        "nvme 57850 82850 84850 Composite", "nvme 48850 82850 84850 Composite", "k10temp 59625 - - Tctl",
        "spd5118 44500 55000 85000 -", "spd5118 43250 55000 85000 -", "amdgpu 45000 - 110000 edge",
        "amdgpu 52000 - 110000 junction", "amdgpu 42000 - 105000 mem", "amdgpu 56000 - - edge",
        "nct6799 0 - - PCH_CHIP_CPU_MAX_TEMP", "nct6799 0 - - PCH_CHIP_TEMP", "nct6799 59625 - - TSI0_TEMP",
        "nct6799 42000 80000 80000 SYSTIN", "nct6799 47000 80000 80000 CPUTIN", "nct6799 25000 127000 0 AUXTIN0",
        "nct6799 59500 80000 - SMBUSMASTER 0", "nct6799 92000 - - AUXTIN5", "");

    /** Lambik, an iMac: its processor's coretemp and the Apple sensors no source claims; no fan chip it may drive. */
    private static final String LAMBIK_SENSORS = String.join("\n", "coretemp 47000 100000 100000 Package id 0",
        "coretemp 45000 100000 100000 Core 0", "applesmc 39000 - - TA0P", "@@hh fan", "applesmc 1 1200 - -", "");

    private static final long GIB = 1024L * 1024 * 1024;

    @Test
    void gobelijnsFansFollowTheDriveClosestToItsLimitAndLambikRunsItsOwn() throws Exception {
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        try {
            TrafficFixtures.countUnder(cleanUp, "cooling-" + tag);
            int gobelijn = machine("cooling-gobelijn-" + tag, cleanUp);
            int lambik = machine("cooling-lambik-" + tag, cleanUp);
            cleanUp.push(() -> UsageCounting.retain(Set.of(), Set.of()));
            Helper helper = new Helper();
            HostShell.SHELLS.install(server -> server != null && Objects.equals(server.get(HostModel.ID), gobelijn)
                ? helper : real.of(server));
            cleanUp.push(() -> HostShell.SHELLS.restoreInstalled(shellsBefore));
            drive(gobelijn, "ZA19CECT", "[{\"kind\":\"filesystem\",\"name\":\"botany\"}]", null);
            drive(gobelijn, "Z8414GCY", "[{\"kind\":\"filesystem\",\"name\":\"argon\"}]", null);
            drive(gobelijn, "ZVT291ZC", "[]", "Bay 2");
            drive(gobelijn, "MS150100TTS000023091", "[{\"kind\":\"system\"}]", null);
            cleanUp.push(() -> Models.get(HostDriveModel.class).find()
                .where(HostDriveModel.SERVER_ID.eq(gobelijn)).all().forEach(Models.get(HostDriveModel.class)::delete));
            AccessContext operator = TenantConduits.operator();
            McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
            McpHttpSession admin = McpCalls.presetSession(mcp, URI.create(baseUrl() + "/zn/mcp/"
                + HohenheimMcpModule.SERVER_NAME), TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            String code = McpCalls.code(HostModel.MODEL_ID, gobelijn, operator);
            Minutes minutes = new Minutes(Now.instant().truncatedTo(ChronoUnit.HOURS).plus(Duration.ofDays(2)));
            String name = "cooling-gobelijn-" + tag;

            // 1. Gobelijn as found on 2026-12-16 at 12:40, the case fans set to full by hand (pwm 255, mode 0): one row
            //    per thing at its hottest, the processor by its Tccd1 against AMD's 95, each drive against its own
            //    limit, AUXTIN5's 92 nowhere; the processor is the server's one temperature. Three fans: connector 2
            //    the mainboard's, 5 and 7 at one speed set outside Hohenheim; 1, 3 and 4 counted, never listed. Nothing
            //    chosen, so the helper is never called.
            drives(gobelijn, Now.instant(), heat("ZA19CECT", 60, 70), heat("Z8414GCY", 48, 55),
                heat("ZVT291ZC", 49, 60), heat("MS150100TTS000023091", 58, 85));
            minutes.read(gobelijn, 0, 62, "nct6799 2 994 125 5\nnct6799 5 1229 255 0\nnct6799 7 1235 255 0\n");
            ServerCooling.Cooling found = ServerCooling.of(server(gobelijn));
            assertThat(found.temperatures().stream().map(temperature -> say(temperature.name()) + " "
                + temperature.celsius() + "/" + temperature.limit()).toList()).as("step 1: what is how hot")
                .containsExactly("Processor 62/95", "Mainboard 42/null", "Graphics card 56/null", "Memory 45/null",
                    "botany 60/70", "argon 48/55", "Bay 2 49/60", "System drive 58/85");
            assertThat(Objects.requireNonNull(HostReadings.usageOf(server(gobelijn))).temperature())
                .as("step 1: the server's temperature is the processor's, not the 92 of AUXTIN5").isEqualTo(62.0);
            assertThat(found.fans().stream().map(fan -> fan.connector().number() + " " + fan.connector().rpm() + " "
                + say(fan.coolsWords())).toList()).as("step 1: three fans and who decides")
                .containsExactly("2 994 The mainboard decides", "5 1229 One speed, set outside Hohenheim",
                    "7 1235 One speed, set outside Hohenheim");
            assertThat(say(Objects.requireNonNull(found.emptyWords()))).as("step 1: the empty connectors in one line")
                .matches("3 connectors have no fan: nothing ever turned on 1, 3,? and 4\\.");
            assertThat(say(found.summary())).as("step 1: the quiet line")
                .isEqualTo("Nothing is close to its limit, all 3 fans turn");
            assertThat(read(gobelijn, operator)).as("step 1: the read says it all, AUXTIN5 not at all")
                .contains("temperatures: Nothing is close to its limit, all 3 fans turn. Processor 62 of 95 degrees")
                .contains("fans: connector 2 at 994 rpm, The mainboard decides (2=mainboard)")
                .contains("A fan that cools the drives or the processor turns at full whenever Hohenheim does not know a"
                    + " temperature, is not running, or " + name + " is starting.")
                .doesNotContain("92");
            assertThat(helper.calls).as("step 1: ships off: nothing written").isEmpty();

            // 2. botany at 66 of 70: the drive warning says no fan follows the drives instead of its advice.
            drives(gobelijn, Now.instant(), heat("ZA19CECT", 66, 70), heat("Z8414GCY", 48, 55),
                heat("ZVT291ZC", 49, 60), heat("MS150100TTS000023091", 58, 85));
            minutes.read(gobelijn, 1, 62, "nct6799 2 994 125 5\nnct6799 5 648 90 5\nnct6799 7 631 88 5\n");
            assertThat(lines(UsageTrouble.Rule.DRIVE_HEAT, gobelijn)).as("step 2: the warning's sentence")
                .singleElement().asString().contains("ZA19CECT at 66 degrees, close to its own limit of 70")
                .endsWith("No fan follows the drives: the mainboard decides all 3, and it does not know how hot the"
                    + " drives are. Let a fan cool the drives: on the server's page, open a fan's row and choose The"
                    + " drives.");

            // 3. server_set gives 5 and 7 to the drives; a connector where nothing turned and a choice that is none
            //    are refused. They follow argon, 7 under its 55 and so the closest: 92%, pwm 235, every minute.
            assertThat(admin.call("server_set", Map.of("code", code, "fans", "3=drives")).text())
                .as("step 3: no fan on 3").contains("Nothing ever turned on connector 3");
            assertThat(admin.call("server_set", Map.of("code", code, "fans", "5=cupboard")).text())
                .as("step 3: no such choice").contains("'5=cupboard' names no fan and what it cools");
            McpHttpSession.Answer chosen = admin.call("server_set", Map.of("code", code, "fans", "5=drives, 7=drives"));
            assertThat(chosen.error()).as("step 3: chosen: " + chosen.text()).isFalse();
            drives(gobelijn, Now.instant(), heat("ZA19CECT", 60, 70), heat("Z8414GCY", 48, 55),
                heat("ZVT291ZC", 49, 60), heat("MS150100TTS000023091", 58, 85));
            minutes.read(gobelijn, 2, 62, "nct6799 2 994 125 5\nnct6799 5 648 90 5\nnct6799 7 631 88 5\n");
            assertThat(helper.take()).as("step 3: set by the rule").containsExactly("set nct6799 5:235 7:235");
            minutes.read(gobelijn, 3, 62, "nct6799 2 994 125 5\nnct6799 5 1180 235 1\nnct6799 7 1164 235 1\n");
            assertThat(helper.take()).as("step 3: again the next minute: Hohenheim's last word")
                .containsExactly("set nct6799 5:235 7:235");
            assertThat(read(gobelijn, operator)).as("step 3: what each cools and whom they follow")
                .contains("connector 5 at 1,180 rpm, The drives (5=drives)")
                .contains("The fans that cool the drives follow argon now: at 48 degrees it is the closest to its own"
                    + " limit, 55.");
            assertThat(say(ServerCooling.of(server(gobelijn)).sentence(ServerCooling.PROCESSOR)))
                .as("step 3: the processor's sentence names its limit")
                .isEqualTo("It will turn slowly while the processor is well under its own limit of 95 degrees, and at"
                    + " full from 5 degrees under it.");

            // 4. argon at 50 of 55, within 5: full. At 40, 15 under: 60%, pwm 153.
            drives(gobelijn, Now.instant(), heat("ZA19CECT", 60, 70), heat("Z8414GCY", 50, 55),
                heat("ZVT291ZC", 49, 60), heat("MS150100TTS000023091", 58, 85));
            minutes.read(gobelijn, 4, 62, "nct6799 2 994 125 5\nnct6799 5 1180 235 1\nnct6799 7 1164 235 1\n");
            assertThat(helper.take()).as("step 4: full at 5 under").containsExactly("set nct6799 5:255 7:255");
            drives(gobelijn, Now.instant(), heat("ZA19CECT", 45, 70), heat("Z8414GCY", 40, 55),
                heat("ZVT291ZC", 40, 60), heat("MS150100TTS000023091", 58, 85));
            minutes.read(gobelijn, 5, 62, "nct6799 2 994 125 5\nnct6799 5 1240 255 1\nnct6799 7 1221 255 1\n");
            assertThat(helper.take()).as("step 4: 15 under").containsExactly("set nct6799 5:153 7:153");

            // 5. The safety floor: the processor at 91 of 95 sends the drives' fans to full, whatever they cool.
            minutes.read(gobelijn, 6, 91, "nct6799 2 1400 200 5\nnct6799 5 900 153 1\nnct6799 7 880 153 1\n");
            assertThat(helper.take()).as("step 5: full for the processor").containsExactly("set nct6799 5:255 7:255");

            // 6. The drives last read two hours ago: their temperature is not known, so full.
            drives(gobelijn, Now.instant().minus(Duration.ofHours(2)), heat("ZA19CECT", 45, 70),
                heat("Z8414GCY", 40, 55), heat("ZVT291ZC", 40, 60), heat("MS150100TTS000023091", 58, 85));
            minutes.read(gobelijn, 7, 62, "nct6799 2 994 125 5\nnct6799 5 900 153 1\nnct6799 7 880 153 1\n");
            assertThat(helper.take()).as("step 6: not known is full").containsExactly("set nct6799 5:255 7:255");
            drives(gobelijn, Now.instant(), heat("ZA19CECT", 45, 70), heat("Z8414GCY", 40, 55),
                heat("ZVT291ZC", 40, 60), heat("MS150100TTS000023091", 58, 85));

            // 7. The fan on 7 stands still: an error with its connector, speed and since when, one latch entered;
            //    turning again clears it.
            minutes.read(gobelijn, 8, 62, "nct6799 2 994 125 5\nnct6799 5 900 153 1\nnct6799 7 0 153 1\n");
            assertThat(lines(UsageTrouble.Rule.FAN_STILL, gobelijn)).as("step 7: one error line").singleElement()
                .asString().startsWith("error A fan of " + name + " stands still | The fan on connector 7 turned at"
                    + " 880 rpm until ").endsWith("and has not turned since. It cools the drives. Check that it is"
                    + " plugged in and that nothing blocks it. A fan that does not start again is worn out.");
            assertThat(HostAlerts.of(server(gobelijn)).judged("fan_still")).as("step 7: its latch").isEqualTo("error");
            assertThat(say(ServerCooling.of(server(gobelijn)).summary())).as("step 7: the quiet line says it")
                .isEqualTo("Nothing is close to its limit, 1 fan stands still");
            helper.take();
            minutes.read(gobelijn, 9, 62, "nct6799 2 994 125 5\nnct6799 5 900 153 1\nnct6799 7 880 153 1\n");
            assertThat(lines(UsageTrouble.Rule.FAN_STILL, gobelijn)).as("step 7: cleared").isEmpty();
            assertThat(HostAlerts.of(server(gobelijn)).judged("fan_still")).as("step 7: latch left").isEqualTo("clear");

            // 8. The helper refuses: a warning naming the connectors, the speeds read and its words; the fans read at
            //    full (the machine's unit took them). Set again, it leaves.
            helper.take();
            helper.refusal = "connector 5 of nct6799 did not take the speed 153";
            minutes.read(gobelijn, 10, 62, "nct6799 2 994 125 5\nnct6799 5 1240 255 1\nnct6799 7 1221 255 1\n");
            assertThat(lines(UsageTrouble.Rule.FANS_UNSET, gobelijn)).as("step 8: one warning").singleElement()
                .asString().startsWith("warning Hohenheim cannot set the speed of the fans of " + name
                    + " | The fans on connectors 5 and 7 cool the drives, but since ")
                .endsWith("Hohenheim cannot set their speed. They turn at full meanwhile, which is safe: 1,240 and"
                    + " 1,221 rpm. The reason: the privileged helper said: connector 5 of nct6799 did not take the"
                    + " speed 153. Hohenheim keeps trying.");
            helper.refusal = null;
            minutes.read(gobelijn, 11, 62, "nct6799 2 994 125 5\nnct6799 5 900 153 1\nnct6799 7 880 153 1\n");
            assertThat(lines(UsageTrouble.Rule.FANS_UNSET, gobelijn)).as("step 8: set again, gone").isEmpty();

            // 9. Both given back to the mainboard: released in the mode found, never set again.
            helper.take();
            assertThat(admin.call("server_set", Map.of("code", code, "fans", "5=mainboard,7=mainboard")).error())
                .as("step 9: given back").isFalse();
            minutes.read(gobelijn, 12, 62, "nct6799 2 994 125 5\nnct6799 5 900 153 1\nnct6799 7 880 153 1\n");
            assertThat(helper.take()).as("step 9: released").containsExactly("release nct6799 5 7");
            minutes.read(gobelijn, 13, 62, "nct6799 2 994 125 5\nnct6799 5 640 90 5\nnct6799 7 631 88 5\n");
            assertThat(helper.take()).as("step 9: nothing written after").isEmpty();

            // 10. Lambik runs its fans itself: temperatures only, its processor against coretemp's 100, and one line;
            //     a choice for its fans is refused.
            minutes.readLambik(lambik, 0);
            ServerCooling.Cooling own = ServerCooling.of(server(lambik));
            assertThat(own.drivable()).as("step 10: no fan chip it may drive").isFalse();
            assertThat(own.temperatures().stream().map(temperature -> say(temperature.name()) + " "
                + temperature.celsius() + "/" + temperature.limit()).toList()).as("step 10: its temperatures")
                .containsExactly("Processor 47/100");
            assertThat(read(lambik, operator)).as("step 10: its one line")
                .contains("cooling-lambik-" + tag + " runs its fans itself: they cannot be set from here.");
            assertThat(admin.call("server_set", Map.of("code", McpCalls.code(HostModel.MODEL_ID, lambik, operator),
                "fans", "1=drives")).text()).as("step 10: refused")
                .contains("has no fan Hohenheim may set: its fans run themselves");

            // 11. A read of both machines costs what a read of one does: the drives' names are read once. The model
            //     caches' freshness checks are not row reads and are left out of the count.
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
            Runnable one = () -> ServerCooling.readLines(List.of(String.valueOf(gobelijn)), operator);
            Runnable both = () -> ServerCooling.readLines(List.of(String.valueOf(gobelijn), String.valueOf(lambik)),
                operator);
            one.run();
            both.run();
            rowReads(probe.statementsOf(one)).requireFlat(rowReads(probe.statementsOf(both)),
                "step 11: the read, flat as servers grow");
        } finally {
            while (!cleanUp.isEmpty()) {
                cleanUp.pop().run();
            }
        }
    }

    /** @return a new admitted server that is a machine of its own: its own ssh target */
    private static int machine(String name, Deque<Runnable> cleanUp) {
        int id = HostFixtures.admittedDockerHost(name, 16_384);
        cleanUp.push(() -> HostFixtures.remove(id));
        Models.get(HostModel.class).find().where(HostModel.ID.eq(id))
            .assign(HostModel.SSH_TARGET, "root@" + name + ".test").bypassBehaviours().updateAll();
        return id;
    }

    private static Row server(int id) {
        return Objects.requireNonNull(Models.get(HostModel.class).findById(id));
    }

    /** Adds a drive the inventory read, by serial, with what it holds and its enclosure slot. */
    private static void drive(int serverId, String identity, String holds, String slot) {
        Row drive = Models.get(HostDriveModel.class).createEmptyRow();
        drive.set(HostDriveModel.SERVER_ID, serverId);
        drive.set(HostDriveModel.IDENTITY, identity);
        drive.set(HostDriveModel.HOLDS, holds);
        drive.set(HostDriveModel.BAY_SLOT, slot);
        Models.get(HostDriveModel.class).save(drive);
    }

    /** Records the server's storage reading as SMART read it at {@code at}. */
    private static void drives(int serverId, Instant at, StorageDevice... devices) {
        Row row = server(serverId);
        HostStorage.record(row, List.of(devices), at);
        Models.get(HostModel.class).save(row);
    }

    private static StorageDevice heat(String serial, int celsius, int limit) {
        return StorageDevice.judged(StorageHealthSources.SMART.id(), serial, StorageHealth.HEALTHY, null, null)
            .withTemperature(new DriveTemperature(celsius, limit, true, false));
    }

    private static String say(Microcopy words) {
        return words.resolve(LocaleChain.ofTags("en"), Zenit.getMessageResolver());
    }

    /** @return the server's read lines of its temperatures and fans, as one text */
    private static String read(int serverId, AccessContext operator) {
        List<String> said = new ArrayList<>();
        for (RecordReadLines.Line line : ServerCooling.readLines(List.of(String.valueOf(serverId)), operator)
                .getOrDefault(String.valueOf(serverId), List.of())) {
            said.add(line.name() + ": " + line.value());
        }
        return String.join("\n", said);
    }

    /** @return the statements that read rows: a model cache's freshness check is none */
    private static DatasourceProbe.Statements rowReads(DatasourceProbe.Statements all) {
        return new DatasourceProbe.Statements(
            all.prepared().stream().filter(sql -> !sql.contains("\"zenit_model_generations\"")).toList(),
            all.executed().stream().filter(sql -> !sql.contains("\"zenit_model_generations\"")).toList());
    }

    /** @return the attention lines of one rule about the server: "severity title | detail" */
    private static List<String> lines(UsageTrouble.Rule rule, int serverId) {
        List<AttentionItem> items = new ArrayList<>();
        HostAttention.usageTrouble(items, rule);
        String target = "/" + serverId + "/open";
        return items.stream().filter(item -> item.target() != null && item.target().toUrl().endsWith(target))
            .map(item -> item.severity().key() + " " + say(item.title()) + " | "
                + say(Objects.requireNonNull(item.detail()))).toList();
    }

    /** The machines' minute readings, each its processor counters running on. */
    private static final class Minutes {

        private final Instant base;
        private long busy = 1_000;
        private long idle = 8_000;

        Minutes(Instant base) {
            this.base = base;
        }

        /** Reads Gobelijn's minute {@code k}: its sensors with its processor at {@code processor}, then its fans. */
        void read(int serverId, int k, int processor, String fans) {
            this.settle(serverId, k, GOBELIJN_SENSORS + "k10temp " + processor * 1000 + " - - Tccd1\n"
                + "@@hh fan\namdgpu 1 0 83 2\nnct6799 1 0 185 5\nnct6799 3 0 0 5\nnct6799 4 0 255 0\n" + fans);
        }

        void readLambik(int serverId, int k) {
            this.settle(serverId, k, LAMBIK_SENSORS);
        }

        private void settle(int serverId, int k, String sensors) {
            this.busy += 100;
            this.idle += 900;
            HostReadings.Reading reading = Objects.requireNonNull(HostReadings.parse(HostFixtures.minuteOutput(
                this.busy, 0, this.idle, 0, 8_192_000, 1_024_000, 1_000_000_000L, 0, 0, "86400.55", sensors,
                100 * GIB + " " + 40 * GIB + " /\n")));
            UsageTrouble.settle(serverId, reading, this.base.plus(Duration.ofMinutes(k)).plusSeconds(10));
        }
    }

    /** Gobelijn's privileged helper as its fan-control arm answers: each call kept, a refusal when one is set. */
    private static final class Helper implements HostShell {

        private static final Pattern CALL = Pattern.compile(Pattern.quote(PrivilegedHelper.PATH)
            + "' fan-control((?: '[^']*')*)");

        final List<String> calls = new CopyOnWriteArrayList<>();
        volatile String refusal;

        /** @return the calls since the last take, and forgets them */
        List<String> take() {
            List<String> taken = List.copyOf(this.calls);
            this.calls.clear();
            return taken;
        }

        @Override
        public Result run(String script, long timeoutSeconds) {
            Matcher call = CALL.matcher(script);
            if (!call.find()) {
                return new Result(1, "not on this machine");
            }
            this.calls.add(call.group(1).replace("'", "").trim());
            return this.refusal == null ? new Result(0, "")
                : new Result(77, "hohenheim-helper: refused: " + this.refusal);
        }
    }
}
