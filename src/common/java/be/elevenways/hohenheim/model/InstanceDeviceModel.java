package be.elevenways.hohenheim.model;

import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.code.RecordModels;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;

import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.instance.DeviceType;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;

/**
 * One attached instance device: an extra disk (a daemon-side custom volume), an
 * extra NIC, or an install-media CD-ROM over an operator-published ISO volume.
 * The row is the DESIRED state the deploy reconciles onto the daemon;
 * its reservation in the core ledger is charged by the beforeWrite hook adjacent
 * to this row's write (the InstanceModel.QUOTA_BUCKET shape), so two racing
 * attaches cannot both spend the last slot.
 *
 * AIDEV-NOTE: rows are HARD-deleted (detach and destroy-cleanup), never
 * soft-deleted -- the remove-hook release pairing is the only release lane, unlike
 * instances whose destroy soft-deletes.
 */
public class InstanceDeviceModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("instance_device");
    /** The instance device model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<InstanceDeviceModel> REF = ModelRef.of(InstanceDeviceModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID));

    /** THE short code a device is named by in an assistant's tools: "DV12". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "DV"));

    static {
        AssistantNoun.declare(MODEL_ID, InstanceDeviceModel.class, "app_device");
    }

    public static final String TYPE_DISK = "disk";
    public static final String TYPE_NIC = "nic";

    /**
     * An install-media CD-ROM: references an OPERATOR-published ISO volume on the
     * instance's host by name ({@link #SOURCE_MEDIA}). Charges no quota (the media is
     * shared operator state, not tenant storage) and detaching never deletes the volume.
     */
    public static final String TYPE_CDROM = "cdrom";

    /** A graphics card of the server, with every function of its slot. */
    public static final String TYPE_GPU = "gpu";

    /** Any other card of the server: a controller, a network card. */
    public static final String TYPE_CARD = "card";

    /** A USB device of the server. */
    public static final String TYPE_USB = "usb";

    /** A whole drive of the server. */
    public static final String TYPE_DRIVE = "drive";

    /** A device file of the server, by its path. */
    public static final String TYPE_DEVICE_FILE = "device_file";

    /** Device names become daemon device/volume names; keep them tight and portable. */
    private static final String NAME_PATTERN = "[a-z][a-z0-9-]{0,30}";

    /**
     * What separates a card row's further functions from the row's own name in its daemon's definition
     * ({@code gpu--1}): never part of a row's own name, so no row can be read as another's function.
     */
    public static final String FUNCTION_SEPARATOR = "--";

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The app the device is attached to, which an assistant names by its code ({@code list kind=app_device of=AP}). */
    public static final IntegerField INSTANCE_ID = SCHEMA.addField(
        IntegerField.builder().name("instance_id")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("instance"))
            .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.supplied(() -> List.of(InstanceModel.MODEL_ID)))
            .build());

    public static final EnumField TYPE = SCHEMA.addField(EnumField.builder("type")
        .value(TYPE_DISK, v -> v.displayName("Disk").icon("hard-drive")
            .label(HohenheimMicrocopy.INSTANCE_DEVICE.of("disk")))
        .value(TYPE_NIC, v -> v.displayName("NIC").icon("network-wired")
            .label(HohenheimMicrocopy.INSTANCE_DEVICE.of("nic")))
        .value(TYPE_CDROM, v -> v.displayName("Install media").icon("compact-disc")
            .label(HohenheimMicrocopy.INSTANCE_DEVICE.of("cdrom")))
        .value(TYPE_GPU, v -> v.displayName("Graphics card").icon("display")
            .label(HohenheimMicrocopy.INSTANCE_DEVICE.of("kind_gpu")))
        .value(TYPE_CARD, v -> v.displayName("Controller or card").icon("microchip")
            .label(HohenheimMicrocopy.INSTANCE_DEVICE.of("kind_card")))
        .value(TYPE_USB, v -> v.displayName("USB device").icon("plug")
            .label(HohenheimMicrocopy.INSTANCE_DEVICE.of("kind_usb")))
        .value(TYPE_DRIVE, v -> v.displayName("Whole drive").icon("hard-drive")
            .label(HohenheimMicrocopy.INSTANCE_DEVICE.of("kind_drive")))
        .value(TYPE_DEVICE_FILE, v -> v.displayName("Device file").icon("file")
            .label(HohenheimMicrocopy.INSTANCE_DEVICE.of("kind_device_file")))
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("device_type"))
        .help(HohenheimMicrocopy.HELP.of("instance_device_kind"))
        .build());

    // User data (a device name), never localized.
    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("name"))
        .help(HohenheimMicrocopy.HELP.of("instance_device_name"))
        .build());

    /** Disk size in GB (the quota-charged amount); null for NICs. */
    public static final IntegerField SIZE_GB = SCHEMA.addField(
        IntegerField.builder().name("size_gb")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("device_size_gb"))
            .help(HohenheimMicrocopy.HELP.of("instance_device_size"))
            .byteSize(ByteUnit.GIGABYTE)
            .build());

    /** The host-side ISO volume name a cdrom row attaches; null for disks and NICs. */
    public static final StringField SOURCE_MEDIA = SCHEMA.addField(
        StringField.builder().name("source_media")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("device_source_media"))
            .help(HohenheimMicrocopy.HELP.of("device_source_media"))
            .build());

    /**
     * The device of the app's server a given row names, as the server's read prints it ({@code pci:0000:01:00.0},
     * {@code usb:0627:0001:SERIAL}, a drive's serial) or a device file's path; null for the app's own devices.
     */
    public static final StringField HOST_DEVICE = SCHEMA.addField(
        StringField.builder().name("host_device")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("device_host_device"))
            .help(HohenheimMicrocopy.HELP.of("device_host_device"))
            .build());

    /**
     * Whether a graphics card a container shares also computes: off, it plays video through its render node; on, an
     * AMD card's holder is also given /dev/kfd, the door its compute programs (ROCm) go through, which reaches more of
     * the card (InstanceDevices.computeFiles). False for every other row.
     */
    public static final BooleanField COMPUTES = SCHEMA.addField(BooleanField.builder("computes").defaultValue(false)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("device_computes"))
        .help(HohenheimMicrocopy.HELP.of("device_computes"))
        .build());

    /** The ledger bucket this row's reservation was charged to (reserve hook stamps it). */
    public static final StringField QUOTA_BUCKET = SCHEMA.addField(
        StringField.builder().name("quota_bucket").build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("created_at")).build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    static {
        SCHEMA.setDisplayFields(NAME);
        SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row == null) {
                return;
            }
            if (row.has(NAME.getName())) {
                requireName(row.get(NAME), row.get(ID) == null);
            }
            // A cdrom write that CARRIES the type must name its ISO volume: a mediumless
            // CD-ROM device has nothing to attach and would only fail at the daemon with
            // a worse name.
            if (row.has(TYPE.getName()) && TYPE_CDROM.equals(row.get(TYPE.getName()))) {
                String media = row.has(SOURCE_MEDIA.getName())
                    ? row.get(SOURCE_MEDIA) : null;
                if (media == null || media.isBlank()) {
                    throw Violations.ofField("source_media", media,
                        HohenheimMicrocopy.VIOLATIONS.of("device_media_required"));
                }
            }
            // A device of the server is named by what its read prints, or by its path: a row naming none gives nothing.
            if (row.has(TYPE.getName()) && DeviceType.parse(row.get(TYPE.getName())) instanceof DeviceType type
                    && type.fromServer()) {
                String device = row.has(HOST_DEVICE.getName()) ? row.get(HOST_DEVICE) : null;
                if (device == null || device.isBlank()) {
                    throw Violations.ofField("host_device", device,
                        HohenheimMicrocopy.VIOLATIONS.of("device_host_device_required"));
                }
            }
            // A disk write that CARRIES the type must carry a real size (a sizeless
            // disk would reserve 0 and count nothing); a size update alone is judged
            // on the staged value.
            boolean declaresDisk = row.has(TYPE.getName())
                && TYPE_DISK.equals(row.get(TYPE.getName()));
            if (declaresDisk || row.has(SIZE_GB.getName())) {
                Integer size = row.has(SIZE_GB.getName()) ? row.get(SIZE_GB) : null;
                boolean disk = declaresDisk || !row.has(TYPE.getName());
                if (disk) requireDiskSize(size);
            }
        });
    }

    /** Existing names may predate the reserved separator for a card's further functions. */
    public static void requireName(@Nullable String name, boolean creating) {
        if (name == null || !name.matches(NAME_PATTERN) || "root".equals(name)
                || "eth0".equals(name) || creating && name.contains(FUNCTION_SEPARATOR)) {
            throw Violations.ofField(NAME.getName(), name, HohenheimMicrocopy.VIOLATIONS.of("device_name_invalid")
                .withArg("name", String.valueOf(name)));
        }
    }

    public static void requireDiskSize(@Nullable Integer size) {
        if (size == null || size < 1) {
            throw Violations.ofField(SIZE_GB.getName(), size, HohenheimMicrocopy.VIOLATIONS.of("device_size_invalid"));
        }
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("app device", "app devices", Map.of(NounFact.ARTICLE, "an")),
        "nl", new Noun.Forms("app-apparaat", "app-apparaten", Map.of(NounFact.GENDER, "neuter"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "InstanceDevice"; }
    @Override public String getTableName() { return "instance_devices"; }
    @Override public Schema getSchema() { return SCHEMA; }

    /** A device's change is filed on its instance; the quota stamp is the charge hook's bookkeeping, never recorded. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .except(QUOTA_BUCKET).filedOn(InstanceModel.class, row -> row.get(INSTANCE_ID)));
}
