package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimVerbs;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.model.NetworkNameModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.network.GuestNameServers;
import be.elevenways.hohenheim.server.network.LocalNetworks;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.network.PrivateNames;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceMutations;
import be.elevenways.zenit.cms.common.resource.ResourceParent;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.edit.RelationPick;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.datasource.DuplicateKeyException;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * A server's local network and the names added to it (board FO162 screen 1): the record its page is a tab of, the
 * dialog switching names on there (and its Change), the Add a name dialog and each added name's Remove, and the writes
 * the {@code local_network_set} and {@code local_network_name_set} tools run.
 *
 * AIDEV-NOTE: an operator surface as networks are (NetworkParts). A local network is never made or removed here: it
 * stands while its server has a {@code lan_parent} (LocalNetworks), so its resource offers a change alone. Every rule
 * is the models' write hooks (LocalNetworks), so the dialogs, the switch and the tools answer to one set.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class LocalNetworkParts {

    /** The subject of a local network's own operations. */
    public static final SubjectType<Row> LOCAL_NETWORK = SubjectType.record(LocalNetworkModel.REF);

    /** The subject of an added name's own operations. */
    public static final SubjectType<Row> NAME = SubjectType.record(NetworkNameModel.REF);

    /** A local network's switch and name servers, changed by its code; never made, as its server keeps it. */
    public static final PanelRecordWrites WRITES = PanelRecordWrites.of("local_network", LocalNetworkModel.MODEL_ID,
            LOCAL_NETWORK, LocalNetworkModel.ID, HohenheimSlugs.LOCAL_NETWORKS)
        .settings(List.of(LocalNetworkModel.NAMES_ON, LocalNetworkModel.RESOLVERS))
        .neverCreated()
        .build();

    /** A name added to a local network, named by its network and the name as typed: added, changed or removed. */
    public static final PanelRecordWrites NAME_WRITES = PanelRecordWrites.of("local_network_name",
            NetworkNameModel.MODEL_ID, NAME, NetworkNameModel.ID, HohenheimSlugs.NETWORK_NAMES)
        .keyedUnder(LOCAL_NETWORK, NetworkNameModel.LOCAL_NETWORK_ID, List.of(NetworkNameModel.NAME))
        .settings(List.of(NetworkNameModel.ADDRESS))
        .removable(HohenheimMicrocopy.HELP.of("local_network_name_remove"))
        .lostRaces((lost, network, input) -> LocalNetworks.lostRace(lost, input.get(NetworkNameModel.NAME
            .getInputName())))
        .build();

    private static final String TOOLS = "local_network_set and local_network_name_set write the same rows by typed"
        + " arguments, through the same hooks";

    /** Where every other name is asked, in the dialog. */
    static final StringField ASK_AT = StringField.builder("resolvers")
        .label(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_resolvers")).placeholder("10.47.0.1, 1.1.1.1").required()
        .build();

    private static final FormSpec ANSWER_FORM = FormSpec.builder()
        .add(Plain.of(ASK_AT).withHelp(record -> HohenheimMicrocopy.LOCAL_NETWORK.of("ln_resolvers_dialog_help")
            .withArg("server", serverNameOf(record))))
        .build();

    /** What the dialog answered: the name servers in order. */
    public record Answering(@Nullable String resolvers) {
    }

    /** Switches names on there (or keeps them on) asking every other name at the name servers given. */
    public static final Operation<Row, Answering, Integer> ANSWER = WRITES.dialog(Operation.declare(
            HohenheimIds.id("local_network_answer"))
        .happened(OperationSentences.of("local_network_answer"))
        .label(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_answer"))
        .icon(Icon.of("network-wired"))
        .one(LOCAL_NETWORK)
        .notForAssistants(TOOLS)
        .gate(OperationGate.open())
        .input(OperationInput.of(ANSWER_FORM, Answering.class, values -> new Answering(values.get(ASK_AT))))
        .result(Integer.class)
        .command(OperationCommand.perSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
        .facts(OperationFact.REACHES_OUTSIDE)
        .register());

    /** The name typed in the Add a name dialog. */
    static final StringField NEW_NAME = StringField.builder("name")
        .label(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_name"))
        .placeholder("nas").required().build();

    /** The address typed in the Add a name dialog. */
    static final StringField NEW_ADDRESS = StringField.builder("address")
        .label(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_address")).placeholder("10.47.0.5").required().build();

    private static final FormSpec ADD_FORM = FormSpec.builder()
        .add(Plain.of(NEW_NAME).withHelp(record -> HohenheimMicrocopy.LOCAL_NETWORK.of("ln_name_dialog_help")
            .withArg("example", "nas." + PrivateNames.LOCAL + "." + OwnNetworks.ending())))
        .add(NEW_ADDRESS)
        .build();

    /** What the Add a name dialog answered. */
    public record NewName(@Nullable String name, @Nullable String address) {
    }

    /** Adds a name to the local network it is asked on, answered with the new row's id. */
    public static final Operation<Row, NewName, Integer> ADD_NAME = NAME_WRITES.dialog(Operation.declare(
            HohenheimIds.id("local_network_name_add"))
        .happened(OperationSentences.of("local_network_name_add"))
        .label(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_add_name"))
        .icon(Icon.of("plus"))
        .one(LOCAL_NETWORK)
        .notForAssistants(TOOLS)
        .gate(OperationGate.open())
        .input(OperationInput.of(ADD_FORM, NewName.class,
            values -> new NewName(values.get(NEW_NAME), values.get(NEW_ADDRESS))))
        .result(Integer.class)
        .command(OperationCommand.perSubject())
        .register());

    /** The app whose name server is set, by its id: the row the Set it to is drawn on. */
    static final StringField APP = StringField.builder("app")
        .label(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_app"))
        .help(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_app_help")).required().build();

    /** What the Set it to answered: the app it is drawn on. */
    public record ForApp(@Nullable String app) {
    }

    /** Writes this network's server into one app's guest as its name server (board FO162 screen 1, "Set it to"). */
    public static final Operation<Row, ForApp, Integer> SET_NAME_SERVER = Operation.declare(
            HohenheimIds.id("local_network_name_server_set"))
        .happened(OperationSentences.of("local_network_name_server_set"))
        .label(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_guest_set_title"))
        .verb(HohenheimVerbs.SET_NAME_SERVER)
        .description(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_guest_set_description"))
        .icon(Icon.of("network-wired"))
        .one(LOCAL_NETWORK)
        .gate(OperationGate.open())
        .input(OperationInput.of(FormSpec.builder().add(APP).build(), ForApp.class,
            values -> new ForApp(values.get(APP))))
        .result(Integer.class)
        .command(OperationCommand.perSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
        .facts(OperationFact.REACHES_OUTSIDE)
        .register();


    static {
        OperationHandlers.attach(ANSWER)
            .authorize((network, input, access) -> HohenheimAccess.isAdmin(access) ? null
                : refused("local network " + network.get(LocalNetworkModel.ID) + " is not this caller's to switch"))
            .handle(call -> {
                Row network = call.subject();
                network.set(LocalNetworkModel.RESOLVERS, Objects.requireNonNull(call.input(), "it has its input")
                    .resolvers());
                network.set(LocalNetworkModel.NAMES_ON, true);
                Models.get(LocalNetworkModel.class).save(network);
                return network.get(LocalNetworkModel.ID);
            });
        OperationHandlers.attach(ADD_NAME)
            .authorize((network, input, access) -> HohenheimAccess.isAdmin(access) ? null
                : refused("local network " + network.get(LocalNetworkModel.ID) + " takes no name from this caller"))
            .handle(call -> {
                NewName input = Objects.requireNonNull(call.input(), "the dialog has its input");
                NetworkNameModel names = Models.get(NetworkNameModel.class);
                Row name = names.createEmptyRow();
                name.set(NetworkNameModel.LOCAL_NETWORK_ID, call.subject().get(LocalNetworkModel.ID));
                name.set(NetworkNameModel.NAME, input.name());
                name.set(NetworkNameModel.ADDRESS, input.address());
                UUID account = call.access() == null ? null : call.access().accountId();
                name.set(NetworkNameModel.CREATED_BY, account == null ? null : account.toString());
                try {
                    names.save(name);
                } catch (DuplicateKeyException lost) {
                    Violations taken = LocalNetworks.lostRace(lost, input.name());
                    throw taken != null ? taken : lost;
                }
                return name.get(NetworkNameModel.ID);
            });
        OperationHandlers.attach(SET_NAME_SERVER)
            .authorize((network, input, access) -> HohenheimAccess.isAdmin(access) ? null
                : refused("local network " + network.get(LocalNetworkModel.ID) + " sets no guest for this caller"))
            .handle(call -> {
                String typed = Objects.requireNonNull(call.input(), "the row's input").app();
                Integer appId = typed == null ? null : RawValues.positiveInt(typed.strip());
                Row app = appId == null ? null : Models.get(InstanceModel.class).findById(appId);
                if (app == null) {
                    throw Violations.ofField(APP.getName(), typed, HohenheimMicrocopy.VIOLATIONS
                        .of("guest_name_server_no_app").withArg("app", String.valueOf(typed)));
                }
                GuestNameServers.set(call.subject(), app);
                return appId;
            });
    }

    private LocalNetworkParts() {
    }

    private static @NonNull DomainRefusal refused(@NonNull String why) {
        return new DomainRefusal(ZenitRefusalReason.NOT_FOUND, why);
    }

    /** @return the name of a local network's server, "" when there is none */
    static @NonNull String serverNameOf(@Nullable Object record) {
        Integer serverId = record instanceof Row network ? network.get(LocalNetworkModel.SERVER_ID) : null;
        Row server = serverId == null ? null : Models.get(HostModel.class).findById(serverId);
        return server == null ? "" : String.valueOf((Object) server.get(HostModel.NAME));
    }

    /** How old a read of the network the Answer names dialog opens with may be. */
    static final Duration DIALOG_READ_STANDS = Duration.ofMinutes(5);

    /** @return the page's Answer names here (and Change), its dialog titled for the network */
    static @NonNull PanelAction<Row> answerAction() {
        return PanelAction.<Row, Integer>places(ANSWER, ActionPlacement.ROW, (request, id) ->
                CmsActionResult.refreshWithToast(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_answered")))
            .inputValues((stored, request) -> {
                // Opening the dialog reads the network when its read is older than a few minutes (names may be off).
                Row network = LocalNetworks.readOnDemand(stored, DIALOG_READ_STANDS);
                String resolvers = network.get(LocalNetworkModel.RESOLVERS);
                String gateway = network.get(LocalNetworkModel.GATEWAY);
                return Map.of(ASK_AT.getName(), resolvers != null ? resolvers : gateway != null ? gateway : "");
            })
            .confirmation(answerDialog(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_answer_dialog_body_unread")))
            .dynamicConfirmation(network -> answerDialog(answerBody(network)))
            .build();
    }

    private static @NonNull ConfirmationSpec answerDialog(@NonNull Microcopy body) {
        return ConfirmationSpec.of(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_answer_dialog_title"),
            HohenheimMicrocopy.LOCAL_NETWORK.of("ln_answer"), body, ActionStyle.DEFAULT);
    }

    /** @return the dialog's words: where the server answers and to whom, and what a machine does to use it */
    private static @NonNull Microcopy answerBody(@NonNull Row network) {
        String address = network.get(LocalNetworkModel.ADDRESS);
        Microcopy span = OwnNetworks.spanOf(network.get(LocalNetworkModel.RANGE));
        if (address == null || span == null) {
            return HohenheimMicrocopy.LOCAL_NETWORK.of("ln_answer_dialog_body_unread");
        }
        return HohenheimMicrocopy.LOCAL_NETWORK.of("ln_answer_dialog_body").withArg("server", serverNameOf(network))
            .withArg("address", address).withArg("span", span);
    }

    /** @return the page's Add a name, its dialog titled for the network */
    static @NonNull PanelAction<Row> addNameAction() {
        return PanelAction.<Row, Integer>places(ADD_NAME, ActionPlacement.ROW, (request, id) ->
                CmsActionResult.refreshWithToast(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_name_added")))
            .confirmation(addDialog())
            .build();
    }

    private static @NonNull ConfirmationSpec addDialog() {
        return ConfirmationSpec.of(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_add_name"),
            HohenheimMicrocopy.LOCAL_NETWORK.of("ln_add_name_confirm"),
            HohenheimMicrocopy.LOCAL_NETWORK.of("ln_add_name_body"), ActionStyle.DEFAULT);
    }

    /** @return each app's Set it to on the page, drawn per row with the app's id as the item */
    static @NonNull PanelAction<Row> setNameServerAction() {
        return PanelAction.<Row, Integer>places(SET_NAME_SERVER, ActionPlacement.ROW, (request, id) ->
                CmsActionResult.refreshWithToast(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_guest_set_done")))
            .perItem(APP.getName())
            .confirmation(setDialog(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_answer_dialog_body_unread")))
            .dynamicConfirmation(network -> setDialog(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_guest_set_body")
                .withArg("server", serverNameOf(network))
                .withArg("address", Objects.requireNonNullElse(network.get(LocalNetworkModel.ADDRESS), ""))))
            .build();
    }

    private static @NonNull ConfirmationSpec setDialog(@NonNull Microcopy body) {
        return ConfirmationSpec.of(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_guest_set_title"),
            HohenheimMicrocopy.LOCAL_NETWORK.of("ln_guest_set_confirm"), body, ActionStyle.DEFAULT);
    }

    /** @return the servers' local networks, each page its one page (LocalNetworkPage) and its history */
    public static @NonNull PanelResource<Row> admin() {
        RelationPick server = RelationPick.of(LocalNetworkModel.SERVER_ID, HostModel.MODEL_ID).build();
        FormSpec form = FormSpec.builder()
            .add(LocalNetworkModel.NAMES_ON)
            .add(LocalNetworkModel.RESOLVERS)
            .build();
        TableSpec<Row> table = TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(LocalNetworkModel.SERVER_ID).relation(server).build())
            .column(ColumnSpec.fromField(LocalNetworkModel.NAMES_ON).build())
            .column(ColumnSpec.fromField(LocalNetworkModel.RESOLVERS).build())
            .build();
        return PanelResource.builder(HohenheimIds.id("local_network"), HohenheimSlugs.LOCAL_NETWORKS, LOCAL_NETWORK)
            .label(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_plural"))
            .recordLabel(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_singular"))
            .description(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_nav_hint"))
            .icon(Icon.of("network-wired"))
            .navGroup(HohenheimPanel.NETWORK_GROUP)
            .navOrder(44)
            .showInNav(false)
            // The first row of its server's Networks card (board FO162): never made by hand.
            .parent(ResourceParent.of(HohenheimSlugs.HOSTS, LocalNetworkModel.SERVER_ID).tab(RecordOverview.SLUG)
                .fixed())
            .reads(ResourceReads.rows())
            .form(ResourceForm.<Row>of(form).inlineEditable(LocalNetworkModel.NAMES_ON)
                .landingTab(HohenheimSlugs.Tab.SUMMARY).build())
            .list(ResourceList.rows(table).chrome(ListChrome.MINIMAL).build())
            .writes(ResourceMutations.rows().update().build())
            .tabs(ResourceTabs.<Row>of(List.<RecordTab<Row>>of(new LocalNetworkPage())).withHistory())
            .build();
    }

    /** @return the names added to local networks, each added on its network's page */
    public static @NonNull PanelResource<Row> names() {
        RelationPick network = RelationPick.of(NetworkNameModel.LOCAL_NETWORK_ID, LocalNetworkModel.MODEL_ID).build();
        FormSpec form = FormSpec.builder()
            .createTitle(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_add_name"))
            .add(network)
            .add(NetworkNameModel.NAME)
            .add(NetworkNameModel.ADDRESS)
            .build();
        TableSpec<Row> table = TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(NetworkNameModel.NAME).copyable().build())
            .column(ColumnSpec.fromField(NetworkNameModel.ADDRESS).copyable().build())
            .column(ColumnSpec.fromField(NetworkNameModel.LOCAL_NETWORK_ID).relation(network).hidden().build())
            .build();
        return PanelResource.builder(HohenheimIds.id("network_name"), HohenheimSlugs.NETWORK_NAMES, NAME)
            .label(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_names_plural"))
            .recordLabel(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_names_singular"))
            .description(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_names_nav_hint"))
            .icon(Icon.of("network-wired"))
            .navGroup(HohenheimPanel.NETWORK_GROUP)
            .navOrder(47)
            .showInNav(false)
            .parent(ResourceParent.of(HohenheimSlugs.LOCAL_NETWORKS, NetworkNameModel.LOCAL_NETWORK_ID)
                .tab(HohenheimSlugs.Tab.SUMMARY).fixed())
            .reads(ResourceReads.rows())
            // A name is added on its network's page, through its own dialog.
            .form(ResourceForm.<Row>of(form).withoutQuickCreate().build())
            .list(ResourceList.rows(table).chrome(ListChrome.MINIMAL).search(NetworkNameModel.NAME).build())
            // The model's picker in the panel: a network of one's own lists the same model (OwnNetworkNameParts).
            .pickerSource()
            .writes(ResourceMutations.rows().create().update().delete().build())
            .tabs(ResourceTabs.<Row>none().withHistory())
            .build();
    }

    /** @return whether a local network's server runs on this machine, where its switch is offered */
    static boolean offersSwitch(@NonNull Row network) {
        Integer serverId = network.get(LocalNetworkModel.SERVER_ID);
        Row server = serverId == null ? null : Models.get(HostModel.class).findById(serverId);
        return server != null && LocalNetworks.onLocalMachine(server);
    }
}
