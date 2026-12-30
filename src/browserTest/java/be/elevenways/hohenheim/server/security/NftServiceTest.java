package be.elevenways.hohenheim.server.security;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.security.BanScope;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Command CONSTRUCTION tests: the argv shapes handed to the executor seam for
 * setup/ban/unban/resync, timeout formatting, port scoping and the disabled
 * gate. No real nft/sudo anywhere.
 */
class NftServiceTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** Names and labels are controller-namespaced, so this needs a real identity. */


    /** Records every nft argv and answers success. */
    private static final class RecordingRunner implements NftRunner {
        final List<String> commands = new ArrayList<>();

        @Override
        public NftRunner.Result run(List<String> nftArgs, String stdin) {
            commands.addAll(NftCommands.of(nftArgs, stdin));
            return new NftRunner.Result(0, "", "");
        }
    }

    private RecordingRunner runner;

    private NftService enabledService() {
        runner = new RecordingRunner();
        return new NftService(runner, () -> true);
    }

    @Test
    void setupCreatesTableChainSetsAndPortScopedRules() {
        NftService nft = enabledService();
        nft.setup(List.of(80, 443), List.of(22));

        assertThat(runner.commands).containsExactly(
            "add table inet " + NftService.table(),
            "add chain inet " + NftService.table()
            + " banned { type filter hook input priority -10 ; policy accept ; }",
            "add set inet " + NftService.table() + " banned_v4 { type ipv4_addr ; flags timeout ; }",
            "add set inet " + NftService.table() + " banned_v6 { type ipv6_addr ; flags interval, timeout ; }",
            "add set inet " + NftService.table() + " banned_ssh_v4 { type ipv4_addr ; flags timeout ; }",
            "add set inet " + NftService.table() + " banned_ssh_v6 { type ipv6_addr ; flags interval, timeout ; }",
            "add set inet " + NftService.table() + " banned_all_v4 { type ipv4_addr ; flags timeout ; }",
            "add set inet " + NftService.table() + " banned_all_v6 { type ipv6_addr ; flags interval, timeout ; }",
            "flush chain inet " + NftService.table() + " banned",
            "add rule inet " + NftService.table() + " banned tcp dport { 80, 443 } ip saddr @banned_v4 counter drop",
            "add rule inet " + NftService.table() + " banned tcp dport { 80, 443 } ip6 saddr @banned_v6 counter drop",
            "add rule inet " + NftService.table() + " banned tcp dport { 22 } ip saddr @banned_ssh_v4 counter drop",
            "add rule inet " + NftService.table() + " banned tcp dport { 22 } ip6 saddr @banned_ssh_v6 counter drop",
            "add chain inet " + NftService.table()
            + " banned_all { type filter hook prerouting priority -300 ; policy accept ; }",
            "flush chain inet " + NftService.table() + " banned_all",
            "add rule inet " + NftService.table() + " banned_all ip saddr @banned_all_v4 counter drop",
            "add rule inet " + NftService.table() + " banned_all ip6 saddr @banned_all_v6 counter drop");
    }

    /**
     * A ban over everything stands before routing and at each network card, names no port, and leaves the kernel with
     * the switch; a kernel without the card's hook keeps the rest.
     */
    @Test
    void aBanOverEverythingNamesNoPortAndGoesWithTheSwitch() throws Exception {
        RecordingRunner recorder = new RecordingRunner();
        AtomicBoolean on = new AtomicBoolean(true);
        NftService nft = new NftService(recorder, on::get, () -> List.of("enp3s0"));
        String table = NftService.table();

        // 1. Switched off on a host whose kernel holds no such table: nothing is changed.
        List<String> asked = new ArrayList<>();
        new NftService((args, stdin) -> {
            asked.addAll(NftCommands.of(args, stdin));
            return new NftRunner.Result(1, "", "No such file or directory");
        }, () -> false).takeDown();
        assertThat(asked).as("step 1").containsExactly("list table inet " + table);

        // 2. The card's own chain carries the same two rules, and the privileged helper takes every line.
        nft.setup(List.of(80), List.of(22));
        assertThat(recorder.commands).as("step 2").endsWith(
            "add chain inet " + table
            + " banned_card_enp3s0 { type filter hook ingress device enp3s0 priority -500 ; policy accept ; }",
            "flush chain inet " + table + " banned_card_enp3s0",
            "add rule inet " + table + " banned_card_enp3s0 ip saddr @banned_all_v4 counter drop",
            "add rule inet " + table + " banned_card_enp3s0 ip6 saddr @banned_all_v6 counter drop");
        nft.addBan(BanScope.EVERYTHING, "203.0.113.9", 60L);
        nft.addBan(BanScope.EVERYTHING, "2001:db8::/64", null);
        assertThat(recorder.commands).as("step 2: its own sets").endsWith(
            "add element inet " + table + " banned_all_v4 { 203.0.113.9 timeout 60s }",
            "add element inet " + table + " banned_all_v6 { 2001:db8::/64 }");
        assertThat(HostFixtures.helperApplies(String.join("\n", recorder.commands) + "\n").failureText())
            .as("step 2: judged by the helper").doesNotContain("refused").doesNotContain("not a command");

        // 3. Switched off, the table goes with every set, whatever the switch says by then.
        recorder.commands.clear();
        on.set(false);
        nft.takeDown();
        assertThat(recorder.commands).as("step 3").containsExactly("list table inet " + table,
            "delete table inet " + table);

        // 4. A kernel that knows no ingress hook gets no rule for a chain it does not have.
        List<String> taken = new ArrayList<>();
        new NftService((args, stdin) -> {
            boolean known = args.stream().noneMatch(word -> word.contains("ingress"));
            if (known) taken.addAll(NftCommands.of(args, stdin));
            return new NftRunner.Result(known ? 0 : 1, "", known ? "" : "Operation not supported");
        }, () -> true, () -> List.of("eth0")).setup(List.of(), List.of());
        assertThat(taken).as("step 4").noneMatch(command -> command.contains("banned_card_"))
            .contains("add rule inet " + table + " banned_all ip saddr @banned_all_v4 counter drop");
    }

    /**
     * The SSH scope is a SECOND set behind a port-22 rule, never extra ports on the web
     * rule: a web ban must not start refusing SSH and an SSH ban must not refuse HTTP.
     */
    @Test
    void sshScopedBansLandInTheirOwnSetsOnly() {
        NftService nft = enabledService();

        // 1. Both families of an SSH ban address the ssh sets.
        nft.addBan(BanScope.SSH, "203.0.113.9", 3600L);
        nft.addBan(BanScope.SSH, "2001:db8::/64", null);
        assertThat(runner.commands)
            .as("step 1: an ssh ban is programmed into the ssh sets")
            .containsExactly(
                "add element inet " + NftService.table() + " banned_ssh_v4 { 203.0.113.9 timeout 3600s }",
                "add element inet " + NftService.table() + " banned_ssh_v6 { 2001:db8::/64 }");

        // 2. Lifting one deletes from the same set it was added to.
        runner.commands.clear();
        nft.removeBan(BanScope.SSH, "203.0.113.9");
        assertThat(runner.commands)
            .as("step 2: lifting removes the ssh element, not the web one")
            .containsExactly(
                "delete element inet " + NftService.table() + " banned_ssh_v4 { 203.0.113.9 }");

        // 3. A resync flushes every set and re-files every ban by its own scope.
        runner.commands.clear();
        nft.resync(List.of(
            new NftService.ActiveBan(BanScope.WEB, "203.0.113.1", null),
            new NftService.ActiveBan(BanScope.SSH, "203.0.113.2", 60L)));
        assertThat(runner.commands)
            .as("step 3: resync covers both scopes and keeps them apart")
            .containsExactly(
                "flush set inet " + NftService.table() + " banned_v4",
                "flush set inet " + NftService.table() + " banned_v6",
                "flush set inet " + NftService.table() + " banned_ssh_v4",
                "flush set inet " + NftService.table() + " banned_ssh_v6",
                "flush set inet " + NftService.table() + " banned_all_v4",
                "flush set inet " + NftService.table() + " banned_all_v6",
                "add element inet " + NftService.table() + " banned_v4 { 203.0.113.1 }",
                "add element inet " + NftService.table() + " banned_ssh_v4 { 203.0.113.2 timeout 60s }");

        // 4. And the set choice itself is total over the vocabulary.
        assertThat(NftService.setFor(BanScope.WEB, "203.0.113.1")).isEqualTo("banned_v4");
        assertThat(NftService.setFor(BanScope.WEB, "2001:db8::/64")).isEqualTo("banned_v6");
        assertThat(NftService.setFor(BanScope.SSH, "203.0.113.1")).isEqualTo("banned_ssh_v4");
        assertThat(NftService.setFor(BanScope.SSH, "2001:db8::/64")).isEqualTo("banned_ssh_v6");
    }

    @Test
    void banWithTtlUsesAKernelTimeoutElement() {
        NftService nft = enabledService();
        nft.addBan(BanScope.WEB, "203.0.113.9", 86400L);
        assertThat(runner.commands).containsExactly(
            "add element inet " + NftService.table() + " banned_v4 { 203.0.113.9 timeout 86400s }");
    }

    @Test
    void permanentBanHasNoTimeout() {
        NftService nft = enabledService();
        nft.addBan(BanScope.WEB, "203.0.113.9", null);
        assertThat(runner.commands).containsExactly(
            "add element inet " + NftService.table() + " banned_v4 { 203.0.113.9 }");
    }

    @Test
    void ipv6BansTargetTheV6Set() {
        // BanService hands /64 CIDR keys for v6; the set holds prefix elements.
        NftService nft = enabledService();
        nft.addBan(BanScope.WEB, "2001:db8::/64", 60L);
        nft.removeBan(BanScope.WEB, "2001:db8::/64");
        assertThat(runner.commands).containsExactly(
            "add element inet " + NftService.table() + " banned_v6 { 2001:db8::/64 timeout 60s }",
            "delete element inet " + NftService.table() + " banned_v6 { 2001:db8::/64 }");
    }

    @Test
    void unbanDeletesTheElement() {
        NftService nft = enabledService();
        nft.removeBan(BanScope.WEB, "203.0.113.9");
        assertThat(runner.commands).containsExactly(
            "delete element inet " + NftService.table() + " banned_v4 { 203.0.113.9 }");
    }

    @Test
    void resyncFlushesEverySetAndReaddsActiveBans() {
        NftService nft = enabledService();
        nft.resync(List.of(
            new NftService.ActiveBan(BanScope.WEB, "203.0.113.1", 3600L),
            new NftService.ActiveBan(BanScope.WEB, "203.0.113.2", null),
            new NftService.ActiveBan(BanScope.WEB, "2001:db8::/64", 60L)));

        assertThat(runner.commands).containsExactly(
            "flush set inet " + NftService.table() + " banned_v4",
            "flush set inet " + NftService.table() + " banned_v6",
            "flush set inet " + NftService.table() + " banned_ssh_v4",
            "flush set inet " + NftService.table() + " banned_ssh_v6",
            "flush set inet " + NftService.table() + " banned_all_v4",
            "flush set inet " + NftService.table() + " banned_all_v6",
            "add element inet " + NftService.table() + " banned_v4 { 203.0.113.1 timeout 3600s }",
            "add element inet " + NftService.table() + " banned_v4 { 203.0.113.2 }",
            "add element inet " + NftService.table() + " banned_v6 { 2001:db8::/64 timeout 60s }");
    }

    @Test
    void disabledServiceRunsNothing() {
        RecordingRunner recorder = new RecordingRunner();
        NftService nft = new NftService(recorder, () -> false);
        nft.setup(List.of(80, 443), List.of(22));
        nft.addBan(BanScope.WEB, "203.0.113.9", 60L);
        nft.removeBan(BanScope.WEB, "203.0.113.9");
        nft.resync(List.of(new NftService.ActiveBan(BanScope.WEB, "203.0.113.9", null)));
        assertThat(recorder.commands).isEmpty();
    }

    @Test
    void failingCommandsNeverThrow() {
        NftService nft = new NftService((args, stdin) -> new NftRunner.Result(1, "", "boom"), () -> true);
        assertThat(nft.addBan(BanScope.WEB, "203.0.113.9", 60L)).isFalse();
    }

    @Test
    void portSetLiteralAndEmptyPortsFallBack() {
        assertThat(NftService.portSetLiteral(List.of(80))).isEqualTo("{ 80 }");
        assertThat(NftService.portSetLiteral(List.of(80, 443, 8443))).isEqualTo("{ 80, 443, 8443 }");
        assertThat(NftService.portSetLiteral(List.of())).isEqualTo("{ 80, 443 }");
    }

    @Test
    void zeroTtlIsClampedToOneSecond() {
        assertThat(NftService.elementLiteral("203.0.113.9", 0L))
            .isEqualTo("{ 203.0.113.9 timeout 1s }");
    }
}
