package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.server.instance.AccessRepairs;
import be.elevenways.hohenheim.server.instance.RemoteFolders;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.OperationSteps;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.OperationCall;
import be.elevenways.zenit.server.operation.OperationHandlers;

import be.elevenways.hohenheim.server.instance.RestoreWaits;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.zenit.common.peer.HeldRow;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Repair access of a shared folder as operations (AccessRepairs holds the mechanism): its preview, which changes
 * nothing, and its repair, a background run; the repair is a record action on the folder's page, both are the
 * shared_folder_set tool's repair_access.
 *
 * AIDEV-NOTE: the boards draw it on the server's line of an area's folders as one (FO183 screen 7), which is not
 * built; the folder's own page is its place until that line is (the brief's record action on the folder's page).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SharedFolderActions {

    /** The one top folder repaired, by name; empty for the whole folder. */
    static final StringField TOP_FOLDER = StringField.builder("top")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("repair_top_folder"))
        .help(HohenheimMicrocopy.HELP.of("repair_top_folder")).build();

    /**
     * Whether the repair takes others' write away too; on unless asked otherwise (R1: Jelle 2026-12-16, "the repair may
     * take that away"), and the folder's hourly keeping follows its last repair.
     */
    static final BooleanField CLOSE = BooleanField.builder("close_to_others").defaultValue(true)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("repair_close_to_others"))
        .help(HohenheimMicrocopy.HELP.of("repair_close_to_others")).build();

    /**
     * The apps a closing repair is to close despite, by code, separated by commas or spaces: each one that would lose
     * write by it, or of which that is not known, holds it until named here (brief G1); empty for none.
     */
    static final StringField CLOSE_DESPITE = StringField.builder("close_despite")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("repair_close_despite"))
        .help(HohenheimMicrocopy.HELP.of("repair_close_despite")).build();

    /**
     * @param top     the one top folder repaired, by name; null or blank for the whole folder
     * @param close   whether others lose write too; null for the default, which closes
     * @param despite the apps to close despite, by code, as typed; null for none
     */
    public record Asked(@Nullable String top, @Nullable Boolean close, @Nullable String despite) {

        /** @return the codes {@link #despite} names */
        @NonNull List<String> despiteCodes() {
            return this.despite == null ? List.of() : Arrays.stream(this.despite.split("[,\\s]+"))
                .filter(code -> !code.isBlank()).toList();
        }
    }

    private static final OperationInput<Asked> INPUT = OperationInput.of(FormSpec.builder().add(TOP_FOLDER).add(CLOSE)
        .add(CLOSE_DESPITE).build(), Asked.class, values -> new Asked(values.get(TOP_FOLDER), values.get(CLOSE),
            values.get(CLOSE_DESPITE)))
        .component(CLOSE.getName(), "close").component(CLOSE_DESPITE.getName(), "despite");

    /** Counts what a repair of the folder's access would change, with a few examples; nothing is changed. */
    public static final Operation<Row, Asked, Microcopy> PREVIEW_REPAIR = onFolder("preview_folder_access")
        .input(INPUT)
        .result(Microcopy.class)
        .facts(OperationFact.READ_ONLY)
        .register();

    /**
     * Sets every entry of the folder, or of its one top folder, in its group with the group's rights, as a new shared
     * folder has them; a run that goes on where an interrupted one stopped.
     */
    public static final Operation<Row, Asked, Microcopy> REPAIR = onFolder("repair_folder_access")
        .icon(Icon.of("user-lock"))
        .input(INPUT)
        .result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE)
        .command(OperationCommand.perSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
        .background(OperationSteps.of(OperationSteps.step("repair",
            HohenheimMicrocopy.SHARED_FOLDER.of("sf_repair_step"))))
        .register();

    /** Makes a folder that went with a replaced disk again, empty. */
    public static final Operation<Row, Void, Microcopy> MAKE_AGAIN = onFolder("make_folder_again")
        .icon(Icon.of("folder-plus"))
        .result(Microcopy.class)
        .command(CmsCommands.EXTERNAL)
        .register();

    static {
        OperationHandlers.attach(PREVIEW_REPAIR)
            .applies(folder -> !RemoteFolders.isRemote(folder))
            .notApplicable(SharedFolderActions::remote)
            .handle(call -> AccessRepairs.preview(call.subject(), topOf(call), closes(call), despiteOf(call)));
        OperationHandlers.attach(REPAIR)
            .applies(folder -> !RemoteFolders.isRemote(folder))
            .notApplicable(SharedFolderActions::remote)
            .handle(call -> {
                Row folder = call.subject();
                Microcopy done = AccessRepairs.repair(folder, topOf(call), closes(call), despiteOf(call),
                    new AccessRepairs.Progress() {
                        @Override
                        public void walked(AccessRepairs.@NonNull Tally tally) {
                            call.reportProgressMessage(AccessRepairs.running(folder, tally));
                        }

                        @Override
                        public boolean stopRequested() {
                            return call.stopRequested();
                        }
                    });
                call.reportStepDone(done);
                call.reportOutcome(done);
                return done;
            });
        OperationHandlers.attach(MAKE_AGAIN)
            .applies(folder -> !RemoteFolders.isRemote(folder))
            .notApplicable(SharedFolderActions::remote)
            .handle(call -> SharedFolders.makeAgain(call.subject()));
    }

    private SharedFolderActions() {
    }

    /** @return its placement on a folder's page, a run to follow, its form confirmed with what it does */
    static @NonNull PanelAction<Row> placed() {
        Microcopy verb = HohenheimMicrocopy.HOHENHEIM.of("repair_folder_access");
        return PanelAction.<Row, Microcopy>placesRun(REPAIR, ActionPlacement.ROW).inlineInRow(false)
            .confirmation(ConfirmationSpec.verb(verb, HohenheimMicrocopy.SHARED_FOLDER.of("sf_repair_confirm"),
                ActionStyle.DEFAULT))
            .build();
    }

    /** @return its placement, there while an app waits for the folder since its storage was replaced */
    static @NonNull PanelAction<Row> makeAgainPlaced() {
        return PanelAction.<Row, Microcopy>placesToasting(MAKE_AGAIN, ActionPlacement.ROW, said -> said)
            .inlineInRow(false)
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.HOHENHEIM.of("make_folder_again"),
                HohenheimMicrocopy.SHARED_FOLDER.of("sf_make_again_confirm"), ActionStyle.DEFAULT))
            .hiddenWhenAmong((folders, access) -> {
                Map<Integer, Set<String>> lost = new HashMap<>();
                return folder -> folder instanceof HeldRow || !lost.computeIfAbsent(
                    folder.get(SharedFolderModel.SERVER_ID), RestoreWaits::sharedLostOn)
                    .contains(folder.get(SharedFolderModel.NAME));
            })
            .build();
    }

    private static @Nullable String topOf(@NonNull OperationCall<Row, Asked> call) {
        Asked asked = call.input();
        return asked == null ? null : asked.top();
    }

    private static @NonNull List<String> despiteOf(@NonNull OperationCall<Row, Asked> call) {
        Asked asked = call.input();
        return asked == null ? List.of() : asked.despiteCodes();
    }

    private static boolean closes(@NonNull OperationCall<Row, Asked> call) {
        Asked asked = call.input();
        return asked == null || !Boolean.FALSE.equals(asked.close());
    }

    /** @return the refusal for a folder on another machine, whose files' access is that machine's */
    private static @NonNull DomainRefusal remote(@NonNull Row folder) {
        return new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE, "shared folder "
            + folder.get(SharedFolderModel.ID) + " lives on another machine", HohenheimMicrocopy.SHARED_FOLDER
            .of("sf_repair_remote").withArg("folder", String.valueOf((Object) folder.get(SharedFolderModel.NAME))));
    }

    private static Operation.@NonNull Builder<Row, Void, Void> onFolder(@NonNull String id) {
        return Operation.declare(HohenheimIds.id(id))
            .happened(OperationSentences.of(id))
            .label(HohenheimMicrocopy.HOHENHEIM.of(id))
            .description(HohenheimMicrocopy.HOHENHEIM.of(id + "_description"))
            .one(SharedFolderParts.FOLDER).gate(HohenheimSources.OPERATOR);
    }
}
