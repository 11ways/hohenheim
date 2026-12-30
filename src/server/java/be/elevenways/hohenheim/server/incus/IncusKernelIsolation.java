package be.elevenways.hohenheim.server.incus;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.HostTrustSlot;
import be.elevenways.hohenheim.instance.GuestNetworkMode;
import be.elevenways.hohenheim.server.host.HostAdmission;
import be.elevenways.hohenheim.server.runtime.IncusDefinitions;
import be.elevenways.hohenheim.server.runtime.NetworkCard;
import be.elevenways.hohenheim.server.security.IpLiterals;
import be.elevenways.hohenheim.server.security.NftRunner;
import be.elevenways.hohenheim.server.security.PublicPorts;
import be.elevenways.hohenheim.server.security.TenantNetworkRanges;
import be.elevenways.hohenheim.server.security.VpnClientAccepts;
import be.elevenways.hohenheim.server.security.WorkloadNetwork;
import be.elevenways.hohenheim.server.security.UnverifiedChain;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * KERNEL-truth verification of the Incus tier's isolation: what {@code nft} on the
 * daemon's own host actually carries for the live tap of every NIC, not what the daemon
 * says it configured.
 *
 * AIDEV-NOTE: this class exists because {@link IncusNetworkPolicy}'s read-back verifies
 * the DAEMON'S CONFIGURATION, and on 2026-08-05 those two facts were observed to
 * disagree on daystrom: after an unexpected guest reset incusd restarted QEMU in place,
 * the NIC teardown failed ("Failed to detach interface ... invalid argument") and the
 * restarted VM's live tap carried no reject rules at all, while {@code incus config
 * show} still reported {@code security.acls: hohenheim-isolation} and the ACL still read
 * back with every tenant-range reject. The VM reached its peer AND the host. Verified
 * live: config isolated, {@code table bridge incus} empty, ping 0% loss both ways.
 *
 * AIDEV-NOTE: the upstream mechanics, read out of incus v7.3.0 (the newest release; the
 * code is byte-identical on main as of 2026-08-05, so this is NOT a version-gated
 * bridge and upgrading does not fix it). {@code nicBridged.postStop} detaches the tap
 * BEFORE it removes the firewall chains, and returns on the detach error, so a failed
 * detach skips {@code removeFilters} entirely. Every generated rule is scoped to the tap
 * name ({@code iifname "tapXXXX"}) while the chains are named after instance+device and
 * carry {@code policy accept} -- so a chain surviving a failed teardown still names the
 * DEAD tap, the restarted workload's new tap matches nothing, and the accept policy
 * wins. That is why this verifier keys on the CURRENT tap name and not on chain
 * existence: a table full of rules for a tap that no longer exists is the failure mode,
 * and counting rules would report success.
 *
 * AIDEV-NOTE: the runner is obtained through {@link NftRunner#forHost} -- the same lane
 * HostPreflight and WorkloadNetworkPolicy use -- and NEVER falls back to the controller's
 * own nft. Running the controller's nft and calling it a verification is precisely the
 * defect NftRunner's own note names.
 *
 * AIDEV-NOTE: the REPAIR lever is per-instance on purpose -- a shared-ACL bump reloads
 * every workload on the daemon and fails outright when any neighbour's NIC is mid
 * transition, which would let one tenant's churn get another tenant STOPPED. See
 * {@link #enforce} for the three levers that were measured and the numbers.
 *
 * AIDEV-NOTE: an Incus daemon addressed over https is verifiable exactly when its record
 * declares a TRUSTED ssh admin lane (M074 gave the ssh trust its own columns, so the TLS
 * pin no longer occupies them). A host without one, or with one that is unconfirmed or
 * quarantined, makes {@link #available} answer false, and every caller must treat that as
 * "not verified" -- never as "verified fine". Refusing to answer is not evidence of a
 * leak, which is why an unverifiable host is reported every sweep and never stopped.
 *
 * AIDEV-NOTE: since 2026-08-07 the lane is only optional for a host that does NOT accept
 * tenant workloads. {@link HostAdmission#requireKernelTruth} makes it a placement and
 * admit REQUIREMENT for any posture other than trusted_only, proven by the preflight
 * probe actually transacting on the daemon host's kernel -- a locally addressed daemon
 * satisfies it through {@link NftRunner.Sudo} and needs no ssh at all.
 *
 * AIDEV-NOTE: the same lane writes and reads the one thing the ACL cannot say: what a guest may reach of its server
 * ITSELF ({@link #enforceHostInput}). The ACL rejects the private ranges, so a guest reached every port of its server's
 * PUBLIC addresses (ssh, the panel, SFTP, the Incus API; measured on daystrom 2026-12-08); the bridge's input chain
 * ({@link WorkloadNetworkPolicy#bridgeInputRules}) holds the rule Docker apps keep. Its gate is this lane, never
 * {@code security.nftables_enabled}: the Incus tier's kernel requirement is the lane (HostAdmission.requireKernelTruth),
 * and a host whose kernel cannot be read stays unverifiable, as for the ACL. The chain is written only on the bridges
 * this controller manages (the default profile's network and its own extra bridge), and there for the whole bridge.
 *
 * AIDEV-NOTE: a chain that cannot be read, written or verified NEVER stops a guest and never refuses a start: before
 * the chain every guest reached its server's ports, so a guest running without it is no worse off than before, while
 * a stopped guest is an outage of Hohenheim's own doubt. Its trouble is logged once per change of the step that failed,
 * tried again after {@link #HOST_INPUT_RETRY}'s wait, and said exactly once: by the first sweep whose report carries
 * it, wherever it was met (a start, a release, a sweep cut short); every bridge is judged once per verifier.
 *
 * AIDEV-NOTE: every controller sharing a daemon writes its own chain for the same bridge in its own table, and a
 * packet must pass all of them: the strictest wins, which is why a chain goes once no guest of this controller sits
 * on its bridge any more ({@link #releaseHostInput}, at a destroy and at every sweep, so a release that could not run
 * heals).
 */
public final class IncusKernelIsolation {

    /** Incus's own bridge-filter table; the daemon owns it and rewrites it per device. */
    public static final String TABLE = "incus";

    /**
     * The NIC device key toggled to make the daemon re-apply THIS instance's filters.
     *
     * AIDEV-NOTE: chosen because it is a semantic NO-OP. {@code false} is the daemon's
     * own default for it, so the generated ruleset is byte-identical whether the key is
     * present or absent (measured on daystrom 2026-08-05: a 36-line diff of the
     * instance's chains with and without it came back empty). What changes is only
     * whether the device config differs from what the daemon last applied, which is the
     * one thing {@code devicesUpdate} keys on. It never touches {@code security.acls}, so
     * the NIC never stops declaring isolation -- there is no window, not even a short
     * one, in which the workload's declared policy is weaker.
     */
    public static final String REAPPLY_KEY = "security.acls.default.egress.logged";

    /**
     * The wait after a bridge's chain could not be read, written or verified, by the failures in a row: the first is
     * under the sweep's five minutes, so the next sweep tries again.
     */
    static final Backoff HOST_INPUT_RETRY = Backoff.exponential(Duration.ofMinutes(4), 2, Duration.ofHours(1));

    /** The troubles of the servers' input chains, by daemon and subject, shared by every verifier of this process. */
    private static final Map<TroubleKey, HostInputTrouble> HOST_INPUT_TROUBLES = new ConcurrentHashMap<>();

    /** The instance path prefix an ACL's {@code used_by} names a guest with. */
    private static final String INSTANCES_PATH = "/1.0/instances/";

    private final @NonNull IncusClient incus;
    private final @Nullable NftRunner runner;
    private final @NonNull Supplier<PublicPorts> ports;

    /** The lines the VPN client Hohenheim runs on the daemon's machine puts above its chains (VpnClientAccepts). */
    private final @NonNull Supplier<@Nullable VpnClientAccepts> vpnClient;

    /** The daemon this verifier talks to, the key its bridges' troubles are kept under. */
    private final @NonNull String daemon;

    /** This verifier's verdict per bridge, so one pass judges each bridge once whatever the result. */
    private final @NonNull Map<String, BridgeInput> hostInputJudged = new LinkedHashMap<>();

    /** The troubles this verifier handed out with a workload's {@link HostInput}, which {@link #unsaidHostInput} skips. */
    private final @NonNull Set<TroubleKey> hostInputReturned = new LinkedHashSet<>();

    /** The bridges this controller manages on the daemon, read once per verifier; null when that read failed. */
    private @Nullable List<String> managed;
    private boolean managedRead;

    /**
     * AIDEV-NOTE: TEST SEAM and the only one, the {@code WorkloadNetworkPolicy
     * .overrideForTest} precedent exactly. It is no longer needed to reach a REMOTE
     * daemon's kernel -- since M074 a host record carries its own pinned ssh admin lane
     * and IncusKernelIsolationLiveTest drives daystrom through that PRODUCTION path. What
     * it remains good for is pointing the verifier at a kernel the record does not name
     * (a lane-less host fixture, an injected failing runner); a test that uses it is
     * proving the MECHANISM, never the deployment.
     */
    private static volatile @Nullable NftRunner runnerOverride;

    public IncusKernelIsolation(@NonNull IncusClient incus, @Nullable NftRunner runner) {
        this(incus, runner, PublicPorts::web);
    }

    /** @param ports the public ports of the daemon's machine, what its guests may reach of it */
    public IncusKernelIsolation(@NonNull IncusClient incus, @Nullable NftRunner runner,
                                @NonNull Supplier<PublicPorts> ports) {
        this(incus, runner, ports, () -> null);
    }

    /** @param vpnClient the lines the VPN client Hohenheim runs on the daemon's machine puts above its chains */
    private IncusKernelIsolation(@NonNull IncusClient incus, @Nullable NftRunner runner,
                                 @NonNull Supplier<PublicPorts> ports,
                                 @NonNull Supplier<@Nullable VpnClientAccepts> vpnClient) {
        this.incus = incus;
        this.runner = runner;
        this.ports = ports;
        this.vpnClient = vpnClient;
        this.daemon = incus.transport().describe();
    }

    /** @param runner the nft lane every verifier uses, or null to restore production */
    public static void overrideRunnerForTest(@Nullable NftRunner runner) {
        runnerOverride = runner;
    }

    /**
     * The verifier for one inventoried Incus host.
     *
     * @throws IllegalArgumentException when the record does not declare the incus runtime
     */
    public static @NonNull IncusKernelIsolation forHost(@NonNull Row server) {
        // The proxy's own machine serves its stream ports too; a daemon over https is another machine (PublicPorts).
        return new IncusKernelIsolation(IncusClients.forHost(server), runnerFor(server),
            IncusEndpoint.of(server).https() ? PublicPorts::web : PublicPorts::ofProxyHost,
            WorkloadNetworkPolicy.vpnClientOf(server));
    }

    /**
     * The nft lane that provably reaches the DAEMON'S kernel, or null when the record
     * offers none.
     *
     * A unix-socket endpoint means the daemon runs on this machine, so the local sudo
     * runner is that daemon's kernel. An https endpoint needs a declared ssh lane; the
     * local runner would be the controller's kernel and would verify nothing.
     */
    static @Nullable NftRunner runnerFor(@NonNull Row server) {
        NftRunner installed = runnerOverride;
        if (installed != null) {
            return installed;
        }
        if (!IncusEndpoint.of(server).https()) {
            return new NftRunner.Sudo();
        }
        if (!HostModel.hasSshLane(server)) {
            return null;
        }
        // The lane must be TRUSTED before it is used, on the ssh slot's own terms: an
        // unconfirmed or quarantined admin lane is not a kernel we may believe. The
        // refusal is swallowed into "unavailable" on purpose -- an unusable lane leaves
        // the host UNVERIFIABLE, which is the honest verdict, never "verified fine".
        try {
            HostAdmission.requireTrustedSlot(server, HostTrustSlot.SSH);
        } catch (RuntimeException untrusted) {
            return null;
        }
        return NftRunner.forHost(server);
    }

    /** @return whether kernel truth can be READ for this host at all */
    public boolean available() {
        return this.runner != null;
    }

    /**
     * The same question as {@link #available()} asked of a RECORD, without contacting the
     * daemon: gates run on hosts whose Incus client may not even be constructible.
     *
     * It answers whether a lane is DECLARED and trusted, never whether it works -- that
     * is what the preflight probe is for.
     */
    public static boolean laneAvailable(@NonNull Row server) {
        return kernelRunner(server) != null;
    }

    /** The nft lane this host's kernel truth is read through, or null when it declares none. */
    public static @Nullable NftRunner kernelRunner(@NonNull Row server) {
        return runnerFor(server);
    }

    /** What one workload's isolation looks like in the kernel; empty {@code missing} = enforced. */
    public record Divergence(@NonNull String handle, @NonNull List<String> taps,
                             @NonNull List<String> missing) {

        public boolean enforced() {
            return this.missing.isEmpty();
        }

        /** The operator-facing sentence; never a bare count. */
        public @NonNull String describe() {
            return "'" + this.handle + "' live taps " + this.taps + " are missing kernel"
                + " isolation rules: " + this.missing;
        }
    }

    /**
     * The daemon named no live host interface for a workload it is running.
     *
     * AIDEV-NOTE: its own type because it is NOT an unreadable kernel, and conflating the
     * two is what let a real hole go unjudged. An unreadable kernel is the host REFUSING TO
     * ANSWER, which is never evidence of a leak and never grounds to stop anything. This is
     * the daemon ANSWERING, with an answer that cannot be true of a running workload: incus
     * keeps the host interface name in {@code volatile.<nic>.host_name}, and the very
     * teardown race this whole verifier exists for is one that leaves that key stale or
     * absent while a tap is still attached in the kernel. So the guest can be on the wire,
     * reaching its peers, while the sweep declines to judge it -- silently, forever, every
     * five minutes. Treated as a DIVERGENCE, it gets the same repair-then-contain walk as
     * any other: the device reload rebuilds the NIC and the accounting with it, and a
     * workload the daemon still cannot name afterwards is stopped like any unisolatable one.
     */
    public static final class NoLiveInterface extends IOException {
        NoLiveInterface(@NonNull String message) {
            super(message);
        }
    }

    /**
     * Read the kernel and report which tenant-range rules are missing for the workload's
     * CURRENT taps.
     *
     * @throws NoLiveInterface when the daemon names no live interface for the workload
     * @throws IOException when no kernel lane exists, or nft cannot be read -- an
     *                     unreadable kernel is never a pass
     */
    public @NonNull Divergence inspect(@NonNull String handle) throws IOException {
        NftRunner nft = this.runner;
        if (nft == null) {
            throw new IOException("REFUSED to report on '" + handle + "': this Incus host is"
                + " addressed over https and its record declares no TRUSTED ssh admin lane"
                + " (missing ssh target, unconfirmed host key, or quarantined), so hohenheim"
                + " cannot read the daemon host's nftables. Running the controller's own nft"
                + " here would verify the wrong kernel.");
        }
        Map<String, Object> instance = this.incus.instance(handle);
        if (isolatedNics(instance).isEmpty() && mainNicOutsideAcl(instance)) {
            // A guest whose main NIC is on the local network or a network of one's own carries no tap these rules
            // belong on: the LAN is outside every managed network, and an own network's host rules isolate its cards.
            return new Divergence(handle, List.of(), List.of());
        }
        List<String> taps = liveTaps(instance);
        if (taps.isEmpty()) {
            throw new NoLiveInterface("REFUSED to report on '" + handle + "': the daemon names"
                + " no live host interface for any of its NICs, so there is nothing to check"
                + " the kernel against. A running workload always has one.");
        }
        NftRunner.Result listed = nft.run(List.of("list", "table", "bridge", TABLE), null);
        if (!listed.ok()) {
            throw new IOException("REFUSED to report on '" + handle + "': nft could not list"
                + " 'table bridge " + TABLE + "' on the daemon's host (exit "
                + listed.exitCode() + "): " + listed.failureText());
        }
        return new Divergence(handle, taps, missingRules(listed.stdout(), taps));
    }

    /**
     * Verify kernel truth, REPAIR it once through the daemon's own lever when it
     * diverges, and re-verify.
     *
     * AIDEV-NOTE: the repair is a PER-INSTANCE device write, and which lever is used is a
     * cross-tenant safety decision, not a style choice. Three were measured live on
     * daystrom (2026-08-05):
     *  - re-writing the IDENTICAL {@code security.acls} value repairs NOTHING (0 of 3
     *    chains restored): {@code devicesUpdate} only reloads devices whose config
     *    actually changed, so a no-op write is a no-op.
     *  - bumping a config key on the SHARED isolation ACL repairs correctly, but
     *    upstream's {@code common.Update} calls {@code BridgeUpdateACLs} for EVERY NIC
     *    referencing that ACL -- which is every workload on the daemon. Measured under a
     *    neighbour starting and stopping in a loop, 21 of 103 bumps FAILED outright with
     *    "Unknown or missing host side veth device" naming the NEIGHBOUR. That makes one
     *    tenant's transitioning NIC able to block another tenant's repair, and since an
     *    unrepairable workload is STOPPED, a single neighbour could have cost every other
     *    tenant on the host their availability for a fault that was never theirs.
     *  - changing a key on OUR OWN NIC device forces the reload for our device only:
     *    3 of 3 chains restored, and 116 of 116 toggles succeeded under the same
     *    neighbour churn that broke a fifth of the ACL bumps.
     * The third is what ships. The shared ACL stays -- the coupling was in the LEVER, not
     * in sharing the policy object -- so nothing about the isolation semantics changes.
     *
     * AIDEV-NOTE: a {@link NoLiveInterface} from the FIRST inspect is a divergence to
     * repair, not a refusal to pass on: the daemon lost the accounting for a NIC it is
     * running, and the device reload below is exactly what rebuilds it. From the SECOND
     * inspect the same signal IS the refusal -- it escapes as the IOException that tells
     * the caller to stop the workload -- because a guest the daemon still cannot name after
     * a reload is one whose isolation can never be verified while it stays on the wire.
     *
     * @throws IOException when the kernel still diverges after the repair; the caller
     *                     decides what happens to the workload
     */
    public void enforce(@NonNull String handle) throws IOException {
        Divergence first;
        try {
            first = inspect(handle);
        } catch (NoLiveInterface unnamed) {
            first = null;
        }
        if (first != null && first.enforced()) {
            return;
        }
        reapply(handle);
        Divergence second = inspect(handle);
        if (second.enforced()) {
            return;
        }
        throw new IOException("REFUSED to leave '" + handle + "' running: its isolation is"
            + " absent from the daemon host's kernel and the daemon did not restore it."
            + " " + second.describe());
    }

    /**
     * Make the daemon re-apply this ONE workload's NIC filters, by toggling a no-op key
     * on its own NIC devices. Nothing about any other workload is read or written.
     *
     * @throws IOException when the instance has no NIC to re-apply, or the daemon refuses
     */
    public void reapply(@NonNull String handle) throws IOException {
        Map<String, Object> instance = this.incus.instance(handle);
        if (!(instance.get("devices") instanceof Map<?, ?>)) {
            throw new IOException("Cannot re-apply isolation for '" + handle
                + "': the daemon reports no devices on it.");
        }
        // The conditional read-modify-write (IncusClient.editInstance): a NIC edit racing
        // this toggle is re-read and kept, never reverted by a stale body.
        this.incus.editInstance(handle, (config, devices) -> {
            int toggled = 0;
            List<String> isolated = isolatedNics(Map.of("config", config, "devices", devices));
            for (Map.Entry<String, Object> entry : devices.entrySet()) {
                if (!(entry.getValue() instanceof Map<?, ?> device)) {
                    continue;
                }
                Map<String, Object> copy = new LinkedHashMap<>();
                device.forEach((key, value) -> copy.put(String.valueOf(key), value));
                if (isolated.contains(entry.getKey())) {
                    // Present -> absent -> present: either direction is a real config change
                    // to the daemon and neither changes a single generated rule.
                    if (copy.remove(REAPPLY_KEY) == null) {
                        copy.put(REAPPLY_KEY, "false");
                    }
                    toggled++;
                }
                entry.setValue(copy);
            }
            if (toggled == 0) {
                throw new IOException("Cannot re-apply isolation for '" + handle
                    + "': it has no NIC device to re-apply.");
            }
        });
    }

    // -- what a guest may reach of its server --------------------------------------------

    /** What one workload's {@link #enforceHostInput} found: the bridges whose chain it wrote, and its troubles. */
    public record HostInput(@NonNull List<String> written, @NonNull List<InputTrouble> troubles) {
    }

    /** Which step of a server's input chain failed: a trouble's identity, so new words alone are no news. */
    private enum Stage {
        MANAGED, INSTANCE, NETWORK, READ, WRITE, VERIFY, IN_USE, REMOVE, PUT_BACK
    }

    /** Whose trouble: one daemon and one subject on it (a bridge, a bridge's release, a guest, its managed bridges). */
    private record TroubleKey(@NonNull String daemon, @NonNull String subject) {
    }

    /** One trouble of a server's input chain as a verifier met it. */
    public static final class InputTrouble {

        private final @NonNull TroubleKey key;
        private final @NonNull Stage stage;
        private final @NonNull String text;
        private final boolean unsaid;
        private final boolean stands;

        private InputTrouble(@NonNull TroubleKey key, @NonNull Stage stage, @NonNull String text, boolean unsaid,
                             boolean stands) {
            this.key = key;
            this.stage = stage;
            this.text = text;
            this.unsaid = unsaid;
            this.stands = stands;
        }

        public @NonNull String text() {
            return this.text;
        }

        /** @return whether no sweep's report has carried it yet */
        public boolean unsaid() {
            return this.unsaid;
        }

        /** @return whether it still stands; one that holds again is said once as carried, never as an alert */
        public boolean stands() {
            return this.stands;
        }

        /** Marks it said, because a sweep's report carried it: no later sweep says it again until its step changes. */
        public void reported() {
            HOST_INPUT_TROUBLES.computeIfPresent(this.key, (key, state) -> state.reported(this.stage) ? null : state);
        }
    }

    /** One bridge's verdict of one verifier: whether its chain was written, and its trouble. */
    private record BridgeInput(boolean written, @Nullable InputTrouble trouble) {
    }

    /** One subject's failures in a row: the step that failed, its last words, whether a report said it, the wait. */
    private static final class HostInputTrouble {

        private final Backoff.Attempts attempts = HOST_INPUT_RETRY.attempts();
        private @Nullable Stage stage;
        private @NonNull String text = "";
        private @Nullable Stage reported;
        private boolean healed;
        private Now.@NonNull Stopwatch since = Now.stopwatch();
        private @NonNull Duration wait = Duration.ZERO;

        /**
         * @param waits whether the next judge of its bridge waits for its turn; a release's trouble never does
         * @return whether the step that failed is another than before
         */
        synchronized boolean failed(@NonNull Stage stage, @NonNull String text, boolean waits) {
            boolean changed = stage != this.stage;
            this.stage = stage;
            this.text = text;
            if (waits) {
                this.wait = this.attempts.next(null);
                this.since = Now.stopwatch();
            }
            return changed;
        }

        /** @return whether it must stay until a report said it, because none did before it healed */
        synchronized boolean heal() {
            this.healed = true;
            return this.reported != this.stage;
        }

        /** @return whether it may go: it healed, and now it is said */
        synchronized boolean reported(@NonNull Stage stage) {
            if (stage == this.stage) {
                this.reported = stage;
            }
            return this.healed;
        }

        synchronized boolean healed() {
            return this.healed;
        }

        synchronized boolean unsaid() {
            return this.healed || this.reported != this.stage;
        }

        synchronized boolean due() {
            return this.since.elapsedNanos() >= this.wait.toNanos();
        }

        synchronized @NonNull InputTrouble view(@NonNull TroubleKey key) {
            Stage failed = this.stage == null ? Stage.READ : this.stage;
            return new InputTrouble(key, failed, this.healed ? this.text + "; since then it holds again" : this.text,
                unsaid(), !this.healed);
        }
    }

    /**
     * Makes the input chain of every managed bridge the workload's isolated NICs sit on carry exactly the rule of what
     * a guest may reach of its server, read from the kernel and written where it diverges (a reboot forgets it); each
     * bridge is judged once per verifier, and one in trouble only once its wait passed.
     *
     * AIDEV-NOTE: never throws, and nothing it finds is grounds to stop the workload or refuse its start (the class
     * note). A trouble is kept until a sweep's report says it ({@link InputTrouble#reported}), so one met at a start,
     * whose caller says nothing, is said by the next sweep.
     *
     * @return the bridges whose chain had to be written, and what could not be read, written or verified
     */
    public @NonNull HostInput enforceHostInput(@NonNull String handle) {
        List<String> written = new ArrayList<>();
        List<InputTrouble> troubles = new ArrayList<>();
        List<String> bridges = managedBridges(troubles);
        if (bridges == null) {
            return new HostInput(List.of(), returned(troubles));
        }
        TroubleKey guest = new TroubleKey(this.daemon, "guest " + handle);
        List<String> sits;
        try {
            sits = bridgesOf(this.incus.instance(handle), bridges);
            cleared(guest, "which bridges '" + handle + "' sits on is read again");
        } catch (IOException | RuntimeException unread) {
            troubles.add(troubled(guest, Stage.INSTANCE, "could not read which bridges '" + handle + "' sits on, so"
                + " the input chain of its server was not judged for it; it runs on: " + unread.getMessage(), false));
            return new HostInput(List.of(), returned(troubles));
        }
        for (String bridge : sits) {
            if (this.hostInputJudged.containsKey(bridge)) {
                continue;
            }
            BridgeInput verdict = judgeBridge(bridge);
            this.hostInputJudged.put(bridge, verdict);
            if (verdict.written()) {
                written.add(bridge);
            }
            if (verdict.trouble() != null) {
                troubles.add(verdict.trouble());
            }
        }
        return new HostInput(List.copyOf(written), returned(troubles));
    }

    /** @return the troubles, remembered as handed out with a workload's verdict */
    private @NonNull List<InputTrouble> returned(@NonNull List<InputTrouble> troubles) {
        for (InputTrouble trouble : troubles) {
            this.hostInputReturned.add(trouble.key);
        }
        return List.copyOf(troubles);
    }

    /** @return one bridge's verdict: its chain read, written where it diverges and verified, or why not */
    private @NonNull BridgeInput judgeBridge(@NonNull String bridge) {
        TroubleKey key = new TroubleKey(this.daemon, bridge);
        HostInputTrouble known = HOST_INPUT_TROUBLES.get(key);
        if (known != null && !known.healed() && !known.due()) {
            return new BridgeInput(false, known.view(key));
        }
        Stage stage = Stage.NETWORK;
        try {
            WorkloadNetwork network = guestNetwork(bridge);
            stage = Stage.READ;
            WorkloadNetworkPolicy policy = hostPolicy(bridge);
            WorkloadNetworkPolicy.Reading reading = policy.readBridgeInput(network, bridge);
            stage = Stage.WRITE;
            WorkloadNetworkPolicy.Keeping keeping = policy.keep(reading);
            // A chain the kernel lists otherwise than written with every rule in it is not written again
            // (WorkloadNetworkPolicy.Kept): a trouble said once, its guests running on.
            return switch (keeping.kept()) {
                case ENFORCED, REPAIRED -> {
                    cleared(key, "the input chain of " + bridge + " holds again");
                    yield new BridgeInput(keeping.kept() == WorkloadNetworkPolicy.Kept.REPAIRED, null);
                }
                case NOT_AS_WRITTEN, RETURNED, HELD -> new BridgeInput(false, troubled(key, Stage.VERIFY,
                    "the input chain of bridge '" + bridge + "' is listed by the kernel otherwise than written with"
                    + " every rule in it,"
                    + " so it is not known to be kept; it is not written again while it is listed so, and its guests"
                    + " run on: " + keeping.difference(), true));
            };
        } catch (IOException | RuntimeException failed) {
            String said = "the input chain of bridge '" + bridge + "' could not be " + (failed instanceof UnverifiedChain
                ? "verified" : stage == Stage.WRITE ? "written" : "read") + ", so its guests reach their server as they"
                + " did before it; they run on, and it is tried again: " + failed.getMessage();
            return new BridgeInput(false, troubled(key, failed instanceof UnverifiedChain ? Stage.VERIFY : stage, said,
                true));
        }
    }

    /**
     * Records one more failure in a row of the subject, logged only when the step that failed is another than before.
     *
     * @param waits whether the next judge of a bridge waits for its turn ({@link HostInputTrouble#failed})
     * @return the trouble as it stands now
     */
    private @NonNull InputTrouble troubled(@NonNull TroubleKey key, @NonNull Stage stage, @NonNull String said,
                                           boolean waits) {
        boolean[] changed = new boolean[1];
        HostInputTrouble state = HOST_INPUT_TROUBLES.compute(key, (ignored, known) -> {
            HostInputTrouble now = known == null || known.healed() ? new HostInputTrouble() : known;
            changed[0] = now.failed(stage, said, waits);
            return now;
        });
        if (changed[0]) {
            Blast.log("INCUS HOST INPUT: on", this.daemon, "-", said);
        }
        return state.view(key);
    }

    /** Ends the subject's failures, said in the log once when there were any; kept until a report said them. */
    private void cleared(@NonNull TroubleKey key, @NonNull String said) {
        HostInputTrouble known = HOST_INPUT_TROUBLES.get(key);
        if (known == null || known.healed()) {
            return;
        }
        HOST_INPUT_TROUBLES.computeIfPresent(key, (ignored, state) -> state.heal() ? state : null);
        Blast.log("INCUS HOST INPUT: on", this.daemon, "-", said);
    }

    /**
     * The troubles of this daemon's input chains no sweep's report has said yet and no workload's verdict of this
     * verifier carried: met at a start, a release or a sweep cut short, or healed before they were said.
     *
     * @return them, for the caller's report to say and mark ({@link InputTrouble#reported})
     */
    public @NonNull List<InputTrouble> unsaidHostInput() {
        List<InputTrouble> unsaid = new ArrayList<>();
        HOST_INPUT_TROUBLES.forEach((key, state) -> {
            if (key.daemon().equals(this.daemon) && !this.hostInputReturned.contains(key) && state.unsaid()) {
                unsaid.add(state.view(key));
            }
        });
        return List.copyOf(unsaid);
    }

    /** @return the bridges this controller manages on the daemon, read once per verifier; null when they cannot be */
    private @Nullable List<String> managedBridges(@NonNull List<InputTrouble> troubles) {
        if (this.managedRead) {
            return this.managed;
        }
        this.managedRead = true;
        TroubleKey key = new TroubleKey(this.daemon, "*");
        try {
            this.managed = managedBridgeNames();
            cleared(key, "the managed bridges are read again");
        } catch (IOException | RuntimeException unread) {
            troubles.add(troubled(key, Stage.MANAGED, "the bridges this server manages could not be read, so no input"
                + " chain of its server was judged or released; its guests run on: " + unread.getMessage(), false));
        }
        return this.managed;
    }

    /** @return the default profile's network and this controller's extra bridge: the only bridges a chain is for */
    private @NonNull List<String> managedBridgeNames() throws IOException {
        Set<String> names = new LinkedHashSet<>();
        names.add(IncusDefinitions.managedNetworkName(this.incus));
        names.add(IncusNetworkPolicy.extraNetwork());
        return List.copyOf(names);
    }

    /**
     * Removes this controller's input chain of every managed bridge this verifier judged no guest on, once the daemon
     * says no guest holding this controller's isolation ACL sits on it any more: at a destroy, and at every sweep, so
     * a release that could not run (its server's row gone, its lane untrusted) heals.
     *
     * AIDEV-NOTE: never throws, and one bridge at a time: removed, the daemon read again, and written back when a guest
     * sits on it by then (no lock is shared with a start) or that read fails. A chain that could not be written back
     * is a trouble of its bridge, which the next sweep writes without waiting; every trouble is kept for the next
     * sweep's report to say once ({@link #unsaidHostInput}).
     *
     * @return the bridges whose chain went
     */
    public @NonNull List<String> releaseHostInput() {
        if (this.runner == null) {
            return List.of();
        }
        List<String> managedNow = managedBridges(new ArrayList<>());
        if (managedNow == null) {
            return List.of();
        }
        Set<String> inUse = null;
        List<String> gone = new ArrayList<>();
        for (String bridge : managedNow) {
            TroubleKey release = new TroubleKey(this.daemon, "release " + bridge);
            String releasedAgain = "the input chain of " + bridge + " is released again";
            if (this.hostInputJudged.containsKey(bridge)) {
                cleared(release, releasedAgain);
                continue;
            }
            String name = guestNetworkName(bridge);
            Stage stage = Stage.READ;
            WorkloadNetworkPolicy policy;
            try {
                policy = hostPolicy(bridge);
                if (!policy.hasBridgeInput(name)) {
                    cleared(release, releasedAgain);
                    continue;
                }
                stage = Stage.IN_USE;
                if (inUse == null) {
                    inUse = bridgesInUse(managedNow);
                }
                if (inUse.contains(bridge)) {
                    cleared(release, releasedAgain);
                    continue;
                }
                stage = Stage.REMOVE;
                policy.remove(name);
            } catch (IOException | RuntimeException failed) {
                String what = stage == Stage.READ ? "whether bridge '" + bridge + "' holds an input chain of this"
                    + " server could not be read" : stage == Stage.IN_USE ? "which guests sit on bridge '" + bridge
                    + "' could not be read" : "the input chain of bridge '" + bridge + "', on which no guest of this"
                    + " server sits, could not be removed";
                troubled(release, stage, what + ", so it is not released: a chain there stays, and it is tried again"
                    + " at the next sweep: " + failed.getMessage(), false);
                continue;
            }
            boolean back;
            try {
                back = bridgesInUse(managedNow).contains(bridge);
                cleared(release, releasedAgain);
            } catch (IOException | RuntimeException unread) {
                back = true;
                troubled(release, Stage.IN_USE, "after the input chain of bridge '" + bridge + "' went, its guests could"
                    + " not be read again, so it is written back, and its release is tried again at the next sweep: "
                    + unread.getMessage(), false);
            }
            if (!back) {
                gone.add(bridge);
                continue;
            }
            try {
                policy.applyBridgeInput(guestNetwork(bridge), bridge);
                Blast.log("INCUS HOST INPUT: on", this.daemon, "- the input chain of", bridge, "is written back");
            } catch (IOException | RuntimeException unwritten) {
                troubled(new TroubleKey(this.daemon, bridge), Stage.PUT_BACK, "the input chain of bridge '" + bridge
                    + "' went with a release while a guest may sit on it again, and could not be written back, so its"
                    + " guests reach their server as they did before it; they run on, and the next sweep writes it: "
                    + unwritten.getMessage(), false);
            }
        }
        if (!gone.isEmpty()) {
            Blast.log("INCUS HOST INPUT: on", this.daemon, "- no guest of this server sits on", gone,
                "any more; their input chains went");
        }
        return List.copyOf(gone);
    }

    /**
     * @return the managed bridges the guests holding this controller's isolation ACL sit on, read from the daemon;
     *         every one when the ACL's users cannot be read
     */
    private @NonNull Set<String> bridgesInUse(@NonNull List<String> managedNow) throws IOException {
        Map<String, Object> acl = this.incus.networkAcl(IncusNetworkPolicy.aclName());
        if (acl == null) {
            return Set.of();
        }
        Set<String> inUse = new LinkedHashSet<>();
        for (Object user : ControllerPresence.usedBy(acl)) {
            String path = String.valueOf(user);
            if (ControllerPresence.UNREADABLE_USED_BY.equals(path)) {
                return Set.copyOf(managedNow);
            }
            if (!path.startsWith(INSTANCES_PATH)) {
                continue;
            }
            String name = path.substring(INSTANCES_PATH.length());
            int query = name.indexOf('?');
            Map<String, Object> instance;
            try {
                instance = this.incus.instance(query < 0 ? name : name.substring(0, query));
            } catch (IncusClient.ApiException absent) {
                if (absent.isNotFound()) {
                    continue;
                }
                throw absent;
            }
            inUse.addAll(bridgesOf(instance, managedNow));
        }
        return inUse;
    }

    /** @return the applier of the daemon host's own kernel, through this verifier's lane */
    private @NonNull WorkloadNetworkPolicy hostPolicy(@NonNull String what) throws IOException {
        NftRunner nft = this.runner;
        if (nft == null) {
            throw new IOException("REFUSED to let '" + what + "' reach its server: this Incus host declares no TRUSTED"
                + " ssh admin lane, so hohenheim cannot write the daemon host's nftables");
        }
        return new WorkloadNetworkPolicy(nft, () -> true, this.ports).besideVpnClient(this.vpnClient);
    }

    /**
     * @return the bridge's subnets and gateway as the daemon reads them back
     * @throws IOException when the daemon holds no such network, or it hands out no IPv4 subnet
     */
    private @NonNull WorkloadNetwork guestNetwork(@NonNull String bridge) throws IOException {
        Map<String, Object> network = this.incus.network(bridge);
        Map<?, ?> config = network != null && network.get("config") instanceof Map<?, ?> map ? map : Map.of();
        String v4 = subnetOf(config.get("ipv4.address"));
        String gateway = config.get("ipv4.address") instanceof String text ? text.split("/")[0] : null;
        if (v4 == null || gateway == null) {
            throw new IOException("REFUSED to let the guests of '" + bridge + "' reach their server: the daemon reads"
                + " no IPv4 subnet for that network (ipv4.address=" + config.get("ipv4.address") + ")");
        }
        return new WorkloadNetwork(guestNetworkName(bridge), v4, gateway, subnetOf(config.get("ipv6.address")));
    }

    /** @return the policy name a bridge's input chain is keyed on, apart from every Docker network's */
    private static @NonNull String guestNetworkName(@NonNull String bridge) {
        return "incus-" + bridge;
    }

    /** @return the managed bridges the isolated NICs of an instance sit on, in device order; another bridge has none */
    static @NonNull List<String> bridgesOf(@NonNull Map<?, ?> instance, @NonNull Collection<String> managedNow) {
        Set<String> bridges = new LinkedHashSet<>();
        if (instance.get("devices") instanceof Map<?, ?> devices) {
            for (String nic : isolatedNics(instance)) {
                if (devices.get(nic) instanceof Map<?, ?> device && device.get("network") instanceof String network
                        && managedNow.contains(network)) {
                    bridges.add(network);
                }
            }
        }
        return List.copyOf(bridges);
    }

    /** @return the subnet of an {@code <address>/<prefix>} the daemon holds, null for none ("none", absent) */
    static @Nullable String subnetOf(@Nullable Object address) {
        if (!(address instanceof String text) || text.indexOf('/') < 0) {
            return null;
        }
        int slash = text.indexOf('/');
        byte[] bytes = IpRanges.parseLiteral(text.substring(0, slash));
        int prefix;
        try {
            prefix = Integer.parseInt(text.substring(slash + 1));
        } catch (NumberFormatException unprefixed) {
            return null;
        }
        if (bytes == null || prefix < 0 || prefix > bytes.length * 8) {
            return null;
        }
        for (int bit = prefix; bit < bytes.length * 8; bit++) {
            bytes[bit / 8] &= (byte) ~(0x80 >>> (bit % 8));
        }
        return IpLiterals.cidr(new IpRanges.Range(bytes, prefix));
    }

    /**
     * The NIC devices the isolation rules must be found for: every one, except the main NIC of a guest whose stamped
     * mode carries no ACL and which reads back as the LAN NIC the driver writes (both must hold, so a stamp alone
     * never exempts a NIC still on the bridge), and a card on a network of one's own, whose network's host rules
     * isolate it.
     */
    static @NonNull List<String> isolatedNics(@NonNull Map<?, ?> instance) {
        List<String> names = new ArrayList<>();
        if (!(instance.get("devices") instanceof Map<?, ?> devices)) {
            return names;
        }
        for (Map.Entry<?, ?> entry : devices.entrySet()) {
            String name = String.valueOf(entry.getKey());
            if (entry.getValue() instanceof Map<?, ?> device && "nic".equals(String.valueOf(device.get("type")))
                    && !NetworkCard.isOwnCard(device)
                    && !(IncusNetworkPolicy.NIC.equals(name) && mainNicOutsideAcl(instance))) {
                names.add(name);
            }
        }
        return names;
    }

    /**
     * @return whether the stamped mode carries no ACL AND the main NIC reads back as what that mode writes: a card on
     *         a network of one's own for {@link GuestNetworkMode#NETWORK}, the LAN NIC otherwise
     */
    private static boolean mainNicOutsideAcl(@NonNull Map<?, ?> instance) {
        Object stamped = instance.get("config") instanceof Map<?, ?> config
            ? config.get(IncusNetworkPolicy.MODE_KEY) : null;
        GuestNetworkMode mode = GuestNetworkMode.fromStamp(stamped);
        if (mode.carriesIsolationAcl() || !(instance.get("devices") instanceof Map<?, ?> devices)) {
            return false;
        }
        Object main = devices.get(IncusNetworkPolicy.NIC);
        return mode == GuestNetworkMode.NETWORK ? NetworkCard.isOwnCard(main) : IncusLanParent.isLanNic(main);
    }

    /** The host interface names the daemon currently has bound to this workload's isolated NICs. */
    private static @NonNull List<String> liveTaps(@NonNull Map<String, Object> instance) {
        List<String> names = new ArrayList<>();
        if (!(instance.get("config") instanceof Map<?, ?> config)) {
            return names;
        }
        for (String nic : isolatedNics(instance)) {
            Object host = config.get("volatile." + nic + ".host_name");
            if (host instanceof String name && !name.isBlank()) {
                names.add(name);
            }
        }
        return names;
    }

    /**
     * Every (tap, range) pair the kernel does NOT carry a drop/reject rule for.
     *
     * AIDEV-NOTE: the match is deliberately three-way -- the rule must name the tap as
     * {@code iifname}, name the range as the destination AND end in a drop or reject.
     * Incus's generated chains also carry ACCEPT rules naming the same tap and the same
     * address family, so anything looser reports a leaking workload as isolated.
     */
    static @NonNull List<String> missingRules(@NonNull String ruleset,
                                              @NonNull List<String> taps) {
        List<String> lines = new ArrayList<>();
        for (String line : ruleset.split("\n")) {
            lines.add(line.trim().replaceAll("\\s+", " "));
        }
        List<String> missing = new ArrayList<>();
        for (String tap : taps) {
            for (String range : TenantNetworkRanges.DENIED_V4) {
                if (!carries(lines, tap, "ip daddr " + range)) {
                    missing.add(tap + " -> " + range);
                }
            }
            for (String range : TenantNetworkRanges.DENIED_V6) {
                if (!carries(lines, tap, "ip6 daddr " + range)) {
                    missing.add(tap + " -> " + range);
                }
            }
        }
        return List.copyOf(missing);
    }

    private static boolean carries(@NonNull List<String> lines, @NonNull String tap,
                                   @NonNull String destination) {
        String iif = "iifname \"" + tap + "\"";
        for (String line : lines) {
            if (line.contains(iif) && line.contains(destination)
                    && (line.contains(" drop") || line.contains(" reject"))) {
                return true;
            }
        }
        return false;
    }
}
