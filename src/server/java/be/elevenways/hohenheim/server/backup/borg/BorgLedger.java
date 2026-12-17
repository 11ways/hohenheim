package be.elevenways.hohenheim.server.backup.borg;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.SchemaField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationTold;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;

/**
 * The columns of a ledger of Borg archives (an app's backups, a database's dumps) and what every such ledger does with
 * them alike: the rows the keep rule sees, the settle of a whole list, the archives found without a row, and a
 * person's delete of one.
 *
 * AIDEV-NOTE: an archive's owner kind is the letters of the code its name carries ({@code AP31}, {@code DB4}), read
 * from the owner model's own code prefix: each ledger sees only archives of its kind, so an app's read never makes an
 * app's backup of a database's dump, and neither keep rule ever names the other's archives.
 *
 * @param owner   the column naming the record the archive was made of
 * @param letters the code prefix of that record's model
 * @author Jelle De Loecker
 * @since 0.10.0
 */
record BorgLedger(@NonNull Class<? extends Model> model, @NonNull IntegerField id, @NonNull IntegerField owner,
                  @NonNull IntegerField target, @NonNull EnumField status, @NonNull StringField remoteKey,
                  @NonNull TextField error, @NonNull SchemaField summary, @NonNull String letters) {

    /** An app's backups. */
    static final BorgLedger APPS = new BorgLedger(InstanceBackupModel.class, InstanceBackupModel.ID,
        InstanceBackupModel.INSTANCE_ID, InstanceBackupModel.TARGET_ID, InstanceBackupModel.STATUS,
        InstanceBackupModel.REMOTE_KEY, InstanceBackupModel.ERROR, InstanceBackupModel.SUMMARY,
        InstanceModel.CODE.prefix());

    /** A database's dumps. */
    static final BorgLedger DUMPS = new BorgLedger(DatabaseDumpModel.class, DatabaseDumpModel.ID,
        DatabaseDumpModel.DATABASE_ID, DatabaseDumpModel.TARGET_ID, DatabaseDumpModel.STATUS,
        DatabaseDumpModel.REMOTE_KEY, DatabaseDumpModel.ERROR, DatabaseDumpModel.SUMMARY,
        DatabaseModel.CODE.prefix());

    /**
     * THE rows the keep rule sees: COMPLETE, of this owner, on this storage, named by this controller as an archive of
     * this ledger's kind, and recorded as made here (a found archive is a person's to remove).
     */
    @NonNull List<Row> ownComplete(int storageId, int ownerId) {
        String prefix = "hohenheim-" + ControllerIdentity.token() + "-";
        List<Row> own = new ArrayList<>();
        for (Row row : Models.get(this.model).find().noCache().where(this.owner.eq(ownerId))
                .where(this.target.eq(storageId)).where(this.status.eq(BackupStatus.COMPLETE.key())).all()) {
            String name = row.get(this.remoteKey);
            if (name != null && name.startsWith(prefix) && this.names(name)
                    && !Boolean.TRUE.equals(RawValues.map(row.get(this.summary))
                        .get(InstanceBackupModel.SUMMARY_FOUND))) {
                own.add(row);
            }
        }
        return own;
    }

    /** @return whether an archive's name is Hohenheim's whole name form of this ledger's kind */
    boolean names(@NonNull String archive) {
        Matcher ours = BorgBackups.OUR_NAME.matcher(archive);
        return ours.matches() && BorgBackups.codeLetters(ours.group(2)).equals(this.letters);
    }

    /**
     * Settles this ledger's rows of one storage against a whole list of its repository: a complete row whose archive
     * is not there is GONE (not removed by Hohenheim).
     *
     * @return every archive name a row of the storage holds
     */
    @NonNull Set<String> settleGone(BorgBackups.@NonNull Repository repository,
                                    BorgBackups.@NonNull Listing listing) {
        Set<String> named = new LinkedHashSet<>();
        for (Row row : Models.get(this.model).find().noCache().where(this.target.eq(repository.storageId())).all()) {
            String name = row.get(this.remoteKey);
            if (name == null) {
                continue;
            }
            named.add(name);
            if (BackupStatus.COMPLETE.key().equals(row.get(this.status)) && !listing.archives().containsKey(name)) {
                Models.get(this.model).find().where(this.id.eq(row.get(this.id)))
                    .where(this.status.eq(BackupStatus.COMPLETE.key()))
                    .assign(this.status, BackupStatus.GONE.key())
                    .assign(this.error, StoredRefusalWords.line(words("borg_backup_gone")))
                    .updateAll();
            }
        }
        return named;
    }

    /** Makes the rows of archives of the ledger's kind found without one, each named in Hohenheim's form. */
    @FunctionalInterface
    interface Finder {
        void found(BorgBackups.@NonNull Repository repository, @NonNull List<BorgBackups.Listing.Archive> archives);
    }

    /**
     * Settles this ledger's rows of one storage against a whole list of its repository ({@link #settleGone}), then
     * takes in a few archives of its kind no row names ({@link BorgBackups#FOUND_PER_READ}), handed to {@code finder}
     * at once so it may read them in one helper.
     */
    void reconcile(BorgBackups.@NonNull Repository repository, BorgBackups.@NonNull Listing listing,
                   @NonNull Finder finder) {
        Set<String> named = this.settleGone(repository, listing);
        List<BorgBackups.Listing.Archive> unrecorded = new ArrayList<>();
        for (BorgBackups.Listing.Archive archive : listing.archives().values()) {
            Matcher ours = BorgBackups.OUR_NAME.matcher(archive.name());
            if (unrecorded.size() < BorgBackups.FOUND_PER_READ && ours.matches()
                    && BorgBackups.codeLetters(ours.group(2)).equals(this.letters) && !named.contains(archive.name())) {
                unrecorded.add(archive);
            }
        }
        if (!unrecorded.isEmpty()) {
            finder.found(repository, unrecorded);
        }
    }

    /**
     * Removes one archive of the ledger from its repository, then its row: an archive Borg removes and its room given
     * back; a row whose archive is not there (failed, gone) goes alone.
     *
     * @param repository the row's repository, asked only when its archive is removed
     * @param sending    whether this process sends the row now
     * @throws Violations when it is being sent, the storage takes new backups only, or the repository refused
     */
    void delete(@NonNull Row row, @NonNull Supplier<BorgBackups.Repository> repository, boolean sending) {
        Integer key = row.get(this.id);
        BackupStatus state = BackupStatus.parse(row.get(this.status));
        String name = row.get(this.remoteKey);
        if (state == BackupStatus.UPLOADING || sending) {
            throw Violations.ofForm(words("borg_backup_delete_sending"));
        }
        if (state != BackupStatus.COMPLETE || name == null || name.isBlank()) {
            Models.get(this.model).find().where(this.id.eq(key)).delete();
            return;
        }
        BorgBackups.Repository stored = repository.get();
        if (stored.appendOnly()) {
            throw Violations.ofForm(words("borg_backup_append_only_delete").withArg("storage", stored.storage()));
        }
        Microcopy refused = BorgRuns.writing(stored.address(), () -> BorgBackups.removeArchives(stored, List.of(name)));
        if (refused != null) {
            throw Violations.ofForm(refused);
        }
        Models.get(this.model).find().where(this.id.eq(key)).delete();
        Microcopy notCompacted = BorgRuns.writing(stored.address(), () -> BorgBackups.compact(stored));
        if (notCompacted != null) {
            OperationTold.tell(notCompacted);
        }
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.VIOLATIONS.of(key);
    }
}
