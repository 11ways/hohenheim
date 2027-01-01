package be.elevenways.hohenheim.server.backup.computers;

import be.elevenways.hohenheim.host.SystemCard;
import java.net.URI;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.Map;
import java.util.LinkedHashMap;
import be.elevenways.hohenheim.server.host.StorageNeed;
import be.elevenways.zenit.widget.common.data.WidgetFact;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.hohenheim.instance.ComputerPresence;
import be.elevenways.hohenheim.instance.ComputerRestoreView;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.ComputerBackupLine;
import be.elevenways.hohenheim.instance.ComputerBackupsView;
import be.elevenways.hohenheim.instance.ComputerCareView;
import be.elevenways.hohenheim.model.BackupConnectionModel;
import be.elevenways.hohenheim.model.BackupConnectionModel.Outcome;
import be.elevenways.hohenheim.model.BackupConnectionModel.Told;
import be.elevenways.hohenheim.instance.ComputerConnecting;
import be.elevenways.zenit.common.live.Live;
import be.elevenways.hohenheim.model.BackupPlaceCopyModel;
import be.elevenways.hohenheim.model.BackupPlaceKeyModel;
import be.elevenways.hohenheim.model.BackupPlaceModel;
import be.elevenways.hohenheim.model.DiskPoolMemberModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.backup.borg.BorgPlaceServe;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.hohenheim.server.host.DiskSpace;
import be.elevenways.hohenheim.server.host.JoinedVolumeKind;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.instance.AreaData;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.protoblast.common.http.DefaultPorts;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.model.SshKeyModel;
import be.elevenways.zenit.auth.model.SshKeyPrincipal;
import be.elevenways.zenit.auth.server.SshKeys;
import be.elevenways.zenit.common.orm.RecordRef;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.http.ExternalUrls;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.sftp.server.SftpHostKeys;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Other computers that back up into Hohenheim: the server switch, the key of each computer, what a connection is
 * served and what was seen of it.
 *
 * AIDEV-NOTE: Hohenheim never holds a passphrase, so nothing here says that a backup is good: it says what arrived.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ComputerBackups {

    /** The login name of the door; the key says which place. */
    public static final String LOGIN = "backup";

    /** What a computer names as the protocol inside its TLS (ALPN) when its SSH comes in over the panel's HTTPS port. */
    public static final String PROTOCOL = "hohenheim-backup";

    /** How long a connection is remembered. */
    private static final Duration REMEMBERED = Duration.ofDays(400);

    /** How many connections the page shows. */
    private static final int SHOWN = 20;

    /** How many of them a read tells an assistant. */
    private static final int READ = 5;

    /** What a backup leaves free on the disk it goes to: every staging lane's reserve. */
    private static final long KEPT_FREE_BYTES = DatabaseBackups.DUMP_FREE_RESERVE_BYTES;

    /** @return what a backup leaves free where a place stands; on one drive of a pool what the pool keeps free of it */
    private static long keptFree(StorageAreas.@NonNull Area area) {
        return area.drive() == null ? KEPT_FREE_BYTES : JoinedVolumeKind.KEPT_FREE_BYTES;
    }

    /** Within this a computer turned away again for the same reason, from the same address, is one line. */
    private static final Duration SAME_TRY = Duration.ofHours(1);

    /** The least size limit Borg takes, in MB. */
    private static final long LEAST_LIMIT_MB = 10;

    /** How long a computer that only gets files back is let in. */
    static final Duration FILES_FOR = Duration.ofDays(7);

    private ComputerBackups() {
    }

    /** @return whether the server takes backups of other computers */
    public static boolean taken(@NonNull Row server) {
        return Boolean.TRUE.equals(server.get(HostModel.TAKES_BACKUPS));
    }

    /** @return whether any server here does, so the door must be open */
    public static boolean takenAnywhere() {
        return Models.get(HostModel.class).find().where(HostModel.TAKES_BACKUPS.eq(true)).count() > 0;
    }

    /** @return the record a place's keys are bound to */
    static @NonNull RecordRef recordOf(int instanceId) {
        return RecordRef.of(InstanceModel.MODEL_ID, instanceId);
    }

    /**
     * Gives a place the key of its computer; the key it had is ended, its backups stay.
     *
     * @param account whose key it becomes: closed with that account
     */
    public static void connect(@NonNull Row place, @NonNull UUID account, @Nullable String publicKey) {
        connect(place, account, publicKey, false);
    }

    /** @param tells whether the computer runs our program, which tells what became of each backup */
    static void connect(@NonNull Row place, @NonNull UUID account, @Nullable String publicKey, boolean tells) {
        int instanceId = place.get(InstanceModel.ID);
        Models.get(BackupPlaceKeyModel.class).getResolvedDatasource().withTransaction(tx -> {
            Row key = SshKeys.bind(account, recordOf(instanceId), InstanceModel.nameOf(place), publicKey);
            String fingerprint = key.get(SshKeyModel.FINGERPRINT);
            BackupPlaceKeyModel keys = Models.get(BackupPlaceKeyModel.class);
            keys.find().where(BackupPlaceKeyModel.FINGERPRINT.eq(fingerprint)).delete();
            Row known = keys.createEmptyRow();
            known.set(BackupPlaceKeyModel.INSTANCE_ID, instanceId);
            known.set(BackupPlaceKeyModel.FINGERPRINT, fingerprint);
            known.set(BackupPlaceKeyModel.CREATED_AT, Now.instant());
            keys.save(known);
            placeRowOrNew(instanceId);
            ComputerCare.write(instanceId).assign(BackupPlaceModel.TELLS, tells).updateAll();
            if (!tells) {
                // Connected by hand: nothing is left to follow of a line.
                ComputerConnectLinks.forget(instanceId);
            }
        });
    }

    /** Lets a second computer in to get files back alone, beside the place's own, for {@link #FILES_FOR}. */
    static void letIn(@NonNull Row place, @NonNull UUID account, @Nullable String publicKey) {
        int instanceId = place.get(InstanceModel.ID);
        BackupPlaceKeyModel keys = Models.get(BackupPlaceKeyModel.class);
        keys.getResolvedDatasource().withTransaction(tx -> {
            Row key = SshKeys.bindBeside(account, recordOf(instanceId), InstanceModel.nameOf(place), publicKey);
            Row known = keys.createEmptyRow();
            known.set(BackupPlaceKeyModel.INSTANCE_ID, instanceId);
            known.set(BackupPlaceKeyModel.FINGERPRINT, key.get(SshKeyModel.FINGERPRINT));
            known.set(BackupPlaceKeyModel.CREATED_AT, Now.instant());
            known.set(BackupPlaceKeyModel.FILES_UNTIL, Now.instant().plus(FILES_FOR));
            keys.save(known);
        });
    }

    /** @return until when a key gets files back alone, null for the key of a place's own computer */
    static @Nullable Instant filesUntil(@NonNull String fingerprint) {
        Row known = Models.get(BackupPlaceKeyModel.class).find().noCache()
            .where(BackupPlaceKeyModel.FINGERPRINT.eq(fingerprint)).first();
        return known == null ? null : known.get(BackupPlaceKeyModel.FILES_UNTIL);
    }

    /** Ends the key of a place's computer at once, a backup that arrives with it now included. */
    public static void disconnect(int instanceId) {
        SshKeys.endBound(recordOf(instanceId));
        ComputerConnectLinks.forget(instanceId);
        BorgPlaceServe.cut(instanceId);
    }

    /** @return the key of the place's own computer now, null for none; never one that only gets files back */
    public static @Nullable Row keyOf(int instanceId) {
        for (Row key : SshKeys.boundTo(recordOf(instanceId))) {
            if (key.get(SshKeyModel.ENDED_AT) == null && filesUntil(key.get(SshKeyModel.FINGERPRINT)) == null) {
                return key;
            }
        }
        return null;
    }

    /** @return until when a key that only gets files back opens the place, the latest such moment; null for no such key */
    private static @Nullable Instant onlyFilesUntil(int instanceId) {
        Instant latest = null;
        for (Row key : SshKeys.boundTo(recordOf(instanceId))) {
            Instant until = key.get(SshKeyModel.ENDED_AT) != null ? null : filesUntil(key.get(SshKeyModel.FINGERPRINT));
            if (until != null && until.isAfter(Now.instant()) && (latest == null || until.isAfter(latest))) {
                latest = until;
            }
        }
        return latest;
    }

    /** @return what the page says of the keys of a place, its own computer's first */
    private static @NonNull Microcopy keyNote(int instanceId, @Nullable Row key) {
        if (key != null) {
            return words("key_opens");
        }
        Instant files = onlyFilesUntil(instanceId);
        return files == null ? words("key_none") : words("key_only_files").withArg("at", files);
    }

    /** @return whether the key a connection signed in with is still the place's */
    static boolean keyStillOpens(int instanceId, @NonNull SshKeyPrincipal login) {
        for (Row key : SshKeys.boundTo(recordOf(instanceId))) {
            if (login.keyId().equals(key.get(SshKeyModel.ID))) {
                Instant until = filesUntil(key.get(SshKeyModel.FINGERPRINT));
                return key.get(SshKeyModel.ENDED_AT) == null && (until == null || until.isAfter(Now.instant()));
            }
        }
        return false;
    }

    /** @return the place that once had a key with this fingerprint, null for one nobody ever gave a place */
    static @Nullable Integer placeOfFormerKey(@NonNull String fingerprint) {
        Row known = Models.get(BackupPlaceKeyModel.class).find()
            .where(BackupPlaceKeyModel.FINGERPRINT.eq(fingerprint)).first();
        return known == null ? null : known.get(BackupPlaceKeyModel.INSTANCE_ID);
    }

    /**
     * Judges one connection of a computer whose key opens this place.
     *
     * @param onlyFiles whether it only gets files back: its limit is then below what is there, so Borg gives everything
     *                  back and takes nothing
     *
     * AIDEV-NOTE: every answer that is not a plain yes turns it away and changes nothing: a computer tries again, and
     * a backup taken where its folder is unknown could begin a second, empty history beside the real one.
     */
    static BorgPlaceServe.@NonNull Admission admit(int instanceId, boolean onlyFiles) {
        Row app = Models.get(InstanceModel.class).findById(instanceId);
        if (app == null || !ComputerBackupsKind.isPlace(app)) {
            return refused("refused_gone");
        }
        Row server = Models.get(HostModel.class).findById(HostModel.canonicalHostId(app.get(InstanceModel.HOST_ID)));
        if (server == null || !taken(server)) {
            return refused("refused_server_off");
        }
        if (!InstanceModel.STATUS_RUNNING.equals(app.get(InstanceModel.STATUS))) {
            return refused("refused_stopped");
        }
        List<Row> folders = InstanceVolumes.declaredFor(instanceId);
        if (folders.size() != 1) {
            return refused("refused_unready");
        }
        String serverName = server.get(HostModel.NAME);
        StorageAreas.Area area = StorageAreas.ofVolume(folders.getFirst(), server);
        if (area.drive() != null && !AreaData.there(server, area)) {
            Instant since = awaySince(area.drive());
            return new BorgPlaceServe.Admission.Refused(since == null ? words("refused_drive_unknown")
                : words("refused_drive_away").withArg("at", since));
        }
        DiskSpace space = StorageAreas.spaceOf(server, area);
        if (space == null) {
            return refused("refused_unready");
        }
        long kept = keptFree(area);
        if (space.freeBytes() <= kept) {
            return refused("refused_no_room");
        }
        Row known = placeRow(instanceId);
        // One backup never takes the server's last room: Borg ends it in words where that would begin.
        Long held = known == null ? Long.valueOf(0) : known.get(BackupPlaceModel.HELD_BYTES);
        long room = (held == null ? 0 : held) + space.freeBytes() - kept;
        return new BorgPlaceServe.Admission.Admitted(new BorgPlaceServe.Place(instanceId, serverName,
            InstanceVolumes.hostPathOf(folders.getFirst(), serverName),
            onlyFiles ? LEAST_LIMIT_MB : Math.max(LEAST_LIMIT_MB, Math.min(ComputerBackupsKind.limitMb(InstanceModel.settingsOf(app)), room / 1_000_000)),
            known == null ? null : known.get(BackupPlaceModel.REPOSITORY_ID)));
    }

    private static BorgPlaceServe.Admission.@NonNull Refused refused(@NonNull String key) {
        return new BorgPlaceServe.Admission.Refused(HohenheimMicrocopy.COMPUTER_BACKUPS.of(key));
    }

    static @Nullable Row placeRow(int instanceId) {
        return Models.get(BackupPlaceModel.class).find().where(BackupPlaceModel.INSTANCE_ID.eq(instanceId)).first();
    }

    /**
     * @return what is known of the place, its row made when there was none; changed by its named columns alone
     *         ({@link ComputerCare#write}), as a sweep, a computer and a person write it at once
     */
    private static @NonNull Row placeRowOrNew(int instanceId) {
        Row place = placeRow(instanceId);
        if (place == null) {
            place = Models.get(BackupPlaceModel.class).createEmptyRow();
            place.set(BackupPlaceModel.INSTANCE_ID, instanceId);
            Models.get(BackupPlaceModel.class).insertAllIfAbsent(List.of(place), BackupPlaceModel.INSTANCE_ID);
            place = Objects.requireNonNull(placeRow(instanceId));
        }
        return place;
    }

    /** @return whether a computer began the place, so its passphrase exists */
    public static boolean begun(int instanceId) {
        Row place = placeRow(instanceId);
        return place != null && place.get(BackupPlaceModel.REPOSITORY_ID) != null;
    }

    /** @return what is known of these places, by their app; one nothing was seen of is left out */
    private static @NonNull Map<Integer, Row> placeRows(@NonNull Collection<Integer> places) {
        Map<Integer, Row> known = new HashMap<>();
        if (!places.isEmpty()) {
            for (Row place : Models.get(BackupPlaceModel.class).find().where(BackupPlaceModel.INSTANCE_ID.in(places))
                    .all()) {
                known.put(place.get(BackupPlaceModel.INSTANCE_ID), place);
            }
        }
        return known;
    }

    /**
     * Records what Hohenheim saw of a connection Borg answered, the place's Borg id at the first that left one.
     *
     * @param onlyFiles whether that was a computer that gets files back alone: whatever it wrote is no backup
     */
    static void received(BorgPlaceServe.@NonNull Received received, @Nullable String address, boolean onlyFiles) {
        if (StoredRows.byId(Models.get(InstanceModel.class), received.instanceId()) == null) {
            return;
        }
        Row place = placeRowOrNew(received.instanceId());
        boolean began = place.get(BackupPlaceModel.REPOSITORY_ID) == null;
        Long after = received.bytes();
        if (began && received.repositoryId() != null) {
            ComputerCare.write(received.instanceId()).and(BackupPlaceModel.REPOSITORY_ID.isNull())
                .assign(BackupPlaceModel.REPOSITORY_ID, received.repositoryId()).updateAll();
        }
        if (after != null) {
            ComputerCare.write(received.instanceId()).assign(BackupPlaceModel.HELD_BYTES, after).updateAll();
        }
        // A Borg that was killed ends its ssh in order all the same: only its own commit says that it was done.
        Outcome outcome = !received.whole() || received.wrote() == BorgPlaceServe.Wrote.UNFINISHED ? Outcome.CUT_OFF
            : received.wrote() == BorgPlaceServe.Wrote.NOTHING || onlyFiles ? Outcome.LOOKED : Outcome.SERVED;
        // Of a computer that tells, what arrived is a backup once it said so too (told).
        if (outcome == Outcome.SERVED && received.wrote() == BorgPlaceServe.Wrote.FINISHED
                && !Boolean.TRUE.equals(place.get(BackupPlaceModel.TELLS))) {
            ComputerCare.write(received.instanceId()).assign(BackupPlaceModel.LAST_BACKUP_AT, received.until())
                .assign(BackupPlaceModel.PUT_BACK_TO, null).updateAll();
        }
        record(received.instanceId(), outcome, address, received.since(), received.until(), received.exitCode(), after,
            received.added());
        if (received.wrote() == BorgPlaceServe.Wrote.FINISHED) {
            ComputerCare.owe(received.instanceId());
        }
    }

    /** @return the lines a computer reads before it does anything: its keep rules, and the word to forget by */
    static @NonNull String toldOfPlace(int instanceId) {
        Row app = Models.get(InstanceModel.class).findById(instanceId);
        Row place = placeRow(instanceId);
        Map<String, Object> settings = app == null ? Map.of() : InstanceModel.settingsOf(app);
        String word = place == null ? null : place.get(BackupPlaceModel.FORGET_WORD);
        return "keep=" + ComputerBackupsKind.kept(settings, ComputerBackupsKind.KEEP_DAILY) + " "
            + ComputerBackupsKind.kept(settings, ComputerBackupsKind.KEEP_WEEKLY) + " "
            + ComputerBackupsKind.kept(settings, ComputerBackupsKind.KEEP_MONTHLY)
            + (word == null ? "" : "\nforget=" + word);
    }

    /** @return whether a new backup is refused because the place is full, which is then recorded */
    static boolean refusedAsFull(int instanceId, @Nullable String address) {
        Row place = placeRow(instanceId);
        if (place == null || !ComputerCare.Fullness.FULL.token().equals(fullnessOf(instanceId, place))) {
            return false;
        }
        turnedAway(instanceId, Outcome.REFUSED, address);
        return true;
    }

    /** @return how full a place is now, by the limit it has now; null for not worth a word */
    private static @Nullable String fullnessOf(int instanceId, @NonNull Row place) {
        Row app = Models.get(InstanceModel.class).findById(instanceId);
        ComputerCare.Fullness full = app == null ? null : ComputerCare.Fullness.of(place.get(BackupPlaceModel.HELD_BYTES),
            ComputerBackupsKind.limitMb(InstanceModel.settingsOf(app)) * 1_000_000);
        return full == null ? null : full.token();
    }

    /** Records that a computer thinned its old backups: the connection it did that over is none that brought one. */
    static void thinned(int instanceId, @Nullable Integer removed) {
        BackupConnectionModel connections = Models.get(BackupConnectionModel.class);
        List<Row> last = connections.find().where(BackupConnectionModel.INSTANCE_ID.eq(instanceId))
            .orderBy(BackupConnectionModel.ID, SortOrder.DESC).limit(5).all();
        for (Row row : last) {
            if (row.get(BackupConnectionModel.TOLD) != null) {
                row.set(BackupConnectionModel.TOLD_REMOVED, removed);
                connections.save(row);
                return;
            }
            if (Outcome.SERVED.token().equals(row.get(BackupConnectionModel.OUTCOME))) {
                row.set(BackupConnectionModel.OUTCOME, Outcome.LOOKED.token());
                connections.save(row);
            }
        }
    }

    /** Records that a computer read the list of files of its newest backup back. */
    static void opened(int instanceId) {
        Models.get(BackupPlaceModel.class).find().where(BackupPlaceModel.INSTANCE_ID.eq(instanceId))
            .assign(BackupPlaceModel.OPENED_AT, Now.instant()).updateAll();
    }

    /** @return whether the pool knows the drive of a place to be away */
    static boolean driveIsAway(@NonNull Row app) {
        StorageAreas.Drive drive = driveOf(app.get(InstanceModel.ID),
            Models.get(HostModel.class).findById(HostModel.canonicalHostId(app.get(InstanceModel.HOST_ID))));
        return drive != null && awaySince(drive) != null;
    }

    /**
     * Records what a computer says became of its backup, beside what Hohenheim saw arrive of it.
     *
     * @param files how many files it holds, null when it did not say
     * @param took  how long it was at it, by its own clock: what arrived since is that backup
     * @return whether that is so here too: a finished one that did not arrive, or of which it is not known, is none
     */
    static boolean told(int instanceId, @NonNull Told told, @Nullable Integer files, @NonNull Duration took,
                        @Nullable String address) {
        Instant now = Now.instant();
        Instant began = now.minus(took);
        BackupConnectionModel connections = Models.get(BackupConnectionModel.class);
        // One that only looked, or thinned, brought nothing it could speak of.
        Row last = connections.find().where(BackupConnectionModel.INSTANCE_ID.eq(instanceId))
            .where(BackupConnectionModel.OUTCOME.ne(Outcome.LOOKED.token()))
            .orderBy(BackupConnectionModel.ID, SortOrder.DESC).first();
        boolean arrived = last != null && last.get(BackupConnectionModel.TOLD) == null
            && last.get(BackupConnectionModel.BEGAN_AT).isAfter(began.minus(TOLD_WITHIN))
            && !Outcome.REFUSED.token().equals(last.get(BackupConnectionModel.OUTCOME));
        if (!arrived) {
            // Hourly tries that never came this far are one line.
            boolean again = last != null && Outcome.UNSEEN.token().equals(last.get(BackupConnectionModel.OUTCOME))
                && told.token().equals(last.get(BackupConnectionModel.TOLD));
            Row row = again ? last : newConnection(instanceId, Outcome.UNSEEN, address, began);
            row.set(BackupConnectionModel.ENDED_AT, now);
            row.set(BackupConnectionModel.TOLD, told.token());
            connections.save(row);
            return told == Told.FAILED;
        }
        last.set(BackupConnectionModel.TOLD, told.token());
        last.set(BackupConnectionModel.TOLD_FILES, files == null ? null : files.longValue());
        connections.save(last);
        if (told == Told.FAILED) {
            return true;
        }
        if (!Outcome.SERVED.token().equals(last.get(BackupConnectionModel.OUTCOME))
                || last.get(BackupConnectionModel.ADDED_BYTES) == null) {
            return false;
        }
        // Its Borg went on after the place was put back: nobody has to do anything any more.
        ComputerCare.write(instanceId)
            .assign(BackupPlaceModel.LAST_BACKUP_AT, last.get(BackupConnectionModel.ENDED_AT))
            .assign(BackupPlaceModel.PUT_BACK_TO, null).updateAll();
        return true;
    }

    /** What a computer's clock may be off by over one backup, its way here included. */
    private static final Duration TOLD_WITHIN = Duration.ofMinutes(2);

    /** @return what the computer said of a connection, in words; null while it said nothing */
    static @Nullable Microcopy saidOf(@NonNull Row connection) {
        Told told = Told.ofToken(connection.get(BackupConnectionModel.TOLD));
        Long files = connection.get(BackupConnectionModel.TOLD_FILES);
        Integer removed = connection.get(BackupConnectionModel.TOLD_REMOVED);
        Microcopy said = told == null ? null : switch (told) {
            case FINISHED -> files == null ? words("said_finished_only") : words("said_finished").withArg("files", files);
            case UNREAD -> files == null ? words("said_unread_only") : words("said_unread").withArg("files", files);
            case FAILED -> words("said_failed");
        };
        return said == null || removed == null || removed <= 0 ? said
            : words("said_and_removed").withArg("said", said).withArg("count", removed);
    }

    /** Records a connection that was turned away. */
    static void turnedAway(int instanceId, @NonNull Outcome outcome, @Nullable String address) {
        if (StoredRows.byId(Models.get(InstanceModel.class), instanceId) == null) {
            return;
        }
        Instant now = Now.instant();
        BackupConnectionModel connections = Models.get(BackupConnectionModel.class);
        Row last = connections.find().where(BackupConnectionModel.INSTANCE_ID.eq(instanceId))
            .orderBy(BackupConnectionModel.ID, SortOrder.DESC).first();
        if (last != null && outcome.token().equals(last.get(BackupConnectionModel.OUTCOME))
                && Objects.equals(address, last.get(BackupConnectionModel.ADDRESS))
                && last.get(BackupConnectionModel.BEGAN_AT).isAfter(now.minus(SAME_TRY))) {
            last.set(BackupConnectionModel.ENDED_AT, now);
            connections.save(last);
            return;
        }
        record(instanceId, outcome, address, now, now, null, null, null);
    }

    private static void record(int instanceId, @NonNull Outcome outcome, @Nullable String address,
                               @NonNull Instant began, @NonNull Instant ended, @Nullable Integer exitCode,
                               @Nullable Long held, @Nullable Long added) {
        BackupConnectionModel connections = Models.get(BackupConnectionModel.class);
        Row row = newConnection(instanceId, outcome, address, began);
        row.set(BackupConnectionModel.ENDED_AT, ended);
        row.set(BackupConnectionModel.EXIT_CODE, exitCode);
        row.set(BackupConnectionModel.HELD_BYTES, held);
        row.set(BackupConnectionModel.ADDED_BYTES, added);
        connections.save(row);
        connections.find().where(BackupConnectionModel.INSTANCE_ID.eq(instanceId))
            .where(BackupConnectionModel.BEGAN_AT.lt(ended.minus(REMEMBERED))).delete();
    }

    private static @NonNull Row newConnection(int instanceId, @NonNull Outcome outcome, @Nullable String address,
                                              @NonNull Instant began) {
        Row row = Models.get(BackupConnectionModel.class).createEmptyRow();
        row.set(BackupConnectionModel.INSTANCE_ID, instanceId);
        row.set(BackupConnectionModel.OUTCOME, outcome.token());
        row.set(BackupConnectionModel.ADDRESS, address);
        row.set(BackupConnectionModel.BEGAN_AT, began);
        return row;
    }

    /**
     * Forgets what is known of a place whose folder went for good, its computer's key ended with it.
     *
     * AIDEV-NOTE: the fingerprints of its keys are kept: its computer asks on for a while, and one nobody knows would
     * be a stranger's, whose third try bans the house it stands in.
     */
    public static void forget(int instanceId) {
        disconnect(instanceId);
        Models.get(BackupConnectionModel.class).find().where(BackupConnectionModel.INSTANCE_ID.eq(instanceId))
            .delete();
        Models.get(BackupPlaceModel.class).find().where(BackupPlaceModel.INSTANCE_ID.eq(instanceId)).delete();
    }

    /**
     * The servers of this Hohenheim that take backups, each with the area a new place goes to and its room now.
     *
     * @return the choices of the form, the one with most room first
     */
    public static @NonNull List<FieldOption<Integer>> servers() {
        Map<FieldOption<Integer>, Long> room = new LinkedHashMap<>();
        for (Row server : Models.get(HostModel.class).find().where(HostModel.TAKES_BACKUPS.eq(true)).all()) {
            Spot spot = spotOn(server);
            String said = spot.area().drive() == null ? "kept" : "kept_drive";
            room.put(FieldOption.of((Integer) server.get(HostModel.ID), Microcopy.literal(HostModel.labelOf(server)))
                .withDescription(words(spot.free() == null ? "kept_unknown" : said).withArg("area", spot.area().name())
                    .withArg("free", spot.free() == null ? 0L : spot.free())), spot.free() == null ? -1L : spot.free());
        }
        return room.entrySet().stream().sorted(Map.Entry.<FieldOption<Integer>, Long>comparingByValue().reversed())
            .map(Map.Entry::getKey).toList();
    }

    /**
     * @return the area of the server a new place goes to: the one it names while it has it, else one that takes
     *         snapshots
     */
    private static StorageAreas.@NonNull Area areaOf(@NonNull Row server) {
        String root = server.get(HostModel.BACKUPS_AREA);
        for (StorageAreas.Area area : StorageAreas.of(server)) {
            if (area.root().equals(root)) {
                return area;
            }
        }
        return StorageAreas.place(server, StorageNeed.SNAPSHOTS, List.of()).area();
    }

    /**
     * Where a new place goes on a server now.
     *
     * @param area the area, or of a pool of drives as they are the one drive with the most room
     * @param free what is free there, on a drive less what the places on it may still grow by; null while not read
     */
    public record Spot(StorageAreas.@NonNull Area area, @Nullable Long free) {
    }

    /** @return where a new place would go on the server now */
    public static @NonNull Spot spotOn(@NonNull Row server) {
        StorageAreas.Area area = areaOf(server);
        if (!area.kind().keepsFoldersOnOneDrive()) {
            DiskSpace space = StorageAreas.spaceOf(server, area);
            return new Spot(area, space == null ? null : space.freeBytes());
        }
        Spot most = new Spot(area, null);
        for (StorageAreas.Area on : StorageAreas.drivesOf(server, area)) {
            DiskSpace space = AreaData.there(server, on) ? StorageAreas.spaceOf(server, on) : null;
            if (space == null) {
                continue;
            }
            long free = Math.max(0, space.freeBytes() - promisedOn(Objects.requireNonNull(on.drive())));
            if (most.free() == null || free > most.free()) {
                most = new Spot(on, free);
            }
        }
        return most;
    }

    /** @return what the places on a drive may still grow by, those in the trash included, as they may come back */
    private static long promisedOn(StorageAreas.@NonNull Drive drive) {
        Set<Integer> places = new HashSet<>();
        for (Row folder : Models.get(InstanceVolumeModel.class).find()
                .where(InstanceVolumeModel.POOL_MEMBER_ID.eq(drive.memberId())).all()) {
            places.add(folder.get(InstanceVolumeModel.INSTANCE_ID));
        }
        Map<Integer, Row> known = placeRows(places);
        long promised = 0;
        for (Row app : StoredRows.byIds(Models.get(InstanceModel.class), places)) {
            Row place = known.get(app.get(InstanceModel.ID));
            Long held = place == null ? null : place.get(BackupPlaceModel.HELD_BYTES);
            promised += Math.max(0, ComputerBackupsKind.limitMb(InstanceModel.settingsOf(app)) * 1_000_000
                - (held == null ? 0 : held));
        }
        return promised;
    }

    /**
     * @return where a new place of this size goes on the server
     * @throws Violations when the area is a pool of drives of which none was read, or none has that much free beside
     *                    what the pool keeps free
     */
    public static StorageAreas.@NonNull Area roomFor(@NonNull Row server, long limitMb) {
        Spot spot = spotOn(server);
        if (!spot.area().kind().keepsFoldersOnOneDrive() && spot.area().drive() == null) {
            return spot.area();
        }
        if (spot.free() == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("computer_backups_drives_unread")
                .withArg("area", spot.area().words()).withArg("server", HostModel.labelOf(server)));
        }
        long usable = Math.max(0, spot.free() - JoinedVolumeKind.KEPT_FREE_BYTES);
        if (usable < limitMb * 1_000_000) {
            throw Violations.ofField(ComputerBackupsKind.SIZE_LIMIT_GB.getName(), limitMb / 1000,
                HohenheimMicrocopy.VIOLATIONS.of("computer_backups_no_drive").withArg("area", spot.area().words())
                    .withArg("limit", limitMb * 1_000_000).withArg("free", usable));
        }
        return spot.area();
    }

    /** @return the drive a place stands on, null for one on an area as a whole */
    private static StorageAreas.@Nullable Drive driveOf(int instanceId, @Nullable Row server) {
        List<Row> folders = server == null ? List.of() : InstanceVolumes.declaredFor(instanceId);
        return folders.size() != 1 ? null : StorageAreas.ofVolume(folders.getFirst(), server).drive();
    }

    /** @return since when the pool knows the drive to be away, or out of the pool; null while it does not */
    private static @Nullable Instant awaySince(StorageAreas.@NonNull Drive drive) {
        Row member = Models.get(DiskPoolMemberModel.class).findById(drive.memberId());
        return member == null ? null : member.get(DiskPoolMemberModel.AWAY_SINCE) != null
            ? member.get(DiskPoolMemberModel.AWAY_SINCE) : member.get(DiskPoolMemberModel.LEFT_OUT_AT);
    }

    /** @return how many computers have a place on the server and what those hold together, null while none has */
    public static @Nullable Microcopy heldOn(@NonNull Row server) {
        Set<Integer> places = new HashSet<>();
        for (Row app : Models.get(InstanceModel.class).find()
                .where(InstanceModel.KIND.eq(ComputerBackupsKind.ID.toString()))
                .where(InstanceModel.onServer(server.get(HostModel.ID))).all()) {
            places.add(app.get(InstanceModel.ID));
        }
        long bytes = 0;
        for (Row place : placeRows(places).values()) {
            Long held = place.get(BackupPlaceModel.HELD_BYTES);
            bytes += held == null ? 0 : held;
        }
        return places.isEmpty() ? null : words("server_holds").withArg("count", places.size()).withArg("bytes", bytes);
    }

    /** @return that no computer was ever connected to the place, null once one was */
    static @Nullable Microcopy notConnected(int instanceId) {
        return Models.get(BackupPlaceKeyModel.class).find().where(BackupPlaceKeyModel.INSTANCE_ID.eq(instanceId))
            .count() > 0 ? null : words("not_connected");
    }

    /**
     * @param line       makes the line that connects a computer, null for a reader who may not
     * @param connecting how far the computer is that is being connected, asked only while one is
     * @param connect gives the place a key, null for a reader who may not
     * @param replace where the page is that asks a new key while it has one
     * @param lost    ends its key, null for a reader who may not
     * @param asks    whether the page asks a new key though the place has one
     * @param reader  resolves the facts' words
     * @param presses what else this reader may press on it
     * @return the page of one place
     */
    public static @NonNull ComputerBackupsView view(@NonNull Row app, @Nullable InvokeActionState line,
                                                    @NonNull Supplier<@Nullable Live<ComputerConnecting>> connecting,
                                                    @Nullable InvokeActionState connect,
                                                    @NonNull String replace, @Nullable InvokeActionState lost,
                                                    boolean asks, @NonNull Function<Microcopy, String> reader,
                                                    @NonNull Presses presses) {
        int instanceId = app.get(InstanceModel.ID);
        long limit = ComputerBackupsKind.limitMb(InstanceModel.settingsOf(app)) * 1_000_000;
        Row place = placeRow(instanceId);
        Long held = place == null ? null : place.get(BackupPlaceModel.HELD_BYTES);
        Microcopy used = sizeOf(held, limit);
        Row server = Models.get(HostModel.class).findById(HostModel.canonicalHostId(app.get(InstanceModel.HOST_ID)));
        String serverName = server == null ? "" : HostModel.labelOf(server.get(HostModel.ID));
        StorageAreas.Drive drive = driveOf(instanceId, server);
        Instant driveAway = drive == null ? null : awaySince(drive);
        boolean copies = server == null || keepsCopies(instanceId, server);
        List<Microcopy> safe = new ArrayList<>(List.of(words("safe_adds"),
            words(copies ? "safe_removed" : "safe_removed_stays")));
        Instant checked = place == null ? null : place.get(BackupPlaceModel.CHECKED_AT);
        if (checked != null) {
            safe.add(words("safe_checked").withArg("at", checked));
        }
        if (place != null && place.get(BackupPlaceModel.OPENED_AT) != null) {
            safe.add(words("safe_opened").withArg("at", place.get(BackupPlaceModel.OPENED_AT)));
        }
        safe.add(drive == null ? words("safe_one_copy").withArg("server", serverName) : words("safe_one_drive"));

        List<ComputerBackupLine> arrived = new ArrayList<>();
        for (Row row : Models.get(BackupConnectionModel.class).find()
                .where(BackupConnectionModel.INSTANCE_ID.eq(instanceId))
                .where(BackupConnectionModel.OUTCOME.ne(Outcome.LOOKED.token()))
                .orderBy(BackupConnectionModel.BEGAN_AT, SortOrder.DESC).limit(SHOWN).all()) {
            arrived.add(line(row));
        }
        Row key = keyOf(instanceId);
        ComputerPresence presence = ComputerBackupsKind.presence(InstanceModel.settingsOf(app));
        Instant lastAt = place == null ? null : place.get(BackupPlaceModel.LAST_BACKUP_AT);
        List<WidgetFact> facts = new ArrayList<>();
        if (lastAt != null) {
            facts.add(WidgetFact.of(reader.apply(words("last_backup")),
                reader.apply(words("when").withArg("at", lastAt))));
        }
        if (key != null && place != null && Boolean.TRUE.equals(place.get(BackupPlaceModel.TELLS))) {
            facts.add(WidgetFact.of(reader.apply(words("next_one")), reader.apply(words("next_value")
                .withArg("time", ComputerScript.DAILY_AT.toString()))));
        }
        facts.add(WidgetFact.of(reader.apply(words("warns_after")),
            reader.apply(words("days_without").withArg("days", presence.silentDays()))));
        // The figure the pool's own look stored: a page never wakes a drive.
        Row member = drive == null || driveAway != null ? null
            : Models.get(DiskPoolMemberModel.class).findById(drive.memberId());
        if (member != null && member.get(DiskPoolMemberModel.SIZE_BYTES) != null
                && member.get(DiskPoolMemberModel.USED_BYTES) != null) {
            facts.add(WidgetFact.of(reader.apply(words("drive_free")), reader.apply(words("drive_free_value")
                .withArg("free", Math.max(0, member.get(DiskPoolMemberModel.SIZE_BYTES)
                    - member.get(DiskPoolMemberModel.USED_BYTES))))));
        }
        if (key != null) {
            Row person = Models.get(UserModel.class).findById(key.get(SshKeyModel.USER_ID));
            facts.add(WidgetFact.of(reader.apply(words("connected_by")), reader.apply(words("connected_by_on")
                .withArg("name", person == null ? "?" : UserModel.personName(person))
                .withArg("at", key.get(SshKeyModel.CREATED_AT)))));
        }
        Instant quiet = place == null ? null : ComputerCare.silentSince(app, place);
        long days = quiet == null ? 0 : ComputerCare.daysOf(quiet, Now.instant());
        boolean silent = quiet != null && days >= presence.silentDays();
        Microcopy trouble = driveAway != null ? words("drive_away")
            : silent ? words("silent_for").withArg("days", days) : null;
        Microcopy troubleSince = driveAway != null ? words("drive_away_since").withArg("at", driveAway)
            : !silent ? null : lastAt == null ? words("silent_never").withArg("at", quiet)
            : words("silent_since").withArg("at", lastAt);
        boolean runs = connect != null && ComputerConnectLinks.runs(instanceId);
        return new ComputerBackupsView(facts, trouble, troubleSince, key == null || asks ? connect : null, line,
            runs ? connecting.get() : null, ComputerConnectLinks.isPossible(),
            SystemCard.Proof.PLAIN, connect != null && lastAt == null && (runs || notConnected(instanceId) != null),
            key == null || asks || connect == null ? null : replace,
            key == null || lost == null ? null : lost.inHeading(),
            InstanceModel.nameOf(app), held == null ? null : (int) Math.min(100, held * 100 / limit), used, safe,
            arrived, addressOf(), overHttps(), SftpHostKeys.fingerprint(),
            key == null ? null : key.get(SshKeyModel.FINGERPRINT),
            keyNote(instanceId, key), careOf(app, place, held, limit, presses));
    }

    /**
     * What a reader may press on the page of a place beside connecting its computer, each null where he may not.
     *
     * @param settings where its limit and what it keeps are changed
     */
    public record Presses(@Nullable InvokeActionState putBack, @Nullable InvokeActionState makeRoom,
                          @Nullable InvokeActionState leave, @Nullable ComputerRestoreView restore,
                          @Nullable String settings) {

        /** Nothing to press: a read in words. */
        public static final Presses NONE = new Presses(null, null, null, null, null);
    }

    /** @return whether the storage of a place keeps instant copies, so what is removed can be put back */
    private static boolean keepsCopies(int instanceId, @NonNull Row server) {
        List<Row> folders = InstanceVolumes.declaredFor(instanceId);
        return folders.size() != 1 || StorageAreas.ofVolume(folders.getFirst(), server).kind().supportsSnapshot();
    }

    /** @return what Hohenheim keeps watch of in a place, and what its people can do about it */
    private static @NonNull ComputerCareView careOf(@NonNull Row app, @Nullable Row place, @Nullable Long held,
                                                    long limit, @NonNull Presses presses) {
        int instanceId = app.get(InstanceModel.ID);
        Map<String, Object> settings = InstanceModel.settingsOf(app);
        List<Row> copies = ComputerCare.copiesOf(instanceId);
        Instant removedAt = place == null ? null : place.get(BackupPlaceModel.REMOVED_AT);
        long freed = 0;
        Instant until = null;
        List<ComputerCareView.Copy> goes = new ArrayList<>();
        Row goesBackTo = null;
        for (Row copy : copies) {
            Instant taken = copy.get(BackupPlaceCopyModel.TAKEN_AT);
            Long its = copy.get(BackupPlaceCopyModel.FREED_BYTES);
            if (its != null && its > 0) {
                freed += its;
                until = until == null ? taken.plus(ComputerCare.COPIES_FOR) : until;
            }
            Long size = copy.get(BackupPlaceCopyModel.HELD_BYTES);
            if (ComputerCare.isBeforeRemoval(copy, place)) {
                goesBackTo = goesBackTo == null ? copy : goesBackTo;
                goes.add(new ComputerCareView.Copy(String.valueOf((Object) copy.get(BackupPlaceCopyModel.ID)),
                    words(size == null ? "when" : "copy_of").withArg("at", taken)
                        .withArg("bytes", size == null ? 0L : size)));
            }
        }
        ComputerCare.Fullness full = ComputerCare.Fullness.of(held, limit);
        Instant putBack = place == null ? null : place.get(BackupPlaceModel.PUT_BACK_TO);
        String repository = place == null ? null : place.get(BackupPlaceModel.REPOSITORY_ID);
        boolean tells = place != null && Boolean.TRUE.equals(place.get(BackupPlaceModel.TELLS));
        Instant damaged = place == null ? null : place.get(BackupPlaceModel.DAMAGED_AT);
        return new ComputerCareView(words("keeps").withArg("daily", ComputerBackupsKind.kept(settings,
                ComputerBackupsKind.KEEP_DAILY)).withArg("weekly", ComputerBackupsKind.kept(settings,
                ComputerBackupsKind.KEEP_WEEKLY)).withArg("monthly", ComputerBackupsKind.kept(settings,
                ComputerBackupsKind.KEEP_MONTHLY)),
            until == null ? null : words("held_back").withArg("bytes", freed).withArg("until", until),
            full == null ? null : words("full_" + full.token()), full == ComputerCare.Fullness.FULL,
            removedAt == null ? null : words("removed_title").withArg("name", InstanceModel.nameOf(app))
                .withArg("removed", place.get(BackupPlaceModel.REMOVED_BYTES))
                .withArg("of", place.get(BackupPlaceModel.REMOVED_OF)),
            removedAt == null ? null : ComputerCare.removedDetail(removedAt, place.get(BackupPlaceModel.REMOVED_FROM),
                goesBackTo, goesBackTo != null && !ComputerCare.addedSince(Map.of(instanceId, goesBackTo),
                    Map.of(instanceId, removedAt)).isEmpty()),
            damaged == null ? null : words("damaged_title").withArg("at", damaged),
            putBack == null ? null : words(tells ? "put_back_note" : "put_back_own").withArg("at", putBack),
            putBack == null || tells || repository == null ? null : "rm -rf ~/.cache/borg/" + repository
                + "\nrm -rf ~/.config/borg/security/" + repository,
            goes, goes.isEmpty() ? "" : goes.getFirst().id(), goes.isEmpty() ? null : presses.putBack(), full == null && until == null ? null : presses.makeRoom(),
            removedAt == null ? null : presses.leave(), presses.settings(),
            repository == null ? null : presses.restore());
    }

    /** @return what a read tells an assistant of a place: what its page shows, the newest connections alone */
    static @NonNull List<RecordReadLines.Line> readLines(@NonNull Row place, @NonNull AccessContext access) {
        ComputerBackupsView view = view(place, null, () -> null, null, "", null, false, access::text,
            Presses.NONE);
        List<RecordReadLines.Line> lines = new ArrayList<>();
        view.facts().forEach(fact -> lines.add(new RecordReadLines.Line(fact.label(), fact.value())));
        lines.add(new RecordReadLines.Line("size", access.text(view.used())));
        if (view.silent() != null && view.silentSince() != null) {
            lines.add(new RecordReadLines.Line("trouble", access.text(view.silent()) + " "
                + access.text(view.silentSince())));
        }
        ComputerCareView care = view.care();
        for (Microcopy said : new Microcopy[] {care.damaged(), care.full(), care.removed(), care.removedDetail(),
                care.heldBack(), care.keeps(), care.putBackNote()}) {
            if (said != null) {
                lines.add(new RecordReadLines.Line("state", access.text(said)));
            }
        }
        care.copies().forEach(copy -> lines.add(new RecordReadLines.Line("can be put back to copy " + copy.id(),
            access.text(copy.words()))));
        view.arrived().stream().limit(READ).forEach(line -> lines.add(new RecordReadLines.Line("connection",
            access.text(line.when()) + ": " + access.text(line.arrived())
                + (line.said() == null ? "" : ". The computer says: " + access.text(line.said())))));
        lines.add(new RecordReadLines.Line("computer key", (view.key() == null ? "" : view.key() + ". ")
            + access.text(view.keyNote())));
        lines.add(new RecordReadLines.Line("address for borg", view.address()));
        if (view.overHttps() != null) {
            lines.add(new RecordReadLines.Line("for borg over HTTPS, from anywhere", view.overHttps().replace("\n", "; ")));
        }
        if (view.hostKey() != null) {
            lines.add(new RecordReadLines.Line("Hohenheim's SSH host key", view.hostKey()));
        }
        return lines;
    }

    /**
     * Refuses, before anything is made, a new place no drive of its server has the room for.
     *
     * @param serverId null for the server Hohenheim runs on
     */
    public static void requireRoom(@Nullable Integer serverId, @NonNull Map<String, Object> settings) {
        Row server = Models.get(HostModel.class).findById(HostModel.canonicalHostId(serverId));
        if (server != null) {
            roomFor(server, ComputerBackupsKind.limitMb(settings));
        }
    }

    /** @return how full a place is of what it may hold */
    private static @NonNull Microcopy sizeOf(@Nullable Long held, long limit) {
        return held == null ? words("size_nothing").withArg("limit", limit)
            : words("size_used").withArg("used", held).withArg("limit", limit);
    }

    /** @return per place its last backup and how full it is ({@link ComputerBackupsKind#listFacts}), in two reads */
    static @NonNull Map<Integer, Map<String, Object>> listValues(@NonNull Collection<Integer> places) {
        Map<Integer, Row> known = placeRows(places);
        Map<Integer, Map<String, Object>> values = new HashMap<>();
        for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(places)).all()) {
            if (!ComputerBackupsKind.isPlace(app)) {
                continue;
            }
            Row place = known.get(app.get(InstanceModel.ID));
            Map<String, Object> said = new HashMap<>();
            said.put(ComputerBackupsKind.LAST_BACKUP.name(),
                place == null ? null : place.get(BackupPlaceModel.LAST_BACKUP_AT));
            said.put(ComputerBackupsKind.SIZE.name(), sizeOf(place == null ? null
                : place.get(BackupPlaceModel.HELD_BYTES),
                ComputerBackupsKind.limitMb(InstanceModel.settingsOf(app)) * 1_000_000));
            values.put(app.get(InstanceModel.ID), said);
        }
        return values;
    }

    /** @return the address Borg on a computer is given */
    public static @NonNull String addressOf() {
        return "ssh://" + LOGIN + "@" + HohenheimSftp.doorAddress() + "/./" + ComputerBackupsKind.FOLDER;
    }

    /**
     * How a computer that reaches no port of ours but the panel's own HTTPS is told to come in: openssl, which Debian
     * and macOS carry, puts its ssh inside a TLS connection.
     *
     * AIDEV-NOTE: the address keeps the HTTPS port, so the computer's ssh knows our host key under "[panel]:443" and
     * never compares it with the one of the machine's own SSH. What openssl says of the certificate is dropped, not
     * heeded: that host key is what is checked. Its -quiet is needed, or a line that begins with Q ends the connection.
     *
     * @return the two lines for its shell, null where this Hohenheim is known by no https address
     */
    public static @Nullable String overHttps() {
        String base = ExternalUrls.configuredBase();
        URI panel = base == null ? null : URI.create(base);
        if (panel == null || !"https".equals(panel.getScheme())) {
            return null;
        }
        return "export BORG_RSH=\"ssh -o 'ProxyCommand=openssl s_client -quiet -alpn " + PROTOCOL
            + " -servername %h -connect %h:%p 2>/dev/null'\"\nexport BORG_REPO=ssh://" + LOGIN + "@" + panel.getHost()
            + ":" + DefaultPorts.effective(panel.getScheme(), panel.getPort()) + "/./" + ComputerBackupsKind.FOLDER;
    }

    private static @NonNull ComputerBackupLine line(@NonNull Row row) {
        Instant began = row.get(BackupConnectionModel.BEGAN_AT);
        Instant ended = row.get(BackupConnectionModel.ENDED_AT);
        String outcome = row.get(BackupConnectionModel.OUTCOME);
        Long added = row.get(BackupConnectionModel.ADDED_BYTES);
        Integer exit = row.get(BackupConnectionModel.EXIT_CODE);
        String address = row.get(BackupConnectionModel.ADDRESS);
        boolean served = Outcome.SERVED.token().equals(outcome) || Outcome.CUT_OFF.token().equals(outcome);
        String key = Outcome.UNSEEN.token().equals(outcome) ? "arrived_nothing"
            : !served ? Outcome.KEY_ENDED.token().equals(outcome) ? "arrived_key_ended" : "arrived_refused"
            : added == null ? "arrived_unknown"
            : Outcome.CUT_OFF.token().equals(outcome) || exit != null && exit != 0 ? "arrived_stopped" : "arrived";
        return new ComputerBackupLine(words("when").withArg("at", began),
            words(key).withArg("bytes", added == null ? 0L : added)
                .withArg("address", address == null ? "?" : address),
            served ? words("took").withArg("took", Duration.between(began, ended)) : null, saidOf(row), served);
    }

    static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.COMPUTER_BACKUPS.of(key);
    }
}
