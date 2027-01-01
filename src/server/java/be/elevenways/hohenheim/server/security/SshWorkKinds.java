package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.registry.Registry;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The registry of what kinds of work after an SSH sign-in an administrator is told of. A model chooses one; the words
 * people read are the catalog's ({@code kind_<path>} and {@code kind_<path>_short}), never the model's.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public final class SshWorkKinds {

    /**
     * One kind.
     *
     * @param means what it is, in the model's words
     */
    public record Kind(@NonNull Identifier id, @NonNull String means) {

        /** @return what it is, as a sentence */
        public @NonNull Microcopy words() {
            return HohenheimMicrocopy.SSH_SIGN_IN.of("kind_" + this.id.getPath());
        }

        /** @return what it is, in a few words after "Alarm:" */
        public @NonNull Microcopy shortly() {
            return HohenheimMicrocopy.SSH_SIGN_IN.of("kind_" + this.id.getPath() + "_short");
        }
    }

    public static final Registry<Kind> REGISTRY = Registry.autoLoaded(HohenheimIds.id("ssh_work_kind"));

    public static final Kind RUNS_FETCHED = register("runs_fetched",
        "Fetches a program or script from an address outside that is no known package source, and runs it");
    public static final Kind ADDS_WAY_IN = register("adds_way_in",
        "Makes another way to get in or come back: a key, an account, a password, sudo rights, a hidden service or job");
    public static final Kind READS_SECRETS = register("reads_secrets",
        "Collects passwords, private keys, tokens or whole databases, or sends them somewhere");
    public static final Kind HIDES_TRACES = register("hides_traces",
        "Wipes or alters logs or history, or switches off recording, auditing or protection");
    public static final Kind ATTACKS_OTHERS = register("attacks_others",
        "Scans, guesses or floods other machines, or mines coins");
    public static final Kind DESTROYS_DATA = register("destroys_data",
        "Deletes, encrypts or overwrites data, backups or disks far beyond what tidying up or a deploy does");

    private SshWorkKinds() {
    }

    private static @NonNull Kind register(@NonNull String path, @NonNull String means) {
        Kind kind = new Kind(HohenheimIds.id(path), means);
        REGISTRY.add(kind.id(), SshWorkKinds.class, kind);
        return kind;
    }

    /** @return the kind a stored word names, null for none and for one this version does not have */
    public static @Nullable Kind of(@Nullable String path) {
        return path == null ? null : REGISTRY.get(HohenheimIds.id(path));
    }
}
