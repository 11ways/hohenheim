package be.elevenways.hohenheim.server.vpn;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.NamedVolumeSettings;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.ContainerSettings;
import be.elevenways.hohenheim.server.instance.HostPreparation;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.util.EnvVars;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.edit.EditView;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.StringMapField;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The instance kind of a network's way in: a NetBird client in its own netstack that the VPN's devices reach the
 * network's block through, at the block's way-in address, made and removed by its network alone ({@link VpnWayIns}).
 *
 * AIDEV-NOTE: two shapes, by what its network reaches ({@link #REACHES}). Nothing: the netstack client below, which
 * carries nothing a member starts. A range: a client with its own tunnel device, user-space WireGuard (the kernel's
 * wants NET_RAW), given exactly the gateway role (GatewayRole.holds) and {@link #CARRY} before the client starts, as
 * NetBird writes neither its forward rules nor its masquerade (measured on Daystrom 2026-12-22: 7 of 7 kinds of member
 * reached the range, the app reached no other, and with the tunnel down nothing left by another way).
 *
 * AIDEV-NOTE: measured on Daystrom 2026-12-06 (NetBird 0.84.1): the client in netstack mode ({@code
 * NB_USE_NETSTACK_MODE}) routes a network's range and masquerades it with every capability dropped and no tun
 * device, so it runs under {@link ContainerHardening#STRICT} and needs no hardening exception
 * (the other shape is that same profile, plus the role). Its own way out is
 * {@link Egress#OPEN}, which refuses private destinations: the VPN's management and relay must be at addresses of
 * the internet. The setup key rides the secret lane ({@code NB_SETUP_KEY}), never the settings.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class VpnWayInKind implements InstanceKindHandler {

    public static final Identifier ID = HohenheimIds.id("vpn_way_in");

    /** The client's image, pinned to the version the measurement ran, the one NetBird client version of Hohenheim's. */
    public static final String IMAGE = "netbirdio/netbird:" + VpnLanRoute.CLIENT_VERSION;

    /** The secret variable the setup key is kept in. */
    public static final String SETUP_KEY_VARIABLE = "NB_SETUP_KEY";

    public static final Schema SETTINGS_SCHEMA = new Schema();

    /**
     * The VPN's management address the client signs in at.
     *
     * AIDEV-NOTE: every setting of this kind is written by VpnWayIns alone, so each is in the app's read and in no form
     * a person types in, as a release's recorded facts are (ReleaseKind).
     */
    public static final StringField MANAGEMENT = SETTINGS_SCHEMA.addField(StringField.builder()
        .name("management_url").visibleIn(EditView.DETAIL).build());

    /** The name the client gives itself in the VPN. */
    public static final StringField HOSTNAME = SETTINGS_SCHEMA.addField(StringField.builder().name("hostname")
        .visibleIn(EditView.DETAIL).build());

    /** The network's block, whose members' packets it carries; stored only beside {@link #REACHES}. */
    public static final StringField BLOCK = SETTINGS_SCHEMA.addField(StringField.builder().name("block")
        .visibleIn(EditView.DETAIL).build());

    /** The ranges it carries its members' packets to, separated by blanks; none stored makes the netstack client. */
    public static final StringField REACHES = SETTINGS_SCHEMA.addField(StringField.builder().name("reaches")
        .visibleIn(EditView.DETAIL).build());

    /** The Docker volumes it keeps over its containers, by name; written as {@link #STATE}. */
    public static final StringMapField VOLUMES = SETTINGS_SCHEMA.addField(
        StringMapField.builder(NamedVolumeSettings.KEY).visibleIn(EditView.DETAIL).build());

    /**
     * What the client keeps of itself: the key that makes it one device of the VPN.
     *
     * AIDEV-NOTE: a volume, so a container made again (another list of ranges, image or limit) is the same device and
     * leaves no dead one behind. A client whose device the VPN removed meanwhile (a setup key's ephemeral devices go
     * after ten minutes offline) enrols again with the setup key it holds. The groups of a setup key are given at the
     * enrolment alone, so a way in whose group is new is made from nothing (VpnWayIns.keepOpen).
     */
    static final Map<String, String> STATE = Map.of("state", "/var/lib/netbird");

    /**
     * What runs before the client of a way in that carries its members, as measured: its own chain, first in the
     * forward hook, lets in what comes from the VPN (NetBird's rules decide on it), and of what leaves lets through
     * answers and the block's packets to the ranges, into the tunnel alone; those leave as the app's own address. A
     * rule that cannot be written ends it, so the app never runs open.
     */
    static final String CARRY = """
        set -e
        iptables -t mangle -N HOHENHEIM 2>/dev/null || iptables -t mangle -F HOHENHEIM
        iptables -t mangle -C FORWARD -j HOHENHEIM 2>/dev/null || iptables -t mangle -I FORWARD -j HOHENHEIM
        iptables -t mangle -A HOHENHEIM -i wt0 -j RETURN
        iptables -t mangle -A HOHENHEIM ! -o wt0 -j DROP
        iptables -t mangle -A HOHENHEIM -m conntrack --ctstate RELATED,ESTABLISHED -j RETURN
        for range in $HOHENHEIM_REACHES; do
            iptables -t mangle -A HOHENHEIM -s "$HOHENHEIM_BLOCK" -d "$range" -j RETURN
        done
        iptables -t mangle -A HOHENHEIM -j DROP
        iptables -t nat -C POSTROUTING -s "$HOHENHEIM_BLOCK" -o wt0 -j MASQUERADE 2>/dev/null \\
            || iptables -t nat -A POSTROUTING -s "$HOHENHEIM_BLOCK" -o wt0 -j MASQUERADE
        exec /usr/local/bin/netbird-entrypoint.sh
        """;

    @Override
    public @NonNull Identifier typeId() { return ID; }

    /** No older Hohenheim's named volume is owed a move; the one it keeps now goes with its delete with its data. */
    @Override
    public @NonNull NamedVolumes namedVolumes() { return NamedVolumes.NONE; }

    @Override
    public @NonNull String getDisplayName() { return "VPN way in"; }

    @Override
    public Icon getIcon() { return Icon.of("network-wired"); }

    @Override
    public BadgeColor color() { return ColorHue.TEAL; }

    @Override
    public Schema getSchema() { return SETTINGS_SCHEMA; }

    @Override
    public boolean tenantAuthored() { return false; }

    /** Written by {@link VpnWayIns} alone, inside its network's scope. */
    @Override
    public boolean generatedOnly() { return true; }

    @Override
    public @NonNull InstanceRuntime runtimeFor(@NonNull String serverName) {
        return DockerInstanceRuntime.onHost(serverName, Egress.OPEN);
    }

    @Override
    public @NonNull InstanceSpec specFor(int instanceId, @NonNull Map<String, Object> settings) {
        Map<String, String> env = new LinkedHashMap<>(EnvVars.toMap(
            settings.get(InstanceKindFields.ENVIRONMENT_VARIABLES)));
        env.put("NB_MANAGEMENT_URL", String.valueOf(settings.get(MANAGEMENT.getName())));
        env.put("NB_HOSTNAME", String.valueOf(settings.get(HOSTNAME.getName())));
        boolean carries = settings.get(REACHES.getName()) instanceof String reaches && !reaches.isBlank();
        if (carries) {
            env.put("NB_WG_KERNEL_DISABLED", "true");
            env.put("HOHENHEIM_BLOCK", String.valueOf(settings.get(BLOCK.getName())));
            env.put("HOHENHEIM_REACHES", String.valueOf(settings.get(REACHES.getName())));
        } else {
            env.put("NB_USE_NETSTACK_MODE", "true");
        }
        Map<String, String> volumes = new LinkedHashMap<>();
        NamedVolumeSettings.of(settings).forEach((name, path) -> volumes.put(
            ControllerScope.handle(ControllerScope.KIND_INSTANCE, instanceId) + "-vol-" + name, path));
        return ContainerSettings.spec(instanceId, IMAGE, settings, defaultFootprintMb(settings),
                ContainerHardening.STRICT)
            .env(env)
            .volumes(volumes)
            .entrypoint(carries ? List.of("/bin/sh", "-c", CARRY) : null)
            .build();
    }

    /** What a small client is booked at; a netstack client holds its tunnels in memory. */
    @Override
    public int defaultFootprintMb(@NonNull Map<String, Object> settings) {
        return 128;
    }

    @Override
    public @Nullable HostPreparation missingImageOn(@NonNull String serverName, @NonNull Map<String, Object> settings,
                                                    @Nullable Row runtimeImage) {
        return HostPreparation.dockerImage(serverName, IMAGE);
    }
}
