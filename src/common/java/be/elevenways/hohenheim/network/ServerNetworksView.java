package be.elevenways.hohenheim.network;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * A server's networks on its own page (board FO154 screen 1): each with its apps, its way out, whether it is reachable
 * over the VPN and its addresses, the Make a network link, and the line under them.
 *
 * @param make  the make form under this server, empty for a reader offered none
 * @param after the line under the list: what an app on none of them is
 * @param local the server's local network, drawn as the first row (board FO162); null for a server without one
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record ServerNetworksView(@NonNull List<Network> networks, @NonNull String make, @NonNull Microcopy after,
                                 @Nullable Local local) {

    /**
     * The server's local network: its page and its range, and whether Hohenheim answers names on it.
     *
     * @param addresses its range, "10.47.0.1 to 10.47.255.254"; empty while unread
     * @param names     "Answers names" while names are on, empty otherwise
     */
    @HawkeyeClass
    public record Local(@NonNull String href, @NonNull Microcopy label, @NonNull Microcopy addresses,
                        @NonNull Microcopy names) {
    }

    /**
     * One network.
     *
     * @param href       its own page
     * @param wayOut     its way out in words; of one leaving through an app, the words before that app's name
     * @param gateway    the app it leaves through, null for any other way out
     * @param gatewayRef that app's page, empty for a reader who does not open it
     * @param vpn        "Reachable" while it is reachable over the VPN, empty otherwise
     * @param addresses  its block, "10.10.10.1 to 10.10.10.254"
     */
    @HawkeyeClass
    public record Network(@NonNull String key, @NonNull String name, @NonNull String href, long apps,
                          @NonNull Microcopy wayOut, @Nullable String gateway, @NonNull String gatewayRef,
                          @NonNull Microcopy vpn, @NonNull Microcopy addresses) {
    }
}
