package be.elevenways.hohenheim.server.application;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.database.InstanceDatabaseLinks;
import be.elevenways.hohenheim.server.docker.ReleaseKind;
import be.elevenways.hohenheim.server.host.HostAdmission;
import be.elevenways.hohenheim.server.instance.InstanceCapacity;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceQuota;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.server.instance.RemoteFolders;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * The one admission of a release, asked before the release engine stops, copies, builds or runs anything: every
 * refusal its candidate would meet that stands on facts known before the first step, each said twice, in the
 * operator's words and in words that name no server.
 *
 * AIDEV-NOTE: found on Gobelijn, 2026-12-17 04:18 (RL19 of AP26): a release stopped the serving release of an app with
 * exclusive folders, copied them and ran the new program's migrations against the live database, and only then its
 * candidate's start was refused because the server takes no tenant apps, a fact that stood before the first line.
 * Each check here CALLS the gate the later step calls (the candidate's create books its charges, its deploy asks
 * InstanceService.deployWorkloadNow's gates), never a copy of it, on the candidate as it will be made. Those later
 * gates stay where they are: facts can change between this answer and that start.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class ReleaseAdmission {

    private ReleaseAdmission() {
    }

    /**
     * A refusal of the admission.
     *
     * @param refusal the refusal in the operator's words, which the operation records
     * @param shared  the same refusal in words that name no server, for a reader who may not see it
     */
    record Refused(@NonNull RuntimeException refusal, @NonNull Microcopy shared) {

        /** @return what the caller is told: the shared words on a tenant's own request, else the operator's */
        @NonNull RuntimeException told() {
            return TenantWrites.isTenantOriginated() ? Violations.ofForm(this.shared) : this.refusal;
        }

        /** @return the shared words as stored on the operation, null when they do not serialize on one line */
        @Nullable String storedShared() {
            return StoredRefusalWords.line(this.shared);
        }
    }

    /** One check: its question, and the words naming no server that its refusal is shared in. */
    private record Check(@NonNull Runnable asked, @NonNull Function<RuntimeException, Microcopy> shared) {
    }

    /**
     * Asks every check a candidate of this application would meet on {@code serverId}, the first refusal answering.
     * Called inside the application's release scope, which is the owner its candidate is charged to.
     *
     * @param serving  the release the candidate replaces, whose memory booking it takes over; null for a first one
     * @param settings the settings the candidate is made with, which its memory is read from
     * @return the first refusal, null when the release is admitted
     */
    static @Nullable Refused refusalOf(int applicationId, int serverId, @Nullable Row serving,
                                       @NonNull Map<String, Object> settings) {
        Row application = Models.get(InstanceModel.class).findById(applicationId);
        String app = application == null ? String.valueOf(applicationId) : InstanceModel.nameOf(application);
        InstanceKindHandler release = Objects.requireNonNull(InstanceKinds.getHandler(ReleaseKind.ID.toString()),
            "the release kind");
        int footprint = InstanceCapacity.footprintMbOf(release, settings);
        int maximum = InstanceCapacity.maximumMbOf(release, settings);
        long handedBack = serving == null ? 0 : InstanceCapacity.bookedMbOf(serving);
        String bucket = InstanceQuota.creationBucket();
        List<Check> checks = List.of(
            // A device of its server the app holds and the server no longer has.
            new Check(() -> InstanceDevices.requirePresent(applicationId),
                refused -> HohenheimMicrocopy.VIOLATIONS.of("release_refused_device").withArg("app", app)),
            // Every attached database ready: its own words name the app's database and no server.
            new Check(() -> InstanceDatabaseLinks.requireReady(applicationId), ReleaseAdmission::ownWords),
            // Every kept folder on storage that takes the copy a swap makes before it changes anything; a first
            // release replaces nothing and copies nothing.
            new Check(() -> {
                if (serving != null) {
                    InstanceVolumes.requireInstantSnapshots(applicationId, HostModel.nameOf(serverId));
                }
            }, refused -> HohenheimMicrocopy.VIOLATIONS.of("release_refused_snapshots").withArg("app", app)),
            // The server's placement gate, for an app a tenant owns, as the candidate's deploy asks it.
            new Check(() -> requirePlacement(applicationId, serverId, release, bucket),
                refused -> HostAdmission.TENANT_WORDS),
            // Room on the server for the candidate, the serving release's booking handed back as the swap does.
            new Check(() -> requireRoom(serverId, footprint, handedBack),
                refused -> HohenheimMicrocopy.VIOLATIONS.of("release_refused_memory").withArg("app", app)
                    .withArg("needed", ByteUnit.MEGABYTE.bytes(footprint))),
            // The owner's own budgets the candidate's create charges: its words are about the owner's limits.
            new Check(() -> InstanceQuota.requireRoomFor(bucket, maximum), ReleaseAdmission::ownWords),
            // Every folder it mounts there now, last: a folder on another machine is read on its server.
            new Check(() -> RemoteFolders.requireThere(applicationId),
                refused -> HohenheimMicrocopy.VIOLATIONS.of("release_refused_folder_away").withArg("app", app)));
        for (Check check : checks) {
            try {
                check.asked().run();
            } catch (RuntimeException refused) {
                return new Refused(refused, check.shared().apply(refused));
            }
        }
        return null;
    }

    /**
     * The placement gate the candidate's deploy asks ({@link OwnedInstances#isPlacementGated}): the candidate is
     * generated for the application, so it is gated exactly when the application answers to a tenant.
     */
    private static void requirePlacement(int applicationId, int serverId, @NonNull InstanceKindHandler release,
                                         @NonNull String bucket) {
        Row candidate = Models.get(InstanceModel.class).createEmptyRow();
        candidate.set(InstanceModel.KIND, ReleaseKind.ID.toString());
        candidate.set(InstanceModel.HOST_ID, serverId);
        candidate.set(InstanceModel.GENERATED_FOR_MODEL, InstanceModel.MODEL_ID.toString());
        candidate.set(InstanceModel.GENERATED_FOR_ID, applicationId);
        if (!OwnedInstances.isPlacementGated(release, candidate)) {
            return;
        }
        Violations refused = HostAdmission.placementRefusalAsOperatorReadsIt(serverId, release.isolation(), bucket);
        if (refused != null) {
            throw refused;
        }
    }

    /** The host's booking rule ({@link InstanceCapacity#roomRefusal}) with the serving release's booking handed back. */
    private static void requireRoom(int serverId, int footprintMb, long handedBackMb) {
        Microcopy full = InstanceCapacity.withPendingRelease(serverId, handedBackMb,
            () -> InstanceCapacity.roomRefusal(serverId, footprintMb));
        if (full != null) {
            throw Violations.ofForm(full);
        }
    }

    /** @return a refusal's own words, for a check whose words name no server; the withheld sentence without words */
    private static @NonNull Microcopy ownWords(@NonNull RuntimeException refused) {
        Microcopy words = StoredRefusalWords.wordsOf(refused);
        return words != null ? words : HohenheimMicrocopy.DELEGATED.of("failure_withheld");
    }
}
