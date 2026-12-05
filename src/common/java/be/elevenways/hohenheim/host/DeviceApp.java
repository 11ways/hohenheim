package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;

/**
 * An app holding a device of its server, as the server's page links it.
 *
 * @param name the app's name
 * @param href its page
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record DeviceApp(String name, String href) {
}
