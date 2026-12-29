package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.game.GamePackage;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;

/**
 * An app's own setting that its backups and snapshots copy its folders while it runs: when it counts, where it is
 * refused, and what the app's read says of it.
 *
 * AIDEV-NOTE: the setting only answers {@link InstanceKindHandler#snapshotPause}; the capture itself still stops an app
 * whose folders lie where no instant snapshot is taken (SnapshotInstant.pauseFor), so one moved there since is stopped
 * again rather than copied torn. It is therefore judged when it is turned on, never on a later write or a move.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class BackupWhileRunning {

    private BackupWhileRunning() {
    }

    /**
     * @param instance the app itself; a release serving it holds no such setting
     * @return whether its kind offers the setting and it is on
     */
    static boolean chosenFor(@NonNull Row instance) {
        return isOn(InstanceKinds.handlerOf(instance), InstanceModel.settingsOf(instance));
    }

    private static boolean isOn(@Nullable InstanceKindHandler kind, @NonNull Map<String, Object> settings) {
        return kind != null && kind.getSchema().getField(InstanceKindFields.BACKUP_WHILE_RUNNING) != null
            && RawValues.isOn(settings, InstanceKindFields.BACKUP_WHILE_RUNNING, false);
    }

    /**
     * Refuses turning the setting on for an app with a kept folder on an area that takes no instant snapshot. A new app
     * is never refused it: the folders its template declares are made after its record, and where one lies on such an
     * area its backups stop it and its read says why.
     *
     * @throws Violations {@code backup_while_running_copied} naming the folder, its area and that area's kind
     */
    static void requireInstant(@NonNull Row row, @Nullable Row stored) {
        if (stored == null || chosenFor(stored)) {
            return;
        }
        InstanceKindHandler kind = InstanceKinds.getHandler(String.valueOf((Object) row.afterWrite(InstanceModel.KIND,
            stored)));
        Integer hostId = RawValues.parsedInt((Object) row.afterWrite(InstanceModel.HOST_ID, stored));
        if (!isOn(kind, RawValues.map(row.afterWrite(InstanceModel.SETTINGS, stored))) || hostId == null) {
            return;
        }
        Row server = Models.get(HostModel.class).findById(hostId);
        InstanceVolumes.CopiedFolder copied = server == null ? null
            : InstanceVolumes.firstCopied(InstanceVolumes.declaredFor(stored.get(InstanceModel.ID)), server);
        if (copied != null) {
            throw Violations.ofField(InstanceModel.SETTINGS.getName() + "." + InstanceKindFields.BACKUP_WHILE_RUNNING,
                true, copied.in(HohenheimMicrocopy.VIOLATIONS.of("backup_while_running_copied")));
        }
    }

    /**
     * @param volumes the app's folders
     * @param server  the server it is on, null when it is not known: then only what the app itself says is told
     * @return how the app's backups and snapshots are taken, a folder no instant snapshot holds named as why it stops
     */
    static @NonNull Microcopy howTaken(@NonNull Row app, @NonNull InstanceKindHandler handler,
                                       @Nullable GamePackage declared, @NonNull List<Row> volumes,
                                       @Nullable Row server) {
        InstanceVolumes.CopiedFolder copied = server == null ? null : InstanceVolumes.firstCopied(volumes, server);
        if (copied != null) {
            return copied.in(HohenheimMicrocopy.INSTANCE_BACKUP.of(chosenFor(app) ? "snapshot_how_copied_though_chosen"
                : "snapshot_how_copied"));
        }
        return handler.snapshotPause(app, declared).how(declared == null ? null : declared.snapshot());
    }
}
