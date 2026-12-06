package be.elevenways.hohenheim.traffic;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.plumage.component.NavTab;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * The choice of a span over kept figures as a screen draws it: an hour, a day, a week or a month as links, the span
 * shown in words, and its Previous and Next, so the address always says what the screen shows.
 *
 * AIDEV-NOTE: built by TrafficScreens for every screen of kept figures (the traffic screens, a server's and an app's
 * use) and drawn by one tag (hh-span-choice), so the screens step through time alike.
 *
 * @param periods     the spans offered, the shown one active, each a link
 * @param span        the span shown, from its first moment to its end
 * @param previousUrl the span just before, as long
 * @param nextUrl     the span just after, null while the shown one ends now
 * @author Jelle De Loecker
 * @since  0.1.0
 */
@HawkeyeClass
public record SpanChoice(@NonNull List<NavTab> periods, @NonNull Microcopy span, @NonNull String previousUrl,
                         @Nullable String nextUrl) {
}
