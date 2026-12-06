package be.elevenways.hohenheim.server.vpn;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.instance.InstanceKindFields;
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
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The instance kind of a network's way in: a NetBird client in its own netstack that the VPN's devices reach the
 * network's block through, at the block's way-in address, made and removed by its network alone ({@link VpnWayIns}).
 *
 * AIDEV-NOTE: measured on Daystrom 2026-12-06 (NetBird 0.84.1): the client in netstack mode ({@code
 * NB_USE_NETSTACK_MODE}) routes a network's range and masquerades it with every capability dropped and no tun
 * device, so it runs under {@link ContainerHardening#STRICT} and needs no hardening exception. Its own way out is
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

    /** The VPN's management address the client signs in at. */
    public static final StringField MANAGEMENT = SETTINGS_SCHEMA.addField(StringField.builder()
        .name("management_url").build());

    /** The name the client gives itself in the VPN. */
    public static final StringField HOSTNAME = SETTINGS_SCHEMA.addField(StringField.builder().name("hostname").build());

    @Override
    public @NonNull Identifier typeId() { return ID; }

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
        env.put("NB_USE_NETSTACK_MODE", "true");
        return ContainerSettings.spec(instanceId, IMAGE, settings, defaultFootprintMb(settings),
                ContainerHardening.STRICT)
            .env(env)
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
