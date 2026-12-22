package be.elevenways.hohenheim.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import be.elevenways.zenit.common.text.Texts;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Map;

/**
 * The system a virtual machine's guest runs, as its operator states it: the one vocabulary its {@code guest_system}
 * setting and its driver's {@code image.os} read.
 *
 * AIDEV-NOTE: what Incus does with it, read in Incus 7.3's source (internal/server/instance/drivers) and measured on
 * daystrom 2026-12-16: it keys on {@code image.os} and treats a guest whose value starts with Windows as Windows, which
 * starts its clock in local time ({@code -rtc base=<local time>}), Windows keeping its hardware clock in local time; a
 * guest it does not know is treated as Linux, whose clock is UTC, so a Windows guest runs an hour off in Brussels
 * winter until it fetches the time. The Hyper-V enlightenments do NOT depend on it: every x86 machine gets
 * {@code -cpu host,hv_passthrough}, measured the same with and without the key. A machine made from an image takes
 * the image's {@code os} property, which a qcow2 disk or an install medium does not carry (Hohenheim's own import
 * writes none either), and a Proxmox VM's {@code ostype} lives in its {@code qemu-server.conf}, which no imported
 * file holds; so the operator states it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum GuestSystem {

    /**
     * Not stated: nothing is written, so the machine keeps the os its image or an earlier statement gave its daemon,
     * and a guest the daemon knows nothing of is treated as Linux.
     */
    UNSTATED("unstated"),

    /** Windows, its clock kept in local time. */
    WINDOWS("windows");

    /** The settings key a machine kind declares this vocabulary under. */
    public static final String SETTING = "guest_system";

    private final @NonNull String token;

    GuestSystem(@NonNull String token) {
        this.token = token;
    }

    /** @return the stored settings token */
    public @NonNull String token() {
        return this.token;
    }

    /** @return the daemon's {@code image.os} for this system, null where nothing is stated to it */
    public @Nullable String imageOs() {
        return switch (this) {
            case UNSTATED -> null;
            case WINDOWS -> "Windows";
        };
    }

    /** @return the system in a few words */
    public @NonNull Microcopy label() {
        return switch (this) {
            case UNSTATED -> HohenheimMicrocopy.HOHENHEIM_FIELD.of("guest_system_unstated");
            case WINDOWS -> HohenheimMicrocopy.HOHENHEIM_FIELD.of("guest_system_windows");
        };
    }

    /** @return the member stored as {@code token}; UNSTATED for a missing or unknown one, which states nothing */
    public static @NonNull GuestSystem fromToken(@Nullable Object token) {
        GuestSystem known = StoredEnum.fromStored(values(), system -> system.token, Texts.stringOrNull(token),
            "guest system", "a guest's settings");
        return known != null ? known : UNSTATED;
    }

    /** @return the system a machine's settings state under {@link #SETTING} */
    public static @NonNull GuestSystem of(@NonNull Map<String, ?> settings) {
        return fromToken(settings.get(SETTING));
    }

    /** @return the settings field over this vocabulary, UNSTATED by default, never cleared */
    public static @NonNull EnumField field() {
        EnumField.Builder builder = EnumField.builder(SETTING);
        for (GuestSystem system : values()) {
            builder.value(system.token, value -> value.label(system.label()));
        }
        return builder.defaultValue(UNSTATED.token).keepsAValue()
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of(SETTING))
            .help(HohenheimMicrocopy.HELP.of(SETTING)).build();
    }
}
