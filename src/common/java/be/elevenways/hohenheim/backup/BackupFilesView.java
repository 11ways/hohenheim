package be.elevenways.hohenheim.backup;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * A Borg backup's Files tab (board FO144 4d to 4f): its folders, one directory of its read list, the list's line, or
 * while the list is read how far that is, or why it was not read.
 *
 * @param folders     the folders the backup holds, the one browsed marked
 * @param path        the directory browsed, as the backup names it ({@code /data/world}); empty before a list
 * @param items       the directory's entries, directories first
 * @param footer      what the folder held in this backup and when the list was read; null before a list
 * @param reading     the line while the list is read; null otherwise
 * @param failed      the alert's title when the last read failed; null otherwise
 * @param failedBody  the alert's words before the link to the storage's page
 * @param storageHref the storage's page, empty for a reader who may not open it
 * @param readers     the reads of the repository running now that this reader may stop
 * @param error       a refusal of the directory asked, empty for none
 * @param guest       for an archive holding a guest whole, what of it is browsed, read and put back; null otherwise
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@HawkeyeClass
public record BackupFilesView(@NonNull List<Folder> folders, @NonNull String path, @NonNull List<Item> items,
                              @Nullable Microcopy footer, @Nullable Microcopy reading, @Nullable Microcopy failed,
                              @Nullable Microcopy failedBody, @NonNull String storageHref,
                              @NonNull List<Reader> readers, @NonNull String error, @Nullable Microcopy guest) {

    /**
     * One folder of the backup.
     *
     * @param current whether it is the one browsed
     */
    @HawkeyeClass
    public record Folder(@NonNull String label, @NonNull String href, boolean current) {
    }

    /**
     * One entry of the directory browsed.
     *
     * @param openHref      a directory's own listing, empty for anything else
     * @param downloadHref  its download, empty for what downloads nothing (a link)
     * @param downloadLabel Download, or Download as an archive for a directory
     * @param here          Restore this here, null when this reader is not offered it
     * @param copy          Restore as a copy, null when this reader is not offered it
     * @param refused       why nothing of it is read or downloaded (a machine's disk or keys), null when it is
     */
    @HawkeyeClass
    public record Item(@NonNull String name, boolean directory, @NonNull String size, @NonNull Microcopy modified,
                       @NonNull String openHref, @NonNull String downloadHref, @NonNull Microcopy downloadLabel,
                       @Nullable InvokeActionState here, @Nullable InvokeActionState copy,
                       @Nullable Microcopy refused) {
    }

    /**
     * A read of the repository that runs now.
     *
     * @param id    what its stop names
     * @param words what it reads, since when, and whether a backup waits for it
     */
    @HawkeyeClass
    public record Reader(@NonNull String id, @NonNull Microcopy words) {
    }
}
