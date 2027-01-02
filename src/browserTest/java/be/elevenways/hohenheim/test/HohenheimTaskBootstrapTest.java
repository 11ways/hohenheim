package be.elevenways.hohenheim.test;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.hohenheim.server.task.CountKernelStops;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.server.HohenheimDatabase;
import be.elevenways.hohenheim.server.HohenheimSettingsBoot;
import be.elevenways.hohenheim.server.task.BackupControlPlane;
import be.elevenways.hohenheim.server.task.BackUpSiteFiles;
import be.elevenways.hohenheim.server.task.BackupDatabases;
import be.elevenways.hohenheim.server.task.CheckBackupsDue;
import be.elevenways.hohenheim.server.task.ReconcileEngineIsolation;
import be.elevenways.hohenheim.server.task.SweepSandboxes;
import be.elevenways.hohenheim.server.task.CheckDiskPools;
import be.elevenways.hohenheim.server.task.CheckForeignKeys;
import be.elevenways.hohenheim.server.task.CleanOldInstanceLogs;
import be.elevenways.hohenheim.server.task.CleanOrphanCertificates;
import be.elevenways.hohenheim.server.task.MonitorStacks;
import be.elevenways.hohenheim.server.task.PollGitSources;
import be.elevenways.hohenheim.server.task.CheckDnsDelegations;
import be.elevenways.hohenheim.server.task.CheckRepositories;
import be.elevenways.hohenheim.server.task.CleanOldOutages;
import be.elevenways.hohenheim.server.task.CleanOldReleaseCopies;
import be.elevenways.hohenheim.server.task.KeepLocalNetworks;
import be.elevenways.hohenheim.server.task.KeepSharedFolderAccess;
import be.elevenways.hohenheim.server.task.ReportServerAddresses;
import be.elevenways.hohenheim.server.task.KeepRecoveryArchive;
import be.elevenways.hohenheim.server.task.KeepSshPenalties;
import be.elevenways.hohenheim.server.task.KeepSshTrap;
import be.elevenways.hohenheim.server.task.KeepVpnWayIns;
import be.elevenways.hohenheim.server.task.KeepSystemsUpdated;
import be.elevenways.hohenheim.server.task.MeasureServersWeekly;
import be.elevenways.hohenheim.server.task.MirrorDnsPeers;
import be.elevenways.hohenheim.server.task.ObserveInstanceDisk;
import be.elevenways.hohenheim.server.task.ObserveInstanceMemory;
import be.elevenways.hohenheim.server.task.PollVpnNames;
import be.elevenways.hohenheim.server.task.ProbeDnsSecondaries;
import be.elevenways.hohenheim.server.task.ProbeLinkedServers;
import be.elevenways.hohenheim.server.task.ReadAppDestinations;
import be.elevenways.hohenheim.server.task.ReapIncusControllers;
import be.elevenways.hohenheim.server.task.RunDriveSelfTests;
import be.elevenways.hohenheim.server.task.ReclaimDockerImages;
import be.elevenways.hohenheim.server.task.ReconcileDockerResources;
import be.elevenways.hohenheim.server.task.ReconcileInstanceStatus;
import be.elevenways.hohenheim.server.task.RepairDatabaseLinks;
import be.elevenways.hohenheim.server.task.RestartHungWorkloads;
import be.elevenways.hohenheim.server.task.ResignDnssecZones;
import be.elevenways.hohenheim.server.task.SecuritySweep;
import be.elevenways.hohenheim.server.task.SettleSentBackups;
import be.elevenways.hohenheim.server.task.SettleServedFolders;
import be.elevenways.hohenheim.server.task.SettleSharedGroups;
import be.elevenways.hohenheim.server.task.ShowServerScreens;
import be.elevenways.hohenheim.server.task.SuperviseProxyListeners;
import be.elevenways.hohenheim.server.task.UpdateSystemIpAddresses;
import be.elevenways.hohenheim.server.task.UpdateSystemUsers;
import be.elevenways.hohenheim.server.task.VerifyIncusIsolation;
import be.elevenways.hohenheim.server.task.VerifyWorkloadIsolation;
import be.elevenways.hohenheim.server.task.WatchRemoteFolders;
import be.elevenways.hohenheim.server.task.WatchSiteOutages;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduleKind;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskCatalog;
import be.elevenways.zenit.common.task.TaskDescriptor;
import be.elevenways.zenit.common.task.orm.SystemTaskHistoryModel;
import be.elevenways.zenit.common.task.orm.SystemTaskModel;
import be.elevenways.zenit.server.task.TaskBootstrap;
import be.elevenways.zenit.server.task.TaskService;
import be.elevenways.zenit.server.task.schedule.CronExpression;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end verification of {@code ServerMain}'s {@link TaskBootstrap} wiring, pinned
 * against the DISCOVERED catalog rather than a copied inventory: every Hohenheim
 * {@link ScheduledTask} Protoblast discovered must be named in {@link #PINNED}, every
 * declared schedule must reconcile into {@code system_task}, and which tasks fire at boot
 * is DERIVED from each task's own {@link ScheduleKind} so the declaration and the
 * expectation cannot drift apart.
 *
 * The suite boots with every role enabled (the settings defaults), so no role gate
 * retracts a declaration here.
 */
class HohenheimTaskBootstrapTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** Only Hohenheim's own tasks are this suite's business; the catalog also holds framework ones. */
    private static final String TASK_PACKAGE = "be.elevenways.hohenheim.";

    /** A Hohenheim task's stored type is its id, {@code hohenheim:<path>}. */
    private static final String TASK_NAMESPACE = HohenheimIds.PRODUCT.namespace() + ":";

    /**
     * Every Hohenheim {@link ScheduledTask} that exists.
     *
     * AIDEV-NOTE: this list is the ONLY hand-written thing left here, and it is compared
     * for EXACT equality against the discovered catalog -- adding a task without adding it
     * here fails. That is the point: a new task's schedule kind and role gate get looked at
     * once, deliberately. Everything downstream (which tasks reconcile, which fire at boot)
     * is derived from the declarations, never re-listed.
     */
    private static final List<Class<? extends ScheduledTask>> PINNED = List.of(
        CountKernelStops.class,
        BackupControlPlane.class,
        BackupDatabases.class,
        BackUpSiteFiles.class,
        CheckDiskPools.class,
        CheckDnsDelegations.class,
        CheckForeignKeys.class,
        CleanOldInstanceLogs.class,
        CleanOldOutages.class,
        CleanOldReleaseCopies.class,
        CleanOrphanCertificates.class,
        KeepSystemsUpdated.class,
        MeasureServersWeekly.class,
        KeepRecoveryArchive.class,
        KeepSshPenalties.class,
        KeepSshTrap.class,
        KeepVpnWayIns.class,
        MirrorDnsPeers.class,
        MonitorStacks.class,
        ObserveInstanceDisk.class,
        ObserveInstanceMemory.class,
        PollGitSources.class,
        PollVpnNames.class,
        ProbeDnsSecondaries.class,
        ProbeLinkedServers.class,
        ReadAppDestinations.class,
        ReapIncusControllers.class,
        ReclaimDockerImages.class,
        ReconcileDockerResources.class,
        ReconcileEngineIsolation.class,
        ReconcileInstanceStatus.class,
        RepairDatabaseLinks.class,
        RestartHungWorkloads.class,
        RunDriveSelfTests.class,
        ResignDnssecZones.class,
        SecuritySweep.class,
        SettleSharedGroups.class,
        ShowServerScreens.class,
        SuperviseProxyListeners.class,
        UpdateSystemIpAddresses.class,
        UpdateSystemUsers.class,
        VerifyIncusIsolation.class,
        VerifyWorkloadIsolation.class,
        WatchSiteOutages.class,
        WatchRemoteFolders.class,
        SweepSandboxes.class,
        KeepLocalNetworks.class,
        SettleSentBackups.class,
        SettleServedFolders.class,
        ReportServerAddresses.class,
        KeepSharedFolderAccess.class,
        CheckBackupsDue.class,
        CheckRepositories.class);

    private static TaskService service;

    /** The second this suite's boot began: a run started before it belongs to another class sharing the database. */
    private static Instant booted;

    /** When the boot returned: a boot fire starts by then, give or take the few seconds a virtual thread takes. */
    private static Instant bootReturned;

    @BeforeAll
    static void boot() throws Exception {
        // Role-gated declarations read the boot snapshot: every role defaults to on, the
        // full-node set, and the lane's settings root carries no operator overrides.
        HohenheimSettingsBoot.load();

        HohenheimEndpoints.init();
        // auto-discovery creates system_task + the M0xx tables

        booted = Now.instant().truncatedTo(ChronoUnit.SECONDS);
        service = TaskBootstrap.start(HohenheimDatabase.datasource());
        bootReturned = Now.instant();
    }

    @AfterAll
    static void shutdown() {
        if (service != null) service.shutdown();
    }

    @Test
    void everyDiscoveredTaskIsPinned() {
        assertThat(discovered().stream().map(descriptor -> descriptor.taskClass().getName()).toList())
            .as("every discovered Hohenheim ScheduledTask must be named in PINNED"
                + " -- a new task declares boot behaviour and a role gate, both reviewed here")
            .containsExactlyInAnyOrderElementsOf(
                PINNED.stream().map(Class::getName).toList());
    }

    @Test
    void everyDeclaredScheduleIsReconciledIntoSystemTask() {
        List<String> reconciled = service.taskModel().findAllSystemRows().stream()
            .map(row -> (String) row.get(SystemTaskModel.TYPE))
            .filter(type -> type != null && type.startsWith(TASK_NAMESPACE))
            .distinct()
            .toList();

        assertThat(reconciled)
            .as("system_task must hold a row for exactly the tasks that declare a schedule")
            .containsExactlyInAnyOrderElementsOf(typesDeclaring(true));
    }

    @Test
    void bootAndCronDiscoveryTasksFireAtStartup() throws Exception {
        List<String> bootTypes = typesWithBootSchedule(true);
        assertThat(bootTypes)
            .as("a full-role node declares BOOT_AND_CRON tasks; an empty set would make"
                + " this whole test vacuous")
            .isNotEmpty();

        for (String type : bootTypes) {
            // Boot fires run async on virtual threads, so the row may land shortly after. One that found nothing to do
            // leaves no row, but its schedule says when it looked (TaskContext.reportIdle).
            Poll.until("BOOT_AND_CRON task should have run shortly after boot: " + type,
                Duration.ofSeconds(5), Duration.ofMillis(100),
                () -> !service.historyModel().findRecentForType(type, 5).isEmpty()
                    || service.taskModel().findAllSystemRows().stream().anyMatch(row ->
                        type.equals(row.get(SystemTaskModel.TYPE)) && row.get(SystemTaskModel.LAST_IDLE_AT) != null));
        }
    }

    /**
     * AIDEV-NOTE: a quiet task's run counts as a boot fire only inside this boot's window: from the boot's second
     * until five seconds after the boot returned, or its own first cron fire if sooner. The history table is the
     * JVM's shared database, so a run another class started before or well after this boot, or this task's own cron
     * tick once its minute came round (under load the suite takes that long), is no boot fire; judging every row of
     * the type failed beside other classes.
     */
    @Test
    void tasksWithoutABootScheduleDoNotFireAtStartup() {
        List<TaskDescriptor> quiet = descriptorsWithBootSchedule(false);
        assertThat(quiet)
            .as("tasks that declare only cron schedules must exist for this test to mean anything")
            .isNotEmpty();

        for (TaskDescriptor descriptor : quiet) {
            String type = descriptor.typePath();
            Instant firstTick = descriptor.defaultSchedules().stream()
                .map(declared -> CronExpression.parse(declared.cron()).nextFireAfter(booted).orElse(Instant.MAX))
                .min(Comparator.naturalOrder()).orElse(Instant.MAX);
            // Boot fires start as the boot returns (async, as the boot test's 5 s poll allows for).
            Instant windowEnd = firstTick.isBefore(bootReturned.plusSeconds(5)) ? firstTick
                : bootReturned.plusSeconds(5);
            assertThat(service.historyModel().findRecentForType(type, 50))
                .as("task declaring no BOOT_AND_CRON schedule must NOT fire at boot: " + type)
                .noneMatch(run -> {
                    Instant started = run.get(SystemTaskHistoryModel.STARTED_AT);
                    return started != null && !started.isBefore(booted) && started.isBefore(windowEnd);
                });
        }
    }

    /** The Hohenheim half of the compile-time-discovered catalog. */
    private static List<TaskDescriptor> discovered() {
        return TaskCatalog.all().stream()
            .filter(descriptor -> descriptor.taskClass().getName().startsWith(TASK_PACKAGE))
            .toList();
    }

    /** @param declaring true for tasks declaring at least one schedule, false for the rest */
    private static List<String> typesDeclaring(boolean declaring) {
        return discovered().stream()
            .filter(descriptor -> descriptor.defaultSchedules().isEmpty() != declaring)
            .map(TaskDescriptor::typePath)
            .toList();
    }

    /**
     * Partition the declaring tasks by their OWN declaration, so the boot expectation is
     * whatever the task said and can never be a stale copy of it.
     *
     * @param withBoot true for tasks declaring a BOOT_AND_CRON schedule, false for the
     *                 declaring tasks that do not
     */
    private static List<String> typesWithBootSchedule(boolean withBoot) {
        return descriptorsWithBootSchedule(withBoot).stream().map(TaskDescriptor::typePath).toList();
    }

    /** @return the declaring tasks with, or without, a BOOT_AND_CRON schedule of their own */
    private static List<TaskDescriptor> descriptorsWithBootSchedule(boolean withBoot) {
        return discovered().stream()
            .filter(descriptor -> !descriptor.defaultSchedules().isEmpty())
            .filter(descriptor -> descriptor.defaultSchedules().stream()
                .map(ScheduleDeclaration::kind)
                .anyMatch(kind -> kind == ScheduleKind.BOOT_AND_CRON) == withBoot)
            .toList();
    }
}
