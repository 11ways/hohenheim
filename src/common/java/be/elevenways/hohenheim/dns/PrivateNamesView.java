package be.elevenways.hohenheim.dns;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * What a real zone's Records tab says of the private names living under it (board FO154 screen 5).
 *
 * @param lives      where they live: "They live under vpn.11ways.be", still answering while the zone is off
 * @param notes      what else a change of the label touches: the certificates it stops renewing, an outside copy
 * @param changeHref the zone's own form, where the label is changed; null where the reader may not
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record PrivateNamesView(@NonNull Microcopy lives, @NonNull List<Microcopy> notes, @Nullable String changeHref) {

    /**
     * One name of a private zone, as its Records tab lists it.
     *
     * @param name      the whole name, such as {@code lab-pc-1.lab.vpn.11ways.be}
     * @param address   the address it answers
     * @param belongsTo what made it: its network, or the VPN for a device's name; null for a row nothing declares
     * @param href      the page of what made it, empty for none
     */
    @HawkeyeClass
    public record Name(@NonNull String name, @NonNull String address, @Nullable Microcopy belongsTo,
                       @NonNull String href) {
    }
}
