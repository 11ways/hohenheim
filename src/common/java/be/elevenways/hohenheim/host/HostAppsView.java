package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * What runs on a server as its page lists it (board FO158 screen 1): each workload, and what they reserved together.
 *
 * @param reserved the line beside the Apps heading: what the apps reserved of what the server gives, and may grow to
 * @param promised that the apps of the server's machine may grow to more memory than it has, and which farthest;
 *                 null where they fit or what it has is not known
 * @param rows     every workload, once
 * @author Jelle De Loecker
 * @since  0.1.0
 */
@HawkeyeClass
public record HostAppsView(@NonNull Microcopy reserved, @Nullable Microcopy promised,
                           @NonNull List<WorkloadView> rows) {
}
