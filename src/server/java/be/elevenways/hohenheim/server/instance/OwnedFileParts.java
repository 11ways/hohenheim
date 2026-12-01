package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateFileModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.files.FileRoot;
import be.elevenways.hohenheim.server.files.InstanceFiles;
import be.elevenways.hohenheim.server.game.GameDomains;
import be.elevenways.hohenheim.server.game.GamePackage;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.FileStagingSupport;
import be.elevenways.hohenheim.server.runtime.InstanceFileSupport;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.common.setting.SettingsForms;
import be.elevenways.zenit.server.io.FilesystemNodeKind;
import be.elevenways.zenit.server.operation.OperationTold;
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
import java.util.Arrays;
import java.util.Set;
import java.util.function.Supplier;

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
 * AIDEV-NOTE: ONE content (brief F13, 2026-11-30): once the app's volume holds such a file, that file is the content
 * and the row is Hohenheim's copy, the source of its keys and the starting document of a volume that lost the file.
 * Every write of the owner's lands in the volume with Hohenheim's keys carried in ({@link #ownersWrite}): a file
 * manager write (file_write, the Files tab, SFTP) that changes a key of Hohenheim's is refused naming it. A set of
 * the row (config_file_set, the Provisioning tab) is judged by the same rule ({@link #ownersContent}), then IS the
 * change of Hohenheim's copy, a proxy's entries spliced into it again (GameDomains), and writes the volume at once
 * from it ({@link #install}), unless the volume's file already reads so. Found on the fresh-install
 * rehearsal: config_file_set answered "changed: content" for a velocity.toml whose row no staging ever wrote beyond
 * Hohenheim's keys, and every other lane refused the file as managed.
 *
 * AIDEV-NOTE: a set is judged against the FILE IN THE VOLUME, never against the stored row (brief F21, 2026-12-01):
 * a set of the content the row already holds wrote nothing although the owner's file_write or SFTP put had changed
 * the file since, and answered as if written. The row is never made to mirror the owner's writes, as his file holds
 * the substituted secrets. Only a keyed set that did not give the content ({@link #setting}) re-sends the stored one,
 * and writes no file.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class OwnedFileParts {

    /** Set while a write of config-file rows is Hohenheim's own, which writes no app's file in its volume. */
    private static final ThreadLocal<Boolean> HOHENHEIMS = ThreadLocal.withInitial(() -> false);

    /** Set while a set of a config-file row re-sends its stored content, which its caller did not give. */
    private static final ThreadLocal<Boolean> CONTENT_RESENT = ThreadLocal.withInitial(() -> false);

    /** Context key a row the owner set hands to the write of the file in the app's volume. */
    private static final String OWNERS_SET = "hohenheim.owned-file-parts.owners-set";

    /** Context key saying whether the owner's set changed Hohenheim's copy, its keys carried in. */
    private static final String COPY_CHANGED = "hohenheim.owned-file-parts.copy-changed";

    /** Set when a set of a config-file row ({@link #setting}) changed neither the row nor the file in the volume. */
    private static final ThreadLocal<Boolean> HELD = ThreadLocal.withInitial(() -> false);

    private static volatile boolean installed;

    private OwnedFileParts() {
    }

    /**
     * Installs the owner's set of a config-file row for a file with an owned part: the row is Hohenheim's copy, and the
     * file in the app's volume is written from it at once, Hohenheim's keys carried, so the set does what it says;
     * a volume whose file already reads so is left as it is, which the set tells; an app with no container yet takes
     * it whole at its next start, which the set tells; a daemon that does not answer refuses it, nothing stored.
     * Idempotent.
     */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        InstanceFileModel.SCHEMA.addBeforeWriteHook(context -> {
            Row row = context.getRow();
            if (row == null || HOHENHEIMS.get() || !row.isWritten(InstanceFileModel.CONTENT)) {
                return;
            }
            // A keyed set posts the whole form, the stored content among it: one that did not give it sets none.
            Row stored = StoredRows.of(Models.get(InstanceFileModel.class), row);
            if (stored == null || row.changes(InstanceFileModel.CONTENT, stored) || !CONTENT_RESENT.get()) {
                context.setAttribute(OWNERS_SET, Boolean.TRUE);
                if (stored != null) {
                    judgeOwnersSet(row, stored);
                }
                context.setAttribute(COPY_CHANGED, stored == null || row.changes(InstanceFileModel.CONTENT, stored));
            }
        });
        InstanceFileModel.SCHEMA.addAfterSaveHook(OwnedFileParts::writeOwnersSet);
    }

    /** Runs a write of config-file rows that is Hohenheim's own: its staging writes the app's file, never the write. */
    public static void byHohenheim(@NonNull Runnable write) {
        boolean before = HOHENHEIMS.get();
        HOHENHEIMS.set(true);
        try {
            write.run();
        } finally {
            HOHENHEIMS.set(before);
        }
    }

    /**
     * Runs a keyed set of a config-file row whose caller gave its content or did not: a content given is written into
     * the app's volume even when it equals the stored copy, which the set's form re-sends with every change.
     *
     * @param given whether the call gave the content
     * @return whether the set left the row and the file in the app's volume as they were, so its answer says no change
     */
    public static boolean setting(boolean given, @NonNull Runnable write) {
        boolean before = CONTENT_RESENT.get();
        boolean heldBefore = HELD.get();
        CONTENT_RESENT.set(!given);
        HELD.set(false);
        try {
            write.run();
            return HELD.get();
        } finally {
            CONTENT_RESENT.set(before);
            HELD.set(heldBefore);
        }
    }

    /**
     * The file in the app's volume written from a row its owner set, through the file manager's write as Hohenheim's
     * own write of that authorised set ({@link InstanceFiles#writeConfigSet}: the set asks the config right, never the
     * file write right), which lands it as every lane does ({@link #landing}); see {@link #install}. The row's content
     * already carries Hohenheim's keys ({@link #judgeOwnersSet}, a proxy's splice), so it is what
     * {@link #ownersWrite} lands.
     */
    private static void writeOwnersSet(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null || !Boolean.TRUE.equals(context.getAttribute(OWNERS_SET))
                || !(row.get(InstanceFileModel.INSTANCE_ID) instanceof Integer appId)
                || !(row.get(InstanceFileModel.CONTAINER_PATH) instanceof String path)) {
            return;
        }
        Row app = Models.get(InstanceModel.class).findById(appId);
        if (app == null || partAt(app, path) == null) {
            return;
        }
        String name = String.valueOf((Object) app.get(InstanceModel.NAME));
        ContainerState state;
        try {
            state = new InstanceService().resolve(appId).liveStatus().state();
        } catch (RuntimeException unresolved) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("config_file_part_unreachable")
                .withArg("name", name).withArg("path", path));
        }
        if (state == ContainerState.UNREACHABLE) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("config_file_part_unreachable")
                .withArg("name", name).withArg("path", path));
        }
        if (state == ContainerState.ABSENT) {
            OperationTold.tell(HohenheimMicrocopy.HOHENHEIM.of("told_config_file_at_start").withArg("name", name)
                .withArg("path", path));
            return;
        }
        String content = row.get(InstanceFileModel.CONTENT);
        byte[] given = InstanceVariables.substitute(content == null ? "" : content,
            new InstanceVariables().valuesFor(appId)).getBytes(StandardCharsets.UTF_8);
        boolean wrote = new InstanceFiles().writeConfigSet(appId, path, given);
        if (!wrote && !Boolean.TRUE.equals(context.getAttribute(COPY_CHANGED))) {
            HELD.set(true);
        }
    }

    /**
     * THE landing of an owner's write of a file whose part Hohenheim owns, on every lane that writes it (the file
     * manager, SFTP, a set of its config-file row, which writes through the file manager): Hohenheim's keys carried in
     * ({@link #ownersWrite}), and a result equal to the file the volume holds is no write at all: nothing is written,
     * the running proxy is not asked to read it again, and the caller is told it was already the same (R6: an owner's
     * file_write that came out byte-identical rewrote the file and reloaded the proxy).
     *
     * @param present the volume's file now, null when it holds none; asked only once the content is judged
     * @return the bytes to write, null when the volume's file already holds exactly them
     */
    public static byte @Nullable [] landing(@NonNull Row app, @NonNull String path, byte @NonNull [] content,
                                            @NonNull Supplier<byte @Nullable []> present) {
        byte[] written = ownersWrite(app, path, content);
        byte[] now = present.get();
        if (now != null && Arrays.equals(now, written)) {
            OperationTold.tell(SettingsForms.COPY.of("written_held").withArg("names", path));
            return null;
        }
        return written;
    }

    /**
     * What follows an owner's write of a file whose part Hohenheim owns once it landed in the app's volume, on every
     * lane that writes it (the file manager, SFTP, a set of its config-file row, which writes through the file
     * manager): a proxy's file is read again by the running proxy, or the caller is told when it is read
     * ({@link GameDomains#ownersFileWritten}); any other file's write is told once, in its own words.
     */
    public static void ownersWritten(@NonNull Row app, @NonNull String path) {
        if (app.get(InstanceModel.ID) instanceof Integer appId && !GameDomains.ownersFileWritten(appId, path)) {
            OperationTold.tell(HohenheimMicrocopy.HOHENHEIM.of("told_config_file_written")
                .withArg("name", String.valueOf((Object) app.get(InstanceModel.NAME))).withArg("path", path));
        }
    }

    /**
     * @return the owned part of the app's file at the path while it is in force (its row there and its {@code when}
     *         held), null for a path no part in force names
     */
    public static @Nullable OwnedFilePart partAt(@NonNull Row app, @NonNull String path) {
        OwnedFilePart part = of(app).get(path.replaceAll("/+", "/"));
        if (part == null || fileAt(app, path) == null) {
            return null;
        }
        return part.when().holdsFor(new InstanceVariables().startEnvironment(app)) ? part : null;
    }

    /**
     * The owner's new content of a file whose part Hohenheim owns, as it is written into the app's volume: Hohenheim's
     * keys carried in from its rendered row, the owner's every other byte kept, as a deploy's staging would carry them;
     * a key the content lacks is written and told.
     *
     * @return the bytes to write: the content itself for a path no part in force names
     * @throws Violations the format's {@link FileFormat#ownedKeyRefusal} naming a key of Hohenheim's the content holds
     *                    otherwise, {@code config_file_part_not_text}, {@code config_file_part_unreadable},
     *                    {@code config_file_part_own_unreadable} or {@code config_file_part_key_taken}
     */
    public static byte @NonNull [] ownersWrite(@NonNull Row app, @NonNull String path, byte @NonNull [] content) {
        OwnedFilePart part = partAt(app, path);
        Row file = part == null ? null : fileAt(app, path);
        if (part == null || file == null) {
            return content;
        }
        String name = String.valueOf((Object) app.get(InstanceModel.NAME));
        String own = file.get(InstanceFileModel.CONTENT);
        String from = InstanceVariables.substitute(own == null ? "" : own,
            new InstanceVariables().valuesFor(app.get(InstanceModel.ID)));
        return ownersContent(app, path, part, from, text(name, path, content)).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * An owner's set of the config-file row of a file with an owned part (config_file_set, the Provisioning tab) is
     * judged as his write of the file is ({@link #ownersContent}): a change of a key of Hohenheim's is refused naming
     * it, a key the content lacks is carried in from the stored row, told. Runs before a proxy's splice
     * (HohenheimWriteHooks), so the splice never quietly writes a changed entry of Hohenheim's back.
     *
     * AIDEV-NOTE: a stored row Hohenheim cannot read holds no key it could carry, and its refusal
     * (config_file_part_own_unreadable) names this very set as the repair: the set then replaces it, read alone as the
     * new copy. Judging it against the unreadable row refused every repair (GameDomainIntegrityTest).
     */
    private static void judgeOwnersSet(@NonNull Row row, @NonNull Row stored) {
        Object appId = row.afterWrite(InstanceFileModel.INSTANCE_ID, stored);
        Object at = row.afterWrite(InstanceFileModel.CONTAINER_PATH, stored);
        Row app = appId instanceof Integer id ? Models.get(InstanceModel.class).findById(id) : null;
        if (app == null || !(at instanceof String path)
                || !path.equals(stored.get(InstanceFileModel.CONTAINER_PATH))) {
            return;
        }
        OwnedFilePart part = partAt(app, path);
        if (part == null) {
            return;
        }
        String own = stored.get(InstanceFileModel.CONTENT);
        String set = row.get(InstanceFileModel.CONTENT);
        if (unreadableAlone(part, own == null ? "" : own) != null) {
            FileFormat.Unreadable replacement = unreadableAlone(part, set == null ? "" : set);
            if (replacement != null) {
                throw refusal(replacement, app, path, part);
            }
            return;
        }
        String carried = ownersContent(app, path, part, own == null ? "" : own, set == null ? "" : set);
        row.setIfChanged(InstanceFileModel.CONTENT, carried);
    }

    /** @return why the format cannot read the document alone as Hohenheim's copy, null when it can */
    private static FileFormat.@Nullable Unreadable unreadableAlone(@NonNull OwnedFilePart part,
                                                                   @NonNull String document) {
        try {
            part.format().carry(document, document, part.owns(), false);
            return null;
        } catch (FileFormat.Unreadable unreadable) {
            return unreadable;
        } catch (FileFormat.Taken read) {
            return null;
        }
    }

    /**
     * THE judgement of an owner's new content of a file whose part Hohenheim owns, on every lane that writes it (the
     * file manager, SFTP, a set of its config-file row): Hohenheim's keys carried in from its copy, every other byte
     * the owner's; a key the content lacks is written and told.
     *
     * @param from    Hohenheim's copy of the file
     * @param written the owner's new content
     * @return the content to write
     * @throws Violations the format's {@link FileFormat#ownedKeyRefusal} naming a key of Hohenheim's the content holds
     *                    otherwise, {@code config_file_part_unreadable}, {@code config_file_part_own_unreadable} or
     *                    the format's {@link FileFormat#takenRefusal}
     */
    private static @NonNull String ownersContent(@NonNull Row app, @NonNull String path,
                                                 @NonNull OwnedFilePart part, @NonNull String from,
                                                 @NonNull String written) {
        String name = String.valueOf((Object) app.get(InstanceModel.NAME));
        String carried;
        List<String> changed;
        try {
            carried = part.format().carry(from, written, part.owns(), false);
            changed = part.format().overridden(from, written, part.owns());
        } catch (FileFormat.Unreadable | FileFormat.Taken refused) {
            throw refusal(refused, app, path, part);
        }
        if (!changed.isEmpty()) {
            throw Violations.ofForm(part.format().ownedKeyRefusal().withArg("name", name).withArg("path", path)
                .withArg("key", changed.get(0)));
        }
        if (!carried.equals(written)) {
            OperationTold.tell(HohenheimMicrocopy.HOHENHEIM.of("told_owned_keys_carried").withArg("name", name)
                .withArg("path", path).withArg("keys", String.join(", ", part.owns())));
        }
        return carried;
    }

    /** @return the app's config-file row at the path, null for none */
    private static @Nullable Row fileAt(@NonNull Row app, @NonNull String path) {
        return Models.get(InstanceFileModel.class).findAt(app.get(InstanceModel.ID), path);
    }

    /** @throws Violations {@code config_file_part_not_text} for bytes that are no UTF-8 text */
    private static @NonNull String text(@NonNull String name, @NonNull String path, byte @NonNull [] bytes) {
        try {
            // Strict: a byte that is no UTF-8 would come back as another, and every byte but Hohenheim's is the owner's.
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException notText) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("config_file_part_not_text")
                .withArg("name", name).withArg("path", path));
        }
    }

    /** @return the refusal of a carry that could not read a document, or met the owner's entry under a key */
    private static @NonNull Violations refusal(@NonNull IllegalArgumentException refused, @NonNull Row app,
                                               @NonNull String path, @NonNull OwnedFilePart part) {
        String name = String.valueOf((Object) app.get(InstanceModel.NAME));
        if (refused instanceof FileFormat.Taken taken) {
            return Violations.ofForm(part.format().takenRefusal(app.get(InstanceModel.ID), taken.key())
                .withArg("name", name).withArg("path", path));
        }
        FileFormat.Unreadable unreadable = (FileFormat.Unreadable) refused;
        return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of(unreadable.own() ? "config_file_part_own_unreadable"
                : "config_file_part_unreadable").withArg("keys", String.join(", ", part.owns()))
            .withArg("line", unreadable.line()).withArg("column", unreadable.column())
            .withArg("name", name).withArg("path", path));
    }

    /** @return where the app mounts the named volume in its container, null when it declares no such volume */
    public static @Nullable String volumeRoot(@NonNull Row instance, @NonNull String volume) {
        return volumeRoot(mountsOf(instance), volume);
    }

    /** @return the volumes the app declares, each name to the container path it mounts at; none for an unsaved app */
    public static @NonNull Map<String, String> mountsOf(@NonNull Row instance) {
        return instance.get(InstanceModel.ID) instanceof Integer id ? InstanceVolumes.declaredPaths(id) : Map.of();
    }

    /**
     * @param mounts an app's or a template's volumes, each name to its container path ({@link #mountsOf},
     *               {@link InstanceTemplates#declaredPaths})
     * @return where those mounts put the named volume, null when they declare no such volume
     */
    public static @Nullable String volumeRoot(@NonNull Map<String, String> mounts, @NonNull String volume) {
        String mounted = mounts.get(volume);
        return mounted != null && !mounted.isBlank() ? mounted.strip() : null;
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
                    byHohenheim(() -> files.save(row));
                }
            }
        }
    }

    /**
     * @return per container path, the part of that file the app's package declares Hohenheim's, bound to the app
     *         ({@link OwnedFilePart#forApp}); a part in a volume the app does not declare is none
     */
    public static @NonNull Map<String, OwnedFilePart> of(@NonNull Row instance) {
        GamePackage declared = GamePackages.of(instance);
        Map<String, OwnedFilePart> parts = new LinkedHashMap<>();
        if (declared == null) {
            return parts;
        }
        Integer appId = instance.get(InstanceModel.ID);
        Map<String, String> mounts = mountsOf(instance);
        for (OwnedFilePart part : declared.ownedParts()) {
            String root = volumeRoot(mounts, part.volume());
            if (root != null) {
                parts.put(part.pathUnder(root), appId == null ? part : part.forApp(appId));
            }
        }
        return parts;
    }

    /**
     * The app's config-file rows in force: those whose part's {@code when} its environment holds, and every row no part
     * names. Nothing is written: what the file manager guards as managed.
     *
     * @return those rows, in their order
     */
    public static @NonNull List<Row> inForce(@NonNull Row instance, @NonNull List<Row> files) {
        Map<String, OwnedFilePart> parts = of(instance);
        if (parts.isEmpty()) {
            return files;
        }
        Map<String, String> environment = new InstanceVariables().startEnvironment(instance);
        List<Row> kept = new ArrayList<>(files.size());
        for (Row file : files) {
            if (inForce(parts, environment, file)) {
                kept.add(file);
            }
        }
        return kept;
    }

    /** @return whether no part names the row's path, or the part that does is in force for the environment */
    private static boolean inForce(@NonNull Map<String, OwnedFilePart> parts, @NonNull Map<String, String> environment,
                                   @NonNull Row file) {
        String path = file.get(InstanceFileModel.CONTAINER_PATH);
        OwnedFilePart part = path == null ? null : parts.get(path.replaceAll("/+", "/"));
        return part == null || part.when().holdsFor(environment);
    }

    /**
     * The app's config-file rows whose part's {@code when} its environment holds, every other one removed: a file only
     * some server types read is no record of an app of another type, so nothing stages it and nothing guards it as
     * managed (found 2026-11-30: a CUSTOM server kept the Paper-only paper-global.yml record, which file_delete then
     * refused as managed). The rows are derived from the template each time: a part whose {@code when} holds again is
     * made again from its template's file, under the app's own mount, so a removed row is no tombstone (coordinator's
     * ruling 2026-11-30). A proxy's starter secret file ({@link GameDomains#starterSecret}) follows the same rule with
     * the proxy's own config as its {@code when}: its row applies only while that config names the file.
     *
     * @return the rows that stay, in their order, then the ones made again
     */
    public static @NonNull List<Row> applicable(@NonNull Row instance, @NonNull List<Row> files) {
        Map<String, OwnedFilePart> parts = of(instance);
        GameDomains.StarterSecret secret = GameDomains.starterSecret(instance);
        if (parts.isEmpty() && secret == null) {
            return files;
        }
        Map<String, String> environment = new InstanceVariables().startEnvironment(instance);
        List<Row> kept = new ArrayList<>(files.size());
        Set<String> held = new HashSet<>();
        for (Row file : files) {
            String path = file.get(InstanceFileModel.CONTAINER_PATH);
            String at = path == null ? null : path.replaceAll("/+", "/");
            if (!inForce(parts, environment, file)) {
                Models.get(InstanceFileModel.class).delete(file);
            } else if (secret != null && !secret.named() && secret.path().equals(at)) {
                withdrawStarterSecret(instance, file);
            } else {
                kept.add(file);
                if (at != null) held.add(at);
            }
        }
        Map<String, Row> missing = new LinkedHashMap<>();
        Row template = instance.get(InstanceModel.TEMPLATE_ID) instanceof Integer templateId
            ? Models.get(InstanceTemplateModel.class).findById(templateId) : null;
        if (template != null) {
            Map<String, String> mounts = InstanceTemplates.declaredPaths(template.get(InstanceTemplateModel.ID));
            Map<String, Row> shipped = templateFiles(template);
            parts.forEach((path, part) -> {
                // Only a part whose rule can fail is ever removed by it; one that always holds stays as its owner has
                // it.
                String root = volumeRoot(mounts, part.volume());
                Row source = root == null ? null : shipped.get(part.pathUnder(root));
                if (source != null && !part.when().values().isEmpty() && part.when().holdsFor(environment)
                        && !held.contains(path)) {
                    missing.put(path, source);
                }
            });
        }
        if (secret != null && secret.named() && !held.contains(secret.path())) {
            missing.put(secret.path(), secret.templateFile());
        }
        if (!missing.isEmpty()) {
            kept.addAll(madeAgain(instance, missing));
        }
        return kept;
    }

    /** @return the template's config-file rows by their container path, its slashes folded */
    public static @NonNull Map<String, Row> templateFiles(@NonNull Row template) {
        Map<String, Row> shipped = new HashMap<>();
        for (Row file : Models.get(InstanceTemplateFileModel.class).findByTemplateId(template.get(
                InstanceTemplateModel.ID))) {
            String path = file.get(InstanceTemplateFileModel.CONTAINER_PATH);
            if (path != null) shipped.put(path.replaceAll("/+", "/"), file);
        }
        return shipped;
    }

    /**
     * @param missing per app path, the template's config-file row the app lacks there
     * @return the rows made from those template files, as the create copied them
     */
    private static @NonNull List<Row> madeAgain(@NonNull Row instance, @NonNull Map<String, Row> missing) {
        Model files = Models.get(InstanceFileModel.class);
        List<Row> made = new ArrayList<>();
        missing.forEach((path, source) -> {
            Row file = files.createEmptyRow();
            file.set(InstanceFileModel.INSTANCE_ID, instance.get(InstanceModel.ID));
            file.set(InstanceFileModel.CONTAINER_PATH, path);
            file.set(InstanceFileModel.CONTENT, source.get(InstanceTemplateFileModel.CONTENT));
            file.set(InstanceFileModel.MODE, source.get(InstanceTemplateFileModel.MODE));
            byHohenheim(() -> files.save(file));
            made.add(file);
        });
        return made;
    }

    /**
     * Removes the row of a proxy's starter secret file its own config no longer names, and the file in its volume when
     * that holds exactly what Hohenheim wrote from the row (any other content is the owner's and stays); told.
     */
    private static void withdrawStarterSecret(@NonNull Row instance, @NonNull Row file) {
        Models.get(InstanceFileModel.class).delete(file);
        int appId = instance.get(InstanceModel.ID);
        String path = file.get(InstanceFileModel.CONTAINER_PATH);
        String content = file.get(InstanceFileModel.CONTENT);
        String written = InstanceVariables.substitute(content == null ? "" : content,
            new InstanceVariables().valuesFor(appId));
        boolean removed = false;
        try {
            InstanceFiles volume = new InstanceFiles();
            FileRoot root = FileRoot.app(appId);
            InstanceFiles.Entry found = volume.stat(root, path);
            if (found != null && FilesystemNodeKind.FILE.name().equals(found.kind())
                    && written.equals(volume.readText(root, path))) {
                volume.delete(root, path);
                removed = true;
            }
        } catch (RuntimeException unreachable) {
            Blast.log("FILES: the starter secret file", path, "of app", appId, "could not be checked:",
                unreachable.getMessage());
        }
        OperationTold.tell(HohenheimMicrocopy.HOHENHEIM.of(removed ? "told_starter_secret_removed"
            : "told_starter_secret_unstaged").withArg("name", String.valueOf((Object) instance.get(InstanceModel.NAME)))
            .withArg("path", path));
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
            } catch (FileFormat.Unreadable | FileFormat.Taken refused) {
                throw refusal(refused, instance, file.containerPath(), part);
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
        return new Held(text(name, path, files.readFile(handle, path, InstanceFiles.maxFileBytes())), entry.mode());
    }
}
