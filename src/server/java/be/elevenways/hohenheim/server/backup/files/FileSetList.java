package be.elevenways.hohenheim.server.backup.files;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.protoblast.common.dry.Dry;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * The list of one backup of a file set: every file by its path, with the object that holds it. One JSON object per
 * line, the first saying the format and how many files follow, so a list of hundreds of thousands of files is written
 * and read as a stream.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class FileSetList {

    private static final int FORMAT = 1;

    /**
     * One file as a backup holds it, or a folder with its owner and mode ({@link FileSource.Found#folder}).
     *
     * @param modified when the file was changed last, as its folder said when it was read
     * @param sha256   the digest of the plain file, empty for a folder
     * @param object   the name of the object holding it, sealed; empty for a folder
     * @param stored   that object's size
     * @param access   {@link FileSource.Found#access}
     */
    public record Entry(@NonNull String path, long size, @NonNull Instant modified, @NonNull String sha256,
                        @NonNull String object, long stored, @Nullable String access) {

        /** @return whether it is a folder, which no object holds */
        public boolean folder() {
            return this.path.endsWith("/");
        }

        /** @return the entry of a folder found */
        static @NonNull Entry ofFolder(FileSource.@NonNull Found folder) {
            return new Entry(folder.path(), 0, folder.modified(), "", "", 0, folder.access());
        }

        /** @return this entry for the same bytes found at a path, with the time, owner and mode found there */
        @NonNull Entry foundAs(FileSource.@NonNull Found file) {
            if (this.path.equals(file.path()) && this.stillIs(file) && Objects.equals(this.access, file.access())) {
                // The most of every night's files: no second copy of each beside the list before.
                return this;
            }
            return new Entry(file.path(), file.size(), file.modified(), this.sha256, this.object, this.stored,
                file.access());
        }

        /** @return whether the folder's file is still the one this entry holds, by its size and its time */
        boolean stillIs(FileSource.@NonNull Found found) {
            return this.size == found.size() && this.modified.equals(found.modified());
        }

        @NonNull String line() {
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("path", this.path);
            values.put("size", String.valueOf(this.size));
            values.put("modified", this.modified.toString());
            values.put("sha256", this.sha256);
            values.put("object", this.object);
            values.put("stored", String.valueOf(this.stored));
            if (this.access != null) values.put("access", this.access);
            return new Dry().stringifyJsonTree(values) + "\n";
        }

        static @NonNull Entry of(@NonNull String line) throws IOException {
            try {
                Map<String, Object> values = RawValues.map(new Dry().parse(line));
                Object access = values.get("access");
                return new Entry(text(values, "path"), Long.parseLong(text(values, "size")),
                    Instant.parse(text(values, "modified")), text(values, "sha256"), text(values, "object"),
                    Long.parseLong(text(values, "stored")), access == null ? null : String.valueOf(access));
            } catch (DateTimeParseException | NumberFormatException | NullPointerException unreadable) {
                throw new IOException("A line of the list of files is unreadable", unreadable);
            }
        }

        private static @NonNull String text(@NonNull Map<String, Object> values, @NonNull String key) {
            return String.valueOf(Objects.requireNonNull(values.get(key), key));
        }
    }

    private FileSetList() {
    }

    static void write(@NonNull Collection<Entry> entries, @NonNull OutputStream out) throws IOException {
        Map<String, Object> head = new LinkedHashMap<>();
        head.put("format", FORMAT);
        head.put("files", entries.size());
        out.write((new Dry().stringifyJsonTree(head) + "\n").getBytes(StandardCharsets.UTF_8));
        for (Entry entry : entries) {
            out.write(entry.line().getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * @return the files of the list by their paths
     * @throws IOException when it could not be read whole, or is of a format this build does not know
     */
    static @NonNull Map<String, Entry> read(@NonNull InputStream in) throws IOException {
        BufferedReader lines = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        String first = lines.readLine();
        Map<String, Object> head = first == null ? Map.of() : RawValues.map(new Dry().parse(first));
        Integer format = RawValues.parsedInt(head.get("format"));
        Integer files = RawValues.parsedInt(head.get("files"));
        if (format == null || format != FORMAT || files == null) {
            throw new IOException("The list of files has a format this Hohenheim does not know");
        }
        Map<String, Entry> entries = new LinkedHashMap<>();
        for (String line = lines.readLine(); line != null; line = lines.readLine()) {
            Entry entry = Entry.of(line);
            entries.put(entry.path(), entry);
        }
        if (entries.size() != files) {
            throw new IOException("The list of files names " + entries.size() + " files where it says " + files);
        }
        return entries;
    }
}
