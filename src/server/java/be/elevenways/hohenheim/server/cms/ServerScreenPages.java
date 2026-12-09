package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.host.ScreenGlassState;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.server.host.ScreenShows;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.host.ServerScreens;
import be.elevenways.zenit.auth.model.LinkBearerPrincipal;
import be.elevenways.zenit.auth.server.ShareLink;
import be.elevenways.zenit.auth.server.ShareLinks;
import be.elevenways.zenit.common.live.LiveFeed;
import be.elevenways.zenit.common.live.LiveRead;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.ContentSecurityPolicies;
import be.elevenways.zenit.server.http.ScopedCspMiddleware;
import be.elevenways.zenit.server.live.LiveReads;
import be.elevenways.zenit.server.setting.ServerSettings;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The page a server's own screen opens through its screen link (board FO157 screen 7): what the server's screen is
 * chosen to show, drawn by its kind ({@link ScreenShows#picture}) on a document of its own with no panel and no way
 * into it, watching only; and the live part that tells the open page what it should show now, so a change between
 * Hohenheim's own pictures is drawn in place and an outside address is opened by the browser itself.
 *
 * AIDEV-NOTE: the token is the page's address and its re-reads' credential, as a TV link's is (TrafficTvLinks); the
 * page answers the framework's ordinary not-found for a wrong, ended or expired token, and for a screen that shows no
 * page now, alike. A screen link opens this page and the picture it draws, never the TV page (TrafficTvLinkLevel).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ServerScreenPages {

    /**
     * What the open page should show now, keyed by its link's token; heard on writes of servers and apps, and of the
     * apps' backups and the server's local network the picture of the server itself reads.
     */
    public static final LiveRead<String, ScreenGlassState> PART =
        LiveRead.of(HohenheimIds.id("server_screen"), String.class, ScreenGlassState.class)
            .heard(token -> List.of(LiveFeed.of(access -> heldBy(access, token) != null, HostModel.MODEL_ID,
                InstanceModel.MODEL_ID, InstanceBackupModel.MODEL_ID, LocalNetworkModel.MODEL_ID)))
            .admittingLinkBearers();

    /** The first segment of the page's address, where its policy admits an outside address's video. */
    private static final String SEGMENT = "screen";

    private static boolean installed;

    private ServerScreenPages() {
    }

    /** Answers the page and its live part; called at the MODULES boot stage, idempotent. */
    public static synchronized void init() {
        if (installed) {
            return;
        }
        installed = true;
        LiveReads.serve(PART, ServerScreenPages::read);
        HohenheimEndpoints.SCREEN_PAGE.setHandler(conduit -> {
            String token = conduit.getParameter(HohenheimEndpoints.SCREEN_TOKEN);
            Row server = serverOf(token);
            LinkBearerPrincipal bearer = ShareLinks.resolve(token);
            if (server == null || bearer == null) {
                conduit.notFound();
                return null;
            }
            AccessContext holder = AccessContext.detached(bearer);
            ServerScreens.Chosen chosen = ServerScreens.chosen(server);
            ScreenShows.Drawn drawn = chosen.shows().drawn(server, chosen.value(), ServerScreens.askedOf(server));
            ScreenShows.Picture picture = chosen.shows().picture(server, chosen.value(), drawn, holder,
                Objects.requireNonNull(token));
            Map<String, Object> vars = new HashMap<>(picture.vars());
            String name = ServerPrograms.nameOf(server);
            vars.put("title", HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_title").withArg("server", name)
                .asString(conduit));
            vars.put("state", LiveReads.at(holder, PART, token));
            vars.put("drawn", drawn.key());
            vars.put("here", HohenheimEndpoints.SCREEN_PAGE.with(HohenheimEndpoints.SCREEN_TOKEN, token).toUrl());
            vars.put("credential", token);
            return new RenderTemplateResult(picture.template(), vars);
        });
        // A video of another origin plays on the page: its policy admits media of the web beside the server's own.
        ScopedCspMiddleware.installPerRoute(HohenheimIds.id("server_screen_csp"), path -> {
            String policy = ServerSettings.VALUES.getValue(ServerSettings.SecurityHeaders.CSP);
            return policy == null || policy.isBlank() ? null
                : ContentSecurityPolicies.withMediaSources(policy, List.of("https:", "http:"));
        }, path -> SEGMENT.equals(ScopedCspMiddleware.firstSegment(path)));
    }

    /**
     * @return the server a live screen link's token was made for, while its screen is chosen to show a page; null for
     *         a wrong, ended or expired token, and for a screen showing its console or nothing
     */
    static @Nullable Row serverOf(@Nullable String token) {
        ShareLink link = TrafficTvLinkLevel.openScreen(token);
        Integer serverId = link == null ? null : TrafficTvLinkLevel.serverOf(link);
        Row server = serverId == null ? null : Models.get(HostModel.class).findById(serverId);
        return server != null && ServerScreens.chosen(server).shows().helper() == ScreenShows.Helper.PAGE
            ? server : null;
    }

    /** @return the server whose page the reader holds the link of that token for, null for any other reader */
    private static @Nullable Row heldBy(@NonNull AccessContext reader, @NonNull String token) {
        ShareLink held = reader.principal() instanceof LinkBearerPrincipal bearer ? ShareLinks.linkOf(bearer) : null;
        ShareLink opened = TrafficTvLinkLevel.openScreen(token);
        return held != null && opened != null && held.id().equals(opened.id()) ? serverOf(token) : null;
    }

    /** The part's read: what the page of that token should show now, for its link's holder alone. */
    private static @NonNull ScreenGlassState read(@NonNull AccessContext access, @NonNull String token) {
        Row server = heldBy(access, token);
        if (server == null) {
            throw new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "No such screen");
        }
        ServerScreens.Chosen chosen = ServerScreens.chosen(server);
        ScreenShows.Drawn drawn = chosen.shows().drawn(server, chosen.value(), ServerScreens.askedOf(server));
        return new ScreenGlassState(drawn.key(), drawn.opens(),
            chosen.shows().inPlace(server, chosen.value(), access));
    }

    /** @return whether a screen link's token admits watching an app's screen: its server's screen shows that app */
    public static boolean watches(@NonNull String token, int instanceId) {
        Row server = serverOf(token);
        return server != null && Objects.equals(ScreenShowsKinds.appOf(ServerScreens.chosen(server)), instanceId);
    }
}
