package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimVerbs;
import be.elevenways.hohenheim.KeptFromAssistants;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.site.SiteOperations;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.CmsMicrocopy;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationForms;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.OperationSteps;
import be.elevenways.zenit.common.operation.OperationVerb;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.ListField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.lease.LeaseKeys;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.widget.common.arrange.WidgetArrangeView;
import java.util.List;
import java.util.Objects;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The instance operations every surface places: start, stop, restart, backup, snapshot, a console command and the
 * in-place app update of one instance; and the two sessions its tabs open, a shell and a framebuffer.
 *
 * AIDEV-NOTE: no applies and no availability. A stopped instance's stop is idempotent
 * and answers success, and a database that is not ready is the start handler's retriable refusal, so the API and a
 * schedule step answer as they did before. What the admin hides or deadens is the admin placement's presentation.
 *
 * AIDEV-NOTE: every capability gate refuses with {@link HohenheimRefusalReason#INSTANCE_NOT_PERMITTED}, the instance
 * tier's uniform refusal, never core's forbidden: no surface may become a capability oracle. An operator verb's gate
 * is {@link HohenheimSources#OPERATOR}, whose admission refuses everyone else forbidden before the subject loads, as
 * its authorizer did, so a tool list or a button never offers it to a tenant.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public final class InstanceOperations {
    public static final LeaseKeys KEYS = LeaseKeys.declare(HohenheimIds.id("instance"), "hohenheim_instance_");
    private static final OperationCommand COMMAND_FACET = OperationCommand.perSubject(KEYS)
        .execution(CommandExecution.OUTSIDE_TRANSACTION);
    /**
     * A backup's command: one per verb and app, never the app's own claim.
     *
     * AIDEV-NOTE: the app's claim (InstanceOperationLock, the family of {@link #COMMAND_FACET}) is taken by the backup
     * itself for its capture alone and let go before its copies are sent (design BG0 2c): a first backup to a Borg
     * repository sends for hours and must not hold a deploy back. Under the app's own facet the command's lease WAS
     * that claim, held until the handler returned.
     */
    private static final OperationCommand BACKUP_COMMAND = OperationCommand.perVerbAndSubject()
        .execution(CommandExecution.OUTSIDE_TRANSACTION);
    /**
     * Start and stop replay a completed answer; an interrupted one may run again, since powering an instance to the
     * state it is already in changes nothing at the provider.
     *
     * AIDEV-NOTE: keyed per verb and instance, never on the instance lease: a start asked while a restart holds the
     * instance must reach the service's in-progress refusal at once, not wait for that lease and time out.
     */
    private static final OperationCommand POWER_FACET = OperationCommand.perVerbAndSubject()
        .execution(CommandExecution.OUTSIDE_TRANSACTION_RETRY_SAFE);

    /** The subject of every instance operation: one instance record. */
    public static final SubjectType<Row> INSTANCE = SubjectType.record(InstanceModel.REF);

    public static final Operation<Row, Void, PowerResult> START = Operation.declare(HohenheimIds.id("start_instance"))
        .happened(OperationSentences.of("start_instance"))
        .label(HohenheimMicrocopy.POWER_OPERATION.of("start").withFallback("Start"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("start_instance_description"))
        .icon(Icon.of("play"))
        .one(INSTANCE)
        .verb(HohenheimVerbs.START)
        .gate(gate(HohenheimCapabilities.POWER))
        .result(PowerResult.class)
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.IDEMPOTENT, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        .command(POWER_FACET)
        .register();

    /**
     * Deploy an instance from the panel (its Deploy row action and its Deploys tab) or an assistant's tool, which
     * answers the run's code; POWER on the record.
     *
     * AIDEV-NOTE: a background run beside {@link #START}, not START itself: a deploy is health-gated and outlives any
     * request, while START answers the API and a schedule step with the instance's status in the call
     * ({@link PowerResult}), and an operation runs in the background on every surface or on none. Both reach the one
     * funnel (InstanceService.deploy) with the trigger their surface declares, so a panel deploy records MANUAL. It
     * spends the deploy lane's hh_deploy budget, the one the rollback and the PaaS routes spend.
     *
     * AIDEV-NOTE: the instance-keyed command like {@link #ROLLBACK}, never START's retry-safe per-verb key: a deploy
     * that ran again would build and roll out again, which is not "the state it is already in", and its claim of the
     * instance (InstanceOperationLock) borrows this command's lease on the same key.
     */
    public static final Operation<Row, Void, Void> DEPLOY = Operation.declare(HohenheimIds.id("deploy_instance"))
        .happened(OperationSentences.of("deploy_instance"))
        .label(HohenheimMicrocopy.INSTANCE.of("deploy").withFallback("Deploy"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("deploy_instance_description"))
        .icon(Icon.of("play"))
        .one(INSTANCE)
        .verb(HohenheimVerbs.DEPLOY)
        .gate(gate(HohenheimCapabilities.POWER))
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        .command(COMMAND_FACET)
        .rateLimit(HohenheimEndpoints.DEPLOY_LIMIT)
        .background(OperationSteps.of(
            OperationSteps.step("deploy", HohenheimMicrocopy.DEPLOYMENTS.of("deploy_step"))))
        .register();

    public static final Operation<Row, Void, PowerResult> STOP = Operation.declare(HohenheimIds.id("stop_instance"))
        .happened(OperationSentences.of("stop_instance"))
        .label(HohenheimMicrocopy.POWER_OPERATION.of("stop").withFallback("Stop"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("stop_instance_description"))
        .icon(Icon.of("stop"))
        .one(INSTANCE)
        .verb(HohenheimVerbs.STOP)
        .gate(gate(HohenheimCapabilities.POWER))
        .result(PowerResult.class)
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.IDEMPOTENT, OperationFact.DESTRUCTIVE,
            OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        .command(POWER_FACET)
        .register();

    /**
     * {@link #STOP} as a background run: the panel's Stop, followed on the app's page until it is over.
     *
     * AIDEV-NOTE: a twin for the reason {@link #RESTART_NOW} is one: a stop alone lasts as long as the app's grace,
     * which unset is the 30 s after which the panel's own address ends an exchange on which nothing moved. Both run
     * the one funnel, InstanceService.stop.
     */
    public static final Operation<Row, Void, Void> STOP_NOW = asRun(STOP,
        OperationSteps.step("stop", HohenheimMicrocopy.INSTANCE.of("stop_step")));

    public static final Operation<Row, Void, PowerResult> RESTART =
        Operation.declare(HohenheimIds.id("restart_instance"))
            .happened(OperationSentences.of("restart_instance"))
            .label(HohenheimMicrocopy.POWER_OPERATION.of("restart").withFallback("Restart"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("restart_instance_description"))
            .icon(Icon.of("rotate-right"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.RESTART)
            .gate(gate(HohenheimCapabilities.POWER))
            .result(PowerResult.class)
            .command(COMMAND_FACET)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /**
     * {@link #RESTART} as a background run: the panel's Restart, followed on the app's page until it is over.
     *
     * AIDEV-NOTE: a twin of RESTART, not RESTART made background, for the reason {@link #BACK_UP_NOW} is one: RESTART
     * is a schedule step and answers the API with the app's status in the call. A restart lasts as long as the app's
     * stop grace (30 s unless set, up to WorkloadStop.MOST_GRACE_SECONDS) and its start, and for an app made of
     * releases a whole deploy; the panel's own address ends an exchange on which nothing moved for 30 s
     * (UpstreamSettings.DEFAULT_REQUEST_TIMEOUT_SECONDS), here and on a linked server alike, so the page said "We could
     * not confirm the result" of a restart that worked (2026-12-23). Both run the one funnel, InstanceService.restart.
     */
    public static final Operation<Row, Void, Void> RESTART_NOW = asRun(RESTART,
        OperationSteps.step("restart", HohenheimMicrocopy.INSTANCE.of("restart_step")));

    public static final Operation<Row, Void, Integer> BACKUP = Operation.declare(HohenheimIds.id("backup_instance"))
        .happened(OperationSentences.of("backup_instance"))
        .label(HohenheimMicrocopy.SCHEDULE_ACTION.of("backup").withFallback("Backup"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("backup_instance_description"))
        .icon(Icon.of("box-archive"))
        .one(INSTANCE)
        .verb(HohenheimVerbs.BACK_UP)
        .gate(gate(HohenheimCapabilities.BACKUPS))
        .result(Integer.class)
        .command(BACKUP_COMMAND)
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        .notForAssistants("back_up runs its background twin back_up_instance_now, which answers its run at once;"
            + " this one stays the schedule step, whose outcome is its handler's answer")
        .register();

    /**
     * {@link #BACKUP} as a background run, for a caller that cannot hold its call for a whole backup: the run's code
     * answers at once and its read says when it is done (R11 P3: back_up held a tool call for four minutes and
     * answered no run). Answers the backup's id, as BACKUP does.
     *
     * AIDEV-NOTE: a twin of BACKUP, not BACKUP made background, for the reason {@code DatabaseParts.BACK_UP_NOW} is
     * one: BACKUP is a schedule step, and a step's outcome is its handler's answer, which a queued run has none of
     * (SchedulePlacements refuses a background operation). Both run the one funnel, InstanceBackups.backupNow.
     */
    public static final Operation<Row, Void, Integer> BACK_UP_NOW =
        Operation.declare(HohenheimIds.id("back_up_instance_now"))
            .happened(OperationSentences.of("backup_instance"))
            .label(HohenheimMicrocopy.INSTANCE.of("back_up_app_now"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("backup_instance_description"))
            .icon(Icon.of("box-archive"))
            .one(INSTANCE)
            .gate(gate(HohenheimCapabilities.BACKUPS))
            .result(Integer.class)
            .command(BACKUP_COMMAND)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .background(OperationSteps.of(
                OperationSteps.step("snapshot", HohenheimMicrocopy.INSTANCE.of("back_up_step_snapshot")),
                OperationSteps.step("send", HohenheimMicrocopy.INSTANCE.of("back_up_step_send")),
                OperationSteps.step("find", HohenheimMicrocopy.INSTANCE.of("back_up_step_find")),
                OperationSteps.step("keep", HohenheimMicrocopy.INSTANCE.of("back_up_step_keep")))
                // Offered while Borg sends (BorgBackups follows its helper): a TERM ends it in under a second.
                .stoppable(HohenheimMicrocopy.INSTANCE.of("back_up_stop")))
            .register();

    /**
     * Registers the app's push webhook at the git provider its source is bound to; true when it was created rather
     * than brought up to date. Gated on CONFIG, as it stores the webhook secret when the app has none and changes what
     * the forge sends where, and an operator verb besides ({@link HohenheimSources#OPERATOR}).
     */
    public static final Operation<Row, Void, Boolean> CONNECT_WEBHOOK =
        Operation.declare(HohenheimIds.id("connect_push_webhook"))
            .happened(OperationSentences.of("connect_push_webhook"))
            .label(HohenheimMicrocopy.DEPLOYMENTS.of("connect_webhook"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("connect_push_webhook_description"))
            .icon(Icon.of("plug"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.CONNECT_WEBHOOK)
            .gate(gate(HohenheimCapabilities.CONFIG).and(HohenheimSources.OPERATOR))
            .result(Boolean.class)
            .command(COMMAND_FACET)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.IDEMPOTENT, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /** The snapshot's optional note. */
    public static final StringField NOTE = StringField.builder("note")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("snapshot_note"))
        .help(HohenheimMicrocopy.HELP.of("snapshot_note"))
        .build();

    /** Takes a snapshot; the same request id again answers the first snapshot instead of taking a second. */
    public static final Operation<Row, SnapshotInput, Integer> SNAPSHOT =
        Operation.declare(HohenheimIds.id("snapshot_instance"))
            .happened(OperationSentences.of("snapshot_instance"))
            .label(HohenheimMicrocopy.SCHEDULE_ACTION.of("snapshot").withFallback("Snapshot"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("snapshot_instance_description"))
            .icon(Icon.of("camera"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.SNAPSHOT)
            .gate(gate(HohenheimCapabilities.SNAPSHOTS))
            .input(OperationInput.of(FormSpec.builder().add(NOTE).build(), SnapshotInput.class,
                values -> new SnapshotInput(values.get(NOTE))))
            .result(Integer.class)
            .command(COMMAND_FACET)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.IDEMPOTENT, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /** The snapshot's input. */
    public record SnapshotInput(@Nullable String note) {
    }

    /** The console line to send. */
    public static final StringField COMMAND = StringField.builder("command")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("console_line"))
        .help(HohenheimMicrocopy.HELP.of("console_line"))
        .required()
        .build();

    /**
     * One line to the workload's primary process; a line equal to the template's stop command still counts as an
     * observed stop (InstanceConsoles' funnel).
     */
    public static final Operation<Row, ConsoleCommandInput, LineSent> CONSOLE_COMMAND =
        Operation.declare(HohenheimIds.id("console_command_instance"))
            .happened(OperationSentences.of("console_command_instance"))
            .label(HohenheimMicrocopy.SCHEDULE_ACTION.of("console_command").withFallback("Console command"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("console_command_instance_description"))
            .icon(Icon.of("terminal"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.CONSOLE_COMMAND)
            .gate(gate(HohenheimCapabilities.CONSOLE))
            .input(OperationInput.of(FormSpec.builder().add(COMMAND).build(), ConsoleCommandInput.class,
                values -> new ConsoleCommandInput(values.get(COMMAND))))
            .result(LineSent.class)
            .command(COMMAND_FACET)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /** The console command's input. */
    public record ConsoleCommandInput(@Nullable String command) {
    }

    /**
     * What sending one console line did: typed into the console, or asked of the server by its game package's way of
     * asking that answers each line (RCON), with what the server replied.
     *
     * @param askedBy the protocol that asked it ({@code GameAsk}), null when it was typed into the console
     * @param reply   the server's reply as it said it, someone else's text; for a line typed into the console what the
     *                console printed in the moment after it (a console's output has no end a reply could be read to);
     *                null when none was read
     */
    @HawkeyeClass
    public record LineSent(@Nullable Identifier askedBy, @Nullable String reply) {

        /** @return the schedule step's recorded outcome: the server's reply, else that the line was sent */
        @Override
        public @NonNull String toString() {
            return this.reply != null ? this.reply : "sent";
        }
    }

    /** The game action to send, by its name in the app's game package. */
    public static final StringField GAME_ACTION_NAME = StringField.builder("action")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("game_action"))
        .help(HohenheimMicrocopy.HELP.of("game_action"))
        .required()
        .build();

    /** The player a game action names, for an action that asks one. */
    public static final StringField GAME_ACTION_PLAYER = StringField.builder("player")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("game_action_player"))
        .help(HohenheimMicrocopy.HELP.of("game_action_player"))
        .build();

    /** The free text a game action carries, for an action that asks one. */
    public static final StringField GAME_ACTION_TEXT = StringField.builder("text")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("game_action_text"))
        .help(HohenheimMicrocopy.HELP.of("game_action_text"))
        .build();

    /**
     * One action of the app's game package: its line filled from the inputs and sent through the console command's
     * own writer, so its activity line and redaction are the console's.
     */
    public static final Operation<Row, GameActionInput, LineSent> GAME_ACTION =
        Operation.declare(HohenheimIds.id("game_action_instance"))
            // Its activity line is the console command's own: what it did is send that line to the console.
            .happened(OperationSentences.of("console_command_instance"))
            .label(HohenheimMicrocopy.SCHEDULE_ACTION.of("game_action").withFallback("Game action"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("game_action_instance_description"))
            .icon(Icon.of("gamepad"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.GAME_ACTION)
            .gate(gate(HohenheimCapabilities.CONSOLE))
            .input(OperationInput.of(FormSpec.builder().add(GAME_ACTION_NAME).add(GAME_ACTION_PLAYER)
                    .add(GAME_ACTION_TEXT).build(), GameActionInput.class,
                values -> new GameActionInput(values.get(GAME_ACTION_NAME), values.get(GAME_ACTION_PLAYER),
                    values.get(GAME_ACTION_TEXT))))
            .result(LineSent.class)
            .command(COMMAND_FACET)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /**
     * A game action's input: its name and the values its package asks, by the input kind each fills.
     *
     * @param action the action's name in the package
     * @param player the player, null when the action asks none
     * @param text   the text, null when the action asks none
     */
    public record GameActionInput(@Nullable String action, @Nullable String player, @Nullable String text) {
    }

    /** The Play tab's cards in the order a manager left them, by title (posted once per card). */
    public static final ListField<String> ARRANGE_ORDER = ListField.builder(StringField.builder().name("card").build())
        .name(WidgetArrangeView.ORDER)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("arrange_card_order"))
        .build();

    /** The Play tab's cards a manager hid, by title. */
    public static final ListField<String> ARRANGE_HIDDEN = ListField.builder(StringField.builder().name("card").build())
        .name(WidgetArrangeView.HIDDEN)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("arrange_cards_hidden"))
        .build();

    /** Back to the package's own layout. */
    public static final BooleanField ARRANGE_RESET = BooleanField.builder(WidgetArrangeView.RESET)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("arrange_cards_reset"))
        .build();

    /**
     * The order of the cards the app's package draws on its Play tab, and which are hidden, for this one app: the one
     * writer of {@link InstanceModel#CARD_LAYOUT}, offered to whoever manages the app.
     */
    public static final Operation<Row, ArrangeInput, Void> ARRANGE_CARDS =
        Operation.declare(HohenheimIds.id("arrange_cards_instance"))
            .happened(OperationSentences.of("arrange_cards_instance"))
            .label(HohenheimMicrocopy.HOHENHEIM.of("arrange_cards").withFallback("Arrange this page"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("arrange_cards_instance_description"))
            .icon(Icon.of("grip-vertical"))
            .one(INSTANCE)
            .verb(OperationVerb.EDIT)
            .notForAssistants(KeptFromAssistants.SCREEN_ARRANGEMENT)
            .gate(gate(HohenheimCapabilities.MANAGE))
            .input(OperationInput.of(FormSpec.builder().add(ARRANGE_ORDER).add(ARRANGE_HIDDEN).add(ARRANGE_RESET)
                    .build(), ArrangeInput.class,
                values -> new ArrangeInput(values.get(ARRANGE_ORDER), values.get(ARRANGE_HIDDEN),
                    Boolean.TRUE.equals(values.get(ARRANGE_RESET)))))
            .command(COMMAND_FACET)
            // A linked server's app is arranged where it lives, as its console line is sent there.
            .facts(OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /**
     * How the cards were arranged.
     *
     * @param order  every card in the order left, by title; null for none posted
     * @param hidden the cards hidden, by title; null for none
     * @param reset  whether the package's own layout is asked back, the rest ignored
     */
    public record ArrangeInput(@Nullable List<String> order, @Nullable List<String> hidden, boolean reset) {
    }

    /** The program the exec tab runs. */
    public static final StringField EXEC_COMMAND = StringField.builder("command")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("exec_command"))
        .help(HohenheimMicrocopy.HELP.of("exec_command"))
        .required()
        .build();

    /**
     * Run ONE arbitrary program inside the workload and read its exit code and output: what the exec tab offers.
     *
     * AIDEV-NOTE: not the console command under another name: the console reaches the workload's own primary process,
     * this starts a new program, and the two answer to different capabilities. InstanceExec asks EXEC once more on its
     * funnel, the lane a future API reaches too.
     */
    public static final Operation<Row, ExecInput, ExecRun> EXEC =
        Operation.declare(HohenheimIds.id("exec_instance"))
            .happened(OperationSentences.of("exec_instance"))
            .label(HohenheimMicrocopy.INSTANCE_EXEC.of("run").withFallback("Run"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("exec_instance_description"))
            .icon(Icon.of("code"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.EXEC)
            .gate(gate(HohenheimCapabilities.EXEC))
            .input(OperationInput.of(FormSpec.builder().add(EXEC_COMMAND).build(), ExecInput.class,
                values -> new ExecInput(values.get(EXEC_COMMAND))))
            .result(ExecRun.class)
            .command(COMMAND_FACET)
            .facts(OperationFact.REACHES_OUTSIDE)
            .register();

    /**
     * {@link #EXEC} as a background run whose code answers at once, for a command that outlasts any call.
     *
     * AIDEV-NOTE: built for a database import of hours: the run's read shows the command's last line while it runs and
     * how it ended with the end of its output, and a stop ends the command (TERM, then KILL after the app's grace),
     * saying it stopped only once that is established. Its run keeps the command's id, so a restart of Hohenheim
     * during it follows the command again (InstanceExec.followAgain); its run's words are its answer, so it has no
     * result of its own (a stopped command has no exit code to show).
     *
     * AIDEV-NOTE: a twin of EXEC, not EXEC made background, for the reason {@link #BACK_UP_NOW} is one: EXEC is a
     * schedule step, whose outcome is its handler's answer. Its command is keyed per verb and app, never on the app's
     * own key; both run the one funnel, InstanceExec.
     */
    public static final Operation<Row, ExecInput, Void> EXEC_IN_BACKGROUND =
        Operation.declare(HohenheimIds.id("exec_instance_in_background"))
            .happened(OperationSentences.of("exec_instance"))
            .label(HohenheimMicrocopy.INSTANCE_EXEC.of("run_in_background"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("exec_instance_in_background_description"))
            .icon(Icon.of("code"))
            .one(INSTANCE)
            .gate(gate(HohenheimCapabilities.EXEC))
            .input(OperationInput.of(FormSpec.builder().add(EXEC_COMMAND).build(), ExecInput.class,
                values -> new ExecInput(values.get(EXEC_COMMAND))))
            .command(OperationCommand.perVerbAndSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
            .facts(OperationFact.REACHES_OUTSIDE)
            .background(OperationSteps.of(
                OperationSteps.step("run", HohenheimMicrocopy.INSTANCE_EXEC.of("run_in_background_step"))))
            .register();

    /**
     * Roll a release-managed instance back to its retained release, from the panel or an assistant's tool; POWER on
     * the record.
     *
     * AIDEV-NOTE: a background run, as the gated swap outlives any request (a candidate boots and is probed before
     * the switch): the caller lands on the run's page and the Deploys tab shows the release it starts with its live
     * log. It spends the deploy lane's own hh_deploy budget, the one the panel deploy and the PaaS routes spend.
     */
    public static final Operation<Row, Void, Void> ROLLBACK =
        Operation.declare(HohenheimIds.id("rollback_instance"))
            .happened(OperationSentences.of("rollback_instance"))
            .label(HohenheimMicrocopy.INSTANCE.of("rollback").withFallback("Roll back"))
            .description(HohenheimMicrocopy.INSTANCE.of("rollback_hint"))
            .icon(Icon.of("clock-rotate-left"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.ROLL_BACK)
            .gate(gate(HohenheimCapabilities.POWER))
            .command(COMMAND_FACET)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .rateLimit(HohenheimEndpoints.DEPLOY_LIMIT)
            .background(OperationSteps.of(
                OperationSteps.step("switch", HohenheimMicrocopy.DEPLOYMENTS.of("rollback_step"))))
            .register();

    /**
     * Drop the release a release-managed instance keeps for roll back: its container, its network and its memory
     * booking go with its record, and a roll back is refused until the next deploy keeps one; POWER on the record.
     *
     * AIDEV-NOTE: the way to free what a kept release holds without a person at the daemon (Robbedoes, 2026-11-25: a
     * kept release removed by hand stayed listed as kept). The hourly Docker reconcile drops one whose container is
     * gone through the same engine call (ReleaseEngine.dropKept).
     */
    public static final Operation<Row, Void, Void> DROP_KEPT_RELEASE =
        Operation.declare(HohenheimIds.id("drop_kept_release"))
            .happened(OperationSentences.of("drop_kept_release"))
            .label(HohenheimMicrocopy.INSTANCE.of("drop_kept_release").withFallback("Drop kept release"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("drop_kept_release_description"))
            .icon(Icon.of("trash-can"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.DROP_KEPT_RELEASE)
            .gate(gate(HohenheimCapabilities.POWER))
            .command(COMMAND_FACET)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.DESTRUCTIVE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /**
     * Run (or resume, or retry) the template's install step; OPERATOR-ONLY through its gate, applicable while the
     * install is neither absent nor done.
     */
    public static final Operation<Row, Void, Void> INSTALL =
        Operation.declare(HohenheimIds.id("install_instance"))
            .happened(OperationSentences.of("install_instance"))
            .label(HohenheimMicrocopy.INSTANCE.of("install").withFallback("Install"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("install_instance_description"))
            .icon(Icon.of("wand-magic-sparkles"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.INSTALL)
            .gate(HohenheimSources.OPERATOR)
            .command(COMMAND_FACET)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /**
     * Reinstall per the template's EXPLICIT data policy; OPERATOR-ONLY, applicable once installed or failed. The policy
     * is enforced in InstanceInstalls; the placement's dialog is the accident guard.
     */
    public static final Operation<Row, Void, Void> REINSTALL =
        Operation.declare(HohenheimIds.id("reinstall_instance"))
            .happened(OperationSentences.of("reinstall_instance"))
            .label(HohenheimMicrocopy.INSTANCE.of("reinstall").withFallback("Reinstall"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("reinstall_instance_description"))
            .icon(Icon.of("rotate"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.REINSTALL)
            .gate(HohenheimSources.OPERATOR)
            .command(COMMAND_FACET)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /**
     * Publish this STOPPED instance's state as a prepared (unapproved) template; OPERATOR-ONLY, because capture mints
     * catalog authority. The result is the minted template.
     */
    public static final Operation<Row, Void, Integer> CAPTURE_TEMPLATE =
        Operation.declare(HohenheimIds.id("capture_template"))
            .happened(OperationSentences.of("capture_template"))
            .label(HohenheimMicrocopy.INSTANCE.of("capture_template").withFallback("Capture as template"))
            .description(HohenheimMicrocopy.INSTANCE.of("capture_template_hint"))
            .icon(Icon.of("box-archive"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.CAPTURE_TEMPLATE)
            .gate(HohenheimSources.OPERATOR)
            .result(Integer.class)
            .command(COMMAND_FACET)
            .facts(OperationFact.REACHES_OUTSIDE)
            .register();

    /**
     * The one irreversible verb: destroy the workload AND the volumes it owns; OPERATOR-ONLY. A separate verb beside
     * delete, which keeps the data by design.
     *
     * AIDEV-NOTE: it answers the count of apps it took, as DELETE does: an assistant's answer confirms a write by the
     * count its result states beside the record's move to the trash it reads, so with no count "moved to the trash" was
     * never established and the answer said "could not be confirmed" (R2 defect 5, 2026-12-15).
     */
    public static final Operation<Row, Void, Integer> DESTROY_WITH_DATA =
        Operation.declare(HohenheimIds.id("destroy_instance_data"))
            .happened(OperationSentences.of("destroy_instance_data"))
            .label(HohenheimMicrocopy.INSTANCE.of("delete_with_data").withFallback("Delete with data"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("destroy_instance_data_description"))
            .icon(Icon.of("trash-can"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.DELETE_WITH_DATA)
            .gate(HohenheimSources.OPERATOR)
            .result(Integer.class)
            .command(COMMAND_FACET)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.DESTRUCTIVE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /**
     * Moves a container app's Docker named volumes onto Hohenheim folders: the app stops, each volume's files land in
     * its folder with their owners and modes, are checked, and the named volume goes; OPERATOR-ONLY, applicable while
     * the app still keeps named volumes (until then its deploy is refused naming this).
     */
    public static final Operation<Row, Void, VolumesMoved> MOVE_VOLUMES =
        Operation.declare(HohenheimIds.id("move_instance_volumes"))
            .happened(OperationSentences.of("move_instance_volumes"))
            .label(HohenheimMicrocopy.INSTANCE.of("move_volumes").withFallback("Move volumes to Hohenheim folders"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("move_instance_volumes_description"))
            .icon(Icon.of("folder-tree"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.MOVE_VOLUMES)
            .gate(HohenheimSources.OPERATOR)
            .result(VolumesMoved.class)
            .command(COMMAND_FACET)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /**
     * Removes the old anonymous volumes a remake of the app's container kept rather than remove unread (a path a
     * named volume or folder covers now, or one its image no longer declares), which its health names; OPERATOR-ONLY,
     * as delete with data is, applicable while it keeps any.
     */
    public static final Operation<Row, Void, Integer> DROP_OLD_VOLUMES =
        Operation.declare(HohenheimIds.id("drop_old_volumes"))
            .happened(OperationSentences.of("drop_old_volumes"))
            .label(HohenheimMicrocopy.INSTANCE.of("drop_old_volumes").withFallback("Remove old volumes"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("drop_old_volumes_description"))
            .icon(Icon.of("trash-can"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.DROP_OLD_VOLUMES)
            .result(Integer.class)
            .gate(HohenheimSources.OPERATOR)
            .command(COMMAND_FACET)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.DESTRUCTIVE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /**
     * What a volume move carried.
     *
     * @param volumes the volumes now on Hohenheim folders, by name
     * @param entries the files, folders and links checked in them
     * @param bytes   the bytes their files hold
     */
    @HawkeyeClass
    public record VolumesMoved(@NonNull List<String> volumes, long entries, long bytes) {

        /** @return the schedule step's recorded outcome: what moved */
        @Override
        public @NonNull String toString() {
            return String.join(", ", this.volumes) + " moved (" + this.entries + " entries, " + this.bytes
                + " bytes)";
        }
    }

    /**
     * The verified destroy, the instance entry's delete: container removed (or observed absent) and port claims
     * released before the record is soft-deleted; volumes survive by design, the reconciler surfaces them as orphans.
     *
     * AIDEV-NOTE: offered DEAD, never hidden, to a viewer without {@code destroy} on the record: its availability is
     * the teardown funnel's own refusal, so the button and the POST answer with one decision and one text.
     */
    public static final Operation<Row, Void, Integer> DELETE = Operation.declare(HohenheimIds.id("delete_instance"))
        .happened(OperationSentences.of("delete_instance"))
        .label(CmsMicrocopy.of("delete"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("delete_instance_description"))
        .icon(Icon.TRASH)
        .one(INSTANCE)
        .verb(OperationVerb.DELETE)
        .gate(OperationGate.open())
        .result(Integer.class)
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.DESTRUCTIVE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        .command(COMMAND_FACET)
        .register();

    /** The host a migration moves the workload to, named by its code (SR1) or, from the migrate tab, its id. */
    public static final FormEntry TARGET_HOST = OperationForms.recordId("host",
        HohenheimMicrocopy.INSTANCE_MIGRATE.of("migrate_host_help"), HostModel.MODEL_ID, true);

    /**
     * The shared database server on the destination that takes the app's shared databases of its kind, by its code;
     * needed only where the destination holds several of that kind.
     */
    public static final FormEntry DATABASE_SERVER = OperationForms.recordId("database_server",
        HohenheimMicrocopy.INSTANCE_MIGRATE.of("migrate_database_server_help"), DatabaseEngineModel.MODEL_ID, false);

    /**
     * The cold move of one instance to another host: what the migrate tab places, once per destination row, and a
     * linked server's app page places with its own hosts to choose from.
     *
     * AIDEV-NOTE: OPERATOR-ONLY, twice over: its gate refuses anyone else, and InstanceMigrations
     * refuses every tenant-originated call by name. Placement is an operator authority, the same decision
     * InstancePlacement records for creates. The result is the destination, so the toast can name it.
     * AIDEV-NOTE: it runs where its app lives: asked here of a linked server's app, the host travels as posted, drawn
     * from the hosts this server keeps of that server (core HeldChoices), and that server judges the move.
     */
    public static final Operation<Row, MigrateInput, Integer> MIGRATE =
        Operation.declare(HohenheimIds.id("migrate_instance"))
            .happened(OperationSentences.of("migrate_instance"))
            .label(HohenheimMicrocopy.INSTANCE_MIGRATE.of("migrate").withFallback("Migrate"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("migrate_instance_description"))
            .icon(Icon.of("truck-fast"))
            .one(INSTANCE)
            .gate(HohenheimSources.OPERATOR)
            .input(OperationInput.of(FormSpec.builder().add(TARGET_HOST).add(DATABASE_SERVER).build(),
                MigrateInput.class, values -> new MigrateInput(RawValues.positiveInt(values.get(TARGET_HOST.name())),
                    RawValues.positiveInt(values.get(DATABASE_SERVER.name())))))
            .result(Integer.class)
            .command(COMMAND_FACET)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /** The migration's input: the destination host and, where it holds several, its shared database server. */
    public record MigrateInput(@Nullable Integer host, @Nullable Integer database_server) {
    }

    /** The Hohenheim a move between servers lands on: its name, or its identity as the Move tab posts it. */
    public static final StringField TARGET_SERVER = StringField.builder("hohenheim")
        .label(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_field"))
        .help(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_field_help"))
        .required()
        .build();

    /**
     * The shared database server on the other Hohenheim that takes the app's shared databases of its kind, by its name
     * or code there: the argument {@link #DATABASE_SERVER} is, as text, since only that server can read its codes.
     */
    public static final StringField MOVE_DATABASE_SERVER = StringField.builder(DATABASE_SERVER.name())
        .help(HohenheimMicrocopy.INSTANCE_MIGRATE.of("migrate_database_server_help"))
        .build();

    /**
     * Moves an app to another server of the cluster, its code kept: checked on both servers, stopped, its data sent
     * straight to the other server, landed and started there with its sites, then taken out of service here.
     *
     * AIDEV-NOTE: OPERATOR-ONLY by its gate, the permission the move to another host asks (no new permission word).
     * It runs where its app lives: asked on the master of a linked server's app, the run is that server's, followed
     * by the master's own; the steps name what each did. The master alone orders the server the app lands on
     * (cluster AppMoveOrders), so a move to a sibling is asked from the master's panel or tools.
     */
    public static final Operation<Row, MoveToServerInput, Void> MOVE_TO_SERVER =
        Operation.declare(HohenheimIds.id("move_instance_to_server"))
            .happened(OperationSentences.of("move_instance_to_server"))
            .label(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_move"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("move_instance_to_server_description"))
            .icon(Icon.of("truck-fast"))
            .one(INSTANCE)
            .gate(HohenheimSources.OPERATOR)
            .input(OperationInput.of(FormSpec.builder().add(TARGET_SERVER).add(MOVE_DATABASE_SERVER).build(),
                MoveToServerInput.class, values -> new MoveToServerInput(values.get(TARGET_SERVER),
                    values.get(MOVE_DATABASE_SERVER))))
            .command(COMMAND_FACET)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.DESTRUCTIVE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .background(OperationSteps.of(
                OperationSteps.step("check", HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_step_check")),
                OperationSteps.step("order", HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_step_order")),
                OperationSteps.step("stop", HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_step_stop")),
                OperationSteps.step("archive", HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_step_archive")),
                OperationSteps.step("transfer", HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_step_transfer")),
                OperationSteps.step("land", HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_step_land")),
                OperationSteps.step("retire", HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_step_retire")),
                OperationSteps.step("addresses",
                    HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_step_addresses"))))
            .register();

    /**
     * Moves an address of its own (a site serving no app) to another server of the cluster, its code kept: its record,
     * names, certificates, redirects, protected paths and every file it serves, served here until it is served there.
     *
     * AIDEV-NOTE: the SAME move between servers as {@link #MOVE_TO_SERVER} (cluster AppMoves, the subject the seam):
     * its own operation only because an operation names one subject model. Nothing stops: the third step holds new
     * uploads where an app's stops the app. A site serving an app moves with its app and is refused alone.
     */
    public static final Operation<Row, MoveAddressInput, Void> MOVE_ADDRESS_TO_SERVER =
        Operation.declare(HohenheimIds.id("move_address_to_server"))
            .happened(OperationSentences.of("move_address_to_server"))
            .label(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_move"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("move_address_to_server_description"))
            .icon(Icon.of("truck-fast"))
            .one(SiteOperations.SITE)
            .gate(HohenheimSources.OPERATOR)
            .input(OperationInput.of(FormSpec.builder().add(TARGET_SERVER).build(),
                MoveAddressInput.class, values -> new MoveAddressInput(values.get(TARGET_SERVER))))
            .command(OperationCommand.perSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.DESTRUCTIVE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .background(OperationSteps.of(
                OperationSteps.step("check", HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_step_check")),
                OperationSteps.step("order", HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_step_order")),
                OperationSteps.step("hold", HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_step_hold")),
                OperationSteps.step("archive", HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_step_archive")),
                OperationSteps.step("transfer", HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_step_transfer")),
                OperationSteps.step("land", HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_step_land")),
                OperationSteps.step("retire", HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_step_retire")),
                OperationSteps.step("addresses",
                    HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_step_addresses"))))
            .register();

    /**
     * The move between servers' input: the server, by its name or its controller identity, and, where it holds several
     * of a kind, its shared database server that takes the app's shared databases of that kind, by its name or code.
     */
    public record MoveToServerInput(@Nullable String hohenheim, @Nullable String database_server) {
    }

    /** The move of an address of its own between servers' input: the server, by its name or controller identity. */
    public record MoveAddressInput(@Nullable String hohenheim) {
    }

    /** The name a copy of an app takes; left out, the app's own with {@code -copy} after it. */
    public static final StringField COPY_NAME = StringField.builder("name")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("copy_name"))
        .help(HohenheimMicrocopy.HELP.of("copy_name"))
        .build();

    /**
     * Copies a machine as a NEW app on its host, the source running on: its machine and data disks copied by the
     * host's pool, its folders, variables and config files carried, its MAC and address its own. Answers the new app
     * and what it does not carry, as a restore to a new app does.
     *
     * AIDEV-NOTE: OPERATOR-ONLY, as a migration is: the copy is placed on the source's host, a placement authority,
     * and InstanceCopies refuses every tenant-originated call by name.
     */
    public static final Operation<Row, CopyInput, InstanceBackupOperations.Restored> COPY =
        Operation.declare(HohenheimIds.id("copy_instance"))
            .happened(OperationSentences.of("copy_instance"))
            .label(HohenheimMicrocopy.INSTANCE.of("copy_app"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("copy_instance_description"))
            .icon(Icon.of("clone"))
            .one(INSTANCE)
            .gate(HohenheimSources.OPERATOR)
            .input(OperationInput.of(FormSpec.builder().add(COPY_NAME).build(), CopyInput.class,
                values -> new CopyInput(values.get(COPY_NAME))))
            .result(InstanceBackupOperations.Restored.class)
            .command(COMMAND_FACET)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .background(OperationSteps.of(
                OperationSteps.step("copy", HohenheimMicrocopy.INSTANCE.of("copy_app_step"))))
            .register();

    /** A copy's input: the new app's name, null for the default. */
    public record CopyInput(@Nullable String name) {
    }

    /**
     * The ISO a machine boots its installer from: the attach on its record and the put-online machine wizard ask it,
     * each scoping the choice to the media present on the host. Optional here, because the wizard may create an empty
     * VM without one; the attach's scoped pick refuses a blank.
     */
    public static final StringField INSTALL_MEDIA = StringField.builder("installMedia")
        .label(HohenheimMicrocopy.INSTANCE_DEVICE.of("install_media"))
        .help(HohenheimMicrocopy.INSTANCE_DEVICE.of("install_media_help"))
        .build();

    /**
     * The record attach's ISO pick: the same input name as {@link #INSTALL_MEDIA}, labelled only "ISO" because the
     * Devices tab's install-media section already heads and explains it. Required: an attach without an ISO puts
     * nothing in the drive, so every caller (the panel's pick, an assistant's install_media) is refused without one.
     */
    public static final StringField DRIVE_MEDIA = StringField.builder(INSTALL_MEDIA.getName())
        .label(HohenheimMicrocopy.INSTANCE_DEVICE.of("drive_media"))
        .help(HohenheimMicrocopy.HELP.of("drive_media"))
        .required()
        .build();

    /**
     * Puts an ISO from the record's host in the machine's drive, the driver booting it before the root disk.
     *
     * AIDEV-NOTE: OPERATOR-ONLY (its gate; InstanceDevices.attachCdrom refuses a tenant underneath):
     * media provenance is arbitrary bootable code. The record is the subject, so the form never asks which instance,
     * and a CD has no size.
     */
    public static final Operation<Row, InstallMediaInput, Void> ATTACH_INSTALL_MEDIA =
        Operation.declare(HohenheimIds.id("attach_install_media"))
            .happened(OperationSentences.of("attach_install_media"))
            .label(HohenheimMicrocopy.INSTANCE_DEVICE.of("add_media"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("attach_install_media_description"))
            .icon(Icon.of("compact-disc"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.ATTACH_MEDIA)
            .gate(HohenheimSources.OPERATOR)
            .input(OperationInput.of(FormSpec.builder().add(DRIVE_MEDIA).build(), InstallMediaInput.class,
                values -> new InstallMediaInput(values.get(DRIVE_MEDIA))))
            .command(COMMAND_FACET)
            .facts(OperationFact.REACHES_OUTSIDE)
            .register();

    /** The install-media attach's input: the ISO volume's name on the record's host. */
    public record InstallMediaInput(@Nullable String installMedia) {
    }

    /** The public half of the key a computer backs up with, as its .pub file holds it. */
    public static final TextField COMPUTER_KEY = TextField.builder().name("public_key")
        .label(HohenheimMicrocopy.COMPUTER_BACKUPS.of("public_key"))
        .help(HohenheimMicrocopy.COMPUTER_BACKUPS.of("public_key_help"))
        .required()
        .build();

    /** Connects a computer to its place for backups: its key opens that place alone, and ends the one before it. */
    public static final Operation<Row, ComputerKeyInput, Void> CONNECT_COMPUTER =
        Operation.declare(HohenheimIds.id("connect_computer"))
            .happened(OperationSentences.of("connect_computer"))
            .label(HohenheimMicrocopy.COMPUTER_BACKUPS.of("connect"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("connect_computer_description"))
            .icon(Icon.of("laptop"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.CONNECT_COMPUTER)
            .gate(gate(HohenheimCapabilities.BACKUPS))
            .input(OperationInput.of(FormSpec.builder().add(COMPUTER_KEY).build(), ComputerKeyInput.class,
                values -> new ComputerKeyInput(values.get(COMPUTER_KEY))))
            .command(COMMAND_FACET)
            .facts(OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /** The key a computer is connected with. */
    public record ComputerKeyInput(@Nullable String public_key) {
    }

    /** Makes the one line somebody pastes on a computer to connect it: once, within the hour. */
    public static final Operation<Row, Void, String> MAKE_COMPUTER_LINE =
        Operation.declare(HohenheimIds.id("make_computer_line"))
            .happened(OperationSentences.of("make_computer_line"))
            .label(HohenheimMicrocopy.COMPUTER_BACKUPS.of("make_line"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("make_computer_line_description"))
            .icon(Icon.of("terminal"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.MAKE_COMPUTER_LINE)
            .gate(gate(HohenheimCapabilities.BACKUPS))
            .result(String.class)
            .command(COMMAND_FACET)
            .facts(OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /** Makes the line for a computer that only gets files back, beside the place's own: its key ends by itself. */
    public static final Operation<Row, Void, String> MAKE_FILES_LINE =
        Operation.declare(HohenheimIds.id("make_files_line"))
            .happened(OperationSentences.of("make_files_line"))
            .label(HohenheimMicrocopy.COMPUTER_BACKUPS.of("files_line"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("make_files_line_description"))
            .icon(Icon.of("terminal"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.MAKE_FILES_LINE)
            .gate(gate(HohenheimCapabilities.BACKUPS))
            .result(String.class)
            .command(COMMAND_FACET)
            .facts(OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /** The instant copy a place is put back to; none is the one from before the removal its people were told of. */
    public static final StringField PLACE_COPY = StringField.builder("copy")
        .label(HohenheimMicrocopy.COMPUTER_BACKUPS.of("copy")).help(HohenheimMicrocopy.COMPUTER_BACKUPS.of("copy_help"))
        .build();

    /** Which copy a place is put back to. */
    public record PlaceCopyInput(@Nullable String copy) {
    }

    /** Puts a place for backups back as it was: what its computer, or a thief with it, removed is there again. */
    public static final Operation<Row, PlaceCopyInput, Void> PUT_PLACE_BACK =
        Operation.declare(HohenheimIds.id("put_place_back"))
            .happened(OperationSentences.of("put_place_back"))
            .label(HohenheimMicrocopy.COMPUTER_BACKUPS.of("put_back"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("put_place_back_description"))
            .icon(Icon.of("clock-rotate-left"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.PUT_PLACE_BACK)
            .gate(gate(HohenheimCapabilities.BACKUPS))
            .input(OperationInput.of(FormSpec.builder().add(PLACE_COPY).build(), PlaceCopyInput.class,
                values -> new PlaceCopyInput(values.get(PLACE_COPY))))
            .command(COMMAND_FACET)
            .facts(OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /** Frees what a place's computer removed at once, for good. */
    public static final Operation<Row, Void, Void> MAKE_PLACE_ROOM =
        Operation.declare(HohenheimIds.id("make_place_room"))
            .happened(OperationSentences.of("make_place_room"))
            .label(HohenheimMicrocopy.COMPUTER_BACKUPS.of("make_room"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("make_place_room_description"))
            .icon(Icon.of("broom"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.MAKE_PLACE_ROOM)
            .gate(gate(HohenheimCapabilities.MANAGE))
            .command(COMMAND_FACET)
            .facts(OperationFact.DESTRUCTIVE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /** Leaves a large removal in a place as it is: its people meant it. */
    public static final Operation<Row, Void, Void> LEAVE_REMOVAL =
        Operation.declare(HohenheimIds.id("leave_removal"))
            .happened(OperationSentences.of("leave_removal"))
            .label(HohenheimMicrocopy.COMPUTER_BACKUPS.of("leave_it"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("leave_removal_description"))
            .icon(Icon.of("check"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.LEAVE_REMOVAL)
            .gate(gate(HohenheimCapabilities.BACKUPS))
            .command(COMMAND_FACET)
            .facts(OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /** Ends a computer's key at once, for one that is lost or stolen; every backup it made stays. */
    public static final Operation<Row, Void, Void> DISCONNECT_COMPUTER =
        Operation.declare(HohenheimIds.id("disconnect_computer"))
            .happened(OperationSentences.of("disconnect_computer"))
            .label(HohenheimMicrocopy.COMPUTER_BACKUPS.of("lost_or_stolen"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("disconnect_computer_description"))
            .icon(Icon.of("ban"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.DISCONNECT_COMPUTER)
            .gate(gate(HohenheimCapabilities.BACKUPS))
            .command(COMMAND_FACET)
            .facts(OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /**
     * Takes every ISO out of the machine's drives (the cdrom devices go, the ISO volumes stay on the host): the way to
     * a backup that restores on a host without that ISO.
     *
     * AIDEV-NOTE: OPERATOR-ONLY like the attach (InstanceDevices.detach refuses a tenant on an operator-only type).
     */
    public static final Operation<Row, Void, Void> DETACH_INSTALL_MEDIA =
        Operation.declare(HohenheimIds.id("detach_install_media"))
            .happened(OperationSentences.of("detach_install_media"))
            .label(HohenheimMicrocopy.INSTANCE_DEVICE.of("remove_media"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("detach_install_media_description"))
            .icon(Icon.of("compact-disc"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.DETACH_MEDIA)
            .gate(HohenheimSources.OPERATOR)
            .command(COMMAND_FACET)
            .facts(OperationFact.REACHES_OUTSIDE)
            .register();

    /** The exec tab's input. */
    public record ExecInput(@Nullable String command) {
    }

    /**
     * One exec run's outcome: page CONTENT, never a notification.
     *
     * @param exitCode the program's exit code
     * @param output   its captured output
     */
    @HawkeyeClass
    public record ExecRun(int exitCode, @NonNull String output) {

        /** @return the schedule step's recorded outcome: the exit code, never its output */
        @Override
        public @NonNull String toString() {
            return "exit code " + this.exitCode;
        }
    }

    /**
     * Open an interactive shell inside one instance: what the shell tab offers and the shell socket admits.
     *
     * AIDEV-NOTE: a SESSION, not an invocation. Its effect is the socket the shell tab opens, so no surface invokes it;
     * the socket asks {@code OperationPipeline.offer} and admits exactly whom the operation is offered to, which
     * carries the gate, the generated-instance applicability and the authorization of every other instance operation.
     */
    public static final Operation<Row, Void, Void> OPEN_SHELL = Operation.declare(HohenheimIds.id("open_shell"))
        .happened(OperationSentences.of("open_shell"))
        .label(HohenheimMicrocopy.INSTANCE.of("shell").withFallback("Shell"))
        .icon(Icon.of("terminal"))
        .one(INSTANCE)
        .notForAssistants("opens an interactive shell in the browser, which no tool call can hold")
        .gate(gate(HohenheimCapabilities.SHELL))
        .facts(OperationFact.REACHES_OUTSIDE)
        .register();

    /** Watch and drive a virtual machine's screen: the framebuffer tab and socket, the {@link #OPEN_SHELL} shape. */
    public static final Operation<Row, Void, Void> OPEN_FRAMEBUFFER =
        Operation.declare(HohenheimIds.id("open_framebuffer"))
            .happened(OperationSentences.of("open_framebuffer"))
            .label(HohenheimMicrocopy.INSTANCE.of("framebuffer").withFallback("Framebuffer"))
            .icon(Icon.of("display"))
            .one(INSTANCE)
            .notForAssistants("opens a machine's screen in the browser, which no tool call can hold")
            .gate(gate(HohenheimCapabilities.CONSOLE))
            .facts(OperationFact.REACHES_OUTSIDE)
            .register();

    /** The template's in-place update script, run inside the running workload; it changes what runs: config. */
    public static final Operation<Row, Void, String> APP_UPDATE =
        Operation.declare(HohenheimIds.id("app_update_instance"))
            .happened(OperationSentences.of("app_update_instance"))
            .label(HohenheimMicrocopy.SCHEDULE_ACTION.of("app_update").withFallback("App update"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("app_update_instance_description"))
            .icon(Icon.of("arrow-up-from-bracket"))
            .one(INSTANCE)
            .verb(HohenheimVerbs.RUN_UPDATE_SCRIPT)
            .gate(gate(HohenheimCapabilities.CONFIG))
            .result(String.class)
            .command(COMMAND_FACET)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /**
     * What a power operation left behind.
     *
     * @param status    the instance's stored status afterwards
     * @param trigger   the deploy trigger's recorded word, null when nothing was deployed
     * @param unchanged true when the instance already was in the asked state and nothing ran (a running one's start, a
     *                  stopped one's stop)
     */
    @HawkeyeClass
    public record PowerResult(@NonNull String status, @Nullable String trigger, boolean unchanged) {

        /** @return the answer of a verb asked of an instance already {@code status}, for which nothing ran */
        public static @NonNull PowerResult already(@NonNull String status) {
            return new PowerResult(status, null, true);
        }

        /** @return the schedule step's recorded outcome: the status, how it was reached, or that it already was */
        @Override
        public @NonNull String toString() {
            if (this.unchanged) {
                return "already " + this.status;
            }
            return this.trigger == null ? this.status : this.status + " (" + this.trigger + ")";
        }
    }

    private InstanceOperations() {
    }

    /**
     * Declares the background twin a panel's button places of a power verb: the verb's own subject, gate, claim, facts
     * and words under the id with {@code _now} behind it, for the verb itself answers the API, a schedule step and an
     * assistant in the call.
     *
     * @param step the run's one step
     */
    public static @NonNull Operation<Row, Void, Void> asRun(@NonNull Operation<Row, Void, PowerResult> verb,
                                                            OperationSteps.@NonNull Step step) {
        return Operation.declare(HohenheimIds.id(verb.id().getPath() + "_now"))
            .happened(Objects.requireNonNull(verb.happened(), "a power verb says what happened"))
            .label(verb.label())
            .description(Objects.requireNonNull(verb.description(), "a power verb is described"))
            .icon(Objects.requireNonNull(verb.icon(), "a power verb has its icon"))
            .one(Objects.requireNonNull(verb.subjectType(), "a power verb acts on a record"))
            .gate(verb.gate())
            .command(Objects.requireNonNull(verb.command(), "a power verb is a command"))
            .facts(verb.facts().toArray(OperationFact[]::new))
            .notForAssistants("power runs " + verb.id().getPath() + ", which answers the status in the call; this"
                + " twin is the page's, followed there as a run")
            .background(OperationSteps.of(step))
            .register();
    }

    /** @return the gate admitting a caller holding the capability on the app, refusing in the app's own words */
    public static @NonNull OperationGate gate(@NonNull String capability) {
        return OperationGate.open().subjectCapability(capability)
            .refusing(HohenheimRefusalReason.INSTANCE_NOT_PERMITTED);
    }
}
