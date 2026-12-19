package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.instance.InstanceBackupOperations;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.backup.borg.BorgRestores;
import be.elevenways.hohenheim.server.instance.MoveWork;
import be.elevenways.hohenheim.site.SiteOperations;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.OperationSteps;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.content.ContentStoreException;
import be.elevenways.zenit.server.content.PrivateUploads;
import be.elevenways.zenit.server.operation.Availability;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * The file manager's verbs as operations, on an app's volumes and on a site's own stored files, so an assistant reads
 * and changes files through the same {@link InstanceFiles} checks and {@link FileVerbs} activity the Files tab, SFTP
 * and the automation API use.
 *
 * AIDEV-NOTE: one set of five verbs over two subject kinds: the same inputs, the same handlers ({@link #attach}), only
 * the subject, its gate and the words of its move differ. No writer of their own: each handler is one call of
 * {@link InstanceFiles} or {@link FileVerbs}, which ask the root's capability again and keep the containment and
 * managed-file rules. They record no sentence of their own beyond happened: FileVerbs records the FILES_* activity, as
 * for every lane.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class InstanceFileOperations {

    private static final OperationCommand COMMAND = OperationCommand.perSubject(InstanceOperations.KEYS)
        .execution(CommandExecution.OUTSIDE_TRANSACTION);

    private static final OperationCommand SITE_COMMAND = OperationCommand.perSubject()
        .execution(CommandExecution.OUTSIDE_TRANSACTION);

    /** A site's file verbs admit whoever manages it, refusing in the site files' own words. */
    private static final OperationGate SITE_GATE = OperationGate.open().subjectCapability(HohenheimCapabilities.MANAGE)
        .refusing(HohenheimRefusalReason.SITE_FILES_NOT_PERMITTED);

    /** The file or folder a read reads; left out, the app's first volume. */
    public static final StringField READ_PATH = StringField.builder("path")
        .label(HohenheimMicrocopy.HOHENHEIM.of("app_file_path"))
        .help(HohenheimMicrocopy.HOHENHEIM.of("app_file_read_path_help"))
        .build();

    /** The file or folder a write, a delete or a move acts on. */
    public static final StringField PATH = StringField.builder("path")
        .label(HohenheimMicrocopy.HOHENHEIM.of("app_file_path"))
        .help(HohenheimMicrocopy.HOHENHEIM.of("app_file_path_help"))
        .required()
        .build();

    /**
     * A written file's new text, kept byte for byte.
     *
     * AIDEV-NOTE: plain text, never {@code .lines()}: a text of one entry per line travels as a list whose blank
     * entries and final newline the shared coercion leaves out on purpose (R12/R13 P10), and a file is no list.
     */
    public static final TextField CONTENT = TextField.builder("content")
        .label(HohenheimMicrocopy.HOHENHEIM.of("app_file_content"))
        .help(HohenheimMicrocopy.HOHENHEIM.of("app_file_content_help"))
        .build();

    /**
     * The reference of a file uploaded beforehand (request_upload_path), written as the file byte for byte instead of
     * {@link #CONTENT}: any size the upload took, binary included, streamed, never held whole.
     */
    public static final StringField UPLOAD = StringField.builder("upload")
        .label(HohenheimMicrocopy.HOHENHEIM.of("app_file_upload"))
        .help(HohenheimMicrocopy.HOHENHEIM.of("app_file_upload_help"))
        .build();

    /**
     * The permission bits an app's written file is given, as octal ({@code 0755}); left out, a replaced file keeps its
     * own. A site's own files take none: their store keeps no mode.
     */
    public static final StringField MODE = StringField.builder("mode")
        .label(HohenheimMicrocopy.HOHENHEIM.of("app_file_mode"))
        .help(HohenheimMicrocopy.HOHENHEIM.of("app_file_mode_help"))
        .build();

    /** Where a move puts the file or folder. */
    public static final StringField TO = StringField.builder("to")
        .label(HohenheimMicrocopy.HOHENHEIM.of("app_file_to"))
        .help(HohenheimMicrocopy.HOHENHEIM.of("app_file_to_help"))
        .required()
        .build();

    /** @param path the file or folder, null for the app's first volume */
    public record PathInput(@Nullable String path) {
    }

    /** What a write of one file names, whichever subject's files it writes. */
    public interface Writing {

        /** @return the file */
        @Nullable String path();

        /** @return its new text, null for empty */
        @Nullable String content();

        /** @return the reference of an uploaded file written instead of {@link #content()}, null for none */
        @Nullable String upload();

        /** @return the permission bits it lands with ({@link #MODE}), null for none */
        @Nullable String mode();
    }

    /**
     * A write of a site's own file, whose store keeps no mode.
     *
     * @param path    the file
     * @param content its new text, null for empty
     * @param upload  the reference of an uploaded file written instead, null for none
     */
    public record WriteInput(@Nullable String path, @Nullable String content, @Nullable String upload)
        implements Writing {

        @Override
        public @Nullable String mode() {
            return null;
        }
    }

    /**
     * A write of an app's file.
     *
     * @param path    the file
     * @param content its new text, null for empty
     * @param upload  the reference of an uploaded file written instead, null for none
     * @param mode    the permission bits it lands with, null for none ({@link #MODE})
     */
    public record AppWriteInput(@Nullable String path, @Nullable String content, @Nullable String upload,
                                @Nullable String mode) implements Writing {
    }

    /**
     * @param path the file or folder moved
     * @param to   where it goes
     */
    public record MoveInput(@Nullable String path, @Nullable String to) {
    }

    /**
     * What a read found: a folder's entries, or a file's text (null for a binary file, whose size alone is said).
     *
     * @param roots every volume mount point of the app
     * @param room  a site's own files: their limit, use and where they are kept; null for an app
     */
    public record Read(@NonNull String path, @Nullable List<InstanceFiles.Entry> entries, @Nullable String text,
                       long size, @NonNull List<String> roots, SiteFiles.@Nullable Room room) {
    }

    private static final OperationInput<PathInput> READ_INPUT = OperationInput.of(
        FormSpec.builder().add(READ_PATH).build(), PathInput.class, values -> new PathInput(values.get(READ_PATH)));

    private static final OperationInput<PathInput> PATH_INPUT = OperationInput.of(
        FormSpec.builder().add(PATH).build(), PathInput.class, values -> new PathInput(values.get(PATH)));

    private static final OperationInput<WriteInput> WRITE_INPUT = OperationInput.of(
        FormSpec.builder().add(PATH).add(CONTENT).add(UPLOAD).build(), WriteInput.class,
        values -> new WriteInput(values.get(PATH), values.get(CONTENT), values.get(UPLOAD)));

    private static final OperationInput<AppWriteInput> APP_WRITE_INPUT = OperationInput.of(
        FormSpec.builder().add(PATH).add(CONTENT).add(UPLOAD).add(MODE).build(), AppWriteInput.class,
        values -> new AppWriteInput(values.get(PATH), values.get(CONTENT), values.get(UPLOAD), values.get(MODE)));

    private static final OperationInput<MoveInput> MOVE_INPUT = OperationInput.of(
        FormSpec.builder().add(PATH).add(TO).build(), MoveInput.class,
        values -> new MoveInput(values.get(PATH), values.get(TO)));

    /** Reads a file or lists a folder of an app's volumes. */
    public static final Operation<Row, PathInput, Read> READ = Operation.declare(HohenheimIds.id("read_app_file"))
        .label(HohenheimMicrocopy.HOHENHEIM.of("app_file_read"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("app_file_read_description"))
        .happened(OperationSentences.of("read_app_file"))
        .icon(Icon.of("folder-open"))
        .one(InstanceOperations.INSTANCE)
        .gate(InstanceOperations.gate(HohenheimCapabilities.FILES_READ))
        .input(READ_INPUT)
        .result(Read.class)
        .facts(OperationFact.READ_ONLY, OperationFact.REACHES_OUTSIDE)
        .register();

    /** Creates or replaces a file of an app's volumes with the given text. */
    public static final Operation<Row, AppWriteInput, String> WRITE =
        Operation.declare(HohenheimIds.id("write_app_file"))
        .label(HohenheimMicrocopy.HOHENHEIM.of("app_file_write"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("app_file_write_description"))
        .happened(OperationSentences.of("write_app_file"))
        .icon(Icon.of("pen-to-square"))
        .one(InstanceOperations.INSTANCE)
        .gate(InstanceOperations.gate(HohenheimCapabilities.FILES_WRITE))
        .input(APP_WRITE_INPUT)
        .result(String.class)
        .facts(OperationFact.IDEMPOTENT, OperationFact.REACHES_OUTSIDE)
        .command(COMMAND)
        .register();

    /** Makes a folder in an app's volumes. */
    public static final Operation<Row, PathInput, String> MAKE_FOLDER =
        Operation.declare(HohenheimIds.id("make_app_folder"))
            .label(HohenheimMicrocopy.HOHENHEIM.of("app_folder_make"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("app_folder_make_description"))
            .happened(OperationSentences.of("make_app_folder"))
            .icon(Icon.of("folder-plus"))
            .one(InstanceOperations.INSTANCE)
            .gate(InstanceOperations.gate(HohenheimCapabilities.FILES_WRITE))
            .input(PATH_INPUT)
            .result(String.class)
            .facts(OperationFact.IDEMPOTENT, OperationFact.REACHES_OUTSIDE)
            .command(COMMAND)
            .register();

    /** Deletes a file, a link or a folder tree of an app's volumes. */
    public static final Operation<Row, PathInput, String> DELETE =
        Operation.declare(HohenheimIds.id("delete_app_file"))
            .label(HohenheimMicrocopy.HOHENHEIM.of("app_file_delete"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("app_file_delete_description"))
            .happened(OperationSentences.of("delete_app_file"))
            .icon(Icon.TRASH)
            .one(InstanceOperations.INSTANCE)
            .gate(InstanceOperations.gate(HohenheimCapabilities.FILES_WRITE))
            .input(PATH_INPUT)
            .result(String.class)
            .facts(OperationFact.DESTRUCTIVE, OperationFact.IDEMPOTENT, OperationFact.REACHES_OUTSIDE)
            .command(COMMAND)
            .register();

    /** Renames or moves a file or folder inside an app's volumes. */
    public static final Operation<Row, MoveInput, String> MOVE = Operation.declare(HohenheimIds.id("move_app_file"))
        .label(HohenheimMicrocopy.HOHENHEIM.of("app_file_move"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("app_file_move_description"))
        .happened(OperationSentences.of("move_app_file"))
        .icon(Icon.of("arrow-right-arrow-left"))
        .one(InstanceOperations.INSTANCE)
        .gate(InstanceOperations.gate(HohenheimCapabilities.FILES_WRITE))
        .input(MOVE_INPUT)
        .result(String.class)
        .facts(OperationFact.IDEMPOTENT, OperationFact.REACHES_OUTSIDE)
        .command(COMMAND)
        .register();

    /** Reads a file or lists a folder of a site's own files. */
    public static final Operation<Row, PathInput, Read> READ_SITE = Operation.declare(HohenheimIds.id("read_site_file"))
        .label(HohenheimMicrocopy.HOHENHEIM.of("site_file_read"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("site_file_read_description"))
        .happened(OperationSentences.of("read_site_file"))
        .icon(Icon.of("folder-open"))
        .one(SiteOperations.SITE)
        .gate(SITE_GATE)
        .input(READ_INPUT)
        .result(Read.class)
        .facts(OperationFact.READ_ONLY)
        .register();

    /**
     * Reads a file or lists a folder of a Borg backup, as its Files tab shows it (board FO144 4d); while its list is
     * read from the repository it answers how far that is, never a part of a list.
     */
    public static final Operation<Row, PathInput, Read> READ_BACKUP =
        Operation.declare(HohenheimIds.id("read_backup_file"))
            .label(HohenheimMicrocopy.HOHENHEIM.of("backup_file_read"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("backup_file_read_description"))
            .happened(OperationSentences.of("read_backup_file"))
            .icon(Icon.of("folder-open"))
            .one(InstanceBackupOperations.BACKUP)
            // FileRoot.Backup asks backups and files.read on the backup's app at every read (ruling B5).
            .gate(OperationGate.open())
            .input(READ_INPUT)
            .result(Read.class)
            .facts(OperationFact.READ_ONLY, OperationFact.REACHES_OUTSIDE)
            .register();

    /** Creates or replaces a file of a site's own files with the given text. */
    public static final Operation<Row, WriteInput, String> WRITE_SITE =
        Operation.declare(HohenheimIds.id("write_site_file"))
            .label(HohenheimMicrocopy.HOHENHEIM.of("site_file_write"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("site_file_write_description"))
            .happened(OperationSentences.of("write_site_file"))
            .icon(Icon.of("pen-to-square"))
            .one(SiteOperations.SITE)
            .gate(SITE_GATE)
            .input(WRITE_INPUT)
            .result(String.class)
            .facts(OperationFact.IDEMPOTENT)
            .command(SITE_COMMAND)
            .register();

    /** Makes a folder in a site's own files. */
    public static final Operation<Row, PathInput, String> MAKE_SITE_FOLDER =
        Operation.declare(HohenheimIds.id("make_site_folder"))
            .label(HohenheimMicrocopy.HOHENHEIM.of("site_folder_make"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("site_folder_make_description"))
            .happened(OperationSentences.of("make_site_folder"))
            .icon(Icon.of("folder-plus"))
            .one(SiteOperations.SITE)
            .gate(SITE_GATE)
            .input(PATH_INPUT)
            .result(String.class)
            .facts(OperationFact.IDEMPOTENT)
            .command(SITE_COMMAND)
            .register();

    /** Deletes a file or a folder tree of a site's own files. */
    public static final Operation<Row, PathInput, String> DELETE_SITE =
        Operation.declare(HohenheimIds.id("delete_site_file"))
            .label(HohenheimMicrocopy.HOHENHEIM.of("site_file_delete"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("site_file_delete_description"))
            .happened(OperationSentences.of("delete_site_file"))
            .icon(Icon.TRASH)
            .one(SiteOperations.SITE)
            .gate(SITE_GATE)
            .input(PATH_INPUT)
            .result(String.class)
            .facts(OperationFact.DESTRUCTIVE, OperationFact.IDEMPOTENT)
            .command(SITE_COMMAND)
            .register();

    /** Renames or moves a file or folder inside a site's own files. */
    public static final Operation<Row, MoveInput, String> MOVE_SITE = Operation.declare(HohenheimIds.id("move_site_file"))
        .label(HohenheimMicrocopy.HOHENHEIM.of("site_file_move"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("site_file_move_description"))
        .happened(OperationSentences.of("move_site_file"))
        .icon(Icon.of("arrow-right-arrow-left"))
        .one(SiteOperations.SITE)
        .gate(SITE_GATE)
        .input(MOVE_INPUT)
        .result(String.class)
        .facts(OperationFact.IDEMPOTENT)
        .command(SITE_COMMAND)
        .register();

    /**
     * One archive's run: two of them may never race on one record (the subject's own lease), while every other verb
     * of the record goes on beside it.
     */
    private static final OperationCommand ARCHIVE_COMMAND = OperationCommand.perSubject()
        .execution(CommandExecution.OUTSIDE_TRANSACTION);

    /** Unpacks an archive of an app's volumes into one of its folders, in the background. */
    public static final Operation<Row, MoveInput, String> EXTRACT = archiveOperation("extract_app_archive",
        "app_archive_extract", InstanceOperations.INSTANCE, InstanceOperations.gate(HohenheimCapabilities.FILES_WRITE),
        "file-zipper");

    /** Packs a folder of an app's volumes into a new archive beside it, in the background. */
    public static final Operation<Row, MoveInput, String> PACK = archiveOperation("pack_app_folder",
        "app_folder_pack", InstanceOperations.INSTANCE, InstanceOperations.gate(HohenheimCapabilities.FILES_WRITE),
        "box-archive");

    /** Unpacks an archive of a site's own files into one of its folders, in the background. */
    public static final Operation<Row, MoveInput, String> EXTRACT_SITE = archiveOperation("extract_site_archive",
        "site_archive_extract", SiteOperations.SITE, SITE_GATE, "file-zipper");

    /** Packs a folder of a site's own files into a new archive beside it, in the background. */
    public static final Operation<Row, MoveInput, String> PACK_SITE = archiveOperation("pack_site_folder",
        "site_folder_pack", SiteOperations.SITE, SITE_GATE, "box-archive");

    /**
     * @param words the label's key; its description is the same key with {@code _description}, its one step's line
     *              the same key with {@code _step}
     */
    private static @NonNull Operation<Row, MoveInput, String> archiveOperation(
            @NonNull String id, @NonNull String words, @NonNull SubjectType<Row> subject, @NonNull OperationGate gate,
            @NonNull String icon) {
        return Operation.declare(HohenheimIds.id(id))
            .label(HohenheimMicrocopy.HOHENHEIM.of(words))
            .description(HohenheimMicrocopy.HOHENHEIM.of(words + "_description"))
            .happened(OperationSentences.of(id))
            .icon(Icon.of(icon))
            .one(subject)
            .gate(gate)
            .input(MOVE_INPUT)
            .result(String.class)
            .facts(OperationFact.REACHES_OUTSIDE)
            .command(ARCHIVE_COMMAND)
            .background(OperationSteps.of(OperationSteps.step(id, HohenheimMicrocopy.HOHENHEIM.of(words + "_step"))))
            .register();
    }

    static {
        // A change of an app or of an address in a move is refused in the move's words before it waits for the record
        // the move holds, as every verb of the record is; a read never waits, so it is never refused.
        Availability<Row> siteNotMoving = (site, access) -> SiteFiles.refusalWhileMoving(site);
        attach(READ, WRITE, MAKE_FOLDER, DELETE, MOVE, app -> FileRoot.app(
            Objects.requireNonNull(app.get(InstanceModel.ID))), app -> true, MoveWork.NOT_MOVING);
        attach(READ_SITE, WRITE_SITE, MAKE_SITE_FOLDER, DELETE_SITE, MOVE_SITE, site -> FileRoot.site(
            Objects.requireNonNull(site.get(SiteModel.ID))), SiteFiles::servesOwnFiles, siteNotMoving);
        attachArchives(EXTRACT, PACK, app -> FileRoot.app(Objects.requireNonNull(app.get(InstanceModel.ID))),
            app -> true, MoveWork.NOT_MOVING);
        attachArchives(EXTRACT_SITE, PACK_SITE, site -> FileRoot.site(Objects.requireNonNull(site.get(SiteModel.ID))),
            SiteFiles::servesOwnFiles, siteNotMoving);
        OperationHandlers.attach(READ_BACKUP)
            .applies(backup -> InstanceBackupModel.isRestorable(backup) && BorgRestores.inRepository(backup))
            .handle(call -> read(FileRoot.backup(Objects.requireNonNull(call.subject().get(InstanceBackupModel.ID))),
                Objects.requireNonNull(call.input()).path()));
    }

    private InstanceFileOperations() {
    }

    /** Installs the handlers; idempotent through the class initializer. */
    public static void init() {
    }

    /** THE handlers of one subject kind's five verbs, over the root its subject names. */
    private static void attach(@NonNull Operation<Row, PathInput, Read> read,
                               @NonNull Operation<Row, ? extends Writing, String> write,
                               @NonNull Operation<Row, PathInput, String> makeFolder,
                               @NonNull Operation<Row, PathInput, String> delete,
                               @NonNull Operation<Row, MoveInput, String> move,
                               @NonNull Function<Row, FileRoot> rootOf, @NonNull Predicate<Row> offered,
                               @NonNull Availability<Row> notMoving) {
        OperationHandlers.attach(read).applies(offered::test)
            .handle(call -> read(rootOf.apply(call.subject()), Objects.requireNonNull(call.input()).path()));
        // A write that found the file already holding exactly its content answers no path: nothing was done, and the
        // write said so itself (OwnedFileParts.landing), so no "done" stands beside "Already the same" (R4).
        OperationHandlers.attach(write).applies(offered::test).availability(notMoving).handle(call -> {
            Writing input = Objects.requireNonNull(call.input());
            String path = Objects.requireNonNull(input.path());
            FileRoot root = rootOf.apply(call.subject());
            boolean written = input.upload() == null
                ? new FileVerbs().write(root, path,
                    Objects.requireNonNullElse(input.content(), "").getBytes(StandardCharsets.UTF_8), input.mode())
                : writeUploaded(call.attachment(PrivateUploads.SOURCE), root, path, input);
            return written ? path : null;
        });
        OperationHandlers.attach(makeFolder).applies(offered::test).availability(notMoving).handle(call -> {
            String path = Objects.requireNonNull(Objects.requireNonNull(call.input()).path());
            new FileVerbs().makeDirectory(rootOf.apply(call.subject()), path);
            return path;
        });
        OperationHandlers.attach(delete).applies(offered::test).availability(notMoving).handle(call -> {
            String path = Objects.requireNonNull(Objects.requireNonNull(call.input()).path());
            new FileVerbs().delete(rootOf.apply(call.subject()), path);
            return path;
        });
        OperationHandlers.attach(move).applies(offered::test).availability(notMoving).handle(call -> {
            MoveInput input = Objects.requireNonNull(call.input());
            String from = Objects.requireNonNull(input.path());
            String to = Objects.requireNonNull(input.to());
            new FileVerbs().rename(rootOf.apply(call.subject()), from, to);
            return from + " -> " + to;
        });
    }

    /**
     * Writes the uploaded file the input names at {@code path}, streamed from where the upload keeps it; the take is
     * final only once the call succeeds, so a refused or failed write leaves the reference to be used again.
     *
     * @return as {@link FileVerbs#uploadStreamed}
     * @throws Violations {@code files_upload_with_content} when a text is given too, {@code files_upload_unknown} when
     *                    no upload of the caller's session waits under the reference, {@code files_failed} when one
     *                    waits but its stored bytes cannot be opened (nothing is written then)
     */
    private static boolean writeUploaded(PrivateUploads.@Nullable UploadSource uploads, @NonNull FileRoot root,
                                         @NonNull String path, @NonNull Writing input) {
        if (input.content() != null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_upload_with_content"));
        }
        String reference = Objects.requireNonNull(input.upload()).trim();
        PrivateUploads.Streamed upload;
        InputStream body;
        try {
            upload = uploads == null || reference.isEmpty() ? null : uploads.takeStreamed(reference);
            if (upload == null) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_upload_unknown")
                    .withArg("reference", reference));
            }
            body = upload.open();
        } catch (IOException | IllegalStateException | ContentStoreException unstored) {
            // AIDEV-NOTE: an upload whose row outlived its bytes is refused by the source as an IllegalStateException
            // (McpUploads' claim) or by the store as UNKNOWN_BLOB/INTEGRITY: the tool's own words, never a crash.
            Blast.log("FILES: the upload", reference, "has no readable stored bytes:", unstored.getMessage());
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_failed"));
        }
        try {
            return new FileVerbs().uploadStreamed(root, path, body, upload.size(), input.mode());
        } finally {
            try {
                body.close();
            } catch (IOException kept) {
                // The write's own outcome stands: closing the read of the upload changes nothing written.
                Blast.log("FILES: the read of the upload", reference, "did not close -", kept.getMessage());
            }
        }
    }

    /**
     * THE handlers of one subject kind's two archive verbs: {@code path} is what is read (the archive, the folder) and
     * {@code to} what is written (the folder unpacked into, the new archive); the run's outcome says what was written.
     */
    private static void attachArchives(@NonNull Operation<Row, MoveInput, String> extract,
                                       @NonNull Operation<Row, MoveInput, String> pack,
                                       @NonNull Function<Row, FileRoot> rootOf, @NonNull Predicate<Row> offered,
                                       @NonNull Availability<Row> notMoving) {
        OperationHandlers.attach(extract).applies(offered::test).availability(notMoving).handle(call -> {
            MoveInput input = Objects.requireNonNull(call.input());
            String folder = Objects.requireNonNull(input.to());
            InstanceFiles.Archived unpacked = new FileVerbs().extract(rootOf.apply(call.subject()),
                Objects.requireNonNull(input.path()), folder, call.progress());
            // The archive's own copy of a managed file is named: the rest of its folder unpacked, that file left out.
            call.reportOutcome(HohenheimMicrocopy.HOHENHEIM.of(unpacked.managed().isEmpty() ? "archive_unpacked"
                    : "archive_unpacked_managed").withArg("files", unpacked.files())
                .withArg("folders", unpacked.folders()).withArg("links", unpacked.links())
                .withArg("left", unpacked.leftOut()).withArg("bytes", unpacked.bytes()).withArg("folder", folder)
                .withArg("managed", String.join(", ", unpacked.managed())));
            return folder;
        });
        OperationHandlers.attach(pack).applies(offered::test).availability(notMoving).handle(call -> {
            MoveInput input = Objects.requireNonNull(call.input());
            String archive = Objects.requireNonNull(input.to());
            InstanceFiles.Archived packed = new FileVerbs().pack(rootOf.apply(call.subject()),
                Objects.requireNonNull(input.path()), archive, call.progress());
            call.reportOutcome(HohenheimMicrocopy.HOHENHEIM.of("archive_packed").withArg("files", packed.files())
                .withArg("folders", packed.folders()).withArg("links", packed.links())
                .withArg("left", packed.leftOut()).withArg("bytes", packed.bytes()).withArg("archive", archive));
            return archive;
        });
    }

    /** @return the folder's listing, or the file's text, or for a binary file its size alone */
    private static @NonNull Read read(@NonNull FileRoot root, @Nullable String path) {
        InstanceFiles files = new InstanceFiles();
        InstanceFiles.Entry leaf = path == null || path.isEmpty() ? null : files.stat(root, path);
        if (path != null && !path.isEmpty() && leaf == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_not_found"));
        }
        SiteFiles.Room room = roomOf(root);
        if (leaf == null || "DIRECTORY".equals(leaf.kind())) {
            InstanceFiles.Listing listing = files.list(root, path);
            return new Read(listing.path(), listing.entries(), null, 0, listing.volumeRoots(), room);
        }
        byte[] content = files.read(root, path);
        return new Read(path, null, textOf(content), content.length, files.volumeRoots(root), room);
    }

    /** @return a site's room, which every read of its files says; null for an app's volumes and a shared folder */
    private static SiteFiles.@Nullable Room roomOf(@NonNull FileRoot root) {
        return switch (root) {
            case FileRoot.App app -> null;
            case FileRoot.Folder folder -> null;
            case FileRoot.Backup backup -> null;
            case FileRoot.Site site -> {
                try {
                    yield SiteFiles.roomOf(site.siteId());
                } catch (IOException unreadable) {
                    throw new UncheckedIOException(unreadable);
                }
            }
        };
    }

    /** @return the bytes as UTF-8 text, null for bytes that are no text (a NUL or an invalid sequence) */
    private static @Nullable String textOf(byte @NonNull [] content) {
        for (byte b : content) {
            if (b == 0) return null;
        }
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content)).toString();
        } catch (CharacterCodingException binary) {
            return null;
        }
    }
}
