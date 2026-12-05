package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.host.DeviceApp;
import be.elevenways.hohenheim.host.DeviceView;
import be.elevenways.hohenheim.host.DevicesView;
import be.elevenways.hohenheim.instance.DeviceType;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.RecordNames;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolver;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * The devices of a server an app can be given (graphics cards, other cards, USB devices, whole drives), read on the
 * server's heartbeat beside its drives ({@link HostDrives}) and kept on its row, each with its ONE holder: the app
 * whose device row names it, else the server itself with the reason it keeps it.
 *
 * AIDEV-NOTE: the holder is DERIVED on every read, never stored: the rows say which app holds what, the reading says
 * what the server keeps (its own screen, the network card it is reached over, the controller its system disk is
 * behind, a drive that holds anything, and on a server that can keep a card apart everything in the same IOMMU group
 * as one of those). An Incus server is read from its daemon's {@code GET /1.0/resources} plus one shell read of what
 * the resources do not say (the IOMMU groups, {@code boot_vga}, the default route, the class of each card): every file
 * it reads is world-readable, so the service reads it as itself, no helper arm. A server without Incus (Docker only)
 * lists its graphics cards alone, from the same shell read: all a Docker app can hold of a server's devices besides a
 * device file, which is given by its path.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class HostDevices {

    /** The key the reading is kept under on the server's row. */
    static final String KEY = "devices";

    /** The read line of a server's device, followed by what it is known by. */
    public static final String READ_LINE = "device ";

    /** The read line saying a server cannot keep a card apart. */
    public static final String APART_LINE = "devices";

    /** The PCI class of a bridge: a part every machine is built from, listed behind the page's one quiet link. */
    private static final String BRIDGE_CLASS = "0x06";

    private static final String MARK = "@@";

    private HostDevices() {
    }

    /** Why the server itself keeps a device: one vocabulary, each with its words. */
    public enum ServerHold {

        /** The graphics card the server draws its own screen on. */
        SCREEN,

        /** The network card its default route leaves by. */
        REACHED,

        /** The controller its system disk is behind. */
        SYSTEM_DISK,

        /** A drive that holds anything (its system, a pool, an array, a group, a filesystem). */
        DRIVE,

        /** A card in the same IOMMU group as one of those. */
        GROUP;

        /** @return the stored token */
        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }

        /** @return the member a token names, null for one this build does not know */
        public static @Nullable ServerHold ofToken(@Nullable Object token) {
            for (ServerHold hold : values()) {
                if (hold.token().equals(token)) {
                    return hold;
                }
            }
            return null;
        }

        /** @return why the server keeps it, the server named */
        @NonNull Microcopy words(@NonNull String server) {
            return switch (this) {
                case SCREEN -> HohenheimMicrocopy.SERVER_OVERVIEW.of("device_held_screen").withArg("server", server);
                case REACHED -> HohenheimMicrocopy.SERVER_OVERVIEW.of("device_held_reached").withArg("server", server);
                case SYSTEM_DISK -> HohenheimMicrocopy.SERVER_OVERVIEW.of("device_held_system_disk")
                    .withArg("server", server);
                case DRIVE -> HohenheimMicrocopy.SERVER_OVERVIEW.of("device_held_drive").withArg("server", server);
                case GROUP -> HohenheimMicrocopy.SERVER_OVERVIEW.of("device_held_group").withArg("server", server);
            };
        }
    }

    /**
     * One device of a server as its read listed it.
     *
     * @param identity  what it is known by, as the server's read prints it: {@code pci:<address>}, {@code usb:<vendor>:
     *                  <product>[:<serial>]}, a drive's identity ({@link HostDrives#identity})
     * @param type      its kind
     * @param model     its model as the hardware reports it
     * @param place     where it is: a card's slot, a USB bus and device number, a drive's kernel name
     * @param detail    what kind of card it is (graphics, network, controller, sound), null for none
     * @param addresses a card's PCI addresses, its first function first
     * @param group     a card's IOMMU group, null where the server keeps none apart
     * @param path      a drive's path on the server, null for any other kind
     * @param files     a graphics card's device files (its render node first), what a Docker app is made with
     * @param held      why the server keeps it, null when it can be given
     */
    public record Listed(@NonNull String identity, @NonNull DeviceType type, @NonNull String model,
                         @NonNull String place, @Nullable String detail, @NonNull List<String> addresses,
                         @Nullable Integer group, @Nullable String path, @NonNull List<String> files,
                         @Nullable ServerHold held) {

        @NonNull Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("identity", this.identity);
            map.put("type", this.type.token());
            map.put("model", this.model);
            map.put("place", this.place);
            map.put("detail", this.detail);
            map.put("addresses", this.addresses);
            map.put("group", this.group);
            map.put("path", this.path);
            map.put("files", this.files);
            map.put("held", this.held == null ? null : this.held.token());
            return map;
        }

        static @Nullable Listed fromMap(@NonNull Map<?, ?> map) {
            DeviceType type = DeviceType.parse(map.get("type"));
            if (type == null || !(map.get("identity") instanceof String identity)) {
                return null;
            }
            return new Listed(identity, type, Objects.toString(map.get("model"), ""),
                Objects.toString(map.get("place"), ""), text(map.get("detail")), strings(map.get("addresses")),
                map.get("group") instanceof Number group ? group.intValue() : null, text(map.get("path")),
                strings(map.get("files")), ServerHold.ofToken(map.get("held")));
        }

        /** @return whether it is a part every machine is built from (a bridge), which the page keeps behind a link */
        public boolean part() {
            return this.type == DeviceType.CARD && "bridge".equals(this.detail);
        }
    }

    /**
     * A server's devices as its last read found them.
     *
     * @param apart   whether the server can keep a card apart from the rest of itself (it has IOMMU groups); null
     *                when the read could not tell
     * @param devices every device it lists, the parts every machine is built from among them
     * @param gone    when each device an app holds was first missing from the read, by identity
     * @param readAt  when it was read
     * @param lost    each device an app holds that the read no longer lists, as an earlier read listed it
     */
    public record Reading(@Nullable Boolean apart, @NonNull List<Listed> devices, @NonNull Map<String, Instant> gone,
                          @Nullable Instant readAt, @NonNull List<Listed> lost) {

        /** @return the device listed under {@code identity}, null when the read did not list it */
        public @Nullable Listed find(@NonNull String identity) {
            for (Listed device : this.devices) {
                if (device.identity().equals(identity)) {
                    return device;
                }
            }
            return null;
        }

        /** @return the device as this read or, for one gone since, an earlier read listed it; null when never */
        public @Nullable Listed known(@NonNull String identity) {
            Listed listed = this.find(identity);
            if (listed != null) {
                return listed;
            }
            for (Listed device : this.lost) {
                if (device.identity().equals(identity)) {
                    return device;
                }
            }
            return null;
        }
    }

    // -- reading ------------------------------------------------------------------------------------------------------

    /**
     * Reads the server's devices now and keeps them on its row; a quarantined server, or one whose read fails, keeps
     * what it had. Never throws: a heartbeat goes on.
     *
     * @param incus the server's Incus daemon, null for a server without one
     */
    public static void observe(@NonNull Row server, @Nullable IncusClient incus) {
        if (server.get(HostModel.QUARANTINED_AT) != null) {
            return;
        }
        try {
            Reading reading = read(server, incus);
            if (reading != null) {
                Row fresh = Models.get(HostModel.class).findById(server.get(HostModel.ID));
                if (fresh != null) {
                    record(fresh, reading);
                }
            }
        } catch (IOException | RuntimeException unread) {
            Blast.log("DEVICES:", server.get(HostModel.NAME), "not read -", unread.getMessage());
        }
    }

    /**
     * @param incus the server's Incus daemon, null for a server without one
     * @return the server's devices, null when the shell read did not end
     */
    static @Nullable Reading read(@NonNull Row server, @Nullable IncusClient incus) throws IOException {
        Map<String, Object> resources = incus == null ? null : incus.resources();
        HostShell.Result result = HostShell.forHost(server).run(script());
        Map<String, List<String>> parts = parts(result.text());
        if (!parts.containsKey("end")) {
            return null;
        }
        return derive(server, resources, parts);
    }

    /** @return the shell read of what the daemon's resources do not say; every file it reads is world-readable */
    static @NonNull String script() {
        return "echo '" + MARK + "apart'; ls /sys/kernel/iommu_groups 2>/dev/null | wc -l; "
            + "echo '" + MARK + "pci'; for d in /sys/bus/pci/devices/*; do [ -e \"$d\" ] || continue; "
            + "echo \"${d##*/} $(cat \"$d/class\" 2>/dev/null) $(cat \"$d/boot_vga\" 2>/dev/null || echo -)"
            + " $(cat \"$d/vendor\" 2>/dev/null) $(cat \"$d/device\" 2>/dev/null)\"; done; "
            + "echo '" + MARK + "route'; awk '$2==\"00000000\" {print $1; exit}' /proc/net/route 2>/dev/null; "
            + "echo '" + MARK + "drm'; for r in /sys/class/drm/renderD* /sys/class/drm/card[0-9]*; do "
            + "[ -e \"$r/device\" ] || continue; case \"${r##*/}\" in *-*) continue;; esac; "
            + "echo \"${r##*/} $(basename \"$(readlink -f \"$r/device\")\")\"; done; "
            + "echo '" + MARK + "end'";
    }

    private static @NonNull Map<String, List<String>> parts(@NonNull String output) {
        Map<String, List<String>> parts = new LinkedHashMap<>();
        List<String> part = null;
        for (String line : output.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith(MARK) && !trimmed.contains(" ")) {
                part = parts.computeIfAbsent(trimmed.substring(MARK.length()), unused -> new ArrayList<>());
            } else if (part != null && !trimmed.isEmpty()) {
                part.add(trimmed);
            }
        }
        return parts;
    }

    /** One PCI function as the shell read it: its class, whether the firmware drew on it, its ids. */
    private record Function(@NonNull String address, @NonNull String pciClass, boolean bootVga,
                            @Nullable String vendorId, @Nullable String productId) {
    }

    /** @return the devices the daemon's resources and the shell read say together; derived, never typed */
    static @NonNull Reading derive(@NonNull Row server, @Nullable Map<String, Object> resources,
                                   @NonNull Map<String, List<String>> parts) {
        Boolean apart = null;
        for (String line : parts.getOrDefault("apart", List.of())) {
            apart = RawValues.intOr(line, 0) > 0;
        }
        Map<String, Function> functions = new TreeMap<>();
        for (String line : parts.getOrDefault("pci", List.of())) {
            String[] fields = line.split("\\s+");
            if (fields.length >= 3) {
                functions.put(fields[0], new Function(fields[0], fields[1], "1".equals(fields[2]),
                    fields.length > 3 ? hex(fields[3]) : null, fields.length > 4 ? hex(fields[4]) : null));
            }
        }
        String routeInterface = parts.getOrDefault("route", List.of()).stream().findFirst().orElse(null);
        Map<String, List<String>> drmFiles = new LinkedHashMap<>();
        for (String line : parts.getOrDefault("drm", List.of())) {
            String[] fields = line.split("\\s+");
            if (fields.length == 2) {
                drmFiles.computeIfAbsent(fields[1], unused -> new ArrayList<>()).add("/dev/dri/" + fields[0]);
            }
        }

        Map<String, Map<?, ?>> pciDevices = new TreeMap<>();
        for (Map<?, ?> device : maps(section(resources, "pci", "devices"))) {
            if (device.get("pci_address") instanceof String address) {
                pciDevices.put(address, device);
            }
        }
        Set<String> gpuAddresses = new LinkedHashSet<>();
        for (Map<?, ?> card : maps(section(resources, "gpu", "cards"))) {
            if (card.get("pci_address") instanceof String address) {
                gpuAddresses.add(address);
            }
        }
        if (resources == null) {
            // No daemon to list cards: the graphics cards the shell read names by their display class.
            functions.values().stream().filter(function -> function.pciClass().startsWith("0x03"))
                .forEach(function -> gpuAddresses.add(function.address()));
        }
        // Where the server's own disks are: the controllers its system drives are behind, and its drives' holdings.
        Map<String, Row> drives = new LinkedHashMap<>();
        for (Row drive : Models.get(HostDriveModel.class).findByServerId(server.get(HostModel.ID))) {
            drives.put(drive.get(HostDriveModel.IDENTITY), drive);
        }
        Set<String> systemControllers = new LinkedHashSet<>();
        List<Listed> listed = new ArrayList<>();
        for (Map<?, ?> disk : maps(section(resources, "storage", "disks"))) {
            String node = text(disk.get("id"));
            if (node == null || "cdrom".equals(disk.get("type"))) {
                continue;
            }
            String identity = HostDrives.identity(text(disk.get("serial")), text(disk.get("wwn")), node);
            Row drive = drives.get(identity);
            String stored = drive == null ? null : drive.get(HostDriveModel.HOLDS);
            List<HostDrives.Holding> holds = stored == null ? List.of() : HostDrives.holdsOf(stored);
            String controller = controllerOf(text(disk.get("device_path")));
            if (controller != null && holds.stream().anyMatch(held -> held.kind() == HostDrives.Holds.SYSTEM)) {
                systemControllers.add(controller);
            }
            String deviceId = text(disk.get("device_id"));
            listed.add(new Listed(identity, DeviceType.DRIVE, Objects.toString(text(disk.get("model")), node), node,
                null, List.of(), null, deviceId == null ? "/dev/" + node : "/dev/disk/by-id/" + deviceId, List.of(),
                holds.isEmpty() ? null : ServerHold.DRIVE));
        }
        String reachedBy = null;
        for (Map<?, ?> card : maps(section(resources, "network", "cards"))) {
            if (card.get("ports") instanceof List<?> ports) {
                for (Map<?, ?> port : maps(ports)) {
                    if (routeInterface != null && routeInterface.equals(port.get("id"))) {
                        reachedBy = text(card.get("pci_address"));
                    }
                }
            }
        }

        // Cards: one row per slot, its functions together; the parts every machine is built from (bridges) too, which
        // the page keeps behind its one quiet link.
        Map<String, List<String>> slots = new TreeMap<>();
        Set<String> addresses = new LinkedHashSet<>(pciDevices.keySet());
        if (resources == null) {
            addresses.addAll(gpuAddresses);
        }
        for (String address : addresses) {
            slots.computeIfAbsent(slotOf(address), unused -> new ArrayList<>()).add(address);
        }
        List<Listed> cards = new ArrayList<>();
        for (Map.Entry<String, List<String>> slot : slots.entrySet()) {
            List<String> members = slot.getValue();
            boolean graphics = members.stream().anyMatch(gpuAddresses::contains);
            if (resources == null && !graphics) {
                continue;
            }
            String first = graphics ? members.stream().filter(gpuAddresses::contains).findFirst().orElseThrow()
                : members.getFirst();
            List<String> ordered = new ArrayList<>(List.of(first));
            members.stream().filter(address -> !address.equals(first)).forEach(ordered::add);
            Map<?, ?> device = pciDevices.get(first);
            Function function = functions.get(first);
            Integer group = Boolean.TRUE.equals(apart) && device != null
                && device.get("iommu_group") instanceof Number number ? number.intValue() : null;
            ServerHold held = null;
            if (graphics && function != null && function.bootVga()) {
                held = ServerHold.SCREEN;
            } else if (ordered.contains(reachedBy)) {
                held = ServerHold.REACHED;
            } else if (ordered.stream().anyMatch(systemControllers::contains)) {
                held = ServerHold.SYSTEM_DISK;
            }
            List<String> files = new ArrayList<>();
            drmFiles.getOrDefault(first, List.of()).stream().sorted((left, right) ->
                Boolean.compare(!left.contains("renderD"), !right.contains("renderD"))).forEach(files::add);
            cards.add(new Listed("pci:" + first, graphics ? DeviceType.GPU : DeviceType.CARD,
                modelOf(device, function), shortAddress(first), graphics ? "graphics"
                    : cardDetail(function == null ? null : function.pciClass()), ordered, group, null, files, held));
        }
        // Everything in a group with a card the server keeps is kept too: a group leaves the server whole or not.
        Set<Integer> keptGroups = new LinkedHashSet<>();
        for (Listed card : cards) {
            if (card.held() != null && card.group() != null) {
                keptGroups.add(card.group());
            }
        }
        List<Listed> devices = new ArrayList<>();
        for (Listed card : cards) {
            boolean grouped = card.held() == null && card.group() != null && keptGroups.contains(card.group());
            devices.add(grouped ? new Listed(card.identity(), card.type(), card.model(), card.place(), card.detail(),
                card.addresses(), card.group(), card.path(), card.files(), ServerHold.GROUP) : card);
        }
        // USB devices, known by maker, product and serial: two answering alike are one row and go together.
        Set<String> seen = new LinkedHashSet<>();
        for (Map<?, ?> usb : maps(section(resources, "usb", "devices"))) {
            String vendor = text(usb.get("vendor_id"));
            String product = text(usb.get("product_id"));
            if (vendor == null || product == null) {
                continue;
            }
            String serial = text(usb.get("serial"));
            String identity = usbIdentity(vendor, product, serial);
            if (seen.add(identity)) {
                String place = "USB " + number(usb.get("bus_address")) + "-" + number(usb.get("device_address"));
                devices.add(new Listed(identity, DeviceType.USB, Objects.toString(text(usb.get("product")),
                    vendor + ":" + product), place, null, List.of(), null, null, List.of(), null));
            }
        }
        devices.addAll(listed);
        return new Reading(apart, devices, Map.of(), Now.instant(), List.of());
    }

    /** @return the identity a USB device is known by */
    public static @NonNull String usbIdentity(@NonNull String vendor, @NonNull String product,
                                              @Nullable String serial) {
        return "usb:" + vendor + ":" + product + (serial == null || serial.isBlank() ? "" : ":" + serial);
    }

    /**
     * Keeps a reading on the server's row, with when each device an app holds went missing from it (the first read
     * that did not list it) and its last listing, and saves the row.
     */
    static void record(@NonNull Row server, @NonNull Reading reading) {
        Reading before = storedOf(server);
        Instant now = reading.readAt() == null ? Now.instant() : reading.readAt();
        Map<String, Instant> gone = new LinkedHashMap<>();
        List<Map<String, Object>> lost = new ArrayList<>();
        for (Row row : givenRowsOn(List.of(server.get(HostModel.ID)))) {
            String identity = row.get(InstanceDeviceModel.HOST_DEVICE);
            DeviceType type = DeviceType.parse(row.get(InstanceDeviceModel.TYPE));
            if (identity == null || type == null || type == DeviceType.DEVICE_FILE || reading.find(identity) != null
                    || gone.containsKey(identity)) {
                continue;
            }
            Instant since = before == null ? null : before.gone().get(identity);
            gone.put(identity, since != null ? since : now);
            Listed last = before == null ? null : before.known(identity);
            if (last != null) {
                lost.add(last.toMap());
            }
        }
        List<Map<String, Object>> stored = new ArrayList<>();
        reading.devices().forEach(device -> stored.add(device.toMap()));
        Map<String, Object> kept = new LinkedHashMap<>();
        kept.put("apart", reading.apart());
        kept.put("devices", stored);
        Map<String, Object> missing = new LinkedHashMap<>();
        gone.forEach((identity, since) -> missing.put(identity, since.toString()));
        kept.put("gone", missing);
        kept.put("lost", lost);
        HostPreflight.recordKeyed(server, Map.of(KEY, kept), now);
        Models.get(HostModel.class).save(server);
    }

    /** @return the server's devices as its last read kept them, null when they were never read */
    public static @Nullable Reading storedOf(@NonNull Row server) {
        if (!(server.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities)
                || !(capabilities.get(KEY) instanceof Map<?, ?> kept)) {
            return null;
        }
        List<Listed> devices = listedOf(kept.get("devices"));
        Map<String, Instant> gone = new LinkedHashMap<>();
        if (kept.get("gone") instanceof Map<?, ?> missing) {
            missing.forEach((identity, since) -> {
                try {
                    gone.put(String.valueOf(identity), Instant.parse(String.valueOf(since)));
                } catch (RuntimeException unreadable) {
                    // A stamp this build cannot read says nothing of when it went.
                }
            });
        }
        return new Reading(kept.get("apart") instanceof Boolean apart ? apart : null, devices, gone,
            HostPreflight.factMeasuredAt(server, KEY), listedOf(kept.get("lost")));
    }

    private static @NonNull List<Listed> listedOf(@Nullable Object stored) {
        List<Listed> devices = new ArrayList<>();
        for (Map<?, ?> map : maps(stored)) {
            Listed device = Listed.fromMap(map);
            if (device != null) {
                devices.add(device);
            }
        }
        return devices;
    }

    // -- holders ------------------------------------------------------------------------------------------------------

    /** @return the device rows of the server's apps that name a device of the server, in one query */
    public static @NonNull List<Row> givenRowsOn(@NonNull Collection<Integer> serverIds) {
        if (serverIds.isEmpty()) {
            return List.of();
        }
        List<Integer> apps = new ArrayList<>();
        for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.HOST_ID.in(serverIds)).all()) {
            apps.add(app.get(InstanceModel.ID));
        }
        if (apps.isEmpty()) {
            return List.of();
        }
        return Models.get(InstanceDeviceModel.class).find().where(InstanceDeviceModel.INSTANCE_ID.in(apps))
            .where(InstanceDeviceModel.HOST_DEVICE.isNotNull()).orderBy(InstanceDeviceModel.ID, SortOrder.ASC).all();
    }

    /** One device of a server and every app that holds it. */
    public record Held(@NonNull Listed device, @NonNull List<Row> rows) {
    }

    /**
     * @return the server's devices, each with the rows that hold it, in one more query than the reading's; a device an
     *         app holds that the read no longer lists comes last, as an earlier read listed it
     */
    public static @NonNull List<Held> heldOn(@NonNull Row server, @NonNull Reading reading) {
        Map<String, List<Row>> byIdentity = new LinkedHashMap<>();
        for (Row row : givenRowsOn(List.of(server.get(HostModel.ID)))) {
            byIdentity.computeIfAbsent(row.get(InstanceDeviceModel.HOST_DEVICE), unused -> new ArrayList<>()).add(row);
        }
        List<Held> held = new ArrayList<>();
        for (Listed device : reading.devices()) {
            held.add(new Held(device, byIdentity.getOrDefault(device.identity(), List.of())));
        }
        for (Listed device : reading.lost()) {
            List<Row> rows = byIdentity.get(device.identity());
            if (rows != null && reading.find(device.identity()) == null) {
                held.add(new Held(device, rows));
            }
        }
        return held;
    }

    /** @return who holds the device, in words: the apps that hold it, the server and why, or that it is free */
    static @NonNull Microcopy holderWords(@NonNull String server, @NonNull Held held,
                                          @NonNull Map<Integer, String> appNames) {
        List<Microcopy> apps = new ArrayList<>();
        for (Row row : held.rows()) {
            apps.add(Microcopy.literal(appNames.getOrDefault(row.get(InstanceDeviceModel.INSTANCE_ID), "-")));
        }
        Listed device = held.device();
        if (!apps.isEmpty()) {
            return device.held() == ServerHold.SCREEN
                ? HohenheimMicrocopy.SERVER_OVERVIEW.of("device_held_together").withArg("apps", Microcopy.list(apps))
                    .withArg("server", server)
                : Microcopy.list(apps);
        }
        return device.held() != null ? device.held().words(server)
            : HohenheimMicrocopy.SERVER_OVERVIEW.of("device_free");
    }

    /**
     * @return why the device cannot be given whole to a virtual machine, null when it can: the server keeps it, or
     *         it is a card on a server that cannot keep one apart
     */
    public static @Nullable Microcopy notWhole(@NonNull String server, @NonNull Listed device,
                                               @Nullable Boolean apart) {
        if (device.held() != null) {
            return device.held().words(server);
        }
        if ((device.type() == DeviceType.GPU || device.type() == DeviceType.CARD) && !Boolean.TRUE.equals(apart)) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("device_not_apart").withArg("server", server);
        }
        return null;
    }

    /** @return the words of a kind of device of the server: a graphics card with its sound output, a network card */
    public static @NonNull Microcopy kindWords(@NonNull Listed device) {
        return switch (device.type()) {
            case GPU -> HohenheimMicrocopy.SERVER_OVERVIEW.of(device.addresses().size() > 1
                ? "device_kind_gpu_with_sound" : "device_kind_gpu");
            case CARD -> HohenheimMicrocopy.SERVER_OVERVIEW.of("device_kind_card_"
                + Objects.toString(device.detail(), "other"));
            case USB, DRIVE, DEVICE_FILE, DISK, NIC, CDROM -> device.type().words();
        };
    }

    // -- surfaces -----------------------------------------------------------------------------------------------------

    /**
     * @return the server's devices as its page draws them, null when they were never read: the holder's apps as links
     *         to them, a device an app holds that is gone with since when, the parts every machine is built from apart;
     *         three queries however many devices and apps
     */
    public static @Nullable DevicesView view(@NonNull Row server, @NonNull LocaleChain locales,
                                             @NonNull MessageResolver resolver) {
        Reading reading = storedOf(server);
        if (reading == null) {
            return null;
        }
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        List<Held> held = heldOn(server, reading);
        Map<Integer, String> appNames = appNames(held);
        List<DeviceView> views = new ArrayList<>();
        List<DeviceView> parts = new ArrayList<>();
        for (Held each : held) {
            Listed device = each.device();
            // A drive is said under Drives, above: what it holds is said there.
            if (device.type() == DeviceType.DRIVE) {
                continue;
            }
            List<DeviceApp> apps = new ArrayList<>();
            for (Row row : each.rows()) {
                Integer appId = row.get(InstanceDeviceModel.INSTANCE_ID);
                apps.add(new DeviceApp(appNames.getOrDefault(appId, "-"),
                    CmsRoutes.detail(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, appId).toUrl()));
            }
            Instant since = reading.gone().get(device.identity());
            Microcopy mark = null;
            Microcopy detail = null;
            if (since != null && !apps.isEmpty()) {
                String holder = apps.getFirst().name();
                mark = HohenheimMicrocopy.SERVER_OVERVIEW.of(device.type().optional() ? "device_mark_unplugged"
                    : "device_mark_gone");
                detail = HohenheimMicrocopy.SERVER_OVERVIEW.of(device.type().optional() ? "device_unplugged_detail"
                    : "device_gone_detail").withArg("since", since).withArg("app", holder).withArg("server", name);
            }
            String holderText = apps.isEmpty() ? holderWords(name, each, appNames).resolve(locales, resolver) : "";
            String together = !apps.isEmpty() && device.held() == ServerHold.SCREEN
                ? HohenheimMicrocopy.SERVER_OVERVIEW.of("device_together_tail").withArg("server", name)
                    .resolve(locales, resolver) : null;
            DeviceView view = new DeviceView(kindWords(device).resolve(locales, resolver), device.model(),
                device.place(), holderText, apps, together, device.held() != null && apps.isEmpty(),
                apps.isEmpty() && device.held() == null,
                mark == null ? null : mark.resolve(locales, resolver),
                detail == null ? null : detail.resolve(locales, resolver));
            (device.part() && apps.isEmpty() ? parts : views).add(view);
        }
        String apart = Boolean.FALSE.equals(reading.apart())
            ? HohenheimMicrocopy.SERVER_OVERVIEW.of("devices_cannot_apart").withArg("server", name)
                .resolve(locales, resolver) : null;
        return new DevicesView(HohenheimMicrocopy.SERVER_OVERVIEW.of("devices_lead").resolve(locales, resolver), apart,
            views, parts, parts.isEmpty() ? "" : HohenheimMicrocopy.SERVER_OVERVIEW.of("devices_parts_lead")
                .resolve(locales, resolver), parts.isEmpty() ? "" : HohenheimMicrocopy.SERVER_OVERVIEW
                .of("devices_parts_show").withArg("count", parts.size()).resolve(locales, resolver));
    }

    /**
     * @return the drives of the server given whole to an app, by identity, each with its app's name: what Drives'
     *         Holds says of them; three queries however many drives
     */
    public static @NonNull Map<String, String> givenDrives(@NonNull Row server) {
        List<Row> rows = new ArrayList<>();
        for (Row row : givenRowsOn(List.of(server.get(HostModel.ID)))) {
            if (DeviceType.parse(row.get(InstanceDeviceModel.TYPE)) == DeviceType.DRIVE) {
                rows.add(row);
            }
        }
        Set<Integer> ids = new LinkedHashSet<>();
        rows.forEach(row -> ids.add(row.get(InstanceDeviceModel.INSTANCE_ID)));
        Map<Integer, String> names = ids.isEmpty() ? Map.of()
            : RecordNames.byId(InstanceModel.class, InstanceModel.ID, InstanceModel.NAME, ids);
        Map<String, String> given = new LinkedHashMap<>();
        for (Row row : rows) {
            given.put(row.get(InstanceDeviceModel.HOST_DEVICE),
                names.getOrDefault(row.get(InstanceDeviceModel.INSTANCE_ID), "-"));
        }
        return given;
    }

    /**
     * The read lines of servers' devices: one per device (kind, model, place, holder, and why it cannot be given whole
     * where it cannot), and one when the server cannot keep a card apart; three queries however many devices.
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) {
                ids.add(id);
            }
        }
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return lines;
        }
        Map<Integer, List<Row>> rowsByServer = new LinkedHashMap<>();
        Map<Integer, Integer> serverOfApp = new LinkedHashMap<>();
        Map<Integer, String> appNames = new LinkedHashMap<>();
        for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.HOST_ID.in(ids)).all()) {
            serverOfApp.put(app.get(InstanceModel.ID), app.get(InstanceModel.HOST_ID));
            appNames.put(app.get(InstanceModel.ID), String.valueOf((Object) app.get(InstanceModel.NAME)));
        }
        if (!serverOfApp.isEmpty()) {
            for (Row row : Models.get(InstanceDeviceModel.class).find()
                    .where(InstanceDeviceModel.INSTANCE_ID.in(serverOfApp.keySet()))
                    .where(InstanceDeviceModel.HOST_DEVICE.isNotNull()).orderBy(InstanceDeviceModel.ID, SortOrder.ASC)
                    .all()) {
                rowsByServer.computeIfAbsent(serverOfApp.get(row.get(InstanceDeviceModel.INSTANCE_ID)),
                    unused -> new ArrayList<>()).add(row);
            }
        }
        for (Row server : Models.get(HostModel.class).find().where(HostModel.ID.in(ids)).all()) {
            Reading reading = storedOf(server);
            if (reading == null) {
                continue;
            }
            String name = String.valueOf((Object) server.get(HostModel.NAME));
            List<RecordReadLines.Line> said = new ArrayList<>();
            if (Boolean.FALSE.equals(reading.apart())) {
                said.add(new RecordReadLines.Line(APART_LINE, access.text(HohenheimMicrocopy.SERVER_OVERVIEW
                    .of("devices_cannot_apart").withArg("server", name))));
            }
            Map<String, List<Row>> byIdentity = new LinkedHashMap<>();
            for (Row row : rowsByServer.getOrDefault(server.get(HostModel.ID), List.of())) {
                byIdentity.computeIfAbsent(row.get(InstanceDeviceModel.HOST_DEVICE), unused -> new ArrayList<>())
                    .add(row);
            }
            for (Listed device : reading.devices()) {
                Held held = new Held(device, byIdentity.getOrDefault(device.identity(), List.of()));
                Microcopy whole = notWhole(name, device, reading.apart());
                Microcopy line = HohenheimMicrocopy.SERVER_OVERVIEW.of("device_read_line")
                    .withArg("kind", kindWords(device)).withArg("model", device.model())
                    .withArg("place", device.place()).withArg("holder", holderWords(name, held, appNames));
                said.add(new RecordReadLines.Line(READ_LINE + device.identity(), access.text(whole == null ? line
                    : HohenheimMicrocopy.SERVER_OVERVIEW.of("device_read_line_not_whole").withArg("line", line)
                        .withArg("why", whole))));
            }
            lines.put(String.valueOf((Object) server.get(HostModel.ID)), said);
        }
        return lines;
    }

    /**
     * The read lines of apps' devices of their servers: one per given row, by its code, saying its kind, model, server
     * and state; two queries however many apps and devices.
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> appLines(@NonNull List<Row> apps,
                                                                           @NonNull AccessContext access) {
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        Map<Integer, Integer> serverOf = new LinkedHashMap<>();
        for (Row app : apps) {
            serverOf.put(app.get(InstanceModel.ID), app.get(InstanceModel.HOST_ID));
        }
        if (serverOf.isEmpty()) {
            return lines;
        }
        List<Row> rows = Models.get(InstanceDeviceModel.class).find()
            .where(InstanceDeviceModel.INSTANCE_ID.in(serverOf.keySet()))
            .where(InstanceDeviceModel.HOST_DEVICE.isNotNull()).all();
        if (rows.isEmpty()) {
            return lines;
        }
        Set<Integer> serverIds = new LinkedHashSet<>(serverOf.values());
        serverIds.remove(null);
        Map<Integer, Row> servers = new LinkedHashMap<>();
        if (!serverIds.isEmpty()) {
            for (Row server : Models.get(HostModel.class).find().where(HostModel.ID.in(serverIds)).all()) {
                servers.put(server.get(HostModel.ID), server);
            }
        }
        Map<Integer, Reading> readings = new LinkedHashMap<>();
        for (Row row : rows) {
            Integer appId = row.get(InstanceDeviceModel.INSTANCE_ID);
            Row server = servers.get(serverOf.get(appId));
            Reading reading = server == null ? null
                : readings.computeIfAbsent(server.get(HostModel.ID), unused -> storedOf(server));
            String code = RecordCodes.codeUnjudged(InstanceDeviceModel.MODEL_ID,
                String.valueOf((Object) row.get(InstanceDeviceModel.ID)));
            lines.computeIfAbsent(String.valueOf(appId), unused -> new ArrayList<>()).add(new RecordReadLines.Line(
                READ_LINE + Objects.toString(code, String.valueOf((Object) row.get(InstanceDeviceModel.ID))),
                access.text(rowWords(row, server, reading))));
        }
        return lines;
    }

    /** @return the names of the apps that hold any of these devices, by id, in one query */
    private static @NonNull Map<Integer, String> appNames(@NonNull List<Held> held) {
        Set<Integer> ids = new LinkedHashSet<>();
        held.forEach(each -> each.rows().forEach(row -> ids.add(row.get(InstanceDeviceModel.INSTANCE_ID))));
        return RecordNames.byId(InstanceModel.class, InstanceModel.ID, InstanceModel.NAME, ids);
    }

    /**
     * @return one given device row in words, as an app's read and its Devices tab say it: its kind and model, of
     *         which server, and its state (given, not plugged in since, gone since)
     */
    public static @NonNull Microcopy rowWords(@NonNull Row row, @Nullable Row server, @Nullable Reading reading) {
        DeviceType type = DeviceType.require(row.get(InstanceDeviceModel.TYPE));
        String identity = Objects.toString(row.get(InstanceDeviceModel.HOST_DEVICE), "");
        String serverName = server == null ? "-" : String.valueOf((Object) server.get(HostModel.NAME));
        Listed listed = reading == null ? null : reading.known(identity);
        Instant gone = reading == null ? null : reading.gone().get(identity);
        Microcopy state = gone == null ? HohenheimMicrocopy.INSTANCE_DEVICE.of("given_state_given")
            : type.optional() ? HohenheimMicrocopy.INSTANCE_DEVICE.of("given_state_unplugged").withArg("since", gone)
            : HohenheimMicrocopy.INSTANCE_DEVICE.of("given_state_gone").withArg("since", gone)
                .withArg("server", serverName);
        return HohenheimMicrocopy.INSTANCE_DEVICE.of("given_row_words")
            .withArg("kind", listed == null ? type.words() : kindWords(listed))
            .withArg("model", listed == null ? identity : listed.model()).withArg("server", serverName)
            .withArg("state", state);
    }

    // -- helpers ------------------------------------------------------------------------------------------------------

    private static @Nullable Object section(@Nullable Map<String, Object> resources, @NonNull String part,
                                            @NonNull String list) {
        return resources != null && resources.get(part) instanceof Map<?, ?> map ? map.get(list) : null;
    }

    private static @NonNull List<Map<?, ?>> maps(@Nullable Object value) {
        List<Map<?, ?>> maps = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object entry : list) {
                if (entry instanceof Map<?, ?> map) {
                    maps.add(map);
                }
            }
        }
        return maps;
    }

    private static @NonNull List<String> strings(@Nullable Object value) {
        List<String> strings = new ArrayList<>();
        if (value instanceof List<?> list) {
            list.forEach(entry -> strings.add(String.valueOf(entry)));
        }
        return strings;
    }

    private static @Nullable String text(@Nullable Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    /** @return a JSON number as a whole number's text, whichever way the parser read it */
    private static @NonNull String number(@Nullable Object value) {
        return value instanceof Number number ? String.valueOf(number.longValue()) : Objects.toString(value, "-");
    }

    /** @return {@code 0000:01:00} of {@code 0000:01:00.1}: the slot a card's functions share */
    private static @NonNull String slotOf(@NonNull String address) {
        int dot = address.lastIndexOf('.');
        return dot < 0 ? address : address.substring(0, dot);
    }

    /** @return {@code 01:00} of {@code 0000:01:00.0}, as the page names a card's place */
    private static @NonNull String shortAddress(@NonNull String address) {
        String slot = slotOf(address);
        return slot.startsWith("0000:") ? slot.substring("0000:".length()) : slot;
    }

    /** @return the controller address a {@code /dev/disk/by-path} name begins with, null for none */
    private static @Nullable String controllerOf(@Nullable String devicePath) {
        if (devicePath == null || !devicePath.startsWith("pci-")) {
            return null;
        }
        int end = devicePath.indexOf('-', "pci-".length());
        return end < 0 ? null : devicePath.substring("pci-".length(), end);
    }

    private static @Nullable String hex(@NonNull String value) {
        return value.startsWith("0x") ? value.substring(2) : value;
    }

    private static @NonNull String modelOf(@Nullable Map<?, ?> device, @Nullable Function function) {
        String product = device == null ? null : text(device.get("product"));
        if (product != null) {
            return product;
        }
        String vendor = device != null && text(device.get("vendor_id")) != null ? text(device.get("vendor_id"))
            : function == null ? null : function.vendorId();
        String id = device != null && text(device.get("product_id")) != null ? text(device.get("product_id"))
            : function == null ? null : function.productId();
        return vendor == null ? "-" : vendor + ":" + id;
    }

    /** @return what kind of card a PCI class says it is, as its words' key ends: network, controller, sound, usb */
    private static @NonNull String cardDetail(@Nullable String pciClass) {
        if (pciClass == null) {
            return "other";
        }
        if (pciClass.startsWith("0x02")) {
            return "network";
        }
        if (pciClass.startsWith("0x01")) {
            return "controller";
        }
        if (pciClass.startsWith("0x04")) {
            return "sound";
        }
        if (pciClass.startsWith(BRIDGE_CLASS)) {
            return "bridge";
        }
        return pciClass.startsWith("0x0c03") ? "usb" : "other";
    }
}
