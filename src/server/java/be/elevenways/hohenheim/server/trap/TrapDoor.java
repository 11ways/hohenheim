package be.elevenways.hohenheim.server.trap;

import be.elevenways.protoblast.common.net.IpRangeSet;
import be.elevenways.protoblast.common.net.IpRanges;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * What Hohenheim tells the trap before each start, as the lines of one small file: the port it listens on and the
 * addresses that are ours, which it takes no connection from.
 *
 * AIDEV-NOTE: {@code --ssh-trap-door} prints this text, the door program tools/install-host.sh writes keeps it, and
 * the trap reads it. The first and last line are fixed, so a cut or foreign text is refused and the trap does not
 * start.
 *
 * @param port the TCP port the trap listens on
 * @param own  the ranges of addresses that are ours, as CIDR text
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record TrapDoor(int port, @NonNull List<String> own) {

    /** The first line, with the version of this text. */
    public static final String FIRST = "trap-door 1";

    /** The last line. */
    public static final String LAST = "end";

    private static final String PORT = "port ";
    private static final String OWN = "own ";

    public TrapDoor {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("a trap's port is 1..65535: " + port);
        }
        own = List.copyOf(own);
    }

    /** @return the lines of the file, first to last */
    public @NonNull List<String> lines() {
        List<String> lines = new ArrayList<>();
        lines.add(FIRST);
        lines.add(PORT + this.port);
        this.own.forEach(range -> lines.add(OWN + range));
        lines.add(LAST);
        return lines;
    }

    /** @throws IOException when the file is not one whole text of this version */
    static @NonNull TrapDoor read(@NonNull Path file) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.US_ASCII);
        if (lines.size() < 3 || !lines.getFirst().equals(FIRST) || !lines.getLast().equals(LAST)
                || !lines.get(1).startsWith(PORT)) {
            throw new IOException("the trap's door file is not whole or of another version");
        }
        List<String> own = new ArrayList<>();
        for (String line : lines.subList(2, lines.size() - 1)) {
            if (!line.startsWith(OWN)) {
                throw new IOException("the trap's door file holds a line this version does not know");
            }
            own.add(line.substring(OWN.length()));
        }
        try {
            TrapDoor door = new TrapDoor(Integer.parseInt(lines.get(1).substring(PORT.length())), own);
            door.ranges();
            return door;
        } catch (IllegalArgumentException unreadable) {
            throw new IOException("the trap's door file holds an unreadable port or range", unreadable);
        }
    }

    /** @throws IllegalArgumentException for a range that is none */
    @NonNull IpRangeSet ranges() {
        List<IpRanges.Range> ranges = new ArrayList<>();
        for (String range : this.own) {
            int slash = range.indexOf('/');
            if (slash < 0) {
                throw new IllegalArgumentException("not a range: " + range);
            }
            ranges.add(IpRanges.Range.of(range.substring(0, slash), Integer.parseInt(range.substring(slash + 1))));
        }
        return IpRangeSet.of(ranges);
    }
}
