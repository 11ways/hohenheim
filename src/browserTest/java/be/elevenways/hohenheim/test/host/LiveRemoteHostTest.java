package be.elevenways.hohenheim.test.host;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.ProcessDockerTransport;
import be.elevenways.hohenheim.server.host.HostAdmission;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PreflightFinding;
import be.elevenways.hohenheim.server.instance.RestoreCapacity;
import be.elevenways.hohenheim.server.security.NftRunner;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.Subprocess;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Tag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The remote-host mechanisms against a GENUINELY REMOTE machine (see
 * {@link LiveRemoteHost}): the trust ceremony ends in a real Docker daemon reached
 * over the pinned ssh lane, a pin that no longer matches what the real host offers
 * fails CLOSED with the typed {@code host_key_changed} class, and the full preflight
 * battery -- including the {@code sudo -n nft} lane no loopback fixture can exercise --
 * runs against that host's own kernel.
 *
 * WHAT IS REAL HERE: another machine, its sshd, its host key, its Docker daemon, its
 * kernel, its nftables. WHAT IS NOT: the reason a pin stops matching. This test pins a
 * DIFFERENT real ed25519 key rather than substituting the host's, because the ssh
 * client compares the pin to the offer and cannot tell those apart -- that equivalence
 * is the whole point -- and rotating a live host's identity to prove it would be
 * vandalism, not evidence.
 */
@Tag("slow") // live lane: needs a real daemon/host/image; runs via `zenit-dev test --all`
class LiveRemoteHostTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String HOST = "live-remote";

    private static SqlDatasource datasource;
    private static LiveRemoteHost remote;
    private static Path sandbox;
    private static String previousDataPath;

    @BeforeAll
    static void setUp() throws Exception {
        remote = LiveRemoteHost.requireAvailable();
        LiveLane.require(LiveLane.Need.SSH_TOOLS,
            Files.isExecutable(Path.of("/usr/bin/ssh"))
                && Files.isExecutable(Path.of("/usr/bin/ssh-keygen"))
                && Files.isExecutable(Path.of("/usr/bin/ssh-keyscan")),
            "no OpenSSH client tools");

        // ONE database per test class: the controller identity (and therefore every
        // daemon resource name) resolves through the CURRENT datasource, and a Db scope
        // is thread-local -- so a second, unregistered database would hand any
        // thread-hopping work a different controller's token than the records came from.
        datasource = APP.database();

        sandbox = Files.createTempDirectory("hohenheim-live-remote");
        previousDataPath = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.DATA_PATH);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH,
            sandbox.resolve("data").toString());
    }

    @AfterAll
    static void tearDown() {
        if (previousDataPath != null) {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH, previousDataPath);
        }
        deleteTree(sandbox);
    }

    /**
     * The whole ceremony end to end against the real host, then the mismatch path and
     * the re-pin recovery.
     */
    @Test
    void theTrustCeremonyEndsAtARealRemoteDaemonAndAMismatchFailsClosed() {
        Db.run(datasource, () -> {
            HostService servers = new HostService();
            HostModel model = Models.get(HostModel.class);
            Row host = remote.enrol(HOST);
            try {
                // 1. An UNPINNED remote host is not connectable at all: no scan has
                //    happened, so there is nothing to verify against and the refusal is
                //    ours, typed, before any packet leaves the machine.
                HostService.Summary unpinned = servers.probeAndStore(HOST);
                assertThat(unpinned.reachable())
                    .as("step 1: an unpinned real host is not reached").isFalse();
                assertThat(unpinned.errorKind())
                    .as("step 1: and the refusal is not_pinned, not a network guess")
                    .isEqualTo("not_pinned");

                // 2. The scan pins what the real host offers -- and the digest we compute
                //    equals the one an operator read ON THE HOST's own console.
                HostKeys.ScanResult scan = HostKeys.scanAndPin(host);
                assertThat(scan.outcome()).as("step 2: a first scan pins")
                    .isEqualTo(HostKeys.ScanOutcome.PINNED);
                assertThat(scan.fingerprint())
                    .as("step 2: and it is the out-of-band fingerprint of the real host")
                    .isEqualTo(remote.fingerprint());

                // 3. A SCANNED pin is UNVERIFIED: a scan proves what the wire said, not
                //    who said it, so admission is refused by name.
                Row pinned = model.findByName(HOST);
                assertThat((Boolean) pinned.get(HostModel.HOST_KEY_VERIFIED))
                    .as("step 3: a scanned pin is unverified until a human compares it")
                    .isFalse();
                pinned.set(HostModel.PREFLIGHT_OK, true);
                model.save(pinned);
                assertThat(catchThrowable(() -> HostAdmission.requireAdmittable(pinned)))
                    .as("step 3: admit refuses while the fingerprint is unconfirmed")
                    .isInstanceOfSatisfying(Violations.class, violations ->
                        assertThat(violations.all()).anySatisfy(violation ->
                            assertThat(violation.message().key())
                                .isEqualTo("host_key_unverified")));

                // 4. The operator confirms the digest they read out of band; only now may
                //    the host be admitted.
                HostKeys.confirm(pinned);
                HostAdmission.requireAdmittable(pinned);
                pinned.set(HostModel.ADMISSION, HostModel.ADMISSION_ADMITTED);
                model.save(pinned);

                // 5. A REAL Docker daemon on ANOTHER machine, reached over the pinned
                //    lane. The facts must be the REMOTE machine's, not this one's.
                HostService.Summary reached = servers.probeAndStore(HOST);
                assertThat(reached.reachable())
                    .as("step 5: the remote daemon is reached over the pinned lane (%s)",
                        reached.errorDetail())
                    .isTrue();
                assertThat(reached.osType()).as("step 5: it is a Linux daemon")
                    .isEqualTo("linux");
                assertThat(reached.daemonVersion())
                    .as("step 5: with a real version string").isNotBlank();
                assertThat(reached.memoryBytes())
                    .as("step 5: and real host memory, not a zeroed unreachable guess")
                    .isGreaterThan(0L);
                assertThat(daemonId(servers.clientFor(HOST)))
                    .as("step 5: the daemon is the REMOTE machine's, not this workstation's")
                    .isNotEqualTo(daemonId(new DockerClient()));
                Row seen = model.findByName(HOST);
                assertThat((Object) seen.get(HostModel.LAST_SEEN_AT))
                    .as("step 5: and the contact is durably recorded").isNotNull();
                assertThat((String) seen.get(HostModel.LAST_ERROR_KIND))
                    .as("step 5: with no stale error kind left behind").isNull();

                // 5b. Every Docker call shares the host's one ssh connection (SshMasters): the master the first call
                //     made answers the calls after it, the same process throughout, and its calls are measured against
                //     a connection of their own each. A socket whose master is gone (one left by a master that died)
                //     is replaced by the next call's new master, which answers again.
                String remoteId = daemonId(servers.clientFor(HOST));
                List<String> master = masterCommand(model.findByName(HOST));
                long fresh = callsPerSecond(new DockerClient(new ProcessDockerTransport(
                    HostKeys.sshArgv(model.findByName(HOST), ProcessDockerTransport.DIAL_STDIO))));
                long shared = callsPerSecond(servers.clientFor(HOST));
                String before = masterPid(master);
                long sharedAgain = callsPerSecond(servers.clientFor(HOST));
                System.out.println("=== step 5b: Docker calls per second (x100): own connection " + fresh
                    + ", shared " + shared + ", shared again " + sharedAgain);
                assertThat(List.of(before.isEmpty(), masterPid(master)))
                    .as("step 5b: THE ASSERTION, one master answered every shared call")
                    .containsExactly(false, before);
                Path socket = Path.of(master.stream().filter(option -> option.startsWith("ControlPath="))
                    .findFirst().orElseThrow().substring("ControlPath=".length()));
                assertThat(ssh(master, "exit").succeeded()).as("step 5b: the master asked to end").isTrue();
                leaveDeadSocket(socket);
                assertThat(List.of(Files.exists(socket), masterPid(master).isEmpty()))
                    .as("step 5b: a socket no master listens on").containsExactly(true, true);
                assertThat(daemonId(servers.clientFor(HOST)))
                    .as("step 5b: THE ASSERTION, the call after it reaches the remote daemon")
                    .isEqualTo(remoteId).doesNotStartWith("unreadable");
                assertThat(masterPid(master)).as("step 5b: THE ASSERTION, a new master took its place")
                    .isNotEmpty().isNotEqualTo(before);

                // 5c. Every other short call shares that connection too, and a call allowed minutes keeps its own: a
                //     host shell snippet, the privileged helper's nft over ssh and a restore's free-room read each made
                //     the master after the one before was ended. Measured: snippets per second over a connection of
                //     their own (allowed two minutes) and shared (allowed the default twenty seconds).
                Row reachedRow = model.findByName(HOST);
                HostShell shell = HostShell.forHost(reachedRow);
                assertThat(ssh(master, "exit").succeeded()).as("step 5c: the master asked to end").isTrue();
                HostShell.Result own = shell.run("echo own", 120);
                assertThat(List.of(own.text(), masterPid(master)))
                    .as("step 5c: THE ASSERTION, a snippet allowed two minutes answers over a connection of its own")
                    .containsExactly("own", "");
                HostShell.Result shortSnippet = shell.run("echo short");
                assertThat(List.of(shortSnippet.text(), masterPid(master).isEmpty()))
                    .as("step 5c: THE ASSERTION, a short snippet answers and leaves the master it made")
                    .containsExactly("short", false);
                long ownSnippets = snippetsPerSecond(shell, 120);
                long sharedSnippets = snippetsPerSecond(shell, HostShell.TIMEOUT_SECONDS);
                System.out.println("=== step 5c: host shell snippets per second (x100): own connection " + ownSnippets
                    + ", shared " + sharedSnippets);
                assertThat(ssh(master, "exit").succeeded()).as("step 5c: the master asked to end").isTrue();
                NftRunner nft = NftRunner.forHost(reachedRow);
                String table = "hohenheim_preflight_" + Long.toHexString(System.nanoTime());
                NftRunner.Result added = nft.run(List.of("-f", "-"), "add table inet " + table + "\n");
                String nftMaster = masterPid(master);
                nft.run(List.of("delete", "table", "inet", table), null);
                assertThat(List.of(added.ok(), nftMaster.isEmpty()))
                    .as("step 5c: THE ASSERTION, the helper's nft over ssh applied through a master (%s)",
                        added.failureText())
                    .containsExactly(true, false);
                assertThat(ssh(master, "exit").succeeded()).as("step 5c: the master asked to end").isTrue();
                long room = freeRoom(reachedRow);
                assertThat(List.of(room > 0, masterPid(master).isEmpty()))
                    .as("step 5c: THE ASSERTION, a restore's free-room read answered through a master (%s bytes)", room)
                    .containsExactly(true, false);

                // 5d. (W3b review 8) A master that takes calls and answers none (wedged) holds a shared call only until
                //     that call's own cap: the call fails then and is not run again, its master answers no check and is
                //     ended (its socket unlinked), and the next call makes a new master that answers. The wedged master
                //     is a socket that accepts and never speaks, as a stopped master's does (SshMasters).
                assertThat(ssh(master, "exit").succeeded()).as("step 5d: the master asked to end").isTrue();
                try (ServerSocketChannel wedged = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
                    wedged.bind(UnixDomainSocketAddress.of(socket));
                    Now.Stopwatch held = Now.stopwatch();
                    HostShell.Result stuck = shell.run("echo wedged", 3);
                    long heldMillis = held.elapsedNanos() / 1_000_000;
                    assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(20)))
                        .as("step 5d: the master judged").isTrue();
                    System.out.println("=== step 5d: a call through a wedged master failed after " + heldMillis + " ms");
                    assertThat(List.of(stuck.text(), heldMillis >= 2_500 && heldMillis < 6_000, Files.exists(socket)))
                        .as("step 5d: THE ASSERTION, the call failed at its 3 s cap (%s ms) and the wedged master's"
                            + " socket is gone", heldMillis)
                        .containsExactly("the host command timed out", true, false);
                } catch (IOException unbound) {
                    throw new UncheckedIOException(unbound);
                }
                assertThat(List.of(shell.run("echo after").text(), masterPid(master).isEmpty()))
                    .as("step 5d: THE ASSERTION, the next call answers through a new master")
                    .containsExactly("after", false);

                // 5e. (W3b review 7) Sharing goes by duration and streaming, never by secrecy: a short call handing more
                //     than SshMasters.SHARED_STDIN_MAX (1 MiB) on stdin opens its own connection, one handing a little
                //     shares the master.
                assertThat(ssh(master, "exit").succeeded()).as("step 5e: the master asked to end").isTrue();
                HostShell.Result large = shell.runGiving("wc -c", "x".repeat(2 * 1024 * 1024),
                    HostShell.TIMEOUT_SECONDS);
                String largeMaster = masterPid(master);
                HostShell.Result small = shell.runGiving("wc -c", "x".repeat(1024), HostShell.TIMEOUT_SECONDS);
                assertThat(List.of(large.text().trim(), largeMaster.isEmpty(), small.text().trim(),
                        masterPid(master).isEmpty()))
                    .as("step 5e: THE ASSERTION, 2 MiB on stdin over its own connection, 1 KiB through a master")
                    .containsExactly("2097152", true, "1024", false);

                // 6. The pin now names a DIFFERENT real ed25519 key. The connection must
                //    fail CLOSED, and the failure must classify as host_key_changed --
                //    NOT as timeout, which is what a classifier reading the ssh argv's
                //    own ConnectTimeout=10 used to answer for every remote failure. The save
                //    that changes the pin ends the master step 5b left (SshMasters), and a call
                //    with another pin names another master, which cannot connect.
                String realPin = seen.get(HostModel.HOST_KEY);
                String foreignPin = foreignHostKeyLine();
                assertThat(foreignPin).as("step 6: the decoy really is a different key")
                    .isNotEqualTo(realPin);
                seen.set(HostModel.HOST_KEY, foreignPin);
                seen.set(HostModel.HOST_KEY_FINGERPRINT, HostKeys.fingerprintOf(foreignPin));
                model.save(seen);

                HostService.Summary changed = servers.probeAndStore(HOST);
                assertThat(changed.reachable())
                    .as("step 6: a pin that does not match the offer reaches nothing")
                    .isFalse();
                assertThat(changed.errorKind())
                    .as("step 6: and classifies as host_key_changed, not timeout: %s",
                        changed.errorDetail())
                    .isEqualTo("host_key_changed");
                assertThat(changed.errorDetail())
                    .as("step 6: because OpenSSH itself refused, on real evidence")
                    .contains("Host key verification failed");

                // 7. The failure QUARANTINES the host and re-pins NOTHING.
                Row quarantined = model.findByName(HOST);
                assertThat((String) quarantined.get(HostModel.ADMISSION))
                    .as("step 7: an admitted host whose identity broke is blocked")
                    .isEqualTo(HostModel.ADMISSION_BLOCKED);
                assertThat((Boolean) quarantined.get(HostModel.PREFLIGHT_OK))
                    .as("step 7: its preflight verdict is dropped").isFalse();
                assertThat((String) quarantined.get(HostModel.HOST_KEY))
                    .as("step 7: and the pin is untouched -- no silent self-healing")
                    .isEqualTo(foreignPin);

                // 8. Rescanning the REAL host does not heal it: the key it offers is
                //    recorded as EVIDENCE, the pin stays wrong.
                HostKeys.ScanResult rescan = HostKeys.scanAndPin(quarantined);
                assertThat(rescan.outcome()).as("step 8: a rescan reports MISMATCH")
                    .isEqualTo(HostKeys.ScanOutcome.MISMATCH);
                assertThat(rescan.fingerprint())
                    .as("step 8: naming the key the real host actually offers")
                    .isEqualTo(remote.fingerprint());
                Row afterRescan = model.findByName(HOST);
                assertThat((String) afterRescan.get(HostModel.HOST_KEY))
                    .as("step 8: and STILL nothing re-pinned it").isEqualTo(foreignPin);
                assertThat((String) afterRescan.get(HostModel.HOST_KEY_OFFERED))
                    .as("step 8: the offered key is kept for the re-pin ceremony")
                    .isEqualTo(realPin);

                // 9. Recovery is an explicit operator act that lands the host back at the
                //    BOTTOM of the ceremony.
                HostKeys.repin(afterRescan);
                Row repinned = model.findByName(HOST);
                assertThat((String) repinned.get(HostModel.HOST_KEY_FINGERPRINT))
                    .as("step 9: the re-pin adopts the key the real host offered")
                    .isEqualTo(remote.fingerprint());
                assertThat((Boolean) repinned.get(HostModel.HOST_KEY_VERIFIED))
                    .as("step 9: a re-pinned key is unconfirmed again").isFalse();
                assertThat(catchThrowable(() -> HostAdmission.requireAdmittable(repinned)))
                    .as("step 9: so it cannot be admitted without walking the ceremony")
                    .isInstanceOf(Violations.class);

                // 10. With the correct pin restored the real daemon is reachable again.
                HostService.Summary recovered = servers.probeAndStore(HOST);
                assertThat(recovered.reachable())
                    .as("step 10: the re-pinned lane reaches the daemon again (%s)",
                        recovered.errorDetail())
                    .isTrue();

                // 11. A rotated client key ends the shared connection the old key authenticated
                //     in the save that rotates it: no master answers on the old socket any more,
                //     so no new channel rides the old key.
                List<String> oldMaster = masterCommand(model.findByName(HOST));
                String oldPid = masterPid(oldMaster);
                HostKeys.rotateIdentity(model.findByName(HOST));
                Path oldSocket = Path.of(oldMaster.stream().filter(option -> option.startsWith("ControlPath="))
                    .findFirst().orElseThrow().substring("ControlPath=".length()));
                assertThat(List.of(oldPid.isEmpty(), masterPid(oldMaster), Files.exists(oldSocket)))
                    .as("step 11: THE ASSERTION, step 10's master ran, and after the rotation none answers there")
                    .containsExactly(false, "", false);
            } finally {
                servers.remove(HOST);
            }
        });
    }

    /**
     * The full preflight battery against the real host, where {@code sudo -n nft} can
     * pass for the first time. Kernel truth is proven REMOTE by a pids cap only this
     * test would choose: the value has to come back out of the remote container's own
     * cgroup file, and the daemon/kernel facts have to be the other machine's.
     */
    @Test
    void thePreflightBatteryReadsTheRemoteHostsOwnKernelAndNftables() {
        Db.run(datasource, () -> {
            HostService servers = new HostService();
            Row host = remote.enrol(HOST);
            Integer originalPids = Zenit.SETTINGS_VALUES.getValue(
                HohenheimSettings.Security.CONTAINER_PIDS_LIMIT);
            try {
                HostKeys.scanAndPin(host);
                Row pinned = Models.get(HostModel.class).findByName(HOST);
                HostKeys.confirm(pinned);
                Zenit.SETTINGS_VALUES.setValue(
                    HohenheimSettings.Security.CONTAINER_PIDS_LIMIT, 149);

                HostPreflight.Report report = HostPreflight.runAndStore(HOST);

                // 1. The daemon half really ran against the OTHER machine.
                assertThat(report.check("daemon").status())
                    .as("step 1: the remote daemon answered: %s",
                        report.check("daemon").detail())
                    .isEqualTo(HostPreflight.STATUS_PASS);
                assertThat(daemonId(servers.clientFor(HOST)))
                    .as("step 1: and the daemon it read is the REMOTE machine's")
                    .isNotEqualTo(daemonId(new DockerClient()));
                assertThat(String.valueOf(report.facts().get("kernel_version")))
                    .as("step 1: as is the kernel version")
                    .isNotEqualTo(System.getProperty("os.version"));
                assertThat(report.check("api_version").status())
                    .as("step 1: the daemon API is inside the supported window: %s",
                        report.check("api_version").detail())
                    .isEqualTo(HostPreflight.STATUS_PASS);

                // 2. Kernel truth read INSIDE a probe container on the remote host: the
                //    cap the check reports must be the one the remote cgroup file holds,
                //    which is only true if the probe read the kernel over there.
                assertThat(report.check("cgroup_pids_controller").status())
                    .as("step 2: the pids controller is delegated on the remote host: %s",
                        report.check("cgroup_pids_controller").detail())
                    .isEqualTo(HostPreflight.STATUS_PASS);
                assertThat(report.check("pids_limit_enforced").found().args())
                    .as("step 2: and the remote cgroup really enforces the cap we set")
                    .containsEntry("read", "149");
                assertThat(report.check("pids_limit_enforced").status())
                    .as("step 2: so the check passes on evidence, not on config")
                    .isEqualTo(HostPreflight.STATUS_PASS);
                assertThat(report.check("seccomp").status())
                    .as("step 2: seccomp filters on the remote pid 1: %s",
                        report.check("seccomp").detail())
                    .isEqualTo(HostPreflight.STATUS_PASS);
                assertThat(report.check("no_new_privs").status())
                    .as("step 2: no_new_privs is set on the remote pid 1: %s",
                        report.check("no_new_privs").detail())
                    .isEqualTo(HostPreflight.STATUS_PASS);

                // 3. THE lane no loopback fixture reaches: a real nft transaction on the
                //    remote host's own netns, through ssh + sudo -n.
                assertThat(report.check("nftables").status())
                    .as("step 3: nft applied and read back on the remote host: %s",
                        report.check("nftables").detail())
                    .isEqualTo(HostPreflight.STATUS_PASS);
                assertThat(report.check("nftables").found().finding())
                    .as("step 3: and it was read back from the kernel, not assumed")
                    .isEqualTo(PreflightFinding.NFT_APPLIED);

                // 4. A network really was allocated and removed over there.
                assertThat(report.check("network_headroom").failed())
                    .as("step 4: a probe network was created and removed remotely: %s",
                        report.check("network_headroom").detail())
                    .isFalse();

                // 5. The verdict passes and is STORED, so the admit gate can read it.
                assertThat(report.passed())
                    .as("step 5: every required check passed: %s", failedChecks(report))
                    .isTrue();
                Row stored = Models.get(HostModel.class).findByName(HOST);
                assertThat((Boolean) stored.get(HostModel.PREFLIGHT_OK))
                    .as("step 5: and the stored verdict says so").isTrue();
                assertThat((Object) stored.get(HostModel.PROBED_AT))
                    .as("step 5: with a probe timestamp").isNotNull();
                assertThat(stored.get(HostModel.CAPABILITIES))
                    .as("step 5: and the remote facts on the record")
                    .isInstanceOfSatisfying(Map.class, map ->
                        assertThat((Map<?, ?>) map.get("checks")).isNotEmpty());

                // 6. Admission is now legitimately reachable for this real host.
                HostAdmission.requireAdmittable(stored);
            } finally {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.CONTAINER_PIDS_LIMIT,
                    originalPids != null ? originalPids : 512);
                servers.remove(HOST);
            }
        });
    }

    // -- plumbing -------------------------------------------------------------

    private static String failedChecks(HostPreflight.Report report) {
        List<String> failed = new ArrayList<>();
        for (HostPreflight.Check check : report.checks()) {
            if (check.failed()) {
                failed.add(check.name() + "=" + check.detail());
            }
        }
        return failed.toString();
    }

    /** Leaves a socket file no process listens on at {@code path}, as a master that died leaves its own. */
    private static void leaveDeadSocket(Path path) {
        try (ServerSocketChannel dead = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            dead.bind(UnixDomainSocketAddress.of(path));
        } catch (IOException unbound) {
            throw new UncheckedIOException(unbound);
        }
    }

    /** @return the shared lane's ssh argv for the host up to its destination, its remote command left out */
    private static List<String> masterCommand(Row host) {
        return HostKeys.sharedSshArgv(host, List.of());
    }

    /** @return what {@code ssh -O <command>} answered the master of {@code argv} */
    private static ProcessOutcome ssh(List<String> argv, String command) {
        List<String> asked = new ArrayList<>(argv);
        asked.addAll(asked.indexOf("--"), List.of("-O", command));
        try {
            return Subprocess.of(asked).timeout(Duration.ofSeconds(20)).runChecked();
        } catch (IOException notRun) {
            throw new IllegalStateException("ssh -O " + command + " did not run", notRun);
        }
    }

    /** @return the pid of the master of {@code argv}, empty when none listens on its socket */
    private static String masterPid(List<String> argv) {
        ProcessOutcome check = ssh(argv, "check");
        Matcher pid = Pattern.compile("Master running \\(pid=(\\d+)\\)").matcher(check.stderr().text());
        return check.succeeded() && pid.find() ? pid.group(1) : "";
    }

    /** @return the Docker calls one client answered per second, times 100, over 20 calls in a row */
    private static long callsPerSecond(DockerClient client) {
        Now.Stopwatch watch = Now.stopwatch();
        for (int call = 0; call < 20; call++) {
            daemonId(client);
        }
        return 20L * 100 * 1_000_000_000L / Math.max(1, watch.elapsedNanos());
    }

    /** @return the snippets a host shell answered per second, times 100, over 20 in a row each allowed {@code cap} */
    private static long snippetsPerSecond(HostShell shell, long cap) {
        Now.Stopwatch watch = Now.stopwatch();
        for (int call = 0; call < 20; call++) {
            assertThat(shell.run("true", cap).ok()).as("a snippet allowed %s s answered", cap).isTrue();
        }
        return 20L * 100 * 1_000_000_000L / Math.max(1, watch.elapsedNanos());
    }

    /** @return a restore's free-room read of the host's Docker disk, its Docker call over a connection of its own */
    private static long freeRoom(Row host) {
        try {
            return RestoreCapacity.dockerAvailableBytes(HOST, new DockerClient(new ProcessDockerTransport(
                HostKeys.sshArgv(host, ProcessDockerTransport.DIAL_STDIO))));
        } catch (IOException unread) {
            throw new UncheckedIOException(unread);
        }
    }

    /**
     * A Docker daemon's own ID, so "the remote" can be proven remote.
     *
     * AIDEV-NOTE: this compared the daemons' OperatingSystem strings, which proves nothing when both machines run the
     * same distribution (daystrom and this workstation are both "Arch Linux": run 1957 failed both tests on it). The
     * daemon ID is minted per daemon. An unreadable daemon answers its own marker, so it never equals the other side.
     */
    private static String daemonId(DockerClient client) {
        try {
            Object id = client.info().get("ID");
            return id != null ? String.valueOf(id) : "no ID from " + client;
        } catch (Exception unreadable) {
            return "unreadable " + client + ": " + unreadable.getMessage();
        }
    }

    /** A freshly minted, genuinely valid ed25519 public key that is NOT the host's. */
    private static String foreignHostKeyLine() {
        Path directory = null;
        try {
            directory = Files.createTempDirectory("hohenheim-foreign-key");
            Path key = directory.resolve("decoy");
            ProcessOutcome minted = Subprocess.of("/usr/bin/ssh-keygen", "-q", "-t", "ed25519",
                "-N", "", "-C", "decoy", "-f", key.toString())
                .mergeStderr().timeout(Duration.ofSeconds(30)).runChecked();
            if (!minted.succeeded()) {
                throw new IOException("ssh-keygen did not produce a decoy key: " + minted.describe());
            }
            String[] parts = Files.readString(directory.resolve("decoy.pub"),
                StandardCharsets.UTF_8).trim().split("\\s+");
            return parts[0] + " " + parts[1];
        } catch (IOException e) {
            throw new IllegalStateException("could not mint a decoy host key", e);
        } finally {
            deleteTree(directory);
        }
    }

    private static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            List<Path> paths = new ArrayList<>(walk.toList());
            for (int index = paths.size() - 1; index >= 0; index--) {
                Files.deleteIfExists(paths.get(index));
            }
        } catch (IOException ignored) {
            // A leftover temp directory is not worth failing a green run over.
        }
    }
}
