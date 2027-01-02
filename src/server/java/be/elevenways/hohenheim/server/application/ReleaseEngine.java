package be.elevenways.hohenheim.server.application;

import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.model.OperationStatus;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.ReleaseOperationModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.BootSettle;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.build.BuildArtifacts;
import be.elevenways.hohenheim.server.database.DatabaseEnvInjection;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.InstanceDatabaseNetworks;
import be.elevenways.hohenheim.server.docker.ReleaseKind;
import be.elevenways.hohenheim.server.host.HostLeases;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.ConsoleRedaction;
import be.elevenways.hohenheim.server.instance.FolderSplits;
import be.elevenways.hohenheim.server.instance.InstanceCapacity;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.instance.InstanceConsoles;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.PublishedPortProbe;
import be.elevenways.hohenheim.server.instance.ReleaseCopies;
import be.elevenways.hohenheim.server.instance.RestoreWaits;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.instance.WorkloadStop;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.preview.PreviewDeployments;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.text.Elision;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import java.time.Duration;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.migration.ColumnDefinition;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.QueryBuilder;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * The health-gated zero-downtime release engine of the application tier: create candidate,
 * probe, switch, drain, retain, reclaim -- every attempt a durable
 * {@link ReleaseOperationModel} row, every step visible in its log. A failed candidate
 * NEVER replaces the serving release: it is destroyed and the operation records failed
 * while the prior release keeps serving. Rollback is the SAME gated operation over the
 * RETAINED release's digest-pinned instance settings -- no rebuild, no source, no tag.
 *
 * AIDEV-NOTE: where the atomicity of the traffic switch comes from -- the ROLE flip plus
 * the application's upstream GENERATION ({@link ApplicationUpstreams}). The route table no
 * longer changes on a release at all: a site's route names the APPLICATION, and its
 * instance upstream handler resolves the serving release's address lazily, re-resolving
 * whenever the generation moves. The engine flips the roles only after the candidate passed
 * its probe and bumps the generation right after, so a request is forwarded either to the
 * old release (still running through the drain window) or to the candidate (already
 * healthy); no request can be sent to a release that is not serving-ready.
 *
 * AIDEV-NOTE: every operation of one application -- converge, rollback, the drain that
 * follows either, an artifact deploy, a backup -- holds the application's
 * {@link InstanceOperationLock}. A drain that is still pending when the NEXT operation
 * starts is completed FIRST, under that lock ({@link #completePendingDrains}); otherwise a
 * release and a rollback inside one drain window each reclaimed the other's retained
 * release and the application was left with no rollback target at all.
 *
 * AIDEV-NOTE: retention/reclaim policy -- exactly ONE superseded release is retained per
 * application (role {@code retired}: the instance row with the digest-pinned spec plus its
 * stopped container, whose existence also pins the image against the per-build prune).
 * Reclaim happens at the END of the next successful operation's drain phase: every
 * retired release except the newest is verified-destroyed and the application's build artifacts
 * are pruned down to the serving digest. Application delete destroys all of it (destroyFor).
 */
public final class ReleaseEngine {

    /** Why an application with no retained release cannot roll back. */
    public static final Microcopy NO_ROLLBACK_TARGET = HohenheimMicrocopy.VIOLATIONS.of("release_no_rollback_target");

    /** Keys of {@code adjustPaths}-injected checkout paths: per-slot, never source identity. */
    private static final List<String> VOLATILE_SETTINGS =
        List.of("build_context", "working_directory", "script", "root_path");

    /**
     * The pool the drain windows elapse on: a DRAIN stop cancels a window still pending (boot recovery finishes its
     * DRAINING operation) and lets a drain already running finish before the datasources close.
     */
    private static final JobRunnerGroup.Member DRAINS =
        RuntimeJobs.GROUP.member("hh-release-drain", JobRunnerGroup.StopMode.DRAIN);

    /** What a drain may take past its window and its release's own grace: its turn for the claim and the stop's work. */
    private static final Duration DRAIN_ROOM = Duration.ofSeconds(30);

    /** How often a caller waiting for a drain reads whether it ended. */
    private static final Duration DRAIN_POLL = Duration.ofMillis(250);

    private ReleaseEngine() {
    }

    // -- source identity ------------------------------------------------------

    /**
     * Identity of the SOURCE a release would be produced from: the resolved application
     * settings with slot-dependent absolute paths dropped (commit_sha carries the
     * source identity for git checkouts). Matching fingerprints mean a release would
     * change nothing -- which is what lets an unchanged routing reload skip the
     * sandbox build entirely.
     */
    public static @NonNull String sourceFingerprint(int applicationId,
                                                    @NonNull Map<String, Object> settings) {
        return sourceIdentity(applicationId, settings).fingerprint();
    }

    /** The source identity of {@code settings}: what a release made of them now records, and what judges one made. */
    public static @NonNull SourceIdentity sourceIdentity(int applicationId, @NonNull Map<String, Object> settings) {
        return identityOf(applicationId, settings, fileSecretDigests(applicationId), attachedDatabases(applicationId));
    }

    private static @NonNull SourceIdentity identityOf(int applicationId, @NonNull Map<String, Object> settings,
                                                      @NonNull Map<String, String> files,
                                                      @NonNull List<AttachedDatabase> databases) {
        return new SourceIdentity(applicationId, settings, files, databases,
            fingerprint(applicationId, settings, files, databases, false));
    }

    /**
     * One database attached to an application, as its source identity names it.
     *
     * @param named      its attachment, its database, its variables' prefix and its database's status
     * @param databaseId the database attached, null for none
     * @param writtenAt  when its database's record was last written, null when that record is gone
     */
    public record AttachedDatabase(@NonNull String named, @Nullable Integer databaseId, @Nullable String writtenAt) {
    }

    /**
     * The application's source as {@link #sourceIdentity} resolved it, and the fingerprint a release made of it records.
     *
     * @param files     the application's file secrets by name, each a digest of its value
     * @param databases the databases attached to it, oldest attachment first
     */
    public record SourceIdentity(int applicationId, @NonNull Map<String, Object> settings,
                                 @NonNull Map<String, String> files, @NonNull List<AttachedDatabase> databases,
                                 @NonNull String fingerprint) {

        /**
         * @return whether {@code release} was made from this source, judged as it was made ({@link #filesAsMade}): the
         *         deploy's question, which a newer version of the runtime image answers with no
         */
        public boolean madeFrom(@NonNull Row release) {
            return this.recordedAsNow(recordedBy(release), release) != null;
        }

        /**
         * {@link #madeFrom}, a release that recorded this source in its {@link #formerFingerprint} recording it as a
         * release made now does from here on, so a later change of an operator's allowance still matches it; the
         * caller holds the application's operation lock.
         */
        public boolean madeFromRecording(@NonNull Row release) {
            String recorded = recordedBy(release);
            String now = this.recordedAsNow(recorded, release);
            if (now != null && !now.equals(recorded)) {
                this.recordOn(release, now);
            }
            return now != null;
        }

        /**
         * This source as {@code release} was made from it: itself, or with the values Hohenheim moved by itself since
         * (its runtime image's version, the last write of a database's record) as they were then ({@link SourceMarks}).
         * The question of whoever pairs what serves with its configuration (a backup, a move, a page): it is no answer
         * to whether a deploy would change something ({@link #madeFrom}).
         *
         * @return null when the release was made from another source: a setting, a variable, a secret file, an attached
         *         database or its password, or a default of its runtime image differs
         */
        public @Nullable SourceIdentity asMade(@NonNull Row release) {
            return this.asMade(recordedBy(release), release);
        }

        /**
         * Records on {@code release}, established to be made from this source (ReleaseComparison), what it is recognised
         * by from here on, so what Hohenheim moves after this still matches it; the caller holds the application's
         * operation lock.
         */
        public void recordAsMade(@NonNull Row release) {
            String recorded = recordedBy(release);
            String now = Objects.requireNonNullElse(this.recordedAsNow(recorded, release), this.fingerprint);
            if (!now.equals(recorded) || !this.marks().equals(SourceMarks.recordedBy(release))) {
                this.recordOn(release, now);
            }
        }

        /** @return this source with these resolved settings in the place of its own */
        @NonNull SourceIdentity with(@NonNull Map<String, Object> resolved) {
            return resolved.equals(this.settings) ? this
                : identityOf(this.applicationId, resolved, this.files, this.databases);
        }

        /**
         * @param recorded the source fingerprint a release recorded; empty matches nothing
         * @param release  the release that recorded it, which judges its files and knows its marks; null judges both as
         *                 they are now
         */
        @Nullable SourceIdentity asMade(@NonNull String recorded, @Nullable Row release) {
            if (this.recordedAsNow(recorded, release) != null) {
                return this;
            }
            if (release == null || recorded.isEmpty()) {
                return null;
            }
            Map<String, String> marks = SourceMarks.knownOf(release, this.settings);
            Map<String, Object> made = SourceMarks.imageAsMarked(this.settings, marks);
            List<AttachedDatabase> attached = this.databases.stream()
                .map(database -> SourceMarks.asMarked(database, marks)).toList();
            if (made.equals(this.settings) && attached.equals(this.databases)) {
                return null;
            }
            SourceIdentity marked = identityOf(this.applicationId, made, this.files, attached);
            return marked.recordedAsNow(recorded, release) != null ? marked : null;
        }

        /** @return whether this source runs the version of the runtime image {@code other} runs */
        public boolean sameImageAs(@NonNull SourceIdentity other) {
            return SourceMarks.sameImage(this.settings, other.settings);
        }

        /** @return the reference of its runtime image ("hohenheim/java-25:1"), empty when it runs inside none */
        public @NonNull String runtimeImageReference() {
            return trimmed(this.settings.get(SourceMarks.IMAGE_REFERENCE));
        }

        /** @return the digest of its runtime image's recipe, null when it runs inside none or it is not known */
        public @Nullable String runtimeImageRecipe() {
            return SourceMarks.recipeIn(this.settings);
        }

        /** Puts on the settings of a release made of this source what it is recognised by. */
        void recordIn(@NonNull Map<String, Object> release) {
            putSource(release, this.fingerprint, this.marks());
        }

        private void recordOn(@NonNull Row release, @NonNull String now) {
            ApplicationReleases.inScopeUnchecked(this.applicationId,
                () -> ReleaseEngine.recordOn(release.get(InstanceModel.ID), now, this.marks()));
        }

        private @NonNull Map<String, String> marks() {
            return SourceMarks.of(this.settings, this.databases);
        }

        /**
         * @return the fingerprint a build before operator allowances were left out of it recorded for this source:
         *         the same as {@link #fingerprint} while no allowance is set
         */
        public @NonNull String formerFingerprint() {
            return ReleaseEngine.fingerprint(this.applicationId, this.settings, this.files, this.databases, true);
        }

        /**
         * @param recorded the source fingerprint a release recorded; empty matches nothing
         * @param release  the release that recorded it, which judges its files; null judges them as they are now
         * @return the fingerprint a release made now records for the source {@code recorded} names, when that is this
         *         source in either form ({@link #formerFingerprint}); null when it names another source
         */
        private @Nullable String recordedAsNow(@NonNull String recorded, @Nullable Row release) {
            if (recorded.isEmpty()) {
                return null;
            }
            String now = this.recordedAsNow(recorded, this.files, this.fingerprint);
            if (now != null || this.files.isEmpty() || !filesAsMade(this.applicationId, release)) {
                return now;
            }
            return this.recordedAsNow(recorded, Map.of(),
                ReleaseEngine.fingerprint(this.applicationId, this.settings, Map.of(), this.databases, false));
        }

        /** @return {@code current} when {@code recorded} is it, or the former form of the same source and files */
        private @Nullable String recordedAsNow(@NonNull String recorded, @NonNull Map<String, String> files,
                                               @NonNull String current) {
            if (recorded.equals(current)) {
                return current;
            }
            boolean allowanceSet = this.settings.entrySet().stream()
                .anyMatch(setting -> setting.getValue() != null && ApplicationKind.isOperatorAllowance(setting.getKey()));
            return allowanceSet && recorded.equals(ReleaseEngine.fingerprint(this.applicationId, this.settings, files,
                this.databases, true)) ? current : null;
        }

        private static @NonNull String recordedBy(@NonNull Row release) {
            return trimmed(InstanceModel.settingsOf(release).get("source_fingerprint"));
        }
    }

    /**
     * AIDEV-NOTE: an operator's allowance (ApplicationKind.OPERATOR_ALLOWANCE) is the operator's word on the app, read
     * off the application itself, never something a release is made from, so a release made now leaves it out:
     * changing one makes no release and refuses no backup (InstanceBackups.requireCoherentApplication). A key with no
     * value was always left out, so an app with no allowance set keeps the fingerprint its releases recorded. A
     * release a build before that recorded with one set holds the former form ({@code withAllowances}): it still
     * matches by it while that allowance stands, and the first backup or reused converge that matches it so records
     * the new form on it (SourceIdentity.recordAsMade, madeFromRecording). The build the live servers ran on 2026-12-08
     * (7ac7f702f) declares none of the allowances, so no live release holds the former form with one set.
     *
     * @param withAllowances whether an allowance set is part of it, as builds before allowances were left out made it
     */
    private static @NonNull String fingerprint(int applicationId, @NonNull Map<String, Object> settings,
                                               @NonNull Map<String, String> files,
                                               @NonNull List<AttachedDatabase> databases, boolean withAllowances) {
        TreeMap<String, Object> canonical = new TreeMap<>();
        settings.forEach((key, value) -> {
            if (value != null && !VOLATILE_SETTINGS.contains(key)
                    && (withAllowances || !ApplicationKind.isOperatorAllowance(key))) {
                canonical.put(key, value);
            }
        });
        StringBuilder text = new StringBuilder("application:").append(applicationId);
        appendCanonical(text, canonical);
        appendDatabases(text, databases);
        appendFileSecrets(text, files);
        return SecureTokens.sha256Hex(text.toString());
    }

    /**
     * Records on a release what it is judged by from now on, its spec as it was.
     *
     * @param fingerprint its source fingerprint, null to leave the one it recorded
     */
    static void recordOn(int releaseId, @Nullable String fingerprint, @NonNull Map<String, String> marks) {
        Row adopting = reload(releaseId);
        Map<String, Object> persisted = new LinkedHashMap<>(InstanceModel.settingsOf(adopting));
        putSource(persisted, fingerprint, marks);
        adopting.set(InstanceModel.SETTINGS, persisted);
        InstanceModel.saveConfiguration(adopting);
    }

    /** A release's fingerprint and marks, put together: the marks say what that very fingerprint was made with. */
    private static void putSource(@NonNull Map<String, Object> release, @Nullable String fingerprint,
                                  @NonNull Map<String, String> marks) {
        if (fingerprint != null) {
            release.put("source_fingerprint", fingerprint);
        }
        if (marks.isEmpty()) {
            release.remove(SourceMarks.KEY);
        } else {
            release.put(SourceMarks.KEY, marks);
        }
    }

    /**
     * Whether a release's files are judged as it was made: it recorded no file digests and none of its application's
     * variables was written since it was made, so the application's file secrets are left out of comparing it.
     *
     * AIDEV-NOTE: the guard that deploying file digests changed no app by itself. A release made before 0.10.0 staged
     * none of its application's files and recorded neither them nor their digests (its fingerprint left them out), so
     * its app holding a file secret would otherwise read as changed and be released again unasked. Every write of a
     * variable makes a new row or stamps updated_at (InstanceVariables.write, deliver's updateAll), so a file written,
     * rotated or moved onto or off file delivery since is seen; a removal leaves no row, but a file removed from such a
     * release was never in it. A release made from now on records its digests whenever its application holds files.
     */
    static boolean filesAsMade(int applicationId, @Nullable Row release) {
        if (release == null
                || InstanceModel.settingsOf(release).containsKey(ApplicationReleases.FILE_SECRET_DIGESTS)) {
            return false;
        }
        Instant made = release.get(InstanceModel.CREATED_AT);
        return made != null && Models.get(InstanceVariableModel.class).find()
            .where(InstanceVariableModel.INSTANCE_ID.eq(applicationId))
            .where(InstanceVariableModel.UPDATED_AT.gte(made))
            .first() == null;
    }

    /**
     * Fold the application's database attachments into the source identity: an attach, a
     * detach, a prefix change, a credential re-provision or a status flip must all read
     * as "the release would change" -- the injected environment and the link-network
     * joins only converge through a release, and the fast reuse lane would otherwise
     * skip them forever on an unchanged image.
     *
     * AIDEV-NOTE: the record's last write is among it for a deploy, which joins the app to a database made again; it
     * also moves for what no app is made of (a backup storage, an overdue mark), so whoever asks whether the app
     * changed asks SourceIdentity.asMade.
     */
    static @NonNull List<AttachedDatabase> attachedDatabases(int applicationId) {
        List<AttachedDatabase> attached = new ArrayList<>();
        DatabaseModel databases = Models.get(DatabaseModel.class);
        for (Row link : Models.get(InstanceDatabaseModel.class).findByInstanceId(applicationId)) {
            Integer databaseId = link.get(InstanceDatabaseModel.DATABASE_ID);
            StringBuilder named = new StringBuilder().append(link.get(InstanceDatabaseModel.ID)).append(':')
                .append(databaseId).append(':')
                .append(DatabaseEnvInjection.normalizedPrefix(link.get(InstanceDatabaseModel.ENV_PREFIX))).append(':');
            Row database = databases.find().where(DatabaseModel.ID.eq(databaseId)).first();
            if (database != null) {
                named.append((Object) database.get(DatabaseModel.STATUS)).append(':');
            }
            attached.add(new AttachedDatabase(named.toString(), databaseId, database == null ? null
                : String.valueOf(database.get(DatabaseModel.UPDATED_AT))));
        }
        return attached;
    }

    private static void appendDatabases(@NonNull StringBuilder text, @NonNull List<AttachedDatabase> databases) {
        if (databases.isEmpty()) {
            return;
        }
        text.append("|dblinks:");
        for (AttachedDatabase database : databases) {
            text.append(database.named());
            if (database.writtenAt() != null) {
                text.append(database.writtenAt());
            }
            text.append(';');
        }
    }

    /**
     * Fold the application's file-delivered secrets into the source identity by name and a digest of each value, never
     * the value: a file is staged into a release when it is made (InstanceService.stageSecretFiles), so a new or
     * changed file must read as "the release would change", as an environment value does.
     *
     * AIDEV-NOTE: an application holding no file secret adds nothing, so its fingerprint stays what it was before
     * files were folded in; one that holds some is judged against an older release as it was made (filesAsMade).
     */
    private static void appendFileSecrets(StringBuilder text, @NonNull Map<String, String> digests) {
        if (digests.isEmpty()) {
            return;
        }
        text.append("|files:");
        digests.forEach((name, digest) -> text.append(name).append('=').append(digest).append(';'));
    }

    /**
     * The application's file-delivered secrets by name, each as the keyed digest secret spec values get
     * ({@link SpecSnapshots#fingerprint}); a release's spec carries them too, so a changed file is a changed spec and
     * never a fingerprint adopted without a deploy.
     *
     * AIDEV-NOTE: keyed, never a plain hash, since a release's spec and its fingerprint are stored and a plain hash of a
     * short secret is guessable offline. The digest is the field-encryption keyring's ACTIVE key's, so a keyring
     * rotation reads as every file secret changed and an app holding one gets a new release at its next converge.
     *
     * @return sorted by name, empty when it holds none
     */
    static @NonNull Map<String, String> fileSecretDigests(int applicationId) {
        Map<String, String> digests = new TreeMap<>();
        new InstanceVariables().filesFor(applicationId)
            .forEach((name, value) -> digests.put(name, SpecSnapshots.fingerprint(value)));
        return digests;
    }

    private static void appendCanonical(StringBuilder text, Object value) {
        if (value instanceof Map<?, ?> map) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            map.forEach((k, v) -> sorted.put(String.valueOf(k), v));
            text.append('{');
            sorted.forEach((k, v) -> {
                text.append(k).append('=');
                appendCanonical(text, v);
                text.append(';');
            });
            text.append('}');
        } else if (value instanceof List<?> list) {
            text.append('[');
            for (Object entry : list) {
                appendCanonical(text, entry);
                text.append(';');
            }
            text.append(']');
        } else if (value instanceof Number number) {
            // JSON round-trips change boxed numeric types; fold like settingsEqual does.
            text.append(number.doubleValue());
        } else {
            text.append(value);
        }
    }

    /**
     * Whether the application is PINNED to its rolled-back release: the newest succeeded
     * operation is a rollback and the source has not changed since -- the operator
     * rejected exactly this source, so converging back onto it would silently undo the
     * rollback on the next routing reload. Any source change dissolves the pin.
     */
    public static boolean pinnedByRollback(int applicationId, @NonNull SourceIdentity source) {
        // Post-switch phases count: a rollback that has taken traffic but is still
        // draining MUST already pin, or the routing reload the rollback itself
        // triggers would converge straight back onto the rejected spec and undo it.
        Row latest = Models.get(ReleaseOperationModel.class).find()
            .where(ReleaseOperationModel.FOR_MODEL.eq(InstanceModel.MODEL_ID.toString()))
            .where(ReleaseOperationModel.FOR_ID.eq(applicationId))
            .where(ReleaseOperationModel.STATUS.in(ReleaseOperationModel.TRAFFIC_TAKEN_STATUSES))
            .orderBy(ReleaseOperationModel.ID, SortOrder.DESC)
            .first();
        if (latest == null || !ReleaseOperationModel.KIND_ROLLBACK.equals(latest.get(ReleaseOperationModel.KIND))) {
            return false;
        }
        // The rejected release is the one the rollback retired: its files are judged as it was made.
        Integer rejectedId = latest.get(ReleaseOperationModel.RETIRED_INSTANCE_ID);
        Row rejected = rejectedId == null ? null : StoredRows.byId(Models.get(InstanceModel.class), rejectedId);
        return rejectedBy(latest, rejected, source);
    }

    /**
     * Whether {@code source} is the one a rollback rejected.
     *
     * AIDEV-NOTE: one that differs by nothing but what Hohenheim moved since (a built-in runtime image's newer version)
     * is the rejected source still: an update of Hohenheim never puts back what a person rolled back.
     */
    private static boolean rejectedBy(@NonNull Row rollback, @Nullable Row rejected, @NonNull SourceIdentity source) {
        return source.asMade(trimmed(rollback.get(ReleaseOperationModel.OWNER_FINGERPRINT)), rejected) != null;
    }

    /**
     * An application that serves an older release because it was rolled back, the newer one not deployed again since.
     *
     * AIDEV-NOTE: told by the operations, never by the releases' ids or roles: a rollback makes a NEW release of the
     * kept one's settings, so the older version serves under the newest id. Each rollback since the last forward
     * release changes the two over, so only an odd number of them serves the older one; history pruned past that
     * release does not tell, and claims nothing.
     *
     * @param operation the rollback that made what serves
     * @param rejected  the newer release it retired, trashed or not; null once its record is gone
     */
    public record RolledBack(@NonNull Row operation, @Nullable Row rejected) {

        /** @return the application's roll back, null when its newest release serves */
        public static @Nullable RolledBack of(int applicationId) {
            return among(List.of(applicationId)).get(applicationId);
        }

        /** @return those of these applications that are rolled back: one read for a page none of which is, else three */
        static @NonNull Map<Integer, RolledBack> among(@NonNull Collection<Integer> applicationIds) {
            Map<Integer, RolledBack> rolledBack = new HashMap<>();
            if (applicationIds.isEmpty()) {
                return rolledBack;
            }
            ReleaseOperationModel operations = Models.get(ReleaseOperationModel.class);
            String owner = InstanceModel.MODEL_ID.toString();
            Map<Integer, Row> newest = new HashMap<>(operations.lastTrafficTakenAmong(owner, applicationIds));
            newest.values().removeIf(operation -> !isRollback(operation));
            if (newest.isEmpty()) {
                return rolledBack;
            }
            Map<Integer, Integer> turns = new HashMap<>();
            Set<Integer> told = new HashSet<>();
            for (Row operation : operations.trafficTakenAmong(owner, newest.keySet())) {
                Integer applicationId = operation.get(ReleaseOperationModel.FOR_ID);
                if (told.contains(applicationId)) {
                    continue;
                }
                if (isRollback(operation)) {
                    turns.merge(applicationId, 1, Integer::sum);
                } else {
                    told.add(applicationId);
                }
            }
            newest.keySet().removeIf(id -> !told.contains(id) || turns.getOrDefault(id, 0) % 2 == 0);
            Map<Integer, Row> rejected = new HashMap<>();
            List<Integer> rejectedIds = newest.values().stream()
                .map(operation -> operation.get(ReleaseOperationModel.RETIRED_INSTANCE_ID))
                .filter(Objects::nonNull).toList();
            if (!rejectedIds.isEmpty()) {
                for (Row release : Models.get(InstanceModel.class).find().withTrashed()
                        .where(InstanceModel.ID.in(rejectedIds)).all()) {
                    rejected.put(release.get(InstanceModel.ID), release);
                }
            }
            newest.forEach((id, operation) -> rolledBack.put(id, new RolledBack(operation,
                rejected.get(operation.get(ReleaseOperationModel.RETIRED_INSTANCE_ID)))));
            return rolledBack;
        }

        private static boolean isRollback(@NonNull Row operation) {
            return ReleaseOperationModel.KIND_ROLLBACK.equals(operation.get(ReleaseOperationModel.KIND));
        }

        /** @return whether the application's source, {@code now}, is still the one the roll back rejected */
        boolean rejects(@NonNull SourceIdentity now) {
            return rejectedBy(this.operation, this.rejected, now);
        }
    }

    // -- the operations -------------------------------------------------------

    /**
     * First release: only a healthy candidate is promoted to serving, even when there is
     * no previous workload to protect.
     *
     * @param restoreVolumes the volumes a restore fills before the first start; null for a deploy
     * @param preDeploy      whether the app's command before each deploy runs: a first deploy runs it, a restore never
     */
    static ApplicationReleases.@NonNull Release initialRelease(int applicationId,
            @Nullable String applicationName, int serverId, ApplicationReleases.@NonNull DesiredSpec spec,
            @NonNull String ownerFingerprint, InstanceService.@Nullable RestoreVolumes restoreVolumes,
            boolean preDeploy) {
        Map<String, Object> desired = spec.settings();
        Row op = newOperation(ReleaseOperationModel.KIND_RELEASE, applicationId,
            ownerFingerprint, ownerFingerprint);
        return segment(op, () -> {
            // Before the candidate is made and its command runs: nothing serves yet, but the command may already
            // change the database the release will serve.
            if (preDeploy) {
                RuntimeException refused = refusedBeforeAnything(op, applicationId, serverId, null, desired,
                    "refused before the release was made: ");
                if (refused != null) {
                    throw refused;
                }
            }
            step(op, "initial release: creating a health-gated candidate");
            Integer instanceId = null;
            try {
                FolderSplits.carry(applicationId, null, desired, line -> step(op, line));
                stampSpec(op, desired, spec.buildOperationId());
                Row instance = newInstanceRow(applicationId, applicationName, serverId, desired,
                    InstanceModel.ROLE_CANDIDATE);
                instanceId = instance.get(InstanceModel.ID);
                op.set(ReleaseOperationModel.CANDIDATE_INSTANCE_ID, instanceId);
                transition(op,
                    ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.DEPLOYING),
                    "instance " + instanceId + " created");
                if (preDeploy) {
                    PreDeployCommand.run(line -> step(op, line), instanceId, desired);
                }
                InstanceService instances = new InstanceService();
                InstanceStatus status = restoreVolumes == null ? instances.deploy(instanceId)
                    : instances.deployRestored(instanceId, restoreVolumes);
                requireHealthy(instanceId, status, desired, serverId);
                transition(op, ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.SWITCHING),
                    "promoting healthy initial release");
                new InstanceService().assignRuntimeRole(instanceId, InstanceModel.ROLE_SERVING);
                FolderSplits.serves(applicationId, desired);
                ApplicationUpstreams.invalidate(applicationId);
                networksStep(op, applicationId);
                op.set(ReleaseOperationModel.IMAGE_ID, trimmed(desired.get(InstanceKindFields.IMAGE)));
                finish(op,
                    ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED), null, "deployed");
                // Started once: a restored app that waited for its database is an ordinary app from here on.
                RestoreWaits.end(applicationId);
                // After the outcome is staged: the line can never make a deploy that served look failed.
                followersStep(op, applicationId);
                return new ApplicationReleases.Release(instanceId, status);
            } catch (RuntimeException e) {
                if (instanceId != null) {
                    destroyCandidateQuietly(instanceId);
                }
                finish(op, ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.FAILED),
                    HohenheimViolations.reasonOf(e), "deploy failed");
                throw e;
            }
        });
    }

    /**
     * A forward release of changed source. Healthy candidates replace the prior release;
     * failures retain its immutable spec. Exclusive volumes use stop-before-start, not
     * concurrent writers, and still retain the prior release for rollback.
     */
    static ApplicationReleases.@NonNull Release release(@NonNull DockerClient docker, @Nullable String applicationName,
                                                      int serverId, @NonNull Row serving,
                                                      @NonNull SourceIdentity source) {
        int applicationId = source.applicationId();
        Map<String, Object> sourceSettings = source.settings();
        String ownerFingerprint = source.fingerprint();
        int servingId = serving.get(InstanceModel.ID);
        InstanceStatus oldLive = new InstanceService().liveStatus(servingId);
        // AIDEV-NOTE: workloadDead() is part of this test, not decoration. A container the
        // daemon reports RUNNING whose process was OOM-killed has NOTHING worth protecting:
        // with it counted as "protecting", an unchanged converge took the fingerprint-adopt
        // branch below, returned the same dead release and recorded the operation SUCCEEDED
        // ("spec unchanged; ... without a deploy"), so the reuse lane's own OOMKilled
        // refusal (ApplicationReleases.reusableStatus) achieved nothing and the application kept
        // pointing at a dead workload forever. A dead prior workload can never make a
        // failed deployment look successful merely because its container still exists.
        boolean protecting = oldLive.running() && oldLive.publishedPort() != null
            && !oldLive.workloadDead();

        Row op = newOperation(ReleaseOperationModel.KIND_RELEASE, applicationId,
            ownerFingerprint, ownerFingerprint);
        return segment(op, () -> {
            // AIDEV-NOTE: what the swap will need of the app's folders is judged BEFORE the build and before an
            // exclusive folder's stop (gatedSwap), so a refusal costs no build and stops nothing: a kept folder on an
            // area that takes no instant snapshot refused a release only after a 12 minute build and the live
            // container's stop (Gobelijn, 2026-12-16, RL5). Every other refusal its candidate would meet that stands
            // before the first step is asked here too (ReleaseAdmission): Gobelijn's RL19 of 2026-12-17 stopped the
            // live release, copied its folders and ran the new migrations before its server refused it.
            RuntimeException refused = refusedBeforeAnything(op, applicationId, serverId, serving, sourceSettings,
                "refused before the build: ");
            if (refused != null) {
                if (protecting) {
                    return new ApplicationReleases.Release(servingId, oldLive, refused);
                }
                throw refused;
            }
            Map<String, Object> desired;
            try {
                step(op, "resolving the desired spec (build/pull + digest pin)");
                ApplicationReleases.DesiredSpec spec = ApplicationReleases.desiredSettings(docker,
                    ApplicationReleases.requireApplication(applicationId), sourceSettings);
                desired = spec.settings();
                source.recordIn(desired);
                stampSpec(op, desired, spec.buildOperationId());
                if (spec.reusedFrom() != null) {
                    step(op, "nothing built: the image of release " + spec.reusedFrom() + ", built from the same"
                        + " commit and build settings, is used again");
                }
            } catch (RuntimeException e) {
                finish(op, ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.FAILED),
                    HohenheimViolations.reasonOf(e), "spec resolution failed");
                if (protecting) {
                    Blast.log("RELEASE: application", applicationId, "release failed before a candidate"
                        + " existed; the prior release keeps serving -", ReleaseStepLog.reasonOf(op, e));
                    return new ApplicationReleases.Release(servingId, oldLive, e);
                }
                throw e;
            }

            // What changed beside the source is named in the log; a running container made otherwise than its app
            // is declared now is no drift to adopt, it is released (ReleaseInputs).
            List<ReleaseInputs.Input> beyond = ReleaseInputs.changedBeyondSource(applicationId, serving, protecting);
            if (!beyond.isEmpty()) {
                step(op, "changed beside its source: " + ReleaseInputs.keysOf(beyond));
            }
            if (protecting && beyond.isEmpty() && specMadeAs(applicationId, desired, serving)
                    && serverId == HostModel.canonicalHostId(
                        serving.get(InstanceModel.HOST_ID))) {
                try {
                    requireHealthy(servingId, oldLive, desired, serverId);
                } catch (RuntimeException unhealthy) {
                    finish(op, ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.FAILED),
                        HohenheimViolations.reasonOf(unhealthy), "existing release failed its health gate");
                    throw unhealthy;
                }
                // The source fingerprint drifted (legacy row, new derivation input) but the
                // SPEC did not: adopt the fingerprint so the fast lane hits from now on.
                recordOn(servingId, ownerFingerprint, source.marks());
                finish(op, ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED), null,
                    "spec unchanged; fingerprint adopted without a deploy");
                return new ApplicationReleases.Release(servingId, oldLive);
            }

            try {
                return gatedSwap(docker, op, applicationId, applicationName, serverId, serving, desired);
            } catch (RuntimeException e) {
                if (!protecting) {
                    throw e;
                }
                InstanceStatus prior = new InstanceService().liveStatus(servingId);
                if (!prior.running() || prior.workloadDead()) {
                    throw e;
                }
                Blast.log("RELEASE: application", applicationId, "candidate refused -",
                    ReleaseStepLog.reasonOf(op, e), "- the prior release keeps serving");
                return new ApplicationReleases.Release(servingId, prior, e);
            }
        });
    }

    /**
     * Roll the application back to its RETAINED release: one durable operation over the
     * retired instance's digest-pinned settings. Nothing is rebuilt, cloned or pulled
     * from a tag -- the artifact is addressed by content, so a deleted checkout or a
     * moved tag cannot change what this deploys.
     *
     * AIDEV-NOTE: the operator verbs mint a candidate for the same application a webhook
     * converge does, so they take the SAME per-application operation lock -- a rollback
     * racing a push would otherwise leave both their candidates role {@code serving}.
     *
     * @throws Violations when no rollback target exists or the candidate fails its
     *         probe (the current release keeps serving either way)
     */
    public static void rollback(int applicationId, @NonNull DeployTrigger trigger) {
        // The admission every deploy lane shares, asked on the CALLER's thread: power on the
        // application for a tenant-originated call (what the HTML lane's power check asks,
        // so the API is no wider door) and every attached database ready -- a rollback
        // boots a candidate like any release.
        InstanceService.requireDeployAdmitted(applicationId);
        // REFUSED while another operation of the application runs: a rollback is a person's
        // answer to what they see serving NOW, and queueing it behind a converge would roll
        // back whatever that converge left instead.
        try {
            InstanceOperationLock.production().exclusive(applicationId,
                InstanceOperationLock.Contention.REFUSE,
                () -> DeployAttribution.run(trigger, () -> rollbackLocked(applicationId)));
        } finally {
            // Whatever serves now, also after a throw that came after the switch, is what the containers taking
            // their image from this app run next (AppImageFollowers); reads only, so a refused rollback costs two.
            AppImageFollowers.converge(applicationId);
        }
        // AIDEV-NOTE: no proxy reload any more, and that is the point of the re-keying. A
        // flip no longer changes the ROUTE TABLE at all -- the site's route names an
        // application, and the instance upstream handler re-resolves the serving release's
        // address off the generation gatedSwap just bumped. Rebuilding every site's handler
        // to move one upstream was the site-keyed shape.
        // AIDEV-NOTE: recorded HERE, in the engine, not on the surfaces. The admin row
        // action (now the rollback_release operation) recorded nothing while the automation API
        // recorded "rollback_triggered" -- the same one-surface-audited asymmetry the
        // instance power path had. The engine writes its state through role saves and
        // ReleaseOperation rows, neither of which is an activity row about the SITE.
        History.event(Models.get(InstanceModel.class), applicationId,
            Change.fact(HohenheimActivityAction.ROLLED_BACK));
    }

    /** {@link #rollback}'s body; callers hold the application's operation lock. */
    private static void rollbackLocked(int applicationId) {
        ApplicationReleases.inScopeUnchecked(applicationId, () -> {
            Row serving = ApplicationReleases.ownedServing(applicationId);
            Row target = newestRetired(applicationId);
            if (target == null) {
                throw Violations.ofForm(NO_ROLLBACK_TARGET);
            }
            if (serving == null) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("release_no_serving_release"));
            }
            // Asked before the swap, which makes the release it leaves the kept one: its data does not go back with it.
            Microcopy gone = rollbackLeaves(List.of(applicationId)).get(applicationId);
            swapStored(applicationId, ReleaseOperationModel.KIND_ROLLBACK, serving, target,
                ApplicationReleases.storedSettings(target), "rolling back to retired instance ");
            if (gone != null) {
                OperationTold.tell(gone);
            }
        });
    }

    /**
     * @param applications the applications asked of, null for every one
     * @return what a roll back of each says of its data ({@link ReleaseCopies#goneWords}), in one read; one whose copy
     *         from before the release it leaves is there, or that keeps nothing to go back to, is left out
     */
    public static @NonNull Map<Integer, Microcopy> rollbackLeaves(@Nullable Collection<Integer> applications) {
        var releases = Models.get(InstanceModel.class).find().only(InstanceModel.GENERATED_FOR_ID)
            .where(InstanceModel.GENERATED_FOR_MODEL.eq(InstanceModel.MODEL_ID.toString()))
            .where(InstanceModel.RUNTIME_ROLE.eq(InstanceModel.ROLE_RETIRED));
        if (applications != null) {
            releases = releases.where(InstanceModel.GENERATED_FOR_ID.in(List.copyOf(applications)));
        }
        Map<Integer, Integer> newest = new HashMap<>();
        releases.orderBy(InstanceModel.ID, SortOrder.DESC).all().forEach(release -> newest.putIfAbsent(
            release.get(InstanceModel.GENERATED_FOR_ID), release.get(InstanceModel.ID)));
        return ReleaseCopies.goneWords(newest);
    }

    /**
     * Makes a new release of the application's serving one, its own source and image, on the folders it declares now:
     * what a folder that became a volume needs, as a running release keeps the folders it was made with. Nothing is
     * built, cloned or pulled.
     *
     * @param without the host path of a declared folder this release leaves out, null for none
     * @throws Violations when nothing serves or the new release fails its probe; the serving one is then handed back
     */
    public static void remount(int applicationId, @NonNull DeployTrigger trigger, @Nullable String without) {
        InstanceService.requireDeployAdmitted(applicationId);
        try {
            InstanceOperationLock.production().exclusive(applicationId, InstanceOperationLock.Contention.REFUSE,
                () -> DeployAttribution.run(trigger, () -> ApplicationReleases.inScopeUnchecked(applicationId, () -> {
                    Row serving = ApplicationReleases.ownedServing(applicationId);
                    if (serving == null) {
                        throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("release_no_serving_release"));
                    }
                    Map<String, Object> desired = ApplicationReleases.storedSettings(serving);
                    Map<String, String> mounts = new LinkedHashMap<>(InstanceVolumes.mountsFor(applicationId,
                        HostModel.nameOf(HostModel.canonicalHostId(serving.get(InstanceModel.HOST_ID))),
                        ApplicationKind.runUserOf(ApplicationReleases.requireApplication(applicationId))));
                    if (without != null) mounts.remove(without);
                    desired.put(ApplicationReleases.VOLUME_MOUNTS, mounts);
                    swapStored(applicationId, ReleaseOperationModel.KIND_RELEASE, serving, serving, desired,
                        "the folders changed: a new release of instance ");
                })));
        } finally {
            AppImageFollowers.converge(applicationId);
        }
    }

    /**
     * Swaps the serving release for one of stored settings, its image and source as they were released before.
     *
     * @param of    the release whose settings they are
     * @param line  the step line's start, before that release's instance
     */
    private static void swapStored(int applicationId, @NonNull String kind, @NonNull Row serving, @NonNull Row of,
                                   @NonNull Map<String, Object> desired, @NonNull String line) {
        // Its container is made with the devices the application holds now (ReleaseKind.specFor), never those the
        // release before recorded: its record says so, so the records compare what it runs (ReleaseInputs).
        Map<String, String> devices = InstanceDevices.madeWithOf(applicationId);
        if (devices.isEmpty()) {
            desired.remove(ApplicationReleases.DEVICE_FILES);
        } else {
            desired.put(ApplicationReleases.DEVICE_FILES, devices);
        }
        int serverId = HostModel.canonicalHostId(of.get(InstanceModel.HOST_ID));
        // Before anything stops: every refusal the release can know now (ReleaseAdmission), the copy of the kept
        // folders a forward release takes included; told in tenant words to a tenant's own request.
        ReleaseAdmission.Refused refused = ReleaseAdmission.refusalOf(applicationId, serverId, serving, desired);
        if (refused != null) {
            throw refused.told();
        }
        String specFingerprint = trimmed(desired.get("source_fingerprint"));
        String ownerFingerprint =
            trimmed(ApplicationReleases.storedSettings(serving).get("source_fingerprint"));

        InstanceStatus oldLive =
            new InstanceService().liveStatus(serving.get(InstanceModel.ID));
        if (!oldLive.running() || oldLive.publishedPort() == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("release_no_serving_release"));
        }
        Row op = newOperation(kind, applicationId,
            ownerFingerprint, specFingerprint);
        segment(op, () -> {
            try {
                stampSpec(op, desired, buildOf(of));
            } catch (RuntimeException e) {
                finish(op, ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.FAILED),
                    HohenheimViolations.reasonOf(e), "spec resolution failed");
                throw e;
            }
            step(op, line + of.get(InstanceModel.ID)
                + " (image " + trimmed(desired.get(InstanceKindFields.IMAGE)) + ")");
            DockerClient docker = serverId == HostModel.localHostId()
                ? new DockerClient()
                : new HostService().clientFor(HostModel.nameOf(serverId));
            return gatedSwap(docker, op, applicationId, serving.get(InstanceModel.NAME), serverId,
                serving, desired);
        });
    }

    /**
     * Drops the releases kept for a roll back of which {@code gone} says so, their drain completed first: a folder they
     * mount, or the one they would read, is about to go. Nothing when none is.
     */
    public static void dropKeptWhere(int applicationId, @NonNull Predicate<Map<String, Object>> gone) {
        InstanceOperationLock.production().exclusive(applicationId, InstanceOperationLock.Contention.REFUSE, () -> {
            completePendingDrains(applicationId);
            for (Row kept : ownedWithRole(applicationId, InstanceModel.ROLE_RETIRED)) {
                if (gone.test(ApplicationReleases.storedSettings(kept))) {
                    destroyKept(applicationId, kept.get(InstanceModel.ID));
                }
            }
        });
    }

    /**
     * Asks the release's admission ({@link ReleaseAdmission}) before anything is stopped, copied, built or run; a
     * refusal settles the operation failed, its reason in the operator's words and its words naming no server beside.
     *
     * @param line the step line's start, saying what the refusal came before
     * @return what the caller is told of the refusal, null when the release is admitted
     */
    private static @Nullable RuntimeException refusedBeforeAnything(@NonNull Row op, int applicationId, int serverId,
                                                                    @Nullable Row serving,
                                                                    @NonNull Map<String, Object> settings,
                                                                    @NonNull String line) {
        ReleaseAdmission.Refused refused = ReleaseAdmission.refusalOf(applicationId, serverId, serving, settings);
        if (refused == null) {
            return null;
        }
        String reason = HohenheimViolations.reasonOf(refused.refusal());
        op.set(ReleaseOperationModel.FAILURE_WORDS, refused.storedShared());
        finish(op, ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.FAILED), reason,
            line + reason + "; nothing was stopped, copied or run");
        return refused.told();
    }

    /**
     * Drop the release the application keeps for roll back, under the application's operation lock: the release's
     * record is destroyed as a drain destroys an older one ({@link InstanceService#destroy}), which takes its
     * container, its network and its memory booking with it. A roll back is then refused, in
     * {@link #NO_ROLLBACK_TARGET}'s words, until the next deploy keeps a release again.
     *
     * @throws Violations {@link #NO_ROLLBACK_TARGET} when nothing is kept, the lock's in-progress refusal while
     *         another operation of the application runs, or the destroy's own when the host cannot confirm the
     *         removal (the release then stays kept)
     */
    public static void dropKept(int applicationId) {
        InstanceOperationLock.production().exclusive(applicationId, InstanceOperationLock.Contention.REFUSE, () -> {
            Row kept = newestRetired(applicationId);
            if (kept == null) {
                throw Violations.ofForm(NO_ROLLBACK_TARGET);
            }
            destroyKept(applicationId, kept.get(InstanceModel.ID));
        });
    }

    /**
     * Drop every kept release on these hosts whose container the daemon no longer has: one removed outside Hohenheim
     * can never be rolled back to, so it reads dropped instead of failing a roll back at its start.
     *
     * AIDEV-NOTE: the hourly Docker reconcile's one act on live records (found 2026-11-25 on Robbedoes, a kept release
     * removed by hand at Docker level stayed listed as kept). Only a container the daemon OBSERVED absent counts, as an
     * unreachable daemon proves nothing, and it is asked again under the application's lock; an application busy
     * with another operation is left for the next sweep.
     *
     * @param hostNames the hosts whose daemon this sweep could list
     * @return how many kept releases were dropped
     */
    public static int dropVanishedKept(@NonNull Collection<String> hostNames) {
        int dropped = 0;
        for (Row kept : Models.get(InstanceModel.class).find()
                .where(InstanceModel.GENERATED_FOR_MODEL.eq(InstanceModel.MODEL_ID.toString()))
                .where(InstanceModel.RUNTIME_ROLE.eq(InstanceModel.ROLE_RETIRED)).all()) {
            int keptId = kept.get(InstanceModel.ID);
            Integer applicationId = kept.get(InstanceModel.GENERATED_FOR_ID);
            String hostName = HostModel.nameOf(HostModel.canonicalHostId(kept.get(InstanceModel.HOST_ID)));
            if (applicationId == null || !hostNames.contains(hostName) || !vanished(keptId)) {
                continue;
            }
            try {
                boolean dropping = InstanceOperationLock.production().exclusive(applicationId,
                    InstanceOperationLock.Contention.REFUSE, () -> {
                        Row still = Models.get(InstanceModel.class).findById(keptId);
                        if (still == null || !InstanceModel.ROLE_RETIRED.equals(still.get(InstanceModel.RUNTIME_ROLE))
                                || !vanished(keptId)) {
                            return false;
                        }
                        destroyKept(applicationId, keptId);
                        return true;
                    });
                dropped += dropping ? 1 : 0;
            } catch (RuntimeException notNow) {
                Blast.log("RELEASE: application", applicationId, "keeps release", keptId,
                    "whose container is gone; not dropped this sweep -", HohenheimViolations.reasonOf(notNow));
            }
        }
        return dropped;
    }

    /** @return whether the daemon answered that this release's container does not exist */
    private static boolean vanished(int releaseId) {
        try {
            return new InstanceService().liveStatus(releaseId).state() == ContainerState.ABSENT;
        } catch (RuntimeException unresolved) {
            return false;
        }
    }

    /**
     * The kept release's destroy, written by whoever runs it: the person whose drop the application's gate admitted,
     * or the sweep's own system identity for a vanished one.
     *
     * AIDEV-NOTE: inside the application's release scope, as the swap that reclaims older releases runs: a release
     * row is generated by its application, and the guard on generated rows admits its destroy only there. Never
     * under another identity than the running action's: its write is attributed to that action.
     */
    private static void destroyKept(int applicationId, int keptId) {
        ApplicationReleases.inScopeUnchecked(applicationId, () -> new InstanceService().destroy(keptId));
        Blast.log("RELEASE: application", applicationId, "dropped its kept release", keptId);
    }

    /**
     * The gate itself: candidate beside the serving release, probe, atomic switch,
     * drain, retain, reclaim. Throws on ANY failure before the switch, always after
     * destroying the candidate -- a failed candidate never exists as a serving role,
     * never keeps a container, and its port claim dies with it.
     *
     * AIDEV-NOTE: a throw AFTER the candidate's flip to serving keeps the new release (fixed 2026-11-23): the catch
     * destroys only a row that never served and restarts the prior release only while the candidate never took
     * traffic. The exclusive branch used to destroy the candidate without that check and start the prior release
     * again, so a throw after the flip left the app with no serving release at all.
     */
    private static ApplicationReleases.@NonNull Release gatedSwap(@NonNull DockerClient docker,
                                                                @NonNull Row op, int applicationId,
                                                                @Nullable String applicationName,
                                                                int serverId,
                                                                @NonNull Row serving,
                                                                @NonNull Map<String, Object> desired) {
        int servingId = serving.get(InstanceModel.ID);
        completePendingDrains(applicationId);
        Integer candidateId = null;
        InstanceService instances = new InstanceService();
        Map<String, Object> before = ApplicationReleases.storedSettings(serving);
        // A folder that becomes a volume, or goes back, is handed over while nothing writes it.
        boolean handsOver = FolderSplits.handsOver(applicationId, before, desired);
        boolean exclusive = handsOver || InstanceVolumes.hasExclusive(applicationId);
        boolean stoppedPrior = false;
        boolean carried = false;
        boolean switched = false;
        ApplicationReleases.Release released;
        try {
            if (exclusive) {
                op.set(ReleaseOperationModel.RETIRED_INSTANCE_ID, servingId);
                step(op, (handsOver ? "a folder becomes a volume or goes back" : "exclusive volume")
                    + ": stopping prior release before snapshot and candidate start");
                instances.stop(servingId);
                stoppedPrior = true;
                ApplicationUpstreams.invalidate(applicationId);
            }
            snapshotVolumes(op, applicationId, serverId);
            FolderSplits.carry(applicationId, before, desired, line -> step(op, line));
            carried = true;
            // AIDEV-NOTE: the candidate REPLACES the serving release, which hands its booking back when it retires at
            // the switch (a failed candidate is destroyed with its own), so the candidate is admitted with that
            // booking as a credit on the host limit (InstanceCapacity.withPendingRelease, the shared-engine move's
            // shape). Without it a host had to keep a second copy of every application free, and a full host refused
            // every update.
            Row candidate = InstanceCapacity.withPendingRelease(serverId, InstanceCapacity.bookedMbOf(serving),
                () -> newInstanceRow(applicationId, applicationName, serverId, desired, InstanceModel.ROLE_CANDIDATE));
            candidateId = candidate.get(InstanceModel.ID);
            op.set(ReleaseOperationModel.CANDIDATE_INSTANCE_ID, candidateId);
            transition(op,
                ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.DEPLOYING),
                "candidate instance " + candidateId + " created beside serving instance "
                    + servingId);
            stepWithoutNetworks(op, applicationId, candidateId);
            // The command before each deploy runs for a forward release only: a rollback returns to a release whose
            // command already ran against the data it then served (its stored settings still carry it).
            if (ReleaseOperationModel.KIND_RELEASE.equals(op.get(ReleaseOperationModel.KIND))) {
                PreDeployCommand.run(line -> step(op, line), candidateId, desired);
            } else if (!trimmed(desired.get(InstanceKindFields.PRE_DEPLOY_COMMAND)).isEmpty()) {
                step(op, "rollback: pre-deploy command not run");
            }
            InstanceStatus candidateStatus = instances.deploy(candidateId);
            transition(op, ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.PROBING),
                "probing candidate HTTP health");
            requireHealthy(candidateId, candidateStatus, desired, serverId);
            step(op, "health probe passed");

            // The switch: roles flip candidate-first, so a crash between the two writes
            // leaves the NEWEST serving row winning ownedServing (and boot recovery
            // completes the flip). Traffic follows atomically via the routing
            // generation swap -- see the class AIDEV-NOTE.
            op.set(ReleaseOperationModel.RETIRED_INSTANCE_ID, servingId);
            op.set(ReleaseOperationModel.IMAGE_ID, trimmed(desired.get(InstanceKindFields.IMAGE)));
            transition(op,
                ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.SWITCHING), "switching traffic");
            // AIDEV-NOTE: both flips are FENCED SINGLE-COLUMN writes, never Models.save of
            // the Row objects held here. Those objects are stale by construction -- the
            // candidate's was built before its deploy stamped status/fence/fingerprint, and
            // the serving one was loaded before the spec was resolved (a sandbox build, so
            // possibly minutes ago). A whole-row save would rewrite every column back to
            // its load-time value; that is what silently undid the volume heal and could
            // rewind claim_fence. See InstanceOperationGuard.stampRole.
            instances.assignRuntimeRole(candidateId, InstanceModel.ROLE_SERVING);
            switched = true;
            candidate.set(InstanceModel.RUNTIME_ROLE, InstanceModel.ROLE_SERVING);
            instances.assignRuntimeRole(servingId, InstanceModel.ROLE_RETIRED);
            serving.set(InstanceModel.RUNTIME_ROLE, InstanceModel.ROLE_RETIRED);
            FolderSplits.serves(applicationId, desired);
            // The proxy resolves the serving release's address lazily and re-resolves when
            // this generation moves; without this bump it would keep forwarding to the
            // retired container until the drain stopped it, which IS the dropped request
            // the gated swap exists to prevent.
            ApplicationUpstreams.invalidate(applicationId);
            networksStep(op, applicationId);
            transition(op, ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.DRAINING),
                "instance " + candidateId + " now serving; instance " + servingId
                    + " retained as the rollback target, draining");
            scheduleDrain(applicationId, op.get(ReleaseOperationModel.ID), servingId,
                trimmed(desired.get(InstanceKindFields.IMAGE)), Db.currentOrDefault());
            released = new ApplicationReleases.Release(candidateId, candidateStatus);
        } catch (RuntimeException gateHeld) {
            if (candidateId != null && !switched) {
                if (exclusive) {
                    // Never restart a writer until candidate teardown is confirmed.
                    instances.destroy(candidateId);
                } else {
                    destroyCandidateQuietly(candidateId);
                }
            }
            // Once the candidate took traffic it is the one writer: the prior release stays stopped.
            if (stoppedPrior && !switched) {
                // A refused release hands the app back running; a start that fails too is said beside the refusal
                // and the operation still settles, never left deploying behind a lost start.
                try {
                    if (carried) {
                        // What the candidate wrote before it was refused, for the release that goes on.
                        FolderSplits.carry(applicationId, desired, before, line -> step(op, line));
                    }
                } catch (RuntimeException notCarried) {
                    gateHeld.addSuppressed(notCarried);
                    step(op, "WARNING: what the refused release wrote in a split folder stays in the new volume alone: "
                        + HohenheimViolations.reasonOf(notCarried));
                }
                try {
                    instances.deploy(servingId);
                } catch (RuntimeException notStarted) {
                    gateHeld.addSuppressed(notStarted);
                    step(op, "WARNING: the prior release could not be started again: "
                        + HohenheimViolations.reasonOf(notStarted));
                }
                ApplicationUpstreams.invalidate(applicationId);
            }
            finish(op, ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.FAILED), HohenheimViolations
                .reasonOf(gateHeld),
                "candidate refused: " + HohenheimViolations.reasonOf(gateHeld));
            throw gateHeld;
        }
        // Outside the gate's try, so nothing it does can reach the catch that undoes a release (S5 of 2026-11-23):
        // still on the operation's thread and under the app's claim, after the drain was handed over.
        followersStep(op, applicationId);
        return released;
    }

    /**
     * Moves the application's cards on networks of one's own to the release that serves it now, before the drain, and
     * says it in the operation's step log; nothing for an app on none.
     *
     * AIDEV-NOTE: never a failure of the operation: traffic was switched already, so a network that could not be moved
     * is said (here, to the operation's caller, and in the network's read) and every round of the minute tries it
     * again (VpnRoutes.keep).
     */
    private static void networksStep(@NonNull Row op, int applicationId) {
        try {
            OwnNetworks.HandOver handed = OwnNetworks.handOver(applicationId);
            if (handed.networks().isEmpty() && handed.troubles().isEmpty()) {
                return;
            }
            if (handed.troubles().isEmpty()) {
                step(op, "network " + String.join(", ", handed.networks())
                    + ": the app's address there is this release's now");
                return;
            }
            handed.troubles().values().forEach(OperationTold::tell);
            for (Microcopy words : handed.troubles().values()) {
                step(op, "WARNING: " + HohenheimViolations.textOf(words));
            }
        } catch (RuntimeException unmoved) {
            Blast.log("RELEASE: the networks of application", applicationId, "were not all handed to its new release -",
                unmoved.getMessage());
        }
    }

    /** Names the networks the candidate starts without, as the release that serves holds the app's address there. */
    private static void stepWithoutNetworks(@NonNull Row op, int applicationId, int candidateId) {
        List<String> without = OwnNetworks.startsWithout(applicationId, candidateId);
        if (!without.isEmpty()) {
            step(op, "network " + String.join(", ", without) + ": the serving release keeps the app's address there"
                + " until the switch, so the candidate starts without it");
        }
    }

    /**
     * Names, in the operation's step log, the containers that take their image from this app and are restarted on the
     * version that serves now; nothing when there are none, and never a failure of the operation.
     */
    private static void followersStep(@NonNull Row op, int applicationId) {
        try {
            String line = AppImageFollowers.stepLine(applicationId);
            if (line != null) {
                step(op, line);
            }
        } catch (RuntimeException unwritten) {
            Blast.log("RELEASE: could not name the containers following application", applicationId, "-",
                unwritten.getMessage());
        }
    }

    /**
     * Snapshot every volume the application keeps, before a deploy touches them, and record the copies as a snapshot
     * of the app kept for {@link ReleaseCopies#keptFor} at most and while among its
     * {@link ReleaseCopies#keptNewest} newest; one not kept is named as left out.
     *
     * AIDEV-NOTE: the refusal is deliberately LOUD and not swallowed. An application with
     * no volumes snapshots nothing and deploys as before; an application WITH volumes on a
     * host that cannot snapshot is refused by name, because "we took a backup" is the one
     * claim that must never be a guess (no tar fallback).
     */
    private static void snapshotVolumes(@NonNull Row op, int applicationId, int serverId) {
        String serverName = HostModel.nameOf(serverId);
        List<InstanceVolumes.Held.Kept> snapshots = InstanceVolumes.snapshotAll(applicationId, serverName,
            ReleaseCopies.LABEL);
        if (!snapshots.isEmpty()) {
            step(op, "pre-deploy snapshot of " + snapshots.size() + " volume(s): "
                + String.join(", ", snapshots.stream().map(InstanceVolumes.Held.Kept::snapshotPath).toList()));
            Integer recorded = ReleaseCopies.record(applicationId, serverName, op.get(ReleaseOperationModel.ID),
                snapshots);
            String code = recorded == null ? null
                : RecordCodes.nameUnjudged(InstanceSnapshotModel.MODEL_ID, String.valueOf(recorded));
            step(op, recorded == null ? "WARNING: the snapshot could not be recorded; it goes by its name and place"
                : "kept as snapshot " + code + " for at most "
                    + ReleaseCopies.keptFor().toDays() + " days, and only while among the "
                    + ReleaseCopies.keptNewest() + " newest releases' copies");
        }
        List<Row> neverChanging = InstanceVolumes.writeOnceFor(applicationId);
        if (!neverChanging.isEmpty()) {
            step(op, "files that never change, so in no snapshot and left as they are: " + String.join(", ",
                neverChanging.stream().map(folder -> String.valueOf((Object) folder.get(InstanceVolumeModel.NAME)))
                    .toList()));
        }
        List<String> notKept = InstanceVolumes.notKeptNames(applicationId);
        if (!notKept.isEmpty()) {
            step(op, "not kept, so in no snapshot and left as they are: " + String.join(", ", notKept));
        }
    }

    // -- drain, retain, reclaim ----------------------------------------------

    /**
     * After the drain window: stop the superseded release (it stays retained as the
     * rollback target), reclaim every OLDER retired release, prune superseded build
     * artifacts, and stamp the operation succeeded. Scheduled on the drain pool under the
     * datasource captured at switch time; a controller stop or crash before it runs is
     * finished by {@link #recoverInterrupted()}.
     *
     * AIDEV-NOTE: the drain is DETACHED system work, never the continuation of whoever
     * started the release. Stopping the superseded release is the engine's own convergence:
     * the caller's authority was judged when the release was admitted, a tenant structurally
     * holds no capability on a generated release instance, and a grant revoked during the
     * window must not strand a superseded release running.
     */
    private static void scheduleDrain(int applicationId, int opId, int retiredId,
                                      @NonNull String servingImage,
                                      @Nullable Datasource datasource) {
        // Read now, never a snapshot on the release. No lock is held while it elapses.
        long waitMs = drainWindow(applicationId).toMillis();
        Runnable drain = () -> ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.RELEASE_DRAIN, () -> {
            // The drain is an operation of the application like any other: it runs holding
            // the application's lock, QUEUED behind whatever is running, and re-reads its
            // operation under it -- a newer operation may already have completed it.
            try {
                HandlerSupport.inScope(datasource, () -> InstanceOperationLock.production().exclusive(
                    applicationId, InstanceOperationLock.Contention.QUEUE,
                    () -> ApplicationReleases.inScopeUnchecked(applicationId, () -> {
                        Row op = Models.get(ReleaseOperationModel.class).findById(opId);
                        if (op == null || !ReleaseOperationModel.LIFECYCLE.is(
                                op.get(ReleaseOperationModel.STATUS), OperationStatus.DRAINING)) {
                            return;
                        }
                        segment(op, () -> {
                            completeDrain(applicationId, op, retiredId, servingImage, "drain window elapsed");
                            return null;
                        });
                    })));
            } catch (RuntimeException undrained) {
                // Boot recovery finishes a DRAINING operation; the operation row says so.
                Blast.log("RELEASE: drain of application", applicationId, "could not run -",
                    ConsoleRedaction.reasonOf(InstanceModel.MODEL_ID, applicationId, undrained));
            }
        });
        try {
            // AIDEV-NOTE: a zero window is no window: handed over now, so the drain counts in the pool from the switch
            // on. A timer due at once counts only from when it fires, and awaitDrainsIdle would answer idle in between.
            if (waitMs <= 0) {
                DRAINS.get().fireAndForget(drain);
            } else {
                DRAINS.get().schedule(drain, waitMs);
            }
        } catch (IllegalStateException | RejectedExecutionException stopped) {
            // The runtime stopped (a hand-over racing the stop is refused): the operation stays DRAINING and boot
            // recovery finishes it.
            Blast.log("RELEASE: drain of application", applicationId, "left to boot recovery -", stopped.getMessage());
        }
    }

    /**
     * Waits until no drain whose window elapsed is queued or running; a window still pending is not waited for.
     *
     * @return false when a drain was still in flight at the timeout
     */
    public static boolean awaitDrainsIdle(@NonNull Duration timeout) {
        return DRAINS.awaitIdle(timeout);
    }

    /** @return the application's own drain window when it declares one, else the installation's */
    private static @NonNull Duration drainWindow(int applicationId) {
        Integer installation = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Releases.DRAIN_SECONDS);
        Row application = Models.get(InstanceModel.class).findById(applicationId);
        return Duration.ofSeconds(ApplicationKind.drainSeconds(
            application != null ? InstanceModel.settingsOf(application) : Map.of(),
            installation != null ? installation : 15));
    }

    /** @return how long the drain of {@code retired} may take from now: the app's window, then the stop */
    public static @NonNull Duration drainAtMost(int applicationId, @NonNull Row retired) {
        return drainWindow(applicationId).plusSeconds(WorkloadStop.of(retired).graceSeconds()).plus(DRAIN_ROOM);
    }

    /**
     * The superseded release that still runs because its application's drain window runs out ({@link #drain} stops it),
     * null when none does: no window is open, or its release was stopped before the switch (an exclusive folder).
     */
    public static @Nullable Row windingDown(int applicationId) {
        for (Row op : drainsOf(applicationId)) {
            Integer retiredId = op.get(ReleaseOperationModel.RETIRED_INSTANCE_ID);
            Row retired = retiredId == null ? null : Models.get(InstanceModel.class).findById(retiredId);
            if (stillDraining(retired)) {
                return retired;
            }
        }
        return null;
    }

    /** @return whether a superseded release still runs, so its drain has it to stop */
    private static boolean stillDraining(@Nullable Row retired) {
        return retired != null && InstanceModel.ROLE_RETIRED.equals(retired.get(InstanceModel.RUNTIME_ROLE))
            && InstanceModel.STATUS_RUNNING.equals(retired.get(InstanceModel.STATUS));
    }

    /** @return the application's operations whose drain window runs out, oldest first */
    private static @NonNull List<Row> drainsOf(int applicationId) {
        return Models.get(ReleaseOperationModel.class).find()
            .where(ReleaseOperationModel.FOR_MODEL.eq(InstanceModel.MODEL_ID.toString()))
            .where(ReleaseOperationModel.FOR_ID.eq(applicationId))
            .where(ReleaseOperationModel.STATUS.eq(
                ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.DRAINING)))
            .orderBy(ReleaseOperationModel.ID, SortOrder.ASC)
            .all();
    }

    /**
     * Waits until no superseded release of the application runs out its window any more ({@link #windingDown}).
     *
     * AIDEV-NOTE: never asked by a thread holding the application's claim: the drain queues for that very claim, so it
     * would wait for itself.
     *
     * @return false when one still did after {@code most}, or the waiting thread was told to stop
     */
    public static boolean awaitWindDown(int applicationId, @NonNull Duration most) {
        Now.Deadline giveUp = Now.deadline(most);
        while (windingDown(applicationId) != null) {
            if (giveUp.passed()) {
                return false;
            }
            try {
                Pace.sleep(DRAIN_POLL);
            } catch (InterruptedException stopping) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    /**
     * Complete every drain of the application still waiting out its window, now: the
     * superseded release is stopped (and retained), older ones reclaimed, the operation
     * finished. Called under the application's lock before an operation switches traffic
     * again, so the NEXT operation's reclaim can never take the release this drain retains.
     */
    private static void completePendingDrains(int applicationId) {
        for (Row op : drainsOf(applicationId)) {
            segment(op, () -> {
                Integer retiredId = op.get(ReleaseOperationModel.RETIRED_INSTANCE_ID);
                drain(applicationId, op, retiredId != null ? retiredId : -1,
                    servingImageOf(applicationId), "superseded by a newer operation; drain completed early");
                // AIDEV-NOTE: settled AT ONCE, never after the release like an operation's own outcome. This drain
                // belongs to an EARLIER operation, and the operation running now is about to swap: an earlier one
                // still reading draining once this one let go would be drained again by the next operation, which
                // reclaims every retired release but this earlier one's -- the rollback target this swap just
                // retained.
                settle(op, ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED), null,
                    "release complete", Now.instant());
                return null;
            });
        }
    }

    /** The drain completing its own operation: drained under the claim, succeeded once the claim is let go. */
    private static void completeDrain(int applicationId, @NonNull Row op, int retiredId,
                                      @NonNull String servingImage, @NonNull String how) {
        drain(applicationId, op, retiredId, servingImage, how);
        finish(op, ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED), null, "release complete");
    }

    /** The shared drain work: stop retained, free its kept ports, reclaim older, prune, sweep link networks. */
    private static void drain(int applicationId, @NonNull Row op, int retiredId,
                              @NonNull String servingImage, @NonNull String how) {
        try {
            Row retired = Models.get(InstanceModel.class).findById(retiredId);
            if (stillDraining(retired)) {
                new InstanceService().stop(retiredId);
                step(op, how + "; superseded release stopped, retained as the rollback target");
            } else {
                step(op, how + "; superseded release already settled");
            }
        } catch (RuntimeException stopFailed) {
            // The release itself succeeded (traffic switched); the failed stop is
            // recorded verbatim and the instance tier's parked claims/reconciler
            // surface the leftover -- never a silent shrug, never a false "failed".
            step(op, "WARNING: superseded release stop failed: " + HohenheimViolations.reasonOf(stopFailed));
            Blast.log("RELEASE: application", applicationId, "superseded release stop failed -",
                ReleaseStepLog.reasonOf(op, stopFailed));
        }
        // A shared folder taken away from the app is let go of once no release made with it runs (SharedFolders): the
        // release now serving was made without it, and the one this drain stopped held it until now.
        Row serving = ApplicationReleases.ownedServing(applicationId);
        if (serving != null) {
            try {
                SharedFolders.settleTakenAway(serving.get(InstanceModel.ID));
            } catch (RuntimeException e) {
                step(op, "WARNING: shared folders taken away not let go of: " + HohenheimViolations.reasonOf(e));
            }
        }
        releaseSettledPorts(retiredId);
        reclaimOlderRetired(applicationId, retiredId, op);
        pruneArtifactsQuietly(applicationId, servingImage, op);
        // The uploaded programs follow the releases just reclaimed.
        int programs = ArtifactDeploys.removeSuperseded(applicationId);
        if (programs > 0) {
            step(op, "removed " + programs + " uploaded programs no kept release runs");
        }
        keepNewestCopies(applicationId, op);
        // Detached databases lose their link network HERE, after the switch and once the
        // superseded release stopped: disconnecting a still-serving container would
        // re-allocate its published port under the proxy.
        try {
            InstanceDatabaseNetworks.sweepFor(applicationId, false);
        } catch (RuntimeException e) {
            step(op, "WARNING: database link-network sweep failed: " + HohenheimViolations.reasonOf(e));
        }
    }

    /**
     * Free the observed port claims of the retained release once it is stopped: a stop keeps them for the next start
     * (InstanceService.stop), and a retired release never starts again ({@link InstanceModel#roleStartsAgain}).
     *
     * AIDEV-NOTE: read from the row, never from whether this drain ran the stop: an exclusive-volume swap stopped the
     * prior release while it still served, so the drain finds it already settled. A failed stop leaves it running,
     * its claims parked by that failure.
     */
    private static void releaseSettledPorts(int retiredId) {
        Row retired = Models.get(InstanceModel.class).findById(retiredId);
        if (retired != null && !InstanceModel.roleStartsAgain(retired.get(InstanceModel.RUNTIME_ROLE))
                && InstanceModel.STATUS_STOPPED.equals(retired.get(InstanceModel.STATUS))) {
            PortLedger.releaseOwnerObserved(InstanceModel.MODEL_ID, retiredId);
        }
    }

    /** Destroy every retired release of the application EXCEPT the newest (the one retained). */
    private static void reclaimOlderRetired(int applicationId, int keepInstanceId, @NonNull Row op) {
        for (Row stale : ownedWithRole(applicationId, InstanceModel.ROLE_RETIRED)) {
            int staleId = stale.get(InstanceModel.ID);
            if (staleId == keepInstanceId) {
                continue;
            }
            try {
                new InstanceService().destroy(staleId);
                step(op, "reclaimed superseded release instance " + staleId);
            } catch (RuntimeException e) {
                step(op, "WARNING: could not reclaim instance " + staleId + ": " + HohenheimViolations.reasonOf(e));
                Blast.log("RELEASE: application", applicationId, "could not reclaim instance", staleId,
                    "-", ReleaseStepLog.reasonOf(op, e));
            }
        }
    }

    private static void pruneArtifactsQuietly(int applicationId, @NonNull String servingImage,
                                              @NonNull Row op) {
        try {
            Row serving = ApplicationReleases.ownedServing(applicationId);
            if (serving != null) {
                int serverId = HostModel.canonicalHostId(serving.get(InstanceModel.HOST_ID));
                BuildArtifacts.pruneSuperseded(new HostService().clientFor(serverId),
                    InstanceModel.MODEL_ID.toString(), applicationId, servingImage);
            }
        } catch (RuntimeException e) {
            step(op, "WARNING: artifact prune failed: " + HohenheimViolations.reasonOf(e));
        }
    }

    /**
     * Deletes the app's release copies older than its {@link ReleaseCopies#keptNewest} newest, now that a release
     * that took its own serves; one that keeps no folder took none. A failure is a line of the log, never the
     * release's: the daily sweep counts again.
     */
    private static void keepNewestCopies(int applicationId, @NonNull Row op) {
        if (InstanceVolumes.keptFor(applicationId).isEmpty()) {
            return;
        }
        try {
            ReleaseCopies.Swept swept = ReleaseCopies.afterRelease(applicationId);
            if (swept.deleted() > 0) {
                step(op, "deleted " + swept.deleted() + " copies of kept folders older than the "
                    + ReleaseCopies.keptNewest() + " newest releases'");
            }
            if (swept.refused() > 0) {
                step(op, "WARNING: " + swept.refused() + " copies older than the " + ReleaseCopies.keptNewest()
                    + " newest releases' were not deleted by their server; the daily sweep tries again");
            }
        } catch (RuntimeException uncounted) {
            step(op, "WARNING: the copies of kept folders were not counted: "
                + HohenheimViolations.reasonOf(uncounted));
        }
    }

    // -- boot recovery --------------------------------------------------------

    /**
     * Settle every operation a controller crash left in flight: pre-switch operations
     * lose their candidate and stamp {@code interrupted}; a half-flipped switch is
     * completed; a lost drain is finished (stop, reclaim, succeed). Also destroys any
     * orphaned candidate-role instance no in-flight operation answers for.
     */
    public static void recoverInterrupted() {
        ReleaseOperationModel ops = Models.get(ReleaseOperationModel.class);
        List<Row> inFlight = ops.find()
            .where(ReleaseOperationModel.STATUS.in(ReleaseOperationModel.IN_FLIGHT_STATUSES))
            .orderBy(ReleaseOperationModel.ID, SortOrder.ASC)
            .all();
        List<Integer> answered = new ArrayList<>();
        for (Row op : inFlight) {
            Integer applicationId = op.get(ReleaseOperationModel.FOR_ID);
            if (applicationId == null
                    || !InstanceModel.MODEL_ID.toString().equals(
                        op.get(ReleaseOperationModel.FOR_MODEL))) {
                finish(op, ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.INTERRUPTED),
                    "interrupted by a controller restart", "boot recovery: unknown owner");
                continue;
            }
            Integer candidateId = op.get(ReleaseOperationModel.CANDIDATE_INSTANCE_ID);
            if (candidateId != null) {
                answered.add(candidateId);
            }
            try {
                // The borrowed-lease discipline BootSettle documents: recoverOne stops,
                // destroys and redeploys through InstanceService, each of which takes the
                // host's fence -- so an unguarded sweep would seize (and hold for this
                // process's lifetime) the lease of every host a stuck release sits on, and
                // would act on an operation a rival controller is still driving. A host
                // another controller holds is skipped: the release is that controller's.
                Integer serverId = releaseHostOf(op);
                // Under the application's operation lock, like every other operation of it:
                // a webhook arriving during boot must not converge beside the recovery.
                Runnable recover = () -> InstanceOperationLock.production().exclusive(
                    applicationId, InstanceOperationLock.Contention.QUEUE,
                    () -> ApplicationReleases.inScopeUnchecked(applicationId,
                        () -> segment(op, () -> {
                            recoverOne(applicationId, op);
                            return null;
                        })));
                if (serverId == null) {
                    recover.run();
                } else {
                    BootSettle.underBorrowedHostLease(HostLeases.production(), serverId,
                        recover);
                }
            } catch (RuntimeException e) {
                Blast.log("RELEASE: recovery of operation",
                    op.get(ReleaseOperationModel.ID), "failed -", ReleaseStepLog.reasonOf(op, e));
            }
        }
        sweepOrphanCandidates(answered);
        sweepDuplicateServing();
        // Previews are the release lane's other workloads: an older controller copied their
        // environment into instance settings as plaintext, and this boot pass seals it.
        PreviewDeployments.sealPlaintextEnvironments();
    }

    /**
     * The repair lane for an application left with MORE THAN ONE serving release: every
     * row but {@link ApplicationReleases#ownedServing}'s own pick (the newest id) is
     * retired and reclaimed, loudly.
     *
     * AIDEV-NOTE: this is a NET, not the fix -- the per-application operation lock is.
     * It exists because a lock is a per-PROCESS guarantee while the state it prevents is
     * durable: a database written by a controller from before the lock (or by two of them)
     * can already hold it, and nothing else would ever notice -- {@link #reclaimOlderRetired}
     * walks only {@code retired} rows and {@link #sweepOrphanCandidates} only
     * {@code candidate} ones, so a second serving release runs forever, holding its port
     * claim and its booked capacity.
     */
    public static void sweepDuplicateServing() {
        Map<Integer, List<Row>> byApplication = new LinkedHashMap<>();
        for (Row serving : Models.get(InstanceModel.class).find()
                .where(InstanceModel.RUNTIME_ROLE.eq(InstanceModel.ROLE_SERVING))
                .where(InstanceModel.GENERATED_FOR_MODEL.eq(InstanceModel.MODEL_ID.toString()))
                .orderBy(InstanceModel.ID, SortOrder.DESC)
                .all()) {
            Integer applicationId = serving.get(InstanceModel.GENERATED_FOR_ID);
            if (applicationId != null) {
                byApplication.computeIfAbsent(applicationId, ignored -> new ArrayList<>())
                    .add(serving);
            }
        }
        for (Map.Entry<Integer, List<Row>> entry : byApplication.entrySet()) {
            List<Row> serving = entry.getValue();
            if (serving.size() < 2) {
                continue;
            }
            int applicationId = entry.getKey();
            // Newest-first, the ordering ownedServing itself resolves by: the row the proxy
            // is already forwarding to stays, every stranded older one is reclaimed.
            int keepId = serving.get(0).get(InstanceModel.ID);
            for (Row stranded : serving.subList(1, serving.size())) {
                int strandedId = stranded.get(InstanceModel.ID);
                Blast.log("RELEASE: application", applicationId, "had", serving.size(),
                    "serving releases; instance", keepId, "serves, reclaiming stranded"
                        + " instance", strandedId);
                ApplicationReleases.inScopeUnchecked(applicationId, () -> {
                    try {
                        InstanceService instances = new InstanceService();
                        instances.assignRuntimeRole(strandedId, InstanceModel.ROLE_RETIRED);
                        instances.destroy(strandedId);
                    } catch (RuntimeException e) {
                        Blast.log("RELEASE: could not reclaim stranded serving instance",
                            strandedId, "-", ConsoleRedaction.reasonOf(InstanceModel.MODEL_ID, applicationId, e));
                    }
                });
            }
        }
    }

    /**
     * The host a stuck release operation's workloads live on: the candidate's, else the
     * retired one's. Null when neither instance row is resolvable, in which case there is
     * no lease to borrow and the recovery has no daemon work to fence.
     */
    private static @Nullable Integer releaseHostOf(@NonNull Row op) {
        for (Integer instanceId : new Integer[] {
                op.get(ReleaseOperationModel.CANDIDATE_INSTANCE_ID),
                op.get(ReleaseOperationModel.RETIRED_INSTANCE_ID)}) {
            if (instanceId == null) {
                continue;
            }
            // Trashed included: a destroyed candidate still names the host its op ran on.
            Row instance = StoredRows.byId(Models.get(InstanceModel.class), instanceId);
            Integer serverId = instance != null ? instance.get(InstanceModel.HOST_ID) : null;
            if (serverId != null) {
                return serverId;
            }
        }
        return null;
    }

    private static void recoverOne(int applicationId, @NonNull Row op) {
        String status = op.get(ReleaseOperationModel.STATUS);
        Integer candidateId = op.get(ReleaseOperationModel.CANDIDATE_INSTANCE_ID);
        Integer retiredId = op.get(ReleaseOperationModel.RETIRED_INSTANCE_ID);

        if (ReleaseOperationModel.LIFECYCLE.is(status, OperationStatus.DRAINING)) {
            completeDrain(applicationId, op, retiredId != null ? retiredId : -1,
                servingImageOf(applicationId), "boot recovery finished the lost drain");
            return;
        }
        if (ReleaseOperationModel.LIFECYCLE.is(status, OperationStatus.SWITCHING) && candidateId != null) {
            // AIDEV-NOTE: the candidate is read TRASHED INCLUDED (both switching branches):
            // a flip that happened is a fact about the operation even when the candidate was
            // destroyed since, and a trashed candidate read as absent would fall through to
            // the pre-switch lane, whose destroy refuses a trashed record and strands the op.
            Row candidate = StoredRows.byId(Models.get(InstanceModel.class), candidateId);
            boolean flipped = candidate != null
                && InstanceModel.ROLE_SERVING.equals(candidate.get(InstanceModel.RUNTIME_ROLE));
            if (flipped && retiredId != null) {
                Row old = Models.get(InstanceModel.class).findById(retiredId);
                if (old != null && InstanceModel.ROLE_SERVING.equals(
                        old.get(InstanceModel.RUNTIME_ROLE))) {
                    new InstanceService().assignRuntimeRole(retiredId,
                        InstanceModel.ROLE_RETIRED);
                    step(op, "boot recovery completed the half-flipped switch");
                }
                FolderSplits.serves(applicationId, ApplicationReleases.storedSettings(candidate));
                transition(op, ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.DRAINING),
                    "boot recovery: switch had completed, draining");
                completeDrain(applicationId, op, retiredId, servingImageOf(applicationId),
                    "boot recovery finished the lost drain");
                return;
            }
        }
        if (ReleaseOperationModel.LIFECYCLE.is(status, OperationStatus.SWITCHING) && candidateId != null
                && retiredId == null) {
            Row candidate = StoredRows.byId(Models.get(InstanceModel.class), candidateId);
            if (candidate != null && InstanceModel.ROLE_SERVING.equals(
                    candidate.get(InstanceModel.RUNTIME_ROLE))) {
                finish(op, ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED), null,
                    "boot recovery: healthy initial release had been promoted");
                return;
            }
        }
        // Pre-switch: the candidate never took traffic; destroy it and record the truth.
        Row unswitched = candidateId == null ? null : StoredRows.byId(Models.get(InstanceModel.class), candidateId);
        if (candidateId != null) {
            new InstanceService().destroy(candidateId);
        }
        Row prior = retiredId == null ? null : Models.get(InstanceModel.class).findById(retiredId);
        boolean splitting = prior != null && FolderSplits.anyOpen(applicationId);
        if (splitting && unswitched != null) {
            try {
                FolderSplits.carry(applicationId, ApplicationReleases.storedSettings(unswitched),
                    ApplicationReleases.storedSettings(prior), line -> step(op, line));
            } catch (RuntimeException notCarried) {
                // As at a refused release: the app comes back, and what stays behind is said.
                step(op, "WARNING: what the lost release wrote in a split folder stays in the new volume alone: "
                    + HohenheimViolations.reasonOf(notCarried));
            }
        }
        if (retiredId != null && (splitting || InstanceVolumes.hasExclusive(applicationId))) {
            new InstanceService().deploy(retiredId);
            ApplicationUpstreams.invalidate(applicationId);
        }
        finish(op, ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.INTERRUPTED),
            "interrupted by a controller restart",
            "boot recovery: candidate destroyed, prior release untouched");
    }

    /** Destroy candidate-role release instances no in-flight operation answers for. */
    private static void sweepOrphanCandidates(@NonNull List<Integer> answered) {
        List<Row> candidates = Models.get(InstanceModel.class).find()
            .where(InstanceModel.RUNTIME_ROLE.eq(InstanceModel.ROLE_CANDIDATE))
            .where(InstanceModel.GENERATED_FOR_MODEL.eq(InstanceModel.MODEL_ID.toString()))
            .all();
        for (Row candidate : candidates) {
            int candidateId = candidate.get(InstanceModel.ID);
            if (answered.contains(candidateId)) {
                continue;
            }
            Integer applicationId = candidate.get(InstanceModel.GENERATED_FOR_ID);
            Blast.log("RELEASE: destroying orphaned candidate instance", candidateId,
                "of application", applicationId);
            ApplicationReleases.inScopeUnchecked(applicationId != null ? applicationId : -1,
                () -> destroyCandidateQuietly(candidateId));
        }
    }

    private static @NonNull String servingImageOf(int applicationId) {
        return imageOf(ApplicationReleases.ownedServing(applicationId));
    }

    /** @return the image a release runs, as its stored settings name it (a local image id); "" for none */
    static @NonNull String imageOf(@Nullable Row release) {
        return release == null ? "" : trimmed(ApplicationReleases.storedSettings(release).get(InstanceKindFields.IMAGE));
    }

    // -- the health probe -----------------------------------------------------

    /**
     * All release success lanes use the same configured HTTP gate.
     *
     * @throws Violations why the release is not healthy, with the last lines it printed: a program that ended
     *                    on its own data answers no request, and only its lines say why
     */
    static void requireHealthy(int releaseId, @NonNull InstanceStatus status,
                               @NonNull Map<String, Object> desired, int serverId) {
        try {
            if (!status.running() || status.workloadDead() || status.publishedPort() == null) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("release_no_published_port"));
            }
            probe(status.publishedPort(), healthPathOf(desired), PublishedPortProbe.forHost(serverId));
        } catch (Violations unhealthy) {
            throw Violations.ofForm(InstanceConsoles.withLastLines(unhealthy.all().getFirst().message(), releaseId));
        }
    }

    /**
     * Interrogate the candidate on its published loopback port until it answers a
     * complete successful HTTP response (2xx/3xx), or the probe window closes.
     *
     * AIDEV-NOTE: this is deliberately NOT the console readiness_line matcher. That
     * mechanism is a template-declared substring watch on an attached console stream --
     * the right gate for game/template workloads that announce readiness in text. A
     * reverse-proxied SITE is gated on the thing the proxy will actually do: an HTTP
     * round-trip against the port that will serve production traffic. Two mechanisms,
     * two declared homes, one job each.
     */
    public static void probe(int port, @NonNull String path) {
        probe(port, path, PublishedPortProbe.local());
    }

    /**
     * {@link #probe(int, String)} through the lane of the host the workload runs on: its
     * published port binds THAT host's loopback, never the controller's.
     */
    public static void probe(int port, @NonNull String path, @NonNull PublishedPortProbe lane) {
        Integer timeout = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Releases.PROBE_TIMEOUT_SECONDS);
        Integer interval = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Releases.PROBE_INTERVAL_MS);
        long deadline = Now.millis()
            + Math.max(1, timeout != null ? timeout : 60) * 1000L;
        long pause = Math.max(50, interval != null ? interval : 500);
        String lastFailure = "no response";
        while (Now.millis() < deadline) {
            try {
                int code = lane.httpStatus(port, path);
                if (code >= 200 && code < 400) {
                    return;
                }
                lastFailure = code == 0 ? "no response" : "HTTP " + code;
            } catch (IOException notUp) {
                lastFailure = notUp.getMessage() != null ? notUp.getMessage() : "connect failed";
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("release_probe_failed")
                    .withArg("reason", "interrupted"));
            }
            try {
                Pace.sleep(Duration.ofMillis(pause));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("release_probe_failed")
            .withArg("reason", lastFailure));
    }

    /**
     * THE health path a release or preview is probed on: the settings' {@code health_path},
     * defaulting to the root.
     */
    public static @NonNull String healthPathOf(@NonNull Map<String, Object> settings) {
        String path = trimmed(settings.get("health_path"));
        return path.isEmpty() ? "/" : path;
    }

    // -- internals ------------------------------------------------------------

    /**
     * Re-read an instance row immediately before a WHOLE-ROW save.
     *
     * AIDEV-NOTE: {@code Models.save} writes every column PRESENT on the Row, and a row
     * loaded from the database carries all of them -- so saving a Row loaded before the
     * spec was resolved (a sandbox build, so possibly minutes ago) rewrites status,
     * claim_fence and image_fingerprint back to their load-time values. Rewinding
     * claim_fence would erase a rival controller's authority over the record. Unlike the
     * role flip, a SETTINGS write cannot become a hook-free {@code updateAll}: the
     * image-change hook that clears the fingerprint pin ({@code InstanceImagePin}) lives
     * in the save pipeline, so the fix here is a reload, not a targeted assign. The reload
     * narrows the window and InstanceModel.saveConfiguration closes it: the operation-owned
     * columns never ride the save at all.
     *
     * @throws Violations when the release's own row vanished mid-operation
     */
    private static @NonNull Row reload(int instanceId) {
        Row fresh = Models.get(InstanceModel.class).findById(instanceId);
        if (fresh == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("release_no_serving_release"));
        }
        return fresh;
    }

    /** A fresh instance row of the release kind, in the given role. */
    private static @NonNull Row newInstanceRow(int applicationId, @Nullable String applicationName,
                                               int serverId,
                                               @NonNull Map<String, Object> desired,
                                               @NonNull String role) {
        Row instance = Models.get(InstanceModel.class).createEmptyRow();
        instance.set(InstanceModel.NAME,
            applicationName != null && !applicationName.isBlank() ? applicationName : "application-" + applicationId);
        instance.set(InstanceModel.KIND, ReleaseKind.ID.toString());
        Map<String, Object> persisted = new LinkedHashMap<>(desired);
        instance.set(InstanceModel.CRASH_POLICY, trimmed(persisted.remove("crash_policy")));
        Map<String, String> environment = InstanceVariables.detachEnvironment(persisted);
        instance.set(InstanceModel.SETTINGS, persisted);
        instance.set(InstanceModel.HOST_ID, serverId);
        instance.set(InstanceModel.RUNTIME_ROLE, role);
        Models.get(InstanceModel.class).save(instance);
        int instanceId = instance.get(InstanceModel.ID);
        try {
            new InstanceVariables().storeSecretEnvironment(instanceId, environment);
        } catch (RuntimeException failed) {
            destroyCandidateQuietly(instanceId);
            throw failed;
        }
        return instance;
    }

    /**
     * Verified destroy of a refused candidate; failure parks, logs, never throws.
     * Refuses anything that is not still a CANDIDATE -- a row that made it to serving
     * must never be destroyed by a cleanup path.
     */
    private static void destroyCandidateQuietly(int candidateId) {
        try {
            Row row = Models.get(InstanceModel.class).findById(candidateId);
            if (row == null
                    || !InstanceModel.ROLE_CANDIDATE.equals(row.get(InstanceModel.RUNTIME_ROLE))) {
                return;
            }
            new InstanceService().destroy(candidateId);
        } catch (RuntimeException e) {
            // The record stays (status error, claims parked); the reconciler surfaces it.
            Blast.log("RELEASE: could not destroy refused candidate", candidateId,
                "-", ConsoleRedaction.reasonOf(InstanceModel.MODEL_ID, candidateId, e));
        }
    }

    static @NonNull List<Row> ownedWithRole(int applicationId, @NonNull String role) {
        return Models.get(InstanceModel.class).find()
            .where(InstanceModel.GENERATED_FOR_MODEL.eq(InstanceModel.MODEL_ID.toString()))
            .where(InstanceModel.GENERATED_FOR_ID.eq(applicationId))
            .where(InstanceModel.RUNTIME_ROLE.eq(role))
            .orderBy(InstanceModel.ID, SortOrder.DESC)
            .all();
    }

    /** The application's newest retained release (the rollback target), or null. */
    public static @Nullable Row newestRetired(int applicationId) {
        List<Row> retired = ownedWithRole(applicationId, InstanceModel.ROLE_RETIRED);
        return retired.isEmpty() ? null : retired.get(0);
    }

    /** @return which of these applications keep a retained release (a rollback target), in one read */
    public static @NonNull Set<Integer> keepingRetired(@NonNull Collection<Integer> applicationIds) {
        Set<Integer> keeping = new HashSet<>();
        if (applicationIds.isEmpty()) {
            return keeping;
        }
        for (Row release : Models.get(InstanceModel.class).find()
                .where(InstanceModel.GENERATED_FOR_MODEL.eq(InstanceModel.MODEL_ID.toString()))
                .where(InstanceModel.GENERATED_FOR_ID.in(List.copyOf(applicationIds)))
                .where(InstanceModel.RUNTIME_ROLE.eq(InstanceModel.ROLE_RETIRED)).all()) {
            keeping.add(release.get(InstanceModel.GENERATED_FOR_ID));
        }
        return keeping;
    }

    /**
     * What a rollback asked of each application would be refused for before it starts, read in one go: an
     * application keeping no retained release has nowhere to go back to.
     *
     * @return per asked application that cannot roll back, {@link #NO_ROLLBACK_TARGET}; an application left out can
     */
    public static @NonNull Map<Integer, Microcopy> rollbackRefusals(@NonNull Collection<Integer> applicationIds) {
        Set<Integer> kept = keepingRetired(applicationIds);
        Map<Integer, Microcopy> refusals = new HashMap<>();
        for (Integer applicationId : applicationIds) {
            if (!kept.contains(applicationId)) {
                refusals.put(applicationId, NO_ROLLBACK_TARGET);
            }
        }
        return refusals;
    }

    // -- operation record plumbing -------------------------------------------

    /** Package-private for ReleaseStepLogRedactionTest, which drives a step log through the engine's own writes. */
    static @NonNull Row newOperation(@NonNull String kind, int applicationId,
                                     @NonNull String ownerFingerprint,
                                     @NonNull String specFingerprint) {
        ReleaseOperationModel model = Models.get(ReleaseOperationModel.class);
        Row op = model.createEmptyRow();
        op.set(ReleaseOperationModel.KIND, kind);
        op.set(ReleaseOperationModel.FOR_MODEL, InstanceModel.MODEL_ID.toString());
        op.set(ReleaseOperationModel.FOR_ID, applicationId);
        op.set(ReleaseOperationModel.STATUS, ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.PENDING));
        op.set(ReleaseOperationModel.OWNER_FINGERPRINT, ownerFingerprint);
        op.set(ReleaseOperationModel.SPEC_FINGERPRINT, specFingerprint);
        op.set(ReleaseOperationModel.STARTED_AT, Now.instant());
        op.set(ReleaseOperationModel.STEP_LOG, "");
        DeployAttribution.current().stamp(op);
        model.save(op);
        return op;
    }

    /** @return the id of the application's newest release operation, null before its first */
    static @Nullable Integer newestOperationId(int applicationId) {
        List<Row> newest = Models.get(ReleaseOperationModel.class)
            .findForOwner(InstanceModel.MODEL_ID.toString(), applicationId, 1);
        return newest.isEmpty() ? null : newest.getFirst().get(ReleaseOperationModel.ID);
    }

    /**
     * Records a deploy refused before it made an operation of its own (its admission, a stop the app stays in, the
     * runtime image its first release stands on) as a failed one, so the app's deploys list it with why.
     *
     * @param commit what it was to deploy: an uploaded artifact's digest
     * @return the operation's id
     */
    static int recordRefused(int applicationId, @NonNull String commit, @NonNull RuntimeException refusal) {
        Row op = newOperation(ReleaseOperationModel.KIND_RELEASE, applicationId, "", "");
        op.set(ReleaseOperationModel.COMMIT_SHA, commit);
        return segment(op, () -> {
            step(op, "refused before a release was made");
            String reason = HohenheimViolations.reasonOf(refusal);
            finish(op, ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.FAILED), reason, "refused: " + reason);
            return op.get(ReleaseOperationModel.ID);
        });
    }

    /**
     * Record what the operation deploys once its spec is known: the commit, the build and the redacted snapshot.
     *
     * AIDEV-NOTE: stamped as soon as the spec resolves, not at the switch where IMAGE_ID lands, so a candidate that
     * fails its probe still names the commit and build it tried; the image stays a fact of the switch.
     */
    private static void stampSpec(@NonNull Row op, @NonNull Map<String, Object> desired,
                                  @Nullable Integer buildOperationId) {
        String commit = trimmed(desired.get("commit_sha"));
        op.set(ReleaseOperationModel.COMMIT_SHA, commit.isEmpty() ? null : commit);
        op.set(ReleaseOperationModel.BUILD_OPERATION_ID, buildOperationId);
        op.set(ReleaseOperationModel.SPEC_SNAPSHOT, SpecSnapshots.snapshot(desired));
        persist(op);
    }

    /** @return the build behind a retained release's image: the one its own release operation recorded, else null */
    static @Nullable Integer buildOf(@NonNull Row release) {
        Row made = Models.get(ReleaseOperationModel.class).find()
            .where(ReleaseOperationModel.CANDIDATE_INSTANCE_ID.eq(release.get(InstanceModel.ID)))
            .orderBy(ReleaseOperationModel.ID, SortOrder.DESC)
            .first();
        return made == null ? null : made.get(ReleaseOperationModel.BUILD_OPERATION_ID);
    }

    /**
     * Persist the columns a step set on the operation record, and nothing else ({@code Model.saveWritten}).
     *
     * AIDEV-NOTE: every write to an operation row goes through here, for the reason
     * {@code InstanceOperationGuard.stampRole} exists on the instance row. An operation is held open across minutes of
     * daemon work and its row is LOADED before that work starts; a whole-row save would rewrite the kind, the owner,
     * the fingerprints and the candidate/retired pointers back to their load-time values. A record pruned or deleted
     * under the operation leaves nothing to record onto.
     */
    private static void persist(@NonNull Row op) {
        Models.get(ReleaseOperationModel.class).saveWrittenUnlessGone(op);
    }

    /**
     * Append a timestamped step line, persist it with whatever else is staged, and hand it to live viewers.
     * Package-private for ReleaseStepLogRedactionTest.
     */
    static void step(@NonNull Row op, @NonNull String line) {
        persist(ReleaseStepLog.stage(op, line, Now.instant()));
        publish(op);
    }

    /**
     * Run one segment of an operation's work in this process; its step-log stream ends with the segment, however the
     * segment ends ({@link ReleaseStepLog#close}), so no stream outlives the work that quoted the output.
     * Package-private for ReleaseStepLogRedactionTest.
     *
     * AIDEV-NOTE: ending the stream never replaces the segment's own outcome. When the work threw, anything ending
     * the stream throws (an Error included) is logged and suppressed onto that failure, which then propagates
     * unchanged; when the work returned, a failed tail write is logged and the result still returned.
     */
    static <T> T segment(@NonNull Row op, @NonNull Supplier<T> work) {
        T result;
        try {
            result = work.get();
        } catch (Throwable failure) {
            try {
                endStream(op);
            } catch (Throwable unwritten) {
                failure.addSuppressed(unwritten);
                unstoredTail(op, unwritten);
            }
            throw failure;
        }
        try {
            endStream(op);
        } catch (RuntimeException unwritten) {
            unstoredTail(op, unwritten);
        }
        return result;
    }

    /** Close the operation's stream; a held tail it released is stored and published like a step line. */
    private static void endStream(@NonNull Row op) {
        if (ReleaseStepLog.close(op, Now.instant())) {
            persist(op);
            publish(op);
        }
    }

    /** The stream is already forgotten when its tail could not be stored; the reason is logged redacted. */
    private static void unstoredTail(@NonNull Row op, @NonNull Throwable unwritten) {
        Blast.log("RELEASE: the held step-log tail of operation", op.get(ReleaseOperationModel.ID),
            "could not be stored -", ReleaseStepLog.reasonOf(op, unwritten));
    }

    /** Hand the operation's stored step log to the live viewers of its application ({@link DeployProgress}). */
    private static void publish(@NonNull Row op) {
        Integer applicationId = op.get(ReleaseOperationModel.FOR_ID);
        String log = op.get(ReleaseOperationModel.STEP_LOG);
        if (applicationId != null && log != null) {
            DeployProgress.published(applicationId, log);
        }
    }

    private static void transition(@NonNull Row op, @NonNull String status, @NonNull String line) {
        op.set(ReleaseOperationModel.STATUS, status);
        step(op, line);
    }

    /**
     * Stamp the operation's own outcome once its application's claim is let go
     * ({@link InstanceOperationLock#afterRelease}), timed when the work ended.
     */
    private static void finish(@NonNull Row op, @NonNull String status,
                               @Nullable String failureReason, @NonNull String line) {
        Instant finished = Now.instant();
        InstanceOperationLock.production().afterRelease(op.get(ReleaseOperationModel.FOR_MODEL),
            op.get(ReleaseOperationModel.FOR_ID), () -> settle(op, status, failureReason, line, finished));
    }

    /**
     * Write the terminal stamp while the operation still reads the status this thread left it in; a newer operation
     * that settled it meanwhile ({@link #completePendingDrains}) keeps its own stamp, alert and prune.
     * Package-private for ReleaseStepLogRedactionTest.
     *
     * AIDEV-NOTE: a compare-and-set, so ONE statement on the in-flight status assigning every terminal column, plus
     * the image a successful initial release staged for it; the row mirrors what the statement writes. The step log's
     * stream ends BEFORE that statement ({@link ReleaseStepLog#stageFinal}), so it stores the redactor's last output.
     * The failure reason is redacted HERE, the one write of it ({@link ReleaseStepLog#redactedReason}): every reader
     * (the Deploys tab, the API, the attention list, the alert) shows the stored text.
     */
    static void settle(@NonNull Row op, @NonNull String status, @Nullable String failureReason,
                       @NonNull String line, @NonNull Instant finished) {
        // AIDEV-NOTE: the column is a plain string of the migration's default length; a refusal longer than that (a
        // folder's storage area named in full) is kept to its start, never refused at the settle that must record it.
        String reason = Elision.clipped(ReleaseStepLog.redactedReason(op, failureReason),
            ColumnDefinition.DEFAULT_STRING_LENGTH);
        String inFlight = op.get(ReleaseOperationModel.STATUS);
        op.set(ReleaseOperationModel.STATUS, status);
        op.set(ReleaseOperationModel.FAILURE_REASON, reason);
        op.set(ReleaseOperationModel.FINISHED_AT, finished);
        ReleaseStepLog.stageFinal(op, line, finished);
        QueryBuilder<Row> settled = Models.get(ReleaseOperationModel.class).find()
            .where(ReleaseOperationModel.ID.eq(op.get(ReleaseOperationModel.ID)))
            .and(ReleaseOperationModel.STATUS.eq(inFlight))
            .assign(ReleaseOperationModel.STATUS, status)
            .assign(ReleaseOperationModel.FAILURE_REASON, reason)
            .assign(ReleaseOperationModel.FINISHED_AT, finished)
            .assign(ReleaseOperationModel.STEP_LOG, op.get(ReleaseOperationModel.STEP_LOG));
        Instant started = op.get(ReleaseOperationModel.STARTED_AT);
        if (started != null) {
            int duration = (int) (finished.toEpochMilli() - started.toEpochMilli());
            op.set(ReleaseOperationModel.DURATION_MS, duration);
            settled = settled.assign(ReleaseOperationModel.DURATION_MS, duration);
        }
        if (op.isWritten(ReleaseOperationModel.IMAGE_ID)) {
            settled = settled.assign(ReleaseOperationModel.IMAGE_ID, op.get(ReleaseOperationModel.IMAGE_ID));
        }
        if (op.isWritten(ReleaseOperationModel.FAILURE_WORDS)) {
            settled = settled.assign(ReleaseOperationModel.FAILURE_WORDS, op.get(ReleaseOperationModel.FAILURE_WORDS));
        }
        if (settled.updateAll() == 0) {
            return;
        }
        publish(op);
        if (ReleaseOperationModel.LIFECYCLE.is(status, OperationStatus.FAILED)) {
            alertFailed(op, reason);
        }
        prune(op);
    }

    /**
     * Tells the operator's channels a release or rollback failed: the event their subscription picker offers. The old
     * release keeps serving, so this is news, not an outage; the reason is the operation's own stored one.
     */
    private static void alertFailed(@NonNull Row op, @Nullable String failureReason) {
        Integer ownerId = op.get(ReleaseOperationModel.FOR_ID);
        Row owner = ownerId != null && InstanceModel.MODEL_ID.toString().equals(op.get(ReleaseOperationModel.FOR_MODEL))
            ? Models.get(InstanceModel.class).findById(ownerId) : null;
        String name = owner != null ? owner.get(InstanceModel.NAME) : "#" + ownerId;
        Alerts.trySend(NotificationEvents.DEPLOY_FAILED,
            String.valueOf((Object) op.get(ReleaseOperationModel.FOR_MODEL)) + "#" + ownerId,
            HohenheimMicrocopy.ALERT.of("deploy_failed_subject").withArg("name", name),
            HohenheimMicrocopy.ALERT.of("deploy_failed_body").withArg("name", name)
                .withArg("reason", failureReason == null || failureReason.isBlank() ? "-" : failureReason));
    }

    /** Keep the newest N operations per owning record; older rows go. */
    private static void prune(@NonNull Row op) {
        Models.get(ReleaseOperationModel.class).pruneHistory(op.get(ReleaseOperationModel.FOR_MODEL),
            op.get(ReleaseOperationModel.FOR_ID),
            HohenheimSettings.positiveOrDefault(HohenheimSettings.Releases.HISTORY_PER_RECORD));
    }

    /** Spec equality ignoring the source fingerprint and its marks (an identity, not a spec input). */
    private static boolean specEquals(@NonNull Map<String, Object> left,
                                      @NonNull Map<String, Object> right) {
        Map<String, Object> a = new LinkedHashMap<>(left);
        Map<String, Object> b = new LinkedHashMap<>(right);
        for (String identity : List.of("source_fingerprint", SourceMarks.KEY)) {
            a.remove(identity);
            b.remove(identity);
        }
        return ApplicationReleases.settingsEqual(a, b);
    }

    /**
     * Whether {@code serving} was made of the {@code desired} spec, its files judged as it was made ({@link #filesAsMade}):
     * an older release recorded no file digests, so a spec differing from it only by them is the same spec.
     */
    private static boolean specMadeAs(int applicationId, @NonNull Map<String, Object> desired, @NonNull Row serving) {
        Map<String, Object> made = ApplicationReleases.storedSettings(serving);
        if (specEquals(desired, made)) {
            return true;
        }
        if (!desired.containsKey(ApplicationReleases.FILE_SECRET_DIGESTS) || !filesAsMade(applicationId, serving)) {
            return false;
        }
        Map<String, Object> withoutFiles = new LinkedHashMap<>(desired);
        withoutFiles.remove(ApplicationReleases.FILE_SECRET_DIGESTS);
        return specEquals(withoutFiles, made);
    }
}
