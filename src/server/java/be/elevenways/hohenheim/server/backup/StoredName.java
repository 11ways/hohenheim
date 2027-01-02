package be.elevenways.hohenheim.server.backup;

import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.backup.files.FileSets;
import be.elevenways.hohenheim.server.util.UtcStamp;
import be.elevenways.protoblast.common.util.Uuids;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the name of a file in a storage says of the backup it is: that it is one, whose, and when it was made. A name is
 * never proof: a backup is known only once it was opened (FoundBackups).
 *
 * @param what         which kind of backup
 * @param key          where it lies in its storage
 * @param installation the Hohenheim that made it ({@link ControllerIdentity#token})
 * @param owner        the number of its app or address there, or the name of its database
 * @param made         when it was begun
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public record StoredName(@NonNull What what, @NonNull String key, @NonNull String installation,
                         @NonNull String owner, @NonNull Instant made) {

    /** The kinds of backup a storage of files holds, but for the recovery archive. */
    public enum What {

        /** An app's archive: {@code <installation>/instance-<app>/<stamp>-<record>.hib} (InstanceBackups). */
        APP,

        /** A database's dump: {@code <installation>/database-<name>/<stamp>-<record>.sql.hdb} (DatabaseBackups). */
        DUMP,

        /** The list of an address's files: {@code <installation>/files/S<address>/lists/<id>} (SiteFileBackups). */
        SITE
    }

    private static final Pattern APP = Pattern.compile("([^/]+)/instance-([0-9]{1,9})/([0-9]{8}-[0-9]{6})-[0-9]+\\.hib");

    private static final Pattern DUMP =
        Pattern.compile("([^/]+)/database-([^/]+)/([0-9]{8}-[0-9]{6})-[0-9]+(\\.[a-z]+)?\\.hdb");

    private static final Pattern SITE = Pattern.compile("([^/]+)/files/" + SiteModel.CODE.prefix()
        + "([0-9]{1,9})" + FileSets.LISTS + "([0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})");

    /** @return what the key says, null for the key of anything else */
    public static @Nullable StoredName of(@NonNull String key) {
        Matcher app = APP.matcher(key);
        if (app.matches()) {
            return of(What.APP, app, UtcStamp.at(app.group(3)));
        }
        Matcher dump = DUMP.matcher(key);
        if (dump.matches()) {
            return of(What.DUMP, dump, UtcStamp.at(dump.group(3)));
        }
        Matcher site = SITE.matcher(key);
        return site.matches() ? of(What.SITE, site, Uuids.v7Instant(UUID.fromString(site.group(3)))) : null;
    }

    private static @Nullable StoredName of(@NonNull What what, @NonNull Matcher name, @Nullable Instant made) {
        // A name that says no moment is none Hohenheim gives.
        return made == null ? null : new StoredName(what, name.group(), name.group(1), name.group(2), made);
    }

    /** @return whether this installation made it, so the number in its key is a number of this installation's */
    public boolean own() {
        return ControllerIdentity.token().equals(this.installation);
    }
}
