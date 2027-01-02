package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.VolumeOperations;
import be.elevenways.hohenheim.instance.VolumeOperations.Declaration;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.RecordCodeOperations;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Volume operations reach the canonical declaration and host destruction services.
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
public final class VolumeDeclarationOperations {

    /** The capability on the volume's app that redeclaring and deleting a volume ask, beside the admin permission. */
    private static final String OWNER_CAPABILITY = HohenheimCapabilities.CONFIG;

    static {
        OperationHandlers.attach(VolumeOperations.CREATE).handle(call -> {
            Declaration input = Objects.requireNonNull(call.input());
            int owner = requireOwner(input.instance_id());
            HohenheimAccess.requireOperationCapability(owner, HohenheimCapabilities.CONFIG);
            InsideFolders inside = InsideFolders.asked(input, InsideFolders.NONE);
            Row volume = InstanceVolumes.declareOnHost(owner, Objects.requireNonNull(input.name()),
                Objects.requireNonNull(input.container_path()), VolumeOperations.quotaBytes(input.size_limit_mb()),
                Boolean.TRUE.equals(input.exclusive()), input.in_place(), null,
                InstanceVolumes.Owner.declared(input.owner_uid(), input.owner_gid()), input.area(), input.kept(),
                input.confirm_not_kept(), input.write_once());
            inside.mark(volume);
            History.event(Models.get(InstanceModel.class), owner, Change.fact(HohenheimActivityAction.VOLUME_DECLARED,
                Map.of(HohenheimActivityAction.VOLUME_KEY, input.name())));
            return volume.get(InstanceVolumeModel.ID);
        });
        OperationHandlers.attach(VolumeOperations.UPDATE)
            .patchBase((row, access) -> declaration(Objects.requireNonNull(row)))
            .authorize((row, input, access) -> ownerRefusal(access, row.get(InstanceVolumeModel.INSTANCE_ID),
                OWNER_CAPABILITY))
            .handle(call -> {
                Row volume = call.subject();
                Declaration input = Objects.requireNonNull(call.input());
                Integer owner = volume.get(InstanceVolumeModel.INSTANCE_ID);
                String name = volume.get(InstanceVolumeModel.NAME);
                HohenheimAccess.requireOperationCapability(owner, HohenheimCapabilities.CONFIG);
                if (!Objects.equals(name, input.name())) {
                    throw Violations.ofField("name", input.name(),
                        HohenheimMicrocopy.VIOLATIONS.of("volume_rename_unsupported"));
                }
                if (!Objects.equals(owner, input.instance_id())) {
                    throw Violations.ofField("instance_id", input.instance_id(),
                        HohenheimMicrocopy.VIOLATIONS.of("volume_rehome_unsupported"));
                }
                if (!Objects.equals(volume.get(InstanceVolumeModel.CONTAINER_PATH), input.container_path())) {
                    FolderSplits.requireNone(volume);
                }
                InsideFolders inside = InsideFolders.asked(input, InsideFolders.of(volume));
                // Its folder made or kept with the new size limit and owner at once: a limit is a quota on the folder,
                // which takes no deploy to reach it (R9 P6), and a host that cannot apply it refuses before the row
                // changes.
                Row declared = InstanceVolumes.declareOnHost(owner, name, Objects.requireNonNull(input.container_path()),
                    VolumeOperations.quotaBytes(input.size_limit_mb()), Boolean.TRUE.equals(input.exclusive()),
                    input.in_place(), call.expectedVersion(),
                    InstanceVolumes.Owner.declared(input.owner_uid(), input.owner_gid()), input.area(), input.kept(),
                    input.confirm_not_kept(), input.write_once());
                inside.mark(declared);
                History.event(Models.get(InstanceModel.class), owner, Change.fact(
                    HohenheimActivityAction.VOLUME_REDECLARED, Map.of(HohenheimActivityAction.VOLUME_KEY, name)));
                return null;
            });
        OperationHandlers.attach(VolumeOperations.DESTROY)
            .authorize((row, input, access) -> ownerRefusal(access, row.get(InstanceVolumeModel.INSTANCE_ID),
                OWNER_CAPABILITY))
            .handle(call -> {
                destroy(call.subject());
                return null;
            });
        // A folder moves onto another storage area of its server (FolderAreaMoves), asked of its app's owner.
        OperationHandlers.attach(VolumeOperations.MOVE_AREA)
            .authorize((row, input, access) -> ownerRefusal(access, row.get(InstanceVolumeModel.INSTANCE_ID),
                OWNER_CAPABILITY))
            .handle(call -> {
                Row volume = call.subject();
                VolumeOperations.AreaChoice choice = Objects.requireNonNull(call.input());
                FolderAreaMoves.Moved moved = new FolderAreaMoves().move(volume,
                    Objects.requireNonNull(choice.area()), choice.drop_snapshots());
                History.event(Models.get(InstanceModel.class), volume.get(InstanceVolumeModel.INSTANCE_ID),
                    Change.fact(HohenheimActivityAction.VOLUME_REDECLARED,
                        Map.of(HohenheimActivityAction.VOLUME_KEY, moved.name())));
                return moved.words();
            });
        // What only one of the volumes can be asked is no refusal of the others: a split belongs to an app built from
        // releases, its two endings to the volume a split made.
        OperationHandlers.attach(VolumeOperations.SPLIT)
            .authorize((row, input, access) -> ownerRefusal(access, row.get(InstanceVolumeModel.INSTANCE_ID),
                OWNER_CAPABILITY))
            .applies(VolumeDeclarationOperations::splittable)
            .handle(call -> {
                VolumeOperations.SplitChoice choice = Objects.requireNonNull(call.input());
                Row app = Objects.requireNonNull(Models.get(InstanceModel.class).findById(
                    call.subject().get(InstanceVolumeModel.INSTANCE_ID)));
                DeployFailure.inRun(call, app, () -> call.reportStepDone(FolderSplits.split(call.subject(),
                    Objects.requireNonNull(choice.folder()), Objects.requireNonNull(choice.name()), choice.area(),
                    choice.left_out(), choice.changing(), choice.app_deletes(),
                    InstanceOperationHandlers.triggerOf(call.surface()))));
                return null;
            });
        OperationHandlers.attach(VolumeOperations.KEEP_SPLIT)
            .authorize((row, input, access) -> ownerRefusal(access, row.get(InstanceVolumeModel.INSTANCE_ID),
                OWNER_CAPABILITY))
            .applies(row -> FolderSplits.openFor(row) != null)
            .handle(call -> {
                Row app = Objects.requireNonNull(Models.get(InstanceModel.class).findById(
                    call.subject().get(InstanceVolumeModel.INSTANCE_ID)));
                DeployFailure.inRun(call, app, () -> call.reportStepDone(FolderSplits.keep(call.subject(),
                    Objects.requireNonNull(call.input()).drop_missing())));
                return null;
            });
        OperationHandlers.attach(VolumeOperations.UNDO_SPLIT)
            .authorize((row, input, access) -> ownerRefusal(access, row.get(InstanceVolumeModel.INSTANCE_ID),
                OWNER_CAPABILITY))
            .applies(row -> FolderSplits.openFor(row) != null)
            .handle(call -> {
                Row app = Objects.requireNonNull(Models.get(InstanceModel.class).findById(
                    call.subject().get(InstanceVolumeModel.INSTANCE_ID)));
                DeployFailure.inRun(call, app, () -> call.reportStepDone(FolderSplits.undo(call.subject(),
                    Objects.requireNonNull(call.input()).drop_changed(),
                    InstanceOperationHandlers.triggerOf(call.surface()))));
                return null;
            });
        OperationHandlers.attach(VolumeOperations.DROP_SPLIT_COPIES)
            .authorize((row, input, access) -> ownerRefusal(access, row.get(InstanceVolumeModel.INSTANCE_ID),
                OWNER_CAPABILITY))
            .applies(row -> SplitCopies.of(row) != null)
            .handle(call -> {
                Row app = Objects.requireNonNull(Models.get(InstanceModel.class).findById(
                    call.subject().get(InstanceVolumeModel.INSTANCE_ID)));
                DeployFailure.inRun(call, app, () -> call.reportStepDone(SplitCopies.drop(call.subject())));
                return null;
            });
        // A volume's list row and read say whose it is and where it is mounted, its use against its size limit or
        // that it has none, and how its files are written where that is said (R9: a list said only "VO105 data").
        // Its in_place is stated by these lines too, as it takes effect: a folder its kind overwrites in place reads
        // true, never the bare stored false beside a line saying it is overwritten in place (rehearsal R18B P7).
        RecordReadLines.registerListed(InstanceVolumeModel.MODEL_ID, VolumeDeclarationOperations.class,
            Set.of(InstanceVolumeModel.IN_PLACE.getName()), VolumeDeclarationOperations::readLines);
    }

    private VolumeDeclarationOperations() {}

    public static void init() {}

    /** @return whether a folder of the volume can become a volume of its own: its app is built from releases */
    private static boolean splittable(@NonNull Row volume) {
        Row app = Models.get(InstanceModel.class).findById(volume.get(InstanceVolumeModel.INSTANCE_ID));
        return app != null && InstanceKinds.isReleaseManaged(app.get(InstanceModel.KIND))
            && FolderSplits.openFor(volume) == null;
    }

    /**
     * What redeclaring or deleting ({@code operation}) refuses the caller on every volume of the app, asked before a
     * volume is looked up so a known and an unknown name answer alike.
     *
     * @return the refusal, or null when the caller may go on to name a volume
     */
    public static @Nullable DomainRefusal declarationRefusalOnApp(@NonNull Operation<Row, ?, ?> operation,
                                                                  @NonNull AccessContext access, int instanceId) {
        return refusalOnApp(operation, access, instanceId, OWNER_CAPABILITY);
    }

    /**
     * What a volume operation refuses the caller on every volume of the app: its gate's admission, then
     * {@code capability} on the app, the authority its authorizer asks of each volume.
     *
     * @return the refusal, or null when the caller may go on to name a volume
     */
    public static @Nullable DomainRefusal refusalOnApp(@NonNull Operation<Row, ?, ?> operation,
                                                       @NonNull AccessContext access, int instanceId,
                                                       @NonNull String capability) {
        if (!operation.gate().admits(access)) {
            return new DomainRefusal(ZenitRefusalReason.FORBIDDEN, "operation " + operation.id()
                + " refused at admission");
        }
        return ownerRefusal(access, instanceId, capability);
    }

    /** @return the refusal of a caller without {@code capability} on the volume's app, or null */
    public static @Nullable DomainRefusal ownerRefusal(@NonNull AccessContext access, @Nullable Integer instanceId,
                                                       @NonNull String capability) {
        return HohenheimAccess.reachesRecord(access, InstanceModel.MODEL_ID, instanceId, capability) ? null
            : new DomainRefusal(ZenitRefusalReason.FORBIDDEN, "the volume's app withholds " + capability,
                HohenheimMicrocopy.VIOLATIONS.of("volume_owner_withheld").withArg("capability", capability));
    }

    /**
     * A database server's folder is its server's to size (database_server_set size_limit_mb): volume_set is not
     * offered for it, and a call naming it is refused saying where its limit is set (R18B D3).
     *
     * @return per volume, whether it is not a database server's (or a dedicated database's) engine folder
     */
    public static @NonNull List<Boolean> notDatabaseFolders(@NonNull List<? extends Row> volumes) {
        Set<Integer> generated = new HashSet<>();
        List<Integer> owners = volumes.stream().map(volume -> (Integer) volume.get(InstanceVolumeModel.INSTANCE_ID))
            .filter(Objects::nonNull).distinct().toList();
        if (!owners.isEmpty()) {
            for (Row owner : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(owners))
                    .where(InstanceModel.GENERATED_FOR_MODEL.in(List.of(DatabaseModel.MODEL_ID.toString(),
                        DatabaseEngineModel.MODEL_ID.toString()))).all()) {
                generated.add(owner.get(InstanceModel.ID));
            }
        }
        return volumes.stream().map(volume -> !generated.contains((Integer) volume.get(InstanceVolumeModel.INSTANCE_ID)))
            .toList();
    }

    /** @return the words refusing volume_set on a database server's folder: where its size limit is set instead */
    public static @NonNull DomainRefusal sizedByItsServer(@NonNull Row volume) {
        return new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE, "a generated engine's folder",
            HohenheimMicrocopy.VIOLATIONS.of("volume_sized_by_its_server")
                .withArg("name", String.valueOf((Object) volume.get(InstanceVolumeModel.NAME))));
    }

    public static @NonNull Declaration declaration(@NonNull Row row) {
        return new Declaration(row.get(InstanceVolumeModel.INSTANCE_ID), row.get(InstanceVolumeModel.NAME),
            row.get(InstanceVolumeModel.CONTAINER_PATH),
            VolumeOperations.quotaMegabytes(row.get(InstanceVolumeModel.QUOTA_BYTES)),
            row.get(InstanceVolumeModel.EXCLUSIVE), row.get(InstanceVolumeModel.IN_PLACE),
            row.get(InstanceVolumeModel.OWNER_UID), row.get(InstanceVolumeModel.OWNER_GID), null,
            InstanceVolumes.kept(row), false, InstanceVolumes.writeOnce(row), InsideFolders.of(row).leftOut(),
            InsideFolders.of(row).changing(), InsideFolders.of(row).appDeletes());
    }

    /**
     * What a list or read of volumes says beside each one's name: its owner by code and name (the database server or
     * database a generated engine's volume is kept for, never that engine's own app code), where it is mounted, its use
     * and how its files are written.
     *
     * @return per volume key it says something of, its lines; one read per kind of owner, whatever the keys
     */
    private static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                             @NonNull AccessContext access) {
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) ids.add(id);
        }
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        if (ids.isEmpty()) return lines;
        List<Row> volumes = Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.ID.in(ids)).all();
        Map<Integer, Row> owners = new HashMap<>();
        for (Row owner : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(volumes.stream()
                .map(volume -> (Integer) volume.get(InstanceVolumeModel.INSTANCE_ID)).toList())).all()) {
            owners.put(owner.get(InstanceModel.ID), owner);
        }
        // Each owner as its reader knows it: the record a generated engine is kept for, else the app itself.
        Map<Integer, Map.Entry<Identifier, String>> named = new HashMap<>();
        Map<Identifier, Set<String>> byModel = new LinkedHashMap<>();
        owners.forEach((id, owner) -> {
            String model = owner.get(InstanceModel.GENERATED_FOR_MODEL);
            Identifier generatedFor = model == null ? null : Identifier.tryParse(model);
            Integer forId = owner.get(InstanceModel.GENERATED_FOR_ID);
            Map.Entry<Identifier, String> as = generatedFor != null && forId != null
                ? Map.entry(generatedFor, String.valueOf(forId))
                : Map.entry(InstanceModel.MODEL_ID, String.valueOf(id));
            named.put(id, as);
            byModel.computeIfAbsent(as.getKey(), nothing -> new LinkedHashSet<>()).add(as.getValue());
        });
        Map<Identifier, Map<String, String>> names = new HashMap<>();
        byModel.forEach((model, keysOf) -> names.put(model, RecordCodeOperations.referencedNames(model, keysOf,
            access)));
        Map<Integer, Row> hosts = HostModel.hostsByStoredId(owners.values().stream()
            .map(owner -> (Integer) owner.get(InstanceModel.HOST_ID)).toList());
        for (Row volume : volumes) {
            Row owner = owners.get((Integer) volume.get(InstanceVolumeModel.INSTANCE_ID));
            if (owner == null) continue;
            List<RecordReadLines.Line> said = new ArrayList<>();
            Map.Entry<Identifier, String> as = named.get((Integer) owner.get(InstanceModel.ID));
            String ownerName = names.getOrDefault(as.getKey(), Map.of()).get(as.getValue());
            if (ownerName != null) said.add(new RecordReadLines.Line(AssistantNoun.of(as.getKey()), ownerName));
            Row host = hosts.get((Integer) owner.get(InstanceModel.HOST_ID));
            InstanceKindHandler handler = InstanceKinds.handlerOf(owner);
            boolean prefers = handler != null && handler.volumesOverwrittenInPlace();
            RecordReadLines.Line line = InstanceVolumes.readLine(volume, null, prefers, host, access);
            said.add(new RecordReadLines.Line("folder", line.value()));
            Microcopy split = FolderSplits.standing(volume);
            if (split != null) said.add(new RecordReadLines.Line("split", access.text(split)));
            said.add(new RecordReadLines.Line(InstanceVolumeModel.IN_PLACE.getName(),
                String.valueOf(InstanceVolumes.overwrittenInPlace(volume, prefers, host))));
            lines.put(String.valueOf((Object) volume.get(InstanceVolumeModel.ID)), said);
        }
        return lines;
    }

    public static void destroy(@NonNull Row volume) {
        Integer owner = volume.get(InstanceVolumeModel.INSTANCE_ID);
        String name = volume.get(InstanceVolumeModel.NAME);
        // Trashed owners still locate the real host; absence must not re-point a surviving directory locally.
        Row instance = StoredRows.byId(Models.get(InstanceModel.class), owner);
        if (instance == null) {
            throw new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "Volume owner no longer exists");
        }
        if (instance != null && WorkspaceKind.ID.toString().equals(instance.get(InstanceModel.KIND))
                && WorkspaceKind.HOME_VOLUME.equals(name)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_home_protected"));
        }
        if (instance.get(InstanceModel.DELETED_AT) == null) {
            FolderSplits.requireNone(volume);
        }
        String server = HostModel.canonicalNameOf(instance.get(InstanceModel.HOST_ID));
        InstanceVolumes.destroyOne(owner, name, server);
    }

    private static int requireOwner(@Nullable Integer owner) {
        Row row = Models.get(InstanceModel.class).findById(owner);
        if (row == null) throw Violations.ofField("instance_id", owner,
                HohenheimMicrocopy.VIOLATIONS.of("unknown_instance"));
        InstanceKindHandler handler = InstanceKinds.handlerOf(row);
        if (handler == null || !handler.supportsVolumes()) {
            throw Violations.ofField("instance_id", owner, HohenheimMicrocopy.VIOLATIONS.of("volume_kind_unsupported"));
        }
        return owner;
    }
}
