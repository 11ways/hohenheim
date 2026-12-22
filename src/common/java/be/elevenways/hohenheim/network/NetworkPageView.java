package be.elevenways.hohenheim.network;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.common.render.inline.SwitchState;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * A network's one page (board FO154 screen 3): its facts, the apps on it with their names and addresses there, and
 * what goes in and out; "Network on Kumulus" is its heading's lead (NetworkParts).
 *
 * @param wayOut      its way out, naming the server or the app it leaves through
 * @param addresses   its block, "10.10.10.1 to 10.10.10.254"
 * @param namesEnd    what every name on it ends in, {@code .lab.internal}
 * @param wayIn       its way in, drawn as a muted row under the apps; null while it has none
 * @param add         the Add an app dialog, null for a reader offered none
 * @param vpn         its "Reachable over the VPN" switch, null for a reader who may not change it
 * @param vpnWords    whether it is reachable over the VPN, for a reader drawn no switch
 * @param vpnHref     the VPN connection's page, empty for a reader who does not open it
 * @param reach       after "Reachable over the VPN": by which groups and how many devices; null to say no more
 * @param reachNames  the first devices' names, null for none
 * @param reachMore   "7 more", null when every device is named
 * @param reaches     what its apps reach over the VPN, each by name and range; null for a network that reaches nothing
 * @param unreached   for each of those no route leads to, its name and why
 * @param vpnNote     why a tick writes nothing to the VPN, null while it does
 * @param unanswered  the alert's title while the VPN does not answer, null while it answers
 * @param unansweredText the alert's words under that title
 * @param names       the names added to it by hand ("More names", board FO162 screen 2), oldest first
 * @param addName     the Add a name dialog, null for a reader offered none
 * @param otherNames  where any other name is asked from it, as its way out decides
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record NetworkPageView(@NonNull Microcopy wayOut, @NonNull Microcopy addresses,
                              @NonNull String namesEnd, @NonNull List<App> apps, @Nullable WayIn wayIn,
                              @Nullable InvokeActionState add, @Nullable SwitchState vpn, @NonNull Microcopy vpnWords,
                              @NonNull String vpnHref, @Nullable Microcopy reach, @Nullable Microcopy reachNames,
                              @Nullable Microcopy reachMore, @Nullable Microcopy reaches,
                              @NonNull List<Microcopy> unreached, @Nullable Microcopy vpnNote,
                              @Nullable Microcopy unanswered, @Nullable Microcopy unansweredText,
                              @NonNull List<Name> names, @Nullable InvokeActionState addName,
                              @NonNull Microcopy otherNames) {

    /**
     * One app on the network.
     *
     * @param href   the app's page, empty for a reader who does not open it
     * @param name   its whole name on the network
     * @param remove its Remove, null for a reader offered none
     * @param note   under a database's engine: the databases it serves and whether the VPN reaches it; null for an app
     * @param unrouted why the app has no way to what the network reaches over the VPN, null while it has
     */
    @HawkeyeClass
    public record App(@NonNull String key, @NonNull String app, @NonNull String href, @NonNull String name,
                      @NonNull String address, @Nullable InvokeActionState remove, @Nullable Microcopy note,
                      @Nullable Microcopy unrouted) {
    }

    /**
     * The network's way in: no Remove, as its network alone makes and removes it.
     *
     * @param name its whole name on the network, {@code way-in.lab.internal}
     */
    @HawkeyeClass
    public record WayIn(@NonNull Microcopy label, @NonNull String name, @NonNull String address) {
    }

    /**
     * One name added to the network by hand.
     *
     * @param name   its whole name, {@code licence.lab.internal}
     * @param remove its Remove, null for a reader offered none
     */
    @HawkeyeClass
    public record Name(@NonNull String key, @NonNull String name, @NonNull String address,
                       @Nullable InvokeActionState remove) {
    }
}
