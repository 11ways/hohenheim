package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimVerbs;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.resource.ChildList;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.resource.ResourceParent;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationForms;
import be.elevenways.zenit.common.operation.OperationVerb;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.OperationSteps;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.Availability;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.hohenheim.model.SiteFileBackupModel;
import be.elevenways.hohenheim.server.files.SiteFileBackups;
import be.elevenways.hohenheim.site.SiteOperations;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.Plain;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * The backups of a static address's own files on the operator's panel: its Backups tab lists them, each complete one
 * restores in place (all of it or one path) or into another address, and one is made now, each a background run.
 *
 * AIDEV-NOTE: a restore beside the present files is not offered: it would be served to everybody under a path the
 * address's protected paths do not cover. Into another address serves the same purpose.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SiteBackupParts {

    /** The subject of every operation on a backup of files: one ledger row. */
    public static final SubjectType<Row> BACKUP = SubjectType.record(SiteFileBackupModel.REF);

    private static final OperationCommand COMMAND = OperationCommand.perSubject()
        .execution(CommandExecution.OUTSIDE_TRANSACTION);

    /** The one file or folder a restore brings back; left out, all of them. */
    private static final FormEntry PATH = Plain.of(StringField.builder("path")
        .label(HohenheimMicrocopy.SITE.of("backup_restore_path"))
        .help(HohenheimMicrocopy.SITE.of("backup_restore_path_help")).build());

    /** The address the files go to. */
    private static final FormEntry ADDRESS = OperationForms.recordId("address",
        HohenheimMicrocopy.SITE.of("backup_restore_address_help"), SiteModel.MODEL_ID, true);

    /** Backs the address's own files up now, beside the nightly backups; answers the backup's id. */
    public static final Operation<Row, Void, Integer> BACK_UP_NOW =
        Operation.declare(HohenheimIds.id("back_up_site_files"))
            .happened(OperationSentences.of("back_up_site_files"))
            .label(HohenheimMicrocopy.DATABASE.of("back_up_now"))
            .description(HohenheimMicrocopy.SITE.of("back_up_now_hint"))
            .icon(Icon.of("box-archive"))
            .one(SiteOperations.SITE)
            .verb(HohenheimVerbs.BACK_UP)
            .gate(HohenheimSources.OPERATOR)
            .result(Integer.class)
            .command(COMMAND)
            .background(OperationSteps.of(
                OperationSteps.step("back_up", HohenheimMicrocopy.SITE.of("back_up_step"))))
            .register();

    /** @param path the one file or folder, null for all */
    public record PathInput(@Nullable String path) {
    }

    /** @param address the address the files go to, by its full id */
    public record IntoInput(@Nullable Integer address, @Nullable String path) {
    }

    /** Backs up what stands there, then puts the backup's files back; answers the fresh backup's id. */
    public static final Operation<Row, PathInput, Integer> RESTORE_IN_PLACE =
        Operation.declare(HohenheimIds.id("restore_site_files_in_place"))
            .happened(OperationSentences.of("restore_site_files_in_place"))
            .label(HohenheimMicrocopy.SITE.of("backup_restore_in_place"))
            .description(HohenheimMicrocopy.SITE.of("backup_restore_in_place_hint"))
            .icon(Icon.of("clock-rotate-left"))
            .one(BACKUP)
            .verb(HohenheimVerbs.RESTORE_IN_PLACE)
            .gate(HohenheimSources.OPERATOR)
            .facts(OperationFact.DESTRUCTIVE)
            .input(OperationInput.of(FormSpec.builder().add(PATH).build(), PathInput.class,
                values -> new PathInput(text(values.get(PATH.name())))))
            .result(Integer.class)
            .command(COMMAND)
            .background(OperationSteps.of(
                OperationSteps.step("restore", HohenheimMicrocopy.SITE.of("backup_restore_step"))))
            .register();

    /** Puts the backup's files into another address's own files; answers how many it wrote. */
    public static final Operation<Row, IntoInput, Integer> RESTORE_INTO =
        Operation.declare(HohenheimIds.id("restore_site_files_into"))
            .happened(OperationSentences.of("restore_site_files_into"))
            .label(HohenheimMicrocopy.SITE.of("backup_restore_into"))
            .description(HohenheimMicrocopy.SITE.of("backup_restore_into_hint"))
            .icon(Icon.of("clone"))
            .one(BACKUP)
            .verb(HohenheimVerbs.RESTORE_TO_NEW)
            .gate(HohenheimSources.OPERATOR)
            .input(OperationInput.of(FormSpec.builder().add(ADDRESS).add(PATH).build(), IntoInput.class,
                values -> new IntoInput(RawValues.positiveInt(values.get(ADDRESS.name())), text(values.get(PATH.name())))))
            .result(Integer.class)
            .command(COMMAND)
            .background(OperationSteps.of(
                OperationSteps.step("restore", HohenheimMicrocopy.SITE.of("backup_restore_step"))))
            .register();

    /** Removes a settled backup, and the files only it held. */
    public static final Operation<Row, Void, Integer> DELETE =
        Operation.declare(HohenheimIds.id("delete_site_file_backup"))
            .happened(OperationSentences.of("delete_site_file_backup"))
            .label(HohenheimMicrocopy.DATABASE_DUMP.of("dump_delete"))
            .description(HohenheimMicrocopy.SITE.of("backup_delete_hint"))
            .icon(Icon.TRASH)
            .one(BACKUP)
            .verb(OperationVerb.DELETE)
            .gate(HohenheimSources.OPERATOR)
            .facts(OperationFact.DESTRUCTIVE)
            .result(Integer.class)
            .command(COMMAND)
            .register();

    static {
        OperationHandlers.attach(BACK_UP_NOW)
            .availability(Availability.batch((sites, access) -> {
                List<@Nullable Microcopy> refusals = new ArrayList<>();
                for (Row site : sites) refusals.add(SiteFileBackups.refusal(site));
                return refusals;
            }))
            .handle(call -> {
                Row made = SiteFileBackups.backUp(call.subject().get(SiteModel.ID), call.progress());
                Microcopy words = madeWords(made);
                call.reportStepDone(words);
                call.reportOutcome(words);
                return made.get(SiteFileBackupModel.ID);
            });
        OperationHandlers.attach(RESTORE_IN_PLACE)
            .applies(SiteFileBackupModel::isRestorable)
            .handle(call -> {
                PathInput input = call.input();
                SiteFileBackups.Restored restored = SiteFileBackups.restoreInPlace(call.subject(),
                    input == null ? null : input.path(), call.progress());
                Row before = Objects.requireNonNull(restored.before(), "in place backs up first");
                Microcopy words = HohenheimMicrocopy.SITE.of("backup_restored_in_place")
                    .withArg("written", restored.written()).withArg("removed", restored.removed())
                    .withArg("before", codeOf(before));
                call.reportStepDone(words);
                call.reportOutcome(words);
                return before.get(SiteFileBackupModel.ID);
            });
        OperationHandlers.attach(RESTORE_INTO)
            .applies(SiteFileBackupModel::isRestorable)
            .handle(call -> {
                IntoInput input = Objects.requireNonNull(call.input(), "the restore names its address");
                SiteFileBackups.Restored restored = SiteFileBackups.restoreInto(call.subject(),
                    Objects.requireNonNull(input.address(), "the address is required"), input.path(),
                    call.progress());
                Microcopy words = HohenheimMicrocopy.SITE.of("backup_restored_into")
                    .withArg("written", restored.written());
                call.reportStepDone(words);
                call.reportOutcome(words);
                return restored.written();
            });
        OperationHandlers.attach(DELETE)
            .applies(SiteFileBackupModel::isSettled)
            .handle(call -> {
                SiteFileBackups.delete(call.subject());
                return 1;
            });
    }

    private SiteBackupParts() {
    }

    private static @Nullable String text(@Nullable Object value) {
        return value instanceof String text && !text.isBlank() ? text : null;
    }

    private static @NonNull String codeOf(@NonNull Row backup) {
        String id = String.valueOf((Object) backup.get(SiteFileBackupModel.ID));
        return Objects.requireNonNullElse(RecordCodes.nameUnjudged(SiteFileBackupModel.MODEL_ID, id), id);
    }

    /** @return what a backup holds and what of it was new */
    private static @NonNull Microcopy madeWords(@NonNull Row made) {
        return HohenheimMicrocopy.SITE.of("backup_made").withArg("backup", codeOf(made))
            .withArg("files", Objects.requireNonNullElse(made.get(SiteFileBackupModel.FILES), 0))
            .withArg("size", Objects.requireNonNullElse(made.get(SiteFileBackupModel.SIZE_BYTES), 0L))
            .withArg("sent", Objects.requireNonNullElse(made.get(SiteFileBackupModel.SENT_BYTES), 0L));
    }

    private static final BackupLedgerList LEDGER_LIST = new BackupLedgerList(BACKUP, HohenheimSlugs.FILE_BACKUPS,
        HohenheimMicrocopy.SITE.of("backup_plural"), HohenheimMicrocopy.SITE.of("backup_singular"), 52,
        SiteBackupParts::title, DELETE, SiteFileBackupModel.CREATED_AT, SiteFileBackupModel.STATUS,
        SiteFileBackupModel.SIZE_BYTES, SiteFileBackupModel.TARGET_ID, SiteFileBackupModel.REMOTE_KEY, null);

    /** @return the operator's file backups: each address's, its Backups tab's rows, restorable from their row */
    public static @NonNull PanelResource<Row> admin() {
        return LEDGER_LIST.resource(HohenheimIds.id("site_file_backup"),
                ResourceParent.of(HohenheimSlugs.SITES, SiteFileBackupModel.SITE_ID)
                    .tab(HohenheimSlugs.Tab.BACKUPS).survivingArchive(),
                List.of(ColumnSpec.fromField(SiteFileBackupModel.SITE_NAME).filterable().build(),
                    ColumnSpec.fromField(SiteFileBackupModel.SENT_BYTES).build()), true,
                List.of(ColumnSpec.fromField(SiteFileBackupModel.FILES).hidden().build()),
                list -> list.emptyDescription(HohenheimMicrocopy.DATABASE_DUMP.of("dump_empty")))
            .actions(List.of(restoreInto(), restoreInPlace()))
            .tabs(ResourceTabs.<Row>of(List.of(RecordOverview.<Row>fields())).withContributions())
            .build();
    }

    /** An address's Backups tab: the backups of its own files, newest first, with Back up now. */
    static @NonNull ChildList<Row> tab() {
        return ChildList.<Row>of(admin())
            .label(HohenheimMicrocopy.DATABASE_DUMP.of("dump_tab"))
            .icon(Icon.of("box-archive"))
            .lead(HohenheimMicrocopy.SITE.of("backup_lead"))
            .hide(HohenheimSlugs.FILE_BACKUPS, SiteFileBackupModel.SITE_NAME.getName())
            .parentActions(HohenheimSlugs.FILE_BACKUPS, BACK_UP_NOW.id());
    }

    private static @NonNull Microcopy title(@NonNull Row backup) {
        Instant at = backup.get(SiteFileBackupModel.CREATED_AT);
        return at == null ? Microcopy.literal(codeOf(backup))
            : HohenheimMicrocopy.SITE.of("backup_title").withArg("at", at);
    }

    private static @NonNull PanelAction<Row> restoreInto() {
        return PanelAction.<Row, Integer>placesRun(RESTORE_INTO, ActionPlacement.ROW)
            .icon(Icon.of("clone")).inlineInRow(false)
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.SITE.of("backup_restore_into"),
                HohenheimMicrocopy.SITE.of("backup_restore_into_hint"), ActionStyle.DEFAULT)).build();
    }

    private static @NonNull PanelAction<Row> restoreInPlace() {
        return PanelAction.<Row, Integer>placesRun(RESTORE_IN_PLACE, ActionPlacement.ROW)
            .icon(Icon.of("clock-rotate-left")).style(ActionStyle.DESTRUCTIVE).inlineInRow(false)
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.SITE.of("backup_restore_in_place"),
                HohenheimMicrocopy.SITE.of("backup_restore_in_place_hint"), ActionStyle.DESTRUCTIVE)).build();
    }
}
