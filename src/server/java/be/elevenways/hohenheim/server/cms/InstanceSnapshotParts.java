package be.elevenways.hohenheim.server.cms;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.instance.InstanceSnapshotOperations;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.model.ReleaseOperationModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.instance.ApplicationFolderRestore;
import be.elevenways.hohenheim.server.instance.InstanceSnapshotOperationHandlers;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.resource.HeldRecords;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.ResourceAuthority;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceMutations;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceParent;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.RelationPick;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.peer.KeptRow;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * Snapshot inventory twins. Only the operator note is editable; payload restore/delete are domain operations.
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
public final class InstanceSnapshotParts {
    private InstanceSnapshotParts() {}
    public static @NonNull PanelResource<Row> admin() {
        return entry(HohenheimIds.id("instance_snapshot"), HELD)
            .tabs(ResourceTabs.<Row>none().withHistory().withContributions()).build();
    }
    public static @NonNull PanelResource<Row> manage() {
        return ManageTwin.reached(entry(ManageTwin.id("instance_snapshot"), null), TenantScopes.INSTANCE_SNAPSHOTS,
            ResourceTabs.<Row>none().withContributions()).build();
    }

    /**
     * The snapshots of every server this one manages, as each keeps them: each drawn from its kept values alone, its
     * instance a relation the framework titles from the workloads kept of that server; its restore and delete run on
     * that server (they run where their subject lives), as that server tells each offers them. Why one failed is that
     * server's own text, read on the Backups tab as it is stored there.
     */
    private static final HeldRecords<Row> HELD = ClusterLists.declareRows(HohenheimIds.id("instance_snapshot"),
            access -> List.copyOf(ClusterLists.rows(Models.get(InstanceSnapshotModel.class),
                InstanceSnapshotModel.MODEL_ID)),
            "held_band_snapshots", "list_snapshot_count")
        .cells(InstanceSnapshotParts::heldCell)
        .actsOnHeld()
        .build();

    /** @return a held snapshot's cell: its stored failure on the Backups tab, else its own value */
    private static @Nullable Object heldCell(@NonNull Row snapshot, @NonNull ColumnSpec column) {
        return InstanceBackupsPage.FAILURE_COLUMN.equals(column.name())
            ? InstanceBackupsPage.heldFailure(snapshot.get(InstanceSnapshotModel.ERROR))
            : column.source() == null ? null : snapshot.get(column.source().getName());
    }

    private static PanelResource.@NonNull Builder<Row> entry(@NonNull Identifier id,
                                                            @Nullable HeldRecords<Row> held) {
        InstanceSnapshotOperationHandlers.init();
        return PanelResource.builder(id, HohenheimSlugs.INSTANCE_SNAPSHOTS, InstanceSnapshotOperations.SNAPSHOT)
            .label(HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("plural"))
            .recordLabel(HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("singular"))
            .navGroup(HohenheimPanel.DEPLOY_GROUP).navOrder(16).icon(Icon.of("camera")).showInNav(false)
            // A snapshot belongs to its instance: listed in the instance's Backups tab, its record page leads back
            // there.
            .parent(ResourceParent.of(HohenheimSlugs.INSTANCES, InstanceSnapshotModel.INSTANCE_ID)
                .tab(HohenheimSlugs.Tab.BACKUPS))
            .form(ResourceForm.<Row>of(FormSpec.builder().add(InstanceSnapshotModel.NOTE).build())
                .inlineEditable(InstanceSnapshotModel.NOTE).build())
            .list(ClusterLists.listing(ResourceList.rows(tableSpec()).chrome(ListChrome.MINIMAL)
                .search(InstanceSnapshotModel.NOTE), held).build())
            .reads(ResourceReads.rows().title(InstanceSnapshotParts::title))
            // The note's save is the operation the assistants' snapshot_set runs too; a snapshot carries no version.
            .writes(ResourceMutations.rows().update(InstanceSnapshotOperations.CHANGE_NOTE, row -> 0L)
                .delete(InstanceSnapshotOperations.DELETE).build())
            .authority(ResourceAuthority.<Row>builder().write(null,
                    (row, access) -> HohenheimAccess.reachesRecord(access,
                InstanceModel.MODEL_ID, row.get(InstanceSnapshotModel.INSTANCE_ID),
                    HohenheimCapabilities.SNAPSHOTS)).build())
            .actions(List.of(restore()));
    }
    private static TableSpec<Row> tableSpec() {
        return TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(InstanceSnapshotModel.INSTANCE_ID)
                .relation(RelationPick.of(InstanceSnapshotModel.INSTANCE_ID, InstanceModel.MODEL_ID).build()).build())
            .column(ColumnSpec.fromField(InstanceSnapshotModel.STATUS).filterable().subtext("total_bytes").build())
            .column(ColumnSpec.fromField(InstanceSnapshotModel.NOTE).build())
            .column(ColumnSpec.fromField(InstanceSnapshotModel.BEFORE_RELEASE).build())
            .column(ColumnSpec.fromField(InstanceSnapshotModel.TOTAL_BYTES).hidden().build())
            .column(ColumnSpec.fromField(InstanceSnapshotModel.CREATED_AT).build()).build();
    }
    /** @return its note; else a release's copy as made before its release, or the native snapshot's own name */
    private static @Nullable Microcopy title(Row row) {
        String note = row.get(InstanceSnapshotModel.NOTE);
        if (note != null && !note.isBlank()) return Microcopy.literal(note);
        if (Boolean.TRUE.equals(row.get(InstanceSnapshotModel.BEFORE_RELEASE))) {
            Integer release = row.get(InstanceSnapshotModel.RELEASE_OPERATION_ID);
            String code = release == null ? null
                : RecordCodes.codeUnjudged(ReleaseOperationModel.MODEL_ID, String.valueOf(release));
            return code == null ? HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("before_release_title_unknown")
                : HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("before_release_title").withArg("release", code);
        }
        String nativeName = row.get(InstanceSnapshotModel.NATIVE_NAME);
        return Microcopy.literalOrNull(nativeName != null && !nativeName.isBlank() ? nativeName : null);
    }
    private static PanelAction<Row> restore() {
        ConfirmationSpec restore = ConfirmationSpec.verb(HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("restore"),
            HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("restore_confirm_generic"), ActionStyle.DESTRUCTIVE);
        return PanelAction.<Row, Void>places(InstanceSnapshotOperations.RESTORE, ActionPlacement.ROW,
                (request, result) -> CmsActionResult.refreshWithToast(HohenheimMicrocopy.INSTANCE_SNAPSHOT
                    .of("restored")
                    .withArg("name", instanceName(request.subject()))))
            .style(ActionStyle.DESTRUCTIVE)
            .confirmation(restore)
            .dynamicConfirmation(row -> restore.withBody(confirmBody(row))
                .withTypedConfirmation(instanceName(row))).build();
    }
    /**
     * @return an application's snapshot's words on what its restore puts back and what it does not (its read's too),
     *         any other snapshot's generic warning; a linked server's snapshot is that server's to word
     */
    private static Microcopy confirmBody(Row row) {
        Microcopy words = row instanceof KeptRow ? null : ApplicationFolderRestore.choiceWords(row);
        return words != null ? words : HohenheimMicrocopy.INSTANCE_SNAPSHOT.of("restore_confirm")
            .withArg("name", instanceName(row));
    }
    /** @return the name of the snapshot's app: a linked server's snapshot's is the app that server keeps of it */
    private static String instanceName(Row row) {
        Object instanceId = row.get(InstanceSnapshotModel.INSTANCE_ID);
        Row owner = row instanceof KeptRow kept
            ? ClusterLists.byKey(Models.get(InstanceModel.class), InstanceModel.MODEL_ID)
                .get(ClusterLists.sibling(kept, instanceId))
            : StoredRows.byId(Models.get(InstanceModel.class), instanceId);
        return String.valueOf((Object) (owner == null ? instanceId : owner.get(InstanceModel.NAME)));
    }
}
