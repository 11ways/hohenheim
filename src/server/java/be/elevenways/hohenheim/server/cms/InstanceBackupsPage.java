package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.StateLineCell;
import be.elevenways.hohenheim.backup.BorgBackupsLead;
import be.elevenways.hohenheim.instance.AttachedDatabaseBackup;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.server.database.TenantDatabases;
import be.elevenways.hohenheim.server.instance.CopiesRoom;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.ChildList;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.server.page.ChildListSections;
import be.elevenways.zenit.cms.server.panel.PartsLists;
import be.elevenways.zenit.cms.server.panel.PartsReads;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.peer.HeldRow;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.routing.RouteScope;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * The Backups tab: the framework's child list sections of the hosting panel (its /manage twin there) narrowed to this
 * instance -- backups, snapshots and the schedules that make them -- each row relaying its own entry's placed
 * operations, so restore keeps its confirmation and operator-only refusal; then the databases attached to the
 * instance with their last backup, so an operator reads from the app whether all of its data is covered.
 *
 * AIDEV-NOTE: the sections are built per panel (a child list resolves in the panel it is declared on) and embedded
 * here ({@link ChildListSections}), because the databases' line is no child of the instance's backups. An artifact's
 * stored failure text is the daemon's own wording, shown through {@link WithheldFailure}: an operator reads it, a
 * delegate reads that it failed. A backup's data disks and host volumes are columns only where the instance's kind
 * has them.
 *
 * AIDEV-NOTE: a database's last backup is the Databases list's own cell ({@link #LAST_BACKUP_COLUMN}, read through
 * that entry), never a second wording of it; the attached databases load in one read through that entry's scope.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class InstanceBackupsPage implements RecordTab.Rendered<Row> {

    /** The artifact sections' stored-failure column, drawn only in this tab. */
    static final String FAILURE_COLUMN = "failure";

    /**
     * The Databases list's last-backup column.
     *
     * AIDEV-NOTE: DatabaseParts.LAST_BACKUP_COLUMN spelled again because that constant is private; the read below
     * fails loudly when the entry lacks it, so a rename cannot leave this tab silently empty.
     */
    static final String LAST_BACKUP_COLUMN = "last_backup";

    /** The backups the tab shows before its link to the older ones (FO144 4a draws eight). */
    static final int BACKUPS_SHOWN = 8;

    private final @NonNull ChildList<Row> sections;

    /** @param operator whether the tab is the operator's, which names the backup target in use and links to its choice */
    InstanceBackupsPage(boolean operator) {
        ChildList<Row> tab = ChildList.<Row>sections(HohenheimSlugs.Tab.BACKUPS,
                HohenheimMicrocopy.INSTANCE.of("backups"),
                HohenheimSlugs.INSTANCE_BACKUPS, HohenheimSlugs.INSTANCE_SNAPSHOTS, HohenheimSlugs.INSTANCE_SCHEDULES)
            .icon(Icon.of("box-archive"))
            .hide(HohenheimSlugs.INSTANCE_BACKUPS, InstanceBackupModel.INSTANCE_ID.getName())
            .hide(HohenheimSlugs.INSTANCE_SNAPSHOTS, InstanceSnapshotModel.INSTANCE_ID.getName())
            .hide(HohenheimSlugs.INSTANCE_SCHEDULES, RecordScheduleModel.RECORD_ID.getName())
            // A container's backups carry no data disks; a kind that mounts no folders draws no host volumes column.
            .hideWhen(HohenheimSlugs.INSTANCE_BACKUPS, (instance, access) -> !InstanceDevicesPage.attachesDevices(
                instance), InstanceBackupParts.DATA_DISKS_COLUMN)
            .hideWhen(HohenheimSlugs.INSTANCE_BACKUPS, (instance, access) -> !VolumeParts.mountsVolumes(instance),
                InstanceBackupParts.HOST_VOLUMES_COLUMN)
            // An empty section offers its making action instead of a dead end ("No backups yet" with Back up now), the
            // background run of InstanceActions' Back up now; it is the tab's one loud button (FO144 4a), as primary on
            // the Borg lead line as in the backups' card header, and plain in the app's band menu.
            .parentActions(HohenheimSlugs.INSTANCE_BACKUPS, InstanceOperations.BACK_UP_NOW.id())
            .leadingParentAction(HohenheimSlugs.INSTANCE_BACKUPS, InstanceOperations.BACK_UP_NOW.id())
            .parentActions(HohenheimSlugs.INSTANCE_SNAPSHOTS, InstanceOperations.SNAPSHOT.id())
            // Newest first, eight of them, the rest is older: its link says how many (FO144 4a, 4c, "Show the 13 older
            // ones").
            .showAll(HohenheimSlugs.INSTANCE_BACKUPS, HohenheimMicrocopy.INSTANCE_BACKUP.of("backups_show_older"))
            .pageSize(HohenheimSlugs.INSTANCE_BACKUPS, BACKUPS_SHOWN)
            .column(HohenheimSlugs.INSTANCE_BACKUPS, SubjectType.record(InstanceBackupModel.REF), failureColumn(),
                (backup, request) -> WithheldFailure.of(request.conduit()).shown(backup.get(InstanceBackupModel.ERROR)))
            // A Borg repository's backups read as FO144 4a draws them, in the backups part's own columns
            // (InstanceBackupParts): its generic when and status give way to them, the others to its. A failure is
            // said under the backup's date there (BorgBackupsTab.mark), never as a column of "No error".
            .hideWhen(HohenheimSlugs.INSTANCE_BACKUPS, (instance, access) -> !BorgBackupsTab.goesToBorg(instance),
                BorgBackupsTab.COLUMNS)
            .hideWhen(HohenheimSlugs.INSTANCE_BACKUPS, (instance, access) -> BorgBackupsTab.goesToBorg(instance),
                InstanceBackupModel.CREATED_AT.getName(), InstanceBackupModel.STATUS.getName(),
                InstanceBackupParts.HOST_VOLUMES_COLUMN, FAILURE_COLUMN)
            .column(HohenheimSlugs.INSTANCE_SNAPSHOTS, SubjectType.record(InstanceSnapshotModel.REF),
                failureColumn(), (snapshot, request) -> WithheldFailure.of(request.conduit())
                    .shown(snapshot.get(InstanceSnapshotModel.ERROR)))
            // A linked server's workload opens it too: its backups and snapshots sections list the ones that server
            // keeps of it (InstanceBackupParts' and InstanceSnapshotParts' held records), each restoring in place
            // there. Its schedules are core's record schedules, no kind a master keeps (SharedKindsDriftTest), so that
            // section is not drawn for it.
            .servingHeld();
        this.sections = operator ? tab.headerLink(HohenheimSlugs.INSTANCE_BACKUPS, backupTargetLink()) : tab;
    }

    @Override public @NonNull Identifier id() { return HohenheimIds.id("instance_backups"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.INSTANCE.of("backups"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.BACKUPS; }
    @Override public @NonNull Icon icon() { return Icon.of("box-archive"); }

    /** An app that runs nothing is no workload these backups copy: what it holds is said on its own page. */
    @Override
    public boolean visibleFor(@NonNull Row app, @NonNull AccessContext access) {
        return !InstanceKinds.runsNothing(app);
    }

    /** A linked server's workload opens it too: the backups that server keeps of it ({@link ChildList#servingHeld}). */
    @Override
    public boolean servesHeld() {
        return true;
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row instance) {
        Conduit conduit = request.conduit();
        Map<String, Object> vars = new HashMap<>();
        vars.put("title", instance.get(InstanceModel.NAME));
        // A linked server's workload is its kept record: its id names another server's instance here, so neither its
        // attached databases nor its backup target are read of this server (its Databases tab lists the kept ones).
        boolean held = instance instanceof HeldRow;
        vars.put("sections", ChildListSections.embedded(request,
            CmsSupport.rowEntry(request.panel(), HohenheimSlugs.INSTANCES), instance, this.sections));
        vars.put("panelSlug", request.panelSlug());
        vars.put("databasesAfter", HohenheimSlugs.INSTANCE_BACKUPS);
        vars.put("databases", held ? List.of() : attachedDatabases(request, instance.get(InstanceModel.ID)));
        // A Borg repository's backups say where they go and what it keeps above the list themselves (FO144 4a).
        BorgBackupsLead borg = held ? null : BorgBackupsTab.lead(instance, request.panelSlug(), request.access());
        vars.put("borg", borg);
        vars.put("leads", Map.of(
            HohenheimSlugs.INSTANCE_BACKUPS, borg != null ? "" : lead(conduit, "backups_lead"),
            HohenheimSlugs.INSTANCE_SNAPSHOTS, copiesLead(conduit, held ? null : instance.get(InstanceModel.ID)),
            HohenheimSlugs.INSTANCE_SCHEDULES, lead(conduit, "schedules_lead")));
        vars.put("noTarget", !held && !InstanceBackups.hasTarget(instance));
        vars.put("head", recordHead(conduit));
        return new RenderTemplateResult(HohenheimTemplateIds.INSTANCE_BACKUPS, vars);
    }

    /** @return what a snapshot is for, and what the app's copies from before releases hold among them, until when */
    private static @NonNull String copiesLead(@NonNull Conduit conduit, @Nullable Integer app) {
        Microcopy copies = app == null ? null : CopiesRoom.pageWords(app);
        return lead(conduit, "snapshots_lead") + (copies == null ? ""
            : " " + copies.resolve(conduit.getLocales(), conduit.getMessageResolver()));
    }

    private static @NonNull String lead(@NonNull Conduit conduit, @NonNull String key) {
        return HohenheimMicrocopy.INSTANCE_BACKUP.of(key).resolve(conduit.getLocales(), conduit.getMessageResolver());
    }

    /**
     * Every database attached to the instance with its last backup, as the Databases list of the hosting panel draws
     * it, in one read of the attachments and one of the databases through that list's own entry and scope.
     *
     * @return empty where this panel lists no databases, or none is attached
     */
    public static @NonNull List<AttachedDatabaseBackup> attachedDatabases(@NonNull PanelRequest request,
                                                                          @Nullable Integer instanceId) {
        AccessContext access = request.access();
        PanelResource<Row> databases = CmsSupport.admittedRowEntry(request.panel(), HohenheimSlugs.DATABASES, access);
        if (databases == null || instanceId == null) {
            return List.of();
        }
        List<Object> ids = new ArrayList<>();
        for (Row link : Models.get(InstanceDatabaseModel.class).findByInstanceId(instanceId)) {
            ids.add(link.get(InstanceDatabaseModel.DATABASE_ID));
        }
        if (ids.isEmpty()) {
            return List.of();
        }
        ColumnSpec lastBackup = Objects.requireNonNull(PartsLists.<Row>tableSpec(databases).column(LAST_BACKUP_COLUMN),
            () -> "the " + HohenheimSlugs.DATABASES + " list draws no " + LAST_BACKUP_COLUMN + " column");
        List<AttachedDatabaseBackup> lines = new ArrayList<>();
        List<Row> loaded = PartsReads.<Row>loadRows(request, databases, ids, access);
        Function<Row, @Nullable String> names = TenantDatabases.shownNamesOf(loaded);
        for (Row database : loaded) {
            Object cell = PartsReads.cellValue(request, databases, null, database, lastBackup);
            lines.add(new AttachedDatabaseBackup(String.valueOf(names.apply(database)),
                CmsRoutes.open(request.panelSlug(), HohenheimSlugs.DATABASES, database.get(DatabaseModel.ID)).toUrl(),
                cell instanceof StateLineCell state ? state : null));
        }
        return List.copyOf(lines);
    }

    /**
     * The backups section's header link: the target this instance's backups go to, or the offer to choose one, both
     * leading to the Configuration where its Backups section holds the choice.
     */
    private static @NonNull PanelAction<Row> backupTargetLink() {
        return PanelAction.<Row>link(HohenheimIds.id("instance_backup_target"), ActionPlacement.HEADER)
            .label(HohenheimMicrocopy.INSTANCE.of("backup_target_choose"))
            .dynamicLabel(instance -> {
                // Its own storage, else the installation's default, said as such: both are where backups go now.
                InstanceBackups.Target target = InstanceBackups.targetOf(instance);
                if (target == null) {
                    return HohenheimMicrocopy.INSTANCE.of("backup_target_choose");
                }
                Microcopy goTo = HohenheimMicrocopy.INSTANCE.of("backups_go_to");
                return target.byDefault() ? goTo.withArg("target", HohenheimMicrocopy.INSTANCE
                    .of("backup_target_default").withArg("target", target.name())) : goTo.withArg("target", target.name());
            })
            // A Borg repository's tab says where its backups go in its lead (FO144 4a), never a second time here.
            .shownWhen((instance, access) -> !BorgBackupsTab.goesToBorg(instance))
            .icon(Icon.of("box-archive"))
            .route((instance, request) -> CmsRoutes.detail(request.panelSlug(), HohenheimSlugs.INSTANCES,
                instance.get(InstanceModel.ID)))
            .build();
    }

    /** The column an artifact's stored failure reads in, saying there is none while it has none. */
    private static @NonNull ColumnSpec failureColumn() {
        return ColumnSpec.virtual(FAILURE_COLUMN, HohenheimMicrocopy.INSTANCE_ARTIFACTS.of("failure"))
            .absent(HohenheimMicrocopy.INSTANCE_ARTIFACTS.of("failure_none"))
            .build();
    }

    /**
     * A linked server's artifact's stored failure as this panel may show it: that server's own words, as its own
     * Backups tab shows them, never "No error" for one that failed.
     *
     * @return null for an artifact that stored none, or off a page render
     */
    static @Nullable String heldFailure(@Nullable String error) {
        Conduit conduit = RouteScope.currentConduit();
        String shown = conduit == null ? "" : WithheldFailure.of(conduit).shown(error);
        return shown.isEmpty() ? null : shown;
    }
}
