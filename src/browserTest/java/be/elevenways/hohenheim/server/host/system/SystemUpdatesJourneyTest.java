package be.elevenways.hohenheim.server.host.system;

import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.HostAlertLatchModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.ServerSystemModel;
import be.elevenways.hohenheim.model.SystemUpdateRunModel;
import be.elevenways.hohenheim.server.cms.SystemOperations;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.host.ServerRestart;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.host.StandInShells;
import be.elevenways.hohenheim.test.host.StandInUpdates;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.server.GrantService;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.lease.Lease;
import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import be.elevenways.zenit.test.support.DatasourceProbe;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A server's own updates from its first reading to a night's install, its helper answering what a Debian 13 with 94
 * updates waiting printed on 2026-12-28 (resources/system).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class SystemUpdatesJourneyTest extends HohenheimHttpTestBase {

    /** The database whose dump a night waits for; no record of it, as a dump may outlive its database. */
    private static final int DUMPED = 987_654;

    /** A server that hangs: it answers nothing until it is let go. */
    private record Hanging(@NonNull CountDownLatch letGo) implements HostShell {

        @Override
        public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
            try {
                this.letGo.await();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
            return new Result(255, "timed out");
        }

        @Override
        public @NonNull Result runGiving(@NonNull String script, @NonNull String input, long timeoutSeconds) {
            return this.run(script, timeoutSeconds);
        }
    }

    private static @NonNull Row server() {
        return Objects.requireNonNull(Models.get(HostModel.class).findById(HostModel.localHostId()));
    }

    private static @NonNull String latch(@NonNull String key) {
        Row row = Models.get(HostAlertLatchModel.class).find().noCache()
            .where(HostAlertLatchModel.SERVER_ID.eq(HostModel.localHostId()))
            .and(HostAlertLatchModel.SUBJECT.eq("system:" + key)).first();
        return row == null ? "none" : row.get(HostAlertLatchModel.JUDGED);
    }

    private static @NonNull String question() {
        return TenantConduits.operator().text(ServerRestart.question(server()));
    }

    /** What the minute's reading does with the start and the services a server says. */
    private static void servicesSeen() {
        HostShell shell = HostShell.forHost(server());
        String boot = SystemStarts.idOf(shell.run(SystemStarts.ASK).text());
        SystemStarts.seen(server(), boot);
        MachineServices.seen(server(), boot, MachineServices.ask(shell));
    }

    private static @NonNull String services(@NonNull String state, @NonNull String... lines) {
        return "@@hh services\nstate=" + state + "\n" + String.join("\n", lines) + "\nstate=read\n";
    }

    private static @NonNull String unit(@NonNull String name, @NonNull String active, @NonNull String file,
                                        @NonNull String by) {
        return "Id=" + name + "\n" + by + "\nActiveState=" + active + "\nUnitFileState=" + file;
    }

    /** Stores what the server's helper answered of itself, as a boot and a read do. */
    private static void helperOf(PrivilegedHelper.@NonNull Standing standing) {
        HostPreflight.storeCheck(server(), PrivilegedHelperCheck.NAME, PrivilegedHelperCheck.of(standing, "level it"));
    }

    private static @NonNull SystemSummary summary() {
        return Objects.requireNonNull(SystemSummary.of(server()));
    }

    /** @return what the assistant's read says of this server's updates, a line each */
    private static @NonNull String said() {
        String key = String.valueOf(HostModel.localHostId());
        StringBuilder said = new StringBuilder();
        TenantConduits.as(null, () -> SystemOperations.readLines(List.of(key), TenantConduits.operator()).get(key)
            .forEach(line -> said.append(line.name()).append(": ").append(line.value()).append('\n')));
        return said.toString();
    }

    /** @return a new server on a machine of its own */
    private static @NonNull Row another(@NonNull String host) {
        HostModel hosts = Models.get(HostModel.class);
        Row row = hosts.createEmptyRow();
        row.set(HostModel.NAME, "updates " + host);
        row.set(HostModel.RUNTIME, HostModel.RUNTIME_DOCKER);
        row.set(HostModel.MODE, HostModel.MODE_SSH);
        row.set(HostModel.SSH_TARGET, "root@" + host + ".invalid");
        hosts.save(row);
        return row;
    }

    /** @return the claim of a dump at work, taken anew: one taken before the clock was moved has run out by it */
    private static @NonNull Lease dumpAtWork(@Nullable Lease before) {
        if (before != null) {
            before.release();
        }
        return Objects.requireNonNull(Leases.of(Models.get(DatabaseDumpModel.class).getResolvedDatasource())
            .acquire("hohenheim_database_content_" + DUMPED, 0));
    }

    /** The task's minute with every machine it asks heard; @return how many it acted on */
    private static int minute() {
        int acted = SystemUpdates.runDue();
        assertThat(SystemUpdates.awaitAsked(Duration.ofSeconds(20))).as("every machine asked was heard").isTrue();
        return acted;
    }

    /** @return what the work costs in statements once its caches are warm, read as a request reads */
    private static DatasourceProbe.@NonNull Statements cost(@NonNull Runnable work) {
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(SystemUpdateRunModel.class)
            .getResolvedDatasource());
        work.run();
        try (DatasourceProbe.Armed ignored = probe.measuringOnlyThisThread()) {
            return probe.statementsOf(work);
        }
    }

    /** Puts the clock on that time of the office day, so many days from today. */
    private static void clock(int days, @NonNull String time) {
        Now.setOffset(Duration.ZERO);
        ZonedDateTime now = Now.instant().atZone(OfficeZone.office());
        Now.setOffset(Duration.between(now, now.plusDays(days).with(LocalTime.parse(time))));
    }

    @Test
    void aServerIsReadItsUpdatesGoInAtNightAndWhatWentWrongIsSaidAndNeverGuessed() throws Exception {
        String waiting = StandInUpdates.recorded("read-94-waiting");
        String fine = waiting.replaceAll("(?s)@@ upgradable\n.*?@@ releases", "@@ upgradable\n@@ releases")
            .replace("6.12.121+deb13-amd64\n", "6.12.38+deb13-amd64\n")
            .replace("installed\n@@ kept", "installed\ntaken\n@@ kept");
        StandInUpdates helper = new StandInUpdates(waiting);
        Models.get(SystemUpdateRunModel.class).find().delete();
        Models.get(ServerSystemModel.class).find().delete();
        CountDownLatch letGo = new CountDownLatch(1);
        AtomicBoolean hangs = new AtomicBoolean();
        StandInShells shells = StandInShells.install(server -> hangs.get()
            && "root@updates-b.invalid".equals(server.get(HostModel.SSH_TARGET)) ? new Hanging(letGo) : helper);
        List<Row> others = new ArrayList<>();
        List<Integer> left = new ArrayList<>();
        Lease dumping = null;
        String machine = ServerMachines.keyOf(server());
        try {
            // 1. Never read is never "up to date": its page has no state, and an install is refused.
            clock(0, "12:00");
            assertThat(SystemHeld.of(server()).state()).as("step 1: not read").isNull();
            assertThatThrownBy(() -> SystemUpdates.start(server(), SystemUpdates.Trigger.PERSON,
                SystemUpdates.Choice.SECURITY, null, null, null)).as("step 1: nothing to install from")
                .isInstanceOf(Violations.class);

            // 1a. An account that may not run the helper there: nothing is asked and nothing is wrong with the server.
            helperOf(new PrivilegedHelper.Standing(PrivilegedHelper.VERSION, false));
            assertThat(minute()).as("step 1a: not asked").isZero();
            assertThat(helper.calls).as("step 1a: not once").isEmpty();
            assertThat(SystemWords.notOurs(SystemHeld.of(server()).trouble())).as("step 1a: said as that").isTrue();

            // 1b. A helper older than this Hohenheim, as a deploy leaves it for a minute: refused, left alone while that
            //     one stays, asked once for each newer one.
            int since = PrivilegedHelper.Verb.UPDATES_READ.since();
            helper.older = true;
            helperOf(new PrivilegedHelper.Standing(since - 1));
            assertThat(minute()).as("step 1b: asked").isEqualTo(1);
            assertThat(SystemHeld.of(server()).trouble()).as("step 1b: refused").contains(PrivilegedHelper.TOO_OLD);
            assertThat(minute()).as("step 1b: the same helper is left alone").isZero();
            helperOf(new PrivilegedHelper.Standing(since));
            assertThat(minute()).as("step 1b: a newer one is asked at once").isEqualTo(1);
            assertThat(minute()).as("step 1b: and refusing too, left alone").isZero();
            helperOf(new PrivilegedHelper.Standing(since + 1));
            helper.older = false;

            // 2. The minute reads it: security told apart by the archive, a point release's own copy of it included.
            assertThat(minute()).as("step 2: read").isEqualTo(1);
            SystemState state = Objects.requireNonNull(SystemHeld.of(server()).state());
            SystemState.Packages packages = Objects.requireNonNull(state.packages());
            assertThat(state.os()).as("step 2: its system").isEqualTo("Debian GNU/Linux 13 (trixie)");
            assertThat(packages.updates()).as("step 2: every update").hasSize(94);
            assertThat(packages.security()).as("step 2: apt's own update stands in both archives")
                .extracting(SystemState.Update::name).contains("apt", "bsdutils").doesNotContain("base-files", "bash");
            assertThat(packages.updates().getFirst()).as("step 2: in its own words").isEqualTo(new SystemState.Update(
                "apt", "commandline package manager", "3.0.3", "3.0.4", "Debian", true, false));
            assertThat(packages.broken()).as("step 2: its database is whole").isEmpty();
            assertThat(state.newest()).as("step 2: the running kernel is not among its own").isNull();
            assertThat(state.restartNeeded()).as("step 2: so no restart is claimed").isFalse();

            // 3. Its own nightly updates were on: switched off now that Hohenheim's are armed, and given back with
            //    the switch.
            assertThat(helper.calls).as("step 3: taken over after the reading").containsSubsequence("updates-lists",
                "updates-read", "updates-own on", "updates-read");
            helper.state = fine;
            SystemUpdates.setNightly(server(), false, null);
            SystemUpdates.refresh(server(), false);
            assertThat(helper.calls).as("step 3: given back").contains("updates-own off");
            SystemUpdates.setNightly(server(), true, LocalTime.of(4, 30));
            helper.state = waiting;
            SystemUpdates.refresh(server(), false);

            // 4. What an install does comes from the rehearsal.
            SystemRehearsal rehearsal = SystemUpdates.rehearse(server(), SystemUpdates.Choice.ALL, null);
            assertThat(rehearsal.takes()).as("step 4: three packages, one of them new").hasSize(3);
            assertThat(rehearsal.left()).as("step 4: one left out, why").containsExactly(
                new SystemRehearsal.Left("pr-foo", "removes", "pr-bar"));
            assertThat(rehearsal.fetch()).as("step 4: its size").isEqualTo(109506360L);
            assertThat(rehearsal.restartAfter()).as("step 4: a new kernel").isTrue();

            // 5. The night: not in the hours it was set in; a dump at work holds it up, to an end that is written down.
            clock(1, "04:29");
            minute();
            assertThat(SystemUpdates.runsOf(machine, 9)).as("step 5: not before its hour").isEmpty();
            Row dump = Models.get(DatabaseDumpModel.class).createEmptyRow();
            dump.set(DatabaseDumpModel.STATUS, "uploading");
            dump.set(DatabaseDumpModel.DATABASE_ID, DUMPED);
            Models.get(DatabaseDumpModel.class).save(dump);
            clock(1, "04:31");
            dumping = dumpAtWork(null);
            assertThat(minute()).as("step 5: read anew first").isEqualTo(1);
            assertThat(minute()).as("step 5: it waits for the dump").isZero();
            clock(1, "07:29");
            dumping = dumpAtWork(dumping);
            minute();
            SystemHeld.Run skipped = SystemHeld.of(server()).runs().getFirst();
            assertThat(skipped.outcome()).as("step 5: the end of its wait").isEqualTo(SystemOutcome.SKIPPED);
            assertThat(skipped.reason()).as("step 5: and why").isEqualTo("dump");

            // 6. The rows a killed Hohenheim left "uploading" hold up nothing: nobody works on them. The night starts,
            //    once, with the security updates alone; Hohenheim restarts in the middle and reads its end afterwards.
            dumping.release();
            Row backup = Models.get(InstanceBackupModel.class).createEmptyRow();
            backup.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_UPLOADING);
            Models.get(InstanceBackupModel.class).save(backup);
            left.add(backup.get(InstanceBackupModel.ID));
            clock(2, "04:31");
            minute();
            minute();
            minute();
            assertThat(helper.count("updates-start")).as("step 6: started once").isEqualTo(1);
            assertThat(helper.given.split("\n")).as("step 6: security alone").contains("apt")
                .doesNotContain("base-files").hasSize(packages.security().size());
            helper.answers = false;
            minute();
            assertThat(SystemHeld.of(server()).runs().getFirst().outcome())
                .as("step 6: a silent server changes nothing").isEqualTo(SystemOutcome.RUNNING);
            helper.answers = true;
            helper.follow = StandInUpdates.recorded("follow");
            minute();
            SystemHeld.Run night = SystemHeld.of(server()).runs().getFirst();
            assertThat(night.outcome()).as("step 6: its end, read by whoever runs now").isEqualTo(SystemOutcome.OK);
            assertThat(night.trigger()).as("step 6: by itself").isEqualTo("nightly");
            assertThat(night.story().left()).as("step 6: what it left out").extracting(SystemRehearsal.Left::why)
                .containsExactly("kept", "removes", "pulls-kept");
            assertThat(latch("unwell")).as("step 6: nobody is told").isEqualTo("fine");

            // 7. An install that stopped without its end is neither: said once, and over once one went well.
            helper.follow = "said 1 step mend\nsaid 2 at 1 94 apt\ngone\n";
            SystemUpdates.start(server(), SystemUpdates.Trigger.PERSON, SystemUpdates.Choice.PACKAGE, "bash",
                "Ada", null);
            assertThat(helper.given).as("step 7: the one package").isEqualTo("bash\n");
            assertThatThrownBy(() -> SystemUpdates.start(server(), SystemUpdates.Trigger.PERSON,
                SystemUpdates.Choice.ALL, null, null, null)).as("step 7: one at a time").isInstanceOf(Violations.class);
            minute();
            assertThat(SystemHeld.of(server()).runs().getFirst().outcome()).as("step 7: how far is not known")
                .isEqualTo(SystemOutcome.INTERRUPTED);
            assertThat(latch("unwell")).as("step 7: somebody is told").isEqualTo("trouble");
            helper.follow = "end ok\n";
            helper.state = fine;
            SystemUpdates.start(server(), SystemUpdates.Trigger.PERSON, SystemUpdates.Choice.MEND, null, "Ada", null);
            minute();
            assertThat(latch("unwell")).as("step 7: and that it is over").isEqualTo("fine");

            // 8. A start the machine never heard of counts as never started, and only once it had time to arrive.
            helper.state = waiting;
            SystemUpdates.refresh(server(), false);
            helper.follow = "unknown\n";
            SystemUpdates.start(server(), SystemUpdates.Trigger.PERSON, SystemUpdates.Choice.SECURITY, null,
                "Ada", null);
            minute();
            assertThat(SystemHeld.of(server()).runs().getFirst().outcome()).as("step 8: it may still arrive")
                .isEqualTo(SystemOutcome.RUNNING);
            clock(2, "04:37");
            minute();
            assertThat(SystemHeld.of(server()).runs().getFirst().outcome()).as("step 8: it did not")
                .isEqualTo(SystemOutcome.NOT_STARTED);

            //    One its helper refused did nothing, which is known at once.
            helper.refuses = true;
            Row refused = SystemUpdates.start(server(), SystemUpdates.Trigger.PERSON, SystemUpdates.Choice.SECURITY,
                null, "Ada", null);
            helper.refuses = false;
            assertThat(refused.get(SystemUpdateRunModel.OUTCOME)).as("step 8: refused").isEqualTo("not-started");

            // 9. Security updates that still wait after three days are told, and a server that does not answer keeps
            //    what it said, with its date.
            clock(6, "12:00");
            SystemUpdates.refresh(server(), false);
            assertThat(latch("overdue")).as("step 9: waiting for days").isEqualTo("trouble");
            Instant read = SystemHeld.of(server()).readAt();
            helper.answers = false;
            clock(8, "12:00");
            minute();
            SystemHeld.View silent = SystemHeld.of(server());
            assertThat(silent.readAt()).as("step 9: the reading keeps its date").isEqualTo(read);
            assertThat(silent.trouble()).as("step 9: and why it is old").contains("No route to host");
            helper.answers = true;

            // 10. The minute, a night that waits and the read lines cost the same for three servers as for one.
            List<DatasourceProbe.Statements> idle = new ArrayList<>();
            List<DatasourceProbe.Statements> waits = new ArrayList<>();
            List<DatasourceProbe.Statements> lines = new ArrayList<>();
            for (int round = 0; round < 2; round++) {
                clock(8 + round, "13:00");
                if (round == 1) {
                    others.add(another("updates-a"));
                    others.add(another("updates-b"));
                    others.forEach(other -> SystemUpdates.setNightly(other, true, LocalTime.of(4, 30)));
                }
                List<Row> servers = new ArrayList<>(others);
                servers.add(server());
                List<String> keys = servers.stream().map(row -> String.valueOf((Object) row.get(HostModel.ID)))
                    .toList();
                for (Row each : servers) {
                    SystemUpdates.refresh(each, true);
                }
                idle.add(cost(() -> assertThat(SystemUpdates.runDue()).as("step 10: nothing is due").isZero()));
                lines.add(cost(() -> TenantConduits.as(null, () -> assertThat(SystemOperations.readLines(keys,
                    TenantConduits.operator())).as("step 10: every server says its own").hasSize(keys.size()))));
                clock(9 + round, "04:31");
                dumping = dumpAtWork(dumping);
                for (Row each : servers) {
                    SystemUpdates.refresh(each, true);
                }
                waits.add(cost(() -> assertThat(SystemUpdates.runDue()).as("step 10: all wait").isZero()));
            }
            idle.get(0).requireFlat(idle.get(1), "step 10: THE ASSERTION, an idle minute is flat as servers grow");
            waits.get(0).requireFlat(waits.get(1), "step 10: THE ASSERTION, and so is a night that waits");
            lines.get(0).requireFlat(lines.get(1), "step 10: THE ASSERTION, and so are the read lines");
            dumping.release();

            // 11. A server that hangs holds up nobody else's night, and its own is written down while it still hangs.
            clock(11, "04:31");
            SystemUpdates.refresh(server(), true);
            SystemUpdates.refresh(others.getFirst(), true);
            hangs.set(true);
            helper.follow = "end ok\n";
            long started = helper.count("updates-start");
            assertThat(SystemUpdates.runDue()).as("step 11: all three are asked").isEqualTo(3);
            Poll.until("step 11: the other two started", Duration.ofSeconds(20),
                () -> helper.count("updates-start") == started + 2);
            assertThat(SystemUpdates.awaitAsked(Duration.ofMillis(200))).as("step 11: one still hangs").isFalse();
            clock(11, "07:29");
            SystemUpdates.runDue();
            SystemHeld.Run silentNight = SystemHeld.of(others.getLast()).runs().getFirst();
            assertThat(silentNight.outcome()).as("step 11: its night is over").isEqualTo(SystemOutcome.SKIPPED);
            assertThat(silentNight.reason()).as("step 11: it never answered").isEqualTo("silent");
            letGo.countDown();
            assertThat(SystemUpdates.awaitAsked(Duration.ofSeconds(20))).as("step 11: heard in the end").isTrue();
            assertThat(SystemHeld.of(others.getFirst()).runs().getFirst().outcome()).as("step 11: the other's went in")
                .isEqualTo(SystemOutcome.OK);

            // 12. The first night leaves twelve hours to see what waits: one read at 16:31 is left alone at 04:30.
            Row late = another("updates-late");
            others.add(late);
            SystemUpdates.setNightly(late, true, LocalTime.of(4, 30));
            clock(12, "16:31");
            minute();
            assertThat(SystemHeld.of(late).state()).as("step 12: read").isNotNull();
            for (int day = 13; day < 15; day++) {
                clock(day, "04:31");
                minute();
                minute();
                assertThat(SystemHeld.of(late).runs()).as("step 12: nights of day %s", day).hasSize(day - 13);
            }

            // 13. A server without a package manager this Hohenheim reads says its system and claims nothing.
            helper.state = "@@ os\nPRETTY_NAME=\"Arch Linux\"\n@@ kernel\n6.18.1-arch1-1\n@@ end\n";
            assertThat(SystemUpdates.refresh(server(), false).packages()).as("step 13: not read").isNull();
            assertThat(Objects.requireNonNull(SystemSummary.of(server())).counted()).as("step 13: nothing counted")
                .isFalse();
            assertThat(TenantConduits.operator().text(SystemOperations.sentence(SystemHeld.of(server()).state())))
                .as("step 13: in words").isEqualTo("Arch Linux: Hohenheim cannot read this system's updates.");

            // 14. It restarts, by whatever hand: from then on nothing claims that the restart is still needed, on its
            //     record, in its lines or by an alert, until it is read again, which the next minute does.
            helper.state = waiting.replace("@@ lists\n", "6.12.122+deb13-amd64\n@@ lists\n")
                .replace("6.12.121+deb13-amd64\n", "6.12.38+deb13-amd64\n");
            SystemUpdates.setNightly(server(), false, null);
            SystemUpdates.refresh(server(), false);
            assertThat(summary().restart()).as("step 14: a newer kernel waits").isTrue();
            assertThat(latch("restart")).as("step 14: told").isEqualTo("trouble");
            Instant before = SystemHeld.of(server()).readAt();
            SystemStarts.lookHere();
            assertThat(summary().rereading()).as("step 14: a start of Hohenheim alone is none of the machine").isFalse();
            helper.boot = "00000000-0000-0000-0000-000000000002";
            helper.answers = true;
            SystemStarts.lookHere();
            assertThat(summary().restart()).as("step 14: THE ASSERTION, no longer claimed").isFalse();
            assertThat(summary().rereading()).as("step 14: said as what it is").isTrue();
            assertThat(SystemHeld.of(server()).rereading()).as("step 14: and on its page").isTrue();
            assertThat(said()).as("step 14: and by the assistant's read").contains("being read again")
                .doesNotContain("updates restart");
            assertThat(latch("restart")).as("step 14: an old reading ends no alert either").isEqualTo("trouble");
            helper.state = helper.state.replace("6.12.38+deb13-amd64\n6.12.38", "6.12.122+deb13-amd64\n6.12.38");
            minute();
            SystemHeld.View again = SystemHeld.of(server());
            assertThat(again.rereading()).as("step 14: read").isFalse();
            assertThat(Objects.requireNonNull(again.readAt())).as("step 14: anew").isAfterOrEqualTo(before);
            assertThat(Objects.requireNonNull(again.state()).restartNeeded()).as("step 14: it runs the new one")
                .isFalse();
            assertThat(latch("restart")).as("step 14: over, once that was read").isEqualTo("fine");

            // 15. A restart is ordered here: said while it is under way, and a second press asks for nothing. One the
            //     machine never made is no longer said after its time.
            ServerRestart.restart(server());
            assertThat(SystemHeld.of(server()).restarting()).as("step 15: under way").isNotNull();
            assertThat(said()).as("step 15: and in its lines").contains("updates restart: under way");
            assertThat(TenantConduits.operator().text(ServerRestart.restart(server()))).as("step 15: pressed again")
                .endsWith("is restarting already.");
            assertThat(helper.restarts).as("step 15: THE ASSERTION, one restart").isEqualTo(1);
            clock(14, "05:00");
            minute();
            assertThat(SystemHeld.of(server()).restarting()).as("step 15: it did not restart").isNull();
            assertThat(summary().restarting()).as("step 15: nor does its record say so").isNull();

            // 16. One that does not answer after its start is asked again, and says why it is not read.
            helper.boot = "00000000-0000-0000-0000-000000000003";
            SystemStarts.lookHere();
            String whole = helper.state;
            helper.state = "cut off";
            minute();
            assertThat(SystemHeld.of(server()).trouble()).as("step 16: why").isEqualTo("broke-off");
            long reads = helper.count("updates-read");
            minute();
            assertThat(helper.count("updates-read")).as("step 16: not every minute").isEqualTo(reads);
            helper.state = whole;
            clock(14, "05:11");
            minute();
            assertThat(SystemHeld.of(server()).rereading()).as("step 16: read in the end").isFalse();

            // 17. What runs on the machine itself and does not start by itself is said before a restart and by its
            //     answer. What an enabled socket, a target that is up or an enabled service brings along is not.
            assertThat(question()).as("step 17: not read is said, never taken for none").endsWith("is not known.");
            helper.services = services("degraded", "failed=old.service",
                unit("duiventil.service", "active", "disabled", ""),
                unit("tunnel.service", "active", "linked", "WantedBy=lost.target"),
                unit("socketed.service", "active", "disabled", "TriggeredBy=socketed.socket"),
                unit("wanted.service", "active", "disabled", "WantedBy=multi-user.target"),
                unit("pulled.service", "active", "indirect", "RequiredBy=wanted.service"),
                unit("socketed.socket", "active", "enabled", ""), unit("lost.target", "inactive", "static", ""),
                unit("multi-user.target", "active", "static", ""),
                "listens=0.0.0.0:587 cgroup:/system.slice/duiventil.service", "listens=[::]:25 cgroup:/system.slice/"
                    + "duiventil.service", "listens=*:80 cgroup:/system.slice/wanted.service");
            assertThat(MachineServices.found((helper.services + "Id=puzzle.service\nWantedBy=nobody-said.service").lines()
                .toList())).as("step 17: a starter nobody told of leaves it not known").isNull();
            servicesSeen();
            String away = "duiventil.service (port 25, 587) and tunnel.service run now and do not start"
                + " by themselves: they stay away until somebody starts them.";
            assertThat(question()).as("step 17: THE ASSERTION, the question names them").endsWith(away);
            assertThat(said()).as("step 17: and the assistant's read").contains(away);
            assertThat(latch("failed:old.service")).as("step 17: what failed before is not told").isEqualTo("none");
            helper.services = services("degraded", "failed=old.service",
                unit("duiventil.service", "active", "disabled", ""));
            assertThat(TenantConduits.operator().text(ServerRestart.restart(server())))
                .as("step 17: the answer asks anew").endsWith("duiventil.service runs now and does not start by itself:"
                    + " it stays away until somebody starts it.");

            // 18. It started again: a unit that fails now and did not before is told once, and once when it is over.
            //     Before its start is over nothing is judged.
            helper.boot = "00000000-0000-0000-0000-000000000004";
            helper.services = services("starting", "failed=unbound.service");
            servicesSeen();
            assertThat(SystemHeld.of(server()).failed()).as("step 18: still starting").isEmpty();
            helper.services = services("degraded", "failed=old.service", "failed=unbound.service");
            servicesSeen();
            assertThat(SystemHeld.of(server()).failed()).as("step 18: THE ASSERTION").containsExactly(
                "unbound.service");
            assertThat(latch("failed:unbound.service")).as("step 18: told").isEqualTo("trouble");
            assertThat(latch("failed:old.service")).as("step 18: the old one is not").isEqualTo("none");
            assertThat(question()).as("step 18: nothing stays away, nothing is said")
                .doesNotContain("start by").doesNotContain("not known");
            helper.services = services("degraded", "failed=old.service", "failed=later.service");
            servicesSeen();
            assertThat(SystemHeld.of(server()).failed()).as("step 18: later is no start's").isEmpty();
            assertThat(latch("failed:unbound.service")).as("step 18: over").isEqualTo("fine");

            // 19. How the start before ended is asked of the machine's journal, once per start and not for a restart
            //     ordered here. One that was shut down says so in its last lines, and a journal that says nothing
            //     establishes nothing: neither is told. One that was cut off is, with its last sign of life.
            assertThat(helper.endsAsked).as("step 19: the ordered restart of step 17 was not asked about")
                .isNotEmpty().doesNotContain("00000000000000000000000000000003");
            UUID admin = ApiSupport.user("cut-admin-" + UUID.randomUUID() + "@hohenheim.local", "Cut Admin");
            GrantService.createDirectGrant(GrantSubjectType.USER, admin, HohenheimSources.ADMIN_ACCESS.value(), true);
            String cut = "one 1798585674.421055 gobelijn systemd[1]: hohenheim-fans.service: Deactivated successfully.\n"
                + "last 1798585674.421333 gobelijn systemd[1]: Finished hohenheim-fans.service.\nup 1798585712\n";
            helper.boot = "00000000-0000-0000-0000-000000000005";
            SystemStarts.lookHere();
            helper.ended = "one 1797390672.404365 gobelijn systemd[1]: Reached target reboot.target - System Reboot.\n"
                + "one 1797390672.404374 gobelijn systemd[1]: Shutting down.\n"
                + "last 1797390672.573757 gobelijn systemd-journald[477]: Journal stopped\nup 1797390731\n";
            helper.boot = "00000000-0000-0000-0000-000000000006";
            SystemStarts.lookHere();
            assertThat(cutOffs()).as("step 19: neither is told").isEmpty();
            helper.ended = cut;
            helper.boot = "00000000-0000-0000-0000-000000000007";
            SystemStarts.lookHere();
            SystemStarts.lookHere();
            assertThat(helper.endsAsked).as("step 19: once per start").endsWith("00000000000000000000000000000004",
                "00000000000000000000000000000005", "00000000000000000000000000000006");
            assertThat(cutOffs()).as("step 19: THE ASSERTION, told once").singleElement().asString()
                .contains("went down without being shut down").contains("00:07").contains("00:08")
                .endsWith("The machine does not say why.");

            // 20. Why its processor reset is told with it, where the machine keeps it. Its kernel leaves the register
            //     as it is, so what the start before held already may be of an earlier reset; a new bit is of this one.
            String error = "a hardware error the processor could not correct made it reset; this names no part";
            for (String[] start : new String[][] {
                    {"8", "register 0x08000800", "which may be of an earlier reset as its system does not clear it: "
                        + error + "."},
                    {"9", "register 0x08080800", "What the machine keeps as the reason: software asked for a reset (0x6 to"
                        + " 0xCF9)."},
                    {"a", "kernel 0x0a000000", "What the machine keeps as the reason: the hardware watchdog found it"
                        + " hanging; " + error + "."}}) {
                Models.get(NotificationInboxModel.class).find().delete();
                helper.reset = start[1] + "\n";
                helper.boot = "00000000-0000-0000-0000-00000000000" + start[0];
                SystemStarts.lookHere();
                assertThat(cutOffs()).as("step 20: %s", start[1]).singleElement().asString().endsWith(start[2]);
            }
        } finally {
            HostPreflight.storeCheck(server(), PrivilegedHelperCheck.NAME, null);
            letGo.countDown();
            SystemUpdates.awaitAsked(Duration.ofSeconds(20));
            if (dumping != null) {
                dumping.release();
            }
            Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.DATABASE_ID.eq(DUMPED)).delete();
            Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.ID.in(left)).delete();
            for (Row other : others) {
                Models.get(HostModel.class).find().where(HostModel.ID.eq(other.get(HostModel.ID))).delete();
            }
            Models.get(SystemUpdateRunModel.class).find().delete();
            Models.get(ServerSystemModel.class).find().delete();
            shells.restore();
            Now.setOffset(Duration.ZERO);
        }
    }

    /** @return what the administrators were told, once each, of servers that were cut off */
    private static @NonNull List<String> cutOffs() {
        return Models.get(NotificationInboxModel.class).find().noCache().all().stream()
            .filter(row -> String.valueOf((Object) row.get(NotificationInboxModel.REPEAT_KEY))
                .startsWith(NotificationEvents.SERVER_CUT_OFF.token() + ":"))
            .filter(row -> row.get(NotificationInboxModel.REPEATS) == 1)
            .map(row -> row.get(NotificationInboxModel.TITLE) + " " + row.get(NotificationInboxModel.BODY))
            .distinct().toList();
    }

    @Test
    void theHelperKeepsItsHandsOffWhatHohenheimSaysItDoes() throws Exception {
        String installer = Files.readString(Path.of("tools/install-host.sh"));
        assertThat(installer).as("the packages no night touches").contains("\nUPDATES_KEPT_PACKAGES='"
            + SystemKept.PACKAGES + "'\n");
        assertThat(installer).as("the services no update starts again").contains("\nUPDATES_KEPT_SERVICES='"
            + SystemKept.SERVICES + "'\n");
    }
}
