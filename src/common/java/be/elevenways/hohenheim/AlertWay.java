package be.elevenways.hohenheim;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;

/**
 * A button under an alert in the panel's inbox: what its reader may do about it, in their words.
 *
 * @param url   a page of the panel, which asks before anything is done
 * @param quiet drawn as the second choice
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record AlertWay(String label, String url, boolean quiet) {
}
