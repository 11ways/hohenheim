package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;

/**
 * One device of a server as its page draws it, every word already in the reader's language.
 *
 * @param kind   what it is (a graphics card with its sound output, a network card)
 * @param model  its model as the hardware reports it
 * @param place  where it is: its slot, its USB bus and number
 * @param holder who holds it: the apps, the server itself and why, or free
 * @param quiet  whether it recedes: the server keeps it and no app holds it
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record DeviceView(String kind, String model, String place, String holder, boolean quiet) {
}
