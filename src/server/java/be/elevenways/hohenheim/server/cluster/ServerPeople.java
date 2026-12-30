package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.cluster.ServerPeopleCard.Person;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.WatchedThingModel;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.AccountRows;
import be.elevenways.zenit.auth.server.AccountSight;
import be.elevenways.zenit.auth.server.AdministratorGuard;
import be.elevenways.zenit.auth.server.PermissionHolders;
import be.elevenways.zenit.auth.server.remote.RemoteAccountPolicy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.protoblast.common.time.Now;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * THE one change of who sees a linked server ({@link #change}), and the rule that nobody gets past it through another
 * person's account ({@link #SIGHT}).
 *
 * AIDEV-NOTE: a server a person may not know of is answered as an unknown one, and an act on somebody who sees it with
 * the one refusal of {@link AccountSight#refusal()}, never with words of this class: these name the server.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ServerPeople {

    /** What accounts and rights are held to: installed once at boot. */
    public static final AccountSight SIGHT = new AccountSight() {
        @Override
        public @NonNull Judged of(@Nullable AccessContext actor, @NonNull Collection<UUID> accounts) {
            return judged(actor, accounts);
        }

        @Override
        public @NonNull Watch watch(@Nullable AccessContext actor) {
            return watched(actor);
        }
    };

    private ServerPeople() {
    }

    /**
     * Changes who sees a server, as somebody who sees it: kept to people or open to whoever has the rights, and people
     * added and taken off, all of it one change. A server newly kept is kept to whoever does it and who they add.
     * Everybody who saw it or sees it now hears of it once in their inbox, and what the inbox of who no longer sees it
     * says of it is taken back.
     *
     * @param keep   true to keep it to people, false to open it, null to leave that
     * @param add    the accounts of the people who see it from now on
     * @param remove the accounts of the people who no longer do
     * @return whether anything changed
     * @throws DomainRefusal for a server the actor is not shown (as an unknown one), for somebody who is not signed in
     *                       as themselves, and for a change that leaves no administrator among its people
     */
    public static boolean change(@NonNull UUID id, @NonNull AccessContext actor, @Nullable Boolean keep,
                                 @NonNull Collection<UUID> add, @NonNull Collection<UUID> remove) {
        return Models.get(LinkedServerModel.class).getResolvedDatasource().inTransaction(() -> {
            // With every change of an account or of rights: the last administrator is judged by one of them at a time.
            AdministratorGuard.holdAdministrators();
            Row server = ServerSight.byId(id, actor);
            if (server == null) {
                throw new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "no linked server this person knows of");
            }
            if (!ServerSight.mayKeep(actor)) {
                throw refused("linked_server_kept_by_person", server);
            }
            Set<UUID> before = ServerSight.keptTo(server);
            Set<UUID> after = before == null ? null : new HashSet<>(before);
            if (Boolean.FALSE.equals(keep)) {
                after = null;
            } else if (Boolean.TRUE.equals(keep) && after == null) {
                after = new HashSet<>(Set.of(actor.accountId()));
            }
            if (after == null && !(add.isEmpty() && remove.isEmpty())) {
                throw refused("linked_server_open_has_no_people", server);
            }
            if (after != null) {
                for (UUID person : add) {
                    if (after.add(person) && !isPerson(person)) {
                        throw refused("linked_server_people_only", server);
                    }
                }
                after.removeAll(new HashSet<>(remove));
            }
            if (before == null ? after == null : before.equals(after)) {
                return false;
            }
            Set<UUID> administrators = administrators();
            if (after != null && administrators.stream().noneMatch(after::contains)) {
                throw refused("linked_server_last_person", server);
            }
            record(id, actor, before, after);
            if ((before == null) != (after == null)) {
                server.set(LinkedServerModel.KEPT_SINCE, after == null ? null : Now.instant());
                Models.get(LinkedServerModel.class).save(server);
                if (after != null) {
                    // It asks for nobody else from now on (CheckRounds): what it alone asked, the others ask.
                    String name = server.get(LinkedServerModel.NAME);
                    Models.get(WatchedThingModel.class).find().where(WatchedThingModel.ASKED_FROM.eq(name))
                        .assign(WatchedThingModel.ASKED_FROM, null).updateAll();
                }
            }
            ServerSight.write(actor, id, before == null ? Set.of() : before, after == null ? Set.of() : after);
            Set<UUID> saw = before == null ? administrators : before;
            Set<UUID> see = after == null ? administrators : after;
            tell(server, actor, saw, see, before, after);
            return true;
        });
    }

    /** Puts the change on the server's history before it is written, as one line: only its people read it. */
    private static void record(@NonNull UUID id, @NonNull AccessContext actor, @Nullable Set<UUID> before,
                               @Nullable Set<UUID> after) {
        LinkedServerModel servers = Models.get(LinkedServerModel.class);
        if (after == null) {
            History.event(servers, id, Change.fact(HohenheimActivityAction.LINKED_SERVER_KEPT,
                Map.of(HohenheimActivityAction.OPENED_KEY, true)));
            return;
        }
        if (before == null) {
            History.event(servers, id, Change.fact(HohenheimActivityAction.LINKED_SERVER_KEPT,
                Map.of(HohenheimActivityAction.OPENED_KEY, false,
                    HohenheimActivityAction.PEOPLE_KEY, namesOf(AccountRows.byPrincipalIds(after), after))));
            return;
        }
        Set<UUID> added = without(after, before);
        Set<UUID> taken = without(before, after);
        Set<UUID> changed = new HashSet<>(added);
        changed.addAll(taken);
        Map<UUID, Row> people = AccountRows.byPrincipalIds(changed);
        Map<String, Object> said = new HashMap<>();
        said.put(HohenheimActivityAction.CHANGE_KEY, taken.isEmpty() ? "added" : added.isEmpty() ? "taken" : "both");
        if (!added.isEmpty()) {
            said.put(HohenheimActivityAction.ADDED_KEY, namesOf(people, added));
        }
        if (!taken.isEmpty()) {
            said.put(HohenheimActivityAction.TAKEN_OFF_KEY, namesOf(people, taken));
        }
        History.event(servers, id, Change.fact(HohenheimActivityAction.LINKED_SERVER_PERSON_CHANGED, said));
    }

    private static @NonNull Set<UUID> without(@NonNull Set<UUID> all, @NonNull Set<UUID> these) {
        Set<UUID> left = new HashSet<>(all);
        left.removeAll(these);
        return left;
    }

    /**
     * @return who sees a server now, in words, for somebody who is shown it
     * @throws DomainRefusal for one the reader is not shown, as for an unknown one
     */
    public static @NonNull Microcopy now(@NonNull UUID id, @NonNull AccessContext reader) {
        Row server = ServerSight.byId(id, reader);
        if (server == null) {
            throw new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "no linked server this person knows of");
        }
        Set<UUID> kept = ServerSight.keptTo(server);
        return kept == null ? HohenheimMicrocopy.LINKED_SERVER.of("linked_server_open_now")
            : peopleNow(AccountRows.byPrincipalIds(kept), kept);
    }

    private static @NonNull Microcopy peopleNow(@NonNull Map<UUID, Row> people, @NonNull Set<UUID> kept) {
        return HohenheimMicrocopy.ALERT.of("linked_server_people_now").withArg("people", namesOf(people, kept));
    }

    private static @NonNull String namesOf(@NonNull Map<UUID, Row> people, @NonNull Set<UUID> accounts) {
        return String.join(", ", accounts.stream().map(each -> nameOf(people, each)).sorted().toList());
    }

    /**
     * @param reader whom it is said to, among the people of each kept one
     * @return to whom alone each of these servers that is kept is shown, by its id: two reads, whatever their number
     */
    public static @NonNull Map<UUID, Microcopy> seenBy(@NonNull List<Row> servers, @Nullable AccessContext reader) {
        Map<UUID, Set<UUID>> kept = ServerSight.peopleOf(servers);
        if (kept.isEmpty()) {
            return Map.of();
        }
        UUID you = reader == null ? null : reader.accountId();
        Set<UUID> all = new HashSet<>();
        kept.values().forEach(all::addAll);
        Map<UUID, Row> people = AccountRows.byPrincipalIds(all);
        Map<UUID, Microcopy> said = new HashMap<>();
        kept.forEach((server, its) -> {
            List<String> others = its.stream().filter(each -> !each.equals(you)).map(each -> nameOf(people, each))
                .sorted().toList();
            said.put(server, others.isEmpty() ? HohenheimMicrocopy.LINKED_SERVER.of("linked_server_only_you")
                : HohenheimMicrocopy.LINKED_SERVER.of("linked_server_seen_by_you_and")
                    .withArg("count", others.size()).withArg("name", others.getFirst()));
        });
        return said;
    }

    /** @return who sees a server, as its page shows it to somebody it is shown to; the press is the page's */
    public static @NonNull Sight sightOf(@NonNull Row server, @NonNull UUID reader) {
        Set<UUID> kept = ServerSight.keptTo(server);
        Set<UUID> people = kept == null ? Set.of(reader) : kept;
        Set<UUID> administrators = administrators();
        Set<UUID> all = new HashSet<>(people);
        all.addAll(administrators);
        Map<UUID, Row> rows = AccountRows.byPrincipalIds(all);
        return new Sight(named(people, rows, administrators, reader),
            named(without(administrators, people), rows, administrators, reader));
    }

    /**
     * @param people who sees a server alone, the reader first; the reader alone for an open one
     * @param others the administrators beside them
     */
    public record Sight(@NonNull List<Person> people, @NonNull List<Person> others) {
    }

    private static @NonNull List<Person> named(@NonNull Set<UUID> accounts, @NonNull Map<UUID, Row> rows,
                                               @NonNull Set<UUID> administrators, @NonNull UUID reader) {
        return accounts.stream().map(each -> new Person(each.toString(), nameOf(rows, each),
                administrators.contains(each), each.equals(reader)))
            .sorted(Comparator.comparing((Person person) -> !person.you()).thenComparing(Person::name)).toList();
    }

    private static boolean isPerson(@NonNull UUID account) {
        Row user = AccountRows.byPrincipalId(account);
        return user != null && Boolean.TRUE.equals(user.get(UserModel.PERSON)) && AccountRows.isEnabled(user);
    }

    private static void tell(@NonNull Row server, @NonNull AccessContext actor, @NonNull Set<UUID> saw,
                             @NonNull Set<UUID> see, @Nullable Set<UUID> before, @Nullable Set<UUID> after) {
        Set<UUID> told = new HashSet<>(saw);
        told.addAll(see);
        Set<UUID> lost = without(saw, see);
        Alerts.takeBackOf(server, lost);

        Set<UUID> named = new HashSet<>(told);
        named.add(actor.accountId());
        Map<UUID, Row> people = AccountRows.byPrincipalIds(named);
        Microcopy subject = HohenheimMicrocopy.ALERT.of(after == null ? "linked_server_opened"
                : before == null ? "linked_server_kept" : "linked_server_people")
            .withArg("actor", nameOf(people, actor.accountId())).withArg("name", server.get(LinkedServerModel.NAME));
        List<Microcopy> said = new ArrayList<>();
        if (before != null && after != null) {
            Set<UUID> added = without(after, before);
            if (!added.isEmpty()) {
                said.add(HohenheimMicrocopy.ALERT.of("linked_server_people_added")
                    .withArg("people", namesOf(people, added)));
            }
            if (!lost.isEmpty()) {
                said.add(HohenheimMicrocopy.ALERT.of("linked_server_people_taken")
                    .withArg("people", namesOf(people, lost)));
            }
        }
        if (after != null) {
            said.add(peopleNow(people, after));
        }
        Microcopy message = said.isEmpty() ? null : Microcopy.sentences(said);
        Alerts.tellPeopleOf(server, told, subject, message);
    }

    private static @NonNull String nameOf(@NonNull Map<UUID, Row> people, @NonNull UUID account) {
        Row user = people.get(account);
        String name = user == null ? null : user.get(UserModel.DISPLAY_NAME);
        return name == null ? "?" : name;
    }

    /** @return the accounts, switched on, that administer this server */
    private static @NonNull Set<UUID> administrators() {
        Set<UUID> holding = new HashSet<>(PermissionHolders.userIdsHolding(HohenheimSources.ADMIN_ACCESS));
        Map<UUID, Row> rows = AccountRows.byPrincipalIds(holding);
        holding.removeIf(account -> !AccountRows.isEnabled(rows.get(account)));
        return holding;
    }

    private static AccountSight.@NonNull Judged judged(@Nullable AccessContext actor,
                                                       @NonNull Collection<UUID> accounts) {
        List<Row> servers = LinkedServers.all().stream().filter(ServerSight::kept).toList();
        if (servers.isEmpty() || accounts.isEmpty()) {
            return (act, account) -> null;
        }
        Map<UUID, Set<UUID>> people = ServerSight.peopleOf(servers);
        Set<UUID> known = knownTo(actor);
        UUID self = actor == null || !ServerSight.mayKeep(actor) ? null : actor.accountId();
        return (act, account) -> {
            boolean own = account.equals(self);
            for (Row server : servers) {
                Set<UUID> its = people.get(server.get(LinkedServerModel.ID));
                if (its.contains(account) && !own && !known.contains(server.get(LinkedServerModel.ID))) {
                    return AccountSight.refusal();
                }
            }
            if (!act.ends()) {
                return null;
            }
            Set<UUID> administrators = administrators();
            for (Row server : servers) {
                Set<UUID> its = people.get(server.get(LinkedServerModel.ID));
                if (its.contains(account) && administrators.contains(account) && administrators.stream()
                        .noneMatch(other -> !other.equals(account) && its.contains(other))) {
                    return words("linked_server_last_person", server);
                }
            }
            return null;
        };
    }

    /** What a change of rights takes from the people of kept servers, judged by who administers before and after. */
    private static AccountSight.@NonNull Watch watched(@Nullable AccessContext actor) {
        List<Row> servers = LinkedServers.all().stream().filter(ServerSight::kept).toList();
        if (servers.isEmpty()) {
            return () -> null;
        }
        Map<UUID, Set<UUID>> people = ServerSight.peopleOf(servers);
        Map<UUID, Set<UUID>> before = seeing(people);
        Set<UUID> known = knownTo(actor);
        return () -> {
            Map<UUID, Set<UUID>> after = seeing(people);
            Microcopy last = null;
            for (Row server : servers) {
                UUID id = server.get(LinkedServerModel.ID);
                if (after.get(id).containsAll(before.get(id))) {
                    continue;
                }
                if (!known.contains(id)) {
                    return AccountSight.refusal();
                }
                if (after.get(id).isEmpty()) {
                    last = words("linked_server_last_person", server);
                }
            }
            return last;
        };
    }

    private static @NonNull Map<UUID, Set<UUID>> seeing(@NonNull Map<UUID, Set<UUID>> people) {
        Set<UUID> administrators = administrators();
        Map<UUID, Set<UUID>> seeing = new HashMap<>();
        people.forEach((server, its) -> {
            Set<UUID> both = new HashSet<>(its);
            both.retainAll(administrators);
            seeing.put(server, both);
        });
        return seeing;
    }

    private static @NonNull Set<UUID> knownTo(@Nullable AccessContext actor) {
        Set<UUID> known = new HashSet<>();
        ServerSight.shown(actor).forEach(server -> known.add(server.get(LinkedServerModel.ID)));
        return known;
    }

    private static @NonNull DomainRefusal refused(@NonNull String key, @NonNull Row server) {
        return new DomainRefusal(ZenitRefusalReason.FORBIDDEN, "who sees a linked server: " + key, words(key, server));
    }

    private static @NonNull Microcopy words(@NonNull String key, @NonNull Row server) {
        return HohenheimMicrocopy.VIOLATIONS.of(key).withArg("name", server.get(LinkedServerModel.NAME));
    }
}
