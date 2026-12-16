package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.RecordGrantModel;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.auth.server.SharingOperations;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
        Map<String, String> names = SharingOperations.subjectNames(subjects);
        for (Integer folderId : folderIds) {
            List<Opener> list = new ArrayList<>();
            held.getOrDefault(folderId, Map.of()).forEach((subject, writes) ->
                list.add(new Opener(names.getOrDefault(subject, subject.substring(subject.indexOf(':') + 1)), writes)));
            openers.put(folderId, list);
        }
        return openers;
    }
}
