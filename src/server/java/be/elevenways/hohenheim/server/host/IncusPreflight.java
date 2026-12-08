package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusKernelIsolation;
import be.elevenways.hohenheim.server.incus.IncusNetworkPolicy;
import be.elevenways.hohenheim.server.incus.IncusClients;
import be.elevenways.hohenheim.server.incus.IncusLanParent;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusRootDiskCount;
import be.elevenways.hohenheim.server.security.NftRunner;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import java.time.Duration;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The Incus half of host preflight, stored through the SAME funnel as the Docker
 * battery ({@link HostPreflight#store}). Every check reads the daemon's own answers
 * over the pinned+identified lane; the trust check in particular is proven by an
 * AUTHENTICATED call, because {@code GET /1.0} answers untrusted clients too and an
 * "api reachable" pass would otherwise say nothing about the enrolled identity.
 *
 * AIDEV-NOTE: the observed Incus version lands in the stored facts
 * ({@code incus_version}) exactly like {@code docker_version} does -- daystrom is a
 * rolling-release host, and a behaviour change must show up as a recorded difference,
 * not a mystery flake.
 */
public final class IncusPreflight {

    /** The stored check name every kernel-truth gate reads its evidence from. */
    public static final String KERNEL_LANE_CHECK = "kernel_isolation_lane";

    private IncusPreflight() {
    }

    /** The stored check name carrying the user-namespace verdict of a real instance. */
    public static final String USERNS_CHECK = "container_userns";

    /** The stored check name carrying the seccomp verdict of a real instance. */
    public static final String SECCOMP_CHECK = "container_seccomp";

    /**
     * The checks whose REQUIRED-ness is a function of the host's posture rather than a
     * property of the check, listed once so a gate can re-derive it.
     *
     * AIDEV-NOTE: this list is the answer to a real hole, not bookkeeping. Every entry's
     * required flag is frozen at PROBE time from the posture then in force, and the only
     * caller of {@code runAndStore} is a manual row action -- so a host preflighted while
     * {@code trusted_only} stores these as non-required, keeps {@code preflight_ok = true},
     * and a later flip to {@code shared_container} silently turns three advisory FAILs into
     * three requirements nothing re-evaluates. {@code kernel_isolation_lane} was already
     * re-gated live by {@link HostAdmission#requireKernelTruth}; the userns/seccomp pair is
     * what {@link HostPreflight#failedRequirementNow} closes, WITHOUT re-probing.
     *
     * AIDEV-NOTE: {@code lsm} is NOT here and must not be added. It is advisory on BOTH
     * tiers by decision -- the Incus battery calls the shared {@link HostPreflight#lsmCheck}
     * unchanged, which never takes a required flag at all (daystrom's kernel carries no LSM
     * and answers the read with EINVAL). Only the userns twin diverges between the tiers.
     */
    public static final List<String> POSTURE_SENSITIVE_CHECKS =
        List.of(KERNEL_LANE_CHECK, USERNS_CHECK, SECCOMP_CHECK);

    /** The advisory check that admits the host's declared {@code lan_parent}; stored only when one is declared. */
    public static final String LAN_PARENT_CHECK = "lan_parent";

    /**
     * Every check name the Incus battery can ever store; the Incus twin of
     * {@link HostPreflight#DOCKER_BATTERY}, and a full run drops any stored entry outside it.
     */
    public static final Set<String> BATTERY = Set.of("daemon", "resources", "trusted",
        "driver_lxc", "storage_pool", "managed_network", "network_acl",
        KERNEL_LANE_CHECK, USERNS_CHECK, SECCOMP_CHECK, "lsm", LAN_PARENT_CHECK, PrivilegedHelperCheck.NAME,
        VolumeBackends.ACCOUNTING_CHECK, IncusRootDiskCount.POOL_ACCOUNTING_CHECK);

    /**
     * Whether {@code checkName}'s required-ness on this host is decided by the posture
     * rather than by the flag frozen into the stored report.
     *
     * @return false on a non-Incus host: the Docker battery's {@code userns_remap} and
     *         {@code lsm} checks are advisory by construction (they never take a required
     *         flag) and its {@code nftables} check is unconditionally required, so nothing
     *         there is posture-driven and the stored flag is already the honest answer
     */
    public static boolean isPostureDriven(@NonNull Row server, @NonNull String checkName) {
        return POSTURE_SENSITIVE_CHECKS.contains(checkName) && HostModel.isIncus(server);
    }

    /**
     * Whether {@code checkName} is REQUIRED for the host's CURRENT posture, whatever the
     * posture was when the stored report was produced.
     *
     * AIDEV-NOTE: this answers in BOTH directions, and the narrowing one is not an
     * oversight. Re-deriving means the current posture is authoritative: widening turns a
     * banked advisory FAIL into a refusal, and narrowing back to {@code trusted_only} lifts
     * it again -- which is the same operator escape {@link HostAdmission#requireKernelTruth}
     * already offers by returning early for a host that accepts no tenant workloads. A
     * one-way ratchet would leave "run preflight again" as the only exit from an edit the
     * operator can simply undo.
     */
    public static boolean postureRequires(@NonNull Row server, @NonNull String checkName) {
        return isPostureDriven(server, checkName)
            && HostModel.acceptsTenantWorkloads(server);
    }

    /** Run the battery against one host record and STORE the outcome. */
    public static HostPreflight.@NonNull Report runAndStore(@NonNull Row server) {
        HostPreflight.Report report;
        try {
            IncusClient client = IncusClients.forHost(server);
            report = withPoolAccountingCheck(server, withLanParentCheck(server.get(HostModel.LAN_PARENT),
                withContainerKernelChecks(server, run(client), client), client), client);
        } catch (HostKeys.HostTrustException refusal) {
            // Same stance as the ssh lane: an unpinned host cannot be probed at all,
            // and that refusal IS the stored verdict.
            HostProbe.Outcome outcome = HostProbe.classify(refusal);
            report = new HostPreflight.Report(List.of(HostPreflight.Check.of("daemon",
                HostPreflight.STATUS_FAIL, true, HostPreflight.unreachable(outcome))),
                Map.of(), false, Now.instant(), outcome);
        }
        report = withKernelLaneCheck(server, report);
        HostPreflight.store(String.valueOf((Object) server.get(HostModel.NAME)), report, BATTERY);
        return report;
    }

    /**
     * The battery against {@code client} with {@code lanParent} admitted as a server row declaring it would have it
     * admitted: the installer's check of a bridge it made, before any row names it.
     */
    public static HostPreflight.@NonNull Report run(@NonNull IncusClient client, @Nullable String lanParent) {
        return withLanParentCheck(lanParent, run(client), client);
    }

    /**
     * Admit a declared {@code lan_parent} ({@link IncusLanParent#admit}, the rule placement and the driver ask), as an
     * ADVISORY check: a host whose parent cannot be joined still runs every hidden workload, it only offers no machine
     * on the local network.
     */
    private static HostPreflight.@NonNull Report withLanParentCheck(
            @Nullable String parent, HostPreflight.@NonNull Report report, @NonNull IncusClient client) {
        if (parent == null || parent.isBlank()) {
            return report;
        }
        HostPreflight.Check check;
        try {
            IncusLanParent.Lan lan = IncusLanParent.admit(client, parent);
            check = HostPreflight.Check.of(LAN_PARENT_CHECK, HostPreflight.STATUS_PASS, false,
                PreflightFinding.LAN_PARENT_ADMITTED.with("parent", parent, "nictype", lan.nicType().token()));
        } catch (IncusLanParent.Unusable unusable) {
            check = HostPreflight.Check.of(LAN_PARENT_CHECK, HostPreflight.STATUS_FAIL, false, unusable.found());
        } catch (IOException unreadable) {
            check = HostPreflight.Check.of(LAN_PARENT_CHECK, HostPreflight.STATUS_FAIL, false,
                PreflightFinding.LAN_PARENT_UNREADABLE.with("parent", parent, "error", unreadable.getMessage()));
        }
        List<HostPreflight.Check> checks = new ArrayList<>(report.checks());
        checks.add(check);
        return new HostPreflight.Report(List.copyOf(checks), report.facts(), report.passed(), report.at(),
            report.daemonFailure());
    }

    /** Adds whether the server's btrfs pools keep their roots' size limits, where it has one (IncusRootDiskCount). */
    private static HostPreflight.@NonNull Report withPoolAccountingCheck(@NonNull Row server,
            HostPreflight.@NonNull Report report, @NonNull IncusClient client) {
        HostPreflight.Check check = IncusRootDiskCount.poolAccountingCheck(client, server);
        if (check == null) {
            return report;
        }
        List<HostPreflight.Check> checks = new ArrayList<>(report.checks());
        checks.add(check);
        return new HostPreflight.Report(List.copyOf(checks), report.facts(), report.passed(), report.at(),
            report.daemonFailure());
    }

    /**
     * PROVE, by transacting on it, that kernel-truth isolation verification can read this
     * host's own kernel -- and make that proof REQUIRED for a host whose posture accepts
     * tenant workloads.
     *
     * AIDEV-NOTE: this used to report {@code IncusKernelIsolation.available()} as a
     * non-required WARN, which was two defects in one line. It reported a CLAIM (a runner
     * could be constructed) as if it were evidence, and it let a host accept hostile
     * tenants with no isolation verification at all -- the exact silent-skip that turned a
     * real isolation loss into a 1-in-7 "flake" nobody was watching. It now runs the same
     * nft transaction the Docker battery's required {@code nftables} check runs, through
     * the lane the verifier itself would use, and its REQUIRED-ness follows
     * {@link HostModel#acceptsTenantWorkloads}: a storage-only or operator-only host
     * still enrols, confirms, admits and holds backups with no lane, which is the recorded
     * backup-target decision and must not regress.
     *
     * AIDEV-NOTE: a LOCALLY addressed daemon satisfies this through the plain sudo runner
     * -- hohenheim running natively on the host it manages is the shipping configuration
     * (docs/deploy-native.md), and demanding an ssh lane to reach the machine we are
     * already on would be nonsense. What the probe proves there is the thing that actually
     * varies: that passwordless {@code sudo nft} is really granted.
     */
    private static HostPreflight.@NonNull Report withKernelLaneCheck(
            @NonNull Row server, HostPreflight.@NonNull Report report) {
        boolean required = HostModel.acceptsTenantWorkloads(server);
        HostPreflight.Check check;
        try {
            NftRunner nft = IncusKernelIsolation.kernelRunner(server);
            check = nft == null
                ? HostPreflight.Check.of(KERNEL_LANE_CHECK, HostPreflight.STATUS_FAIL, required,
                    PreflightFinding.KERNEL_LANE_NO_SSH.with())
                : HostPreflight.nftablesProbe(nft, KERNEL_LANE_CHECK, required);
        } catch (RuntimeException unreachable) {
            check = HostPreflight.Check.of(KERNEL_LANE_CHECK, HostPreflight.STATUS_FAIL, required,
                PreflightFinding.KERNEL_LANE_UNBUILDABLE.with("error", unreachable.getMessage()));
        }
        List<HostPreflight.Check> checks = new ArrayList<>(report.checks());
        checks.add(check);
        boolean passed = report.passed() && !(check.required() && check.failed());
        return new HostPreflight.Report(List.copyOf(checks), report.facts(), passed,
            report.at(), report.daemonFailure());
    }

    /**
     * PROVE what the kernel does to a real workload on this host, by running one:
     * user-namespace remapping and seccomp filtering, read out of a probe instance's own
     * {@code /proc}, plus the LSM label the kernel attached to it.
     *
     * AIDEV-NOTE: this is the Incus half of the check the Docker battery has always run
     * inside its probe container, and it is a probe INSTANCE for the same reason it is a
     * probe container there -- the daemon's own {@code /1.0} answer is a claim, and in
     * Incus 7.3 it is not even that: {@code environment.kernel_features} and
     * {@code lxc_features} come back as EMPTY maps (measured on daystrom), so there is no
     * daemon-side evidence to relay even if relaying were acceptable. The probe rides the
     * SAME simplestreams lane real instances use, so a host that cannot answer this also
     * could not have run a tenant workload.
     *
     * AIDEV-NOTE: REQUIRED-ness follows {@link HostModel#acceptsTenantWorkloads}, the
     * {@code kernel_isolation_lane} rule, and for the Incus tier the verdict is the
     * OPPOSITE of the Docker battery's advisory stance on the same question: an
     * unprivileged (userns-remapped) container is the Incus DEFAULT, so a tenant-accepting
     * host that hands a workload the host's own uid range is misconfigured, not merely
     * old-fashioned. A storage-only or operator-only host keeps enrolling, and its probe
     * still runs and still records what it found -- absence of a verdict is what this
     * whole battery exists to stop.
     */
    private static HostPreflight.@NonNull Report withContainerKernelChecks(
            @NonNull Row server, HostPreflight.@NonNull Report report,
            @NonNull IncusClient client) {
        boolean required = HostModel.acceptsTenantWorkloads(server);
        KernelProbe probe = probeInstanceKernel(client, required);
        List<HostPreflight.Check> checks = new ArrayList<>(report.checks());
        checks.addAll(probe.checks());
        boolean passed = report.passed();
        for (HostPreflight.Check check : checks) {
            if (check.required() && check.failed()) {
                passed = false;
            }
        }
        Map<String, Object> facts = new LinkedHashMap<>(report.facts());
        if (probe.imageFingerprint() != null) {
            facts.put(HostFact.PROBE_IMAGE_FINGERPRINT.token(), probe.imageFingerprint());
        }
        return new HostPreflight.Report(List.copyOf(checks), facts, passed,
            report.at(), report.daemonFailure());
    }

    /**
     * The image the kernel probe runs: a system container of the ordinary tenant shape, named by
     * its most exact published alias (release AND variant) on {@link IncusInstanceRuntime#IMAGE_SERVER}.
     *
     * AIDEV-NOTE: the Incus twin of {@code docker.PinnedImages}, which CANNOT be pinned the same
     * way. A fingerprint is a valid instance source, but images.linuxcontainers.org rebuilds every
     * image and serves only its newest three builds (streams/v1/images.json read 2026-09-24:
     * alpine:3.22:amd64:default offered 20260913_13:00, 20260916_14:09 and 20260917_13:00 only),
     * so a pinned fingerprint stops resolving within days and every Incus preflight would then
     * fail on "image not found" -- an admission outage, not a pin. The fingerprint is also per
     * architecture. No patch-level alias exists either: this release's default variant publishes
     * exactly {@code alpine/3.22} and {@code alpine/3.22/default}, and the variant-explicit one is
     * used so a server-side change of what the bare release alias means cannot move the probe.
     * What a pin buys on Docker -- a verdict that cannot rest on a different image with no
     * record of it -- is kept by RECORDING the resolved build instead: the stored report carries
     * the fingerprint the probe ran ({@link #PROBE_IMAGE_FACT}), so two runs on different builds
     * show up as a recorded difference. Bump the release here together with PinnedImages.
     */
    public static final String PROBE_IMAGE = "alpine/3.22/default";

    /** The stored fact naming the image fingerprint the kernel probe actually ran. */
    public static final String PROBE_IMAGE_FACT = HostFact.PROBE_IMAGE_FINGERPRINT.token();

    /**
     * What the kernel probe found.
     *
     * @param imageFingerprint the build the daemon created the probe from, or null when it
     *                         never got that far or named none
     */
    public record KernelProbe(@NonNull List<HostPreflight.Check> checks,
                              @Nullable String imageFingerprint) {
    }

    /** How long the probe instance may take to accept its one exec. */
    private static final long PROBE_EXEC_TIMEOUT_MS = 30_000;

    /**
     * Run one throwaway probe instance from {@link #PROBE_IMAGE} and read its kernel posture.
     *
     * @param required whether the userns and seccomp verdicts are REQUIRED on this host
     */
    public static @NonNull KernelProbe probeInstanceKernel(@NonNull IncusClient client,
                                                           boolean required) {
        String name = "hohenheim-preflight-" + Long.toHexString(System.nanoTime());
        String fingerprint = null;
        try {
            Map<String, Object> source = new LinkedHashMap<>();
            source.put("type", "image");
            source.put("protocol", "simplestreams");
            source.put("server", IncusInstanceRuntime.IMAGE_SERVER);
            source.put("alias", PROBE_IMAGE);
            client.createInstance(Map.of(
                "name", name,
                "type", "container",
                "source", source,
                "config", Map.of("user.hohenheim.probe", "preflight")));
            fingerprint = probeFingerprint(client, name);
            client.changeState(name, "start", 30, false);
            IncusClient.ExecResult result = awaitProbeExec(client, name);
            if (result == null) {
                PreflightFinding.Found never = PreflightFinding.PROBE_UNANSWERED.with();
                return new KernelProbe(List.of(unanswered(USERNS_CHECK, required, never),
                    unanswered(SECCOMP_CHECK, required, never), unanswered("lsm", false, never)),
                    fingerprint);
            }
            String[] sections = result.output().split("---");
            String uidMap = sections.length > 0 ? sections[0].trim() : "";
            String status = sections.length > 1 ? sections[1].trim() : "";
            String lsmLabel = sections.length > 2 ? sections[2].trim() : "";
            return new KernelProbe(List.of(usernsCheck(uidMap, required),
                seccompCheck(status, required), HostPreflight.lsmCheck(lsmLabel)), fingerprint);
        } catch (Exception error) {
            // The image is named so an operator of a host that cannot reach the image
            // server knows exactly what the daemon failed to obtain.
            PreflightFinding.Found detail = PreflightFinding.PROBE_INSTANCE_FAILED.with("image", PROBE_IMAGE,
                "server", IncusInstanceRuntime.IMAGE_SERVER, "error", error.getMessage());
            return new KernelProbe(List.of(unanswered(USERNS_CHECK, required, detail),
                unanswered(SECCOMP_CHECK, required, detail),
                unanswered("lsm", false, detail)), fingerprint);
        } finally {
            try {
                client.changeState(name, "stop", 10, true);
            } catch (IOException | RuntimeException alreadyDown) {
                // never started, or already gone
            }
            try {
                client.deleteInstance(name);
            } catch (IOException | RuntimeException alreadyGone) {
                // a stuck probe instance is the reconciler's, not this verdict's, problem
            }
        }
    }

    /**
     * The build the daemon resolved {@link #PROBE_IMAGE} to for this probe.
     *
     * @return null when the daemon names none or the read fails; the record is provenance,
     *         so its absence never fails a check
     */
    private static @Nullable String probeFingerprint(@NonNull IncusClient client,
                                                     @NonNull String name) {
        try {
            return IncusInstanceRuntime.baseImageOf(client.instance(name));
        } catch (IOException | RuntimeException unread) {
            return null;
        }
    }

    /**
     * One exec, retried until the freshly started instance accepts it.
     *
     * @return null when the window closed with no answer -- never a fabricated one
     */
    private static IncusClient.@Nullable ExecResult awaitProbeExec(@NonNull IncusClient client,
                                                                   @NonNull String name) {
        long deadline = Now.millis() + PROBE_EXEC_TIMEOUT_MS;
        do {
            try {
                IncusClient.ExecResult result = client.exec(name, List.of("sh", "-c",
                    "cat /proc/self/uid_map; echo '---';"
                        + " grep -E '^(Seccomp|NoNewPrivs):' /proc/1/status; echo '---';"
                        // Trailing "|| true": daystrom's kernel carries no LSM and
                        // answers this read with EINVAL, and the LAST command decides
                        // sh's exit code -- without it the probe retried until its
                        // window closed and reported UNKNOWN on a perfectly good host.
                        + " cat /proc/1/attr/current 2>/dev/null || true"),
                    Map.of(), 10_000);
                if (result.exitCode() == 0) {
                    return result;
                }
            } catch (IOException | RuntimeException notReady) {
                // the instance is still coming up; the deadline is the only verdict
            }
            try {
                Pace.sleep(Duration.ofSeconds(1));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return null;
            }
        } while (Now.millis() < deadline);
        return null;
    }

    /** A check whose question was asked and NOT answered: a fail, never a silent pass. */
    private static HostPreflight.@NonNull Check unanswered(@NonNull String name, boolean required,
                                                           PreflightFinding.@NonNull Found detail) {
        return HostPreflight.Check.of(name, HostPreflight.STATUS_FAIL, required, detail);
    }

    /** The Incus verdict on the same uid_map the Docker battery reads, but REQUIRED. */
    private static HostPreflight.@NonNull Check usernsCheck(@NonNull String uidMap,
                                                            boolean required) {
        HostPreflight.Check advisory = HostPreflight.usernsCheck(uidMap);
        boolean remapped = HostPreflight.STATUS_PASS.equals(advisory.status());
        PreflightFinding.Found found = advisory.found() != null
            && advisory.found().finding() == PreflightFinding.USERNS_IDENTITY
            ? PreflightFinding.USERNS_IDENTITY_INCUS.with("uid_map", advisory.found().args().get("uid_map"))
            : advisory.found();
        return HostPreflight.Check.of(USERNS_CHECK,
            remapped ? HostPreflight.STATUS_PASS : HostPreflight.STATUS_FAIL, required,
            Objects.requireNonNull(found, "the advisory userns check is a battery's own"));
    }

    /** Seccomp filter mode on the probe instance's pid 1, read from {@code /proc}. */
    private static HostPreflight.@NonNull Check seccompCheck(@NonNull String status,
                                                             boolean required) {
        boolean filtering = status.lines().anyMatch(line ->
            line.startsWith("Seccomp:") && line.trim().endsWith("2"));
        return HostPreflight.Check.of(SECCOMP_CHECK,
            filtering ? HostPreflight.STATUS_PASS : HostPreflight.STATUS_FAIL, required,
            filtering ? PreflightFinding.SECCOMP_FILTERING.with()
            : PreflightFinding.SECCOMP_OFF.with("status", status));
    }

    /** The battery itself, injectable for tests. */
    public static HostPreflight.@NonNull Report run(@NonNull IncusClient client) {
        List<HostPreflight.Check> checks = new ArrayList<>();
        Map<String, Object> facts = new LinkedHashMap<>();
        HostProbe.Outcome[] daemonFailure = new HostProbe.Outcome[1];

        Map<String, Object> server = probeDaemon(client, checks, facts, daemonFailure);
        if (server != null) {
            checkTrusted(server, checks);
            checkDriver(facts, checks);
            checkStorage(client, checks, facts);
            checkNetwork(client, checks, facts);
            checkAclSupport(client, checks);
        }

        boolean passed = server != null;
        for (HostPreflight.Check check : checks) {
            if (check.required() && check.failed()) {
                passed = false;
            }
        }
        return new HostPreflight.Report(List.copyOf(checks), facts, passed,
            Now.instant(), daemonFailure[0]);
    }

    private static Map<String, Object> probeDaemon(IncusClient client,
                                                   List<HostPreflight.Check> checks,
                                                   Map<String, Object> facts,
                                                   HostProbe.Outcome[] failure) {
        try {
            Map<String, Object> server = client.server();
            Map<String, Object> environment =
                RawValues.map(server.get("environment"));
            facts.put(HostFact.INCUS_VERSION.token(), Objects.toString(environment.get("server_version"), ""));
            facts.put(HostFact.API_VERSION.token(), Objects.toString(server.get("api_version"), ""));
            facts.put(HostFact.KERNEL_VERSION.token(), Objects.toString(environment.get("kernel_version"), ""));
            facts.put(HostFact.OS.token(), Objects.toString(environment.get("os_name"), ""));
            facts.put(HostFact.OS_TYPE.token(), BlastString.lower(Objects.toString(environment.get("kernel"), "")));
            facts.put(HostFact.ARCHITECTURE.token(), Objects.toString(environment.get("kernel_architecture"), ""));
            facts.put(HostFact.SERVER_NAME.token(), Objects.toString(environment.get("server_name"), ""));
            facts.put(HostFact.PROJECT.token(), Objects.toString(environment.get("project"), ""));
            facts.put(HostFact.DRIVER.token(), Objects.toString(environment.get("driver"), ""));
            facts.put(HostFact.AUTH.token(), Objects.toString(server.get("auth"), ""));
            recordResources(client, facts, checks);
            checks.add(HostPreflight.Check.of("daemon", HostPreflight.STATUS_PASS, true,
                PreflightFinding.INCUS_REACHABLE.with("version", facts.get(HostFact.INCUS_VERSION.token()),
                    "api", facts.get(HostFact.API_VERSION.token()))));
            return server;
        } catch (Exception error) {
            HostProbe.Outcome outcome = HostProbe.classify(error);
            failure[0] = outcome;
            checks.add(HostPreflight.Check.of("daemon", HostPreflight.STATUS_FAIL, true,
                HostPreflight.unreachable(outcome)));
            return null;
        }
    }

    /**
     * The host's measured CPU count and total memory, under the SAME fact names the Docker
     * battery stores them.
     *
     * AIDEV-NOTE: {@code mem_total} is no longer a display fact -- InstanceCapacity reads
     * it back as the denominator of every placement decision on this host, and the Incus
     * battery simply never recorded it (only HostService's live summary probe did, in
     * memory). A host whose resources cannot be read gets a REQUIRED failing check rather
     * than a missing fact, because a silently absent budget is the zero-denominator gate
     * this whole seam exists to remove; placement skips such a host by name either way,
     * and the operator should see the reason on the preflight report, not only at create.
     */
    private static void recordResources(IncusClient client, Map<String, Object> facts,
                                        List<HostPreflight.Check> checks) {
        try {
            IncusClient.ResourceTotals totals = client.resourceTotals();
            if (totals.cpus() != null) {
                facts.put(HostFact.NCPU.token(), totals.cpus());
            }
            if (totals.memoryBytes() != null) {
                facts.put(HostFact.MEM_TOTAL.token(), totals.memoryBytes());
            }
        } catch (IOException | RuntimeException unreadable) {
            checks.add(HostPreflight.Check.of("resources", HostPreflight.STATUS_FAIL, true,
                PreflightFinding.RESOURCES_UNREADABLE.with("error", unreadable.getMessage())));
            return;
        }
        boolean measured = facts.get(HostPreflight.MEM_TOTAL_FACT) instanceof Number bytes
            && bytes.longValue() > 0;
        checks.add(HostPreflight.Check.of("resources",
            measured ? HostPreflight.STATUS_PASS : HostPreflight.STATUS_FAIL, true,
            measured ? PreflightFinding.RESOURCES_MEASURED.with("cpus", facts.get(HostFact.NCPU.token()),
                    "memory", facts.get(HostFact.MEM_TOTAL.token()))
                : PreflightFinding.RESOURCES_NO_MEMORY.with()));
    }

    /**
     * {@code auth} must be {@code trusted}: {@code GET /1.0} answers ANY TLS client,
     * so reachability alone proves nothing about the enrolled identity.
     */
    private static void checkTrusted(Map<String, Object> server,
                                     List<HostPreflight.Check> checks) {
        String auth = Objects.toString(server.get("auth"), "");
        checks.add(HostPreflight.Check.of("trusted",
            "trusted".equals(auth) ? HostPreflight.STATUS_PASS : HostPreflight.STATUS_FAIL,
            true, "trusted".equals(auth) ? PreflightFinding.TRUSTED.with()
                : PreflightFinding.NOT_TRUSTED.with("auth", auth)));
    }

    /** System containers need the lxc driver; a qemu-only daemon cannot run this tier. */
    private static void checkDriver(Map<String, Object> facts,
                                    List<HostPreflight.Check> checks) {
        String driver = Objects.toString(facts.get("driver"), "");
        boolean lxc = ("|" + driver.replace(" ", "") + "|").contains("|lxc|");
        checks.add(HostPreflight.Check.of("driver_lxc",
            lxc ? HostPreflight.STATUS_PASS : HostPreflight.STATUS_FAIL, true,
            (lxc ? PreflightFinding.DRIVERS : PreflightFinding.DRIVERS_NO_LXC).with("drivers", driver)));
    }

    private static void checkStorage(IncusClient client, List<HostPreflight.Check> checks,
                                     Map<String, Object> facts) {
        try {
            List<String> described = new ArrayList<>();
            boolean created = false;
            for (IncusPools.Pool pool : IncusPools.listed(client)) {
                described.add(pool.name() + "(" + pool.driver() + "," + pool.status() + ")");
                created |= pool.created();
            }
            facts.put(HostFact.STORAGE_POOLS.token(), String.join(" ", described));
            checks.add(HostPreflight.Check.of("storage_pool",
                created ? HostPreflight.STATUS_PASS : HostPreflight.STATUS_FAIL, true,
                (created ? PreflightFinding.STORAGE_POOLS : PreflightFinding.STORAGE_NONE_CREATED)
                    .with("pools", String.join(", ", described))));
        } catch (IOException error) {
            checks.add(HostPreflight.Check.of("storage_pool", HostPreflight.STATUS_FAIL,
                true, PreflightFinding.STORAGE_UNLISTED.with("error", error.getMessage())));
        }
    }

    private static void checkNetwork(IncusClient client, List<HostPreflight.Check> checks,
                                     Map<String, Object> facts) {
        try {
            List<Map<String, Object>> networks = client.networks();
            String managed = null;
            for (Map<String, Object> network : networks) {
                if (Boolean.TRUE.equals(network.get("managed"))
                        && "bridge".equals(network.get("type"))) {
                    managed = Objects.toString(network.get("name"), "");
                    break;
                }
            }
            facts.put(HostFact.MANAGED_BRIDGE.token(), managed != null ? managed : "");
            checks.add(HostPreflight.Check.of("managed_network",
                managed != null ? HostPreflight.STATUS_PASS : HostPreflight.STATUS_FAIL,
                true, managed != null ? PreflightFinding.BRIDGE_PRESENT.with("bridge", managed)
                    : PreflightFinding.BRIDGE_MISSING.with()));
        } catch (IOException error) {
            checks.add(HostPreflight.Check.of("managed_network", HostPreflight.STATUS_FAIL,
                true, PreflightFinding.NETWORKS_UNLISTED.with("error", error.getMessage())));
        }
    }

    /**
     * The isolation prerequisite, proven by DOING it: create a probe network ACL, read
     * it back, delete it. Tenant isolation on this tier RIDES the daemon's ACL support
     * (see {@link IncusNetworkPolicy}); a daemon that cannot carry an ACL cannot isolate
     * a tenant, and that must surface here rather than on a tenant deploy.
     */
    private static void checkAclSupport(IncusClient client, List<HostPreflight.Check> checks) {
        String name = "hohenheim-preflight-acl-" + Long.toHexString(System.nanoTime());
        try {
            client.createNetworkAcl(Map.of(
                "name", name,
                "description", "hohenheim preflight probe",
                "egress", List.of(Map.of("action", "reject",
                    "destination", "169.254.0.0/16", "state", "enabled")),
                "ingress", List.of(),
                "config", Map.of()));
            Map<String, Object> readBack = client.networkAcl(name);
            boolean visible = readBack != null
                && readBack.get("egress") instanceof List<?> egress && !egress.isEmpty();
            try {
                client.deleteNetworkAcl(name);
            } catch (IOException cleanup) {
                // a stuck probe ACL is the reconciler's, not this verdict's, problem
            }
            checks.add(HostPreflight.Check.of("network_acl",
                visible ? HostPreflight.STATUS_PASS : HostPreflight.STATUS_FAIL, true,
                visible ? PreflightFinding.ACL_ENFORCEABLE.with() : PreflightFinding.ACL_NOT_READ_BACK.with()));
        } catch (Exception error) {
            checks.add(HostPreflight.Check.of("network_acl", HostPreflight.STATUS_FAIL, true,
                PreflightFinding.ACL_REFUSED.with("error", error.getMessage())));
        }
    }
}
