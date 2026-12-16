package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;

import java.util.List;

/**
 * A server's drives as its page draws them: their health said once, then one line per drive.
 *
 * @param summary  their health in one phrase beside the heading
 * @param drives   every drive, present ones first
 * @param pools    the pools on its drives that have a page, each opening it
 * @param makePool where "Make a pool" beside the heading goes (board FO146 screen 1), null while no drive may be taken
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record DrivesView(String summary, List<DriveView> drives, List<DiskPoolPageView.PoolLink> pools,
                         String makePool) {

    /** Its drives with no pool named under them. */
    public DrivesView(String summary, List<DriveView> drives) {
        this(summary, drives, List.of(), null);
    }

    /** @return the same drives with these pools named under them, and where a pool is made of them */
    public DrivesView withPools(List<DiskPoolPageView.PoolLink> pools, String makePool) {
        return new DrivesView(this.summary, this.drives, List.copyOf(pools), makePool);
    }
}
