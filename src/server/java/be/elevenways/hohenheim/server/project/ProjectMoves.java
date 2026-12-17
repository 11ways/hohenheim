package be.elevenways.hohenheim.server.project;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.EnvironmentModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.server.GrantAdministration;
import be.elevenways.zenit.auth.server.RecordSharing;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Puts an existing app, database or address into a project, or takes it out, by the write the record's Access tab
 * makes in the panel: the project's role given manage there, or everything it holds there taken away
 * ({@link RecordSharing#setCells}, the sharing policy, apply and audit of the panel and share_set). The project
 * argument of every _set tool of those records calls it.
 *
 * AIDEV-NOTE: a record is in a project only while the project's role is its ONE manager (Projects: subject-set
 * equality). Giving the role manage beside another manager shares the record and moves nothing, so a move is refused
 * while anyone else manages it, naming who; it never takes their access away unasked. What it was charged to stays
 * (each model's QUOTA_BUCKET note): the project's limits never count a record moved in.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ProjectMoves {

    /** The argument naming the project a record is put into; null takes it out of its project. */
    public static final String PROJECT = "project";

    private ProjectMoves() {
    }

    /**
     * Judges a move of the record into the project the argument names (null: out of its project) and returns its write.
     *
     * @param given the argument as the call gave it: the project's id, or null
     * @return the write, which does nothing when the record is where the call puts it already
     * @throws Violations on {@code project}: {@code tenant_field_frozen} for anyone but an administrator,
     *                    {@code project_unknown}, {@code project_move_held} while another manages the record,
     *                    {@code project_move_in_environment} for an app taken out while it sits in an environment,
     *                    {@code project_move_owners_unread} when who manages it cannot be read
     */
    public static @NonNull Runnable judged(@NonNull AccessContext actor, @NonNull Identifier model,
                                           @NonNull Object recordId, @Nullable Object given) {
        Integer projectId = given == null ? null : RawValues.parsedInt(String.valueOf(given));
        requireMover(actor, given);
        String record = nameOf(model, recordId);
        Set<String> managers = HohenheimAccess.manageSubjectsOf(model, recordId);
        if (managers == null) {
            throw Violations.ofField(PROJECT, given, HohenheimMicrocopy.VIOLATIONS.of("project_move_owners_unread")
                .withArg("record", record));
        }
        Row now = Projects.projectForSubjects(managers);
        if (given == null) {
            return now == null ? () -> { } : out(actor, model, recordId, now, record);
        }
        Row project = projectId == null ? null : Models.get(ProjectModel.class).findById(projectId);
        if (project == null) {
            throw Violations.ofField(PROJECT, given, HohenheimMicrocopy.VIOLATIONS.of("project_unknown"));
        }
        if (now != null && projectId.equals(now.get(ProjectModel.ID))) {
            return () -> { };
        }
        if (!managers.isEmpty()) {
            throw Violations.ofField(PROJECT, given, HohenheimMicrocopy.VIOLATIONS.of("project_move_held")
                .withArg("record", record)
                .withArg("holders", String.join(", ", HohenheimAccess.subjectLabels(managers).values())));
        }
        UUID group = Objects.requireNonNull(project.get(ProjectModel.GROUP_ID), "a project has its group");
        return () -> {
            RecordSharing.setCells(actor, model, recordId, GrantSubjectType.GROUP, group,
                Map.of(HohenheimCapabilities.MANAGE, true));
            Row moved = Projects.projectOf(model, recordId);
            if (moved == null || !projectId.equals(moved.get(ProjectModel.ID))) {
                throw new IllegalStateException(record + " was given to project " + projectId + " and is not in it");
            }
        };
    }

    /**
     * Refuses a move by anyone but an administrator, before a call that moves a record writes anything else.
     *
     * @throws Violations {@code tenant_field_frozen} on {@code project}
     */
    public static void requireMover(@NonNull AccessContext actor, @Nullable Object given) {
        if (!HohenheimAccess.isAdmin(actor)) {
            throw Violations.ofField(PROJECT, given, HohenheimMicrocopy.VIOLATIONS.of("tenant_field_frozen"));
        }
    }

    /**
     * @return the write taking everything the project's role holds on the record away, after refusing an app that
     *         sits in one of its environments (it would sit there for a project that no longer owns it)
     */
    private static @NonNull Runnable out(@NonNull AccessContext actor, @NonNull Identifier model,
                                         @NonNull Object recordId, @NonNull Row project, @NonNull String record) {
        Row environment = environmentOf(model, recordId);
        if (environment != null) {
            throw Violations.ofField(PROJECT, null, HohenheimMicrocopy.VIOLATIONS.of("project_move_in_environment")
                .withArg("record", record)
                .withArg("environment", String.valueOf((Object) environment.get(EnvironmentModel.NAME))));
        }
        UUID group = Objects.requireNonNull(project.get(ProjectModel.GROUP_ID), "a project has its group");
        return () -> {
            Map<String, Boolean> cells = new LinkedHashMap<>();
            for (var change : GrantAdministration.recordRemovalDiff(model, recordId, GrantSubjectType.GROUP, group)) {
                cells.put(change.capability(), null);
            }
            if (!cells.isEmpty()) {
                RecordSharing.setCells(actor, model, recordId, GrantSubjectType.GROUP, group, cells);
            }
            if (Projects.projectOf(model, recordId) != null) {
                throw new IllegalStateException(record + " was taken out of its project and is still in one");
            }
        };
    }

    /**
     * What the record's move leaves it as, read from the records now: in which project and what follows from that, or
     * in none.
     */
    public static @NonNull Microcopy said(@NonNull Identifier model, @NonNull Object recordId) {
        String record = nameOf(model, recordId);
        Row project = Projects.projectOf(model, recordId);
        if (project == null) {
            return HohenheimMicrocopy.PROJECT.of("moved_out").withArg("record", record);
        }
        Row environment = environmentOf(model, recordId);
        String key = !InstanceModel.MODEL_ID.equals(model) ? "moved_in"
            : environment == null ? "moved_in_app" : "moved_in_app_environment";
        Microcopy words = HohenheimMicrocopy.PROJECT.of(key).withArg("record", record)
            .withArg("project", String.valueOf((Object) project.get(ProjectModel.NAME)));
        return environment == null ? words : words.withArg("environment",
            String.valueOf((Object) environment.get(EnvironmentModel.NAME)));
    }

    /** @return the environment an app sits in, null for none and for a record of another model */
    private static @Nullable Row environmentOf(@NonNull Identifier model, @NonNull Object recordId) {
        if (!InstanceModel.MODEL_ID.equals(model)) {
            return null;
        }
        Row app = Models.get(InstanceModel.class).findById(recordId);
        Integer environmentId = app == null ? null : app.get(InstanceModel.ENVIRONMENT_ID);
        return environmentId == null ? null : Models.get(EnvironmentModel.class).findById(environmentId);
    }

    /** @return the record's code and name, as a refusal and an answer name it */
    private static @NonNull String nameOf(@NonNull Identifier model, @NonNull Object recordId) {
        String code = RecordCodes.codeUnjudged(model, String.valueOf(recordId));
        return code == null ? String.valueOf(recordId) : code;
    }
}
