package be.elevenways.hohenheim.server.docker;

import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Map;
import java.util.Objects;

/**
 * Optional, OPERATOR-CONFIGURED cgroup caps: memory in MiB and CPUs as a decimal
 * (1.5 = one and a half cores), the memory reserved below the memory cap, the most processes it may hold, and the
 * size of a Docker container's {@code /dev/shm} inside that memory. Null or
 * non-positive members mean "unlimited" (for shared memory: Docker's own 64 MB; for a Docker container's processes:
 * its server's default); a reservation that is absent, or not below the cap, is the cap.
 *
 * AIDEV-NOTE: this type is cgroup knobs (a memory cap, its soft reservation, CPUs) and NOTHING
 * about isolation -- the name once read as though a container carrying a ResourceLimits was
 * confined, and it never was.
 * Container isolation (capability dropping, no-new-privileges, the default per-container process
 * cap, the privilege-escape refusals) is {@link ContainerHardening}, applied inside
 * DockerClient.createContainer where no caller can omit it. The split is deliberate and
 * is about PROVENANCE: what is here is per-workload configuration an operator chooses,
 * what is there is policy an operator does not get to weaken. Do not merge them.
 *
 * AIDEV-NOTE: THE recorded verdict on the missing third dimension, because this is where
 * the next reader will come looking for it. The instance-tier gate clause says runtime
 * limits cover "pids, logs and ephemeral disk"; pids and logs are enforced in
 * {@link ContainerHardening#applyTo}, and EPHEMERAL (root) DISK is STRUCK for the Docker
 * tier rather than pending. Three reasons, each sufficient: the tier is UNDECLARABLE
 * ({@code DockerContainerKind.SETTINGS_SCHEMA} has no root-disk field, so there is nothing
 * to charge or stamp); {@code --storage-opt size=} is accepted only on overlay2 backed by
 * XFS with pquota, a HOST filesystem property hohenheim neither owns nor can verify
 * through the API, so the identical declaration would enforce on some hosts and silently
 * do nothing on most; and the honest branch is already taken everywhere else -- the disk
 * view reports null as UNMEASURED instead of a fabricated zero, and
 * {@code RootDiskSizeSupport} is a DECLARED capability the Incus runtime implements and
 * the Docker runtime does not, so a spec carrying {@code rootDiskGb} is refused by name.
 * Do not add a memoryMb-style {@code diskGb} member here to make the sentence true.
 *
 * AIDEV-NOTE: {@code processes} is an app's own process limit. A system container's is its Incus
 * {@code limits.processes}; a Docker container's is stamped by {@link ContainerHardening} alone ({@link #processCap}),
 * so {@link #applyTo} writes nothing for it and a spec carrying {@code PidsLimit} stays refused. Null is the server's
 * default on Docker ({@link ContainerHardening#pidsLimit()}) and no limit of its own on Incus. A stack service and a
 * managed database have none: their limits are columns, and none holds it. A shared database server gets one worked out
 * of its connections where the default is too few ({@code DatabaseContainerKind.withProcesses}).
 */
public record ResourceLimits(@Nullable Integer memoryMb, @Nullable Double cpus, @Nullable Integer reservedMb,
                             @Nullable Integer swapMb, @Nullable Integer processes, @Nullable Integer shmMb) {

    private static final ResourceLimits NONE = new ResourceLimits(null, null, null, null, null, null);

    public static ResourceLimits none() {
        return NONE;
    }

    /** The caps alone, reserving the whole memory cap and leaving swap and shared memory to the runtime. */
    public static ResourceLimits of(@Nullable Integer memoryMb, @Nullable Double cpus) {
        return new ResourceLimits(memoryMb, cpus, null, null, null, null);
    }

    /** Read the memory cap, CPU, memory reservation, swap, process and shared memory settings (InstanceKindFields). */
    public static ResourceLimits fromSettings(Map<String, Object> settings) {
        return new ResourceLimits(
            RawValues.positiveInt(settings.get(InstanceKindFields.MEMORY_LIMIT_MB)),
            RawValues.parsedDouble(settings.get(InstanceKindFields.CPU_LIMIT)),
            RawValues.positiveInt(settings.get(InstanceKindFields.MEMORY_RESERVED_MB)),
            swapOf(settings),
            RawValues.positiveInt(settings.get(InstanceKindFields.PROCESS_LIMIT)),
            RawValues.positiveInt(settings.get(InstanceKindFields.SHM_SIZE_MB)));
    }

    /** @return the declared swap in MB, 0 for none, null for none declared (the runtime's own default) */
    private static @Nullable Integer swapOf(@NonNull Map<String, Object> settings) {
        Integer swap = RawValues.parsedInt(settings.get(InstanceKindFields.SWAP_LIMIT_MB));
        return swap == null ? null : Math.max(swap, 0);
    }

    /**
     * The instance-tier reading: an absent or non-positive {@code memory_limit_mb} falls
     * back to the KIND's declared footprint instead of meaning "unlimited".
     *
     * AIDEV-NOTE: this is the half that makes the host-capacity ledger honest rather than
     * advisory. InstanceCapacity books {@link #bookedMemoryMb()} as read here -- the reservation,
     * the cap when none is stated -- and {@link #memoryMb()} is the value the driver stamps as the
     * cgroup / VM memory cap, so a workload can grow past its booking only up to its cap, by the
     * operator's own declaration. Never charge through this and cap through
     * the plain {@link #fromSettings(Map)}: that is the zero-denominator gate all over
     * again, just with a nicer number in it. CPU is deliberately NOT defaulted -- it is
     * timeshared, nothing is booked against it, and a surprise CPU cap would throttle
     * workloads for a budget that does not exist.
     */
    public static ResourceLimits fromSettings(Map<String, Object> settings,
                                              int defaultMemoryMb) {
        return new ResourceLimits(
            Objects.requireNonNullElse(RawValues.positiveInt(settings.get(InstanceKindFields.MEMORY_LIMIT_MB)),
                defaultMemoryMb),
            RawValues.parsedDouble(settings.get(InstanceKindFields.CPU_LIMIT)),
            RawValues.positiveInt(settings.get(InstanceKindFields.MEMORY_RESERVED_MB)),
            swapOf(settings),
            RawValues.positiveInt(settings.get(InstanceKindFields.PROCESS_LIMIT)),
            RawValues.positiveInt(settings.get(InstanceKindFields.SHM_SIZE_MB)));
    }

    /**
     * Copies the positive numeric limits of an instance's settings, the size of its shared memory and its process limit
     * among them, into the settings of a workload derived from it.
     *
     * AIDEV-NOTE: a number only, never text {@link #fromSettings(Map)} would parse: a release and a preview carry the
     * limits exactly as the instance stores them.
     */
    public static void carry(@NonNull Map<String, Object> settings, @NonNull Map<String, Object> into) {
        for (String whole : new String[] {InstanceKindFields.MEMORY_LIMIT_MB, InstanceKindFields.MEMORY_RESERVED_MB,
                InstanceKindFields.SHM_SIZE_MB, InstanceKindFields.PROCESS_LIMIT}) {
            if (settings.get(whole) instanceof Number amount && amount.intValue() > 0) {
                into.put(whole, amount.intValue());
            }
        }
        if (settings.get(InstanceKindFields.CPU_LIMIT) instanceof Number cpu && cpu.doubleValue() > 0) {
            into.put(InstanceKindFields.CPU_LIMIT, cpu.doubleValue());
        }
    }

    /** @return whether both cap a workload alike; the reservation and the shared memory are no ceiling it runs under */
    public boolean capsLike(@NonNull ResourceLimits other) {
        return Objects.equals(this.memoryMb, other.memoryMb) && Objects.equals(this.cpus, other.cpus)
            && Objects.equals(this.swapMb, other.swapMb) && Objects.equals(this.processes, other.processes);
    }

    /** @return whether these only raise what a running workload holds: no ceiling lower, none it holds taken away */
    public boolean onlyRaise(@NonNull ResourceLimits held) {
        return atLeast(this.memoryMb, held.memoryMb) && atLeast(this.cpus, held.cpus)
            && atLeast(this.processes, held.processes)
            && (this.swapMb == null ? 0 : this.swapMb) >= (held.swapMb == null ? 0 : held.swapMb);
    }

    private static boolean atLeast(@Nullable Number ceiling, @Nullable Number held) {
        return ceiling == null ? held == null : held != null && ceiling.doubleValue() >= held.doubleValue();
    }

    /** The memory this configuration is booked at (MB): its reservation, its cap when it reserves none below it. */
    public int bookedMemoryMb() {
        int cap = this.maximumMemoryMb();
        return this.reservedMb != null && this.reservedMb > 0 && (cap == 0 || this.reservedMb < cap)
            ? this.reservedMb : cap;
    }

    /** The memory this configuration is capped at (MB), 0 when it has no cap. */
    public int maximumMemoryMb() {
        return this.memoryMb != null && this.memoryMb > 0 ? this.memoryMb : 0;
    }

    /**
     * Stamp Docker HostConfig entries (Memory bytes, the MemoryReservation soft limit below it, NanoCpus) for the
     * active caps.
     *
     * AIDEV-NOTE: the soft limit is what the kernel reclaims a container down to when the host runs short, which is
     * the promise a reservation makes; it is set only below the cap, where it means something. It is stamped at
     * create like the cap, but a change of the reservation alone recreates nothing ({@code InstanceResize}): the
     * booking moves at once and a running container gets the new soft limit at its next deploy or restart.
     */
    public void applyTo(Map<String, Object> hostConfig) {
        if (memoryMb != null && memoryMb > 0) {
            hostConfig.put("Memory", ByteUnit.MEGABYTE.bytes(memoryMb));
            if (this.bookedMemoryMb() < memoryMb) {
                hostConfig.put("MemoryReservation", ByteUnit.MEGABYTE.bytes(this.bookedMemoryMb()));
            }
            // AIDEV-NOTE: Docker's MemorySwap is memory PLUS swap; unset, the daemon allows as much swap as the memory
            // cap (measured on daystrom 2026-12-05: -m 64m alone wrote memory.swap.max 67108864), so a declared 0 is
            // the cap itself (swap.max 0) and only a declared amount is written. Without a cap Docker refuses it.
            if (swapMb != null) {
                hostConfig.put("MemorySwap", ByteUnit.MEGABYTE.bytes(memoryMb) + ByteUnit.MEGABYTE.bytes(swapMb));
            }
        }
        if (cpus != null && cpus > 0) {
            hostConfig.put("NanoCpus", (long) (cpus * 1_000_000_000L));
        }
    }

    /** @return the process cap a Docker container of these limits is made with, null for the server's default */
    public ContainerHardening.@Nullable ProcessCap processCap() {
        return ContainerHardening.ProcessCap.declared(this.processes);
    }

    /**
     * The RAM-backed mount of a Docker container's {@code /dev/shm} at the size set, which Docker uses instead of its
     * own 64 MB one; none when no size is set.
     *
     * AIDEV-NOTE: a declared tmpfs (InstanceSpec.tmpfs, a Mounts entry ContainerHardening already permits), never
     * HostConfig.ShmSize, which ContainerHardening refuses as an unbounded host-impact knob. What it holds is charged
     * to the container's memory, so a write judges its size against the memory cap (InstanceDeclarations). Measured on
     * daystrom 2026-12-16: a parallel hash join of PostgreSQL 18 that failed at Docker's 64 MB ("could not resize
     * shared memory segment") ran at 256 MB, and a tmpfs mount at /dev/shm replaces Docker's own one there.
     */
    public @NonNull Map<String, Long> sharedMemory() {
        return this.shmMb == null || this.shmMb <= 0 ? Map.of()
            : Map.of(SHARED_MEMORY_PATH, ByteUnit.MEGABYTE.bytes(this.shmMb));
    }

    /** Where a Docker container's shared memory is mounted. */
    public static final String SHARED_MEMORY_PATH = "/dev/shm";
}
