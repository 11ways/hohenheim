package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.runtime.IncusDefinitions;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;

/**
 * A host's disk: the filesystem holding its instance data, measured on the heartbeat and stored as the
 * {@link HostFact#DISK_TOTAL} and {@link HostFact#DISK_FREE} facts beside its memory reading.
 *
 * AIDEV-NOTE: instance data is where the workloads keep it. An Incus host keeps its machines' disks in the storage pool
 * its default profile's root device names; every other host keeps app volumes under the volume root
 * ({@link VolumeBackends#volumeRoot}), which on the live twins is a separate device from the daemon's own root.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class HostDisk {

    /**
     * A stored disk reading.
     *
     * @param space      the filesystem's size and free bytes
     * @param measuredAt when it was measured, null for a reading without its stamp
     * @param fresh      whether it is inside the host facts' freshness bound ({@code capacity.facts_max_age_hours})
     */
    public record Reading(@NonNull DiskSpace space, @Nullable Instant measuredAt, boolean fresh) {
    }

    private HostDisk() {
    }

    /**
     * Measures the named host's instance-data filesystem now; a host that cannot answer is logged and measured as
     * nothing.
     *
     * @return the space, null when the host is unknown or could not be measured
     */
    public static @Nullable DiskSpace measure(@NonNull String serverName) {
        Row server = Models.get(HostModel.class).findByName(serverName);
        if (server == null) {
            return null;
        }
        try {
            return HostModel.isIncus(server)
                ? incusSpace(new HostService().incusClientFor(serverName))
                : InstanceVolumes.spaceOn(serverName);
        } catch (IOException | RuntimeException unanswered) {
            Blast.log("HOST DISK: could not measure", serverName, "-", unanswered.getMessage());
            return null;
        }
    }

    /** Records a reading on the row, stamped {@code at}, without saving it. */
    public static void record(@NonNull Row server, @NonNull DiskSpace space, @NonNull Instant at) {
        HostPreflight.recordReadings(server,
            Map.of(HostFact.DISK_TOTAL, space.totalBytes(), HostFact.DISK_FREE, space.freeBytes()), at);
    }

    /** @return the host's stored disk reading, null when it was never measured */
    public static @Nullable Reading storedOf(@NonNull Row server) {
        long[] stored = HostPreflight.storedFigures(server, HostFact.DISK_TOTAL, HostFact.DISK_FREE);
        if (stored == null || stored[0] <= 0 || stored[1] < 0 || stored[1] > stored[0]) {
            return null;
        }
        Instant measuredAt = HostPreflight.factMeasuredAt(server, HostFact.DISK_TOTAL.token());
        return new Reading(new DiskSpace(stored[0], stored[1]), measuredAt,
            HostPreflight.measuredRecently(measuredAt));
    }

    /**
     * Moves the disk's latch to its {@link DiskFill} now: passing into a fuller one with a severity alerts, and so does
     * being roomy again after one ({@link HostAlerts}). A disk the minute reading of now judges itself
     * ({@link #judgedByReading}) is not judged here; without that reading the heartbeat judges it.
     *
     * AIDEV-NOTE: on the transition only: a disk sitting at 90% raises one alert when it crosses the threshold, not one
     * per sweep; crossing into critical is a second, worse state and alerts again.
     */
    public static void alertFill(HostAlerts.@NonNull Latches latches, @NonNull Row server, @NonNull DiskSpace after) {
        if (judgedByReading(server)) {
            return;
        }
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        latches.judge(HostAlerts.DISK, after.fill(), DiskFill::ofToken,
            Alerts.about(HostModel.MODEL_ID, server.get(HostModel.ID)),
            () -> new HostAlerts.Alarm(NotificationEvents.DISK_FULL, HohenheimMicrocopy.ALERT.of("disk_full_subject")
                .withArg("host", name).withArg("percent", after.percentUsed()), after.fillWords()),
            () -> roomAlarm(server, after));
    }

    /** @return the alert of the server's instance-data disk having room again at {@code after} */
    public static HostAlerts.@NonNull Alarm roomAlarm(@NonNull Row server, @NonNull DiskSpace after) {
        return new HostAlerts.Alarm(NotificationEvents.DISK_ROOM, HohenheimMicrocopy.ALERT.of("disk_room_subject")
            .withArg("host", String.valueOf((Object) server.get(HostModel.NAME))).withArg("percent", after.percentUsed()),
            HohenheimMicrocopy.ALERT.of("disk_room_body").withArg("percent", after.percentUsed())
                .withArg("free", after.freeBytes()).withArg("total", after.totalBytes()));
    }

    /**
     * @return whether the minute reading judges this server's instance-data filesystem itself: a server it measures
     *         ({@link HostReadings#measurable}) whose instance data is its volume root, read lately (a reading that
     *         missed its disks keeps their judgement); an Incus server's pool is measured by its daemon alone
     */
    public static boolean judgedByReading(@NonNull Row server) {
        return HostReadings.measurable(server) && !HostModel.isIncus(server)
            && HostReadings.freshUsageOf(server) != null;
    }

    /** The space of the pool the default profile's root disk lives on ({@link IncusDefinitions#managedPoolName}). */
    public static @NonNull DiskSpace incusSpace(@NonNull IncusClient incus) throws IOException {
        return IncusPools.space(incus, IncusDefinitions.managedPoolName(incus));
    }
}
