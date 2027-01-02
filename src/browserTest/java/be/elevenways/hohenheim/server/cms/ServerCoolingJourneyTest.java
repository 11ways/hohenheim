package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.instance.DeviceType;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostAlerts;
import be.elevenways.hohenheim.server.host.HostDevices;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.ServerCooling;
import be.elevenways.hohenheim.server.host.ThermalSources;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.traffic.UsageCounting;
import be.elevenways.hohenheim.server.traffic.UsageTrouble;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.TrafficFixtures;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.test.support.DatasourceProbe;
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

import static org.assertj.core.api.Assertions.assertThat;
import static be.elevenways.hohenheim.server.cms.CoolingWorld.drives;
import static be.elevenways.hohenheim.server.cms.CoolingWorld.gobelijnHeat;
import static be.elevenways.hohenheim.server.cms.CoolingWorld.machine;
import static be.elevenways.hohenheim.server.cms.CoolingWorld.say;
import static be.elevenways.hohenheim.server.cms.CoolingWorld.server;

/**
 * A machine's temperatures and fans (board FO187) walked minute by minute on Gobelijn's own hwmon tree (CoolingWorld):
 * read as found, its fans given to the drives through server_set, set by the rule through the privileged helper's
 * fan-control arm, a fan that stands still, a helper that refuses, the fans given back, a helper too old to drive them,
 * Lambik, whose fans run themselves, and Gobelijn's two graphics cards: the RX 6700 XT over its limit for one sample,
 * then near it for minutes (the evidence of 2026-12-17 10:01 to 10:04), then asleep, and the processor's own graphics,
 * which states no limit.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class ServerCoolingJourneyTest extends HohenheimHttpTestBase {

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
            CoolingWorld.Helper helper = new CoolingWorld.Helper();
            HostShell.SHELLS.install(server -> server != null && Objects.equals(server.get(HostModel.ID), gobelijn)
                ? helper : real.of(server));
            cleanUp.push(() -> HostShell.SHELLS.restoreInstalled(shellsBefore));
            CoolingWorld.gobelijnDrives(gobelijn, cleanUp);
            AccessContext operator = TenantConduits.operator();
            McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
            McpHttpSession admin = McpCalls.presetSession(mcp, URI.create(baseUrl() + "/zn/mcp/"
                + HohenheimMcpModule.SERVER_NAME), TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            String code = McpCalls.code(HostModel.MODEL_ID, gobelijn, operator);
            CoolingWorld.Minutes minutes = new CoolingWorld.Minutes(Now.instant().truncatedTo(ChronoUnit.HOURS)
                .plus(Duration.ofDays(2)));
            String name = "cooling-gobelijn-" + tag;

            // 1. Gobelijn as found on 2026-12-16 at 12:40, the case fans set to full by hand (pwm 255, mode 0): one row
            //    per thing at its reading closest to its own limit, the processor by its Tccd1 against AMD's 95, each
            //    drive against its own limit, AUXTIN5's 92 nowhere; the processor is the server's one temperature. Its
            //    two graphics cards are two rows by the names its devices read gives them: the RX 6700 XT at its
            //    junction, 58 under its 110 (its edge 45 and memory 42 of 105 are farther), and the processor's own
            //    graphics, told by the processor's functions in its slot, which states no limit, at its reading alone.
            //    Three fans: connector 2 the mainboard's, 5 and 7 at one speed set outside Hohenheim; 1, 3 and 4
            //    counted, never listed. Nothing chosen, so the helper is never called.
            drives(gobelijn, Now.instant(), gobelijnHeat(60, 48, 49));
            minutes.read(gobelijn, 0, 62, "nct6799 2 994 125 5\nnct6799 5 1229 255 0\nnct6799 7 1235 255 0\n");
            ServerCooling.Cooling found = ServerCooling.of(server(gobelijn));
            assertThat(found.temperatures().stream().map(temperature -> say(temperature.name()) + " "
                + temperature.celsius() + "/" + temperature.limit()).toList()).as("step 1: what is how hot")
                .containsExactly("Processor 62/95", "Mainboard 42/null", CoolingWorld.RX_6700_XT + " 52/110",
                    "Processor graphics 56/null", "Memory 45/null", "botany 60/70", "argon 48/55", "Bay 2 49/60",
                    "System drive 58/85");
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
                .contains("A fan that cools the drives or the processor never turns slower than the processor or a"
                    + " graphics card asks, by the highest temperature each read since the last minute, and turns at"
                    + " full whenever Hohenheim does not know a temperature, is not running, or " + name
                    + " is starting.")
                .doesNotContain("92");
            assertThat(helper.calls).as("step 1: ships off: nothing written").isEmpty();

            // 1b. An Intel graphics function on the processor's own bus is called the processor's graphics; the same
            //     name in a slot is its marketing name; a card whose name has no brackets keeps it. AMD's processor
            //     graphics is told by the processor's own functions in its slot (Raphael's Secure Processor and USB, as
            //     Linux's ids name them); a Radeon card's slot holds only its own, and a read that kept only the
            //     graphics function keeps "Raphael".
            HostDevices.Listed intel = new HostDevices.Listed("pci:0000:00:02.0", DeviceType.GPU,
                "CoffeeLake-S GT2 [UHD Graphics 630]", "00:02.0", "graphics", List.of("0000:00:02.0"), null, null,
                List.of(), null, List.of("8086:3e92"), true);
            HostDevices.Listed slotted = new HostDevices.Listed("pci:0000:03:00.0", DeviceType.GPU,
                "DG2 [Arc A380]", "03:00.0", "graphics", List.of("0000:03:00.0"), null, null, List.of(), null,
                List.of("8086:56a5"), true);
            HostDevices.Listed plain = new HostDevices.Listed("pci:0000:12:00.0", DeviceType.GPU, "Raphael", "12:00.0",
                "graphics", List.of("0000:12:00.0"), null, null, List.of(), null, List.of("1002:164e"), true);
            HostDevices.Listed raphael = new HostDevices.Listed("pci:0000:12:00.0", DeviceType.GPU, "Raphael",
                "12:00.0", "graphics", List.of("0000:12:00.0", "0000:12:00.1", "0000:12:00.2", "0000:12:00.3"), null,
                null, List.of(), null, List.of("1002:164e", "1002:1640", "1022:1649", "1022:15b6"), true);
            HostDevices.Listed navi = new HostDevices.Listed("pci:0000:03:00.0", DeviceType.GPU,
                "Navi 22 [Radeon RX 6700/6700 XT/6750 XT / 6800M/6850M XT]", "03:00.0", "graphics",
                List.of("0000:03:00.0", "0000:03:00.1"), null, null, List.of(), null,
                List.of("1002:73df", "1002:ab28"), true);
            assertThat(List.of(say(intel.shortWords()), say(slotted.shortWords()), say(plain.shortWords()),
                    say(intel.modelWords()), say(raphael.shortWords()), say(navi.shortWords())))
                .as("step 1b: the processor's own, a slot's by its marketing name, one without, the detail whole,"
                    + " AMD's processor graphics by its slot, a Radeon card by its marketing name")
                .containsExactly("Processor graphics", "Arc A380", "Raphael", "CoffeeLake-S GT2 [UHD Graphics 630]",
                    "Processor graphics", "Radeon RX 6700/6700 XT");

            // 2. botany at 66 of 70: the drive warning names it as the temperatures do, never by its serial, and says
            //    no fan follows the drives instead of its advice.
            drives(gobelijn, Now.instant(), gobelijnHeat(66, 48, 49));
            minutes.read(gobelijn, 1, 62, "nct6799 2 994 125 5\nnct6799 5 648 90 5\nnct6799 7 631 88 5\n");
            assertThat(lines(UsageTrouble.Rule.DRIVE_HEAT, gobelijn)).as("step 2: the warning's sentence")
                .singleElement().asString().contains("botany at 66 degrees, close to its own limit of 70")
                .doesNotContain("ZA19CECT")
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
            drives(gobelijn, Now.instant(), gobelijnHeat(60, 48, 49));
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
                .isEqualTo("It will turn slowly while the processor is well under its own limit of 95 degrees, faster"
                    + " as it comes closer, and at full from 5 degrees under it, by the highest temperature it read"
                    + " since the last minute.");

            // 4. argon at 50 of 55, within 5: full. At 40, 15 under: 60%, pwm 153.
            drives(gobelijn, Now.instant(), gobelijnHeat(60, 50, 49));
            minutes.read(gobelijn, 4, 62, "nct6799 2 994 125 5\nnct6799 5 1180 235 1\nnct6799 7 1164 235 1\n");
            assertThat(helper.take()).as("step 4: full at 5 under").containsExactly("set nct6799 5:255 7:255");
            drives(gobelijn, Now.instant(), gobelijnHeat(45, 40, 40));
            minutes.read(gobelijn, 5, 62, "nct6799 2 994 125 5\nnct6799 5 1240 255 1\nnct6799 7 1221 255 1\n");
            assertThat(helper.take()).as("step 4: 15 under").containsExactly("set nct6799 5:153 7:153");

            // 5. The safety floor: the processor at 91 of 95 sends the drives' fans to full, whatever they cool.
            minutes.read(gobelijn, 6, 91, "nct6799 2 1400 200 5\nnct6799 5 900 153 1\nnct6799 7 880 153 1\n");
            assertThat(helper.take()).as("step 5: full for the processor").containsExactly("set nct6799 5:255 7:255");

            // 5a. (LE4) The processor's part is the same line, not a step: at 85 of 95, 10 under, the drives' fans
            //     (60% for argon, 15 under its 55) turn at the processor's 80%, pwm 204; at 73, 22 under, the drives
            //     ask more again: 60%, pwm 153.
            minutes.read(gobelijn, 7, 85, "nct6799 2 1400 200 5\nnct6799 5 1240 255 1\nnct6799 7 1221 255 1\n");
            assertThat(helper.take()).as("step 5a: the processor's line").containsExactly("set nct6799 5:204 7:204");
            minutes.read(gobelijn, 8, 73, "nct6799 2 1200 180 5\nnct6799 5 1100 204 1\nnct6799 7 1090 204 1\n");
            assertThat(helper.take()).as("step 5a: the drives' again").containsExactly("set nct6799 5:153 7:153");

            // 5b. A processor that swings in seconds is followed at its peak since the last setting, never at the
            //     minute's one instant: read at 73 after peaking at 93 within the minute, the fans stay full, and at
            //     74 after 88 they turn at 92%, pwm 235, where the instant alone would have dropped them to 60%. The
            //     temperatures still say the processor as it is now.
            minutes.read(gobelijn, 9, 73, 93, "nct6799 2 1400 200 5\nnct6799 5 900 153 1\nnct6799 7 880 153 1\n");
            assertThat(helper.take()).as("step 5b: full by the peak").containsExactly("set nct6799 5:255 7:255");
            assertThat(read(gobelijn, operator)).as("step 5b: the temperature now, not the peak")
                .contains("Processor 73 of 95 degrees");
            minutes.read(gobelijn, 10, 74, 88, "nct6799 2 1400 200 5\nnct6799 5 1240 255 1\nnct6799 7 1221 255 1\n");
            assertThat(helper.take()).as("step 5b: the line at the peak").containsExactly("set nct6799 5:235 7:235");

            // 6. The drives last read two hours ago: their temperature is not known, so full.
            drives(gobelijn, Now.instant().minus(Duration.ofHours(2)), gobelijnHeat(45, 40, 40));
            minutes.read(gobelijn, 11, 62, "nct6799 2 994 125 5\nnct6799 5 900 153 1\nnct6799 7 880 153 1\n");
            assertThat(helper.take()).as("step 6: not known is full").containsExactly("set nct6799 5:255 7:255");
            drives(gobelijn, Now.instant(), gobelijnHeat(45, 40, 40));

            // 7. The fan on 7 stands still: an error with its connector, speed and since when, one latch entered;
            //    turning again clears it.
            minutes.read(gobelijn, 12, 62, "nct6799 2 994 125 5\nnct6799 5 900 153 1\nnct6799 7 0 153 1\n");
            assertThat(lines(UsageTrouble.Rule.FAN_STILL, gobelijn)).as("step 7: one error line").singleElement()
                .asString().startsWith("error A fan of " + name + " stands still | The fan on connector 7 turned at"
                    + " 880 rpm until ").endsWith("and has not turned since. It cools the drives. Check that it is"
                    + " plugged in and that nothing blocks it. A fan that does not start again is worn out.");
            assertThat(HostAlerts.of(server(gobelijn)).judged("fan_still")).as("step 7: its latch").isEqualTo("error");
            assertThat(say(ServerCooling.of(server(gobelijn)).summary())).as("step 7: the quiet line says it")
                .isEqualTo("Nothing is close to its limit, 1 fan stands still");
            helper.take();
            minutes.read(gobelijn, 13, 62, "nct6799 2 994 125 5\nnct6799 5 900 153 1\nnct6799 7 880 153 1\n");
            assertThat(lines(UsageTrouble.Rule.FAN_STILL, gobelijn)).as("step 7: cleared").isEmpty();
            assertThat(HostAlerts.of(server(gobelijn)).judged("fan_still")).as("step 7: latch left").isEqualTo("clear");

            // 8. The helper refuses: a warning naming the connectors, the speeds read and its words; the fans read at
            //    full (the machine's unit took them). Set again, it leaves.
            helper.take();
            helper.refusal = "connector 5 of nct6799 did not take the speed 153";
            minutes.read(gobelijn, 14, 62, "nct6799 2 994 125 5\nnct6799 5 1240 255 1\nnct6799 7 1221 255 1\n");
            assertThat(lines(UsageTrouble.Rule.FANS_UNSET, gobelijn)).as("step 8: one warning").singleElement()
                .asString().startsWith("warning Hohenheim cannot set the speed of the fans of " + name
                    + " | The fans on connectors 5 and 7 cool the drives, but since ")
                .containsPattern("but since \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2} Hohenheim cannot set")
                .endsWith("Hohenheim cannot set their speed. They turn at full meanwhile, which is safe: 1,240 and"
                    + " 1,221 rpm. The reason: the privileged helper said: connector 5 of nct6799 did not take the"
                    + " speed 153. Hohenheim keeps trying.");
            helper.refusal = null;
            minutes.read(gobelijn, 15, 62, "nct6799 2 994 125 5\nnct6799 5 900 153 1\nnct6799 7 880 153 1\n");
            assertThat(lines(UsageTrouble.Rule.FANS_UNSET, gobelijn)).as("step 8: set again, gone").isEmpty();

            // 9. Both given back to the mainboard: released in the mode found, never set again.
            helper.take();
            assertThat(admin.call("server_set", Map.of("code", code, "fans", "5=mainboard,7=mainboard")).error())
                .as("step 9: given back").isFalse();
            minutes.read(gobelijn, 16, 62, "nct6799 2 994 125 5\nnct6799 5 900 153 1\nnct6799 7 880 153 1\n");
            assertThat(helper.take()).as("step 9: released").containsExactly("release nct6799 5 7");
            minutes.read(gobelijn, 17, 62, "nct6799 2 994 125 5\nnct6799 5 640 90 5\nnct6799 7 631 88 5\n");
            assertThat(helper.take()).as("step 9: nothing written after").isEmpty();

            // 9a. A helper too old for fan-control: the view says why the drives or the processor cannot be given a
            //     fan, in the words server_set refuses them with; the mainboard may still have them. Level again, none.
            CoolingWorld.helperVersion(gobelijn, 1);
            String refused = say(Objects.requireNonNull(ServerCooling.of(server(gobelijn)).drivingRefused()));
            assertThat(refused).as("step 9a: the view's refusal").contains("version 1");
            assertThat(admin.call("server_set", Map.of("code", code, "fans", "5=drives")).text())
                .as("step 9a: the operation's own words").contains(refused);
            assertThat(admin.call("server_set", Map.of("code", code, "fans", "5=mainboard")).error())
                .as("step 9a: the mainboard's is no refusal").isFalse();
            CoolingWorld.helperVersion(gobelijn, PrivilegedHelper.VERSION);
            assertThat(ServerCooling.of(server(gobelijn)).drivingRefused()).as("step 9a: level, none").isNull();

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

            // 12. The fans given to the drives again, the RX 6700 XT cool: argon, 15 under its 55, asks the most:
            //     60%, pwm 153; the card's 52 of 110 asks nothing more.
            helper.take();
            assertThat(admin.call("server_set", Map.of("code", code, "fans", "5=drives,7=drives")).error())
                .as("step 12: given to the drives").isFalse();
            minutes.read(gobelijn, 18, 62, "nct6799 2 994 125 5\nnct6799 5 640 90 5\nnct6799 7 631 88 5\n");
            assertThat(helper.take()).as("step 12: argon's line").containsExactly("set nct6799 5:153 7:153");
            assertThat(read(gobelijn, operator)).as("step 12: both cards, each by its name")
                .contains(CoolingWorld.RX_6700_XT + " 52 of 110 degrees").contains("Processor graphics 56 degrees")
                .contains("follow argon now: at 40 degrees");

            // 13. Its junction at 112 for one minute's sample: over its own limit, so every fan the drives have turns
            //     at full and the fans' sentence says they follow the card; but one sample is no alert and no mark.
            minutes.junction = 112;
            minutes.read(gobelijn, 19, 62, "nct6799 2 994 125 5\nnct6799 5 900 153 1\nnct6799 7 880 153 1\n");
            assertThat(helper.take()).as("step 13: full for the card").containsExactly("set nct6799 5:255 7:255");
            assertThat(lines(UsageTrouble.Rule.DRIVE_HEAT, gobelijn)).as("step 13: one sample, no warning").isEmpty();
            assertThat(read(gobelijn, operator)).as("step 13: the reading now, no mark; whom the fans follow")
                .contains("Nothing is close to its limit").contains(CoolingWorld.RX_6700_XT + " 112 of 110 degrees,")
                .contains("The fans that cool the drives follow " + CoolingWorld.RX_6700_XT + " now: at 112 degrees it"
                    + " is closer to its own limit, 110, than any drive.");

            // 14. Back at 70 the next minute: 40 under, the card asks nothing more; argon's 60% again.
            minutes.junction = 70;
            minutes.read(gobelijn, 20, 62, "nct6799 2 994 125 5\nnct6799 5 1240 255 1\nnct6799 7 1221 255 1\n");
            assertThat(helper.take()).as("step 14: argon's line again").containsExactly("set nct6799 5:153 7:153");
            assertThat(lines(UsageTrouble.Rule.DRIVE_HEAT, gobelijn)).as("step 14: still none").isEmpty();

            // 15. At 108 for minutes: full at once by the fans; the first minute held at 70 says nothing, the second
            //     holds 108 across the minute and warns as a drive's heat does, naming the card as the temperatures do.
            minutes.junction = 108;
            minutes.read(gobelijn, 21, 62, "nct6799 2 994 125 5\nnct6799 5 900 153 1\nnct6799 7 880 153 1\n");
            assertThat(helper.take()).as("step 15: full, 2 under").containsExactly("set nct6799 5:255 7:255");
            assertThat(lines(UsageTrouble.Rule.DRIVE_HEAT, gobelijn)).as("step 15: not held a minute yet").isEmpty();
            minutes.read(gobelijn, 22, 62, "nct6799 2 994 125 5\nnct6799 5 1240 255 1\nnct6799 7 1221 255 1\n");
            assertThat(helper.take()).as("step 15: still full").containsExactly("set nct6799 5:255 7:255");
            assertThat(lines(UsageTrouble.Rule.DRIVE_HEAT, gobelijn)).as("step 15: the warning").singleElement()
                .asString().isEqualTo("warning A graphics card of " + name + " is close to its temperature limit | "
                    + CoolingWorld.RX_6700_XT + " at 108 degrees, close to its own limit of 110. A few degrees more"
                    + " take the card over its limit, where it slows itself down; a few more after that make it switch"
                    + " itself off. Give the card air: check that the case fans turn and that nothing blocks the"
                    + " airflow around it.");
            assertThat(HostAlerts.of(server(gobelijn)).judged("drive_heat")).as("step 15: its latch")
                .isEqualTo("warning");
            assertThat(say(ServerCooling.of(server(gobelijn)).summary())).as("step 15: the quiet line counts it")
                .isEqualTo("1 thing is close to its limit, all 3 fans turn");

            // 16. Cooled to 60: 50 under, more than 10 under its warning line: the warning leaves, its latch clears.
            minutes.junction = 60;
            minutes.read(gobelijn, 23, 62, "nct6799 2 994 125 5\nnct6799 5 1240 255 1\nnct6799 7 1221 255 1\n");
            assertThat(lines(UsageTrouble.Rule.DRIVE_HEAT, gobelijn)).as("step 16: cooled").isEmpty();
            assertThat(HostAlerts.of(server(gobelijn)).judged("drive_heat")).as("step 16: latch left")
                .isEqualTo("clear");

            // 17. Near its limit for minutes once more, then it falls asleep: nothing of it is read, so its row has no
            //     degrees and not the last it read; it makes no heat, so the warning is over and the fans follow argon
            //     again. The other card keeps its own name while this one sleeps.
            minutes.junction = 108;
            minutes.read(gobelijn, 24, 62, "nct6799 2 994 125 5\nnct6799 5 900 153 1\nnct6799 7 880 153 1\n");
            minutes.read(gobelijn, 25, 62, "nct6799 2 994 125 5\nnct6799 5 1240 255 1\nnct6799 7 1221 255 1\n");
            assertThat(lines(UsageTrouble.Rule.DRIVE_HEAT, gobelijn)).as("step 17: warned of").hasSize(1);
            helper.take();
            minutes.rxAsleep = true;
            minutes.read(gobelijn, 26, 62, "nct6799 2 994 125 5\nnct6799 5 1240 255 1\nnct6799 7 1221 255 1\n");
            assertThat(helper.take()).as("step 17: THE ASSERTION, no fan follows a card that sleeps")
                .containsExactly("set nct6799 5:153 7:153");
            assertThat(List.of(lines(UsageTrouble.Rule.DRIVE_HEAT, gobelijn).size(),
                    HostAlerts.of(server(gobelijn)).judged("drive_heat")))
                .as("step 17: THE ASSERTION, the warning is over").containsExactly(0, "clear");
            ServerCooling.Cooling sleeps = ServerCooling.of(server(gobelijn));
            assertThat(sleeps.temperatures().stream().filter(temperature -> temperature.thing()
                == ThermalSources.GRAPHICS).map(temperature -> say(temperature.name()) + " " + temperature.celsius()
                + " " + temperature.asleep()).toList()).as("step 17: THE ASSERTION, no number stored for it")
                .containsExactly(CoolingWorld.RX_6700_XT + " null true", "Processor graphics 56 false");
            assertThat(read(gobelijn, operator)).as("step 17: the read says it")
                .contains(CoolingWorld.RX_6700_XT + " asleep").contains("follow argon now")
                .doesNotContain(CoolingWorld.RX_6700_XT + " 108");

            // 18. It wakes hot: full at once, and judged anew, by two minutes of its own and none from before it slept.
            minutes.rxAsleep = false;
            minutes.read(gobelijn, 27, 62, "nct6799 2 994 125 5\nnct6799 5 900 153 1\nnct6799 7 880 153 1\n");
            assertThat(helper.take()).as("step 18: full, awake").containsExactly("set nct6799 5:255 7:255");
            assertThat(lines(UsageTrouble.Rule.DRIVE_HEAT, gobelijn)).as("step 18: one minute is no warning").isEmpty();
            minutes.read(gobelijn, 28, 62, "nct6799 2 994 125 5\nnct6799 5 1240 255 1\nnct6799 7 1221 255 1\n");
            assertThat(lines(UsageTrouble.Rule.DRIVE_HEAT, gobelijn)).as("step 18: two are").hasSize(1);
        } finally {
            while (!cleanUp.isEmpty()) {
                cleanUp.pop().run();
            }
        }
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
}
