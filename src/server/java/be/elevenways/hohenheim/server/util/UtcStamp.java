package be.elevenways.hohenheim.server.util;

import be.elevenways.protoblast.common.time.Now;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * THE {@code yyyyMMdd-HHmmss} UTC stamp that names backups, snapshots, captures and migration artifacts.
 *
 * @author Jelle De Loecker <jelle@elevenways.be>
 * @since 0.1.0
 */
public final class UtcStamp {

    private static final DateTimeFormatter FORMAT =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    private UtcStamp() {
    }

    /** @return the current instant ({@link Now}) as a stamp */
    public static @NonNull String now() {
        return FORMAT.format(Now.instant());
    }

    /** @return whether {@code text} is a stamp as {@link #now} writes one */
    public static boolean is(@NonNull String text) {
        return at(text) != null;
    }

    /** @return the instant a stamp says, null when {@code text} is none */
    public static @Nullable Instant at(@NonNull String text) {
        try {
            return FORMAT.parse(text, Instant::from);
        } catch (DateTimeException other) {
            return null;
        }
    }

    /** The stamp a Borg archive's name carries, {@code yyyyMMdd'T'HHmmss'Z'} in UTC (design BG0 2c). */
    private static final DateTimeFormatter ARCHIVE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
        .withZone(ZoneOffset.UTC);

    /** @return the instant as a Borg archive's name carries it */
    public static @NonNull String archive(@NonNull Instant at) {
        return ARCHIVE.format(at);
    }

    /**
     * The stamp a path put back from a backup carries in its name, {@code dd-MM-yyyy-HHmm} in the zone given (board
     * FO144 4e: {@code playerdata-before-03-12-2026-1407}), as does a backup's directory downloaded as a tar.
     */
    private static final DateTimeFormatter BESIDE = DateTimeFormatter.ofPattern("dd-MM-yyyy-HHmm");

    /** @return the instant as a name beside a restored path carries it, read in {@code zone} */
    public static @NonNull String beside(@NonNull Instant at, @NonNull ZoneId zone) {
        return BESIDE.format(at.atZone(zone));
    }
}
