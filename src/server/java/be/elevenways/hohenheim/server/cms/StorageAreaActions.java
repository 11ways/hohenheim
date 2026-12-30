package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.instance.VolumeOperations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.instance.AreaData;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.common.peer.HeldRow;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * A server's storage areas as operations: registering an existing mount point as an area under a name, renaming an
 * area, and giving an empty one up (StorageAreas holds the mechanism; HostParts registers the server read's lines that
 * list them).
 *
 * AIDEV-NOTE: no screen of their own yet (FO142 draws them): the server's read lists the areas, the server_area_set
 * tool registers, renames and gives them up, volume_move moves a folder between them. Only {@link #ACCEPT} and
 * {@link #ACCEPT_NEW} have a press, on the page of a server whose storage does not hold its data: two presses, never
 * one with a tick, as each starts something else and a person recovering a server reads nothing but its name.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class StorageAreaActions {

    /** The mount point an area is registered or given up by. */
    static final StringField ROOT = StringField.builder("root")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("storage_area_root"))
        .help(HohenheimMicrocopy.HELP.of("storage_area_root")).required().build();

    /** What every screen calls the area. */
    static final StringField NAME = StringField.builder("name")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("storage_area_name"))
        .help(HohenheimMicrocopy.HELP.of("storage_area_name")).required().build();

    /** @param area the area, by its name or mount point */
    record GivenArea(@Nullable String area) {}

    /**
     * @param root the mount point
     * @param name the name
     */
    record Named(@Nullable String root, @Nullable String name) {}

    /**
     * @param area the area, by its name or mount point
     * @param name its new name
     */
    record Renamed(@Nullable String area, @Nullable String name) {}

    /** Registers an existing mount point of a server as a storage area under a name, its kind detected there. */
    static final Operation<Row, Named, Microcopy> REGISTER = declared("register_storage_area")
        .input(OperationInput.of(FormSpec.builder().add(ROOT).add(NAME).build(), Named.class,
            values -> new Named(values.get(ROOT), values.get(NAME))))
        .result(Microcopy.class).register();

    /** Gives a storage area of a server another name. */
    static final Operation<Row, Renamed, Microcopy> RENAME = declared("rename_storage_area")
        .input(OperationInput.of(FormSpec.builder().add(VolumeOperations.AREA).add(NAME).build(), Renamed.class,
            values -> new Renamed(values.get(VolumeOperations.AREA), values.get(NAME))))
        .result(Microcopy.class).register();

    /** Gives up a storage area of a server that holds no folder, named by its name or mount point. */
    static final Operation<Row, GivenArea, Microcopy> UNREGISTER = declared("unregister_storage_area")
        .input(OperationInput.of(FormSpec.builder().add(VolumeOperations.AREA).build(), GivenArea.class,
            values -> new GivenArea(values.get(VolumeOperations.AREA))))
        .result(Microcopy.class).register();

    /** The place of the disk the two presses are about, filled in for whoever presses one (HELP says what it is). */
    private static final StringField DISK_AREA = StringField.builder(VolumeOperations.AREA.getName())
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("storage_area"))
        .help(HohenheimMicrocopy.HELP.of("disk_area")).required().build();

    /** Takes what is at an area's root now as its data, after a person put it on another disk. */
    static final Operation<Row, GivenArea, Microcopy> ACCEPT = declared("accept_storage_area_data")
        .input(OperationInput.of(FormSpec.builder().add(DISK_AREA).build(), GivenArea.class,
            values -> new GivenArea(values.get(DISK_AREA))))
        .result(Microcopy.class).register();

    /** Says that the disk at an area is new and empty: its apps wait for their backups. */
    static final Operation<Row, GivenArea, Microcopy> ACCEPT_NEW = declared("accept_new_storage")
        .input(OperationInput.of(FormSpec.builder().add(DISK_AREA).build(), GivenArea.class,
            values -> new GivenArea(values.get(DISK_AREA))))
        .result(Microcopy.class).register();

    static {
        OperationHandlers.attach(ACCEPT).handle(call -> AreaData.accept(call.subject(),
            Objects.requireNonNull(Objects.requireNonNull(call.input()).area()), false));
        OperationHandlers.attach(ACCEPT_NEW).handle(call -> AreaData.accept(call.subject(),
            Objects.requireNonNull(Objects.requireNonNull(call.input()).area()), true));
        OperationHandlers.attach(REGISTER).handle(call -> {
            Row server = call.subject();
            Named input = Objects.requireNonNull(call.input());
            StorageAreas.Area area = StorageAreas.register(server, input.name(), Objects.requireNonNull(input.root()),
                HostShell.forHost(server));
            // The helper's check names the areas from now on in the command that brings it level.
            PrivilegedHelperCheck.askAndStore(server);
            return HohenheimMicrocopy.STORAGE_AREA.of("registered").withArg("area", area.words())
                .withArg("server", serverName(server)).withArg("read", StorageAreas.areaWords(server, area));
        });
        OperationHandlers.attach(RENAME).handle(call -> {
            Row server = call.subject();
            Renamed input = Objects.requireNonNull(call.input());
            StorageAreas.Area area = StorageAreas.rename(server, Objects.requireNonNull(input.area()), input.name());
            return HohenheimMicrocopy.STORAGE_AREA.of("renamed").withArg("area", area.words())
                .withArg("server", serverName(server));
        });
        OperationHandlers.attach(UNREGISTER).handle(call -> {
            Row server = call.subject();
            StorageAreas.Area area = StorageAreas.unregister(server,
                Objects.requireNonNull(Objects.requireNonNull(call.input()).area()));
            return HohenheimMicrocopy.STORAGE_AREA.of("unregistered").withArg("area", area.words())
                .withArg("server", serverName(server));
        });
    }

    private StorageAreaActions() {
    }

    /** @return the presses on a server's page, there while an app or a restore is refused for one of its areas */
    static @NonNull List<PanelAction<Row>> acceptPlaced() {
        return List.of(placed(ACCEPT, "accept_storage_area_data"), placed(ACCEPT_NEW, "accept_new_storage"));
    }

    private static @NonNull PanelAction<Row> placed(@NonNull Operation<Row, GivenArea, Microcopy> operation,
                                                    @NonNull String id) {
        Microcopy press = HohenheimMicrocopy.HOHENHEIM.of(id);
        return PanelAction.<Row, Microcopy>placesToasting(operation, ActionPlacement.ROW, said -> said)
            .confirmation(ConfirmationSpec.builder().title(press).confirmLabel(press)
                .body(HohenheimMicrocopy.STORAGE_AREA.of(id + "_confirm")).build())
            .inputValues((server, request) -> {
                StorageAreas.Area away = AreaData.refusedAreas().get((Integer) server.get(HostModel.ID));
                return away == null ? Map.of() : Map.of(DISK_AREA.getName(), away.root());
            })
            .hiddenWhenAmong((servers, access) -> {
                Set<Integer> away = AreaData.refusedAreas().keySet();
                return server -> server instanceof HeldRow || !away.contains((Integer) server.get(HostModel.ID));
            })
            .inlineInRow(false)
            .build();
    }

    private static Operation.@NonNull Builder<Row, Void, Void> declared(@NonNull String id) {
        return onServer(id).command(CmsCommands.EXTERNAL);
    }

    /** @return an operation an operator runs on one server, worded by the id's own catalog keys */
    static Operation.@NonNull Builder<Row, Void, Void> onServer(@NonNull String id) {
        return Operation.declare(HohenheimIds.id(id))
            .happened(OperationSentences.of(id))
            .label(HohenheimMicrocopy.HOHENHEIM.of(id))
            .description(HohenheimMicrocopy.HOHENHEIM.of(id + "_description"))
            .one(SubjectType.record(HostModel.REF)).gate(HohenheimSources.OPERATOR);
    }

    private static @NonNull String serverName(@NonNull Row server) {
        return String.valueOf((Object) server.get(HostModel.NAME));
    }
}
