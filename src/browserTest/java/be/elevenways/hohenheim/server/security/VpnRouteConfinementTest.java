package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.test.host.HostFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The privileged helper's vpn-route arm takes only its own shapes, turns forwarding on only once the client came up and
 * only scoped to the ranges, and puts every machine back as it found it: run for real, the helper body the installer
 * writes, in bash.
 *
 * AIDEV-NOTE: the refused shapes run as VolumeShareConfinementTest runs volume-share (an unprivileged user namespace):
 * no machine here has a client of Hohenheim's, so a well-shaped up goes as far as the client's checks, which proves
 * every shape before them was accepted. The journeys run in a sandbox of their own: user, mount, pid and network
 * namespaces, /etc an overlay with tmpfs over what root owns in it, /usr/bin with fakes of netbird, systemctl and
 * apt-get above it (each noting its call), tmpfs /run and /var/lib; nft and the forwarding switch are the sandbox's own
 * network namespace's, so the table and the forwarding they leave are read for real.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class VpnRouteConfinementTest {

    private static final int REFUSED = 77;
    private static final int USAGE = 64;
    private static final String MANAGEMENT = "https://vpn.example.test:33073";
    private static final String RANGES = "192.168.77.0/24";
    private static final String KEY = "A616097E-FCF0-48FA-9354-CA4A61142761\n";

    /** The fingerprint of the first key of the two test key files, the one key of vpn-route-one-key.asc. */
    private static final String TEST_FINGERPRINT = "9913274436CCA2E8DD13B772C587282CC59DE8CA";

    /** Runs the helper inside the sandbox the class note describes: sandbox dir, then bash's own arguments. */
    private static final String SANDBOX = """
        d="$1"; shift
        mount -t overlay overlay -o "lowerdir=/etc,upperdir=$d/etc,workdir=$d/work" /etc || exit 90
        mount -t overlay overlay -o "lowerdir=$d/fakes:/usr/bin" /usr/bin || exit 91
        mount -t tmpfs none /run || exit 92
        for dir in /etc/systemd/system /etc/apt /etc/sysctl.d; do
            if [ -d "$dir" ]; then mount -t tmpfs none "$dir" || exit 93; fi
        done
        mkdir -p /etc/apt/keyrings /etc/apt/sources.list.d /etc/systemd/system
        mount -t tmpfs none /var/lib || exit 94
        printf '%s\\n' "${FORWARDING:-0}" > /proc/sys/net/ipv4/ip_forward
        bash "$@"
        status=$?
        {
            echo "forwarding $(cat /proc/sys/net/ipv4/ip_forward)"
            nft list ruleset
            ls /etc/systemd/system/hohenheim-vpn-route.service /etc/hohenheim/vpn-route/installed 2>/dev/null
        } > "$d/after"
        exit $status
        """;

    @TempDir
    static Path root;

    private Path helper;

    @BeforeEach
    void writeHelper() throws IOException {
        this.helper = root.resolve("hohenheim-helper");
        Files.writeString(this.helper, HostFixtures.helperFor(root.toString()));
    }

    /** @return per call: what it is, its arguments after the verb, its stdin, the exit and the words it ends in */
    static Stream<Arguments> calls() {
        String peer = "hohenheim-kumulus";
        return Stream.of(
            Arguments.of("a well-shaped up meets the client checks", List.of("up", MANAGEMENT, peer, RANGES), KEY,
                REFUSED, "the NetBird client"),
            Arguments.of("several ranges are a shape too", List.of("up", MANAGEMENT, peer, RANGES + ",10.47.0.0/16"),
                KEY, REFUSED, "the NetBird client"),
            Arguments.of("a plain http address", List.of("up", "http://10.47.1.99:18181", peer, RANGES), KEY,
                REFUSED, "is not an https management address"),
            Arguments.of("an address carrying a command", List.of("up", "https://x;rm", peer, RANGES), KEY, REFUSED,
                "is not an https management address"),
            Arguments.of("an address with a path", List.of("up", MANAGEMENT + "/api", peer, RANGES), KEY, REFUSED,
                "is not an https management address"),
            Arguments.of("a peer name with capitals", List.of("up", MANAGEMENT, "Kumulus", RANGES), KEY, REFUSED,
                "is not a plain peer name"),
            Arguments.of("a peer name that is an option", List.of("up", MANAGEMENT, "--hostname", RANGES), KEY,
                REFUSED, "is not a plain peer name"),
            Arguments.of("a peer name past 63 characters", List.of("up", MANAGEMENT, "h" + "x".repeat(63), RANGES),
                KEY, REFUSED, "is not a plain peer name"),
            Arguments.of("a range wider than /8", List.of("up", MANAGEMENT, peer, "10.0.0.0/7"), KEY, REFUSED,
                "is not an IPv4 block of /8 to /32"),
            Arguments.of("a range past 255", List.of("up", MANAGEMENT, peer, "10.300.0.0/16"), KEY, REFUSED,
                "is not an IPv4 block"),
            Arguments.of("a range carrying a command", List.of("up", MANAGEMENT, peer, RANGES + ";reboot"), KEY,
                REFUSED, "is not an IPv4 block"),
            Arguments.of("a range list carrying a brace", List.of("up", MANAGEMENT, peer, RANGES + "} accept"), KEY,
                REFUSED, "is not an IPv4 block"),
            Arguments.of("no setup key on stdin", List.of("up", MANAGEMENT, peer, RANGES), "", REFUSED,
                "no setup key on stdin"),
            Arguments.of("a setup key carrying a command", List.of("up", MANAGEMENT, peer, RANGES), "A616;reboot\n",
                REFUSED, "no setup key on stdin"),
            Arguments.of("ranges of their own carrying a command", List.of("ranges", RANGES + ";reboot"), "",
                REFUSED, "is not an IPv4 block"),
            Arguments.of("an up without its ranges", List.of("up", MANAGEMENT, peer), KEY, USAGE, "usage:"),
            Arguments.of("a down with an argument", List.of("down", "now"), "", USAGE, "usage:"),
            Arguments.of("another action", List.of("install"), "", USAGE, "usage:"),
            Arguments.of("no action", List.of(), "", USAGE, "usage:"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("calls")
    void everyCallIsJudgedByItsShape(String shape, List<String> args, String stdin, int exit, String words) {
        List<String> argv = new ArrayList<>(List.of("unshare", "--user", "--map-root-user", "--pid", "--fork",
            "--mount", "--mount-proc", "bash", this.helper.toString(), "vpn-route"));
        argv.addAll(args);
        NftRunner.Result result = NftRunner.Result.of(argv, stdin, 20);
        assertThat(result.exitCode()).as(shape + " (" + result.stderr().trim() + ")").isEqualTo(exit);
        assertThat(result.stderr()).as(shape + " says so").contains(words);
    }

    @Test
    void forwardingIsTurnedOnOnlyOnceTheClientCameUpAndOnlyToTheRangesThenPutBack() throws IOException {
        // 1. An up on a machine that did not forward: the client comes up first, then the table scopes forwarding to
        //    the ranges from the client's interface (dropping all else), the boot unit is written, forwarding is on.
        Sandbox box = new Sandbox("up-down", true);
        Sandbox.Run up = box.run("0", "", "bash " + this.helper + " vpn-route up " + MANAGEMENT + " hohenheim-k "
            + RANGES + ",10.47.0.0/16 <<< '" + KEY.strip() + "'");
        assertThat(up.exit()).as("step 1: up (" + up.stderr() + ")").isZero();
        assertThat(up.after()).as("step 1: forwarding on, scoped, kept across a restart")
            .contains("forwarding 1", "table ip hohenheim_vpn_route",
                "type filter hook prerouting priority mangle; policy accept;",
                "iifname \"wt0\" ip daddr { 10.47.0.0/16, 100.64.0.0/10, 192.168.77.0/24 } accept",
                "iifname \"wt0\" drop", "type filter hook forward priority filter - 5; policy drop;",
                "ct state established,related accept", "/etc/systemd/system/hohenheim-vpn-route.service");
        assertThat(box.calls()).as("step 1: the client came up before the unit was enabled").containsSubsequence(
            "netbird up --management-url " + MANAGEMENT + " --setup-key-file /etc/hohenheim/vpn-route/setup-key"
                + " --hostname hohenheim-k --interface-name wt0",
            "systemctl enable --quiet hohenheim-vpn-route.service");

        // 2. Up, rescoped, then down: the table follows the new ranges alone; down puts forwarding back off, takes the
        //    table and the unit away, and removes the client, its repository and the mark that Hohenheim installed it.
        Sandbox again = new Sandbox("rescope-down", true);
        Sandbox.Run rescoped = again.run("0", "", "bash " + this.helper + " vpn-route up " + MANAGEMENT
            + " hohenheim-k " + RANGES + " <<< '" + KEY.strip() + "' && bash " + this.helper
            + " vpn-route ranges 10.1.0.0/16 && nft list ruleset && bash " + this.helper + " vpn-route down");
        assertThat(rescoped.exit()).as("step 2: up, ranges, down (" + rescoped.stderr() + ")").isZero();
        assertThat(rescoped.stdout()).as("step 2: rescoped to the new range alone")
            .contains("ip daddr { 10.1.0.0/16, 100.64.0.0/10 } accept").doesNotContain("192.168.77.0/24");
        assertThat(rescoped.after()).as("step 2: as found").contains("forwarding 0")
            .doesNotContain("hohenheim_vpn_route", "hohenheim-vpn-route.service", "/installed");
        assertThat(again.calls()).as("step 2: the client removed").contains("apt-get purge -y -q -o "
            + "DPkg::Lock::Timeout=120 netbird");

        // 3. A machine that already forwarded keeps forwarding everything else (policy accept) while the client's
        //    interface reaches the ranges alone, and down leaves forwarding on as it was found.
        Sandbox forwarding = new Sandbox("forwarding", true);
        Sandbox.Run kept = forwarding.run("1", "", "bash " + this.helper + " vpn-route up " + MANAGEMENT
            + " hohenheim-k " + RANGES + " <<< '" + KEY.strip() + "' && nft list ruleset && bash " + this.helper
            + " vpn-route down");
        assertThat(kept.exit()).as("step 3: (" + kept.stderr() + ")").isZero();
        assertThat(kept.stdout()).as("step 3: the VPN's interface scoped, everything else as it was")
            .contains("iifname \"wt0\" ip daddr { 100.64.0.0/10, 192.168.77.0/24 } accept", "iifname \"wt0\" drop")
            .doesNotContain("chain forward", "policy drop;");
        assertThat(kept.after()).as("step 3: forwarding as found").contains("forwarding 1")
            .doesNotContain("hohenheim_vpn_route");
    }

    @Test
    void aFailedUpOrRemovalLeavesTheMachineAsItWasFound() throws IOException {
        // 1. A client that does not come up is taken down again; forwarding, the table and the unit were never touched.
        Sandbox box = new Sandbox("failed-up", true);
        Sandbox.Run up = box.run("0", "FAKE_UP=1", "bash " + this.helper + " vpn-route up " + MANAGEMENT
            + " hohenheim-k " + RANGES + " <<< '" + KEY.strip() + "'");
        assertThat(up.exit()).as("step 1: refused").isEqualTo(REFUSED);
        assertThat(up.stderr()).as("step 1: said").contains("the NetBird client did not come up");
        assertThat(up.after()).as("step 1: nothing left").contains("forwarding 0")
            .doesNotContain("hohenheim_vpn_route", "hohenheim-vpn-route.service");
        assertThat(box.calls()).as("step 1: taken down after the failed up").endsWith("netbird down");

        // 2. A removal that fails still puts forwarding back and takes the scope away first, and says so; the mark
        //    stays, so the next down removes the client.
        Sandbox purge = new Sandbox("failed-purge", true);
        Sandbox.Run down = purge.run("0", "FAKE_PURGE=1", "bash " + this.helper + " vpn-route up " + MANAGEMENT
            + " hohenheim-k " + RANGES + " <<< '" + KEY.strip() + "' && bash " + this.helper + " vpn-route down");
        assertThat(down.exit()).as("step 2: refused").isEqualTo(REFUSED);
        assertThat(down.stderr()).as("step 2: said").contains("the NetBird client could not be removed");
        assertThat(down.after()).as("step 2: forwarding and scope as found, the mark kept").contains("forwarding 0",
            "/installed").doesNotContain("hohenheim_vpn_route", "hohenheim-vpn-route.service");

        // 3. A client Hohenheim did not install is never enrolled, and a down leaves it installed.
        Sandbox foreign = new Sandbox("foreign", false);
        Sandbox.Run refused = foreign.run("0", "", "bash " + this.helper + " vpn-route up " + MANAGEMENT
            + " hohenheim-k " + RANGES + " <<< '" + KEY.strip() + "'; bash " + this.helper + " vpn-route down");
        assertThat(refused.stderr()).as("step 3: refused").contains("was not installed by Hohenheim");
        assertThat(foreign.calls()).as("step 3: the client never touched").noneMatch(call ->
            call.startsWith("netbird") || call.startsWith("apt-get"));
    }

    @Test
    void onlyThePinnedKeyAloneIsTrusted() throws IOException {
        String function = HostFixtures.helperText().lines().dropWhile(line -> !line.equals("netbird_key() {"))
            .takeWhile(line -> !line.equals("}")).reduce("", (body, line) -> body + line + "\n") + "}\n";
        for (String file : List.of("vpn-route-one-key.asc", "vpn-route-two-keys.asc")) {
            Path key = root.resolve(file);
            try (InputStream source = Objects.requireNonNull(getClass().getResourceAsStream(file), file)) {
                Files.write(key, source.readAllBytes());
            }
        }
        Path out = root.resolve("keyring.asc");
        String script = "set -u\nNETBIRD_FINGERPRINT=" + TEST_FINGERPRINT + "\nNETBIRD_SAID=\n" + function
            + "if netbird_key \"$1\" \"$2\"; then echo trusted; else echo \"refused: $NETBIRD_SAID\"; fi\n";
        Path runner = root.resolve("key-check.sh");
        Files.writeString(runner, script);

        // 1. A file holding a second key beside the pinned one is refused and nothing is written.
        NftRunner.Result two = NftRunner.Result.of(List.of("bash", runner.toString(),
            root.resolve("vpn-route-two-keys.asc").toString(), out.toString()), null, 20);
        assertThat(two.stdout()).as("step 1: " + two.stderr()).contains("refused: the key served as NetBird's is not "
            + "NetBird's pinned key alone (2 primary keys");
        assertThat(Files.exists(out)).as("step 1: nothing written").isFalse();

        // 2. The pinned key alone is trusted, and only it is written.
        NftRunner.Result one = NftRunner.Result.of(List.of("bash", runner.toString(),
            root.resolve("vpn-route-one-key.asc").toString(), out.toString()), null, 20);
        assertThat(one.stdout()).as("step 2: " + one.stderr()).contains("trusted");
        assertThat(Files.readString(out)).as("step 2: one key written").startsWith("-----BEGIN PGP PUBLIC KEY BLOCK");
    }

    /** One sandbox: its overlay's upper /etc, its fakes, and the calls they noted. */
    private final class Sandbox {

        private final Path dir;

        Sandbox(String name, boolean installedByHohenheim) throws IOException {
            this.dir = root.resolve("sandbox-" + name);
            Files.createDirectories(this.dir.resolve("etc/hohenheim/vpn-route"));
            Files.createDirectories(this.dir.resolve("work"));
            Path fakes = Files.createDirectories(this.dir.resolve("fakes"));
            if (installedByHohenheim) {
                Files.writeString(this.dir.resolve("etc/hohenheim/vpn-route/installed"), "");
            }
            for (String program : List.of("netbird", "systemctl", "apt-get")) {
                Path fake = fakes.resolve(program);
                Files.writeString(fake, "#!/bin/sh\necho \"" + program + " $*\" >> " + this.dir.resolve("calls")
                    + "\ncase \"" + program + " $1\" in\n"
                    + "    'netbird up') exit \"${FAKE_UP:-0}\" ;;\n"
                    + "    'apt-get purge') exit \"${FAKE_PURGE:-0}\" ;;\n"
                    + "esac\nexit 0\n");
                fake.toFile().setExecutable(true);
            }
            Files.writeString(this.dir.resolve("sandbox.sh"), SANDBOX);
        }

        /** @return what the commands did, with the sandbox's state read after them */
        Run run(String forwarding, String env, String commands) throws IOException {
            List<String> argv = new ArrayList<>(List.of("env", "FORWARDING=" + forwarding));
            if (!env.isEmpty()) {
                argv.add(env);
            }
            argv.addAll(List.of("unshare", "--user", "--map-root-user", "--net", "--mount", "--pid", "--fork",
                "--mount-proc", "bash", this.dir.resolve("sandbox.sh").toString(), this.dir.toString(), "-c",
                commands));
            NftRunner.Result result = NftRunner.Result.of(argv, null, 30);
            Path after = this.dir.resolve("after");
            return new Run(result.exitCode(), result.stdout(), result.stderr(),
                Files.exists(after) ? Files.readString(after) : "");
        }

        /** @return the calls the fakes noted, in order */
        List<String> calls() throws IOException {
            Path calls = this.dir.resolve("calls");
            return Files.exists(calls) ? Files.readAllLines(calls, StandardCharsets.UTF_8) : List.of();
        }

        record Run(int exit, String stdout, String stderr, String after) {
        }
    }
}
