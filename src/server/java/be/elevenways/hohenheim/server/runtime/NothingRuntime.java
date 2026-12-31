package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;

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

    /** Ends what others still do with an app's folders, by the app's id. */
    public interface Release {

        /** Lets them in again: the app was started. */
        void takeAgain(int instanceId);

        /** @throws IOException when it is not certain that nobody writes into them any more */
        void release(int instanceId) throws IOException;
    }

    /** Whether the server its folders stand on answers. */
    @FunctionalInterface
    public interface Answers {

        /** @throws IOException naming why it does not */
        void require() throws IOException;
    }

    private final Release release;
    private final Answers answers;

    /**
     * @param release asked before the app counts as stopped, and before it goes
     * @param answers asks the server when somebody must know that it answers
     */
    public NothingRuntime(@NonNull Release release, @NonNull Answers answers) {
        this.release = release;
        this.answers = answers;
    }

    @Override
    public void requireAnswers() throws IOException {
        this.answers.require();
    }

    /**
     * AIDEV-NOTE: the record's own word, never "unreachable": the default said that of a runtime that attributes no
     * workload, and the status sweep then took the whole server's Docker for silent, on the page of every app there
     * (Daystrom 2026-12-31).
     */
    @Override
    public @NonNull InstanceStatus observedStatus(@NonNull InstanceSpec spec, boolean probe) {
        return this.status(spec.handle());
    }

    @Override
    public @NonNull String create(@NonNull InstanceSpec spec) {
        return spec.handle();
    }

    @Override
    public void start(@NonNull String handle) {
        Integer id = idOf(handle);
        if (id != null) {
            this.release.takeAgain(id);
        }
    }

    @Override
    public void stop(@NonNull String handle, int graceSeconds) throws IOException {
        this.letGo(handle);
    }

    @Override
    public void destroy(@NonNull String handle) throws IOException {
        this.letGo(handle);
    }

    private void letGo(@NonNull String handle) throws IOException {
        Integer id = idOf(handle);
        if (id != null) {
            this.release.release(id);
        }
    }

    private static @Nullable Integer idOf(@NonNull String handle) {
        ControllerScope.Scoped scoped = ControllerScope.parse(handle);
        return scoped == null ? null : RawValues.parsedInt(scoped.discriminator());
    }

    @Override
    public @NonNull InstanceStatus status(@NonNull String handle) {
        Integer id = idOf(handle);
        Row app = id == null ? null : Models.get(InstanceModel.class).findById(id);
        if (app == null) {
            return new InstanceStatus(ContainerState.ABSENT, null);
        }
        return new InstanceStatus(InstanceModel.STATUS_STOPPED.equals(app.get(InstanceModel.STATUS))
            ? ContainerState.STOPPED : ContainerState.RUNNING, null);
    }
}
