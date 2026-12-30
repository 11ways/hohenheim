package be.elevenways.hohenheim.traffic.map;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * The page's figures as they roll to their values.
 *
 * @param rate  requests a minute over every server
 * @param today what was counted today, its members null where nothing counts them
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record WorldMapFigures(long rate, WorldMapView.@NonNull Today today) {
}
