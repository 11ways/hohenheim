package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.instance.DeviceType;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * One device of the server given to an app, as a driver writes it: what the server's read knows of it.
 *
 * @param type      its kind
 * @param addresses a card's PCI addresses, its first function first (a graphics card's sound output after it); empty
 *                  for any other kind
 * @param vendorId  a USB device's maker id (four hex digits), null for any other kind
 * @param productId a USB device's product id, null for any other kind
 * @param serial    a USB device's serial, null where it reports none
 * @param path      a whole drive's or a device file's path on the server, null for any other kind
 * @param shared    whether the app holds it beside the server and other apps (a graphics card in a container)
 * @param doors     the device files given beside a shared graphics card so its maker's programs compute on it, by their
 *                  path on the server; empty for a card that does not compute and for any other kind
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record GivenDevice(@NonNull DeviceType type, @NonNull List<String> addresses, @Nullable String vendorId,
                          @Nullable String productId, @Nullable String serial, @Nullable String path, boolean shared,
                          @NonNull List<String> doors) {

    public GivenDevice {
        addresses = List.copyOf(addresses);
        doors = List.copyOf(doors);
    }
}
