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
     * Fills folders the spec binds that were never filled; a folder that holds anything is never written into, and
     * every other folder is never looked at.
     *
     * AIDEV-NOTE: only a folder this call found empty and filled whole is answered: one that held anything (files put
     * in before its first deploy, or a fill that failed and could not be emptied) is no first use, so it is never
     * recorded as filled, and is looked at again on the next deploy.
     *
     * @param containerPaths the container paths of the folders never filled
     * @return the container paths among them this call gave their first use, whole
     * @throws IOException when the image's files could not be laid in; a folder this call began writing into is
     *                     emptied again first, so the next first use finds it empty
     */
    @NonNull Set<String> fillFirstUse(@NonNull InstanceSpec spec, @NonNull Collection<String> containerPaths)
        throws IOException;
}
