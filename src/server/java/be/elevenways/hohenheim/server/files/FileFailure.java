package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusSftp;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Locale;

/**
 * THE causes a failed file operation or volume capture is told by, so its run says why in words an assistant can act
 * on (the {@code DeployFailure} shape for the files and backups lanes): the one place
 * a driver's or a disk's failure becomes the reason a file run, an unpack, a write or a backup ended with.
 *
 * AIDEV-NOTE: a cause is recognised by the kernel's own words for it ({@code ENOSPC}, as Java and the Docker daemon
 * both pass them on), never quoted: the driver's text names containers and shells, so it goes to the log and the
 * answer gets this member's words. A failure none of them names is {@link #UNNAMED}, which says so instead of pointing
 * at a log a tool's caller cannot read.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum FileFailure {

    /** The app's own volume (or the disk under it) is full: the daemon answered the write with ENOSPC. */
    VOLUME_FULL("files_failed_volume_full"),

    /** A disk of the controller's own is full: its temporary folder, where a zip or a pack is spooled. */
    CONTROLLER_FULL("files_failed_controller_full"),

    /** The daemon stopped answering for longer than a transfer may stall. */
    STALLED("files_failed_stalled"),

    /** The folder reached its size limit: the write was answered with EDQUOT. */
    LIMIT_REACHED("files_failed_limit_reached"),

    /** The app's user may not write there: the write was answered with EACCES or EPERM. */
    NOT_PERMITTED("files_failed_not_permitted"),

    /** The container the operation ran in was killed for lack of memory. */
    OUT_OF_MEMORY("files_failed_out_of_memory"),

    /** Nothing this vocabulary names. */
    UNNAMED("files_failed");

    /** How deep a cause chain is walked; a deeper (or looping) one is cut. */
    private static final int CAUSE_DEPTH = 8;

    /** The kernel's words for ENOSPC, as the JDK, the Docker daemon and Incus (its API and its sftp) pass them on. */
    private static final String NO_SPACE = "no space left on device";

    private final @NonNull String key;

    FileFailure(@NonNull String key) {
        this.key = key;
    }

    /**
     * @return the cause of {@code failure}, read along its causes; a full disk is the volume's when the daemon's own
     *         answer said it anywhere in the chain (a wrapper repeats its words), else the controller's; a kill for
     *         memory, a size limit reached and a refused permission are told by the kernel's words for them
     */
    public static @NonNull FileFailure of(@Nullable Throwable failure) {
        FileFailure found = UNNAMED;
        int depth = 0;
        for (Throwable at = failure; at != null && depth++ < CAUSE_DEPTH; at = at.getCause()) {
            String message = at.getMessage() == null ? "" : at.getMessage().toLowerCase(Locale.ROOT);
            if (message.contains("out of memory")) {
                return OUT_OF_MEMORY;
            } else if (message.contains("disk quota exceeded")) {
                return LIMIT_REACHED;
            } else if (message.contains("permission denied") || message.contains("operation not permitted")) {
                found = found == UNNAMED || found == STALLED ? NOT_PERMITTED : found;
            } else if (message.contains(NO_SPACE)) {
                if (at instanceof DockerClient.ApiException || at instanceof IncusSftp.Refused
                        || at instanceof IncusClient.ApiException) {
                    return VOLUME_FULL;
                }
                found = CONTROLLER_FULL;
            } else if (found == UNNAMED && message.contains("timed out")) {
                found = STALLED;
            }
        }
        return found;
    }

    /** @return the cause in the reader's words; the controller's folder named where it is the one that filled */
    public @NonNull Microcopy words() {
        Microcopy words = HohenheimMicrocopy.VIOLATIONS.of(this.key);
        return this == CONTROLLER_FULL ? words.withArg("folder", System.getProperty("java.io.tmpdir")) : words;
    }
}
