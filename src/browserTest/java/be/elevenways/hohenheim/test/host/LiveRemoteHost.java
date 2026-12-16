package be.elevenways.hohenheim.test.host;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.ProcessDockerTransport;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.SshMasters;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.security.SshKeyType;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.protoblast.server.process.Termination;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

/**
 * The enrollment facts for a GENUINELY REMOTE Docker host, supplied out of band by an
 * operator in {@code ~/.config/hohenheim-livehost/livehost.properties}; when that file
 * is absent every live-remote test skips, exactly like the Docker-socket assumption.
 *
 * AIDEV-NOTE: the fixture supplies ONE thing the product would otherwise mint itself --
 * the per-host client PRIVATE key -- because installing a freshly generated public half
 * into a real host's authorized_keys is an operator act no unattended test can perform.
 * Everything else (scan, pin, confirm, admit, connect, mismatch, re-pin) runs the
 * product's own code against the real machine. The recorded {@code fingerprint} MUST be
 * read on the host's own console; a fingerprint copied out of a scan would make the
 * confirmation step decorative, which is precisely what the ceremony exists to prevent.
 */
public final class LiveRemoteHost {

    /** Where an operator records the enrollment facts. */
    public static final Path CONFIG = Path.of(System.getProperty("user.home"),
        ".config", "hohenheim-livehost", "livehost.properties");

    /** The ssh port a {@code target} without one connects to. */
    private static final int SSH_PORT = 22;

    private final String target;
    private final String identityPrivateKey;
    private final Path identityPath;
    private final String fingerprint;
    private final String backupPath;

    private LiveRemoteHost(Properties properties) throws IOException {
        this.target = require(properties, "target");
        this.fingerprint = require(properties, "fingerprint");
        this.backupPath = require(properties, "backup_path");
        this.identityPath = Path.of(require(properties, "identity"));
        this.identityPrivateKey = Files.readString(this.identityPath, StandardCharsets.UTF_8);
    }

    /** The configured host, or null when no operator enrolled one on this machine. */
    public static LiveRemoteHost configured() {
        if (!Files.isReadable(CONFIG)) {
            return null;
        }
        Properties properties = new Properties();
        try (var in = Files.newInputStream(CONFIG)) {
            properties.load(in);
            return new LiveRemoteHost(properties);
        } catch (IOException e) {
            throw new UncheckedIOException("Unreadable " + CONFIG, e);
        }
    }

    /**
     * THE gate of every live-remote class: the configured host with its ssh port answering, or a {@code remote-host}
     * skip naming what is missing -- never a setUp failure for a host that is merely down (the
     * {@link LiveIncusHost#requirePrimary} rule); then established a test server over its own pinned lane
     * ({@link LiveTestServer}), the enrolment itself vouching for nothing.
     */
    public static @NonNull LiveRemoteHost requireAvailable() {
        LiveRemoteHost host = configured();
        LiveLane.require(LiveLane.Need.REMOTE_HOST, host != null,
            "no live remote host enrolled at " + CONFIG);
        HostKeys.Target ssh = HostKeys.parseTarget(host.target);
        LiveLane.requireReachable(LiveLane.Need.REMOTE_HOST, "ssh lane " + host.target,
            ssh.host(), ssh.port() > 0 ? ssh.port() : SSH_PORT);
        LiveTestServer.establish(LiveLane.Need.REMOTE_HOST, host.target, host.pinnedShell());
        return host;
    }

    /** @return a shell whose every script is one exchange over {@link #verifiedShell}; unreached is a failed result */
    private @NonNull HostShell pinnedShell() {
        return (script, timeoutSeconds) -> {
            try {
                return new HostShell.Result(0, verifiedShell().exec(script));
            } catch (IOException | RuntimeException failed) {
                return new HostShell.Result(255, String.valueOf(failed.getMessage()));
            }
        };
    }

    /** {@code [user@]host[:port]} as the product's own target parser takes it. */
    public String target() {
        return this.target;
    }

    /** The fingerprint an operator read ON THE HOST ITSELF, never from a scan. */
    public String fingerprint() {
        return this.fingerprint;
    }

    /** The dedicated parent of the live backup runs, never a cleanup target. */
    public String backupPath() {
        return this.backupPath;
    }

    /**
     * Enrol the host and give it the operator-installed client identity, leaving it at
     * the BOTTOM of the trust ceremony: no pin, unconfirmed, unadmitted.
     */
    public Row enrol(String name) {
        HostModel model = Models.get(HostModel.class);
        Row row = model.findByName(name);
        if (row == null) {
            row = model.createEmptyRow();
            row.set(HostModel.NAME, name);
        }
        row.set(HostModel.MODE, HostModel.MODE_SSH);
        row.set(HostModel.SSH_TARGET, this.target);
        row.set(HostModel.HOST_KEY, null);
        row.set(HostModel.HOST_KEY_FINGERPRINT, null);
        row.set(HostModel.HOST_KEY_OFFERED, null);
        row.set(HostModel.HOST_KEY_VERIFIED, false);
        row.set(HostModel.PREFLIGHT_OK, false);
        row.set(HostModel.ADMISSION, HostModel.ADMISSION_BLOCKED);
        row.set(HostModel.POSTURE, HostModel.POSTURE_SHARED_CONTAINER);
        row.set(HostModel.IDENTITY_PRIVATE_KEY, this.identityPrivateKey);
        model.save(row);
        HostFixtures.acknowledgePosture(row);
        return model.findByName(name);
    }

    /**
     * The host's current key line, ACCEPTED only if its digest equals the fingerprint an
     * operator read out of band -- the ceremony a free-form target (the backup lane) has
     * no host record to walk, expressed as an assertion instead of a form.
     *
     * @throws IllegalStateException when the scan disagrees with the recorded fingerprint
     */
    public String scanVerifiedKeyLine() throws IOException {
        // AIDEV-NOTE: -t ed25519, the one type read below: ssh-keyscan otherwise opens one unauthenticated
        // connection per key type, and OpenSSH 10's PerSourcePenalties (noauth) on daystrom then refused this
        // machine's next real connection mid-test ("Connection reset", run 1957).
        ProcessOutcome scan = Subprocess.of("ssh-keyscan", "-T", "10", "-t", SshKeyType.ED25519.keyscanType(), "--",
            HostKeys.parseTarget(this.target).host()).timeout(Duration.ofSeconds(30)).runChecked();
        for (String line : scan.stdout().text().split("\n")) {
            if (!line.startsWith("#") && line.contains("ssh-ed25519 ")) {
                String keyLine = HostKeys.keyLineOf(line);
                String scanned = HostKeys.fingerprintOf(keyLine);
                if (!scanned.equals(this.fingerprint)) {
                    throw new IllegalStateException("Scanned " + scanned + " but the"
                        + " out-of-band fingerprint is " + this.fingerprint);
                }
                return keyLine;
            }
        }
        throw new IOException("ssh-keyscan offered no ed25519 key for " + this.target);
    }

    /**
     * A shell on this host over the product's OWN pinned ssh argv, pinned to {@link #scanVerifiedKeyLine}, but never
     * through a backup target: "the file is there" is never the target vouching for itself.
     */
    public @NonNull Shell verifiedShell() throws IOException {
        return new Shell(scanVerifiedKeyLine());
    }

    /** @return this host's Docker daemon, over the product's own pinned ssh argv to {@code docker system dial-stdio} */
    public @NonNull DockerClient docker() throws IOException {
        return new DockerClient(this.dockerTransport());
    }

    /**
     * @return the transport {@link #docker} speaks over, its ordinary calls sharing one connection and its streams on
     *         their own as the product's Docker lane does (HostService), for a test that steers what one exchange answers
     */
    public @NonNull ProcessDockerTransport dockerTransport() throws IOException {
        String keyLine = scanVerifiedKeyLine();
        List<String> identity = List.of("-o", "IdentitiesOnly=yes", "-i", this.identityPath.toString(),
            "-o", "ConnectTimeout=10");
        List<String> shared = new ArrayList<>(identity);
        shared.addAll(SshMasters.options(List.of("hohenheim-livetest", keyLine, this.target,
            this.identityPrivateKey)));
        List<String> calls = HostKeys.pinnedArgv("hohenheim-livetest", keyLine, this.target, shared);
        calls.addAll(ProcessDockerTransport.DIAL_STDIO);
        List<String> own = HostKeys.pinnedArgv("hohenheim-livetest", keyLine, this.target, identity);
        own.addAll(ProcessDockerTransport.DIAL_STDIO);
        return new ProcessDockerTransport(calls, own);
    }

    /** @return this machine's own host name, what a remote {@code uname -n} must differ from; empty when unknown */
    public static @NonNull String localHostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (IOException e) {
            return "";
        }
    }

    @FunctionalInterface
    public interface Fetch {
        void into(@NonNull Path destination) throws IOException;
    }

    /** Commands and reads on the remote host, each one ssh exchange with the operator-installed identity. */
    public final class Shell {

        private final String keyLine;
        private final String ownershipMarker = ".owner-" + UUID.randomUUID();
        private String ownedDirectory;
        private String directoryIdentity;

        private Shell(String keyLine) {
            this.keyLine = keyLine;
        }

        /** SFTP refuses a missing target, so the pinned fixture creates a private directory before the check. */
        public @NonNull String createBackupDirectory() throws IOException {
            Path base = Path.of(backupPath());
            if (ownedDirectory != null || !base.isAbsolute() || base.getParent() == null
                    || !base.equals(base.normalize()) || backupPath().chars().anyMatch(Character::isISOControl)) {
                throw new IOException("Expected one dedicated absolute backup_path per live backup fixture");
            }
            String path = base.resolve("run-" + UUID.randomUUID()).toString();
            String parent = HostShell.quote(base.toString());
            String child = HostShell.quote(path);
            // Only the last component of the configured parent may be missing. Refuse redirected or shared writes.
            String identity = exec("umask 077 && test \"$(realpath -m -- " + parent + ")\" = " + parent
                + " && (test -d " + parent + " || mkdir -- " + parent + " || test -d " + parent + ")"
                + " && test ! -L " + parent + " && test -O " + parent
                + " && stat -c %A -- " + parent + " | grep -Eq '^d....-..-.$'"
                + " && mkdir -- " + child + " && mkdir -- " + child + "/" + ownershipMarker
                + " && stat -c '%d:%i' -- " + child);
            if (!identity.matches("[0-9]+:[0-9]+")) {
                throw new IOException("Could not verify the newly created backup directory");
            }
            directoryIdentity = identity;
            ownedDirectory = path;
            return path;
        }

        /** Include hidden staging files in the independent inventory of this run. */
        public @NonNull String backupFiles() throws IOException {
            if (ownedDirectory == null) {
                throw new IOException("No verified backup directory");
            }
            return exec("find " + HostShell.quote(ownedDirectory) + " -type f -printf '%P\\n'");
        }

        /** Refuse cleanup if the pinned host no longer has the directory this shell created. */
        public void removeBackupDirectory() throws IOException {
            if (ownedDirectory == null) {
                return;
            }
            String directory = HostShell.quote(ownedDirectory);
            exec("test \"$(realpath -e -- " + directory + ")\" = " + directory
                + " && test \"$(stat -c '%d:%i' -- " + directory + ")\" = " + HostShell.quote(directoryIdentity)
                + " && rmdir -- " + directory + "/" + ownershipMarker
                + " && rm -r --one-file-system -- " + directory);
            ownedDirectory = null;
        }

        /**
         * @return the command's trimmed stdout
         * @throws IOException when it timed out or exited non-zero, naming its stderr
         */
        public @NonNull String exec(@NonNull String command) throws IOException {
            // stderr stays SEPARATE: the ssh client prints advisories there (the post-quantum-kex warning against an
            // older sshd, for one) and folding them into stdout would corrupt every answer this is asked for.
            ProcessOutcome outcome = Subprocess.of(this.argv(command)).timeout(Duration.ofSeconds(60)).runChecked();
            if (outcome.termination() == Termination.TIMED_OUT) {
                throw new IOException("remote command timed out: " + command);
            }
            if (outcome.exitCode() != 0) {
                throw new IOException("remote command failed (" + outcome.exitCode()
                    + "): " + command + " -- " + outcome.stderr().text().trim());
            }
            return outcome.stdout().text().trim();
        }

        /** Stream a remote file down through the independent SSH connection. */
        public void fetch(@NonNull String remotePath, @NonNull Path destination) throws IOException {
            prepareFetch(remotePath).into(destination);
        }

        /** Resolve the controller-scoped known_hosts file now, but read no remote bytes until after total loss. */
        public @NonNull Fetch prepareFetch(@NonNull String remotePath) {
            List<String> command = this.argv("cat -- " + HostShell.quote(remotePath));
            return destination -> {
                ProcessOutcome outcome;
                try (OutputStream file = Files.newOutputStream(destination)) {
                    outcome = Subprocess.of(command).stdoutTo(file).timeout(Duration.ofSeconds(120)).runChecked();
                }
                if (!outcome.succeeded()) {
                    throw new IOException("remote fetch failed for " + remotePath + ": " + outcome.describe());
                }
            };
        }

        private List<String> argv(String command) {
            List<String> argv = HostKeys.pinnedArgv("hohenheim-livetest", this.keyLine, LiveRemoteHost.this.target,
                List.of("-o", "IdentitiesOnly=yes", "-i", LiveRemoteHost.this.identityPath.toString(),
                    "-o", "ConnectTimeout=10"));
            argv.add(command);
            return argv;
        }
    }

    private static String require(Properties properties, String key) throws IOException {
        String value = properties.getProperty(key);
        if (value == null || value.isBlank()) {
            throw new IOException(CONFIG + " has no '" + key + "'");
        }
        return value.trim();
    }
}
