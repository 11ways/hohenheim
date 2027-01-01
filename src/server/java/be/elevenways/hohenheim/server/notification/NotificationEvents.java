package be.elevenways.hohenheim.server.notification;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Event vocabulary for platform notifications. A channel with an empty subscription list
 * receives every event; otherwise only the listed ones.
 *
 * AIDEV-NOTE: this was a list of String constants PLUS a hand-maintained {@code ALL} that
 * had to repeat every one of them. Declaring the constant and forgetting the list entry
 * compiles, sends fine, and is invisible: the event simply never appears in the admin's
 * subscription picker, and {@code isKnown} then REJECTS it if anyone types it -- so a
 * channel with a subscription list can never route it. Members of an enum cannot be
 * omitted from {@code values()}, so a new event is now exactly one edit.
 */
public enum NotificationEvents {

    CERT_RENEWAL_FAILED("cert_renewal_failed"),
    CERT_EXPIRING("cert_expiring"),
    DEPLOY_FAILED("deploy_failed"),
    /**
     * A backup that stored nothing. A schedule whose backup step starts failing is told as SCHEDULE_FAILING and heard
     * as this too ({@link #heardAs}), so a channel taking it alone hears that as it did before schedules alerted.
     */
    BACKUP_FAILED("backup_failed", InstanceOperations.BACKUP.id()),
    PROCESS_CRASH_LOOP("process_crash_loop"),
    INSTANCE_CRASH_LOOP("instance_crash_loop"),
    /**
     * StackRuntime raises this on active to degraded|failed; without it here a channel
     * with a subscription list could never route it.
     */
    STACK_HEALTH("stack_health"),
    /** HostProbe raises this the first time a host stops answering, never on every retry. */
    HOST_UNREACHABLE("host_unreachable"),
    AUTO_BAN_BUDGET_EXHAUSTED("auto_ban_budget_exhausted"),
    SPAMSERVICE_OUTAGE("spamservice_outage"),
    SPAMSERVICE_RECOVERED("spamservice_recovered"),
    /** ProxyServer supervision raises this ONCE per outage, after a supervised retry also failed. */
    PROXY_LISTENER_DOWN("proxy_listener_down"),
    /**
     * Either isolation sweep found a workload it had to CONTAIN, could not repair, or could
     * not confirm. One event for both tiers: an operator subscribes to "my tenants may not
     * be isolated from each other", not to a per-runtime sweep.
     */
    WORKLOAD_ISOLATION("workload_isolation"),
    /** DnsSecondaryFreshness raises this ONCE per lag, when a secondary has been behind for the stale window. */
    DNS_SECONDARY_STALE("dns_secondary_stale"),
    /** DnsDelegationHealth raises this when a zone's delegation verdict CHANGES into a defect, never per tick. */
    DNS_DELEGATION_BROKEN("dns_delegation_broken"),
    /**
     * A database move switched to its shared engine but could not tear the old dedicated
     * engine down: that container still runs, holds its port and memory, and keeps a copy.
     */
    DATABASE_MOVE_LEFTOVER("database_move_leftover"),
    /** EngineConnections raises this ONCE when a shared database server has been short of connections for minutes. */
    DATABASE_CONNECTIONS_SHORT("database_connections_short"),
    /**
     * A folder move, or the settle of one a restart cut off, could not remove a copy it held of the folder: that copy
     * stays on its storage area and no folder's size counts it.
     */
    FOLDER_MOVE_LEFTOVER("folder_move_leftover"),
    /**
     * An app moved to another server of the cluster, and a person must still change where some of its addresses
     * point: their zone is on no name server of the cluster, or their alias names a server the master has no name of.
     */
    APP_MOVE_ADDRESSES("app_move_addresses", true),
    /**
     * The control-plane database holds rows that violate its declared foreign keys
     * (HohenheimDatabase's boot check); writes touching them fail until repaired.
     */
    DATA_INTEGRITY("data_integrity"),
    /** SiteOutages raises this ONCE per outage, when an app's site that answered has not answered for two minutes. */
    SITE_DOWN("site_down"),
    /** SiteOutages raises this when an alerted app's site answered two sweeps in a row again. */
    SITE_RECOVERED("site_recovered"),
    /** LinkedServers raises this ONCE per run of failed calls, when a linked server stops answering. */
    LINKED_SERVER_DOWN("linked_server_down", true),
    /** LinkedServers raises this when a linked server that stopped answering answers again. */
    LINKED_SERVER_RECOVERED("linked_server_recovered", true),
    /** ClusterRecords raises this ONCE per link, when a managed server's database was restored to an earlier state. */
    LINKED_SERVER_RESTORED("linked_server_restored", true),
    /** ServerPeople tells everybody who saw or sees a linked server that who sees it changed; no channel hears it. */
    LINKED_SERVER_PEOPLE("linked_server_people", true),
    /** SiteFiles raises this when a site deleted for good could not have all its files removed from its storage. */
    SITE_FILES_LEFTOVER("site_files_leftover"),
    /** HostStorage raises this ONCE when a host's pool, array or filesystem becomes degraded or faulted. */
    STORAGE_DEGRADED("storage_degraded"),
    /** HostStorage raises this when a pool, array or filesystem it alerted about is healthy again. */
    STORAGE_RECOVERED("storage_recovered"),
    /** HostStorage raises this ONCE when a drive's SMART self-assessment says it is failing. */
    DRIVE_FAILING("drive_failing"),
    /** HostStorage raises this when a drive it alerted about passes its self-assessment again. */
    DRIVE_RECOVERED("drive_recovered"),
    /** HostDisk raises this ONCE when a host's disk passes a fill threshold ({@code DiskFill}). */
    DISK_FULL("disk_full"),
    /** HostDisk raises this when a disk it alerted about is back below the thresholds. */
    DISK_ROOM("disk_room"),
    /** HostStorage raises this ONCE when a ZFS, btrfs or md source answers without a pool, array or filesystem it had. */
    STORAGE_VANISHED("storage_vanished"),
    /** HostStorage raises this ONCE when the disk listing answers without a drive it had. */
    DRIVE_VANISHED("drive_vanished"),
    /** UsageTrouble raises this ONCE when a server has been short of memory for its whole window. */
    MEMORY_SHORT("memory_short"),
    /** UsageTrouble raises this when a server it alerted about has memory to spare again. */
    MEMORY_ROOM("memory_room"),
    /** UsageTrouble raises this ONCE when a server's processor has been busy for its whole window. */
    PROCESSOR_BUSY("processor_busy"),
    /** UsageTrouble raises this when a processor it alerted about is below the line again. */
    PROCESSOR_CALM("processor_calm"),
    /** UsageTrouble raises this ONCE when a server's processor reaches its sensor's own limit, again at its critical. */
    TOO_HOT("too_hot"),
    /** UsageTrouble raises this when a server it alerted about is below its sensor's limit again. */
    COOLED("cooled"),
    /** RemoteFolders raises this ONCE when a shared folder on another machine is not mounted or does not answer. */
    SHARED_FOLDER_AWAY("shared_folder_away"),
    /** RemoteFolders raises this when a shared folder on another machine it alerted about is there again. */
    SHARED_FOLDER_BACK("shared_folder_back"),
    /** RefusedApps raises this ONCE when an app cannot write in a shared folder it was given and will not by itself. */
    SHARED_FOLDER_REFUSED("shared_folder_refused"),
    /** RefusedApps raises this when an app it alerted about writes in its shared folder again. */
    SHARED_FOLDER_WRITTEN("shared_folder_written"),
    /** ServedFolders raises this ONCE when a server does not serve its shared folders as set. */
    SERVED_FOLDERS_UNSETTLED("served_folders_unsettled"),
    /** ServedFolders raises this when a server it alerted about serves its shared folders as set again. */
    SERVED_FOLDERS_SETTLED("served_folders_settled"),
    /** UsageTrouble raises this ONCE when a fan that turned on a server stands still. */
    FAN_STILL("fan_still"),
    /** UsageTrouble raises this when every fan it alerted about turns again. */
    FAN_TURNS("fan_turns"),
    /** UsageTrouble raises this ONCE when Hohenheim cannot set the fans it was told to set (ServerCooling). */
    FANS_UNSET("fans_unset"),
    /** UsageTrouble raises this when Hohenheim sets those fans again. */
    FANS_SET("fans_set"),
    /** UsageTrouble raises this ONCE when a server's sshd may penalise an address Hohenheim never bans (SshPenalties). */
    SSH_PENALTIES_UNSET("ssh_penalties_unset"),
    /** UsageTrouble raises this when that server's sshd exempts those addresses again. */
    SSH_PENALTIES_SET("ssh_penalties_set"),
    /** MemoryGuard raises this each time a server stood still for memory: which process was ended, or that none was. */
    MEMORY_GUARD_ACTED("memory_guard_acted"),
    /** UsageTrouble raises this ONCE when a server's memory guard should run and cannot (MemoryGuard). */
    MEMORY_GUARD_FAILED("memory_guard_failed"),
    /** UsageTrouble raises this when that server's memory guard runs again, or need not run any more. */
    MEMORY_GUARD_RUNS("memory_guard_runs"),
    /** UsageTrouble raises this ONCE when a server's sshd should refuse every password and does not (SshPasswords). */
    SSH_PASSWORDS_OPEN("ssh_passwords_open"),
    /** UsageTrouble raises this when that server's sshd refuses them, or need not any more. */
    SSH_PASSWORDS_CLOSED("ssh_passwords_closed"),
    /** SystemAlerts raises this ONCE when an install of a server's own updates failed or its package database is broken. */
    SYSTEM_UPDATE_FAILED("system_update_failed"),
    /** SystemAlerts raises this when that server's updates work again. */
    SYSTEM_UPDATE_WORKS("system_update_works"),
    /** SystemAlerts raises this ONCE when a server's security updates have waited for three days. */
    SECURITY_UPDATES_WAIT("security_updates_wait"),
    /** SystemAlerts raises this when they are in. */
    SECURITY_UPDATES_IN("security_updates_in"),
    /** SystemAlerts raises this ONCE when a server needs a restart to use what was installed. */
    RESTART_NEEDED("restart_needed"),
    /** SystemAlerts raises this when it was restarted. */
    RESTART_DONE("restart_done"),
    /** MachineStops raises this ONCE for a start of a server that had not been shut down before it. */
    SERVER_CUT_OFF("server_cut_off"),
    /** MachineServices raises this ONCE for a unit that failed at a server's start and did not before it. */
    SERVICE_FAILED("service_failed"),
    /** MachineServices raises this when it no longer fails. */
    SERVICE_WORKS("service_works"),
    /** ScheduleAlerts raises this ONCE when the system switches a schedule off (zenit's ScheduleEvents). */
    SCHEDULE_STOPPED("schedule_stopped"),
    /** ScheduleAlerts raises this ONCE when a schedule's runs start failing, never at every failed run. */
    SCHEDULE_FAILING("schedule_failing"),
    /** ScheduleAlerts raises this when a schedule whose runs failed works again. */
    SCHEDULE_WORKS_AGAIN("schedule_works_again"),
    /**
     * CheckBackupsDue raises this ONCE when an app or a database has no complete backup six hours after its schedule
     * was due; a failing or switched-off schedule is told by ScheduleAlerts instead, never by both.
     */
    BACKUP_OVERDUE("backup_overdue"),
    /** CheckBackupsDue raises this when an app or a database it told overdue has a complete backup again. */
    BACKUP_ON_TIME("backup_on_time"),
    /** A backup raises this when files changed or went in a folder declared to have none that ever do (WriteOnceFolders). */
    WRITE_ONCE_DIFFERS("write_once_differs"),
    /** BorgChecks raises this ONCE when a check of a Borg repository finds damage. */
    REPOSITORY_DAMAGED("repository_damaged"),
    /** BorgChecks raises this when a check of a repository it told damaged finds it sound again. */
    REPOSITORY_SOUND("repository_sound"),
    /** ComputerCare tells the people of a place ONCE that its computer made no backup for too long. */
    COMPUTER_SILENT("computer_silent"),
    /** ComputerCare tells them when it made one again. */
    COMPUTER_BACK("computer_back"),
    /** ComputerCare tells them ONCE that a place is nearly full, and once that it takes no new backup. */
    COMPUTER_PLACE_FULL("computer_place_full"),
    /** ComputerCare tells them when more than a third of what a place held was removed. */
    COMPUTER_BACKUPS_REMOVED("computer_backups_removed"),
    /**
     * WayOutWatch raises this ONCE per outage when nothing leaves through a network's way out while its app runs and
     * no restart Hohenheim may make brings it back, and again, under the same event, when something leaves again.
     */
    WAY_OUT_SILENT("way_out_silent"),
    /** SshSignIns raises this for a sign-in over SSH with a key, from a place or on an account new to this server. */
    SSH_SIGN_IN_NEW("ssh_sign_in_new"),
    /**
     * SshRecords raises this once when this server stops recording what is started after an SSH sign-in, or lost some of
     * it, and again, under the same event, when it records it once more.
     */
    SSH_RECORDING_SILENT("ssh_recording_silent"),
    /** {@link #SSH_RECORDING_SILENT} of a linked server whose copy is kept here, as its keeper sees it. */
    LINKED_SERVER_RECORDING_SILENT("linked_server_recording_silent", true),
    /** SshChecks raises this once for a sign-in in which a model is sure that somebody should look, while it may tell. */
    SSH_CHECK_ALARM("ssh_check_alarm"),
    /** SshTrapBook raises this once for a name tried at the SSH trap with a password of ours. */
    SSH_TRAP_OURS("ssh_trap_ours"),
    /** {@link #SSH_CHECK_ALARM} of a sign-in on a linked server whose copy is kept here. */
    LINKED_SERVER_SSH_CHECK_ALARM("linked_server_ssh_check_alarm", true);

    /** Every declared event token, in declaration order; DERIVED, never hand-listed. */
    public static final List<String> ALL =
        Arrays.stream(values()).map(NotificationEvents::token).toList();

    private final String token;

    private final boolean aboutLinkedServers;

    /** The operations of a schedule step whose failing alert a channel taking this event hears too. */
    private final List<Identifier> stepOperations;

    NotificationEvents(String token, Identifier... stepOperations) {
        this.token = token;
        this.aboutLinkedServers = false;
        this.stepOperations = List.of(stepOperations);
    }

    NotificationEvents(String token, boolean aboutLinkedServers) {
        this.token = token;
        this.aboutLinkedServers = aboutLinkedServers;
        this.stepOperations = List.of();
    }

    /**
     * @return whether the event itself tells that there is a linked server, so what is left of its alert once its
     *         words are gone is still not for a reader some linked server is kept from (ServerSight); every event sent
     *         through {@code Alerts.trySendOf} is one
     */
    public boolean aboutLinkedServers() {
        return this.aboutLinkedServers;
    }

    /** The stored subscription token, and the key the alert notification is identified by. */
    public @NonNull String token() {
        return this.token;
    }

    /** The subscription checkbox label for this event. */
    public @NonNull Microcopy label() {
        return HohenheimMicrocopy.NOTIFICATION_EVENT.of(this.token);
    }

    public static boolean isKnown(@Nullable String event) {
        return ALL.contains(event);
    }

    /**
     * The events a schedule's failing alert is heard as too, beside its own, when a step of that operation did not do
     * its work: what a channel subscribed to one of them already heard of that step before schedules alerted.
     *
     * @param operation the step's stored operation id, null for none
     * @return those events, empty for an operation none declares
     */
    public static @NonNull Set<NotificationEvents> heardAs(@Nullable String operation) {
        Set<NotificationEvents> events = EnumSet.noneOf(NotificationEvents.class);
        for (NotificationEvents event : values()) {
            for (Identifier step : event.stepOperations) {
                if (step.toString().equals(operation)) {
                    events.add(event);
                }
            }
        }
        return events;
    }

    /**
     * The declared member behind a STORED token, so a surface that reads subscriptions
     * back out of the database can reach the member's own label instead of printing the
     * token. Fails closed: a token this build does not declare has no member and its
     * reader must degrade rather than invent a label.
     *
     * @return the member, or null when the token is not part of this vocabulary
     */
    public static @Nullable NotificationEvents byToken(@Nullable String token) {
        return StoredEnum.fromStored(values(), event -> event.token, token,
            "notification event", "a notification channel");
    }
}
