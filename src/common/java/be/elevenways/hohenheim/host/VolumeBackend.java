package be.elevenways.hohenheim.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.BadgeVariant;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * What a host's volume root can actually DO FOR THIS BUILD -- the one declaring home of
 * that vocabulary, carrying the capability facts placement decides on.
 *
 * AIDEV-NOTE: a capability is DETECTED (VolumeBackends probes the real data root), never
 * declared by an operator: an operator who ticks "btrfs" on an ext4 host would get a
 * workspace with no quota and a deploy that believes it snapshotted. {@link #NONE} is the
 * fail-closed member -- an unrecognised filesystem lands there and refuses placement,
 * which is why there is no default arm anywhere that switches on this.
 *
 * AIDEV-NOTE: {@link #isImplemented} is the fact that keeps the product honest. Until
 * 2026-08-23 ZFS and XFS project quota declared a quota they could not deliver: the picker
 * offered such a host, placement accepted it, and the FIRST deploy died in
 * {@code VolumeOperations} with "only btrfs". A capability the operations tier cannot
 * perform is not a capability, so {@link #supportsQuota}/{@link #supportsSnapshot} fold
 * implementedness in and every consumer reads ONE answer. The raw filesystem truth stays
 * on the member ({@link #filesystemEnforcesQuota}) only because the host page must tell
 * "this filesystem cannot enforce a quota" apart from "this one could, and we cannot drive
 * it yet". {@code VolumeOperationsTest} binds the flag to the OPERATIONS, not to a list
 * beside this enum.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public enum VolumeBackend {

    /**
     * Subvolume per volume, qgroup quota, read-only snapshots; a folder may be overwritten in place (nodatacow). A
     * folder put back from a snapshot is a new subvolume beside the others: every other snapshot stays.
     */
    BTRFS("btrfs", "Btrfs", true, true, true, true, true, "layer-group", BadgeVariant.SUCCESS),

    /**
     * Dataset per volume, {@code refquota}, native read-only snapshots. ZFS copies every write: no dataset property
     * turns that off ({@code recordsize}, {@code logbias}, {@code primarycache} tune it), so a folder overwritten in
     * place is refused here, never silently written copy-on-write. A dataset goes back only by {@code zfs rollback -r},
     * which destroys every later snapshot of it, and is replaced only by {@code zfs destroy -r}, which destroys all of
     * them: no folder of it is put back or replaced in place ({@link #putsBackKeepingSnapshots}).
     */
    ZFS("zfs", "ZFS", true, true, true, false, false, "database", BadgeVariant.SUCCESS),

    /** XFS with project quota ENABLED on the mount: quota yes, snapshot no -- NOT implemented. */
    XFS_PRJQUOTA("xfs_prjquota", "XFS project quota", false, true, false, false, false, "hard-drive",
        BadgeVariant.WARNING),

    /** A plain filesystem: no quota, no snapshot, and therefore no workspace or application. */
    NONE("none", "None", false, false, false, false, false, "circle-xmark", BadgeVariant.DESTRUCTIVE),

    /**
     * The probe could not read the volume root (the host refused or could not be reached): nothing is known, so it
     * refuses placement like {@link #NONE}, and the host page says it could not check and why instead of advising a
     * filesystem the host may well have.
     */
    UNCHECKED("unchecked", "Not checked", false, false, false, false, false, "circle-exclamation",
        BadgeVariant.WARNING);

    private final String token;
    private final String displayName;
    private final boolean implemented;
    private final boolean quota;
    private final boolean snapshot;
    private final boolean inPlace;
    private final boolean putsBack;
    private final String icon;
    private final BadgeColor color;

    VolumeBackend(String token, String displayName, boolean implemented, boolean quota,
                  boolean snapshot, boolean inPlace, boolean putsBack, String icon, BadgeColor color) {
        this.token = token;
        this.displayName = displayName;
        this.implemented = implemented;
        this.quota = quota;
        this.snapshot = snapshot;
        this.inPlace = inPlace;
        this.putsBack = putsBack;
        this.icon = icon;
        this.color = color;
    }

    /** @return the stored column value */
    public @NonNull String token() {
        return this.token;
    }

    public @NonNull String displayName() {
        return this.displayName;
    }

    /** @return whether this build carries volume operations for the backend at all */
    public boolean isImplemented() {
        return this.implemented;
    }

    /**
     * @return whether the FILESYSTEM could enforce a per-volume size cap, implemented or
     *         not -- the discriminator between "no quota here" and "no driver here"
     */
    public boolean filesystemEnforcesQuota() {
        return this.quota;
    }

    /** @return whether a per-volume size cap can be ENFORCED by this build, not merely recorded */
    public boolean supportsQuota() {
        return this.implemented && this.quota;
    }

    /** @return whether this build can take a point-in-time copy without copying bytes */
    public boolean supportsSnapshot() {
        return this.implemented && this.snapshot;
    }

    /**
     * @return whether this build can make a folder whose files are overwritten in place (no copy-on-write), which a
     *         database's files want; its snapshots still work, each block copied once the first time it changes after
     *         one
     */
    public boolean supportsOverwriteInPlace() {
        return this.implemented && this.inPlace;
    }

    /**
     * @return whether this build can put a folder back from one of its snapshots, or replace its files, in place while
     *         every other snapshot of it stays (an app's kept snapshots, a restore's own way back)
     */
    public boolean putsBackKeepingSnapshots() {
        return this.implemented && this.putsBack;
    }

    /**
     * The stored tokens of every backend a quota-demanding workload may be placed on, so a
     * picker narrows on the SAME fact placement refuses on.
     */
    public static @NonNull List<String> quotaCapableTokens() {

        List<String> tokens = new ArrayList<>();

        for (VolumeBackend backend : values()) {
            if (backend.supportsQuota()) {
                tokens.add(backend.token());
            }
        }

        return tokens;
    }

    public @NonNull String icon() {
        return this.icon;
    }

    public @NonNull BadgeColor color() {
        return this.color;
    }

    public @NonNull Microcopy label() {
        return HohenheimMicrocopy.VOLUME_BACKEND.of(this.token);
    }

    /**
     * The schema-field builder carrying this vocabulary, so no stored option set can drift.
     * Callers finish it with their own label/help, never with more values.
     */
    public static EnumField.@NonNull Builder fieldBuilder(@NonNull String name) {

        EnumField.Builder builder = EnumField.builder(name);

        for (VolumeBackend backend : values()) {
            builder.value(backend.token(), value -> value
                .displayName(backend.displayName())
                .label(backend.label())
                .icon(backend.icon())
                .color(backend.color()));
        }

        // A host is not checked until its probe ran: a new row's storage is unknown, never "none".
        return builder.defaultValue(UNCHECKED.token());
    }

    /**
     * @param  token the stored column value
     * @return the matching backend, or null when unknown (fail closed, never a default)
     */
    public static @Nullable VolumeBackend forToken(@Nullable String token) {

        if (token == null) {
            return null;
        }

        for (VolumeBackend backend : values()) {
            if (backend.token.equals(token)) {
                return backend;
            }
        }

        return null;
    }

    /**
     * @return the stored backend of a host record's raw column value: {@link #UNCHECKED} when absent (never probed),
     *         {@link #NONE} when unknown (fail closed)
     */
    public static @NonNull VolumeBackend resolve(@Nullable String token) {
        if (token == null) {
            return UNCHECKED;
        }
        VolumeBackend backend = forToken(token);
        return backend != null ? backend : NONE;
    }
}
