package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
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
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The old anonymous volumes a removal of a Docker container kept rather than remove unread: on the app whose row its
 * owner labels name ({@link InstanceModel#OLD_VOLUMES}), else on its server's own list ({@link HostModel#OLD_VOLUMES});
 * what the app's health or the server's page names, and what their removal of them or the app's delete with its data
 * removes.
 *
 * AIDEV-NOTE: the daemon labels no anonymous volume and cannot label one later, so a row is the one place that still
 * says whose it is and which path it held; the removal that keeps it writes the line before the container goes
 * (DockerInstanceRuntime.retire), and only a name of the daemon's anonymous shape (64 hex) is ever removed through it.
 * A container no stored app's row names (a pre-lowering engine or stack service with no app after it, an orphan, one
 * whose app is gone) still never loses one: the server's list names its container and the record its labels name.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class KeptOldVolumes {

    /** The label the daemon puts on every anonymous volume it makes. */
    private static final String ANONYMOUS_LABEL = "com.docker.volume.anonymous";

    /** One monitor per server row, so two notes on one server's list never write over each other. */
    private static final Map<Integer, Object> SERVER_LOCKS = new ConcurrentHashMap<>();

    private KeptOldVolumes() {
    }

    /**
     * One volume an app keeps.
     *
     * @param server the server whose daemon holds it
     * @param volume its daemon name
     * @param path   where the old container mounted it
     * @param beside whether the app's kept volume at that path was there before its container went, so this one was not
     *               copied into it and holds what the app no longer reads there
     */
    public record Kept(@NonNull String server, @NonNull String volume, @NonNull String path, boolean beside) {
    }

    /** What a stored line of an app's list ends with for a volume kept beside its kept volume ({@link Kept#beside}). */
    private static final String BESIDE = "beside";

    /**
     * One volume a server's own list keeps.
     *
     * @param volume    its daemon name
     * @param path      where the old container mounted it
     * @param container the container that mounted it
     * @param owner     the record that container's owner labels named ({@code hohenheim:stack #3}), empty for none
     */
    public record OnServer(@NonNull String volume, @NonNull String path, @NonNull String container,
                           @NonNull String owner) {
    }

    /** @return whether a volume name is of the daemon's anonymous shape */
    public static boolean anonymous(@NonNull String volume) {
        return DockerClient.isAnonymousVolume(volume);
    }

    /** @return the old volumes the app keeps, in the order they were kept */
    public static @NonNull List<Kept> of(@NonNull Row instance) {
        List<Kept> kept = new ArrayList<>();
        for (String[] parts : lines(instance.get(InstanceModel.OLD_VOLUMES), 3)) {
            kept.add(new Kept(parts[0], parts[1], parts[2], parts.length > 3 && BESIDE.equals(parts[3])));
        }
        return kept;
    }

    /** @return the paths of the old volumes the app keeps, each once */
    public static @NonNull List<String> pathsOf(@NonNull Row instance) {
        Set<String> paths = new LinkedHashSet<>();
        of(instance).forEach(kept -> paths.add(kept.path()));
        return List.copyOf(paths);
    }

    /** @return the paths of the old volumes the app keeps beside its kept volume there ({@link Kept#beside}), each once */
    public static @NonNull List<String> besidePathsOf(@NonNull Row instance) {
        Set<String> paths = new LinkedHashSet<>();
        of(instance).stream().filter(Kept::beside).forEach(kept -> paths.add(kept.path()));
        return List.copyOf(paths);
    }

    /** @return the old volumes the server's own list keeps, in the order they were kept */
    public static @NonNull List<OnServer> onServer(@NonNull Row server) {
        List<OnServer> kept = new ArrayList<>();
        for (String[] parts : lines(server.get(HostModel.OLD_VOLUMES), 4)) {
            kept.add(new OnServer(parts[0], parts[1], parts[2], parts[3]));
        }
        return kept;
    }

    /**
     * Notes the old volumes a removal of a container keeps, beside those noted before; the log says it too. On the
     * app whose row (trashed included) {@code instanceId} names, under its claim; with no such row, on the server's own
     * list, naming the container and the record its labels name.
     *
     * @param instanceId the app the container was, null when its labels name none
     * @param server     the server whose daemon holds them, null for the app's own (else the local one)
     * @param container  the container that mounted them
     * @param owner      what the container's owner labels name, for the server's list
     * @param pathByName container path by volume name; a name not of the anonymous shape is never noted
     * @param beside     the names kept beside the app's kept volume at their path ({@link Kept#beside})
     * @return the names noted now that were not noted before, which {@link #forget} withdraws when the removal fails
     */
    public static @NonNull List<String> keep(@Nullable Integer instanceId, @Nullable String server,
                                             @NonNull String container, OwnerLabels.@Nullable Owner owner,
                                             @NonNull Map<String, String> pathByName,
                                             @NonNull Collection<String> beside) {
        if (pathByName.isEmpty()) {
            return List.of();
        }
        if (instanceId != null && StoredRows.byId(Models.get(InstanceModel.class), instanceId) != null) {
            return InstanceOperationLock.holdingStored(instanceId, () -> {
                Row row = StoredRows.byId(Models.get(InstanceModel.class), instanceId);
                if (row == null) {
                    return keepOnServer(server, container, owner, pathByName);
                }
                // The one spelling removeData uses, so the removal asks the daemon this note names.
                String on = HostModel.canonicalNameOf(server != null ? server : row.get(InstanceModel.HOST_ID));
                List<Kept> kept = new ArrayList<>(of(row));
                List<String> noted = new ArrayList<>();
                pathByName.forEach((volume, path) -> {
                    if (anonymous(volume) && kept.stream().noneMatch(each -> each.volume().equals(volume))) {
                        kept.add(new Kept(on, volume, path, beside.contains(volume)));
                        noted.add(volume);
                        Blast.log("VOLUMES: kept the old volume", volume, "of", path, "of instance", instanceId,
                            "on", on, beside.contains(volume) ? "beside the kept volume there before it"
                                : "- a removal of its container does not remove it unread");
                    }
                });
                write(instanceId, kept);
                return noted;
            });
        }
        return keepOnServer(server, container, owner, pathByName);
    }

    /**
     * Forgets old volumes noted on the app or the server's list that are removed now (a carry's proven source).
     *
     * @param instanceId the app they were noted on, null for the server's list
     */
    public static void forget(@Nullable Integer instanceId, @Nullable String server,
                              @NonNull Collection<String> volumes) {
        if (volumes.isEmpty()) {
            return;
        }
        if (instanceId != null && StoredRows.byId(Models.get(InstanceModel.class), instanceId) != null) {
            InstanceOperationLock.holdingStored(instanceId, () -> {
                Row row = StoredRows.byId(Models.get(InstanceModel.class), instanceId);
                if (row != null) {
                    List<Kept> kept = new ArrayList<>(of(row));
                    if (kept.removeIf(each -> volumes.contains(each.volume()))) {
                        write(instanceId, kept);
                    }
                }
                return null;
            });
            return;
        }
        Row host = serverRow(server);
        synchronized (serverLock(host)) {
            Row fresh = Models.get(HostModel.class).findById(host.get(HostModel.ID));
            List<OnServer> kept = new ArrayList<>(onServer(fresh == null ? host : fresh));
            if (kept.removeIf(each -> volumes.contains(each.volume()))) {
                writeOnServer(host.get(HostModel.ID), kept);
            }
        }
    }

    /**
     * Removes every old volume the app keeps from its daemon (one already gone counts as removed) and forgets them,
     * under its claim.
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
        return InstanceOperationLock.holdingStored(instanceId, () -> {
            Row fresh = StoredRows.byId(Models.get(InstanceModel.class), instanceId);
            List<Kept> left = new ArrayList<>(of(fresh == null ? row : fresh));
            int removed = 0;
            try {
                while (!left.isEmpty()) {
                    Kept kept = left.getFirst();
                    removeFrom(new HostService().clientFor(HostModel.canonicalNameOf(kept.server())), kept.volume(),
                        kept.path(), instanceId, false);
                    left.removeFirst();
                    removed++;
                }
            } finally {
                write(instanceId, left);
            }
            return removed;
        });
    }

    /** {@link #remove(Row)} of the app of that id, trashed or not; nothing for an id no row has. */
    public static int remove(int instanceId) {
        Row row = StoredRows.byId(Models.get(InstanceModel.class), instanceId);
        return row == null ? 0 : remove(row);
    }

    /**
     * Removes every old volume the server's own list keeps from its daemon (one already gone counts as removed) and
     * forgets them; only a volume the daemon still holds as anonymous, with no owner labels, is removed.
     *
     * @return how many were removed
     * @throws Violations {@code old_volumes_remove_failed} naming the volume's path when the daemon refused it or it is
     *                    no longer anonymous; those removed before it are forgotten
     */
    public static int removeOnServer(@NonNull Row server) {
        int serverId = server.get(HostModel.ID);
        synchronized (serverLock(server)) {
            Row fresh = Models.get(HostModel.class).findById(serverId);
            List<OnServer> left = new ArrayList<>(onServer(fresh == null ? server : fresh));
            if (left.isEmpty()) {
                return 0;
            }
            int removed = 0;
            try {
                DockerClient docker = new HostService().clientFor(String.valueOf((Object) server.get(HostModel.NAME)));
                while (!left.isEmpty()) {
                    OnServer kept = left.getFirst();
                    removeFrom(docker, kept.volume(), kept.path(), null, false);
                    left.removeFirst();
                    removed++;
                }
            } finally {
                writeOnServer(serverId, left);
            }
            return removed;
        }
    }

    /**
     * Removes one Docker named volume a move of the app's volumes onto its folders left (InstanceSnapshots
     * keepMovedVolumes); one already gone counts as removed.
     *
     * AIDEV-NOTE: a named volume is this app's only when the daemon's own owner labels name this app: one without
     * them, or naming another record, is refused and stays, and one a container mounts the daemon refuses itself.
     *
     * @throws Violations {@code old_volumes_remove_failed} naming the volume when the daemon refused it or it is not
     *                    established as this app's
     */
    static void removeNamed(@NonNull String server, @NonNull String volume, int instanceId) {
        removeFrom(new HostService().clientFor(HostModel.canonicalNameOf(server)), volume, volume, instanceId, true);
    }

    /** @return whether the server's daemon answered that it holds no volume of that name; false when unknown */
    static boolean absent(@NonNull String server, @NonNull String volume) {
        try {
            new HostService().clientFor(HostModel.canonicalNameOf(server)).inspectVolume(volume);
            return false;
        } catch (DockerClient.ApiException e) {
            return e.isNotFound();
        } catch (IOException | RuntimeException unknown) {
            return false;
        }
    }

    /** Notes the volumes on the server's own list, under its monitor; @return the names noted now */
    private static @NonNull List<String> keepOnServer(@Nullable String server, @NonNull String container,
                                                      OwnerLabels.@Nullable Owner owner,
                                                      @NonNull Map<String, String> pathByName) {
        Row host = serverRow(server);
        String held = owner == null ? "" : owner.model() + " #" + owner.id();
        List<String> noted = new ArrayList<>();
        synchronized (serverLock(host)) {
            Row fresh = Models.get(HostModel.class).findById(host.get(HostModel.ID));
            List<OnServer> kept = new ArrayList<>(onServer(fresh == null ? host : fresh));
            pathByName.forEach((volume, path) -> {
                if (anonymous(volume) && kept.stream().noneMatch(each -> each.volume().equals(volume))) {
                    kept.add(new OnServer(volume, path, container, held));
                    noted.add(volume);
                    Blast.log("VOLUMES: kept the old volume", volume, "of", path, "of container", container,
                        held.isEmpty() ? "" : "of " + held, "on the list of server", host.get(HostModel.NAME),
                        "- no stored app names it, and a removal of its container does not remove it unread");
                }
            });
            writeOnServer(host.get(HostModel.ID), kept);
        }
        return noted;
    }

    /** Why a kept volume's removal was refused, each in the words its reason names. */
    private enum Refusal {

        /** A container still mounts it, or the daemon otherwise holds it busy. */
        IN_USE("old_volume_refused_in_use"),

        /** Its owner labels name another record than the one it is kept by. */
        OWNED_BY_ANOTHER("old_volume_refused_owned"),

        /** The daemon no longer holds it as an anonymous volume. */
        NOT_ANONYMOUS("old_volume_refused_not_anonymous"),

        /** A named volume whose owner labels name no record, so it is not established as the app's. */
        UNOWNED("old_volume_refused_unowned"),

        /** The daemon answered otherwise or could not be asked. */
        DAEMON("old_volume_refused_daemon");

        private final @NonNull String key;

        Refusal(@NonNull String key) {
            this.key = key;
        }
    }

    /**
     * Removes one kept volume from its daemon, refusing one the daemon no longer holds as anonymous or whose owner
     * labels name another record; one already gone counts as removed.
     *
     * @param instanceId the app it is kept by, null for a server's list (no owner labels allowed then)
     * @param named      whether it is a named volume, removed only when its owner labels name {@code instanceId}
     */
    private static void removeFrom(@NonNull DockerClient docker, @NonNull String volume, @NonNull String path,
                                   @Nullable Integer instanceId, boolean named) {
        try {
            Map<String, Object> inspect = docker.inspectVolume(volume);
            Map<?, ?> labels = inspect.get("Labels") instanceof Map<?, ?> held ? held : Map.of();
            OwnerLabels.Owner owner = OwnerLabels.parse(labels);
            if (owner != null && (instanceId == null || !OwnerLabels.matches(owner, InstanceModel.MODEL_ID,
                    instanceId))) {
                throw refused(path, volume, Refusal.OWNED_BY_ANOTHER, "the daemon names " + OwnerLabels.heldBy(owner)
                    + " its owner");
            }
            if (owner == null && named) {
                throw refused(path, volume, Refusal.UNOWNED, "the daemon names no owner for it");
            }
            if (owner == null && !labels.containsKey(ANONYMOUS_LABEL)) {
                throw refused(path, volume, Refusal.NOT_ANONYMOUS, "the daemon no longer holds it as anonymous");
            }
            docker.removeVolume(volume, false);
        } catch (DockerClient.ApiException e) {
            if (!e.isNotFound()) {
                throw refused(path, volume, e.status() == 409 ? Refusal.IN_USE : Refusal.DAEMON, e.getMessage());
            }
        } catch (IOException e) {
            throw refused(path, volume, Refusal.DAEMON, e.getMessage());
        }
    }

    /** @return the refusal in its kind's words; the daemon's own text goes to the log only */
    private static @NonNull Violations refused(@NonNull String path, @NonNull String volume, @NonNull Refusal kind,
                                               @Nullable String said) {
        Blast.log("VOLUMES: the old volume", volume, "of", path, "was not removed,", kind, "-", said);
        return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("old_volumes_remove_failed")
            .withArg("path", path).withArg("reason", HohenheimMicrocopy.VIOLATIONS.of(kind.key)));
    }

    /**
     * @param columns the columns every line has; a line of an app's list may add {@link #BESIDE} after them
     * @return the stored lines of a list, each split, those of another shape or name skipped
     */
    private static @NonNull List<String[]> lines(@Nullable String stored, int columns) {
        List<String[]> lines = new ArrayList<>();
        if (stored == null) {
            return lines;
        }
        for (String line : stored.split("\n")) {
            String[] parts = line.split("\t", columns == 3 ? 4 : columns);
            if (parts.length >= columns && anonymous(parts[columns == 3 ? 1 : 0])) {
                lines.add(parts);
            }
        }
        return lines;
    }

    private static @NonNull Row serverRow(@Nullable String server) {
        Row host = Models.get(HostModel.class).findById(HostModel.canonicalHostId(server));
        if (host == null) {
            throw new IllegalStateException("No server row for '" + server + "' to keep its old volumes on");
        }
        return host;
    }

    private static @NonNull Object serverLock(@NonNull Row server) {
        return SERVER_LOCKS.computeIfAbsent(server.get(HostModel.ID), id -> new Object());
    }

    private static void write(int instanceId, @NonNull List<Kept> kept) {
        List<String> lines = new ArrayList<>();
        kept.forEach(each -> lines.add(each.server() + "\t" + each.volume() + "\t" + each.path()
            + (each.beside() ? "\t" + BESIDE : "")));
        Models.get(InstanceModel.class).find().withTrashed().where(InstanceModel.ID.eq(instanceId))
            .assign(InstanceModel.OLD_VOLUMES, lines.isEmpty() ? null : String.join("\n", lines)).updateAll();
    }

    private static void writeOnServer(int serverId, @NonNull List<OnServer> kept) {
        List<String> lines = new ArrayList<>();
        kept.forEach(each -> lines.add(each.volume() + "\t" + each.path() + "\t" + each.container() + "\t"
            + each.owner()));
        Models.get(HostModel.class).find().where(HostModel.ID.eq(serverId))
            .assign(HostModel.OLD_VOLUMES, lines.isEmpty() ? null : String.join("\n", lines)).updateAll();
    }
}
