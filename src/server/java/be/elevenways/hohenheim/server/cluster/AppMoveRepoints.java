package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.cms.DnsRecordSets;
import be.elevenways.hohenheim.server.dns.DnsNames;
import be.elevenways.hohenheim.server.dns.DynamicDnsService;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.typed.Tree;
import be.elevenways.protoblast.common.typed.TypedFormatException;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The addresses of a moved app on the name servers of the cluster, repointed by its master from what it knows of the
 * move: in the zone a server here is the primary of, a moved name's address record pointing at the server the app
 * left now points at the one it runs on, its IPv6 record is removed when that server has no IPv6 address, and an alias
 * of the server the app left becomes an alias of the one it runs on.
 *
 * AIDEV-NOTE: each server changes only the zones it owns (a secondary copy follows its primary's transfer), through
 * the record writers the panel and the record tool use (DnsRecordSets.applyMoved). A record pointing anywhere else is
 * left alone: it was not the move's to change. A record is made only for a name the zone's wildcard answered with the
 * old server's address; a name without an IPv6 record gets none. Asked again, a record already pointing at the new
 * server counts as repointed and nothing changes, so the master repoints on every settle that ends landed.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class AppMoveRepoints {

    private AppMoveRepoints() {
    }

    /**
     * What became of a moved name's records, as one server or the whole cluster reports it.
     *
     * @param repointed whether the name now reaches the new server through this change
     * @param person    whether a person must still change something for the name
     * @param words     the key of the outcome's words for the name, null for a change that needs none
     */
    enum AddressChange {
        /** An address record now points at the new server. */
        REPOINTED(true, false, null),
        /** An alias of the old server is now one of the new server. */
        ALIASED(true, false, null),
        /**
         * The IPv6 record of the old server was removed: the new server has no IPv6 address, and the name's IPv4
         * record reaches it.
         */
        REMOVED(false, false, "move_server_aaaa_removed"),
        /**
         * The new server's public address of that family is not known: every record of the old server stays as it
         * is, an IPv4 record is never removed, and a person sets the address or points the name.
         */
        UNADDRESSED(false, true, "move_server_target_unaddressed"),
        /** A record of the name points at neither server: left as it is. */
        ELSEWHERE(false, false, "move_server_left_elsewhere"),
        /** An alias of the old server, and no name of the new server is known to point it at. */
        ALIAS_LEFT(false, true, "move_server_make_alias"),
        /**
         * The name had no record of its own and its zone's wildcard answered it with the old server's address: it got
         * a record of its own pointing at the new one, which stops the wildcard for every type of it.
         */
        OWN_RECORD(true, false, "move_server_own_record"),
        /** A dynamic DNS token keeps the record: its owner points it, left as it is. */
        DYNAMIC(false, true, "move_server_dynamic_left"),
        /** The record writers refused the change under the identity the settle ran as: nothing of the name changed. */
        REFUSED(false, true, "move_server_repoint_refused"),
        /** No server of the cluster holds the name's zone. */
        OUTSIDE(false, true, "move_server_point_elsewhere");

        final boolean repointed;
        final boolean person;
        final @Nullable String words;

        AddressChange(boolean repointed, boolean person, @Nullable String words) {
            this.repointed = repointed;
            this.person = person;
            this.words = words;
        }

        @NonNull String token() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** @throws TypedFormatException for a change this build does not know */
        static @NonNull AddressChange of(@NonNull String token, @NonNull String path) {
            for (AddressChange change : values()) {
                if (change.token().equals(token)) {
                    return change;
                }
            }
            throw new TypedFormatException(path, "an unknown address change '" + token + "'");
        }
    }

    /**
     * Refuses an address this server already routes: the move would land a second claim on it. The addresses of what
     * a move away left of this very app in the trash here, the containers that went along with it included, are its
     * own, never a claim against it coming back; one of a site in the trash here serves nothing, and the refusal says
     * where it is and how it is freed.
     * @param leftoverId the record a move away left of the app here, null for none
     * @throws Violations naming the address
     */
    static void requireAddressFree(@NonNull String hostname, @Nullable Integer leftoverId) {
        requireAddressFree(hostname, leftoverId, null);
    }

    /**
     * {@link #requireAddressFree(String, Integer)} for an app's or an address of its own's leftover.
     *
     * @param leftoverSiteId what a move away left of the address of its own here, null for none
     */
    static void requireAddressFree(@NonNull String hostname, @Nullable Integer leftoverId,
                                   @Nullable Integer leftoverSiteId) {
        Set<Object> own = new HashSet<>();
        if (leftoverId != null) {
            own.addAll(MovedSites.sitesOf(leftoverId));
            // The containers that run its image moved along, their names with them (MovedFollowers.leftovers).
            for (int follower : MovedFollowers.leftovers(leftoverId)) {
                own.addAll(MovedSites.sitesOf(follower));
            }
        }
        if (leftoverSiteId != null) {
            own.add(leftoverSiteId);
        }
        for (Row domain : Models.get(SiteDomainModel.class).find().noCache()
                .where(SiteDomainModel.HOSTNAME.eq(hostname)).all()) {
            Object siteId = domain.get(SiteDomainModel.SITE_ID);
            if (own.contains(siteId)) {
                continue;
            }
            Row site = siteId == null ? null : Models.get(SiteModel.class).find().withTrashed().noCache()
                .where(SiteModel.ID.eq((Integer) siteId)).first();
            if (site != null && SiteModel.SOFT_DELETE.isTrashed(site)) {
                throw Violations.ofForm(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_address_in_trash")
                    .withArg("address", hostname).withArg("site", String.valueOf((Object) site.get(SiteModel.NAME)))
                    .withArg("server", LinkedServers.ownName()));
            }
            throw Violations.ofForm(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_address_taken")
                .withArg("address", hostname));
        }
    }

    /**
     * Repoints this server's records of the moved names, for the master.
     *
     * AIDEV-NOTE: IPv4 first, then IPv6 by what IPv4 left: an A record is never removed (with the new server's IPv4
     * unknown the name stays where it was and a person is told), and the old server's AAAA goes only when the same
     * pass left the name an A record that reaches the new server. A record a dynamic DNS token keeps is its owner's:
     * left as it is and said. Every write goes through the record writers ({@link DnsRecordSets#applyMoved}) under the
     * identity the settle runs as, so a name that identity may not change is told to a person, never forced.
     *
     * @param body {@code names}; {@code from_v4}, {@code from_v6} and {@code from_host} of the server the app left;
     *             {@code to_v4}, {@code to_v6} and {@code to_host} of the one it runs on
     * @return {@code names}: each name whose zone this server is the primary of, with its {@code changes} and the
     *         {@code ttl} in seconds of its address records, as long as a resolver may keep its old answer
     * @throws TypedFormatException for a body this build does not read
     */
    static @NonNull Map<String, Object> here(@NonNull Map<String, Object> body) {
        String path = "repoint";
        String fromV4 = Tree.optionalString(body, "from_v4", path);
        String fromV6 = Tree.optionalString(body, "from_v6", path);
        String toV4 = Tree.optionalString(body, "to_v4", path);
        String toV6 = Tree.optionalString(body, "to_v6", path);
        String fromHost = hostName(Tree.optionalString(body, "from_host", path));
        String toHost = hostName(Tree.optionalString(body, "to_host", path));
        List<Map<String, Object>> held = new ArrayList<>();
        DnsRecordModel records = Models.get(DnsRecordModel.class);
        for (String asked : Tree.stringList(body, "names", path)) {
            String name = DnsNames.canonicalName(asked);
            Row zone = zoneOf(name);
            if (zone == null) {
                continue;
            }
            String owner = owner(zone, name);
            Set<String> changes = new LinkedHashSet<>();
            List<Row> own = records.find().noCache().where(DnsRecordModel.ZONE_ID.eq(zone.get(DnsZoneModel.ID)))
                .where(DnsRecordModel.NAME.eq(owner)).all();
            // Per type, what the name's records hold once the move is through, in the order they are stored.
            Map<String, List<DnsRecordSets.MovedValue>> after = new LinkedHashMap<>();
            Map<String, Integer> ttls = new LinkedHashMap<>();
            Set<String> touched = new LinkedHashSet<>();
            if (own.isEmpty()) {
                ownRecord(records, zone, name, fromV4, fromV6, toV4, toV6, changes, after, ttls, touched);
            }
            boolean reachesTarget = toV4 != null && own.stream().anyMatch(record ->
                DnsRecordModel.TYPE_A.equals(record.get(DnsRecordModel.TYPE)) && !dynamic(record)
                    && (toV4.equals(valueOf(record)) || valueOf(record).equals(fromV4)));
            for (Row record : own) {
                String type = record.get(DnsRecordModel.TYPE);
                String value = valueOf(record);
                String to = null;
                AddressChange change;
                if (DnsRecordModel.TYPE_A.equals(type) || DnsRecordModel.TYPE_AAAA.equals(type)) {
                    boolean v4 = DnsRecordModel.TYPE_A.equals(type);
                    String from = v4 ? fromV4 : fromV6;
                    String target = v4 ? toV4 : toV6;
                    if (target != null && target.equals(value)) {
                        change = AddressChange.REPOINTED;
                    } else if (from == null || !from.equals(value)) {
                        change = AddressChange.ELSEWHERE;
                    } else if (dynamic(record)) {
                        change = AddressChange.DYNAMIC;
                    } else if (target != null) {
                        change = AddressChange.REPOINTED;
                        to = target;
                    } else {
                        change = !v4 && reachesTarget ? AddressChange.REMOVED : AddressChange.UNADDRESSED;
                    }
                } else if (DnsRecordModel.TYPE_CNAME.equals(type)) {
                    String alias = hostName(value);
                    boolean ofOld = fromHost != null && fromHost.equals(alias);
                    change = ofOld ? (toHost == null ? AddressChange.ALIAS_LEFT : AddressChange.ALIASED)
                        : toHost != null && toHost.equals(alias) ? AddressChange.ALIASED : AddressChange.ELSEWHERE;
                    to = ofOld && toHost != null ? (value.endsWith(".") ? toHost + "." : toHost) : null;
                } else {
                    continue;
                }
                changes.add(change.token());
                List<DnsRecordSets.MovedValue> values = after.computeIfAbsent(type, kept -> new ArrayList<>());
                ttls.putIfAbsent(type, record.get(DnsRecordModel.TTL));
                boolean enabled = !Boolean.FALSE.equals(record.get(DnsRecordModel.ENABLED));
                if (change == AddressChange.REMOVED) {
                    touched.add(type);
                } else if (to != null) {
                    values.add(new DnsRecordSets.MovedValue(to, enabled, value));
                    touched.add(type);
                } else {
                    values.add(new DnsRecordSets.MovedValue(value, enabled, null));
                }
            }
            List<DnsRecordSets.MovedSet> sets = new ArrayList<>();
            for (String type : touched) {
                sets.add(new DnsRecordSets.MovedSet(owner, type, ttls.get(type), after.get(type)));
            }
            if (!sets.isEmpty()) {
                try {
                    DnsRecordSets.applyMoved(zone, sets, writer());
                    Blast.log("DNS: a moved app's address", name, "now", changes);
                } catch (RuntimeException refused) {
                    Blast.log("DNS: a moved app's address", name, "was not repointed -",
                        HohenheimViolations.reasonOf(refused));
                    changes.clear();
                    changes.add(AddressChange.REFUSED.token());
                }
            }
            Map<String, Object> reported = new LinkedHashMap<>();
            reported.put("name", name);
            reported.put("changes", List.copyOf(changes));
            Integer ttl = cachedFor(records, zone, name, own);
            if (ttl != null) {
                reported.put("ttl", ttl);
            }
            held.add(reported);
        }
        return Map.of("names", held);
    }

    /** @return the longest time in seconds a resolver keeps an address answer of the name, null when none answers */
    private static @Nullable Integer cachedFor(@NonNull DnsRecordModel records, @NonNull Row zone, @NonNull String name,
                                              @NonNull List<Row> own) {
        Integer longest = null;
        for (Row record : own.isEmpty() ? wildcardOf(records, zone, name) : own) {
            String type = record.get(DnsRecordModel.TYPE);
            if (DnsRecordModel.TYPE_A.equals(type) || DnsRecordModel.TYPE_AAAA.equals(type)
                    || DnsRecordModel.TYPE_CNAME.equals(type)) {
                Integer stored = record.get(DnsRecordModel.TTL);
                int ttl = stored != null ? stored : DnsZoneModel.defaultTtlOf(zone);
                longest = longest == null ? ttl : Math.max(longest, ttl);
            }
        }
        return longest;
    }

    /**
     * Adds the address TTL one server reported of each name to what the cluster knows, the longest kept.
     *
     * @throws TypedFormatException for a report this build does not read
     */
    static void mergeTtls(@NonNull Map<String, Integer> into, @NonNull Map<String, Object> reported) {
        readTtls(into, Tree.optionalList(reported, "names", "repointed"), "repointed.names");
    }

    /**
     * Reads a settle's report of how long each moved name's old address answer may be kept; a master of an older
     * build reports none.
     *
     * @return the TTL in seconds by name, for the names whose records were reported with one
     * @throws TypedFormatException for a report this build does not read
     */
    static @NonNull Map<String, Integer> ttls(@NonNull Map<String, Object> settled) {
        Map<String, Integer> ttls = new LinkedHashMap<>();
        readTtls(ttls, Tree.optionalList(settled, "addresses", "settled"), "settled.addresses");
        return ttls;
    }

    private static void readTtls(@NonNull Map<String, Integer> into, @NonNull List<Object> names,
                                 @NonNull String listPath) {
        for (int index = 0; index < names.size(); index++) {
            String path = Tree.index(listPath, index);
            Map<String, Object> entry = Tree.map(names.get(index), path);
            Object ttl = entry.get("ttl");
            if (ttl == null) {
                continue;
            }
            if (!(ttl instanceof Number seconds)) {
                throw new TypedFormatException(Tree.child(path, "ttl"), "a TTL that is no number");
            }
            into.merge(Tree.requiredString(entry, "name", path), seconds.intValue(), Math::max);
        }
    }

    /**
     * Adds what one server reported to what the cluster did of each name.
     *
     * @throws TypedFormatException for a report this build does not read
     */
    static void merge(@NonNull Map<String, Set<AddressChange>> into, @NonNull Map<String, Object> reported) {
        List<Object> names = Tree.optionalList(reported, "names", "repointed");
        for (int index = 0; index < names.size(); index++) {
            String path = Tree.index("repointed.names", index);
            Map<String, Object> entry = Tree.map(names.get(index), path);
            Set<AddressChange> changes = into.get(Tree.requiredString(entry, "name", path));
            if (changes == null) {
                continue;
            }
            for (String token : Tree.stringList(entry, "changes", path)) {
                changes.add(AddressChange.of(token, path));
            }
        }
    }

    /** @return the cluster's report of each name, as a settle answers it: a name no server holds is outside */
    static @NonNull List<Map<String, Object>> report(@NonNull Map<String, Set<AddressChange>> changes) {
        return report(changes, Map.of());
    }

    /**
     * @param ttls the address TTL in seconds of the names whose records a server of the cluster holds
     * @return the cluster's report of each name, as a settle answers it: a name no server holds is outside
     */
    static @NonNull List<Map<String, Object>> report(@NonNull Map<String, Set<AddressChange>> changes,
                                                     @NonNull Map<String, Integer> ttls) {
        List<Map<String, Object>> report = new ArrayList<>();
        for (Map.Entry<String, Set<AddressChange>> entry : changes.entrySet()) {
            Set<AddressChange> said = entry.getValue().isEmpty() ? Set.of(AddressChange.OUTSIDE) : entry.getValue();
            Map<String, Object> name = new LinkedHashMap<>();
            name.put("name", entry.getKey());
            name.put("changes", said.stream().map(AddressChange::token).toList());
            if (ttls.get(entry.getKey()) != null) {
                name.put("ttl", ttls.get(entry.getKey()));
            }
            report.add(name);
        }
        return report;
    }

    /**
     * Reads a settle's report of the moved names.
     *
     * @return each name with what became of it
     * @throws TypedFormatException for a report this build does not read
     */
    static @NonNull Map<String, Set<AddressChange>> read(@NonNull Map<String, Object> settled) {
        Map<String, Set<AddressChange>> changes = new LinkedHashMap<>();
        List<Object> names = Tree.optionalList(settled, "addresses", "settled");
        for (int index = 0; index < names.size(); index++) {
            String path = Tree.index("settled.addresses", index);
            Map<String, Object> entry = Tree.map(names.get(index), path);
            Set<AddressChange> said = new LinkedHashSet<>();
            for (String token : Tree.stringList(entry, "changes", path)) {
                said.add(AddressChange.of(token, path));
            }
            changes.put(Tree.requiredString(entry, "name", path), said);
        }
        return changes;
    }

    /**
     * The words of what a person must know of each moved name, in a move's outcome and its master's alert.
     *
     * @param server the name of the server the app runs on now
     * @param to     its addresses, or its name when none is known
     * @param from   the name of the server the app left, as an alias names it
     */
    static @NonNull List<Microcopy> lines(@NonNull Map<String, Set<AddressChange>> changes, @NonNull String server,
                                          @NonNull String to, @NonNull String from, boolean personOnly) {
        List<Microcopy> lines = new ArrayList<>();
        changes.forEach((name, said) -> {
            for (AddressChange change : said) {
                if (change.words != null && (change.person || !personOnly)) {
                    lines.add(HohenheimMicrocopy.INSTANCE_MIGRATE.of(change.words).withArg("address", name)
                        .withArg("server", server).withArg("to", to).withArg("from", from));
                }
            }
        });
        return lines;
    }

    /** @return the access the identity this runs under writes records with: its caller, else the system's own */
    private static @NonNull AccessContext writer() {
        AccessContext caller = ExecutionIdentity.currentCaller();
        return caller != null ? caller
            : AccessContext.system(Objects.requireNonNull(ExecutionIdentity.current(), "the settle's identity"));
    }

    /** @return whether a dynamic DNS token keeps the record's value */
    private static boolean dynamic(@NonNull Row record) {
        return DynamicDnsService.credentialFor(record.get(DnsRecordModel.ID)) != null;
    }

    private static @NonNull String valueOf(@NonNull Row record) {
        return String.valueOf((Object) record.get(DnsRecordModel.VALUE));
    }

    /**
     * Gives a name its zone's wildcard answers with the old server's address a record of its own at the new one.
     *
     * AIDEV-NOTE: Hohenheim's name server answers from a wildcard only for a name that does not exist as a node
     * (DnsResponder.answerFromWildcard, under the closest encloser), so the name's own A record stops the wildcard
     * for its AAAA too: an AAAA of its own is made only when the wildcard answers AAAA with the old server's address
     * and the new server has one. The wildcard itself is never touched.
     */
    private static void ownRecord(@NonNull DnsRecordModel records, @NonNull Row zone, @NonNull String name,
                                  @Nullable String fromV4, @Nullable String fromV6, @Nullable String toV4,
                                  @Nullable String toV6, @NonNull Set<String> changes,
                                  @NonNull Map<String, List<DnsRecordSets.MovedValue>> after,
                                  @NonNull Map<String, Integer> ttls, @NonNull Set<String> touched) {
        List<Row> wildcard = wildcardOf(records, zone, name);
        for (String type : List.of(DnsRecordModel.TYPE_A, DnsRecordModel.TYPE_AAAA)) {
            boolean v4 = DnsRecordModel.TYPE_A.equals(type);
            String from = v4 ? fromV4 : fromV6;
            String to = v4 ? toV4 : toV6;
            for (Row answer : wildcard) {
                if (!type.equals(answer.get(DnsRecordModel.TYPE))) {
                    continue;
                }
                if (from == null || !from.equals(valueOf(answer))) {
                    changes.add(AddressChange.ELSEWHERE.token());
                } else if (to == null) {
                    // An own A record would stop the wildcard's AAAA as well: with no IPv4 to give it, none is made.
                    changes.add(AddressChange.UNADDRESSED.token());
                } else if (v4 || touched.contains(DnsRecordModel.TYPE_A)) {
                    after.put(type, List.of(new DnsRecordSets.MovedValue(to, true, null)));
                    ttls.put(type, answer.get(DnsRecordModel.TTL));
                    touched.add(type);
                    changes.add(AddressChange.OWN_RECORD.token());
                    break;
                }
            }
        }
    }

    /** @return the zone a server here is the primary of that holds the name, the deepest; null for none */
    private static @Nullable Row zoneOf(@NonNull String name) {
        Row deepest = null;
        for (Row zone : Models.get(DnsZoneModel.class).find()
                .where(DnsZoneModel.ORIGIN.in(DnsNames.candidateOrigins(name))).all()) {
            if (deepest == null || String.valueOf((Object) zone.get(DnsZoneModel.ORIGIN)).length()
                    > String.valueOf((Object) deepest.get(DnsZoneModel.ORIGIN)).length()) {
                deepest = zone;
            }
        }
        return deepest == null || DnsZoneModel.ROLE_SECONDARY.equals(DnsZoneModel.roleOf(deepest)) ? null : deepest;
    }

    /** @return the records of the wildcard that answers the name in its zone, empty for none */
    private static @NonNull List<Row> wildcardOf(@NonNull DnsRecordModel records, @NonNull Row zone,
                                                 @NonNull String name) {
        String origin = String.valueOf((Object) zone.get(DnsZoneModel.ORIGIN));
        int zoneId = zone.get(DnsZoneModel.ID);
        String encloser = name;
        while (!encloser.equals(origin) && encloser.indexOf('.') > 0) {
            encloser = encloser.substring(encloser.indexOf('.') + 1);
            String parent = owner(zone, encloser);
            List<Row> wildcard = records.find().where(DnsRecordModel.ZONE_ID.eq(zoneId))
                .where(DnsRecordModel.NAME.eq(DnsNames.wildcardBelow(parent))).all();
            // The closest encloser decides: a wildcard below it answers, a node of its own without one ends the walk.
            if (!wildcard.isEmpty() || DnsNames.APEX.equals(parent) || records.find()
                    .where(DnsRecordModel.ZONE_ID.eq(zoneId)).where(DnsRecordModel.NAME.eq(parent)).count() > 0) {
                return wildcard;
            }
        }
        return List.of();
    }

    /** @return the name's owner in the zone, as its records name it */
    private static @NonNull String owner(@NonNull Row zone, @NonNull String name) {
        return Objects.requireNonNullElse(DnsNames.relative(String.valueOf((Object) zone.get(DnsZoneModel.ORIGIN)),
            name), DnsNames.APEX);
    }

    private static @Nullable String hostName(@Nullable String name) {
        return name == null || name.isBlank() ? null : DnsNames.canonicalName(name);
    }
}
