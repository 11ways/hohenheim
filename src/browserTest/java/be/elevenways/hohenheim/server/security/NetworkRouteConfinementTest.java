package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.server.network.OwnNetworkState;
import be.elevenways.hohenheim.test.host.HostFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A network's way out keeps one rule of each kind on its machine, each in front of every foreign rule, however often
 * and however many at once apply it, through the privileged helper's network-route arm and through the root shell's
 * own form of it: run for real, in bash and sh, beside NetBird's two rules as the owner's server holds them.
 * AIDEV-NOTE: each run is a sandbox of its own (user, network, mount and pid namespaces, sysfs mounted again so the
 * bridge made inside is the one the arm finds, a /run of its own for the table's lock), so the rules read back are the
 * kernel's. A read of the rules that fails is an {@code ip} in an overlay over /usr/sbin, first on the helper's PATH,
 * failing {@code rule show} alone, as an interrupted dump or as the server's did, printing the rules and then dying of
 * SIGPIPE, and running a copy of the real one for everything else; or recording each rule it adds or deletes with the
 * machine's rules right after it, so a move is seen to add before it deletes and no kind ever to be absent.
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
    private static final String BRIDGE2 = "habcdefghijklmo";
    private static final int TABLE2 = 20002;
    private static final String OWN2 = "10.10.1.1";
    private static final List<String> KINDS2 = List.of("from all iif " + BRIDGE2, "from " + OWN2
        + " ipproto udp dport 53", "from " + OWN2 + " ipproto tcp dport 53");
    private static final String RULES = "--- rules";
    private static final String NETBIRD = "(?m)^105:\\s+from all lookup main suppress_prefixlength 0[ \\t]*\\n"
        + "110:\\s+not from all fwmark 0x1bd00 lookup 7120[ \\t]*$";
    private static final String INTERRUPTED = "interrupted";
    private static final String SIGPIPE = "sigpipe";
    private static final String RECORDED = "recorded";
    private static final String CALLS = "calls";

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
        "$d/real-ip" link add "$BRIDGE2" type bridge && "$d/real-ip" link set "$BRIDGE2" up \\
            && "$d/real-ip" addr add 10.10.1.1/24 dev "$BRIDGE2" || exit 93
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

    private Path routeScript2;

    @BeforeEach
    void writeScripts() throws IOException {
        this.helper = root.resolve("hohenheim-helper");
        Files.writeString(this.helper, HostFixtures.helperFor(root.toString()));
        this.routeScript = root.resolve("route.sh");
        Files.writeString(this.routeScript, OwnNetworkState.routeScript(BRIDGE, TABLE, "10.10.0.2", OWN,
            "10.10.0.0/24", "10.10.0.2", List.of()) + "\n");
        this.routeScript2 = root.resolve("route2.sh");
        Files.writeString(this.routeScript2, OwnNetworkState.routeScript(BRIDGE2, TABLE2, "10.10.1.2", OWN2,
            "10.10.1.0/24", "10.10.1.2", List.of()) + "\n");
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

    /** (a) Rules written before NetBird's, behind them: each moves in front, added before it is deleted. */
    @ParameterizedTest(name = "through the helper: {0}")
    @ValueSource(booleans = {true, false})
    void rulesBehindAForeignRuleMoveInFrontAndNoKindIsEverAbsent(boolean throughHelper) throws IOException {
        String behind = at(32763, TCP, TABLE) + " && " + at(32764, UDP, TABLE) + " && " + at(32765, "iif " + BRIDGE,
            TABLE);

        // 1. The state wg-quick's priorities and NetBird's left (ours at 32763-32765, NetBird's at 105 and 110) is not
        //    held: the sweep applies again.
        Run before = run(behind, "");
        assertThat(OwnNetworkState.routeHolds(before.rules(), BRIDGE, TABLE, OWN)).as("step 1: behind is not held (%s)",
            before.stderr()).isFalse();

        // 2. One apply: one of each kind, each in front of NetBird's 105, NetBird's two standing as they were.
        Run moved = run(behind + " && " + form(throughHelper, 1), RECORDED);
        assertThat(moved.exit()).as("step 2: the apply succeeds (%s)", moved.stderr()).isZero();
        for (String kind : KINDS) {
            assertThat(moved.count(kind, TABLE)).as("step 2: one '%s'", kind).isEqualTo(1);
            assertThat(moved.pref(kind, TABLE)).as("step 2: '%s' in front of NetBird's", kind).isBetween(1L, 104L);
        }
        assertThat(moved.rules()).as("step 2: NetBird's rules stand").containsPattern(NETBIRD);
        assertThat(OwnNetworkState.routeHolds(moved.rules(), BRIDGE, TABLE, OWN)).as("step 2: held").isTrue();

        // 3. Each kind was added in front before it was deleted behind, and after every add and delete each kind was
        //    listed at least once: no moment without the rule.
        List<String> selectors = List.of("iif " + BRIDGE, UDP, TCP);
        List<Integer> old = List.of(32765, 32764, 32763);
        for (int kind = 0; kind < 3; kind++) {
            String rule = selectors.get(kind) + " lookup " + TABLE;
            int added = moved.calls().indexOf("+ rule add pref " + moved.pref(KINDS.get(kind), TABLE) + " " + rule
                + "\n");
            int deleted = moved.calls().indexOf("+ rule del pref " + old.get(kind) + " " + rule + "\n");
            assertThat(List.of(added >= 0, deleted > added)).as("step 3: '%s' added, then deleted (%s)", rule,
                moved.calls()).containsExactly(true, true);
        }
        List<String> moments = List.of(moved.calls().split("(?m)^(?=\\+ rule )"));
        assertThat(moments).as("step 3: three adds and three deletes").hasSize(6);
        for (String moment : moments) {
            Run listed = new Run(0, "", moment, "");
            for (String kind : KINDS) {
                assertThat(listed.count(kind, TABLE)).as("step 3: '%s' listed after %s", kind, moment.lines()
                    .findFirst().orElse("")).isPositive();
            }
        }
    }

    /** (b) Rules already in front, as the owner's server holds them (97, 100, 102): nothing is added or deleted. */
    @ParameterizedTest(name = "through the helper: {0}")
    @ValueSource(booleans = {true, false})
    void rulesAlreadyInFrontAreLeftAsTheyAre(boolean throughHelper) throws IOException {
        String inFront = at(97, UDP, TABLE) + " && " + at(100, "iif " + BRIDGE, TABLE) + " && " + at(102, TCP, TABLE);

        // 1. The apply succeeds without one add or delete; the machine's rules read the same as before it.
        Run before = run(inFront, "");
        Run after = run(inFront + " && " + form(throughHelper, 1), RECORDED);
        assertThat(after.exit()).as("step 1: the apply succeeds (%s)", after.stderr()).isZero();
        assertThat(after.calls()).as("step 1: no rule added or deleted").isEmpty();
        assertThat(after.rules()).as("step 1: the rules as they were").isEqualTo(before.rules());
        assertThat(OwnNetworkState.routeHolds(after.rules(), BRIDGE, TABLE, OWN)).as("step 1: held").isTrue();
    }

    /** (c) A foreign rule written in front of ours later (at 50): the next apply moves ours in front of it. */
    @ParameterizedTest(name = "through the helper: {0}")
    @ValueSource(booleans = {true, false})
    void aForeignRuleWrittenInFrontLaterIsOvertakenByTheNextApply(boolean throughHelper) throws IOException {
        String form = form(throughHelper, 1);
        String foreign = "\"$d/real-ip\" rule add pref 50 from 192.168.50.0/24 lookup 7120";

        // 1. Applied, then the foreign rule written at 50: ours stand behind it, not held.
        Run overtaken = run(form + " && " + foreign, "");
        assertThat(OwnNetworkState.routeHolds(overtaken.rules(), BRIDGE, TABLE, OWN))
            .as("step 1: behind the rule at 50 is not held (%s)", overtaken.stderr()).isFalse();

        // 2. The next apply: one of each, each in front of 50; the rule at 50 and NetBird's stand.
        Run again = run(form + " && " + foreign + " && " + form, "");
        assertThat(again.exit()).as("step 2: the apply succeeds (%s)", again.stderr()).isZero();
        for (String kind : KINDS) {
            assertThat(again.count(kind, TABLE)).as("step 2: one '%s'", kind).isEqualTo(1);
            assertThat(again.pref(kind, TABLE)).as("step 2: '%s' in front of 50", kind).isBetween(1L, 49L);
        }
        assertThat(again.rules()).as("step 2: the foreign rules stand")
            .containsPattern("(?m)^50:\\s+from 192\\.168\\.50\\.0/24 lookup 7120[ \\t]*$").containsPattern(NETBIRD);
        assertThat(OwnNetworkState.routeHolds(again.rules(), BRIDGE, TABLE, OWN)).as("step 2: held").isTrue();
    }

    /** (d) Two networks applied over and over: their rules keep the places the first applies gave them. */
    @ParameterizedTest(name = "through the helper: {0}")
    @ValueSource(booleans = {true, false})
    void twoNetworksKeepTheirPlacesAcrossApplies(boolean throughHelper) throws IOException {
        String both = form(throughHelper, 1) + " && " + form(throughHelper, 2);

        // 1. Each network applied once, and each three times over in turn: the same rules at the same priorities,
        //    both networks held, all six in front of NetBird's.
        Run once = run(both, "");
        Run thrice = run(both + " && " + form(throughHelper, 2) + " && " + both + " && " + both, "");
        assertThat(List.of(once.exit(), thrice.exit())).as("step 1: the applies succeed (%s)", thrice.stderr())
            .containsExactly(0, 0);
        assertThat(thrice.rules()).as("step 1: the same places").isEqualTo(once.rules());
        assertThat(List.of(OwnNetworkState.routeHolds(thrice.rules(), BRIDGE, TABLE, OWN),
                OwnNetworkState.routeHolds(thrice.rules(), BRIDGE2, TABLE2, OWN2)))
            .as("step 1: both held (%s)", thrice.rules()).containsExactly(true, true);
        for (String kind : KINDS2) {
            assertThat(thrice.pref(kind, TABLE2)).as("step 1: '%s' in front of NetBird's", kind).isBetween(1L, 104L);
        }
    }

    /** (e) A foreign rule at priority 1 leaves no room in front: refused in words, no rule changed. */
    @ParameterizedTest(name = "through the helper: {0}")
    @ValueSource(booleans = {true, false})
    void noRoomInFrontRefusesInWordsAndChangesNoRule(boolean throughHelper) throws IOException {
        String crowded = "\"$d/real-ip\" rule add pref 1 from 192.168.1.0/24 lookup 7120 && " + at(32765, "iif "
            + BRIDGE, TABLE);

        // 1. The apply fails naming the rule at 1; the machine's rules read the same as before it; not held.
        Run before = run(crowded, "");
        Run refused = run(crowded + " && " + form(throughHelper, 1), "");
        assertThat(refused.exit()).as("step 1: refused").isEqualTo(throughHelper ? REFUSED : 1);
        assertThat(refused.stderr()).as("step 1: in words").contains("no priority is free in front of the rule"
            + " '1: from 192.168.1.0/24 lookup 7120', so the rules of " + BRIDGE + " stay as they were");
        assertThat(refused.rules()).as("step 1: no rule changed").isEqualTo(before.rules());
        assertThat(OwnNetworkState.routeHolds(refused.rules(), BRIDGE, TABLE, OWN)).as("step 1: not held").isFalse();
    }

    /** (f) Two networks, both behind NetBird's, applied at once: both end in front with one rule of each kind. */
    @ParameterizedTest(name = "through the helper: {0}")
    @ValueSource(booleans = {true, false})
    void twoNetworksApplyingAtOnceBothEndInFront(boolean throughHelper) throws IOException {
        String behind = at(32763, TCP, TABLE) + " && " + at(32764, UDP, TABLE) + " && " + at(32765, "iif " + BRIDGE,
            TABLE) + " && " + at(32760, "from " + OWN2 + " ipproto tcp dport 53", TABLE2) + " && " + at(32761, "from "
            + OWN2 + " ipproto udp dport 53", TABLE2) + " && " + at(32762, "iif " + BRIDGE2, TABLE2);

        // 1. Both at once: each held, one of each kind, all in front of NetBird's.
        Run together = run(behind + " && { " + form(throughHelper, 1) + " & a=$!; " + form(throughHelper, 2)
            + " & b=$!; wait $a && wait $b; }", "");
        assertThat(together.exit()).as("step 1: both succeed (%s)", together.stderr()).isZero();
        assertThat(List.of(OwnNetworkState.routeHolds(together.rules(), BRIDGE, TABLE, OWN),
                OwnNetworkState.routeHolds(together.rules(), BRIDGE2, TABLE2, OWN2)))
            .as("step 1: both held (%s)", together.rules()).containsExactly(true, true);
        for (int kind = 0; kind < 3; kind++) {
            assertThat(List.of(together.pref(KINDS.get(kind), TABLE) < 105, together.pref(KINDS2.get(kind), TABLE2)
                < 105)).as("step 1: kind %s of both in front", kind).containsExactly(true, true);
        }
    }

    /** @return the command applying network 1 or 2 through the helper's arm or the root shell's form */
    private String form(boolean throughHelper, int network) {
        if (throughHelper) {
            return network == 1
                ? "bash " + this.helper + " network-route " + BRIDGE + " " + TABLE + " 10.10.0.2 " + OWN + " 10.10.0.0/24"
                : "bash " + this.helper + " network-route " + BRIDGE2 + " " + TABLE2 + " 10.10.1.2 " + OWN2
                    + " 10.10.1.0/24";
        }
        return "PATH=/usr/sbin:/usr/bin:/sbin:/bin sh " + (network == 1 ? this.routeScript : this.routeScript2);
    }

    /** @return the command writing a rule at a priority of its own, as another program's apply once did */
    private static String at(int pref, String selector, int table) {
        return "\"$d/real-ip\" rule add pref " + pref + " " + selector + " lookup " + table;
    }

    /**
     * @param failingRead how {@code ip rule show} fails: empty for not at all, {@link #INTERRUPTED} or {@link #SIGPIPE};
     *                    {@link #RECORDED} for not at all, each add and delete recorded
     * @return the commands' exit, words and the machine's rules after them, in a sandbox of their own
     */
    private static Run run(String commands, String failingRead) throws IOException {
        Path dir = Files.createTempDirectory(root, "sandbox-");
        Path fakes = Files.createDirectories(dir.resolve("fakes"));
        Path ip = fakes.resolve("ip");
        Path real = dir.resolve("real-ip");
        if (RECORDED.equals(failingRead)) {
            Files.writeString(ip, "#!/bin/sh\n" + real + " \"$@\"; s=$?\ncase \"$1 $2\" in \"rule add\"|\"rule del\")"
                + " { echo \"+ $*\"; " + real + " rule show; } >> " + dir.resolve(CALLS) + ";; esac\nexit $s\n");
        } else {
            String failing = SIGPIPE.equals(failingRead)
                ? "{ " + real + " rule show; kill -PIPE $$; }"
                : "{ echo 'Dump was interrupted and may be inconsistent.' >&2; exit 1; }";
            Files.writeString(ip, "#!/bin/sh\n[ \"$1 $2\" = \"rule show\" ] && " + failing + "\nexec " + real
                + " \"$@\"\n");
        }
        ip.toFile().setExecutable(true);
        Path sandbox = dir.resolve("sandbox.sh");
        Files.writeString(sandbox, SANDBOX);
        List<String> argv = List.of("env", "BRIDGE=" + BRIDGE, "BRIDGE2=" + BRIDGE2, "FAILING_READ=" + failingRead,
            "unshare", "--user", "--map-root-user", "--net", "--mount", "--pid", "--fork", "--mount-proc", "bash",
            sandbox.toString(), dir.toString(), "d=" + dir + "; " + commands);
        NftRunner.Result result = NftRunner.Result.of(argv, null, 30);
        int at = result.stdout().lastIndexOf(RULES);
        Path calls = dir.resolve(CALLS);
        return new Run(result.exitCode(), result.stderr(), at < 0 ? "" : result.stdout().substring(at),
            Files.exists(calls) ? Files.readString(calls) : "");
    }

    /** One sandbox's run: its exit, its words, the machine's rules after it, each add and delete where recorded. */
    private record Run(int exit, String stderr, String rules, String calls) {

        /** @return how many of the machine's rules are {@code selector} looking up {@code table} */
        long count(String selector, int table) {
            String wanted = selector + " lookup " + table;
            return this.rules.lines().map(line -> line.replaceAll("\\s+", " ").trim())
                .filter(line -> line.matches("\\d+: " + Pattern.quote(wanted))).count();
        }

        /** @return the priority of the one rule {@code selector} looking up {@code table}, -1 where there is none */
        long pref(String selector, int table) {
            String wanted = selector + " lookup " + table;
            return this.rules.lines().map(line -> line.replaceAll("\\s+", " ").trim())
                .filter(line -> line.matches("\\d+: " + Pattern.quote(wanted)))
                .mapToLong(line -> Long.parseLong(line.substring(0, line.indexOf(':')))).findFirst().orElse(-1);
        }
    }
}
