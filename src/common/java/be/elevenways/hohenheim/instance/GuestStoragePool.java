package be.elevenways.hohenheim.instance;

import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.text.Texts;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Map;

/**
 * The Incus storage pool a guest's root disk and data disks are made on: the one home of its {@code storage_pool}
 * setting, its form and its operator-only rule.
 *
 * AIDEV-NOTE: the pools are the server's own, READ from its daemon (IncusPools), never a list typed into Hohenheim a
 * second time, so the value is a pool name the operator types and placement refuses a name the server does not hold.
 * Empty means the pool the server's default profile puts a root disk on, the shape every guest had before. The pool
 * is chosen at create only: a guest never moves between pools by a changed setting (InstanceDeclarations refuses it).
 * A copy or move onto another server that lacks the pool lands on that server's default pool with the setting
 * cleared and says so (InstancePlacement.poolOnArrival); on its own server the pool stays required.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class GuestStoragePool {

    /** The settings key a machine kind declares the pool under. */
    public static final String SETTING = "storage_pool";

    private GuestStoragePool() {
    }

    /** @return the settings field, empty by default: the server's default pool */
    public static @NonNull StringField field() {
        return TypedGuestSetting.field(SETTING);
    }

    /** @return the trimmed declared pool name, or null when the settings leave it to the server's default */
    public static @Nullable String declaredIn(@NonNull Map<String, ?> settings) {
        return Texts.trimmedOrNull(settings.get(SETTING));
    }

    /** @return whether only an operator may set these settings' pool: choosing a server's disks is host power */
    public static boolean operatorOnly(@NonNull Map<String, ?> settings) {
        return declaredIn(settings) != null;
    }
}
