package be.elevenways.hohenheim.server.speed;

import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.protoblast.server.process.RunningProcess;
import be.elevenways.constateur.Launcher;
import be.elevenways.constateur.PinnedRuntime;
import be.elevenways.constateur.ReferenceTable;
import be.elevenways.constateur.StandInBench;
import be.elevenways.constateur.Workload;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The stand-in measuring program every speed journey measures with: Constateur's real command, protocol and result
 * file over stand-in workloads (StandInBench), packed as the real download, its machine described by a control file.
 *
 * AIDEV-NOTE: the launcher runs StandInBench on this test JVM's own classpath and java, so a forked Hohenheim on the
 * same machine (ForkedHohenheim) measures with the very archive this JVM packed. It starts through the real
 * launcher's text (Constateur's Launcher, the pinned flags, every variable the runtime reads removed), so the flags
 * a stand-in run reports are the ones the real download's launcher decides. The class path rides a jar's manifest:
 * the JDK reads no arguments of a process whose command line is past a page (4 KiB), which left the flags unknown.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SpeedStandIn {

    private SpeedStandIn() {
    }

    /**
     * @return the stand-in download: a launcher running StandInBench on this test's classpath, packed as the real;
     *         its mode file makes it print a line that is no JSON first (noise), end without a word (silent) or hand
     *         the program an option it refuses (usage)
     */
    public static @NonNull Path pack(@NonNull Path work, @NonNull Path control, @NonNull Path mode) throws Exception {
        Path folder = Files.createDirectories(work.resolve("pack").resolve(Launcher.FOLDER));
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Files.writeString(folder.resolve("bench"), "#!/bin/sh\ncase \"$(cat " + HostShell.quote(mode.toString())
            + " 2>/dev/null)\" in\n  noise) echo 'this line is no JSON' ;;\n  silent) exit 0 ;;\n"
            + "  usage) set -- \"$@\" --no-such-option ;;\nesac\nexec \"$(dirname \"$0\")/launch\" \"$@\"\n");
        List<String> options = new ArrayList<>(PinnedRuntime.FLAGS);
        options.add("-D" + StandInBench.CONTROL + "=" + HostShell.quote(control.toString()));
        Path classPath = folder.resolve("class-path.jar");
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        List<String> entries = new ArrayList<>();
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            entries.add(Path.of(entry).toUri().toString());
        }
        manifest.getMainAttributes().put(Attributes.Name.CLASS_PATH, String.join(" ", entries));
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(classPath), manifest)) {
            jar.flush();
        }
        Files.writeString(folder.resolve("launch"), Launcher.unix(HostShell.quote(java.toString()), options,
            HostShell.quote(classPath.toString()), StandInBench.class.getName()));
        Path archive = work.resolve("stand-in.tar.gz");
        HostShell.Result packed = HostShell.local().run("chmod 755 " + HostShell.quote(folder.resolve("bench")
            .toString()) + " " + HostShell.quote(folder.resolve("launch").toString()) + " && tar -czf "
            + HostShell.quote(archive.toString()) + " -C " + HostShell.quote(work.resolve("pack").toString())
            + " " + Launcher.FOLDER);
        assertThat(packed.ok()).as("the stand-in download is packed: " + packed.text()).isTrue();
        return archive;
    }

    /** @return the download of a packed stand-in, as SpeedProgram.SOURCE hands it: a fresh copy per unpack */
    public static SpeedProgram.@NonNull Source source(@NonNull Path archive) throws IOException {
        String sum = SpeedProgram.sha256(archive);
        return new SpeedProgram.Source() {
            @Override
            public String sha256() {
                return sum;
            }

            @Override
            public Path copy() throws IOException {
                Path copy = Files.createTempFile("stand-in-", ".tar.gz");
                Files.copy(archive, copy, StandardCopyOption.REPLACE_EXISTING);
                return copy;
            }
        };
    }

    /** @return the stand-in's reference: 500 for each of its workloads, as StandInBench measures against */
    public static @NonNull ReferenceTable reference() {
        Map<String, Double> values = new LinkedHashMap<>();
        for (Workload workload : List.of(Workload.ONE_CORE_COMPRESS, Workload.ALL_CORES_COMPRESS,
                Workload.MEMORY_LATENCY_ONE, Workload.DISK_SEQUENTIAL_READ, Workload.SAFE_WRITES_SYNCED)) {
            values.put(workload.key(), 500.0);
        }
        return new ReferenceTable(new ReferenceTable.Identity("stand-in", true), Workload.SET_VERSION,
            "a stand-in machine", values, List.of(), List.of());
    }

    /** Describes the stand-in machine of the next runs (StandInBench's control file). */
    public static void control(@NonNull Path control, @NonNull Map<String, String> values) throws IOException {
        StringBuilder text = new StringBuilder();
        values.forEach((key, value) -> text.append(key).append('=').append(value).append('\n'));
        Files.writeString(control, text.toString());
    }

    /**
     * @return shells whose every snippet runs in an environment that sets each variable the pinned runtime reads, as
     *         a service unit's JAVA_TOOL_OPTIONS does (seen live: it made every server measured through Hohenheim
     *         incomparable); the download's launcher must leave the program's flags as they are
     */
    public static HostShell.@NonNull Shells withJavaOptions(HostShell.@NonNull Shells real) {
        StringBuilder exports = new StringBuilder("export");
        for (PinnedRuntime.StartVariable variable : PinnedRuntime.StartVariable.values()) {
            exports.append(' ').append(variable.key()).append('=').append(HostShell.quote(switch (variable) {
                case JAVA_TOOL_OPTIONS -> "-Xms128m -XX:MaxMetaspaceSize=256m";
                case JDK_JAVA_OPTIONS -> "-Xmx768m";
                case _JAVA_OPTIONS -> "-Xmx300m";
                case JDK_AOT_VM_OPTIONS -> "-Xmx2g";
                case _JAVA_LAUNCHER_DEBUG -> "1";
            }));
        }
        String prefix = exports + "; ";
        return server -> {
            HostShell shell = real.of(server);
            return new HostShell() {
                @Override
                public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
                    return shell.run(prefix + script, timeoutSeconds);
                }

                @Override
                public @NonNull Result runReading(@NonNull String script, @NonNull OutputStream sink, long maxBytes,
                                                  long timeoutSeconds) {
                    return shell.runReading(prefix + script, sink, maxBytes, timeoutSeconds);
                }

                @Override
                public @NonNull Result runFeeding(@NonNull String script, @NonNull InputStream source,
                                                  long timeoutSeconds) {
                    return shell.runFeeding(prefix + script, source, timeoutSeconds);
                }

                @Override
                public @NonNull Result runGiving(@NonNull String script, @NonNull String input, long timeoutSeconds) {
                    return shell.runGiving(prefix + script, input, timeoutSeconds);
                }

                @Override
                public @Nullable RunningProcess start(@NonNull String script, @NonNull Duration timeout) {
                    return shell.start(prefix + script, timeout);
                }

                @Override
                public @Nullable RunningProcess startFollowed(@NonNull String script, @NonNull Duration timeout,
                                                              @NonNull Duration stopGrace) {
                    return shell.startFollowed(prefix + script, timeout, stopGrace);
                }

                @Override
                public boolean elevated() {
                    return shell.elevated();
                }

                @Override
                public @NonNull String machine() {
                    return shell.machine();
                }
            };
        };
    }
}
