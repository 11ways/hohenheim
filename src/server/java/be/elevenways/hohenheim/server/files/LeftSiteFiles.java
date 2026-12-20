package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.storage.StorageAdapter;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * The folders of sites deleted for good that their storage still holds, because the removal of their files failed
 * after the delete committed: kept on this installation's own server ({@link HostModel#LEFT_SITE_FILES}), named on its
 * page and in its read, and removed only by an operator's call.
 *
 * AIDEV-NOTE: a site's folder is named by its number alone (SiteFiles.prefixOf), so a removal is refused while any site
 * row holds that number again, a trashed one too. The databases Hohenheim runs on never hand a number out twice
 * (PostgreSQL's sequence, SQLite's AUTOINCREMENT), but a row written with its own number (an import) can take one.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class LeftSiteFiles {

    /** One writer of the list at a time: a purge's keeping and an operator's removal. */
    private static final Object LOCK = new Object();

    private LeftSiteFiles() {
    }

    /**
     * A folder a deleted site's files still occupy.
     *
     * @param storage  the name of the storage holding it
     * @param folder   the folder, without its trailing slash
     * @param siteId   the number the site had
     * @param at       when its removal failed
     * @param siteName the name the site had
     */
    public record Left(@NonNull String storage, @NonNull String folder, int siteId, @NonNull Instant at,
                       @NonNull String siteName) {
    }

    /** Why a folder stays after a removal of it was asked. */
    enum Refusal {

        /** The folder recorded is not the site's own folder. */
        NOT_ITS_FOLDER("site_files_left_not_its_folder"),

        /** A site row, trashed or not, holds the number again: the folder may hold its files. */
        SITE_AGAIN("site_files_left_site_again"),

        /** This installation knows no storage by the name any more. */
        STORAGE_UNKNOWN("site_files_left_storage_unknown"),

        /** The storage could not be reached or did not remove it; the log has its own words. */
        STORAGE_FAILED("site_files_left_storage_failed"),

        /** The storage still lists something there after the removal. */
        STILL_THERE("site_files_left_still_there");

        private final @NonNull String key;

        Refusal(@NonNull String key) {
            this.key = key;
        }
    }

    /**
     * The folders this installation's own server keeps for deleted sites; none for any other server.
     *
     * AIDEV-NOTE: a server row crosses the link to a master with this column, but the storage names in it are the
     * keeping installation's own: another installation's storage of the same name holds other sites' folders, so only
     * the keeping installation names or removes them.
     *
     * @return the folders in the order they were left
     */
    public static @NonNull List<Left> on(@NonNull Row server) {
        String stored = server.get(HostModel.LEFT_SITE_FILES);
        if (stored == null || !Objects.equals(server.get(HostModel.ID), HostModel.localHostId())) {
            return new ArrayList<>();
        }
        return parsed(stored, new ArrayList<>());
    }

    /**
     * The stored lines read, each one no folder can be read from collected in {@code unread} as it is stored, so a
     * rewrite keeps it rather than forget a folder it may name.
     */
    private static @NonNull List<Left> parsed(@Nullable String stored, @NonNull List<String> unread) {
        List<Left> left = new ArrayList<>();
        if (stored == null) {
            return left;
        }
        for (String line : stored.split("\n")) {
            String[] parts = line.split("\t", 5);
            if (parts.length == 5) {
                try {
                    left.add(new Left(parts[0], parts[1], Integer.parseInt(parts[2]), Instant.parse(parts[3]),
                        parts[4]));
                    continue;
                } catch (NumberFormatException | DateTimeException unreadable) {
                    // Kept below as it is stored.
                }
            }
            Blast.log("SITE FILES: kept an unreadable line of the deleted sites' files as it is:", line);
            unread.add(line);
        }
        return left;
    }

    /**
     * Keeps a deleted site's folder in the storage on this installation's own server, once.
     *
     * @return the server it is kept on
     */
    static @NonNull Row keep(@NonNull String storage, int siteId, @NonNull String siteName) {
        synchronized (LOCK) {
            Row server = HostModel.localHostRow();
            int serverId = server.get(HostModel.ID);
            String folder = SiteFiles.prefixOf(siteId);
            List<String> unread = new ArrayList<>();
            List<Left> left = parsed(fresh(server).get(HostModel.LEFT_SITE_FILES), unread);
            if (left.stream().noneMatch(each -> each.storage().equals(storage) && each.folder().equals(folder))) {
                left.add(new Left(storage, folder, siteId, Now.instant(), siteName.replaceAll("[\t\r\n]", " ")));
                write(serverId, left, unread);
            }
            return server;
        }
    }

    /**
     * Removes every folder the server keeps for deleted sites from its storage and forgets each one established gone;
     * a folder whose removal is not established stays kept.
     *
     * @return how many were removed
     * @throws Violations {@code site_files_left_refused} naming each folder that stays and why, after those removed
     *                    were forgotten
     */
    public static int remove(@NonNull Row server) {
        int serverId = server.get(HostModel.ID);
        if (serverId != HostModel.localHostId()) {
            return 0;
        }
        synchronized (LOCK) {
            List<Left> stays = new ArrayList<>();
            List<Microcopy> refused = new ArrayList<>();
            int removed = 0;
            List<String> unread = new ArrayList<>();
            for (Left each : parsed(fresh(server).get(HostModel.LEFT_SITE_FILES), unread)) {
                Refusal refusal = removeOne(each);
                if (refusal == null) {
                    removed++;
                } else {
                    stays.add(each);
                    refused.add(HohenheimMicrocopy.VIOLATIONS.of("site_files_left_refusal")
                        .withArg("folder", each.folder()).withArg("storage", each.storage())
                        .withArg("reason", HohenheimMicrocopy.VIOLATIONS.of(refusal.key)));
                }
            }
            write(serverId, stays, unread);
            if (!refused.isEmpty()) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("site_files_left_refused")
                    .withArg("count", refused.size()).withArg("left", refused));
            }
            return removed;
        }
    }

    /** @return why the folder stays, null once its removal is established */
    private static @Nullable Refusal removeOne(@NonNull Left left) {
        if (!left.folder().equals(SiteFiles.prefixOf(left.siteId()))) {
            return Refusal.NOT_ITS_FOLDER;
        }
        if (Models.get(SiteModel.class).find().noCache().withTrashed().where(SiteModel.ID.eq(left.siteId()))
                .first() != null) {
            return Refusal.SITE_AGAIN;
        }
        StorageAdapter storage;
        try {
            storage = SiteFiles.storageNamed(left.storage());
        } catch (Violations unknown) {
            return Refusal.STORAGE_UNKNOWN;
        } catch (RuntimeException unmounted) {
            Blast.log("SITE FILES: the storage", left.storage(), "of the folder", left.folder(), "cannot be opened:",
                unmounted.getMessage());
            return Refusal.STORAGE_FAILED;
        }
        try {
            for (String key : storage.list(SiteFiles.keysOf(left.siteId()))) storage.deleteIfExists(key);
            storage.deleteFolder(left.folder());
            if (!storage.list(SiteFiles.keysOf(left.siteId())).isEmpty() || storage.folderExists(left.folder())) {
                return Refusal.STILL_THERE;
            }
        } catch (RuntimeException failed) {
            Blast.log("SITE FILES: the folder", left.folder(), "of deleted site", left.siteName(), "stays in",
                left.storage() + ":", failed.getMessage());
            return Refusal.STORAGE_FAILED;
        }
        Blast.log("SITE FILES: removed the folder", left.folder(), "of deleted site", left.siteName(), "from",
            left.storage());
        return null;
    }

    /** @return the code a tool names the server by, its name for a row that has no code */
    public static @NonNull String codeOf(@NonNull Row server) {
        return Objects.requireNonNullElse(RecordCodes.codeUnjudged(HostModel.MODEL_ID,
            String.valueOf((Object) server.get(HostModel.ID))), String.valueOf((Object) server.get(HostModel.NAME)));
    }

    private static @NonNull Row fresh(@NonNull Row server) {
        Row fresh = Models.get(HostModel.class).find().noCache().where(HostModel.ID.eq(server.get(HostModel.ID)))
            .first();
        return fresh == null ? server : fresh;
    }

    private static void write(int serverId, @NonNull List<Left> left, @NonNull List<String> unread) {
        List<String> lines = new ArrayList<>(unread);
        left.forEach(each -> lines.add(each.storage() + "\t" + each.folder() + "\t" + each.siteId() + "\t"
            + each.at() + "\t" + each.siteName()));
        Models.get(HostModel.class).find().where(HostModel.ID.eq(serverId))
            .assign(HostModel.LEFT_SITE_FILES, lines.isEmpty() ? null : String.join("\n", lines)).updateAll();
    }
}
