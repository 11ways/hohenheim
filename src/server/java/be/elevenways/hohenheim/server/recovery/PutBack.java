package be.elevenways.hohenheim.server.recovery;

import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.server.backup.FoundBackups;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * That this Hohenheim was put back from a recovery archive, until it looked through every storage it knows for the
 * backups made after that archive ({@link FoundBackups}).
 *
 * AIDEV-NOTE: a file beside the keyring, written by the restore, never a mark in the database: the restore replaces the
 * database by the one in the archive, whose own schema may be older than this program's.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class PutBack {

    private static final String FILE = "put-back-from-recovery-archive";

    private PutBack() {
    }

    /**
     * @param madeAt when the archive was made; null when its file does not say
     * @param since  when it was put back
     */
    public record Mark(@Nullable Instant madeAt, @NonNull Instant since) {
    }

    /** Remembers that an archive was put back just now: what its restore does last. */
    public static void mark(@NonNull String madeAt) throws IOException {
        Files.writeString(file(), madeAt + "\n" + Now.instant() + "\n");
    }

    /** @return the mark while a storage still waits to be looked through, null otherwise */
    public static @Nullable Mark standing() {
        List<String> lines;
        try {
            if (!Files.isRegularFile(file())) {
                return null;
            }
            lines = Files.readAllLines(file());
        } catch (IOException unread) {
            Blast.log("RECOVERY: whether this Hohenheim was put back could not be read -", unread.getMessage());
            return null;
        }
        Instant since = lines.size() < 2 ? null : instant(lines.get(1));
        return new Mark(lines.isEmpty() ? null : instant(lines.get(0)), since == null ? Instant.EPOCH : since);
    }

    /** @return the storages not looked through since this Hohenheim was put back, in their own order */
    public static @NonNull List<Row> waiting(@NonNull Mark mark) {
        List<Row> waiting = new ArrayList<>();
        for (Row storage : Models.get(BackupTargetModel.class).find().noCache()
                .orderBy(BackupTargetModel.ID, SortOrder.ASC).all()) {
            FoundBackups.Looked looked = FoundBackups.Looked.of(storage);
            if (looked == null || looked.at().isBefore(mark.since())) {
                waiting.add(storage);
            }
        }
        return waiting;
    }

    /**
     * Looks through every storage that waits; one that does not answer keeps the mark standing, so it is looked
     * through once it does. Does nothing for a Hohenheim that was not put back.
     */
    public static void look(@NonNull BooleanSupplier stop) {
        Mark mark = standing();
        if (mark == null) {
            return;
        }
        boolean all = true;
        for (Row storage : waiting(mark)) {
            if (stop.getAsBoolean()) {
                return;
            }
            try {
                all &= FoundBackups.look(storage, part -> { }, stop) != null;
            } catch (IOException | RuntimeException unread) {
                all = false;
                Blast.log("RECOVERY: storage", String.valueOf((Object) storage.get(BackupTargetModel.NAME)),
                    "could not be looked through yet -", HohenheimViolations.reasonOf(unread));
            }
        }
        if (all) {
            try {
                Files.deleteIfExists(file());
                Blast.log("RECOVERY: every storage was looked through for backups made after the recovery archive");
            } catch (IOException kept) {
                Blast.log("RECOVERY: the mark of this Hohenheim's restore could not be removed -", kept.getMessage());
            }
        }
    }

    private static @Nullable Instant instant(@NonNull String text) {
        try {
            return Instant.parse(text.trim());
        } catch (DateTimeException other) {
            return null;
        }
    }

    private static @NonNull Path file() {
        return ControlPlaneBackups.keyringFile().resolveSibling(FILE);
    }
}
