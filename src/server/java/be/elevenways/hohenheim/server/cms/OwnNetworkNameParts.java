package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.model.NetworkNameModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.network.OwnNetworkNames;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.PanelResource;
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
import be.elevenways.zenit.common.operation.OperationVerb;
import be.elevenways.zenit.common.orm.datasource.DuplicateKeyException;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * The names added by hand to a network of one's own (board FO162 screen 2, "More names"): the Add a name dialog on its
 * page, each name's Remove, and the write the {@code network_name_set} tool runs.
 *
 * AIDEV-NOTE: the same model as a local network's added names (NetworkNameModel), under its other owner, so a second
 * resource whose fixed parent is the network; every rule is the model's write hooks (OwnNetworkNames), so the dialog,
 * the Remove and the tool answer to one set.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class OwnNetworkNameParts {

    /** A name added to a network of one's own, named by its network and its label: added, changed or removed. */
    public static final PanelRecordWrites WRITES = PanelRecordWrites.of("network_name", NetworkNameModel.MODEL_ID,
            LocalNetworkParts.NAME, NetworkNameModel.ID, HohenheimSlugs.OWN_NETWORK_NAMES)
        .keyedUnder(NetworkParts.NETWORK, NetworkNameModel.NETWORK_ID, List.of(NetworkNameModel.NAME))
        .settings(List.of(NetworkNameModel.ADDRESS))
        .removable(HohenheimMicrocopy.HELP.of("network_name_remove"))
        .lostRaces((lost, network, input) -> OwnNetworkNames.lostRace(lost, network,
            input.get(NetworkNameModel.NAME.getInputName())))
        .build();

    private static final String TOOL = "network_name_set writes the same row by typed arguments, through the same hooks";

    /** Takes a name off its network: the resource's delete, so the network's page offers it as the row's Remove. */
    public static final Operation<Row, Void, Integer> REMOVE = WRITES.dialog(Operation.declare(
            HohenheimIds.id("delete_network_name"))
        .happened(OperationSentences.of("delete_network_name"))
        .label(HohenheimMicrocopy.OWN_NETWORK.of("net_remove_name"))
        .icon(Icon.TRASH)
        .one(LocalNetworkParts.NAME)
        .notForAssistants(TOOL)
        .verb(OperationVerb.DELETE)
        .gate(OperationGate.open())
        .result(Integer.class)
        .facts(OperationFact.DESTRUCTIVE)
        .command(OperationCommand.perSubject())
        .register());

    private static final FormSpec ADD_FORM = FormSpec.builder()
        .add(Plain.of(LocalNetworkParts.NEW_NAME).withHelp(record -> HohenheimMicrocopy.OWN_NETWORK
            .of("net_name_dialog_help").withArg("example", "licence." + (record instanceof Row network
                ? network.get(NetworkModel.LABEL) + "." : "") + OwnNetworks.ending())))
        .add(LocalNetworkParts.NEW_ADDRESS)
        .build();

    /** Adds a name to the network it is asked on, answered with the new row's id. */
    public static final Operation<Row, LocalNetworkParts.NewName, Integer> ADD = WRITES.dialog(Operation.declare(
            HohenheimIds.id("network_name_add"))
        .happened(OperationSentences.of("network_name_add"))
        .label(HohenheimMicrocopy.OWN_NETWORK.of("net_add_name"))
        .icon(Icon.of("plus"))
        .one(NetworkParts.NETWORK)
        .notForAssistants(TOOL)
        .gate(OperationGate.open())
        .input(OperationInput.of(ADD_FORM, LocalNetworkParts.NewName.class,
            values -> new LocalNetworkParts.NewName(values.get(LocalNetworkParts.NEW_NAME),
                values.get(LocalNetworkParts.NEW_ADDRESS))))
        .result(Integer.class)
        .command(OperationCommand.perSubject())
        .register());

    static {
        OperationHandlers.attach(ADD)
            .authorize((network, input, access) -> HohenheimAccess.isAdmin(access) ? null
                : new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "network " + network.get(NetworkModel.ID)
                    + " takes no name from this caller"))
            .handle(call -> {
                LocalNetworkParts.NewName input = Objects.requireNonNull(call.input(), "the dialog has its input");
                NetworkNameModel names = Models.get(NetworkNameModel.class);
                Row name = names.createEmptyRow();
                name.set(NetworkNameModel.NETWORK_ID, call.subject().get(NetworkModel.ID));
                name.set(NetworkNameModel.NAME, input.name());
                name.set(NetworkNameModel.ADDRESS, input.address());
                UUID account = call.access() == null ? null : call.access().accountId();
                name.set(NetworkNameModel.CREATED_BY, account == null ? null : account.toString());
                try {
                    names.save(name);
                } catch (DuplicateKeyException lost) {
                    Violations taken = OwnNetworkNames.lostRace(lost, call.subject(), input.name());
                    throw taken != null ? taken : lost;
                }
                return name.get(NetworkNameModel.ID);
            });
        OperationHandlers.attach(REMOVE)
            // A name of a local network is that network's Remove (LocalNetworkParts.names), never this one.
            .authorize((name, input, access) -> !HohenheimAccess.isAdmin(access)
                ? new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "added name " + name.get(NetworkNameModel.ID)
                    + " is not this caller's to remove")
                : name.get(NetworkNameModel.NETWORK_ID) == null
                ? new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "added name " + name.get(NetworkNameModel.ID)
                    + " is no name of a network of one's own")
                : null)
            .handle(call -> Models.get(NetworkNameModel.class).delete(call.subject()) ? 1 : 0);
    }

    private OwnNetworkNameParts() {
    }

    /** @return the page's Add a name, its dialog asking the label and the address */
    static @NonNull PanelAction<Row> addAction() {
        return PanelAction.<Row, Integer>places(ADD, ActionPlacement.ROW, (request, id) ->
                CmsActionResult.refreshWithToast(HohenheimMicrocopy.OWN_NETWORK.of("net_name_added")))
            .confirmation(ConfirmationSpec.of(HohenheimMicrocopy.OWN_NETWORK.of("net_add_name"),
                HohenheimMicrocopy.OWN_NETWORK.of("net_add_name_confirm"),
                HohenheimMicrocopy.OWN_NETWORK.of("net_add_name_body"), ActionStyle.DEFAULT))
            .build();
    }

    /** @return the names added to networks of one's own, each added on its network's page */
    public static @NonNull PanelResource<Row> names() {
        RelationPick network = RelationPick.of(NetworkNameModel.NETWORK_ID, NetworkModel.MODEL_ID).build();
        FormSpec form = FormSpec.builder()
            .createTitle(HohenheimMicrocopy.OWN_NETWORK.of("net_add_name"))
            .add(network)
            .add(NetworkNameModel.NAME)
            .add(NetworkNameModel.ADDRESS)
            .build();
        TableSpec<Row> table = TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(NetworkNameModel.NAME).copyable().build())
            .column(ColumnSpec.fromField(NetworkNameModel.ADDRESS).copyable().build())
            .column(ColumnSpec.fromField(NetworkNameModel.NETWORK_ID).relation(network).hidden().build())
            .build();
        return PanelResource.builder(HohenheimIds.id("own_network_name"), HohenheimSlugs.OWN_NETWORK_NAMES,
                LocalNetworkParts.NAME)
            .label(HohenheimMicrocopy.OWN_NETWORK.of("net_names_plural"))
            .recordLabel(HohenheimMicrocopy.OWN_NETWORK.of("net_names_singular"))
            .description(HohenheimMicrocopy.OWN_NETWORK.of("net_names_nav_hint"))
            .icon(Icon.of("network-wired"))
            .navGroup(HohenheimPanel.NETWORK_GROUP)
            .navOrder(48)
            .showInNav(false)
            .parent(ResourceParent.of(HohenheimSlugs.NETWORKS, NetworkNameModel.NETWORK_ID)
                .tab(HohenheimSlugs.Tab.SUMMARY).fixed())
            .reads(ResourceReads.rows())
            // A name is added on its network's page, through its own dialog.
            .form(ResourceForm.<Row>of(form).withoutQuickCreate().build())
            .list(ResourceList.rows(table).chrome(ListChrome.MINIMAL).search(NetworkNameModel.NAME).build())
            .writes(ResourceMutations.rows().create().update().delete(REMOVE).build())
            .tabs(ResourceTabs.<Row>none().withHistory())
            .build();
    }
}
