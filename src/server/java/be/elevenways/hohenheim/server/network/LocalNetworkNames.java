package be.elevenways.hohenheim.server.network;

import be.elevenways.hohenheim.instance.GuestNetworkMode;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.model.NetworkNameModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.ServerMain;
import be.elevenways.hohenheim.server.dns.DnsNames;
import be.elevenways.hohenheim.server.dns.DnsResponder;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.hohenheim.server.instance.GuestAddresses;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.server.proxy.SiteDispatcher;
import be.elevenways.hohenheim.server.runtime.GuestAddressSupport;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.http.HostPattern;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.xbill.DNS.AAAARecord;
import org.xbill.DNS.ARecord;
import org.xbill.DNS.DClass;
import org.xbill.DNS.Message;
import org.xbill.DNS.Name;
import org.xbill.DNS.Record;
import org.xbill.DNS.Section;
import org.xbill.DNS.TextParseException;
import org.xbill.DNS.Type;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * THE read of what a server's local network answers differently: every name of a site its server's proxy answers
 * (with the server's own address there), every app on it (as {@code <app>.local.<ending>}) and every name added by
 * hand, each with its reason; read by the network's page and by its listener alike.
 *
 * AIDEV-NOTE: the sites come from the route table of the proxy in THIS process ({@link SiteDispatcher#servedNamesOn}
 * at the server's address), so only the local machine's network has site names: an app on a linked server is served
 * by the proxy of the controller holding its row, which does not stand on that server's local network. A site matched
 * by a regular expression is no DNS name: left out, and said so ({@link Read#patternsLeftOut}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class LocalNetworkNames {

    private LocalNetworkNames() {
    }

    /** One name answered on the network, its address there, and why. */
    public sealed interface Answered permits SiteName, AppName, AddedName {

        /** @return the whole name, folded, without a trailing dot */
        @NonNull String name();

        /** @return the address it answers with there */
        @NonNull String address();

        /** @return whether it answers this whole name */
        default boolean answers(@NonNull String fqdn) {
            return this.name().equals(fqdn);
        }
    }

    /**
     * A name of a site the server's proxy answers.
     *
     * @param pattern   the wildcard it is, null for an exact name
     * @param worldGets what Hohenheim's own public zones answer for it, null when they hold no record of it
     */
    public record SiteName(@NonNull String name, @Nullable HostPattern pattern, int siteId, @NonNull String site,
                           @Nullable String worldGets, @NonNull String address) implements Answered {

        @Override
        public boolean answers(@NonNull String fqdn) {
            return this.pattern == null ? this.name.equals(fqdn) : this.pattern.matches(fqdn);
        }
    }

    /** An app on the network, by the name Hohenheim gives it there. */
    public record AppName(@NonNull String name, int appId, @NonNull String app, @NonNull String address)
        implements Answered {
    }

    /** A name added by hand. */
    public record AddedName(@NonNull String name, int rowId, @Nullable Instant at, @NonNull String address)
        implements Answered {
    }

    /**
     * An app on the network.
     *
     * @param address the address Hohenheim knows for it there, null for none
     * @param missing the {@code instance_overview} key saying why there is none, null when there is one or no reason
     */
    public record App(@NonNull Row row, @NonNull String name, @Nullable String address, @Nullable String missing) {
    }

    /**
     * What one read found.
     *
     * @param names every name, sites first, then apps, then added names; a wildcard after every exact name
     */
    public record Read(@NonNull Row network, @NonNull List<App> apps, @NonNull List<Answered> names,
                       boolean patternsLeftOut) {

        /** @return the name answered for this whole name: an exact one before a wildcard; null for none, or for an app
         *          whose address is not known */
        public @Nullable Answered answered(@NonNull String fqdn) {
            Answered pattern = null;
            for (Answered name : this.names) {
                if (name instanceof SiteName site && site.pattern() != null) {
                    if (pattern == null && site.answers(fqdn)) {
                        pattern = site;
                    }
                } else if (!name.address().isEmpty() && name.answers(fqdn)) {
                    return name;
                }
            }
            return pattern;
        }
    }

    /**
     * Reads a local network's names and apps.
     *
     * @param addresses whether the apps' guests are asked their addresses (a page, a listener); without it the read
     *                  names what is taken (a write's judgement) and asks no daemon
     */
    public static @NonNull Read read(@NonNull Row network, boolean addresses) {
        int serverId = network.get(LocalNetworkModel.SERVER_ID);
        Row server = Models.get(HostModel.class).findById(serverId);
        String own = network.get(LocalNetworkModel.ADDRESS);
        IpRanges.Range range = NetworkSubnets.rangeOf(network.get(LocalNetworkModel.RANGE));

        List<Row> guests = appsOf(serverId);
        Map<Integer, GuestAddresses.Reading> readings = addresses && server != null && !guests.isEmpty()
            ? GuestAddresses.ofAll(String.valueOf((Object) server.get(HostModel.NAME)), guests) : Map.of();
        List<App> apps = new ArrayList<>();
        for (Row guest : guests) {
            GuestAddresses.Reading reading = readings.get((Integer) guest.get(InstanceModel.ID));
            String address = reading == null ? null : addressIn(reading, range);
            apps.add(new App(guest, InstanceModel.nameOf(guest), address,
                address != null || reading == null ? null : reading.missing()));
        }

        List<Answered> names = new ArrayList<>();
        boolean patterns = false;
        if (server != null && own != null && LocalNetworks.onLocalMachine(server)) {
            ProxyServer proxy = ServerMain.getProxyServer();
            if (proxy != null) {
                SiteDispatcher.ServedNames served = proxy.getDispatcher().servedNamesOn(own);
                Set<Integer> elsewhere = sitesElsewhere(server, served.names());
                for (SiteDispatcher.ServedName site : served.names()) {
                    if (elsewhere.contains(site.siteId())) {
                        continue;
                    }
                    names.add(new SiteName(DnsNames.canonicalName(site.hostname()), site.pattern(), site.siteId(),
                        site.siteName(), site.pattern() == null ? worldGets(site.hostname()) : null, own));
                }
                patterns = served.patternsLeftOut();
            }
        }
        String ending = PrivateNames.ending();
        Map<String, Integer> labelled = new HashMap<>();
        Set<String> twice = new HashSet<>();
        for (App app : apps) {
            String label = OwnNetworks.labelOf(app.name());
            if (label != null && labelled.putIfAbsent(label, app.row().get(InstanceModel.ID)) != null) {
                twice.add(label);
            }
        }
        // A label two apps fold to names neither of them: never the first one's.
        for (App app : apps) {
            String label = OwnNetworks.labelOf(app.name());
            if (label != null && !twice.contains(label)) {
                names.add(new AppName(label + "." + PrivateNames.LOCAL + "." + ending,
                    app.row().get(InstanceModel.ID), app.name(), Objects.requireNonNullElse(app.address(), "")));
            }
        }
        for (Row added : Models.get(NetworkNameModel.class).findOfLocalNetworks(
                List.of((Integer) network.get(LocalNetworkModel.ID)))) {
            names.add(new AddedName(wholeOf(added.get(NetworkNameModel.NAME), ending), added.get(NetworkNameModel.ID),
                added.get(NetworkNameModel.CREATED_AT), String.valueOf((Object) added.get(NetworkNameModel.ADDRESS))));
        }
        return new Read(network, List.copyOf(apps), List.copyOf(names), patterns);
    }

    /** @return the apps of a server whose guests sit on its local network, as they are stored */
    public static @NonNull List<Row> appsOf(int serverId) {
        List<Row> guests = new ArrayList<>();
        for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.HOST_ID.eq(serverId)).all()) {
            if (GuestNetworkMode.of(InstanceModel.settingsOf(app)) == GuestNetworkMode.LOCAL_NETWORK) {
                guests.add(app);
            }
        }
        return guests;
    }

    /**
     * @return the sites among these whose app runs on another machine than the server: the proxy here forwards them,
     *         and the network reaches them better as the world does than through this server's address
     */
    private static @NonNull Set<Integer> sitesElsewhere(@NonNull Row server,
                                                        @NonNull List<SiteDispatcher.ServedName> served) {
        Set<Integer> siteIds = new HashSet<>();
        served.forEach(name -> siteIds.add(name.siteId()));
        if (siteIds.isEmpty()) {
            return Set.of();
        }
        Map<Integer, Integer> appOf = new HashMap<>();
        for (Row site : Models.get(SiteModel.class).find().where(SiteModel.ID.in(List.copyOf(siteIds))).all()) {
            if (site.get(SiteModel.INSTANCE_ID) instanceof Integer app) {
                appOf.put(site.get(SiteModel.ID), app);
            }
        }
        if (appOf.isEmpty()) {
            return Set.of();
        }
        Map<Integer, Integer> hostOf = new HashMap<>();
        for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(List.copyOf(
                new HashSet<>(appOf.values())))).all()) {
            if (app.get(InstanceModel.HOST_ID) instanceof Integer host) {
                hostOf.put(app.get(InstanceModel.ID), host);
            }
        }
        Map<Integer, Row> hosts = new HashMap<>();
        if (!hostOf.isEmpty()) {
            for (Row host : Models.get(HostModel.class).find().where(HostModel.ID.in(List.copyOf(
                    new HashSet<>(hostOf.values())))).all()) {
                hosts.put(host.get(HostModel.ID), host);
            }
        }
        Set<Integer> elsewhere = new HashSet<>();
        for (Map.Entry<Integer, Integer> site : appOf.entrySet()) {
            Row host = hosts.get(hostOf.get(site.getValue()));
            if (host == null || !OwnNetworkMachine.sameMachine(server, host)) {
                elsewhere.add(site.getKey());
            }
        }
        return elsewhere;
    }

    /** @return a name as typed made whole: a bare label under {@code local.<ending>}, a whole name as it is */
    public static @NonNull String wholeOf(@Nullable String typed, @NonNull String ending) {
        String name = DnsNames.canonicalName(Objects.requireNonNullElse(typed, ""));
        return name.contains(".") ? name : name + "." + PrivateNames.LOCAL + "." + ending;
    }

    /** @return the guest's address inside the range, else its first IPv4 address while the range is unread */
    private static @Nullable String addressIn(GuestAddresses.@NonNull Reading reading,
                                              IpRanges.@Nullable Range range) {
        for (GuestAddressSupport.GuestInterface nic : reading.interfaces()) {
            for (String address : nic.addresses()) {
                byte[] parsed = IpRanges.parseLiteral(address);
                if (range == null ? parsed != null && parsed.length == 4 && nic.primary() : range.matches(parsed)) {
                    return address;
                }
            }
        }
        return null;
    }

    /** @return what this server's own public zones answer for a name, its addresses joined; null when none holds it */
    static @Nullable String worldGets(@NonNull String hostname) {
        Name name;
        try {
            name = Name.fromString(DnsNames.canonicalName(hostname) + ".");
        } catch (TextParseException unreadable) {
            return null;
        }
        if (DnsZoneStore.INSTANCE.findZoneFor(name) == null) {
            return null;
        }
        List<String> found = new ArrayList<>();
        DnsResponder world = new DnsResponder(DnsZoneStore.INSTANCE);
        for (int type : new int[] {Type.A, Type.AAAA}) {
            Message answer = world.respond(Message.newQuery(Record.newRecord(name, type, DClass.IN)));
            if (answer == null) {
                continue;
            }
            for (Record record : answer.getSection(Section.ANSWER)) {
                if (record instanceof ARecord four) {
                    found.add(four.getAddress().getHostAddress());
                } else if (record instanceof AAAARecord six) {
                    found.add(IpRanges.format(six.getAddress().getAddress()));
                }
            }
        }
        return found.isEmpty() ? null : String.join(", ", found);
    }
}
