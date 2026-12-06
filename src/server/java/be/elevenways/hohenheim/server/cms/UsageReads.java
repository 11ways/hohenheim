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
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.traffic.HohenheimTraffic;
import be.elevenways.hohenheim.server.traffic.UsageLevel;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.BlastCollection;
import be.elevenways.zenit.common.data.DataBuckets;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.OrmConstants;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.traffic.common.TrafficGranularity;
import be.elevenways.zenit.traffic.common.TrafficMeasure;
import be.elevenways.zenit.traffic.server.LevelTotals;
import be.elevenways.zenit.traffic.server.TrafficQuery;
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
                       @NonNull Map<UsageLevel, DataBuckets> appSteps) {

        /** @return whether anything was kept in the span */
        public boolean counted() {
            return !this.levels.isEmpty();
        }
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
        OperationHandlers.attach(READ_APP)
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
        Map<String, TrafficTotals> bySource = span.totalsBySource();
        Map<String, NavigableMap<Instant, TrafficTotals>> periods = span.periodsBySource();
        List<Disk> disks = new ArrayList<>();
        for (Map.Entry<String, String> disk : mounts.entrySet()) {
            TrafficTotals kept = bySource.get(disk.getKey());
            LevelTotals used = kept == null ? null : kept.level(UsageLevel.DISK_USED.storageKey());
            if (used != null) {
                disks.add(new Disk(disk.getValue(), used, kept.level(UsageLevel.DISK_SIZE.storageKey()),
                    added(periods.get(disk.getKey()))));
            }
        }
        disks.sort(Comparator.comparing(Disk::mount));
        // The disks keep other levels than the server's, so the span's totals and steps of the server's levels are
        // its own, and its bytes too: a filesystem moves none.
        TrafficTotals own = span.totals();
        List<AppUse> apps = null;
        List<AppUse> appsMemory = null;
        Map<UsageLevel, DataBuckets> appSteps = new EnumMap<>(UsageLevel.class);
        if (TOP_APPS.equals(input.top())) {
            apps = apps(serverId, query, caller, appSteps);
            appsMemory = new ArrayList<>(apps);
            appsMemory.sort(Comparator.comparing((AppUse app) -> average(app.memory())).reversed()
                .thenComparing(AppUse::name));
        }
        return new Read(query, now == null ? 0 : now.cores(), levels(own, SERVER_LEVELS), steps(span, caller), own,
            disks, apps, appsMemory, span.stepBounds(), moved(span, caller), appSteps);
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
            span.stepBounds(), moved(span, caller), Map.of());
    }

    /** @return what a filesystem's use grew by from its first kept step of the span to its last, null for one step */
    private static @Nullable Long added(@Nullable NavigableMap<Instant, TrafficTotals> steps) {
        if (steps == null || steps.size() < 2) {
            return null;
        }
        LevelTotals first = steps.firstEntry().getValue().level(UsageLevel.DISK_USED.storageKey());
        LevelTotals last = steps.lastEntry().getValue().level(UsageLevel.DISK_USED.storageKey());
        return first == null || last == null ? null : Math.round(last.average() - first.average());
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
    private static @NonNull List<AppUse> apps(int serverId, @NonNull TrafficQuery span, @Nullable AccessContext caller,
                                              @NonNull Map<UsageLevel, DataBuckets> steps) {
        Set<Integer> appIds = appsOn(List.of(serverId)).getOrDefault(serverId, Set.of());
        if (appIds.isEmpty()) {
            return new ArrayList<>();
        }
        Map<Integer, String> names = namesOf(appIds);
        Map<String, String> bySourceName = new HashMap<>();
        for (Integer appId : appIds) {
            bySourceName.put(HohenheimTraffic.appSource(appId), names.getOrDefault(appId, ""));
        }
        TrafficReader.Collected read = TrafficReads.opened(HohenheimTraffic.Counted.APPS).reader()
            .collected(new TrafficQuery(sourcesOf(appIds), span.from(), span.to(), span.granularity()), false)
            .naming(bySourceName::get);
        Map<String, TrafficTotals> bySource = read.totalsBySource();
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

    /**
     * @return per server, the apps whose workloads run on it: each workload counted under its owner, as the minute
     *     sampler keeps an app's levels (ApplicationReleases.linkOwnerOf)
     */
    private static @NonNull Map<Integer, Set<Integer>> appsOn(@NonNull Collection<Integer> serverIds) {
        Map<Integer, Set<Integer>> apps = new HashMap<>();
        for (List<Integer> chunk : BlastCollection.batches(List.copyOf(serverIds), OrmConstants.KEY_CHUNK)) {
            for (Row instance : Models.get(InstanceModel.class).find().where(InstanceModel.HOST_ID.in(chunk)).all()) {
                apps.computeIfAbsent(instance.get(InstanceModel.HOST_ID), unused -> new LinkedHashSet<>())
                    .add(ApplicationReleases.linkOwnerOf(instance));
            }
        }
        return apps;
    }

    private static @NonNull Set<String> sourcesOf(@NonNull Collection<Integer> appIds) {
        Set<String> sources = new LinkedHashSet<>();
        for (Integer appId : appIds) {
            sources.add(HohenheimTraffic.appSource(appId));
        }
        return sources;
    }

    /** @return each app's name, a person's words */
    private static @NonNull Map<Integer, String> namesOf(@NonNull Collection<Integer> appIds) {
        Map<Integer, String> names = new HashMap<>();
        for (List<Integer> chunk : BlastCollection.batches(List.copyOf(appIds), OrmConstants.KEY_CHUNK)) {
            for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(chunk)).all()) {
                names.put(app.get(InstanceModel.ID), Objects.requireNonNullElse(app.get(InstanceModel.NAME), ""));
            }
        }
        return names;
    }

    /** @return each of the levels the totals hold, in the given order */
    private static @NonNull Map<UsageLevel, LevelTotals> levels(@Nullable TrafficTotals totals,
                                                                @NonNull List<UsageLevel> order) {
        Map<UsageLevel, LevelTotals> levels = new EnumMap<>(UsageLevel.class);
        for (UsageLevel level : order) {
            LevelTotals kept = totals == null ? null : totals.level(level.storageKey());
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

    /**
     * The span the read lines take the apps' last readings from: the sweep's minute and the one before. A server's
     * stored reading older than this is no reading now: its page shows none rather than an old figure as now.
     */
    static final Duration LAST_READ = Duration.ofMinutes(3);

    /**
     * What an app used in its last kept minute.
     *
     * @param cores       its cores busy, null when its driver reads it no processor
     * @param memoryBytes its memory in use, null when it was not read
     */
    public record AppNow(@Nullable Double cores, @Nullable Long memoryBytes) {
    }

    /**
     * What each app used in its last kept minute (the sweep's minute or the one before), one store read for all of
     * them, never a read of a server or a runtime: a list's figures now per row.
     *
     * @return by app id; an app not read in those minutes is absent
     */
    public static @NonNull Map<Integer, AppNow> lastMinute(@NonNull Collection<Integer> appIds) {
        if (appIds.isEmpty()) {
            return Map.of();
        }
        Instant now = Now.instant();
        Map<String, NavigableMap<Instant, TrafficTotals>> minutes = TrafficReads.opened(HohenheimTraffic.Counted.APPS)
            .reader().collected(new TrafficQuery(sourcesOf(appIds), now.minus(LAST_READ), now,
                TrafficGranularity.MINUTE), false).periodsBySource();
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
     * filesystem and one per app with what it used in its last kept minute; one store read for every server's apps.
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
        Map<Integer, HostReadings.Usage> usages = new LinkedHashMap<>();
        for (Row server : Models.get(HostModel.class).find().where(HostModel.ID.in(ids)).all()) {
            HostReadings.Usage usage = HostReadings.usageOf(server);
            if (usage != null) {
                usages.put(server.get(HostModel.ID), usage);
            }
        }
        if (usages.isEmpty()) {
            return lines;
        }
        Map<Integer, Set<Integer>> appsByServer = appsOn(usages.keySet());
        Set<Integer> appIds = new LinkedHashSet<>();
        appsByServer.values().forEach(appIds::addAll);
        Map<Integer, AppNow> lastMinutes = lastMinute(appIds);
        Map<Integer, String> names = appIds.isEmpty() ? Map.of() : namesOf(appIds);
        for (Map.Entry<Integer, HostReadings.Usage> entry : usages.entrySet()) {
            HostReadings.Usage usage = entry.getValue();
            List<RecordReadLines.Line> said = new ArrayList<>();
            long appsMemory = 0;
            List<RecordReadLines.Line> appLines = new ArrayList<>();
            for (Integer appId : appsByServer.getOrDefault(entry.getKey(), Set.of())) {
                AppNow last = lastMinutes.get(appId);
                if (last == null || last.memoryBytes() == null) {
                    continue;
                }
                appsMemory += last.memoryBytes();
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
            said.add(new RecordReadLines.Line("memory", access.text(HohenheimMicrocopy.HOHENHEIM
                .of("usage_read_memory").withArg("used", usage.usedBytes()).withArg("total", usage.totalBytes())
                .withArg("apps", appsMemory).withArg("itself", Math.max(0, usage.usedBytes() - appsMemory))
                .withArg("available", usage.availableBytes()).withArg("cache", usage.cacheBytes())
                .withArg("swap", usage.swapUsedBytes()).withArg("swap_total", usage.swapTotalBytes()))));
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
            said.addAll(appLines);
            said.add(new RecordReadLines.Line("usage measured", access.text(HohenheimMicrocopy.HOHENHEIM
                .of("usage_read_measured").withArg("at", usage.measuredAt()))));
            lines.put(String.valueOf(entry.getKey()), said);
        }
        return lines;
    }

    /** The word starting a filesystem's read line, its mount after it. */
    public static final String FILESYSTEM_LINE = "filesystem ";

    /** The word starting an app's read line, its name after it. */
    public static final String APP_LINE = "app ";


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
