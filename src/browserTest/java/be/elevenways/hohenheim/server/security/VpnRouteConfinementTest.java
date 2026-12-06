package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.test.host.HostFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The privileged helper's vpn-route arm takes only its own shapes: a management address, a plain peer name and a setup
 * key on stdin for up, nothing for down, and enrolls nothing while the client is not on the machine.
 *
 * an unprivileged user namespace): a well-shaped up goes as far as the client's own checks (no client on the machine,
 * or one Hohenheim did not install, which no machine here has from the helper), which is the proof that every shape
 * before them was accepted; every other row must stop before them.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class VpnRouteConfinementTest {

    private static final int REFUSED = 77;
    private static final int USAGE = 64;
    private static final String MANAGEMENT = "https://vpn.example.test:33073";
    private static final String KEY = "A616097E-FCF0-48FA-9354-CA4A61142761\n";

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
        return Stream.of(
            Arguments.of("a well-shaped up meets the client checks", List.of("up", MANAGEMENT, "hohenheim-kumulus"),
                KEY, REFUSED, "the NetBird client"),
            Arguments.of("a plain http address of a test VPN is a shape too", List.of("up", "http://10.47.1.99:18181",
                "hohenheim-kumulus"), KEY, REFUSED, "the NetBird client"),
            Arguments.of("an address carrying a command", List.of("up", "https://x;rm", "hohenheim-kumulus"), KEY,
                REFUSED, "is not a management address"),
            Arguments.of("an address with a path", List.of("up", MANAGEMENT + "/api", "hohenheim-kumulus"), KEY,
                REFUSED, "is not a management address"),
            Arguments.of("an address of another scheme", List.of("up", "ftp://vpn.example.test", "hohenheim-kumulus"),
                KEY, REFUSED, "is not a management address"),
            Arguments.of("a peer name with capitals", List.of("up", MANAGEMENT, "Kumulus"), KEY, REFUSED,
                "is not a plain peer name"),
            Arguments.of("a peer name that is an option", List.of("up", MANAGEMENT, "--hostname"), KEY, REFUSED,
                "is not a plain peer name"),
            Arguments.of("a peer name past 63 characters", List.of("up", MANAGEMENT, "h" + "x".repeat(63)), KEY,
                REFUSED, "is not a plain peer name"),
            Arguments.of("no setup key on stdin", List.of("up", MANAGEMENT, "hohenheim-kumulus"), "", REFUSED,
                "no setup key on stdin"),
            Arguments.of("a setup key carrying a command", List.of("up", MANAGEMENT, "hohenheim-kumulus"),
                "A616;reboot\n", REFUSED, "no setup key on stdin"),
            Arguments.of("an up without its name", List.of("up", MANAGEMENT), KEY, USAGE, "usage:"),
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
}
