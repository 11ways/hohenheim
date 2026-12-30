package be.elevenways.hohenheim.server.application;

import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.hohenheim.model.OperationStatus;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.ArtifactOperationModel;
import be.elevenways.hohenheim.model.ArtifactSourceModel;
import be.elevenways.hohenheim.model.BuildOperationModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.BootSettle;
import be.elevenways.hohenheim.server.DataDirectory;
import be.elevenways.hohenheim.server.cms.WithheldFailure;
import be.elevenways.hohenheim.server.host.HostLeases;
import be.elevenways.hohenheim.server.instance.ConsoleRedaction;
import be.elevenways.hohenheim.server.instance.DeployStartPolicy;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.ReleaseOperationModel;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardCopyOption;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Immutable artifact ownership over the existing health-gated application release lane. */
public final class ArtifactDeploys {
    static final String BUILD_STAMP = "META-INF/blast/build-info.tsv";
    static final int MAX_STAMP_BYTES = (int) ByteUnit.KILOBYTE.bytes(256);
    private static final long MAX_INFLATED_BYTES = ByteUnit.GIGABYTE.factor();
    /** The most members one artifact may hold: a fat server jar of this workspace holds about 70,000. */
    static final int MAX_ENTRIES = 262_144;
    private static final int MAX_DIRECTORY_BYTES = (int) ByteUnit.MEGABYTE.bytes(32);
    private static final long END_SIGNATURE = 0x06054b50L;
    private static final long WIDE_END_SIGNATURE = 0x06064b50L;
    private static final long WIDE_LOCATOR_SIGNATURE = 0x07064b50L;
    private static final int WIDE_END_BYTES = 56;
    private static final int WIDE_LOCATOR_BYTES = 20;

    private ArtifactDeploys() {}

    public static File directoryFor(int applicationId) {
        return DataDirectory.resolve("artifacts", InstanceModel.MODEL_ID.getPath(), String.valueOf(applicationId))
            .toFile();
    }

    /** Deletes every program uploaded for an application whose rows are gone; one the disk keeps is logged. */
    public static void discard(int applicationId) {
        Path programs = directoryFor(applicationId).toPath();
        try {
            FileTrees.delete(programs);
        } catch (IOException kept) {
            Blast.log("ARTIFACT: the uploaded programs of the deleted application", applicationId, "stay in",
                programs, "-", kept.getMessage());
        }
    }

    public static Path uploadPathFor(int applicationId) throws IOException {
        // Fence even the HTTP streaming window: a boot sweep on a rival controller must
        // not mistake an old, still-uploading request for abandoned scratch.
        Row application = ApplicationReleases.requireApplication(applicationId);
        HostLeases.production().requireFence(
            HostModel.canonicalHostId(application.get(InstanceModel.HOST_ID)));
        Path uploads = directoryFor(applicationId).toPath().resolve("uploads");
        Files.createDirectories(uploads);
        return Files.createTempFile(uploads, "upload-", ".jar");
    }

    /** Persist before handing work to a thread. The uploaded bytes already have an exact identity. */
    public static Row accept(int siteId, int applicationId, Path upload) {
        var model = Models.get(ArtifactOperationModel.class);
        Row operation = model.createEmptyRow();
        operation.set(ArtifactOperationModel.SITE_ID, siteId);
        operation.set(ArtifactOperationModel.APPLICATION_ID, applicationId);
        operation.set(ArtifactOperationModel.ARTIFACT_SHA256, digestOf(upload));
        operation.set(ArtifactOperationModel.STATUS, ArtifactOperationModel.LIFECYCLE.stored(OperationStatus.PENDING));
        model.save(operation);
        return operation;
    }

    /** Every accepted attempt, including pre-build refusal, reaches a durable terminal status. */
    public static void run(int operationId, Path upload, DeployTrigger trigger) {
        try {
            runAccepted(operationId, upload, trigger);
        } finally {
            deleteUpload(upload);
        }
    }

    private static void runAccepted(int operationId, Path upload, DeployTrigger trigger) {
        Row operation = Models.get(ArtifactOperationModel.class).findById(operationId);
        if (operation == null) {
            return;
        }
        int applicationId = operation.get(ArtifactOperationModel.APPLICATION_ID);
        InstanceOperationLock.production().exclusive(applicationId,
                InstanceOperationLock.Contention.QUEUE, () -> {
            boolean completed = false;
            // The app's claim is held: a release operation newer than this one is this upload's own.
            Integer before = ReleaseEngine.newestOperationId(applicationId);
            try {
                operation.set(ArtifactOperationModel.STATUS,
                    ArtifactOperationModel.LIFECYCLE.stored(OperationStatus.RUNNING));
                Models.get(ArtifactOperationModel.class).save(operation);
                Row application = ApplicationReleases.requireApplication(applicationId);
                // The admission every deploy lane shares; on this background thread its power
                // half passes (the API asked CONFIG on the request thread), and the
                // databases-ready half is what keeps a release from booting without its
                // credentials.
                InstanceService.requireDeployAdmitted(applicationId);
                Microcopy declined = DeployStartPolicy.declineToStartStored(trigger,
                    ApplicationReleases.ownedServing(applicationId), application);
                if (declined != null) throw Violations.ofForm(declined);
                validateJar(upload);
                String digest = operation.get(ArtifactOperationModel.ARTIFACT_SHA256);
                Path artifact = own(upload, directoryFor(applicationId).toPath(), digest);
                Map<String, Object> overrides = facts(artifact, digest);
                ReleaseEngine.SourceIdentity requested = ReleaseEngine.sourceIdentity(applicationId,
                    ApplicationReleases.resolvedSettings(application, overrides));
                ApplicationReleases.Release release = DeployAttribution.supply(trigger,
                    () -> ApplicationReleases.converge(applicationId, overrides));
                Row serving = ApplicationReleases.ownedServing(applicationId);
                Map<String, Object> settings = serving == null ? Map.of() : ApplicationReleases.storedSettings(serving);
                // A failed candidate can leave the old healthy release serving, including
                // the SAME JAR with old environment/runtime settings. Success requires the
                // entire requested source, not merely matching executable bytes.
                if (serving == null || release.instanceId() != serving.get(InstanceModel.ID)
                        || !digest.equals(settings.get("commit_sha"))
                        || !requested.madeFrom(serving)) {
                    // Kept beside the old release: refused, or pinned by a roll back to the release that serves.
                    releaseFailed(operation, trigger, before, release.refused() != null || release.unchanged() == null
                        ? release.refused() : Violations.ofForm(release.unchanged()));
                    return;
                }
                operation.set(ArtifactOperationModel.INSTANCE_ID, release.instanceId());
                operation.set(ArtifactOperationModel.IMAGE_ID, String.valueOf(settings.get(InstanceKindFields.IMAGE)));
                Db.currentOrDefault().withTransaction(transaction -> saveSource(applicationId, digest));
                finish(operation, ArtifactOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED), null);
                completed = true;
                History.event(Models.get(InstanceModel.class), applicationId,
                    Change.fact(HohenheimActivityAction.DEPLOYED, Map.of(HohenheimActivityAction.TRIGGER_KEY,
                        trigger.word())));
            } catch (IOException invalid) {
                logFailed(operation, invalid);
                finish(operation, ArtifactOperationModel.LIFECYCLE.stored(OperationStatus.FAILED),
                    "artifact_unreadable");
            } catch (RuntimeException failed) {
                if (completed) {
                    // What it deployed serves; only the history's line of it is missing.
                    logFailed(operation, failed);
                } else {
                    releaseFailed(operation, trigger, before, failed);
                }
            }
        });
    }

    /**
     * Ends an upload no release of it came to serve for, naming the release operation that says why.
     *
     * AIDEV-NOTE: only a refusal's own words are kept and answered. An unknown failure's text (a build's, a program's)
     * can carry a secret: its receipt says the code alone, and the log, redacted, names the upload it is of.
     *
     * @param before  the app's newest release operation before this upload's own, null when it had none
     * @param failure why no release of it serves, null when the pass ended on another release and said nothing
     */
    private static void releaseFailed(@NonNull Row operation, @NonNull DeployTrigger trigger, @Nullable Integer before,
                                      @Nullable RuntimeException failure) {
        if (StoredRefusalWords.wordsOf(failure) == null) {
            logFailed(operation, failure);
        } else {
            int applicationId = operation.get(ArtifactOperationModel.APPLICATION_ID);
            Integer made = ReleaseEngine.newestOperationId(applicationId);
            operation.set(ArtifactOperationModel.RELEASE_OPERATION_ID, made != null && !made.equals(before) ? made
                : DeployAttribution.supply(trigger, () -> ReleaseEngine.recordRefused(applicationId,
                    operation.get(ArtifactOperationModel.ARTIFACT_SHA256), failure)));
        }
        finish(operation, ArtifactOperationModel.LIFECYCLE.stored(OperationStatus.FAILED), "artifact_release_failed");
    }

    private static void logFailed(@NonNull Row operation, @Nullable Exception failure) {
        int applicationId = operation.get(ArtifactOperationModel.APPLICATION_ID);
        Blast.log("ARTIFACT: upload", operation.get(ArtifactOperationModel.ID), "of application", applicationId,
            "failed -", failure == null ? "another release serves than one of it" : failure.getClass().getSimpleName()
                + ": " + ConsoleRedaction.reasonOf(InstanceModel.MODEL_ID, applicationId, failure));
    }

    public static void handoffFailed(Row operation) {
        finish(operation, ArtifactOperationModel.LIFECYCLE.stored(OperationStatus.FAILED), "artifact_upload_failed");
    }

    /**
     * Stamp the operation's terminal status once its application's claim is let go
     * ({@link InstanceOperationLock#afterRelease}), at once when nothing holds it: a client that polls the operation
     * until it ended and acts on the application at once is never refused by this deploy.
     *
     * AIDEV-NOTE: the success stamp used to commit in one transaction with the promoted source pointer. A controller
     * killed between the two now leaves the pointer promoted and the row in flight, which the boot settle stamps
     * interrupted; the pointer names the release that is serving, so it stays true.
     */
    private static void finish(Row operation, String status, @Nullable String error) {
        Instant finished = Now.instant();
        Integer applicationId = operation.get(ArtifactOperationModel.APPLICATION_ID);
        Runnable stamp = () -> {
            operation.set(ArtifactOperationModel.STATUS, status);
            operation.set(ArtifactOperationModel.ERROR, error);
            operation.set(ArtifactOperationModel.FINISHED_AT, finished);
            Models.get(ArtifactOperationModel.class).save(operation);
        };
        if (applicationId == null) {
            stamp.run();
            return;
        }
        InstanceOperationLock.production().afterRelease(applicationId, stamp);
    }

    /** No path from a request/record is trusted: ownership is derived from app + digest. */
    static Path own(Path upload, Path applicationDirectory, String digest) throws IOException {
        Path artifact = artifactPath(applicationDirectory, digest);
        Files.createDirectories(artifact.getParent());
        Files.setPosixFilePermissions(upload, PosixFilePermissions.fromString("r--r--r--"));
        try {
            // Atomic create-if-absent: duplicate uploads never replace bytes being read by a build.
            Files.createLink(artifact, upload);
        } catch (FileAlreadyExistsException duplicate) {
            if (!digest.equals(digestOf(artifact))) throw new IOException("Artifact identity mismatch");
        }
        return artifact;
    }

    private static Path artifactPath(Path applicationDirectory, String digest) {
        if (!DigestAlgorithm.SHA_256.isHex(digest)) throw new IllegalArgumentException("Invalid artifact identity");
        return applicationDirectory.resolve("sha256").resolve(digest).resolve("app.jar");
    }

    private static Map<String, Object> facts(Path artifact, String digest) {
        return Map.of("artifact_path", artifact.toAbsolutePath().toString(), "commit_sha", digest,
            "builder", BuildOperationModel.KIND_DOCKERFILE, "dockerfile", "Dockerfile");
    }

    /** Only a healthy release or authenticated restore into a new application promotes this pointer. */
    public static Map<String, Object> sourceOverrides(int applicationId) {
        Row source = Models.get(ArtifactSourceModel.class).findById(applicationId);
        if (source == null) return Map.of();
        String digest = source.get(ArtifactSourceModel.ARTIFACT_SHA256);
        return facts(artifactPath(directoryFor(applicationId).toPath(), digest), digest);
    }

    public static @Nullable Path acceptedArtifact(int applicationId) {
        Map<String, Object> source = sourceOverrides(applicationId);
        return source.isEmpty() ? null : Path.of((String) source.get("artifact_path"));
    }

    /** The rollback-aware backup source: identity from the serving spec, never the forward pointer. */
    public static @Nullable Path servingArtifact(int applicationId) {
        return InstanceOperationLock.production().exclusive(applicationId,
                InstanceOperationLock.Contention.QUEUE, () -> {
            Row serving = ApplicationReleases.ownedServing(applicationId);
            if (serving == null) return null;
            Map<String, Object> settings = ApplicationReleases.storedSettings(serving);
            if (settings.get("artifact_path") == null) return null;
            return artifactPath(directoryFor(applicationId).toPath(), (String) settings.get("commit_sha"));
        });
    }

    /** Operator-only encrypted backup restoration, never a deployment or fabricated success receipt. */
    public static void restoreSource(int newAppId, Path artifact) throws IOException {
        IOException[] failed = new IOException[1];
        InstanceOperationLock.production().exclusive(newAppId,
                InstanceOperationLock.Contention.QUEUE, () -> {
            try {
                restoreSourceLocked(newAppId, artifact);
            } catch (IOException unreadable) {
                failed[0] = unreadable;
            }
        });
        if (failed[0] != null) {
            throw failed[0];
        }
    }

    /** {@link #restoreSource}'s body; the caller holds the application's operation lock. */
    private static void restoreSourceLocked(int newAppId, Path artifact) throws IOException {
        ApplicationReleases.requireApplication(newAppId);
        if (acceptedArtifact(newAppId) != null || !ApplicationReleases.ownedInstances(newAppId).isEmpty()
                || Models.get(ArtifactOperationModel.class).find()
                    .where(ArtifactOperationModel.APPLICATION_ID.eq(newAppId)).first() != null) {
            throw new IllegalStateException("Artifact restore requires a new application");
        }
        validateJar(artifact);
        Path upload = uploadPathFor(newAppId);
        try {
            Files.copy(artifact, upload, StandardCopyOption.REPLACE_EXISTING);
            String digest = digestOf(upload);
            own(upload, directoryFor(newAppId).toPath(), digest);
            saveSource(newAppId, digest);
        } finally {
            deleteUpload(upload);
        }
    }

    private static void saveSource(int applicationId, String digest) {
        var model = Models.get(ArtifactSourceModel.class);
        Row source = model.createEmptyRow();
        source.set(ArtifactSourceModel.APPLICATION_ID, applicationId);
        source.set(ArtifactSourceModel.ARTIFACT_SHA256, digest);
        model.save(source);
    }

    /** @param reader who the receipt is answered to: why it failed is worded as the app's deploys word it to them */
    public static @Nullable Map<String, Object> operation(int siteId, int applicationId, int operationId,
                                                           @NonNull AccessContext reader) {
        Row row = Models.get(ArtifactOperationModel.class).find()
            .where(ArtifactOperationModel.ID.eq(operationId))
            .where(ArtifactOperationModel.SITE_ID.eq(siteId))
            .where(ArtifactOperationModel.APPLICATION_ID.eq(applicationId)).first();
        if (row == null) return null;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("operation_id", row.get(ArtifactOperationModel.ID));
        result.put("status", row.get(ArtifactOperationModel.STATUS));
        result.put("artifact_sha256", row.get(ArtifactOperationModel.ARTIFACT_SHA256));
        result.put("instance_id", row.get(ArtifactOperationModel.INSTANCE_ID));
        result.put("image_id", row.get(ArtifactOperationModel.IMAGE_ID));
        result.put("error", row.get(ArtifactOperationModel.ERROR));
        Integer releaseId = row.get(ArtifactOperationModel.RELEASE_OPERATION_ID);
        Row release = releaseId == null ? null : Models.get(ReleaseOperationModel.class).findById(releaseId);
        String reason = release == null ? "" : WithheldFailure.ofWork(reader).shown(
            release.get(ReleaseOperationModel.FAILURE_REASON), release.get(ReleaseOperationModel.FAILURE_WORDS));
        result.put("reason", reason.isEmpty() ? null : reason);
        return result;
    }

    /** Report serving release identity, not the newest upload (which may have failed or been rolled back). */
    public static Map<String, Object> current(int applicationId) {
        return InstanceOperationLock.production().exclusive(applicationId,
                InstanceOperationLock.Contention.QUEUE, () -> {
            Row serving = ApplicationReleases.ownedServing(applicationId);
            Map<String, Object> settings = serving == null ? Map.of() : ApplicationReleases.storedSettings(serving);
            String digest = settings.get("artifact_path") == null ? null : (String) settings.get("commit_sha");
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("status", digest == null ? "absent"
                : new InstanceService().liveStatus(applicationId).state() == ContainerState.RUNNING ? "running"
                : "stopped");
            result.put("artifact_sha256", digest);
            result.put("instance_id", digest == null ? null : serving.get(InstanceModel.ID));
            result.put("image_id", digest == null ? null : settings.get(InstanceKindFields.IMAGE));
            result.put("stamps", digest == null ? null
                    : readStamp(artifactPath(directoryFor(applicationId).toPath(), digest)));
            return result;
        });
    }

    public static void recoverInterrupted() {
        for (Row operation : Models.get(ArtifactOperationModel.class).find()
                .where(ArtifactOperationModel.STATUS.in(
                    ArtifactOperationModel.LIFECYCLE.stored(OperationStatus::inFlight)))
                .all()) {
            Instant written = operation.get(ArtifactOperationModel.UPDATED_AT);
            if (written == null) written = operation.get(ArtifactOperationModel.CREATED_AT);
            if (BootSettle.writtenByThisProcess(written)) continue;
            int applicationId = operation.get(ArtifactOperationModel.APPLICATION_ID);
            // Boot settle reclaims a trashed application's scratch too (trashed included).
            Row application = StoredRows.byId(Models.get(InstanceModel.class), applicationId);
            if (application == null) {
                finish(operation, ArtifactOperationModel.LIFECYCLE.stored(OperationStatus.INTERRUPTED),
                    "artifact_interrupted");
                continue;
            }
            // The claim of a stored record: a deleted application has no live one to hold.
            settling(applicationId, () -> BootSettle.underBorrowedHostLease(HostLeases.production(),
                HostModel.canonicalHostId(application.get(InstanceModel.HOST_ID)), () ->
                    InstanceOperationLock.production().exclusiveStored(applicationId,
                            InstanceOperationLock.Contention.QUEUE, () -> {
                        finish(operation, ArtifactOperationModel.LIFECYCLE.stored(OperationStatus.INTERRUPTED),
                            "artifact_interrupted");
                        cleanupUploads(directoryFor(applicationId).toPath().resolve("uploads"),
                                BootSettle.processStart());
                        return null;
                    })));
        }
        // A killed HTTP upload has no receipt yet. Reclaim those too, under the same host fence.
        for (Row application : Models.get(InstanceModel.class).find().withTrashed()
                .where(InstanceModel.KIND.eq("hohenheim:application")).all()) {
            int applicationId = application.get(InstanceModel.ID);
            Path uploads = directoryFor(applicationId).toPath().resolve("uploads");
            if (!Files.isDirectory(uploads)) continue;
            settling(applicationId, () -> BootSettle.underBorrowedHostLease(HostLeases.production(),
                HostModel.canonicalHostId(application.get(InstanceModel.HOST_ID)), () ->
                    cleanupUploads(uploads, BootSettle.processStart())));
        }
    }

    /** Runs one application's part of a start's sweep; its failure is logged and never keeps the next from its own. */
    private static void settling(int applicationId, @NonNull Runnable part) {
        try {
            part.run();
        } catch (RuntimeException failed) {
            Blast.log("ARTIFACT: the start left application", applicationId, "as it was -", failed.getMessage());
        }
    }

    static void cleanupUploads(Path uploads, Instant before) {
        if (!Files.isDirectory(uploads)) return;
        try (var files = Files.list(uploads)) {
            files.filter(path -> {
                try { return Files.getLastModifiedTime(path).toInstant().isBefore(before); }
                catch (IOException ignored) { return false; }
            }).forEach(ArtifactDeploys::deleteUpload);
        } catch (IOException ignored) { /* Next boot can reclaim scratch. */ }
    }

    /**
     * The programs of an application that nothing can run any more, by the one rule of which releases are kept: those
     * that still have their row ({@link ApplicationReleases#ownedInstances}: the serving one, the one a roll back
     * returns to, a candidate). Beside theirs stay the accepted program ({@link ArtifactSourceModel}: what a deploy, a
     * restart of a deleted application or a move builds from) and that of an upload still being deployed. A backup
     * carries a program of its own, so none of these waits for a restore.
     *
     * AIDEV-NOTE: until 2026-12-30 nothing followed that rule: a superseded release lost its container, its image and
     * its row while its program stayed, 270 files of 49 GB on Merlina after 25 days.
     *
     * @return the folder of each such program, in name order; nothing where a release's own program is not known
     */
    public static List<Path> superseded(int applicationId) throws IOException {
        Path programs = directoryFor(applicationId).toPath().resolve("sha256");
        if (!Files.isDirectory(programs)) return List.of();
        Set<String> kept = new HashSet<>();
        for (Row release : ApplicationReleases.ownedInstances(applicationId)) {
            Map<String, Object> settings = ApplicationReleases.storedSettings(release);
            if (settings.get(ApplicationReleases.ARTIFACT_PATH) == null) continue;
            if (!(settings.get("commit_sha") instanceof String digest) || !DigestAlgorithm.SHA_256.isHex(digest)) {
                Blast.log("ARTIFACT: release", release.get(InstanceModel.ID), "of application", applicationId,
                    "names no program: none is removed");
                return List.of();
            }
            kept.add(digest);
        }
        Row source = Models.get(ArtifactSourceModel.class).findById(applicationId);
        if (source != null) kept.add(source.get(ArtifactSourceModel.ARTIFACT_SHA256));
        for (Row operation : Models.get(ArtifactOperationModel.class).find()
                .where(ArtifactOperationModel.APPLICATION_ID.eq(applicationId))
                .where(ArtifactOperationModel.STATUS.in(
                    ArtifactOperationModel.LIFECYCLE.stored(OperationStatus::inFlight))).all()) {
            kept.add(operation.get(ArtifactOperationModel.ARTIFACT_SHA256));
        }
        try (var held = Files.list(programs)) {
            // Only what this class made there: a folder named by a program's checksum.
            return held.filter(folder -> DigestAlgorithm.SHA_256.isHex(folder.getFileName().toString())
                && !kept.contains(folder.getFileName().toString())).sorted().toList();
        }
    }

    /**
     * Removes the {@link #superseded} programs of an application, a deleted one's too, its claim held so no deploy,
     * roll back or backup reads one meanwhile; one the disk keeps is logged, and is removed with the next.
     *
     * @return how many were removed
     */
    static int removeSuperseded(int applicationId) {
        return InstanceOperationLock.production().exclusiveStored(applicationId,
                InstanceOperationLock.Contention.QUEUE, () -> {
            int removed = 0;
            try {
                for (Path program : superseded(applicationId)) {
                    FileTrees.delete(program);
                    removed++;
                }
            } catch (IOException kept) {
                Blast.log("ARTIFACT: superseded programs of application", applicationId, "stay -", kept.getMessage());
            }
            if (removed > 0) {
                Blast.log("ARTIFACT: removed", removed, "programs of application", applicationId,
                    "that no kept release runs");
            }
            return removed;
        });
    }

    /**
     * {@link #removeSuperseded} for every application of this server, deleted ones too: what an earlier version left.
     * Runs once the interrupted releases are settled, so what serves is known. A deleted one keeps the accepted
     * program, which its restore builds from, until it is deleted for good ({@link #discard}).
     */
    public static void removeSupersededOfAll() {
        for (Row application : Models.get(InstanceModel.class).find().withTrashed()
                .where(InstanceModel.KIND.eq("hohenheim:application")).all()) {
            int applicationId = application.get(InstanceModel.ID);
            if (!Files.isDirectory(directoryFor(applicationId).toPath().resolve("sha256"))) continue;
            settling(applicationId, () -> BootSettle.underBorrowedHostLease(HostLeases.production(),
                HostModel.canonicalHostId(application.get(InstanceModel.HOST_ID)), () ->
                    removeSuperseded(applicationId)));
        }
    }

    static String digestOf(Path artifact) {
        try {
            return SecureTokens.sha256Hex(artifact);
        } catch (Exception failed) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("artifact_unreadable"));
        }
    }

    /**
     * Bound the central directory BEFORE ZipFile allocates it.
     *
     * AIDEV-NOTE: a jar past 65,534 members (or 4 GiB) carries its true counts in a ZIP64 end record, which is read
     * here; a record with an extensible data sector, or one on another disk, is refused.
     */
    private static void checkDirectory(Path artifact) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(artifact.toFile(), "r")) {
            int length = (int) Math.min(file.length(), 65557);
            byte[] end = new byte[length];
            long base = file.length() - length;
            file.seek(base);
            file.readFully(end);
            for (int i = length - 22; i >= 0; i--) {
                if (little(end, i, 4) != END_SIGNATURE || i + 22 + little(end, i + 20, 2) != length) continue;
                long entries = little(end, i + 10, 2);
                long bytes = little(end, i + 12, 4);
                long offset = little(end, i + 16, 4);
                long directoryEnd = base + i;
                if (little(end, i + 4, 4) != 0 || little(end, i + 8, 2) != entries) throw new IOException(
                        "Unsupported archive bounds");
                if (entries == 0xFFFFL || bytes == 0xFFFFFFFFL || offset == 0xFFFFFFFFL) {
                    byte[] wide = wideEnd(file, directoryEnd);
                    long wideEntries = little(wide, 32, 8);
                    long wideBytes = little(wide, 40, 8);
                    long wideOffset = little(wide, 48, 8);
                    if (little(wide, 24, 8) != wideEntries || (entries != 0xFFFFL && entries != wideEntries)
                            || (bytes != 0xFFFFFFFFL && bytes != wideBytes)
                            || (offset != 0xFFFFFFFFL && offset != wideOffset)) throw new IOException(
                            "Unsupported archive bounds");
                    entries = wideEntries;
                    bytes = wideBytes;
                    offset = wideOffset;
                    directoryEnd -= WIDE_LOCATOR_BYTES + WIDE_END_BYTES;
                }
                if (entries <= 0 || entries > MAX_ENTRIES || bytes < 0 || bytes > MAX_DIRECTORY_BYTES || offset < 0
                        || offset + bytes != directoryEnd) throw new IOException("Unsupported archive bounds");
                return;
            }
            throw new IOException("Missing archive directory");
        }
    }

    /**
     * Reads the ZIP64 end record that must sit right before its locator and the end record.
     *
     * @param directoryEnd where the end record starts
     * @throws IOException when no single-disk record without extensible data ends there
     */
    private static byte[] wideEnd(RandomAccessFile file, long directoryEnd) throws IOException {
        long start = directoryEnd - WIDE_LOCATOR_BYTES - WIDE_END_BYTES;
        if (start < 0) throw new IOException("Unsupported archive bounds");
        byte[] wide = new byte[WIDE_END_BYTES + WIDE_LOCATOR_BYTES];
        file.seek(start);
        file.readFully(wide);
        int locator = WIDE_END_BYTES;
        if (little(wide, 0, 4) != WIDE_END_SIGNATURE || little(wide, 4, 8) != WIDE_END_BYTES - 12
                || little(wide, 16, 8) != 0 || little(wide, locator, 4) != WIDE_LOCATOR_SIGNATURE
                || little(wide, locator + 4, 4) != 0 || little(wide, locator + 8, 8) != start
                || little(wide, locator + 16, 4) != 1) throw new IOException("Unsupported archive bounds");
        return wide;
    }

    private static long little(byte[] bytes, int offset, int count) {
        long value = 0;
        for (int i = 0; i < count; i++) value |= (bytes[offset + i] & 255L) << (i * 8);
        return value;
    }

    /** Read every member with bounded inflation; parsing never executes application code. */
    static void validateJar(Path artifact) throws IOException {
        checkDirectory(artifact);
        try (ZipFile jar = new ZipFile(artifact.toFile())) {
            var entries = jar.entries();
            long total = 0;
            int count = 0;
            byte[] buffer = new byte[65536];
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (++count > MAX_ENTRIES || entry.getSize() > MAX_INFLATED_BYTES - total) throw new IOException(
                        "Archive too large");
                var crc = new CRC32();
                long size = 0;
                try (InputStream in = jar.getInputStream(entry)) {
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        total += read;
                        size += read;
                        crc.update(buffer, 0, read);
                        if (total > MAX_INFLATED_BYTES) throw new IOException("Archive too large");
                    }
                }
                if (size != entry.getSize() || crc.getValue() != entry.getCrc()) throw new IOException(
                        "Corrupt archive member");
            }
        }
    }

    static @Nullable String readStamp(Path artifact) {
        try {
            checkDirectory(artifact);
            try (ZipFile jar = new ZipFile(artifact.toFile())) {
                ZipEntry entry = jar.getEntry(BUILD_STAMP);
                if (entry == null || entry.getSize() > MAX_STAMP_BYTES) return null;
                try (InputStream in = jar.getInputStream(entry)) {
                    byte[] bytes = in.readNBytes(MAX_STAMP_BYTES + 1);
                    return bytes.length > MAX_STAMP_BYTES ? null : new String(bytes, StandardCharsets.UTF_8);
                }
            }
        } catch (IOException unreadable) { return null; }
    }

    public static void deleteUpload(@Nullable Path upload) {
        if (upload == null) return;
        try { Files.deleteIfExists(upload); } catch (IOException ignored) { /* Boot recovery reclaims scratch. */ }
    }
}
