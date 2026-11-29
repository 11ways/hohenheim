package be.elevenways.hohenheim.server.project;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.GroupDoorPrincipal;
import be.elevenways.zenit.auth.model.RecordGrantModel;
import be.elevenways.zenit.auth.server.GrantableModel;
import be.elevenways.zenit.auth.server.OwnedGrants;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Permission;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * What a project may use: the templates its people may make a new server from and the hosts those servers are placed
 * on, each stored as a {@code use} grant its group holds on the template's or host's row. The project's quota is its
 * group's own owner bucket (OwnerQuota), unchanged.
 *
 * AIDEV-NOTE: it binds a create INTO the project whose authority is a role in it ({@link #binds}): not the operator,
 * and not an account holding the global create permission, which keeps its meaning. A bound create names an allowed
 * template (a create from no template is refused) and lands on an allowed host; a project allowing nothing lets its
 * Creators create nothing. The grants are written here alone (each model's one OwnedGrants writer), so no sharing
 * surface changes them, and they grant nothing on the record: {@code use} is asked by nothing but this class.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class ProjectAllowances {

    /** The one writer of {@code use} on templates. */
    private static final OwnedGrants TEMPLATES = OwnedGrants.create();

    /** The one writer of {@code use} on hosts. */
    private static final OwnedGrants HOSTS = OwnedGrants.create();

    /**
     * What one project may use.
     *
     * @param templates the ids of the templates its people may make a server from
     * @param hosts     the ids of the hosts its new servers are placed on
     */
    public record Allowance(@NonNull Set<Integer> templates, @NonNull Set<Integer> hosts) {

        public Allowance {
            templates = Set.copyOf(templates);
            hosts = Set.copyOf(hosts);
        }
    }

    private ProjectAllowances() {
    }

    /** @return the declarations of the template and host models as grantable, each written here alone */
    public static @NonNull List<GrantableModel> grantables() {
        return List.of(GrantableModel.of(InstanceTemplateModel.MODEL_ID).writtenOnlyBy(TEMPLATES),
            GrantableModel.of(HostModel.MODEL_ID).writtenOnlyBy(HOSTS));
    }

    /** @return what the project may use, read in one query */
    public static @NonNull Allowance of(@NonNull Row project) {
        UUID group = project.get(ProjectModel.GROUP_ID);
        return group == null ? new Allowance(Set.of(), Set.of()) : ofGroups(List.of(group)).get(group);
    }

    /** @return what each project group's project may use, in one query; every group asked is present */
    public static @NonNull Map<UUID, Allowance> ofGroups(@NonNull Collection<UUID> groups) {
        Map<UUID, Set<Integer>> templates = new HashMap<>();
        Map<UUID, Set<Integer>> hosts = new HashMap<>();
        RecordGrants.liveAllowsHeldBy(GrantSubjectType.GROUP, groups).forEach((group, rows) -> {
            for (Row row : rows) {
                if (!HohenheimCapabilities.USE.equals(row.get(RecordGrantModel.CAPABILITY))) {
                    continue;
                }
                Integer record = parsed(row.get(RecordGrantModel.RECORD_ID));
                String model = row.get(RecordGrantModel.MODEL);
                if (record != null && InstanceTemplateModel.MODEL_ID.toString().equals(model)) {
                    templates.computeIfAbsent(group, ignored -> new LinkedHashSet<>()).add(record);
                } else if (record != null && HostModel.MODEL_ID.toString().equals(model)) {
                    hosts.computeIfAbsent(group, ignored -> new LinkedHashSet<>()).add(record);
                }
            }
        });
        Map<UUID, Allowance> allowances = new HashMap<>();
        for (UUID group : groups) {
            allowances.put(group, new Allowance(templates.getOrDefault(group, Set.of()),
                hosts.getOrDefault(group, Set.of())));
        }
        return allowances;
    }

    /**
     * Sets what the project may use: each template and host named is allowed, every other one is no longer.
     *
     * @throws Violations when the actor may not write the grants (only the operator may)
     */
    public static void set(@NonNull AccessContext actor, @NonNull Row project, @NonNull Collection<Integer> templates,
                           @NonNull Collection<Integer> hosts) {
        UUID group = Objects.requireNonNull(project.get(ProjectModel.GROUP_ID), "a project has its group");
        Allowance before = of(project);
        write(actor, TEMPLATES, InstanceTemplateModel.MODEL_ID, group, before.templates(), Set.copyOf(templates));
        write(actor, HOSTS, HostModel.MODEL_ID, group, before.hosts(), Set.copyOf(hosts));
    }

    /**
     * Whether a create by the context into a project is bound by what the project may use: its authority is a role in
     * the project, not the operator's and not the global create permission.
     */
    public static boolean binds(@Nullable AccessContext ctx) {
        return binds(ctx, HohenheimAccess.INSTANCES_CREATE);
    }

    /**
     * {@link #binds(AccessContext)} for a thing whose global create permission is {@code unbound} (a managed
     * database's is its own).
     */
    public static boolean binds(@Nullable AccessContext ctx, @NonNull Permission unbound) {
        return ctx != null && !HohenheimAccess.isAdmin(ctx) && !ctx.hasPermission(unbound);
    }

    /**
     * Refuses a bound create into the project from a template it does not allow, or from none.
     *
     * @throws Violations {@code template_not_allowed}, naming the project
     */
    static void requireTemplate(@Nullable AccessContext ctx, @NonNull Row project, @Nullable Row template) {
        if (!binds(ctx)) {
            return;
        }
        Integer templateId = template == null ? null : template.get(InstanceTemplateModel.ID);
        if (templateId == null || !of(project).templates().contains(templateId)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("template_not_allowed")
                .withArg("project", String.valueOf((Object) project.get(ProjectModel.NAME))));
        }
    }

    /**
     * The hosts a create by the context may be placed on: the allowed hosts of the project it creates into when the
     * create is bound, else every host. A bound create into no project is placed nowhere: its authority is a role in
     * a project, and outside one it has none.
     *
     * @param owner   the creation owner's subjects (the project's, inside Projects.createInto)
     * @param unbound the global permission that creates the thing unbound
     * @return the allowed host ids, null for no restriction
     */
    public static @Nullable Set<Integer> placeableHosts(@Nullable AccessContext ctx, @NonNull Set<String> owner,
                                                        @NonNull Permission unbound) {
        if (!binds(ctx, unbound)) {
            return null;
        }
        Row project = Projects.projectForSubjects(owner);
        return project == null ? Set.of() : of(project).hosts();
    }

    /**
     * @return the templates the project whose address the context stands at allows, when its creating there is bound;
     *         null for a context at no project's address or not bound (the catalog is then not narrowed by a project)
     */
    public static @Nullable Set<Integer> templatesAtDoor(@NonNull AccessContext ctx) {
        if (!binds(ctx) || !(ctx.principal() instanceof GroupDoorPrincipal door)) {
            return null;
        }
        Row project = Projects.projectForGroup(door.groupId());
        return project == null ? Set.of() : of(project).templates();
    }

    private static void write(@NonNull AccessContext actor, @NonNull OwnedGrants writer, @NonNull Identifier model,
                              @NonNull UUID group, @NonNull Set<Integer> before, @NonNull Set<Integer> after) {
        Set<Integer> touched = new LinkedHashSet<>(before);
        touched.addAll(after);
        for (Integer record : touched) {
            if (before.contains(record) == after.contains(record)) {
                continue;
            }
            Map<String, Boolean> cells = new HashMap<>();
            cells.put(HohenheimCapabilities.USE, after.contains(record) ? Boolean.TRUE : null);
            writer.setCells(actor, model, record, GrantSubjectType.GROUP, group, cells);
        }
    }

    private static @Nullable Integer parsed(@Nullable String text) {
        try {
            return text == null ? null : Integer.valueOf(text.trim());
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }
}
