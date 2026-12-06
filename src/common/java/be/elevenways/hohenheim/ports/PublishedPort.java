package be.elevenways.hohenheim.ports;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.zenit.common.edit.JsonSchemaType;
import be.elevenways.zenit.common.orm.field.MapEntries;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.protoblast.common.util.BlastString;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One port a workload publishes on its host, as its kind settings' {@code published_ports} map declares it: the
 * port's name (its {@link PortPurpose}) to Docker's own {@code [bind:][host:]container[/protocol]} spelling.
 *
 * AIDEV-NOTE: a template declares {@code "game": "25565/tcp"} (no host port); putting it online writes the host port
 * the ledger claimed ({@code "30001:25565/tcp"}), so the number is fixed from creation, as a Pterodactyl allocation is.
 * An empty host part means the deploy claims a free one. The single {@code container_port} publication beside it is
 * the routing tier's port and is not one of these. A stack service lowers its compose ports onto this same map
 * ({@code StackSpec.PortSpec.published}); a bind part publishes on loopback ({@code 127.0.0.1}) or the whole host, the
 * two exposures a port publication expresses, and any other address is refused.
 *
 * AIDEV-NOTE: the container part may name an app variable instead of a number
 * ({@code "127.0.0.1::{{SERVER_PORT}}/tcp"}): the port the server listens on is then the answer to that question,
 * which the deploy's variables substitute
 * ({@code InstanceVariables.applyToSettings}) before anything is published, and the host port, chosen at put-online,
 * stays what an ask reads. An unresolved entry is never published ({@link #requireResolved}). Found 2026-11-30: an
 * imported server listening on its own server-port was asked on 25565 and read unhealthy.
 *
 * AIDEV-NOTE: an entry may be a RUN of ports, {@code first-last} (Docker's own spelling, {@code 49152-49407/udp} or
 * {@code 49152-49407:49152-49407/udp}): the same numbers outside and inside, so its host part is fixed from the start
 * and never moved, claimed in the ledger as ONE claim. At most {@link #RUN_CEILING} ports: measured on Daystrom
 * 2026-12-06, Docker starts two helper processes per published port (IPv4 and IPv6 docker-proxy), 512 of them and
 * about 700 MB of memory for 256 UDP ports, and needed 10 s to create and start such a container; an Incus NAT proxy
 * device takes the whole run as one kernel rule and costs nothing per port.
 *
 * @param name              the port's name, its purpose when the vocabulary knows it
 * @param hostPort          the host port, or null for one the ledger picks; a run's first port
 * @param containerPort     the port inside the workload; 0 while {@code containerVariable} names it; a run's first port
 * @param protocol          {@code tcp} or {@code udp}
 * @param loopback          whether only this host may reach it, instead of the whole world
 * AIDEV-NOTE: an entry may say who it lets in, {@code 18080:8080/tcp from local,10.47.0.2} ({@link PortFrom}): no
 * longer anyone who reaches the server, but its local network and these addresses. The firewall drops every other
 * source before the port reaches the workload (PortReach); a loopback entry, which only its server reaches, takes none.
 *
 * @param name              the port's name, its purpose when the vocabulary knows it
 * @param hostPort          the host port, or null for one the ledger picks; a run's first port
 * @param containerPort     the port inside the workload; 0 while {@code containerVariable} names it; a run's first port
 * @param protocol          {@code tcp} or {@code udp}
 * @param loopback          whether only this host may reach it, instead of the whole world
 * @param containerVariable the variable whose answer is the container port, null for a number
 * @param lastPort          the last port of a run, null for one port
 * @param from              who it lets in, null for anyone who reaches its server
 * @since  0.9.0
 */
public record PublishedPort(@NonNull String name, @Nullable Integer hostPort, int containerPort,
                            @NonNull String protocol, boolean loopback, @Nullable String containerVariable,
                            @Nullable Integer lastPort, @Nullable PortFrom from) {

    /** A port inside the workload given as a number. */
    public PublishedPort(@NonNull String name, @Nullable Integer hostPort, int containerPort,
                         @NonNull String protocol, boolean loopback) {
        this(name, hostPort, containerPort, protocol, loopback, null, null, null);
    }

    /** One port, its container part a number or a variable. */
    public PublishedPort(@NonNull String name, @Nullable Integer hostPort, int containerPort,
                         @NonNull String protocol, boolean loopback, @Nullable String containerVariable) {
        this(name, hostPort, containerPort, protocol, loopback, containerVariable, null, null);
    }

    /** A port or a run anyone who reaches its server may reach. */
    public PublishedPort(@NonNull String name, @Nullable Integer hostPort, int containerPort,
                         @NonNull String protocol, boolean loopback, @Nullable String containerVariable,
                         @Nullable Integer lastPort) {
        this(name, hostPort, containerPort, protocol, loopback, containerVariable, lastPort, null);
    }

    /** The most ports one run may hold (see the class note for the measurement behind it). */
    public static final int RUN_CEILING = 256;

    /** A container part naming a variable: {@code {{KEY}}}, KEY a variable key. */
    private static final Pattern VARIABLE = Pattern.compile("\\{\\{([A-Z][A-Z0-9_]*)}}");

    /** The bind address that publishes on loopback only. */
    public static final String LOOPBACK = "127.0.0.1";

    /** The kind settings key holding the map. */
    public static final String FIELD = "published_ports";

    /** The kind settings key naming the SRV service a game address publishes ({@code minecraft}). */
    public static final String SRV_SERVICE = "srv_service";

    public static final String TCP = "tcp";
    public static final String UDP = "udp";

    private static final PortMap<PublishedPort> MAP = new PortMap<>(FIELD, PublishedPort::parse, PublishedPort::name,
        PublishedPort::spec);

    /** @return whether the settings declare any published port, without judging their spelling */
    public static boolean declaredIn(@NonNull Map<String, Object> settings) {
        return settings.get(FIELD) instanceof Map<?, ?> map && !map.isEmpty();
    }

    /**
     * @return every published port the settings declare, in declaration order
     * @throws Violations naming the first entry that is not {@code [host:]container[/protocol]}
     */
    public static @NonNull List<PublishedPort> of(@NonNull Map<String, Object> settings) {
        return MAP.of(settings);
    }

    /**
     * @return the entry Docker's port spelling describes
     * @throws Violations when the spelling is not {@code [bind:][host:]container[/protocol]} with ports in 1-65535, or
     *         binds an address that is neither loopback nor the whole host, or is a run that moves its numbers or holds
     *         more than {@link #RUN_CEILING} ports
     */
    public static @NonNull PublishedPort parse(@NonNull String name, @NonNull String spec) {
        String text = spec.trim();
        int fromAt = text.indexOf(PortFrom.SEPARATOR.trim());
        PortFrom from = null;
        if (fromAt >= 0) {
            from = PortFrom.parse(MAP.path(), name, text.substring(fromAt + PortFrom.SEPARATOR.trim().length()));
            text = text.substring(0, fromAt).trim();
        }
        PublishedPort port = parsePort(name, spec, text);
        if (from != null && port.loopback) {
            throw Violations.ofField(MAP.path(), spec, HohenheimMicrocopy.VIOLATIONS.of("port_from_loopback")
                .withArg("name", name));
        }
        return from == null ? port : port.withFrom(from);
    }

    /** @return the entry Docker's own spelling, {@code text}, describes */
    private static @NonNull PublishedPort parsePort(@NonNull String name, @NonNull String spec, @NonNull String text) {
        String protocol = TCP;
        int slash = text.indexOf('/');
        if (slash >= 0) {
            protocol = BlastString.lower(text.substring(slash + 1).trim());
            text = text.substring(0, slash).trim();
        }
        String hostText = null;
        boolean loopback = false;
        int colon = text.lastIndexOf(':');
        if (colon >= 0) {
            String front = text.substring(0, colon).trim();
            text = text.substring(colon + 1).trim();
            int bindColon = front.lastIndexOf(':');
            hostText = bindColon >= 0 ? front.substring(bindColon + 1).trim() : front;
            if (bindColon >= 0) {
                loopback = loopbackBind(name, front.substring(0, bindColon).trim());
            }
        }
        if (!TCP.equals(protocol) && !UDP.equals(protocol)) {
            throw invalid(name, spec);
        }
        if (text.indexOf('-') > 0) {
            return run(name.trim(), spec, hostText, text, protocol, loopback);
        }
        Integer host = hostText == null || hostText.isEmpty() ? null : port(name, spec, hostText);
        Matcher variable = VARIABLE.matcher(text);
        if (variable.matches()) {
            return new PublishedPort(name.trim(), host, 0, protocol, loopback, variable.group(1));
        }
        return new PublishedPort(name.trim(), host, port(name, spec, text), protocol, loopback);
    }

    /**
     * @return the run {@code inside} spells, its host part the same numbers (or its first port alone); a run of one
     *         port ({@code 5-5}) is that one port, its host part read as a single port's
     * @throws Violations {@code port_run_moved} for a host part naming other numbers, {@code port_run_too_long} past
     *         the ceiling
     */
    private static @NonNull PublishedPort run(@NonNull String name, @NonNull String spec, @Nullable String hostText,
                                              @NonNull String inside, @NonNull String protocol, boolean loopback) {
        int[] ports = range(name, spec, inside);
        int[] outside = null;
        if (hostText != null && !hostText.isEmpty()) {
            outside = hostText.indexOf('-') > 0 ? range(name, spec, hostText)
                : new int[] {port(name, spec, hostText), port(name, spec, hostText)};
        }
        boolean single = ports[0] == ports[1];
        boolean kept = outside == null || (single ? outside[0] == outside[1]
            : outside[0] == ports[0] && (outside[1] == ports[1] || outside[1] == outside[0]));
        if (!kept) {
            throw Violations.ofField(MAP.path(), spec, HohenheimMicrocopy.VIOLATIONS.of("port_run_moved")
                .withArg("name", name).withArg("spec", spec));
        }
        if (single) {
            return new PublishedPort(name, outside == null ? null : outside[0], ports[0], protocol, loopback);
        }
        int count = ports[1] - ports[0] + 1;
        if (count > RUN_CEILING) {
            throw Violations.ofField(MAP.path(), spec, HohenheimMicrocopy.VIOLATIONS.of("port_run_too_long")
                .withArg("name", name).withArg("count", count).withArg("ceiling", RUN_CEILING));
        }
        return new PublishedPort(name, ports[0], ports[0], protocol, loopback, null, ports[1]);
    }

    /** @return the first and last port {@code text} ({@code first-last}, first not above last) spells */
    private static int @NonNull [] range(@NonNull String name, @NonNull String spec, @NonNull String text) {
        int dash = text.indexOf('-');
        if (dash <= 0) {
            throw invalid(name, spec);
        }
        int first = port(name, spec, text.substring(0, dash).trim());
        int last = port(name, spec, text.substring(dash + 1).trim());
        if (last < first) {
            throw invalid(name, spec);
        }
        return new int[] {first, last};
    }

    /**
     * Refuses two entries of one app that reach the same port inside it over the same protocol: the daemon keeps one
     * binding per port inside, so the other would be lost and the app fail at its start.
     *
     * AIDEV-NOTE: an entry whose container part is still a variable is not judged here; its number is known only once
     * the deploy substitutes it, and the deploy's own publication meets the same daemon.
     *
     * @throws Violations {@code port_container_overlap} naming both entries and the first port they share
     */
    public static void requireApart(@NonNull List<PublishedPort> ports) {
        for (int index = 0; index < ports.size(); index++) {
            PublishedPort one = ports.get(index);
            for (PublishedPort other : ports.subList(index + 1, ports.size())) {
                if (one.containerVariable != null || other.containerVariable != null
                        || !one.protocol.equals(other.protocol)) {
                    continue;
                }
                if (one.containerPort <= other.lastContainerPort() && other.containerPort <= one.lastContainerPort()) {
                    throw Violations.ofField(MAP.path(), other.spec(),
                        HohenheimMicrocopy.VIOLATIONS.of("port_container_overlap").withArg("name", one.name)
                            .withArg("other", other.name)
                            .withArg("port", Math.max(one.containerPort, other.containerPort))
                            .withArg("protocol", BlastString.upper(one.protocol)));
                }
            }
        }
    }

    /** @return the last port inside the workload this entry reaches: its run's last, or its one port */
    private int lastContainerPort() {
        return this.lastPort != null ? this.lastPort : this.containerPort;
    }

    /** @return whether this entry is a run of ports rather than one */
    public boolean isRun() {
        return this.lastPort != null;
    }

    /** @return the container part as it is spelled: its number, its run, or the {@code {{KEY}}} naming its variable */
    public @NonNull String containerText() {
        if (this.lastPort != null) {
            return this.containerPort + "-" + this.lastPort;
        }
        return this.containerVariable == null ? String.valueOf(this.containerPort)
            : "{{" + this.containerVariable + "}}";
    }

    /**
     * @return this entry, its container port a number
     * @throws Violations {@code port_variable_unanswered} when it names a variable nothing substituted, so it is
     *         never published on a port nobody chose
     */
    public @NonNull PublishedPort requireResolved() {
        if (this.containerVariable == null) {
            return this;
        }
        throw Violations.ofField(MAP.path(), this.spec(), HohenheimMicrocopy.VIOLATIONS.of("port_variable_unanswered")
            .withArg("name", this.name).withArg("variable", this.containerVariable));
    }

    /** @return the purpose this port's name declares */
    public @NonNull PortPurpose purpose() {
        return PortPurpose.forName(this.name);
    }

    /** @return the value stored under its name: Docker's spelling, then whom it lets in when not anyone */
    public @NonNull String spec() {
        String host = this.hostPort == null ? null : this.lastPort != null ? this.hostPort + "-" + this.lastPort
            : String.valueOf(this.hostPort);
        String published = (host == null ? "" : host + ":") + this.containerText() + "/" + this.protocol;
        String docker = this.loopback ? LOOPBACK + ":" + (host == null ? ":" : "") + published : published;
        return this.from == null ? docker : docker + PortFrom.SEPARATOR + this.from.spec();
    }

    /** @return this entry published on {@code port} of its host; a run keeps its own numbers */
    public @NonNull PublishedPort withHostPort(int port) {
        if (this.lastPort != null) {
            return this;
        }
        return new PublishedPort(this.name, port, this.containerPort, this.protocol, this.loopback,
            this.containerVariable, null, this.from);
    }

    /** @return this entry on a host port the ledger picks when its deploy claims it; a run keeps its own numbers */
    public @NonNull PublishedPort withoutHostPort() {
        if (this.lastPort != null) {
            return this;
        }
        return new PublishedPort(this.name, null, this.containerPort, this.protocol, this.loopback,
            this.containerVariable, null, this.from);
    }

    /** @return this entry letting in {@code who}, null for anyone who reaches its server */
    public @NonNull PublishedPort withFrom(@Nullable PortFrom who) {
        return new PublishedPort(this.name, this.hostPort, this.containerPort, this.protocol, this.loopback,
            this.containerVariable, this.lastPort, who);
    }

    /** @return the settings map value for these entries, keyed by name */
    public static @NonNull Map<String, String> toSettings(@NonNull List<PublishedPort> ports) {
        return MAP.toSettings(ports);
    }

    /**
     * @return the typed entries a JSON caller writes the map in, each joined into Docker's spelling and judged by
     *     {@link #parse} as a typed spelling is
     */
    public static @NonNull MapEntries entries() {
        return MAP.entries(MapEntries.keyedBy("name", HohenheimMicrocopy.HELP.of("port_entry_name"))
                .member("container_port", JsonSchemaType.INTEGER, HohenheimMicrocopy.HELP.of("port_entry_container"))
                .member("container_variable", JsonSchemaType.STRING,
                    HohenheimMicrocopy.HELP.of("port_entry_container_variable"))
                .member("protocol", List.of(TCP, UDP), HohenheimMicrocopy.HELP.of("port_entry_protocol"))
                .member("host_port", JsonSchemaType.INTEGER, HohenheimMicrocopy.HELP.of("port_entry_host"))
                .member("loopback", JsonSchemaType.BOOLEAN, HohenheimMicrocopy.HELP.of("port_entry_loopback"))
                .member("last_port", JsonSchemaType.INTEGER, HohenheimMicrocopy.HELP.of("port_entry_last"))
                .member("from", JsonSchemaType.STRING, HohenheimMicrocopy.HELP.of("port_entry_from")),
            values -> {
                String host = PortMap.wholeNumber(values.get("host_port"));
                String last = PortMap.wholeNumber(values.get("last_port"));
                String container = values.get("container_variable") instanceof String key && !key.isBlank()
                    ? "{{" + key.strip() + "}}"
                    : Objects.requireNonNullElse(PortMap.wholeNumber(values.get("container_port")), "");
                if (last != null) {
                    // A run: the host part, when given, spells the same count of ports from its own first.
                    String first = container;
                    container = first + "-" + last;
                    Long start = RawValues.parsedLong(first);
                    Long hostStart = RawValues.parsedLong(host);
                    Long end = RawValues.parsedLong(last);
                    host = host == null || start == null || hostStart == null || end == null ? host
                        : host + "-" + (hostStart + end - start);
                }
                String protocol = values.get("protocol") == null ? TCP : String.valueOf(values.get("protocol"));
                String published = (host == null ? "" : host + ":") + container + "/" + protocol;
                boolean loopback = Boolean.TRUE.equals(values.get("loopback"));
                String docker = loopback ? LOOPBACK + ":" + (host == null ? ":" : "") + published : published;
                return values.get("from") instanceof String who && !who.isBlank()
                    ? docker + PortFrom.SEPARATOR + who.strip() : docker;
            });
    }

    /**
     * @return whether the bind address publishes on loopback only
     * @throws Violations when it is neither loopback nor the whole host
     */
    private static boolean loopbackBind(@NonNull String name, @NonNull String bind) {
        String address = bind.startsWith("[") && bind.endsWith("]") ? bind.substring(1, bind.length() - 1) : bind;
        if (address.isEmpty() || "0.0.0.0".equals(address) || "::".equals(address)) {
            return false;
        }
        if (LOOPBACK.equals(address) || "localhost".equals(address)) {
            return true;
        }
        throw Violations.ofField(MAP.path(), bind, HohenheimMicrocopy.VIOLATIONS.of("port_bind_unsupported")
            .withArg("name", name).withArg("address", bind));
    }

    private static int port(@NonNull String name, @NonNull String spec, @NonNull String text) {
        try {
            int port = Integer.parseInt(text);
            if (port >= 1 && port <= 65535) {
                return port;
            }
        } catch (NumberFormatException ignored) {
            // refused below with the entry named
        }
        throw invalid(name, spec);
    }

    private static @NonNull Violations invalid(@NonNull String name, @NonNull String spec) {
        return Violations.ofField(MAP.path(), spec, HohenheimMicrocopy.VIOLATIONS.of("port_spec_invalid")
            .withArg("name", name).withArg("spec", spec));
    }
}
