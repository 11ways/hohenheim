package be.elevenways.hohenheim.host;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.WordedKind;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.BadgeVariant;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * The kind of a storage area: what the filesystem under one of a server's areas can actually DO FOR THIS BUILD, the
 * facts placement, backups and moves decide on.
 *
 * AIDEV-NOTE: a growing vocabulary, so an interface whose members live in {@link VolumeBackendRegistry}, never an enum
 * (it was one until S1, 2026-12-02). The filesystem kinds are server classes ({@code VolumeBackendKind}) that carry
 * their own operations and say which filesystem they recognise; {@link #NONE} and {@link #UNCHECKED} are the two
 * states that are no filesystem. Callers ask a FACT, never which kind it is. An unknown stored id resolves to
 * {@link #NONE}, which refuses every folder: fail closed.
 *
 * AIDEV-NOTE: a capability is DETECTED (VolumeBackends probes the real root), never declared by an operator: an
 * operator who ticks "btrfs" on an ext4 host would get a workspace with no quota and a deploy that believes it
 * snapshotted.
 *
 * AIDEV-NOTE: {@link #isImplemented} keeps the product honest: {@link #supportsQuota}/{@link #supportsSnapshot} fold it
 * in so every consumer reads ONE answer, and the raw filesystem truth stays on {@link #filesystemEnforcesQuota} only so
 * the host page can tell "this filesystem cannot enforce a quota" from "this one could, and we cannot drive it".
 * {@code VolumeOperationsTest} binds the flag to the OPERATIONS.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public interface VolumeBackend extends WordedKind {

    /** A plain filesystem: no quota, no snapshot, and therefore no workspace or application. */
    VolumeBackend NONE = new Unusable(HohenheimIds.id("none"), "None", "circle-xmark", BadgeVariant.DESTRUCTIVE);

    /**
     * The probe could not read the root (the host refused or could not be reached): nothing is known, so it refuses
     * placement like {@link #NONE}, and the host page says it could not check and why.
     */
    VolumeBackend UNCHECKED = new Unusable(HohenheimIds.id("unchecked"), "Not checked", "circle-exclamation",
        BadgeVariant.WARNING);

    @Override
    default @NonNull HohenheimMicrocopy labelScope() {
        return HohenheimMicrocopy.VOLUME_BACKEND;
    }

    @Override
    default @NonNull HohenheimMicrocopy descriptionScope() {
        return HohenheimMicrocopy.VOLUME_BACKEND_DESCRIPTION;
    }

    @Override
    default @Nullable Schema getSchema() {
        return null;
    }

    @Override
    default @NonNull Icon getIcon() {
        return Icon.of(this.icon());
    }

    /** @return the stored column value: the kind's id */
    default @NonNull String token() {
        return this.typeId().toString();
    }

    /** @return the bundled icon name the kind is drawn with */
    @NonNull String icon();

    @Override
    @NonNull BadgeColor color();

    /** @return the kind's translated name */
    default @NonNull Microcopy label() {
        return this.getLabel();
    }

    /** @return whether this build carries volume operations for the kind at all */
    boolean isImplemented();

    /**
     * @return whether the FILESYSTEM could enforce a per-folder size cap, implemented or not -- the discriminator
     *         between "no quota here" and "no driver here"
     */
    boolean filesystemEnforcesQuota();

    /** @return whether a per-folder size cap can be ENFORCED by this build, not merely recorded */
    default boolean supportsQuota() {
        return this.isImplemented() && this.filesystemEnforcesQuota();
    }

    /**
     * @return whether this build can take a point-in-time copy of a RUNNING folder without copying bytes; a kind
     *         without it holds a folder still by a copy while its owner is stopped
     */
    boolean supportsSnapshot();

    /**
     * @return whether this build can make a folder whose files are overwritten in place (no copy-on-write), which a
     *         database's files want
     */
    boolean supportsOverwriteInPlace();

    /**
     * @return whether this build can put a folder back from one of its snapshots, or replace its files, in place while
     *         every other snapshot of it stays
     */
    boolean putsBackKeepingSnapshots();

    /**
     * @return whether its synchronous writes (a database's fsync on every commit) run at the disk's own speed, no
     *         copy-on-write tree behind them: what a database server asks of the area it is placed on
     */
    boolean fastSynchronousWrites();

    /**
     * @return whether a storage area of this kind holds shared folders only, which it keeps without a size limit or
     *         snapshot (a pool of drives as they are): never an app's own folder or a database
     */
    default boolean sharedFoldersOnly() {
        return false;
    }

    /**
     * @return whether an area of this kind can keep a folder whole on one of its drives, beside what the drives show
     *         joined (a pool of drives as they are): with snapshots, never spread, gone with that drive
     */
    default boolean keepsFoldersOnOneDrive() {
        return false;
    }

    /**
     * @return whether a shared folder of an area of this kind holds files as they were before Hohenheim took them (a
     *         pool of drives as they are), whose folders carry no inherited access until a Repair access walked them
     */
    default boolean adoptsFiles() {
        return false;
    }

    /**
     * @return whether an area of this kind is one the host installer confines the privileged helper to, by its
     *         {@code --area} root: a filesystem keeping folders with a size limit; a pool of drives as they are is
     *         reached through the pool's own mounts instead, and the installer refuses it as an area
     */
    boolean installerArea();

    /**
     * The stored tokens of every kind a quota-demanding workload may be placed on, so a picker narrows on the SAME fact
     * placement refuses on.
     */
    static @NonNull List<String> quotaCapableTokens() {
        List<String> tokens = new ArrayList<>();
        for (VolumeBackend backend : VolumeBackendRegistry.REGISTRY) {
            if (backend.supportsQuota()) {
                tokens.add(backend.token());
            }
        }
        return tokens;
    }

    /**
     * @param  token a stored column value, in its current or a former spelling
     * @return the matching kind, or null when unknown (fail closed, never a default)
     */
    static @Nullable VolumeBackend forToken(@Nullable String token) {
        return VolumeBackendRegistry.memberFor(token);
    }

    /**
     * @return the stored kind of a raw column value: {@link #UNCHECKED} when absent (never probed), {@link #NONE} when
     *         unknown (fail closed)
     */
    static @NonNull VolumeBackend resolve(@Nullable String token) {
        if (token == null) {
            return UNCHECKED;
        }
        VolumeBackend backend = forToken(token);
        return backend != null ? backend : NONE;
    }

    /**
     * A state that is no filesystem a folder can live on: every fact false.
     *
     * @param typeId      its id
     * @param displayName its English name, for the select's fallback
     * @param icon        its bundled icon
     * @param color       its badge colour
     */
    record Unusable(@NonNull Identifier typeId, @NonNull String displayName, @NonNull String icon,
                    @NonNull BadgeColor color) implements VolumeBackend {

        @Override
        public @NonNull String getDisplayName() {
            return this.displayName;
        }

        @Override
        public boolean isImplemented() {
            return false;
        }

        @Override
        public boolean filesystemEnforcesQuota() {
            return false;
        }

        @Override
        public boolean supportsSnapshot() {
            return false;
        }

        @Override
        public boolean supportsOverwriteInPlace() {
            return false;
        }

        @Override
        public boolean putsBackKeepingSnapshots() {
            return false;
        }

        @Override
        public boolean fastSynchronousWrites() {
            return false;
        }

        @Override
        public boolean installerArea() {
            return false;
        }
    }
}
