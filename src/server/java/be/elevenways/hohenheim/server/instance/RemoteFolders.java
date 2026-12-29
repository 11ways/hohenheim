package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.instance.StartOrder;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.host.HostAlerts;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.RemoteMounts;
import be.elevenways.hohenheim.server.host.ServerProgram;
import be.elevenways.hohenheim.server.host.ServerProgramInstall;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.host.ServerRecords;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.task.ServerHeartbeats;
import be.elevenways.hohenheim.shared.RemoteFolderKind;
import be.elevenways.hohenheim.shared.RemoteFolderKinds;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * THE rules of a shared folder on another machine (SharedFolderModel.REMOTE_KIND): where it is mounted, its mount
 * through the server's helper (RemoteMounts), whether it is there, the start of an app that uses it while it is away,
 * the alert when it goes and comes back, and the apps it lets start again then.
 *
 * AIDEV-NOTE: an app that uses such a folder never starts on its empty mount point: its start reads what the minute's
 * watch stored and asks the server once, within a bound, and is refused in words unless the folder is there
 * ({@link #requireThere}); its Incus guest is made with its daemon's own start left to Hohenheim
 * (InstanceService.createPrepared, IncusInstanceRuntime.applyServerStartPolicy) so a machine's boot does not start it
 * first, and the mount point itself is immutable while nothing is mounted (the helper's remote-mount arm), so not even
 * root in a privileged container writes beside the other machine's folder on this disk. A workload that runs while the
 * other machine goes away has its reads and writes hang on its hard mount until it is back (measured on daystrom
 * 2026-12-06, NFS and SMB 3); one whose start was refused meanwhile is started again once two watches in a row found it
 * back ({@link #watch}). Hard, never soft: with smbd stopped 180 s a hard cifs mount held the writer and resumed it 1 s
 * after smbd came back with its write intact, while a soft one failed the write and a listing with EHOSTDOWN after
 * about 10 s (daystrom 2026-12-06).
 *
 * AIDEV-NOTE: no controller thread waits on another machine: a folder's page renders what the watch stored, with its
 * age; a save's mount and a removal's unmount run in the background, their result stored on the folder (its page and
 * read say it); the watch looks at every folder at once, each bounded by its own helper calls, and skips a folder whose
 * last look still runs. A look that did not end in time is not known, never away: nothing is mounted or judged on it.
 * AIDEV-NOTE: whose files: the other machine's. Hohenheim never changes an owner, group or mode there; NFS stores what
 * an app writes under the numbers the app wrote it as (so an unprivileged system container, whose numbers are shifted,
 * is refused a writing use, SharedFolders), SMB under the signed-in account (uid=, gid=, file_mode= and dir_mode= of
 * its options choose how this server shows them).
 *
 * AIDEV-NOTE: Kerberos (NFS sec=krb5, krb5i, krb5p): rpc.gssd hands the NFS client the ticket in the HOST's
 * /tmp/krb5cc_<uid> of the uid that touches a file, a guest's own cache never (measured on daystrom 2026-12-06), so a
 * privileged container's uid 1000 writes with the ticket the helper's remote-ticket arm keeps there for the folder's
 * number, and root (anywhere) uses the server's machine credential, which the other machine maps to nobody. The ticket
 * is renewed by this watch's minute through that arm (fetched again once halfway through its life), not by a systemd
 * timer on the server: one mechanism, and the folder's keytab is handed on stdin each time and never kept on the
 * server. A renewal that fails while the ticket is still valid keeps it, so a KDC away takes the folder away only once
 * its ticket really ends. A number of a user who logs in on the server is refused unless the folder says
 * host_user_tickets (that user's own cache is then Hohenheim's).
 *
 * AIDEV-NOTE: an NFS machine by name at an address (REMOTE_IP; Kumulus's NAS, which public DNS answers with the
 * office's outside address): the mount keeps the name, which is what nfs/<name> and rpc.gssd carry, and the server's
 * helper names it at that address in a block of /etc/hosts of its own while the folder is mounted, because rpc.gssd's
 * machine credential and mount.nfs look the name up whatever avoid-dns says (measured on daystrom 2026-12-06).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class RemoteFolders {

    /** The latch subject of one folder's presence: {@code shared_folder:<id>}. */
    private static final String LATCH = "shared_folder:";

    /** How many watches in a row must find a folder there before it counts as back and its waiting apps start. */
    static final int THERE_RUNS = 2;

    /** The most an account's password may be: what the helper's remote-mount arm takes, refused beyond, never cut. */
    public static final int PASSWORD_MAX = 512;

    /** The most base64 a keytab may be: the helper's {@code KERBEROS_KEYTAB_MAX}. */
    public static final int KEYTAB_MAX = 65536;

    /** The most of the helper's rpcbind line a server's row keeps: its column's length. */
    private static final int RPCBIND_FACT_MAX = 255;

    /**
     * How long the minute's watch waits for its looks; one still running then goes on and is skipped by the next
     * minute until it ends, each bounded by its own helper calls (RemoteMounts.Shell).
     */
    private static final long WATCH_WAIT_SECONDS = 50;

    /** The pool the watch's looks run on, one per folder at once. */
    private static final JobRunnerGroup.Member WATCHERS =
        RuntimeJobs.GROUP.member("hh-remote-folder-watch", JobRunnerGroup.StopMode.CANCEL, 8);

    /** The folders whose look runs now. */
    private static final Set<Integer> LOOKING = ConcurrentHashMap.newKeySet();

    private RemoteFolders() {
    }

    /** Whether a folder on another machine is there, as its alerts' latch stores it. */
    private enum Presence implements HostAlerts.Judged {

        /** Mounted, and its machine answers. */
        THERE,

        /** Not mounted, or its machine does not answer. */
        AWAY;

        @Override
        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }

        @Override
        public @Nullable AttentionSeverity severity() {
            return switch (this) {
                case THERE -> null;
                case AWAY -> AttentionSeverity.WARNING;
            };
        }

        /** @return the member a stored token names; a token this build does not know fails closed as away */
        static @NonNull Presence ofToken(@NonNull String token) {
            return THERE.token().equals(token) ? THERE : AWAY;
        }
    }

    /** @return whether the folder lives on another machine */
    public static boolean isRemote(@NonNull Row folder) {
        return folder.get(SharedFolderModel.REMOTE_KIND) != null;
    }

    /** @return how the other machine gives the folder out; null for a folder on a storage area or an unknown kind */
    public static @Nullable RemoteFolderKind kindOf(@NonNull Row folder) {
        return RemoteFolderKinds.forToken(folder.get(SharedFolderModel.REMOTE_KIND));
    }

    /** @return the name of the folder's mount point: {@code sf<id>} */
    public static @NonNull String nameOf(@NonNull Row folder) {
        return "sf" + Objects.requireNonNull((Integer) folder.get(SharedFolderModel.ID), "a saved folder's id");
    }

    /** @return the folder's mount point on its server */
    public static @NonNull String pointOf(@NonNull Row folder) {
        return PrivilegedHelper.REMOTE_ROOT + "/" + nameOf(folder);
    }

    /** @return the other machine's folder as its kind writes it: {@code nas.example:/volume1/alia} */
    public static @NonNull String sourceOf(@NonNull Row folder) {
        return folder.get(SharedFolderModel.REMOTE_ADDRESS) + ":" + folder.get(SharedFolderModel.REMOTE_PATH);
    }

    /** @return the NFS security the folder is mounted with (sys unless its options name another); null for SMB */
    public static @Nullable String securityOf(@NonNull Row folder) {
        RemoteFolderKind kind = kindOf(folder);
        if (kind == null || !kind.offersKerberos()) {
            return null;
        }
        String options = folder.get(SharedFolderModel.REMOTE_OPTIONS);
        String security = "sys";
        for (String option : options == null ? new String[0] : options.split(",")) {
            if (option.trim().startsWith("sec=")) {
                security = option.trim().substring(4);
            }
        }
        return security;
    }

    /** @return whether the folder signs in with Kerberos (sec=krb5, krb5i or krb5p): its files need a ticket */
    public static boolean usesKerberos(@NonNull Row folder) {
        String security = securityOf(folder);
        return security != null && !security.equals("sys");
    }

    /**
     * @return the programs the folder's mount runs on its server: its kind's mount program and, for one that signs in
     *         with Kerberos, the server's NFS Kerberos
     */
    public static @NonNull List<ServerProgram> programsOf(@NonNull Row folder) {
        Set<ServerProgram> programs = new LinkedHashSet<>();
        RemoteFolderKind kind = kindOf(folder);
        ServerProgram mount = kind == null ? null : ServerPrograms.byCommand(kind.mountProgram());
        if (mount != null) {
            programs.add(mount);
        }
        if (usesKerberos(folder)) {
            programs.addAll(ServerPrograms.NFS_KERBEROS);
        }
        return List.copyOf(programs);
    }

    /**
     * Installs those of the programs that the server lacks through its helper, before the work that runs them: a
     * Kerberos set, a folder's mount after its save. THE one path both take.
     *
     * @return the words of what was installed; null when every one was there
     * @throws Violations {@code host_programs_not_installed} in the install's own words; nothing else was done
     */
    static @Nullable Microcopy installFirst(@NonNull Row server, @NonNull List<ServerProgram> programs) {
        List<String> commands = new ArrayList<>();
        for (ServerProgram program : programs) {
            commands.add(program.command());
        }
        return ServerProgramInstall.before(server, RemoteMounts.forHost(server).install(commands),
            ServerHeartbeats::askNow);
    }

    /**
     * Checks a folder on another machine being made, before its save: a known kind, its machine and folder there, a
     * version the kind offers and, for a kind that signs in, its account and password; what it has not (an area, a size
     * limit, a group, an account for a kind that does not sign in, an address for a kind that takes none) is cleared.
     * Its options are taken as an fstab line gives them (settleOptions). The strict shape of every value is the
     * helper's, which the mount after the save asks.
     *
     * @throws Violations naming the field
     */
    static void checkNew(@NonNull Row row) {
        RemoteFolderKind kind = kindOf(row);
        if (kind == null) {
            throw Violations.ofField(SharedFolderModel.REMOTE_KIND.getName(), row.get(SharedFolderModel.REMOTE_KIND),
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_remote_kind_unknown"));
        }
        Violations missing = new Violations();
        requireText(row, SharedFolderModel.REMOTE_ADDRESS, "shared_folder_remote_address_required", missing);
        requireText(row, SharedFolderModel.REMOTE_PATH, "shared_folder_remote_path_required", missing);
        settleOptions(row, kind, missing);
        String address = row.get(SharedFolderModel.REMOTE_IP);
        // A kind that takes no address has none: the form and tool refuse one in words (its showWhen), as the account.
        row.set(SharedFolderModel.REMOTE_IP, address == null || address.isBlank() || !kind.takesAddress() ? null
            : address.trim());
        if (kind.signsIn()) {
            requireText(row, SharedFolderModel.REMOTE_ACCOUNT, "shared_folder_remote_account_required", missing);
            requireText(row, SharedFolderModel.REMOTE_PASSWORD, "shared_folder_remote_password_required", missing);
        } else {
            row.set(SharedFolderModel.REMOTE_ACCOUNT, null);
            row.set(SharedFolderModel.REMOTE_PASSWORD, null);
        }
        if (usesKerberos(row)) {
            checkKerberos(row, missing);
        } else {
            row.set(SharedFolderModel.REMOTE_PRINCIPAL, null);
            row.set(SharedFolderModel.REMOTE_KEYTAB, null);
            row.set(SharedFolderModel.REMOTE_UID, null);
        }
        String version = row.get(SharedFolderModel.REMOTE_VERSION);
        if (version != null && !version.isBlank() && !kind.versions().contains(version.trim())) {
            missing.addAll(Violations.ofField(SharedFolderModel.REMOTE_VERSION.getName(), version,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_remote_version_unknown").withArg("version", version)
                    .withArg("versions", String.join(", ", kind.versions()))));
        }
        missing.addAll(secretsRefused(row));
        if (!missing.isEmpty()) {
            throw missing;
        }
        row.set(SharedFolderModel.REMOTE_VERSION, version == null || version.isBlank() ? null : version.trim());
        row.set(SharedFolderModel.AREA_ID, null);
        row.set(SharedFolderModel.QUOTA_BYTES, null);
        row.set(SharedFolderModel.GROUP_ID, null);
        row.set(SharedFolderModel.AWAY_SINCE, null);
    }

    /**
     * Takes a folder's options as an fstab line gives them (Kumulus's
     * {@code sec=krb5p,rsize=1048576,wsize=1048576,noatime,hard,vers=4.1}): {@code vers=} becomes its version and, for
     * a kind that takes an address, {@code addr=} its address, each refused where the folder names another beside it,
     * and {@code hard}, which every mount is, is dropped; the rest stays for the helper to judge. A {@code sec=},
     * {@code vers=} or {@code addr=} given twice, or naming nothing, is refused.
     */
    private static void settleOptions(@NonNull Row row, @NonNull RemoteFolderKind kind, @NonNull Violations missing) {
        String options = row.get(SharedFolderModel.REMOTE_OPTIONS);
        if (options == null || options.isBlank()) {
            row.set(SharedFolderModel.REMOTE_OPTIONS, null);
            return;
        }
        List<String> kept = new ArrayList<>();
        Set<String> once = new HashSet<>();
        for (String given : options.split(",")) {
            String option = given.trim();
            if (option.isEmpty() || option.equals("hard")) {
                continue;
            }
            int equals = option.indexOf('=');
            String key = equals < 0 ? option : option.substring(0, equals);
            String value = equals < 0 ? "" : option.substring(equals + 1).trim();
            if (key.equals("sec") || key.equals("vers") || key.equals("addr")) {
                if (value.isEmpty()) {
                    missing.addAll(Violations.ofField(SharedFolderModel.REMOTE_OPTIONS.getName(), options,
                        HohenheimMicrocopy.VIOLATIONS.of("shared_folder_remote_option_empty").withArg("option", option)));
                    continue;
                }
                if (!once.add(key)) {
                    missing.addAll(Violations.ofField(SharedFolderModel.REMOTE_OPTIONS.getName(), options,
                        HohenheimMicrocopy.VIOLATIONS.of("shared_folder_remote_option_again").withArg("option", key)));
                    continue;
                }
            }
            StringField moved = key.equals("vers") ? SharedFolderModel.REMOTE_VERSION
                : key.equals("addr") && kind.takesAddress() ? SharedFolderModel.REMOTE_IP : null;
            if (moved == null) {
                kept.add(option);
                continue;
            }
            String stated = row.get(moved);
            if (stated != null && !stated.isBlank() && !stated.trim().equals(value)) {
                missing.addAll(Violations.ofField(SharedFolderModel.REMOTE_OPTIONS.getName(), options,
                    HohenheimMicrocopy.VIOLATIONS.of("shared_folder_remote_option_twice").withArg("option", option)
                        .withArg("value", stated.trim())));
            }
            row.set(moved, value);
        }
        row.set(SharedFolderModel.REMOTE_OPTIONS, kept.isEmpty() ? null : String.join(",", kept));
    }

    /**
     * @return the refusals of a folder's password or keytab as the helper would refuse them, never cut: a password
     *         past {@link #PASSWORD_MAX} or holding a line break, a keytab past {@link #KEYTAB_MAX}; none when fine
     */
    static @NonNull Violations secretsRefused(@NonNull Row row) {
        Violations refused = new Violations();
        String password = row.get(SharedFolderModel.REMOTE_PASSWORD);
        if (password != null && (password.length() > PASSWORD_MAX || password.indexOf('\n') >= 0
                || password.indexOf('\r') >= 0)) {
            refused.addAll(Violations.ofField(SharedFolderModel.REMOTE_PASSWORD.getName(), null,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_remote_password_shape").withArg("max", PASSWORD_MAX)));
        }
        String keytab = row.get(SharedFolderModel.REMOTE_KEYTAB);
        if (keytab != null && keytab.trim().length() > KEYTAB_MAX) {
            refused.addAll(Violations.ofField(SharedFolderModel.REMOTE_KEYTAB.getName(), null,
                HohenheimMicrocopy.VIOLATIONS.of("remote_keytab_too_long").withArg("max", KEYTAB_MAX)));
        }
        return refused;
    }

    private static void requireText(@NonNull Row row, @NonNull StringField field, @NonNull String key,
                                    @NonNull Violations missing) {
        String value = row.get(field);
        if (value == null || value.isBlank()) {
            missing.addAll(Violations.ofField(field.getName(), value, HohenheimMicrocopy.VIOLATIONS.of(key)));
        } else if (field != SharedFolderModel.REMOTE_PASSWORD && field != SharedFolderModel.REMOTE_KEYTAB) {
            row.set(field, value.trim());
        }
    }

    /**
     * A Kerberos folder's server must have its Kerberos settings; the folder its principal, keytab and a number other
     * than root's, which no other folder of that server gives another principal (one ticket cache per number).
     */
    private static void checkKerberos(@NonNull Row row, @NonNull Violations missing) {
        Row server = SharedFolders.serverOf(row);
        if (server == null || server.get(HostModel.KERBEROS_REALM) == null) {
            missing.addAll(Violations.ofField(SharedFolderModel.REMOTE_OPTIONS.getName(),
                row.get(SharedFolderModel.REMOTE_OPTIONS), HohenheimMicrocopy.VIOLATIONS.of(
                    "shared_folder_remote_kerberos_unset").withArg("server", server == null ? ""
                    : String.valueOf((Object) server.get(HostModel.NAME)))));
        }
        requireText(row, SharedFolderModel.REMOTE_PRINCIPAL, "shared_folder_remote_principal_required", missing);
        requireText(row, SharedFolderModel.REMOTE_KEYTAB, "shared_folder_remote_keytab_required", missing);
        Integer uid = row.get(SharedFolderModel.REMOTE_UID);
        if (uid == null || uid < 1) {
            missing.addAll(Violations.ofField(SharedFolderModel.REMOTE_UID.getName(), uid,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_remote_uid_required")));
            return;
        }
        String principal = row.get(SharedFolderModel.REMOTE_PRINCIPAL);
        for (Row other : Models.get(SharedFolderModel.class).find().noCache()
                .where(SharedFolderModel.SERVER_ID.eq(row.get(SharedFolderModel.SERVER_ID)))
                .and(SharedFolderModel.REMOTE_UID.eq(uid)).all()) {
            if (!Objects.equals(other.get(SharedFolderModel.ID), row.get(SharedFolderModel.ID))
                    && !Objects.equals(other.get(SharedFolderModel.REMOTE_PRINCIPAL), principal)) {
                missing.addAll(Violations.ofField(SharedFolderModel.REMOTE_UID.getName(), uid,
                    HohenheimMicrocopy.VIOLATIONS.of("shared_folder_remote_uid_taken").withArg("uid", uid)
                        .withArg("folder", String.valueOf((Object) other.get(SharedFolderModel.NAME)))
                        .withArg("principal", String.valueOf((Object) other.get(SharedFolderModel.REMOTE_PRINCIPAL)))));
            }
        }
    }

    /** @return the helper's mount arguments of a folder on another machine */
    private static @NonNull List<String> argumentsOf(@NonNull Row folder) {
        RemoteFolderKind kind = kindOf(folder);
        if (kind == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("shared_folder_remote_kind_unknown"));
        }
        return kind.mountArguments(String.valueOf((Object) folder.get(SharedFolderModel.REMOTE_ADDRESS)),
            folder.get(SharedFolderModel.REMOTE_IP), String.valueOf((Object) folder.get(SharedFolderModel.REMOTE_PATH)),
            folder.get(SharedFolderModel.REMOTE_VERSION), folder.get(SharedFolderModel.REMOTE_OPTIONS),
            folder.get(SharedFolderModel.REMOTE_ACCOUNT));
    }

    /** @return the password a kind that signs in hands the helper on stdin; null for one that does not */
    private static @Nullable String passwordOf(@NonNull Row folder) {
        RemoteFolderKind kind = kindOf(folder);
        return kind != null && kind.signsIn() ? folder.get(SharedFolderModel.REMOTE_PASSWORD) : null;
    }

    /**
     * Mounts the folder on its server, which does nothing while it is mounted, its ticket first for a Kerberos one.
     *
     * @return what is there
     * @throws Violations in the helper's words: its machine does not answer, the mount failed, a value it refuses
     */
    static RemoteMounts.@NonNull Facts mount(@NonNull Row folder, @NonNull Row server) {
        ticket(folder, server);
        return RemoteMounts.forHost(server).mount(nameOf(folder), argumentsOf(folder), passwordOf(folder));
    }

    /**
     * Fetches or keeps the ticket a Kerberos folder's files are written with, for its number on its server; nothing
     * for another folder. Its helper renews it once it is halfway through its life, so the minute's watch keeps it, and
     * keeps one still valid when no new one can be had (said in the log).
     *
     * @throws Violations {@code shared_folder_remote_no_ticket} in the helper's words: no valid ticket and the KDC does
     *                    not answer, the keytab is refused, or the number is a login user's
     */
    static void ticket(@NonNull Row folder, @NonNull Row server) {
        if (!usesKerberos(folder)) {
            return;
        }
        String principal = String.valueOf((Object) folder.get(SharedFolderModel.REMOTE_PRINCIPAL));
        RemoteMounts.Ticket ticket;
        try {
            ticket = RemoteMounts.forHost(server).ticket(nameOf(folder), Objects.requireNonNull(
                (Integer) folder.get(SharedFolderModel.REMOTE_UID), "a Kerberos folder's number"), principal,
                String.valueOf((Object) folder.get(SharedFolderModel.REMOTE_KEYTAB)),
                Boolean.TRUE.equals(folder.get(SharedFolderModel.HOST_USER_TICKETS)));
        } catch (Violations refused) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("shared_folder_remote_no_ticket")
                .withArg("principal", principal).withArg("reason", refused.all().isEmpty()
                    ? Microcopy.literal(String.valueOf(refused.getMessage())) : refused.all().getFirst().message()));
        }
        if (ticket.renewalFailed() != null) {
            Blast.log("SHARED FOLDER: the ticket of", principal, "on", server.get(HostModel.NAME), "was not renewed and"
                + " is kept until", ticket.ends(), "-", ticket.renewalFailed());
        }
    }

    /** @return what the minute's watch last found at the folder, {@link RemoteMounts.Facts#UNKNOWN} before its first look */
    public static RemoteMounts.@NonNull Facts seen(@NonNull Row folder) {
        String seen = folder.get(SharedFolderModel.REMOTE_SEEN);
        return seen == null ? RemoteMounts.Facts.UNKNOWN : RemoteMounts.Facts.parse(seen);
    }

    /**
     * Mounts a folder just saved, once its save committed, in the background: what came of it is stored on the folder
     * (what is there, or the helper's refusal), which its page and read say.
     */
    static void mountAfterSave(int folderId) {
        Models.get(SharedFolderModel.class).getResolvedDatasource().afterTransactionOutcome(committed -> {
            if (committed) {
                HandlerSupport.inBackgroundLogged("SHARED FOLDER: the mount of folder " + folderId,
                    () -> mountNow(folderId));
            }
        });
    }

    /**
     * Mounts the folder now, the programs its mount runs installed first where the server lacks them, and stores what
     * came of it: an install refused is the mount's refusal, in its words.
     */
    private static void mountNow(int folderId) {
        Row folder = Models.get(SharedFolderModel.class).find().noCache().where(SharedFolderModel.ID.eq(folderId))
            .first();
        Row server = folder == null ? null : SharedFolders.serverOf(folder);
        if (folder == null || server == null || !isRemote(folder)) {
            return;
        }
        try {
            if (installFirst(server, programsOf(folder)) != null) {
                Blast.log("SHARED FOLDER: the programs the mount of folder", folderId, "runs were installed on",
                    server.get(HostModel.NAME), "first");
            }
            store(folderId, mount(folder, server), null, null);
        } catch (RuntimeException refused) {
            store(folderId, null, HohenheimViolations.reasonOf(refused), null);
        }
    }

    /**
     * Stores what a look or a mount found: its facts and when (null keeps them), its refusal (null for none) and how
     * many looks in a row found it there (null keeps it). An update of the row alone, no save: no history of it.
     */
    private static void store(int folderId, RemoteMounts.@Nullable Facts facts, @Nullable String refusal,
                              @Nullable Integer runs) {
        var update = Models.get(SharedFolderModel.class).find().where(SharedFolderModel.ID.eq(folderId))
            .assign(SharedFolderModel.REMOTE_REFUSAL, refusal);
        if (facts != null) {
            update = update.assign(SharedFolderModel.REMOTE_SEEN, facts.text())
                .assign(SharedFolderModel.REMOTE_SEEN_AT, Now.instant());
        }
        if (runs != null) {
            update = update.assign(SharedFolderModel.REMOTE_THERE_RUNS, runs);
        }
        update.updateAll();
    }

    /**
     * Forgets a folder whose row went: its latch now, its unmount in the background (lazily once its machine holds
     * it); nothing on the other machine is touched, and an unmount refused is named in the log.
     */
    static void forget(@NonNull Row server, @NonNull String name, int folderId) {
        HostAlerts.of(server).forget(LATCH + folderId, Alerts.about(SharedFolderModel.MODEL_ID, folderId), null);
        HandlerSupport.inBackgroundLogged("SHARED FOLDER: the unmount of " + name + " on " + server.get(HostModel.NAME),
            () -> RemoteMounts.forHost(server).unmount(name));
    }

    // -- a server's Kerberos ---------------------------------------------------------------------

    /**
     * Gives a server its Kerberos for NFS folders, or takes it away with a blank realm: the programs it runs installed
     * first where the server lacks them, then written on the server by its helper, then stored, so a refusal there
     * stores nothing. A blank keytab keeps the one stored; taking it away
     * is refused while a Kerberos folder of the server remains. Settings on the server that Hohenheim did not write are
     * refused in the helper's words unless {@code takeOver}; a take-over stays recorded on the server's row.
     *
     * @return the words of what was done, what was installed first included
     * @throws Violations naming the field, or in the helper's or the install's words
     */
    public static @NonNull Microcopy setKerberos(@NonNull Row server, @Nullable String realm, @Nullable String domain,
                                                 @Nullable String kdcs, @Nullable String keytab, boolean takeOver) {
        String serverName = String.valueOf((Object) server.get(HostModel.NAME));
        int serverId = server.get(HostModel.ID);
        if (realm == null || realm.isBlank()) {
            for (Row folder : Models.get(SharedFolderModel.class).find().noCache()
                    .where(SharedFolderModel.SERVER_ID.eq(serverId)).and(SharedFolderModel.REMOTE_KIND.isNotNull()).all()) {
                if (usesKerberos(folder)) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("server_kerberos_in_use")
                        .withArg("server", serverName)
                        .withArg("folder", String.valueOf((Object) folder.get(SharedFolderModel.NAME))));
                }
            }
            RemoteMounts.forHost(server).kerberos(null, false);
            storeKerberos(serverId, null, null);
            return HohenheimMicrocopy.SERVER.of("kerberos_cleared").withArg("server", serverName);
        }
        String given = keytab == null || keytab.isBlank() ? server.get(HostModel.KERBEROS_KEYTAB) : keytab.trim();
        Violations missing = new Violations();
        if (domain == null || domain.isBlank()) {
            missing.addAll(Violations.ofField("domain", domain,
                HohenheimMicrocopy.VIOLATIONS.of("server_kerberos_domain_required")));
        }
        if (kdcs == null || kdcs.isBlank()) {
            missing.addAll(Violations.ofField("kdcs", kdcs,
                HohenheimMicrocopy.VIOLATIONS.of("server_kerberos_kdcs_required")));
        }
        if (given == null || given.isBlank()) {
            missing.addAll(Violations.ofField("keytab", null,
                HohenheimMicrocopy.VIOLATIONS.of("server_kerberos_keytab_required")));
        } else if (given.length() > KEYTAB_MAX) {
            missing.addAll(Violations.ofField("keytab", null,
                HohenheimMicrocopy.VIOLATIONS.of("remote_keytab_too_long").withArg("max", KEYTAB_MAX)));
        }
        if (!missing.isEmpty()) {
            throw missing;
        }
        // The programs it runs come first: a fresh server lacks them until the realm this stores asks for them.
        Microcopy installed = installFirst(server, ServerPrograms.NFS_KERBEROS);
        RemoteMounts.Kerberos kerberos = new RemoteMounts.Kerberos(realm.trim(), Objects.requireNonNull(domain).trim(),
            Objects.requireNonNull(kdcs).replaceAll("\\s+", ""), Objects.requireNonNull(given));
        RemoteMounts.KerberosFacts facts = RemoteMounts.forHost(server).kerberos(kerberos,
            takeOver || Boolean.TRUE.equals(server.get(HostModel.KERBEROS_TAKEN_OVER)));
        storeKerberos(serverId, kerberos, facts);
        Microcopy set = HohenheimMicrocopy.SERVER.of(facts.takenOver() ? "kerberos_taken_over" : "kerberos_set")
            .withArg("server", serverName).withArg("realm", kerberos.realm()).withArg("domain", kerberos.domain());
        Microcopy rpcbind = rpcbindWords(serverName, facts.rpcbind());
        if (rpcbind != null) {
            set = Microcopy.concat(List.of(set, Microcopy.literal(" "), rpcbind));
        }
        return installed == null ? set : HohenheimMicrocopy.SERVER.of("kerberos_installed_first")
            .withArg("installed", installed).withArg("then", set);
    }

    /**
     * What the server's last Kerberos set did with rpcbind (port 111), in words beside its Kerberos lines; null where no
     * set said it.
     */
    public static @Nullable Microcopy rpcbindWords(@NonNull Row server) {
        return server.get(HostModel.KERBEROS_REALM) == null ? null
            : rpcbindWords(String.valueOf((Object) server.get(HostModel.NAME)), server.get(HostModel.KERBEROS_RPCBIND));
    }

    /**
     * AIDEV-NOTE: the reasons are the helper's RPCBIND_KEPT_WHY, each said by {@code kerberos_rpcbind_why_<reason>}
     * (PrivilegedHelperDriftTest binds the two); a reason of another shape is said as unknown with the helper's text.
     *
     * @param fact the helper's {@code rpcbind} line after the word: {@code closed} or {@code kept <why> [<detail>]}
     */
    private static @Nullable Microcopy rpcbindWords(@NonNull String serverName, @Nullable String fact) {
        if (fact == null || fact.isBlank()) {
            return null;
        }
        if (fact.equals("closed")) {
            return HohenheimMicrocopy.SERVER.of("kerberos_rpcbind_closed").withArg("server", serverName);
        }
        String[] words = fact.startsWith("kept ") ? fact.substring(5).trim().split("\\s+", 2) : new String[0];
        Microcopy why = words.length > 0 && words[0].matches("[a-z0-9]+(-[a-z0-9]+)*")
            ? HohenheimMicrocopy.SERVER.of("kerberos_rpcbind_why_" + words[0].replace('-', '_'))
                .withArg("detail", words.length == 2 ? words[1] : "")
            : HohenheimMicrocopy.SERVER.of("kerberos_rpcbind_why_unknown").withArg("detail", fact);
        return HohenheimMicrocopy.SERVER.of("kerberos_rpcbind_kept").withArg("server", serverName).withArg("why", why);
    }

    /** Stores a server's Kerberos through its row's save, so its keytab is encrypted as every secret is. */
    private static void storeKerberos(int serverId, RemoteMounts.@Nullable Kerberos kerberos,
                                      RemoteMounts.@Nullable KerberosFacts facts) {
        Row fresh = Objects.requireNonNull(Models.get(HostModel.class).findById(serverId), "the server");
        fresh.set(HostModel.KERBEROS_REALM, kerberos == null ? null : kerberos.realm());
        fresh.set(HostModel.KERBEROS_DOMAIN, kerberos == null ? null : kerberos.domain());
        fresh.set(HostModel.KERBEROS_KDCS, kerberos == null ? null : kerberos.kdcs());
        fresh.set(HostModel.KERBEROS_KEYTAB, kerberos == null ? null : kerberos.keytab());
        fresh.set(HostModel.KERBEROS_TAKEN_OVER, kerberos == null || facts == null ? null : facts.takenOver());
        String rpcbind = kerberos == null || facts == null ? null : facts.rpcbind();
        fresh.set(HostModel.KERBEROS_RPCBIND, rpcbind == null || rpcbind.length() <= RPCBIND_FACT_MAX ? rpcbind
            : rpcbind.substring(0, RPCBIND_FACT_MAX));
        ServerRecords.saveSet(fresh);
    }

    // -- an app that uses one --------------------------------------------------------------

    /**
     * Refuses the start of an app while a folder it mounts is not there: one of this server whose place is a pool
     * that is not open (DiskPools.placeAway), its own folders' area included, or one on another machine: one the watch
     * stored away and has not found back since is refused without asking its machine; every other is read once on its
     * server, within RemoteMounts.Shell.READ_SECONDS. One read away is marked so (its alert, its page); one whose read
     * did not end in time is not known, refused without being marked; one there has its Kerberos ticket kept first.
     *
     * @throws Violations {@code shared_folder_remote_away} naming the app, the folder and why, or
     *                    {@code instance_place_away} naming the app, its own folder and why
     */
    public static void requireThere(int instanceId) {
        requireThere(instanceId, false);
    }

    /**
     * {@link #requireThere(int)}, the data of its own folders and of its database servers included (AreaData).
     *
     * @param restoring whether the start puts the app's folders in their place itself
     */
    static void requireThere(int instanceId, boolean restoring) {
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        Integer hostId = instance == null ? null : instance.get(InstanceModel.HOST_ID);
        Row host = hostId == null ? null : Models.get(HostModel.class).findById(hostId);
        if (instance != null && host != null) {
            // Its own folders (a release's are its app's) on an area that is the place of a pool not open.
            int owner = ApplicationReleases.linkOwnerOf(instance);
            Row app = owner == instanceId ? instance
                : Objects.requireNonNullElse(Models.get(InstanceModel.class).findById(owner), instance);
            Set<Integer> owners = new LinkedHashSet<>(List.of(instanceId, owner));
            for (Row volume : Models.get(InstanceVolumeModel.class).find()
                    .where(InstanceVolumeModel.INSTANCE_ID.in(List.copyOf(owners)))
                    .where(InstanceVolumeModel.AREA_ID.isNotNull()).all()) {
                StorageAreas.Area area = StorageAreas.byId(host, volume.get(InstanceVolumeModel.AREA_ID));
                Microcopy away = area == null ? null : DiskPools.placeAway(host, area.root());
                if (away != null) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("instance_place_away")
                        .withArg("app", InstanceModel.nameOf(app))
                        .withArg("folder", String.valueOf((Object) volume.get(InstanceVolumeModel.NAME)))
                        .withArg("reason", away));
                }
            }
        }
        // A folder of this server whose place is a pool that is not open (closed while a drive is away): refused in
        // the pool's words, before any folder on another machine is asked.
        for (Row folder : SharedFolders.localFoldersMountedBy(instanceId)) {
            Row server = SharedFolders.serverOf(folder);
            Microcopy away = server == null ? null
                : DiskPools.placeAway(server, SharedFolders.areaOf(folder, server).root());
            if (away != null) {
                Row app = Models.get(InstanceModel.class).findById(instanceId);
                throw refusal(app == null ? String.valueOf(instanceId) : InstanceModel.nameOf(app), folder, away);
            }
        }
        if (instance != null && host != null) {
            AreaData.requireThere(instance, host, restoring);
        }
        List<Row> folders = SharedFolders.remoteFoldersMountedBy(instanceId);
        if (folders.isEmpty()) {
            return;
        }
        Row app = Models.get(InstanceModel.class).findById(instanceId);
        String appName = app == null ? String.valueOf(instanceId) : InstanceModel.nameOf(app);
        for (Row folder : folders) {
            Row server = SharedFolders.serverOf(folder);
            if (server == null) {
                continue;
            }
            String machine = String.valueOf((Object) folder.get(SharedFolderModel.REMOTE_ADDRESS));
            Instant awaySince = folder.get(SharedFolderModel.AWAY_SINCE);
            Integer runs = folder.get(SharedFolderModel.REMOTE_THERE_RUNS);
            if (awaySince != null && (runs == null || runs == 0)) {
                throw refusal(appName, folder, HohenheimMicrocopy.VIOLATIONS.of("shared_folder_remote_away_since")
                    .withArg("machine", machine).withArg("since", awaySince));
            }
            RemoteMounts.Facts facts = RemoteMounts.forHost(server).read(nameOf(folder), argumentsOf(folder));
            if (!facts.known()) {
                throw refusal(appName, folder, HohenheimMicrocopy.VIOLATIONS.of("shared_folder_remote_unknown")
                    .withArg("machine", machine));
            }
            if (!facts.there()) {
                judge(folder, server, false);
                throw refusal(appName, folder, HohenheimMicrocopy.VIOLATIONS.of(facts.answers()
                    ? "shared_folder_remote_not_mounted" : "shared_folder_remote_not_answering")
                    .withArg("machine", machine));
            }
            try {
                ticket(folder, server);
            } catch (Violations noTicket) {
                judge(folder, server, false);
                throw refusal(appName, folder, noTicket.all().isEmpty()
                    ? Microcopy.literal(String.valueOf(noTicket.getMessage())) : noTicket.all().getFirst().message());
            }
        }
    }

    /** @return the refusal of an app's start naming the folder and why */
    private static @NonNull Violations refusal(@NonNull String appName, @NonNull Row folder, @NonNull Microcopy why) {
        return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("shared_folder_remote_away")
            .withArg("app", appName).withArg("folder", String.valueOf((Object) folder.get(SharedFolderModel.NAME)))
            .withArg("reason", why));
    }

    // -- watching them ------------------------------------------------------------------------

    /**
     * Looks at every folder on another machine once, all at once ({@link #look} each), and waits for those looks at
     * most {@link #WATCH_WAIT_SECONDS}; a folder whose last look still runs is skipped.
     *
     * @return how many folders were looked at or are still being looked at
     */
    public static int watch() {
        Datasource datasource = Db.currentOrDefault();
        List<CompletableFuture<Void>> looks = new ArrayList<>();
        int looked = 0;
        for (Row folder : Models.get(SharedFolderModel.class).find().noCache()
                .where(SharedFolderModel.REMOTE_KIND.isNotNull()).all()) {
            Row server = SharedFolders.serverOf(folder);
            if (server == null) {
                continue;
            }
            looked++;
            int folderId = folder.get(SharedFolderModel.ID);
            if (!LOOKING.add(folderId)) {
                continue;
            }
            looks.add(WATCHERS.get().runAsync(() -> {
                try {
                    Db.run(datasource, () -> look(folder, server));
                } catch (RuntimeException failed) {
                    Blast.log("SHARED FOLDER: the look at", sourceOf(folder), "on", server.get(HostModel.NAME),
                        "failed -", failed.getMessage());
                } finally {
                    LOOKING.remove(folderId);
                }
            }));
        }
        try {
            CompletableFuture.allOf(looks.toArray(CompletableFuture[]::new)).get(WATCH_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException late) {
            Blast.log("SHARED FOLDER: a look at a folder on another machine runs past", WATCH_WAIT_SECONDS,
                "s; it goes on, bounded by its own helper calls, and the next watch skips it until it ends");
        } catch (ExecutionException failed) {
            Blast.log("SHARED FOLDER: a look failed -", failed.getMessage());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        return looked;
    }

    /**
     * Looks at one folder: reads it on its server; one not known is stored so and left as it was (no mount, no
     * judgement); one not mounted whose last mount was refused is unmounted first, so nothing that mount left on the
     * server (its mount point, its name's line) outlives it; one not mounted while its machine answers is mounted; a
     * Kerberos one there has its ticket kept. It is then marked away at once, or back only once {@link #THERE_RUNS}
     * looks in a row found it there, when the apps whose start it refused meanwhile start again.
     */
    private static void look(@NonNull Row folder, @NonNull Row server) {
        int folderId = folder.get(SharedFolderModel.ID);
        RemoteMounts.Facts facts = RemoteMounts.forHost(server).read(nameOf(folder), argumentsOf(folder));
        String refusal = folder.get(SharedFolderModel.REMOTE_REFUSAL);
        if (!facts.known()) {
            store(folderId, facts, refusal, null);
            return;
        }
        if (!facts.mounted() && !facts.other() && refusal != null) {
            try {
                RemoteMounts.forHost(server).unmount(nameOf(folder));
            } catch (RuntimeException refused) {
                Blast.log("SHARED FOLDER: what the refused mount of", sourceOf(folder), "left on",
                    server.get(HostModel.NAME), "was not taken away -", HohenheimViolations.reasonOf(refused));
            }
        }
        if (!facts.mounted() && !facts.other() && facts.answers()) {
            try {
                facts = mount(folder, server);
                refusal = null;
            } catch (RuntimeException refused) {
                refusal = HohenheimViolations.reasonOf(refused);
                Blast.log("SHARED FOLDER:", sourceOf(folder), "answers but was not mounted on",
                    server.get(HostModel.NAME), "-", refusal);
            }
        }
        boolean there = facts.there();
        if (there) {
            try {
                ticket(folder, server);
                refusal = null;
            } catch (Violations noTicket) {
                there = false;
                refusal = HohenheimViolations.reasonOf(noTicket);
                Blast.log("SHARED FOLDER:", sourceOf(folder), "has no ticket on", server.get(HostModel.NAME), "-",
                    refusal);
            }
        }
        Integer before = folder.get(SharedFolderModel.REMOTE_THERE_RUNS);
        int runs = there ? Math.min(THERE_RUNS, (before == null ? 0 : before) + 1) : 0;
        store(folderId, facts, refusal, runs);
        Instant awaySince = folder.get(SharedFolderModel.AWAY_SINCE);
        if (!there) {
            judge(folder, server, false);
        } else if (runs >= THERE_RUNS) {
            judge(folder, server, true);
            if (awaySince != null) {
                startWaiting(folder, server, awaySince);
            }
        }
    }

    /**
     * Marks a folder there or away: {@code away_since} set when it goes (with no look in a row finding it there) and
     * cleared when it is back (bookkeeping, no history), and its latch moved, whose won move sends the one alert.
     */
    private static void judge(@NonNull Row folder, @NonNull Row server, boolean there) {
        int folderId = folder.get(SharedFolderModel.ID);
        SharedFolderModel model = Models.get(SharedFolderModel.class);
        if (there) {
            model.find().where(SharedFolderModel.ID.eq(folderId)).and(SharedFolderModel.AWAY_SINCE.isNotNull())
                .assign(SharedFolderModel.AWAY_SINCE, null).updateAll();
        } else {
            model.find().where(SharedFolderModel.ID.eq(folderId)).assign(SharedFolderModel.REMOTE_THERE_RUNS, 0)
                .updateAll();
            model.find().where(SharedFolderModel.ID.eq(folderId)).and(SharedFolderModel.AWAY_SINCE.isNull())
                .assign(SharedFolderModel.AWAY_SINCE, Now.instant()).updateAll();
        }
        String name = String.valueOf((Object) folder.get(SharedFolderModel.NAME));
        String serverName = String.valueOf((Object) server.get(HostModel.NAME));
        String machine = String.valueOf((Object) folder.get(SharedFolderModel.REMOTE_ADDRESS));
        HostAlerts.of(server).judge(LATCH + folderId, there ? Presence.THERE : Presence.AWAY, Presence::ofToken,
            Alerts.about(SharedFolderModel.MODEL_ID, folderId),
            () -> new HostAlerts.Alarm(NotificationEvents.SHARED_FOLDER_AWAY,
                HohenheimMicrocopy.ALERT.of("shared_folder_away_subject").withArg("folder", name)
                    .withArg("server", serverName).withArg("machine", machine),
                HohenheimMicrocopy.ALERT.of("shared_folder_away_body").withArg("folder", name)
                    .withArg("machine", machine)),
            () -> new HostAlerts.Alarm(NotificationEvents.SHARED_FOLDER_BACK,
                HohenheimMicrocopy.ALERT.of("shared_folder_back_subject").withArg("folder", name)
                    .withArg("server", serverName).withArg("machine", machine), null));
    }

    /**
     * Starts again each app using the folder whose start was refused, or which Hohenheim stopped, while it was away
     * ({@link #startWaiting(Collection, String, Row, Instant)}).
     */
    public static void startWaiting(@NonNull Row folder, @NonNull Row server, @NonNull Instant awaySince) {
        List<Integer> apps = new ArrayList<>();
        for (Row use : Models.get(SharedFolderUseModel.class).findOf(folder.get(SharedFolderModel.ID))) {
            if (use.get(SharedFolderUseModel.TAKEN_AWAY_AT) == null) {
                apps.add(use.get(SharedFolderUseModel.INSTANCE_ID));
            }
        }
        startWaiting(apps, String.valueOf((Object) (isRemote(folder) ? sourceOf(folder)
            : folder.get(SharedFolderModel.NAME))), server, awaySince);
    }

    /**
     * Starts again each of {@code apps} whose start was refused, or which Hohenheim stopped, while a place it uses was
     * away (a folder, a pool's place): one in error since then (an app deploying through releases by its serving
     * release), one after another in its server's start order, each through the restart every refused start shares
     * (InstanceStatusReconciler), which decides again under the app's claim and records a new refusal as its cause.
     * One someone stopped stays stopped.
     *
     * AIDEV-NOTE: one background job starts them in turn, each once the one before it came up or was refused; a start
     * order's wait (StartOrder.WAIT) is ServerStarts' after a server's own start and is not held here.
     *
     * @param what the place that is back, as the log names it
     */
    public static void startWaiting(@NonNull Collection<Integer> apps, @NonNull String what, @NonNull Row server,
                                    @NonNull Instant awaySince) {
        startWaiting(apps, what, server, awaySince, null);
    }

    /** {@link #startWaiting(Collection, String, Row, Instant)}, with what is done once each had its turn. */
    static void startWaiting(@NonNull Collection<Integer> apps, @NonNull String what, @NonNull Row server,
                             @NonNull Instant awaySince, @Nullable Runnable then) {
        List<Row> waiting = new ArrayList<>();
        Set<Object> seen = new HashSet<>();
        for (int id : apps) {
            Row app = InstanceService.poweredRow(id);
            Instant stopped = app == null ? null : app.get(InstanceModel.STOPPAGE_AT);
            if (app != null && InstanceModel.STATUS_ERROR.equals(app.get(InstanceModel.STATUS)) && stopped != null
                    && !stopped.isBefore(awaySince) && seen.add(app.get(InstanceModel.ID))) {
                waiting.add(app);
            }
        }
        if (waiting.isEmpty()) {
            if (then != null) {
                HandlerSupport.inBackground(then);
            }
            return;
        }
        List<StartOrder.Place> places = ServerStarts.placesOf(waiting);
        List<Integer> turns = new ArrayList<>();
        for (int turn = 0; turn < waiting.size(); turn++) {
            turns.add(turn);
        }
        turns.sort(Comparator.comparing(places::get, StartOrder.STARTS_FIRST));
        int serverId = server.get(HostModel.ID);
        String serverName = server.get(HostModel.NAME);
        HandlerSupport.inBackground(() -> {
            InstanceService instances = new InstanceService();
            for (int turn : turns) {
                Row app = waiting.get(turn);
                Blast.log("SHARED FOLDER:", what, "is back on", serverName, "- starting", InstanceModel.nameOf(app),
                    "again");
                InstanceStatusReconciler.redeployHere(instances, app.get(InstanceModel.ID), serverId,
                    InstanceModel.nameOf(app), Set.of(InstanceModel.STATUS_ERROR));
            }
            if (then != null) {
                then.run();
            }
        });
    }
}
