package be.elevenways.hohenheim.server.runtime;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.util.Collection;

/**
 * A driver that fills a Hohenheim folder on its first use the way its daemon fills a new named volume: with what the
 * workload's image ships at the folder's path.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface FolderFirstUseSupport {

    /**
     * Fills folders the spec binds that were never filled; a folder that holds anything is never written into, and
     * every other folder is never looked at.
     *
     * @param containerPaths the container paths of the folders never filled
     * @throws IOException when the image's files could not be laid in; a folder this call began writing into is
     *                     emptied again first, so the next first use finds it empty
     */
    void fillFirstUse(@NonNull InstanceSpec spec, @NonNull Collection<String> containerPaths) throws IOException;
}
