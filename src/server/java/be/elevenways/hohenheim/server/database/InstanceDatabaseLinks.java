package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.zenit.common.orm.model.DoomedRows;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.cms.CmsSupport;
import be.elevenways.hohenheim.server.docker.InstanceDatabaseNetworks;
import be.elevenways.hohenheim.server.orm.PendingDeletes;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.RemoveFromDatasource;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.QueryBuilder;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The RECORD half of instance-database attachments: which live workloads depend on a
 * database, and the explicit cleanup a soft delete does not do for us.
 *
 * AIDEV-NOTE: ATTACHING does NO daemon work on purpose. The credentials only enter a
 * workload's environment when {@code InstanceService.resolve} derives them, which happens
 * at the next deploy -- so joining the link network at attach time would open reachability
 * for an environment that does not yet name the database. Row first, converge on deploy, in
 * both tiers. DETACHING is NOT the mirror of that and never was: see {@link #install}.
 */
public final class InstanceDatabaseLinks {

    private static boolean installed;

    private InstanceDatabaseLinks() {
    }

    /**
     * Install the DETACH sweep: dropping an attachment row revokes the workload's
     * reachability at the daemon immediately, on every delete path (admin form, API,
     * criteria delete), not at some later deploy.
     *
     * AIDEV-NOTE: the site lane sweeps in {@code SiteReleases.completeDrain} instead,
     * because a site detach changes the release FINGERPRINT and therefore mints a new
     * release seconds later -- "the next converge" is immediate there. An instance detach
     * triggers no converge at all, so the same deferral would leave a running container
     * dialling a database whose authorization row is gone, indefinitely. Attaching stays
     * deferred (fail-CLOSED: no credential is in the environment yet); detaching cannot
     * be, because deferring it fails OPEN. That asymmetry, not symmetry with attach, is
     * why this is a write hook.
     *
     * AIDEV-NOTE: a sweep that fails is LOGGED, not thrown -- the site lane's precedent
     * (it records a WARNING step and completes the release). The leftover is not lost:
     * with its attachment row gone the link network classifies as ORPHANED, so the
     * reconciler surfaces it and OrphanActions removes it. That safety net only became
     * true when the reconciler learned the instance_database branch; the two fixes are
     * one batch for that reason.
     */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        // Captured BEFORE the delete because the sweep runs AFTER it: the sweep reads
        // the surviving rows to decide what stays, and the doomed row must be gone by
        // then or it would vote to keep its own network.
        DoomedRows.handOverInDeletesDatasource(InstanceDatabaseModel.SCHEMA, context -> {
            Set<Integer> detached = new LinkedHashSet<>();
            context.eachDoomedRow(row -> {
                Integer instanceId = row.get(InstanceDatabaseModel.INSTANCE_ID);
                if (instanceId != null) {
                    detached.add(instanceId);
                }
            });
            return detached.isEmpty() ? null : detached;
        }, (context, detached) -> {
            for (Integer instanceId : detached) {
                InstanceDatabaseNetworks.sweepFor(instanceId, false);
            }
        });
        // The DATABASE side of the same rows: a database still attached to a LIVE workload
        // refuses to go (the workload keeps injected credentials pointing at a dead engine
        // with nothing saying why), and one that is not takes its attachment rows with it --
        // through this model's own hooks above, so the link networks come down too.
        // Correlated over the pending delete's criteria: every delete lane, no re-read.
        DatabaseModel.SCHEMA.addBeforeRemoveHook(context -> {
            refuseWhileAttachedToLiveWorkloads(context);
            PendingDeletes.deleteDependents(Models.get(InstanceDatabaseModel.class),
                InstanceDatabaseModel.DATABASE, context);
        });
        // A link that newly names a database is refused while the database is in a move, a dump or a restore
        // (database_busy): an app attached during its move would join a copy that is about to stop serving.
        // AIDEV-NOTE: the deploy's own stamp (stampDeployed) is a hook-free update and never reaches this.
        InstanceDatabaseModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row == null) {
                return;
            }
            Row stored = StoredRows.of(Models.get(InstanceDatabaseModel.class), row);
            Integer named = row.afterWrite(InstanceDatabaseModel.DATABASE_ID, stored);
            if (named != null && (stored == null || !named.equals(stored.get(InstanceDatabaseModel.DATABASE_ID)))) {
                DatabaseContentLock.requireIdleOrHeldHere(named);
            }
        });
        // The databases an app a move to another server took out of service keeps go to the trash with it and come
        // back out with it, in the app's own write.
        InstanceModel.SCHEMA.addBeforeWriteHook(InstanceDatabaseLinks::databasesFollowTheApp);
    }

    /**
     * Takes the databases an app a move to another server took out of service keeps into the trash with it, and back
     * out of the trash with it.
     *
     * AIDEV-NOTE: the app's trash and untrash are one transaction each (ChargedModel makes every instance save atomic),
     * so its databases go and come back with it or not at all. An app deleted here, whose record names no server it
     * moved to, dropped its attachments before its trash ({@link #deleteForInstance}): its databases stay live, as a
     * person's delete always left them.
     */
    private static void databasesFollowTheApp(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null || !row.isWritten(InstanceModel.DELETED_AT)) {
            return;
        }
        Row stored = StoredRows.of(Models.get(InstanceModel.class), row);
        boolean trashing = row.get(InstanceModel.DELETED_AT.getName()) != null;
        if (stored == null || trashing == InstanceModel.SOFT_DELETE.isTrashed(stored)
                || (trashing && stored.get(InstanceModel.MOVE_TO) == null)) {
            return;
        }
        int appId = stored.get(InstanceModel.ID);
        // A release carries no attachment of its own: its application's are the application's.
        if (ApplicationReleases.linkOwnerOf(stored) != appId) {
            return;
        }
        List<Integer> ids = new ArrayList<>();
        for (Row link : Models.get(InstanceDatabaseModel.class).findByInstanceId(appId)) {
            Integer databaseId = link.get(InstanceDatabaseModel.DATABASE_ID);
            if (databaseId != null) {
                ids.add(databaseId);
            }
        }
        if (ids.isEmpty()) {
            return;
        }
        DatabaseModel databases = Models.get(DatabaseModel.class);
        // The databases' writes ride the app's, whose own gates already ran.
        TenantWrites.inAuthorizedOperation(() -> {
            if (trashing) {
                for (Row database : databases.find().noCache().where(DatabaseModel.ID.in(ids)).all()) {
                    DatabaseModel.SOFT_DELETE.trash(database);
                }
                return;
            }
            List<Row> trashed = databases.find().onlyTrashed().noCache().where(DatabaseModel.ID.in(ids)).all();
            if (!trashed.isEmpty()) {
                DatabaseModel.SOFT_DELETE.restoreAll(trashed, Change.PLAIN);
            }
        });
    }

    /**
     * @throws Violations {@code database_in_use} naming the database and the live workloads
     *         still attached to it
     */
    private static void refuseWhileAttachedToLiveWorkloads(@NonNull RemoveFromDatasource context) {
        List<Row> live = Models.get(InstanceDatabaseModel.class).find()
            .where(PendingDeletes.dependents(InstanceDatabaseModel.DATABASE, context))
            // A relation hop runs no find hook, so the trash half is spelled (by the behaviour).
            .where(Criteria.related(InstanceDatabaseModel.INSTANCE, InstanceModel.SOFT_DELETE.isNotTrashed()))
            .all();
        if (live.isEmpty()) {
            return;
        }
        Row database = live.get(0).get(InstanceDatabaseModel.DATABASE);
        List<String> names = new ArrayList<>();
        for (Row link : live) {
            Row instance = link.get(InstanceDatabaseModel.INSTANCE);
            if (instance != null) {
                names.add(String.valueOf((Object) instance.get(InstanceModel.NAME)));
            }
        }
        throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("database_in_use")
            .withArg("name", database != null ? String.valueOf(TenantDatabases.shownName(database)) : "")
            .withArg("workloads", String.join(", ", names)));
    }

    /**
     * The databases attached to the app, in link order (an application's are its own, whichever release serves); a
     * trashed app's include those in the trash with it.
     */
    public static @NonNull List<Row> databasesOf(@NonNull Row app) {
        List<Integer> ids = new ArrayList<>();
        for (Row link : Models.get(InstanceDatabaseModel.class).findByInstanceId(ApplicationReleases.linkOwnerOf(app))) {
            Integer databaseId = link.get(InstanceDatabaseModel.DATABASE_ID);
            if (databaseId != null) {
                ids.add(databaseId);
            }
        }
        List<Row> databases = new ArrayList<>();
        if (ids.isEmpty()) {
            return databases;
        }
        Map<Integer, Row> byId = new HashMap<>();
        QueryBuilder<Row> query = Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.in(ids));
        for (Row database : (InstanceModel.SOFT_DELETE.isTrashed(app) ? query.withTrashed() : query).all()) {
            byId.put(database.get(DatabaseModel.ID), database);
        }
        for (Integer id : ids) {
            Row database = byId.get(id);
            if (database != null) {
                databases.add(database);
            }
        }
        return databases;
    }

    /**
     * WHY this instance may not be deployed right now, database-wise: the first attached
     * database that is not {@code active}, named with its state (and, when it failed, with
     * its failure reason); null when every attached database can serve the workload.
     *
     * AIDEV-NOTE: THE one resolver behind both halves of the dead-button-plus-refusal
     * shape -- {@code InstanceActions.deployAction}'s unavailableWhen and
     * {@link #requireReady} -- so the button and the POST
     * can never disagree. It exists because {@link DatabaseEnvInjection} FAIL-SOFTS: a
     * database that is still provisioning contributes NO variables, the workload boots
     * without its credentials and looks healthy, and the only trace is an attention item
     * (the WordPress template lane made this reachable in one click).
     *
     * AIDEV-NOTE: deliberately NOT widened past the RECORD's status. A link whose database
     * record is gone stays fail-soft (injection logs {@code record_missing}), because
     * refusing every deploy of a workload whose database someone deleted would leave the
     * operator no way to bring it back up; and an active database whose CONTAINER is not
     * running is left to the injection lane too -- that answer needs a daemon roundtrip
     * and would race the deploy that is about to start the engine's own host anyway.
     */
    public static @Nullable Microcopy notReadyReason(int instanceId) {
        return notReadyReasons(List.of(instanceId)).get(instanceId);
    }

    /**
     * Refuses a deploy while an attached managed database is not {@code active}, in {@link #notReadyReason}'s words;
     * every deploy lane asks it of the record its environment derives from (an application's, never its release's).
     *
     * @throws Violations {@code database_not_ready}
     */
    public static void requireReady(int instanceId) {
        Microcopy reason = notReadyReason(instanceId);
        if (reason != null) {
            throw Violations.ofForm(reason);
        }
    }

    /**
     * {@link #notReadyReason} for several instances, read in two queries however many are asked: what a placed
     * deploy refuses a page of rows for before any run starts.
     *
     * @return per asked instance with a database that is not ready, the reason naming its first such database
     */
    public static @NonNull Map<Integer, Microcopy> notReadyReasons(@NonNull Collection<Integer> instanceIds) {
        Map<Integer, Microcopy> reasons = new HashMap<>();
        Linked linked = linkedOf(instanceIds);
        for (Row link : linked.links()) {
            Integer instanceId = link.get(InstanceDatabaseModel.INSTANCE_ID);
            Row database = linked.databaseOf(link);
            if (instanceId == null || database == null || reasons.containsKey(instanceId)) {
                continue;
            }
            Microcopy reason = notReadyReasonOf(database);
            if (reason != null) {
                reasons.put(instanceId, reason);
            }
        }
        return reasons;
    }

    /**
     * The credential generation ({@link DatabaseModel#CREDENTIAL_GENERATION}) each of the instance's attachments
     * stands at now, by link id: what a deploy reads BEFORE it derives its environment and records once it succeeded
     * ({@link #stampDeployed}).
     *
     * AIDEV-NOTE: read before the derivation on purpose. A password change landing between this read and the
     * environment's derivation leaves the older generation recorded, so the workload asks for one restart too many;
     * read after, it would record a generation whose password the workload may not hold, and ask for none.
     */
    public static @NonNull Map<Integer, Integer> credentialGenerations(int instanceId) {
        Map<Integer, Integer> generations = new LinkedHashMap<>();
        Linked linked = linkedOf(List.of(instanceId));
        for (Row link : linked.links()) {
            Row database = linked.databaseOf(link);
            if (database != null) {
                generations.put(link.get(InstanceDatabaseModel.ID), DatabaseModel.credentialGenerationOf(database));
            }
        }
        return generations;
    }

    /**
     * Record on each attachment the credential generation a deploy that succeeded was derived from
     * ({@link #credentialGenerations}): one hook-free set write per distinct generation, the way a deploy's status
     * stamp is written, since it is the deploy's bookkeeping and no attachment edit.
     */
    public static void stampDeployed(@NonNull Map<Integer, Integer> generations) {
        Map<Integer, List<Integer>> linksByGeneration = new LinkedHashMap<>();
        generations.forEach((linkId, generation) ->
            linksByGeneration.computeIfAbsent(generation, key -> new ArrayList<>()).add(linkId));
        InstanceDatabaseModel links = Models.get(InstanceDatabaseModel.class);
        linksByGeneration.forEach((generation, linkIds) -> links.find()
            .where(InstanceDatabaseModel.ID.in(linkIds))
            .assign(InstanceDatabaseModel.DEPLOYED_GENERATION, generation)
            .bypassBehaviours()
            .updateAll());
    }

    /**
     * Per instance: its first attached database whose password changed after the instance was last deployed (the
     * attachment's {@link InstanceDatabaseModel#DEPLOYED_GENERATION} behind the database's generation), so the running
     * workload still holds the old one. Two queries however many instances are asked.
     *
     * @return instance id to that database's row; an instance whose attachments are all current is absent
     */
    public static @NonNull Map<Integer, Row> staleCredentials(@NonNull Collection<Integer> instanceIds) {
        Map<Integer, Row> stale = new HashMap<>();
        Linked linked = linkedOf(instanceIds);
        for (Row link : linked.links()) {
            Integer instanceId = link.get(InstanceDatabaseModel.INSTANCE_ID);
            Row database = linked.databaseOf(link);
            if (instanceId == null || database == null || stale.containsKey(instanceId)) {
                continue;
            }
            if (InstanceDatabaseModel.deployedGenerationOf(link) < DatabaseModel.credentialGenerationOf(database)) {
                stale.put(instanceId, database);
            }
        }
        return stale;
    }

    /**
     * The attachments of some instances, oldest first, and the databases they name.
     *
     * @param links       the attachment rows, in id order
     * @param databases   the named database rows by id
     */
    private record Linked(@NonNull List<Row> links, @NonNull Map<Integer, Row> databases) {

        @Nullable Row databaseOf(@NonNull Row link) {
            return this.databases.get(link.get(InstanceDatabaseModel.DATABASE_ID));
        }
    }

    /** @return the asked instances' attachments and their databases, in two queries */
    private static @NonNull Linked linkedOf(@NonNull Collection<Integer> instanceIds) {
        DatabaseModel databases = Models.get(DatabaseModel.class);
        InstanceDatabaseModel links = Models.get(InstanceDatabaseModel.class);
        if (databases == null || links == null || instanceIds.isEmpty()) {
            return new Linked(List.of(), Map.of());
        }
        List<Row> linked = links.find().where(InstanceDatabaseModel.INSTANCE_ID.in(List.copyOf(instanceIds)))
            .orderBy(InstanceDatabaseModel.ID, SortOrder.ASC).all();
        Set<Integer> databaseIds = new LinkedHashSet<>();
        for (Row link : linked) {
            Integer databaseId = link.get(InstanceDatabaseModel.DATABASE_ID);
            if (databaseId != null) {
                databaseIds.add(databaseId);
            }
        }
        Map<Integer, Row> databaseById = new HashMap<>();
        if (!databaseIds.isEmpty()) {
            for (Row database : databases.find().where(DatabaseModel.ID.in(List.copyOf(databaseIds))).all()) {
                databaseById.put(database.get(DatabaseModel.ID), database);
            }
        }
        return new Linked(linked, databaseById);
    }

    /** @return why this database keeps a workload from deploying, or null when it is active */
    private static @Nullable Microcopy notReadyReasonOf(@NonNull Row database) {
        String status = database.get(DatabaseModel.STATUS);
        if (DatabaseModel.STATUS_ACTIVE.equals(status)) {
            return null;
        }
        String name = String.valueOf((Object) database.get(DatabaseModel.NAME));
        String failure = database.get(DatabaseModel.FAILURE_REASON);
        if (DatabaseModel.STATUS_FAILED.equals(status) && failure != null && !failure.isBlank()) {
            return HohenheimMicrocopy.VIOLATIONS.of("database_not_ready")
                .withFilter("state", DatabaseModel.STATUS_FAILED)
                .withArg("name", name)
                .withArg("reason", HohenheimViolations.storedMessage(failure));
        }
        return HohenheimMicrocopy.VIOLATIONS.of("database_not_ready")
            .withArg("name", name)
            .withArg("state", String.valueOf(status));
    }

    /**
     * The NAMES of the live (non-deleted) instances a database is attached to: what a
     * destroy has to refuse for. A link to an already soft-deleted instance is debris and
     * names nobody.
     */
    public static @NonNull List<String> liveInstanceNames(int databaseId) {
        List<String> names = new ArrayList<>();
        for (Row instance : liveInstances(databaseId)) {
            names.add(String.valueOf((Object) instance.get(InstanceModel.NAME)));
        }
        return names;
    }

    /**
     * {@link #liveInstances} for every database at once, in two queries: what a list of databases reads per page
     * instead of two queries per row.
     *
     * @return database id to its live instance rows, in link order; a database without one is absent
     */
    public static @NonNull Map<Integer, List<Row>> liveInstancesByDatabase() {
        return liveInstancesOver(Models.get(InstanceDatabaseModel.class).find().all());
    }

    /**
     * {@link #liveInstancesByDatabase} narrowed to the asked databases: the read a batch of databases (a list's dead
     * delete) makes, two queries whatever the number of rows.
     *
     * @return database id to its live instance rows, in link order; a database without one is absent
     */
    public static @NonNull Map<Integer, List<Row>> liveInstancesAmong(@NonNull Collection<Integer> databaseIds) {
        return databaseIds.isEmpty() ? Map.of() : liveInstancesOver(Models.get(InstanceDatabaseModel.class).find()
            .where(InstanceDatabaseModel.DATABASE_ID.in(databaseIds)).all());
    }

    private static @NonNull Map<Integer, List<Row>> liveInstancesOver(@NonNull List<Row> links) {
        return InstanceModel.groupedLive(links, InstanceDatabaseModel.INSTANCE_ID,
            (link, instance) -> link.get(InstanceDatabaseModel.DATABASE_ID), (link, instance) -> instance);
    }

    /** The live (non-deleted) instance ROWS a database is attached to, in link order. */
    public static @NonNull List<Row> liveInstances(int databaseId) {
        InstanceModel instances = Models.get(InstanceModel.class);
        List<Row> live = new ArrayList<>();
        for (Row link : Models.get(InstanceDatabaseModel.class).findByDatabaseId(databaseId)) {
            Row instance = instances.find()
                .where(InstanceModel.ID.eq(link.get(InstanceDatabaseModel.INSTANCE_ID)))
                .first();
            if (instance != null) {
                live.add(instance);
            }
        }
        return live;
    }

    /**
     * Drop every attachment of one instance and remove its link networks; an app a move to another server takes out of
     * service keeps its attachments, so its databases stay with it in the trash.
     *
     * AIDEV-NOTE: called EXPLICITLY from {@code InstanceService.destroy}, because destroy
     * SOFT-deletes the instance row and a soft delete fires no remove hooks -- the
     * {@code GameDomains.deleteForInstance} precedent. Without this the rows would keep a
     * destroyed workload named in the database's in-use refusal forever, so the tenant
     * could never destroy the database either.
     *
     * AIDEV-NOTE: the kept links of an app that moved away (its record names where it went, InstanceModel.MOVE_TO)
     * are what ties its databases, in the trash with it, to its leftover there: its delete for good removes them
     * (CarriedDatabases.purgeLeftBehind), a move back over it replaces them. A trashed workload is never named in the
     * in-use refusal, so they never keep a database from its own delete.
     */
    public static void deleteForInstance(int instanceId) {
        InstanceDatabaseModel links = Models.get(InstanceDatabaseModel.class);
        Row instance = Models.get(InstanceModel.class).find().withTrashed().noCache()
            .where(InstanceModel.ID.eq(instanceId)).first();
        // AIDEV-NOTE: NO "no rows, nothing to do" shortcut. An instance whose links were
        // detached earlier still owns their link NETWORKS at the daemon if any detach
        // sweep ever failed, and skipping the sweep here was the last moment in the
        // record's life anything would have reclaimed them.
        if (instance == null || instance.get(InstanceModel.MOVE_TO) == null) {
            links.find().where(InstanceDatabaseModel.INSTANCE_ID.eq(instanceId)).delete();
        }
        // Rows gone first, then the daemon: the sweep reads the rows to decide what
        // survives, and the container is already destroyed by the time this runs.
        InstanceDatabaseNetworks.sweepFor(instanceId, true);
    }

}
