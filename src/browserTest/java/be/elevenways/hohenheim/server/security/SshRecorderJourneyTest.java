package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.SshProgramModel;
import be.elevenways.hohenheim.model.SshRecorderModel;
import be.elevenways.hohenheim.model.SshSignInModel;
import be.elevenways.hohenheim.server.host.SshRecording.Standing;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.ArgumentMask;
import com.microsoft.playwright.Page;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What was started after an SSH sign-in, from the kernel's own records (as a Debian 13 wrote them) to the pages: whose a
 * record is, what is left out, what is blanked, what a restart and a lost file do, and what a copy of another server
 * may and may not change. The helper's arm is PrivilegedHelperDriftTest's; the hand-over between two servers is
 * LinkedServersJourneyTest's. Pictures: build/ssh-recordings.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class SshRecorderJourneyTest extends HohenheimTestBase {

    private static final Path SHOTS = Path.of("build", "ssh-recordings");
    private static final String KEY = "SHA256:Qm3xT0bV0000000000000000000000000000000000";

    private int serial = 100;
    private Instant clock;

    @Test
    void whatIsStartedAfterASignInIsKeptUnderItWithNothingSecretInIt(@TempDir Path folder) throws Exception {
        TenantConduits.operatorUser();
        SshRecorder recorder = new SshRecorder(folder, (session, seen) -> session == 58
            ? new AuditTrail.Opened(58, seen.minus(Duration.ofDays(9)), 77, "root", "77.109.82.95") : null);
        this.clock = Now.instant().minusSeconds(3_600);
        Path first = folder.resolve("000000001000-000000");
        try {
            // 1. sshd's own work before anybody is in, a cron job and a failed try leave nothing; the sign-in and its
            //    programs do, in the words they were started with.
            write(first, login(3, 17972), run(3, "run-parts", "--lsbsysinit", "/etc/update-motd.d"),
                sshd("USER_START", 3, 17972, "root", "185.220.101.47"),
                run(3, "uname", "-a"), run(3, "sh", "-c", "echo \"a b\" > /tmp/x"),
                login(11, 39334), cron(11, 39334), run(11, "/usr/bin/id", "-u"));
            this.readAll(recorder);
            Row signIn = only();
            SshRecords.INSTANCE.signedIn(new SshAuthLine.SignIn(new SshAuthLine.Connection("185.220.101.47", "4000"), "root",
                KEY, 17972), signIn.get(SshSignInModel.SIGNED_IN_AT), "key,place", null);
            signIn = only();
            assertThat(List.of(signIn.get(SshSignInModel.WAY), signIn.get(SshSignInModel.ADDRESS),
                signIn.get(SshSignInModel.STARTED), signIn.get(SshSignInModel.RECORDED))).as("step 1")
                .containsExactly(KEY, "185.220.101.47", 2, true);
            assertThat(commands(signIn)).as("step 1").containsExactly("uname -a", "sh -c \"echo \\\"a b\\\" > /tmp/x\"");

            // 2. What is secret is blanked before it is kept, by its name and by its value.
            write(first, run(3, "mysql", "-u", "root", "-phunter2hunter2", "-e", "show databases"),
                run(3, "curl", "-H", "Authorization: Bearer abcdef", "https://x.be"));
            this.readAll(recorder);
            assertThat(commands(signIn)).as("step 2").contains(
                "mysql -u root -p" + ArgumentMask.MASKED + " -e \"show databases\"");
            assertThat(String.join("\n", commands(signIn))).as("step 2").doesNotContain("hunter2", "abcdef");

            // 3. The same again is one row with how often; a watched file is said by its whole path, however it was named.
            write(first, run(3, "uname", "-a"), run(3, "uname", "-a"), changed(3, "/root/.ssh", "authorized_keys", "hohenheim-in"),
                changed(3, "/", "/etc/cron.d/x", "hohenheim-starts"));
            this.readAll(recorder);
            Row uname = programs(signIn).getFirst();
            assertThat(uname.get(SshProgramModel.TIMES)).as("step 3").isEqualTo(3);
            assertThat(commands(signIn)).as("step 3").contains("/root/.ssh/authorized_keys", "/etc/cron.d/x");
            assertThat(only().get(SshSignInModel.STARTED)).as("step 3").isEqualTo(6);
            assertThat(only().get(SshSignInModel.FILES)).as("step 3").isEqualTo(2);

            // 4. A restart reads on where it was: nothing twice, nothing missed, half a line waited for.
            Files.writeString(first, "type=SYSCALL msg=au", StandardOpenOption.APPEND);
            SshRecords.INSTANCE.forgetThisRun();
            SshRecorder again = new SshRecorder(folder, (session, seen) -> null);
            this.readAll(again);
            assertThat(only().get(SshSignInModel.STARTED)).as("step 4").isEqualTo(6);

            // 5. A sign-in from before the recorder, that a multiplexer lives on in, is found; the end of one is kept.
            Files.writeString(folder.resolve("000000001000-000001"), run(58, "git", "status"));
            Files.writeString(first, "dit(1.000:1): x\n", StandardOpenOption.APPEND);
            write(first, sshd("USER_END", 3, 17972, "root", "185.220.101.47"));
            this.readAll(recorder);
            assertThat(Models.get(SshSignInModel.class).find().where(SshSignInModel.PROCESS.eq(77L)).first()
                .get(SshSignInModel.STARTED)).as("step 5").isEqualTo(1);
            assertThat(find(signIn).get(SshSignInModel.ENDED_AT)).as("step 5").isNotNull();

            // 6. A copy: its text and first moment stay, its counts only rise, and another server's row is not its to change.
            Row link = link("Feeny");
            Row copied = copyOf(signIn);
            SshRecords.INSTANCE.copy(link, List.of(copied), List.of(), 10, Standing.ON);
            UUID there = copied.get(SshSignInModel.ID);
            Row less = Models.get(SshSignInModel.class).find().noCache().where(SshSignInModel.ID.eq(there)).first();
            less.set(SshSignInModel.STARTED, 1);
            less.set(SshSignInModel.ADDRESS, "10.0.0.1");
            SshRecords.INSTANCE.copy(link, List.of(less, find(signIn)), List.of(), 5, Standing.ON);
            Row held = Models.get(SshSignInModel.class).find().noCache().where(SshSignInModel.ID.eq(there)).first();
            assertThat(List.of(held.get(SshSignInModel.STARTED), held.get(SshSignInModel.ADDRESS))).as("step 6")
                .containsExactly(6, "185.220.101.47");
            assertThat(find(signIn).get(SshSignInModel.SERVER_ID)).as("step 6").isNull();
            assertThat(SshRecords.recorder(link.get(LinkedServerModel.ID)).get(SshRecorderModel.HAVE)).as("step 6").isEqualTo(10);

            // 7. The pages, in both languages at both widths.
            this.draw("/admin/" + HohenheimSlugs.SSH_SIGN_INS, "list");
            this.draw(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SSH_SIGN_INS, signIn.get(SshSignInModel.ID), HohenheimSlugs.SSH_PROGRAMS).toUrl(),
                "sign-in");
            page.context().setExtraHTTPHeaders(Map.of());
            navigateToApp("/admin/" + HohenheimSlugs.SSH_SIGN_INS);
            assertThat(page.locator("main").innerText()).as("step 7").contains("185.220.101.47", "new key", "New place",
                "Feeny", "Where the records are kept");
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SSH_SIGN_INS, signIn.get(SshSignInModel.ID), HohenheimSlugs.SSH_PROGRAMS).toUrl());
            assertThat(page.locator("main").innerText()).as("step 7").contains("What was started", "uname -a",
                "3 times, last at", "/root/.ssh/authorized_keys was changed", "One of the files that say who gets in.",
                "whoever is root on it could wipe it");
            page.locator("main").getByText("More", new com.microsoft.playwright.Locator.GetByTextOptions().setExact(true)).first().click();
            page.getByText("Block this address").last().waitFor();

            // 8. Nobody but the people of a server kept to them finds its rows.
            Row kept = Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(link.get(LinkedServerModel.ID))).first();
            kept.set(LinkedServerModel.KEPT_SINCE, Now.instant());
            Models.get(LinkedServerModel.class).save(kept);
            navigateToApp("/admin/" + HohenheimSlugs.SSH_SIGN_INS);
            assertThat(page.locator("main").innerText()).as("step 8").doesNotContain("Feeny");
            assertThat(page.navigate(baseUrl() + CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SSH_SIGN_INS, there, HohenheimSlugs.SSH_PROGRAMS).toUrl())
                .status()).as("step 8").isEqualTo(404);
        } finally {
            Models.get(SshProgramModel.class).find().delete();
            Models.get(SshSignInModel.class).find().delete();
            Models.get(SshRecorderModel.class).find().delete();
            Models.get(LinkedServerModel.class).find().where(LinkedServerModel.NAME.eq("Feeny")).delete();
            SshRecords.INSTANCE.forgetThisRun();
        }
    }

    // -- the kernel's records ----------------------------------------------------------------------------------------

    private String stamp() {
        this.clock = this.clock.plusMillis(40);
        return "msg=audit(" + this.clock.getEpochSecond() + "." + String.format("%03d", this.clock.toEpochMilli() % 1000) + ":" + ++this.serial + "): ";
    }

    private String login(long session, long process) {
        return "type=LOGIN " + this.stamp() + "pid=" + process + " uid=0 subj=unconfined old-auid=4294967295 auid=0 tty=(none) "
            + "old-ses=4294967295 ses=" + session + " res=1\n";
    }

    private String sshd(String type, long session, long process, String account, String ip) {
        return "type=" + type + " " + this.stamp() + "pid=" + process + " uid=0 auid=0 ses=" + session + " subj=unconfined "
            + "msg='op=PAM:session_open grantors=pam_selinux,pam_env acct=\"" + account + "\" exe=\"/usr/lib/openssh/sshd-session\" "
            + "hostname=" + ip + " addr=" + ip + " terminal=ssh res=success'\n";
    }

    private String cron(long session, long process) {
        return "type=USER_START " + this.stamp() + "pid=" + process + " uid=0 auid=0 ses=" + session + " subj=unconfined "
            + "msg='op=PAM:session_open grantors=pam_env acct=\"root\" exe=\"/usr/sbin/cron\" hostname=? addr=? terminal=cron res=success'\n";
    }

    private String call(String stamp, long session, String key) {
        return "type=SYSCALL " + stamp + "arch=c000003e syscall=59 success=yes exit=0 a0=5594 a1=5594 a2=5594 a3=0 items=3 "
            + "ppid=17995 pid=21999 auid=0 uid=0 gid=0 euid=0 suid=0 fsuid=0 egid=0 sgid=0 fsgid=0 tty=(none) ses=" + session
            + " comm=\"x\" exe=\"/usr/bin/x\" subj=unconfined key=\"" + key + "\"\n";
    }

    private String run(long session, String... arguments) {
        String stamp = this.stamp();
        StringBuilder said = new StringBuilder("type=EXECVE " + stamp + "argc=" + arguments.length);
        for (int i = 0; i < arguments.length; i++) {
            // The kernel writes a word with a space or a quote in it as the digits of its bytes.
            boolean plain = arguments[i].chars().allMatch(each -> each > 0x20 && each < 0x7f && each != '"');
            said.append(" a").append(i).append('=').append(plain ? "\"" + arguments[i] + "\"" : java.util.HexFormat.of()
                .withUpperCase().formatHex(arguments[i].getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        }
        return this.call(stamp, session, "hohenheim-run") + said + "\ntype=EOE " + stamp + "\n";
    }

    private String changed(long session, String from, String name, String key) {
        String stamp = this.stamp();
        return this.call(stamp, session, key) + "type=CWD " + stamp + "cwd=\"" + from + "\"\n"
            + "type=PATH " + stamp + "item=0 name=\"/etc\" inode=74 dev=08:02 mode=040755 nametype=PARENT cap_fp=0\n"
            + "type=PATH " + stamp + "item=1 name=\"" + name + "\" inode=75 dev=08:02 mode=0100644 nametype=CREATE cap_fp=0\n"
            + "type=EOE " + stamp + "\n";
    }

    private static void write(Path file, String... records) throws Exception {
        Files.writeString(file, String.join("", records), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /** Reads until nothing is left, and once more as long as an open record is waited for. */
    private void readAll(SshRecorder recorder) throws Exception {
        for (int quiet = 0; quiet < 4;) {
            quiet = recorder.readOnce() ? 0 : quiet + 1;
        }
    }

    // -- what is kept ------------------------------------------------------------------------------------------------

    private static Row only() {
        List<Row> rows = Models.get(SshSignInModel.class).find().noCache().all();
        assertThat(rows).hasSize(1);
        return rows.getFirst();
    }

    private static Row find(Row signIn) {
        return Models.get(SshSignInModel.class).find().noCache().where(SshSignInModel.ID.eq(signIn.get(SshSignInModel.ID))).first();
    }

    private static List<Row> programs(Row signIn) {
        return Models.get(SshProgramModel.class).find().noCache().where(SshProgramModel.SIGN_IN_ID.eq(signIn.get(SshSignInModel.ID)))
            .orderBy(SshProgramModel.FIRST_AT, SortOrder.ASC).all();
    }

    private static List<String> commands(Row signIn) {
        return programs(signIn).stream().map(program -> program.get(SshProgramModel.COMMAND)).toList();
    }

    /** The sign-in as another server would hand over one of its own like it. */
    private static Row copyOf(Row signIn) {
        Row of = find(signIn);
        Row row = Models.get(SshSignInModel.class).createEmptyRow();
        for (var field : SshSignInModel.SCHEMA.getFields().values()) {
            row.set(field.getName(), (Object) of.get(field));
        }
        row.set(SshSignInModel.ID, be.elevenways.protoblast.common.util.Uuids.v7());
        return row;
    }

    private static Row link(String name) {
        Row link = Models.get(LinkedServerModel.class).createEmptyRow();
        link.set(LinkedServerModel.NAME, name);
        link.set(LinkedServerModel.BASE_URL, "https://feeny.example.net");
        link.set(LinkedServerModel.ROLE, LinkRole.MANAGES.token());
        link.set(LinkedServerModel.LINK_KEY, "k".repeat(40));
        link.set(LinkedServerModel.LINK_KEY_DIGEST, "digest-of-feeny");
        link.set(LinkedServerModel.CONFIRMED_AT, Now.instant());
        Models.get(LinkedServerModel.class).save(link);
        return link;
    }

    private void draw(String path, String name) {
        for (String language : List.of("en", "nl")) {
            for (int width : List.of(1440, 390)) {
                page.context().setExtraHTTPHeaders(Map.of("Accept-Language", language));
                page.setViewportSize(width, 900);
                navigateToApp(path);
                page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve(name + "-" + language + "-" + width + ".png"))
                    .setFullPage(true));
            }
        }
        page.setViewportSize(1440, 900);
    }
}
