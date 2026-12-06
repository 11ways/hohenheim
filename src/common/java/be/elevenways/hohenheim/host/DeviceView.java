package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * One device of a server as its page draws it, every word already in the reader's language.
 *
 * @param kind     what it is (a graphics card with its sound output, a network card)
 * @param model    its model as the hardware reports it
 * @param place    where it is: its slot, its USB bus and number
 * @param holder   who holds it when no app does: the server itself and why, or free; for the card the server draws
 *                 its own screen on, the words before its screen's link (after the apps while they hold it); else
 *                 empty while apps hold it
 * @param apps     the apps that hold it, each a link to it
 * @param together what follows the apps where the server uses it beside them ("together with Lambik"), null for none
 * @param quiet    whether it recedes: the server keeps it and no app holds it
 * @param free     whether nothing holds it, said quietly
 * @param mark     the state of a held device the server no longer lists (not plugged in, gone), null for none
 * @param detail   since when and what that means for its app, the line under it; null for none
 * @param screen   for the card the server draws its own screen on, once its helper read that screen: a link to where
 *                 it is chosen, named by what it shows or by why it is dark; null for every other device
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record DeviceView(String kind, String model, String place, String holder, List<DeviceApp> apps,
                         @Nullable String together, boolean quiet, boolean free, @Nullable String mark,
                         @Nullable String detail, @Nullable DeviceApp screen) {
}
