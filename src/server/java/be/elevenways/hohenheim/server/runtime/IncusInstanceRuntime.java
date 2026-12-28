package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.instance.ImageOrigin;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.IncusStores;
import be.elevenways.hohenheim.server.incus.ControllerPresence;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusKernelIsolation;
import be.elevenways.hohenheim.server.incus.IncusNetworkPolicy;
import be.elevenways.hohenheim.server.incus.IncusReaper;
import be.elevenways.hohenheim.server.incus.IncusLanParent;
import be.elevenways.hohenheim.server.instance.DeployFailure;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.util.ArchiveTree;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.util.StreamRead;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.async.ProgressSink;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.operation.OperationTold;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongConsumer;
import java.util.regex.Pattern;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import static be.elevenways.hohenheim.server.runtime.IncusDefinitions.ROOT_DEVICE;

/**
 * Driver #2 of the instance tier: SYSTEM CONTAINERS on an Incus daemon, wrapping
 * {@link IncusClient} exactly as the Docker driver wraps DockerClient -- the client is
 * never the seam. Images come from the images: simplestreams server, owner labels ride
 * {@code user.*} config keys (stamped at create, the same attribution doctrine), and
 * the console is Incus's own websocket lane.
 *
 * AIDEV-NOTE: capability honesty. This driver implements {@link ConsoleStreamSupport},
 * {@link NativeSnapshotSupport}, {@link InstallSupport} and {@link AppUpdateSupport}:
 * an Incus system container's persistent state is its ROOTFS, not named volumes, so
 * {@code VolumeSnapshotSupport}'s tar-per-volume contract does not fit -- snapshots
 * are the daemon's own pool-resident snapshots and a backup is its whole-instance
 * export tarball. Install runs INSIDE the instance's own rootfs (created on demand,
 * started for the run, stopped after), NOT in a sibling workload: the app installs
 * into the system it will run on, which is the whole point of a system container.
 * An instance's files are browsed and changed through the daemon's own sftp endpoint ({@link IncusFileLane}), and
 * its shell is an interactive exec ({@link PtySupport}); configuration-file staging still refuses by name
 * (files_unsupported), never a silent no-op.
 *
 * AIDEV-NOTE: threat model. Per-instance isolation is now ENFORCED through
 * {@link IncusNetworkPolicy}: every tenant instance's NIC carries the shared isolation
 * ACL that rejects egress to the host, the metadata range and every private range
 * (peers included), applied and read-back-VERIFIED before the container runs. A host
 * whose ACL support does not really enforce refuses at deploy. The internet and DNS stay
 * reachable; a closed-egress kind loses even those. What remains a declared limit is
 * the container boundary itself: a system container is NOT a security boundary
 * against a determined root user, and privileged mode widens that further -- the network
 * ACL isolates the WIRE, not the kernel, and privileged still carries its escape warning.
 *
 * AIDEV-NOTE: this class keeps the LIFECYCLE (create/converge, start, stop, destroy, status)
 * and is the one public face of the driver; the definition rules live in
 * {@link IncusDefinitions}, and the device, guest (exec/console/shell/install), archive
 * (snapshot/backup/publish) and file lanes in {@link IncusDeviceLane}, {@link IncusGuestLane},
 * {@link IncusArchiveLane} and {@link IncusFileLane}, which every capability method here delegates to.
 */
public final class IncusInstanceRuntime
        implements InstanceRuntime, ConsoleStreamSupport, NativeSnapshotSupport,
        InstallSupport, AppUpdateSupport, DeviceAttachSupport, RootDiskSizeSupport,
        RootDiskUsageSupport, ExecSupport, ExecFollowSupport, ImagePublishSupport, GuestAddressSupport, StatsStreamSupport,
        PtySupport, InstanceFileSupport, FileStagingSupport, GuestCommandSupport,
        GuestNameServerSupport, MemoryPressureSupport {

    /** The public image server system-container aliases resolve against. */
    public static final String IMAGE_SERVER = "https://images.linuxcontainers.org";

    /** Hardening profile name that maps onto {@code security.privileged=true}. */
    public static final String PROFILE_PRIVILEGED = "incus-privileged";

    /** Hardening profile name of an unprivileged container with a user-number range of its own. */
    public static final String PROFILE_ISOLATED = "incus-isolated";

    private final @NonNull IncusClient incus;
    private final @NonNull IncusNetworkPolicy policy;
    private final @NonNull Egress egress;
    private final @NonNull IncusWorkloadType type;
    private final @Nullable String serverName;
    private final @Nullable String lanParent;
    private final @NonNull IncusDeviceLane devices;
    private final @NonNull IncusGuestLane guest;
    private final @NonNull IncusArchiveLane archive;
    private final @NonNull IncusFileLane files;
    private final @NonNull IncusGuestCards guestCards;
    private final @NonNull IncusCommandLane commands;
    private final @NonNull IncusFollowedCommands followed;

    public IncusInstanceRuntime(@NonNull IncusClient incus) {
        this(incus, Egress.OPEN);
    }

    /** @param egress the KIND-declared egress posture materialized into the NIC's ACL default */
    public IncusInstanceRuntime(@NonNull IncusClient incus, @NonNull Egress egress) {
        this(incus, egress, IncusWorkloadType.CONTAINER);
    }

    /** @param type the KIND-declared workload flavour (system container or KVM VM) */
    public IncusInstanceRuntime(@NonNull IncusClient incus, @NonNull Egress egress,
                                @NonNull IncusWorkloadType type) {
        this(incus, egress, type, null);
    }

    /**
     * @param serverName the host record this daemon belongs to, so the driver can reach
     *                   ITS kernel; null leaves the kernel-truth check out entirely (a
     *                   record-less caller has no host to read nftables on)
     */
    public IncusInstanceRuntime(@NonNull IncusClient incus, @NonNull Egress egress,
                                @NonNull IncusWorkloadType type,
                                @Nullable String serverName) {
        this(incus, egress, type, serverName, null);
    }

    /**
     * @param lanParent the host's declared {@code lan_parent}, the interface a guest on the local network joins
     *                  ({@link IncusLanParent#admit}); null makes such a guest refuse by name
     */
    public IncusInstanceRuntime(@NonNull IncusClient incus, @NonNull Egress egress,
                                @NonNull IncusWorkloadType type,
                                @Nullable String serverName, @Nullable String lanParent) {
        this.incus = incus;
        this.policy = new IncusNetworkPolicy(incus);
        this.egress = egress;
        this.type = type;
        this.serverName = serverName;
        this.lanParent = lanParent;
        this.devices = new IncusDeviceLane(this, incus, this.policy, egress, type);
        this.guest = new IncusGuestLane(this, incus, type);
        this.commands = new IncusCommandLane(incus, this.guest, type);
        this.followed = new IncusFollowedCommands(incus, this.guest, this.commands);
        this.archive = new IncusArchiveLane(this, incus, this.policy, egress, type);
        this.files = new IncusFileLane(incus);
        this.guestCards = new IncusGuestCards(incus);
    }

    /**
     * THE ensure of this controller's shared objects on this daemon, before anything that names them lands there: the
     * isolation ACL every NIC carries, the extra-NIC bridge when an extra interface is about to exist, then the
     * presence marker that makes them attributable. Create, an extra NIC's attach and an import (restore, cold
     * migration) all come through here.
     *
     * AIDEV-NOTE: the objects live exactly as long as one of this controller's instances on the daemon (destroy hands
     * them back through IncusReaper.releaseOwn), so a host that once held them may not any more: every path that
     * lands a definition naming them must ensure them first. A restore that did not ("Failed to load network
     * hhx-...: Network not found", round r2o) is why the import passes its extra-NIC fact here.
     *
     * @param extraNics whether an extra interface is about to land, so the bridge must exist
     * @throws IOException when the daemon refuses or an object reads back unusable
     */
    void ensureSharedObjects(boolean extraNics) throws IOException {
        this.policy.ensureIsolationAcl();
        if (extraNics) {
            this.policy.ensureExtraNetwork();
        }
        stampPresence();
    }

    /**
     * Best-effort presence refresh beside every shared-object write.
     *
     * AIDEV-NOTE: this is what makes a controller ATTRIBUTABLE the moment it mints its
     * first shared object. The scheduled sweep was the only stamper before, so every
     * short-lived controller (each live test fork mints a fresh identity) left its
     * isolation ACL and hhx bridge UNSTAMPED -- and the reaper never removes unstamped
     * objects, by design. Measured on daystrom 2026-08-10: 78 controller tokens, only 13
     * presence markers, 91 ACLs accumulated. Best-effort on purpose: a failed stamp only
     * degrades to today's unstamped state (never reaped), and a deploy must not die for
     * a liveness marker. {@code ControllerPresence.stamp} no-ops while fresh, so this
     * costs one GET per deploy.
     */
    private void stampPresence() {
        try {
            ControllerPresence.stamp(this.incus);
        } catch (Exception unstamped) {
            Blast.log("INCUS PRESENCE: could not stamp controller presence on",
                this.serverName == null ? "the local daemon" : this.serverName, "-",
                unstamped.getMessage(),
                "- this controller's shared objects here stay UNSTAMPED (never reaped)");
        }
    }

    /**
     * The optional spec capabilities this driver DELIVERS; every other requested one is
     * refused by name before anything is created (see {@link SpecFeature}).
     */
    public static final Set<SpecFeature> FEATURES = Collections.unmodifiableSet(EnumSet.of(
        SpecFeature.CLOUD_INIT, SpecFeature.ROOT_DISK_SIZE, SpecFeature.BANDWIDTH_LIMIT,
        SpecFeature.PREPARED_IMAGE, SpecFeature.INSTALL_MEDIA, SpecFeature.RUN_USER, SpecFeature.LOCAL_NETWORK,
        SpecFeature.FIXED_MAC, SpecFeature.NESTING, SpecFeature.IMPORTED_MACHINE,
        SpecFeature.STORAGE_POOL, SpecFeature.TPM, SpecFeature.STANDARD_HARDWARE, SpecFeature.OWN_NETWORK,
        SpecFeature.GUEST_SYSTEM));

    @Override
    public @NonNull String create(@NonNull InstanceSpec spec) throws IOException {
        return create(spec, ProgressSink.SILENT);
    }

    /**
     * Creates or converges a workload holding its server's stores ({@link IncusStores#sharing}): a create from an
     * image or an imported file writes into the images store, which no move may start under.
     *
     * AIDEV-NOTE: a converge of a made workload holds the share too; it writes no store, and only waits behind a
     * store move that already runs.
     */
    @Override
    public @NonNull String create(@NonNull InstanceSpec spec, @NonNull ProgressSink progress) throws IOException {
        return IncusStores.sharing(this.serverName, () -> made(spec, progress));
    }

    /** {@link #create}, its server's stores held. */
    private @NonNull String made(@NonNull InstanceSpec spec, @NonNull ProgressSink progress) throws IOException {
        OwnerLabels.Owner owner = OwnerLabels.parse(spec.ownerLabels());
        if (owner == null) {
            throw new IOException("InstanceSpec '" + spec.handle() + "' carries no valid owner"
                + " labels; an unattributable instance container is forbidden by design");
        }
        // The honest refusal for every capability this driver cannot deliver (a pipe
        // offered as a terminal, "ephemeral" tmpfs data landing on the pool, a health gate
        // nobody evaluates, a working-directory override): see SpecFeature.
        SpecFeature.requireSupported(spec, FEATURES, "incus");
        // Nesting is the system container's switch; a VM runs whatever it likes under its own kernel and the daemon
        // has no such key for it, so a VM spec asking for it is refused rather than silently dropped.
        if (spec.nesting() && this.type != IncusWorkloadType.CONTAINER) {
            throw new IOException("REFUSED to create '" + spec.handle() + "': nesting is a system container's"
                + " setting, and a " + this.type.apiType() + " has no such switch.");
        }
        // A process limit and a range of user numbers of its own are a system container's keys; the daemon has
        // neither for a VM, whose processes and users live under its own kernel.
        if ((spec.limits().processes() != null || PROFILE_ISOLATED.equals(spec.hardening().name()))
                && this.type != IncusWorkloadType.CONTAINER) {
            throw new IOException("REFUSED to create '" + spec.handle() + "': a process limit and a range of user"
                + " numbers of its own are a system container's settings, and a " + this.type.apiType()
                + " has neither.");
        }
        // A TPM is a VM's device; a system container shares the host kernel's.
        if (spec.tpm() && this.type != IncusWorkloadType.VIRTUAL_MACHINE) {
            throw new IOException("REFUSED to create '" + spec.handle() + "': a TPM is a virtual machine's setting,"
                + " and a " + this.type.apiType() + " has no TPM of its own.");
        }
        // Standard hardware is a machine's: a system container drives no disk bus or pointer of its own.
        if (spec.guestDrivers().standardHardware() && this.type != IncusWorkloadType.VIRTUAL_MACHINE) {
            throw new IOException("REFUSED to create '" + spec.handle() + "': standard hardware for a guest without"
                + " virtio drivers is a virtual machine's setting, and a " + this.type.apiType()
                + " has no disks or pointer of its own.");
        }
        // An imported machine's file is judged BEFORE anything lands on the daemon, the shared objects included, and
        // only for a workload that does not exist yet: a made one converges and never reads its file again. A made
        // one still marked unfinished is settled from the daemon's own evidence, and never deleted.
        Map<String, Object> existing = ownedExisting(spec.handle(), owner);
        if (existing != null && IncusMachineImport.pendingImage(existing) != null) {
            settleUnfinishedImport(spec.handle());
        }
        IncusMachineImport machine = existing == null && spec.imageOrigin().namesFile()
            ? IncusMachineImport.on(this.serverName, this.incus, this.type) : null;
        // The deploy reads a container archive's data through, which its create never does (IncusMachineImport.judge):
        // here no transaction is open, so a long read holds no writer of Hohenheim's own database.
        IncusMachineImport.Source file = machine == null ? null
            : machine.judgeWhole(spec.image(), spec.rootDiskGb(), spec.storagePool());
        if (file != null) {
            // Told at the create already; the deploy says them again to its own caller, as the pool may have filled.
            file.warnings().forEach(OperationTold::tell);
        }
        if (existing == null && machine == null) {
            // The pool and its room for the root disk and every data disk still to make are judged before the daemon
            // is asked to make anything, as the import's are; the placement gate asked the pool question, and this is
            // the driver's own word for paths that skip it.
            requirePlaceable(spec, spec.dataDisksGb().keySet());
        }
        if (machine != null) {
            // Only once the file is judged: an image an earlier import of this workload left (its answer lost before
            // or after the daemon stored it) goes before the next is made.
            IncusMachineImport.forgetLeftovers(this.incus, spec.handle());
        }
        // The shared isolation ACL, VERIFIED in the daemon, BEFORE any instance is created
        // on it -- an Incus host whose ACL support does not really enforce refuses here,
        // never at the point where a tenant container is already running unisolated.
        ensureSharedObjects(false);

        // AIDEV-NOTE: converge, never replace. A system container's persistent state
        // IS its rootfs, so the Docker driver's replace-on-create semantic would be
        // silent data loss on every redeploy (and would destroy a freshly restored or
        // imported instance). An existing OWNED instance keeps its rootfs and gets the
        // driver-managed config keys rewritten; a same-named FOREIGN instance stays a
        // loud refusal; a changed settings image only applies at absent-then-create
        // (reinstall is the explicit wipe path, per the template policy).
        if (existing != null) {
            // A same-named OWNED workload of the WRONG flavour is never converged over:
            // a container record cannot adopt a VM's definition or vice versa.
            String existingType = String.valueOf(existing.get("type"));
            if (!this.type.apiType().equals(existingType)) {
                throw new IOException("REFUSED to converge '" + spec.handle() + "': the"
                    + " daemon holds a " + existingType + " under this name but this kind"
                    + " declares " + this.type.apiType() + ". Destroy the workload"
                    + " explicitly before changing its flavour.");
            }
            // The managed cards inside the guest are judged BEFORE the definition changes: a guest Hohenheim cannot
            // set them up in refuses the converge with nothing changed.
            IncusGuestCards.Plan cards = this.judgeGuestCards(spec.handle(), spec.networkCards());
            Map<String, Object> heldCards = converge(spec);
            verifyIsolated(spec);
            // A root-size change on an EXISTING workload is never folded into the
            // converge PUT: a running grow is accepted and not performed (see
            // RootDiskSizeSupport), so it goes through the stopped-only path, which
            // refuses by name rather than reporting a success it did not deliver. A
            // container's root on a btrfs pool is judged there instead, and what a deploy
            // cannot do to it is said on the run, never thrown (IncusRootLimit).
            this.devices.reconcileRootDisk(spec, progress);
            if (cards != null) {
                this.applyGuestCards(cards, heldCards, OwnerLabels.instanceIdOf(owner));
            }
            return spec.handle();
        }

        Map<String, Object> config = new LinkedHashMap<>();
        // Includes security.secureboot for a VM: the spec's OWN declaration (default
        // false, since catalog VM builds are not Secure Boot signed and the first launch
        // fails naming exactly that, verified live on daystrom); a prepared image may
        // declare true.
        IncusDefinitions.applyManagedConfig(spec, this.type, config);

        // Pin honesty: an ABSENT workload with a recorded resolved fingerprint is
        // recreated from THAT image, never by re-resolving the mutable alias.
        Map<String, Object> source = new LinkedHashMap<>();
        boolean pinned = spec.imageFingerprint() != null && !spec.imageFingerprint().isBlank();
        boolean fetchesPin = false;
        if (!spec.imageOrigin().carriesImage()) {
            // An EMPTY workload: no image anywhere, the OS arrives interactively from
            // attached install media. VM-only -- a system container shares the host
            // kernel and has no firmware to boot an ISO with.
            if (this.type != IncusWorkloadType.VIRTUAL_MACHINE) {
                throw new IOException("REFUSED to create '" + spec.handle() + "': the"
                    + " install_media origin declares an empty VM installed from an ISO,"
                    + " and a " + this.type.apiType() + " cannot boot install media.");
            }
            source.put("type", "none");
        } else if (machine != null) {
            // An imported machine: made from the transient image its file becomes, never from the pin, which names
            // the image an earlier import made and deleted.
            source.put("type", "image");
        } else {
            source.put("type", "image");
            if (spec.imageOrigin() == ImageOrigin.PREPARED) {
                // No protocol/server: the daemon resolves this in its OWN image store,
                // never fetched from anywhere.
                requirePreparedImagePresent(spec.image(), spec.imageOrigin(), pinned);
            } else {
                source.put("protocol", "simplestreams");
                source.put("server", IMAGE_SERVER);
            }
            if (pinned) {
                source.put("fingerprint", spec.imageFingerprint());
                // A pinned build the store lost is fetched by the create itself, a catalog one only: a prepared
                // image is never fetched, and the daemon's own refusal of it does not name the build.
                fetchesPin = !this.incus.holdsImage(Objects.requireNonNull(spec.imageFingerprint()));
                if (fetchesPin && spec.imageOrigin() == ImageOrigin.PREPARED) {
                    throw pinnedBuildGone(spec, null);
                }
            } else {
                source.put("alias", spec.image());
            }
        }

        Map<String, Object> definition = definitionOf(spec, config, source);
        if (machine != null) {
            createImported(definition, source, machine, Objects.requireNonNull(file), owner, spec.ownerLabels(),
                progress);
        } else {
            createFetching(definition, spec, fetchesPin);
        }
        verifyIsolated(spec);
        this.devices.verifyRootDiskDeclared(spec);
        IncusGuestCards.Plan cards = this.judgeGuestCardsUndoing(spec.handle(), spec.networkCards());
        if (cards != null) {
            this.applyGuestCards(cards, this.unmanagedHeld(spec.handle(), spec.networkCards()),
                OwnerLabels.instanceIdOf(owner));
        }
        if (machine != null && spec.importedNameServer() != null) {
            this.writeImportedNameServer(spec.handle(), spec.importedNameServer());
        }
        return spec.handle();
    }

    /** @return the create body of {@code spec}: its name, type, source, config, network, root, folders and TPM */
    private @NonNull Map<String, Object> definitionOf(@NonNull InstanceSpec spec, @NonNull Map<String, Object> config,
                                                      @NonNull Map<String, Object> source) throws IOException {
        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put("name", spec.handle());
        definition.put("type", this.type.apiType());
        definition.put("source", source);
        definition.put("config", config);
        // The isolating NIC override is in the CREATE body: there is no instant at which
        // an instance of ours exists on the bridge without it. So are its published ports' proxies.
        Map<String, Object> devices = new LinkedHashMap<>();
        applyNetworkDevices(spec, config, devices);
        // The root quota rides the CREATE body too: the daemon sizes the volume while it
        // makes it, so the workload never exists at an unquotaed size. (A VM whose
        // declared size is under the image's own volume is refused by the daemon here,
        // verbatim -- that is a real constraint, not something to paper over.) So does a
        // declared pool: the root volume is made on it, never moved there afterwards.
        if (IncusDeviceLane.overridesRoot(spec)) {
            devices.put(ROOT_DEVICE, this.devices.rootDevice(spec, this.devices.poolFor(spec), spec.rootDiskGb()));
        }
        devices.putAll(IncusDefinitions.bindDevices(spec));
        devices.putAll(IncusDefinitions.tpmDevices(spec));
        definition.put("devices", devices);
        definition.put("profiles", List.of("default"));
        return definition;
    }

    /** @return the create body of {@code spec} made empty: its managed config and devices, no image ({@code none}) */
    @NonNull Map<String, Object> emptyDefinition(@NonNull InstanceSpec spec) throws IOException {
        Map<String, Object> config = new LinkedHashMap<>();
        IncusDefinitions.applyManagedConfig(spec, this.type, config);
        return definitionOf(spec, config, Map.of("type", "none"));
    }

    /**
     * Creates the workload; a create that had to fetch its pinned build and failed with the build still not in the
     * store is refused in words naming the build ({@link DeployFailure#PINNED_BUILD_GONE}), never made from another,
     * and one whose catalog image the image server does not offer in words naming the image
     * ({@link DeployFailure#CATALOG_IMAGE_MISSING}).
     *
     * AIDEV-NOTE: no daemon call asks a remote image server whether it still offers a build: the create IS that
     * fetch, and the store holding the build afterwards or not tells it, never the daemon's words (measured on Incus
     * 7.3: "Failed getting remote image info: Failed getting image: The requested image couldn't be found"). A
     * failure after the fetch, which leaves the build stored, stays the daemon's own. An ALIAS has no store to ask:
     * only those words tell the image server does not offer it (R4 on Daystrom, 2026-12-15, an alias
     * {@code docker:thrnz/docker-wireguard-pia} given as a catalog image).
     */
    private void createFetching(@NonNull Map<String, Object> definition, @NonNull InstanceSpec spec,
                                boolean fetchesPin) throws IOException {
        try {
            this.incus.createInstance(definition);
        } catch (IOException failed) {
            if (fetchesPin && !this.incus.holdsImage(Objects.requireNonNull(spec.imageFingerprint()))) {
                throw pinnedBuildGone(spec, failed);
            }
            if (spec.imageOrigin() == ImageOrigin.CATALOG && spec.imageFingerprint() == null
                    && String.valueOf(failed.getMessage()).contains(CATALOG_IMAGE_NOT_OFFERED)) {
                DeployFailure.Named missing = new DeployFailure.Named(DeployFailure.CATALOG_IMAGE_MISSING, "'"
                    + spec.handle() + "' names the catalog image '" + spec.image() + "', which " + IMAGE_SERVER
                    + " does not offer: " + failed.getMessage(), Map.of("image", String.valueOf(spec.image()),
                    "server", IMAGE_SERVER));
                missing.initCause(failed);
                throw missing;
            }
            throw failed;
        }
    }

    /** What the daemon answers when the image server offers no image under an alias (Incus 7.3). */
    private static final String CATALOG_IMAGE_NOT_OFFERED = "The requested image couldn't be found";

    /** @return the refusal of a workload whose pinned build its server no longer holds, its fetch's failure the cause */
    private DeployFailure.@NonNull Named pinnedBuildGone(@NonNull InstanceSpec spec, @Nullable IOException failed) {
        String fingerprint = Objects.requireNonNull(spec.imageFingerprint());
        String server = Objects.toString(this.serverName, "");
        DeployFailure.Named gone = new DeployFailure.Named(DeployFailure.PINNED_BUILD_GONE, "'" + spec.handle()
            + "' keeps to build " + fingerprint + " of image '" + spec.image() + "', which server '" + server
            + "' no longer holds" + (failed == null ? "; a prepared image is never fetched" : " and could not fetch: "
            + failed.getMessage()), Map.of("image", String.valueOf(spec.image()),
            "build", fingerprint.substring(0, Math.min(SHOWN_BUILD_LENGTH, fingerprint.length())), "server", server,
            "origin", spec.imageOrigin().key()));
        if (failed != null) {
            gone.initCause(failed);
        }
        return gone;
    }

    /** How much of a fingerprint names a build to a person: as much as the daemon's own listings show. */
    private static final int SHOWN_BUILD_LENGTH = 12;

    /**
     * Writes the name server an imported machine's operator chose (GuestNameServerChoice) into it, made and not yet
     * started, through the one writer of a guest's name server, and says what came of it on the deploy's run.
     *
     * AIDEV-NOTE: a guest whose resolver Hohenheim does not write, or whose files refuse it, is said and still
     * started: the import itself succeeded, and a made machine is never written by this again.
     *
     * AIDEV-NOTE: written ONLY by the create holding the import's own file ({@code machine}, judged above): a restore
     * or a move makes the guest from its archive (importBackup, replaceFromBackup, copyFrom), and a deploy finding the
     * guest made converges, so none of them writes its name server (ImportedMachineTest step 11c).
     */
    private void writeImportedNameServer(@NonNull String handle, @NonNull String address) {
        NameServer read;
        try {
            read = this.guestCards.setNameServer(handle, address, false);
        } catch (IOException failed) {
            OperationTold.tell(HohenheimMicrocopy.INSTANCE.of("imported_name_server_failed")
                .withArg("address", address).withArg("output", GuestCardRefused.reasonOf(failed)));
            return;
        }
        boolean taken = read.resolver().written() && !read.asks().isEmpty() && read.asks().getFirst().equals(address);
        OperationTold.tell(HohenheimMicrocopy.INSTANCE.of(taken ? "imported_name_server_set"
            : "imported_name_server_by_hand").withArg("address", address));
    }

    /**
     * Makes an imported machine: its file uploaded as a transient image, the workload created from that image and
     * marked unfinished until the daemon answered, and the image deleted once the daemon answered.
     *
     * AIDEV-NOTE: a create the daemon answers as failed leaves nothing of the workload (measured: the daemon removes
     * the instance and its volume), and one of ours that did stay is deleted here as well, so a failure half-way
     * leaves no image, volume or instance; its failure is an {@link IncusMachineImport.UnpackFailed}, which the
     * deploy says in words. A create whose answer never came (a dropped connection, the deadline) may still be
     * unpacking: its image is kept (its properties name the workload) and the instance keeps its
     * {@link IncusMachineImport#PENDING_KEY}; the next deploy settles both through {@link #settleUnfinishedImport}
     * or, when no instance came of it, removes the image before it imports again.
     */
    private void createImported(@NonNull Map<String, Object> definition, @NonNull Map<String, Object> source,
                                @NonNull IncusMachineImport machine, IncusMachineImport.@NonNull Source file,
                                OwnerLabels.@NonNull Owner owner, @NonNull Map<String, String> ownerLabels,
                                @NonNull ProgressSink progress) throws IOException {
        String handle = String.valueOf(definition.get("name"));
        String fingerprint = machine.upload(file, handle, ownerLabels, progress);
        boolean answered = false;
        try {
            source.put("fingerprint", fingerprint);
            @SuppressWarnings("unchecked")
            Map<String, Object> config = (Map<String, Object>) definition.get("config");
            config.put(IncusMachineImport.PENDING_KEY, fingerprint);
            try {
                this.incus.createInstance(definition, IncusMachineImport.DEADLINE_MS);
            } catch (IncusClient.StillRunning unfinished) {
                throw new IOException("'" + handle + "' is still being made from its imported file on the server"
                    + " after the deploy stopped waiting; deploy it again once the server finished", unfinished);
            } catch (IncusClient.ApiException refused) {
                answered = true;
                try {
                    if (ownedExisting(handle, owner) != null) {
                        this.incus.deleteInstance(handle);
                    }
                } catch (IOException leftover) {
                    Blast.log("INCUS IMPORT: could not remove the failed instance", handle, "-",
                        leftover.getMessage());
                }
                throw IncusMachineImport.createFailure(refused);
            }
            answered = true;
            // A lost answer to this edit leaves the marker on a made workload; the next deploy settles it from the
            // daemon's own evidence and never deletes it.
            this.incus.editInstance(handle, (made, devices) -> made.remove(IncusMachineImport.PENDING_KEY));
        } finally {
            if (answered) {
                IncusMachineImport.forget(this.incus, fingerprint);
            } else {
                Blast.log("INCUS IMPORT: no answer to the create of", handle, "- image", fingerprint,
                    "kept until the next deploy");
            }
        }
    }

    /**
     * Settles a workload still marked as an unanswered import: while the daemon runs an operation on it, it is
     * refused as still being made; otherwise the daemon finished making it, so its mark and the import's image go and
     * it is converged as any made workload.
     *
     * AIDEV-NOTE: never a delete. A create the daemon fails removes its own instance (measured on Incus 7.3), and a
     * running one shows only in {@code /1.0/operations} (the instance reads Stopped either way, see
     * {@link IncusClient#runningOperationsOn}), so an instance with no operation on it is one the daemon finished.
     * Incus reports nothing that tells a whole rootfs from one a crashed daemon left half-written; the side that never
     * destroys is taken, and such a guest is the operator's to delete.
     *
     * @throws IOException in words naming the workload while the daemon is still making it
     */
    private void settleUnfinishedImport(@NonNull String handle) throws IOException {
        List<String> running = this.incus.runningOperationsOn(handle);
        if (!running.isEmpty()) {
            throw new IOException("'" + handle + "' is still being made from its imported file on the server ("
                + String.join(", ", running) + "); deploy it again once the server finished");
        }
        this.incus.editInstance(handle, (made, devices) -> made.remove(IncusMachineImport.PENDING_KEY));
        IncusMachineImport.forgetLeftovers(this.incus, handle);
    }

    // -- RootDiskSizeSupport / RootDiskUsageSupport -----------------------------

    @Override
    public @Nullable Integer rootDiskGb(@NonNull InstanceSpec spec) throws IOException {
        return this.devices.rootDiskGb(spec);
    }

    @Override
    public RootDiskUsageSupport.@Nullable DiskUsage rootDiskUsage(@NonNull InstanceSpec spec)
            throws IOException {
        return this.devices.rootDiskUsage(spec);
    }

    @Override
    public RootDiskSizeSupport.@NonNull Undo changeRootDisk(@NonNull InstanceSpec spec, int sizeGb,
                                                            @Nullable Integer keptGb, @NonNull Duration bound)
            throws IOException {
        return this.devices.changeRootDisk(spec, sizeGb, keptGb, bound);
    }

    // -- ceilings ---------------------------------------------------------------

    /**
     * A system container takes new memory and cpu ceilings while it runs: measured on daystrom 2026-12-04, a
     * {@code limits.memory} and {@code limits.cpu} change on a running container moved its cgroup at once with its
     * process ids and uptime unchanged. A VM is not claimed: memory and cpu hotplug of a running VM were not measured,
     * so it keeps the deploy lane.
     */
    @Override
    public boolean updatesCeilingsInPlace() {
        return this.type == IncusWorkloadType.CONTAINER;
    }

    /**
     * Write exactly the ceiling keys of the running container, read them back and refuse when the daemon did not
     * keep them; nothing else of its definition is touched, so no device is replugged and nothing restarts.
     */
    @Override
    public void updateCeilings(@NonNull InstanceSpec spec) throws IOException {
        this.incus.editInstance(spec.handle(), (config, devices) ->
            IncusDefinitions.applyCeilings(spec.limits(), config));
        Map<String, Object> wanted = new LinkedHashMap<>();
        IncusDefinitions.applyLimits(spec.limits(), wanted);
        Object config = this.incus.instance(spec.handle()).get("config");
        Map<?, ?> held = config instanceof Map<?, ?> map ? map : Map.of();
        for (String key : IncusDefinitions.CEILING_KEYS) {
            Object want = wanted.get(key);
            Object got = held.get(key);
            if (want == null ? got != null : !String.valueOf(want).equals(String.valueOf(got))) {
                throw new IOException("REFUSED to report new ceilings for '" + spec.handle() + "': the daemon"
                    + " holds " + key + "=" + got + " where " + want + " was written.");
            }
        }
    }

    // -- published ports while it runs ------------------------------------------

    /**
     * A system container takes a new pin and new proxies while it runs: measured on daystrom 2026-12-06 (Incus 7.3),
     * ONE definition write pinning a running container's eth0 to the address it leased and adding two NAT proxies
     * left its init's process id unchanged, a listener started before it kept answering, and the proxies forwarded at
     * once; a removed proxy took its rules with it. A VM is not claimed (not measured), so it keeps the deploy lane.
     */
    @Override
    public boolean updatesPublicationsInPlace() {
        return this.type == IncusWorkloadType.CONTAINER;
    }

    /**
     * Change the running workload's pin and its NAT proxies to exactly {@code spec}'s publications; nothing else of
     * its definition is touched.
     *
     * AIDEV-NOTE: eth0 changes in its {@code ipv4.address} alone, never written wholesale as a converge writes it. A
     * converge also pins the MAC the daemon minted ({@link IncusDefinitions#applyMacAddress}), and any other key on a
     * running container's NIC makes the daemon replug it, its interface left DOWN with no address (the restart-bound
     * MAC of InstanceResize). Found on daystrom 2026-12-06: the wholesale write left the guest unreachable through
     * every port, old and new. An eth0 the definition does not hold is written wholesale: that repairs it.
     *
     * AIDEV-NOTE: a write the daemon refuses keeps the definition it had, yet the proxies it dropped or changed stay
     * down: measured on daystrom 2026-12-06 (Incus 7.3), a write removing one NAT proxy and adding one whose start
     * failed answered "Failed to start device", the definition still held the removed proxy and its dnat rules were
     * gone, while a proxy the write kept as it was still forwarded. Those proxies leave the definition too, so it says
     * what forwards; a port the save dropped stays dropped, one it moved waits for the next deploy. Only a write the
     * daemon took up and failed starting a device counts ({@link IncusClient.ApiException#isDeviceStartFailure}; a
     * write refused as invalid stops no device, measured the same day): one refused otherwise, never taken up, or
     * whose answer is unknown, removes nothing.
     *
     * @throws PublicationsLeftDown the daemon's refusal, naming the proxies it left down, whether or not their removal
     *                              from the definition was written
     * @throws IOException          any other failure, nothing removed
     */
    @Override
    public void updatePublications(@NonNull InstanceSpec spec) throws IOException {
        Map<String, Object> down = new LinkedHashMap<>();
        try {
            this.incus.editInstance(spec.handle(), (config, devices) -> this.publish(spec, config, devices),
                (held, written) -> down.putAll(IncusPublishedPorts.droppedBy(held, written)));
        } catch (IncusClient.ApiException refused) {
            if (down.isEmpty() || !refused.isDeviceStartFailure()) {
                throw refused;
            }
            try {
                this.incus.editInstance(spec.handle(), (config, devices) -> devices.keySet().removeAll(down.keySet()));
            } catch (IOException unwritten) {
                Blast.log("INCUS: the proxies", down.keySet(), "of", spec.handle(), "a refused port update left down"
                    + " are still in its definition; their claims are settled as not forwarding -",
                    unwritten.getMessage());
            }
            throw new PublicationsLeftDown(refused,
                IncusPublishedPorts.publishedOf(Map.of("devices", down)));
        }
    }

    /** Writes {@code spec}'s pin and NAT proxies into the definition's devices. */
    private void publish(@NonNull InstanceSpec spec, @NonNull Map<String, Object> config,
                         @NonNull Map<String, Object> devices) throws IOException {
        boolean hidden = NetworkCard.mainOf(spec.networkCards()) == null
            && spec.networkMode().carriesIsolationAcl();
        if (!hidden) {
            requireNothingPublished(spec);
            IncusPublishedPorts.apply(spec, null, devices);
            return;
        }
        if (!(devices.get(IncusNetworkPolicy.NIC) instanceof Map<?, ?> nicHeld)) {
            applyNetworkDevices(spec, config, devices);
            return;
        }
        Map<String, Object> nic = new LinkedHashMap<>();
        nicHeld.forEach((key, value) -> nic.put(String.valueOf(key), value));
        String guest = spec.publications().isEmpty() ? null : IncusPublishedPorts.guestAddress(this.incus,
            IncusDefinitions.managedNetworkName(this.incus), spec.handle(), nicHeld);
        if (guest == null) {
            nic.remove(IncusPublishedPorts.ADDRESS_KEY);
        } else {
            nic.put(IncusPublishedPorts.ADDRESS_KEY, guest);
        }
        devices.put(IncusNetworkPolicy.NIC, nic);
        IncusPublishedPorts.apply(spec, guest, devices);
    }

    // -- starts with the server -------------------------------------------------

    /**
     * A guest its daemon stopped by going down while it ran, and whose start the daemon leaves to Hohenheim: stopped,
     * {@code boot.autostart} false and {@code volatile.last_state.power} RUNNING.
     *
     * AIDEV-NOTE: measured on an Incus in a pxa- container on daystrom 2026-12-05, its host restarted cleanly: a guest
     * running at shutdown with {@code boot.autostart} unset came back by the daemon itself, one set false stayed
     * stopped keeping last_state RUNNING, and one an operator stopped or that powered itself off kept last_state
     * STOPPED and stayed stopped. Only the false one is answered here: an unset one the daemon brings back itself.
     * A guest that died by itself is no such guest: measured on daystrom 2026-12-05 (Incus 7.3, boot.autostart false),
     * a pxa- container whose init was killed from the host and a pxa- VM whose qemu was killed both read
     * last_state STOPPED at once, so the reconciler's crash policy and flap guard still judge every real crash.
     */
    @Override
    public boolean stoppedByItsServer(@NonNull String handle) {
        try {
            Map<String, Object> instance = this.incus.instance(handle);
            Map<?, ?> config = instance.get("config") instanceof Map<?, ?> map ? map : Map.of();
            return "Stopped".equalsIgnoreCase(String.valueOf(instance.get("status")))
                && IncusDefinitions.CONTROLLER_STARTS.equals(config.get(IncusDefinitions.AUTOSTART_KEY))
                && "RUNNING".equals(config.get(IncusDefinitions.LAST_POWER_KEY));
        } catch (IOException unanswered) {
            return false;
        }
    }

    /**
     * Tell the daemon to leave the start of every guest of this controller to Hohenheim, or to start them itself
     * again; only a guest whose key differs is written, a key in place of no change ({@code boot.autostart} is taken
     * by a running guest at once, measured: same pid before and after).
     *
     * AIDEV-NOTE: a guest of another controller sharing the daemon is never touched (its handle has another token),
     * and only Hohenheim's own {@code false} is ever taken away, never an operator's other value. A guest using a
     * shared folder on another machine keeps Hohenheim's start whatever the server's order says: its start waits for
     * that folder (RemoteFolders), which the daemon's own start at the machine's boot would not.
     */
    @Override
    public void applyServerStartPolicy(boolean controllerStarts) throws IOException {
        String prefix = ControllerScope.kindPrefix(ControllerScope.KIND_INSTANCE);
        for (Map<String, Object> instance : this.incus.instances()) {
            String name = String.valueOf(instance.get("name"));
            OwnerLabels.Owner owner = IncusDefinitions.ownerOf(instance);
            if (!name.startsWith(prefix) || owner == null) {
                continue;
            }
            Integer instanceId = OwnerLabels.instanceIdOf(owner);
            boolean wanted = controllerStarts
                || instanceId != null && SharedFolders.usesFolderThatMayBeAway(instanceId);
            Map<?, ?> config = instance.get("config") instanceof Map<?, ?> map ? map : Map.of();
            boolean leftToUs = IncusDefinitions.CONTROLLER_STARTS.equals(config.get(IncusDefinitions.AUTOSTART_KEY));
            if (leftToUs == wanted) {
                continue;
            }
            this.incus.editInstance(name, (held, devices) -> IncusDefinitions.applyStartPolicy(held, wanted));
        }
    }

    /**
     * Isolation AND the declared bandwidth ceiling, read back from the same instance
     * document -- one GET, so the rate check costs nothing on top of the ACL check.
     *
     * AIDEV-NOTE: a spec that declares NO ceiling behaves exactly as before; the rate half
     * returns immediately. That bound is deliberate (see IncusNetworkPolicy.verifyBandwidth):
     * shipping a read-back that could refuse a deploy is only acceptable while it cannot
     * refuse one that did not ask for the feature.
     */
    void verifyIsolated(@NonNull InstanceSpec spec) throws IOException {
        Map<String, Object> instance = this.incus.instance(spec.handle());
        this.policy.verifyAllNics(spec.handle(), instance, this.egress, spec.networkMode());
        this.policy.verifyBandwidth(spec.handle(), instance, spec.networkLimitMbit());
    }

    /** PID 1 of a workspace container; shipped by every runtime image (images/README.md). */
    public static final String WORKSPACE_INIT = "/sbin/hohenheim-init";

    /** The variable a workspace's init reads the uid it drops to from (images/hohenheim-init). */
    public static final String RUN_UID_VARIABLE = "HOHENHEIM_RUN_UID";

    /**
     * Rewrite the managed config of an existing OWNED instance and its Hohenheim folders' devices; the rootfs is
     * untouched.
     *
     * AIDEV-NOTE: the folders are written here too, not only in the create body: a folder declared after the machine
     * was made would otherwise never appear in it. The daemon applies a changed disk device to a running system
     * container at once; whether a running virtual machine takes one before its next start is the daemon's to say.
     *
     * @return the cards on networks of one's own beside its eth0 as the definition held them before, by device name
     */
    private @NonNull Map<String, Object> converge(@NonNull InstanceSpec spec) throws IOException {
        Map<String, Object> heldCards = new LinkedHashMap<>();
        this.incus.editInstance(spec.handle(), (config, devices) -> {
            heldCards.putAll(ownCards(devices));
            // volatile.* and image.* keys ride along unchanged (read-modify-write, the
            // CLI's own shape); only the managed keys are recomputed, so a value REMOVED
            // from the settings really disappears.
            config.keySet().removeIf(IncusDefinitions::isManagedKey);
            IncusDefinitions.applyManagedConfig(spec, this.type, config);
            // The isolating NIC override is (re)written every converge: a reboot or an
            // operator edit that dropped it is repaired here, not silently tolerated.
            applyNetworkDevices(spec, config, devices);
            devices.keySet().removeIf(IncusDefinitions::isBindDevice);
            devices.putAll(IncusDefinitions.bindDevices(spec));
            devices.remove(IncusDefinitions.TPM_DEVICE);
            devices.putAll(IncusDefinitions.tpmDevices(spec));
            this.devices.convergeRootBus(spec, devices);
        });
        return heldCards;
    }

    /** @return the definition's cards on networks of one's own beside its eth0, by device name */
    private static @NonNull Map<String, Object> ownCards(@NonNull Map<String, Object> devices) {
        Map<String, Object> own = new LinkedHashMap<>();
        devices.forEach((name, device) -> {
            if (!IncusNetworkPolicy.NIC.equals(name) && NetworkCard.isOwnCard(device)) {
                own.put(name, device);
            }
        });
        return own;
    }

    /**
     * Judges a system container's managed cards inside it ({@link IncusGuestCards#judge}), changing nothing; a
     * virtual machine's are set up only by a change of its cards while it runs ({@link #changeCard}), since its files
     * are reached only while its agent answers, which a converge or a create before its start never meets.
     *
     * @return the plan, null for a workload with no managed card (a managed card that became its connection still
     *         clears what Hohenheim wrote for it), a VM or one never made
     */
    private IncusGuestCards.@Nullable Plan judgeGuestCards(@NonNull String handle, @NonNull List<NetworkCard> cards)
            throws IOException {
        if (this.type != IncusWorkloadType.CONTAINER || cards.stream().noneMatch(NetworkCard::managed)
                || status(handle).state() == ContainerState.ABSENT) {
            return null;
        }
        return this.guestCards.judge(handle, cards, false);
    }

    /**
     * @return whether a virtual machine runs with its agent answering and Linux inside, which Hohenheim sets its cards
     *         up in; a system container always is reached
     */
    private boolean reachedInside(@NonNull String handle) throws IOException {
        if (this.type == IncusWorkloadType.CONTAINER) {
            return true;
        }
        return status(handle).state() == ContainerState.RUNNING
            && this.incus.instanceState(handle).get("os_info") instanceof Map<?, ?>
            && this.guestCards.linuxInside(handle);
    }

    /**
     * @return per device key, the hardware address the guest sees on it: each managed extra card's and the main card's
     *         ({@link IncusNetworkPolicy#NIC}), which a card's own must never be; empty for a container
     */
    private @NonNull Map<String, String> macsOf(@NonNull String handle, @NonNull List<NetworkCard> cards)
            throws IOException {
        Map<String, String> macs = new LinkedHashMap<>();
        if (this.type == IncusWorkloadType.CONTAINER) {
            return macs;
        }
        Map<String, Object> instance = this.incus.instance(handle);
        String main = macOf(instance, IncusNetworkPolicy.NIC);
        if (main != null) {
            macs.put(IncusNetworkPolicy.NIC, main);
        }
        for (NetworkCard card : cards) {
            String mac = card.setUpInside() ? macOf(instance, card.bridge()) : null;
            if (mac != null) {
                macs.put(card.bridge(), mac);
            }
        }
        return macs;
    }

    /**
     * @return a card's hardware address: the device's own {@code hwaddr} where its definition sets one (measured on
     *         Daystrom 2026-12-07: the daemon then keeps no volatile one), else the one the daemon gave it; null for none
     */
    private static @Nullable String macOf(@NonNull Map<String, Object> instance, @NonNull String device) {
        for (String devices : List.of("expanded_devices", "devices")) {
            if (instance.get(devices) instanceof Map<?, ?> all && all.get(device) instanceof Map<?, ?> keys
                    && keys.get("hwaddr") instanceof String own && !own.isBlank()) {
                return own;
            }
        }
        return instance.get("config") instanceof Map<?, ?> keys
            && keys.get("volatile." + device + ".hwaddr") instanceof String given && !given.isBlank() ? given : null;
    }

    /**
     * {@link #judgeGuestCards} for a workload just made with its cards: a refusal takes its managed cards off it again
     * before it is thrown, so it holds no card its guest was not set up for.
     */
    private IncusGuestCards.@Nullable Plan judgeGuestCardsUndoing(@NonNull String handle,
                                                                  @NonNull List<NetworkCard> cards) throws IOException {
        try {
            return this.judgeGuestCards(handle, cards);
        } catch (IOException | RuntimeException refused) {
            this.putBackCards(handle, this.unmanagedHeld(handle, cards));
            throw refused;
        }
    }

    /** @return the cards beside eth0 the definition holds now, but those Hohenheim sets up inside the guest */
    private @NonNull Map<String, Object> unmanagedHeld(@NonNull String handle, @NonNull List<NetworkCard> cards)
            throws IOException {
        Map<String, Object> devices = new LinkedHashMap<>();
        if (this.incus.instance(handle).get("devices") instanceof Map<?, ?> held) {
            held.forEach((name, device) -> devices.put(String.valueOf(name), device));
        }
        Map<String, Object> kept = ownCards(devices);
        cards.stream().filter(NetworkCard::setUpInside).forEach(card -> kept.remove(card.bridge()));
        return kept;
    }
    /**
     * Writes a judged plan into the guest; when it fails, the cards beside its eth0 are put back as the definition held
     * them before ({@code heldCards}) and the failure thrown, so the machine never holds more than its rows say. A
     * card its running guest could not bring up yet is stamped on its member row, which the app's read then says.
     *
     * @param instanceId the app the workload is, null for one no app's row owns
     */
    private void applyGuestCards(IncusGuestCards.@NonNull Plan plan, @NonNull Map<String, Object> heldCards,
                                 @Nullable Integer instanceId) throws IOException {
        GuestCardOutcome outcome;
        try {
            outcome = this.guestCards.apply(plan, status(plan.handle()).state() == ContainerState.RUNNING, Map.of());
        } catch (IOException | RuntimeException failed) {
            this.putBackCards(plan.handle(), heldCards);
            throw failed;
        }
        if (!outcome.upAtNextStart().isEmpty()) {
            Blast.log("GUEST CARDS:", plan.handle(), "cards", outcome.upAtNextStart(), "come up at its next start");
        }
        if (instanceId != null) {
            OwnNetworks.cardsSetUp(instanceId, plan.cards(), outcome);
        }
    }

    /** Puts the cards beside eth0 back as {@code heldCards} says; one that cannot be is logged beside the cause. */
    private void putBackCards(@NonNull String handle, @NonNull Map<String, Object> heldCards) {
        try {
            this.incus.editInstance(handle, (config, devices) -> {
                devices.keySet().removeAll(ownCards(devices).keySet());
                devices.putAll(heldCards);
            });
        } catch (IOException | RuntimeException failed) {
            Blast.log("GUEST CARDS:", handle, "kept cards its guest was not set up for -", failed.getMessage());
        }
    }

    /**
     * Sets a guest's managed cards up inside it again: a member's name changed on one of its networks. A virtual
     * machine's are only those Hohenheim set up there itself ({@link IncusGuestCards#setUpBefore}), and only while
     * it is reached inside; a card its operator sets up by hand is no managed card, so it is never in the set.
     *
     * @throws GuestUnreachable for a virtual machine with a managed card that is not reached inside now
     */
    @Override
    public @NonNull GuestCardOutcome settleCards(@NonNull String handle, @NonNull List<NetworkCard> cards)
            throws IOException {
        if (this.type == IncusWorkloadType.VIRTUAL_MACHINE) {
            if (cards.stream().noneMatch(NetworkCard::setUpInside)) {
                return GuestCardOutcome.NONE;
            }
            if (!this.reachedInside(handle)) {
                boolean running = status(handle).state() == ContainerState.RUNNING;
                throw new GuestUnreachable(running ? GuestUnreachable.Reason.AGENT_SILENT
                    : GuestUnreachable.Reason.NOT_RUNNING, "The cards inside '" + handle + "' were not set up again: it"
                    + " is not reached inside", null);
            }
            List<NetworkCard> own = this.guestCards.setUpBefore(handle, cards);
            List<String> asFound = new ArrayList<>();
            for (int index = 0; index < cards.size(); index++) {
                if (cards.get(index).setUpInside() && !own.get(index).setUpInside()) {
                    asFound.add(cards.get(index).guestName());
                }
            }
            return own.stream().noneMatch(NetworkCard::setUpInside) ? GuestCardOutcome.NONE.leaving(asFound)
                : this.guestCards.apply(this.guestCards.judge(handle, own, true), true, this.macsOf(handle, own))
                    .leaving(asFound);
        }
        IncusGuestCards.Plan plan = this.judgeGuestCards(handle, cards);
        return plan == null ? GuestCardOutcome.NONE
            : this.guestCards.apply(plan, status(handle).state() == ContainerState.RUNNING, Map.of());
    }

    /**
     * Where the guest asks for names, read from its own files: a container running or stopped, a virtual machine only
     * while it runs with its agent answering and Linux inside (as {@link #reachedInside} judges it), else
     * {@link GuestResolver#UNREAD}; its state, its agent's probe and its files each asked within what is left of
     * {@code within}.
     */
    @Override
    public @NonNull NameServer nameServer(@NonNull String handle, Now.@NonNull Deadline within) throws IOException {
        Map<String, Object> state;
        try {
            state = this.incus.until(within).instanceState(handle);
        } catch (IncusClient.ApiException refused) {
            if (refused.isNotFound()) {
                return new NameServer(GuestResolver.UNREAD, List.of());
            }
            throw refused;
        }
        boolean running = IncusPublishedPorts.runs(state);
        if (this.type != IncusWorkloadType.CONTAINER && !(running && state.get("os_info") instanceof Map<?, ?>
                && this.guestCards.linuxInside(handle, within))) {
            return new NameServer(GuestResolver.UNREAD, List.of());
        }
        return this.guestCards.nameServer(handle, running, within);
    }

    /** Writes the guest's name server through {@link IncusGuestCards#setNameServer}; never restarts the guest. */
    @Override
    public @NonNull NameServer setNameServer(@NonNull String handle, @NonNull String address) throws IOException {
        ContainerState state = status(handle).state();
        if (state == ContainerState.ABSENT || !this.reachedInside(handle)) {
            return new NameServer(GuestResolver.UNREAD, List.of());
        }
        return this.guestCards.setNameServer(handle, address, state == ContainerState.RUNNING);
    }

    /**
     * The root script giving a guest its folders' groups, each argument {@code <name>:<number>}: exit 3 for a guest
     * without getent, groupadd, groupdel, groupmod or gpasswd, 5 for a number one of its own groups holds (that group's
     * {@code <name>:<number>} the last line of its output), both before anything changed; 4 for a tool that failed. Our
     * group is found by its number and renamed when the folder's code was, and root is made a member; one of ours no
     * longer asked is removed. Ours means named {@code hohenheim-*}: a group of that name the guest's own user made is
     * removed too (accepted, review of 2026-12-08). Measured on daystrom 2026-12-08 (debian/13): every step again
     * changes nothing.
     */
    static final String GUEST_GROUPS = "for t in getent groupadd groupdel groupmod gpasswd; do"
        + " command -v \"$t\" >/dev/null 2>&1 || exit 3; done\n"
        + "for w in \"$@\"; do\n"
        + "  h=$(getent group \"${w#*:}\") || continue\n"
        + "  case \"${h%%:*}\" in \"${w%%:*}\"|" + GuestGroup.PREFIX + "*) ;; *) echo \"${h%%:*}:${w#*:}\"; exit 5 ;;"
        + " esac\n"
        + "done\n"
        + "for w in \"$@\"; do\n"
        + "  n=${w%%:*}; g=${w#*:}\n"
        + "  if h=$(getent group \"$g\"); then\n"
        + "    [ \"${h%%:*}\" = \"$n\" ] || groupmod -n \"$n\" \"${h%%:*}\" || exit 4\n"
        + "  elif getent group \"$n\" >/dev/null; then\n"
        + "    groupmod -g \"$g\" \"$n\" || exit 4\n"
        + "  else\n"
        + "    groupadd -g \"$g\" \"$n\" || exit 4\n"
        + "  fi\n"
        + "  h=$(getent group \"$n\")\n"
        + "  case \",${h##*:},\" in *,root,*) ;; *) gpasswd -a root \"$n\" >/dev/null || exit 4 ;; esac\n"
        + "done\n"
        + "getent group | while IFS=: read -r n x g m; do\n"
        + "  case \"$n\" in " + GuestGroup.PREFIX + "*) ;; *) continue ;; esac\n"
        + "  case \" $* \" in *\" $n:$g \"*) ;; *) groupdel \"$n\" || exit 4 ;; esac\n"
        + "done || exit 4\n";

    /** The longest the guest's group script may take. */
    private static final long GUEST_GROUPS_MS = 30_000;

    /** The most of the guest group script's output and error kept: what it says is a line or two, judged, never kept. */
    private static final int GUEST_GROUPS_OUTPUT_BYTES = 4096;

    /**
     * A virtual machine's groups are its own operator's: only a system container's are written, and only when there is
     * something to do: a group it writes in now, or one the script wrote before
     * ({@link IncusDefinitions#GUEST_GROUPS_KEY}), which then goes. The record is written after the script succeeded,
     * so a failed run is run again at the next start.
     */
    @Override
    public void settleGuestGroups(@NonNull String handle, @NonNull List<GuestGroup> groups) throws IOException {
        if (this.type != IncusWorkloadType.CONTAINER) {
            return;
        }
        String written = this.incus.instance(handle).get("config") instanceof Map<?, ?> config
            && config.get(IncusDefinitions.GUEST_GROUPS_KEY) instanceof String recorded ? recorded.strip() : "";
        String wanted = String.join(" ", groups.stream().map(GuestGroup::name).toList());
        if (groups.isEmpty() && written.isEmpty()) {
            return;
        }
        List<String> words = new ArrayList<>(List.of("/bin/sh", "-c", GUEST_GROUPS, "hohenheim-groups"));
        groups.forEach(group -> words.add(group.name() + ":" + group.number()));
        IncusClient.ExecResult result = GuestUnreachable.asking(handle,
            () -> this.incus.execTail(handle, words, Map.of(), GUEST_GROUPS_MS, GUEST_GROUPS_OUTPUT_BYTES));
        String said = result.output().trim();
        switch (result.exitCode()) {
            case 0 -> {
                if (!wanted.equals(written)) {
                    this.incus.editInstance(handle, (config, devices) -> {
                        if (wanted.isEmpty()) {
                            config.remove(IncusDefinitions.GUEST_GROUPS_KEY);
                        } else {
                            config.put(IncusDefinitions.GUEST_GROUPS_KEY, wanted);
                        }
                    });
                }
            }
            case 3 -> throw new DeployFailure.Named(DeployFailure.GUEST_GROUP_TOOLS, "'" + handle + "' has no getent,"
                + " groupadd, groupdel, groupmod or gpasswd to hold its folders' groups", Map.of());
            case 5 -> {
                String held = said.lines().reduce((first, last) -> last).orElse("");
                String number = held.substring(held.lastIndexOf(':') + 1);
                String group = groups.stream().filter(asked -> String.valueOf(asked.number()).equals(number))
                    .map(GuestGroup::name).findFirst().orElse("");
                throw new DeployFailure.Named(DeployFailure.GUEST_GROUP_TAKEN, "'" + handle + "' holds group number "
                    + number + " under its own group: " + held, Map.of("holder", held.substring(0,
                    Math.max(0, held.lastIndexOf(':'))), "number", number, "group", group));
            }
            default -> throw new DeployFailure.Named(DeployFailure.GUEST_GROUP_FAILED, "the folders' groups of '"
                + handle + "' could not be written (exit " + result.exitCode() + "): " + said, Map.of());
        }
    }

    /**
     * Put the driver-owned network devices of {@code spec} into {@code devices}: the isolating eth0, pinned to a
     * static guest address when the spec publishes ports, and one NAT proxy per publication; for a guest on the
     * local network, eth0 joins the host's admitted {@code lan_parent} instead, and nothing is published.
     *
     * AIDEV-NOTE: eth0 is written WHOLESALE (that is what repairs a dropped ACL), so the pinned address must be part
     * of this map or the next converge erases it; the address the NIC already carries is kept, so a redeploy never
     * moves it. See {@link IncusPublishedPorts} for why NAT mode needs the pin. So is its hardware address
     * ({@link IncusDefinitions#applyMacAddress}): read off the definition BEFORE eth0 is replaced, since a change of
     * mode replaces its NIC type and the daemon then forgets the address it minted.
     *
     * @param config  the definition's config, where the daemon keeps the address it minted (empty for a new one)
     * @param devices the definition's devices, eth0 as the daemon holds it when there is one
     */
    void applyNetworkDevices(@NonNull InstanceSpec spec, @NonNull Map<String, Object> config,
                             @NonNull Map<String, Object> devices) throws IOException {
        String held = IncusDefinitions.heldMacAddress(config, devices);
        // Cards on networks of one's own are the member rows' (spec.networkCards): every extra one is written again
        // beside eth0 and one no longer declared goes; they carry no ACL, the network's host rules isolate them. A card
        // Hohenheim does not manage keeps every key the definition holds beyond the ones it writes (a name a hand
        // configuration inside the guest relies on included).
        Map<String, Object> heldCards = ownCards(devices);
        devices.keySet().removeAll(heldCards.keySet());
        for (NetworkCard card : spec.networkCards()) {
            if (!card.takesWayOut()) {
                Map<String, Object> device = limited(card.incusDevice(), spec.networkLimitMbit());
                if (!card.managed() && heldCards.get(card.bridge()) instanceof Map<?, ?> heldCard
                        && card.bridge().equals(heldCard.get("network"))) {
                    device = keptAsHeld(heldCard, device);
                }
                devices.put(card.bridge(), device);
            }
        }
        NetworkCard main = NetworkCard.mainOf(spec.networkCards());
        if (main != null) {
            requireNothingPublished(spec);
            Map<String, Object> nic = limited(main.incusDevice(), spec.networkLimitMbit());
            IncusDefinitions.applyMacAddress(spec, nic, held);
            devices.put(IncusNetworkPolicy.NIC, nic);
            IncusPublishedPorts.apply(spec, null, devices);
            return;
        }
        if (!spec.networkMode().carriesIsolationAcl()) {
            requireNothingPublished(spec);
            Map<String, Object> nic = lan(spec).device(spec.networkLimitMbit());
            IncusDefinitions.applyMacAddress(spec, nic, held);
            devices.put(IncusNetworkPolicy.NIC, nic);
            IncusPublishedPorts.apply(spec, null, devices);
            return;
        }
        String network = IncusDefinitions.managedNetworkName(this.incus);
        Map<String, Object> nic = this.policy.nicDevice(network, this.egress, spec.networkLimitMbit());
        IncusDefinitions.applyMacAddress(spec, nic, held);
        String guest = spec.publications().isEmpty() ? null
            : IncusPublishedPorts.guestAddress(this.incus, network, spec.handle(), devices.get(IncusNetworkPolicy.NIC));
        if (guest != null) {
            nic.put(IncusPublishedPorts.ADDRESS_KEY, guest);
        }
        devices.put(IncusNetworkPolicy.NIC, nic);
        IncusPublishedPorts.apply(spec, guest, devices);
    }

    /** @return the card carrying the workload's bandwidth ceiling, as every other NIC of it does */
    private static @NonNull Map<String, Object> limited(@NonNull Map<String, Object> device, @Nullable Integer limitMbit) {
        if (limitMbit != null && limitMbit > 0) {
            device.put("limits.ingress", IncusNetworkPolicy.rate(limitMbit));
            device.put("limits.egress", IncusNetworkPolicy.rate(limitMbit));
        }
        return device;
    }

    /** @return an unmanaged card's device as the definition holds it, only the keys Hohenheim writes recomputed */
    private static @NonNull Map<String, Object> keptAsHeld(@NonNull Map<?, ?> held,
                                                           @NonNull Map<String, Object> computed) {
        Map<String, Object> device = new LinkedHashMap<>();
        held.forEach((name, value) -> device.put(String.valueOf(name), value));
        device.remove("limits.ingress");
        device.remove("limits.egress");
        device.putAll(computed);
        return device;
    }

    /**
     * The eth0 keys an import of {@code spec} overrides on this daemon, symmetric per mode: the export names the
     * SOURCE's NIC shape, and the daemon validates eth0 against THIS host as it lands. A guest on the local network
     * takes this host's parent and NIC type and unsets every isolating key ({@link IncusNetworkPolicy#ISOLATION_KEYS});
     * a hidden guest takes the isolated NIC on this host's managed network (network and ACL keys) and unsets the LAN
     * keys ({@link IncusLanParent#LAN_KEYS}), plus an address of this bridge when it publishes ports, else none,
     * since an exported pin names the source's subnet.
     */
    @NonNull Map<String, String> importedNic(@NonNull InstanceSpec spec) throws IOException {
        // An empty value unsets the key (measured for ipv4.address).
        Map<String, String> nic = new LinkedHashMap<>();
        Map<String, Object> device;
        NetworkCard main = NetworkCard.mainOf(spec.networkCards());
        if (main != null) {
            requireNothingPublished(spec);
            IncusNetworkPolicy.ISOLATION_KEYS.forEach(key -> nic.put(key, ""));
            IncusLanParent.LAN_KEYS.forEach(key -> nic.put(key, ""));
            device = limited(main.incusDevice(), spec.networkLimitMbit());
        } else if (!spec.networkMode().carriesIsolationAcl()) {
            requireNothingPublished(spec);
            IncusNetworkPolicy.ISOLATION_KEYS.forEach(key -> nic.put(key, ""));
            nic.put(IncusPublishedPorts.ADDRESS_KEY, "");
            device = lan(spec).device(spec.networkLimitMbit());
        } else {
            IncusLanParent.LAN_KEYS.forEach(key -> nic.put(key, ""));
            String network = IncusDefinitions.managedNetworkName(this.incus);
            device = this.policy.nicDevice(network, this.egress, spec.networkLimitMbit());
            nic.putAll(IncusPublishedPorts.importedNic(spec.publications().isEmpty() ? null
                : IncusPublishedPorts.guestAddress(this.incus, network, spec.handle(), null)));
        }
        IncusDefinitions.applyMacAddress(spec, device, null);
        // An address the export pinned and this spec does not declare is unset: the source may still hold it.
        nic.put(IncusDefinitions.HWADDR_KEY, "");
        device.forEach((key, value) -> {
            if (!"type".equals(key)) {
                nic.put(key, String.valueOf(value));
            }
        });
        return nic;
    }

    /** @throws IOException when this host declares no LAN parent, or the daemon does not admit it */
    private IncusLanParent.@NonNull Lan lan(@NonNull InstanceSpec spec) throws IOException {
        if (this.lanParent == null || this.lanParent.isBlank()) {
            throw new IOException("REFUSED to put '" + spec.handle() + "' on the local network: its host "
                + (this.serverName == null ? "" : "'" + this.serverName + "' ") + "declares no lan_parent.");
        }
        return IncusLanParent.admit(this.incus, this.lanParent);
    }

    /** @throws IOException when a guest whose mode publishes no ports declares some */
    private static void requireNothingPublished(@NonNull InstanceSpec spec) throws IOException {
        if (!spec.networkMode().publishesPorts() && !spec.publications().isEmpty()) {
            throw new IOException("REFUSED to publish ports of '" + spec.handle() + "': a guest on the local"
                + " network is reached on its own address, never through ports of its host.");
        }
    }

    /**
     * THE prepared-image constraint, in ONE place: an unpinned prepared alias must already
     * exist in this daemon's own image store.
     *
     * AIDEV-NOTE: extracted from create() so PLACEMENT can consult the same rule before
     * choosing this host (SystemContainerKind/VmKind.requirePlaceableOn). Placement
     * choosing a host whose deploy then refuses by name was a wrong ELIGIBLE SET, and the
     * fix is one authority with two callers -- never a second copy of the rule in the
     * chooser. A CATALOG image returns immediately without touching the daemon, so the
     * common create path pays nothing for this.
     *
     * @throws IOException when the alias is absent, or the daemon cannot be asked
     */
    public void requirePreparedImagePresent(@Nullable String image, @NonNull ImageOrigin origin,
                                            boolean pinned) throws IOException {
        if (origin != ImageOrigin.PREPARED || pinned || image == null || image.isBlank()) {
            // A blank image is the create form's refusal to make, not this one's.
            return;
        }
        if (this.incus.imageFingerprintForAlias(image) == null) {
            // Without this the daemon's own refusal for a missing local alias reads as a
            // generic create failure, and the operator has no idea the alias is absent.
            throw new IOException("Prepared image alias '" + image + "' does not"
                + " exist on server '" + (this.serverName != null ? this.serverName
                : "(unnamed)") + "'; a prepared image is published into the daemon's own"
                + " image store by an operator and is never fetched.");
        }
    }

    @Override
    public void start(@NonNull String handle) throws IOException {
        try {
            this.incus.changeState(handle, "start", -1, false);
        } catch (IncusClient.ApiException refused) {
            // "already running" is idempotent success (the converge path deploys over
            // a running instance); every other refusal stays a refusal, a machine's in its emulator's words.
            if (status(handle).state() != ContainerState.RUNNING) {
                throw emulatorSaid(handle, refused);
            }
        }
        requireKernelIsolation(handle);
    }

    /** What the daemon's refusal of {@code "start"} {@link #emulatorSaid} reads as its emulator having exited. */
    private static final String EMULATOR_EXITED = "Failed to run: forkqemu";

    /** How many of the emulator's last non-blank log lines a failed start carries. */
    private static final int EMULATOR_LINES = 5;

    /** How much of the end of the emulator's log a failed start reads. */
    private static final int EMULATOR_LOG_BYTES = 16 * 1024;

    /** How long one of the emulator's lines a failed start carries may be; a longer one is cut. */
    private static final int EMULATOR_LINE_CHARS = 200;

    /** Thrown when the daemon could not start a virtual machine because its emulator exited, its last lines why. */
    public static final class MachineDidNotStart extends IOException {

        private final @NonNull String lastLines;
        private final @Nullable String device;

        MachineDidNotStart(@NonNull String handle, @NonNull String lastLines, @Nullable String device,
                           @NonNull IOException cause) {
            super("virtual machine '" + handle + "' did not start: " + lastLines, cause);
            this.lastLines = lastLines;
            this.device = device;
        }

        /** @return the emulator's last non-blank log lines, each cut to a bounded length, never empty: the host's own */
        public @NonNull String lastLines() {
            return this.lastLines;
        }

        /**
         * @return the name of the device of the machine's definition those lines name (a card's further function by
         *         its row's name), which its owner may read; null where they name none
         */
        public @Nullable String device() {
            return this.device;
        }
    }

    /** The prefix of the id Incus gives a device of a machine's definition in its emulator ({@code dev-incus_gpu}). */
    private static final String EMULATOR_DEVICE_ID = "dev-incus_";

    /**
     * A refused start of a virtual machine whose emulator exited, carrying the last lines of its {@code qemu.log}.
     *
     * AIDEV-NOTE: found 2026-12-06 (D1): Incus answers only "Failed to run: forkqemu ... exit status 1", so a failed
     * start read as an unknown failure; the emulator's reason ("Address space limit ... phys-bits too low", "is not a
     * valid device model name") is in its log. A log that cannot be read or says nothing leaves the refusal as it was.
     *
     * @return the refusal with its emulator's lines, or {@code refused} itself
     */
    private @NonNull IOException emulatorSaid(@NonNull String handle, IncusClient.@NonNull ApiException refused) {
        if (this.type != IncusWorkloadType.VIRTUAL_MACHINE
                || !String.valueOf(refused.getMessage()).contains(EMULATOR_EXITED)) {
            return refused;
        }
        String log;
        try {
            log = this.incus.instanceLogTail(handle, "qemu.log", EMULATOR_LOG_BYTES);
        } catch (IOException unread) {
            Blast.log("INCUS: the emulator log of", handle, "could not be read -", unread.getMessage());
            return refused;
        }
        List<String> lines = log.lines().map(String::strip).filter(line -> !line.isEmpty())
            .map(line -> line.length() > EMULATOR_LINE_CHARS ? line.substring(0, EMULATOR_LINE_CHARS) + "..." : line)
            .toList();
        if (lines.isEmpty()) {
            return refused;
        }
        String last = String.join("\n", lines.subList(Math.max(0, lines.size() - EMULATOR_LINES), lines.size()));
        String device;
        try {
            device = deviceNamed(lines.subList(Math.max(0, lines.size() - EMULATOR_LINES), lines.size()),
                this.incus.instance(handle));
        } catch (IOException unread) {
            if (RootDiskSizeSupport.interrupted(unread)) {
                Thread.currentThread().interrupt();
            }
            Blast.log("INCUS: the definition of", handle, "could not be read after its failed start -",
                unread.getMessage());
            device = null;
        }
        return new MachineDidNotStart(handle, last, device, refused);
    }

    /**
     * @return the device a row can name of the machine's definition the emulator's lines name, by its id there or, on
     *         a vfio line, by the PCI address it hands the machine; the newest line naming one decides, and a card's
     *         further function is named by its row; null for none (measured on lambik 2026-12-09: "vfio 0000:03:00.0:
     *         invalid PCI interrupt pin 255")
     */
    static @Nullable String deviceNamed(@NonNull List<String> lines, @NonNull Map<String, Object> instance) {
        Map<String, HeldDevice> devices = IncusDeviceLane.ownRowDevicesOf(instance);
        for (String line : lines.reversed()) {
            for (Map.Entry<String, HeldDevice> device : devices.entrySet()) {
                for (Map.Entry<String, Object> entry : device.getValue().written().entrySet()) {
                    Map<?, ?> keys = entry.getValue() instanceof Map<?, ?> map ? map : Map.of();
                    Object address = keys.get("pci") != null ? keys.get("pci") : keys.get("address");
                    Pattern id = Pattern.compile(Pattern.quote(EMULATOR_DEVICE_ID + entry.getKey())
                        + "(?![A-Za-z0-9_-])");
                    if (id.matcher(line).find() || address instanceof String pci && !pci.isBlank()
                            && line.contains("vfio") && line.contains(pci)) {
                        return device.getKey();
                    }
                }
            }
        }
        return null;
    }

    /**
     * The KERNEL half of the isolation contract, checked at the one moment the driver
     * makes a workload reachable.
     *
     * AIDEV-NOTE: the daemon's config read-back ({@link IncusNetworkPolicy}) and the
     * daemon host's nftables are independent facts, and they were observed to disagree
     * (see {@link IncusKernelIsolation}). This check is NOT the mechanism that closes
     * that window -- the divergence is created later, by incusd's own restart of a VM a
     * tenant reset -- {@code VerifyIncusIsolation} is. What it does close is the case
     * where the hole is ALREADY open when we start a workload into it. A workload whose
     * isolation cannot be restored is stopped again before this method returns: it does
     * not stay reachable while an operator reads a log line. What it may reach of its server
     * itself is written after, and its trouble never stops it (IncusKernelIsolation's note).
     */
    private void requireKernelIsolation(@NonNull String handle) throws IOException {
        String name = this.serverName;
        if (name == null) {
            return;
        }
        Row server = Models.get(HostModel.class).findByName(name);
        if (server == null) {
            return;
        }
        IncusKernelIsolation kernel = IncusKernelIsolation.forHost(server);
        if (!kernel.available()) {
            // Refusing to answer is not evidence of a leak; the sweep reports the host as
            // unverifiable every run rather than manufacturing a verdict here.
            return;
        }
        try {
            kernel.enforce(handle);
        } catch (IOException unisolated) {
            stop(handle, 10);
            throw unisolated;
        }
        // What it may reach of its server itself, which the ACL cannot say: a trouble is logged there and kept for the
        // next sweep's report to say, and the start proceeds.
        kernel.enforceHostInput(handle);
    }

    @Override
    public void stop(@NonNull String handle, int graceSeconds) throws IOException {
        try {
            this.incus.changeState(handle, "stop", graceSeconds, false);
        } catch (IncusClient.ApiException refused) {
            // "already stopped" is the idempotent success Docker answers with 304; every
            // OTHER refusal falls through to the forced stop -- Docker's stop kills
            // after the grace window, and this driver keeps that contract.
            if (status(handle).state() == ContainerState.STOPPED) {
                return;
            }
            this.incus.changeState(handle, "stop", graceSeconds, true);
        }
    }

    @Override
    public void destroy(@NonNull String handle) throws IOException {
        String sizedPool = sizedRootPool(handle);
        try {
            this.incus.changeState(handle, "stop", 10, true);
        } catch (IOException ignored) {
            // stop is a courtesy (already stopped, or already absent); the delete below
            // is the authority
        }
        // Refused is NOT gone; 404 is observed absent, the outcome destroy exists for.
        IncusClient.removed(() -> this.incus.deleteInstance(handle));
        // An image an import made for this workload and never got to delete (its answer lost) goes with it.
        try {
            IncusMachineImport.forgetLeftovers(this.incus, handle);
        } catch (IOException unlisted) {
            Blast.log("INCUS IMPORT: could not look for images left for", handle, "-", unlisted.getMessage());
        }
        releaseSharedObjects();
        if (sizedPool != null) {
            new IncusRootDiskCount(this.incus, this.serverName, ProgressSink.SILENT, IncusRootDiskCount.BUDGET)
                .countAgain(sizedPool);
        }
    }

    /** @return the pool of a container's root that has a size, whose delete can leave the pool uncounted; else null */
    private @Nullable String sizedRootPool(@NonNull String handle) {
        if (this.type != IncusWorkloadType.CONTAINER) {
            return null;
        }
        try {
            if (this.incus.instance(handle).get("expanded_devices") instanceof Map<?, ?> devices
                    && devices.get(IncusDefinitions.ROOT_DEVICE) instanceof Map<?, ?> root
                    && root.get("size") != null && root.get("pool") instanceof String pool) {
                return pool;
            }
        } catch (IOException unread) {
            // Absent already, or unreadable: nothing of its root is known, so nothing is counted after it.
        }
        return null;
    }

    /**
     * Hands back this controller's shared objects on the daemon once the workload that went was the last to use them.
     *
     * AIDEV-NOTE: best-effort, like {@link #stampPresence}: the workload IS gone, and a destroy must not fail for a
     * leftover ACL. What stays is retried by the next destroy here, or taken by the reaper once this controller departs.
     */
    private void releaseSharedObjects() {
        String where = this.serverName == null ? "the local daemon" : this.serverName;
        try {
            IncusReaper.Reaped released = IncusReaper.releaseOwn(this.incus);
            if (!released.removed().isEmpty() || !released.refused().isEmpty()) {
                Blast.log("INCUS SHARED OBJECTS:", where, "released", released.removed(), ", refused",
                    released.refused());
            }
            releaseHostInput(where);
        } catch (RuntimeException unreleased) {
            Blast.log("INCUS SHARED OBJECTS: could not release on", where, "-", unreleased.getMessage());
        }
    }

    /**
     * Removes this controller's input chains of the daemon's managed bridges no guest of its own sits on any more;
     * best-effort, as the release is: what stays is removed, and what went wrong said, by the next sweep.
     */
    private void releaseHostInput(@NonNull String where) {
        String name = this.serverName;
        Row server = name == null ? null : Models.get(HostModel.class).findByName(name);
        if (server == null) {
            return;
        }
        try {
            IncusKernelIsolation.forHost(server).releaseHostInput();
        } catch (RuntimeException unreached) {
            Blast.log("INCUS SHARED OBJECTS: the input chains of the bridges on", where, "stay until the next sweep -",
                unreached.getMessage());
        }
    }

    @Override
    public void requireAnswers() throws IOException {
        this.incus.server();
    }

    @Override
    public @NonNull InstanceStatus status(@NonNull String handle) {
        return inspectedStatus(handle, null, true);
    }

    @Override
    public @NonNull InstanceStatus observedStatus(@NonNull InstanceSpec spec, boolean probe) {
        return inspectedStatus(spec.handle(), spec, probe);
    }

    private @NonNull InstanceStatus inspectedStatus(@NonNull String handle, @Nullable InstanceSpec expected,
                                                     boolean probe) {
        Map<String, Object> state;
        try {
            // The definition gives ownership and power in ONE answer, before any exec for liveness.
            state = expected == null ? this.incus.instanceState(handle) : this.incus.instance(handle);
        } catch (IncusClient.ApiException e) {
            return new InstanceStatus(e.isNotFound()
                ? ContainerState.ABSENT : ContainerState.UNREACHABLE, null);
        } catch (IOException e) {
            return new InstanceStatus(ContainerState.UNREACHABLE, null);
        }
        // A guest with no owner labels is ours as before; only labels naming another owner make it foreign.
        if (expected != null && OwnerLabels.namesAnother(IncusDefinitions.ownerOf(state),
                OwnerLabels.parse(expected.ownerLabels()))) {
            return new InstanceStatus(ContainerState.UNREACHABLE, null);
        }
        boolean running = IncusPublishedPorts.runs(state);
        if (!running && !"Stopped".equalsIgnoreCase(String.valueOf(state.get("status")))) {
            // Frozen, transitional or unknown is not a death.
            return new InstanceStatus(ContainerState.UNREACHABLE, null);
        }
        // A published port is a NAT proxy device, which forwards only while the workload runs.
        List<InstanceStatus.PublishedPort> published = !running ? List.of()
            : expected == null ? IncusPublishedPorts.readPublished(this.incus, handle)
            : IncusPublishedPorts.publishedOf(state);
        return new InstanceStatus(running ? ContainerState.RUNNING : ContainerState.STOPPED,
            published == null ? List.of() : published,
            running && probe ? liveness(handle) : WorkloadLiveness.UNKNOWN, InstanceStatus.HealthState.NONE,
            published != null, running && expected != null && this.updatesCeilingsInPlace()
                ? this.ceilingsOf(state, expected.limits()) : null);
    }

    /** @return the ceilings the definition holds beside the declared ones, null when it spells one in no known way */
    private InstanceStatus.@Nullable Ceilings ceilingsOf(@NonNull Map<String, Object> definition,
                                                         @NonNull ResourceLimits declared) {
        ResourceLimits held = definition.get("config") instanceof Map<?, ?> config
            ? IncusDefinitions.heldCeilings(config, declared) : null;
        return held == null ? null : new InstanceStatus.Ceilings(declared, held);
    }

    /** The cgroup-v2 file that carries the kill counter, as the instance itself sees it. */
    static final String MEMORY_EVENTS = "/sys/fs/cgroup/memory.events";

    /** Wall-clock cap on the liveness read; a wedged instance must not stall a poll. */
    private static final long LIVENESS_TIMEOUT_MS = 10_000;

    /**
     * THE Incus answer to "is the workload inside this running instance still alive":
     * the {@code oom_kill} counter in the instance's OWN cgroup, read over exec.
     *
     * AIDEV-NOTE: this closes what the driver used to refuse by name. Incus 7.3's
     * instance state carries no OOM counter at all (memory is usage/peak/swap only --
     * verified against a real daemon, the whole {@code /1.0/instances/x/state} body), so
     * the signal has to come out of the kernel. A system container gets its OWN cgroup
     * namespace, so {@code /sys/fs/cgroup/memory.events} inside it IS its payload cgroup
     * -- measured identical to the host's {@code /sys/fs/cgroup/lxc.payload.<name>/}
     * view, byte for byte. The cost is one exec per RUNNING instance per poll (~100 ms
     * measured on daystrom, Incus 7.3); a stopped instance is never exec'd.
     *
     * AIDEV-NOTE: PRESSURE IS NOT A KILL, and the same counterfactual that pinned the
     * Docker side pins this one. Measured on daystrom in a 64 MiB container: 400 MB of
     * page-cache churn gave {@code max 7168, oom_kill 0} while the workload was perfectly
     * healthy, and one OOM-killed CHILD gave {@code oom_kill 1} with the instance still
     * RUNNING. Reading {@code max} would call the first one dead.
     *
     * AIDEV-NOTE: a VIRTUAL MACHINE is refused BY DECLARATION, not by letting the read
     * fail. A VM's guest kernel has no {@code memory.events} at its cgroup root (measured:
     * "can't open ... No such file or directory"), and its memory ceiling is the
     * hypervisor's rather than a cgroup's, so there is nothing to read even in principle
     * -- paying a doomed exec every poll to discover that again would be waste. Every
     * remaining read failure (agent not up yet, exec refused, a garbled body) lands in the
     * same place: UNKNOWN, never SERVING.
     */
    private @NonNull WorkloadLiveness liveness(@NonNull String handle) {
        if (this.type != IncusWorkloadType.CONTAINER) {
            return WorkloadLiveness.UNKNOWN;
        }
        IncusClient.ExecResult result;
        try {
            result = this.incus.exec(handle, List.of("cat", MEMORY_EVENTS), Map.of(),
                LIVENESS_TIMEOUT_MS);
        } catch (IOException | RuntimeException unreadable) {
            return WorkloadLiveness.UNKNOWN;
        }
        if (result.exitCode() != 0) {
            return WorkloadLiveness.UNKNOWN;
        }
        return parseOomKill(result.output());
    }

    /**
     * Read the {@code oom_kill} line out of a cgroup-v2 {@code memory.events} body.
     *
     * @return WORKLOAD_DEAD on a non-zero kill count, SERVING on zero, UNKNOWN when the
     *         body carries no {@code oom_kill} line at all -- an absent counter is not a
     *         zero counter
     */
    static @NonNull WorkloadLiveness parseOomKill(@NonNull String events) {
        for (String line : events.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("oom_kill ")) {
                continue;
            }
            try {
                return Long.parseLong(trimmed.substring("oom_kill ".length()).trim()) > 0
                    ? WorkloadLiveness.WORKLOAD_DEAD : WorkloadLiveness.SERVING;
            } catch (NumberFormatException garbled) {
                return WorkloadLiveness.UNKNOWN;
            }
        }
        return WorkloadLiveness.UNKNOWN;
    }

    // -- StatsStreamSupport ---------------------------------------------------

    /**
     * Polled readings of a running instance ({@link IncusStatsFeed}); the CPU share is of the cores its
     * {@code limits.cpu} gives it, else every core of the host for a container and the one core Incus gives a VM.
     */
    @Override
    public @NonNull StatsFeed openStats(@NonNull String handle) throws IOException {
        Map<String, Object> config = RawValues.mapOrNull(this.incus.instance(handle).get("expanded_config"));
        Object limit = config == null ? null : config.get(IncusDefinitions.CPU_LIMIT_KEY);
        int cores;
        if (limit instanceof String text && text.matches("\\d+")) {
            cores = Integer.parseInt(text);
        } else if (this.type == IncusWorkloadType.VIRTUAL_MACHINE) {
            cores = 1;
        } else {
            Integer hostCpus = this.incus.resourceTotals().cpus();
            cores = hostCpus == null ? 1 : hostCpus;
        }
        return new IncusStatsFeed(this.incus, handle, this.type, cores, IncusStatsFeed.INTERVAL_MS);
    }

    // -- MemoryPressureSupport ------------------------------------------------

    /** A virtual machine's own kernel says how its work waits for memory, no cgroup of its server: not known here. */
    @Override
    public @Nullable Double memoryStalled(@NonNull InstanceSpec spec, @NonNull HostShell server) throws IOException {
        return this.type == IncusWorkloadType.CONTAINER
            && this.incus.instanceState(spec.handle()).get("pid") instanceof Number first && first.longValue() > 0
            ? MemoryPressureSupport.read(server, first.longValue(), "/lxc\\.payload\\.[^/]*") : null;
    }

    // -- GuestAddressSupport --------------------------------------------------

    @Override
    public @Nullable MainCard mainCard(@NonNull String handle) throws IOException {
        Map<String, Object> definition = this.incus.instance(handle);
        Map<String, Object> config = new LinkedHashMap<>();
        Map<String, Object> devices = new LinkedHashMap<>();
        if (definition.get("expanded_config") instanceof Map<?, ?> map) {
            map.forEach((key, value) -> config.put(String.valueOf(key), value));
        }
        if (definition.get("expanded_devices") instanceof Map<?, ?> map) {
            map.forEach((key, value) -> devices.put(String.valueOf(key), value));
        }
        if (!(devices.get(IncusNetworkPolicy.NIC) instanceof Map<?, ?> nic)) {
            return null;
        }
        return new MainCard(IncusDefinitions.heldMacAddress(config, devices),
            nic.get(IncusLanParent.NICTYPE_KEY) instanceof String type ? type : null,
            nic.get(IncusLanParent.PARENT_KEY) instanceof String parent ? parent : null);
    }

    /**
     * The guest's interfaces out of the daemon's instance state, each with the network its NIC device names, and
     * whether its own system reports anything.
     *
     * AIDEV-NOTE: a VM reports its addresses through its agent (or the bridge's leases); a stopped instance or one
     * whose guest has none yet answers an empty list, never an error. Loopback interfaces and link-local addresses are
     * left out: nobody reaches the guest on them. A VM no agent answers for is reported with {@code processes} -1
     * (Incus 7.3 renderState, measured on daystrom 2026-12-16 for a Windows guest at its desktop): that is the one
     * sign the daemon gives that the system inside reports nothing; a container's processes are always counted.
     */
    @Override
    public @NonNull GuestReport guestAddresses(@NonNull String handle, long timeoutMs)
            throws IOException {
        Map<String, Object> state = this.incus.instanceState(handle, timeoutMs);
        if (!"Running".equalsIgnoreCase(String.valueOf(state.get("status")))
                || !(state.get("network") instanceof Map<?, ?> network)) {
            return new GuestReport(List.of(), false);
        }
        boolean silent = this.type == IncusWorkloadType.VIRTUAL_MACHINE
            && state.get("processes") instanceof Number processes && processes.longValue() < 0;
        Map<String, Object> definition = this.incus.instance(handle, timeoutMs);
        Map<?, ?> devices = definition.get("expanded_devices") instanceof Map<?, ?> map ? map : Map.of();
        Map<?, ?> config = definition.get("expanded_config") instanceof Map<?, ?> map ? map : Map.of();
        List<GuestInterface> interfaces = new ArrayList<>();
        for (Map.Entry<?, ?> entry : network.entrySet()) {
            if (!(entry.getValue() instanceof Map<?, ?> iface) || "loopback".equals(iface.get("type"))) {
                continue;
            }
            List<String> addresses = new ArrayList<>();
            if (iface.get("addresses") instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> address && !"link".equals(address.get("scope"))
                            && address.get("address") != null) {
                        addresses.add(String.valueOf(address.get("address")));
                    }
                }
            }
            String name = String.valueOf(entry.getKey());
            String device = deviceOf(name, iface.get("hwaddr"), devices, config);
            Object nic = device == null ? null : devices.get(device);
            // A NIC on a managed network names it; a NIC on the local network names its host parent.
            Object attached = nic instanceof Map<?, ?> map
                ? (map.get("network") != null ? map.get("network") : map.get("parent")) : null;
            interfaces.add(new GuestInterface(name, attached == null ? "" : String.valueOf(attached),
                List.copyOf(addresses), IncusNetworkPolicy.NIC.equals(device)));
        }
        return new GuestReport(interfaces, silent);
    }

    /**
     * The instance device behind one guest interface: the device of that name (a container's guest names follow its
     * devices), else the NIC whose MAC the daemon recorded for it (a VM's guest names its own, e.g. enp5s0).
     */
    private static @Nullable String deviceOf(@NonNull String guestName, @Nullable Object hwaddr,
                                             @NonNull Map<?, ?> devices, @NonNull Map<?, ?> config) {
        if (devices.get(guestName) instanceof Map<?, ?>) {
            return guestName;
        }
        if (!(hwaddr instanceof String mac) || mac.isBlank()) {
            return null;
        }
        for (Object device : devices.keySet()) {
            if (mac.equalsIgnoreCase(String.valueOf(config.get("volatile." + device + ".hwaddr")))) {
                return String.valueOf(device);
            }
        }
        return null;
    }

    // -- ConsoleStreamSupport -------------------------------------------------

    /** Incus refuses a console operation on a stopped instance: attach must follow start. */
    @Override
    public boolean attachRequiresRunning() {
        return true;
    }

    @Override
    public boolean consoleExclusive() {
        return true;
    }

    @Override
    public @NonNull Console openConsole(@NonNull String handle) throws IOException {
        return this.guest.openConsole(handle);
    }

    @Override
    public @NonNull String consoleTail(@NonNull String handle, int lines) throws IOException {
        return this.guest.consoleTail(handle, lines);
    }

    /** @throws IOException ALWAYS for a stopped workload; see {@link IncusGuestLane#exitCode} */
    @Override
    public @Nullable Integer exitCode(@NonNull String handle) throws IOException {
        return this.guest.exitCode(handle);
    }

    // -- ExecSupport / InstallSupport / AppUpdateSupport ----------------------

    @Override
    public ExecSupport.@NonNull ExecOutcome runExec(@NonNull InstanceSpec spec,
                                                    @NonNull List<String> command,
                                                    ExecSupport.@NonNull ExecOptions options,
                                                    long timeoutMs) throws IOException {
        return this.guest.runExec(spec, command, options, timeoutMs);
    }

    @Override
    public @NonNull FramedExec followExec(@NonNull InstanceSpec spec, @NonNull List<String> command,
                                          ExecSupport.@NonNull ExecOptions options, long deadlineMs,
                                          @NonNull ExecFrames frames, ExecFollowSupport.@NonNull Started started)
            throws IOException {
        return this.followed.follow(spec, command, options, deadlineMs, frames, started);
    }

    @Override
    public ExecFollowSupport.@NonNull ExecReading readExec(@NonNull InstanceSpec spec, @NonNull String execId)
            throws IOException {
        return this.followed.read(spec, execId);
    }

    @Override
    public boolean endExec(@NonNull InstanceSpec spec, @NonNull String execId, @NonNull Duration grace)
            throws IOException {
        return this.followed.end(spec, execId, grace);
    }

    /** The app's command lane, a system container's alone; see {@link IncusCommandLane}. */
    @Override
    public @NonNull FramedExec runCommand(@NonNull InstanceSpec spec, GuestCommandSupport.@NonNull GuestCommand command,
                                          @NonNull ExecFrames frames) throws IOException {
        return this.commands.run(spec, command, frames);
    }

    /** Runs INSIDE the instance's own rootfs; see {@link IncusGuestLane#runInstall}. */
    @Override
    public @NonNull InstallOutcome runInstall(@NonNull InstanceSpec spec,
                                              @NonNull String installImage,
                                              @NonNull String script,
                                              @NonNull Map<String, String> env,
                                              long timeoutMs) throws IOException {
        return this.guest.runInstall(spec, installImage, script, env, timeoutMs);
    }

    @Override
    public InstallSupport.@NonNull InstallOutcome runAppUpdate(@NonNull InstanceSpec spec,
                                                               @NonNull String script,
                                                               @NonNull Map<String, String> env,
                                                               long timeoutMs)
            throws IOException {
        return this.guest.runAppUpdate(spec, script, env, timeoutMs);
    }

    // -- NativeSnapshotSupport ------------------------------------------------

    @Override
    public void createSnapshot(@NonNull InstanceSpec spec, @NonNull String snapshotName)
            throws IOException {
        this.archive.createSnapshot(spec, snapshotName);
    }

    @Override
    public boolean snapshotExists(@NonNull InstanceSpec spec, @NonNull String snapshotName)
            throws IOException {
        return this.archive.snapshotExists(spec, snapshotName);
    }

    @Override
    public void restoreSnapshot(@NonNull InstanceSpec spec, @NonNull String snapshotName)
            throws IOException {
        this.archive.restoreSnapshot(spec, snapshotName);
    }

    @Override
    public @NonNull Map<String, HeldDevice> rowDevices(@NonNull InstanceSpec spec) throws IOException {
        return IncusDeviceLane.ownRowDevicesOf(this.incus.instance(spec.handle()));
    }

    @Override
    public @Nullable Integer snapshotRootDiskGb(@NonNull InstanceSpec spec, @NonNull String snapshotName)
            throws IOException {
        return this.archive.snapshotRootDiskGb(spec, snapshotName);
    }

    @Override
    public void deleteSnapshot(@NonNull InstanceSpec spec, @NonNull String snapshotName)
            throws IOException {
        this.archive.deleteSnapshot(spec, snapshotName);
    }

    @Override
    public long exportBackup(@NonNull InstanceSpec spec, @NonNull Path destination,
                             long maxBytes, boolean withSnapshots) throws IOException {
        return this.archive.exportBackup(spec, destination, maxBytes, withSnapshots);
    }

    @Override
    public @Nullable Long exportBytes(@NonNull InstanceSpec spec) throws IOException {
        return this.archive.exportBytes(spec);
    }

    @Override
    public @Nullable Microcopy judgeExportRoom(@NonNull InstanceSpec spec, @NonNull Microcopy what)
            throws IOException {
        return this.archive.judgeExportRoom(spec, what);
    }

    @Override
    public @NonNull List<ExportedDisk> exportDisks(@NonNull InstanceSpec spec, @NonNull Path directory,
                                                   long maxBytes) throws IOException {
        return this.archive.exportDisks(spec, directory, maxBytes);
    }

    @Override
    public @NonNull List<ImportedDevice> importBackup(@NonNull InstanceSpec spec, @NonNull Path archive,
                                                      @NonNull Map<String, Path> disks, boolean extraNics,
                                                      @NonNull Made made)
            throws IOException {
        return this.archive.importBackup(spec, archive, disks, extraNics, made);
    }

    @Override
    public void keepWayBack(@NonNull InstanceSpec spec, @NonNull String name) throws IOException {
        this.archive.keepWayBack(spec, name);
    }

    @Override
    public void returnTo(@NonNull InstanceSpec spec, @NonNull String name) throws IOException {
        this.archive.returnTo(spec, name);
    }

    @Override
    public @NonNull List<String> wayBackMissing(@NonNull InstanceSpec spec, @NonNull String name) throws IOException {
        return this.archive.wayBackMissing(spec, name);
    }

    @Override
    public void returnSwapped(@NonNull InstanceSpec spec, @NonNull String name) throws IOException {
        this.archive.returnSwapped(spec, name);
    }

    @Override
    public void forgetWayBack(@NonNull InstanceSpec spec, @NonNull String name) throws IOException {
        this.archive.forgetWayBack(spec, name);
    }

    @Override
    public @NonNull GuestFacts guestFacts(@NonNull InstanceSpec spec) throws IOException {
        return this.archive.guestFacts(spec);
    }

    @Override
    public @NonNull BackupHold backupHoldOf(@NonNull InstanceSpec spec, @NonNull String name) throws IOException {
        return this.archive.backupHoldOf(spec, name);
    }

    @Override
    public @NonNull List<String> backupHolds(@NonNull InstanceSpec spec) throws IOException {
        return this.archive.backupHolds(spec);
    }

    @Override
    public void replaceFromBackup(@NonNull InstanceSpec spec, @NonNull Path archive, @NonNull Map<String, Path> disks,
                                  boolean extraNics, @NonNull Made made) throws IOException {
        this.archive.replaceFromBackup(spec, archive, disks, extraNics, made);
    }

    @Override
    public void replaceFromStandIn(@NonNull InstanceSpec spec, @NonNull String standIn,
                                   @NonNull Collection<String> devices, @NonNull Collection<String> stateFiles,
                                   GuestSwap.@NonNull Way way) throws IOException {
        this.archive.replaceFromStandIn(spec, standIn, devices, stateFiles, way);
    }

    @Override
    public GuestSwap.@NonNull Way swapOf(@NonNull InstanceSpec spec, long rootBytes,
                                         @NonNull Map<String, Integer> disksGb,
                                         @NonNull Collection<String> stateFiles) throws IOException {
        return this.archive.swapOf(spec, rootBytes, disksGb, stateFiles);
    }

    @Override
    public @Nullable Long refreshBytes(@NonNull InstanceSpec spec) throws IOException {
        return this.archive.refreshBytes(spec);
    }

    @Override
    public void dropSwapAside(@NonNull String handle) throws IOException {
        this.archive.dropSwapAside(handle);
    }

    @Override
    public void createEmpty(@NonNull InstanceSpec spec, @NonNull Made made) throws IOException {
        this.archive.createEmpty(spec, made);
    }

    @Override
    public @NonNull GuestFolder guestFolder(@NonNull InstanceSpec spec) throws IOException {
        return this.archive.guestFolder(spec);
    }

    @Override
    public @NonNull List<ImportedDevice> copyFrom(@NonNull InstanceSpec source, @NonNull InstanceSpec spec,
                                                  boolean extraNics, @NonNull Made made) throws IOException {
        return this.archive.copyFrom(source, spec, extraNics, made);
    }

    @Override
    public void takeBack(@Nullable String workload, @NonNull List<MadeVolume> volumes) throws IOException {
        // The workload first, as a destroy removes it: it uses the volumes, which the daemon refuses to remove before.
        if (workload != null) {
            destroy(workload);
        }
        this.archive.removeVolumes(volumes);
    }

    @Override
    public @NonNull WorkloadClaim claimOf(@NonNull InstanceSpec spec) throws IOException {
        OwnerLabels.Owner owner = OwnerLabels.parse(spec.ownerLabels());
        if (owner == null) {
            throw new IOException("InstanceSpec '" + spec.handle() + "' carries no valid"
                + " owner labels; an attribution question without an owner has no answer");
        }
        Map<String, Object> existing;
        try {
            existing = this.incus.instance(spec.handle());
        } catch (IncusClient.ApiException e) {
            if (e.isNotFound()) {
                return WorkloadClaim.ABSENT;
            }
            throw e;
        }
        return OwnerLabels.matches(IncusDefinitions.ownerOf(existing), owner)
            ? WorkloadClaim.OURS : WorkloadClaim.FOREIGN;
    }

    /** The reference is null for a workload created from no image (installed from media). */
    @Override
    public @NonNull ImageIdentity imageIdentity(@NonNull InstanceSpec spec)
            throws IOException {
        return new ImageIdentity(spec.imageOrigin().carriesImage() ? spec.image() : null,
            baseImageOf(this.incus.instance(spec.handle())));
    }

    /** The spec's own reference for a guest that stands: a converge never reads it, so the guest keeps its image. */
    @Override
    public @Nullable String ownImage(@NonNull InstanceSpec spec) throws IOException {
        OwnerLabels.Owner owner = OwnerLabels.parse(spec.ownerLabels());
        return owner == null || ownedExisting(spec.handle(), owner) == null ? null : spec.image();
    }

    /**
     * The image fingerprint a daemon instance object says it was created from.
     *
     * @return {@code volatile.base_image}, or null when the daemon names none
     */
    public static @Nullable String baseImageOf(@NonNull Map<String, Object> instance) {
        return instance.get("config") instanceof Map<?, ?> config
            && config.get("volatile.base_image") instanceof String fingerprint
            ? fingerprint : null;
    }

    // -- ImagePublishSupport --------------------------------------------------

    /** @throws IOException for a RUNNING or absent workload; see {@link IncusArchiveLane#publishImage} */
    @Override
    public @NonNull String publishImage(@NonNull InstanceSpec spec, @NonNull String alias,
                                        @Nullable String description) throws IOException {
        return this.archive.publishImage(spec, alias, description);
    }

    // -- DeviceAttachSupport --------------------------------------------------

    /** The daemon-side custom-volume name of one device (handle-scoped, collision-free). */
    public static @NonNull String volumeNameOf(@NonNull InstanceSpec spec,
                                               @NonNull String deviceName) {
        return volumeNameOf(spec.handle(), deviceName);
    }

    /** {@link #volumeNameOf(InstanceSpec, String)} by the workload's handle. */
    static @NonNull String volumeNameOf(@NonNull String handle, @NonNull String deviceName) {
        return handle + "-" + deviceName;
    }

    @Override
    public void ensureDisk(@NonNull InstanceSpec spec, @NonNull String deviceName, int sizeGb)
            throws IOException {
        this.devices.ensureDisk(spec, deviceName, sizeGb);
    }

    @Override
    public void resizeDisk(@NonNull InstanceSpec spec, @NonNull String deviceName, int sizeGb)
            throws IOException {
        this.devices.resizeDisk(spec, deviceName, sizeGb);
    }

    @Override
    public void ensureNic(@NonNull InstanceSpec spec, @NonNull String deviceName)
            throws IOException {
        this.devices.ensureNic(spec, deviceName);
    }

    /** The boot-order policy is encoded in {@link IncusDeviceLane#ensureCdrom}. */
    @Override
    public void ensureCdrom(@NonNull InstanceSpec spec, @NonNull String deviceName,
                            @NonNull String mediaVolume) throws IOException {
        this.devices.ensureCdrom(spec, deviceName, mediaVolume);
    }

    /** A card's further functions are written with it ({@link IncusDeviceLane#ensureServerDevice}). */
    @Override
    public void ensureServerDevice(@NonNull InstanceSpec spec, @NonNull String deviceName,
                                   @NonNull GivenDevice device) throws IOException {
        this.devices.ensureServerDevice(spec, deviceName, device);
    }

    @Override
    public void removeDevice(@NonNull InstanceSpec spec, @NonNull String deviceName,
                             boolean hasVolume) throws IOException {
        this.devices.removeDevice(spec, deviceName, hasVolume);
    }

    @Override
    public void deleteVolumes(@NonNull InstanceSpec spec, @NonNull List<String> deviceNames)
            throws IOException {
        this.devices.deleteVolumes(spec, deviceNames);
    }

    @Override
    public @Nullable Integer diskSizeGb(@NonNull InstanceSpec spec, @NonNull String deviceName)
            throws IOException {
        return this.devices.diskSizeGb(spec, deviceName);
    }

    /**
     * The pool the default profile's root disk lives on, for host-scoped callers with only a
     * client (the install-media surface): ONE authority on which pool is ours, so the media
     * lane and the device lane can never place volumes in different pools.
     */
    public static @NonNull String managedPoolNameOf(@NonNull IncusClient incus)
            throws IOException {
        return IncusDefinitions.managedPoolName(incus);
    }

    /** The server's name as a refusal says it; a runtime made without one is this machine's own daemon. */
    @NonNull String serverLabel() {
        return this.serverName == null ? "local" : this.serverName;
    }

    /** @return the server record's name this runtime drives, null for a daemon no record names */
    @Nullable String serverName() {
        return this.serverName;
    }

    /**
     * Refuse a workload whose pool the daemon does not hold, or whose pool has no room for its declared root disk and
     * the {@code landing} data disks not made there yet ({@link IncusDeviceLane#requirePlaceable}).
     */
    void requirePlaceable(@NonNull InstanceSpec spec, @NonNull Collection<String> landing) throws IOException {
        this.devices.requirePlaceable(spec, landing);
    }

    /**
     * Refuse a backup landed as the container {@code landed} that the root's size standing after its replace would not
     * hold ({@link IncusDeviceLane#requireRootHolds}).
     */
    void requireRootHolds(@NonNull InstanceSpec spec, @NonNull Map<String, Object> before, @NonNull String landed)
            throws IOException {
        this.devices.requireRootHolds(spec, before, landed);
    }

    // -- PtySupport -------------------------------------------------------------

    /** Every Incus daemon serves an interactive exec; whether the guest answers is the open's question. */
    @Override
    public boolean supportsPty() {
        return true;
    }

    @Override
    public PtySupport.@NonNull PtySession openPty(@NonNull InstanceSpec spec, @NonNull List<String> command,
                                                  int cols, int rows) throws IOException {
        return this.guest.openPty(spec, command, cols, rows);
    }

    // -- InstanceFileSupport ----------------------------------------------------

    /** A system container or a virtual machine is one whole system, browsed from its own root. */
    @Override
    public boolean browsesWholeTree() {
        return true;
    }

    @Override
    public @NonNull List<Entry> listDirectory(@NonNull String handle, @NonNull String path, int maxEntries)
            throws IOException {
        return this.files.listDirectory(handle, path, maxEntries);
    }

    @Override
    public @NonNull Entry stat(@NonNull String handle, @NonNull String path) throws IOException {
        return this.files.stat(handle, path);
    }

    @Override
    public byte @NonNull [] readFile(@NonNull String handle, @NonNull String path, long maxBytes)
            throws IOException {
        return this.files.readFile(handle, path, maxBytes);
    }

    @Override
    public long readFileTo(@NonNull String handle, @NonNull String path, @NonNull Path out, long maxBytes)
            throws IOException {
        return this.files.readFileTo(handle, path, out, maxBytes);
    }

    @Override
    public <T> T readFileThrough(@NonNull String handle, @NonNull String path, long maxBytes,
                                 @NonNull StreamRead<T> reading) throws IOException {
        return this.files.readFileThrough(handle, path, maxBytes, reading);
    }

    @Override
    public void writeFile(@NonNull String handle, @NonNull String path, byte @NonNull [] content,
                          @NonNull String mode, @NonNull Map<String, String> ownerLabels) throws IOException {
        this.files.writeFile(handle, path, content, mode, ownerLabels);
    }

    @Override
    public void writeFileFrom(@NonNull String handle, @NonNull String path, @NonNull Path source,
                              @NonNull String mode, @NonNull Map<String, String> ownerLabels) throws IOException {
        this.files.writeFileFrom(handle, path, source, mode, ownerLabels);
    }

    @Override
    public void writeFileStreamed(@NonNull String handle, @NonNull String path, @NonNull InputStream body, long size,
                                  @NonNull String mode, @NonNull Map<String, String> ownerLabels) throws IOException {
        this.files.writeFileStreamed(handle, path, body, size, mode, ownerLabels);
    }

    @Override
    public void setMode(@NonNull String handle, @NonNull String path, @NonNull String mode,
                        @NonNull Map<String, String> ownerLabels) throws IOException {
        this.files.setMode(handle, path, mode, ownerLabels);
    }

    @Override
    public void setModified(@NonNull String handle, @NonNull String path, long epochSeconds,
                            @NonNull Map<String, String> ownerLabels) throws IOException {
        this.files.setModified(handle, path, epochSeconds, ownerLabels);
    }

    @Override
    public void makeDirectory(@NonNull String handle, @NonNull String path,
                              @NonNull Map<String, String> ownerLabels) throws IOException {
        this.files.makeDirectory(handle, path, ownerLabels);
    }

    @Override
    public void rename(@NonNull String handle, @NonNull String from, @NonNull String to,
                       @NonNull Map<String, String> ownerLabels) throws IOException {
        this.files.rename(handle, from, to, ownerLabels);
    }

    @Override
    public void delete(@NonNull String handle, @NonNull String path, boolean recursive,
                       @NonNull Map<String, String> ownerLabels) throws IOException {
        this.files.delete(handle, path, recursive, ownerLabels);
    }

    @Override
    public void unpack(@NonNull String handle, @NonNull String directory, ArchiveTree.@NonNull Reader tree,
                       @NonNull Map<String, String> ownerLabels, @NonNull LongConsumer progress) throws IOException {
        this.files.unpack(handle, directory, tree, ownerLabels, progress);
    }

    @Override
    public <T> T readTree(@NonNull String handle, @NonNull String directory, long maxBytes,
                          @NonNull TreeRead<T> reading) throws IOException {
        return this.files.readTree(handle, directory, maxBytes, reading);
    }

    /**
     * The existing same-named instance when the daemon attributes it to this record;
     * null when absent, a refusal when foreign.
     */
    private @Nullable Map<String, Object> ownedExisting(@NonNull String handle,
                                                        OwnerLabels.@NonNull Owner owner)
            throws IOException {
        Map<String, Object> existing;
        try {
            existing = this.incus.instance(handle);
        } catch (IncusClient.ApiException e) {
            if (e.isNotFound()) {
                return null;
            }
            throw e;
        }
        OwnerLabels.Owner actual = IncusDefinitions.ownerOf(existing);
        if (!OwnerLabels.matches(actual, owner)) {
            throw new IOException("REFUSED to replace instance '" + handle + "': the daemon"
                + " does not attribute it to this record ("
                + IncusDefinitions.foreignOwner(actual)
                + "). A same-named foreign instance is a name collision, not a leftover.");
        }
        return existing;
    }

    // -- FileStagingSupport -----------------------------------------------------

    /**
     * A system container's files are written through the daemon's sftp, running or stopped, so before its first start
     * as a Docker app's are.
     *
     * AIDEV-NOTE: a virtual machine is refused: its disk is reached only through its agent, which answers only while
     * the machine runs, so nothing can be in place before it starts ({@link #stagesFiles} says so first).
     *
     * @throws IOException for a virtual machine, a foreign instance, or a write the daemon refuses
     */
    @Override
    public void stageFiles(@NonNull String handle, @NonNull List<FileStagingSupport.StagedFile> staged,
                           @NonNull Map<String, String> ownerLabels) throws IOException {
        if (staged.isEmpty()) {
            return;
        }
        if (!this.stagesFiles()) {
            throw new IOException("A virtual machine's files are written only through its agent while it runs,"
                + " so Hohenheim cannot place files in '" + handle + "' before it starts");
        }
        this.files.stage(handle, staged, ownerLabels);
    }

    /** @return true for a system container; a virtual machine's files wait for its agent */
    @Override
    public boolean stagesFiles() {
        return this.type == IncusWorkloadType.CONTAINER;
    }

    /**
     * Gives the guest a card it joins with, takes one off, or rewrites it keeping what the daemon added to it (its
     * hardware address, its ceilings, a name a hand configuration relies on), through the one read-modify-write of a
     * definition; Incus hot-plugs the change into a running guest. A MANAGED card is set up inside the guest
     * ({@link IncusGuestCards}) when it joins or comes under management: judged before the device changes, written
     * after, the device put back as it was when the writing fails. A managed card leaving is brought down and its
     * files go before the device does. A card Hohenheim does not manage is never touched inside the guest.
     *
     * AIDEV-NOTE: a card given at once carries the ceilings the guest's eth0 carries, as every NIC of it does at a
     * converge. A rewrite of a card that stays (a gateway's place) changes nothing inside the guest: its files name
     * no part a rewrite changes.
     *
     * AIDEV-NOTE: a virtual machine is set up inside only while it runs with its agent answering and Linux inside
     * ({@link #reachedInside}); its card's link file is written after the device exists, which gives its hardware
     * address. Any other VM joining gets its device alone, unmanaged, and the outcome {@link GuestCardOutcome#BY_HAND},
     * its operator told what to set (OwnNetworks); an operator's manage of a card in a VM not reached is refused before
     * anything changes; a card leaving one leaves its files there, which name a device no longer present.
     *
     * AIDEV-NOTE: a managed card leaving is brought down and its files removed BEFORE its device goes, as ifupdown
     * needs the device to take it down; a device edit the daemon then refuses sets the card up again from the cards
     * the guest still holds, so a failure leaves the card working, in a container and a VM alike (W2b).
     *
     * AIDEV-NOTE: a virtual machine's OTHER managed card Hohenheim never set up there (one joined before W2) stays its
     * operator's here too, as a settle leaves it ({@link #settleCards}).
     */
    @Override
    public @NonNull GuestCardOutcome changeCard(@NonNull String handle, @Nullable NetworkCard was,
                                                @Nullable NetworkCard now, @NonNull List<NetworkCard> after)
            throws IOException {
        NetworkCard named = was != null ? was : now;
        if (named == null || was == null && named.takesWayOut()) {
            return GuestCardOutcome.NONE;
        }
        String key = named.takesWayOut() ? IncusNetworkPolicy.NIC : named.bridge();
        boolean machine = this.type == IncusWorkloadType.VIRTUAL_MACHINE;
        boolean inside = now != null ? now.setUpInside() && (was == null || !was.managed()) : was.setUpInside();
        try {
            ContainerState state = inside ? status(handle).state() : ContainerState.ABSENT;
            boolean byHand = machine && state != ContainerState.ABSENT && !this.reachedInside(handle);
            if (byHand && was != null && now != null) {
                throw GuestCardRefused.of(GuestCardRefused.key("guest_card_not_reached").withArg("card",
                    now.guestName()), "REFUSED (guest_card_not_reached) for " + now.guestName() + " in '" + handle
                    + "'");
            }
            NetworkCard given = byHand && now != null ? now.withManaged(false) : now;
            boolean judged = state != ContainerState.ABSENT && !byHand;
            List<NetworkCard> held = judged && machine ? this.othersAsFound(handle, named, after) : after;
            IncusGuestCards.Plan plan = judged ? this.guestCards.judge(handle, held, machine) : null;
            if (plan != null && now == null) {
                this.guestCards.apply(plan, state == ContainerState.RUNNING, this.macsOf(handle, held));
            }
            Object[] before = {null};
            try {
                this.editCard(handle, key, was, given, before);
            } catch (IOException | RuntimeException failed) {
                if (plan != null && now == null) {
                    this.restoreLeaving(handle, was, held, machine, state == ContainerState.RUNNING);
                }
                throw failed;
            }
            if (byHand && now != null) {
                Blast.log("GUEST CARDS:", handle, "is not reached inside; card", now.guestName(), "is set up by hand");
                return GuestCardOutcome.BY_HAND;
            }
            if (plan == null || now == null) {
                return GuestCardOutcome.NONE;
            }
            try {
                return this.guestCards.apply(plan, status(handle).state() == ContainerState.RUNNING,
                    this.macsOf(handle, held));
            } catch (IOException | RuntimeException failed) {
                this.putBackDevice(handle, key, before[0]);
                throw failed;
            }
        } catch (IncusClient.ApiException refused) {
            if (!refused.isNotFound()) {
                throw refused;
            }
            return GuestCardOutcome.NONE;
        }
    }

    /** @return {@code after}, each card but {@code changed} managed only where Hohenheim set it up in the machine before */
    private @NonNull List<NetworkCard> othersAsFound(@NonNull String handle, @NonNull NetworkCard changed,
                                                     @NonNull List<NetworkCard> after) throws IOException {
        List<NetworkCard> asFound = this.guestCards.setUpBefore(handle, after);
        List<NetworkCard> held = new ArrayList<>();
        for (int index = 0; index < after.size(); index++) {
            boolean itself = after.get(index).bridge().equals(changed.bridge());
            held.add(itself ? after.get(index) : asFound.get(index));
        }
        return held;
    }

    /** The one read-modify-write of a definition {@link #changeCard} makes; {@code before} receives the held device. */
    private void editCard(@NonNull String handle, @NonNull String key, @Nullable NetworkCard was,
                          @Nullable NetworkCard now, @Nullable Object @NonNull [] before) throws IOException {
        this.incus.editInstance(handle, (config, devices) -> {
            Object held = devices.get(key);
            before[0] = held;
            if (was == null) {
                if (held == null) {
                    Map<String, Object> device = Objects.requireNonNull(now).incusDevice();
                    if (devices.get(IncusNetworkPolicy.NIC) instanceof Map<?, ?> main) {
                        for (String limit : List.of("limits.ingress", "limits.egress")) {
                            if (main.get(limit) != null) {
                                device.put(limit, main.get(limit));
                            }
                        }
                    }
                    devices.put(key, device);
                }
                return;
            }
            if (!(held instanceof Map<?, ?> heldCard) || !was.bridge().equals(heldCard.get("network"))) {
                return;
            }
            if (now == null) {
                devices.remove(key);
                return;
            }
            Map<String, Object> next = new LinkedHashMap<>();
            heldCard.forEach((name, value) -> next.put(String.valueOf(name), value));
            next.putAll(now.incusDevice());
            devices.put(key, next);
        });
    }

    /**
     * Sets a leaving managed card up inside its guest again, from the cards the guest holds with it, after the daemon
     * refused to take its device off; what cannot be set up again is logged beside the refusal thrown.
     */
    private void restoreLeaving(@NonNull String handle, @NonNull NetworkCard was, @NonNull List<NetworkCard> after,
                                boolean machine, boolean running) {
        List<NetworkCard> held = new ArrayList<>(after);
        held.add(was);
        try {
            this.guestCards.apply(this.guestCards.judge(handle, held, machine), running, this.macsOf(handle, held));
        } catch (IOException | RuntimeException failed) {
            Blast.log("GUEST CARDS:", handle, "could not set card", was.guestName(), "up again after its device"
                + " stayed -", failed.getMessage());
        }
    }

    /** Puts one device back as the definition held it, absent for null; one that cannot be is logged, never thrown. */
    private void putBackDevice(@NonNull String handle, @NonNull String key, @Nullable Object held) {
        try {
            this.incus.editInstance(handle, (config, devices) -> {
                if (held == null) {
                    devices.remove(key);
                } else {
                    devices.put(key, held);
                }
            });
        } catch (IOException | RuntimeException failed) {
            Blast.log("GUEST CARDS:", handle, "kept device", key, "its guest was not set up for -",
                failed.getMessage());
        }
    }
}
