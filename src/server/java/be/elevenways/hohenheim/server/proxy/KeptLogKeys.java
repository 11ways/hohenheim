package be.elevenways.hohenheim.server.proxy;

import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.diagnostic.AtomicFiles;
import be.elevenways.zenit.server.security.SignedPathTokens;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Hides the keys that stand in the access log's kept files from before the log hid them, once.
 *
 * AIDEV-NOTE: the lines are judged as the log judges a new one ({@link SignedPathTokens#redactAnyPath}), so the kept
 * days and the new lines read alike. A file beside the log says it was done; it is written only once every file was
 * read and rewritten, so a file that could not be is tried again at the next start. Every word with a query in it is
 * judged, not the fields of a line that reads back, so a torn line or an older format keeps no key either.
 *
 * @author Jelle De Loecker
 * @since  0.14.0
 */
final class KeptLogKeys {

    /** What follows the log's name in the name of the file that says its kept files were done. */
    static final String DONE = ".keys-hidden";

    private KeptLogKeys() {
    }

    /** @return whether the kept files of this log were done */
    static boolean isDone(@NonNull Path live) {
        return Files.exists(doneOf(live));
    }

    private static @NonNull Path doneOf(@NonNull Path live) {
        return live.resolveSibling(live.getFileName() + DONE);
    }

    /**
     * Hides the keys in every rotated file of the log, whoever rotated it, and notes that it was done.
     *
     * @param live the log's live file, whose own lines the caller put aside
     */
    static void hide(@NonNull Path live) {
        Path done = doneOf(live);
        Set<Path> files = new LinkedHashSet<>();
        for (RotatedLogs.Day day : RotatedLogs.days(live)) {
            files.add(day.path().toAbsolutePath());
        }
        Path folder = live.toAbsolutePath().getParent();
        for (Matcher copy : RotatedLogs.beside(live, OutsideRotation.COPY)) {
            files.add(folder.resolve(copy.group()));
        }
        boolean all = true;
        for (Path file : files) {
            try {
                hideIn(file);
            } catch (IOException failed) {
                all = false;
                // The file's name only: its lines are visitors' data and never reach a log.
                Blast.log("The keys in the kept log", file.getFileName(), "could not be hidden; tried again at the "
                    + "next start:", failed.getClass().getName());
            }
        }
        if (all) {
            try {
                Files.createDirectories(folder);
                AtomicFiles.writeString(done, "The keys in the kept files of this log are hidden.\n");
            } catch (IOException failed) {
                Blast.log("Hiding the keys in the kept logs could not be noted as done:", failed);
            }
        }
    }

    /**
     * @return the line with every key in its addresses hidden: each word of it holding a query is judged as an
     *         address, where a word ends at white space or a quote LogFile did not escape
     */
    static @NonNull String hidden(@NonNull String line) {
        if (line.indexOf('?') < 0) {
            return line;
        }
        StringBuilder shown = new StringBuilder(line.length());
        int start = 0;
        for (int i = 0; i <= line.length(); i++) {
            char c = i < line.length() ? line.charAt(i) : ' ';
            if (c == '\\') {
                i++;
            } else if (c == '"' || Character.isWhitespace(c)) {
                shown.append(hiddenWord(line.substring(start, i)));
                if (i < line.length()) {
                    shown.append(c);
                }
                start = i + 1;
            }
        }
        // A torn line can end in the middle of an escape, past which the loop went.
        return start < line.length() ? shown.append(hiddenWord(line.substring(start))).toString() : shown.toString();
    }

    private static @NonNull String hiddenWord(@NonNull String word) {
        return word.indexOf('?') < 0 ? word : SignedPathTokens.redactAnyPath(word);
    }

    /** Rewrites one file in one step, compressed when it was; one that holds no key is left as it is. */
    private static void hideIn(@NonNull Path file) throws IOException {
        boolean compressed = file.getFileName().toString().endsWith(".gz");
        AtomicFiles.discardStaged(file);
        try (AtomicFiles.Staged staged = AtomicFiles.stage(file)) {
            FileTime written = Files.getLastModifiedTime(file);
            boolean changed = false;
            // Every byte passes as it is (RotatedLogs.split), whatever a line holds.
            try (InputStream raw = Files.newInputStream(file);
                 BufferedReader in = new BufferedReader(new InputStreamReader(
                     compressed ? new GZIPInputStream(raw) : raw, StandardCharsets.ISO_8859_1));
                 OutputStream to = Files.newOutputStream(staged.path());
                 BufferedWriter out = new BufferedWriter(new OutputStreamWriter(
                     compressed ? new GZIPOutputStream(to) : to, StandardCharsets.ISO_8859_1))) {
                for (String line = in.readLine(); line != null; line = in.readLine()) {
                    String shown = hidden(line);
                    changed |= !shown.equals(line);
                    out.write(shown);
                    out.write('\n');
                }
            }
            if (changed) {
                Files.setLastModifiedTime(staged.path(), written);
                staged.commitDurably();
            }
        } catch (NoSuchFileException gone) {
            // The keeping period or another rotation took it meanwhile: it keeps no key.
        }
    }
}
