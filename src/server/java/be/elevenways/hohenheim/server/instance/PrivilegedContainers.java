package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.cluster.ServerSight;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Who gives a system container the machine's own root ({@link SystemContainerKind#PRIVILEGED_FLAG}).
 *
 * AIDEV-NOTE: root in a privileged container is close to root on the machine, which reads Hohenheim's keyring and with
 * it acts on every linked server. So while a server is kept to chosen people, one is made, or an existing container
 * made one, only by somebody who sees them all. Judged on the write, whatever made it: the page, a tool, a template, a
 * restored backup. One that is privileged already can still be changed.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class PrivilegedContainers {

    private static volatile boolean installed;

    private PrivilegedContainers() {
    }

    /** Installs the write gate; idempotent, called at the MODULES boot stage. */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        InstanceModel.SCHEMA.addBeforeValidateHook(PrivilegedContainers::refuseMaking);
    }

    /** @throws Violations {@code privileged_not_yours} on the setting */
    private static void refuseMaking(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null || !(row.isWritten(InstanceModel.SETTINGS) || row.isWritten(InstanceModel.KIND))) {
            return;
        }
        Row stored = StoredRows.of(Models.get(InstanceModel.class), row);
        if (isPrivileged(row.afterWrite(InstanceModel.KIND, stored), row.afterWrite(InstanceModel.SETTINGS, stored))
                && !(stored != null && isPrivileged(stored.get(InstanceModel.KIND), stored.get(InstanceModel.SETTINGS)))
                && ServerSight.keptFromActor()) {
            throw Violations.ofField(InstanceModel.SETTINGS.getName() + "."
                + SystemContainerKind.PRIVILEGED_FLAG.getName(), true,
                HohenheimMicrocopy.VIOLATIONS.of("privileged_not_yours"));
        }
    }

    private static boolean isPrivileged(@Nullable Object kind, @Nullable Object settings) {
        return SystemContainerKind.ID.toString().equals(kind)
            && RawValues.isOn(RawValues.map(settings), SystemContainerKind.PRIVILEGED_FLAG);
    }
}
