package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.UsageCell;
import be.elevenways.hohenheim.instance.VolumeOperations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.FolderSplits;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.VolumeDeclarationOperations;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.key.IdentifierKey;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.ChildList;
import be.elevenways.zenit.cms.common.resource.HeldRecords;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.resource.ResourceAuthority;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceMutations;
import be.elevenways.zenit.cms.common.resource.ResourceParent;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.data.RowScope;
import be.elevenways.zenit.common.edit.RelationPick;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.widget.common.WidgetInstance;
import be.elevenways.zenit.widget.common.WidgetTree;
import be.elevenways.zenit.widget.common.builtin.CardWidget;
import be.elevenways.zenit.widget.common.builtin.TextBlockWidget;
import be.elevenways.zenit.widget.common.data.UsageData;
import be.elevenways.zenit.widget.common.data.WidgetFact;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Volume parts: the operator's typed declaration writes and the single destructive-with-data operation, the tenant's
 * read-only twin, and the instance's Volumes tab as the framework's child list over them.
 *
 * AIDEV-NOTE: a volume's instance is its identity (its host directory is named after it), so the parent is FIXED: the
 * form names it read-only and a create is written under the instance its Volumes tab names.
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
public final class VolumeParts {

    /** The volumes of some instance; the /manage scope narrows this same base per principal. */
    public static final RowScope ROWS = RowScope.within(HohenheimIds.id("instance_volume_rows"),
        () -> InstanceVolumeModel.INSTANCE_ID.isNotNull());

    /** The virtual column drawing a volume's use against its size limit. */
    private static final String USAGE_COLUMN = "usage";

    private VolumeParts() {}

    /** @return the operator's volumes: declare, change and delete with data, under an instance that mounts them */
    public static @NonNull PanelResource<Row> admin() {
        VolumeDeclarationOperations.init();
        return base(HohenheimIds.id("instance_volume"), HELD)
            .scope(ROWS)
            .writes(ResourceMutations.rows().create(VolumeOperations.CREATE)
                .update(VolumeOperations.UPDATE, row -> row.get(InstanceVolumeModel.VERSION)).build())
            // The CONFIG capability the operations' own gates ask, asked earlier so the tab offers only what they do.
            .authority(ResourceAuthority.<Row>builder()
                .createUnder((instance, access) -> instance instanceof Integer id
                    && HohenheimAccess.reachesRecord(access, InstanceModel.MODEL_ID, id, HohenheimCapabilities.CONFIG))
                .update(null, (row, access) -> HohenheimAccess.reachesRecord(access, InstanceModel.MODEL_ID,
                    row.get(InstanceVolumeModel.INSTANCE_ID), HohenheimCapabilities.CONFIG)).build())
            .actions(Stream.concat(splits().stream(), Stream.of(destroy())).toList())
            .tabs(ResourceTabs.<Row>of(List.of(overview())).withHistory().withContributions()).build();
    }

    /** @return the tenant's volumes: those of instances it may view, read-only */
    public static @NonNull PanelResource<Row> manage() {
        return ManageTwin.reached(base(ManageTwin.id("instance_volume"), null), TenantScopes.INSTANCE_VOLUMES,
                ResourceTabs.<Row>of(List.of(overview())).withContributions())
            .build();
    }

    /**
     * The Volumes tab of an instance whose kind mounts declared volumes: the volume list of the hosting panel narrowed
     * to it, then (for the operator) the shared folders it uses (board FO153); for any other kind a declared row would
     * ride no deploy, so the tab is absent. A linked server's workload opens it too: it lists the volumes that server
     * keeps of it ({@link #HELD}), as that server measured them, and offers no declare, change or delete.
     *
     * @param operator whether the tab is the operator's, over {@link #admin}, or a delegate's
     */
    public static @NonNull ChildList<Row> tab(boolean operator) {
        ChildList<Row> tab = operator
            ? ChildList.<Row>sections(HohenheimSlugs.Tab.VOLUMES, HohenheimMicrocopy.INSTANCE_VOLUME.of("plural"),
                    HohenheimSlugs.INSTANCE_VOLUMES, HohenheimSlugs.SHARED_FOLDER_USES)
                .hide(HohenheimSlugs.SHARED_FOLDER_USES, SharedFolderUseModel.INSTANCE_ID.getName())
            : ChildList.<Row>of(manage());
        return tab
            .icon(Icon.of("folder-open"))
            .secondary()
            .lead(HohenheimMicrocopy.INSTANCE_VOLUME.of("lead"))
            .visibleWhen((instance, access) -> mountsVolumes(instance))
            .widgets((instance, access) -> band(instance))
            .hide(HohenheimSlugs.INSTANCE_VOLUMES, InstanceVolumeModel.INSTANCE_ID.getName())
            .servingHeld();
    }

    /**
     * The volumes of every server this one manages, as each keeps them: each drawn from its kept values alone (its
     * use as that server measured it), its instance a relation the framework titles from the workloads kept of that
     * server; a held volume opens nothing and offers no action.
     */
    private static final HeldRecords<Row> HELD = ClusterLists.declareRows(HohenheimIds.id("instance_volume"),
            access -> List.copyOf(ClusterLists.rows(Models.get(InstanceVolumeModel.class),
                InstanceVolumeModel.MODEL_ID)),
            "held_band_volumes", "list_volume_count")
        .cells((volume, column) -> USAGE_COLUMN.equals(column.name()) ? usageCell(volume)
            : column.source() == null ? null : volume.get(column.source().getName()))
        .build();

    /** @return whether the instance's kind mounts declared volumes */
    static boolean mountsVolumes(@NonNull Row instance) {
        InstanceKindHandler handler = InstanceKinds.handlerOf(instance);
        return handler != null && handler.supportsVolumes();
    }

    /**
     * What the Volumes tab says above its folders, the same for a container app, a system container and a virtual
     * machine: why the instance can be given none (before one is offered), how its kind's folders are written on its
     * host, and a machine's own disk as one line beside them, no folder.
     *
     * @return the band's lines, null when it has none
     */
    static @Nullable WidgetTree band(@NonNull Row instance) {
        InstanceKindHandler handler = InstanceKinds.handlerOf(instance);
        if (handler == null) {
            return null;
        }
        List<WidgetInstance> lines = new ArrayList<>();
        Microcopy refused = handler.foldersRefusal(instance);
        if (refused != null) {
            lines.add(TextBlockWidget.of(refused));
        }
        if (handler.volumesOverwrittenInPlace()) {
            StorageAreas.Area area = InstanceVolumes.placementOf(instance.get(InstanceModel.ID));
            Microcopy how = InstanceVolumes.inPlaceWords(false, true, area == null ? VolumeBackend.NONE : area.kind());
            lines.add(TextBlockWidget.of(HohenheimMicrocopy.INSTANCE_VOLUME.of("kind_prefers_in_place")
                .withArg("how", Objects.requireNonNull(how))));
        }
        if (handler.keepsOwnDisk()) {
            lines.add(TextBlockWidget.of(ownDisk(instance)));
        }
        return lines.isEmpty() ? null : new WidgetTree(lines);
    }

    /** @return a machine's own disk as its runtime last measured it: used of its size, kept with the machine */
    public static @NonNull Microcopy ownDisk(@NonNull Row instance) {
        Long used = instance.get(InstanceModel.DISK_USED_BYTES);
        Long size = instance.get(InstanceModel.DISK_LIMIT_BYTES);
        if (used == null || instance.get(InstanceModel.DISK_OBSERVED_AT) == null) {
            return HohenheimMicrocopy.INSTANCE_VOLUME.of("own_disk_unmeasured");
        }
        return size == null || size <= 0
            ? HohenheimMicrocopy.INSTANCE_VOLUME.of("own_disk_unlimited").withArg("used", used)
            : HohenheimMicrocopy.INSTANCE_VOLUME.of("own_disk").withArg("used", used).withArg("size", size);
    }

    /**
     * The parts both twins share: identity, the fixed parent, the form, the list and its reads.
     *
     * @param held the volumes of the servers this one manages its list shows beside its own, null for none
     */
    private static PanelResource.@NonNull Builder<Row> base(@NonNull Identifier id, @Nullable HeldRecords<Row> held) {
        TableSpec<Row> table = tableSpec();
        ResourceList.Builder<Row> list = ClusterLists.listing(ResourceList.rows(table).chrome(ListChrome.MINIMAL)
            .computed(Objects.requireNonNull(table.column(USAGE_COLUMN)), (volume, request) -> usageCell(volume))
            .computed(Objects.requireNonNull(table.column(AREA_COLUMN)),
                (volume, request) -> areaCell(volume, request.access())),
            held);
        return PanelResource.builder(id, HohenheimSlugs.INSTANCE_VOLUMES,
                SubjectType.record(InstanceVolumeModel.REF))
            .label(HohenheimMicrocopy.INSTANCE_VOLUME.of("plural"))
            .recordLabel(HohenheimMicrocopy.INSTANCE_VOLUME.of("singular"))
            .description(CmsSupport.navHint(HohenheimMicrocopy.INSTANCE_VOLUME))
            .navGroup(HohenheimPanel.DEPLOY_GROUP).navOrder(19).icon(Icon.of("folder-open")).showInNav(false)
            .parent(ResourceParent.of(HohenheimSlugs.INSTANCES, InstanceVolumeModel.INSTANCE_ID)
                .tab(HohenheimSlugs.Tab.VOLUMES).fixed())
            .form(ResourceForm.<Row>of(VolumeOperations.FORM)
                .landingTab(RecordOverview.SLUG)
                // A declared volume is seen where it lives: its instance's Volumes tab, beside its siblings.
                .createdRecordUrl((volume, request) -> CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.INSTANCES,
                    volume.get(InstanceVolumeModel.INSTANCE_ID), HohenheimSlugs.Tab.VOLUMES))
                .build())
            .list(list.build())
            .reads(ResourceReads.rows().mapValues(Set.of(VolumeOperations.QUOTA_MB.getInputName()), (row, base) -> {
                Map<String, Object> values = new LinkedHashMap<>(base);
                values.put(VolumeOperations.QUOTA_MB.getInputName(), VolumeDeclarationOperations.declaration(row)
                        .size_limit_mb());
                return values;
            }));
    }

    /**
     * The volume list, the Volumes tab's section and the nav-hidden list alike: the name, where it is mounted with the
     * host directory under it, its use against its limit, when that was measured, and whether it is exclusive. The raw
     * amounts stay behind the picker, worded as sizes.
     */
    static @NonNull TableSpec<Row> tableSpec() {
        RelationPick instance = RelationPick.of(InstanceVolumeModel.INSTANCE_ID, InstanceModel.MODEL_ID).build();
        return TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(InstanceVolumeModel.NAME).filterable().build())
            .column(ColumnSpec.fromField(InstanceVolumeModel.INSTANCE_ID).relation(instance).build())
            .column(ColumnSpec.fromField(InstanceVolumeModel.CONTAINER_PATH)
                .subtext(InstanceVolumeModel.HOST_PATH.getName()).build())
            .column(ColumnSpec.fromField(InstanceVolumeModel.HOST_PATH).copyable().hidden().build())
            .column(ColumnSpec.virtual(AREA_COLUMN, HohenheimMicrocopy.HOHENHEIM_FIELD.of("storage_area")).build())
            .column(ColumnSpec.virtual(USAGE_COLUMN, HohenheimMicrocopy.INSTANCE_VOLUME.of("usage"))
                .renderer(HohenheimTemplateIds.CELL_USAGE).build())
            .column(ColumnSpec.fromField(InstanceVolumeModel.OBSERVED_AT).build())
            .column(ColumnSpec.fromField(InstanceVolumeModel.QUOTA_BYTES).hidden().build())
            .column(ColumnSpec.fromField(InstanceVolumeModel.USED_BYTES).hidden().build())
            .column(ColumnSpec.fromField(InstanceVolumeModel.EXCLUSIVE).build())
            .column(ColumnSpec.fromField(InstanceVolumeModel.IN_PLACE).build()).build();
    }

    /** The list's storage area column: the area a folder lives on and its kind. */
    private static final String AREA_COLUMN = "storage_area";

    /** Every registered storage area, by its id: read once per request, whatever the list's size. */
    private static final IdentifierKey<Map<Integer, Row>> AREAS = IdentifierKey.of("hohenheim", "storage_areas");

    /**
     * @return the area a folder lives on as its list cell: its name, the mount point beside it; "the first area" for
     *         a folder whose row names none (its area went with its server)
     */
    static @NonNull Microcopy areaCell(@NonNull Row volume, @NonNull AccessContext access) {
        Integer areaId = volume.get(InstanceVolumeModel.AREA_ID);
        if (areaId == null) {
            return HohenheimMicrocopy.STORAGE_AREA.of("first_area_cell");
        }
        Conduit conduit = access.conduit();
        Map<Integer, Row> areas = conduit == null ? allAreas() : conduit.memo(AREAS, VolumeParts::allAreas);
        Row area = areas.get(areaId);
        if (area == null) {
            return HohenheimMicrocopy.STORAGE_AREA.of("first_area_cell");
        }
        String root = Boolean.TRUE.equals(area.get(StorageAreaModel.VOLUME_ROOT)) ? VolumeBackends.volumeRoot()
            : String.valueOf((Object) area.get(StorageAreaModel.ROOT));
        return HohenheimMicrocopy.STORAGE_AREA.of("area_cell").withArg("name", StorageAreaModel.nameOf(area))
            .withArg("root", root);
    }

    private static @NonNull Map<Integer, Row> allAreas() {
        Map<Integer, Row> areas = new LinkedHashMap<>();
        for (Row area : Models.get(StorageAreaModel.class).find().all()) {
            areas.put(area.get(StorageAreaModel.ID), area);
        }
        return areas;
    }

    /** @return the volume's use as the usage cell: the bar against its size limit, and the amounts in words */
    static @NonNull UsageCell usageCell(@NonNull Row volume) {
        Long used = volume.get(InstanceVolumeModel.USED_BYTES);
        Long quota = volume.get(InstanceVolumeModel.QUOTA_BYTES);
        boolean barred = used != null && quota != null && quota > 0;
        return new UsageCell(barred, barred ? UsageData.percentOf(used, quota) : 0, usageText(volume));
    }

    /**
     * @return the volume's use against its limit as one gauge reading, null while it was never measured or has no
     *         limit, where a bar would have nothing to fill
     */
    static @Nullable UsageData usageData(@NonNull Row volume) {
        Long used = volume.get(InstanceVolumeModel.USED_BYTES);
        Long quota = volume.get(InstanceVolumeModel.QUOTA_BYTES);
        Instant observed = volume.get(InstanceVolumeModel.OBSERVED_AT);
        if (used == null || quota == null || quota <= 0) {
            return null;
        }
        return UsageData.bytes(used, quota, observed == null ? null : observed.toString());
    }

    /** @return "3 GB of 10 GB", "3 GB, no limit", or that it was never measured */
    static @NonNull Microcopy usageText(@NonNull Row volume) {
        return volume.get(InstanceVolumeModel.USED_BYTES) == null
            ? HohenheimMicrocopy.INSTANCE_VOLUME.of("never_measured") : InstanceVolumes.useWords(volume);
    }

    /** A volume's front door: its declaration, then its use and, where it was derived, its directory on the host. */
    private static @NonNull RecordOverview<Row> overview() {
        return RecordOverview.<Row>fields().widgets(VolumeParts::usageWidgets);
    }

    /**
     * The In use card: the gauge against the size limit (it says when it was measured), else the use in words with
     * that moment; then the host directory, the evidence a delete with data removes.
     */
    private static @NonNull WidgetTree usageWidgets(@NonNull Row volume, @NonNull AccessContext access) {
        Conduit conduit = access.conduit();
        List<WidgetInstance> cards = new ArrayList<>();
        UsageData usage = usageData(volume);
        if (usage != null) {
            cards.add(CardWidget.of(HohenheimMicrocopy.INSTANCE_VOLUME.of("usage"),
                new WidgetTree(List.of(AppOverview.gauge(HohenheimMicrocopy.INSTANCE_VOLUME.of("volume_gauge")
                    .withArg("name", String.valueOf((Object) volume.get(InstanceVolumeModel.NAME))), usage)))));
        } else {
            List<WidgetFact> facts = new ArrayList<>();
            facts.add(WidgetFact.of(HohenheimMicrocopy.INSTANCE_VOLUME.of("usage").asString(conduit),
                usageText(volume).asString(conduit)));
            Instant observed = volume.get(InstanceVolumeModel.OBSERVED_AT);
            if (observed != null) {
                facts.add(WidgetFact.instant(HohenheimMicrocopy.HOHENHEIM_FIELD.of("observed_at").asString(conduit),
                    observed.toString()));
            }
            cards.add(CardWidget.ofFacts(HohenheimMicrocopy.INSTANCE_VOLUME.of("usage"), facts));
        }
        Microcopy split = FolderSplits.standing(volume);
        if (split != null) {
            cards.add(CardWidget.ofFacts(HohenheimMicrocopy.INSTANCE_VOLUME.of("split_card"), List.of(
                WidgetFact.of(HohenheimMicrocopy.INSTANCE_VOLUME.of("split_standing").asString(conduit),
                    split.asString(conduit)))));
        }
        String hostPath = volume.get(InstanceVolumeModel.HOST_PATH);
        if (hostPath != null) {
            cards.add(CardWidget.ofFacts(HohenheimMicrocopy.INSTANCE_VOLUME.of("on_host"), List.of(
                WidgetFact.of(HohenheimMicrocopy.HOHENHEIM_FIELD.of("host_path").asString(conduit), hostPath))));
        }
        return new WidgetTree(cards);
    }

    /** A folder of the volume made a volume of its own, the two ways its split ends, and the copies a kept one leaves. */
    private static @NonNull List<PanelAction<Row>> splits() {
        return List.of(
            PanelAction.<Row, Void>placesRun(VolumeOperations.SPLIT, ActionPlacement.ROW).inlineInRow(false)
                .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.INSTANCE_VOLUME.of("split"),
                    HohenheimMicrocopy.INSTANCE_VOLUME.of("split_confirm"), ActionStyle.PRIMARY)).build(),
            PanelAction.<Row, Void>placesRun(VolumeOperations.KEEP_SPLIT, ActionPlacement.ROW).inlineInRow(false)
                .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.INSTANCE_VOLUME.of("split_keep"),
                    HohenheimMicrocopy.INSTANCE_VOLUME.of("split_keep_confirm"), ActionStyle.DESTRUCTIVE)).build(),
            PanelAction.<Row, Void>placesRun(VolumeOperations.UNDO_SPLIT, ActionPlacement.ROW).inlineInRow(false)
                .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.INSTANCE_VOLUME.of("split_undo"),
                    HohenheimMicrocopy.INSTANCE_VOLUME.of("split_undo_confirm"), ActionStyle.DESTRUCTIVE)).build(),
            PanelAction.<Row, Void>placesRun(VolumeOperations.DROP_SPLIT_COPIES, ActionPlacement.ROW).inlineInRow(false)
                .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.INSTANCE_VOLUME.of("split_copies_drop"),
                    HohenheimMicrocopy.INSTANCE_VOLUME.of("split_copies_drop_confirm"), ActionStyle.DESTRUCTIVE))
                .build());
    }

    private static PanelAction<Row> destroy() {
        ConfirmationSpec destroy = ConfirmationSpec.verb(HohenheimMicrocopy.INSTANCE_VOLUME.of("destroy"),
            HohenheimMicrocopy.INSTANCE_VOLUME.of("destroy_confirm"), ActionStyle.DESTRUCTIVE);
        return PanelAction.<Row, Void>places(VolumeOperations.DESTROY, ActionPlacement.ROW,
                (context, result) -> CmsActionResult.refreshWithToast(HohenheimMicrocopy.INSTANCE_VOLUME
                    .of("destroyed_toast")
                    .withArg("name", context.subjects().getFirst().get(InstanceVolumeModel.NAME))))
            .style(ActionStyle.DESTRUCTIVE).inlineInRow(false)
            .confirmation(destroy)
            .dynamicConfirmation(row -> destroy.withBody(HohenheimMicrocopy.INSTANCE_VOLUME
                .of("destroy_confirm_named").withArg("name", row.get(InstanceVolumeModel.NAME)))
                .withTypedConfirmation(row.get(InstanceVolumeModel.NAME))).build();
    }
}
