package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceBackupOperations;
import be.elevenways.hohenheim.instance.InstanceBackupOperations.Restored;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.WriteOnceFolders;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.data.DataItem;
import be.elevenways.zenit.common.data.RecordSource;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolver;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.server.panel.PartsReads;
import be.elevenways.zenit.common.edit.FieldLabels;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.zenit.widget.common.WidgetInstance;
import be.elevenways.zenit.widget.common.data.UsageData;
import be.elevenways.zenit.widget.common.data.WidgetBadge;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.HeldRecords;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.resource.ResourceParent;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.edit.RelationPick;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.widget.common.WidgetTree;
import be.elevenways.zenit.widget.common.builtin.CardWidget;
import be.elevenways.zenit.widget.common.data.WidgetFact;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * The backup entries from shared parts: the operator's on /admin and the tenant's on /manage. Backups are born from
 * the instance's backup action or the nightly task, restored to a new instance or in place, and deleted here.
 *
 * AIDEV-NOTE: both twins place the SAME two restores, both background runs (InstanceBackupOperations): restore-to-new
 * is creative (the source keeps running), so it confirms without the typed phrase, while restore-in-place replaces
 * the instance's data and confirms destructively, naming the fresh backup it takes first. Who may run each is the
 * operation's authorizer and the service's own gates, never the placement.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public final class InstanceBackupParts {

    /** The virtual columns naming the data disks and the host volumes a backup carries; also their copy keys. */
    public static final String DATA_DISKS_COLUMN = "data_disks";
    public static final String HOST_VOLUMES_COLUMN = "host_volumes";

    private InstanceBackupParts() {
    }

    /**
     * The operator's backups: every backup, both restores on a complete one, and the history tab.
     *
     * AIDEV-NOTE: a backup OUTLIVES its instance here (ResourceParent.survivingArchive): restoring a backup of a
     * deleted instance onto another host is the recovery restore-to-new exists for, so a trashed instance never makes
     * its backups read-only on the operator's surface. The tenant twin keeps the plain parent: what a tenant may do
     * with the backups of an instance it deleted is the operator's call.
     */
    public static @NonNull PanelResource<Row> admin() {
        return base(HohenheimIds.id("instance_backup"), instanceParent().survivingArchive(), HELD)
            .actions(rowActions())
            .tabs(ResourceTabs.<Row>of(List.of(overview(), InstanceFilesPage.onBackups())).withHistory()
                .withContributions())
            .build();
    }

    /**
     * The backups of every server this one manages, as each keeps them: each drawn from its kept values alone, its
     * instance a relation the framework titles from the workloads kept of that server; its restore in place runs on
     * that server (it runs where its subject lives), as that server tells each offers it. Why one failed is that
     * server's own text, kept with it and read on the Backups tab as that server's own tab reads it.
     */
    private static final HeldRecords<Row> HELD = ClusterLists.declareRows(HohenheimIds.id("instance_backup"),
            access -> List.copyOf(ClusterLists.rows(Models.get(InstanceBackupModel.class),
                InstanceBackupModel.MODEL_ID)),
            "held_band_backups", "list_backup_count")
        .cells(InstanceBackupParts::heldCell)
        .actsOnHeld()
        .build();

    /** @return a held backup's cell: what it carries from its kept values, else its own value */
    private static @Nullable Object heldCell(@NonNull Row backup, @NonNull ColumnSpec column) {
        return switch (column.name()) {
            case DATA_DISKS_COLUMN -> dataDisksText(backup);
            case HOST_VOLUMES_COLUMN -> hostVolumesText(backup);
            case InstanceBackupsPage.FAILURE_COLUMN -> InstanceBackupsPage.heldFailure(
                backup.get(InstanceBackupModel.ERROR));
            default -> column.source() == null ? null : backup.get(column.source().getName());
        };
    }

    /**
     * The tenant's backups: those of instances it holds {@code backups} on, through the walk's tri-state (an id set
     * cannot express a whole-model row). The overview and the contributed tabs only: the admin history stays off the
     * delegated surface, which also 404s its routes.
     */
    public static @NonNull PanelResource<Row> manage() {
        return ManageTwin.reached(base(ManageTwin.id("instance_backup"), instanceParent(), null)
                .actions(rowActions()),
                TenantScopes.INSTANCE_BACKUPS, ResourceTabs.<Row>of(List.of(overview(), InstanceFilesPage.onBackups()))
                    .withContributions())
            .build();
    }

    /**
     * A backup's front door, which is also its read-only view (no Details tab beside it): its archive key as the page's
     * field, then what it is (status, the instance, size, where it went, its checksum) and what it carries.
     */
    private static @NonNull RecordOverview<Row> overview() {
        return RecordOverview.<Row>fields().widgets(InstanceBackupParts::widgets);
    }

    private static @NonNull WidgetTree widgets(@NonNull Row backup, @NonNull AccessContext access) {
        List<WidgetInstance> cards = new ArrayList<>();
        cards.add(CardWidget.ofFacts(HohenheimMicrocopy.INSTANCE_BACKUP.of("details"), details(backup, access)));
        WidgetInstance contents = contents(backup, access.conduit());
        if (contents != null) {
            cards.add(contents);
        }
        return new WidgetTree(cards);
    }

    /**
     * Status, the instance (its page, for a reader who may open it), size, the target it went to, the checksum read
     * back from that target, when it was taken and, while it failed, why; the archive key is the page's own field.
     */
    private static @NonNull List<WidgetFact> details(@NonNull Row backup, @NonNull AccessContext access) {
        Conduit conduit = access.conduit();
        LocaleChain locales = conduit.getLocales();
        MessageResolver resolver = conduit.getMessageResolver();
        Panel panel = PanelRegistry.getBySlug(CmsSupport.panelSlug(conduit));
        List<WidgetFact> facts = new ArrayList<>();
        Object status = backup.get(InstanceBackupModel.STATUS);
        if (status != null) {
            facts.add(WidgetFact.badge(label(InstanceBackupModel.STATUS, conduit),
                WidgetBadge.of(InstanceBackupModel.STATUS, status, locales, resolver)));
        }
        WidgetFact instance = reference(label(InstanceBackupModel.INSTANCE_ID, conduit),
            InstanceBackupModel.INSTANCE_ID,
            InstanceModel.MODEL_ID, backup.get(InstanceBackupModel.INSTANCE_ID), panel, access);
        if (instance != null) {
            facts.add(instance);
        }
        Long size = backup.get(InstanceBackupModel.SIZE_BYTES);
        if (size != null) {
            facts.add(WidgetFact.of(label(InstanceBackupModel.SIZE_BYTES, conduit),
                UsageData.sizeOf(size).resolve(locales, resolver)));
        }
        WidgetFact target = reference(label(InstanceBackupModel.TARGET_ID, conduit), InstanceBackupModel.TARGET_ID,
            BackupTargetModel.MODEL_ID, backup.get(InstanceBackupModel.TARGET_ID), panel, access);
        if (target != null) {
            facts.add(target);
        }
        String checksum = backup.get(InstanceBackupModel.SHA256);
        if (checksum != null && !checksum.isBlank()) {
            facts.add(WidgetFact.of(label(InstanceBackupModel.SHA256, conduit), checksum));
        }
        Instant taken = backup.get(InstanceBackupModel.CREATED_AT);
        if (taken != null) {
            facts.add(WidgetFact.instant(label(InstanceBackupModel.CREATED_AT, conduit), taken.toString()));
        }
        String failure = WithheldFailure.of(conduit).shown(backup.get(InstanceBackupModel.ERROR));
        if (!failure.isEmpty()) {
            facts.add(WidgetFact.of(HohenheimMicrocopy.INSTANCE_ARTIFACTS.of("failure").resolve(locales, resolver),
                failure));
        }
        return facts;
    }

    /**
     * A fact naming the record a stored reference holds, read as the record pickers read one (both archived lanes,
     * a trashed record marked deleted) and linked to its page for a reader the panel lets open it.
     *
     * @return null for no reference, or a record this reader may not read, which is never named
     */
    private static @Nullable WidgetFact reference(@NonNull String label, @NonNull Field<?, ?> field,
                                                  @NonNull Identifier modelId, @Nullable Integer id,
                                                  @Nullable Panel panel, @NonNull AccessContext access) {
        if (id == null) {
            return null;
        }
        RecordSource<?> source = RelationPick.of(field, modelId).build().requireSource();
        LocaleChain locales = access.conduit().getLocales();
        Row row = source.resolveReferencedRow(id, locales, access);
        if (row == null) {
            return null;
        }
        DataItem item = source.referenceItem(row, locales, access);
        String title = item.title() != null ? item.title() : "#" + id;
        RouteTarget open = panel == null ? null : PartsReads.openRoute(panel, modelId, id, access);
        return open != null ? WidgetFact.link(label, title, open.toUrl()) : WidgetFact.of(label, title);
    }

    private static @NonNull String label(@NonNull Field<?, ?> field, @NonNull Conduit conduit) {
        return FieldLabels.labelFor(field).asString(conduit);
    }

    /**
     * The contents card (its data disks, its host volumes, its folders whose files never change), null for a backup
     * that carries nothing beside the instance itself. A card of its own, so it sits in the overview's column the way
     * the fields card does, never as a bare fact list under it.
     */
    private static @Nullable WidgetInstance contents(@NonNull Row backup, @NonNull Conduit conduit) {
        List<WidgetFact> facts = new ArrayList<>();
        // A guest held whole says what it holds, its data disks among it; another backup names its data disks alone.
        Microcopy held = InstanceBackups.heldWords(backup);
        if (held != null) {
            facts.add(WidgetFact.of(HohenheimMicrocopy.INSTANCE_BACKUP.of("backup_holds_fact")
                .resolve(conduit.getLocales(), conduit.getMessageResolver()),
                held.resolve(conduit.getLocales(), conduit.getMessageResolver())));
        }
        String disks = held != null ? null : dataDisksText(backup);
        if (disks != null) {
            facts.add(WidgetFact.of(HohenheimMicrocopy.INSTANCE_BACKUP.of(DATA_DISKS_COLUMN)
                .resolve(conduit.getLocales(), conduit.getMessageResolver()), disks));
        }
        String hostVolumes = hostVolumesText(backup);
        if (hostVolumes != null) {
            facts.add(WidgetFact.of(HohenheimMicrocopy.INSTANCE_BACKUP.of(HOST_VOLUMES_COLUMN)
                .resolve(conduit.getLocales(), conduit.getMessageResolver()), hostVolumes));
        }
        for (Microcopy folder : WriteOnceFolders.heldWords(backup)) {
            facts.add(WidgetFact.of(HohenheimMicrocopy.INSTANCE_BACKUP.of("backup_write_once_fact")
                .resolve(conduit.getLocales(), conduit.getMessageResolver()),
                folder.resolve(conduit.getLocales(), conduit.getMessageResolver())));
        }
        List<String> notKept = InstanceBackupModel.notKeptOf(backup);
        if (!notKept.isEmpty()) {
            facts.add(WidgetFact.of(HohenheimMicrocopy.INSTANCE_BACKUP.of("backup_not_kept_fact")
                .resolve(conduit.getLocales(), conduit.getMessageResolver()), HohenheimMicrocopy.INSTANCE_BACKUP
                .of("backup_not_kept").withArg("names", String.join(", ", notKept))
                .resolve(conduit.getLocales(), conduit.getMessageResolver())));
        }
        if (facts.isEmpty()) {
            return null;
        }
        return CardWidget.ofFacts(HohenheimMicrocopy.INSTANCE_BACKUP.of("backup_contents"), facts);
    }

    /**
     * The data disks a backup carries as one line, the row's column and the page's fact alike.
     *
     * @return the device names joined, null for none
     */
    static @Nullable String dataDisksText(@NonNull Row backup) {
        List<String> disks = InstanceBackupModel.dataDisksOf(backup);
        return disks.isEmpty() ? null : String.join(", ", disks);
    }

    /**
     * The host volumes a backup carries as one line, the row's column and the page's fact alike.
     *
     * @return the volume names joined, null for none
     */
    static @Nullable String hostVolumesText(@NonNull Row backup) {
        List<String> volumes = InstanceBackupModel.hostVolumesOf(backup);
        return volumes.isEmpty() ? null : String.join(", ", volumes);
    }

    /** A backup belongs to its instance: listed in the instance's Backups tab, its record page leads back there. */
    private static @NonNull ResourceParent<Row> instanceParent() {
        return ResourceParent.of(HohenheimSlugs.INSTANCES, InstanceBackupModel.INSTANCE_ID)
            .tab(HohenheimSlugs.Tab.BACKUPS);
    }

    /** The instance backup ledger's list shape, beside the database dumps' (BackupLedgerList). */
    private static final BackupLedgerList LEDGER_LIST = new BackupLedgerList(InstanceBackupOperations.BACKUP,
        HohenheimSlugs.INSTANCE_BACKUPS, HohenheimMicrocopy.INSTANCE_BACKUP.of("plural"),
        HohenheimMicrocopy.INSTANCE_BACKUP.of("singular"), 17, InstanceBackupModel::title,
        InstanceBackupOperations.DELETE_BACKUP, InstanceBackupModel.CREATED_AT, InstanceBackupModel.STATUS,
        InstanceBackupModel.SIZE_BYTES, InstanceBackupModel.TARGET_ID, InstanceBackupModel.REMOTE_KEY,
        HohenheimMicrocopy.INSTANCE_BACKUP.of("restore"));

    /**
     * The parts both twins share: identity, list, title and the delete that removes the artifact too.
     *
     * AIDEV-NOTE: whether its data disks or its host volumes apply is the instance kind's fact, which the Backups tab
     * reads (InstanceBackupsPage); the target waits behind the picker. The instance is named, linked, on the
     * overview's details card, never in the title.
     */
    private static PanelResource.@NonNull Builder<Row> base(@NonNull Identifier id,
                                                            @NonNull ResourceParent<Row> parent,
                                                            @Nullable HeldRecords<Row> held) {
        ColumnSpec dataDisks = ColumnSpec.virtual(DATA_DISKS_COLUMN,
                HohenheimMicrocopy.INSTANCE_BACKUP.of(DATA_DISKS_COLUMN))
            .absent(HohenheimMicrocopy.INSTANCE_BACKUP.of("data_disks_none")).build();
        ColumnSpec hostVolumes = ColumnSpec.virtual(HOST_VOLUMES_COLUMN,
                HohenheimMicrocopy.INSTANCE_BACKUP.of(HOST_VOLUMES_COLUMN))
            .absent(HohenheimMicrocopy.INSTANCE_BACKUP.of("host_volumes_none")).build();
        ColumnSpec instance = ColumnSpec.fromField(InstanceBackupModel.INSTANCE_ID)
            .relation(RelationPick.of(InstanceBackupModel.INSTANCE_ID, InstanceModel.MODEL_ID).build()).build();
        // A Borg repository's backups' own columns (FO144 4a); the Backups tab draws them for such an app alone.
        ColumnSpec borgBackup = BorgBackupsTab.backupColumn();
        ColumnSpec borgMark = BorgBackupsTab.markColumn();
        ColumnSpec borgData = BorgBackupsTab.dataColumn();
        ColumnSpec borgAdded = BorgBackupsTab.addedColumn();
        ColumnSpec borgMeanwhile = BorgBackupsTab.meanwhileColumn();
        ColumnSpec borgMadeBy = BorgBackupsTab.madeByColumn();
        return LEDGER_LIST.resource(id, parent, List.of(dataDisks, hostVolumes, instance, borgBackup, borgMark,
                borgData, borgAdded, borgMeanwhile, borgMadeBy), false, List.of(),
            list -> ClusterLists.listing(list.computed(dataDisks, (backup, request) -> dataDisksText(backup))
                .computed(hostVolumes, (backup, request) -> hostVolumesText(backup))
                .computed(borgBackup, (backup, request) -> BorgBackupsTab.when(backup))
                .computed(borgMark, (backup, request) -> BorgBackupsTab.mark(backup, request.access()))
                .computed(borgData, (backup, request) -> backup.get(InstanceBackupModel.SIZE_BYTES))
                .computed(borgAdded, (backup, request) -> BorgBackupsTab.added(backup))
                .computed(borgMeanwhile, (backup, request) -> BorgBackupsTab.meanwhile(backup, request.access()))
                .computed(borgMadeBy, (backup, request) -> BorgBackupsTab.madeBy(backup, request.access())), held))
            // Made by names its people once per page, however many made the rows; the record's own read stays above.
            .reads(ResourceReads.rows().title(LEDGER_LIST.title()).pageBatch(BorgBackupsTab::madeByCells));
    }

    /**
     * Both restores, in the order the row's Restore button offers them (board FO144 4a): over the app first, then
     * into a new one; both in the ledger's restore group (BackupLedgerList.RESTORES), never in the menu's tail, and
     * dead with the storage's reason while its repository does not answer (4c).
     */
    private static @NonNull List<PanelAction<Row>> restores() {
        return List.of(restoreInPlace(), restoreToNew());
    }

    /** @return per backup row, why it cannot be restored while its storage's repository does not answer, else null */
    private static @NonNull Function<Row, @Nullable Microcopy> silentStorage(@NonNull List<Row> backups) {
        Map<Integer, Microcopy> silent = BorgBackups.silentAmong(backups.stream()
            .map(backup -> backup.get(InstanceBackupModel.TARGET_ID)).filter(Objects::nonNull).toList());
        return backup -> {
            Integer target = backup.get(InstanceBackupModel.TARGET_ID);
            return target == null ? null : silent.get(target);
        };
    }

    /**
     * Restore-to-new, offered on a complete backup: a run whose page leads to the NEW instance, its finished step
     * naming it and whatever could not be brought back, at the moment the person is looking. A bare "restored as #N"
     * over a record missing its template, variables or config files is the silent degradation the manifest inventory
     * exists to end.
     */
    private static @NonNull PanelAction<Row> restoreToNew() {
        Microcopy verb = HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_new");
        ConfirmationSpec confirm = ConfirmationSpec.verb(verb, HohenheimMicrocopy.INSTANCE_BACKUP.of(
            "restore_new_confirm"), ActionStyle.DEFAULT);
        return PanelAction.<Row, Restored>placesRun(InstanceBackupOperations.RESTORE_BACKUP, ActionPlacement.ROW)
            .label(verb)
            .icon(Icon.of("clone"))
            // A rare verb in a list read by when and how each backup went: in the row's menu, so a phone keeps the
            // created and status columns beside a narrow actions column; the record's band still draws it inline.
            .inlineInRow(false)
            // A path of a Borg backup put back as a copy is the backup's Files tab's (BackupFilesTab): never asked here.
            .fixed((backup, request) -> Collections.singletonMap(InstanceBackupOperations.RESTORE_PATH.name(), null))
            .menuGroup(BackupLedgerList.RESTORES)
            .disabledWhenAmong((rows, access) -> silentStorage(rows))
            .confirmation(confirm)
            // An application's backup says what the new app gets and what it does not, its databases above all.
            .dynamicConfirmation(backup -> {
                Microcopy words = InstanceBackups.restoreToNewWords(backup);
                return words == null ? confirm : confirm.withBody(words);
            })
            .build();
    }

    /**
     * Restore in place: destructive, its confirmation naming the instance and the fresh backup taken first, and for an
     * app's backup carrying its folders, that those alone are put back. Its dialog asks Everything or one kept folder
     * (the operation's drawn step, board FO144 4b), never the path the tool and the Files tab give, and is worded
     * "Restore over" the app the backup names.
     */
    private static @NonNull PanelAction<Row> restoreInPlace() {
        Microcopy verb = HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_in_place");
        ConfirmationSpec confirm = ConfirmationSpec.verb(verb,
            HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_in_place_confirm_generic"), ActionStyle.DESTRUCTIVE);
        return PanelAction.<Row, Integer>placesRun(InstanceBackupOperations.RESTORE_BACKUP_IN_PLACE,
                ActionPlacement.ROW)
            .label(HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_over"))
            .dynamicLabel(InstanceBackupParts::restoreOver)
            .icon(Icon.of("clock-rotate-left"))
            .style(ActionStyle.DESTRUCTIVE)
            .inlineInRow(false)
            // Beside its sibling in the row's Restore button; its confirmation still warns of the replace.
            .inDestructiveTail(false)
            .menuGroup(BackupLedgerList.RESTORES)
            .disabledWhenAmong((rows, access) -> silentStorage(rows))
            // The path is the tool's and the Files tab's spelling: this dialog asks the folder in its place.
            .fixed((backup, request) -> Collections.singletonMap(InstanceBackupOperations.RESTORE_FOLDER.name(), null))
            .confirmation(confirm)
            .dynamicConfirmation(backup -> {
                Microcopy app = InstanceBackups.restoreInPlaceWords(backup);
                return ConfirmationSpec.verb(restoreOver(backup), app != null ? app
                    : HohenheimMicrocopy.INSTANCE_BACKUP.of(InstanceBackupModel.foldersOf(backup).isEmpty()
                        ? "restore_in_place_confirm" : "restore_in_place_confirm_folders")
                    .withArg("at", InstanceBackupModel.title(backup)), ActionStyle.DESTRUCTIVE);
            })
            .build();
    }

    /**
     * @return "Restore over MC Heliodor": the app by the name its backup recorded, read off the row so a page of rows
     *         reads nothing more; "Restore over the app" for a backup that recorded none
     */
    private static @NonNull Microcopy restoreOver(@NonNull Row backup) {
        Object name = RawValues.map((Object) backup.get(InstanceBackupModel.SUMMARY)).get("name");
        return name instanceof String app && !app.isBlank()
            ? HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_over_app").withArg("app", app)
            : HohenheimMicrocopy.INSTANCE_BACKUP.of("restore_over");
    }

    /** Browse before both restores (board FO144 4d), on every row the restores stand on. */
    private static @NonNull List<PanelAction<Row>> rowActions() {
        List<PanelAction<Row>> actions = new ArrayList<>();
        actions.add(browse());
        actions.addAll(restores());
        return actions;
    }

    /**
     * Browse (board FO144 4d): the backup's Files tab, read only, on a complete backup in a Borg repository for a
     * reader of its app's files; the tab asks the same (BackupFilesTab.visibleFor).
     */
    private static @NonNull PanelAction<Row> browse() {
        return PanelAction.<Row>link(HohenheimIds.id("browse_backup"), ActionPlacement.ROW)
            .label(HohenheimMicrocopy.INSTANCE_FILES.of("borg_files_browse"))
            .icon(Icon.of("folder-open"))
            .route((backup, request) -> CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.INSTANCE_BACKUPS,
                backup.get(InstanceBackupModel.ID), HohenheimSlugs.Tab.FILES))
            .shownWhen(BackupFilesTab::visibleFor)
            .build();
    }
}
