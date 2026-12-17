package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.common.routing.RouteTarget;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * One device on an app's Devices tab (board FO157 screen 3), made or given, every word in the reader's language.
 *
 * @param kind         what it is: a disk, a network card, a graphics card with its sound output
 * @param name         a made device's name, its link's words; null for a given one
 * @param nameTarget   a made device's own page, null where the reader may not open it
 * @param rest         what follows a made device's name (its size) or a given device's server (that a card also
 *                     computes), empty for none
 * @param model        a given device's model, null for a made one
 * @param server       the server a given device is of
 * @param serverTarget that server's page, null where the reader may not open it
 * @param state        where a given device waits or since when it is not plugged in, null for none
 * @param badge        a given device that is gone, in words; null for none
 * @param takeBack     the take back of a given device as this reader is offered it, null for none
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record DeviceRowView(String kind, @Nullable String name, @Nullable RouteTarget nameTarget, String rest,
                            @Nullable String model, @Nullable String server, @Nullable RouteTarget serverTarget,
                            @Nullable String state, @Nullable String badge, @Nullable InvokeActionState takeBack) {
}
