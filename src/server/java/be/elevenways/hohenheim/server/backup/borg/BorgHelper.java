package be.elevenways.hohenheim.server.backup.borg;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.DockerReconciler;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.runtime.WorkloadNetworks;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.server.util.Tar;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One Borg command, run in a container of its own on a server, against one repository: the container and its network
 * exist for that command alone and are removed when it ended.
 *
 * AIDEV-NOTE: what must not go wrong, each measured on Daystrom (design BG0 2e and 2d). Every container gets a NEW
 * random {@code BORG_HOST_ID}: two helpers sharing one read each other's repository lock as their own and break the
 * index. No secret is an environment variable, an argument or a label: the passphrase, the SSH key, the known host key
 * and a given repository key are files put into the created container before it starts ({@code putArchiveEntries}),
 * so {@code docker inspect} and the process list show none; Borg reads the passphrase through
 * {@code BORG_PASSCOMMAND}. An exported key is written to a file there and read back before the container goes, never
 * printed, so the daemon's log of the container holds no key either. The network reaches the repository's one address
 * and port and nothing else (WorkloadNetworkPolicy.reachingRules), applied and verified before the container exists.
 *
 * AIDEV-NOTE: the address the guard resolved is the one ssh dials: the helper's ssh configuration names it by that
 * address under a fixed alias, and the confirmed host key is checked under that alias, so a name resolving elsewhere
 * later cannot take the connection past the network's one destination.
 *
 * AIDEV-TODO: VerifyWorkloadIsolation does not watch a helper's network yet: its inventory comes from records, and a
 * helper has none. A Test or Save helper lives minutes and its rules are verified before it starts; module 2's
 * hours-long runs need the destination on the network's labels and the sweep reading reachingRules for each.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class BorgHelper {

    /** The ssh name the helper's own configuration gives the repository's server. */
    static final String ALIAS = "repository";

    /** Where the secrets lie in the helper, readable by its root alone. */
    private static final String SECRETS = "run/hohenheim-borg/";

    /** Where Borg writes what it exports, read back before the helper goes. */
    public static final String EXPORT_FILE = "/" + SECRETS + "out/key";

    /**
     * Where ssh writes its own errors ({@code -E}), read back after the command: Borg passes ssh's stderr on only when
     * it read it before it saw the connection end, which it does not always do (a refused host key went unsaid).
     */
    private static final String SSH_LOG = "/" + SECRETS + "out/ssh.log";

    /** The repository in an argument list: replaced by the repository as the helper's Borg names it. */
    public static final String REPOSITORY = "{repository}";

    /** The repository with one archive's name: {@code {repository}::<name>}. */
    public static final String ARCHIVE_PREFIX = REPOSITORY + "::";

    /** The daemon states of a container that runs nothing and never will again. */
    private static final Set<String> EXITED = Set.of("exited", "dead");

    /** The most of its output a helper's answer carries. */
    private static final int OUTPUT_LINES = 400;

    /** The most an exported key may hold; Borg's is 553 bytes. */
    private static final long EXPORT_LIMIT = 64 * 1024;

    /** Tells apart the helpers this controller starts on one server. */
    private static final AtomicLong SEQUENCE = new AtomicLong();

    /** The helpers of this process that have not ended: never a leftover, whatever state the daemon reports. */
    private static final Set<String> LIVE = ConcurrentHashMap.newKeySet();

    /** The daemon states of a helper of a run that ended or died before it started: a leftover unless live. */
    private static final Set<String> LEFT_STATES = Set.of("exited", "dead", "created");

    private BorgHelper() {
    }

    /**
     * What a helper is given to reach and open the repository; every member but {@code hostKeyLine} is a secret.
     *
     * @param privateKey  Hohenheim's SSH private key for the repository's server
     * @param hostKeyLine the server's confirmed key, {@code <type> <base64>}
     * @param passphrase  the repository's passphrase, null when none is known (a repository is then not opened)
     * @param keyFile     the repository's exported key, null when the repository holds it
     */
    public record Secrets(@NonNull String privateKey, @NonNull String hostKeyLine, @Nullable String passphrase,
                          @Nullable String keyFile) {

        public Secrets {
            Objects.requireNonNull(privateKey, "privateKey cannot be null");
            Objects.requireNonNull(hostKeyLine, "hostKeyLine cannot be null");
        }

        @Override
        public @NonNull String toString() {
            return "Secrets[withheld]";
        }
    }

    /**
     * How one command ended.
     *
     * @param exitCode        Borg's exit code (modern codes), -1 when the daemon named none
     * @param output          what Borg printed on its standard output, the last lines
     * @param errors          what ssh wrote to its own log, then what Borg and ssh printed on standard error, the last
     *                        lines; never a secret, which no command prints
     * @param killedForMemory whether the kernel ended it for memory
     * @param exported        what the command exported to {@link #EXPORT_FILE}, null when it exported nothing
     */
    public record Outcome(int exitCode, @NonNull String output, @NonNull String errors, boolean killedForMemory,
                          @Nullable String exported) {

        @Override
        public @NonNull String toString() {
            return "Outcome[exit " + this.exitCode + (this.killedForMemory ? ", killed for memory" : "") + "]";
        }
    }

    /**
     * Runs one Borg command against the repository and waits for its end.
     *
     * @param serverName the server whose Docker runs it
     * @param pinned     the repository server's address as the storage's guard resolved it
     * @param arguments  Borg's arguments, the repository spelled {@link #REPOSITORY}
     * @param waitAtMost how long the command may run before it is ended
     * @throws IOException when the server has no Docker, the image cannot be built, the network cannot be enforced or
     *                     the daemon refuses: Borg did not run
     */
    public static @NonNull Outcome run(@NonNull String serverName, @NonNull BorgAddress address,
                                       @NonNull InetAddress pinned, @NonNull Secrets secrets,
                                       @NonNull List<String> arguments, @NonNull Duration waitAtMost)
            throws IOException {
        DockerClient docker;
        try {
            // Asked first: for the local server it also makes the row that names it, as a fresh install has none.
            docker = new HostService().clientFor(serverName);
        } catch (RuntimeException noDocker) {
            throw new IOException("The server " + serverName + " runs no Docker that Hohenheim reaches: "
                + noDocker.getMessage(), noDocker);
        }
        Row server = Models.get(HostModel.class).findByName(serverName);
        if (server == null) {
            throw new IOException("No server named '" + serverName + "' to run Borg on");
        }
        int serverId = server.get(HostModel.ID);
        String image = BorgImage.ensure(docker, serverName);
        WorkloadNetworkPolicy policy = WorkloadNetworkPolicy.forHost(serverName);
        Map<String, String> labels = OwnerLabels.of(HostModel.MODEL_ID, serverId);
        removeLeftovers(docker, policy);
        String handle = ControllerScope.handle(ControllerScope.KIND_BORG,
            serverId + "-" + SEQUENCE.incrementAndGet());
        // Live from here: a sweep of another run leaves this one's container and network alone.
        LIVE.add(handle);
        try {
            String network = WorkloadNetworks.ensureReaching(docker, policy, handle, labels,
                new InetSocketAddress(pinned, address.port()));
            docker.createContainer(handle, spec(image, network, labels, address, secrets, arguments),
                ContainerHardening.SERVICE);
            docker.putArchiveEntries(handle, "/", null, writer -> {
                writer.addDirectory(SECRETS + "out", 0700, Now.instant().getEpochSecond());
                file(writer, "ssh_key", withNewline(secrets.privateKey()));
                file(writer, "known_hosts", ALIAS + " " + HostKeys.keyLineOf(secrets.hostKeyLine()) + "\n");
                file(writer, "ssh_config", sshConfig(address, pinned));
                // A repository not opened still gets a passphrase file: one that opens nothing, so Borg never asks.
                file(writer, "passphrase", secrets.passphrase() != null ? secrets.passphrase()
                    : "hohenheim-none-" + UUID.randomUUID());
                if (secrets.keyFile() != null) {
                    file(writer, "repository_key", withNewline(secrets.keyFile()));
                }
            });
            docker.startContainer(handle);
            int exit;
            try {
                exit = docker.waitContainer(handle, waitAtMost.toMillis());
            } catch (IOException tooLong) {
                // Past the deadline (or the daemon stopped answering): Borg is ended, never left running unwatched.
                docker.stopContainer(handle, 10);
                throw new IOException("Borg did not end within " + waitAtMost.toSeconds() + " s on " + serverName,
                    tooLong);
            }
            boolean killedForMemory = docker.inspectContainer(handle).get("State") instanceof Map<?, ?> state
                && Boolean.TRUE.equals(state.get("OOMKilled"));
            // The whole standard output (a list's JSON), the last lines of the errors.
            String output = docker.containerLogs(handle, true, false, 0);
            String errors = sshSaid(docker, handle) + docker.containerLogs(handle, false, true, OUTPUT_LINES);
            String exported = null;
            if (exit == 0 && arguments.contains(EXPORT_FILE)) {
                exported = new String(docker.getArchiveFile(handle, EXPORT_FILE, EXPORT_LIMIT), StandardCharsets.UTF_8);
            }
            return new Outcome(exit, output, errors, killedForMemory, exported);
        } finally {
            remove(docker, policy, handle);
            LIVE.remove(handle);
        }
    }

    /** @return the container: the image, Borg's arguments, no secret in its environment, on its own network */
    private static @NonNull Map<String, Object> spec(@NonNull String image, @NonNull String network,
                                                     @NonNull Map<String, String> labels,
                                                     @NonNull BorgAddress address, @NonNull Secrets secrets,
                                                     @NonNull List<String> arguments) {
        String repository = address.throughAlias(ALIAS);
        List<String> command = new ArrayList<>(arguments.size());
        for (String argument : arguments) {
            command.add(argument.startsWith(REPOSITORY)
                ? repository + argument.substring(REPOSITORY.length()) : argument);
        }
        List<String> env = new ArrayList<>(List.of(
            // New for EVERY container: never a fixed one (the class note).
            "BORG_HOST_ID=" + UUID.randomUUID(),
            "BORG_EXIT_CODES=modern",
            "BORG_RSH=ssh -E " + SSH_LOG + " -F /" + SECRETS + "ssh_config",
            "BORG_PASSCOMMAND=cat /" + SECRETS + "passphrase",
            "BORG_DISPLAY_PASSPHRASE=no",
            "BORG_RELOCATED_REPO_ACCESS_IS_OK=yes",
            // Lets Borg say a repository is not encrypted (its mode), which Hohenheim then refuses itself.
            "BORG_UNKNOWN_UNENCRYPTED_REPO_ACCESS_IS_OK=yes",
            "BORG_CHECK_I_KNOW_WHAT_I_AM_DOING=NO",
            "BORG_DELETE_I_KNOW_WHAT_I_AM_DOING=NO"));
        if (secrets.keyFile() != null) {
            env.add("BORG_KEY_FILE=/" + SECRETS + "repository_key");
        }
        long memory = 1024L * 1024L * Math.max(64,
            HohenheimSettings.positiveOrDefault(HohenheimSettings.Backup.BORG_MEMORY_MB));
        Map<String, Object> hostConfig = new LinkedHashMap<>();
        hostConfig.put("NetworkMode", network);
        hostConfig.put("Memory", memory);
        hostConfig.put("MemorySwap", memory);
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("Image", image);
        spec.put("Cmd", command);
        spec.put("Env", env);
        spec.put("Labels", labels);
        spec.put("HostConfig", hostConfig);
        return spec;
    }

    /** @return ssh's configuration: the alias at the pinned address, the key alone, the confirmed host key alone */
    private static @NonNull String sshConfig(@NonNull BorgAddress address, @NonNull InetAddress pinned) {
        return "Host " + ALIAS + "\n"
            + "  HostName " + pinned.getHostAddress() + "\n"
            + "  Port " + address.port() + "\n"
            + "  User " + address.user() + "\n"
            + "  IdentityFile /" + SECRETS + "ssh_key\n"
            + "  IdentitiesOnly yes\n"
            + "  UserKnownHostsFile /" + SECRETS + "known_hosts\n"
            + "  GlobalKnownHostsFile /dev/null\n"
            + "  StrictHostKeyChecking yes\n"
            + "  HostKeyAlias " + ALIAS + "\n"
            + "  BatchMode yes\n"
            + "  PasswordAuthentication no\n"
            + "  KbdInteractiveAuthentication no\n"
            + "  ConnectTimeout 10\n"
            + "  ServerAliveInterval 10\n"
            + "  ServerAliveCountMax 3\n"
            + "  LogLevel ERROR\n";
    }

    private static void file(Tar.@NonNull Writer writer, @NonNull String name,
                             @NonNull String content) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        writer.addFile(SECRETS + name, bytes.length, 0400, Now.instant().getEpochSecond(),
            new ByteArrayInputStream(bytes));
    }

    private static @NonNull String withNewline(@NonNull String text) {
        return text.endsWith("\n") ? text : text + "\n";
    }

    /** Removes a helper and its network; logged, never thrown, so the command's own answer is what a caller reads. */
    private static void remove(@NonNull DockerClient docker, @NonNull WorkloadNetworkPolicy policy,
                               @NonNull String handle) {
        try {
            docker.removeHelperContainer(handle);
        } catch (IOException | RuntimeException unremoved) {
            Blast.log("BORG: could not remove helper", handle, "-", unremoved.getMessage());
        }
        try {
            WorkloadNetworks.teardown(docker, policy, handle);
        } catch (IOException | RuntimeException unremoved) {
            Blast.log("BORG: could not remove the network of helper", handle, "-", unremoved.getMessage());
        }
    }

    /**
     * Removes this controller's helpers that ended without being removed (a controller that died mid-command) and
     * their networks; a running one is a command in progress and stays.
     */
    static void removeLeftovers(@NonNull DockerClient docker, @NonNull WorkloadNetworkPolicy policy) {
        String prefix = ControllerScope.kindPrefix(ControllerScope.KIND_BORG);
        try {
            for (Object entry : docker.listContainers(true)) {
                if (!(entry instanceof Map<?, ?> summary)
                        || !LEFT_STATES.contains(String.valueOf(summary.get("State")))) {
                    continue;
                }
                String name = DockerReconciler.containerSummaryName(summary);
                OwnerLabels.Owner owner = OwnerLabels.parse(summary.get("Labels") instanceof Map<?, ?> found
                    ? found : null);
                if (name != null && name.startsWith(prefix) && !LIVE.contains(name) && OwnerLabels.isOurs(owner)) {
                    remove(docker, policy, name);
                }
            }
            for (Object entry : docker.listNetworks()) {
                if (!(entry instanceof Map<?, ?> network) || !(network.get("Name") instanceof String name)
                        || !name.startsWith(prefix) || !name.endsWith(WorkloadNetworks.SUFFIX)) {
                    continue;
                }
                Map<String, Object> inspected = docker.inspectNetwork(name);
                OwnerLabels.Owner owner = OwnerLabels.parse(inspected.get("Labels") instanceof Map<?, ?> found
                    ? found : null);
                boolean empty = !(inspected.get("Containers") instanceof Map<?, ?> members) || members.isEmpty();
                String handle = name.substring(0, name.length() - WorkloadNetworks.SUFFIX.length());
                if (empty && !LIVE.contains(handle) && OwnerLabels.isOurs(owner) && !running(docker, handle)) {
                    WorkloadNetworks.teardown(docker, policy, handle);
                }
            }
        } catch (IOException | RuntimeException unlisted) {
            Blast.log("BORG: could not sweep leftover helpers -", unlisted.getMessage());
        }
    }

    /** @return whether a container of that name exists that has not ended: its network is still about to be used */
    private static boolean running(@NonNull DockerClient docker, @NonNull String handle) {
        try {
            return !(docker.inspectContainer(handle).get("State") instanceof Map<?, ?> state)
                || !EXITED.contains(String.valueOf(state.get("Status")));
        } catch (DockerClient.ApiException absent) {
            return !absent.isNotFound();
        } catch (IOException unread) {
            return true;
        }
    }

    /** @return the memory setting's text, for a run the kernel ended */
    static @NonNull String memorySetting() {
        return HohenheimSettings.Backup.BORG_MEMORY_MB.getInputName() + " ("
            + Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Backup.BORG_MEMORY_MB) + " MB)";
    }

    /** @return what ssh wrote to its own log, ending in a line break; empty when it wrote nothing or never ran */
    private static @NonNull String sshSaid(@NonNull DockerClient docker, @NonNull String handle) {
        try {
            String said = new String(docker.getArchiveFile(handle, SSH_LOG, EXPORT_LIMIT), StandardCharsets.UTF_8);
            return said.isBlank() ? "" : said.strip() + "\n";
        } catch (IOException | RuntimeException unread) {
            return "";
        }
    }
}
