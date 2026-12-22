package be.elevenways.hohenheim.server.security;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostMode;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.sandbox.SandboxDoor;
import be.elevenways.hohenheim.server.vpn.VpnLanRoute;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * THE host-firewall applier for per-workload network policy: default-deny towards the
 * host, the cloud metadata range and every private range except the workload's own
 * network, applied to the kernel through nftables and VERIFIED by reading the chains back
 * out of it.
 *
 * AIDEV-NOTE: this is deliberately a SEPARATE class from {@link NftService} and it has the
 * opposite failure contract. NftService is default-off, logs every failure and returns
 * success anyway, which is correct for IP bans and catastrophic for isolation: a policy
 * materialized through it returns normally on a host where nothing was applied and the
 * container starts unisolated. Here EVERY method throws on a non-zero nft exit, and
 * {@link #apply} additionally re-lists both chains and parses them, because "nft exited 0"
 * and "the rule is in the kernel" are independent facts on a host where another tool
 * flushes tables. Do not extend NftService instead; do not inherit its silence.
 *
 * AIDEV-NOTE: the whole ruleset for one workload goes through ONE {@code nft -f -}
 * transaction. Issuing flush-then-add as separate commands leaves a window in which a
 * RUNNING workload has no policy at all, which matters on re-apply.
 *
 * AIDEV-NOTE: two base chains PER WORKLOAD rather than jump rules in one shared chain.
 * Base chains are independent -- adding or removing a workload cannot disturb another
 * one's rules, and removal is a chain delete instead of a rule-handle lookup in shared
 * output. The cost is one extra chain evaluation per packet per workload; revisit the
 * shape (a shared dispatch chain with a verdict map) only when a host runs hundreds of
 * workloads, and re-verify the read-back story if you do.
 */
public final class WorkloadNetworkPolicy {

    /** Our own table base, NOT NftService's: two owners, no shared flush. */
    public static final String TABLE_BASE = "hohenheim_net";

    /**
     * This controller's workload table, {@code hohenheim_net_<controller token>}.
     *
     * AIDEV-NOTE: per-controller, because teardown DELETES chains in this table by name
     * and the chain name derives from a Docker network name -- which two controllers used
     * to mint identically. A shared table also meant one controller's chain removal could
     * strip another's live workload of its policy.
     */
    public static String table() {
        return ControllerScope.nftName(TABLE_BASE);
    }

    private final @NonNull NftRunner runner;
    private final @NonNull NftChains chains;

    /** The same table's twin in the bridge family, which only the listed chains live in. */
    private final @NonNull NftChains bridgeChains;
    private final @NonNull BooleanSupplier enabled;
    private final @NonNull Supplier<PublicPorts> publicPorts;
    private final @NonNull HostShell host;

    /** Reads which networks reach the sandbox door on this applier's host: one answer per network, per read. */
    private final @NonNull Supplier<Function<WorkloadNetwork, @Nullable InetSocketAddress>> doors;

    /** The read of the pass this applier belongs to ({@link #pass}), null to read afresh at every question. */
    private final @Nullable Function<WorkloadNetwork, @Nullable InetSocketAddress> passDoors;

    /**
     * Asks which lines the VPN client Hohenheim runs on this applier's machine puts above its chains
     * ({@link VpnClientAccepts}); asked only of a listing not exactly as written, answering null where none runs.
     */
    private final @NonNull Supplier<@Nullable VpnClientAccepts> vpnClient;

    /**
     * AIDEV-NOTE: TEST SEAM and the only one. Production code never calls
     * {@link #overrideForTest}; it exists because the alternative is that every test that
     * deploys an instance SKIPS on a machine without passwordless root nft, and a skipped
     * test is a green test. The override is what lets a test point the production applier
     * at a real nftables instance in a private network namespace. It stands for every host, or
     * ({@link #overrideControllerForTest}) for the controller's own kernel alone, so a live class
     * whose workloads also run on a real remote host isolates those in that host's kernel.
     */
    private static volatile @Nullable TestApplier override;

    /** A test's applier, and whether it stands for every host or for the controller's own kernel alone. */
    private record TestApplier(@NonNull WorkloadNetworkPolicy policy, boolean everyHost) {
    }

    /** The fleet-wide enforcement switch; per-host CAPABILITY is the preflight's job. */
    private static final BooleanSupplier ENABLED_SETTING =
        () -> HohenheimSettings.isOn(HohenheimSettings.Security.NFTABLES_ENABLED);

    /**
     * AIDEV-NOTE: the only applier that knows the sandbox door: it programs the controller's own kernel, where the
     * door listens (SandboxDoor). An applier for a linked server's kernel opens nothing towards it.
     */
    private static final WorkloadNetworkPolicy PRODUCTION = new WorkloadNetworkPolicy(
        new NftRunner.Sudo(), ENABLED_SETTING).withDoor(SandboxDoor::reachPass)
        .besideVpnClient(() -> VpnLanRoute.clientAccepts(ServerMachines.LOCAL, HostShell.local()));

    /** An applier for the proxy's own host, whose apps reach every port the proxy serves the public there. */
    public WorkloadNetworkPolicy(@NonNull NftRunner runner, @NonNull BooleanSupplier enabled) {
        this(runner, enabled, PublicPorts::ofProxyHost);
    }

    /** @param publicPorts the host's public ports, read at every apply and check so a stream change counts */
    public WorkloadNetworkPolicy(@NonNull NftRunner runner, @NonNull BooleanSupplier enabled,
                                 @NonNull Supplier<PublicPorts> publicPorts) {
        this(runner, enabled, publicPorts, HostShell.local());
    }

    /** @param host the shell of the host whose kernel this applier programs, which its routes are read through */
    public WorkloadNetworkPolicy(@NonNull NftRunner runner, @NonNull BooleanSupplier enabled,
                                 @NonNull Supplier<PublicPorts> publicPorts, @NonNull HostShell host) {
        this(runner, enabled, publicPorts, host, () -> network -> null, null, () -> null);
    }

    private WorkloadNetworkPolicy(@NonNull NftRunner runner, @NonNull BooleanSupplier enabled,
                                  @NonNull Supplier<PublicPorts> publicPorts, @NonNull HostShell host,
                                  @NonNull Supplier<Function<WorkloadNetwork, @Nullable InetSocketAddress>> doors,
                                  @Nullable Function<WorkloadNetwork, @Nullable InetSocketAddress> passDoors,
                                  @NonNull Supplier<@Nullable VpnClientAccepts> vpnClient) {
        this.runner = runner;
        this.chains = new NftChains(runner, WorkloadNetworkPolicy::table);
        this.bridgeChains = new NftChains(runner, "bridge", WorkloadNetworkPolicy::table);
        this.enabled = enabled;
        this.publicPorts = publicPorts;
        this.host = host;
        this.doors = doors;
        this.passDoors = passDoors;
        this.vpnClient = vpnClient;
    }

    /**
     * This applier, opening the sandbox door to each network a read of {@code doors} names; read at every apply and
     * check, or once per {@link #pass}, so a grant or a withdrawal counts at the next of either.
     *
     * @param doors a fresh read of the door each network reaches on this applier's host, null for one that reaches
     *              none; a read may defer its work to its first question and answer every later one from it
     */
    public @NonNull WorkloadNetworkPolicy withDoor(
            @NonNull Supplier<Function<WorkloadNetwork, @Nullable InetSocketAddress>> doors) {
        return new WorkloadNetworkPolicy(this.runner, this.enabled, this.publicPorts, this.host, doors, null,
            this.vpnClient);
    }

    /**
     * This applier, knowing the lines the VPN client Hohenheim runs on its machine puts above its chains: a read of
     * them, asked at most once per read of a policy, or once per {@link #pass}.
     *
     * @param vpnClient the client's lines on this applier's machine, null where none runs (vpnClientOf)
     */
    public @NonNull WorkloadNetworkPolicy besideVpnClient(@NonNull Supplier<@Nullable VpnClientAccepts> vpnClient) {
        return new WorkloadNetworkPolicy(this.runner, this.enabled, this.publicPorts, this.host, this.doors,
            this.passDoors, vpnClient);
    }

    /**
     * @return a read of the lines the VPN client Hohenheim runs on the machine of one server record puts above its
     *         chains; none for a record whose machine this controller reaches no shell of
     */
    public static @NonNull Supplier<@Nullable VpnClientAccepts> vpnClientOf(@NonNull Row server) {
        if (!ServerMachines.reachesItself(server)) {
            return () -> null;
        }
        String machine = ServerMachines.keyOf(server);
        HostShell shell = HostModel.hasSshLane(server) ? HostShell.forHost(server) : HostShell.local();
        return () -> VpnLanRoute.clientAccepts(machine, shell);
    }

    /** @return the lines the VPN client Hohenheim runs on this machine puts above its chains; null for none */
    public @Nullable VpnClientAccepts vpnClient() {
        return this.vpnClient.get();
    }

    /**
     * This applier for one pass over many networks (a sweep of a host): the host's public ports, which networks
     * reach the sandbox door and the lines of the machine's own VPN client are each read once, at their first question,
     * for all of them, so the pass costs the same reads whatever the number of networks.
     */
    public @NonNull WorkloadNetworkPolicy pass() {
        return new WorkloadNetworkPolicy(this.runner, this.enabled, once(this.publicPorts), this.host, this.doors,
            this.doors.get(), once(this.vpnClient));
    }

    /** @return a supplier answering every question from its first read of {@code read} */
    private static <T> @NonNull Supplier<T> once(@NonNull Supplier<T> read) {
        AtomicReference<Supplier<T>> answer = new AtomicReference<>();
        return () -> {
            Supplier<T> known = answer.get();
            if (known == null) {
                T value = read.get();
                known = () -> value;
                answer.set(known);
            }
            return known.get();
        };
    }

    /**
     * The applier for one inventoried host's OWN kernel; the test override when one is
     * installed. There is deliberately no local-only accessor: a runtime built for a
     * remote daemon with a local applier isolates nothing while verifying everything
     * (the rules land in the controller's kernel), so the server name travels or the
     * policy does not get built.
     */
    public static @NonNull WorkloadNetworkPolicy forHost(@NonNull String serverName) {
        TestApplier installed = override;
        if (installed != null && installed.everyHost()) {
            return installed.policy();
        }
        Row server;
        try {
            server = Models.get(HostModel.class).findByName(serverName);
        } catch (RuntimeException noInventory) {
            // No server inventory in scope (a record-less caller that never touches a
            // remote host, e.g. a SHARED_BRIDGE test): there is only the local daemon,
            // whose applier is the local sudo one. A real remote deploy always has the
            // model registered, so this fallback can never silently mis-target a host.
            return controller();
        }
        if (!HostMode.SSH.declaredBy(server)) {
            return controller();
        }
        return new WorkloadNetworkPolicy(NftRunner.forHost(server), ENABLED_SETTING, PublicPorts::web,
            HostShell.forHost(server)).besideVpnClient(vpnClientOf(server));
    }

    /**
     * The applier for the kernel of a machine reached through one server row: its ssh lane when it declares one, the
     * controller's own sudo otherwise; the caller decides that the row's machine IS the controller's when it has no
     * lane (an https Incus row without one has no kernel this can reach).
     */
    public static @NonNull WorkloadNetworkPolicy forMachineOf(@NonNull Row server) {
        TestApplier installed = override;
        if (installed != null && installed.everyHost()) {
            return installed.policy();
        }
        if (!HostModel.hasSshLane(server)) {
            return controller();
        }
        return new WorkloadNetworkPolicy(NftRunner.forHost(server), ENABLED_SETTING, PublicPorts::web,
            HostShell.forHost(server)).besideVpnClient(vpnClientOf(server));
    }

    /** @return the applier for the controller's own kernel: the test override when one is installed */
    private static @NonNull WorkloadNetworkPolicy controller() {
        TestApplier installed = override;
        return installed != null ? installed.policy() : PRODUCTION;
    }

    /** @param policy the applier every host's {@link #forHost} returns, or null to restore production */
    public static void overrideForTest(@Nullable WorkloadNetworkPolicy policy) {
        override = policy == null ? null : new TestApplier(policy, true);
    }

    /**
     * @param policy the applier the controller's own kernel gets, or null to restore production; a host with an ssh
     *               lane keeps its own kernel's applier
     */
    public static void overrideControllerForTest(@Nullable WorkloadNetworkPolicy policy) {
        override = policy == null ? null : new TestApplier(policy, false);
    }

    /** @return whether kernel enforcement is switched on for this host */
    public boolean isEnabled() {
        return this.enabled.getAsBoolean();
    }

    /** @return the shell of the host this applier programs, the one a new network's block is chosen for */
    public @NonNull HostShell host() {
        return this.host;
    }

    /** @return the host's public ports as this applier reads them now: what an app may reach its own host on */
    public @NonNull PublicPorts publicPorts() {
        return this.publicPorts.get();
    }

    /**
     * The whole policy table as the kernel renders it, isolation and accounting alike: the one listing the
     * destination reader takes per minute.
     *
     * AIDEV-NOTE: deliberately WITHOUT the table lock. It reads, so it cannot race a mutation into a wrong state, and
     * a listing that takes long must never hold a deploy's apply behind it.
     *
     * @return the listing, null when the table does not exist
     * @throws IOException when nft fails for any reason other than absence, enforcement off included
     */
    public @Nullable String listTable() throws IOException {
        if (!isEnabled()) {
            throw new IOException("per-workload network policy is not enforced on this host"
                + " (security.nftables_enabled is off)");
        }
        NftRunner.Result listed = this.runner.run(List.of("list", "table", "inet", table()), null);
        if (!listed.ok()) {
            if (listed.failureText().contains("No such file or directory")) {
                return null;
            }
            throw new IOException("Could not list the policy table (exit " + listed.exitCode() + "): "
                + listed.failureText());
        }
        return listed.stdout();
    }

    /**
     * Applies (or re-applies) one network's flow accounting (FlowAccounting), a transaction of its own beside the
     * isolation chains, never inside one; the next listing is its read-back.
     *
     * @throws IOException when enforcement is off or nft refuses
     */
    public void account(@NonNull WorkloadNetwork network) throws IOException {
        requireEnabled(network.name());
        accounting(FlowAccounting.ruleset(table(), network), "nft rejected the flow accounting of '" + network.name()
            + "'");
    }

    /**
     * Removes one network's flow accounting, whatever of it the kernel holds: one transaction that declares each of
     * its chains and sets (a no-op for one that exists) and deletes it, so no listing is needed first and nothing
     * absent fails it. An absent table is declared too, and the teardown's removeTableIfEmpty deletes it again.
     *
     * @param key the network's chain key ({@link #chainKey})
     * @throws IOException when nft refuses
     */
    public void stopAccounting(@NonNull String key) throws IOException {
        accounting(FlowAccounting.removal(table(), key), "Could not remove the flow accounting of '" + key + "'");
    }

    /** Runs one accounting transaction under the table lock; its refusal names what it was for. */
    private void accounting(@NonNull String transaction, @NonNull String refusal) throws IOException {
        this.chains.exclusively(() -> {
            NftRunner.Result applied = this.runner.run(List.of("-f", "-"), transaction);
            if (!applied.ok()) {
                throw new IOException(refusal + " (exit " + applied.exitCode() + "): " + applied.failureText());
            }
            return null;
        });
    }

    /**
     * The refusal that distinguishes this applier from {@link NftService}: a tenant
     * workload does not start unprotected.
     *
     * AIDEV-NOTE: there is deliberately NO host-level
     * "operator-only install, enforcement off" escape from this refusal. The declared
     * posture mechanism already exists one level up ({@code NetworkPosture}, chosen
     * per KIND where the kind builds its driver, never tenant-reachable): a workload
     * that legitimately needs no per-workload policy declares SHARED_BRIDGE there and
     * never reaches this class. Any host-level off-switch would be a second, wider
     * spelling of the same thing that also disarms the kinds that DID declare
     * PRIVATE, which is exactly the silent fallback workload isolation exists to
     * forbid. Tests run the production applier against a real nftables in a private
     * namespace instead ({@code PrivateNetns} in browserTest).
     *
     * @param workload named in the refusal so the operator knows what did not deploy
     * @throws IsolationUnenforceable when kernel enforcement is switched off on this host
     */
    public void requireEnabled(@NonNull String workload) throws IOException {
        if (!isEnabled()) {
            throw new IsolationUnenforceable("REFUSED to deploy '" + workload + "': per-workload network"
                + " policy is not enforceable on this host (security.nftables_enabled is off)."
                + " A tenant workload that starts without it can reach the host, the cloud"
                + " metadata service and every other container on the daemon, so it does not"
                + " start at all. Enable nftables enforcement (passwordless sudo for nft) or"
                + " run this workload on a host that has it.");
        }
    }

    /**
     * Apply (or re-apply, idempotently) the deny policy for one workload network and
     * VERIFY it landed.
     *
     * @throws IOException when enforcement is off, nft refuses, or the chains read back
     *                     without a rule we just applied
     */
    public void apply(@NonNull WorkloadNetwork network, @NonNull Egress egress)
            throws IOException {
        requireEnabled(network.name());
        writeChains(this.chains, refusalFor(network.name()), workloadChains(network.name(), forwardRules(network, egress),
            inputRules(network, egress)));
    }

    /**
     * Apply (or re-apply) the rules of a network that may reach ONE address and port and nothing else (a Borg helper
     * reaching its repository), and VERIFY they landed: {@link #reachingRules} for the forward and the input hook.
     *
     * @throws IOException when enforcement is off, nft refuses, or the chains read back without a rule
     */
    public void applyReaching(@NonNull WorkloadNetwork network, @NonNull InetSocketAddress destination)
            throws IOException {
        requireEnabled(network.name());
        List<String> rules = reachingRules(network, destination);
        writeChains(this.chains, refusalFor(network.name()), workloadChains(network.name(), rules, rules));
    }

    /**
     * Reads a network that may reach one destination from the kernel, for {@link #keep}: what the isolation sweep
     * judges and mends a running helper's rules by, its destination read from the network's own labels.
     *
     * @throws IOException when enforcement is off, or the kernel cannot be READ at all
     */
    public @NonNull Reading readReaching(@NonNull WorkloadNetwork network, @NonNull InetSocketAddress destination)
            throws IOException {
        requireEnabled(network.name());
        List<String> rules = reachingRules(network, destination);
        return read(this.chains, refusalFor(network.name()), workloadChains(network.name(), rules, rules));
    }

    /**
     * THE rules of a network whose only destination is one IPv4 address and TCP port, the same for the forward hook
     * (through the server) and the input hook (the server itself): replies, that one destination, then nothing.
     *
     * AIDEV-NOTE: matched on the connection's ORIGINAL destination ({@code ct original}), because a destination
     * published by a container of the same server is rewritten to that container's address before the forward hook
     * sees it; the address and port the network was opened for are what the connection asked, rewritten or not.
     * IPv6 is dropped whole: the network is made without it, and a daemon handing it one gets no way out on it.
     *
     * @throws IllegalArgumentException when the destination is no resolved IPv4 address
     */
    public static @NonNull List<String> reachingRules(@NonNull WorkloadNetwork network,
                                                      @NonNull InetSocketAddress destination) {
        if (destination.getAddress() == null || destination.getAddress().getAddress().length != 4) {
            throw new IllegalArgumentException("A network reaching one destination takes a resolved IPv4 address, not "
                + destination);
        }
        String v4 = "ip saddr " + network.ipv4Subnet();
        List<String> rules = new ArrayList<>();
        rules.add("ct state established,related accept");
        rules.add(v4 + " meta l4proto tcp ct original ip daddr " + destination.getAddress().getHostAddress()
            + " ct original proto-dst " + destination.getPort() + " accept");
        rules.add(v4 + " drop");
        if (network.ipv6Subnet() != null) {
            rules.add("ip6 saddr " + network.ipv6Subnet() + " drop");
        }
        return List.copyOf(rules);
    }

    /**
     * Apply (or re-apply, idempotently) the rules of one network of one's own, keyed on its bridge, and VERIFY they
     * landed; the rules are written as the kernel lists them and given to nft without their quotes, which the
     * helper's character set refuses and nft does not need around an interface name.
     *
     * @throws IOException when enforcement is off, nft refuses, or the chains read back without a rule
     */
    public void applyOwn(@NonNull String bridge, @NonNull List<String> forward, @NonNull List<String> input)
            throws IOException {
        requireEnabled(bridge);
        writeChains(this.chains, refusalFor(bridge), workloadChains(bridge, forward, input));
    }

    /** @return whether a network of one's own's chains carry exactly its rules, read from the kernel */
    public boolean isEnforcedOwn(@NonNull String bridge, @NonNull List<String> forward, @NonNull List<String> input)
            throws IOException {
        requireEnabled(bridge);
        return read(this.chains, refusalFor(bridge), workloadChains(bridge, forward, input)).exact();
    }

    /** @return the two chains of one workload network, or of one's own keyed on its bridge: forward, then input */
    private static @NonNull List<Chain> workloadChains(@NonNull String name, @NonNull List<String> forward,
                                                       @NonNull List<String> input) {
        String key = chainKey(name);
        return List.of(new Chain(forwardChain(key), "forward", "priority -10", forward),
            new Chain(inputChain(key), "input", "priority -10", input));
    }

    /** @return how a refused write of one network's chains begins */
    private static @NonNull String refusalFor(@NonNull String name) {
        return "REFUSED to deploy '" + name + "'";
    }

    /**
     * One base chain this applier writes: its name, the hook it filters and that hook's priority, and its rules as the
     * kernel lists them.
     */
    private record Chain(@NonNull String name, @NonNull String hook, @NonNull String priority,
                         @NonNull List<String> rules) {
    }

    /**
     * The listed chain of one app as a whole nft ruleset of {@code table}'s bridge family: the shape the privileged
     * helper takes for that family and refuses in any other (NftHelperConfinementTest binds the two).
     */
    static @NonNull String listedRuleset(@NonNull String table, @NonNull String key, @NonNull List<String> forward) {
        return ruleset("bridge", table, List.of(listed(key, forward)));
    }

    /** @return an app's listed chain: the forward hook of the bridge family, before the bridge passes a frame on */
    private static @NonNull Chain listed(@NonNull String key, @NonNull List<String> forward) {
        return new Chain(listedChain(key), "forward", "priority -10", forward);
    }

    /** @return the one nft transaction writing base chains of one table: table, each chain flushed, then the rules */
    private static @NonNull String ruleset(@NonNull String family, @NonNull String table,
                                           @NonNull List<Chain> written) {
        String prefix = family + " " + table;
        StringBuilder ruleset = new StringBuilder();
        ruleset.append("add table ").append(prefix).append('\n');
        for (Chain chain : written) {
            ruleset.append("add chain ").append(prefix).append(' ').append(chain.name())
                .append(" { type filter hook ").append(chain.hook()).append(' ').append(chain.priority())
                .append(" ; policy accept ; }\n");
            ruleset.append("flush chain ").append(prefix).append(' ').append(chain.name()).append('\n');
        }
        for (Chain chain : written) {
            for (String rule : chain.rules()) {
                ruleset.append("add rule ").append(prefix).append(' ').append(chain.name())
                    .append(' ').append(asSent(rule)).append('\n');
            }
        }
        return ruleset.toString();
    }

    /**
     * A rule as it is sent, from how the kernel lists it: without the quotes around a name, and {@code !=} as nft's
     * other word for it. The privileged helper refuses both characters, and with them the whole ruleset
     * (VpnConnectionJourneyTest hands it a network's); nft reads the two alike.
     */
    private static @NonNull String asSent(@NonNull String rule) {
        return rule.replace("\"", "").replace(" != ", " ne ");
    }

    /**
     * Writes base chains of one table in one nft transaction and reads each back under the table lock.
     *
     * @return each chain's rules as the kernel lists them after the write, in the order written
     */
    private @NonNull List<List<String>> writeChains(@NonNull NftChains table, @NonNull String refusal,
                                                    @NonNull List<Chain> written) throws IOException {
        String ruleset = ruleset(table.family(), table(), written);

        // Apply and read-back under the table lock: a concurrent removeTableIfEmpty must
        // never delete the table between our write and our verify (see NftChains).
        return table.exclusively(() -> {
            NftRunner.Result applied = this.runner.run(List.of("-f", "-"), ruleset);
            if (!applied.ok()) {
                throw new IOException(refusal + ": nft rejected the network policy (exit " + applied.exitCode()
                    + "): " + applied.failureText());
            }
            List<List<String>> listed = new ArrayList<>();
            for (Chain chain : written) {
                listed.add(table.verify(refusal, chain.name(), chain.hook(), chain.rules()));
            }
            return List.copyOf(listed);
        });
    }

    // -- who may reach an app ------------------------------------------------------

    /**
     * Apply (or re-apply) the rules that keep every source a port does not let in from reaching it (PortReach): one
     * prerouting chain per app, before any daemon's port forwarding rewrites the packet, VERIFIED read back.
     *
     * AIDEV-NOTE: before the forwarding on purpose. Docker forwards a published port in its own nat table and Incus's
     * NAT proxy in its own, each at the destination-NAT priority (-100); this chain filters at -150 (nft lists it as
     * {@code mangle}), on the server's own port, so the same rule holds for both runtimes and for whatever address the
     * workload has behind it.
     *
     * @param key the app's chain key ({@link #chainKey})
     * @throws IOException when enforcement is off, nft refuses, or the chain reads back without a rule
     */
    public void applyReach(@NonNull String app, @NonNull String key, @NonNull List<String> prerouting)
            throws IOException {
        requireEnabled(app);
        writeChains(this.chains, "REFUSED to open the ports of '" + app + "'",
            List.of(new Chain(reachChain(key), "prerouting", "priority -150", prerouting)));
    }

    /** @return whether an app's reach chain carries exactly {@code prerouting}, read from the kernel */
    public boolean isEnforcedReach(@NonNull String app, @NonNull String key, @NonNull List<String> prerouting)
            throws IOException {
        requireEnabled(app);
        return this.chains.carriesExactly(reachChain(key), "prerouting", prerouting);
    }

    /**
     * Apply (or re-apply) the rules that let only what is listed reach a workload on the local network (PortReach):
     * one chain per app in the bridge family, filtering the frames the server's bridge passes to its card, VERIFIED.
     *
     * AIDEV-NOTE: the bridge family, because a bridged card's frames never meet the inet hooks unless the host loads
     * br_netfilter, which Hohenheim does not ask of a server (it would put every bridge of the host under iptables).
     *
     * @throws IOException when enforcement is off, nft refuses (a privileged helper older than version 20 refuses the
     *                     bridge family by name), or the chain reads back without a rule
     */
    public void applyListed(@NonNull String app, @NonNull String key, @NonNull List<String> forward)
            throws IOException {
        requireEnabled(app);
        writeChains(this.bridgeChains, "REFUSED to let only what is listed reach '" + app + "'",
            List.of(listed(key, forward)));
    }

    /** @return whether an app's listed chain carries exactly {@code forward}, read from the kernel */
    public boolean isEnforcedListed(@NonNull String app, @NonNull String key, @NonNull List<String> forward)
            throws IOException {
        requireEnabled(app);
        return this.bridgeChains.carriesExactly(listedChain(key), "forward", forward);
    }

    // -- what a guest on a daemon's own bridge may reach of its server ---------------

    /**
     * Apply (or re-apply) the input rules of one bridge an Incus daemon hands its guests out of, keyed on the bridge
     * and its subnets ({@link #bridgeInputRules}), VERIFIED read back; no forward chain, which the guests' NIC ACL is.
     *
     * @param network the bridge's subnets and gateway as the daemon reads them
     * @throws IOException when enforcement is off, nft refuses, or the chain reads back without a rule
     */
    public void applyBridgeInput(@NonNull WorkloadNetwork network, @NonNull String bridge) throws IOException {
        requireEnabled(network.name());
        writeChains(this.chains, bridgeInputRefusal(bridge), List.of(bridgeInputChain(network, bridge)));
    }

    /** @return whether a bridge's input chain carries exactly {@link #bridgeInputRules}, read from the kernel */
    public boolean isEnforcedBridgeInput(@NonNull WorkloadNetwork network, @NonNull String bridge) throws IOException {
        return readBridgeInput(network, bridge).exact();
    }

    /**
     * Reads a bridge's input chain from the kernel, for {@link #keep}.
     *
     * @throws IOException when enforcement is off, or the kernel cannot be READ at all
     */
    public @NonNull Reading readBridgeInput(@NonNull WorkloadNetwork network, @NonNull String bridge)
            throws IOException {
        requireEnabled(network.name());
        return read(this.chains, bridgeInputRefusal(bridge), List.of(bridgeInputChain(network, bridge)));
    }

    /** @return a bridge's input chain: the input hook, keyed on the bridge network's name */
    private @NonNull Chain bridgeInputChain(@NonNull WorkloadNetwork network, @NonNull String bridge) {
        return new Chain(inputChain(chainKey(network.name())), "input", "priority -10",
            bridgeInputRules(network, bridge));
    }

    /** @return how a refused write of a bridge's input chain begins */
    private static @NonNull String bridgeInputRefusal(@NonNull String bridge) {
        return "REFUSED to let the guests of '" + bridge + "' reach their server";
    }

    /** @return whether a bridge's input chain exists in the kernel at all, whatever it carries */
    public boolean hasBridgeInput(@NonNull String networkName) throws IOException {
        return this.chains.exists(inputChain(chainKey(networkName)));
    }

    /**
     * The input rules of a daemon's bridge: THE rule of what a workload may reach of its own server
     * ({@link #inputRules(WorkloadNetwork, Egress, PublicPorts, InetSocketAddress, String)}), as {@link Egress#OPEN}.
     *
     * AIDEV-NOTE: OPEN for the whole bridge, because guests of either egress share it: a guest declaring
     * {@link Egress#NONE} drops at its own NIC (the ACL's default egress action, which Incus applies in the bridge
     * family's input hook too), before this chain sees it (measured on daystrom 2026-12-08: such a guest reached no port
     * of its server's public address).
     */
    public @NonNull List<String> bridgeInputRules(@NonNull WorkloadNetwork network, @NonNull String bridge) {
        Function<WorkloadNetwork, @Nullable InetSocketAddress> reach = this.passDoors != null ? this.passDoors
            : this.doors.get();
        return inputRules(network, Egress.OPEN, this.publicPorts.get(), reach.apply(network), bridge);
    }

    // -- what reaches the server's own served folders --------------------------------------------------------------

    /** The chain of the server door: the input hook, the ports of the server's served folders (ServedFolders). */
    public static final String SERVER_DOOR = "server_door";

    /**
     * Apply (or re-apply) the server door, the first input firewall for a server's own services: the port its served
     * folders answer on from the ranges let in, dropped from everywhere else; VERIFIED read back. It rules that port
     * alone, no default-deny for the server: SSH, the panel and the proxy never pass it (RULINGS D2).
     *
     * @param input the door's rules ({@link #serverDoorRules})
     * @throws IOException when enforcement is off, nft refuses, or the chain reads back without a rule
     */
    public void applyServerDoor(@NonNull List<String> input) throws IOException {
        requireEnabled(SERVER_DOOR);
        writeChains(this.chains, SERVER_DOOR_REFUSAL, List.of(serverDoor(input)));
    }

    /** @return whether the server door carries exactly {@code input}, read from the kernel ({@link #readServerDoor}) */
    public boolean isEnforcedServerDoor(@NonNull List<String> input) throws IOException {
        return readServerDoor(input).exact();
    }

    /**
     * Reads the server door from the kernel: exact where it carries {@code input} alone, or below the lines the
     * machine's own VPN client leads it with ({@link Reading#besideVpnClient}).
     *
     * @throws IOException when enforcement is off, or the kernel cannot be READ at all
     */
    public @NonNull Reading readServerDoor(@NonNull List<String> input) throws IOException {
        requireEnabled(SERVER_DOOR);
        return read(this.chains, SERVER_DOOR_REFUSAL, List.of(serverDoor(input)));
    }

    private static final String SERVER_DOOR_REFUSAL = "REFUSED to open the server door";

    /** @return the server door's chain: the input hook */
    private static @NonNull Chain serverDoor(@NonNull List<String> input) {
        return new Chain(SERVER_DOOR, "input", "priority -10", input);
    }

    /** Remove the server door, and the table once empty; like {@link #remove}, never asking for enforcement. */
    public void removeServerDoor() throws IOException {
        removeChain(this.chains, SERVER_DOOR);
    }

    /**
     * One way into the server door beside its ranges: a block let in only where it arrives on one interface, the VPN's
     * devices on the interface of the machine's own VPN client (ServedFolders).
     *
     * @param iface the interface the block must arrive on, {@code wt0}
     * @param range the block, written as its network, {@code 100.81.0.0/16}
     */
    public record Through(@NonNull String iface, @NonNull String range) {
    }

    /**
     * @return the server door's rules as the kernel lists them: {@code port} accepted from each range, IPv4 or IPv6
     *         by its spelling, then dropped from every other source
     */
    public static @NonNull List<String> serverDoorRules(int port, @NonNull List<String> ranges) {
        return serverDoorRules(port, ranges, List.of());
    }

    /**
     * @return the server door's rules as the kernel lists them: {@code port} accepted from each block of
     *         {@code through} arriving on its interface, then from each range, then dropped from every other source
     */
    public static @NonNull List<String> serverDoorRules(int port, @NonNull List<String> ranges,
                                                        @NonNull List<Through> through) {
        List<String> rules = new ArrayList<>();
        for (Through way : through) {
            rules.add("iifname \"" + way.iface() + "\" " + (way.range().indexOf(':') >= 0 ? "ip6" : "ip") + " saddr "
                + way.range() + " tcp dport " + port + " accept");
        }
        for (String range : ranges) {
            rules.add((range.indexOf(':') >= 0 ? "ip6" : "ip") + " saddr " + range + " tcp dport " + port + " accept");
        }
        rules.add("tcp dport " + port + " drop");
        return List.copyOf(rules);
    }

    /**
     * Remove an app's reach and listed chains, and each table once nothing is left in it; like {@link #remove}, a
     * removal never asks for enforcement, so an app stays deletable when it is off.
     *
     * @throws IOException when nft refuses, or a chain survives the delete
     */
    public void removeReach(@NonNull String key) throws IOException {
        removeReachChain(key);
        removeListedChain(key);
    }

    /** Remove an app's reach chain alone, and its table once empty; see {@link #removeReach}. */
    public void removeReachChain(@NonNull String key) throws IOException {
        removeChain(this.chains, reachChain(key));
    }

    /** Remove an app's listed chain alone, and its table once empty; see {@link #removeReach}. */
    public void removeListedChain(@NonNull String key) throws IOException {
        removeChain(this.bridgeChains, listedChain(key));
    }

    private void removeChain(@NonNull NftChains table, @NonNull String chain) throws IOException {
        if (!isEnabled()) {
            return;
        }
        table.exclusively(() -> {
            table.remove(chain);
            table.removeTableIfEmpty();
            return null;
        });
    }

    /** @return the name of an app's reach chain */
    public static @NonNull String reachChain(@NonNull String key) {
        return "pre_" + key;
    }

    /** @return the name of an app's listed chain, in the bridge family's table */
    public static @NonNull String listedChain(@NonNull String key) {
        return "lst_" + key;
    }

    /**
     * KERNEL-truth check for one workload network: whether both chains exist, are hooked,
     * and carry exactly the rules {@link #apply} would write for the given egress, in its
     * order. The answer comes from re-listing the chains through the runner -- never from
     * bookkeeping -- because a host reboot erases nftables state while Docker networks and
     * restart-policy containers come back on their own (measured on daystrom 2026-08-06:
     * after a reboot the unless-stopped container served traffic with
     * {@code nft list table inet hohenheim_net} answering "No such file or directory").
     *
     * AIDEV-NOTE: EXACTLY, not "carries every rule": the rules follow the host's stream
     * sites, so a port that stopped being served leaves an accept rule nothing expects. A
     * superset check read that chain as enforced and kept the port open to every app on
     * the host until its next deploy; the exact read hands it to the sweep's repair.
     *
     * @return false when a chain is absent, unhooked, or carries other rules than expected
     * @throws IOException when enforcement is off, or the kernel cannot be READ at all
     *                     (an unreadable kernel is "unverifiable", never "unenforced")
     */
    public boolean isEnforced(@NonNull WorkloadNetwork network, @NonNull Egress egress)
            throws IOException {
        return read(network, egress).exact();
    }

    /**
     * Reads one workload network's chains from the kernel, for {@link #keep}: {@link #isEnforced}'s read.
     *
     * @throws IOException when enforcement is off, or the kernel cannot be READ at all
     */
    public @NonNull Reading read(@NonNull WorkloadNetwork network, @NonNull Egress egress) throws IOException {
        requireEnabled(network.name());
        return read(this.chains, refusalFor(network.name()), workloadChains(network.name(),
            forwardRules(network, egress), inputRules(network, egress)));
    }

    // -- what a sweep keeps -----------------------------------------------------------------------------------------

    /**
     * What one sweep came to for one policy it read.
     *
     * AIDEV-NOTE: a closed set, judged by {@link #keep}. NOT_AS_WRITTEN and HELD are a kernel that, right after this
     * process wrote the chains in one transaction, lists them otherwise than written with every rule in them (rules
     * beside ours, another order, another rendering): no rewrite mends that. Written again at every sweep, that shape
     * was 13 apps "repaired" every five minutes on Gobelijn (2026-12-17, 541 rule handles renewed while every rule read
     * the same), and a real break could not be told from it: now it is said once and then held unwritten while the
     * kernel lists it the same. RETURNED is the other writer that comes LATER: the listing read back exact, and the
     * next sweep finds it again as it was before that write (Gobelijn's own VPN client, whose lines are now known
     * instead, VpnClientAccepts); said once, then held the same way.
     */
    public enum Kept {
        /**
         * The kernel listed every chain exactly as written, or below the lines the machine's own VPN client puts above
         * them ({@link VpnClientAccepts}); nothing was written.
         */
        ENFORCED,
        /** Written in one transaction and read back exactly as written. */
        REPAIRED,
        /**
         * Written, and read back with every rule yet otherwise than written: said now, not known as kept.
         */
        NOT_AS_WRITTEN,
        /**
         * Repaired at the last sweep, and listed again as before that repair with every rule in it: another writer puts
         * it back between sweeps; said now with its text, not written again, not known as kept.
         */
        RETURNED,
        /** As {@link #NOT_AS_WRITTEN} or {@link #RETURNED}, the kernel listing the same since: not written nor said. */
        HELD
    }

    /** @param difference what the kernel listed otherwise than written, chain by chain; empty when it did not */
    public record Keeping(@NonNull Kept kept, @NonNull String difference) {
    }

    /** One read of a policy's chains from the kernel, beside the rules the policy writes there. */
    public static final class Reading {

        private final @NonNull NftChains table;
        private final @NonNull String refusal;
        private final @NonNull List<Chain> written;

        /** Each written chain's rules as the kernel lists them, null for one absent or not hooked. */
        private final @NonNull List<@Nullable List<String>> listed;

        /** The machine's own VPN client's lines, asked only of a listing that is not exactly as written. */
        private final @NonNull Supplier<@Nullable VpnClientAccepts> client;

        /** {@link #listed} judged: below the VPN client's lines that lead a chain; null until first asked. */
        private @Nullable List<@Nullable List<String>> judged;

        private Reading(@NonNull NftChains table, @NonNull String refusal, @NonNull List<Chain> written,
                        @NonNull List<@Nullable List<String>> listed,
                        @NonNull Supplier<@Nullable VpnClientAccepts> client) {
            this.table = table;
            this.refusal = refusal;
            this.written = written;
            this.listed = listed;
            this.client = client;
        }

        /**
         * @return whether the kernel lists every chain hooked and carrying exactly its rules, in their order, perhaps
         *         below the lines the machine's own VPN client leads them with
         */
        public boolean exact() {
            return expected(this.written).equals(judged());
        }

        /**
         * @return whether the VPN client's lines lead a chain read exact: what arrives from the VPN passes these chains
         *         before any rule of Hohenheim's, the VPN's own rules deciding for it
         */
        public boolean besideVpnClient() {
            return exact() && !expected(this.written).equals(this.listed);
        }

        /** @return what the kernel lists otherwise than written, chain by chain; empty when it is exact */
        public @NonNull String difference() {
            return WorkloadNetworkPolicy.difference(this.written, judged());
        }

        /** @return each chain's rules as judged: below the VPN client's lines leading it, where they do */
        private @NonNull List<@Nullable List<String>> judged() {
            if (this.judged == null) {
                this.judged = judge(this.listed);
            }
            return this.judged;
        }

        /** @return a listing of these chains with the VPN client's lines leading each left out; asks for them once */
        private @NonNull List<@Nullable List<String>> judge(@NonNull List<@Nullable List<String>> listing) {
            if (expected(this.written).equals(listing)) {
                return listing;
            }
            VpnClientAccepts accepts = this.client.get();
            if (accepts == null) {
                return listing;
            }
            List<@Nullable List<String>> below = new ArrayList<>();
            for (int i = 0; i < this.written.size(); i++) {
                below.add(accepts.below(listing.get(i), this.written.get(i).hook()));
            }
            return below;
        }
    }

    /**
     * What this process learnt of one policy's chains at a write: what the kernel listed right after it where that was
     * not exactly as written (held), else what it listed just before a write that read back exact (repaired).
     */
    private record Listing(@NonNull List<List<String>> expected, @Nullable List<@Nullable List<String>> held,
                           @Nullable List<@Nullable List<String>> repaired) {
    }

    /**
     * Per policy (kernel, family, table, first chain): its listing around its last write.
     *
     * AIDEV-NOTE: in memory on purpose, as IsolationFindings keeps what it said: a restart says a held listing once
     * more, which is the right direction for a security boundary.
     */
    private static final ConcurrentHashMap<String, Listing> LISTINGS = new ConcurrentHashMap<>();

    /**
     * Keeps a read policy: written in one transaction where the kernel did not list it exactly, unless the kernel lists
     * it as it did right after this process's last write of the same rules, which a write does not change, or as it did
     * just before a last write that read back exact, which another writer then put back.
     *
     * AIDEV-NOTE: every other listing is ALWAYS written: a break is mended each time it is met, a hand-deleted rule
     * included. A held listing carries every rule (the write's read-back refuses one without, and a returned one is
     * judged so); the lines the machine's own VPN client leads a chain with are left out before any of this
     * (VpnClientAccepts), so they are neither a difference nor a reason to write.
     *
     * @throws IOException when nft refuses the write or the chains read back without a rule: the policy is not kept
     */
    public @NonNull Keeping keep(@NonNull Reading reading) throws IOException {
        String key = listingKey(reading.table, reading.written.getFirst().name());
        List<List<String>> expected = expected(reading.written);
        if (reading.exact()) {
            LISTINGS.remove(key);
            return new Keeping(Kept.ENFORCED, "");
        }
        List<@Nullable List<String>> now = reading.judged();
        Listing known = LISTINGS.get(key);
        if (known != null && known.expected().equals(expected)) {
            if (now.equals(known.held())) {
                return new Keeping(Kept.HELD, reading.difference());
            }
            if (now.equals(known.repaired()) && carriesEvery(reading.written, now)) {
                LISTINGS.put(key, new Listing(expected, now, null));
                sayListed(reading.refusal, reading.written, now, "puts back what the last repair took away");
                return new Keeping(Kept.RETURNED, reading.difference());
            }
        }
        List<@Nullable List<String>> after = reading.judge(new ArrayList<>(writeChains(reading.table,
            reading.refusal, reading.written)));
        if (expected.equals(after)) {
            LISTINGS.put(key, new Listing(expected, null, now));
            return new Keeping(Kept.REPAIRED, reading.difference());
        }
        LISTINGS.put(key, new Listing(expected, after, null));
        sayListed(reading.refusal, reading.written, after, "lists it otherwise than written right after the write");
        return new Keeping(Kept.NOT_AS_WRITTEN, difference(reading.written, after));
    }

    /** @return whether every written chain is listed with every one of its rules */
    private static boolean carriesEvery(@NonNull List<Chain> written, @NonNull List<@Nullable List<String>> listed) {
        for (int i = 0; i < written.size(); i++) {
            List<String> present = listed.get(i);
            if (present == null || !present.containsAll(written.get(i).rules())) {
                return false;
            }
        }
        return true;
    }

    /** @return the key of one policy's listings: this applier's kernel, the table, and the policy's first chain */
    private @NonNull String listingKey(@NonNull NftChains table, @NonNull String firstChain) {
        return this.runner.kernel() + ' ' + table.family() + ' ' + table() + ' ' + firstChain;
    }

    /** @return a read of the written chains from the kernel, each one's rules or null */
    private @NonNull Reading read(@NonNull NftChains table, @NonNull String refusal, @NonNull List<Chain> written)
            throws IOException {
        List<@Nullable List<String>> listed = new ArrayList<>();
        for (Chain chain : written) {
            listed.add(table.rules(chain.name(), chain.hook()));
        }
        return new Reading(table, refusal, written, listed, once(this.vpnClient));
    }

    /** @return each written chain's rules, in order */
    private static @NonNull List<List<String>> expected(@NonNull List<Chain> written) {
        List<List<String>> expected = new ArrayList<>();
        for (Chain chain : written) {
            expected.add(chain.rules());
        }
        return expected;
    }

    /** @return what the kernel lists otherwise than written, one clause per chain that differs */
    private static @NonNull String difference(@NonNull List<Chain> written,
                                              @NonNull List<@Nullable List<String>> listed) {
        List<String> clauses = new ArrayList<>();
        for (int i = 0; i < written.size(); i++) {
            Chain chain = written.get(i);
            List<String> present = listed.get(i);
            if (present == null) {
                clauses.add("chain " + chain.name() + " is absent or not hooked into " + chain.hook());
            } else if (!present.equals(chain.rules())) {
                List<String> missing = new ArrayList<>(chain.rules());
                missing.removeAll(present);
                List<String> unexpected = new ArrayList<>(present);
                unexpected.removeAll(chain.rules());
                clauses.add("chain " + chain.name() + (missing.isEmpty() && unexpected.isEmpty()
                    ? " lists its rules in another order or number"
                    : (missing.isEmpty() ? "" : " lacks " + missing) + (unexpected.isEmpty() ? "" : " carries "
                        + unexpected)));
            }
        }
        return String.join("; ", clauses);
    }

    /** Logs the written and the listed rules of each chain that differs, the two texts beside each other. */
    private static void sayListed(@NonNull String refusal, @NonNull List<Chain> written,
                                  @NonNull List<@Nullable List<String>> listed, @NonNull String what) {
        for (int i = 0; i < written.size(); i++) {
            Chain chain = written.get(i);
            if (!chain.rules().equals(listed.get(i))) {
                Blast.log("WORKLOAD POLICY: the kernel", what, "in chain", chain.name(), "("
                    + refusal.substring(refusal.indexOf('\'')) + "); it is not written again while it lists it so."
                    + "\nwritten:\n  " + String.join("\n  ", chain.rules()) + "\nlisted:\n  " + (listed.get(i) == null
                    ? "(absent or not hooked)" : String.join("\n  ", listed.get(i))));
            }
        }
    }

    /**
     * Remove a workload's chains AND the table once nothing is left in it, VERIFIED absent
     * afterwards; a policy that was never applied is an observed no-op.
     *
     * @throws IOException when nft refuses, or a chain survives the delete
     */
    public void remove(@NonNull String networkName) throws IOException {
        // AIDEV-NOTE: removal deliberately does NOT requireEnabled, and that is a
        // correctness property, not a convenience. Teardown must never depend on nft
        // being runnable, or a workload deployed while the host enforced becomes
        // UNDELETABLE the moment enforcement is switched off (or the host loses
        // passwordless sudo): destroy walks through here, so the refusal propagated all
        // the way up to "you cannot delete this record". With enforcement off there is no
        // nft to run and nothing to remove; chains applied before a switch-off linger
        // until reboot or re-enable, and they only ever DROP traffic from a now-gone
        // subnet, so lingering is safe. Found 2026-08-07 while lowering the stack tier:
        // the deleted StackDeployer carried a per-tier workaround for exactly this, which
        // means every OTHER tier (instances, sites, databases, previews, builds) had the
        // bug and no workaround.
        if (!isEnabled()) {
            return;
        }
        String key = chainKey(networkName);
        this.chains.exclusively(() -> {
            for (String chain : List.of(forwardChain(key), inputChain(key))) {
                this.chains.remove(chain);
            }
            LISTINGS.remove(listingKey(this.chains, forwardChain(key)));
            // AIDEV-NOTE: the network's flow accounting goes with it, so an app's accounting disappears with the app
            // and the table can still empty. Its failure is logged, never thrown: teardown never waits on counting,
            // and the table then keeps it until the isolation sweep's reconcile removes what no network expects.
            try {
                stopAccounting(key);
            } catch (IOException uncounted) {
                Blast.log("WORKLOAD POLICY: the flow accounting of", networkName, "stays until the next sweep -",
                    uncounted.getMessage());
            }
            // AIDEV-NOTE: removal used to stop at the chains, so the table outlived every
            // workload it ever held -- one empty hohenheim_net_<namespace> per namespace,
            // forever (two were found and removed by hand on daystrom 2026-08-23). This only
            // fires when the table has nothing left in it, so the OTHER owner of this same
            // table (ProcessNetworkPolicy, keyed on uids) keeps its chains and a live
            // namespace's table survives. The whole removal runs under the table lock, so a
            // deploy cannot land between the emptiness check and the delete.
            this.chains.removeTableIfEmpty();
            return null;
        });
    }

    /** @return the nft chain identifier suffix for a Docker network name */
    public static @NonNull String chainKey(@NonNull String networkName) {
        StringBuilder key = new StringBuilder(networkName.length());
        for (int i = 0; i < networkName.length(); i++) {
            char c = networkName.charAt(i);
            boolean safe = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9') || c == '_';
            key.append(safe ? c : '_');
        }
        return key.toString();
    }

    public static @NonNull String forwardChain(@NonNull String key) {
        return "fwd_" + key;
    }

    public static @NonNull String inputChain(@NonNull String key) {
        return "inp_" + key;
    }

    /**
     * The forward-hook rules: what the workload may send THROUGH the host.
     *
     * AIDEV-NOTE: order is the policy. Established/related first, or the reply leg of an
     * inbound connection to a published port dies. The workload's OWN subnet is accepted
     * before the RFC1918 denies, because that subnet sits inside 172.16/12 and would
     * otherwise be denied to itself. With {@link Egress#OPEN} everything not named here
     * falls through to the chain's accept policy; {@link Egress#NONE} appends a final
     * saddr-scoped drop so nothing the workload initiates leaves at all -- the kind
     * DECLARES which, there is no ambient default.
     */
    static @NonNull List<String> forwardRules(@NonNull WorkloadNetwork network,
                                              @NonNull Egress egress) {
        List<String> rules = new ArrayList<>();
        rules.add("ct state established,related accept");
        rules.add("ip saddr " + network.ipv4Subnet() + " ip daddr " + network.ipv4Subnet()
            + " accept");
        for (String denied : TenantNetworkRanges.DENIED_V4) {
            rules.add("ip saddr " + network.ipv4Subnet() + " ip daddr " + denied + " drop");
        }
        String v6 = network.ipv6Subnet();
        if (v6 != null) {
            rules.add("ip6 saddr " + v6 + " ip6 daddr " + v6 + " accept");
            for (String denied : TenantNetworkRanges.DENIED_V6) {
                rules.add("ip6 saddr " + v6 + " ip6 daddr " + denied + " drop");
            }
        }
        if (egress == Egress.NONE) {
            rules.add("ip saddr " + network.ipv4Subnet() + " drop");
            if (v6 != null) {
                rules.add("ip6 saddr " + v6 + " drop");
            }
        }
        return List.copyOf(rules);
    }

    /**
     * The input-hook rules for this applier's host: what the workload may send TO THE HOST
     * ITSELF.
     *
     * @return the rules {@link #apply} writes into the input chain, in its order
     */
    public @NonNull List<String> inputRules(@NonNull WorkloadNetwork network, @NonNull Egress egress) {
        Function<WorkloadNetwork, @Nullable InetSocketAddress> reach = this.passDoors != null ? this.passDoors
            : this.doors.get();
        return inputRules(network, egress, this.publicPorts.get(), reach.apply(network));
    }

    /**
     * The input-hook rules: what the workload may send TO THE HOST ITSELF.
     *
     * AIDEV-NOTE: the bridge gateway IS the host and must remain denied, even on proxy
     * ports. OPEN egress may reach the host's public ports through a public destination:
     * otherwise moving a public service onto this host breaks its existing consumers
     * in containers on the same host (the Microcopy move, an app sending mail through the
     * host's mail server's stream site on 587). Those are exactly the ports the proxy
     * serves the whole internet ({@link PublicPorts}), with their authentication and access
     * controls, never the private admin port or any other host port.
     * NONE egress gets no exception. Docker's embedded resolver lives INSIDE the
     * container at 127.0.0.11, so container DNS does not traverse this hook.
     *
     * AIDEV-NOTE: the sandbox door is the one private exception: a network whose app holds a sandbox budget reaches
     * exactly the door's address on exactly its port, accepted right after the reply leg so no host deny below can
     * take it, and it goes the moment the door names the network no more (the sweep's exact check sees the accept
     * nothing expects). IPv4 alone: the door listens on an IPv4 address.
     *
     * @param door the sandbox door this network reaches, null for none
     */
    static @NonNull List<String> inputRules(@NonNull WorkloadNetwork network, @NonNull Egress egress,
                                           @NonNull PublicPorts ports, @Nullable InetSocketAddress door) {
        return inputRules(network, egress, ports, door, null);
    }

    /**
     * THE rule of what a tenant workload may reach of its own server, for a Docker app's network and an Incus daemon's
     * bridge alike: the reply leg, the sandbox door, the names and addresses the daemon's bridge serves itself, the
     * proxy's public ports on a public destination, and nothing else.
     *
     * AIDEV-NOTE: the input hook IS "destination local to the host": every address the server holds (bridge, local
     * network, public, tailnet, IPv4 and IPv6) reaches it, so no address is listed. A bridge's rules are keyed on its
     * interface as well as its subnets and end in a drop of everything else arriving on it, so a guest sending from an
     * address outside its subnet (link-local, spoofed) reaches nothing either. The bridge's own services are exactly
     * what Incus's own input chain admits on it ({@code inet incus in.<bridge>}, read on daystrom 2026-12-08): DNS on
     * any of the host's addresses, DHCP, DHCPv6, the ICMP errors, router and neighbour discovery and MLD reports, each
     * keyed on the interface alone as Incus keys them, so a guest's link-local source passes; and ping (echo requests
     * on both families), which Incus's own chain passes by its accept policy and guests test their network with. A
     * Docker network has none, its resolver living inside the container.
     * @param bridge the interface of a daemon's bridge the network is, null for a Docker network
     */
    static @NonNull List<String> inputRules(@NonNull WorkloadNetwork network, @NonNull Egress egress,
                                           @NonNull PublicPorts ports, @Nullable InetSocketAddress door,
                                           @Nullable String bridge) {
        String on = bridge == null ? "" : "iifname \"" + bridge + "\" ";
        String v4 = on + "ip saddr " + network.ipv4Subnet();
        String v6Subnet = network.ipv6Subnet();
        String v6 = v6Subnet == null ? null : on + "ip6 saddr " + v6Subnet;
        List<String> rules = new ArrayList<>();
        rules.add("ct state established,related accept");
        if (door != null && door.getAddress() != null && door.getAddress().getAddress().length == 4) {
            rules.add(v4 + " ip daddr " + door.getAddress().getHostAddress()
                + " tcp dport " + door.getPort() + " accept");
        }
        if (bridge != null) {
            for (String transport : List.of("tcp", "udp")) {
                rules.add(on + transport + " dport 53 accept");
            }
            for (String type : List.of("destination-unreachable", "time-exceeded", "parameter-problem",
                    "echo-request")) {
                rules.add(on + "icmp type " + type + " accept");
            }
            rules.add(on + "udp dport 67 accept");
            if (v6 != null) {
                for (String type : List.of("destination-unreachable", "packet-too-big", "time-exceeded",
                        "parameter-problem", "echo-request", "nd-router-solicit", "nd-neighbor-solicit",
                        "nd-neighbor-advert", "mld2-listener-report")) {
                    rules.add(on + "icmpv6 type " + type + " accept");
                }
                rules.add(on + "udp dport 547 accept");
            }
        }
        if (egress == Egress.OPEN) {
            rules.add(v4 + " ip daddr " + network.ipv4Subnet() + " drop");
            if (v6 != null) {
                rules.add(v6 + " ip6 daddr " + v6Subnet + " drop");
            }
            // Refuse private, loopback, unspecified, shared, benchmarking and multicast
            // destinations before the public-port exception, including the OWN gateway.
            for (String range : TenantNetworkRanges.HOST_DENIED_V4) {
                rules.add(v4 + " ip daddr " + range + " drop");
            }
            publicPortAccepts(rules, v4, v6, "tcp", ports.tcp());
            publicPortAccepts(rules, v4, v6, "udp", ports.udp());
        }
        rules.add(v4 + " drop");
        if (v6 != null) {
            rules.add(v6 + " drop");
        }
        if (bridge != null) {
            rules.add(on + "drop");
        }
        return List.copyOf(rules);
    }

    /** One accept per port of one transport, IPv4 then IPv6 towards global unicast only. */
    private static void publicPortAccepts(@NonNull List<String> rules, @NonNull String v4, @Nullable String v6,
                                          @NonNull String transport, @NonNull List<Integer> ports) {
        for (Integer port : ports) {
            rules.add(v4 + " " + transport + " dport " + port + " accept");
            if (v6 != null) {
                rules.add(v6 + " ip6 daddr 2000::/3 " + transport + " dport " + port + " accept");
            }
        }
    }

}
