package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.host.ScreenGlassState;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.server.host.ScreenProgramme;
import be.elevenways.hohenheim.server.host.ScreenShows;
import be.elevenways.hohenheim.server.host.ServerScreens;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.model.LinkBearerPrincipal;
import be.elevenways.zenit.auth.server.ShareLink;
import be.elevenways.zenit.auth.server.ShareLinks;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.live.LiveFeed;
import be.elevenways.zenit.common.live.LiveRead;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.ContentSecurityPolicies;
import be.elevenways.zenit.server.http.ScopedCspMiddleware;
import be.elevenways.zenit.server.live.LiveReads;
import be.elevenways.zenit.server.setting.ServerSettings;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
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

    /**
     * The answer's headers a screen taking turns is driven by, read by its unit's ask (helper 32, {@code screen_script}),
     * which reads them with {@code curl -D} (every curl version a supported install ships): {@link #SCREEN_HEADER}
     * says {@link #DARK} while a row of nothing is on (every output switched off) else {@link #LIT};
     * {@link #OPENS_HEADER} names the outside address on the screen now, which the unit opens in a browser of its own
     * over this page; {@link #WAIT_HEADER} says in how many seconds the unit asks again (the turn's end, at most a
     * minute).
     *
     * AIDEV-NOTE: an outside page never runs in the browser this page runs in: it could navigate this page away or open
     * windows over it (opener, a named target). The unit starts it in a second browser with a profile of its own and
     * stops it at its turn's end, so no page of an outside address holds a reference to anything that drives the
     * turns.
     */
    public static final String SCREEN_HEADER = "X-Hohenheim-Screen";
    public static final String OPENS_HEADER = "X-Hohenheim-Opens";
    public static final String WAIT_HEADER = "X-Hohenheim-Wait";

    /** The header's word while a row of nothing is on the screen. */
    public static final String DARK = "dark";

    /** The header's word while anything else is. */
    public static final String LIT = "lit";

    /**
     * The shortest wait the page and its unit are told: an edge that lies now or a moment behind (the clocks of the
     * machine and Hohenheim differ by a little) would have them ask again at once, over and over, before the edge has
     * passed on Hohenheim's own clock; a second lets it pass.
     */
    static final long LEAST_WAIT_MS = 1000;

    /** The longest wait the unit is told: it asks at least every minute, which is how it learns that Hohenheim lives. */
    static final long MOST_WAIT_SECONDS = 60;

    private static boolean installed;

    private ServerScreenPages() {
    }

    /** Answers the page, its second tab and its live part; called at the MODULES boot stage, idempotent. */
    public static synchronized void init() {
        if (installed) {
            return;
        }
        installed = true;
        LiveReads.serve(PART, ServerScreenPages::read);
        HohenheimEndpoints.SCREEN_PAGE.setHandler(ServerScreenPages::page);
        // A video of another origin plays on the page: its policy admits media of the web beside the server's own.
        ScopedCspMiddleware.installPerRoute(HohenheimIds.id("server_screen_csp"), path -> {
            String policy = ServerSettings.VALUES.getValue(ServerSettings.SecurityHeaders.CSP);
            return policy == null || policy.isBlank() ? null
                : ContentSecurityPolicies.withMediaSources(policy, List.of("https:", "http:"));
        }, path -> SEGMENT.equals(ScopedCspMiddleware.firstSegment(path)));
    }

    /**
     * The screen's page: what its programme shows now, drawn by its kind; where the programme takes turns the answer
     * carries the headers its unit is driven by ({@link #SCREEN_HEADER}).
     */
    private static @Nullable ActionResult<Map<String, Object>> page(@NonNull Conduit conduit) {
        String token = conduit.getParameter(HohenheimEndpoints.SCREEN_TOKEN);
        Row server = serverOf(token);
        LinkBearerPrincipal bearer = ShareLinks.resolve(token);
        if (server == null || bearer == null) {
            conduit.notFound();
            return null;
        }
        AccessContext holder = AccessContext.detached(bearer);
        ServerScreens.Showing showing = ServerScreens.showingOf(server);
        ServerScreens.Chosen chosen = drawable(showing.chosen());
        ScreenShows.Drawn drawn = chosen.shows().drawn(server, chosen.value(), ServerScreens.askedOf(server));
        ScreenShows.Picture picture = chosen.shows().picture(server, chosen.value(), drawn, holder,
            Objects.requireNonNull(token));
        if (showing.programme().turns()) {
            conduit.setResponseHeader(SCREEN_HEADER, chosen.shows().helper() == ScreenShows.Helper.NOTHING
                ? DARK : LIT);
            if (drawn.opens() != null) {
                conduit.setResponseHeader(OPENS_HEADER, drawn.opens());
            }
            Integer waitMs = waitMs(showing);
            conduit.setResponseHeader(WAIT_HEADER, String.valueOf(waitMs == null ? MOST_WAIT_SECONDS
                : Math.min(MOST_WAIT_SECONDS, (waitMs + 999) / 1000)));
        }
        Map<String, Object> vars = new HashMap<>(picture.vars());
        String name = ServerScreens.machineOf(server).name();
        vars.put("title", HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_title").withArg("server", name)
            .asString(conduit));
        vars.put("state", LiveReads.at(holder, PART, token));
        vars.put("drawn", drawn.key());
        vars.put("here", HohenheimEndpoints.SCREEN_PAGE.with(HohenheimEndpoints.SCREEN_TOKEN, token).toUrl());
        vars.put("credential", token);
        return new RenderTemplateResult(picture.template(), vars);
    }

    /** @return how long until the turn ends, at least {@link #LEAST_WAIT_MS}; null where it does not end by the clock */
    private static @Nullable Integer waitMs(ServerScreens.@NonNull Showing showing) {
        Instant until = showing.turn().until();
        return until == null ? null : (int) Math.min(Integer.MAX_VALUE,
            Math.max(LEAST_WAIT_MS, Duration.between(Now.instant(), until).toMillis()));
    }

    /**
     * @return what a page draws for what shows: its console, which no page draws, as nothing (a programme between its
     *         hours shows its console, its unit stopped by the minute's task)
     */
    private static ServerScreens.@NonNull Chosen drawable(ServerScreens.@NonNull Chosen chosen) {
        return chosen.shows().helper() == ScreenShows.Helper.CONSOLE
            ? new ServerScreens.Chosen(ScreenShowsKinds.NOTHING, null) : chosen;
    }

    /**
     * @return the server a live screen link's token was made for, while its programme shows a page at some hour;
     *         null for a wrong, ended or expired token, and for a screen showing only its console or nothing
     */
    static @Nullable Row serverOf(@Nullable String token) {
        ShareLink link = TrafficTvLinkLevel.openScreen(token);
        Integer serverId = link == null ? null : TrafficTvLinkLevel.serverOf(link);
        Row server = serverId == null ? null : Models.get(HostModel.class).findById(serverId);
        if (server == null) {
            return null;
        }
        for (ScreenProgramme.Row row : ServerScreens.programmeOf(server).rows()) {
            ServerScreens.Chosen chosen = ServerScreens.choiceOf(row.shows());
            if (chosen != null && chosen.shows().helper() == ScreenShows.Helper.PAGE) {
                return server;
            }
        }
        return null;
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
        ServerScreens.Showing showing = ServerScreens.showingOf(server);
        ServerScreens.Chosen chosen = drawable(showing.chosen());
        ScreenShows.Drawn drawn = chosen.shows().drawn(server, chosen.value(), ServerScreens.askedOf(server));
        return new ScreenGlassState(drawn.key(), drawn.opens(),
            chosen.shows().inPlace(server, chosen.value(), access), showing.programme().turns(), waitMs(showing));
    }

    /** @return whether a screen link's token admits watching an app's screen: its server's screen shows that app now */
    public static boolean watches(@NonNull String token, int instanceId) {
        Row server = serverOf(token);
        return server != null && Objects.equals(ScreenShowsKinds.appOf(ServerScreens.chosen(server)), instanceId);
    }
}
