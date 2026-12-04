package be.elevenways.hohenheim.server;

import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.server.auth.BasicCredentials;
import be.elevenways.hohenheim.server.outside.ReportIns;
import be.elevenways.zenit.common.security.ExecutionIdentity;

/**
 * The route a watched thing reports in at (ReportIns): 200 "ok" for a token that names one, the same 404 for anything
 * else, so a probe learns nothing about which tokens exist.
 *
 * AIDEV-NOTE: the token rides HTTP Basic auth only (curl -u :TOKEN), as DynamicDnsHandlers' does: in the path or the
 * query it would land in the access log, proxy logs and a Referer. Do not add a path or query fallback.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class ReportInHandlers {

    private ReportInHandlers() {
    }

    static void init() {
        HohenheimEndpoints.REPORT_IN.setHandler(conduit -> {
            String token = BasicCredentials.markedToken(conduit.getRequestHeader("Authorization"),
                ReportIns.TOKEN_MARKER);
            // The token was the gate: what it stamps is this server's own bookkeeping.
            boolean taken = ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.REPORT_IN,
                () -> ReportIns.report(token));
            if (!taken) {
                conduit.setResponseStatus(404);
                conduit.endWithContentType("text/plain", "not found");
                return null;
            }
            conduit.endWithContentType("text/plain", "ok");
            return null;
        });
    }
}
