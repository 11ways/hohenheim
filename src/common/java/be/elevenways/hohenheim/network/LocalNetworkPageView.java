package be.elevenways.hohenheim.network;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.common.render.inline.SwitchState;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * A server's local network on its own page (board FO162 screen 1): its facts, the apps on it, and the names Hohenheim
 * answers there with where it asks every other name.
 *
 * @param addresses   its range, "10.47.0.1 to 10.47.255.254"; null while the host was never read
 * @param serverAt    "Kumulus is at", the label of the server's own address, in the reader's words
 * @param address     the server's own address on it, empty while unread
 * @param wayOut      the way out, "The router, 10.47.0.1"; null while unread
 * @param unread      why the facts are old or missing (the host did not answer), null while they are fresh
 * @param on          whether names are answered here now
 * @param turnOff     the switch while names are on, null for a reader who may not change it
 * @param turnOn      the dialog switching them on while they are off, null for a reader offered none or a remote one
 * @param change      the dialog changing where other names are asked, null while names are off
 * @param sentence    what the switch says: who answers names here, and at which address
 * @param asks        under it: who is answered and where every other name is asked; null while names are off
 * @param notOffered  why a linked server's network takes no switch, null where it does
 * @param bindFailure why the listener does not listen, in the listener-down words; null while it listens
 * @param add         the Add a name dialog, null for a reader offered none
 * @param patterns    why sites matched by a pattern are not listed, null when no site is
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record LocalNetworkPageView(@Nullable Microcopy addresses, @NonNull String serverAt,
                                   @NonNull String address, @Nullable Microcopy wayOut, @Nullable Microcopy unread,
                                   @NonNull List<App> apps, boolean on, @Nullable SwitchState turnOff,
                                   @Nullable InvokeActionState turnOn, @Nullable InvokeActionState change,
                                   @NonNull Microcopy sentence, @Nullable Microcopy asks,
                                   @Nullable Microcopy notOffered, @Nullable Microcopy bindFailure,
                                   @Nullable InvokeActionState add, @NonNull List<Name> names,
                                   @Nullable Microcopy patterns) {

    /**
     * One app on the network.
     *
     * @param href    its page, empty for a reader who does not open it
     * @param address the address Hohenheim knows for it there, null when it knows none
     * @param none    why it has none, null while it has one
     * @param asks    where its guest asks for names, as last read from inside it
     * @param setTo   its "Set it to" the server, null where it asks the server, cannot be written or is not offered
     */
    @HawkeyeClass
    public record App(@NonNull String key, @NonNull String name, @NonNull String href, @Nullable String address,
                      @Nullable Microcopy none, @NonNull Microcopy asks, @Nullable InvokeActionState setTo) {
    }

    /**
     * One name that answers differently here, and why.
     *
     * @param lead   the reason's words before the link, "Site"
     * @param link   what the reason links to, null for a reason linking nothing
     * @param href   where it links, empty for a reader who does not open it
     * @param after  the reason's words after the link
     * @param remove its Remove, null for a name Hohenheim lists itself or a reader offered none
     */
    @HawkeyeClass
    public record Name(@NonNull String key, @NonNull String name, @NonNull String address, @NonNull Microcopy lead,
                       @Nullable String link, @NonNull String href, @Nullable Microcopy after,
                       @Nullable InvokeActionState remove) {
    }
}
