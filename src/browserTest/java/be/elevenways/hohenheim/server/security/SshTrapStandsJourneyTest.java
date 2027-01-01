package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.SshTrapLineModel;
import be.elevenways.hohenheim.model.SshTrapTryModel;
import be.elevenways.hohenheim.model.SshTrapVisitModel;
import be.elevenways.hohenheim.server.task.KeepSshTrap;
import be.elevenways.hohenheim.server.trap.TrapDoor;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.PasswordService;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * This server's SSH trap from its switch to its pages and back: made, led to, read, told of, remade and gone, over a
 * stand-in for its machine and for the kernel. What the machine and the kernel do is proven on a real server; the trap's
 * own program is SshTrapJourneyTest's. Pictures: build/ssh-trap.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class SshTrapStandsJourneyTest extends HohenheimTestBase {

    private static final Path SHOTS = Path.of("build", "ssh-trap");
    private static final String MACHINE = "10.9.8.2";
    private static final String BRIDGE = "incusbrtest0000";
    private static final String GUESSER = "185.220.101.47";
    private static final String FIRST = "trap-000000000000001.jsonl";
    private static final String SECOND = "trap-000000000000002.jsonl";

    /** The chains as the last ruleset left them. */
    private static final class Kernel implements NftRunner {
        final Map<String, List<String>> chains = new TreeMap<>();
        boolean refusing;

        @Override
        public Result run(List<String> args, String stdin) {
            if (args.getFirst().equals("list")) {
                List<String> rules = this.chains.get(args.getLast());
                return rules == null ? new Result(1, "", "No such file or directory") : new Result(0, "table inet t {\nchain "
                    + args.getLast() + " {\ntype filter hook input priority -10; policy accept;\n" + String.join("\n", rules)
                    + "\n}\n}\n", "");
            }
            if (this.refusing) {
                return new Result(1, "", "refused");
            }
            for (String command : stdin == null ? List.of(String.join(" ", args)) : stdin.lines().toList()) {
                String[] words = command.split(" ", 6);
                if (words.length < 5) {
                    continue;
                }
                switch (words[0] + ' ' + words[1]) {
                    case "add chain" -> this.chains.computeIfAbsent(words[4], name -> new ArrayList<>());
                    case "flush chain" -> this.chains.get(words[4]).clear();
                    case "delete chain" -> this.chains.remove(words[4]);
                    case "add rule" -> this.chains.get(words[4]).add(words[5]);
                    default -> { }
                }
            }
            return new Result(0, "", "");
        }
    }

    private static final class StandIn implements SshTrap.Machine {
        final Map<String, String> spool = new TreeMap<>();
        final List<String> did = new ArrayList<>();
        String refusal;
        String program = "one";
        boolean runs;
        boolean breaks;
        Runnable meanwhile = () -> { };

        @Override
        public String refusal() {
            return this.refusal;
        }

        @Override
        public String make(TrapDoor door) throws IOException {
            this.did.add("make");
            if (this.breaks) {
                throw new IOException("no image");
            }
            this.meanwhile.run();
            this.runs = true;
            this.spool.clear();
            return MACHINE;
        }

        @Override
        public boolean answers() {
            return this.runs;
        }

        @Override
        public void tell(TrapDoor door) {
            this.did.add("tell");
        }

        @Override
        public void copy(Path folder) throws IOException {
            for (var file : this.spool.entrySet()) {
                Files.writeString(folder.resolve(file.getKey()), file.getValue(), StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING);
            }
        }

        @Override
        public void forget(Path folder, String before) throws IOException {
            for (String file : List.copyOf(this.spool.keySet())) {
                if (file.compareTo(before) < 0) {
                    this.spool.remove(file);
                    Files.delete(folder.resolve(file));
                }
            }
        }

        @Override
        public void remove() {
            this.did.add("remove");
            this.runs = false;
        }

        @Override
        public String bridge() {
            return BRIDGE;
        }

        @Override
        public String program() {
            return this.program;
        }

        void wrote(String file, String session, String kind, Map<String, Object> fields) {
            Map<String, Object> line = new LinkedHashMap<>(Map.of("v", 1, "at", Now.instantText(Now.instant()), "session", session,
                "address", GUESSER, "kind", kind));
            line.putAll(fields);
            this.spool.merge(file, Json.stringify(line) + '\n', String::concat);
        }
    }

    private static List<Row> tries() {
        return Models.get(SshTrapTryModel.class).find().noCache().orderBy(SshTrapTryModel.NAME, SortOrder.ASC).all();
    }

    private static List<Row> visits() {
        return Models.get(SshTrapVisitModel.class).find().noCache().all();
    }

    private static List<Row> lines() {
        return Models.get(SshTrapLineModel.class).find().noCache().orderBy(SshTrapLineModel.SEQ, SortOrder.ASC).all();
    }

    @Test
    void aTrapStandsWhereItIsSwitchedOnAndLeavesNothingWhenItIsSwitchedOff(@TempDir Path data) {
        Path mirror = data.resolve("ssh-trap");
        Kernel kernel = new Kernel();
        NftService nft = new NftService(kernel, () -> true, () -> List.of("eth0"));
        nft.setup(List.of(80, 443), List.of(22));
        Map<String, List<String>> untouched = copy(kernel);
        StandIn machine = new StandIn();
        SshTrap trap = new SshTrap(machine, nft, () -> mirror);
        UUID owner = null;
        try {
            // 1. Off, as it comes: nothing is made and the kernel is as it was. It is looked at every minute, and at a start.
            assertThat(new KeepSshTrap().schedules()).as("step 1").containsExactly(ScheduleDeclaration.bootAndCron("* * * * *"));
            assertThat(SshTrap.standingSince()).as("step 1: nobody says since when").isNull();
            trap.keep();
            assertThat(machine.did).as("step 1").isEmpty();
            assertThat(kernel.chains).as("step 1").isEqualTo(untouched);

            // 2. Where it cannot stand it says why, and a blocked address is dropped as ever.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.SshTrap.ENABLED, true);
            machine.refusal = "why_no_kvm";
            trap.keep();
            assertThat(SshTrap.standing()).as("step 2").isEqualTo(SshTrap.Standing.REFUSED);
            assertThat(trap.why()).as("step 2").isEqualTo("why_no_kvm");
            assertThat(kernel.chains).as("step 2").isEqualTo(untouched);

            // 3. Switched on: only a blocked IPv4 address is led there, only its SSH, and whatever else it sends is dropped
            //    before and after the turn. No rule turns an address that stands in no blocked set.
            machine.refusal = null;
            trap.keep();
            assertThat(SshTrap.standing()).as("step 3").isEqualTo(SshTrap.Standing.ON);
            assertThat(kernel.chains.get(NftService.CHAIN_TRAP_WAY)).as("step 3").containsExactly(
                "ip saddr @banned_all_v4 tcp dport 22 fib daddr type local dnat ip to 10.9.8.2:22",
                "ip saddr @banned_ssh_v4 tcp dport 22 fib daddr type local dnat ip to 10.9.8.2:22");
            assertThat(kernel.chains.get(NftService.CHAIN_TRAP_REST)).as("step 3").containsExactly(
                "ip saddr @banned_all_v4 ip daddr 10.9.8.2 tcp dport 22 accept", "ip saddr @banned_all_v4 counter drop");
            for (String early : List.of(NftService.CHAIN_ALL, NftService.CHAIN_CARD + "eth0")) {
                assertThat(kernel.chains.get(early)).as("step 3: " + early).containsExactly(
                    "ip saddr @banned_all_v4 tcp dport 22 accept", "ip saddr @banned_all_v4 counter drop",
                    "ip6 saddr @banned_all_v6 counter drop");
            }
            assertThat(kernel.chains.get(NftService.CHAIN)).as("step 3: the bans of one door").isEqualTo(untouched.get(NftService.CHAIN));

            // 4. The machine may answer, and begin nothing: neither to elsewhere nor to this server.
            assertThat(kernel.chains.get(NftService.CHAIN_TRAP_FORWARD)).as("step 4").startsWith(
                "iifname " + BRIDGE + " ip saddr 10.9.8.2 tcp sport 22 ct state established ct direction reply accept",
                "iifname " + BRIDGE + " counter drop").endsWith("oifname " + BRIDGE + " counter drop");
            assertThat(kernel.chains.get(NftService.CHAIN_TRAP_IN)).as("step 4").containsExactly("iifname " + BRIDGE + " counter drop");

            // 5. What it wrote is read: a visit with its lines, a file as a size and a digest, passwords not kept.
            machine.wrote(FIRST, "s1", "password", Map.of("name", "root", "password", "123456", "accepted", false));
            machine.wrote(FIRST, "s1", "password", Map.of("name", "root", "password", "toor", "accepted", true));
            machine.wrote(FIRST, "s1", "signed_in", Map.of("name", "root", "client", "SSH-2.0-Go"));
            machine.wrote(FIRST, "s1", "line", Map.of("text", "echo \u001b[2J<b>x</b>\u202e http://evil.example/x.sh", "cut", false,
                "answer", "ok", "status", 0, "typed", 900, "pieces", 9));
            machine.wrote(FIRST, "s1", "wanted", Map.of("want", "fetch", "target", "http://evil.example/x.sh"));
            machine.wrote(SECOND, "s1", "upload", Map.of("way", "scp", "name", "x.sh", "bytes", 42, "sha256", "ab12", "whole", true));
            machine.wrote(SECOND, "s1", "ended", Map.of("why", "left", "lines", 1, "seconds", 4));
            machine.spool.merge(SECOND, "not of this format\n", String::concat);
            trap.keep();
            Row visit = visits().getFirst();
            assertThat(List.of(visit.get(SshTrapVisitModel.NAME), visit.get(SshTrapVisitModel.TRIES), visit.get(SshTrapVisitModel.TYPED),
                visit.get(SshTrapVisitModel.FETCHED), visit.get(SshTrapVisitModel.UPLOADS), visit.get(SshTrapVisitModel.BY_HAND)))
                .as("step 5").containsExactly("root", 2, 1, 1, 1, true);
            assertThat(lines().stream().map(line -> line.get(SshTrapLineModel.TEXT))).as("step 5: nothing that acts on a screen")
                .containsExactly("echo \u241b[2J<b>x</b>\\u{202e} http://evil.example/x.sh", "http://evil.example/x.sh", "x.sh");
            assertThat(tries()).as("step 5").singleElement().satisfies(tried -> {
                assertThat(tried.get(SshTrapTryModel.PASSWORD)).isNull();
                assertThat(tried.get(SshTrapTryModel.TIMES)).isEqualTo(2);
            });
            assertThat(machine.spool.keySet()).as("step 5: what was read whole is gone there").containsExactly(SECOND);

            // 6. Read again, nothing comes twice.
            trap.keep();
            assertThat(lines()).as("step 6").hasSize(3);

            // 7. Kept only when asked; one of ours is never readable, is told of once, and names its kind alone.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.SshTrap.KEEP_PASSWORDS, true);
            String ours = "korrektes-pferd-batterie";
            String email = "trap-owner@example.test";
            owner = ApiSupport.user(email, "Owner");
            PasswordService.setPassword(owner, ours);
            machine.wrote(SECOND, "s2", "password", Map.of("name", "admin", "password", "letmein", "accepted", false));
            machine.wrote(SECOND, "s2", "password", Map.of("name", email, "password", ours, "accepted", false));
            machine.wrote(SECOND, "s2", "password", Map.of("name", email, "password", ours, "accepted", false));
            trap.keep();
            assertThat(tries().stream().filter(tried -> tried.get(SshTrapTryModel.NAME).equals("admin")).findFirst().orElseThrow()
                .get(SshTrapTryModel.PASSWORD)).as("step 7").isEqualTo("letmein");
            assertThat(tries().stream().filter(tried -> tried.get(SshTrapTryModel.NAME).equals(email))).as("step 7: once").hasSize(1);
            Row leaked = tries().stream().filter(tried -> tried.get(SshTrapTryModel.NAME).equals(email)).findFirst().orElseThrow();
            assertThat(leaked.get(SshTrapTryModel.TIMES)).as("step 7").isEqualTo(2);
            assertThat(leaked.get(SshTrapTryModel.PASSWORD)).as("step 7").isNull();
            assertThat(leaked.get(SshTrapTryModel.OURS)).as("step 7").isNotNull();
            assertThat(leaked.get(SshTrapTryModel.OURS_TOLD)).as("step 7").isTrue();

            TenantConduits.operatorUser();
            // 8. Its pages: a stranger's text is text, in no link.
            String lines = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SSH_TRAP, visit.get(SshTrapVisitModel.ID),
                HohenheimSlugs.SSH_TRAP_LINES).toUrl();
            navigateToApp(lines);
            assertThat(page.content()).as("step 8").contains("&lt;b&gt;x&lt;/b&gt;").doesNotContain("<b>x</b>");
            assertThat(page.locator("a[href*='evil.example']").count()).as("step 8").isZero();
            navigateToApp("/admin/" + HohenheimSlugs.SSH_TRAP_TRIES);
            assertThat(page.content()).as("step 8").contains("letmein").doesNotContain(ours);
            navigateToApp("/admin/" + HohenheimSlugs.SSH_TRAP);
            assertThat(page.locator("pl-table-body .cms-cell-clamp, pl-table-body .cms-cell-subtext").evaluateAll("all => all.filter("
                + "c => c.scrollWidth > c.clientWidth + 1 || c.scrollHeight > c.clientHeight + 1).map(c => c.textContent.trim())"))
                .as("step 8: no cell of a visit is cut").isEqualTo(List.of());
            assertThat(page.locator("pl-table-body a[href='" + lines + "']").count()).as("step 8: a visit opens").isPositive();
            SshSignInLooks.draw(page, this::navigateToApp, SHOTS, "/admin/" + HohenheimSlugs.SSH_TRAP, "list");
            SshSignInLooks.draw(page, this::navigateToApp, SHOTS, lines, "visit");
            SshSignInLooks.draw(page, this::navigateToApp, SHOTS, "/admin/" + HohenheimSlugs.SSH_TRAP_TRIES, "tries");

            // 9. Passwords are forgotten with the switch.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.SshTrap.KEEP_PASSWORDS, false);
            trap.keep();
            assertThat(tries()).as("step 9").allSatisfy(tried -> assertThat(tried.get(SshTrapTryModel.PASSWORD)).isNull());

            // 10. A newer Hohenheim makes it anew; while that fails, nobody is led anywhere, and it is not tried every minute.
            machine.program = "two";
            machine.breaks = true;
            machine.did.clear();
            trap.keep();
            trap.keep();
            assertThat(machine.did).as("step 10").containsExactly("make");
            assertThat(SshTrap.standing()).as("step 10").isEqualTo(SshTrap.Standing.FAILED);
            assertThat(kernel.chains).as("step 10").isEqualTo(untouched);
            machine.breaks = false;
            Now.setOffset(Duration.ofHours(2));
            trap.keep();
            assertThat(SshTrap.standing()).as("step 10").isEqualTo(SshTrap.Standing.ON);

            // 11. A kernel that refuses the way leaves it closed.
            nft.setup(List.of(80, 443), List.of(22));
            kernel.refusing = true;
            trap.keep();
            assertThat(SshTrap.standing()).as("step 11").isEqualTo(SshTrap.Standing.FAILED);
            kernel.refusing = false;
            trap.keep();
            assertThat(SshTrap.standing()).as("step 11: taken again").isEqualTo(SshTrap.Standing.ON);
            machine.runs = false;
            machine.did.clear();
            trap.keep();
            assertThat(machine.did).as("step 11: a machine that stopped is made anew at once").containsExactly("make");
            assertThat(SshTrap.standing()).as("step 11").isEqualTo(SshTrap.Standing.ON);

            // 12. Switched off in the minutes it is made, nobody is led there and it is taken away.
            machine.runs = false;
            machine.did.clear();
            machine.meanwhile = () -> Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.SshTrap.ENABLED, false);
            trap.keep();
            assertThat(machine.did).as("step 12").containsExactly("make", "remove");
            assertThat(SshTrap.standing()).as("step 12").isEqualTo(SshTrap.Standing.OFF);
            assertThat(kernel.chains).as("step 12").isEqualTo(untouched);
            machine.meanwhile = () -> { };
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.SshTrap.ENABLED, true);
            trap.keep();
            assertThat(SshTrap.standing()).as("step 12: on again").isEqualTo(SshTrap.Standing.ON);

            // 13. Off: the way, the machine and the copy of its spool are gone; what was seen stays listed for 30 days.
            //     The switch acts by itself, without the minute's turn.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.SshTrap.ENABLED, false);
            trap.switched();
            Poll.until("step 13: switched off", Duration.ofSeconds(10), Duration.ofMillis(50), () ->
                SshTrap.standing() == SshTrap.Standing.OFF);
            assertThat(kernel.chains).as("step 13").isEqualTo(untouched);
            assertThat(machine.did.getLast()).as("step 13").isEqualTo("remove");
            assertThat(mirror).as("step 13").doesNotExist();
            assertThat(visits()).as("step 13").hasSize(1);
            Now.setOffset(Duration.ofDays(31));
            trap.keep();
            assertThat(visits()).as("step 13").isEmpty();
            assertThat(lines()).as("step 13").isEmpty();
            assertThat(tries()).as("step 13").isEmpty();
        } finally {
            Now.setOffset(Duration.ZERO);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.SshTrap.ENABLED, false);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.SshTrap.KEEP_PASSWORDS, false);
            List.of(SshTrapTryModel.class, SshTrapLineModel.class, SshTrapVisitModel.class)
                .forEach(model -> Models.get(model).find().delete());
            if (owner != null) {
                Models.get(UserModel.class).find().where(UserModel.ID.eq(owner)).delete();
            }
        }
    }

    private static Map<String, List<String>> copy(Kernel kernel) {
        Map<String, List<String>> copy = new TreeMap<>();
        kernel.chains.forEach((chain, rules) -> copy.put(chain, List.copyOf(rules)));
        return copy;
    }
}
