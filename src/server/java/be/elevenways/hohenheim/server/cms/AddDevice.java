package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.instance.DeviceHolder;
import be.elevenways.hohenheim.instance.DeviceType;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.RecordNames;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.host.HostDevices;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The ONE Add a device dialog of an app's Devices tab (board FO157 screen 2): a new disk, a network card, or one of
 * its server's own devices picked from the server's read, each device with what this kind of app may do with it and
 * when it reaches the app, a device file by its path. It writes through the device form's own write
 * ({@link InstanceAttachmentParts#attach}), as app_device_set does.
 *
 * AIDEV-NOTE: which choices and devices the dialog offers are facts of the kind ({@code supportsDevices},
 * {@code deviceHolder}) and of the member ({@link DeviceType#holding}), never a kind list here; a device of the server
 * is an operator's to give, so the third choice is offered to an operator alone, and the dialog itself to whoever may
 * change the app's devices. The device list is the server's last read, its row names what was picked; the give
 * itself judges the pick again (InstanceDevices.give), so a list read before a change can only be refused in words.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class AddDevice {

    /** The choice of a new disk. */
    static final String DISK = InstanceDeviceModel.TYPE_DISK;

    /** The choice of a network card. */
    static final String NIC = InstanceDeviceModel.TYPE_NIC;

    /** The choice of a device of the server. */
    static final String SERVER = "server";

    /** The device list's row for a device file, typed by its path. */
    static final String FILE = "file";

    /** Why the dialog is kept from assistants. */
    private static final String TOOL = "app_device_set attaches a disk or network card and gives a device of the"
        + " server by typed arguments, through the same write";

    /** What is added: a new disk, a network card, one of the server's own. */
    static final StringField GIVE = StringField.builder("give")
        .label(HohenheimMicrocopy.INSTANCE_DEVICE.of("add_what")).required().build();

    /** The device of the server picked, as its read prints it, or {@link #FILE}. */
    static final StringField DEVICE = StringField.builder("device")
        .label(HohenheimMicrocopy.INSTANCE_DEVICE.of("add_which")).required().build();

    /** A device file's path on the server; the example is a path, never words. */
    static final StringField PATH = StringField.builder("path")
        .label(HohenheimMicrocopy.INSTANCE_DEVICE.of("add_path")).placeholder("/dev/ttyUSB0").monospace().required()
        .build();

    // The server's devices are the rows of one list, a ring leading each, every row with its own sentence; the three
    // choices above it stay cards (board FO157 screen 2). A device file's path stands right under that list, saying
    // whose path it is.
    private static final FormSpec FORM = FormSpec.builder()
        .add(Select.of(GIVE).options(OptionSource.dynamic(AddDevice::choices))
            .presentation(Select.Presentation.CARDS).build())
        .add(InstanceDeviceModel.NAME)
        .add(InstanceDeviceModel.SIZE_GB)
        .add(Select.of(DEVICE).options(OptionSource.dynamic(AddDevice::devices))
            .presentation(Select.Presentation.ROWS)
            .help(record -> record instanceof Row app && holderOf(app) != null
                ? Objects.requireNonNull(holderOf(app)).words() : null)
            .build())
        .add(Plain.of(PATH).withHelp(record -> record instanceof Row app
            ? HohenheimMicrocopy.INSTANCE_DEVICE.of("add_path_lead").withArg("server", serverName(app)) : null))
        // Computing is the tool's choice too (app_device_set computes): a graphics card a container shares, off unless
        // chosen; the give refuses it for anything else in words.
        .add(InstanceDeviceModel.COMPUTES)
        .showWhen(InstanceDeviceModel.NAME.getName(), GIVE.getName(), DISK, NIC)
        .showWhen(InstanceDeviceModel.SIZE_GB.getName(), GIVE.getName(), DISK)
        .showWhen(DEVICE.getName(), GIVE.getName(), SERVER)
        .showWhen(PATH.getName(), DEVICE.getName(), FILE)
        .showWhen(InstanceDeviceModel.COMPUTES.getName(), GIVE.getName(), SERVER)
        .build();

    /**
     * What the dialog answered.
     *
     * @param give     {@link #DISK}, {@link #NIC} or {@link #SERVER}
     * @param name     a new disk's or network card's name
     * @param size_gb  a new disk's size, named as the form's entry: the pipeline binds a record by its entries' names
     * @param device   the device of the server picked, or {@link #FILE}
     * @param path     a device file's path
     * @param computes whether a graphics card a container shares also computes
     */
    public record NewDevice(@Nullable String give, @Nullable String name, @Nullable Integer size_gb,
                            @Nullable String device, @Nullable String path, @Nullable Boolean computes) {
    }

    private static final OperationInput<NewDevice> INPUT = OperationInput.of(FORM, NewDevice.class,
        values -> new NewDevice(values.get(GIVE), values.get(InstanceDeviceModel.NAME),
            values.get(InstanceDeviceModel.SIZE_GB), values.get(DEVICE), values.get(PATH),
            values.get(InstanceDeviceModel.COMPUTES)));

    /** Adds a device to the app it is asked on, answered with the new device row's id. */
    public static final Operation<Row, NewDevice, Integer> ADD = Operation.declare(HohenheimIds.id("instance_device_add"))
        .happened(OperationSentences.of("instance_device_add"))
        .label(HohenheimMicrocopy.INSTANCE_DEVICE.of("add_device"))
        .icon(Icon.of("plus"))
        .one(InstanceOperations.INSTANCE)
        .notForAssistants(TOOL)
        .gate(OperationGate.open())
        .input(INPUT)
        .result(Integer.class)
        .command(OperationCommand.perSubject().execution(CommandExecution.OUTSIDE_TRANSACTION))
        .facts(OperationFact.REACHES_OUTSIDE)
        .register();

    static {
        OperationHandlers.attach(ADD)
            .authorize((app, input, access) -> InstanceDevices.mayChangeDevicesOf(access, app.get(InstanceModel.ID))
                ? null : new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "app " + app.get(InstanceModel.ID)
                    + " takes no device from this caller"))
            .preflight((app, input) -> attachment(app, input))
            .handle(call -> attachment(call.subject(), call.input()).attach());
    }

    private AddDevice() {
    }

    /**
     * @return the Devices tab's Add a device, its dialog titled by the app and opened wide, so the three choices stand
     *         on one line and the server's devices read as one list; its button gives to the app by name
     */
    static @NonNull PanelAction<Row> action() {
        return PanelAction.<Row, Integer>places(ADD, ActionPlacement.ROW, (request, deviceId) -> {
                Microcopy arrival = deviceId == null ? null : InstanceDevices.arrivalOf(deviceId);
                return CmsActionResult.refreshWithToast(arrival == null
                    ? HohenheimMicrocopy.INSTANCE_DEVICE.of("add_done")
                    : HohenheimMicrocopy.INSTANCE_DEVICE.of("give_done").withArg("arrival", arrival));
            })
            .inputValues((app, request) -> {
                List<FieldOption<String>> offered = choices(EditContext.of(request.access()).withRecord(app));
                // The board opens on a device of the server where the reader may give one, else on the first choice.
                String first = offered.isEmpty() ? DISK : offered.stream().anyMatch(o -> SERVER.equals(o.value()))
                    ? SERVER : String.valueOf(offered.getFirst().value());
                return Map.of(GIVE.getName(), first);
            })
            .inWideDialog()
            .confirmation(dialog(HohenheimMicrocopy.INSTANCE_DEVICE.of("add_device"),
                HohenheimMicrocopy.INSTANCE_DEVICE.of("add_confirm")))
            .dynamicConfirmation(app -> {
                String name = String.valueOf((Object) app.get(InstanceModel.NAME));
                return dialog(Microcopy.literal(name),
                    HohenheimMicrocopy.INSTANCE_DEVICE.of("give_to").withArg("app", name));
            })
            .build();
    }

    /**
     * @param confirm the button: "Give it to Windows test", whichever choice is taken; a dialog's button is drawn
     *                once, as it opens
     */
    private static @NonNull ConfirmationSpec dialog(@NonNull Microcopy body, @NonNull Microcopy confirm) {
        return ConfirmationSpec.of(HohenheimMicrocopy.INSTANCE_DEVICE.of("add_device"), confirm, body,
            ActionStyle.DEFAULT);
    }

    /** @return whether the dialog has any choice for this reader on this app */
    static boolean offersAny(@NonNull Row app, @NonNull EditContext context) {
        return !choices(context.withRecord(app)).isEmpty();
    }

    /** @return the kind of app's facts of holding the server's devices, null for a kind given none */
    private static @Nullable DeviceHolder holderOf(@NonNull Row app) {
        InstanceKindHandler handler = InstanceKinds.handlerOf(app);
        return handler == null ? null : handler.deviceHolder();
    }

    /** @return the three choices as this reader may take them for the app: its kind's facts, an operator's third */
    static @NonNull List<FieldOption<String>> choices(@NonNull EditContext context) {
        List<FieldOption<String>> options = new ArrayList<>();
        if (!(context.record() instanceof Row app)) {
            return options;
        }
        InstanceKindHandler handler = InstanceKinds.handlerOf(app);
        if (handler == null) {
            return options;
        }
        String server = serverName(app);
        if (handler.supportsDevices()) {
            options.add(FieldOption.of(DISK, HohenheimMicrocopy.INSTANCE_DEVICE.of("add_disk_choice"))
                .withDescription(HohenheimMicrocopy.INSTANCE_DEVICE.of("add_disk_choice_lead").withArg("server", server)));
            options.add(FieldOption.of(NIC, HohenheimMicrocopy.INSTANCE_DEVICE.of("add_nic_choice"))
                .withDescription(HohenheimMicrocopy.INSTANCE_DEVICE.of("add_nic_choice_lead")));
        }
        if (handler.deviceHolder() != null && HohenheimAccess.isAdmin(context.accessContext())) {
            options.add(FieldOption.of(SERVER, HohenheimMicrocopy.INSTANCE_DEVICE.of("add_server_choice")
                    .withArg("server", server))
                .withDescription(HohenheimMicrocopy.INSTANCE_DEVICE.of("add_server_choice_lead")
                    .withArg("server", server)));
        }
        return options;
    }

    /**
     * @return the server's devices this kind of app can hold, each with its model and what happens when it is given
     *         (or, refused, why), the device file last; a kind it cannot hold is left out, which the entry's one quiet
     *         sentence explains, and so is what the server keeps for itself (its disk's controller, the card it is
     *         reached over, a drive in use): its own page says why. Two queries however many devices.
     */
    static @NonNull List<FieldOption<String>> devices(@NonNull EditContext context) {
        List<FieldOption<String>> options = new ArrayList<>();
        if (!(context.record() instanceof Row app) || holderOf(app) == null) {
            return options;
        }
        DeviceHolder holder = Objects.requireNonNull(holderOf(app));
        Integer appId = app.get(InstanceModel.ID);
        Integer serverId = app.get(InstanceModel.HOST_ID);
        Row server = serverId == null ? null : Models.get(HostModel.class).findById(serverId);
        String serverName = serverName(app);
        String appName = String.valueOf((Object) app.get(InstanceModel.NAME));
        HostDevices.Reading reading = server == null ? null : HostDevices.storedOf(server);
        if (reading != null) {
            List<HostDevices.Held> held = HostDevices.heldOn(Objects.requireNonNull(server), reading);
            Set<Integer> holders = new LinkedHashSet<>();
            held.forEach(each -> each.rows().forEach(row -> holders.add(row.get(InstanceDeviceModel.INSTANCE_ID))));
            Map<Integer, String> names = holders.isEmpty() ? Map.of()
                : RecordNames.byId(InstanceModel.class, InstanceModel.ID, InstanceModel.NAME, holders);
            for (HostDevices.Held each : held) {
                HostDevices.Listed device = each.device();
                DeviceType.Holding holding = device.type().holding(holder);
                boolean mine = each.rows().stream()
                    .anyMatch(row -> Objects.equals(row.get(InstanceDeviceModel.INSTANCE_ID), appId));
                boolean itsOwn = device.held() != null && device.held() != HostDevices.ServerHold.SCREEN;
                if (holding == DeviceType.Holding.NONE || device.part() || mine || itsOwn
                        || reading.find(device.identity()) == null) {
                    continue;
                }
                options.add(option(device, holding, holder, each.rows(), names, reading, serverName, appName));
            }
        }
        if (DeviceType.DEVICE_FILE.holding(holder) != DeviceType.Holding.NONE) {
            options.add(FieldOption.of(FILE, DeviceType.DEVICE_FILE.words())
                .withDescription(HohenheimMicrocopy.INSTANCE_DEVICE.of("add_file_lead").withArg("server", serverName)
                    .withArg("app", appName).withArg("arrival", DeviceType.DEVICE_FILE.arrives(holder).words())));
        }
        return options;
    }

    /** @return one device of the server as the dialog offers it: what happens when given, or why it cannot be */
    private static @NonNull FieldOption<String> option(HostDevices.@NonNull Listed device,
                                                       DeviceType.@NonNull Holding holding,
                                                       @NonNull DeviceHolder holder, @NonNull List<Row> rows,
                                                       @NonNull Map<Integer, String> names,
                                                       HostDevices.@NonNull Reading reading,
                                                       @NonNull String server, @NonNull String app) {
        FieldOption<String> option = FieldOption.of(device.identity(), HostDevices.kindWords(device));
        boolean shared = holding == DeviceType.Holding.SHARED;
        Microcopy refused = shared
            ? device.held() != null && device.held() != HostDevices.ServerHold.SCREEN
                ? HostDevices.notWhole(server, device, reading) : null
            : HostDevices.notWhole(server, device, reading);
        List<Microcopy> others = new ArrayList<>();
        for (Row row : rows) {
            others.add(Microcopy.literal(names.getOrDefault(row.get(InstanceDeviceModel.INSTANCE_ID), "-")));
        }
        if (refused == null && !others.isEmpty() && !(shared && sharedByAll(rows))) {
            refused = HohenheimMicrocopy.INSTANCE_DEVICE.of("add_held_by").withArg("holder", Microcopy.list(others));
        }
        if (refused != null) {
            return option.disabledBecause(HohenheimMicrocopy.INSTANCE_DEVICE.of("add_device_refused")
                .withArg("model", device.modelWords()).withArg("cause", refused));
        }
        Microcopy arrival = device.type().arrives(holder).words();
        Microcopy happens;
        if (shared) {
            List<Microcopy> with = new ArrayList<>();
            with.add(Microcopy.literal(server));
            with.addAll(others);
            happens = HohenheimMicrocopy.INSTANCE_DEVICE.of("add_shared_lead").withArg("app", app)
                .withArg("with", Microcopy.list(with)).withArg("arrival", arrival);
        } else if (reading.wouldWait(device)) {
            // Given whole, it reaches the app only once its server restarted (its own screen's card, or the kernel
            // setting that keeps cards apart): the dialog says so in the board's words.
            happens = HohenheimMicrocopy.INSTANCE_DEVICE.of(device.held() == HostDevices.ServerHold.SCREEN
                    ? "add_whole_after_restart_screen" : "add_whole_after_restart").withArg("app", app)
                .withArg("server", server);
        } else {
            happens = HohenheimMicrocopy.INSTANCE_DEVICE.of("add_whole_lead").withArg("app", app)
                .withArg("arrival", arrival);
        }
        return option.withDescription(HohenheimMicrocopy.INSTANCE_DEVICE.of("add_device_lead")
            .withArg("model", device.modelWords()).withArg("happens", happens));
    }

    /** @return whether every row holding the device holds it shared, by its kind of app's facts */
    private static boolean sharedByAll(@NonNull List<Row> rows) {
        for (Row row : rows) {
            Row other = Models.get(InstanceModel.class).findById(row.get(InstanceDeviceModel.INSTANCE_ID));
            InstanceKindHandler handler = other == null ? null : InstanceKinds.handlerOf(other);
            DeviceHolder holder = handler == null ? null : handler.deviceHolder();
            DeviceType type = DeviceType.parse(row.get(InstanceDeviceModel.TYPE));
            if (holder == null || type == null || type.holding(holder) != DeviceType.Holding.SHARED) {
                return false;
            }
        }
        return true;
    }

    private static @NonNull String serverName(@NonNull Row app) {
        Integer serverId = app.get(InstanceModel.HOST_ID);
        return serverId == null ? "-" : HostModel.labelOf(serverId);
    }

    private record Attachment(int app, @NonNull DeviceType type, @NonNull String name, int size,
                              @NonNull String device, boolean computes) {
        int attach() {
            return RawValues.intOr(InstanceAttachmentParts.attach(app, type, name, size, device, computes), 0);
        }
    }

    /** The dialog's read-only checks, repeated at submission against the current list and occupied names. */
    private static @NonNull Attachment attachment(@NonNull Row app, @NonNull NewDevice input) {
        int appId = app.get(InstanceModel.ID);
        if (DISK.equals(input.give()) || NIC.equals(input.give())) {
            boolean disk = DISK.equals(input.give());
            String name = Objects.toString(input.name(), "");
            InstanceDeviceModel.requireName(name, true);
            if (disk) InstanceDeviceModel.requireDiskSize(input.size_gb());
            InstanceDevices.requireAbsentRow(appId, name);
            return new Attachment(appId, disk ? DeviceType.DISK : DeviceType.NIC, name,
                disk ? Objects.requireNonNull(input.size_gb()) : 0, "", false);
        }
        if (SERVER.equals(input.give())) {
            boolean file = FILE.equals(input.device());
            String device = Objects.toString(file ? input.path() : input.device(), "").trim();
            DeviceType type = file ? DeviceType.DEVICE_FILE : listedType(app, device);
            Microcopy invalid = file ? InstanceDevices.invalidFile(device) : null;
            if (invalid != null) throw Violations.ofField(PATH.getName(), device, invalid);
            return new Attachment(appId, type, freeName(appId, type), 0, device,
                Boolean.TRUE.equals(input.computes()));
        }
        throw Violations.ofField(GIVE.getName(), input.give(), HohenheimMicrocopy.VIOLATIONS.of("device_add_choice"));
    }

    /** @return the kind of the device the server's read lists under {@code device}; refused in words when none */
    private static @NonNull DeviceType listedType(@NonNull Row app, @NonNull String device) {
        Integer serverId = app.get(InstanceModel.HOST_ID);
        Row server = serverId == null ? null : Models.get(HostModel.class).findById(serverId);
        HostDevices.Reading reading = server == null ? null : HostDevices.storedOf(server);
        HostDevices.Listed listed = reading == null ? null : reading.find(device);
        if (listed == null) {
            throw Violations.ofField(DEVICE.getName(), device, HohenheimMicrocopy.VIOLATIONS.of("device_add_unlisted")
                .withArg("server", serverName(app)));
        }
        return listed.type();
    }

    /** @return a device name the app does not hold yet, after the kind: gpu, gpu-2, device-file */
    static @NonNull String freeName(int appId, @NonNull DeviceType type) {
        Set<String> taken = new LinkedHashSet<>();
        for (Row row : new InstanceDevices().rowsFor(appId)) {
            taken.add(String.valueOf((Object) row.get(InstanceDeviceModel.NAME)));
        }
        String base = type.token().replace('_', '-');
        String name = base;
        for (int next = 2; taken.contains(name); next++) {
            name = base + "-" + next;
        }
        return name;
    }
}
