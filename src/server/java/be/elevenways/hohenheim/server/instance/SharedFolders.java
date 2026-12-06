package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.RemoveFromDatasource;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * THE rules of shared folders ({@link SharedFolderModel}) and the apps using them ({@link SharedFolderUseModel}),
 * installed on both schemas so the panel, the tools and an app's teardown answer to one set, and what the container
 * drivers ask of them: the mounts an app's uses add, whether a mount is read only and which groups a writer runs in.
 *
 * AIDEV-NOTE: a folder lives at {@code <area root>/shared/<name>}: its first segment is never all digits, so
 * {@link InstanceVolumes#instanceOfHostPath} never reads it as an app's folder, and the one permit
 * {@link InstanceVolumes#requireMountableBy} adds for it is a use row of the mounting app (or of the application a
 * release was generated for), answered by {@link #readOnlyFor}.
 *
 * AIDEV-NOTE: whose files: one group per folder, from {@link PrivilegedHelper#SHARED_GROUP_FIRST} up, given with the
 * setgid bit and a default ACL by the helper's volume-share arm, so what one writer makes the next may change whatever
 * umask either has; who OWNS a file is whoever wrote it, and nothing relies on it. Measured on Daystrom 2026-12-06: a
 * Docker container with the group as an extra group writes and renames another writer's files, one without it is
 * refused; an unprivileged Incus container given {@code raw.idmap "gid N N"} (with {@code root:N:1} in /etc/subgid)
 * writes with the folder's group and every other container's map stays as it was. That idmap is not written yet, so
 * an unprivileged system container may only read one ({@link #beforeUseWrite}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SharedFolders {

    /** The folder under a storage area's root that holds its shared folders. */
    public static final String SHARED_DIRECTORY = "shared";

    /** What a shared folder may be called: a plain segment every filesystem, ZFS and SMB take, never all digits. */
    private static final Pattern NAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$");

    private static final String DOOMED = "hohenheim.shared-folder.doomed";

    private static volatile boolean installed;

    private SharedFolders() {
    }

    /** Installs the rules on both schemas; idempotent. */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        SharedFolderModel.SCHEMA.addBeforeValidateHook(SharedFolders::beforeFolderWrite);
        SharedFolderModel.SCHEMA.addAfterSaveHook(SharedFolders::afterFolderSave);
        SharedFolderModel.SCHEMA.addBeforeRemoveHook(SharedFolders::beforeFolderRemove);
        SharedFolderModel.SCHEMA.addAfterRemoveHook(SharedFolders::afterFolderRemove);
        SharedFolderUseModel.SCHEMA.addBeforeValidateHook(SharedFolders::beforeUseWrite);
    }

    // -- where a folder lives --------------------------------------------------------

    /** @return the folder's directory on its server: {@code <area root>/shared/<name>} */
    public static @NonNull String hostPathOf(@NonNull Row folder) {
        Row server = Objects.requireNonNull(serverOf(folder), "a shared folder's server");
        return pathOn(areaOf(folder, server), folder.get(SharedFolderModel.NAME));
    }

    /** @return where a folder of that name lives on that area */
    static @NonNull String pathOn(StorageAreas.@NonNull Area area, @NonNull String name) {
        return area.root() + "/" + SHARED_DIRECTORY + "/" + name;
    }

    /** @return the area a folder lives on: the one its row names, else its server's first */
    public static StorageAreas.@NonNull Area areaOf(@NonNull Row folder, @NonNull Row server) {
        Integer areaId = folder.get(SharedFolderModel.AREA_ID);
        StorageAreas.Area area = areaId == null ? null : StorageAreas.byId(server, areaId);
        return area == null ? StorageAreas.first(server) : area;
    }

    /** @return the server a folder lives on, null for one that went */
    public static @Nullable Row serverOf(@NonNull Row folder) {
        Integer serverId = folder.get(SharedFolderModel.SERVER_ID);
        return serverId == null ? null : Models.get(HostModel.class).findById(serverId);
    }

    /** @return the shared folders living on that area of that server, by name */
    public static @NonNull List<String> onArea(@NonNull Row server, StorageAreas.@NonNull Area area) {
        List<String> names = new ArrayList<>();
        for (Row folder : Models.get(SharedFolderModel.class).findOnServer(server.get(HostModel.ID))) {
            if (areaOf(folder, server).id() == area.id()) {
                names.add(folder.get(SharedFolderModel.NAME));
            }
        }
        return names;
    }

    // -- what the drivers ask --------------------------------------------------------------

    /** One app's use of a folder as a mount: the folder's directory, where it is inside the app, and whether it writes. */
    public record Mount(@NonNull String hostPath, @NonNull String containerPath, boolean writes, int group) {
    }

    /**
     * The mounts an app's uses add, a release's those of the application it was generated for.
     *
     * @return in the order the uses were made
     */
    public static @NonNull List<Mount> mountsOf(int instanceId) {
        List<Mount> mounts = new ArrayList<>();
        for (Row use : Models.get(SharedFolderUseModel.class).findOfApp(ownerOf(instanceId))) {
            Row folder = Models.get(SharedFolderModel.class).findById(use.get(SharedFolderUseModel.FOLDER_ID));
            if (folder == null || serverOf(folder) == null) {
                continue;
            }
            mounts.add(new Mount(hostPathOf(folder), use.get(SharedFolderUseModel.CONTAINER_PATH),
                Boolean.TRUE.equals(use.get(SharedFolderUseModel.WRITES)), folder.get(SharedFolderModel.GROUP_ID)));
        }
        return mounts;
    }

    /**
     * Whether an app's mount of a shared folder's directory is read only, the one permit the containment rule adds.
     *
     * @return null when the path is no folder this app holds a use of (the caller refuses it), else whether the mount
     *         is read only
     */
    public static @Nullable Boolean readOnlyFor(@NonNull String hostPath, int instanceId) {
        try {
            for (Mount mount : mountsOf(instanceId)) {
                if (mount.hostPath().equals(hostPath)) {
                    return !mount.writes();
                }
            }
            return null;
        } catch (RuntimeException unreadable) {
            // "Cannot verify" and "permitted" are never the same answer here (InstanceVolumes.mayMountVolumesOf).
            return null;
        }
    }

    /** @return the groups of the folders an app may write in, which its workload runs in as extra groups */
    public static @NonNull Set<Integer> writerGroupsOf(int instanceId) {
        Set<Integer> groups = new LinkedHashSet<>();
        for (Mount mount : mountsOf(instanceId)) {
            if (mount.writes()) {
                groups.add(mount.group());
            }
        }
        return groups;
    }

    /** @return the app whose uses a workload carries: a release's application, else itself */
    private static int ownerOf(int instanceId) {
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        return instance == null ? instanceId : ApplicationReleases.linkOwnerOf(instance);
    }

    /** @return the folders an app uses, by name, so a move can name what it would lose */
    public static @NonNull List<String> usedBy(int instanceId) {
        List<String> names = new ArrayList<>();
        for (Row use : Models.get(SharedFolderUseModel.class).findOfApp(instanceId)) {
            Row folder = Models.get(SharedFolderModel.class).findById(use.get(SharedFolderUseModel.FOLDER_ID));
            if (folder != null) {
                names.add(folder.get(SharedFolderModel.NAME));
            }
        }
        return names;
    }

    /** @return how much the folder holds now, null where its area cannot say */
    public static @Nullable Long usedBytes(@NonNull Row folder) {
        Row server = serverOf(folder);
        if (server == null) {
            return null;
        }
        try {
            StorageAreas.Area area = areaOf(folder, server);
            long used = StorageAreas.operations(server, area).usage(pathOn(area, folder.get(SharedFolderModel.NAME)));
            return used < 0 ? null : used;
        } catch (RuntimeException unmeasured) {
            return null;
        }
    }

    // -- the folder's rules -------------------------------------------------------------------

    private static void beforeFolderWrite(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null) {
            return;
        }
        SharedFolderModel model = Models.get(SharedFolderModel.class);
        Row stored = StoredRows.of(model, row);
        if (stored != null) {
            for (Field<?, ?> fixed : List.<Field<?, ?>>of(SharedFolderModel.SERVER_ID, SharedFolderModel.NAME,
                    SharedFolderModel.AREA_ID, SharedFolderModel.GROUP_ID)) {
                if (row.changes(fixed, stored)) {
                    throw Violations.ofField(fixed.getName(), null,
                        HohenheimMicrocopy.VIOLATIONS.of("shared_folder_fixed"));
                }
            }
            return;
        }
        Integer serverId = row.get(SharedFolderModel.SERVER_ID);
        Row server = serverId == null ? null : Models.get(HostModel.class).findById(serverId);
        if (server == null) {
            throw Violations.ofField(SharedFolderModel.SERVER_ID.getName(), serverId,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_no_server"));
        }
        String name = Objects.requireNonNullElse(row.get(SharedFolderModel.NAME), "").trim();
        if (!NAME.matcher(name).matches() || name.chars().allMatch(Character::isDigit)) {
            throw Violations.ofField(SharedFolderModel.NAME.getName(), name,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_name_invalid"));
        }
        for (Row other : model.findOnServer(serverId)) {
            if (name.equalsIgnoreCase(other.get(SharedFolderModel.NAME))) {
                throw Violations.ofField(SharedFolderModel.NAME.getName(), name,
                    HohenheimMicrocopy.VIOLATIONS.of("shared_folder_name_taken").withArg("name", name)
                        .withArg("server", String.valueOf((Object) server.get(HostModel.NAME))));
            }
        }
        row.set(SharedFolderModel.NAME, name);
        Integer areaId = row.get(SharedFolderModel.AREA_ID);
        if (areaId != null) {
            StorageAreas.Area area = StorageAreas.byId(server, areaId);
            if (area == null) {
                throw Violations.ofField(SharedFolderModel.AREA_ID.getName(), areaId,
                    HohenheimMicrocopy.VIOLATIONS.of("shared_folder_area_unknown")
                        .withArg("server", String.valueOf((Object) server.get(HostModel.NAME))));
            }
            if (area.first()) {
                row.set(SharedFolderModel.AREA_ID, null);
            }
        }
        row.set(SharedFolderModel.GROUP_ID, nextGroup());
    }

    /** @return the lowest group of the shared window no folder of this installation holds */
    private static int nextGroup() {
        Set<Integer> taken = new HashSet<>();
        for (Row folder : Models.get(SharedFolderModel.class).find().noCache().all()) {
            taken.add(folder.get(SharedFolderModel.GROUP_ID));
        }
        for (int group = PrivilegedHelper.SHARED_GROUP_FIRST; group <= PrivilegedHelper.SHARED_GROUP_LAST; group++) {
            if (!taken.contains(group)) {
                return group;
            }
        }
        throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("shared_folder_groups_spent")
            .withArg("count", PrivilegedHelper.SHARED_GROUP_LAST - PrivilegedHelper.SHARED_GROUP_FIRST + 1));
    }

    /**
     * Makes the folder on its area when it is made (its size limit, its group), and follows a changed size limit;
     * the area's own operations refuse in words what its filesystem cannot do.
     */
    private static void afterFolderSave(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null) {
            return;
        }
        Row server = Objects.requireNonNull(serverOf(row), "a shared folder's server");
        StorageAreas.Area area = areaOf(row, server);
        VolumeOperations operations = StorageAreas.operations(server, area);
        String path = pathOn(area, row.get(SharedFolderModel.NAME));
        Long quota = row.get(SharedFolderModel.QUOTA_BYTES);
        operations.create(path);
        operations.setQuota(path, quota == null || quota <= 0 ? null : quota);
        operations.share(path, row.get(SharedFolderModel.GROUP_ID));
    }

    private static void beforeFolderRemove(@NonNull RemoveFromDatasource context) {
        List<Gone> doomed = new ArrayList<>();
        context.eachDoomedRow(row -> {
            Integer id = row.get(SharedFolderModel.ID);
            if (id == null) {
                return;
            }
            List<String> apps = new ArrayList<>();
            for (Row use : Models.get(SharedFolderUseModel.class).findOf(id)) {
                Row app = Models.get(InstanceModel.class).findById(use.get(SharedFolderUseModel.INSTANCE_ID));
                apps.add(app == null ? String.valueOf((Object) use.get(SharedFolderUseModel.INSTANCE_ID))
                    : InstanceModel.nameOf(app));
            }
            if (!apps.isEmpty()) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("shared_folder_in_use")
                    .withArg("name", String.valueOf((Object) row.get(SharedFolderModel.NAME)))
                    .withArg("count", apps.size()).withArg("apps", String.join(", ", apps)));
            }
            Row server = serverOf(row);
            if (server != null) {
                StorageAreas.Area area = areaOf(row, server);
                doomed.add(new Gone(server, area, pathOn(area, row.get(SharedFolderModel.NAME))));
            }
        });
        context.setAttribute(DOOMED, List.copyOf(doomed));
    }

    /** One folder a removal takes, kept from before its statement to after it. */
    private record Gone(@NonNull Row server, StorageAreas.@NonNull Area area, @NonNull String path) {
    }

    /** Deletes the folder and its files on its area once its row went. */
    private static void afterFolderRemove(@NonNull RemoveFromDatasource context) {
        if (!(context.getAttribute(DOOMED) instanceof List<?> doomed)) {
            return;
        }
        for (Object each : doomed) {
            if (each instanceof Gone gone) {
                try {
                    StorageAreas.operations(gone.server(), gone.area()).destroy(gone.path());
                } catch (RuntimeException failed) {
                    // A removal never waits on its machine: what is left there is named in the log.
                    Blast.log("SHARED FOLDER: left", gone.path(), "on", gone.server().get(HostModel.NAME), "-",
                        failed.getMessage());
                }
            }
        }
    }

    // -- the uses' rules ----------------------------------------------------------------------

    private static void beforeUseWrite(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null) {
            return;
        }
        SharedFolderUseModel model = Models.get(SharedFolderUseModel.class);
        Row stored = StoredRows.of(model, row);
        if (stored != null && (row.changes(SharedFolderUseModel.FOLDER_ID, stored)
                || row.changes(SharedFolderUseModel.INSTANCE_ID, stored))) {
            throw Violations.ofField(SharedFolderUseModel.INSTANCE_ID.getName(), null,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_use_fixed"));
        }
        Integer folderId = row.afterWrite(SharedFolderUseModel.FOLDER_ID, stored);
        Row folder = folderId == null ? null : Models.get(SharedFolderModel.class).findById(folderId);
        if (folder == null) {
            throw Violations.ofField(SharedFolderUseModel.FOLDER_ID.getName(), folderId,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_use_no_folder"));
        }
        Integer appId = row.afterWrite(SharedFolderUseModel.INSTANCE_ID, stored);
        Row app = appId == null ? null : Models.get(InstanceModel.class).findById(appId);
        if (app == null) {
            throw Violations.ofField(SharedFolderUseModel.INSTANCE_ID.getName(), appId,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_use_no_app"));
        }
        String folderName = String.valueOf((Object) folder.get(SharedFolderModel.NAME));
        String appName = InstanceModel.nameOf(app);
        if (HostModel.canonicalHostId(app.get(InstanceModel.HOST_ID))
                != HostModel.canonicalHostId(folder.get(SharedFolderModel.SERVER_ID))) {
            throw Violations.ofField(SharedFolderUseModel.INSTANCE_ID.getName(), appId,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_use_other_server").withArg("app", appName)
                    .withArg("folder", folderName));
        }
        InstanceKindHandler handler = InstanceKinds.handlerOf(app);
        if (handler == null || !handler.supportsVolumes()) {
            throw Violations.ofField(SharedFolderUseModel.INSTANCE_ID.getName(), appId,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_use_no_folders").withArg("app", appName));
        }
        if (stored == null && model.findPair(folderId, appId) != null) {
            throw Violations.ofField(SharedFolderUseModel.INSTANCE_ID.getName(), appId,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_use_twice").withArg("app", appName)
                    .withArg("folder", folderName));
        }
        String inside = Objects.requireNonNullElse(row.afterWrite(SharedFolderUseModel.CONTAINER_PATH,
            stored), "").trim();
        if (!inside.startsWith("/") || inside.equals("/") || inside.contains("//") || inside.endsWith("/")
                || List.of(inside.split("/")).stream().anyMatch(part -> part.equals("..") || part.equals("."))) {
            throw Violations.ofField(SharedFolderUseModel.CONTAINER_PATH.getName(), inside,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_use_path_invalid"));
        }
        row.set(SharedFolderUseModel.CONTAINER_PATH, inside);
        boolean writes = Boolean.TRUE.equals(row.afterWrite(SharedFolderUseModel.WRITES, stored));
        if (writes && handler instanceof SystemContainerKind && !RawValues.isOn(InstanceModel.settingsOf(app),
                SystemContainerKind.PRIVILEGED_FLAG)) {
            throw Violations.ofField(SharedFolderUseModel.WRITES.getName(), true,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_use_unprivileged_writes").withArg("app", appName)
                    .withArg("folder", folderName));
        }
    }

    /** @return the uses of one folder by app id, for a page that lists them */
    public static @NonNull Map<Integer, Row> usesByApp(int folderId) {
        Map<Integer, Row> uses = new java.util.LinkedHashMap<>();
        for (Row use : Models.get(SharedFolderUseModel.class).findOf(folderId)) {
            uses.put(use.get(SharedFolderUseModel.INSTANCE_ID), use);
        }
        return uses;
    }
}
