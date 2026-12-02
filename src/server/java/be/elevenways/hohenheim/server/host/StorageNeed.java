package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * What a new folder asks of the storage area it is placed on: the fact of the area's kind that decides it.
 *
 * AIDEV-NOTE: a closed pair read through a fact on each member (no switch elsewhere): an owner's kind says its need
 * (InstanceKindHandler.storageNeed), placement and the reads ask {@link #satisfiedBy}. A third need is a member here
 * and a fact on {@link VolumeBackend}.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum StorageNeed {

    /** Instant snapshots of a running folder: what an app's backups and kept snapshots are made from. */
    SNAPSHOTS("snapshots") {
        @Override
        public boolean satisfiedBy(@NonNull VolumeBackend kind) {
            return kind.supportsSnapshot();
        }
    },

    /** Synchronous writes at the disk's own speed: what a database server's commits wait on. */
    FAST_WRITES("fast_writes") {
        @Override
        public boolean satisfiedBy(@NonNull VolumeBackend kind) {
            return kind.fastSynchronousWrites();
        }
    };

    private final String token;

    StorageNeed(@NonNull String token) {
        this.token = token;
    }

    /** @return whether an area of this kind offers what is asked */
    public abstract boolean satisfiedBy(@NonNull VolumeBackend kind);

    /** @return the need as a read says it ("fast synchronous writes") */
    public @NonNull Microcopy words() {
        return HohenheimMicrocopy.STORAGE_AREA.of("need_" + this.token);
    }
}
