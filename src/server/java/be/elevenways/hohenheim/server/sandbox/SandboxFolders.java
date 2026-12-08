package be.elevenways.hohenheim.server.sandbox;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SandboxModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.instance.MoveWork;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.security.SystemPurpose;
import be.elevenways.zenit.common.security.SystemPurposeKey;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * THE folders an app owns through its sandbox key ({@code /api/v1/sandbox-folders}): shared folders on the Incus host
 * of its own machine, each with a size limit within its folder allowance, used by its computers alone, removed by
 * the app, an operator or the app's own removal, never by a sweep or by age.
 *
 * AIDEV-NOTE: an owned folder IS a shared folder (SharedFolders keeps every rule of its making, group, size limit and
 * removal); this class adds the owner, written under its private purpose alone (SharedFolders refuses any other
 * writer), and the app's door to it. A folder of another app or of its server answers exactly as one that does not
 * exist, so a key learns nothing of other folders. A use is taken by a workload when it is made, so a change of a
 * running computer's folders takes at its next start, as for every app.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SandboxFolders {

    /** The largest size limit one folder may ask, in MB: 10 TB. */
    static final long MAX_QUOTA_MB = 10_000_000L;

    private static final long MIB = 1024L * 1024L;

    /**
     * Hohenheim's own authority to write a folder's owner, which nothing outside this class runs as.
     *
     * AIDEV-NOTE: owned (declareOwned), so no other code declares or runs it: SharedFolders refuses an owner written
     * under any other purpose ({@link #writesOwners}), so an operator's or a tenant's save never sets or moves one. The
     * check reads the purpose, not heldBy, because schema hooks run without the key's frame.
     */
    private static final SystemPurposeKey PURPOSE = SystemPurpose.declareOwned(HohenheimIds.id("sandbox_folders"),
        HohenheimSources.ADMIN_ACCESS);

    private SandboxFolders() {
    }

    /** One use a make or a change of a computer's folders asks: an owned folder, where it is mounted, and how. */
    record Attach(@NonNull Row folder, @NonNull String path, boolean writes) {
    }

    /** @return whether the running work may write a folder's owner: this class's own, nothing else */
    public static boolean writesOwners() {
        ExecutionIdentity running = ExecutionIdentity.current();
        return running != null && running.systemPurpose() == PURPOSE.purpose();
    }

    // -- the app's folders -------------------------------------------------------

    /** @return the app's folders as it reads them, by name */
    static @NonNull List<Map<String, Object>> listed(int appId) {
        return described(Models.get(SharedFolderModel.class).findOwnedBy(List.of(appId)));
    }

    /**
     * Makes a folder for the app on the Incus host of its own machine, its size limit within the app's allowance.
     *
     * @throws DomainRefusal SANDBOX_KEY_REFUSED, SANDBOX_INPUT_REFUSED, SANDBOX_NO_INCUS_HERE,
     *                       SANDBOX_FOLDER_QUOTA_UNENFORCED, SANDBOX_FOLDER_BUDGET_REACHED, SANDBOX_UNAVAILABLE
     */
    static @NonNull Map<String, Object> make(@NonNull Row app, @NonNull Map<?, ?> sent) {
        String name = sent.get("name") instanceof String text ? text.trim() : "";
        Long quotaMb = Sandboxes.wholeIn(sent.get("quota_mb"), 1, MAX_QUOTA_MB);
        if (quotaMb == null) {
            throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED, "sandbox_folder_quota_range",
                Map.of("max", MAX_QUOTA_MB));
        }
        int appId = app.get(InstanceModel.ID);
        return Sandboxes.holdingApp(appId, Sandboxes.MAKE_WAIT_SECONDS, () -> {
            if (!SandboxKeys.holdsAccess(appId)) {
                throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_KEY_REFUSED, "sandbox_key_refused", null);
            }
            Row live = Sandboxes.liveApp(appId);
            SandboxBudget budget = live == null ? SandboxBudget.of(app) : SandboxBudget.of(live);
            Microcopy moving = MoveWork.refusal(live);
            if (moving != null) {
                throw new DomainRefusal(HohenheimRefusalReason.SANDBOX_UNAVAILABLE, "the app is moving", moving);
            }
            Row incus = live == null ? null : Computers.incusOf(live);
            if (incus == null) {
                throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_NO_INCUS_HERE, "sandbox_no_incus_here", null);
            }
            // A size limit is the allowance's whole meaning: a storage that cannot keep one makes no folder.
            if (!StorageAreas.first(incus).kind().supportsQuota()) {
                throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_FOLDER_QUOTA_UNENFORCED,
                    "sandbox_folder_quota_unenforced", null);
            }
            long used = usedMb(appId);
            boolean tooLarge = budget.largestFolderMb() > 0 && quotaMb > budget.largestFolderMb();
            if (tooLarge || used + quotaMb > budget.folderMb()) {
                throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_FOLDER_BUDGET_REACHED,
                    "sandbox_folder_budget_reached", Map.of("quota", quotaMb, "used", used, "max", budget.folderMb(),
                        "largest", budget.largestFolderMb() > 0 ? budget.largestFolderMb() : budget.folderMb()));
            }
            Row made = ExecutionIdentity.supplyAsSystem(PURPOSE, () -> {
                SharedFolderModel folders = Models.get(SharedFolderModel.class);
                Row row = folders.createEmptyRow();
                row.set(SharedFolderModel.SERVER_ID, incus.get(HostModel.ID));
                row.set(SharedFolderModel.NAME, SharedFolders.ownedName(appId, name));
                row.set(SharedFolderModel.QUOTA_BYTES, quotaMb * MIB);
                row.set(SharedFolderModel.OWNER_APP_ID, appId);
                try {
                    return folders.save(row);
                } catch (Violations refused) {
                    throw madeRefusal(refused, appId, name);
                }
            });
            return described(List.of(made)).getFirst();
        });
    }

    /**
     * Removes one of the app's folders, refused while a computer of it mounts it, running or stopped.
     *
     * @throws DomainRefusal SANDBOX_FOLDER_IN_USE, SANDBOX_UNAVAILABLE when its server could not remove it
     */
    static void remove(@NonNull Row folder) {
        int folderId = folder.get(SharedFolderModel.ID);
        Integer appId = folder.get(SharedFolderModel.OWNER_APP_ID);
        Sandboxes.holdingApp(Objects.requireNonNull(appId, "an owned folder"), Sandboxes.MAKE_WAIT_SECONDS, () -> {
            List<Integer> users = usedBy(List.of(folderId)).getOrDefault(folderId, List.of());
            if (!users.isEmpty()) {
                throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_FOLDER_IN_USE, "sandbox_folder_in_use",
                    Map.of("name", nameOf(folder), "sandboxes",
                        joined(users)));
            }
            try {
                Models.get(SharedFolderModel.class).delete(folder);
            } catch (RuntimeException failed) {
                Blast.log("SANDBOX: folder", folderId, "of app", appId, "was not removed:",
                    HohenheimViolations.reasonOf(failed));
                throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_UNAVAILABLE, "sandbox_server_failed", null);
            }
            return null;
        });
    }

    /** @return the app's folder a code names, null for none, another app's or a folder of its server alone */
    static @Nullable Row ownedBy(int appId, @Nullable String code) {
        String key = code == null || code.isBlank() ? null
            : RecordCodes.keyOfCode(SharedFolderModel.MODEL_ID, code.trim());
        Integer id = key == null ? null : Integer.valueOf(key);
        Row folder = id == null ? null : Models.get(SharedFolderModel.class).findById(id);
        return folder != null && Integer.valueOf(appId).equals(folder.get(SharedFolderModel.OWNER_APP_ID))
            ? folder : null;
    }

    /** @return the MB the app's folders hold of its allowance: each its size limit, rounded up */
    static long usedMb(int appId) {
        long used = 0;
        for (Row folder : Models.get(SharedFolderModel.class).findOwnedBy(List.of(appId))) {
            Long quota = folder.get(SharedFolderModel.QUOTA_BYTES);
            used += quota == null ? 0 : Math.ceilDiv(quota, MIB);
        }
        return used;
    }

    // -- a computer's folders ---------------------------------------------------

    /**
     * Reads the folders a make or a change asks for a computer: each one of the app's own, at a path of the one rule
     * (SharedFolders.pathRefusal), never one folder twice nor two at the same or nested paths.
     *
     * @return the uses asked, empty for none
     * @throws DomainRefusal SANDBOX_INPUT_REFUSED, SANDBOX_FOLDER_NOT_FOUND
     */
    static @NonNull List<Attach> asked(int appId, @Nullable Object sent) {
        if (sent == null) {
            return List.of();
        }
        if (!(sent instanceof List<?> listed)) {
            throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED, "sandbox_folders_shape", null);
        }
        List<Attach> asked = new ArrayList<>();
        for (Object item : listed) {
            if (!(item instanceof Map<?, ?> entry) || !(entry.get("folder") instanceof String code)
                    || !(entry.get("path") instanceof String path)
                    || (entry.get("writes") != null && !(entry.get("writes") instanceof Boolean))) {
                throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED, "sandbox_folders_shape", null);
            }
            Row folder = ownedBy(appId, code);
            if (folder == null) {
                throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_FOLDER_NOT_FOUND, "sandbox_folder_not_found",
                    null);
            }
            String inside = path.trim();
            Microcopy refused = SharedFolders.pathRefusal(inside);
            if (refused != null) {
                throw new DomainRefusal(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED, refused.key(), refused);
            }
            for (Attach other : asked) {
                if (Objects.equals(other.folder().get(SharedFolderModel.ID), folder.get(SharedFolderModel.ID))) {
                    throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED, "sandbox_folder_twice",
                        Map.of("folder", code.trim()));
                }
                if (SharedFolders.nested(inside, other.path())) {
                    Microcopy nested = HohenheimMicrocopy.VIOLATIONS.of("shared_folder_use_path_nested")
                        .withArg("path", inside).withArg("other", other.path());
                    throw new DomainRefusal(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED, nested.key(), nested);
                }
            }
            asked.add(new Attach(folder, inside, Boolean.TRUE.equals(entry.get("writes"))));
        }
        return List.copyOf(asked);
    }

    /**
     * Makes the computer's uses of the app's folders exactly those asked, in one transaction: a use no longer asked
     * is taken away (kept, marked, while the computer runs), a changed one written in place, a new one added, each
     * judged against the list as it is asked, so two folders may swap paths. A use of a folder the app does not own
     * (an operator's) is left as it is.
     *
     * @throws DomainRefusal SANDBOX_INPUT_REFUSED in the use rule's own words
     */
    static void attach(int computerId, int appId, @NonNull List<Attach> asked) {
        SharedFolderUseModel uses = Models.get(SharedFolderUseModel.class);
        Set<Integer> owned = new LinkedHashSet<>();
        for (Row folder : Models.get(SharedFolderModel.class).findOwnedBy(List.of(appId))) {
            owned.add(folder.get(SharedFolderModel.ID));
        }
        Map<Integer, Row> held = new LinkedHashMap<>();
        for (Row use : uses.findOfApp(computerId)) {
            if (owned.contains((Integer) use.get(SharedFolderUseModel.FOLDER_ID))) {
                held.put(use.get(SharedFolderUseModel.FOLDER_ID), use);
            }
        }
        Map<Integer, String> pathsByFolder = new LinkedHashMap<>();
        asked.forEach(attach -> pathsByFolder.put(attach.folder().get(SharedFolderModel.ID), attach.path()));
        try {
            uses.getResolvedDatasource().inTransaction(() -> SharedFolders.judgedTogether(pathsByFolder, () -> {
                Set<Integer> kept = new LinkedHashSet<>();
                asked.forEach(attach -> kept.add(attach.folder().get(SharedFolderModel.ID)));
                for (Map.Entry<Integer, Row> use : held.entrySet()) {
                    if (!kept.contains(use.getKey())) {
                        SharedFolders.takeAway(use.getValue());
                    }
                }
                for (Attach attach : asked) {
                    Row use = held.get((Integer) attach.folder().get(SharedFolderModel.ID));
                    if (use == null) {
                        use = uses.createEmptyRow();
                        use.set(SharedFolderUseModel.FOLDER_ID, attach.folder().get(SharedFolderModel.ID));
                        use.set(SharedFolderUseModel.INSTANCE_ID, computerId);
                    } else if (attach.path().equals(use.get(SharedFolderUseModel.CONTAINER_PATH))
                            && attach.writes() == Boolean.TRUE.equals(use.get(SharedFolderUseModel.WRITES))
                            && use.get(SharedFolderUseModel.TAKEN_AWAY_AT) == null) {
                        continue;
                    }
                    use.set(SharedFolderUseModel.CONTAINER_PATH, attach.path());
                    use.set(SharedFolderUseModel.WRITES, attach.writes());
                    uses.save(use);
                }
                return null;
            }));
        } catch (Violations refused) {
            Microcopy words = refused.all().getFirst().message();
            throw new DomainRefusal(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED, words.key(), words);
        }
    }

    /** @return the computer's uses of the app's folders as the app reads them, in the order they were made */
    static @NonNull List<Map<String, Object>> attachedTo(@NonNull Row sandbox) {
        Integer computerId = sandbox.get(SandboxModel.COMPUTER_ID);
        if (computerId == null) {
            return List.of();
        }
        List<Row> uses = Models.get(SharedFolderUseModel.class).findOfApp(computerId);
        if (uses.isEmpty()) {
            return List.of();
        }
        Map<Integer, Row> owned = new HashMap<>();
        for (Row folder : Models.get(SharedFolderModel.class).findOwnedBy(
                List.of((Integer) sandbox.get(SandboxModel.INSTANCE_ID)))) {
            owned.put(folder.get(SharedFolderModel.ID), folder);
        }
        Map<String, String> codes = RecordCodes.codesUnjudged(SharedFolderModel.MODEL_ID,
            owned.keySet().stream().map(String::valueOf).toList());
        List<Map<String, Object>> attached = new ArrayList<>();
        for (Row use : uses) {
            Integer folderId = use.get(SharedFolderUseModel.FOLDER_ID);
            if (use.get(SharedFolderUseModel.TAKEN_AWAY_AT) != null || !owned.containsKey(folderId)) {
                continue;
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("folder", codes.get(String.valueOf(folderId)));
            entry.put("path", use.get(SharedFolderUseModel.CONTAINER_PATH));
            entry.put("writes", Boolean.TRUE.equals(use.get(SharedFolderUseModel.WRITES)));
            attached.add(entry);
        }
        return attached;
    }

    /** Forgets every use of a computer whose record is gone: a removed computer mounts nothing. */
    static void forgetUsesOf(int computerId) {
        Models.get(SharedFolderUseModel.class).find().where(SharedFolderUseModel.INSTANCE_ID.eq(computerId)).delete();
    }

    // -- the owner's lifecycle --------------------------------------------------

    /**
     * Removes every folder an app owns, under its lease: what its delete and purge do once its computers are gone, so
     * no use holds one; a make in flight ends first and its folder goes with the rest.
     *
     * @return whether none is left; one its server or a use kept stays, said in the log
     */
    public static boolean removeAllOf(int appId) {
        return ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.SANDBOXES,
            () -> Sandboxes.holdingApp(appId, Sandboxes.DESTROY_WAIT_SECONDS, () -> {
                boolean gone = true;
                for (Row folder : Models.get(SharedFolderModel.class).findOwnedBy(List.of(appId))) {
                    try {
                        Models.get(SharedFolderModel.class).delete(folder);
                    } catch (RuntimeException kept) {
                        Blast.log("SANDBOX: folder", folder.get(SharedFolderModel.NAME), "of app", appId,
                            "stays:", HohenheimViolations.reasonOf(kept));
                        gone = false;
                    }
                }
                return gone;
            }));
    }

    /** @return the names of the folders each app owns, by app id, in one read; an app with none is absent */
    public static @NonNull Map<Integer, List<String>> namesOwnedBy(@NonNull Collection<Integer> appIds) {
        return Computers.namesByOwner(Models.get(SharedFolderModel.class).findOwnedBy(List.copyOf(appIds)),
            folder -> folder.get(SharedFolderModel.OWNER_APP_ID), folder -> folder.get(SharedFolderModel.NAME));
    }

    // -- answers ------------------------------------------------------------------

    /** @return the folders as the app reads them: code, name, size limit, what they hold and the sandboxes using them */
    private static @NonNull List<Map<String, Object>> described(@NonNull List<Row> folders) {
        List<Integer> ids = folders.stream().map(folder -> (Integer) folder.get(SharedFolderModel.ID)).toList();
        Map<Integer, List<Integer>> users = usedBy(ids);
        Map<String, String> codes = RecordCodes.codesUnjudged(SharedFolderModel.MODEL_ID,
            ids.stream().map(String::valueOf).toList());
        List<Map<String, Object>> described = new ArrayList<>();
        for (Row folder : folders) {
            Integer id = folder.get(SharedFolderModel.ID);
            Long quota = folder.get(SharedFolderModel.QUOTA_BYTES);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("id", codes.get(String.valueOf(id)));
            body.put("name", nameOf(folder));
            body.put("quota_mb", quota == null ? null : Math.ceilDiv(quota, MIB));
            body.put("used_bytes", SharedFolders.usedBytes(folder));
            body.put("used_by", users.getOrDefault(id, List.of()));
            described.add(body);
        }
        return described;
    }

    /** @return per folder, the ids of the sandboxes whose computers hold a use of it, taken away or not */
    private static @NonNull Map<Integer, List<Integer>> usedBy(@NonNull List<Integer> folderIds) {
        if (folderIds.isEmpty()) {
            return Map.of();
        }
        List<Row> uses = Models.get(SharedFolderUseModel.class).find().noCache()
            .where(SharedFolderUseModel.FOLDER_ID.in(folderIds)).all();
        if (uses.isEmpty()) {
            return Map.of();
        }
        Set<Integer> computers = new LinkedHashSet<>();
        uses.forEach(use -> computers.add(use.get(SharedFolderUseModel.INSTANCE_ID)));
        Map<Integer, Integer> sandboxOf = new HashMap<>();
        for (Row sandbox : Models.get(SandboxModel.class).find().noCache()
                .where(SandboxModel.COMPUTER_ID.in(List.copyOf(computers))).all()) {
            sandboxOf.put(sandbox.get(SandboxModel.COMPUTER_ID), sandbox.get(SandboxModel.ID));
        }
        Map<Integer, List<Integer>> users = new HashMap<>();
        for (Row use : uses) {
            Integer sandboxId = sandboxOf.get((Integer) use.get(SharedFolderUseModel.INSTANCE_ID));
            if (sandboxId != null) {
                users.computeIfAbsent(use.get(SharedFolderUseModel.FOLDER_ID), ignored -> new ArrayList<>())
                    .add(sandboxId);
            }
        }
        return users;
    }

    private static @NonNull String joined(@NonNull List<Integer> ids) {
        return String.join(", ", ids.stream().map(String::valueOf).toList());
    }

    /**
     * @return the app's own name for one of its folders, its stored name less the part that keeps it the app's own
     *         (SharedFolders.ownedName); the stored name of one made before that part was stored
     */
    private static @NonNull String nameOf(@NonNull Row folder) {
        String stored = folder.get(SharedFolderModel.NAME);
        Integer owner = folder.get(SharedFolderModel.OWNER_APP_ID);
        String own = owner == null ? null : SharedFolders.ownName(owner, stored);
        return own == null ? stored : own;
    }

    /**
     * @return a refused make in the app's words: a name of the wrong shape (its length the app's own room) or one the
     *         app holds already (never naming the server or the stored name), else its server's failure, logged
     */
    private static @NonNull DomainRefusal madeRefusal(@NonNull Violations refused, int appId, @NonNull String name) {
        Microcopy words = refused.all().getFirst().message();
        return switch (words.key()) {
            case "shared_folder_name_invalid" -> Sandboxes.refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED,
                "sandbox_folder_name_invalid", Map.of("max", SharedFolders.ownNameMax(appId)));
            case "shared_folder_name_taken" -> Sandboxes.refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED,
                "sandbox_folder_name_taken", Map.of("name", name));
            default -> {
                Blast.log("SANDBOX: a folder", name, "was not made:", words.key());
                yield Sandboxes.refused(HohenheimRefusalReason.SANDBOX_UNAVAILABLE, "sandbox_server_failed", null);
            }
        };
    }
}
