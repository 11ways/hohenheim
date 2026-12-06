package be.elevenways.hohenheim.server.runtime;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.util.Map;

/**
 * The driver seam that tells a RUNNING workload's own program to read its files again, by the hang-up signal.
 *
 * AIDEV-NOTE: only a driver whose first process IS the app implements it (Docker): a system container's or machine's
 * first process is its init, which a hang-up does not pass on to the app, so a driver without it is refused in words
 * where a signal is asked for (CertificateHandOvers).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface SignalSupport {

    /**
     * Sends SIGHUP to the workload's first process.
     *
     * @throws IOException when the workload is not ours, not running, or the daemon refuses
     */
    void hangUp(@NonNull String handle, @NonNull Map<String, String> ownerLabels) throws IOException;
}
