package be.elevenways.hohenheim.ports;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.zenit.common.edit.JsonSchemaType;
import be.elevenways.zenit.common.orm.field.MapEntries;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * One port of a workload on the local network that its list lets something reach, as its kind settings'
 * {@code listed_ports} map declares it: the port's name to {@code <port>[-<last>][/<protocol>][ from <sources>]}.
 *
 * AIDEV-NOTE: such a workload is reached on its own address on the local network, never through its server, so an
 * entry names no server port: it only says who may reach which of its ports. The list counts only while its switch
 * {@link #ONLY_LISTED} is on; switched off, everything on the local network reaches every port, as it always did.
 *
 * @param name     the entry's name
 * @param port     the port of the workload; a run's first
 * @param lastPort the last port of a run, null for one port
 * @param protocol {@code tcp} or {@code udp}
 * @param from     who may reach it, null for anyone who reaches the workload
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record ListedPort(@NonNull String name, int port, @Nullable Integer lastPort, @NonNull String protocol,
                         @Nullable PortFrom from) {

    /** The kind settings key holding the map. */
    public static final String FIELD = "listed_ports";

    /** The kind settings key of the switch that makes the list the only way in. */
    public static final String ONLY_LISTED = "only_listed";

    private static final PortMap<ListedPort> MAP = new PortMap<>(FIELD, ListedPort::parse, ListedPort::name,
        ListedPort::spec);

    /**
     * @return every entry the settings declare, in declaration order
     * @throws Violations naming the first entry that is not {@code <port>[/protocol][ from <sources>]}
     */
    public static @NonNull List<ListedPort> of(@NonNull Map<String, Object> settings) {
        return MAP.of(settings);
    }

    /** @return whether the settings switch the list on: only what is listed reaches the workload */
    public static boolean onlyListed(@NonNull Map<String, Object> settings) {
        return Boolean.TRUE.equals(settings.get(ONLY_LISTED));
    }

    /**
     * @return the entry {@code spec} spells
     * @throws Violations {@code listed_port_invalid} for a spelling of no port or a port outside 1-65535
     */
    public static @NonNull ListedPort parse(@NonNull String name, @NonNull String spec) {
        String text = spec.trim();
        int fromAt = text.indexOf(PortFrom.SEPARATOR.trim());
        PortFrom from = fromAt < 0 ? null : PortFrom.parse(MAP.path(), name,
            text.substring(fromAt + PortFrom.SEPARATOR.trim().length()));
        String ports = (fromAt < 0 ? text : text.substring(0, fromAt)).trim();
        String protocol = PublishedPort.TCP;
        int slash = ports.indexOf('/');
        if (slash >= 0) {
            protocol = BlastString.lower(ports.substring(slash + 1).trim());
            ports = ports.substring(0, slash).trim();
        }
        if (!PublishedPort.TCP.equals(protocol) && !PublishedPort.UDP.equals(protocol)) {
            throw invalid(name, spec);
        }
        int dash = ports.indexOf('-');
        int first = number(name, spec, dash > 0 ? ports.substring(0, dash) : ports);
        Integer last = dash > 0 ? number(name, spec, ports.substring(dash + 1)) : null;
        if (last != null && last < first) {
            throw invalid(name, spec);
        }
        return new ListedPort(name.trim(), first, last == null || last == first ? null : last, protocol, from);
    }

    /** @return the value stored under its name */
    public @NonNull String spec() {
        return this.portText() + "/" + this.protocol + (this.from == null ? "" : PortFrom.SEPARATOR + this.from.spec());
    }

    /** @return its port, or its run as {@code first-last} */
    public @NonNull String portText() {
        return this.lastPort == null ? String.valueOf(this.port) : this.port + "-" + this.lastPort;
    }

    /** @return the settings map value for these entries, keyed by name */
    public static @NonNull Map<String, String> toSettings(@NonNull List<ListedPort> ports) {
        return MAP.toSettings(ports);
    }

    /** @return the typed entries a JSON caller writes the map in, joined into the spelling {@link #parse} judges */
    public static @NonNull MapEntries entries() {
        return MAP.entries(MapEntries.keyedBy("name", HohenheimMicrocopy.HELP.of("port_entry_name"))
                .member("port", JsonSchemaType.INTEGER, HohenheimMicrocopy.HELP.of("listed_entry_port"))
                .member("last_port", JsonSchemaType.INTEGER, HohenheimMicrocopy.HELP.of("port_entry_last"))
                .member("protocol", List.of(PublishedPort.TCP, PublishedPort.UDP),
                    HohenheimMicrocopy.HELP.of("port_entry_protocol"))
                .member("from", JsonSchemaType.STRING, HohenheimMicrocopy.HELP.of("port_entry_from")),
            values -> {
                String port = Objects.requireNonNullElse(PortMap.wholeNumber(values.get("port")), "");
                String last = PortMap.wholeNumber(values.get("last_port"));
                String protocol = values.get("protocol") == null ? PublishedPort.TCP
                    : String.valueOf(values.get("protocol"));
                String from = values.get("from") == null ? "" : String.valueOf(values.get("from")).strip();
                return port + (last == null ? "" : "-" + last) + "/" + protocol
                    + (from.isEmpty() ? "" : PortFrom.SEPARATOR + from);
            });
    }

    private static int number(@NonNull String name, @NonNull String spec, @NonNull String text) {
        try {
            int number = Integer.parseInt(text.trim());
            if (number >= 1 && number <= 65535) {
                return number;
            }
        } catch (NumberFormatException ignored) {
            // refused below with the entry named
        }
        throw invalid(name, spec);
    }

    private static @NonNull Violations invalid(@NonNull String name, @NonNull String spec) {
        return Violations.ofField(MAP.path(), spec, HohenheimMicrocopy.VIOLATIONS.of("listed_port_invalid")
            .withArg("name", name).withArg("spec", spec));
    }
}
