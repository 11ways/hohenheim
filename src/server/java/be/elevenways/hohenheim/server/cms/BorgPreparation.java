package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimVerbs;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.backup.borg.BorgImage;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationRunModel;
import be.elevenways.zenit.common.operation.OperationSteps;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Prepares Borg on a server: the one run that builds Hohenheim's Borg image there (BorgImage, through the server's
 * builder), started by a Test or a Save of a Borg storage that finds the image missing, which answers at once in
 * words naming the run instead of building it inside the call.
 *
 * AIDEV-NOTE: one run per server at a time: a call finding one still open answers that run, so two calls at once
 * start one build (the lock below covers the moment between the look and the start, within this process). A run
 * that failed leaves the image missing, and the next Test or Save starts a new one. No assistant tool places it:
 * the Test and the Save start it, run_read follows it.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@BlastAutoLoad
public final class BorgPreparation {

    /** Read by the autoload index, which loads the class and so registers the operation and its handler at boot. */
    public static final Object LOADED = new Object();

    /** Builds the Borg image on the server, then removes a former Hohenheim's image no container uses. */
    static final Operation<Row, Void, Microcopy> PREPARE = StorageAreaActions.onServer("prepare_borg")
        .icon(Icon.of("box-archive"))
        .verb(HohenheimVerbs.INSTALL)
        .result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE)
        .command(OperationCommand.perSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
        .background(OperationSteps.of(OperationSteps.step("build",
            HohenheimMicrocopy.BACKUP_TARGET.of("borg_prepare_step"))))
        .notForAssistants("backup_target_set and test start it when the server has no Borg image; run_read follows it")
        .register();

    /** One lock per server between looking for an open run and starting one. */
    private static final Map<String, Object> STARTING = new ConcurrentHashMap<>();

    static {
        OperationHandlers.attach(PREPARE).handle(call -> {
            Row server = call.subject();
            String name = String.valueOf((Object) server.get(HostModel.NAME));
            try {
                BorgImage.prepare(name);
            } catch (IOException failed) {
                // An established failure in words, never a bare exception: outside a transaction Commands takes any
                // other exception for an end nobody knows.
                Microcopy words = HohenheimMicrocopy.BACKUP_TARGET.of("borg_prepare_failed")
                    .withArg("server", ServerPrograms.nameOf(server)).withArg("reason", String.valueOf(
                        failed.getMessage()));
                call.reportStepUndone(words);
                throw OperationRuns.failed(words);
            }
            Microcopy words = HohenheimMicrocopy.BACKUP_TARGET.of("borg_prepared")
                .withArg("server", ServerPrograms.nameOf(server));
            call.reportStepDone(words);
            call.reportOutcome(words);
            return words;
        });
    }

    private BorgPreparation() {
    }

    /**
     * Starts the server's prepare run when its Docker lacks the Borg image, or finds the one already running.
     *
     * @param asking the caller of the Test or the Save, who starts the run and follows it
     * @return what the Test or the Save answers instead: that Borg is prepared there first, about how long that takes,
     *         the run's code and that the same is to be done again after it; null when the image is there, or when
     *         the server runs no Docker Hohenheim reaches (the Test says so in its own words)
     */
    public static @Nullable Microcopy preparing(@NonNull String serverName, @NonNull AccessContext asking) {
        if (presentOrUnknown(serverName)) {
            return null;
        }
        synchronized (STARTING.computeIfAbsent(serverName, name -> new Object())) {
            if (presentOrUnknown(serverName)) {
                return null;
            }
            Row server = Models.get(HostModel.class).findByName(serverName);
            if (server == null) {
                return null;
            }
            String key = String.valueOf((Object) server.get(HostModel.ID));
            Long run = null;
            for (OperationRun open : OperationRuns.recentFor(SubjectType.record(HostModel.REF), key, 20, asking)) {
                if (open.endedAt() == null && open.operation() == PREPARE) {
                    run = open.id();
                    break;
                }
            }
            if (run == null) {
                run = Objects.requireNonNull(OperationPipeline.invoke(OperationRequest.of(PREPARE,
                        CmsPlacementSurface.ADMIN_ACTION).caller(asking).subjectKeys(List.of(key))
                    .invocation(Uuids.v7())).run(), "a background operation answers its run");
            }
            String code = RecordCodes.code(OperationRunModel.MODEL_ID, String.valueOf(run), asking);
            return HohenheimMicrocopy.BACKUP_TARGET.of("borg_preparing").withArg("server", ServerPrograms.nameOf(server))
                .withArg("minutes", BorgImage.minutes()).withArg("run", code != null ? code : String.valueOf(run));
        }
    }

    /** @return whether the image is there, or whether the server's Docker cannot be asked at all */
    private static boolean presentOrUnknown(@NonNull String serverName) {
        try {
            return BorgImage.present(serverName);
        } catch (IOException noDocker) {
            return true;
        }
    }
}
