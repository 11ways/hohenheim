package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.protoblast.common.annotation.BlastDiscoverable;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Set;

/**
 * The server half of a filesystem storage-area kind: the filesystem it recognises under a root and the operations it
 * runs on a folder there. Implementations are discovered at compile time and register themselves; adding a kind is
 * one class, registered nowhere by hand.
 *
 * AIDEV-NOTE: {@link VolumeBackends#classify} asks every registered kind whether it recognises what the probe read, so
 * no code switches on a filesystem's name; a registry member that is no kind of this interface (the NONE and UNCHECKED
 * states) runs no operation at all ({@link VolumeOperations#forBackend}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastDiscoverable(registrar = "be.elevenways.hohenheim.host.VolumeBackendRegistry#register")
public interface VolumeBackendKind extends VolumeBackend {

    /** What a kind's probe lines print to say its accounting: {@code accounting=on} or {@code accounting=off}. */
    String ACCOUNTING_LINE = "accounting=";

    /** @return the filesystem type {@code stat -f -c %T} names for a root of this kind */
    @NonNull String filesystem();

    /**
     * @return the mount options of which one must be set for this kind to deliver what it declares (an XFS project
     *         quota needs {@code prjquota}); empty when the filesystem alone decides
     */
    default @NonNull List<String> mountOptions() {
        return List.of();
    }

    /** @return whether a root of this filesystem type, mounted with these options, is of this kind */
    default boolean recognises(@NonNull String type, @NonNull Set<String> options) {
        if (!this.filesystem().equals(type)) {
            return false;
        }
        if (this.mountOptions().isEmpty()) {
            return true;
        }
        for (String option : this.mountOptions()) {
            if (options.contains(option)) {
                return true;
            }
        }
        return false;
    }

    /**
     * @param shell         the server's shell
     * @param helperMinimum the lowest privileged helper version the operations ask, beside each verb's own: an area
     *                      beside the first one needs a helper that confines a path to the root it lies under
     * @return this kind's operations on one server
     */
    @NonNull VolumeOperations operations(@NonNull HostShell shell, int helperMinimum);

    /** @return the lowest privileged helper version that carries this kind's branches of the volume verbs */
    default int helperSince() {
        return 1;
    }

    /**
     * Shell lines the probe runs for a root of this kind, with {@code $p} the probed path; each prints
     * {@code accounting=on} or {@code accounting=off} when the kind counts what its folders hold only once switched on,
     * {@code accounting=uncounted} while it is on and its count is not kept, so no size limit holds, and
     * {@code accounting=unknown} while it is on and whether its count is kept could not be read.
     *
     * @return the lines, empty for none
     */
    default @NonNull String probeLines() {
        return "";
    }

    /**
     * @return the command an operator runs to switch the kind's accounting on for a root, null when the kind has none
     *         to switch
     */
    default @Nullable String accountingCommand(@NonNull String root) {
        return null;
    }

    /**
     * @return the command an operator runs to make the kind's count of a root kept again, null when the kind has no
     *         count of its own to lose
     */
    default @Nullable String recountCommand(@NonNull String root) {
        return null;
    }

    /** @return the programs its operations run on the server ({@link ServerPrograms}), beside Debian's own */
    @NonNull List<ServerProgram> programs();
}
