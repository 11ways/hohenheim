package be.elevenways.hohenheim;

/**
 * The one declaring home of every route slug Hohenheim spells: its two panels, their entries, sidebar clusters and
 * record tabs.
 *
 * AIDEV-NOTE: a constant is named after its value (upper case, dashes as underscores), so a slug has exactly one
 * spelling and a name says what the URL reads. Entries and clusters share one namespace per panel; a record tab is
 * local to the record it sits on, so tabs live in {@link Tab} and may repeat across records ("deployments"). Every
 * route, tab and entry declaration reads a constant here, never a literal and never a per-class alias. It lives
 * in common so endpoint paths, sources and the server panels read the same declaration. Framework slugs (the record
 * overview, settings, task admin) stay their owners'.
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
public final class HohenheimSlugs {

    /** The operator panel, served at /admin. */
    public static final String ADMIN = "admin";

    /** The delegated tenant panel, served at /manage. */
    public static final String MANAGE = "manage";

    public static final String ACCESS_LISTS = "access-lists";
    public static final String ACCESS_RULES = "access-rules";
    public static final String APPS = "apps";
    public static final String AUTH_PROVIDERS = "auth-providers";
    public static final String BACKUP_TARGETS = "backup-targets";
    public static final String BANS = "bans";
    public static final String SSH_SIGN_INS = "ssh-sign-ins";
    public static final String SSH_PROGRAMS = "ssh-programs";
    public static final String SSH_TRAP = "ssh-trap";
    public static final String SSH_TRAP_LINES = "ssh-trap-lines";
    public static final String SSH_TRAP_TRIES = "ssh-trap-tries";
    public static final String BUILD_HOOKS = "build-hooks";
    public static final String BUILDS = "builds";
    public static final String CERTIFICATES = "certificates";
    public static final String DASHBOARD = "dashboard";
    public static final String DATABASE_DUMPS = "database-dumps";
    public static final String FILE_BACKUPS = "file-backups";
    public static final String DATABASE_ENGINES = "database-engines";
    public static final String DATABASES = "databases";
    public static final String DNS_PEERS = "dns-peers";
    public static final String DNS_RECORDS = "dns-records";
    public static final String DNS_ZONE_PEERS = "dns-zone-peers";
    public static final String DNS_ZONES = "dns-zones";
    public static final String DOMAINS = "domains";
    public static final String ENVIRONMENT_VARIABLES = "environment-variables";
    public static final String ENVIRONMENTS = "environments";
    public static final String GAME_DOMAINS = "game-domains";
    /** The Players tab's main card: the rows of a game package's main lists (who is online, who is banned). */
    public static final String GAME_PLAYERS = "game-players";
    /** The Players tab's card beside it: the rows of the package's side list (the whitelist). */
    public static final String GAME_PLAYERS_SIDE = "game-players-side";
    public static final String GAME_PROXY_BACKENDS = "game-proxy-backends";
    public static final String GIT_PROVIDERS = "git-providers";
    /** The hosts list: the machines apps run on (HostModel, its table still "servers"). */
    public static final String HOSTS = "hosts";
    public static final String INBOX = "inbox";
    public static final String INSTANCE_BACKUPS = "instance-backups";
    public static final String INSTANCE_DATABASES = "instance-databases";
    public static final String INSTANCE_DEVICES = "instance-devices";
    public static final String INSTANCE_FILES = "instance-files";
    public static final String INSTANCE_QUOTAS = "instance-quotas";
    public static final String INSTANCE_SCHEDULE_RUNS = "instance-schedule-runs";
    public static final String INSTANCE_SCHEDULE_STEPS = "instance-schedule-steps";
    public static final String INSTANCE_SCHEDULES = "instance-schedules";
    public static final String INSTANCE_SNAPSHOTS = "instance-snapshots";
    public static final String INSTANCE_TEMPLATE_DATABASES = "instance-template-databases";
    public static final String INSTANCE_TEMPLATE_FILES = "instance-template-files";
    public static final String INSTANCE_TEMPLATE_VARIABLES = "instance-template-variables";
    public static final String INSTANCE_TEMPLATE_VOLUMES = "instance-template-volumes";
    public static final String INSTANCE_TEMPLATES = "instance-templates";
    public static final String INSTANCE_TEMPLATES_IMPORT = "instance-templates-import";
    public static final String INSTANCE_VARIABLES = "instance-variables";
    public static final String INSTANCE_VOLUMES = "instance-volumes";
    public static final String INSTANCES = "instances";
    public static final String INSTANCES_FROM_TEMPLATE = "instances-from-template";
    public static final String NOTIFICATIONS = "notifications";
    public static final String PREVIEWS = "previews";
    public static final String PROJECT_ADDRESSES = "project-addresses";
    public static final String PROJECT_MEMBERS = "project-members";
    public static final String PROJECT_INVITATIONS = "project-invitations";
    public static final String PROJECTS = "projects";
    public static final String PROTECTED_PATHS = "protected-paths";
    public static final String PUT_ONLINE = "put-online";
    public static final String RECONCILE_FINDINGS = "reconcile-findings";
    public static final String REDIRECTS = "redirects";
    public static final String RELEASED_CLAIMS = "released-claims";
    public static final String RELEASES = "releases";
    public static final String RUNTIME_IMAGES = "runtime-images";
    /** The Servers list: this Hohenheim and every Hohenheim it is linked to (LinkedServerModel). */
    public static final String SERVERS = "servers";
    public static final String SITES = "sites";
    public static final String SPAMSERVICE = "spamservice";
    /** Where the spam service operations stand; never in the menu, it stands under the settings page. */
    public static final String SPAMSERVICE_CHOICE = "spamservice-choice";
    /** How fast every machine is, side by side (board FO178 screen 2): a view beside the Servers list. */
    public static final String SPEED = "speed";
    public static final String SPAMSERVICE_CLIENTS = "spamservice-clients";
    public static final String SPAMSERVICE_KEYS = "spamservice-keys";
    public static final String SPAMSERVICE_REPUTATION = "spamservice-reputation";
    public static final String SPAMSERVICE_SAMPLES = "spamservice-samples";
    public static final String SPAMSERVICE_SECURITY_EVENTS = "spamservice-security-events";
    public static final String SPAMSERVICE_WORDS = "spamservice-words";
    public static final String STACK_FILES = "stack-files";
    public static final String STACK_SERVICES = "stack-services";
    public static final String STACKS = "stacks";
    /** The administrator's one Storages list: the settings' storages beside the storage records. */
    public static final String STORAGES = "storages";
    /** The server's Traffic report: every site's requests at once. */
    public static final String TRAFFIC = "traffic";
    /** The server's Traffic page's Activity tab: the live picture of every site's requests. */
    public static final String TRAFFIC_ACTIVITY = "traffic-activity";
    /** The server's Traffic page's World map tab: where every site's requests come from, live. */
    public static final String TRAFFIC_MAP = "traffic-map";
    /** The networks of one's own: each listed on its server's overview (NetworkModel). */
    public static final String NETWORKS = "networks";
    /** The apps on a network of one's own: under its network's Apps tab (NetworkMemberModel). */
    public static final String NETWORK_MEMBERS = "network-members";
    /** The shared folders: each under its server's overview (SharedFolderModel). */
    public static final String SHARED_FOLDERS = "shared-folders";
    /** The apps using a shared folder: on each app's Folders tab (SharedFolderUseModel). */
    public static final String SHARED_FOLDER_USES = "shared-folder-uses";
    /** The openings of a shared folder by NFS: on its page (NfsOpeningModel). */
    public static final String NFS_OPENINGS = "nfs-openings";
    /** The one VPN connection, a tab under Settings beside Git connections (board FO154 frame 6). */
    public static final String VPN = "vpn";
    /** A server's local network: its page is the first row of its server's Networks card (LocalNetworkModel). */
    public static final String LOCAL_NETWORKS = "local-networks";
    /** The names added by hand to a local network: on its page (NetworkNameModel). */
    public static final String NETWORK_NAMES = "network-names";

    /** The names added by hand to a network of one's own: on its page (NetworkNameModel). */
    public static final String OWN_NETWORK_NAMES = "own-network-names";

    /** The names a server keeps pointing at its own address: a related page of Servers (DynamicDnsNameModel). */
    public static final String DYNAMIC_DNS_NAMES = "dynamic-dns-names";

    /** A server's disk pools: each opened from its server's drives (DiskPoolModel, board FO184). */
    public static final String DISK_POOLS = "disk-pools";

    private HohenheimSlugs() {
    }

    /** The sidebar clusters: each is the row's URL, which lands on the first member the viewer may open. */
    public static final class Cluster {

        public static final String CLUSTER = "cluster";
        public static final String ACCESS = "access";
        public static final String CONFIGURE = "configure";
        public static final String DOMAIN_NAMES = "domain-names";
        public static final String LOG = "log";
        public static final String TEAM = "team";

        private Cluster() {
        }
    }

    /** The record tabs, each local to the record it sits on. */
    public static final class Tab {

        public static final String ADDRESS = "address";
        public static final String ACCESS_LOG = "access-log";
        public static final String ANALYSIS = "analysis";
        public static final String BACKUPS = "backups";
        /** One backup of an app browsed, out of the strip, under Backups (BackupFilesTab.UnderApp). */
        public static final String BACKUP_FILES = "backup-files";
        public static final String BUILD_HOOKS = "build-hooks";
        public static final String CONSOLE = "console";
        public static final String CONTENTS = "contents";
        public static final String CREDENTIALS = "credentials";
        public static final String DATABASES = "databases";
        public static final String DEPLOYMENTS = "deployments";
        public static final String DEV_SESSIONS = "dev-sessions";
        public static final String DEVICES = "devices";
        public static final String ENVIRONMENTS = "environments";
        public static final String EXEC = "exec";
        public static final String FILES = "files";
        public static final String FRAMEBUFFER = "framebuffer";
        public static final String INSTALL_MEDIA = "install-media";
        /** A server's own screen: what it shows, chosen (ServerScreenActions). */
        public static final String SCREEN = "screen";
        public static final String SPEED = "speed";
        public static final String SYSTEM = "system";
        public static final String SSH_KEYS = "ssh-keys";
        public static final String RECOVERY_SHEET = "recovery-sheet";
        public static final String GAME_PAGE = "game-page";
        public static final String KEYS = "keys";
        public static final String MEMBERS = "members";
        public static final String NETWORK = "network";
        public static final String MIGRATE = "migrate";
        public static final String PLAY = "play";
        public static final String PLAYERS = "players";
        public static final String PROVISIONING = "provisioning";
        public static final String PROXY_BACKENDS = "proxy-backends";
        public static final String QUERIES = "queries";
        public static final String RECORDS = "records";
        public static final String RESTORE = "restore";
        public static final String RULES = "rules";
        public static final String SECONDARIES = "secondaries";
        public static final String SERVICES = "services";
        public static final String SHELL = "shell";
        public static final String SIGNED_LINK = "signed-link";
        public static final String STATS = "stats";
        public static final String STARTUP = "startup";
        public static final String STEPS = "steps";
        public static final String TRAFFIC = "traffic";
        /** An address's checks from outside. */
        public static final String UPTIME = "uptime";
        /** A project's "What it may use". */
        public static final String USE = "use";
        public static final String VARIABLES = "variables";
        public static final String VOLUMES = "volumes";
        public static final String ZONEFILE = "zonefile";
        /** A network's own page: its facts, its apps and what goes in and out (board FO154 screen 3). */
        public static final String SUMMARY = "summary";

        private Tab() {
        }
    }
}
