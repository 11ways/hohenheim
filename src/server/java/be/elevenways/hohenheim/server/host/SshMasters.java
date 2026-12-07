package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.HostTrustSlot;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One ssh connection per set of credentials, shared by every short call made with them: the options that make an ssh
 * call attach to the OpenSSH control master of its host key pin, client identity and target, or become it; and the
 * end of that master once those credentials change or the host goes.
 *
 * AIDEV-NOTE: OpenSSH itself keeps the master ({@code ControlMaster=auto}): the first call authenticates and forks the
 * master into the background, which then lives {@link #PERSIST} past its last session. Seen on Daystrom 2026-12-07
 * (OpenSSH 10.4 on both ends, loopback): 154 ms per Docker call over a new connection, 15 ms attached to the master;
 * a socket file no master listened on was unlinked by the next call, which became the new master; with ten sessions
 * held open, an eleventh call printed "mux_client_request_session: session request failed: Session open refused by
 * peer" and "ControlSocket ... already exists, disabling multiplexing", then ran over a connection of its own and
 * exited 0 with its output. That fallback is OpenSSH's, seen on 10.4 only; a stream, which holds its session for its
 * whole life, never takes the master (ProcessDockerTransport), so ten of them cannot fill sshd's MaxSessions.
 *
 * AIDEV-NOTE: the socket is named by a digest of the credentials (each length-prefixed, the pin normalised), never by
 * the host alone, so a rotated key, a new pin or another target never rides a master another authenticated, and the
 * master of credentials a write replaced or a removal took is ended at once ({@link #install}). It lies in a folder of
 * this controller's own runtime folder (systemd's RuntimeDirectory, else the login's XDG_RUNTIME_DIR, else its
 * temporary folder: the service's private /tmp under systemd's PrivateTmp), made owner-only as it is created, since
 * whoever reaches the socket runs commands on the host. Where that folder is not this user's alone, or the socket's
 * path would pass the kernel's limit, calls connect each on their own, as they did before.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SshMasters {

    /** How long a master stays after its last session ended. */
    static final Duration PERSIST = Duration.ofSeconds(60);

    /** How often a master asks the host whether it is still there; three silent asks end it. */
    private static final Duration ALIVE_INTERVAL = Duration.ofSeconds(15);

    /** How long asking a master to end may take. */
    private static final Duration END_TIMEOUT = Duration.ofSeconds(10);

    /**
     * The longest socket path: a unix socket's 108 bytes less what ssh adds to it while it makes the socket (a dot and
     * 16 random characters) and a margin.
     */
    private static final int MAX_SOCKET_PATH = 88;

    /** The only mode the socket folder may have. */
    private static final Set<PosixFilePermission> OWNER_ONLY = EnumSet.of(PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);

    /** The write attribute holding the masters a host write or removal is about to end. */
    private static final String ENDING = "hohenheim.ssh_masters.ending";

    /** Whether a refused folder or path was logged already: it is said once, not on every call. */
    private static final AtomicBoolean SAID = new AtomicBoolean();

    private static volatile boolean installed;

    private SshMasters() {
    }

    /**
     * @param credentials what decides which connection a call may share ({@link HostKeys#sharedCredentials})
     * @return the ssh options sharing the master of exactly these credentials; empty where none can be shared safely
     */
    public static @NonNull List<String> options(@NonNull List<String> credentials) {
        Path socket;
        try {
            socket = socketOf(credentials, folder());
        } catch (IOException unkept) {
            refused(unkept.getMessage());
            return List.of();
        }
        return List.of(
            "-o", "ControlMaster=auto",
            "-o", "ControlPath=" + socket,
            "-o", "ControlPersist=" + PERSIST.toSeconds(),
            "-o", "ServerAliveInterval=" + ALIVE_INTERVAL.toSeconds(),
            "-o", "ServerAliveCountMax=3");
    }

    /**
     * Ends the master of these credentials, its sessions with it ({@code ssh -O exit}), when one listens; a call after
     * it connects anew with whatever credentials it is given.
     */
    public static void end(@NonNull List<String> credentials) {
        Path socket;
        try {
            socket = socketOf(credentials, folderPath());
        } catch (IOException noSocket) {
            return;
        }
        if (!Files.exists(socket, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            ProcessOutcome ended = Subprocess.of(ServerPrograms.SSH.command(), "-o", "ControlPath=" + socket,
                    "-O", "exit", "--", "hohenheim-master")
                .stderrLimit(4096).timeout(END_TIMEOUT).stopGrace(Duration.ZERO).run();
            if (!ended.succeeded()) {
                Blast.log("SSH: the master at", socket, "did not end -", ended.stderr().text().trim());
            }
        } catch (RuntimeException notRun) {
            Blast.log("SSH: could not ask the master at", socket, "to end -", notRun.getMessage());
        }
    }

    /**
     * Ends a host's master when a write changes its pin, client identity or target (a rotation, a re-pin, a new
     * address) and when the host is removed, on every lane that writes or removes it; idempotent.
     */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        HostModel.SCHEMA.addBeforeWriteHook(context -> {
            Row row = context.getRow();
            Row stored = row == null ? null : StoredRows.of(Models.get(HostModel.class), row);
            if (stored != null && (row.changes(HostTrustSlot.SSH.material(), stored)
                    || row.changes(HostTrustSlot.SSH.clientPrivate(), stored)
                    || row.changes(HostModel.SSH_TARGET, stored))) {
                List<String> credentials = HostKeys.sharedCredentials(stored);
                if (credentials != null) {
                    context.setAttribute(ENDING, List.of(credentials));
                }
            }
        });
        HostModel.SCHEMA.addAfterSaveHook(context -> endAll(context.getAttribute(ENDING)));
        HostModel.SCHEMA.addBeforeRemoveHook(context -> {
            List<List<String>> ending = new ArrayList<>();
            context.eachDoomedRow(doomed -> {
                List<String> credentials = HostKeys.sharedCredentials(doomed);
                if (credentials != null) {
                    ending.add(credentials);
                }
            });
            context.setAttribute(ENDING, ending);
        });
        HostModel.SCHEMA.addAfterRemoveHook(context -> endAll(context.getAttribute(ENDING)));
    }

    private static void endAll(@Nullable Object ending) {
        if (ending instanceof List<?> all) {
            for (Object each : all) {
                if (each instanceof List<?> credentials) {
                    end(credentials.stream().map(String::valueOf).toList());
                }
            }
        }
    }

    /** @return the socket of these credentials: each field length-prefixed, so no two sets of fields join alike */
    private static @NonNull Path socketOf(@NonNull List<String> credentials, @NonNull Path folder) throws IOException {
        StringBuilder fields = new StringBuilder();
        for (String field : credentials) {
            fields.append(field.length()).append(':').append(field).append('\n');
        }
        String digest = DigestAlgorithm.SHA_256.hex(fields.toString().getBytes(StandardCharsets.UTF_8));
        Path socket = folder.resolve("m-" + digest.substring(0, 24));
        if (socket.toString().length() > MAX_SOCKET_PATH || socket.toString().contains("%")) {
            throw new IOException("its socket path " + socket + " is longer than a unix socket takes");
        }
        return socket;
    }

    /**
     * AIDEV-NOTE: a test JVM's temporary folder is nested deep enough (zenit-dev's per-fork folder) that a socket in it
     * passes the kernel's limit, which is why the runtime folders come first.
     *
     * @return where this controller's master sockets lie, made or not
     */
    private static @NonNull Path folderPath() {
        String runtime = System.getProperty("java.io.tmpdir");
        for (String variable : List.of("XDG_RUNTIME_DIR", "RUNTIME_DIRECTORY")) {
            String declared = System.getenv(variable);
            if (declared != null && !declared.isBlank() && Files.isDirectory(Path.of(declared))) {
                runtime = declared;
            }
        }
        return Path.of(runtime, "hohenheim-ssh-" + ControllerIdentity.token());
    }

    /**
     * @return this controller's folder of master sockets, made owner-only in the call that makes it
     * @throws IOException when it is a link, another user's, or open to anyone but its owner
     */
    static @NonNull Path folder() throws IOException {
        Path folder = folderPath();
        try {
            Files.createDirectory(folder, PosixFilePermissions.asFileAttribute(OWNER_ONLY));
        } catch (FileAlreadyExistsException there) {
            // Made before, by this controller or by someone else: judged below either way.
        } catch (UnsupportedOperationException noPosix) {
            throw new IOException("its folder " + folder + " cannot carry owner-only permissions", noPosix);
        }
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("its folder " + folder + " is not a folder of its own");
        }
        String owner = Files.getOwner(folder, LinkOption.NOFOLLOW_LINKS).getName();
        Set<PosixFilePermission> mode = Files.getPosixFilePermissions(folder, LinkOption.NOFOLLOW_LINKS);
        if (!owner.equals(System.getProperty("user.name")) || !mode.equals(OWNER_ONLY)) {
            throw new IOException("its folder " + folder + " is " + owner + "'s with mode "
                + PosixFilePermissions.toString(mode) + ", not this user's alone");
        }
        return folder;
    }

    private static void refused(@Nullable String why) {
        if (SAID.compareAndSet(false, true)) {
            Blast.log("SSH: calls to a host each open a connection of their own; no master is shared, as", why);
        }
    }
}
