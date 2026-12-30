package be.elevenways.hohenheim.server.security;

import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.diagnostic.AtomicFiles;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * What the kernel stopped of one rule.
 *
 * @param since    from when on it is counted
 * @param packets  how many packets, over restarts of this server and of the machine
 * @param readings what each chain's counters said when it was last read; they begin at nothing with every rule
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record StoppedPackets(@NonNull Instant since, long packets, @NonNull Map<String, Long> readings) {

    /**
     * AIDEV-NOTE: chain by chain, or the packets of a card that was taken out would be counted a second time.
     *
     * @param before the count so far, null for none
     */
    static @NonNull StoppedPackets after(@Nullable StoppedPackets before, @NonNull Map<String, Long> now) {
        if (before == null) {
            return new StoppedPackets(Now.instant(), 0, now);
        }
        long more = 0;
        Map<String, Long> read = new LinkedHashMap<>(before.readings);
        for (Map.Entry<String, Long> chain : now.entrySet()) {
            long was = Objects.requireNonNullElse(read.put(chain.getKey(), chain.getValue()), 0L);
            more += chain.getValue() >= was ? chain.getValue() - was : chain.getValue();
        }
        return new StoppedPackets(before.since, before.packets + more, read);
    }

    /** @return the same count, its rules about to be made anew */
    @NonNull StoppedPackets restarted() {
        return new StoppedPackets(this.since, this.packets, Map.of());
    }

    void keep(@NonNull Path file) throws IOException {
        StringBuilder text = new StringBuilder().append(this.since).append(' ').append(this.packets).append('\n');
        this.readings.forEach((chain, reading) -> text.append(chain).append(' ').append(reading).append('\n'));
        Files.createDirectories(file.toAbsolutePath().getParent());
        AtomicFiles.writeString(file, text.toString());
    }

    /**
     * @return the count a file keeps, null for no file
     * @throws IllegalArgumentException for a file that holds no count
     */
    static @Nullable StoppedPackets kept(@NonNull Path file) throws IOException {
        if (!Files.exists(file)) {
            return null;
        }
        String[] parts = Files.readString(file).strip().split("\\s+");
        if (parts.length < 2 || parts.length % 2 != 0) {
            throw new IllegalArgumentException("not a count: " + file);
        }
        Map<String, Long> readings = new LinkedHashMap<>();
        for (int i = 2; i < parts.length; i += 2) {
            readings.put(parts[i], Long.parseLong(parts[i + 1]));
        }
        return new StoppedPackets(Instant.parse(parts[0]), Long.parseLong(parts[1]), readings);
    }
}
