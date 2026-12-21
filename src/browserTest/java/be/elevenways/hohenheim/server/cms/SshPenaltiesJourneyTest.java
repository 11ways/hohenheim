package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.SshPenalties;
import be.elevenways.hohenheim.server.security.ProtectedVisitors;
import be.elevenways.hohenheim.server.traffic.UsageCounting;
import be.elevenways.hohenheim.server.traffic.UsageTrouble;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.TrafficFixtures;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.security.AccessContext;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static be.elevenways.hohenheim.server.cms.CoolingWorld.machine;
import static be.elevenways.hohenheim.server.cms.CoolingWorld.say;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A server's sshd following the addresses Hohenheim never bans, minute by minute: its helper asked with
 * ProtectedVisitors.ranges when they change, what sshd answered read back, a refusal said and raised until it
 * passes, another file's list said by name, and the machines with nothing to exempt or no helper to ask.
 *
 * AIDEV-NOTE: the helper's ssh-penalties arm answers here as its printout says (SshPenalties' lines, bound to the arm
 * by PrivilegedHelperDriftTest); what the arm does to a real sshd is SshPenaltiesLiveTest's.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class SshPenaltiesJourneyTest extends HohenheimHttpTestBase {

    @Test
    void aServersSshFollowsTheAddressesHohenheimNeverBans() throws Exception {
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        List<String> neverBan = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NEVER_BAN);
        try {
            TrafficFixtures.countUnder(cleanUp, "ssh-" + tag);
            String name = "ssh-" + tag;
            int id = machine(name, cleanUp);
            cleanUp.push(() -> UsageCounting.retain(Set.of(), Set.of()));
            cleanUp.push(() -> Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, neverBan));
            Sshd box = new Sshd();
            HostShell.SHELLS.install(server -> server != null && Objects.equals(server.get(HostModel.ID), id) ? box
                : real.of(server));
            cleanUp.push(() -> HostShell.SHELLS.restoreInstalled(shellsBefore));
            AccessContext operator = TenantConduits.operator();
            CoolingWorld.Minutes minutes = new CoolingWorld.Minutes(Now.instant().truncatedTo(ChronoUnit.HOURS)
                .plus(Duration.ofDays(2)));

            // 1. Its first minute asks the helper with exactly the ranges the bans refuse; sshd's answer is the read,
            //    and nothing is wrong.
            minutes.readWith(id, 0, "");
            List<String> wanted = ProtectedVisitors.ranges();
            assertThat(box.take()).as("step 1: asked with the set").containsExactly(String.join(",", wanted));
            assertThat(sshLine(id, operator)).as("step 1: sshd's answer, its time in the house form").singleElement()
                .asString().startsWith("SSH: sshd never penalises the " + wanted.size() + " address ranges Hohenheim"
                    + " never bans, as it answered at ").endsWith(": " + String.join(", ", wanted) + ".")
                .containsPattern(" at \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}: ");
            assertThat(lines(id)).as("step 1: nothing wrong").isEmpty();

            // 2. The next minute, nothing changed: the helper is not asked.
            minutes.readWith(id, 1, "");
            assertThat(box.take()).as("step 2: not asked").isEmpty();

            // 3. The office's address is added to never_ban: the next minute tells sshd, the address alone.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of("77.109.82.95"));
            minutes.readWith(id, 2, "");
            assertThat(box.take()).as("step 3: asked again").singleElement().asString().contains(",77.109.82.95/32");
            assertThat(sshLine(id, operator)).as("step 3: in force").singleElement().asString()
                .contains("77.109.82.95/32");

            // 4. sshd's own check refuses the configuration: the read says sshd still exempts what it did, and why in
            //    the helper's words, the server is in trouble, and the next minute does not ask again; RETRY later it
            //    does, the check passes and the trouble leaves.
            box.refusal = "sshd's own check refused these ranges, so what stood is back and sshd was not reloaded:"
                + " line 3: Bad configuration option: Broken";
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of("77.109.82.95",
                "31.70.71.228"));
            minutes.readWith(id, 3, "");
            assertThat(box.take()).as("step 4: asked").hasSize(1);
            assertThat(sshLine(id, operator)).as("step 4: refused, in its words").singleElement().asString()
                .contains("that it exempts " + String.join(", ", wanted) + ", 77.109.82.95/32 from its penalties")
                .contains("Hohenheim cannot tell sshd: the privileged helper said: " + box.refusal + ".");
            assertThat(lines(id)).as("step 4: one warning").singleElement().asString()
                .startsWith("warning The SSH of " + name + " may lock out the addresses Hohenheim never bans | Since ")
                .contains("the privileged helper said: " + box.refusal + ". Its sshd configuration stands as it was")
                .endsWith("Hohenheim tries again every 15 minutes.");
            minutes.readWith(id, 4, "");
            assertThat(box.take()).as("step 4: not asked the next minute").isEmpty();
            box.refusal = null;
            minutes.readWith(id, 3 + (int) SshPenalties.RETRY.toMinutes(), "");
            assertThat(box.take()).as("step 4: asked after the wait").singleElement().asString()
                .contains(",31.70.71.228/32");
            assertThat(sshLine(id, operator)).as("step 4: in force").singleElement().asString()
                .contains("31.70.71.228/32").doesNotContain("cannot tell");
            assertThat(lines(id)).as("step 4: the trouble left").isEmpty();

            // 5. A file named before Hohenheim's sets its own list (found by the hourly look): sshd exempts that list,
            //    which the read and the warning name with the file, never edited.
            int look = 3 + (int) SshPenalties.RETRY.toMinutes() + (int) SshPenalties.LOOK.toMinutes();
            box.foreign = "/etc/ssh/sshd_config.d/05-own.conf";
            minutes.readWith(id, look, "");
            assertThat(box.take()).as("step 5: the hourly look").hasSize(1);
            assertThat(sshLine(id, operator)).as("step 5: another list").singleElement().asString()
                .contains("that it exempts 10.0.0.0/8 from its penalties, not the ")
                .endsWith("Also set in /etc/ssh/sshd_config.d/05-own.conf, which Hohenheim never edits.");
            assertThat(lines(id)).as("step 5: a warning naming the file").singleElement().asString()
                .contains("its sshd exempts 10.0.0.0/8 from its penalties")
                .endsWith("Also set in /etc/ssh/sshd_config.d/05-own.conf, which Hohenheim never edits.");
            box.foreign = null;

            // 6. A helper older than the arm: refused in its words without a write; no helper at all: said, and no
            //    warning (the helper's own check raises that).
            box.probe = "older";
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of("77.109.82.95"));
            minutes.readWith(id, look + 1, "");
            assertThat(box.take()).as("step 6: no write").isEmpty();
            assertThat(sshLine(id, operator)).as("step 6: too old").singleElement().asString()
                .contains("the privileged helper said: " + PrivilegedHelper.TOO_OLD);
            box.probe = "missing";
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of());
            minutes.readWith(id, look + 2, "");
            assertThat(sshLine(id, operator)).as("step 6: no helper").containsExactly("SSH: this server has no"
                + " privileged helper Hohenheim may run, so its sshd is not told which addresses it never penalises.");
            assertThat(lines(id)).as("step 6: no warning").isEmpty();

            // 7. An sshd without per-source penalties: nothing to exempt, nothing wrong.
            box.probe = "answers";
            box.penalties = false;
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of("77.109.82.95"));
            minutes.readWith(id, look + 3, "");
            assertThat(box.take()).as("step 7: asked").hasSize(1);
            assertThat(sshLine(id, operator)).as("step 7: none").containsExactly("SSH: this server's sshd penalises"
                + " no address (it is older than OpenSSH 9.8); Hohenheim writes nothing.");
            assertThat(lines(id)).as("step 7: no warning").isEmpty();
        } finally {
            while (!cleanUp.isEmpty()) {
                cleanUp.pop().run();
            }
        }
    }

    /** @return the server's read lines of its sshd, as the record's read says them */
    private static List<String> sshLine(int serverId, AccessContext operator) {
        return McpCalls.readLinesNamed(HostModel.MODEL_ID, serverId, operator, SshPenalties.READ_SSH);
    }

    /** @return the server's attention lines of its sshd: severity, title and detail */
    private static List<String> lines(int serverId) {
        List<AttentionItem> items = new ArrayList<>();
        HostAttention.usageTrouble(items, UsageTrouble.Rule.SSH_PENALTIES);
        String target = "/" + serverId + "/open";
        return items.stream().filter(item -> item.target() != null && item.target().toUrl().endsWith(target))
            .map(item -> item.severity().key() + " " + say(item.title()) + " | "
                + say(Objects.requireNonNull(item.detail()))).toList();
    }

    /**
     * One machine's helper as its ssh-penalties arm prints: what sshd exempts after a write, a refusal when one is
     * set, another file's list when one is set; the probe answers as set. Each write's ranges kept.
     */
    private static final class Sshd implements HostShell {

        private static final Pattern CALL = Pattern.compile(Pattern.quote(PrivilegedHelper.PATH) + "' "
            + PrivilegedHelper.Verb.SSH_PENALTIES.token() + " 'write' '([^']*)'");

        final List<String> calls = new CopyOnWriteArrayList<>();
        volatile String probe = "answers";
        volatile String refusal;
        volatile String foreign;
        volatile boolean penalties = true;
        private volatile String exempt = SshPenalties.NONE;

        /** @return the ranges of each write since the last take, and forgets them */
        List<String> take() {
            List<String> taken = List.copyOf(this.calls);
            this.calls.clear();
            return taken;
        }

        @Override
        public Result run(String script, long timeoutSeconds) {
            if (script.equals(PrivilegedHelper.probe(PrivilegedHelper.Verb.SSH_PENALTIES))) {
                return new Result(0, this.probe + "\n");
            }
            Matcher call = CALL.matcher(script);
            if (!call.find()) {
                return new Result(1, "not on this machine");
            }
            this.calls.add(call.group(1));
            if (!this.penalties) {
                return new Result(0, SshPenalties.NO_PENALTIES_LINE + "\n");
            }
            if (this.refusal != null) {
                return new Result(77, "hohenheim-helper: refused: " + this.refusal);
            }
            this.exempt = call.group(1);
            if (this.foreign != null) {
                return new Result(0, SshPenalties.FOREIGN + this.foreign + "\n" + SshPenalties.EXEMPT + "10.0.0.0/8\n");
            }
            return new Result(0, "written\n" + SshPenalties.EXEMPT + this.exempt + "\n");
        }
    }
}
