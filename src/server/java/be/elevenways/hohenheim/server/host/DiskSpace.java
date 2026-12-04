package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.value.Percent;
import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * One filesystem's size and what is still free on it, in bytes.
 *
 * @param totalBytes the filesystem's size
 * @param freeBytes  what an unprivileged writer may still use, never more than the size
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record DiskSpace(long totalBytes, long freeBytes) {

    public DiskSpace {
        if (totalBytes <= 0 || freeBytes < 0 || freeBytes > totalBytes) {
            throw new IllegalArgumentException("Not a filesystem's space: " + freeBytes + " free of " + totalBytes);
        }
    }

    /** @return the bytes in use */
    public long usedBytes() {
        return this.totalBytes - this.freeBytes;
    }

    /** @return how full it is */
    public @NonNull DiskFill fill() {
        return DiskFill.of(usedBytes(), this.totalBytes);
    }

    /** @return the share in use, rounded to a whole percent */
    public @NonNull Percent percentUsed() {
        return DiskFill.percentUsed(usedBytes(), this.totalBytes);
    }

    /** @return how full it is and how much is free, in the words the dashboard and a disk alert both use */
    public @NonNull Microcopy fillWords() {
        return HohenheimMicrocopy.ATTENTION_DETAIL.of("disk_filling").withArg("percent", percentUsed())
            .withArg("free", this.freeBytes).withArg("total", this.totalBytes);
    }

    /** @return the filesystem holding {@code path}, or its nearest existing parent; null when none answers */
    public static @Nullable FileStore storeOf(@NonNull Path path) {
        for (Path at = path.toAbsolutePath(); at != null; at = at.getParent()) {
            if (Files.exists(at)) {
                try {
                    return Files.getFileStore(at);
                } catch (IOException unreadable) {
                    return null;
                }
            }
        }
        return null;
    }
}
