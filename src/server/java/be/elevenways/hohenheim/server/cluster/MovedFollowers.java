package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.server.application.AppImageFollowers;
import be.elevenways.hohenheim.server.auth.OperatorTrustedWrites;
import be.elevenways.hohenheim.server.backup.BackupArchive;
import be.elevenways.hohenheim.server.backup.BackupKeys;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.database.CarriedDatabases;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.MoveWork;
import be.elevenways.hohenheim.server.instance.UnfinishedDestroys;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The containers that run an app's image (InstanceModel.IMAGE_APP_ID) move with that app in its one move: refused
 * with it in step 1, each captured into an archive of its own carried inside the app's, landed beside the landed app
 * following it, taken back with it, and retired with it.
 *
 * AIDEV-NOTE: a follower lands inside the app's landing, before that landing's transaction, which ends every
 * arrival at once: a follower that fails to land takes the whole move back, the app included, and the app's
 * retire here destroys the followers its move stamped before the app itself (its delete is refused while a
 * container follows it).
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
final class MovedFollowers {

    /** The moved part's key listing the followers carried: each its code and the archive entry holding it. */
    static final String FOLLOWERS = "followers";

    private MovedFollowers() {
    }

    /** One follower of a move that leaves here, its state as the move goes. */
    static final class Outgoing {

        final int id;
        final @NonNull String code;
        final @NonNull String name;
        /** Whether the move stopped it: it holds data that would be lost after its capture. */
        boolean stopped;
        /** Whether its sites hold the set of access lists that move along (MovedSites.carryHeld). */
        boolean held;
        /** Whether its record is stamped as moving away. */
        boolean leaving;
        /** Its sites as they were sent, null until they are. */
        @Nullable Map<String, Object> sent;

        private Outgoing(@NonNull Row row) {
            this.id = row.get(InstanceModel.ID);
            this.code = Objects.requireNonNull(RecordCodes.codeUnjudged(InstanceModel.MODEL_ID,
                String.valueOf(this.id)), "a follower's code");
            this.name = String.valueOf((Object) row.get(InstanceModel.NAME));
        }

        /** @return its live record */
        @NonNull Row row() {
            return Objects.requireNonNull(Models.get(InstanceModel.class).findById(this.id), "the follower");
        }
    }

    /**
     * The followers of the app, each refused in words naming it when it holds what a move does not carry or cannot
     * move itself; nothing stops before this.
     *
     * @return the followers that go along, in name order
     * @throws Violations naming the first follower that cannot go along, and why
     */
    static @NonNull List<Outgoing> refuseBeforeStop(@NonNull Row app) {
        int appId = app.get(InstanceModel.ID);
        String appName = String.valueOf((Object) app.get(InstanceModel.NAME));
        List<Outgoing> going = new ArrayList<>();
        for (Row follower : AppImageFollowers.followersAmong(List.of(appId)).getOrDefault(appId, List.of())) {
            Outgoing outgoing = new Outgoing(follower);
            Microcopy why = AppMoves.unmovable(follower);
            if (why == null) {
                why = MoveLosses.firstLoss(follower);
            }
            if (why == null && !CarriedDatabases.outgoing(follower).isEmpty()) {
                why = HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_follower_databases")
                    .withArg("name", outgoing.name);
            }
            if (why == null && !MovedConnections.carry(follower).isEmpty()) {
                why = HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_follower_git")
                    .withArg("name", outgoing.name);
            }
            if (why != null) {
                throw Violations.ofForm(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_follower_refused")
                    .withArg("name", outgoing.name).withArg("app", appName).withArg("reason", why));
            }
            going.add(outgoing);
        }
        return going;
    }

    /** @return the words step 1 says of the followers that go along, null for none */
    static @Nullable Microcopy goingAlong(@NonNull List<Outgoing> followers) {
        return followers.isEmpty() ? null : HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_followers_along")
            .withArg("containers", String.join(", ", followers.stream().map(follower -> follower.name).toList()));
    }

    /**
     * Whether the follower must stand stopped while it is captured: what it writes after would be lost. One holding no
     * folders keeps serving here until its app serves there, as its app does.
     */
    static boolean standsStill(int followerId) {
        return InstanceVolumes.declaresAny(followerId)
            || !Models.get(SharedFolderModel.class).findOwnedBy(List.of(followerId)).isEmpty();
    }

    /** @return the archive entry name of a follower's own archive carried in its app's */
    private static @NonNull String fileOf(@NonNull String code) {
        return "follower-" + code + ".hib";
    }

    /**
     * Captures each follower into an archive of its own under the move's keys, its sites as sent, and lists them in
     * the app's moved part with the files the app's archive carries them in.
     *
     * @param moved the app's moved part, whose {@link BackupManifest#MOVED_PAYLOADS} the database dumps wrote first
     * @return the archives by their entry name in the app's archive
     */
    static @NonNull Map<String, Path> capture(@NonNull List<Outgoing> followers, @NonNull Map<String, Object> moved,
                                              @NonNull Path staging, @NonNull BackupKeys keys) throws IOException {
        Map<String, Path> files = new LinkedHashMap<>();
        List<Object> payloads = new ArrayList<>(moved.get(BackupManifest.MOVED_PAYLOADS) instanceof List<?> listed
            ? listed : List.of());
        List<Map<String, Object>> listed = new ArrayList<>();
        for (Outgoing follower : followers) {
            Map<String, Object> own = new LinkedHashMap<>();
            own.put("code", follower.code);
            own.put("sites", Objects.requireNonNull(follower.sent, "a follower's sites as sent"));
            own.put(InstanceModel.TARGET_TRUSTED.getName(),
                OperatorTrustedWrites.carriedMark(InstanceModel.class, follower.row()));
            String file = fileOf(follower.code);
            Path archive = staging.resolve(file);
            // A step of its own move: what refuses a change of a record in a move does not refuse it.
            MoveWork.run(follower.id, () -> new InstanceBackups().captureForMove(follower.id, (manifest, captured) ->
                BackupArchive.create(manifest.withMoved(own), captured, archive, keys)));
            payloads.add(BackupManifest.movedPayload(new BackupManifest.PayloadEntry(file,
                BackupArchive.sha256Of(archive), Files.size(archive))));
            files.put(BackupArchive.MOVED_PREFIX + file, archive);
            listed.add(Map.of("code", follower.code, "file", file));
        }
        if (!followers.isEmpty()) {
            moved.put(BackupManifest.MOVED_PAYLOADS, payloads);
            moved.put(FOLLOWERS, listed);
        }
        return files;
    }

    /** @return the hostnames the followers' sites serve, as their carry names them */
    static @NonNull List<String> hostnames(@NonNull List<Outgoing> followers) {
        List<String> names = new ArrayList<>();
        for (Outgoing follower : followers) {
            names.addAll(MovedSites.hostnames(follower.sent != null ? follower.sent : MovedSites.carry(follower.id)));
        }
        return names;
    }

    /** @return the ids of the followers of the app among the records {@code instances}, trashed ones left out */
    static @NonNull Set<Integer> among(int appId, @NonNull Iterable<? extends Row> instances) {
        Set<Integer> followers = new LinkedHashSet<>();
        for (Row instance : instances) {
            if (Objects.equals(instance.get(InstanceModel.IMAGE_APP_ID), appId)
                    && !InstanceModel.SOFT_DELETE.isTrashed(instance)) {
                followers.add(instance.get(InstanceModel.ID));
            }
        }
        return followers;
    }

    /** @return the followers here that the app's move stamped as moving away with it */
    private static @NonNull List<Row> leaving(int appId) {
        return Models.get(InstanceModel.class).find().noCache().where(InstanceModel.IMAGE_APP_ID.eq(appId))
            .where(InstanceModel.MOVE_TO.isNotNull()).all();
    }

    /** @return the ids of the followers here that the app's move stamped as moving away with it */
    static @NonNull List<Integer> leavingIds(int appId) {
        return leaving(appId).stream().map(row -> (Integer) row.get(InstanceModel.ID)).toList();
    }

    /** @return the names the sites of those followers sent, read again from what their move stored */
    static @NonNull List<String> leavingHostnames(int appId) {
        List<String> names = new ArrayList<>();
        for (int follower : leavingIds(appId)) {
            names.addAll(MovedSites.hostnames(MovedSites.carried(follower)));
        }
        return names;
    }

    /**
     * @return the ids of what the move away of the app whose leftover here is {@code leftoverId} left of the containers
     *         that went along: each in the trash here, following that leftover, its move away done
     */
    static @NonNull List<Integer> leftovers(int leftoverId) {
        List<Integer> left = new ArrayList<>();
        for (Row follower : Models.get(InstanceModel.class).find().withTrashed().noCache()
                .where(InstanceModel.IMAGE_APP_ID.eq(leftoverId)).where(InstanceModel.MOVE_TO.isNotNull()).all()) {
            int id = follower.get(InstanceModel.ID);
            if (new MoveSubject.App(id).leftover() != null) {
                left.add(id);
            }
        }
        return left;
    }

    /** @return whether the app {@code id} is a container that follows an app here stored as leaving, as it is */
    static boolean followsLeaving(int id) {
        Row follower = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(id)).first();
        Integer app = follower == null ? null : follower.get(InstanceModel.IMAGE_APP_ID);
        return app != null && Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(app))
            .where(InstanceModel.MOVE_TO.isNotNull()).first() != null;
    }

    /**
     * Ends the move of the followers that left with the app here: each as its app's settle ends it, started again
     * when the move stopped it, else as it runs.
     */
    static void hereAgain(int appId) {
        InstanceService instances = new InstanceService();
        for (Row follower : leaving(appId)) {
            int id = follower.get(InstanceModel.ID);
            // Ended as its app's own move ends (MoveSubject.App.hereAgain), under its own claim, as its app's is
            // (InstanceService.holdingClaim).
            MoveWork.run(id, () -> instances.holdingClaim(id, () -> {
                new MoveSubject.App(id).hereAgain(follower, null);
                return null;
            }));
        }
    }

    /**
     * Takes out of service here the followers the app's move stamped, before the app's own destroy: their sites, the
     * guards their move stored, their records.
     *
     * @return what the outcome says of them
     */
    static @NonNull List<Microcopy> retire(int appId, @NonNull Set<String> moved, boolean forwarding,
                                           @NonNull String target) {
        List<Microcopy> said = new ArrayList<>();
        for (Row follower : leaving(appId)) {
            int id = follower.get(InstanceModel.ID);
            String code = RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(id));
            MoveWork.run(id, () -> {
                // Read before its sites go: the certificates it kept and copied are said as its app's are.
                Map<String, Object> carried = MovedSites.carried(id);
                MoveSubject.said(MovedSites.retire(id, moved, null, forwarding), forwarding, carried, target, said);
                said.addAll(MovedSites.retireGuards(MovedSites.sitesOf(id), target));
                MovedGrants.leaving(InstanceModel.MODEL_ID, List.of(id));
                new InstanceService().destroy(id, UnfinishedDestroys.Policy.REQUESTED);
                AppMoves.forgetCode(id);
            });
            said.add(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_source_trashed")
                .withArg("code", String.valueOf(code)).withArg("server", LinkedServers.ownName()));
        }
        return said;
    }

    /**
     * Takes back the followers of the app {@code appId} still arriving here, before the app: a release-managed app a
     * live container follows refuses its destroy (InstanceService.destroyNow).
     *
     * @return whether none of them is left arriving
     */
    static boolean takeBackArriving(int appId) {
        boolean all = true;
        for (Row follower : Models.get(InstanceModel.class).find().noCache()
                .where(InstanceModel.IMAGE_APP_ID.eq(appId)).where(InstanceModel.MOVE_FROM.isNotNull()).all()) {
            all &= AppMoveReceiver.abandonWithDatabases(follower.get(InstanceModel.ID));
        }
        return all;
    }

    /** A follower landed here, its arrival not ended yet: what the app's landing transaction ends of it. */
    record Landed(int id, @NonNull Map<String, Object> sites, @Nullable Integer leftover) {
    }

    /**
     * Lands each follower the app's archive carries beside the app {@code appId}, following it; one that fails takes
     * back those landed before it.
     *
     * @throws UncheckedIOException or the landing's refusal; nothing of the followers is left here then
     */
    static @NonNull List<Landed> land(BackupArchive.@NonNull Opened opened, @NonNull Path work,
                                      @NonNull Map<String, Object> moved, @NonNull BackupKeys keys, int serverId,
                                      @NonNull String source, int appId) {
        List<Landed> landed = new ArrayList<>();
        try {
            if (!(moved.get(FOLLOWERS) instanceof List<?> listed)) {
                return landed;
            }
            for (Object item : listed) {
                if (!(item instanceof Map<?, ?> entry) || !(entry.get("code") instanceof String code)
                        || !(entry.get("file") instanceof String file) || !file.equals(fileOf(code))) {
                    throw new IOException("The archive lists a follower this build does not read");
                }
                Path folder = work.resolve("follower-" + code);
                Path archive = BackupArchive.extractMoved(opened, file, folder.resolve(file));
                BackupArchive.Opened own = BackupArchive.openVerified(archive, folder.resolve("open"), keys);
                Map<String, Object> carried = own.manifest().moved();
                if (carried == null || !code.equals(carried.get("code"))) {
                    throw new IOException("The archive carries another follower than it lists");
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> sites = carried.get("sites") instanceof Map<?, ?> map
                    ? (Map<String, Object>) map : Map.of();
                MovedSites.refuseUnguarded(sites);
                MoveSubject left = AppMoveReceiver.leftoverOf(code);
                Integer leftover = left == null || left.row() == null ? null : left.id();
                InstanceBackups.Restored restored = new InstanceBackups().restoreMovedFollower(own,
                    folder.resolve("open"),
                    serverId, code, source, leftover, LinkedServers.ownName(), appId);
                landed.add(new Landed(restored.instanceId(), sites, leftover));
            }
            return landed;
        } catch (IOException unread) {
            takeBack(landed);
            throw new UncheckedIOException(unread);
        } catch (RuntimeException failed) {
            takeBack(landed);
            throw failed;
        }
    }

    /** Lands the followers' sites and ends their arrivals: inside the app's landing transaction. */
    static void landed(@NonNull List<Landed> followers) {
        for (Landed follower : followers) {
            MoveWork.run(follower.id(), () -> {
                MovedSites.land(follower.sites(), follower.id(), follower.leftover());
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(follower.id()))
                    .assign(InstanceModel.MOVE_FROM, (Object) null).updateAll();
            });
        }
    }

    /** Takes back the followers landed here whose landing did not end, the last landed first. */
    static void takeBack(@NonNull List<Landed> followers) {
        for (int index = followers.size() - 1; index >= 0; index--) {
            int id = followers.get(index).id();
            if (!AppMoveReceiver.abandonWithDatabases(id)) {
                Blast.log("MOVE: a follower that landed here could not be taken back yet,", id);
            }
        }
    }
}
