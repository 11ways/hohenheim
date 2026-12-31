package be.elevenways.hohenheim.server.security;

import java.nio.file.Files;
import be.elevenways.hohenheim.model.SshSignInModel;
import be.elevenways.hohenheim.model.SshProgramModel;
import com.microsoft.playwright.Locator;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import org.checkerframework.checker.nullness.qual.Nullable;
import java.nio.file.Path;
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
import be.elevenways.hohenheim.test.HohenheimTestBase;
import com.microsoft.playwright.Page;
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
 * answers here as its printout says (bound to it by PrivilegedHelperDriftTest). Pictures of the list, the name's dialog
 * and the messages: build/ssh-sign-ins.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class SshSignInsJourneyTest extends HohenheimTestBase {

    private static final String USUAL = "SHA256:usual00000000000000000000000000000000000000";
    private static final String OLDER = "SHA256:older00000000000000000000000000000000000000";
    private static final String FRESH = "SHA256:fresh00000000000000000000000000000000000000";
    private static final String PROOF = "SHA256:proof00000000000000000000000000000000000000";
    private static final Path SHOTS = Path.of("build", "ssh-sign-ins");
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
            // One of the operator's own places by its name, and a country's networks.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of("office.example.net"));
            NeverBanHostnames.INSTANCE.setResolver(hostname -> List.of("10.47.0.9"));
            NeverBanHostnames.INSTANCE.refresh();
            KnownCountries.holding(Map.of("DE", List.of("203.0.113.0-203.0.113.255")));
            cleanUp.push(() -> {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of());
                NeverBanHostnames.INSTANCE.setResolver(null);
                NeverBanHostnames.INSTANCE.resetForTests();
                KnownCountries.forget();
            });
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
                assertThat(body(item)).as("step 3").contains(", from 203.0.113.9 (Germany).",
                    "Nobody signed in from this network in the 30 days before.",
                    "The key has no name: " + SshKeys.shortOf(FRESH) + ", with \"eve@nowhere\" behind it.",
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
            assertThat(body(told().getLast())).as("step 7").contains("The key has no name: " + SshKeys.shortOf(AWAY) + ".")
                .doesNotContain("gobelinus");

            // A sign-in from one of the operator's own places says which.
            watcher.consume(line("deploy", "10.47.0.9", USUAL, 940));
            assertThat(told()).as("step 7: an own place").hasSize(5);
            assertThat(body(told().getLast())).as("step 7").contains(", from office.example.net (10.47.0.9).");

            // 8. Every key at every account: named by a person, else by nobody, and what is not known said so.
            SshKeyLine usualLine = lineOf(server, USUAL, operator);
            assertThat(List.of(usualLine.name(), usualLine.account(), usualLine.from()))
                .as("step 8").containsExactly("No name (skerit@archdev)", "root", "192.0.2.77, 198.51.100.20, "
                    + "198.51.100.19, 198.51.100.18, 198.51.100.17");
            assertThat(usualLine.added()).as("step 8").startsWith("Before ");
            box.says += "\nkey backups " + OLDER + " ED25519 whole " + changed + " backup";
            assertThat(lineOf(server, OLDER, operator).from()).as("step 8: an own place").isEqualTo("office.example.net");
            assertThat(lineOf(server, FRESH, operator).limited()).as("step 8").isEqualTo("With limits of its own");
            assertThat(lineOf(server, FRESH, operator).added()).as("step 8: since a reading").doesNotContain("known");
            assertThat(lineOf(server, AWAY, operator).name()).as("step 8").doesNotContain("gobelinus");
            TabPresses.press(usualLine.rename(), Map.of(SystemOperations.SSH_KEY_NAME.getName(), "Jelle, archdev"),
                operator);
            assertThat(lineOf(server, USUAL, operator).name()).as("step 8").isEqualTo("Jelle, archdev");

            // A reading cut off as this process stops says nothing of the machine: what it said before stands.
            Row asked = server(server);
            SshKeys.State stood = SshKeys.stateOf(asked);
            String says = box.says;
            box.says = null;
            SshKeys.settle(asked, Now.instant().plus(Duration.ofHours(2)));
            assertThat(Thread.interrupted()).as("step 8: it was asked").isTrue();
            assertThat(SshKeys.stateOf(asked)).as("step 8: cut off").isEqualTo(stood);
            box.says = says;

            // 8b. A key of one command has one row a day, whichever of sshd's log and the recorder speaks first, two at
            //     once included and a log read again after a start too; only one that was handed over by then stays.
            oneRowADay(cleanUp);

            // 9. Told to nobody once a person switches it off; the sign-in is remembered all the same.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.SSH_SIGN_INS_TOLD, false);
            cleanUp.push(() -> Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.SSH_SIGN_INS_TOLD, true));
            watcher.consume(line("newcomer", "203.0.114.1", OLDER, 950));
            assertThat(told()).as("step 9").hasSize(5);
            assertThat(SshSignIns.memoryOf(server(server)).of("newcomer", OLDER)).as("step 9").isNotNull();

            // 10. In the panel: the list with the name's dialog, and under each message what may be done about it. An
            //     address nobody may block, one of our own, offers no block.
            this.draw(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, server,
                    HohenheimSlugs.Tab.SSH_KEYS).toUrl(), "keys", () -> {
                page.locator("[data-hh-ssh-key='" + FRESH + "'] button").click();
                page.locator("[role=alertdialog], [role=dialog]").last().waitFor();
            });
            this.draw("/admin/inbox", "messages", null);
            page.context().setExtraHTTPHeaders(Map.of());
            navigateToApp("/admin/inbox");
            assertThat(page.locator(".hh-alert-ways").filter(new Locator.FilterOptions().setHasText("See the keys"))
                .count()).as("step 10").isEqualTo(5);
            assertThat(page.getByText("See the keys").first().getAttribute("href")).as("step 10").isEqualTo(
                CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, server, HohenheimSlugs.Tab.SSH_KEYS).toUrl());
            assertThat(page.getByText("Block this address").count()).as("step 10").isEqualTo(4);
            page.locator(".znt-line-words").filter(new Locator.FilterOptions().setHasText(SshKeys.shortOf(FRESH)))
                .getByText("Block this address").click();
            page.waitForURL("**/admin/bans/**");
            assertThat(List.of(page.locator("input[name=ip]").inputValue(), page.locator("input[name=reason]").inputValue()))
                .as("step 10").containsExactly("203.0.113.9", "A new SSH sign-in as root");
        } finally {
            while (!cleanUp.isEmpty()) {
                cleanUp.pop().run();
            }
            SshSignIns.INSTANCE.forgetThisRun();
        }
    }

    /** Draws a page in both languages at a desktop's and a phone's width, and what a press on it opens. */
    private void draw(String path, String name, @Nullable Runnable press) {
        for (String language : List.of("en", "nl")) {
            for (int width : List.of(1440, 390)) {
                page.context().setExtraHTTPHeaders(Map.of("Accept-Language", language));
                page.setViewportSize(width, 900);
                navigateToApp(path);
                shoot(name + "-" + language + "-" + width);
                if (press != null) {
                    press.run();
                    shoot(name + "-pressed-" + language + "-" + width);
                }
            }
        }
        page.setViewportSize(1440, 900);
    }

    private void shoot(String name) {
        page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve(name + ".png")).setFullPage(true));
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
            if (this.says == null) {
                Thread.currentThread().interrupt();
                return new Result(1, "the host command was interrupted");
            }
            return script.contains(" " + PrivilegedHelper.Verb.SSH_KEYS.token()) ? new Result(0, this.says)
                : new Result(1, "not on this machine");
        }
    }
    private static void oneRowADay(Deque<Runnable> cleanUp) throws Exception {
        String from = "203.0.113.50";
        cleanUp.push(() -> {
            Models.get(SshProgramModel.class).find().delete();
            Models.get(SshSignInModel.class).find().delete();
        });
        Instant start = Now.instant();
        KernelRecords kernel = new KernelRecords(Files.createTempDirectory("ssh-day"), start);
        for (long process : List.of(5001L, 5002L, 5003L, 5004L)) {
            if (process != 5002) {
                logSays(process, start.plusMillis(process), false);
            }
            if (process == 5003) {
                continue;   // the next one signs in before the recorder says anything of this one
            }
            for (long each : process == 5004 ? List.of(5003L, 5004L) : List.of(process)) {
                kernel.write(kernel.login(each, each), kernel.sshd("USER_START", each, each, "root", from),
                    kernel.run(each, "borg", "serve"));
            }
            kernel.follow();
            if (process == 5002) {
                assertThat(SshRecords.INSTANCE.after(0, 300)).as("step 8b: waits for the log")
                    .noneMatch(row -> row.has(SshSignInModel.ACCOUNT) && row.get(SshSignInModel.PROCESS) == 5002L);
                logSays(process, start.plusMillis(process), false);
            }
        }
        logSays(5003, start.plusMillis(5003), true);
        List<Row> day = Models.get(SshSignInModel.class).find().noCache().where(SshSignInModel.ADDRESS.eq(from)).all();
        assertThat(day).as("step 8b").singleElement().satisfies(row -> {
            assertThat(List.of(row.get(SshSignInModel.TIMES), row.get(SshSignInModel.STARTED))).containsExactly(4, 4);
            assertThat(Models.get(SshProgramModel.class).find().noCache()
                .where(SshProgramModel.SIGN_IN_ID.eq(row.get(SshSignInModel.ID))).all()).singleElement()
                .satisfies(program -> assertThat(program.get(SshProgramModel.TIMES)).isEqualTo(4));
        });

        kernel.write(kernel.login(5005, 5005), kernel.sshd("USER_START", 5005, 5005, "root", from));
        kernel.follow();
        Now.setOffset(Duration.ofSeconds(2));
        assertThat(SshRecords.INSTANCE.after(0, 300)).as("step 8b: handed over")
            .anyMatch(row -> row.has(SshSignInModel.ACCOUNT) && row.get(SshSignInModel.PROCESS) == 5005L);
        logSays(5005, start.plusMillis(5005), false);
        Now.setOffset(Duration.ZERO);
        assertThat(Models.get(SshSignInModel.class).find().noCache().where(SshSignInModel.ADDRESS.eq(from)).all())
            .as("step 8b: never taken back").extracting(row -> row.get(SshSignInModel.TIMES)).containsExactlyInAnyOrder(4, 1);
    }

    private static void logSays(long process, Instant at, boolean again) {
        SshRecords.INSTANCE.signedIn(new SshAuthLine.SignIn(new SshAuthLine.Connection("203.0.113.50", "4000"), "root",
            FRESH, process), at, "", null, again);
    }

}
