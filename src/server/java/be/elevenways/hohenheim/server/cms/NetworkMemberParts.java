package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.NetworkMemberModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.network.OwnNetworks;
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
import be.elevenways.zenit.common.data.RecordSource;
import be.elevenways.zenit.common.data.RowScope;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.RelationPick;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.common.operation.OperationVerb;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.List;

/**
 * The apps on a network of one's own: the rows the network's page (NetworkPage) lists, its Add an app (AddNetworkApp)
 * writes and each one's Remove deletes, and the one keyed write the {@code network_app_set} tool runs (an app on a
 * network, named by the network and the name it has there).
 *
 * AIDEV-NOTE: an operator surface as networks are (NetworkParts). Every rule of a member (one network per server, an
 * address in the block, one name, who takes the way out) is the model's write hooks (OwnNetworks).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class NetworkMemberParts {

    /** The subject of a member's own operations: one app on one network. */
    public static final SubjectType<Row> MEMBER = SubjectType.record(NetworkMemberModel.REF);

    /**
     * An app on a network, named by its network and its name there: one call adds it (with its app, its address and
     * whether it takes the network's way out), changes its way out, renames it, or takes it off. A managed database is
     * added by its own code instead of an app's: the engine serving it joins.
     */
    public static final PanelRecordWrites WRITES = PanelRecordWrites.of("network_app", NetworkMemberModel.MODEL_ID,
            MEMBER, NetworkMemberModel.ID, HohenheimSlugs.NETWORK_MEMBERS)
        .keyedUnder(NetworkParts.NETWORK, NetworkMemberModel.NETWORK_ID, List.of(NetworkMemberModel.LABEL))
        .renamedBy("new_name", NetworkMemberModel.LABEL, HohenheimMicrocopy.HELP.of("network_app_new_name"))
        .link("app", HohenheimMicrocopy.HELP.of("network_app_app"), NetworkMemberModel.INSTANCE_ID,
            InstanceModel.MODEL_ID, true)
        .link("database", HohenheimMicrocopy.HELP.of("network_app_database"), NetworkMemberModel.INSTANCE_ID,
            DatabaseModel.MODEL_ID, true, NetworkMemberParts::engineOf)
        .createOnly(List.of(NetworkMemberModel.ADDRESS))
        .settings(List.of(NetworkMemberModel.TAKES_WAY_OUT, NetworkMemberModel.REACHED_OVER_VPN))
        .setting("confirm_shared", NetworkMemberModel.CONFIRMED_SHARED, null)
        .removable(HohenheimMicrocopy.HELP.of("network_app_remove"))
        .settings(List.of(NetworkMemberModel.MANAGES_CARD))
        .sayingOnCreate(OwnNetworks::joinWords)
        .build();

    /** Why the Remove is kept from assistants: the keyed write takes an app off through this same delete. */
    private static final String TOOL = "network_app_set takes an app off a network by remove, through the same delete";

    /**
     * Takes an app off its network: the member resource's delete, an operation so a page listing members offers it
     * as the row's Remove. The model's remove hooks detach it at once and refuse the network's gateway.
     */
    public static final Operation<Row, Void, Integer> REMOVE = Operation.declare(HohenheimIds.id("delete_network_app"))
        .happened(OperationSentences.of("delete_network_app"))
        .label(HohenheimMicrocopy.OWN_NETWORK.of("net_remove_app"))
        .icon(Icon.TRASH)
        .one(MEMBER)
        .notForAssistants(TOOL)
        .verb(OperationVerb.DELETE)
        .gate(OperationGate.open())
        .result(Integer.class)
        .facts(OperationFact.DESTRUCTIVE, OperationFact.REACHES_OUTSIDE)
        .command(OperationCommand.perSubject())
        .register();

    static {
        OperationHandlers.attach(REMOVE)
            .authorize((member, input, access) -> HohenheimAccess.isAdmin(access) ? null
                : new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "network member " + member.get(NetworkMemberModel.ID)
                    + " is not this caller's to remove"))
            .handle(call -> Models.get(NetworkMemberModel.class).delete(call.subject()) ? 1 : 0);
    }

    private NetworkMemberParts() {
    }

    /**
     * @return the id of the engine instance serving the database of that id: its own, or its shared server's
     * @throws Violations {@code network_database_no_engine} while nothing serves it
     */
    private static @NonNull Object engineOf(@NonNull String databaseId) {
        Integer id = RawValues.parsedInt(databaseId);
        Row engine = id == null ? null : DatabaseInstances.owned(id);
        if (engine == null) {
            throw Violations.ofField("database", databaseId,
                HohenheimMicrocopy.VIOLATIONS.of("network_database_no_engine"));
        }
        return engine.get(InstanceModel.ID);
    }

    /**
     * The apps a member's form picks from: every app a network may take (OwnNetworks.candidates), a database's engine
     * named by its database or database server, read once a page; an operator's, as networks are.
     */
    public static final RecordSource<InstanceModel> CANDIDATES = RecordSource.of(InstanceModel.REF)
        .id(HohenheimIds.id("network_member_candidate"))
        .project(InstanceModel.NAME, InstanceModel.KIND)
        .search(InstanceModel.NAME)
        .scopedBy(RowScope.within(OwnNetworks::candidates))
        .titles((rows, chain, reader) -> new ArrayList<>(OwnNetworks.shownNamesOf(rows)))
        .permission(HohenheimSources.ADMIN_ACCESS)
        .notForAssistants("network_app_set names an app by its own code and a database by its own (database)")
        .build();

    /** @return the operator's apps on networks, with the history tab */
    public static @NonNull PanelResource<Row> admin() {
        RelationPick network = RelationPick.of(NetworkMemberModel.NETWORK_ID, NetworkModel.MODEL_ID).build();
        RelationPick app = RelationPick.of(NetworkMemberModel.INSTANCE_ID, CANDIDATES.id()).build();
        // Its name and address there are fixed when it joins; left empty, they are derived. The tools take this form
        // with both; the network's page adds through its own dialog, which names neither (board FO154 screen 3). Who
        // may be a member beyond what the picker offers (a database server's confirmation, a database in a move) is
        // the member write's to judge (OwnNetworks), as for the dialog and the tool.
        FormSpec form = FormSpec.builder()
            .createTitle(HohenheimMicrocopy.OWN_NETWORK.of("net_add_app"))
            .add(network)
            .add(app)
            .add(NetworkMemberModel.TAKES_WAY_OUT)
            .add(NetworkMemberModel.REACHED_OVER_VPN)
            .add(NetworkMemberModel.CONFIRMED_SHARED)
            .add(NetworkMemberModel.MANAGES_CARD)
            .add(NetworkMemberModel.LABEL)
            .add(NetworkMemberModel.ADDRESS)
            .build();
        TableSpec<Row> table = TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(NetworkMemberModel.INSTANCE_ID).relation(app).build())
            .column(ColumnSpec.fromField(NetworkMemberModel.LABEL).copyable().build())
            .column(ColumnSpec.fromField(NetworkMemberModel.ADDRESS).copyable().build())
            .column(ColumnSpec.fromField(NetworkMemberModel.TAKES_WAY_OUT).build())
            .column(ColumnSpec.fromField(NetworkMemberModel.NETWORK_ID).relation(network).hidden().build())
            .build();
        return PanelResource.builder(HohenheimIds.id("network_member"), HohenheimSlugs.NETWORK_MEMBERS, MEMBER)
            .label(HohenheimMicrocopy.OWN_NETWORK.of("net_apps_plural"))
            .recordLabel(HohenheimMicrocopy.OWN_NETWORK.of("net_apps_singular"))
            .description(HohenheimMicrocopy.OWN_NETWORK.of("net_apps_nav_hint"))
            .icon(Icon.of("network-wired"))
            .navGroup(HohenheimPanel.NETWORK_GROUP)
            .navOrder(46)
            .showInNav(false)
            .parent(ResourceParent.of(HohenheimSlugs.NETWORKS, NetworkMemberModel.NETWORK_ID)
                .tab(HohenheimSlugs.Tab.SUMMARY).fixed())
            .reads(ResourceReads.rows())
            // An app is added on its network's page, through its own dialog.
            .form(ResourceForm.<Row>of(form).withoutQuickCreate().build())
            .list(ResourceList.rows(table).chrome(ListChrome.MINIMAL).search(NetworkMemberModel.LABEL)
                .emptyDescription(HohenheimMicrocopy.OWN_NETWORK.of("net_apps_empty")).build())
            .writes(ResourceMutations.rows().create().update().delete(REMOVE).build())
            .tabs(ResourceTabs.<Row>none().withHistory().withContributions())
            .build();
    }
}
