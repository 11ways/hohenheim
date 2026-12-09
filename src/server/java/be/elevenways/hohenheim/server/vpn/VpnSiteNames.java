package be.elevenways.hohenheim.server.vpn;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.VpnConnectionModel;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.dns.DnsNames;
import be.elevenways.hohenheim.server.dns.DnsView;
import be.elevenways.hohenheim.server.network.LocalNetworkAnswers;
import be.elevenways.hohenheim.server.network.LocalNetworkListener;
import be.elevenways.hohenheim.server.network.LocalNetworkNames;
import be.elevenways.hohenheim.server.network.PrivateNames;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ListStyle;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.xbill.DNS.Record;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * THE one home of the switch "Send questions for your sites to Hohenheim" (board FO162 screen 4): switched on, one
 * nameserver group of Hohenheim's in the VPN sends questions for exactly the names of the sites a local network
 * answers here (the read {@link LocalNetworkNames} made for a network whose names are on, on this machine, which the
 * VPN reaches through the route, {@link VpnLanRoute#reaches}) to the listener on the server's own VPN address, which
 * answers them as that local network does: with the server's address there.
 *
 * AIDEV-NOTE: switched off, nothing at all is read, written or said for it, by the clock or on deploy: a poll returns
 * before it asks the VPN anything, and the devices' listener answers exactly as it did before the switch existed.
 * The group is Hohenheim's by the id NetBird gave it ({@link VpnConnectionModel#SITE_NAMESERVER_GROUP}), kept in step
 * by {@link VpnNameserverGroup#keep} under the VPN's write lock, so an untrusted list writes nothing and a group deleted
 * by hand is made again only after NetBird answered 404 for its id. ONE group carries every name: NetBird's API
 * limits the servers of a group to three but not its match domains (management/server/nameserver.go validates each
 * domain alone; the 32 of domain.ValidateDomains applies to a route's domains), and refuses a wildcard, so a site
 * matched by a pattern is left out, and so is a site whose name is, or lies under, a match domain of an operator's
 * own group in the same list: the VPN would send it two ways. A match domain also sends every name under it and every
 * type here: what the local network holds is answered as it answers it, everything else is passed on to that
 * network's own name servers through its bounded forwarder.
 *
 * AIDEV-NOTE: the loop guard. A question coming back while this view passes the same one on is answered without
 * passing anything on (SERVFAIL for a name not held): a network's name server that is itself a device of the VPN
 * sends a site's names back here, and would otherwise pass one name around for ever. It cannot be told by its
 * address, as the local network's own guard tells its name servers: it asks from its VPN address, which no network
 * names. Two devices asking the very same name at the same moment cost the second one a SERVFAIL its resolver retries.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class VpnSiteNames {

    /** The group's name in the VPN, for the operator's eyes; it never finds the group. */
    static final String NAME = "Hohenheim sites";

    /**
     * A site sent nowhere since an operator's own group already takes it.
     *
     * @param domain the operator's match domain it is, or lies under
     * @param group  the name of the operator's group
     */
    record LeftOut(@NonNull String site, @NonNull String domain, @NonNull String group) {
    }

    /** Each name the devices' listener answers for a site, to the local network answering it, by its id. */
    private static volatile Map<String, Integer> answered = Map.of();

    /** The names the VPN was last told to send here, the servers whose sites they are, and when it was last told. */
    private static volatile List<String> told = List.of();
    private static volatile List<String> servers = List.of();
    private static volatile @Nullable Instant toldAt;

    /** The sites the last round left out, as an operator's own group takes them. */
    private static volatile List<LeftOut> leftOut = List.of();

    /** The questions this view passes on now, by type and name. */
    private static final Set<String> PASSING = ConcurrentHashMap.newKeySet();

    private VpnSiteNames() {
    }

    /**
     * Keeps the group in step with the sites' names now answered on a reached local network, and the devices'
     * listener answering them; only on the master (or a server no other manages) and only while switched on.
     */
    public static void tellVpn() {
        synchronized (VpnNameserverGroup.WRITES) {
            if (!VpnConnections.sendsSiteNames() || LinkedServers.master() != null) {
                forget();
                return;
            }
            Map<String, Integer> wanted = new TreeMap<>();
            Map<String, String> serverOf = new TreeMap<>();
            LocalNetworkListener.answering().forEach((id, answers) -> {
                if (!VpnLanRoute.reaches(answers.read().network())) {
                    return;
                }
                for (LocalNetworkNames.Answered name : answers.read().names()) {
                    if (name instanceof LocalNetworkNames.SiteName site && site.pattern() == null
                            && !site.address().isEmpty() && !PrivateNames.isPrivate(site.name())
                            && wanted.putIfAbsent(site.name(), id) == null) {
                        serverOf.put(site.name(), answers.server());
                    }
                }
            });
            answered = Map.copyOf(wanted);
            String at = VpnDnsListener.answersOn();
            List<LeftOut> left = new ArrayList<>();
            List<String> names = new ArrayList<>();
            try {
                List<String> named = VpnConnections.call(api -> VpnNameserverGroup.keep(api, VpnNameserverGroup.SITES,
                    "Kept by Hohenheim: questions for the sites on its local networks go to Hohenheim", operators -> {
                        // Asked once more when a group of Hohenheim's name may be its lost own: each answer stands alone.
                        names.clear();
                        left.clear();
                        Map<String, String> taken = VpnNameserverGroup.operatorsDomains(operators);
                        for (String site : wanted.keySet()) {
                            LeftOut out = leftOut(site, taken);
                            if (out == null) {
                                names.add(site);
                            } else {
                                left.add(out);
                            }
                        }
                        return List.copyOf(names);
                    }, at == null ? List.of() : List.of(at)));
                Set<String> serving = new LinkedHashSet<>();
                for (String name : names) {
                    serving.add(serverOf.get(name));
                }
                told = named.isEmpty() ? List.of() : List.copyOf(names);
                servers = named.isEmpty() ? List.of() : List.copyOf(serving);
                toldAt = Now.instant();
                leftOut = List.copyOf(left);
                VpnNameserverGroup.SITES.inStep();
            } catch (Violations refused) {
                VpnNameserverGroup.SITES.refused(refused);
            }
        }
    }

    /** @return why an operator's own group takes this site, null when none does */
    private static @Nullable LeftOut leftOut(@NonNull String site, @NonNull Map<String, String> taken) {
        for (Map.Entry<String, String> domain : taken.entrySet()) {
            if (DnsNames.zoneContains(domain.getKey(), site)) {
                return new LeftOut(site, domain.getKey(), domain.getValue());
            }
        }
        return null;
    }

    /** Stops answering the sites on the devices' listener and forgets what the VPN was told: the switch is off. */
    static void forget() {
        answered = Map.of();
        told = List.of();
        servers = List.of();
        toldAt = null;
        leftOut = List.of();
        VpnNameserverGroup.SITES.off();
    }

    /**
     * @param devices the devices' names, asked for every other question
     * @return the devices' listener's view: a question for a site's name, or any name under it, answered as its local
     *         network answers it, passing on what that network does not hold; every other question as before
     */
    static @NonNull DnsView before(@NonNull DnsView devices) {
        return query -> {
            Map<String, Integer> now = answered;
            Record question = query.getQuestion();
            if (!now.isEmpty() && question != null) {
                String fqdn = DnsNames.canonicalName(question.getName().toString(true));
                LocalNetworkAnswers answers = answersFor(fqdn, now);
                if (answers != null) {
                    String asking = question.getType() + " " + fqdn;
                    if (!PASSING.add(asking)) {
                        return answers.unforwarded().answer(query);
                    }
                    try {
                        return answers.answer(query);
                    } finally {
                        PASSING.remove(asking);
                    }
                }
            }
            return devices.answer(query);
        };
    }

    /** @return the answers of the local network holding this name or the nearest site above it, null for none */
    private static @Nullable LocalNetworkAnswers answersFor(@NonNull String fqdn, @NonNull Map<String, Integer> names) {
        for (String name : DnsNames.candidateOrigins(fqdn)) {
            Integer network = names.get(name);
            if (network != null) {
                return LocalNetworkListener.answering().get(network);
            }
        }
        return null;
    }

    /** @return what the VPN's page and its read say of the switch: off, why nothing is told, or what is told where */
    public static @NonNull List<Microcopy> lines() {
        List<Microcopy> lines = new ArrayList<>();
        if (!VpnConnections.sendsSiteNames()) {
            lines.add(HohenheimMicrocopy.VPN.of("vpn_sites_not_sent"));
            return lines;
        }
        Instant refused = VpnNameserverGroup.SITES.refusedAt();
        Instant sent = toldAt;
        if (LinkedServers.master() != null) {
            lines.add(HohenheimMicrocopy.VPN.of("vpn_sites_managed_elsewhere"));
        } else if (VpnDnsListener.answersOn() == null) {
            lines.add(HohenheimMicrocopy.VPN.of("vpn_sites_nowhere"));
        } else if (told.isEmpty() && leftOut.isEmpty()) {
            lines.add(HohenheimMicrocopy.VPN.of(answered.isEmpty() ? "vpn_sites_none" : "vpn_sites_not_told_yet"));
        } else if (!told.isEmpty()) {
            // After a refused round the VPN holds what was last sent, never what that round wanted: said with its time.
            Microcopy line = refused == null || sent == null ? HohenheimMicrocopy.VPN.of("vpn_sites_sent")
                : HohenheimMicrocopy.VPN.of("vpn_sites_sent_before").withArg("at", sent);
            lines.add(line.withArg("count", told.size())
                .withArg("servers", Microcopy.list(servers.stream().map(Microcopy::literal).toList(),
                    ListStyle.CONJUNCTION))
                .withArg("names", Microcopy.list(told.stream().map(Microcopy::literal).toList(),
                    ListStyle.UNITS)));
        }
        for (LeftOut each : leftOut) {
            lines.add(HohenheimMicrocopy.VPN.of("vpn_sites_left_out").withArg("site", each.site())
                .withArg("domain", each.domain()).withArg("group", each.group()));
        }
        Microcopy trouble = VpnNameserverGroup.SITES.troubleLine();
        if (trouble != null) {
            lines.add(trouble);
        }
        Microcopy renamed = VpnNameserverGroup.SITES.renamedLine();
        if (renamed != null) {
            lines.add(renamed);
        }
        return lines;
    }
}
