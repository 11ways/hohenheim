package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;

/**
 * One installed package as a server's list of them draws it, in the machine's own words.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record InstalledPackageLine(String name, String what, String version) {
}
