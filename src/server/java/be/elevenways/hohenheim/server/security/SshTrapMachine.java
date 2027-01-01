package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.cli.HostInstallerCommand;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusClients;
import be.elevenways.hohenheim.server.incus.IncusSftp;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.trap.TrapDoor;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * The machine the SSH trap runs in: a small virtual machine of this server's own Incus, on a bridge that holds nothing
 * else and leads nowhere. It is no app: no record, no console and no page of one, so nobody works in it by mistake.
 *
 * AIDEV-NOTE: it is made in two halves. First on the daemon's ordinary bridge, where it fetches Debian's Java and
 * nothing of ours is in it; then it is stopped, moved to its own bridge for good, and only there gets the trap. The
 * bridge has no address translation, no DHCP and no name server, and {@link NftService#ledToTrap} lets the machine do
 * nothing but answer. Everything goes in and out through the daemon's agent, asked from here: the machine reaches
 * nothing of ours, and what it answers is a stranger's text.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class SshTrapMachine implements SshTrap.Machine {

    private static final String IMAGE = "debian/13";
    private static final String MEMORY = "768MiB";
    private static final String ROOM = "4GiB";
    private static final String RATE = "5Mbit";
    private static final long MEMORY_FREE_KIB = 1_500_000;
    private static final String FOLDER = "/opt/trap";
    private static final String SPOOL = "/var/lib/hohenheim-trap/spool";
    private static final Pattern SPOOL_FILE = Pattern.compile("trap-[0-9]{15}\\.jsonl");
    private static final int MOST_FILES = 2_000;
    private static final long COPIED_AT_ONCE = 32L * 1024 * 1024;
    private static final int ASK_MS = 20_000;
    private static final int INSTALL_MS = 600_000;
    private static final Duration COMES_UP_WITHIN = Duration.ofMinutes(4);

    private static @NonNull IncusClient incus() {
        return IncusClients.local();
    }

    static @NonNull String name() {
        return ControllerScope.handle(ControllerScope.KIND_TRAP, 1);
    }

    /** Who lets Incus's bridges past Docker's rules, written by install-host.sh (docs/host-scripts). */
    private static final Path PAST_DOCKER = Path.of("/usr/local/sbin/incus-docker-forward.sh");

    /** AIDEV-NOTE: "incusbr" is the prefix that script has Docker let through (DOCKER-USER); our own rules are the wall. */
    @Override
    public @NonNull String bridge() {
        return "incusbr" + ControllerIdentity.token();
    }

    @Override
    public @Nullable String refusal() {
        if (!Files.exists(Path.of("/dev/kvm"))) {
            return "why_no_kvm";
        }
        try {
            if (!Files.readString(Path.of("/proc/sys/net/ipv4/ip_forward")).trim().equals("1")) {
                return "why_no_forward";
            }
            // An older script names incusbr0 alone: the trap would stand and every visitor wait for an answer.
            if (Files.exists(Path.of("/sys/class/net/docker0"))
                    && !(Files.isReadable(PAST_DOCKER) && Files.readString(PAST_DOCKER).contains("incusbr+"))) {
                return "why_docker";
            }
            if (ownJar() == null) {
                return "why_no_program";
            }
            if (!IncusClient.found(() -> incus().instance(name(), ASK_MS)) && memoryFree() < MEMORY_FREE_KIB) {
                return "why_no_memory";
            }
        } catch (IOException unreachable) {
            return "why_no_incus";
        }
        return null;
    }

    private static long memoryFree() throws IOException {
        for (String line : Files.readAllLines(Path.of("/proc/meminfo"))) {
            if (line.startsWith("MemAvailable:")) {
                return Long.parseLong(line.replaceAll("[^0-9]", ""));
            }
        }
        throw new IOException("the kernel does not say how much memory is free");
    }

    private static @Nullable Path ownJar() {
        try {
            Path own = Path.of(SshTrapMachine.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return Files.isRegularFile(own) ? own : null;
        } catch (URISyntaxException | RuntimeException unknown) {
            return null;
        }
    }

    @Override
    public @NonNull String program() {
        Path jar = ownJar();
        try {
            return jar == null ? "" : Files.size(jar) + "-" + Files.getLastModifiedTime(jar).toMillis();
        } catch (IOException unread) {
            return "";
        }
    }

    /** A machine that was only half made is taken away again: it may stand on the ordinary bridge still. */
    @Override
    public @NonNull String make(@NonNull TrapDoor door) throws IOException, InterruptedException {
        this.remove();
        try {
            return this.made(door);
        } catch (IOException | InterruptedException | RuntimeException failure) {
            try {
                this.remove();
            } catch (IOException | RuntimeException left) {
                failure.addSuppressed(left);
            }
            throw failure;
        }
    }

    private @NonNull String made(@NonNull TrapDoor door) throws IOException, InterruptedException {
        IncusClient incus = incus();
        incus.createInstance(Map.of(
            "name", name(),
            "type", "virtual-machine",
            "description", "The SSH trap of this server: made, kept and removed by Hohenheim",
            "profiles", List.of("default"),
            "source", Map.of("type", "image", "protocol", "simplestreams", "server", IncusInstanceRuntime.IMAGE_SERVER,
                "alias", IMAGE),
            "config", Map.of("limits.cpu", "1", "limits.memory", MEMORY, "boot.autostart", "false",
                "security.guestapi", "false"),
            "devices", Map.of("root", Map.of("type", "disk", "path", "/", "pool",
                IncusInstanceRuntime.managedPoolNameOf(incus), "size", ROOM))));
        incus.changeState(name(), "start", 60, false);
        this.comesUp();
        this.inside(INSTALL_MS, "for i in $(seq 1 60); do getent hosts deb.debian.org >/dev/null && break; sleep 2; done; "
            + "export DEBIAN_FRONTEND=noninteractive; apt-get -q update && apt-get -q -y dist-upgrade && apt-get -q -y install"
            + " --no-install-recommends openjdk-25-jre-headless nftables iproute2 && apt-get clean && mkdir -p " + FOLDER);
        incus.changeState(name(), "stop", 60, false);

        String machine = this.seal(incus);
        incus.changeState(name(), "start", 60, false);
        this.comesUp();
        this.inside(ASK_MS, "[ \"$(ls /sys/class/net | grep -v lo | wc -l)\" = 1 ]");
        this.fill(door, machine);
        this.inside(INSTALL_MS, "systemctl enable -q systemd-networkd && systemctl restart systemd-networkd && "
            + "bash " + FOLDER + "/install-host.sh --ssh-trap on --ssh-trap-machine " + FOLDER
            + " && rm " + FOLDER + "/install-host.sh");
        if (!this.runs()) {
            throw new IOException("the trap does not run in its machine");
        }
        return machine;
    }

    /** Puts the stopped machine on its own bridge and takes it out of every profile. @return its address there */
    private @NonNull String seal(@NonNull IncusClient incus) throws IOException {
        Map<String, String> config = Map.of("ipv4.address", "auto", "ipv4.nat", "false", "ipv4.dhcp", "false",
            "ipv4.firewall", "false", "ipv6.address", "none", "ipv6.firewall", "false", "dns.mode", "none");
        incus.createNetwork(Map.of("name", this.bridge(), "type", "bridge", "config", config,
            "description", "The SSH trap's own network: nothing else is on it and it leads nowhere"));
        IncusClient.Versioned held = incus.instanceVersioned(name());
        Map<String, Object> body = new LinkedHashMap<>(held.body());
        body.put("profiles", List.of());
        body.put("devices", Map.of(
            "root", Map.of("type", "disk", "path", "/", "pool", IncusInstanceRuntime.managedPoolNameOf(incus), "size", ROOM),
            "eth0", Map.of("type", "nic", "name", "eth0", "network", this.bridge(), "security.mac_filtering", "true",
                "limits.ingress", RATE, "limits.egress", RATE)));
        incus.updateInstance(name(), body, held.etag());
        return this.gateway(incus).replaceAll("\\.[0-9]+/.*$", ".2");
    }

    private @NonNull String gateway(@NonNull IncusClient incus) throws IOException {
        for (Map<String, Object> network : incus.networks()) {
            if (this.bridge().equals(network.get("name")) && network.get("config") instanceof Map<?, ?> config
                    && config.get("ipv4.address") instanceof String address) {
                return address;
            }
        }
        throw new IOException("the trap's network has no address");
    }

    private void fill(@NonNull TrapDoor door, @NonNull String machine) throws IOException {
        String gateway = this.gateway(incus());
        incus().writeFile(name(), "/etc/systemd/network/00-trap.network", "[Match]\nType=ether\n\n[Network]\nAddress="
            + machine + gateway.substring(gateway.indexOf('/')) + "\nGateway=" + gateway.substring(0, gateway.indexOf('/'))
            + "\nDHCP=no\nLinkLocalAddressing=no\nIPv6AcceptRA=no\n", "0644");
        this.writeDoor(door);
        Path jar = ownJar();
        InputStream script = SshTrapMachine.class.getClassLoader().getResourceAsStream(HostInstallerCommand.RESOURCE);
        if (jar == null || script == null) {
            throw new IOException("this Hohenheim runs from no jar that holds the trap");
        }
        Path small = Files.createTempFile("ssh-trap-", ".jar");
        try (IncusSftp sftp = IncusSftp.open(incus(), name(), INSTALL_MS); script) {
            classesAlone(jar, small);
            sftp.write(FOLDER + "/install-host.sh", script, IncusSftp.Change.owned(0, 0, 0755));
            try (InputStream program = Files.newInputStream(small)) {
                sftp.write(FOLDER + "/trap.jar", program, IncusSftp.Change.owned(0, 0, 0644));
            }
        } finally {
            Files.deleteIfExists(small);
        }
    }

    /** Copies the classes of a jar: what the trap runs, without the pages, pictures and scripts that say whose it is. */
    private static void classesAlone(@NonNull Path jar, @NonNull Path small) throws IOException {
        try (ZipFile whole = new ZipFile(jar.toFile()); ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(small))) {
            for (ZipEntry entry : (Iterable<ZipEntry>) whole.stream().map(ZipEntry.class::cast)::iterator) {
                if (entry.getName().endsWith(".class") || (entry.getName().startsWith("META-INF/services/") && !entry.isDirectory())) {
                    out.putNextEntry(new ZipEntry(entry.getName()));
                    try (InputStream in = whole.getInputStream(entry)) {
                        in.transferTo(out);
                    }
                    out.closeEntry();
                }
            }
        }
    }

    private void writeDoor(@NonNull TrapDoor door) throws IOException {
        incus().writeFile(name(), FOLDER + "/door", String.join("\n", door.lines()) + '\n', "0644");
    }

    @Override
    public void tell(@NonNull TrapDoor door) throws IOException {
        this.writeDoor(door);
        this.inside(INSTALL_MS, "systemctl restart hohenheim-trap-door && systemctl restart hohenheim-trap");
    }

    /** One that just started, or is started here, has {@link #COMES_UP_WITHIN}: a restart is no reason to make it anew. */
    @Override
    public boolean answers() throws IOException, InterruptedException {
        IncusClient incus = incus();
        if (!IncusClient.found(() -> incus.instance(name(), ASK_MS))) {
            return false;
        }
        if (!"Running".equals(incus.instanceState(name(), ASK_MS).get("status"))) {
            incus.changeState(name(), "start", 60, false);
        }
        return comesTo(this::runs);
    }

    private boolean runs() throws IOException {
        return incus().execTail(name(), List.of("sh", "-c", "systemctl is-active --quiet hohenheim-trap && "
            + "[ -n \"$(ss -Hltn 'sport = :22')\" ]"), Map.of(), ASK_MS, 1_000).exitCode() == 0;
    }

    private void comesUp() throws IOException, InterruptedException {
        if (!comesTo(() -> incus().execTail(name(), List.of("true"), Map.of(), ASK_MS, 1_000).exitCode() == 0)) {
            throw new IOException("the trap's machine does not come up");
        }
    }

    /** What is asked of the machine itself, through the daemon's agent in it. */
    private interface Asked {
        boolean holds() throws IOException;
    }

    /** @return whether it held within {@link #COMES_UP_WITHIN}: the agent of a machine that starts answers nothing at first */
    private static boolean comesTo(@NonNull Asked asked) throws InterruptedException {
        Now.Deadline deadline = Now.deadline(COMES_UP_WITHIN);
        while (true) {
            try {
                if (asked.holds()) {
                    return true;
                }
            } catch (IOException notYet) {
                Blast.slog("hohenheim.ssh_trap_waits", Map.of("said", String.valueOf(notYet.getMessage())));
            }
            if (deadline.passed()) {
                return false;
            }
            Pace.sleep(Duration.ofSeconds(3));
        }
    }

    private void inside(long within, @NonNull String script) throws IOException {
        IncusClient.ExecResult ran = incus().execTail(name(), List.of("bash", "-c", script), Map.of(), within, 4_000);
        if (ran.exitCode() != 0) {
            throw new IOException("a step in the trap's machine ended with " + ran.exitCode() + ": "
                + StrangerText.shown(ran.output(), 2_000));
        }
    }

    @Override
    public void copy(@NonNull Path folder) throws IOException {
        long room = COPIED_AT_ONCE;
        try (IncusSftp sftp = IncusSftp.open(incus(), name(), ASK_MS)) {
            for (IncusSftp.Named file : sftp.list(SPOOL, MOST_FILES).stream().filter(SshTrapMachine::isSpoolFile)
                    .sorted((a, b) -> a.name().compareTo(b.name())).toList()) {
                Path mine = folder.resolve(file.name());
                long had = Files.exists(mine) ? Files.size(mine) : 0;
                long more = Math.min(file.attributes().size() - had, room);
                if (more <= 0) {
                    continue;
                }
                try (InputStream in = sftp.openRead(SPOOL + '/' + file.name())) {
                    in.skipNBytes(had);
                    Files.write(mine, in.readNBytes((int) more), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                }
                room -= more;
            }
        }
    }

    private static boolean isSpoolFile(IncusSftp.@NonNull Named file) {
        return SPOOL_FILE.matcher(file.name()).matches();
    }

    @Override
    public void forget(@NonNull Path folder, @NonNull String before) throws IOException {
        try (IncusSftp sftp = IncusSftp.open(incus(), name(), ASK_MS)) {
            for (IncusSftp.Named file : sftp.list(SPOOL, MOST_FILES)) {
                Path mine = folder.resolve(isSpoolFile(file) ? file.name() : "none");
                if (isSpoolFile(file) && file.name().compareTo(before) < 0 && Files.exists(mine)
                        && Files.size(mine) >= file.attributes().size()) {
                    sftp.remove(SPOOL + '/' + file.name());
                    Files.delete(mine);
                }
            }
        }
    }

    @Override
    public void remove() throws IOException {
        IncusClient incus = incus();
        if (IncusClient.found(() -> incus.instance(name(), ASK_MS))) {
            if (!"Stopped".equals(incus.instanceState(name(), ASK_MS).get("status"))) {
                incus.changeState(name(), "stop", 30, true);
            }
            incus.deleteInstance(name());
        }
        IncusClient.removed(() -> incus.deleteNetwork(this.bridge()));
    }
}
