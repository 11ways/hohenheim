package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.ArtifactOperationModel;
import be.elevenways.hohenheim.model.ArtifactSourceModel;
import be.elevenways.hohenheim.model.BuildHookModel;
import be.elevenways.hohenheim.model.BuildOperationModel;
import be.elevenways.hohenheim.model.GameProxyBackendModel;
import be.elevenways.hohenheim.model.GeneratedRowsHoldNoData;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceLogModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.model.PreviewDeploymentModel;
import be.elevenways.hohenheim.model.ReleaseOperationModel;
import be.elevenways.hohenheim.model.WebhookDeliveryModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.application.ArtifactDeploys;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.cluster.MoveForwards;
import be.elevenways.hohenheim.server.database.CarriedDatabases;
import be.elevenways.hohenheim.server.orm.GeneratedRows;
import be.elevenways.hohenheim.server.sandbox.Computers;
import be.elevenways.hohenheim.server.sandbox.SandboxFolders;
import be.elevenways.hohenheim.server.sandbox.SandboxKeys;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.SubjectArity;
import be.elevenways.zenit.common.orm.behaviour.SoftDeleteBehaviour;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.KeyedRows;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.Applicability;
import be.elevenways.zenit.server.operation.LifecycleMetadata;
import be.elevenways.zenit.server.operation.ModelLifecycleOperations;
import be.elevenways.zenit.server.operation.OperationCall;
import be.elevenways.zenit.server.operation.OperationTold;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The Trash's verbs of an app and the releases its deploys made: its restore, and its permanent delete, where its
 * snapshots and folders with the data in them are deleted, its record and every row naming it go, and its backups stay,
 * each until its own delete (Jelle's ruling 2026-12-03: "And yes, backups should stay").
 *
 * AIDEV-NOTE: a backup row outlives the app it was taken of, so its {@code instance_id} is set to null as the app's
 * row goes (the column is nullable for exactly this); an operator still reads, restores into a new app and deletes it
 * by its code. The folders are deleted inside the purge's transaction, before the row: a purge refused after them
 * leaves an app in the trash with no data, which is what a delete with data leaves, never a row gone with its data on
 * the disk unnamed.
 *
 * AIDEV-NOTE: a restore brings back the record its delete trashed, stopped, and nothing its delete took (its container,
 * its database attachments, schedules and game addresses; its sites stay disabled): said in its answer, never left to
 * be found out. Only an app a person made comes back on its own: a generated row (a database's engine, a stack's
 * service) comes back with its owner or not at all.
 *
 * AIDEV-NOTE: an app's releases, and its previews', go with it: they are rows in the trash its delete put there, each
 * holding a copy of its variables, and nothing is left to give them back to. An app purged before 2026-12-24 left
 * them; the Docker reconcile's sweep takes those ({@link #purgeLeftReleases}).
 *
 * AIDEV-NOTE: the delete for good takes every trashed row, generated ones too, but a generated row only where its owner
 * leaves it ({@link #keptByOwner}): an owner that is gone; a live owner holding another live row of its own, so this
 * one is a leftover; or a live owner whose rows hold none of its data ({@link GeneratedRowsHoldNoData}: a stack
 * service, a shared database, whose old dedicated engine a move left is an old copy only). An owner in the trash keeps
 * it (they come back together), and so does a live owner it is the only row of that holds its data (a dedicated
 * database's engine). Found on Feeny 2026-12-06: the trashed engine and stack-service rows their owners left (instances
 * 3 and 26 to 28) were listed nowhere and deletable by nothing, as the purge took only a person's apps.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class InstancePurges {

    /**
     * Whether the Trash's delete for good applies: trashed, and not kept by its owner; judged for a Trash page in two
     * reads per owning model.
     */
    private static final Applicability<Row> PURGEABLE = Applicability.batch((apps, access, source) -> {
        Set<Integer> kept = keptByOwner(apps);
        List<Boolean> verdicts = new ArrayList<>(apps.size());
        for (Row app : apps) {
            verdicts.add(InstanceModel.SOFT_DELETE.isTrashed(app)
                && !kept.contains((Integer) app.get(InstanceModel.ID)));
        }
        return verdicts;
    });

    /**
     * The generated rows among {@code apps} their owner keeps: an owner in the trash, or a live one this is the only
     * row of while its rows hold its data. Per owning model one read of its rows (trashed included) and, where its
     * rows hold data, one of the live rows it owns.
     *
     * @return their instance ids; an owner of a model this build does not know keeps its row, which is never deleted
     *         on a guess
     */
    @SuppressWarnings("unchecked")
    private static @NonNull Set<Integer> keptByOwner(@NonNull Collection<? extends Row> apps) {
        Map<String, Set<Integer>> ownersByModel = new HashMap<>();
        for (Row app : apps) {
            String model = app.get(InstanceModel.GENERATED_FOR_MODEL);
            Integer owner = app.get(InstanceModel.GENERATED_FOR_ID);
            if (app.get(InstanceModel.GENERATED_BY) != null && model != null && owner != null) {
                ownersByModel.computeIfAbsent(model, ignored -> new HashSet<>()).add(owner);
            }
        }
        Map<String, Set<Integer>> keeping = new HashMap<>();
        ownersByModel.forEach((token, ids) -> {
            Identifier modelId = Identifier.tryParse(token);
            Model model = modelId == null ? null : Models.get(modelId);
            if (model == null) {
                keeping.put(token, ids);
                return;
            }
            // Every owning model is keyed by an integer id (GENERATED_FOR_ID), so its key field takes these as-is.
            Field<Object, ?> key = (Field<Object, ?>) model.getPrimaryKeyField();
            Set<Integer> live = new HashSet<>();
            Set<Integer> holding = new HashSet<>();
            Set<Integer> owners = new HashSet<>();
            for (Row owner : model.find().withTrashed().noCache().where(key.in(List.<Object>copyOf(ids))).all()) {
                if (model.getPrimaryKeyValue(owner) instanceof Number id) {
                    owners.add(id.intValue());
                    if (!trashed(model, owner)) {
                        live.add(id.intValue());
                        if (!(model instanceof GeneratedRowsHoldNoData none) || !none.rowsHoldNoDataOf(owner)) {
                            holding.add(id.intValue());
                        }
                    }
                }
            }
            Set<Integer> keeps = new HashSet<>(owners);
            keeps.removeAll(live);
            if (!holding.isEmpty()) {
                Set<Integer> withLiveRow = new HashSet<>();
                for (Row row : Models.get(InstanceModel.class).find().noCache()
                        .where(InstanceModel.GENERATED_FOR_MODEL.eq(token))
                        .where(InstanceModel.GENERATED_FOR_ID.in(List.copyOf(holding))).all()) {
                    withLiveRow.add(row.get(InstanceModel.GENERATED_FOR_ID));
                }
                for (Integer owner : holding) {
                    if (!withLiveRow.contains(owner)) {
                        keeps.add(owner);
                    }
                }
            }
            keeping.put(token, keeps);
        });
        Set<Integer> kept = new HashSet<>();
        for (Row app : apps) {
            String model = app.get(InstanceModel.GENERATED_FOR_MODEL);
            Integer owner = app.get(InstanceModel.GENERATED_FOR_ID);
            if (model != null && owner != null && keeping.getOrDefault(model, Set.of()).contains(owner)) {
                kept.add(app.get(InstanceModel.ID));
            }
        }
        return kept;
    }

    /** @return whether {@code row} of {@code model} is in its trash; a model without one has none */
    private static boolean trashed(@NonNull Model model, @NonNull Row row) {
        SoftDeleteBehaviour trash = model.getSchema().getBehaviour(SoftDeleteBehaviour.class);
        return trash != null && trash.isTrashed(row);
    }

    /** Deletes a trashed app for good, from the trash: operator only, as every delete with data is. */
    public static final Operation<Row, Void, Integer> PURGE = ModelLifecycleOperations.declare(
        LifecycleMetadata.Role.PURGE, InstanceModel.REF, null, SubjectArity.ONE, HohenheimSources.OPERATOR,
        PURGEABLE, null, null, InstancePurges::purge);

    /** {@link #PURGE} of a selection of the Trash. */
    public static final Operation<Row, Void, Integer> PURGE_MANY = ModelLifecycleOperations.declare(
        LifecycleMetadata.Role.PURGE, InstanceModel.REF, null, SubjectArity.MANY, HohenheimSources.OPERATOR,
        PURGEABLE, null, null, InstancePurges::purge);

    /** Brings a trashed app back, stopped, from the Trash: operator only, as its permanent delete. */
    public static final Operation<Row, Void, Integer> RESTORE = ModelLifecycleOperations.declare(
        LifecycleMetadata.Role.RESTORE, InstanceModel.REF, null, SubjectArity.ONE, HohenheimSources.OPERATOR,
        InstancePurges::restorable, null, null, InstancePurges::restore);

    /** {@link #RESTORE} of a selection of the Trash. */
    public static final Operation<Row, Void, Integer> RESTORE_MANY = ModelLifecycleOperations.declare(
        LifecycleMetadata.Role.RESTORE, InstanceModel.REF, null, SubjectArity.MANY, HohenheimSources.OPERATOR,
        InstancePurges::restorable, null, null, InstancePurges::restore);

    private InstancePurges() {
    }

    /** Forces the class to load, so its operation and handler are attached before boot verifies them. */
    public static void init() {
        // The static initializer above does the work.
    }

    /** @return whether the app is in the trash and a person's, so it comes back on its own */
    private static boolean restorable(@NonNull Row app) {
        return InstanceModel.SOFT_DELETE.isTrashed(app) && InstanceOperationHandlers.authored(app);
    }

    /**
     * Untrashes the app through its model's save, so its write hooks judge it as any write (its quota slot booked
     * again,
     * a fixed MAC address no live machine holds), and says what stayed behind.
     */
    private static void restore(@NonNull Row app, @NonNull OperationCall<Row, Void> call) {
        InstanceModel.SOFT_DELETE.restore(app);
        OperationTold.tell(HohenheimMicrocopy.INSTANCE.of("app_restored_from_trash")
            .withArg("name", String.valueOf((Object) app.get(InstanceModel.NAME))));
    }

    private static void purge(@NonNull Row app, @NonNull OperationCall<Row, Void> call) {
        Purged purged = removeForGood(app);
        OperationTold.tell(HohenheimMicrocopy.INSTANCE.of("purged_for_good").withArg("count", purged.folders().size())
            .withArg("folders", String.join(", ", purged.folders())));
        if (!purged.databases().isEmpty()) {
            OperationTold.tell(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_databases_purged")
                .withArg("databases", String.join(", ", purged.databases())));
        }
        InstanceOperationHandlers.tellBackupsKept(purged.backups(), call.access());
    }

    /**
     * Deletes for good the trashed record of a move's landing that was taken back here, as the trash's delete for good
     * does, its releases with it: an arrival that never landed is no app anyone put in the trash, and nothing of it
     * stays.
     *
     * @return whether its record was in the trash and is gone; false for a record not (yet) in the trash
     * @throws RuntimeException when something of it would not go; the record stays in the trash then
     */
    static boolean purgeTakenBack(int instanceId) {
        Row app = Models.get(InstanceModel.class).find().withTrashed().noCache()
            .where(InstanceModel.ID.eq(instanceId)).first();
        if (app == null || !InstanceModel.SOFT_DELETE.isTrashed(app)) {
            return false;
        }
        removeForGood(app);
        return true;
    }

    /**
     * Deletes for good what an app's delete for good left before it took its releases with it: every release in the
     * trash whose app or preview is gone, and what such an owner's deploys and builds said. One that would not go is
     * logged and asked for again by the next sweep.
     *
     * AIDEV-NOTE: found on nightstrom 2026-12-24: the purge answered "its record and its variables", while each
     * release stayed in the trash as a row of its own with its own copy of those variables. The operations are read
     * before the owners, so a deploy of an app made meanwhile is never read as one whose app is gone.
     *
     * @return how many releases went
     */
    public static int purgeLeftReleases() {
        int gone = 0;
        for (Identifier owner : List.of(InstanceModel.MODEL_ID, PreviewDeploymentModel.MODEL_ID)) {
            String model = owner.toString();
            List<Row> releases = Models.get(InstanceModel.class).find().onlyTrashed()
                .where(InstanceModel.GENERATED_FOR_MODEL.eq(model)).only(InstanceModel.GENERATED_FOR_ID).all();
            Set<Integer> named = new HashSet<>();
            releases.forEach(release -> named.add(release.get(InstanceModel.GENERATED_FOR_ID)));
            Set<Integer> deployed = new HashSet<>();
            Models.get(ReleaseOperationModel.class).find().where(ReleaseOperationModel.FOR_MODEL.eq(model))
                .only(ReleaseOperationModel.FOR_ID).all()
                .forEach(operation -> deployed.add(operation.get(ReleaseOperationModel.FOR_ID)));
            Models.get(BuildOperationModel.class).find().where(BuildOperationModel.FOR_MODEL.eq(model))
                .only(BuildOperationModel.FOR_ID).all()
                .forEach(build -> deployed.add(build.get(BuildOperationModel.FOR_ID)));
            named.addAll(deployed);
            named.remove(null);
            Model owners = Models.get(owner);
            Set<Integer> left = new HashSet<>(named);
            left.removeAll(KeyedRows.byAsked(owners.find().withTrashed().noCache().only(), owners.getPrimaryKeyField(),
                named).keySet());
            for (Row release : releases) {
                if (left.contains((Integer) release.get(InstanceModel.GENERATED_FOR_ID))
                        && purgeLeft(release.get(InstanceModel.ID))) {
                    gone++;
                }
            }
            deployed.retainAll(left);
            forgetDeploys(owner, deployed);
        }
        return gone;
    }

    /** @return whether the release in the trash is gone for good, by the steps and in one transaction as any purge */
    private static boolean purgeLeft(int releaseId) {
        try {
            return Models.get(InstanceModel.class).getResolvedDatasource().inTransaction(
                () -> purgeTakenBack(releaseId));
        } catch (RuntimeException kept) {
            Blast.log("INSTANCE: release", releaseId, "of an app that is gone stays in the trash -",
                HohenheimViolations.reasonOf(kept));
            return false;
        }
    }

    /** What the deploys and the builds of owners that are gone for good said goes: nothing else ever prunes it. */
    private static void forgetDeploys(@NonNull Identifier owner, @NonNull Collection<Integer> ids) {
        Models.get(ReleaseOperationModel.class).forgetOwners(owner.toString(), ids);
        Models.get(BuildOperationModel.class).forgetOwners(owner.toString(), ids);
    }

    /**
     * @param previews the ids of the app's previews in the trash
     * @return the rows in the trash that the app's deploys and its previews' generated
     */
    private static @NonNull List<Row> releasesOf(int appId, @NonNull List<Integer> previews) {
        List<Row> releases = new ArrayList<>(ApplicationReleases.destroyedInstances(appId));
        if (!previews.isEmpty()) {
            releases.addAll(Models.get(InstanceModel.class).find().onlyTrashed().noCache()
                .where(InstanceModel.GENERATED_FOR_MODEL.eq(PreviewDeploymentModel.MODEL_ID.toString()))
                .where(InstanceModel.GENERATED_FOR_ID.in(previews)).all());
        }
        return releases;
    }

    /** What a delete for good removed, for its caller to say: the folders, the databases and the backups it kept. */
    private record Purged(@NonNull List<String> folders, @NonNull List<String> databases,
                          @NonNull List<String> backups) {
    }

    /** @return what the delete for good of the trashed app removed; a generated row's in the system's removal scope */
    private static @NonNull Purged removeForGood(@NonNull Row app) {
        if (InstanceOperationHandlers.authored(app)) {
            return purgeRow(app);
        }
        // A generated row is removed only in the system's removal scope (GeneratedRows): its owner left it here.
        Purged[] purged = {null};
        GeneratedRows.sweeping(() -> purged[0] = purgeRow(app));
        return purged[0];
    }

    /**
     * Refuses any removal of the app, a delete, a delete with its data or a purge, while a backup of it is being made or
     * sent, to whichever storage: that backup reads copies of its folders, a guest's from a snapshot Incus removes with
     * it (design BG8 2d). Its backups stay after, as every backup of it stays (design BG0 2c).
     *
     * @throws Violations naming the app
     */
    static void requireNotSending(@NonNull Row app) {
        Microcopy sending = InstanceBackups.sendingRefusal(app, "backup_sending_now");
        if (sending != null) {
            throw Violations.ofForm(sending);
        }
    }

    /**
     * Refuses a change the hold of a guest being sent to a Borg repository forbids: a data disk added or taken away,
     * whose snapshot the hold made or the backup's release removes by the guest's definition. A backup to a file storage
     * holds none: its guest was exported whole under its claim.
     *
     * @param words the refusal's key, naming the app as {@code name}
     * @throws Violations naming the app
     */
    static void requireNotHeldForBorg(@NonNull Row app, @NonNull String words) {
        if (BorgBackups.sending(app.get(InstanceModel.ID))) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of(words)
                .withArg("name", String.valueOf((Object) app.get(InstanceModel.NAME))));
        }
    }

    private static @NonNull Purged purgeRow(@NonNull Row app) {
        int id = app.get(InstanceModel.ID);
        requireNotSending(app);
        // Its computers, stopped since its trash, go for good now, their disks too; one its server keeps still names
        // it. Its trash withdrew its sandboxes; one its server kept then still names it (RESTRICT) and goes first.
        if (!Computers.removeAllOf(id)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("computers_not_removed"));
        }
        // Its own folders, kept since its trash, go for good after its computers; one its server keeps names it.
        if (!SandboxFolders.removeAllOf(id)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("folders_not_removed"));
        }
        if (!SandboxKeys.withdrawFrom(id)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("sandboxes_not_removed"));
        }
        // The databases a move to another server left with it go first: a delete for good removes them with it.
        List<String> databases;
        try {
            databases = new ArrayList<>(CarriedDatabases.purgeLeftBehind(app));
        } catch (IOException kept) {
            throw Violations.ofForm(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_databases_not_purged")
                .withArg("reason", HohenheimViolations.reasonOf(kept)));
        }
        List<String> backups = new ArrayList<>(InstanceOperationHandlers.backupKeys(id));
        // Its releases and its previews', in the trash since its delete, each hold a copy of its variables: they go
        // before the app they were made for, as their own delete for good would take them.
        List<Integer> previews = Models.get(PreviewDeploymentModel.class).find().onlyTrashed().noCache()
            .where(PreviewDeploymentModel.APPLICATION_ID.eq(id)).all().stream()
            .map(preview -> (Integer) preview.get(PreviewDeploymentModel.ID)).toList();
        List<String> removed = new ArrayList<>();
        for (Row release : releasesOf(id, previews)) {
            Purged gone = removeForGood(release);
            removed.addAll(gone.folders());
            databases.addAll(gone.databases());
            backups.addAll(gone.backups());
        }
        InstanceSnapshots snapshots = new InstanceSnapshots();
        for (Row snapshot : Models.get(InstanceSnapshotModel.class).find()
                .where(InstanceSnapshotModel.INSTANCE_ID.eq(id)).all()) {
            snapshots.delete(snapshot.get(InstanceSnapshotModel.ID));
        }
        removed.addAll(InstanceService.removeEverythingKept(app));
        // Its backups stay, each until its own delete: they keep their rows and name no app any more.
        Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.INSTANCE_ID.eq(id))
            .assign(InstanceBackupModel.INSTANCE_ID, null).updateAll();
        Models.get(InstanceFileModel.class).find().where(InstanceFileModel.INSTANCE_ID.eq(id)).delete();
        Models.get(InstanceLogModel.class).find().where(InstanceLogModel.INSTANCE_ID.eq(id)).delete();
        Models.get(InstanceDeviceModel.class).find().where(InstanceDeviceModel.INSTANCE_ID.eq(id)).delete();
        // Its attachments never outlive it: a database it was attached to stays, no longer naming it.
        Models.get(InstanceDatabaseModel.class).find().where(InstanceDatabaseModel.INSTANCE_ID.eq(id)).delete();
        Models.get(WebhookDeliveryModel.class).find().where(WebhookDeliveryModel.INSTANCE_ID.eq(id)).delete();
        Models.get(BuildHookModel.class).find().where(BuildHookModel.INSTANCE_ID.eq(id)).delete();
        Models.get(ArtifactOperationModel.class).find().where(Criteria.or(
            ArtifactOperationModel.APPLICATION_ID.eq(id), ArtifactOperationModel.INSTANCE_ID.eq(id))).delete();
        Models.get(ArtifactSourceModel.class).find().where(ArtifactSourceModel.APPLICATION_ID.eq(id)).delete();
        Models.get(GameProxyBackendModel.class).find().where(Criteria.or(
            GameProxyBackendModel.PROXY_INSTANCE_ID.eq(id), GameProxyBackendModel.BACKEND_INSTANCE_ID.eq(id))).delete();
        // A preview of the app its delete reclaimed is in the trash naming it still.
        PreviewDeploymentModel.SOFT_DELETE.forceDeleteWhere(Models.get(PreviewDeploymentModel.class), Criteria.or(
            Criteria.and(PreviewDeploymentModel.APPLICATION_ID.eq(id), PreviewDeploymentModel.SOFT_DELETE.isTrashed()),
            PreviewDeploymentModel.INSTANCE_ID.eq(id)));
        forgetDeploys(InstanceModel.MODEL_ID, List.of(id));
        forgetDeploys(PreviewDeploymentModel.MODEL_ID, previews);
        // What a move away left here forwards no more once it is gone: its kept certificates go with the forward.
        MoveForwards.end(id);
        if (InstanceModel.SOFT_DELETE.forceDeleteWhere(Models.get(InstanceModel.class),
                Criteria.and(InstanceModel.ID.eq(id), InstanceModel.SOFT_DELETE.isTrashed())) != 1) {
            throw new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "the trashed app " + id + " moved before its purge");
        }
        // The programs uploaded for it are named by nothing once its rows are gone, and only then.
        Models.get(InstanceModel.class).getResolvedDatasource().afterCommit(() -> ArtifactDeploys.discard(id));
        return new Purged(removed, databases, backups);
    }
}
