package be.elevenways.hohenheim.server.docker;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.runtime.NetworkCard;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.util.BlastCollection;
import be.elevenways.protoblast.common.util.BlastString;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * THE isolation policy every container hohenheim creates is stamped with, applied
 * inside {@link DockerClient#createContainer} so no call site can omit it.
 *
 * AIDEV-NOTE: this is a POLICY, not a caller option, and the shape enforces that. Every
 * authority that creates a container passes a {@link Profile} to createContainer; they
 * cannot pass "none", they cannot hand-add a capability, and they cannot set any key
 * outside {@link #PERMITTED_BODY_KEYS} at the top level or {@link #PERMITTED_KEYS} inside
 * HostConfig -- a spec carrying one is REFUSED, so a later feature cannot quietly
 * reintroduce {@code Privileged}, and neither can a Docker API version that invents a new
 * escape. A NEW authority added later reaches the same funnel or it reaches no daemon at
 * all. BOTH levels are gated as of 2026-08-23; before that the top level was passed
 * verbatim, which is how {@code NetworkingConfig} could attach a container to any
 * existing network with no refusal.
 *
 * AIDEV-NOTE: this note used to enumerate "the four container authorities (stacks, Docker
 * sites, managed databases, instances)", and after three lowerings that count is wrong in a
 * way a future reader would act on. Stacks, Docker sites and managed databases all OWN
 * instances now, so the instance runtime is the single container authority for workloads;
 * what remains beside it is {@code BuildSandbox} (the build lane, which also passes a
 * tighter pids cap) and {@code HostPreflight} (the throwaway probe container). Place a new
 * authority against THAT map, not against a count. ResourceLimits is the caller-supplied half (cgroup caps
 * the operator configures per workload); this is the half the operator does not get
 * to weaken, but for one number: the process cap of ONE app, which an administrator sets on that app
 * ({@link ProcessCap#declared}) and which is stamped here all the same.
 *
 * AIDEV-NOTE: a {@link Profile} is an IMAGE-SHAPE declaration, NOT a trust declaration.
 * All four authorities declare {@link #SERVICE} today, tenant-authored instances
 * included, because ordinary published images are all built the same way (chown the data
 * directory as root, then drop to a service user). Nobody decided tenants are trusted.
 * The tenant-vs-operator boundary lives in the parts of this class that no profile can
 * move -- drop-ALL as the base, no-new-privileges, the pids cap and the structural
 * refusals -- plus the per-workload network policy
 * ({@code be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy}), which
 * covers every Docker tier: instances, stacks, Docker site releases and
 * managed databases each get their own network with the tenant-range denies applied and
 * read-back-verified. Host-process sites live in the host's own netns and cannot be given a
 * per-workload NETWORK, which is why they carry a uid-keyed nft policy instead
 * ({@code ProcessNetworkPolicy}); as of 2026-08-07 they are no longer a hardening hole
 * either -- {@code SystemUsers.execution} gives every spawn the same floor this
 * class stamps on a container (no-new-privileges plus a process cap, as
 * {@code setpriv --no-new-privs} and RLIMIT_NPROC).
 */
public final class ContainerHardening {

    /**
     * A workload kind's declared capability needs on top of the drop-ALL baseline.
     * Everything else in the baseline (no-new-privileges, the pids cap, the escape
     * refusals) is identical for every profile and is deliberately not parameterized.
     *
     * @param confinement the confinement this policy stamps on top, null for a workload that is not confined
     */
    public record Profile(@NonNull String name, @NonNull List<String> capabilities,
                          @Nullable Confinement confinement) {

        public Profile(@NonNull String name, @NonNull List<String> capabilities) {
            this(name, capabilities, null);
        }
    }

    /**
     * What a confined workload (an app's task sandbox) is held to beyond the baseline, all of it STAMPED by this policy.
     *
     * AIDEV-NOTE: the confined profile owns the keys an ordinary workload may set: a caller passing a network, a mount,
     * a user, a working directory, ports or groups is refused, and the policy stamps no network at all, a read-only
     * root, a size-limited noexec /tmp, the one working volume and a numeric non-root user. Only the memory and CPU
     * caps stay the caller's (the sandbox's own limits), and no swap is stamped beside the memory cap. That is the
     * "ReadonlyRootfs where the template allows" this class's recorded decision waited for: a sandbox's image is a
     * tool image run with a keeper command, never a service that chowns its data directory.
     *
     * @param uid        the numeric uid and gid every process runs as; never 0
     * @param tmpMb      the size of /tmp
     * @param workVolume the named volume mounted as the working folder, the sandbox's own
     * @param workPath   where the working folder is mounted, also the working directory
     */
    public record Confinement(long uid, int tmpMb, @NonNull String workVolume, @NonNull String workPath) {

        public Confinement {
            if (uid <= 0) {
                throw new Refused("REFUSED confinement: a confined workload runs as a non-root uid, got " + uid);
            }
        }
    }

    /** The HostConfig keys a confined workload's caller may still set: its own memory and CPU caps. */
    private static final Set<String> CONFINED_CALLER_KEYS = Set.of(fold("Memory"), fold("NanoCpus"));

    /** The create-body keys a confined workload's caller may set; the policy stamps the rest. */
    private static final Set<String> CONFINED_BODY_KEYS = Set.of(fold("Image"), fold("Labels"), fold("Cmd"),
        fold("Entrypoint"), fold("HostConfig"));

    /** The profile of a confined workload: no capability at all, and {@code confinement} stamped. */
    public static @NonNull Profile confined(@NonNull Confinement confinement) {
        return new Profile("confined", List.of(), confinement);
    }

    /**
     * A container setting this policy refuses: a Hohenheim defect or a forbidden declaration, never a daemon answer.
     * Its message is diagnostics; a deploy says it in words of its own.
     */
    public static class Refused extends IllegalArgumentException {

        public Refused(@NonNull String message) {
            super(message);
        }
    }

    /** A declared capability off the allow-list: the workload's own declaration, never a Hohenheim defect. */
    public static final class CapabilityRefused extends Refused {

        private final @NonNull String capability;

        public CapabilityRefused(@NonNull String capability, @NonNull String message) {
            super(message);
            this.capability = capability;
        }

        /** @return the refused capability, normalized */
        public @NonNull String capability() {
            return this.capability;
        }
    }

    /**
     * Drop ALL, add nothing back: a container that never needs to touch a uid, a gid
     * or a file it does not already own.
     *
     * AIDEV-NOTE: as of 2026-08-03 NO production workload kind declares this -- all four
     * authorities declare {@link #SERVICE}, because every one of them runs images of the
     * chown-then-drop shape (the instance tier moved here after the product decision that
     * generic tenant images must work out of the box). It is kept, and it is not theater:
     * it is the base every profile is built from (the drop-ALL half of {@link #applyTo}
     * is unconditional), it is what the hardening tests pin the alpine-shaped containers
     * to, and a kind whose image genuinely needs nothing declares it without a new
     * mechanism. If it is still undeclared by production code when a third profile is
     * proposed, that is the moment to argue it away -- not before.
     */
    public static final Profile STRICT = new Profile("strict", List.of());

    /**
     * The "root entrypoint chowns its data directory then drops to a service user"
     * image shape -- the overwhelming majority of published server images.
     *
     * AIDEV-NOTE: this set is measured, not copied. Against a real daemon,
     * postgres:17-alpine, mysql:8.0, mongo:7, redis:7-alpine and nginx:alpine all fail
     * to start under STRICT ("chown ... Operation not permitted", "failed switching to
     * 'postgres'", "setpriv: setresuid failed") and all start under this set. Narrower
     * variants are a TRAP and were measured too: dropping DAC_OVERRIDE and/or FOWNER
     * lets postgres come up on a FIRST boot and report "accepting connections", and
     * then the container dies on the next restart -- a silent-success shape, do not
     * "tighten" this without re-running the restart case. Re-measured 2026-12-07 on daystrom against
     * postgres:19-alpine and pgvector/pgvector:pg19 (Debian, postgres uid 999), data folder bound at
     * /var/lib/postgresql: STRICT fails ("chown ... Operation not permitted"), this set starts and restarts,
     * without DAC_OVERRIDE the first boot passes and the restart dies (the same trap), without FOWNER alone both
     * pass on 19, which is no reason to drop it while 17 engines run. It is still far below the
     * Docker default: NET_RAW (ARP/DNS spoofing on the bridge the container sits on;
     * every Docker tier now has its own network, and note that dropping NET_RAW never
     * blocked an ordinary connect() to a neighbour, which is what the network policy is
     * for -- a service that genuinely needs it declares it, see {@link #DECLARABLE}),
     * SETPCAP, SETFCAP, MKNOD,
     * SYS_CHROOT, AUDIT_WRITE and NET_BIND_SERVICE are all gone from this baseline.
     * NET_BIND_SERVICE is gone for a reason of its own: it grants no bind here (Docker sets
     * {@code net.ipv4.ip_unprivileged_port_start=0}), so a workload needs it only when its
     * binary carries it as a FILE capability, and that workload declares it.
     *
     * AIDEV-NOTE: KILL is IN this set since 2026-12-16, and it belongs to the same image shape: an init that stays
     * root and supervises a program it dropped to another user (s6-overlay in every linuxserver.io image,
     * supervisord) cannot signal that program without it, so every stop and every {@code s6-rc -d} waited out the
     * whole grace time and ended in a hard kill (Jellyfin with its database open, Gobelijn). Measured on daystrom
     * 2026-12-16 with lscr.io/linuxserver/syslog-ng (syslog-ng as uid 911 under a root s6): this set without KILL
     * stopped in 30.2 s with exit 137 on a 30 s grace, with it in 3.3 s with exit 0. It widens nothing beyond the
     * container: every container hohenheim creates has a pid namespace of its own ({@code PidMode} is refused
     * outright, see {@link #PERMITTED_KEYS}), so a signal reaches only the workload's own processes, which its root
     * already owns. It is in Docker's own default set.
     */
    public static final Profile SERVICE = new Profile("service",
        List.of("CHOWN", "DAC_OVERRIDE", "FOWNER", "SETGID", "SETUID", "KILL"));

    /**
     * The one helper that fills a guest from its backup (BorgRestores.fillGuest): what {@code borg extract
     * --numeric-ids} needs to put a system back as it was archived, and nothing else.
     *
     * AIDEV-NOTE: derived from what the extract does to each entry, in its order. CHOWN gives an entry its owner by
     * number; DAC_OVERRIDE writes into folders whose modes shut their owner out; FOWNER sets the modes, times and ACLs
     * of entries no longer root's; FSETID keeps a set-group-id bit whose group the helper is not in (without it the
     * kernel drops the bit silently and the mode differs); SETFCAP writes a file capability. Not SETUID, SETGID or
     * KILL: the extract takes no other identity and signals nothing. Not MKNOD: device nodes are left out and named.
     * Only a container labelled {@link #FILLS_GUEST} runs with it, and that label admits writable binds only to its
     * guest's own folder while the guest is stopped and, for a machine, its new data disks' folders
     * (InstanceBackups.isFillableGuestOf via {@link #refuseEscapes}); and the helper labelled {@link #FILLS_VOLUMES},
     * which puts an app's Docker volumes back as archived, the same extract into other places (an app's data keeps
     * owners, set-id bits and file capabilities as a system's does), admitted to the empty volumes its restore made.
     * No other container gets it.
     */
    public static final Profile GUEST_FILLER = new Profile("guest-filler",
        List.of("CHOWN", "DAC_OVERRIDE", "FOWNER", "FSETID", "SETFCAP"));

    /**
     * The one helper that fills a virtual machine from its backup (BorgRestores.fillMachine): it writes a disk image,
     * the firmware variables and the TPM state into the machine's folder, which Incus keeps {@code d--x------} root
     * before its first start, and each new data disk's image.
     *
     * AIDEV-NOTE: DAC_OVERRIDE alone, measured on Daystrom and with Borg 1.4.5 in this image (2026-12-19): writing
     * into that folder needs it even as root; without CHOWN Borg drops the owner silently (exit 0) and every file is
     * root's, and Incus gives the machine's files their owners at its start (a filled machine booted with its TPM).
     * With CHOWN Borg would also need FOWNER for the modes of files no longer root's. A machine's files carry no
     * set-id bits or file capabilities, so not the guest filler's FSETID or SETFCAP.
     */
    public static final Profile MACHINE_FILLER = new Profile("machine-filler", List.of("DAC_OVERRIDE"));

    /**
     * The one helper that writes a running app's routes on its networks of one's own (DockerInstanceRuntime): it runs
     * in that app's network namespace and nowhere else, with NET_ADMIN and nothing beside it.
     *
     * AIDEV-NOTE: the only profile a {@code container:} network mode is admitted for ({@link #joinedByRoutes}), and
     * only to the container of its own owner, so no app's network is ever another's to change. Its HostConfig may hold
     * that key alone: no mount, no port, no device. The app itself is never given NET_ADMIN by it. Measured on
     * Daystrom 2026-12-22 (docker run --cap-drop ALL --cap-add NET_ADMIN --network container:...): 467 ms.
     */
    public static final Profile NETWORK_ROUTES = new Profile("network-routes", List.of("NET_ADMIN"));

    /**
     * THE closed set of capabilities a container workload's author (a stack service, a
     * Docker container app) may declare on top of {@link #SERVICE}, each with the reason it
     * is on the list.
     *
     * AIDEV-NOTE: an ALLOW-list, never a deny-list, and never open-ended. The input is
     * compose-shaped content, and "CapAdd takes whatever string you type" is a privilege
     * escalation surface, not a feature -- {@code SYS_ADMIN}, {@code SYS_PTRACE},
     * {@code DAC_READ_SEARCH} and {@code SYS_MODULE} are container escapes in practice, and
     * a deny-list of today's known-bad names would silently admit tomorrow's. Declaring one
     * of these is an IMAGE-SHAPE statement exactly like declaring a {@link Profile} is (see
     * the class note): it says what the published image needs to start, and it does NOT
     * move the tenant boundary, which is the structural refusals, the pids cap and the
     * per-workload network policy -- none of which a declared capability can touch.
     *
     * AIDEV-NOTE: what is deliberately NOT here, with the reason, because these are the
     * ones an operator will ask for. {@code NET_ADMIN} would let a service reconfigure its
     * own interface address, and the workload network policy's accept rules are keyed on
     * the workload SUBNET -- a service that can give itself an address is a service that
     * can leave its own policy's scope. {@code SYS_NICE} grants SCHED_FIFO, which is not
     * bounded by the cpu cgroup quota, so one spinning real-time thread is a host DoS.
     * {@code MKNOD} is only harmless while the device cgroup stays restrictive, and this
     * class refuses {@code DeviceCgroupRules} rather than verifying it. {@code SETPCAP} and
     * {@code SETFCAP} exist to move capabilities around, which is the thing being bounded.
     * {@code NET_BIND_SERVICE} IS on the list, and the reason it once was not is the trap:
     * it was refused as "grants nothing" because Docker sets
     * {@code net.ipv4.ip_unprivileged_port_start=0} in every container. True for a bind,
     * wrong for an exec: the kernel refuses to exec a binary whose FILE capabilities with
     * the effective bit are not all in the bounding set ("Operation not permitted"), and
     * {@code coturn/coturn} ships {@code /usr/bin/turnserver} with
     * {@code cap_net_bind_service+ep}, so without the declaration that image cannot even start.
     */
    public static final Map<String, String> DECLARABLE =
        Collections.unmodifiableMap(BlastCollection.orderedStrings(
        "NET_RAW", "raw and packet sockets: ping, traceroute and DHCP clients in an"
            + " entrypoint. It is in Docker's own default set, and hohenheim's tenant-range"
            + " denies are DESTINATION-keyed, so a spoofed source address does not reach"
            + " anything a well-behaved one could not.",
        "IPC_LOCK", "mlock: database engines and secret-handling processes pin pages so"
            + " they never reach swap. The memory cgroup cap still bounds how much.",
        "SYS_CHROOT", "chroot: privilege-separating daemons (sshd, some entrypoints) call"
            + " it at startup. Without CAP_SYS_ADMIN there is no mount to escape through,"
            + " and it is in Docker's own default set.",
        "KILL", "signal a process owned by another uid: multi-uid supervisors (s6-overlay,"
            + " supervisord) need it to stop their children. Bounded by the pid namespace.",
        "AUDIT_WRITE", "write audit records: login/su in several base images refuse to run"
            + " without it. In Docker's own default set.",
        "NET_BIND_SERVICE", "bind a port below 1024: a binary carrying it as a FILE capability"
            + " (coturn's turnserver, setcap cap_net_bind_service+ep) cannot even be executed"
            + " without it in the bounding set. It is in Docker's own default set, and inside"
            + " the workload's own network namespace it allows only a bind the process can"
            + " already make there (Docker sets net.ipv4.ip_unprivileged_port_start=0)."));

    /**
     * Refusal reasons for capabilities an operator is likely to reach for, so the error
     * teaches instead of only saying no; anything else falls back to naming the allow-list.
     *
     * AIDEV-NOTE: NET_ADMIN stays undeclarable and its sentence stays true: the way out of a network of one's own is
     * GIVEN it by that network's fact ({@link GatewayRole}), stamped in {@link #applyTo}, never by its author.
     */
    private static final Map<String, String> REFUSAL_REASONS = Map.of(
        "SYS_ADMIN", "it is the container escape -- mount, pivot_root and the cgroup"
            + " filesystem are all one call away",
        "SYS_PTRACE", "it reads and writes the memory of any process in the namespace,"
            + " including one that still holds credentials",
        "SYS_MODULE", "it loads kernel modules, which is host root by definition",
        "DAC_READ_SEARCH", "it grants open_by_handle_at, which reaches files outside the"
            + " container's own filesystem",
        "NET_ADMIN", "it lets the workload change its own address, and the network policy"
            + " that isolates it is keyed on the subnet that address belongs to",
        "SYS_NICE", "SCHED_FIFO is not bounded by the cpu cgroup quota, so it is a host"
            + " denial of service",
        "MKNOD", "it is only harmless while the device cgroup stays restrictive, and this"
            + " policy refuses DeviceCgroupRules rather than verifying it",
        "SETFCAP", "moving capabilities around is exactly what this policy bounds",
        "SETPCAP", "moving capabilities around is exactly what this policy bounds");

    /**
     * THE closed set of HostConfig keys a caller may set, each with the reason it is on
     * the list. Every other key -- known escape, future Docker addition or typo -- is
     * REFUSED at {@link #refuseEscapes}.
     *
     * AIDEV-NOTE: this was a DENY-list until 2026-08-17, and the inversion is the whole
     * point rather than a refactor. A deny-list of today's escape-capable keys silently
     * admits tomorrow's, and it silently admitted several of today's: {@code VolumesFrom}
     * (inherits another container's mounts, including a volume holding host-reachable
     * state), {@code Runtime} (picks a different OCI runtime, e.g. one configured without
     * seccomp), {@code GroupAdd} (adds supplementary gids, {@code docker} among them),
     * {@code Ulimits} and {@code OomScoreAdj} (weaken the caps that bound a tenant's host
     * impact), {@code Tmpfs} and {@code StorageOpt} (unbounded host RAM / a storage knob
     * this tier cannot verify), {@code Isolation} and {@code Annotations} (runtime-level
     * switches with no reviewed meaning here) all reached the daemon verbatim. The same
     * mechanism that refuses those refuses whatever the next API version adds, because
     * permission is now DECLARED rather than danger being enumerated.
     *
     * AIDEV-NOTE: what the policy sets ITSELF is deliberately NOT here --
     * {@code CapDrop}/{@code CapAdd}/{@code SecurityOpt}/{@code PidsLimit}/{@code LogConfig}/{@code Ulimits}
     * are stamped in {@link #applyTo} AFTER this check, so a caller passing one is refused
     * exactly like a caller passing {@code Privileged}. A workload that wants a capability
     * declares a {@link Profile}; it does not append one. The unbounded log default is the
     * same story: the policy owns {@code LogConfig} so no caller can hand it back, or point
     * it at a driver the console lane cannot read.
     *
     * AIDEV-NOTE: three refusals that are RECORDED DECISIONS rather than mere omissions,
     * kept here because this list is where a later reader will come to re-open them.
     * {@code UsernsMode} is refused rather than set: per-container userns REMAPPING does
     * not exist in the Docker API (it is daemon-level {@code userns-remap} in daemon.json,
     * which hohenheim does not own), and the only thing the field can do here is "host",
     * i.e. opt a container OUT of remapping on a daemon that has it configured.
     * {@code ReadonlyRootfs} is refused because the threat model offers it
     * "where the template allows" and no template in this tier allows it -- published
     * images chown their data directory, write pid files and unpack assets into the
     * rootfs, so a read-only root would refuse to start the ordinary workload instead of
     * confining a hostile one.
     * {@code Binds} needs no entry of its own any more: a host path
     * reaches a workload as a bind-type entry in the permitted {@code Mounts}, and
     * {@link #requireVolumeRootSource} confines its source to the volume root this
     * deployment owns -- a bind of /var/run/docker.sock is still root on the host, and
     * still refused.
     */
    /**
     * THE closed set of TOP-LEVEL {@code /containers/create} keys a caller may set, each
     * with the reason it is on the list. Every other key is REFUSED at
     * {@link #refuseBodyKeys}, exactly as {@link #PERMITTED_KEYS} does one level down.
     *
     * AIDEV-NOTE: until 2026-08-23 only {@code HostConfig} was gated and the REST of the
     * create body reached the daemon verbatim, which made the sibling claim
     * ("a new instance kind cannot lose isolation by accident") false for everything
     * outside it. The proven bypass was {@code NetworkingConfig}: a second
     * {@code EndpointsConfig} entry attaches the container to ANY existing network at
     * create time -- another tenant's per-workload network included -- and the
     * per-workload policy chains, which are scoped to ONE subnet, match nothing for the
     * addresses it gets on the other one. The key is permitted rather than refused
     * because attaching in the CREATE body is what keeps a container off the default
     * bridge for the interval a post-hoc connect would leave it there
     * ({@code DockerInstanceRuntime.buildSpec}), so it is STRUCTURALLY CONSTRAINED
     * instead: see {@link #requireOwnNetworkEndpoint}.
     *
     * AIDEV-NOTE: what is deliberately NOT here, with the reason, because these are the
     * ones the next feature will reach for. {@code Entrypoint} moved to the permitted list
     * when a workload's files sibling got its consumer: an image whose entrypoint IS the
     * server (Pterodactyl's) cannot be kept asleep by a {@code Cmd}. {@code MacAddress}
     * hands the workload a chosen identity on the bridge
     * it shares with its neighbours. {@code Hostname}/{@code Domainname} are how a
     * container names itself to the daemon's embedded resolver, which is what a service
     * alias is for. {@code NetworkDisabled} would silently produce a workload the network
     * policy has nothing to bind to. {@code StopSignal},
     * {@code StopTimeout}, {@code Shell}, {@code Volumes} (anonymous volumes with no
     * owner labels, so unattributable debris) and the {@code AttachStd*} family are
     * refused not for danger but for the allow-list's whole point: permission is DECLARED
     * once a caller needs it and a reviewer has read the reason, never inherited by
     * silence -- which is exactly how {@code Tty} moved from this list to the permitted
     * one when the interactive console got its consumer.
     *
     * AIDEV-NOTE: {@code Labels} is LOAD-BEARING since the bind rule below reads the
     * instance identity off it. Forging it does not widen anything -- it re-attributes
     * the WHOLE container to the record it names, which is the identity every other rule
     * in this tier (removeIfOwnedBy, the reconciler, the volume rule here) then answers
     * against consistently. There is no spelling of the labels that grants a container
     * one record's ownership and another record's data.
     */
    public static final Map<String, String> PERMITTED_BODY_KEYS =
        Collections.unmodifiableMap(BlastCollection.orderedStrings(
        "Image", "the image reference the authority resolved; the workload is the image.",
        "Labels", "the OwnerLabels attribution every managed resource must carry, and the"
            + " identity the bind rule derives volume permission from.",
        "Cmd", "the command override an authority declares; running a command inside an"
            + " already-capability-bounded container buys nothing this policy bounds.",
        "Entrypoint", "the entrypoint override of a workload's files sibling (a sleep in the workload's own image, so"
            + " file verbs run as its user while it is stopped) and of a network's way in that carries its"
            + " members (its rules written before its client starts); replacing the program run inside an"
            + " already-capability-bounded container buys nothing Cmd does not.",
        "WorkingDir", "the application's declared working directory inside its existing"
            + " container filesystem; this adds no host mount or privilege, and every"
            + " mounted path remains subject to the ownership rules below.",
        "Env", "the workload's declared environment; product- and operator-authored, and"
            + " outside the isolation boundary by construction.",
        "User", "the DECLARED numeric uid a workspace, or an application that runs as its own user,"
            + " runs as. It cannot escalate past the"
            + " floor: CapDrop ALL plus no-new-privileges apply to uid 0 in the container"
            + " exactly as they apply to any other.",
        "ExposedPorts", "the container-side half of a declared publication, paired with"
            + " HostConfig.PortBindings which the ledger already claimed.",
        "Healthcheck", "the DECLARED in-workload probe; it runs a command in the container,"
            + " which Cmd already does.",
        "OpenStdin", "console stdin: attach is silently discarded without it, and the game"
            + " console lane takes commands on stdin.",
        "StdinOnce", "kept false beside OpenStdin so a console reconnect never half-closes"
            + " the workload's stdin.",
        "Tty", "the DECLARED pseudo-terminal of a ConsoleKind.TTY workload (an Alchemy app's"
            + " Janeway console): a terminal on the primary process's own stdio, which"
            + " isolates nothing differently from the pipe it replaces.",
        "NetworkingConfig", "attaching to the per-workload network AT CREATE, which is what"
            + " keeps the container off the default bridge for the window a post-hoc"
            + " connect would leave it there. Structurally constrained to that ONE network"
            + " below -- a second endpoint is the isolation bypass this gate closes.",
        "HostConfig", "the host-side half, gated key by key by PERMITTED_KEYS above."));

    /** {@link #PERMITTED_BODY_KEYS} folded once, for the same Go reason as below. */
    private static final Set<String> PERMITTED_BODY_FOLDED = PERMITTED_BODY_KEYS.keySet().stream()
        .map(ContainerHardening::fold)
        .collect(Collectors.toUnmodifiableSet());

    public static final Map<String, String> PERMITTED_KEYS =
        Collections.unmodifiableMap(BlastCollection.orderedStrings(
        "NetworkMode", "the per-workload private network the caller just created;"
            + " the host and container: spellings are refused below, so what this can name"
            + " is a network, never a namespace share.",
        "Mounts", "named volumes, tmpfs and the workload's own volume directories for its"
            + " declared storage; a bind-type entry whose source is NOT under the volume"
            + " root is refused below, because an arbitrary host path is not an isolation"
            + " boundary.",
        "PortBindings", "host port publication, materializing a port the allocator ledger"
            + " already claimed.",
        "Memory", "the operator-configured cgroup memory cap (ResourceLimits): a cap the"
            + " operator chooses, on top of policy the operator cannot weaken.",
        "MemoryReservation", "the app's declared reservation as the cgroup soft limit below"
            + " that cap (ResourceLimits): it only tells the kernel what to reclaim first under"
            + " pressure, and can never raise what the workload may use.",
        "NanoCpus", "the operator-configured cgroup cpu cap (ResourceLimits).",
        "MemorySwap", "the operator-configured swap beside that memory cap (ResourceLimits): memory plus swap, so it"
            + " can only bound what the workload may page out, never raise its memory.",
        "Dns", "the name server of a network of one's own: only its own address, and only for a member whose"
            + " connection that network is (checked against the member rows below); every packet it sends there still"
            + " passes the network's own rules.",
        "GroupAdd", "the groups of the shared folders the app may write in and the server's groups owning the device"
            + " files its device rows give it, exactly those, read from its use and device rows below: a group of the"
            + " shared window or of a device it holds, never the docker group or any other group of the host.",
        "Devices", "the device files of the server its app holds by its own device rows (a device file, a shared"
            + " graphics card's files), exactly those, each at its own path, read from the rows below; the device a"
            + " network's way out is given is stamped by this policy (GatewayRole), never passed."));

    /** {@link #PERMITTED_KEYS} folded once, because Go matches HostConfig fields case-insensitively. */
    private static final Set<String> PERMITTED_FOLDED = PERMITTED_KEYS.keySet().stream()
        .map(ContainerHardening::fold)
        .collect(Collectors.toUnmodifiableSet());

    /**
     * HostConfig namespace-sharing keys: "host" defeats the container boundary outright,
     * and {@code container:<id>} joins ANOTHER container's namespace.
     *
     * AIDEV-NOTE: the {@code container:} half is the network isolation's opt-out. A
     * workload created with {@code NetworkMode: "container:<other>"} runs in the other
     * container's network namespace -- it gets that container's addresses, is not on its
     * own private network, and the per-workload policy chains (which are scoped to a
     * SUBNET) match nothing for it. The private network would then be defeated by a
     * string, which is why this refusal lives here at the funnel and not in the instance
     * driver.
     *
     * AIDEV-NOTE: since the key gate became an allow-list, only {@code NetworkMode} can
     * still reach this VALUE check -- the other four are refused by name a few lines
     * earlier. They stay listed because this is the value guard any namespace key would
     * inherit if one were ever permitted, and a permitted namespace key with no value
     * check is the exact hole this list closes.
     */
    private static final List<String> NAMESPACE_KEYS = List.of(
        "PidMode", "IpcMode", "UTSMode", "NetworkMode", "CgroupnsMode");

    /** Prefix of a namespace value that joins another container's namespace. */
    private static final String JOIN_CONTAINER = "container:";

    /**
     * The label naming the hold a container reads ({@code InstanceVolumes.Planned#label}): its owner instance's own
     * held copies under that label are the bind sources it is admitted besides its folders, read only.
     */
    public static final String READS_HOLD = "hohenheim.reads-hold";

    /**
     * The label naming the guest a helper fills by its handle ({@code BorgRestores.fillGuest}): its owner's own guest,
     * whose folder, recomputed from the daemon and admitted only while that guest is stopped, is the bind it may write.
     */
    public static final String FILLS_GUEST = "hohenheim.fills-guest";

    /**
     * The label of the helper that fills EMPTY Docker volumes from an app's Borg archive (BorgRestores.fillVolumes): a
     * new app's, or those an in-place restore made beside the app's own. Each volume mount it has must be one its
     * owner's restore made for the definition, mounted at {@code /volumes/<position>}, recomputed
     * (InstanceBackups.isFillableVolumeOf); it is the one container admitted to mount a Docker volume writable under
     * this guard's look.
     */
    public static final String FILLS_VOLUMES = "hohenheim.fills-volumes";

    /**
     * The resource limits every managed container is stamped with: no core file, soft and hard alike.
     *
     * AIDEV-NOTE: Docker hands a container the daemon's own unlimited core limit, and on a host whose
     * {@code core_pattern} is a plain file name a crashing process (V8's out-of-memory abort, for one) writes a core
     * the size of its memory into its working directory, which is the app's own volume: it eats the app's disk and
     * rides along into its backups. The hard limit is 0 too, so nothing inside can raise it back (no profile can
     * declare CAP_SYS_RESOURCE). A container created before this keeps its old limit until it is next recreated.
     */
    private static final List<Map<String, Object>> ULIMITS = List.of(Map.of("Name", "core", "Soft", 0L, "Hard", 0L));

    private ContainerHardening() {}

    /**
     * Build the profile a workload actually runs with from a BASE profile plus the
     * capabilities its author declared, refusing anything outside {@link #DECLARABLE}.
     *
     * AIDEV-NOTE: this is the whole per-service capability mechanism, and it lives here
     * rather than in the deployer on purpose -- {@code CapAdd} is outside {@link #PERMITTED_KEYS},
     * so a caller has never been able to append one, and the only way to get a
     * capability is to come through a {@link Profile}. Making the declaration a profile
     * FACTORY keeps that true: the validation cannot be skipped by constructing a Profile
     * directly, because a Profile carrying an undeclarable capability is exactly what this
     * refuses to produce, and every four-authority call site already passes a Profile.
     *
     * @param base       the tier's image-shape profile, normally {@link #SERVICE}
     * @param name       what to call the derived profile (the workload, for diagnostics)
     * @param declared   capability names as authored; case and a {@code CAP_} prefix are
     *                   normalized, blanks are dropped, duplicates collapse
     * @return the base profile itself when nothing extra is declared
     * @throws IllegalArgumentException naming the capability and the reason it is refused
     */
    public static @NonNull Profile declaring(@NonNull Profile base, @NonNull String name,
                                             @NonNull List<String> declared) {
        List<String> capabilities = new ArrayList<>(base.capabilities());
        for (String raw : declared) {
            String capability = normalizeCapability(raw);
            if (capability.isEmpty()) {
                continue;
            }
            if (!DECLARABLE.containsKey(capability) && !capabilities.contains(capability)) {
                throw new CapabilityRefused(capability, "REFUSED capability '" + capability
                    + "' declared by '" + name + "': "
                    + REFUSAL_REASONS.getOrDefault(capability,
                        "it is not on the declarable allow-list")
                    + ". Declarable capabilities are " + DECLARABLE.keySet()
                    + "; everything else stays dropped.");
            }
            if (!capabilities.contains(capability)) {
                capabilities.add(capability);
            }
        }
        return capabilities.size() == base.capabilities().size()
            ? base : new Profile(name, List.copyOf(capabilities));
    }

    /** {@code cap_net_raw}, {@code NET_RAW} and {@code CAP_NET_RAW} are the same thing. */
    public static @NonNull String normalizeCapability(@NonNull String raw) {
        String capability = BlastString.upper(raw.trim());
        return capability.startsWith("CAP_") ? capability.substring(4) : capability;
    }

    /**
     * Stamp the baseline onto a container spec, refusing one that already carries an
     * escape.
     *
     * @param containerSpec the /containers/create body; its HostConfig is created when absent
     * @param profile       the workload kind's declared capability needs
     * @throws IllegalArgumentException when the spec sets a key this policy owns, a key
     *                                  outside either allow-list, a host namespace, a
     *                                  second network endpoint, or a bind of a host path
     *                                  its declared instance owner may not mount -- loud,
     *                                  never silently overwritten
     */
    public static void applyTo(@NonNull Map<String, Object> containerSpec, @NonNull Profile profile) {
        applyTo(containerSpec, profile, null);
    }

    /**
     * The process cap a caller asks this policy to stamp instead of the server's default ({@link #pidsLimit()}); null
     * for that default.
     *
     * AIDEV-NOTE: two factories because they are two rights. {@link #atMost} is a workload class's own smaller cap (a
     * build, a task sandbox): the lower of it and the default, so no such caller ever raises the cap.
     * {@link #declared} is an app's own {@code process_limit}, stamped as it is, above the default too: a browser app
     * needs more than 512 (Magpie's rehearsal, 2026-12-24: 535 with four browsers open, and at the cap Java started
     * no thread). Who may set it is judged where it is written, never here: a tenant changes no such setting and makes
     * no app with one above the default but its approved template's own (TenantWrites). Only the app's own container
     * and its pre-deploy command's are made with it (DockerInstanceRuntime), no other helper beside it, and a shared
     * database server's with what its connections need (DatabaseContainerKind.withProcesses). {@code
     * PidsLimit} itself stays outside {@link #PERMITTED_KEYS}, so a raw spec sets neither.
     *
     * @param processes the most processes the container may hold
     * @param declared  whether the number is the app's own, also above the default
     */
    public record ProcessCap(int processes, boolean declared) {

        /** @return the lower of {@code processes} and the server's default; null, that default, for none */
        public static @Nullable ProcessCap atMost(@Nullable Integer processes) {
            return processes == null ? null : new ProcessCap(processes, false);
        }

        /** @return an app's own process limit, exactly; null, the server's default, for an app that sets none */
        public static @Nullable ProcessCap declared(@Nullable Integer processes) {
            return processes == null || processes <= 0 ? null : new ProcessCap(processes, true);
        }
    }

    /** @return the {@code PidsLimit} a container asking for {@code cap} is stamped with */
    public static int processesOf(@Nullable ProcessCap cap) {
        if (cap == null || cap.processes() <= 0) {
            return pidsLimit();
        }
        return cap.declared() ? cap.processes() : Math.min(cap.processes(), pidsLimit());
    }

    /**
     * Stamp the baseline, optionally with a process cap other than the server's default.
     *
     * @param cap the caller's own process cap, or null for the server's default
     */
    public static void applyTo(@NonNull Map<String, Object> containerSpec,
                               @NonNull Profile profile,
                               @Nullable ProcessCap cap) {
        refuseBodyKeys(containerSpec);

        // Taken by FOLD and removed: a body carrying both "HostConfig" and "hostconfig"
        // would otherwise keep the sibling this method never hardened, and Go's decoder
        // reads whichever one it finds.
        Object existing = takeFolded(containerSpec, "HostConfig");
        Map<String, Object> hostConfig = new LinkedHashMap<>();
        if (existing instanceof Map<?, ?> map) {
            map.forEach((key, value) -> hostConfig.put(String.valueOf(key), value));
        }

        Object labels = takeFoldedView(containerSpec, "Labels");
        OwnerLabels.Owner owner = OwnerLabels.parse(labels instanceof Map<?, ?> map ? map : null);
        String readsHold = labels instanceof Map<?, ?> map && map.get(READS_HOLD) instanceof String held
            && !held.isBlank() ? held : null;
        String fillsGuest = labels instanceof Map<?, ?> map && map.get(FILLS_GUEST) instanceof String filled
            && !filled.isBlank() ? filled : null;
        boolean fillsVolumes = labels instanceof Map<?, ?> map && map.get(FILLS_VOLUMES) instanceof String volumes
            && !volumes.isBlank();
        if ((profile == GUEST_FILLER || profile == MACHINE_FILLER) != (fillsGuest != null || fillsVolumes)
                || fillsVolumes && (fillsGuest != null || profile != GUEST_FILLER)) {
            throw new Refused("REFUSED to create container: only the helper filling a guest (labelled " + FILLS_GUEST
                + ") or a new app's Docker volumes (labelled " + FILLS_VOLUMES + ") runs with a filler's"
                + " capabilities, and that helper runs with no other profile.");
        }
        refuseEscapes(hostConfig, owner, readsHold, fillsGuest, fillsVolumes, joinedByRoutes(hostConfig, profile, owner));
        NetworkCard connection = requireMembership(hostConfig, profile, owner);
        requireOwnNetworkEndpoint(containerSpec, hostConfig, connection);
        Confinement confinement = profile.confinement();
        if (confinement != null) {
            refuseUnconfined(containerSpec, hostConfig, cap);
        }
        // The routes helper of an app that is a way out is that app's by its labels, never the way out itself.
        boolean wayOut = confinement == null && profile != NETWORK_ROUTES
            && GatewayRole.holds(OwnerLabels.instanceIdOf(owner));

        hostConfig.put("CapDrop", List.of("ALL"));
        List<String> capabilities = new ArrayList<>(profile.capabilities());
        if (wayOut && !capabilities.contains(GatewayRole.CAPABILITY)) {
            capabilities.add(GatewayRole.CAPABILITY);
        }
        if (!capabilities.isEmpty()) {
            hostConfig.put("CapAdd", List.copyOf(capabilities));
        }
        // Blocks every setuid/file-capability escalation lane inside the container, which
        // is what makes dropping SETPCAP/SETFCAP stick rather than being re-earned.
        hostConfig.put("SecurityOpt", List.of("no-new-privileges"));
        hostConfig.put("PidsLimit", (long) processesOf(cap));
        hostConfig.put("LogConfig", logConfig());
        hostConfig.put("Ulimits", ULIMITS);
        if (confinement != null) {
            stampConfinement(containerSpec, hostConfig, confinement);
        }
        if (wayOut) {
            stampWayOut(hostConfig);
        }

        containerSpec.put("HostConfig", hostConfig);
    }

    /**
     * Stamps what a network's way out is given ({@link GatewayRole}): its tunnel device beside the device files of its
     * own rows, and its network settings; its capability is stamped with the profile's.
     */
    private static void stampWayOut(@NonNull Map<String, Object> hostConfig) {
        List<Object> devices = new ArrayList<>();
        if (takeFolded(hostConfig, "Devices") instanceof List<?> own) {
            devices.addAll(own);
        }
        Map<String, Object> tunnel = deviceEntry(GatewayRole.TUNNEL);
        if (devices.stream().noneMatch(each -> each instanceof Map<?, ?> entry
                && caseFolded(entry).equals(caseFolded(tunnel)))) {
            devices.add(tunnel);
        }
        hostConfig.put("Devices", List.copyOf(devices));
        hostConfig.put("Sysctls", new LinkedHashMap<>(GatewayRole.SYSCTLS));
    }

    /** @return the one shape a device file of the server reaches a container in: at its own path, read and written */
    public static @NonNull Map<String, Object> deviceEntry(@NonNull String path) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("PathOnHost", path);
        entry.put("PathInContainer", path);
        entry.put("CgroupPermissions", "rwm");
        return entry;
    }

    /**
     * Refuses a confined workload's create body that sets anything but its image, labels, command and its own memory
     * and CPU caps, or that leaves out its memory cap or its own process cap: the rest is this policy's to stamp.
     *
     * AIDEV-NOTE: a confined workload runs what nobody vetted, so its caps are required, never defaulted: a create
     * without a positive Memory (the no-swap stamp hangs off it) or without its own process cap is refused.
     */
    private static void refuseUnconfined(@NonNull Map<String, Object> containerSpec,
                                         @NonNull Map<String, Object> hostConfig,
                                         @Nullable ProcessCap cap) {
        for (Object key : containerSpec.keySet()) {
            if (!CONFINED_BODY_KEYS.contains(fold(String.valueOf(key)))) {
                throw new Refused("REFUSED to create a confined container: " + key + " is stamped by the policy"
                    + " or not set at all for a confined workload.");
            }
        }
        for (Object key : hostConfig.keySet()) {
            if (!CONFINED_CALLER_KEYS.contains(fold(String.valueOf(key)))) {
                throw new Refused("REFUSED to create a confined container: HostConfig." + key + " is stamped by"
                    + " the policy or not set at all for a confined workload; only Memory and NanoCpus are the"
                    + " caller's.");
            }
        }
        if (!(caseFolded(hostConfig).get(fold("Memory")) instanceof Number memory) || memory.longValue() <= 0) {
            throw new Refused("REFUSED to create a confined container: it needs a positive HostConfig.Memory, its"
                + " memory cap, which also stamps it no swap.");
        }
        if (cap == null || cap.processes() <= 0) {
            throw new Refused("REFUSED to create a confined container: it needs its own process cap.");
        }
    }

    /** Stamps what a confined workload is held to ({@link Confinement}); the caller set none of it. */
    private static void stampConfinement(@NonNull Map<String, Object> containerSpec,
                                         @NonNull Map<String, Object> hostConfig,
                                         @NonNull Confinement confinement) {
        hostConfig.put("NetworkMode", "none");
        hostConfig.put("ReadonlyRootfs", true);
        hostConfig.put("Tmpfs", Map.of("/tmp", "rw,noexec,nosuid,nodev,size=" + confinement.tmpMb() + "m"));
        hostConfig.put("Mounts", List.of(Map.of("Type", "volume", "Source", confinement.workVolume(),
            "Target", confinement.workPath(), "ReadOnly", false)));
        // Memory plus swap equal to the memory: a process past its cap is killed, never paged out to the host's swap.
        // refuseUnconfined already required the memory cap.
        hostConfig.put("MemorySwap", ((Number) caseFolded(hostConfig).get(fold("Memory"))).longValue());
        containerSpec.put("User", confinement.uid() + ":" + confinement.uid());
        containerSpec.put("WorkingDir", confinement.workPath());
    }

    /** @return the configured per-container process cap, never below 1 */
    public static int pidsLimit() {
        return HohenheimSettings.positiveOrDefault(HohenheimSettings.Security.CONTAINER_PIDS_LIMIT);
    }

    /**
     * The bounded logging every managed DOCKER container is stamped with.
     *
     * AIDEV-NOTE: an unrotated log is a TENANT-DRIVEN host-availability failure, which is
     * why the cap lives in this funnel and not at a call site: a workload that prints in a
     * loop fills the host's disk, and the daemon's own default for the json-file driver is
     * one file with no maximum size at all. Every managed container therefore gets
     * {@code max-size} x {@code max-file} as a hard ceiling on what it can occupy.
     *
     * AIDEV-NOTE: DOCKER-TIER ONLY, and the original claim ("every managed container's log
     * at the create funnel") was wider than this class can reach. This is
     * the Docker create funnel; INCUS instances (containers and VMs) never pass through it
     * and get no LogConfig equivalent, because they do not have the exposure it closes: an
     * Incus guest's own logs are written inside the INSTANCE's filesystem, which the Incus
     * tier bounds with its declarable root-disk cap ({@code SystemContainerKind.ROOT_DISK_GB}
     * -> the root device's {@code size}, a real pool/qgroup limit), so a workload printing
     * in a loop fills its own quota rather than the shared host disk the way a Docker
     * json-file log does. What is NOT claimed here: a root-disk cap left blank inherits the
     * pool default, so the Incus bound is DECLARABLE rather than unconditional. No knob was
     * invented to make the sentence true -- the sentence was narrowed to what is enforced.
     *
     * AIDEV-NOTE: the DRIVER is stamped too, not just its options, and that is deliberate
     * rather than incidental. Only {@code json-file} and {@code local} answer
     * {@code GET /containers/{id}/logs}, which is the lane the console tab and the
     * readiness matcher both read through -- a daemon configured with any other default
     * driver would silently take the console away, and a caller cannot re-point it because
     * {@code LogConfig} is outside {@link #PERMITTED_KEYS}. Naming the driver we depend on is
     * the honest half of depending on it.
     */
    private static @NonNull Map<String, Object> logConfig() {
        Map<String, Object> config = new LinkedHashMap<>();
        // AIDEV-NOTE: in bytes on purpose. The json-file driver parses max-size with go-units' FromHumanSize, which is
        // decimal ("10m" is ten million bytes), while the setting counts megabytes as every size here does, 1024 x
        // 1024 bytes each; a bare number is bytes to that parser.
        config.put("max-size", String.valueOf(ByteUnit.MEGABYTE.bytes(logMaxSizeMb())));
        config.put("max-file", String.valueOf(logMaxFiles()));
        Map<String, Object> logConfig = new LinkedHashMap<>();
        logConfig.put("Type", "json-file");
        logConfig.put("Config", config);
        return logConfig;
    }

    /** @return the configured rotation size of one container log file in megabytes (1024 x 1024 bytes), at least 1 */
    public static int logMaxSizeMb() {
        return HohenheimSettings.positiveOrDefault(HohenheimSettings.Security.CONTAINER_LOG_MAX_SIZE_MB);
    }

    /** @return how many rotated log files one container keeps, never below 1 */
    public static int logMaxFiles() {
        return HohenheimSettings.positiveOrDefault(HohenheimSettings.Security.CONTAINER_LOG_MAX_FILES);
    }

    /**
     * AIDEV-NOTE: every lookup below is CASE-FOLDED, and that is load-bearing rather than
     * defensive. The daemon unmarshals HostConfig with Go's encoding/json, whose field
     * matching "prefers an exact match but also accepts a case-insensitive one" -- so
     * {@code "privileged"}, {@code "capAdd"} and {@code "binds"} are all honoured by
     * Docker while a case-SENSITIVE guard sees three keys it has never heard of and waves
     * them through. The same fold applies to the namespace keys, to {@code Mounts} and to
     * a mount entry's own {@code Type}/{@code Source} members, because Go decodes those
     * structs the same way. Never compare a caller-supplied HostConfig key with equals().
     */
    private static void refuseEscapes(Map<String, Object> hostConfig, OwnerLabels.@Nullable Owner owner,
                                      @Nullable String readsHold, @Nullable String fillsGuest, boolean fillsVolumes,
                                      @Nullable String joined) {
        Map<String, Object> folded = caseFolded(hostConfig);
        for (Object rawKey : hostConfig.keySet()) {
            String key = String.valueOf(rawKey);
            if (!PERMITTED_FOLDED.contains(fold(key))) {
                throw new Refused("REFUSED to create container: HostConfig."
                    + key + " is not on ContainerHardening's permitted key list "
                    + PERMITTED_KEYS.keySet() + ", so it may not be set by a caller."
                    + " A workload that needs a capability declares a ContainerHardening.Profile;"
                    + " nothing declares a privilege escape. A key the policy stamps itself"
                    + " (CapDrop, CapAdd, SecurityOpt, PidsLimit, LogConfig, Ulimits) is refused here"
                    + " for the same reason: the policy owns it.");
            }
        }
        // AIDEV-NOTE: two spellings of one key are one field to the daemon, which keeps whichever its decoder meets
        // last, while every check here reads one of them: such a HostConfig is refused, never judged by half.
        if (folded.size() != hostConfig.size()) {
            throw new Refused("REFUSED to create container: its HostConfig spells one key twice " + hostConfig.keySet()
                + ", which the daemon reads as one field; no check here can tell which of them it would take.");
        }
        for (String key : NAMESPACE_KEYS) {
            Object value = folded.get(fold(key));
            if (value instanceof String text && text.equalsIgnoreCase("host")) {
                throw new Refused("REFUSED to create container: HostConfig."
                    + key + " = \"host\" shares a host namespace with the container, which is a"
                    + " container escape by definition.");
            }
            if (value instanceof String text && fold(text).startsWith(JOIN_CONTAINER)
                    && !(key.equals("NetworkMode") && text.equals(joined))) {
                throw new Refused("REFUSED to create container: HostConfig."
                    + key + " = \"" + text + "\" joins another container's namespace, which"
                    + " inherits that container's isolation instead of having any of its own"
                    + " (a workload sharing another workload's network namespace is not on its"
                    + " own private network and no per-workload policy applies to it).");
            }
        }
        if (folded.get(fold("Mounts")) instanceof List<?> mounts) {
            for (Object mount : mounts) {
                if (!(mount instanceof Map<?, ?> entry)) {
                    continue;
                }
                Map<String, Object> foldedMount = caseFolded(entry);
                Object type = foldedMount.get(fold("Type"));
                Integer volumeHolder = OwnerLabels.instanceIdOf(owner);
                if (type instanceof String kind && kind.equalsIgnoreCase("volume") && fillsVolumes) {
                    // Each volume it mounts, written: one its own restoring app's definition names and its landing
                    // made or its in-place restore filled beside, recomputed, at a place its extract writes to and
                    // nowhere else in the helper; nothing else, the cache included.
                    Object source = foldedMount.get(fold("Source"));
                    if (volumeHolder == null || !(source instanceof String named) || !InstanceBackups
                            .isFillableVolumeOf(named.trim(), foldedMount.get(fold("Target")), volumeHolder)) {
                        throw new Refused("REFUSED to create container: it fills the Docker volume '" + source
                            + "' at '" + foldedMount.get(fold("Target")) + "', which is no volume its own restoring"
                            + " app's restore made for its definition, or not where its filler writes.");
                    }
                    continue;
                }
                if (type instanceof String kind && kind.equalsIgnoreCase("volume") && readsHold != null
                        && Boolean.TRUE.equals(foldedMount.get(fold("ReadOnly")))) {
                    // A helper reading its app's hold reads a Docker volume only as one its app's definition names,
                    // for the row still sending, recomputed (a container stopped for its backup, BG8 wave 4).
                    Object source = foldedMount.get(fold("Source"));
                    if (volumeHolder == null || !(source instanceof String named)
                            || !InstanceBackups.isOwnDockerVolumeOf(named.trim(), volumeHolder, readsHold)) {
                        throw new Refused("REFUSED to create container: it reads the Docker volume '" + source
                            + "', which is no volume of its own app's definition sent by the hold it reads.");
                    }
                    continue;
                }
                if (type instanceof String text && text.equalsIgnoreCase("bind")) {
                    Object source = foldedMount.get(fold("Source"));
                    Integer holder = OwnerLabels.instanceIdOf(owner);
                    if (fillsGuest != null && holder != null && source instanceof String && InstanceBackups
                            .isFillableGuestOf(trimmed(source), holder, fillsGuest)) {
                        // Its own stopped guest's folder, recomputed from the daemon: the one place it writes.
                        continue;
                    }
                    if (readsHold != null && holder != null && source instanceof String && InstanceBackups
                            .isHeldGuestOf(trimmed(source), holder, readsHold)) {
                        // Its guest's own backup hold, recomputed from the guest's definition: read, never written.
                        if (!Boolean.TRUE.equals(foldedMount.get(fold("ReadOnly")))) {
                            throw new Refused("REFUSED to create container: it binds its guest's backup hold '"
                                + trimmed(source) + "' writable; a held copy is read only.");
                        }
                        continue;
                    }
                    requireVolumeRootSource(source);
                    if (readsHold != null && holder != null
                            && InstanceVolumes.isHeldCopyOf(trimmed(source), holder, readsHold)) {
                        // Its own held copy, recomputed from the label: read, never written.
                        if (!Boolean.TRUE.equals(foldedMount.get(fold("ReadOnly")))) {
                            throw new Refused("REFUSED to create container: it binds its own held copy '"
                                + trimmed(source) + "' writable; a held copy is read only.");
                        }
                        continue;
                    }
                    if (requireOwnVolumeSource(source, owner)
                            && !Boolean.TRUE.equals(foldedMount.get(fold("ReadOnly")))) {
                        throw new Refused("REFUSED to create container: it binds the shared folder '"
                            + trimmed(source) + "' writable while its app's use of it only reads; a use that reads"
                            + " is a read-only mount.");
                    }
                }
            }
        }
        requireOwnGroups(folded.get(fold("GroupAdd")), owner);
        requireOwnDevices(folded.get(fold("Devices")), owner);
    }

    /**
     * Device files are exactly those the owner's device rows give it, each in the one shape {@link #deviceEntry}
     * writes: never a device of the server no row names, and never at another path or with other permissions.
     */
    private static void requireOwnDevices(@Nullable Object devices, OwnerLabels.@Nullable Owner owner) {
        if (devices == null) {
            return;
        }
        Integer instanceId = OwnerLabels.instanceIdOf(owner);
        List<String> held = instanceId == null ? List.of() : InstanceDevices.deviceFilesOf(instanceId);
        if (!(devices instanceof List<?> entries)) {
            throw new Refused("REFUSED to create container: HostConfig.Devices " + devices + " is permitted only as"
                + " a list of the device files its app's own device rows give it.");
        }
        for (Object each : entries) {
            String path = each instanceof Map<?, ?> entry && entry.size() == 3
                && caseFolded(entry).get(fold("PathOnHost")) instanceof String onHost
                && caseFolded(entry).equals(caseFolded(deviceEntry(onHost))) ? onHost : null;
            if (path == null || !held.contains(path)) {
                throw new Refused("REFUSED to create container: HostConfig.Devices names " + each + ", which is no"
                    + " device file its app (" + instanceId + ") holds by a device row " + held + ", at its own path."
                    + " A device of the server reaches a workload through its app's rows alone.");
            }
        }
    }

    /**
     * Extra groups are exactly the groups of the shared folders the owner's use rows say it writes in and the server's
     * groups owning the device files its device rows give it: never the docker group, the disk group or any group the
     * caller names.
     */
    private static void requireOwnGroups(@Nullable Object groupAdd, OwnerLabels.@Nullable Owner owner) {
        if (groupAdd == null) {
            return;
        }
        Integer instanceId = OwnerLabels.instanceIdOf(owner);
        Set<String> allowed = new HashSet<>();
        if (instanceId != null) {
            for (Integer group : SharedFolders.writerGroupsOf(instanceId)) {
                allowed.add(String.valueOf(group));
            }
            for (Integer group : InstanceDevices.deviceGroupsOf(instanceId)) {
                allowed.add(String.valueOf(group));
            }
        }
        if (!(groupAdd instanceof List<?> groups) || groups.isEmpty()) {
            throw new Refused("REFUSED to create container: HostConfig.GroupAdd " + groupAdd + " is permitted only as"
                + " a list of the groups of the shared folders its app writes in and of the device files it holds.");
        }
        for (Object group : groups) {
            if (!allowed.contains(String.valueOf(group).trim())) {
                throw new Refused("REFUSED to create container: HostConfig.GroupAdd names group '" + group
                    + "', which is no group of a shared folder its app (" + instanceId + ") writes in nor of a device"
                    + " file it holds " + allowed + ". An extra group is how a workload reaches what the group may;"
                    + " the docker group is root.");
            }
        }
    }

    /**
     * The ONE host path a bind mount may name: a directory inside this deployment's volume
     * root, which is a tree the controller owns end to end ({@code InstanceVolumes}).
     *
     * AIDEV-NOTE: bind mounts used to be refused outright, and the reason ("a bind of
     * /var/run/docker.sock is root on the host") is still exactly right for an ARBITRARY
     * source. What changed is that Hohenheim now owns a directory tree of its own and mounts
     * volumes out of it, so the rule became a containment test instead of a ban. It is
     * TEXTUAL and deliberately strict: the source must be an absolute path, must start with
     * the volume root plus a separator, and may not contain a {@code ..} segment. A textual
     * test cannot see through a symlink, which is why nothing outside {@link
     * be.elevenways.hohenheim.server.instance.InstanceVolumes} may mint a bind source -- the
     * derivation there is what guarantees the path is one the controller created.
     *
     * AIDEV-NOTE: this is the OUTER bound only. It says "somewhere under the volume root",
     * which is a statement about this DEPLOYMENT and says nothing about which INSTANCE --
     * so on its own it let one instance bind another's data directory.
     * {@link #requireOwnVolumeSource} is the per-instance half and runs immediately after
     * it; keep both, they answer different questions.
     *
     * @throws IllegalArgumentException naming the refused source
     */
    static void requireVolumeRootSource(@Nullable Object rawSource) {

        String source = trimmed(rawSource);
        // The mount points of shared folders on other machines are the one bound beside the storage areas: the
        // per-instance half below still asks for the mounting app's use of that very folder.
        List<String> roots = new ArrayList<>(StorageAreas.allRoots());
        roots.add(PrivilegedHelper.REMOTE_ROOT);

        boolean contained = false;
        for (String root : roots) {
            if (source.startsWith(root + "/") && source.length() > root.length() + 1) {
                contained = true;
            }
        }

        for (String segment : source.split("/")) {
            if (segment.equals("..")) {
                contained = false;
                break;
            }
        }

        if (!contained) {
            throw new Refused("REFUSED to create container: a bind mount"
                + " of host path '" + source + "' is not an isolation boundary (a bind of"
                + " the Docker socket is root on the host). The only permitted bind source"
                + " is a volume directory under a storage area (" + String.join(", ", roots)
                + "), created by InstanceVolumes; everything else stays a named volume or a tmpfs.");
        }
    }

    /**
     * Refuse a create body carrying a top-level key outside {@link #PERMITTED_BODY_KEYS}.
     *
     * AIDEV-NOTE: the same discipline as {@link #refuseEscapes}, one level up, and for the
     * same reason -- a deny-list of today's dangerous body keys silently admits tomorrow's,
     * and it silently admitted {@code NetworkingConfig} for as long as this gate covered
     * only HostConfig.
     */
    private static void refuseBodyKeys(@NonNull Map<String, Object> containerSpec) {
        for (Object rawKey : containerSpec.keySet()) {
            String key = String.valueOf(rawKey);
            if (!PERMITTED_BODY_FOLDED.contains(fold(key))) {
                throw new Refused("REFUSED to create container: "
                    + key + " is not on ContainerHardening's permitted create-body key list "
                    + PERMITTED_BODY_KEYS.keySet() + ", so it may not be set by a caller."
                    + " Permission on this list is DECLARED with a reviewed reason, never"
                    + " inherited by silence; a key the product genuinely needs is added"
                    + " there with the reason it is safe here.");
            }
        }
    }

    /**
     * The ONE network a create body may attach to: the one its own {@code NetworkMode}
     * names, with no endpoint options.
     *
     * AIDEV-NOTE: THE proven bypass, closed structurally rather than by refusing the key.
     * {@code NetworkingConfig.EndpointsConfig} is a MAP of network name to endpoint
     * config, and Docker attaches the container to every entry in it -- so a second entry
     * naming an existing network (another tenant's per-workload network, a link network,
     * anything the daemon already has) put the container on it with no refusal anywhere.
     * The per-workload policy chains are keyed on ONE subnet, so the addresses it gets on
     * the second network are outside every deny rule that is supposed to bound it. Tying
     * the endpoint to {@code HostConfig.NetworkMode} means the attachment can only ever be
     * the network the value check a few lines up already vetted (no {@code host}, no
     * {@code container:<id>}), and a container that names no network mode may attach to
     * nothing at all.
     *
     * AIDEV-NOTE: the endpoint config must be EMPTY, which is what every authority emits.
     * A non-empty one carries {@code IPAMConfig} (the workload choosing its own address
     * inside a subnet-keyed policy), {@code Links} and {@code DriverOpts}; DNS aliases are
     * a CONNECT-time argument in this codebase ({@code connectContainerToNetwork}), never
     * a create-body one. Nothing legitimate loses anything here today, and a later need
     * arrives as a reviewed widening rather than as an unread map. The one widening: a member of a network of one's
     * own whose connection that network is, at its row's address and with its own names there as aliases
     * (2026-12-16), which only tell the network's other Docker apps the address the row gives it.
     *
     * @param connection the workload's card on the network of one's own its network mode names, from its member row;
     *                   null when its network mode names none
     * @throws IllegalArgumentException naming what was attached and what was permitted
     */
    private static void requireOwnNetworkEndpoint(@NonNull Map<String, Object> containerSpec,
                                                  @NonNull Map<String, Object> hostConfig,
                                                  @Nullable NetworkCard connection) {

        Object raw = caseFolded(containerSpec).get(fold("NetworkingConfig"));

        if (raw == null) {
            return;
        }

        if (!(raw instanceof Map<?, ?> config)) {
            throw new Refused("REFUSED to create container:"
                + " NetworkingConfig is not an object, so what it would attach the"
                + " container to cannot be read, let alone bounded.");
        }

        for (Object rawKey : config.keySet()) {
            if (!fold(String.valueOf(rawKey)).equals(fold("EndpointsConfig"))) {
                throw new Refused("REFUSED to create container:"
                    + " NetworkingConfig." + rawKey + " is not EndpointsConfig, which is"
                    + " the only member of it this policy has reviewed.");
            }
        }

        Object endpointsRaw = caseFolded(config).get(fold("EndpointsConfig"));
        String networkMode = caseFolded(hostConfig).get(fold("NetworkMode")) instanceof String mode
            ? mode : null;

        if (!(endpointsRaw instanceof Map<?, ?> endpoints) || endpoints.size() != 1) {
            throw new Refused("REFUSED to create container:"
                + " NetworkingConfig.EndpointsConfig must attach the container to EXACTLY"
                + " ONE network -- the private one this workload's own policy is keyed to."
                + " A second endpoint puts it on a network whose subnet no deny rule of"
                + " this workload names, which is the per-workload isolation bypassed by a"
                + " map entry.");
        }

        Map.Entry<?, ?> only = endpoints.entrySet().iterator().next();
        String attached = String.valueOf(only.getKey());

        if (networkMode == null || !networkMode.equals(attached)) {
            throw new Refused("REFUSED to create container: it would attach"
                + " to network '" + attached + "' while HostConfig.NetworkMode names "
                + (networkMode == null ? "no network at all" : "'" + networkMode + "'")
                + ". The create-body attachment may only ever be the workload's own"
                + " network, which is the one the namespace value check above vetted.");
        }

        if (!(only.getValue() instanceof Map<?, ?> options) || !(options.isEmpty() || ownNetworkAddress(connection,
                options))) {
            throw new Refused("REFUSED to create container: the endpoint"
                + " config for network '" + attached + "' is not empty. Endpoint options"
                + " (IPAMConfig, Links, DriverOpts) are not reviewed here -- a workload"
                + " choosing its own address inside a subnet-keyed policy is the policy"
                + " deciding nothing. DNS aliases are a connect-time argument. The one exception is the"
                + " member's own address on a network of one's own, as its member row gives it, as"
                + " IPAMConfig.IPv4Address, with its own names there as its Aliases or none.");
        }
    }

    /**
     * Whether an endpoint's options are only the member's own fixed address on its network of one's own, exactly as
     * its member row gives it, and at most its own names there as its aliases: that network's rules are keyed to its
     * bridge, never to an address, and a name only tells the network's other Docker apps that address.
     */
    private static boolean ownNetworkAddress(@Nullable NetworkCard connection, @NonNull Map<?, ?> options) {
        Map<String, Object> folded = caseFolded(options);
        Object aliases = folded.get(fold("Aliases"));
        if (connection == null || options.size() != (aliases == null ? 1 : 2)
                || !(folded.get(fold("IPAMConfig")) instanceof Map<?, ?> ipam) || ipam.size() != 1) {
            return false;
        }
        return connection.address().equals(caseFolded(ipam).get(fold("IPv4Address")))
            && (aliases == null || aliases instanceof List<?> named && named.equals(connection.ownNames()));
    }

    /**
     * @return the network mode the routes helper ({@link #NETWORK_ROUTES}) runs under, null for any other profile
     * @throws Refused unless its HostConfig holds that mode alone and it names the container of the helper's own app
     */
    private static @Nullable String joinedByRoutes(@NonNull Map<String, Object> hostConfig, @NonNull Profile profile,
                                                   OwnerLabels.@Nullable Owner owner) {
        if (profile != NETWORK_ROUTES) {
            return null;
        }
        String mode = hostConfig.size() == 1 && hostConfig.get("NetworkMode") instanceof String only ? only : "";
        ControllerScope.Scoped app = mode.startsWith(JOIN_CONTAINER)
            ? ControllerScope.parse(mode.substring(JOIN_CONTAINER.length())) : null;
        if (app == null || !app.isOurs() || !ControllerScope.KIND_INSTANCE.equals(app.kind())
                || !OwnerLabels.matches(owner, InstanceModel.MODEL_ID, app.discriminator())) {
            throw new Refused("REFUSED to create container: the routes helper runs in the network namespace of its own"
                + " app's container and holds nothing else, got " + hostConfig + " for owner " + owner + ".");
        }
        return mode;
    }

    /**
     * A network of one's own is joined by its members alone, read from the member rows and never from a name's shape:
     * a network mode naming one must be the connection of the workload's own app there; {@code Dns} may only name
     * that network's own address; and a member holds no raw socket ({@code NET_RAW}), with which it could send as
     * another member's address or answer for the network's gateway (Incus guests are held to theirs by their card's
     * filters instead).
     *
     * @return the workload's card when its network mode names a network of one's own, null when it names none
     */
    private static @Nullable NetworkCard requireMembership(@NonNull Map<String, Object> hostConfig,
                                                           @NonNull Profile profile,
                                                           OwnerLabels.@Nullable Owner owner) {
        Map<String, Object> folded = caseFolded(hostConfig);
        String networkMode = folded.get(fold("NetworkMode")) instanceof String mode ? mode : null;
        Integer instanceId = OwnerLabels.instanceIdOf(owner);
        NetworkCard connection = null;
        if (NetworkCard.isOwnDockerNetwork(networkMode)) {
            connection = OwnNetworks.connectionOn(instanceId, networkMode);
            if (connection == null) {
                throw new Refused("REFUSED to create container: its network mode names '" + networkMode + "', a"
                    + " network of one's own, while its owner (" + instanceId + ") is no member of it taking its way"
                    + " out. A network of one's own is joined through its member rows alone.");
            }
        }
        Object dns = folded.get(fold("Dns"));
        if (dns != null && (connection == null || !(dns instanceof List<?> servers) || servers.size() != 1
                || !connection.gateway().equals(servers.getFirst()))) {
            throw new Refused("REFUSED to create container: HostConfig.Dns " + dns + " is permitted only as the one"
                + " address of the network of one's own that is the workload's connection"
                + (connection == null ? ", and it has none." : " (" + connection.gateway() + ")."));
        }
        String network = instanceId == null || profile.capabilities().stream().noneMatch(capability ->
                "NET_RAW".equals(normalizeCapability(capability))) ? null
            : OwnNetworks.networkOf(OwnNetworks.appOf(instanceId));
        if (network != null) {
            throw new Refused("REFUSED to create container: it declares NET_RAW while its app is on network "
                + network + ". A raw socket sends as any address and answers for any"
                + " neighbour, which a network of one's own keeps its members from; take it off the network first.");
        }
        return connection;
    }

    /**
     * The instance-level half of bind containment: a bind source must be a volume
     * directory THIS container's owner may mount.
     *
     * AIDEV-NOTE: {@link #requireVolumeRootSource} above is the OUTER bound (somewhere
     * under the volume root) and it was, until 2026-08-23, the whole rule -- which made
     * containment between instances entirely conventional: instance A's spec could legally
     * bind instance B's data directory, and nothing structural stopped it. Proven live:
     * one extra bind naming a neighbour's volume directory passed this funnel with no
     * refusal and was caught only by a kernel-side mountinfo assertion. This is the
     * structural half. The identity comes off the create body's OWN owner labels -- the
     * attribution every managed resource already carries and that {@code removeIfOwnedBy}
     * and the reconciler already answer against -- so no call site had to be trusted to
     * pass it, and a caller that omits the labels can bind NOTHING rather than anything.
     *
     * AIDEV-NOTE: the permitted set is {itself} plus whatever
     * {@code ApplicationReleases.linkOwnerOf} derives from the instance RECORD, which is
     * how a release container legitimately mounts its APPLICATION's volumes. That is one
     * derivation asked from two sides, not a second rule: the release lane cannot widen
     * here without widening there.
     *
     * @return whether the source must be mounted read only ({@link InstanceVolumes#requireMountableBy})
     * @throws IllegalArgumentException naming the source, this container's owner and the
     *                                  instance the directory actually belongs to
     */
    static boolean requireOwnVolumeSource(@Nullable Object rawSource,
                                          OwnerLabels.@Nullable Owner owner) {

        String source = trimmed(rawSource);
        Integer instanceId = OwnerLabels.instanceIdOf(owner);

        if (instanceId == null) {
            throw new Refused("REFUSED to create container: it binds host"
                + " path '" + source + "' while declaring no instance owner ("
                + OwnerLabels.MODEL + "=" + InstanceModel.MODEL_ID + " plus a numeric "
                + OwnerLabels.ID + "). A bind is permitted per INSTANCE, so a container"
                + " with no instance identity may bind nothing: there is nobody to check"
                + " the directory against.");
        }

        return InstanceVolumes.requireMountableBy(source, instanceId);
    }

    /**
     * Remove EVERY entry whose key folds to {@code name} and return the value Go would
     * have decoded (the exact spelling when present, else the first).
     */
    private static @Nullable Object takeFolded(@NonNull Map<String, Object> source,
                                               @NonNull String name) {
        Object exact = null;
        Object first = null;
        boolean found = false;
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            if (!fold(entry.getKey()).equals(fold(name))) {
                continue;
            }
            if (entry.getKey().equals(name)) {
                exact = entry.getValue();
            } else if (!found) {
                first = entry.getValue();
            }
            found = true;
        }
        source.keySet().removeIf(key -> fold(key).equals(fold(name)));
        return exact != null ? exact : first;
    }

    /** {@link #takeFolded} without the removal: the value Go would decode for {@code name}. */
    private static @Nullable Object takeFoldedView(@NonNull Map<String, Object> source,
                                                   @NonNull String name) {
        Object exact = source.get(name);
        return exact != null ? exact : caseFolded(source).get(fold(name));
    }

    /**
     * A case-folded view of a caller-supplied map, matching how Go's encoding/json resolves
     * a JSON member onto a struct field.
     *
     * @return the entries keyed by {@link #fold}ed name; a duplicate fold keeps the FIRST
     *         entry, which is the one Go's exact-match preference would also pick when one
     *         of the two is spelled canonically
     */
    private static @NonNull Map<String, Object> caseFolded(@NonNull Map<?, ?> source) {
        Map<String, Object> folded = new LinkedHashMap<>();
        source.forEach((key, value) -> folded.putIfAbsent(fold(String.valueOf(key)), value));
        return folded;
    }

    /** ROOT-locale lowercasing; a locale-sensitive fold would turn "PidsLimit" into a Turkish miss. */
    private static @NonNull String fold(@NonNull String value) {
        return value.toLowerCase(Locale.ROOT);
    }
}
