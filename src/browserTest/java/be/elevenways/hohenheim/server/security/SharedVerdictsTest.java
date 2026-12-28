package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.spamservice.client.ReportedVerdicts;
import be.elevenways.spamservice.client.Reputation;
import be.elevenways.spamservice.client.SpamserviceClient;
import be.elevenways.spamservice.client.SpamserviceTransport;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** What the other servers banned is banned here before it comes: each verdict in its own scope, behind every rail. */
class SharedVerdictsTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final long T = 1_000_000L;

    private final List<String> nft = new ArrayList<>();
    private final List<String> asked = new ArrayList<>();
    private final List<String> sent = new ArrayList<>();
    private final List<SpamserviceTransport.Answer> answers = new ArrayList<>();
    private final BanService bans = new BanService(new NftService((args, stdin) -> {
        this.nft.addAll(NftCommands.of(args, stdin));
        return new NftRunner.Result(0, "", "");
    }, () -> true), Now::millis, (event, subject, message) -> this.sent.add(event.token()));
    private final SpamserviceClient client = SpamserviceClient.builder("http://spam.test", "key")
        .transport((method, url, headers, body, timeoutMs) -> {
            this.asked.add(url.substring(url.indexOf("since=")));
            return this.answers.removeFirst();
        }).build();
    private final SharedVerdicts verdicts = new SharedVerdicts(this.bans, () -> this.client);

    @AfterEach
    void putBack() {
        Now.setOffset(Duration.ZERO);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of());
        NeverBanHostnames.INSTANCE.setResolver(null);
        NeverBanHostnames.INSTANCE.resetForTests();
        VisitorFacts.INSTANCE.forgetAll();
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.SHARED_BAN_BUDGET_PER_HOUR, 3000);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.AUTO_BAN_BUDGET_PER_HOUR, 50);
    }

    @Test
    void theVocabularyOfVerdictsIsOneOnBothSides() {
        assertThat(Arrays.stream(BanScope.values()).map(BanScope::verdictType).collect(Collectors.toSet()))
            .isEqualTo(ReportedVerdicts.TYPES);
        // What an event speaks of is told apart alike here and at the spam service, which takes back by it.
        assertThat(HohenheimSecurity.EVENT_LABELS.keySet()).allSatisfy(type ->
            assertThat(ReportedVerdicts.over(type)).as(type).isEqualTo(BanScope.forEventType(type).verdictType()));
    }

    @Test
    void eachVerdictBansInItsOwnScopeAndTheQuestionMovesOnOnlyPastWhatWasDone() {
        // The address of one's own dynamic name, which no sweep of this process resolved yet, and a verified crawler.
        NeverBanHostnames.INSTANCE.setResolver(host -> List.of("198.18.7.10"));
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of("198.18.7.9", "house.example"));
        assertThat(HohenheimSecurity.awaitHostnamesIdle(Duration.ofSeconds(5))).isTrue();
        NeverBanHostnames.INSTANCE.resetForTests();
        VisitorFacts.INSTANCE.learn("198.18.7.11", new Reputation("198.18.7.11",
            new Reputation.RiskFlags(false, false, false, false, false, false, false),
            Map.of("agent", Map.of("key", "crawler", "name", "Crawler")), Map.of(), Map.of(), 7));

        // 1. The first question goes back over the whole window; each verdict bans in its scope and kernel set, an
        //    IPv6 one its /64, with who banned it and over what as its reason. A page with more is followed at once.
        this.answers.add(page(T + 1, true, verdict("198.18.7.1", BanScope.WEB, "proxy.probe"),
            verdict("198.18.7.9", BanScope.WEB, "proxy.probe"), verdict("198.18.7.10", BanScope.WEB, "proxy.probe"),
            verdict("198.18.7.11", BanScope.WEB, "proxy.probe"),
            "{\"ip\":\"198.18.7.8\",\"type\":\"mail.attacker_banned\",\"at\":1}"));
        this.answers.add(page(T + 2, false, verdict("198.18.7.2", BanScope.SSH, "ssh.invalid_user"),
            verdict("2001:db8:71:2:0:0:0:0", BanScope.SSH, "ssh.invalid_user")));
        this.verdicts.ask();
        assertThat(this.asked).as("step 1").containsExactly("since=0", "since=" + (T + 1));
        assertThat(this.bans.isBanned("198.18.7.1")).as("step 1: refused at the sites").isTrue();
        assertThat(this.bans.isBanned("198.18.7.2")).as("step 1: SSH alone").isFalse();
        assertThat(held("198.18.7.2", "2001:db8:71:2::5")).as("step 1").containsExactlyInAnyOrder(
            new BanService.Held("198.18.7.2", BanScope.SSH),
            new BanService.Held(BanService.normalizeBanTarget("2001:db8:71:2::5"), BanScope.SSH));
        assertThat(String.join("\n", this.nft)).as("step 1: the kernel").contains("banned_v4 { 198.18.7.1 ")
            .contains("banned_ssh_v4 { 198.18.7.2 ").doesNotContain("banned_v4 { 198.18.7.2 ");
        assertThat(reason("198.18.7.2")).as("step 1")
            .isEqualTo("Banned from SSH by another of your servers: SSH login as a non-existent user");
        assertThat(held("198.18.7.8", "198.18.7.9", "198.18.7.10", "198.18.7.11"))
            .as("step 1: never-ban, a verdict nobody knows, one's own name and a crawler").isEmpty();

        // 2. A person lifts one: the same verdict told again bans it no more, while the others stand.
        this.bans.lift(this.bans.blockingNow("198.18.7.1").getFirst(), "somebody");
        this.answers.add(page(T + 3, false, verdict("198.18.7.1", BanScope.WEB, "proxy.probe"),
            verdict("198.18.7.2", BanScope.SSH, "ssh.invalid_user")));
        this.verdicts.ask();
        assertThat(held("198.18.7.1")).as("step 2").isEmpty();
        assertThat(this.bans.blockingNow("198.18.7.2")).as("step 2: once").hasSize(1);

        // 3. The hour's budget spent, the rest waits: it is told, this server's own evidence still bans, and the same
        //    page is asked again ten minutes later, not before.
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.SHARED_BAN_BUDGET_PER_HOUR, 4);
        String[] two = {verdict("198.18.7.3", BanScope.WEB, null), verdict("198.18.7.4", BanScope.WEB, "proxy.probe")};
        this.answers.add(page(T + 4, false, two));
        this.verdicts.ask();
        assertThat(held("198.18.7.3", "198.18.7.4")).as("step 3")
            .containsExactly(new BanService.Held("198.18.7.3", BanScope.WEB));
        assertThat(this.sent).as("step 3: told").containsExactly("auto_ban_budget_exhausted");
        this.bans.autoBan("198.18.7.5", "proxy.probe", BanLadder.Suspect.PROGRAM, "seen here");
        assertThat(this.bans.isBanned("198.18.7.5")).as("step 3: its own budget").isTrue();
        this.verdicts.ask();
        assertThat(this.asked).as("step 3: not yet").hasSize(4);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.SHARED_BAN_BUDGET_PER_HOUR, 3000);
        Now.setOffset(SharedVerdicts.ASK_LATER);
        this.answers.add(page(T + 4, false, two));
        this.verdicts.ask();
        assertThat(this.asked.getLast()).as("step 3: the same question").isEqualTo("since=" + (T + 3));
        assertThat(this.bans.isBanned("198.18.7.4")).as("step 3: made up for").isTrue();

        // 4. An older spam service does not know the question: nothing changes, and it is asked again later.
        this.answers.add(new SpamserviceTransport.Answer(404, "{}"));
        this.verdicts.ask();
        this.verdicts.ask();
        assertThat(this.asked).as("step 4: once").hasSize(6);
        Now.setOffset(SharedVerdicts.ASK_LATER.multipliedBy(2));
        this.answers.add(page(T + 5, false));
        this.verdicts.ask();
        assertThat(this.asked.getLast()).as("step 4: from where it was").isEqualTo("since=" + (T + 4));

        // 5. One that does not trust this server is asked no sooner again, and is no outage.
        this.answers.add(new SpamserviceTransport.Answer(403, "{}"));
        this.verdicts.ask();
        this.verdicts.ask();
        assertThat(this.asked).as("step 5: once").hasSize(8);
    }

    private Set<BanService.Held> held(String... addresses) {
        return this.bans.heldAmong(List.of(addresses));
    }

    private static String reason(String ip) {
        Row ban = Models.get(BanModel.class).find().where(BanModel.IP.eq(ip)).first();
        return ban.get(BanModel.REASON);
    }

    private static String verdict(String ip, BanScope scope, String evidence) {
        return "{\"ip\":\"" + ip + "\",\"type\":\"" + scope.verdictType() + "\",\"evidence\":"
            + (evidence == null ? "null" : "\"" + evidence + "\"") + ",\"at\":1}";
    }

    private static SpamserviceTransport.Answer page(long until, boolean more, String... verdicts) {
        return new SpamserviceTransport.Answer(200, "{\"verdicts\":[" + String.join(",", verdicts) + "],\"until\":"
            + until + ",\"more\":" + more + ",\"window_days\":7}");
    }
}
