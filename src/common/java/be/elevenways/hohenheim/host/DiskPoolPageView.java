package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.DrawnSentence;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.render.action.PageFormState;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * A pool's own page (board FO184 screens 3, 4 and 5), every line said by the server: a pool of a kind this build does
 * not know is its one line and nothing else.
 *
 * @param unknown   the one line of a pool whose kind this build does not know; every other part is then empty
 * @param alert     what is wrong or just changed, null while all is quiet
 * @param state     its health in one line, null while the alert says it
 * @param protects  the one honest sentence of what it protects against, null where the board does not draw it
 * @param waiting   the apps that wait while it is closed, null while it is not
 * @param facts     its room, folders and users, null while it is closed
 * @param onTwoDrives the paths on two drives with other content, null for none
 * @param inNoFolder  the files beside the folders, null for none
 * @param drives    its drives in the join's order, a drive left out last
 * @param openWithout the dialog that opens it without the drive that is away, null while none may be
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record DiskPoolPageView(@Nullable Microcopy unknown, @Nullable PoolAlert alert, @Nullable Microcopy state,
                               @Nullable Microcopy protects, @Nullable Microcopy waiting, @Nullable PoolFacts facts,
                               @Nullable Microcopy onTwoDrives, @Nullable Microcopy inNoFolder,
                               @NonNull List<PoolDrive> drives,
                               @Nullable PoolOpenWithout openWithout) {

    /**
     * The alert at the page's top.
     *
     * @param success whether it says something went well (a drive back), else a warning
     * @param title   its title, null for an alert of lines only
     * @param lines   its sentences, the words to act on stressed
     */
    @HawkeyeClass
    public record PoolAlert(boolean success, @Nullable Microcopy title, @NonNull List<DrawnSentence> lines) {
    }

    /**
     * Its room, its folders and their users.
     *
     * @param percent the share of the room its files take, 0 to 100
     * @param used    its files of its room, in words
     * @param folders its shared folders, each opening its page
     * @param usedBy  how many apps its folders are given to
     */
    @HawkeyeClass
    public record PoolFacts(int percent, @NonNull Microcopy used, @NonNull List<PoolLink> folders,
                            @NonNull Microcopy usedBy) {
    }

    /** A record's name opening its page. */
    @HawkeyeClass
    public record PoolLink(@NonNull String name, @NonNull String href) {
    }

    /**
     * One drive's row.
     *
     * @param label   its filesystem's label, null for none
     * @param checked when its files were last checked, null for never
     * @param away    its mark while it is not there, null while it is
     */
    @HawkeyeClass
    public record PoolDrive(@NonNull String serial, @NonNull String bay, @NonNull Microcopy size,
                            @Nullable String label, @NonNull Microcopy files, @Nullable Microcopy checked,
                            @Nullable Microcopy away) {
    }

    /**
     * "Open without it": the button and the dialog it opens.
     *
     * @param title  the dialog's title, naming the pool and the drive
     * @param drive  the drive's bay, size and serial under it
     * @param gone   what the apps then find
     * @param back   what happens once the drive is back
     * @param form   the operation's own form, refused input included
     * @param cancel where Cancel goes back to: the pool's page
     */
    @HawkeyeClass
    public record PoolOpenWithout(@NonNull Microcopy title, @NonNull DrawnSentence drive, @NonNull Microcopy gone,
                              @NonNull Microcopy back, @NonNull PageFormState form, @NonNull String cancel) {
    }
}
