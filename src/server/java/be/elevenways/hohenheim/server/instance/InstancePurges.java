package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.ArtifactOperationModel;
import be.elevenways.hohenheim.model.ArtifactSourceModel;
import be.elevenways.hohenheim.model.BuildHookModel;
import be.elevenways.hohenheim.model.GameProxyBackendModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceLogModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.model.PreviewDeploymentModel;
import be.elevenways.hohenheim.model.WebhookDeliveryModel;
import be.elevenways.hohenheim.server.cluster.MoveForwards;
import be.elevenways.hohenheim.server.database.CarriedDatabases;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.SubjectArity;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.LifecycleMetadata;
import be.elevenways.zenit.server.operation.ModelLifecycleOperations;
import be.elevenways.zenit.server.operation.OperationCall;
import be.elevenways.zenit.server.operation.OperationTold;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.util.List;

/**
 * The Trash's verbs of an app: its restore, and its permanent delete, where its snapshots and folders with the data in
 * them are deleted, its record and every row naming it go, and its backups stay, each until its own delete (Jelle's
 * ruling 2026-12-03: "And yes, backups should stay").
 *
 * AIDEV-NOTE: a backup row outlives the app it was taken of, so its {@code instance_id} is set to null as the app's
 * row goes (the column is nullable for exactly this); an operator still reads, restores into a new app and deletes it
 * by its code. The folders are deleted inside the purge's transaction, before the row: a purge refused after them
 * leaves an app in the trash with no data, which is what a delete with data leaves, never a row gone with its data on
 * the disk unnamed.
 *
 * AIDEV-NOTE: a restore brings back the record its delete trashed, stopped, and nothing its delete took (its container,
 * its database attachments, schedules and game addresses; its sites stay disabled): said in its answer, never left to
 * be found out. Both verbs take only an app a person made: a generated row is its owner's to bring back or delete.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class InstancePurges {

    /** Deletes a trashed app for good, from the trash: operator only, as every delete with data is. */
    public static final Operation<Row, Void, Integer> PURGE = ModelLifecycleOperations.declare(
        LifecycleMetadata.Role.PURGE, InstanceModel.REF, null, SubjectArity.ONE, HohenheimSources.OPERATOR,
        InstancePurges::inTrash, null, null, InstancePurges::purge);

    /** {@link #PURGE} of a selection of the Trash. */
    public static final Operation<Row, Void, Integer> PURGE_MANY = ModelLifecycleOperations.declare(
        LifecycleMetadata.Role.PURGE, InstanceModel.REF, null, SubjectArity.MANY, HohenheimSources.OPERATOR,
        InstancePurges::inTrash, null, null, InstancePurges::purge);

    /** Brings a trashed app back, stopped, from the Trash: operator only, as its permanent delete. */
    public static final Operation<Row, Void, Integer> RESTORE = ModelLifecycleOperations.declare(
        LifecycleMetadata.Role.RESTORE, InstanceModel.REF, null, SubjectArity.ONE, HohenheimSources.OPERATOR,
        InstancePurges::inTrash, null, null, InstancePurges::restore);

    /** {@link #RESTORE} of a selection of the Trash. */
    public static final Operation<Row, Void, Integer> RESTORE_MANY = ModelLifecycleOperations.declare(
        LifecycleMetadata.Role.RESTORE, InstanceModel.REF, null, SubjectArity.MANY, HohenheimSources.OPERATOR,
        InstancePurges::inTrash, null, null, InstancePurges::restore);

    private InstancePurges() {
    }

    /** Forces the class to load, so its operation and handler are attached before boot verifies them. */
    public static void init() {
        // The static initializer above does the work.
    }

    /** @return whether the app is in the trash and a person's, so its Trash verbs apply */
    private static boolean inTrash(@NonNull Row app) {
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
        int id = app.get(InstanceModel.ID);
        // The databases a move to another server left with it go first: a delete for good removes them with it.
        List<String> databases;
        try {
            databases = CarriedDatabases.purgeLeftBehind(app);
        } catch (IOException kept) {
            throw Violations.ofForm(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_databases_not_purged")
                .withArg("reason", HohenheimViolations.reasonOf(kept)));
        }
        List<String> backups = InstanceOperationHandlers.backupKeys(id);
        InstanceSnapshots snapshots = new InstanceSnapshots();
        for (Row snapshot : Models.get(InstanceSnapshotModel.class).find()
                .where(InstanceSnapshotModel.INSTANCE_ID.eq(id)).all()) {
            snapshots.delete(snapshot.get(InstanceSnapshotModel.ID));
        }
        List<String> removed = InstanceService.removeEverythingKept(app);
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
        Models.get(ArtifactOperationModel.class).find().where(ArtifactOperationModel.INSTANCE_ID.eq(id)).delete();
        Models.get(ArtifactSourceModel.class).find().where(ArtifactSourceModel.APPLICATION_ID.eq(id)).delete();
        Models.get(GameProxyBackendModel.class).find().where(Criteria.or(
            GameProxyBackendModel.PROXY_INSTANCE_ID.eq(id), GameProxyBackendModel.BACKEND_INSTANCE_ID.eq(id))).delete();
        PreviewDeploymentModel.SOFT_DELETE.forceDeleteWhere(Models.get(PreviewDeploymentModel.class),
            PreviewDeploymentModel.INSTANCE_ID.eq(id));
        // What a move away left here forwards no more once it is gone: its kept certificates go with the forward.
        MoveForwards.end(id);
        if (InstanceModel.SOFT_DELETE.forceDeleteWhere(Models.get(InstanceModel.class),
                Criteria.and(InstanceModel.ID.eq(id), InstanceModel.SOFT_DELETE.isTrashed())) != 1) {
            throw new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "the trashed app " + id + " moved before its purge");
        }
        OperationTold.tell(HohenheimMicrocopy.INSTANCE.of("purged_for_good").withArg("count", removed.size())
            .withArg("folders", String.join(", ", removed)));
        if (!databases.isEmpty()) {
            OperationTold.tell(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_databases_purged")
                .withArg("databases", String.join(", ", databases)));
        }
        InstanceOperationHandlers.tellBackupsKept(backups, call.access());
    }
}
