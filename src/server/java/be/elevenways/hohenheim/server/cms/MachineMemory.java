package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.instance.InstanceCapacity;
import be.elevenways.hohenheim.server.traffic.UsageApps;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What the memory of one machine is promised to its apps beyond what it has, and what the machine itself takes, in the
 * words its page and its read say.
 *
 * AIDEV-NOTE: a MACHINE's, never a record's: a machine with a Docker and an Incus record has one memory that the apps
 * of both grow into (ServerMachines). Promising more than there is stays allowed (InstanceCapacity's product decision);
 * it is said, never refused.
 *
 * @param maximumsBytes what its apps may all grow to together
 * @param totalBytes    the memory it has, null when no record's measurement of it is recent enough
 * @param above         how far each app may grow above what it reserved, largest first, by its id; one that may not is
 *                      absent
 * @param itselfBytes   what is in use beside its apps, null where an app's use or the machine's is not known now
 * @param reserveBytes  what stays free for the machine itself when apps are placed
 * @author Jelle De Loecker
 * @since  0.10.0
 */
record MachineMemory(long maximumsBytes, @Nullable Long totalBytes, @NonNull Map<Integer, Long> above,
                     @Nullable Long itselfBytes, long reserveBytes) {

    /** The read line this says. */
    static final String READ_LINE = "memory promised";

    /** The most apps the words name. */
    private static final int NAMED = 5;

    /** @return the memory of the server's machine, read now from the records and the apps' last kept minute */
    static @NonNull MachineMemory of(@NonNull Row server) {
        List<Row> records = ServerMachines.recordsOf(server);
        List<Row> workloads = new ArrayList<>();
        UsageApps.workloadsOn(records.stream().map(record -> (Integer) record.get(HostModel.ID)).toList()).values()
            .forEach(workloads::addAll);
        boolean measured = records.stream().anyMatch(record -> HostReadings.freshUsageOf(record) != null);
        return of(records, workloads, measured ? UsageReads.lastMinute(UsageApps.ownersOf(workloads)) : Map.of());
    }

    /**
     * @param records     every record of the machine
     * @param workloads   every workload placed on any of them
     * @param lastMinutes what the apps used in their last kept minute, by id
     */
    static @NonNull MachineMemory of(@NonNull List<Row> records, @NonNull List<Row> workloads,
                                     @NonNull Map<Integer, UsageReads.AppNow> lastMinutes) {
        long maximums = 0;
        Map<Integer, Long> growth = new HashMap<>();
        for (Row workload : workloads) {
            long maximum = InstanceCapacity.maximumMbOf(workload);
            maximums += maximum;
            growth.merge(ApplicationReleases.linkOwnerOf(workload),
                ByteUnit.MEGABYTE.bytes(maximum - InstanceCapacity.reservedMbOf(workload)), Long::sum);
        }
        Map<Integer, Long> above = new LinkedHashMap<>();
        growth.entrySet().stream().filter(app -> app.getValue() > 0)
            .sorted(Map.Entry.<Integer, Long>comparingByValue(Comparator.reverseOrder())
                .thenComparing(Map.Entry.comparingByKey()))
            .forEach(app -> above.put(app.getKey(), app.getValue()));
        Long total = null;
        Long itself = null;
        Long apps = appsBytes(workloads, lastMinutes);
        for (Row record : records) {
            Long measured = total == null ? InstanceCapacity.totalMbOf(record) : null;
            if (measured != null) {
                total = ByteUnit.MEGABYTE.bytes(measured);
            }
            HostReadings.Usage usage = itself == null && apps != null ? HostReadings.freshUsageOf(record) : null;
            if (usage != null && apps <= usage.usedBytes()) {
                itself = usage.usedBytes() - apps;
            }
        }
        return new MachineMemory(ByteUnit.MEGABYTE.bytes(maximums), total, above, itself,
            ByteUnit.MEGABYTE.bytes(InstanceCapacity.reserveMb()));
    }

    /**
     * @return what the apps of these workloads use together, null while one that may run was not read; one known to be
     *         stopped uses nothing, whatever its last minute before that said
     */
    static @Nullable Long appsBytes(@NonNull Collection<Row> workloads,
                                    @NonNull Map<Integer, UsageReads.AppNow> lastMinutes) {
        long sum = 0;
        Set<Integer> stopped = UsageApps.stoppedAmong(workloads);
        for (Integer app : UsageApps.ownersOf(workloads)) {
            if (stopped.contains(app)) {
                continue;
            }
            UsageReads.AppNow last = lastMinutes.get(app);
            if (last == null || last.memoryBytes() == null) {
                return null;
            }
            sum += last.memoryBytes();
        }
        return sum;
    }

    /** @return whether its apps may grow to more than it has; false where what it has is not known */
    boolean overPromised() {
        return this.totalBytes != null && this.maximumsBytes > this.totalBytes;
    }

    /**
     * @return the apps that may grow farthest above what they reserved, largest first: as many as it takes for the rest
     *         to fit without their growth, at most {@link #NAMED}; that naming these is enough is not said
     */
    @NonNull List<Integer> farthest() {
        List<Integer> farthest = new ArrayList<>();
        long left = this.maximumsBytes;
        for (Map.Entry<Integer, Long> app : this.above.entrySet()) {
            if (this.totalBytes == null || left <= this.totalBytes || farthest.size() == NAMED) {
                break;
            }
            farthest.add(app.getKey());
            left -= app.getValue();
        }
        return farthest;
    }

    /**
     * @param names the apps' names by id
     * @return that its apps may grow to more than it has, which may grow farthest and, where it is known, what the
     *         machine itself takes against what stays free for it; null where its apps fit, or what it has is not known
     */
    @Nullable Microcopy words(@NonNull Map<Integer, String> names) {
        if (!this.overPromised()) {
            return null;
        }
        List<Microcopy> said = new ArrayList<>();
        said.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("memory_promised")
            .withArg("maximums", this.maximumsBytes).withArg("total", this.totalBytes));
        List<Microcopy> apps = this.farthest().stream().map(app -> HohenheimMicrocopy.SERVER_OVERVIEW
            .of("memory_promised_app").withArg("app", names.getOrDefault(app, ""))
            .withArg("above", this.above.get(app))).toList();
        if (!apps.isEmpty()) {
            said.add(Microcopy.literal(" "));
            said.add(HohenheimMicrocopy.SERVER_OVERVIEW.of("memory_promised_apps")
                .withArg("apps", Microcopy.list(apps)));
        }
        if (this.itselfBytes != null) {
            said.add(Microcopy.literal(" "));
            said.add(HohenheimMicrocopy.SERVER_OVERVIEW.of(this.itselfBytes > this.reserveBytes
                    ? "memory_itself_over" : "memory_itself_within")
                .withArg("itself", this.itselfBytes).withArg("reserve", this.reserveBytes));
        }
        return Microcopy.concat(said);
    }
}
