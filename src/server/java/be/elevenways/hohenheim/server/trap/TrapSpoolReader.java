package be.elevenways.hohenheim.server.trap;

import be.elevenways.protoblast.common.dry.Dry;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Reads the trap's spool from where the last reading stopped, for the Hohenheim of the same server.
 *
 * AIDEV-NOTE: the folder belongs to the trap's own user, the one process here an attacker talks to, so nothing in it
 * is trusted: only plain files by the spool's own names are opened (never through a link), a line has a longest
 * length, and what cannot be read is counted, never skipped in silence.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class TrapSpoolReader {

    /** The longest line read; the trap's own longest is 64 KiB of text, each byte escaped at worst, and its answer. */
    private static final int LONGEST_LINE = 1024 * 1024;

    private TrapSpoolReader() {
    }

    /** Where a reading stopped: in which file, after how many of its bytes. */
    public record Position(@NonNull String file, long offset) {
    }

    /** One thing that happened, when, in which session and from which address. */
    public record Entry(@NonNull Instant at, @NonNull String session, @NonNull String address,
                        @NonNull TrapEvent event) {
    }

    /**
     * What one reading found.
     *
     * @param unreadable lines that are not of this format or of a kind this build does not know
     * @param lost       whether the file the last reading stopped in is gone: what came after it there was never read
     * @param next       where the next reading starts, null while there is no spool file
     * @param more       whether there is more to read already
     */
    public record Page(@NonNull List<Entry> entries, int unreadable, boolean lost, @Nullable Position next,
                       boolean more) {
    }

    /** @param after where the last reading stopped, null to start at the oldest; {@code most} lines at once */
    public static @NonNull Page read(@NonNull Path folder, @Nullable Position after, int most) throws IOException {
        List<Path> files = TrapSpool.files(folder);
        files.removeIf(file -> !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
            || (after != null && name(file).compareTo(after.file()) < 0));
        boolean lost = after != null && (files.isEmpty() || !name(files.getFirst()).equals(after.file()));
        List<Entry> entries = new ArrayList<>();
        Dry dry = new Dry();
        int unreadable = 0;
        int lines = 0;
        Position next = after;
        for (Path file : files) {
            long offset = after != null && name(file).equals(after.file()) ? after.offset() : 0;
            try (InputStream in = new BufferedInputStream(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS))) {
                in.skipNBytes(Math.min(offset, Files.size(file)));
                while (true) {
                    next = new Position(name(file), offset);
                    if (lines == most) {
                        return new Page(entries, unreadable, lost, next, true);
                    }
                    ByteArrayOutputStream line = new ByteArrayOutputStream();
                    long length = readLine(in, line);
                    if (length == 0) {
                        break;
                    }
                    offset += length;
                    lines++;
                    Entry entry = length > LONGEST_LINE ? null : entry(dry, line.toString(StandardCharsets.UTF_8));
                    if (entry == null) {
                        unreadable++;
                    } else {
                        entries.add(entry);
                    }
                }
            }
        }
        return new Page(entries, unreadable, lost, next, false);
    }

    private static @NonNull String name(@NonNull Path file) {
        return file.getFileName().toString();
    }

    /** @return the bytes of the next whole line with its line feed, 0 when there is none yet */
    private static long readLine(@NonNull InputStream in, @NonNull ByteArrayOutputStream line) throws IOException {
        long length = 0;
        int next;
        while ((next = in.read()) >= 0) {
            length++;
            if (next == '\n') {
                return length;
            }
            if (length <= LONGEST_LINE) {
                line.write(next);
            }
        }
        return 0;
    }

    private static @Nullable Entry entry(@NonNull Dry dry, @NonNull String line) {
        try {
            if (!(dry.parseJsonTree(line, LONGEST_LINE) instanceof Map<?, ?> fields)
                    || TrapEvent.number(fields, "v") != TrapEvent.VERSION) {
                return null;
            }
            TrapEvent event = TrapEvent.read(TrapEvent.text(fields, "kind"), fields);
            return event == null ? null : new Entry(Instant.parse(TrapEvent.text(fields, "at")),
                TrapEvent.text(fields, "session"), TrapEvent.text(fields, "address"), event);
        } catch (IllegalArgumentException | IllegalStateException | DateTimeParseException unreadable) {
            return null;
        }
    }
}
