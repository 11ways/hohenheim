package be.elevenways.hohenheim.test.network;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.test.FreePorts;
import be.elevenways.hohenheim.test.StreamSiteRows;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.protoblast.common.util.BlastString;
import org.junit.jupiter.api.BeforeAll;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.security.FlowAccounting;
import be.elevenways.hohenheim.server.security.NftRunner;
import be.elevenways.hohenheim.server.security.PublicPorts;
import be.elevenways.hohenheim.server.security.VpnClientAccepts;
import be.elevenways.hohenheim.server.security.WorkloadNetwork;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.test.live.LiveLane;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The workload network policy against REAL nftables and REAL packets: a routed topology
 * in a private namespace, four destinations, and the production applier deciding which of
 * them a tenant may still reach.
 *
 * AIDEV-NOTE: every assertion here is a connect() attempt, not a rule string. A test that
 * asserts "we sent the right nft argv" proves the same nothing as asserting "we put
 * CapDrop in the JSON" -- the kernel is the authority, so the rules are applied to a
 * kernel and then packets are thrown at them. The BEFORE half of each step is the
 * counterfactual: every destination is reachable until the policy lands, and reachable
 * again after it is removed, so a passing AFTER cannot be an artefact of a broken fixture.
 */
@Tag("slow") // live lane: needs a real daemon/host/image; runs via `zenit-dev test --all`
class WorkloadNetworkPolicyTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** nft table and container names are controller-namespaced, so this needs an identity. */


    private static final String TENANT_SUBNET = "172.31.5.0/24";
    private static final String TENANT_GATEWAY = "172.31.5.1";
    private static final String TENANT_ADDRESS = "172.31.5.2";
    private static final String TENANT_SUBNET_V6 = "fd00:31:5::/64";

    /** The cloud metadata address: instance credentials for the whole host. */
    private static final String METADATA = "169.254.169.254";

    /** Another tenant's container, on another private network of the same daemon. */
    private static final String OTHER_TENANT = "172.30.9.9";

    /** A public address: egress that must KEEP working, or the policy is just a blackhole. */
    private static final String PUBLIC = "203.0.113.5";

    /** Another workload over IPv6, in the ULA range a v6-enabled daemon hands out. */
    private static final String OTHER_TENANT_V6 = "fd00:169::254";

    /** A host service bound 0.0.0.0 -- the reverse proxy with the admin panel behind it. */
    private static final int HOST_SERVICE_PORT = 8080;

    private static final int PEER_PORT = 80;

    @Test
    void aTenantLosesTheHostTheMetadataServiceAndItsNeighboursButKeepsTheInternet()
            throws IOException {
        LiveLane.require(LiveLane.Need.NETNS, PrivateNetns.available(),
            "unshare/nsenter/nft/ip/python3 unavailable: cannot build a private netns");

        try (PrivateNetns netns = new PrivateNetns()) {
            long tenant = netns.nested();
            long peer = netns.nested();
            wire(netns, tenant, peer);

            WorkloadNetworkPolicy policy = new WorkloadNetworkPolicy(netns.nftRunner(), () -> true);
            WorkloadNetwork network = new WorkloadNetwork("hohenheim-instance-1-net",
                TENANT_SUBNET, TENANT_GATEWAY, TENANT_SUBNET_V6);

            // 1. Before any policy: everything is reachable. This is exactly the posture
            //    every hohenheim container has on the shared default bridge today.
            assertThat(netns.probe(tenant, METADATA, PEER_PORT))
                .as("step 1: the metadata service is reachable with no policy")
                .isEqualTo("REACHABLE");
            assertThat(netns.probe(tenant, OTHER_TENANT, PEER_PORT))
                .as("step 1: another tenant's container is reachable with no policy")
                .isEqualTo("REACHABLE");
            assertThat(netns.probe(tenant, TENANT_GATEWAY, HOST_SERVICE_PORT))
                .as("step 1: a host service on the bridge gateway is reachable with no policy")
                .isEqualTo("REACHABLE");
            assertThat(netns.probe(tenant, OTHER_TENANT_V6, PEER_PORT))
                .as("step 1: an IPv6 neighbour is reachable with no policy")
                .isEqualTo("REACHABLE");
            assertThat(netns.probe(tenant, PUBLIC, PEER_PORT))
                .as("step 1: the public internet is reachable with no policy")
                .isEqualTo("REACHABLE");

            // 2. Apply the policy through the production applier, which verifies its own
            //    work by reading the chains back out of the kernel.
            policy.apply(network, Egress.OPEN);

            assertThat(netns.probe(tenant, METADATA, PEER_PORT))
                .as("step 2: the metadata service is blocked").isEqualTo("BLOCKED");
            assertThat(netns.probe(tenant, OTHER_TENANT, PEER_PORT))
                .as("step 2: another tenant's container is blocked").isEqualTo("BLOCKED");
            assertThat(netns.probe(tenant, TENANT_GATEWAY, HOST_SERVICE_PORT))
                .as("step 2: the host itself is blocked").isEqualTo("BLOCKED");
            assertThat(netns.probe(tenant, OTHER_TENANT_V6, PEER_PORT))
                .as("step 2: the IPv6 neighbour is blocked -- a v4-only policy would be a bypass")
                .isEqualTo("BLOCKED");
            assertThat(netns.probe(tenant, PUBLIC, PEER_PORT))
                .as("step 2: ordinary egress still works")
                .isEqualTo("REACHABLE");

            // 3. The kernel carries the rules, in a chain that is actually hooked.
            String ruleset = netns.inHost("nft", "list", "table", "inet",
                WorkloadNetworkPolicy.table()).stdout();
            assertThat(ruleset).as("step 3: the forward chain is hooked into forward")
                .contains("type filter hook forward");
            assertThat(ruleset).as("step 3: the metadata deny is in the kernel, not just in our JSON")
                .contains("ip saddr " + TENANT_SUBNET + " ip daddr 169.254.0.0/16 drop");
            assertThat(ruleset).as("step 3: the host deny covers the whole gateway, not a port list")
                .contains("ip saddr " + TENANT_SUBNET + " drop");

            // 4. Re-applying is idempotent: same rules, still exactly one copy of each.
            policy.apply(network, Egress.OPEN);
            String reapplied = netns.inHost("nft", "list", "chain", "inet",
                WorkloadNetworkPolicy.table(), WorkloadNetworkPolicy.forwardChain(
                    WorkloadNetworkPolicy.chainKey(network.name()))).stdout();
            assertThat(BlastString.countOccurrences(reapplied,
                "ip saddr " + TENANT_SUBNET + " ip daddr 169.254.0.0/16 drop"))
                .as("step 4: re-apply replaces the chain rather than appending a second copy")
                .isEqualTo(1);
            assertThat(netns.probe(tenant, METADATA, PEER_PORT))
                .as("step 4: still blocked after a re-apply").isEqualTo("BLOCKED");

            // 5. THE COUNTERFACTUAL: remove the policy and the same probes pass again, so
            //    step 2 measured the policy and not a broken fixture. A SECOND workload is
            //    applied first, because removal must spare a table that still holds
            //    somebody else's chains -- a live namespace losing its policy to another
            //    workload's teardown would be the isolation failure, not the leak.
            WorkloadNetwork sibling = new WorkloadNetwork("hohenheim-instance-9-net",
                "172.31.9.0/24", "172.31.9.1", null);
            policy.apply(sibling, Egress.OPEN);

            policy.remove(network.name());
            assertThat(netns.inHost("nft", "list", "table", "inet",
                WorkloadNetworkPolicy.table()).stdout())
                .as("step 5: the chains are gone from the kernel")
                .doesNotContain("fwd_hohenheim_instance_1_net");
            assertThat(netns.inHost("nft", "list", "table", "inet",
                WorkloadNetworkPolicy.table()).ok())
                .as("step 5: the TABLE survives while another workload's chains live in it")
                .isTrue();
            assertThat(netns.inHost("nft", "list", "table", "inet",
                WorkloadNetworkPolicy.table()).stdout())
                .as("step 5: and the sibling's chains are untouched by the removal")
                .contains("fwd_hohenheim_instance_9_net");
            assertThat(netns.probe(tenant, METADATA, PEER_PORT))
                .as("step 5: the metadata service is reachable again once the policy is removed")
                .isEqualTo("REACHABLE");
            assertThat(netns.probe(tenant, TENANT_GATEWAY, HOST_SERVICE_PORT))
                .as("step 5: the host is reachable again once the policy is removed")
                .isEqualTo("REACHABLE");

            // 6. The LAST workload leaves and the table goes with it. Removal used to stop
            //    at the chains, so every namespace that had ever run a workload kept an
            //    empty hohenheim_net_<namespace> table forever (two were found by hand on
            //    daystrom 2026-08-23).
            policy.remove(sibling.name());
            assertThat(netns.inHost("nft", "list", "table", "inet",
                WorkloadNetworkPolicy.table()).ok())
                .as("step 6: the empty table is removed with the last workload in it")
                .isFalse();
            assertThat(netns.inHost("nft", "list", "ruleset").stdout())
                .as("step 6: nothing of ours is left in the kernel at all")
                .doesNotContain(WorkloadNetworkPolicy.table());

            // 7. Removing a policy that was never applied is an observed no-op, not an
            //    error -- table already gone included.
            policy.remove("hohenheim-instance-does-not-exist-net");
        }
    }

    @Test
    void openEgressCanConsumePublicWebServicesOnItsOwnHostWithoutOpeningPrivateServices()
            throws IOException {
        LiveLane.require(LiveLane.Need.NETNS, PrivateNetns.available(),
            "unshare/nsenter/nft/ip/python3 unavailable: cannot build a private netns");
        try (PrivateNetns netns = new PrivateNetns()) {
            long tenant = netns.nested();
            long peer = netns.nested();
            wire(netns, tenant, peer);
            String publicHost = "203.0.113.10";
            String publicHostV6 = "2001:db8:31::10";
            String hostMetadata = "169.254.169.253";
            netns.setup("ip", "addr", "add", publicHost + "/32", "dev", "lo");
            netns.setup("ip", "addr", "add", publicHostV6 + "/128", "dev", "lo", "nodad");
            netns.setup("ip", "addr", "add", hostMetadata + "/32", "dev", "lo");
            netns.listenInHost(80);
            netns.listenInHost(443);
            WorkloadNetworkPolicy policy = new WorkloadNetworkPolicy(netns.nftRunner(), () -> true);
            WorkloadNetwork network = new WorkloadNetwork("hohenheim-public-consumer-net",
                TENANT_SUBNET, TENANT_GATEWAY, TENANT_SUBNET_V6);

            // 1. Prove the same-host public destinations and the forbidden alternatives
            //    really listen before installing the policy; no absent-listener passes.
            for (String host : List.of(publicHost, publicHostV6, TENANT_GATEWAY)) {
                for (int port : List.of(80, 443)) {
                    assertThat(netns.probe(tenant, host, port))
                        .as("step 1: %s:%s listens before isolation", host, port)
                        .isEqualTo("REACHABLE");
                }
            }
            assertThat(netns.probe(tenant, publicHost, HOST_SERVICE_PORT))
                .as("step 1: the private service also listens on the public address")
                .isEqualTo("REACHABLE");
            assertThat(netns.probe(tenant, hostMetadata, 80))
                .as("step 1: metadata on the host also listens on HTTP").isEqualTo("REACHABLE");

            // 2. OPEN egress keeps public HTTP(S) on BOTH families, but never gateway
            //    HTTP(S), the private admin port, or a metadata listener on the host.
            policy.apply(network, Egress.OPEN);
            assertThat(policy.isEnforced(network, Egress.OPEN))
                .as("step 2: the kernel read-back recognizes the public-web policy").isTrue();
            for (String host : List.of(publicHost, publicHostV6)) {
                for (int port : List.of(80, 443)) {
                    assertThat(netns.probe(tenant, host, port))
                        .as("step 2: public %s:%s remains reachable", host, port)
                        .isEqualTo("REACHABLE");
                }
                assertThat(netns.probe(tenant, host, HOST_SERVICE_PORT))
                    .as("step 2: public address does not expose the private service on %s", host)
                    .isEqualTo("BLOCKED");
            }
            for (String host : List.of(TENANT_GATEWAY, "fd00:31:5::1", hostMetadata)) {
                assertThat(netns.probe(tenant, host, 80))
                    .as("step 2: private destination %s remains blocked even on HTTP", host)
                    .isEqualTo("BLOCKED");
            }

            // 3. Re-declaring NONE removes the exception. Re-open the same policy to
            //    prove the failed connections were enforcement, not listener failure.
            policy.apply(network, Egress.NONE);
            assertThat(policy.isEnforced(network, Egress.NONE))
                .as("step 3: the kernel carries closed egress").isTrue();
            for (String host : List.of(publicHost, publicHostV6)) {
                assertThat(netns.probe(tenant, host, 443))
                    .as("step 3: NONE cannot call the public host service at %s", host)
                    .isEqualTo("BLOCKED");
            }
            policy.apply(network, Egress.OPEN);
            for (String host : List.of(publicHost, publicHostV6)) {
                assertThat(netns.probe(tenant, host, 443))
                    .as("step 3: re-opening restores the same public service at %s", host)
                    .isEqualTo("REACHABLE");
            }

            // 4. A network whose app holds sandboxes reaches the sandbox door, an address of the host's own, on the
            //    door's port alone: not that address on another port, not the gateway on the door's port; and its
            //    accept goes when the door names the network no more. The door's listener answers before any policy,
            //    and the plain policy drops it, so the reach is the accept's.
            String doorAddress = "172.31.200.1";
            int doorPort = FreePorts.tcpAndUdp();
            netns.setup("ip", "addr", "add", doorAddress + "/32", "dev", "lo");
            netns.listenInHost(doorPort);
            policy.remove(network.name());
            assertThat(netns.probe(tenant, doorAddress, doorPort)).as("step 4: the door listens before isolation")
                .isEqualTo("REACHABLE");
            policy.apply(network, Egress.OPEN);
            assertThat(netns.probe(tenant, doorAddress, doorPort)).as("step 4: the plain policy drops the door")
                .isEqualTo("BLOCKED");
            AtomicReference<InetSocketAddress> door = new AtomicReference<>(
                new InetSocketAddress(doorAddress, doorPort));
            WorkloadNetworkPolicy withDoor = new WorkloadNetworkPolicy(netns.nftRunner(), () -> true)
                .withDoor(() -> reached -> door.get());
            withDoor.apply(network, Egress.OPEN);
            assertThat(netns.probe(tenant, doorAddress, doorPort))
                .as("step 4: THE ASSERTION, the door answers the network it names").isEqualTo("REACHABLE");
            assertThat(netns.probe(tenant, doorAddress, HOST_SERVICE_PORT))
                .as("step 4: the door's address on another port stays dropped").isEqualTo("BLOCKED");
            assertThat(netns.probe(tenant, TENANT_GATEWAY, doorPort))
                .as("step 4: the gateway on the door's port stays dropped").isEqualTo("BLOCKED");
            door.set(null);
            assertThat(withDoor.isEnforced(network, Egress.OPEN))
                .as("step 4: a door that names the network no more reads as diverged").isFalse();
            withDoor.apply(network, Egress.OPEN);
            assertThat(netns.probe(tenant, doorAddress, doorPort)).as("step 4: and the repair drops it again")
                .isEqualTo("BLOCKED");

            // 5. The same rule keyed on a daemon's bridge, as an Incus guest gets it (IncusKernelIsolation): the
            //    proxy's public ports on both families, the bridge's own name server and a ping of it, never the
            //    private service on a public address, the gateway's web ports, or anything arriving on the bridge
            //    from an address outside its subnet.
            withDoor.remove(network.name());
            netns.listenInHost(53);
            String outside = "192.0.2.50";
            netns.setupNested(tenant, "ip", "addr", "add", outside + "/32", "dev", "vt1");
            netns.setup("ip", "route", "add", outside + "/32", "dev", "vt0");
            assertThat(netns.probeFrom(tenant, outside, publicHost, HOST_SERVICE_PORT))
                .as("step 5: before the rule, a source outside the subnet reaches the private service")
                .isEqualTo("REACHABLE");
            for (String gateway : List.of(TENANT_GATEWAY, "fd00:31:5::1")) {
                assertThat(netns.pings(tenant, gateway)).as("step 5: before the rule, %s answers a ping", gateway)
                    .isTrue();
            }
            policy.applyBridgeInput(network, "vt0");
            assertThat(policy.isEnforcedBridgeInput(network, "vt0"))
                .as("step 5: the kernel read-back recognizes the bridge's rule").isTrue();
            for (String host : List.of(publicHost, publicHostV6)) {
                assertThat(netns.probe(tenant, host, 443))
                    .as("step 5: a guest on the bridge reaches the public %s:443", host).isEqualTo("REACHABLE");
                assertThat(netns.probe(tenant, host, HOST_SERVICE_PORT))
                    .as("step 5: and not the private service on %s", host).isEqualTo("BLOCKED");
            }
            assertThat(netns.probe(tenant, TENANT_GATEWAY, 53))
                .as("step 5: the bridge's own name server answers").isEqualTo("REACHABLE");
            assertThat(netns.probe(tenant, TENANT_GATEWAY, 80))
                .as("step 5: its web ports do not").isEqualTo("BLOCKED");
            for (String gateway : List.of(TENANT_GATEWAY, "fd00:31:5::1")) {
                assertThat(netns.pings(tenant, gateway))
                    .as("step 5: a guest may ping its own server at %s, as before the rule", gateway).isTrue();
            }
            assertThat(netns.probeFrom(tenant, outside, publicHost, HOST_SERVICE_PORT))
                .as("step 5: THE ASSERTION, a source outside the bridge's subnet reaches nothing").isEqualTo("BLOCKED");
            assertThat(netns.probeFrom(tenant, outside, TENANT_GATEWAY, 53))
                .as("step 5: but names are answered whatever the source, as Incus's own bridge chain admits them")
                .isEqualTo("REACHABLE");
            policy.remove(network.name());
        }
    }

    /**
     * Egress is a DECLARED fact: the same network under {@link Egress#NONE} loses the
     * internet while inbound connections keep their reply leg, and re-declaring
     * {@link Egress#OPEN} restores it -- so the closed posture is the rules, not a
     * fixture accident.
     */
    @Test
    void aDeclaredClosedEgressBlocksTheInternetWhileRepliesKeepFlowing() throws IOException {
        LiveLane.require(LiveLane.Need.NETNS, PrivateNetns.available(),
            "unshare/nsenter/nft/ip/python3 unavailable: cannot build a private netns");

        try (PrivateNetns netns = new PrivateNetns()) {
            long tenant = netns.nested();
            long peer = netns.nested();
            wire(netns, tenant, peer);
            netns.listen(tenant, 9090);

            WorkloadNetworkPolicy policy = new WorkloadNetworkPolicy(netns.nftRunner(), () -> true);
            WorkloadNetwork network = new WorkloadNetwork("hohenheim-db-egress-net",
                TENANT_SUBNET, TENANT_GATEWAY, TENANT_SUBNET_V6);

            // 1. Declared OPEN: the public internet is reachable.
            policy.apply(network, Egress.OPEN);
            assertThat(netns.probe(tenant, PUBLIC, PEER_PORT))
                .as("step 1: declared-open egress keeps the internet")
                .isEqualTo("REACHABLE");

            // 2. Re-declared NONE: the very same probe is now blocked, and the kernel
            //    carries the final saddr-scoped drop.
            policy.apply(network, Egress.NONE);
            assertThat(netns.probe(tenant, PUBLIC, PEER_PORT))
                .as("step 2: declared-closed egress blocks the internet")
                .isEqualTo("BLOCKED");
            assertThat(netns.inHost("nft", "list", "table", "inet",
                WorkloadNetworkPolicy.table()).stdout())
                .as("step 2: the kernel carries the egress drop, not just our intent")
                .contains("ip saddr " + TENANT_SUBNET + " drop");

            // 3. Inbound still answers: a connection INTO the closed workload gets its
            //    reply leg through the established/related accept that precedes the drop.
            assertThat(netns.probe(peer, TENANT_ADDRESS, 9090))
                .as("step 3: closed egress still answers inbound connections")
                .isEqualTo("REACHABLE");

            // 4. THE COUNTERFACTUAL: re-declare OPEN and the internet returns, so step 2
            //    measured the declaration and not a broken route.
            policy.apply(network, Egress.OPEN);
            assertThat(netns.probe(tenant, PUBLIC, PEER_PORT))
                .as("step 4: declaring egress open again restores the internet")
                .isEqualTo("REACHABLE");
        }
    }

    /**
     * The two ways this applier is not {@link be.elevenways.hohenheim.server.security.NftService}:
     * it refuses when enforcement is off, and it disbelieves a successful exit code.
     */
    @Test
    void theApplierRefusesWhenDisabledAndDisbelievesALyingNft() throws IOException {
        LiveLane.require(LiveLane.Need.NETNS, PrivateNetns.available(),
            "unshare/nsenter/nft/ip/python3 unavailable: cannot build a private netns");

        try (PrivateNetns netns = new PrivateNetns()) {
            WorkloadNetwork network = new WorkloadNetwork("hohenheim-instance-2-net",
                TENANT_SUBNET, TENANT_GATEWAY, null);

            // 1. Enforcement off: apply refuses, loudly, and nothing reaches the kernel.
            WorkloadNetworkPolicy disabled =
                new WorkloadNetworkPolicy(netns.nftRunner(), () -> false);
            assertThatThrownBy(() -> disabled.apply(network, Egress.OPEN))
                .as("step 1: a host that cannot enforce the policy refuses instead of pretending")
                .isInstanceOf(IOException.class)
                .hasMessageContaining("REFUSED to deploy")
                .hasMessageContaining("security.nftables_enabled");
            assertThat(netns.inHost("nft", "list", "ruleset").stdout())
                .as("step 1: the kernel has no table at all after the refusal")
                .doesNotContain(WorkloadNetworkPolicy.table());

            // 2. A real apply lands.
            WorkloadNetworkPolicy policy = new WorkloadNetworkPolicy(netns.nftRunner(), () -> true);
            policy.apply(network, Egress.OPEN);
            assertThat(netns.inHost("nft", "list", "ruleset").stdout())
                .as("step 2: the enabled applier really wrote the chain")
                .contains("ip saddr " + TENANT_SUBNET + " ip daddr 169.254.0.0/16 drop");

            // 3. An nft that exits 0 without doing anything -- the exact shape NftService
            //    reports as success -- is caught by the read-back and REFUSED.
            NftRunner lying = (args, stdin) -> args.contains("-f")
                ? new NftRunner.Result(0, "", "")
                : netns.nftRunner().run(args, stdin);
            WorkloadNetworkPolicy lied = new WorkloadNetworkPolicy(lying, () -> true);
            WorkloadNetwork moved = new WorkloadNetwork(network.name(),
                "172.31.6.0/24", "172.31.6.1", null);
            assertThatThrownBy(() -> lied.apply(moved, Egress.OPEN))
                .as("step 3: exit 0 is not proof; the kernel is re-read and the lie is caught")
                .isInstanceOf(IOException.class)
                .hasMessageContaining("nft reported success but the kernel does not carry the rule")
                .hasMessageContaining("172.31.6.0/24");

            // 4. A chain that vanished between apply and verify is caught the same way.
            netns.inHost("nft", "delete", "table", "inet", WorkloadNetworkPolicy.table());
            assertThatThrownBy(() -> lied.apply(network, Egress.OPEN))
                .as("step 4: a missing chain is a refusal, never a shrug")
                .isInstanceOf(IOException.class)
                .hasMessageContaining("does not exist in the kernel");
        }
    }

    /**
     * nft's own listing of an app's two chains, captured 2026-12-17 from nftables 1.1.3 (Gobelijn's version, Debian 13)
     * in a throwaway container on daystrom: the rules Hohenheim writes for 10.199.0.64/27 with open egress and the web
     * ports, as the kernel hands them back.
     */
    private static final String CAPTURED_FORWARD = """
        table inet is1t {
        \tchain fwd_x {
        \t\ttype filter hook forward priority filter - 10; policy accept;
        \t\tct state established,related accept
        \t\tip saddr 10.199.0.64/27 ip daddr 10.199.0.64/27 accept
        \t\tip saddr 10.199.0.64/27 ip daddr 169.254.0.0/16 drop
        \t\tip saddr 10.199.0.64/27 ip daddr 10.0.0.0/8 drop
        \t\tip saddr 10.199.0.64/27 ip daddr 172.16.0.0/12 drop
        \t\tip saddr 10.199.0.64/27 ip daddr 192.168.0.0/16 drop
        \t}
        }
        """;

    /** The input chain of the same capture. */
    private static final String CAPTURED_INPUT = """
        table inet is1t {
        \tchain inp_x {
        \t\ttype filter hook input priority filter - 10; policy accept;
        \t\tct state established,related accept
        \t\tip saddr 10.199.0.64/27 ip daddr 10.199.0.64/27 drop
        \t\tip saddr 10.199.0.64/27 ip daddr 169.254.0.0/16 drop
        \t\tip saddr 10.199.0.64/27 ip daddr 10.0.0.0/8 drop
        \t\tip saddr 10.199.0.64/27 ip daddr 172.16.0.0/12 drop
        \t\tip saddr 10.199.0.64/27 ip daddr 192.168.0.0/16 drop
        \t\tip saddr 10.199.0.64/27 ip daddr 0.0.0.0/8 drop
        \t\tip saddr 10.199.0.64/27 ip daddr 127.0.0.0/8 drop
        \t\tip saddr 10.199.0.64/27 ip daddr 100.64.0.0/10 drop
        \t\tip saddr 10.199.0.64/27 ip daddr 224.0.0.0/4 drop
        \t\tip saddr 10.199.0.64/27 ip daddr 240.0.0.0/4 drop
        \t\tip saddr 10.199.0.64/27 ip daddr 192.88.99.0/24 drop
        \t\tip saddr 10.199.0.64/27 ip daddr 192.0.0.0/24 drop
        \t\tip saddr 10.199.0.64/27 ip daddr 198.18.0.0/15 drop
        \t\tip saddr 10.199.0.64/27 tcp dport 80 accept
        \t\tip saddr 10.199.0.64/27 tcp dport 443 accept
        \t\tip saddr 10.199.0.64/27 drop
        \t}
        }
        """;

    /**
     * What the isolation sweep keeps of one network's chains: the kernel's own text of what was written reads as
     * written, a break is mended every time it is met, a kernel that lists the chains otherwise right after they were
     * written is said once and then held, and so is a writer that puts back what a repair took away (Gobelijn rewrote
     * 13 apps every five minutes, 2026-12-17); the lines the machine's own VPN client leads the chains with are known
     * in exactly their shape, for its interface, above every rule of Hohenheim's, and nothing else is.
     */
    @Test
    void theSweepMendsEveryBreakAndSaysAListingOtherThanWrittenOnce() throws IOException {
        // 1. The captured listing reads as exactly the rules written: kept as it is, nothing written.
        List<String> refused = new ArrayList<>();
        WorkloadNetworkPolicy captured = new WorkloadNetworkPolicy((args, stdin) -> {
            if ("list".equals(args.getFirst())) {
                return new NftRunner.Result(0, args.getLast().startsWith("fwd_") ? CAPTURED_FORWARD : CAPTURED_INPUT,
                    "");
            }
            refused.add(String.join(" ", args));
            return new NftRunner.Result(1, "", "nothing is written here");
        }, () -> true, () -> new PublicPorts(List.of(80, 443), List.of()));
        WorkloadNetwork capturedNetwork = new WorkloadNetwork("hohenheim-instance-30-net", "10.199.0.64/27",
            "10.199.0.65", null);
        assertThat(captured.keep(captured.read(capturedNetwork, Egress.OPEN)))
            .as("step 1: the kernel's own text of the written rules is the rules written")
            .isEqualTo(new WorkloadNetworkPolicy.Keeping(WorkloadNetworkPolicy.Kept.ENFORCED, ""));
        assertThat(refused).as("step 1: and nothing is written").isEmpty();

        LiveLane.require(LiveLane.Need.NETNS, PrivateNetns.available(),
            "unshare/nsenter/nft/ip/python3 unavailable: cannot build a private netns");
        try (PrivateNetns netns = new PrivateNetns()) {
            NftRunner kernel = netns.nftRunner();
            List<String> transactions = new ArrayList<>();
            boolean[] beside = {false};
            List<String> putBack = new ArrayList<>();
            WorkloadNetworkPolicy policy = new WorkloadNetworkPolicy((args, stdin) -> {
                NftRunner.Result result = kernel.run(args, stdin);
                if (stdin != null) {
                    transactions.add(stdin);
                    if (beside[0]) {
                        kernel.run(putBack, null);
                    }
                }
                return result;
            }, () -> true, () -> new PublicPorts(List.of(80, 443), List.of()));
            WorkloadNetwork network = new WorkloadNetwork("hohenheim-instance-4-net", TENANT_SUBNET, TENANT_GATEWAY,
                null);
            String table = WorkloadNetworkPolicy.table();
            String key = WorkloadNetworkPolicy.chainKey(network.name());
            String input = WorkloadNetworkPolicy.inputChain(key);
            String stale = "ip saddr " + TENANT_SUBNET + " tcp dport 8080 accept";
            putBack.addAll(List.of("insert", "rule", "inet", table, input, "ip", "saddr", TENANT_SUBNET, "tcp",
                "dport", "8080", "accept"));
            policy.apply(network, Egress.OPEN);
            transactions.clear();

            // 2. The real kernel lists it as written: enforced, nothing written.
            assertThat(policy.keep(policy.read(network, Egress.OPEN)).kept())
                .as("step 2: as written").isEqualTo(WorkloadNetworkPolicy.Kept.ENFORCED);
            assertThat(transactions).as("step 2: nothing written").isEmpty();

            // 3. An accept nothing expects, put first by hand (a port no longer served): repaired, both chains in ONE
            //    transaction, so there is no moment without rules; read back exactly as written.
            netns.setup(byHand(putBack));
            WorkloadNetworkPolicy.Keeping repaired = policy.keep(policy.read(network, Egress.OPEN));
            assertThat(repaired.kept()).as("step 3: repaired").isEqualTo(WorkloadNetworkPolicy.Kept.REPAIRED);
            assertThat(repaired.difference()).as("step 3: naming what it mended")
                .isEqualTo("chain " + input + " carries [" + stale + "]");
            assertThat(transactions).as("step 3: one transaction flushing and writing both chains").singleElement()
                .satisfies(written -> assertThat(written).contains(
                    "flush chain inet " + table + " " + WorkloadNetworkPolicy.forwardChain(key),
                    "flush chain inet " + table + " " + input));
            assertThat(policy.isEnforced(network, Egress.OPEN)).as("step 3: exactly as written again").isTrue();

            // 4. The same accept put back by hand after that repair, every rule still there: a writer that comes back
            //    between sweeps, said once with its text, neither written nor called repaired again; then held.
            netns.setup(byHand(putBack));
            transactions.clear();
            assertThat(policy.keep(policy.read(network, Egress.OPEN)))
                .as("step 4: put back, said once").isEqualTo(new WorkloadNetworkPolicy.Keeping(
                    WorkloadNetworkPolicy.Kept.RETURNED, "chain " + input + " carries [" + stale + "]"));
            assertThat(policy.keep(policy.read(network, Egress.OPEN)).kept())
                .as("step 4: then held").isEqualTo(WorkloadNetworkPolicy.Kept.HELD);
            assertThat(transactions).as("step 4: nothing written").isEmpty();

            // 5. A writer beside ours puts it back right after each of our writes, as a kernel listing the chains
            //    otherwise than written would: written once (the listing is another than the held one, the accept
            //    twice), read back with every rule and the accept, so said.
            beside[0] = true;
            netns.setup(byHand(putBack));
            transactions.clear();
            assertThat(policy.keep(policy.read(network, Egress.OPEN)))
                .as("step 5: said, not known as kept").isEqualTo(new WorkloadNetworkPolicy.Keeping(
                    WorkloadNetworkPolicy.Kept.NOT_AS_WRITTEN, "chain " + input + " carries [" + stale + "]"));
            assertThat(transactions).as("step 5: written once").hasSize(1);

            // 6. The next sweep finds what the write left: held, neither written nor said again; every handle stays.
            String handles = netns.inHost("nft", "-a", "list", "chain", "inet", table, input).stdout();
            transactions.clear();
            assertThat(policy.keep(policy.read(network, Egress.OPEN)).kept())
                .as("step 6: held").isEqualTo(WorkloadNetworkPolicy.Kept.HELD);
            assertThat(transactions).as("step 6: THE ASSERTION, nothing written").isEmpty();
            assertThat(netns.inHost("nft", "-a", "list", "chain", "inet", table, input).stdout())
                .as("step 6: every rule handle as it was").isEqualTo(handles);

            // 7. A deny deleted by hand is a break: written at once, the held listing notwithstanding.
            String metadata = "ip saddr " + TENANT_SUBNET + " ip daddr 169.254.0.0/16 drop";
            String handle = handles.lines().filter(line -> line.strip().startsWith(metadata + " # handle "))
                .map(line -> line.substring(line.lastIndexOf(' ') + 1)).findFirst().orElseThrow();
            netns.setup("nft", "delete", "rule", "inet", table, input, "handle", handle);
            assertThat(policy.keep(policy.read(network, Egress.OPEN)).kept())
                .as("step 7: written, and still listed with the accept beside it")
                .isEqualTo(WorkloadNetworkPolicy.Kept.NOT_AS_WRITTEN);
            assertThat(transactions).as("step 7: THE ASSERTION, the break was written").hasSize(1);
            assertThat(netns.inHost("nft", "list", "chain", "inet", table, input).stdout())
                .as("step 7: the deny is back").contains(metadata);

            // 8. The machine's own VPN client leads both chains with its lines, inserted as NetBird 0.84.1 inserts them
            //    (Gobelijn's text, 2026-12-17): known for its interface, enforced and not written; a server without
            //    that client knows none of them.
            beside[0] = false;
            policy.apply(network, Egress.OPEN);
            WorkloadNetworkPolicy withClient = policy.besideVpnClient(() -> new VpnClientAccepts("wt0"));
            String forward = WorkloadNetworkPolicy.forwardChain(key);
            netns.setup("nft", "insert", "rule", "inet", table, forward, "iifname", "wt0", "counter", "accept");
            netns.setup("nft", "insert", "rule", "inet", table, forward, "oifname", "wt0", "ct", "state",
                "established,related", "counter", "accept");
            netns.setup("nft", "insert", "rule", "inet", table, input, "iifname", "wt0", "counter", "accept");
            assertThat(netns.inHost("nft", "list", "chain", "inet", table, forward).stdout())
                .as("step 8: the kernel's text is Gobelijn's")
                .contains("oifname \"wt0\" ct state established,related counter packets 0 bytes 0 accept\n\t\t"
                    + "iifname \"wt0\" counter packets 0 bytes 0 accept\n\t\tct state established,related accept");
            transactions.clear();
            WorkloadNetworkPolicy.Reading led = withClient.read(network, Egress.OPEN);
            assertThat(withClient.keep(led)).as("step 8: enforced")
                .isEqualTo(new WorkloadNetworkPolicy.Keeping(WorkloadNetworkPolicy.Kept.ENFORCED, ""));
            assertThat(led.besideVpnClient()).as("step 8: beside the client's lines").isTrue();
            assertThat(transactions).as("step 8: THE ASSERTION, nothing written").isEmpty();
            assertThat(policy.isEnforced(network, Egress.OPEN)).as("step 8: no client known, not enforced").isFalse();

            // 9. Not those lines: the same for another interface, the input line below the first rule of Hohenheim's,
            //    another verdict. Each is written away, as IS1 made every line nothing expects.
            for (List<String> other : List.of(
                    List.of("insert", "rule", "inet", table, input, "iifname", "wt1", "counter", "accept"),
                    List.of("add", "rule", "inet", table, input, "iifname", "wt0", "counter", "accept"),
                    List.of("insert", "rule", "inet", table, input, "iifname", "wt0", "counter", "drop"))) {
                netns.setup(byHand(other));
                transactions.clear();
                WorkloadNetworkPolicy.Keeping kept = withClient.keep(withClient.read(network, Egress.OPEN));
                assertThat(kept.kept()).as("step 9: " + String.join(" ", other) + " repaired")
                    .isEqualTo(WorkloadNetworkPolicy.Kept.REPAIRED);
                assertThat(kept.difference()).as("step 9: naming it").startsWith("chain " + input + " carries [");
                assertThat(transactions).as("step 9: written").hasSize(1);
            }

            // 10. The server door: the client's accept leads it, the door is enforced beside it, and the read knows
            //     every device the VPN admits passes before Hohenheim's rule.
            List<String> door = WorkloadNetworkPolicy.serverDoorRules(445, List.of("192.0.2.0/24"),
                List.of(new WorkloadNetworkPolicy.Through("wt0", "100.81.0.0/16")));
            withClient.applyServerDoor(door);
            assertThat(withClient.readServerDoor(door).besideVpnClient()).as("step 10: our write alone").isFalse();
            netns.setup("nft", "insert", "rule", "inet", table, WorkloadNetworkPolicy.SERVER_DOOR, "iifname", "wt0",
                "counter", "accept");
            WorkloadNetworkPolicy.Reading doorRead = withClient.readServerDoor(door);
            assertThat(List.of(doorRead.exact(), doorRead.besideVpnClient())).as("step 10: enforced beside the client")
                .containsExactly(true, true);
            assertThat(policy.isEnforcedServerDoor(door)).as("step 10: no client known").isFalse();
            withClient.removeServerDoor();
        }
    }

    /** @return the nft command line that runs these nft arguments by hand */
    private static String[] byHand(List<String> arguments) {
        List<String> argv = new ArrayList<>(List.of("nft"));
        argv.addAll(arguments);
        return argv.toArray(String[]::new);
    }

    /**
     * A v6-enabled network with no v6 subnet cannot be covered, so no policy object is
     * built for it -- the alternative is a v4-only policy on a v6-reachable container.
     */
    @Test
    void aNetworkThatIsIpv6EnabledWithoutAnIpv6SubnetIsRefused() {
        Map<String, Object> inspect = Map.of(
            "Name", "hohenheim-instance-3-net",
            "EnableIPv6", true,
            "IPAM", Map.of("Config", List.of(
                Map.of("Subnet", "172.31.7.0/24", "Gateway", "172.31.7.1"))));

        assertThatThrownBy(() -> WorkloadNetwork.fromInspect(inspect))
            .as("a v4-only policy on a v6-enabled network is a bypass, not a partial win")
            .isInstanceOf(IOException.class)
            .hasMessageContaining("IPv6-enabled but reports no IPv6 subnet");
    }

    /**
     * An app reaches its own host on exactly the ports the proxy serves the public there: the web ports and the ports
     * of every ENABLED stream site, per transport. A switched-off stream opens nothing, a host the proxy does not run
     * on serves no stream, and a stream switched off or on reaches the running app through the isolation sweep's
     * check and repair: the mail server's submission port answered from the host's own apps (Proteus, 2026-11-24).
     */
    @Test
    void anAppReachesTheEnabledStreamPortsOfItsOwnHostAndFollowsTheirSwitch() throws IOException {
        LiveLane.require(LiveLane.Need.NETNS, PrivateNetns.available(),
            "unshare/nsenter/nft/ip/python3 unavailable: cannot build a private netns");
        int submission = FreePorts.tcpAndUdp();
        int voice = FreePorts.tcpAndUdp();
        int parked = FreePorts.tcpAndUdp();
        Map<String, String> mailPorts = new LinkedHashMap<>();
        mailPorts.put(String.valueOf(submission), "587/tcp");
        mailPorts.put(String.valueOf(voice), "3478/udp");
        int mail = StreamSiteRows.save("own-host-mail", mailPorts, true);
        int spare = StreamSiteRows.save("own-host-parked", Map.of(String.valueOf(parked), "2525/tcp"), false);
        WorkloadNetwork network = new WorkloadNetwork("hohenheim-mail-sender-net",
            TENANT_SUBNET, TENANT_GATEWAY, TENANT_SUBNET_V6);
        List<String> web = new ArrayList<>();
        for (int port : List.of(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Proxy.HTTP_PORT),
                Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Proxy.HTTPS_PORT))) {
            web.addAll(accepts("tcp", port));
        }

        // 1. THE RULES for an app on the proxy's own host: the web ports, then the enabled stream's TCP and UDP
        //    ports on both families, and nothing for the switched-off stream.
        List<String> own = acceptRules(WorkloadNetworkPolicy.forHost(HostModel.nameOf(HostModel.localHostId()))
            .inputRules(network, Egress.OPEN));
        List<String> expected = new ArrayList<>(web);
        expected.addAll(accepts("tcp", submission));
        expected.addAll(accepts("udp", voice));
        assertThat(own).as("step 1: THE ASSERTION, the web ports and the enabled stream's ports, nothing else")
            .containsExactlyElementsOf(expected);
        assertThat(String.join("\n", own)).as("step 1: the switched-off stream's port opens nothing")
            .doesNotContain("dport " + parked + " ");

        // 2. An app on another host: the stream listens on the proxy's host, not there, so it adds nothing.
        Row remote = Models.get(HostModel.class).createEmptyRow();
        remote.set(HostModel.NAME, "own-host-elsewhere");
        remote.set(HostModel.MODE, HostModel.MODE_SSH);
        remote.set(HostModel.SSH_TARGET, "operator@own-host-elsewhere.invalid");
        remote.set(HostModel.ADMISSION, HostModel.ADMISSION_BLOCKED);
        Models.get(HostModel.class).save(remote);
        assertThat(acceptRules(WorkloadNetworkPolicy.forHost("own-host-elsewhere").inputRules(network, Egress.OPEN)))
            .as("step 2: another host's apps reach it on the web ports alone").containsExactlyElementsOf(web);

        try (PrivateNetns netns = new PrivateNetns()) {
            long tenant = netns.nested();
            long peer = netns.nested();
            wire(netns, tenant, peer);
            String publicHost = "203.0.113.10";
            String publicHostV6 = "2001:db8:31::10";
            netns.setup("ip", "addr", "add", publicHost + "/32", "dev", "lo");
            netns.setup("ip", "addr", "add", publicHostV6 + "/128", "dev", "lo", "nodad");
            netns.listenInHost(submission);
            netns.listenInHost(parked);
            WorkloadNetworkPolicy policy = netns.enforcingPolicy();

            // 3. Before the policy both stream ports answer on the host's public addresses of both families: no
            //    absent listener passes. AIDEV-NOTE: the IPv6 probe here also warms the tenant's neighbour entry for
            //    the gateway before the policy lands, as the public-web test's step 1 does; without it the IPv6 probe
            //    after the policy read BLOCKED (2026-11-25), most likely its neighbour solicitation meeting the input
            //    chain's final saddr drop.
            for (String host : List.of(publicHost, publicHostV6)) {
                for (int port : List.of(submission, parked)) {
                    assertThat(netns.probe(tenant, host, port))
                        .as("step 3: %s:%s listens before isolation", host, port).isEqualTo("REACHABLE");
                }
            }

            // 4. THE ASSERTION against real packets: the enabled stream's port answers on both families and the
            //    switched-off one stays dropped (the other host ports and the gateway: the public-web test above).
            policy.apply(network, Egress.OPEN);
            for (String host : List.of(publicHost, publicHostV6)) {
                assertThat(netns.probe(tenant, host, submission))
                    .as("step 4: the enabled stream's port answers at %s", host).isEqualTo("REACHABLE");
            }
            assertThat(netns.probe(tenant, publicHost, parked))
                .as("step 4: the switched-off stream's port stays dropped").isEqualTo("BLOCKED");
            assertThat(policy.isEnforced(network, Egress.OPEN)).as("step 4: the kernel carries the rules").isTrue();

            // 5. The stream is switched off: the sweep's check finds the chain diverged (an accept nothing expects
            //    any more), and its repair drops the port for the running app.
            StreamSiteRows.switchTo(mail, false);
            assertThat(policy.isEnforced(network, Egress.OPEN))
                .as("step 5: THE ASSERTION, a port no longer served reads as diverged").isFalse();
            policy.apply(network, Egress.OPEN);
            assertThat(netns.probe(tenant, publicHost, submission))
                .as("step 5: the repaired chain drops the switched-off port").isEqualTo("BLOCKED");
            assertThat(policy.isEnforced(network, Egress.OPEN)).as("step 5: and reads as enforced again").isTrue();

            // 6. The other stream is switched on: diverged again, and the repair opens its port.
            StreamSiteRows.switchTo(spare, true);
            assertThat(policy.isEnforced(network, Egress.OPEN))
                .as("step 6: a newly served port reads as diverged").isFalse();
            policy.apply(network, Egress.OPEN);
            assertThat(netns.probe(tenant, publicHost, parked))
                .as("step 6: the repaired chain opens the switched-on port").isEqualTo("REACHABLE");
        } finally {
            StreamSiteRows.switchTo(mail, false);
            StreamSiteRows.switchTo(spare, false);
        }
    }

    /**
     * The flow accounting against REAL packets: what a tenant opens is counted per destination, through the host
     * and to the host itself, on both families, what the isolation drops is never counted, the isolation chains read
     * back exactly with the accounting beside them, a re-apply keeps the counters, and the teardown takes it all.
     */
    @Test
    void accountingCountsWhatATenantOpensBesideAnExactIsolation() throws IOException {
        LiveLane.require(LiveLane.Need.NETNS, PrivateNetns.available(),
            "unshare/nsenter/nft/ip/python3 unavailable: cannot build a private netns");
        try (PrivateNetns netns = new PrivateNetns()) {
            long tenant = netns.nested();
            long peer = netns.nested();
            wire(netns, tenant, peer);
            String publicHost = "203.0.113.10";
            String publicHostV6 = "2001:db8:31::10";
            String publicPeerV6 = "2001:db8:9::5";
            netns.setup("ip", "addr", "add", publicHost + "/32", "dev", "lo");
            netns.setup("ip", "addr", "add", publicHostV6 + "/128", "dev", "lo", "nodad");
            netns.setup("ip", "addr", "add", "2001:db8:9::1/64", "dev", "vp0", "nodad");
            netns.setupNested(peer, "ip", "addr", "add", publicPeerV6 + "/64", "dev", "vp1", "nodad");
            netns.listenInHost(443);
            WorkloadNetworkPolicy policy = new WorkloadNetworkPolicy(netns.nftRunner(), () -> true,
                () -> new PublicPorts(List.of(443), List.of()));
            WorkloadNetwork network = new WorkloadNetwork("hohenheim-counted-net", TENANT_SUBNET, TENANT_GATEWAY,
                TENANT_SUBNET_V6);
            // The IPv6 neighbour entries are warmed before the policy, as the stream-port test's step 3 explains.
            assertThat(netns.probe(tenant, publicHostV6, 443)).as("step 0: the host listens on IPv6")
                .isEqualTo("REACHABLE");
            assertThat(netns.probe(tenant, publicPeerV6, PEER_PORT)).as("step 0: the peer answers on IPv6")
                .isEqualTo("REACHABLE");

            // 1. THE ISOLATION STAYS EXACT: with the accounting beside it, the verifier reads the isolation chains as
            //    exactly what the applier writes, and the accounting reads back as written.
            policy.apply(network, Egress.OPEN);
            policy.account(network);
            assertThat(policy.isEnforced(network, Egress.OPEN))
                .as("step 1: THE ASSERTION, the isolation chains exact beside the accounting").isTrue();
            assertThat(FlowAccounting.carries(FlowAccounting.parse(policy.listTable()), network))
                .as("step 1: the kernel renders the accounting as written").isTrue();

            // 2. Real connections: the internet through the host on both families, the host's own public port, and
            //    the metadata service the isolation drops.
            assertThat(netns.probe(tenant, PUBLIC, PEER_PORT)).as("step 2: the internet").isEqualTo("REACHABLE");
            assertThat(netns.probe(tenant, publicHost, 443)).as("step 2: the host's own port").isEqualTo("REACHABLE");
            assertThat(netns.probe(tenant, publicHostV6, 443)).as("step 2: and on IPv6").isEqualTo("REACHABLE");
            assertThat(netns.probe(tenant, publicPeerV6, PEER_PORT)).as("step 2: the IPv6 internet")
                .isEqualTo("REACHABLE");
            assertThat(netns.probe(tenant, METADATA, PEER_PORT)).as("step 2: dropped").isEqualTo("BLOCKED");
            List<FlowAccounting.Counted> counted = FlowAccounting.parse(policy.listTable()).counted();
            for (FlowAccounting.Counter counter : FlowAccounting.Counter.values()) {
                assertThat(value(counted, FlowAccounting.Via.THROUGH, counter, TENANT_ADDRESS, PUBLIC, PEER_PORT))
                    .as("step 2: the internet's %s", counter).isPositive();
                assertThat(value(counted, FlowAccounting.Via.HOST, counter, TENANT_ADDRESS, publicHost, 443))
                    .as("step 2: the host's own port's %s", counter).isPositive();
                assertThat(value(counted, FlowAccounting.Via.HOST, counter, "fd00:31:5::2", publicHostV6, 443))
                    .as("step 2: the host's own IPv6 port's %s", counter).isPositive();
                assertThat(value(counted, FlowAccounting.Via.THROUGH, counter, "fd00:31:5::2", publicPeerV6,
                    PEER_PORT)).as("step 2: the IPv6 internet's %s", counter).isPositive();
            }
            assertThat(counted).as("step 2: what the isolation dropped is never counted")
                .noneMatch(element -> element.destination().equals(METADATA));

            // 3. A re-apply (the sweep's repair) keeps what the sets counted.
            long sent = value(counted, FlowAccounting.Via.THROUGH, FlowAccounting.Counter.SENT, TENANT_ADDRESS,
                PUBLIC, PEER_PORT);
            policy.account(network);
            assertThat(value(FlowAccounting.parse(policy.listTable()).counted(), FlowAccounting.Via.THROUGH,
                FlowAccounting.Counter.SENT, TENANT_ADDRESS, PUBLIC, PEER_PORT))
                .as("step 3: the counters survive a re-apply").isGreaterThanOrEqualTo(sent);

            // 4. The teardown takes the accounting with the isolation, and the empty table with them.
            policy.remove(network.name());
            assertThat(netns.inHost("nft", "list", "table", "inet", WorkloadNetworkPolicy.table()).ok())
                .as("step 4: nothing of the network is left, the table neither").isFalse();
        }
    }

    /** @return one counted element's value, -1 when the listing holds none */
    private static long value(List<FlowAccounting.Counted> counted, FlowAccounting.Via via,
                              FlowAccounting.Counter counter, String source, String destination, int port) {
        return counted.stream().filter(element -> element.via() == via && element.counter() == counter
                && element.source().equals(source) && element.destination().equals(destination)
                && element.port().equals(String.valueOf(port)))
            .mapToLong(FlowAccounting.Counted::value).findFirst().orElse(-1);
    }

    /** @return the rule list's public-port accepts, in order: every accept but the conntrack one */
    private static List<String> acceptRules(List<String> rules) {
        return rules.stream().filter(rule -> rule.endsWith(" accept") && !rule.startsWith("ct state ")).toList();
    }

    /** @return the accepts one public port of one transport gets on the fixture's network, IPv4 then IPv6 */
    private static List<String> accepts(String transport, int port) {
        return List.of("ip saddr " + TENANT_SUBNET + " " + transport + " dport " + port + " accept",
            "ip6 saddr " + TENANT_SUBNET_V6 + " ip6 daddr 2000::/3 " + transport + " dport " + port + " accept");
    }

    /** Build a routed three-namespace topology: tenant -- host/gateway -- peer. */
    private static void wire(PrivateNetns netns, long tenant, long peer) throws IOException {
        netns.setup("sysctl", "-w", "net.ipv4.ip_forward=1");
        netns.setup("sysctl", "-w", "net.ipv6.conf.all.forwarding=1");
        netns.setup("ip", "link", "set", "lo", "up");

        netns.setup("ip", "link", "add", "vt0", "type", "veth", "peer", "name", "vt1");
        netns.setup("ip", "link", "add", "vp0", "type", "veth", "peer", "name", "vp1");
        netns.setup("ip", "link", "set", "vt1", "netns", String.valueOf(tenant));
        netns.setup("ip", "link", "set", "vp1", "netns", String.valueOf(peer));

        // The "bridge gateway" side, plus every range the peer namespace impersonates.
        netns.setup("ip", "addr", "add", TENANT_GATEWAY + "/24", "dev", "vt0");
        netns.setup("ip", "addr", "add", "fd00:31:5::1/64", "dev", "vt0", "nodad");
        netns.setup("ip", "link", "set", "vt0", "up");
        netns.setup("ip", "addr", "add", "169.254.169.1/24", "dev", "vp0");
        netns.setup("ip", "addr", "add", "172.30.9.1/24", "dev", "vp0");
        netns.setup("ip", "addr", "add", "203.0.113.1/24", "dev", "vp0");
        netns.setup("ip", "addr", "add", "fd00:169::1/64", "dev", "vp0", "nodad");
        netns.setup("ip", "link", "set", "vp0", "up");

        netns.setupNested(tenant, "ip", "link", "set", "lo", "up");
        netns.setupNested(tenant, "ip", "addr", "add", TENANT_ADDRESS + "/24", "dev", "vt1");
        netns.setupNested(tenant, "ip", "addr", "add", "fd00:31:5::2/64", "dev", "vt1", "nodad");
        netns.setupNested(tenant, "ip", "link", "set", "vt1", "up");
        netns.setupNested(tenant, "ip", "route", "add", "default", "via", TENANT_GATEWAY);
        netns.setupNested(tenant, "ip", "-6", "route", "add", "default", "via", "fd00:31:5::1");

        netns.setupNested(peer, "ip", "link", "set", "lo", "up");
        netns.setupNested(peer, "ip", "addr", "add", METADATA + "/24", "dev", "vp1");
        netns.setupNested(peer, "ip", "addr", "add", OTHER_TENANT + "/24", "dev", "vp1");
        netns.setupNested(peer, "ip", "addr", "add", PUBLIC + "/24", "dev", "vp1");
        netns.setupNested(peer, "ip", "addr", "add", OTHER_TENANT_V6 + "/64", "dev", "vp1", "nodad");
        netns.setupNested(peer, "ip", "link", "set", "vp1", "up");
        netns.setupNested(peer, "ip", "route", "add", "default", "via", "169.254.169.1");
        netns.setupNested(peer, "ip", "-6", "route", "add", "default", "via", "fd00:169::1");

        netns.listen(peer, PEER_PORT);
        netns.listenInHost(HOST_SERVICE_PORT);
    }
}
