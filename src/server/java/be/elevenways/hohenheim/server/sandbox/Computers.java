package be.elevenways.hohenheim.server.sandbox;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.instance.GuestNetworkMode;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.FreeNames;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SandboxModel;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.files.FileRoot;
import be.elevenways.hohenheim.server.files.InstanceFiles;
import be.elevenways.hohenheim.server.instance.InstanceCapacity;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.MoveWork;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.network.OwnNetworkMachine;
import be.elevenways.hohenheim.server.runtime.ExecFrames;
import be.elevenways.hohenheim.server.runtime.FramedExec;
import be.elevenways.hohenheim.server.runtime.GuestCannotHold;
import be.elevenways.hohenheim.server.runtime.GuestCommandSupport;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.GuestUnreachable;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.lease.Lease;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.security.SystemPurpose;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * THE computers of an app: sandboxes of the computer tier, each a system container of its own that the app owns
 * (instances.owner_app_id), written, started, stopped and removed through the instance service, run as Hohenheim's own
 * computers purpose.
 *
 * AIDEV-NOTE: a computer's confinement is Hohenheim's, never the app's: unprivileged, no nesting, its own range of user
 * numbers, the installation's process limit, a root disk size and a network mode behind the isolation ACL, each written
 * at its make and refused on any later save of the record (requireConfined), and its owner link is written by this
 * class alone. Its memory is held of the app's running-memory allowance while it runs (its row starting or ready, or
 * its record's guest running, which an operator's start makes so); its system container books its own memory on its
 * server (InstanceCapacity), so its sandbox row charges nothing to the server's sandbox ledger.
 *
 * AIDEV-NOTE: the app's key reaches its computers only: the system container's record has no project and no grant, so
 * no tenant, the owner app's own people included, reads or writes it through the app routes or tools; an operator
 * sees and works it as any Incus guest, within requireConfined.
 *
 * AIDEV-NOTE: a row's state is what its guest's server last said, never a guess: a start stamps its own time, and a
 * start that failed or never ended is settled by reading the guest (settleFromGuest).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class Computers {

    /** Where a relative file path lands and a command starts that names no directory: root's home. */
    public static final String HOME = "/root";

    /** What a computer's runtime column holds: the instance kind its system container is. */
    public static final String RUNTIME = "system_container";

    /** The least memory a computer is made with: below it a whole Linux system does not boot. */
    public static final int MIN_MEMORY_MB = 128;

    private static final int MAX_MEMORY_MB = 262144;
    private static final int MAX_DISK_GB = 100000;

    /** What Incus answers a create when root's delegated range of user numbers has no room for one more guest. */
    private static final String NO_ISOLATED_RANGE_WORDS = "uid/gid";

    /**
     * Hohenheim's own authority over an app's computers, which the app's key reaches no operation of.
     *
     * AIDEV-NOTE: declared here, private, because the owner link is written under it alone (requireConfined refuses
     * any other writer of instances.owner_app_id): no other class can run as it.
     */
    private static final SystemPurpose PURPOSE = SystemPurpose.declare(HohenheimIds.id("computers"),
        HohenheimSources.ADMIN_ACCESS);

    private Computers() {
    }

    // -- making ----------------------------------------------------------------

    /**
     * Makes a computer for the app: its row within the app's computer allowance, then its system container on the
     * Incus host of the app's own machine, started, all under the app's lease.
     *
     * @throws DomainRefusal SANDBOX_KEY_REFUSED, SANDBOX_TIER_NOT_ALLOWED, SANDBOX_INPUT_REFUSED,
     *                       SANDBOX_IMAGE_NOT_ALLOWED, SANDBOX_NO_INCUS_HERE, SANDBOX_BUDGET_REACHED,
     *                       SANDBOX_DISK_BUDGET_REACHED, or SANDBOX_UNAVAILABLE when its running memory has no room or
     *                       its server could not make or start it
     */
    static @NonNull Row make(@NonNull Row app, @NonNull Map<?, ?> sent, @NonNull SandboxNetwork network) {
        Long memory = Sandboxes.wholeIn(sent.get("memory_mb"), MIN_MEMORY_MB, MAX_MEMORY_MB);
        if (memory == null) {
            throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED, "sandbox_computer_memory_range",
                Map.of("min", MIN_MEMORY_MB, "max", MAX_MEMORY_MB));
        }
        Long disk = Sandboxes.wholeIn(sent.get("disk_gb"), 1, MAX_DISK_GB);
        if (disk == null) {
            throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED, "sandbox_disk_range",
                Map.of("max", MAX_DISK_GB));
        }
        String asked = sent.get("image") instanceof String image ? image : null;
        int appId = app.get(InstanceModel.ID);
        return Sandboxes.holdingApp(appId, Sandboxes.MAKE_WAIT_SECONDS, () -> {
            if (!SandboxKeys.holdsAccess(appId)) {
                throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_KEY_REFUSED, "sandbox_key_refused", null);
            }
            Row live = Sandboxes.liveApp(appId);
            SandboxBudget budget = live == null ? null : SandboxBudget.of(live);
            if (budget == null || !SandboxTiers.COMPUTER.allowedBy(budget)) {
                throw tierNotAllowed();
            }
            Microcopy moving = MoveWork.refusal(live);
            if (moving != null) {
                throw new DomainRefusal(HohenheimRefusalReason.SANDBOX_UNAVAILABLE, "the app is moving", moving);
            }
            String image = budget.resolveComputerImage(asked);
            if (image == null) {
                throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_IMAGE_NOT_ALLOWED, "sandbox_image_not_allowed",
                    Map.of("image", asked == null ? "" : asked));
            }
            Row incus = incusOf(live);
            if (incus == null) {
                throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_NO_INCUS_HERE, "sandbox_no_incus_here", null);
            }
            // The count and the disk are the app's computers' records, so a record no row names is counted too.
            List<Row> owned = ownedBy(List.of(appId));
            if (owned.size() >= budget.computers()) {
                throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_BUDGET_REACHED, "sandbox_computers_reached",
                    Map.of("count", owned.size(), "max_count", budget.computers()));
            }
            int diskUsed = 0;
            for (Row computer : owned) {
                diskUsed += diskOf(computer);
            }
            boolean tooLarge = budget.largestDiskGb() > 0 && disk > budget.largestDiskGb();
            if (tooLarge || diskUsed + disk > budget.diskGb()) {
                throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_DISK_BUDGET_REACHED,
                    "sandbox_disk_budget_reached", Map.of("disk", disk, "used", diskUsed, "max", budget.diskGb(),
                        "largest", budget.largestDiskGb() > 0 ? budget.largestDiskGb() : budget.diskGb()));
            }
            requireRunningRoom(appId, null, memory.intValue(), budget);
            // Read before the row is written: a folder of another app or at a refused path costs no computer.
            List<SandboxFolders.Attach> folders = SandboxFolders.asked(appId, sent.get("folders"));
            Row sandbox = book(appId, incus, image, memory.intValue(), disk.intValue(), network);
            // Held from the row's first write until the make answers, so the sweep never settles or removes a
            // computer being made, however long its start takes (removeUnlessInUse, settleUnlessInUse).
            Lease use = Sandboxes.leases().tryAcquire(Sandboxes.useKey(sandbox));
            if (use == null) {
                Models.get(SandboxModel.class).delete(sandbox);
                throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_BUSY, "sandbox_busy", null);
            }
            try (use) {
                return madeHolding(live, sandbox, incus, image, memory.intValue(), disk.intValue(), network, folders);
            }
        });
    }

    /**
     * Writes and starts the computer of a booked row, its uses of the app's folders written with its record so its
     * first start mounts them; its caller holds the app's lease and the row's use lease.
     */
    private static @NonNull Row madeHolding(@NonNull Row live, @NonNull Row sandbox, @NonNull Row incus,
                                            @NonNull String image, int memoryMb, int diskGb,
                                            @NonNull SandboxNetwork network,
                                            @NonNull List<SandboxFolders.Attach> folders) {
        int computerId;
        try {
            // The record and the row's link to it are one write: a make cut short between them leaves neither.
            computerId = Models.get(SandboxModel.class).getResolvedDatasource().inTransaction(() -> {
                int made = createInstance(live, sandbox, incus, image, memoryMb, diskGb, network);
                sandbox.set(SandboxModel.COMPUTER_ID, made);
                Models.get(SandboxModel.class).save(sandbox);
                if (!folders.isEmpty()) {
                    SandboxFolders.attach(made, live.get(InstanceModel.ID), folders);
                }
                return made;
            });
        } catch (RuntimeException failed) {
            sandbox.set(SandboxModel.COMPUTER_ID, null);
            Models.get(SandboxModel.class).delete(sandbox);
            throw startRefusal(failed, sandbox, incus);
        }
        try {
            power(computerId, Computers::startNow);
        } catch (RuntimeException failed) {
            DomainRefusal refused = startRefusal(failed, sandbox, incus);
            // A computer whose first start failed holds nothing of the app's: it goes, its disk with it.
            remove(sandbox);
            throw refused;
        }
        sandbox.set(SandboxModel.STATE, SandboxModel.STATE_READY);
        sandbox.set(SandboxModel.LAST_USED_AT, Now.instant());
        return Models.get(SandboxModel.class).save(sandbox);
    }

    /** Writes the computer's row, starting; its caller holds the app's lease. */
    private static @NonNull Row book(int appId, @NonNull Row incus, @NonNull String image, int memoryMb, int diskGb,
                                     @NonNull SandboxNetwork network) {
        Row row = new Row();
        row.set(SandboxModel.INSTANCE_ID, appId);
        row.set(SandboxModel.SERVER_ID, incus.get(HostModel.ID));
        row.set(SandboxModel.TIER, SandboxTiers.COMPUTER.token());
        row.set(SandboxModel.RUNTIME, RUNTIME);
        row.set(SandboxModel.IMAGE, image);
        row.set(SandboxModel.MEMORY_MB, memoryMb);
        row.set(SandboxModel.CPU_PERCENT, SandboxLimits.fromSettings().cpuPercent());
        row.set(SandboxModel.PIDS, processLimit());
        row.set(SandboxModel.WORK_MB, 0);
        row.set(SandboxModel.DISK_GB, diskGb);
        row.set(SandboxModel.NETWORK, network.token());
        row.set(SandboxModel.STATE, SandboxModel.STATE_STARTING);
        row.set(SandboxModel.MEMORY_KILLS, 0);
        row.set(SandboxModel.LAST_USED_AT, Now.instant());
        return Models.get(SandboxModel.class).save(row);
    }

    /**
     * Writes the computer's system container record as Hohenheim, confined, on the Incus host given and the network's
     * mode, owned by its app from its first write; its caller holds the transaction that links its row to it.
     *
     * AIDEV-NOTE: written as the record, not through the operator's create operation (AppKindWrites): that create
     * re-reads the new record through the instances resource under its caller's scope, and the record-capability
     * walk answers ANONYMOUS for any caller without an account (RecordCapabilities.decideWholeModel) before its admin
     * bypass, so a system caller's create is refused as out of scope. The record's own write rules still judge this
     * write (InstanceDeclarations, requireConfined among them, capacity and image policy), as they judge the
     * create's; start, stop and delete go through the instance service (see power).
     *
     * AIDEV-NOTE: no backup storage is copied: a computer's backups go where its owner app's go, read at each backup
     * (InstanceBackups.targetOf).
     *
     * @return its record's id
     */
    private static int createInstance(@NonNull Row app, @NonNull Row sandbox, @NonNull Row incus,
                                      @NonNull String image, int memoryMb, int diskGb,
                                      @NonNull SandboxNetwork network) {
        GuestNetworkMode mode = Objects.requireNonNull(network.guestMode(),
            "a computer is put only on a network a system container takes");
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put(SystemContainerKind.IMAGE.getName(), SandboxBudget.remoteless(image));
        settings.put(SystemContainerKind.MEMORY_LIMIT_MB.getName(), memoryMb);
        settings.put(SystemContainerKind.ROOT_DISK_GB.getName(), diskGb);
        settings.put(SystemContainerKind.CPU_LIMIT.getName(), sandbox.get(SandboxModel.CPU_PERCENT) / 100.0);
        settings.put(SystemContainerKind.PRIVILEGED_FLAG.getName(), false);
        settings.put(SystemContainerKind.NESTING.getName(), false);
        settings.put(SystemContainerKind.ISOLATED_IDS.getName(), true);
        settings.put(SystemContainerKind.PROCESS_LIMIT.getName(), processLimit());
        settings.put(GuestNetworkMode.SETTING, mode.token());
        return asComputers(system -> {
            InstanceModel instances = Models.get(InstanceModel.class);
            Row row = instances.createEmptyRow();
            row.set(InstanceModel.NAME, freeName(app));
            row.set(InstanceModel.KIND, SystemContainerKind.ID.toString());
            row.set(InstanceModel.HOST_ID, incus.get(HostModel.ID));
            row.set(InstanceModel.OWNER_APP_ID, app.get(InstanceModel.ID));
            row.set(InstanceModel.SETTINGS, settings);
            instances.save(row);
            return row.get(InstanceModel.ID);
        });
    }

    /** @return the root disk a computer's record declares, in GB; 0 when it declares none */
    private static int diskOf(@NonNull Row computer) {
        Integer disk = RawValues.positiveInt(InstanceModel.settingsOf(computer)
            .get(SystemContainerKind.ROOT_DISK_GB.getName()));
        return disk == null ? 0 : disk;
    }

    /** @return the first of {@code <app>-computer}, {@code <app>-computer-2}, ... no record carries, trashed included */
    private static @NonNull String freeName(@NonNull Row app) {
        InstanceModel instances = Models.get(InstanceModel.class);
        return FreeNames.firstFree(app.get(InstanceModel.NAME) + "-computer", "-",
            name -> instances.find().withTrashed().where(InstanceModel.NAME.eq(name)).first() != null);
    }

    /** @return the Incus host row of the app's own machine, null when that machine runs no Incus Hohenheim knows */
    public static @Nullable Row incusOf(@NonNull Row app) {
        Integer serverId = app.get(InstanceModel.HOST_ID);
        Row server = serverId == null ? null : Models.get(HostModel.class).findById(serverId);
        return server == null ? null : OwnNetworkMachine.of(server).incus();
    }

    // -- starting and stopping -------------------------------------------------

    /**
     * Starts a stopped computer for its app, within the app's running-memory allowance.
     *
     * @throws DomainRefusal SANDBOX_BUSY while a command or file holds it, SANDBOX_TIER_NOT_ALLOWED once its app's
     *                       allowance went, SANDBOX_UNAVAILABLE without room
     */
    static @NonNull Row start(@NonNull Row sandbox) {
        try (Lease ignored = Sandboxes.use(sandbox)) {
            Row stored = reread(sandbox);
            observe(stored);
            ensureRunning(stored, true);
            return stored;
        }
    }

    /**
     * Makes a computer's uses of its app's folders exactly those asked, under the app's lease; a running computer
     * takes the change at its next start, as every app takes a changed folder.
     *
     * @throws DomainRefusal SANDBOX_GONE for one being removed, SANDBOX_INPUT_REFUSED, SANDBOX_FOLDER_NOT_FOUND
     */
    static void changeFolders(@NonNull Row sandbox, @Nullable Object asked) {
        int appId = sandbox.get(SandboxModel.INSTANCE_ID);
        Sandboxes.holdingApp(appId, Sandboxes.MAKE_WAIT_SECONDS, () -> {
            Row stored = reread(sandbox);
            if (SandboxModel.STATE_REMOVING.equals(stored.get(SandboxModel.STATE))) {
                throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_GONE, "sandbox_gone", null);
            }
            List<SandboxFolders.Attach> folders = SandboxFolders.asked(appId, asked);
            SandboxFolders.attach(computerIdOf(stored), appId, folders);
            return null;
        });
    }

    /**
     * Stops a running computer: its disk stays, its memory goes back to its app's allowance.
     *
     * @throws DomainRefusal SANDBOX_BUSY while a command or file holds it or it is starting, SANDBOX_UNAVAILABLE when
     *                       its server could not stop it
     */
    static @NonNull Row stop(@NonNull Row sandbox) {
        try (Lease ignored = Sandboxes.use(sandbox)) {
            Row stored = reread(sandbox);
            if (SandboxModel.STATE_STARTING.equals(stored.get(SandboxModel.STATE))) {
                throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_BUSY, "sandbox_starting", null);
            }
            observe(stored);
            stopHeld(stored);
            return stored;
        }
    }

    /**
     * Stops a computer nothing uses whose guest runs, whatever its row said: what the app's withdrawal and the idle
     * sweep do.
     *
     * @return whether it is stopped now; false while a command, file, start or removal holds it, or its server did not
     *         stop it
     */
    static boolean stopUnlessInUse(@NonNull Row sandbox) {
        Lease lease = Sandboxes.leases().tryAcquire(Sandboxes.useKey(sandbox));
        if (lease == null) {
            return false;
        }
        try (lease) {
            Row stored = Models.get(SandboxModel.class).findById(sandbox.get(SandboxModel.ID));
            if (stored == null) {
                return true;
            }
            if (!cached(stored)) {
                return false;
            }
            observe(stored);
            stopHeld(stored);
            return true;
        } catch (DomainRefusal unstopped) {
            return false;
        }
    }

    /**
     * Corrects a computer's row from its guest, read now, unless nothing uses it; what the sweep does to a row its
     * record disagrees with.
     *
     * @return whether its state changed
     */
    private static boolean observeUnlessInUse(@NonNull Row sandbox) {
        Lease lease = Sandboxes.leases().tryAcquire(Sandboxes.useKey(sandbox));
        if (lease == null) {
            return false;
        }
        try (lease) {
            Row stored = Models.get(SandboxModel.class).findById(sandbox.get(SandboxModel.ID));
            if (stored == null) {
                return false;
            }
            Object before = stored.get(SandboxModel.STATE);
            observe(stored);
            return !Objects.equals(before, stored.get(SandboxModel.STATE));
        }
    }

    /**
     * The computer as its guest is now, for a read: corrected from its guest when nothing uses it, else as stored (a
     * command, file or start holding it is Hohenheim at work, which writes what it did).
     */
    static @NonNull Row observed(@NonNull Row sandbox) {
        Lease lease = Sandboxes.leases().tryAcquire(Sandboxes.useKey(sandbox));
        if (lease == null) {
            return sandbox;
        }
        try (lease) {
            Row stored = Models.get(SandboxModel.class).findById(sandbox.get(SandboxModel.ID));
            if (stored == null) {
                return sandbox;
            }
            observe(stored);
            return stored;
        }
    }

    /**
     * Corrects a ready or stopped row from its guest, read now; its caller holds the use lease.
     *
     * AIDEV-NOTE: ready and stopped are a cache of the guest, which an operator starts and stops through its record
     * and the guest itself can power off; only starting and removing are Hohenheim's own words, written while it acts
     * under the use lease, and those it leaves to their actor or the sweep.
     */
    private static void observe(@NonNull Row stored) {
        if (cached(stored)) {
            settleFromGuest(stored);
        }
    }

    /** @return whether the row's state is the guest's cached (ready or stopped), not one of Hohenheim's acts */
    private static boolean cached(@NonNull Row stored) {
        Object state = stored.get(SandboxModel.STATE);
        return SandboxModel.STATE_READY.equals(state) || SandboxModel.STATE_STOPPED.equals(state);
    }

    /** Stops a computer its caller holds the use lease of; a stopped one stays as it is. */
    private static void stopHeld(@NonNull Row stored) {
        if (SandboxModel.STATE_STOPPED.equals(stored.get(SandboxModel.STATE))) {
            return;
        }
        try {
            power(computerIdOf(stored), id -> new InstanceService().stop(id));
        } catch (RuntimeException failed) {
            Blast.log("SANDBOX: computer", stored.get(SandboxModel.ID), "did not stop:",
                HohenheimViolations.reasonOf(failed));
            settleFromGuest(stored);
            throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_UNAVAILABLE, "sandbox_server_failed", null);
        }
        stored.set(SandboxModel.STATE, SandboxModel.STATE_STOPPED);
        Models.get(SandboxModel.class).save(stored);
    }

    /**
     * Makes sure a computer its caller holds the use lease of runs, starting a stopped one when allowed.
     *
     * @return whether it was stopped and is started now
     * @throws DomainRefusal SANDBOX_STOPPED for a stopped one it may not start, SANDBOX_BUSY while it starts
     */
    private static boolean ensureRunning(@NonNull Row stored, boolean mayStart) {
        Object state = stored.get(SandboxModel.STATE);
        if (SandboxModel.STATE_READY.equals(state)) {
            return false;
        }
        if (!SandboxModel.STATE_STOPPED.equals(state)) {
            throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_BUSY, "sandbox_starting", null);
        }
        if (!mayStart) {
            throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_STOPPED, "sandbox_stopped", null);
        }
        int appId = stored.get(SandboxModel.INSTANCE_ID);
        Sandboxes.holdingApp(appId, Sandboxes.MAKE_WAIT_SECONDS, () -> {
            Row app = Sandboxes.liveApp(appId);
            SandboxBudget budget = app == null ? null : SandboxBudget.of(app);
            if (budget == null || !SandboxTiers.COMPUTER.allowedBy(budget)) {
                throw tierNotAllowed();
            }
            int memory = stored.get(SandboxModel.MEMORY_MB);
            requireRunningRoom(appId, stored.get(SandboxModel.ID), memory, budget);
            // A start stamps its own time: the sweep reads it as never ended only START_GRACE after it began.
            stored.set(SandboxModel.STATE, SandboxModel.STATE_STARTING);
            stored.set(SandboxModel.LAST_USED_AT, Now.instant());
            Models.get(SandboxModel.class).save(stored);
            try {
                power(computerIdOf(stored), Computers::startNow);
            } catch (RuntimeException failed) {
                // Its server may run the guest although the start answered a failure: the row says what it says.
                settleFromGuest(stored);
                Row server = Models.get(HostModel.class).findById(stored.get(SandboxModel.SERVER_ID));
                throw startRefusal(failed, stored, server);
            }
            stored.set(SandboxModel.STATE, SandboxModel.STATE_READY);
            stored.set(SandboxModel.LAST_USED_AT, Now.instant());
            Models.get(SandboxModel.class).save(stored);
            return null;
        });
        return true;
    }

    /**
     * Writes a computer's state as its guest is now, read from its server: a running guest is ready, a stopped or
     * absent one stopped; one its server does not answer for keeps the state it had, said in the log. Its caller holds
     * the use lease.
     *
     * AIDEV-NOTE: writes only a change, and stamps last use only when the guest became ready, so a read of an idle
     * computer neither writes nor keeps it from its idle stop.
     */
    private static void settleFromGuest(@NonNull Row stored) {
        Integer computerId = stored.get(SandboxModel.COMPUTER_ID);
        ContainerState guest;
        try {
            guest = computerId == null || liveInstance(computerId) == null ? ContainerState.ABSENT
                : asComputers(system -> new InstanceService().liveStatus(computerId)).state();
        } catch (RuntimeException unasked) {
            Blast.log("SANDBOX: computer", stored.get(SandboxModel.ID), "guest unread:",
                HohenheimViolations.reasonOf(unasked));
            guest = ContainerState.UNREACHABLE;
        }
        String state = switch (guest) {
            case RUNNING -> SandboxModel.STATE_READY;
            case STOPPED, ABSENT -> SandboxModel.STATE_STOPPED;
            case UNREACHABLE -> null;
        };
        if (state == null) {
            Blast.log("SANDBOX: computer", stored.get(SandboxModel.ID), "stays", stored.get(SandboxModel.STATE),
                "until its server answers for its guest");
            return;
        }
        if (state.equals(stored.get(SandboxModel.STATE))) {
            return;
        }
        stored.set(SandboxModel.STATE, state);
        if (SandboxModel.STATE_READY.equals(state)) {
            stored.set(SandboxModel.LAST_USED_AT, Now.instant());
        }
        Models.get(SandboxModel.class).save(stored);
    }

    /**
     * Refuses a start that would take the app's running computers past its running-memory allowance: a computer holds
     * its memory while its row is starting or ready, or while its record's guest runs (an operator's start).
     *
     * @param except the computer being started, which holds nothing yet; null for a make
     */
    private static void requireRunningRoom(int appId, @Nullable Integer except, int memoryMb,
                                           @NonNull SandboxBudget budget) {
        Set<Integer> guestsRunning = new HashSet<>();
        for (Row computer : ownedBy(List.of(appId))) {
            if (InstanceModel.LIVE_GUEST_STATUSES.contains(computer.get(InstanceModel.STATUS))) {
                guestsRunning.add(computer.get(InstanceModel.ID));
            }
        }
        int running = 0;
        for (Row other : of(appId)) {
            Object state = other.get(SandboxModel.STATE);
            Integer computerId = other.get(SandboxModel.COMPUTER_ID);
            boolean holds = SandboxModel.STATE_READY.equals(state) || SandboxModel.STATE_STARTING.equals(state)
                || computerId != null && guestsRunning.contains(computerId);
            if (holds && !other.get(SandboxModel.ID).equals(except)) {
                running += other.get(SandboxModel.MEMORY_MB);
            }
        }
        if (running + memoryMb > budget.runningMemoryMb()) {
            throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_UNAVAILABLE, "sandbox_memory_running",
                Map.of("memory", memoryMb, "running", running, "max", budget.runningMemoryMb()));
        }
    }

    // -- commands and files ----------------------------------------------------

    /**
     * Takes the computer's use lease for a checked command, starting it first when it is stopped and that is allowed.
     *
     * @throws DomainRefusal SANDBOX_BUSY, SANDBOX_GONE, SANDBOX_STOPPED, and as {@link #start}
     */
    static @NonNull SandboxRun begin(@NonNull Row sandbox, Sandboxes.@NonNull Command command, boolean mayStart) {
        Lease lease = Sandboxes.use(sandbox);
        try {
            Row stored = reread(sandbox);
            observe(stored);
            boolean started = ensureRunning(stored, mayStart);
            return new Run(stored, command, lease, started);
        } catch (RuntimeException refused) {
            lease.close();
            throw refused;
        }
    }

    /** One command in a computer, through the guest command lane, holding the computer's use lease. */
    private static final class Run implements SandboxRun {

        private final Row sandbox;
        private final Sandboxes.Command command;
        private final Lease lease;
        private final boolean started;

        private Run(@NonNull Row sandbox, Sandboxes.@NonNull Command command, @NonNull Lease lease,
                    boolean started) {
            this.sandbox = sandbox;
            this.command = command;
            this.lease = lease;
            this.started = started;
        }

        @Override
        public Sandboxes.@NonNull ExecOutcome run(@NonNull ExecFrames frames) {
            int computerId = computerIdOf(this.sandbox);
            InstanceService.Resolved resolved = asComputers(system -> new InstanceService().resolve(computerId));
            if (!(resolved.runtime() instanceof GuestCommandSupport lane)) {
                throw unavailable(this.sandbox, "a command", "its runtime runs no guest command");
            }
            GuestCommandSupport.GuestCommand asked = new GuestCommandSupport.GuestCommand(this.command.words(),
                this.command.user(), this.command.cwd(), Map.of(), this.command.deadlineMs(), processLimit());
            FramedExec ran;
            try {
                ran = lane.runCommand(resolved.spec(), asked, frames);
            } catch (GuestUnreachable unreachable) {
                throw unreached(this.sandbox, unreachable);
            } catch (GuestCannotHold cannot) {
                throw new DomainRefusal(HohenheimRefusalReason.SANDBOX_UNAVAILABLE, String.valueOf(cannot.words().key()),
                    cannot.words());
            } catch (IOException failed) {
                // The daemon's words may echo the app's command: the log names its kind alone.
                throw unavailable(this.sandbox, "a command of " + asked.words().size() + " words",
                    failed.getClass().getSimpleName());
            }
            Sandboxes.touch(this.sandbox);
            // A computer has no cgroup count of its own commands' memory kills: its memory is its whole system's.
            return new Sandboxes.ExecOutcome(ran.exitCode(), ran.timedOut(), false, false);
        }

        @Override
        public boolean started() {
            return this.started;
        }

        @Override
        public void close() {
            this.lease.close();
        }
    }

    /**
     * The absolute path a computer's file path names: a relative one under {@link #HOME}, an absolute one as it is.
     *
     * @throws DomainRefusal SANDBOX_PATH_REFUSED for an empty path, one naming a folder or one with a NUL
     */
    static @NonNull String pathOf(@Nullable String path) {
        String given = path == null ? "" : path;
        if (given.isEmpty() || given.length() > 4096 || given.indexOf('\0') >= 0 || given.endsWith("/")) {
            throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_PATH_REFUSED, "sandbox_computer_path_refused",
                Map.of("path", given));
        }
        return given.startsWith("/") ? given : HOME + "/" + given;
    }

    /** Puts one file into the computer, its body read and judged first, starting it when stopped and that is allowed. */
    static SandboxTier.@NonNull Moved put(@NonNull Row sandbox, @Nullable String path, @NonNull Supplier<byte[]> body,
                                          boolean mayStart) {
        String absolute = pathOf(path);
        try (Lease ignored = Sandboxes.use(sandbox)) {
            Row stored = reread(sandbox);
            // The body and its size are judged before a stopped computer is started for it.
            byte[] bytes = body.get();
            observe(stored);
            boolean started = ensureRunning(stored, mayStart);
            int computerId = computerIdOf(stored);
            asComputers(system -> new InstanceFiles().write(FileRoot.app(computerId), absolute, bytes));
            Sandboxes.touch(stored);
            return new SandboxTier.Moved(bytes.length, started);
        } catch (Violations refused) {
            throw filesRefusal(sandbox, refused);
        }
    }

    /** Copies one file of the computer to {@code into}, refused past the file limit, starting it first as put does. */
    static SandboxTier.@NonNull Moved get(@NonNull Row sandbox, @Nullable String path, @NonNull Path into,
                                          boolean mayStart) {
        String absolute = pathOf(path);
        long limit = SandboxLimits.fromSettings().fileBytes();
        try (Lease ignored = Sandboxes.use(sandbox)) {
            Row stored = reread(sandbox);
            observe(stored);
            boolean started = ensureRunning(stored, mayStart);
            int computerId = computerIdOf(stored);
            long bytes = asComputers(system -> new InstanceFiles().readTo(FileRoot.app(computerId), absolute, into,
                limit));
            Sandboxes.touch(stored);
            return new SandboxTier.Moved(bytes, started);
        } catch (Violations refused) {
            throw filesRefusal(sandbox, refused);
        }
    }

    /** @return the files lane's refusal as the app reads it: its reason by the lane's key, in the lane's own words */
    private static @NonNull DomainRefusal filesRefusal(@NonNull Row sandbox, @NonNull Violations refused) {
        Microcopy words = refused.all().getFirst().message();
        HohenheimRefusalReason reason = switch (words.key()) {
            case "files_not_found" -> HohenheimRefusalReason.SANDBOX_FILE_MISSING;
            case "files_too_large" -> HohenheimRefusalReason.SANDBOX_FILE_TOO_LARGE;
            case "files_not_a_file", "files_link_refused", "files_path_refused", "files_tree_path_refused",
                 "files_not_a_directory" -> HohenheimRefusalReason.SANDBOX_PATH_REFUSED;
            default -> null;
        };
        if (reason == null) {
            Blast.log("SANDBOX: computer", sandbox.get(SandboxModel.ID), "refused a file move:", words.key());
            return Sandboxes.refused(HohenheimRefusalReason.SANDBOX_UNAVAILABLE, "sandbox_server_failed", null);
        }
        return new DomainRefusal(reason, words.key(), words);
    }

    // -- removing --------------------------------------------------------------

    /**
     * Removes a computer for good: it is marked as being removed, its system container goes through the operator's
     * delete (its disk with it), and only then its row. One its server could not remove now stays marked, for the
     * sweep to remove again.
     *
     * @return whether it is gone
     */
    static boolean remove(@NonNull Row sandbox) {
        if (!SandboxModel.STATE_REMOVING.equals(sandbox.get(SandboxModel.STATE))) {
            sandbox.set(SandboxModel.STATE, SandboxModel.STATE_REMOVING);
            Models.get(SandboxModel.class).save(sandbox);
        }
        Integer computerId = sandbox.get(SandboxModel.COMPUTER_ID);
        Row computer = computerId == null ? null : liveInstance(computerId);
        if (computer != null) {
            try {
                asComputers(system -> destroy(computer));
            } catch (RuntimeException unremoved) {
                Blast.log("SANDBOX: computer", sandbox.get(SandboxModel.ID), "stays being removed until its server"
                    + " answers:", HohenheimViolations.reasonOf(unremoved));
                return false;
            }
            // Its record is gone, soft-deleted with no remove hook: its uses go here, so its folders are free.
            SandboxFolders.forgetUsesOf(computerId);
        }
        Models.get(SandboxModel.class).delete(sandbox);
        return true;
    }

    /**
     * Removes every computer of an app, under its lease: what the app's delete and purge do first. A system
     * container the app owns that no sandbox row names (a make cut short) goes too. Its removal ends a command running
     * in it, as a task sandbox's delete does (Sandboxes.destroyTask).
     *
     * @return whether none is left
     */
    public static boolean removeAllOf(int appId) {
        // Always under the app's lease, an app that never had a computer too: a make in flight ends first and its
        // computer goes with the rest, never after.
        return ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.SANDBOXES,
            () -> Sandboxes.holdingApp(appId, Sandboxes.DESTROY_WAIT_SECONDS, () -> {
                boolean gone = true;
                Set<Integer> named = new HashSet<>();
                for (Row sandbox : of(appId)) {
                    Integer computerId = sandbox.get(SandboxModel.COMPUTER_ID);
                    if (computerId != null) {
                        named.add(computerId);
                    }
                    gone &= remove(sandbox);
                }
                for (Row orphan : ownedBy(List.of(appId))) {
                    if (!named.contains(orphan.get(InstanceModel.ID))) {
                        gone &= removeOrphan(orphan);
                    }
                }
                return gone;
            }));
    }

    /**
     * Refuses an app's move while it owns computers, naming them: the act of moving decides under the app's lease, so
     * a make in flight ends first; a computer itself is refused without it.
     *
     * @throws Violations {@code app_move_has_computers}, {@code computer_stays_with_app}
     */
    public static void refuseMove(int appId) {
        Row app = Models.get(InstanceModel.class).findById(appId);
        if (app == null) {
            return;
        }
        Microcopy refused = app.get(InstanceModel.OWNER_APP_ID) != null ? moveRefusal(app)
            : ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.SANDBOXES,
                () -> Sandboxes.holdingApp(appId, Sandboxes.DESTROY_WAIT_SECONDS, () -> moveRefusal(app)));
        if (refused != null) {
            throw Violations.ofForm(refused);
        }
    }

    /**
     * THE rule every move of a guest asks, between servers (AppMoves) and between hosts (InstanceMigrations): a
     * computer stays on its app's machine, and an app that owns one stays there with it, as no move carries a group of
     * guests yet. A read: it takes no lease and so may miss a make in flight; the act of moving asks
     * {@link #refuseMove}, which holds the app's lease.
     *
     * @return why the instance cannot move, naming the computers; null when no computer binds it
     */
    public static @Nullable Microcopy moveRefusal(@NonNull Row instance) {
        Integer ownerId = instance.get(InstanceModel.OWNER_APP_ID);
        if (ownerId != null) {
            Row owner = Models.get(InstanceModel.class).findById(ownerId);
            return HohenheimMicrocopy.VIOLATIONS.of("computer_stays_with_app")
                .withArg("computers", String.valueOf((Object) instance.get(InstanceModel.NAME)))
                .withArg("app", owner == null ? "#" + ownerId : String.valueOf((Object) owner.get(InstanceModel.NAME)));
        }
        int appId = instance.get(InstanceModel.ID);
        List<String> names = namesOwnedBy(List.of(appId)).getOrDefault(appId, List.of());
        // Its own folders live on its machine's storage and do not move with it either (SandboxFolders).
        List<String> folders = SandboxFolders.namesOwnedBy(List.of(appId)).getOrDefault(appId, List.of());
        if (!folders.isEmpty()) {
            return HohenheimMicrocopy.VIOLATIONS.of(names.isEmpty() ? "app_move_has_folders"
                : "app_move_has_computers_and_folders").withArg("computers", String.join(", ", names))
                .withArg("folders", String.join(", ", folders));
        }
        return names.isEmpty() ? null : HohenheimMicrocopy.VIOLATIONS.of("app_move_has_computers")
            .withArg("computers", String.join(", ", names));
    }

    /**
     * THE rule every path that makes a new record from a guest asks (a copy, a restore as a new guest, a template
     * taken from it): a computer is its app's alone, so none of them makes one.
     *
     * @return why the guest is not copied, naming it and its app; null for any guest that is no computer
     */
    public static @Nullable Microcopy copyRefusal(@Nullable Row instance) {
        Integer ownerId = instance == null ? null : instance.get(InstanceModel.OWNER_APP_ID);
        if (ownerId == null) {
            return null;
        }
        Row owner = Models.get(InstanceModel.class).find().withTrashed().where(InstanceModel.ID.eq(ownerId)).first();
        return HohenheimMicrocopy.VIOLATIONS.of("computer_not_copied")
            .withArg("computers", String.valueOf((Object) instance.get(InstanceModel.NAME)))
            .withArg("app", owner == null ? "#" + ownerId : String.valueOf((Object) owner.get(InstanceModel.NAME)));
    }

    /** @return the names of the live computers each app owns, by app id, in one read; an app with none is absent */
    public static @NonNull Map<Integer, List<String>> namesOwnedBy(@NonNull Collection<Integer> appIds) {
        return namesByOwner(ownedBy(appIds), computer -> computer.get(InstanceModel.OWNER_APP_ID),
            computer -> computer.get(InstanceModel.NAME));
    }

    /** @return the rows' names grouped by their owner app's id; an app with none is absent */
    static @NonNull Map<Integer, List<String>> namesByOwner(@NonNull List<Row> rows,
            @NonNull Function<Row, Integer> owner, @NonNull Function<Row, String> name) {
        return rows.stream().collect(Collectors.groupingBy(owner, Collectors.mapping(name, Collectors.toList())));
    }

    /** @return the live records the apps own, read through instances_owner_app_id_index */
    private static @NonNull List<Row> ownedBy(@NonNull Collection<Integer> appIds) {
        if (appIds.isEmpty()) {
            return List.of();
        }
        return Models.get(InstanceModel.class).find().noCache()
            .where(InstanceModel.OWNER_APP_ID.in(List.copyOf(appIds))).orderBy(InstanceModel.ID, SortOrder.ASC).all();
    }

    /** Removes a computer's record no sandbox row names; one its server kept stays, said in the log. */
    private static boolean removeOrphan(@NonNull Row orphan) {
        try {
            asComputers(system -> destroy(orphan));
            SandboxFolders.forgetUsesOf(orphan.get(InstanceModel.ID));
            return true;
        } catch (RuntimeException unremoved) {
            Blast.log("SANDBOX: the computer", orphan.get(InstanceModel.NAME), "of app",
                orphan.get(InstanceModel.OWNER_APP_ID), "stays until its server answers:",
                HohenheimViolations.reasonOf(unremoved));
            return false;
        }
    }

    // -- the sweep -------------------------------------------------------------

    /** How often a sweep with no computer row to judge still looks for records no row names. */
    public static final Duration ORPHAN_LOOK = Duration.ofHours(1);

    /** Since the last look for records no row names, null before the first; a forward clock move counts. */
    private static final AtomicReference<Now.Stopwatch> ORPHANS_LOOKED = new AtomicReference<>();

    /** @return whether a look for records no row names is due, counting it as made when it is */
    private static boolean orphanLookDue() {
        Now.Stopwatch last = ORPHANS_LOOKED.get();
        if (last != null && last.elapsedNanos() < ORPHAN_LOOK.toNanos()) {
            return false;
        }
        return ORPHANS_LOOKED.compareAndSet(last, Now.stopwatch());
    }

    /**
     * The computers' sweep: one whose guest runs, unused past the installation's idle time, is STOPPED, never
     * destroyed, whatever its row said; one whose row its record contradicts is corrected from its guest; one past the
     * installation's age (when an operator set one) is removed while its app is live and holds a computer budget;
     * one being removed is removed again; one whose start never ended is settled from its guest; one whose system
     * container an operator removed loses its row; a system container an app owns that no row names is removed once
     * past the start grace. One row's failure is logged and the rest are swept.
     *
     * AIDEV-NOTE: the age removal spares a computer of a trashed app or one whose key is withdrawn: its disk is the
     * app's data, which a restore or a new key gives back, and only the app's own removal (removeAllOf) takes it. A
     * computer being made holds its use lease from its row's first write (make), so every act here, which takes that
     * lease, passes it by; a guest an operator started outside Hohenheim (its record still says stopped) is seen at
     * its app's next read or use, not here.
     *
     * @return how many it stopped, settled or removed
     */
    static int sweep(@NonNull List<Row> sandboxes) {
        Instant now = Now.instant();
        Instant idleBefore = now.minus(SandboxLimits.fromSettings().idle());
        Instant startedBefore = now.minus(Sandboxes.START_GRACE);
        Integer days = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sandboxes.COMPUTER_MAX_AGE_DAYS);
        Instant bornBefore = days == null || days <= 0 ? null : now.minus(Duration.ofDays(days));
        Set<Integer> named = new HashSet<>();
        for (Row sandbox : sandboxes) {
            Integer computerId = sandbox.get(SandboxModel.COMPUTER_ID);
            if (computerId != null) {
                named.add(computerId);
            }
        }
        Map<Integer, Row> records = new HashMap<>();
        int swept = 0;
        // AIDEV-NOTE: the records no row names are read at every sweep that judges a computer row, and otherwise once
        // an hour (ORPHAN_LOOK), whatever the image list says: a make cut short leaves a record no row names, which
        // must not live for ever, while a minute's sweep of an installation without computers reads nothing for them
        // (HandedOutNamesJourneyTest step 1 measures such a minute; step 1b the hourly look).
        boolean lookForOrphans = !sandboxes.isEmpty() || orphanLookDue();
        for (Row computer : !lookForOrphans ? List.<Row>of() : Models.get(InstanceModel.class).find().noCache()
                .where(InstanceModel.OWNER_APP_ID.isNotNull()).all()) {
            int computerId = computer.get(InstanceModel.ID);
            records.put(computerId, computer);
            Instant made = computer.get(InstanceModel.CREATED_AT);
            try {
                if (!named.contains(computerId) && made != null && made.isBefore(startedBefore)) {
                    swept += removeOrphanUnlessMaking(computer) ? 1 : 0;
                }
            } catch (RuntimeException failed) {
                Blast.log("SANDBOX: the sweep could not remove the unnamed computer record", computerId, ":",
                    HohenheimViolations.reasonOf(failed));
            }
        }
        Map<Integer, Boolean> ageRemovable = new HashMap<>();
        for (Row sandbox : sandboxes) {
            try {
                swept += sweepOne(sandbox, records, ageRemovable, idleBefore, startedBefore, bornBefore) ? 1 : 0;
            } catch (RuntimeException failed) {
                Blast.log("SANDBOX: the sweep could not settle computer", sandbox.get(SandboxModel.ID), ":",
                    HohenheimViolations.reasonOf(failed));
            }
        }
        return swept;
    }

    /** {@link #sweep} of one computer's row, judged from it and its record as read at the sweep's start. */
    private static boolean sweepOne(@NonNull Row sandbox, @NonNull Map<Integer, Row> records,
                                    @NonNull Map<Integer, Boolean> ageRemovable, @NonNull Instant idleBefore,
                                    @NonNull Instant startedBefore, @Nullable Instant bornBefore) {
        Object state = sandbox.get(SandboxModel.STATE);
        Integer computerId = sandbox.get(SandboxModel.COMPUTER_ID);
        Row record = computerId == null ? null : records.get(computerId);
        Instant used = sandbox.get(SandboxModel.LAST_USED_AT);
        Instant born = sandbox.get(SandboxModel.CREATED_AT);
        boolean stuck = SandboxModel.STATE_STARTING.equals(state) && (used == null || used.isBefore(startedBefore));
        if (computerId != null && record == null) {
            // Its system container was deleted by an operator: the computer is gone, and so is its row.
            return removeRowUnlessInUse(sandbox);
        }
        boolean aged = bornBefore != null && born != null && born.isBefore(bornBefore)
            && ageRemovable.computeIfAbsent(sandbox.get(SandboxModel.INSTANCE_ID), Computers::ageRemovable);
        if (SandboxModel.STATE_REMOVING.equals(state) || aged || stuck && computerId == null) {
            // A row without a record is a make that ended before writing one: it has nothing to settle.
            return removeUnlessInUse(sandbox);
        }
        if (stuck) {
            return settleUnlessInUse(sandbox);
        }
        if (record == null || !SandboxModel.STATE_READY.equals(state) && !SandboxModel.STATE_STOPPED.equals(state)) {
            return false;
        }
        boolean rowRuns = SandboxModel.STATE_READY.equals(state);
        boolean guestClaimed = InstanceModel.LIVE_GUEST_STATUSES.contains(record.get(InstanceModel.STATUS));
        Instant started = record.get(InstanceModel.STARTED_AT);
        boolean idle = (used == null || used.isBefore(idleBefore)) && (started == null || started.isBefore(idleBefore));
        if ((rowRuns || guestClaimed) && idle) {
            return stopUnlessInUse(sandbox);
        }
        return rowRuns != guestClaimed && observeUnlessInUse(sandbox);
    }

    /** @return whether an app's computers may be removed for their age: it is live and holds a computer budget */
    private static boolean ageRemovable(int appId) {
        Row app = Sandboxes.liveApp(appId);
        return app != null && SandboxKeys.allowed(app) && SandboxTiers.COMPUTER.allowedBy(SandboxBudget.of(app));
    }

    /** Removes a computer the sweep judged removable, unless it is in use or changed since the sweep read it. */
    private static boolean removeUnlessInUse(@NonNull Row sandbox) {
        Lease lease = Sandboxes.leases().tryAcquire(Sandboxes.useKey(sandbox));
        if (lease == null) {
            return false;
        }
        try (lease) {
            Row stored = unchanged(sandbox);
            return stored != null && remove(stored);
        }
    }

    /** Deletes the row of a computer whose record an operator removed, unless it is in use or changed since. */
    private static boolean removeRowUnlessInUse(@NonNull Row sandbox) {
        Lease lease = Sandboxes.leases().tryAcquire(Sandboxes.useKey(sandbox));
        if (lease == null) {
            return false;
        }
        try (lease) {
            Row stored = unchanged(sandbox);
            if (stored == null) {
                return false;
            }
            Models.get(SandboxModel.class).delete(stored);
            Integer computerId = stored.get(SandboxModel.COMPUTER_ID);
            if (computerId != null) {
                SandboxFolders.forgetUsesOf(computerId);
            }
            return true;
        }
    }

    /** @return the row as stored now when its state and record are what the sweep judged, else null */
    private static @Nullable Row unchanged(@NonNull Row judged) {
        Row stored = Models.get(SandboxModel.class).findById(judged.get(SandboxModel.ID));
        boolean same = stored != null
            && Objects.equals(stored.get(SandboxModel.STATE), judged.get(SandboxModel.STATE))
            && Objects.equals(stored.get(SandboxModel.COMPUTER_ID), judged.get(SandboxModel.COMPUTER_ID));
        return same ? stored : null;
    }

    /** Settles a start that never ended from its guest, unless the computer is in use. */
    private static boolean settleUnlessInUse(@NonNull Row sandbox) {
        Lease lease = Sandboxes.leases().tryAcquire(Sandboxes.useKey(sandbox));
        if (lease == null) {
            return false;
        }
        try (lease) {
            Row stored = Models.get(SandboxModel.class).findById(sandbox.get(SandboxModel.ID));
            if (stored == null || !SandboxModel.STATE_STARTING.equals(stored.get(SandboxModel.STATE))) {
                return false;
            }
            settleFromGuest(stored);
            return !SandboxModel.STATE_STARTING.equals(stored.get(SandboxModel.STATE));
        }
    }

    /** Removes a record no row names unless its app's make holds the app's lease, which may name it yet. */
    private static boolean removeOrphanUnlessMaking(@NonNull Row orphan) {
        Lease lease = Sandboxes.leases().tryAcquire(Sandboxes.appKey(orphan.get(InstanceModel.OWNER_APP_ID)));
        if (lease == null) {
            return false;
        }
        try (lease) {
            boolean named = Models.get(SandboxModel.class).find().noCache()
                .where(SandboxModel.COMPUTER_ID.eq(orphan.get(InstanceModel.ID))).first() != null;
            return !named && removeOrphan(orphan);
        }
    }

    // -- the record's confinement ----------------------------------------------

    /**
     * Refuses a save of a computer's record that would loosen its confinement or turn it into another kind, and any
     * write of its owner link but this class's own: whoever saves it, an operator included.
     *
     * @throws Violations {@code computer_owner_kept} on owner_app_id, {@code computer_confinement_kept} on its settings
     */
    public static void requireConfined(@NonNull Row row, @Nullable Row stored) {
        Integer owner = row.afterWrite(InstanceModel.OWNER_APP_ID, stored);
        Integer ownerBefore = stored == null ? null : stored.get(InstanceModel.OWNER_APP_ID);
        ExecutionIdentity running = ExecutionIdentity.current();
        if (!Objects.equals(owner, ownerBefore) && (running == null || running.systemPurpose() != PURPOSE)) {
            throw Violations.ofField(InstanceModel.OWNER_APP_ID.getName(), owner,
                HohenheimMicrocopy.VIOLATIONS.of("computer_owner_kept"));
        }
        if (owner == null) {
            return;
        }
        Map<String, Object> settings = RawValues.map(row.afterWrite(InstanceModel.SETTINGS, stored));
        GuestNetworkMode mode = GuestNetworkMode.of(settings);
        boolean confined = SystemContainerKind.ID.toString().equals(row.afterWrite(InstanceModel.KIND, stored))
            && !RawValues.isOn(settings, SystemContainerKind.PRIVILEGED_FLAG)
            && !RawValues.isOn(settings, SystemContainerKind.NESTING)
            && RawValues.isOn(settings, SystemContainerKind.ISOLATED_IDS)
            && RawValues.positiveInt(settings.get(SystemContainerKind.ROOT_DISK_GB.getName())) != null
            && RawValues.positiveInt(settings.get(InstanceKindFields.PROCESS_LIMIT)) != null
            && mode != null && mode.carriesIsolationAcl();
        if (!confined) {
            throw Violations.ofField(InstanceModel.SETTINGS.getName(), null,
                HohenheimMicrocopy.VIOLATIONS.of("computer_confinement_kept"));
        }
    }

    // -- helpers ---------------------------------------------------------------

    /** @return an app's computers, oldest first, those being removed included */
    static @NonNull List<Row> of(int appId) {
        return Sandboxes.of(appId).stream().filter(row -> SandboxTiers.of(row) == SandboxTiers.COMPUTER).toList();
    }

    /** @return the process limit every computer is made with and every command is capped below */
    static int processLimit() {
        Integer limit = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sandboxes.COMPUTER_PROCESS_LIMIT);
        return Math.max(InstanceKindFields.PROCESS_LIMIT_FLOOR, limit == null ? 1024 : limit);
    }

    private static @NonNull Row reread(@NonNull Row sandbox) {
        Row stored = Models.get(SandboxModel.class).findById(sandbox.get(SandboxModel.ID));
        if (stored == null) {
            throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_GONE, "sandbox_gone", null);
        }
        return stored;
    }

    private static int computerIdOf(@NonNull Row sandbox) {
        Integer computerId = sandbox.get(SandboxModel.COMPUTER_ID);
        if (computerId == null) {
            throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_BUSY, "sandbox_starting", null);
        }
        return computerId;
    }

    /** @return the record as stored now, null once it is trashed or gone */
    private static @Nullable Row liveInstance(int instanceId) {
        return Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(instanceId)).first();
    }

    /**
     * Starts or stops a computer's record through the instance service, as Hohenheim's own computers purpose.
     *
     * AIDEV-NOTE: never through the instance operations: their subject gate asks a record capability, and the walk
     * refuses every caller without an account before its admin bypass (RecordCapabilities.decideWholeModel), system
     * work too. Every other system start, stop and destroy (the spam service, a database start, a move's settle)
     * calls the service the same way.
     */
    private static void power(int computerId, @NonNull IntConsumer verb) {
        if (liveInstance(computerId) == null) {
            throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_GONE, "sandbox_gone", null);
        }
        asComputers(system -> {
            verb.accept(computerId);
            return null;
        });
    }

    private static void startNow(int computerId) {
        new InstanceService().start(computerId, DeployTrigger.SYSTEM);
    }

    /** Destroys a computer's record and its container; the caller holds the computers purpose. */
    private static @Nullable Void destroy(@NonNull Row computer) {
        new InstanceService().destroy(computer.get(InstanceModel.ID));
        return null;
    }

    private static <T> T asComputers(@NonNull Function<AccessContext, T> work) {
        return ExecutionIdentity.supplyAsSystem(PURPOSE, work::apply);
    }

    /**
     * A make or start its server refused, as the app reads it: no room for its memory, no isolated range of user
     * numbers left on its host (in words naming the command that makes room), or a failure of the server's own.
     */
    private static @NonNull DomainRefusal startRefusal(@NonNull RuntimeException failed, @NonNull Row sandbox,
                                                       @Nullable Row server) {
        if (failed instanceof DomainRefusal refused && refused.reason() instanceof HohenheimRefusalReason) {
            return refused;
        }
        String reason = HohenheimViolations.reasonOf(failed);
        Blast.log("SANDBOX: computer", sandbox.get(SandboxModel.ID), "of app", sandbox.get(SandboxModel.INSTANCE_ID),
            "did not start:", reason);
        if (failed instanceof Violations refused && InstanceCapacity.isCapacityRefusal(refused)) {
            return Sandboxes.refused(HohenheimRefusalReason.SANDBOX_UNAVAILABLE, "sandbox_no_room",
                Map.of("memory", sandbox.get(SandboxModel.MEMORY_MB)));
        }
        if (reason != null && reason.contains(NO_ISOLATED_RANGE_WORDS)) {
            return Sandboxes.refused(HohenheimRefusalReason.SANDBOX_UNAVAILABLE, "sandbox_no_isolated_range",
                Map.of("server", server == null ? "" : String.valueOf((Object) server.get(HostModel.NAME))));
        }
        return Sandboxes.refused(HohenheimRefusalReason.SANDBOX_UNAVAILABLE, "sandbox_start_failed", null);
    }

    /** A guest the lane could not reach: a stopped one is recorded stopped and said so, anything else unavailable. */
    private static @NonNull DomainRefusal unreached(@NonNull Row sandbox, @NonNull GuestUnreachable unreachable) {
        if (unreachable.reason() == GuestUnreachable.Reason.NOT_RUNNING) {
            Models.get(SandboxModel.class).find().where(SandboxModel.ID.eq(sandbox.get(SandboxModel.ID)))
                .where(SandboxModel.STATE.eq(SandboxModel.STATE_READY))
                .assign(SandboxModel.STATE, SandboxModel.STATE_STOPPED).updateAll();
            return Sandboxes.refused(HohenheimRefusalReason.SANDBOX_STOPPED, "sandbox_stopped", null);
        }
        return unavailable(sandbox, "a command", unreachable.reason().name());
    }

    private static @NonNull DomainRefusal unavailable(@NonNull Row sandbox, @NonNull String during,
                                                      @NonNull String failure) {
        Blast.log("SANDBOX: computer", sandbox.get(SandboxModel.ID), "could not be served during", during, ":",
            failure);
        return Sandboxes.refused(HohenheimRefusalReason.SANDBOX_UNAVAILABLE, "sandbox_server_failed", null);
    }

    private static @NonNull DomainRefusal tierNotAllowed() {
        return Sandboxes.refused(HohenheimRefusalReason.SANDBOX_TIER_NOT_ALLOWED, "sandbox_tier_not_allowed",
            Map.of("tier", SandboxTiers.COMPUTER.token()));
    }
}
