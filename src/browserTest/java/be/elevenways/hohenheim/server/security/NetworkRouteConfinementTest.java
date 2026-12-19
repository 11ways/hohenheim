package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.server.network.OwnNetworkState;
import be.elevenways.hohenheim.test.host.HostFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A network's way out keeps one rule of each kind on its machine however often and however many at once apply it,
 * through the privileged helper's network-route arm and through the root shell's own form of it: run for real, in bash
 * and sh, beside NetBird's two rules as the owner's server holds them.
 *
 * AIDEV-NOTE: each run is a sandbox of its own (user, network, mount and pid namespaces, sysfs mounted again so the
 * bridge made inside is the one the arm finds, a /run of its own for the table's lock), so the rules read back are the
 * kernel's. A read of the rules that fails is an {@code ip} in an overlay over /usr/sbin, first on the helper's PATH,
 * failing {@code rule show} alone, as an interrupted dump or as the server's did, printing the rules and then dying of
 * SIGPIPE, and running a copy of the real one for everything else.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class NetworkRouteConfinementTest {

    private static final int REFUSED = 77;
    private static final String BRIDGE = "habcdefghijklmn";
    private static final int TABLE = 20001;
    private static final String OWN = "10.10.0.1";
    private static final String UDP = "from " + OWN + " ipproto udp dport 53";
    private static final String TCP = "from " + OWN + " ipproto tcp dport 53";
    private static final List<String> KINDS = List.of("from all iif " + BRIDGE, UDP, TCP);
    private static final String RULES = "--- rules";
    private static final String NETBIRD = "(?m)^105:\\s+from all lookup main suppress_prefixlength 0[ \\t]*\\n"
        + "110:\\s+not from all fwmark 0x1bd00 lookup 7120[ \\t]*$";
    private static final String INTERRUPTED = "interrupted";
    private static final String SIGPIPE = "sigpipe";

    /**
     * The owner's server's rules of network 20001 on 2026-12-19, the bridge renamed: eleven copies left by applies
     * whose read of the rules died of SIGPIPE, some in front of NetBird's rules and some behind.
     */
    private static final String OWNER_STATE = String.join(" && ", "\"$d/real-ip\" rule add pref 97 " + UDP
        + " lookup " + TABLE, "\"$d/real-ip\" rule add pref 98 " + UDP + " lookup " + TABLE, "\"$d/real-ip\" rule add"
        + " pref 99 " + UDP + " lookup " + TABLE, "\"$d/real-ip\" rule add pref 100 iif " + BRIDGE + " lookup " + TABLE,
        "\"$d/real-ip\" rule add pref 101 " + UDP + " lookup " + TABLE, "\"$d/real-ip\" rule add pref 102 " + TCP
        + " lookup " + TABLE, "\"$d/real-ip\" rule add pref 103 " + TCP + " lookup " + TABLE, "\"$d/real-ip\" rule add"
        + " pref 104 " + TCP + " lookup " + TABLE, "\"$d/real-ip\" rule add pref 32763 " + TCP + " lookup " + TABLE,
        "\"$d/real-ip\" rule add pref 32764 " + UDP + " lookup " + TABLE, "\"$d/real-ip\" rule add pref 32765 iif "
        + BRIDGE + " lookup " + TABLE);

    /** The sandbox the class note describes: its folder, then the commands; the machine's rules printed after them. */
    private static final String SANDBOX = """
        d="$1"; shift
        mount -t sysfs none /sys || exit 90
        mount -t tmpfs none /run || exit 95
        cp "$(command -v ip)" "$d/real-ip" || exit 91
        if [ -n "${FAILING_READ:-}" ]; then
            mount -t overlay overlay -o "lowerdir=$d/fakes:/usr/sbin" /usr/sbin || exit 92
        fi
        "$d/real-ip" link add "$BRIDGE" type bridge && "$d/real-ip" link set "$BRIDGE" up \\
            && "$d/real-ip" addr add 10.10.0.1/24 dev "$BRIDGE" || exit 93
        "$d/real-ip" rule add pref 105 lookup main suppress_prefixlength 0 || exit 94
        "$d/real-ip" rule add pref 110 not fwmark 0x1bd00 lookup 7120 || exit 94
        bash -c "$1"
        status=$?
        echo '--- rules'
        "$d/real-ip" rule show
        exit $status
        """;

    @TempDir
    static Path root;

    private Path helper;

    private Path routeScript;

    @BeforeEach
    void writeScripts() throws IOException {
        this.helper = root.resolve("hohenheim-helper");
        Files.writeString(this.helper, HostFixtures.helperFor(root.toString()));
        this.routeScript = root.resolve("route.sh");
        Files.writeString(this.routeScript, OwnNetworkState.routeScript(BRIDGE, TABLE, "10.10.0.2", OWN,
            "10.10.0.0/24") + "\n");
    }

    @Test
    void eachApplyLeavesOneRuleOfEachKindAndTakesAwayTheCopiesAnEarlierOneLeft() throws IOException {
        String arm = "bash " + this.helper + " network-route " + BRIDGE + " " + TABLE + " 10.10.0.2 " + OWN
            + " 10.10.0.0/24";
        String shell = "PATH=/usr/sbin:/usr/bin:/sbin:/bin sh " + this.routeScript;
        String copies = "for i in 1 2 3; do \"$d/real-ip\" rule add " + UDP + " lookup " + TABLE + "; \"$d/real-ip\""
            + " rule add " + TCP + " lookup " + TABLE + "; done; \"$d/real-ip\" rule add iif " + BRIDGE + " lookup "
            + TABLE + "; \"$d/real-ip\" rule add " + UDP + " lookup 20002";
        String eachOnce = "\"$d/real-ip\" rule add iif " + BRIDGE + " lookup " + TABLE + " && \"$d/real-ip\" rule add "
            + UDP + " lookup " + TABLE + " && \"$d/real-ip\" rule add " + TCP + " lookup " + TABLE;
        for (boolean throughHelper : List.of(true, false)) {
            String form = throughHelper ? arm : shell;
            String which = throughHelper ? "the helper's arm" : "the root shell's form";
            String atOnce = form + " & a=$!; " + form + " & b=$!; wait $a && wait $b";

            // 1. Applied twice beside NetBird's rules (105 and 110): one rule of each kind.
            Run twice = run(form + " && " + form, "");
            assertThat(twice.exit()).as("step 1: %s applies twice (%s)", which, twice.stderr()).isZero();
            for (String kind : KINDS) {
                assertThat(twice.count(kind, TABLE)).as("step 1: %s leaves one '%s'", which, kind).isEqualTo(1);
            }
            assertThat(twice.rules()).as("step 1: NetBird's rules stand").containsPattern(NETBIRD);

            // 2. Three copies of each rule by its port and one of the bridge's left by earlier applies: the next one
            //    takes them away down to one, and the same selector of another table is no rule of this network's.
            Run cleaned = run(form + " && " + copies + " && " + form, "");
            assertThat(cleaned.exit()).as("step 2: %s applies over the copies (%s)", which, cleaned.stderr())
                .isZero();
            for (String kind : KINDS) {
                assertThat(cleaned.count(kind, TABLE)).as("step 2: %s leaves one '%s'", which, kind).isEqualTo(1);
            }
            assertThat(cleaned.count(UDP, 20002)).as("step 2: %s leaves another table's rule", which).isEqualTo(1);

            // 3. A read of the rules that fails writes none: it is no answer that there are none.
            Run unread = run(form, INTERRUPTED);
            assertThat(unread.exit()).as("step 3: %s fails (%s)", which, unread.stderr()).isNotZero();
            for (String kind : KINDS) {
                assertThat(unread.count(kind, TABLE)).as("step 3: %s writes no '%s'", which, kind).isZero();
            }
            if (throughHelper) {
                assertThat(unread.exit()).as("step 3: the arm refuses").isEqualTo(REFUSED);
                assertThat(unread.stderr()).as("step 3: in words")
                    .contains("the rules of this machine could not be read, so none was written");
            }

            // 4. The owner's server's eleven rules: one of each kind stays, the first copy, the one in force (97 udp,
            //    100 iif, 102 tcp, in front of NetBird's); NetBird's two stand; the sweep judges the state before as
            //    not held and the state after as held.
            Run owner = run(OWNER_STATE, "");
            assertThat(OwnNetworkState.routeHolds(owner.rules(), BRIDGE, TABLE, OWN))
                .as("step 4: the owner's rules do not hold (%s)", owner.stderr()).isFalse();
            Run reduced = run(OWNER_STATE + " && " + form, "");
            assertThat(reduced.exit()).as("step 4: %s applies over the owner's rules (%s)", which, reduced.stderr())
                .isZero();
            assertThat(reduced.rules()).as("step 4: %s keeps the first copy of each kind", which)
                .containsPattern("(?m)^97:\\s+" + UDP + " lookup " + TABLE + "[ \\t]*$")
                .containsPattern("(?m)^100:\\s+from all iif " + BRIDGE + " lookup " + TABLE + "[ \\t]*$")
                .containsPattern("(?m)^102:\\s+" + TCP + " lookup " + TABLE + "[ \\t]*$").containsPattern(NETBIRD);
            assertThat(OwnNetworkState.routeHolds(reduced.rules(), BRIDGE, TABLE, OWN))
                .as("step 4: %s leaves rules that hold", which).isTrue();

            // 5. Two applies at once (two members starting), over none and over two copies of each: the table's lock
            //    leaves one of each, never two and never none.
            for (String before : List.of("true", eachOnce + " && " + eachOnce)) {
                Run together = run(before + " && { " + atOnce + "; }", "");
                assertThat(together.exit()).as("step 5: %s applies twice at once (%s)", which, together.stderr())
                    .isZero();
                for (String kind : KINDS) {
                    assertThat(together.count(kind, TABLE)).as("step 5: %s at once over '%s' leaves one '%s'", which,
                        before, kind).isEqualTo(1);
                }
            }

            // 6. The cause of the owner's copies: a read whose ip printed the rules and then died of SIGPIPE, as an
            //    early-exiting reader made it, is a failed read, never "none of them": nothing is added.
            Run piped = run(eachOnce + " && " + form, SIGPIPE);
            assertThat(piped.exit()).as("step 6: %s fails (%s)", which, piped.stderr()).isNotZero();
            for (String kind : KINDS) {
                assertThat(piped.count(kind, TABLE)).as("step 6: %s adds no '%s'", which, kind).isEqualTo(1);
            }
        }
    }

    /**
     * @param failingRead how {@code ip rule show} fails: empty for not at all, {@link #INTERRUPTED} or {@link #SIGPIPE}
     * @return the commands' exit, words and the machine's rules after them, in a sandbox of their own
     */
    private static Run run(String commands, String failingRead) throws IOException {
        Path dir = Files.createTempDirectory(root, "sandbox-");
        Path fakes = Files.createDirectories(dir.resolve("fakes"));
        Path ip = fakes.resolve("ip");
        String failing = SIGPIPE.equals(failingRead)
            ? "{ " + dir.resolve("real-ip") + " rule show; kill -PIPE $$; }"
            : "{ echo 'Dump was interrupted and may be inconsistent.' >&2; exit 1; }";
        Files.writeString(ip, "#!/bin/sh\n[ \"$1 $2\" = \"rule show\" ] && " + failing + "\nexec "
            + dir.resolve("real-ip") + " \"$@\"\n");
        ip.toFile().setExecutable(true);
        Path sandbox = dir.resolve("sandbox.sh");
        Files.writeString(sandbox, SANDBOX);
        List<String> argv = List.of("env", "BRIDGE=" + BRIDGE, "FAILING_READ=" + failingRead,
            "unshare", "--user", "--map-root-user", "--net", "--mount", "--pid", "--fork", "--mount-proc", "bash",
            sandbox.toString(), dir.toString(), "d=" + dir + "; " + commands);
        NftRunner.Result result = NftRunner.Result.of(argv, null, 30);
        int at = result.stdout().lastIndexOf(RULES);
        return new Run(result.exitCode(), result.stderr(), at < 0 ? "" : result.stdout().substring(at));
    }

    /** One sandbox's run. */
    private record Run(int exit, String stderr, String rules) {

        /** @return how many of the machine's rules are {@code selector} looking up {@code table} */
        long count(String selector, int table) {
            String wanted = selector + " lookup " + table;
            return this.rules.lines().map(line -> line.replaceAll("\\s+", " ").trim())
                .filter(line -> line.matches("\\d+: " + Pattern.quote(wanted))).count();
        }
    }
}
