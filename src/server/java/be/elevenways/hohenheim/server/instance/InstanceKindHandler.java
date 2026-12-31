package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.app.PutOnlineReach;
import be.elevenways.hohenheim.instance.DeviceHolder;
import be.elevenways.hohenheim.instance.DeviceType;
import be.elevenways.hohenheim.instance.InstanceKindInfo;
import be.elevenways.hohenheim.instance.NamedVolumeSettings;
import be.elevenways.hohenheim.instance.WorkloadIsolation;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.game.GamePackage;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.host.StorageNeed;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.ServerProgram;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.protoblast.common.annotation.BlastDiscoverable;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.SpecFeature;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.PortPublication;
import be.elevenways.hohenheim.source.GitSourceSchema;

import java.io.IOException;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Server-side half of an instance kind: builds the driver and the driver-facing spec
 * for records of this kind. Implementations are discovered at compile time and
 * register themselves via {@code typeId()} -- adding a kind ships one class,
 * registered nowhere manually (the UpstreamKindHandler shape).
 */
@BlastDiscoverable(registrar = "be.elevenways.hohenheim.server.instance.InstanceKinds#register")
public interface InstanceKindHandler extends InstanceKindInfo {

    /**
     * The driver for this kind on the named host (THE canonical server name,
     * {@code HostModel.nameOf(canonicalHostId(...))} -- never a re-spelling).
     */
    @NonNull InstanceRuntime runtimeFor(@NonNull String serverName);

    /**
     * The driver-facing spec of one record: handle, image, env, volumes, port, limits
     * and the owner labels the driver MUST stamp at create.
     */
    @NonNull InstanceSpec specFor(int instanceId, @NonNull Map<String, Object> settings);

    /**
     * The spec a stored record's daemon side is reached by, its record in the trash too. By default {@link #specFor}
     * whole; a kind whose spec reads what a record in the trash no longer has answers with less, always with its
     * handle, its owner labels and the named volumes it mounts.
     */
    default @NonNull InstanceSpec storedSpecFor(int instanceId, @NonNull Map<String, Object> settings) {
        return specFor(instanceId, settings);
    }

    /**
     * Whether records of this kind carry tenant-authored workloads. Tenant-authored
     * kinds place only on an ADMITTED host (HostAdmission.requireInstancePlacement);
     * an operator-authored kind (ReleaseKind, writable only through the site
     * tier's system scope) predates host admission and deliberately skips that gate --
     * the same declared difference as its SHARED_BRIDGE network posture.
     */
    default boolean tenantAuthored() {
        return true;
    }

    /**
     * The boundary this kind's workloads put between the guest and the host kernel -- the
     * SECOND axis of a workload's declaration, paired against the host's posture by
     * {@code HostAdmission.requirePostureSatisfies}.
     *
     * AIDEV-NOTE: it lives HERE, beside {@link #tenantAuthored()}, and not on the common
     * {@code InstanceKindInfo}: the two together are one declaration of what a kind's
     * workloads are, and the only consumer is the server-side placement gate.
     * {@code InstanceKindInfo} is the admin-UI metadata face (label, icon, description);
     * isolation is a placement FACT, not a selector decoration.
     *
     * AIDEV-NOTE: the default is the WEAKEST boundary on purpose. A kind that forgets to
     * declare is treated as sharing the kernel, so forgetting narrows placement instead of
     * silently promising a hypervisor that is not there.
     */
    default @NonNull WorkloadIsolation isolation() {
        return WorkloadIsolation.SHARED_KERNEL;
    }

    /**
     * Whether a record of this kind owns NO container of its own: its lifecycle verbs
     * converge a generated RELEASE instead.
     *
     * AIDEV-NOTE: this is the seam that lets every existing power surface -- the CMS row
     * action, the automation API, a schedule chain -- deploy an application without knowing
     * an application exists. {@code InstanceService} asks the KIND rather than switching on
     * a name, so a second release-managed kind is one method override and no edits here.
     *
     * @return false for every kind whose record IS a workload
     */
    default boolean releaseManaged() {
        return false;
    }

    /**
     * Whether an app of this kind runs nothing at all: it is its folders and its record ({@code NothingRuntime}), so
     * no surface offers what only a workload has, and it takes no memory.
     */
    default boolean runsNothing() {
        return false;
    }

    /**
     * What the page of an app says of it after its kind and its server, where that is more than its state ("Not
     * connected yet"); asked for one app's own page, never for a list.
     *
     * @return null for nothing
     */
    default @Nullable Microcopy leadNote(@NonNull Row instance) {
        return null;
    }

    /**
     * How a record of this kind deploys the git source its settings carry; a release-managed kind builds a release,
     * any other carries none unless it says so.
     */
    default @NonNull GitSourceLane gitSourceLane() {
        return releaseManaged() ? GitSourceLane.RELEASE : GitSourceLane.NONE;
    }

    /**
     * Release settings this kind fixes over whatever its record stores (a builder, a port, a health path), read by
     * the release engine and the deploy lane alike; empty for a kind that fixes none.
     */
    default @NonNull Map<String, Object> releaseSettings() {
        return Map.of();
    }

    /**
     * Whether deploying THIS record builds and ships a source of its own (a workspace that names a repository), so
     * its deploy is a code deploy with a history, not a plain start.
     *
     * @return false for every kind whose records never build their own source
     */
    default boolean deploysSource(@NonNull Row instance) {
        return false;
    }

    /**
     * Whether records of this kind may ONLY be written by the owning product tier, inside
     * its {@code GeneratedRows} system scope. A generated-only kind cannot be created,
     * edited or re-kinded from the standalone instance form or API at all, which is what
     * keeps the admin instance surface from becoming a second authority over a site's
     * release container or a managed database's engine.
     *
     * AIDEV-NOTE: this is a DECLARATION on the kind, not an if-chain in the write hook.
     * The hook that enforces it ({@code OwnedInstances.install}) names no kind, so a new
     * owned kind is one line here and is protected from the moment it registers -- the
     * previous shape hard-coded {@code release} in the hook and would have needed
     * editing for every tier the lowering reaches.
     */
    default boolean generatedOnly() {
        return false;
    }

    /**
     * Whether a record of this kind is an app: something Hohenheim keeps running for the operator, listed and counted
     * as one. THE fact the Apps list, the dashboard's Apps tile and the sidebar badge read
     * ({@link InstanceKinds#isApp}).
     *
     * AIDEV-NOTE: a kind only another record makes is managed through that record and is no app (a managed
     * database's container, an application's release), except where the record that makes it is a way of putting
     * apps online together: each service of a stack is an app (board FO137, "Stack: each of them is an app").
     * AIDEV-TODO: the assistant's {@code list kind=app} still lists every instance but releases: a kind narrowing the
     * instance source by this fact loses the source's named base, so a linked server's held rows fail closed (zenit
     * RowScope.NamedBase); it waits on a zenit core way to name a kind's base.
     */
    default boolean isApp() {
        return !this.generatedOnly();
    }

    /**
     * What an app of this kind is made from when no template made it, the quiet fact of the Apps list's Made from
     * column (board FO137); the kind's own name unless the kind says more.
     *
     * @param settings the app's stored settings
     */
    default @NonNull Microcopy madeFrom(@NonNull Map<String, Object> settings) {
        return this.getLabel();
    }

    /** @return the quiet word beside what an app of this kind is made from ("Docker"), null for none */
    default @Nullable Microcopy madeFromNote() {
        return null;
    }

    /**
     * What a list of apps of this kind alone shows of each beside what every app has (a computer's last backup), in
     * order; every other list draws none of it.
     */
    default @NonNull List<KindListFact> listFacts() {
        return List.of();
    }

    /**
     * The values of the {@link #listFacts} of a whole list, read at once however many apps it has.
     *
     * @return per app of this kind its values by the fact's name; one it does not know is left out, never zero
     */
    default @NonNull Map<Integer, Map<String, Object>> listValues(@NonNull Collection<Integer> apps) {
        return Map.of();
    }

    /**
     * What a read of an app that runs nothing ({@link #runsNothing}) says of it in place of what a read says of a
     * workload: its files, its stop and its own backups are no facts of such an app.
     */
    default @NonNull List<RecordReadLines.Line> readLines(@NonNull Row app, @NonNull AccessContext access) {
        return List.of();
    }

    /**
     * @return what an app that builds its own code is made from: its repository ("Code, ledger/api"), else "Your
     *         code"
     */
    static @NonNull Microcopy madeFromCode(@NonNull Map<String, Object> settings) {
        String repository = RawValues.trimmed(settings.get(GitSourceSchema.REPOSITORY));
        if (repository.isEmpty()) {
            repository = RawValues.trimmed(settings.get(GitSourceSchema.REPOSITORY_URL));
        }
        return repository.isEmpty() ? HohenheimMicrocopy.APP_LIST.of("made_from_own_code")
            : HohenheimMicrocopy.APP_LIST.of("made_from_code").withArg("repository", repository);
    }

    /**
     * The host runtimes ({@code HostModel.RUNTIME_*}) records of this kind can run on.
     * Placement only offers matching hosts, and a mismatched deploy refuses at client
     * construction -- a Docker-only kind can never land on an Incus daemon or vice versa.
     *
     * AIDEV-NOTE: a SET since the workspace kind landed, which
     * runs on both runtimes at the operator's choice. The dependent host picker derives its
     * rules from this same declaration, so adding a runtime to a kind stays ONE edit -- the
     * reason it is a declaration here and not a table in the picker.
     */
    default @NonNull Set<String> supportedRuntimes() {
        return Set.of(HostModel.RUNTIME_DOCKER);
    }

    /**
     * The driver class records of this kind run through on a host of {@code hostRuntime}: what the optional lanes a
     * record surface offers ({@code WorkloadLane}) are derived from, without building a daemon client.
     *
     * AIDEV-NOTE: every kind today runs the Docker driver on a Docker host and the Incus driver on an Incus host,
     * which is what this default declares; {@link #runtimeFor} must build an instance of exactly this class, and
     * {@code MachineRecordPageJourneyTest} holds the two to each other for every registered kind.
     *
     * @return null for a runtime this kind does not support, or one this declaration does not know (fail closed: no
     *         lane is offered)
     */
    default @Nullable Class<? extends InstanceRuntime> driverOn(@NonNull String hostRuntime) {
        if (!this.supportedRuntimes().contains(hostRuntime)) {
            return null;
        }
        return switch (hostRuntime) {
            case HostModel.RUNTIME_DOCKER -> DockerInstanceRuntime.class;
            case HostModel.RUNTIME_INCUS -> IncusInstanceRuntime.class;
            default -> null;
        };
    }

    /**
     * Whether a record of this kind can be given {@code feature} on at least one runtime it runs on: what a write
     * judges a declared feature by before any host is asked. A driver this does not know delivers nothing.
     */
    default boolean deliversAnywhere(@NonNull SpecFeature feature) {
        for (String runtime : this.supportedRuntimes()) {
            Class<? extends InstanceRuntime> driver = this.driverOn(runtime);
            Set<SpecFeature> delivered = driver == DockerInstanceRuntime.class ? DockerInstanceRuntime.FEATURES
                : driver == IncusInstanceRuntime.class ? IncusInstanceRuntime.FEATURES : Set.of();
            if (delivered.contains(feature)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether this kind's driver can attach and detach devices -- the DECLARED twin of
     * the runtime's {@code DeviceAttachSupport} interface, for surfaces that must know
     * before a daemon exists to ask.
     *
     * AIDEV-NOTE: a declaration rather than an {@code instanceof} because the only way to
     * ask the runtime is {@link #runtimeFor}, which BUILDS a daemon client for a named
     * host -- an unreachable or not-yet-chosen host would then decide whether a tab
     * renders. The enforcement stays where it was ({@code InstanceDevices.requireSupport}
     * refuses {@code devices_unsupported} on the real runtime); this exists so a surface
     * can hide what a kind can only ever refuse. The two agreeing is what
     * {@code InstanceDeviceSurfaceTest} asserts on the Docker tier: tab absent AND the
     * write refused, one journey.
     *
     * AIDEV-NOTE: the default is FALSE, matching the {@code isolation()} stance -- a kind
     * that forgets to declare hides an affordance rather than offering one its driver
     * cannot honour.
     */
    default boolean supportsDevices() {
        return false;
    }

    /**
     * What kind of app this kind is to a device of its server, or null for one given none; what it holds of each kind
     * of device is the fact {@link DeviceType#holding}, and the Devices tab shows wherever this is not null.
     *
     * AIDEV-NOTE: default null, the {@link #supportsDevices()} stance: a kind that forgets to declare is given nothing.
     */
    default @Nullable DeviceHolder deviceHolder() {
        return null;
    }

    /**
     * Whether this kind's workloads can boot attached install media (an ISO as a
     * CD-ROM device) -- the declared twin of the driver's own VM-only refusal in
     * {@code ensureCdrom}, for surfaces that must know before a daemon exists to ask
     * (the {@link #supportsDevices()} stance, same reasons, same default).
     */
    default boolean supportsInstallMedia() {
        return false;
    }

    /**
     * Whether a STOPPED workload of this kind can be published as a prepared image
     * (template capture) -- the declared twin of the runtime's
     * {@code ImagePublishSupport}, for the row action that must know before a daemon
     * exists to ask (the {@link #supportsDevices()} stance, same default).
     */
    default boolean supportsTemplateCapture() {
        return false;
    }

    /**
     * Whether these settings declare a workload that needs NO image reference at all
     * (the {@code install_media} origin: an empty VM an operator installs from an
     * attached ISO). The resolve path's blank-image refusal steps aside exactly here
     * and nowhere else.
     *
     * AIDEV-NOTE: default FALSE for the same reason as {@link #supportsDevices()} -- a
     * kind that forgets to declare keeps the refusal, it never silently accepts an
     * imageless record.
     */
    default boolean allowsBlankImage(@NonNull Map<String, Object> settings) {
        return false;
    }

    /**
     * The memory (MB) a record of these settings is ADMITTED AS when they declare no
     * {@code memory_limit_mb} -- the host-capacity denominator, and the cgroup/VM cap the
     * driver then actually applies.
     *
     * AIDEV-NOTE: deliberately abstract, with no interface default. A kind that inherited
     * a footprint would be charged a number nobody chose, and the whole point of this
     * declaration is that the capacity gate can never have a zero denominator. Declaring
     * it is one line; forgetting it is a compile error.
     *
     * AIDEV-NOTE: the default IS the cap and the booking of an app that states no amounts. The
     * booking is only honest because {@code ResourceLimits.fromSettings(settings, defaultFootprintMb(settings))}
     * hands the daemon the declared maximum (this default when none) and the ledger books the declared
     * reservation (the maximum when none), so a workload grows past its booking only up to a cap an
     * operator chose. A kind that charged one default and capped another would make the gate decoration again.
     *
     * AIDEV-NOTE: the SETTINGS are the argument because a kind can handle several
     * workload SHAPES (DatabaseContainerKind handles all four engines, whose real
     * startup peaks differ by 250 MiB). A no-argument signature forced such a kind to
     * answer one flat number for every shape, and because a kind's default was both its charge
     * and its cap, that flat number became a cgroup ceiling BELOW some engines' measured startup
     * peak -- mysql and
     * mongo spent their whole init pinned against it and were OOM-killed under parallel
     * load. An implementation that has one shape simply ignores the argument.
     *
     * @implSpec must NEVER throw -- {@code InstanceCapacity} calls it from a write hook,
     *           so an unrecognised settings shape returns the kind's LARGEST footprint
     *           (over-booking is the safe direction), not a violation
     */
    int defaultFootprintMb(@NonNull Map<String, Object> settings);

    /**
     * Work this kind must do on the HOST before its container is created, its image aside ({@link #prepareImage}):
     * materialize the volume directories the spec binds, apply ownership.
     *
     * AIDEV-NOTE: this is the seam between {@code resolve} (pure: it derives a spec and
     * touches no host) and {@code create}. It exists because a bind mount whose source
     * directory does not exist yet is not an error on any daemon -- Docker creates it,
     * root-owned, and the workspace then cannot write its own home while every surface
     * reports a successful deploy. Doing it inside {@code specFor} instead was measured
     * and rejected: specFor runs on every status read, so a subvolume create and a quota
     * call would ride every page render.
     *
     * @return volume name to container path of each folder never filled from the image, which the deploy funnel gives
     *     its first use once ({@code InstanceService.prepareHost}); empty for a kind whose folders take no image files
     * @throws Violations naming what the host could not deliver
     */
    default @NonNull Map<String, String> prepareForDeploy(int instanceId, @NonNull String serverName,
                                                          @NonNull Map<String, Object> settings) {
        return Map.of();
    }

    /**
     * Makes the image this kind's container is created from present on the host where Hohenheim builds it there itself;
     * nothing for a kind whose image its create pulls. A container made again from the image it has never asks this.
     *
     * @param said hears what is being built, then what was; nothing when the host holds it
     * @return whether Hohenheim builds this image, which the host then holds; false for one its runtime fetches
     * @throws Violations when the image could not be built
     */
    default boolean prepareImage(int instanceId, @NonNull String serverName, @NonNull Map<String, Object> settings,
                                 @NonNull Consumer<Microcopy> said) {
        return false;
    }

    /**
     * The host uid this kind's workload writes its host-directory volumes as on {@code serverName}, or null when the
     * kind keeps whatever owners the files carry; a restore or migration gives the carried files to it.
     */
    default @Nullable Integer volumeOwnerUid(int instanceId, @NonNull String serverName) {
        return null;
    }

    /**
     * Whether records of this kind mount declared {@code instance_volumes} rows -- the
     * ONE fact behind three surfaces: the Volumes tab renders on it, the dependent host
     * picker narrows to quota-capable backends on it, and the default
     * {@link #requirePlaceableOn} enforces that same backend requirement on it (the
     * {@link #supportsDevices()} stance: a kind that forgets to declare hides an
     * affordance rather than offering one its driver ignores).
     */
    default boolean supportsVolumes() {
        return false;
    }

    /**
     * Whether a folder this kind's workload mounts read only stays read only whatever root inside it does, the fact a
     * shared folder's read-only use rests on (SharedFolders).
     *
     * AIDEV-NOTE: false unless a kind declares it, so a kind that forgets is never given a read-only use it could
     * undo. Measured on daystrom 2026-12-06 (Incus 7.3): root in a PRIVILEGED system container remounts an Incus
     * {@code readonly=true} disk writable and writes, also when its source is a read-only bind on the server; root in
     * an unprivileged one is refused the remount; a virtual machine's root remounts its virtiofs share writable and is
     * still refused every write (the server side of the share is read only).
     */
    default boolean keepsMountsReadOnly(@NonNull Map<String, Object> settings) {
        return false;
    }

    /**
     * Whether what this kind's workload writes into a mounted folder carries, on the server, the numbers it runs as
     * inside, the fact a writing use of a folder on another machine that stores the writer's numbers (NFS by address)
     * rests on (SharedFolders).
     *
     * AIDEV-NOTE: false unless a kind declares it. Measured on daystrom 2026-12-06 (Incus 7.3, NFS 4.2): a privileged
     * system container's user 1000 writes as 1000 on the other machine; an unprivileged one's writes as 1001000 there
     * (its numbers are shifted) and sees the folder's files as 65534. A Docker container shifts nothing here
     * (HostPreflight.usernsCheck). A virtual machine's share was not measured, so it declares nothing.
     */
    default boolean writesAsServerNumbers(@NonNull Map<String, Object> settings) {
        return false;
    }

    /**
     * How a running app of this kind is held still for the instant its folders are snapshotted (a backup, a
     * snapshot): its game package's say, else its own setting's ({@link BackupWhileRunning}), else stopped for the
     * instant and started again.
     *
     * @param instance the app itself, never the release serving it: its kind's settings are read
     * @param declared the app's game package ({@link GamePackages#of}), null for none
     */
    default @NonNull SnapshotPause snapshotPause(@NonNull Row instance, @Nullable GamePackage declared) {
        return SnapshotPause.declaredBy(declared == null ? null : declared.snapshot(),
            BackupWhileRunning.chosenFor(instance));
    }

    /**
     * Whether this kind's volumes are overwritten in place (no copy-on-write) whatever their declaration says: a
     * kind whose workload rewrites its files in place (a database's) states it once for all its volumes.
     */
    default boolean volumesOverwrittenInPlace() {
        return false;
    }

    /**
     * What this kind's folders ask of the storage area a new one is placed on (StorageAreas.place): a database's
     * synchronous writes, every other kind's instant snapshots.
     */
    default @NonNull StorageNeed storageNeed() {
        return StorageNeed.SNAPSHOTS;
    }

    /**
     * What an install an older Hohenheim deployed may hold of this kind in Docker named volumes, which decides whether
     * a move carries them ({@code ContainerVolumeMoves}).
     *
     * AIDEV-NOTE: declared by EVERY kind (no default), so a new kind cannot forget it; the named-volume drift step
     * (InstanceKindNamedVolumesDriftTest) holds each declaration to what the kind does. Since 2026-12-02 (R14 U4): no
     * kind may mount a new empty folder over data an older deploy left in a named volume.
     */
    enum NamedVolumes {

        /**
         * An older deploy mounted named volumes that this build mounts as Hohenheim folders: the one move carries them
         * ({@link #namedVolumesToMove} names them), its deploy is refused naming the move until it ran, and its read
         * says it moves first.
         */
        MOVED,

        /**
         * Mounts Docker named volumes by design and keeps doing so (a stack service: compose-shaped, its volumes
         * scoped to its stack's name so they outlive every container, docs/architecture-stacks.md): nothing moves, and
         * its read says nothing of it.
         */
        KEPT,

        /** No older Hohenheim's deploy mounted a named volume for it: its data was a folder, or a disk of its own. */
        NONE
    }

    /** @return what an older Hohenheim's deploy of this kind may have left in Docker named volumes */
    @NonNull NamedVolumes namedVolumes();

    /**
     * One Docker named volume an older deploy of a folder-mounting kind made, that its move has not carried onto its
     * Hohenheim folder yet.
     *
     * @param daemonName    the volume's name on the daemon
     * @param containerPath where the workload mounts it
     */
    record NamedVolume(@NonNull String daemonName, @NonNull String containerPath) {
    }

    /**
     * The named volumes an older deploy of this folder-mounting kind made that no move has carried yet
     * ({@code ContainerVolumeMoves}): what the move reads, a deploy is refused for and a delete with data removes.
     *
     * AIDEV-NOTE: the default reads the settings' {@code volumes} key, named {@code <handle>-vol-<name>} on the daemon:
     * the plain container's old shape, and only for a kind whose named volumes move ({@link NamedVolumes#MOVED}): a
     * stack service's own {@code volumes} key names volumes it keeps. A kind that kept its named volume elsewhere (a
     * database container's {@code data_volume}) says it here, the one derivation of its old names.
     *
     * @return volume name to its named volume, in declaration order; empty for a kind that mounts no folders
     */
    default @NonNull Map<String, NamedVolume> namedVolumesToMove(int instanceId, @NonNull Map<String, ?> settings) {
        Map<String, NamedVolume> named = new LinkedHashMap<>();
        boolean moves = switch (this.namedVolumes()) {
            case MOVED -> this.supportsVolumes();
            case KEPT, NONE -> false;
        };
        if (!moves) {
            return named;
        }
        String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, instanceId);
        NamedVolumeSettings.of(settings).forEach((name, path) ->
            named.put(name, new NamedVolume(handle + "-vol-" + name, path)));
        return named;
    }

    /** @return a copy of the settings without what {@link #namedVolumesToMove} reads, the given map unchanged */
    default @NonNull Map<String, Object> withoutNamedVolumes(@NonNull Map<String, ?> settings) {
        return NamedVolumeSettings.without(settings);
    }

    /**
     * Why a record of this kind can be given no Hohenheim folder, said before one is offered (a virtual machine whose
     * guest runs no agent never mounts one).
     *
     * @return the refusal in the reader's words, null when it can be given folders
     */
    default @Nullable Microcopy foldersRefusal(@NonNull Row instance) {
        return null;
    }

    /**
     * Whether a record of this kind keeps a disk of its own beside its folders (an Incus machine's root disk in the
     * daemon's pool), which its Volumes tab names as one line: no folder, kept and removed with the machine.
     */
    default boolean keepsOwnDisk() {
        return false;
    }

    /**
     * Whether the guest's own root is a folder of its pool rather than a disk of its own: on a btrfs pool its size is
     * a quota group limit, and {@code df} inside the guest shows the pool's room, not that limit (IncusPools).
     */
    default boolean rootIsPoolFolder() {
        return false;
    }

    /**
     * Refuses a host without a quota-capable volume root for a record that declares a folder: the placement rule of a
     * kind whose records mount folders only when they declare one.
     *
     * @param declaresVolumes whether the workload, or the template it is made from, declares a host volume
     */
    static void requireFolderStorageWhenDeclared(@NonNull String serverName, @NonNull Microcopy kind,
                                                 boolean declaresVolumes) {
        if (declaresVolumes) {
            VolumeBackends.requireQuotaCapableHost(serverName, kind);
        }
    }

    /**
     * Whether records of this kind run inside a runtime image ("yolk",
     * {@code InstanceModel.RUNTIME_IMAGE_ID}); the runtime-image picker only resolves
     * for kinds that declare it, because every other kind's deploy never reads the
     * column and a choice it ignores is worse than no choice.
     */
    default boolean usesRuntimeImage() {
        return false;
    }

    /**
     * Whether a record of this kind CANNOT be deployed without one, as opposed to merely
     * being offered the pick.
     *
     * AIDEV-NOTE: a second fact and not a rename, because the two answers genuinely
     * differ: an application MAY name a runtime image as its build base and deploys fine
     * without one, while a workspace has nothing to run inside. Only the requiring kinds
     * are refused at the WRITE (InstanceDeclarations); the deploy-time
     * {@code RuntimeImages.requireFor} stays the late half. Declaring this true without
     * {@link #usesRuntimeImage()} would demand a column the form never offers.
     */
    default boolean requiresRuntimeImage() {
        return false;
    }

    /**
     * Whether a site's {@code instance} upstream can serve records of this kind (their
     * serving container publishes a loopback port the routing tier can resolve). Drives
     * the site form's dependent instance pick and the Expose action's visibility --
     * the declared twin of {@code ApplicationUpstreams.resolve}, which still answers an
     * honest 503 for a record that publishes nothing.
     */
    default boolean supportsSiteUpstream() {
        return false;
    }

    /**
     * The TCP port a workload of this kind answers its web interface on inside itself: what a site reaches on its
     * address in a network of one's own that is its connection, where no port of it is published.
     *
     * @return the port, null when these settings declare none or the kind has no such port
     */
    default @Nullable Integer appPort(@NonNull Map<String, Object> settings) {
        return null;
    }

    /**
     * How a workload of this kind with these settings is reached from outside, the steps "Put something online" asks;
     * a kind a site serves is a website and any other a machine, unless the kind answers from its settings.
     */
    default @NonNull PutOnlineReach reachOf(@NonNull Map<String, Object> settings) {
        return supportsSiteUpstream() ? PutOnlineReach.WEBSITE : PutOnlineReach.NONE;
    }

    /**
     * The ways a workload of this kind is put online from its own settings, each a card of "Put something online";
     * the first is the kind's own card. A kind offers how its empty settings are reached unless it answers more.
     */
    default @NonNull List<PutOnlineReach> putOnlineReaches() {
        return List.of(reachOf(Map.of()));
    }

    /**
     * The settings this kind publishes its ports through (one port's shape, the named published ports): a flow whose
     * Ports step publishes the ports owns them, so its settings step asks none of them again.
     */
    default @NonNull List<String> portSettings() {
        return List.of();
    }

    /**
     * What of {@code settings} this kind publishes as ports, compared before and after a save: a change on a running
     * workload is applied to it ({@code InstanceResize.Apply.PORTS}); null for a kind publishing none.
     *
     * AIDEV-NOTE: the ports as the kind reads them, never the stored text: a form save posts an empty map where a
     * record saved before the field existed holds no key, and that moves nothing.
     */
    default @Nullable Object publishedPorts(@NonNull Map<String, Object> settings) {
        if (!portSettings().contains(PublishedPort.FIELD)) {
            return null;
        }
        try {
            return PublishedPort.of(settings);
        } catch (Violations unspelled) {
            return settings.get(PublishedPort.FIELD);
        }
    }

    /**
     * What of {@code settings} a RUNNING workload of this kind takes only by a restart, as the kind reads it.
     *
     * AIDEV-NOTE: a save whose answer differs from the stored row's restarts a live workload ({@link InstanceResize}),
     * so the setting never waits on a restart nobody knows is owed; their help says so. It is the setting's MEANING
     * (an absent key and its default, a MAC in another case are one value), so a save that changes nothing about the
     * guest never restarts it. Null: nothing of this kind's needs a restart.
     */
    default @Nullable Object restartBound(@NonNull Map<String, Object> settings) {
        return null;
    }

    /**
     * A program a setting of this kind runs on the workload's server, and what cannot happen without it.
     *
     * @param consequence the words after "so" when it is missing: "this machine cannot have a TPM"
     */
    record ProgramNeed(@NonNull ServerProgram program, @NonNull Microcopy consequence) {
    }

    /** @return the programs {@code settings} make the server run for this workload; none by default */
    default @NonNull List<ProgramNeed> programsNeeded(@NonNull Map<String, Object> settings) {
        return List.of();
    }

    /**
     * Refuse a server whose shell says a program the settings need is not installed; a server whose shell does not
     * answer refuses nothing here, and its deploy fails its own way.
     *
     * @throws Violations in the words of a missing program ({@link ServerPrograms#missingWords})
     */
    static void requireProgramsOn(@NonNull String serverName, @NonNull List<ProgramNeed> needs) {
        if (needs.isEmpty()) {
            return;
        }
        Row server = Models.get(HostModel.class).findByName(serverName);
        if (server == null) {
            return;
        }
        HostShell shell = HostShell.forHost(server);
        for (ProgramNeed need : needs) {
            if (ServerPrograms.missing(shell, need.program())) {
                throw Violations.ofForm(ServerPrograms.missingWords(need.program(), ServerPrograms.nameOf(server),
                    need.consequence()));
            }
        }
    }

    /**
     * Refuse a candidate host this kind's DEPLOY would refuse anyway, whatever arrives on it (a new workload or one
     * imported whole), before placement can choose it; what only building from an image needs is
     * {@link #requireImageOn}.
     *
     * AIDEV-NOTE: this exists so the eligible set and the deploy path answer to ONE
     * authority. It must never re-state a rule -- an implementation calls the same code
     * the driver calls, because a second copy of a refusal is the drift defect this seam removes.
     * Implementations must stay CHEAP on the common path.
     *
     * The DEFAULT enforces the volume-backend consequence of {@link #supportsVolumes()}:
     * a volume-mounting kind only places on a host whose data root can quota, so the
     * declaration and its placement refusal cannot drift apart. A kind whose records mount
     * volumes only when they declare one (the plain container) asks {@code declaresVolumes}.
     *
     * @param declaresVolumes whether the workload, or the template it is made from, declares a host volume
     * @throws Violations naming the reason this host cannot run these settings
     */
    default void requirePlaceableOn(@NonNull String serverName,
                                    @NonNull Map<String, Object> settings, boolean declaresVolumes) {
        if (this.supportsVolumes()) {
            VolumeBackends.requireQuotaCapableHost(serverName, this.getLabel());
        }
    }

    /**
     * Refuse a candidate host that cannot BUILD a new workload of these settings from its image (a prepared alias
     * that is not published there), the half of placeability a workload that arrives whole never asks.
     *
     * AIDEV-NOTE: split from {@link #requirePlaceableOn} because a restore and a migration import the whole instance:
     * asking them for the image made a restore's automatic host pick refuse every host without it. The same rule as
     * {@link #requirePlaceableOn}: call the driver's own check, never a copy of it.
     *
     * @throws Violations naming the host and the image it lacks
     */
    default void requireImageOn(@NonNull String serverName, @NonNull Map<String, Object> settings) {
    }

    /**
     * Takes over into the settings a new imported machine leaves at their defaults what its own file says the machine
     * was, read on {@code serverName}; the default takes nothing, as a disk image carries no configuration.
     *
     * @param caller who creates it, refused a setting only an administrator sets
     * @throws Violations naming the file's fault, or each setting the file gives that the caller may not set
     */
    default @NonNull ImportedSettings takeOverImported(@NonNull String serverName,
                                                       @NonNull Map<String, Object> settings,
                                                       @NonNull AccessContext caller) {
        return ImportedSettings.none(settings);
    }

    /**
     * What a new workload of these settings is made from that the host {@code serverName} does not hold yet (its
     * runtime image built, its image pulled), as the work its first deploy there would do; null when it holds it all.
     *
     * AIDEV-NOTE: asked where a workload arrives whole before anything depends on it (a move's target asks it while the
     * app still runs where it is, the restore's create before it makes the workload), and answered by the same check
     * and build or pull the deploy makes, never a second one.
     *
     * @param runtimeImage the runtime image the record runs inside, null for none
     * @throws Violations when the host can hold no such workload at all (no variant of its runtime image for it)
     */
    default @Nullable HostPreparation missingImageOn(@NonNull String serverName, @NonNull Map<String, Object> settings,
                                                     @Nullable Row runtimeImage) {
        return null;
    }

    /**
     * Blocks until a workload of this kind that just started serves what it exists for, as its own deploy waits for it;
     * the default holds nothing, since a running workload serves.
     *
     * AIDEV-NOTE: asked of what an app needs before its turn in a server's ordered start (ServerStarts, StartNeeds):
     * a database server's container that runs is no database that answers yet.
     *
     * @throws IOException naming why it never served within its kind's own bound
     */
    default void awaitServing(int instanceId) throws IOException {
    }

    /** Whether a workload serves what it exists for: its own answer, or none when it could not be asked. */
    enum Serving { SERVES, AWAY, UNKNOWN }

    /**
     * One look, never a wait: whether a workload of this kind serves now. The default does not know, so nothing that
     * needs one is held for it.
     */
    default @NonNull Serving serving(int instanceId) {
        return Serving.UNKNOWN;
    }

    /** The plain words of a restart that returned, its app's name as {@code name}. */
    Microcopy RESTARTED = HohenheimMicrocopy.INSTANCE.of("restarted_toast");

    /**
     * What a person reads once a restart of an app of this kind returned, its name as {@code name}: the restart in
     * the words of what the host did, never a promise about the system inside that the host cannot see.
     */
    default @NonNull Microcopy restarted() {
        return RESTARTED;
    }

    /**
     * @return the egress its workload is built with; one of {@link Egress#NONE} opens no connection of its own, so a
     *         network of one's own takes it beside its own connection only (OwnNetworks), never as its way out
     */
    default @NonNull Egress egress() {
        return Egress.OPEN;
    }

    /**
     * The ports these settings publish on the app's server that its place on a network of one's own cannot carry: once
     * that network is its connection, a start refuses every one of them (DeployFailure.OWN_NETWORK_PORTS), so taking
     * the network's way out and declaring one of them are refused together (OwnNetworks).
     *
     * @return the publications, a port whose number is still a variable among them; empty when none stands in the way
     */
    default @NonNull List<PortPublication> publishedOutsideItsNetwork(@NonNull Map<String, Object> settings) {
        return PublishedPort.of(settings).stream().map(PortPublication::claimOf).toList();
    }
}
