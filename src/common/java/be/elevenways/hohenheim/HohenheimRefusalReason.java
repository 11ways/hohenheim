package be.elevenways.hohenheim;

import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.DomainRefusals;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * The refusals Hohenheim answers in its own words: the uniform "not permitted" that never names the missing
 * capability, a dependency that is not ready yet, a build hook shaped after it was revoked, a stored dump a
 * restore cannot use, a database a dump or restore already holds, an unsafe dump staging area, a restore that
 * failed after it began, an instance backup a restore cannot use where or how it was asked, a certificate order
 * for names its requester already holds a certificate for, and work whose program its server lacks.
 *
 * AIDEV-NOTE: each {@link #code()} is today's {@code /api/v1} wire code, the violation key {@code ApiConduits.refusal}
 * writes, and each message is the same violations copy the service gates throw, so the API answers a refusal of the
 * operation pipeline byte-identical to the service's {@code Violations} of the same key. A member declared with its
 * own status (409) is no such pre-existing wire: core's edge answers it, naming its subject.
 * @author Jelle De Loecker
 * @since  0.9.0
 */
@BlastAutoLoad
public enum HohenheimRefusalReason implements DomainRefusal.Explained {

    /** The caller lacks the instance capability; the same answer as for an instance it cannot see. */
    INSTANCE_NOT_PERMITTED("instance_not_permitted", DomainRefusal.Recovery.NEVER,
        "You are not allowed to perform this action on this instance"),

    /** An attached managed database is not active yet; deploying now would start the workload without it. */
    DATABASE_NOT_READY("database_not_ready", DomainRefusal.Recovery.AFTER_WAIT,
        "A database this instance uses is not ready yet"),

    /** The build hook was revoked, possibly by a request that raced this one; a revoked hook stays revoked. */
    BUILD_HOOK_REVOKED("build_hook_already_revoked", DomainRefusal.Recovery.NEVER,
        "This build hook is revoked; create a new one instead."),

    /** A stored dump restores only into a database of the engine it was taken from. */
    DATABASE_DUMP_KIND_MISMATCH("database_dump_kind_mismatch", DomainRefusal.Recovery.NEVER,
        "This dump was taken from a database of another kind"),

    /** The stored dump is not complete, or its artifact is missing or does not match its recorded checksum. */
    DATABASE_DUMP_UNUSABLE("database_dump_unusable", DomainRefusal.Recovery.NEVER,
        "This dump cannot be restored"),

    /** An in-place restore needs the dump's database, which no longer exists. */
    DATABASE_DUMP_SOURCE_GONE("database_dump_source_gone", DomainRefusal.Recovery.NEVER,
        "The database this dump was taken from no longer exists"),

    /**
     * A dump, restore, destroy, move or provisioning of the database is already running; only the nightly backup and
     * a background provisioning queue behind one.
     */
    DATABASE_BUSY("database_busy", DomainRefusal.Recovery.AFTER_WAIT,
        "A backup, restore or provisioning of this database is running"),

    /** A dump that creates or connects to databases of its own cannot be loaded into the one database it targets. */
    DATABASE_DUMP_WHOLE_SERVER("database_dump_whole_server", DomainRefusal.Recovery.NEVER,
        "A dump made with --create or pg_dumpall cannot be restored into one database"),

    /** A plaintext dump passes through the staging area, so one its owner cannot keep to itself refuses the work. */
    DATABASE_STAGING_UNSAFE("database_staging_unsafe", DomainRefusal.Recovery.NEVER,
        "The dump staging directory cannot be restricted to its owner"),

    /**
     * A restore failed after it began: its words say whether the database is as it was or may be mixed, then naming
     * the pre-restore backup to recover from, or that the half-restored new database could not be removed.
     */
    DATABASE_RESTORE_FAILED("database_restore_failed", DomainRefusal.Recovery.NEVER,
        "The restore failed"),

    /** A restore needs the backup's instance, which no longer exists or which the caller can no longer reach. */
    BACKUP_SOURCE_GONE("backup_source_gone", DomainRefusal.Recovery.NEVER,
        "The instance this backup was taken from no longer exists"),

    /**
     * A tenant's restore-to-new is bound to its instance's approved template, and this instance or backup names none,
     * or another one.
     */
    BACKUP_RESTORE_TEMPLATE_REQUIRED("backup_restore_template_required", DomainRefusal.Recovery.NEVER,
        "This backup can only be restored by an operator: its instance has no approved template"),

    /** A tenant's restore-to-new lands on its instance's own host, which cannot take it; the words say why. */
    BACKUP_RESTORE_HOST_REFUSED("backup_restore_host_refused", DomainRefusal.Recovery.AFTER_WAIT,
        "The host of this instance cannot take the restored copy right now"),

    /** A whole-machine export, an application or a backup carrying host volumes restores only to a new instance. */
    BACKUP_RESTORE_IN_PLACE_UNSUPPORTED("backup_restore_in_place_unsupported", DomainRefusal.Recovery.NEVER,
        "This backup cannot be restored in place; restore it as a new instance instead"),

    /** The backup carries a volume its instance no longer declares, so an in-place restore would put it nowhere. */
    BACKUP_VOLUMES_CHANGED("backup_volumes_changed", DomainRefusal.Recovery.NEVER,
        "The instance's volumes changed since this backup; restore it as a new instance instead"),

    /**
     * A restore's run was refused by one of the restore's own checks (the archive, the host, capacity, the create
     * funnel): the run carries that check's words.
     */
    BACKUP_RESTORE_REFUSED("backup_restore_refused", DomainRefusal.Recovery.NEVER,
        "The restore was refused"),

    /** The caller manages no such site; the same answer as for a site it cannot see. */
    SITE_FILES_NOT_PERMITTED("site_files_not_permitted", DomainRefusal.Recovery.NEVER,
        "You are not allowed to reach this site's files"),

    /** The caller may not open this shared folder; the same answer as for a folder it cannot see. */
    FOLDER_FILES_NOT_PERMITTED("folder_files_not_permitted", DomainRefusal.Recovery.NEVER,
        "You are not allowed to reach this shared folder's files"),

    /**
     * The requester already holds a certificate from its own signing request for exactly these names, from another
     * key: a new key for them is that certificate's rotation, never a second certificate renewed beside it. The
     * refusal's subject names that certificate.
     */
    CERTIFICATE_NAMES_HELD("certificate_names_held", 409, DomainRefusal.Recovery.NEVER,
        "You already hold a certificate for exactly these names; send the new signing request to that certificate"),

    /**
     * A move to another server was refused or failed before it landed there: the run carries the words of the check or
     * the step that stopped it, and the app is as it was where it ran.
     */
    APP_MOVE_REFUSED("app_move_refused", DomainRefusal.Recovery.NEVER, "The move was refused"),

    /**
     * A program the work runs is not installed on the server it runs on: the words name the program, the server, what
     * cannot happen and that the installer brings it (ServerPrograms.refusal).
     */
    HOST_PROGRAM_MISSING("host_program_missing", DomainRefusal.Recovery.NEVER,
        "A program this needs is not installed on the server"),

    /**
     * A device of the server cannot be given to the app, or the app cannot start without one: the words say which
     * device and why (it has a holder, this kind of app cannot hold it, the server cannot keep a card apart, it is
     * gone from the server).
     */
    DEVICE_REFUSED("device_refused", DomainRefusal.Recovery.NEVER, "This device of the server cannot be used here"),

    /** A restart of a server was refused by its privileged helper: the words carry what the helper said. */
    SERVER_RESTART_REFUSED("server_restart_refused", DomainRefusal.Recovery.NEVER, "The server could not be restarted"),

    /**
     * What a server's own screen shows could not be chosen: no display connected, a helper older than its arm, an
     * address or record no screen shows. The words carry which.
     */
    SCREEN_REFUSED("screen_refused", DomainRefusal.Recovery.NEVER, "This server's screen cannot show that"),

    /**
     * An in-place restore of a dump the engine serving the database has too little memory for: the words name its
     * memory limit, what the dump needs and where to set it. Nothing was dumped or loaded.
     */
    DATABASE_RESTORE_MEMORY_SHORT("database_restore_memory_short", DomainRefusal.Recovery.NEVER,
        "The database's engine has too little memory to restore this dump"),

    /** The app has no sandbox budget: its declaration asks none, or no operator allowed it. */
    SANDBOXES_NOT_ALLOWED("sandboxes_not_allowed", 403, DomainRefusal.Recovery.NEVER, "This app has no sandboxes"),

    /** A new sandbox would take the app past its sandbox count or its sandbox memory; one must be destroyed first. */
    SANDBOX_BUDGET_REACHED("sandbox_budget_reached", 409, DomainRefusal.Recovery.AFTER_WAIT,
        "This app's sandbox budget is used up; destroy one of its sandboxes first"),

    /** The image is not on the installation's list of sandbox images, or the app's declaration leaves it out. */
    SANDBOX_IMAGE_NOT_ALLOWED("sandbox_image_not_allowed", DomainRefusal.Recovery.NEVER,
        "That image is not allowed for this app's sandboxes"),

    /** A sandbox runs one command at a time; another is running. */
    SANDBOX_BUSY("sandbox_busy", 409, DomainRefusal.Recovery.AFTER_WAIT, "This sandbox is running another command"),

    /** The command, its time limit or the memory asked is not a shape a sandbox takes: the words say which. */
    SANDBOX_INPUT_REFUSED("sandbox_input_refused", DomainRefusal.Recovery.NEVER,
        "The sandbox cannot take this request"),

    /** A file path that does not stay inside the sandbox's working folder. */
    SANDBOX_PATH_REFUSED("sandbox_path_refused", DomainRefusal.Recovery.NEVER,
        "That path is not inside the sandbox's working folder"),

    /** The file to read is not in the working folder, is no regular file, or the folder it goes in is missing. */
    SANDBOX_FILE_MISSING("sandbox_file_missing", 404, DomainRefusal.Recovery.NEVER,
        "There is no such file in the sandbox's working folder"),

    /** A file larger than a sandbox's file limit, in or out. */
    SANDBOX_FILE_TOO_LARGE("sandbox_file_too_large", 413, DomainRefusal.Recovery.NEVER,
        "The file is larger than a sandbox file may be"),

    /** The sandbox's container stopped (its server restarted, its keeper process died): it was destroyed. */
    SANDBOX_GONE("sandbox_gone", 410, DomainRefusal.Recovery.NEVER, "This sandbox stopped and was destroyed"),

    /** The sandbox's server could not be reached or refused the work; what it said goes to the server log alone. */
    SANDBOX_UNAVAILABLE("sandbox_unavailable", 503, DomainRefusal.Recovery.AFTER_WAIT,
        "The sandbox's server could not do this right now"),

    /** The app's key already has as many sandbox requests running as an app may. */
    SANDBOX_IN_FLIGHT("sandbox_in_flight", 429, DomainRefusal.Recovery.AFTER_WAIT,
        "This app has too many sandbox requests running at once"),

    /**
     * The key is no live app's sandbox key (unknown, revoked, its app trashed), also when it was withdrawn while its
     * request waited for the app's lease.
     */
    SANDBOX_KEY_REFUSED("sandbox_key_refused", 401, DomainRefusal.Recovery.NEVER,
        "Only an app's sandbox key reaches its sandboxes."),

    /** The app's allowance holds no sandbox of the tier asked; a vm is allowed to none yet. */
    SANDBOX_TIER_NOT_ALLOWED("sandbox_tier_not_allowed", 403, DomainRefusal.Recovery.NEVER,
        "This app may not hold a sandbox of this tier"),

    /** The app's allowance holds no network of the one asked, or the tier cannot be put on it. */
    SANDBOX_NETWORK_NOT_ALLOWED("sandbox_network_not_allowed", 403, DomainRefusal.Recovery.NEVER,
        "This app may not put a sandbox on this network"),

    /** The app's computers would hold more disk than its allowance, in all or in one. */
    SANDBOX_DISK_BUDGET_REACHED("sandbox_disk_budget_reached", 409, DomainRefusal.Recovery.NEVER,
        "This app's computers have no more disk to give"),

    /** The app's machine runs no Incus, so it can hold no computer. */
    SANDBOX_NO_INCUS_HERE("sandbox_no_incus_here", 422, DomainRefusal.Recovery.NEVER,
        "This app's server runs no Incus, so it holds no computer"),

    /** A task sandbox keeps nothing between commands, so it is never started or stopped. */
    SANDBOX_TIER_KEEPS_NOTHING("sandbox_tier_keeps_nothing", 422, DomainRefusal.Recovery.NEVER,
        "A task sandbox is never started or stopped"),

    /** The computer is stopped and the call asked not to start it. */
    SANDBOX_STOPPED("sandbox_stopped", 409, DomainRefusal.Recovery.NEVER,
        "The computer is stopped"),

    /** The app's folders would hold more than its folder allowance, in all or in one. */
    SANDBOX_FOLDER_BUDGET_REACHED("sandbox_folder_budget_reached", 409, DomainRefusal.Recovery.NEVER,
        "This app's folders have no more room to give"),

    /** A computer of the app still mounts the folder, running or stopped. */
    SANDBOX_FOLDER_IN_USE("sandbox_folder_in_use", 409, DomainRefusal.Recovery.NEVER,
        "A computer of this app still uses the folder"),

    /** The folder named is none of the app's own: not there, another app's or a folder of its server. */
    SANDBOX_FOLDER_NOT_FOUND("sandbox_folder_not_found", 404, DomainRefusal.Recovery.NEVER,
        "This app owns no such folder"),

    /** The storage of the app's machine cannot keep a folder within a size limit, so it makes none for an app. */
    SANDBOX_FOLDER_QUOTA_UNENFORCED("sandbox_folder_quota_unenforced", 422, DomainRefusal.Recovery.NEVER,
        "This app's server cannot keep a folder within a size limit"),

    /**
     * A command followed inside an app (a background run, an exec schedule step) did not exit with code 0: the words
     * say how it ended, its exit code and the end of its output.
     *
     * AIDEV-NOTE: AFTER_WAIT, since running the command again may succeed (a reindex that met a busy database): it is
     * what makes an exec schedule step FAILED, which its RETRY policy runs again, where a NEVER refusal would end the
     * step REFUSED as though it had not been allowed.
     */
    COMMAND_UNFINISHED("command_unfinished", DomainRefusal.Recovery.AFTER_WAIT,
        "The command did not finish with exit code 0");

    static {
        DomainRefusals.declare(values());
    }

    private final @NonNull Identifier id;
    private final @NonNull String code;
    private final int status;
    private final DomainRefusal.@NonNull Recovery recovery;
    private final @NonNull Microcopy message;

    HohenheimRefusalReason(@NonNull String key, DomainRefusal.@NonNull Recovery recovery, @NonNull String fallback) {
        this(key, 422, recovery, fallback);
    }

    HohenheimRefusalReason(@NonNull String key, int status, DomainRefusal.@NonNull Recovery recovery,
                           @NonNull String fallback) {
        this.id = HohenheimIds.id(key);
        this.code = key;
        this.status = status;
        this.recovery = recovery;
        this.message = HohenheimMicrocopy.VIOLATIONS.of(key).withFallback(fallback);
    }

    @Override
    public @NonNull Identifier id() {
        return this.id;
    }

    /** @return 422, the status {@code /api/v1} answers every instance-tier refusal with, unless declared otherwise */
    @Override
    public int status() {
        return this.status;
    }

    @Override
    public @NonNull String code() {
        return this.code;
    }

    @Override
    public @NonNull Microcopy message() {
        return this.message;
    }

    @Override
    public DomainRefusal.@NonNull Recovery recovery() {
        return this.recovery;
    }
}
