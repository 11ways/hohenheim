package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.VolumeOperations.Declaration;
import be.elevenways.hohenheim.model.InstanceTemplateVolumeModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * What of a volume whose files never change is an exception to it. The folders inside it, each by its path there: one
 * left out comes back from a backup empty, one that changes is backed up as it is each time and nobody is told of a
 * difference in it; a folder in both lists, or below one left out, is left out. And whether its app deletes files of
 * its own, so that one that went is ordinary and only one that changed is not.
 *
 * @param leftOut    the folders no backup holds the content of ({@link InstanceVolumeModel#LEFT_OUT})
 * @param changing   the folders whose files do change ({@link InstanceVolumeModel#CHANGING})
 * @param appDeletes whether the app deletes files of its own ({@link InstanceVolumeModel#APP_DELETES})
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record InsideFolders(@NonNull List<String> leftOut, @NonNull List<String> changing, boolean appDeletes) {

    public static final InsideFolders NONE = new InsideFolders(List.of(), List.of(), false);

    private static final String LEFT_OUT = InstanceVolumeModel.LEFT_OUT.getName();
    private static final String CHANGING = InstanceVolumeModel.CHANGING.getName();
    private static final String APP_DELETES = InstanceVolumeModel.APP_DELETES.getName();

    /** @return those of a volume, none for one whose files may all change */
    public static @NonNull InsideFolders of(@NonNull Row volume) {
        return InstanceVolumes.writeOnce(volume) ? stored(volume) : NONE;
    }

    /** @return those of a template's volume, as its row names them */
    public static @NonNull InsideFolders ofTemplate(@NonNull Row volume) {
        return stored(volume.get(InstanceTemplateVolumeModel.LEFT_OUT),
            volume.get(InstanceTemplateVolumeModel.CHANGING), volume.get(InstanceTemplateVolumeModel.APP_DELETES));
    }

    private static @NonNull InsideFolders stored(@NonNull Row volume) {
        return stored(volume.get(InstanceVolumeModel.LEFT_OUT), volume.get(InstanceVolumeModel.CHANGING),
            volume.get(InstanceVolumeModel.APP_DELETES));
    }

    private static @NonNull InsideFolders stored(@Nullable List<String> leftOut, @Nullable List<String> changing,
                                                 @Nullable Boolean appDeletes) {
        return new InsideFolders(leftOut == null ? List.of() : List.copyOf(leftOut),
            changing == null ? List.of() : List.copyOf(changing), Boolean.TRUE.equals(appDeletes));
    }

    /** {@link #asked(String, String, boolean, List, List, Boolean, InsideFolders)} of a volume's whole declaration. */
    static @NonNull InsideFolders asked(@NonNull Declaration input, @NonNull InsideFolders had) {
        return asked(input.name(), input.container_path(), Boolean.TRUE.equals(input.write_once()), input.left_out(),
            input.changing(), input.app_deletes(), had);
    }

    /**
     * Judges the exceptions a declaration names, before anything is made.
     *
     * @param mount where the volume is mounted: a folder may be named by its whole path in the app
     * @param had   those it names now, which go with the promise that its files never change
     * @throws Violations for a name that is no folder inside it, or an exception of a volume whose files may all change
     */
    static @NonNull InsideFolders asked(@Nullable String name, @Nullable String mount, boolean writeOnce,
                                        @Nullable List<String> leftOut, @Nullable List<String> changing,
                                        @Nullable Boolean appDeletes, @NonNull InsideFolders had) {
        InsideFolders asked = new InsideFolders(plain(LEFT_OUT, name, mount, leftOut),
            plain(CHANGING, name, mount, changing), Boolean.TRUE.equals(appDeletes));
        if (writeOnce || asked.equals(NONE)) return asked;
        if (asked.equals(had)) return NONE;
        if (asked.leftOut.isEmpty() && asked.changing.isEmpty()) {
            throw Violations.ofField(APP_DELETES, true, HohenheimMicrocopy.VIOLATIONS
                .of("volume_app_deletes_write_once").withArg("name", String.valueOf(name)));
        }
        throw Violations.ofField(asked.leftOut.isEmpty() ? CHANGING : LEFT_OUT,
            asked.leftOut.isEmpty() ? asked.changing : asked.leftOut,
            HohenheimMicrocopy.VIOLATIONS.of("volume_inside_write_once").withArg("name", String.valueOf(name)));
    }

    private static @NonNull List<String> plain(@NonNull String field, @Nullable String name, @Nullable String mount,
                                               @Nullable List<String> folders) {
        Set<String> plain = new LinkedHashSet<>();
        for (String folder : folders == null ? List.<String>of() : folders) {
            if (folder == null || folder.isBlank()) continue;
            String below = FolderSplits.below(Objects.requireNonNullElse(mount, ""), folder);
            if (below == null) {
                throw Violations.ofField(field, folders, HohenheimMicrocopy.VIOLATIONS.of("volume_inside_folder")
                    .withArg("folder", folder).withArg("name", String.valueOf(name)));
            }
            plain.add(below);
        }
        return List.copyOf(plain);
    }

    /** Writes them on a volume that names others. */
    void mark(@NonNull Row volume) {
        if (stored(volume).equals(this)) return;
        volume.set(InstanceVolumeModel.LEFT_OUT, this.leftOut);
        volume.set(InstanceVolumeModel.CHANGING, this.changing);
        volume.set(InstanceVolumeModel.APP_DELETES, this.appDeletes);
        Models.get(InstanceVolumeModel.class).save(volume);
    }

    /** Adds them to a declaration that travels, what it has none of left unsaid. */
    public void into(@NonNull Map<String, Object> entry) {
        if (!this.leftOut.isEmpty()) entry.put(LEFT_OUT, this.leftOut);
        if (!this.changing.isEmpty()) entry.put(CHANGING, this.changing);
        if (this.appDeletes) entry.put(APP_DELETES, true);
    }

    /** @return those a declaration that travelled names, judged as one a person gives */
    public static @NonNull InsideFolders from(@NonNull Map<?, ?> entry) {
        String name = String.valueOf(entry.get("name"));
        return new InsideFolders(plain(LEFT_OUT, name, null, texts(entry.get(LEFT_OUT))),
            plain(CHANGING, name, null, texts(entry.get(CHANGING))), Boolean.TRUE.equals(entry.get(APP_DELETES)));
    }

    private static @NonNull List<String> texts(@Nullable Object value) {
        return value instanceof List<?> folders ? folders.stream().map(String::valueOf).toList() : List.of();
    }

    /** @return whether no backup holds this file or folder: it lies below a folder left out, which itself is held */
    boolean leavesOut(@NonNull String path) {
        return below(this.leftOut, path);
    }

    /** @return whether a file may change or go without anybody being told */
    boolean mayDiffer(@NonNull String path) {
        return this.leavesOut(path) || below(this.changing, path);
    }

    private static boolean below(@NonNull List<String> folders, @NonNull String path) {
        for (String folder : folders) {
            if (path.startsWith(folder + "/") && path.length() > folder.length() + 1) return true;
        }
        return false;
    }
}
