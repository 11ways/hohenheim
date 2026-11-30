package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.files.InstanceFiles;
import be.elevenways.hohenheim.server.game.GamePackage;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.hohenheim.server.runtime.FileStagingSupport;
import be.elevenways.hohenheim.server.runtime.InstanceFileSupport;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.io.FilesystemNodeKind;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * THE staging of an app's config files whose part Hohenheim owns: such a file is the owner's, and each staging writes
 * only Hohenheim's keys of it (the rendered config-file row's), every other byte as the file in the workload holds it.
 *
 * AIDEV-NOTE: the parts are DATA, declared by the app's package ({@link GamePackage#ownedParts}: a proxy's tables
 * and the package's own {@code files}), so this code knows no game and no file; a config file no part names is
 * staged whole, as every config file was before. A file the workload does not hold yet is staged whole too: the row
 * is its starting document. Found 2026-11-30: a Paper backend's config/paper-global.yml, which Paper rewrites with
 * every setting and its owner edits, came back as the template's six lines at every deploy.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class OwnedFileParts {

    private OwnedFileParts() {
    }

    /** @return where the app mounts the named volume in its container, null when it declares no such volume */
    public static @Nullable String volumeRoot(@NonNull Row instance, @NonNull String volume) {
        Object mounted = RawValues.map(InstanceModel.settingsOf(instance).get(DockerContainerKind.VOLUMES.getName()))
            .get(volume);
        return mounted instanceof String root && !root.isBlank() ? root.strip() : null;
    }

    /**
     * @return per container path, the part of that file the app's package declares Hohenheim's; a part in a volume
     *         the app does not declare is none
     */
    public static @NonNull Map<String, OwnedFilePart> of(@NonNull Row instance) {
        GamePackage declared = GamePackages.of(instance);
        Map<String, OwnedFilePart> parts = new LinkedHashMap<>();
        if (declared == null) {
            return parts;
        }
        for (OwnedFilePart part : declared.ownedParts()) {
            String root = volumeRoot(instance, part.volume());
            if (root != null) {
                parts.put(part.pathUnder(root), part);
            }
        }
        return parts;
    }

    /**
     * The files as they are staged into the workload: each one whose part Hohenheim owns is the file the workload
     * holds at that path with Hohenheim's keys carried in from the rendered row.
     *
     * @param rendered the app's config files, rendered with its variables
     * @throws Violations {@code config_file_part_unreadable} when the workload's file cannot be read without guessing
     *                    which lines are Hohenheim's, {@code config_file_part_not_a_file} when the path holds no
     *                    regular file, {@code config_file_part_not_text} when it is no UTF-8 text,
     *                    {@code files_unsupported} when the runtime cannot read the files it holds
     * @throws IOException when the workload's file cannot be read now
     */
    public static @NonNull List<FileStagingSupport.StagedFile> carried(
            @NonNull Row instance, @NonNull InstanceRuntime runtime, @NonNull String handle,
            @NonNull List<FileStagingSupport.StagedFile> rendered) throws IOException {
        Map<String, OwnedFilePart> parts = of(instance);
        if (parts.isEmpty()) {
            return rendered;
        }
        List<FileStagingSupport.StagedFile> staged = new ArrayList<>(rendered.size());
        for (FileStagingSupport.StagedFile file : rendered) {
            OwnedFilePart part = parts.get(file.containerPath().replaceAll("/+", "/"));
            if (part == null) {
                staged.add(file);
                continue;
            }
            if (!(runtime instanceof InstanceFileSupport files)) {
                throw HohenheimViolations.instanceRefusal("files_unsupported", instance, null);
            }
            String held = heldText(instance, files, handle, file.containerPath());
            if (held == null) {
                staged.add(file);
                continue;
            }
            try {
                staged.add(new FileStagingSupport.StagedFile(file.containerPath(),
                    part.format().carry(file.content(), held, part.owns()), file.mode()));
            } catch (FileFormat.Unreadable unreadable) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("config_file_part_unreadable")
                    .withArg("name", String.valueOf((Object) instance.get(InstanceModel.NAME)))
                    .withArg("path", file.containerPath()).withArg("keys", String.join(", ", part.owns()))
                    .withArg("line", unreadable.line()).withArg("column", unreadable.column()));
            }
        }
        return staged;
    }

    /** @return the text of the file the workload holds at the path, null when it holds nothing there */
    private static @Nullable String heldText(@NonNull Row instance, @NonNull InstanceFileSupport files,
                                             @NonNull String handle, @NonNull String path) throws IOException {
        InstanceFileSupport.Entry entry;
        try {
            entry = files.stat(handle, path);
        } catch (FileNotFoundException absent) {
            return null;
        }
        if (entry.kind() != FilesystemNodeKind.FILE) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("config_file_part_not_a_file")
                .withArg("name", String.valueOf((Object) instance.get(InstanceModel.NAME))).withArg("path", path));
        }
        byte[] held = files.readFile(handle, path, InstanceFiles.maxFileBytes());
        try {
            // Strict: a byte that is no UTF-8 would come back as another, and every byte but Hohenheim's is the owner's.
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(held)).toString();
        } catch (CharacterCodingException notText) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("config_file_part_not_text")
                .withArg("name", String.valueOf((Object) instance.get(InstanceModel.NAME))).withArg("path", path));
        }
    }
}
