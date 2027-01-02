package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimParams;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackups;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackupsKind;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.instance.WorkloadIsolation;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceStatus;
import be.elevenways.zenit.common.peer.HeldRow;
import be.elevenways.zenit.server.peer.KeptRecords;
import be.elevenways.zenit.server.peer.KeptRow;
import java.util.Objects;
import java.util.function.Function;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceTemplateCapture;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.server.upstream.kinds.InstanceUpstreamKind;
import be.elevenways.protoblast.common.http.Uri;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.server.page.CmsActionResultTranslator;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;

/**
 * THE instance verbs, built once for both panels: the operator list and the delegated subset read the same builders,
 * so an action's gate and handler exist exactly once. Every verb is a placed operation ({@link InstanceOperations},
 * invoked through the one invoke route) or a placed link (expose, migrate).
 *
 * AIDEV-NOTE: a placed operation's record capability is its gate's {@code subjectCapability}, asked by the same offer
 * that draws the button and by the pipeline on invoke, for an admin and a /manage principal alike; a generated row is
 * outside every operation's {@code applies}, so it is hidden and its invoke reads as missing. Its
 * {@code hiddenWhen}/{@code disabledWhen} are presentation only (stop of a stopped instance is idempotent, start of an
 * instance whose database is not ready, or whose host will refuse it, refuses with the same words). The operator verbs
 * answer to an operator alone through their authorizers (HohenheimAccess.operatorOnly).
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
final class InstanceActions {

    /**
     * The health band's fix for a blocked instance ({@link AppHealth}): its host's page, where Check and admit lives.
     */
    static final Identifier CHECK_HOST = HohenheimIds.id("instance_check_host");

    /** The address of the site serving this workload, in a new tab ({@link SiteActions#openSiteAction}). */
    static final Identifier OPEN_SITE = HohenheimIds.id("instance_open_site");

    private InstanceActions() {
    }

    /**
     * The operator panel's actions, Open site then the power verbs first (the heading): the record band keeps
     * declaration order inside the inline band, so Start (or Deploy), Restart and Stop lead, in the order a game
     * server's page draws them.
     */
    static @NonNull List<PanelAction<Row>> placedOperator() {
        return List.of(SiteActions.openSiteAction(OPEN_SITE, AppHealth::openInstances, InstanceModel.ID),
            deployAction(false), restartAction(false), stopAction(),
            snapshotAction(), backupAction(),
            appUpdateAction(false), connectWebhookAction(), consoleCommandAction(), gameAction(), arrangeCardsAction(),
            exposeAction(),
            rollbackAction(),
            dropKeptReleaseAction(), installAction(), reinstallAction(), captureTemplateAction(), connectComputerAction(),
            makeComputerLineAction(),
            getFilesBackAction(), filesLineAction(), putPlaceBackAction(), makePlaceRoomAction(), leaveRemovalAction(),
            disconnectComputerAction(), moveVolumesAction(),
            migrateAction(), heldMigrateAction(), destroyWithDataAction(), checkHostAction(), dropOldVolumesAction());
    }

    /**
     * The delegated panel's placed subset: power (start or deploy, restart, stop), the two artifact actions,
     * the app update and the console line.
     */
    static @NonNull List<PanelAction<Row>> placedDelegated() {
        return List.of(SiteActions.openSiteAction(OPEN_SITE, AppHealth::openInstances, InstanceModel.ID),
            deployAction(true), restartAction(true),
            stopAction(), snapshotAction(), backupAction(), appUpdateAction(true), consoleCommandAction(), gameAction(),
            arrangeCardsAction(), connectComputerAction(), makeComputerLineAction(), getFilesBackAction(),
            filesLineAction(), putPlaceBackAction(), makePlaceRoomAction(), leaveRemovalAction(),
            disconnectComputerAction());
    }

    /**
     * Start, or Deploy where starting the record means deploying its code (the placed deploy operation, a background
     * run that lands on the Deploys tab, where its live log streams, and whose finished run opens that tab, where the
     * record has one), offered only where it means something: the record is not owned by a product tier and its KIND
     * is one a person may power at all ({@link InstanceKinds#isUserDeployable}, which reads the kind's own
     * {@code generatedOnly()} declaration). Where a start would do nothing ({@link InstanceKinds#offersStart}: an app
     * that runs and deploys no code) it stays in sight, dead, saying it runs; dead too, with the database and its state
     * on screen, while an attached managed database is not active: the operation's own availability, the words a
     * direct POST is refused with. Never on a record being destroyed ({@link InstanceModel#isTerminating}): no power
     * action runs it, its Delete finishes it.
     *
     * AIDEV-NOTE: deliberately NOT ActionStyle.PRIMARY (reverted 2026-08-22): the style renders the button FILLED, a
     * solid accent Deploy beside the red Delete on every row; it already leads as the first declared verb.
     */
    private static @NonNull PanelAction<Row> deployAction(boolean delegated) {
        return PanelAction.<Row, Void>placesRun(InstanceOperations.DEPLOY, ActionPlacement.ROW)
            .finishedRunOpens(Row.class, InstanceDeploymentsPage::tabOf)
            .startedRunOpens(Row.class, InstanceDeploymentsPage::tabOf)
            .dynamicLabel(InstanceActions::startWords)
            .hiddenWhen(row -> !InstanceKinds.isUserDeployable(row.get(InstanceModel.KIND))
                || InstanceModel.isTerminating(row)
                // What runs nothing is only ever opened, once: open, there is nothing to say "it is running" of.
                || InstanceKinds.runsNothing(row) && !InstanceKinds.offersStart(row))
            .disabledWhen((row, access) -> firstOf(busy(row), InstanceKinds.offersStart(row) ? null
                : HohenheimMicrocopy.INSTANCE.of("start_running"), OwnedInstances.placementReasonOf(row, delegated,
                access)))
            .build();
    }

    /**
     * The start verb's words for what this record is: deploying CODE reads "Deploy" ({@code InstanceKinds.deploysCode},
     * a workspace that names a repository included); anything else starts what it runs, and reads "Start".
     */
    private static @NonNull Microcopy startWords(@NonNull Row row) {
        return InstanceKinds.deploysCode(row) ? HohenheimMicrocopy.INSTANCE.of("deploy")
            : InstanceKinds.runsNothing(row) ? HohenheimMicrocopy.INSTANCE.of("open_nothing_runs")
            : InstanceOperations.START.label();
    }

    /**
     * Stop stands beside Start and Restart on the record (it is confirmed, and destroys nothing, so it takes an inline
     * slot as a routine verb does: {@code inDestructiveTail(false)}), and stays in a row's menu. A background run that
     * lands on the app's front door, as {@link #restartAction} does. On a user-powerable record that is not being
     * destroyed it is always in sight, dead with why while nothing runs; a direct POST on a stopped one ends its run
     * saying so.
     */
    private static @NonNull PanelAction<Row> stopAction() {
        return PanelAction.<Row, Void>placesRun(InstanceOperations.STOP_NOW, ActionPlacement.ROW)
            .startedRunOpens(Row.class, app -> null)
            .label(HohenheimMicrocopy.INSTANCE.of("stop"))
            .icon(Icon.of("stop"))
            .inlineInRow(false)
            .inDestructiveTail(false)
            .hiddenWhen(InstanceActions::powerless)
            .disabledWhenAmong((rows, access) -> {
                Function<Row, Row> runtimes = AppRuntimes.among(rows);
                return row -> firstOf(busy(row, runtimes.apply(row)), notRunning(runtimes.apply(row)));
            })
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.INSTANCE.of("stop"),
                HohenheimMicrocopy.INSTANCE.of("stop_confirm"), ActionStyle.DESTRUCTIVE))
            .build();
    }

    /**
     * Stop and start again: the restart as a background run, ONE lock hold across both halves, landing on the app's
     * front door, whose overview shows the run until it is over. In sight wherever Stop is, dead with why while nothing
     * runs (Start, or Deploy, brings it up), and on a record being destroyed hidden.
     *
     * @param delegated whether the button is drawn on /manage, where the host is operator inventory
     */
    private static @NonNull PanelAction<Row> restartAction(boolean delegated) {
        return PanelAction.<Row, Void>placesRun(InstanceOperations.RESTART_NOW, ActionPlacement.ROW)
            .startedRunOpens(Row.class, app -> null)
            .label(HohenheimMicrocopy.INSTANCE.of("restart"))
            .icon(Icon.of("rotate-right"))
            .inlineInRow(false)
            .hiddenWhen(InstanceActions::powerless)
            // A host refusing the record says so before "not running": Start would not bring it up there either.
            .disabledWhenAmong((rows, access) -> {
                Function<Row, Row> runtimes = AppRuntimes.among(rows);
                OwnedInstances.Placements placements = OwnedInstances.Placements.of(rows);
                return row -> firstOf(busy(row, runtimes.apply(row)),
                    OwnedInstances.placementReasonOf(row, delegated, access, placements),
                    notRunning(runtimes.apply(row)));
            })
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.INSTANCE.of("restart"),
                HohenheimMicrocopy.INSTANCE.of("restart_confirm"), ActionStyle.DEFAULT))
            .build();
    }

    /** @return whether no person powers this record: a kind only machinery makes, one that runs nothing, or one being destroyed */
    private static boolean powerless(@NonNull Row row) {
        return !InstanceKinds.isUserDeployable(row.get(InstanceModel.KIND)) || InstanceKinds.runsNothing(row)
            || InstanceModel.isTerminating(row);
    }

    /**
     * AIDEV-NOTE: asked of the app's runtime row ({@link AppRuntimes}), never of its own: an application's own record
     * stays "created" beside the release serving its visitors, so Stop and Restart were dead on every live one.
     *
     * @return why Stop and Restart have nothing to take down ({@link InstanceStatus#stoppable}), null while they do
     */
    private static @Nullable Microcopy notRunning(@NonNull Row runtime) {
        return InstanceStatus.forToken(runtime.get(InstanceModel.STATUS)) instanceof InstanceStatus status
            && status.stoppable() ? null : HohenheimMicrocopy.INSTANCE.of("power_not_running");
    }

    /**
     * @return the words a power verb is refused with while another operation holds the record (a capture, a restore,
     *         a move), its stored status named; null while none does
     */
    private static @Nullable Microcopy busy(@NonNull Row row) {
        return busy(row, row);
    }

    /** {@link #busy(Row)} of an app whose runtime row may be the one held, in words naming the app. */
    private static @Nullable Microcopy busy(@NonNull Row row, @NonNull Row runtime) {
        Row held = !InstanceModel.isOperable(row) ? row : !InstanceModel.isOperable(runtime) ? runtime : null;
        return held == null ? null : HohenheimViolations.instanceRefusalText("instance_busy", row, null)
            .withArg("status", String.valueOf((Object) held.get(InstanceModel.STATUS)));
    }

    /** @return the first reason of these that holds, null when none does */
    private static @Nullable Microcopy firstOf(@Nullable Microcopy... reasons) {
        for (Microcopy reason : reasons) {
            if (reason != null) {
                return reason;
            }
        }
        return null;
    }

    /**
     * Cold capture: a running instance is stopped for the copy and redeployed after. Its dialog asks the optional note
     * the operation's form declares, the input a linked server's app's snapshot carries there as posted.
     */
    private static @NonNull PanelAction<Row> snapshotAction() {
        return PanelAction.<Row, Integer>places(InstanceOperations.SNAPSHOT, ActionPlacement.ROW,
                (request, result) -> CmsActionResult.refreshWithToast(HohenheimMicrocopy.INSTANCE.of("snapshot_taken")
                    .withArg("name", request.subject().get(InstanceModel.NAME))))
            .label(HohenheimMicrocopy.INSTANCE.of("snapshot"))
            .icon(Icon.of("camera"))
            .inlineOnRecord(false)
            .inlineInRow(false)
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.INSTANCE.of("snapshot"),
                HohenheimMicrocopy.INSTANCE.of("snapshot_confirm"), ActionStyle.DEFAULT))
            .build();
    }

    /**
     * Back up now (board FO144 4a, 5a): the background run the assistants' back_up starts too, opened on its run page,
     * whose finished run leads on to the app's Backups tab; offered dead, with the operation's own reason, while no
     * storage is set, and with the storage's while its repository does not answer (board FO144 4c).
     *
     * AIDEV-NOTE: one way a person backs up: the inline BACKUP stays only as a schedule's step (a schedule refuses a
     * background operation as a step, SchedulePlacements) and the HTTP API's call, never a button.
     */
    private static @NonNull PanelAction<Row> backupAction() {
        return PanelAction.<Row, Integer>placesRun(InstanceOperations.BACK_UP_NOW, ActionPlacement.ROW)
            .finishedRunOpens(Row.class, row -> HohenheimSlugs.Tab.BACKUPS,
                HohenheimMicrocopy.INSTANCE.of("back_up_run_open_backups"))
            .label(HohenheimMicrocopy.INSTANCE.of("backup_now"))
            .icon(Icon.of("box-archive"))
            .inlineOnRecord(false)
            .inlineInRow(false)
            .disabledWhenAmong((rows, access) -> {
                Map<Integer, Integer> targets = InstanceBackups.targetIdsOf(rows);
                Map<Integer, Microcopy> silent = BorgBackups.silentAmong(targets.values());
                return row -> {
                    Integer target = targets.get(row.get(InstanceModel.ID));
                    return target == null ? null : silent.get(target);
                };
            })
            .build();
    }

    /**
     * Registers the push webhook at the app's git provider; operator only, like the payload URL and secret the
     * Deploys tab shows to an operator alone. Offered where the source is bound to a provider, dead with its reason
     * while the provider kind or the app's address cannot take one.
     */
    private static @NonNull PanelAction<Row> connectWebhookAction() {
        return PanelAction.<Row, Boolean>places(InstanceOperations.CONNECT_WEBHOOK, ActionPlacement.ROW,
                (request, created) -> CmsActionResult.refreshWithToast(HohenheimMicrocopy.DEPLOYMENTS
                    .of(Boolean.TRUE.equals(created) ? "webhook_created" : "webhook_updated")
                    .withArg("name", request.subject().get(InstanceModel.NAME))))
            .label(HohenheimMicrocopy.DEPLOYMENTS.of("connect_webhook"))
            .icon(Icon.of("plug"))
            .inlineOnRecord(false)
            .inlineInRow(false)
            .build();
    }

    /**
     * To the instance's host, offered while that host refuses the instance (the same refusal the power buttons read):
     * the operator's way from "cannot start" to the check that admits the host.
     */
    private static @NonNull PanelAction<Row> checkHostAction() {
        return PanelAction.<Row>link(CHECK_HOST, ActionPlacement.ROW)
            .label(HohenheimMicrocopy.APP_HEALTH.of("check_host"))
            .icon(Icon.of("stethoscope"))
            .inlineOnRecord(false)
            .inlineInRow(false)
            .shownWhen((row, ctx) -> OwnedInstances.mayClearPlacement(ctx)
                    && OwnedInstances.placementRefusal(row) != null)
            .route((row, request) -> CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.HOSTS,
                OwnedInstances.placementHost(row), RecordOverview.SLUG))
            .build();
    }

    /**
     * Open the site create form with THIS instance preselected as the upstream: the
     * "give it a hostname" affordance, offered only where the routing tier could
     * actually serve it (the kind declares {@code supportsSiteUpstream}).
     */
    private static @NonNull PanelAction<Row> exposeAction() {
        return PanelAction.<Row>link(HohenheimIds.id("expose_instance"), ActionPlacement.ROW)
            .label(HohenheimMicrocopy.INSTANCE.of("expose"))
            .icon(Icon.of("globe"))
            .inlineOnRecord(false)
            .inlineInRow(false)
            .description(HohenheimMicrocopy.INSTANCE.of("expose_hint"))
            .shownWhen((row, ctx) -> !InstanceParts.isGenerated(row) && supportsSiteUpstream(row)
                && HohenheimAccess.isAdmin(ctx))
            // The operator panel: this action is admin-only, a site create being an operator act.
            .route((row, request) -> CmsRoutes.create(HohenheimSlugs.ADMIN, HohenheimSlugs.SITES)
                .with(HohenheimParams.UPSTREAM_KIND_PREFILL, InstanceUpstreamKind.ID.toString())
                .with(HohenheimParams.INSTANCE_ID_PREFILL, row.get(InstanceModel.ID)))
            .build();
    }

    /**
     * Roll a release-managed record back to its retained release -- the same engine
     * verb the site row offers, now reachable from the application itself (an
     * unexposed application can still be rolled back). A background run, the lane the
     * Deploys tab's own step uses: it lands on the Deploys tab, where the release it starts
     * streams its log, and its finished run opens that tab too.
     */
    private static @NonNull PanelAction<Row> rollbackAction() {
        return PanelAction.<Row, Void>placesRun(InstanceOperations.ROLLBACK, ActionPlacement.ROW)
            .finishedRunOpens(Row.class, InstanceDeploymentsPage::tabOf)
            .startedRunOpens(Row.class, InstanceDeploymentsPage::tabOf)
            .inlineInRow(false)
            .disabledWhen((row, access) -> OwnedInstances.placementReasonOf(row, false, access))
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.INSTANCE.of("rollback"),
                HohenheimMicrocopy.INSTANCE.of("rollback_confirm"), ActionStyle.DESTRUCTIVE))
            .dynamicConfirmation(row -> ConfirmationSpec.verb(HohenheimMicrocopy.INSTANCE.of("rollback"),
                InstanceDeploymentsPage.withData(HohenheimMicrocopy.INSTANCE.of("rollback_confirm"),
                    row instanceof HeldRow ? null : row.get(InstanceModel.ID)), ActionStyle.DESTRUCTIVE))
            .build();
    }

    /**
     * Drop the release kept for roll back, beside Roll back: the engine destroys it (its container, its network and
     * its memory booking), and Roll back is then refused until the next deploy keeps one. Dead, in Roll back's own
     * words, while nothing is kept.
     */
    private static @NonNull PanelAction<Row> dropKeptReleaseAction() {
        return PanelAction.<Row, Void>places(InstanceOperations.DROP_KEPT_RELEASE, ActionPlacement.ROW,
                (request, result) -> CmsActionResult.refreshWithToast(
                    HohenheimMicrocopy.INSTANCE.of("kept_release_dropped_toast")
                        .withArg("name", request.subject().get(InstanceModel.NAME))))
            .inlineInRow(false)
            .disabledWhen((row, access) -> OwnedInstances.placementReasonOf(row, false, access))
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.INSTANCE.of("drop_kept_release"),
                HohenheimMicrocopy.INSTANCE.of("drop_kept_release_confirm"), ActionStyle.DESTRUCTIVE))
            .build();
    }

    /** Whether a site's instance upstream could serve this row's kind. */
    private static boolean supportsSiteUpstream(@NonNull Row row) {
        InstanceKindHandler handler = InstanceKinds.handlerOf(row);
        return handler != null && handler.supportsSiteUpstream();
    }

    /** Run (or resume/retry) the template's install step. */
    private static @NonNull PanelAction<Row> installAction() {
        return PanelAction.<Row, Void>places(InstanceOperations.INSTALL, ActionPlacement.ROW,
                (request, result) -> CmsActionResult.refreshWithToast(
                    HohenheimMicrocopy.INSTANCE.of("installed_toast")
                        .withArg("name", request.subject().get(InstanceModel.NAME))))
            .inlineInRow(false)
            .disabledWhen((row, access) -> OwnedInstances.placementReasonOf(row, false, access))
            .build();
    }

    /**
     * Move a container app's named volumes onto Hohenheim folders: offered on its page while it keeps any, with a
     * confirmation that says it stops for the copy.
     */
    private static @NonNull PanelAction<Row> moveVolumesAction() {
        return PanelAction.<Row, InstanceOperations.VolumesMoved>places(InstanceOperations.MOVE_VOLUMES,
                ActionPlacement.ROW, (request, moved) -> CmsActionResult.refreshWithToast(
                    HohenheimMicrocopy.INSTANCE.of("volumes_moved_toast")
                        .withArg("name", request.subject().get(InstanceModel.NAME))
                        .withArg("volumes", String.join(", ", moved.volumes()))
                        .withArg("entries", moved.entries())))
            .inlineInRow(false)
            .disabledWhen((row, access) -> OwnedInstances.placementReasonOf(row, false, access))
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.INSTANCE.of("move_volumes"),
                HohenheimMicrocopy.INSTANCE.of("move_volumes_confirm"), ActionStyle.DEFAULT))
            .build();
    }

    /** Give a place for backups its computer's key, the dialog naming the address and the key of this Hohenheim. */
    private static @NonNull PanelAction<Row> connectComputerAction() {
        return PanelAction.<Row, Void>places(InstanceOperations.CONNECT_COMPUTER, ActionPlacement.ROW,
                (request, done) -> CmsActionResult.refreshWithToast(
                    HohenheimMicrocopy.COMPUTER_BACKUPS.of("connected_toast")))
            // On its page the place's own cards hold it (board FO304).
            .inlineOnRecord(false)
            .inlineInRow(false)
            .confirmation(ConfirmationSpec.of(HohenheimMicrocopy.COMPUTER_BACKUPS.of("connect"),
                HohenheimMicrocopy.COMPUTER_BACKUPS.of("connect_confirm"),
                HohenheimMicrocopy.COMPUTER_BACKUPS.of("connect_lead"), ActionStyle.DEFAULT))
            .build();
    }

    /** Make the line that connects a computer; the place's page shows it. */
    private static @NonNull PanelAction<Row> makeComputerLineAction() {
        return PanelAction.<Row, String>places(InstanceOperations.MAKE_COMPUTER_LINE, ActionPlacement.ROW,
                (request, line) -> CmsActionResult.refreshWithToast(
                    HohenheimMicrocopy.COMPUTER_BACKUPS.of("line_made_toast")))
            // On its page the place's own card holds it (board FO304).
            .style(ActionStyle.OUTLINE)
            .inlineOnRecord(false)
            .inlineInRow(false)
            .build();
    }

    /** How the word that opens the dialog begins where it opens at the part for another computer. */
    private static final String FOR_ANOTHER = "another-";

    /** @return a word that opens the dialog on a place's page, new at each call: the same one would not open it again */
    static @NonNull String filesBackWord(boolean forAnother) {
        return (forAnother ? FOR_ANOTHER : "") + Long.toString(Now.instant().toEpochMilli(), Character.MAX_RADIX);
    }

    /** @return whether the dialog opens at the part for another computer */
    static boolean isForAnother(@NonNull String word) {
        return word.startsWith(FOR_ANOTHER);
    }

    /** How files are got back, in the heading of a place that holds backups: its page opens the dialog that says it. */
    private static @NonNull PanelAction<Row> getFilesBackAction() {
        return PanelAction.<Row>link(HohenheimIds.id("instance_get_files_back"), ActionPlacement.ROW)
            .label(HohenheimMicrocopy.COMPUTER_BACKUPS.of("get_files_back"))
            .icon(Icon.of("box-archive"))
            .style(ActionStyle.PRIMARY)
            .inlineInRow(false)
            .shownWhen((row, ctx) -> !(row instanceof HeldRow) && ComputerBackupsKind.isPlace(row)
                && HohenheimAccess.hasInstanceCapability(ctx, row.get(InstanceModel.ID), HohenheimCapabilities.BACKUPS)
                && ComputerBackups.begun(row.get(InstanceModel.ID)))
            .route((row, request) -> CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.INSTANCES,
                row.get(InstanceModel.ID), RecordOverview.SLUG)
                .with(HohenheimParams.FILES_BACK, filesBackWord(false)))
            .build();
    }

    /** Make the line for a computer that only gets files back. */
    private static @NonNull PanelAction<Row> filesLineAction() {
        return PanelAction.<Row, String>places(InstanceOperations.MAKE_FILES_LINE, ActionPlacement.ROW,
                (request, done) -> CmsActionResult.refreshWithToast(
                    HohenheimMicrocopy.COMPUTER_BACKUPS.of("line_made_toast")))
            // On its page the place's own cards hold it (board FO304).
            .style(ActionStyle.OUTLINE)
            .inlineOnRecord(false)
            .inlineInRow(false)
            .build();
    }

    /** Put a place for backups back as it was. */
    private static @NonNull PanelAction<Row> putPlaceBackAction() {
        return PanelAction.<Row, Void>places(InstanceOperations.PUT_PLACE_BACK, ActionPlacement.ROW,
                (request, done) -> CmsActionResult.refreshWithToast(
                    HohenheimMicrocopy.COMPUTER_BACKUPS.of("put_back_toast")))
            // On its page the place's own cards hold it (board FO304).
            .style(ActionStyle.OUTLINE)
            .inlineOnRecord(false)
            .inlineInRow(false)
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.COMPUTER_BACKUPS.of("put_back"),
                HohenheimMicrocopy.COMPUTER_BACKUPS.of("put_back_confirm"), ActionStyle.DEFAULT))
            .build();
    }

    /** Free what the computer removed, for good. */
    private static @NonNull PanelAction<Row> makePlaceRoomAction() {
        return PanelAction.<Row, Void>places(InstanceOperations.MAKE_PLACE_ROOM, ActionPlacement.ROW,
                (request, done) -> CmsActionResult.refreshWithToast(
                    HohenheimMicrocopy.COMPUTER_BACKUPS.of("make_room_toast")))
            // On its page the place's own cards hold it (board FO304).
            .style(ActionStyle.OUTLINE)
            .inlineOnRecord(false)
            .inlineInRow(false)
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.COMPUTER_BACKUPS.of("make_room"),
                HohenheimMicrocopy.COMPUTER_BACKUPS.of("make_room_confirm"), ActionStyle.DESTRUCTIVE))
            .build();
    }

    /** Leave a large removal as it is. */
    private static @NonNull PanelAction<Row> leaveRemovalAction() {
        return PanelAction.<Row, Void>places(InstanceOperations.LEAVE_REMOVAL, ActionPlacement.ROW,
                (request, done) -> CmsActionResult.refreshWithToast(
                    HohenheimMicrocopy.COMPUTER_BACKUPS.of("left_toast")))
            // On its page the place's own cards hold it (board FO304).
            .style(ActionStyle.OUTLINE)
            .inlineOnRecord(false)
            .inlineInRow(false)
            .build();
    }

    /** End the key of a computer that is lost or stolen; its backups stay. */
    private static @NonNull PanelAction<Row> disconnectComputerAction() {
        return PanelAction.<Row, Void>places(InstanceOperations.DISCONNECT_COMPUTER, ActionPlacement.ROW,
                (request, done) -> CmsActionResult.refreshWithToast(
                    HohenheimMicrocopy.COMPUTER_BACKUPS.of("disconnected_toast")))
            // On its page the place's own cards hold it (board FO304).
            .style(ActionStyle.OUTLINE)
            .inlineOnRecord(false)
            .inlineInRow(false)
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.COMPUTER_BACKUPS.of("lost_or_stolen"),
                HohenheimMicrocopy.COMPUTER_BACKUPS.of("lost_confirm"), ActionStyle.DESTRUCTIVE))
            .build();
    }

    /**
     * Remove the old volumes a remake of the app's container kept: offered on its page while it keeps any (its health
     * names each and asks for this), with a destructive confirmation.
     */
    private static @NonNull PanelAction<Row> dropOldVolumesAction() {
        return PanelAction.<Row, Integer>places(InstanceOperations.DROP_OLD_VOLUMES, ActionPlacement.ROW,
                (request, removed) -> CmsActionResult.refreshWithToast(
                    HohenheimMicrocopy.INSTANCE.of("old_volumes_dropped_toast")
                        .withArg("name", request.subject().get(InstanceModel.NAME))
                        .withArg("count", removed == null ? 0 : removed)))
            .inlineInRow(false)
            .disabledWhen((row, access) -> OwnedInstances.placementReasonOf(row, false, access))
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.INSTANCE.of("drop_old_volumes"),
                HohenheimMicrocopy.INSTANCE.of("drop_old_volumes_confirm"), ActionStyle.DESTRUCTIVE))
            .build();
    }

    /**
     * Reinstall per the template's EXPLICIT data policy. A clear-policy template gets
     * a destructive dialog that demands the instance's name typed back; preserve gets
     * an ordinary confirmation. The dialog is the accident guard -- the POLICY itself
     * is enforced in InstanceInstalls.
     */
    private static @NonNull PanelAction<Row> reinstallAction() {
        return PanelAction.<Row, Void>places(InstanceOperations.REINSTALL, ActionPlacement.ROW,
                (request, result) -> CmsActionResult.refreshWithToast(
                    HohenheimMicrocopy.INSTANCE.of("reinstalled_toast")
                        .withArg("name", request.subject().get(InstanceModel.NAME))))
            .inlineOnRecord(false)
            .inlineInRow(false)
            .disabledWhen((row, access) -> OwnedInstances.placementReasonOf(row, false, access))
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.INSTANCE.of("reinstall"),
                HohenheimMicrocopy.INSTANCE.of("reinstall_confirm"), ActionStyle.DEFAULT))
            .dynamicConfirmation(row -> {
                // A linked server's app: its template is that server's, which enforces the policy; the dialog names
                // the app and its server and asks the stricter typed name either way.
                Microcopy held = InstanceParts.heldConfirmation(row, "reinstall_confirm_held");
                boolean clears = held == null && templateClearsOnReinstall(row);
                ConfirmationSpec spec = ConfirmationSpec.verb(HohenheimMicrocopy.INSTANCE.of("reinstall"),
                    held != null ? held : HohenheimMicrocopy.INSTANCE.of(clears ? "reinstall_clear_confirm"
                        : "reinstall_confirm").withArg("name", row.get(InstanceModel.NAME)),
                    clears || held != null ? ActionStyle.DESTRUCTIVE : ActionStyle.DEFAULT);
                return clears || held != null
                    ? spec.withTypedConfirmation(String.valueOf((Object) row.get(InstanceModel.NAME))) : spec;
            })
            .build();
    }

    /**
     * In-place app update: the template's update_script runs inside the RUNNING system. The operation's gate (config)
     * and its applicability (no generated instance, a template declaring an update script) decide who sees it.
     */
    private static @NonNull PanelAction<Row> appUpdateAction(boolean delegated) {
        return PanelAction.<Row, String>places(InstanceOperations.APP_UPDATE, ActionPlacement.ROW,
                (request, result) -> CmsActionResult.refreshWithToast(HohenheimMicrocopy.INSTANCE
                    .of("app_updated_toast")
                    .withArg("name", request.subject().get(InstanceModel.NAME))))
            .label(HohenheimMicrocopy.INSTANCE.of("app_update"))
            .icon(Icon.of("arrow-up-from-bracket"))
            .inlineOnRecord(false)
            .inlineInRow(false)
            .disabledWhen((row, access) -> OwnedInstances.placementReasonOf(row, delegated, access))
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.INSTANCE.of("app_update"),
                HohenheimMicrocopy.INSTANCE.of("app_update_confirm"), ActionStyle.DEFAULT))
            .build();
    }

    /**
     * One line to the workload's primary process, asked in the action's dialog; the console tab's own form posts to
     * the same invoke. The operation's gate (console) and its applies (no generated instance) decide who sees it;
     * only a running instance offers it.
     */
    private static @NonNull PanelAction<Row> consoleCommandAction() {
        return PanelAction.<Row, InstanceOperations.LineSent>places(InstanceOperations.CONSOLE_COMMAND,
                ActionPlacement.ROW,
                (request, result) -> CmsActionResult.refreshWithToast(HohenheimMicrocopy.INSTANCE
                    .of("console_command_sent_toast")
                    .withArg("name", request.subject().get(InstanceModel.NAME))))
            .inlineOnRecord(false)
            .inlineInRow(false)
            .hiddenWhenAmong((rows, access) -> {
                Function<Row, Row> runtimes = AppRuntimes.among(rows);
                return row -> !InstanceModel.STATUS_RUNNING.equals(runtimes.apply(row).get(InstanceModel.STATUS));
            })
            .confirmation(ConfirmationSpec.of(InstanceOperations.CONSOLE_COMMAND.label(),
                HohenheimMicrocopy.INSTANCE_CONSOLE.of("send"),
                HohenheimMicrocopy.INSTANCE.of("console_command_confirm"), ActionStyle.DEFAULT))
            .build();
    }

    /**
     * One action of the app's game package, posted by the Play tab's cards (a player's menu); never drawn in the
     * record's own menu, since its inputs are the card's. The confirmation is declared so a destructive action's card
     * posts without the proof and the server's own interstitial asks first; the others post the proof.
     */
    private static @NonNull PanelAction<Row> gameAction() {
        return PanelAction.<Row, InstanceOperations.LineSent>places(InstanceOperations.GAME_ACTION,
                ActionPlacement.ROW,
                (request, result) -> CmsActionResult.refreshWithToast(HohenheimMicrocopy.INSTANCE
                    .of("console_command_sent_toast")
                    .withArg("name", request.subject().get(InstanceModel.NAME))))
            .inlineOnRecord(false)
            .inlineInRow(false)
            .hiddenWhen(row -> true)
            .confirmation(ConfirmationSpec.of(InstanceOperations.GAME_ACTION.label(),
                HohenheimMicrocopy.INSTANCE_CONSOLE.of("send"),
                HohenheimMicrocopy.INSTANCE.of("console_command_confirm"), ActionStyle.DESTRUCTIVE))
            .build();
    }

    /**
     * The Play tab's cards as a manager arranged them, posted by the tab's arranging mode; never drawn in the record's
     * own menu, since its inputs are the arranged cards. Done returns to the tab outside arranging mode.
     */
    private static @NonNull PanelAction<Row> arrangeCardsAction() {
        return PanelAction.<Row, Void>places(InstanceOperations.ARRANGE_CARDS, ActionPlacement.ROW,
                (request, result) -> CmsActionResult.redirect(new Uri(CmsRoutes.subpage(request.request().panelSlug(),
                    HohenheimSlugs.INSTANCES, request.subject().get(InstanceModel.ID), HohenheimSlugs.Tab.PLAY)
                    .toUrl())))
            .inlineOnRecord(false)
            .inlineInRow(false)
            .hiddenWhen(row -> true)
            // The arranging mode posts the plain proof: what it saves is what the manager just arranged in view.
            .confirmation(ConfirmationSpec.of(InstanceOperations.ARRANGE_CARDS.label(),
                HohenheimMicrocopy.INSTANCE_PLAY.of("arrange_save"), HohenheimMicrocopy.INSTANCE_PLAY
                    .of("arrange_confirm"), ActionStyle.DEFAULT))
            .build();
    }

    private static boolean templateClearsOnReinstall(@NonNull Row instance) {
        Object templateId = instance.get(InstanceModel.TEMPLATE_ID);
        if (!(templateId instanceof Integer id)) {
            return false;
        }
        Row template = Models.get(InstanceTemplateModel.class).findById(id);
        return template != null && InstanceTemplateModel.REINSTALL_CLEAR
            .equals(template.get(InstanceTemplateModel.REINSTALL_POLICY));
    }

    /**
     * Publish this STOPPED instance's state as a prepared template (unapproved), then
     * open the minted template's form. OPERATOR-ONLY and deliberately NOT inherited as
     * an offer by /manage principals: capture mints catalog authority, and the service
     * re-refuses a tenant with the uniform refusal
     * ({@link InstanceTemplateCapture}).
     */
    private static @NonNull PanelAction<Row> captureTemplateAction() {
        // The operator panel: capture is admin-only, and the minted template opens there.
        return CmsSupport.opensWhatItMade(InstanceOperations.CAPTURE_TEMPLATE,
                (panel, id) -> CmsRoutes.detail(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCE_TEMPLATES, id).toUrl(),
                HohenheimMicrocopy.INSTANCE.of("capture_template"),
                HohenheimMicrocopy.INSTANCE.of("capture_template_confirm"))
            .build();
    }

    /**
     * Open the migrate tab. A LINK, not an invoke, because the destination is an operator
     * choice the page makes -- and deliberately NOT in {@link #delegated()}: placement is
     * an operator authority.
     *
     * Visible whenever the viewer is an operator, INCLUDING while a capture, restore or
     * migration protects the record -- the page then states which status blocks the move
     * and offers no destination. A hidden control explains nothing. A linked server's app is offered no link (its
     * tabs read this server's facts); its page places the move itself ({@link #heldMigrateAction}).
     */
    private static @NonNull PanelAction<Row> migrateAction() {
        return PanelAction.<Row>link(HohenheimIds.id("instance_open_migrate"), ActionPlacement.ROW)
            .label(HohenheimMicrocopy.INSTANCE.of("migrate"))
            .icon(Icon.of("truck-fast"))
            .inlineOnRecord(false)
            .inlineInRow(false)
            .description(HohenheimMicrocopy.INSTANCE.of("migrate_hint"))
            .shownWhen((row, ctx) -> !InstanceParts.isGenerated(row) && HohenheimAccess.isAdmin(ctx))
            .route((row, request) -> CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.INSTANCES,
                row.get(InstanceModel.ID), HohenheimSlugs.Tab.MIGRATE))
            .build();
    }

    /** The label of the held app's move action, which its Move tab's line names too. */
    static final Microcopy HELD_MIGRATE_LABEL = HohenheimMicrocopy.INSTANCE.of("migrate");

    /**
     * Move host on a linked server's app: the migrate operation placed on its page, its destination chosen in the
     * dialog from the hosts this server keeps of that server (core HeldChoices draws the host entry), and that server
     * judges and makes the move. This server's own apps keep the migrate tab ({@link #migrateAction}), whose survey
     * reads this server's hosts and capacity, which are no facts of another server's hosts.
     *
     * AIDEV-NOTE: hiddenWhen is presentation only: an invoke posted for one of this server's own apps runs the same
     * operator-only move the tab runs, so the toast names the host of whichever server the app lives on.
     */
    private static @NonNull PanelAction<Row> heldMigrateAction() {
        return PanelAction.<Row, Integer>places(InstanceOperations.MIGRATE, ActionPlacement.ROW,
                (request, host) -> CmsActionResult.refreshWithToast(
                    InstanceMigratePage.migratedToast(request.subject(), hostName(request.subject(), host))))
            .label(HELD_MIGRATE_LABEL)
            .icon(Icon.of("truck-fast"))
            .inlineOnRecord(false)
            .inlineInRow(false)
            .hiddenWhen(row -> !(row instanceof HeldRow))
            .confirmation(InstanceMigratePage.COLD_MOVE)
            .build();
    }

    /** @return the name of the host an app moved to, as the server it lives on names it: kept here for a linked one */
    private static @NonNull String hostName(@NonNull Row app, @Nullable Integer host) {
        if (!(app instanceof HeldRow held)) {
            return HostModel.nameOf(host);
        }
        HostModel hosts = Models.get(HostModel.class);
        for (KeptRow kept : KeptRecords.of(held).of(hosts)) {
            if (Objects.equals(hosts.getPrimaryKeyValue(kept), host)) {
                return kept.title();
            }
        }
        throw new IllegalStateException("the host " + host + " a linked server's app moved to is not kept here");
    }

    /**
     * The one irreversible verb: destroy the workload AND the volumes it owns.
     *
     * AIDEV-NOTE: a SEPARATE action beside delete, not a checkbox on it. Delete keeps the
     * data by design (the class note on {@code deleteRow}), so an operator who wants the
     * bytes gone has to say so, and the dialog demands the instance's name typed back --
     * the same guard the reinstall-that-clears and the host-retire actions use.
     */
    private static @NonNull PanelAction<Row> destroyWithDataAction() {
        return PanelAction.<Row, Integer>places(InstanceOperations.DESTROY_WITH_DATA, ActionPlacement.ROW,
                (request, result) -> {
                    // The record is soft-deleted now, so a Refresh would soft-redirect back to a detail page that no
                    // longer resolves and the toast would never show (F5: "the page just sits there"). Stash the
                    // toast, land on the list.
                    CmsActionResultTranslator.stashSuccess(request.request().conduit(),
                        HohenheimMicrocopy.INSTANCE.of("deleted_with_data_toast")
                            .withArg("name", request.subject().get(InstanceModel.NAME)));
                    return CmsActionResult.redirect(new Uri(
                        CmsRoutes.list(request.request().panelSlug(), HohenheimSlugs.INSTANCES).toUrl()));
                })
            .inlineInRow(false)
            // The record-less fallback the dynamic one refines; a dynamic confirmation without it is refused at
            // registration (WriteAffordanceParityTest).
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.INSTANCE.of("delete_with_data"),
                HohenheimMicrocopy.INSTANCE.of("delete_with_data_confirm"), ActionStyle.DESTRUCTIVE))
            .dynamicConfirmation(row -> ConfirmationSpec.verb(
                    HohenheimMicrocopy.INSTANCE.of("delete_with_data"), withDataBody(row), ActionStyle.DESTRUCTIVE)
                    .withTypedConfirmation(String.valueOf((Object) row.get(InstanceModel.NAME))))
            .build();
    }

    /**
     * The delete-with-data body, naming the sites the destroy will disable when any do, and worded for what the
     * record's kind runs (its isolation: a container, a virtual machine). A linked server's app is named with its
     * server from what this server keeps; the sites it strands are that server's. The typed-name gate is unchanged.
     */
    private static @NonNull Microcopy withDataBody(@NonNull Row row) {
        Microcopy held = InstanceParts.heldConfirmation(row, "delete_with_data_confirm_held");
        if (held != null) {
            return held;
        }
        String sites = InstanceParts.strandedSites(row);
        Microcopy body = sites == null
            ? HohenheimMicrocopy.INSTANCE.of("delete_with_data_confirm")
            : HohenheimMicrocopy.INSTANCE.of("delete_with_data_confirm_stranding")
                .withArg("sites", sites);
        InstanceKindHandler kind = InstanceKinds.handlerOf(row);
        WorkloadIsolation isolation = kind == null ? WorkloadIsolation.SHARED_KERNEL : kind.isolation();
        return body.withFilter("workload", isolation.token()).withArg("name", row.get(InstanceModel.NAME));
    }
}
