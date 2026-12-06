package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.HostReadings.Reading;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.instance.InstanceCapacity;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.MemoryHealth;
import be.elevenways.hohenheim.server.instance.MemoryHistory;
import be.elevenways.hohenheim.server.runtime.StatsFeed;
import be.elevenways.hohenheim.server.runtime.StatsReading;
import be.elevenways.hohenheim.server.runtime.StatsStreamSupport;
import be.elevenways.hohenheim.server.traffic.AppCounters;
import be.elevenways.hohenheim.server.traffic.UsageCounting;
import be.elevenways.hohenheim.server.traffic.UsageTrouble;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The minute sampler: one reading of every measurable server's own kernel onto its record and into its kept levels
 * ({@link HostReadings}, {@link UsageCounting}), judged by the four rules of trouble ({@link UsageTrouble}), and one
 * reading of every running app: its processor and memory into its kept levels, its memory into {@link MemoryHistory}
 * when it holds a reservation, and its network counters into its
 * traffic totals ({@link AppCounters}), so every running app is read, a reservation or not.
 *
 * AIDEV-NOTE: an app is read through the driver's own stats lane ({@link StatsStreamSupport}), one reading and closed,
 * so a third driver is sampled by its feed alone. A read that fails keeps the app's history (one blip is no reason to
 * start its windows again) and its counters' baseline; only an app that stopped running is forgotten. The host stamp
 * is a heartbeat's kind of write: HostModel captures none of the facts, so it is bookkeeping, never activity. The
 * sweep runs every {@link #SAMPLE_INTERVAL}, the finest step the kept levels have; MemoryHistory keeps its own pace.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class ObserveInstanceMemory extends ScheduledTask {

    /** How often every server and running app is read: the minute, the store's finest period. */
    public static final Duration SAMPLE_INTERVAL = Duration.ofMinutes(1);

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("observe_instance_memory");
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull ObserveInstanceMemory newTask() {
        return new ObserveInstanceMemory();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        return HohenheimRoles.schedulesWhen(
            List.of(ScheduleDeclaration.fallback("*/" + SAMPLE_INTERVAL.toMinutes() + " * * * *")),
            HohenheimRoles.Role.INSTANCES);
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public void executor(TaskContext ctx) {
        sweep();
    }

    /**
     * Reads every server whose kernel its shell reaches, then every running app: its counters always, its processor
     * and memory into its levels, its memory into its history when it holds a reservation.
     *
     * AIDEV-NOTE: hosts first: their shell has its own time bound, while a daemon's stats stream answers when it
     * answers, so a wedged daemon may hold the app half of the sweep but never the hosts' readings.
     */
    public static void sweep() {
        HostModel hosts = Models.get(HostModel.class);
        Set<Integer> read = new HashSet<>();
        for (Row server : hosts.find().all()) {
            // A quarantined host's answer proves nothing about which machine answered, as on the heartbeat.
            if (server.get(HostModel.QUARANTINED_AT) != null || !HostReadings.measurable(server)) {
                continue;
            }
            Reading reading = HostReadings.read(server, HostShell.forHost(server));
            if (reading != null) {
                int serverId = server.get(HostModel.ID);
                read.add(serverId);
                // Kept, recorded on the row as stored now and judged by the four rules; a move into or out of trouble
                // alerts. One server that cannot be settled never stops the others' readings.
                try {
                    UsageTrouble.settle(serverId, reading, Now.instant());
                } catch (RuntimeException unsettled) {
                    Blast.log("HOST READINGS: could not settle", server.get(HostModel.NAME), "-", unsettled);
                }
            }
        }
        Duration keep = MemoryHealth.Thresholds.current().longest();
        Set<Integer> running = new HashSet<>();
        Set<Integer> reserving = new HashSet<>();
        UsageCounting.AppSweep apps = new UsageCounting.AppSweep();
        for (Row instance : Models.get(InstanceModel.class).find()
                .where(InstanceModel.STATUS.eq(InstanceModel.STATUS_RUNNING))
                .all()) {
            Integer id = instance.get(InstanceModel.ID);
            if (id == null) {
                continue;
            }
            running.add(id);
            boolean reserves = InstanceCapacity.reservedMbOf(instance) > 0;
            if (reserves) {
                reserving.add(id);
            }
            StatsReading reading = readingOf(id);
            int appId = ApplicationReleases.linkOwnerOf(instance);
            if (reading == null) {
                apps.workload(appId, null, null);
                continue;
            }
            AppCounters.observe(appId, id, reading);
            apps.workload(appId, UsageCounting.coresOf(id, reading), reading.memoryBytes());
            if (reserves) {
                MemoryHistory.record(id, new MemoryHistory.Sample(Now.instant(), reading.memoryBytes()), keep);
            }
        }
        apps.count(Now.instant());
        MemoryHistory.retain(reserving);
        AppCounters.retain(running);
        UsageCounting.retain(running, read);
    }

    /** @return the workload's reading now, null when its driver has no stats lane or it would not answer */
    private static @Nullable StatsReading readingOf(int instanceId) {
        try {
            InstanceService.Resolved resolved = new InstanceService().resolve(instanceId);
            if (!(resolved.runtime() instanceof StatsStreamSupport support)) {
                return null;
            }
            try (StatsFeed feed = support.openStats(resolved.spec().handle())) {
                return feed.next();
            }
        } catch (IOException | RuntimeException unreadable) {
            Blast.log("MEMORY: could not sample instance", instanceId, "-", unreadable.getMessage());
            return null;
        }
    }
}
