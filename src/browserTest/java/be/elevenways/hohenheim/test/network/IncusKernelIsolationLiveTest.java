package be.elevenways.hohenheim.test.network;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.incus.IncusKernelIsolation;
import be.elevenways.hohenheim.server.incus.IncusNetworkPolicy;
import be.elevenways.hohenheim.server.host.HostAdmission;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.server.task.VerifyIncusIsolation;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import java.time.Duration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Tag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The KERNEL-truth half of Incus isolation, proven against the real daemon host: the
 * daemon's configuration and the host's nftables are made to DISAGREE, and the product
 * is required to notice, repair, and -- when the repair cannot take -- stop the workload.
 *
 * AIDEV-NOTE: the divergence is produced the way upstream produces it, by removing the
 * instance's bridge-filter chains while it runs. That is exactly what incus v7.3.0's
 * failed NIC teardown leaves behind (the detach error returns before removeFilters, so
 * the surviving chains name a dead tap and the restarted workload's new tap matches
 * nothing) and what was observed live on daystrom on 2026-08-05: config read back fully
 * isolated, {@code table bridge incus} empty, and the VM pinging its peer AND the host.
 * The assertions here are the CONSEQUENCE (a real connection between two tenants), never
 * an API return value -- an API that answers correctly while the kernel leaks is the
 * whole defect.
 *
 * AIDEV-NOTE: the nft lane is the PRODUCTION one and no test seam is installed here. The
 * host record carries its own pinned ssh admin lane (M074 gave ssh trust its own columns,
 * so the daemon's TLS material no longer occupies them), the fixture performs only the
 * acts an operator performs -- install the product-minted public key in authorized_keys,
 * compare the scanned fingerprint against what the host reports for itself -- and every
 * kernel read below travels {@code HostKeys.sshArgv} -> {@code NftRunner.forHost}.
 * A hermetic test can only prove the MECHANISM through {@code overrideRunnerForTest};
 * this proves the DEPLOYMENT. The fixture's own ssh helpers stay the INJECTION lane (they
 * break the kernel), never the verification lane.
 */
@Tag("slow") // live lane: needs a real daemon/host/image; runs via `zenit-dev test --all`
class IncusKernelIsolationLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String HOST = "live-incus-kernel";

    /** A stand-in public address of the server, on a dummy interface the journey adds and removes. */
    private static final String STAND_IN = "198.51.100.77";

    private static final String STAND_IN_LINK = "hh-livepub0";

    /** The ports step 5b asks a guest to open on each address of its server. */
    private static final List<Integer> PROBED = List.of(22, 53, 80, 443, 2022, 3000, 8443);
    private static final String IMAGE = "alpine/3.22";

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;
    private static String enrolledFingerprint;

    @BeforeAll
    static void setUp() throws Exception {
        remote = LiveIncusHost.requirePrimary();

        // ONE database per test class: the controller identity (and therefore every
        // daemon resource name) resolves through the CURRENT datasource, and a Db scope
        // is thread-local -- so a second, unregistered database would hand any
        // thread-hopping work a different controller's token than the records came from.
        datasource = APP.database();

        // The DAEMON half only: this class walks the lane-less state on purpose, so it
        // enrols the trust relationship the daemon needs and stops there. Admission comes
        // after the kernel-truth lane, in the journey below, through the real gate.
        Db.run(datasource, () -> enrolledFingerprint =
            remote.enrollDaemonTrustThroughProduct(HOST, "hohenheim-live-kernel"));
    }

    /**
     * Give the host back exactly what it lent us: the enrolled client certificate and the
     * authorized_keys line. Both are working CREDENTIALS on a real machine, so the
     * outcome is PRINTED rather than swallowed -- a cleanup that silently fails leaves
     * root access behind and reports success, which is the shape this whole test hunts.
     */
    @AfterAll
    static void tearDown() {
        if (remote == null) {
            return;
        }
        // Before the trust entry goes: after that the client cannot authenticate to hand anything back.
        System.out.println("=== cleanup: shared objects -> "
            + remote.releaseControllerSharedObjects());
        System.out.println("=== cleanup: authorized_keys -> "
            + remote.releaseAuthorizedKeys());
        if (enrolledFingerprint != null) {
            try {
                remote.removeTrustEntry(enrolledFingerprint);
                System.out.println("=== cleanup: trust entry " + enrolledFingerprint
                    + " removed");
            } catch (IOException failed) {
                System.out.println("=== cleanup: trust entry " + enrolledFingerprint
                    + " NOT removed: " + failed.getMessage());
            }
        }
    }

    @Test
    void kernelDivergenceIsSeenRepairedAndOtherwiseStopsTheWorkload() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            HostModel model = Models.get(HostModel.class);

            // 1. WITHOUT an ssh admin lane this remote daemon's kernel is unreadable, and
            //    the product says so instead of guessing. This is the state every https
            //    Incus host was in before the trust columns were split.
            Row laneless = model.findByName(HOST);
            assertThat(HostModel.hasSshLane(laneless))
                .as("step 1: the enrolled host starts with no ssh admin lane")
                .isFalse();
            assertThat(IncusKernelIsolation.forHost(laneless).available())
                .as("step 1: so kernel truth is UNAVAILABLE, never assumed fine")
                .isFalse();
            assertThatInspectRefuses(IncusKernelIsolation.forHost(laneless),
                ControllerScope.handle(ControllerScope.KIND_INSTANCE, 0));
            // 1b. And that is now a PLACEMENT REFUSAL, not merely a missing diagnostic:
            //     a real https daemon with a tenant-accepting posture and no lane cannot
            //     pass preflight or be admitted, by name.
            assertThat(HostModel.acceptsTenantWorkloads(laneless))
                .as("step 1b: the enrolled host accepts tenant workloads")
                .isTrue();
            HostPreflight.Report lanelessReport = HostPreflight.runAndStore(HOST);
            assertThat(lanelessReport.check("kernel_isolation_lane"))
                .as("step 1b: the kernel-lane probe ran").isNotNull();
            assertThat(lanelessReport.check("kernel_isolation_lane").required())
                .as("step 1b: and is REQUIRED for a tenant-accepting host").isTrue();
            assertThat(lanelessReport.check("kernel_isolation_lane").status())
                .as("step 1b: it FAILS with no lane to read the kernel through")
                .isEqualTo(HostPreflight.STATUS_FAIL);
            assertThat(lanelessReport.passed())
                .as("step 1b: so the whole preflight verdict is false")
                .isFalse();
            assertThat(catchThrowable(() ->
                    HostAdmission.requireAdmittable(model.findByName(HOST))))
                .as("step 1b: and admitting it is refused BY NAME")
                .isInstanceOfSatisfying(Violations.class, violations ->
                    assertThat(violations.all()).anySatisfy(violation ->
                        assertThat(violation.message().key())
                            .isEqualTo("host_kernel_lane_missing")));

            // 2. The operator enrolls the second trust relationship, walking the SAME
            //    ceremony the docker hosts walk (scan, out-of-band compare, confirm) --
            //    and it lands in its OWN columns, next to the daemon certificate.
            String sshFingerprint = remote.enrollSshLaneThroughProduct(HOST);
            Row host = model.findByName(HOST);
            assertThat((String) host.get(HostModel.HOST_KEY_FINGERPRINT))
                .as("step 2: the ssh pin is the host's own ssh host key")
                .isEqualTo(sshFingerprint);
            assertThat((String) host.get(HostModel.INCUS_SERVER_CERT_FINGERPRINT))
                .as("step 2: and the daemon certificate is untouched beside it")
                .isEqualTo(remote.fingerprint());
            assertThat((String) host.get(HostModel.HOST_KEY))
                .as("step 2: the ssh slot holds a known_hosts line, never a PEM")
                .startsWith("ssh-").doesNotContain("BEGIN CERTIFICATE");
            assertThat((String) host.get(HostModel.INCUS_SERVER_CERT))
                .as("step 2: and the tls slot holds the PEM")
                .contains("BEGIN CERTIFICATE");

            // 3. THE PRODUCTION PATH: no test seam is installed, so this verifier reaches
            //    daystrom's kernel over HostKeys.sshArgv with the pin it just confirmed.
            IncusKernelIsolation kernel = IncusKernelIsolation.forHost(host);
            assertThat(kernel.available())
                .as("step 3: kernel truth is now readable through the product's own lane")
                .isTrue();

            // 4. An UNCONFIRMED lane is not a lane: refusing to answer stays the verdict
            //    until a human compared the fingerprint.
            host.set(HostModel.HOST_KEY_VERIFIED, false);
            model.save(host);
            assertThat(IncusKernelIsolation.forHost(model.findByName(HOST)).available())
                .as("step 4: an unconfirmed ssh pin leaves the host unverifiable")
                .isFalse();
            HostKeys.confirm(model.findByName(HOST));

            // 4b. With the lane confirmed the kernel-lane probe PROVES itself against
            //     daystrom's real nftables over ssh, and only then does the host admit --
            //     the whole point of the requirement, walked end to end.
            HostPreflight.Report provenReport = HostPreflight.runAndStore(HOST);
            assertThat(provenReport.check("kernel_isolation_lane").status())
                .as("step 4b: the probe transacted on the daemon host's own nftables: "
                    + provenReport.check("kernel_isolation_lane").detail())
                .isEqualTo(HostPreflight.STATUS_PASS);
            assertThat(provenReport.passed())
                .as("step 4b: so the preflight verdict is green")
                .isTrue();
            Row admittable = model.findByName(HOST);
            HostAdmission.requireAdmittable(admittable);
            admittable.set(HostModel.ADMISSION, HostModel.ADMISSION_ADMITTED);
            model.save(admittable);
            HostAdmission.requireKernelTruth(model.findByName(HOST));

            int idA = instanceRecord("kernel-tenant-a", 8011);
            int idB = instanceRecord("kernel-tenant-b", 8022);
            String handleA = ControllerScope.handle(ControllerScope.KIND_INSTANCE, idA);
            String handleB = ControllerScope.handle(ControllerScope.KIND_INSTANCE, idB);

            try {
                service.deploy(idA);
                service.deploy(idB);
                String peer = addressOf(handleB);

                // 5. As deployed: the kernel carries the isolation for A's LIVE tap, and
                //    the boundary really holds -- A cannot reach B, but the internet is
                //    up (an ADDRESS LITERAL, so a working v6 cannot fake a v4 pass).
                evidence("step 5: AS DEPLOYED (read through the product's ssh lane)");
                assertThat(kernel.inspect(handleA).missing())
                    .as("step 5: the as-deployed kernel is missing nothing")
                    .isEmpty();
                assertThat(canReach(handleA, peer))
                    .as("step 5: tenant A cannot reach tenant B (" + peer + ")")
                    .isFalse();
                assertThat(canReach(handleA, "1.1.1.1"))
                    .as("step 5: A still reaches the internet, so its NIC is alive")
                    .isTrue();

                // 5b. What A reaches of its SERVER itself, on every address the server holds: the bridge's names, the
                //     proxy's public ports on a public address, and nothing else -- not ssh, SFTP, the panel or the
                //     Incus API, on the bridge, the local network, a public address (a stand-in on a dummy interface)
                //     or the server's global IPv6 address. Before this rule the ACL let every port of a public address
                //     through (daystrom 2026-12-08).
                String bridge = hostCmd("incus", "profile", "device", "get", "default", IncusNetworkPolicy.NIC,
                    "network").trim();
                String gateway = hostCmd("incus", "network", "get", bridge, "ipv4.address").trim().split("/")[0];
                String lan = hostCmd("sh", "-c", "'ip -o -4 route get 1.1.1.1'").replaceAll(".* src (\\S+).*", "$1")
                    .trim();
                String global = hostCmd("sh", "-c", "'ip -o -6 addr show scope global -deprecated -tentative"
                    + " | grep -v \" f[cd]\" | head -1'").replaceAll(".* inet6 ([0-9a-f:]+)/.*", "$1").trim();
                hostCmd("sh", "-c", "'ip link add " + STAND_IN_LINK + " type dummy && ip addr add " + STAND_IN
                    + "/32 dev " + STAND_IN_LINK + " && ip link set " + STAND_IN_LINK + " up'");
                try {
                    evidence("step 5b: THE GUEST'S OWN SERVER (" + bridge + " " + gateway + ", " + lan + ", " + STAND_IN
                        + ", " + global + ")");
                    assertThat(openPorts(handleA, gateway)).as("step 5b: the bridge answers names alone")
                        .containsExactly(53);
                    assertThat(openPorts(handleA, lan)).as("step 5b: the server's local address answers nothing")
                        .isEmpty();
                    assertThat(openPorts(handleA, STAND_IN))
                        .as("step 5b: THE ASSERTION, a public address answers the proxy's ports alone")
                        .containsExactly(80, 443);
                    // A guest may ping its own server, as before the rule: guests test their network that way. The
                    // bridge's own addresses are private, which the isolation ACL rejects before any chain (measured
                    // on daystrom 2026-12-08, with and without the chain), so the ping is of a public address.
                    assertThat(canReach(handleA, STAND_IN)).as("step 5b: a public address answers a ping").isTrue();
                    assertThat(canReach(handleA, gateway)).as("step 5b: the bridge's own does not, by the ACL")
                        .isFalse();
                    if (!global.isBlank() && global.indexOf(':') > 0) {
                        assertThat(openPorts(handleA, global))
                            .as("step 5b: and so does the server's global IPv6 address %s", global)
                            .containsExactly(80, 443);
                        assertThat(canReach(handleA, global)).as("step 5b: which answers a ping too").isTrue();
                    }

                    // 5c. A reboot forgets the chain while the guests come back: the guest reaches ssh again until
                    //     the production sweep writes it back, naming the guest it repaired.
                    hostCmd("nft", "delete", "chain", "inet", WorkloadNetworkPolicy.table(),
                        WorkloadNetworkPolicy.inputChain(WorkloadNetworkPolicy.chainKey("incus-" + bridge)));
                    assertThat(openPorts(handleA, STAND_IN)).as("step 5c: without the chain, ssh answers")
                        .contains(22, 80, 443);
                    assertThat(sweepOutcome().repaired())
                        .as("step 5c: the sweep writes it back, naming the first guest on the bridge it judged")
                        .containsAnyOf(handleA, handleB);
                    assertThat(openPorts(handleA, STAND_IN)).as("step 5c: and the proxy's ports are all again")
                        .containsExactly(80, 443);
                } finally {
                    hostCmd("sh", "-c", "'ip link del " + STAND_IN_LINK + " 2>/dev/null || true'");
                }

                // 6. THE DIVERGENCE, produced as the daemon produces it: A's chains are
                //    gone from the kernel while every daemon-side fact stays perfect.
                dropChains(handleA);
                assertThat(nicAclOf(handleA))
                    .as("step 6: the daemon still reports the NIC as fully isolated")
                    .isEqualTo(IncusNetworkPolicy.aclName());
                assertThat(aclShow())
                    .as("step 6: and the ACL still reads back with every tenant reject")
                    .contains("10.0.0.0/8").contains("169.254.0.0/16").contains("fc00::/7");
                evidence("step 6: DIVERGED (config still says isolated)");
                assertThat(canReach(handleA, peer))
                    .as("step 6: THE LEAK -- A now reaches B while config says isolated")
                    .isTrue();

                // 7. The kernel verifier is the ONLY layer that sees it.
                IncusKernelIsolation.Divergence diverged = kernel.inspect(handleA);
                assertThat(diverged.enforced())
                    .as("step 7: kernel truth reports the divergence config cannot see")
                    .isFalse();
                assertThat(diverged.describe())
                    .as("step 7: the refusal names the workload and the missing ranges")
                    .contains(handleA).contains("10.0.0.0/8");

                // 8. The SWEEP is what runs in production, and it repairs through the
                //    daemon's own re-apply lever; the boundary is measurably back.
                assertThat(sweepOutcome())
                    .as("step 8: the production sweep repairs the diverged workload")
                    .satisfies(outcome -> {
                        assertThat(outcome.verifiable())
                            .as("step 8: over a lane it can actually read").isTrue();
                        assertThat(outcome.repaired())
                            .as("step 8: naming the workload it repaired")
                            .contains(handleA);
                        assertThat(outcome.stopped())
                            .as("step 8: and stopping nothing, because the repair took")
                            .isEmpty();
                        assertThat(outcome.errors())
                            .as("step 8: with no error at all -- a repair that reloaded"
                                + " every workload on the daemon would fail here the"
                                + " moment any neighbour's NIC was mid transition")
                            .isEmpty();
                    });
                evidence("step 8: REPAIRED by the production sweep");
                assertThat(kernel.inspect(handleA).missing())
                    .as("step 8: the kernel carries the isolation again")
                    .isEmpty();
                assertThat(canReach(handleA, peer))
                    .as("step 8: and A can no longer reach B")
                    .isFalse();
                assertThat(canReach(handleA, "1.1.1.1"))
                    .as("step 8: the repair did not sever the NIC")
                    .isTrue();

                // 9. UNREPAIRABLE: with the ACL no longer referenced by A's NIC, the
                //    re-apply lever cannot reach it. enforce() must REFUSE rather than
                //    report success, naming the workload.
                dropAcl(handleA);
                dropChains(handleA);
                assertThat(canReach(handleA, peer))
                    .as("step 9: A is unisolated again")
                    .isTrue();
                assertThatEnforceRefuses(kernel, handleA);

                // 10. The declared consequence, through the SWEEP: an unisolated,
                //     unrepairable workload does not stay reachable.
                assertThat(sweepOutcome())
                    .as("step 10: the sweep stops what it cannot re-isolate")
                    .satisfies(outcome -> {
                        assertThat(outcome.stopped())
                            .as("step 10: naming the stopped workload")
                            .contains(handleA);
                        assertThat(outcome.errors())
                            .as("step 10: with the refusal recorded, not swallowed")
                            .anyMatch(error -> error.contains("REFUSED to leave"));
                        // THE cross-tenant property. A repair lever that walks every NIC
                        // referencing the shared ACL fails on a NEIGHBOUR's transitioning
                        // veth, and the refusal it records then blames a workload that is
                        // not ours -- which, since an unrepairable workload is STOPPED,
                        // means one tenant's churn can stop another tenant's instance.
                        // Measured on daystrom: 21 of 103 shared-ACL bumps failed that
                        // way under neighbour churn, 0 of 116 per-instance toggles did.
                        assertThat(blamedHandles(outcome.errors()))
                            .as("step 10: and every workload the refusals name is OURS;"
                                + " a repair must never depend on a neighbour's NIC")
                            .isSubsetOf(handleA, handleB);
                    });
                assertThat(runningState(handleA))
                    .as("step 10: the workload is stopped at the DAEMON, not just in a log")
                    .isNotEqualTo("Running");
                assertThat(Models.get(InstanceModel.class).findById(idA)
                        .get(InstanceModel.STATUS))
                    .as("step 10: and the record records the stop")
                    .isEqualTo(InstanceModel.STATUS_STOPPED);
            } catch (IOException e) {
                throw new RuntimeException(e);
            } finally {
                remote.forceDelete(handleA);
                remote.forceDelete(handleB);
                // The isolation ACL is this test controller's own (hohenheim-<token>-isolation); tearDown hands it
                // back through LiveIncusHost.releaseControllerSharedObjects once nothing references it.
            }
        });
    }

    /**
     * Print the daemon host's bridge-filter table at a named moment. This is the EVIDENCE
     * the whole mechanism turns on -- the table the verifier reads and the daemon's own
     * config cannot see -- so a failing run in CI carries it instead of a bare boolean.
     */
    private static void evidence(String label) {
        System.out.println("=== " + label + " ===");
        System.out.println(hostCmd("nft", "list", "table", "bridge", "incus"));
    }

    /** Every instance handle named anywhere in a sweep's recorded errors. */
    private static Set<String> blamedHandles(List<String> errors) {
        Set<String> handles = new TreeSet<>();
        for (String error : errors) {
            Matcher matcher = Pattern.compile(Pattern.quote(
                ControllerScope.kindPrefix(ControllerScope.KIND_INSTANCE)) + "\\d+").matcher(error);
            while (matcher.find()) {
                handles.add(matcher.group());
            }
        }
        return handles;
    }

    /** This host's outcome from the PRODUCTION sweep the scheduled task runs. */
    private static VerifyIncusIsolation.HostOutcome sweepOutcome() {
        for (VerifyIncusIsolation.HostOutcome outcome : VerifyIncusIsolation.sweep()) {
            if (HOST.equals(outcome.server())) {
                return outcome;
            }
        }
        throw new AssertionError("the sweep did not visit " + HOST + "; it only reports on"
            + " hosts carrying RUNNING instances");
    }

    private static void assertThatInspectRefuses(IncusKernelIsolation kernel, String handle) {
        try {
            kernel.inspect(handle);
            throw new AssertionError("inspect() answered for a host whose kernel cannot be"
                + " read; an unreadable kernel must never be reported as a pass");
        } catch (IOException refused) {
            assertThat(refused.getMessage())
                .as("the refusal names the missing lane rather than guessing")
                .contains("REFUSED to report").contains("ssh admin lane");
        }
    }

    private static void assertThatEnforceRefuses(IncusKernelIsolation kernel, String handle) {
        try {
            kernel.enforce(handle);
            throw new AssertionError("step 5: enforce() reported success on a workload the"
                + " daemon cannot re-isolate; that is the silent-success shape this whole"
                + " mechanism exists to kill");
        } catch (IOException refused) {
            assertThat(refused.getMessage())
                .as("step 5: the refusal names the workload and says it may not keep running")
                .contains(handle).contains("REFUSED to leave");
        }
    }

    /** Remove one instance's bridge-filter chains: the failed-teardown outcome. */
    private static void dropChains(String handle) {
        for (String prefix : List.of("in", "fwd", "out")) {
            try {
                hostCmd("nft", "delete", "chain", "bridge", "incus",
                    prefix + "." + handle + "." + IncusNetworkPolicy.NIC);
            } catch (RuntimeException alreadyGone) {
                // the chain may not exist; the assertion below measures the outcome
            }
        }
    }

    /** Detach the isolation ACL from the NIC so the re-apply lever cannot reach it. */
    private static void dropAcl(String handle) {
        hostCmd("incus", "config", "device", "unset", handle, IncusNetworkPolicy.NIC,
            "security.acls");
    }

    private static String nicAclOf(String handle) {
        return hostCmd("incus", "config", "device", "get", handle, IncusNetworkPolicy.NIC,
            "security.acls").trim();
    }

    private static String aclShow() {
        return hostCmd("incus", "network", "acl", "show", IncusNetworkPolicy.aclName());
    }

    private static String runningState(String handle) {
        return hostCmd("incus", "list", handle, "-c", "s", "--format", "csv").trim();
    }

    private static int instanceRecord(String name, int ownerRecordId) {
        Row host = Models.get(HostModel.class).findByName(HOST);
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", IMAGE);
        settings.put("memory_limit_mb", 128);
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name + "-" + ownerRecordId);
        row.set(InstanceModel.KIND, "hohenheim:system_container");
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.HOST_ID, host.get(HostModel.ID));
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    /**
     * The instance's global IPv4, polled: deploy() returns as soon as the workload runs
     * and the lease lands a moment later.
     */
    private static String addressOf(String handle) {
        String out = Poll.value("IPv4 address of " + handle, Duration.ofSeconds(30),
            Duration.ofMillis(500), () -> {
                String read = remoteExec(handle,
                    "ip -o -f inet addr show eth0 | awk '{print $4}' | cut -d/ -f1 | head -1");
                return read.isBlank() ? null : read;
            });
        assertThat(out).as("IPv4 address of " + handle).isNotBlank();
        return out.trim();
    }

    /**
     * Whether the workload can actually reach an address. A dropped destination times
     * out; a reachable one answers.
     */
    private static boolean canReach(String from, String address) {
        String out = remoteExec(from, "ping -c 2 -W 2 " + address
            + " >/dev/null 2>&1 && echo REACHED || echo BLOCKED");
        return out.contains("REACHED");
    }

    /** @return the {@link #PROBED} ports a TCP connection from the workload to the address is accepted on */
    private static List<Integer> openPorts(String from, String address) {
        StringBuilder script = new StringBuilder();
        for (int port : PROBED) {
            script.append("timeout 3 nc -w 2 ").append(address).append(' ').append(port)
                .append(" </dev/null >/dev/null 2>&1 && echo ").append(port).append("; ");
        }
        List<Integer> open = new ArrayList<>();
        // The last port's refusal must not be the script's exit status, which the exec lane reads as a failure.
        for (String line : remoteExec(from, script.append("true").toString()).split("\\s+")) {
            if (!line.isBlank()) {
                open.add(Integer.parseInt(line.trim()));
            }
        }
        return open;
    }

    private static String remoteExec(String handle, String command) {
        try {
            return remote.exec(handle, command);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static String hostCmd(String... command) {
        try {
            return remote.hostCommand(command);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
}
