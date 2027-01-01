package be.elevenways.hohenheim.server.project;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.auth.cms.RoleOwner;
import be.elevenways.zenit.auth.model.PermissionGroupModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.KeyedRows;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Declares the project tier's ownership of the auth groups it synthesizes, so the roles
 * surface hides and refuses the Delete instead of offering one that the
 * {@code ProjectGuards} remove hook then fails.
 *
 * AIDEV-NOTE: ownership is answered by the LIVE pointer (a project whose group_id is
 * this group), never by the {@code project-} slug prefix -- an operator can spell that
 * prefix by hand, and a hand-made role must stay deletable.
 */
final class ProjectRoleOwner implements RoleOwner {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("project_role");
    }

    @Override
    public @Nullable Microcopy managedBy(@NonNull Row group) {
        UUID groupId = group.get(PermissionGroupModel.ID);
        if (groupId == null) {
            return null;
        }
        Row project = Projects.projectForGroup(groupId);
        return project == null ? null
            : Projects.managedByCopy(String.valueOf((Object) project.get(ProjectModel.NAME)));
    }

    @Override
    public @NonNull Set<String> managedAmong(@NonNull Collection<Row> groups) {
        Map<UUID, String> slugs = new LinkedHashMap<>();
        for (Row group : groups) {
            String slug = group.get(PermissionGroupModel.SLUG);
            if (slug != null) {
                slugs.put(group.get(PermissionGroupModel.ID), slug);
            }
        }
        return new LinkedHashSet<>(KeyedRows.byAsked(Models.get(ProjectModel.class).find(), ProjectModel.GROUP_ID,
            slugs.keySet()).keySet().stream().map(slugs::get).toList());
    }
}
