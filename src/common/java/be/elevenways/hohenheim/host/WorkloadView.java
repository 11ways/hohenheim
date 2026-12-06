package be.elevenways.hohenheim.host;

import be.elevenways.hohenheim.WorkloadTier;
import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.render.table.EnumBadgeState;
import be.elevenways.zenit.common.routing.RouteTarget;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * One workload holding this host: the same population
 * {@code HostModel.refuseRemovalWhileOwned} counts, so drain/cordon/delete refusals are
 * legible BEFORE they fire.
 *
 * @param tier        which population the workload belongs to
 * @param kind        what it is in the Apps list's Kind column: an app's kind, else its population's name
 * @param bookedBytes the memory this workload books on the host, in bytes; null when it books nothing
 * @param target      the workload's record page, as a typed route (never a built URL)
 * @param processor   its processor in its last kept minute as a share of the host's cores, null when not read
 * @param memoryBytes its memory in use in its last kept minute, null when not read
 */
@HawkeyeClass
public record WorkloadView(
    String name,
    WorkloadTier tier,
    Microcopy kind,
    @Nullable EnumBadgeState status,
    @Nullable Long bookedBytes,
    RouteTarget target,
    @Nullable Microcopy processor,
    @Nullable Long memoryBytes
) {
}
