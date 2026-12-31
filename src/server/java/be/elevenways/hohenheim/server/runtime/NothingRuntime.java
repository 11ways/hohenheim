package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * The runtime of a kind that runs nothing: its app is its folders and its record, and no daemon holds a thing of it.
 *
 * AIDEV-NOTE: a runtime that does nothing, rather than a question every lane asks its kind: deploy, stop, delete, the
 * status sweep and a server's start all run as they are, and none of them asks a daemon about a container that never
 * was. It supports no optional lane (console, files, snapshots of volumes), so each hides or refuses by its own rule.
 * On is what the record says: an app of such a kind is on once it was put online, and off once somebody stopped it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class NothingRuntime implements InstanceRuntime {

    @Override
    public @NonNull String create(@NonNull InstanceSpec spec) {
        return spec.handle();
    }

    @Override
    public void start(@NonNull String handle) {
    }

    @Override
    public void stop(@NonNull String handle, int graceSeconds) {
    }

    @Override
    public void destroy(@NonNull String handle) {
    }

    @Override
    public @NonNull InstanceStatus status(@NonNull String handle) {
        ControllerScope.Scoped scoped = ControllerScope.parse(handle);
        Integer id = scoped == null ? null : RawValues.parsedInt(scoped.discriminator());
        Row app = id == null ? null : Models.get(InstanceModel.class).findById(id);
        if (app == null) {
            return new InstanceStatus(ContainerState.ABSENT, null);
        }
        return new InstanceStatus(InstanceModel.STATUS_STOPPED.equals(app.get(InstanceModel.STATUS))
            ? ContainerState.STOPPED : ContainerState.RUNNING, null);
    }
}
