package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.host.DeviceApp;
import be.elevenways.hohenheim.host.DeviceView;
import be.elevenways.hohenheim.host.DevicesView;
import be.elevenways.hohenheim.instance.DeviceHolder;
import be.elevenways.hohenheim.instance.DeviceType;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.RecordNames;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusClients;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.util.EnvVars;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolver;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.text.Texts;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
 * lists its graphics cards alone, from the same shell read: all a Docker app can hold of a server's devices besides a
 * device file, which is given by its path. A card's name comes from the daemon, else from the machine's own id
 * database through {@code lspci} (ServerPrograms.LSPCI, installed by Install what is missing like any program); a card
 * neither names is listed by its numbers with words saying no name is known ({@link Listed#modelWords}).
 *
 * AIDEV-NOTE: the same shell read says what the server's own start does for its cards ({@link Prepared}: each
 * function's driver, the cards set aside, the kernel setting written and running, the firmware's offer, GRUB), all
 * world-readable as the service user (measured on Starfleet, Debian 11, and a Debian 13 machine, 2026-12-05; Debian
 * 13's /boot/grub/grub.cfg is root's alone, so GRUB is read from /boot/grub and BOOT_IMAGE): no helper arm reads for
 * it. What waits for a restart is derived from it ({@link Reading#waits}), never stored as a flag.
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

    /** The read line saying the server must restart before an app gets its card. */
    public static final String RESTART_LINE = "restart";

    /** The PCI class of a bridge: a part every machine is built from, listed behind the page's one quiet link. */
    private static final String BRIDGE_CLASS = "0x06";

    private static final String MARK = "@@";

    /** One quoted field of an {@code lspci -mm} line. */
    private static final Pattern QUOTED = Pattern.compile("\"([^\"]*)\"");

    /** The name {@code lspci} gives a device its id database does not know: its own number. */
    private static final Pattern UNKNOWN_NAME = Pattern.compile("Device [0-9a-fA-F]{4}");

    /** A PCI address on bus 0 of its domain: {@code 0000:00:02.0}. */
    private static final Pattern ON_BUS_ZERO = Pattern.compile("[0-9a-fA-F]{4}:00:");

    /** The most a card's short name holds ({@link #shortName}): "Radeon RX 6700/6700 XT" and no third model. */
    private static final int SHORT_NAME = 24;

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
            return StoredEnum.fromStored(values(), ServerHold::token, Texts.stringOrNull(token),
                "device hold", "a server's devices");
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
     * @param ids       a card's {@code <vendor>:<device>} per address, in the order of {@code addresses}; what the
     *                  server's start checks before it leaves a card alone
     * @param named     whether {@code model} is a name the hardware or the machine's id database gives; false where it
     *                  is the device's numbers alone
     */
    public record Listed(@NonNull String identity, @NonNull DeviceType type, @NonNull String model,
                         @NonNull String place, @Nullable String detail, @NonNull List<String> addresses,
                         @Nullable Integer group, @Nullable String path, @NonNull List<String> files,
                         @Nullable ServerHold held, @NonNull List<String> ids, boolean named) {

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
            map.put("ids", this.ids);
            map.put("named", this.named);
            return map;
        }

        static @Nullable Listed fromMap(@NonNull Map<?, ?> map) {
            DeviceType type = DeviceType.parse(map.get("type"));
            if (type == null || !(map.get("identity") instanceof String identity)) {
                return null;
            }
            // A read kept before names were judged said a name wherever it had one: it reads as named.
            return new Listed(identity, type, Objects.toString(map.get("model"), ""),
                Objects.toString(map.get("place"), ""), text(map.get("detail")), strings(map.get("addresses")),
                map.get("group") instanceof Number group ? group.intValue() : null, text(map.get("path")),
                strings(map.get("files")), ServerHold.ofToken(map.get("held")), strings(map.get("ids")),
                !Boolean.FALSE.equals(map.get("named")));
        }

        /** @return its model as a page, a dialog and a read say it: its name, else its numbers, no name known */
        public @NonNull Microcopy modelWords() {
            return this.named ? Microcopy.literal(this.model)
                : HohenheimMicrocopy.SERVER_OVERVIEW.of("device_model_unnamed").withArg("ids", this.model);
        }

        /**
         * Its name as a sentence or a table's cell says it: the processor's own graphics as such
         * ({@link #processorGraphics}), else the marketing name its id database gives in brackets cut at a whole model
         * ("Navi 22 [Radeon RX 6700/6700 XT/6750 XT / 6800M/6850M XT]" says "Radeon RX 6700/6700 XT"), else its
         * model; the device's own detail says {@link #modelWords} whole.
         */
        public @NonNull Microcopy shortWords() {
            if (this.processorGraphics()) {
                return HohenheimMicrocopy.SERVER_OVERVIEW.of("device_processor_graphics");
            }
            return this.named ? Microcopy.literal(shortName(this.model)) : this.modelWords();
        }

        /**
         * Whether it is known to be the processor's own graphics: an Intel graphics function on the processor's own
         * PCI bus, bus 0, where Intel puts its processor graphics (device 2) and where no slot is; or an AMD graphics
         * function whose slot holds a function of AMD's processor maker id beside it (Raphael's Secure Processor
         * 1022:1649 and its USB controllers), which no card in a slot carries.
         *
         * AIDEV-NOTE: false is "not known", never "a card in a slot". AMD's processor graphics sits behind the
         * processor's internal bridge on a bus of its own, as a card does; what tells it apart is the slot it shares
         * with the processor's own functions. Linux names the two maker ids apart (pci_ids.h: PCI_VENDOR_ID_ATI 0x1002,
         * the graphics; PCI_VENDOR_ID_AMD 0x1022, the processors) and its ccp driver takes 1022:1649, the Secure
         * Processor, as AMD's (sp-pci.c, read 2026-12-17). A read that kept only the graphics function keeps the name.
         */
        public boolean processorGraphics() {
            if (this.type != DeviceType.GPU || this.addresses.isEmpty()) {
                return false;
            }
            String vendor = this.vendor();
            if (CardCompute.INTEL.equals(vendor)) {
                return ON_BUS_ZERO.matcher(this.addresses.getFirst()).lookingAt();
            }
            return CardCompute.AMD.equals(vendor) && this.ids.stream().anyMatch(id ->
                id.toLowerCase(Locale.ROOT).startsWith(CardCompute.AMD_PROCESSOR + ":"));
        }

        /** @return a device file an app holds, as the server's page and read list it: known by its path */
        static @NonNull Listed file(@NonNull String path) {
            return new Listed(path, DeviceType.DEVICE_FILE, path, "", null, List.of(), null, path, List.of(), null,
                List.of(), true);
        }

        /** @return the card's {@code <vendor>:<device>} at one of its addresses, null where the read did not say */
        public @Nullable String idsAt(@NonNull String address) {
            int at = this.addresses.indexOf(address);
            return at < 0 || at >= this.ids.size() || "-".equals(this.ids.get(at)) ? null : this.ids.get(at);
        }

        /** @return whether it is a part every machine is built from (a bridge), which the page keeps behind a link */
        public boolean part() {
            return this.type == DeviceType.CARD && "bridge".equals(this.detail);
        }

        /** @return the maker's PCI id of a card's first function (four hex digits), null where the read did not say */
        public @Nullable String vendor() {
            String ids = this.addresses.isEmpty() ? null : this.idsAt(this.addresses.getFirst());
            return ids == null || !ids.contains(":") ? null
                : ids.substring(0, ids.indexOf(':')).toLowerCase(Locale.ROOT);
        }
    }

    /**
     * What a server's own start does for its cards, as its last read found it: the facts that say whether it can be
     * made to keep a card apart, and what waits for its next start.
     *
     * @param intel   whether its processor is an Intel one, whose kernel keeps cards apart only with
     *                {@link PrivilegedHelper#DEVICES_START_PARAMETER} on a Debian 11 kernel (Debian 13's does by
     *                itself)
     * @param offered whether its firmware offers to keep cards apart: it has the ACPI table that says so (DMAR, IVRS)
     * @param grub    whether it started through GRUB, the one boot loader whose setting Hohenheim writes
     * @param written whether the kernel setting is written for its next start
     *                ({@link PrivilegedHelper#DEVICES_START_FILE})
     * @param running whether its running kernel carries that setting
     * @param aside   the cards it leaves alone from its first moment ({@link PrivilegedHelper#DEVICES_ASIDE_FILE}): the
     *                ids written for each address
     * @param drivers the driver of each PCI function now, by address; a function no driver holds is absent
     */
    public record Prepared(boolean intel, boolean offered, boolean grub, boolean written, boolean running,
                           @NonNull Map<String, String> aside, @NonNull Map<String, String> drivers) {

        /** What a read that predates these facts says: nothing prepared. */
        static final Prepared NONE = new Prepared(false, false, false, false, false, Map.of(), Map.of());

        public Prepared {
            // In address order, never Map.copyOf's: the helper is called per card in this order, a card's first
            // function before its others, the same on every run.
            aside = Collections.unmodifiableMap(new TreeMap<>(aside));
            drivers = Collections.unmodifiableMap(new TreeMap<>(drivers));
        }

        /** @return whether the kernel setting is written and the running kernel does not carry it yet */
        public boolean settingWaits() {
            return this.written && !this.running;
        }

        @NonNull Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("intel", this.intel);
            map.put("offered", this.offered);
            map.put("grub", this.grub);
            map.put("written", this.written);
            map.put("running", this.running);
            map.put("aside", new TreeMap<>(this.aside));
            map.put("drivers", new TreeMap<>(this.drivers));
            return map;
        }

        static @NonNull Prepared fromMap(@Nullable Object stored) {
            if (!(stored instanceof Map<?, ?> map)) {
                return NONE;
            }
            return new Prepared(Boolean.TRUE.equals(map.get("intel")), Boolean.TRUE.equals(map.get("offered")),
                Boolean.TRUE.equals(map.get("grub")), Boolean.TRUE.equals(map.get("written")),
                Boolean.TRUE.equals(map.get("running")), texts(map.get("aside")), texts(map.get("drivers")));
        }
    }

    /**
     * One device node of a server as its last read found it: the group that owns it, by number and by name, both the
     * server's own. A container is given that NUMBER as an extra group, so a program running as its own user opens it.
     *
     * @param group     the owning group's number on the server
     * @param groupName its name there, as {@code stat} names it; the number where the server knows no name
     */
    public record Node(int group, @NonNull String groupName) {
    }

    /**
     * A server's devices as its last read found them.
     *
     * @param apart    whether the server can keep a card apart from the rest of itself (it has IOMMU groups); null
     *                 when the read could not tell
     * @param devices  every device it lists, the parts every machine is built from among them
     * @param gone     when each device an app holds was first missing from the read, by identity
     * @param readAt   when it was read
     * @param lost     each device an app holds that the read no longer lists, as an earlier read listed it
     * @param prepared what its own start does for its cards
     * @param nodes    its graphics cards' device files and /dev/kfd, by path, each with its group; empty for a read
     *                 kept before nodes were read, which says no group
     */
    public record Reading(@Nullable Boolean apart, @NonNull List<Listed> devices, @NonNull Map<String, Instant> gone,
                          @Nullable Instant readAt, @NonNull List<Listed> lost, @NonNull Prepared prepared,
                          @NonNull Map<String, Node> nodes) {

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

        /**
         * @return whether a card can be given whole on this server: it keeps cards apart now, or it will once the
         *         kernel setting is written and it restarted (an Intel machine whose firmware offers it, started
         *         through GRUB)
         */
        public boolean wholeCards() {
            return Boolean.TRUE.equals(this.apart) || this.settable();
        }

        /** @return whether the kernel setting that keeps cards apart is what this server lacks, and can be had */
        public boolean settable() {
            return Boolean.FALSE.equals(this.apart) && this.prepared.intel() && this.prepared.offered()
                && this.prepared.grub();
        }

        /**
         * AIDEV-NOTE: THE fact "waits for a restart" of a card given whole, derived from the read, never a flag: a card
         * the server leaves alone from its next start waits while the kernel setting it needs is written and not
         * running, or while it is the card the server draws its own screen on and a driver of the server still holds it
         * (Incus takes any other card from the server's driver at the machine's start, but not the one its console
         * draws on). A card set aside that no driver of the server holds is ready.
         *
         * @return whether the card, set aside for the server's next start, waits for that start
         */
        public boolean waits(@NonNull Listed card) {
            if (card.addresses().isEmpty() || !this.prepared.aside().containsKey(card.addresses().getFirst())) {
                return false;
            }
            if (this.prepared.settingWaits()) {
                return true;
            }
            String driver = this.prepared.drivers().get(card.addresses().getFirst());
            return card.held() == ServerHold.SCREEN && driver != null && !VFIO.equals(driver);
        }

        /**
         * @return whether a card given whole now would wait for the server's restart before its app gets it: the kernel
         *         setting that keeps cards apart is not running yet, or it is the card the server draws its own screen
         *         on and a driver of the server holds it ({@link #waits} once it is set aside)
         */
        public boolean wouldWait(@NonNull Listed card) {
            if (card.addresses().isEmpty() || card.type() != DeviceType.GPU && card.type() != DeviceType.CARD) {
                return false;
            }
            if (this.settable() && !this.prepared.running()) {
                return true;
            }
            String driver = this.prepared.drivers().get(card.addresses().getFirst());
            return card.held() == ServerHold.SCREEN && driver != null && !VFIO.equals(driver);
        }

        /**
         * @return whether the card is on vfio-pci though no list keeps it there: taken back, the server's own driver
         *         takes it again at its next start
         */
        public boolean returnsAtRestart(@NonNull Listed card) {
            return !card.addresses().isEmpty() && !this.prepared.aside().containsKey(card.addresses().getFirst())
                && VFIO.equals(this.prepared.drivers().get(card.addresses().getFirst()));
        }

        /** @return whether the card is set aside for an app: given whole, now or from the server's next start */
        public boolean whole(@NonNull Listed card) {
            return !card.addresses().isEmpty() && this.prepared.aside().containsKey(card.addresses().getFirst());
        }

        /**
         * @return whether the card the server draws its own screen on is an app's now, given whole and waiting for no
         *         restart: the server's screen is that app's monitor, and dark between its runs (lending it back to the
         *         server between runs is not built)
         */
        public boolean screenTaken(@NonNull Listed card) {
            return card.held() == ServerHold.SCREEN && this.whole(card) && !this.waits(card);
        }

        /**
         * @return the other devices of the card's IOMMU group, which leave the server with it when it is given whole;
         *         never a bridge, which VFIO needs no driver taken from and the server's own driver keeps [S11]
         */
        public @NonNull List<Listed> mates(@NonNull Listed card) {
            List<Listed> mates = new ArrayList<>();
            for (Listed mate : this.devices) {
                if (card.group() != null && card.group().equals(mate.group())
                        && !mate.identity().equals(card.identity()) && !mate.part()) {
                    mates.add(mate);
                }
            }
            return mates;
        }
    }

    /** The driver a card set aside is held by. */
    static final String VFIO = "vfio-pci";

    // -- reading ------------------------------------------------------------------------------------------------------

    /** Reads the server's devices now, through its Incus daemon where it has one ({@link #observe(Row, IncusClient)}).*/
    public static void observe(@NonNull Row server) {
        observe(server, HostModel.isIncus(server) ? IncusClients.forHost(server) : null);
    }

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

    /**
     * @return the shell read of what the daemon's resources do not say; every file it reads is world-readable (the
     *         aside list and the kernel setting are written 0644 by the helper), so no helper arm reads for it
     *
     * AIDEV-NOTE: lspci reads a device's own registers, for which the kernel powers on one that lies in D3cold, as a
     * graphics card that sleeps may (HostReadings.ASLEEP). Where a device does, each is asked by itself and that one
     * not at all: its name is what udev found in the same id database at the server's start. Ids and class are the
     * kernel's own memory.
     */
    static @NonNull String script() {
        return "echo '" + MARK + "apart'; ls /sys/kernel/iommu_groups 2>/dev/null | wc -l; "
            + "echo '" + MARK + "pci'; for d in /sys/bus/pci/devices/*; do [ -e \"$d\" ] || continue; "
            + "echo \"${d##*/} $(cat \"$d/class\" 2>/dev/null) $(cat \"$d/boot_vga\" 2>/dev/null || echo -)"
            + " $(cat \"$d/vendor\" 2>/dev/null) $(cat \"$d/device\" 2>/dev/null)"
            + " $(if [ -e \"$d/driver\" ]; then basename \"$(readlink \"$d/driver\")\"; else echo -; fi)\"; done; "
            + "echo '" + MARK + "route'; awk '$2==\"00000000\" {print $1; exit}' /proc/net/route 2>/dev/null; "
            + "echo '" + MARK + "drm'; for r in /sys/class/drm/renderD* /sys/class/drm/card[0-9]*; do "
            + "[ -e \"$r/device\" ] || continue; case \"${r##*/}\" in *-*) continue;; esac; "
            + "echo \"${r##*/} $(basename \"$(readlink -f \"$r/device\")\")\"; done; "
            + "echo '" + MARK + "cmdline'; cat /proc/cmdline 2>/dev/null; "
            + "echo '" + MARK + "firmware'; for t in DMAR IVRS; do [ -e \"/sys/firmware/acpi/tables/$t\" ] && echo $t;"
            + " done; "
            + "echo '" + MARK + "cpu'; awk '$1==\"vendor_id\" {print $3; exit}' /proc/cpuinfo 2>/dev/null; "
            + "echo '" + MARK + "grub'; [ -d /boot/grub ] && echo grub; "
            + "echo '" + MARK + "aside'; cat " + PrivilegedHelper.DEVICES_ASIDE_FILE + " 2>/dev/null; "
            + "echo '" + MARK + "start'; grep -o '" + PrivilegedHelper.DEVICES_START_PARAMETER + "' "
            + PrivilegedHelper.DEVICES_START_FILE + " 2>/dev/null | head -n 1; "
            + "echo '" + MARK + "names'; " + HostReadings.ASLEEP
            + "cold() { asleep \"$1\" && case \"$(cat \"$1/power_state\" 2>/dev/null)\" in D3cold|'') ;; *) return 1 "
            + ";; esac; }; c=; for d in /sys/bus/pci/devices/*; do cold \"$d\" && c=1; done; "
            + "if [ -z \"$c\" ]; then lspci -D -mm 2>/dev/null; else for d in /sys/bus/pci/devices/*; do "
            + "if cold \"$d\"; then udevadm info -q property -p \"$d\" 2>/dev/null | sed -n "
            + "\"s/^ID_MODEL_FROM_DATABASE=\\(.*\\)/${d##*/} \\\"\\\" \\\"\\\" \\\"\\1\\\"/p\"; "
            + "else lspci -D -mm -s \"${d##*/}\" 2>/dev/null; fi; done; fi; "
            + "echo '" + MARK + "nodes'; for f in /dev/dri/* " + KFD + "; do [ -c \"$f\" ] || continue; "
            + "echo \"$f $(stat -c '%g %G' \"$f\" 2>/dev/null)\"; done; "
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

    /** One PCI function as the shell read it: its class, whether the firmware drew on it, its ids, its driver now. */
    private record Function(@NonNull String address, @NonNull String pciClass, boolean bootVga,
                            @Nullable String vendorId, @Nullable String productId, @Nullable String driver) {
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
                    fields.length > 3 ? hex(fields[3]) : null, fields.length > 4 ? hex(fields[4]) : null,
                    fields.length > 5 && !"-".equals(fields[5]) ? fields[5] : null));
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
        Map<String, String> names = namesOf(parts.getOrDefault("names", List.of()));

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
            String model = text(disk.get("model"));
            listed.add(new Listed(identity, DeviceType.DRIVE, Objects.toString(model, node), node,
                null, List.of(), null, deviceId == null ? "/dev/" + node : "/dev/disk/by-id/" + deviceId, List.of(),
                holds.isEmpty() ? null : ServerHold.DRIVE, List.of(), model != null));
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
            // AIDEV-NOTE: without a daemon a graphics card's slot holds every function the shell read beside it: the
            // processor's own graphics is told by the processor's functions in its slot (Listed.processorGraphics),
            // which a slot of the graphics function alone never holds (Gobelijn's Raphael, 2026-12-18).
            Set<String> graphicsSlots = new LinkedHashSet<>();
            gpuAddresses.forEach(address -> graphicsSlots.add(slotOf(address)));
            addresses.addAll(gpuAddresses);
            functions.keySet().stream().filter(address -> graphicsSlots.contains(slotOf(address)))
                .forEach(addresses::add);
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
            List<String> ids = new ArrayList<>();
            for (String address : ordered) {
                Function each = functions.get(address);
                ids.add(each == null || each.vendorId() == null || each.productId() == null ? "-"
                    : each.vendorId() + ":" + each.productId());
            }
            String name = nameOf(device, names.get(first));
            String model = name != null ? name : numbersOf(device, function);
            cards.add(new Listed("pci:" + first, graphics ? DeviceType.GPU : DeviceType.CARD,
                model, shortAddress(first), graphics ? "graphics"
                    : cardDetail(function == null ? null : function.pciClass()), ordered, group, null, files, held,
                List.copyOf(ids), name != null || "-".equals(model)));
        }
        // Everything in a group with a card the server keeps is kept too: a group leaves the server whole or not. The
        // card it draws its own screen on is one it can give up, so its group goes with it when it is given.
        Set<Integer> keptGroups = new LinkedHashSet<>();
        for (Listed card : cards) {
            if (card.held() != null && card.held() != ServerHold.SCREEN && card.group() != null) {
                keptGroups.add(card.group());
            }
        }
        List<Listed> devices = new ArrayList<>();
        for (Listed card : cards) {
            boolean grouped = (card.held() == null || card.held() == ServerHold.SCREEN) && card.group() != null
                && keptGroups.contains(card.group());
            devices.add(grouped ? new Listed(card.identity(), card.type(), card.model(), card.place(), card.detail(),
                card.addresses(), card.group(), card.path(), card.files(), ServerHold.GROUP, card.ids(), card.named())
                : card);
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
                String named = text(usb.get("product"));
                devices.add(new Listed(identity, DeviceType.USB, Objects.toString(named, vendor + ":" + product),
                    place, null, List.of(), null, null, List.of(), null, List.of(), named != null));
            }
        }
        devices.addAll(listed);
        return new Reading(apart, devices, Map.of(), Now.instant(), List.of(), prepared(parts, functions),
            nodesOf(parts.getOrDefault("nodes", List.of())));
    }

    /** The door AMD's compute programs (ROCm) go through, made by the amdgpu driver. */
    public static final String KFD = "/dev/kfd";

    /** @return the nodes part of the shell read: each path with its group's number and name */
    private static @NonNull Map<String, Node> nodesOf(@NonNull List<String> lines) {
        Map<String, Node> nodes = new TreeMap<>();
        for (String line : lines) {
            String[] fields = line.split("\\s+");
            Integer group = fields.length >= 2 ? RawValues.parsedInt(fields[1]) : null;
            if (group != null && fields[0].startsWith("/dev/")) {
                nodes.put(fields[0], new Node(group, fields.length >= 3 ? fields[2] : fields[1]));
            }
        }
        return nodes;
    }

    /** @return what the server's own start does for its cards, from the shell read's parts */
    private static @NonNull Prepared prepared(@NonNull Map<String, List<String>> parts,
                                              @NonNull Map<String, Function> functions) {
        String cmdline = String.join(" ", parts.getOrDefault("cmdline", List.of()));
        List<String> words = List.of(cmdline.split("\\s+"));
        List<String> firmware = parts.getOrDefault("firmware", List.of());
        Map<String, String> aside = new LinkedHashMap<>();
        for (String line : parts.getOrDefault("aside", List.of())) {
            String[] fields = line.split("\\s+");
            if (fields.length == 2) {
                aside.put(fields[0], fields[1]);
            }
        }
        Map<String, String> drivers = new LinkedHashMap<>();
        functions.values().forEach(function -> {
            if (function.driver() != null) {
                drivers.put(function.address(), function.driver());
            }
        });
        return new Prepared(parts.getOrDefault("cpu", List.of()).contains("GenuineIntel"),
            firmware.contains("DMAR") || firmware.contains("IVRS"),
            parts.getOrDefault("grub", List.of()).contains("grub") && cmdline.contains("BOOT_IMAGE="),
            parts.getOrDefault("start", List.of()).contains(PrivilegedHelper.DEVICES_START_PARAMETER),
            words.contains(PrivilegedHelper.DEVICES_START_PARAMETER), aside, drivers);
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
        kept.put("prepared", reading.prepared().toMap());
        Map<String, Object> nodes = new LinkedHashMap<>();
        reading.nodes().forEach((path, node) -> nodes.put(path, Map.of("group", node.group(), "name",
            node.groupName())));
        kept.put("nodes", nodes);
        HostPreflight.recordKeyed(server, Map.of(KEY, kept), now);
        ServerRecords.change(server.get(HostModel.ID),
            row -> HostPreflight.recordKeyed(row, Map.of(KEY, kept), now));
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
        Map<String, Node> nodes = new TreeMap<>();
        if (kept.get("nodes") instanceof Map<?, ?> stored) {
            stored.forEach((path, node) -> {
                if (node instanceof Map<?, ?> each && each.get("group") instanceof Number group) {
                    nodes.put(String.valueOf(path), new Node(group.intValue(),
                        Objects.toString(each.get("name"), String.valueOf(group))));
                }
            });
        }
        return new Reading(kept.get("apart") instanceof Boolean apart ? apart : null, devices, gone,
            HostPreflight.factMeasuredAt(server, KEY), listedOf(kept.get("lost")),
            Prepared.fromMap(kept.get("prepared")), nodes);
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
     *         app holds that the read no longer lists comes last, as an earlier read listed it, then the device files
     *         apps hold, by path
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
        held.addAll(filesHeld(byIdentity));
        return held;
    }

    /** @return each device file the rows name, with every row that holds it: no read lists them, the rows do */
    private static @NonNull List<Held> filesHeld(@NonNull Map<String, List<Row>> byIdentity) {
        List<Held> files = new ArrayList<>();
        byIdentity.forEach((path, rows) -> {
            if (path != null && !rows.isEmpty()
                    && DeviceType.parse(rows.getFirst().get(InstanceDeviceModel.TYPE)) == DeviceType.DEVICE_FILE) {
                files.add(new Held(Listed.file(path), rows));
            }
        });
        return files;
    }

    /**
     * @param elsewhere the device rows of the apps of the machine's other records ({@link #givenRowsOn})
     * @return the held devices with the rows of the machine's other records that hold its screen's card added to that
     *         card: one card the records of one machine each read, the machine's own screen
     */
    private static @NonNull List<Held> withMachineScreenRows(@NonNull List<Held> held, @NonNull List<Row> elsewhere) {
        if (elsewhere.isEmpty()) {
            return held;
        }
        List<Held> joined = new ArrayList<>();
        for (Held each : held) {
            List<Row> rows = new ArrayList<>(each.rows());
            if (each.device().held() == ServerHold.SCREEN) {
                for (Row row : elsewhere) {
                    if (each.device().identity().equals(row.get(InstanceDeviceModel.HOST_DEVICE))) {
                        rows.add(row);
                    }
                }
            }
            joined.add(rows.size() == each.rows().size() ? each : new Held(each.device(), List.copyOf(rows)));
        }
        return joined;
    }

    /** @return the ids of the records but the server's */
    private static @NonNull List<Integer> otherIds(@NonNull List<Row> records, @NonNull Row server) {
        List<Integer> ids = new ArrayList<>();
        for (Row record : records) {
            if (!Objects.equals(record.get(HostModel.ID), server.get(HostModel.ID))) {
                ids.add(record.get(HostModel.ID));
            }
        }
        return ids;
    }

    /**
     * @param screen the name of the machine whose own screen the server's screen card draws (ServerScreens.Machine), as
     *               the words of that card's holder name it; the server's own name otherwise
     * @return who holds the device, in words: the apps that hold it (once the server has restarted, while the card
     *         waits for that), the server and why, or that it is free (said with when the server uses it again, for a
     *         card taken back that its own driver takes only at its next start)
     */
    static @NonNull Microcopy holderWords(@NonNull String server, @NonNull String screen, @NonNull Held held,
                                          @NonNull Map<Integer, String> appNames, @NonNull Reading reading) {
        List<Microcopy> apps = new ArrayList<>();
        for (Row row : held.rows()) {
            apps.add(holderOf(appNames.getOrDefault(row.get(InstanceDeviceModel.INSTANCE_ID), "-"), row));
        }
        Listed device = held.device();
        if (!apps.isEmpty()) {
            // One sentence per state, as before the page's tail existed: with the apps and the tail composed the read
            // cost one statement more with holders than without (ServerDevicesJourneyTest step 11, 2026-12-05).
            if (reading.waits(device)) {
                return HohenheimMicrocopy.SERVER_OVERVIEW.of("device_held_after_restart")
                    .withArg("apps", Microcopy.list(apps)).withArg("server", server);
            }
            return tailOf(server, screen, device, reading) != null
                ? HohenheimMicrocopy.SERVER_OVERVIEW.of("device_held_together").withArg("apps", Microcopy.list(apps))
                    .withArg("server", screen)
                : Microcopy.list(apps);
        }
        if (reading.returnsAtRestart(device)) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("device_free_after_restart").withArg("server", server);
        }
        return device.held() != null ? device.held().words(device.held() == ServerHold.SCREEN ? screen : server)
            : HohenheimMicrocopy.SERVER_OVERVIEW.of("device_free");
    }

    /**
     * @param screen the name of the machine whose own screen the card draws, as {@link #holderWords} takes it
     * @return what follows the apps that hold a device, as the page and the read say it: once the server has restarted,
     *         for a card that waits for that; together with the machine, for its own screen's card it shares; else
     *         nothing
     */
    static @Nullable Microcopy tailOf(@NonNull String server, @NonNull String screen, @NonNull Listed device,
                                      @NonNull Reading reading) {
        if (reading.waits(device)) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("device_restart_tail").withArg("server", server);
        }
        boolean whole = reading.whole(device);
        return device.held() == ServerHold.SCREEN && !whole
            ? HohenheimMicrocopy.SERVER_OVERVIEW.of("device_together_tail").withArg("server", screen) : null;
    }

    /**
     * @return why the device cannot be given whole to a virtual machine, null when it can: the server keeps it (all
     *         but its own screen, which it gives up), or it is a card on a server that cannot keep one apart, not even
     *         after the kernel setting and a restart
     */
    public static @Nullable Microcopy notWhole(@NonNull String server, @NonNull Listed device,
                                               @NonNull Reading reading) {
        if (device.held() != null && device.held() != ServerHold.SCREEN) {
            return device.held().words(server);
        }
        if ((device.type() == DeviceType.GPU || device.type() == DeviceType.CARD) && !reading.wholeCards()) {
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
     *         to them (for its screen's card, the apps of every record of its machine), a device an app holds that is
     *         gone with since when, the parts every machine is built from apart; three queries however many devices
     *         and apps, two more for the machine whose screen its screen card draws
     */
    public static @Nullable DevicesView view(@NonNull Row server, @NonNull LocaleChain locales,
                                             @NonNull MessageResolver resolver) {
        Reading reading = storedOf(server);
        if (reading == null) {
            return null;
        }
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        // The screen is the machine's: its card's words name the machine as a person knows it, its holders are the
        // apps of any record of the machine, and an app has it by any record's reading (ServerScreens.Machine).
        ServerScreens.Machine machine = reading.devices().stream()
            .anyMatch(device -> device.held() == ServerHold.SCREEN) ? ServerScreens.machineOf(server) : null;
        String screenName = machine == null ? name : machine.name();
        boolean screenTaken = machine != null && machine.taken();
        List<Held> held = machine == null ? heldOn(server, reading)
            : withMachineScreenRows(heldOn(server, reading), givenRowsOn(otherIds(machine.records(), server)));
        Map<Integer, String> appNames = appNames(held);
        List<DeviceView> views = new ArrayList<>();
        List<DeviceView> parts = new ArrayList<>();
        // What the server's own screen shows and where it is chosen, read once whoever holds its card; null while its
        // helper never read the screen, which then has no tab to choose on (ServerScreenActions.Tab#visibleFor).
        DeviceApp shownOnScreen = ServerScreens.readOf(server) == null ? null
            : new DeviceApp(ServerScreens.chosen(server).words(screenName).resolve(locales, resolver),
                CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, server.get(HostModel.ID),
                    HohenheimSlugs.Tab.SCREEN).toUrl(), null);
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
                    CmsRoutes.detail(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, appId).toUrl(),
                    computes(row) ? HohenheimMicrocopy.SERVER_OVERVIEW.of("device_holder_computing_note")
                        .resolve(locales, resolver) : null));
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
            // The card the server draws its own screen on links to where that screen is chosen in every state, once
            // its helper read the screen (board FO157 screen 6, first table): what it shows, or, while an app has the
            // card whole, that it is dark between that app's runs.
            String holder = device.held() == ServerHold.SCREEN ? screenName : name;
            String holderText = !apps.isEmpty() ? ""
                : holderWords(name, screenName, each, appNames, reading).resolve(locales, resolver);
            DeviceApp screen = null;
            if (shownOnScreen != null && device.held() == ServerHold.SCREEN) {
                Microcopy lead;
                String linked = shownOnScreen.name();
                if (!apps.isEmpty() && screenTaken) {
                    lead = HohenheimMicrocopy.SERVER_OVERVIEW.of("device_screen_dark_tail").withArg("server", holder);
                    linked = HohenheimMicrocopy.SERVER_OVERVIEW.of("device_screen_not_tried").withArg("server", holder)
                        .resolve(locales, resolver);
                } else if (!apps.isEmpty()) {
                    lead = HohenheimMicrocopy.SERVER_OVERVIEW.of("device_screen_shared_tail").withArg("server", holder);
                } else if (reading.returnsAtRestart(device)) {
                    lead = HohenheimMicrocopy.SERVER_OVERVIEW.of("device_screen_after_restart")
                        .withArg("server", holder);
                } else {
                    lead = HohenheimMicrocopy.SERVER_OVERVIEW.of("device_held_screen_shows").withArg("server", holder);
                }
                holderText = lead.resolve(locales, resolver);
                screen = new DeviceApp(linked, shownOnScreen.href(), null);
            }
            Microcopy tail = apps.isEmpty() ? null : tailOf(name, screenName, device, reading);
            String together = tail == null ? null : tail.resolve(locales, resolver);
            DeviceView view = new DeviceView(kindWords(device).resolve(locales, resolver),
                device.modelWords().resolve(locales, resolver),
                device.place(), holderText, apps, together, device.held() != null && apps.isEmpty(),
                apps.isEmpty() && device.held() == null,
                mark == null ? null : mark.resolve(locales, resolver),
                detail == null ? null : detail.resolve(locales, resolver), screen);
            (device.part() && apps.isEmpty() ? parts : views).add(view);
        }
        String apart = Boolean.FALSE.equals(reading.apart()) && !reading.settable()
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
     * The read lines of servers' devices: one when it must restart before an app gets a card, one when the server
     * cannot keep a card apart, then one per device (kind, model, place, holder, and why it cannot be given whole
     * where it cannot), the holders of its screen's card those of every record of its machine; three queries however
     * many devices and servers.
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
        List<Row> all = Models.get(HostModel.class).find().all();
        Map<Integer, List<Row>> machines = new LinkedHashMap<>();
        Set<Integer> read = new LinkedHashSet<>();
        for (Row server : all) {
            if (ids.contains((Integer) server.get(HostModel.ID))) {
                List<Row> records = ServerMachines.recordsOf(server, all);
                machines.put(server.get(HostModel.ID), records);
                records.forEach(record -> read.add(record.get(HostModel.ID)));
            }
        }
        Map<Integer, List<Row>> rowsByServer = new LinkedHashMap<>();
        Map<Integer, Integer> serverOfApp = new LinkedHashMap<>();
        Map<Integer, String> appNames = new LinkedHashMap<>();
        for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.HOST_ID.in(read)).all()) {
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
        for (Row server : all) {
            List<Row> records = machines.get((Integer) server.get(HostModel.ID));
            Reading reading = records == null ? null : storedOf(server);
            if (reading == null) {
                continue;
            }
            String name = String.valueOf((Object) server.get(HostModel.NAME));
            List<RecordReadLines.Line> said = new ArrayList<>();
            Map<String, List<Row>> byIdentity = new LinkedHashMap<>();
            for (Row row : rowsByServer.getOrDefault(server.get(HostModel.ID), List.of())) {
                byIdentity.computeIfAbsent(row.get(InstanceDeviceModel.HOST_DEVICE), unused -> new ArrayList<>())
                    .add(row);
            }
            Restart restart = restartOf(reading, byIdentity, appNames);
            if (restart != null) {
                said.add(new RecordReadLines.Line(RESTART_LINE, access.text(restart.title(name))));
            }
            if (Boolean.FALSE.equals(reading.apart()) && !reading.settable()) {
                said.add(new RecordReadLines.Line(APART_LINE, access.text(HohenheimMicrocopy.SERVER_OVERVIEW
                    .of("devices_cannot_apart").withArg("server", name))));
            }
            List<Row> elsewhere = new ArrayList<>();
            for (Integer mate : otherIds(records, server)) {
                elsewhere.addAll(rowsByServer.getOrDefault(mate, List.of()));
            }
            List<Held> held = new ArrayList<>();
            for (Listed device : reading.devices()) {
                held.add(new Held(device, byIdentity.getOrDefault(device.identity(), List.of())));
            }
            String screenName = ServerMachines.nameOf(records);
            for (Held each : withMachineScreenRows(held, elsewhere)) {
                Listed device = each.device();
                Microcopy whole = notWhole(name, device, reading);
                Microcopy line = HohenheimMicrocopy.SERVER_OVERVIEW.of("device_read_line")
                    .withArg("kind", kindWords(device)).withArg("model", device.modelWords())
                    .withArg("place", device.place()).withArg("holder", holderWords(name, screenName, each, appNames,
                        reading));
                said.add(new RecordReadLines.Line(READ_LINE + device.identity(), access.text(whole == null ? line
                    : HohenheimMicrocopy.SERVER_OVERVIEW.of("device_read_line_not_whole").withArg("line", line)
                        .withArg("why", whole))));
            }
            // The device files its apps hold: known by their paths, at no place.
            for (Held file : filesHeld(byIdentity)) {
                said.add(new RecordReadLines.Line(READ_LINE + file.device().identity(), access.text(
                    HohenheimMicrocopy.SERVER_OVERVIEW.of("device_read_line_file")
                        .withArg("kind", kindWords(file.device())).withArg("model", file.device().model())
                        .withArg("holder", holderWords(name, name, file, appNames, reading)))));
            }
            lines.put(String.valueOf((Object) server.get(HostModel.ID)), said);
        }
        return lines;
    }

    /**
     * What waits for a server's restart.
     *
     * @param apps     the apps whose given card waits for it, by name; none where only the kernel setting does
     * @param screen   whether one such card is the one the server draws its own screen on
     * @param graphics whether every such card is a graphics card
     */
    public record Restart(@NonNull List<String> apps, boolean screen, boolean graphics) {

        /** @return the band's title and the read line: "Lambik must restart before Windows test gets its card" */
        public @NonNull Microcopy title(@NonNull String server) {
            return this.apps.isEmpty()
                ? HohenheimMicrocopy.SERVER_OVERVIEW.of("restart_waits_setting").withArg("server", server)
                : HohenheimMicrocopy.SERVER_OVERVIEW.of(this.graphics ? "restart_waits_graphics" : "restart_waits")
                    .withArg("server", server)
                    .withArg("apps", Microcopy.list(this.apps.stream().map(Microcopy::literal).toList()));
        }

        /** @return what the restart brings, and that nothing restarts by itself */
        public @NonNull Microcopy body(@NonNull String server) {
            return this.screen
                ? HohenheimMicrocopy.SERVER_OVERVIEW.of("restart_waits_body_screen").withArg("server", server)
                    .withArg("apps", Microcopy.list(this.apps.stream().map(Microcopy::literal).toList()))
                : HohenheimMicrocopy.SERVER_OVERVIEW.of("restart_waits_body").withArg("server", server);
        }
    }

    /**
     * THE held check of a machine's own screen, read from its records' rows alone (no query): whether an app has the
     * card it draws its screen on whole now ({@link Reading#screenTaken}) by ANY record's reading, so no helper arm
     * that shows or asks is called.
     *
     * @param records every record of one machine (ServerMachines#recordsOf): one card read by each of its daemons
     */
    public static boolean screenTaken(@NonNull Collection<Row> records) {
        for (Row record : records) {
            Reading reading = storedOf(record);
            if (reading != null && reading.devices().stream().anyMatch(reading::screenTaken)) {
                return true;
            }
        }
        return false;
    }

    /**
     * @param servers server records, every record of each machine among them
     * @return per machine (ServerMachines#keyOf) whose screen's card an app has whole now by any of its records'
     *         reading ({@link #screenTaken}), the apps of any of its records that hold that card, by name; no query
     *         when none has, else two however many servers
     */
    public static @NonNull Map<String, List<String>> screenTakenBy(@NonNull Collection<Row> servers) {
        Map<String, Set<String>> takenCards = new LinkedHashMap<>();
        Map<Integer, String> machineOf = new LinkedHashMap<>();
        for (Row server : servers) {
            String machine = ServerMachines.keyOf(server);
            machineOf.put(server.get(HostModel.ID), machine);
            Reading reading = storedOf(server);
            for (Listed device : reading == null ? List.<Listed>of() : reading.devices()) {
                if (reading.screenTaken(device)) {
                    takenCards.computeIfAbsent(machine, unused -> new LinkedHashSet<>()).add(device.identity());
                }
            }
        }
        if (takenCards.isEmpty()) {
            return Map.of();
        }
        List<Integer> onTaken = new ArrayList<>();
        machineOf.forEach((serverId, machine) -> {
            if (takenCards.containsKey(machine)) {
                onTaken.add(serverId);
            }
        });
        Map<Integer, Integer> serverOfApp = new LinkedHashMap<>();
        Map<Integer, String> appNames = new LinkedHashMap<>();
        for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.HOST_ID.in(onTaken)).all()) {
            serverOfApp.put(app.get(InstanceModel.ID), app.get(InstanceModel.HOST_ID));
            appNames.put(app.get(InstanceModel.ID), String.valueOf((Object) app.get(InstanceModel.NAME)));
        }
        Map<String, List<String>> apps = new LinkedHashMap<>();
        if (serverOfApp.isEmpty()) {
            return apps;
        }
        for (Row row : Models.get(InstanceDeviceModel.class).find()
                .where(InstanceDeviceModel.INSTANCE_ID.in(serverOfApp.keySet()))
                .where(InstanceDeviceModel.HOST_DEVICE.isNotNull()).orderBy(InstanceDeviceModel.ID, SortOrder.ASC)
                .all()) {
            Integer app = row.get(InstanceDeviceModel.INSTANCE_ID);
            String machine = machineOf.get(serverOfApp.get(app));
            if (takenCards.getOrDefault(machine, Set.of()).contains(row.get(InstanceDeviceModel.HOST_DEVICE))) {
                apps.computeIfAbsent(machine, unused -> new ArrayList<>()).add(appNames.getOrDefault(app, "-"));
            }
        }
        return apps;
    }

    /**
     * @return what waits for the server's restart, null when nothing does (or its devices were never read); two
     *         queries
     */
    public static @Nullable Restart restartOf(@NonNull Row server) {
        Reading reading = storedOf(server);
        if (reading == null) {
            return null;
        }
        List<Held> held = heldOn(server, reading);
        Map<String, List<Row>> byIdentity = new LinkedHashMap<>();
        held.forEach(each -> byIdentity.put(each.device().identity(), each.rows()));
        return restartOf(reading, byIdentity, appNames(held));
    }

    private static @Nullable Restart restartOf(@NonNull Reading reading, @NonNull Map<String, List<Row>> byIdentity,
                                               @NonNull Map<Integer, String> appNames) {
        Set<String> apps = new LinkedHashSet<>();
        boolean waits = reading.prepared().settingWaits();
        boolean screen = false;
        boolean graphics = true;
        for (Listed device : reading.devices()) {
            if (!reading.waits(device)) {
                continue;
            }
            waits = true;
            screen |= device.held() == ServerHold.SCREEN;
            graphics &= device.type() == DeviceType.GPU;
            for (Row row : byIdentity.getOrDefault(device.identity(), List.of())) {
                apps.add(appNames.getOrDefault(row.get(InstanceDeviceModel.INSTANCE_ID), "-"));
            }
        }
        return waits ? new Restart(List.copyOf(apps), screen, graphics) : null;
    }

    /** @return whether the card a given row names waits for its server's restart before its app gets it */
    public static boolean waitsForRestart(@Nullable Reading reading, @NonNull String identity) {
        Listed listed = reading == null ? null : reading.find(identity);
        return listed != null && reading.waits(listed);
    }

    /** @return whether the server's last read found a card it can give whole, now or after the kernel setting */
    public static boolean givesCardsWhole(@NonNull Row server) {
        Reading reading = storedOf(server);
        if (reading == null || !reading.wholeCards()) {
            return false;
        }
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        for (Listed device : reading.devices()) {
            if ((device.type() == DeviceType.GPU || device.type() == DeviceType.CARD)
                    && notWhole(name, device, reading) == null) {
                return true;
            }
        }
        return false;
    }

    /** @return whether a card given whole there needs the kernel setting that keeps cards apart, not written yet */
    public static boolean needsKernelSetting(@NonNull Row server) {
        Reading reading = storedOf(server);
        return reading != null && reading.settable() && !reading.prepared().written();
    }

    /**
     * The read lines of apps' devices of their servers: one per given row, by its code, saying its kind, model, server
     * and state, and for an app whose container Docker makes, one saying what the container running now sees of them
     * (the device files and the server's groups it runs in) and one saying what it gets only at its next restart or
     * deploy; two queries however many apps, and one per application for the release serving it.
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
        Map<Integer, List<Row>> byApp = new LinkedHashMap<>();
        for (Row row : rows) {
            Integer appId = row.get(InstanceDeviceModel.INSTANCE_ID);
            byApp.computeIfAbsent(appId, unused -> new ArrayList<>()).add(row);
            Row server = servers.get(serverOf.get(appId));
            Reading reading = server == null ? null
                : readings.computeIfAbsent(server.get(HostModel.ID), unused -> storedOf(server));
            String code = RecordCodes.codeUnjudged(InstanceDeviceModel.MODEL_ID,
                String.valueOf((Object) row.get(InstanceDeviceModel.ID)));
            lines.computeIfAbsent(String.valueOf(appId), unused -> new ArrayList<>()).add(new RecordReadLines.Line(
                READ_LINE + Objects.toString(code, String.valueOf((Object) row.get(InstanceDeviceModel.ID))),
                access.text(rowWords(row, server, reading))));
        }
        for (Row app : apps) {
            Integer appId = app.get(InstanceModel.ID);
            InstanceKindHandler kind = InstanceKinds.handlerOf(app);
            DeviceHolder holder = kind == null ? null : kind.deviceHolder();
            Row server = servers.get(serverOf.get(appId));
            if (holder == null || !holder.givenFiles() || server == null || !byApp.containsKey(appId)) {
                continue;
            }
            // Only what the container running now was made with is seen in it (LE9): an application's serving release
            // records the device files it was made with; a container Docker makes for the app itself was made at its
            // last start, so a device given or changed since reaches it at its next restart or deploy.
            Reading reading = readings.get((Integer) server.get(HostModel.ID));
            Set<String> made = null;
            if (holder == DeviceHolder.RELEASES) {
                Row serving = ApplicationReleases.ownedServing(appId);
                made = serving == null ? Set.of() : EnvVars.toMap(InstanceModel.settingsOf(serving)
                    .get(ApplicationReleases.DEVICE_FILES)).keySet();
            }
            Instant started = app.get(InstanceModel.STARTED_AT);
            List<Row> reached = new ArrayList<>();
            List<Row> waiting = new ArrayList<>();
            for (Row row : byApp.get(appId)) {
                boolean madeWith;
                if (made != null) {
                    madeWith = made.containsAll(seen(List.of(row), reading).files());
                } else {
                    Instant changed = Objects.requireNonNullElse(row.get(InstanceDeviceModel.UPDATED_AT),
                        row.get(InstanceDeviceModel.CREATED_AT));
                    madeWith = started != null && changed != null && !changed.isAfter(started);
                }
                (madeWith ? reached : waiting).add(row);
            }
            String serverName = String.valueOf((Object) server.get(HostModel.NAME));
            Seen seen = seen(reached, reading);
            if (!seen.files().isEmpty()) {
                List<Microcopy> groups = new ArrayList<>();
                seen.groups().forEach((number, name) -> groups.add(HohenheimMicrocopy.INSTANCE_DEVICE
                    .of("sees_group").withArg("number", String.valueOf(number)).withArg("name", name)));
                Microcopy said = groups.isEmpty()
                    ? HohenheimMicrocopy.INSTANCE_DEVICE.of("sees_line_no_groups")
                        .withArg("files", String.join(", ", seen.files())).withArg("server", serverName)
                    : HohenheimMicrocopy.INSTANCE_DEVICE.of("sees_line")
                        .withArg("files", String.join(", ", seen.files())).withArg("groups", Microcopy.list(groups))
                        .withArg("server", serverName);
                lines.computeIfAbsent(String.valueOf(appId), unused -> new ArrayList<>())
                    .add(new RecordReadLines.Line(SEES_LINE, access.text(said)));
            }
            Seen gets = seen(waiting, reading);
            if (!gets.files().isEmpty()) {
                lines.computeIfAbsent(String.valueOf(appId), unused -> new ArrayList<>())
                    .add(new RecordReadLines.Line(GETS_LINE, access.text(HohenheimMicrocopy.INSTANCE_DEVICE
                        .of("gets_line").withArg("files", String.join(", ", gets.files()))
                        .withArg("server", serverName))));
            }
        }
        return lines;
    }

    /** The read line saying what an app's container sees of its server's devices. */
    public static final String SEES_LINE = "sees";

    /** The read line saying which of its server's devices an app's container gets only at its next restart or deploy. */
    public static final String GETS_LINE = "gets";

    /**
     * What a container Docker makes for an app is given of its server's devices.
     *
     * @param files  the device files, in the order the rows were given, each once: a device file by its path, a
     *               graphics card's own files as the read lists them, and for a card that computes the door its maker's
     *               compute programs go through ({@link CardCompute}), where the read lists it
     * @param groups the server's groups owning those files, by number, each with its name there; a file the read names
     *               no group of (a device file by its path) adds none, which is never assumed
     */
    public record Seen(@NonNull List<String> files, @NonNull Map<Integer, String> groups) {

        public Seen {
            files = List.copyOf(files);
            groups = Collections.unmodifiableMap(new LinkedHashMap<>(groups));
        }
    }

    /**
     * THE derivation of what an app's container is given of its server's devices, from its given rows and its
     * server's last read: what a create makes it with, what the hardening policy admits and what its read says.
     */
    public static @NonNull Seen seen(@NonNull List<Row> rows, @Nullable Reading reading) {
        Set<String> files = new LinkedHashSet<>();
        for (Row row : rows) {
            DeviceType type = DeviceType.parse(row.get(InstanceDeviceModel.TYPE));
            String identity = row.get(InstanceDeviceModel.HOST_DEVICE);
            if (identity == null) {
                continue;
            }
            if (type == DeviceType.DEVICE_FILE) {
                files.add(identity);
            } else if (type == DeviceType.GPU) {
                Listed listed = reading == null ? null : reading.find(identity);
                if (listed != null) {
                    files.addAll(listed.files());
                    if (computes(row)) {
                        files.addAll(CardCompute.of(listed, reading, "-").files());
                    }
                }
            }
        }
        Map<Integer, String> groups = new LinkedHashMap<>();
        for (String file : files) {
            Node node = reading == null ? null : reading.nodes().get(file);
            if (node != null) {
                groups.putIfAbsent(node.group(), node.groupName());
            }
        }
        return new Seen(List.copyOf(files), groups);
    }

    /** @return whether a given row's card computes ({@link InstanceDeviceModel#COMPUTES}) */
    public static boolean computes(@NonNull Row row) {
        return Boolean.TRUE.equals(row.get(InstanceDeviceModel.COMPUTES));
    }

    /** @return an app holding a device, by name, said as computing where its row computes */
    private static @NonNull Microcopy holderOf(@NonNull String app, @NonNull Row row) {
        return computes(row) ? HohenheimMicrocopy.SERVER_OVERVIEW.of("device_holder_computing").withArg("app", app)
            : Microcopy.literal(app);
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
        Microcopy state = gone != null ? (type.optional()
                ? HohenheimMicrocopy.INSTANCE_DEVICE.of("given_state_unplugged").withArg("since", gone)
                : HohenheimMicrocopy.INSTANCE_DEVICE.of("given_state_gone").withArg("since", gone)
                    .withArg("server", serverName))
            : listed != null && reading.waits(listed)
                ? HohenheimMicrocopy.INSTANCE_DEVICE.of("given_state_after_restart").withArg("server", serverName)
            : HohenheimMicrocopy.INSTANCE_DEVICE.of("given_state_given");
        return HohenheimMicrocopy.INSTANCE_DEVICE.of("given_row_words")
            .withArg("kind", listed == null ? type.words() : kindWords(listed))
            .withArg("model", listed == null ? Microcopy.literal(identity) : listed.modelWords())
            .withArg("server", serverName)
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

    private static @NonNull Map<String, String> texts(@Nullable Object value) {
        Map<String, String> texts = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            map.forEach((key, text) -> texts.put(String.valueOf(key), String.valueOf(text)));
        }
        return texts;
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

    /** @return a card's name: the daemon's, else the machine's id database's ({@code lspci}); null when none knows */
    private static @Nullable String nameOf(@Nullable Map<?, ?> device, @Nullable String fromIds) {
        String product = device == null ? null : text(device.get("product"));
        return product != null ? product : fromIds;
    }

    /** @return a card's {@code <vendor>:<device>} numbers, "-" when the read said none */
    private static @NonNull String numbersOf(@Nullable Map<?, ?> device, @Nullable Function function) {
        String vendor = device != null && text(device.get("vendor_id")) != null ? text(device.get("vendor_id"))
            : function == null ? null : function.vendorId();
        String id = device != null && text(device.get("product_id")) != null ? text(device.get("product_id"))
            : function == null ? null : function.productId();
        return vendor == null ? "-" : vendor + ":" + id;
    }

    /**
     * @return the marketing name the id database gives a card in brackets, its models after the first kept while the
     *         name stays within {@link #SHORT_NAME}; the model as it is when it has none
     */
    static @NonNull String shortName(@NonNull String model) {
        int open = model.indexOf('[');
        int close = open < 0 ? -1 : model.indexOf(']', open);
        if (close < 0) {
            return model;
        }
        String[] models = model.substring(open + 1, close).split("/");
        StringBuilder name = new StringBuilder(models[0].trim());
        for (int at = 1; at < models.length; at++) {
            String next = models[at].trim();
            if (next.isEmpty() || name.length() + 1 + next.length() > SHORT_NAME) {
                break;
            }
            name.append('/').append(next);
        }
        return name.isEmpty() ? model : name.toString();
    }

    /**
     * @return each PCI function's name by its address, from {@code lspci -D -mm} lines ({@code 0000:00:02.0 "VGA
     *         compatible controller" "Intel Corporation" "UHD Graphics 630" ...}); a function its id database does
     *         not know ({@code "Device 3e92"}) has none
     */
    static @NonNull Map<String, String> namesOf(@NonNull List<String> lines) {
        Map<String, String> names = new LinkedHashMap<>();
        for (String line : lines) {
            int space = line.indexOf(' ');
            if (space < 0) {
                continue;
            }
            List<String> quoted = new ArrayList<>();
            Matcher field = QUOTED.matcher(line);
            while (field.find()) {
                quoted.add(field.group(1).trim());
            }
            if (quoted.size() >= 3 && !quoted.get(2).isEmpty() && !UNKNOWN_NAME.matcher(quoted.get(2)).matches()) {
                names.put(line.substring(0, space), quoted.get(2));
            }
        }
        return names;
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
