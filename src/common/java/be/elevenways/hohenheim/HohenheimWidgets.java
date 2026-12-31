package be.elevenways.hohenheim;

import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.widget.common.WidgetRegistry;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Set;

/**
 * The declaring home of hohenheim's own widget types, registered at class-load.
 *
 * AIDEV-NOTE: each id below is STORED in widget trees; renaming one orphans every stored tree
 * that places it. App-local because the markup is about hohenheim's own evidence and nothing
 * generic renders it; "the page is a tree" never meant "every card is a built-in".
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
@BlastAutoLoad
public final class HohenheimWidgets {

    /**
     * Dashboard attention panel: operational states that need an operator (error certificates,
     * down/degraded sites, failed databases, failed latest deploys, failed task runs).
     */
    public static final DisplayWidget ATTENTION = register("attention", HohenheimTemplateIds.WIDGET_ATTENTION,
        HohenheimMicrocopy.DASHBOARD.of("attention"), "bell");

    /** First-run guidance shown while the installation has no sites. */
    public static final DisplayWidget ONBOARDING = register("onboarding", HohenheimTemplateIds.WIDGET_ONBOARDING,
        HohenheimMicrocopy.DASHBOARD.of("onboarding"), "rocket");

    /**
     * Dashboard readiness checklist: the ordered steps between a fresh install and a deployed
     * workload, each one derived from the REAL gate rather than restating it. The dashboard omits
     * the whole band once the first app is online (or every step is done), so it retires itself.
     */
    public static final DisplayWidget ONBOARDING_CHECKLIST = register("onboarding_checklist",
        HohenheimTemplateIds.WIDGET_ONBOARDING_CHECKLIST,
        HohenheimMicrocopy.ONBOARDING_CHECKLIST.of("checklist_title"), "list-check");

    /**
     * The host's live contact state: a status dot, the state word and the last-contact relative time.
     *
     * AIDEV-NOTE: deliberately NOT folded into {@code zenit:status}. That widget renders
     * BADGES, and this cell's whole point is that it is not one -- the dot carries the verdict and
     * the relative time carries when it was last true. Reducing it to a pill would drop the
     * timestamp, which is the half an operator reads.
     */
    public static final DisplayWidget HOST_STATE = register("host_state", HohenheimTemplateIds.WIDGET_HOST_STATE,
        HohenheimMicrocopy.SERVER_OVERVIEW.of("state"), "tower-broadcast");

    /**
     * Per-lane trust state: the pinned fingerprint, what the machine offers now, and this controller's own client
     * material.
     */
    public static final DisplayWidget HOST_TRUST = register("host_trust", HohenheimTemplateIds.WIDGET_HOST_TRUST,
        HohenheimMicrocopy.SERVER_OVERVIEW.of("trust_ssh"), "key");

    /** The stored preflight report: kernel-truth isolation, every check with its own stamp, and the measured facts. */
    public static final DisplayWidget HOST_PREFLIGHT = register("host_preflight",
        HohenheimTemplateIds.WIDGET_HOST_PREFLIGHT,
        HohenheimMicrocopy.SERVER_OVERVIEW.of("preflight_report"), "stethoscope");

    /** Everything this host carries: the same three populations that block cordon, drain and delete. */
    public static final DisplayWidget HOST_WORKLOADS = register("host_workloads",
        HohenheimTemplateIds.WIDGET_HOST_WORKLOADS,
        HohenheimMicrocopy.SERVER_OVERVIEW.of("workloads"), "cubes");

    /** Every port claim an instance holds, joined to its host's declared address. */
    public static final DisplayWidget INSTANCE_ENDPOINTS = register("instance_endpoints",
        HohenheimTemplateIds.WIDGET_INSTANCE_ENDPOINTS,
        HohenheimMicrocopy.INSTANCE_OVERVIEW.of("endpoint"), "plug");

    /** Whether a server takes the backups of other computers. */
    public static final DisplayWidget SERVER_BACKUPS = register("server_backups",
        HohenheimTemplateIds.WIDGET_SERVER_BACKUPS, HohenheimMicrocopy.COMPUTER_BACKUPS.of("server_card"), "laptop");

    /** The page of a place one computer backs up into. */
    public static final DisplayWidget COMPUTER_BACKUPS = register("computer_backups",
        HohenheimTemplateIds.WIDGET_COMPUTER_BACKUPS, HohenheimMicrocopy.COMPUTER_BACKUPS.of("backups"), "laptop");

    /**
     * An instance's live memory and CPU on its overview: the element that draws them holds the live stats link while
     * the overview is open, so the page reads on its own instead of only while a Metrics tab is open somewhere.
     */
    public static final DisplayWidget INSTANCE_LIVE_USAGE = register("instance_live_usage",
        HohenheimTemplateIds.WIDGET_INSTANCE_LIVE_USAGE,
        HohenheimMicrocopy.APP_OVERVIEW.of("resources"), "gauge");

    /**
     * A service's live figure ("8 of 20 players online") on its overview: the element that says it holds the live
     * figure link while the overview is open.
     */
    public static final DisplayWidget INSTANCE_LIVE_FIGURE = register("instance_live_figure",
        HohenheimTemplateIds.WIDGET_INSTANCE_LIVE_FIGURE,
        HohenheimMicrocopy.INSTANCE.of("live_figure"), "users");

    /** An app's addresses with whether HTTPS works for each: the body of the overview's Addresses card. */
    public static final DisplayWidget APP_ADDRESSES = register("app_addresses",
            HohenheimTemplateIds.WIDGET_APP_ADDRESSES,
        HohenheimMicrocopy.APP_OVERVIEW.of("addresses"), "globe");

    /** An app's protected paths, an open one said as open: the body of the overview's Protection card. */
    public static final DisplayWidget APP_PROTECTION = register("app_protection",
        HohenheimTemplateIds.WIDGET_APP_PROTECTION,
        HohenheimMicrocopy.APP_OVERVIEW.of("protection"), "lock");

    /** The dashboard's Apps band: each app with what it is, where, and whether HTTPS works. */
    public static final DisplayWidget APPS = register("apps", HohenheimTemplateIds.WIDGET_APPS,
        HohenheimMicrocopy.DASHBOARD.of("apps"), "cubes");

    /**
     * The admin dashboard's count tile: a count with the line saying what it holds, which the framework's
     * record-count tile cannot say (an app is a reading, not a record; "2 of 3" is no count of one source).
     */
    public static final DisplayWidget STAT = register("stat", HohenheimTemplateIds.WIDGET_STAT,
        HohenheimMicrocopy.DASHBOARD.of("stat_tile"), "gauge");

    /** The /manage landing's usage card: each capped budget of the tenant against its cap. */
    public static final DisplayWidget TENANT_USAGE = register("tenant_usage", HohenheimTemplateIds.WIDGET_TENANT_USAGE,
        HohenheimMicrocopy.TENANT_USAGE.of("title"), "gauge");

    /** A join code just issued, shown once inside the Servers page's card that lets another Hohenheim manage it. */
    public static final DisplayWidget JOIN_CODE = register("join_code", HohenheimTemplateIds.WIDGET_JOIN_CODE,
        HohenheimMicrocopy.LINKED_SERVER.of("linked_server_join_code"), "key");

    /** What a master remembers of a linked server: each kind with how many records it keeps, opening their names. */
    public static final DisplayWidget REMEMBERED = register("remembered", HohenheimTemplateIds.WIDGET_REMEMBERED,
        HohenheimMicrocopy.LINKED_SERVER.of("linked_server_remembered"), "database");

    /** What differs with a linked server that was put back to an earlier state, and the button taking in what it has. */
    public static final DisplayWidget RESTORED_SERVER = register("restored_server",
        HohenheimTemplateIds.WIDGET_RESTORED_SERVER,
        HohenheimMicrocopy.LINKED_SERVER.of("linked_server_go_on"), "clock-rotate-left");

    /** Who sees a linked server, and the way to change it. */
    public static final DisplayWidget SERVER_PEOPLE = register("server_people",
        HohenheimTemplateIds.WIDGET_SERVER_PEOPLE,
        HohenheimMicrocopy.LINKED_SERVER.of("linked_server_who_sees_title"), "users");

    /** A game package's players card on the Play tab: who is online, each with the package's actions in a menu. */
    public static final DisplayWidget GAME_PLAYERS = register("game_players", HohenheimTemplateIds.WIDGET_GAME_CARD,
        HohenheimMicrocopy.INSTANCE_PLAY.of("game_players_card"), "users");

    /** A game package's facts card on the Play tab: each fact's label and its value while the server answers. */
    public static final DisplayWidget GAME_FACTS = register("game_facts", HohenheimTemplateIds.WIDGET_GAME_CARD,
        HohenheimMicrocopy.INSTANCE_PLAY.of("game_facts_card"), "list");

    /** The head of an app's Players tab: how many are online, or quietly why none can be listed, and each list's field. */
    public static final DisplayWidget GAME_LISTS = register("game_lists", HohenheimTemplateIds.WIDGET_GAME_LISTS,
        HohenheimMicrocopy.INSTANCE_PLAY.of("players_tab"), "users");

    /** The widgets a game package's cards may name; a card naming another is refused when the package is saved. */
    public static final Set<Identifier> GAME_CARDS = Set.of(GAME_PLAYERS.id(), GAME_FACTS.id());

    /** A server's drives (board FO146 screen 1): bay, size, model, serial, what each holds and its health once. */
    public static final DisplayWidget HOST_DRIVES = register("host_drives", HohenheimTemplateIds.WIDGET_HOST_DRIVES,
        HohenheimMicrocopy.SERVER_OVERVIEW.of("drives_heading"), "hard-drive");

    /** A server's temperatures and fans under its drives (board FO187): each against its limit, what each fan cools. */
    public static final DisplayWidget HOST_COOLING = register("host_cooling", HohenheimTemplateIds.WIDGET_HOST_COOLING,
        HohenheimMicrocopy.SERVER_OVERVIEW.of("cooling_heading"), "gauge-high");

    /** A server's devices under its drives (board FO157 screen 1): kind, model, place and who holds each. */
    public static final DisplayWidget HOST_DEVICES = register("host_devices", HohenheimTemplateIds.WIDGET_HOST_DEVICES,
        HohenheimMicrocopy.SERVER_OVERVIEW.of("devices_heading"), "microchip");

    /** A server's networks of one's own (board FO154 screen 1): apps, way out, the VPN and addresses of each. */
    public static final DisplayWidget HOST_NETWORKS = register("host_networks",
        HohenheimTemplateIds.WIDGET_HOST_NETWORKS, HohenheimMicrocopy.OWN_NETWORK.of("net_plural"), "network-wired");

    /** What a server is doing now and over a span (board FO158 screen 1): its Processor, Memory, Network and Disks. */
    public static final DisplayWidget SERVER_USAGE = register("server_usage",
        HohenheimTemplateIds.WIDGET_SERVER_USAGE, HohenheimMicrocopy.USAGE.of("heading"), "gauge");

    /** A server's shared folders (board FO153 screen 1): where each lives and how many apps use it. */
    public static final DisplayWidget HOST_SHARED_FOLDERS = register("host_shared_folders",
        HohenheimTemplateIds.WIDGET_HOST_SHARED_FOLDERS, HohenheimMicrocopy.SHARED_FOLDER.of("sf_plural"),
        "folder-tree");

    /** A Borg repository's page (board FO144 3a to 3c): the repository, what it holds and uses it, and its key. */
    public static final DisplayWidget BORG_STORAGE = register("borg_storage",
        HohenheimTemplateIds.WIDGET_BORG_STORAGE, HohenheimMicrocopy.BACKUP_TARGET.of("borg"), "box-archive");

    private HohenheimWidgets() {
    }

    private static @NonNull DisplayWidget register(@NonNull String id, @NonNull Identifier template,
                                                   @NonNull Microcopy label, @NonNull String icon) {
        DisplayWidget widget = new DisplayWidget(HohenheimIds.id(id), label, Icon.of(icon), template);
        WidgetRegistry.INSTANCE.register(widget);
        return widget;
    }
}
