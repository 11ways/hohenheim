package be.elevenways.hohenheim.site;

import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimVerbs;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.common.operation.OperationVerb;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.OperationSteps;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.text.Texts;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The site operations the panels place: switching a site on and off, cloning it and rolling its release back.
 *
 * AIDEV-NOTE: enable and disable are two operations, one verb each, where the admin used to place one
 * state-dependent toggle; each applies to one state only, so a row shows exactly one of them. Every gate here but the
 * rollback's is {@link OperationGate#open()}: who may act is the server-attached authorizer (SiteOperationHandlers),
 * reach of the site for the switches and installation administration for clone, so a surface outside the panels gets
 * the same rule the panels' audiences had.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public final class SiteOperations {
    private static final OperationCommand COMMAND = OperationCommand.perSubject();

    /** The subject of every site operation: one site record. */
    public static final SubjectType<Row> SITE = SubjectType.record(SiteModel.REF);

    /**
     * Puts a disabled site's hostnames into the route table; the enable route invariant may refuse it. A linked
     * server's site is switched where it lives.
     */
    public static final Operation<Row, Void, Void> ENABLE = Operation.declare(HohenheimIds.id("enable_site"))
        .happened(OperationSentences.of("enable_site"))
        .label(HohenheimMicrocopy.SITE.of("enable").withFallback("Enable"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("enable_site_description"))
        .icon(Icon.of("power-off"))
        .one(SITE)
        .verb(OperationVerb.RESUME)
        .gate(OperationGate.open())
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        .command(COMMAND)
        .register();

    /** Takes an enabled site's hostnames out of the route table; a linked server's site is switched where it lives. */
    public static final Operation<Row, Void, Void> DISABLE = Operation.declare(HohenheimIds.id("disable_site"))
        .happened(OperationSentences.of("disable_site"))
        .label(HohenheimMicrocopy.SITE.of("disable").withFallback("Disable"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("disable_site_description"))
        .icon(Icon.of("power-off"))
        .one(SITE)
        .verb(OperationVerb.PAUSE)
        .gate(OperationGate.open())
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.DESTRUCTIVE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        .command(COMMAND)
        .register();

    /**
     * Stops forcing HTTPS on the site's names no working certificate covers, so visitors reach them over plain HTTP
     * instead of an error page: the health band's second fix beside getting a certificate. An explicit "off", so the
     * certificate latch never switches it back on by itself.
     */
    public static final Operation<Row, Void, Void> STOP_FORCING_HTTPS =
        Operation.declare(HohenheimIds.id("stop_forcing_https"))
            .happened(OperationSentences.of("stop_forcing_https"))
            .label(HohenheimMicrocopy.SITE.of("stop_forcing_https").withFallback("Stop forcing HTTPS"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("stop_forcing_https_description"))
            .icon(Icon.of("unlock"))
            .one(SITE)
            .notForAssistants("the health band's shortcut over every uncovered hostname of the site; an assistant"
                + " switches forcing HTTPS off per hostname with hostname_set, as read shows each hostname and its"
                + " certificate")
            .verb(HohenheimVerbs.STOP_FORCING_HTTPS)
            .gate(OperationGate.open())
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .command(COMMAND)
            .register();

    /** The copy's name, the one thing a clone asks. */
    public static final StringField CLONE_NAME = StringField.builder("name")
        .label(HohenheimMicrocopy.SITE.of("clone_name"))
        .help(HohenheimMicrocopy.HELP.of("clone_name"))
        .required()
        .build();

    /** Copies a site and its hostnames under a new name; the copy starts disabled. Its result is the copy's id. */
    public static final Operation<Row, CloneInput, Integer> CLONE = Operation.declare(HohenheimIds.id("clone_site"))
        .happened(OperationSentences.of("clone_site"))
        .label(HohenheimMicrocopy.SITE.of("clone").withFallback("Clone"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("clone_site_description"))
        .icon(Icon.of("copy"))
        .one(SITE)
        .verb(HohenheimVerbs.CLONE)
        .gate(OperationGate.open())
        .input(OperationInput.of(FormSpec.builder().add(CLONE_NAME).build(), CloneInput.class,
            values -> new CloneInput(Texts.trimmedOrNull(values.get(CLONE_NAME)))))
        .result(Integer.class)
        .command(COMMAND)
        .register();

    /** The clone's input. */
    public record CloneInput(@Nullable String name) {
    }

    /**
     * Gives a dev namespace a new registration token, shown once to the account that asked on the site's Dev sessions
     * tab; a dev machine still presenting the old one is refused from then on.
     */
    public static final Operation<Row, Void, Microcopy> REGENERATE_REGISTRATION_TOKEN =
        Operation.declare(HohenheimIds.id("regenerate_registration_token"))
            .happened(OperationSentences.of("regenerate_registration_token"))
            .label(HohenheimMicrocopy.SITE.of("regenerate_registration_token"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("regenerate_registration_token_description"))
            .icon(Icon.of("key"))
            .one(SITE)
            // The token is the operator's setting: only installation administration changes it.
            .gate(HohenheimSources.OPERATOR)
            .facts(OperationFact.DESTRUCTIVE)
            .result(Microcopy.class)
            .command(COMMAND)
            .register();

    /**
     * Rolls a Docker-backed site back to its application's retained release, through the forward health gate.
     *
     * AIDEV-NOTE: a background run, like the application's own rollback (InstanceOperations.ROLLBACK): the gated swap
     * boots and probes a candidate before the switch, so it never holds a request. The caller lands on the run's page,
     * whose finished run opens the site. It spends the deploy lane's hh_deploy budget.
     *
     * AIDEV-NOTE: installation administration is the GATE, declared here, never only a handler's authorizer: the run's
     * body is off the request, where the release engine's own power check passes for any caller, so this admission
     * (asked on the caller's request, before any run row) is the one check standing between a caller and the swap.
     */
    public static final Operation<Row, Void, Void> ROLLBACK_RELEASE =
        Operation.declare(HohenheimIds.id("rollback_release"))
            .happened(OperationSentences.of("rollback_release"))
            .label(HohenheimMicrocopy.SITE.of("rollback").withFallback("Roll back"))
            .icon(Icon.of("clock-rotate-left"))
            .one(SITE)
            .verb(HohenheimVerbs.ROLL_BACK)
            .gate(HohenheimSources.OPERATOR)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.DESTRUCTIVE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .command(COMMAND.execution(CommandExecution.OUTSIDE_TRANSACTION))
            .rateLimit(HohenheimEndpoints.DEPLOY_LIMIT)
            .description(HohenheimMicrocopy.HOHENHEIM.of("rollback_release_description"))
            .background(OperationSteps.of(
                OperationSteps.step("switch", HohenheimMicrocopy.DEPLOYMENTS.of("rollback_step"))))
            .register();

    /**
     * Dials what an address serving an app reaches now, once, as the proxy's probe round does, and says whether it
     * accepted a connection, or why there is nothing to dial; {@code test} on an address's code.
     */
    public static final Operation<Row, Void, Microcopy> TEST_APP_ADDRESS =
        Operation.declare(HohenheimIds.id("test_app_address"))
            .happened(OperationSentences.of("test_app_address"))
            .label(HohenheimMicrocopy.SITE.of("test_app_address"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("test_app_address_description"))
            .icon(Icon.of("stethoscope"))
            .one(SITE)
            .verb(HohenheimVerbs.TEST)
            .gate(OperationGate.open())
            .result(Microcopy.class)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .command(COMMAND.execution(CommandExecution.OUTSIDE_TRANSACTION))
            .register();

    private SiteOperations() {
    }
}
