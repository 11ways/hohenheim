package be.elevenways.hohenheim.server.vpn;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.VpnConnectionModel;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.dns.DnsNames;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.net.IpRanges;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * The nameserver groups Hohenheim keeps in the VPN for the installation (design section 6, "WHAT THE VPN IS TOLD"):
 * the one for the private names, whose match domain is the ending and whose servers are where the servers that are
 * devices answer, at most three (NetBird's API), and the one for the sites' names ({@link VpnSiteNames}); each kept in
 * step through {@link NetbirdApi} by {@link #keep}.
 *
 * AIDEV-NOTE: ONE group per installation and purpose, kept by the master alone (coordinator's ruling 2026-12-06): a
 * linked server never writes one (VpnDeviceNames). For the private names the master names itself first, then each
 * server it manages that answers and reported a VPN listener in its status ({@code LinkedServerModel.VPN_DNS}). A group
 * is Hohenheim's by the id NetBird gave it, stored on the master's connection ({@link VpnConnections#nameserverGroup},
 * {@link VpnConnections#siteNameserverGroup}), never by its name: an operator's group of the same name is left alone,
 * and one Hohenheim made that an operator deleted is made again once NetBird answered 404 for its id. A changed ending
 * moves its match domain instead of making a second group. Nothing is changed or deleted from an answer that is no
 * list, nor from a list lacking a group that still answers by its id: such a VPN says nothing about the group. Its
 * distribution groups are kept as an operator left them; a new group goes to NetBird's group All. The port is the
 * inside port: see VpnDnsListener.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class VpnNameserverGroup {

    /** The private names' group's name in the VPN, for the operator's eyes; it never finds the group. */
    static final String NAME = "Hohenheim private names";

    /** The group for the ending. */
    static final Kept PRIVATE_NAMES = new Kept(VpnConnectionModel.NAMESERVER_GROUP, NAME, "vpn_names_trouble");

    /** The group for the sites' names. */
    static final Kept SITES = new Kept(VpnConnectionModel.SITE_NAMESERVER_GROUP, VpnSiteNames.NAME,
        "vpn_sites_trouble");

    /** Every group Hohenheim keeps: a group of the VPN's list that is none of these is an operator's own. */
    static final List<Kept> KEPT = List.of(PRIVATE_NAMES, SITES);

    /** How many servers one nameserver group takes (NetBird's API). */
    static final int MOST_SERVERS = 3;

    /**
     * The longest name NetBird gives a nameserver group (nbdns.MaxGroupNameChar, dns/nameserver.go:20), counted in
     * runes as management/server/nameserver.go:254 does (utf8.RuneCountInString; netbird 1e9708730, 2026-12-09).
     */
    static final int LONGEST_NAME = 40;

    /** Held by every write of a group and by the connection's save, so the switches and the groups stay in step. */
    static final Object WRITES = new Object();

    private VpnNameserverGroup() {
    }

    /**
     * Makes or changes the private names' group so questions for the ending go to the servers answering them, or
     * deletes it when no server answers them.
     *
     * @param answering where the servers answer, as {@code address:port}, this one first; past three are left out
     * @return the addresses the group names now, as {@code address:port}
     * @throws NetbirdApi.Refused when the VPN answered no list of groups, or one that cannot be trusted: nothing is
     *     changed then
     */
    static @NonNull List<String> keepInStep(@NonNull NetbirdApi api, @NonNull String ending,
                                            @NonNull List<String> answering) {
        return keep(api, PRIVATE_NAMES, "Kept by Hohenheim: questions for " + ending
            + " go to the servers answering them", operators -> List.of(ending), answering);
    }

    /**
     * One group Hohenheim keeps: the connection's column holding the id NetBird gave it, its name for the operator's
     * eyes, and why its last round did not keep it in step.
     *
     * AIDEV-NOTE: a refused round is logged once per cause, never every minute: the same refusal again says nothing
     * new to the log, while the page keeps saying it with the time of the last try. A round that kept the group in
     * step, or its switch turned off, forgets it, so the next refusal is logged again.
     */
    static final class Kept {

        private final StringField column;
        private final String name;
        private final String troubleKey;
        private volatile @Nullable Microcopy trouble;
        private volatile @Nullable Instant troubleAt;
        private volatile @Nullable String logged;
        private volatile @Nullable String renamedTo;

        /** @param troubleKey the microcopy saying a refused round, given {@code at} and {@code words} */
        private Kept(@NonNull StringField column, @NonNull String name, @NonNull String troubleKey) {
            this.column = column;
            this.name = name;
            this.troubleKey = troubleKey;
        }

        /** @return the connection's column holding the id NetBird gave the group */
        @NonNull StringField column() {
            return this.column;
        }

        /** Remembers why a round did not keep the group in step, logging it only when the cause is new. */
        void refused(@NonNull Violations refused) {
            String cause = refused.getMessage();
            if (!Objects.equals(cause, this.logged)) {
                this.logged = cause;
                Blast.log("VPN: the rule", this.name, "could not be kept in step:", cause);
            }
            Microcopy words = HohenheimMicrocopy.VPN.of("vpn_group_refused_unsaid");
            for (Violation violation : refused) {
                words = violation.message();
                break;
            }
            this.trouble = words;
            this.troubleAt = Now.instant();
            this.renamedTo = null;
        }

        /** Forgets a refusal: a round kept the group in step, or its switch is off. */
        void inStep() {
            this.trouble = null;
            this.troubleAt = null;
            this.logged = null;
        }

        /** Forgets the refusal and the name the group stood under: its switch is off, so Hohenheim keeps no group. */
        void off() {
            inStep();
            this.renamedTo = null;
        }

        /** @return when the last round was refused, null when it was not */
        @Nullable Instant refusedAt() {
            return this.troubleAt;
        }

        /** @return the page's line saying why the last round was refused and when, null when it was not */
        @Nullable Microcopy troubleLine() {
            Microcopy words = this.trouble;
            Instant at = this.troubleAt;
            return words == null || at == null ? null
                : HohenheimMicrocopy.VPN.of(this.troubleKey).withArg("at", at).withArg("words", words);
        }

        /**
         * @return the page's line saying that another group holds the group's name, so Hohenheim's stands in the VPN
         *         under another; null when none held it at the last round that kept one, or the last was refused
         */
        @Nullable Microcopy renamedLine() {
            String shown = this.renamedTo;
            return shown == null ? null : HohenheimMicrocopy.VPN.of("vpn_group_renamed").withArg("name", this.name)
                .withArg("kept", shown);
        }
    }

    /**
     * Makes or changes a group Hohenheim keeps so questions for these match domains go to these servers, or deletes it
     * when there is no domain or no server; a stored id the list lacks is first asked by its id, and only NetBird's 404
     * lets the group be made again.
     *
     * AIDEV-NOTE: NetBird refuses a second nameserver group of one name (management's validateNSGroupName, 422), on a
     * change as on a make, so a group of the operator's under Hohenheim's name refused Hohenheim's every round for
     * ever. The group is then sent under the first name no operator's group holds ({@link #freeName}); which group is
     * Hohenheim's is still told by the id alone, never by a name. Without a group of its id, a group of its name sending
     * exactly its domains refuses the round instead ({@link #refuseLostOwn}).
     *
     * @param description   the group's description, for the operator's eyes
     * @param domainsBeside the match domains, in the order they are sent, given the groups of the same trusted list
     *                      that are none of Hohenheim's (an operator's own)
     * @param answering     where they are answered, as {@code address:port}; past three are left out
     * @return the addresses the group names now, as {@code address:port}; empty when it was deleted or none stands
     * @throws NetbirdApi.Refused when the VPN answered no list of groups, or one that cannot be trusted: nothing is
     *     changed then
     */
    static @NonNull List<String> keep(@NonNull NetbirdApi api, @NonNull Kept kept, @NonNull String description,
                                      @NonNull Function<List<Map<?, ?>>, List<String>> domainsBeside,
                                      @NonNull List<String> answering) {
        Row stored = VpnConnections.stored();
        String id = stored == null ? null : stored.get(kept.column());
        Set<Object> hohenheims = new HashSet<>();
        for (Kept each : KEPT) {
            if (stored != null && stored.get(each.column()) != null) {
                hohenheims.add(stored.get(each.column()));
            }
        }
        Map<?, ?> ours = null;
        List<Map<?, ?>> operators = new ArrayList<>();
        Set<Object> taken = new HashSet<>();
        for (Object each : api.getList("/dns/nameservers")) {
            if (!(each instanceof Map<?, ?> group)) {
                continue;
            }
            if (id != null && id.equals(group.get("id"))) {
                ours = group;
                continue;
            }
            taken.add(group.get("name"));
            if (!hohenheims.contains(group.get("id"))) {
                operators.add(group);
            }
        }
        if (ours == null && NetbirdApi.isId(id)) {
            api.requireGone("/dns/nameservers", "/dns/nameservers/" + id);
        }
        List<Map<String, Object>> servers = new ArrayList<>();
        for (String each : new LinkedHashSet<>(answering)) {
            int colon = each.lastIndexOf(':');
            Integer port = colon < 0 ? null : RawValues.positiveInt(each.substring(colon + 1));
            if (servers.size() < MOST_SERVERS && port != null) {
                servers.add(server(each.substring(0, colon), port));
            }
        }
        if (ours == null && !servers.isEmpty()) {
            List<Map<?, ?>> others = new ArrayList<>();
            for (Map<?, ?> group : operators) {
                if (!kept.name.equals(group.get("name"))) {
                    others.add(group);
                }
            }
            if (others.size() < operators.size()) {
                refuseLostOwn(kept.name, operators, domainsBeside.apply(List.copyOf(others)));
            }
        }
        List<String> domains = domainsBeside.apply(List.copyOf(operators));
        if (servers.isEmpty() || domains.isEmpty()) {
            if (ours != null && NetbirdApi.isId(id)) {
                api.delete("/dns/nameservers/" + id);
            }
            VpnConnections.ownGroup(kept.column(), null);
            kept.renamedTo = null;
            return List.of();
        }
        String name = freeName(kept.name, LinkedServers.ownName(), taken);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("description", description);
        body.put("nameservers", servers);
        body.put("enabled", true);
        body.put("groups", ours == null ? List.of(NetbirdApi.groupAll(NetbirdApi.byId(api.getList("/groups"))))
            : NetbirdApi.ids(ours.get("groups")));
        body.put("primary", false);
        body.put("domains", List.copyOf(domains));
        body.put("search_domains_enabled", false);
        String standing = name;
        if (ours == null) {
            Object made = api.post("/dns/nameservers", body).get("id");
            VpnConnections.ownGroup(kept.column(), made instanceof String text && NetbirdApi.isId(text) ? text : null);
        } else if (!same(ours, body) && NetbirdApi.isId(id)) {
            api.put("/dns/nameservers/" + id, body);
        } else {
            standing = ours.get("name") instanceof String stands ? stands : name;
        }
        kept.renamedTo = name.equals(kept.name) ? null : standing;
        List<String> named = new ArrayList<>();
        for (Map<String, Object> server : servers) {
            named.add(server.get("ip") + ":" + server.get("port"));
        }
        return List.copyOf(named);
    }

    /**
     * Deletes the group Hohenheim made, by the id NetBird gave it: the switch turned off. A group already gone is gone.
     *
     * @return whether the delete was sent: false for an id NetBird could not have given
     * @throws NetbirdApi.Refused when the VPN refused the delete for any reason but the group being gone
     */
    static boolean remove(@NonNull NetbirdApi api, @NonNull String id) {
        if (!NetbirdApi.isId(id)) {
            return false;
        }
        try {
            api.delete("/dns/nameservers/" + id);
        } catch (NetbirdApi.Refused refused) {
            if (refused.failure() != NetbirdApi.Failure.NOT_FOUND) {
                throw refused;
            }
        }
        return true;
    }

    /**
     * Refuses a round that would make a group while a group of its base name sends exactly the match domains it would
     * send: almost surely one Hohenheim made and lost the id of, beside which a second would only stand.
     *
     * AIDEV-NOTE: never adopted by its name (ruling 2026-12-09): which group is Hohenheim's is told by the stored id
     * alone, so the words ask the operator to delete or rename it. A group of that name sending other domains is the
     * operator's own, and Hohenheim's goes under a free name ({@link #freeName}).
     *
     * @param name      the group's base name, before {@link #freeName}
     * @param others    the VPN's groups that are not the one whose id Hohenheim stored
     * @param wouldSend the match domains Hohenheim would send if no group of that name stood
     * @throws Violations naming that group; nothing is written then
     */
    static void refuseLostOwn(@NonNull String name, @NonNull Collection<? extends Map<?, ?>> others,
                              @NonNull List<String> wouldSend) {
        Set<String> sent = new HashSet<>(Objects.requireNonNull(domainsOf(wouldSend)));
        if (sent.isEmpty()) {
            return;
        }
        for (Map<?, ?> group : others) {
            List<String> domains = domainsOf(group.get("domains"));
            if (name.equals(group.get("name")) && domains != null && sent.equals(new HashSet<>(domains))) {
                throw Violations.ofForm(HohenheimMicrocopy.VPN.of("vpn_group_lost").withArg("name", name));
            }
        }
    }

    /**
     * THE name Hohenheim gives a nameserver group it keeps in the VPN, which takes a name once and at most
     * {@link #LONGEST_NAME} characters long.
     *
     * @param server this server's own name, which tells a second Hohenheim's group of the same purpose apart
     * @param taken  the names of every other group in the VPN
     * @return the name cut to NetBird's longest when no other group holds it, else the first free of the name followed
     *         by this server's name and, past the first, a number, the name cut so the whole fits
     */
    static @NonNull String freeName(@NonNull String name, @NonNull String server, @NonNull Set<?> taken) {
        for (int round = 0; ; round++) {
            String who = round == 0 ? "" : " (" + cut(server, LONGEST_NAME / 2 - " (".length());
            String tail = round == 0 ? "" : round == 1 ? ")" : " " + round + ")";
            String candidate = cut(name, LONGEST_NAME - who.codePointCount(0, who.length())
                - tail.codePointCount(0, tail.length())) + who + tail;
            if (!taken.contains(candidate)) {
                return candidate;
            }
        }
    }

    /** @return the text's first {@code most} characters, the whole text when it is no longer */
    private static @NonNull String cut(@NonNull String text, int most) {
        return text.codePointCount(0, text.length()) <= most ? text
            : text.substring(0, text.offsetByCodePoints(0, Math.max(most, 0)));
    }

    private static @NonNull Map<String, Object> server(@NonNull String ip, int port) {
        Map<String, Object> server = new LinkedHashMap<>();
        server.put("ip", ip);
        server.put("ns_type", "udp");
        server.put("port", port);
        return server;
    }

    /**
     * @return whether the group as it stands says what the body says, compared as NetBird stores and matches them:
     *         NetBird keeps a match domain as it was sent (management/server/nameserver.go validates it with its
     *         trailing dot trimmed and folded, and stores the original), matches it without regard to case or that dot,
     *         and answers a server's address as Go's netip prints it and its port as a number
     */
    private static boolean same(@NonNull Map<?, ?> standing, @NonNull Map<String, Object> body) {
        List<String> domains = domainsOf(standing.get("domains"));
        List<String> servers = serversOf(standing.get("nameservers"));
        return domains != null && servers != null && Boolean.TRUE.equals(standing.get("enabled"))
            && !Boolean.TRUE.equals(standing.get("primary")) && domains.equals(domainsOf(body.get("domains")))
            && servers.equals(serversOf(body.get("nameservers")));
    }

    /** @return the match domains folded and without a trailing dot, null when the answer holds anything else */
    private static @Nullable List<String> domainsOf(@Nullable Object answered) {
        if (!(answered instanceof List<?> list)) {
            return null;
        }
        List<String> domains = new ArrayList<>();
        for (Object each : list) {
            if (!(each instanceof String domain)) {
                return null;
            }
            domains.add(DnsNames.canonicalName(domain));
        }
        return domains;
    }

    /** @return each server as {@code address:port}, the address in one form; null when the answer holds anything else */
    private static @Nullable List<String> serversOf(@Nullable Object answered) {
        if (!(answered instanceof List<?> list)) {
            return null;
        }
        List<String> servers = new ArrayList<>();
        for (Object each : list) {
            if (!(each instanceof Map<?, ?> server) || !(server.get("ip") instanceof String ip)
                    || !(IpRanges.parseLiteral(ip) instanceof byte[] address)
                    || !(server.get("port") instanceof Number port)) {
                return null;
            }
            servers.add(IpRanges.format(address) + ":" + port.intValue());
        }
        return servers;
    }

    /**
     * @return the match domains an operator's own groups send elsewhere: each folded, without a trailing dot, by the
     *         group's name; a group switched off sends nothing, one whose state cannot be read counts as on
     */
    static @NonNull Map<String, String> operatorsDomains(@NonNull List<Map<?, ?>> operators) {
        Map<String, String> domains = new LinkedHashMap<>();
        for (Map<?, ?> group : operators) {
            if (Boolean.FALSE.equals(group.get("enabled")) || !(group.get("domains") instanceof List<?> list)) {
                continue;
            }
            String name = group.get("name") instanceof String text ? text : String.valueOf(group.get("id"));
            for (Object each : list) {
                if (each instanceof String domain) {
                    domains.putIfAbsent(DnsNames.canonicalName(domain), name);
                }
            }
        }
        return domains;
    }

}
