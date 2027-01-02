package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.CardSpeed;
import be.elevenways.hohenheim.server.host.HostDevices;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.HostReadingsFeed;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.LoopDirectIo;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.ProcessorBoost;
import be.elevenways.hohenheim.server.host.ServerCooling;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.traffic.UsageCounting;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.TrafficFixtures;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.test.support.DatasourceProbe;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static be.elevenways.hohenheim.server.cms.CoolingWorld.machine;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * What Hohenheim holds of a machine (HeldSetting) walked minute by minute, the processor's boost and a graphics card's
 * speed beside it: one row per way a kernel offers the boost and one for a processor that offers none; three cards, two
 * Hohenheim sets and one whose driver it does not, each named by its address and ids, one of them asleep for a while;
 * that no reading wakes a card that sleeps; the helper's card-speed arm refusing every other card, value and path; and
 * the loop device under a storage root, kept on direct I/O. The machine's files are a folder of the test mounted over
 * the kernel's own place in a user namespace, read by the minute's own script part and written by the privileged
 * helper's own arm.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class ProcessorBoostJourneyTest extends HohenheimHttpTestBase {

    @TempDir
    static Path root;

    /** @return per row: the way's name, the files the machine has (below the kernel's cpu folder) and the files read */
    static Stream<Arguments> machines() {
        return Stream.of(
            Arguments.of("global", Map.of("cpufreq/boost", "1", "cpufreq/policy0/boost", "1"),
                List.of("cpufreq/boost")),
            Arguments.of("policy", Map.of("cpufreq/policy0/boost", "1", "cpufreq/policy1/boost", "1"),
                List.of("cpufreq/policy0/boost", "cpufreq/policy1/boost")),
            Arguments.of("no_turbo", Map.of("intel_pstate/no_turbo", "0"), List.of("intel_pstate/no_turbo")),
            Arguments.of("none", Map.of("cpufreq/.keep", ""), List.of()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("machines")
    void theBoostIsHeldOffEveryMinuteAndGivenBackAsFound(String row, Map<String, String> files, List<String> read)
            throws Exception {
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        try {
            TrafficFixtures.countUnder(cleanUp, "boost-" + tag);
            String name = "boost-" + row + "-" + tag;
            int id = machine(name, cleanUp);
            cleanUp.push(() -> UsageCounting.retain(Set.of(), Set.of()));
            Machine box = new Machine(root.resolve(row + "-" + tag), ProcessorBoost.CPU, ProcessorBoost.READ,
                PrivilegedHelper.Verb.PROCESSOR_BOOST, files, real.of(null));
            HostShell.SHELLS.install(server -> server != null && Objects.equals(server.get(HostModel.ID), id) ? box
                : real.of(server));
            cleanUp.push(() -> HostShell.SHELLS.restoreInstalled(shellsBefore));
            AccessContext operator = TenantConduits.operator();
            McpHttpSession admin = McpCalls.presetSession(Objects.requireNonNull(McpHostServers.routed(
                HohenheimMcpModule.SERVER_NAME)), URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME),
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            String code = McpCalls.code(HostModel.MODEL_ID, id, operator);
            CoolingWorld.Minutes minutes = new CoolingWorld.Minutes(Now.instant().truncatedTo(ChronoUnit.HOURS)
                .plus(Duration.ofDays(2)));
            ProcessorBoost.Way way = ProcessorBoost.WAYS.stream().filter(each -> each.token().equals(row)).findFirst()
                .orElse(null);

            // 1. Before its first minute nothing is known: holding it off is refused in words, and the read says
            //    nothing at all.
            assertThat(admin.call("server_set", Map.of("code", code, "processor_boost", "off")).text())
                .as("step 1: not read yet").contains("Hohenheim has not read the processor of " + name + " yet");
            assertThat(boostLine(id, operator)).as("step 1: no line").isEmpty();

            // 2. The minute's script carries the part that reads every way; its output read as found: the machine's
            //    way and its boost on, left to the machine. Ships off: the helper is never called.
            assertThat(HostReadings.script(List.of("/"))).as("step 2: the minute reads it")
                .contains(ProcessorBoost.READ);
            String found = box.read();
            assertThat(found.lines().filter(line -> line.startsWith(row + " ")).toList())
                .as("step 2: one line a file of the way").hasSize(read.size());
            minutes.readWith(id, 0, found);
            ProcessorBoost.State state = ProcessorBoost.stateOf(CoolingWorld.server(id));
            assertThat(state).as("step 2: kept on the machine's record").isNotNull();
            assertThat(Objects.requireNonNull(state).way()).as("step 2: its way").isEqualTo(way == null ? null
                : way.token());
            if (way == null) {
                // 2a. A processor that offers none says so, and holding it off is refused in words.
                assertThat(boostLine(id, operator)).as("step 2a: not offered")
                    .containsExactly("Processor boost: this server's processor does not offer it.");
                assertThat(admin.call("server_set", Map.of("code", code, "processor_boost", "off")).text())
                    .as("step 2a: refused").contains("The processor of " + name + " does not offer a boost");
                assertThat(box.calls).as("step 2a: nothing asked").isEmpty();
                return;
            }
            assertThat(boostLine(id, operator)).as("step 2: as found")
                .containsExactly("Processor boost: on, left to the machine (processor_boost=machine).");
            assertThat(box.calls).as("step 2: ships off: nothing written").isEmpty();

            // 3. Turned off by hand while left to the machine (Gobelijn at 17:46 on 2026-12-16): the minute writes
            //    nothing and says off; turned on by hand again, on.
            box.write(read, way.offValue());
            minutes.readWith(id, 1, box.read());
            assertThat(box.take()).as("step 3: nothing written").isEmpty();
            assertThat(box.values(read)).as("step 3: still off").containsOnly(way.offValue());
            assertThat(boostLine(id, operator)).as("step 3: off, the machine's")
                .containsExactly("Processor boost: off, left to the machine (processor_boost=machine).");
            box.write(read, way.onValue());
            minutes.readWith(id, 2, box.read());
            assertThat(box.take()).as("step 3: nothing written either way").isEmpty();

            // 4. A choice that is none, and a helper too old for processor-boost, are refused in words.
            assertThat(admin.call("server_set", Map.of("code", code, "processor_boost", "fast")).text())
                .as("step 4: no such choice").contains("'fast' is no choice for the processor's boost");
            CoolingWorld.helperVersion(id, PrivilegedHelper.Verb.PROCESSOR_BOOST.since() - 1);
            assertThat(admin.call("server_set", Map.of("code", code, "processor_boost", "off")).text())
                .as("step 4: too old").contains("version " + (PrivilegedHelper.Verb.PROCESSOR_BOOST.since() - 1));
            CoolingWorld.helperVersion(id, PrivilegedHelper.VERSION);

            // 5. Held off: set at once through the helper, every file of the way; the answer and the read say what the
            //    machine says now, since when and by whom. Off it stays: nothing written the next minute.
            McpHttpSession.Answer held = admin.call("server_set", Map.of("code", code, "processor_boost", "off"));
            assertThat(held.error()).as("step 5: held: " + held.text()).isFalse();
            assertThat(box.take()).as("step 5: set off at once").containsExactly("set " + row + " off");
            assertThat(box.values(read)).as("step 5: every file of the way off").containsOnly(way.offValue());
            Path unit = box.units().resolve("hohenheim-boost.service");
            Path wanted = box.units().resolve("multi-user.target.wants/hohenheim-boost.service");
            assertThat(Files.readString(unit)).as("step 5: THE ASSERTION, and from the machine's start on")
                .contains("\nExecStart=" + box.helper + " processor-boost set " + row + " off\n")
                .contains("Before=docker.service incus.service hohenheim.service");
            assertThat(Files.isSameFile(wanted, unit)).as("step 5: as enabling it makes it").isTrue();
            assertThat(held.text()).as("step 5: the answer says it").contains("Processor boost: off, held off by");
            assertThat(boostLine(id, operator)).as("step 5: off since the call, by whom, in the house form")
                .singleElement().asString()
                .matches("Processor boost: off, held off by Hohenheim since \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}, as .+"
                    + " chose \\(processor_boost=off\\)\\.");
            minutes.readWith(id, 3, box.read());
            assertThat(box.take()).as("step 5: nothing written").isEmpty();

            // 6. The machine starts again and boosts: set off again at its next minute, and counted.
            box.write(read, way.onValue());
            minutes.readWith(id, 4, box.read());
            assertThat(box.take()).as("step 6: set again").containsExactly("set " + row + " off");
            assertThat(boostLine(id, operator)).as("step 6: counted").singleElement().asString()
                .contains("held off by Hohenheim since")
                .containsPattern("The machine changed it back once, at \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2};")
                .endsWith("; Hohenheim set it again.");

            // 7. It starts again with a helper older than processor-boost: not set, in the helper's words, and not
            //    counted; the helper level again, it is set off and the refusal leaves, the count still one.
            box.write(read, way.onValue());
            box.helperVersion(PrivilegedHelper.Verb.PROCESSOR_BOOST.since() - 1);
            minutes.readWith(id, 5, box.read());
            assertThat(box.values(read)).as("step 7: still on").containsOnly(way.onValue());
            assertThat(boostLine(id, operator)).as("step 7: refused").singleElement().asString()
                .startsWith("Processor boost: on, held off by Hohenheim since")
                .contains("the privileged helper said: " + PrivilegedHelper.TOO_OLD);
            box.helperVersion(PrivilegedHelper.VERSION);
            minutes.readWith(id, 6, box.read());
            assertThat(box.values(read)).as("step 7: off again").containsOnly(way.offValue());
            assertThat(boostLine(id, operator)).as("step 7: set, still once").singleElement().asString()
                .contains("changed it back once").doesNotContain("cannot set it");

            // 8. Held on through the setting's own home, as another part of Hohenheim (a benchmark) switches it: on at
            //    once; the machine turning it off is set on again at the next minute and counted, from nothing: the
            //    count of a hold starts again with a new one.
            box.take();
            ProcessorBoost.Boost on = ProcessorBoost.switchTo(CoolingWorld.server(id), ProcessorBoost.HELD_ON);
            assertThat(box.take()).as("step 8: set on at once").containsExactly("set " + row + " on");
            assertThat(box.units().resolve("hohenheim-boost.service")).as("step 8: nor from its start on")
                .doesNotExist();
            assertThat(on.on()).as("step 8: what the machine says now").isTrue();
            assertThat(on.chosen().choice()).as("step 8: the choice").isEqualTo(ProcessorBoost.HELD_ON);
            assertThat(box.values(read)).as("step 8: on").containsOnly(way.onValue());
            box.write(read, way.offValue());
            minutes.readWith(id, 7, box.read());
            assertThat(box.take()).as("step 8: set on again").containsExactly("set " + row + " on");
            assertThat(boostLine(id, operator)).as("step 8: held on, counted").singleElement().asString()
                .startsWith("Processor boost: on, held on by Hohenheim since")
                .contains("The machine changed it back once,");

            // 9. Given back to the machine at once, set in the call to what it said when Hohenheim took it (on, step 5)
            //    though it says on already: a switch always acts on the machine. Nothing is written after.
            McpHttpSession.Answer back = admin.call("server_set", Map.of("code", code, "processor_boost", "machine"));
            assertThat(back.error()).as("step 9: given back: " + back.text()).isFalse();
            assertThat(box.take()).as("step 9: set as found, in the call").containsExactly("set " + row + " on");
            assertThat(boostLine(id, operator)).as("step 9: the machine's")
                .containsExactly("Processor boost: on, left to the machine (processor_boost=machine).");
            minutes.readWith(id, 8, box.read());
            assertThat(box.take()).as("step 9: nothing after").isEmpty();

            // 10. Taken off again, then given back from off: set on at once, as it was found.
            assertThat(ProcessorBoost.switchTo(CoolingWorld.server(id), ProcessorBoost.HELD_OFF).on())
                .as("step 10: off").isFalse();
            box.take();
            assertThat(ProcessorBoost.switchTo(CoolingWorld.server(id), ProcessorBoost.MACHINE).on())
                .as("step 10: given back on").isTrue();
            assertThat(box.take()).as("step 10: set as found").containsExactly("set " + row + " on");
            assertThat(box.values(read)).as("step 10: on").containsOnly(way.onValue());

            // 11. Gobelijn on 2026-12-16 19:04: held off, then turned on by hand between two minutes. Held off again,
            //     the call writes it off and answers what the helper read back, never the last minute's reading; the
            //     next minute finds it off: nothing written, no change back counted.
            ProcessorBoost.switchTo(CoolingWorld.server(id), ProcessorBoost.HELD_OFF);
            minutes.readWith(id, 9, box.read());
            box.take();
            box.write(read, way.onValue());
            ProcessorBoost.Boost again = ProcessorBoost.switchTo(CoolingWorld.server(id), ProcessorBoost.HELD_OFF);
            assertThat(List.of(box.take(), box.values(read), String.valueOf(again.on())))
                .as("step 11: THE ASSERTION, written off in the call and answered from the machine")
                .containsExactly(List.of("set " + row + " off"), read.stream().map(file -> way.offValue()).toList(),
                    "false");
            minutes.readWith(id, 10, box.read());
            assertThat(box.take()).as("step 11: the next minute writes nothing").isEmpty();
            assertThat(boostLine(id, operator)).as("step 11: no change back counted").singleElement().asString()
                .startsWith("Processor boost: off, held off by Hohenheim since").doesNotContain("changed it back");

            // 12. A benchmark switches on and off inside one minute: each switch is true on the machine when it
            //     answers. The machine then turned on by hand is a change back, Hohenheim's read-back having held it.
            ProcessorBoost.Boost fast = ProcessorBoost.switchTo(CoolingWorld.server(id), ProcessorBoost.HELD_ON);
            List<String> fastValues = box.values(read);
            ProcessorBoost.Boost cool = ProcessorBoost.switchTo(CoolingWorld.server(id), ProcessorBoost.HELD_OFF);
            assertThat(List.of(String.valueOf(fast.on()), fastValues, String.valueOf(cool.on()), box.values(read),
                    box.take()))
                .as("step 12: THE ASSERTION, on and then off on the machine, each as it answered")
                .containsExactly("true", read.stream().map(file -> way.onValue()).toList(), "false",
                    read.stream().map(file -> way.offValue()).toList(),
                    List.of("set " + row + " on", "set " + row + " off"));
            box.write(read, way.onValue());
            minutes.readWith(id, 11, box.read());
            assertThat(box.take()).as("step 12: set off again").containsExactly("set " + row + " off");
            assertThat(boostLine(id, operator)).as("step 12: counted once").singleElement().asString()
                .contains("The machine changed it back once, at ");
        } finally {
            while (!cleanUp.isEmpty()) {
                cleanUp.pop().run();
            }
        }
    }

    @Test
    void aReadOfTwoMachinesCostsWhatAReadOfOneDoes() throws Exception {
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        try {
            TrafficFixtures.countUnder(cleanUp, "boost-" + tag);
            int one = machine("boost-one-" + tag, cleanUp);
            int two = machine("boost-two-" + tag, cleanUp);
            cleanUp.push(() -> UsageCounting.retain(Set.of(), Set.of()));
            CoolingWorld.Minutes minutes = new CoolingWorld.Minutes(Now.instant().truncatedTo(ChronoUnit.HOURS)
                .plus(Duration.ofDays(2)));
            minutes.readWith(one, 0, "@@hh boost\nglobal 1\n");
            minutes.readWith(two, 0, "@@hh boost\nno_turbo 1\n");
            AccessContext operator = TenantConduits.operator();
            assertThat(ProcessorBoost.readLines(List.of(String.valueOf(one), String.valueOf(two)), operator))
                .as("a line each").hasSize(2);

            // 1. The machines are read in one query however many are asked; a model cache's freshness check (one per
            //    line's words) reads no row and is left out.
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
            Runnable alone = () -> ProcessorBoost.readLines(List.of(String.valueOf(one)), operator);
            Runnable both = () -> ProcessorBoost.readLines(List.of(String.valueOf(one), String.valueOf(two)), operator);
            alone.run();
            both.run();
            assertThat(probe.statementsOf(both).executed().stream().filter(sql -> !sql.contains("zenit_model_gen"))
                .toList()).as("step 1: flat as machines grow").hasSameSizeAs(probe.statementsOf(alone).executed()
                .stream().filter(sql -> !sql.contains("zenit_model_gen")).toList());
        } finally {
            while (!cleanUp.isEmpty()) {
                cleanUp.pop().run();
            }
        }
    }

    /** Gobelijn's RX 6700 XT, its processor's own Raphael graphics, and an old card a driver Hohenheim does not set. */
    private static final String RX = "0000:03:00.0";
    private static final String RAPHAEL = "0000:12:00.0";
    private static final String OLD = "0000:05:00.0";
    private static final String LEVEL = "/" + CardSpeed.LEVEL_FILE;

    /** @return three cards below the kernel's PCI folder: each one's ids and its level, its driver a link of its own */
    private static Machine cards(Path dir, HostShell local) throws IOException {
        Map<String, String> files = new LinkedHashMap<>();
        for (String[] card : List.of(new String[] {RX, "1002", "73df"}, new String[] {RAPHAEL, "1002", "164e"},
                new String[] {OLD, "1002", "6779"})) {
            files.put(card[0] + "/vendor", "0x" + card[1]);
            files.put(card[0] + "/device", "0x" + card[2]);
            files.put(card[0] + LEVEL, CardSpeed.AUTO);
        }
        Machine box = new Machine(dir, CardSpeed.PCI, CardSpeed.READ, PrivilegedHelper.Verb.CARD_SPEED, files, local);
        box.link(RX + "/driver", "../../../bus/pci/drivers/amdgpu");
        box.link(RAPHAEL + "/driver", "../../../bus/pci/drivers/amdgpu");
        box.link(OLD + "/driver", "../../../bus/pci/drivers/radeon");
        return box;
    }

    @Test
    void aCardIsKeptAtItsLowestEveryMinuteThatCardAloneAndGivenBackAsFound() throws Exception {
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        try {
            TrafficFixtures.countUnder(cleanUp, "speed-" + tag);
            String name = "speed-" + tag;
            int id = machine(name, cleanUp);
            cleanUp.push(() -> UsageCounting.retain(Set.of(), Set.of()));
            Machine box = cards(root.resolve("cards-" + tag), real.of(null));
            HostShell.SHELLS.install(server -> server != null && Objects.equals(server.get(HostModel.ID), id) ? box
                : real.of(server));
            cleanUp.push(() -> HostShell.SHELLS.restoreInstalled(shellsBefore));
            AccessContext operator = TenantConduits.operator();
            McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
            URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
            McpHttpSession admin = McpCalls.presetSession(server, endpoint,
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            String code = McpCalls.code(HostModel.MODEL_ID, id, operator);
            CoolingWorld.Minutes minutes = new CoolingWorld.Minutes(Now.instant().truncatedTo(ChronoUnit.HOURS)
                .plus(Duration.ofDays(2)));
            List<String> rx = List.of(RX + LEVEL);
            List<String> both = List.of(RX + LEVEL, RAPHAEL + LEVEL);

            // 1. Before its first minute nothing is known: keeping a card at its lowest is refused in words, and the
            //    read says nothing.
            assertThat(admin.call("server_set", Map.of("code", code, "graphics_speed", RX + "=lowest")).text())
                .as("step 1: not read yet").contains("Hohenheim has not read the graphics cards of " + name + " yet");
            assertThat(speedLine(id, operator)).as("step 1: no line").isEmpty();

            // 2. The minute's script carries the part reading every card whose driver takes a level; each card is
            //    found by its address and ids, left to the card; the old card's driver offers nothing. Ships off.
            assertThat(HostReadings.script(List.of("/"))).as("step 2: the minute reads it").contains(CardSpeed.READ);
            minutes.readWith(id, 0, box.read());
            assertThat(CardSpeed.statesOf(CoolingWorld.server(id))).as("step 2: each card by address and ids")
                .containsOnlyKeys(RX + " 1002:73df", OLD + " 1002:6779", RAPHAEL + " 1002:164e");
            assertThat(speedLine(id, operator)).as("step 2: as found").singleElement().asString()
                .isEqualTo("Graphics card at " + RX + ": speed chosen by its driver, left to the card (graphics_speed="
                    + RX + "=card). Graphics card at " + OLD + ": its driver, radeon, does not offer its speed as a"
                    + " setting. Graphics card at " + RAPHAEL + ": speed chosen by its driver, left to the card"
                    + " (graphics_speed=" + RAPHAEL + "=card).");
            assertThat(box.take()).as("step 2: ships off: nothing written").isEmpty();

            // 3. Refused in words, nothing written: no choice, a card whose driver Hohenheim does not set, an address
            //    with no card, a helper older than card-speed, and an account that does not manage the server.
            assertThat(admin.call("server_set", Map.of("code", code, "graphics_speed", RX + "=fast")).text())
                .as("step 3: no such choice").contains("'" + RX + "=fast' names no card and its speed");
            assertThat(admin.call("server_set", Map.of("code", code, "graphics_speed", OLD + "=lowest")).text())
                .as("step 3: radeon").contains("is driven by radeon, whose speed Hohenheim does not set");
            assertThat(admin.call("server_set", Map.of("code", code, "graphics_speed", "0000:09:00.0=lowest"))
                .text()).as("step 3: no card there").contains(name + " has no graphics card at 0000:09:00.0");
            CoolingWorld.helperVersion(id, PrivilegedHelper.Verb.CARD_SPEED.since() - 1);
            assertThat(admin.call("server_set", Map.of("code", code, "graphics_speed", RX + "=lowest")).text())
                .as("step 3: too old").contains("version " + (PrivilegedHelper.Verb.CARD_SPEED.since() - 1));
            CoolingWorld.helperVersion(id, PrivilegedHelper.VERSION);
            UUID customer = ApiSupport.user("speed-" + tag + "@speed.test", "Speed Customer");
            cleanUp.push(() -> HardDeletes.byId(Models.get(UserModel.class), customer));
            McpHttpSession his = McpCalls.presetSession(server, endpoint, customer, "Speed Customer");
            McpHttpSession.Answer refused = his.call("server_set", Map.of("code", code, "graphics_speed",
                RX + "=lowest"));
            assertThat(refused.error()).as("step 3: an account that does not manage it: " + refused.text()).isTrue();
            assertThat(List.of(CardSpeed.chosenOf(CoolingWorld.server(id)), box.take(), box.values(both)))
                .as("step 3: nothing chosen, nothing written")
                .containsExactly(Map.of(), List.of(), List.of(CardSpeed.AUTO, CardSpeed.AUTO));

            // 4. Set outside Hohenheim to manual: keeping it at its lowest is refused, as it could not be given back.
            box.write(rx, "manual");
            minutes.readWith(id, 1, box.read());
            assertThat(admin.call("server_set", Map.of("code", code, "graphics_speed", RX + "=lowest")).text())
                .as("step 4: refused").contains("runs at 'manual', set outside Hohenheim, which Hohenheim could not"
                    + " put back");
            box.write(rx, CardSpeed.AUTO);
            minutes.readWith(id, 2, box.read());
            assertThat(box.take()).as("step 4: nothing written").isEmpty();

            // 5. Kept at its lowest: set at once through the helper, that card alone by its address and ids, the other
            //    untouched; the answer and the read say what the card says now, since when and by whom. Nothing is
            //    written the next minute.
            McpHttpSession.Answer held = admin.call("server_set", Map.of("code", code, "graphics_speed",
                RX + "=lowest"));
            assertThat(held.error()).as("step 5: held: " + held.text()).isFalse();
            assertThat(List.of(box.take(), box.values(both)))
                .as("step 5: THE ASSERTION, that card alone, at once")
                .containsExactly(List.of("set " + RX + " 1002:73df low"), List.of(CardSpeed.LOW, CardSpeed.AUTO));
            assertThat(held.text()).as("step 5: the answer says it")
                .contains("Graphics card at " + RX + ": speed at its lowest, kept at its lowest by Hohenheim since");
            assertThat(speedLine(id, operator)).as("step 5: by whom, in the house form").singleElement().asString()
                .containsPattern("Graphics card at " + RX + ": speed at its lowest, kept at its lowest by Hohenheim"
                    + " since \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}, as .+ chose \\(graphics_speed=" + RX + "=lowest\\)\\.");
            minutes.readWith(id, 3, box.read());
            assertThat(box.take()).as("step 5: nothing written").isEmpty();

            // 6. The machine starts again: its kernel says auto: set at its lowest at the next minute, and counted.
            box.write(rx, CardSpeed.AUTO);
            minutes.readWith(id, 4, box.read());
            assertThat(box.take()).as("step 6: set again").containsExactly("set " + RX + " 1002:73df low");
            assertThat(speedLine(id, operator)).as("step 6: counted").singleElement().asString()
                .containsPattern("The machine changed it back once, at \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2};");

            // 7. It starts again with a helper older than card-speed: not set, in the helper's words; the helper
            //    level again, it is set and the refusal leaves, the count still one.
            box.write(rx, CardSpeed.AUTO);
            box.helperVersion(PrivilegedHelper.Verb.CARD_SPEED.since() - 1);
            minutes.readWith(id, 5, box.read());
            assertThat(box.values(rx)).as("step 7: still auto").containsExactly(CardSpeed.AUTO);
            assertThat(speedLine(id, operator)).as("step 7: refused").singleElement().asString()
                .contains("the privileged helper said: " + PrivilegedHelper.TOO_OLD);
            box.helperVersion(PrivilegedHelper.VERSION);
            minutes.readWith(id, 6, box.read());
            assertThat(box.values(rx)).as("step 7: low again").containsExactly(CardSpeed.LOW);
            assertThat(speedLine(id, operator)).as("step 7: set, still once").singleElement().asString()
                .contains("changed it back once").doesNotContain("cannot set it");

            // 8. Two cards: the processor's own graphics kept at its lowest too, written by its own address and ids.
            box.take();
            assertThat(admin.call("server_set", Map.of("code", code, "graphics_speed", RAPHAEL + "=lowest")).error())
                .as("step 8: the second card").isFalse();
            assertThat(List.of(box.take(), box.values(both))).as("step 8: that card alone")
                .containsExactly(List.of("set " + RAPHAEL + " 1002:164e low"), List.of(CardSpeed.LOW, CardSpeed.LOW));

            // 9. Another card at the RX's address after a restart (other ids, at auto): the choice is said gone and set
            //    on no other card; the new card is left to itself. The RX back: held again at the next minute.
            box.write(List.of(RX + "/device"), "0x73ff");
            box.write(rx, CardSpeed.AUTO);
            minutes.readWith(id, 7, box.read());
            assertThat(List.of(box.take(), box.values(rx))).as("step 9: THE ASSERTION, nothing on the other card")
                .containsExactly(List.of(), List.of(CardSpeed.AUTO));
            assertThat(speedLine(id, operator)).as("step 9: gone, said").singleElement().asString()
                .contains("Graphics card at " + RX + ": speed chosen by its driver, left to the card")
                .containsPattern("Graphics card 1002:73df at " + RX + ": not found since \\d{4}-\\d{2}-\\d{2}"
                    + " \\d{2}:\\d{2}; its choice waits for that card and is set on no other");
            box.write(List.of(RX + "/device"), "0x73df");
            minutes.readWith(id, 8, box.read());
            assertThat(List.of(box.take(), box.values(rx))).as("step 9: back, held again")
                .containsExactly(List.of("set " + RX + " 1002:73df low"), List.of(CardSpeed.LOW));

            // 10. Given back at once, set in the call to what it said when Hohenheim took it (auto); nothing written
            //     after, and the other card stays at its lowest.
            McpHttpSession.Answer back = admin.call("server_set", Map.of("code", code, "graphics_speed", RX + "=card"));
            assertThat(back.error()).as("step 10: given back: " + back.text()).isFalse();
            assertThat(List.of(box.take(), box.values(both))).as("step 10: as found, in the call")
                .containsExactly(List.of("set " + RX + " 1002:73df auto"), List.of(CardSpeed.AUTO, CardSpeed.LOW));
            minutes.readWith(id, 9, box.read());
            assertThat(box.take()).as("step 10: nothing after").isEmpty();
            assertThat(speedLine(id, operator)).as("step 10: the card's own again").singleElement().asString()
                .startsWith("Graphics card at " + RX + ": speed chosen by its driver, left to the card");

            // 11. The RX sleeps: opening its level file would wake it, so a pipe nobody writes to lies there, which a
            //     read would wait on for ever. The minute says asleep and never the last level; a choice made now is
            //     kept and written nowhere, until the first minute that finds it awake.
            box.sleeps(RX, true);
            box.pipe(RX + LEVEL);
            minutes.readWith(id, 10, box.read());
            assertThat(speedLine(id, operator)).as("step 11: THE ASSERTION, asleep and no level").singleElement()
                .asString().startsWith("Graphics card at " + RX
                    + ": speed not asked while it sleeps, left to the card");
            McpHttpSession.Answer later = admin.call("server_set", Map.of("code", code, "graphics_speed",
                RX + "=lowest"));
            assertThat(later.error()).as("step 11: taken: " + later.text()).isFalse();
            assertThat(later.text()).as("step 11: the answer says when")
                .contains("speed not asked while it sleeps; Hohenheim keeps it at its lowest once it wakes");
            minutes.readWith(id, 11, box.read());
            assertThat(box.take()).as("step 11: THE ASSERTION, nothing written to a card that sleeps").isEmpty();
            box.awake(RX, RX + LEVEL, CardSpeed.AUTO);
            minutes.readWith(id, 12, box.read());
            assertThat(List.of(box.take(), box.values(rx))).as("step 11: awake, held")
                .containsExactly(List.of("set " + RX + " 1002:73df low"), List.of(CardSpeed.LOW));

            // 12. Asleep again while held: what is held stands. Woken at its driver's own level it is held again, and
            //     nobody is said to have changed it back. Given back while it sleeps, it gets its own speed back once it
            //     wakes.
            box.sleeps(RX, true);
            box.pipe(RX + LEVEL);
            minutes.readWith(id, 13, box.read());
            assertThat(speedLine(id, operator)).as("step 12: held, not asked").singleElement().asString()
                .startsWith("Graphics card at " + RX + ": speed not asked while it sleeps, kept at its lowest by"
                    + " Hohenheim since");
            box.awake(RX, RX + LEVEL, CardSpeed.AUTO);
            minutes.readWith(id, 14, box.read());
            assertThat(List.of(box.take(), box.values(rx))).as("step 12: woken anew, held again")
                .containsExactly(List.of("set " + RX + " 1002:73df low"), List.of(CardSpeed.LOW));
            assertThat(speedLine(id, operator)).as("step 12: THE ASSERTION, no change back counted").singleElement()
                .asString().contains("kept at its lowest by Hohenheim since").doesNotContain("changed it back");
            box.sleeps(RX, true);
            box.pipe(RX + LEVEL);
            minutes.readWith(id, 15, box.read());
            assertThat(admin.call("server_set", Map.of("code", code, "graphics_speed", RX + "=card")).text())
                .as("step 12: given back later").contains("Hohenheim gives it back to the card once it wakes, as it"
                    + " found it, chosen by its driver");
            assertThat(box.take()).as("step 12: THE ASSERTION, nothing written").isEmpty();
            box.awake(RX, RX + LEVEL, CardSpeed.LOW);
            minutes.readWith(id, 16, box.read());
            assertThat(List.of(box.take(), box.values(rx))).as("step 12: given back as found")
                .containsExactly(List.of("set " + RX + " 1002:73df auto"), List.of(CardSpeed.AUTO));

            // 13. Powered off whole (D3cold), even its registers wake it: the heartbeat's list of the devices still
            //     names it by its address and asks it nothing.
            box.sleeps(RX, true);
            box.write(List.of(RX + "/power_state"), "D3cold");
            box.write(List.of(RX + "/class", RAPHAEL + "/class"), "0x030000");
            box.pipe(RX + "/config");
            HostDevices.observe(CoolingWorld.server(id), null);
            assertThat(Objects.requireNonNull(HostDevices.storedOf(CoolingWorld.server(id))).devices().stream()
                .map(HostDevices.Listed::identity).toList()).as("step 13: THE ASSERTION, listed and left asleep")
                .contains("pci:" + RX, "pci:" + RAPHAEL);
        } finally {
            while (!cleanUp.isEmpty()) {
                cleanUp.pop().run();
            }
        }
    }

    /** @return per row: what is asked, the arguments after {@code set}, and the words of its refusal (null: set) */
    static Stream<Arguments> helperCalls() {
        return Stream.of(
            Arguments.of("the card by its address and ids, at its lowest", List.of(RX, "1002:73df", "low"), null),
            Arguments.of("another card's ids at that address", List.of(RX, "1002:73ff", "low"),
                "the device at " + RX + " is 1002:73df, not 1002:73ff"),
            Arguments.of("a speed it never writes", List.of(RX, "1002:73df", "high"), "'high' is no speed"),
            Arguments.of("a profile", List.of(RX, "1002:73df", "profile_peak"), "'profile_peak' is no speed"),
            Arguments.of("two words as one speed", List.of(RX, "1002:73df", "auto low"), "'auto low' is no speed"),
            Arguments.of("a path for an address", List.of("../../../../etc", "1002:73df", "low"), "is no PCI address"),
            Arguments.of("a driver it does not set", List.of(OLD, "1002:6779", "low"), "is driven by radeon"),
            Arguments.of("no device there", List.of("0000:09:00.0", "1002:73df", "low"), "no device is at"),
            Arguments.of("a level file that is a link", List.of(RAPHAEL, "1002:164e", "low"), "has no "
                + CardSpeed.LEVEL_FILE));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("helperCalls")
    void theHelperSetsTheSpeedOfTheCardItIsNamedAndNothingElse(String row, List<String> args, String refusal)
            throws Exception {
        Machine box = cards(root.resolve("helper-" + McpCalls.letters()), HostShell.SHELLS.require().of(null));
        box.write(List.of("elsewhere"), "auto");
        box.link(RAPHAEL + LEVEL, "../elsewhere");
        List<String> called = new ArrayList<>(List.of("set"));
        called.addAll(args);
        HostShell.Result result = box.run(PrivilegedHelper.throughHelper(box, PrivilegedHelper.Verb.CARD_SPEED,
            called.toArray(String[]::new)), 30);
        List<String> files = List.of(RX + LEVEL, OLD + LEVEL, "elsewhere");
        if (refusal == null) {
            assertThat(List.of(result.ok(), PrivilegedHelper.saidBy(result.text()), box.values(files)))
                .as(row + ": set and said (" + result.text() + ")")
                .containsExactly(true, "card " + RX + " low", List.of(CardSpeed.LOW, CardSpeed.AUTO, CardSpeed.AUTO));
        } else {
            assertThat(List.of(result.ok(), box.values(files))).as(row + ": refused, nothing written (" + result.text()
                + ")").containsExactly(false, List.of(CardSpeed.AUTO, CardSpeed.AUTO, CardSpeed.AUTO));
            assertThat(result.text()).as(row + ": in words").contains(refusal);
        }
    }

    /**
     * A Radeon card under the kernel's hwmon list beside the fan chip: awake it is read by the minute and the guard of
     * the fans; asleep neither opens a file of it, nor does a page that is open, awake or not.
     */
    @Test
    void noReadingWakesACardThatSleeps() throws Exception {
        String tag = McpCalls.letters();
        Path dir = root.resolve("sleeper-" + tag);
        Path run = Files.createDirectories(dir.resolve("run"));
        String input = "hwmon3/temp1_input";
        Map<String, String> files = new LinkedHashMap<>(Map.of("hwmon2/name", "nct6799", "hwmon2/temp1_input", "42000",
            "hwmon2/temp1_label", "SYSTIN", "hwmon2/fan2_input", "994", "hwmon2/pwm2", "125", "hwmon2/pwm2_enable",
            "1"));
        files.putAll(Map.of("hwmon3/name", "amdgpu", input, "45000", "hwmon3/temp1_crit", "110000",
            "hwmon3/temp1_label", "edge", "hwmon3/fan1_input", "0", "hwmon3/pwm1", "0"));
        Machine box = new Machine(dir, "/sys/class/hwmon", "", PrivilegedHelper.Verb.FAN_CONTROL, files,
            HostShell.SHELLS.require().of(null));
        box.link("hwmon3/device", "../devices/" + RX);
        box.sleeps("devices/" + RX, false);
        // The guard speaks in a folder of the test and looks once; Hohenheim spoke just now.
        Files.writeString(box.helper, Files.readString(box.helper).replace("/run/hohenheim-fans", run + "/fans")
            .replace("\nFAN_STATE=/etc/hohenheim/fans\n", "\nFAN_STATE=" + run + "/taken\n")
            .replace("\nFAN_PEAK_READS=10\n", "\nFAN_PEAK_READS=1\n"));
        Files.writeString(run.resolve("taken"), "nct6799 2 5\n");
        Files.writeString(run.resolve("fans.word"), "");
        Path peaks = run.resolve("fans.peak");
        String guard = PrivilegedHelper.throughHelper(box, PrivilegedHelper.Verb.FAN_CONTROL, "guard");
        String minute = HostReadings.script(List.of("/")).replace(ServerCooling.PEAK_FILE, peaks.toString());

        // 1. Awake: the guard keeps the highest of both, the minute reads both and the card's fan.
        assertThat(box.run(guard, 30).text()).as("step 1: the guard").contains("spoken");
        assertThat(Files.readAllLines(peaks)).as("step 1: both kept").containsExactlyInAnyOrder(
            "/sys/class/hwmon/hwmon2/temp1_input 42000", "/sys/class/hwmon/" + input + " 45000");
        HostReadings.Reading awake = Objects.requireNonNull(HostReadings.parse(box.run(minute, 30).text()));
        HostReadings.Sensor card = new HostReadings.Sensor("amdgpu", 45.0, null, 110.0, "edge", RX);
        assertThat(List.of(awake.sensors().contains(card), awake.peaks().contains(card), awake.asleep(),
            awake.fans().stream().map(HostReadings.Fan::chip).toList())).as("step 1: read")
            .containsExactly(true, true, List.of(), List.of("nct6799", "amdgpu"));

        // 2. Asleep, each file that would wake it a pipe nobody writes to, which a read would wait on for ever: the
        //    minute says it sleeps, its peak of before not among the peaks, and the guard keeps nothing of it.
        box.sleeps("devices/" + RX, true);
        for (String file : List.of(input, "hwmon3/fan1_input", "hwmon3/pwm1")) box.pipe(file);
        HostReadings.Reading asleep = Objects.requireNonNull(HostReadings.parse(box.run(minute, 30).text()));
        assertThat(List.of(asleep.sensors().stream().map(HostReadings.Sensor::chip).toList(),
            asleep.peaks().stream().map(HostReadings.Sensor::chip).toList(), asleep.asleep(),
            asleep.fans().stream().map(HostReadings.Fan::chip).toList())).as("step 2: THE ASSERTION, left asleep")
            .containsExactly(List.of("nct6799"), List.of("nct6799"), List.of(new HostReadings.Asleep("amdgpu", RX)),
                List.of("nct6799"));
        Files.delete(peaks);
        assertThat(box.run(guard, 30).text()).as("step 2: the guard ends").contains("spoken");
        assertThat(Files.readAllLines(peaks)).as("step 2: THE ASSERTION, every 30 seconds it leaves it asleep")
            .containsExactly("/sys/class/hwmon/hwmon2/temp1_input 42000");

        // 3. An open page reads every two seconds, which would keep an idle card awake for as long as it is open: it
        //    asks no card, not even one that is awake.
        box.sleeps("devices/" + RX, false);
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        try {
            int id = machine("sleeper-" + tag, cleanUp);
            HostShell.SHELLS.install(server -> box);
            HostReadingsFeed feed = new HostReadingsFeed(CoolingWorld.server(id));
            assertThat(Objects.requireNonNull(feed.next()).memoryLimit()).as("step 3: read").isPositive();
            feed.close();
        } finally {
            HostShell.SHELLS.restoreInstalled(shellsBefore);
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
        }
    }

    /** The kernel's word of three loop devices: under the first root, the second, and no root of the server. */
    private static final String FIRST = "loop0/loop/dio";
    private static final String SECOND = "loop1/loop/dio";
    private static final String OTHER = "loop7/loop/dio";

    /**
     * Installs the current helper for a server with those storage roots, stand-ins answering for findmnt and losetup
     * before the machine's own: a loop device with a {@code refuses} file refuses with the words it holds.
     *
     * @param second null for a helper installed without the second root
     */
    private static void loopHelper(Machine box, Path bin, String first, String second) throws IOException {
        Files.createDirectories(bin);
        Files.writeString(bin.resolve("findmnt"), "#!/bin/sh\ncase \"$*\" in *\"--target " + first
            + "\") echo /dev/loop0 ;; *--target*) echo /dev/loop1 ;; *) exec /usr/bin/findmnt \"$@\" ;; esac\n");
        Files.writeString(bin.resolve("losetup"), "#!/bin/sh\nat=" + LoopDirectIo.BLOCKS + "/${2#/dev/}\n"
            + "if [ -e \"$at/refuses\" ]; then cat \"$at/refuses\" >&2; exit 1; fi\necho 1 > \"$at/loop/dio\"\n");
        for (String program : List.of("findmnt", "losetup")) {
            assertThat(bin.resolve(program).toFile().setExecutable(true)).isTrue();
        }
        box.helperVersion(PrivilegedHelper.VERSION);
        Files.writeString(box.helper, Files.readString(box.helper)
            .replace("\nexport PATH=", "\nexport PATH=" + bin + ":")
            .replace(box.helper.getParent().resolve("volumes").toString(), first)
            .replace("\nAREA_ROOTS=()\n", "\nAREA_ROOTS=(" + (second == null ? "" : "'" + second + "'") + ")\n"));
    }

    @Test
    void aStorageRootInALoopFileIsPutOnDirectIoAndSaidOnlyWhileTheServerRefusesIt() throws Exception {
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        try {
            TrafficFixtures.countUnder(cleanUp, "loops-" + tag);
            String name = "loops-" + tag;
            int id = machine(name, cleanUp);
            cleanUp.push(() -> UsageCounting.retain(Set.of(), Set.of()));
            String first = StorageAreas.first(CoolingWorld.server(id)).root();
            String second = "/srv/loops-" + tag;
            HostFixtures.plantArea(id, "Second", second, HostFixtures.btrfs());
            Path dir = Files.createDirectories(root.resolve("loops-" + tag));
            Path bin = dir.resolve("bin");
            Path mounts = Files.writeString(dir.resolve("mounts"), "/dev/sda2 / ext4 rw 0 0\n/dev/loop0 " + first
                + " btrfs rw,relatime 0 0\n/dev/loop1 " + second + " btrfs rw,relatime 0 0\n"
                + "/dev/loop7 /snap/tool squashfs ro 0 0\n");
            Machine box = new Machine(dir, LoopDirectIo.BLOCKS, LoopDirectIo.READ.replace(LoopDirectIo.MOUNTS,
                mounts.toString()), PrivilegedHelper.Verb.LOOP_DIRECT, Map.of(FIRST, "0", SECOND, "1", OTHER, "0"),
                real.of(null));
            loopHelper(box, bin, first, second);
            HostShell.SHELLS.install(server -> server != null && Objects.equals(server.get(HostModel.ID), id) ? box
                : real.of(server));
            cleanUp.push(() -> HostShell.SHELLS.restoreInstalled(shellsBefore));
            AccessContext operator = TenantConduits.operator();
            CoolingWorld.Minutes minutes = new CoolingWorld.Minutes(Now.instant().truncatedTo(ChronoUnit.HOURS)
                .plus(Duration.ofDays(2)));
            List<String> loops = List.of(FIRST, SECOND, OTHER);

            // 1. The first minute after a start finds a root cached: the helper is asked once and puts its loop device
            //    on direct I/O, no other one. Nothing is said, on the read nor in the attention list.
            assertThat(HostReadings.script(List.of("/"))).as("step 1: the minute reads it").contains(LoopDirectIo.READ);
            minutes.readWith(id, 0, box.read());
            assertThat(List.of(box.take(), box.values(loops), loopLine(id, operator))).as("step 1: switched, silent")
                .containsExactly(List.of(""), List.of("1", "1", "0"), List.of());
            assertThat(loopItems(name)).as("step 1: nothing to attend to").isZero();

            // 2. A minute that finds it direct asks nothing; a restart of the machine forgets the switch, and the next
            //    minute makes it again at once.
            minutes.readWith(id, 1, box.read());
            assertThat(box.take()).as("step 2: not asked").isEmpty();
            box.write(List.of(FIRST), "0");
            minutes.readWith(id, 2, box.read());
            assertThat(List.of(box.take(), box.values(loops))).as("step 2: switched again")
                .containsExactly(List.of(""), List.of("1", "1", "0"));

            // 3. A helper older than the arm refuses the ask: nothing changes, nothing is said of the root, and it is
            //    asked again after an hour, never by the next minute.
            box.write(List.of(FIRST), "0");
            box.helperVersion(PrivilegedHelper.Verb.LOOP_DIRECT.since() - 1);
            minutes.readWith(id, 3, box.read());
            assertThat(List.of(box.take(), box.values(loops), loopLine(id, operator)))
                .as("step 3: an older helper is no trouble of the root")
                .containsExactly(List.of(""), List.of("0", "1", "0"), List.of());
            minutes.readWith(id, 4, box.read());
            assertThat(box.take()).as("step 3: the next minute does not ask").isEmpty();
            minutes.readWith(id, 63, box.read());
            assertThat(box.take()).as("step 3: the hour does").containsExactly("");

            // 4. Both roots cached and the second refusing: the first is switched, and only the second is named, with
            //    why. The next minute finds that one cached alone and does not ask again.
            loopHelper(box, bin, first, second);
            box.write(List.of(SECOND), "0");
            box.write(List.of("loop1/refuses"), "losetup: /dev/loop1: set direct io failed: Invalid argument");
            minutes.readWith(id, 123, box.read());
            String refused = second + " lies in a file on the server's own disk, and the server refuses to write that"
                + " file directly. What it keeps of the file in memory then counts as the memory of the app that"
                + " writes, so an app that writes a lot, such as a database during its backup, can be stopped although"
                + " it uses little itself. A partition or disk of its own for the app folders ends this. The server said:"
                + " /dev/loop1: set direct io failed: Invalid argument";
            assertThat(List.of(box.take(), box.values(loops), loopLine(id, operator)))
                .as("step 4: the refusing root alone").containsExactly(List.of(""), List.of("1", "0", "0"),
                    List.of(refused));
            assertThat(loopItems(name)).as("step 4: one item to attend to").isOne();
            minutes.readWith(id, 124, box.read());
            assertThat(box.take()).as("step 4: not asked within the hour").isEmpty();

            // 5. After the hour a helper installed without that root does not name it: what was said stands, and the
            //    server is not asked every minute for an answer it does not give.
            loopHelper(box, bin, first, null);
            minutes.readWith(id, 183, box.read());
            assertThat(List.of(box.take(), loopLine(id, operator))).as("step 5: unanswered, so it stands")
                .containsExactly(List.of(""), List.of(refused));
            minutes.readWith(id, 184, box.read());
            assertThat(box.take()).as("step 5: nor asked by the next minute").isEmpty();

            // 6. A second root the kernel says nothing of keeps what was said of it, and does not keep the first from
            //    being asked and switched.
            loopHelper(box, bin, first, second);
            box.write(List.of(FIRST), "0");
            box.write(List.of(SECOND), "?");
            minutes.readWith(id, 243, box.read());
            assertThat(List.of(box.take(), box.values(loops), loopLine(id, operator)))
                .as("step 6: the first switched, the second as said").containsExactly(List.of(""),
                    List.of("1", "?", "0"), List.of(refused));

            // 7. Both refuse without a reason: both are named in words for several, and no reason is made up.
            box.write(List.of(FIRST, SECOND), "0");
            box.write(List.of("loop0/refuses", "loop1/refuses"), "");
            minutes.readWith(id, 244, box.read());
            String both = first + ", " + second + " lie in files on the server's own disk, and the server refuses to"
                + " write those files directly. What it keeps of them in memory then counts as the memory of the app"
                + " that writes, so an app that writes a lot, such as a database during its backup, can be stopped"
                + " although it uses little itself. A partition or disk of their own for the app folders ends this.";
            assertThat(List.of(box.take(), loopLine(id, operator))).as("step 7: both, without a reason")
                .containsExactly(List.of(""), List.of(both));

            // 8. A minute that did not read the loop devices leaves what was said; one that finds them direct ends it.
            minutes.readWith(id, 245, "");
            assertThat(loopLine(id, operator)).as("step 8: not read, not over").containsExactly(both);
            box.write(List.of(FIRST, SECOND), "1");
            minutes.readWith(id, 246, box.read());
            assertThat(List.of(box.take(), loopLine(id, operator))).as("step 8: over")
                .containsExactly(List.of(), List.of());
            assertThat(loopItems(name)).as("step 8: nothing to attend to").isZero();
        } finally {
            while (!cleanUp.isEmpty()) {
                cleanUp.pop().run();
            }
        }
    }

    /** @return the server's read line of a storage root it refuses to write directly, none for none */
    private static List<String> loopLine(int serverId, AccessContext operator) {
        return McpCalls.readLinesNamed(HostModel.MODEL_ID, serverId, operator, LoopDirectIo.READ_LOOPS);
    }

    /** @return how many items the attention list holds of such a root on the server of that name */
    private static long loopItems(String name) {
        List<AttentionItem> items = new ArrayList<>();
        HostAttention.storageInTrouble(items);
        return items.stream().filter(item -> CoolingWorld.say(item.title())
            .equals("Apps on " + name + " that write a lot can be stopped for memory")).count();
    }

    /** @return the server's read lines of its processor boost, as the record's read says them */
    private static List<String> boostLine(int serverId, AccessContext operator) {
        return McpCalls.readLinesNamed(HostModel.MODEL_ID, serverId, operator, ProcessorBoost.READ_BOOST);
    }

    /** @return the server's read line of its graphics cards' speed, as the record's read says it */
    private static List<String> speedLine(int serverId, AccessContext operator) {
        return McpCalls.readLinesNamed(HostModel.MODEL_ID, serverId, operator, CardSpeed.READ_SPEED);
    }

    /**
     * One machine: the files of one of its kernel's places in a folder of the test, mounted over that place in a user
     * namespace for every script it runs, with the privileged helper as the installer writes it; each call of one of
     * its arms kept.
     */
    private static final class Machine implements HostShell {

        final List<String> calls = new CopyOnWriteArrayList<>();
        private final Path folder;
        private final String place;
        private final String part;
        private final Pattern call;
        private final Path helper;
        private final HostShell local;

        /**
         * @param place the kernel's place the folder is mounted over
         * @param part  the minute's script part that reads it
         * @param verb  the helper's arm whose calls are kept
         * @param files each file below the place and what it holds
         */
        Machine(Path dir, String place, String part, PrivilegedHelper.Verb verb, Map<String, String> files,
                HostShell local) throws IOException {
            this.folder = Files.createDirectories(dir.resolve("place"));
            this.place = place;
            this.part = part;
            this.call = Pattern.compile(Pattern.quote(PrivilegedHelper.PATH) + "' " + verb.token()
                + "((?: '[^']*')*)");
            this.helper = dir.resolve("hohenheim-helper");
            this.local = local;
            for (Map.Entry<String, String> file : files.entrySet()) {
                Path path = this.folder.resolve(file.getKey());
                Files.createDirectories(path.getParent());
                Files.writeString(path, file.getValue().isEmpty() ? "" : file.getValue() + "\n");
            }
            this.helperVersion(PrivilegedHelper.VERSION);
        }

        /** Installs the helper as the installer writes it, saying {@code version}. */
        void helperVersion(int version) throws IOException {
            Files.writeString(this.helper, HostFixtures.helperFor(this.helper.getParent().resolve("volumes")
                .toString()).replace("\nHELPER_VERSION=" + PrivilegedHelper.VERSION + "\n",
                "\nHELPER_VERSION=" + version + "\n").replace("\nBOOST_UNIT_HOME=/etc/systemd/system\n",
                "\nBOOST_UNIT_HOME=" + this.units() + "\n"));
            assertThat(this.helper.toFile().setExecutable(true)).isTrue();
        }

        /** @return where the helper writes its units on this machine */
        Path units() {
            return this.helper.resolveSibling("units");
        }

        /** Makes {@code file} below the place a link to {@code target}, as a device's driver is. */
        void link(String file, String target) throws IOException {
            Path path = this.folder.resolve(file);
            Files.createDirectories(path.getParent());
            Files.deleteIfExists(path);
            Files.createSymbolicLink(path, Path.of(target));
        }

        /** @return what the minute's script part prints on this machine */
        String read() {
            Result read = this.run(this.part, 30);
            assertThat(read.exitCode()).as("the read: " + read.text()).isZero();
            // The shell's text ends where the output does; the minute's next part starts on a line of its own.
            return read.text().endsWith("\n") ? read.text() : read.text() + "\n";
        }

        /** Writes {@code value} to each of the files, as the kernel at a start or a person by hand does. */
        void write(List<String> files, String value) throws IOException {
            for (String file : files) {
                Files.writeString(this.folder.resolve(file), value + "\n");
            }
        }

        /** Writes what the device's runtime power management says: asleep or not. */
        void sleeps(String device, boolean asleep) throws IOException {
            Files.createDirectories(this.folder.resolve(device + "/power"));
            this.write(List.of(device + "/power/runtime_status"), asleep ? "suspended" : "active");
        }

        /** Puts a pipe nobody writes to in the file's place: whoever opens it waits for ever. */
        void pipe(String file) throws Exception {
            Path path = this.folder.resolve(file);
            Files.deleteIfExists(path);
            assertThat(new ProcessBuilder("mkfifo", path.toString()).start().waitFor()).isZero();
        }

        /** The device wakes, its file holding {@code value} again. */
        void awake(String device, String file, String value) throws IOException {
            Files.deleteIfExists(this.folder.resolve(file));
            this.write(List.of(file), value);
            this.sleeps(device, false);
        }

        /** @return what each of the files holds now */
        List<String> values(List<String> files) {
            return files.stream().map(file -> {
                try {
                    return Files.readString(this.folder.resolve(file)).trim();
                } catch (IOException unreadable) {
                    throw new UncheckedIOException(unreadable);
                }
            }).toList();
        }

        /** @return the helper calls since the last take, and forgets them */
        List<String> take() {
            List<String> taken = List.copyOf(this.calls);
            this.calls.clear();
            return taken;
        }

        @Override
        public Result run(String script, long timeoutSeconds) {
            Matcher found = this.call.matcher(script);
            if (found.find()) {
                this.calls.add(found.group(1).replace("'", "").trim());
            }
            String own = script.replace(PrivilegedHelper.PATH, this.helper.toString());
            return this.local.run("unshare --user --map-root-user --mount --pid --fork --mount-proc bash -c "
                + HostShell.quote("mount --bind " + HostShell.quote(this.folder.toString()) + " " + this.place
                + " && exec bash -c " + HostShell.quote(own)), timeoutSeconds);
        }
    }
}
