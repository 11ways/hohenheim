package be.elevenways.hohenheim;

import be.elevenways.hawkeye.common.BrowserFunctions;
import be.elevenways.hawkeye.common.annotation.Arg;
import be.elevenways.hawkeye.common.annotation.ClientCopy;
import be.elevenways.hawkeye.common.annotation.HawkeyeFunction;
import be.elevenways.hawkeye.common.copy.CarriedCopy;
import be.elevenways.hawkeye.common.copy.CopySet;
import be.elevenways.hawkeye.common.customelement.CustomElement;
import be.elevenways.hawkeye.common.lambda.LambdaReference1;
import be.elevenways.hawkeye.common.render.RenderContext;
import be.elevenways.hohenheim.traffic.UsageView;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.CounterRate;
import be.elevenways.protoblast.common.util.BlastCollection;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.zenit.common.channel.ChannelLinks;
import be.elevenways.zenit.widget.common.data.UsageData;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Template bridge to the live stats channels (namespace {@code InstanceStats}): open a live link for one app or one
 * server, and fold arriving samples into the figures a page says now.
 *
 * AIDEV-NOTE: every method is a no-op on the server -- the link belongs to the MOUNTED
 * element, never to a render expression: zenit's {@link ChannelLinks} link, released by the
 * element's own disconnect, so there is no close to call. The previous shape subscribed inside
 * a {@code returnsReference} template function; hydration revives values without re-running
 * {@code {% let %}} calls, so after a hard load the subscription simply never existed.
 */
public final class HohenheimStatsFunctions {

    /** The samples the hub keeps per app or server ({@code InstanceStats.HISTORY}): a new link's replay. */
    public static final int WINDOW = 60;

    /** Wire key of a sample's timestamp (epoch millis). */
    public static final String AT_KEY = "at";

    /** Wire key of a sample's memory cap in bytes (0 when the runtime reports none). */
    public static final String MEMORY_LIMIT_KEY = "memory_limit";

    /** Wire key a sample carries, true, when the runtime gives the workload no CPU reading at all. */
    public static final String CPU_UNREPORTED_KEY = "cpu_unreported";

    /** Wire key of the CPUs the daemon reports online for the workload, what a CPU figure is a share of (100 each). */
    public static final String CORES_KEY = "cores";

    /** Wire key a frame carries, true, when the figures stopped being read: what was sent before is no longer now. */
    public static final String UNREAD_KEY = "unread";

    private HohenheimStatsFunctions() {
    }

    /**
     * The metric vocabulary: the wire key each sample carries and the divisor that turns
     * the raw value into what the chart plots (percent, MiB, KiB). ONE home -- the server's
     * {@code Sample.toMap}, the page's seed derivation and the browser's fold all read it,
     * so the seeded half of a series can never be scaled differently from the live half.
     */
    public enum Metric {

        CPU("cpu", 1d, false),
        MEMORY("memory", 1048576d, false),
        RX("rx", 1024d, true),
        TX("tx", 1024d, true);

        private final @NonNull String key;
        private final double divisor;
        private final boolean cumulative;

        Metric(@NonNull String key, double divisor, boolean cumulative) {
            this.key = key;
            this.divisor = divisor;
            this.cumulative = cumulative;
        }

        public @NonNull String key() {
            return this.key;
        }

        /** Whether the wire value is a running total, plotted as its rate per second. */
        public boolean cumulative() {
            return this.cumulative;
        }

        /** The raw wire value scaled to plot units. */
        public double scaled(double raw) {
            return raw / this.divisor;
        }

        static @Nullable Metric byKey(@Nullable String key) {
            return BlastCollection.first(values(), metric -> metric.key.equals(key));
        }
    }

    /**
     * Opens the live stats link for an app or a server and routes every arriving sample to {@code onSample}, for as
     * long as {@code owner} is connected; opening again replaces the link, never stacks one.
     *
     * AIDEV-NOTE: an app's subject is its id (a number or its text) for this server's own, and a linked server's
     * app's key among every server's, which the channel serves relayed from that server (RelayedChannels); a server's
     * is its id on the server's own channel.
     */
    @HawkeyeFunction(
        name = "connect",
        namespace = "InstanceStats",
        description = "Open the live stats channel for an app or a server",
        returnType = Void.class,
        returnsReference = false,
        arguments = {
            @Arg(name = "owner", required = true, type = CustomElement.class, expectsReference = false,
                 description = "The element that owns the link"),
            @Arg(name = "subject", required = true, type = Object.class, expectsReference = false,
                 description = "What to watch: an app's id or a linked server's app's key, or a server's id"),
            @Arg(name = "onSample", required = true, type = LambdaReference1.class, expectsReference = false,
                 description = "Called with every sample map that arrives"),
            @Arg(name = "server", required = false, type = Boolean.class, expectsReference = false,
                 description = "Whether the subject is a server")
        }
    )
    public static void connect(RenderContext context,
                               @Nullable CustomElement owner,
                               @Nullable Object subject,
                               @Nullable LambdaReference1<Object, ?> onSample,
                               @Nullable Boolean server) {

        if (!Blast.IS_TEAVM || owner == null || subject == null || onSample == null) {
            return;
        }
        ChannelLinks.openWhileConnected(owner, Boolean.TRUE.equals(server) ? HohenheimChannels.SERVER_STATS
                : HohenheimChannels.INSTANCE_STATS, subject, sample -> onSample.invoke(context, sample));
    }

    /**
     * Whether an arriving sample was read after the one an element already holds: the hub hands every new link the
     * readings it holds, which a page seeded from those same readings must not fold a second time.
     *
     * @return true when nothing is held yet, or the sample's moment is later than the held one's
     */
    @HawkeyeFunction(
        name = "newer",
        namespace = "InstanceStats",
        description = "Whether a sample was read after the held one",
        returnType = Boolean.class,
        returnsReference = false,
        arguments = {
            @Arg(name = "sample", required = true, type = Map.class, expectsReference = false,
                 description = "The arrived sample map"),
            @Arg(name = "held", required = false, type = Map.class, expectsReference = false,
                 description = "The newest sample the element holds, or null")
        }
    )
    public static boolean newer(@Nullable Object sample, @Nullable Object held) {
        if (!(sample instanceof Map<?, ?> arrived) || !(arrived.get(AT_KEY) instanceof Number at)) {
            return false;
        }
        return !(held instanceof Map<?, ?> before) || !(before.get(AT_KEY) instanceof Number heldAt)
            || at.longValue() > heldAt.longValue();
    }

    /**
     * The figures now after a sample: its processor share of the window since the one before, its memory and its
     * cards' bytes a second, each part the sample cannot say kept from {@code held}. The page's seed and every live
     * sample are said through it, so the two halves cannot disagree.
     *
     * @param cores what a share is of: a server's cores, an app's limit; null for one core
     * @param whole whether a share without {@code cores} is of every core the sample reads (a server not read yet)
     * @return {@code held} while no sample arrived; nothing known after a frame saying the figures stopped being read
     */
    @HawkeyeFunction(
        name = "now",
        namespace = "InstanceStats",
        description = "The figures now after a sample, what it cannot say kept from the held ones",
        returnType = UsageView.Now.class,
        returnsReference = false,
        arguments = {
            @Arg(name = "previous", required = false, type = Map.class, expectsReference = false,
                 description = "The sample before the latest, or null"),
            @Arg(name = "sample", required = false, type = Map.class, expectsReference = false,
                 description = "The latest sample map, or null before the first"),
            @Arg(name = "held", required = true, type = UsageView.Now.class, expectsReference = false,
                 description = "The figures held so far: the page's seed"),
            @Arg(name = "cores", required = false, type = Double.class, expectsReference = false,
                 description = "What a share is of in cores, null for one core"),
            @Arg(name = "whole", required = false, type = Boolean.class, expectsReference = false,
                 description = "Whether a share without cores is of every core the sample reads")
        }
    )
    public static UsageView.@NonNull Now now(@Nullable Object previous, @Nullable Object sample,
                                             UsageView.@NonNull Now held, @Nullable Double cores,
                                             @Nullable Boolean whole) {
        if (!(sample instanceof Map<?, ?> arrived)) {
            return held;
        }
        if (Boolean.TRUE.equals(arrived.get(UNREAD_KEY))) {
            return UsageView.Now.NONE;
        }
        boolean unreported = cpuUnreported(sample);
        // One reading is no window yet: its processor is no figure, the held one stands.
        // Boxed on both sides: with a primitive on one, Java unboxes the other, and an app without a limit has none.
        Double of = cores == null && Boolean.TRUE.equals(whole) && cores(sample) > 0
            ? Double.valueOf(cores(sample)) : cores;
        Long share = unreported || !(previous instanceof Map<?, ?>) ? null : shareOf(sample, of);
        Long memoryTotal = memoryLimit(sample);
        Long received = rate(previous, sample, Metric.RX.key());
        Long sent = rate(previous, sample, Metric.TX.key());
        return new UsageView.Now(unreported ? null : share != null ? share : held.processor(),
            unreported, memoryUsed(sample) != null ? memoryUsed(sample) : held.memoryUsed(),
            memoryTotal != null ? memoryTotal : held.memoryTotal(), received != null ? received : held.received(),
            sent != null ? sent : held.sent());
    }

    /** @return what is free of the memory now: its total less what is in use, null while either is unknown */
    @HawkeyeFunction(
        name = "free",
        namespace = "InstanceStats",
        description = "What is free of the memory now, or null while it is not known",
        returnType = Long.class,
        returnsReference = false,
        arguments = @Arg(name = "now", required = false, type = UsageView.Now.class, expectsReference = false,
                         description = "The figures now")
    )
    public static @Nullable Long free(UsageView.@Nullable Now now) {
        return now == null || now.memoryTotal() == null || now.memoryUsed() == null ? null
            : Math.max(0, now.memoryTotal() - now.memoryUsed());
    }

    /** @return a whole percentage as the catalogs word one, null for none */
    @HawkeyeFunction(
        name = "percent",
        namespace = "InstanceStats",
        description = "A whole percentage as the catalogs word one",
        returnType = Percent.class,
        returnsReference = false,
        arguments = @Arg(name = "percents", required = false, type = Long.class, expectsReference = false,
                         description = "The whole percentage, or null")
    )
    public static @Nullable Percent percent(@Nullable Long percents) {
        return percents == null ? null : Percent.of(percents);
    }

    /**
     * Opens the step a graph's bar stands for one step finer (a day of a month as its hours), the address the page
     * handed for that step's label; a step it handed none for stays where it is.
     */
    @HawkeyeFunction(
        name = "open",
        namespace = "InstanceStats",
        description = "Open the step a graph's bar stands for, one step finer",
        returnType = Void.class,
        returnsReference = false,
        arguments = {
            @Arg(name = "opens", required = false, type = Map.class, expectsReference = false,
                 description = "Each step's label to the address that opens it"),
            @Arg(name = "step", required = false, type = String.class, expectsReference = false,
                 description = "The label of the step chosen")
        }
    )
    public static void open(@Nullable Map<String, String> opens, @Nullable String step) {
        String url = opens == null || step == null ? null : opens.get(step);
        if (Blast.IS_TEAVM && url != null) {
            BrowserFunctions.navigateTo(url, false);
        }
    }

    /**
     * The raw per-second rate of a cumulative metric between two sample maps.
     *
     * @return the rate, or null when either sample lacks the metric or no honest rate exists
     */
    public static @Nullable Double rateBetween(@Nullable Object previous, @Nullable Object sample,
                                               @NonNull Metric metric) {
        if (!(previous instanceof Map<?, ?> before) || !(sample instanceof Map<?, ?> after)) {
            return null;
        }
        if (!(before.get(metric.key()) instanceof Number previousRaw)
                || !(after.get(metric.key()) instanceof Number raw)
                || !(before.get(AT_KEY) instanceof Number previousAt)
                || !(after.get(AT_KEY) instanceof Number at)) {
            return null;
        }
        return CounterRate.perSecond(previousRaw.doubleValue(), previousAt.longValue(), raw.doubleValue(),
            at.longValue());
    }

    /**
     * CPU use as a whole percentage of what it may use: of its cores (an app's limit, a server's all) when known, else
     * of one core (a sample reads 0..100 per core).
     *
     * @return the percentage, or null when the sample carries no CPU figure
     */
    private static @Nullable Long shareOf(@Nullable Object sample, @Nullable Double cores) {
        if (!(sample instanceof Map<?, ?> map) || !(map.get(Metric.CPU.key()) instanceof Number cpu)) {
            return null;
        }
        return Math.round(cpu.doubleValue() / (cores != null && cores > 0 ? cores : 1d));
    }

    /** @return true when the sample says the runtime gives no CPU reading (said in words, never a chart) */
    @HawkeyeFunction(
        name = "cpuUnreported",
        namespace = "InstanceStats",
        description = "Whether the runtime gives the workload no CPU reading at all",
        returnType = Boolean.class,
        returnsReference = false,
        arguments = @Arg(name = "sample", required = false, type = Map.class, expectsReference = false,
                         description = "The latest sample map")
    )
    public static boolean cpuUnreported(@Nullable Object sample) {
        return sample instanceof Map<?, ?> map && Boolean.TRUE.equals(map.get(CPU_UNREPORTED_KEY));
    }

    /** @return the memory in use in bytes, null when the sample has none; the catalog words it as a size */
    @HawkeyeFunction(
        name = "memoryUsed",
        namespace = "InstanceStats",
        description = "The memory in use in bytes, or null without a reading",
        returnType = Long.class,
        returnsReference = false,
        arguments = @Arg(name = "sample", required = false, type = Map.class, expectsReference = false,
                         description = "The latest sample map")
    )
    public static @Nullable Long memoryUsed(@Nullable Object sample) {
        return bytesOf(sample, Metric.MEMORY.key());
    }

    /** @return the memory cap in bytes, null when the runtime reports none */
    @HawkeyeFunction(
        name = "memoryLimit",
        namespace = "InstanceStats",
        description = "The memory cap in bytes, or null when there is none",
        returnType = Long.class,
        returnsReference = false,
        arguments = @Arg(name = "sample", required = false, type = Map.class, expectsReference = false,
                         description = "The latest sample map")
    )
    public static @Nullable Long memoryLimit(@Nullable Object sample) {
        return bytesOf(sample, MEMORY_LIMIT_KEY);
    }

    /** @return the per-second rate of a cumulative metric in bytes, null without one */
    @HawkeyeFunction(
        name = "rate",
        namespace = "InstanceStats",
        description = "The per-second rate between two samples in bytes, or null without one",
        returnType = Long.class,
        returnsReference = false,
        arguments = {
            @Arg(name = "previous", required = false, type = Map.class, expectsReference = false,
                 description = "The sample before the latest"),
            @Arg(name = "sample", required = false, type = Map.class, expectsReference = false,
                 description = "The latest sample map"),
            @Arg(name = "metric", required = true, type = String.class, expectsReference = false,
                 description = "Which cumulative metric key to read")
        }
    )
    public static @Nullable Long rate(@Nullable Object previous, @Nullable Object sample, @Nullable String metric) {
        Metric resolved = Metric.byKey(metric);
        if (resolved == null || !resolved.cumulative()) {
            return null;
        }
        Double rate = rateBetween(previous, sample, resolved);
        return rate == null ? null : Math.round(rate);
    }

    /**
     * The memory gauge of one reading, for a template: {@link #memoryGauge} with its words resolved for the render.
     */
    @HawkeyeFunction(
        name = "memoryUsage",
        namespace = "InstanceStats",
        description = "A reading's memory as a usage gauge's data",
        returnType = UsageData.class,
        returnsReference = false,
        arguments = {
            @Arg(name = "sample", required = false, type = Map.class, expectsReference = false,
                 description = "The latest sample map, or null before the first"),
            @Arg(name = "bookedBytes", required = false, type = Long.class, expectsReference = false,
                 description = "What the host booked for the workload, measured against when the runtime has no cap"),
            @Arg(name = "waiting", required = true, type = Microcopy.class, expectsReference = false,
                 description = "The words for no reading yet"),
            @Arg(name = "noLimit", required = true, type = Microcopy.class, expectsReference = false,
                 description = "The words for an amount in use with nothing to measure it against")
        }
    )
    @ClientCopy(UsageData.Sizes.class)
    public static @NonNull UsageData memoryUsage(RenderContext context, @Nullable Object sample,
                                                 @Nullable Long bookedBytes, @Nullable Microcopy waiting,
                                                 @Nullable Microcopy noLimit) {
        return memoryGauge(sample, bookedBytes, words(context, waiting), words(context, noLimit));
    }

    /**
     * The memory gauge of one reading: in use against the cap the runtime reports, else against what the host booked
     * for the workload; the server's seed and the live element both read it, so the two halves cannot disagree.
     *
     * @return measured, or not measured with {@code waiting} (no reading yet) or {@code noLimit} (nothing to measure
     *         against), never a zero
     */
    public static @NonNull UsageData memoryGauge(@Nullable Object sample, @Nullable Long bookedBytes,
                                                 @Nullable String waiting, @Nullable String noLimit) {
        long used = numberOf(sample, Metric.MEMORY.key());
        if (used < 0) {
            return UsageData.unmeasured(waiting);
        }
        long cap = numberOf(sample, MEMORY_LIMIT_KEY);
        long limit = cap > 0 ? cap : bookedBytes != null ? bookedBytes : 0;
        if (limit <= 0) {
            return UsageData.unmeasured(noLimit);
        }
        return UsageData.bytes(used, limit, null);
    }

    /** The CPU gauge of the newest window, for a template: {@link #cpuGauge} with its words resolved for the render. */
    @HawkeyeFunction(
        name = "cpuUsage",
        namespace = "InstanceStats",
        description = "The newest window's CPU as a usage gauge's data",
        returnType = UsageData.class,
        returnsReference = false,
        arguments = {
            @Arg(name = "previous", required = false, type = Map.class, expectsReference = false,
                 description = "The sample before the latest, or null"),
            @Arg(name = "sample", required = false, type = Map.class, expectsReference = false,
                 description = "The latest sample map, or null before the first"),
            @Arg(name = "waiting", required = true, type = Microcopy.class, expectsReference = false,
                 description = "The words for no reading yet"),
            @Arg(name = "unreported", required = true, type = Microcopy.class, expectsReference = false,
                 description = "The words for a runtime that gives no CPU reading"),
            @Arg(name = "firstReading", required = true, type = Microcopy.class, expectsReference = false,
                 description = "The words for a single reading, which is no window yet"),
            @Arg(name = "coresLabel", required = true, type = Microcopy.class, expectsReference = false,
                 description = "The cores the share is measured against, said as words")
        }
    )
    @ClientCopy({CpuShare.class, CarriedCopy.class})
    public static @NonNull UsageData cpuUsage(RenderContext context, @Nullable Object previous,
                                              @Nullable Object sample, @Nullable Microcopy waiting,
                                              @Nullable Microcopy unreported, @Nullable Microcopy firstReading,
                                              @Nullable Microcopy coresLabel) {
        return cpuGauge(previous, sample, words(context, waiting), words(context, unreported),
            words(context, firstReading), coresLabel);
    }

    /** The words a CPU reading's share is said in; argument {@code share}. */
    private static final Microcopy CPU_SHARE = HohenheimMicrocopy.INSTANCE_STATS.of("cpu_share");

    /** The share {@link #cpuGauge} says a reading's CPU in. */
    public static final class CpuShare implements CopySet {
        @Override
        public @NonNull Collection<Microcopy> words() {
            return List.of(CPU_SHARE);
        }
    }

    /**
     * The CPU gauge of the newest window: the reading's share (100 per core) against the cores the daemon reports.
     *
     * @param coresLabel the cores the share is measured against, as words ("2 cores")
     * @return measured, or not measured with {@code waiting} (no reading), {@code unreported} (the runtime gives none)
     *         or {@code firstReading} (one reading is no window yet)
     */
    public static @NonNull UsageData cpuGauge(@Nullable Object previous, @Nullable Object sample,
                                              @Nullable String waiting, @Nullable String unreported,
                                              @Nullable String firstReading, @Nullable Microcopy coresLabel) {
        if (!(sample instanceof Map<?, ?> latest) || Boolean.TRUE.equals(latest.get(UNREAD_KEY))) {
            return UsageData.unmeasured(waiting);
        }
        if (cpuUnreported(sample)) {
            return UsageData.unmeasured(unreported);
        }
        if (!(previous instanceof Map<?, ?>) || !(latest.get(Metric.CPU.key()) instanceof Number cpu)) {
            return UsageData.unmeasured(firstReading);
        }
        long share = Math.round(cpu.doubleValue());
        return UsageData.measured(share, 100L * Math.max(1, cores(sample)),
            CPU_SHARE.withArg("share", Percent.of(share)), coresLabel, null);
    }

    /** @return the words resolved the way the render resolves its own copy; null stays null */
    private static @Nullable String words(RenderContext context, @Nullable Microcopy words) {
        return words == null ? null : words.asString(context);
    }

    /** @return the CPUs the reading says are online for the workload, 0 when it says none */
    @HawkeyeFunction(
        name = "cores",
        namespace = "InstanceStats",
        description = "The CPUs a reading says are online for the workload",
        returnType = Integer.class,
        returnsReference = false,
        arguments = @Arg(name = "sample", required = false, type = Map.class, expectsReference = false,
                         description = "The latest sample map")
    )
    public static int cores(@Nullable Object sample) {
        return (int) Math.max(0, numberOf(sample, CORES_KEY));
    }

    /** @return the sample's whole number under {@code key}, or -1 when it carries none */
    private static long numberOf(@Nullable Object sample, @NonNull String key) {
        return sample instanceof Map<?, ?> map && map.get(key) instanceof Number number ? number.longValue() : -1;
    }

    /** @return the sample's positive byte count under {@code key}, null when it carries none */
    private static @Nullable Long bytesOf(@Nullable Object sample, @NonNull String key) {
        if (!(sample instanceof Map<?, ?> map) || !(map.get(key) instanceof Number bytes) || bytes.longValue() <= 0) {
            return null;
        }
        return bytes.longValue();
    }
}
