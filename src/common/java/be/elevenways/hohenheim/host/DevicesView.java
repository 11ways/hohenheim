package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * A server's devices as its page draws them under its drives: what an app is given them by, the one sentence saying
 * the server cannot keep a card apart where it cannot, then one line per device.
 *
 * @param lead    where an app is given one
 * @param apart   that the server cannot keep a card apart, and why; null where it can or the read could not tell
 * @param devices every device but the drives, which Drives lists
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record DevicesView(String lead, @Nullable String apart, List<DeviceView> devices) {
}
