package be.elevenways.hohenheim.server.outside;

import be.elevenways.hohenheim.model.WatchedThingModel;
import be.elevenways.hohenheim.server.notification.SiteOutages;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.orm.command.CommandPayloads;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.UUID;

/**
 * The route a watched thing of the kind "reports in" calls when its job is done: its token, presented in HTTP Basic
 * auth, names it, and the call stamps when it last reported.
 *
 * AIDEV-NOTE: only a keyed digest of the token is stored (as a build hook's), looked up under every keyring key, so
 * a database copy holds no usable token; an unknown token, a disabled thing and one of another kind answer the same
 * 404. The token never rides the path or the query (access logs, proxy logs, a Referer): a cron line calls
 * {@code curl -u :TOKEN https://.../api/report-in}, as a dyndns2 client presents its token.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ReportIns {

    /** The route a thing reports in at. */
    public static final String ROUTE = "/api/report-in";

    /** Every report-in token starts with this, so a Basic header's password is told from another credential. */
    public static final String TOKEN_MARKER = "hhri_";

    /** The keyring purpose a token's digest is keyed under. */
    private static final String DIGEST_PURPOSE = "hohenheim.report_in";

    private static final int TOKEN_BYTES = 32;

    /** No token is longer than this; a longer one is refused before any lookup. */
    public static final int MAX_TOKEN_LENGTH = 128;

    private ReportIns() {
    }

    /**
     * Gives the thing a new token, the old one dead at once.
     *
     * @return the token, which nothing keeps
     */
    public static @NonNull String mint(@NonNull UUID thing) {
        String token = TOKEN_MARKER + SecureTokens.randomToken(TOKEN_BYTES);
        Models.get(WatchedThingModel.class).find().where(WatchedThingModel.ID.eq(thing))
            .assign(WatchedThingModel.REPORT_DIGEST, CommandPayloads.keyedDigests(DIGEST_PURPOSE, token).getFirst())
            .bypassBehaviours().updateAll();
        return token;
    }

    /**
     * Takes a report: the thing the token names, enabled and of the reports-in kind, reported in now.
     *
     * @return whether the token named such a thing
     */
    public static boolean report(@Nullable String token) {
        if (token == null || !token.startsWith(TOKEN_MARKER) || token.length() > MAX_TOKEN_LENGTH) {
            return false;
        }
        Row thing = Models.get(WatchedThingModel.class).find().noCache()
            .where(WatchedThingModel.REPORT_DIGEST.in(CommandPayloads.keyedDigests(DIGEST_PURPOSE, token))).first();
        if (thing == null || !Boolean.TRUE.equals(thing.get(WatchedThingModel.ENABLED))
                || !CheckKinds.REPORTS_IN.token().equals(thing.get(WatchedThingModel.KIND))) {
            return false;
        }
        SiteOutages.reported(thing.get(WatchedThingModel.ID));
        return true;
    }
}
