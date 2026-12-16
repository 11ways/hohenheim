package be.elevenways.hohenheim.server.files;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.AccountRows;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.server.http.ExternalUrls;
import java.util.List;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import be.elevenways.zenit.sftp.server.SftpSessionInfo;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.common.security.PrincipalRef;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.cluster.ClusterSftp;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.zenit.common.peer.SpokenForPrincipal;
import be.elevenways.hohenheim.server.DataDirectory;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.setting.SettingDefinition;
import be.elevenways.zenit.sftp.server.SftpConfig;
import be.elevenways.zenit.sftp.server.SftpServer;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

/**
 * The boot stage of Hohenheim's own SFTP server for app files: started from the {@code hohenheim.sftp} settings, over
 * {@link InstanceSftpRealm}, stopped at shutdown.
 *
 * AIDEV-NOTE: no role gate, deliberately: the server serves exactly what the Files tab serves, and every node that
 * renders the panel serves the Files tab (its lane reaches remote hosts through their Docker transport). A server that
 * is enabled but failed to start is not a refused boot: the failure is logged and kept, and the dashboard's attention
 * band names it (AttentionCollector), because a listener nobody can reach must find the operator.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public final class HohenheimSftp {

    private static @Nullable SftpServer running;
    private static @Nullable String failure;

    private HohenheimSftp() {
    }

    /** @return the configured port while SFTP is enabled, the one the SSH ban rule also covers; null when off */
    public static @Nullable Integer enabledPort() {
        if (!HohenheimSettings.isOn(HohenheimSettings.Sftp.ENABLED)) {
            return null;
        }
        int port = valueOf(HohenheimSettings.Sftp.PORT);
        return port > 0 && port <= 65535 ? port : null;
    }

    /** @return the address the Files tab tells people to connect to, null to show the page's own host */
    public static @Nullable String publicHost() {
        String host = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sftp.PUBLIC_HOST);
        return host == null || host.isBlank() ? null : host.strip();
    }

    /**
     * @return the server's settings, the spool under the data path, keeping the host's disk reserve free
     *         ({@link DatabaseBackups#DUMP_FREE_RESERVE_BYTES}, every staging lane's)
     */
    public static @NonNull SftpConfig configured() {
        String bind = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sftp.BIND_ADDRESS);
        Path spool = DataDirectory.resolve("sftp", "spool");
        return new SftpConfig(bind == null || bind.isBlank() ? null : bind.strip(),
            valueOf(HohenheimSettings.Sftp.PORT),
            valueOf(HohenheimSettings.Sftp.MAX_SESSIONS),
            valueOf(HohenheimSettings.Sftp.MAX_SESSIONS_PER_ACCOUNT),
            Duration.ofMinutes(valueOf(HohenheimSettings.Sftp.IDLE_TIMEOUT_MINUTES)),
            spool, DatabaseBackups.DUMP_FREE_RESERVE_BYTES, SftpConfig.FAILED_LOGINS);
    }

    /**
     * Starts the server when SFTP is enabled; idempotent, a running server is replaced. A failure to start is kept
     * for {@link #failure()} and logged, never thrown.
     */
    public static synchronized void startIfEnabled() {
        stop();
        failure = null;
        if (!HohenheimSettings.isOn(HohenheimSettings.Sftp.ENABLED)) {
            return;
        }
        try {
            SftpConfig config = configured();
            running = SftpServer.on(config).realm(new InstanceSftpRealm()).voucher(ClusterSftp.VOUCHER).start();
            // Read whether this server has a master now, so no login pays for it.
            LinkedServers.hasMaster();
            Blast.slog("hohenheim.sftp_started", Map.of("port", running.port(),
                "fingerprint", running.hostKeyFingerprint()));
        } catch (IOException | RuntimeException refused) {
            failure = HohenheimViolations.reasonOf(refused);
            Blast.slog("hohenheim.sftp_failed", Map.of("error", failure));
        }
    }

    /** Ends every session and stops listening; idempotent. */
    public static synchronized void stop() {
        SftpServer server = running;
        running = null;
        if (server != null) {
            server.stop();
        }
    }

    /** @return the running server, null while SFTP is off, failed or stopped */
    public static synchronized @Nullable SftpServer server() {
        return running;
    }

    /**
     * The open SFTP sessions on one tree (an app's files, a site's) the viewer may see: their own, and every one for an
     * operator, whichever spelling of the tree their login used (an app's code or its id).
     *
     * @return oldest first; empty while SFTP is off or stopped
     */
    public static @NonNull List<SftpSessionInfo> openOn(@NonNull AccessContext access, @NonNull FileRoot root) {
        SftpServer server = server();
        if (server == null) {
            return List.of();
        }
        PrincipalRef viewer = access.principal().reference();
        boolean operator = HohenheimAccess.isAdmin(access);
        List<SftpSessionInfo> shown = new ArrayList<>();
        for (SftpSessionInfo session : server.sessions().open(access)) {
            if (root.equals(InstanceSftpRealm.rootOf(session.mountName()))
                    && (operator || session.account().equals(viewer))) {
                shown.add(session);
            }
        }
        return shown;
    }

    /**
     * Ends one session the viewer may see on this tree ({@link #openOn}); its connection closes at once.
     *
     * @throws Violations when no such session is open there for this viewer
     */
    public static void end(@NonNull AccessContext access, @NonNull FileRoot root, @NonNull String sessionId) {
        SftpServer server = server();
        boolean seen = openOn(access, root).stream().anyMatch(session -> session.id().equals(sessionId));
        if (!seen || server == null || !server.sessions().end(sessionId)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("sftp_session_gone"));
        }
    }

    /** @return why the enabled server did not start, null when it runs or was never asked to */
    public static synchronized @Nullable String failure() {
        return failure;
    }

    /**
     * How files get into an app, as its read tells an assistant: by SFTP when it runs (the address, the port, the
     * reader's own login, the password an API key of these scopes is), else that it is off and who turns it on; a
     * tool's text write is the only other way in, and an upload slot ({@code request_upload_path}) is never one.
     *
     * AIDEV-NOTE: the SFTP settings are host-only and read once at start (the 2026-10-07 setting-authority rule), so
     * no tool turns SFTP on; the words say so instead of offering a setting a tool would be refused (found 2026-11-29
     * on Daystrom: an assistant brought a 2.8 GB archive in by hand, nothing having said SFTP was off).
     *
     * @param apps  the apps' keys, every one read in one statement
     * @param write whether the reader may change files, so the password's scopes include writing
     * @return per app key, its way in
     */
    public static @NonNull Map<String, Microcopy> waysIn(@NonNull Collection<String> apps,
                                                         @NonNull AccessContext reader, boolean write) {
        return waysIn(InstanceModel.MODEL_ID, apps, reader, write);
    }

    /**
     * How a shared folder is opened from anywhere, as its read tells an assistant and its page will show it (FO183
     * screen 2, "From anywhere"): the address with the port and the reader's own sign-in in one line, and what the
     * password is; else that SFTP is off or failed, as {@link #waysIn} says it for an app.
     *
     * @param folders the folders' keys
     * @param write   whether the reader may change files, so the password's scopes include writing
     * @return per folder key, its way in
     */
    public static @NonNull Map<String, Microcopy> folderWaysIn(@NonNull Collection<String> folders,
                                                               @NonNull AccessContext reader, boolean write) {
        return waysIn(SharedFolderModel.MODEL_ID, folders, reader, write);
    }

    /** {@link #waysIn} of the trees of one model: an app's or a shared folder's, worded by {@link #kindOf}. */
    private static @NonNull Map<String, Microcopy> waysIn(@NonNull Identifier model, @NonNull Collection<String> keys,
                                                          @NonNull AccessContext reader, boolean write) {
        String kind = kindOf(model);
        Map<String, Microcopy> ways = new LinkedHashMap<>();
        SftpServer server = server();
        if (server == null) {
            Microcopy off = failure() != null && HohenheimSettings.isOn(HohenheimSettings.Sftp.ENABLED)
                ? HohenheimMicrocopy.HOHENHEIM.of(kind + "_files_way_sftp_failed")
                : HohenheimMicrocopy.HOHENHEIM.of(kind + "_files_way_sftp_off")
                    .withArg("setting", HohenheimSettings.Sftp.ENABLED.getPath());
            keys.forEach(key -> ways.put(key, off));
            return ways;
        }
        String host = hostShown();
        // Asked on a master that speaks for the reader, the files live HERE, on the server the master manages: the
        // way in names this server, never "this server's own address", which reads as the master's.
        if (reader.principal() instanceof SpokenForPrincipal) {
            return heldWaysIn(model, keys, reader);
        }
        PrincipalRef account = reader.principal().reference();
        Row user = account == null ? null : AccountRows.currentEnabledByPrincipalId(account.id());
        String email = user == null ? null : user.get(UserModel.EMAIL);
        Microcopy way = HohenheimMicrocopy.HOHENHEIM
            .of(kind + (host == null ? "_files_way_sftp_here" : "_files_way_sftp"))
            .withArg("host", host == null ? "" : host)
            .withArg("port", String.valueOf(server.port()))
            .withArg("scopes", String.join(" ", InstanceSftpRealm.passwordScopes(reader, write)))
            .withArg("own", String.valueOf(InstanceSftpRealm.passwordWorks(reader, model, write)));
        InstanceSftpRealm.mountNames(model, keys).forEach((key, mount) ->
            ways.put(key, way.withArg("user", email == null ? "" : InstanceSftpRealm.username(email, mount))));
        return ways;
    }

    /**
     * Where a reader opens shared folders from anywhere, as a folder's page shows it (FO183 screen 2, "From anywhere"):
     * the address with its port, and the reader's own sign-in per folder.
     *
     * @return per folder key, its address and the reader's sign-in; empty while SFTP does not run here, while no address
     *         is set for it ({@link #folderWaysIn} says those in words), or for a reader with no address of their own
     */
    public static @NonNull Map<String, FolderAddress> folderAddresses(@NonNull Collection<String> folders,
                                                                     @NonNull AccessContext reader) {
        Map<String, FolderAddress> addresses = new LinkedHashMap<>();
        SftpServer server = server();
        String host = hostShown();
        PrincipalRef account = reader.principal().reference();
        Row user = account == null ? null : AccountRows.currentEnabledByPrincipalId(account.id());
        String email = user == null ? null : user.get(UserModel.EMAIL);
        if (server == null || host == null || email == null || folders.isEmpty()) {
            return addresses;
        }
        String address = "sftp://" + host + ":" + server.port();
        InstanceSftpRealm.mountNames(SharedFolderModel.MODEL_ID, folders).forEach((folder, mount) ->
            addresses.put(folder, new FolderAddress(address, InstanceSftpRealm.username(email, mount))));
        return addresses;
    }

    /**
     * A shared folder's way in from anywhere.
     *
     * @param address the SFTP address with its port
     * @param user    the reader's own sign-in for that folder
     */
    public record FolderAddress(@NonNull String address, @NonNull String user) {
    }

    /** @return the address the way in names, null when only the page's own host can say it */
    private static @Nullable String hostShown() {
        String host = publicHost();
        if (host == null) {
            String base = ExternalUrls.configuredBase();
            host = base == null ? null : URI.create(base).getHost();
        }
        return host;
    }

    /**
     * How a person this server's master speaks for gets large files into apps, sites or shared folders held here: by
     * SFTP at this
     * server, signed in as themselves (their own address on the master, then the thing's code) with their own key or
     * an API key of theirs there, which the master vouches for (ClusterSftp).
     *
     * @param model the apps', the sites' or the shared folders' model
     * @return per key, its way in; empty for a reader no master speaks for, or while SFTP does not run here; asks for
     *         nothing more for a reader no master speaks for
     */
    public static @NonNull Map<String, Microcopy> heldWaysIn(@NonNull Identifier model,
                                                             @NonNull Collection<String> keys,
                                                             @NonNull AccessContext reader) {
        Map<String, Microcopy> ways = new LinkedHashMap<>();
        if (!(reader.principal() instanceof SpokenForPrincipal)) {
            return ways;
        }
        SftpServer server = server();
        Row master = server == null ? null : LinkedServers.master();
        if (server == null || master == null) {
            return ways;
        }
        String kind = kindOf(model);
        String host = hostShown();
        Microcopy held = HohenheimMicrocopy.HOHENHEIM
            .of(kind + (host == null ? "_files_way_sftp_held_here" : "_files_way_sftp_held"))
            .withArg("server", LinkedServers.ownName())
            .withArg("master", String.valueOf((Object) master.get(LinkedServerModel.NAME)))
            .withArg("host", host == null ? "" : host)
            .withArg("port", String.valueOf(server.port()));
        InstanceSftpRealm.mountNames(model, keys).forEach((key, mount) -> ways.put(key, held.withArg("code", mount)));
        return ways;
    }

    /**
     * @return the word a tree's ways in are worded under: {@code app}, {@code site} or {@code folder}
     * @throws IllegalArgumentException for a model whose files are no tree here
     */
    private static @NonNull String kindOf(@NonNull Identifier model) {
        if (InstanceModel.MODEL_ID.equals(model)) {
            return "app";
        }
        if (SiteModel.MODEL_ID.equals(model)) {
            return "site";
        }
        if (SharedFolderModel.MODEL_ID.equals(model)) {
            return "folder";
        }
        throw new IllegalArgumentException("No way in is worded for " + model);
    }

    private static int valueOf(@NonNull SettingDefinition<Integer> setting) {
        Integer value = Zenit.SETTINGS_VALUES.getValue(setting);
        return value != null ? value : setting.getDefaultValue();
    }
}
