package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.host.SshKeyLine;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.KeptServerNameModel;
import be.elevenways.hohenheim.server.cms.SystemOperations;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.SshKeys;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.TabPresses;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.zenit.cms.test.support.PanelResourceCalls;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Who signs in to this server over SSH: what the first reading learns, which later sign-in is told and in what words,
 * and the list of keys with what is not known said. What a failed login costs is SshAuthWatchTest's; the ssh-keys arm
 * answers here as its printout says (bound to it by PrivilegedHelperDriftTest).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class SshSignInsJourneyTest extends HohenheimHttpTestBase {

    private static final String USUAL = "SHA256:usual00000000000000000000000000000000000000";
    private static final String OLDER = "SHA256:older00000000000000000000000000000000000000";
    private static final String FRESH = "SHA256:fresh00000000000000000000000000000000000000";
    private static final String PROOF = "SHA256:proof00000000000000000000000000000000000000";
    private static final String AWAY = "SHA256:away000000000000000000000000000000000000000";

    @Test
    void aSignInIsToldOnlyWhereItsKeyItsPlaceOrItsAccountIsNewAndEveryKeySaysWhatIsKnownOfIt() throws Exception {
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostShell.Shells before = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        try {
            TenantConduits.operatorUser();
            AccessContext operator = TenantConduits.operator();
            int server = HostModel.localHostId();
            Object capabilities = server(server).get(HostModel.CAPABILITIES);
            cleanUp.push(() -> {
                Row row = server(server);
                row.set(HostModel.CAPABILITIES, capabilities);
                Models.get(HostModel.class).save(row);
            });
            Box box = new Box();
            HostShell.SHELLS.install(row -> row == null || Objects.equals(row.get(HostModel.ID), server) ? box
                : real.of(row));
            cleanUp.push(() -> HostShell.SHELLS.restoreInstalled(before));
            long changed = Now.instant().minus(Duration.ofDays(20)).getEpochSecond();
            box.says = "key root " + USUAL + " ED25519 whole " + changed + " skerit@archdev\nread";
            SshKeys.readNow(server(server));

            // 1. The first reading of the log learns what is usual, however new it all is, and tells nobody.
            String log = accepted(Duration.ofDays(100), "postgres", "198.51.100.7", USUAL)
                + accepted(Duration.ofDays(3), "root", "198.51.100.7", USUAL)
                + accepted(Duration.ofDays(2), "root", "198.51.100.7", USUAL)
                + accepted(Duration.ofDays(1), "backups", "10.47.0.9", OLDER);
            SshAuthWatcher watcher = started(log);
            assertThat(told()).as("step 1").isEmpty();
            SshSignIns.Memory usual = Objects.requireNonNull(SshSignIns.memoryOf(server(server)));
            assertThat(usual.of("root", USUAL).lately()).as("step 1: counted").isEqualTo(2);
            assertThat(Duration.between(usual.since(), Now.instant()).toDays()).as("step 1: as far as the log goes")
                .isEqualTo(100);

            // 2. An ordinary sign-in is told to nobody: that key from that network, a private one, many at a time.
            for (int port = 1; port <= 20; port++) {
                watcher.consume(line("root", "198.51.100." + port, USUAL, port));
                watcher.consume(line("backups", "10.47.0.9", OLDER, port));
            }
            assertThat(told()).as("step 2").isEmpty();

            // 3. A key never used here is, at once, with whose it is and since when its file has it.
            box.says += "\nkey root " + FRESH + " ED25519 limited " + Now.instant().getEpochSecond() + " eve@nowhere";
            watcher.consume(line("root", "203.0.113.9", FRESH, 700));
            assertThat(told()).as("step 3").singleElement().satisfies(item -> {
                assertThat(title(item)).as("step 3").endsWith(": root signed in with a key never used there");
                assertThat(body(item)).as("step 3").contains(", from 203.0.113.9.",
                    "Nobody signed in from this network in the 30 days before.",
                    "The key has no name: " + FRESH + ", with \"eve@nowhere\" behind it.",
                    "It stands in root's authorized_keys since ", "What was used before ");
            });

            // 4. The same key from there again is usual now.
            watcher.consume(line("root", "203.0.113.9", FRESH, 701));
            assertThat(told()).as("step 4").hasSize(1);

            // 5. The key Hohenheim proves with that keys still get in is its own: told to nobody and not remembered.
            box.says += "\nproof " + PROOF;
            watcher.consume(line("root", "127.0.0.1", PROOF, 800));
            assertThat(told()).as("step 5").hasSize(1);
            assertThat(SshSignIns.memoryOf(server(server)).of("root", PROOF)).as("step 5").isNull();

            // 6. A known key from another network, and on an account nobody signed in on for a hundred days.
            watcher.consume(line("root", "192.0.2.77", USUAL, 900));
            assertThat(told()).as("step 6").hasSize(2);
            assertThat(title(told().getLast())).as("step 6").endsWith(": root signed in from a new place");
            watcher.consume(line("postgres", "192.0.2.78", USUAL, 901));
            assertThat(told()).as("step 6: the network is usual, the account is not").hasSize(3);
            assertThat(title(told().getLast())).as("step 6").endsWith(
                ": somebody signed in as postgres, a quiet account");
            assertThat(body(told().getLast())).as("step 6").contains("Nobody had signed in as postgres since ")
                .doesNotContain("from this network");

            // 7. What happened while Hohenheim was away is told at its next start, and nothing before that again. A key
            //    whose own words name a server kept to chosen people is told without them, and one gone is said gone.
            Row kept = Models.get(KeptServerNameModel.class).createEmptyRow();
            kept.set(KeptServerNameModel.NAME, "gobelinus");
            Models.get(KeptServerNameModel.class).save(kept);
            cleanUp.push(() -> Models.get(KeptServerNameModel.class).find()
                .where(KeptServerNameModel.NAME.eq("gobelinus")).delete());
            box.says += "\nkey root " + AWAY + " RSA whole " + changed + " root@gobelinus";
            SshSignIns.INSTANCE.forgetThisRun();
            watcher = started(log + accepted(Duration.ZERO, "root", "203.0.113.9", AWAY));
            assertThat(told()).as("step 7").hasSize(4);
            assertThat(body(told().getLast())).as("step 7").contains("The key has no name: " + AWAY + ".")
                .doesNotContain("gobelinus");

            // 8. Every key at every account: named by a person, else by nobody, and what is not known said so.
            SshKeyLine usualLine = lineOf(server, USUAL, operator);
            assertThat(List.of(usualLine.name(), usualLine.account(), usualLine.from()))
                .as("step 8").containsExactly("No name (skerit@archdev)", "root", "192.0.2.77, 198.51.100.20, "
                    + "198.51.100.19, 198.51.100.18, 198.51.100.17");
            assertThat(usualLine.added()).as("step 8").startsWith("Before ").endsWith(", not known when");
            assertThat(lineOf(server, FRESH, operator).limited()).as("step 8").isEqualTo("With limits of its own");
            assertThat(lineOf(server, FRESH, operator).added()).as("step 8: since a reading").doesNotContain("known");
            assertThat(lineOf(server, AWAY, operator).name()).as("step 8").doesNotContain("gobelinus");
            TabPresses.press(usualLine.rename(), Map.of(SystemOperations.SSH_KEY_NAME.getName(), "Jelle, archdev"),
                operator);
            assertThat(lineOf(server, USUAL, operator).name()).as("step 8").isEqualTo("Jelle, archdev");

            // 9. Told to nobody once a person switches it off; the sign-in is remembered all the same.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.SSH_SIGN_INS_TOLD, false);
            cleanUp.push(() -> Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.SSH_SIGN_INS_TOLD, true));
            watcher.consume(line("newcomer", "203.0.114.1", OLDER, 950));
            assertThat(told()).as("step 9").hasSize(4);
            assertThat(SshSignIns.memoryOf(server(server)).of("newcomer", OLDER)).as("step 9").isNotNull();
        } finally {
            while (!cleanUp.isEmpty()) {
                cleanUp.pop().run();
            }
            SshSignIns.INSTANCE.forgetThisRun();
        }
    }

    private static Row server(int id) {
        return Models.get(HostModel.class).find().noCache().where(HostModel.ID.eq(id)).first();
    }

    /** A watch that has read this log of before its start. */
    private static SshAuthWatcher started(String log) throws InterruptedException {
        SshAuthWatcher watcher = new SshAuthWatcher(() -> {
            throw new IOException("not followed here");
        }, () -> Subprocess.of("printf", log).streamStdout().start(), (type, ip) -> { }, new SshAuthWatcher.Logins() {
            @Override
            public void signedInAs(SshAuthLine.SignIn signIn, Instant at, boolean live) {
                SshSignIns.INSTANCE.signedIn(signIn, at, live);
            }

            @Override
            public void pastKnown() {
                SshSignIns.INSTANCE.pastKnown();
            }
        }, Pace.Pause.REAL);
        assertThat(watcher.readPast()).isTrue();
        SshSignIns.INSTANCE.pastKnown();
        SshSignIns.INSTANCE.awaitJudged();
        return watcher;
    }

    private static String line(String account, String ip, String key, int port) {
        return "Accepted publickey for " + account + " from " + ip + " port " + port + " ssh2: ED25519 " + key;
    }

    private static String accepted(Duration ago, String account, String ip, String key) {
        return Now.instant().minus(ago).getEpochSecond() + ".123456 host sshd-session[7]: "
            + line(account, ip, key, 40000) + "\\n";
    }

    /** @return what the administrator was told of sign-ins, oldest first, once every one of them is judged */
    private static List<Row> told() throws InterruptedException {
        SshSignIns.INSTANCE.awaitJudged();
        return new ArrayList<>(Models.get(NotificationInboxModel.class).find().noCache()
            .where(NotificationInboxModel.REPEAT_KEY.contains(NotificationEvents.SSH_SIGN_IN_NEW.token() + ":")).all()
            .stream().sorted((one, other) -> one.get(NotificationInboxModel.ID)
                .compareTo(other.get(NotificationInboxModel.ID))).toList());
    }

    private static String title(Row item) {
        return item.get(NotificationInboxModel.TITLE);
    }

    private static String body(Row item) {
        return item.get(NotificationInboxModel.BODY);
    }

    @SuppressWarnings("unchecked")
    private static SshKeyLine lineOf(int server, String key, AccessContext reader) {
        SshKeys.readNow(server(server));
        Map<String, Object> tab = ((RenderTemplateResult) PanelResourceCalls.tab(HohenheimSlugs.ADMIN,
            HohenheimSlugs.HOSTS, server, HohenheimSlugs.Tab.SSH_KEYS, reader).result()).get();
        return ((List<SshKeyLine>) tab.get("keys")).stream().filter(line -> line.whole().equals(key)).findFirst()
            .orElseThrow();
    }

    /** The server's own helper, which says its keys and nothing else. */
    private static final class Box implements HostShell {

        String says = "read";

        @Override
        public Result run(String script, long timeoutSeconds) {
            return script.contains(" " + PrivilegedHelper.Verb.SSH_KEYS.token()) ? new Result(0, this.says)
                : new Result(1, "not on this machine");
        }
    }
}
