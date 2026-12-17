package be.elevenways.hohenheim.server.sandbox;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceStatus;
import be.elevenways.hohenheim.model.SandboxModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.instance.MoveWork;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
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
            Microcopy moving = MoveWork.refusal(live);
            if (moving != null) {
                throw new DomainRefusal(HohenheimRefusalReason.SANDBOX_UNAVAILABLE, "the app is moving", moving);
            }
            Row incus = live == null ? null : Computers.incusOf(live);
            Refused gated = gate(live == null ? app : live, incus, Map.of(name, quotaMb));
            if (gated != null) {
                throw switch (gated.rule()) {
                    case NO_INCUS -> Sandboxes.refused(HohenheimRefusalReason.SANDBOX_NO_INCUS_HERE,
                        "sandbox_no_incus_here", null);
                    case QUOTA_UNENFORCED -> Sandboxes.refused(HohenheimRefusalReason.SANDBOX_FOLDER_QUOTA_UNENFORCED,
                        "sandbox_folder_quota_unenforced", null);
                    case PAST_ALLOWANCE -> Sandboxes.refused(HohenheimRefusalReason.SANDBOX_FOLDER_BUDGET_REACHED,
                        "sandbox_folder_budget_reached", Map.of("quota", quotaMb, "used", gated.usedMb(),
                            "max", gated.maxMb(), "largest", gated.largestMb()));
                };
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

    // -- the owner's backup --------------------------------------------------------

    /** One folder a restore of its owner's backup puts back: what the backup carries, and the folder standing now. */
    private record PutBack(BackupManifest.@NonNull FolderEntry entry, @Nullable Row standing) {
    }

    /**
     * What a restore of an app's folders did.
     *
     * @param folders  the folders put back, by the app's own names
     * @param usesLeft each use a folder made again did not get back ("computer at /path"): its computer is gone, or it
     *                 mounts another folder there now
     */
    public record PutBackFolders(@NonNull List<String> folders, @NonNull List<String> usesLeft) {
    }

    /**
     * Refuses a restore of the app's folders that could not be done whole, before anything of the app changes: the
     * same judgement {@link #restore} makes again under the app's lease.
     *
     * @throws Violations {@code backup_folders_no_incus}, {@code backup_folder_quota_unenforced},
     *                    {@code backup_folder_in_use}, {@code backup_folder_too_large}, {@code backup_folder_group_taken},
     *                    {@code backup_folder_left_standing}, {@code backup_folders_past_allowance} or the helper's
     *                    too-old words ({@link PrivilegedHelper#CONFINED_WRITE_SINCE}); {@code volume_unpack_no_room}
     *                    or {@code volume_unpack_room_unknown} for an area that cannot hold a folder beside it
     */
    public static void requireRestorable(@NonNull Row app, @NonNull List<BackupManifest.FolderEntry> carried) {
        // Each standing folder's content is fetched beside it first: its area holds both until the swap.
        Map<String, Long> needed = new LinkedHashMap<>();
        Map<String, List<String>> names = new LinkedHashMap<>();
        Map<String, Row> anyOn = new LinkedHashMap<>();
        for (PutBack put : planned(app, carried)) {
            if (put.standing() == null) {
                continue;
            }
            String path = SharedFolders.hostPathOf(put.standing());
            String root = path.substring(0, Math.max(0, path.lastIndexOf('/')));
            needed.merge(root, Math.max(0, Objects.requireNonNull(put.entry().payload().size(),
                "a restored folder is sized")), Math::addExact);
            names.computeIfAbsent(root, ignored -> new ArrayList<>()).add(put.entry().name());
            anyOn.putIfAbsent(root, put.standing());
        }
        for (Map.Entry<String, Long> root : needed.entrySet()) {
            String folders = String.join(", ", names.get(root.getKey()));
            long free = SharedFolders.freeBeside(anyOn.get(root.getKey()));
            if (free < 0) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_unpack_room_unknown")
                    .withArg("folders", folders).withArg("root", root.getKey()));
            }
            long want = Math.addExact(root.getValue(), DatabaseBackups.DUMP_FREE_RESERVE_BYTES);
            if (want > free) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_unpack_no_room")
                    .withArg("folders", folders).withArg("root", root.getKey()).withArg("needed", want)
                    .withArg("reserve", DatabaseBackups.DUMP_FREE_RESERVE_BYTES).withArg("free", free));
            }
        }
    }

    /** One standing folder a put back replaced, and the copy of what it held: its way back until let go of. */
    public record Swapped(@NonNull Row folder, @NonNull String back) {
    }

    /**
     * Fetches each standing folder's archived content beside it (SharedFolders.fetchBeside), everything judged
     * first ({@link #requireRestorable}); nothing of the app changes, and a failure removes what was fetched.
     *
     * AIDEV-NOTE: the caller began the app's restore (InstanceSnapshots.beginRestore): each copy is a line of its
     * journal before it exists. A folder deleted since is not fetched: {@link #restore} makes it again and fills it.
     *
     * @param stamp the restore's own, naming each folder beside
     * @return each standing folder's copy by the app's own name for it; the caller removes them ({@link #dropCopies})
     * @throws Violations as {@link #requireRestorable}, or {@code backup_folder_not_fetched} naming the folder and
     *                    why, nothing of the app changed
     */
    public static @NonNull Map<String, String> fetch(int appId, @NonNull List<BackupManifest.FolderEntry> carried,
                                                     InstanceVolumes.@NonNull Filler filler, @NonNull String stamp) {
        Row app = Objects.requireNonNull(Sandboxes.liveApp(appId), "the app whose folders are restored");
        Map<String, String> copies = new LinkedHashMap<>();
        Map<String, Row> standing = new LinkedHashMap<>();
        for (PutBack put : planned(app, carried)) {
            if (put.standing() == null) {
                continue;
            }
            String name = put.entry().name();
            standing.put(name, put.standing());
            try {
                copies.put(name, SharedFolders.fetchBeside(appId, put.standing(), name, stamp, filler));
            } catch (RuntimeException failed) {
                dropCopies(standing, copies);
                Violations refused = Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_folder_not_fetched")
                    .withArg("name", name).withArg("reason", HohenheimViolations.reasonOf(failed)));
                refused.initCause(failed);
                throw refused;
            }
        }
        return copies;
    }

    /** Removes the copies {@link #fetch} made, each of the folder of that name standing now. */
    public static void dropCopies(int appId, @NonNull Map<String, String> copies) {
        Map<String, Row> standing = new LinkedHashMap<>();
        Row incus = copies.isEmpty() ? null : Computers.incusOf(Objects.requireNonNull(
            Models.get(InstanceModel.class).findById(appId), "the app whose folders are restored"));
        for (String name : copies.keySet()) {
            Row folder = incus == null ? null : Models.get(SharedFolderModel.class).findNamed(
                incus.get(HostModel.ID), SharedFolders.ownedName(appId, name));
            if (folder != null) {
                standing.put(name, folder);
            } else {
                Blast.log("SANDBOX: the fetched copy", copies.get(name), "of a folder no longer there stays");
            }
        }
        dropCopies(standing, copies);
    }

    private static void dropCopies(@NonNull Map<String, Row> standing, @NonNull Map<String, String> copies) {
        copies.forEach((name, copy) -> {
            Row folder = standing.get(name);
            if (folder != null) {
                SharedFolders.dropCopy(folder, copy);
            }
        });
    }

    /**
     * Puts the app's folders back as its backup holds them, under the app's lease, everything judged again first
     * ({@link #requireRestorable}): each folder deleted since is made again by the gate of a make ({@link #gate}),
     * asking back the group it had, and filled, so a number its machine holds for another folder or a fill that fails
     * refuses the restore with the folders made so far removed again and no standing folder touched; then each
     * standing one becomes the copy {@link #fetch} made of its content (none of its computers may run), its way back
     * the copy of what it held; last the uses of the ones made again are attached to the app's computers that still
     * exist, by the rule the API's change of a computer's folders uses ({@link #attach}): a running one takes it at
     * its next start. A folder the app made after the backup stays as it is.
     *
     * AIDEV-NOTE: a standing folder is never emptied before its content stands whole beside it: fetched beside
     * (SharedFolders.fetchBeside), then swapped in (SharedFolders.swapIn). A failure part way puts back every folder
     * swapped so far from its way back and removes the ones made again: the app's folders stand as they were.
     *
     * @param copies  what {@link #fetch} made, by the app's own name for each folder
     * @param swapped receives each standing folder replaced and its way back, which the caller lets go of
     *                (SharedFolders.dropWayBack) once the restore stands, or puts back (SharedFolders.swapBack)
     * @throws Violations as {@link #requireRestorable}; {@code backup_folder_not_made} naming the folder its machine
     *                    could not make again or fill, every folder made again removed and nothing of the app changed;
     *                    or {@code backup_folder_not_put_back} naming the standing folder that could not be replaced,
     *                    every folder as it was
     */
    public static @NonNull PutBackFolders restore(int appId, @NonNull List<BackupManifest.FolderEntry> carried,
                                                  InstanceVolumes.@NonNull Filler filler,
                                                  @NonNull Map<String, String> copies, @NonNull String stamp,
                                                  @NonNull List<Swapped> swapped) {
        return Sandboxes.holdingApp(appId, Sandboxes.MAKE_WAIT_SECONDS, () -> {
            Row app = Objects.requireNonNull(Sandboxes.liveApp(appId), "the app whose folders are restored");
            List<PutBack> plan = planned(app, carried);
            Row incus = Objects.requireNonNull(Computers.incusOf(app), "the app's Incus server");
            Map<String, Row> remade = new LinkedHashMap<>();
            for (PutBack put : plan) {
                if (put.standing() != null) {
                    continue;
                }
                try {
                    remade.put(put.entry().name(), remade(appId, incus, put.entry()));
                } catch (RuntimeException failed) {
                    throw notMade(put.entry().name(), failed, remade.values(), incus);
                }
            }
            for (PutBack put : plan) {
                if (put.standing() != null) {
                    continue;
                }
                try {
                    SharedFolders.fill(remade.get(put.entry().name()), put.entry().name(), filler);
                } catch (RuntimeException failed) {
                    throw notMade(put.entry().name(), failed, remade.values(), incus);
                }
            }
            for (PutBack put : plan) {
                if (put.standing() == null) {
                    continue;
                }
                String name = put.entry().name();
                try {
                    String copy = copies.get(name);
                    if (copy == null) {
                        throw new IllegalStateException("its content was not fetched beside it: it stood since");
                    }
                    swapped.add(new Swapped(put.standing(), SharedFolders.swapIn(appId, put.standing(), copy, stamp)));
                } catch (RuntimeException failed) {
                    List<String> notBack = swapBack(swapped, failed);
                    List<String> stayed = removeRemade(remade.values(), failed, incus);
                    Violations refused = Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_folder_not_put_back")
                        .withArg("name", name).withArg("reason", HohenheimViolations.reasonOf(failed))
                        .withArg("left", stayed.isEmpty() ? Microcopy.literal("") : HohenheimMicrocopy.VIOLATIONS
                            .of("backup_folders_made_again_left").withArg("names", String.join(", ", stayed)))
                        .withArg("stuck", notBack.isEmpty() ? Microcopy.literal("") : HohenheimMicrocopy.VIOLATIONS
                            .of("backup_folders_not_back").withArg("names", String.join(", ", notBack))));
                    refused.initCause(failed);
                    throw refused;
                }
            }
            List<String> usesLeft = new ArrayList<>();
            for (PutBack put : plan) {
                if (put.standing() == null) {
                    usesLeft.addAll(attachedAgain(appId, remade.get(put.entry().name()), put.entry().uses()));
                }
            }
            return new PutBackFolders(plan.stream().map(put -> put.entry().name()).toList(), List.copyOf(usesLeft));
        });
    }

    /**
     * Puts every folder of {@code swapped} back from its way back, last first, and empties the list.
     *
     * @return the names of those that could not be put back, each failure added to {@code failed}
     */
    public static @NonNull List<String> swapBack(@NonNull List<Swapped> swapped, @NonNull RuntimeException failed) {
        List<String> notBack = new ArrayList<>();
        for (Swapped each : swapped.reversed()) {
            try {
                SharedFolders.swapBack(each.folder(), each.back());
            } catch (RuntimeException kept) {
                failed.addSuppressed(kept);
                notBack.add(nameOf(each.folder()));
            }
        }
        swapped.clear();
        return notBack;
    }

    /** @return the refusal of a folder that could not be made again or filled, every folder made again removed */
    private static @NonNull Violations notMade(@NonNull String name, @NonNull RuntimeException failed,
                                               @NonNull Collection<Row> made, @NonNull Row incus) {
        List<String> stayed = removeRemade(made, failed, incus);
        Violations refused = Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_folder_not_made")
            .withArg("name", name).withArg("reason", HohenheimViolations.reasonOf(failed))
            .withArg("left", stayed.isEmpty() ? Microcopy.literal("") : HohenheimMicrocopy.VIOLATIONS
                .of("backup_folders_made_again_left").withArg("names", String.join(", ", stayed))));
        refused.initCause(failed);
        return refused;
    }

    /**
     * Removes the folders a failed restore made again, each failure added to the restore's own.
     *
     * AIDEV-NOTE: each goes through the folder's removal (SharedFolders.afterFolderRemove), which destroys its directory
     * and gives its group number back; a directory its server did not destroy is recorded as left, its number held
     * until the settling removes it (SharedFolders.giveBackReleases), and named here.
     *
     * @return the app's own names of those still on their server: their removal failed, or their directory was left
     */
    private static @NonNull List<String> removeRemade(@NonNull Collection<Row> made, @NonNull RuntimeException failed,
                                                      @NonNull Row incus) {
        List<String> stayed = new ArrayList<>();
        List<Row> removed = new ArrayList<>();
        for (Row folder : made) {
            try {
                ExecutionIdentity.runAsSystem(PURPOSE, () -> Models.get(SharedFolderModel.class).delete(folder));
                removed.add(folder);
            } catch (RuntimeException kept) {
                failed.addSuppressed(kept);
                stayed.add(nameOf(folder));
            }
        }
        if (!removed.isEmpty()) {
            Set<String> left = new LinkedHashSet<>();
            SharedFolders.leftOn(incus).forEach(one -> left.add(one.path()));
            for (Row folder : removed) {
                if (left.contains(SharedFolders.hostPathOf(folder))) {
                    stayed.add(nameOf(folder));
                }
            }
        }
        return stayed;
    }

    /**
     * @return each carried folder with the one standing now, the whole restore judged doable first: no computer of a
     *         standing folder may run, every folder's content fits the size limit it lands in, a group asked back is
     *         no other folder's in this installation (its machine answers for the rest when it is made), no directory
     *         a removal left stands where one is made again, the folders made again pass the gate of a make, and the
     *         machine's helper unpacks a folder confined
     */
    private static @NonNull List<PutBack> planned(@NonNull Row app, @NonNull List<BackupManifest.FolderEntry> carried) {
        int appId = app.get(InstanceModel.ID);
        Row incus = Computers.incusOf(app);
        SharedFolderModel model = Models.get(SharedFolderModel.class);
        List<PutBack> plan = new ArrayList<>();
        Map<String, Long> made = new LinkedHashMap<>();
        Map<String, SharedFolders.Left> left = new HashMap<>();
        if (incus != null && !carried.isEmpty()) {
            SharedFolders.leftOn(incus).forEach(one -> left.put(one.path(), one));
        }
        for (BackupManifest.FolderEntry entry : incus == null ? List.<BackupManifest.FolderEntry>of() : carried) {
            int serverId = incus.get(HostModel.ID);
            Row standing = model.findNamed(serverId, SharedFolders.ownedName(appId, entry.name()));
            Long limit;
            if (standing != null) {
                List<String> running = runningUsers(standing);
                if (!running.isEmpty()) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_folder_in_use")
                        .withArg("name", entry.name()).withArg("computers", String.join(", ", running)));
                }
                Long quota = standing.get(SharedFolderModel.QUOTA_BYTES);
                limit = quota == null || quota <= 0 ? null : quota;
            } else {
                Integer group = entry.group();
                if (group != null && model.find().noCache().where(SharedFolderModel.SERVER_ID.eq(serverId))
                        .where(SharedFolderModel.GROUP_ID.eq(group)).count() > 0) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_folder_group_taken")
                        .withArg("name", entry.name()).withArg("group", group));
                }
                // A removal that could not destroy the folder's directory left it there with what it held: made
                // again, the folder would hold that, so the restore waits until the settling removed it.
                SharedFolders.Left leftover = left.get(SharedFolders.pathOn(StorageAreas.first(incus),
                    SharedFolders.ownedName(appId, entry.name())));
                if (leftover != null) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_folder_left_standing")
                        .withArg("name", entry.name()).withArg("path", leftover.path())
                        .withArg("why", leftover.reason().words())
                        .withArg("server", String.valueOf((Object) incus.get(HostModel.NAME))));
                }
                limit = entry.quotaBytes();
                made.put(entry.name(), limit == null ? null : Math.ceilDiv(limit, MIB));
            }
            // A restore's folders are sized (a tar by its file, a Borg archive's by Borg's own list): never unknown here.
            long held = Objects.requireNonNull(entry.heldBytes(), "a restored folder is sized");
            if (limit != null && held > limit) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_folder_too_large")
                    .withArg("name", entry.name()).withArg("held", held).withArg("limit", limit));
            }
            plan.add(new PutBack(entry, standing));
        }
        Refused refused = gate(app, incus, made);
        if (refused != null) {
            throw Violations.ofForm(switch (refused.rule()) {
                case NO_INCUS -> HohenheimMicrocopy.VIOLATIONS.of("backup_folders_no_incus")
                    .withArg("name", String.valueOf((Object) app.get(InstanceModel.NAME)));
                case QUOTA_UNENFORCED -> HohenheimMicrocopy.VIOLATIONS.of("backup_folder_quota_unenforced")
                    .withArg("name", String.valueOf((Object) app.get(InstanceModel.NAME)));
                case PAST_ALLOWANCE -> HohenheimMicrocopy.VIOLATIONS.of("backup_folders_past_allowance")
                    .withArg("names", String.join(", ", refused.names())).withArg("needed", refused.neededMb())
                    .withArg("used", refused.usedMb()).withArg("max", refused.maxMb())
                    .withArg("largest", refused.largestMb());
            });
        }
        // A folder's content is its tenant's writing: put back only by a helper that unpacks it confined.
        if (!plan.isEmpty()) {
            Microcopy older = PrivilegedHelperCheck.verbRefusal(PrivilegedHelperCheck.askedForVerb(incus,
                PrivilegedHelper.Verb.VOLUME_WRITE, PrivilegedHelper.CONFINED_WRITE_SINCE),
                PrivilegedHelper.Verb.VOLUME_WRITE, PrivilegedHelper.CONFINED_WRITE_SINCE);
            if (older != null) {
                throw Violations.ofForm(older);
            }
        }
        return plan;
    }

    /** A rule of {@link #gate} that folders to be made break. */
    private enum Gate {
        /** The app's machine has no Incus that Hohenheim knows. */
        NO_INCUS,
        /** The storage its folders are made on cannot keep a size limit. */
        QUOTA_UNENFORCED,
        /** The folders together, or one alone, go past the app's folder allowance. */
        PAST_ALLOWANCE
    }

    /**
     * What {@link #gate} refused, with what its words name.
     *
     * @param names    the folders the rule refuses
     * @param neededMb what the folders to make ask together
     */
    private record Refused(@NonNull Gate rule, @NonNull List<String> names, long neededMb, long usedMb, long maxMb,
                           long largestMb) {
    }

    /**
     * THE gate a folder made for the app passes, by its make and by a restore that makes it again: an Incus host of
     * the app's own machine whose storage keeps a size limit, and the app's folders within its allowance, none past
     * the largest one folder may have.
     *
     * @param limitsMb each folder to make by its own name, its size limit in MB (a make's within 1 to
     *                 {@link #MAX_QUOTA_MB}, read so), null for a restored one its operator took the limit of, made
     *                 again so and counted as nothing ({@link #usedMb}); empty for a restore that makes none, which
     *                 still needs the host and a storage keeping limits for the ones it replaces
     * @return why they may not be made, null when they may
     */
    private static @Nullable Refused gate(@NonNull Row app, @Nullable Row incus, @NonNull Map<String, Long> limitsMb) {
        List<String> names = List.copyOf(limitsMb.keySet());
        if (incus == null) {
            return new Refused(Gate.NO_INCUS, names, 0, 0, 0, 0);
        }
        // A size limit is the allowance's whole meaning: a storage that cannot keep one makes no folder.
        if (!StorageAreas.first(incus).kind().supportsQuota()) {
            return new Refused(Gate.QUOTA_UNENFORCED, names, 0, 0, 0, 0);
        }
        if (limitsMb.isEmpty()) {
            return null;
        }
        long needed = 0;
        long largest = 0;
        for (Long mb : limitsMb.values()) {
            if (mb != null) {
                needed += mb;
                largest = Math.max(largest, mb);
            }
        }
        SandboxBudget budget = SandboxBudget.of(app);
        long used = usedMb(app.get(InstanceModel.ID));
        long largestAllowed = budget.largestFolderMb() > 0 ? budget.largestFolderMb() : budget.folderMb();
        if ((budget.largestFolderMb() > 0 && largest > budget.largestFolderMb()) || used + needed > budget.folderMb()) {
            return new Refused(Gate.PAST_ALLOWANCE, names, needed, used, budget.folderMb(), largestAllowed);
        }
        return null;
    }

    /** @return the names of the computers holding a use of the folder whose guest may run: neither created nor stopped */
    private static @NonNull List<String> runningUsers(@NonNull Row folder) {
        List<Integer> computers = new ArrayList<>();
        for (Row use : Models.get(SharedFolderUseModel.class).findOf(folder.get(SharedFolderModel.ID))) {
            computers.add(use.get(SharedFolderUseModel.INSTANCE_ID));
        }
        if (computers.isEmpty()) {
            return List.of();
        }
        List<String> running = new ArrayList<>();
        for (Row computer : Models.get(InstanceModel.class).find().noCache()
                .where(InstanceModel.ID.in(computers)).all()) {
            InstanceStatus status = InstanceStatus.forToken(computer.get(InstanceModel.STATUS));
            if (status != InstanceStatus.STOPPED && status != InstanceStatus.CREATED) {
                running.add(computer.get(InstanceModel.NAME));
            }
        }
        return running;
    }

    /**
     * @return the folder made again for the app as {@link #make} makes one, past the same gate ({@link #planned}),
     *         asking back the group it had: its machine refuses one another folder holds there
     */
    private static @NonNull Row remade(int appId, @NonNull Row incus, BackupManifest.@NonNull FolderEntry entry) {
        return ExecutionIdentity.supplyAsSystem(PURPOSE, () -> {
            SharedFolderModel folders = Models.get(SharedFolderModel.class);
            Row row = folders.createEmptyRow();
            row.set(SharedFolderModel.SERVER_ID, incus.get(HostModel.ID));
            row.set(SharedFolderModel.NAME, SharedFolders.ownedName(appId, entry.name()));
            row.set(SharedFolderModel.QUOTA_BYTES, entry.quotaBytes());
            row.set(SharedFolderModel.OWNER_APP_ID, appId);
            row.set(SharedFolderModel.GROUP_ID, entry.group());
            return folders.save(row);
        });
    }

    /**
     * Attaches a folder made again to the app's computers its backup names that still exist, each beside the folders
     * it mounts now.
     *
     * @return each use not attached again, "computer at /path"
     */
    private static @NonNull List<String> attachedAgain(int appId, @NonNull Row folder,
                                                       @NonNull List<BackupManifest.FolderUse> uses) {
        List<String> left = new ArrayList<>();
        for (BackupManifest.FolderUse use : uses) {
            Row computer = Models.get(InstanceModel.class).find().noCache()
                .where(InstanceModel.OWNER_APP_ID.eq(appId)).where(InstanceModel.NAME.eq(use.computer())).first();
            try {
                if (computer == null) {
                    throw new IllegalStateException("the computer is gone");
                }
                int computerId = computer.get(InstanceModel.ID);
                List<Attach> asked = new ArrayList<>(heldBy(appId, computerId));
                asked.add(new Attach(folder, use.path(), use.writes()));
                attach(computerId, appId, asked);
            } catch (RuntimeException refused) {
                Blast.log("SANDBOX: folder", folder.get(SharedFolderModel.NAME), "was not attached again to",
                    use.computer(), "at", use.path(), "-", HohenheimViolations.reasonOf(refused));
                left.add(use.computer() + " at " + use.path());
            }
        }
        return left;
    }

    /** @return the uses of the app's folders a computer holds now, taken away ones left out, as {@link #attach} asks */
    private static @NonNull List<Attach> heldBy(int appId, int computerId) {
        Map<Integer, Row> owned = new HashMap<>();
        for (Row folder : Models.get(SharedFolderModel.class).findOwnedBy(List.of(appId))) {
            owned.put(folder.get(SharedFolderModel.ID), folder);
        }
        List<Attach> held = new ArrayList<>();
        for (Row use : Models.get(SharedFolderUseModel.class).findOfApp(computerId)) {
            Row folder = owned.get((Integer) use.get(SharedFolderUseModel.FOLDER_ID));
            if (folder != null && use.get(SharedFolderUseModel.TAKEN_AWAY_AT) == null) {
                held.add(new Attach(folder, use.get(SharedFolderUseModel.CONTAINER_PATH),
                    Boolean.TRUE.equals(use.get(SharedFolderUseModel.WRITES))));
            }
        }
        return held;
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
