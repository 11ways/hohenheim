package be.elevenways.hohenheim.server.runtime;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;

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
     * or one of its named volumes is held, naming it.
     *
     * @return the runtime handle
     * @throws IOException naming the workload or volume that held a name, or why the daemon refused
     */
    @NonNull String createLanding(@NonNull InstanceSpec spec, @NonNull Made made) throws IOException;
}
