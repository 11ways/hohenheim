package be.elevenways.hohenheim.server.backup.borg;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.server.storage.CommonStorageProblem;
import be.elevenways.zenit.server.storage.StorageProblem;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * What only a Borg repository makes a storage meet, beside core's {@link CommonStorageProblem} (did not answer, refused
 * Hohenheim's key, anything else Borg refused).
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public enum BorgStorageProblem implements StorageProblem {

    /** The server's key was never confirmed: a person compares it with the server's own before anything is sent. */
    HOST_KEY_UNCONFIRMED,
    /** The server showed another key than the one confirmed: nothing is sent to it. */
    HOST_KEY_CHANGED,
    /** The login works, but no Borg answered there. */
    NO_BORG,
    /** The repository was made by Borg 2, which Hohenheim neither reads nor writes. */
    BORG_2,
    /** The folder holds other files and no repository; Hohenheim never writes among them. */
    NOT_A_REPOSITORY,
    /** The repository stores its backups unencrypted (mode none or authenticated). */
    NOT_ENCRYPTED,
    /** A repository answers, and its passphrase was not given: it is attached with it. */
    PASSPHRASE_NEEDED,
    /** The passphrase given does not open the repository. */
    WRONG_PASSPHRASE,
    /** The repository keeps its key elsewhere, and the key was not given. */
    KEY_NEEDED,
    /** The repository's server does not let Hohenheim's key use this folder. */
    PATH_REFUSED,
    /** Another repository answers at the address than the one this storage holds. */
    ANOTHER_REPOSITORY,
    /** Hohenheim could not run Borg on its server: no Docker, the image did not build, or the helper ended early. */
    NOT_RUN;

    @Override
    public @NonNull Identifier raisedBy() {
        return BorgStorageKind.ID;
    }

    @Override
    public @NonNull Microcopy copy() {
        return switch (this) {
            case HOST_KEY_UNCONFIRMED -> words("borg_problem_host_key_unconfirmed");
            case HOST_KEY_CHANGED -> words("borg_problem_host_key_changed");
            case NO_BORG -> words("borg_problem_no_borg");
            case BORG_2 -> words("borg_problem_borg_2");
            case NOT_A_REPOSITORY -> words("borg_problem_not_a_repository");
            case NOT_ENCRYPTED -> words("borg_problem_not_encrypted");
            case PASSPHRASE_NEEDED -> words("borg_problem_passphrase_needed");
            case WRONG_PASSPHRASE -> words("borg_problem_wrong_passphrase");
            case KEY_NEEDED -> words("borg_problem_key_needed");
            case PATH_REFUSED -> words("borg_problem_path_refused");
            case ANOTHER_REPOSITORY -> words("borg_problem_another_repository");
            case NOT_RUN -> words("borg_problem_not_run");
        };
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.BACKUP_TARGET.of(key);
    }
}
