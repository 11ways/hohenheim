package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.registry.Registry;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * THE types of disk pool, by the token a pool's row stores ({@code disk_pools.type}).
 *
 * AIDEV-NOTE: a growing vocabulary (the joined type comes next): each type is one class that registers itself
 * ({@link DiskPoolType} is discovered at compile time). A stored token no type here carries is no type at all: the
 * shell holds such a pool at every verb and says so, never guessing one.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DiskPoolTypes {

    public static final Registry<DiskPoolType> REGISTRY = Registry.autoLoaded(HohenheimIds.id("disk_pool_type"));

    /** The type a making that names none is of. */
    public static final Identifier DEFAULT = Raid6PoolType.ID;

    private DiskPoolTypes() {
    }

    /** Registers one type; the compile-time discovery of {@link DiskPoolType} calls it for each. */
    public static void register(@NonNull DiskPoolType type) {
        REGISTRY.add(type.id(), type);
    }

    /** @return the type a stored token names, null for one this build does not know */
    public static @Nullable DiskPoolType ofToken(@Nullable String token) {
        return token == null || !token.matches("[a-z][a-z0-9_]{0,31}") ? null : REGISTRY.get(HohenheimIds.id(token));
    }

    /** @return the type of a pool's row, null for a token this build does not know */
    public static @Nullable DiskPoolType of(@NonNull Row pool) {
        return ofToken(pool.get(DiskPoolModel.TYPE));
    }

    /**
     * @return every type this build knows, the one surviving the most failed drives first (board FO184 screen 1:
     *         Protected, then Drives as they are), by token where two survive as many
     */
    public static @NonNull List<DiskPoolType> byProtection() {
        List<DiskPoolType> types = new ArrayList<>();
        REGISTRY.forEach(types::add);
        types.sort(Comparator.comparingInt(DiskPoolType::mayFail).reversed().thenComparing(DiskPoolType::token));
        return types;
    }

    /** @return every type this build knows, each with what it takes and survives, as a refusal names them */
    public static @NonNull Microcopy known() {
        List<Microcopy> known = new ArrayList<>();
        for (DiskPoolType type : REGISTRY) {
            known.add(DiskPools.words(type.erasesDrives() ? "pool_type_known_erases" : "pool_type_known_keeps")
                .withArg("token", type.token()).withArg("name", type.words())
                .withArg("least", type.leastDrives()).withArg("fail", type.mayFail()));
        }
        return Microcopy.list(known);
    }
}
