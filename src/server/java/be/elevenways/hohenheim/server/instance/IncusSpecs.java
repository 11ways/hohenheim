package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.GuestMacAddress;
import be.elevenways.hohenheim.instance.GuestNetworkMode;
import be.elevenways.hohenheim.instance.GuestStoragePool;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.instance.ImageOrigin;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.host.IncusPools;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusLanParent;
import be.elevenways.hohenheim.ports.ListedPort;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * THE spec an Incus kind (system container, VM) starts from: the instance's handle, image and its origin, limits,
 * owner labels, root disk, network limit, network mode and fixed MAC address; the kind adds what only it boots with.
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
final class IncusSpecs {

    /** A guest's main network card and who on its network may reach it, in its form section's order. */
    static final List<String> NIC_SETTINGS = List.of(GuestNetworkMode.SETTING, GuestMacAddress.SETTING,
        ListedPort.ONLY_LISTED, ListedPort.FIELD);

    private IncusSpecs() {
    }

    /**
     * The main network card a guest's settings declare, as the driver reads them: two equal ones are one card.
     *
     * AIDEV-NOTE: the restart decision compares THIS, never the stored text: a form save writes the default mode
     * where a guest saved before the setting existed holds no key, and a MAC may come back in another case.
     */
    record GuestNic(@NonNull GuestNetworkMode mode, @Nullable String macAddress) {

        static @NonNull GuestNic of(@NonNull Map<String, ?> settings) {
            return new GuestNic(GuestNetworkMode.of(settings), GuestMacAddress.of(settings));
        }
    }

    static InstanceSpec.@NonNull Builder spec(int instanceId, @NonNull Map<String, Object> settings,
                                              int defaultFootprintMb, ContainerHardening.@NonNull Profile hardening) {
        GuestNic nic = GuestNic.of(settings);
        return InstanceSpec.forInstance(instanceId, RawValues.trimmed(settings.get(InstanceKindFields.IMAGE)), settings,
                defaultFootprintMb, hardening)
            .imageOrigin(ImageOrigin.of(settings))
            .rootDiskGb(RootDisk.declaredGb(settings))
            .networkLimitMbit(NetworkBandwidth.declaredMbit(settings))
            .networkMode(nic.mode())
            .macAddress(nic.macAddress())
            .storagePool(GuestStoragePool.declaredIn(settings))
            .dataDisksGb(InstanceDevices.diskSizesOf(instanceId));
    }

    /**
     * Refuse a host that cannot put a guest on its local network when the settings ask for it: one with no
     * {@code lan_parent}, or one whose daemon does not admit it (IncusLanParent.admit, the rule the driver applies).
     */
    static void requireLanPlaceable(@NonNull String serverName, @NonNull Map<String, Object> settings) {
        if (GuestNetworkMode.of(settings).carriesIsolationAcl()) {
            return;
        }
        String parent = lanParentOf(serverName);
        if (parent == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("vm_lan_no_parent").withArg("name", serverName));
        }
        try {
            IncusLanParent.admit(new HostService().incusClientFor(serverName), parent);
        } catch (IOException | RuntimeException unusable) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("vm_lan_parent_unusable")
                .withArg("name", serverName).withArg("parent", parent));
        }
    }

    /** @return the host's declared LAN parent, or null when it declares none */
    static @Nullable String lanParentOf(@NonNull String serverName) {
        Row server = Models.get(HostModel.class).findByName(serverName);
        String parent = server == null ? null : server.get(HostModel.LAN_PARENT);
        return parent == null || parent.isBlank() ? null : parent.trim();
    }

    /**
     * Refuse a host whose Incus daemon does not hold the pool the settings name, or whose pool has no room for the
     * root disk they declare ({@link IncusPools#requirePlaceable}).
     *
     * AIDEV-NOTE: a daemon that does not answer within the read's cap leaves the pool NOT KNOWN here, never a refusal:
     * placement and the declaration judge what a daemon says, and an unreachable daemon is a host's liveness, which
     * admission and the deploy say. The runtime's create gate (IncusInstanceRuntime.requirePlaceable) asks again before
     * Incus is asked to make anything, so nothing is made on a pool that was never judged.
     */
    static void requirePoolPlaceable(@NonNull String serverName, @NonNull Map<String, Object> settings) {
        try {
            IncusClient incus = new HostService().incusClientFor(serverName).capped(IncusPools.READ_TIMEOUT_MS);
            IncusPools.requirePlaceable(serverName, incus, GuestStoragePool.declaredIn(settings),
                RootDisk.declaredGb(settings), 0);
        } catch (IOException | RuntimeException unanswered) {
            if (unanswered instanceof Violations refused) {
                throw refused;
            }
        }
    }
}
