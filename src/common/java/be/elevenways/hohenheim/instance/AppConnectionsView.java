package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * What an app's Network tab says of its connections: what it is connected to, how it leaves, and who may reach it.
 *
 * @param connected   what the app reaches: its networks, its links, its databases
 * @param wayOut      how the app leaves, in the reader's words
 * @param reaching    what may reach the app: its links and networks, then its port rules, each rule with its Remove
 * @param allow       the "Allow something to reach it" press, null where the reader is offered none
 * @param onlyListed  of a workload on the local network, its "Only what is listed here" switch; null for any other
 * @param runs        whether a rule names a run of ports, so the port column says "Its ports"
 * @param portsAlone  whether only its port rules reach it, which the app answers itself, unread by Hohenheim
 * @param caution     what its kind warns of who may reach it now (a KDC open beyond the local network), else null
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record AppConnectionsView(@NonNull List<Line> connected, @NonNull Microcopy wayOut,
                                 @NonNull List<Line> reaching, @Nullable InvokeActionState allow,
                                 @Nullable ListSwitch onlyListed, boolean runs, boolean portsAlone,
                                 @Nullable Microcopy caution) {

    /**
     * The "Only what is listed here" switch of a workload on the local network.
     *
     * @param on    whether only what is listed reaches it now
     * @param press the press turning it the other way, null where the reader may not
     */
    @HawkeyeClass
    public record ListSwitch(boolean on, @Nullable InvokeActionState press) {
    }

    /**
     * One connection.
     *
     * @param key       unique in its list
     * @param text      what it is; of one reaching the app, who
     * @param href      the page of the record it names, empty when it names none the reader opens
     * @param port      of one reaching the app, which of its ports; null where its kind does not say
     * @param reachedAt of one reaching the app, what they connect to; null where its kind does not say
     * @param remove    the press ending it (Leave, Remove), null where the reader is offered none
     */
    @HawkeyeClass
    public record Line(@NonNull String key, @NonNull Microcopy text, @NonNull String href, @Nullable Microcopy port,
                       @Nullable Microcopy reachedAt, @Nullable InvokeActionState remove) {
    }
}
