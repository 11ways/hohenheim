package be.elevenways.hohenheim.server.mcp;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.cms.TrafficReads;
import be.elevenways.hohenheim.server.cms.UsageReads;
import be.elevenways.hohenheim.server.proxy.AccessLogReader;
import be.elevenways.hohenheim.server.security.VisitorFacts;
import be.elevenways.hohenheim.server.traffic.UsageLevel;
import be.elevenways.hohenheim.site.SiteAccessLogOperations;
import be.elevenways.zenit.ai.server.mcp.host.McpCodeTool;
import be.elevenways.zenit.ai.server.mcp.host.McpHostTool;
import be.elevenways.zenit.ai.server.mcp.host.McpResponse;
import be.elevenways.zenit.ai.server.mcp.host.McpToolContext;
import be.elevenways.zenit.common.data.DataBucket;
import be.elevenways.zenit.common.data.DataBuckets;
import be.elevenways.zenit.common.data.DataSeries;
import be.elevenways.zenit.common.data.DataTable;
import be.elevenways.zenit.common.data.RecordFacet;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.traffic.common.StatusClass;
import be.elevenways.zenit.traffic.common.TrafficTable;
import be.elevenways.zenit.traffic.server.LevelTotals;
import be.elevenways.zenit.traffic.server.TrafficQuery;
import be.elevenways.zenit.traffic.server.TrafficTotals;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static be.elevenways.hohenheim.server.mcp.ToolArgumentWord.ADDRESS;
import static be.elevenways.hohenheim.server.mcp.ToolArgumentWord.DOMAIN;

/**
 * Hohenheim's hand-declared tools over a site's traffic, a zone's questions and what a server or an app did: the
 * access log read, the counted totals and the kept levels; {@link HohenheimTools} offers them beside its own.
 *
 * AIDEV-NOTE: declarations only, as in HohenheimTools: who may read and what is read are the operations'
 * (SiteAccessLogOperations, TrafficReads), the panel reading through the same operations.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
final class HohenheimTrafficTools {

    private HohenheimTrafficTools() {
    }

    /** @return every tool of this class, in the order an assistant is offered them */
    static @NonNull List<McpHostTool> declared() {
        McpHostTool accessLog = McpCodeTool.builder("access_log_read", HohenheimTools.words("mcp_tool_access_log_read")
                    .withArg("lines", SiteAccessLogOperations.PAGE_LINES).withArg("bound", AccessLogReader.SCAN_BYTES),
                McpHostTool.Annotations.ofReadOnly())
            .subject(ADDRESS.word(), HohenheimTools.words("mcp_code_access_log_site"))
            .formerArgument(ADDRESS.former(), ADDRESS.word())
            .route(SiteAccessLogOperations.READ, HohenheimTrafficTools::lines)
            .build();
        // A call naming no site reads every site at once, an administrator's read.
        McpHostTool traffic = McpCodeTool.builder("traffic_read", HohenheimTools.words("mcp_tool_traffic_read")
                    .withArg("rows", TrafficReads.TOP_ROWS), McpHostTool.Annotations.ofReadOnly())
            .subject(ADDRESS.word(), HohenheimTools.words("mcp_code_traffic_site"))
            .formerArgument(ADDRESS.former(), ADDRESS.word())
            .route(TrafficReads.READ_SITE, HohenheimTrafficTools::siteTraffic)
            .routeWithoutRecord(TrafficReads.READ_SERVER, HohenheimTrafficTools::siteTraffic)
            .build();
        McpHostTool zoneQueries = McpCodeTool.builder("domain_queries_read",
                HohenheimTools.words("mcp_tool_dns_zone_queries_read").withArg("rows", TrafficReads.TOP_ROWS),
                McpHostTool.Annotations.ofReadOnly())
            .subject(DOMAIN.word(), HohenheimTools.words("mcp_code_dns_zone_queries"))
            .formerArgument(DOMAIN.former(), DOMAIN.word())
            .route(TrafficReads.READ_ZONE, HohenheimTrafficTools::zoneQuestions)
            .build();
        // What a server or an app did over a span, from the levels the minute sampler keeps.
        McpHostTool usage = McpCodeTool.builder("usage_read", HohenheimTools.words("mcp_tool_usage_read"),
                McpHostTool.Annotations.ofReadOnly())
            .code(HohenheimTools.words("mcp_code_usage_read"))
            .route(UsageReads.READ_SERVER, HohenheimTrafficTools::usage)
            .route(UsageReads.READ_APP, HohenheimTrafficTools::usage)
            .build();
        return List.of(accessLog, traffic, zoneQueries, usage);
    }

    /**
     * What a server or an app did over a span: the span in office time, each level's average and highest, the bytes
     * moved, the highest processor moment, one line per step that kept a reading, a server's filesystems, then, when
     * asked, its apps by processor and by memory, whose names a person gave, as untrusted text. Exact figures.
     */
    static @NonNull McpResponse usage(@NonNull McpToolContext context, UsageReads.@Nullable Read read) {
        McpResponse response = McpResponse.create();
        if (read == null) {
            return response.line("usage: nothing read");
        }
        TrafficQuery query = read.query();
        response.line("span: " + local(query.from()) + " to " + local(query.to()) + " office time, per "
            + query.granularity().storageKey());
        if (read.cores() > 0) {
            response.line("cores: " + read.cores() + "; processor is cores busy on average, " + read.cores()
                + " is every core busy");
        }
        warn(context, response, read.warning());
        if (read.network().coverage().periodsComplete() && !read.counted()) {
            response.line("levels: none kept in this span; servers and apps are read every minute while Hohenheim"
                + " runs");
        }
        for (Map.Entry<UsageLevel, LevelTotals> level : read.levels().entrySet()) {
            response.line(level.getKey().storageKey() + ": average " + UsageReads.value(level.getKey(),
                level.getValue().average()) + ", highest " + UsageReads.value(level.getKey(),
                level.getValue().highest()) + ", " + level.getValue().count() + " readings");
        }
        if (read.network().coverage().periodsComplete()) {
            response.line("network: received " + amount(context, read.network().exactBytesReceived())
                + " bytes, sent " + amount(context, read.network().exactBytesSent()) + " bytes");
        }
        DataBuckets processor = read.steps().get(UsageLevel.PROCESSOR);
        UsageReads.Peak peak = read.processorPeak();
        if (peak != null) {
            response.line("processor highest moment: the step of " + peak.step().key() + ", "
                + UsageReads.value(UsageLevel.PROCESSOR, peak.value()));
        }
        if (read.counted()) {
            response.line("steps, each its start, then for " + String.join(" and ", UsageReads.STEPPED.stream()
                .map(UsageLevel::storageKey).toList()) + " the average and the highest; steps without a reading"
                + " are left out:");
            int steps = processor == null || processor.series().isEmpty() ? 0
                : processor.series().getFirst().buckets().size();
            for (int step = 0; step < steps; step++) {
                List<String> values = new ArrayList<>();
                boolean any = false;
                for (UsageLevel level : UsageReads.STEPPED) {
                    DataBuckets buckets = read.steps().get(level);
                    for (DataSeries series : buckets == null ? List.<DataSeries>of() : buckets.series()) {
                        Double value = series.buckets().get(step).value();
                        any |= value != null;
                        values.add(value == null ? "-" : UsageReads.value(level, value));
                    }
                }
                if (any) {
                    response.line(processor.series().getFirst().buckets().get(step).key() + ": "
                        + String.join(", ", values));
                }
            }
        }
        for (UsageReads.Disk disk : read.disks()) {
            response.line("filesystem " + disk.mount() + ": used average " + Math.round(disk.used().average())
                + " bytes, highest " + Math.round(disk.used().highest()) + " bytes"
                + (disk.size() == null ? "" : ", size " + Math.round(disk.size().highest()) + " bytes"));
        }
        if (read.apps() != null && read.appsWarning() == null) {
            apps(context, response, "apps by processor", read.apps(), UsageLevel.PROCESSOR);
            apps(context, response, "apps by memory", Objects.requireNonNull(read.appsMemory()),
                UsageLevel.MEMORY_USED);
        }
        return response;
    }

    /** A ranking of a server's apps, each its code, the level's average and highest, then its name, untrusted. */
    private static void apps(@NonNull McpToolContext context, @NonNull McpResponse response, @NonNull String what,
                             @NonNull List<UsageReads.AppUse> apps, @NonNull UsageLevel level) {
        List<String> keys = new ArrayList<>();
        for (UsageReads.AppUse app : apps) {
            keys.add(String.valueOf(app.appId()));
        }
        Map<String, String> codes = keys.isEmpty() ? Map.of()
            : RecordCodes.codes(InstanceModel.MODEL_ID, keys, context.access());
        List<String> rows = new ArrayList<>();
        for (UsageReads.AppUse app : apps) {
            LevelTotals kept = level == UsageLevel.PROCESSOR ? app.processor() : app.memory();
            rows.add(codes.getOrDefault(String.valueOf(app.appId()), "-") + " " + (kept == null ? "not read"
                : "average " + UsageReads.value(level, kept.average()) + ", highest "
                    + UsageReads.value(level, kept.highest())) + " " + app.name());
        }
        response.line(what + ", the most first, each its code, average and highest, then its name:");
        response.untrusted(what.replace(' ', '_'), rows.isEmpty() ? "none kept in this span" : String.join("\n",
            rows));
    }

    /** One page of a site's lines: which of how many first, then the lines, which visitors wrote, as untrusted text. */
    static @NonNull McpResponse lines(@NonNull McpToolContext context,
                                      SiteAccessLogOperations.@Nullable Lines lines) {
        McpResponse response = McpResponse.create();
        if (lines == null || lines.lines().isEmpty()) {
            response.line(lines != null && lines.matched() > 0 ? "lines: past the last page of " + lines.matched()
                : "lines: none match");
        } else {
            response.line("lines " + lines.first() + " to " + (lines.first() + lines.lines().size() - 1) + " of "
                + (lines.complete() ? "" : "at least ") + lines.matched() + ", newest first");
            response.untrusted("lines", String.join("\n", lines.lines()));
        }
        if (lines != null && !lines.complete()) {
            response.line("stopped: the read reached its bound at " + lines.readBackTo()
                + "; give from and to for older lines");
        }
        return response;
    }

    /** A site's counted traffic, or every site's at once, in a site's words. */
    static @NonNull McpResponse siteTraffic(@NonNull McpToolContext context, TrafficReads.@Nullable Read read) {
        return counted(context, read, "requests", "visitors");
    }

    /** A zone's counted questions, in a zone's words. */
    static @NonNull McpResponse zoneQuestions(@NonNull McpToolContext context, TrafficReads.@Nullable Read read) {
        return counted(context, read, "questions", "resolvers");
    }

    /**
     * A read of counted traffic: the span in office time, its totals against the span before, one line per step with
     * what was asked per status class (a zone's per DNS outcome), then the top table asked for, whose keys visitors
     * wrote, as untrusted text.
     *
     * @param asked   the word for what was counted
     * @param askers  the word for who asked
     */
    private static @NonNull McpResponse counted(@NonNull McpToolContext context, TrafficReads.@Nullable Read read,
                                                @NonNull String asked,
                                                @NonNull String askers) {
        McpResponse response = McpResponse.create();
        if (read == null) {
            return response.line("traffic: nothing read");
        }
        TrafficQuery query = read.query();
        TrafficTotals totals = read.totals();
        response.line("span: " + local(query.from()) + " to " + local(query.to()) + " office time, per "
            + query.granularity().storageKey());
        warn(context, response, totals.coverage().warning());
        if (!totals.coverage().periodsComplete()) return response;
        warn(context, response, read.tableWarning());
        TrafficTotals before = read.before();
        if (!before.coverage().periodsComplete()) warn(context, response, before.coverage().warning());
        response.line(asked + ": " + totals.requests() + (before.coverage().periodsComplete()
            ? "; the span before, as long: " + before.requests() : ""));
        response.line("sent: " + amount(context, totals.exactBytesSent()) + " bytes; received: "
            + amount(context, totals.exactBytesReceived())
            + " bytes");
        response.line(askers + ": " + totals.visitors());
        List<String> classes = new ArrayList<>();
        for (StatusClass statusClass : StatusClass.values()) {
            long count = totals.statusClasses().getOrDefault(statusClass, 0L);
            if (count > 0) classes.add(statusClass.storageKey() + " " + count);
        }
        response.line("answered: " + (classes.isEmpty() ? "none" : String.join(", ", classes)));
        response.line(totals.medianMillis() == null ? "response time: none"
            : "response time: median " + rounded(totals.medianMillis()) + " ms, slowest 5 percent from "
                + rounded(totals.slowestMillis()) + " ms");
        // A zone's steps go per exact DNS outcome; a site's per status class.
        DataBuckets stepped = read.outcomes() != null ? read.outcomes() : read.steps();
        String per = read.outcomes() != null ? "DNS outcome" : "status class";
        List<DataSeries> series = stepped.series();
        if (totals.requests() == 0) {
            response.line("steps: none, no " + asked + " in this span");
        } else {
            response.line("steps, each its start and " + asked + " per " + per + "; steps without " + asked
                + " are left out:");
            int steps = series.isEmpty() ? 0 : series.getFirst().buckets().size();
            for (int step = 0; step < steps; step++) {
                List<String> counts = new ArrayList<>();
                for (DataSeries each : series) {
                    Double value = each.buckets().get(step).value();
                    if (value != null && value > 0) counts.add(each.key() + " " + Math.round(value));
                }
                if (!counts.isEmpty()) {
                    response.line(series.getFirst().buckets().get(step).key() + ": " + String.join(", ", counts));
                }
            }
        }
        TrafficReads.Top top = read.top();
        if (top == TrafficReads.Top.SITES) {
            ranked(response, "sites by requests", read.sitesByRequests());
            ranked(response, "sites by bytes sent", read.sitesBySent());
        }
        DataTable table = top == null ? null : read.tables().get(top);
        if (top != null && table != null) {
            TrafficTable counted = Objects.requireNonNull(top.table(), "a listed table names its engine table");
            boolean timed = counted.timed();
            boolean last = counted == TrafficTable.HOSTS;
            response.line(top == TrafficReads.Top.APPS_SENDING
                ? "top apps_sending, each its connections and bytes sent, then its app and where to: a record's name"
                    + " where Hohenheim knows one you may view, else what it is, then address:port/protocol; the last"
                    + " line holds every one not listed:"
                : "top " + top.token() + ", each its requests, bytes sent" + (timed ? ", median and slowest 5"
                    + " percent in ms" : "") + (last ? ", when last asked" : "") + ", then its site where it names"
                    + " one and its key" + (top == TrafficReads.Top.VISITORS ? ", then what is known of its address"
                    + " where anything is" : "") + "; the last line holds every one not listed:");
            List<String> rows = new ArrayList<>();
            for (DataTable.Line line : table.lines()) {
                boolean other = RecordFacet.MORE_SLUG.equals(line.groups().getLast().key());
                StringBuilder row = new StringBuilder().append(line.records()).append(' ')
                    .append(rounded(line.value("bytes_sent").number()));
                if (timed && !other) {
                    row.append(' ').append(rounded(line.value("median_ms").number())).append(' ')
                        .append(rounded(line.value("slowest_ms").number()));
                }
                Double seen = line.values().containsKey("last_seen") ? line.value("last_seen").number() : null;
                if (last && seen != null) {
                    row.append(' ').append(local(Instant.ofEpochMilli(Math.round(seen))));
                }
                if (line.groups().size() > 1 && !other) {
                    row.append(' ').append(line.groups().getFirst().label());
                }
                row.append(' ').append(line.groups().getLast().label());
                VisitorFacts.Facts facts = top == TrafficReads.Top.VISITORS
                    ? VisitorFacts.INSTANCE.of(line.groups().getLast().key()) : null;
                Microcopy known = facts == null ? null : facts.inWords();
                rows.add(known == null ? row.toString()
                    : row.append(", ").append(context.access().text(known)).toString());
            }
            response.untrusted(top.token(), rows.isEmpty() ? "none" : String.join("\n", rows));
        }
        return response;
    }

    /** A ranking of sites, best first, each its value then its name, which a person gave it, as untrusted text. */
    private static void ranked(@NonNull McpResponse response, @NonNull String what, @Nullable DataBuckets ranking) {
        List<String> rows = new ArrayList<>();
        if (ranking != null && !ranking.series().isEmpty()) {
            for (DataBucket bucket : ranking.series().getFirst().buckets()) {
                rows.add(rounded(bucket.value()) + " " + bucket.label());
            }
        }
        response.line(what + ", each its count then its site" + (ranking != null && ranking.omitted() > 0
            ? "; " + ranking.omitted() + " more not listed" : "") + ":");
        response.untrusted(what.replace(' ', '_'), rows.isEmpty() ? "none" : String.join("\n", rows));
    }

    /** @return the moment as office time to the minute, as the steps are keyed; the app network read's too */
    static @NonNull String local(@NonNull Instant at) {
        return at.atZone(OfficeZone.office()).toLocalDateTime().truncatedTo(ChronoUnit.MINUTES).toString();
    }

    static @NonNull String rounded(@Nullable Double value) {
        return value == null ? "-" : String.valueOf(Math.round(value));
    }

    static @NonNull String amount(@NonNull McpToolContext context, @Nullable Long value) {
        return value == null ? context.access().text(HohenheimMicrocopy.HOHENHEIM.of("measurement_unknown"))
            : value.toString();
    }

    static void warn(@NonNull McpToolContext context, @NonNull McpResponse response, @Nullable Microcopy warning) {
        if (warning != null) response.line(context.access().text(warning));
    }
}
