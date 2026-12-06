package be.elevenways.hohenheim.server.outside;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.ports.SinglePortStreamSettings;
import be.elevenways.hohenheim.ports.StreamPort;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.SiteOutageModel;
import be.elevenways.hohenheim.model.WatchedThingModel;
import be.elevenways.hohenheim.server.dns.DnsNames;
import be.elevenways.hohenheim.server.network.PrivateNames;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.peer.KeptRow;
import be.elevenways.zenit.server.peer.PeerRecords;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * What a round asks: every exact address of every enabled site (whatever serves it), each public TCP port of every
 * enabled stream site and every enabled watched thing, of this server from its own tables and of the servers it
 * manages from what it keeps of them.
 *
 * AIDEV-NOTE: a fixed number of reads whatever the number of sites, addresses and things: six for this server's own
 * (sites, addresses, apps, hosts, things, the open rows holding the last reports), five for every managed server
 * together (core PeerRecords reads one kind of every server at once). A pattern (*.example.be) is not asked; a
 * stream's ports are read from the site rows already read, a UDP-only port not asked (a connect proves nothing).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class CheckTargets {

    private CheckTargets() {
    }

    /** @return this server's own targets, named after it */
    public static @NonNull List<CheckTarget> here(@NonNull String server) {
        List<Row> sites = Models.get(SiteModel.class).find().where(SiteModel.ENABLED.eq(true)).all();
        List<Integer> siteIds = new ArrayList<>();
        for (Row site : sites) {
            siteIds.add(site.get(SiteModel.ID));
        }
        List<Row> domains = siteIds.isEmpty() ? List.of() : Models.get(SiteDomainModel.class).find()
            .where(SiteDomainModel.SITE_ID.in(siteIds))
            .where(SiteDomainModel.MATCH_TYPE.eq(SiteDomainModel.MATCH_EXACT)).all();
        List<Row> apps = appsOf(sites, ids -> Models.get(InstanceModel.class).find()
            .where(InstanceModel.ID.in(ids)).all());
        List<String> addresses = addressesOf(Models.get(HostModel.class).find().all());
        Map<String, Instant> reported = new HashMap<>();
        for (Row open : Models.get(SiteOutageModel.class).find().noCache()
                .where(SiteOutageModel.WATCHED_THING_ID.isNotNull())
                .where(SiteOutageModel.OPEN_KEY.isNotNull()).all()) {
            UUID thing = open.get(SiteOutageModel.WATCHED_THING_ID);
            Instant at = open.get(SiteOutageModel.REPORTED_AT);
            if (thing != null && at != null) {
                reported.put(CheckTarget.thingKey(thing), at);
            }
        }
        List<CheckTarget> targets = new ArrayList<>(addresses(server, addresses, sites, domains, apps));
        targets.addAll(ports(server, addresses, sites));
        for (Row thing : Models.get(WatchedThingModel.class).find().where(WatchedThingModel.ENABLED.eq(true)).all()) {
            CheckTarget target = thing(server, addresses, thing, true);
            if (target != null) {
                targets.add(target.reportedAt() == null && reported.containsKey(target.key())
                    ? withReport(target, reported.get(target.key())) : target);
            }
        }
        return targets;
    }

    /**
     * @param names each managed server's name, by its key (its linked-server id)
     * @return the targets of the servers this one manages, as it keeps them; a thing only its owner asks included
     */
    public static @NonNull Map<String, List<CheckTarget>> ofPeers(@NonNull Map<String, String> names) {
        Map<String, List<CheckTarget>> byPeer = new HashMap<>();
        if (names.isEmpty()) {
            return byPeer;
        }
        Map<String, List<Row>> sites = byPeer(Models.get(SiteModel.class));
        Map<String, List<Row>> domains = byPeer(Models.get(SiteDomainModel.class));
        Map<String, List<Row>> apps = byPeer(Models.get(InstanceModel.class));
        Map<String, List<Row>> hosts = byPeer(Models.get(HostModel.class));
        Map<String, List<Row>> things = byPeer(Models.get(WatchedThingModel.class));
        for (Map.Entry<String, String> peer : names.entrySet()) {
            String key = peer.getKey();
            String server = peer.getValue();
            List<String> addresses = addressesOf(hosts.getOrDefault(key, List.of()));
            List<Row> enabled = new ArrayList<>();
            for (Row site : sites.getOrDefault(key, List.of())) {
                if (Boolean.TRUE.equals(site.get(SiteModel.ENABLED)) && site.get(SiteModel.DELETED_AT) == null) {
                    enabled.add(site);
                }
            }
            List<Row> exact = new ArrayList<>();
            for (Row domain : domains.getOrDefault(key, List.of())) {
                if (SiteDomainModel.MATCH_EXACT.equals(domain.get(SiteDomainModel.MATCH_TYPE))) {
                    exact.add(domain);
                }
            }
            List<CheckTarget> targets = new ArrayList<>(addresses(server, addresses, enabled, exact,
                apps.getOrDefault(key, List.of())));
            targets.addAll(ports(server, addresses, enabled));
            for (Row thing : things.getOrDefault(key, List.of())) {
                CheckTarget target = Boolean.FALSE.equals(thing.get(WatchedThingModel.ENABLED)) ? null
                    : thing(server, addresses, thing, false);
                if (target != null) {
                    targets.add(target);
                }
            }
            byPeer.put(key, targets);
        }
        return byPeer;
    }

    /** @return one read of every managed server's kept rows of the model, by server key */
    private static @NonNull Map<String, List<Row>> byPeer(@NonNull Model model) {
        Map<String, List<Row>> rows = new HashMap<>();
        for (KeptRow row : PeerRecords.rows(model, model.getModelId())) {
            if (row.readable()) {
                rows.computeIfAbsent(row.peer(), any -> new ArrayList<>()).add(row);
            }
        }
        return rows;
    }

    private static @NonNull List<Row> appsOf(@NonNull List<Row> sites,
                                             @NonNull Function<List<Integer>, List<Row>> read) {
        Set<Integer> ids = new LinkedHashSet<>();
        for (Row site : sites) {
            Integer instance = site.get(SiteModel.INSTANCE_ID);
            if (instance != null) {
                ids.add(instance);
            }
        }
        return ids.isEmpty() ? List.of() : read.apply(new ArrayList<>(ids));
    }

    /** @return every public address the hosts declare */
    private static @NonNull List<String> addressesOf(@NonNull List<Row> hosts) {
        List<String> addresses = new ArrayList<>();
        for (Row host : hosts) {
            for (String address : new String[] {host.get(HostModel.PUBLIC_IPV4), host.get(HostModel.PUBLIC_IPV6)}) {
                if (address != null && !address.isBlank()) {
                    addresses.add(address.trim());
                }
            }
        }
        return addresses;
    }

    /** @return a web target per exact address of the sites, named by the app it serves or else by its site */
    private static @NonNull List<CheckTarget> addresses(@NonNull String server, @NonNull List<String> owned,
                                                        @NonNull List<Row> sites, @NonNull List<Row> domains,
                                                        @NonNull List<Row> apps) {
        Map<Integer, Row> siteById = new HashMap<>();
        for (Row site : sites) {
            siteById.put(site.get(SiteModel.ID), site);
        }
        Map<Integer, String> appNames = new HashMap<>();
        for (Row app : apps) {
            appNames.put(app.get(InstanceModel.ID), app.get(InstanceModel.NAME));
        }
        List<CheckTarget> targets = new ArrayList<>();
        String privateEnding = PrivateNames.ending();
        for (Row domain : domains) {
            Row site = siteById.get(domain.get(SiteDomainModel.SITE_ID));
            String host = domain.get(SiteDomainModel.HOSTNAME);
            // A private name answers only inside: no outside checker can reach it, so none is asked to.
            if (site == null || host == null || host.isBlank()
                    || DnsNames.zoneContains(privateEnding, DnsNames.canonicalName(host))) {
                continue;
            }
            String path = Objects.requireNonNullElse(domain.get(SiteDomainModel.PATH), "");
            String address = host + path;
            // Asked as a visitor reaches it: over HTTPS where it is forced or has its own certificate. Force-SSL-auto
            // is only an armed latch (it turns force_ssl on once a certificate covers the name), never HTTPS served.
            boolean https = Boolean.TRUE.equals(domain.get(SiteDomainModel.FORCE_SSL))
                || domain.get(SiteDomainModel.CERTIFICATE_ID) != null;
            String url = (https ? "https://" : "http://") + host + (path.isEmpty() ? "/" : path);
            Integer app = site.get(SiteModel.INSTANCE_ID);
            String name = app != null && appNames.get(app) != null ? appNames.get(app)
                : Objects.requireNonNullElse(site.get(SiteModel.NAME), address);
            targets.add(new CheckTarget(CheckTarget.addressKey(address), CheckKinds.WEB.token(), name, url, null,
                null, null, null, null, null, null, null, slowMillis(domain), server, owned,
                site.get(SiteModel.ID), null, null));
        }
        return targets;
    }

    /** @return an own address's slow limit in milliseconds, null for the default (none, zero or below) */
    private static @Nullable Integer slowMillis(@NonNull Row domain) {
        Integer millis = domain.get(SiteDomainModel.SLOW_MILLIS);
        return millis == null || millis <= 0 ? null : millis;
    }

    /** @return a port target per public TCP port of every stream site among {@code sites}, named by its site */
    private static @NonNull List<CheckTarget> ports(@NonNull String server, @NonNull List<String> owned,
                                                    @NonNull List<Row> sites) {
        List<CheckTarget> targets = new ArrayList<>();
        for (Row site : sites) {
            if (!SinglePortStreamSettings.STREAM_KIND.equals(site.get(SiteModel.UPSTREAM_KIND))
                    || !(site.get(SiteModel.SETTINGS) instanceof Map<?, ?> settings)) {
                continue;
            }
            List<StreamPort> ports;
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> declared = (Map<String, Object>) settings;
                ports = StreamPort.of(declared);
            } catch (RuntimeException unreadable) {
                // A stream whose ports this build cannot read is not asked; its own save refuses such ports.
                continue;
            }
            String name = Objects.requireNonNullElse(site.get(SiteModel.NAME), server);
            for (StreamPort port : ports) {
                if (port.protocol().forwardsTcp()) {
                    targets.add(new CheckTarget(CheckTarget.portKey(server, port.listenPort()),
                        CheckKinds.PORT.token(), name, null, port.listenPort(), null, null, null, null, null, null,
                        null, null, server, owned, site.get(SiteModel.ID), null, null));
                }
            }
        }
        return targets;
    }

    /**
     * @return what a list calls a watched thing: its own name where a person gave it one, else the address it is told
     *         by (CheckTarget.shownAddress); a thing of a kind this build does not know by its stored name or address
     */
    public static @NonNull String shownName(@NonNull Row thing) {
        CheckTarget target = thing("", List.of(), thing, false);
        if (target == null) {
            return Objects.requireNonNullElse(thing.get(WatchedThingModel.NAME),
                Objects.requireNonNullElse(thing.get(WatchedThingModel.ADDRESS), ""));
        }
        return target.named() ? target.name() : target.shownAddress();
    }

    /** @return the address a watched thing is told by in its alerts (CheckTarget.shownAddress), its stored one else */
    public static @NonNull String shownAddress(@NonNull Row thing) {
        CheckTarget target = thing("", List.of(), thing, false);
        return target != null ? target.shownAddress()
            : Objects.requireNonNullElse(thing.get(WatchedThingModel.ADDRESS), shownName(thing));
    }

    /**
     * A thing not stored (the watch form's values, written to a row never saved) as the round would ask it, held by
     * this server with its header's value.
     *
     * @return null for one of a kind this build does not know
     */
    public static @Nullable CheckTarget trial(@NonNull String server, @NonNull Row thing) {
        return thing(server, List.of(), thing, true);
    }

    /** @return the thing as a target, null for one of a kind this build does not know */
    private static @Nullable CheckTarget thing(@NonNull String server, @NonNull List<String> owned, @NonNull Row thing,
                                               boolean holds) {
        String kind = thing.get(WatchedThingModel.KIND);
        UUID id = thing.get(WatchedThingModel.ID);
        if (CheckKinds.get(kind) == null || id == null) {
            return null;
        }
        String address = thing.get(WatchedThingModel.ADDRESS);
        String name = thing.get(WatchedThingModel.NAME);
        String askedFrom = thing.get(WatchedThingModel.ASKED_FROM);
        return new CheckTarget(CheckTarget.thingKey(id), kind,
            name != null && !name.isBlank() ? name : Objects.requireNonNullElse(address, kind), address,
            thing.get(WatchedThingModel.PORT), thing.get(WatchedThingModel.EXPECTED_STATUS),
            thing.get(WatchedThingModel.WORD), thing.get(WatchedThingModel.METHOD),
            thing.get(WatchedThingModel.HEADER_NAME), holds ? thing.get(WatchedThingModel.HEADER_VALUE) : null,
            thing.get(WatchedThingModel.EXPECTED_ADDRESS), thing.get(WatchedThingModel.RHYTHM_MINUTES),
            thing.get(WatchedThingModel.SLOW_MILLIS), server, List.of(), null, id, null,
            askedFrom == null || askedFrom.isBlank() ? null : askedFrom);
    }

    private static @NonNull CheckTarget withReport(@NonNull CheckTarget target, @NonNull Instant at) {
        return new CheckTarget(target.key(), target.kind(), target.name(), target.address(), target.port(),
            target.expectedStatus(), target.word(), target.method(), target.headerName(), target.headerValue(),
            target.expectedAddress(), target.rhythmMinutes(), target.slowMillis(), target.owner(),
            target.ownerAddresses(), target.siteId(), target.thingId(), at, target.askedFrom());
    }
}
