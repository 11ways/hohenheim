package be.elevenways.hohenheim.server;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.zenit.common.security.SystemPurpose;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * The purposes Hohenheim's system work runs under, each read once into the history action it opens.
 *
 * AIDEV-NOTE: none carries a permission, so moving a free-text system reason onto one changes no authority.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class HohenheimSystemPurposes {

    public static final @NonNull SystemPurpose BOOT = declare("boot");
    public static final @NonNull SystemPurpose SHUTDOWN = declare("shutdown");
    public static final @NonNull SystemPurpose GIT_POLL = declare("git_poll");
    public static final @NonNull SystemPurpose MOVED_GRANTS = declare("moved_grants");
    public static final @NonNull SystemPurpose GIT_WEBHOOK = declare("git_webhook");
    /** A build hook's secret URL was POSTed; the hook is named on the deploys it starts. */
    public static final @NonNull SystemPurpose BUILD_HOOK = declare("build_hook");
    public static final @NonNull SystemPurpose RELEASE_DRAIN = declare("release_drain");
    public static final @NonNull SystemPurpose DATABASE_PROVISION = declare("database_provision");
    public static final @NonNull SystemPurpose TEMPLATE_INSTALL = declare("template_install");
    public static final @NonNull SystemPurpose INSTANCE_CONSOLE = declare("instance_console");
    public static final @NonNull SystemPurpose LIVE_FIGURE = declare("live_figure");
    public static final @NonNull SystemPurpose INSTANCE_RESIZE = declare("instance_resize");
    public static final @NonNull SystemPurpose FORCE_SSL_LATCH = declare("force_ssl_latch");
    public static final @NonNull SystemPurpose ACME = declare("acme");
    public static final @NonNull SystemPurpose STACK = declare("stack");
    public static final @NonNull SystemPurpose PREVIEW_DEPLOY = declare("preview_deploy");
    /** A person's dev namespace made or moved for him: its site, its address, its DNS rows and its certificate. */
    public static final @NonNull SystemPurpose DEV_NAMESPACE = declare("dev_namespace");
    public static final @NonNull SystemPurpose BAN_WRITER = declare("ban_writer");
    /** What is usual among the SSH sign-ins of this server, and telling of one that is not. */
    public static final @NonNull SystemPurpose SSH_SIGN_INS = declare("ssh_sign_ins");
    public static final @NonNull SystemPurpose SSH_RECORDING = declare("ssh_recording");
    public static final @NonNull SystemPurpose SSH_CHECKS = declare("ssh_checks");
    /** The SSH trap's own machine, and the rows of what happened there. */
    public static final @NonNull SystemPurpose SSH_TRAP = declare("ssh_trap");
    public static final @NonNull SystemPurpose NFT_RESYNC = declare("nft_resync");
    public static final @NonNull SystemPurpose DNS_NOTIFY = declare("dns_notify");
    /** What was seen of a computer that backs up here, whose key opens its place and carries no rights. */
    public static final @NonNull SystemPurpose COMPUTER_BACKUPS = declare("computer_backups");
    /** A host probe: the heartbeat, a failure and the quarantine a changed host key stamps. */
    public static final @NonNull SystemPurpose HOST_PROBE = declare("host_probe");
    /** The DNS server thread stamping a peer link's last transfer. */
    public static final @NonNull SystemPurpose DNS_FEDERATION = declare("dns_federation");
    /** Bringing a peer that mirrors every zone up to date with this host's zones (DnsPeerMirrors). */
    public static final @NonNull SystemPurpose DNS_MIRROR = declare("dns_mirror");
    /** The scan mirroring each host's /etc/passwd into system users. */
    public static final @NonNull SystemPurpose SYSTEM_USERS = declare("system_users");
    /** An app's deploy starting a database workload it is attached to that is down. */
    public static final @NonNull SystemPurpose DATABASE_START = declare("database_start");
    /** The look at the shared folders of an app that started, once its program settled. */
    public static final @NonNull SystemPurpose FOLDER_ACCESS = declare("folder_access");
    /** A container that takes its image from an app restarted on the version its app now serves. */
    public static final @NonNull SystemPurpose IMAGE_FOLLOW = declare("image_follow");
    /** A join code redeemed by another Hohenheim: the code was the gate, and the row of its master is made. */
    public static final @NonNull SystemPurpose CLUSTER_JOIN = declare("cluster_join");
    /** A server put back to an earlier state giving up the code numbers its master says it was granted before. */
    public static final @NonNull SystemPurpose CLUSTER_CODES = declare("cluster_codes");
    /**
     * Hohenheim putting its own spam service online at boot for an install whose former child process it replaces,
     * and starting that app in the background after a choice: under its own authority, which may pick the "Spam
     * service" template no one but an administrator is offered.
     */
    public static final @NonNull SystemPurpose SPAM_SERVICE = SystemPurpose.declare(HohenheimIds.id("spam_service"),
        HohenheimSources.ADMIN_ACCESS);
    /**
     * Settling a move between servers of the cluster that a restart or a lost answer left open: the moving app taken
     * back or out of service on the server it leaves, an arrival that never finished landing taken back on the other.
     */
    public static final @NonNull SystemPurpose APP_MOVE_SETTLE = SystemPurpose.declare(
        HohenheimIds.id("app_move_settle"), HohenheimSources.ADMIN_ACCESS);
    /** The traffic a server tells its master, and the master's asking for it while somebody looks at the world map. */
    public static final @NonNull SystemPurpose LINKED_TRAFFIC = declare("linked_traffic");
    /** The checks from outside: a round's asks and the outages they move on, led here or asked by the master. */
    public static final @NonNull SystemPurpose OUTSIDE_CHECKS = declare("outside_checks");
    /** A watched thing reporting in at its route: its token was the gate. */
    public static final @NonNull SystemPurpose REPORT_IN = declare("report_in");
    /**
     * A Git connection's copy held where an app uses it: landed with a move, taken back with a landing that failed,
     * removed once no app here uses it, made this server's own when its link ends.
     */
    public static final @NonNull SystemPurpose GIT_CONNECTION_COPIES = declare("git_connection_copies");
    /** A certificate handed to an app written into it again after its renewal, and the app restarted or signalled. */
    public static final @NonNull SystemPurpose CERTIFICATE_HAND_OVER = declare("certificate_hand_over");
    /** A network's way in to the VPN kept as its tick and the VPN connection say (VpnWayIns). */
    public static final @NonNull SystemPurpose VPN_WAY_IN = declare("vpn_way_in");
    /** Copies from before releases that go before their days are over (EarlyCopies), whoever's backup led to it. */
    public static final @NonNull SystemPurpose RELEASE_COPIES = declare("release_copies");
    /** An app's task sandboxes: made, run in and destroyed for the app whose key asked, swept when idle or orphaned. */
    public static final @NonNull SystemPurpose SANDBOXES = declare("sandboxes");

    private HohenheimSystemPurposes() {
    }

    private static @NonNull SystemPurpose declare(@NonNull String name) {
        return SystemPurpose.declare(HohenheimIds.id(name));
    }
}
