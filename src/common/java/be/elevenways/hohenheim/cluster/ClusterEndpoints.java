package be.elevenways.hohenheim.cluster;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.http.HttpMethod;
import be.elevenways.zenit.common.routing.Endpoint;
import be.elevenways.zenit.common.routing.EndpointRoute;
import be.elevenways.zenit.common.routing.RateLimitPolicy;

import java.time.Duration;

/**
 * The calls one Hohenheim makes to another it is linked to: join, status and leave; from a master, the
 * generations and rows of the kinds it keeps a record of and the tool calls it carries for a person; and from a
 * managed server the nudge that it changed and the code numbers it wants.
 *
 * AIDEV-NOTE: machine endpoints whose credential is in the request, so each route authenticates itself (no login
 * gate, no CSRF): the join code for join, the link key ({@code Authorization: Bearer}) for every other call. The
 * handlers (server ClusterHandlers) answer JSON and nothing a key does not name; docs/cluster.md is the wire.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ClusterEndpoints {

    /** Joins one address may ask per minute; each wrong code also spends the code's own failure budget. */
    private static final RateLimitPolicy JOIN_LIMIT = RateLimitPolicy.of(12, Duration.ofMinutes(1))
        .keyBy(RateLimitPolicy.KeyBy.IP)
        .named("hh_cluster_join");

    /** Status and leave calls one address may make per minute: a probe asks once a minute per link. */
    private static final RateLimitPolicy LINK_LIMIT = RateLimitPolicy.of(60, Duration.ofMinutes(1))
        .keyBy(RateLimitPolicy.KeyBy.IP)
        .named("hh_cluster_link");

    /**
     * Record calls one address may make per minute: a master's first sync reads every kind it keeps, a page at a
     * time, and a managed server nudges after each change.
     */
    private static final RateLimitPolicy RECORDS_LIMIT = RateLimitPolicy.of(1200, Duration.ofMinutes(1))
        .keyBy(RateLimitPolicy.KeyBy.IP)
        .named("hh_cluster_records");

    /** Tool calls one address may carry per minute: an assistant's calls about one server's things, one each. */
    private static final RateLimitPolicy TOOL_LIMIT = RateLimitPolicy.of(600, Duration.ofMinutes(1))
        .keyBy(RateLimitPolicy.KeyBy.IP)
        .named("hh_cluster_tool");

    /**
     * Frame pushes one address may make per minute: every live view a master relays from it (at most 64 at once,
     * RelayedChannels.PER_INSTALL) pushes at most one at a time, a stats view about one a second.
     */
    private static final RateLimitPolicy FRAMES_LIMIT = RateLimitPolicy.of(12_000, Duration.ofMinutes(1))
        .keyBy(RateLimitPolicy.KeyBy.IP)
        .named("hh_cluster_frames");

    /** A master asks this server to be managed by it, presenting a join code this server issued. */
    public static final Endpoint<Object> JOIN = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("cluster_join"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("cluster").addDelimiter().addStatic("join").build())
        .authenticatesItself()
        .rateLimit(JOIN_LIMIT)
        .build();

    /** A linked server asks who answers here: name, controller token, version and time, nothing else. */
    public static final Endpoint<Object> STATUS = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("cluster_status"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("cluster").addDelimiter().addStatic("status").build())
        .authenticatesItself()
        .rateLimit(LINK_LIMIT)
        .build();

    /** A linked server ends the link: this side forgets the server whose key it is. */
    public static final Endpoint<Object> LEAVE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("cluster_leave"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("cluster").addDelimiter().addStatic("leave").build())
        .authenticatesItself()
        .rateLimit(LINK_LIMIT)
        .build();

    /** A master asks the current generation of every kind this server shares: only its master may. */
    public static final Endpoint<Object> GENERATIONS = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("cluster_generations"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("cluster").addDelimiter().addStatic("generations").build())
        .authenticatesItself()
        .rateLimit(RECORDS_LIMIT)
        .build();

    /** A master asks one page of one shared kind's rows, every value in clear: only its master may. */
    public static final Endpoint<Object> ROWS = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("cluster_rows"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("cluster").addDelimiter().addStatic("rows").build())
        .authenticatesItself()
        .rateLimit(RECORDS_LIMIT)
        .build();

    /** A managed server says it changed a shared kind: its master syncs it. It carries nothing but "ask me". */
    public static final Endpoint<Object> CHANGED = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("cluster_changed"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("cluster").addDelimiter().addStatic("changed").build())
        .authenticatesItself()
        .rateLimit(RECORDS_LIMIT)
        .build();

    /**
     * A managed server says how many code numbers it has left and wants: its master grants them as blocks. Only its
     * master answers; at joining, before the master holds its row, the master's ticket in the body vouches for it.
     */
    public static final Endpoint<Object> CODES = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("cluster_codes"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("cluster").addDelimiter().addStatic("codes").build())
        .authenticatesItself()
        .rateLimit(LINK_LIMIT)
        .build();

    /**
     * A master tells this server, found put back to an earlier state, how far it ever granted it code numbers: this
     * server hands out none up to there again. Only its master may; a build without it answers 404, unchanged.
     */
    public static final Endpoint<Object> CODES_GRANTED = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("cluster_codes_granted"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST).addStatic("api").addDelimiter()
            .addStatic("cluster").addDelimiter().addStatic("codes").addDelimiter().addStatic("granted").build())
        .authenticatesItself()
        .rateLimit(LINK_LIMIT)
        .build();

    /**
     * A master carries a call about this server's things (an assistant's tool call, a panel's operation), naming the
     * person it speaks for and its word: only its master may, and the call runs here as that person, spoken for.
     */
    public static final Endpoint<Object> CALL = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("cluster_call"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("cluster").addDelimiter().addStatic("call").build())
        .authenticatesItself()
        .rateLimit(TOOL_LIMIT)
        .build();

    /**
     * A managed server tells its master a state of a run a call the master carried there started: only a server this
     * one manages may, and only of a run carried to it.
     */
    public static final Endpoint<Object> RUN = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("cluster_run"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("cluster").addDelimiter().addStatic("run").build())
        .authenticatesItself()
        .rateLimit(TOOL_LIMIT)
        .build();

    /**
     * A managed server tells its master frames of a live view the master relays from it (core RelayedChannels): only
     * a server this one manages may, and only of a view relayed from it.
     */
    public static final Endpoint<Object> FRAMES = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("cluster_frames"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("cluster").addDelimiter().addStatic("frames").build())
        .authenticatesItself()
        .rateLimit(FRAMES_LIMIT)
        .build();

    /**
     * A managed server asks its master a step of a move between servers the master ordered there: the ticket of the
     * server the app moves to, the repointing of addresses once it moved. Only a server this one manages may, and only
     * of an order this one gave it.
     */
    public static final Endpoint<Object> MOVE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("cluster_move"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("cluster").addDelimiter().addStatic("move").build())
        .authenticatesItself()
        .rateLimit(TOOL_LIMIT)
        .build();

    /**
     * The server an app moves from opens the transfer this server agreed to at its master's order, proving it holds
     * the move's keys: no link key, the move's single-use ticket is the credential.
     */
    public static final Endpoint<Object> MOVE_OPEN = moveStep("open");

    /** The server an app moves from sends one part of the app's archive, under the transfer it opened. */
    public static final Endpoint<Object> MOVE_PART = moveStep("part");

    /**
     * The server an app moves from orders the archive it sent to land here: answered at once, the landing runs on its
     * own and is followed by {@link #MOVE_LANDING}.
     */
    public static final Endpoint<Object> MOVE_LAND = moveStep("land");

    /** The server an app moves from asks how the landing it ordered here stands: landing at a step, landed or failed. */
    public static final Endpoint<Object> MOVE_LANDING = moveStep("landing");

    /** The server an app moves from gives up a transfer it opened: what it sent is thrown away. */
    public static final Endpoint<Object> MOVE_ABORT = moveStep("abort");

    /**
     * A master asks the server an app moves to how that move stands, and has what never landed there removed: only
     * that server's master may, with its link key.
     */
    public static final Endpoint<Object> MOVE_SETTLE = moveStep("settle");

    /** A master's calls for the traffic of its world map: a held one a server, and an opening for each who joins. */
    private static final RateLimitPolicy TRAFFIC_LIMIT = RateLimitPolicy.of(120, Duration.ofMinutes(1))
        .keyBy(RateLimitPolicy.KeyBy.IP)
        .named("hh_cluster_traffic");

    /** A master asks what this server's plate of its world map starts from, or holds the answer telling its seconds. */
    public static final Endpoint<Object> TRAFFIC = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("cluster_traffic"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("cluster").addDelimiter().addStatic("traffic").build())
        .authenticatesItself()
        .rateLimit(TRAFFIC_LIMIT)
        .build();

    /**
     * A master has this server ask what it lists from outside and answers what it saw, or hands it the round's
     * verdicts of its own addresses and things: only its master may.
     */
    public static final Endpoint<Object> ASK = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("cluster_ask"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("cluster").addDelimiter().addStatic("ask").build())
        .authenticatesItself()
        .rateLimit(LINK_LIMIT)
        .build();

    /**
     * A server this one manages asks it to have a Git connection whose home is another server handed to it, under
     * the order this one gave the carried call it runs (ConnectionHandOvers): only a server this one manages may.
     */
    public static final Endpoint<Object> CONNECTION = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("cluster_connection"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("cluster").addDelimiter().addStatic("connection").build())
        .authenticatesItself()
        .rateLimit(TOOL_LIMIT)
        .build();

    /**
     * The home of a Git connection hands it to the server that asked for it, sealed for that one hand-over: no link
     * key, the single-use ticket that server minted is the credential.
     */
    public static final Endpoint<Object> CONNECTION_HAND = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("cluster_connection_hand"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("cluster").addDelimiter().addStatic("connection")
            .addDelimiter().addStatic("hand").build())
        .authenticatesItself()
        .rateLimit(TOOL_LIMIT)
        .build();

    /**
     * A master asks this server, as the home of a Git connection, to hand it again to a holder whose version is not
     * its own any more or to drop a holder that let go of its copy, or, as a holder, to renew its copies now
     * (ConnectionHandOvers): only its master may.
     */
    public static final Endpoint<Object> CONNECTION_RENEW = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("cluster_connection_renew"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("cluster").addDelimiter().addStatic("connection")
            .addDelimiter().addStatic("renew").build())
        .authenticatesItself()
        .rateLimit(TOOL_LIMIT)
        .build();

    /**
     * A server this one manages or is managed by asks whether a zone this one is the primary of holds an ACME
     * challenge name, or has a challenge value written or removed there (server LinkedChallenges): both ways of a
     * link may, with the link key.
     */
    public static final Endpoint<Object> CHALLENGE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("cluster_challenge"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("cluster").addDelimiter().addStatic("challenge").build())
        .authenticatesItself()
        .rateLimit(LINK_LIMIT)
        .build();

    /**
     * A server this one manages asks whether an SFTP login no account there matched is one of this server's people:
     * the address and the credential offered, answered with this server's word for that person or a no (server
     * ClusterSftp); only a server this one manages may.
     */
    public static final Endpoint<Object> SFTP = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("cluster_sftp"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("cluster").addDelimiter().addStatic("sftp").build())
        .authenticatesItself()
        .rateLimit(TOOL_LIMIT)
        .build();

    /**
     * Passwords one server this one manages may have said no to per ten minutes, scoped by that server, a yes given
     * back: past it every password it asks about is answered 429 unverified (server ClusterSftp).
     */
    public static final RateLimitPolicy SFTP_PASSWORD_FAILURES = RateLimitPolicy.of(10, Duration.ofMinutes(10))
        .keyBy(RateLimitPolicy.KeyBy.IP)
        .named("hh_cluster_sftp_passwords");

    /**
     * A linked server hands over what was started there after an SSH sign-in, a master to a server it manages as well as
     * the other way (server SshRecordLink): both ways of a link may, with the link key.
     */
    public static final Endpoint<Object> RECORDED = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("cluster_recorded"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("cluster").addDelimiter().addStatic("recorded").build())
        .authenticatesItself()
        .rateLimit(RECORDS_LIMIT)
        .build();

    private static Endpoint<Object> moveStep(String step) {
        return Endpoint.<Object>builder()
            .identifier(HohenheimIds.id("cluster_move_" + step))
            .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
                .addStatic("api").addDelimiter().addStatic("cluster").addDelimiter().addStatic("move")
                .addDelimiter().addStatic(step).build())
            .authenticatesItself()
            .rateLimit(TOOL_LIMIT)
            .build();
    }

    private ClusterEndpoints() {
    }
}
