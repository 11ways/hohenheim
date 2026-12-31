package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostAlerts;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.MachineSwitch;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.SshPasswords;
import be.elevenways.hohenheim.server.task.KeepSshPenalties;
import be.elevenways.hohenheim.server.traffic.UsageCounting;
import be.elevenways.hohenheim.server.traffic.UsageTrouble;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TabPresses;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.TrafficFixtures;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.common.render.panel.RecordHeadState;
import be.elevenways.zenit.cms.test.support.PanelResourceCalls;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.AccessContext;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static be.elevenways.hohenheim.server.cms.CoolingWorld.machine;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A server's sshd refusing every password it asks for: when Hohenheim starts it by itself, who keeps it from that, and
 * what a person switches and reads, minute by minute. What it makes a tried password weigh is SshAuthWatchTest's.
 *
 * AIDEV-NOTE: the ssh-passwords arm answers here as its printout says (bound to it by PrivilegedHelperDriftTest). What
 * it does to a real sshd was tried by hand on 2026-12-30 (OpenSSH 10.0p1): a right password refused as slowly as a
 * wrong one, keys in before and after, and what stood back after a failed proof, a kill and a dead sshd.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class SshPasswordsJourneyTest extends HohenheimHttpTestBase {

    @Test
    void aServersSshRefusesEveryPasswordOnceNobodyCanUseOneOrAPersonSaysSo() throws Exception {
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        try {
            TrafficFixtures.countUnder(cleanUp, "passwords-" + tag);
            String name = "passwords-" + tag;
            int id = machine(name, cleanUp);
            cleanUp.push(() -> UsageCounting.retain(Set.of(), Set.of()));
            Box box = new Box();
            HostShell.SHELLS.install(server -> server != null && Objects.equals(server.get(HostModel.ID), id) ? box
                : real.of(server));
            cleanUp.push(() -> HostShell.SHELLS.restoreInstalled(shellsBefore));
            AccessContext operator = TenantConduits.operator();
            CoolingWorld.Minutes minutes = new CoolingWorld.Minutes(
                Now.instant().truncatedTo(ChronoUnit.HOURS).plus(Duration.ofDays(2)));

            // 1. Somebody still has a password: nothing starts by itself, and who it is needs attention, alerted once.
            //    A program that lets accounts of its own in is said as that program, never as a person's name.
            box.answer = SshPasswords.Sshd.PEOPLE.line() + " roel,jan,pam_winbind";
            minutes.readWith(id, 0, "");
            assertThat(box.calls).as("step 1: on, unless somebody could").containsExactly("auto");
            String still = "roel, jan and Samba's accounts (pam_winbind in /etc/pam.d) can still sign in with";
            assertThat(line(id, operator)).as("step 1").isEqualTo("Passwords over SSH: not refused yet, as " + still
                + " one. ssh_passwords=on refuses them all.");
            assertThat(attention(id)).as("step 1").singleElement().asString().startsWith("The SSH of " + name
                + " does not refuse every password | " + still + " a password");
            assertThat(judged(id)).as("step 1").isEqualTo("warning");

            // 2. Asked again a quarter of an hour later, not before; their passwords gone it starts, and nothing is wrong.
            box.answer = null;
            minutes.readWith(id, 14, "");
            assertThat(box.calls).as("step 2: not yet").hasSize(1);
            minutes.readWith(id, 15, "");
            assertThat(box.calls).as("step 2").containsExactly("auto", "auto");
            assertThat(line(id, operator)).as("step 2").isEqualTo(
                "Passwords over SSH: asked for and all refused (ssh_passwords=on).");
            assertThat(attention(id)).as("step 2").isEmpty();
            assertThat(judged(id)).as("step 2").isEqualTo("clear");

            // 3. Looked at again each hour, which puts back what a hand edit took away.
            minutes.readWith(id, 74, "");
            assertThat(box.calls).as("step 3: not within the hour").hasSize(2);
            minutes.readWith(id, 75, "");
            assertThat(box.calls).as("step 3").hasSize(3);

            // 4. server_set takes on or off alone; off leaves sshd as its own files say, by whom, and is no trouble.
            assertThatThrownBy(() -> SshPasswords.SWITCH.fromTool(CoolingWorld.server(id), "maybe")).as("step 4")
                .hasMessageContaining("maybe");
            SshPasswords.SWITCH.fromTool(CoolingWorld.server(id), MachineSwitch.OFF).run();
            assertThat(box.calls.getLast()).as("step 4: told in the call").isEqualTo("off");
            assertThat(line(id, operator)).as("step 4").startsWith("Passwords over SSH: asked for, and a right one is"
                + " accepted where sshd allows it (ssh_passwords=off).");
            assertThat(attention(id)).as("step 4").isEmpty();

            // 4a. Who got a password while it is off is read, and named by the question before anybody switches it on.
            box.has = " jan";
            minutes.readWith(id, 160, "");
            assertThat(line(id, operator)).as("step 4a").startsWith(
                "Passwords over SSH: asked for, and jan can sign in with one (ssh_passwords=off).");
            assertThat(CoolingWorld.say(press(id, operator).confirmation().body())).as("step 4a").startsWith(
                "jan can still sign in here with a password and no longer will.");

            // 5. Pressed by a person in the menu of the server's page: on, whoever still has a password.
            box.answer = SshPasswords.Sshd.PEOPLE.line() + " roel";
            InvokeActionState on = press(id, operator);
            assertThat(CoolingWorld.say(on.label())).as("step 5").isEqualTo("Refuse every password over SSH");
            TabPresses.press(on, Map.of(), operator);
            assertThat(box.calls.getLast()).as("step 5: a person's on asks for nobody").isEqualTo("on");
            assertThat(line(id, operator)).as("step 5").startsWith("Passwords over SSH: asked for and all refused");
            assertThat(CoolingWorld.say(press(id, operator).label())).as("step 5: the other way now")
                .isEqualTo("Stop refusing every password over SSH");

            // 6. The server puts everything back as no key got in: said in its words, and never that it refuses them.
            box.refusal = "no key got in over a new connection after it, so what stood is back: Permission denied";
            minutes.readWith(id, 180, "");
            assertThat(line(id, operator)).as("step 6").isEqualTo("Passwords over SSH: the server could not be changed: "
                + box.refusal + ".");
            assertThat(attention(id)).as("step 6").singleElement().asString().contains(box.refusal);
            box.refusal = null;
            minutes.readWith(id, 195, "");
            assertThat(attention(id)).as("step 6: tried again").isEmpty();

            // 7. No answer at all establishes nothing: what it last said stands, and the next minute asks again.
            box.silent = true;
            int asked = box.calls.size();
            minutes.readWith(id, 255, "");
            minutes.readWith(id, 256, "");
            assertThat(box.calls).as("step 7").hasSize(asked + 2);
            assertThat(line(id, operator)).as("step 7").startsWith("Passwords over SSH: asked for and all refused");
            box.silent = false;

            // 8. A server that is a container itself is left as it is, and has nothing to press.
            box.answer = SshPasswords.Sshd.CONTAINED.line();
            minutes.readWith(id, 257, "");
            assertThat(line(id, operator)).as("step 8").startsWith("Passwords over SSH: this server is a container itself");
            assertThat(attention(id)).as("step 8").isEmpty();
            assertThat(presses(id, operator)).as("step 8").isEmpty();

            // 9. A Hohenheim that reads no server every minute settles it with the penalties' task; an older helper
            //    there is left alone and is no trouble of this.
            int again = machine("passwords-two-" + tag, cleanUp);
            Box other = new Box();
            other.older = true;
            HostShell.SHELLS.install(server -> server != null && Objects.equals(server.get(HostModel.ID), again) ? other
                : server != null && Objects.equals(server.get(HostModel.ID), id) ? box : real.of(server));
            UsageTrouble.settleUnread(again, Now.instant());
            UsageTrouble.settleUnread(again, Now.instant());
            assertThat(other.calls).as("step 9: " + KeepSshPenalties.class.getSimpleName()).containsExactly("auto");
            assertThat(attention(again)).as("step 9").isEmpty();
            other.older = false;
            HostPreflight.storeCheck(CoolingWorld.server(again), PrivilegedHelperCheck.NAME, PrivilegedHelperCheck.of(
                new PrivilegedHelper.Standing(PrivilegedHelper.Verb.SSH_PASSWORDS.since()), "level it"));
            UsageTrouble.settleUnread(again, Now.instant());
            assertThat(line(again, operator)).as("step 9: a newer helper is told at once").startsWith(
                "Passwords over SSH: asked for and all refused");
        } finally {
            while (!cleanUp.isEmpty()) {
                cleanUp.pop().run();
            }
        }
    }

    private static List<InvokeActionState> presses(int serverId, AccessContext operator) {
        RenderTemplateResult tab = (RenderTemplateResult) PanelResourceCalls.tab(HohenheimSlugs.ADMIN,
            HohenheimSlugs.HOSTS, serverId, HohenheimSlugs.Tab.SYSTEM, operator).result();
        RecordHeadState head = (RecordHeadState) Objects.requireNonNull(tab).get().get("head");
        return head.band().overflowInvokes().stream()
            .filter(one -> one.id().equals(SystemOperations.SET_SSH_PASSWORDS.id())).toList();
    }

    /** @return the press as the menu of the server's System page draws it now */
    private static InvokeActionState press(int serverId, AccessContext operator) {
        return presses(serverId, operator).getFirst();
    }

    private static String line(int serverId, AccessContext operator) {
        return String.join("\n", McpCalls.readLinesNamed(HostModel.MODEL_ID, serverId, operator,
            SshPasswords.READ_PASSWORDS));
    }

    /** @return the server's items about its passwords among what needs attention, as "title | detail" */
    private static List<String> attention(int serverId) {
        String target = "/" + serverId + "/open";
        return AttentionCollector.hosts().stream().filter(item -> item.title().key().equals("server_ssh_passwords")
                && item.target() != null && item.target().toUrl().endsWith(target))
            .map(item -> CoolingWorld.say(item.title()) + " | " + CoolingWorld.say(item.detail())).toList();
    }

    private static String judged(int serverId) {
        return HostAlerts.of(CoolingWorld.server(serverId)).judged(UsageTrouble.Rule.SSH_PASSWORDS.subject(""));
    }

    /** One machine's helper as its ssh-passwords arm prints. */
    private static final class Box implements HostShell {

        private static final Pattern CALL = Pattern.compile(Pattern.quote(PrivilegedHelper.PATH) + "' "
            + PrivilegedHelper.Verb.SSH_PASSWORDS.token() + " 'write' '(auto|on|off)'");

        final List<String> calls = new ArrayList<>();
        /** What auto finds instead of starting it, null for nothing in its way. */
        String answer;
        /** Who has a password while sshd takes them, after a space. */
        String has = "";
        String refusal;
        boolean older;
        boolean silent;

        @Override
        public Result run(String script, long timeoutSeconds) {
            Matcher call = CALL.matcher(script);
            if (!call.find()) {
                return new Result(1, "not on this machine");
            }
            String asked = call.group(1);
            this.calls.add(asked);
            if (this.silent) {
                return new Result(255, "Connection timed out");
            }
            if (this.older) {
                return new Result(1, PrivilegedHelper.TOO_OLD);
            }
            if (this.refusal != null) {
                return new Result(77, "hohenheim-helper: refused: " + this.refusal);
            }
            boolean waits = this.answer != null && (asked.equals("auto") || !this.answer.contains("people"));
            return new Result(0, (waits ? this.answer : asked.equals("off")
                ? SshPasswords.Sshd.ASKED.line() + this.has
                : "written\n" + SshPasswords.Sshd.REFUSED.line()) + "\n");
        }
    }
}
