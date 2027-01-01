package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.server.backup.computers.ComputerConnectLinks;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.instance.InstanceLogOperations;
import be.elevenways.hohenheim.instance.InstanceOperations.ConsoleCommandInput;
import be.elevenways.hohenheim.instance.InstanceOperations.ExecInput;
import be.elevenways.hohenheim.instance.InstanceOperations.ExecRun;
import be.elevenways.hohenheim.instance.InstanceOperations.MigrateInput;
import be.elevenways.hohenheim.instance.InstanceOperations.PowerResult;
import be.elevenways.hohenheim.instance.InstanceOperations.SnapshotInput;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.instance.InstanceVariableOperations;
import be.elevenways.hohenheim.instance.VariableKind;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackups;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackupsKind;
import be.elevenways.hohenheim.server.backup.computers.ComputerCare;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.application.ReleaseEngine;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.backup.AreaStorages;
import be.elevenways.hohenheim.server.backup.BackupRun;
import be.elevenways.hohenheim.server.backup.BackupSchedules;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.cluster.AppMoves;
import be.elevenways.hohenheim.server.cluster.MoveForwards;
import be.elevenways.hohenheim.server.cms.DeleteImpact;
import be.elevenways.hohenheim.server.cms.DatabasePower;
import be.elevenways.hohenheim.server.cms.WorkloadErrors;
import be.elevenways.hohenheim.server.database.InstanceDatabaseLinks;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.hohenheim.server.files.InstanceFileOperations;
import be.elevenways.hohenheim.server.game.GameActions;
import be.elevenways.hohenheim.server.game.GamePackage;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.hohenheim.server.host.HostDevices;
import be.elevenways.hohenheim.server.host.IncusPools;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.source.GitWebhookProvisioning;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.ai.server.mcp.host.McpToolSurface;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.data.RecordSource;
import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.PlacementSurface;
import be.elevenways.zenit.common.operation.ZenitPlacementSurface;
import be.elevenways.zenit.common.peer.HeldRow;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.KeyedRows;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Principal;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.Applicability;
import be.elevenways.zenit.server.operation.Availability;
import be.elevenways.zenit.server.operation.CarriedOperations;
import be.elevenways.zenit.server.operation.OperationCall;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.server.task.record.RecordSchedules;
import be.elevenways.zenit.server.task.record.SchedulePlacements;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.server.operation.InputScope;
import be.elevenways.zenit.server.operation.OperationResumer;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.peer.PeerCalls;
import be.elevenways.zenit.widget.common.arrange.WidgetArrangement;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The handlers of the instance operations and their schedule placements, attached once per JVM.
 *
 * AIDEV-NOTE: every handler funnels through the service a surface used before ({@link InstanceService},
 * {@link InstanceBackups}, {@link InstanceSnapshots}), which keeps its own gates, its operation lock and its activity
 * rows; a handler takes no lock of its own. The console line is the one handler that writes its activity row itself:
 * {@link InstanceConsoles} is also the product's own lane (GameDomains), whose lines are no operator's act. A restart
 * is {@link InstanceService#restart}, ONE lock hold across both halves, from every surface.
 *
 * AIDEV-NOTE: attached in a static initializer, so a JVM that boots twice (test hosts) attaches nothing twice;
 * {@link #init()} only forces the class to load before boot verifies every operation has its handler.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public final class InstanceOperationHandlers {

    /** The read line saying how files get into an app. */
    static final String FILES_LINE = "files";

    /** The read line saying an app, a database server or a database moves its named volumes first, and how. */
    public static final String MUST_MOVE = "must move";

    /** The read lines saying what an app imported from a Proxmox backup took over from it and what not. */
    public static final String FROM_BACKUP = "from the backup";

    /** The read line naming a running guest's addresses, as its server knows them now. */
    public static final String ADDRESSES_LINE = "addresses";

    /** The read line saying whether an app's backups share drives with its data (AreaStorages#besideData). */
    public static final String BESIDE_DATA = "backups beside data";

    /**
     * What a list row and a read of an app say beside its columns: its status, then its links both ways
     * (AppLinks.readLines); held so a replayed declaration registers the same reader.
     */
    private static final RecordReadLines.Reader LISTED = InstanceOperationHandlers::listedLines;

    /**
     * The deploy trigger per surface: the trigger decides {@link DeployStartPolicy}, so a surface missing here fails
     * closed rather than guessing. The admin's placed instance actions ({@code InstanceActions}) are a person's
     * click: MANUAL. An assistant's tool call is a key acting for its account, as an API call is: API.
     */
    private static final Map<Identifier, DeployTrigger> TRIGGERS = Map.of(
        ZenitPlacementSurface.SCHEDULE_STEP.id(), DeployTrigger.SCHEDULE,
        ZenitPlacementSurface.HTTP_API.id(), DeployTrigger.API,
        McpToolSurface.MCP_TOOL.id(), DeployTrigger.API,
        CmsPlacementSurface.ADMIN_ACTION.id(), DeployTrigger.MANUAL);

    /** The note a scheduled snapshot carries when its step stores none. */
    static final String SCHEDULED_NOTE = "scheduled";

    static final RecordSource<InstanceModel> SUBJECTS = RecordSource.of(InstanceModel.REF)
        .id(HohenheimIds.id("instance_operation_subjects")).project(InstanceModel.ID).openToAllLoggedIn()
        .systemAccess(identity -> RecordSchedules.isScheduleWork(identity)
            ? InstanceModel.GENERATED_BY.isNull() : null).build();

    static {
        OperationHandlers.attach(InstanceOperations.START).source(SUBJECTS).applies(InstanceOperationHandlers::authored)
            .handle(InstanceOperationHandlers::start);
        OperationHandlers.attach(InstanceOperations.STOP).source(SUBJECTS).applies(InstanceOperationHandlers::runs)
            .handle(InstanceOperationHandlers::stop);
        OperationHandlers.attach(InstanceOperations.RESTART).source(SUBJECTS)
                .applies(InstanceOperationHandlers::runs)
            .handle(InstanceOperationHandlers::restart);
        // The panel's restart, a background run: a refusal ends the run REFUSED in its own words, as a deploy's does.
        OperationHandlers.attach(InstanceOperations.RESTART_NOW).source(SUBJECTS)
            .applies(InstanceOperationHandlers::runs)
            .availability(MoveWork.NOT_MOVING)
            .handle(call -> {
                Row app = call.subject();
                DeployFailure.inRun(call, app, () -> new InstanceService().reportingTo(call.progress())
                    .restart(instanceId(call), triggerOf(call.surface())));
                InstanceKindHandler kind = InstanceKinds.handlerOf(app);
                call.reportStepDone((kind == null ? InstanceKindHandler.RESTARTED : kind.restarted())
                    .withArg("name", InstanceModel.nameOf(app)));
                return null;
            });
        // The panel's stop, a background run as its restart is.
        OperationHandlers.attach(InstanceOperations.STOP_NOW).source(SUBJECTS)
            .applies(InstanceOperationHandlers::runs)
            .availability(MoveWork.NOT_MOVING)
            .handle(call -> {
                powerInRun(call, HohenheimMicrocopy.INSTANCE.of("stopped_toast")
                    .withArg("name", InstanceModel.nameOf(call.subject())), () -> stop(call));
                return null;
            });
        Availability<Row> backupAvailability = (row, access) -> InstanceBackups.backupRefusal(row);
        // The synchronous holder must settle the prerequisite refusal under the carried invocation.
        OperationHandlers.attach(InstanceOperations.BACKUP).source(SUBJECTS)
                .applies(InstanceOperationHandlers::runs)
                .availability(Availability.judgedByHandler(backupAvailability))
            .handle(InstanceOperationHandlers::backup);
        // A restart of Hohenheim while its copies are sent follows the backup's helper again from what its run kept.
        OperationHandlers.attach(InstanceOperations.BACK_UP_NOW).source(SUBJECTS)
                .applies(InstanceOperationHandlers::runs)
                .availability(backupAvailability)
                // A run's snapshot and send steps and its heading name the app's folders and its storage as they
                // stand when it starts (board FO144 5a); a finished run keeps those words. Its keep step says what it
                // will remove before it runs, by the keep rule the Backups tab's own sentence reads.
                .namesStep("snapshot", (app, none) -> InstanceBackups.snapshotStepOf(Objects.requireNonNull(app)))
                .namesStep("send", (app, none) -> InstanceBackups.sendStepOf(Objects.requireNonNull(app)))
                .titles((app, none) -> InstanceBackups.runTitleOf(Objects.requireNonNull(app)))
                .plansStep("keep", (app, none) -> InstanceBackups.keepPlanOf(Objects.requireNonNull(app)))
                .resumes(run -> {
                    if (run.state().get(InstanceOperationHandlers.FOLLOWED_BACKUP) instanceof Number backup) {
                        Row app = resumedApp(run.subjectKey());
                        Microcopy done = app == null ? null : InstanceBackups.runDoneTitleOf(app);
                        if (done != null) {
                            run.reportSucceededTitle(done);
                        }
                        try {
                            BorgBackups.followAgain(backup.intValue(), backupRun(run));
                        } catch (InterruptedException stopping) {
                            Thread.currentThread().interrupt();
                        }
                    }
                })
            .handle(call -> {
                // Its heading once done (board FO144 5b) is said by the words of its start, as its title is.
                Microcopy done = InstanceBackups.runDoneTitleOf(call.subject());
                if (done != null) {
                    call.reportSucceededTitle(done);
                }
                return new InstanceBackups(new InstanceService(), refused ->
                    new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE, "Backup prerequisite refused",
                        StoredRefusalWords.wordsOf(refused)).asFinalReport()).backupNow(instanceId(call),
                    backupRun(call));
            });
        // Only an app whose source is bound to a git provider has somewhere to register a webhook; the provider kind
        // and a working HTTPS address decide whether it can now (GitWebhookProvisioning).
        OperationHandlers.attach(InstanceOperations.CONNECT_WEBHOOK).source(SUBJECTS)
                .applies(row -> authored(row) && GitWebhookProvisioning.applies(row))
                .availability((row, access) -> GitWebhookProvisioning.refusal(row))
            .handle(call -> GitWebhookProvisioning.connect(instanceId(call)));
        OperationHandlers.attach(InstanceOperations.SNAPSHOT).source(SUBJECTS)
                .applies(InstanceOperationHandlers::runs)
            .handle(InstanceOperationHandlers::snapshot);
        // A generated instance's console is its product's (GameDomains sends through InstanceConsoles directly).
        OperationHandlers.attach(InstanceOperations.CONSOLE_COMMAND).source(SUBJECTS)
            .applies(InstanceOperationHandlers::runs)
            .handle(InstanceOperationHandlers::consoleCommand);
        // A game action is a console line its app's package declares; the line goes through the console's writer.
        OperationHandlers.attach(InstanceOperations.GAME_ACTION).source(SUBJECTS)
            .applies(InstanceOperationHandlers::runs)
            .handle(call -> {
                InstanceOperations.GameActionInput input = call.input();
                return sendConsoleLine(call.subject(), GameActions.line(call.subject(), input == null
                    ? new InstanceOperations.GameActionInput(null, null, null) : input));
            });
        // The Play tab's cards as a manager arranged them, read against the cards the package declares now.
        OperationHandlers.attach(InstanceOperations.ARRANGE_CARDS).source(SUBJECTS)
            .applies(InstanceOperationHandlers::runs)
            .handle(call -> {
                arrangeCards(call.subject(), call.input());
                return null;
            });
        // AIDEV-NOTE: a background run; what refuses it at once is asked here, before the run starts, so a refused
        // rollback answers in the engine's own words on the surface that asked and mints no run: nothing kept to go
        // back to, read for every asked application in one go. The engine still refuses it under its lock.
        OperationHandlers.attach(InstanceOperations.ROLLBACK).source(SUBJECTS)
            .applies(instance -> authored(instance)
                && InstanceKinds.isReleaseManaged(instance.get(InstanceModel.KIND)))
            .availability(Availability.keyed((Row instance) -> instance.get(InstanceModel.ID),
                ReleaseEngine::rollbackRefusals))
            .handle(call -> {
                DeployFailure.inRun(call, call.subject(),
                    () -> ReleaseEngine.rollback(instanceId(call), triggerOf(call.surface())));
                call.reportStepDone(HohenheimMicrocopy.DEPLOYMENTS.of("rollback_done"));
                return null;
            });
        // Offered where a roll back is: refused at once, in the roll back's own words, while nothing is kept.
        OperationHandlers.attach(InstanceOperations.DROP_KEPT_RELEASE).source(SUBJECTS)
            .applies(instance -> authored(instance)
                && InstanceKinds.isReleaseManaged(instance.get(InstanceModel.KIND)))
            .availability(Availability.keyed((Row instance) -> instance.get(InstanceModel.ID),
                ReleaseEngine::rollbackRefusals))
            .handle(call -> {
                ReleaseEngine.dropKept(instanceId(call));
                return null;
            });
        // AIDEV-NOTE: the panel's deploy, a background run (START answers the API and a schedule in the call). What
        // refuses it at once is asked here, before a run starts, for every asked instance in one go: an attached
        // database that is not ready, or a deploy of it already under way. The funnel asks the admission again in
        // the run, where a refusal ends the run REFUSED in its own words.
        OperationHandlers.attach(InstanceOperations.DEPLOY).source(SUBJECTS)
            .applies(InstanceOperationHandlers::authored)
            .availability(Availability.keyed((Row instance) -> instance.get(InstanceModel.ID),
                InstanceOperationHandlers::deployRefusals))
            // A move already in progress blocks admission before a command or run can start. The service rechecks
            // under its claim in case a move began meanwhile.
            .availability(MoveWork.NOT_MOVING)
            .handle(call -> {
                InstanceService.Deployed[] deployed = new InstanceService.Deployed[1];
                DeployFailure.inRun(call, call.subject(),
                    () -> deployed[0] = new InstanceService().reportingTo(call.progress())
                        .deployTelling(instanceId(call), triggerOf(call.surface())));
                // A deploy that changed nothing says so and why, never "Deployed" (S1).
                Microcopy unchanged = deployed[0] == null ? null : deployed[0].unchanged();
                call.reportStepDone(unchanged != null ? unchanged : HohenheimMicrocopy.DEPLOYMENTS.of("deploy_done"));
                return null;
            });
        // An ISO per drive through its record: each attach puts one more in a drive of its own (an installer and its
        // driver disc), the detach empties them all. A refusal says why in words, never that the app is not there.
        OperationHandlers.attach(InstanceOperations.CONNECT_COMPUTER).source(SUBJECTS)
            .applies(ComputerBackupsKind::isPlace)
            .handle(call -> {
                UUID account = call.access() == null ? null : call.access().accountId();
                if (account == null) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("computer_key_needs_account"));
                }
                ComputerBackups.connect(call.subject(), account, call.input().public_key());
                return null;
            });
        OperationHandlers.attach(InstanceOperations.MAKE_COMPUTER_LINE).source(SUBJECTS)
            .applies(ComputerBackupsKind::isPlace)
            .handle(call -> {
                UUID account = call.access() == null ? null : call.access().accountId();
                if (account == null) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("computer_key_needs_account"));
                }
                return ComputerConnectLinks.make(call.subject(), account);
            });
        OperationHandlers.attach(InstanceOperations.MAKE_FILES_LINE).source(SUBJECTS)
            .applies(place -> ComputerBackupsKind.isPlace(place) && ComputerBackups.begun(place.get(InstanceModel.ID)))
            .handle(call -> {
                UUID account = call.access() == null ? null : call.access().accountId();
                if (account == null) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("computer_key_needs_account"));
                }
                return ComputerConnectLinks.make(call.subject(), account, true);
            });
        OperationHandlers.attach(InstanceOperations.PUT_PLACE_BACK).source(SUBJECTS)
            .applies(place -> ComputerBackupsKind.isPlace(place)
                && ComputerCare.hasCopies(place.get(InstanceModel.ID)))
            .handle(call -> {
                int placeId = instanceId(call);
                Instant copy = ComputerCare.putBack(placeId, RawValues.parsedInt(call.input().copy()));
                // It writes files and no record of the app, so the history knows of it only by what is said here.
                History.event(Models.get(InstanceModel.class), placeId, Change.fact(
                    HohenheimActivityAction.PLACE_PUT_BACK, Map.of(HohenheimActivityAction.COPY_KEY, copy)));
                return null;
            });
        OperationHandlers.attach(InstanceOperations.MAKE_PLACE_ROOM).source(SUBJECTS)
            .applies(place -> ComputerBackupsKind.isPlace(place) && ComputerBackups.begun(place.get(InstanceModel.ID)))
            .handle(call -> {
                ComputerCare.makeRoom(instanceId(call));
                History.event(Models.get(InstanceModel.class), instanceId(call),
                    Change.fact(HohenheimActivityAction.PLACE_ROOM_MADE));
                return null;
            });
        OperationHandlers.attach(InstanceOperations.LEAVE_REMOVAL).source(SUBJECTS)
            .applies(place -> ComputerBackupsKind.isPlace(place)
                && ComputerCare.toldOfRemoval(place.get(InstanceModel.ID)))
            .handle(call -> {
                ComputerCare.leave(instanceId(call));
                return null;
            });
        OperationHandlers.attach(InstanceOperations.DISCONNECT_COMPUTER).source(SUBJECTS)
            .applies(place -> ComputerBackupsKind.isPlace(place)
                && ComputerBackups.keyOf(place.get(InstanceModel.ID)) != null)
            .handle(call -> {
                ComputerBackups.disconnect(instanceId(call));
                return null;
            });
        OperationHandlers.attach(InstanceOperations.ATTACH_INSTALL_MEDIA).source(SUBJECTS)
            .applies(InstanceOperationHandlers::bootsInstallMedia)
            .notApplicable(instance -> installMediaRefusal(instance, "install_media_not_a_machine"))
            .inputScope(InstanceOperationHandlers::hostMedia)
            .handle(call -> {
                int instanceId = instanceId(call);
                new InstanceDevices().attachInstallMedia(instanceId,
                    Objects.requireNonNull(call.input(), "the attach has its input").installMedia());
                History.event(Models.get(InstanceModel.class), instanceId,
                    Change.fact(HohenheimActivityAction.DEVICE_ATTACHED));
                return null;
            });
        OperationHandlers.attach(InstanceOperations.DETACH_INSTALL_MEDIA).source(SUBJECTS)
            .applies(Applicability.batch((instances, access, source) -> byInstallMedia(instances,
                (instance, held) -> held && authored(instance))))
            .notApplicable(instance -> installMediaRefusal(instance, "install_media_drive_empty"))
            .handle(call -> {
                int instanceId = instanceId(call);
                new InstanceDevices().detachInstallMedia(instanceId);
                History.event(Models.get(InstanceModel.class), instanceId,
                    Change.fact(HohenheimActivityAction.DEVICE_DETACHED));
                return null;
            });
        OperationHandlers.attach(InstanceOperations.INSTALL).source(SUBJECTS)
            .applies(instance -> authored(instance) && instance.get(InstanceModel.TEMPLATE_ID) != null
                && !InstanceModel.INSTALL_NONE.equals(instance.get(InstanceModel.INSTALL_STATE))
                && !InstanceModel.INSTALL_INSTALLED.equals(instance.get(InstanceModel.INSTALL_STATE)))
            .handle(call -> {
                new InstanceInstalls().install(instanceId(call));
                return null;
            });
        OperationHandlers.attach(InstanceOperations.REINSTALL).source(SUBJECTS)
            .applies(instance -> authored(instance) && instance.get(InstanceModel.TEMPLATE_ID) != null
                && (InstanceModel.INSTALL_INSTALLED.equals(instance.get(InstanceModel.INSTALL_STATE))
                    || InstanceModel.INSTALL_FAILED.equals(instance.get(InstanceModel.INSTALL_STATE))))
            .handle(call -> {
                new InstanceInstalls().reinstall(instanceId(call));
                return null;
            });
        OperationHandlers.attach(InstanceOperations.MOVE_VOLUMES).source(SUBJECTS)
            .applies(instance -> ContainerVolumeMoves.unmoved(instance))
            .handle(call -> new ContainerVolumeMoves().move(instanceId(call)));
        // Applies while a remake kept an old volume of the app (its health names each), or a restore left what it made
        // (its read names each, InstanceSnapshots.removeLeft); one a container still mounts is refused by its daemon,
        // named.
        OperationHandlers.attach(InstanceOperations.DROP_OLD_VOLUMES).source(SUBJECTS)
            .applies(instance -> !KeptOldVolumes.of(instance).isEmpty() || InstanceSnapshots.keepsLeft(instance))
            .handle(call -> KeptOldVolumes.remove(instanceId(call))
                + InstanceSnapshots.removeLeft(new InstanceService(), instanceId(call)));
        OperationHandlers.attach(InstanceOperations.CAPTURE_TEMPLATE).source(SUBJECTS)
            .applies(instance -> authored(instance)
                && InstanceModel.STATUS_STOPPED.equals(instance.get(InstanceModel.STATUS))
                && capturable(instance))
            // An app it does not apply to is named and refused in words, never "nothing here is named" (R9): which
            // kinds become a template this way, or that it stops first.
            .notApplicable(InstanceOperationHandlers::captureRefusal)
            .handle(call -> new InstanceTemplateCapture().capture(instanceId(call)));
        // Dead, with the reason on screen, for an app containers take their image from (new 2026-11-23: this
        // operation had no availability before); the service refuses a direct invoke in the same words.
        OperationHandlers.attach(InstanceOperations.DESTROY_WITH_DATA).source(SUBJECTS)
            .applies(InstanceOperationHandlers::authored)
            .availability(Availability.batch((instances, access) -> DeleteImpact.applicationsFollowed(instances)))
            .availability(MoveWork.NOT_MOVING)
            .handle(call -> {
                List<String> backups = backupKeys(instanceId(call));
                new InstanceService().destroyWithData(instanceId(call));
                // Its record goes to the trash as every delete's does; its folders do not: said, never left to "moved
                // to the trash" alone (R10 Q9).
                OperationTold.tell(HohenheimMicrocopy.INSTANCE.of("deleted_data_gone"));
                tellBackupsKept(backups, call.access());
                return 1;
            });
        // The teardown funnel owns the accountability (the release engine, preview expiry and database teardown
        // record the same verb); generated rows are destroyed by their owning tier, never from an instance list. This
        // is the operator's own Delete, the one REQUESTED destroy: it retries an unfinished one past its budget. Its
        // dead reason is the permission's first, then the containers that take their image from an app.
        OperationHandlers.attach(InstanceOperations.DELETE).source(SUBJECTS)
            .applies(InstanceOperationHandlers::authored)
            .availability(Availability.<Row>batch(InstanceOperationHandlers::deleteRefusals))
            .availability(MoveWork.NOT_MOVING)
            .handle(call -> {
                List<String> backups = backupKeys(instanceId(call));
                new InstanceService().destroy(instanceId(call), UnfinishedDestroys.Policy.REQUESTED);
                tellBackupsKept(backups, call.access());
                return 1;
            });
        OperationHandlers.attach(InstanceOperations.MIGRATE).source(SUBJECTS)
            // An app made of releases has no container of its own to move: no surface offers it (a master is told so of
            // its server's app), and a call naming one is answered why, with what does work.
            .applies(app -> InstanceMigrations.releasesRefusal(app) == null && !InstanceKinds.runsNothing(app))
            .notApplicable(app -> new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE, "instance "
                + app.get(InstanceModel.ID) + " is made of releases", InstanceMigrations.releasesRefusal(app)))
            .preflight((app, input) -> InstanceMigrations.checkTarget(app.get(InstanceModel.ID), targetHost(input),
                input.database_server()))
            .handle(InstanceOperationHandlers::migrate);
        // A move to another server of the cluster: the app's own server runs it (cluster AppMoves).
        OperationHandlers.attach(InstanceOperations.MOVE_TO_SERVER).source(SUBJECTS)
            .applies(app -> !InstanceKinds.runsNothing(app))
            .handle(AppMoves::move);
        OperationHandlers.attach(InstanceOperations.EXEC).source(SUBJECTS)
            .applies(InstanceOperationHandlers::runs)
            .handle(InstanceOperationHandlers::exec);
        // A restart of Hohenheim during a command of hours follows it again from what its run kept.
        OperationHandlers.attach(InstanceOperations.EXEC_IN_BACKGROUND).source(SUBJECTS)
            .applies(InstanceOperationHandlers::runs)
            .resumes(InstanceOperationHandlers::execFollowedAgain)
            .handle(InstanceOperationHandlers::execInBackground);
        // Only an app whose template declares an update script is offered it: a fact of the operation, so a master
        // is told it as this server's offer of its app (CarriedOperations.OFFERS), never a guess of its own.
        OperationHandlers.attach(InstanceOperations.APP_UPDATE).source(SUBJECTS)
                .applies(((Applicability<Row>) InstanceOperationHandlers::authored).and(Applicability.keyed(
                    instance -> instance.get(InstanceModel.TEMPLATE_ID) instanceof Integer id ? id : null,
                    InstanceAppUpdates::withUpdateScript)))
            .handle(InstanceOperationHandlers::appUpdate);
        // The app's own reads and writes, each through the service the API route reaches, which asks its capability
        // again (console for the log, config for a variable write).
        OperationHandlers.attach(InstanceLogOperations.READ_LOG).source(SUBJECTS)
            .applies(InstanceOperationHandlers::runs)
            .handle(call -> InstanceConsoles.tail(instanceId(call), InstanceConsoles.tailLines(
                call.input() == null ? null : call.input().lines()), call.subjectAccess()));
        OperationHandlers.attach(InstanceVariableOperations.LIST_VARIABLES).source(SUBJECTS)
            .applies(InstanceOperationHandlers::authored)
            .handle(call -> new InstanceVariableOperations.Variables(InstanceVariables.listed(
                Models.get(InstanceVariableModel.class).findByInstanceId(instanceId(call)))));
        // An app's variables are rows of their own, never a field of its form: a read of the app names the call that
        // lists them (plain ones with their values, secret ones as set) to whoever may read them. A game app's read
        // says its package's actions and its server's figures too (GameReads), to whoever reads the app. Its status is
        // said by its listed lines (LISTED), the read's and the list's alike.
        RecordReadLines.register(InstanceModel.MODEL_ID, InstanceOperationHandlers.class, (asked, access) -> {
            Map<String, List<RecordReadLines.Line>> lines = new HashMap<>();
            Map<Boolean, List<Row>> byWorkload = KeyedRows.byText(Models.get(InstanceModel.class).find(),
                InstanceModel.ID, asked).values().stream().flatMap(List::stream)
                .collect(Collectors.partitioningBy(app -> !InstanceKinds.runsNothing(app)));
            // An app that runs nothing says what its kind knows of it, and none of what follows.
            for (Row app : byWorkload.get(false)) {
                InstanceKindHandler handler = InstanceKinds.handlerOf(app);
                if (handler != null) {
                    lines.put(String.valueOf((Object) app.get(InstanceModel.ID)),
                        new ArrayList<>(handler.readLines(app, access)));
                }
            }
            List<Row> apps = byWorkload.get(true);
            List<String> keys = apps.stream().map(app -> String.valueOf((Object) app.get(InstanceModel.ID))).toList();
            if (InstanceVariableOperations.LIST_VARIABLES.gate().admits(access)) {
                for (String key : keys) {
                    lines.put(key, new ArrayList<>(List.of(new RecordReadLines.Line("variables", "list kind="
                        + AssistantNoun.of(InstanceVariableModel.MODEL_ID) + " of="
                        + RecordCodes.nameUnjudged(InstanceModel.MODEL_ID, key)))));
                }
            }
            // How files get in (SFTP, or that it is off and who turns it on), to whoever may read the app's files.
            if (InstanceFileOperations.READ.gate().admits(access)) {
                HohenheimSftp.waysIn(keys, access, InstanceFileOperations.WRITE.gate().admits(access))
                    .forEach((key, way) -> lines.computeIfAbsent(key, nothing -> new ArrayList<>())
                        .add(new RecordReadLines.Line(FILES_LINE, access.text(way))));
            }
            GameReads.lines(keys, access).forEach((key, more) ->
                lines.computeIfAbsent(key, nothing -> new ArrayList<>()).addAll(more));
            boolean admin = HohenheimAccess.isAdmin(access);
            stopLines(apps, access).forEach((key, line) ->
                lines.computeIfAbsent(key, nothing -> new ArrayList<>()).add(line));
            memoryLines(apps, access).forEach((key, line) ->
                lines.computeIfAbsent(key, nothing -> new ArrayList<>()).add(line));
            backupLines(apps, access).forEach((key, line) ->
                lines.computeIfAbsent(key, nothing -> new ArrayList<>()).add(line));
            // Whether its backups come in time: told overdue, said to need none, or no schedule backing it up.
            BackupSchedules.lines(apps, access).forEach((key, line) ->
                lines.computeIfAbsent(key, nothing -> new ArrayList<>()).add(line));
            // Whether its backups share drives with its data, to an operator: the storage on this machine is theirs.
            if (admin) {
                for (Row app : apps) {
                    Microcopy beside = AreaStorages.besideData(app);
                    if (beside != null) {
                        lines.computeIfAbsent(String.valueOf((Object) app.get(InstanceModel.ID)),
                            nothing -> new ArrayList<>()).add(new RecordReadLines.Line(BESIDE_DATA, access.text(beside)));
                    }
                }
            }
            volumeLines(apps, access).forEach((key, more) ->
                lines.computeIfAbsent(key, nothing -> new ArrayList<>()).addAll(more));
            // The copies its releases took of its kept folders, each kept as a snapshot until it is deleted.
            ReleaseCopies.readLines(apps, access).forEach((key, line) ->
                lines.computeIfAbsent(key, nothing -> new ArrayList<>()).add(line));
            // Its address, as its server knows it now (GuestAddresses, the read its page's Network card makes), for a
            // running guest that is reached on its own address.
            for (Row app : apps) {
                if (InstanceModel.STATUS_RUNNING.equals(app.get(InstanceModel.STATUS)) && GuestAddresses.readable(app)) {
                    lines.computeIfAbsent(String.valueOf((Object) app.get(InstanceModel.ID)),
                        nothing -> new ArrayList<>()).add(new RecordReadLines.Line(ADDRESSES_LINE,
                            access.text(GuestAddresses.said(GuestAddresses.of(app)))));
                }
            }
            // The devices of its server it holds, each by its code with its state, to whoever reads the app.
            HostDevices.appLines(apps, access).forEach((key, more) ->
                lines.computeIfAbsent(key, nothing -> new ArrayList<>()).addAll(more));
            // What a container's root disk limit means inside it, where its pool is a btrfs one: df shows the pool.
            List<Row> poolRoots = apps.stream().filter(app -> {
                InstanceKindHandler handler = InstanceKinds.handlerOf(app);
                return handler != null && handler.rootIsPoolFolder();
            }).toList();
            IncusPools.rootDiskLines(poolRoots, access).forEach((key, line) ->
                lines.computeIfAbsent(key, nothing -> new ArrayList<>()).add(line));
            // Whether a machine that asks for Secure Boot runs with it, as its server's helper establishes it now.
            MachineFirmware.readLines(apps, access).forEach((key, line) ->
                lines.computeIfAbsent(key, nothing -> new ArrayList<>()).add(line));
            // The storage pool a guest's disks are on, to an operator: only an operator chooses it (IncusPools). And
            // the ISOs in its drives: only an operator puts one in (InstanceDevices.attachCdrom).
            if (admin) {
                IncusPools.guestLines(apps, access).forEach((key, line) ->
                    lines.computeIfAbsent(key, nothing -> new ArrayList<>()).add(line));
                InstanceDevices.driveLines(apps, access).forEach((key, more) ->
                    lines.computeIfAbsent(key, nothing -> new ArrayList<>()).addAll(more));
                // What a machine imported from a Proxmox backup took over from it and what not, to an operator: the
                // same sentences its create said (ProxmoxContainerConfig), against its settings as they stand.
                importedLines(apps, access).forEach((key, more) ->
                    lines.computeIfAbsent(key, nothing -> new ArrayList<>()).addAll(more));
            }
            // A database it uses that does not serve (its server stopped or failed) is said, in the verdict's words.
            DatabasePower.appLines(apps, access).forEach((key, more) ->
                lines.computeIfAbsent(key, nothing -> new ArrayList<>()).addAll(more));
            // A restored app that waits for its database says what for, each database's nearest dump, and the calls
            // that follow, to whoever reads the app (RestoreWaits).
            RestoreWaits.lines(apps, access).forEach((key, more) ->
                lines.computeIfAbsent(key, nothing -> new ArrayList<>()).addAll(more));
            // What its restores left, kept or not removable, to whoever may remove it (InstanceSnapshots.removeLeft).
            if (InstanceOperations.DROP_OLD_VOLUMES.gate().admits(access)) {
                InstanceSnapshots.leftReadLines(apps, access).forEach((key, more) ->
                    lines.computeIfAbsent(key, nothing -> new ArrayList<>()).addAll(more));
            }
            // An app still on named volumes says it moves first, and how, to whoever may move it.
            if (InstanceOperations.MOVE_VOLUMES.gate().admits(access)) {
                for (Row app : apps) {
                    Microcopy move = ContainerVolumeMoves.toMove(InstanceModel.MODEL_ID, app.get(InstanceModel.ID));
                    if (move != null) {
                        lines.computeIfAbsent(String.valueOf((Object) app.get(InstanceModel.ID)),
                            nothing -> new ArrayList<>()).add(new RecordReadLines.Line(MUST_MOVE, access.text(move)));
                    }
                }
            }
            // What a move away left here says until when it forwards the app's addresses, and to which server.
            MoveForwards.lines(keys, access).forEach((key, line) ->
                lines.computeIfAbsent(key, nothing -> new ArrayList<>()).add(line));
            // A card on a network of its own its running guest could not bring up says so until it starts again.
            OwnNetworks.appLines(apps, access).forEach((key, more) ->
                lines.computeIfAbsent(key, nothing -> new ArrayList<>()).addAll(more));
            return lines;
        });
        RecordReadLines.registerListed(InstanceModel.MODEL_ID, InstanceOperationHandlers.class,
            Set.of(InstanceModel.STATUS.getName()), LISTED);
        OperationHandlers.attach(InstanceVariableOperations.SET_VARIABLE).source(SUBJECTS)
            .applies(InstanceOperationHandlers::authored)
            .handle(InstanceOperationHandlers::setVariable);
        OperationHandlers.attach(InstanceVariableOperations.UNSET_VARIABLE).source(SUBJECTS)
            .applies(InstanceOperationHandlers::authored)
            .handle(InstanceOperationHandlers::unsetVariable);
        OperationHandlers.attach(InstanceVariableOperations.GENERATE_SECRET).source(SUBJECTS)
            .applies(InstanceOperationHandlers::authored)
            .handle(InstanceOperationHandlers::generateSecret);
        OperationHandlers.attach(InstanceVariableOperations.SET_VARIABLES).source(SUBJECTS)
            .applies(InstanceOperationHandlers::authored)
            .handle(InstanceOperationHandlers::setVariables);
        // A template's questions answered again on its app (its Startup tab): the variables its create wrote.
        OperationHandlers.attach(InstanceVariableOperations.SAVE_STARTUP).source(SUBJECTS)
            .applies(instance -> authored(instance) && InstanceStartup.asks(instance))
            .inputScope(InstanceStartup::inputScope)
            .handle(InstanceStartup::save);
        // Sessions, offered and never invoked: their sockets ask offered() (see InstanceOperations.OPEN_SHELL).
        OperationHandlers.attach(InstanceOperations.OPEN_SHELL).applies(InstanceOperationHandlers::runs)
            .handle(InstanceOperationHandlers::session);
        OperationHandlers.attach(InstanceOperations.OPEN_FRAMEBUFFER)
            .applies(instance -> authored(instance)
                && VmKind.ID.toString().equals(instance.get(InstanceModel.KIND)))
            .handle(InstanceOperationHandlers::session);
        SchedulePlacements.place(InstanceOperations.START);
        SchedulePlacements.place(InstanceOperations.STOP);
        SchedulePlacements.place(InstanceOperations.RESTART);
        // A failed scheduled backup alerts as every schedule's failing run does, once when it starts (ScheduleAlerts).
        SchedulePlacements.place(InstanceOperations.BACKUP);
        SchedulePlacements.place(InstanceOperations.SNAPSHOT);
        SchedulePlacements.place(InstanceOperations.CONSOLE_COMMAND);
        SchedulePlacements.place(InstanceOperations.APP_UPDATE);
        SchedulePlacements.place(InstanceOperations.EXEC);
    }

    private InstanceOperationHandlers() {
    }

    /**
     * What each app's host books for an app that sets no reserved memory: all of its maximum, which is what a new app's
     * room check counts it at, while its own reserved memory field alone reads "not set" (R3: AP206 counted at 512 MB).
     *
     * @return per key of such an app, its line in the reader's words; none for an app booking nothing itself
     */
    private static @NonNull Map<String, RecordReadLines.Line> memoryLines(@NonNull List<Row> apps,
                                                                         @NonNull AccessContext access) {
        Map<String, RecordReadLines.Line> lines = new HashMap<>();
        for (Row app : apps) {
            long booked = InstanceCapacity.bookedMbOf(app);
            if (booked <= 0 || InstanceCapacity.reservesExplicitly(app)) continue;
            lines.put(String.valueOf((Object) app.get(InstanceModel.ID)), new RecordReadLines.Line("memory booked",
                access.text(HohenheimMicrocopy.INSTANCE_STARTUP.of("memory_booked_unreserved")
                    .withArg("booked", ByteUnit.MEGABYTE.bytes(booked)))));
        }
        return lines;
    }

    /** @return per key of an app imported from a Proxmox backup, its sentences of that backup in the reader's words */
    private static @NonNull Map<String, List<RecordReadLines.Line>> importedLines(@NonNull List<Row> apps,
                                                                                 @NonNull AccessContext access) {
        Map<String, List<RecordReadLines.Line>> lines = new HashMap<>();
        for (Row app : apps) {
            String config = app.get(InstanceModel.IMPORTED_CONFIG);
            if (config == null) continue;
            lines.put(String.valueOf((Object) app.get(InstanceModel.ID)), ProxmoxContainerConfig.parse(config)
                .lines(InstanceModel.settingsOf(app)).stream()
                .map(line -> new RecordReadLines.Line(FROM_BACKUP, access.text(line))).toList());
        }
        return lines;
    }

    /**
     * Where each app that chose no storage of its own backs up to: the installation's default, which its own backup
     * target field alone reads as "not set" (R6: a new app was refused while the default existed).
     *
     * @return per key of such an app, its line in the reader's words; none while no default storage exists
     */
    private static @NonNull Map<String, RecordReadLines.Line> backupLines(@NonNull List<Row> apps,
                                                                         @NonNull AccessContext access) {
        Map<String, RecordReadLines.Line> lines = new HashMap<>();
        List<Row> following = apps.stream().filter(app -> app.get(InstanceModel.BACKUP_TARGET_ID) == null).toList();
        // The default is one storage for them all: resolved once, whatever the number of apps.
        InstanceBackups.Target fallback = following.isEmpty() ? null : InstanceBackups.targetOf(following.getFirst());
        if (fallback == null) return lines;
        String target = RecordCodes.nameUnjudged(BackupTargetModel.MODEL_ID, String.valueOf(fallback.id())) + " "
            + fallback.name();
        RecordReadLines.Line line = new RecordReadLines.Line("backups go to", access.text(
            HohenheimMicrocopy.INSTANCE.of("backup_target_default").withArg("target", target)));
        for (Row app : following) lines.put(String.valueOf((Object) app.get(InstanceModel.ID)), line);
        return lines;
    }

    /**
     * What each app that keeps Hohenheim folders says of them: how its backups and snapshots hold it still for the
     * snapshot's instant (its kind's say, its game package's in it), then each folder by its name and code: where it is
     * mounted, its use against its size limit or that it has none, and how its files are written where that is said
     * (overwritten in place, or that its host's storage copies on every write where its kind would have it otherwise).
     *
     * @return per key of such an app, its lines in the reader's words; three reads whatever the number of apps
     */
    private static @NonNull Map<String, List<RecordReadLines.Line>> volumeLines(@NonNull List<Row> apps,
                                                                               @NonNull AccessContext access) {
        Map<String, List<RecordReadLines.Line>> lines = new HashMap<>();
        if (apps.isEmpty()) return lines;
        Map<Integer, List<Row>> volumes = new HashMap<>();
        for (Row volume : Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.INSTANCE_ID.in(
                apps.stream().map(app -> (Integer) app.get(InstanceModel.ID)).toList())).all()) {
            volumes.computeIfAbsent(volume.get(InstanceVolumeModel.INSTANCE_ID), nothing -> new ArrayList<>())
                .add(volume);
        }
        if (volumes.isEmpty()) return lines;
        Map<Integer, GamePackage> packages = GamePackages.of(apps);
        Map<Integer, Row> hosts = HostModel.hostsByStoredId(apps.stream()
            .map(app -> (Integer) app.get(InstanceModel.HOST_ID)).toList());
        for (Row app : apps) {
            Integer id = app.get(InstanceModel.ID);
            InstanceKindHandler handler = InstanceKinds.handlerOf(app);
            if (!volumes.containsKey(id) || handler == null) continue;
            List<RecordReadLines.Line> said = new ArrayList<>();
            GamePackage declared = packages.get(id);
            Row host = hosts.get((Integer) app.get(InstanceModel.HOST_ID));
            said.add(new RecordReadLines.Line("backups taken", access.text(BackupWhileRunning.howTaken(app, handler,
                declared, volumes.get(id), host))));
            for (Row volume : volumes.get(id)) {
                said.add(InstanceVolumes.readLine(volume, RecordCodes.nameUnjudged(InstanceVolumeModel.MODEL_ID,
                    String.valueOf((Object) volume.get(InstanceVolumeModel.ID))), handler.volumesOverwrittenInPlace(),
                    host, access));
            }
            lines.put(String.valueOf(id), said);
        }
        return lines;
    }

    /**
     * What stops each app and whose setting that is: its own, else its template's; the app's own stop command field
     * alone reads "not set" for one its template stops, which is not what applies (a real import's finding).
     *
     * AIDEV-NOTE: the grace is said only where the app or its template sets one; the default grace is no fact of this
     * app, as an unset limit reads "not set" (a customer's read holds no number of Hohenheim's own).
     *
     * @return per key, its stop line in the reader's words; one more read whatever the number of apps
     */
    private static @NonNull Map<String, RecordReadLines.Line> stopLines(@NonNull List<Row> apps,
                                                                       @NonNull AccessContext access) {
        Map<String, RecordReadLines.Line> lines = new HashMap<>();
        if (apps.isEmpty()) return lines;
        Set<Integer> templateIds = new HashSet<>();
        for (Row app : apps) {
            if (app.get(InstanceModel.TEMPLATE_ID) instanceof Integer templateId) templateIds.add(templateId);
        }
        Map<Integer, Row> templates = new HashMap<>();
        if (!templateIds.isEmpty()) {
            for (Row template : Models.get(InstanceTemplateModel.class).find()
                    .where(InstanceTemplateModel.ID.in(templateIds)).all()) {
                templates.put(template.get(InstanceTemplateModel.ID), template);
            }
        }
        for (Row app : apps) {
            Integer templateId = app.get(InstanceModel.TEMPLATE_ID);
            WorkloadStop stop = WorkloadStop.of(app, templateId == null ? null : templates.get(templateId));
            Microcopy said;
            if (stop.command() == null) {
                said = HohenheimMicrocopy.INSTANCE_STARTUP.of("startup_stop_signal");
            } else if (stop.templates()) {
                said = HohenheimMicrocopy.INSTANCE_STARTUP.of("startup_stop_template")
                    .withArg("command", stop.command()).withArg("template",
                        RecordCodes.nameUnjudged(InstanceTemplateModel.MODEL_ID, String.valueOf(templateId)));
            } else {
                said = HohenheimMicrocopy.INSTANCE_STARTUP.of("startup_stop_own").withArg("command", stop.command());
            }
            if (stop.graceSet()) {
                said = HohenheimMicrocopy.INSTANCE_STARTUP.of("startup_stop_grace").withArg("how", said)
                    .withArg("grace", Duration.ofSeconds(stop.graceSeconds()));
            }
            lines.put(String.valueOf((Object) app.get(InstanceModel.ID)),
                new RecordReadLines.Line("stops by", access.text(said)));
        }
        return lines;
    }

    /** Loads the class, attaching the handlers and placements; idempotent. */
    public static void init() {
        // The static initializer did the work.
    }

    /**
     * @return the trigger a deploy asked from {@code surface} runs under
     * @throws IllegalStateException for a surface that names no trigger
     */
    public static @NonNull DeployTrigger triggerOf(@NonNull PlacementSurface surface) {
        DeployTrigger trigger = TRIGGERS.get(surface.id());
        if (trigger == null) {
            throw new IllegalStateException("No deploy trigger is declared for the surface " + surface.id()
                + "; it decides whether a stopped workload may start, so it is never guessed");
        }
        return trigger;
    }

    /**
     * Whether {@code operation} is offered to the caller on the instance: its gate, its applicability and the caller's
     * authorization, the checks the operation's own invocation makes. A tab and the socket behind it both ask here, so
     * the tab shows exactly to whom the socket admits.
     */
    public static boolean offered(@NonNull Operation<Row, ?, ?> operation, @NonNull AccessContext access,
                                  @Nullable Row instance) {
        return instance != null
            && !(OperationPipeline.offer(operation, access, instance) instanceof OperationPipeline.Offer.Hidden);
    }

    /**
     * Whether a silent linked server's app offered {@code operation} to the caller as that server last told it: what
     * the app's page has, never what may be done now ({@link #offered}, which hides every operation while it is silent
     * and decides alone once it answers).
     *
     * @return false for this server's own app, and for one whose server answers
     */
    public static boolean offeredBeforeSilence(@NonNull Operation<Row, ?, ?> operation, @NonNull AccessContext access,
                                               @NonNull Row instance) {
        return instance instanceof HeldRow held && !PeerCalls.answers(held.peer())
            && operation.has(OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            && operation.gate().admits(access)
            && !(CarriedOperations.toldOffers(operation, List.of(held)).getFirst()
                instanceof OperationPipeline.Offer.Hidden);
    }

    /** {@link #offered(Operation, AccessContext, Row)} for a socket: its principal on the instance its route names. */
    public static boolean offered(@NonNull Operation<Row, ?, ?> operation, @Nullable Principal principal,
                                  @Nullable Integer instanceId) {
        return principal != null && instanceId != null && offered(operation, AccessContext.detached(principal),
            Models.get(InstanceModel.class).findById(instanceId));
    }

    /**
     * The handler of a session operation.
     *
     * @throws IllegalStateException always: a session opens through its socket, and no surface places it
     */
    private static <R> R session(@NonNull OperationCall<Row, Void> call) {
        throw new IllegalStateException("A session operation was invoked from " + call.surface().id()
            + ": its socket admits through offered(), and no surface places it");
    }

    private static boolean capturable(@NonNull Row instance) {
        InstanceKindHandler handler = InstanceKinds.handlerOf(instance);
        return handler != null && handler.supportsTemplateCapture();
    }

    /** @return why a capture does not apply to the app, in words naming it by its code and name */
    private static @NonNull DomainRefusal captureRefusal(@NonNull Row instance) {
        Integer id = instance.get(InstanceModel.ID);
        if (!authored(instance)) {
            return new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "instance " + id + " is generated");
        }
        String app = RecordCodes.nameUnjudged(InstanceModel.MODEL_ID, String.valueOf(id)) + " "
            + instance.get(InstanceModel.NAME);
        boolean kind = capturable(instance);
        return new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE, "instance " + id
            + (kind ? " is not stopped" : " is of a kind no template is captured from"),
            HohenheimMicrocopy.INSTANCE.of(kind ? "capture_stop_first" : "capture_kind_unsupported")
                .withArg("app", app));
    }

    /** @return whether the app is one of the operator's own of a kind with a drive to boot an ISO from */
    private static boolean bootsInstallMedia(@NonNull Row instance) {
        InstanceKindHandler kind = InstanceKinds.handlerOf(instance);
        return authored(instance) && kind != null && kind.supportsInstallMedia();
    }

    /**
     * @return why an install-media act does not apply to the app, in the words {@code said} names; a generated app
     *         is not found, as every act on one
     */
    private static @NonNull DomainRefusal installMediaRefusal(@NonNull Row instance, @NonNull String said) {
        Integer id = instance.get(InstanceModel.ID);
        if (!authored(instance)) {
            return new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "instance " + id + " is generated");
        }
        String app = RecordCodes.nameUnjudged(InstanceModel.MODEL_ID, String.valueOf(id)) + " "
            + instance.get(InstanceModel.NAME);
        return new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE, "instance " + id + ": " + said,
            HohenheimMicrocopy.INSTANCE_DEVICE.of(said).withArg("app", app));
    }

    /** @return the keys of the app's backups, every one its delete keeps */
    static @NonNull List<String> backupKeys(int instanceId) {
        return Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.INSTANCE_ID.eq(instanceId))
            .all().stream().map(backup -> String.valueOf((Object) backup.get(InstanceBackupModel.ID))).toList();
    }

    /**
     * Tells a delete's caller that the app's backups stay, by their codes: a delete removes none of them, and each
     * goes only by its own delete (R9: "delete with_data" left them unsaid).
     */
    static void tellBackupsKept(@NonNull List<String> backups, @Nullable AccessContext access) {
        if (backups.isEmpty()) return;
        Map<String, String> codes = access == null ? RecordCodes.codesUnjudged(InstanceBackupModel.MODEL_ID, backups)
            : RecordCodes.codes(InstanceBackupModel.MODEL_ID, backups, access);
        List<String> said = backups.stream().map(key -> codes.getOrDefault(key, key)).toList();
        OperationTold.tell(HohenheimMicrocopy.INSTANCE.of("backups_kept").withArg("count", said.size())
            .withArg("backups", String.join(", ", said)));
    }

    /**
     * Whether an operation applies to this instance at all: a generated instance (a product tier's lowered runtime) is
     * managed only through its owning record's surface, on every surface (the API never lists it either).
     */
    public static boolean authored(@NonNull Row instance) {
        return instance.get(InstanceModel.GENERATED_BY) == null;
    }

    /**
     * An authored app with a workload: a place for backups has nothing to stop, restart, log or command, and is
     * neither copied nor moved by the lanes that stop a workload for it.
     */
    private static boolean runs(@NonNull Row instance) {
        return authored(instance) && !InstanceKinds.runsNothing(instance);
    }

    /**
     * An app's status as its read says it: what is not known about it now ({@link StatusDoubt}), and an error with
     * the cause stamped beside it (WorkloadErrors), never the bare word (F52: a deploy read "error" and nothing else).
     *
     * @param server the server it runs on, null when that is gone
     * @param admin whether the reader may see the failure's own technical message, as the dashboard shows it
     */
    private static @NonNull String statusSaid(@NonNull Row app, @Nullable Row server, @NonNull AccessContext access,
                                              boolean admin) {
        StatusDoubt doubt = StatusDoubt.of(app, () -> server, !admin);
        if (doubt != null) {
            return access.text(doubt.read());
        }
        String status = String.valueOf((Object) app.get(InstanceModel.STATUS));
        if (!InstanceModel.STATUS_ERROR.equals(status)) return status;
        WorkloadErrors.Reading reading = WorkloadErrors.readingOf(app, admin);
        return status + ": " + access.text(reading.worded())
            + (reading.technical() == null ? "" : " " + access.text(reading.technical()));
    }

    /**
     * An app's status, said from the row whose status speaks for its runtime (ApplicationReleases.runtimeRows: an
     * application's serving release, never its own record, which never runs), then its links: one read of the apps, one
     * of their serving releases and one of their servers for a page, whatever its size.
     *
     * AIDEV-NOTE: the one home of the status a list row and a read say (LE7: a serving application read "created"
     * and listed "Not started yet" beside its live release); the panel's list and overview read the same runtime row.
     */
    private static @NonNull Map<String, List<RecordReadLines.Line>> listedLines(@NonNull Collection<String> keys,
                                                                                @NonNull AccessContext access) {
        List<Row> apps = KeyedRows.byText(Models.get(InstanceModel.class).find(), InstanceModel.ID, keys).values()
            .stream().flatMap(List::stream).toList();
        Map<Integer, Row> runtimes = ApplicationReleases.runtimeRows(apps);
        Set<Integer> serverIds = new HashSet<>();
        apps.forEach(app -> serverIds.add(app.get(InstanceModel.HOST_ID)));
        Map<Integer, Row> servers = HostModel.hostsByStoredId(serverIds);
        boolean admin = HohenheimAccess.isAdmin(access);
        Map<String, List<RecordReadLines.Line>> lines = new HashMap<>();
        for (Row app : apps) {
            Integer id = app.get(InstanceModel.ID);
            Row runtime = runtimes.getOrDefault(id, app);
            List<RecordReadLines.Line> own = lines.computeIfAbsent(String.valueOf(id), nothing -> new ArrayList<>());
            own.add(new RecordReadLines.Line(InstanceModel.STATUS.getName(), statusSaid(runtime,
                servers.get((Integer) app.get(InstanceModel.HOST_ID)), access, admin)));
            SavedChanges.Said waits = InstanceResize.isLive(runtime.get(InstanceModel.STATUS))
                ? SavedChanges.saidOf(id, runtime.get(InstanceModel.STARTED_AT)) : null;
            if (waits != null) {
                own.add(new RecordReadLines.Line("settings_not_live", access.text(waits.worded())
                    + (admin && waits.technical() != null ? " " + access.text(waits.technical()) : "")));
            }
        }
        AppLinks.readLines(keys, access).forEach((key, more) ->
            lines.computeIfAbsent(key, nothing -> new ArrayList<>()).addAll(more));
        return lines;
    }

    /** @return per asked instance that cannot deploy right now, why: a database not ready, else a deploy under way */
    private static @NonNull Map<Integer, Microcopy> deployRefusals(@NonNull Set<Integer> instanceIds) {
        Map<Integer, Microcopy> reasons = new HashMap<>(InstanceDatabaseLinks.notReadyReasons(instanceIds));
        for (Integer deploying : ApplicationReleases.deployingAmong(instanceIds)) {
            reasons.putIfAbsent(deploying, HohenheimMicrocopy.DEPLOYMENTS.of("deploy_in_progress"));
        }
        // An app whose named volumes are not moved is refused in the call's own answer, before a run exists.
        if (!instanceIds.isEmpty()) {
            for (Row instance : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(instanceIds)).all()) {
                Microcopy unmoved = ContainerVolumeMoves.deployRefusal(instance);
                if (unmoved != null) {
                    reasons.putIfAbsent(instance.get(InstanceModel.ID), unmoved);
                }
            }
        }
        return reasons;
    }

    /**
     * The Delete's dead reasons over a page of instances: the destroy permission's first (HohenheimAccess), then the
     * containers that take their image from an app, read once for the page (DeleteImpact.applicationsFollowed).
     */
    private static @NonNull List<@Nullable Microcopy> deleteRefusals(@NonNull List<? extends Row> instances,
                                                                     @NonNull AccessContext access) {
        List<Microcopy> followed = DeleteImpact.applicationsFollowed(instances);
        List<Microcopy> reasons = new ArrayList<>(instances.size());
        for (int at = 0; at < instances.size(); at++) {
            Microcopy permission = HohenheimAccess.destroyUnavailableReason(access,
                instances.get(at).get(InstanceModel.ID));
            reasons.add(permission != null ? permission : followed.get(at));
        }
        return reasons;
    }

    /**
     * An install-media verb's verdicts over a page of instances, their drives read ONCE for the page: {@code applies}
     * decides each instance from whether a drive of it holds a medium.
     */
    private static @NonNull List<Boolean> byInstallMedia(@NonNull List<? extends Row> instances,
                                                         @NonNull BiPredicate<Row, Boolean> applies) {
        Set<Integer> holding = InstanceDevices.withInstallMedia(instances.stream()
            .map(instance -> instance.get(InstanceModel.ID)).filter(Objects::nonNull).toList());
        return instances.stream()
            .map(instance -> applies.test(instance, holding.contains(instance.get(InstanceModel.ID)))).toList();
    }

    /**
     * A running instance's start runs nothing and answers success, as a stopped one's stop does
     * ({@link InstanceService#unlessAlready}).
     *
     * @throws DomainRefusal {@link HohenheimRefusalReason#DATABASE_NOT_READY}, retriable, while an attached database
     *                       is not active
     */
    private static @NonNull PowerResult start(@NonNull OperationCall<Row, Void> call) {
        int instanceId = instanceId(call);
        DeployTrigger trigger = triggerOf(call.surface());
        InstanceService service = new InstanceService();
        boolean ran = service.unlessAlready(instanceId, InstanceModel.STATUS_RUNNING, () -> {
            Microcopy notReady = InstanceDatabaseLinks.notReadyReason(instanceId);
            if (notReady != null) {
                throw new DomainRefusal(HohenheimRefusalReason.DATABASE_NOT_READY,
                    "instance " + instanceId + " uses a database that is not active", notReady);
            }
            service.start(instanceId, trigger);
        });
        return ran ? new PowerResult(InstanceService.poweredStatus(instanceId), trigger.word(), false)
            : PowerResult.already(InstanceModel.STATUS_RUNNING);
    }

    /** A stopped instance's stop runs nothing and answers success: stop is idempotent on every surface. */
    private static @NonNull PowerResult stop(@NonNull OperationCall<Row, Void> call) {
        int instanceId = instanceId(call);
        InstanceService service = new InstanceService();
        boolean ran = service.unlessAlready(instanceId, InstanceModel.STATUS_STOPPED,
            () -> service.stop(instanceId));
        return ran ? new PowerResult(InstanceService.poweredStatus(instanceId), null, false)
            : PowerResult.already(InstanceModel.STATUS_STOPPED);
    }

    /**
     * Runs a power verb inside the background run {@code call} ends: what it did is its step's line, that nothing had
     * to change when it already was so, and what it told its caller is the run's outcome.
     *
     * @param done the step's line once the verb ran
     * @throws DomainRefusal in the words the verb was refused with
     */
    public static void powerInRun(@NonNull OperationCall<Row, Void> call, @NonNull Microcopy done,
                                  @NonNull Supplier<PowerResult> verb) {
        OperationTold.Told<PowerResult> powered;
        try {
            powered = OperationTold.around(verb);
        } catch (Violations refused) {
            throw HohenheimViolations.runRefusal("power", refused);
        }
        PowerResult result = powered.value();
        call.reportStepDone(!result.unchanged() ? done : HohenheimMicrocopy.INSTANCE.of(
            InstanceModel.STATUS_RUNNING.equals(result.status()) ? "start_running" : "power_not_running"));
        powered.told().forEach(call::reportOutcome);
    }

    private static @NonNull PowerResult restart(@NonNull OperationCall<Row, Void> call) {
        int instanceId = instanceId(call);
        DeployTrigger trigger = triggerOf(call.surface());
        // No surface's trigger waits a move out (DeployTrigger.waitsOutMove): a move refuses this, never a success.
        new InstanceService().restart(instanceId, trigger);
        return new PowerResult(InstanceService.poweredStatus(instanceId), trigger.word(), false);
    }

    private static @NonNull Integer backup(@NonNull OperationCall<Row, Void> call) {
        // Only the prerequisite check before capture supplies a final refusal, never a later backup failure. A schedule
        // waits for a deploy; who asked for it in a call hears that the app is busy.
        return new InstanceBackups(new InstanceService(), refused ->
            new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE, "Backup prerequisite refused",
                StoredRefusalWords.wordsOf(refused)).asFinalReport(),
            triggerOf(call.surface()).pressedByPerson() ? InstanceOperationLock.Contention.ANSWER
                : InstanceOperationLock.Contention.QUEUE).backupNow(instanceId(call));
    }

    /** What a resumed backup's run keeps: the row its sending follows. */
    private static final String FOLLOWED_BACKUP = "backup";

    /** @return the app a resumed backup's run is about, null when its key names none */
    private static @Nullable Row resumedApp(@Nullable String subjectKey) {
        try {
            return subjectKey == null ? null : Models.get(InstanceModel.class).find().withTrashed()
                .where(InstanceModel.ID.eq(Integer.parseInt(subjectKey))).first();
        } catch (NumberFormatException notAnApp) {
            return null;
        }
    }

    /** @return a background run of Back up now as a backup reports into it, timed from its handler's start */
    private static @NonNull BackupRun backupRun(@NonNull OperationCall<Row, Void> call) {
        Instant began = Now.instant();
        return new BackupRun() {
            @Override
            public void stepDone(@NonNull Microcopy detail) {
                call.reportStepDone(detail);
            }

            @Override
            public void stepSkipped() {
                call.reportStepSkipped();
            }

            @Override
            public void stepUndone(@NonNull Microcopy why) {
                call.reportStepUndone(why);
            }

            @Override
            public void progress(@NonNull Microcopy line) {
                call.reportProgressMessage(line);
            }

            @Override
            public void lead(@NonNull Microcopy lead) {
                call.reportLead(lead);
            }

            @Override
            public void outcome(@NonNull Microcopy outcome) {
                call.reportOutcome(outcome);
            }

            @Override
            public @NonNull Duration took() {
                return Duration.between(began, Now.instant());
            }

            @Override
            public OperationCall.@NonNull StopListening onStop(@NonNull Runnable listener) {
                return call.onStopRequested(listener);
            }

            @Override
            public boolean stopAsked() {
                return call.stopRequested();
            }

            @Override
            public void following(int backupId) {
                call.keepToResume(Map.of(FOLLOWED_BACKUP, backupId));
            }
        };
    }

    /** @return a resumed run of Back up now as the backup it follows again reports into it */
    private static @NonNull BackupRun backupRun(OperationResumer.@NonNull Resumed run) {
        return new BackupRun() {
            @Override
            public void stepDone(@NonNull Microcopy detail) {
                run.reportStepDone(detail);
            }

            @Override
            public void stepSkipped() {
                run.progress().reportProgressPart();
            }

            @Override
            public void stepUndone(@NonNull Microcopy why) {
                run.reportStepUndone(why);
            }

            @Override
            public void progress(@NonNull Microcopy line) {
                run.reportProgressMessage(line);
            }

            @Override
            public void lead(@NonNull Microcopy lead) {
                run.reportLead(lead);
            }

            @Override
            public void outcome(@NonNull Microcopy outcome) {
                run.reportOutcome(outcome);
            }

            @Override
            public @Nullable Duration took() {
                // Its start was in another process: how long it took is not known here.
                return null;
            }

            @Override
            public OperationCall.@NonNull StopListening onStop(@NonNull Runnable listener) {
                return run.onStopRequested(listener);
            }

            @Override
            public boolean stopAsked() {
                return run.stopRequested();
            }

            @Override
            public void following(int backupId) {
                run.keepToResume(Map.of(FOLLOWED_BACKUP, backupId));
            }
        };
    }

    private static @NonNull Integer snapshot(@NonNull OperationCall<Row, SnapshotInput> call) {
        SnapshotInput input = call.input();
        String note = input == null || input.note() == null || input.note().isBlank() ? null : input.note();
        if (note == null && call.surface() == ZenitPlacementSurface.SCHEDULE_STEP) {
            note = SCHEDULED_NOTE;
        }
        return new InstanceSnapshots().create(instanceId(call), note);
    }

    private static int targetHost(@Nullable MigrateInput input) {
        if (input == null || input.host() == null) {
            throw Violations.ofField(InstanceOperations.TARGET_HOST.name(), null,
                HohenheimMicrocopy.VIOLATIONS.of("migrate_target_required"));
        }
        return input.host();
    }

    /**
     * Moves the workload; every refusal (an ineligible host, a device row, a held publication, an occupied
     * destination, an unreachable daemon) arrives as Violations, never a success.
     */
    private static @NonNull Integer migrate(@NonNull OperationCall<Row, MigrateInput> call) {
        MigrateInput input = call.input();
        int target = targetHost(input);
        // What the move says beside it, each its own step: another storage pool than the guest named
        // (InstancePlacement.poolOnArrival), the old container's output it could not keep (InstanceConsoles).
        for (Microcopy told : new InstanceMigrations().migrateTo(instanceId(call), target, input.database_server())) {
            call.reportStepDone(told);
        }
        return target;
    }

    /**
     * Runs the program through InstanceExec, which asks the exec capability once more on its funnel.
     *
     * AIDEV-NOTE: as a schedule step (a weekly reindex) the command is FOLLOWED for up to InstanceExec.FOLLOW_LIMIT
     * instead of the call's two minutes, and only an exit code of zero is the step's success: a step's outcome is its
     * handler's answer, and a reindex that failed must fail its step. The step holds the app's own key while it runs,
     * as every step of the app's chain does.
     */
    private static @NonNull ExecRun exec(@NonNull OperationCall<Row, ExecInput> call) {
        String command = execCommand(call);
        if (call.surface() == ZenitPlacementSurface.SCHEDULE_STEP) {
            try {
                return new InstanceExec().follow(instanceId(call), command, InstanceExec.FOLLOW_LIMIT, null,
                    closer -> { }, null).finished();
            } catch (InstanceExec.Unfinished unfinished) {
                throw unfinished.refusal();
            }
        }
        InstanceExec.Run run = new InstanceExec().run(instanceId(call), command);
        return new ExecRun(run.exitCode(), run.output());
    }

    /**
     * Follows the program in the background: its last line is the run's progress while it runs, its run keeps how to
     * find it again after a restart, a stop ends it, and an exit code other than zero fails the run in words carrying
     * the end of its output.
     */
    private static @Nullable Void execInBackground(@NonNull OperationCall<Row, ExecInput> call) {
        InstanceExec.Followed run = new InstanceExec().follow(instanceId(call), execCommand(call),
            InstanceExec.FOLLOW_LIMIT, line -> call.progress().reportProgressMessage(line), call::onStopRequested,
            followed -> call.keepToResume(followed.state()));
        endFollowed(run, call::reportStepUndone, call::reportStepDone, call::reportOutcome);
        return null;
    }

    /** Follows a background run's program again after a restart, from what its run kept, and ends it the same way. */
    private static void execFollowedAgain(OperationResumer.@NonNull Resumed run) {
        InstanceExec.Followed followed = new InstanceExec().followAgain(
            InstanceExec.FollowedCommand.of(run.state()), InstanceExec.FOLLOW_LIMIT, run::onStopRequested);
        endFollowed(followed, run::reportStepUndone, run::reportStepDone, run::reportOutcome);
    }

    /**
     * Ends a followed run's step in its words: left undone after a stop that ended it, done with its outcome after an
     * exit code of zero, failed for an established other ending, and abandoned for one that was not established (a
     * stop that could not end it included).
     *
     * AIDEV-NOTE: a failure is thrown as OperationRuns.failed, never as InstanceExec.Unfinished: a background run's
     * first follow runs inside a command outside a transaction, which takes any other exception for an end nobody
     * knows. Until 2026-12-17 (LE9) every program that exited non-zero there read "abandoned, the outcome is unknown",
     * and a stop that let go of a program still running read as a success with its step undone.
     */
    private static void endFollowed(InstanceExec.@NonNull Followed run, @NonNull Consumer<Microcopy> undone,
                                    @NonNull Consumer<Microcopy> done, @NonNull Consumer<Microcopy> outcome) {
        switch (run.ending()) {
            case STOPPED -> undone.accept(run.words());
            case FAILED, TIMED_OUT -> throw OperationRuns.failed(run.words());
            case LET_GO -> throw new DomainRefusal(ZenitRefusalReason.OUTCOME_UNKNOWN,
                "a stop let go of " + run.command() + " while it may still run", run.words());
            case OK, UNKNOWN, LOST -> {
                // An end that was not established throws OUTCOME_UNKNOWN here, in words saying what was seen last.
                run.finished();
                done.accept(run.words());
                outcome.accept(run.words());
            }
        }
    }

    private static @NonNull String execCommand(@NonNull OperationCall<Row, ExecInput> call) {
        ExecInput input = call.input();
        return input == null || input.command() == null ? "" : input.command().strip();
    }

    /**
     * Sends the line through {@link InstanceConsoles}, which asks the console capability on its own funnel, and
     * records it on the instance from every surface, so its activity line names the command.
     *
     * AIDEV-NOTE: the recorded line is redacted as the console's output is (ConsoleRedaction): a secret the app holds,
     * typed into its console, never reaches the activity log, whose readers may be wider than the console's.
     *
     * @throws IllegalStateException for a blank line: a schedule step that stores none fails rather than sending
     *                               nothing
     */
    private static InstanceOperations.@NonNull LineSent consoleCommand(
            @NonNull OperationCall<Row, ConsoleCommandInput> call) {
        ConsoleCommandInput input = call.input();
        String command = input == null ? null : input.command();
        if (command == null || command.isBlank()) {
            throw new IllegalStateException("no console command configured on this step");
        }
        return sendConsoleLine(call.subject(), command);
    }

    /**
     * A line sent through {@link #writeLine}, then the activity line naming it, redacted.
     */
    private static InstanceOperations.@NonNull LineSent sendConsoleLine(@NonNull Row instance,
                                                                       @NonNull String command) {
        InstanceOperations.LineSent sent = writeLine(instance, command);
        History.event(Models.get(InstanceModel.class), instance.get(InstanceModel.ID),
            Change.fact(HohenheimActivityAction.CONSOLE_COMMAND, Map.of(HohenheimActivityAction.COMMAND_KEY,
                ConsoleRedaction.redactWhole(command.strip(), instance.get(InstanceModel.ID)))));
        return sent;
    }

    /**
     * THE console writer: the line asked of the server where its game package asks lines by a protocol that answers
     * each (RCON, {@link InstanceFigures#askLine}), else typed through {@link InstanceConsoles}, with what the console
     * printed in the moment after it.
     *
     * AIDEV-NOTE: never both: a line asked whose reply did not come is not typed into the console as well, since the
     * server may have run it already; the answer says no reply was read. A snapshot's pause (SnapshotInstant) writes
     * through here too, without an activity line of its own: the backup's or snapshot's line says what it did.
     */
    static InstanceOperations.@NonNull LineSent writeLine(@NonNull Row instance, @NonNull String command) {
        InstanceOperations.LineSent sent = InstanceFigures.askLine(instance, command);
        if (sent == null) {
            String printed = InstanceConsoles.sendCommandReading(instance.get(InstanceModel.ID), command);
            sent = new InstanceOperations.LineSent(null, printed.isBlank() ? null : printed);
        }
        return sent;
    }

    /** @return the update script's bounded output, shown to the operator */
    private static @NonNull String appUpdate(@NonNull OperationCall<Row, Void> call) {
        return new InstanceAppUpdates().update(instanceId(call));
    }

    /**
     * Sets one variable, plain or secret, and records it on the app by its key alone, as the API's set does.
     *
     * @throws Violations {@code variable_key_required}, {@code variable_holds_secret} for a plain value over a secret,
     *                    {@code variable_secret_too_short} and the required check of a secret left empty
     */
    private static @NonNull String setVariable(
            @NonNull OperationCall<Row, InstanceVariableOperations.SetInput> call) {
        InstanceVariableOperations.SetInput input = Objects.requireNonNull(call.input(), "the set has its input");
        String key = Objects.requireNonNullElse(input.key(), "").strip();
        int instanceId = instanceId(call);
        InstanceVariables variables = new InstanceVariables();
        if (input.kind().isSecret()) {
            // The pipeline sealed the value; the writer stores its text, encrypted, so it is revealed once here.
            Secret secret = input.secret_value();
            variables.setValue(instanceId, null, key, VariableKind.SECRET.token(),
                secret == null ? "" : secret.reveal());
        } else {
            variables.setPlainValue(instanceId, key, Objects.requireNonNullElse(input.plain_value(), ""));
        }
        InstanceVariables.recordSet(instanceId, key);
        return key;
    }

    /**
     * Removes one variable and records it on the app, as the API's delete does.
     *
     * @throws Violations {@code variable_not_found} for a key the app holds no variable under
     */
    private static @NonNull String unsetVariable(
            @NonNull OperationCall<Row, InstanceVariableOperations.UnsetInput> call) {
        String key = Objects.requireNonNullElse(Objects.requireNonNull(call.input(), "the unset has its input").key(),
            "").strip();
        int instanceId = instanceId(call);
        new InstanceVariables().unset(instanceId, key);
        return key;
    }

    /**
     * Has the server make a secret for one key and records it on the app as a set; answers the key, never the value.
     *
     * @throws Violations {@code variable_key_required}, {@code variable_holds_value}
     */
    private static @NonNull String generateSecret(
            @NonNull OperationCall<Row, InstanceVariableOperations.GenerateInput> call) {
        String key = Objects.requireNonNullElse(Objects.requireNonNull(call.input(), "the generate has its input")
            .key(), "").strip();
        int instanceId = instanceId(call);
        new InstanceVariables().generateSecret(instanceId, key);
        InstanceVariables.recordSet(instanceId, key);
        return key;
    }

    /**
     * Applies the four lists of a batch in one transaction, through the same one-key writes the single operations run:
     * a plain set refuses a key holding a secret, a secret replaces what the key held, a generate refuses a key holding
     * a value, an unset refuses a key holding nothing; one refusal writes nothing.
     *
     * @return the keys changed, in the order given, never a value
     * @throws Violations {@code variables_none_given} for a batch of no list, plus every one-key refusal
     */
    private static @NonNull String setVariables(
            @NonNull OperationCall<Row, InstanceVariableOperations.SetVariablesInput> call) {
        InstanceVariableOperations.SetVariablesInput input = Objects.requireNonNull(call.input(), "the batch's input");
        if (empty(input.set()) && empty(input.secret()) && empty(input.generate()) && empty(input.unset())) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("variables_none_given"));
        }
        int instanceId = instanceId(call);
        InstanceVariables variables = new InstanceVariables();
        List<String> changed = new ArrayList<>();
        Models.get(InstanceVariableModel.class).getResolvedDatasource().withTransaction(tx -> {
            for (Map<?, ?> entry : entries(input.set())) {
                String key = text(entry.get("key"));
                byEntry(InstanceVariableOperations.SET.name(), key,
                    () -> variables.setPlainValue(instanceId, key, text(entry.get("value"))));
                changed.add(key);
            }
            for (Map<?, ?> entry : entries(input.secret())) {
                String key = text(entry.get("key"));
                byEntry(InstanceVariableOperations.SECRET.name(), key, () -> variables.setValue(instanceId, null, key,
                    VariableKind.SECRET.token(), text(entry.get("value"))));
                changed.add(key);
            }
            for (Object key : input.generate() == null ? List.of() : input.generate()) {
                byEntry(InstanceVariableOperations.GENERATE.name(), text(key),
                    () -> variables.generateSecret(instanceId, text(key)));
                changed.add(text(key));
            }
            for (Object key : input.unset() == null ? List.of() : input.unset()) {
                byEntry(InstanceVariableOperations.UNSET.name(), text(key),
                    () -> variables.unset(instanceId, text(key)));
            }
        });
        for (String key : changed) InstanceVariables.recordSet(instanceId, key);
        List<String> all = new ArrayList<>(changed);
        if (input.unset() != null) for (Object key : input.unset()) all.add(text(key));
        return String.join(", ", all);
    }

    private static boolean empty(@Nullable List<?> list) {
        return list == null || list.isEmpty();
    }

    /**
     * Runs one entry's one-key write; its refusals name the list the entry came in and the entry's key
     * ("secret: DB_PASS: ..."), never the column the write stores it in, and carry no value.
     */
    private static void byEntry(@NonNull String list, @NonNull String key, @NonNull Runnable write) {
        try {
            write.run();
        } catch (Violations refused) {
            Violations said = new Violations();
            for (Violation violation : refused.all()) {
                said.add(new Violation(list, list, null, HohenheimMicrocopy.VIOLATIONS.of("variable_entry_refused")
                    .withArg("key", key).withArg("reason", violation.message()), violation.subject()));
            }
            throw said;
        }
    }

    private static @NonNull List<Map<?, ?>> entries(@Nullable List<?> list) {
        List<Map<?, ?>> entries = new ArrayList<>();
        if (list != null) for (Object entry : list) if (entry instanceof Map<?, ?> map) entries.add(map);
        return entries;
    }

    private static @NonNull String text(@Nullable Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    /**
     * The install-media attach's pick: the ISO volumes on the record's own host, a choice it must make (no blank);
     * none there says where media comes from.
     */
    private static @NonNull InputScope hostMedia(@Nullable Row instance, @NonNull FormSpec declared,
                                                 @Nullable AccessContext access) {
        Integer serverId = instance == null ? null : instance.get(InstanceModel.HOST_ID);
        return InputScope.of(declared.replacing(Map.of(
            InstanceOperations.DRIVE_MEDIA.getName(), Select.of(InstanceOperations.DRIVE_MEDIA)
                .options(OptionSource.of(new InstallMedia().optionsOn(serverId)))
                .clearable(false)
                .emptyReason(context -> InstallMedia.noneReason(serverId))
                .build())));
    }

    private static int instanceId(@NonNull OperationCall<Row, ?> call) {
        Integer id = call.subject().get(InstanceModel.ID);
        return id;
    }

    /**
     * Stores how the app's Play cards are arranged: by title, only the cards its package declares, nothing for the
     * package's own layout.
     *
     * @throws Violations naming the order when it names a card the package does not declare
     */
    private static void arrangeCards(@NonNull Row instance, InstanceOperations.@Nullable ArrangeInput input) {
        GamePackage declared = GamePackages.of(instance);
        List<String> cards = new ArrayList<>();
        if (declared != null) {
            for (GamePackage.Card card : declared.cards()) {
                cards.add(card.title());
            }
        }
        WidgetArrangement arrangement;
        if (input == null || input.reset()) {
            arrangement = WidgetArrangement.DECLARED;
        } else {
            try {
                arrangement = WidgetArrangement.saved(input.order(), input.hidden(), cards);
            } catch (IllegalArgumentException unknown) {
                throw Violations.ofField(InstanceOperations.ARRANGE_ORDER.getName(), input.order(),
                    HohenheimMicrocopy.VIOLATIONS.of("arrange_card_unknown"));
            }
        }
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instance.get(InstanceModel.ID)))
            .assign(InstanceModel.CARD_LAYOUT, arrangement.toStored()).updateAll();
    }

    /** @return the instance's stored status token, empty for an instance that is gone */
    public static @NonNull String storedStatus(int instanceId) {
        Row row = Models.get(InstanceModel.class).findById(instanceId);
        return row == null ? "" : String.valueOf((Object) row.get(InstanceModel.STATUS));
    }
}
