package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;

import java.util.List;

/**
 * A server's drives as its page draws them: their health said once, then one line per drive.
 *
 * @param summary their health in one phrase beside the heading
 * @param drives  every drive, present ones first
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record DrivesView(String summary, List<DriveView> drives) {
}
