package be.elevenways.hohenheim.server.host.system;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.ServerSystemModel;
import be.elevenways.hohenheim.model.SystemUpdateRunModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.HelperRefusals;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.host.ServerRecords;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.async.AsyncFailures;
import be.elevenways.protoblast.common.util.BlastCollection;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.lease.Lease;
import be.elevenways.zenit.common.orm.lease.LeaseKeys;
import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * The updates of a server's own operating system: read, rehearsed, installed and followed through its privileged
 * helper, once per machine however many records name it.
 *
 * AIDEV-NOTE: an install runs in a unit of the machine's own systemd and writes its story there, so neither a restart
 * of this Hohenheim nor a lost connection ends it. Its row is written first, under the number it starts under; whoever
 * runs here next reads its end by that number ({@link #runDue}). A server that does not answer changes nothing, and an
 * install that stopped without saying its end is INTERRUPTED: never a success, never "nothing happened".
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SystemUpdates {

    /** When a night's install starts where nobody chose: after the backups, which run 02:30 to 05:30. */
    public static final LocalTime USUAL = LocalTime.of(6, 0);

    /** How long a night's install waits for a backup, dump or deploy, and for a server that does not answer. */
    static final Duration WINDOW = Duration.ofHours(3);

    /** How long a server's updates can be seen before its first night installs them. */
    static final Duration SEEN_FIRST = Duration.ofHours(12);

    /** How old a reading may get before the server is read again. */
    static final Duration DAILY = Duration.ofHours(24);

    /** How long after an ask that came to nothing the server is asked again. */
    static final Duration AGAIN = Duration.ofHours(1);

    /** The same while a night's install waits for it. */
    static final Duration AGAIN_TONIGHT = Duration.ofMinutes(10);

    /** How long an install that was asked for may be unknown to its machine before it counts as never started. */
    static final Duration ARRIVES = Duration.ofMinutes(5);

    /** The helper's exit codes for "refused" and "used wrongly" (refuse and usage in tools/install-host.sh). */
    private static final int REFUSED = 77;
    private static final int MISUSED = 64;

    /** One start at a time per machine: what runs there is looked for and the new one written under it. */
    private static final LeaseKeys STARTS = LeaseKeys.declare(HohenheimIds.id("system_updates"),
        "hohenheim_system_updates_");

    private static final int READ_SECONDS = 120;
    private static final int LISTS_SECONDS = 900;
    private static final Duration LOOK = Duration.ofSeconds(2);

    /** The installs a thread of this process follows, by number: the minute task leaves them to it. */
    private static final Set<String> FOLLOWED = ConcurrentHashMap.newKeySet();

    /** How many machines the minute's work asks at the same time. */
    static final int ASKED_AT_ONCE = 16;

    /** Where the minute's work asks the machines: a stop ends the asking, never an install (it runs on its machine). */
    private static final JobRunnerGroup.Member ASKS =
        RuntimeJobs.GROUP.member("hh-system-updates", JobRunnerGroup.StopMode.CANCEL, ASKED_AT_ONCE);

    /** The machines the minute's work asks now, by key. */
    private static final Set<String> ASKED = ConcurrentHashMap.newKeySet();

    /** Why a machine is not read whose account runs no helper: its updates are not this Hohenheim's to look after. */
    static final String NOT_OURS = "not-ours";

    /** Who set an install off. */
    public enum Trigger {
        PERSON("person"),
        NIGHTLY("nightly");

        private final String key;

        Trigger(@NonNull String key) {
            this.key = key;
        }

        public @NonNull String key() {
            return this.key;
        }
    }

    /** What an install is of. */
    public enum Choice {
        SECURITY("security", null),
        ALL("all", null),
        PACKAGE("package", null),
        MEND("mend", "mend"),
        DATABASE("database", "database");

        private final String key;
        private final @Nullable String mode;

        Choice(@NonNull String key, @Nullable String mode) {
            this.key = key;
            this.mode = mode;
        }

        public @NonNull String key() {
            return this.key;
        }

        /** @throws Violations for a key that names none */
        public static @NonNull Choice ofKey(@Nullable String key) {
            Choice choice = BlastCollection.first(values(), each -> each.key.equals(key));
            if (choice == null) {
                throw Violations.ofForm(words("choice_unknown"));
            }
            return choice;
        }
    }

    /** The server did not do what was asked, with what it said or a word SystemWords.reason knows. */
    public static final class NotAnswered extends Exception {

        /** Whether its helper refused, which it does before it does anything. */
        private final boolean refused;

        NotAnswered(@NonNull String said) {
            this(said, false);
        }

        NotAnswered(@NonNull String said, boolean refused) {
            super(said);
            this.refused = refused;
        }
    }

    private SystemUpdates() {
    }

    /** @return whether the machine's security updates go in every night: unless one of its records says no */
    public static boolean nightly(@NonNull List<Row> records) {
        return records.stream().noneMatch(record -> Boolean.FALSE.equals(record.get(HostModel.SECURITY_UPDATES)));
    }

    /** @return when, by the office clock */
    public static @NonNull LocalTime nightlyAt(@NonNull List<Row> records) {
        for (Row record : records) {
            String at = record.get(HostModel.SECURITY_UPDATES_AT);
            if (at != null && at.matches("([01]\\d|2[0-3]):[0-5]\\d")) {
                return LocalTime.parse(at);
            }
        }
        return USUAL;
    }

    /** Sets the nightly install of a server's machine on every record of it. */
    public static void setNightly(@NonNull Row server, boolean on, @Nullable LocalTime at) {
        for (Row record : ServerMachines.recordsOf(server)) {
            record.set(HostModel.SECURITY_UPDATES, on);
            if (at != null) {
                record.set(HostModel.SECURITY_UPDATES_AT, at.toString().substring(0, 5));
            }
            record.set(HostModel.SECURITY_UPDATES_SET_AT, Now.instant());
            ServerRecords.saveSet(record);
        }
    }

    /** @return what the machine last said, null while it was never asked */
    public static @Nullable Row stored(@NonNull String machine) {
        return Models.get(ServerSystemModel.class).find().noCache().where(ServerSystemModel.MACHINE.eq(machine))
            .first();
    }

    /** @return its state as last read, null while it was never read */
    public static @Nullable SystemState stateOf(@Nullable Row stored) {
        String said = stored == null ? null : stored.get(ServerSystemModel.SAID);
        return said == null ? null : PackageManagers.read(said);
    }

    /** @return the machine's newest installs, newest first */
    public static @NonNull List<Row> runsOf(@NonNull String machine, int limit) {
        return Models.get(SystemUpdateRunModel.class).find().noCache()
            .where(SystemUpdateRunModel.MACHINE.eq(machine)).orderBy(SystemUpdateRunModel.STARTED_AT, SortOrder.DESC)
            .orderBy(SystemUpdateRunModel.ID, SortOrder.DESC).limit(limit).all();
    }

    /** @return each machine's newest install, one query for any number of them */
    public static @NonNull Map<String, Row> newestOf(@NonNull Collection<String> machines) {
        return Models.get(SystemUpdateRunModel.class).find().noCache()
            .orderBy(SystemUpdateRunModel.STARTED_AT, SortOrder.DESC).orderBy(SystemUpdateRunModel.ID, SortOrder.DESC)
            .firstOfEach(SystemUpdateRunModel.MACHINE, machines);
    }

    /** @return the machine's install that runs, or whose end was not read yet; null when none */
    public static @Nullable Row running(@NonNull String machine) {
        return Models.get(SystemUpdateRunModel.class).find().noCache()
            .where(SystemUpdateRunModel.MACHINE.eq(machine))
            .and(SystemUpdateRunModel.OUTCOME.eq(SystemOutcome.RUNNING.key())).first();
    }

    /**
     * Reads the machine: its package lists anew when asked, its state, and whether its own nightly updates stand as the
     * switch says; stores it with the start it was said in, sums it up on every record of the machine and tells what
     * changed.
     *
     * AIDEV-NOTE: the machine's own nightly updates go off only here, after a reading that succeeded with the switch
     * on: from then on Hohenheim's are armed. With the switch off they are given back.
     *
     * @throws NotAnswered when it did not say its state; what was stored before stays, with its date
     */
    public static @NonNull SystemState refresh(@NonNull Row server, boolean lists) throws NotAnswered {
        String machine = ServerMachines.keyOf(server);
        List<Row> records = ServerMachines.recordsOf(server);
        try {
            HostShell shell = shellOf(records);
            if (lists) {
                // A source that would not be read is named in the state; only no answer at all is a failure below.
                shell.run(PrivilegedHelper.throughHelper(shell, PrivilegedHelper.Verb.UPDATES_LISTS), LISTS_SECONDS);
            }
            // Asked before the state: a machine that restarts in between is read again, never taken for read.
            String boot = SystemStarts.ask(shell);
            String said = whole(shell);
            SystemState state = PackageManagers.read(said);
            SystemState.Packages packages = state.packages();
            boolean on = nightly(records);
            if (packages != null && packages.taken() != on && (packages.own() || packages.taken())) {
                ask(shell, READ_SECONDS, PrivilegedHelper.Verb.UPDATES_OWN, null, on ? "on" : "off");
                said = whole(shell);
                state = PackageManagers.read(said);
            }
            heard(records, null);
            store(machine, said, null, boot);
            sumUp(server);
            return state;
        } catch (NotAnswered failed) {
            heard(records, failed.getMessage());
            store(machine, null, failed.getMessage(), null);
            throw failed;
        }
    }

    private static void heard(@NonNull List<Row> records, @Nullable String said) {
        Row through = ServerMachines.shellRecord(records);
        if (through != null) {
            HelperRefusals.heard(through, PrivilegedHelper.Verb.UPDATES_READ, said);
        }
    }

    /** @return the shell that reaches the machine itself */
    private static @NonNull HostShell shellOf(@NonNull List<Row> records) throws NotAnswered {
        Row through = ServerMachines.shellRecord(records);
        if (through == null) {
            throw new NotAnswered("unreachable");
        }
        // A person's own press alone comes here with an account that ran no helper: its grant may be there by now.
        if (PrivilegedHelperCheck.runsNone(through)) {
            through = PrivilegedHelperCheck.askedNow(through);
            if (PrivilegedHelperCheck.runsNone(through)) {
                throw new NotAnswered(NOT_OURS);
            }
        }
        return HostShell.forHost(through);
    }

    private static @NonNull String whole(@NonNull HostShell shell) throws NotAnswered {
        String said = ask(shell, READ_SECONDS, PrivilegedHelper.Verb.UPDATES_READ, null);
        if (!said.contains("\n@@ end")) {
            throw new NotAnswered("broke-off");
        }
        return said;
    }

    private static @NonNull String ask(@NonNull HostShell shell, int seconds, PrivilegedHelper.@NonNull Verb verb,
                                       @Nullable List<String> names, @NonNull String... args) throws NotAnswered {
        String script = PrivilegedHelper.throughHelper(shell, verb, args);
        HostShell.Result result = names == null ? shell.run(script + " </dev/null", seconds)
            : shell.runGiving(script, names.isEmpty() ? "" : String.join("\n", names) + "\n", seconds);
        if (!result.ok()) {
            throw new NotAnswered(result.text().isBlank() ? "no-answer" : result.text().strip(),
                result.exitCode() == REFUSED || result.exitCode() == MISUSED);
        }
        return result.text();
    }

    /** @return the machine's row, a new one not saved yet when it has none */
    static @NonNull Row storedOrNew(@NonNull String machine) {
        Row row = stored(machine);
        if (row == null) {
            row = Models.get(ServerSystemModel.class).createEmptyRow();
            row.set(ServerSystemModel.MACHINE, machine);
        }
        return row;
    }

    /** @param boot the start it was said in, null when the machine did not say it */
    private static synchronized void store(@NonNull String machine, @Nullable String said, @Nullable String trouble,
                                           @Nullable String boot) {
        Row row = storedOrNew(machine);
        row.set(ServerSystemModel.TRIED_AT, Now.instant());
        row.set(ServerSystemModel.TROUBLE, trouble);
        if (said != null) {
            row.set(ServerSystemModel.SAID, said);
            row.set(ServerSystemModel.READ_AT, Now.instant());
            row.set(ServerSystemModel.READ_BOOT, boot);
            if (boot != null) {
                row.set(ServerSystemModel.SEEN_BOOT, boot);
            }
            if (row.get(ServerSystemModel.FIRST_READ_AT) == null) {
                row.set(ServerSystemModel.FIRST_READ_AT, Now.instant());
            }
        }
        Models.get(ServerSystemModel.class).save(row);
    }

    /** Sums up on every record of the server's machine what is stored of it, and tells what a present reading found. */
    static synchronized void sumUp(@NonNull Row server) {
        String machine = ServerMachines.keyOf(server);
        List<Row> records = ServerMachines.recordsOf(server);
        Row stored = stored(machine);
        SystemState state = stateOf(stored);
        if (state == null) {
            return;
        }
        List<Row> runs = Models.get(SystemUpdateRunModel.class).find().noCache()
            .where(SystemUpdateRunModel.MACHINE.eq(machine))
            .and(SystemUpdateRunModel.OUTCOME.notIn(List.of(SystemOutcome.RUNNING.key(),
                SystemOutcome.SKIPPED.key()))).orderBy(SystemUpdateRunModel.STARTED_AT, SortOrder.DESC)
            .orderBy(SystemUpdateRunModel.ID, SortOrder.DESC).limit(1).all();
        SystemSummary summary = SystemSummary.of(state, runs.isEmpty() ? null
            : SystemOutcome.ofKey(runs.getFirst().get(SystemUpdateRunModel.OUTCOME)),
            SystemSummary.of(records.getFirst()), SystemStarts.stale(stored), SystemStarts.restartingSince(stored),
            MachineServices.ofWire(stored.get(ServerSystemModel.SERVICES)));
        for (Row record : records) {
            if (!summary.json().equals(record.get(HostModel.SYSTEM))) {
                record.set(HostModel.SYSTEM, summary.json());
                ServerRecords.saveSet(record);
            }
        }
        if (!summary.rereading() && summary.restarting() == null) {
            SystemAlerts.judge(records.getFirst(), ServerMachines.nameOf(records), summary);
        }
    }

    /** @return every package installed on the machine, asked now */
    public static @NonNull List<SystemState.Installed> installed(@NonNull Row server) throws NotAnswered {
        return managerOf(server).installed(installedSaid(server));
    }

    /** @return the same in the machine's own words */
    static @NonNull String installedSaid(@NonNull Row server) throws NotAnswered {
        return ask(shellOf(ServerMachines.recordsOf(server)), READ_SECONDS, PrivilegedHelper.Verb.UPDATES_READ, null,
            "packages");
    }

    /** @return the package manager the machine's last reading was of */
    private static @NonNull PackageManager managerOf(@NonNull Row server) throws NotAnswered {
        Row stored = stored(ServerMachines.keyOf(server));
        String said = stored == null ? null : stored.get(ServerSystemModel.SAID);
        PackageManager manager = said == null ? null : PackageManagers.of(said);
        if (manager == null) {
            throw new NotAnswered("not-read");
        }
        return manager;
    }

    /**
     * @param name the package for {@link Choice#PACKAGE}, else null
     * @return the packages a choice asks for, from the last reading: a night's leave out what is left to a person
     */
    static @NonNull List<String> namesOf(SystemState.@NonNull Packages packages, @NonNull Trigger trigger,
                                         @NonNull Choice choice, @Nullable String name) {
        return switch (choice) {
            case SECURITY -> packages.security().stream().map(SystemState.Update::name)
                .filter(each -> trigger == Trigger.PERSON || !SystemKept.leftToAPerson(each)).toList();
            case ALL -> packages.updates().stream().map(SystemState.Update::name).toList();
            case PACKAGE -> packages.updates().stream().map(SystemState.Update::name)
                .filter(each -> each.equals(name)).toList();
            case MEND, DATABASE -> List.of();
        };
    }

    /** @return what a person's install of the choice would do, rehearsed on the machine now */
    public static @NonNull SystemRehearsal rehearse(@NonNull Row server, @NonNull Choice choice, @Nullable String name)
            throws NotAnswered {
        return managerOf(server).rehearsal(rehearsalSaid(server, choice, name));
    }

    /** @return the same in the machine's own words, empty when nothing of the choice waits */
    static @NonNull String rehearsalSaid(@NonNull Row server, @NonNull Choice choice, @Nullable String name)
            throws NotAnswered {
        managerOf(server);
        SystemState state = Objects.requireNonNull(stateOf(stored(ServerMachines.keyOf(server))));
        List<String> names = namesOf(Objects.requireNonNull(state.packages()), Trigger.PERSON, choice, name);
        return names.isEmpty() ? "" : ask(shellOf(ServerMachines.recordsOf(server)), LISTS_SECONDS,
            PrivilegedHelper.Verb.UPDATES_REHEARSE, names, "pressed");
    }

    /**
     * Starts an install on the machine.
     *
     * @param operationRun the operation run whose press this is, null for a night
     * @return its row; one whose start was not answered stays running until the machine says whether it knows it
     * @throws Violations when one runs or starts there, or there is nothing to install
     */
    public static @NonNull Row start(@NonNull Row server, @NonNull Trigger trigger, @NonNull Choice choice,
                                     @Nullable String name, @Nullable String askedBy, @Nullable Long operationRun) {
        String machine = ServerMachines.keyOf(server);
        Lease starting = Leases.of(Models.get(SystemUpdateRunModel.class).getResolvedDatasource())
            .tryAcquire(STARTS.key(machine));
        if (starting == null) {
            throw Violations.ofForm(words("already_running"));
        }
        Row run;
        try {
            run = opened(machine, trigger, choice, name, askedBy, operationRun);
        } finally {
            starting.release();
        }
        String packages = run.get(SystemUpdateRunModel.PACKAGES);
        try {
            ask(shellOf(ServerMachines.recordsOf(server)), READ_SECONDS, PrivilegedHelper.Verb.UPDATES_START,
                packages == null || packages.isEmpty() ? List.of() : List.of(packages.split("\n")),
                run.get(SystemUpdateRunModel.TOKEN), choice.mode != null ? choice.mode
                    : trigger == Trigger.NIGHTLY ? "nightly" : "pressed");
        } catch (NotAnswered failed) {
            // Refused, nothing was done. Else it may have arrived: its number says so when it is asked for (look).
            run.set(SystemUpdateRunModel.REASON, failed.getMessage());
            if (failed.refused) {
                run.set(SystemUpdateRunModel.OUTCOME, SystemOutcome.NOT_STARTED.key());
                run.set(SystemUpdateRunModel.ENDED_AT, Now.instant());
            }
            Models.get(SystemUpdateRunModel.class).save(run);
        }
        return run;
    }

    /** @return the row of a new install of the choice; the caller holds the machine's start */
    private static @NonNull Row opened(@NonNull String machine, @NonNull Trigger trigger, @NonNull Choice choice,
                                       @Nullable String name, @Nullable String askedBy,
                                       @Nullable Long operationRun) {
        if (running(machine) != null) {
            throw Violations.ofForm(words("already_running"));
        }
        SystemState state = stateOf(stored(machine));
        List<String> names = List.of();
        if (choice.mode == null) {
            names = state == null || state.packages() == null ? List.of()
                : namesOf(state.packages(), trigger, choice, name);
            if (names.isEmpty()) {
                throw Violations.ofForm(words(state == null || state.packages() == null ? "not_read"
                    : "nothing_waits"));
            }
        }
        return open(machine, trigger, choice, names, askedBy, operationRun, SystemOutcome.RUNNING);
    }

    private static @NonNull Row open(@NonNull String machine, @NonNull Trigger trigger, @NonNull Choice choice,
                                     @NonNull List<String> names, @Nullable String askedBy,
                                     @Nullable Long operationRun, @NonNull SystemOutcome outcome) {
        SystemUpdateRunModel runs = Models.get(SystemUpdateRunModel.class);
        Row run = runs.createEmptyRow();
        run.set(SystemUpdateRunModel.MACHINE, machine);
        run.set(SystemUpdateRunModel.TOKEN, UUID.randomUUID().toString().replace("-", ""));
        run.set(SystemUpdateRunModel.TRIGGER, trigger.key());
        run.set(SystemUpdateRunModel.CHOICE, choice.key());
        run.set(SystemUpdateRunModel.PACKAGES, String.join("\n", names));
        run.set(SystemUpdateRunModel.ASKED_BY, askedBy);
        run.set(SystemUpdateRunModel.OPERATION_RUN, operationRun);
        run.set(SystemUpdateRunModel.STARTED_AT, Now.instant());
        run.set(SystemUpdateRunModel.OUTCOME, outcome.key());
        runs.save(run);
        return run;
    }

    /**
     * Follows an install on this thread until its end is read, or the machine did not answer for ten minutes: the
     * minute task then reads it.
     *
     * @param heard told each new line of its story, without its time
     * @return its row as it stands then
     */
    public static @NonNull Row follow(@NonNull Row server, @NonNull Row run, @NonNull Consumer<String> heard) {
        String token = run.get(SystemUpdateRunModel.TOKEN);
        FOLLOWED.add(token);
        try {
            int told = 0;
            Now.Deadline silent = Now.deadline(Duration.ofMinutes(10));
            while (SystemOutcome.RUNNING.key().equals(run.get(SystemUpdateRunModel.OUTCOME)) && !silent.passed()) {
                Pace.sleep(LOOK);
                if (look(server, run)) {
                    silent = Now.deadline(Duration.ofMinutes(10));
                }
                List<String> story = storyOf(run);
                for (String line : story.subList(told, story.size())) {
                    heard.accept(line.substring(line.indexOf(' ') + 1));
                }
                told = story.size();
            }
            return run;
        } catch (InterruptedException stopping) {
            // This Hohenheim stops: the install goes on, and whoever runs next reads its end.
            Thread.currentThread().interrupt();
            return run;
        } finally {
            FOLLOWED.remove(token);
        }
    }

    /** @return an install's story, each line "seconds words" as its machine wrote it */
    public static @NonNull List<String> storyOf(@NonNull Row run) {
        String story = run.get(SystemUpdateRunModel.STORY);
        return story == null || story.isBlank() ? List.of() : Arrays.asList(story.split("\n"));
    }

    /**
     * Asks the machine where an install stands and writes what it said.
     *
     * @return whether it answered
     */
    private static boolean look(@NonNull Row server, @NonNull Row run) {
        List<String> story = storyOf(run);
        String said;
        try {
            said = ask(shellOf(ServerMachines.recordsOf(server)), READ_SECONDS, PrivilegedHelper.Verb.UPDATES_FOLLOW,
                null, run.get(SystemUpdateRunModel.TOKEN), String.valueOf(story.size() + 1));
        } catch (NotAnswered silent) {
            return false;
        }
        StringBuilder more = new StringBuilder(String.join("\n", story));
        String stands = "";
        for (String line : said.split("\n")) {
            if (line.startsWith("said ")) {
                more.append(more.isEmpty() ? "" : "\n").append(line.substring("said ".length()));
            } else if (!line.isBlank()) {
                stands = line;
            }
        }
        String[] end = stands.split(" ", 3);
        SystemOutcome outcome = switch (end[0]) {
            case "running" -> SystemOutcome.RUNNING;
            case "end" -> end.length < 2 ? SystemOutcome.UNKNOWN : SystemOutcome.ofEnd(end[1]);
            case "gone" -> SystemOutcome.INTERRUPTED;
            // Its start may still be on its way.
            case "unknown" -> Now.instant().isBefore(run.get(SystemUpdateRunModel.STARTED_AT).plus(ARRIVES))
                ? SystemOutcome.RUNNING : SystemOutcome.NOT_STARTED;
            default -> null;
        };
        if (outcome == null) {
            return false;
        }
        String now = more.toString();
        if (outcome == SystemOutcome.RUNNING && now.equals(run.get(SystemUpdateRunModel.STORY))) {
            return true;
        }
        run.set(SystemUpdateRunModel.STORY, now);
        run.set(SystemUpdateRunModel.OUTCOME, outcome.key());
        if (outcome != SystemOutcome.RUNNING) {
            run.set(SystemUpdateRunModel.ENDED_AT, Now.instant());
            if (end[0].equals("end")) {
                run.set(SystemUpdateRunModel.REASON, end.length > 2 ? end[2] : null);
            }
        }
        Models.get(SystemUpdateRunModel.class).save(run);
        return true;
    }

    /** Reads where an install nobody here follows stands, and its machine again once it ended. */
    private static void settle(@NonNull Row server, @NonNull Row run) {
        look(server, run);
        if (!SystemOutcome.RUNNING.key().equals(run.get(SystemUpdateRunModel.OUTCOME))) {
            reread(server, false);
        }
    }

    private static void reread(@NonNull Row server, boolean lists) {
        try {
            refresh(server, lists);
        } catch (NotAnswered silent) {
            Blast.log("SYSTEM: the updates of", server.get(HostModel.NAME), "were not read -", silent.getMessage());
        }
    }

    /**
     * Reads a machine that started after its last reading: its state at once, then its lists where they are older.
     *
     * @param since how new its package lists have to be
     */
    private static void afterStart(@NonNull Row server, @NonNull Instant since) {
        try {
            SystemState.Packages packages = refresh(server, false).packages();
            if (packages != null && before(packages.listsAt(), since)) {
                refresh(server, true);
            }
        } catch (NotAnswered silent) {
            Blast.log("SYSTEM:", server.get(HostModel.NAME), "was not read after its start -", silent.getMessage());
        }
    }

    /**
     * The minute's work, one step per machine: the end of an install nobody follows is read, a machine whose reading
     * is a day old or of an earlier start of it is read, and a night's install that is due is started, or written down
     * as skipped with why once its
     * three hours are over.
     *
     * AIDEV-NOTE: what is due is judged here, in as many queries for a hundred machines as for one; every machine that
     * has to be asked is asked on {@link #ASKS} and never waited for, so one that hangs (its package lists may take
     * {@link #LISTS_SECONDS}) holds up nobody else's night. A machine still being asked gets no second ask.
     *
     * AIDEV-NOTE: a night is due from its hour on for {@link #WINDOW}, once per occurrence, and only one that comes
     * {@link #SEEN_FIRST} after the machine's first reading, so somebody can see beforehand what waits, and after a
     * person last set the switch: a change of the hour in those hours starts nothing that same night. The machine is read first and installs in a later minute, so never
     * from yesterday's lists.
     *
     * @return how many machines are asked or got a night written down
     */
    public static int runDue() {
        List<Row> all = Models.get(HostModel.class).find().all();
        SystemStarts.lookHere(all);
        Map<String, List<Row>> machines = new LinkedHashMap<>();
        for (Row server : all) {
            machines.computeIfAbsent(ServerMachines.keyOf(server), key -> ServerMachines.recordsOf(server, all));
        }
        Map<String, Row> running = running(machines.keySet());
        Map<String, Row> stamps = byMachine(Models.get(ServerSystemModel.class).find().noCache().only(
            ServerSystemModel.MACHINE, ServerSystemModel.READ_AT, ServerSystemModel.TRIED_AT,
            ServerSystemModel.FIRST_READ_AT, ServerSystemModel.READ_BOOT, ServerSystemModel.SEEN_BOOT,
            ServerSystemModel.RESTART_BOOT, ServerSystemModel.RESTART_AT, ServerSystemModel.TROUBLE).all());
        Map<String, Row> newest = newestOf(machines.keySet());
        Instant now = Now.instant();
        Map<String, Instant> nights = new LinkedHashMap<>();
        int acted = 0;
        for (Map.Entry<String, List<Row>> machine : machines.entrySet()) {
            String key = machine.getKey();
            Row server = machine.getValue().getFirst();
            Row run = running.get(key);
            if (run != null) {
                acted += !FOLLOWED.contains(run.get(SystemUpdateRunModel.TOKEN))
                    && asked(key, server, () -> settle(server, run)) ? 1 : 0;
                continue;
            }
            Row through = ServerMachines.shellRecord(machine.getValue());
            if (through == null || PrivilegedHelperCheck.runsNone(through)) {
                continue;
            }
            Row stored = stamps.get(key);
            if (stored != null && stored.get(ServerSystemModel.RESTART_AT) != null
                    && !SystemStarts.within(stored.get(ServerSystemModel.RESTART_AT))) {
                SystemStarts.notRestarting(server);
            }
            Instant slot = stored == null || !nightly(machine.getValue()) ? null
                : slot(machine.getValue(), stored, now);
            if (stored != null && HelperRefusals.outgrown(through, PrivilegedHelper.Verb.UPDATES_READ,
                    stored.get(ServerSystemModel.TROUBLE))) {
                acted += asked(key, server, () -> reread(server, true)) ? 1 : 0;
            } else if (SystemStarts.stale(stored) && before(stored.get(ServerSystemModel.TRIED_AT),
                    now.minus(AGAIN_TONIGHT))) {
                acted += asked(key, server, () -> afterStart(server, slot == null ? now.minus(DAILY) : slot)) ? 1 : 0;
            } else if (slot != null) {
                nights.put(key, slot);
            } else if (stored == null || (before(stored.get(ServerSystemModel.READ_AT), now.minus(DAILY))
                    || endedAfter(newest.get(key), stored.get(ServerSystemModel.READ_AT)))
                    && before(stored.get(ServerSystemModel.TRIED_AT), now.minus(AGAIN))) {
                acted += asked(key, server, () -> reread(server, true)) ? 1 : 0;
            }
        }
        return nights.isEmpty() ? acted : acted + night(nights, machines, stamps, now);
    }

    /** @return whether an install ended there that the reading does not know, its follower stopped before that */
    private static boolean endedAfter(@Nullable Row run, @Nullable Instant read) {
        Instant ended = run == null || SystemOutcome.SKIPPED.key().equals(run.get(SystemUpdateRunModel.OUTCOME)) ? null
            : run.get(SystemUpdateRunModel.ENDED_AT);
        return ended != null && before(read, ended);
    }

    /** The minute's work on the machines whose night it is, by when it began. */
    private static int night(@NonNull Map<String, Instant> nights, @NonNull Map<String, List<Row>> machines,
                             @NonNull Map<String, Row> stamps, @NonNull Instant now) {
        for (Row run : Models.get(SystemUpdateRunModel.class).find().noCache()
                .only(SystemUpdateRunModel.MACHINE, SystemUpdateRunModel.STARTED_AT)
                .where(SystemUpdateRunModel.TRIGGER.eq(Trigger.NIGHTLY.key()))
                .and(SystemUpdateRunModel.STARTED_AT.gte(Collections.min(nights.values()))).all()) {
            Instant slot = nights.get(run.get(SystemUpdateRunModel.MACHINE));
            if (slot != null && !before(run.get(SystemUpdateRunModel.STARTED_AT), slot)) {
                nights.remove(run.get(SystemUpdateRunModel.MACHINE));
            }
        }
        int acted = 0;
        Set<String> read = new LinkedHashSet<>();
        for (Map.Entry<String, Instant> night : nights.entrySet()) {
            String key = night.getKey();
            Row server = machines.get(key).getFirst();
            Instant tried = stamps.get(key).get(ServerSystemModel.TRIED_AT);
            if (!before(stamps.get(key).get(ServerSystemModel.READ_AT), night.getValue())) {
                read.add(key);
            } else if (over(night.getValue(), now)) {
                skipped(key, "silent");
                acted++;
            } else if (before(tried, night.getValue()) || before(tried, now.minus(AGAIN_TONIGHT))) {
                acted += asked(key, server, () -> reread(server, true)) ? 1 : 0;
            }
        }
        Map<String, Row> stored = storedOf(read);
        read.removeIf(key -> {
            SystemState state = stateOf(stored.get(key));
            return state == null || state.packages() == null
                || namesOf(state.packages(), Trigger.NIGHTLY, Choice.SECURITY, null).isEmpty();
        });
        String busy = read.isEmpty() ? null : NightWaits.busy();
        for (String key : read) {
            Row server = machines.get(key).getFirst();
            if (busy == null) {
                acted += asked(key, server, () -> start(server, Trigger.NIGHTLY, Choice.SECURITY, null, null,
                    null)) ? 1 : 0;
            } else if (over(nights.get(key), now)) {
                skipped(key, busy);
                acted++;
            }
        }
        return acted;
    }

    private static boolean before(@Nullable Instant at, @NonNull Instant than) {
        return at == null || at.isBefore(than);
    }

    /** @return whether a night's last minute came */
    private static boolean over(@NonNull Instant slot, @NonNull Instant now) {
        return !now.isBefore(slot.plus(WINDOW).minus(Duration.ofMinutes(1)));
    }

    /** @return the installs that run, by machine; one whose server was removed ends here */
    private static @NonNull Map<String, Row> running(@NonNull Set<String> machines) {
        Map<String, Row> running = byMachine(Models.get(SystemUpdateRunModel.class).find().noCache()
            .where(SystemUpdateRunModel.OUTCOME.eq(SystemOutcome.RUNNING.key())).all());
        for (Row run : running.values()) {
            if (!machines.contains(run.get(SystemUpdateRunModel.MACHINE))) {
                // Nobody can ask it any more, so how it ended is not known.
                run.set(SystemUpdateRunModel.OUTCOME, SystemOutcome.INTERRUPTED.key());
                run.set(SystemUpdateRunModel.ENDED_AT, Now.instant());
                Models.get(SystemUpdateRunModel.class).save(run);
            }
        }
        return running;
    }

    /** Asks a machine on the pool, not waited for; @return false while it is asked already or the runtime stops */
    private static boolean asked(@NonNull String machine, @NonNull Row server, @NonNull Runnable ask) {
        if (!ASKED.add(machine)) {
            return false;
        }
        try {
            ASKS.get().runAsync(ask).whenComplete((done, failed) -> {
                ASKED.remove(machine);
                if (failed != null) {
                    Blast.log("SYSTEM: the minute of", server.get(HostModel.NAME), "failed -",
                        AsyncFailures.cause(failed));
                }
            });
            return true;
        } catch (IllegalStateException stopping) {
            ASKED.remove(machine);
            return false;
        }
    }

    /** @return whether every machine the minute's work asks answered or was given up within the time, for tests */
    static boolean awaitAsked(@NonNull Duration timeout) {
        return ASKS.awaitIdle(timeout);
    }

    /** @return the start of the night's install the clock stands in, null outside its hours or too soon after its first reading */
    private static @Nullable Instant slot(@NonNull List<Row> records, @NonNull Row stored, @NonNull Instant now) {
        ZonedDateTime office = now.atZone(OfficeZone.office());
        ZonedDateTime slot = office.with(nightlyAt(records));
        if (slot.isAfter(office)) {
            slot = slot.minusDays(1);
        }
        Instant start = slot.toInstant();
        Instant first = stored.get(ServerSystemModel.FIRST_READ_AT);
        for (Row record : records) {
            Instant set = record.get(HostModel.SECURITY_UPDATES_SET_AT);
            if (set != null && !start.isAfter(set)) {
                return null;
            }
        }
        return now.isBefore(start.plus(WINDOW)) && first != null && !start.isBefore(first.plus(SEEN_FIRST))
            ? start : null;
    }

    private static void skipped(@NonNull String machine, @NonNull String why) {
        Row run = open(machine, Trigger.NIGHTLY, Choice.SECURITY, List.of(), null, null,
            SystemOutcome.SKIPPED);
        run.set(SystemUpdateRunModel.ENDED_AT, Now.instant());
        run.set(SystemUpdateRunModel.REASON, why);
        Models.get(SystemUpdateRunModel.class).save(run);
    }

    /** @return the machines' readings by machine, one query for any number of them */
    public static @NonNull Map<String, Row> storedOf(@NonNull Collection<String> machines) {
        return machines.isEmpty() ? Map.of() : byMachine(Models.get(ServerSystemModel.class).find().noCache()
            .where(ServerSystemModel.MACHINE.in(List.copyOf(machines))).all());
    }

    private static @NonNull Map<String, Row> byMachine(@NonNull List<Row> rows) {
        Map<String, Row> machines = new LinkedHashMap<>();
        for (Row row : rows) {
            machines.put((String) row.get("machine"), row);
        }
        return machines;
    }

    static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.SYSTEM_UPDATES.of(key);
    }
}
