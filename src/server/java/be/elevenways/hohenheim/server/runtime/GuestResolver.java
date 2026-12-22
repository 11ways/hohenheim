package be.elevenways.hohenheim.server.runtime;

import be.elevenways.zenit.common.orm.field.StoredEnum;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * What sets a guest's name server inside it, as read off its own files (IncusGuestCards), and whether Hohenheim
 * writes it there.
 *
 * AIDEV-NOTE: THE home of the vocabulary; a stored read keeps {@link #key()} and an unknown key reads back as
 * {@link #UNREAD} (fail closed: nothing is offered to write).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum GuestResolver {

    /** systemd-resolved (resolv.conf links to its stub or its list): a drop-in of Hohenheim's names the server. */
    RESOLVED("resolved", true),

    /** A plain /etc/resolv.conf nothing in the guest rewrites (or none yet): its nameserver lines are rewritten. */
    FILE("file", true),

    /**
     * A plain /etc/resolv.conf a DHCP client rewrites at every lease ({@code inet dhcp} in /etc/network/interfaces,
     * of ifupdown or of Alpine's ifupdown-ng).
     */
    DHCP_CLIENT("dhcp", false),

    /** Something Hohenheim does not change: NetworkManager, resolvconf, or a resolv.conf linked elsewhere. */
    OTHER("other", false),

    /** The guest's files cannot be read now: a virtual machine whose agent does not answer, or no Linux. */
    UNREAD("unread", false);

    private final @NonNull String key;
    private final boolean written;

    GuestResolver(@NonNull String key, boolean written) {
        this.key = key;
        this.written = written;
    }

    /** @return the key a stored read keeps */
    public @NonNull String key() {
        return this.key;
    }

    /** @return whether Hohenheim writes the name server for it; false means its operator changes it by hand */
    public boolean written() {
        return this.written;
    }

    /** @return the member a stored key names, {@link #UNREAD} for none or one no member has */
    public static @NonNull GuestResolver of(@Nullable String key) {
        GuestResolver known = StoredEnum.fromStored(values(), resolver -> resolver.key, key,
            "guest resolver", "an app");
        return known != null ? known : UNREAD;
    }
}
