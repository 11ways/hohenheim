package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusNetworkPolicy;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.zenit.common.text.Texts;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The instance DEFINITION half of {@link IncusInstanceRuntime}: which config keys and devices
 * the driver writes, and how it reads its own labels and sizes back off a daemon object.
 *
 * AIDEV-NOTE: split out of IncusInstanceRuntime mechanically; every rule here is the one the
 * driver always applied. The read-modify-write of a definition itself is
 * {@code IncusClient.editInstance}, never a second copy here.
 *
 * @author  Jelle De Loecker
 * @since   0.1.0
 */
public final class IncusDefinitions {

    /** The daemon's name for the one device a workload cannot detach. */
    public static final String ROOT_DEVICE = "root";

    /** Config-key prefix Incus reserves for arbitrary user metadata. */
    static final String USER_PREFIX = "user.";

    private IncusDefinitions() {
    }

    /** The config keys this driver OWNS on a converge (everything else is preserved). */
    static void applyManagedConfig(@NonNull InstanceSpec spec, @NonNull IncusWorkloadType type,
                                   @NonNull Map<String, Object> config) {
        if (type == IncusWorkloadType.VIRTUAL_MACHINE) {
            // Managed key: a converge re-asserts it, so an operator edit that drifted
            // from the image's DECLARATION cannot brick the next boot silently. The
            // value is the spec's declaration, not an inference: catalog Linux images are
            // unsigned and need it false, a prepared image (e.g. Microsoft-signed Windows
            // media) can genuinely need it true.
            // A classic BIOS has no Secure Boot, and the daemon refuses security.csm beside it.
            config.put("security.secureboot", String.valueOf(spec.secureBoot() && !spec.legacyBios()));
            // AIDEV-NOTE: written only when declared, so a converge of every other VM adds no key the daemon would
            // refuse to change while it runs; a managed key, so turning it off takes it away again.
            if (spec.legacyBios()) {
                config.put("security.csm", "true");
            }
            // Written only when declared, as security.csm: the daemon takes raw.qemu.conf at the machine's next start.
            // Only the tablet is this driver's: an operator's own raw.qemu.conf is never taken away, and is
            // replaced only on a machine declared on standard hardware.
            if (spec.guestDrivers().standardHardware()) {
                config.put(RAW_QEMU_CONF_KEY, USB_TABLET_CONF);
            } else if (USB_TABLET_CONF.equals(config.get(RAW_QEMU_CONF_KEY))) {
                config.remove(RAW_QEMU_CONF_KEY);
            }
            // AIDEV-NOTE: written only when stated and never taken away (not a managed key): a machine made from an
            // image carries that image's own os, which a guest stating nothing keeps. The daemon reads it at a start.
            String imageOs = spec.guestSystem().imageOs();
            if (imageOs != null) {
                config.put(IMAGE_OS_KEY, imageOs);
            }
        }
        spec.ownerLabels().forEach((key, value) -> config.put(USER_PREFIX + key, value));
        spec.env().forEach((name, value) -> config.put("environment." + name, value));
        applyLimits(spec.limits(), config);
        if (type == IncusWorkloadType.CONTAINER) {
            config.put(CORE_LIMIT_KEY, "0");
        }
        // Cloud-init rides the daemon's own config key; the guest's cloud-init reads it
        // from the config drive on first boot (and only first boot -- instance-id bound).
        if (spec.cloudInitUserData() != null && !spec.cloudInitUserData().isBlank()) {
            config.put("cloud-init.user-data", spec.cloudInitUserData());
        }
        // Unprivileged is the DEFAULT and the deliberate posture; only the explicitly
        // declared privileged profile flips it (threat model boundary 1).
        if (IncusInstanceRuntime.PROFILE_PRIVILEGED.equals(spec.hardening().name())) {
            config.put("security.privileged", "true");
        }
        // Containers inside the guest (Docker): the daemon's own nesting switch, written only when declared, so a
        // converge of a guest that no longer declares it takes it away (isManagedKey).
        if (spec.nesting()) {
            config.put(NESTING_KEY, "true");
        }
        applyIsolatedIds(spec, config);
        applyRunUser(spec, config);
        stampNetworkMode(spec, config);
        // In the create's own definition and every converge, never a write after it: a refused write cannot leave a
        // made guest behind with the daemon's own start (ServerStarts).
        applyStartPolicy(config, spec.controllerStarts());
        applySharedGroups(spec, type, config);
    }

    /** The config key of the lines a guest's id map gains beside its default map. */
    static final String RAW_IDMAP_KEY = "raw.idmap";

    /**
     * The config key naming the groups whose {@code gid N N} lines {@link #applySharedGroups} wrote into
     * {@link #RAW_IDMAP_KEY}, space separated: the only lines it ever takes out again.
     */
    static final String SHARED_GROUPS_KEY = USER_PREFIX + "hohenheim.shared_groups";

    /**
     * The config key naming the {@code hohenheim-*} groups the guest group script last wrote inside a system container,
     * space separated (IncusInstanceRuntime.settleGuestGroups): a guest that writes in no folder and never did runs no
     * script.
     */
    static final String GUEST_GROUPS_KEY = USER_PREFIX + "hohenheim.guest_groups";

    /**
     * Pass the group of every shared folder the app writes in straight through an unprivileged system container's id
     * map ({@code gid N N}), so what it writes there carries the folder's group on the server; the lines this wrote
     * before ({@link #SHARED_GROUPS_KEY}) are rewritten from the app's uses on every converge, every other line stays.
     *
     * AIDEV-NOTE: measured on daystrom 2026-12-06 (Incus 7.3, sf2- guests): with {@code root:N:1} in /etc/subgid (the
     * helper's volume-group map writes it, SharedFolders.prepareGuestWriters asks it before such a guest is made) a
     * guest given {@code gid N N} writes as N on the server, and a guest without the line keeps the default map whole;
     * without the subgid line the guest does not start. The daemon takes the key while the guest runs and maps it at
     * the guest's next start, which the restart that brings a changed use makes. A privileged container and a virtual
     * machine use the server's numbers as they are, so they get no line. An operator's own line is never taken, even
     * one of a shared folder's group: only what the record key names is this driver's (review of 2026-12-06).
     */
    static void applySharedGroups(@NonNull InstanceSpec spec, @NonNull IncusWorkloadType type,
                                  @NonNull Map<String, Object> config) {
        List<String> lines = new ArrayList<>();
        if (config.get(RAW_IDMAP_KEY) instanceof String held) {
            for (String line : held.split("\n")) {
                if (!line.isBlank()) {
                    lines.add(line);
                }
            }
        }
        if (config.remove(SHARED_GROUPS_KEY) instanceof String written) {
            for (String group : written.trim().split("\\s+")) {
                if (!group.isEmpty()) {
                    lines.remove("gid " + group + " " + group);
                }
            }
        }
        Integer instanceId = OwnerLabels.instanceIdOf(OwnerLabels.parse(spec.ownerLabels()));
        List<String> ours = new ArrayList<>();
        if (type == IncusWorkloadType.CONTAINER && instanceId != null
                && !IncusInstanceRuntime.PROFILE_PRIVILEGED.equals(spec.hardening().name())) {
            for (int group : SharedFolders.writerGroupsOf(instanceId)) {
                String line = "gid " + group + " " + group;
                // An operator's own line already passes it through: kept as theirs, never written twice.
                if (!lines.contains(line)) {
                    lines.add(line);
                    ours.add(String.valueOf(group));
                }
            }
        }
        if (lines.isEmpty()) {
            config.remove(RAW_IDMAP_KEY);
        } else {
            config.put(RAW_IDMAP_KEY, String.join("\n", lines));
        }
        if (!ours.isEmpty()) {
            config.put(SHARED_GROUPS_KEY, String.join(" ", ours));
        }
    }

    /** The config key of the daemon's nesting switch. */
    static final String NESTING_KEY = "security.nesting";

    /** The config key of the daemon's isolated id map: a range of user numbers of the guest's own. */
    static final String ISOLATED_IDS_KEY = "security.idmap.isolated";

    /**
     * The record that {@link #ISOLATED_IDS_KEY} is this driver's, written beside it while the guest declares its own
     * user numbers (the {@code incus-isolated} profile): the only case a converge takes the key away again.
     */
    static final String ISOLATED_IDS_OWNED_KEY = USER_PREFIX + "hohenheim.isolated_ids";

    /**
     * Writes the daemon's isolated id map for a guest declaring its own user numbers, and takes it away only where
     * this driver wrote it.
     *
     * AIDEV-NOTE: the key is NOT a managed key. Removing it renumbers the guest's whole disk at its next start, so a
     * key somebody set on the instance by hand stays through every converge; only a guest whose profile wrote it
     * (recorded by {@link #ISOLATED_IDS_OWNED_KEY}, kept out of the user-key strip as the shared groups are) loses it
     * when the setting is turned off.
     */
    private static void applyIsolatedIds(@NonNull InstanceSpec spec, @NonNull Map<String, Object> config) {
        if (IncusInstanceRuntime.PROFILE_ISOLATED.equals(spec.hardening().name())) {
            config.put(ISOLATED_IDS_KEY, "true");
            config.put(ISOLATED_IDS_OWNED_KEY, "true");
        } else if (config.remove(ISOLATED_IDS_OWNED_KEY) != null) {
            config.remove(ISOLATED_IDS_KEY);
        }
    }

    /** The NIC device key holding its hardware address. */
    static final String HWADDR_KEY = "hwaddr";

    /**
     * Pin the main NIC's hardware address on its device: the declared one, else the one the NIC holds now, so every
     * rewrite of eth0 keeps the guest's address.
     *
     * AIDEV-NOTE: measured on daystrom 2026-12-05 (Incus 7.3, a VM and a container): a rewrite of eth0 that keeps its
     * NIC type keeps {@code volatile.eth0.hwaddr}, but one that changes it (the managed bridge of a hidden guest to the
     * macvlan of a guest on the local network, and back) clears it and the daemon mints a new address, as does
     * dropping a device-pinned {@code hwaddr}. A pinned address leaves the volatile key empty and survives every
     * change of type. So the address is read back before each rewrite ({@link #heldMacAddress}) and pinned: an app
     * made before this keeps the address it has at its next deploy. A cleared operator address therefore stays the
     * guest's address; a copy and an import carry no held address (their eth0 is fresh, their volatile keys the
     * daemon minted or stripped; measured the same day, a copy holds a volatile address of its own, not
     * its source's), so they never share one.
     *
     * @param held the address eth0 holds now, null for a NIC not made yet
     */
    static void applyMacAddress(@NonNull InstanceSpec spec, @NonNull Map<String, Object> nic, @Nullable String held) {
        String address = spec.macAddress() != null ? spec.macAddress() : held;
        if (address != null) {
            nic.put(HWADDR_KEY, address);
        }
    }

    /**
     * @param config  the definition's config, where the daemon keeps the address it minted
     * @param devices the definition's devices as the daemon holds them
     * @return the address the main NIC holds now: pinned on its device, else minted by the daemon; null for none
     */
    static @Nullable String heldMacAddress(@NonNull Map<String, Object> config, @NonNull Map<String, Object> devices) {
        Object pinned = devices.get(IncusNetworkPolicy.NIC) instanceof Map<?, ?> nic ? nic.get(HWADDR_KEY) : null;
        String address = pinned instanceof String text ? Texts.trimmedOrNull(text) : null;
        if (address == null && config.get("volatile." + IncusNetworkPolicy.NIC + ".hwaddr") instanceof String minted) {
            address = Texts.trimmedOrNull(minted);
        }
        return address;
    }

    /** The memory ceiling's config key. */
    static final String MEMORY_LIMIT_KEY = "limits.memory";

    /** The whole-core cpu ceiling's config key. */
    static final String CPU_LIMIT_KEY = "limits.cpu";

    /** The fractional cpu ceiling's config key, a time quota per period. */
    static final String CPU_ALLOWANCE_KEY = "limits.cpu.allowance";

    /**
     * The swap a container may use beyond its memory limit.
     *
     * AIDEV-NOTE: measured on daystrom 2026-12-05 (Incus 7.3, cgroup v2): with {@code limits.memory} set, the key
     * unset, {@code true} and {@code false} all write memory.swap.max 0 (no swap at all), and an amount writes that
     * amount ({@code 200MiB} -> 209715200), applied at once to a running container; without a memory limit
     * memory.swap.max stays "max" whatever the key says. So only an amount (or {@code false} for none) is written, and
     * an undeclared swap leaves the key off: the guest keeps what it had before the setting existed.
     */
    static final String SWAP_LIMIT_KEY = "limits.memory.swap";

    /**
     * The most processes a system container may hold.
     *
     * AIDEV-NOTE: measured on daystrom 2026-12-07 (Incus 7.3): written on a running container it is the pids.max of
     * its control group at once, and a fork bomb inside stays there (the host's process count and every other guest
     * untouched; the command lane's own group holds a bomb below it, see IncusCommandLane).
     */
    static final String PROCESS_LIMIT_KEY = "limits.processes";

    /**
     * The largest core file a crashing process of a container may leave, soft and hard alike: none.
     *
     * AIDEV-NOTE: the same rule and reason as Docker's (ContainerHardening's ulimits): on a host whose core pattern is
     * a plain file name, a crash writes a file the size of the program's memory into the app's own folder. The daemon
     * takes the key for a container alone (a VM has its own kernel) and applies it at the container's next start, never
     * to a running one: it is no ceiling of {@link #CEILING_KEYS}, and nothing is restarted for it.
     */
    static final String CORE_LIMIT_KEY = "limits.kernel.core";

    /**
     * The config keys {@link #applyLimits} writes, the memory, swap and cpu ceilings and nothing else.
     *
     * AIDEV-NOTE: not {@link #isManagedKey}'s {@code limits.} prefix: that one says the whole namespace is the
     * driver's (a converge drops a key the product does not declare), this one which keys an in-place update replaces.
     */
    static final List<String> CEILING_KEYS = List.of(MEMORY_LIMIT_KEY, CPU_LIMIT_KEY, CPU_ALLOWANCE_KEY,
        SWAP_LIMIT_KEY, PROCESS_LIMIT_KEY);

    /** Replace exactly the ceiling keys of {@code config} with {@code limits}; every other key stays as it is. */
    static void applyCeilings(@NonNull ResourceLimits limits, @NonNull Map<String, Object> config) {
        config.keySet().removeIf(CEILING_KEYS::contains);
        applyLimits(limits, config);
    }

    /** Stamp the guest's declared network mode, which the kernel verifier reads off the daemon (MODE_KEY). */
    static void stampNetworkMode(@NonNull InstanceSpec spec, @NonNull Map<String, Object> config) {
        config.put(IncusNetworkPolicy.MODE_KEY, spec.networkMode().token());
    }

    /**
     * A spec that declares a run user boots the image's own init, which drops to that uid.
     *
     * AIDEV-NOTE: {@code lxc.init.cmd} rather than arguments, and the command in the
     * ENVIRONMENT rather than in that key: lxc.init.cmd is whitespace-split and does not
     * honour quoting, so a start command with a space would silently become two. The
     * image's {@code hohenheim-init} reads HOHENHEIM_START_COMMAND instead (images/README).
     *
     * AIDEV-NOTE: deliberately NO {@code raw.idmap}. An identity map would give host and
     * namespace uid PARITY, and it was measured working on nightstrom 2026-08-22 -- but
     * only after delegating the workspace uid window in /etc/subuid, and a second range
     * there makes Incus union both into one default map with two entries for namespace id
     * 0, after which EVERY container without its own raw.idmap fails to start. The uid
     * here is therefore a NAMESPACE id, and {@code WorkspaceUids.incusHostUid} is what the
     * controller chowns the volume to.
     */
    static void applyRunUser(@NonNull InstanceSpec spec, @NonNull Map<String, Object> config) {
        if (spec.runUser() == null) {
            return;
        }
        config.put("raw.lxc", "lxc.init.cmd = " + IncusInstanceRuntime.WORKSPACE_INIT);
    }

    /**
     * AIDEV-NOTE: this is a CONFIG-key predicate and the {@code limits.} clause therefore
     * covers {@code limits.memory} / {@code limits.cpu} / {@code limits.cpu.allowance} --
     * the instance-config namespace. The BANDWIDTH ceiling is not in it: Incus expresses a
     * rate as {@code limits.ingress} / {@code limits.egress} on the NIC DEVICE, which this
     * driver owns through {@code IncusNetworkPolicy.nicDevice} and rewrites wholesale on
     * every converge. Both namespaces are driver-owned on purpose, and both are now
     * DECLARABLE through the product (memory/cpu as ResourceLimits, the rate as
     * NetworkBandwidth) -- a driver-owned key with no product spelling is the shape that
     * makes a converge look like it is eating an operator's configuration.
     */
    static boolean isManagedKey(@NonNull String key) {
        // The record of the id map's lines is read by the converge that rewrites them (applySharedGroups), which
        // writes or drops it itself: cleared first, it would forget which lines are this driver's. The record of the
        // isolated id map is the same (applyIsolatedIds), and that map's own key is never managed; so is the record of
        // the groups written inside the guest, which only the guest group script writes or drops.
        return (key.startsWith(USER_PREFIX) && !key.equals(SHARED_GROUPS_KEY) && !key.equals(ISOLATED_IDS_OWNED_KEY)
                && !key.equals(GUEST_GROUPS_KEY))
            || key.startsWith("environment.")
            || key.startsWith("limits.") || key.startsWith("cloud-init.")
            || key.equals("security.privileged") || key.equals("security.secureboot")
            || key.equals(NESTING_KEY) || key.equals("security.csm");
    }

    /** The config key of the lines the daemon adds to the machine's own QEMU configuration. */
    static final String RAW_QEMU_CONF_KEY = "raw.qemu.conf";

    /** The config key the daemon reads a guest's system from (GuestSystem). */
    static final String IMAGE_OS_KEY = "image.os";

    /**
     * The USB tablet a machine on standard hardware points with, on the xHCI controller every Incus machine has.
     *
     * AIDEV-NOTE: every Incus machine's tablet and keyboard are virtio (qemu_tablet, qemu_keyboard; image.os=Windows
     * keeps them, measured on daystrom 2026-12-05), and QEMU turns a virtio input on only once the guest's driver
     * does. A guest without that driver (Windows Setup) points with the PS/2 mouse, relative, so the SPICE screen
     * moves its pointer by deltas its own acceleration bends: clicks land hundreds of pixels off. A USB tablet is
     * absolute and every system drives it, so SPICE places the pointer exactly. The daemon's own configuration has
     * no tablet switch, so the section is added through raw.qemu.conf (measured: the machine starts with it).
     */
    static final String USB_TABLET_CONF = "[device \"hoh_tablet\"]\ndriver = \"usb-tablet\"\nbus = \"qemu_usb.0\"\n";

    /** Map the operator's cgroup caps onto Incus's limits vocabulary. */
    static void applyLimits(@NonNull ResourceLimits limits, @NonNull Map<String, Object> config) {
        if (limits.memoryMb() != null && limits.memoryMb() > 0) {
            config.put(MEMORY_LIMIT_KEY, limits.memoryMb() + "MiB");
        }
        if (limits.swapMb() != null) {
            config.put(SWAP_LIMIT_KEY, limits.swapMb() > 0 ? limits.swapMb() + "MiB" : "false");
        }
        if (limits.cpus() != null && limits.cpus() > 0) {
            double cpus = limits.cpus();
            if (cpus == Math.floor(cpus)) {
                config.put(CPU_LIMIT_KEY, String.valueOf((int) cpus));
            } else {
                // Fractional cores have no core-count spelling; a time quota per period is the incus-native
                // equivalent of Docker's NanoCpus. AIDEV-NOTE: never "<n>%": measured on daystrom 2026-12-04, a
                // percentage is a CPU WEIGHT (cpu.weight 50 for "50%", cpu.max still "max"), a share under contention
                // and no ceiling at all, while "150ms/100ms" writes cpu.max "150000 100000".
                config.put(CPU_ALLOWANCE_KEY, Math.round(cpus * 100) + "ms/100ms");
            }
        }
        if (limits.processes() != null && limits.processes() > 0) {
            config.put(PROCESS_LIMIT_KEY, String.valueOf(limits.processes()));
        }
    }

    private static final Pattern SIZE = Pattern.compile("(\\d{1,15})(B)?|(\\d{1,6})(kB|MB|GB|TB|KiB|MiB|GiB|TiB)");
    private static final Pattern QUOTA = Pattern.compile("(\\d{1,9})ms/([1-9]\\d{0,8})ms");
    private static final Map<String, Long> UNITS = Map.of("kB", 1_000L, "MB", 1_000_000L,
        "GB", 1_000_000_000L, "TB", 1_000_000_000_000L, "KiB", 1L << 10, "MiB", 1L << 20, "GiB", 1L << 30,
        "TiB", 1L << 40);

    /**
     * The ceilings a definition holds, the reading of {@link #applyLimits}: spelled as {@code declared} where both
     * mean the same ("32GiB" written by hand is 32768 MB, and no swap key is the "false" of no swap).
     *
     * @return null when one is written in a way that says no such ceiling (a percentage, a pinned core set), so
     *         nothing is claimed about it
     */
    static @Nullable ResourceLimits heldCeilings(@NonNull Map<?, ?> config, @NonNull ResourceLimits declared) {
        Map<String, Object> wanted = new LinkedHashMap<>();
        applyLimits(declared, wanted);
        Object memory = config.get(MEMORY_LIMIT_KEY);
        Object swap = config.get(SWAP_LIMIT_KEY);
        Object processes = config.get(PROCESS_LIMIT_KEY);
        Object cores = config.get(CPU_LIMIT_KEY);
        Object quota = config.get(CPU_ALLOWANCE_KEY);
        Matcher spelled = quota == null ? null : QUOTA.matcher(String.valueOf(quota));
        boolean noSwap = swap == null || "false".equals(swap) || "true".equals(swap);
        if (memory != null && megabytes(memory) == null || !noSwap && megabytes(swap) == null
                || processes != null && RawValues.positiveInt(processes) == null
                || cores != null && RawValues.positiveInt(cores) == null || spelled != null && !spelled.matches()
                || cores != null && spelled != null) {
            return null;
        }
        Double cpus = cores != null ? Double.valueOf(String.valueOf(cores))
            : spelled != null ? (Double) (Double.parseDouble(spelled.group(1)) / Double.parseDouble(spelled.group(2)))
            : null;
        boolean asDeclared = Objects.equals(wanted.get(CPU_LIMIT_KEY), cores)
            && Objects.equals(wanted.get(CPU_ALLOWANCE_KEY), quota);
        return new ResourceLimits(memory == null ? uncapped(declared.memoryMb()) : megabytes(memory),
            asDeclared ? declared.cpus() : cpus, declared.reservedMb(),
            !noSwap ? megabytes(swap) : declared.swapMb() == null || declared.swapMb() == 0 ? declared.swapMb()
                : (Integer) 0,
            processes == null ? uncapped(declared.processes()) : RawValues.positiveInt(processes),
            declared.shmMb());
    }

    /** @return no ceiling, spelled as declared where that caps nothing either */
    private static @Nullable Integer uncapped(@Nullable Integer declared) {
        return declared != null && declared <= 0 ? declared : null;
    }

    private static @Nullable Integer megabytes(@NonNull Object size) {
        Matcher spelled = SIZE.matcher(String.valueOf(size));
        if (!spelled.matches()) {
            return null;
        }
        long bytes = spelled.group(1) != null ? Long.parseLong(spelled.group(1))
            : Long.parseLong(spelled.group(3)) * UNITS.get(spelled.group(4));
        return (int) Math.min(bytes >> 20, Integer.MAX_VALUE);
    }

    /** The name of the TPM device this driver gives a VM that declares one. */
    static final String TPM_DEVICE = "hohtpm";

    /**
     * The TPM device of {@code spec}: one {@code tpm} device while it declares one, none otherwise.
     *
     * AIDEV-NOTE: rewritten on every converge like the folders' disks; a device of the same name and body is no
     * change to the daemon, and the restart that brings a turned TPM (InstanceKindHandler.restartBound) converges it
     * while the VM is stopped, the only time the daemon adds or removes one (measured: "Device cannot be added when
     * instance is running"). Removing it deletes the guest's TPM state with it.
     */
    static @NonNull Map<String, Object> tpmDevices(@NonNull InstanceSpec spec) {
        if (!spec.tpm()) {
            return Map.of();
        }
        Map<String, Object> device = new LinkedHashMap<>();
        device.put("type", "tpm");
        device.put("path", "/dev/tpm0");
        return Map.of(TPM_DEVICE, device);
    }

    /** The config key that says whether the daemon starts a guest at its own start. */
    static final String AUTOSTART_KEY = "boot.autostart";

    /** The value of {@link #AUTOSTART_KEY} on a guest of a server whose apps Hohenheim starts in order. */
    static final String CONTROLLER_STARTS = "false";

    /** The daemon's own record of whether a guest ran when it last stopped: RUNNING, it went down with its host. */
    static final String LAST_POWER_KEY = "volatile.last_state.power";

    /**
     * Write who starts the guest after its daemon started: Hohenheim ({@link #CONTROLLER_STARTS}) or, by taking only
     * Hohenheim's own value away, the daemon itself again; an operator's other value stays.
     */
    static void applyStartPolicy(@NonNull Map<String, Object> config, boolean controllerStarts) {
        if (controllerStarts) {
            config.put(AUTOSTART_KEY, CONTROLLER_STARTS);
        } else if (CONTROLLER_STARTS.equals(config.get(AUTOSTART_KEY))) {
            config.remove(AUTOSTART_KEY);
        }
    }

    /** The name every Hohenheim folder's disk device carries, numbered after it: what a converge rewrites. */
    static final String BIND_DEVICE_PREFIX = "hohvol";

    /** @return whether a device of an instance is one of its Hohenheim folders ({@link #bindDevices}) */
    static boolean isBindDevice(@NonNull String deviceName) {
        return deviceName.startsWith(BIND_DEVICE_PREFIX);
    }

    /**
     * The Hohenheim-owned host directories of a spec as {@code disk} devices: in a system container a bind of the
     * folder, in a virtual machine a shared directory its guest agent mounts at the path.
     *
     * AIDEV-NOTE: never {@code shift=true}. Both live twins report an EMPTY kernel_features set, so the daemon never
     * idmaps the mount and the option is silently inert -- a folder then reads as the raw host uid from inside an
     * unprivileged container (root's folder as nobody) and refuses every write. The controller gives the folder to the
     * host uid the container's own user maps to instead ({@code WorkspaceUids.incusHostUid}: a workspace's user, a
     * system container's root), which needs no kernel feature at all; on a kernel that does idmap, a shifted mount of
     * that folder would read as unmapped, so the two are never combined. A VM has no user namespace: its guest sees the
     * folder's host uids as they are.
     *
     * AIDEV-NOTE: these ARE {@code spec.volumes()}'s counterpart on this driver, and until
     * now a spec carrying volumes deployed on Incus lost them without a word -- the one
     * silent drop in a driver whose every other gap refuses by name. Named volumes still
     * have no Incus meaning; owned host directories do.
     */
    static @NonNull Map<String, Object> bindDevices(@NonNull InstanceSpec spec) {

        Map<String, Object> devices = new LinkedHashMap<>();
        int index = 0;
        // AIDEV-NOTE: the SAME containment rule the Docker funnel applies
        // (InstanceVolumes.requireMountableBy, called from
        // ContainerHardening.requireOwnVolumeSource), and it is called here because this
        // driver never passes through that funnel -- until 2026-08-23 an Incus workload's
        // disk devices were built from spec.binds() with NO check at all, not even the
        // volume-root bound the Docker side has had for weeks. A host path is a mount of
        // real tenant data whichever daemon materializes it.
        Integer instanceId = OwnerLabels.instanceIdOf(OwnerLabels.parse(spec.ownerLabels()));

        for (Map.Entry<String, String> bind : spec.binds().entrySet()) {
            if (bind.getValue() == null || bind.getValue().isBlank()) {
                continue;
            }
            if (instanceId == null) {
                throw new ContainerHardening.Refused("REFUSED to create container: '"
                    + spec.handle() + "' binds host path '" + bind.getKey() + "' while"
                    + " declaring no instance owner. A bind is permitted per INSTANCE, so a"
                    + " workload with no instance identity may bind nothing.");
            }
            boolean readOnly = InstanceVolumes.requireMountableBy(bind.getKey(), instanceId);
            Map<String, Object> device = new LinkedHashMap<>();
            device.put("type", "disk");
            device.put("source", bind.getKey());
            device.put("path", bind.getValue());
            if (readOnly) {
                // A shared folder the app's use only reads: the mount refuses its writes (Daystrom 2026-12-06), unless
                // root inside can remount it, which a privileged container's can: SharedFolders.mountsOf mounts no
                // such use, so this only refuses a spec that names one anyway; never mounted writable instead.
                if (IncusInstanceRuntime.PROFILE_PRIVILEGED.equals(spec.hardening().name())) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("incus_read_only_mount_privileged")
                        .withArg("container", spec.handle()).withArg("path", bind.getKey()));
                }
                device.put("readonly", "true");
            }
            devices.put(BIND_DEVICE_PREFIX + (++index), device);
        }

        return devices;
    }

    /**
     * The managed network the default profile's NIC inherits (incusbr0). The device
     * override must name it, or Incus refuses a NIC with an ACL but no network.
     */
    public static @NonNull String managedNetworkName(@NonNull IncusClient incus) throws IOException {
        Object devices = incus.profile("default").get("devices");
        if (devices instanceof Map<?, ?> map && map.get(IncusNetworkPolicy.NIC) instanceof Map<?, ?> nic
                && nic.get("network") instanceof String network && !network.isBlank()) {
            return network;
        }
        throw new IOException("REFUSED to isolate an Incus instance: the default profile has no"
            + " '" + IncusNetworkPolicy.NIC + "' NIC on a managed network to inherit, so there"
            + " is nothing to attach the isolation ACL to. This host is not admissible for"
            + " tenant workloads until its default profile carries a managed bridge NIC.");
    }

    /**
     * The pool the default profile's root disk lives on -- the one pool this driver places
     * custom volumes in, never a guess.
     */
    public static @NonNull String managedPoolName(@NonNull IncusClient incus) throws IOException {
        Object devices = incus.profile("default").get("devices");
        if (devices instanceof Map<?, ?> map && map.get("root") instanceof Map<?, ?> root
                && root.get("pool") instanceof String pool && !pool.isBlank()) {
            return pool;
        }
        throw new IOException("REFUSED to place a volume: the default profile has no root"
            + " disk on a storage pool to inherit. This host is not admissible for disk"
            + " devices until its default profile carries a pooled root disk.");
    }

    /**
     * Parse a daemon size value into whole GB, rounded up, null when it is no size the daemon accepts.
     *
     * AIDEV-NOTE: every form the daemon accepts, since a volume may come from another tool: raw bytes, "B", a binary
     * unit ("500MiB", "1TiB") and a decimal one ("10GB", "1000kB", powers of 1000). Each step is a {@link ByteUnit}, by
     * its symbol prefix; a unit past the vocabulary (PiB, EB) reads as no size rather than a guess. Rounded up, so a
     * claim made from a volume's size always holds the volume; what Hohenheim writes ("20GiB") reads back exactly.
     */
    static @Nullable Integer parseSizeGb(@Nullable Object size) {
        Long bytes = size == null ? null : parseSizeBytes(String.valueOf(size).trim());
        if (bytes == null) {
            return null;
        }
        long gigabytes = Math.ceilDiv(bytes, ByteUnit.GIGABYTE.factor());
        return gigabytes > Integer.MAX_VALUE ? null : (int) gigabytes;
    }

    /** @return the bytes a daemon size spells, null when it spells none */
    public static @Nullable Long parseSizeBytes(@NonNull String text) {
        int digits = 0;
        while (digits < text.length() && Character.isDigit(text.charAt(digits))) {
            digits++;
        }
        String unit = text.substring(digits).trim();
        long scale = unitScale(unit);
        if (digits == 0 || scale <= 0) {
            return null;
        }
        try {
            return Math.multiplyExact(Long.parseLong(text.substring(0, digits)), scale);
        } catch (NumberFormatException | ArithmeticException unreadable) {
            return null;
        }
    }

    /** @return the bytes one of the daemon's size unit holds ("" and "B" a byte), 0 for no unit it spells */
    private static long unitScale(@NonNull String unit) {
        if (unit.isEmpty() || unit.equals("B")) {
            return 1;
        }
        boolean binary = unit.endsWith("iB");
        if (!binary && !unit.endsWith("B")) {
            return 0;
        }
        String prefix = unit.substring(0, unit.length() - (binary ? 2 : 1));
        for (ByteUnit step : ByteUnit.values()) {
            if (!step.symbolPrefix().isEmpty() && step.symbolPrefix().equalsIgnoreCase(prefix)) {
                if (binary) {
                    return step.factor();
                }
                // The decimal unit of the same step counts powers of 1000 where the binary one counts powers of 1024.
                long decimal = 1;
                for (int power = Long.numberOfTrailingZeros(step.factor()) / 10; power > 0; power--) {
                    decimal *= 1000;
                }
                return decimal;
            }
        }
        return 0;
    }

    /** A per-NIC MAC the daemon minted ({@code volatile.<nic>.hwaddr}). */
    static boolean isVolatileMac(@NonNull String key) {
        return key.startsWith("volatile.") && key.endsWith(".hwaddr");
    }

    /** The owner claim of an instance or volume object's {@code user.*} config, or null. */
    static OwnerLabels.@Nullable Owner ownerOf(@NonNull Map<String, Object> object) {
        if (!(object.get("config") instanceof Map<?, ?> config)) {
            return null;
        }
        Map<String, Object> labels = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : config.entrySet()) {
            String key = String.valueOf(entry.getKey());
            if (key.startsWith(USER_PREFIX)) {
                labels.put(key.substring(USER_PREFIX.length()), entry.getValue());
            }
        }
        return OwnerLabels.parse(labels);
    }

    /** The refusal text for a same-named object the daemon attributes to someone else. */
    static @NonNull String foreignOwner(OwnerLabels.@Nullable Owner actual) {
        return OwnerLabels.heldBy(actual);
    }

    /**
     * The uid an instance's workload runs as in the guest's own namespace: the run user its image's init drops to
     * ({@link IncusInstanceRuntime#RUN_UID_VARIABLE}, which a workspace declares), else root, as a system container's
     * init runs.
     */
    static int runUidOf(@NonNull Map<String, Object> object) {
        if (object.get("config") instanceof Map<?, ?> config
                && config.get("environment." + IncusInstanceRuntime.RUN_UID_VARIABLE) instanceof String uid
                && !uid.isEmpty() && uid.chars().allMatch(Character::isDigit)) {
            return Integer.parseInt(uid);
        }
        return 0;
    }
}
