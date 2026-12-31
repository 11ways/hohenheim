package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.host.PreflightStatus;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.PinnedImages;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import be.elevenways.hohenheim.server.security.NftRunner;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import java.time.Duration;
import be.elevenways.protoblast.server.build.BuildStamp;
import be.elevenways.protoblast.server.build.BuildStamps;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Verification, not declaration: every probe here reads KERNEL truth (a running
 * probe container's own /proc and cgroup files, a real nft transaction, a real
 * network create) instead of trusting daemon JSON -- the anti-theater stance
 * ContainerHardeningTest established. The report is STORED on the host record
 * ({@code capabilities} + {@code probed_at} + {@code preflight_ok}); the in-memory
 * Summary already proved itself useless to an allocator.
 *
 * AIDEV-NOTE: a check that cannot run (no sudo nft, ssh down) FAILS with the real
 * error text; there is no skip status. A host nobody could verify is a host nobody
 * may admit -- that refusal is the named prerequisite the container-hardening and
 * networking work both deferred to here.
 */
public final class HostPreflight {

    // AIDEV-NOTE: the tokens are READ OFF PreflightStatus, which is the declaring home of
    // the pass/warn/fail vocabulary (it also carries the badge fact the views render). These
    // aliases stay because a Check's status is a stored STRING -- the capabilities JSON on
    // every existing host record already carries these tokens.
    public static final String STATUS_PASS = PreflightStatus.PASS.token();
    public static final String STATUS_WARN = PreflightStatus.WARN.token();
    public static final String STATUS_FAIL = PreflightStatus.FAIL.token();

    /**
     * The stored fact carrying a host's total memory in BYTES, written by both batteries
     * and read as the denominator of every placement decision on that host.
     */
    public static final String MEM_TOTAL_FACT = HostFact.MEM_TOTAL.token();

    /** Oldest daemon API we accept: 1.41 = Docker 20.10, the floor our request shapes assume. */
    static final String MIN_API_VERSION = "1.41";

    /** The stored check carrying whether the kernel probe container ran and answered at all. */
    public static final String CONTAINER_KERNEL_CHECK = "container_kernel";

    /**
     * Every check name the Docker battery can ever store: a stored entry outside this set
     * was written by another battery (a runtime flip) or by a retired check, and a full run
     * of this battery drops it (see {@link #store(String, Report, Set)}).
     *
     * AIDEV-NOTE: {@code HostPreflightBatteryTest} runs the battery against a scripted
     * daemon and asserts every check it produces is declared here, so a new check that is
     * not listed fails the build instead of being dropped on the next partial run.
     */
    public static final Set<String> DOCKER_BATTERY = Set.of("daemon", "api_version",
        CONTAINER_KERNEL_CHECK, "cgroup_pids_controller", "pids_limit_enforced", "seccomp",
        "no_new_privs", "userns_remap", "lsm", "network_headroom", "nftables", PrivilegedHelperCheck.NAME,
        VolumeBackends.ACCOUNTING_CHECK);

    /**
     * One named probe. Only {@code required} checks decide the verdict.
     *
     * @param detail what it found as stored text: the finding in the installation's content locale
     * @param found  what it found as a finding, null on a hand-written check whose detail reads verbatim
     */
    public record Check(@NonNull String name, @NonNull String status, boolean required,
                        @NonNull String detail, PreflightFinding.@Nullable Found found) {

        /** A hand-written check (a fixture, a stored refusal): its detail is its own text and reads verbatim. */
        public Check(@NonNull String name, @NonNull String status, boolean required, @NonNull String detail) {
            this(name, status, required, detail, null);
        }

        /** @return a battery's check, its detail the finding's words */
        public static @NonNull Check of(@NonNull String name, @NonNull String status, boolean required,
                                        PreflightFinding.@NonNull Found found) {
            return new Check(name, status, required, found.text(), found);
        }

        public boolean failed() {
            return STATUS_FAIL.equals(this.status);
        }
    }

    /**
     * The whole preflight outcome; {@code passed} = no REQUIRED check failed.
     * {@code daemonFailure} carries the TYPED classification of an unreachable daemon so
     * persistence never has to re-derive a kind out of prose it composed itself.
     */
    public record Report(@NonNull List<Check> checks, @NonNull Map<String, Object> facts,
                         boolean passed, @NonNull Instant at,
                         HostProbe.@Nullable Outcome daemonFailure) {

        public @Nullable Check check(@NonNull String name) {
            for (Check check : this.checks) {
                if (check.name().equals(name)) {
                    return check;
                }
            }
            return null;
        }
    }

    private HostPreflight() {
    }

    /**
     * Run the full preflight against one inventoried host and STORE the outcome on its
     * record (capabilities JSON, probed_at, preflight_ok, health columns), with its disk
     * measured on the same contact when the daemon answered.
     *
     * AIDEV-NOTE: Check again is the host page's one verb and stands in for Probe now, so it
     * measures the disk the heartbeat measures ({@link HostDisk}); before, a host checked
     * right after a restart still read "No disk reading yet" until the hourly sweep.
     *
     * @throws IllegalArgumentException when no such server exists
     */
    public static @NonNull Report runAndStore(@NonNull String serverName) {
        HostService servers = new HostService();
        Row server = Models.get(HostModel.class).findByName(serverName);
        if (server == null) {
            throw new IllegalArgumentException("No server named '" + serverName + "'");
        }
        // The volume backend is a property of the host's FILESYSTEM, not of its daemon, so
        // it is probed for both runtimes before the daemon battery branches. Its own
        // failures are stored as `unchecked` (VolumeBackends.probe), never thrown.
        VolumeBackends.Detection volumes = VolumeBackends.probe(server);
        VolumeBackends.store(server, volumes);
        // Its further storage areas are probed alike, each at its own root; one not answering keeps its last finding.
        StorageAreas.refresh(server);
        Report report;
        // The runtime declaration is DATA on the record: an Incus host gets the Incus
        // battery through the same store funnel, never a Docker probe aimed at it.
        if (HostModel.isIncus(server)) {
            report = IncusPreflight.runAndStore(server);
        } else {
            try {
                // The SAME per-server nft lane the workload policy applier uses -- what this
                // probe proves is what a deploy will later rely on, not a lookalike.
                report = run(servers.clientFor(serverName), NftRunner.forHost(server), HostShell.forHost(server));
            } catch (HostKeys.HostTrustException refusal) {
                // An unpinned host cannot be probed at all -- that refusal is itself the
                // verdict, and it must be STORED like any other, not thrown at the operator
                // as an untyped stack trace.
                HostProbe.Outcome outcome = HostProbe.classify(refusal);
                report = new Report(List.of(Check.of("daemon", STATUS_FAIL, true, unreachable(outcome))),
                    Map.of(), false, Now.instant(), outcome);
            }
            store(serverName, report, DOCKER_BATTERY);
        }
        PrivilegedHelperCheck.askAndStore(server);
        Row probed = Models.get(HostModel.class).findByName(serverName);
        if (probed != null) {
            storeCheck(probed, VolumeBackends.ACCOUNTING_CHECK, VolumeBackends.accountingCheck(volumes));
        }
        if (report.daemonFailure() == null && report.check("daemon") != null) {
            DiskSpace disk = HostDisk.measure(serverName);
            if (disk != null) {
                HostProbe.recordSuccess(serverName, null, disk, null, HostStorage.read(serverName));
            }
        }
        return report;
    }

    /**
     * The probe battery against one daemon, with an injectable nft seam so tests can
     * point the nft half at a private netns while the container half runs against the
     * real daemon.
     *
     * @param host the shell of the daemon's host, whose routes the probe network's block must not overlap
     */
    public static @NonNull Report run(@NonNull DockerClient docker, @NonNull NftRunner nft, @NonNull HostShell host) {
        List<Check> checks = new ArrayList<>();
        Map<String, Object> facts = new LinkedHashMap<>();
        HostProbe.Outcome[] daemonFailure = new HostProbe.Outcome[1];

        Map<String, Object> info = probeDaemon(docker, checks, facts, daemonFailure);
        if (info != null) {
            checkApiVersion(facts, checks);
            probeContainerKernel(docker, checks);
            checkNetworkHeadroom(docker, host, checks, facts);
        }
        checkNftables(nft, checks);

        boolean passed = info != null;
        for (Check check : checks) {
            if (check.required() && check.failed()) {
                passed = false;
            }
        }
        return new Report(List.copyOf(checks), facts, passed, Now.instant(), daemonFailure[0]);
    }

    // -- individual probes ----------------------------------------------------

    private static @Nullable Map<String, Object> probeDaemon(DockerClient docker,
                                                             List<Check> checks,
                                                             Map<String, Object> facts,
                                                             HostProbe.Outcome[] failure) {
        try {
            Map<String, Object> version = docker.version();
            Map<String, Object> info = docker.info();
            facts.put(HostFact.DOCKER_VERSION.token(), Objects.toString(version.get("Version"), ""));
            facts.put(HostFact.API_VERSION.token(), Objects.toString(version.get("ApiVersion"), ""));
            facts.put(HostFact.KERNEL_VERSION.token(), Objects.toString(version.get("KernelVersion"), ""));
            facts.put(HostFact.OS.token(), Objects.toString(info.get("OperatingSystem"), ""));
            facts.put(HostFact.OS_TYPE.token(), Objects.toString(info.get("OSType"), ""));
            facts.put(HostFact.ARCHITECTURE.token(), Objects.toString(info.get("Architecture"), ""));
            facts.put(HostFact.NCPU.token(), numberOf(info.get("NCPU")));
            facts.put(HostFact.MEM_TOTAL.token(), memTotalOf(info));
            facts.put(HostFact.CGROUP_VERSION.token(), Objects.toString(info.get("CgroupVersion"), ""));
            facts.put(HostFact.CGROUP_DRIVER.token(), Objects.toString(info.get("CgroupDriver"), ""));
            facts.put(HostFact.CONTAINERS.token(), numberOf(info.get("Containers")));
            facts.put(HostFact.CONTAINERS_RUNNING.token(), numberOf(info.get("ContainersRunning")));
            facts.put(HostFact.IMAGES.token(), numberOf(info.get("Images")));
            checks.add(Check.of("daemon", STATUS_PASS, true, PreflightFinding.DOCKER_REACHABLE.with(
                "version", facts.get(HostFact.DOCKER_VERSION.token()))));
            return info;
        } catch (Exception error) {
            HostProbe.Outcome outcome = HostProbe.classify(error);
            failure[0] = outcome;
            checks.add(Check.of("daemon", STATUS_FAIL, true, unreachable(outcome)));
            return null;
        }
    }

    /** An unreachable daemon as a finding: the probe failure's words and its own message. */
    static PreflightFinding.@NonNull Found unreachable(HostProbe.@NonNull Outcome outcome) {
        HostProbe.FailureKind kind = outcome.kind();
        return PreflightFinding.DAEMON_UNREACHABLE.with(PreflightFinding.FAILURE_ARG,
            kind != null ? kind.token : "", "error", String.valueOf(outcome.detail()));
    }

    private static void checkApiVersion(Map<String, Object> facts, List<Check> checks) {
        checks.add(apiVersionCheck(String.valueOf(facts.get(HostFact.API_VERSION.token()))));
    }

    /**
     * The api_version verdict for one daemon-reported version string.
     *
     * AIDEV-NOTE: compared per dotted component as integers, never as a double: "1.100"
     * parses to 1.1 and "1.9" to 1.9, so a double comparison refused a newer daemon and
     * admitted an older one.
     */
    static @NonNull Check apiVersionCheck(@NonNull String api) {
        Integer order = compareVersions(api, MIN_API_VERSION);
        if (order == null) {
            return Check.of("api_version", STATUS_FAIL, true,
                PreflightFinding.API_VERSION_UNREADABLE.with("version", api));
        }
        return Check.of("api_version", order >= 0 ? STATUS_PASS : STATUS_FAIL, true,
            PreflightFinding.API_VERSION.with("version", api, "minimum", MIN_API_VERSION));
    }

    /**
     * Compare two dotted numeric versions component by component, a missing component
     * reading as zero.
     *
     * @return negative, zero or positive like a comparator; null when either side is not a
     *         dotted sequence of non-negative integers
     */
    static @Nullable Integer compareVersions(@NonNull String left, @NonNull String right) {
        int[] a = versionComponents(left);
        int[] b = versionComponents(right);
        if (a == null || b == null) {
            return null;
        }
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            int x = i < a.length ? a[i] : 0;
            int y = i < b.length ? b[i] : 0;
            if (x != y) {
                return Integer.compare(x, y);
            }
        }
        return 0;
    }

    private static int @Nullable [] versionComponents(@NonNull String version) {
        String trimmed = version.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        String[] parts = trimmed.split("\\.", -1);
        int[] components = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 9 || !part.chars().allMatch(Character::isDigit)) {
                return null;
            }
            components[i] = Integer.parseInt(part);
        }
        return components;
    }

    /**
     * Kernel truth from INSIDE a running hardened probe container: delegated pids
     * controller, the pids cap actually enforced, seccomp filtering, no_new_privs,
     * user-namespace remapping and LSM confinement. A {@code PidsLimit} a host silently
     * ignores is exactly the reports-success defect the hardening baseline would
     * otherwise rest on.
     *
     * AIDEV-NOTE: userns and the LSM label moved HERE from the daemon's own
     * {@code SecurityOptions} list on 2026-08-07, for the reason the
     * {@code kernel_isolation_lane} check moved the day before: {@code name=userns} in an
     * Info response is a CLAIM about how the daemon was configured, and this battery's
     * whole stance is that a claim is not evidence. {@code /proc/self/uid_map} is the
     * kernel's own answer -- an unremapped container reads {@code 0 0 4294967295}, a
     * remapped one reads a non-zero host offset with a bounded range -- and
     * {@code /proc/1/attr/current} is the LSM label the kernel actually attached, which is
     * empty or unreadable when no LSM confines the container at all.
     */
    private static void probeContainerKernel(DockerClient docker, List<Check> checks) {
        String name = "hohenheim-preflight-" + System.nanoTime();
        int expectedPids = ContainerHardening.pidsLimit();
        try {
            // Pinned by digest: the verdict this probe feeds must not move with a floating tag.
            try {
                docker.ensureImage(PinnedImages.ALPINE, null);
            } catch (IOException | RuntimeException unobtainable) {
                // AIDEV-NOTE: named, because a host without registry access that only has
                // some OTHER alpine (alpine:latest) preloaded fails exactly here, and the
                // operator must learn the one reference to preload (docs/deploy-native.md).
                checks.add(Check.of(CONTAINER_KERNEL_CHECK, STATUS_FAIL, true,
                    PreflightFinding.PROBE_IMAGE_UNOBTAINABLE.with("image", PinnedImages.ALPINE,
                        "error", unobtainable.getMessage())));
                return;
            }
            docker.createContainer(name, Map.of(
                "Image", PinnedImages.ALPINE,
                "Cmd", List.of("sleep", "60")), ContainerHardening.STRICT);
            docker.startContainer(name);
            DockerClient.ExecResult result = docker.exec(name, List.of("sh", "-c",
                "cat /sys/fs/cgroup/cgroup.controllers 2>/dev/null; echo '---';"
                    + " cat /sys/fs/cgroup/pids.max 2>/dev/null; echo '---';"
                    + " grep -E '^(Seccomp|NoNewPrivs):' /proc/1/status; echo '---';"
                    + " cat /proc/self/uid_map 2>/dev/null; echo '---';"
                    // Trailing "|| true": a kernel with no LSM answers this read with
                    // EINVAL, and the LAST command decides sh's exit code -- without it
                    // the whole probe reads as "the exec failed" on every LSM-less host.
                    + " cat /proc/1/attr/current 2>/dev/null || true"));
            // AIDEV-NOTE: container_kernel is written on EVERY outcome, the pass included.
            // store() merges, so a check written only when it failed stayed FAILED on the
            // record after the host was fixed, and failedRequirementNow refused every
            // placement on that host forever.
            if (result.exitCode() != 0) {
                checks.add(Check.of(CONTAINER_KERNEL_CHECK, STATUS_FAIL, true,
                    PreflightFinding.KERNEL_PROBE_EXEC_FAILED.with("output", result.output())));
                return;
            }
            checks.add(Check.of(CONTAINER_KERNEL_CHECK, STATUS_PASS, true,
                PreflightFinding.KERNEL_PROBE_ANSWERED.with()));
            String[] sections = result.output().split("---");
            String controllers = sections.length > 0 ? sections[0].trim() : "";
            String pidsMax = sections.length > 1 ? sections[1].trim() : "";
            String status = sections.length > 2 ? sections[2].trim() : "";
            String uidMap = sections.length > 3 ? sections[3].trim() : "";
            String lsmLabel = sections.length > 4 ? sections[4].trim() : "";
            checks.add(usernsCheck(uidMap));
            checks.add(lsmCheck(lsmLabel));

            boolean pidsDelegated = controllers.contains("pids");
            checks.add(Check.of("cgroup_pids_controller", pidsDelegated ? STATUS_PASS : STATUS_FAIL, true,
                (pidsDelegated ? PreflightFinding.PIDS_DELEGATED : PreflightFinding.PIDS_NOT_DELEGATED)
                    .with("controllers", controllers)));

            boolean pidsEnforced = String.valueOf(expectedPids).equals(pidsMax);
            checks.add(Check.of("pids_limit_enforced", pidsEnforced ? STATUS_PASS : STATUS_FAIL, true,
                PreflightFinding.PIDS_LIMIT.with("read", pidsMax, "configured", expectedPids)));

            boolean seccomp = status.lines().anyMatch(l ->
                l.startsWith("Seccomp:") && l.trim().endsWith("2"));
            checks.add(Check.of("seccomp", seccomp ? STATUS_PASS : STATUS_FAIL, true,
                seccomp ? PreflightFinding.SECCOMP_FILTERING.with()
                    : PreflightFinding.SECCOMP_OFF.with("status", status)));

            boolean nnp = status.lines().anyMatch(l ->
                l.startsWith("NoNewPrivs:") && l.trim().endsWith("1"));
            checks.add(Check.of("no_new_privs", nnp ? STATUS_PASS : STATUS_FAIL, true,
                nnp ? PreflightFinding.NO_NEW_PRIVS_SET.with()
                    : PreflightFinding.NO_NEW_PRIVS_UNSET.with("status", status)));
        } catch (Exception error) {
            checks.add(Check.of(CONTAINER_KERNEL_CHECK, STATUS_FAIL, true,
                PreflightFinding.PROBE_CONTAINER_FAILED.with("error", error.getMessage())));
        } finally {
            try {
                docker.removeContainer(name, true);
            } catch (IOException ignored) {
                // never created, or already gone
            }
        }
    }

    /** The uid_map an UNREMAPPED container reads: the whole host uid space, offset zero. */
    public static final String IDENTITY_UID_MAP = "0 0 4294967295";

    /**
     * The user-namespace verdict read off a probe workload's own {@code /proc/self/uid_map}.
     *
     * AIDEV-NOTE: ADVISORY on purpose, and this is an availability decision, not an
     * oversight. Docker's {@code userns-remap} is off by default on every distribution and
     * turning it on changes volume ownership semantics for every existing workload, so a
     * REQUIRED check here would refuse admission to essentially every Docker host in
     * existence, both live twins included -- refusing a host that already carries
     * production workloads over a posture nobody ships is a worse outcome than a warning
     * nobody can miss. The Incus battery reaches the OPPOSITE conclusion for its own tier
     * and says why there: unprivileged is the Incus DEFAULT, so a host without it is
     * misconfigured rather than ordinary.
     *
     * @param uidMap the probe container's first uid_map line, or empty when unreadable
     */
    static @NonNull Check usernsCheck(@NonNull String uidMap) {
        String first = uidMap.isEmpty() ? "" : uidMap.lines().findFirst().orElse("").trim()
            .replaceAll("\\s+", " ");
        if (first.isEmpty()) {
            return Check.of("userns_remap", STATUS_WARN, false, PreflightFinding.USERNS_UNREADABLE.with());
        }
        boolean remapped = !IDENTITY_UID_MAP.equals(first);
        return Check.of("userns_remap", remapped ? STATUS_PASS : STATUS_WARN, false,
            (remapped ? PreflightFinding.USERNS_REMAPPED : PreflightFinding.USERNS_IDENTITY).with("uid_map", first));
    }

    /**
     * The LSM verdict read off a probe workload's own {@code /proc/1/attr/current}.
     *
     * AIDEV-NOTE: ADVISORY, and daystrom is exactly why -- it runs Arch, whose kernel
     * carries {@code capability,landlock,lockdown,yama,bpf} and NO AppArmor or SELinux at
     * all (measured: {@code /sys/module/apparmor/parameters/enabled} reads 'N'). Absence of
     * an LSM is a distribution fact, not a misconfiguration an operator can fix at
     * admission time, and refusing on it would make the reference host inadmissible. The
     * label is still worth reading, because "AppArmor is loaded" and "AppArmor confines
     * THIS container" are different facts and only the second one is evidence: an
     * {@code unconfined} label on a host whose daemon advertises apparmor is precisely the
     * silent gap the Info-based check could never see.
     *
     * @param label the probe container's pid-1 LSM label; empty when no LSM confines it
     */
    static @NonNull Check lsmCheck(@NonNull String label) {
        String confinement = label.trim();
        boolean confined = !confinement.isEmpty() && !confinement.startsWith("unconfined");
        return Check.of("lsm", confined ? STATUS_PASS : STATUS_WARN, false,
            confined ? PreflightFinding.LSM_CONFINED.with("label", confinement)
                : confinement.isEmpty() ? PreflightFinding.LSM_NONE.with()
                : PreflightFinding.LSM_UNCONFINED.with("label", confinement));
    }

    /**
     * Network headroom, proven by DOING it: count the free blocks of the declared range, then create one probe network
     * through the same home a deploy creates its networks through ({@link NetworkSubnets}) and remove it.
     */
    private static void checkNetworkHeadroom(DockerClient docker, HostShell host, List<Check> checks,
                                             Map<String, Object> facts) {
        String name = "hohenheim-preflight-net-" + System.nanoTime();
        int networks = 0;
        try {
            networks = docker.listNetworks().size();
            facts.put(HostFact.NETWORKS.token(), networks);
            NetworkSubnets.Room room = NetworkSubnets.roomOn(docker, host);
            facts.put(HostFact.NETWORKS_FREE.token(), room.free());
            NetworkSubnets.create(docker, host, name, Map.of(), false);
            docker.removeNetwork(name);
            boolean low = NetworkSubnets.runningOut(room.free());
            checks.add(Check.of("network_headroom", low ? STATUS_WARN : STATUS_PASS, true,
                (low ? PreflightFinding.NETWORK_ROOM_LOW : PreflightFinding.NETWORK_ROOM)
                    .with("count", networks, "free", room.free(), "range", room.rangeText())));
        } catch (Exception error) {
            checks.add(Check.of("network_headroom", STATUS_FAIL, true,
                PreflightFinding.NETWORK_EXHAUSTED.with("count", networks, "error", error.getMessage())));
            try {
                docker.removeNetwork(name);
            } catch (IOException ignored) {
                // never created
            }
        }
    }

    /**
     * Real nftables on the host's OWN netns: add a probe table, read it back, delete
     * it. The networking work proved its rule strings in a private namespace but could
     * NOT prove the host accepts them; this check is that missing proof.
     */
    private static void checkNftables(NftRunner nft, List<Check> checks) {
        checks.add(nftablesProbe(nft, "nftables", true));
    }

    /**
     * ONE nft transaction against whatever kernel the runner reaches, named by the caller.
     *
     * AIDEV-NOTE: shared with the Incus battery's {@code kernel_isolation_lane} check
     * deliberately -- that check has to be EVIDENCE that the daemon host's ruleset is
     * readable and writable, and "we could have built a runner" is a claim, not evidence.
     * A probe table is used rather than reading {@code table bridge incus} because that
     * table does not exist on a daemon that has never run a workload, so its absence would
     * fail a perfectly healthy new host.
     *
     * @param required whether a failure of this probe sinks the whole preflight verdict
     */
    static @NonNull Check nftablesProbe(@NonNull NftRunner nft, @NonNull String name,
                                        boolean required) {
        String table = "hohenheim_preflight_" + Long.toHexString(System.nanoTime());
        try {
            NftRunner.Result added = nft.run(List.of("-f", "-"),
                "add table inet " + table + "\n");
            if (!added.ok()) {
                return Check.of(name, STATUS_FAIL, required,
                    PreflightFinding.NFT_REFUSED.with("error", added.failureText()));
            }
            NftRunner.Result listed = nft.run(List.of("list", "table", "inet", table), null);
            boolean visible = listed.ok() && listed.stdout().contains(table);
            nft.run(List.of("delete", "table", "inet", table), null);
            return Check.of(name, visible ? STATUS_PASS : STATUS_FAIL, required,
                visible ? PreflightFinding.NFT_APPLIED.with()
                    : PreflightFinding.NFT_NOT_READ_BACK.with("error", listed.failureText()));
        } catch (Exception error) {
            return Check.of(name, STATUS_FAIL, required,
                PreflightFinding.NFT_PROBE_FAILED.with("error", error.getMessage()));
        }
    }

    /** The stored key holding the per-check map; every entry carries its own {@code at}. */
    public static final String CHECKS_KEY = "checks";

    /** The stored key holding per-FACT provenance: fact name to ISO instant. */
    public static final String FACTS_AT_KEY = "facts_at";

    /**
     * The status one named check carried in the host's LAST STORED report, or null when
     * the host has never been probed or that check never ran.
     *
     * AIDEV-NOTE: gates read this instead of re-probing. A gate that ran a live ssh nft
     * transaction on every instance create would make a momentary network blip refuse
     * tenant work, and would put a remote command on the hot path of every placement. The
     * stored status is evidence that the kernel WAS reachable through this exact lane; the
     * gate pairs it with a LIVE read of whether the record still declares that lane, so a
     * removed target or a quarantine closes the gate instantly rather than at next probe.
     */
    public static @Nullable String storedCheckStatus(@NonNull Row server,
                                                     @NonNull String checkName) {
        Object status = storedCheckField(server, checkName, "status");
        return status != null ? String.valueOf(status) : null;
    }

    /**
     * What one stored check found, in words ({@link PreflightFinding#wordsOf}).
     *
     * @return the finding, its stored text for an entry without a declared finding, null when the check never ran
     */
    public static @Nullable Microcopy storedFinding(@NonNull Row server, @NonNull String checkName) {
        if (storedCheckField(server, checkName, "status") == null) {
            return null;
        }
        Object detail = storedCheckField(server, checkName, "detail");
        return PreflightFinding.wordsOf(storedCheckField(server, checkName, PreflightFinding.TOKEN_KEY),
            storedCheckField(server, checkName, PreflightFinding.ARGS_KEY), detail != null
            ? String.valueOf(detail) : "");
    }

    /** @return the finding one stored check carries, null when it never ran or carries none this build declares */
    public static @Nullable PreflightFinding storedFindingOf(@NonNull Row server, @NonNull String checkName) {
        return PreflightFinding.ofToken(storedCheckField(server, checkName, PreflightFinding.TOKEN_KEY));
    }

    /** @return one stored check's finding argument as stored (text, or a whole number), null when it carries none */
    public static @Nullable Object storedFindingArg(@NonNull Row server, @NonNull String checkName,
                                                    @NonNull String arg) {
        return storedCheckField(server, checkName, PreflightFinding.ARGS_KEY) instanceof Map<?, ?> args
            ? args.get(arg) : null;
    }

    /** @return whether a stored check name is one the batteries declare, which is what gives it words and a fix */
    public static boolean declaredCheck(@NonNull String checkName) {
        return DOCKER_BATTERY.contains(checkName) || IncusPreflight.BATTERY.contains(checkName);
    }

    /**
     * A check's name in words, wherever a check is named: the host page, the host list, the attention item, the
     * placement gate's refusal and the refusal of Check and admit.
     *
     * @return the declared check's label; a name no battery declares (an older stored report) keeps its spelling
     */
    public static @NonNull Microcopy checkLabel(@NonNull String checkName) {
        return declaredCheck(checkName)
            ? HohenheimMicrocopy.HOST_CHECK.of("check_" + checkName)
            : Microcopy.literal(checkName);
    }

    /**
     * Re-derive the stored report's verdict against the host's CURRENT posture: the name
     * of the first stored check that FAILED and is required NOW, or null when none is.
     *
     * AIDEV-NOTE: THE posture-escalation fix, and the reason it reads rather than re-probes.
     * {@link #store} writes {@code preflight_ok = report.passed()}, and {@code passed}
     * counts only the checks that were REQUIRED when the probe ran -- a flag frozen from the
     * posture then in force. Nothing re-runs on a posture change (the only caller of
     * {@code runAndStore} is a manual row action), so a host preflighted as
     * {@code trusted_only} carries advisory {@code container_userns}/{@code container_seccomp}
     * FAILs and a true {@code preflight_ok} straight through a flip to
     * {@code shared_container}. Every stored entry already records its own {@code required}
     * flag AND its status, so the honest verdict is a re-read: a check is required now when
     * it was required then OR {@link IncusPreflight#postureRequires} says the current posture
     * demands it. No ssh, no daemon call, nothing on the hot path but a map walk.
     *
     * AIDEV-NOTE: deliberately NOT a second {@code HostModel} before-validate hook beside
     * M092's {@code clearAcknowledgementOnPostureChange}. Two hooks writing the same record
     * on one save is worse than the bug, and clearing {@code preflight_ok} on a posture edit
     * would SILENTLY CORDON a running production host -- the availability decision
     * {@link HostAdmission#requireKernelTruth} already refused to take on an operator's
     * behalf, for the same reason, one gate over. A LIVE re-read refuses NEW tenant
     * placement by name, leaves running workloads and every cleanup path untouched, and
     * needs no eraser to stay correct. The acknowledgement hook stays the only writer.
     *
     * @return null when the host carries no stored checks at all -- "never probed" is
     *         {@code preflight_ok}'s own question, answered by the admit gate
     */
    public static @Nullable String failedRequirementNow(@NonNull Row server) {
        if (!(server.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities)
                || !(capabilities.get(CHECKS_KEY) instanceof Map<?, ?> checks)) {
            return null;
        }
        for (Map.Entry<?, ?> entry : checks.entrySet()) {
            if (!(entry.getValue() instanceof Map<?, ?> check)) {
                continue;
            }
            if (!STATUS_FAIL.equals(String.valueOf(check.get("status")))) {
                continue;
            }
            String name = String.valueOf(entry.getKey());
            // Posture-driven checks are re-derived (the stored flag is exactly the stale
            // thing); every other check keeps the flag its own probe decided.
            boolean requiredNow = IncusPreflight.isPostureDriven(server, name)
                ? IncusPreflight.postureRequires(server, name)
                : Boolean.TRUE.equals(check.get("required"));
            if (requiredNow) {
                return name;
            }
        }
        return null;
    }

    /**
     * When the stored verdict of one named check was actually PRODUCED.
     *
     * Since {@link #store} merges rather than replaces, a stored verdict can be older
     * than {@code probed_at}: the last run may never have asked that question. The stamp is
     * what makes that difference visible instead of silently reading as current.
     *
     * @return null for a record written before per-check stamps existed
     */
    public static @Nullable Instant storedCheckAt(@NonNull Row server,
                                                  @NonNull String checkName) {
        return parseInstant(storedCheckField(server, checkName, "at"));
    }

    /** @return whether a server's stored check of this name passed; false for one never stored */
    public static boolean storedPassed(@NonNull Row server, @NonNull String checkName) {
        return STATUS_PASS.equals(storedCheckField(server, checkName, "status"));
    }

    private static @Nullable Object storedCheckField(@NonNull Row server,
                                                     @NonNull String checkName,
                                                     @NonNull String field) {
        if (!(server.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities)
                || !(capabilities.get(CHECKS_KEY) instanceof Map<?, ?> checks)
                || !(checks.get(checkName) instanceof Map<?, ?> check)) {
            return null;
        }
        return check.get(field);
    }

    /** @return the stored figures of the facts, in their order; null when the host stores no number for one of them */
    public static long @Nullable [] storedFigures(@NonNull Row server, @NonNull HostFact... facts) {
        if (!(server.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities)) {
            return null;
        }
        long[] figures = new long[facts.length];
        for (int index = 0; index < facts.length; index++) {
            if (!(capabilities.get(facts[index].token()) instanceof Number figure)) {
                return null;
            }
            figures[index] = figure.longValue();
        }
        return figures;
    }

    /**
     * When one named stored FACT was last measured.
     *
     * @return null for a record written before per-fact stamps existed, or a fact no
     *         stored report ever produced
     */
    public static @Nullable Instant factMeasuredAt(@NonNull Row server,
                                                   @NonNull String factName) {
        if (!(server.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities)
                || !(capabilities.get(FACTS_AT_KEY) instanceof Map<?, ?> stamps)) {
            return null;
        }
        return parseInstant(stamps.get(factName));
    }

    /**
     * Whether a fact measured at {@code measuredAt} is inside the host facts' freshness bound
     * ({@code capacity.facts_max_age_hours}); no bound keeps every reading fresh, no moment none.
     */
    public static boolean measuredRecently(@Nullable Instant measuredAt) {
        Integer hours = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Capacity.FACTS_MAX_AGE_HOURS);
        if (hours == null || hours <= 0) {
            return true;
        }
        return measuredAt != null && measuredAt.isAfter(Now.instant().minus(Duration.ofHours(hours)));
    }

    private static @Nullable Instant parseInstant(@Nullable Object raw) {
        if (raw instanceof Instant instant) {
            return instant;
        }
        if (raw == null) {
            return null;
        }
        try {
            return Instant.parse(String.valueOf(raw));
        } catch (DateTimeParseException unreadable) {
            return null;
        }
    }

    // -- persistence ----------------------------------------------------------

    /**
     * Store one report on the host record; also refreshes the typed health columns.
     *
     * AIDEV-NOTE: public because it is THE funnel -- both batteries persist through it,
     * and a fixture that needs a host to carry a realistic stored verdict must go through
     * it too rather than hand-writing the capabilities shape somewhere else.
     *
     * AIDEV-NOTE: it MERGES, and that is the fix for a diagnostic action that cordoned a
     * healthy host. It used to replace {@code capabilities} wholesale, so a preflight that
     * could not reach the daemon -- a network blip, a paused daemon, a bad ssh moment --
     * erased every fact the previous run had measured, {@code mem_total} included. The host
     * stayed admitted while {@link be.elevenways.hohenheim.server.instance.InstancePlacement}
     * skipped it as UNMEASURED, so running preflight to diagnose a host removed it from the
     * pool. A check that could not run is not a check that failed, and a fact nobody
     * re-measured is not a fact that changed.
     *
     * The fail-closed direction is untouched: {@code preflight_ok} still follows THIS run's
     * required checks, and a check this run DID produce -- including the deliberate
     * {@code unanswered} FAILs the Incus battery writes when its probe instance never
     * answered -- overwrites whatever was stored. Only questions this run never asked keep
     * their previous answer, and every retained answer carries the stamp of when it was
     * produced ({@link #storedCheckAt}, {@link #factMeasuredAt}) so its age is readable
     * rather than inherited from {@code probed_at}.
     */
    public static void store(@NonNull String serverName, @NonNull Report report) {
        store(serverName, report, null);
    }

    /**
     * {@link #store(String, Report)} for a report a real battery produced, which also
     * drops every stored check that battery can never produce.
     *
     * AIDEV-NOTE: the merge keeps a check this run did not ask, which is right for a check
     * the battery skipped this time and WRONG for one it will never ask again: a Docker
     * check left on a host whose runtime flipped to Incus, or a retired check name, kept
     * its last FAIL forever and {@link #failedRequirementNow} refused every placement on
     * that host with no run able to clear it. The drop happens on every battery run,
     * reachable daemon or not, because an out-of-battery entry is stale either way.
     *
     * @param battery every check name the producing battery can store; null keeps the plain
     *                merge (fixtures storing a partial hand-made report)
     */
    public static void store(@NonNull String serverName, @NonNull Report report,
                             @Nullable Set<String> battery) {
        Row server = Models.get(HostModel.class).findByName(serverName);
        if (server == null) {
            return;
        }
        Map<String, Object> checkMap = new LinkedHashMap<>();
        ServerRecords.change(server.get(HostModel.ID), stored -> {
            Map<String, Object> capabilities = new LinkedHashMap<>(storedMap(stored, null));
            checkMap.putAll(storedMap(stored, CHECKS_KEY));
            if (battery != null) {
                checkMap.keySet().retainAll(battery);
            }
            Map<String, Object> factsAt = new LinkedHashMap<>(storedMap(stored, FACTS_AT_KEY));
            String at = report.at().toString();
            for (Map.Entry<String, Object> fact : report.facts().entrySet()) {
                capabilities.put(fact.getKey(), fact.getValue());
                factsAt.put(fact.getKey(), at);
            }
            for (Check check : report.checks()) {
                checkMap.put(check.name(), entryOf(check, at));
            }
            capabilities.put(CHECKS_KEY, checkMap);
            capabilities.put(FACTS_AT_KEY, factsAt);
            stored.set(HostModel.CAPABILITIES, capabilities);
            stored.set(HostModel.PROBED_AT, report.at());
            stored.set(HostModel.PREFLIGHT_OK, report.passed());
            stored.set(HostModel.CONTROLLER_VERSION, controllerVersion());
        });
        // Health goes through THE typed funnel, which also quarantines a host whose key
        // changed. Re-parsing the kind back out of the detail string was a second,
        // divergent classifier over text this class had just composed.
        if (report.daemonFailure() != null) {
            HostProbe.recordFailure(serverName, report.daemonFailure());
        } else if (report.check("daemon") != null) {
            HostProbe.recordSuccess(serverName);
        }
        Blast.slog("hohenheim.host.preflight", Map.of(
            "server", serverName,
            "passed", report.passed(),
            "checks", checkMap.size()));
    }

    /**
     * Store one check's answer on the host record beside the others, the verdict and the probe stamp left as the last
     * battery stored them: a check that is asked on its own ({@link PrivilegedHelperCheck}).
     *
     * @param check the answer, null to take the check's stored entry away (it was not asked of this host)
     */
    public static void storeCheck(@NonNull Row server, @NonNull String name, @Nullable Check check) {
        Row saved = ServerRecords.change(server.get(HostModel.ID), stored -> {
            Map<String, Object> capabilities = new LinkedHashMap<>(storedMap(stored, null));
            Map<String, Object> checkMap = new LinkedHashMap<>(storedMap(stored, CHECKS_KEY));
            if (check == null) {
                checkMap.remove(name);
            } else {
                checkMap.put(name, entryOf(check, Now.instant().toString()));
            }
            capabilities.put(CHECKS_KEY, checkMap);
            stored.set(HostModel.CAPABILITIES, capabilities);
        });
        if (saved != null) {
            server.set(HostModel.CAPABILITIES, saved.get(HostModel.CAPABILITIES));
        }
    }

    /** @return one check as the host record stores it */
    private static @NonNull Map<String, Object> entryOf(@NonNull Check check, @NonNull String at) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("status", check.status());
        entry.put("required", check.required());
        entry.put("detail", check.detail());
        if (check.found() != null) {
            entry.put(PreflightFinding.TOKEN_KEY, check.found().finding().token());
            entry.put(PreflightFinding.ARGS_KEY, new LinkedHashMap<>(check.found().args()));
        }
        entry.put("at", at);
        return entry;
    }

    /**
     * Records the host's memory reading from a daemon's {@code /info} answer on the row, stamped {@code at}, without
     * saving it: the heartbeat's half of {@link #store}, which leaves every check, {@code probed_at} and the preflight
     * verdict as the last preflight stored them.
     *
     * @param info a Docker {@code /info} answer, or the Incus probe's answer bridged onto its shape
     */
    public static void recordMemoryReading(@NonNull Row server, @NonNull Map<String, Object> info,
                                           @NonNull Instant at) {
        if (!(memTotalOf(info) instanceof Number bytes) || bytes.longValue() <= 0) {
            return;
        }
        recordReadings(server, Map.of(HostFact.MEM_TOTAL, bytes), at);
    }

    /**
     * Records measured facts on the row, each stamped {@code at}, without saving it: what a heartbeat measures beside
     * the last preflight's checks, {@code probed_at} and verdict, which it leaves as they were.
     */
    public static void recordReadings(@NonNull Row server, @NonNull Map<HostFact, Object> readings,
                                      @NonNull Instant at) {
        Map<String, Object> keyed = new LinkedHashMap<>();
        readings.forEach((fact, value) -> keyed.put(fact.token(), value));
        recordKeyed(server, keyed, at);
    }

    /**
     * {@link #recordReadings} under stored keys no {@link HostFact} declares: a reading with a reader of its own
     * ({@code HostStorage}), which the host page's fact list leaves out.
     */
    public static void recordKeyed(@NonNull Row server, @NonNull Map<String, Object> readings, @NonNull Instant at) {
        Map<String, Object> capabilities = new LinkedHashMap<>(storedMap(server, null));
        Map<String, Object> factsAt = new LinkedHashMap<>(storedMap(server, FACTS_AT_KEY));
        for (Map.Entry<String, Object> reading : readings.entrySet()) {
            capabilities.put(reading.getKey(), reading.getValue());
            factsAt.put(reading.getKey(), at.toString());
        }
        capabilities.put(FACTS_AT_KEY, factsAt);
        server.set(HostModel.CAPABILITIES, capabilities);
    }

    /** @return the memory total a daemon's {@code /info} answer reports: the reading preflight and heartbeat share */
    private static @NonNull Object memTotalOf(@NonNull Map<String, Object> info) {
        return numberOf(info.get("MemTotal"));
    }

    /**
     * One stored map off the host's capabilities: the whole block when {@code key} is null,
     * else the named sub-map. Always a copyable {@code Map<String, Object>} view, empty
     * when the record carries nothing there.
     */
    public static @NonNull Map<String, Object> storedMap(@NonNull Row server, @Nullable String key) {
        if (!(server.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities)) {
            return Map.of();
        }
        Map<?, ?> source = capabilities;
        if (key != null) {
            if (!(capabilities.get(key) instanceof Map<?, ?> nested)) {
                return Map.of();
            }
            source = nested;
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            copy.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return copy;
    }

    /** The repo name the protoblast build stamp carries for this controller's own modules. */
    static final String BUILD_REPO = "hohenheim";

    /** Computed once: the classpath does not change under a running controller. */
    private static volatile @Nullable String controllerVersion;

    /**
     * This controller build's version string: the manifest version plus the git commit the
     * build stamp names ({@code 0.1.0-SNAPSHOT+c134b22f}, {@code +c134b22f.dirty} for an
     * undiffable tree, {@code +mixed} for a classpath mixing builds), or the bare manifest
     * version ("dev" when running from classes) when no stamp is on the classpath.
     */
    public static @NonNull String controllerVersion() {
        String cached = controllerVersion;
        if (cached == null) {
            cached = composeControllerVersion(manifestVersion(), buildStamps());
            controllerVersion = cached;
        }
        return cached;
    }

    /**
     * Fold the manifest version and the classpath's build stamps into one version string.
     *
     * AIDEV-NOTE: the manifest version alone read 0.1.0-SNAPSHOT on every build ever
     * deployed, so the host records and backup manifests it was stored on could not tell
     * two controllers apart. A dirty stamp is marked, never shown as a plain sha: the sha
     * does not identify that tree (capability map, "Build provenance").
     */
    static @NonNull String composeControllerVersion(@NonNull String manifest,
                                                    @Nullable BuildStamps stamps) {
        if (stamps == null) {
            return manifest;
        }
        List<BuildStamp> own = stamps.byRepo().get(BUILD_REPO);
        if (own == null || own.isEmpty()) {
            return manifest;
        }
        if (stamps.inconsistentRepos().contains(BUILD_REPO)) {
            return manifest + "+mixed";
        }
        BuildStamp stamp = own.get(0);
        return manifest + "+" + stamp.shortSha() + (stamp.dirty() ? ".dirty" : "");
    }

    private static @NonNull String manifestVersion() {
        String version = HostPreflight.class.getPackage() != null
            ? HostPreflight.class.getPackage().getImplementationVersion() : null;
        return version != null ? version : "dev";
    }

    /** The classpath's stamps, or null when they cannot be read: a version never fails a preflight. */
    private static @Nullable BuildStamps buildStamps() {
        try {
            return BuildStamps.onClasspath();
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    private static Object numberOf(@Nullable Object value) {
        return value instanceof Number number ? number : 0;
    }
}
