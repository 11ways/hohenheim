package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimStatsFunctions;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.host.DiskFill;
import be.elevenways.hohenheim.server.host.HostDisk;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.instance.CopiesRoom;
import be.elevenways.hohenheim.server.instance.InstanceResize;
import be.elevenways.hohenheim.server.instance.InstanceStats;
import be.elevenways.hohenheim.server.instance.VmKind;
import be.elevenways.hohenheim.server.traffic.HohenheimTraffic;
import be.elevenways.hohenheim.server.traffic.UsageLevel;
import be.elevenways.hohenheim.server.traffic.UsageTrouble;
import be.elevenways.hohenheim.traffic.UsageView;
import be.elevenways.plumage.chart.ChartPoint;
import be.elevenways.plumage.chart.ChartSeries;
import be.elevenways.plumage.chart.ChartType;
import be.elevenways.plumage.chart.ChartValueKind;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteShare;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.data.DataBucket;
import be.elevenways.zenit.common.data.DataBuckets;
import be.elevenways.zenit.common.data.DataSeries;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.routing.BoundEndpoint;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.BadgeVariant;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.traffic.common.TrafficWindow;
import be.elevenways.zenit.traffic.server.TrafficReader;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.IntFunction;

/**
 * The one builder of what a server or an app is doing ({@link UsageView}, board FO158): the span its address asks,
 * read through the operation its tool also runs (UsageReads), and the figures now as last read.
 *
 * AIDEV-NOTE: a server's processor and memory graphs are stacked per app: each app in the order it used most over the
 * span, in the colour its identity always paints with (ColorHue.forIdentity of its source key), then the server itself
 * on top as what its own level holds beyond the apps' sum (never below zero); pl-chart folds the apps past what it
 * tells apart into one Other. A bar is its step's
 * average; the processor's highest moment is the span's highest single reading, a link to its step one finer. A
 * server's figures now are its stored reading while it is younger than UsageReads.LAST_READ: an older one is no
 * reading now, and the element then waits for its live link. A bar's step opens one finer through pl-chart's
 * pointselect, by the address handed for its label.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
final class UsageScreens {

    /** The key of the series of what the server itself holds beyond its apps. */
    static final String ITSELF = "itself";
    static final String UNATTRIBUTED = "unattributed";

    /** A waiting share from which its line warns: a tenth of the last minute. */
    private static final double WAITING_WATCH = 0.10;

    private UsageScreens() {
    }

    /**
     * A server's part.
     *
     * @param base the server's page without a period, which the switch, Previous, Next and a bar's step extend
     */
    static @NonNull UsageView server(@NonNull Row server, @NonNull AccessContext viewer,
                                     @NonNull BoundEndpoint<?> base, TrafficScreens.@NonNull Asked asked) {
        UsageReads.Read read = invoke(UsageReads.READ_SERVER, viewer, server,
            new UsageReads.ReadInput(asked.window().storageKey(), asked.until(), UsageReads.TOP_APPS));
        HostReadings.Usage usage = HostReadings.freshUsageOf(server);
        int cores = usage != null ? usage.cores() : read.cores();
        double base100 = Math.max(1, cores);
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        UsageView.Now now = usage == null ? UsageView.Now.NONE : new UsageView.Now(
            HostReadings.shareOf(usage.processorCores(), cores), false, usage.usedBytes(), usage.totalBytes(),
            usage.receivedPerSecond(), usage.sentPerSecond());
        Long total = usage != null ? Long.valueOf(usage.totalBytes()) : null;
        Map<String, String> opens = opens(base, asked, read);
        List<UsageReads.AppUse> byProcessor = read.apps() == null ? List.of() : read.apps();
        List<UsageReads.AppUse> byMemory = read.appsMemory() == null ? List.of() : read.appsMemory();
        UsageView.Graph processor = graph("processor", HohenheimMicrocopy.USAGE.of("processor_title"), ChartType.BAR, true,
            ChartValueKind.PERCENT, 100d, stacked(read, UsageLevel.PROCESSOR, byProcessor, name, 100 / base100),
            opens, read.warning());
        UsageView.Graph memory = graph("memory", HohenheimMicrocopy.USAGE.of("memory_title"), ChartType.BAR, true,
            ChartValueKind.BYTES, total == null ? null : total.doubleValue(),
            stacked(read, UsageLevel.MEMORY_USED, byMemory, name, 1), opens, read.warning());
        List<UsageView.Fact> processorFacts = new ArrayList<>();
        if (usage != null && usage.temperature() != null) {
            processorFacts.add(new UsageView.Fact("temperature", HohenheimMicrocopy.USAGE.of("temperature"),
                HohenheimMicrocopy.USAGE.of("degrees").withArg("celsius", Math.round(usage.temperature())), null,
                false));
        }
        UsageView.Fact highest = highest(read, base, asked, 100 / base100);
        if (highest != null) {
            processorFacts.add(highest);
        }
        if (usage != null) {
            waiting(processorFacts, "waiting_disk", usage.waitingDisk());
            waiting(processorFacts, "waiting_memory", usage.waitingMemory());
        }
        List<UsageView.Fact> memoryFacts = new ArrayList<>();
        Microcopy memoryNote = null;
        if (usage != null) {
            if (usage.swapTotalBytes() > 0) {
                memoryFacts.add(new UsageView.Fact("swap", HohenheimMicrocopy.USAGE.of("swap"),
                    HohenheimMicrocopy.USAGE.of("swap_used")
                        .withArg("share", new ByteShare(usage.swapUsedBytes(), usage.swapTotalBytes())), null,
                    usage.swapUsedBytes() * 2 >= usage.swapTotalBytes()));
            }
            memoryNote = HohenheimMicrocopy.USAGE.of("cache_in_free").withArg("cache", usage.cacheBytes());
        }
        if (read.warning() != null) memoryNote = read.warning();
        return new UsageView(String.valueOf((Object) server.get(HostModel.ID)), true, HostReadings.measurable(server),
            TrafficScreens.choice(base, asked, read.query()), now, cores > 0 ? Double.valueOf(cores) : null, null,
            processor, memory,
            network(read, opens), processorFacts, memoryFacts, memoryNote,
            HohenheimMicrocopy.USAGE.of("disks_lead").withArg("span", asked.window().storageKey()),
            disks(server, usage, read), DiskFill.HIGH.fromPercent(), DiskFill.CRITICAL.fromPercent(),
            !UsageTrouble.of(server, UsageTrouble.Rule.MEMORY).isEmpty());
    }

    /**
     * An app's part, read from the apps' store: its own processor of its own cores, its memory of its limit.
     *
     * @param app     the app's record, a linked server's kept one included
     * @param subject the app's live link subject: its id, or a linked server's app's key among every server's
     * @param base    the app's Stats tab without a period
     */
    static @NonNull UsageView app(@NonNull Row app, @NonNull String subject, boolean held,
                                  @NonNull AccessContext viewer, @NonNull BoundEndpoint<?> base,
                                  TrafficScreens.@NonNull Asked asked) {
        // An application runs nothing itself: its samples and limits are its serving release's container's. A linked
        // server's app is its kept record: its kept figures are that server's, never read here.
        Row runtime = AppRuntimes.of(app);
        UsageReads.Read read = held ? null : invoke(UsageReads.READ_APP, viewer, app,
            new UsageReads.AppReadInput(asked.window().storageKey(), asked.until()));
        ResourceLimits limits = ResourceLimits.fromSettings(InstanceResize.settingsOf(runtime));
        Double cpus = limits.cpus() != null && limits.cpus() > 0 ? limits.cpus() : null;
        Long memoryLimit = limits.memoryMb() != null && limits.memoryMb() > 0
            ? limits.memoryMb() * 1024L * 1024L : null;
        List<InstanceStats.Sample> history = held ? List.of() : InstanceStats.history(runtime.get(InstanceModel.ID));
        UsageView.Now now = UsageView.Now.NONE;
        Object previous = null;
        for (InstanceStats.Sample sample : history) {
            Map<String, Object> wire = sample.toMap();
            now = HohenheimStatsFunctions.now(previous, wire, now, cpus, false);
            previous = wire;
        }
        if (now.memoryTotal() == null && memoryLimit != null) {
            now = new UsageView.Now(now.processor(), now.processorUnreported(), now.memoryUsed(), memoryLimit,
                now.received(), now.sent());
        }
        boolean vm = VmKind.ID.toString().equals(runtime.get(InstanceModel.KIND));
        double share = 100 / (cpus != null ? cpus : 1d);
        Map<String, String> opens = read == null ? Map.of() : opens(base, asked, read);
        Microcopy name = Microcopy.literal(String.valueOf((Object) app.get(InstanceModel.NAME)));
        UsageView.Graph processor = graph("processor", HohenheimMicrocopy.USAGE.of("processor_title"), ChartType.BAR, false,
            ChartValueKind.PERCENT, cpus != null ? 100d : null,
            read == null ? List.of() : own(read, UsageLevel.PROCESSOR, name, share), opens,
            read == null ? null : read.warning());
        UsageView.Graph memory = graph("memory", HohenheimMicrocopy.USAGE.of("memory_title"), ChartType.BAR, false,
            ChartValueKind.BYTES, memoryLimit == null ? null : memoryLimit.doubleValue(),
            read == null ? List.of() : own(read, UsageLevel.MEMORY_USED, name, 1), opens,
            read == null ? null : read.warning());
        // A runtime that reads it no processor (a virtual machine whose guest agent does not answer) says so in words:
        // a graph that never fills reads as an idle app.
        boolean noProcessor = read != null && read.counted() && !read.levels().containsKey(UsageLevel.PROCESSOR);
        List<UsageView.Fact> processorFacts = new ArrayList<>();
        if (read != null) {
            UsageView.Fact highest = highest(read, base, asked, share);
            if (highest != null && !noProcessor) {
                processorFacts.add(highest);
            }
        }
        return new UsageView(subject, false, isRunning(runtime),
            TrafficScreens.choice(base, asked, read != null ? read.query()
                : TrafficReads.query(Set.of(), asked.window().storageKey(), asked.until())),
            now, cpus, noProcessor ? HohenheimMicrocopy.INSTANCE_STATS.of("cpu_unreported") : null, processor,
            memory, read == null ? graph("network", HohenheimMicrocopy.USAGE.of("network_title"), ChartType.LINE, false,
                ChartValueKind.BYTES_PER_SECOND, null, List.of(), Map.of(), null) : network(read, opens),
            processorFacts, List.of(),
            // Incus counts a virtual machine's own disk cache as memory in use: its guest keeps it, the host cannot
            // tell it apart, so a VM reads fuller than a container doing the same work.
            read != null && read.warning() != null ? read.warning() :
            vm ? HohenheimMicrocopy.USAGE.of("vm_cache_counted") : held ? HohenheimMicrocopy.USAGE.of("kept_there")
                : null,
            null, List.of(), DiskFill.HIGH.fromPercent(), DiskFill.CRITICAL.fromPercent(), false);
    }

    /** @return the running since words of a server read lately, null for one not read lately or never booted-read */
    static @Nullable Microcopy runningSince(@NonNull Row server) {
        HostReadings.Usage usage = HostReadings.freshUsageOf(server);
        if (usage == null || usage.upSince() == null) {
            return null;
        }
        return HohenheimMicrocopy.USAGE.of("running_since").withArg("since", usage.upSince())
            .withArg("days", Duration.between(usage.upSince(), Now.instant()).toDays());
    }

    private static boolean isRunning(@NonNull Row runtime) {
        String status = runtime.get(InstanceModel.STATUS);
        return InstanceModel.STATUS_RUNNING.equals(status) || InstanceModel.STATUS_STARTING.equals(status);
    }

    private static <S, I> UsageReads.@NonNull Read invoke(@NonNull Operation<S, I, UsageReads.Read> read,
                                                         @NonNull AccessContext viewer, @NonNull S subject,
                                                         @NonNull I input) {
        return OperationPipeline.invoke(OperationRequest.of(read, CmsPlacementSurface.ADMIN_ACTION).caller(viewer)
            .preset(input).subjects(List.of(subject))).value();
    }

    private static UsageView.@NonNull Graph graph(@NonNull String key, @NonNull Microcopy label, @NonNull ChartType type,
                                                  boolean stacked, @NonNull ChartValueKind kind, @Nullable Double yMax,
                                                  @NonNull List<ChartSeries> series,
                                                  @NonNull Map<String, String> opens, @Nullable Microcopy warning) {
        boolean kept = false;
        for (ChartSeries each : series) {
            for (ChartPoint point : each.points()) {
                kept |= point.y() != null;
            }
        }
        return new UsageView.Graph(key, label, type, stacked, kind, yMax, series, opens,
            kept ? null : warning != null ? warning : HohenheimMicrocopy.USAGE.of("nothing_kept"));
    }

    /**
     * A server's level stacked per app, every app in {@code ranked} order and the rest after them, then the server
     * itself when all apps were measured or the unattributed remainder otherwise.
     *
     * AIDEV-NOTE: the server itself is pinned (ChartSeries.asPinned), so pl-chart's own fold never folds it into the
     * apps however many there are; the apps past what a chart tells apart are pl-chart's to fold, never this screen's
     * (plumage-components: never cut or fold series in a consumer).
     *
     * @param scale what one unit of the level is in the graph's values (a core as a percentage of all, a byte as one)
     */
    private static @NonNull List<ChartSeries> stacked(UsageReads.@NonNull Read read, @NonNull UsageLevel level,
                                                      @NonNull List<UsageReads.AppUse> ranked,
                                                      @NonNull String serverName, double scale) {
        DataBuckets own = read.steps().get(level);
        DataSeries average = UsageReads.seriesOf(own, TrafficReader.AVERAGE_SERIES);
        if (average == null) {
            return List.of();
        }
        int steps = average.buckets().size();
        DataBuckets byApp = read.appSteps().get(level);
        Map<String, DataSeries> appSeries = new LinkedHashMap<>();
        if (byApp != null) {
            for (DataSeries each : byApp.series()) {
                appSeries.put(each.key(), each);
            }
        }
        Set<String> order = new LinkedHashSet<>();
        for (UsageReads.AppUse app : ranked) {
            order.add(HohenheimTraffic.appSource(app.appId()));
        }
        order.addAll(appSeries.keySet());
        List<ChartSeries> series = new ArrayList<>();
        for (String source : order) {
            DataSeries each = appSeries.get(source);
            if (each != null) {
                ColorHue hue = ColorHue.forIdentity(source);
                series.add(drawn(source, Microcopy.literal(Objects.requireNonNullElse(each.label(), source)), each,
                    scale).withColorSet(hue == null ? null : hue.token()));
            }
        }
        List<ChartPoint> itself = new ArrayList<>(steps);
        List<ChartPoint> unattributed = new ArrayList<>(steps);
        boolean incomplete = false;
        for (int i = 0; i < steps; i++) {
            DataBucket bucket = average.buckets().get(i);
            Double total = bucket.value() == null ? null : bucket.value() * scale;
            boolean known = series.size() == read.expectedApps();
            double sum = 0;
            for (ChartSeries app : series) {
                Double value = app.points().get(i).y();
                if (value == null) known = false;
                else sum += value;
            }
            // Samples taken at different times can disagree. Never draw more than the measured server.
            if (total != null && sum > total) {
                for (ChartSeries app : series) app.points().set(i, new ChartPoint(app.points().get(i).x(), null));
                known = false;
                sum = 0;
            }
            Double remainder = total == null ? null : total - sum;
            itself.add(new ChartPoint(bucket.label(), known ? remainder : null));
            unattributed.add(new ChartPoint(bucket.label(), known ? null : remainder));
            incomplete |= !known && total != null;
        }
        series.add(new ChartSeries(ITSELF, HohenheimMicrocopy.USAGE.of("itself").withArg("name", serverName), itself)
            .asPinned().withColorSet(BadgeVariant.OUTLINE.token()));
        if (incomplete) {
            series.add(new ChartSeries(UNATTRIBUTED, HohenheimMicrocopy.USAGE.of(UNATTRIBUTED),
                unattributed).asPinned());
        }
        return series;
    }

    /** @return an app's own level as one series */
    private static @NonNull List<ChartSeries> own(UsageReads.@NonNull Read read, @NonNull UsageLevel level,
                                                  @NonNull Microcopy name, double scale) {
        DataBuckets own = read.steps().get(level);
        DataSeries average = UsageReads.seriesOf(own, TrafficReader.AVERAGE_SERIES);
        return average == null ? List.of()
            : List.of(drawn(level.storageKey(), name, average, scale));
    }

    /** @return a read series as a chart's, scaled */
    private static @NonNull ChartSeries drawn(@NonNull String key, @NonNull Microcopy label, @NonNull DataSeries read,
                                              double scale) {
        List<ChartPoint> points = new ArrayList<>(read.buckets().size());
        for (int i = 0; i < read.buckets().size(); i++) {
            DataBucket bucket = read.buckets().get(i);
            Double value = bucket.value() == null ? null : bucket.value() * scale;
            points.add(new ChartPoint(bucket.label(), value));
        }
        return new ChartSeries(key, label, points);
    }

    /**
     * AIDEV-NOTE: a missing transfer is a gap even when the baseline kept a memory reading; the store distinguishes
     * this from counters that measured zero. A step's bytes are its whole period's, so its rate is over the part of
     * the period that has passed, in
     * milliseconds: the whole period, or up to now for the one in progress.
     *
     * @return the bytes received and sent as a rate a second per step, the way the figures now say them
     */
    private static UsageView.@NonNull Graph network(UsageReads.@NonNull Read read,
                                                   @NonNull Map<String, String> opens) {
        List<Instant> bounds = read.bounds();
        Instant now = Now.instant();
        List<ChartSeries> series = new ArrayList<>();
        for (DataSeries each : read.moved().series()) {
            boolean in = "bytes_received".equals(each.key());
            List<ChartPoint> points = new ArrayList<>(each.buckets().size());
            for (int i = 0; i < each.buckets().size(); i++) {
                DataBucket bucket = each.buckets().get(i);
                long passed = i + 1 < bounds.size() ? Duration.between(bounds.get(i),
                    bounds.get(i + 1).isAfter(now) ? now : bounds.get(i + 1)).toMillis() : 0;
                points.add(new ChartPoint(bucket.label(), bucket.value() == null || passed <= 0 ? null
                    : bucket.value() * 1000 / passed));
            }
            series.add(new ChartSeries(each.key(), HohenheimMicrocopy.USAGE.of(in ? "in" : "out"), points)
                .withColorSet((in ? BadgeVariant.PRIMARY : BadgeVariant.SECONDARY).token()));
        }
        return graph("network", HohenheimMicrocopy.USAGE.of("network_title"), ChartType.LINE, false,
            ChartValueKind.BYTES_PER_SECOND, null, series, opens, read.network().coverage().warning());
    }

    /** @return the span's highest processor reading as a link to its step one finer, null when none was kept */
    private static UsageView.@Nullable Fact highest(UsageReads.@NonNull Read read, @NonNull BoundEndpoint<?> base,
                                                   TrafficScreens.@NonNull Asked asked, double scale) {
        UsageReads.Peak peak = read.processorPeak();
        if (peak == null) return null;
        Percent share = Percent.of(Math.round(peak.value() * scale));
        String href = finer(base, asked, read, peak.index());
        return new UsageView.Fact("highest", HohenheimMicrocopy.USAGE.of("highest"), HohenheimMicrocopy.USAGE
            .of(href == null ? "highest_at" : "highest_in").withArg("share", share).withArg("step", peak.step().label()),
            href, false);
    }

    /** Adds a waiting line while some work stood waiting in the last minute. */
    private static void waiting(@NonNull List<UsageView.Fact> facts, @NonNull String key, @Nullable Double share) {
        if (share == null || Math.round(share * 100) < 1) {
            return;
        }
        facts.add(new UsageView.Fact(key, HohenheimMicrocopy.USAGE.of(key), HohenheimMicrocopy.USAGE
            .of("waiting_share").withArg("share", Percent.of(Math.round(share * 100))), null,
            share >= WAITING_WATCH));
    }

    /** @return each step's label to the address that opens it one step finer; empty for a span of minutes */
    private static @NonNull Map<String, String> opens(@NonNull BoundEndpoint<?> base,
                                                      TrafficScreens.@NonNull Asked asked,
                                                      UsageReads.@NonNull Read read) {
        Map<String, String> opens = new HashMap<>();
        DataBuckets steps = read.steps().get(UsageLevel.PROCESSOR);
        DataSeries labels = steps == null || steps.series().isEmpty() ? null : steps.series().getFirst();
        if (labels == null) {
            return opens;
        }
        for (int i = 0; i < labels.buckets().size(); i++) {
            String href = finer(base, asked, read, i);
            if (href != null) {
                opens.put(labels.buckets().get(i).label(), href);
            }
        }
        return opens;
    }

    /** @return the address of step {@code index} one step finer (an hour as its minutes), null for a minute */
    private static @Nullable String finer(@NonNull BoundEndpoint<?> base, TrafficScreens.@NonNull Asked asked,
                                          UsageReads.@NonNull Read read, int index) {
        TrafficWindow finer = switch (asked.window().step()) {
            case MINUTE -> null;
            case HOUR -> TrafficWindow.HOUR;
            case DAY -> TrafficWindow.DAY;
        };
        List<Instant> bounds = read.bounds();
        if (finer == null || index + 1 >= bounds.size()) {
            return null;
        }
        Instant end = bounds.get(index + 1);
        return TrafficScreens.spanAt(base, finer, end.isBefore(Now.instant()) ? end : null).toUrl();
    }

    /**
     * AIDEV-NOTE: a server whose filesystems were not read (one HostReadings cannot measure) still shows the disk its
     * runtime reports (HostDisk, the Servers list's disk), as the one row of the card: the bar it replaced said that.
     *
     * @return a server's filesystems that matter as read now, each with what the span added
     */
    private static @NonNull List<UsageView.Disk> disks(@NonNull Row server, HostReadings.@Nullable Usage usage,
                                                       UsageReads.@NonNull Read read) {
        Map<String, Long> added = new HashMap<>();
        for (UsageReads.Disk kept : read.disks()) {
            if (kept.added() != null) {
                added.put(kept.mount(), kept.added());
            }
        }
        // What copies from before releases hold of a storage area, beside how full it is: they go unseen otherwise.
        Map<String, Microcopy> copies = CopiesRoom.onServer(server);
        List<UsageView.Disk> disks = disks(server, usage, added, null);
        return copies.isEmpty() ? disks : disks.stream().map(disk -> {
            // An area that is no mount point of its own lies on the filesystem mounted nearest above it.
            List<Microcopy> here = copies.entrySet().stream().filter(area -> disk.key().equals(disks.stream()
                .map(UsageView.Disk::key).filter(mount -> area.getKey().equals(mount) || mount.equals("/")
                    || area.getKey().startsWith(mount + "/")).max(Comparator.comparing(String::length)).orElse(null)))
                .map(Map.Entry::getValue).toList();
            return new UsageView.Disk(disk.key(), disk.name(), disk.shown(), disk.percent(), disk.added(), disk.tone(),
                here.isEmpty() ? null : Microcopy.sentences(here));
        }).toList();
    }

    /**
     * @param added   what a span added to each mount, none for a reading of now alone (the server's own screen)
     * @param unnamed the name of the n-th filesystem no storage area names, counted from 1; null to name it by its
     *                mount point, as the Disks card does
     * @return a server's filesystems that matter as read now, as its page's Disks card draws them
     */
    static @NonNull List<UsageView.Disk> disks(@NonNull Row server, HostReadings.@Nullable Usage usage,
                                               @NonNull Map<String, Long> added,
                                               @Nullable IntFunction<Microcopy> unnamed) {
        List<UsageView.Disk> disks = new ArrayList<>();
        if (usage == null || usage.filesystems().isEmpty()) {
            HostDisk.Reading stored = HostDisk.storedOf(server);
            if (stored != null && stored.fresh()) {
                disks.add(disk("disk", HohenheimMicrocopy.SERVER_OVERVIEW.of("disk_capacity"),
                    stored.space().usedBytes(), stored.space().totalBytes(), null));
            }
            return disks;
        }
        Map<String, Microcopy> names = UsageTrouble.diskNames(server);
        int unnamedCount = 0;
        for (HostReadings.Filesystem filesystem : usage.filesystems()) {
            Microcopy name = names.get(filesystem.mount());
            if (name == null) {
                name = unnamed == null ? UsageTrouble.diskName(names, filesystem.mount())
                    : unnamed.apply(++unnamedCount);
            }
            disks.add(disk(filesystem.mount(), name, filesystem.usedBytes(), filesystem.sizeBytes(),
                added.get(filesystem.mount())));
        }
        return disks;
    }

    /** @return one disk as the card draws it: how full, in the tone its fill calls for, and what the span added */
    private static UsageView.@NonNull Disk disk(@NonNull String key, @NonNull Microcopy name, long used, long size,
                                                @Nullable Long grew) {
        return new UsageView.Disk(key, name, HohenheimMicrocopy.USAGE.of("disk_shown")
            .withArg("share", new ByteShare(used, size)),
            DiskFill.meterPercent(used, size),
            grew == null ? null : grew == 0 ? HohenheimMicrocopy.USAGE.of("disk_no_change")
                : HohenheimMicrocopy.USAGE.of(grew > 0 ? "disk_grew" : "disk_shrank").withArg("bytes", Math.abs(grew)),
            switch (DiskFill.of(used, size)) {
                case ROOMY -> null;
                case HIGH -> BadgeVariant.WARNING.token();
                case CRITICAL -> BadgeVariant.DESTRUCTIVE.token();
            }, null);
    }
}
