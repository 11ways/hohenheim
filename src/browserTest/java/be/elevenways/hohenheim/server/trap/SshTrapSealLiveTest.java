package be.elevenways.hohenheim.server.trap;

import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.security.IpLiterals;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.sftp.server.SshHost;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ChannelExec;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.keyprovider.KeyIdentityProvider;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.apache.sshd.server.SshServer;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openssl.PEMParser;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumSet;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The SSH trap as tools/install-host.sh installs it, in a real systemd with a real firewall: a throwaway container of
 * this machine's Docker. It stays off where Hohenheim does not say the server is a trap; on, a guesser gets in and is
 * written down; and from inside its unit nothing can be started, reached, read or written that is not its own.
 *
 * AIDEV-NOTE: the jar is only what the trap needs, so it also proves the trap runs without Zenit, settings or a
 * database. The container's own root is let through where the probe is not, first, so a refusal is the seal's work and
 * no broken network's.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: builds an image once and boots systemd in a container
class SshTrapSealLiveTest {

    private static final Duration WAIT = Duration.ofSeconds(20);

    private static final String DOCKERFILE = """
        FROM eclipse-temurin:25-jre
        RUN apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends \\
            systemd nftables iproute2 sudo >/dev/null && useradd --system --user-group hohenheim
        STOPSIGNAL SIGRTMIN+3
        CMD ["/lib/systemd/systemd"]
        """;

    private static final String CONTROLLER = """
        [Service]
        User=hohenheim
        WorkingDirectory=/opt/hohenheim
        ExecStart=/opt/java/openjdk/bin/java -jar /opt/hohenheim/hohenheim-server.jar
        """;

    @TempDir
    private Path folder;
    private @Nullable String container;

    @AfterEach
    void removeTheContainer() {
        if (this.container != null) {
            Subprocess.of("docker", "rm", "-f", "-v", this.container).run();
        }
    }

    @Test
    void theInstalledTrapStaysSealedAndOpensOnlyWhereHohenheimSaysSo() throws Exception {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(Path.of(DockerClient.DEFAULT_SOCKET)),
            "Docker socket not present");
        this.boot();

        // 1. Hohenheim does not say this server is a trap: installed, off, and said why.
        ProcessOutcome refused = this.tries("bash /root/install-host.sh --ssh-trap on 2>&1");
        assertThat(refused.succeeded()).as("step 1: refused").isFalse();
        assertThat(refused.stdout().text()).as("step 1: in words").contains("this server is no trap")
            .contains("stays off");
        assertThat(this.tries("systemctl start hohenheim-trap").succeeded())
            .as("step 1: nor does it start by hand").isFalse();
        assertThat(this.state()).as("step 1: neither runs nor will at a boot").isEqualTo("inactive disabled");

        // 2. It says so, but this server's own SSH holds the port: nothing is pushed aside.
        this.inside("printf 'trap-door 1\\nport 22\\nown 198.51.100.0/24\\nend\\n' > /opt/hohenheim/answer");
        this.inside("systemd-run -q --unit=own-ssh systemd-socket-activate -l 22 /bin/cat"
            + " && until ss -Hltn 'sport = :22' | grep -q .; do sleep 0.1; done");
        assertThat(this.tries("bash /root/install-host.sh --ssh-trap on 2>&1").stdout().text())
            .as("step 2: the port is taken").contains("something listens on port 22 already");
        this.inside("systemctl stop own-ssh");

        // 3. On: a guesser gets in and hears a pretend server, and the spool is Hohenheim's to read, not to write.
        assertThat(this.inside("bash /root/install-host.sh --ssh-trap on")).contains("listens on port 22");
        assertThat(this.state()).isEqualTo("active enabled");
        String address = this.docker("inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}",
            this.container);
        String gateway = this.docker("inspect", "-f", "{{range .NetworkSettings.Networks}}{{.Gateway}}{{end}}",
            this.container);
        try (ServerSocket outside = new ServerSocket(0, 5, InetAddress.getByName(gateway))) {
            assertThat(this.guesses(address, "id; wget http://" + gateway + ":" + outside.getLocalPort() + "/x"))
                .as("step 3: answered from memory").startsWith("uid=0(root)").contains("saved");
            assertThat(this.inside("runuser -u hohenheim -- cat /var/lib/hohenheim-trap/spool/trap-*.jsonl"))
                .as("step 3: written down").contains("\"kind\":\"signed_in\"").contains("\"want\":\"fetch\"");
            assertThat(this.tries("runuser -u hohenheim -- touch /var/lib/hohenheim-trap/spool/x").succeeded())
                .as("step 3: only the trap writes there").isFalse();

            // 4. The way outside is open for the container's root, so what stops the trap is its seal.
            this.inside("bash -c 'echo > /dev/tcp/" + gateway + "/" + outside.getLocalPort() + "'");
            outside.setSoTimeout((int) WAIT.toMillis());
            outside.accept().close();

            // 5. The real attempts, in the trap's own unit, as its user, with the trap's command line.
            String tried = this.probe(gateway, outside.getLocalPort(), "");
            assertThat(tried).as("step 5: its spool is its own").contains("write its own spool: DONE");
            assertThat(tried.lines().filter(line -> line.endsWith(": DONE")))
                .as("step 5: and that is all it can do").containsExactly("write its own spool: DONE");
            assertThat(tried).as("step 5: the kernel refuses the call that connects")
                .containsPattern("connect outside: refused: .*Operation not permitted")
                .containsPattern("connect here: refused: .*Operation not permitted");

            // 6. Were that call let through, the firewall still drops it, on loopback too.
            String second = this.probe(gateway, outside.getLocalPort(),
                "SystemCallFilter=\nSystemCallFilter=@system-service\n");
            assertThat(second).as("step 6: nothing answers").containsPattern("connect outside: refused: .*timed out")
                .containsPattern("connect here: refused: .*timed out").doesNotContain("send a datagram: DONE");
            assertThat(this.inside("nft list table inet sshtrap")).as("step 6: dropped by the trap's own rule")
                .containsPattern("counter packets [1-9]");
            outside.setSoTimeout(200);
            assertThat(catchThrowable(outside::accept)).as("step 6: nobody ever came")
                .isInstanceOf(SocketTimeoutException.class);
        }

        // 7. Off again, and off it stays; what it wrote is kept.
        this.inside("bash /root/install-host.sh --ssh-trap off");
        assertThat(this.state()).isEqualTo("inactive disabled");
        assertThat(this.inside("ls /var/lib/hohenheim-trap/spool")).as("step 7: the spool stays").contains("trap-");
    }

    /** Runs the probe in the trap's place, its unit changed by {@code more}, and answers what came of its tries. */
    private @NonNull String probe(@NonNull String outside, int port, @NonNull String more) throws Exception {
        String unit = this.inside("systemctl cat hohenheim-trap | sed -n 's/^ExecStart=//p' | head -n 1");
        String command = unit.replace(TrapMain.class.getName(), TrapSealProbe.class.getName())
            .replace("/door /state /spool", "/door /state /spool " + outside + " " + port);
        assertThat(command).as("the trap's own command line").isNotEqualTo(unit);
        this.inside("mkdir -p /etc/systemd/system/hohenheim-trap.service.d"
            + " && printf '%s' '[Service]\nExecStart=\nExecStart=" + command.strip() + "\n" + more
            + "' > /etc/systemd/system/hohenheim-trap.service.d/probe.conf"
            + " && systemctl daemon-reload && rm -f /var/lib/hohenheim-trap/spool/probe.txt"
            + " && systemctl reset-failed hohenheim-trap; systemctl restart hohenheim-trap");
        Now.Deadline deadline = Now.deadline(WAIT);
        while (true) {
            String report = this.tries("cat /var/lib/hohenheim-trap/spool/probe.txt").stdout().text();
            if (report.endsWith("done\n")) {
                return report;
            }
            assertThat(deadline.remainingNanos()).as("the probe ends; so far: %s, journal: %s", report,
                this.tries("journalctl -u hohenheim-trap -n 30 -o cat").stdout().text()).isPositive();
            Pace.sleep(Duration.ofMillis(100));
        }
    }

    /** @return what the line answered, once a password was let in */
    private @NonNull String guesses(@NonNull String address, @NonNull String line) throws IOException {
        SshClient client = SshClient.setUpDefaultClient();
        client.setKeyIdentityProvider(KeyIdentityProvider.EMPTY_KEYS_PROVIDER);
        client.setServerKeyVerifier((session, from, key) -> true);
        client.start();
        try {
            for (int i = 1; i <= 5; i++) {
                try (ClientSession session = client.connect("root", address, 22).verify(WAIT).getSession()) {
                    session.addPasswordIdentity("p" + i);
                    if (catchThrowable(() -> session.auth().verify(WAIT)) != null) {
                        continue;
                    }
                    ByteArrayOutputStream said = new ByteArrayOutputStream();
                    try (ChannelExec exec = session.createExecChannel(line)) {
                        exec.setOut(said);
                        exec.setErr(said);
                        exec.open().verify(WAIT);
                        exec.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), WAIT);
                    }
                    return said.toString(StandardCharsets.UTF_8);
                }
            }
            throw new AssertionError("not let in after five tries");
        } finally {
            client.stop();
        }
    }

    private @NonNull String state() {
        return this.tries("echo $(systemctl is-active hohenheim-trap) $(systemctl is-enabled hohenheim-trap)")
            .stdout().text().trim();
    }

    // --- the machine ---

    /** Boots systemd in a container holding the installer, the trap's jar and a controller's unit that never runs. */
    private void boot() throws Exception {
        String image = "hohenheim-trap-seal:" + DigestAlgorithm.SHA_256.hex(
            DOCKERFILE.getBytes(StandardCharsets.UTF_8)).substring(0, 16);
        if (!Subprocess.of("docker", "image", "inspect", image).run().succeeded()) {
            Subprocess.of("docker", "build", "-q", "-t", image, "-").stdin(DOCKERFILE.getBytes(StandardCharsets.UTF_8))
                .timeout(Duration.ofMinutes(5)).runChecked();
        }
        this.container = this.docker("run", "-d", "--privileged", "--cgroupns=private", "--tmpfs", "/run", "--tmpfs",
            "/tmp", "--name", "hh-trap-" + UUID.randomUUID().toString().substring(0, 8), image);
        Path jar = this.jar();
        Path unit = Files.writeString(this.folder.resolve("hohenheim.service"), CONTROLLER);
        this.inside("mkdir -p /opt/hohenheim && until systemctl is-system-running 2>/dev/null | grep -qE"
            + " 'running|degraded'; do sleep 0.1; done");
        this.docker("cp", jar.toString(), this.container + ":/opt/hohenheim/hohenheim-server.jar");
        this.docker("cp", unit.toString(), this.container + ":/etc/systemd/system/hohenheim.service");
        this.docker("cp", HostFixtures.INSTALLER.toAbsolutePath().toString(),
            this.container + ":/root/install-host.sh");
        this.inside("chmod 0644 /opt/hohenheim/hohenheim-server.jar && systemctl daemon-reload");
    }

    private @NonNull String docker(@NonNull String... arguments) throws IOException {
        String[] command = Stream.concat(Stream.of("docker"), Stream.of(arguments)).toArray(String[]::new);
        ProcessOutcome outcome = Subprocess.of(List.of(command)).timeout(Duration.ofMinutes(2)).runChecked();
        assertThat(outcome.succeeded()).as("docker %s: %s", arguments[0], outcome.failureText()).isTrue();
        return outcome.stdout().text().trim();
    }

    private @NonNull ProcessOutcome tries(@NonNull String script) {
        return Subprocess.of("docker", "exec", this.container, "bash", "-c", script).timeout(Duration.ofMinutes(1))
            .run();
    }

    private @NonNull String inside(@NonNull String script) {
        ProcessOutcome outcome = this.tries(script);
        assertThat(outcome.succeeded()).as("%s -> %s%s", script, outcome.stdout().text(), outcome.failureText())
            .isTrue();
        return outcome.stdout().text();
    }

    /** @return a jar of what the trap needs and nothing else, its main the stand-in for Hohenheim's command line */
    private @NonNull Path jar() throws IOException, URISyntaxException {
        Set<Path> whole = new LinkedHashSet<>();
        for (Class<?> each : new Class<?>[] {SshHost.class, IpRanges.class, Blast.class, DigestAlgorithm.class,
            SshServer.class, SecurityUtils.class, BouncyCastleProvider.class, PEMParser.class, LoggerFactory.class,
            NonNull.class}) {
            whole.add(place(each));
        }
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, TrapSealProbe.class.getName());
        Path file = this.folder.resolve("trap.jar");
        Set<String> written = new HashSet<>(Set.of("META-INF/MANIFEST.MF"));
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(file), manifest)) {
            for (Class<?> own : new Class<?>[] {TrapMain.class, TrapSealProbe.class}) {
                Path root = place(own);
                try (Stream<Path> files = Files.list(root.resolve(own.getPackageName().replace('.', '/')))) {
                    for (Path each : files.collect(Collectors.toList())) {
                        write(out, written, root.relativize(each).toString(), Files.readAllBytes(each));
                    }
                }
            }
            String literals = IpLiterals.class.getName().replace('.', '/') + ".class";
            write(out, written, literals, Files.readAllBytes(place(IpLiterals.class).resolve(literals)));
            for (Path each : whole) {
                try (JarFile jar = new JarFile(each.toFile())) {
                    for (Enumeration<JarEntry> entries = jar.entries(); entries.hasMoreElements();) {
                        JarEntry entry = entries.nextElement();
                        // Without the signatures of a jar whose files stand in another one now.
                        if (!entry.isDirectory() && !entry.getName().matches("META-INF/[^/]*\\.(SF|RSA|DSA)")) {
                            write(out, written, entry.getName(), jar.getInputStream(entry).readAllBytes());
                        }
                    }
                }
            }
        }
        return file;
    }

    private static @NonNull Path place(@NonNull Class<?> of) throws URISyntaxException {
        return Path.of(of.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static void write(@NonNull JarOutputStream out, @NonNull Set<String> written, @NonNull String name,
                              byte @NonNull [] bytes) throws IOException {
        if (written.add(name)) {
            out.putNextEntry(new JarEntry(name));
            ((OutputStream) out).write(bytes);
            out.closeEntry();
        }
    }
}
