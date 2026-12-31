package be.elevenways.hohenheim;

import be.elevenways.hohenheim.traffic.map.LinkedTraffic;
import be.elevenways.zenit.common.channel.Channel;
import be.elevenways.zenit.traffic.common.LiveHits;
import be.elevenways.zenit.common.channel.KeyedChannel;

/**
 * Hohenheim's typed channels, declared in COMMON so the browser opens the same object the
 * server handles. The handler factories are installed server-side at the MODULES boot
 * stage, because the handlers read the daemon and the record grants.
 */
public final class HohenheimChannels {

    /**
     * Live per-instance resource samples (docker stats). openData is the instance id; the
     * server handler decides admission from the per-record {@code view} capability (live
     * stats are observation, the same verb the page carrying the chart is scoped by),
     * which is why the channel itself only declares {@code loginRequired} -- a record
     * capability is not a permission and a flat one here would either lock tenants out or
     * hand them every instance.
     */
    public static final Channel<Object, Object> INSTANCE_STATS = Channel.builder()
        .identifier(HohenheimIds.id("instance_stats"))
        .requiresLogin()
        // Admitted per record by the socket's principal, so through a project's address only the project's apps.
        .servedAtDoors()
        .build();

    /**
     * The live log of one instance's deploy: its release steps and its build output as they are written. openData is
     * the instance id; like {@link #INSTANCE_STATS} the handler admits per record ({@code view}), and it hands the
     * release's step log to operators alone. Frames are {@link HohenheimDeployFunctions#frame} maps.
     */
    public static final Channel<Object, Object> DEPLOY_LOG = Channel.builder()
        .identifier(HohenheimIds.id("deploy_log"))
        .requiresLogin()
        .servedAtDoors()
        .build();

    /**
     * One app's live console, the one console every page showing it draws (its Console tab, a game server's Play tab,
     * and a linked server's app's page on its master, which this server relays): openData is the app's key, its id
     * here; frames down are its output text, frames up the viewer's keystrokes and {@code {"type":"resize",...}}
     * frames of an interactive console (a plain console's input is the console operation). The handler admits a link
     * whose principal is offered that operation on the app, at open and at every revalidation.
     */
    public static final Channel<Object, Object> INSTANCE_CONSOLE = Channel.builder()
        .identifier(HohenheimIds.id("instance_console"))
        .requiresLogin()
        .servedAtDoors()
        .build();

    /**
     * The small live figures ("8 of 20 players online") of the instances one page shows, over ONE link however many
     * rows show one: a keyed channel ({@link #INSTANCE_FIGURE_KEYS}), so openData and every later message are the list
     * of instance ids the page shows now, of which core's key guard hands the server handler those it may view.
     * {@link HohenheimFigureFunctions} maps naming their instance.
     */
    public static final Channel<Object, Object> INSTANCE_FIGURE = Channel.builder()
        .identifier(HohenheimIds.id("instance_figure"))
        .requiresLogin()
        .servedAtDoors()
        .build();

    /**
     * The live traffic frames of the Activity picture. openData is an {@code ActivityAsk} spelling: every site
     * (administrators) or one site (whoever manages it); the channel requires no login so a TV link's signed-out page
     * can open it once its links land, and its handler admits each link by the rule of what it asks (a TV ask is
     * refused until then), again at every revalidation.
     */
    public static final Channel<Object, LiveHits> TRAFFIC_LIVE = Channel.<Object, LiveHits>builder()
        .identifier(HohenheimIds.id("traffic_live"))
        .build();

    /**
     * What a world map hears of the linked servers its viewer is shown, admitted as {@link #TRAFFIC_LIVE}: openData is
     * the same spelling. Its handler judges every second whom a viewer is shown, and a server is asked for its traffic
     * only while such a link stays.
     */
    public static final Channel<Object, LinkedTraffic> TRAFFIC_LINKED = Channel.<Object, LinkedTraffic>builder()
        .identifier(HohenheimIds.id("traffic_linked"))
        .build();

    /**
     * {@link #INSTANCE_FIGURE}'s keys: instance ids, named under {@code instance} in every frame. Every page that shows
     * figures shows fewer than the cap (the instance lists page TableSpec's default 25 rows, which
     * LiveFigureDeliveryTest asserts), so it only bites a hostile or broken client, which is refused TOO_LARGE.
     */
    public static final KeyedChannel<Integer> INSTANCE_FIGURE_KEYS =
        KeyedChannel.integers(INSTANCE_FIGURE, "instance", 200);

    /**
     * The live figures of the apps whose Players tab is open: {@link #INSTANCE_FIGURE}'s frames, its link telling the
     * hub that its viewer shows the package's Players lists, so a round asks the facts only those lists show while one
     * such link stays (InstanceFigures). Its own channel, so a page holding Play's cards never makes those reads.
     */
    public static final Channel<Object, Object> INSTANCE_FIGURE_LISTS = Channel.builder()
        .identifier(HohenheimIds.id("instance_figure_lists"))
        .requiresLogin()
        .build();

    /** {@link #INSTANCE_FIGURE_LISTS}'s keys: the app ids a Players tab shows, one at a time in practice. */
    public static final KeyedChannel<Integer> INSTANCE_FIGURE_LISTS_KEYS =
        KeyedChannel.integers(INSTANCE_FIGURE_LISTS, "instance", 200);

    /**
     * Live readings of one server's own kernel while its page shows them: {@link #INSTANCE_STATS}'s sample maps, its
     * processor of every core, its memory in use of all of it and the bytes its real cards moved. openData is the
     * server's id; an administrator's alone, as the server's kept figures are, admitted at open and at every
     * revalidation.
     */
    public static final Channel<Object, Object> SERVER_STATS = Channel.builder()
        .identifier(HohenheimIds.id("server_stats"))
        .requiresLogin()
        .build();

    private HohenheimChannels() {
    }

    /** Force class loading so the channels register before any open frame arrives. */
    public static void init() {
    }
}
