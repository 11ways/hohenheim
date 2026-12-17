package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * An app holding a device of its server, as the server's page links it.
 *
 * @param name the app's name
 * @param href its page
 * @param note what follows its link, null for nothing: that it computes on the card
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record DeviceApp(String name, String href, @Nullable String note) {
}
