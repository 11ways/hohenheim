package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.application.AppImageFollowers;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.cms.SiteWrites;
import be.elevenways.hohenheim.server.database.CarriedDatabases;
import be.elevenways.hohenheim.server.instance.InstancePurges;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.MoveWork;
import be.elevenways.hohenheim.server.instance.SiteMoveFacts;
import be.elevenways.hohenheim.server.instance.UnfinishedDestroys;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * What a move between servers moves: an app with the sites serving it, or an address of its own with its files. The
 * order, ticket, transfer, landing, settle, forward and retire exist once (AppMoves, AppMoveReceiver); each asks its
 * subject only what truly differs: where its move's facts are stored, what is taken out of service, what is taken back.
 *
 * AIDEV-NOTE: THE RULE of every step that ends a move's work. A record that is LEAVING ({@link Fact#MOVE_TO}) or
 * ARRIVING ({@link Fact#MOVE_FROM}) keeps that state until the LAST write of the work that ends it, and the readers
 * that finish interrupted work (the settle, the boot recovery, the take-back) find records BY THAT STATE, in the trash
 * or not ({@link #leaving}, {@link #leavingAll}, {@link #arrival}, {@link #arrivals}), so whatever fails in between,
 * the next settle or boot finishes it. Ending the state is one write, made last: an arrival that landed turns its
 * MOVE_FROM into MOVED_FROM in the landing's last transaction; a leaving record whose retire is done (out of service,
 * files removed from every storage, certificates and codes given up) turns its MOVE_TO into {@link Fact#MOVED_TO} in
 * the retire's last write; an arrival taken back is gone, or still arriving for the next take-back.
 *
 * AIDEV-NOTE: an app keeps its move's facts in its own columns (InstanceModel.MOVE_TO and the rest), an address in
 * its settings (SiteMoveFacts); both are read here alone, so one rule (landed, arriving, leaving, leftover) judges
 * both. An app's moved-away fact is origin's: its record in the trash still holding MOVE_TO, which its destroy's trash
 * write makes, the last of its retire but the give-up of its code (MoveWork.adoptCode takes a code a leftover kept). A
 * record read here includes the trash: a landed copy a person trashed is still landed.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
sealed interface MoveSubject {

    /** The app {@code id}, with the sites serving it. */
    record App(int id) implements MoveSubject {

        @Override
        public @NonNull Identifier model() {
            return InstanceModel.MODEL_ID;
        }

        @Override
        public @NonNull Model records() {
            return Models.get(InstanceModel.class);
        }

        @Override
        public @NonNull String kind(@NonNull Row row) {
            return String.valueOf((Object) row.get(InstanceModel.KIND));
        }

        @Override
        public boolean servedFrom(@NonNull Row record, @NonNull Row host) {
            return Objects.equals(host.get(HostModel.ID), record.get(InstanceModel.HOST_ID));
        }

        @Override
        public boolean servedBy(@NonNull Row site) {
            return Objects.equals(site.get(SiteModel.INSTANCE_ID), this.id) && !SiteModel.SOFT_DELETE.isTrashed(site);
        }

        @Override
        public @NonNull Set<Integer> sites() {
            Set<Integer> sites = MovedSites.sitesOf(this.id);
            for (Row follower : AppImageFollowers.followersAmong(List.of(this.id)).getOrDefault(this.id, List.of())) {
                sites.addAll(MovedSites.sitesOf(follower.get(InstanceModel.ID)));
            }
            return sites;
        }

        @Override
        public @Nullable Row row() {
            return StoredRows.byId(Models.get(InstanceModel.class), this.id);
        }

        @Override
        public @Nullable String fact(@NonNull Row row, @NonNull Fact fact) {
            // Origin's columns: MOVE_TO on a live record is leaving, on one in the trash it moved away.
            boolean trashed = trashed(row);
            return switch (fact) {
                case MOVE_TO -> trashed ? null : row.get(InstanceModel.MOVE_TO);
                case MOVED_TO -> trashed ? row.get(InstanceModel.MOVE_TO) : null;
                case MOVE_FROM -> row.get(InstanceModel.MOVE_FROM);
                case MOVED_FROM -> row.get(InstanceModel.MOVED_FROM);
            };
        }

        @Override
        public @Nullable Microcopy inMove(@NonNull Row row) {
            return MoveWork.refusal(row);
        }

        @Override
        public @NonNull String runs() {
            return "runs";
        }

        @Override
        public boolean trashed(@NonNull Row row) {
            return InstanceModel.SOFT_DELETE.isTrashed(row);
        }

        @Override
        public @NonNull String name(@NonNull Row row) {
            return String.valueOf((Object) row.get(InstanceModel.NAME));
        }

        @Override
        public @NonNull String movedToName(@NonNull Row row) {
            String name = row.get(InstanceModel.MOVE_TO_NAME);
            return name != null ? name : String.valueOf((Object) row.get(InstanceModel.MOVE_TO));
        }

        @Override
        public @Nullable Integer hostId(@NonNull Row row) {
            return row.get(InstanceModel.HOST_ID);
        }

        @Override
        public @NonNull Instant createdAt(@NonNull Row row) {
            return row.get(InstanceModel.CREATED_AT);
        }

        @Override
        public @NonNull Map<String, Object> carry() {
            return MovedSites.carry(this.id);
        }

        @Override
        public @NonNull Map<String, Object> carryHeld(@Nullable Object carries) {
            return MovedSites.carryHeld(this.id, carries);
        }

        @Override
        public @NonNull Map<String, Object> carried() {
            return MovedSites.carried(this.id);
        }

        @Override
        public @NonNull List<String> movedHostnames(@NonNull Map<String, Object> carried) {
            List<String> names = new ArrayList<>(MovedSites.hostnames(carried));
            // The containers that run its image moved with it, and their names with them (MovedFollowers).
            names.addAll(MovedFollowers.leavingHostnames(this.id));
            return names;
        }

        /**
         * Its Git connections' homes hear of the move before its destroy, whose trash write ends its leaving: asked
         * again, they hear it again. Only the give-up of its code follows that write: its code is what the settle asks
         * the master by, and a leftover that kept it gives it up when the app lands here again (MoveWork.adoptCode).
         */
        @Override
        public void retire(@NonNull Row record, @NonNull String code, @NonNull Set<String> moved,
                           @Nullable AccessContext caller, boolean forwarding, @NonNull Map<String, Object> carried,
                           @NonNull String target, @NonNull List<Microcopy> outcome) {
            said(MovedSites.retire(this.id, moved, caller, forwarding), forwarding, carried, target, outcome);
            // The access lists its move stored as sent along go here, and its leftover holds no guard.
            outcome.addAll(MovedSites.retireGuards(MovedSites.sitesOf(this.id), target));
            List<String> databasesKept = CarriedDatabases.leaveBehind(record);
            // The homes of its Git connections hear that the server it went to holds them now, and a copy of
            // another server's connection no app here builds from any more is not kept.
            MovedConnections.passedOn(this.id, code);
            MovedConnections.dropUnused(MovedConnections.namedBy(record), this.id);
            // The containers that took its image from it moved with it: they go before it, whose delete they refuse.
            outcome.addAll(MovedFollowers.retire(this.id, moved, forwarding, target));
            MovedGrants.leaving(InstanceModel.MODEL_ID, List.of(this.id));
            new InstanceService().destroy(this.id, UnfinishedDestroys.Policy.REQUESTED);
            AppMoves.forgetCode(this.id);
            outcome.add(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_source_trashed")
                .withArg("code", code).withArg("server", LinkedServers.ownName()));
            if (!databasesKept.isEmpty()) {
                outcome.add(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_databases_kept")
                    .withArg("databases", String.join(", ", databasesKept))
                    .withArg("server", LinkedServers.ownName()));
            }
        }

        @Override
        public void hereAgain(@NonNull Row record, @Nullable String statusBefore) {
            InstanceService instances = new InstanceService();
            MovedSites.unhold(this.id);
            // The containers stamped as moving with it stay here with it.
            MovedFollowers.hereAgain(this.id);
            if (statusBefore != null) {
                instances.clearMovingAway(this.id, statusBefore);
                return;
            }
            boolean restart = Boolean.TRUE.equals(record.get(InstanceModel.MOVE_RESTART));
            // A move that never stopped it (AppMoves.Run.standsStill) left it serving: what runs here says so.
            Integer runs = restart ? null : ApplicationReleases.consumerInstanceOf(this.id);
            if (runs != null && instances.resolve(runs).liveStatus().running()) {
                instances.clearMovingAway(this.id, InstanceModel.STATUS_RUNNING);
                return;
            }
            instances.clearMovingAway(this.id, InstanceModel.STATUS_STOPPED);
            if (restart) {
                instances.start(this.id, DeployTrigger.SYSTEM);
            }
        }

        @Override
        public boolean takeBack(@Nullable AccessContext person) {
            // Its containers still arriving go first: a container following it refuses its destroy.
            return MovedFollowers.takeBackArriving(this.id) && AppMoveReceiver.abandonWithDatabases(this.id);
        }

        @Override
        public void purge(@NonNull Row leftover, @NonNull AccessContext person) {
            // What its move away left of the containers that went along follows it in the trash, and goes first.
            for (int follower : MovedFollowers.leftovers(this.id)) {
                App left = new App(follower);
                Row row = left.leftover();
                if (row != null) {
                    left.purge(row, person);
                }
            }
            for (Row site : Models.get(SiteModel.class).find().withTrashed().noCache()
                    .where(SiteModel.INSTANCE_ID.eq(this.id)).all()) {
                OperationPipeline.invoke(OperationRequest.of(SiteWrites.PURGE, CmsPlacementSurface.ADMIN_ACTION)
                    .caller(person).subjects(List.of(site))).value();
            }
            OperationPipeline.invoke(OperationRequest.of(InstancePurges.PURGE, CmsPlacementSurface.ADMIN_ACTION)
                .caller(person).subjects(List.of(leftover))).value();
        }

        @Override
        public @NonNull Microcopy leftoverReplaced(@NonNull String server) {
            return HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_leftover_replaced").withArg("server", server);
        }
    }

    /** The address of its own (a site serving no app) {@code id}, with its files. */
    record Address(int id) implements MoveSubject {

        @Override
        public @NonNull Identifier model() {
            return SiteModel.MODEL_ID;
        }

        @Override
        public @NonNull Model records() {
            return Models.get(SiteModel.class);
        }

        @Override
        public @NonNull String kind(@NonNull Row row) {
            return String.valueOf((Object) row.get(SiteModel.UPSTREAM_KIND));
        }

        @Override
        public boolean servedFrom(@NonNull Row record, @NonNull Row host) {
            return HostModel.LOCAL_HOST_NAME.equals(host.get(HostModel.NAME));
        }

        @Override
        public boolean servedBy(@NonNull Row site) {
            return Objects.equals(site.get(SiteModel.ID), this.id);
        }

        @Override
        public @NonNull Set<Integer> sites() {
            Set<Integer> sites = new LinkedHashSet<>(Set.of(this.id));
            Row site = this.row();
            if (site != null) {
                MovedSharers.along(site).forEach(sharer -> sites.add(sharer.get(SiteModel.ID)));
            }
            return sites;
        }

        @Override
        public @Nullable Row row() {
            return StoredRows.byId(Models.get(SiteModel.class), this.id);
        }

        @Override
        public @Nullable String fact(@NonNull Row row, @NonNull Fact fact) {
            return SiteMoveFacts.of(row, switch (fact) {
                case MOVE_TO -> SiteMoveFacts.MOVE_TO;
                case MOVED_TO -> SiteMoveFacts.MOVED_TO;
                case MOVE_FROM -> SiteMoveFacts.MOVE_FROM;
                case MOVED_FROM -> SiteMoveFacts.MOVED_FROM;
            });
        }

        @Override
        public @Nullable Microcopy inMove(@NonNull Row row) {
            return trashed(row) ? null : SiteMoveFacts.refusal(row);
        }

        @Override
        public @NonNull String runs() {
            return "is served";
        }

        @Override
        public boolean trashed(@NonNull Row row) {
            return SiteModel.SOFT_DELETE.isTrashed(row);
        }

        @Override
        public @NonNull String name(@NonNull Row row) {
            return String.valueOf((Object) row.get(SiteModel.NAME));
        }

        @Override
        public @NonNull String movedToName(@NonNull Row row) {
            String name = SiteMoveFacts.of(row, SiteMoveFacts.MOVE_TO_NAME);
            return name != null ? name : String.valueOf(this.fact(row,
                this.fact(row, Fact.MOVE_TO) != null ? Fact.MOVE_TO : Fact.MOVED_TO));
        }

        @Override
        public @Nullable Integer hostId(@NonNull Row row) {
            return HostModel.localHostId();
        }

        @Override
        public @NonNull Instant createdAt(@NonNull Row row) {
            return row.get(SiteModel.CREATED_AT);
        }

        @Override
        public @NonNull Map<String, Object> carry() {
            return MovedSites.carrySite(this.id);
        }

        @Override
        public @NonNull Map<String, Object> carryHeld(@Nullable Object carries) {
            return MovedSites.carryHeldSite(this.id, carries);
        }

        @Override
        public @NonNull Map<String, Object> carried() {
            return MovedSites.carriedSite(this.id);
        }

        /**
         * By the rule: out of service first (no live record ever routes to an emptied site), then its files, then its
         * certificates, and last one transaction giving up its codes, ending what guards its leftover with the access
         * lists its move stored as sent along (MovedSites.retireGuards) and turning its MOVE_TO into MOVED_TO; each
         * step reads what is left, so the settle and the boot, which find it leaving in the trash, finish what one left.
         * The addresses that left with it (MovedSharers) go through each step beside it, and end in that transaction.
         *
         * @throws Unfinished when a storage kept some of its files: still leaving, its words saying they are removed
         *                    again, as the settle's backoff and each boot ask
         */
        @Override
        public void retire(@NonNull Row record, @NonNull String code, @NonNull Set<String> moved,
                           @Nullable AccessContext caller, boolean forwarding, @NonNull Map<String, Object> carried,
                           @NonNull String target, @NonNull List<Microcopy> outcome) {
            if (leaving() == null) {
                return;
            }
            for (Row site : leavingGroup()) {
                if (!trashed(site)) {
                    MoveWork.runSite(site.get(SiteModel.ID), () -> MovedSites.takeOutOfService(site, caller));
                }
            }
            MovedAddress.retiring.accept(MovedAddress.Retired.OUT_OF_SERVICE);
            List<Row> group = leavingGroup();
            // Its files go here: the copy that serves is there, and their room is why it moved.
            for (Row site : group) {
                Microcopy filesKept = MovedAddress.removeFiles(site);
                if (filesKept != null) {
                    throw new Unfinished(filesKept);
                }
            }
            MovedAddress.retiring.accept(MovedAddress.Retired.FILES_REMOVED);
            said(MovedSites.certificates(moved, forwarding), forwarding, carried, target, outcome);
            List<String> gone = group.stream().map(MovedSharers::codeOf).toList();
            List<MovedSites.Codes> codes = group.stream().map(MovedSites::codesOf).toList();
            Set<Integer> keys = new LinkedHashSet<>();
            group.forEach(site -> keys.add(site.get(SiteModel.ID)));
            Models.get(SiteModel.class).getResolvedDatasource().withTransaction(transaction -> {
                codes.forEach(MovedSites.Codes::forget);
                outcome.addAll(MovedSites.retireGuards(keys, target));
                for (Row site : group) {
                    Map<String, Object> moveEnds = new HashMap<>();
                    moveEnds.put(SiteMoveFacts.MOVE_TO, null);
                    moveEnds.put(SiteMoveFacts.MOVE_WITH, null);
                    moveEnds.put(SiteMoveFacts.MOVED_TO, fact(site, Fact.MOVE_TO));
                    SiteMoveFacts.write(site.get(SiteModel.ID), moveEnds);
                }
            });
            for (String trashed : gone) {
                outcome.add(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_source_trashed")
                    .withArg("code", trashed).withArg("server", LinkedServers.ownName()));
            }
        }

        /** @return its record and those that leave with it, as stored now */
        private @NonNull List<Row> leavingGroup() {
            return MovedSharers.group(Objects.requireNonNull(row(), "the leaving address"),
                MovedSharers.leaving(this.id));
        }

        @Override
        public void hereAgain(@NonNull Row record, @Nullable String statusBefore) {
            Map<String, Object> facts = new HashMap<>();
            facts.put(SiteMoveFacts.MOVE_TO, null);
            facts.put(SiteMoveFacts.MOVE_TO_NAME, null);
            facts.put(SiteMoveFacts.MOVE_ACCESS_LISTS, null);
            facts.put(SiteMoveFacts.MOVE_WITH, null);
            // Itself last: while it leaves, its settle ends the move of those that leave with it too.
            for (Row sharer : MovedSharers.leaving(this.id)) {
                SiteMoveFacts.write(sharer.get(SiteModel.ID), facts);
            }
            SiteMoveFacts.write(this.id, facts);
        }

        @Override
        public boolean takeBack(@Nullable AccessContext person) {
            return AppMoveReceiver.takeBackAddress(this.id, person);
        }

        @Override
        public void purge(@NonNull Row leftover, @NonNull AccessContext person) {
            OperationPipeline.invoke(OperationRequest.of(SiteWrites.PURGE, CmsPlacementSurface.ADMIN_ACTION)
                .caller(person).subjects(List.of(leftover))).value();
        }

        @Override
        public @NonNull Microcopy leftoverReplaced(@NonNull String server) {
            return HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_leftover_replaced").withArg("server", server);
        }
    }

    /** The facts of a move a subject's record holds, wherever its kind stores them. */
    enum Fact {
        /** The server it moves to: leaving, until the last write of its retire. */
        MOVE_TO,
        /** The server it moved away to: the leftover its move left here, its retire done. */
        MOVED_TO,
        /** The server it still arrives from: not served here until it landed. */
        MOVE_FROM,
        /** The server it landed from. */
        MOVED_FROM
    }

    /**
     * A retire that stopped short of its last write on purpose: the record stays leaving, and the settle's backoff and
     * each boot finish it; its words say what is left and that it is done again.
     */
    final class Unfinished extends RuntimeException {

        private final transient Microcopy words;

        Unfinished(@NonNull Microcopy words) {
            super("the retire is not finished", null, false, false);
            this.words = words;
        }

        /** @return what is left of the retire, as the outcome says it */
        @NonNull Microcopy words() {
            return this.words;
        }
    }

    /** @return the subject of the record {@code id} of {@code model}, an app's or a site's */
    static @NonNull MoveSubject of(@NonNull Identifier model, int id) {
        if (model.equals(InstanceModel.MODEL_ID)) {
            return new App(id);
        }
        if (model.equals(SiteModel.MODEL_ID)) {
            return new Address(id);
        }
        throw new IllegalArgumentException("A move between servers moves no record of " + model);
    }

    /** @return the subject whose record holds the code here, a retired spelling's leftover included; null for none */
    static @Nullable MoveSubject byCode(@NonNull String code) {
        Identifier model = MovedAddress.namesAddress(code) ? SiteModel.MODEL_ID : InstanceModel.MODEL_ID;
        String key = RecordCodes.keyOfCode(model, code);
        return key == null ? null : of(model, Integer.parseInt(key));
    }

    /**
     * @return the subject still arriving here from {@code source} under the code, in the trash or not, null for none:
     *         an app's record holds its code as it arrives, an address's only once it landed, so it names the code it
     *         arrives under
     */
    static @Nullable MoveSubject arrival(@NonNull String code, @NonNull String source) {
        if (MovedAddress.namesAddress(code)) {
            for (Row site : Models.get(SiteModel.class).find().withTrashed().noCache()
                    .where(SiteModel.INSTANCE_ID.isNull()).all()) {
                if (source.equals(SiteMoveFacts.of(site, SiteMoveFacts.MOVE_FROM))
                        && code.equals(SiteMoveFacts.of(site, SiteMoveFacts.MOVE_CODE))) {
                    return new Address(site.get(SiteModel.ID));
                }
            }
            return null;
        }
        MoveSubject app = byCode(code);
        Row row = app == null ? null : app.row();
        return row != null && source.equals(app.fact(row, Fact.MOVE_FROM)) ? app : null;
    }

    /** @return every subject still arriving here, in the trash or not, as a stop of an earlier process may have left it */
    static @NonNull List<MoveSubject> arrivals() {
        List<MoveSubject> arriving = new ArrayList<>();
        for (Row app : Models.get(InstanceModel.class).find().withTrashed().noCache()
                .where(InstanceModel.MOVE_FROM.isNotNull()).all()) {
            arriving.add(new App(app.get(InstanceModel.ID)));
        }
        for (Row site : Models.get(SiteModel.class).find().withTrashed().noCache()
                .where(SiteModel.INSTANCE_ID.isNull()).all()) {
            if (SiteMoveFacts.of(site, SiteMoveFacts.MOVE_FROM) != null) {
                arriving.add(new Address(site.get(SiteModel.ID)));
            }
        }
        return arriving;
    }

    /**
     * @return every subject this server stores as leaving, in the trash or not: its move is not settled, or its retire
     *         not finished, yet
     */
    static @NonNull List<MoveSubject> leavingAll() {
        List<MoveSubject> leaving = new ArrayList<>();
        for (Row app : Models.get(InstanceModel.class).find().noCache().where(InstanceModel.MOVE_TO.isNotNull())
                .all()) {
            leaving.add(new App(app.get(InstanceModel.ID)));
        }
        for (Row site : Models.get(SiteModel.class).find().withTrashed().noCache()
                .where(SiteModel.INSTANCE_ID.isNull()).all()) {
            if (SiteMoveFacts.of(site, SiteMoveFacts.MOVE_TO) != null) {
                leaving.add(new Address(site.get(SiteModel.ID)));
            }
        }
        return leaving;
    }

    /** @return the subject's model, whose codes it holds */
    @NonNull Identifier model();


    /** @return the model its records are stored in */
    @NonNull Model records();

    /** @return its kind: an app's kind, an address's upstream kind */
    @NonNull String kind(@NonNull Row row);

    /** @return whether {@code host}, a host row of the server holding it, is the host it is served from */
    boolean servedFrom(@NonNull Row record, @NonNull Row host);

    /** @return whether the site, a site row of the server holding it, is one of the sites the move carries */
    boolean servedBy(@NonNull Row site);

    /** @return the keys of the sites here a move of it carries, those of what goes along with it included */
    @NonNull Set<Integer> sites();

    /** @return the subject's key */
    int id();

    /** @return its record, trashed included; null when it is gone */
    @Nullable Row row();

    /** @return the fact of a move its record holds, null for none */
    @Nullable String fact(@NonNull Row row, @NonNull Fact fact);

    /** @return whether its record is in the trash */
    boolean trashed(@NonNull Row row);

    @NonNull String name(@NonNull Row row);

    /** @return why its record cannot be in another move now: it moves away or still arrives; null when it can */
    @Nullable Microcopy inMove(@NonNull Row row);

    /** @return the verb its log lines say it is served with here or there: an app runs, an address is served */
    @NonNull String runs();

    /**
     * @return the name of the server it moves or moved to as kept, its identity when none was: for the move's own
     *         work and the log alone; a reader is told it by {@link ServerSight#told}
     */
    @NonNull String movedToName(@NonNull Row row);

    /** @return the host it is served from here */
    @Nullable Integer hostId(@NonNull Row row);

    @NonNull Instant createdAt(@NonNull Row row);

    /** @return its sites as a move's plan carries them, read before anything of it is held (MovedSites) */
    @NonNull Map<String, Object> carry();

    /**
     * @return its sites as the move that holds it now sends them: which access lists move along stored first, then the
     *         carry made from that set (MovedSites.carryHeld)
     * @param carries the other server's ticket answer of what it lands
     */
    @NonNull Map<String, Object> carryHeld(@Nullable Object carries);

    /** @return what its move sent, read again from what that move stored, in the trash or not (MovedSites.carried) */
    @NonNull Map<String, Object> carried();

    /** @return the names its move sent, as {@code carried} names them, with those of what moved along with it */
    default @NonNull List<String> movedHostnames(@NonNull Map<String, Object> carried) {
        return MovedSites.hostnames(carried);
    }

    /** @return its code here, null when it holds none */
    default @Nullable String code() {
        return RecordCodes.codeUnjudged(model(), String.valueOf(id()));
    }

    /** @return its record while it is stored as leaving here, in the trash or not, null once it is not */
    default @Nullable Row leaving() {
        Row row = row();
        return row != null && fact(row, Fact.MOVE_TO) != null ? row : null;
    }

    /**
     * @return its record that landed here from {@code source}, trashed or not, null for none: positive evidence of a
     *         landing stays evidence, but a leftover of a later move away from here is no landing
     */
    default @Nullable Row landedFrom(@NonNull String source) {
        Row row = row();
        return row != null && source.equals(fact(row, Fact.MOVED_FROM)) && fact(row, Fact.MOVE_FROM) == null
            && !(trashed(row) && (fact(row, Fact.MOVE_TO) != null || fact(row, Fact.MOVED_TO) != null)) ? row : null;
    }

    /** @return the record a finished move away left of it in this server's trash, null for none */
    default @Nullable Row leftover() {
        Row row = row();
        return row != null && trashed(row) && fact(row, Fact.MOVED_TO) != null ? row : null;
    }

    /**
     * Takes it out of service here once it is served on {@code target}: what serves it, and what it holds here; each
     * step reads what is left first, so a retire asked again finishes what one before left.
     *
     * @param record   its record as the move read it
     * @param caller   the person whose move this is; null for the settle the system runs
     * @param carried  what the move carried of its sites
     * @param outcome  where the outcome's sentences of it go
     */
    void retire(@NonNull Row record, @NonNull String code, @NonNull Set<String> moved, @Nullable AccessContext caller,
                boolean forwarding, @NonNull Map<String, Object> carried, @NonNull String target,
                @NonNull List<Microcopy> outcome);

    /**
     * Stores it as served here again after a move that did not land.
     *
     * @param statusBefore the app's status before the move, which it gets back; null for a settle, which starts an app
     *                     it stopped
     */
    void hereAgain(@NonNull Row record, @Nullable String statusBefore);

    /**
     * Takes back what a landing here that never finished made of it.
     *
     * @param person the person the move runs for, null for the system's settle
     * @return whether nothing of it is left
     */
    boolean takeBack(@Nullable AccessContext person);

    /** Deletes for good its leftover {@code leftover}, as the trash's own delete for good, as {@code person}. */
    void purge(@NonNull Row leftover, @NonNull AccessContext person);

    /** @return what the outcome says of its leftover {@code server} deleted for good as it landed there again */
    @NonNull Microcopy leftoverReplaced(@NonNull String server);

    /**
     * Adds what a retire of sites said: each certificate kept here, its moved names taken off now or, while they are
     * forwarded, at the forward's end; and each copy carried there.
     */
    static void said(@NonNull List<String> certificatesKept, boolean forwarding,
                     @NonNull Map<String, Object> carried, @NonNull String target,
                     @NonNull List<Microcopy> outcome) {
        for (String kept : certificatesKept) {
            outcome.add(HohenheimMicrocopy.INSTANCE_MIGRATE.of(forwarding ? "move_server_certificate_kept_forwarded"
                : "move_server_certificate_kept").withArg("certificate", kept));
        }
        outcome.addAll(MovedSites.carriedCopies(carried, target));
    }
}
