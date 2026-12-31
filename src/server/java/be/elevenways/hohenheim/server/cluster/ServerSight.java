package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.model.KeptServerNameModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.RecordGrantModel;
import be.elevenways.zenit.auth.server.GrantableModel;
import be.elevenways.zenit.auth.server.OwnedGrants;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.history.HistoryAudiences;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.orm.query.criteria.IContainsCriteria;
import be.elevenways.zenit.common.orm.query.criteria.StartsWithCriteria;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.security.StandIn;
import be.elevenways.zenit.delivery.server.DeliveryModel;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import be.elevenways.zenit.server.peer.HeldRights;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * THE one decision of who sees a linked server: a server kept to people ({@link LinkedServerModel#KEPT_SINCE}) is
 * shown to those people alone, whatever anybody's role, and any other as rights decide.
 *
 * AIDEV-NOTE: the list is read as the stored grants of persons, never asked as a capability: an administrator's
 * {@code *} and {@code cap:*} hold every capability and would open it. It is a gate in FRONT of rights: being on it
 * gives nothing but sight. Every reader that draws, counts or names a linked server for somebody goes through here
 * (guarded by ServerSightGuardTest); the link's own machinery alone reads {@link LinkedServers#all()}.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ServerSight {

    /** The one cell of a server's people: this person sees it. */
    public static final String SEE = "see";

    /** The one writer of a server's people: no sharing surface changes them. */
    private static final OwnedGrants PEOPLE = OwnedGrants.ofPeople();

    private ServerSight() {
    }

    /** @return the declaration of linked servers as grantable, written here alone */
    public static @NonNull GrantableModel grantable() {
        return GrantableModel.of(LinkedServerModel.MODEL_ID).writtenOnlyBy(PEOPLE);
    }

    /** The Servers list's row of a linked server, which its operations record as their subject. */
    public static final Identifier ROW = HohenheimIds.id("linked_server_row");

    /**
     * What stands before a name in a stored message, its first word aside. What follows the name is not asked, so a
     * longer word that begins like it is kept back too; a colon is left out, since every alert's key holds "hohenheim:".
     */
    private static final List<String> BEFORE_A_NAME = List.of(" ", "(", "[", "'", "“", "„", "\"", "\n", "\\n");

    /**
     * Declares who is told what happened to a linked server and what was sent about one: whom it is shown, the
     * installation-wide log and the log of deliveries included.
     *
     * AIDEV-NOTE: once a server is removed nobody is told its history: whom it was kept to went with it.
     */
    public static void keepHistory() {
        HistoryAudiences.register(LinkedServerModel.MODEL_ID, ServerSight::told, ROW);
        // Every list, page and code of deliveries follows this one too (zenit-delivery's DeliverySources.TOLD).
        HistoryAudiences.register(DeliveryModel.MODEL_ID, ServerSight::deliveriesTold);
        // Each reader's own inbox is theirs (Alerts.takeBackOf); this is what the log says of everybody's.
        HistoryAudiences.register(NotificationInboxModel.MODEL_ID, ServerSight::itemsTold);
    }

    /**
     * AIDEV-NOTE: a delivery names no record in a column, so its content is searched, as DeliveryRetention.forget
     * does: for the id every alert about a server carries in its repeat key, and for the name, which a copy to a
     * channel and an alert beside a server hold alone. Once its content is removed only its event is left, so one
     * that is about linked servers is then told to nobody some server is kept from (unknown is closed).
     */
    private static @NonNull Criteria deliveriesTold(@NonNull AccessContext reader) {
        Hidden hidden = hiddenFrom(reader);
        if (hidden.isNothing()) {
            return HistoryAudiences.EVERY_RECORD;
        }
        List<Criteria> kept = new ArrayList<>();
        for (String id : hidden.ids()) {
            kept.add(DeliveryModel.PAYLOAD.icontains(id));
        }
        for (String name : hidden.names()) {
            String quoted = Zenit.DRY.toJson(name);
            for (String before : BEFORE_A_NAME) {
                kept.add(DeliveryModel.PAYLOAD.icontains(before + quoted.substring(1, quoted.length() - 1)));
            }
        }
        kept.add(Criteria.and(DeliveryModel.CONTENT_REMOVED_AT.isNotNull(), DeliveryModel.NOTIFICATION_KEY.in(
            Arrays.stream(NotificationEvents.values()).filter(NotificationEvents::aboutLinkedServers)
                .map(event -> HohenheimIds.id(event.token()).toString()).toList())));
        return Criteria.not(Criteria.anyOf(kept));
    }

    /** {@link #deliveriesTold} for the inbox items those deliveries became. */
    private static @NonNull Criteria itemsTold(@NonNull AccessContext reader) {
        Hidden hidden = hiddenFrom(reader);
        if (hidden.isNothing()) {
            return HistoryAudiences.EVERY_RECORD;
        }
        List<Criteria> kept = new ArrayList<>();
        for (String id : hidden.ids()) {
            kept.add(NotificationInboxModel.REPEAT_KEY.icontains(id));
        }
        for (String name : hidden.names()) {
            for (Field<String, String> words : List.<Field<String, String>>of(NotificationInboxModel.TITLE,
                    NotificationInboxModel.BODY)) {
                kept.add(new StartsWithCriteria<>(words, name));
                BEFORE_A_NAME.forEach(before -> kept.add(new IContainsCriteria<>(words, before + name)));
            }
        }
        return Criteria.not(Criteria.anyOf(kept));
    }

    /** What stored words may hold of the servers a reader is not shown: their ids, and names no shown server has. */
    private record Hidden(@NonNull List<String> ids, @NonNull Set<String> names) {

        boolean isNothing() {
            return this.ids.isEmpty() && this.names.isEmpty();
        }
    }

    private static @NonNull Hidden hiddenFrom(@NonNull AccessContext reader) {
        List<Row> shown = shown(reader);
        Set<UUID> known = new HashSet<>();
        shown.forEach(server -> known.add(server.get(LinkedServerModel.ID)));
        return new Hidden(LinkedServers.all().stream().map(server -> server.get(LinkedServerModel.ID))
            .filter(id -> !known.contains(id)).map(UUID::toString).toList(), hiddenNames(shown));
    }

    /** @return every name kept from a reader shown these servers: those of the others, and of kept ones since removed */
    private static @NonNull Set<String> hiddenNames(@NonNull List<Row> shown) {
        Set<String> hidden = removedNames();
        shown.forEach(server -> hidden.remove(server.get(LinkedServerModel.NAME)));
        hidden.addAll(namesBut(shown));
        return hidden;
    }

    private static @NonNull Criteria told(@NonNull AccessContext reader) {
        List<UUID> ids = shown(reader).stream().map(server -> server.get(LinkedServerModel.ID)).toList();
        return ids.isEmpty() ? Criteria.none() : LinkedServerModel.ID.in(ids);
    }

    /** @return whom the current work is done for, null for the system's own work and for nobody */
    static @Nullable AccessContext viewer() {
        AccessContext caller = ExecutionIdentity.currentCaller();
        if (caller != null) {
            return caller;
        }
        ExecutionIdentity identity = ExecutionIdentity.current();
        return identity == null ? null : identity.onBehalfOfCaller();
    }

    /**
     * AIDEV-NOTE: work declared as the system's own is shown the servers that are NOT kept and never a kept one, so
     * nothing it writes, counts or sends names one; the link's machinery, which must reach a kept server too, reads
     * {@link LinkedServers#all()}. Work with no identity at all is shown nothing.
     *
     * @return the linked servers whom the current work is done for is shown, by name; none for nobody
     */
    public static @NonNull List<Row> shown() {
        AccessContext reader = viewer();
        return reader != null || !ExecutionIdentity.isSystem() ? shown(reader)
            : LinkedServers.all().stream().filter(server -> !kept(server)).toList();
    }

    /** @return the linked servers a reader is shown, by name: two reads, whatever their number */
    public static @NonNull List<Row> shown(@Nullable AccessContext reader) {
        // Whose things the grants reach is reached(): a server's own row is an administrator's to see.
        if (reader == null || !HohenheimAccess.isAdmin(reader)) {
            return List.of();
        }
        return among(LinkedServers.all(), reader);
    }

    /** @return whether a kept server is among those a reader is shown */
    public static boolean showsKept(@Nullable AccessContext reader) {
        return shown(reader).stream().anyMatch(ServerSight::kept);
    }

    /**
     * THE condition of what opens Hohenheim's own keys, and with them every linked server: asked by the recovery
     * archive's sealing and by a system container whose root is the machine's.
     *
     * @return whether a server is kept from whom the current work is done for, as from anybody who is no administrator
     *         and from work that says of nobody whose it is; false for the system's own work and where nothing is kept
     */
    public static boolean keptFromActor() {
        AccessContext actor = viewer();
        if (actor == null && ExecutionIdentity.isSystem()) {
            return false;
        }
        boolean admin = actor != null && HohenheimAccess.isAdmin(actor);
        return LinkedServers.all().stream().anyMatch(server -> kept(server) && !(admin && opens(server, actor)));
    }

    /** @return the servers of {@link #shown(AccessContext)} this one manages */
    static @NonNull List<Row> managed(@Nullable AccessContext reader) {
        return shown(reader).stream().filter(server -> LinkedServers.roleOf(server) == LinkRole.MANAGES).toList();
    }

    /** @return the linked server with this id, null for none and, the same, for one the current work is not shown */
    public static @Nullable Row byId(@NonNull UUID id) {
        AccessContext reader = viewer();
        if (reader != null) {
            return byId(id, reader);
        }
        Row server = LinkedServers.byId(id);
        return server != null && ExecutionIdentity.isSystem() && !kept(server) ? server : null;
    }

    /** @return the linked server with this id, null for none and, the same, for one this reader is not shown */
    public static @Nullable Row byId(@NonNull UUID id, @NonNull AccessContext reader) {
        Row server = LinkedServers.byId(id);
        return server != null && HohenheimAccess.isAdmin(reader) && opens(server, reader) ? server : null;
    }

    /**
     * The servers whose things the grants of this one reach for a reader: for an administrator the ones they are shown,
     * for anybody else those on which something is given to them or to a project of theirs, a kept one only when they
     * are among its people too.
     *
     * AIDEV-NOTE: this answers whose THINGS a list, a code or a call may be about, each thing then judged by itself
     * (core HeldRights). {@link #shown} stays the administrator's: it opens a server's own row, state and history.
     *
     * @return the servers this one manages, by name
     */
    static @NonNull List<Row> reached(@NonNull AccessContext reader) {
        if (HohenheimAccess.isAdmin(reader)) {
            return managed(reader);
        }
        if (reader.accountId() == null) {
            return List.of();
        }
        Map<String, Row> servers = new LinkedHashMap<>();
        for (Row server : LinkedServers.all()) {
            if (LinkedServers.roleOf(server) == LinkRole.MANAGES) {
                servers.put(ClusterRecords.peerKey(server), server);
            }
        }
        Set<String> given = HeldRights.given(servers.keySet(), reader).keySet();
        servers.keySet().retainAll(given);
        return among(List.copyOf(servers.values()), reader);
    }

    /** @return {@link #reached(AccessContext)} for whom the current work is done, the system's as {@link #managed()} */
    public static @NonNull List<Row> reached() {
        AccessContext reader = viewer();
        return reader == null ? managed() : reached(reader);
    }

    /** @return the servers this one manages whom the current work is done for is shown, by name */
    public static @NonNull List<Row> managed() {
        return shown().stream().filter(server -> LinkedServers.roleOf(server) == LinkRole.MANAGES).toList();
    }

    /** @return the names of the linked servers whom the current work is done for is not shown */
    public static @NonNull Set<String> hiddenNames() {
        return namesBut(shown());
    }

    /** @return {@link #hiddenNames()} and the names of servers that were kept when they were removed */
    public static @NonNull Set<String> hiddenNamesEver() {
        return hiddenNames(shown());
    }

    private static @NonNull Set<String> namesBut(@NonNull List<Row> shown) {
        Set<String> names = new HashSet<>();
        LinkedServers.all().forEach(server -> names.add(server.get(LinkedServerModel.NAME)));
        shown.forEach(server -> names.remove(server.get(LinkedServerModel.NAME)));
        return names;
    }

    /**
     * THE name of a server of the cluster as the words of a record say it to whom the current work is done for: its
     * name while they are shown it, else "another server", which is also said of one this server no longer knows.
     *
     * @param identity its controller identity, null where only its name was kept
     * @param name     its name as kept, null when none was
     */
    public static @NonNull Microcopy told(@Nullable String identity, @Nullable String name) {
        if (identity != null ? identity.equals(ControllerIdentity.token()) : LinkedServers.ownName().equals(name)) {
            return Microcopy.literal(LinkedServers.ownName());
        }
        for (Row server : shown()) {
            String its = server.get(LinkedServerModel.NAME);
            if (identity != null ? identity.equals(server.get(LinkedServerModel.REMOTE_TOKEN)) : its.equals(name)) {
                return Microcopy.literal(its);
            }
        }
        return unnamed();
    }

    private static @NonNull Microcopy unnamed() {
        return HohenheimMicrocopy.LINKED_SERVER.of("linked_server_unnamed");
    }

    /**
     * What this master calls a server on the wire to a server it manages, which cannot know who may be told its name.
     *
     * AIDEV-NOTE: a fixed word, not a sentence: every reader of stored words says it in their language
     * ({@link #wordsTold}), and an older build prints it as it is.
     */
    static final String UNNAMED = "another server";

    /** @return the name of a linked server as this master tells it to a server it manages */
    static @NonNull String nameToOthers(@NonNull Row server) {
        return kept(server) ? UNNAMED : server.get(LinkedServerModel.NAME);
    }

    /** @return words a kept server said, without its name, for a server this master manages; any other's unchanged */
    static @NonNull Microcopy wordsToOthers(@NonNull Row server, @NonNull Microcopy words) {
        return kept(server) ? words.mapMessages(naming(Set.of(server.get(LinkedServerModel.NAME)))) : words;
    }

    /**
     * @return words this server says to one that is not told its name, as its master ordered: its own name is
     *         "another server" in them
     */
    static @NonNull Microcopy withoutOwnName(@NonNull Microcopy words) {
        return words.mapMessages(naming(Set.of(LinkedServers.ownName())));
    }

    /** Remembers the name of a server that is kept while it is removed, inside the transaction that removes its row. */
    static void removed(@NonNull Row server) {
        String name = server.get(LinkedServerModel.NAME);
        KeptServerNameModel names = Models.get(KeptServerNameModel.class);
        if (!kept(server) || names.find().where(KeptServerNameModel.NAME.eq(name)).first() != null) {
            return;
        }
        Row row = names.createEmptyRow();
        row.set(KeptServerNameModel.NAME, name);
        names.save(row);
    }

    /**
     * The rule of words kept before anyone knew who reads them (a run's steps): every name of a server the reader is
     * not shown is "another server" in them.
     *
     * AIDEV-NOTE: by the names of the servers linked now and of those kept when they were removed ({@link #removed}),
     * as whole words, in a message's own text and in what it was given: a refusal another server sent holds that
     * server's name as plain text. A name the reader is shown on a server linked now is never withheld.
     */
    public static @NonNull UnaryOperator<Microcopy> wordsTold(@NonNull AccessContext reader) {
        Set<String> hidden = hiddenNames(shown(reader));
        hidden.add(UNNAMED);
        return naming(hidden);
    }

    /**
     * {@link #wordsTold} for the words of who asked an address from outside, which anybody the address is theirs reads:
     * a server that asks for others is no secret, so only one kept to people the reader is not among is "another
     * server" in them, for what it asked before it was kept.
     *
     * @param reader null for the system's own words
     */
    public static @NonNull UnaryOperator<Microcopy> askersTold(@Nullable AccessContext reader) {
        List<Row> servers = LinkedServers.all();
        boolean administrator = reader != null && HohenheimAccess.isAdmin(reader);
        List<Row> named = administrator ? among(servers, reader)
            : servers.stream().filter(server -> !kept(server)).toList();
        Set<String> hidden = removedNames();
        servers.forEach(server -> hidden.add(server.get(LinkedServerModel.NAME)));
        named.forEach(server -> hidden.remove(server.get(LinkedServerModel.NAME)));
        return hidden.isEmpty() ? UnaryOperator.identity() : naming(hidden);
    }

    /** @return the names of the servers that were kept to people when they were removed ({@link #removed}) */
    private static @NonNull Set<String> removedNames() {
        Set<String> names = new HashSet<>();
        Models.get(KeptServerNameModel.class).find().all()
            .forEach(removed -> names.add(removed.get(KeptServerNameModel.NAME)));
        return names;
    }

    /** @return the change that says "another server" for each of the names in a message */
    private static @NonNull UnaryOperator<Microcopy> naming(@NonNull Set<String> hidden) {
        List<String> longestFirst = new ArrayList<>(hidden);
        longestFirst.sort(Comparator.comparingInt(String::length).reversed());
        Pattern names = Pattern.compile("(?<![\\p{L}\\p{N}])(?:" + String.join("|",
            longestFirst.stream().map(Pattern::quote).toList()) + ")(?![\\p{L}\\p{N}])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        return words -> without(words, names);
    }

    private static @NonNull Microcopy without(@NonNull Microcopy words, @NonNull Pattern names) {
        if (words.isLiteral()) {
            return withoutIn(words.key(), names);
        }
        Microcopy changed = words;
        for (Map.Entry<String, Object> given : words.args().asMap().entrySet()) {
            if (given.getValue() instanceof CharSequence text && names.matcher(text).find()) {
                changed = changed.withArg(given.getKey(), withoutIn(text.toString(), names));
            } else if (given.getValue() instanceof Microcopy said) {
                Microcopy told = said.mapMessages(each -> without(each, names));
                changed = told == said ? changed : changed.withArg(given.getKey(), told);
            } else if (given.getValue() instanceof List<?> listed
                    && listed.stream().allMatch(Microcopy.class::isInstance)) {
                changed = changed.withArg(given.getKey(), listed.stream()
                    .map(each -> ((Microcopy) each).mapMessages(part -> without(part, names))).toList());
            }
        }
        return changed;
    }

    private static @NonNull Microcopy withoutIn(@NonNull String text, @NonNull Pattern names) {
        List<Microcopy> parts = new ArrayList<>();
        Matcher found = names.matcher(text);
        int from = 0;
        while (found.find()) {
            parts.add(Microcopy.literal(text.substring(from, found.start())));
            parts.add(unnamed());
            from = found.end();
        }
        parts.add(Microcopy.literal(text.substring(from)));
        return Microcopy.concat(parts);
    }

    /** @return whether a server's list of people lets this reader past it; what is behind it is their rights' */
    static boolean opens(@NonNull Row server, @NonNull AccessContext reader) {
        return !among(List.of(server), reader).isEmpty();
    }

    private static @NonNull List<Row> among(@NonNull List<Row> servers, @NonNull AccessContext reader) {
        Map<UUID, Set<UUID>> people = peopleOf(servers);
        if (people.isEmpty()) {
            return servers;
        }
        Set<UUID> eyes = eyesOf(reader);
        List<Row> open = new ArrayList<>();
        for (Row server : servers) {
            Set<UUID> kept = people.get(server.get(LinkedServerModel.ID));
            if (kept == null || !eyes.isEmpty() && kept.containsAll(eyes)) {
                open.add(server);
            }
        }
        return open;
    }

    /** @return the accounts that read along: the reader's, and whoever stands in as them; none for no account */
    private static @NonNull Set<UUID> eyesOf(@NonNull AccessContext reader) {
        UUID person = reader.accountId();
        if (person == null) {
            return Set.of();
        }
        StandIn standIn = StandIn.of(reader.principal());
        if (standIn == null) {
            return Set.of(person);
        }
        // An operator that is no account is nobody on any list.
        UUID operator = AccessContext.detached(standIn.operator()).accountId();
        return operator == null ? Set.of() : new HashSet<>(List.of(person, operator));
    }

    /** @return whether a server is kept to its people */
    public static boolean kept(@NonNull Row server) {
        return server.get(LinkedServerModel.KEPT_SINCE) != null;
    }

    /** @return the people of each of these servers that is kept, by its id: one read, none when none is kept */
    public static @NonNull Map<UUID, Set<UUID>> peopleOf(@NonNull List<Row> servers) {
        Map<UUID, Set<UUID>> people = new HashMap<>();
        for (Row server : servers) {
            if (kept(server)) {
                people.put(server.get(LinkedServerModel.ID), new HashSet<>());
            }
        }
        if (people.isEmpty()) {
            return people;
        }
        for (Row grant : RecordGrants.listForRecords(LinkedServerModel.MODEL_ID, people.keySet())) {
            Set<UUID> its = people.get(UUID.fromString(grant.get(RecordGrantModel.RECORD_ID)));
            if (its != null && SEE.equals(grant.get(RecordGrantModel.CAPABILITY))
                    && GrantSubjectType.USER.key().equals(grant.get(RecordGrantModel.SUBJECT_TYPE))
                    && Boolean.TRUE.equals(grant.get(RecordGrantModel.VALUE)) && RecordGrants.inForce(grant)) {
                its.add(grant.get(RecordGrantModel.SUBJECT_ID));
            }
        }
        return people;
    }

    /** @return whether this server keeps any linked server to chosen people, whoever asks: for what guards them all */
    static boolean keepsAny() {
        return LinkedServers.all().stream().anyMatch(ServerSight::kept);
    }

    /** @return whom alone a server is kept to, null for one that is not kept */
    public static @Nullable Set<UUID> keptTo(@NonNull Row server) {
        return peopleOf(List.of(server)).get(server.get(LinkedServerModel.ID));
    }

    /** @return whether a new server can be kept to whoever adds it: an account, signed in as itself */
    public static boolean mayKeep(@Nullable AccessContext adder) {
        return adder != null && adder.accountId() != null && StandIn.of(adder.principal()) == null;
    }

    /**
     * Keeps a new server to the person adding it, inside the transaction that makes its row.
     *
     * @throws IllegalStateException when no account adds it: a server nobody sees could never be opened again
     */
    static void keepNew(@NonNull UUID server, @NonNull AccessContext adder) {
        UUID person = adder.accountId();
        if (person == null || !mayKeep(adder)) {
            throw new IllegalStateException("only a person signed in as themselves keeps a server to themselves");
        }
        PEOPLE.setCells(adder, LinkedServerModel.MODEL_ID, server, GrantSubjectType.USER, person,
            Map.of(SEE, Boolean.TRUE));
    }

    /** Writes the people of a server as {@link ServerPeople#change} judged them, inside its transaction. */
    static void write(@NonNull AccessContext actor, @NonNull UUID server, @NonNull Set<UUID> before,
                      @NonNull Set<UUID> after) {
        for (UUID person : after) {
            if (!before.contains(person)) {
                PEOPLE.setCells(actor, LinkedServerModel.MODEL_ID, server, GrantSubjectType.USER, person,
                    Map.of(SEE, Boolean.TRUE));
            }
        }
        Map<String, Boolean> none = new HashMap<>();
        none.put(SEE, null);
        for (UUID person : before) {
            if (!after.contains(person)) {
                PEOPLE.setCells(actor, LinkedServerModel.MODEL_ID, server, GrantSubjectType.USER, person, none);
            }
        }
    }

}
