package be.elevenways.hohenheim.host;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.registry.NamespacePolicy;
import be.elevenways.protoblast.common.registry.Registry;
import be.elevenways.protoblast.common.registry.StoredTypeMigrations;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.RegistryMemberField;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * THE registry of storage area kinds ({@link VolumeBackend}): a server's column and an area's column store a member's
 * id, and the filesystem kinds register through the server's {@code VolumeBackendKinds.register}.
 *
 * AIDEV-NOTE: the kinds were enum tokens until S1 (2026-12-02); {@link #STORED_NAMES} reads those bare tokens, which a
 * server row stored and the column's database default still writes, as today's ids. The list is history and never
 * grows: a kind added since has stored its id from its first day.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class VolumeBackendRegistry {

    /** The former spellings of kinds, read by this registry alone. */
    public static final StoredTypeMigrations STORED_NAMES = new StoredTypeMigrations("storage area kind");

    /** Every kind, by its id. */
    public static final Registry<VolumeBackend> REGISTRY = Registry.autoLoaded(HohenheimIds.id("volume_backend"),
        NamespacePolicy.DECLARED_PRODUCTS, STORED_NAMES);

    static {
        REGISTRY.add(VolumeBackend.NONE.typeId(), VolumeBackend.NONE);
        REGISTRY.add(VolumeBackend.UNCHECKED.typeId(), VolumeBackend.UNCHECKED);
        for (String token : new String[] {"btrfs", "zfs", "xfs_prjquota", "none", "unchecked"}) {
            STORED_NAMES.legacyKey(token, HohenheimIds.id(token));
        }
    }

    private VolumeBackendRegistry() {}

    /** Registers one kind; the server's discovery hook calls it for every filesystem kind. */
    public static void register(@NonNull VolumeBackend kind) {
        REGISTRY.add(kind.typeId(), kind);
    }

    /**
     * The schema-field builder carrying this vocabulary, live; callers finish it with their own label and help.
     * A row not probed yet reads {@link VolumeBackend#UNCHECKED}, never "none".
     */
    public static EnumField.@NonNull Builder fieldBuilder(@NonNull String name) {
        return RegistryMemberField.builder(name).registry(REGISTRY).defaultValue(VolumeBackend.UNCHECKED.token());
    }

    /**
     * @return the kind registered under {@code id}
     * @throws IllegalStateException when none is: a kind this build declares and did not register
     */
    public static @NonNull VolumeBackend require(@NonNull Identifier id) {
        VolumeBackend kind = REGISTRY.get(id);
        if (kind == null) {
            throw new IllegalStateException("No storage area kind " + id + " is registered");
        }
        return kind;
    }

    /**
     * @param stored a stored value, in its current or a former spelling
     * @return the member it names, null for none or a value that names nothing
     */
    public static @Nullable VolumeBackend memberFor(@Nullable String stored) {
        if (stored == null || stored.isBlank()) {
            return null;
        }
        Identifier id;
        try {
            id = STORED_NAMES.resolveStored(stored.trim());
        } catch (IllegalArgumentException unreadable) {
            return null;
        }
        return REGISTRY.get(id);
    }
}
