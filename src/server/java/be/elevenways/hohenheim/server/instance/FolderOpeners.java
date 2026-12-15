package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.access.GrantTeams;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.PermissionGroupModel;
import be.elevenways.zenit.auth.model.RecordGrantModel;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Who a shared folder is shared with beside whoever manages its server: each subject holding one of its two file
 * capabilities by a grant in force, named, and whether that is read and write; what a folder's read lists under "May
 * open it" and what its delete names.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class FolderOpeners {

    /** One subject a folder is shared with: its name and whether it may write there too. */
    public record Opener(@NonNull String who, boolean writes) {
    }

    private FolderOpeners() {
    }

    /**
     * @return per folder id asked, its openers in the order their grants were written; every folder's grants read in
     *         one statement and the subjects named in one per kind
     */
    public static @NonNull Map<Integer, List<Opener>> of(@NonNull Collection<Integer> folderIds) {
        Map<Integer, List<Opener>> openers = new LinkedHashMap<>();
        if (folderIds.isEmpty()) {
            return openers;
        }
        Instant now = Now.instant();
        // Per folder, per subject ("<type>:<id>"), whether it writes.
        Map<Integer, Map<String, Boolean>> held = new LinkedHashMap<>();
        Map<GrantSubjectType, List<UUID>> subjects = new HashMap<>();
        for (Row grant : RecordGrants.listForRecords(SharedFolderModel.MODEL_ID, folderIds)) {
            Instant ends = grant.get(RecordGrantModel.EXPIRES_AT);
            String capability = grant.get(RecordGrantModel.CAPABILITY);
            GrantSubjectType type = GrantSubjectType.fromStored(grant.get(RecordGrantModel.SUBJECT_TYPE));
            boolean files = HohenheimCapabilities.FILES_READ.equals(capability)
                || HohenheimCapabilities.FILES_WRITE.equals(capability);
            if (type == null || !files || !Boolean.TRUE.equals(grant.get(RecordGrantModel.VALUE))
                    || ends != null && !ends.isAfter(now)) {
                continue;
            }
            Integer folderId = Integer.valueOf(grant.get(RecordGrantModel.RECORD_ID));
            UUID subject = grant.get(RecordGrantModel.SUBJECT_ID);
            held.computeIfAbsent(folderId, id -> new LinkedHashMap<>())
                .merge(type.name() + ":" + subject, HohenheimCapabilities.FILES_WRITE.equals(capability),
                    Boolean::logicalOr);
            subjects.computeIfAbsent(type, kind -> new ArrayList<>()).add(subject);
        }
        Map<String, String> names = names(subjects);
        for (Integer folderId : folderIds) {
            List<Opener> list = new ArrayList<>();
            held.getOrDefault(folderId, Map.of()).forEach((subject, writes) ->
                list.add(new Opener(names.getOrDefault(subject, subject.substring(subject.indexOf(':') + 1)), writes)));
            openers.put(folderId, list);
        }
        return openers;
    }

    /**
     * @return per {@code "<type>:<id>"}, the name its kind gives the subject: a person's, a role's, a team's; an
     *         exhaustive switch, so a new kind of subject breaks the build until it is named
     */
    private static @NonNull Map<String, String> names(@NonNull Map<GrantSubjectType, List<UUID>> subjects) {
        Map<String, String> names = new HashMap<>();
        subjects.forEach((type, ids) -> {
            Map<Object, String> named = switch (type) {
                case USER -> {
                    Map<Object, String> people = new HashMap<>();
                    for (Row user : Models.get(UserModel.class).find().where(UserModel.ID.in(ids)).all()) {
                        people.put(user.get(UserModel.ID), UserModel.personName(user));
                    }
                    yield people;
                }
                case GROUP -> {
                    Map<Object, String> roles = new HashMap<>();
                    for (Row group : Models.get(PermissionGroupModel.class).find()
                            .where(PermissionGroupModel.ID.in(ids)).all()) {
                        roles.put(group.get(PermissionGroupModel.ID),
                            String.valueOf((Object) group.get(PermissionGroupModel.TITLE)));
                    }
                    yield roles;
                }
                case TEAM -> {
                    Map<Object, String> teams = new HashMap<>();
                    GrantTeams.SEAM.require().teams(Set.copyOf(ids)).forEach((id, team) -> teams.put(id, team.name()));
                    yield teams;
                }
            };
            named.forEach((id, name) -> names.put(type.name() + ":" + id, name));
        });
        return names;
    }
}
