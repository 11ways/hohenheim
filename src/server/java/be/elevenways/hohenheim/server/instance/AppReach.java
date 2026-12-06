package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.instance.GuestNetworkMode;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.ports.ListedPort;
import be.elevenways.hohenheim.ports.PortFrom;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.incus.IncusLanParent;
import be.elevenways.hohenheim.server.network.PortReach;
import be.elevenways.hohenheim.server.runtime.GuestAddressSupport;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.FormStep;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.edit.StepAnswers;
import be.elevenways.zenit.common.edit.SummaryLine;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The app Network tab's "Allow something to reach it" (board FO154 screen 4): who may reach which of its ports, a
 * rule's Remove, and a local-network workload's "Only what is listed here", each written into the app's own kind
 * settings, which every start and the reach sweep turn into the kernel's rules (PortReach).
 *
 * AIDEV-NOTE: no second store: a rule IS a published port with its sources ({@link PortFrom}) or, for a workload on
 * the local network, a listed port ({@link ListedPort}); "An app" IS an app link (AppLinks). An assistant writes the
 * same settings through the app's own app_*_set tool (published_ports, listed_ports, only_listed) and links through
 * app_link, so these dialogs are kept from assistants. A saved change reaches a running app at once, as the settings
 * form's does (InstanceResize: who may reach it alone is applied in place, a new port by the ports apply).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class AppReach {

    /** Who: anyone who reaches the app's port. */
    public static final String ANYONE = "anyone";

    /** Who: the local network of the app's server, or of the workload on it. */
    public static final String LOCAL = "local";

    /** Who: these addresses and ranges. */
    public static final String ADDRESSES = "addresses";

    /** Who: one other app of the server, by a link. */
    public static final String APP = "app";

    /** Why the dialogs are kept from assistants. */
    private static final String TOOL = "an assistant writes who may reach an app's ports into its published_ports"
        + " (from), listed_ports and only_listed through the app's app_*_set tool, and links apps through app_link";

    private static final OperationCommand COMMAND = OperationCommand.perSubject(InstanceOperations.KEYS)
        .execution(CommandExecution.OUTSIDE_TRANSACTION);

    /** Who may reach it: one of the four (three on the local network) cards. */
    public static final StringField WHO = StringField.builder("who")
        .label(HohenheimMicrocopy.OWN_NETWORK.of("reach_who")).required().build();

    /** The addresses and ranges let in, comma-separated. */
    public static final StringField SOURCES = StringField.builder("addresses")
        .label(HohenheimMicrocopy.OWN_NETWORK.of("reach_addresses"))
        .placeholder("10.47.0.2, 192.168.1.0/24").monospace().build();

    /** The other app let in, by its id. */
    public static final StringField OTHER = StringField.builder("app")
        .label(HohenheimMicrocopy.OWN_NETWORK.of("reach_app")).build();

    /** The app's port, or a run of them kept at their numbers. */
    public static final StringField PORT = StringField.builder("port").required()
        .label(HohenheimMicrocopy.OWN_NETWORK.of("reach_its_port"))
        .help(HohenheimMicrocopy.HELP.of("reach_its_port"))
        .placeholder("8080").monospace().build();

    /** The protocol of the port: {@code tcp} or {@code udp}. */
    public static final StringField PROTOCOL = StringField.builder("protocol")
        .label(HohenheimMicrocopy.OWN_NETWORK.of("reach_kind")).defaultValue(PublishedPort.TCP).build();

    /** The server's port the outside connects to; empty for one Hohenheim picks. */
    public static final StringField SERVER_PORT = StringField.builder("server_port")
        .label(HohenheimMicrocopy.OWN_NETWORK.of("reach_server_port"))
        .placeholder("18080").monospace().build();

    /** The two protocols a port is reached over, as the published ports spell them. */
    private static final List<FieldOption<String>> PROTOCOLS = List.of(
        FieldOption.of(PublishedPort.TCP, Microcopy.literal("TCP")),
        FieldOption.of(PublishedPort.UDP, Microcopy.literal("UDP")));

    /** The entry a Remove takes away, by its name. */
    public static final StringField NAME = StringField.builder("name").required()
        .label(HohenheimMicrocopy.OWN_NETWORK.of("reach_name")).build();

    /** Where the "Only what is listed here" switch is set: {@code true} or {@code false}. */
    public static final StringField ON = StringField.builder("on").required()
        .label(HohenheimMicrocopy.OWN_NETWORK.of("reach_only_listed")).build();

    private static final FormSpec ALLOW_FORM = FormSpec.builder()
        .add(Select.of(WHO).options(OptionSource.dynamic(AppReach::whoOnServer))
            .presentation(Select.Presentation.CARDS).clearable(false)
            .note(record -> record instanceof Row app ? passedOn(app) : null).build())
        .add(Plain.of(SOURCES))
        .add(Select.of(OTHER).options(OptionSource.dynamic(AppReach::otherApps)).build())
        .add(Plain.of(PORT))
        .add(Select.of(PROTOCOL).options(OptionSource.of(PROTOCOLS)).clearable(false).build())
        .add(Plain.of(SERVER_PORT).withHelp(record -> record instanceof Row app
            ? HohenheimMicrocopy.OWN_NETWORK.of("reach_server_port_help").withArg("server", serverName(app))
            : null))
        .showWhen(SOURCES.getName(), WHO.getName(), ADDRESSES)
        .showWhen(OTHER.getName(), WHO.getName(), APP)
        .showWhen(SERVER_PORT.getName(), WHO.getName(), ANYONE, LOCAL, ADDRESSES)
        .step(new FormStep("allow", HohenheimMicrocopy.OWN_NETWORK.of("reach_allow"), null,
            List.of(WHO.getName(), SOURCES.getName(), OTHER.getName(), PORT.getName(), PROTOCOL.getName(),
                SERVER_PORT.getName()))
            .summarizedWithItsOwn(AppReach::allowSummary))
        .build();

    private static final FormSpec LISTED_FORM = FormSpec.builder()
        .add(Select.of(WHO).options(OptionSource.dynamic(AppReach::whoOnLocalNetwork))
            .presentation(Select.Presentation.CARDS).clearable(false).build())
        .add(Plain.of(SOURCES))
        .add(Plain.of(PORT))
        .add(Select.of(PROTOCOL).options(OptionSource.of(PROTOCOLS)).clearable(false).build())
        .showWhen(SOURCES.getName(), WHO.getName(), ADDRESSES)
        .step(new FormStep("allow", HohenheimMicrocopy.OWN_NETWORK.of("reach_allow"), null,
            List.of(WHO.getName(), SOURCES.getName(), PORT.getName(), PROTOCOL.getName()))
            .summarizedWithItsOwn(AppReach::listedSummary))
        .build();

    /**
     * What the Allow dialog answered.
     *
     * @param who         one of {@link #ANYONE}, {@link #LOCAL}, {@link #ADDRESSES}, {@link #APP}
     * @param addresses   of {@link #ADDRESSES}, the sources
     * @param app         of {@link #APP}, the other app's id
     * @param port        the app's port or run
     * @param protocol    {@code tcp} or {@code udp}
     * @param server_port the server's port, empty for one picked
     */
    public record Allow(@Nullable String who, @Nullable String addresses, @Nullable String app,
                        @Nullable String port, @Nullable String protocol, @Nullable String server_port) {
    }

    /**
     * What the Allow dialog of a workload on the local network answers: who, and its port, never another app or a
     * port of its server.
     */
    public record ListedAllow(@Nullable String who, @Nullable String addresses, @Nullable String port,
                              @Nullable String protocol) {

        /** @return the same answer as the server's Allow takes it */
        @NonNull Allow asAllow() {
            return new Allow(this.who, this.addresses, null, this.port, this.protocol, null);
        }
    }

    /** @param name the entry a Remove takes away */
    public record Removal(@Nullable String name) {
    }

    /** @param on {@code true} to make the list the only way in */
    public record Switch(@Nullable String on) {
    }

    /** Lets something reach an app its server publishes, answered with the sentence of what now reaches it. */
    public static final Operation<Row, Allow, String> ALLOW = Operation.declare(HohenheimIds.id("allow_reach"))
        .happened(OperationSentences.of("allow_reach"))
        .label(HohenheimMicrocopy.OWN_NETWORK.of("reach_allow"))
        .icon(Icon.of("plus"))
        .one(InstanceOperations.INSTANCE)
        .notForAssistants(TOOL)
        .gate(OperationGate.open())
        .input(OperationInput.of(ALLOW_FORM, Allow.class, values -> new Allow(values.get(WHO), values.get(SOURCES),
            values.get(OTHER), values.get(PORT), values.get(PROTOCOL), values.get(SERVER_PORT))))
        .result(String.class)
        .command(COMMAND)
        .facts(OperationFact.REACHES_OUTSIDE)
        .register();

    /** Lets something reach a workload on the local network by its list, answered as {@link #ALLOW} is. */
    public static final Operation<Row, ListedAllow, String> ALLOW_LISTED =
        Operation.declare(HohenheimIds.id("allow_listed_reach"))
            .happened(OperationSentences.of("allow_reach"))
            .label(HohenheimMicrocopy.OWN_NETWORK.of("reach_allow"))
            .icon(Icon.of("plus"))
            .one(InstanceOperations.INSTANCE)
            .notForAssistants(TOOL)
            .gate(OperationGate.open())
            .input(OperationInput.of(LISTED_FORM, ListedAllow.class, values -> new ListedAllow(values.get(WHO),
                values.get(SOURCES), values.get(PORT), values.get(PROTOCOL))))
            .result(String.class)
            .command(COMMAND)
            .facts(OperationFact.REACHES_OUTSIDE)
            .register();

    /** Takes one rule away by its entry's name: its published port, or its listed port. */
    public static final Operation<Row, Removal, String> REMOVE = Operation.declare(HohenheimIds.id("remove_reach"))
        .happened(OperationSentences.of("remove_reach"))
        .label(HohenheimMicrocopy.OWN_NETWORK.of("reach_remove"))
        .icon(Icon.of("xmark"))
        .one(InstanceOperations.INSTANCE)
        .notForAssistants(TOOL)
        .gate(OperationGate.open())
        .input(OperationInput.of(FormSpec.builder().add(NAME).build(), Removal.class,
            values -> new Removal(values.get(NAME))))
        .result(String.class)
        .command(COMMAND)
        .facts(OperationFact.REACHES_OUTSIDE)
        .register();

    /** Switches "Only what is listed here" of a workload on the local network. */
    public static final Operation<Row, Switch, Boolean> ONLY_LISTED =
        Operation.declare(HohenheimIds.id("only_listed_reach"))
            .happened(OperationSentences.of("only_listed_reach"))
            .label(HohenheimMicrocopy.OWN_NETWORK.of("reach_only_listed"))
            .icon(Icon.of("filter"))
            .one(InstanceOperations.INSTANCE)
            .notForAssistants(TOOL)
            .gate(OperationGate.open())
            .input(OperationInput.of(FormSpec.builder().add(ON).build(), Switch.class,
                values -> new Switch(values.get(ON))))
            .result(Boolean.class)
            .command(COMMAND)
            .facts(OperationFact.REACHES_OUTSIDE)
            .register();

    static {
        // ONE Allow per app: the server's ports for an app it publishes, the list for a workload on the local network.
        OperationHandlers.attach(ALLOW).source(InstanceOperationHandlers.SUBJECTS)
            .applies(app -> InstanceOperationHandlers.authored(app) && !listed(app) && holds(app, PublishedPort.FIELD))
            .authorize((app, input, access) -> refusal(app, access))
            .handle(call -> allow(call.subject(), Objects.requireNonNull(call.input(), "the dialog's input"),
                call.subjectAccess()));
        OperationHandlers.attach(ALLOW_LISTED).source(InstanceOperationHandlers.SUBJECTS)
            .applies(app -> InstanceOperationHandlers.authored(app) && listed(app) && holds(app, ListedPort.FIELD))
            .authorize((app, input, access) -> refusal(app, access))
            .handle(call -> allow(call.subject(), Objects.requireNonNull(call.input(), "the dialog's input")
                .asAllow(), call.subjectAccess()));
        OperationHandlers.attach(REMOVE).source(InstanceOperationHandlers.SUBJECTS)
            .applies(app -> InstanceOperationHandlers.authored(app)
                && (holds(app, PublishedPort.FIELD) || holds(app, ListedPort.FIELD)))
            .authorize((app, input, access) -> refusal(app, access))
            .handle(call -> remove(call.subject(), Objects.requireNonNull(call.input(), "the name").name()));
        OperationHandlers.attach(ONLY_LISTED).source(InstanceOperationHandlers.SUBJECTS)
            .applies(app -> InstanceOperationHandlers.authored(app) && listed(app) && holds(app, ListedPort.FIELD))
            .authorize((app, input, access) -> refusal(app, access))
            .handle(call -> switchList(call.subject(),
                "true".equals(Objects.requireNonNull(call.input(), "the switch").on())));
    }

    private AppReach() {
    }

    /**
     * @return what the app's kind warns of who may reach it as its settings stand (a Kerberos KDC whose ports are open
     *         beyond the local network), null when nothing; said on the Network tab and in a settings change's answer,
     *         never a refusal
     */
    public static @Nullable Microcopy caution(@NonNull Row app) {
        return KerberosKdc.reachCaution(app);
    }

    /** Forces the class to load before boot verifies every operation has its handler. */
    public static void init() {
        // The static block attaches the handlers.
    }

    /** Only an administrator changes an app's ports, as only he changes them through its app_*_set tool. */
    private static @Nullable DomainRefusal refusal(@NonNull Row app, @NonNull AccessContext access) {
        return HohenheimAccess.isAdmin(access) ? null : new DomainRefusal(ZenitRefusalReason.FORBIDDEN,
            "only an administrator changes who may reach app " + app.get(InstanceModel.ID));
    }

    /** @return whether the app is a workload on the local network, reached at its own address, never its server's */
    public static boolean listed(@NonNull Row app) {
        return GuestNetworkMode.of(InstanceModel.settingsOf(app)) == GuestNetworkMode.LOCAL_NETWORK;
    }

    /** @return whether the app's kind declares {@code field}: an app its kind never publishes is reached otherwise */
    private static boolean holds(@NonNull Row app, @NonNull String field) {
        InstanceKindHandler kind = InstanceKinds.getHandler(app.get(InstanceModel.KIND));
        return kind != null && kind.getSchema() != null && kind.getSchema().getField(field) != null;
    }

    // -- the dialogs' words ------------------------------------------------------

    /** @return the server's name, the words the dialog names it by */
    public static @NonNull String serverName(@NonNull Row app) {
        return HostModel.nameOf(HostModel.canonicalHostId(app.get(InstanceModel.HOST_ID)));
    }

    /** @return the four cards of an app its server publishes, each saying who it lets in */
    static @NonNull List<FieldOption<String>> whoOnServer(@NonNull EditContext context) {
        String server = context.record() instanceof Row app ? serverName(app) : "";
        return List.of(
            FieldOption.of(ANYONE, HohenheimMicrocopy.OWN_NETWORK.of("reach_who_anyone"))
                .withDescription(HohenheimMicrocopy.OWN_NETWORK.of("reach_who_anyone_detail")
                    .withArg("server", server)),
            FieldOption.of(LOCAL, HohenheimMicrocopy.OWN_NETWORK.of("reach_who_local"))
                .withDescription(HohenheimMicrocopy.OWN_NETWORK.of("reach_who_local_detail").withArg("server", server)),
            FieldOption.of(ADDRESSES, HohenheimMicrocopy.OWN_NETWORK.of("reach_who_these"))
                .withDescription(HohenheimMicrocopy.OWN_NETWORK.of("reach_who_these_detail")),
            FieldOption.of(APP, HohenheimMicrocopy.OWN_NETWORK.of("reach_who_app"))
                .withDescription(HohenheimMicrocopy.OWN_NETWORK.of("reach_who_app_detail").withArg("server", server)));
    }

    /** @return the three cards of a workload on the local network, which no app of its server reaches by a link */
    static @NonNull List<FieldOption<String>> whoOnLocalNetwork(@NonNull EditContext context) {
        return List.of(
            FieldOption.of(ANYONE, HohenheimMicrocopy.OWN_NETWORK.of("reach_who_anyone"))
                .withDescription(HohenheimMicrocopy.OWN_NETWORK.of("reach_who_anyone_detail_lan")),
            FieldOption.of(LOCAL, HohenheimMicrocopy.OWN_NETWORK.of("reach_who_local"))
                .withDescription(HohenheimMicrocopy.OWN_NETWORK.of("reach_who_local_detail_lan")),
            FieldOption.of(ADDRESSES, HohenheimMicrocopy.OWN_NETWORK.of("reach_who_these"))
                .withDescription(HohenheimMicrocopy.OWN_NETWORK.of("reach_who_these_detail")));
    }

    /** @return the other apps of the app's server, by name */
    static @NonNull List<FieldOption<String>> otherApps(@NonNull EditContext context) {
        if (!(context.record() instanceof Row app)) {
            return List.of();
        }
        Integer server = HostModel.canonicalHostId(app.get(InstanceModel.HOST_ID));
        List<FieldOption<String>> options = new ArrayList<>();
        for (Row other : Models.get(InstanceModel.class).find().all()) {
            if (!Objects.equals(other.get(InstanceModel.ID), app.get(InstanceModel.ID))
                    && Objects.equals(HostModel.canonicalHostId(other.get(InstanceModel.HOST_ID)), server)) {
                options.add(FieldOption.of(String.valueOf((Object) other.get(InstanceModel.ID)),
                    Microcopy.literal(InstanceModel.nameOf(other))));
            }
        }
        return options;
    }

    /** @return the line under the cards: the app is not on the local network, so its server passes them on */
    private static @NonNull Microcopy passedOn(@NonNull Row app) {
        return HohenheimMicrocopy.OWN_NETWORK.of("reach_passed_on").withArg("app", InstanceModel.nameOf(app))
            .withArg("server", serverName(app));
    }

    /** @return who the cards say, in the sentence's words; null before a card and its sources are given */
    private static @Nullable Microcopy whoWords(@Nullable String who, @Nullable String addresses) {
        if (ANYONE.equals(who)) {
            return HohenheimMicrocopy.OWN_NETWORK.of("reach_who_anyone");
        }
        if (LOCAL.equals(who)) {
            return HohenheimMicrocopy.OWN_NETWORK.of("reach_who_local");
        }
        if (ADDRESSES.equals(who) && addresses != null && !addresses.isBlank()) {
            try {
                return PortFrom.parse(SOURCES.getName(), "", addresses).who();
            } catch (Violations unspelled) {
                return null;
            }
        }
        return null;
    }

    /** @return the sentence of what the dialog lets in: who reaches the app on which ports, at what they connect to */
    private static @NonNull List<SummaryLine> allowSummary(@NonNull StepAnswers answers) {
        Row app = answers.subject(Row.class);
        Ports ports = Ports.of(answers.text(PORT.getName()), answers.text(PROTOCOL.getName()));
        if (app == null || ports == null) {
            return List.of();
        }
        String who = answers.text(WHO.getName());
        Microcopy title = HohenheimMicrocopy.OWN_NETWORK.of("reach_allow");
        if (APP.equals(who)) {
            Integer otherId = RawValues.intOr(Objects.requireNonNullElse(answers.text(OTHER.getName()), "").trim(), 0);
            Row other = otherId == null || otherId <= 0 ? null : Models.get(InstanceModel.class).findById(otherId);
            if (other == null) {
                return List.of();
            }
            return List.of(new SummaryLine(title, HohenheimMicrocopy.OWN_NETWORK.of("reach_becomes")
                .withArg("who", InstanceModel.nameOf(other)).withArg("app", InstanceModel.nameOf(app))
                .withArg("ports", ports.words())
                .withArg("at", AppLinks.nameOf(app.get(InstanceModel.ID)) + ":" + ports.numbers())));
        }
        Microcopy words = whoWords(who, answers.text(SOURCES.getName()));
        if (words == null) {
            return List.of();
        }
        String serverPort = trimmed(answers.text(SERVER_PORT.getName()));
        String server = serverName(app);
        String key = ports.last() != null ? "reach_becomes_same"
            : serverPort == null ? "reach_becomes_picked" : "reach_becomes";
        List<SummaryLine> lines = new ArrayList<>();
        lines.add(new SummaryLine(title, HohenheimMicrocopy.OWN_NETWORK.of(key).withArg("who", words)
            .withArg("app", InstanceModel.nameOf(app)).withArg("ports", ports.words()).withArg("server", server)
            .withArg("at", server + ":" + serverPort)));
        if (ports.last() != null) {
            lines.add(new SummaryLine(title, HohenheimMicrocopy.OWN_NETWORK.of("reach_run_kept")
                .withArg("count", ports.last() - ports.first() + 1).withArg("server", server)));
        }
        return lines;
    }

    /** @return the sentence of a workload on the local network: who reaches it on which ports, at its own address */
    private static @NonNull List<SummaryLine> listedSummary(@NonNull StepAnswers answers) {
        Row app = answers.subject(Row.class);
        Ports ports = Ports.of(answers.text(PORT.getName()), answers.text(PROTOCOL.getName()));
        Microcopy words = whoWords(answers.text(WHO.getName()), answers.text(SOURCES.getName()));
        if (app == null || ports == null || words == null) {
            return List.of();
        }
        return List.of(new SummaryLine(HohenheimMicrocopy.OWN_NETWORK.of("reach_allow"),
            HohenheimMicrocopy.OWN_NETWORK.of("reach_becomes_own").withArg("who", words)
                .withArg("app", InstanceModel.nameOf(app)).withArg("ports", ports.words())));
    }

    /**
     * The ports the dialog names: one, or a run kept at its numbers, over one protocol.
     *
     * @param last the run's last port, null for one port
     */
    record Ports(int first, @Nullable Integer last, @NonNull String protocol) {

        /** @return the ports {@code text} names ({@code 8080}, {@code 8000-8010}), null for none or a misspelling */
        static @Nullable Ports of(@Nullable String text, @Nullable String protocol) {
            String numbers = trimmed(text);
            if (numbers == null) {
                return null;
            }
            String kind = PublishedPort.UDP.equals(protocol) ? PublishedPort.UDP : PublishedPort.TCP;
            int dash = numbers.indexOf('-');
            Integer first = RawValues.intOr((dash > 0 ? numbers.substring(0, dash) : numbers).trim(), -1);
            Integer last = dash > 0 ? RawValues.intOr(numbers.substring(dash + 1).trim(), -1) : null;
            if (first == null || first < 1 || first > 65535 || (last != null && (last <= first || last > 65535))) {
                return null;
            }
            return new Ports(first, last, kind);
        }

        /** @return the numbers as the port spellings write them: {@code 8080} or {@code 8000-8010} */
        @NonNull String numbers() {
            return this.last == null ? String.valueOf(this.first) : this.first + "-" + this.last;
        }

        /** @return the numbers and protocol as the port spellings write them */
        @NonNull String spelled() {
            return this.numbers() + "/" + this.protocol;
        }

        /** @return "port 8080", "ports 8000 to 8010", with "(UDP)" after UDP's */
        @NonNull Microcopy words() {
            Microcopy words = this.last == null
                ? HohenheimMicrocopy.OWN_NETWORK.of("reach_on_port").withArg("port", String.valueOf(this.first))
                : HohenheimMicrocopy.OWN_NETWORK.of("reach_on_ports").withArg("first", String.valueOf(this.first))
                    .withArg("last", String.valueOf(this.last));
            return PublishedPort.UDP.equals(this.protocol)
                ? HohenheimMicrocopy.OWN_NETWORK.of("reach_on_udp").withArg("ports", words) : words;
        }
    }

    // -- the writes --------------------------------------------------------------

    /**
     * Writes what the Allow dialog answered: a link for another app, else the port's sources, the port published or
     * listed first when the app does not hold it yet.
     *
     * @throws Violations every refusal, in words, before anything is saved
     */
    static @NonNull String allow(@NonNull Row app, @NonNull Allow input, @NonNull AccessContext caller) {
        String who = input.who();
        Ports ports = Ports.of(input.port(), input.protocol());
        if (ports == null) {
            throw Violations.ofField(PORT.getName(), input.port(),
                HohenheimMicrocopy.VIOLATIONS.of("reach_port_missing"));
        }
        if (APP.equals(who) && !listed(app)) {
            Integer otherId = input.app() == null ? null : RawValues.intOr(input.app().trim(), 0);
            Row other = otherId == null || otherId <= 0 ? null : Models.get(InstanceModel.class).findById(otherId);
            if (other == null) {
                throw Violations.ofField(OTHER.getName(), input.app(),
                    HohenheimMicrocopy.VIOLATIONS.of("reach_app_missing"));
            }
            AppLinks.link(other, app.get(InstanceModel.ID), ports.spelled(), caller);
            return InstanceModel.nameOf(other) + " reaches " + InstanceModel.nameOf(app) + " on " + ports.spelled();
        }
        PortFrom from = fromOf(who, input.addresses());
        return listed(app) ? allowListed(app, ports, from)
            : allowPublished(app, ports, trimmed(input.server_port()), from);
    }

    /** @return the sources a card lets in, null for anyone */
    private static @Nullable PortFrom fromOf(@Nullable String who, @Nullable String addresses) {
        if (ANYONE.equals(who)) {
            return null;
        }
        if (LOCAL.equals(who)) {
            return new PortFrom(true, List.of());
        }
        if (ADDRESSES.equals(who)) {
            if (addresses == null || addresses.isBlank()) {
                throw Violations.ofField(SOURCES.getName(), addresses,
                    HohenheimMicrocopy.VIOLATIONS.of("reach_addresses_missing"));
            }
            return PortFrom.parse(SOURCES.getName(), "", addresses);
        }
        throw Violations.ofField(WHO.getName(), who, HohenheimMicrocopy.VIOLATIONS.of("reach_who_missing"));
    }

    /**
     * Lets {@code from} reach a port the server publishes: added to the port's sources when the app publishes it, else
     * published on the server's port given (or one picked) for {@code from} alone.
     *
     * @throws Violations for a port open to anyone already, at another server port, or a port the server cannot give
     */
    private static @NonNull String allowPublished(@NonNull Row app, @NonNull Ports ports, @Nullable String serverPort,
                                                  @Nullable PortFrom from) {
        Map<String, Object> before = InstanceResize.settingsOf(app);
        List<PublishedPort> published = new ArrayList<>(PublishedPort.of(before));
        String port = ports.spelled();
        PublishedPort asked = PublishedPort.parse(freeName(before, ports.numbers()),
            (serverPort == null ? "" : serverPort + ":") + port);
        int at = -1;
        for (int index = 0; index < published.size(); index++) {
            PublishedPort held = published.get(index);
            if (!held.loopback() && held.containerPort() == asked.containerPort()
                    && held.protocol().equals(asked.protocol())) {
                at = index;
            }
        }
        if (at < 0) {
            published.add(from == null ? asked : asked.withFrom(from));
        } else {
            PublishedPort held = published.get(at);
            if (asked.hostPort() != null && held.hostPort() != null && !asked.hostPort().equals(held.hostPort())) {
                throw Violations.ofField(SERVER_PORT.getName(), serverPort, HohenheimMicrocopy.VIOLATIONS
                    .of("reach_port_elsewhere").withArg("port", port).withArg("at", held.hostPort()));
            }
            if (held.from() == null) {
                throw Violations.ofField(PORT.getName(), port, HohenheimMicrocopy.VIOLATIONS
                    .of("reach_port_open").withArg("port", port));
            }
            published.set(at, held.withFrom(from == null ? null : merged(held.from(), from)));
        }
        PublishedPort.requireApart(published);
        PortPublications.publish(app, published);
        applySaved(app, before);
        return InstanceModel.nameOf(app) + " port " + port + " lets in " + (from == null ? "anyone" : from.spec());
    }

    /** Lets {@code from} reach a port of a workload on the local network: added to its listed port's sources. */
    private static @NonNull String allowListed(@NonNull Row app, @NonNull Ports ports, @Nullable PortFrom from) {
        Map<String, Object> before = InstanceResize.settingsOf(app);
        List<ListedPort> listed = new ArrayList<>(ListedPort.of(before));
        String port = ports.spelled();
        ListedPort asked = ListedPort.parse(freeName(before, ports.numbers()), port + (from == null ? ""
            : PortFrom.SEPARATOR + from.spec()));
        int at = -1;
        for (int index = 0; index < listed.size(); index++) {
            ListedPort held = listed.get(index);
            if (held.port() == asked.port() && Objects.equals(held.lastPort(), asked.lastPort())
                    && held.protocol().equals(asked.protocol())) {
                at = index;
            }
        }
        if (at < 0) {
            listed.add(asked);
        } else {
            ListedPort held = listed.get(at);
            if (held.from() == null) {
                throw Violations.ofField(PORT.getName(), port, HohenheimMicrocopy.VIOLATIONS
                    .of("reach_port_open").withArg("port", port));
            }
            listed.set(at, new ListedPort(held.name(), held.port(), held.lastPort(), held.protocol(),
                from == null ? null : merged(held.from(), from)));
        }
        Map<String, Object> after = new LinkedHashMap<>(before);
        after.put(ListedPort.FIELD, ListedPort.toSettings(listed));
        save(app, before, after);
        return InstanceModel.nameOf(app) + " port " + port + " lets in " + (from == null ? "anyone" : from.spec());
    }

    /** Takes the entry of that name away: its published port (its server port then freed), or its listed port. */
    static @NonNull String remove(@NonNull Row app, @Nullable String name) {
        Map<String, Object> before = InstanceResize.settingsOf(app);
        for (String field : List.of(PublishedPort.FIELD, ListedPort.FIELD)) {
            if (name != null && before.get(field) instanceof Map<?, ?> map && map.containsKey(name)) {
                Map<Object, Object> kept = new LinkedHashMap<>(map);
                kept.remove(name);
                Map<String, Object> after = new LinkedHashMap<>(before);
                if (kept.isEmpty()) {
                    after.remove(field);
                } else {
                    after.put(field, kept);
                }
                save(app, before, after);
                return InstanceModel.nameOf(app) + " no longer lets anything in on " + name;
            }
        }
        throw Violations.ofField(NAME.getName(), name, HohenheimMicrocopy.VIOLATIONS.of("reach_entry_missing")
            .withArg("name", String.valueOf(name)));
    }

    /**
     * Switches whether the list is the only way in; switched on, a running workload's card must be one the server's
     * bridge passes, which is asked first.
     *
     * @throws Violations naming the card no rule of the server reaches, before anything is saved
     */
    static boolean switchList(@NonNull Row app, boolean on) {
        Map<String, Object> before = InstanceResize.settingsOf(app);
        if (on && InstanceModel.STATUS_RUNNING.equals(app.get(InstanceModel.STATUS))) {
            requireBridged(app);
        }
        Map<String, Object> after = new LinkedHashMap<>(before);
        after.put(ListedPort.ONLY_LISTED, on);
        save(app, before, after);
        return on;
    }

    private static void requireBridged(@NonNull Row app) {
        GuestAddressSupport.MainCard card;
        try {
            InstanceService.Resolved resolved = new InstanceService().resolve(app.get(InstanceModel.ID));
            card = resolved.runtime() instanceof GuestAddressSupport support
                ? support.mainCard(resolved.spec().handle()) : null;
        } catch (IOException unreadable) {
            throw Violations.ofField(ON.getName(), "true", HohenheimMicrocopy.VIOLATIONS
                .of("reach_card_unreadable").withArg("app", InstanceModel.nameOf(app))
                .withArg("reason", String.valueOf(unreadable.getMessage())));
        }
        if (card == null || !IncusLanParent.NicType.BRIDGED.token().equals(card.nicType())) {
            throw Violations.ofField(ON.getName(), "true", HohenheimMicrocopy.VIOLATIONS
                .of("reach_card_macvlan").withArg("app", InstanceModel.nameOf(app)));
        }
    }

    /** Saves the settings and brings the change to the running app, as the settings form's save does. */
    private static void save(@NonNull Row app, @NonNull Map<String, Object> before,
                             @NonNull Map<String, Object> after) {
        app.set(InstanceModel.SETTINGS, after);
        Models.get(InstanceModel.class).save(app);
        applySaved(app, before);
    }

    private static void applySaved(@NonNull Row app, @NonNull Map<String, Object> before) {
        InstanceResize.applyAfterCommit(app.get(InstanceModel.ID), app.get(InstanceModel.KIND), before,
            InstanceResize.settingsOf(app), app.get(InstanceModel.STATUS));
    }

    /** @return both sources together, the local network once */
    private static @NonNull PortFrom merged(@NonNull PortFrom held, @NonNull PortFrom added) {
        Set<String> addresses = new LinkedHashSet<>(held.addresses());
        addresses.addAll(added.addresses());
        return new PortFrom(held.localNetwork() || added.localNetwork(), new ArrayList<>(addresses));
    }

    /** @return a name no published or listed entry of the app holds: {@code port_8080}, then {@code port_8080_2} */
    private static @NonNull String freeName(@NonNull Map<String, Object> settings, @NonNull String port) {
        String base = "port_" + portNumbers(port).replace('-', '_');
        Set<String> taken = PortReach.namesOf(settings);
        String name = base;
        for (int next = 2; taken.contains(name); next++) {
            name = base + "_" + next;
        }
        return name;
    }

    /** @return the port's numbers without its protocol */
    private static @NonNull String portNumbers(@NonNull String port) {
        int slash = port.indexOf('/');
        return (slash < 0 ? port : port.substring(0, slash)).trim();
    }

    private static @Nullable String trimmed(@Nullable String text) {
        return text == null || text.isBlank() ? null : text.trim();
    }
}
