package be.elevenways.hohenheim.server.auth;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.protoblast.common.registry.Identifier;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Whether a refusal may name a record to the work in flight: declared system work, an operator, or a person reaching
 * the record with view.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ReadableRecords {

    private ReadableRecords() {
    }

    /** @return whether the work in flight may read the record; false for no record */
    public static boolean readable(@NonNull Identifier model, @Nullable Integer id) {
        return id != null && TenantWrites.systemOrCaller(ctx -> HohenheimAccess.isAdmin(ctx)
            || (ctx.actsAsPerson() && HohenheimAccess.reachesRecord(ctx, model, id, HohenheimCapabilities.VIEW)));
    }
}
