package be.elevenways.hohenheim.server.backup.borg;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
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
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.KnownValueRedactor;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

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
 * AIDEV-NOTE: a helper's network carries its one destination as a label (WorkloadNetworks.REACHES), so
 * VerifyWorkloadIsolation judges and mends a running helper's rules as it does a workload's, removes what a dead helper
 * left ({@link #removeLeftovers}) and stops a helper whose rules it cannot keep. A backup's helper runs for hours: it is
 * named by its backup's row ({@link #backupHandle}) and followed by its container, never by a process of Hohenheim,
 * so a restart of Hohenheim leaves it running and the next process follows it again ({@link #follow}).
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

    /** The label naming the backup row a helper sends, read by the boot settle and the leftover sweep. */
    public static final String BACKUP_LABEL = "hohenheim.borg-backup";

    /**
     * The label naming the app a helper writes a restore's folder for: what a settle of that app ends before it
     * removes the folder ({@link #endRestores}).
     */
    public static final String RESTORE_LABEL = "hohenheim.borg-restore";

    /** Where a helper's Borg keeps its cache and security files: a Docker volume per server and repository. */
    private static final String BASE_DIR = "/var/lib/hohenheim-borg";

    /** How often a followed helper is asked whether it still runs, and what it last said. */
    private static final Duration FOLLOW_PACE = Duration.ofSeconds(2);

    /** How long a stopped helper is given after TERM before the daemon kills it; Borg ends in about a second. */
    private static final int STOP_SECONDS = 20;

    /** Tells apart the helpers this controller starts on one server. */
    private static final AtomicLong SEQUENCE = new AtomicLong();

    /** The helpers of this process that have not ended: never a leftover, whatever state the daemon reports. */
    private static final Set<String> LIVE = ConcurrentHashMap.newKeySet();

    /** The daemon states of a helper of a run that ended or died before it started: a leftover unless live. */
    private static final Set<String> LEFT_STATES = Set.of("exited", "dead", "created");

    /** @return how many helpers this process has started, the count a read's helper calls are proved by */
    public static long started() {
        return SEQUENCE.get();
    }

    /** The helper's own script in the image, and its two words for a helper that waits for one command put into it. */
    private static final String SCRIPT = "/usr/local/sbin/hohenheim-borg";
    private static final String WAIT = "hohenheim-wait";
    private static final String ONCE = "hohenheim-once";

    /** The command that hands on exactly the bytes it is given, or fails ({@code images/borg/hohenheim-exact}). */
    public static final String EXACT = "/usr/local/sbin/hohenheim-exact";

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

        /**
         * Masks every secret here in raw text Borg or ssh printed, each line of a key on its own too.
         *
         * AIDEV-NOTE: FAILS CLOSED: a passphrase shorter than KnownValueRedactor.MIN_LENGTH cannot be masked by
         * value, so the whole text is masked instead, line by line.
         *
         * @return the text as it may be stored and shown; null for null
         */
        public @Nullable String redact(@Nullable String text) {
            if (text == null || text.isEmpty()) {
                return text;
            }
            String passphrase = this.passphrase;
            if (passphrase != null && !passphrase.isBlank() && !KnownValueRedactor.accepts(passphrase)) {
                return KnownValueRedactor.maskingAll().redactWhole(text);
            }
            List<String> values = new ArrayList<>();
            for (String secret : new String[]{this.privateKey, this.passphrase, this.keyFile}) {
                if (secret == null || secret.isBlank()) {
                    continue;
                }
                values.add(secret);
                values.add(secret.strip());
                for (String line : secret.split("\n")) {
                    if (KnownValueRedactor.accepts(line.strip())) {
                        values.add(line.strip());
                    }
                }
            }
            return KnownValueRedactor.of(values).redactWhole(text);
        }
    }

    /**
     * How one command ended.
     *
     * @param exitCode        Borg's exit code (modern codes), -1 when the daemon named none
     * @param output          what Borg printed on its standard output, the last lines
     * @param errors          what ssh wrote to its own log, then what Borg and ssh printed on standard error, the last
     *                        lines; raw text, masked by {@link #redactedBy} before anything keeps or shows it
     * @param killedForMemory whether the kernel ended it for memory
     * @param exported        what the command exported to {@link #EXPORT_FILE}, null when it exported nothing
     * @param stopped         whether it was ended before its own end: a person's stop or its deadline
     */
    public record Outcome(int exitCode, @NonNull String output, @NonNull String errors, boolean killedForMemory,
                          @Nullable String exported, boolean stopped) {

        /** @return this outcome with every secret of {@code secrets} masked in what Borg and ssh said */
        public @NonNull Outcome redactedBy(@NonNull Secrets secrets) {
            return new Outcome(this.exitCode, this.output, Objects.requireNonNull(secrets.redact(this.errors)),
                this.killedForMemory, this.exported, this.stopped);
        }

        @Override
        public @NonNull String toString() {
            return "Outcome[exit " + this.exitCode + (this.killedForMemory ? ", killed for memory" : "") + "]";
        }
    }

    /**
     * What a helper runs with beyond its command: the held copies it reads, the folder it writes, the files put into
     * it before it starts and read out of it after, and the labels naming whom it reads or writes for.
     *
     * AIDEV-NOTE: a helper that writes a restore's folder runs without the shared cache volume ({@code cache} false):
     * an archive's path cannot reach any place but the folder bound for it, and the container's own files, which
     * go with it.
     *
     * @param instanceId the app whose held copies it binds or whose folder it writes, null for neither
     * @param holdLabel  the hold whose copies it binds ({@code InstanceVolumes.Planned#label}), null for none
     * @param binds      host path to the path inside, each read only
     * @param files      path inside to the local file put there before it starts (a manifest, a program file)
     * @param backupId   the backup row it sends, null for any other command
     * @param workingDir where its command runs, null for the image's own
     * @param writes     host path to the path inside, each written: a restore's folder
     * @param collect    path inside to the local file it is read into once the command ended well
     * @param limit      the most bytes one collected file may hold
     * @param cache      whether Borg's cache volume of the server and repository is bound
     * @param fillsGuest the handle of the app's own guest whose folder it writes ({@link #fillingGuest},
     *                   {@link #fillingMachine}), null for any other helper
     * @param machine    whether the guest it fills is a virtual machine, under the machine filler's profile
     * @param volumes    the app's own Docker volumes by their daemon names to the path inside, each read only
     * @param fills      a new app's own EMPTY Docker volumes by their daemon names to the path inside, each written
     *                   ({@link #fillingVolumes}), under {@link ContainerHardening#GUEST_FILLER}
     */
    public record Launch(@Nullable Integer instanceId, @Nullable String holdLabel, @NonNull Map<String, String> binds,
                         @NonNull Map<String, Path> files, @Nullable Integer backupId,
                         @Nullable String workingDir, @NonNull Map<String, String> writes,
                         @NonNull Map<String, Path> collect, long limit, boolean cache, @Nullable String fillsGuest,
                         boolean machine, @NonNull Map<String, String> volumes, @NonNull Map<String, String> fills) {

        /** A helper of one command that reads nothing of an app. */
        public static final Launch PLAIN = new Launch(null, null, Map.of(), Map.of(), null, null, Map.of());

        /** A helper reading held copies, the app's own Docker volumes and given files, with the cache. */
        public Launch(@Nullable Integer instanceId, @Nullable String holdLabel, @NonNull Map<String, String> binds,
                      @NonNull Map<String, Path> files, @Nullable Integer backupId, @Nullable String workingDir,
                      @NonNull Map<String, String> volumes) {
            this(instanceId, holdLabel, binds, files, backupId, workingDir, Map.of(), Map.of(), 0, true, null, false,
                volumes, Map.of());
        }

        /** @return a helper reading held copies alone, without the cache: it runs no Borg command */
        public static @NonNull Launch measuring(int instanceId, @NonNull String holdLabel,
                                                @NonNull Map<String, String> binds) {
            return new Launch(instanceId, holdLabel, binds, Map.of(), null, "/", Map.of(), Map.of(), 0, false, null,
                false, Map.of(), Map.of());
        }

        /** @return a helper that only reads the repository, without the cache, collecting files up to a limit */
        public static @NonNull Launch reading(@NonNull Map<String, Path> collect, long limit) {
            return new Launch(null, null, Map.of(), Map.of(), null, "/", Map.of(), collect, limit, false, null, false,
                Map.of(), Map.of());
        }

        /** @return a helper writing one folder of an app, bound at {@code inside}, without the cache */
        public static @NonNull Launch writing(int instanceId, @NonNull String hostPath, @NonNull String inside) {
            return new Launch(instanceId, null, Map.of(), Map.of(), null, "/", Map.of(hostPath, inside), Map.of(), 0,
                false, null, false, Map.of(), Map.of());
        }

        /**
         * @return a helper writing the app's own stopped guest {@code handle} whole, its folder bound at
         *         {@code /guest}, without the cache, under {@link ContainerHardening#GUEST_FILLER}
         */
        public static @NonNull Launch fillingGuest(int instanceId, @NonNull String handle, @NonNull String folder) {
            return new Launch(instanceId, null, Map.of(), Map.of(), null, "/", Map.of(folder, "/guest"), Map.of(), 0,
                false, handle, false, Map.of(), Map.of());
        }

        /**
         * @return a helper writing the app's own never started machine {@code handle}, its folder bound at
         *         {@code /guest} and each new data disk's folder at {@code /disks/N} in the order given, without the
         *         cache, under {@link ContainerHardening#MACHINE_FILLER}
         */
        public static @NonNull Launch fillingMachine(int instanceId, @NonNull String handle, @NonNull String folder,
                                                     @NonNull List<String> disks) {
            Map<String, String> writes = new LinkedHashMap<>();
            writes.put(folder, "/guest");
            for (int at = 0; at < disks.size(); at++) {
                writes.put(disks.get(at), "/disks/" + (at + 1));
            }
            return new Launch(instanceId, null, Map.of(), Map.of(), null, "/", writes, Map.of(), 0, false, handle,
                true, Map.of(), Map.of());
        }

        /**
         * @return a helper writing a new app's own EMPTY Docker volumes, each by its daemon name at its path inside,
         *         without the cache, under {@link ContainerHardening#GUEST_FILLER}
         */
        public static @NonNull Launch fillingVolumes(int instanceId, @NonNull Map<String, String> fills) {
            return new Launch(instanceId, null, Map.of(), Map.of(), null, "/", Map.of(), Map.of(), 0, false, null,
                false, Map.of(), Map.copyOf(fills));
        }
    }

    /** What a followed helper is told and asked while it runs. */
    public interface Watch {

        /** Hears the last line Borg wrote to its standard error, at most once per pace. */
        void said(@NonNull String line);

        /** @return whether the helper is to be ended now: a person's stop */
        boolean stopAsked();

        /** A watch that hears nothing and never stops. */
        Watch NONE = new Watch() {
            @Override
            public void said(@NonNull String line) {
            }

            @Override
            public boolean stopAsked() {
                return false;
            }
        };
    }

    /**
     * Runs one Borg command against the repository and waits for its end.
     *
     * @param serverName the server whose Docker runs it
     * @param pinned     the repository server's address as the storage's guard resolved it
     * @param arguments  Borg's arguments, the repository spelled {@link #REPOSITORY}
     * @param waitAtMost how long the command may run before it is ended
     * @return how it ended, every secret masked in what it said
     * @throws IOException when the server has no Docker, the image cannot be built, the network cannot be enforced or
     *                     the daemon refuses: Borg did not run
     */
    public static @NonNull Outcome run(@NonNull String serverName, @NonNull BorgAddress address,
                                       @NonNull InetAddress pinned, @NonNull Secrets secrets,
                                       @NonNull List<String> arguments, @NonNull Duration waitAtMost)
            throws IOException {
        return run(serverName, address, pinned, secrets, arguments, Launch.PLAIN, waitAtMost);
    }

    /**
     * {@link #run(String, BorgAddress, InetAddress, Secrets, List, Duration)} with what the helper binds, writes and
     * collects: each collected file is read into its local path once Borg ended with 0, before the helper goes.
     *
     * AIDEV-NOTE: a helper that writes a folder is ended and removed on every way out here, this server's stop
     * included: nothing may write a restore's folder once its caller let go of it.
     */
    public static @NonNull Outcome run(@NonNull String serverName, @NonNull BorgAddress address,
                                       @NonNull InetAddress pinned, @NonNull Secrets secrets,
                                       @NonNull List<String> arguments, @NonNull Launch launch,
                                       @NonNull Duration waitAtMost) throws IOException {
        return run(serverName, address, pinned, secrets, arguments, launch, waitAtMost, Watch.NONE);
    }

    /**
     * {@link #run(String, BorgAddress, InetAddress, Secrets, List, Launch, Duration)} told what Borg says and ended
     * when {@code watch} asks: an outcome then says it was stopped.
     */
    public static @NonNull Outcome run(@NonNull String serverName, @NonNull BorgAddress address,
                                       @NonNull InetAddress pinned, @NonNull Secrets secrets,
                                       @NonNull List<String> arguments, @NonNull Launch launch,
                                       @NonNull Duration waitAtMost, @NonNull Watch watch) throws IOException {
        Now.Stopwatch took = Now.stopwatch();
        String handle = start(serverName, address, pinned, secrets, arguments, launch, null);
        long started = took.realNanos() / 1_000_000;
        try {
            Outcome outcome = follow(serverName, handle, waitAtMost, watch, launch).redactedBy(secrets);
            // What each command costs, its helper's making apart: what a slow restore or read is read from.
            Blast.log("BORG:", arguments.getFirst(), "on", serverName, "exit", outcome.exitCode(), "in",
                took.realNanos() / 1_000_000, "ms, its helper made in", started, "ms");
            return outcome;
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
            stop(serverName, handle);
            removeHelper(serverName, handle);
            throw new IOException("Borg was ended: this server is stopping", stopping);
        } catch (IOException unfollowed) {
            // Never left running unwatched: a short command lost sight of is ended and removed.
            stop(serverName, handle);
            removeHelper(serverName, handle);
            throw unfollowed;
        }
    }

    /** @return the name of the helper that sends one database dump, fixed by its row so a later process finds it */
    public static @NonNull String dumpHandle(int serverId, int dumpId) {
        return ControllerScope.handle(ControllerScope.KIND_BORG, serverId + "-dd" + dumpId);
    }

    /**
     * Runs one Borg command whose standard input is {@code in}, in a helper of its own that waits for it, and removes
     * the helper once it ended.
     *
     * AIDEV-NOTE: Docker's exec has no half-close: the command must read exactly the bytes {@code in} holds and end by
     * itself (BorgDumps gives Borg {@code hohenheim-exact SIZE}). A helper whose Hohenheim stopped while it was fed
     * sees its input end early and ends with it ({@code hohenheim-wait}).
     *
     * @param handle the helper's name, null for a new one ({@link #dumpHandle} for a dump's)
     * @return how Borg ended, every secret masked in what it said
     * @throws IOException when Borg did not run, or did not take its whole input (the input failed, or Borg stopped
     *                     reading); the message masked
     */
    public static @NonNull Outcome feed(@NonNull String serverName, @NonNull BorgAddress address,
                                        @NonNull InetAddress pinned, @NonNull Secrets secrets,
                                        @NonNull List<String> arguments, @NonNull InputStream in,
                                        @Nullable String handle) throws IOException {
        String name = start(serverName, address, pinned, secrets, List.of(WAIT), Launch.PLAIN, handle);
        try {
            DockerClient docker = dockerOf(serverName);
            DockerClient.ExecResult ended;
            try {
                ended = docker.execWithStdin(name, once(address, arguments), List.of(), in);
            } catch (IOException notFed) {
                throw new IOException(secrets.redact(String.valueOf(notFed.getMessage())));
            }
            return new Outcome(ended.exitCode(), ended.stdout(), sshSaid(docker, name) + ended.stderr(), false, null,
                false).redactedBy(secrets);
        } finally {
            end(serverName, name);
        }
    }

    /**
     * Runs one Borg command in a helper of its own that waits for it, its standard output streamed into {@code out},
     * and removes the helper once it ended.
     *
     * @param limit the most bytes {@code out} is given; past it the command is refused and {@code out} holds a part
     * @return how Borg ended, its output being what {@code out} was given, every secret masked in what it said
     * @throws IOException when Borg did not run or its output passed {@code limit}; the message masked
     */
    public static @NonNull Outcome drain(@NonNull String serverName, @NonNull BorgAddress address,
                                         @NonNull InetAddress pinned, @NonNull Secrets secrets,
                                         @NonNull List<String> arguments, @NonNull OutputStream out, long limit)
            throws IOException {
        return drain(serverName, address, pinned, secrets, arguments, out, limit, stop -> { });
    }

    /**
     * {@link #drain(String, BorgAddress, InetAddress, Secrets, List, OutputStream, long)}, handing {@code stoppable}
     * the stop of its helper once it runs: a stopped one answers an outcome that says so.
     *
     * AIDEV-NOTE: a stop also closes {@code out}: a reader that stopped reading (a stalled download) keeps the drain
     * blocked in its write, where the helper's end is never seen, and so keeps the repository's reading turn. Closing
     * it fails that write, so the turn ends with the stop. Nobody stopping it, the exec's stall bound closes it
     * ({@link DockerClient#execStreamed}), so a waiting backup never waits on a stalled reader for ever.
     */
    public static @NonNull Outcome drain(@NonNull String serverName, @NonNull BorgAddress address,
                                         @NonNull InetAddress pinned, @NonNull Secrets secrets,
                                         @NonNull List<String> arguments, @NonNull OutputStream out, long limit,
                                         @NonNull Consumer<Runnable> stoppable) throws IOException {
        String name = start(serverName, address, pinned, secrets, List.of(WAIT), Launch.PLAIN, null);
        AtomicBoolean stopped = new AtomicBoolean();
        try {
            stoppable.accept(() -> {
                stopped.set(true);
                try {
                    out.close();
                } catch (IOException unclosed) {
                    Blast.log("BORG: the stopped read's output could not be closed -", unclosed.getMessage());
                }
                stop(serverName, name);
            });
            DockerClient docker = dockerOf(serverName);
            DockerClient.ExecStreamResult ended;
            try {
                ended = docker.execStreamed(name, once(address, arguments), List.of(), out, limit);
            } catch (IOException unread) {
                if (stopped.get()) {
                    return new Outcome(-1, "", "", false, null, true);
                }
                throw new IOException(secrets.redact(String.valueOf(unread.getMessage())));
            }
            return new Outcome(ended.exitCode(), "", sshSaid(docker, name) + ended.stderr(), false, null,
                stopped.get()).redactedBy(secrets);
        } finally {
            end(serverName, name);
        }
    }

    /** @return the command a waiting helper is given: Borg's arguments, the repository spelled as the helper names it */
    private static @NonNull List<String> once(@NonNull BorgAddress address, @NonNull List<String> arguments) {
        List<String> command = new ArrayList<>(List.of(SCRIPT, ONCE));
        command.addAll(spelled(address, arguments));
        return command;
    }

    /** @return Borg's arguments with {@link #REPOSITORY} spelled as the helper's ssh configuration names it */
    private static @NonNull List<String> spelled(@NonNull BorgAddress address, @NonNull List<String> arguments) {
        String repository = address.throughAlias(ALIAS);
        List<String> command = new ArrayList<>(arguments.size());
        for (String argument : arguments) {
            command.add(argument.startsWith(REPOSITORY)
                ? repository + argument.substring(REPOSITORY.length()) : argument);
        }
        return command;
    }

    /** Marks a helper another class of this package made as this process's own: no sweep takes it for a leftover. */
    static void keep(@NonNull String handle) {
        LIVE.add(handle);
    }

    /** Ends {@link #keep}, once that helper was removed or its removal failed: a sweep then takes what is left. */
    static void letGo(@NonNull String handle) {
        LIVE.remove(handle);
    }

    /** Ends a waiting helper that is no longer needed and removes it with its network. */
    private static void end(@NonNull String serverName, @NonNull String handle) {
        try {
            stop(serverName, handle);
            removeHelper(serverName, handle);
        } finally {
            LIVE.remove(handle);
        }
    }

    /**
     * Ends and removes every helper on the server that writes a folder of the app ({@link #RESTORE_LABEL}): what a
     * settle of an interrupted restore does before it removes that folder.
     *
     * @return whether none is left; false when the server's daemon could not be asked, one could not be removed, or no
     *         one Docker of an Incus record's machine is known to run its helpers
     */
    public static boolean endRestores(@NonNull String serverName, int instanceId) {
        // A guest on an Incus record has its helpers run by the Docker of its machine (BorgBackups.helperServerOf):
        // that one is asked, never "none left" answered for a record that addresses no Docker.
        Row declared = Models.get(HostModel.class).findByName(serverName);
        String helpers = serverName;
        if (declared != null && HostModel.isIncus(declared)) {
            try {
                helpers = BorgBackups.helperServerOf(declared, String.valueOf(instanceId));
            } catch (Violations unknown) {
                Blast.log("BORG: no Docker known to run the restore helpers of app", instanceId, "on", serverName);
                return false;
            }
        }
        try {
            DockerClient docker = dockerOf(helpers);
            WorkloadNetworkPolicy policy = WorkloadNetworkPolicy.forHost(helpers);
            boolean ended = true;
            for (Object entry : docker.listContainers(true)) {
                if (!(entry instanceof Map<?, ?> summary) || !(summary.get("Labels") instanceof Map<?, ?> labels)
                        || !String.valueOf(instanceId).equals(labels.get(RESTORE_LABEL))) {
                    continue;
                }
                String name = DockerReconciler.containerSummaryName(summary);
                if (name == null || !name.startsWith(ControllerScope.kindPrefix(ControllerScope.KIND_BORG))) {
                    continue;
                }
                try {
                    docker.stopContainer(name, 0);
                } catch (IOException | RuntimeException stopped) {
                    Blast.log("BORG: could not stop restore helper", name, "-", stopped.getMessage());
                }
                remove(docker, policy, name);
                ended &= !Boolean.TRUE.equals(exists(helpers, name));
            }
            return ended;
        } catch (IOException | RuntimeException unasked) {
            Blast.log("BORG: could not end the restore helpers of app", instanceId, "on", serverName, "-",
                unasked.getMessage());
            return false;
        }
    }

    /** @return the name of the helper that sends one backup row, fixed by the row so a restart finds it again */
    public static @NonNull String backupHandle(int serverId, int backupId) {
        return ControllerScope.handle(ControllerScope.KIND_BORG, serverId + "-bk" + backupId);
    }

    /**
     * Starts one Borg command in a helper of its own and answers at once; {@link #follow} waits for its end.
     *
     * @param handle the helper's name, null for a new one ({@link #backupHandle} for a backup's)
     * @return the helper's name
     * @throws IOException when Borg could not be started; nothing of it is left then
     */
    public static @NonNull String start(@NonNull String serverName, @NonNull BorgAddress address,
                                        @NonNull InetAddress pinned, @NonNull Secrets secrets,
                                        @NonNull List<String> arguments, @NonNull Launch launch,
                                        @Nullable String handle) throws IOException {
        DockerClient docker = dockerOf(serverName);
        Row server = Models.get(HostModel.class).findByName(serverName);
        if (server == null) {
            throw new IOException("No server named '" + serverName + "' to run Borg on");
        }
        int serverId = server.get(HostModel.ID);
        String image = BorgImage.ensure(docker, serverName);
        WorkloadNetworkPolicy policy = WorkloadNetworkPolicy.forHost(serverName);
        Map<String, String> labels = new LinkedHashMap<>(launch.instanceId() != null
            ? OwnerLabels.of(InstanceModel.MODEL_ID, launch.instanceId()) : OwnerLabels.of(HostModel.MODEL_ID, serverId));
        removeLeftovers(docker, policy);
        String name = handle != null ? handle : ControllerScope.handle(ControllerScope.KIND_BORG,
            serverId + "-" + SEQUENCE.incrementAndGet() + "-" + UUID.randomUUID().toString().substring(0, 8));
        // Live from here: a sweep of another run leaves this one's container and network alone.
        LIVE.add(name);
        boolean started = false;
        try {
            String network = WorkloadNetworks.ensureReaching(docker, policy, name, labels,
                new InetSocketAddress(pinned, address.port()));
            Map<String, String> containerLabels = new LinkedHashMap<>(labels);
            if (launch.holdLabel() != null) {
                containerLabels.put(ContainerHardening.READS_HOLD, launch.holdLabel());
            }
            if (launch.backupId() != null) {
                containerLabels.put(BACKUP_LABEL, String.valueOf(launch.backupId()));
            }
            if ((!launch.writes().isEmpty() || !launch.fills().isEmpty()) && launch.instanceId() != null) {
                containerLabels.put(RESTORE_LABEL, String.valueOf(launch.instanceId()));
            }
            if (launch.fillsGuest() != null) {
                containerLabels.put(ContainerHardening.FILLS_GUEST, launch.fillsGuest());
            }
            if (!launch.fills().isEmpty()) {
                containerLabels.put(ContainerHardening.FILLS_VOLUMES, "true");
            }
            String cache = launch.cache() ? cacheVolume(docker, serverId, address) : null;
            docker.createContainer(name, spec(image, network, containerLabels, address, secrets, arguments, launch,
                cache), launch.fillsGuest() == null && launch.fills().isEmpty() ? ContainerHardening.SERVICE
                : launch.machine() ? ContainerHardening.MACHINE_FILLER : ContainerHardening.GUEST_FILLER);
            docker.putArchiveEntries(name, "/", null, writer -> {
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
                Set<String> made = new HashSet<>();
                for (Map.Entry<String, Path> put : launch.files().entrySet()) {
                    String inside = put.getKey().replaceFirst("^/+", "");
                    int slash = inside.lastIndexOf('/');
                    if (slash > 0 && made.add(inside.substring(0, slash))) {
                        writer.addDirectory(inside.substring(0, slash), 0700, Now.instant().getEpochSecond());
                    }
                    try (InputStream content = Files.newInputStream(put.getValue())) {
                        writer.addFile(inside, Files.size(put.getValue()),
                            0400, Now.instant().getEpochSecond(), content);
                    }
                }
            });
            docker.startContainer(name);
            started = true;
            return name;
        } finally {
            if (!started) {
                remove(docker, policy, name);
                LIVE.remove(name);
            }
        }
    }

    /**
     * Waits for a started helper's end, telling {@code watch} what Borg says meanwhile and ending it when the watch
     * asks or the deadline passes, then reads its answer and removes it with its network.
     *
     * AIDEV-NOTE: an interrupt (this server stopping) leaves the helper running and in place: its Borg goes on, and
     * the next process follows it again by its name. Only a person's stop or the deadline ends Borg.
     *
     * @throws IOException          when the daemon cannot be asked; the helper is left as it is
     * @throws InterruptedException when this thread is told to end, the helper left running
     */
    public static @NonNull Outcome follow(@NonNull String serverName, @NonNull String handle,
                                          @NonNull Duration waitAtMost, @NonNull Watch watch)
            throws IOException, InterruptedException {
        return follow(serverName, handle, waitAtMost, watch, Launch.PLAIN);
    }

    /** {@link #follow(String, String, Duration, Watch)}, reading the files the launch collects once Borg ended with 0. */
    private static @NonNull Outcome follow(@NonNull String serverName, @NonNull String handle,
                                           @NonNull Duration waitAtMost, @NonNull Watch watch,
                                           @NonNull Launch launch) throws IOException, InterruptedException {
        DockerClient docker = dockerOf(serverName);
        WorkloadNetworkPolicy policy = WorkloadNetworkPolicy.forHost(serverName);
        LIVE.add(handle);
        Now.Deadline deadline = Now.deadline(waitAtMost);
        boolean ended = false;
        boolean stopped = false;
        String lastSaid = null;
        try {
            if (watch == Watch.NONE) {
                // Nobody watches: the daemon's own wait for its end, never a paced poll (a Test and a Save run inside
                // a transaction, where Pace refuses to wait). Past the deadline the loop below ends it.
                try {
                    docker.waitContainer(handle, Math.max(1000L, waitAtMost.toMillis()));
                } catch (IOException outwaited) {
                    Blast.log("BORG: the daemon's wait for helper", handle, "ended without its end -",
                        outwaited.getMessage());
                }
            }
            while (true) {
                Map<String, Object> inspected = docker.inspectContainer(handle);
                Map<?, ?> state = inspected.get("State") instanceof Map<?, ?> found ? found : Map.of();
                if ("created".equals(String.valueOf(state.get("Status")))) {
                    // Made but never started: a process killed between its create and its start. Nothing ran.
                    ended = true;
                    return new Outcome(-1, "", "the helper was made but never started", false, null, false);
                }
                if (EXITED.contains(String.valueOf(state.get("Status")))) {
                    int exit = state.get("ExitCode") instanceof Number code ? code.intValue() : -1;
                    boolean killedForMemory = Boolean.TRUE.equals(state.get("OOMKilled"));
                    String output = docker.containerLogs(handle, true, false, 0);
                    String errors = sshSaid(docker, handle) + docker.containerLogs(handle, false, true, OUTPUT_LINES);
                    String exported = null;
                    if (exit == 0 && output != null && inspected.get("Config") instanceof Map<?, ?> config
                            && config.get("Cmd") instanceof List<?> command && command.contains(EXPORT_FILE)) {
                        exported = new String(docker.getArchiveFile(handle, EXPORT_FILE, EXPORT_LIMIT),
                            StandardCharsets.UTF_8);
                    }
                    // Before the helper goes: each file read into its place up to the launch's limit, or the run
                    // fails; a file larger than the limit leaves nothing behind (getArchiveFileTo).
                    if (exit == 0) {
                        for (Map.Entry<String, Path> collected : launch.collect().entrySet()) {
                            docker.getArchiveFileTo(handle, collected.getKey(), collected.getValue(),
                                launch.limit());
                        }
                    }
                    ended = true;
                    return new Outcome(exit, output, errors, killedForMemory, exported, stopped);
                }
                if (!stopped && (watch.stopAsked() || deadline.passed())) {
                    stopped = true;
                    docker.stopContainer(handle, STOP_SECONDS);
                    continue;
                }
                String said = lastLine(docker.containerLogs(handle, false, true, 3));
                if (!said.isEmpty() && !said.equals(lastSaid)) {
                    lastSaid = said;
                    watch.said(said);
                }
                Pace.sleep(FOLLOW_PACE, watch::stopAsked);
            }
        } finally {
            if (ended) {
                remove(docker, policy, handle);
            }
            LIVE.remove(handle);
        }
    }

    /** @return whether a helper of that name is there on the server, running or ended; null when not known */
    public static @Nullable Boolean exists(@NonNull String serverName, @NonNull String handle) {
        try {
            dockerOf(serverName).inspectContainer(handle);
            return true;
        } catch (DockerClient.ApiException absent) {
            return absent.isNotFound() ? false : null;
        } catch (IOException unread) {
            return null;
        }
    }

    /** @return whether a helper of that name has not ended (there and running, or made); null when not known */
    public static @Nullable Boolean running(@NonNull String serverName, @NonNull String handle) {
        try {
            Map<String, Object> inspected = dockerOf(serverName).inspectContainer(handle);
            return !(inspected.get("State") instanceof Map<?, ?> state)
                || !EXITED.contains(String.valueOf(state.get("Status")));
        } catch (DockerClient.ApiException absent) {
            return absent.isNotFound() ? false : null;
        } catch (IOException unread) {
            return null;
        }
    }

    /** Ends a helper's Borg (TERM, then the daemon's kill), leaving it for its follower to read and remove. */
    public static void stop(@NonNull String serverName, @NonNull String handle) {
        try {
            dockerOf(serverName).stopContainer(handle, STOP_SECONDS);
        } catch (IOException | RuntimeException unstopped) {
            Blast.log("BORG: could not stop helper", handle, "-", unstopped.getMessage());
        }
    }

    /** Removes a helper and its network that nobody follows any more (one whose end was read elsewhere). */
    public static void removeHelper(@NonNull String serverName, @NonNull String handle) {
        try {
            remove(dockerOf(serverName), WorkloadNetworkPolicy.forHost(serverName), handle);
        } catch (IOException unreached) {
            Blast.log("BORG: could not reach the server of helper", handle, "-", unreached.getMessage());
        }
    }

    static @NonNull DockerClient dockerOf(@NonNull String serverName) throws IOException {
        try {
            // Asked first: for the local server it also makes the row that names it, as a fresh install has none.
            return new HostService().clientFor(serverName);
        } catch (RuntimeException noDocker) {
            throw new IOException("The server " + serverName + " runs no Docker that Hohenheim reaches: "
                + noDocker.getMessage(), noDocker);
        }
    }

    /**
     * @return the volume holding Borg's cache and security files for one repository on one server, made labelled as
     *         the server's when it is not there
     */
    private static @NonNull String cacheVolume(@NonNull DockerClient docker, int serverId,
                                               @NonNull BorgAddress address) throws IOException {
        String name = cacheVolumeName(serverId, address);
        docker.createVolume(name, OwnerLabels.of(HostModel.MODEL_ID, serverId));
        return name;
    }

    /** @return the start of the names of every Borg cache volume of one server */
    static @NonNull String cachePrefix(int serverId) {
        return ControllerScope.scoped("borg-cache-" + serverId + "-");
    }

    /** @return the name of the volume holding one repository's cache on one server */
    static @NonNull String cacheVolumeName(int serverId, @NonNull BorgAddress address) {
        return cachePrefix(serverId) + DigestAlgorithm.SHA_256.hex(address.spelled()
            .getBytes(StandardCharsets.UTF_8)).substring(0, 16);
    }

    /**
     * What a sweep of a server's Borg caches found and did.
     *
     * @param sizes   each remaining cache's bytes by the repository's address, as the daemon counted them
     * @param removed the volumes removed: a repository no storage here names, or a cache over the limit
     */
    public record CacheSweep(@NonNull Map<String, Long> sizes, @NonNull List<String> removed) {
    }

    /**
     * Removes each Borg cache on the server of a repository no storage here names any more, and each one holding
     * more than {@code limitBytes}: Borg rebuilds a lost cache from the repository's own index at its next run.
     *
     * AIDEV-NOTE: a used repository's cache is removed in that repository's writer turn (BorgRuns), so no helper of
     * this Hohenheim reads it meanwhile; any other holder makes the daemon refuse the removal, and it stays.
     *
     * @param used         the addresses of the repositories this Hohenheim's storages name
     * @param removeUnused whether a cache no address of {@code used} names is removed: false while a storage's
     *                     address could not be read, which may name it
     * @throws IOException when the server's Docker cannot be asked
     */
    public static @NonNull CacheSweep sweepCaches(@NonNull String serverName, @NonNull List<BorgAddress> used,
                                                  long limitBytes, boolean removeUnused) throws IOException {
        DockerClient docker = dockerOf(serverName);
        Row server = Models.get(HostModel.class).findByName(serverName);
        if (server == null) {
            throw new IOException("No server named '" + serverName + "' whose Borg caches to sweep");
        }
        int serverId = server.get(HostModel.ID);
        String prefix = cachePrefix(serverId);
        Map<String, BorgAddress> byVolume = new LinkedHashMap<>();
        for (BorgAddress address : used) {
            byVolume.put(cacheVolumeName(serverId, address), address);
        }
        Map<String, Long> sizes = new LinkedHashMap<>();
        List<String> removed = new ArrayList<>();
        Map<String, Long> counted = docker.volumeSizes();
        for (Object entry : docker.listVolumes()) {
            if (!(entry instanceof Map<?, ?> volume) || !(volume.get("Name") instanceof String name)
                    || !name.startsWith(prefix)) {
                continue;
            }
            BorgAddress address = byVolume.get(name);
            Long bytes = counted.get(name);
            if (address == null && !removeUnused) {
                continue;
            }
            if (address != null && (bytes == null || bytes <= limitBytes)) {
                if (bytes != null) {
                    sizes.put(address.spelled(), bytes);
                }
                continue;
            }
            boolean gone = address == null ? removeVolume(docker, name)
                : BorgRuns.writing(address, () -> removeVolume(docker, name));
            if (gone) {
                removed.add(name);
            } else if (address != null) {
                sizes.put(address.spelled(), bytes);
            }
        }
        return new CacheSweep(sizes, removed);
    }

    /** @return whether the daemon removed the volume; one in use or unreachable stays, logged */
    private static boolean removeVolume(@NonNull DockerClient docker, @NonNull String name) {
        try {
            docker.removeVolume(name, false);
            Blast.log("BORG: removed the cache volume", name);
            return true;
        } catch (IOException | RuntimeException kept) {
            Blast.log("BORG: the cache volume", name, "stays -", kept.getMessage());
            return false;
        }
    }

    /** @return the last line that is not blank, Borg's JSON log line read for its message */
    static @NonNull String lastLine(@Nullable String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String[] lines = text.strip().split("\n");
        return lines[lines.length - 1].strip();
    }

    /** @return the container: the image, Borg's arguments, no secret in its environment, on its own network */
    private static @NonNull Map<String, Object> spec(@NonNull String image, @NonNull String network,
                                                     @NonNull Map<String, String> labels,
                                                     @NonNull BorgAddress address, @NonNull Secrets secrets,
                                                     @NonNull List<String> arguments, @NonNull Launch launch,
                                                     @Nullable String cache) {
        List<String> command = spelled(address, arguments);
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
            "BORG_DELETE_I_KNOW_WHAT_I_AM_DOING=NO",
            // Its cache is rebuilt from the repository's own index when lost, never from every archive (design 2b).
            "BORG_USE_CHUNKS_ARCHIVE=no",
            // A key Borg writes (init of a keyfile repository) stays in this container, never in the shared cache
            // volume: a later helper must be given the storage's own key, never find one left there.
            "BORG_KEYS_DIR=/" + SECRETS + "keys"));
        if (secrets.keyFile() != null) {
            env.add("BORG_KEY_FILE=/" + SECRETS + "repository_key");
        }
        long memory = memoryBytes();
        List<Map<String, Object>> mounts = new ArrayList<>();
        if (cache != null) {
            mounts.add(Map.of("Type", "volume", "Source", cache, "Target", BASE_DIR, "ReadOnly", false));
        }
        launch.binds().forEach((source, target) -> mounts.add(Map.of("Type", "bind", "Source", source,
            "Target", target, "ReadOnly", true)));
        // AIDEV-NOTE: the app's own Docker volumes by the daemon's names, read only; ContainerHardening admits only
        // those its definition names, recomputed (InstanceBackups.isOwnDockerVolumeOf).
        launch.volumes().forEach((source, target) -> mounts.add(Map.of("Type", "volume", "Source", source,
            "Target", target, "ReadOnly", true)));
        launch.writes().forEach((source, target) -> mounts.add(Map.of("Type", "bind", "Source", source,
            "Target", target, "ReadOnly", false)));
        // Written, never filled by the daemon from the helper's image: the extract finds each one empty.
        launch.fills().forEach((source, target) -> mounts.add(Map.of("Type", "volume", "Source", source,
            "Target", target, "ReadOnly", false, "VolumeOptions", Map.of("NoCopy", true))));
        Map<String, Object> hostConfig = new LinkedHashMap<>();
        hostConfig.put("NetworkMode", network);
        hostConfig.put("Memory", memory);
        hostConfig.put("MemorySwap", memory);
        hostConfig.put("Mounts", mounts);
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("Image", image);
        spec.put("Cmd", command);
        spec.put("Env", env);
        spec.put("Labels", labels);
        if (launch.workingDir() != null) {
            spec.put("WorkingDir", launch.workingDir());
        }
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
    public static void removeLeftovers(@NonNull DockerClient docker, @NonNull WorkloadNetworkPolicy policy) {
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

    /** @return the memory every helper is given, as the memory setting says */
    static long memoryBytes() {
        return 1024L * 1024L * Math.max(64,
            HohenheimSettings.positiveOrDefault(HohenheimSettings.Backup.BORG_MEMORY_MB));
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
