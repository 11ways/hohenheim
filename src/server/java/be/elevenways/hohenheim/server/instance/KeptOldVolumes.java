package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The old anonymous volumes a removal of an app's Docker container kept rather than remove unread
 * ({@link InstanceModel#OLD_VOLUMES}): what the app's health names, and what its removal of them or its delete with its
 * data removes.
 *
 * AIDEV-NOTE: the daemon labels no anonymous volume and cannot label one later, so the app's row is the one place that
 * still says whose it is and which path it held; the removal that kept it writes the line before the container goes
 * (DockerInstanceRuntime.retire), and only a name of the daemon's anonymous shape (64 hex) is ever removed through it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class KeptOldVolumes {

    /** The label the daemon puts on every anonymous volume it makes. */
    private static final String ANONYMOUS_LABEL = "com.docker.volume.anonymous";

    private KeptOldVolumes() {
    }

    /**
     * One kept volume.
     *
     * @param server the server whose daemon holds it
     * @param volume its daemon name
     * @param path   where the old container mounted it
     */
    public record Kept(@NonNull String server, @NonNull String volume, @NonNull String path) {
    }

    /** @return whether a volume name is of the daemon's anonymous shape */
    public static boolean anonymous(@NonNull String volume) {
        return DockerClient.isAnonymousVolume(volume);
    }

    /** @return the old volumes the app keeps, in the order they were kept */
    public static @NonNull List<Kept> of(@NonNull Row instance) {
        String stored = instance.get(InstanceModel.OLD_VOLUMES);
        List<Kept> kept = new ArrayList<>();
        if (stored == null) {
            return kept;
        }
        for (String line : stored.split("\n")) {
            String[] parts = line.split("\t", 3);
            if (parts.length == 3 && anonymous(parts[1])) {
                kept.add(new Kept(parts[0], parts[1], parts[2]));
            }
        }
        return kept;
    }

    /** @return the paths of the old volumes the app keeps, each once */
    public static @NonNull List<String> pathsOf(@NonNull Row instance) {
        Set<String> paths = new LinkedHashSet<>();
        of(instance).forEach(kept -> paths.add(kept.path()));
        return List.copyOf(paths);
    }

    /**
     * Notes the old volumes a removal of the app's container kept, beside those noted before; the log says it too.
     *
     * @param server     the server whose daemon holds them, null for the app's own
     * @param pathByName container path by volume name
     */
    public static void keep(int instanceId, @Nullable String server, @NonNull Map<String, String> pathByName) {
        // Trashed included: the container of a record being destroyed goes after its row is marked.
        Row row = StoredRows.byId(Models.get(InstanceModel.class), instanceId);
        if (row == null || pathByName.isEmpty()) {
            return;
        }
        // The one spelling removeData uses, so the removal asks the daemon this note names.
        String on = HostModel.canonicalNameOf(server != null ? server : row.get(InstanceModel.HOST_ID));
        List<Kept> kept = new ArrayList<>(of(row));
        pathByName.forEach((volume, path) -> {
            if (anonymous(volume) && kept.stream().noneMatch(each -> each.volume().equals(volume))) {
                kept.add(new Kept(on, volume, path));
                Blast.log("VOLUMES: kept the old volume", volume, "of", path, "of instance", instanceId, "on", on,
                    "- a removal of its container does not remove it unread");
            }
        });
        write(instanceId, kept);
    }

    /**
     * Removes every old volume the app keeps from its daemon (one already gone counts as removed) and forgets them.
     *
     * AIDEV-NOTE: an anonymous volume carries no owner labels, so the check is the daemon's own: a volume removed here
     * must still be anonymous ({@code com.docker.volume.anonymous}) and carry no Hohenheim owner but this app; a
     * volume another record's labels name is refused, never removed.
     *
     * @param row the app, trashed or not
     * @return how many were removed
     * @throws Violations {@code old_volumes_remove_failed} naming the volume's path when a daemon refused it (still in
     *                    use) or it is not this app's; those removed before it are forgotten
     */
    public static int remove(@NonNull Row row) {
        int instanceId = row.get(InstanceModel.ID);
        List<Kept> left = new ArrayList<>(of(row));
        int removed = 0;
        try {
            while (!left.isEmpty()) {
                Kept kept = left.getFirst();
                try {
                    DockerClient docker = new HostService().clientFor(HostModel.canonicalNameOf(kept.server()));
                    requireRemovable(docker, kept, instanceId);
                    docker.removeVolume(kept.volume(), false);
                } catch (DockerClient.ApiException e) {
                    if (!e.isNotFound()) {
                        throw refused(kept, e);
                    }
                } catch (IOException e) {
                    throw refused(kept, e);
                }
                left.removeFirst();
                removed++;
            }
        } finally {
            write(instanceId, left);
        }
        return removed;
    }

    /** {@link #remove(Row)} of the app of that id, trashed or not; nothing for an id no row has. */
    public static int remove(int instanceId) {
        Row row = StoredRows.byId(Models.get(InstanceModel.class), instanceId);
        return row == null ? 0 : remove(row);
    }

    /** Refuses a volume the daemon no longer holds as anonymous, or one another record's owner labels name. */
    private static void requireRemovable(@NonNull DockerClient docker, @NonNull Kept kept, int instanceId)
            throws IOException {
        Map<String, Object> inspect = docker.inspectVolume(kept.volume());
        Map<?, ?> labels = inspect.get("Labels") instanceof Map<?, ?> held ? held : Map.of();
        OwnerLabels.Owner owner = OwnerLabels.parse(labels);
        if (owner != null && !OwnerLabels.matches(owner, InstanceModel.MODEL_ID, instanceId)) {
            throw new IOException("the daemon names " + OwnerLabels.heldBy(owner) + " its owner");
        }
        if (owner == null && !labels.containsKey(ANONYMOUS_LABEL)) {
            throw new IOException("the daemon no longer holds it as an anonymous volume");
        }
    }

    private static @NonNull Violations refused(@NonNull Kept kept, @NonNull Exception cause) {
        return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("old_volumes_remove_failed")
            .withArg("path", kept.path()).withArg("reason", HohenheimViolations.reasonOf(cause)));
    }

    private static void write(int instanceId, @NonNull List<Kept> kept) {
        List<String> lines = new ArrayList<>();
        kept.forEach(each -> lines.add(each.server() + "\t" + each.volume() + "\t" + each.path()));
        Models.get(InstanceModel.class).find().withTrashed().where(InstanceModel.ID.eq(instanceId))
            .assign(InstanceModel.OLD_VOLUMES, lines.isEmpty() ? null : String.join("\n", lines)).updateAll();
    }
}
