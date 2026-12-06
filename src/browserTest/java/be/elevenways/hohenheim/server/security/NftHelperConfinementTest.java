package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.ports.ListedPort;
import be.elevenways.hohenheim.ports.PortFrom;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.network.PortReach;
import org.junit.jupiter.api.Test;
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
 * The nft lane reaches root only through the privileged helper's nft verbs, and the helper the
 * installer writes refuses every command outside Hohenheim's own inet and bridge tables.
 *
 * AIDEV-NOTE: the helper script is run for real (bash, its own body cut out of install-host.sh)
 * but never as root: a command it accepts goes on to nft, which then fails for want of
 * privilege. The proof is therefore "refused" (exit 77, before nft) versus "handed to nft".
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
class NftHelperConfinementTest {

    private static final int REFUSED = 77;

    @TempDir
    Path dir;

    @Test
    void everyNftInvocationBecomesAHelperVerb() {

        // 1. A ruleset for nft -f - is the apply verb's stdin, unchanged.
        NftRunner.HelperCall apply = NftRunner.HelperCall.of(List.of("-f", "-"), "add table inet t\n");
        assertThat(apply.verb()).as("step 1: -f - is nft-apply").isEqualTo(PrivilegedHelper.Verb.NFT_APPLY);
        assertThat(apply.args()).as("step 1: no file path ever travels").isEmpty();
        assertThat(apply.stdin()).as("step 1: the ruleset is stdin").isEqualTo("add table inet t\n");

        // 2. An argv command is one stdin line, joined as nft joins its own argv.
        NftRunner.HelperCall element = NftRunner.HelperCall.of(
            List.of("add", "element", "inet", "hohenheim_x", "banned_v4", "{ 1.2.3.4 timeout 5s }"), null);
        assertThat(element.verb()).as("step 2: an argv command is nft-apply").isEqualTo(PrivilegedHelper.Verb.NFT_APPLY);
        assertThat(element.stdin()).as("step 2: as one line")
            .isEqualTo("add element inet hohenheim_x banned_v4 { 1.2.3.4 timeout 5s }\n");

        // 3. A listing is the list verb with the object as its arguments.
        NftRunner.HelperCall list = NftRunner.HelperCall.of(List.of("list", "chain", "inet", "hohenheim_x", "c"), null);
        assertThat(list.verb()).as("step 3: list is nft-list").isEqualTo(PrivilegedHelper.Verb.NFT_LIST);
        assertThat(list.args()).as("step 3: the object").containsExactly("chain", "inet", "hohenheim_x", "c");
        assertThat(list.stdin()).as("step 3: no stdin").isNull();

        // 4. A call naming a bridge table of Hohenheim's own asks a helper that takes that family; Incus's bridge
        //    table and the inet family ask what the verb always asked.
        assertThat(List.of(
                NftRunner.HelperCall.of(List.of("-f", "-"), "add table bridge hohenheim_x\n").minimum(),
                NftRunner.HelperCall.of(List.of("list", "chain", "bridge", "hohenheim_x", "lst_a"), null).minimum(),
                NftRunner.HelperCall.of(List.of("list", "table", "bridge", "incus"), null).minimum(),
                apply.minimum()))
            .as("step 4: the helper each asks")
            .containsExactly(PrivilegedHelper.BRIDGE_TABLES, PrivilegedHelper.BRIDGE_TABLES, 1, 1);
    }

    @Test
    void theHelperAppliesOnlyHohenheimsOwnTables() throws IOException {
        Path helper = helperScript();
        String own = WorkloadNetworkPolicy.TABLE_BASE + "_abc123";
        String bans = NftService.TABLE_BASE + "_abc123";

        // 1. The workload policy's own ruleset shape and a ban element are handed to nft.
        String policy = "add table inet " + own + "\n"
            + "add chain inet " + own + " fwd_x { type filter hook forward priority -10 ; policy accept ; }\n"
            + "flush chain inet " + own + " fwd_x\n"
            + "add rule inet " + own + " fwd_x ct state established,related accept\n"
            + "add rule inet " + own + " fwd_x ip6 saddr fd00::/64 ip6 daddr 2000::/3 tcp dport 443 accept\n"
            + "add set inet " + bans + " banned_v6 { type ipv6_addr ; flags interval, timeout ; }\n"
            + "add element inet " + bans + " banned_v4 { 1.2.3.4 timeout 60s }\n"
            + "delete chain inet " + own + " fwd_x\n"
            + "delete table inet " + own + "\n";
        assertHanded(run(helper, policy, "nft-apply"), "step 1: Hohenheim's own ruleset");

        // 2. Anything outside the namespace, or smuggled past it, is refused before nft runs.
        assertRefused(run(helper, "add table inet filter\n", "nft-apply"), "step 2: a foreign table");
        assertRefused(run(helper, "add table ip " + own + "\n", "nft-apply"), "step 2: another family");
        assertRefused(run(helper, "add rule inet " + own + " c drop ; delete table inet filter\n", "nft-apply"),
            "step 2: a second command after ';'");
        assertRefused(run(helper, "add chain inet " + own + " c { type filter hook input priority 0 ; } ; flush ruleset\n",
            "nft-apply"), "step 2: a second command after a closed brace");
        assertRefused(run(helper, "include \"/etc/shadow\"\n", "nft-apply"), "step 2: an include");
        assertRefused(run(helper, "flush ruleset\n", "nft-apply"), "step 2: the whole ruleset");
        assertRefused(run(helper, "add table inet " + own + "\nadd table inet filter\n", "nft-apply"),
            "step 2: one foreign line refuses the whole ruleset");
        assertRefused(run(helper, "", "nft-apply", "/etc/shadow"), "step 2: a file argument");

        // 3. Listing: our tables and chains, and Incus's bridge table, nothing else.
        assertHanded(run(helper, null, "nft-list", "table", "inet", own), "step 3: our table");
        assertHanded(run(helper, null, "nft-list", "chain", "inet", own, "inp_x"), "step 3: our chain");
        assertHanded(run(helper, null, "nft-list", "table", "bridge", "incus"), "step 3: Incus's bridge table");
        assertRefused(run(helper, null, "nft-list", "table", "inet", "filter"), "step 3: a foreign table");
        assertRefused(run(helper, null, "nft-list", "table", "bridge", "other"), "step 3: another bridge table");
        assertRefused(run(helper, null, "nft-list", "chain", "inet", own, "-o"), "step 3: an option as chain");

        // 4. The flow accounting of a network (sets, chains and rules of both families) and its removal are handed
        //    to nft whole: the reader needs no verb of its own, its listing is step 3's.
        WorkloadNetwork counted = new WorkloadNetwork("hohenheim-app-7-net", "172.31.5.0/24", "172.31.5.1",
            "fd00:31:5::/64");
        assertHanded(run(helper, FlowAccounting.ruleset(own, counted), "nft-apply"), "step 4: the accounting");
        assertHanded(run(helper, FlowAccounting.removal(own, WorkloadNetworkPolicy.chainKey(counted.name())),
            "nft-apply"), "step 4: its removal");

        // 5. Who may reach an app: its prerouting chain in our inet table and its listed chain in our bridge table of
        //    the same name are handed, their listings too; another bridge table is refused. The listed chain is the
        //    ruleset WorkloadNetworkPolicy itself writes, so the helper's one bridge chain shape is bound to it.
        String reach = chain("inet", own, "pre_x", "prerouting priority -150", List.of(
            "ct state established,related accept",
            "fib daddr type local tcp dport 18080 ip saddr 10.47.0.0/16 accept",
            "fib daddr type local tcp dport 18080 ip6 saddr 2001:db8::/32 accept",
            "fib daddr type local tcp dport 18080 drop"));
        assertHanded(run(helper, reach, "nft-apply"), "step 5: the reach chain");
        assertHanded(run(helper, listedRuleset(own), "nft-apply"), "step 5: the listed chain");
        assertHanded(run(helper, "flush chain bridge " + own + " lst_x\ndelete chain bridge " + own + " lst_x\n"
            + "delete table bridge " + own + "\n", "nft-apply"), "step 5: its removal");
        assertRefused(run(helper, "add table bridge filter\n", "nft-apply"), "step 5: a foreign bridge table");
        assertHanded(run(helper, null, "nft-list", "table", "bridge", own), "step 5: our bridge table");
        assertHanded(run(helper, null, "nft-list", "chain", "bridge", own, "lst_x"), "step 5: our bridge chain");
    }

    /**
     * Every bridge chain line that is not the listed chain WorkloadNetworkPolicy writes, and every bridge command it
     * never writes, refused whole before nft reads any of it: no chain of Hohenheim's bridge table may filter another
     * hook, run earlier or later, or drop by default.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("refusedBridgeShapes")
    void aBridgeTableTakesOnlyTheListedChainsShape(String shape, String from, String to) throws IOException {
        String own = WorkloadNetworkPolicy.TABLE_BASE + "_abc123";
        String written = listedRuleset(own);
        assertThat(written).as(shape + ": the written ruleset holds what the row changes").contains(from);
        assertRefused(run(helperScript(), written.replace(from, to), "nft-apply"), shape);
    }

    /** @return per refused shape: its name, and what of the written ruleset it changes into what */
    static Stream<Arguments> refusedBridgeShapes() {
        String spec = "{ type filter hook forward priority -10 ; policy accept ; }";
        String table = "add table bridge " + WorkloadNetworkPolicy.TABLE_BASE + "_abc123\n";
        String chain = " lst_x " + spec + "\n";
        return Stream.of(
            Arguments.of("the prerouting hook", "hook forward", "hook prerouting"),
            Arguments.of("the input hook", "hook forward", "hook input"),
            Arguments.of("the output hook", "hook forward", "hook output"),
            Arguments.of("an earlier priority", "priority -10", "priority -300"),
            Arguments.of("a later priority", "priority -10", "priority 0"),
            Arguments.of("a named priority", "priority -10", "priority filter"),
            Arguments.of("policy drop", "policy accept", "policy drop"),
            Arguments.of("a chain with no hook", chain, " lst_x\n"),
            Arguments.of("a second clause in the chain", "policy accept ; }", "policy accept ; flags offload ; }"),
            Arguments.of("chains declared in the table line", table, table.replace("\n",
                " { chain c { type filter hook prerouting priority -300 ; policy drop ; } }\n")),
            Arguments.of("a set in the bridge table", table, table + table.replace("add table", "add set")
                .replace("\n", " s { type ether_addr ; }\n")),
            Arguments.of("the whole bridge table flushed", table, table + table.replace("add table", "flush table")),
            Arguments.of("an option as the chain's name", chain, " -x " + spec + "\n"),
            Arguments.of("a rule forwarding the frame elsewhere", "ct state new drop", "fwd to eth0"),
            Arguments.of("a rule copying the frame", "ct state new drop", "dup to eth0"),
            Arguments.of("a rule jumping to another chain", "ct state new drop", "jump lst_y"),
            Arguments.of("a rule for another card's frames", "ether daddr 10:66:6a:00:00:01 ct state new drop",
                "ether saddr 10:66:6a:00:00:01 ct state new drop"));
    }

    /** @return the listed chain of app {@code x} in {@code table}, exactly as PortReach and WorkloadNetworkPolicy write it */
    private static String listedRuleset(String table) {
        return WorkloadNetworkPolicy.listedRuleset(table, "x", PortReach.listedRules("10:66:6A:00:00:01", List.of(
                new ListedPort("ssh", 22, null, PublishedPort.TCP, new PortFrom(true, List.of("2001:db8::/32"))),
                new ListedPort("game", 27015, 27030, PublishedPort.UDP, null)),
            List.of("192.168.1.0/24")));
    }

    /** @return one base chain written as WorkloadNetworkPolicy writes it: table, chain, flush, then each rule */
    private static String chain(String family, String table, String name, String hook, List<String> rules) {
        String prefix = family + " " + table + " ";
        StringBuilder ruleset = new StringBuilder("add table " + family + " " + table + "\n"
            + "add chain " + prefix + name + " { type filter hook " + hook + " ; policy accept ; }\n"
            + "flush chain " + prefix + name + "\n");
        for (String rule : rules) {
            ruleset.append("add rule ").append(prefix).append(name).append(' ').append(rule).append('\n');
        }
        return ruleset.toString();
    }

    private static void assertRefused(NftRunner.Result result, String step) {
        assertThat(result.exitCode()).as(step + " is refused (" + result.stderr().trim() + ")").isEqualTo(REFUSED);
        assertThat(result.stderr()).as(step + " says so").contains("hohenheim-helper: refused:");
    }

    private static void assertHanded(NftRunner.Result result, String step) {
        assertThat(result.stderr()).as(step + " reaches nft").doesNotContain("hohenheim-helper: refused");
        assertThat(result.exitCode()).as(step + " is not refused").isNotIn(REFUSED, 64);
    }

    /**
     * Runs the helper as PID 1 of a pid and mount namespace of the test's own (an unprivileged user namespace), the
     * machine it stands on: its start leaves a caller's mount namespace for PID 1's (install-host.sh), and the test JVM
     * may itself run in one apart from the machine's, where that start refuses before any verb (install-host.test.sh
     * 2g proves the start itself).
     */
    private static NftRunner.Result run(Path helper, String stdin, String... args) {
        List<String> argv = new ArrayList<>(List.of("unshare", "--user", "--map-root-user", "--pid", "--fork",
            "--mount", "--mount-proc", "bash", helper.toString()));
        argv.addAll(List.of(args));
        return NftRunner.Result.of(argv, stdin, 20);
    }

    /** The helper body exactly as install-host.sh writes it, placeholders left in. */
    private Path helperScript() throws IOException {
        String script = Files.readString(Path.of("tools/install-host.sh"));
        int start = script.indexOf("cat <<'HELPER'\n");
        assertThat(start).as("the installer embeds the helper").isGreaterThanOrEqualTo(0);
        int bodyStart = start + "cat <<'HELPER'\n".length();
        int end = script.indexOf("\nHELPER\n", bodyStart);
        Path helper = this.dir.resolve("hohenheim-helper");
        Files.writeString(helper, script.substring(bodyStart, end + 1));
        return helper;
    }
}
