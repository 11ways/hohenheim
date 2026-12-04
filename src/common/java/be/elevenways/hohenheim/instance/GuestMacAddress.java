package be.elevenways.hohenheim.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.zenit.common.orm.field.StringField;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Map;

/**
 * The fixed hardware address of a machine's main network card: the one home of its {@code mac_address} setting, its
 * form, its operator-only rule and the spelling the driver writes.
 *
 * AIDEV-NOTE: a guest carried over from Proxmox keeps its address because the LAN router reserves it by MAC, so the
 * value is taken as the operator types it (Proxmox's own {@code BC:24:11} prefix is a real vendor prefix, not a
 * locally administered one) and only refused when no network card could carry it: not six hexadecimal pairs, a
 * multicast address (the first octet's lowest bit) or all zeros. Left empty, the daemon mints one and keeps it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class GuestMacAddress {

    /** The settings key a machine kind declares the fixed address under. */
    public static final String SETTING = "mac_address";

    private GuestMacAddress() {
    }

    /** @return the settings field, empty by default: the daemon picks an address and keeps it */
    public static @NonNull StringField field() {
        return StringField.builder().name(SETTING)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of(SETTING))
            .help(HohenheimMicrocopy.HELP.of(SETTING)).build();
    }

    /** @return the trimmed typed value, or null when the settings declare none */
    public static @Nullable String declaredIn(@NonNull Map<String, ?> settings) {
        Object value = settings.get(SETTING);
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    /** @return the declared address as the daemon spells it, or null for none or one no card can carry */
    public static @Nullable String of(@NonNull Map<String, ?> settings) {
        String declared = declaredIn(settings);
        return declared == null ? null : normalized(declared);
    }

    /** @return whether only an operator may set these settings' address: any fixed one names a guest on its network */
    public static boolean operatorOnly(@NonNull Map<String, ?> settings) {
        return declaredIn(settings) != null;
    }

    /**
     * @return {@code text} as six lower-case colon-separated pairs ({@code -} accepted as a separator), or null when it
     *         is no unicast address a network card can carry
     */
    public static @Nullable String normalized(@NonNull String text) {
        String[] pairs = text.trim().split("[:-]", -1);
        if (pairs.length != 6) {
            return null;
        }
        StringBuilder spelled = new StringBuilder(17);
        long bits = 0;
        for (String pair : pairs) {
            int high = pair.length() == 2 ? hexDigit(pair.charAt(0)) : -1;
            int low = pair.length() == 2 ? hexDigit(pair.charAt(1)) : -1;
            if (high < 0 || low < 0) {
                return null;
            }
            bits = (bits << 8) | (high << 4) | low;
            if (!spelled.isEmpty()) {
                spelled.append(':');
            }
            spelled.append(BlastString.lower(pair));
        }
        boolean multicast = (bits >>> 40 & 1) == 1;
        return multicast || bits == 0 ? null : spelled.toString();
    }

    /**
     * @return the value of an ASCII hexadecimal digit, or -1 for any other character
     *
     * AIDEV-NOTE: never {@code Character.digit}: it reads fullwidth and other Unicode digits, which the daemon refuses.
     */
    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        return c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
    }
}
