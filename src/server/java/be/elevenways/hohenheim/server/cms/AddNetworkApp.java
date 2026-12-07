package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.NetworkMemberModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.server.network.OwnNetworkMachine;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.FormStep;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.edit.StepAnswers;
import be.elevenways.zenit.common.edit.SummaryLine;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.datasource.DuplicateKeyException;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.network.NetworkWayOut;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The ONE Add an app dialog of a network's page (board FO154 screen 3): an app of the network's server, and whether it
 * takes the network's way out or keeps its own, saying what it becomes there. It writes the member row, whose write
 * hooks (OwnNetworks) judge it as the {@code network_app_set} tool's write is judged.
 *
 * AIDEV-NOTE: the name and address an app has on the network are the tool's inputs alone (NetworkMemberParts.WRITES);
 * the dialog leaves both to the write, which takes the app's folded name and the lowest free address.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class AddNetworkApp {

    /** The way out choice of taking the network's. */
    static final String NETWORKS = "network";

    /** The way out choice of keeping its own. */
    static final String OWN = "own";

    /** Why the dialog is kept from assistants. */
    private static final String TOOL = "network_app_set adds an app to a network by typed arguments, through the same"
        + " member write";

    /** The app added, by its id. */
    static final StringField APP = StringField.builder("app")
        .label(HohenheimMicrocopy.OWN_NETWORK.of("net_add_app_app")).required().build();

    /** Whether its operator confirms a database server joins with every database on it; asked of one alone. */
    static final BooleanField CONFIRM_SHARED = BooleanField.builder("confirm_shared")
        .label(HohenheimMicrocopy.OWN_NETWORK.of("net_confirmed_shared"))
        .help(HohenheimMicrocopy.OWN_NETWORK.of("net_confirmed_shared_help")).defaultValue(false).build();

    /** Whether it takes the network's way out or keeps its own. */
    static final StringField WAY = StringField.builder("way")
        .label(HohenheimMicrocopy.OWN_NETWORK.of("net_add_app_way")).required().build();

    /**
     * The dialog's form (board FO154 screen 3): the app with what it may be under it, the two ways out as cards, and
     * one step whose summary reads its own answers, so the sentence of what the app becomes follows the app picked,
     * naming every database a database server picked takes along, which its confirmation is asked for.
     */
    private static final FormSpec FORM = FormSpec.builder()
        .add(Select.of(APP).options(OptionSource.dynamic(AddNetworkApp::apps))
            .help(record -> record instanceof Row network ? offered(network) : null).build())
        .add(Select.of(WAY).options(OptionSource.dynamic(AddNetworkApp::ways))
            .presentation(Select.Presentation.CARDS).clearable(false).build())
        .add(CONFIRM_SHARED)
        .step(new FormStep("add", HohenheimMicrocopy.OWN_NETWORK.of("net_add_app"), null,
            List.of(APP.getName(), WAY.getName(), CONFIRM_SHARED.getName()))
            .summarizedWithItsOwn(AddNetworkApp::becomes))
        .build();

    /**
     * What the dialog answered.
     *
     * @param app           the app's id
     * @param way           {@link #NETWORKS} or {@link #OWN}
     * @param confirmShared whether a database server's every database joins with it
     */
    public record NewMember(@Nullable String app, @Nullable String way, @Nullable Boolean confirmShared) {
    }

    private static final OperationInput<NewMember> INPUT = OperationInput.of(FORM, NewMember.class,
        values -> new NewMember(values.get(APP), values.get(WAY), values.get(CONFIRM_SHARED)))
        .component(CONFIRM_SHARED.getName(), "confirmShared");

    /** Adds an app to the network it is asked on, answered with the new member row's id. */
    public static final Operation<Row, NewMember, Integer> ADD = Operation.declare(HohenheimIds.id("network_app_add"))
        .happened(OperationSentences.of("network_app_add"))
        .label(HohenheimMicrocopy.OWN_NETWORK.of("net_add_app"))
        .icon(Icon.of("plus"))
        .one(NetworkParts.NETWORK)
        .notForAssistants(TOOL)
        .gate(OperationGate.open())
        .input(INPUT)
        .result(Integer.class)
        .command(OperationCommand.perSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
        .facts(OperationFact.REACHES_OUTSIDE)
        .register();

    static {
        OperationHandlers.attach(ADD)
            .authorize((network, input, access) -> HohenheimAccess.isAdmin(access) ? null
                : new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "network " + network.get(NetworkModel.ID)
                    + " takes no app from this caller"))
            .handle(call -> added(call.subject(), Objects.requireNonNull(call.input(), "the dialog has its input")));
    }

    private AddNetworkApp() {
    }

    /** @return the network page's Add an app, its dialog titled by the network, its button adding the app */
    static @NonNull PanelAction<Row> action() {
        return PanelAction.<Row, Integer>places(ADD, ActionPlacement.ROW, (request, memberId) ->
                CmsActionResult.refreshWithToast(memberId == null ? HohenheimMicrocopy.OWN_NETWORK.of("net_add_app")
                    : joined(memberId)))
            .inputValues((network, request) -> Map.of(WAY.getName(), OWN))
            .confirmation(dialog(HohenheimMicrocopy.OWN_NETWORK.of("net_add_app")))
            .dynamicConfirmation(network -> dialog(Microcopy.literal(
                String.valueOf((Object) network.get(NetworkModel.NAME)))))
            .build();
    }

    /** @param body the line under the title: the network's name */
    private static @NonNull ConfirmationSpec dialog(@NonNull Microcopy body) {
        return ConfirmationSpec.of(HohenheimMicrocopy.OWN_NETWORK.of("net_add_app"),
            HohenheimMicrocopy.OWN_NETWORK.of("net_add_app_confirm"), body, ActionStyle.DEFAULT);
    }

    /** @return the apps of the network's server a network may take and not on it yet, by the names it shows */
    static @NonNull List<FieldOption<String>> apps(@NonNull EditContext context) {
        if (!(context.record() instanceof Row network)) {
            return List.of();
        }
        Row server = Models.get(HostModel.class).findById(network.get(NetworkModel.SERVER_ID));
        if (server == null) {
            return List.of();
        }
        Set<Integer> on = new HashSet<>();
        for (Row member : Models.get(NetworkMemberModel.class).findOf(network.get(NetworkModel.ID))) {
            on.add(member.get(NetworkMemberModel.INSTANCE_ID));
        }
        // A server's apps are those of its machine, as the member write judges them (OwnNetworkMachine.sameMachine).
        Map<Integer, Boolean> sameMachine = new HashMap<>();
        for (Row host : Models.get(HostModel.class).find().all()) {
            sameMachine.put(host.get(HostModel.ID), OwnNetworkMachine.sameMachine(server, host));
        }
        List<Row> candidates = Models.get(InstanceModel.class).find().where(OwnNetworks.candidates()).all();
        List<Integer> hosts = new ArrayList<>();
        candidates.forEach(app -> hosts.add(app.get(InstanceModel.HOST_ID)));
        Map<Integer, Integer> canonical = HostModel.canonicalHostIds(hosts);
        List<Row> offered = new ArrayList<>();
        for (Row app : candidates) {
            if (!on.contains((Integer) app.get(InstanceModel.ID)) && Boolean.TRUE.equals(sameMachine.get(
                    canonical.get((Integer) app.get(InstanceModel.HOST_ID))))) {
                offered.add(app);
            }
        }
        // Each named as the network's screens name it, the databases its engines serve read once for them all.
        List<String> names = OwnNetworks.shownNamesOf(offered);
        List<FieldOption<String>> options = new ArrayList<>();
        for (int i = 0; i < offered.size(); i++) {
            options.add(FieldOption.of(String.valueOf((Object) offered.get(i).get(InstanceModel.ID)),
                Microcopy.literal(names.get(i))));
        }
        return options;
    }

    /** @return the two ways out: the network's, said as it is, or the app's own through its server */
    static @NonNull List<FieldOption<String>> ways(@NonNull EditContext context) {
        if (!(context.record() instanceof Row network)) {
            return List.of();
        }
        String name = String.valueOf((Object) network.get(NetworkModel.NAME));
        String server = NetworkParts.serverNameOf(network, null);
        NetworkWayOut way = NetworkModel.wayOutOf(network);
        Integer gatewayId = network.get(NetworkModel.GATEWAY_INSTANCE_ID);
        Row gateway = gatewayId == null ? null : Models.get(InstanceModel.class).findById(gatewayId);
        Microcopy networks = HohenheimMicrocopy.OWN_NETWORK.of("net_add_app_takes_" + way.token())
            .withArg("network", name).withArg("server", server)
            .withArg("app", gateway == null ? "" : InstanceModel.nameOf(gateway));
        return List.of(
            FieldOption.of(NETWORKS, HohenheimMicrocopy.OWN_NETWORK.of("net_add_app_takes").withArg("network", name))
                .withDescription(networks),
            FieldOption.of(OWN, HohenheimMicrocopy.OWN_NETWORK.of("net_add_app_keeps"))
                .withDescription(HohenheimMicrocopy.OWN_NETWORK.of("net_add_app_keeps_detail")
                    .withArg("server", server)));
    }

    /** @return which apps it offers; that the network is full when no address is left */
    private static @NonNull Microcopy offered(@NonNull Row network) {
        return OwnNetworks.nextAddress(network) == null ? HohenheimMicrocopy.OWN_NETWORK.of("net_add_app_full")
            : HohenheimMicrocopy.OWN_NETWORK.of("net_add_app_any")
                .withArg("server", NetworkParts.serverNameOf(network, null));
    }

    /**
     * @return what the app picked becomes: its whole name there at the next free address, at once, and
     *         for a database server every database that joins with it; nothing until an app is picked or while the
     *         network is full
     */
    private static @NonNull List<SummaryLine> becomes(@NonNull StepAnswers answers) {
        Row network = answers.subject(Row.class);
        Integer appId = RawValues.intOr(Objects.requireNonNullElse(answers.text(APP.getName()), "").trim(), 0);
        Row app = network == null || appId == null || appId <= 0 ? null
            : Models.get(InstanceModel.class).findById(appId);
        String address = app == null ? null : OwnNetworks.nextAddress(network);
        if (app == null || address == null) {
            return List.of();
        }
        List<SummaryLine> lines = new ArrayList<>();
        String way = answers.text(WAY.getName());
        lines.add(new SummaryLine(HohenheimMicrocopy.OWN_NETWORK.of("net_add_app"),
            HohenheimMicrocopy.OWN_NETWORK.of(NETWORKS.equals(way) ? "net_add_app_becomes_restart"
                : "net_add_app_becomes").withArg("app", OwnNetworks.shownNameOf(app))
                .withArg("name", OwnNetworks.nextLabel(network, app) + "." + OwnNetworks.stateOf(network).domain())
                .withArg("address", address)));
        if (DatabaseEngineModel.MODEL_ID.equals(OwnedInstances.knownAs(app).model())) {
            List<Row> served = OwnedInstances.databasesServedBy(List.of(app)).getOrDefault(appId, List.of());
            lines.add(new SummaryLine(HohenheimMicrocopy.OWN_NETWORK.of("net_confirmed_shared"),
                HohenheimMicrocopy.OWN_NETWORK.of("net_add_app_shared").withArg("count", served.size())
                    .withArg("databases", OwnNetworks.namesOf(served))));
        }
        return lines;
    }

    /** @return the new member row's id, written through the member's own write hooks */
    private static @NonNull Integer added(@NonNull Row network, @NonNull NewMember input) {
        Integer appId = input.app() == null ? null : RawValues.intOr(input.app().trim(), 0);
        if (appId == null || appId <= 0) {
            throw Violations.ofField(APP.getName(), input.app(),
                HohenheimMicrocopy.VIOLATIONS.of("network_member_missing"));
        }
        NetworkMemberModel members = Models.get(NetworkMemberModel.class);
        Row member = members.createEmptyRow();
        member.set(NetworkMemberModel.NETWORK_ID, network.get(NetworkModel.ID));
        member.set(NetworkMemberModel.INSTANCE_ID, appId);
        member.set(NetworkMemberModel.TAKES_WAY_OUT, NETWORKS.equals(input.way()));
        member.set(NetworkMemberModel.CONFIRMED_SHARED, Boolean.TRUE.equals(input.confirmShared()));
        try {
            members.save(member);
        } catch (DuplicateKeyException lost) {
            Violations taken = OwnNetworks.takenRefusal(lost, member);
            throw taken != null ? taken : lost;
        }
        return member.get(NetworkMemberModel.ID);
    }

    /**
     * @return the toast of an app joined: its whole name and address there, that it restarts onto a network it takes
     *         as its connection, and a file of its guest's own Hohenheim changed for its card
     */
    private static @NonNull Microcopy joined(int memberId) {
        Row member = Models.get(NetworkMemberModel.class).findById(memberId);
        Row network = member == null ? null : Models.get(NetworkModel.class).findById(
            member.get(NetworkMemberModel.NETWORK_ID));
        Row app = member == null ? null : Models.get(InstanceModel.class).findById(
            member.get(NetworkMemberModel.INSTANCE_ID));
        if (member == null || network == null || app == null) {
            return HohenheimMicrocopy.OWN_NETWORK.of("net_add_app");
        }
        Microcopy added = HohenheimMicrocopy.OWN_NETWORK.of(Boolean.TRUE.equals(
                member.get(NetworkMemberModel.TAKES_WAY_OUT)) ? "net_app_added_restart" : "net_app_added")
            .withArg("app", OwnNetworks.shownNameOf(app))
            .withArg("network", String.valueOf((Object) network.get(NetworkModel.NAME)))
            .withArg("name", member.get(NetworkMemberModel.LABEL) + "." + OwnNetworks.stateOf(network).domain())
            .withArg("address", String.valueOf((Object) member.get(NetworkMemberModel.ADDRESS)));
        Microcopy file = OwnNetworks.joinWords(member);
        return file == null ? added
            : HohenheimMicrocopy.OWN_NETWORK.of("net_app_added_and").withArg("added", added).withArg("then", file);
    }
}
