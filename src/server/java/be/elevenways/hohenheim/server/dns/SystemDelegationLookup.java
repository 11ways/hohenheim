package be.elevenways.hohenheim.server.dns;

import be.elevenways.protoblast.common.time.Now;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.xbill.DNS.AAAARecord;
import org.xbill.DNS.ARecord;
import org.xbill.DNS.ExtendedResolver;
import org.xbill.DNS.Flags;
import org.xbill.DNS.Lookup;
import org.xbill.DNS.Message;
import org.xbill.DNS.NSRecord;
import org.xbill.DNS.Name;
import org.xbill.DNS.Record;
import org.xbill.DNS.Resolver;
import org.xbill.DNS.Section;
import org.xbill.DNS.Type;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The production lookup: finds a zone's parent servers by walking the delegation down from the root servers, recursion
 * off, and resolves a delegated nameserver that came without glue through the system resolver.
 *
 * AIDEV-NOTE: never a single-label name through the system resolver. systemd-resolved's stub (127.0.0.53,
 * ResolveUnicastSingleLabel=no) answers "no such name" for "org." NS, so the old walk up through the resolver found no
 * parent for any zone directly under a top-level domain and the certificate pre-check refused every name on Daystrom
 * (rehearsal R17, 2026-12-03). The walk asks the servers that hold each delegation, the way DelegationCheck already
 * reads a delegation, so it cannot depend on how a resolver treats names. A nameserver's own name always has two labels
 * or more, so resolving one without glue through the resolver is safe.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class SystemDelegationLookup implements DelegationLookup {

    /**
     * The root servers' addresses, a-m, IPv4 then IPv6, as IANA's root hints file (named.root) lists them: protocol
     * constants every resolver ships, refreshed by the root servers themselves only in their own answers.
     */
    private static final List<String> ROOT_HINTS = List.of(
        "198.41.0.4", "170.247.170.2", "192.33.4.12", "199.7.91.13", "192.203.230.10", "192.5.5.241",
        "192.112.36.4", "198.97.190.53", "192.36.148.17", "192.58.128.30", "193.0.14.129", "199.7.83.42",
        "202.12.27.33",
        "2001:503:ba3e::2:30", "2801:1b8:10::b", "2001:500:2::c", "2001:500:2d::d", "2001:500:a8::e",
        "2001:500:2f::f", "2001:500:12::d0d", "2001:500:1::53", "2001:7fe::53", "2001:503:c27::2:30",
        "2001:7fd::1", "2001:500:9f::42", "2001:dc3::35");

    /** The most delegation steps one walk takes: a name has at most 127 labels, real ones a handful. */
    private static final int MAX_STEPS = 16;

    /** The servers of one step asked before the step counts as silent: a few, so a silent level costs seconds. */
    private static final int ASKED_PER_STEP = 4;

    public static final SystemDelegationLookup INSTANCE = new SystemDelegationLookup(roots(ROOT_HINTS, 53), 53, null);

    private final List<InetSocketAddress> roots;
    private final int port;
    private final @Nullable Resolver resolver;

    /**
     * @param roots    the servers a walk starts at
     * @param port     the port a nameserver found on the way is asked on
     * @param resolver what a nameserver without glue is resolved through, null for the system resolver
     */
    public SystemDelegationLookup(@NonNull List<InetSocketAddress> roots, int port, @Nullable Resolver resolver) {
        this.roots = List.copyOf(roots);
        this.port = port;
        this.resolver = resolver;
    }

    /**
     * Walks from the roots towards {@code zone}: each server either hands a referral one level down, which is followed
     * through its glue, or answers for the zone holding the name itself, which makes its servers the parent.
     *
     * @return the servers that hold the delegation of {@code zone}, or the zone holding it when it is no delegation
     * @throws IOException naming the level whose servers did not answer, when a step found none that did, in time
     */
    @Override
    public @NonNull List<InetSocketAddress> parentNameservers(@NonNull Name zone, Now.@NonNull Deadline within)
            throws IOException {
        List<InetSocketAddress> servers = this.roots;
        Name cut = Name.root;
        for (int step = 0; step < MAX_STEPS; step++) {
            Message response = null;
            List<String> silent = new ArrayList<>();
            for (InetSocketAddress server : servers.subList(0, Math.min(servers.size(), ASKED_PER_STEP))) {
                if (within.passed()) break;
                response = DelegationCheck.query(server, zone, Type.NS, within);
                if (response != null) break;
                silent.add(server.getAddress().getHostAddress());
            }
            if (response == null) {
                throw new IOException("the servers for " + plain(cut) + " did not answer"
                    + (within.passed() ? " in time" : "") + (silent.isEmpty() ? "" : " (" + String.join(", ", silent)
                    + ")"));
            }
            Referral referral = referralBelow(response, cut, zone);
            if (referral == null || referral.zone().equals(zone)) {
                // The server answers for the zone holding the name (an answer, no such name or no data), or hands the
                // zone's own delegation: it is the parent, or the zone itself when the name is no delegation.
                return servers;
            }
            List<InetSocketAddress> below = new ArrayList<>();
            for (Map.Entry<String, List<InetSocketAddress>> nameserver : referral.nameservers().entrySet()) {
                below.addAll(nameserver.getValue().isEmpty()
                    ? addressesOf(Name.fromString(nameserver.getKey() + "."), within) : nameserver.getValue());
            }
            if (below.isEmpty()) {
                throw new IOException(within.passed()
                    ? "the servers for " + plain(referral.zone()) + " could not be found in time"
                    : "no server of " + plain(referral.zone()) + " could be found: its nameservers "
                    + String.join(", ", referral.nameservers().keySet()) + " have no address");
            }
            servers = below;
            cut = referral.zone();
        }
        throw new IOException("the delegation of " + plain(zone) + " is deeper than " + MAX_STEPS + " steps");
    }

    /** A delegation handed one level down: the zone it delegates and its nameservers with their glue. */
    private record Referral(@NonNull Name zone, @NonNull Map<String, List<InetSocketAddress>> nameservers) {
    }

    /**
     * @return the referral the response hands strictly below {@code cut} on the way to {@code zone}; null when it
     *         answers for its own zone instead
     */
    private @Nullable Referral referralBelow(@NonNull Message response, @NonNull Name cut, @NonNull Name zone) {
        if (response.getHeader().getFlag(Flags.AA) || !response.getSection(Section.ANSWER).isEmpty()) {
            return null;
        }
        Name owner = null;
        Map<String, List<InetSocketAddress>> nameservers = new LinkedHashMap<>();
        for (Record record : response.getSection(Section.AUTHORITY)) {
            Name delegated = record.getName();
            if (record instanceof NSRecord ns && zone.subdomain(delegated) && !delegated.equals(cut)
                    && delegated.subdomain(cut) && (owner == null || owner.equals(delegated))) {
                owner = delegated;
                nameservers.computeIfAbsent(plain(ns.getTarget()), k -> new ArrayList<>());
            }
        }
        if (owner == null) {
            return null;
        }
        for (Record record : response.getSection(Section.ADDITIONAL)) {
            List<InetSocketAddress> glue = nameservers.get(plain(record.getName()));
            if (glue == null) continue;
            if (record instanceof ARecord a) {
                glue.add(new InetSocketAddress(a.getAddress(), this.port));
            } else if (record instanceof AAAARecord aaaa) {
                glue.add(new InetSocketAddress(aaaa.getAddress(), this.port));
            }
        }
        return new Referral(owner, nameservers);
    }

    @Override
    public @NonNull List<InetSocketAddress> addressesOf(@NonNull Name nameserver, Now.@NonNull Deadline within)
            throws IOException {
        List<InetSocketAddress> addresses = new ArrayList<>();
        for (int type : new int[] {Type.A, Type.AAAA}) {
            if (within.passed()) {
                break;
            }
            Lookup lookup = new Lookup(nameserver, type);
            Resolver asked = this.resolver != null ? this.resolver : new ExtendedResolver();
            asked.setTimeout(within.callBudget());
            lookup.setResolver(asked);
            if (this.resolver != null) {
                lookup.setCache(null);
            }
            Record[] answers = lookup.run();
            if (answers == null) {
                continue;
            }
            for (Record answer : answers) {
                if (answer instanceof ARecord a) {
                    addresses.add(new InetSocketAddress(a.getAddress(), nameserverPort()));
                } else if (answer instanceof AAAARecord aaaa) {
                    addresses.add(new InetSocketAddress(aaaa.getAddress(), nameserverPort()));
                }
            }
        }
        return addresses;
    }

    @Override
    public int nameserverPort() {
        return this.port;
    }

    private static @NonNull List<InetSocketAddress> roots(@NonNull List<String> literals, int port) {
        List<InetSocketAddress> roots = new ArrayList<>();
        for (String literal : literals) {
            try {
                // A literal is parsed, never looked up.
                roots.add(new InetSocketAddress(InetAddress.getByName(literal), port));
            } catch (UnknownHostException impossible) {
                throw new IllegalStateException("root hint " + literal + " is no address", impossible);
            }
        }
        return roots;
    }

    private static @NonNull String plain(@NonNull Name name) {
        return name.equals(Name.root) ? "the root" : name.toString(true).toLowerCase(Locale.ROOT);
    }
}
