package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimParams;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.backup.BackupFilesTrail;
import be.elevenways.hohenheim.backup.BackupFilesView;
import be.elevenways.hohenheim.instance.InstanceBackupOperations;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.backup.borg.BorgBackupTree;
import be.elevenways.hohenheim.server.backup.borg.BorgLists;
import be.elevenways.hohenheim.server.backup.borg.BorgRestores;
import be.elevenways.hohenheim.server.backup.borg.BorgRuns;
import be.elevenways.hohenheim.server.files.FileRoot;
import be.elevenways.hohenheim.server.files.InstanceFiles;
import be.elevenways.hohenheim.server.instance.BackupPathRestores;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.Wording;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.action.ActionState;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.common.render.panel.RecordHeadState;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.routing.MalformedQuery;
import be.elevenways.zenit.common.routing.Endpoint;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.http.RedirectResult;
import be.elevenways.zenit.server.http.ReturnTarget;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A Borg backup's Files tab (board FO144 4d to 4f), the backup placement of {@link InstanceFilesPage}: the backup's
 * folders, one directory of its read list with each entry's size and when it was modified, a row's menu (Open,
 * Download, Restore this here, Restore as a copy), the list's line; while the list is read the line of 4f, and when
 * its read failed the alert and Read the list again.
 *
 * AIDEV-NOTE: a backup of an app is browsed UNDER that app's Backups tab ({@link UnderApp}: the app's head, Backups
 * marked, the trail Backups / its time), as the board draws it; the backup's own Files tab sends there and stays the
 * action lane both restores post to, and the page of a backup no app holds (a found archive). It reads the list
 * through the file manager ({@link InstanceFiles}, FileRoot.Backup), which asks backups and files.read on the
 * backup's app at every read (ruling B5). Both restores are the backup's own placed operations (restore_backup_in_place
 * and restore_backup with a path), drawn per entry with the entry as their path; the dialog's words name the entry,
 * so the page draws each offered press under its own confirmation. A reader the page lists is stopped through the
 * Files tab's action lane (BackupFileActions), which asks backups on that reader's own app.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
final class BackupFilesTab {

    /** The restore input's path, which each drawn press fixes to its entry. */
    private static final String PATH = InstanceBackupOperations.RESTORE_PATH.name();

    /** Restore this here (board FO144 4e): a fresh backup first, the path fetched beside, then swapped. */
    static final PanelAction<Row> RESTORE_HERE = PanelAction.<Row, Integer>placesRun(
            InstanceBackupOperations.RESTORE_BACKUP_IN_PLACE, ActionPlacement.ROW)
        .label(words("borg_files_restore_here"))
        // The board's menu (4e) draws no line under it; the operation's own describes a whole backup's restore.
        .undescribed()
        .icon(Icon.of("clock-rotate-left"))
        .perItem(InstanceBackupOperations.RESTORE_FOLDER.name())
        .confirmation(ConfirmationSpec.of(words("borg_files_restore_here"), words("borg_files_restore_here"),
            words("borg_files_restore_here_generic"), ActionStyle.DEFAULT))
        .finishedRunOpens(Row.class, backup -> HohenheimSlugs.Tab.FILES)
        .build();

    /** Restore as a copy (board FO144 4e): beside the present one, the backup's time in its name. */
    static final PanelAction<Row> RESTORE_COPY = PanelAction.<Row, InstanceBackupOperations.Restored>placesRun(
            InstanceBackupOperations.RESTORE_BACKUP, ActionPlacement.ROW)
        .label(words("borg_files_restore_copy"))
        .undescribed()
        .icon(Icon.of("clone"))
        .perItem(PATH)
        // A copy lands in the backup's own app: no server is asked.
        .fixed((backup, request) -> Collections.singletonMap(InstanceBackupOperations.RESTORE_HOST.name(), null))
        .confirmation(ConfirmationSpec.of(words("borg_files_restore_copy"), words("borg_files_restore_copy"),
            words("borg_files_restore_copy_generic"), ActionStyle.DEFAULT))
        .finishedRunOpens(Row.class, backup -> HohenheimSlugs.Tab.FILES)
        .build();

    /** The page of one backup of an app under the app's Backups tab: the app's head, Backups marked (FO144 4d). */
    static final UnderApp UNDER_APP = new UnderApp();

    /** The app's tab a backup of it is browsed in, out of the strip, standing under Backups. */
    static final class UnderApp implements RecordTab.Rendered<Row> {

        private UnderApp() {
        }

        @Override public @NonNull Identifier id() { return HohenheimIds.id("app_backup_files"); }
        @Override public @NonNull Microcopy label() { return words("borg_files_browse"); }
        @Override public @NonNull String slug() { return HohenheimSlugs.Tab.BACKUP_FILES; }
        @Override public @NonNull Icon icon() { return Icon.of("folder-open"); }
        @Override public boolean inTabs() { return false; }
        @Override public @Nullable String standsUnder() { return HohenheimSlugs.Tab.BACKUPS; }

        /** The backup asked is gated again at render ({@link #visibleFor(Row, AccessContext)} of the backup). */
        @Override
        public boolean visibleFor(@NonNull Row app, @NonNull AccessContext access) {
            return HohenheimAccess.hasInstanceCapability(access, app.get(InstanceModel.ID),
                HohenheimCapabilities.BACKUPS);
        }

        @Override
        public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row app) {
            Conduit conduit = request.conduit();
            Endpoint.declareQueryOn(conduit, MalformedQuery.ABSENT, List.of(HohenheimParams.BROWSED_BACKUP));
            Integer backupId = conduit.getParameter(HohenheimParams.BROWSED_BACKUP);
            Row backup = backupId == null ? null : Models.get(InstanceBackupModel.class).findById(backupId);
            if (backup == null || !Objects.equals(backup.get(InstanceBackupModel.INSTANCE_ID), app.get(InstanceModel.ID))
                    || !BackupFilesTab.visibleFor(backup, request.access())) {
                // No such backup of this app for this reader: the app's backups, where the ones there are stand.
                return new RedirectResult(backupsOf(request.panelSlug(), app.get(InstanceModel.ID)).toUrl());
            }
            return BackupFilesTab.render(request, backup, recordHead(conduit));
        }
    }

    /** @return the app that holds the backup and is there, under whose Backups tab it is browsed; null for none */
    static @Nullable Integer appOf(@NonNull Row backup) {
        return backup.get(InstanceBackupModel.INSTANCE_ID) instanceof Integer appId
            && Models.get(InstanceModel.class).findById(appId) != null ? appId : null;
    }

    /** @return where a backup is browsed: under its app's Backups tab, else on its own page */
    static @NonNull RouteTarget pageOf(@NonNull String panel, @NonNull Row backup) {
        int backupId = Objects.requireNonNull(backup.get(InstanceBackupModel.ID));
        Integer appId = appOf(backup);
        return appId != null
            ? CmsRoutes.subpage(panel, HohenheimSlugs.INSTANCES, appId, HohenheimSlugs.Tab.BACKUP_FILES)
                .with(HohenheimParams.BROWSED_BACKUP, backupId)
            : CmsRoutes.subpage(panel, HohenheimSlugs.INSTANCE_BACKUPS, backupId, HohenheimSlugs.Tab.FILES);
    }

    private static @NonNull RouteTarget backupsOf(@NonNull String panel, int appId) {
        return CmsRoutes.subpage(panel, HohenheimSlugs.INSTANCES, appId, HohenheimSlugs.Tab.BACKUPS);
    }

    private BackupFilesTab() {
    }

    /** @return whether the tab stands on this backup: a complete one in a Borg repository, for a reader of its files */
    static boolean visibleFor(@NonNull Row backup, @NonNull AccessContext access) {
        return InstanceBackupModel.isRestorable(backup)
            && BorgRestores.inRepository(backup)
            && FileRoot.backup(Objects.requireNonNull(backup.get(InstanceBackupModel.ID)))
                .permits(access, InstanceFiles.READ);
    }

    /**
     * Draws the page for the directory the request names, the first folder when it names none: under the app's head
     * with the trail Backups / its time when an app holds the backup, else under the backup's own head.
     */
    static @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row backup,
                                           @Nullable RecordHeadState head) {
        Conduit conduit = request.conduit();
        AccessContext access = request.access();
        int backupId = Objects.requireNonNull(backup.get(InstanceBackupModel.ID));
        FileRoot.Backup root = FileRoot.backup(backupId);
        Row app = backup.get(InstanceBackupModel.INSTANCE_ID) instanceof Integer appId
            ? Models.get(InstanceModel.class).findById(appId) : null;
        Microcopy appName = app == null ? HohenheimMicrocopy.INSTANCE_FILES.of("borg_list_no_app")
            : Microcopy.literal(String.valueOf((Object) app.get(InstanceModel.NAME)));
        Row storage = backup.get(InstanceBackupModel.TARGET_ID) instanceof Integer storageId
            ? Models.get(BackupTargetModel.class).findById(storageId) : null;
        String storageName = storage == null ? "" : String.valueOf((Object) storage.get(BackupTargetModel.NAME));
        String storageHref = storage != null && HohenheimAccess.isAdmin(access) ? CmsRoutes.subpage(
            request.panelSlug(), HohenheimSlugs.BACKUP_TARGETS, storage.get(BackupTargetModel.ID),
            RecordOverview.SLUG).toUrl() : "";

        Endpoint.declareQueryOn(conduit, MalformedQuery.ABSENT, List.of(HohenheimParams.FILES_PATH));
        String requested = conduit.getParameter(HohenheimParams.FILES_PATH);

        Map<String, Object> vars = new HashMap<>();
        vars.put("title", InstanceBackupModel.title(backup).asString(conduit));
        Microcopy lead = words("borg_files_lead").withArg("app", appName);
        BackupFilesTrail trail = app == null ? null : new BackupFilesTrail(
            backupsOf(request.panelSlug(), app.get(InstanceModel.ID)).toUrl(),
            HohenheimMicrocopy.INSTANCE.of("backups"), InstanceBackupModel.title(backup), lead);
        vars.put("trail", trail);
        vars.put("head", head == null || trail != null ? head
            : head.withHeading(lead, null, head.media(), head.tabs(), head.tabHeading()));
        vars.put("returnUrl", ReturnTarget.capture(conduit));
        vars.put("returnParam", ReturnTarget.PARAM);
        vars.put("actionTarget", HohenheimEndpoints.BACKUP_FILE_ACTION.with(HohenheimEndpoints.BACKUP_ID, backupId));
        List<BackupFilesView.Reader> readers = readers(access, backup);

        BorgLists.Listed listed;
        String guest;
        List<String> roots;
        try {
            BorgBackupTree tree = BorgBackupTree.of(backup);
            listed = tree.listed();
            guest = tree.guest();
            roots = tree.roots();
        } catch (BorgLists.BeingRead reading) {
            return view(vars, new BackupFilesView(List.of(), "", List.of(), null, reading.words(), null, null,
                storageHref, readers, "", null));
        } catch (BorgLists.NotRead failed) {
            return view(vars, new BackupFilesView(List.of(), "", List.of(), null, null, failed.title(), failed.body(),
                storageHref, readers, "", null));
        } catch (IOException | Violations unread) {
            String said = unread instanceof Violations refused ? HandlerSupport.messageOf(conduit, refused)
                : String.valueOf(unread.getMessage());
            return view(vars, new BackupFilesView(List.of(), "", List.of(), null, null, null, null, storageHref,
                readers, said, null));
        }

        String panel = request.panelSlug();
        InstanceFiles.Listing listing;
        try {
            listing = new InstanceFiles().list(root, requested);
        } catch (Violations refused) {
            return view(vars, new BackupFilesView(folders(panel, backup, roots, ""), "", List.of(), null,
                null, null, null, storageHref, readers, HandlerSupport.messageOf(conduit, refused), null));
        }
        String pageUrl = browse(panel, backup, listing.path()).toUrl();
        String top = topOf(listing);
        List<BackupFilesView.Item> items = new ArrayList<>();
        List<InstanceFiles.Entry> entries = new ArrayList<>(listing.entries());
        // Directories first, then by name, as the board lists them.
        entries.sort(Comparator.comparing((InstanceFiles.Entry entry) -> !"DIRECTORY".equals(entry.kind()))
            .thenComparing(InstanceFiles.Entry::name, String.CASE_INSENSITIVE_ORDER));
        Instant now = Now.instant();
        for (InstanceFiles.Entry entry : entries) {
            boolean directory = "DIRECTORY".equals(entry.kind());
            boolean file = "FILE".equals(entry.kind());
            long bytes = directory ? Objects.requireNonNullElse(entry.contains(), 0L) : entry.size();
            String size = Wording.bytes(conduit.getReader(), bytes, conduit.getMessageResolver());
            Microcopy modified = words("borg_files_modified").withArg("at", Instant.ofEpochSecond(entry.modified()));
            Microcopy what = words("borg_files_from").withArg("backup", InstanceBackupModel.title(backup))
                .withArg("bytes", bytes);
            // A path inside one of the app's folders alone is put back; a found archive's other paths are browsed, and
            // nothing of a guest held whole is put back here: it comes back whole.
            boolean restorable = guest == null && BackupPathRestores.namesAPath(entry.path());
            // A machine's archive is listed and nothing of it read (BorgBackupTree.requireReadable): each row says why.
            boolean machine = guest != null && !BackupManifest.GuestEntry.TYPE_CONTAINER.equals(guest);
            Microcopy refused = !machine ? null : words(BorgBackupTree.isMachineDisk(backup, entry.path())
                ? "borg_files_machine_disk_short" : "borg_files_machine_keys_short");
            InvokeActionState here = !restorable ? null : CmsSupport.tabAction(request, RESTORE_HERE,
                HohenheimSlugs.INSTANCE_BACKUPS, backup, HohenheimSlugs.Tab.FILES, entry.path(), pageUrl);
            InvokeActionState copy = !restorable ? null : CmsSupport.tabAction(request, RESTORE_COPY,
                HohenheimSlugs.INSTANCE_BACKUPS, backup, HohenheimSlugs.Tab.FILES, entry.path(), pageUrl);
            String name = entry.name();
            String beside = entry.path().substring(0, entry.path().lastIndexOf('/'));
            items.add(new BackupFilesView.Item(name, directory, size, modified,
                directory ? browse(panel, backup, entry.path()).toUrl() : "",
                (directory || file) && refused == null ? HohenheimEndpoints.BACKUP_FILE_DOWNLOAD
                    .with(HohenheimEndpoints.BACKUP_ID, backupId).with(HohenheimParams.FILES_PATH, entry.path()).toUrl()
                    : "",
                words(directory ? "borg_files_download_archive" : "borg_files_download"),
                here == null ? null : confirmed(here, words("borg_files_here_title").withArg("name", name),
                    words("borg_files_here_confirm").withArg("name", name),
                    words("borg_files_here_body").withArg("what", what).withArg("path", entry.path()),
                    List.of(words("borg_files_here_fresh").withArg("app", appName),
                        words("borg_files_here_fetched").withArg("name", name).withArg("storage", storageName),
                        words("borg_files_here_swap").withArg("app", appName),
                        words("borg_files_here_kept").withArg("kept", BackupPathRestores.keptName(name, now)),
                        words("borg_files_here_fails"))),
                copy == null ? null : confirmed(copy, words("borg_files_copy_title").withArg("name", name),
                    words("borg_files_restore_copy"), what,
                    List.of(words("borg_files_copy_to").withArg("storage", storageName)
                            .withArg("path", beside + "/" + BackupPathRestores.copyName(name, backup)),
                        words("borg_files_copy_keeps").withArg("app", appName).withArg("name", name),
                        words("borg_files_copy_left"))), refused));
        }
        Long held = listed.bytesBelow(top);
        Microcopy footer = words("borg_files_footer").withArg("folder", top.substring(top.lastIndexOf('/') + 1))
            .withArg("bytes", held == null ? 0L : held).withArg("storage", storageName)
            .withArg("at", listed.readAt());
        return view(vars, new BackupFilesView(folders(panel, backup, listing.volumeRoots(), top), listing.path(),
            items, footer, null, null, null, storageHref, readers, "", guest == null ? null
                : words(BackupManifest.GuestEntry.TYPE_CONTAINER.equals(guest) ? "borg_files_guest_container"
                    : "borg_files_guest_machine")));
    }

    private static @NonNull ActionResult<?> view(@NonNull Map<String, Object> vars, @NonNull BackupFilesView view) {
        vars.put("view", view);
        return new RenderTemplateResult(HohenheimTemplateIds.BACKUP_FILES, vars);
    }

    /** @return the press under the dialog that names its entry, its gate and target as offered */
    private static @NonNull InvokeActionState confirmed(@NonNull InvokeActionState offered, @NonNull Microcopy title,
                                                        @NonNull Microcopy confirm, @NonNull Microcopy body,
                                                        @NonNull List<Microcopy> points) {
        ActionState.ConfirmationState declared = Objects.requireNonNull(offered.confirmation());
        return new InvokeActionState(offered.id(), offered.label(), offered.icon(), offered.style(), offered.target(),
            new ActionState.ConfirmationState(title, body, confirm, declared.cancelLabel(), declared.style(), null,
                declared.input(), declared.confirmIcon(), points),
            offered.description(), offered.disabledReason(), offered.menuGroup());
    }

    /** @return one step per folder of the backup, the one holding the directory browsed marked */
    private static @NonNull List<BackupFilesView.Folder> folders(@NonNull String panel, @NonNull Row backup,
                                                                 @NonNull List<String> roots, @NonNull String top) {
        List<BackupFilesView.Folder> folders = new ArrayList<>();
        for (String root : roots) {
            folders.add(new BackupFilesView.Folder(root.substring(root.lastIndexOf('/') + 1),
                browse(panel, backup, root).toUrl(), root.equals(top)));
        }
        return folders;
    }

    /**
     * @return the reads of the backup's repository running now that this reader may stop: each says what it reads and
     *         since when, and that a backup waits for it while one does
     */
    private static @NonNull List<BackupFilesView.Reader> readers(@NonNull AccessContext access, @NonNull Row backup) {
        List<BackupFilesView.Reader> readers = new ArrayList<>();
        List<BorgRuns.Reader> running = BorgLists.readersBeside(backup);
        if (running.isEmpty()) {
            return readers;
        }
        boolean waits = BorgLists.writerWaits(backup);
        for (BorgRuns.Reader reader : running) {
            Row read = reader.stop() == null || reader.what() == null || reader.backupId() == null ? null
                : Models.get(InstanceBackupModel.class).findById(reader.backupId());
            Integer appId = read == null ? null : read.get(InstanceBackupModel.INSTANCE_ID);
            if (appId != null && HohenheimAccess.hasInstanceCapability(access, appId,
                    HohenheimCapabilities.BACKUPS)) {
                readers.add(new BackupFilesView.Reader(String.valueOf(reader.id()),
                    words(waits ? "borg_files_reader_waited" : "borg_files_reader")
                        .withArg("what", Objects.requireNonNull(reader.what())).withArg("since", reader.since())));
            }
        }
        return readers;
    }

    /** @return the folder of the backup the listing lies in */
    private static @NonNull String topOf(InstanceFiles.@NonNull Listing listing) {
        for (String root : listing.volumeRoots()) {
            if (listing.path().equals(root) || listing.path().startsWith(root + "/")) {
                return root;
            }
        }
        return listing.path();
    }

    /** @return the backup's page, browsing one directory */
    private static @NonNull RouteTarget browse(@NonNull String panel, @NonNull Row backup, @NonNull String path) {
        return pageOf(panel, backup).with(HohenheimParams.FILES_PATH, path);
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.INSTANCE_FILES.of(key);
    }
}
