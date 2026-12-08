package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.security.IpLiterals;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.net.IpRanges;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * THE address block of every Docker network Hohenheim creates: the lowest free block of
 * {@code hohenheim.networks.prefix_length} inside {@code hohenheim.networks.address_range}, past every block a Docker
 * network on that host uses and every route that host has.
 *
 * AIDEV-NOTE: Docker's own pools hold 31 networks (172.17-172.31 as /16s, then 192.168/16 as sixteen /20s), and
 * every app takes one plus one per database link, so a host refused its next deploy with "all predefined address
 * pools have been fully subnetted" at about thirty (Robbedoes, 2026-11-25). Asking for a small block ourselves lifts
 * that ceiling without any daemon setting. Networks that exist keep whatever Docker gave them.
 *
 * AIDEV-NOTE: the host's routes are skipped because Docker checks an explicitly asked block against its own networks
 * only, never against the host's routes: a block that shadows a LAN or VPN route cuts the host off from it.
 *
 * AIDEV-NOTE: two creates at once may pick the same block. Docker refuses the second ("Pool overlaps with other one
 * on this address space"); the loser re-reads the host and takes the next block, which also covers two controllers
 * sharing one daemon. IPv4 only: every network Hohenheim creates says {@code EnableIPv6: false}.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class NetworkSubnets {

    /** How often one create re-reads the host after Docker refused a block another create took first. */
    static final int ATTEMPTS = 8;

    /** The host kernel's IPv4 route table: a header line, then one route per line. */
    static final String ROUTE_TABLE = "cat /proc/net/route";

    private NetworkSubnets() {
    }

    /**
     * How the declared range divides on one host.
     *
     * @param range  the declared range
     * @param prefix the declared block size
     * @param first  the lowest free block, null when none is left
     * @param free   how many blocks are free
     * @param total  how many blocks the range holds
     */
    public record Room(IpRanges.@NonNull Range range, int prefix, IpRanges.@Nullable Range first, int free,
                       int total) {

        /** @return the range as {@code address/prefix} */
        public @NonNull String rangeText() {
            return IpLiterals.cidr(this.range);
        }
    }

    /** The declared range on a host has no free block left for another network; its message is diagnostics. */
    public static final class NoFreeNetworkException extends IOException {

        NoFreeNetworkException(@NonNull String message) {
            super(message);
        }
    }

    /**
     * Create a bridge network on the lowest free block of the declared range.
     *
     * @param host the shell of the host the daemon runs on, whose routes the block must not overlap
     * @return the new network's id
     * @throws IOException when the range has no free block left (in words, naming the setting that widens it), the
     *                     host's routes cannot be read, or the daemon refuses
     */
    public static @NonNull String create(@NonNull DockerClient docker, @NonNull HostShell host, @NonNull String name,
                                         @NonNull Map<String, String> labels, boolean internal) throws IOException {
        DockerClient.ApiException lastOverlap = null;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            Room room = roomOn(docker, host);
            IpRanges.Range block = room.first();
            if (block == null) {
                throw new NoFreeNetworkException("REFUSED to create network '" + name + "': all " + room.total()
                    + " networks of /" + room.prefix() + " in " + room.rangeText() + " on this host are taken by"
                    + " its Docker networks or overlap its routes. Widen "
                    + HohenheimSettings.Networks.ADDRESS_RANGE.getPath() + " (or remove networks nothing uses) to make"
                    + " room.");
            }
            try {
                return docker.createNetwork(name, labels, IpLiterals.cidr(block), gatewayOf(block), false, internal);
            } catch (DockerClient.ApiException refused) {
                if (!overlapRefusal(refused)) {
                    throw refused;
                }
                lastOverlap = refused;
            }
        }
        throw new IOException("REFUSED to create network '" + name + "': " + ATTEMPTS + " free networks in a row were"
            + " taken by another network before this one could be made; try again", lastOverlap);
    }

    /**
     * Read how the declared range divides on one host now.
     *
     * @throws IOException when the declared range or size cannot be used, the daemon cannot list its networks or the
     *                     host's routes cannot be read
     */
    public static @NonNull Room roomOn(@NonNull DockerClient docker, @NonNull HostShell host) throws IOException {
        List<IpRanges.Range> taken = new ArrayList<>();
        for (Used used : usedOn(docker, null, host)) {
            taken.add(used.range());
        }
        String text = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.ADDRESS_RANGE);
        int prefix = HohenheimSettings.positiveOrDefault(HohenheimSettings.Networks.PREFIX_LENGTH);
        String problem = HohenheimSettings.Networks.problemWith(text, prefix);
        IpRanges.Range range = AccessRuleModel.parseNetwork(text);
        if (problem != null || range == null) {
            throw new IOException("REFUSED to choose a network block: " + problem);
        }
        return roomIn(range, prefix, taken);
    }

    /**
     * One block in use on a host, and what uses it.
     *
     * @param what the user of the block, in the reader's words
     */
    public record Used(IpRanges.@NonNull Range range, @NonNull Microcopy what) {
    }

    /**
     * THE read of the blocks a host uses, which a new network of either kind never overlaps: its Docker networks
     * (when it runs Docker), its Incus networks (when it runs Incus, a stopped bridge's included) and its routes, the
     * local network's and a VPN's among them, the default route left out.
     *
     * @throws IOException when the daemon cannot list its networks or the host's routes cannot be read: a block chosen
     *                     blind could cut the host off a network
     */
    public static @NonNull List<Used> usedOn(@Nullable DockerClient docker, @Nullable IncusClient incus,
                                             @NonNull HostShell host) throws IOException {
        List<Used> used = new ArrayList<>();
        if (docker != null) {
            for (Object network : docker.listNetworks()) {
                String name = network instanceof Map<?, ?> map ? String.valueOf(map.get("Name")) : "";
                for (IpRanges.Range subnet : subnetsOf(List.of(network))) {
                    used.add(new Used(subnet, HohenheimMicrocopy.VIOLATIONS.of("block_used_by_docker")
                        .withArg("name", name)));
                }
            }
        }
        if (incus != null) {
            for (Map<String, Object> network : incus.networks()) {
                IpRanges.Range block = network.get("config") instanceof Map<?, ?> config
                    && config.get("ipv4.address") instanceof String address ? AccessRuleModel.parseNetwork(address) : null;
                if (block != null && block.network().length == 4) {
                    used.add(new Used(block, HohenheimMicrocopy.VIOLATIONS.of("block_used_by_incus")
                        .withArg("name", String.valueOf(network.get("name")))));
                }
            }
        }
        HostShell.Result read = host.run(ROUTE_TABLE);
        if (!read.ok()) {
            throw new IOException("REFUSED to choose a network block: the host's routes could not be read ("
                + read.text().trim() + ")");
        }
        for (Route route : parseRoutes(read.text())) {
            used.add(new Used(route.range(), HohenheimMicrocopy.VIOLATIONS.of("block_used_by_route")
                .withArg("device", route.device())));
        }
        return used;
    }

    /** @return whether fewer networks than {@code hohenheim.networks.free_warning} are free; 0 never warns */
    public static boolean runningOut(int free) {
        Integer warning = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.FREE_WARNING);
        return free < (warning != null ? warning : HohenheimSettings.Networks.FREE_WARNING.getDefaultValue());
    }

    /** @return how {@code range} divides into blocks of {@code prefix} once every taken block is skipped */
    public static @NonNull Room roomIn(IpRanges.@NonNull Range range, int prefix, @NonNull List<IpRanges.Range> taken) {
        int total = 1 << (prefix - range.prefixLength());
        int base = toInt(range.network()) & mask(range.prefixLength());
        int step = 1 << (32 - prefix);
        IpRanges.Range first = null;
        int free = 0;
        for (int i = 0; i < total; i++) {
            IpRanges.Range block = new IpRanges.Range(toBytes(base + i * step), prefix);
            if (taken.stream().noneMatch(other -> overlaps(block, other))) {
                free++;
                if (first == null) {
                    first = block;
                }
            }
        }
        return new Room(range, prefix, first, free, total);
    }

    /** @return every IPv4 subnet the listed Docker networks use */
    public static @NonNull List<IpRanges.Range> subnetsOf(@NonNull List<Object> networks) {
        List<IpRanges.Range> subnets = new ArrayList<>();
        for (Object network : networks) {
            Object ipam = network instanceof Map<?, ?> map ? map.get("IPAM") : null;
            Object configs = ipam instanceof Map<?, ?> map ? map.get("Config") : null;
            if (!(configs instanceof List<?> list)) {
                continue;
            }
            for (Object config : list) {
                IpRanges.Range subnet = config instanceof Map<?, ?> entry
                    && entry.get("Subnet") instanceof String text ? AccessRuleModel.parseNetwork(text) : null;
                if (subnet != null && subnet.network().length == 4) {
                    subnets.add(subnet);
                }
            }
        }
        return subnets;
    }

    /** One route of a host: where it leads, and the device it leaves by. */
    record Route(IpRanges.@NonNull Range range, @NonNull String device) {
    }

    /** @return the routes of a {@code /proc/net/route} listing, whose addresses are little-endian hex */
    static @NonNull List<Route> parseRoutes(@NonNull String table) {
        List<Route> routes = new ArrayList<>();
        for (String line : table.split("\n")) {
            String[] fields = line.trim().split("\\s+");
            if (fields.length < 8 || fields[0].toLowerCase(Locale.ROOT).equals("iface")) {
                continue;
            }
            int destination;
            int netmask;
            try {
                destination = Integer.reverseBytes(Integer.parseUnsignedInt(fields[1], 16));
                netmask = Integer.reverseBytes(Integer.parseUnsignedInt(fields[7], 16));
            } catch (NumberFormatException unreadable) {
                continue;
            }
            int prefix = Integer.bitCount(netmask);
            if (prefix > 0) {
                routes.add(new Route(new IpRanges.Range(toBytes(destination & netmask), prefix), fields[0]));
            }
        }
        return routes;
    }

    /**
     * THE read of a server's local network: the blocks its routes reach directly (no gateway) by one device, the
     * device its default route leaves by unless one is named; single-address routes are left out.
     *
     * AIDEV-NOTE: a guest on the local network names its parent (the host bridge it is plugged into), whose blocks
     * are its local network; an app hidden behind its server is reached through the server's own, the default route's.
     *
     * @param device the device whose blocks are read, null for the default route's
     * @return each block as {@code address/prefix}, empty when the device reaches none
     * @throws IOException when the server's routes cannot be read
     */
    public static @NonNull List<String> localNetworks(@NonNull HostShell host, @Nullable String device)
            throws IOException {
        HostShell.Result read = host.run(ROUTE_TABLE);
        if (!read.ok()) {
            throw new IOException("the server's routes could not be read (" + read.text().trim() + ")");
        }
        return localNetworksOf(read.text(), device);
    }

    /** @return {@link #localNetworks}' answer for a {@code /proc/net/route} listing */
    public static @NonNull List<String> localNetworksOf(@NonNull String table, @Nullable String device) {
        String wanted = device;
        List<String[]> lines = new ArrayList<>();
        for (String line : table.split("\n")) {
            String[] fields = line.trim().split("\\s+");
            if (fields.length >= 8 && !fields[0].toLowerCase(Locale.ROOT).equals("iface")) {
                lines.add(fields);
                if (wanted == null && "00000000".equals(fields[1]) && "00000000".equals(fields[7])) {
                    wanted = fields[0];
                }
            }
        }
        List<String> blocks = new ArrayList<>();
        for (String[] fields : lines) {
            if (!fields[0].equals(wanted) || !"00000000".equals(fields[2])) {
                continue;
            }
            for (Route route : parseRoutes(String.join(" ", fields))) {
                String block = IpLiterals.cidr(route.range());
                if (route.range().prefixLength() < 32 && !blocks.contains(block)) {
                    blocks.add(block);
                }
            }
        }
        return blocks;
    }

    /** The host's IPv4 addresses, one line per address: {@code 2: enp5s0 inet 10.47.1.99/16 ...}. */
    static final String ADDRESS_TABLE = "ip -4 -o addr show";

    /** The line between the route table and the address table in the one read of {@link #readLocalNetwork}. */
    private static final String TABLES_APART = "--hohenheim-addresses--";

    /**
     * One read of a server's local network through one device.
     *
     * @param range   the block the device reaches directly, {@code 10.47.0.0/16}
     * @param address the server's own address in it
     * @param gateway the default route's gateway when it leaves by this device, else null
     */
    public record LocalNetworkRead(@NonNull String range, @NonNull String address, @Nullable String gateway) {
    }

    /**
     * Reads the block a device reaches directly ({@link #localNetworksOf}, the first one), the server's own address in
     * it and the default gateway it leaves by, in one shell call.
     *
     * @param device the device to read, the {@code lan_parent}
     * @throws IOException when the host does not answer, or the device reaches no block or holds no address in it
     */
    public static @NonNull LocalNetworkRead readLocalNetwork(@NonNull HostShell host, @NonNull String device)
            throws IOException {
        HostShell.Result read = host.run(ROUTE_TABLE + " && echo '" + TABLES_APART + "' && " + ADDRESS_TABLE);
        if (!read.ok()) {
            throw new IOException("the server's routes and addresses could not be read (" + read.text().trim() + ")");
        }
        return localNetworkOf(read.text(), device);
    }

    /** @return {@link #readLocalNetwork}'s answer for its shell text */
    static @NonNull LocalNetworkRead localNetworkOf(@NonNull String text, @NonNull String device) throws IOException {
        int apart = text.indexOf(TABLES_APART);
        String routes = apart < 0 ? text : text.substring(0, apart);
        String addresses = apart < 0 ? "" : text.substring(apart + TABLES_APART.length());
        List<String> blocks = localNetworksOf(routes, device);
        if (blocks.isEmpty()) {
            throw new IOException(device + " reaches no block directly");
        }
        String range = blocks.getFirst();
        IpRanges.Range block = rangeOf(range);
        String address = null;
        for (String line : addresses.split("\n")) {
            String[] fields = line.trim().split("\\s+");
            if (fields.length < 4 || !fields[1].equals(device) || !"inet".equals(fields[2])) {
                continue;
            }
            String own = fields[3].contains("/") ? fields[3].substring(0, fields[3].indexOf('/')) : fields[3];
            if (block != null && block.matches(IpRanges.parseLiteral(own))) {
                address = own;
                break;
            }
        }
        if (address == null) {
            throw new IOException(device + " holds no address in " + range);
        }
        String gateway = null;
        for (String line : routes.split("\n")) {
            String[] fields = line.trim().split("\\s+");
            if (fields.length >= 8 && fields[0].equals(device) && "00000000".equals(fields[1])
                    && "00000000".equals(fields[7]) && !"00000000".equals(fields[2])) {
                try {
                    gateway = IpRanges.format(toBytes(Integer.reverseBytes(Integer.parseUnsignedInt(fields[2], 16))));
                } catch (NumberFormatException unreadable) {
                    gateway = null;
                }
                break;
            }
        }
        return new LocalNetworkRead(range, address, gateway);
    }

    /** @return a block written {@code address/prefix} as a range, null when it is none */
    public static IpRanges.@Nullable Range rangeOf(@Nullable String block) {
        if (block == null || !block.contains("/")) {
            return null;
        }
        int slash = block.indexOf('/');
        try {
            return IpRanges.Range.of(block.substring(0, slash).trim(), Integer.parseInt(block.substring(slash + 1)
                .trim()));
        } catch (IllegalArgumentException unreadable) {
            return null;
        }
    }

    /** @return whether a Docker refusal says the block overlaps a network another create made first */
    private static boolean overlapRefusal(DockerClient.@NonNull ApiException refused) {
        String message = String.valueOf(refused.getMessage()).toLowerCase(Locale.ROOT);
        return message.contains("overlap");
    }

    private static boolean overlaps(IpRanges.@NonNull Range one, IpRanges.@NonNull Range other) {
        return one.matches(other.network()) || other.matches(one.network());
    }

    /** @return the block's first host address, which Docker gives the bridge */
    private static @NonNull String gatewayOf(IpRanges.@NonNull Range block) {
        return addressAt(block, 1);
    }

    /** @return the address {@code offset} past the block's network address */
    public static @NonNull String addressAt(IpRanges.@NonNull Range block, int offset) {
        return IpRanges.format(toBytes(toInt(block.network()) + offset));
    }

    /** @return how far an IPv4 address lies past the block's network address, or -1 when it lies outside the block */
    public static int offsetIn(IpRanges.@NonNull Range block, @NonNull String address) {
        byte[] parsed = IpRanges.parseLiteral(address);
        if (parsed == null || parsed.length != 4 || !block.matches(parsed)) {
            return -1;
        }
        return toInt(parsed) - toInt(block.network());
    }

    private static int mask(int prefix) {
        return prefix == 0 ? 0 : -1 << (32 - prefix);
    }

    private static int toInt(byte @NonNull [] address) {
        return ByteBuffer.wrap(address).getInt();
    }

    private static byte @NonNull [] toBytes(int address) {
        return ByteBuffer.allocate(4).putInt(address).array();
    }
}
