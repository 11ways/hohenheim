package be.elevenways.hohenheim.server.runtime;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.util.Set;

/**
 * The volume lane's landing of a NEW app: its workload and named volumes created only under names nothing holds,
 * each noted before it is made ({@link LandingSupport}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface LandingCreateSupport extends LandingSupport {

    /**
     * {@link InstanceRuntime#create} of a workload that must be new: refused before anything is made when its handle
     * or one of its named volumes is held, naming it; the named volumes in {@code landed}, made EMPTY before by
     * {@link #landVolumes} for this same landing, are neither looked for again nor noted twice.
     *
     * @return the runtime handle
     * @throws IOException naming the workload or volume that held a name, or why the daemon refused
     */
    @NonNull String createLanding(@NonNull InstanceSpec spec, @NonNull Made made, @NonNull Set<String> landed)
        throws IOException;

    /**
     * Makes every named volume a NEW workload of {@code spec} mounts EMPTY before it is created, each noted before it
     * is made, so a restore fills them before the workload first mounts them; refused before anything is made when one
     * is held, naming it.
     *
     * @return the volumes made, by their daemon names
     * @throws IOException naming the volume that held a name, or why the daemon refused
     */
    @NonNull Set<String> landVolumes(@NonNull InstanceSpec spec, @NonNull Made made) throws IOException;
}
