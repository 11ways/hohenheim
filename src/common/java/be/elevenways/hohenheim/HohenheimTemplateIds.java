package be.elevenways.hohenheim;

import be.elevenways.protoblast.common.registry.Identifier;

/**
 * Canonical Hawkeye template identifiers Hohenheim's Java code renders.
 *
 * AIDEV-NOTE: template ids keep the project token and dashed paths (hawkeye:template is an ANY registry), so they are
 * spelled with Identifier.of here, the one class the literal-namespace guard exempts for them. Every id is a literal
 * constant: a bundle links a template when a class it reaches, or the server serving it, reads its constant.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class HohenheimTemplateIds {

    /** The proxy's branded error page. */
    public static final Identifier ERROR_PAGE = Identifier.of("hohenheim", "hohenheim/error");

    // Admin pages under cms/.
    public static final Identifier ACCESS_LIST_RULES = Identifier.of("hohenheim", "cms/access-list-rules");
    public static final Identifier DATABASE_CREDENTIALS = Identifier.of("hohenheim", "cms/database-credentials");
    public static final Identifier DATABASE_RESTORE = Identifier.of("hohenheim", "cms/database-restore");
    public static final Identifier DNS_ZONE_FILE = Identifier.of("hohenheim", "cms/dns-zone-file");
    public static final Identifier DNS_ZONE_RECORDS = Identifier.of("hohenheim", "cms/dns-zone-records");
    public static final Identifier DNS_ZONE_REMOTE_RECORDS = Identifier.of("hohenheim", "cms/dns-zone-remote-records");
    public static final Identifier INBOX = Identifier.of("hohenheim", "cms/inbox");
    public static final Identifier INSTANCE_CONSOLE = Identifier.of("hohenheim", "cms/instance-console");
    public static final Identifier INSTANCE_DEPLOYMENTS = Identifier.of("hohenheim", "cms/instance-deployments");
    public static final Identifier INSTANCE_DEVICES = Identifier.of("hohenheim", "cms/instance-devices");
    public static final Identifier INSTANCE_EXEC = Identifier.of("hohenheim", "cms/instance-exec");
    public static final Identifier INSTANCE_FILES = Identifier.of("hohenheim", "cms/instance-files");
    public static final Identifier INSTANCE_FRAMEBUFFER = Identifier.of("hohenheim", "cms/instance-framebuffer");
    public static final Identifier INSTANCE_FROM_TEMPLATE = Identifier.of("hohenheim", "cms/instance-from-template");
    public static final Identifier PUT_ONLINE = Identifier.of("hohenheim", "cms/put-online");
    public static final Identifier PROJECT_ALLOWANCE = Identifier.of("hohenheim", "cms/project-allowance");
    public static final Identifier PROJECT_ADDRESS = Identifier.of("hohenheim", "cms/project-address");
    public static final Identifier INSTANCE_MIGRATE = Identifier.of("hohenheim", "cms/instance-migrate");
    public static final Identifier INSTANCE_PROVISIONING = Identifier.of("hohenheim", "cms/instance-provisioning");
    public static final Identifier INSTANCE_VARIABLES = Identifier.of("hohenheim", "cms/instance-variables");
    public static final Identifier INSTANCE_BACKUPS = Identifier.of("hohenheim", "cms/instance-backups");
    /** A Borg backup's Files tab (board FO144 4d to 4f). */
    public static final Identifier BACKUP_FILES = Identifier.of("hohenheim", "cms/backup-files");
    public static final Identifier INSTANCE_SCHEDULE_STEPS = Identifier.of("hohenheim", "cms/instance-schedule-steps");
    public static final Identifier INSTANCE_SHELL = Identifier.of("hohenheim", "cms/instance-shell");
    public static final Identifier INSTANCE_STATS = Identifier.of("hohenheim", "cms/instance-stats");
    public static final Identifier INSTANCE_PLAY = Identifier.of("hohenheim", "cms/instance-play");
    public static final Identifier INSTANCE_STARTUP = Identifier.of("hohenheim", "cms/instance-startup");
    public static final Identifier INSTANCE_NETWORK = Identifier.of("hohenheim", "cms/instance-network");
    public static final Identifier HOST_MEDIA = Identifier.of("hohenheim", "cms/server-media");
    public static final Identifier SITE_DEV_SESSIONS = Identifier.of("hohenheim", "cms/site-dev-sessions");
    public static final Identifier SITE_ACCESS_LOG = Identifier.of("hohenheim", "cms/site-access-log");
    public static final Identifier RECORD_TRAFFIC = Identifier.of("hohenheim", "cms/record-traffic");
    /** An address's Uptime tab: the checks from outside. */
    public static final Identifier RECORD_UPTIME = Identifier.of("hohenheim", "cms/record-uptime");
    public static final Identifier PROTECTED_PATH_SIGNED_LINK = Identifier.of("hohenheim",
        "cms/protected-path-signed-link");
    public static final Identifier TRAFFIC_REPORT = Identifier.of("hohenheim", "cms/traffic-report");
    public static final Identifier TRAFFIC_ACTIVITY = Identifier.of("hohenheim", "cms/traffic-activity");
    public static final Identifier TRAFFIC_TV = Identifier.of("hohenheim", "cms/traffic-tv");
    public static final Identifier TRAFFIC_MAP = Identifier.of("hohenheim", "cms/traffic-map");
    public static final Identifier TRAFFIC_MAP_TV = Identifier.of("hohenheim", "cms/traffic-map-tv");
    /** A server's own screen (ServerScreenPages): Traffic, an app's screen, a looping video, or words. */
    public static final Identifier SCREEN_TRAFFIC = Identifier.of("hohenheim", "cms/screen-traffic");
    public static final Identifier SCREEN_APP = Identifier.of("hohenheim", "cms/screen-app");
    public static final Identifier SCREEN_VIDEO = Identifier.of("hohenheim", "cms/screen-video");
    public static final Identifier SCREEN_WORDS = Identifier.of("hohenheim", "cms/screen-words");
    /** A server's own screen showing the server itself (board FO163), in the look chosen for it. */
    public static final Identifier SCREEN_ITSELF = Identifier.of("hohenheim", "cms/screen-itself");
    /** The tab where a server's screen is chosen (ServerScreenActions). */
    public static final Identifier SERVER_SCREEN_CHOICE = Identifier.of("hohenheim", "cms/server-screen-choice");
    public static final Identifier SPAMSERVICE_OVERVIEW = Identifier.of("hohenheim", "cms/spamservice-overview");
    public static final Identifier SPAMSERVICE_REPUTATION = Identifier.of("hohenheim", "cms/spamservice-reputation");
    public static final Identifier SPAMSERVICE_SAMPLE_ANALYSIS =
        Identifier.of("hohenheim", "cms/spamservice-sample-analysis");
    /** The part Settings, Abuse protection draws: the spam service this Hohenheim uses. */
    public static final Identifier SPAMSERVICE_CHOICE = Identifier.of("hohenheim", "cms/spamservice-choice");
    public static final Identifier STACK_DEPLOYMENTS = Identifier.of("hohenheim", "cms/stack-deployments");
    public static final Identifier STACK_SERVICES = Identifier.of("hohenheim", "cms/stack-services");
    public static final Identifier TEMPLATE_IMPORT = Identifier.of("hohenheim", "cms/template-import");

    // Dashboard and overview widget display templates (HohenheimWidgets).
    public static final Identifier WIDGET_ATTENTION = Identifier.of("hohenheim", "cms/widget-attention");
    public static final Identifier WIDGET_ONBOARDING = Identifier.of("hohenheim", "cms/widget-onboarding");
    public static final Identifier WIDGET_ONBOARDING_CHECKLIST =
        Identifier.of("hohenheim", "cms/widget-onboarding-checklist");
    public static final Identifier WIDGET_HOST_STATE = Identifier.of("hohenheim", "cms/widget-host-state");
    public static final Identifier WIDGET_HOST_TRUST = Identifier.of("hohenheim", "cms/widget-host-trust");
    public static final Identifier WIDGET_HOST_PREFLIGHT = Identifier.of("hohenheim", "cms/widget-host-preflight");
    public static final Identifier WIDGET_HOST_WORKLOADS = Identifier.of("hohenheim", "cms/widget-host-workloads");
    public static final Identifier WIDGET_INSTANCE_ENDPOINTS =
        Identifier.of("hohenheim", "cms/widget-instance-endpoints");
    public static final Identifier WIDGET_COMPUTER_BACKUPS =
        Identifier.of("hohenheim", "cms/widget-computer-backups");
    public static final Identifier WIDGET_SERVER_BACKUPS =
        Identifier.of("hohenheim", "cms/widget-server-backups");
    public static final Identifier WIDGET_INSTANCE_LIVE_USAGE =
        Identifier.of("hohenheim", "cms/widget-instance-live-usage");
    public static final Identifier WIDGET_INSTANCE_LIVE_FIGURE =
        Identifier.of("hohenheim", "cms/widget-instance-live-figure");
    public static final Identifier WIDGET_APP_ADDRESSES = Identifier.of("hohenheim", "cms/widget-app-addresses");
    /** Both game package cards draw through this one template; the widget type only names the card. */
    public static final Identifier WIDGET_GAME_CARD = Identifier.of("hohenheim", "cms/widget-game-card");
    public static final Identifier INSTANCE_TEMPLATE_GAME_PAGE = Identifier.of("hohenheim", "cms/template-game-page");
    public static final Identifier WIDGET_GAME_LISTS = Identifier.of("hohenheim", "cms/widget-game-lists");
    public static final Identifier WIDGET_APP_PROTECTION = Identifier.of("hohenheim", "cms/widget-app-protection");
    public static final Identifier WIDGET_APPS = Identifier.of("hohenheim", "cms/widget-apps");
    public static final Identifier WIDGET_STAT = Identifier.of("hohenheim", "cms/widget-stat");
    public static final Identifier WIDGET_TENANT_USAGE = Identifier.of("hohenheim", "cms/widget-tenant-usage");
    public static final Identifier WIDGET_JOIN_CODE = Identifier.of("hohenheim", "cms/widget-join-code");
    public static final Identifier WIDGET_REMEMBERED = Identifier.of("hohenheim", "cms/widget-remembered");
    public static final Identifier WIDGET_RESTORED_SERVER =
        Identifier.of("hohenheim", "cms/widget-restored-server");
    public static final Identifier WIDGET_SERVER_PEOPLE = Identifier.of("hohenheim", "cms/widget-server-people");
    public static final Identifier WIDGET_HOST_DRIVES = Identifier.of("hohenheim", "cms/widget-host-drives");
    public static final Identifier WIDGET_HOST_DEVICES = Identifier.of("hohenheim", "cms/widget-host-devices");
    /** A server's temperatures and fans under its drives (board FO187, CoolingView). */
    public static final Identifier WIDGET_HOST_COOLING = Identifier.of("hohenheim", "cms/widget-host-cooling");
    public static final Identifier WIDGET_HOST_NETWORKS = Identifier.of("hohenheim", "cms/widget-host-networks");
    /** A linked server's page of the names its master remembers of one kind. */
    public static final Identifier LINKED_SERVER_REMEMBERED =
        Identifier.of("hohenheim", "cms/linked-server-remembered");
    /** What a server is doing now and over a span, the part at the top of its Overview (UsageView). */
    public static final Identifier WIDGET_SERVER_USAGE = Identifier.of("hohenheim", "cms/widget-server-usage");

    // List-cell partials; a column names one through its renderer.
    public static final Identifier CELL_STATE_LINE = Identifier.of("hohenheim", "cms/cell/state-line");
    public static final Identifier CELL_HOST_STATUS = Identifier.of("hohenheim", "cms/cell/host-status");
    public static final Identifier CELL_SYSTEM_WORD = Identifier.of("hohenheim", "cms/cell/system-word");
    public static final Identifier CELL_SEEN_BY = Identifier.of("hohenheim", "cms/cell/seen-by");
    public static final Identifier CELL_USAGE = Identifier.of("hohenheim", "cms/cell/usage");
    public static final Identifier CELL_MANAGED_BY = Identifier.of("hohenheim", "cms/cell/managed-by");
    public static final Identifier CELL_INSTALL_STATE = Identifier.of("hohenheim", "cms/cell/install-state");
    public static final Identifier CELL_SITE_HOSTNAMES = Identifier.of("hohenheim", "cms/cell/site-hostnames");
    public static final Identifier CELL_SITE_UPSTREAM = Identifier.of("hohenheim", "cms/cell/site-upstream");
    public static final Identifier CELL_LIVE_FIGURE = Identifier.of("hohenheim", "cms/cell/live-figure");
    public static final Identifier CELL_GAME_PLAYER = Identifier.of("hohenheim", "cms/cell/game-player");
    public static final Identifier CELL_GAME_PLAYER_MENU = Identifier.of("hohenheim", "cms/cell/game-player-menu");
    public static final Identifier CELL_GAME_PLAYER_FACT = Identifier.of("hohenheim", "cms/cell/game-player-fact");
    public static final Identifier CELL_OUTSIDE = Identifier.of("hohenheim", "cms/cell/outside");
    public static final Identifier CELL_STATE_WORDS = Identifier.of("hohenheim", "cms/cell/state-words");
    /** A network of one's own's one page (NetworkPage). */
    public static final Identifier NETWORK_PAGE = Identifier.of("hohenheim", "cms/network-page");
    /** Settings, VPN: the one VPN connection (board FO154 frame 6). */
    public static final Identifier VPN_CONNECTION = Identifier.of("hohenheim", "cms/vpn-connection");
    /** A shared folder's one page (SharedFolderPage, board FO153 screen 3). */
    public static final Identifier SHARED_FOLDER_PAGE = Identifier.of("hohenheim", "cms/shared-folder-page");
    /** A server's shared folders on its overview (board FO153 screen 1). */
    public static final Identifier WIDGET_HOST_SHARED_FOLDERS = Identifier.of("hohenheim",
        "cms/widget-host-shared-folders");
    /** A Borg repository's page (board FO144 3a to 3c). */
    public static final Identifier WIDGET_BORG_STORAGE = Identifier.of("hohenheim", "cms/widget-borg-storage");
    /** Share on a shared folder's page: the person, what he may, and who may open it, each Take away (FO183 screen 4). */
    public static final Identifier SHARE_FOLDER_INPUT = Identifier.of("hohenheim", "cms/share-folder-input");
    /** Make a file password from a shared folder's page: for whom, the computer, what it may (FO183 screen 3). */
    public static final Identifier FILE_PASSWORD_INPUT = Identifier.of("hohenheim", "cms/file-password-input");
    /** Open it by NFS from a shared folder's page: to which computers, what they may, what that trusts (FO183 screen 6). */
    public static final Identifier NFS_OPEN_INPUT = Identifier.of("hohenheim", "cms/nfs-open-input");
    public static final Identifier LOCAL_NETWORK_PAGE = Identifier.of("hohenheim", "cms/local-network-page");
    public static final Identifier CELL_INSIDE_ANSWER = Identifier.of("hohenheim", "cms/cell/inside-answer");
    public static final Identifier SERVER_SPEED = Identifier.of("hohenheim", "cms/server-speed");
    public static final Identifier SERVER_SYSTEM = Identifier.of("hohenheim", "cms/server-system");
    public static final Identifier SERVER_PACKAGES = Identifier.of("hohenheim", "cms/server-packages");
    public static final Identifier RECOVERY_SHEET = Identifier.of("hohenheim", "cms/recovery-sheet");
    public static final Identifier SERVER_SSH_KEYS = Identifier.of("hohenheim", "cms/server-ssh-keys");
    /** Two machines beside each other under the speed view's list (SpeedParts, board FO178 screen 2). */
    public static final Identifier SPEED_PAIR = Identifier.of("hohenheim", "cms/speed-pair");
    /** A machine of the speed view: its name, its quiet hardware line and its marks as badges. */
    public static final Identifier CELL_SPEED_MACHINE = Identifier.of("hohenheim", "cms/cell/speed-machine");
    /** What is known of a machine of the speed view in words, the Measured column's second line. */
    public static final Identifier CELL_SPEED_KNOWN = Identifier.of("hohenheim", "cms/cell/speed-known");
    /** A pool's own page (DiskPoolPage, board FO184 screens 3, 4 and 5). */
    public static final Identifier DISK_POOL_PAGE = Identifier.of("hohenheim", "cms/disk-pool-page");
    /** Making a pool (MakePoolPage, board FO184 screens 1 and 2). */
    public static final Identifier MAKE_POOL = Identifier.of("hohenheim", "cms/make-pool");

    private HohenheimTemplateIds() {
    }
}
