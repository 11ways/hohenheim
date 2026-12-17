package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.ProcessorBoost;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.traffic.UsageCounting;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.TrafficFixtures;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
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
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static be.elevenways.hohenheim.server.cms.CoolingWorld.machine;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A machine's processor boost walked minute by minute, one row per way a kernel offers it and one for a processor that
 * offers none: the machine's files are a folder of the test mounted over the kernel's own place in a user namespace,
 * read by the minute's own script part and written by the privileged helper's own processor-boost arm.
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
            Machine box = new Machine(root.resolve(row + "-" + tag), files, real.of(null));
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

    /** @return the server's read lines of its processor boost, as the record's read says them */
    private static List<String> boostLine(int serverId, AccessContext operator) {
        return McpCalls.readLinesNamed(HostModel.MODEL_ID, serverId, operator, ProcessorBoost.READ_BOOST);
    }

    /**
     * One machine: its processor's files in a folder of the test, mounted over the kernel's own place in a user
     * namespace for every script it runs, with the privileged helper as the installer writes it; each helper call kept.
     */
    private static final class Machine implements HostShell {

        private static final Pattern CALL = Pattern.compile(Pattern.quote(PrivilegedHelper.PATH)
            + "' " + PrivilegedHelper.Verb.PROCESSOR_BOOST.token() + "((?: '[^']*')*)");

        final List<String> calls = new CopyOnWriteArrayList<>();
        private final Path cpu;
        private final Path helper;
        private final HostShell local;

        Machine(Path dir, Map<String, String> files, HostShell local) throws IOException {
            this.cpu = Files.createDirectories(dir.resolve("cpu"));
            this.helper = dir.resolve("hohenheim-helper");
            this.local = local;
            for (Map.Entry<String, String> file : files.entrySet()) {
                Path path = this.cpu.resolve(file.getKey());
                Files.createDirectories(path.getParent());
                Files.writeString(path, file.getValue().isEmpty() ? "" : file.getValue() + "\n");
            }
            this.helperVersion(PrivilegedHelper.VERSION);
        }

        /** Installs the helper as the installer writes it, saying {@code version}. */
        void helperVersion(int version) throws IOException {
            Files.writeString(this.helper, HostFixtures.helperFor(this.helper.getParent().resolve("volumes")
                .toString()).replace("\nHELPER_VERSION=" + PrivilegedHelper.VERSION + "\n",
                "\nHELPER_VERSION=" + version + "\n"));
            assertThat(this.helper.toFile().setExecutable(true)).isTrue();
        }

        /** @return what the minute's script part prints on this machine */
        String read() {
            Result read = this.run(ProcessorBoost.READ, 30);
            assertThat(read.exitCode()).as("the read: " + read.text()).isZero();
            // The shell's text ends where the output does; the minute's next part starts on a line of its own.
            return read.text().endsWith("\n") ? read.text() : read.text() + "\n";
        }

        /** Writes {@code value} to each of the files, as the kernel at a start or a person by hand does. */
        void write(List<String> files, String value) throws IOException {
            for (String file : files) {
                Files.writeString(this.cpu.resolve(file), value + "\n");
            }
        }

        /** @return what each of the files holds now */
        List<String> values(List<String> files) {
            return files.stream().map(file -> {
                try {
                    return Files.readString(this.cpu.resolve(file)).trim();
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
            Matcher call = CALL.matcher(script);
            if (call.find()) {
                this.calls.add(call.group(1).replace("'", "").trim());
            }
            String own = script.replace(PrivilegedHelper.PATH, this.helper.toString());
            return this.local.run("unshare --user --map-root-user --mount --pid --fork --mount-proc bash -c "
                + HostShell.quote("mount --bind " + HostShell.quote(this.cpu.toString()) + " " + ProcessorBoost.CPU
                + " && exec bash -c " + HostShell.quote(own)), timeoutSeconds);
        }
    }
}
