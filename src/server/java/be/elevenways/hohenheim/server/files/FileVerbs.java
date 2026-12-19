package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.protoblast.common.async.ProgressSink;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.Map;

/**
 * THE file-manager verbs that change a tree's files (an app's volumes, a site's stored files): each one performs
 * through {@link InstanceFiles} and records its {@code FILES_*} activity verb on the record the files belong to, so the
 * Files tab, the automation API, the tools and SFTP cannot drift on what an action means or which verb it records.
 *
 * AIDEV-NOTE: a verb records only after the service performed it; a refusal records nothing. Reads are never
 * recorded, in any lane. Who acted, from where and over which transport is the activity row's accountability (the
 * request's, or the SFTP session's with origin {@code sftp}), never an argument here. An SFTP mode or time change is
 * no verb of its own: the file manager records content and tree changes only, as the browser always did.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public final class FileVerbs {

    private final @NonNull InstanceFiles files;

    public FileVerbs() {
        this(new InstanceFiles());
    }

    public FileVerbs(@NonNull InstanceFiles files) {
        this.files = files;
    }

    /** The Files tab's inline editor saved a file. */
    public void save(@NonNull FileRoot root, @NonNull String path, byte @NonNull [] content) {
        this.files.write(root, path, content);
        record(root, HohenheimActivityAction.FILES_SAVE, path);
    }

    /** A file arrived through the Files tab's upload form. */
    public void upload(@NonNull FileRoot root, @NonNull String path, byte @NonNull [] content) {
        this.files.write(root, path, content);
        record(root, HohenheimActivityAction.FILES_UPLOAD, path);
    }

    /**
     * A file arrived through a spooling transport (SFTP), streamed from {@code source}.
     *
     * @param replace false when only a new file may be created
     */
    public void uploadFrom(@NonNull FileRoot root, @NonNull String path, @NonNull Path source, boolean replace) {
        this.files.writeFrom(root, path, source, replace);
        record(root, HohenheimActivityAction.FILES_UPLOAD, path);
    }

    /**
     * A file uploaded beforehand was written by a tool, streamed from {@code body} ({@link InstanceFiles#writeStreamed}).
     *
     * @return whether anything was written
     */
    public boolean uploadStreamed(@NonNull FileRoot root, @NonNull String path, @NonNull InputStream body, long size,
                                  @Nullable String mode) {
        if (!this.files.writeStreamed(root, path, body, size, mode)) {
            return false;
        }
        record(root, HohenheimActivityAction.FILES_UPLOAD, path);
        return true;
    }

    /** A file was put into one declared volume over the API, before or after the first deploy. */
    public void putInto(int instanceId, @NonNull String volumeRoot, @NonNull String relativePath,
                        @NonNull Path source, long maxBytes) {
        this.files.putFrom(instanceId, volumeRoot, relativePath, source, maxBytes);
        record(FileRoot.app(instanceId), HohenheimActivityAction.FILES_UPLOAD, volumeRoot + "/" + relativePath);
    }

    /**
     * The automation API's or a tool's write replaced a file; one that already held exactly the content is no write,
     * and no history line.
     *
     * @return whether anything was written ({@link InstanceFiles#write})
     */
    public boolean write(@NonNull FileRoot root, @NonNull String path, byte @NonNull [] content) {
        return this.write(root, path, content, null);
    }

    /**
     * {@link #write(FileRoot, String, byte[])} landing with the permission bits {@code mode}.
     *
     * @param mode octal permission bits ({@link InstanceFiles#write(FileRoot, String, byte[], String)}); null leaves a
     *             replaced file its own
     */
    public boolean write(@NonNull FileRoot root, @NonNull String path, byte @NonNull [] content,
                         @Nullable String mode) {
        if (!this.files.write(root, path, content, mode)) {
            return false;
        }
        record(root, HohenheimActivityAction.FILES_WRITE, path);
        return true;
    }

    public void makeDirectory(@NonNull FileRoot root, @NonNull String path) {
        this.files.makeDirectory(root, path);
        record(root, HohenheimActivityAction.FILES_MKDIR, path);
    }

    /** Records the path the entry was renamed FROM, as every lane always did. */
    public void rename(@NonNull FileRoot root, @NonNull String from, @NonNull String to) {
        this.files.rename(root, from, to);
        record(root, HohenheimActivityAction.FILES_RENAME, from);
    }

    /** Deletes the entry, then measures the tree's folders again: what it held is no longer their use. */
    public void delete(@NonNull FileRoot root, @NonNull String path) {
        this.files.delete(root, path);
        record(root, HohenheimActivityAction.FILES_DELETE, path);
        root.measureAgain();
    }

    /** Unpacks the archive at {@code archive} into the folder at {@code folder}; records the archive's path. */
    public InstanceFiles.@NonNull Archived extract(@NonNull FileRoot root, @NonNull String archive,
                                                   @NonNull String folder, @NonNull ProgressSink progress) {
        InstanceFiles.Archived unpacked = this.files.extract(root, archive, folder, progress);
        record(root, HohenheimActivityAction.FILES_EXTRACT, archive);
        root.measureAgain();
        return unpacked;
    }

    /** Packs the folder at {@code folder} into a new archive at {@code archive}; records the archive's path. */
    public InstanceFiles.@NonNull Archived pack(@NonNull FileRoot root, @NonNull String folder,
                                                @NonNull String archive, @NonNull ProgressSink progress) {
        InstanceFiles.Archived packed = this.files.pack(root, folder, archive, progress);
        record(root, HohenheimActivityAction.FILES_ARCHIVE, archive);
        root.measureAgain();
        return packed;
    }

    private static void record(@NonNull FileRoot root, @NonNull HohenheimActivityAction verb, @NonNull String path) {
        History.event(root.model(), root.recordId(), Change.fact(verb, Map.of(HohenheimActivityAction.PATH_KEY, path)));
    }
}
