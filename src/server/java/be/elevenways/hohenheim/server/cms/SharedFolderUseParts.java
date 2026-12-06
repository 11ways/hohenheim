package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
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
import be.elevenways.zenit.common.edit.RelationPick;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.common.operation.OperationVerb;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.ChangeOp;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The apps using a shared folder: the Shared folders section of an app's Folders tab, where an operator gives the app
 * a folder, the rows the folder's page (SharedFolderPage) lists with each one's Take away, and the writes the
 * {@code shared_folder_app_set} and {@code delete} tools run.
 *
 * AIDEV-NOTE: an operator surface as shared folders are (SharedFolderParts); every rule of a use (the same server, a
 * path inside the app, who may write) is the model's write hooks (SharedFolders). A change takes effect when the app's
 * workload is next made, its restart; a running app keeps a folder taken away until then (SharedFolders.takeAway).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SharedFolderUseParts {

    /** The subject of a use's own operations: one app's use of one folder. */
    public static final SubjectType<Row> USE = SubjectType.record(SharedFolderUseModel.REF);

    /** An app's use of a shared folder: given under the app, changed by its code. */
    public static final PanelRecordWrites WRITES = PanelRecordWrites.of("shared_folder_app",
            SharedFolderUseModel.MODEL_ID, USE, SharedFolderUseModel.ID, HohenheimSlugs.SHARED_FOLDER_USES)
        .parent("app", HohenheimMicrocopy.HELP.of("shared_folder_app_app"), SharedFolderUseModel.INSTANCE_ID,
            InstanceModel.MODEL_ID)
        .link("folder", HohenheimMicrocopy.HELP.of("shared_folder_app_folder"), SharedFolderUseModel.FOLDER_ID,
            SharedFolderModel.MODEL_ID, true)
        .settings(List.of(SharedFolderUseModel.CONTAINER_PATH, SharedFolderUseModel.WRITES))
        .build();

    /**
     * Takes a shared folder away from an app, at once from one that does not run and at its next restart from one
     * that does: the use resource's delete, an operation so the folder's page offers it as each row's Take away. Its
     * result is the rows deleted: 0 for a running app's, whose row stays marked until its restart.
     *
     * AIDEV-NOTE: not PanelRecordWrites.deletion, whose authority asks the resource's delete, which is this operation:
     * that asked itself until the stack ran out. An operator's decision, as the use's resource is the operator's.
     */
    public static final Operation<Row, Void, Integer> DELETE = Operation.declare(
            HohenheimIds.id("delete_shared_folder_app"))
        .label(HohenheimMicrocopy.HOHENHEIM.of("delete_shared_folder_app"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("delete_shared_folder_app_description"))
        .happened(ChangeOp.DELETE.happened())
        .icon(Icon.TRASH)
        .one(USE)
        .verb(OperationVerb.DELETE)
        .gate(OperationGate.open())
        .result(Integer.class)
        .facts(OperationFact.DESTRUCTIVE)
        .command(OperationCommand.perSubject())
        .register();

    static {
        OperationHandlers.attach(DELETE)
            .authorize((use, input, access) -> HohenheimAccess.isAdmin(access) ? null
                : new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "shared folder use "
                    + use.get(SharedFolderUseModel.ID) + " is not this caller's to take away"))
            .handle(call -> SharedFolders.takeAway(call.subject()) ? 0 : 1);
    }

    private SharedFolderUseParts() {
    }

    /** @return the operator's uses of shared folders, listed on the app's Folders tab, with the history tab */
    public static @NonNull PanelResource<Row> admin() {
        RelationPick folder = RelationPick.of(SharedFolderUseModel.FOLDER_ID, SharedFolderModel.MODEL_ID).build();
        RelationPick app = RelationPick.of(SharedFolderUseModel.INSTANCE_ID, InstanceModel.MODEL_ID).build();
        FormSpec form = FormSpec.builder()
            .createTitle(HohenheimMicrocopy.SHARED_FOLDER.of("sf_add_to_app"))
            .add(app)
            .add(folder)
            .add(SharedFolderUseModel.CONTAINER_PATH)
            .add(SharedFolderUseModel.WRITES)
            .build();
        TableSpec<Row> table = TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(SharedFolderUseModel.FOLDER_ID).relation(folder).build())
            .column(ColumnSpec.fromField(SharedFolderUseModel.CONTAINER_PATH).copyable().build())
            .column(ColumnSpec.fromField(SharedFolderUseModel.WRITES).build())
            // A folder taken away from the running app says when; it goes from the list at the app's next restart.
            .column(ColumnSpec.fromField(SharedFolderUseModel.TAKEN_AWAY_AT).build())
            .column(ColumnSpec.fromField(SharedFolderUseModel.INSTANCE_ID).relation(app).hidden().build())
            .build();
        return PanelResource.builder(HohenheimIds.id("shared_folder_use"), HohenheimSlugs.SHARED_FOLDER_USES, USE)
            .label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_plural"))
            .recordLabel(HohenheimMicrocopy.SHARED_FOLDER.of("sf_use_singular"))
            .description(HohenheimMicrocopy.SHARED_FOLDER.of("sf_uses_nav_hint"))
            .icon(Icon.of("folder-tree"))
            .navGroup(HohenheimPanel.DEPLOY_GROUP)
            .navOrder(48)
            .showInNav(false)
            .parent(ResourceParent.of(HohenheimSlugs.INSTANCES, SharedFolderUseModel.INSTANCE_ID)
                .tab(HohenheimSlugs.Tab.VOLUMES).fixed())
            .reads(ResourceReads.rows())
            // A use is seen where it lives: its app's Folders tab, under the app's own folders.
            .form(ResourceForm.<Row>of(form).withoutQuickCreate()
                .createLabel(HohenheimMicrocopy.SHARED_FOLDER.of("sf_add_to_app_submit"))
                .createdRecordUrl((use, request) -> CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.INSTANCES,
                    use.get(SharedFolderUseModel.INSTANCE_ID), HohenheimSlugs.Tab.VOLUMES))
                .build())
            .list(ResourceList.rows(table).chrome(ListChrome.MINIMAL).search(SharedFolderUseModel.CONTAINER_PATH)
                .emptyDescription(HohenheimMicrocopy.SHARED_FOLDER.of("sf_app_uses_empty")).build())
            // The delete is the operation, so the folder's page offers it as each row's Take away (CmsSupport.deleteOffers).
            .writes(ResourceMutations.rows().create().update().delete(DELETE).build())
            .tabs(ResourceTabs.<Row>none().withHistory().withContributions())
            .build();
    }
}
