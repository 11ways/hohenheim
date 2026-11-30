package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateFileModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.server.files.InstanceFiles;
import be.elevenways.hohenheim.server.game.GamePackage;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.hohenheim.server.runtime.FileStagingSupport;
import be.elevenways.hohenheim.server.runtime.InstanceFileSupport;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
        return volumeRoot(InstanceModel.settingsOf(instance), volume);
    }

    /** @return where an app or template's settings mount the named volume, null when they declare no such volume */
    public static @Nullable String volumeRoot(@Nullable Map<String, ?> settings, @NonNull String volume) {
        Object mounted = settings == null ? null
            : RawValues.map(settings.get(DockerContainerKind.VOLUMES.getName())).get(volume);
        return mounted instanceof String root && !root.isBlank() ? root.strip() : null;
    }

    /**
     * Moves an app's config-file rows with the volume they are in when its mount moves, so none is staged into the
     * container's own layer where the volume used to be. A row that would land on a file Hohenheim adopts from the
     * volume (a proxy's own config file) is removed instead: the file in the volume becomes Hohenheim's copy at its
     * next write, never a template's leftover. A row that would land on another row's path goes, that row kept.
     *
     * AIDEV-NOTE: coordinator's ruling 2026-11-30, after an imported proxy's app mounted its data volume at
     * /home/container and kept its template's /data/velocity.toml and /data/forwarding.secret rows.
     *
     * @param before  the volumes the app mounted, name to container path
     * @param after   the volumes it mounts now
     * @param adopted the container paths, under the new mounts, of the files Hohenheim adopts from the volume
     */
    public static void followVolumes(int instanceId, @NonNull Map<?, ?> before, @NonNull Map<?, ?> after,
                                     @NonNull Set<String> adopted) {
        Model files = Models.get(InstanceFileModel.class);
        List<Row> rows = null;
        for (Map.Entry<?, ?> volume : before.entrySet()) {
            if (!(volume.getValue() instanceof String was) || !(after.get(volume.getKey()) instanceof String now)
                    || was.isBlank() || now.isBlank() || was.strip().equals(now.strip())) {
                continue;
            }
            String from = was.strip().replaceAll("/+$", "");
            String to = now.strip().replaceAll("/+$", "");
            if (rows == null) {
                rows = files.find().where(InstanceFileModel.INSTANCE_ID.eq(instanceId)).all();
            }
            Set<String> held = new HashSet<>();
            rows.forEach(row -> held.add(row.get(InstanceFileModel.CONTAINER_PATH)));
            for (Row row : rows) {
                String path = row.get(InstanceFileModel.CONTAINER_PATH);
                if (path == null || !path.startsWith(from + "/")) {
                    continue;
                }
                String moved = to + path.substring(from.length());
                if (adopted.contains(moved) || held.contains(moved)) {
                    files.delete(row);
                } else {
                    row.set(InstanceFileModel.CONTAINER_PATH, moved);
                    files.save(row);
                }
            }
        }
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
     * The app's config-file rows whose part's {@code when} its environment holds, every other one removed: a file only
     * some server types read is no record of an app of another type, so nothing stages it and nothing guards it as
     * managed (found 2026-11-30: a CUSTOM server kept the Paper-only paper-global.yml record, which file_delete then
     * refused as managed). The rows are derived from the template each time: a part whose {@code when} holds again is
     * made again from its template's file, under the app's own mount, so a removed row is no tombstone (coordinator's
     * ruling 2026-11-30).
     *
     * @return the rows that stay, in their order, then the ones made again
     */
    public static @NonNull List<Row> applicable(@NonNull Row instance, @NonNull List<Row> files) {
        Map<String, OwnedFilePart> parts = of(instance);
        if (parts.isEmpty()) {
            return files;
        }
        Map<String, String> environment = new InstanceVariables().startEnvironment(instance);
        List<Row> kept = new ArrayList<>(files.size());
        Set<String> held = new HashSet<>();
        for (Row file : files) {
            String path = file.get(InstanceFileModel.CONTAINER_PATH);
            OwnedFilePart part = path == null ? null : parts.get(path.replaceAll("/+", "/"));
            if (part != null && !part.when().holdsFor(environment)) {
                Models.get(InstanceFileModel.class).delete(file);
            } else {
                kept.add(file);
                if (path != null) held.add(path.replaceAll("/+", "/"));
            }
        }
        Map<String, OwnedFilePart> missing = new LinkedHashMap<>();
        parts.forEach((path, part) -> {
            // Only a part whose rule can fail is ever removed by it; one that always holds is left as its owner has it.
            if (!part.when().values().isEmpty() && part.when().holdsFor(environment) && !held.contains(path)) {
                missing.put(path, part);
            }
        });
        if (!missing.isEmpty()) {
            kept.addAll(madeAgain(instance, missing));
        }
        return kept;
    }

    /**
     * @param missing per app path, the part whose row the app lacks
     * @return the rows made from the app's template's files of those parts, as the create copied them
     */
    private static @NonNull List<Row> madeAgain(@NonNull Row instance, @NonNull Map<String, OwnedFilePart> missing) {
        Row template = instance.get(InstanceModel.TEMPLATE_ID) instanceof Integer templateId
            ? Models.get(InstanceTemplateModel.class).findById(templateId) : null;
        if (template == null) {
            return List.of();
        }
        Map<String, ?> mounts = RawValues.map(template.get(InstanceTemplateModel.SETTINGS));
        Map<String, Row> shipped = new HashMap<>();
        for (Row file : Models.get(InstanceTemplateFileModel.class).findByTemplateId(template.get(
                InstanceTemplateModel.ID))) {
            String path = file.get(InstanceTemplateFileModel.CONTAINER_PATH);
            if (path != null) shipped.put(path.replaceAll("/+", "/"), file);
        }
        Model files = Models.get(InstanceFileModel.class);
        List<Row> made = new ArrayList<>();
        missing.forEach((path, part) -> {
            String root = volumeRoot(mounts, part.volume());
            Row source = root == null ? null : shipped.get(part.pathUnder(root));
            if (source == null) {
                return;
            }
            Row file = files.createEmptyRow();
            file.set(InstanceFileModel.INSTANCE_ID, instance.get(InstanceModel.ID));
            file.set(InstanceFileModel.CONTAINER_PATH, path);
            file.set(InstanceFileModel.CONTENT, source.get(InstanceTemplateFileModel.CONTENT));
            file.set(InstanceFileModel.MODE, source.get(InstanceTemplateFileModel.MODE));
            files.save(file);
            made.add(file);
        });
        return made;
    }

    /**
     * The files as they are staged into the workload: each one whose part Hohenheim owns is the file the workload
     * holds at that path with Hohenheim's keys carried in from the rendered row, in the mode the workload's file has
     * (the rows of parts whose {@code when} fails are gone already: {@link #applicable}).
     *
     * @param rendered    the app's config files, rendered with its variables
     * @param withdrawing whether this staging carries a write whose rows were made from the files the workload holds
     *                    ({@link FileFormat#carry})
     * @throws Violations {@code config_file_part_unreadable} when the workload's file cannot be read without guessing
     *                    which lines are Hohenheim's, {@code config_file_part_own_unreadable} when the app's own
     *                    config file cannot, {@code config_file_part_key_taken} when a key Hohenheim writes is the
     *                    owner's entry, {@code config_file_part_not_a_file} when the path holds no regular file,
     *                    {@code config_file_part_not_text} when it is no UTF-8 text, {@code files_unsupported} when
     *                    the runtime cannot read the files it holds
     * @throws IOException when the workload's file cannot be read now
     */
    public static @NonNull List<FileStagingSupport.StagedFile> carried(
            @NonNull Row instance, @NonNull InstanceRuntime runtime, @NonNull String handle,
            @NonNull List<FileStagingSupport.StagedFile> rendered, boolean withdrawing) throws IOException {
        Map<String, OwnedFilePart> parts = of(instance);
        if (parts.isEmpty()) {
            return rendered;
        }
        String name = String.valueOf((Object) instance.get(InstanceModel.NAME));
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
            Held held = held(name, files, handle, file.containerPath());
            if (held == null) {
                staged.add(file);
                continue;
            }
            try {
                staged.add(new FileStagingSupport.StagedFile(file.containerPath(),
                    part.format().carry(file.content(), held.text(), part.owns(), withdrawing), held.mode()));
            } catch (FileFormat.Unreadable unreadable) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS
                    .of(unreadable.own() ? "config_file_part_own_unreadable" : "config_file_part_unreadable")
                    .withArg("name", name).withArg("path", file.containerPath())
                    .withArg("keys", String.join(", ", part.owns()))
                    .withArg("line", unreadable.line()).withArg("column", unreadable.column()));
            } catch (FileFormat.Taken taken) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("config_file_part_key_taken")
                    .withArg("name", name).withArg("path", file.containerPath()).withArg("key", taken.key()));
            }
        }
        return staged;
    }

    /** The file the workload holds at a path: its text and its mode. */
    private record Held(@NonNull String text, @NonNull String mode) {
    }

    /** @return the file the workload holds at the path, null when it holds nothing there */
    private static @Nullable Held held(@NonNull String name, @NonNull InstanceFileSupport files,
                                       @NonNull String handle, @NonNull String path) throws IOException {
        InstanceFileSupport.Entry entry;
        try {
            entry = files.stat(handle, path);
        } catch (FileNotFoundException absent) {
            return null;
        }
        if (entry.kind() != FilesystemNodeKind.FILE) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("config_file_part_not_a_file")
                .withArg("name", name).withArg("path", path));
        }
        byte[] held = files.readFile(handle, path, InstanceFiles.maxFileBytes());
        try {
            // Strict: a byte that is no UTF-8 would come back as another, and every byte but Hohenheim's is the owner's.
            return new Held(StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(held)).toString(),
                entry.mode());
        } catch (CharacterCodingException notText) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("config_file_part_not_text")
                .withArg("name", name).withArg("path", path));
        }
    }
}
