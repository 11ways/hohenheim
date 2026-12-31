package be.elevenways.hohenheim.traffic.map;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.zenit.traffic.common.LiveHits;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * What a world map hears of a linked server: its opening, then a second of its traffic at a time, or only how it stands.
 *
 * @param server  the key of its plate
 * @param state   the {@link PlateState}'s key; null when the viewer is not shown this server any more
 * @param opening what it counted before, its plate made anew from it; null when that stands
 * @param second  a second of its traffic, thinned to what a map draws; null when none came with this
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record LinkedTraffic(@NonNull String server, @Nullable String state, WorldMapView.@Nullable Opening opening,
                            @Nullable LiveHits second) {
}
