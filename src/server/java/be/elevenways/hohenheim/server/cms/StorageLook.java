package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimVerbs;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.hohenheim.server.backup.FoundBackups;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationSteps;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.OperationCall;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.widget.common.WidgetInstance;
import be.elevenways.zenit.widget.common.builtin.CardWidget;
import be.elevenways.zenit.widget.common.data.WidgetFact;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Looks through a storage for backups and dumps Hohenheim has no record of ({@link FoundBackups}): an administrator's
 * button and an assistant's tool, each a run of its own, and the card on the storage's page saying what the newest look
 * found and which files it could not open.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@BlastAutoLoad
public final class StorageLook {

    /** Read by the autoload index, which loads the class and so registers the operation and its handler at boot. */
    public static final Object LOADED = new Object();

    /** Gives every backup on the storage that opens, and has no record here, its record; answers what it found. */
    public static final Operation<Row, Void, Microcopy> LOOK =
        Operation.declare(HohenheimIds.id("look_through_backup_target"))
            .happened(OperationSentences.of("look_through_backup_target"))
            .label(words("storage_look"))
            .description(words("storage_look_hint"))
            .icon(Icon.of("magnifying-glass"))
            .one(SubjectType.record(BackupTargetModel.REF))
            .verb(HohenheimVerbs.LOOK_THROUGH)
            .gate(HohenheimSources.OPERATOR)
            .result(Microcopy.class)
            .facts(OperationFact.REACHES_OUTSIDE)
            .command(OperationCommand.perSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
            .background(OperationSteps.of(OperationSteps.step("look", words("storage_look_step")))
                .stoppable(words("storage_look_stop")))
            .register();

    static {
        OperationHandlers.attach(LOOK).handle(call -> {
            FoundBackups.Looked looked;
            try (OperationCall.StopListening listening = call.onStopRequested(() -> { })) {
                looked = FoundBackups.look(call.subject(), call.progress()::reportProgress, call::stopRequested);
            } catch (IOException | RuntimeException unread) {
                Microcopy why = unread instanceof BackupStorages.Failure told ? told.words()
                    : BackupStorages.unavailable();
                call.reportStepUndone(why);
                throw OperationRuns.failed(why);
            }
            if (looked == null) {
                throw OperationRuns.stopped(words("storage_look_stopped"));
            }
            Microcopy found = words("storage_look_done").withArg("backups", looked.backups())
                .withArg("dumps", looked.dumps()).withArg("unopened", looked.unopened().size() + looked.more());
            call.reportStepDone(found);
            call.reportOutcome(found);
            return found;
        });
    }

    private StorageLook() {
    }

    /** @return the button that starts a look, in the storage's menu */
    static @NonNull PanelAction<Row> action() {
        return PanelAction.<Row, Microcopy>placesRun(LOOK, ActionPlacement.ROW).inlineInRow(false).build();
    }

    /**
     * @return what the newest look found, to an administrator: when, how many got a record, and every file that could
     *         not be opened with why; null before a look, or for anyone else
     */
    static @Nullable WidgetInstance card(@NonNull Row storage, @NonNull String panelSlug,
                                         @NonNull AccessContext access) {
        FoundBackups.Looked looked = HohenheimAccess.isAdmin(access) ? FoundBackups.Looked.of(storage) : null;
        if (looked == null) {
            return null;
        }
        List<WidgetFact> facts = new ArrayList<>();
        facts.add(looked.backups() == 0 ? count(access, "storage_look_backups", looked.backups())
            : WidgetFact.link(access.text(words("storage_look_backups")), String.valueOf(looked.backups()),
                CmsRoutes.list(panelSlug, HohenheimSlugs.INSTANCE_BACKUPS).toUrl()));
        facts.add(looked.dumps() == 0 ? count(access, "storage_look_dumps", looked.dumps())
            : WidgetFact.link(access.text(words("storage_look_dumps")), String.valueOf(looked.dumps()),
                CmsRoutes.list(panelSlug, HohenheimSlugs.DATABASE_DUMPS).toUrl()));
        facts.add(count(access, "storage_look_unopened", looked.unopened().size() + looked.more()));
        for (FoundBackups.Unopened file : looked.unopened()) {
            facts.add(WidgetFact.of(file.key(), access.text(file.why())));
        }
        if (looked.more() > 0) {
            facts.add(count(access, "storage_look_more", looked.more()));
        }
        return CardWidget.ofFacts(words("card_looked"), words("card_looked_lead").withArg("at", looked.at()), facts);
    }

    private static @NonNull WidgetFact count(@NonNull AccessContext access, @NonNull String label, int count) {
        return WidgetFact.of(access.text(words(label)), String.valueOf(count));
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.BACKUP_TARGET.of(key);
    }
}
