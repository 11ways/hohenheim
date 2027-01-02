package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * A server's temperatures and fans as its page draws them under its drives (board FO187), every word already in the
 * reader's language.
 *
 * @param summary      the quiet line beside the heading
 * @param temperatures the machine's things, then the drives under their group row
 * @param drivable     whether Hohenheim may set its fans; without, no fans are listed
 * @param fans         each connector a fan turned on
 * @param empty        the fans' closing line of the connectors where nothing ever turned, null for none
 * @param follows      which drive the drives' fans follow now, null where none does
 * @param note         the quiet sentence under the fans: safe when in doubt, and that a row opens; null without fans
 * @param ownFans      the one line of a machine that runs its fans itself, null where Hohenheim may set them
 * @param noBoost      why the Processor's row offers no choice of its boost, null where it does
 * @param cardsGone    the line of the graphics cards a choice names that the machine no longer has, null for none
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record CoolingView(String summary, List<Heat> temperatures, boolean drivable, List<Fan> fans,
                          @Nullable String empty, @Nullable String follows, @Nullable String note,
                          @Nullable String ownFans, @Nullable String noBoost, @Nullable String cardsGone) {

    /**
     * One row of the temperatures.
     *
     * @param now    its degrees, or that it sleeps for a graphics card; empty on the group row and on a drive out of
     *               use
     * @param limit  its own limit, empty where it states none
     * @param mark   "Close to its limit" on a row within 5 degrees of it, null on a quiet one
     * @param group  whether it is the row heading the drives
     * @param quiet  whether it recedes: a drive out of use
     * @param line     the line under the row (the boost the processor's row holds, a card's speed, a drive out of
     *                 use), null for none
     * @param stands   whether that line stands while the row is shut; else it shows only with the row opened
     * @param open     whether the row stands opened: the one the page's address asks
     * @param choice   what opening the row offers (the processor's boost, a card's speed), null for a row that does not
     *                 open
     * @param card     the PCI address of the graphics card it is, null for any other row
     * @param readings each input of a card against its own limit, shown with its row opened; null for none
     */
    @HawkeyeClass
    public record Heat(String name, String now, String limit, @Nullable String mark, boolean group, boolean quiet,
                       @Nullable String line, boolean stands, boolean open, @Nullable FanChoiceView choice,
                       @Nullable String card, @Nullable String readings) {
    }

    /**
     * One fan, by the connector it turns on.
     *
     * @param cools  what it cools, or that its speed was set outside Hohenheim
     * @param mark   "Stands still" on a fan that turned and stopped, null otherwise
     * @param open   whether its row stands open: the one the page's address asks
     * @param choice what opening its row offers, null for a reader who does not manage the server
     */
    @HawkeyeClass
    public record Fan(int connector, String speed, String cools, @Nullable String mark, boolean open,
                      @Nullable FanChoiceView choice) {
    }
}
