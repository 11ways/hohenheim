package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cluster.ServerSight;
import be.elevenways.hohenheim.server.project.ProjectPeople;
import be.elevenways.hohenheim.server.project.ProjectRoles;
import be.elevenways.hohenheim.server.project.Projects;
import be.elevenways.protoblast.common.i18n.wording.ListStyle;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.PermissionResolver;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.auth.server.cms.PersonReachLines;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.peer.HeldRights;
import be.elevenways.zenit.server.peer.HeldRows;
import be.elevenways.zenit.server.peer.KeptRow;
import be.elevenways.zenit.server.peer.PeerRecords;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * What a person's page says of their projects and of the administrator's role (board FO295 page 5): a project by their
 * role in it, its things and the servers those stand on; an administrator by the servers they see everything of.
 *
 * AIDEV-NOTE: a line names only what its READER is shown too: a kept server the reader is not among the people of, and
 * the things on it, are not mentioned, however much the person sees there.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class PersonReachFacts implements PersonReachLines {

    /** How many of a project's things a line names before it counts the rest. */
    private static final int NAMED = 4;

    /** What a project's line names, in this order: its apps, its addresses, its databases. */
    private static final List<Identifier> THINGS = List.of(InstanceModel.MODEL_ID, SiteModel.MODEL_ID,
        DatabaseModel.MODEL_ID);

    @Override
    public @NonNull Map<UUID, Line> of(@NonNull UUID person, @NonNull Collection<UUID> roles,
                                                  @NonNull AccessContext reader) {
        Map<UUID, Line> lines = new LinkedHashMap<>();
        if (roles.isEmpty()) {
            return lines;
        }
        Map<UUID, Row> projects = Projects.byGroup(roles);
        if (!projects.isEmpty()) {
            projectLines(person, projects, reader, lines);
        }
        if (projects.size() < roles.size()) {
            administratorLines(person, roles, projects.keySet(), reader, lines);
        }
        return lines;
    }

    private static void projectLines(@NonNull UUID person, @NonNull Map<UUID, Row> projects,
                                     @NonNull AccessContext reader, @NonNull Map<UUID, Line> lines) {
        List<UUID> groups = List.copyOf(projects.keySet());
        List<Row> rows = groups.stream().map(projects::get).toList();
        List<List<ProjectPeople.Person>> people = ProjectPeople.peopleOf(rows);
        Map<UUID, List<Row>> grants = RecordGrants.liveAllowsHeldBy(GrantSubjectType.GROUP, groups);
        Map<UUID, Things> things = thingsOf(groups, grants, reader);
        for (int at = 0; at < rows.size(); at++) {
            Row project = rows.get(at);
            Microcopy role = people.get(at).stream().filter(one -> !one.invited()
                    && one.subject().type() == GrantSubjectType.USER && one.subject().id().equals(person)).findFirst()
                .map(PersonReachFacts::roleOf)
                .orElse(HohenheimMicrocopy.PROJECT.of("reach_whole"));
            Things its = things.get(groups.get(at));
            Microcopy detail = its.names().isEmpty()
                ? HohenheimMicrocopy.PROJECT.of("reach_empty")
                : HohenheimMicrocopy.PROJECT.of(its.more() == 0 ? "reach_things" : "reach_things_more")
                    .withArg("things", names(its.names(), its.more() > 0)).withArg("more", its.more())
                    .withArg("servers", names(its.servers(), false));
            lines.put(groups.get(at), new Line(project.get(ProjectModel.NAME),
                CmsRoutes.open(HohenheimSlugs.ADMIN, HohenheimSlugs.PROJECTS, project.get(ProjectModel.ID)).toUrl(),
                reader.text(detail), "folder-tree", reader.text(role)));
        }
    }

    /** @return what the person is in the project; running commands, given beside a role, is said with it */
    private static @NonNull Microcopy roleOf(ProjectPeople.@NonNull Person person) {
        if (person.whole()) {
            return HohenheimMicrocopy.PROJECT.of("reach_whole");
        }
        ProjectRoles.Role role = person.role();
        if (role == null) {
            return HohenheimMicrocopy.PROJECT.of("may_nothing");
        }
        return person.picks().contains(ProjectRoles.COMMANDS)
            ? HohenheimMicrocopy.PROJECT.of("reach_with_commands").withArg("role", role.label()) : role.label();
    }

    /** @param goesOn whether a count follows the names, so the last of them is not joined as the end of the list */
    private static @NonNull Microcopy names(@NonNull Collection<String> names, boolean goesOn) {
        List<Microcopy> words = names.stream().map(Microcopy::literal).toList();
        return goesOn ? Microcopy.list(words, ListStyle.UNITS) : Microcopy.list(words);
    }

    /** The things a line names: the first by name, how many more, and every server any of them stands on. */
    private record Things(@NonNull List<String> names, int more, @NonNull Set<String> servers) {
    }

    private static @NonNull Map<UUID, Things> thingsOf(@NonNull List<UUID> groups,
                                                       @NonNull Map<UUID, List<Row>> grants,
                                                       @NonNull AccessContext reader) {
        Map<UUID, List<String>> names = new HashMap<>();
        Map<UUID, Set<String>> servers = new HashMap<>();
        for (Identifier kind : THINGS) {
            Model model = Models.get(kind);
            Set<Object> own = new LinkedHashSet<>();
            boolean linked = false;
            for (UUID group : groups) {
                own.addAll(Projects.managedIds(grants.get(group), kind));
                linked |= Projects.managedHeld(grants.get(group)).containsKey(kind);
            }
            Map<String, String> titles = new HashMap<>();
            if (!own.isEmpty()) {
                RecordGrants.grantableModel(kind).findLiveRows(own.stream().map(String::valueOf).toList())
                    .forEach((id, row) -> titles.put(id, model.getDisplayTitle(row)));
            }
            Map<String, KeptRow> kept = new HashMap<>();
            if (linked) {
                HeldRights.readable(PeerRecords.rows(model, kind), model, reader)
                    .forEach(row -> kept.put(row.subjectKey(), row));
            }
            for (UUID group : groups) {
                for (Object id : Projects.managedIds(grants.get(group), kind)) {
                    String title = titles.get(String.valueOf(id));
                    if (title != null) {
                        names.computeIfAbsent(group, any -> new ArrayList<>()).add(title);
                        servers.computeIfAbsent(group, any -> new LinkedHashSet<>()).add(LinkedServers.ownName());
                    }
                }
                for (String id : Projects.managedHeld(grants.get(group)).getOrDefault(kind, List.of())) {
                    KeptRow row = kept.get(id);
                    String server = row == null ? null : HeldRows.installOf(row, reader);
                    if (server != null) {
                        names.computeIfAbsent(group, any -> new ArrayList<>()).add(row.title());
                        servers.computeIfAbsent(group, any -> new LinkedHashSet<>()).add(server);
                    }
                }
            }
        }
        Map<UUID, Things> things = new HashMap<>();
        for (UUID group : groups) {
            List<String> all = List.copyOf(new LinkedHashSet<>(names.getOrDefault(group, List.of())));
            // One left over is named too: "and 1 more" says less than its name.
            int named = all.size() <= NAMED + 1 ? all.size() : NAMED;
            things.put(group, new Things(all.subList(0, named), all.size() - named,
                servers.getOrDefault(group, Set.of())));
        }
        return things;
    }

    /** The administrator's role: everything, on this server and each linked one both the person and the reader see. */
    private static void administratorLines(@NonNull UUID person, @NonNull Collection<UUID> roles,
                                           @NonNull Set<UUID> projects, @NonNull AccessContext reader,
                                           @NonNull Map<UUID, Line> lines) {
        AccessContext theirs = AccessContext.detached(new UserPrincipal(person, ""));
        if (!HohenheimAccess.isAdmin(theirs)) {
            return;
        }
        Set<Object> seen = new LinkedHashSet<>();
        ServerSight.shown(theirs).forEach(server -> seen.add(server.get(LinkedServerModel.ID)));
        List<String> servers = new ArrayList<>(List.of(LinkedServers.ownName()));
        for (Row server : ServerSight.shown(reader)) {
            if (seen.contains(server.get(LinkedServerModel.ID))) {
                servers.add(server.get(LinkedServerModel.NAME));
            }
        }
        String detail = reader.text(HohenheimMicrocopy.PROJECT.of("reach_everything").withArg("servers", names(servers, false)));
        for (UUID role : roles) {
            PermissionResolver.Decision gives = projects.contains(role) ? null
                : PermissionResolver.explain(GrantSubjectType.GROUP, role, HohenheimPanel.ACCESS.value());
            if (gives != null && gives.allowed()) {
                lines.put(role, new Line(null, null, detail, null, null));
            }
        }
    }
}
