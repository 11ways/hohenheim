package be.elevenways.hohenheim.server.security;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The network cards of this host, through which all outside traffic comes in.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class Uplinks {

    private static final Path INTERFACES = Path.of("/sys/class/net");

    /** The names nft takes without quotes, which the privileged helper lets no ruleset carry. */
    private static final Pattern PLAIN = Pattern.compile("[A-Za-z][A-Za-z0-9_.-]{0,14}");

    private Uplinks() {
    }

    /** @return the interfaces with a device behind them, which no bridge, tunnel or guest's port has, sorted */
    static @NonNull List<String> names() {
        try (Stream<Path> interfaces = Files.list(INTERFACES)) {
            return interfaces.filter(card -> Files.exists(card.resolve("device")))
                .map(card -> card.getFileName().toString()).filter(name -> PLAIN.matcher(name).matches())
                .sorted().toList();
        } catch (IOException unreadable) {
            return List.of();
        }
    }
}
