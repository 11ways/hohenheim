package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.security.AddressUse;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.spamservice.client.FailedLogins;
import be.elevenways.spamservice.client.ReportedVerdicts;
import be.elevenways.spamservice.client.SiteProbes;
import be.elevenways.spamservice.client.Reputation;
import be.elevenways.spamservice.client.SpamserviceClient;
import be.elevenways.spamservice.client.SpamserviceTransport;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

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
        assertThat(Set.copyOf(BanScope.EVERYTHING.verdictTypes()))
            .isEqualTo(ReportedVerdicts.TYPES);
        assertThat(BanScope.SSH_SERVER_LOGIN_FAILED).isEqualTo(FailedLogins.KNOWN_NAME);
        assertThat(BanScope.SSH_UNKNOWN_NAME).isEqualTo(FailedLogins.UNKNOWN_NAME);
        assertThat(BanScope.SSH_PASSWORD_TRIED).isEqualTo(FailedLogins.PASSWORD_TRIED);
        // What an event speaks of is told apart alike here and at the spam service, which takes back by it.
        assertThat(HohenheimSecurity.EVENT_LABELS.keySet()).allSatisfy(type ->
            assertThat(ReportedVerdicts.over(type)).as(type).isEqualTo(BanScope.verdictTypeOver(type)));
    }

    @Test
    void eachVerdictBansFromEverythingAndTheQuestionMovesOnOnlyPastWhatWasDone() {
        // The address of one's own dynamic name, which no sweep of this process resolved yet, and a verified crawler.
        NeverBanHostnames.INSTANCE.setResolver(host -> List.of("198.18.7.10"));
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of("198.18.7.9", "house.example"));
        assertThat(HohenheimSecurity.awaitHostnamesIdle(Duration.ofSeconds(5))).isTrue();
        NeverBanHostnames.INSTANCE.resetForTests();
        VisitorFacts.INSTANCE.learn("198.18.7.11", new Reputation("198.18.7.11",
            new Reputation.RiskFlags(false, false, false, false, false, false, false),
            Map.of("agent", Map.of("key", "crawler", "name", "Crawler")), Map.of(), Map.of(), 7));

        // 1. The first question goes back over the whole window; each verdict, earned at the sites or at SSH,
        //    bans from everything, an IPv6 one its /64, with who banned it and over what as its reason. A page with more is followed at once.
        this.answers.add(page(T + 1, true, verdict("198.18.7.1", BanScope.WEB, "proxy.probe"),
            verdict("198.18.7.9", BanScope.WEB, "proxy.probe"), verdict("198.18.7.10", BanScope.WEB, "proxy.probe"),
            verdict("198.18.7.11", BanScope.WEB, "proxy.probe"),
            "{\"ip\":\"198.18.7.8\",\"type\":\"mail.attacker_banned\",\"at\":1}"));
        this.answers.add(page(T + 2, false, verdict("198.18.7.2", BanScope.SSH, "ssh.invalid_user"),
            verdict("2001:db8:71:2:0:0:0:0", BanScope.SSH, "ssh.invalid_user")));
        this.verdicts.ask();
        assertThat(this.asked).as("step 1").containsExactly("since=0", "since=" + (T + 1));
        assertThat(this.bans.isBanned("198.18.7.1")).as("step 1: refused at the sites").isTrue();
        assertThat(this.bans.isBannedFromEverything("198.18.7.2")).as("step 1: over SSH too").isTrue();
        assertThat(held("198.18.7.2", "2001:db8:71:2::5")).as("step 1").containsExactlyInAnyOrder(
            "198.18.7.2", BanService.normalizeBanTarget("2001:db8:71:2::5"));
        assertThat(String.join("\n", this.nft)).as("step 1: the kernel").contains("banned_all_v4 { 198.18.7.1 ")
            .contains("banned_all_v4 { 198.18.7.2 ").doesNotContain("banned_v4 {").doesNotContain("banned_ssh_v4 {");
        assertThat(reason("198.18.7.2")).as("step 1")
            .isEqualTo("Banned by another of your servers, over SSH: SSH login as a non-existent user");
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
            .containsExactly("198.18.7.3");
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

    /** What is known of an address, by its last number: 20 to 29 a visitor, 30 an exit, 31 a delivery network, else nothing. */
    private static final AddressUses USES = new AddressUses() {
        @Override
        public AddressUse known(String address) {
            return null;
        }

        @Override
        public AddressUse ask(String address) {
            int last = Integer.parseInt(address.substring(address.lastIndexOf('.') + 1));
            return last == 30 ? AddressUse.SHARED_EXIT : last == 31 ? AddressUse.DELIVERY_NETWORK
                : last >= 20 && last < 30 ? AddressUse.ONE_VISITOR : null;
        }
    };

    @Test
    void whatWasAddedUpBansWhomNobodyKnows() throws Exception {
        BanService service = new BanService(new NftService((args, stdin) -> new NftRunner.Result(0, "", ""), () -> true),
            Now::millis, (event, subject, message) -> { }, Runnable::run, (address, house) -> address.endsWith(house ? ".24" : ".25"),
            (banId, address, scope, alone, at) -> { }, USES);
        boolean[] signInsKnown = {false};
        SharedVerdicts asking = new SharedVerdicts(service, () -> this.client, () -> signInsKnown[0]);
        LocalDate today = LocalDate.ofInstant(Now.instant(), OfficeZone.office());
        KnownPeople.INSTANCE.signedInAtServer(Map.of("198.18.9.21", today.minusDays(29), "198.18.9.23",
            today.minusDays(31)));
        KnownPeople.INSTANCE.signedInOverSftp("198.18.9.22");
        KnownPeople.INSTANCE.signedInAtSite("198.18.9.26");
        KnownPeople.INSTANCE.signedInAtSite("198.18.8.24");
        KnownPeople.INSTANCE.awaitPendingWrites();
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of("198.18.9.25"));
        List<String> told = new ArrayList<>();
        for (int last = 20; last <= 31; last++) {
            told.add(kept("198.18.9." + last, ReportedVerdicts.KEPT_FAILING, 47, 4, 3));
        }
        // The same address as another server's own ban over failed logins: its word spares who signed in here too.
        told.add(verdict("198.18.9.22", BanScope.SSH, FailedLogins.KNOWN_NAME));
        told.add(kept("198.18.8.20", ReportedVerdicts.KEPT_PROBING, 3, 2, 1));
        told.add(kept("198.18.8.21", ReportedVerdicts.KEPT_PROBING, 2, 2, 2));
        told.add(kept("198.18.8.22", "mail.kept_failing", 400, 2, 2));
        for (int last = 23; last <= 25; last++) {
            told.add(kept("198.18.8." + last, ReportedVerdicts.KEPT_GUESSING, 12, 3, 2));
        }
        String[] all = told.toArray(String[]::new);

        // 1. Who signed in here before is not known yet, then the service cannot tell exits: nobody is banned, a
        //    server's own verdict still is, and the question goes back once both are known.
        this.answers.add(page(T + 1, false, all[0], verdict("198.18.7.26", BanScope.SSH, "ssh.invalid_user")));
        asking.ask();
        signInsKnown[0] = true;
        this.answers.add(new SpamserviceTransport.Answer(200, "{\"verdicts\":[" + all[0] + "],\"until\":" + (T + 2)
            + ",\"more\":false,\"window_days\":7,\"exits_known\":false}"));
        asking.ask();
        assertThat(service.isBanned("198.18.9.20")).as("step 1").isFalse();
        assertThat(service.isBanned("198.18.7.26")).as("step 1").isTrue();

        // 2. Banned from everything: whom nobody knows, and whose sign-in is over a month old. Spared: who signed in
        //    over SSH or SFTP here or on another server, not who did at a website alone (26), the never-ban list and a delivery network. An exit is refused
        //    SSH alone and briefly.
        this.answers.add(page(T + 3, false));
        this.answers.add(page(T + 3, false, all));
        asking.ask();
        assertThat(this.asked.getLast()).as("step 2: from the start").isEqualTo("since=0");
        assertThat(IntStream.rangeClosed(20, 31).mapToObj(last -> "198.18.9." + last)
            .filter(service::isBannedFromEverything).toList()).as("step 2")
            .containsExactly("198.18.9.20", "198.18.9.23", "198.18.9.26", "198.18.9.27", "198.18.9.28", "198.18.9.29");
        assertThat(service.blockingNow("198.18.9.30")).as("step 2: an exit").singleElement().satisfies(ban -> {
            assertThat(ban.get(BanModel.SCOPE)).isEqualTo(BanScope.SSH.token());
            assertThat(ban.get(BanModel.EXPIRES_AT)).isBefore(Now.instant().plus(Duration.ofDays(2)));
        });
        assertThat(service.blockingNow("198.18.9.31")).as("step 2: a delivery network").isEmpty();
        assertThat(reason("198.18.9.20")).as("step 2")
            .startsWith("Kept failing to log in: 47 times, over 4 days, at 3 servers");

        // 3. Probes ban from the third on, as at a visit; a kind nobody knows bans nobody.
        assertThat(service.isBannedFromEverything("198.18.8.20")).as("step 3").isTrue();
        assertThat(service.isBanned("198.18.8.21")).as("step 3").isFalse();
        assertThat(service.isBanned("198.18.8.22")).as("step 3").isFalse();
        // Guessing at websites is a ban from everything; a sign-in at a website, here or elsewhere, spares it.
        assertThat(IntStream.rangeClosed(23, 25).mapToObj(last -> "198.18.8." + last).filter(service::isBannedFromEverything)
            .toList()).as("step 3: guessed").containsExactly("198.18.8.23");
        assertThat(reason("198.18.8.23")).as("step 3").startsWith("Kept trying passwords at websites: 12 times");

        // 4. One login somewhere for a name nobody has, or with a password where none is accepted, closes SSH alone,
        //    for what is left of the hour since; over after it, and for nobody who is known.
        this.answers.add(page(T + 3, false, oneLogin(FailedLogins.UNKNOWN_NAME, "198.18.9.61", 0),
            oneLogin(FailedLogins.PASSWORD_TRIED, "198.18.9.62", 50),
            oneLogin(FailedLogins.UNKNOWN_NAME, "198.18.9.63", 61),
            oneLogin(FailedLogins.PASSWORD_TRIED, "198.18.9.21", 0)));
        asking.ask();
        assertThat(service.isBanned("198.18.9.61")).as("step 4: the websites").isFalse();
        assertThat(service.blockingNow("198.18.9.61")).as("step 4").singleElement().satisfies(ban -> {
            assertThat(ban.get(BanModel.SCOPE)).isEqualTo(BanScope.SSH.token());
            assertThat(ban.get(BanModel.EXPIRES_AT)).isBetween(Now.instant().plus(Duration.ofMinutes(59)),
                Now.instant().plus(Duration.ofHours(1)));
        });
        assertThat(service.blockingNow("198.18.9.62")).as("step 4").singleElement().satisfies(ban ->
            assertThat(ban.get(BanModel.EXPIRES_AT)).isBefore(Now.instant().plus(Duration.ofMinutes(11))));
        assertThat(reason("198.18.9.62")).as("step 4")
            .isEqualTo("Tried a password over SSH at another of your servers, where none is accepted");
        assertThat(service.blockingNow("198.18.9.63")).as("step 4: over").isEmpty();
        assertThat(service.blockingNow("198.18.9.21")).as("step 4: known").isEmpty();

        // 5. Nothing is said of who comes through an address: it waits, and the same question comes again.
        this.answers.add(page(T + 4, false, kept("198.18.9.40", ReportedVerdicts.KEPT_FAILING, 47, 4, 3)));
        asking.ask();
        assertThat(service.isBanned("198.18.9.40")).as("step 5").isFalse();
        Now.setOffset(SharedVerdicts.ASK_LATER);
        this.answers.add(page(T + 4, false));
        asking.ask();
        assertThat(this.asked.getLast()).as("step 5").isEqualTo("since=" + (T + 3));
    }

    @Test
    void aSecretFileClosesTheSitesForAnHourAndTheSecondIsABan() throws Exception {
        BanService service = new BanService(new NftService((args, stdin) -> new NftRunner.Result(0, "", ""), () -> true),
            Now::millis, (event, subject, message) -> { }, Runnable::run,
            (address, house) -> !house && address.endsWith(".24"),
            (banId, address, scope, alone, at) -> { }, USES);

        // 1. Asked here: the sites close for an hour and SSH stays open. More of it within the hour adds nothing.
        service.secretFileAsked("198.18.6.20");
        service.secretFileAsked("198.18.6.20");
        assertThat(service.blockingNow("198.18.6.20")).as("step 1").singleElement().satisfies(ban -> {
            assertThat(ban.get(BanModel.SCOPE)).isEqualTo(BanScope.WEB.token());
            assertThat(ban.get(BanModel.EXPIRES_AT)).isBetween(Now.instant().plus(Duration.ofMinutes(59)),
                Now.instant().plus(Duration.ofHours(1)));
        });

        // 2. An exit many people share, a delivery network, an address nothing is said of and one somebody signed in
        //    from elsewhere are closed to nobody.
        for (String spared : List.of("198.18.6.30", "198.18.6.31", "198.18.6.40", "198.18.6.24")) {
            service.secretFileAsked(spared);
            assertThat(service.blockingNow(spared)).as("step 2: %s", spared).isEmpty();
        }

        // 3. Another server's word does the same, for what is left of the hour; what was added up is a ban, and never of
        //    an exit.
        SharedVerdicts asking = new SharedVerdicts(service, () -> this.client);
        this.answers.add(page(T + 1, false, kept("198.18.6.21", SiteProbes.SECRET_FILE, 1, 1, 1),
            kept("198.18.6.22", SiteProbes.KEPT_SECRET_FILES, 2, 2, 2),
            kept("198.18.6.30", SiteProbes.KEPT_SECRET_FILES, 2, 2, 2)));
        asking.ask();
        assertThat(service.blockingNow("198.18.6.21")).as("step 3").singleElement()
            .satisfies(ban -> assertThat(ban.get(BanModel.SCOPE)).isEqualTo(BanScope.WEB.token()));
        assertThat(service.isBannedFromEverything("198.18.6.22")).as("step 3").isTrue();
        assertThat(service.blockingNow("198.18.6.30")).as("step 3: an exit").isEmpty();

        // 4. Asked again after the hour: refused everything for a month, as the first ban there.
        Now.setOffset(Duration.ofHours(2));
        service.secretFileAsked("198.18.6.20");
        assertThat(service.isBannedFromEverything("198.18.6.20")).as("step 4").isTrue();
        assertThat(service.blockingNow("198.18.6.20").getFirst().get(BanModel.REASON)).as("step 4").isEqualTo("Asked for 2 files no visitor asks for");
    }

    private static String kept(String ip, String type, int count, int days, int servers) {
        return "{\"ip\":\"" + ip + "\",\"type\":\"" + type + "\",\"at\":" + Now.millis() + ",\"kept\":{\"count\":" + count
            + ",\"days\":" + days + ",\"servers\":" + servers + "}}";
    }

    private static String oneLogin(String type, String ip, int minutesAgo) {
        return "{\"ip\":\"" + ip + "\",\"type\":\"" + type + "\",\"at\":"
            + (Now.millis() - Duration.ofMinutes(minutesAgo).toMillis())
            + ",\"kept\":{\"count\":1,\"days\":1,\"servers\":1}}";
    }

    private Set<String> held(String... addresses) {
        return this.bans.heldAmong(List.of(addresses));
    }

    private static String reason(String ip) {
        Row ban = Models.get(BanModel.class).find().where(BanModel.IP.eq(ip)).first();
        return ban.get(BanModel.REASON);
    }

    private static String verdict(String ip, BanScope scope, String evidence) {
        return "{\"ip\":\"" + ip + "\",\"type\":\"" + scope.verdictTypes().getFirst() + "\",\"evidence\":"
            + (evidence == null ? "null" : "\"" + evidence + "\"") + ",\"at\":1}";
    }

    private static SpamserviceTransport.Answer page(long until, boolean more, String... verdicts) {
        return new SpamserviceTransport.Answer(200, "{\"verdicts\":[" + String.join(",", verdicts) + "],\"until\":"
            + until + ",\"more\":" + more + ",\"window_days\":7}");
    }
}
