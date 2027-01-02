package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimWidgets;
import be.elevenways.zenit.widget.common.WidgetInstance;
import be.elevenways.zenit.widget.common.WidgetTree;
import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.AttentionSubject;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.OnboardingStage;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.ReconcileFindingModel;
import be.elevenways.hohenheim.server.security.SshChecks;
import be.elevenways.hohenheim.server.cluster.KeptArchive;
import be.elevenways.hohenheim.server.HohenheimRoles.Role;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.auth.ProteusSignIn;
import be.elevenways.hohenheim.server.backup.borg.BorgSheet;
import be.elevenways.hohenheim.server.backup.borg.BorgStorageKind;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.hohenheim.server.docker.DockerHealth;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.hohenheim.server.recovery.PutBack;
import be.elevenways.hohenheim.server.sandbox.SandboxDoor;
import be.elevenways.hohenheim.server.security.BanService;
import be.elevenways.hohenheim.server.security.CountryGate;
import be.elevenways.hohenheim.server.security.ListedNetworks;
import be.elevenways.hohenheim.server.security.SshAuthWatcher;
import be.elevenways.hohenheim.server.task.BackupControlPlane;
import be.elevenways.hohenheim.server.task.CheckBackupsDue;
import be.elevenways.hohenheim.server.task.TaskDue;
import be.elevenways.hohenheim.server.task.VerifyWorkloadIsolation;
import be.elevenways.hohenheim.server.traffic.AppDestinations;
import be.elevenways.hohenheim.server.traffic.HohenheimTraffic;
import be.elevenways.hohenheim.server.traffic.UsageTrouble;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.typed.CoreTypes;
import be.elevenways.protoblast.common.typed.rule.Condition;
import be.elevenways.protoblast.common.typed.rule.Operand;
import be.elevenways.zenit.cms.common.page.CmsEndpoints;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.server.page.SettingsPage;
import be.elevenways.zenit.cms.server.task.TaskAdmin;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.orm.query.rules.RuleText;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.zenit.common.task.TaskCatalog;
import be.elevenways.zenit.common.task.TaskDescriptor;
import be.elevenways.zenit.common.task.TaskStatus;
import be.elevenways.zenit.common.task.orm.SystemTaskHistoryModel;
import be.elevenways.zenit.server.http.Doors;
import be.elevenways.zenit.server.task.TaskLastRuns;
import be.elevenways.zenit.server.task.TaskRunErrors;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.recovery.RecoverySheet;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static be.elevenways.hohenheim.server.cms.AttentionItems.byHost;
import static be.elevenways.hohenheim.server.cms.AttentionItems.item;
import static be.elevenways.hohenheim.server.cms.AttentionItems.literal;
import static be.elevenways.hohenheim.HohenheimSlugs.ADMIN;

/**
 * THE entry point of the dashboard attention items: gates each role's collector on the role
 * that runs what it watches, and owns the role-free ones (task runs, the control-plane backup)
 * and the foreign-resource row.
 *
 * AIDEV-NOTE: NOTHING reached from here dials a daemon or a host. Every projection reads
 * stored rows, a boot probe's recorded answer or in-memory runtime state, so rendering the
 * dashboard costs queries and never an SSH/HTTPS round trip per workload; reachability and
 * liveness are observed by their own scheduled sweeps (InstanceStatusReconciler, the host
 * probe) and read back here. The per-role collectors are ProxyAttention, DatabaseAttention,
 * HostAttention, InstanceAttention, MemoryAttention, StackAttention, DnsAttention and FirewallAttention.
 *
 * @author Jelle De Loecker
 * @since 0.2.0
 */
public final class AttentionCollector {

    /**
     * Every attention item points into the OPERATOR panel: this widget is an
     * installation-health surface, so its links keep the panel slug they always had.
     */

    /**
     * The settings anchor of the group holding the control-plane backup target (the Backups section's database group).
     */
    static final String CONTROL_PLANE_BACKUP_SECTION =
        HohenheimSettingsSections.BACKUPS.anchorOf(HohenheimSettings.Database.GROUP);

    private AttentionCollector() {}

    /**
     * Every collector is gated on the role that runs the thing it watches: a
     * DNS appliance must not claim to be watching stacks or certificates it
     * does not run. Task history stays ungated -- only role-enabled tasks
     * declare schedules, so its content is already role-shaped.
     */
    public static @NonNull List<AttentionItem> collect() {
        List<AttentionItem> items = new ArrayList<>();
        // What each workload or address keeps from its sites' visitors, read once: a root item says it.
        Map<AttentionSubject, Integer> sitesHeld =
            HohenheimRoles.enabled(Role.PROXY) || HohenheimRoles.enabled(Role.INSTANCES)
                ? AppHealth.sitesHeldBack() : Map.of();
        if (HohenheimRoles.enabled(Role.PROXY)) {
            ProxyAttention.errorCertificates(items);
            ProxyAttention.expiringCertificates(items);
            ProxyAttention.failedProxyListeners(items);
            ProxyAttention.httpsUnavailableWithForceSsl(items);
            ProxyAttention.forcedWithoutCertificate(items);
            ProxyAttention.openProtectedPaths(items);
            ProxyAttention.unhealthySites(items);
            ProxyAttention.routingProblems(items);
            ProxyAttention.outsideLogRotations(items);
            ProxyAttention.letsEncryptOff(items);
            SiteFileAttention.backups(items);
            InstanceAttention.failedDeployments(items, sitesHeld);
        }
        items.addAll(databases());
        items.addAll(hosts());
        if (HohenheimRoles.hostWorkloadsEnabled()) {
            // Stored reconciler findings only -- the sweep itself is a scheduled
            // task, never a per-render daemon probe.
            //
            // AIDEV-NOTE: gated on the WORKLOAD tiers, never on PROXY. Findings and
            // parked port claims are produced by what runs ON a host and they link to
            // the Reconcile findings list, which HohenheimPanel puts behind the very
            // same gate -- so a proxy-only node used to render Docker findings whose
            // link 404s and which no enabled role could ever act on.
            dockerFindings(items);
            dockerForeignResources(items);
        }
        failedTasks(items);
        // Role-free like the task runs: a schedule exists only on a record some enabled role keeps.
        ScheduleAttention.stoppedSchedules(items);
        ClusterAttention.linkedServers(items);
        ClusterAttention.blindAskers(items);
        controlPlaneBackupDestination(items);
        sftpServer(items);
        sandboxDoor(items);
        traffic(items);
        proteusSignIn(items);
        sshChecks(items);
        SshTrapParts.attention(items);
        borgPassphrasesNeverShown(items);
        putBackLooking(items);
        recoverySheetNotKept(items);
        BorgAttention.repositories(items, Now.instant());
        BorgAttention.pinnedBorg(items, Now.instant());
        if (HohenheimRoles.enabled(Role.DNS)) {
            DnsAttention.dnsIssues(items);
        } else if (HohenheimRoles.enabled(Role.INSTANCES)) {
            items.addAll(DnsAttention.insideListener());
        }
        if (HohenheimRoles.enabled(Role.STACKS)) {
            StackAttention.unhealthyStacks(items);
        }
        if (HohenheimRoles.enabled(Role.FIREWALL)) {
            FirewallAttention.spamserviceIssue(items);
            AttentionItem budget = FirewallAttention.autoBanBudget(BanService.INSTANCE.autoBanBudget());
            if (budget != null) {
                items.add(budget);
            }
            AttentionItem shared = FirewallAttention.sharedBanBudget(BanService.INSTANCE.sharedBanBudget());
            if (shared != null) {
                items.add(shared);
            }
            AttentionItem listedOld = FirewallAttention.listedNetworksOld(ListedNetworks.INSTANCE.state());
            if (listedOld != null) {
                items.add(listedOld);
            }
            AttentionItem countries = FirewallAttention.countriesOpen(CountryGate.INSTANCE.state());
            if (countries != null) {
                items.add(countries);
            }
            AttentionItem sshWatch = FirewallAttention.sshWatchIssue(SshAuthWatcher.INSTANCE.snapshot());
            if (sshWatch != null) {
                items.add(sshWatch);
            }
        }
        if (HohenheimRoles.enabled(Role.INSTANCES)) {
            SharedFolderAttention.refusedApps(items);
            InstanceAttention.crashedInstances(items, sitesHeld);
            InstanceAttention.unfinishedDestroys(items);
            InstanceAttention.failedInstanceBackups(items);
            InstanceAttention.staleInstanceBackups(items);
            InstanceAttention.unscheduledApps(items);
            InstanceAttention.instancesLowOnDisk(items);
            InstanceAttention.restoredAppsWaiting(items);
            SplitAttention.open(items, Now.instant());
            MemoryAttention.appMemory(items);
            MemoryAttention.killedForMemory(items);
            InstanceAttention.failedCertificateHandOvers(items);
            ComputerAttention.places(items, ADMIN, place -> true);
        }
        return items;
    }

    /**
     * SFTP was turned on but its server is not running: nobody can connect while every Files tab says how to.
     *
     * AIDEV-NOTE: role-free like the server itself (HohenheimSftp); an install that never turned SFTP on gets no
     * row, the same rule as the ssh watcher's item.
     */
    public static void sftpServer(@NonNull List<AttentionItem> items) {
        String failure = HohenheimSftp.failure();
        if (failure == null || !HohenheimSftp.switchedOn()) {
            return;
        }
        items.add(item(AttentionSeverity.WARNING, "folder-tree", HohenheimMicrocopy.ATTENTION_TITLE.of("sftp_server"),
            literal(failure), sftpSettingsTarget(), HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_settings")));
    }

    /**
     * Each address the sandbox door was asked to listen on and cannot, with the reason its listener gave, and a door
     * that has no address at all while apps of this server hold sandboxes.
     */
    public static void sandboxDoor(@NonNull List<AttentionItem> items) {
        for (Doors.Listening listening : Doors.listening(SandboxDoor.KIND)) {
            String failure = listening.failure();
            if (failure != null) {
                String address = listening.address().getHostString() + ":" + listening.address().getPort();
                items.add(item(AttentionSeverity.WARNING, "box", HohenheimMicrocopy.ATTENTION_TITLE
                    .of("sandbox_door_unbound").withArg("address", address), literal(failure)));
            }
        }
        if (SandboxDoor.unaddressed()) {
            items.add(item(AttentionSeverity.WARNING, "box",
                HohenheimMicrocopy.ATTENTION_TITLE.of("sandbox_door_unaddressed"),
                HohenheimMicrocopy.ATTENTION_DETAIL.of("sandbox_door_unaddressed")));
        }
    }

    /**
     * Hits the traffic counters had no room for since this process started (the totals of that time are short by that
     * many, and a busier server needs a look), totals that cannot be written (kept in memory until a write succeeds,
     * lost by a restart meanwhile), and hosts whose apps' destinations are not read: their accounting could not be
     * brought in line, their listing failed, or it answered so slowly that it needs a look.
     */
    public static void traffic(@NonNull List<AttentionItem> items) {
        long dropped = HohenheimTraffic.droppedHits();
        if (dropped > 0) {
            items.add(item(AttentionSeverity.WARNING, "chart-line",
                HohenheimMicrocopy.ATTENTION_TITLE.of("traffic_dropped").withArg("count", dropped),
                HohenheimMicrocopy.ATTENTION_DETAIL.of("traffic_dropped")));
        }
        String unwritten = HohenheimTraffic.writeProblem();
        if (unwritten != null) {
            items.add(item(AttentionSeverity.WARNING, "chart-line",
                HohenheimMicrocopy.ATTENTION_TITLE.of("traffic_unwritten"), literal(unwritten)));
        }
        for (AppDestinations.Problem problem : AppDestinations.problems()) {
            String why = problem.why();
            Duration took = problem.took();
            Microcopy title = HohenheimMicrocopy.ATTENTION_TITLE.of(switch (problem.stage()) {
                case ACCOUNTING -> "traffic_destinations_unkept";
                case LISTING -> took != null ? "traffic_destinations_slow" : "traffic_destinations_unread";
            }).withArg("host", problem.host());
            items.add(item(AttentionSeverity.WARNING, "chart-line", title, took != null
                ? HohenheimMicrocopy.ATTENTION_DETAIL.of("traffic_destinations_slow").withArg("took", took)
                : literal(Objects.requireNonNullElse(why, ""))));
        }
    }

    /** @return the settings page opened on the SFTP group, where the operator turns it on or fixes it */
    public static @NonNull RouteTarget sftpSettingsTarget() {
        return CmsRoutes.settingsAnchor(ADMIN, SettingsPage.DEFAULT_SLUG,
            HohenheimSettingsSections.APPS.anchorOf(HohenheimSettings.Sftp.GROUP));
    }

    /**
     * Proteus sign-in was switched on without a required permission, so it is not offered: it would admit everybody
     * the realm signs in.
     *
     * AIDEV-NOTE: role-free like the panel's sign-in itself; the item stays until a boot with the permission set.
     */
    public static void proteusSignIn(@NonNull List<AttentionItem> items) {
        if (!ProteusSignIn.heldBack()) {
            return;
        }
        items.add(item(AttentionSeverity.WARNING, "lock",
            HohenheimMicrocopy.ATTENTION_TITLE.of("proteus_sign_in_held_back"),
            HohenheimMicrocopy.ATTENTION_DETAIL.of("proteus_sign_in_held_back"),
            CmsRoutes.settingsAnchor(ADMIN, SettingsPage.DEFAULT_SLUG,
                HohenheimSettingsSections.SIGNIN.anchorOf(HohenheimSettings.AuthProteus.GROUP)),
            HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_settings")));
    }

    /**
     * What keeps a model from looking at what was started over SSH, and, once it looked silently for
     * {@link SshChecks#SILENT_FOR}, that a person is to say whether it may tell.
     */
    public static void sshChecks(@NonNull List<AttentionItem> items) {
        SshChecks.Trouble trouble = SshChecks.INSTANCE.trouble();
        if (!SshChecks.on()) {
            return;
        }
        RouteTarget list = CmsRoutes.list(ADMIN, HohenheimSlugs.SSH_SIGN_INS);
        if (trouble != null) {
            items.add(item(AttentionSeverity.WARNING, "terminal", HohenheimMicrocopy.ATTENTION_TITLE.of("ssh_check_waits"),
                HohenheimMicrocopy.SSH_SIGN_IN.of("check_trouble_" + trouble.token()), list,
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_ssh_sign_ins")));
        }
        SshChecks.Tally tally = HohenheimSettings.isOn(HohenheimSettings.Security.SSH_CHECK_TELLS) ? null : SshChecks.tally();
        if (tally != null && tally.since().isBefore(Now.instant().minus(SshChecks.SILENT_FOR))) {
            items.add(item(AttentionSeverity.INFO, "terminal", HohenheimMicrocopy.ATTENTION_TITLE.of("ssh_check_judge"),
                HohenheimMicrocopy.ATTENTION_DETAIL.of("ssh_check_judge").withArg("at", tally.since()), list,
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_ssh_sign_ins")));
        }
    }

    /**
     * @return the settings page opened on the security group: per-workload firewall enforcement and the addresses
     *         never blocked
     */
    static @NonNull RouteTarget securitySettingsTarget() {
        return CmsRoutes.settingsAnchor(ADMIN, SettingsPage.DEFAULT_SLUG,
            HohenheimSettingsSections.BLOCKING.anchorOf(HohenheimSettings.Security.GROUP));
    }

    /** The managed-database tier's items, which the Databases list also leads with. */
    public static @NonNull List<AttentionItem> databases() {
        List<AttentionItem> items = new ArrayList<>();
        if (HohenheimRoles.enabled(Role.DATABASES)) {
            DatabaseAttention.failedDatabases(items);
            DatabaseAttention.moveLeftovers(items);
            DatabaseAttention.unavailableAttachedDatabases(items);
            DatabaseAttention.databaseBackups(items);
        }
        return items;
    }

    /** The host tier's items (the local daemon, admission, full disks, parked ports), which the Hosts list leads with. */
    public static @NonNull List<AttentionItem> hosts() {
        List<AttentionItem> items = new ArrayList<>();
        if (HohenheimRoles.dockerRequired()) {
            AttentionItem daemon = HostAttention.dockerUnreachable(DockerHealth.instance());
            if (daemon != null) {
                items.add(daemon);
            }
        }
        if (HohenheimRoles.hostWorkloadsEnabled()) {
            HostAttention.hostsTakingNoApps(items, AppHealth.heldBackByHost());
            HostAttention.isolationUnenforced(items);
            HostAttention.networksRunningOut(items);
            HostAttention.stuckReleasingPorts(items, Now.instant().minus(HostAttention.RELEASING_STUCK_AFTER));
            MemoryAttention.hostsShortOfMemory(items);
            HostAttention.usageTrouble(items, UsageTrouble.Rule.PROCESSOR);
            HostAttention.usageTrouble(items, UsageTrouble.Rule.TEMPERATURE);
            HostAttention.usageTrouble(items, UsageTrouble.Rule.DRIVE_HEAT);
            HostAttention.usageTrouble(items, UsageTrouble.Rule.FAN_STILL);
            HostAttention.usageTrouble(items, UsageTrouble.Rule.FANS_UNSET);
        }
        // Role-free as what tells it (KeepSshPenalties): every Hohenheim keeps its servers' sshd from locking its own
        // people out, and their memory guards running.
        HostAttention.usageTrouble(items, UsageTrouble.Rule.SSH_PENALTIES);
        HostAttention.usageTrouble(items, UsageTrouble.Rule.SSH_PASSWORDS);
        HostAttention.usageTrouble(items, UsageTrouble.Rule.MEMORY_GUARD);
        HostAttention.disksFillingUp(items, HohenheimRoles.hostWorkloadsEnabled());
        HostAttention.storageInTrouble(items);
        HostAttention.helpersBehind(items);
        HostAttention.programsMissing(items);
        HostAttention.systemsToUpdate(items);
        HostAttention.servedFoldersUnsettled(items);
        HostAttention.dynamicDnsNames(items);
        return items;
    }

    /** One list's own attention band, the dashboard's widget over that tier's items; nothing when all is well. */
    public static @NonNull WidgetTree band(@NonNull List<AttentionItem> items) {
        return items.isEmpty() ? new WidgetTree(List.of())
            : new WidgetTree(List.of(AdminDashboard.section(
                new WidgetInstance(HohenheimWidgets.ATTENTION.id(), Map.of()).withData(items))));
    }

    /**
     * Resources on a host that nobody here created, as ONE informational row per host.
     *
     * AIDEV-NOTE: the orphan and collision buckets are warnings and stay the
     * reconciler's; this row exists because a host carrying twenty foreign volumes
     * showed "All clear" while the findings list said otherwise. It is
     * information, never a warning: the reconciler leaves foreign resources alone.
     */
    public static void dockerForeignResources(List<AttentionItem> items) {
        Map<String, Integer> countByServer = new LinkedHashMap<>();
        for (Row row : Models.get(ReconcileFindingModel.class).find()
                .where(ReconcileFindingModel.BUCKET.in(FOREIGN_BUCKETS))
                .all()) {
            countByServer.merge(row.get(ReconcileFindingModel.SERVER_NAME), 1, Integer::sum);
        }
        countByServer.forEach((server, count) -> items.add(item(AttentionSeverity.INFO, "cubes",
            HohenheimMicrocopy.ATTENTION_TITLE.of("docker_foreign").withArg("server", server),
            HohenheimMicrocopy.ATTENTION_DETAIL.of("docker_foreign").withArg("count", count),
            findingsOf(server, FOREIGN_BUCKETS),
            HohenheimMicrocopy.ATTENTION_ACTION.of("act_review_findings"))));
    }

    /** How many resource names a findings item spells out before eliding. */
    private static final int FINDING_NAME_CAP = 3;

    /**
     * The reconciler's stored warnings, per host: one item for orphaned resources (attributed to us, record gone:
     * volumes here are unreclaimed data) and one for name collisions (a same-named foreign resource is what the
     * legacy replace paths would destroy), each leading to exactly the findings it counts. Foreign-known and owned
     * rows never surface here.
     */
    public static void dockerFindings(@NonNull List<AttentionItem> items) {
        dockerBucket(items, ReconcileFindingModel.BUCKET_ORPHANED, "docker_orphans");
        dockerBucket(items, ReconcileFindingModel.BUCKET_FOREIGN_COLLIDING, "docker_colliding");
    }

    private static void dockerBucket(@NonNull List<AttentionItem> items, @NonNull String bucket, @NonNull String key) {
        byHost(Models.get(ReconcileFindingModel.class).find().where(ReconcileFindingModel.BUCKET.eq(bucket)).all(),
            row -> row.get(ReconcileFindingModel.SERVER_NAME),
            row -> row.get(ReconcileFindingModel.KIND) + " " + row.get(ReconcileFindingModel.RESOURCE_NAME))
            .forEach((server, names) -> {
                String listed = String.join(", ", names.subList(0, Math.min(names.size(), FINDING_NAME_CAP)))
                    + (names.size() > FINDING_NAME_CAP ? ", ..." : "");
                items.add(item(AttentionSeverity.WARNING, "cubes",
                    HohenheimMicrocopy.ATTENTION_TITLE.of(key).withArg("server", server),
                    HohenheimMicrocopy.ATTENTION_DETAIL.of(key).withArg("count", names.size()).withArg("names", listed),
                    findingsOf(server, List.of(bucket)),
                    HohenheimMicrocopy.ATTENTION_ACTION.of("act_review_findings")));
            });
    }

    /**
     * The buckets the row above counts: the two that mean "not ours, and left alone".
     * {@code foreign_colliding} is deliberately absent -- it is the reconciler's own warning.
     */
    private static final List<String> FOREIGN_BUCKETS = List.of(
        ReconcileFindingModel.BUCKET_FOREIGN_KNOWN, ReconcileFindingModel.BUCKET_FOREIGN_UNRELATED);

    /**
     * The findings list narrowed to exactly the rows the item counted.
     *
     * AIDEV-NOTE: the link used to be the bare list, which shows EVERY bucket of EVERY
     * host -- including the owned rows the detail sentence says are not there, and the
     * orphaned ones carrying a DESTRUCTIVE remove action -- so the number on the dashboard
     * was never the number the operator landed on. The tree is built TYPED and printed by
     * RuleText, so the expression is the framework's own grammar rather than a
     * hand-spelled string, and nothing here concatenates a URL. It rides the list state's
     * TYPED rule text (zenit-cms's query box): two buckets are one {@code IN} test there,
     * readable and editable by the operator.
     */
    private static @NonNull RouteTarget findingsOf(@NonNull String server, @NonNull List<String> buckets) {
        Condition tree = Condition.all(
            Condition.test(ReconcileFindingModel.SERVER_NAME.getName(), CoreTypes.EQUALS, Operand.of(server)),
            Condition.test(ReconcileFindingModel.BUCKET.getName(), CoreTypes.IN, Operand.of(buckets)));
        return CmsRoutes.list(ADMIN, HohenheimSlugs.RECONCILE_FINDINGS)
            .with(CmsEndpoints.LIST_QUERY_PARAM, RuleText.print(tree));
    }

    /**
     * No off-host destination for the control-plane recovery archive.
     *
     * Role-FREE, like the task itself: every node has a control-plane database. Surfaced here
     * rather than left to the nightly task's failure, because 02:30 is a poor moment to learn
     * that the one backup covering this host's own database and keyring was never configured.
     */
    public static void controlPlaneBackupDestination(List<AttentionItem> items) {
        if (ControlPlaneBackups.configuredDestinationName() == null) {
            items.add(item(AttentionSeverity.ERROR, "box-archive",
                HohenheimMicrocopy.ATTENTION_TITLE.of("control_plane_backup"),
                HohenheimMicrocopy.ATTENTION_DETAIL.of("control_plane_backup"),
                controlPlaneBackupTarget(),
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_choose_backup_target")).forStage(OnboardingStage.BACKUPS)
                .about(AttentionSubject.controlPlaneBackup(), null));
            return;
        }
        if (KeptArchive.refusal() != null) {
            // Said to every administrator without a word of what is kept, or from whom.
            items.add(item(AttentionSeverity.ERROR, "key",
                HohenheimMicrocopy.ATTENTION_TITLE.of("recovery_archive_unsealed"),
                HohenheimMicrocopy.ATTENTION_DETAIL.of("recovery_archive_unsealed"),
                controlPlaneBackupTarget(),
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_set_passphrase"))
                .about(AttentionSubject.controlPlaneBackup(), null));
            return;
        }
        controlPlaneBackupFreshness(items);
    }

    /** Where the control-plane backup's destination is chosen: its settings group, scrolled to. */
    static @NonNull RouteTarget controlPlaneBackupTarget() {
        return CmsRoutes.settingsSection(ADMIN, SettingsPage.DEFAULT_SLUG, CONTROL_PLANE_BACKUP_SECTION)
            .withFragment(CONTROL_PLANE_BACKUP_SECTION);
    }

    /**
     * With no schedule known to make one (every schedule of the task switched off): two nights is an alarm.
     *
     * AIDEV-NOTE: the overdue ALERT, told once, is CheckBackupsDue's for apps and databases; the recovery archive is
     * judged by its rule (due after the newest, its GRACE given) here, as the dashboard's attention: it has no record
     * to keep a told-once mark on, and a lost recovery archive is attention until it is made again, not news once.
     */
    private static final Duration CONTROL_PLANE_BACKUP_STALE_AFTER = Duration.ofHours(48);

    /**
     * A configured destination is a CAPABILITY; this is the OBSERVATION: a COMPLETED {@code BackupControlPlane} run
     * by {@link CheckBackupsDue#GRACE} after the time its schedule was due after the newest one, as every backup is
     * judged overdue. The per-type failedTasks item says "the last run failed"; this one catches what that cannot -- a
     * scheduler that stopped running the task at all, or a failure streak old enough that "last run failed"
     * understates it -- and leads to where its storage is chosen. LIMITATION, stated: a brand-new install with no
     * history row for the task yet stays silent until the first nightly run seeds one.
     */
    public static void controlPlaneBackupFreshness(List<AttentionItem> items) {
        if (Models.get(SystemTaskHistoryModel.MODEL_ID) == null) {
            return;
        }
        var history = Models.get(SystemTaskHistoryModel.class);
        String typePath = BackupControlPlane.ID.toString();
        if (history.findRecentForType(typePath, 1).isEmpty()) {
            return;
        }
        Row newestSuccess = history.find()
            .where(SystemTaskHistoryModel.TASK_TYPE.eq(typePath))
            .where(SystemTaskHistoryModel.STATUS.eq(TaskStatus.COMPLETED.name()))
            .orderBy(SystemTaskHistoryModel.STARTED_AT, SortOrder.DESC)
            .first();
        Instant successAt = newestSuccess != null
            ? newestSuccess.get(SystemTaskHistoryModel.STARTED_AT) : null;
        Microcopy detail;
        if (successAt == null) {
            detail = HohenheimMicrocopy.ATTENTION_DETAIL.of("control_plane_backup_stale_never");
        } else {
            Instant due = TaskDue.nextRuns(new BackupControlPlane()).apply(successAt);
            Instant late = due != null ? due.plus(CheckBackupsDue.GRACE)
                : successAt.plus(CONTROL_PLANE_BACKUP_STALE_AFTER);
            if (Now.instant().isBefore(late)) {
                return;
            }
            detail = HohenheimMicrocopy.ATTENTION_DETAIL.of("control_plane_backup_stale").withArg("last", successAt);
        }
        items.add(item(AttentionSeverity.ERROR, "box-archive",
            HohenheimMicrocopy.ATTENTION_TITLE.of("control_plane_backup_stale"), detail, controlPlaneBackupTarget(),
            HohenheimMicrocopy.ATTENTION_ACTION.of("act_choose_backup_target")));
    }

    /**
     * Latest history row per DECLARED task type; a failed one surfaces by the task's worded name, with why it failed
     * and the way to that run, whose page offers Run now. Public for the same reason the instance collectors are: a
     * test proves the projection.
     */
    public static void failedTasks(List<AttentionItem> items) {
        // The task system registers its datasource-scoped model at its own boot
        // stage; a boot without it (tests, tools) simply has no task news.
        if (Models.get(SystemTaskHistoryModel.MODEL_ID) == null) {
            return;
        }
        // AIDEV-NOTE: per-type newest via the catalog, never one recent-N window across
        // ALL types -- with several frequent cron tasks a 200-row window was a few HOURS
        // deep, so a nightly task's 02:30 failure had scrolled out of it by mid-morning
        // and the dashboard went green while the task stayed broken. A type is judged by
        // ITS OWN newest row; a type with no history yet has no news.
        var history = Models.get(SystemTaskHistoryModel.class);
        for (TaskDescriptor descriptor : TaskCatalog.all()) {
            List<Row> latest = history.findRecentForType(descriptor.typePath(), 1);
            if (latest.isEmpty()) {
                continue;
            }
            Row run = latest.get(0);
            TaskStatus status = TaskStatus.fromStored(run.get(SystemTaskHistoryModel.STATUS));
            if (needsAttention(status) && !ranIdleSince(descriptor.typePath(), run)) {
                boolean unknown = !reportedFailure(status);
                boolean partial = status == TaskStatus.PARTIAL;
                Microcopy reason = unknown ? null : failureOf(run.get(SystemTaskHistoryModel.ERROR));
                items.add(item(AttentionSeverity.WARNING, "clock",
                    HohenheimMicrocopy.ATTENTION_TITLE.of(unknown ? "task_unknown" : partial ? "task_partial"
                        : "task_failed").withArg("task", descriptor.label()),
                    reason != null ? reason : HohenheimMicrocopy.ATTENTION_DETAIL.of(unknown ? "last_run_unknown"
                        : partial ? "last_run_partial" : "last_run_failed"),
                    CmsRoutes.open(ADMIN, TaskAdmin.RUNS_SLUG, run.get(SystemTaskHistoryModel.ID)),
                    HohenheimMicrocopy.ATTENTION_ACTION.of("act_show_run"))
                    .causedBy(unknown ? null : rootOfFailed(descriptor.typePath())));
            }
        }
    }

    /**
     * Whether the task ran again after this run with nothing to do: such a run leaves no row, so a run a restart cut
     * off stayed the newest one of a task that had been fine every five minutes since.
     */
    private static boolean ranIdleSince(@NonNull String typePath, @NonNull Row run) {
        Instant last = TaskLastRuns.lastEnded(typePath);
        Instant ended = run.get(SystemTaskHistoryModel.ENDED_AT);
        Instant known = ended != null ? ended : run.get(SystemTaskHistoryModel.STARTED_AT);
        return last != null && known != null && last.isAfter(known);
    }

    private static boolean needsAttention(@Nullable TaskStatus status) {
        return status == null || status == TaskStatus.ABANDONED || reportedFailure(status);
    }

    static boolean reportedFailure(@Nullable TaskStatus status) {
        return status != null && status.hasFailure();
    }

    /**
     * The item a task type's failed run folds under, while that item is the run's cause.
     *
     * @return the isolation sweep's unenforcing host, or the unchosen backup destination for the control-panel backup;
     *         null when the run stands on its own
     */
    private static @Nullable AttentionSubject rootOfFailed(@NonNull String typePath) {
        // The isolation sweep cannot check a host whose firewall rules are switched off: that host's item is the
        // root and this run's failure folds under it.
        if (VerifyWorkloadIsolation.ID.toString().equals(typePath) && HohenheimRoles.hostWorkloadsEnabled()) {
            return HostAttention.isolationRootOfSweep();
        }
        // A control-panel backup with nowhere to go is not set up, not failed: the destination item says where.
        if (BackupControlPlane.ID.toString().equals(typePath) && ControlPlaneBackups.configuredDestinationName() == null) {
            return AttentionSubject.controlPlaneBackup();
        }
        return null;
    }

    /**
     * Why a run failed, in the words its failure carried: core's message without the exception or stack trace, a
     * refusal in its own words ({@link TaskRunErrors#message}); a run stored before core kept a refusal's words reads
     * its debug rendering back as Hohenheim's refusal.
     *
     * @return the reason, null when the run stored none
     */
    private static @Nullable Microcopy failureOf(@Nullable String stored) {
        Microcopy message = TaskRunErrors.message(stored);
        return message == null || !message.isLiteral() ? message : HohenheimViolations.storedMessage(message.key());
    }

    /** Nobody keeps this server's recovery sheet as it is now: without it nobody else brings the server back. */
    static void recoverySheetNotKept(@NonNull List<AttentionItem> items) {
        if (!RecoverySheet.owed()) {
            return;
        }
        items.add(item(AttentionSeverity.WARNING, "file-lines",
            HohenheimMicrocopy.ATTENTION_TITLE.of("recovery_sheet_not_kept"),
            HohenheimMicrocopy.ATTENTION_DETAIL.of("recovery_sheet_not_kept"),
            CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, HostModel.localHostId(),
                HohenheimSlugs.Tab.RECOVERY_SHEET), HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_recovery_sheet")));
    }

    /**
     * This Hohenheim was put back from a recovery archive and did not yet look through every storage for the backups
     * made after it (PutBack): until it did, the newest ones may be missing from its lists.
     */
    static void putBackLooking(@NonNull List<AttentionItem> items) {
        PutBack.Mark mark = PutBack.standing();
        if (mark == null) {
            return;
        }
        List<String> waiting = PutBack.waiting(mark).stream()
            .map(storage -> String.valueOf((Object) storage.get(BackupTargetModel.NAME))).toList();
        items.add(item(AttentionSeverity.WARNING, "magnifying-glass",
            HohenheimMicrocopy.ATTENTION_TITLE.of("put_back_looking"), (mark.madeAt() == null
                ? HohenheimMicrocopy.ATTENTION_DETAIL.of("put_back_looking_undated")
                : HohenheimMicrocopy.ATTENTION_DETAIL.of("put_back_looking").withArg("at", mark.madeAt()))
                .withArg("storages", String.join(", ", waiting)),
            CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.BACKUP_TARGETS),
            HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_storages")));
    }

    /**
     * Each Borg storage whose passphrase was never shown since it was saved: lost with this server, it takes every
     * backup in the repository with it (BorgSheet). The item goes at the first reveal or download of the sheet.
     */
    static void borgPassphrasesNeverShown(@NonNull List<AttentionItem> items) {
        Row sheetStorage = RecoverySheet.owed() ? RecoverySheet.ownStorage() : null;
        for (Row storage : Models.get(BackupTargetModel.class).find()
                .where(BackupTargetModel.KIND.eq(BorgStorageKind.ID.toString())).all()) {
            // The recovery archive's own storage is asked for with the recovery sheet, its passphrase on it.
            if (!BorgSheet.neverShown(storage) || sheetStorage != null && Objects.equals(sheetStorage.get(
                    BackupTargetModel.ID), storage.get(BackupTargetModel.ID))) {
                continue;
            }
            String name = String.valueOf((Object) storage.get(BackupTargetModel.NAME));
            items.add(item(AttentionSeverity.WARNING, "key", HohenheimMicrocopy.ATTENTION_TITLE
                    .of("borg_passphrase_never_shown").withArg("name", name),
                HohenheimMicrocopy.ATTENTION_DETAIL.of("borg_passphrase_never_shown_detail"),
                CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.BACKUP_TARGETS,
                    storage.get(BackupTargetModel.ID), RecordOverview.SLUG),
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_storage")));
        }
    }
}
