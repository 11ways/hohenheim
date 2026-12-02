package be.elevenways.hohenheim.server.runtime;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.util.Collection;
import java.util.Set;

/**
 * A driver that fills a Hohenheim folder on its first use the way its daemon fills a new named volume: with what the
 * workload's image ships at the folder's path.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface FolderFirstUseSupport {

    /**
     * Gives folders the spec binds that were never filled their first use; every other folder is never looked at.
     *
     * AIDEV-NOTE: the first use is decided on recorded facts first: a folder's look decides only for one with no fill
     * begun. A folder found holding anything with no fill begun holds its owner's files (put in before its first
     * deploy): it is answered as filled and nothing is ever laid in, so emptied later on purpose it stays empty. A
     * fill is told to {@code record} before its first byte, so a fill cut off anywhere is known as unfinished: the
     * next first use empties that folder and fills it again.
     *
     * @param containerPaths the container paths of the folders never filled
     * @param unfinished     the paths among them whose fill began and never completed
     * @param record         told of each fill before its first byte, and of a begun folder emptied after it failed
     * @return the container paths among them now filled: each one filled whole, and each one found holding its
     *         owner's files
     * @throws IOException when the image's files could not be laid in; a folder this call began writing into is
     *                     emptied again where the daemon still can
     */
    @NonNull Set<String> fillFirstUse(@NonNull InstanceSpec spec, @NonNull Collection<String> containerPaths,
                                      @NonNull Collection<String> unfinished, @NonNull FillRecord record)
        throws IOException;

    /** The durable record of a folder's fill in progress, kept by the caller. */
    interface FillRecord {

        /** Records that the fill of the folder at the container path begins; called before its first byte. */
        void began(@NonNull String containerPath);

        /** Records that the folder at the container path, whose fill failed, was emptied again. */
        void emptied(@NonNull String containerPath);
    }
}
