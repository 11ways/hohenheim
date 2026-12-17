package be.elevenways.hohenheim.server.mcp;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.AppLinkOperations;
import be.elevenways.hohenheim.instance.CertificateHandOverOperations;
import be.elevenways.hohenheim.instance.HandOverRenewal;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.cms.AppNetworkReads;
import be.elevenways.hohenheim.server.traffic.AppDestinations;
import be.elevenways.zenit.ai.server.mcp.host.McpCodeTool;
import be.elevenways.zenit.ai.server.mcp.host.McpHostTool;
import be.elevenways.zenit.ai.server.mcp.host.McpResponse;
import be.elevenways.zenit.ai.server.mcp.host.McpToolContext;
import be.elevenways.zenit.common.data.DataSeries;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.traffic.server.TrafficQuery;
import be.elevenways.zenit.traffic.server.TrafficTotals;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import static be.elevenways.hohenheim.server.mcp.HohenheimTrafficTools.amount;
import static be.elevenways.hohenheim.server.mcp.HohenheimTrafficTools.warn;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Hohenheim's hand-declared tool over an app's network use, and what the link tool (HohenheimRecordActionTools) says;
 * {@link HohenheimTools} offers them beside its own.
 *
 * AIDEV-NOTE: declarations only, as in HohenheimTools: who may read, link and what is read are the operations'
 * (AppNetworkReads, AppLinks), the Network tab reading through the same read.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
final class HohenheimAppNetworkTools {

    private HohenheimAppNetworkTools() {
    }

    /** @return every tool of this class, in the order an assistant is offered them */
    static @NonNull List<McpHostTool> declared() {
        McpHostTool network = McpCodeTool.builder("app_network_read",
                HohenheimTools.words("mcp_tool_app_network_read"), McpHostTool.Annotations.ofReadOnly())
            .code(HohenheimTools.words("mcp_code_app_network_read"))
            .route(AppNetworkReads.READ, HohenheimAppNetworkTools::network)
            .build();
        return List.of(network);
    }

    /**
     * What a link says: the app reached by its name and ports, what the link opens, and whether it is in effect or
     * waits for a deploy of a side not running yet.
     */
    static @NonNull McpResponse linked(@NonNull McpToolContext context, AppLinkOperations.@Nullable Linked linked) {
        if (linked == null) {
            return McpResponse.create().line("app link: nothing made");
        }
        McpResponse response = McpResponse.create()
            .line("linked: reached as " + linked.name() + " on " + linked.ports() + "; the name stays the same over"
                + " every deploy of either app, so a setting may keep it")
            .line(context.access().text(HohenheimMicrocopy.INSTANCE.of("app_link_open_said")));
        // The sides not deployed yet are one app or two: the verb agrees with them (R17 P9).
        List<String> waits = linked.waitsFor();
        return linked.inEffect()
            ? response.line("in effect now: both apps joined the link, no deploy needed")
            : response.line("takes effect when " + String.join(", ", waits) + (waits.size() == 1 ? " is" : " are")
                + " deployed; nothing else to redeploy");
    }

    /** What a removal says: the reach is closed. */
    static @NonNull McpResponse unlinked(@NonNull McpToolContext context, @Nullable Integer removed) {
        return McpResponse.create().line(removed != null && removed > 0
            ? "link removed: the two apps no longer reach each other, closed at once" : "no link removed");
    }

    /**
     * What a hand-over says: the certificate, the folder and its two files, when they reach the app, and renewals; an
     * app run as releases gets them in the release its next deploy makes.
     */
    static @NonNull McpResponse handedOver(@NonNull McpToolContext context,
                                           CertificateHandOverOperations.@Nullable HandedOver handed) {
        if (handed == null) {
            return McpResponse.create().line("certificate: nothing handed over");
        }
        HandOverRenewal renewal = HandOverRenewal.of(handed.onRenewal());
        String renewed = renewal == null ? handed.onRenewal() : context.access().text(renewal.label());
        return McpResponse.create()
            .line("handed over: certificate " + handed.certificate() + " as " + handed.folder() + "/fullchain.pem and "
                + handed.folder() + "/privkey.pem; the key now also lives in the app")
            .line(handed.ordering() ? "ordering: no certificate of this server covered " + handed.certificate()
                    + ", so Hohenheim orders one by DNS-01 in the domain it answers; the files are written into the app"
                    + " once it is issued, and app read says how the order went"
                : handed.nextDeploy() ? "not in the running release: the app runs as releases of its source, and its"
                    + " next deploy makes a release holding the files; app read says so until then"
                : handed.written() ? "written into the app now; it reads them at its next start, or when it watches them"
                : "written as the app is next made; it has no container now")
            .line(handed.nextDeploy()
                ? "on renewal: " + renewed + (renewal == HandOverRenewal.RESTART
                    ? ", as a new release of the commit it runs, which builds nothing"
                    : "; its running release keeps the certificate before until its next deploy, and app read says"
                        + " until when that one is valid")
                : "on renewal: the files are written again, then " + renewed);
    }

    /** What a take-back says. */
    static @NonNull McpResponse takenBack(@NonNull McpToolContext context, @Nullable Integer removed) {
        return McpResponse.create().line(removed != null && removed > 0
            ? "taken back: no longer written; the two files left the app where it runs a container of its own, and an"
                + " app run as releases keeps them in its running release until its next deploy, which leaves them out"
            : "nothing taken back");
    }

    /**
     * An app's network use: the span in office time, its bytes against the span before, one line per step that
     * counted any bytes with what it received and sent (the others left out, as the traffic read leaves out steps
     * without requests), then each of its sites with the requests it answered and the bytes it sent visitors.
     */
    static @NonNull McpResponse network(@NonNull McpToolContext context, AppNetworkReads.@Nullable Read read) {
        McpResponse response = McpResponse.create();
        if (read == null) {
            return response.line("network: nothing read");
        }
        TrafficQuery query = read.query();
        TrafficTotals totals = read.totals();
        TrafficTotals before = read.before();
        response.line("span: " + HohenheimTrafficTools.local(query.from()) + " to "
            + HohenheimTrafficTools.local(query.to()) + " office time, per " + query.granularity().storageKey());
        warn(context, response, totals.coverage().warning());
        if (totals.coverage().periodsComplete()) {
            warn(context, response, before.coverage().warning());
            response.line("received: " + amount(context, totals.exactBytesReceived()) + " bytes; sent: "
                + amount(context, totals.exactBytesSent()) + " bytes;" + (before.coverage().periodsComplete()
                    ? " the span before, as long: received " + amount(context, before.exactBytesReceived())
                        + ", sent " + amount(context, before.exactBytesSent()) : ""));
        }
        List<DataSeries> series = read.steps().series();
        if (!read.counted() && totals.coverage().warning() == null) {
            response.line("steps: none, nothing counted in this span: the app's counters are read every minute"
                + " while it runs, every second while someone watches its Metrics tab");
        } else if (read.counted()) {
            response.line("steps, each its start, then bytes received and sent; steps without bytes are left out:");
            int steps = series.isEmpty() ? 0 : series.getFirst().buckets().size();
            for (int step = 0; step < steps; step++) {
                List<String> amounts = new ArrayList<>();
                boolean any = false;
                for (DataSeries each : series) {
                    Double value = each.buckets().get(step).value();
                    if (value != null && value > 0) any = true;
                    amounts.add(HohenheimTrafficTools.rounded(value));
                }
                if (any) response.line(series.getFirst().buckets().get(step).key() + ": " + String.join(" ", amounts));
            }
        }
        List<String> keys = new ArrayList<>();
        for (AppNetworkReads.SiteTraffic site : read.sites()) {
            keys.add(String.valueOf(site.siteId()));
        }
        Map<String, String> codes = keys.isEmpty() ? Map.of()
            : RecordCodes.codes(SiteModel.MODEL_ID, keys, context.access());
        if (read.sitesWarning() != null) {
            warn(context, response, read.sitesWarning());
        } else if (read.sites().isEmpty()) {
            response.line("sites: none points at this app");
        } else {
            response.line("sites, each its code, requests answered and bytes sent to visitors in the span:");
            for (AppNetworkReads.SiteTraffic site : read.sites()) {
                String code = codes.get(String.valueOf(site.siteId()));
                response.line((code != null ? code : "a site you do not manage") + " " + site.requests() + " "
                    + site.bytesSent());
            }
        }
        response.line("to visitors: " + amount(context, read.toVisitors()) + " bytes through the proxy");
        destinations(context, response, read.destinations());
        return response;
    }

    /**
     * The destinations an app's read asked for (top=destinations): one line each, then the one holding every
     * destination not listed; names a person gave, as untrusted text.
     */
    private static void destinations(@NonNull McpToolContext context, @NonNull McpResponse response,
                                     AppNetworkReads.@Nullable Destinations destinations) {
        if (destinations == null) {
            return;
        }
        if (!destinations.counted()) {
            response.line(AppDestinations.recording()
                ? "destinations: none counted in this span; each host's connection counters are read once a minute"
                : "destinations: not recorded; an administrator switches on Traffic, record where apps send data");
            return;
        }
        response.line("destinations, most sent first, each its connections, bytes sent, bytes received, last seen in"
            + " office time, kind (internal ones never leave the server), name where Hohenheim knows one you may view,"
            + " then address port/protocol; the last line holds every one not listed:");
        List<String> rows = new ArrayList<>();
        for (AppNetworkReads.Destination destination : destinations.listed()) {
            AppDestinations.Destination where = destination.where();
            AppNetworkReads.Moved moved = destination.moved();
            rows.add(moved.connections() + " " + amount(context, moved.bytesSent()) + " "
                + amount(context, moved.bytesReceived()) + " "
                + (destination.lastSeen() == null ? "-" : HohenheimTrafficTools.local(destination.lastSeen())) + " "
                + where.kind().storageKey() + (where.kind().internal() ? " internal" : "")
                + (destination.name() == null ? "" : " " + destination.name()) + " " + where.address() + " "
                + where.port() + "/" + where.protocol());
        }
        AppNetworkReads.Moved other = destinations.other();
        if (other != null) {
            rows.add(other.connections() + " " + amount(context, other.bytesSent()) + " "
                + amount(context, other.bytesReceived()) + " other");
        }
        response.untrusted("destinations", String.join("\n", rows));
    }
}
