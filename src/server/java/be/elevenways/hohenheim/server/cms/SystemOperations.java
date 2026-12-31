package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SystemUpdateRunModel;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.hohenheim.server.host.MachineSwitch;
import be.elevenways.hohenheim.server.host.MemoryGuard;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.host.SshKeys;
import be.elevenways.hohenheim.server.host.SshPasswords;
import be.elevenways.hohenheim.server.host.system.MachineServices;
import be.elevenways.hohenheim.server.host.system.SystemHeld;
import be.elevenways.hohenheim.server.host.system.SystemOutcome;
import be.elevenways.hohenheim.server.host.system.SystemRehearsal;
import be.elevenways.hohenheim.server.host.system.SystemState;
import be.elevenways.hohenheim.server.host.system.SystemStory;
import be.elevenways.hohenheim.server.host.system.SystemSummary;
import be.elevenways.hohenheim.server.host.system.SystemUpdates;
import be.elevenways.hohenheim.server.host.system.SystemWords;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ListStyle;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.OperationSteps;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TimeField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.peer.HeldRow;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationCall;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * The updates of a server's own operating system as operations: look again, install, repair, put the package database
 * back, and the nightly switch with its hour; the System tab's buttons and the assistant's tools run the same ones.
 *
 * AIDEV-NOTE: every one but the read RUNS WHERE ITS SUBJECT LIVES (the read's tool call is itself carried there, and a
 * page reads through SystemHeld). An install's run follows it and says each step; one this
 * Hohenheim stops following (a restart, a server that fell silent) goes on by itself, and the minute task writes its
 * end on its row (SystemUpdates.runDue), which is what a page reads. The run itself is never picked up again.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SystemOperations {

    /** What an install is of: security, all or package. */
    public static final StringField CHOICE = StringField.builder("choice")
        .label(HohenheimMicrocopy.SYSTEM_UPDATES.of("choice")).help(HohenheimMicrocopy.SYSTEM_UPDATES.of("choice_help"))
        .build();

    /** The one package of an install of one. */
    public static final StringField PACKAGE = StringField.builder("package_name")
        .label(HohenheimMicrocopy.SYSTEM_UPDATES.of("package"))
        .help(HohenheimMicrocopy.SYSTEM_UPDATES.of("package_help"))
        .build();

    /** Whether the security updates go in every night; left out it stays what it was. */
    public static final BooleanField ON = BooleanField.builder("on")
        .label(HohenheimMicrocopy.SYSTEM_UPDATES.of("nightly"))
        .help(HohenheimMicrocopy.SYSTEM_UPDATES.of("nightly_help"))
        .nullable(true).build();

    /** Whether a server's memory guard runs; left out it stays what it was. */
    public static final BooleanField GUARD_RUNS = BooleanField.builder("guard")
        .label(HohenheimMicrocopy.SERVER_OVERVIEW.of("memory_guard_switch"))
        .help(HohenheimMicrocopy.SERVER_OVERVIEW.of("memory_guard_does"))
        .nullable(true).build();

    /** Whether a server's sshd refuses every password it asks for; left out it stays what it was. */
    public static final BooleanField PASSWORDS_REFUSED = BooleanField.builder("refuse")
        .label(HohenheimMicrocopy.SERVER_OVERVIEW.of("ssh_passwords_switch"))
        .help(HohenheimMicrocopy.SERVER_OVERVIEW.of("ssh_passwords_does"))
        .nullable(true).build();

    /** When, by the office clock; left out it stays what it was. */
    public static final TimeField AT = TimeField.builder("at")
        .label(HohenheimMicrocopy.SYSTEM_UPDATES.of("nightly_at")).build();

    /** What the assistant reads: updates, installed, or what an install of security, all or package would do. */
    public static final StringField PART = StringField.builder("part")
        .label(HohenheimMicrocopy.SYSTEM_UPDATES.of("part")).help(HohenheimMicrocopy.SYSTEM_UPDATES.of("part_help"))
        .build();

    /** What an install can be of; the others are the repairs' own. */
    private static final Map<String, SystemUpdates.Choice> INSTALLS = Map.of(
        SystemUpdates.Choice.SECURITY.key(), SystemUpdates.Choice.SECURITY,
        SystemUpdates.Choice.ALL.key(), SystemUpdates.Choice.ALL,
        SystemUpdates.Choice.PACKAGE.key(), SystemUpdates.Choice.PACKAGE);

    private static final String UPDATES = "updates";
    private static final String INSTALLED = "installed";

    /** The most lines a read line names packages in. */
    private static final int NAMED = 12;

    /** @param choice security, all or package; @param package_name the package for the last */
    public record Install(@Nullable String choice, @Nullable String package_name) {
    }

    /** @param part updates, installed, security, all or package; @param package_name the package for the last */
    public record Read(@Nullable String part, @Nullable String package_name) {
    }

    /** @param on whether every night, null to leave it; @param at when, null to leave it */
    public record Nightly(@Nullable Boolean on, @Nullable LocalTime at) {
    }

    /** What the memory guard is switched to. */
    public record Guard(@Nullable Boolean guard) {
    }

    /** What sshd's refusal of every password is switched to. */
    public record Passwords(@Nullable Boolean refuse) {
    }

    /** Reads the package lists anew and the server's state after it. */
    public static final Operation<Row, Void, Microcopy> CHECK = StorageAreaActions.onServer("check_server_updates")
        .icon(Icon.of("rotate"))
        .result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        .command(OperationCommand.perVerbAndSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
        .background(OperationSteps.of(step("read")))
        .register();

    /** Installs the security updates, every update, or one named package. */
    public static final Operation<Row, Install, Microcopy> INSTALL = StorageAreaActions
        .onServer("install_server_updates")
        .icon(Icon.of("download"))
        .input(OperationInput.of(FormSpec.builder().add(Plain.of(CHOICE)).add(Plain.of(PACKAGE)).build(), Install.class,
            values -> new Install(values.get(CHOICE), values.get(PACKAGE))))
        .result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        .command(OperationCommand.perVerbAndSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
        .background(OperationSteps.of(step("mend"), step("fetch"), step("install"), step("again"), step("read")))
        .register();

    /** Mends what an interrupted install or a damaged download left. */
    public static final Operation<Row, Void, Microcopy> REPAIR = StorageAreaActions
        .onServer("repair_server_packages")
        .icon(Icon.of("hammer"))
        .result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        .command(OperationCommand.perVerbAndSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
        .background(OperationSteps.of(step("mend"), step("read")))
        .register();

    /** Puts the daily copy of the package database back, for one so damaged that nothing reads it. */
    public static final Operation<Row, Void, Microcopy> RESTORE_DATABASE = StorageAreaActions
        .onServer("restore_server_package_database")
        .icon(Icon.of("clock-rotate-left"))
        .result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        .command(OperationCommand.perVerbAndSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
        .background(OperationSteps.of(step("mend"), step("read")))
        .register();

    /** Switches the nightly security updates on or off, or moves their hour. */
    public static final Operation<Row, Nightly, Microcopy> SET_NIGHTLY = StorageAreaActions
        .onServer("set_server_security_updates")
        .icon(Icon.of("moon"))
        .input(OperationInput.of(FormSpec.builder().add(ON).add(Plain.of(AT)).build(), Nightly.class,
            values -> new Nightly(values.get(ON), values.get(AT))))
        .result(Microcopy.class)
        .facts(OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        .command(CmsCommands.TRANSACTIONAL)
        .register();

    /** Switches the memory guard of a server's machine on or off, told to the machine in the call. */
    public static final Operation<Row, Guard, Microcopy> SET_MEMORY_GUARD = StorageAreaActions
        .onServer("set_server_memory_guard")
        .icon(Icon.of("memory"))
        .input(OperationInput.of(FormSpec.builder().add(GUARD_RUNS).build(), Guard.class,
            values -> new Guard(values.get(GUARD_RUNS))))
        .result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        .command(CmsCommands.EXTERNAL)
        .notForAssistants("server_set writes memory_guard, with the server's other settings")
        .register();

    /** The fingerprint of the key named, and its name. */
    public static final StringField SSH_KEY = StringField.builder("key").required()
        .help(HohenheimMicrocopy.HELP.of("ssh_key")).build();
    public static final StringField SSH_KEY_NAME = StringField.builder("name")
        .label(HohenheimMicrocopy.SERVER_SSH_KEYS.of("name")).help(HohenheimMicrocopy.HELP.of("ssh_key_name")).build();

    /** @param name null or blank takes the name off */
    public record NamedKey(@NonNull String key, @Nullable String name) {
    }

    /** Gives one of the keys that open an account of a server a name. */
    public static final Operation<Row, NamedKey, Microcopy> NAME_SSH_KEY = StorageAreaActions
        .onServer("name_server_ssh_key")
        .icon(Icon.of("key"))
        .input(OperationInput.of(FormSpec.builder().add(Plain.of(SSH_KEY)).add(SSH_KEY_NAME).build(), NamedKey.class,
            values -> new NamedKey(values.get(SSH_KEY), values.get(SSH_KEY_NAME))))
        .result(Microcopy.class)
        .facts(OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        .command(CmsCommands.TRANSACTIONAL)
        .register();

    /** Switches whether a server's sshd refuses every password it asks for, told to the machine in the call. */
    public static final Operation<Row, Passwords, Microcopy> SET_SSH_PASSWORDS = StorageAreaActions
        .onServer("set_server_ssh_passwords")
        .icon(Icon.of("key"))
        .input(OperationInput.of(FormSpec.builder().add(PASSWORDS_REFUSED).build(), Passwords.class,
            values -> new Passwords(values.get(PASSWORDS_REFUSED))))
        .result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        .command(CmsCommands.EXTERNAL)
        .notForAssistants("server_set writes ssh_passwords, with the server's other settings")
        .register();

    /** Says one part of the updates of a server this Hohenheim keeps in lines, for the assistant. */
    public static final Operation<Row, Read, String> READ = StorageAreaActions.onServer("read_server_updates")
        .icon(Icon.of("list"))
        .input(OperationInput.of(FormSpec.builder().add(Plain.of(PART)).add(Plain.of(PACKAGE)).build(), Read.class,
            values -> new Read(values.get(PART), values.get(PACKAGE))))
        .result(String.class)
        .facts(OperationFact.READ_ONLY, OperationFact.REACHES_OUTSIDE)
        .register();

    static {
        OperationHandlers.attach(CHECK).availability((server, access) -> free(server)).handle(call -> {
            SystemState state = refreshed(call, true);
            call.reportStepDone(sentence(state));
            return sentence(state);
        });
        OperationHandlers.attach(INSTALL).availability((server, access) -> free(server))
            .preflight((server, asked) -> choiceOf(asked))
            .handle(call -> {
                Install asked = Objects.requireNonNull(call.input());
                return run(call, choiceOf(asked), asked.package_name());
            });
        OperationHandlers.attach(REPAIR).availability((server, access) -> free(server))
            .handle(call -> run(call, SystemUpdates.Choice.MEND, null));
        OperationHandlers.attach(RESTORE_DATABASE).availability((server, access) -> free(server))
            .handle(call -> run(call, SystemUpdates.Choice.DATABASE, null));
        OperationHandlers.attach(SET_NIGHTLY).handle(call -> {
            Nightly asked = Objects.requireNonNull(call.input());
            Row server = call.subject();
            boolean on = asked.on() != null ? asked.on() : SystemUpdates.nightly(ServerMachines.recordsOf(server));
            Microcopy unread = on ? unreadable(server) : null;
            if (unread != null) {
                throw Violations.ofForm(unread);
            }
            SystemUpdates.setNightly(server, on, asked.at());
            return words(on ? "nightly_set" : "nightly_cleared").withArg("server", nameOf(server))
                .withArg("at", SystemUpdates.nightlyAt(ServerMachines.recordsOf(server)));
        });
        OperationHandlers.attach(SET_MEMORY_GUARD).handle(call -> {
            Guard asked = Objects.requireNonNull(call.input());
            boolean on = asked.guard() != null ? asked.guard() : guarded(call.subject());
            MemoryGuard.SWITCH.fromTool(call.subject(), on ? MachineSwitch.ON : MachineSwitch.OFF).run();
            return HohenheimMicrocopy.SERVER_OVERVIEW.of(on ? "memory_guard_set_on" : "memory_guard_set_off")
                .withArg("server", nameOf(call.subject()));
        });
        OperationHandlers.attach(SET_SSH_PASSWORDS).handle(call -> {
            Passwords asked = Objects.requireNonNull(call.input());
            boolean on = asked.refuse() != null ? asked.refuse() : passwordsRefused(call.subject());
            SshPasswords.SWITCH.fromTool(call.subject(), on ? MachineSwitch.ON : MachineSwitch.OFF).run();
            Microcopy said = SshPasswords.saidAfterSwitch(call.subject(), List.of(SshPasswords.PASSWORDS));
            return said != null ? said : HohenheimMicrocopy.SERVER_OVERVIEW.of(on ? "ssh_passwords_set_on"
                : "ssh_passwords_set_off").withArg("server", nameOf(call.subject()));
        });
        OperationHandlers.attach(NAME_SSH_KEY).handle(call -> {
            NamedKey asked = Objects.requireNonNull(call.input());
            SshKeys.name(call.subject(), SSH_KEY_NAME.getName(), asked.key(), asked.name());
            return HohenheimMicrocopy.SERVER_SSH_KEYS.of(asked.name() == null || asked.name().isBlank() ? "unnamed"
                : "named").withArg("name", Objects.toString(asked.name(), "").strip());
        });
        OperationHandlers.attach(READ).handle(SystemOperations::read);
    }

    private SystemOperations() {
    }

    /**
     * @return the press that switches a server's memory guard the other way, in the menu of its own page
     *
     * AIDEV-NOTE: the choice its words were drawn for is the version it carries, so a page drawn before somebody
     * switched the guard is refused as out of date and never does the opposite of what its button says. A server
     * another Hohenheim keeps does not send its choice along, so it is switched there or through server_set.
     */
    static @NonNull PanelAction<Row> memoryGuardPlaced() {
        return switchPlaced(SET_MEMORY_GUARD, "memory_guard", SystemOperations::guarded, Guard::new,
            MemoryGuard::contained, server -> HohenheimMicrocopy.SERVER_OVERVIEW.of("memory_guard_does"));
    }

    /** @return the press that switches sshd's refusal of every password; its question names who still could use one */
    static @NonNull PanelAction<Row> sshPasswordsPlaced() {
        return switchPlaced(SET_SSH_PASSWORDS, "ssh_passwords", SystemOperations::passwordsRefused, Passwords::new,
            SshPasswords::unavailable, server -> {
                List<String> people = SshPasswords.people(guardedThrough(server));
                Microcopy does = HohenheimMicrocopy.SERVER_OVERVIEW.of("ssh_passwords_does");
                return people.isEmpty() ? does : Microcopy.sentences(List.of(HohenheimMicrocopy.SERVER_OVERVIEW
                    .of("ssh_passwords_locks_out").withArg("names", SshPasswords.namesOf(people)), does));
            });
    }

    /**
     * @param words what the keys of its words start with: _switch_on and _switch_off
     * @param on    whether it is on now, by the record that keeps its choice
     * @param none  whether the machine, by the record it is driven through, has nothing to switch
     * @param does  what the question says of it
     */
    private static <I> @NonNull PanelAction<Row> switchPlaced(@NonNull Operation<Row, I, Microcopy> operation,
            @NonNull String words, @NonNull Predicate<Row> on, @NonNull Function<Boolean, I> input,
            @NonNull Predicate<Row> none, @NonNull Function<Row, Microcopy> does) {
        Function<Row, Microcopy> press = server -> HohenheimMicrocopy.SERVER_OVERVIEW.of(words
            + (on.test(server) ? "_switch_off" : "_switch_on"));
        Microcopy named = HohenheimMicrocopy.HOHENHEIM.of("set_server_" + words);
        return PanelAction.<Row, Microcopy>placesToasting(operation, ActionPlacement.ROW, said -> said)
            .dynamicLabel(press)
            .confirmation(ConfirmationSpec.builder().title(named).confirmLabel(named)
                .body(HohenheimMicrocopy.SERVER_OVERVIEW.of(words + "_does")).build())
            .dynamicConfirmation(server -> ConfirmationSpec.builder().title(press.apply(server))
                .confirmLabel(press.apply(server)).body(does.apply(server)).build())
            .preset(server -> input.apply(!on.test(server)))
            .version(server -> on.test(server) ? 2 : 1)
            .hiddenWhen(server -> server instanceof HeldRow || none.test(guardedThrough(server)))
            .onRecordPageOnlyWhen((server, access) -> true)
            .inlineInRow(false).inlineOnRecord(false)
            .style(ActionStyle.OUTLINE)
            .build();
    }

    /** @return whether the guard of the server's machine is on, by the record that keeps its choice */
    private static boolean guarded(@NonNull Row server) {
        return MemoryGuard.SWITCH.chosenOf(guardedThrough(server)).on();
    }

    /** @return whether sshd's refusal of every password is on: not while it waits for who could still use one */
    private static boolean passwordsRefused(@NonNull Row server) {
        return SshPasswords.on(guardedThrough(server));
    }

    private static @NonNull Row guardedThrough(@NonNull Row server) {
        Row through = server instanceof HeldRow ? null : ServerMachines.shellRecord(ServerMachines.recordsOf(server));
        return through == null ? server : through;
    }

    /**
     * @return what an install was asked of
     * @throws Violations when it names none of the three, one package without its name, or a name beside another choice
     */
    private static SystemUpdates.@NonNull Choice choiceOf(@NonNull Install asked) {
        SystemUpdates.Choice choice = INSTALLS.get(asked.choice() == null ? "" : asked.choice());
        if (choice == null) {
            throw Violations.ofField(CHOICE.getInputName(), asked.choice(), words("choice_unknown"));
        }
        boolean named = asked.package_name() != null && !asked.package_name().isBlank();
        if (named != (choice == SystemUpdates.Choice.PACKAGE)) {
            throw Violations.ofField(PACKAGE.getInputName(), asked.package_name(),
                words(named ? "package_unasked" : "package_missing"));
        }
        return choice;
    }

    private static OperationSteps.@NonNull Step step(@NonNull String key) {
        return OperationSteps.step(key, words("step_" + key));
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.SYSTEM_UPDATES.of(key);
    }

    private static @NonNull String nameOf(@NonNull Row server) {
        return ServerMachines.nameOf(ServerMachines.recordsOf(server));
    }

    /** @return why nothing can be asked of the server's packages now, null when it can */
    private static @Nullable Microcopy free(@NonNull Row server) {
        Microcopy unread = unreadable(server);
        if (unread != null) {
            return unread;
        }
        return SystemUpdates.running(ServerMachines.keyOf(server)) == null ? null : words("already_running");
    }

    /** @return that no package manager here speaks for the server's system, as it last said; null when one does */
    private static @Nullable Microcopy unreadable(@NonNull Row server) {
        SystemSummary told = SystemSummary.of(server);
        return told == null || !told.foreign() ? null : words("no_packages").withArg("system", told.system());
    }

    private static @NonNull SystemState refreshed(@NonNull OperationCall<Row, ?> call, boolean lists) {
        try {
            return SystemUpdates.refresh(call.subject(), lists);
        } catch (SystemUpdates.NotAnswered silent) {
            throw Violations.ofForm(words("not_answered").withArg("server", nameOf(call.subject()))
                .withArg("reason", SystemWords.reason(String.valueOf(silent.getMessage()))));
        }
    }

    /** Starts it, follows it with its steps, and reads the server again after it. */
    private static @NonNull Microcopy run(@NonNull OperationCall<Row, ?> call, SystemUpdates.@NonNull Choice choice,
                                          @Nullable String name) {
        Row server = call.subject();
        OperationRun pressed = OperationRuns.ofInvocation(call.invocationId(), call.subjectAccess());
        Row run = SystemUpdates.start(server, SystemUpdates.Trigger.PERSON, choice, name,
            SpeedOperations.askedBy(call.access()), pressed == null ? null : pressed.id());
        List<String> heard = new ArrayList<>();
        List<String> steps = new ArrayList<>(choice == SystemUpdates.Choice.MEND
            || choice == SystemUpdates.Choice.DATABASE ? List.of("mend")
            : List.of("mend", "fetch", "install", "again"));
        SystemUpdates.follow(server, run, line -> {
            heard.add("0 " + line);
            SystemStory story = SystemStory.of(heard);
            while (!steps.isEmpty() && story.step() != null && steps.contains(story.step())
                    && !steps.getFirst().equals(story.step())) {
                call.reportStepDone(done(steps.removeFirst(), story));
            }
            if (line.startsWith("at ")) {
                call.reportProgressMessage(words("installing").withArg("at", story.at())
                    .withArg("total", story.total()).withArg("packages", String.join(", ", story.now())));
            }
        });
        SystemOutcome outcome = SystemOutcome.ofKey(run.get(SystemUpdateRunModel.OUTCOME));
        Microcopy ended = SystemWords.ended(outcome, run.get(SystemUpdateRunModel.REASON));
        if (outcome == SystemOutcome.RUNNING) {
            // It goes on by itself: its end is written on its row once the server answers, never claimed here.
            throw new DomainRefusal(ZenitRefusalReason.OUTCOME_UNKNOWN, "The install is no longer followed",
                words("goes_on").withArg("server", nameOf(server)));
        }
        SystemStory story = SystemStory.of(heard);
        while (!steps.isEmpty()) {
            String step = steps.removeFirst();
            if (outcome == SystemOutcome.OK || outcome == SystemOutcome.PART) {
                call.reportStepDone(done(step, story));
            } else {
                call.reportStepUndone(ended);
            }
        }
        call.reportStepDone(sentence(refreshed(call, false)));
        Microcopy said = words("ended").withArg("server", nameOf(server)).withArg("outcome", ended);
        if (outcome == SystemOutcome.UNKNOWN) {
            throw new DomainRefusal(ZenitRefusalReason.OUTCOME_UNKNOWN, "The install's end is not known", said);
        }
        if (outcome.trouble() && outcome != SystemOutcome.PART) {
            throw OperationRuns.failed(said);
        }
        call.reportOutcome(said);
        return said;
    }

    private static @NonNull Microcopy done(@NonNull String step, @NonNull SystemStory story) {
        return switch (step) {
            case "mend" -> story.mended().isEmpty() ? words("done_whole")
                : words("done_mended").withArg("count", story.mended().size());
            case "fetch" -> story.bytes() == null ? words("done_fetched_unsized").withArg("count", story.total())
                : words("done_fetched").withArg("count", story.total()).withArg("bytes", story.bytes());
            case "install" -> counted("done_installed", story.total() - story.failed().size(), "done_not_in",
                story.failed().size(), "done_installed");
            default -> counted("done_again", story.again().size(), "done_again_waits", story.waits().size(),
                "done_again_none");
        };
    }

    /** @return both counts in words, one of nothing left unsaid; {@code none} when there is neither */
    private static @NonNull Microcopy counted(@NonNull String first, int count, @NonNull String second, int others,
                                              @NonNull String none) {
        List<Microcopy> said = new ArrayList<>();
        if (count > 0) {
            said.add(words(first).withArg("count", count));
        }
        if (others > 0) {
            said.add(words(second).withArg("count", others));
        }
        return said.isEmpty() ? words(none).withArg("count", 0) : Microcopy.list(said, ListStyle.UNITS);
    }

    /** @return the one sentence of a server's state: what waits, or that nothing does, or that it is not known */
    public static @NonNull Microcopy sentence(@Nullable SystemState state) {
        if (state == null) {
            return words("not_read");
        }
        SystemState.Packages packages = state.packages();
        if (packages == null) {
            return words("no_packages").withArg("system", state.os() == null ? "" : state.os());
        }
        int security = packages.security().size();
        int others = packages.others().size();
        return words(security + others == 0 ? "up_to_date" : others == 0 ? "waiting_security"
            : security == 0 ? "waiting_others" : "waiting").withArg("system", state.os() == null ? "" : state.os())
            .withArg("count", security + others).withArg("security", security).withArg("others", others);
    }

    /** @return per server key, the lines its read says of its updates; nothing for anyone but an operator */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                      @NonNull AccessContext access) {
        List<Integer> ids = keys.stream().map(RawValues::parsedInt).filter(Objects::nonNull).toList();
        if (ids.isEmpty() || !access.hasPermission(HohenheimSources.ADMIN_ACCESS)) {
            return Map.of();
        }
        Set<String> machines = new LinkedHashSet<>();
        for (Row server : Models.get(HostModel.class).find().where(HostModel.ID.in(ids)).all()) {
            machines.add(ServerMachines.keyOf(server));
        }
        Map<String, Row> stored = SystemUpdates.storedOf(machines);
        Map<String, Row> newest = SystemUpdates.newestOf(machines);
        return ServerMachines.readLines(keys, (server, all, controllerId) -> {
            String machine = ServerMachines.keyOf(server);
            Row run = newest.get(machine);
            List<RecordReadLines.Line> lines = new ArrayList<>();
            for (String line : lines(SystemHeld.of(ServerMachines.recordsOf(server, all), stored.get(machine),
                    run == null ? List.of() : List.of(run)), access, false)) {
                int colon = line.indexOf(": ");
                lines.add(new RecordReadLines.Line(line.substring(0, colon), line.substring(colon + 2)));
            }
            return lines;
        });
    }

    private static @NonNull List<String> lines(SystemHeld.@NonNull View view, @NonNull AccessContext access,
                                               boolean every) {
        List<String> lines = new ArrayList<>();
        SystemState state = view.state();
        lines.add("updates: " + access.text(sentence(state)));
        boolean readable = state == null || state.packages() != null;
        if (readable) {
            lines.add("updates nightly: " + (view.nightly() ? access.text(words("read_nightly")
                .withArg("at", view.nightlyAt())) : access.text(words("read_nightly_off"))));
        }
        if (view.readAt() != null) {
            lines.add("updates read: " + access.text(words("read_at").withArg("at", view.readAt())));
        }
        if (view.trouble() != null) {
            lines.add("updates not read: " + access.text(SystemWords.reason(view.trouble())));
        }
        if (!view.failed().isEmpty()) {
            lines.add("failed since its start: " + String.join(", ", view.failed()));
        }
        if (view.stays() == null && view.readAt() != null) {
            lines.add("services that stay away once it restarts: not known");
        } else if (view.stays() != null && !view.stays().isEmpty()) {
            lines.add("services that stay away once it restarts: " + access.text(Objects.requireNonNull(
                MachineServices.sentence("", view.stays()))));
        }
        if (view.restarting() != null) {
            lines.add("updates restart: " + access.text(words("read_restarting").withArg("at", view.restarting())));
        } else if (view.rereading()) {
            lines.add("updates being read again: " + access.text(words("read_rereading")));
        } else if (state != null && state.restartNeeded()) {
            lines.add("updates restart: " + access.text(state.kernelWaits()
                ? words("read_kernel").withArg("newest", String.valueOf(state.newest()))
                    .withArg("kernel", String.valueOf(state.kernel()))
                : words("read_restart")));
        }
        SystemState.Packages packages = state == null ? null : state.packages();
        if (packages != null) {
            each(lines, "updates broken", packages.broken(), every);
            each(lines, "updates source not read", packages.sources(), every);
            for (List<SystemState.Update> kind : List.of(packages.security(), packages.others())) {
                each(lines, kind.stream().anyMatch(SystemState.Update::security) ? "updates security" : "updates other",
                    kind.stream().map(update -> update.name() + " " + update.now() + " > " + update.next()
                        + (update.held() ? " (held)" : "")).toList(), every);
            }
            each(lines, "updates configuration kept", packages.kept(), every);
            each(lines, "updates after a restart", packages.stale().stream().map(stale -> stale.unit() + " "
                + stale.program()).toList(), every);
            if (every && packages.copy() != null) {
                lines.add("updates database copy: " + access.text(words("read_copy").withArg("at", packages.copy().at())
                    .withArg("count", packages.copy().changed().size())));
            }
        }
        for (SystemHeld.Run run : view.runs()) {
            lines.add("updates run: " + access.text(words("read_run").withArg("at",
                    Objects.requireNonNull(run.startedAt())).withArg("choice", words("choice_" + run.choice()))
                .withArg("outcome", SystemWords.ended(run.outcome(), run.reason()))));
            List<SystemRehearsal.Left> left = new ArrayList<>(run.story().failed());
            left.addAll(run.story().left());
            each(lines, "updates run left out", left.stream().map(each -> access.text(SystemWords.left(each))).toList(),
                every);
        }
        return lines;
    }

    /** One line naming the values, or one line per value where every one is asked for. */
    private static void each(@NonNull List<String> lines, @NonNull String name, @NonNull List<String> values,
                             boolean every) {
        if (every) {
            values.forEach(value -> lines.add(name + ": " + value.strip()));
        } else if (!values.isEmpty()) {
            lines.add(name + ": " + values.size() + ": " + String.join(", ", values.subList(0,
                Math.min(NAMED, values.size())).stream().map(String::strip).toList())
                + (values.size() > NAMED ? ", ..." : ""));
        }
    }

    private static @NonNull String read(@NonNull OperationCall<Row, Read> call) {
        Read asked = Objects.requireNonNull(call.input());
        AccessContext access = Objects.requireNonNull(call.access());
        String part = asked.part() == null || asked.part().isBlank() ? UPDATES : asked.part();
        if (part.equals(UPDATES)) {
            return String.join("\n", lines(SystemHeld.of(call.subject()), access, true));
        }
        try {
            if (part.equals(INSTALLED)) {
                return String.join("\n", SystemUpdates.installed(call.subject()).stream().map(each -> each.name() + " "
                    + each.version() + " " + each.architecture() + ": " + each.what()).toList());
            }
            SystemRehearsal rehearsal = SystemUpdates.rehearse(call.subject(), SystemUpdates.Choice.ofKey(part),
                asked.package_name());
            List<String> lines = new ArrayList<>();
            int count = rehearsal.takes().size();
            lines.add(access.text(rehearsal.fetch() == null ? words("rehearsed_unsized").withArg("count", count)
                : words("rehearsed").withArg("count", count).withArg("bytes", rehearsal.fetch())));
            if (!rehearsal.appsAway().isEmpty()) {
                lines.add(access.text(words("rehearsed_apps").withArg("packages",
                    String.join(", ", rehearsal.appsAway()))));
            }
            if (rehearsal.restartAfter()) {
                lines.add(access.text(words("rehearsed_restart")));
            }
            rehearsal.rooms().forEach(room -> lines.add(access.text(SystemWords.room(room))));
            rehearsal.left().forEach(left -> lines.add("left out: " + access.text(SystemWords.left(left))));
            rehearsal.again().forEach(unit -> lines.add("starts again: " + unit));
            rehearsal.waits().forEach(stale -> lines.add("after a restart: " + stale.unit() + " " + stale.program()));
            rehearsal.takes().forEach(taken -> lines.add("installs: " + taken.name() + " "
                + (taken.now() == null ? "" : taken.now() + " > ") + taken.next()));
            return String.join("\n", lines);
        } catch (SystemUpdates.NotAnswered silent) {
            throw Violations.ofForm(words("not_answered").withArg("server", nameOf(call.subject()))
                .withArg("reason", SystemWords.reason(String.valueOf(silent.getMessage()))));
        }
    }
}
