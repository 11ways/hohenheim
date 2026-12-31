package be.elevenways.hohenheim.server.security;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.spamservice.client.FailedLogins;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.security.AddressUse;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.cms.FirewallAttention;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.ServerRecords;
import be.elevenways.hohenheim.server.host.SshPasswords;
import be.elevenways.hohenheim.server.traffic.UsageTrouble;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.protoblast.server.process.RunningProcess;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.server.security.SecurityEvent;
import be.elevenways.zenit.server.security.SecurityEventSink;
import be.elevenways.zenit.server.security.SecurityEvents;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The SSH ban tier end to end without ever spawning journalctl: the line grammar, the
 * address extraction, the watcher's scoring and health reporting, and the journey from an
 * sshd line to a scope-ssh ban row programmed into the port-22 nftables set.
 */
class SshAuthWatchTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static boolean initialized = false;

    @BeforeAll
    static void initDb() throws Exception {
        if (initialized) return;
        initialized = true;
    }

    @BeforeEach
    void enableBans() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.BANS_ENABLED, true);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of());
    }

    @AfterEach
    void resetSettings() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.BANS_ENABLED, true);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of());
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.SSH_WATCH_ENABLED, false);
    }

    // -----------------------------------------------------------------------
    // The line grammar
    // -----------------------------------------------------------------------

    /**
     * Every sshd family this build claims to recognize, with the real message shapes, plus
     * the ordering that decides which family a line belongs to.
     */
    @Test
    void everyRecognisedSshdFamilyBecomesItsOwnEvent() {
        // 1. A username sweep: sshd emits its own "Invalid user" line.
        assertSignal("Invalid user admin from 203.0.113.5 port 40222",
            SecurityEventTypes.SSH_INVALID_USER, "203.0.113.5");

        // 2. A refused password, for a real account and for an invented one. The second
        //    stays a PASSWORD failure: sshd already emitted line 1 for the same attempt,
        //    so counting it as "invalid user" again would double one signal.
        assertSignal("Failed password for root from 203.0.113.5 port 40222 ssh2",
            SecurityEventTypes.SSH_PASSWORD_FAILED, "203.0.113.5");
        assertSignal("Failed password for invalid user admin from 203.0.113.6 port 40222 ssh2",
            SecurityEventTypes.SSH_PASSWORD_FAILED, "203.0.113.6");

        // 3. A refused key: the cheap signal, because agents offer stale keys all day.
        assertSignal("Failed publickey for root from 203.0.113.7 port 40222 ssh2:"
                + " RSA SHA256:abcdef",
            SecurityEventTypes.SSH_PUBLICKEY_FAILED, "203.0.113.7");

        // 4. The two preauth drops. The invalid-user one is classified as the sweep it is,
        //    which is why the ladder checks it before the authenticating-user family.
        assertSignal("Connection closed by authenticating user root 203.0.113.8 port 40222"
                + " [preauth]",
            SecurityEventTypes.SSH_PREAUTH_ABORT, "203.0.113.8");
        assertSignal("Connection closed by invalid user oracle 203.0.113.9 port 40222"
                + " [preauth]",
            SecurityEventTypes.SSH_INVALID_USER, "203.0.113.9");
        //    OpenSSH 10 also spells the abort as a reset (measured on robbedoes: 46 of them
        //    in six hours, all scanners).
        assertSignal("Connection reset by authenticating user root 203.0.113.13 port 40222"
                + " [preauth]",
            SecurityEventTypes.SSH_PREAUTH_ABORT, "203.0.113.13");
        assertSignal("Connection reset by invalid user test 203.0.113.14 port 40222 [preauth]",
            SecurityEventTypes.SSH_INVALID_USER, "203.0.113.14");

        // 5. sshd counted the failures itself, and a handshake that is not SSH at all.
        assertSignal("error: maximum authentication attempts exceeded for root from"
                + " 203.0.113.10 port 40222 ssh2 [preauth]",
            SecurityEventTypes.SSH_MAX_ATTEMPTS, "203.0.113.10");
        assertSignal("banner exchange: Connection from 203.0.113.11 port 40222: invalid format",
            SecurityEventTypes.SSH_PROTOCOL_ABUSE, "203.0.113.11");

        // 6. Everything else is silence, including a successful login and a line whose
        //    address is not a literal (a reverse-resolved hostname is never bannable).
        assertThat(SshAuthLine.parse("Accepted publickey for jelle from 203.0.113.12 port 1 ssh2"))
            .as("step 6: a successful login is not a failure")
            .isNull();
        assertThat(SshAuthLine.parse("Failed password for root from scanner.example port 22 ssh2"))
            .as("step 6: a non-literal source cannot be scored")
            .isNull();
        assertThat(SshAuthLine.parse("")).as("step 6: blank input").isNull();
        assertThat(SshAuthLine.parse(null)).as("step 6: null input").isNull();
    }

    /** IPv6 sources, in both the "from" and the bare "IP port" spellings. */
    @Test
    void ipv6SourcesAreExtractedInEverySpelling() {
        assertSignal("Failed password for root from 2001:db8::1 port 40222 ssh2",
            SecurityEventTypes.SSH_PASSWORD_FAILED, "2001:db8::1");
        assertSignal("Connection closed by invalid user admin 2001:db8:aa:bb::17 port 22 [preauth]",
            SecurityEventTypes.SSH_INVALID_USER, "2001:db8:aa:bb::17");

        // The port number is never mistaken for an address, and the "from" anchor wins over
        // any earlier literal on the line.
        assertThat(SshAuthLine.extractIp("Failed password for 10.0.0.1 from 203.0.113.20 port 40222"))
            .isEqualTo("203.0.113.20");
    }

    /**
     * The username is attacker-controlled and sshd logs it BEFORE the source, so a crafted
     * name must never choose whom the tier bans: the source is the LAST address-port pair.
     */
    @Test
    void aHostileUsernameCannotChooseTheBannedAddress() {
        // 1. A username that spells a whole fake "from IP port N" clause.
        assertSignal("Invalid user x from 1.2.3.4 port 1 from 9.9.9.9 port 22",
            SecurityEventTypes.SSH_INVALID_USER, "9.9.9.9");
        assertSignal("Failed password for invalid user x from 1.2.3.4 port 1 from"
                + " 203.0.113.40 port 40222 ssh2",
            SecurityEventTypes.SSH_PASSWORD_FAILED, "203.0.113.40");

        // 2. The bare "IP port N" spelling of the preauth families, with a forged pair too.
        assertSignal("Connection closed by invalid user x 1.2.3.4 port 1 203.0.113.41 port 22"
                + " [preauth]",
            SecurityEventTypes.SSH_INVALID_USER, "203.0.113.41");

        // 3. A name that is just an address, with no port after it, is not a source at all.
        assertSignal("Failed password for invalid user 1.2.3.4 from 203.0.113.42 port 40222 ssh2",
            SecurityEventTypes.SSH_PASSWORD_FAILED, "203.0.113.42");

        // 4. When the real source is not a literal, a forged literal earlier on the line is
        //    never used as a fallback: nothing is scored.
        assertThat(SshAuthLine.parse("Invalid user x from 1.2.3.4 port 1 from scanner.example port 22"))
            .as("step 4: no fallback to an attacker-typed address")
            .isNull();
    }

    // -----------------------------------------------------------------------
    // The watcher
    // -----------------------------------------------------------------------

    /**
     * The journal filter names every identifier sshd has logged under since OpenSSH 9.8
     * split the daemon. Deployed with {@code -t sshd} alone on Debian 13, the watcher read
     * 12 listener lines a day while 24,598 authentication failures went by under
     * {@code sshd-session}: started, healthy, and banning nobody.
     */
    @Test
    void theJournalFilterCoversEveryIdentifierSshdLogsUnder() {
        assertThat(SshAuthWatcher.IDENTIFIERS)
            .as("the pre-9.8 daemon, the per-connection session process, the 10.0 auth process")
            .containsExactly("sshd", "sshd-session", "sshd-auth");
        for (String identifier : SshAuthWatcher.IDENTIFIERS) {
            int at = SshAuthWatcher.COMMAND.indexOf(identifier);
            assertThat(at).as("identifier %s is on the command line", identifier).isPositive();
            assertThat(SshAuthWatcher.COMMAND.get(at - 1))
                .as("and is passed as a -t filter").isEqualTo("-t");
        }
        assertThat(SshAuthWatcher.COMMAND.subList(0, 6))
            .as("the follow still starts at now and says which process wrote each line")
            .containsExactly("journalctl", "-f", "-n", "0", "-o", "short-unix");
    }

    /** Recognized lines score, unrecognized ones do not, and health follows. */
    @Test
    void theWatcherScoresRecognisedLinesAndReportsItsOwnHealth() {
        List<String> scored = new ArrayList<>();
        SshAuthWatcher watcher = new SshAuthWatcher(
            () -> { throw new java.io.IOException("no journal in a test"); },
            (type, ip) -> scored.add(type + " " + ip));

        // 1. Only the recognized lines reach the scorer.
        watcher.consume("Invalid user admin from 203.0.113.30 port 40222");
        watcher.consume("Server listening on 0.0.0.0 port 22.");
        watcher.consume("Failed password for root from 203.0.113.30 port 40222 ssh2");
        assertThat(scored)
            .as("step 1: two failures scored, the listening line ignored")
            .containsExactly(
                SecurityEventTypes.SSH_INVALID_USER + " 203.0.113.30",
                SecurityEventTypes.SSH_PASSWORD_FAILED + " 203.0.113.30");
        assertThat(watcher.signalCount()).as("step 1: the counter agrees").isEqualTo(2);

        // 2. An install that never asked for SSH watching raises nothing on the dashboard.
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.SSH_WATCH_ENABLED, false);
        assertThat(FirewallAttention.sshWatchIssue(watcher.snapshot()))
            .as("step 2: not configured is a choice, never a warning")
            .isNull();

        // 3. Asked for but not running IS a warning: the silent-success shape this guards.
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.SSH_WATCH_ENABLED, true);
        assertThat(FirewallAttention.sshWatchIssue(watcher.snapshot()))
            .as("step 3: enabled but dead must be visible")
            .isNotNull();
    }

    /** Starting with an unusable journal degrades: it reports, and it never crash-loops. */
    @Test
    void anUnreadableJournalDegradesInsteadOfCrashing() throws Exception {
        AtomicLong attempts = new AtomicLong();
        List<Duration> pauses = new CopyOnWriteArrayList<>();
        CountDownLatch thirdPause = new CountDownLatch(1);
        // The backoff is observed, never slept: the first two pauses return at once, the
        // third parks the supervisor until stop() interrupts it, so the counts below are
        // exact instead of "whatever fitted in 300ms".
        SshAuthWatcher watcher = new SshAuthWatcher(
            () -> {
                attempts.incrementAndGet();
                throw new java.io.IOException("Permission denied");
            },
            (type, ip) -> { },
            delay -> {
                pauses.add(delay);
                if (pauses.size() == 3) {
                    thirdPause.countDown();
                    new CountDownLatch(1).await();
                }
            });

        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.SSH_WATCH_ENABLED, true);
        watcher.start();
        assertThat(thirdPause.await(5, TimeUnit.SECONDS))
            .as("step 1: the supervisor reached its third backoff").isTrue();
        long attemptsAtThirdPause = attempts.get();
        watcher.stop();

        assertThat(attemptsAtThirdPause)
            .as("step 1: exactly one attempt per backoff, never a spin")
            .isEqualTo(3L);
        assertThat(pauses)
            .as("step 1: the backoff starts at 1s and doubles")
            .containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(4));
        assertThat(watcher.snapshot().lastError())
            .as("step 2: the reason is retained for the dashboard")
            .contains("Permission denied");
        assertThat(FirewallAttention.sshWatchIssue(watcher.snapshot()))
            .as("step 3: and it is visible where the firewall role reports health")
            .isNotNull();
    }

    /**
     * A stop that lands while the child is spawning finds no child to end; the run that spawned it ends it, and
     * the stop returns only once the supervisor did, so no journal follow outlives the watcher.
     */
    @Test
    void aStopDuringTheSpawnStillEndsTheChildAndTheSupervisor() throws Exception {
        CountDownLatch spawning = new CountDownLatch(1);
        AtomicReference<RunningProcess> spawned = new AtomicReference<>();
        SshAuthWatcher watcher = new SshAuthWatcher(() -> {
            spawning.countDown();
            try {
                // The stop's interrupt arrives while the spawn is under way.
                new CountDownLatch(1).await();
            } catch (InterruptedException interrupted) {
                // The spawn still completes, as a real one past its fork would.
            }
            RunningProcess child = Subprocess.of("sleep", "60").streamStdout().start();
            spawned.set(child);
            return child;
        }, (type, ip) -> { });

        // 1. The supervisor is inside the spawn when the stop runs.
        watcher.start();
        assertThat(spawning.await(5, TimeUnit.SECONDS)).as("step 1: the spawn began").isTrue();
        watcher.stop();

        // 2. The stop returned after the supervisor ended, and that run ended the child the stop never saw.
        assertThat(spawned.get()).as("step 2: the child was spawned after the stop began").isNotNull();
        assertThat(spawned.get().isAlive()).as("step 2: and it is not left running").isFalse();
        assertThat(Thread.getAllStackTraces().keySet())
            .as("step 2: no supervisor thread outlives the stop")
            .noneMatch(thread -> thread.getName().startsWith("ssh-auth-watch") && thread.isAlive());
        assertThat(watcher.snapshot().running()).as("step 2: the watcher reports itself stopped").isFalse();
    }

    // -----------------------------------------------------------------------
    // The journey
    // -----------------------------------------------------------------------

    /**
     * An sshd line ends as a scope-ssh ban row in the port-22 set, and NOT in the web set
     * or the proxy's ban cache.
     */
    @Test
    void sshBruteForceEndsAsAnSshScopedBan() {
        List<String> nftCommands = new ArrayList<>();
        NftService nft = new NftService((args, stdin) -> {
            nftCommands.add(String.join(" ", args));
            return new NftRunner.Result(0, "", "");
        }, () -> true);
        BanService service = new BanService(nft, Now::millis);

        // 1. The scorer decides the scope from the event type that crossed the threshold.
        assertThat(BanScope.forEventType(SecurityEventTypes.SSH_INVALID_USER))
            .as("step 1: the sshd family is ssh-scoped").isEqualTo(BanScope.SSH);
        assertThat(BanScope.forEventType(SecurityEventTypes.DOMAIN_MISS))
            .as("step 1: everything else stays web").isEqualTo(BanScope.WEB);
        assertThat(BanScope.forEventType(null))
            .as("step 1: an unattributed ban is a web ban").isEqualTo(BanScope.WEB);

        // 2. The auto-ban funnel therefore stores the scope on the row -- which also proves
        //    the appended migration ran, because the column would not otherwise exist.
        service.autoBan("198.51.100.210", SecurityEventTypes.SSH_INVALID_USER, BanLadder.Suspect.PROGRAM,
            "score 30 over threshold");
        Row ban = activeBan(service, "198.51.100.210");
        assertThat(ban).as("step 2: the ban exists").isNotNull();
        assertThat(ban.get(BanModel.SCOPE))
            .as("step 2: a program is refused everything")
            .isEqualTo(BanScope.EVERYTHING.token());

        // 3. It is programmed into the set whose rules name no port, and there alone.
        assertThat(nftCommands)
            .as("step 3: that set got the element")
            .anyMatch(command -> command.contains("banned_all_v4")
                && command.contains("198.51.100.210"))
            .noneMatch(command -> command.contains("banned_ssh_v4")
                && command.contains("198.51.100.210"));

        // 4. The proxy refuses it too; one who only mistyped a password at SSH keeps the websites.
        assertThat(service.isBanned("198.51.100.210")).as("step 4: a program").isTrue();
        service.autoBan("198.51.100.212", SecurityEventTypes.SSH_PASSWORD_FAILED,
            BanLadder.Suspect.PERHAPS_A_PERSON, "forgot");
        Row mistyped = activeBan(service, "198.51.100.212");
        assertThat(mistyped.get(BanModel.SCOPE)).as("step 4: a person").isEqualTo(BanScope.SSH.token());
        assertThat(service.isBanned("198.51.100.212")).as("step 4: the websites stay open").isFalse();

        // 5. A web-scoped ban still does everything it always did.
        nftCommands.clear();
        service.createBan("198.51.100.211", "web", BanModel.SOURCE_MANUAL, null,
            Duration.ofHours(1));
        assertThat(service.isBanned("198.51.100.211"))
            .as("step 5: a web ban still refuses HTTP").isTrue();
        assertThat(nftCommands)
            .as("step 5: and lands in the 80/443 set")
            .anyMatch(command -> command.contains(" banned_v4 ")
                && command.contains("198.51.100.211"));

        // 6. Lifting the ssh ban deletes from the ssh set, not the web one.
        nftCommands.clear();
        service.lift(mistyped, "test");
        assertThat(nftCommands)
            .as("step 6: the lift addresses the set the ban was filed in")
            .anyMatch(command -> command.startsWith("delete element")
                && command.contains("banned_ssh_v4"));
    }

    /** A stored scope token this build does not know is enforced NOWHERE, and says so. */
    @Test
    void anUnknownStoredScopeFailsClosed() {
        assertThat(BanScope.fromToken("web")).isEqualTo(BanScope.WEB);
        assertThat(BanScope.fromToken("ssh")).isEqualTo(BanScope.SSH);
        assertThat(BanScope.fromToken(null))
            .as("a row stored before the scope column existed is a web ban")
            .isEqualTo(BanScope.WEB);
        assertThat(BanScope.fromToken(""))
            .as("and so is a blank one").isEqualTo(BanScope.WEB);
        assertThat(BanScope.fromToken("quic"))
            .as("but an unknown token has no safe superset to guess")
            .isNull();
    }

    // -----------------------------------------------------------------------
    // The rule on failed logins
    // -----------------------------------------------------------------------

    private static final String OF_THE_PAST = "203.0.113.70";

    /** The rule as a server keeps it: what its own sshd does with passwords is read from its record. */
    private static LoginTries tries(BanService service, BooleanSupplier signInsKnown) {
        return new LoginTries(service, signInsKnown, SshPasswords::refusedHereSince);
    }

    /** Nobody signed in at another server but from 203.0.113.24, and nobody can say who comes through an address. */
    private static BanService rule(AddressUses uses) {
        return new BanService(new NftService((args, stdin) -> new NftRunner.Result(0, "", ""), () -> true), Now::millis,
            (event, subject, message) -> { }, Runnable::run, (address, house) -> address.equals("203.0.113.24"),
            (banId, address, scope, alone, at) -> { }, uses);
    }

    private static SshAuthWatcher watching(LoginTries tries, String past) {
        return watching(tries, past, new CountDownLatch(1));
    }

    /** @param pastKnown counted down once a started watch has read what it was given of before */
    private static SshAuthWatcher watching(LoginTries tries, String past, CountDownLatch pastKnown) {
        return new SshAuthWatcher(() -> {
            throw new IOException("not followed here");
        }, () -> Subprocess.of("printf", past).streamStdout().start(), (type, ip) -> { }, new SshAuthWatcher.Logins() {
            @Override
            public void failed(SshAuthLine.Signal line, Instant at, boolean live) {
                tries.failed(line, at, live);
            }

            @Override
            public void left(SshAuthLine.Connection connection, Instant at, boolean live) {
                tries.left(connection, at, live);
            }

            @Override
            public void signedIn(SshAuthLine.Connection connection, Instant at, boolean live) {
                tries.gotIn(connection, at);
            }

            @Override
            public void signedInBefore(Map<String, LocalDate> lastDays) {
                KnownPeople.INSTANCE.signedInAtServer(lastDays);
            }

            @Override
            public void pastKnown() {
                tries.signInsKnown();
                pastKnown.countDown();
            }
        }, Pace.Pause.REAL);
    }

    private static void fails(SshAuthWatcher watcher, String ip, int port) {
        watcher.consume("Failed password for root from " + ip + " port " + port + " ssh2");
        watcher.consume("Failed password for root from " + ip + " port " + port + " ssh2");
        watcher.consume("Connection closed by authenticating user root " + ip + " port " + port + " [preauth]");
    }

    private static void asksForNobody(SshAuthWatcher watcher, String ip, int port) {
        watcher.consume("Invalid user admin from " + ip + " port " + port);
        watcher.consume("Failed password for invalid user admin from " + ip + " port " + port + " ssh2");
        watcher.consume("Connection closed by invalid user admin " + ip + " port " + port + " [preauth]");
    }

    /** One line as journalctl prints it with its moment. */
    private static String past(Duration ago, String said) {
        return Now.instant().minus(ago).getEpochSecond() + ".123456 host sshd-session[7]: " + said + "\\n";
    }

    private static void refusedEverything(BanService service, String ip, String reason) {
        // An earlier pause may still be in force beside it.
        Row ban = service.blockingNow(ip).stream()
            .filter(row -> BanScope.EVERYTHING.token().equals(row.get(BanModel.SCOPE))).findFirst().orElse(null);
        assertThat(ban).as(ip).isNotNull();
        assertThat(Duration.between(Now.instant(), ban.get(BanModel.EXPIRES_AT))).as(ip)
            .isBetween(Duration.ofDays(30).minusMinutes(1), Duration.ofDays(30));
        assertThat(ban.get(BanModel.REASON)).as(ip).startsWith(reason);
    }

    private static void paused(BanService service, String ip) {
        assertThat(service.blockingNow(ip)).as(ip).singleElement().satisfies(ban -> {
            assertThat(ban.get(BanModel.SCOPE)).isEqualTo(BanScope.SSH.token());
            assertThat(Duration.between(Now.instant(), ban.get(BanModel.EXPIRES_AT)))
                .isBetween(Duration.ofMinutes(59), Duration.ofHours(1));
        });
    }

    @Test
    void theThirdFailedLoginBansAndANameNobodyHasClosesSshAtOnce() throws Exception {
        BanService service = rule(AddressUses.UNKNOWN);
        boolean[] pastKnown = {false};
        LoginTries tries = tries(service, () -> pastKnown[0]);
        SshAuthWatcher watcher = watching(tries, "");
        List<SecurityEvent> told = new CopyOnWriteArrayList<>();
        SecurityEventSink sink = told::add;
        SecurityEvents.addSink(sink);
        try {
            // 1. A name nobody has, before it is known who signed in here: nobody is banned until it is. Then SSH
            //    closes for an hour, and the websites stay open. Its three lines are one try, told once.
            asksForNobody(watcher, "203.0.113.61", 1);
            assertThat(service.blockingNow("203.0.113.61")).as("step 1").isEmpty();
            pastKnown[0] = true;
            tries.signInsKnown();
            paused(service, "203.0.113.61");
            assertThat(service.isBanned("203.0.113.61")).as("step 1: the websites").isFalse();
            assertThat(told).as("step 1").extracting(SecurityEvent::type).containsExactly(BanScope.SSH_UNKNOWN_NAME);

            // 2. The second one, six days later, is refused everything, which every server is told.
            told.clear();
            Now.setOffset(Duration.ofDays(6));
            asksForNobody(watcher, "203.0.113.61", 2);
            refusedEverything(service, "203.0.113.61", "Tried to log in over SSH or SFTP with a user name nobody has, 2 times");
            assertThat(activeBan(service, "203.0.113.61").get(BanModel.REASON)).as("step 2: a pause was no ban")
                .doesNotContain("in a year");
            assertThat(told).as("step 2").extracting(SecurityEvent::type).containsExactly(BanScope.SSH_UNKNOWN_NAME,
                BanScope.SSH_ATTACKER_BANNED);
            assertThat(told.getLast().detail()).as("step 2").containsEntry(SharedReports.EVIDENCE_DETAIL,
                BanScope.SSH_UNKNOWN_NAME);
            Now.setOffset(Duration.ZERO);

            // 3. For a name that exists it is the third connection, however many passwords each tried; one unknown
            //    name among them counts along, and one of over a week ago does not.
            fails(watcher, "203.0.113.62", 1);
            fails(watcher, "203.0.113.62", 2);
            assertThat(service.blockingNow("203.0.113.62")).as("step 3: two").isEmpty();
            watcher.consume("Failed password for root from 203.0.113.62 port 3 ssh2");
            refusedEverything(service, "203.0.113.62", "Failed to log in over SSH 3 times");
            asksForNobody(watcher, "203.0.113.63", 1);
            fails(watcher, "203.0.113.63", 2);
            assertThat(service.blockingNow("203.0.113.63")).as("step 3: still the pause").hasSize(1);
            fails(watcher, "203.0.113.63", 3);
            refusedEverything(service, "203.0.113.63", "Failed to log in over SSH 3 times");
            fails(watcher, "203.0.113.64", 1);
            fails(watcher, "203.0.113.64", 2);
            Now.setOffset(Duration.ofDays(8));
            fails(watcher, "203.0.113.64", 3);
            assertThat(service.blockingNow("203.0.113.64")).as("step 3: over a week").isEmpty();
            Now.setOffset(Duration.ZERO);

            // 4. Refused keys: a connection that then gets in failed nothing, however many it offered; one that leaves
            //    is one try. sshd's own limit is a ban at once.
            for (int port = 1; port <= 4; port++) {
                for (int key = 0; key < 3; key++) {
                    watcher.consume("Failed publickey for root from 203.0.113.65 port " + port + " ssh2: RSA SHA256:x");
                }
                watcher.consume("Accepted publickey for root from 203.0.113.65 port " + port + " ssh2: RSA SHA256:y");
            }
            for (int port = 1; port <= 3; port++) {
                assertThat(service.blockingNow("203.0.113.66")).as("step 4: %d", port).isEmpty();
                for (int key = 0; key < 3; key++) {
                    watcher.consume("Failed publickey for root from 203.0.113.66 port " + port + " ssh2: RSA SHA256:x");
                }
                watcher.consume("Disconnected from authenticating user root 203.0.113.66 port " + port + " [preauth]");
            }
            assertThat(service.blockingNow("203.0.113.65")).as("step 4: who got in").isEmpty();
            refusedEverything(service, "203.0.113.66", "Failed to log in over SSH 3 times");
            watcher.consume("error: maximum authentication attempts exceeded for root from 203.0.113.67 port 1 ssh2 [preauth]");
            refusedEverything(service, "203.0.113.67", "Ran out of SSH sign-in attempts");

            // 5. Spared: who signed in over SFTP here or at another server, and one's own address.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of("203.0.113.25"));
            KnownPeople.INSTANCE.signedInOverSftp("203.0.113.23");
            KnownPeople.INSTANCE.awaitPendingWrites();
            for (int port = 1; port <= 4; port++) {
                for (String spared : List.of("203.0.113.23", "203.0.113.24", "203.0.113.25")) {
                    asksForNobody(watcher, spared, port);
                    assertThat(service.blockingNow(spared)).as("step 5: %s", spared).isEmpty();
                }
            }

            // 5b. A sign-in at a website spares nobody here: anybody may make an account at some of those.
            KnownPeople.INSTANCE.signedInAtSite("203.0.113.29");
            KnownPeople.INSTANCE.awaitPendingWrites();
            for (int port = 1; port <= 2; port++) {
                asksForNobody(watcher, "203.0.113.29", port);
            }
            assertThat(service.isBannedFromEverything("203.0.113.29")).as("step 5b").isTrue();

            // 6. The spam service is there and says nothing: SSH closes for an hour, and the next try asks again.
            boolean[] answers = {false};
            BanService asking = rule(new AddressUses() {
                @Override
                public AddressUse known(String address) {
                    return null;
                }

                @Override
                public AddressUse ask(String address) {
                    return answers[0] ? AddressUse.ONE_VISITOR : null;
                }

                @Override
                public boolean isConnected() {
                    return true;
                }
            });
            SshAuthWatcher other = watching(tries(asking, () -> true), "");
            for (int port = 1; port <= 3; port++) {
                fails(other, "203.0.113.68", port);
            }
            paused(asking, "203.0.113.68");
            answers[0] = true;
            fails(other, "203.0.113.68", 4);
            refusedEverything(asking, "203.0.113.68", "Failed to log in over SSH 4 times");

            // 7. What this server's SFTP reports comes to the same rule: a name nobody has, not a wrong password.
            HohenheimSecurity.acceptLocalEvent(new SecurityEvent(SecurityEventTypes.SSH_PASSWORD_FAILED, "203.0.113.69",
                Now.millis(), Map.of("lane", "sftp")), new ThreatScorer());
            BanService.INSTANCE.awaitPendingWrites();
            assertThat(BanService.INSTANCE.blockingNow("203.0.113.69")).as("step 7: a customer").isEmpty();
            HohenheimSecurity.acceptLocalEvent(new SecurityEvent(SecurityEventTypes.SSH_INVALID_USER, "203.0.113.69",
                Now.millis(), Map.of("lane", "sftp", "account", "nobody")), new ThreatScorer());
            BanService.INSTANCE.awaitPendingWrites();
            paused(BanService.INSTANCE, "203.0.113.69");

            // 8. Where this server's sshd refuses every password, one tried weighs as a name nobody has: SSH closes at
            //    the first and the second is a ban. One of before that began stays an ordinary failed login, a refused
            //    key says nothing, and who is known is spared. The hourly look that finds it so changes nothing.
            fails(watcher, "203.0.113.80", 1);
            HostShell.Shells shells = HostShell.SHELLS.installed();
            int here = HostModel.localHostId();
            Object capabilities = HostModel.localHostRow().get(HostModel.CAPABILITIES);
            AtomicBoolean refuses = new AtomicBoolean();
            HostShell.SHELLS.install(server -> (script, seconds) ->
                !script.contains(PrivilegedHelper.Verb.SSH_PASSWORDS.token()) ? new HostShell.Result(1, "not here")
                    : new HostShell.Result(0, script.contains("'off'") ? SshPasswords.Sshd.ASKED.line()
                        : (refuses.getAndSet(true) ? "" : "written\n") + SshPasswords.Sshd.REFUSED.line()));
            try {
                UsageTrouble.settleUnread(here, Now.instant());
                Instant since = SshPasswords.refusedHereSince();
                assertThat(since).as("step 8").isNotNull();
                told.clear();
                fails(watcher, "203.0.113.80", 2);
                paused(service, "203.0.113.80");
                fails(watcher, "203.0.113.81", 1);
                paused(service, "203.0.113.81");
                assertThat(service.isBanned("203.0.113.81")).as("step 8: the websites").isFalse();
                assertThat(told).as("step 8").extracting(SecurityEvent::type).containsExactly(
                    BanScope.SSH_PASSWORD_TRIED, BanScope.SSH_PASSWORD_TRIED);
                watcher.consume("Failed publickey for root from 203.0.113.82 port 1 ssh2: RSA SHA256:x");
                watcher.consume("Disconnected from authenticating user root 203.0.113.82 port 1 [preauth]");
                fails(watcher, "203.0.113.23", 9);
                assertThat(service.blockingNow("203.0.113.82")).as("step 8: a key").isEmpty();
                assertThat(service.blockingNow("203.0.113.23")).as("step 8: who signed in").isEmpty();
                Now.setOffset(Duration.ofDays(6));
                UsageTrouble.settleUnread(here, Now.instant());
                assertThat(SshPasswords.refusedHereSince()).as("step 8: the look").isEqualTo(since);
                fails(watcher, "203.0.113.81", 2);
                refusedEverything(service, "203.0.113.81",
                    "Tried a password over SSH, where none is accepted, 2 times within seven days");
                Now.setOffset(Duration.ZERO);

                // 9. Switched off by a person: a wrong password is a wrong password again.
                SshPasswords.SWITCH.switchTo(HostModel.localHostRow(), false);
                fails(watcher, "203.0.113.83", 1);
                fails(watcher, "203.0.113.83", 2);
                assertThat(service.blockingNow("203.0.113.83")).as("step 9").isEmpty();
            } finally {
                HostShell.SHELLS.restoreInstalled(shells);
                ServerRecords.change(here, stored -> stored.set(HostModel.CAPABILITIES, capabilities));
            }
        } finally {
            SecurityEvents.removeSink(sink);
            Now.setOffset(Duration.ZERO);
        }
    }

    @Test
    void aRestartForgetsNoTryBansNobodyByItselfAndVouchesAsOfTheDay() throws Exception {
        BanService service = rule(AddressUses.UNKNOWN);
        LoginTries before = tries(service, () -> true);
        before.failedOverSftp("203.0.113.71", true);
        paused(service, "203.0.113.71");
        LocalDate day = LocalDate.ofInstant(Now.instant().minus(Duration.ofDays(20)), OfficeZone.office());
        LoginTries tries = tries(service, () -> true);
        tries.boot();
        String past = past(Duration.ofDays(25), "Accepted publickey for root from 203.0.113.72 port 9 ssh2")
            + past(Duration.ofDays(20), "Accepted publickey for root from 203.0.113.72 port 10 ssh2")
            + past(Duration.ofDays(8), "Invalid user a from 203.0.113.73 port 11")
            + past(Duration.ofDays(3), "Failed password for root from " + OF_THE_PAST + " port 12 ssh2")
            + past(Duration.ofDays(3), "Connection closed by authenticating user root " + OF_THE_PAST + " port 12 [preauth]")
            + past(Duration.ofDays(2), "Failed password for root from " + OF_THE_PAST + " port 13 ssh2")
            + past(Duration.ofDays(2), "Failed password for root from " + OF_THE_PAST + " port 14 ssh2")
            + past(Duration.ofDays(2), "Invalid user Accepted x for y from 203.0.113.74 port 15")
            + "-- No entries --\\n";
        List<SecurityEvent> told = new CopyOnWriteArrayList<>();
        SecurityEventSink sink = told::add;
        SecurityEvents.addSink(sink);
        try {
            // 1. Reading bans nobody and tells nobody of a try; who signed in is vouched for once, as of that day.
            //    Read twice, as after a first reading that broke off, it counts once.
            SshAuthWatcher watcher = null;
            for (int reading = 0; reading < 2; reading++) {
                CountDownLatch pastKnown = new CountDownLatch(1);
                watcher = watching(tries, past, pastKnown);
                watcher.start();
                assertThat(pastKnown.await(5, TimeUnit.SECONDS)).as("step 1").isTrue();
                watcher.stop();
            }
            assertThat(service.blockingNow(OF_THE_PAST)).as("step 1").isEmpty();
            assertThat(told).as("step 1").singleElement().satisfies(event -> {
                assertThat(event.type()).isEqualTo(FailedLogins.VOUCHED);
                assertThat(event.remoteIp()).isEqualTo("203.0.113.72");
                assertThat(LocalDate.ofInstant(Instant.ofEpochMilli(event.timestampMs()), OfficeZone.office()))
                    .isEqualTo(day);
            });
            assertThat(KnownPeople.INSTANCE.daysOf("203.0.113.72").panel()).as("step 1").isEqualTo(day);

            // 2. The next try counts on from what was tried before: three and one, a name over SFTP and one over SSH.
            //    Of over a week ago nothing counts.
            fails(watcher, OF_THE_PAST, 20);
            refusedEverything(service, OF_THE_PAST, "Failed to log in over SSH 4 times");
            assertThat(activeBan(service, OF_THE_PAST).get(BanModel.EVENT_TYPE)).isEqualTo(BanScope.SSH_SERVER_LOGIN_FAILED);
            asksForNobody(watcher, "203.0.113.71", 21);
            assertThat(service.isBannedFromEverything("203.0.113.71")).as("step 2").isTrue();
            asksForNobody(watcher, "203.0.113.73", 22);
            paused(service, "203.0.113.73");
            asksForNobody(watcher, "203.0.113.72", 23);
            asksForNobody(watcher, "203.0.113.72", 24);
            assertThat(service.blockingNow("203.0.113.72")).as("step 2: who signed in").isEmpty();
        } finally {
            SecurityEvents.removeSink(sink);
        }

        // 3. A journal that cannot be read is said where the server's own trouble stands, until it can.
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.SSH_WATCH_ENABLED, true);
        assertThat(FirewallAttention.sshWatchIssue(new SshAuthWatcher.Snapshot(true, true, null, 0, "no access")))
            .as("step 3").isNotNull();
        assertThat(FirewallAttention.sshWatchIssue(new SshAuthWatcher.Snapshot(true, true, null, 0, null)))
            .as("step 3").isNull();

        // 4. A private server vouches for the address and tells nothing else of its people.
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.REPORTS_NAME_THIS_SERVER, false);
        try {
            SecurityEvent vouch = new SecurityEvent(FailedLogins.VOUCHED, "203.0.113.40", 1, null);
            assertThat(SharedReports.INSTANCE.leaves(vouch)).as("step 4").isTrue();
            assertThat(SharedReports.INSTANCE.detailOf(vouch)).as("step 4").isNull();
            assertThat(SharedReports.INSTANCE.leaves(new SecurityEvent(SecurityEventTypes.AUTH_LOGIN_SUCCEEDED,
                "203.0.113.40", 1, Map.of("account", "x")))).as("step 4").isFalse();
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.REPORTS_NAME_THIS_SERVER, true);
        }
    }

    private static void assertSignal(String line, String expectedType, String expectedIp) {
        SshAuthLine.Signal signal = SshAuthLine.parse(line);
        assertThat(signal).as("recognised: " + line).isNotNull();
        assertThat(signal.eventType()).as("type of: " + line).isEqualTo(expectedType);
        assertThat(signal.ip()).as("address of: " + line).isEqualTo(expectedIp);
    }

    private static Row activeBan(BanService service, String ip) {
        for (Row row : service.listActive()) {
            if (ip.equals(row.get(BanModel.IP))) {
                return row;
            }
        }
        return null;
    }
}
