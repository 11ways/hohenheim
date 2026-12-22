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
 * How a machine's guest is attached to the network: the one vocabulary its {@code network_mode} setting, its driver's
 * main NIC, its isolation checks, its published ports and its Network and "Connect to" cards read.
 *
 * AIDEV-NOTE: every fact is an exhaustive switch on the member, so a fourth mode refuses to compile until it answers
 * each one. An unknown or missing token reads as HIDDEN ({@link #of}): the isolated mode is the closed failure.
 * {@link #NETWORK} is never a stored setting: an app takes it from its membership row of a network of its own
 * ({@code NetworkMemberModel}), so its settings field never offers it ({@link #offeredInSettings}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum GuestNetworkMode {

    /** NAT through its host behind the isolation rule: it reaches out, nothing outside its host reaches in. */
    HIDDEN("hidden"),

    /**
     * Joined to its host's local network through the host's admitted {@code lan_parent} (bridged or macvlan, the
     * Proxmox shape): it takes an address from that network and anything on it reaches the guest directly.
     */
    LOCAL_NETWORK("local_network"),

    /**
     * Connected through a network of its own an operator made on its server, which is its only connection and whose
     * way out it takes: a fixed address on that network's bridge, reached by the other apps on it.
     */
    NETWORK("network");

    /** The settings key a machine kind declares this vocabulary under. */
    public static final String SETTING = "network_mode";

    private final @NonNull String token;

    GuestNetworkMode(@NonNull String token) {
        this.token = token;
    }

    /** @return the stored settings token */
    public @NonNull String token() {
        return this.token;
    }

    /** @return whether the guest's main NIC carries the isolation ACL; one outside a managed network cannot */
    public boolean carriesIsolationAcl() {
        return switch (this) {
            case HIDDEN -> true;
            case LOCAL_NETWORK, NETWORK -> false;
        };
    }

    /**
     * @return whether the guest may publish ports through its host; a LAN guest is reached on its own address, and a
     *         guest on a network of its own is reached by what the network allows
     */
    public boolean publishesPorts() {
        return switch (this) {
            case HIDDEN -> true;
            case LOCAL_NETWORK, NETWORK -> false;
        };
    }

    /** @return whether "Connect to" names the guest's own address on its network rather than ports of its host */
    public boolean connectsAtGuestAddress() {
        return switch (this) {
            case HIDDEN -> false;
            case LOCAL_NETWORK, NETWORK -> true;
        };
    }

    /** @return whether only an operator may choose this mode: it places a guest beside the host on its network */
    public boolean operatorOnly() {
        return switch (this) {
            case HIDDEN -> false;
            case LOCAL_NETWORK, NETWORK -> true;
        };
    }

    /** @return whether a machine's settings field offers this mode; a network's membership row sets it instead */
    public boolean offeredInSettings() {
        return switch (this) {
            case HIDDEN, LOCAL_NETWORK -> true;
            case NETWORK -> false;
        };
    }

    /** @return the mode in a few words */
    public @NonNull Microcopy label() {
        return switch (this) {
            case HIDDEN -> HohenheimMicrocopy.INSTANCE_OVERVIEW.of("network_mode_hidden");
            case LOCAL_NETWORK -> HohenheimMicrocopy.INSTANCE_OVERVIEW.of("network_mode_local_network");
            case NETWORK -> HohenheimMicrocopy.INSTANCE_OVERVIEW.of("network_mode_network");
        };
    }

    /**
     * @param publishesPorts whether the machine holds published ports, which the outside reaches through its host
     * @return what the mode means for who can reach the machine
     */
    public @NonNull Microcopy description(boolean publishesPorts) {
        return switch (this) {
            case HIDDEN -> HohenheimMicrocopy.INSTANCE_OVERVIEW.of(publishesPorts
                ? "network_mode_hidden_ports_detail" : "network_mode_hidden_detail");
            case LOCAL_NETWORK -> HohenheimMicrocopy.INSTANCE_OVERVIEW.of("network_mode_local_network_detail");
            case NETWORK -> HohenheimMicrocopy.INSTANCE_OVERVIEW.of("network_mode_network_detail");
        };
    }

    /** @return the member a settings map may store as {@code token}; HIDDEN for a missing, unknown or unoffered one */
    public static @NonNull GuestNetworkMode fromToken(@Nullable Object token) {
        for (GuestNetworkMode mode : values()) {
            if (mode.token.equals(token) && mode.offeredInSettings()) {
                return mode;
            }
        }
        return HIDDEN;
    }

    /** @return the member stamped on a guest as {@code token} by its driver, every member included; HIDDEN otherwise */
    public static @NonNull GuestNetworkMode fromStamp(@Nullable Object token) {
        GuestNetworkMode known = StoredEnum.fromStored(values(), mode -> mode.token, Texts.stringOrNull(token),
            "guest network mode", "a guest's stamp");
        return known != null ? known : HIDDEN;
    }

    /** @return the mode a machine's settings declare under {@link #SETTING} */
    public static @NonNull GuestNetworkMode of(@NonNull Map<String, ?> settings) {
        return fromToken(settings.get(SETTING));
    }

    /**
     * @return the settings field over this vocabulary, HIDDEN by default; its picker offers no clear (an empty mode
     *         would read as HIDDEN while showing nothing), yet a settings write without it stays valid
     */
    public static @NonNull EnumField field() {
        EnumField.Builder builder = EnumField.builder(SETTING);
        for (GuestNetworkMode mode : values()) {
            if (mode.offeredInSettings()) {
                builder.value(mode.token, value -> value.label(mode.label()));
            }
        }
        return builder.defaultValue(HIDDEN.token).keepsAValue()
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of(SETTING))
            .help(HohenheimMicrocopy.HELP.of(SETTING)).build();
    }
}
