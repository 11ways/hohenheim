package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.AttentionSubject;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.OnboardingStage;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.host.HostStanding;
import be.elevenways.hohenheim.host.PreflightCheckView;
import be.elevenways.hohenheim.model.HostMode;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.PortAllocationModel;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.DataDirectory;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.docker.DockerHealth;
import be.elevenways.hohenheim.server.files.ServedFolders;
import be.elevenways.hohenheim.server.host.DiskSpace;
import be.elevenways.hohenheim.server.host.HostDisk;
import be.elevenways.hohenheim.server.host.HostFact;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.HostStorage;
import be.elevenways.hohenheim.server.host.LoopDirectIo;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.host.StorageDevice;
import be.elevenways.hohenheim.server.host.StorageHealthSources;
import be.elevenways.hohenheim.server.instance.AreaData;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.ProgramUse;
import be.elevenways.hohenheim.server.host.ServerProgram;
import be.elevenways.hohenheim.server.host.ServerProgramCheck;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.host.SystemMirror;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.server.host.system.SystemAlerts;
import be.elevenways.hohenheim.server.host.system.SystemSummary;
import be.elevenways.hohenheim.server.host.system.SystemWords;
import be.elevenways.hohenheim.server.runtime.IncusRootDiskCount;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import be.elevenways.protoblast.common.platform.PlatformSeam;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.server.task.VerifyWorkloadIsolation;
import be.elevenways.hohenheim.server.traffic.UsageTrouble;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.server.page.SettingsPage;
import be.elevenways.zenit.cms.common.resource.HeldRecords.Holder;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.zenit.server.peer.KeptRow;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.TaskStatus;
import be.elevenways.zenit.common.task.orm.SystemTaskHistoryModel;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import be.elevenways.hohenheim.model.DynamicDnsNameModel;
import be.elevenways.hohenheim.server.dns.DynamicDnsClient;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

import static be.elevenways.hohenheim.server.cms.AttentionItems.byHost;
import static be.elevenways.hohenheim.server.cms.AttentionItems.item;
import static be.elevenways.hohenheim.server.cms.AttentionItems.literal;
import static be.elevenways.hohenheim.HohenheimSlugs.ADMIN;

/**
 * The host tier's attention items: the local daemon, host admission and the port ledger.
 *
 * Reads the boot probe's recorded answer and stored rows only; a host is never dialled per render.
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
public final class HostAttention {

    /** How long a claim may sit in {@code releasing} before it is an alarm: two hourly
     *  reconciler sweeps should have observed and freed it by then. */
    static final Duration RELEASING_STUCK_AFTER = Duration.ofHours(2);

    private HostAttention() {
    }

    /**
     * A docker-requiring node whose probe found no daemon: a red item, not silence.
     *
     * @param health the probe to read, injectable so the decision is testable without a daemon
     * @return the item, or null when the daemon answered or no role needed it
     */
    public static @Nullable AttentionItem dockerUnreachable(@NonNull DockerHealth health) {
        if (health.status() != DockerHealth.Status.UNREACHABLE) {
            return null;
        }
        return item(AttentionSeverity.ERROR, "cubes",
            HohenheimMicrocopy.ATTENTION_TITLE.of("docker_unreachable"),
            literal(health.problem()),
            CmsRoutes.list(ADMIN, SettingsPage.DEFAULT_SLUG),
            HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_settings"));
    }

    /**
     * Every host that takes no new apps by its verdict ({@link HostVerdict}), and every host that holds apps back.
     *
     * AIDEV-NOTE: ONE item per host, from the verdict the Hosts list and the host page word, titled by its standing
     * ({@link HostStanding#attentionTitle}: "cannot run apps yet" before admission, "takes no new apps" after): a
     * waiting host says why it waits ("Never checked yet", its failed required checks) with Check and admit; an
     * ADMITTED host the gate refuses (a stale memory reading, a posture, a check that no longer passes) says the gate's
     * own words with the remedy that clears them (Check again re-measures; a posture or a trust decision opens the
     * host). Starfleet's local host was once refused by placement over a memory reading from 2026-08-29 while
     * nothing raised it. A cordoned host is a deliberate state and raises nothing until an app waits on it, and
     * an item is the ROOT of what its host holds back: it names how many apps wait for it and the dashboard folds
     * their own items under it. It states the checklist's admission stage, so while that step is open the step
     * presents it. Gated on the same roles that put the Hosts list in the panel, so the link always exists.
     */
    public static void hostsTakingNoApps(List<AttentionItem> items) {
        hostsTakingNoApps(items, AppHealth.heldBackByHost());
    }

    /** @param heldBack what each host holds back ({@link AppHealth#heldBackByHost}), read once for the tier */
    static void hostsTakingNoApps(List<AttentionItem> items, Map<Integer, AppHealth.HeldBack> heldBack) {
        List<Row> servers = Models.get(HostModel.class).find().all();
        Map<Integer, HostVerdict> verdicts = HostVerdict.ofAll(servers);
        for (Row server : servers) {
            int id = server.get(HostModel.ID);
            HostVerdict verdict = verdicts.get(id);
            AppHealth.HeldBack held = heldBack.get(id);
            AttentionSeverity raised = verdict.standing().severity();
            if (raised == null && held == null) {
                continue;
            }
            String name = server.get(HostModel.NAME);
            // A host that raises nothing itself but holds apps back warns for them.
            items.add(item(raised != null ? raised : AttentionSeverity.WARNING, "server",
                verdict.standing().attentionTitle(name), raised != null ? verdict.reason() : held.reason(),
                CmsRoutes.open(ADMIN, HohenheimSlugs.HOSTS, id),
                verdict.remedyAction(name))
                .about(AttentionSubject.host(id), heldBackText(held))
                .forStage(OnboardingStage.ADMISSION));
        }
    }

    /**
     * The host checks that raise a warning item of their own, each with its attention title: a privileged helper that
     * does not do what this controller asks of it ({@link PrivilegedHelperCheck}: missing, older, ungranted, or
     * installed without an area it keeps folders on), a btrfs volume root that counts nothing or does not keep its
     * count ({@link VolumeBackends#ACCOUNTING_CHECK}), and a btrfs storage pool whose count is not kept or not known
     * ({@link IncusRootDiskCount#POOL_ACCOUNTING_CHECK}, a pool not kept being counted again by Hohenheim itself).
     * Each other finding names what clears it; a server that stores no such check (a root controller, another
     * filesystem) raises nothing.
     */
    private static final Map<String, String> WARNING_CHECKS = Map.of(
        PrivilegedHelperCheck.NAME, "helper_behind",
        VolumeBackends.ACCOUNTING_CHECK, "volume_accounting_off",
        IncusRootDiskCount.POOL_ACCOUNTING_CHECK, "pool_accounting");

    /** Every server whose {@link #WARNING_CHECKS} check stored a warning, with that check's finding. */
    static void helpersBehind(@NonNull List<AttentionItem> items) {
        for (Row server : Models.get(HostModel.class).find().all()) {
            int id = server.get(HostModel.ID);
            WARNING_CHECKS.forEach((check, title) -> {
                if (!HostPreflight.STATUS_WARN.equals(HostPreflight.storedCheckStatus(server, check))) {
                    return;
                }
                items.add(serverItem(AttentionSeverity.WARNING, "server",
                    HohenheimMicrocopy.ATTENTION_TITLE.of(title)
                        .withArg("host", String.valueOf((Object) server.get(HostModel.NAME))),
                    HostPreflight.storedFinding(server, check), server)
                    .about(AttentionSubject.host(id), null));
            });
        }
    }

    /**
     * Every program a server lacks that something configured there needs ({@link ServerProgramCheck}): one item per
     * program and server, naming what is refused without it and that the installer brings it. A missing program
     * nothing there needs yet raises nothing; the server's page says it. The servers this one manages are read off
     * their kept records, with what needed it as each server judged it when it was checked.
     */
    public static void programsMissing(@NonNull List<AttentionItem> items) {
        for (Row server : Models.get(HostModel.class).find().all()) {
            ServerProgramCheck.Stored stored = ServerProgramCheck.storedOf(server);
            if (stored == null || stored.missing().isEmpty()) {
                continue;
            }
            int id = server.get(HostModel.ID);
            RouteTarget page = serverPage(server);
            ServerProgramCheck.neededNow(server, stored.missing()).forEach((program, uses) -> items.add(
                programItem(program, uses, ServerPrograms.nameOf(server), page,
                    page == null ? null : openServer(server)).about(AttentionSubject.host(id), null)));
        }
        for (KeptRow kept : ClusterLists.rows(Models.get(HostModel.class), HostModel.MODEL_ID)) {
            ServerProgramCheck.Stored stored = kept.readable() ? ServerProgramCheck.storedOf(kept) : null;
            Holder holder = ClusterLists.holderOf(kept);
            if (stored == null || stored.missing().isEmpty() || holder == null) {
                continue;
            }
            // A managed server's own machine is its "local" row there: it is named as the server it is.
            String name = HostModel.LOCAL_HOST_NAME.equals(kept.get(HostModel.NAME)) ? holder.name()
                : String.valueOf((Object) kept.get(HostModel.NAME));
            ServerProgramCheck.neededAsTold(stored).forEach((program, uses) -> items.add(programItem(program, uses,
                name, CmsRoutes.list(ADMIN, HohenheimSlugs.SERVERS),
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_linked_servers"))));
        }
    }

    /**
     * One item per kind of what a server's own updates ask of somebody (SystemAlerts), naming every server it is so
     * of: this install's machines, each once, and those of the servers it manages, off their kept records.
     */
    public static void systemsToUpdate(@NonNull List<AttentionItem> items) {
        Map<String, SystemSummary> machines = new LinkedHashMap<>();
        Map<String, String> names = new HashMap<>();
        Map<String, String> pages = new HashMap<>();
        List<Row> all = Models.get(HostModel.class).find().all();
        int controllerId = HostModel.localHostId();
        for (Row server : all) {
            SystemSummary summary = SystemSummary.of(server);
            String machine = ServerMachines.keyOf(server);
            if (summary != null && machines.putIfAbsent(machine, summary) == null) {
                names.put(machine, ServerMachines.nameOf(ServerMachines.recordsOf(server, all), controllerId));
                pages.put(machine, SystemTab.keyOf(server));
            }
        }
        for (KeptRow kept : ClusterLists.rows(Models.get(HostModel.class), HostModel.MODEL_ID)) {
            SystemSummary summary = kept.readable() ? SystemSummary.of(kept) : null;
            Holder holder = ClusterLists.holderOf(kept);
            if (summary != null && holder != null) {
                String key = ServerMachines.keyOf(kept);
                String machine = holder.name() + "/" + key;
                if (machines.putIfAbsent(machine, summary) == null) {
                    names.put(machine, ServerMachines.LOCAL.equals(key) ? holder.name()
                        : String.valueOf((Object) kept.get(HostModel.NAME)));
                    pages.put(machine, kept.listKey());
                }
            }
        }
        for (SystemAlerts alert : SystemAlerts.values()) {
            List<String> named = new ArrayList<>();
            List<String> said = new ArrayList<>();
            List<SystemSummary> summaries = new ArrayList<>();
            List<String> opened = new ArrayList<>();
            machines.forEach((machine, summary) -> {
                if (alert.of(summary)) {
                    String name = names.get(machine);
                    named.add(name);
                    summaries.add(summary);
                    opened.add(pages.get(machine));
                    said.add(alert == SystemAlerts.OVERDUE ? name + " " + summary.security()
                        : alert == SystemAlerts.RESTART && summary.kernel() != null ? name + " " + SystemWords.kernel(summary.kernel())
                        : name);
                }
            });
            if (!named.isEmpty()) {
                items.add(item(AttentionSeverity.WARNING, "server",
                    HohenheimMicrocopy.ATTENTION_TITLE.of("system_" + alert.key()).withArg("count", named.size())
                        .withArg("host", named.getFirst()),
                    named.size() == 1 ? askedOf(alert, summaries.getFirst()) : literal(String.join(", ", said)),
                    named.size() == 1 ? CmsRoutes.subpage(ADMIN, HohenheimSlugs.HOSTS, opened.getFirst(),
                        HohenheimSlugs.Tab.SYSTEM) : CmsRoutes.list(ADMIN, HohenheimSlugs.SERVERS),
                    named.size() == 1 ? HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_host")
                        .withArg("name", named.getFirst())
                        : HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_linked_servers")));
            }
        }
    }

    /** @return what one server's updates ask, for a title that names the server already */
    private static @NonNull Microcopy askedOf(@NonNull SystemAlerts alert, @NonNull SystemSummary summary) {
        return switch (alert) {
            case OVERDUE -> SystemTab.words("list_security").withArg("count", summary.security());
            case RESTART -> summary.kernel() == null ? SystemTab.words("verdict_restart_asked")
                : SystemTab.words("kernel_waits").withArg("kernel", SystemWords.kernel(summary.kernel()));
            case UNWELL -> SystemTab.words(summary.healthy() ? "last_install_wrong" : "packages_damaged");
        };
    }

    /** @return the item of one missing program something needs on the server named {@code server} */
    private static @NonNull AttentionItem programItem(@NonNull ServerProgram program, @NonNull List<ProgramUse> uses,
                                                      @NonNull String server, @Nullable RouteTarget target,
                                                      @Nullable Microcopy action) {
        return new AttentionItem(AttentionSeverity.WARNING, "server",
            HohenheimMicrocopy.HOST_PROGRAM.of("missing_title").withArg("program", program.command())
                .withArg("server", server),
            (program.installedBy().installs()
                ? HohenheimMicrocopy.HOST_PROGRAM.of("install_missing_detail").withArg("action",
                    ServerPrograms.INSTALL_ACTION) : HohenheimMicrocopy.HOST_PROGRAM.of("missing_detail"))
                .withArg("refused", ServerProgramCheck.refusedBy(uses)).withArg("server", server),
            target, action);
    }

    /**
     * Every disk filling up ({@link DiskFill}): each filesystem the controller writes its database, backups and dumps
     * to, measured here, and with {@code hosts} each host's instance-data disk from its stored fresh reading. ONE item
     * per filesystem: a local host whose volume root shares a controller disk is that disk's item.
     *
     * AIDEV-NOTE: Robbedoes' root disk filled to 89% under kept backup archives on 2026-10-30, the nightly dump ran
     * out of room and took the shared MongoDB container down with it, and nothing said so for weeks: the live hosts
     * have no mail transport, so the dashboard is the one channel an operator is sure to see.
     *
     * @param hosts whether host workloads run here, so hosts carry disks of their own
     */
    static void disksFillingUp(@NonNull List<AttentionItem> items, boolean hosts) {
        disksFillingUp(items, hosts, store -> DISKS.require().of(store));
    }

    /** The seam behind the controller's own disk readings, which a capture of the dashboard pins. */
    public static final PlatformSeam<DiskMeasure> DISKS = PlatformSeam.withDefault(DiskMeasure.class,
        HostAttention::spaceOf);

    /** Reads one filesystem's size and room. */
    public interface DiskMeasure {

        /** @return the reading, null when the filesystem cannot say */
        @Nullable DiskSpace of(@NonNull FileStore store);
    }

    /**
     * {@link #disksFillingUp(List, boolean)} with the controller's filesystems measured by {@code measure}, so a test
     * proves the projection without filling a disk.
     */
    public static void disksFillingUp(@NonNull List<AttentionItem> items, boolean hosts,
                                      @NonNull Function<FileStore, @Nullable DiskSpace> measure) {
        // Only a store that answered counts as reported: a local host on a store the controller could not measure
        // still speaks from its own stored reading.
        Set<FileStore> seen = new HashSet<>();
        Set<FileStore> measured = new HashSet<>();
        for (Supplier<String> setting : List.<Supplier<String>>of(() -> DataDirectory.path().toString(),
                () -> DatabaseBackups.backupRoot().toString())) {
            Path path = pathOf(setting);
            FileStore store = path == null ? null : DiskSpace.storeOf(path);
            DiskSpace space = store == null || !seen.add(store) ? null : measure.apply(store);
            if (space == null) {
                continue;
            }
            measured.add(store);
            AttentionSeverity severity = space.fill().severity();
            if (severity != null) {
                items.add(item(severity, "hard-drive",
                    HohenheimMicrocopy.ATTENTION_TITLE.of("controller_disk").withArg("path", path.toString()),
                    space.fillWords()));
            }
        }
        if (!hosts) {
            return;
        }
        Path volumeRoot = pathOf(VolumeBackends::volumeRoot);
        FileStore localVolumes = volumeRoot == null ? null : DiskSpace.storeOf(volumeRoot);
        Instant now = Now.instant();
        for (Row server : Models.get(HostModel.class).find().all()) {
            boolean local = HostMode.LOCAL.declaredBy(server);
            if (readsFilesystems(server)) {
                // The minute reading judged every filesystem that matters (UsageTrouble); a controller's store said
                // above is not said twice.
                List<UsageTrouble.Finding> findings = UsageTrouble.of(server, UsageTrouble.Rule.DISK);
                Map<String, Microcopy> names = UsageTrouble.diskNamesFor(server, findings);
                for (UsageTrouble.Finding finding : findings) {
                    FileStore store = local ? DiskSpace.storeOf(Path.of(finding.mount())) : null;
                    if (store == null || !measured.contains(store)) {
                        items.add(troubleItem(server, finding, names, now));
                    }
                }
                if (HostDisk.judgedByReading(server)) {
                    continue;
                }
            }
            if (local && localVolumes != null && measured.contains(localVolumes)) {
                continue;
            }
            HostDisk.Reading reading = HostDisk.storedOf(server);
            AttentionSeverity severity = reading == null || !reading.fresh() ? null : reading.space().fill().severity();
            if (severity == null) {
                continue;
            }
            items.add(serverItem(severity, "hard-drive",
                HohenheimMicrocopy.ATTENTION_TITLE.of("host_disk").withArg("name", server.get(HostModel.NAME)),
                reading.space().fillWords(), server));
        }
    }

    /**
     * Every host in trouble by one rule of its stored judgement ({@link UsageTrouble}): memory short, the processor
     * busy or too hot, its drives too hot, one item per host, said while the reading it came with is one of now.
     */
    public static void usageTrouble(@NonNull List<AttentionItem> items, UsageTrouble.@NonNull Rule rule) {
        Instant now = Now.instant();
        for (Row server : Models.get(HostModel.class).find().all()) {
            for (UsageTrouble.Finding finding : UsageTrouble.of(server, rule)) {
                items.add(troubleItem(server, finding, Map.of(), now));
            }
        }
    }

    /** @return whether a server's disks need room: a filesystem the minute reading judged, or its heartbeat's disk */
    static boolean nearlyFull(@NonNull Row server) {
        if (readsFilesystems(server)) {
            if (!UsageTrouble.of(server, UsageTrouble.Rule.DISK).isEmpty()) {
                return true;
            }
            if (HostDisk.judgedByReading(server)) {
                return false;
            }
        }
        HostDisk.Reading reading = HostDisk.storedOf(server);
        return reading != null && reading.fresh() && reading.space().fill().severity() != null;
    }

    /**
     * @return one finding of a server as an attention line that opens the server, in the words its alert uses
     * @param names the server's disk names ({@link UsageTrouble#diskNamesFor})
     */
    static @NonNull AttentionItem troubleItem(@NonNull Row server, UsageTrouble.@NonNull Finding finding,
                                              @NonNull Map<String, Microcopy> names, @NonNull Instant now) {
        return serverItem(finding.severity(), finding.rule().icon(), UsageTrouble.title(finding, server, names, now),
            UsageTrouble.detail(finding, server, now), server);
    }

    /** @return an item about a server that opens its page, or leads nowhere where this node serves none */
    private static @NonNull AttentionItem serverItem(@NonNull AttentionSeverity severity, @NonNull String icon,
                                                     @NonNull Microcopy title, @Nullable Microcopy detail,
                                                     @NonNull Row server) {
        RouteTarget page = serverPage(server);
        return new AttentionItem(severity, icon, title, detail, page, page == null ? null : openServer(server));
    }

    /** @return a server's page, null on a node without the Servers list (HohenheimPanel), where it has no route */
    private static @Nullable RouteTarget serverPage(@NonNull Row server) {
        return HohenheimRoles.hostWorkloadsEnabled()
            ? CmsRoutes.open(ADMIN, HohenheimSlugs.HOSTS, (int) server.get(HostModel.ID)) : null;
    }

    /** @return the action of a line that opens the server it is about, by its name */
    private static @NonNull Microcopy openServer(@NonNull Row server) {
        return HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_host").withArg("name", server.get(HostModel.NAME));
    }

    /** @return whether the server has a reading of now: its filesystems' judgement, kept when it missed its disks */
    private static boolean readsFilesystems(@NonNull Row server) {
        return HostReadings.freshUsageOf(server) != null;
    }

    /**
     * Every host whose storage reading ({@link HostStorage}) holds a pool, array or drive worse than healthy: one item
     * per device, a warning for a degraded one, an error for a failing or faulted one, a held one with when it was
     * read. A device nobody can judge (its tool missing) raises nothing; the host page names it. A disk pool in
     * trouble is one item of its own, its parts and its drives' filesystems never one each.
     */
    public static void storageInTrouble(@NonNull List<AttentionItem> items) {
        Map<Integer, Row> servers = new HashMap<>();
        for (Row server : Models.get(HostModel.class).find().all()) {
            servers.put(server.get(HostModel.ID), server);
            HostStorage.Reading reading = HostStorage.storedOf(server);
            // The system mirror with one half only or a failed half: one error of its own, its arrays none each.
            SystemMirror.Trouble mirrorTrouble = SystemMirror.trouble(server);
            if (mirrorTrouble != null) {
                items.add(serverItem(mirrorTrouble.severity(), "hard-drive", HohenheimMicrocopy.ATTENTION_TITLE
                    .of("mirror_trouble").withArg("name", server.get(HostModel.NAME)), mirrorTrouble.words(), server));
            }
            // A storage root in a loop file that could not be put on direct I/O: apps writing there can be stopped.
            Microcopy loopCached = LoopDirectIo.words(server);
            if (loopCached != null) {
                items.add(serverItem(AttentionSeverity.WARNING, "hard-drive", HohenheimMicrocopy.ATTENTION_TITLE
                    .of("loop_cached").withArg("name", server.get(HostModel.NAME)), loopCached, server));
            }
            if (reading == null) {
                continue;
            }
            SystemMirror.Layout mirror = SystemMirror.storedOf(server);
            int id = server.get(HostModel.ID);
            // A reading that grew old keeps its trouble, said with when it was read: it never makes trouble vanish.
            DiskPools.Spoken spoken = null;
            for (StorageDevice device : reading.shown()) {
                AttentionSeverity severity = device.state().severity();
                // A drive out of use keeps its last state in words, but nobody is asked to attend to it.
                if (severity == null || device.reason() == StorageDevice.NotKnown.OUT_OF_USE) {
                    continue;
                }
                // A part of a recorded disk pool, or a drive's filesystem of one: the pool raises its one item below.
                spoken = spoken != null ? spoken : DiskPools.spokenFor(id);
                if (spoken.covers(device) || SystemMirror.covers(mirror, device)) {
                    continue;
                }
                items.add(serverItem(severity, "hard-drive",
                    HohenheimMicrocopy.ATTENTION_TITLE.of("storage_trouble").withArg("device", device.label())
                        .withArg("name", server.get(HostModel.NAME)),
                    device.words(), server));
            }
        }
        // An app or a restore was refused for it: its disk is away, or the server was recovered on a new one.
        AreaData.refusedAreas().forEach((serverId, area) -> {
            Row server = servers.get(serverId);
            if (server != null) {
                items.add(serverItem(AttentionSeverity.ERROR, "hard-drive", HohenheimMicrocopy.ATTENTION_TITLE
                    .of("area_data_away").withArg("name", server.get(HostModel.NAME)),
                    HohenheimMicrocopy.STORAGE_AREA.of("data_away_way").withArg("area", area.words()), server));
            }
        });
        for (DiskPools.Trouble trouble : DiskPools.troubled(servers)) {
            items.add(serverItem(trouble.severity(), "hard-drive",
                HohenheimMicrocopy.ATTENTION_TITLE.of("storage_trouble")
                    .withArg("device", HohenheimMicrocopy.DISK_POOL.of("pool_label").withArg("name", trouble.name()))
                    .withArg("name", trouble.server().get(HostModel.NAME)),
                trouble.words(), trouble.server()));
        }
    }

    /** @return the setting's path made absolute, null when the stored value names no path */
    private static @Nullable Path pathOf(@NonNull Supplier<String> setting) {
        String value = setting.get();
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Path.of(value).toAbsolutePath().normalize();
        } catch (InvalidPathException unusable) {
            return null;
        }
    }

    /** @return the filesystem's size and what an unprivileged writer may use, null when it cannot say */
    private static @Nullable DiskSpace spaceOf(@NonNull FileStore store) {
        try {
            long total = store.getTotalSpace();
            long free = Math.min(store.getUsableSpace(), total);
            return total > 0 ? new DiskSpace(total, free) : null;
        } catch (IOException unreadable) {
            return null;
        }
    }

    /**
     * Every host whose fresh reading ({@link HostFact#NETWORKS_FREE}, the heartbeat's and the preflight's) leaves
     * fewer free networks in its address range than {@code hohenheim.networks.free_warning}: a warning, an error once
     * none is left, because then every new app and database link there is refused.
     */
    public static void networksRunningOut(@NonNull List<AttentionItem> items) {
        String token = HostFact.NETWORKS_FREE.token();
        for (Row server : Models.get(HostModel.class).find().all()) {
            if (!(server.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities)
                    || !(capabilities.get(token) instanceof Number reading)
                    || !HostPreflight.measuredRecently(HostPreflight.factMeasuredAt(server, token))
                    || !NetworkSubnets.runningOut(reading.intValue())) {
                continue;
            }
            int free = reading.intValue();
            items.add(serverItem(free > 0 ? AttentionSeverity.WARNING : AttentionSeverity.ERROR, "network-wired",
                HohenheimMicrocopy.ATTENTION_TITLE.of(free > 0 ? "networks_running_out" : "networks_exhausted")
                    .withArg("name", server.get(HostModel.NAME)),
                HohenheimMicrocopy.ATTENTION_DETAIL.of("networks_left").withArg("free", free)
                    .withArg("setting", HohenheimSettings.Networks.ADDRESS_RANGE.getPath()), server));
        }
    }

    /**
     * Every host where per-workload firewall rules are switched off while something there needs them: ONE item per
     * host, the root of the starts it refused and of the isolation sweep that cannot check it.
     *
     * AIDEV-NOTE: the dashboard once showed this one cause three times in the deploy lane's and the sweep's raw English
     * ("Check app isolation failed: per-app firewall rules are switched off there", "db-archive stopped after an
     * error: REFUSED to deploy '...-net': ... security.nftables_enabled is off ..."). A refused start records
     * {@code WORKLOAD_ISOLATION_REFUSED} (its cause's fact is HOST_ISOLATION), so the workload's item names this host
     * as its root ({@link WorkloadErrors#rootOf}) and folds under this one, which counts it; the sweep's failed run
     * folds here too ({@link #isolationRootOfSweep}). The switch ({@code security.nftables_enabled}) is one setting
     * for every host today, asked per host through {@link WorkloadNetworkPolicy#forHost} as the deploy lane and the
     * sweep ask it; switching it on also needs passwordless sudo for nft on each host, which is why the item names
     * the host. The setting's key and the sudo need are the technical note under the words.
     */
    static void isolationUnenforced(@NonNull List<AttentionItem> items) {
        Map<Integer, Integer> held = isolationHeld();
        for (int host : isolationRoots(held)) {
            String name = HostModel.nameOf(host);
            int apps = held.getOrDefault(host, 0);
            items.add(item(apps > 0 ? AttentionSeverity.ERROR : AttentionSeverity.WARNING, "shield-halved",
                HohenheimMicrocopy.ATTENTION_TITLE.of("isolation_unenforced").withArg("host", name),
                HohenheimMicrocopy.ATTENTION_DETAIL.of("isolation_unenforced"),
                AttentionCollector.securitySettingsTarget(),
                    HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_settings"))
                .about(AttentionSubject.host(host),
                    apps == 0 ? null : HohenheimMicrocopy.ATTENTION_DETAIL.of("could_not_start_held")
                        .withArg("count", apps))
                .withNote(HohenheimMicrocopy.ATTENTION_DETAIL.of("isolation_unenforced_note").withArg("host", name)));
        }
    }

    /**
     * @return the host whose switched-off firewall rules are why the workload isolation sweep's newest run failed, so
     *         its failed-task item folds under that host's item; null when no such root is shown
     */
    static @Nullable AttentionSubject isolationRootOfSweep() {
        List<Integer> roots = isolationRoots(isolationHeld());
        return roots.isEmpty() ? null : AttentionSubject.host(roots.get(0));
    }

    /** @return whether per-workload network policy is enforced on this host, as its deploy lane asks it */
    static boolean enforcesIsolation(int serverId) {
        return WorkloadNetworkPolicy.forHost(HostModel.nameOf(serverId)).isEnabled();
    }

    /** @return per host, how many errored workloads it refused to start for its switched-off firewall rules */
    private static @NonNull Map<Integer, Integer> isolationHeld() {
        Map<Integer, Integer> held = new LinkedHashMap<>();
        for (Row instance : Models.get(InstanceModel.class).find()
                .where(InstanceModel.STATUS.eq(InstanceModel.STATUS_ERROR))
                .all()) {
            AttentionSubject root = WorkloadErrors.rootOf(instance);
            if (root != null && HostModel.MODEL_ID.equals(root.model())) {
                held.merge(root.id(), 1, Integer::sum);
            }
        }
        return held;
    }

    /**
     * @return the hosts without enforcement that hold back a start, or carry live workloads while the isolation
     *         sweep's newest run failed (it cannot check them)
     */
    private static @NonNull List<Integer> isolationRoots(@NonNull Map<Integer, Integer> held) {
        Set<Integer> unchecked = new HashSet<>();
        if (isolationSweepFailed()) {
            for (Row instance : Models.get(InstanceModel.class).find()
                    .where(InstanceModel.STATUS.in(InstanceModel.LIVE_GUEST_STATUSES))
                    .all()) {
                unchecked.add(HostModel.canonicalHostId(instance.get(InstanceModel.HOST_ID)));
            }
        }
        List<Integer> roots = new ArrayList<>();
        for (Row server : Models.get(HostModel.class).find().all()) {
            int id = server.get(HostModel.ID);
            if (HostModel.isIncus(server) || enforcesIsolation(id)) {
                continue;   // the Incus tier keeps workloads apart by its own sweep
            }
            if (held.containsKey(id) || unchecked.contains(id)) {
                roots.add(id);
            }
        }
        return roots;
    }

    /** @return whether the workload isolation sweep's newest run failed */
    private static boolean isolationSweepFailed() {
        if (Models.get(SystemTaskHistoryModel.MODEL_ID) == null) {
            return false;
        }
        List<Row> newest = Models.get(SystemTaskHistoryModel.class)
            .findRecentForType(VerifyWorkloadIsolation.ID.toString(), 1);
        return !newest.isEmpty() && AttentionCollector.reportedFailure(
            TaskStatus.fromStored(newest.getFirst().get(SystemTaskHistoryModel.STATUS)));
    }

    /** @return "2 apps wait for it", null when the host holds nothing back */
    private static @Nullable Microcopy heldBackText(AppHealth.@Nullable HeldBack held) {
        return held == null ? null : HohenheimMicrocopy.ATTENTION_DETAIL.of("held_back").withArg("count", held.apps());
    }

    /** @return the host's required preflight checks that did not pass, in words, in the stored report's order */
    static @NonNull List<Microcopy> failedRequiredChecks(@NonNull Row server) {
        List<Microcopy> failed = new ArrayList<>();
        for (PreflightCheckView check : HostOverviewState.preflightReport(server).mustPass()) {
            if (check.notPassing()) {
                failed.add(check.label());
            }
        }
        return failed;
    }

    /**
     * Port claims stuck in {@code releasing} past the age threshold -- the ledger's
     * never-cleared alarm. A row lands there when a teardown could not verify itself
     * (or a host was removed); the reconciler deletes it once it OBSERVES the port
     * free, so one that lingers means the port is genuinely still bound by something
     * we no longer manage, or the host is unobservable. The flip time is updated_at:
     * releasing rows are never re-saved (the park is idempotent). The threshold is a
     * parameter only so a test can prove the projection without forging timestamps.
     */
    public static void stuckReleasingPorts(List<AttentionItem> items, Instant threshold) {
        List<Row> stuck = Models.get(PortAllocationModel.class).find()
            .where(PortAllocationModel.STATUS.eq(PortAllocationModel.STATUS_RELEASING))
            .all().stream()
            .filter(claim -> {
                Instant parkedAt = claim.get(PortAllocationModel.UPDATED_AT);
                return parkedAt != null && !parkedAt.isAfter(threshold);
            })
            .toList();
        byHost(stuck, claim -> hostNameOf(claim.get(PortAllocationModel.HOST_ID)),
            claim -> PortLedger.portsText(claim) + "/" + claim.get(PortAllocationModel.PROTOCOL))
            .forEach((server, ports) -> items.add(item(AttentionSeverity.WARNING, "ethernet",
            HohenheimMicrocopy.ATTENTION_TITLE.of("ports_releasing").withArg("server", server),
            HohenheimMicrocopy.ATTENTION_DETAIL.of("ports_releasing").withArg("count", ports.size())
                .withArg("hours", RELEASING_STUCK_AFTER.toHours()).withArg("ports", String.join(", ", ports)))));
    }

    /**
     * Each server that does not serve its shared folders as set (ServedFolders): one item however many folders, since
     * when and why, in the board's words (FO183 screen 8).
     */
    public static void servedFoldersUnsettled(@NonNull List<AttentionItem> items) {
        ServedFolders.unsettled().forEach((serverId, unsettled) -> {
            Row server = Models.get(HostModel.class).findById(serverId);
            if (server == null) {
                return;
            }
            items.add(serverItem(AttentionSeverity.WARNING, "folder-tree",
                HohenheimMicrocopy.ATTENTION_TITLE.of("served_folders_unsettled")
                    .withArg("host", String.valueOf((Object) server.get(HostModel.NAME))),
                HohenheimMicrocopy.ATTENTION_DETAIL.of("served_folders_unsettled")
                    .withArg("since", unsettled.since()).withArg("why", unsettled.why()), server)
                .about(AttentionSubject.host(serverId), null));
        });
    }

    // A releasing claim can outlive its servers row (host removal parks claims and
    // deletes nothing), so a dangling id must still render, not throw.
    private static String hostNameOf(@Nullable Integer serverId) {
        try {
            return HostModel.nameOf(serverId);
        } catch (IllegalArgumentException gone) {
            return "removed host #" + serverId;
        }
    }

    /**
     * Each name a server of this machine keeps current that needs a person: stopped by a refusing answer, or not
     * confirmed for longer than DynamicDnsClient.NOT_CONFIRMED_AFTER; one item per name, its state as the detail.
     */
    public static void dynamicDnsNames(@NonNull List<AttentionItem> items) {
        for (Row name : DynamicDnsClient.needingAttention()) {
            int id = name.get(DynamicDnsNameModel.ID);
            int serverId = name.get(DynamicDnsNameModel.SERVER_ID);
            items.add(item(AttentionSeverity.WARNING, "network-wired", HohenheimMicrocopy.ATTENTION_TITLE.of(
                    DynamicDnsClient.stopped(name) ? "ddns_stopped" : "ddns_not_confirmed")
                    .withArg("name", String.valueOf((Object) name.get(DynamicDnsNameModel.HOSTNAME)))
                    .withArg("server", hostNameOf(serverId)),
                DynamicDnsClient.stateOf(name), CmsRoutes.open(ADMIN, HohenheimSlugs.DYNAMIC_DNS_NAMES, id),
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_dyndns_name"))
                .about(AttentionSubject.host(serverId), null));
        }
    }
}
