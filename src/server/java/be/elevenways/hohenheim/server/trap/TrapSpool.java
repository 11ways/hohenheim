package be.elevenways.hohenheim.server.trap;

import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.protoblast.common.time.Now;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * What happened at the trap, one JSON object a line in files of the trap's own folder, which only the trap writes and
 * Hohenheim reads ({@link TrapSpoolReader}): {@code {"v":1,"at":"...","session":"...","address":"...","kind":"line",
 * ...}} with the kind's own fields ({@link TrapEvent}).
 *
 * AIDEV-NOTE: a line is plain ASCII with every other character escaped, control characters included, so what an
 * attacker typed cannot speak to the terminal of somebody who looks at the file. The folder never holds more than
 * its limit: the oldest file goes before a line that would pass it is written, and a file goes when its first line
 * is as old as anything is kept.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class TrapSpool implements Closeable {

    static final String PREFIX = "trap-";
    static final String SUFFIX = ".jsonl";

    /** The digits of the milliseconds a file is named by, so names sort as their files' ages do. */
    private static final int DIGITS = 15;

    /** How long one file is written to: Hohenheim removes a file it read whole once another was begun. */
    private static final Duration AN_HOUR = Duration.ofHours(1);

    /** A file of the folder. */
    private record Segment(@NonNull Path file, long since, long bytes) {
    }

    private final Path folder;
    private final TrapLimits limits;
    private final Dry dry = new Dry();
    /** The files before the open one, oldest first. */
    private final Deque<Segment> closed = new ArrayDeque<>();
    private long closedBytes;
    private @Nullable OutputStream open;
    private @Nullable Path openFile;
    private long openSince;
    private long openBytes;

    TrapSpool(@NonNull Path folder, @NonNull TrapLimits limits) throws IOException {
        this.folder = folder;
        this.limits = limits;
        for (Path file : files(folder)) {
            Segment segment = new Segment(file, since(file), Files.size(file));
            this.closed.add(segment);
            this.closedBytes += segment.bytes();
        }
        this.forget();
    }

    /** @return the spool's files, oldest first */
    static @NonNull List<Path> files(@NonNull Path folder) throws IOException {
        try (Stream<Path> found = Files.list(folder)) {
            return new ArrayList<>(found.filter(file -> since(file) >= 0).sorted().toList());
        }
    }

    /** @return the moment a spool file began, by its name; -1 for a file that is none */
    private static long since(@NonNull Path file) {
        String name = file.getFileName().toString();
        if (name.length() != PREFIX.length() + DIGITS + SUFFIX.length() || !name.startsWith(PREFIX)
                || !name.endsWith(SUFFIX)) {
            return -1;
        }
        long since = 0;
        for (int i = PREFIX.length(); i < PREFIX.length() + DIGITS; i++) {
            char digit = name.charAt(i);
            if (digit < '0' || digit > '9') {
                return -1;
            }
            since = since * 10 + (digit - '0');
        }
        return since;
    }

    /** @throws IOException when the line is not kept: whoever it is about must not go on */
    synchronized void write(@NonNull String session, @NonNull String address, @NonNull TrapEvent event)
            throws IOException {
        Instant now = Now.instant();
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("v", TrapEvent.VERSION);
        line.put("at", Now.instantText(now));
        line.put("session", session);
        line.put("address", address);
        line.put("kind", event.kind());
        line.putAll(event.fields());
        byte[] bytes = ascii(this.dry.toJson(line)).getBytes(StandardCharsets.US_ASCII);

        long millis = now.toEpochMilli();
        if (this.open != null && (this.openBytes + bytes.length > this.limits.segmentBytes()
                || millis - this.openSince >= AN_HOUR.toMillis())) {
            this.closeSegment();
        }
        this.forget();
        while (this.closedBytes + this.openBytes + bytes.length > this.limits.spoolBytes() && !this.closed.isEmpty()) {
            this.dropOldest();
        }
        if (this.closedBytes + this.openBytes + bytes.length > this.limits.spoolBytes()) {
            throw new IOException("the trap's spool has no room for this line");
        }
        OutputStream out = this.open;
        if (out == null) {
            out = this.openSegment(millis);
        }
        this.openBytes += bytes.length;
        out.write(bytes);
        out.flush();
    }

    /** Lets go of what is older than anything is kept. */
    synchronized void forget() throws IOException {
        long oldest = Now.millis() - this.limits.kept().toMillis();
        if (this.open != null && this.openSince < oldest) {
            this.closeSegment();
        }
        while (!this.closed.isEmpty() && this.closed.peekFirst().since() < oldest) {
            this.dropOldest();
        }
    }

    private void dropOldest() throws IOException {
        Segment oldest = this.closed.peekFirst();
        Files.deleteIfExists(oldest.file());
        this.closed.removeFirst();
        this.closedBytes -= oldest.bytes();
    }

    private @NonNull OutputStream openSegment(long millis) throws IOException {
        long since = this.closed.isEmpty() ? millis : Math.max(millis, this.closed.peekLast().since() + 1);
        String digits = Long.toString(since);
        Path file = this.folder.resolve(PREFIX + "0".repeat(DIGITS - digits.length()) + digits + SUFFIX);
        OutputStream out = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        this.open = out;
        this.openFile = file;
        this.openSince = since;
        this.openBytes = 0;
        return out;
    }

    private void closeSegment() throws IOException {
        OutputStream out = this.open;
        Path file = this.openFile;
        if (out == null || file == null) {
            return;
        }
        this.open = null;
        this.openFile = null;
        this.closed.addLast(new Segment(file, this.openSince, this.openBytes));
        this.closedBytes += this.openBytes;
        this.openBytes = 0;
        out.close();
    }

    @Override
    public synchronized void close() throws IOException {
        this.closeSegment();
    }

    /**
     * @param json one line of JSON, where a character outside ASCII stands only inside a string
     * @return the same JSON in printable ASCII, a line feed at its end
     */
    private static @NonNull String ascii(@NonNull String json) {
        StringBuilder text = new StringBuilder(json.length() + 1);
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c >= 0x20 && c < 0x7f) {
                text.append(c);
            } else {
                text.append("\\u");
                for (int shift = 12; shift >= 0; shift -= 4) {
                    text.append(Character.forDigit((c >> shift) & 0xF, 16));
                }
            }
        }
        return text.append('\n').toString();
    }
}
