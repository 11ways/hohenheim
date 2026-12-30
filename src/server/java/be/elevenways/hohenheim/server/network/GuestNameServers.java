package be.elevenways.hohenheim.server.network;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.GuestNameServerChoice;
import be.elevenways.hohenheim.instance.GuestNetworkMode;
import be.elevenways.hohenheim.model.GuestNameServerModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.runtime.GuestCardRefused;
import be.elevenways.hohenheim.server.runtime.GuestNameServerSupport;
import be.elevenways.hohenheim.server.runtime.GuestResolver;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.cache.Cache;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationTold;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.xbill.DNS.DClass;
import org.xbill.DNS.Message;
import org.xbill.DNS.Name;
import org.xbill.DNS.Rcode;
import org.xbill.DNS.Record;
import org.xbill.DNS.SimpleResolver;
import org.xbill.DNS.Type;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * THE read of where the apps on a server's local network ask for names (board FO162 screen 1, the column "Asks for
 * names at"), read from inside each guest through its driver ({@link GuestNameServerSupport}) and held in memory, and
 * the one writer of a guest's name server.
 *
 * AIDEV-NOTE: a guest's read writes nothing: each guest's read is held {@link #READ_STANDS} in a bounded cache, a view
 * reads at most {@link #MOST_READ_PER_VIEW} guests within {@link #VIEW_READS_WITHIN} (each read, its daemon's state, a
 * virtual machine's agent probe and its files' calls included, ending by what is left of that bound), and one guest
 * failing for one cause is logged once, never per view. That bound covers those reads ONLY: the questions whether an
 * address answers ({@link #answers}, each within the forwarding timeout), the network's own read
 * (LocalNetworks.readOnDemand) and the guests' addresses (GuestAddresses.ofAll, up to three seconds per running app)
 * come on top of it. The one write a view of the page may make is its network's own read, which an imported guest's
 * name server choice makes too, where its create, its deploy or the import's step judges it ({@link #localNetworkOf}).
 * Only the operator's Set it to writes a row here (GuestNameServerModel), keeping where the guest asked before. Nothing
 * here runs by the clock. Whether anything answers names at an address is ONE question from this machine
 * ({@link #answers}), asked only of this server's own address or one on a network it manages (its local network, its
 * networks of one's own); any other address is not checked from here, so no question leaves for a resolver of the
 * world, and a linked server's guests are read, never asked about.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class GuestNameServers {

    /** How long a read of a guest is held: older, its network's page reads the guest again. */
    public static final Duration READ_STANDS = Duration.ofMinutes(5);

    /** The most guests one view of the page reads; the others say they were not read yet. */
    public static final int MOST_READ_PER_VIEW = 24;

    /** How long one view of the page goes on starting reads of guests: the bound their daemon and file calls end by. */
    public static final Duration VIEW_READS_WITHIN = Duration.ofSeconds(8);

    /** The most addresses of one guest asked whether they answer. */
    private static final int MOST_ASKED = 3;

    /** The most guests held, and the most failures remembered as logged. */
    private static final int MOST_HELD = 2048;

    /** Each guest's read by its app's id (protoblast's Cache reads its clock from {@code Now}). */
    private static final Cache<Integer, Reading> READS = new Cache<>(MOST_HELD, READ_STANDS.toMillis());

    /** The (guest, cause) pairs already logged. */
    private static final Cache<String, Boolean> LOGGED = new Cache<>(MOST_HELD, 0);

    /** The driver a test gives every guest in place of its kind's own, null for none. */
    private static volatile @Nullable GuestNameServerSupport testDriver;

    private GuestNameServers() {
    }

    /** Gives every guest this driver in place of its kind's own, for a journey; null puts the real ones back. */
    public static void overrideForTest(@Nullable GuestNameServerSupport driver) {
        testDriver = driver;
    }

    /**
     * One app's read, as its cell says it.
     *
     * @param asks   the addresses its guest asks, in order
     * @param silent whether nothing answered names at any of them; null when they were not all checked from here
     */
    public record Reading(@NonNull GuestResolver resolver, @NonNull List<String> asks, @Nullable Boolean silent) {

        public Reading {
            asks = List.copyOf(asks);
        }
    }

    /** Holds a guest's read for {@link #READ_STANDS}, as a view of its page does. */
    public static void hold(int instanceId, @NonNull Reading reading) {
        READS.set(instanceId, reading);
    }

    /**
     * The held reads of these apps, each guest not held read first, as far as the bounds of one view allow.
     *
     * @param apps the apps on the network, all of its server
     * @return each app's read by its id; an app not read in this view has none
     */
    public static @NonNull Map<Integer, Reading> readAll(@NonNull Row network, @NonNull List<Row> apps) {
        Row server = serverOf(network);
        Checked checked = server == null ? null : Checked.of(network, server);
        Now.Deadline within = Now.deadline(VIEW_READS_WITHIN);
        int read = 0;
        Map<String, Object> drivers = new HashMap<>();
        Map<Integer, Reading> readings = new HashMap<>();
        for (Row app : apps) {
            Integer id = app.get(InstanceModel.ID);
            Reading held = READS.get(id);
            if (held == null && server != null && read < MOST_READ_PER_VIEW && !within.passed()) {
                read++;
                held = read(network, server, app, supportOf(app, server, drivers), checked, within);
                hold(id, held);
            }
            if (held != null) {
                readings.put(id, held);
            }
        }
        return readings;
    }

    /**
     * Writes the server's address on its local network into the app's guest as its name server, keeping where the
     * guest asked before on the app's row, then reads it again.
     *
     * AIDEV-NOTE: the row is written BEFORE the guest, so a refused row (a list of addresses past its column) leaves the
     * guest as it was; a guest write that fails then puts the row back as it was before. A write that took whose read
     * after it failed keeps the row (the guest asks the server now) and tells the operator the guest is set but unread.
     *
     * @return the read after it, {@link GuestResolver#UNREAD} when the guest was set but could not be read back
     * @throws Violations in words when names are not answered there, the app is no guest on it, its files cannot be
     *         read, or its resolver is one its operator changes by hand; nothing was written then
     */
    public static @NonNull Reading set(@NonNull Row network, @NonNull Row app) {
        Row server = serverOf(network);
        String address = network.get(LocalNetworkModel.ADDRESS);
        String serverName = server == null ? "" : String.valueOf((Object) server.get(HostModel.NAME));
        String appName = InstanceModel.nameOf(app);
        if (server == null || address == null || !Boolean.TRUE.equals(network.get(LocalNetworkModel.NAMES_ON))
                || !LocalNetworks.onLocalMachine(server)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("guest_name_server_not_on")
                .withArg("server", serverName));
        }
        Integer appId = app.get(InstanceModel.ID);
        if (!Objects.equals(app.get(InstanceModel.HOST_ID), server.get(HostModel.ID))
                || LocalNetworkNames.appsOf((Integer) server.get(HostModel.ID)).stream()
                    .noneMatch(on -> Objects.equals(on.get(InstanceModel.ID), appId))) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("guest_name_server_no_app")
                .withArg("app", appName));
        }
        GuestNameServerSupport support = supportOf(app, server, new HashMap<>());
        GuestNameServerSupport.NameServer before;
        try {
            before = support == null ? null : support.nameServer(handleOf(app));
        } catch (Exception unread) {
            logOnce(app, unread);
            before = null;
        }
        if (before == null || before.resolver() == GuestResolver.UNREAD) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("guest_name_server_unread")
                .withArg("app", appName));
        }
        if (!before.resolver().written()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("guest_name_server_by_hand")
                .withArg("app", appName).withArg("address", address));
        }
        Kept was = keepBefore(appId, address, before, appName);
        GuestNameServerSupport.NameServer after;
        try {
            after = support.setNameServer(handleOf(app), address);
        } catch (GuestNameServerSupport.WrittenUnread unread) {
            READS.remove(appId);
            Blast.log("LOCAL NETWORK: the name server of", appName, "was set, but not read back:", unread.getMessage());
            OperationTold.tell(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_set_unread").withArg("app", appName)
                .withArg("address", address));
            return new Reading(GuestResolver.UNREAD, List.of(), null);
        } catch (Exception failed) {
            putBack(appId, was);
            Blast.log("LOCAL NETWORK: the name server of", appName, "could not be set:", failed.getMessage());
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("guest_name_server_failed")
                .withArg("app", appName).withArg("output", GuestCardRefused.reasonOf(failed)));
        }
        Reading reading = readingOf(after, network, server, Checked.of(network, server));
        hold(appId, reading);
        return reading;
    }

    /** An app's row as it stood before a Set it to wrote it. */
    private record Kept(@NonNull String setTo, @Nullable String askedBefore, @NonNull String resolverBefore,
                        @Nullable Instant setAt) {
    }

    /**
     * Keeps what the guest asked before on the app's row; a guest still asking what an earlier Set it to wrote keeps
     * that one's before.
     *
     * @return the row as it stood before, null for none
     * @throws Violations in words when where it asked before is longer than its column keeps
     */
    private static @Nullable Kept keepBefore(int appId, @NonNull String address,
                                             GuestNameServerSupport.@NonNull NameServer before,
                                             @NonNull String appName) {
        GuestNameServerModel model = Models.get(GuestNameServerModel.class);
        Row held = model.find().noCache().where(GuestNameServerModel.INSTANCE_ID.eq(appId)).first();
        Kept was = held == null ? null : new Kept(held.get(GuestNameServerModel.SET_TO),
            held.get(GuestNameServerModel.ASKED_BEFORE), held.get(GuestNameServerModel.RESOLVER_BEFORE),
            held.get(GuestNameServerModel.SET_AT));
        boolean earlier = held != null && !before.asks().isEmpty()
            && before.asks().getFirst().equals(held.get(GuestNameServerModel.SET_TO));
        Row row = held != null ? held : model.createEmptyRow();
        row.set(GuestNameServerModel.INSTANCE_ID, appId);
        row.set(GuestNameServerModel.SET_TO, address);
        if (!earlier) {
            String asked = before.asks().isEmpty() ? null : String.join(", ", before.asks());
            if (asked != null && asked.length() > GuestNameServerModel.ASKED_BEFORE_LONGEST) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("guest_name_server_asked_too_many")
                    .withArg("app", appName).withArg("count", before.asks().size()));
            }
            row.set(GuestNameServerModel.ASKED_BEFORE, asked);
            row.set(GuestNameServerModel.RESOLVER_BEFORE, before.resolver().key());
        }
        row.set(GuestNameServerModel.SET_AT, Now.instant());
        model.save(row);
        return was;
    }

    /** Puts an app's row back as it stood before a Set it to whose guest write failed: removed when it had none. */
    private static void putBack(int appId, @Nullable Kept was) {
        GuestNameServerModel model = Models.get(GuestNameServerModel.class);
        if (was == null) {
            model.find().where(GuestNameServerModel.INSTANCE_ID.eq(appId)).delete();
            return;
        }
        model.find().where(GuestNameServerModel.INSTANCE_ID.eq(appId))
            .assign(GuestNameServerModel.SET_TO, was.setTo())
            .assign(GuestNameServerModel.ASKED_BEFORE, was.askedBefore())
            .assign(GuestNameServerModel.RESOLVER_BEFORE, was.resolverBefore())
            .assign(GuestNameServerModel.SET_AT, was.setAt())
            .updateAll();
    }

    /**
     * Tells the caller of a write taking names away from this network (names switched off, the network gone) each
     * app whose guest an operator set to ask this server, and still asks it as far as its held read says, with where
     * it asked before. Nothing is refused and nothing in a guest changes.
     *
     * AIDEV-NOTE: a warning beside the write, never part of it: a failure here is logged and said as a line of its own,
     * and the switch-off or the removal goes on.
     */
    static void tellStillAsking(@NonNull Row network) {
        try {
            tellEachStillAsking(network);
        } catch (RuntimeException failed) {
            Blast.log("LOCAL NETWORK: the guests still asking network", network.get(LocalNetworkModel.ID),
                "for names could not be read:", failed.getMessage());
            OperationTold.tell(HohenheimMicrocopy.LOCAL_NETWORK.of("ln_still_asks_unread"));
        }
    }

    private static void tellEachStillAsking(@NonNull Row network) {
        Integer serverId = network.get(LocalNetworkModel.SERVER_ID);
        String address = network.get(LocalNetworkModel.ADDRESS);
        if (serverId == null) {
            return;
        }
        Map<Integer, Row> apps = new HashMap<>();
        for (Row app : LocalNetworkNames.appsOf(serverId)) {
            apps.put(app.get(InstanceModel.ID), app);
        }
        Row server = Models.get(HostModel.class).findById(serverId);
        String serverName = server == null ? "" : String.valueOf((Object) server.get(HostModel.NAME));
        for (Row row : Models.get(GuestNameServerModel.class).findOfApps(apps.keySet())) {
            String setTo = row.get(GuestNameServerModel.SET_TO);
            Integer appId = row.get(GuestNameServerModel.INSTANCE_ID);
            Reading now = READS.get(appId);
            if (address != null && !address.equals(setTo)
                    || now != null && (now.asks().isEmpty() || !now.asks().getFirst().equals(setTo))) {
                continue;
            }
            String before = row.get(GuestNameServerModel.ASKED_BEFORE);
            Microcopy line = HohenheimMicrocopy.LOCAL_NETWORK.of(before == null ? "ln_still_asks_none_before"
                    : "ln_still_asks").withArg("app", InstanceModel.nameOf(apps.get(appId)))
                .withArg("server", serverName).withArg("address", setTo);
            OperationTold.tell(before == null ? line : line.withArg("before", before));
        }
    }

    /**
     * Reads one guest within {@code within}, a guest whose files cannot be read as {@link GuestResolver#UNREAD}.
     *
     * @param support the driver of its kind, null for a kind that reads no guest
     */
    private static @NonNull Reading read(@NonNull Row network, @NonNull Row server, @NonNull Row app,
                                         @Nullable GuestNameServerSupport support, @Nullable Checked checked,
                                         Now.@NonNull Deadline within) {
        GuestNameServerSupport.NameServer found;
        try {
            found = support == null ? new GuestNameServerSupport.NameServer(GuestResolver.UNREAD, List.of())
                : support.nameServer(handleOf(app), within);
        } catch (Exception unread) {
            logOnce(app, unread);
            found = new GuestNameServerSupport.NameServer(GuestResolver.UNREAD, List.of());
        }
        return readingOf(found, network, server, checked);
    }

    private static @NonNull Reading readingOf(GuestNameServerSupport.@NonNull NameServer found, @NonNull Row network,
                                              @NonNull Row server, @Nullable Checked checked) {
        return new Reading(found.resolver(), found.asks(), checked == null ? null
            : silentOf(network, server, found.asks(), checked));
    }

    /** Logs a guest that cannot be read once per cause. */
    private static void logOnce(@NonNull Row app, @NonNull Exception cause) {
        String key = app.get(InstanceModel.ID) + "|" + cause.getClass().getName() + "|" + cause.getMessage();
        if (!LOGGED.has(key)) {
            LOGGED.set(key, Boolean.TRUE);
            Blast.log("LOCAL NETWORK: where", InstanceModel.nameOf(app), "asks for names cannot be read:",
                cause.getMessage());
        }
    }

    /**
     * The addresses this machine may ask whether they answer names: this server's own on the network, and those on
     * the networks it manages.
     */
    private record Checked(byte @Nullable [] own, @NonNull List<IpRanges.Range> ranges) {

        static @NonNull Checked of(@NonNull Row network, @NonNull Row server) {
            List<IpRanges.Range> ranges = new ArrayList<>();
            IpRanges.Range local = NetworkSubnets.rangeOf(network.get(LocalNetworkModel.RANGE));
            if (local != null) {
                ranges.add(local);
            }
            for (Row own : Models.get(NetworkModel.class).findOnServers(List.of((Integer) server.get(HostModel.ID)))) {
                IpRanges.Range block = NetworkSubnets.rangeOf(own.get(NetworkModel.SUBNET));
                if (block != null) {
                    ranges.add(block);
                }
            }
            return new Checked(IpRanges.parseLiteral(network.get(LocalNetworkModel.ADDRESS)), ranges);
        }

        boolean covers(byte @NonNull [] address) {
            return this.own != null && Arrays.equals(this.own, address) || IpRanges.matchesAny(this.ranges, address);
        }
    }

    /**
     * @return whether nothing answers names at any of these addresses, asked from this machine; false when one is
     *         this server's own address on a network answering names, or one answers; null when not every one could be
     *         asked from here (none, a server that runs elsewhere, an address outside what it manages)
     */
    private static @Nullable Boolean silentOf(@NonNull Row network, @NonNull Row server, @NonNull List<String> asks,
                                              @NonNull Checked checked) {
        if (asks.isEmpty() || !LocalNetworks.onLocalMachine(server)) {
            return null;
        }
        String own = network.get(LocalNetworkModel.ADDRESS);
        boolean on = Boolean.TRUE.equals(network.get(LocalNetworkModel.NAMES_ON));
        boolean unchecked = false;
        int asked = 0;
        for (String address : asks) {
            if (on && address.equals(own)) {
                return false;
            }
            byte[] parsed = IpRanges.parseLiteral(address);
            if (parsed == null || !checked.covers(parsed) || asked++ >= MOST_ASKED) {
                unchecked = true;
            } else if (answers(address)) {
                return false;
            }
        }
        return unchecked ? null : true;
    }

    /**
     * One bounded question to an address: whether a name server answers there (the root's name servers, recursion
     * asked), within the forwarding timeout, on the port name servers are asked on.
     *
     * @return true for an answer with no error or with no such name
     */
    public static boolean answers(@NonNull String address) {
        byte[] parsed = IpRanges.parseLiteral(address);
        if (parsed == null) {
            return false;
        }
        try {
            SimpleResolver resolver = new SimpleResolver(IpRanges.format(parsed));
            resolver.setPort(LocalNetworkListener.resolverPort());
            resolver.setTimeout(LocalNetworkListener.timeoutPerServer());
            Message answer = resolver.send(Message.newQuery(Record.newRecord(Name.root, Type.NS, DClass.IN)));
            int rcode = answer.getHeader().getRcode();
            return rcode == Rcode.NOERROR || rcode == Rcode.NXDOMAIN;
        } catch (Exception silent) {
            return false;
        }
    }

    /**
     * @param server the server an imported machine is placed on
     * @return whether nothing answers names at any of the addresses, each asked once from this machine; false when the
     *         server runs elsewhere or one of them is outside what it manages, as it is not checked from here
     */
    public static boolean noneAnswers(@NonNull Row server, @NonNull List<String> addresses) {
        Row network = localNetworkOf(server);
        if (network == null) {
            return false;
        }
        return Boolean.TRUE.equals(silentOf(network, server, addresses, Checked.of(network, server)));
    }

    /**
     * The address an imported machine's chosen name server is on its server now (board FO162 screen 5), judged as
     * its create judges it.
     *
     * @param server the server it is placed on, null for none yet
     * @return null for {@link GuestNameServerChoice#LEAVE}
     * @throws Violations in words on its setting when the server cannot give that choice now
     */
    public static @Nullable String chosenFor(@Nullable Row server, @NonNull Map<String, ?> settings) {
        GuestNameServerChoice choice = GuestNameServerChoice.of(settings);
        if (!choice.writes()) {
            return null;
        }
        String address = offered(choice, server, settings);
        if (address == null) {
            String serverName = server == null ? "" : String.valueOf((Object) server.get(HostModel.NAME));
            throw Violations.ofField(InstanceModel.SETTINGS.getName() + "." + GuestNameServerChoice.SETTING,
                choice.token(), HohenheimMicrocopy.VIOLATIONS.of(choice == GuestNameServerChoice.SERVER
                    ? "name_server_choice_server_off" : "name_server_choice_router_unread")
                    .withArg("server", serverName));
        }
        return address;
    }

    /**
     * The address a choice that writes gives an imported machine with these settings on its server now: THE rule the
     * create judges a choice by ({@link #chosenFor}) and the import's step offers its cards by.
     *
     * @param server the server it is placed on, null for none yet
     * @return null where that server cannot give it: no names answered there for this guest, or no router known
     */
    public static @Nullable String offered(@NonNull GuestNameServerChoice choice, @Nullable Row server,
                                           @NonNull Map<String, ?> settings) {
        Row network = server == null ? null : localNetworkOf(server);
        return switch (choice) {
            case SERVER -> network != null && Boolean.TRUE.equals(network.get(LocalNetworkModel.NAMES_ON))
                && GuestNetworkMode.of(settings) == GuestNetworkMode.LOCAL_NETWORK
                ? network.get(LocalNetworkModel.ADDRESS) : null;
            case ROUTER -> network == null ? null : network.get(LocalNetworkModel.GATEWAY);
            case LEAVE -> null;
        };
    }

    /**
     * THE read of a server's local network an imported guest's name server is judged by: its row, read from the server
     * when the stored read is absent or older than {@link LocalNetworks#READ_STANDS}, as its page reads it.
     *
     * AIDEV-NOTE: until 2026-12-16 only the network's page read it while its names were off, so an assistant's
     * {@code name_server: router} on Gobelijn was refused as an unknown router until a person opened that page.
     *
     * @return null for a server without a local network
     */
    private static @Nullable Row localNetworkOf(@NonNull Row server) {
        Row network = Models.get(LocalNetworkModel.class).findOfServer((Integer) server.get(HostModel.ID));
        return network == null ? null : LocalNetworks.readOnDemand(network, LocalNetworks.READ_STANDS);
    }

    /**
     * {@link #chosenFor} of an app read for its deploy, which refuses nothing: a choice its server cannot give now
     * writes nothing.
     *
     * @return null for an app that chose to leave it, or whose server cannot give its choice now
     */
    public static @Nullable String chosenOrNone(int instanceId, @NonNull Map<String, ?> settings) {
        if (!GuestNameServerChoice.of(settings).writes()) {
            return null;
        }
        Row app = Models.get(InstanceModel.class).findById(instanceId);
        Integer serverId = app == null ? null : app.get(InstanceModel.HOST_ID);
        try {
            return chosenFor(serverId == null ? null : Models.get(HostModel.class).findById(serverId), settings);
        } catch (Violations unavailable) {
            return null;
        }
    }

    /**
     * @return what an app's cell says: the server's name where it asks the server answering names here, else the
     *         addresses (and whether they answer, or that they are not checked from here), or why there are none
     */
    public static @NonNull Microcopy wordsOf(@Nullable Reading reading, @NonNull Row network,
                                             @NonNull String serverName) {
        if (reading == null) {
            return HohenheimMicrocopy.LOCAL_NETWORK.of("ln_guest_not_read_yet");
        }
        Microcopy byHand = switch (reading.resolver()) {
            case DHCP_CLIENT -> HohenheimMicrocopy.LOCAL_NETWORK.of("ln_guest_by_hand_dhcp");
            case OTHER -> HohenheimMicrocopy.LOCAL_NETWORK.of("ln_guest_by_hand_other");
            case RESOLVED, FILE, UNREAD -> null;
        };
        boolean told = byHand != null && !asksServer(reading, network);
        Microcopy said = switch (reading.resolver()) {
            case UNREAD -> HohenheimMicrocopy.LOCAL_NETWORK.of("ln_guest_unread");
            case RESOLVED, FILE, DHCP_CLIENT, OTHER -> askedWords(reading, network, serverName, told);
        };
        if (told) {
            said = HohenheimMicrocopy.LOCAL_NETWORK.of("ln_guest_then").withArg("first", said).withArg("then", byHand);
        }
        return said;
    }

    /** @return whether the guest asks this network's server, which answers names on it */
    public static boolean asksServer(@NonNull Reading reading, @NonNull Row network) {
        String own = network.get(LocalNetworkModel.ADDRESS);
        return own != null && Boolean.TRUE.equals(network.get(LocalNetworkModel.NAMES_ON))
            && !reading.asks().isEmpty() && reading.asks().getFirst().equals(own);
    }

    /** @return whether the cell offers to set it to the server: names on here, a resolver Hohenheim writes */
    public static boolean offersSet(@Nullable Reading reading, @NonNull Row network) {
        return reading != null && reading.resolver().written() && !asksServer(reading, network)
            && Boolean.TRUE.equals(network.get(LocalNetworkModel.NAMES_ON))
            && network.get(LocalNetworkModel.ADDRESS) != null;
    }

    /**
     * @param followed whether a sentence follows in the cell, so a bare name or address becomes a sentence of its own
     */
    private static @NonNull Microcopy askedWords(@NonNull Reading reading, @NonNull Row network,
                                                 @NonNull String serverName, boolean followed) {
        boolean server = asksServer(reading, network);
        Microcopy servers = server ? Microcopy.literal(serverName)
            : reading.asks().isEmpty() ? null : Microcopy.literal(String.join(", ", reading.asks()));
        if (servers == null) {
            return HohenheimMicrocopy.LOCAL_NETWORK.of(reading.resolver() == GuestResolver.RESOLVED
                ? "ln_guest_from_network" : "ln_guest_nobody");
        }
        if (Boolean.TRUE.equals(reading.silent())) {
            return HohenheimMicrocopy.LOCAL_NETWORK.of("ln_guest_silent").withArg("servers", servers);
        }
        if (!server && reading.silent() == null) {
            return HohenheimMicrocopy.LOCAL_NETWORK.of("ln_guest_unchecked").withArg("servers", servers);
        }
        return followed ? HohenheimMicrocopy.LOCAL_NETWORK.of("ln_guest_answers").withArg("servers", servers)
            : servers;
    }

    /** @return the driver capability of an app's kind on its server, null for a kind that reads no guest */
    private static @Nullable GuestNameServerSupport supportOf(@NonNull Row app, @NonNull Row server,
                                                              @NonNull Map<String, Object> drivers) {
        GuestNameServerSupport given = testDriver;
        if (given != null) {
            return given;
        }
        InstanceKindHandler handler = InstanceKinds.handlerOf(app);
        if (handler == null) {
            return null;
        }
        try {
            Object driver = drivers.computeIfAbsent(String.valueOf((Object) app.get(InstanceModel.KIND)),
                kind -> handler.runtimeFor(String.valueOf((Object) server.get(HostModel.NAME))));
            return driver instanceof GuestNameServerSupport support ? support : null;
        } catch (RuntimeException unreachable) {
            logOnce(app, unreachable);
            return null;
        }
    }

    private static @NonNull String handleOf(@NonNull Row app) {
        return ControllerScope.handle(ControllerScope.KIND_INSTANCE, app.get(InstanceModel.ID));
    }

    private static @Nullable Row serverOf(@NonNull Row network) {
        Integer serverId = network.get(LocalNetworkModel.SERVER_ID);
        return serverId == null ? null : Models.get(HostModel.class).findById(serverId);
    }
}
