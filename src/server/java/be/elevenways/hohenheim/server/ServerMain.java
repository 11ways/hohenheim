package be.elevenways.hohenheim.server;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.SiteAuthProviderModel;
import be.elevenways.hohenheim.server.application.AppImageFollowers;
import be.elevenways.hohenheim.server.application.ArtifactDeploys;
import be.elevenways.hohenheim.server.application.ReleaseEngine;
import be.elevenways.hohenheim.server.auth.types.ProteusRealmOptInTargets;
import be.elevenways.hohenheim.server.backup.borg.BorgAhead;
import be.elevenways.hohenheim.server.build.SandboxedBuilds;
import be.elevenways.hohenheim.server.cluster.AppMoves;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.files.SiteFileBackups;
import be.elevenways.hohenheim.server.dns.DnsNotifier;
import be.elevenways.hohenheim.server.dns.DnsServer;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.hohenheim.server.dns.SecondaryZoneService;
import be.elevenways.hohenheim.server.docker.DockerHealth;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.hohenheim.server.cluster.ClusterNudge;
import be.elevenways.hohenheim.server.host.HostLeases;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.pool.JoinedPoolWatch;
import be.elevenways.hohenheim.server.host.system.SystemStarts;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceMaintenanceWindow;
import be.elevenways.hohenheim.server.instance.InstanceMigrations;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceSnapshots;
import be.elevenways.hohenheim.server.instance.InstanceStats;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.network.LocalNetworkListener;
import be.elevenways.hohenheim.server.proxy.AccessLog;
import be.elevenways.hohenheim.server.proxy.ProxyReloadHooks;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.server.quota.QuotaReconciler;
import be.elevenways.hohenheim.server.security.BanService;
import be.elevenways.hohenheim.server.security.SshAuthWatcher;
import be.elevenways.hohenheim.server.security.SshRecorder;
import be.elevenways.hohenheim.server.spamservice.SpamserviceApp;
import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.hohenheim.server.speed.SpeedRuns;
import be.elevenways.hohenheim.server.stack.StackInstances;
import be.elevenways.hohenheim.server.stack.StackRuntime;
import be.elevenways.hohenheim.server.task.ReconcileInstanceStatus;
import be.elevenways.hohenheim.server.task.ServerHeartbeats;
import be.elevenways.hohenheim.server.traffic.HohenheimTraffic;
import be.elevenways.hohenheim.server.vpn.VpnDnsListener;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.server.ServerZenitRuntime;
import be.elevenways.zenit.server.cli.HostConsole;
import be.elevenways.zenit.server.net.OptInWatch;
import be.elevenways.zenit.server.task.TaskRuntime;
import be.elevenways.zenit.server.task.TaskService;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Server entry point for Hohenheim: {@code ServerZenitRuntime.run} over {@link HohenheimHost}, then {@link #bootSteps};
 * a stop runs {@link #stopSteps}.
 *
 * AIDEV-NOTE: the two lists are the order, and neither is the other reversed: edit them with
 * ShutdownStepTest's pinned names and ShutdownOrderJourneyTest at hand.
 */
public class ServerMain {

    private static ProxyServer proxyServer;
    private static DnsServer dnsServer;
    private static DnsServer insideDnsServer;
    private static SecondaryZoneService secondaryZoneService;

    /**
     * The boot's recovery sweeps: a runtime member, so the runtime's stop lets a sweep still writing its settle
     * finish before the datasource closes.
     *
     * AIDEV-NOTE: once the runtime's stop ended its pools (ServerZenitRuntime.cleanup stops the runtime pools BEFORE it
     * closes the owned resources, where this class's stop steps wait for {@link #STEPS}), {@code BOOT_RECOVERY.get()}
     * throws IllegalStateException ("JobRunner group ... is stopped", JobRunnerGroup.Member.get):
     * a boot step still holding {@link #STEPS} then submits to a stopped pool and throws. {@link HostStep#start} logs
     * that as the step's failure, and the next step is not started because the runtime is no longer ready.
     */
    private static final JobRunnerGroup.Member BOOT_RECOVERY =
        RuntimeJobs.GROUP.member("hohenheim-boot-recovery", JobRunnerGroup.StopMode.DRAIN);

    /** The recovery sweeps this boot queued and their ends: the first heartbeat waits for all of them. */
    private static final List<CompletableFuture<Void>> RECOVERING = new ArrayList<>();

    /**
     * Held by each boot step while it starts and by the stop while its steps run: a stop waits for the step starting,
     * and no step starts once the stop began.
     */
    private static final Object STEPS = new Object();

    public static void main(String[] args) {
        // THE process entry point declares the system identity: the command lines, the boot
        // and every virtual thread, pool and timer started from here carry it, which is what
        // lets HohenheimAccess's gates refuse work that declared no identity at all.
        ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.BOOT, () -> start(args));
    }

    /** Boots the runtime, then starts the boot steps ({@link #startSteps}). */
    private static void start(String[] args) {
        if (ServerZenitRuntime.run(args, HostConsole.SYSTEM, new HohenheimHost())) {
            startSteps(bootSteps());
        }
    }

    /**
     * Starts the steps one by one while the runtime is ready; a step that fails is logged and the next one still
     * starts, as a stop's steps do.
     *
     * AIDEV-NOTE: a stop can come while the steps start (a deploy's restart a minute into the boot, Starfleet
     * 2026-12-04 17:08): its steps ran, the datasource closed, and the boot thread went on to start DNS (whose
     * secondary replication threw "has no datasource") and SFTP. The steps start under {@link #STEPS}, each only while
     * {@link ServerZenitRuntime#isReady}, and the stop's steps run under it too, registered first of all. So no step
     * may wait on anything slow (a stop waits for it): the privileged helper's ask, two shell calls of up to 20 s, is
     * no step but the first heartbeat's work (S2).
     */
    static void startSteps(@NonNull List<HostStep> steps) {
        synchronized (RECOVERING) {
            RECOVERING.clear();
        }
        for (HostStep step : steps) {
            synchronized (STEPS) {
                if (!ServerZenitRuntime.isReady()) {
                    Blast.log("HOHENHEIM: the server is stopping; boot step", step.name(), "and those after it not"
                        + " started");
                    return;
                }
                step.start();
            }
        }
    }

    /**
     * What Hohenheim starts once HTTP accepts, in order; a step that throws is logged and the next one starts
     * ({@link HostStep#start}).
     *
     * The secret-normalization hooks (the site enable invariant, dyndns token hashing) are no step here: they install
     * via the discovered HohenheimWriteHooks ZenitModule at the MODULES stage, BEFORE the HTTP server binds. (Dyndns
     * tokens live hashed in dns_dyndns_credentials; DynamicDnsService.mintFor is the one writer.)
     */
    static @NonNull List<HostStep> bootSteps() {
        return List.of(
            // First: the stop is registered before any step starts, so a stop during the boot waits for the step
            // starting and stops what started (start's doc).
            HostStep.always("shutdown registration", ServerMain::registerShutdown),
            // Right after the stop, as pages are served already: a restart of the machine since its last reading makes
            // that reading old. One read of a file of this machine.
            HostStep.always("machine start", SystemStarts::lookHere),
            // Stacks: prove the Docker daemon is reachable, loudly, before anything
            // trusts it (a missing socket used to degrade completely silently); a
            // node without the stacks role never constructs a DockerClient here.
            HostStep.always("docker probe", DockerHealth::probeAtBoot),
            HostStep.on(HohenheimRoles.Role.STACKS, "stack recovery",
                "stack runtime not started, interrupted-deploy sweep skipped", ServerMain::recoverStacks),
            HostStep.on(HohenheimRoles.Role.DATABASES, "database adoption",
                "managed-database adoption skipped, no databases run here", ServerMain::adoptDatabases),
            HostStep.on(HohenheimRoles.Role.INSTANCES, "instance recovery",
                "interrupted-migration settle skipped, no instances run here", ServerMain::recoverInstances),
            // Whether a record here is in a move, read once: while none is, a person's save of an access list, a rule
            // or a protected path reads nothing a move would refuse it for (MoveWork.anyInMove). Every role: an
            // address of its own moves from a server serving sites alone too.
            HostStep.always("move holds", () -> recover(AppMoves::judgeHolds)),
            // A restart mid-build leaves its build row running, and a running row refuses every later deploy of its
            // instance (deploy_in_progress). Settled beside the release recovery but on no role: builds run wherever
            // the deploy funnel runs, and the instance's operation claim (not this process's roles) proves a row dead.
            // Virtual thread: the claim may wait out a rival controller's live build.
            HostStep.always("build recovery", () -> recover(SandboxedBuilds::recoverInterrupted)),
            // A controller killed mid-dump leaves its dump row UPLOADING and possibly a committed artifact; the same
            // process-start fence as the backup settle.
            HostStep.on(HohenheimRoles.Role.DATABASES, "database dump recovery",
                () -> recover(DatabaseBackups::recoverInterrupted)),
            HostStep.on(HohenheimRoles.Role.PROXY, "file backup recovery",
                () -> recover(SiteFileBackups::recoverInterrupted)),
            HostStep.on(HohenheimRoles.Role.PROXY, "release recovery",
                "release recovery skipped, no sites are served here", ServerMain::recoverReleases),
            // The spam service it uses: its own app put online for a former child process, then the connection, which
            // retries in the background; never hold HTTP/proxy/DNS startup on its answer.
            HostStep.on(HohenheimRoles.Role.FIREWALL, "spamservice", "spam service connection not booted",
                SpamserviceApp::boot),
            HostStep.on(HohenheimRoles.Role.PROXY, "proxy listeners", "proxy listeners not started",
                ServerMain::startProxy),
            // Once, in the background: the keys programs sent in an address, in the log files kept from before the
            // access log hid them.
            HostStep.on(HohenheimRoles.Role.PROXY, "keys in kept logs", AccessLog::hideKeptKeys),
            HostStep.on(HohenheimRoles.Role.DNS, "dns", "zone store, federation and DNS listeners not started",
                ServerMain::startDns),
            // The names on networks of one's own: their forwarders ask the inside listener wherever networks are kept
            // or the zone store is served: a server keeping guests without the DNS role, and a DNS-only one.
            HostStep.onAny(List.of(HohenheimRoles.Role.INSTANCES, HohenheimRoles.Role.DNS), "inside names",
                "inside name listener not started, no networks are kept here", ServerMain::startInsideNames),
            // The names answered on this machine's local networks where an operator switched them on; nothing at all
            // while none is (the keep every minute follows from then on).
            HostStep.on(HohenheimRoles.Role.INSTANCES, "local network names",
                "local network names not answered, no guests are kept here", LocalNetworkListener::follow),
            // Its address and names are served now: a master that marked this server as not answering while it was down
            // asks it again at once, in the background.
            HostStep.always("master told", ClusterNudge::serving),
            // SFTP to app files, when the operator turned it on: the Files tab's third lane, on
            // every node that serves the Files tab. A failure to bind is kept for the dashboard's
            // attention band, never a refused boot.
            HostStep.always("sftp server", HohenheimSftp::startIfEnabled),
            // The servers' first reading after the start (S1): the helper of this machine asked, then every heartbeat
            // this node runs, once every recovery queued above ended; it holds up no step and no stop (S2).
            HostStep.always("first heartbeat", ServerMain::askFirstHeartbeat));
    }

    /**
     * Every shutdown step, in order, each one independent of the others.
     *
     * AIDEV-NOTE: a step that throws is logged and the next one still runs ({@link HostStep#stop}). They used to
     * share one lambda, so a throwing proxy or DNS stop skipped the old spam service child's process-group
     * cleanup (a setsid child that outlives the JVM outside systemd), the journalctl follow
     * and the host lease hand-back. The ingress stops first, then what it feeds (the ban
     * writer), then the workers, and the host leases go back last: every step that writes
     * the database runs before the runtime closes it.
     */
    static @NonNull List<HostStep> stopSteps() {
        return List.of(
            HostStep.always("proxy listeners", () -> {
                if (proxyServer != null) {
                    proxyServer.stop();
                }
            }),
            HostStep.always("dns listeners", () -> {
                if (dnsServer != null) {
                    dnsServer.stop();
                }
                if (insideDnsServer != null) {
                    insideDnsServer.stop();
                }
                VpnDnsListener.stop();
                LocalNetworkListener.stop();
            }),
            // What the stopped listeners counted is written before the files' process ends.
            HostStep.always("traffic totals", HohenheimTraffic::stop),
            // No viewer subscribes once the ingress stopped; the daemon stats streams and their pumps end here.
            HostStep.always("instance stats streams", InstanceStats::shutdown),
            HostStep.always("secondary zone replication", () -> {
                if (secondaryZoneService != null) {
                    secondaryZoneService.stop();
                }
            }),
            HostStep.always("sftp server", HohenheimSftp::stop),
            HostStep.always("spamservice", () -> SpamserviceConnection.get().shutdown()),
            // Destroy the journalctl child; a leaked follow survives the JVM.
            HostStep.always("ssh auth watcher", SshAuthWatcher.INSTANCE::stop),
            HostStep.always("ssh recorder", SshRecorder.INSTANCE::stop),
            // The automatic bans the stopped listeners and watcher queued are written now, not after the close.
            HostStep.always("ban writer", ServerMain::drainBanWriter),
            HostStep.on(HohenheimRoles.Role.STACKS, "stack workers", () -> StackRuntime.get().stopWorkers()),
            // A maintenance window an operation still holds (a folder move, a restore) ends before the datasource
            // closes: its app's status is put back and its history written by itself, never left for the next boot's
            // sweep with "has no datasource" logged (rehearsal R18B N1). Before the leases: its stamp is fenced.
            HostStep.always("maintenance windows", InstanceMaintenanceWindow::awaitEnded),
            // A measurement this process follows lives and dies with it: its program is asked to stop by its identity
            // and the stop waits, within the program's own bound, until its follower recorded "stopped" (a hold awaits
            // in-flight work). Its follower noticed the runtime leaving READY already; this awaits what is left.
            HostStep.always("speed measurements", SpeedRuns::stopFollowed),
            // Hand the host leases back so a successor controller does not have to
            // wait out the TTL; a crash still recovers through expiry.
            HostStep.always("host leases", () -> HostLeases.production().releaseAll()));
    }

    private static void recoverStacks() {
        // A restart mid-deploy leaves stacks claiming "deploying", which would
        // disable their monitoring forever. Swept on a virtual thread: the sweep
        // does live Docker inspects (60s timeout each), and a wedged daemon --
        // a common reason for the restart -- must never hold the proxy, DNS and
        // security engine off the wire for it. A monitor tick racing the sweep
        // is safe: both serialize on the per-stack worker.
        recover(() -> StackRuntime.get().resetInterruptedDeploys());
        // The documented migration of the stack lowering onto instances: a stack whose
        // services own no instances is re-deployed under the contract onto its
        // EXISTING volumes, and its pre-lowering containers are retired one by one
        // (only where the daemon still attributes them to that stack). Idempotent.
        recover(StackInstances::adoptExisting);
    }

    private static void adoptDatabases() {
        // The documented migration of the database lowering onto instances: a database
        // record predating it owns no instance, so it gets one and is re-deployed
        // onto its EXISTING data volume rather than being abandoned with a running
        // container nothing tracks. Idempotent, so it is a fast no-op once adopted.
        // Then every redis engine whose stored environment names no password gets one,
        // which its next start demands. First of all, every record a stopped controller
        // left provisioning goes back to the provisioning pool, which adoption leaves alone.
        // Virtual thread: it does live daemon work per record.
        recover(() -> {
            new DatabaseService().recoverInterruptedProvisioning();
            DatabaseInstances.adoptExisting();
            new DatabaseService().repairRedisPasswords();
        });
    }

    private static void recoverInstances() {
        // A controller killed mid-migration leaves a record MIGRATING with its
        // destination pointer set; the settle decides rollback vs completion from
        // daemon attribution so ownership can never stay split. Virtual thread:
        // it does live daemon work on up to two hosts per record.
        //
        // The reservation ledger drifted whenever an instance write was refused AFTER the
        // owner buckets were spent, before charged saves became one transaction; a deployed
        // ledger may still carry that drift. Recomputed from the live rows here, so a drifted
        // control plane heals on the next boot instead of locking an owner out one refusal at
        // a time.
        //
        // AIDEV-NOTE: the reconcile runs AFTER the migration settle, on the same
        // thread, never beside it. The settle moves host bookings (a completed handoff
        // books the destination, a rollback closes the window) with hookless writes, and the
        // reconcile reads migrate_reserved_mb as truth: run concurrently, it could correct a
        // bucket mid-move. Still off the boot thread, like every other daemon-touching settle here.
        recover(() -> {
            try {
                InstanceMigrations.recoverInterrupted();
            } finally {
                QuotaReconciler.reconcile();
            }
        });
        // A controller killed mid-upload leaves a backup row UPLOADING forever
        // (invisible to the dashboard, never swept) and possibly a committed
        // artifact; killed mid-capture it leaves a FAILED snapshot row whose
        // payload nothing reclaims. Both settles fence on the process start time,
        // so rows written by THIS process (live operations) are never touched.
        // Virtual threads: both do target/daemon I/O.
        recover(InstanceBackups::recoverInterrupted);
        recover(() -> new InstanceSnapshots().recoverInterrupted());
        // A controller killed mid-capture or mid-restore leaves the INSTANCE ROW
        // stamped capturing/restoring, and only the in-process outcome paths clear
        // those -- so the record refused deploy, stop, backup and snapshot forever
        // (destroy was the only escape). Same process-start fence as the two settles
        // above; the capture lane settles from daemon truth, an interrupted restore
        // settles to error because the payload may be half-written. Virtual thread:
        // it asks the daemon per record.
        recover(InstanceService::recoverInterrupted);
        // A move between servers a stop interrupted: an app leaving here is settled with the server it was going to
        // (landed there: taken out of service here; not: here again), an arrival half landed here is taken back, and
        // the move staging an earlier process left is swept. Asks the master: off the boot thread.
        recover(AppMoves::recoverInterrupted);
        // This start's own first judgement of every app, so an app that never stopped reads running in seconds: the
        // task's boot run is shared with a start moments before (a deploy starts twice) and may be left out.
        recover(ReconcileInstanceStatus::askAfterStart);
        // Borg on every server computers back up to, for the same reason: an update may bring another one, and the boot
        // run of the sweep that keeps it may be left out. Builds in the background.
        recover(BorgAhead::everywhere);
        // Every shared folder enters its machine's ledger of group numbers with its own number, which a helper older
        // than 23 never wrote, so another installation's claim passes its number by; SettleSharedGroups asks again
        // daily. Asks each server's helper: off the boot thread.
        recover(SharedFolders::settleLedgers);
        // A measurement whose follower is gone (a stop, a crash, a rollback cut it off) is judged by its machine, never
        // signalled: still running there it is left; gone, the result it wrote is its outcome, without one "outcome
        // unknown"; a machine that does not answer keeps it running, asked again every minute. Off the boot thread.
        recover(SpeedRuns::settle);
    }

    private static void recoverReleases() {
        // A restart mid-release leaves a durable operation claiming to be in
        // flight: pre-switch ones lose their candidate (the prior release was
        // never replaced), a half-flipped switch is completed and a lost drain is
        // finished. Virtual thread for the same reason as the stack sweep: it
        // does live daemon work and must never hold the listeners off the wire.
        recover(() -> oneAfterAnother(
            ArtifactDeploys::recoverInterrupted,
            ReleaseEngine::recoverInterrupted,
            // Its programs follow the releases kept, which the recovery above settled; one it could not settle still
            // has its rows, and no program a row names is removed.
            ArtifactDeploys::removeSupersededOfAll,
            // After the recovery it depends on: what serves is settled, so the containers taking their image from an
            // app that a stop left behind a switch are restarted on it now.
            AppImageFollowers::convergeAll));
        // Preview lifetimes are one-shot record schedules: a deadline missed
        // while down fires at the framework sweeper's next pass, no boot sweep.
    }

    /** Runs sweeps that need each other's order, never each other's success: one that fails is logged, the next runs. */
    private static void oneAfterAnother(@NonNull Runnable... sweeps) {
        for (Runnable sweep : sweeps) {
            try {
                sweep.run();
            } catch (RuntimeException failed) {
                Blast.log("HOHENHEIM: a boot recovery sweep failed, the next one runs -", failed);
            }
        }
    }

    /** Queues one recovery sweep of this boot on {@link #BOOT_RECOVERY}; its failure is logged when it ends. */
    private static void recover(@NonNull Runnable sweep) {
        CompletableFuture<Void> ended = BOOT_RECOVERY.get().runAsync(sweep);
        ended.whenComplete((done, failed) -> {
            if (failed != null) {
                Blast.log("HOHENHEIM: a boot recovery sweep failed -", failed);
            }
        });
        synchronized (RECOVERING) {
            RECOVERING.add(ended);
        }
    }

    /**
     * Asks the first heartbeat once every recovery sweep this boot queued ended, on {@link #BOOT_RECOVERY}: the step
     * itself waits for nothing.
     *
     * AIDEV-NOTE: a heartbeat run before that recovery settled reads a server half settled: the Docker reconcile's
     * ReleaseEngine.dropVanishedKept destroys a kept release whose container the daemon no longer has while
     * ReleaseEngine.recoverInterrupted has not yet finished the release operation a stop interrupted (a drain or a
     * switch naming that release), and the storage reading's DiskPools.observe settles an interrupted disk-pool
     * operation from its journal (finishes or takes it apart) beside the recovery's own daemon and database work. S1
     * fired the Docker heartbeat at boot, before that recovery; the first run is asked here instead (S2).
     */
    private static void askFirstHeartbeat() {
        CompletableFuture<?>[] sweeps;
        synchronized (RECOVERING) {
            sweeps = RECOVERING.toArray(new CompletableFuture<?>[0]);
        }
        CompletableFuture.allOf(sweeps).whenComplete((done, failed) -> {
            try {
                BOOT_RECOVERY.get().fireAndForget(ServerMain::firstHeartbeat);
            } catch (IllegalStateException stopped) {
                Blast.log("HOHENHEIM: the first heartbeat was not asked: the server is stopping");
            }
        });
    }

    /** The servers' first reading after the start: this machine's helper, then every heartbeat this node runs. */
    private static void firstHeartbeat() {
        ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.BOOT, () -> {
            if (!ServerZenitRuntime.isReady()) {
                Blast.log("HOHENHEIM: the first heartbeat was not asked: the server is stopping");
                return;
            }
            PrivilegedHelperCheck.askLocal();
            ServerHeartbeats.askAll();
            // A pool of drives as they are is looked at within seconds of a member leaving or coming back.
            JoinedPoolWatch.install();
        });
    }

    private static void startProxy() {
        proxyServer = new ProxyServer();
        proxyServer.start();
        ProxyReloadHooks.install();
        // Site auth gates live on the proxy: name each Proteus realm a live upgrade left failing closed.
        OptInWatch.install(HohenheimSettings.ProxyAuth.PROTEUS_ALLOW_PRIVATE_NETWORKS,
            SiteAuthProviderModel.SCHEMA, ProteusRealmOptInTargets::targetsOf);
    }

    private static void startDns() {
        // The zone store loads regardless of the listeners so zones stay
        // editable (and the internal ACME publisher functional in tests)
        // while the DNS server itself is disabled.
        DnsZoneStore.INSTANCE.reload();

        // Federation: NOTIFY secondaries when a primary zone's serial bumps
        // (admin edits and the ACME publisher both funnel through bumpSerialAndReload),
        // and replicate secondary zones from their primary peers.
        DnsZoneStore.INSTANCE.setOnZoneChanged(DnsNotifier.INSTANCE::notifyZonePeers);
        secondaryZoneService = new SecondaryZoneService(DnsZoneStore.INSTANCE);

        dnsServer = new DnsServer();
        dnsServer.setSecondaryService(secondaryZoneService);
        dnsServer.startIfEnabled();
        // The VPN devices' names, answered on this server's own VPN address when it is a device (PollVpnNames follows
        // that address every minute).
        VpnDnsListener.follow();
        secondaryZoneService.start();
    }

    /**
     * Starts the inside listener over the zone store, loading the store first where the DNS role did not.
     *
     * AIDEV-NOTE: the store answers changes from then on by itself (GeneratedDnsRecords bumps and reloads it), so a
     * node without the DNS role only needs its first load here.
     */
    private static void startInsideNames() {
        if (!HohenheimRoles.enabled(HohenheimRoles.Role.DNS)) {
            DnsZoneStore.INSTANCE.reload();
        }
        insideDnsServer = DnsServer.startInsideIfConfigured();
    }

    /**
     * Hands the shutdown steps to the runtime's own stop, before the first managed child can start.
     *
     * AIDEV-NOTE: an OWNED RESOURCE of the runtime, never a JVM shutdown hook of our own. The runtime closes its owned
     * resources in reverse registration order after its pools ended, and the datasource registered first, so these
     * steps run (and their workers drain) while it is still open. A hook of our own ran BESIDE the runtime's hook and
     * lost that race on every stop: the DNS secondary refresh and a proxy reload logged "Datasource is required but
     * was null".
     */
    private static void registerShutdown() {
        ServerZenitRuntime.registerOwnedResource(() -> ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.SHUTDOWN,
            () -> {
                synchronized (STEPS) {
                    stopSteps().forEach(HostStep::stop);
                }
            }));
    }

    private static void drainBanWriter() {
        try {
            BanService.INSTANCE.awaitPendingWrites();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while the ban writer drained", interrupted);
        }
    }

    public static ProxyServer getProxyServer() {
        return proxyServer;
    }

    /** Test/embedding seam: adopt an externally constructed proxy server (null detaches). */
    public static void adoptProxyServer(ProxyServer server) {
        proxyServer = server;
    }

    /** Test/embedding seam: adopt an externally constructed DNS server (null detaches). */
    public static void adoptDnsServer(DnsServer server) {
        dnsServer = server;
    }

    public static TaskService getTaskService() {
        return TaskRuntime.service();
    }

    public static DnsServer getDnsServer() {
        return dnsServer;
    }

    /** @return the inside listener this server started at boot, running or not; null when none is configured */
    public static DnsServer getInsideDnsServer() {
        return insideDnsServer;
    }

    /** Test/embedding seam: adopt an externally constructed inside listener (null detaches). */
    public static void adoptInsideDnsServer(DnsServer server) {
        insideDnsServer = server;
    }
}
