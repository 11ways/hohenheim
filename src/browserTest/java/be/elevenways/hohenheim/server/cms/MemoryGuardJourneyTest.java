package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.test.TabPresses;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.common.render.panel.RecordHeadState;
import be.elevenways.zenit.cms.test.support.PanelResourceCalls;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.HohenheimRoles.Role;
import be.elevenways.hohenheim.server.host.HostAlerts;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.MachineSwitch;
import be.elevenways.hohenheim.server.host.MemoryGuard;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.ProgramUses;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.task.KeepSshPenalties;
import be.elevenways.hohenheim.server.traffic.UsageCounting;
import be.elevenways.hohenheim.server.traffic.UsageTrouble;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.NodeRoles;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.TrafficFixtures;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.auth.test.RecordHistory;
import be.elevenways.zenit.common.security.AccessContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumSet;
import java.util.LinkedHashMap;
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
 * A server's memory guard: the app and the process it would end, and what Hohenheim tells it and tells on of it,
 * minute by minute.
 *
 * AIDEV-NOTE: the arm answers here as its printout says (bound to it by PrivilegedHelperDriftTest); that a machine
 * standing still ends one process and stays usable is MemoryGuardLiveTest's.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class MemoryGuardJourneyTest extends HohenheimHttpTestBase {

    /**
     * Whom the guard would end. An app is {@code kind:reserved:file:processes}, its processes' MB joined by +, the
     * first of them its first process; a leading ! leaves it out of the list. Named a, b in turn; pids a1, a2.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
        "the farthest above, not the largest | incus:1000:0:1+3000 incus:100:0:1+2500 | b2",
        "a full file cache is not held       | incus:100:40000:1+50 incus:100:0:1+200 | b2",
        "the first process stays, a little larger | incus:100:0:900+800              | a2",
        "the first process where the rest is nothing | docker:100:0:900+20           | a1",
        "a container before a machine        | vm:100:0:9000 docker:100:0:1+200      | b2",
        "a machine when no container is above | vm:100:0:9000 incus:500:0:1+200      | a1",
        "a machine's number, given to another since | stale:100:0:9000             | none",
        "nobody above                        | vm:9500:0:9000 incus:500:0:1+200      | none",
        "an app that is not listed           | !incus:0:0:1+9000                     | none"})
    void theGuardChoosesTheAppFarthestAboveItsReservation(String what, String apps, String expected,
                                                          @TempDir Path root) throws Exception {
        List<String> listed = new ArrayList<>();
        int number = 0;
        for (String app : apps.split(" ")) {
            String key = String.valueOf((char) ('a' + number));
            String[] parts = app.replace("!", "").split(":");
            String handle = "app-" + key;
            if (!app.startsWith("!")) {
                listed.add("app\t" + key + "\t" + (parts[0].equals("stale") ? "vm" : parts[0]) + "\t" + handle + "\t" + mb(parts[1]));
            }
            boolean machine = parts[0].equals("vm") || parts[0].equals("stale");
            String id = String.valueOf(number + 1).repeat(64);
            Path group = parts[0].equals("docker") ? root.resolve("sys/fs/cgroup/system.slice/docker-" + id + ".scope")
                : root.resolve("sys/fs/cgroup/lxc.payload." + handle);
            long held = 0;
            StringBuilder pids = new StringBuilder();
            String[] sizes = parts[3].split("\\+");
            for (int i = 0; i < sizes.length; i++) {
                int pid = (number + 1) * 1000 + i + 1;
                held += mb(sizes[i]);
                pids.append(pid).append('\n');
                write(root.resolve("proc/" + pid + "/status"), "Name:\t" + (machine ? "qemu-system-x86"
                    : key + (i + 1)) + "\nNSpid:\t" + pid + "\t" + (i + 1) + "\nRssAnon:\t " + mb(sizes[i]) / 1024
                    + " kB\nRssShmem:\t 0 kB\nVmSwap:\t 0 kB\n");
                // Begun 100 s after the machine started; a number given again since (kind stale) at its very end.
                write(root.resolve("proc/" + pid + "/stat"), pid + " (x y) S" + " 0".repeat(18) + " "
                    + (parts[0].equals("stale") ? 100_000 : 10_000) + " 0\n");
            }
            if (machine) {
                write(root.resolve("run/incus/" + handle + "/qemu.pid"), (number + 1) * 1000 + 1 + "\n");
            } else {
                write(group.resolve("memory.current"), held + mb(parts[2]) + "\n");
                write(group.resolve("memory.stat"), "anon " + held + "\nfile " + mb(parts[2]) + "\nshmem 0\n");
                write(group.resolve("cgroup.procs"), pids.toString());
            }
            if (parts[0].equals("docker")) {
                write(root.resolve("var/lib/docker/containers/" + id + "/config.v2.json"),
                    "{\"ID\":\"" + id + "\",\"Name\":\"/" + handle + "\"}");
            }
            number++;
        }
        write(root.resolve("etc/hohenheim/memory-guard.apps"), String.join("\n", listed) + "\n");
        // The machine started 1000 s ago, and every qemu.pid was written 500 s ago.
        write(root.resolve("proc/uptime"), "1000.00 1.00\n");
        try (var files = Files.walk(root.resolve("proc").getParent())) {
            for (Path file : files.filter(one -> one.endsWith("qemu.pid")).toList()) {
                Files.setLastModifiedTime(file, FileTime.from(Now.instant().minusSeconds(500)));
            }
        }
        String helper = HostFixtures.helperText();
        String start = "<<'MEMORYGUARD'\n";
        Path program = root.resolve("guard");
        write(program, helper.substring(helper.indexOf(start) + start.length(), helper.indexOf("\nMEMORYGUARD\n") + 1));

        Process look = new ProcessBuilder("perl", program.toString(), "look", root.toString())
            .redirectErrorStream(true).start();
        String said = new String(look.getInputStream().readAllBytes()).trim();
        String[] values = said.split("\t");
        assertThat(look.waitFor()).as(said).isZero();
        assertThat(values.length < 3 ? said : values[1] + (Integer.parseInt(values[2]) % 1000)).as(said)
            .isEqualTo(expected.equals("none") ? "choice none" : expected);
    }

    private static long mb(String megabytes) {
        return Long.parseLong(megabytes) * 1024 * 1024;
    }

    private static void write(Path file, String text) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    @Test
    void aServersMemoryGuardIsToldItsAppsAndToldOn() throws Exception {
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        try {
            TrafficFixtures.countUnder(cleanUp, "guard-" + tag);
            String name = "guard-" + tag;
            int id = machine(name, cleanUp);
            cleanUp.push(() -> UsageCounting.retain(Set.of(), Set.of()));
            InstanceModel instances = Models.get(InstanceModel.class);
            Row app = instances.createEmptyRow();
            app.set(InstanceModel.NAME, "renderer-" + tag);
            app.set(InstanceModel.KIND, "hohenheim:docker_container");
            app.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "debian", "memory_reserved_mb", 256,
                "memory_limit_mb", 1024)));
            app.set(InstanceModel.HOST_ID, id);
            instances.save(app);
            int appId = app.get(InstanceModel.ID);
            cleanUp.push(() -> instances.find().where(InstanceModel.ID.eq(appId)).delete());
            Guard box = new Guard();
            HostShell.SHELLS.install(server -> server != null && Objects.equals(server.get(HostModel.ID), id) ? box
                : real.of(server));
            cleanUp.push(() -> HostShell.SHELLS.restoreInstalled(shellsBefore));
            AccessContext operator = TenantConduits.operator();
            Instant base = Now.instant().truncatedTo(ChronoUnit.HOURS).plus(Duration.ofDays(2));
            CoolingWorld.Minutes minutes = new CoolingWorld.Minutes(base);

            // 1. On by itself: the first minute gives the machine its app with what it reserves, and the read says on.
            minutes.readWith(id, 0, "");
            assertThat(box.calls).as("step 1").containsExactly("write on");
            assertThat(box.list).as("step 1: the reservation, never the maximum").isEqualTo("app\t" + appId
                + "\tdocker\t" + ControllerScope.handle("instance", appId) + "\t" + 256L * 1024 * 1024 + "\n");
            assertThat(line(id, operator)).startsWith("Memory guard: on (memory_guard=on).");

            // 2. The next minute only asks what happened: one process ended, told on the app, the server and the read.
            box.events.add(event(base.getEpochSecond() + 70, MemoryGuard.ENDED, String.valueOf(appId)));
            minutes.readWith(id, 1, "");
            assertThat(box.calls).as("step 2").containsExactly("write on", "state");
            assertThat(line(id, operator)).as("step 2").contains("The process blender of renderer-" + tag
                + " was ended").contains("70%");
            assertThat(acted(id, appId)).as("step 2: the app's history and the server's").isEqualTo("1 1");

            // 3. The minute after hears the same event no more, as it asks from the last one told.
            minutes.readWith(id, 2, "");
            assertThat(box.after).as("step 3").isEqualTo(base.getEpochSecond() + 70);
            assertThat(acted(id, appId)).as("step 3: told once").isEqualTo("1 1");

            // 4. Nobody above its reservation, and a kill nobody saw end: said as what they are, no more.
            box.events.add(event(base.getEpochSecond() + 200, MemoryGuard.NOBODY, "-"));
            minutes.readWith(id, 3, "");
            assertThat(line(id, operator)).as("step 4").contains("No app held more than it reserved, so nothing was ended.");
            box.events.add(event(base.getEpochSecond() + 260, "asked", String.valueOf(appId)));
            minutes.readWith(id, 4, "");
            assertThat(line(id, operator)).as("step 4").contains("whether it ended was not seen");

            // 5. Switched off by server_set, told in that call; a word that is neither is refused.
            Row server = CoolingWorld.server(id);
            assertThatThrownBy(() -> MemoryGuard.SWITCH.fromTool(server, "maybe")).as("step 5").isNotNull();
            MemoryGuard.SWITCH.fromTool(server, MachineSwitch.OFF).run();
            assertThat(box.calls.getLast()).as("step 5").isEqualTo("write off");
            assertThat(line(id, operator)).as("step 5").startsWith("Memory guard: off since ");

            // 5a. Pressed by a person: in the menu of the server's page stands what a press does now, asked in the same
            //     words and in no field; a page drawn before the guard was switched never does the opposite of its words.
            InvokeActionState on = press(id, operator);
            assertThat(CoolingWorld.say(on.label())).as("step 5a").isEqualTo("Switch the memory guard on");
            assertThat(CoolingWorld.say(on.confirmation().title())).as("step 5a: the dialog").isEqualTo(
                "Switch the memory guard on");
            assertThat(CoolingWorld.say(on.confirmation().confirmLabel())).as("step 5a: its button").isEqualTo(
                "Switch the memory guard on");
            TabPresses.press(on, Map.of(), operator);
            assertThat(guarded(id)).as("step 5a: on").isTrue();
            assertThat(box.calls.getLast()).as("step 5a: the machine told").isEqualTo("write on");
            TabPresses.press(on, Map.of(), operator);
            assertThat(guarded(id)).as("step 5a: on from an outdated page, never off").isTrue();
            InvokeActionState off = press(id, operator);
            assertThat(CoolingWorld.say(off.label())).as("step 5a").isEqualTo("Switch the memory guard off");
            TabPresses.press(off, Map.of(), operator);
            assertThat(guarded(id)).as("step 5a: off").isFalse();
            TabPresses.press(off, Map.of(), operator);
            assertThat(guarded(id)).as("step 5a: off from an outdated page, never on").isFalse();
            assertThat(box.calls.getLast()).as("step 5a: nor is the machine told").isEqualTo("write off");

            // 6. The machine refuses it: said in its words.
            box.refusal = "perl is missing, so the memory guard cannot run";
            MemoryGuard.SWITCH.fromTool(server, MachineSwitch.ON).run();
            assertThat(line(id, operator)).as("step 6").startsWith("Memory guard: the server refused it: "
                + box.refusal + ".");

            // 6a. The next minute's judgement makes it need attention, alerted once, in the machine's words.
            minutes.readWith(id, 20, "");
            assertThat(attention(id)).as("step 6a").singleElement().asString()
                .startsWith("The memory guard of " + name + " cannot run | Since ").contains(box.refusal);
            assertThat(judged(id)).as("step 6a").isEqualTo("warning");

            // 6b. It runs again: gone. Found resting it is told again each minute and needs attention only once that
            //     lasted; switched off, it need not run and nothing is wrong.
            box.refusal = null;
            minutes.readWith(id, 40, "");
            assertThat(attention(id)).as("step 6b: it runs").isEmpty();
            assertThat(judged(id)).as("step 6b: it runs").isEqualTo("clear");
            box.rests = true;
            minutes.readWith(id, 101, "");
            assertThat(attention(id)).as("step 6b: one minute of rest mends itself").isEmpty();
            minutes.readWith(id, 105, "");
            assertThat(attention(id)).as("step 6b: not yet").isEmpty();
            minutes.readWith(id, 106, "");
            assertThat(attention(id)).as("step 6b: five minutes").singleElement().asString()
                .contains("it is found not running, although it is told to run");
            MemoryGuard.SWITCH.fromTool(server, MachineSwitch.OFF).run();
            minutes.readWith(id, 107, "");
            assertThat(attention(id)).as("step 6b: switched off").isEmpty();
            assertThat(judged(id)).as("step 6b: switched off").isEqualTo("clear");

            // 6c. Its perl is a program the server needs while the guard is on, and only then.
            assertThat(ProgramUses.MEMORY_GUARD.neededOn(CoolingWorld.server(id))).as("step 6c: off").isEmpty();
            MemoryGuard.SWITCH.fromTool(server, MachineSwitch.ON).run();
            assertThat(ProgramUses.MEMORY_GUARD.neededOn(CoolingWorld.server(id))).as("step 6c: on")
                .containsExactly(ServerPrograms.PERL, ServerPrograms.SYSTEMD_DETECT_VIRT);

            // 6d. A helper older than the guard, as a deploy leaves it for a minute: refused and left alone while that one
            //     stays, told in the first minute of a newer one.
            int since = PrivilegedHelper.Verb.MEMORY_GUARD.since();
            helperOf(id, new PrivilegedHelper.Standing(since - 1));
            box.rests = false;
            box.older = true;
            MemoryGuard.SWITCH.switchTo(server, true);
            minutes.readWith(id, 108, "");
            int asked = box.calls.size();
            minutes.readWith(id, 109, "");
            assertThat(box.calls).as("step 6d: the same helper is left alone").hasSize(asked);
            box.older = false;
            helperOf(id, new PrivilegedHelper.Standing(since));
            minutes.readWith(id, 110, "");
            assertThat(box.calls).as("step 6d: a newer one is told at once").hasSize(asked + 1);
            assertThat(line(id, operator)).as("step 6d").startsWith("Memory guard: on");

            // 6e. An account that may not run the helper there: nothing asked, nothing wrong, no program wanted for it.
            helperOf(id, new PrivilegedHelper.Standing(since, false));
            minutes.readWith(id, 190, "");
            assertThat(box.calls).as("step 6e: not asked").hasSize(asked + 1);
            assertThat(attention(id)).as("step 6e: no fault").isEmpty();
            assertThat(ProgramUses.MEMORY_GUARD.neededOn(CoolingWorld.server(id))).as("step 6e: no program").isEmpty();
            HostPreflight.storeCheck(CoolingWorld.server(id), PrivilegedHelperCheck.NAME, null);

            // 6f. A server driven as root stores no helper check: the version its minute's reading found tells a newer one.
            String helper = "@@hh helper\n";
            box.older = true;
            MemoryGuard.SWITCH.switchTo(server, true);
            minutes.readWith(id, 191, helper + (since - 1) + "\n");
            asked = box.calls.size();
            minutes.readWith(id, 192, helper + (since - 1) + "\n");
            assertThat(box.calls).as("step 6f: the same helper is left alone").hasSize(asked);
            box.older = false;
            minutes.readWith(id, 193, helper + since + "\n");
            assertThat(box.calls).as("step 6f: THE ASSERTION, a newer one is told at once").hasSize(asked + 1);
            assertThat(line(id, operator)).as("step 6f").startsWith("Memory guard: on");

            // 6g. The server is a container itself: no guard there, nothing wrong, no program wanted for it, and said so.
            box.contained = true;
            MemoryGuard.SWITCH.switchTo(server, true);
            minutes.readWith(id, 194, "");
            asked = box.calls.size();
            minutes.readWith(id, 195, "");
            assertThat(box.calls).as("step 6g: not asked every minute").hasSize(asked);
            assertThat(line(id, operator)).as("step 6g: THE ASSERTION").startsWith("Memory guard: this server is a container");
            assertThat(attention(id)).as("step 6g: no fault").isEmpty();
            assertThat(ProgramUses.MEMORY_GUARD.neededOn(CoolingWorld.server(id))).as("step 6g: no program").isEmpty();
            box.contained = false;
            MemoryGuard.SWITCH.switchTo(server, false);
            MemoryGuard.SWITCH.switchTo(server, true);
            assertThat(line(id, operator)).as("step 6g: no container any more").startsWith("Memory guard: on");

            // 7. An alert that cannot be queued leaves its latch where it was, so the next judgement says it.
            HostAlerts.Judged trouble = UsageTrouble.Strain.WARNING;
            HostAlerts.of(server).judge("proof", trouble, UsageTrouble.Strain::ofToken, "proof", () -> {
                throw new IllegalStateException("SQLite is busy");
            }, null);
            assertThat(HostAlerts.of(server).judged("proof")).as("step 7: not moved").isNull();
            HostAlerts.of(server).judge("proof", trouble, UsageTrouble.Strain::ofToken, "proof",
                () -> new HostAlerts.Alarm(NotificationEvents.MEMORY_SHORT, Microcopy.literal("proof"), null), null);
            assertThat(HostAlerts.of(server).judged("proof")).as("step 7: said and moved").isEqualTo("warning");

            // 8. A Hohenheim that runs no apps (Kuifje: proxy, DNS and firewall) reads no server every minute. Its page
            //    says that nothing is known of the guard, its first minute starts it, and one refused needs attention.
            Set<Role> booted = NodeRoles.declared();
            Duration offset = Now.offset();
            cleanUp.push(() -> Now.setOffset(offset));
            cleanUp.push(() -> NodeRoles.declare(booted));
            NodeRoles.declare(EnumSet.of(Role.PROXY, Role.DNS, Role.FIREWALL));
            int bare = machine("guard-bare-" + tag, cleanUp);
            Guard alone = new Guard();
            HostShell.SHELLS.install(one -> one != null && Objects.equals(one.get(HostModel.ID), bare) ? alone
                : (script, timeout) -> new HostShell.Result(1, "not on this machine"));
            assertThat(absence(bare)).as("step 8").isEqualTo("Not known: this server has not answered yet");
            assertThat(line(bare, operator)).as("step 8").contains("whether it does is not known");
            KeepSshPenalties.sweep();
            assertThat(alone.calls).as("step 8: THE ASSERTION").containsExactly("write on");
            assertThat(alone.list).as("step 8: no apps").isEmpty();
            assertThat(line(bare, operator)).as("step 8").startsWith("Memory guard: on");
            assertThat(absence(bare)).as("step 8: it runs").isNull();
            alone.refusal = "this kernel counts no pressure";
            Now.setOffset(Now.offset().plusHours(1));
            KeepSshPenalties.sweep();
            assertThat(AttentionCollector.hosts().stream().filter(item -> item.title().key()
                .equals("server_memory_guard_down")).map(item -> CoolingWorld.say(item.detail())).toList())
                .as("step 8: refused").singleElement().asString().contains(alone.refusal);
            assertThat(judged(bare)).as("step 8: alerted").isEqualTo("warning");
            assertThat(absence(bare)).as("step 8: said by the trouble on its page").isNull();
            MemoryGuard.SWITCH.switchTo(CoolingWorld.server(bare), false);
            assertThat(absence(bare)).as("step 8: off").isEqualTo("Switched off");
        } finally {
            while (!cleanUp.isEmpty()) {
                cleanUp.pop().run();
            }
        }
    }

    /** @return what the server's page says of a guard that does not run, null for nothing */
    private static String absence(int serverId) {
        Microcopy words = MemoryGuard.absence(CoolingWorld.server(serverId), Now.instant());
        return words == null ? null : CoolingWorld.say(words);
    }

    private static String event(long at, String outcome, String app) {
        return String.join("\t", MemoryGuard.EVENT, String.valueOf(at), outcome, app, "4711", "blender",
            "9000000000", "12000000000", "268435456", "0.70", "64000000000", "900000000", "16000000000", "0");
    }

    /** @return the guard's press as the menu of the server's page draws it now, which stands nowhere beside it */
    private static InvokeActionState press(int serverId, AccessContext operator) {
        RenderTemplateResult tab = (RenderTemplateResult) PanelResourceCalls.tab(HohenheimSlugs.ADMIN,
            HohenheimSlugs.HOSTS, serverId, HohenheimSlugs.Tab.SYSTEM, operator).result();
        RecordHeadState head = (RecordHeadState) Objects.requireNonNull(tab).get().get("head");
        assertThat(head.invokes()).as("not lifted into the heading").extracting(InvokeActionState::id)
            .doesNotContain(SystemOperations.SET_MEMORY_GUARD.id());
        assertThat(head.band().inlineInvokes()).as("not beside the menu").extracting(InvokeActionState::id)
            .doesNotContain(SystemOperations.SET_MEMORY_GUARD.id());
        return head.band().overflowInvokes().stream().filter(one -> one.id().equals(SystemOperations.SET_MEMORY_GUARD.id()))
            .findFirst().orElseThrow();
    }

    private static boolean guarded(int serverId) {
        return MemoryGuard.SWITCH.chosenOf(CoolingWorld.server(serverId)).on();
    }

    /** Stores what the server's helper answered of itself, as a boot and a read do. */
    private static void helperOf(int serverId, PrivilegedHelper.Standing standing) {
        HostPreflight.storeCheck(CoolingWorld.server(serverId), PrivilegedHelperCheck.NAME,
            PrivilegedHelperCheck.of(standing, "level it"));
    }

    private static String line(int serverId, AccessContext operator) {
        return String.join("\n", McpCalls.readLinesNamed(HostModel.MODEL_ID, serverId, operator, MemoryGuard.READ_GUARD));
    }

    /** @return the server's items about its memory guard among what needs attention, as "title | detail" */
    private static List<String> attention(int serverId) {
        String target = "/" + serverId + "/open";
        return AttentionCollector.hosts().stream().filter(item -> item.title().key().equals("server_memory_guard_down")
                && item.target() != null && item.target().toUrl().endsWith(target))
            .map(item -> CoolingWorld.say(item.title()) + " | " + CoolingWorld.say(item.detail())).toList();
    }

    /** @return the state its latch about the guard holds */
    private static String judged(int serverId) {
        return HostAlerts.of(CoolingWorld.server(serverId)).judged(UsageTrouble.Rule.MEMORY_GUARD.subject(""));
    }

    /** @return how often the guard acted by the app's history and by the server's */
    private static String acted(int serverId, int appId) {
        return count(String.valueOf(RecordHistory.of(Models.get(InstanceModel.class), appId))) + " "
            + count(String.valueOf(RecordHistory.of(Models.get(HostModel.class), serverId)));
    }

    private static long count(String history) {
        return Pattern.compile("memory_guard_acted").matcher(history).results().count();
    }

    /** One machine's helper as its memory-guard arm prints: the events after the moment asked, then its guard. */
    private static final class Guard implements HostShell {

        private static final Pattern CALL = Pattern.compile(Pattern.quote(PrivilegedHelper.PATH) + "' "
            + PrivilegedHelper.Verb.MEMORY_GUARD.token() + " '(write|state)'(?: '(on|off)')? '(\\d+)'");

        final List<String> calls = new ArrayList<>();
        final List<String> events = new ArrayList<>();
        String list;
        String refusal;
        /** Whether the machine's helper is older than the guard. */
        boolean older;
        long after;
        /** Whether the machine is a container itself. */
        boolean contained;
        /** Whether the machine's guard does not stay up, whatever it is told. */
        boolean rests;
        private String runs = MemoryGuard.RESTS_LINE;

        @Override
        public Result run(String script, long timeoutSeconds) {
            Matcher call = CALL.matcher(script);
            if (!call.find()) {
                return new Result(1, "not on this machine");
            }
            this.calls.add(call.group(1) + (call.group(2) == null ? "" : " " + call.group(2)));
            if (this.older) {
                return new Result(1, PrivilegedHelper.TOO_OLD);
            }
            if (this.refusal != null) {
                return new Result(77, "hohenheim-helper: refused: " + this.refusal);
            }
            if (this.contained) {
                return new Result(0, MemoryGuard.CONTAINED_LINE + "\n");
            }
            if (call.group(2) != null) {
                this.runs = call.group(2).equals("on") ? MemoryGuard.RUNS_LINE : MemoryGuard.RESTS_LINE;
            }
            this.after = Long.parseLong(call.group(3));
            StringBuilder said = new StringBuilder(this.rests ? MemoryGuard.RESTS_LINE : this.runs).append('\n');
            for (String event : this.events) {
                if (Long.parseLong(event.split("\t")[1]) > this.after) {
                    said.append(event).append('\n');
                }
            }
            return new Result(0, said.toString());
        }

        @Override
        public Result runGiving(String script, String input, long timeoutSeconds) {
            this.list = input;
            return this.run(script, timeoutSeconds);
        }
    }
}
