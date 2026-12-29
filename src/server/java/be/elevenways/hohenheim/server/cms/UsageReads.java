package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.traffic.HohenheimTraffic;
import be.elevenways.hohenheim.server.traffic.UsageLevel;
import be.elevenways.hohenheim.server.traffic.UsageTrouble;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.data.ArchivedLane;
import be.elevenways.zenit.common.data.DataBucket;
import be.elevenways.zenit.common.data.DataBuckets;
import be.elevenways.zenit.common.data.DataSeries;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.hohenheim.server.traffic.UsageApps;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.traffic.common.TrafficGranularity;
import be.elevenways.zenit.traffic.common.TrafficMeasure;
import be.elevenways.zenit.traffic.server.LevelTotals;
import be.elevenways.zenit.traffic.server.TrafficQuery;
import be.elevenways.zenit.traffic.server.TrafficEvidence;
import be.elevenways.zenit.traffic.server.TrafficReader;
import be.elevenways.zenit.traffic.server.TrafficTotals;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Set;

/**
 * The reads of what a server or an app did over a span ending at a moment: each level's average and highest over the
 * span and per step, the bytes its real cards (a server) or its network (an app) moved, a server's filesystems, and,
 * when asked, the apps on a server ranked by processor and by memory.
 *
 * AIDEV-NOTE: everything is the kept levels (UsageCounting, read every minute by the sampler), never a live read: a
 * span is one read of the servers' store and one of the apps' store, whatever the number of apps. The span arguments
 * are the traffic reads' own fields (TrafficReads.PERIOD, UNTIL), so a tool and a screen spell a span alike. Processor
 * use is cores busy; a server's read says its cores, so a share is the reader's to work out. A server's read is an
 * administrator's, as its traffic is; an app's is whoever manages it, as its network read is.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class UsageReads {

    /** The levels a server's read says, in their order. */
    public static final List<UsageLevel> SERVER_LEVELS = List.of(UsageLevel.PROCESSOR, UsageLevel.LOAD,
        UsageLevel.WAITING_DISK, UsageLevel.WAITING_MEMORY, UsageLevel.MEMORY_USED, UsageLevel.MEMORY_CACHE,
        UsageLevel.SWAP_USED, UsageLevel.TEMPERATURE);

    /** The levels an app's read says. */
    public static final List<UsageLevel> APP_LEVELS = List.of(UsageLevel.PROCESSOR, UsageLevel.MEMORY_USED);

    /** The levels a read says per step. */
    public static final List<UsageLevel> STEPPED = List.of(UsageLevel.PROCESSOR, UsageLevel.MEMORY_USED);

    /** The value of {@link #SERVER_TOP} that ranks a server's apps. */
    public static final String TOP_APPS = "apps";

    /** What a server's read lists beside its own figures. */
    public static final EnumField SERVER_TOP = EnumField.builder("top")
        .help(HohenheimMicrocopy.HELP.of("usage_top"))
        .value(TOP_APPS, TOP_APPS, HohenheimMicrocopy.HOHENHEIM.of("usage_top_apps"))
        .build();

    /**
     * A read's input.
     *
     * @param period the span's token, null for a day
     * @param until  the span's end, null for now
     * @param top    {@link #TOP_APPS} to rank a server's apps, null for none
     */
    public record ReadInput(@Nullable String period, @Nullable Instant until, @Nullable String top) {
    }

    /**
     * An app's read's input: an app has no apps to rank.
     *
     * @param period the span's token, null for a day
     * @param until  the span's end, null for now
     */
    public record AppReadInput(@Nullable String period, @Nullable Instant until) {
    }

    /**
     * One app's levels over the span.
     *
     * @param processor its cores busy, null when its driver reads it none
     * @param memory    its memory in use, null when it was not read in the span
     */
    public record AppUse(int appId, @NonNull String name, @Nullable LevelTotals processor,
                         @Nullable LevelTotals memory) {
    }

    /**
     * One filesystem over the span.
     *
     * @param added what its use grew by from the span's first kept step to its last, null with fewer than two
     */
    public record Disk(@NonNull String mount, @NonNull LevelTotals used, @Nullable LevelTotals size,
                       @Nullable Long added) {
    }

    /**
     * What a read found.
     *
     * @param cores      a server's cores as last read, 0 for an app or a server never read
     * @param levels     each level read in the span, in the subject's order; a level never read is absent
     * @param steps      each stepped level's average and highest per step (TrafficReader.Collected.levelSeries)
     * @param network    the bytes the subject moved over the span
     * @param disks      a server's filesystems, none for an app
     * @param apps       a server's apps by processor, the most first, when asked; null when not
     * @param appsMemory the same apps by memory, the most first; null when not asked
     * @param bounds     the start of each step, then the end of the last: one more than the buckets of every series
     * @param moved      the bytes received and sent per step (TrafficReader.Collected.series of BYTES)
     * @param appSteps   each stepped level's average per step for each of a server's apps (series keyed by the app's
     *                   source, named by the app), when its apps were asked; empty when not
     */
    public record Read(@NonNull TrafficQuery query, int cores, @NonNull Map<UsageLevel, LevelTotals> levels,
                       @NonNull Map<UsageLevel, DataBuckets> steps, @NonNull TrafficTotals network,
                       @NonNull List<Disk> disks, @Nullable List<AppUse> apps, @Nullable List<AppUse> appsMemory,
                       @NonNull List<Instant> bounds, @NonNull DataBuckets moved,
                       @NonNull Map<UsageLevel, DataBuckets> appSteps, int expectedApps,
                       @Nullable Microcopy appsWarning) {

        public @Nullable Microcopy warning() {
            return this.appsWarning != null ? this.appsWarning : this.network.coverage().warning();
        }

        /** The highest known bucket is not the span's peak if any period is missing. */
        public @Nullable Peak processorPeak() {
            if (!this.network.coverage().periodsComplete()) return null;
            DataSeries highest = seriesOf(this.steps.get(UsageLevel.PROCESSOR), TrafficReader.HIGHEST_SERIES);
            if (highest == null) return null;
            Peak peak = null;
            for (int i = 0; i < highest.buckets().size(); i++) {
                DataBucket step = highest.buckets().get(i);
                Double value = step.value();
                if (value != null && (peak == null || value > peak.value())) {
                    peak = new Peak(i, step, value);
                }
            }
            return peak;
        }

        /** @return whether anything was kept in the span */
        public boolean counted() {
            return !this.levels.isEmpty();
        }
    }

    public record Peak(int index, @NonNull DataBucket step, double value) {
    }

    static @Nullable DataSeries seriesOf(@Nullable DataBuckets read, @NonNull String key) {
        if (read == null) return null;
        for (DataSeries each : read.series()) {
            if (key.equals(each.key())) return each;
        }
        return null;
    }

    /** Reads what a server did over a span. */
    public static final Operation<Row, ReadInput, Read> READ_SERVER =
        Operation.declare(HohenheimIds.id("read_server_usage"))
            .happened(OperationSentences.of("read_server_usage"))
            .label(HohenheimMicrocopy.HOHENHEIM.of("read_server_usage_label"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("read_server_usage_description"))
            .icon(Icon.of("gauge"))
            .one(SubjectType.record(HostModel.REF))
            .gate(HohenheimSources.OPERATOR)
            .input(OperationInput.of(FormSpec.builder().add(TrafficReads.PERIOD).add(TrafficReads.UNTIL)
                    .add(SERVER_TOP).build(),
                ReadInput.class, values -> new ReadInput(values.get(TrafficReads.PERIOD),
                    values.get(TrafficReads.UNTIL), values.get(SERVER_TOP))))
            .result(Read.class)
            .facts(OperationFact.READ_ONLY)
            .register();

    /** Reads what an app did over a span. */
    public static final Operation<Row, AppReadInput, Read> READ_APP =
        Operation.declare(HohenheimIds.id("read_app_usage"))
            .happened(OperationSentences.of("read_app_usage"))
            .label(HohenheimMicrocopy.HOHENHEIM.of("read_app_usage_label"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("read_app_usage_description"))
            .icon(Icon.of("gauge"))
            .one(InstanceOperations.INSTANCE)
            // Who sees an app's figures live on its Stats tab sees them kept too: the tab's own permission.
            .gate(InstanceOperations.gate(HohenheimCapabilities.VIEW))
            .input(OperationInput.of(FormSpec.builder().add(TrafficReads.PERIOD).add(TrafficReads.UNTIL).build(),
                AppReadInput.class, values -> new AppReadInput(values.get(TrafficReads.PERIOD),
                    values.get(TrafficReads.UNTIL))))
            .result(Read.class)
            .facts(OperationFact.READ_ONLY)
            .register();

    static {
        OperationHandlers.attach(READ_SERVER)
            .handle(call -> server(call.subject(), Objects.requireNonNull(call.input(), "a read has its input"),
                call.access()));
        // The trash too: a deleted app's Metrics tab still draws what was kept of it, and its record is read in the
        // live lane alone unless the operation says otherwise.
        OperationHandlers.attach(READ_APP)
            .source(OperationPipeline.modelSource(InstanceModel.REF, true).inLane(ArchivedLane.BOTH))
            .applies(AppNetworkReads::counts)
            .handle(call -> app(call.subject(), Objects.requireNonNull(call.input(), "a read has its input"),
                call.access()));
    }

    private UsageReads() {
    }

    /**
     * Reads a server's levels, bytes and filesystems over the span, and its apps when asked.
     *
     * @throws DomainRefusal SERVICE_UNAVAILABLE while counting is stopped (the process is ending)
     */
    static @NonNull Read server(@NonNull Row server, @NonNull ReadInput input, @Nullable AccessContext caller) {
        int serverId = server.get(HostModel.ID);
        String source = HohenheimTraffic.serverSource(serverId);
        HostReadings.Usage now = HostReadings.usageOf(server);
        Set<String> sources = new LinkedHashSet<>();
        sources.add(source);
        Map<String, String> mounts = new HashMap<>();
        for (HostReadings.Filesystem filesystem : now == null ? List.<HostReadings.Filesystem>of()
            : now.filesystems()) {
            String disk = HohenheimTraffic.diskSource(serverId, filesystem.mount());
            sources.add(disk);
            mounts.put(disk, filesystem.mount());
        }
        TrafficQuery query = TrafficReads.query(sources, input.period(), input.until());
        TrafficReader.Collected span = TrafficReads.opened(HohenheimTraffic.Counted.SERVERS).reader()
            .collected(query, false);
        TrafficEvidence evidence = new TrafficEvidence();
        var bySource = evidence.sources(span.totalsBySourceReport());
        var periods = evidence.sources(span.periodsBySourceReport());
        List<Disk> disks = new ArrayList<>();
        for (Map.Entry<String, String> disk : mounts.entrySet()) {
            TrafficTotals kept = bySource.get(disk.getKey());
            LevelTotals used = kept == null ? null : kept.level(UsageLevel.DISK_USED.storageKey());
            if (used != null) {
                disks.add(new Disk(disk.getValue(), used, kept.level(UsageLevel.DISK_SIZE.storageKey()),
                    UsageTrouble.added(periods.get(disk.getKey()))));
            }
        }
        disks.sort(Comparator.comparing(Disk::mount));
        // The disks keep other levels than the server's, so the span's totals and steps of the server's levels are
        // its own, and its bytes too: a filesystem moves none.
        TrafficTotals own = span.totals();
        List<AppUse> apps = null;
        List<AppUse> appsMemory = null;
        Map<UsageLevel, DataBuckets> appSteps = new EnumMap<>(UsageLevel.class);
        TrafficEvidence appEvidence = new TrafficEvidence();
        Set<Integer> owners = Set.of();
        if (TOP_APPS.equals(input.top())) {
            owners = UsageApps.ownersOn(List.of(serverId)).getOrDefault(serverId, Set.of());
            apps = apps(owners, query, caller, appSteps, appEvidence);
            appsMemory = new ArrayList<>(apps);
            appsMemory.sort(Comparator.comparing((AppUse app) -> average(app.memory())).reversed()
                .thenComparing(AppUse::name));
        }
        return new Read(query, now == null ? 0 : now.cores(), levels(own, SERVER_LEVELS), steps(span, caller), own,
            disks, apps, appsMemory, span.stepBounds(), moved(span, caller), appSteps, owners.size(),
            appEvidence.warning());
    }

    /**
     * Reads an app's levels and bytes over the span.
     *
     * @throws DomainRefusal SERVICE_UNAVAILABLE while counting is stopped (the process is ending); INSTANCE_NOT_PERMITTED
     *                       when the figures are another row's (a release's are its app's) the caller may not view
     */
    static @NonNull Read app(@NonNull Row app, @NonNull AppReadInput input, @Nullable AccessContext caller) {
        // A generated workload's levels are its owner app's, as the minute sampler keeps them: the gate judged the
        // row asked for, so the row whose figures these are is judged too.
        int ownerId = ApplicationReleases.linkOwnerOf(app);
        if (caller != null && ownerId != (int) app.get(InstanceModel.ID)
                && !HohenheimAccess.hasInstanceCapability(caller, ownerId, HohenheimCapabilities.VIEW)) {
            throw new DomainRefusal(HohenheimRefusalReason.INSTANCE_NOT_PERMITTED,
                "the figures of app " + ownerId + " without view on it");
        }
        String source = HohenheimTraffic.appSource(ownerId);
        TrafficQuery query = TrafficReads.query(Set.of(source), input.period(), input.until());
        TrafficReader.Collected span = TrafficReads.opened(HohenheimTraffic.Counted.APPS).reader()
            .collected(query, false);
        TrafficTotals totals = span.totals();
        return new Read(query, 0, levels(totals, APP_LEVELS), steps(span, caller), totals, List.of(), null, null,
            span.stepBounds(), moved(span, caller), Map.of(), 0, null);
    }

    /** @return the bytes received and sent per step, its labels in the caller's words */
    private static @NonNull DataBuckets moved(TrafficReader.@NonNull Collected span, @Nullable AccessContext caller) {
        return span.series(TrafficMeasure.BYTES, caller != null ? caller.locales() : null,
            caller != null ? caller.messageResolver() : null);
    }

    /**
     * @param steps receives each stepped level's average per step for each app, the app's name its series' label
     * @return the apps on the server, each its levels over the span, the most processor first; one read for all
     */
    private static @NonNull List<AppUse> apps(@NonNull Set<Integer> appIds, @NonNull TrafficQuery span,
                                              @Nullable AccessContext caller, @NonNull Map<UsageLevel, DataBuckets> steps,
                                              @NonNull TrafficEvidence evidence) {
        if (appIds.isEmpty()) {
            return new ArrayList<>();
        }
        Map<Integer, String> names = UsageApps.namesOf(appIds);
        Map<String, String> bySourceName = new HashMap<>();
        for (Integer appId : appIds) {
            bySourceName.put(HohenheimTraffic.appSource(appId), names.getOrDefault(appId, ""));
        }
        TrafficReader.Collected read = TrafficReads.opened(HohenheimTraffic.Counted.APPS).reader()
            .collected(new TrafficQuery(sourcesOf(appIds), span.from(), span.to(), span.granularity()), false)
            .naming(bySourceName::get);
        var bySource = evidence.sources(read.totalsBySourceReport());
        for (UsageLevel level : STEPPED) {
            steps.put(level, read.levelSeriesBySource(level.storageKey(), caller != null ? caller.locales() : null,
                caller != null ? caller.messageResolver() : null));
        }
        List<AppUse> apps = new ArrayList<>();
        for (Integer appId : appIds) {
            TrafficTotals kept = bySource.get(HohenheimTraffic.appSource(appId));
            if (kept != null && !kept.levels().isEmpty()) {
                apps.add(new AppUse(appId, names.getOrDefault(appId, ""),
                    kept.level(UsageLevel.PROCESSOR.storageKey()), kept.level(UsageLevel.MEMORY_USED.storageKey())));
            }
        }
        apps.sort(Comparator.comparing((AppUse app) -> average(app.processor())).reversed()
            .thenComparing(AppUse::name));
        return apps;
    }

    private static @NonNull Set<String> sourcesOf(@NonNull Collection<Integer> appIds) {
        Set<String> sources = new LinkedHashSet<>();
        for (Integer appId : appIds) {
            sources.add(HohenheimTraffic.appSource(appId));
        }
        return sources;
    }
    /** @return each of the levels the totals hold, in the given order */
    private static @NonNull Map<UsageLevel, LevelTotals> levels(@Nullable TrafficTotals totals,
                                                                @NonNull List<UsageLevel> order) {
        Map<UsageLevel, LevelTotals> levels = new EnumMap<>(UsageLevel.class);
        if (totals == null || !totals.coverage().periodsComplete()) return levels;
        for (UsageLevel level : order) {
            LevelTotals kept = totals.level(level.storageKey());
            if (kept != null) {
                levels.put(level, kept);
            }
        }
        return levels;
    }

    /** @return each stepped level's average and highest per step, its labels in the caller's words */
    private static @NonNull Map<UsageLevel, DataBuckets> steps(TrafficReader.@NonNull Collected span,
                                                                @Nullable AccessContext caller) {
        Map<UsageLevel, DataBuckets> steps = new EnumMap<>(UsageLevel.class);
        for (UsageLevel level : STEPPED) {
            steps.put(level, span.levelSeries(level.storageKey(), caller != null ? caller.locales() : null,
                caller != null ? caller.messageResolver() : null));
        }
        return steps;
    }

    /** The span the read lines take the apps' last readings from: a server's reading's span of now. */
    static final Duration LAST_READ = HostReadings.LAST_READ;

    /**
     * What an app used in its last kept minute.
     *
     * @param cores       its cores busy, null when its driver reads it no processor
     * @param memoryBytes its memory in use, null when it was not read
     */
    public record AppNow(@Nullable Double cores, @Nullable Long memoryBytes) {
    }

    /**
     * What each app used in its newest minute kept within {@link #LAST_READ}, one store read for all of
     * them, never a read of a server or a runtime: a list's figures now per row.
     *
     * @return by app id; an app not read in those minutes is absent
     */
    public static @NonNull Map<Integer, AppNow> lastMinute(@NonNull Collection<Integer> appIds) {
        return lastMinute(appIds, new TrafficEvidence());
    }

    private static @NonNull Map<Integer, AppNow> lastMinute(@NonNull Collection<Integer> appIds,
                                                           @NonNull TrafficEvidence evidence) {
        if (appIds.isEmpty()) {
            return Map.of();
        }
        Instant now = Now.instant();
        var minutes = evidence.sources(TrafficReads.opened(HohenheimTraffic.Counted.APPS)
            .reader().collected(new TrafficQuery(sourcesOf(appIds), now.minus(LAST_READ), now,
                TrafficGranularity.MINUTE), false).periodsBySourceReport());
        Map<Integer, AppNow> found = new HashMap<>();
        for (Integer appId : appIds) {
            NavigableMap<Instant, TrafficTotals> kept = minutes.get(HohenheimTraffic.appSource(appId));
            TrafficTotals last = kept == null || kept.isEmpty() ? null : kept.lastEntry().getValue();
            if (last == null) {
                continue;
            }
            LevelTotals cores = last.level(UsageLevel.PROCESSOR.storageKey());
            LevelTotals memory = last.level(UsageLevel.MEMORY_USED.storageKey());
            found.put(appId, new AppNow(cores == null ? null : cores.average(),
                memory == null ? null : Math.round(memory.average())));
        }
        return found;
    }

    /**
     * The read lines of servers: what each is doing as last read (its stored usage, never a read now), one line per
     * filesystem and one per app with what it used in its last kept minute, and what its machine's memory is promised
     * ({@link MachineMemory}); one store read for every server's apps.
     *
     * AIDEV-NOTE: the usage is the MACHINE's, read alike through each of its records (its Docker and its Incus one),
     * while an app is on one record: what the server itself takes is what the apps of every record leave.
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) {
                ids.add(id);
            }
        }
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return lines;
        }
        List<Row> all = Models.get(HostModel.class).find().all();
        List<Row> servers = all.stream().filter(server -> ids.contains((Integer) server.get(HostModel.ID))).toList();
        if (servers.isEmpty()) {
            return lines;
        }
        Set<Integer> recordIds = new LinkedHashSet<>();
        boolean measured = false;
        for (Row server : servers) {
            for (Row record : ServerMachines.recordsOf(server, all)) {
                recordIds.add(record.get(HostModel.ID));
                measured |= HostReadings.usageOf(record) != null;
            }
        }
        Map<Integer, List<Row>> workloads = UsageApps.workloadsOn(recordIds);
        Set<Integer> appIds = new LinkedHashSet<>();
        workloads.values().forEach(placed -> appIds.addAll(UsageApps.ownersOf(placed)));
        TrafficEvidence evidence = new TrafficEvidence();
        Map<Integer, AppNow> lastMinutes = measured ? lastMinute(appIds, evidence) : Map.of();
        Map<Integer, String> names = appIds.isEmpty() ? Map.of() : UsageApps.namesOf(appIds);
        for (Row server : servers) {
            Integer serverId = server.get(HostModel.ID);
            List<Row> records = ServerMachines.recordsOf(server, all);
            List<Row> onMachine = new ArrayList<>();
            records.forEach(record -> onMachine.addAll(
                workloads.getOrDefault((Integer) record.get(HostModel.ID), List.of())));
            List<RecordReadLines.Line> said = new ArrayList<>();
            Microcopy promised = MachineMemory.of(records, onMachine, lastMinutes).words(names);
            HostReadings.Usage usage = HostReadings.usageOf(server);
            if (usage == null) {
                if (promised != null) {
                    lines.put(String.valueOf(serverId),
                        List.of(new RecordReadLines.Line(MachineMemory.READ_LINE, access.text(promised))));
                }
                continue;
            }
            Long appsMemory = MachineMemory.appsBytes(onMachine, lastMinutes);
            List<RecordReadLines.Line> appLines = new ArrayList<>();
            for (Integer appId : UsageApps.ownersOf(workloads.getOrDefault(serverId, List.of()))) {
                AppNow last = lastMinutes.get(appId);
                if (last == null || last.memoryBytes() == null) {
                    continue;
                }
                appLines.add(new RecordReadLines.Line(APP_LINE + names.getOrDefault(appId, ""), access.text(
                    last.cores() == null ? HohenheimMicrocopy.HOHENHEIM.of("usage_read_app_memory")
                        .withArg("memory", last.memoryBytes())
                        : HohenheimMicrocopy.HOHENHEIM.of("usage_read_app")
                        .withArg("cores", UsageLevel.Unit.CORES.shown(last.cores()))
                        .withArg("memory", last.memoryBytes()))));
            }
            if (usage.processorCores() != null) {
                said.add(new RecordReadLines.Line("processor", access.text(HohenheimMicrocopy.HOHENHEIM
                    .of("usage_read_processor")
                    .withArg("cores", UsageLevel.Unit.CORES.shown(usage.processorCores()))
                    .withArg("count", usage.cores()))));
            }
            if (usage.load() != null) {
                said.add(new RecordReadLines.Line("load", access.text(HohenheimMicrocopy.HOHENHEIM
                    .of("usage_read_load").withArg("load", UsageLevel.Unit.LOAD.shown(usage.load())))));
            }
            if (appsMemory == null && evidence.warning() != null) {
                said.add(new RecordReadLines.Line("apps", access.text(evidence.warning())));
            }
            Microcopy memory = appsMemory != null && appsMemory <= usage.usedBytes()
                ? HohenheimMicrocopy.HOHENHEIM.of("usage_read_memory")
                    .withArg("apps", appsMemory).withArg("itself", usage.usedBytes() - appsMemory)
                : HohenheimMicrocopy.HOHENHEIM.of("usage_read_memory_unattributed");
            said.add(new RecordReadLines.Line("memory", access.text(memory
                .withArg("used", usage.usedBytes()).withArg("total", usage.totalBytes())
                .withArg("available", usage.availableBytes()).withArg("cache", usage.cacheBytes())
                .withArg("swap", usage.swapUsedBytes()).withArg("swap_total", usage.swapTotalBytes()))));
            if (promised != null) {
                said.add(new RecordReadLines.Line(MachineMemory.READ_LINE, access.text(promised)));
            }
            if (usage.receivedPerSecond() != null && usage.sentPerSecond() != null) {
                said.add(new RecordReadLines.Line("network", access.text(HohenheimMicrocopy.HOHENHEIM
                    .of("usage_read_network").withArg("received", usage.receivedPerSecond())
                    .withArg("sent", usage.sentPerSecond()))));
            }
            if (usage.upSince() != null) {
                said.add(new RecordReadLines.Line("running since", access.text(HohenheimMicrocopy.HOHENHEIM
                    .of("usage_read_since").withArg("since", usage.upSince()))));
            }
            if (usage.temperature() != null) {
                said.add(new RecordReadLines.Line("temperature", access.text(HohenheimMicrocopy.HOHENHEIM
                    .of("usage_read_temperature")
                    .withArg("celsius", UsageLevel.Unit.CELSIUS.shown(usage.temperature())))));
            }
            for (HostReadings.Filesystem filesystem : usage.filesystems()) {
                said.add(new RecordReadLines.Line(FILESYSTEM_LINE + filesystem.mount(), access.text(
                    HohenheimMicrocopy.HOHENHEIM.of("usage_read_filesystem").withArg("used", filesystem.usedBytes())
                        .withArg("size", filesystem.sizeBytes()))));
            }
            for (HostReadings.BtrfsFilesystem btrfs : usage.btrfs()) {
                said.add(new RecordReadLines.Line(BTRFS_LINE + btrfs.device(), access.text(btrfsWords(btrfs))));
            }
            said.addAll(appLines);
            said.add(new RecordReadLines.Line("usage measured", access.text(HohenheimMicrocopy.HOHENHEIM
                .of("usage_read_measured").withArg("at", usage.measuredAt()))));
            lines.put(String.valueOf(serverId), said);
        }
        return lines;
    }

    /** The word starting a filesystem's read line, its mount after it. */
    public static final String FILESYSTEM_LINE = "filesystem ";

    /** The word starting an app's read line, its name after it. */
    public static final String APP_LINE = "app ";

    /** The words starting a btrfs filesystem's read line, its device after them. */
    public static final String BTRFS_LINE = "btrfs filesystem ";

    /** @return where a btrfs filesystem is mounted and how what is written to it is compressed */
    private static @NonNull Microcopy btrfsWords(HostReadings.@NonNull BtrfsFilesystem btrfs) {
        Microcopy mounts = Microcopy.list(btrfs.mounts().stream().map(Microcopy::literal).toList());
        if (btrfs.compression() == null) {
            return HohenheimMicrocopy.HOHENHEIM.of("usage_read_btrfs_uncompressed").withArg("mounts", mounts);
        }
        return HohenheimMicrocopy.HOHENHEIM.of(btrfs.forced() ? "usage_read_btrfs_forced" : "usage_read_btrfs")
            .withArg("mounts", mounts).withArg("compression", Microcopy.literal(btrfs.compression()));
    }


    private static double average(@Nullable LevelTotals level) {
        return level == null ? -1 : level.average();
    }

    /** @return a level's words of one value for the tool, at its unit's precision (UsageLevel.Unit.shown) */
    public static @NonNull String value(@NonNull UsageLevel level, double value) {
        String shown = level.unit().shown(value).toString();
        return switch (level.unit()) {
            case CORES -> shown + " cores";
            case LOAD -> shown;
            case SHARE -> shown + " percent";
            case BYTES -> shown + " bytes";
            case CELSIUS -> shown + " C";
        };
    }
}
