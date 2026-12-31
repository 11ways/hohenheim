package be.elevenways.hohenheim.server.backup.borg;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.ContainerStream;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.runtime.ConsoleStream;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.sftp.server.SshChannel;
import be.elevenways.zenit.sftp.server.SshProgram;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * One connection of a computer that backs up into a place here: {@code borg serve} in a helper container of its own on
 * the server that holds the place, adding only, up to the place's size limit.
 *
 * AIDEV-NOTE: what the client asked to run is never read: whatever its command line says, this runs, over the one
 * folder of the place its key opens. The helper has no network at all and binds that folder alone.
 *
 * AIDEV-NOTE: one connection per place at a time ({@link #OPEN}), Hohenheim's own care of it counted as one
 * ({@link BorgPlaceKeeper}), which a computer that comes meanwhile waits for. The place's lock is broken before Borg starts
 * (images/borg/hohenheim-borg), which is sound only because nobody else has it open: a helper an earlier process left
 * running is ended first, and where the daemon cannot say, the connection is refused.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class BorgPlaceServe implements SshProgram {

    /** The label naming the place a helper serves, read to end what an earlier process left. */
    static final String PLACE_LABEL = "hohenheim.borg-place";

    /** Where the script leaves what the place held at the end. */
    private static final String RECEIVED = "/run/hohenheim-borg/out/received";

    /** The exit status of a connection that was not served, sysexits' "try again later": Borg ends with its words. */
    private static final int LATER = 75;

    /** The exit status of the helper's script when the folder does not hold the backups it should (hohenheim-borg). */
    private static final int ABSENT = 70;

    /** How long a helper whose client is gone is given to end by itself, finishing what it writes. */
    private static final int STOP_SECONDS = 20;

    /** How long the end of a helper that closed its streams is waited for. */
    private static final long END_WAIT_MS = 60_000;

    private static final int BUFFER = 64 * 1024;

    /** How long a refused connection stays open after its words, so the client reads them. */
    private static final Duration HEARD = Duration.ofSeconds(1);

    /** The conversation each place has now, in this process. */
    private static final ConcurrentMap<Integer, Serving> OPEN = new ConcurrentHashMap<>();

    /**
     * When a place was let go of ({@link #release}): what comes between that and the record saying so is turned away,
     * or it would write into a folder that is being moved or removed.
     */
    private static final ConcurrentMap<Integer, Instant> LET_GO = new ConcurrentHashMap<>();

    /** How long that stands, should the stop never come to be recorded. */
    private static final Duration LET_GO_FOR = Duration.ofMinutes(1);

    /** What carries each client's bytes; a stop of Hohenheim ends them, and with them each helper's input. */
    private static final JobRunnerGroup.Member FEEDS =
        RuntimeJobs.GROUP.member("borg-place", JobRunnerGroup.StopMode.CANCEL);

    private final int instanceId;
    private final Supplier<Admission> admission;
    private final Function<Microcopy, String> say;
    private final Consumer<Received> seen;
    private final Runnable turnedAway;
    /** What is served, once the connection was admitted. */
    private Place place;

    /**
     * @param instanceId the app the place is
     * @param admission  asked once nobody else has the place open, so what it says still holds when Borg starts
     * @param say        words a refusal in the language of whoever the computer is
     * @param seen       told once per connection Borg answered, after its helper is gone
     * @param turnedAway told of a connection that did not reach Borg
     */
    public BorgPlaceServe(int instanceId, @NonNull Supplier<Admission> admission,
                          @NonNull Function<Microcopy, String> say, @NonNull Consumer<Received> seen,
                          @NonNull Runnable turnedAway) {
        this.instanceId = instanceId;
        this.admission = Objects.requireNonNull(admission, "admission cannot be null");
        this.say = Objects.requireNonNull(say, "say cannot be null");
        this.seen = Objects.requireNonNull(seen, "seen cannot be null");
        this.turnedAway = Objects.requireNonNull(turnedAway, "turnedAway cannot be null");
    }

    /**
     * What is served.
     *
     * @param instanceId   the app the place is
     * @param serverName   the server its folder stands on
     * @param folder       the folder on that server, one of the app's own
     * @param limitMb      the most Borg keeps in it
     * @param repositoryId the Borg id it was first seen with, null while none was: only then may a computer begin one
     */
    public record Place(int instanceId, @NonNull String serverName, @NonNull String folder, long limitMb,
                        @Nullable String repositoryId) {

        public Place {
            if (limitMb <= 0) {
                throw new IllegalArgumentException("A place has a size limit, not " + limitMb);
            }
        }
    }

    /** What a connection comes to: the place it is served, or why it is turned away. */
    public sealed interface Admission {

        record Admitted(@NonNull Place place) implements Admission {}

        record Refused(@NonNull Microcopy words) implements Admission {}
    }

    /** How long a computer waits for Hohenheim's own care of its place, before it hears that the place is busy. */
    private static final Duration CARE_WAIT = Duration.ofSeconds(90);

    /** One conversation, or one round of Hohenheim's own care, which can be cut short from outside. */
    static final class Serving {

        private final CountDownLatch over = new CountDownLatch(1);
        private volatile boolean cut;
        private volatile @Nullable ContainerStream borg;
        /** Whether it is Hohenheim's own care, and not a computer. */
        private final boolean care;
        /** Ends the part of the care that a computer goes before, null while it is at none. */
        volatile @Nullable Runnable makesWay;

        private Serving(boolean care) {
            this.care = care;
        }

        /** @return whether somebody asked it to end */
        boolean isCut() {
            return this.cut;
        }

        /** Ends Borg's input, which ends Borg once it wrote what it had. */
        void cut() {
            this.cut = true;
            ContainerStream running = this.borg;
            if (running != null) {
                running.close();
            }
            Runnable way = this.makesWay;
            if (way != null) {
                way.run();
            }
        }
    }

    /** @return the place for Hohenheim's own care, null while a computer or another care has it or it was let go of */
    static @Nullable Serving takeForCare(int instanceId) {
        Serving serving = new Serving(true);
        if (OPEN.putIfAbsent(instanceId, serving) != null) {
            return null;
        }
        if (isLetGo(instanceId)) {
            giveBack(instanceId, serving);
            return null;
        }
        return serving;
    }

    /** Ends {@link #takeForCare}. */
    static void giveBack(int instanceId, @NonNull Serving serving) {
        OPEN.remove(instanceId, serving);
        serving.over.countDown();
    }

    /** @return whether a computer has the place open now */
    public static boolean isServed(int instanceId) {
        Serving serving = OPEN.get(instanceId);
        return serving != null && !serving.care;
    }

    private static boolean isLetGo(int instanceId) {
        Instant letGo = LET_GO.get(instanceId);
        return letGo != null && letGo.isAfter(Now.instant().minus(LET_GO_FOR));
    }

    /** @return whether the conversation has the place now, the care that had it asked to make way and waited for */
    private boolean opens(@NonNull Serving serving) {
        Serving other = OPEN.putIfAbsent(this.instanceId, serving);
        if (other != null && other.care) {
            other.cut();
            try {
                if (other.over.await(CARE_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
                    other = OPEN.putIfAbsent(this.instanceId, serving);
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        }
        return other == null;
    }

    /** Cuts short what a place's computer sends now: its key was ended. */
    public static void cut(int instanceId) {
        Serving serving = OPEN.get(instanceId);
        if (serving != null) {
            serving.cut();
        }
    }

    /** @throws IOException naming why the Docker a server's places are served with does not answer */
    public static void requireAnswers(@NonNull String serverName) throws IOException {
        BorgHelper.dockerOf(serverName).version();
    }

    /**
     * Lets go of a place: a conversation it has is cut short, and a helper an earlier process left is ended.
     *
     * @throws IOException when it is not certain that nothing writes into its folder any more
     */
    public static void release(int instanceId, @NonNull String serverName) throws IOException {
        LET_GO.put(instanceId, Now.instant());
        try {
            endAll(instanceId, serverName);
        } catch (IOException uncertain) {
            LET_GO.remove(instanceId);
            throw uncertain;
        }
    }

    /** Takes connections of a place again: it was started. */
    public static void takeAgain(int instanceId) {
        LET_GO.remove(instanceId);
    }

    private static void endAll(int instanceId, @NonNull String serverName) throws IOException {
        Serving serving = OPEN.get(instanceId);
        if (serving != null) {
            serving.cut();
            try {
                if (!serving.over.await(END_WAIT_MS + STOP_SECONDS * 1000L, TimeUnit.MILLISECONDS)) {
                    throw new IOException("The backup that arrives now did not end");
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new IOException("Stopped while a backup was ending", stopped);
            }
        }
        endLeft(BorgHelper.dockerOf(serverName), instanceId);
    }

    /** What became of what a computer sent over one connection, as the place itself shows it (images/borg/hohenheim-borg). */
    public enum Wrote {

        /** The place is as it was: the computer only looked, or began it and put nothing in it yet. */
        NOTHING,

        /** Borg closed what it wrote with its own commit. */
        FINISHED,

        /** Borg was gone before its commit, however its connection ended: what it sent is no backup. */
        UNFINISHED;

        /** @return the member the script named, null for a word that is none */
        static @Nullable Wrote ofWord(@NonNull String word) {
            for (Wrote each : values()) {
                if (each.name().toLowerCase(Locale.ROOT).equals(word)) {
                    return each;
                }
            }
            return null;
        }
    }

    /**
     * What Hohenheim itself saw of one connection.
     *
     * @param whole        whether the computer stayed until it had said everything and nobody cut it short
     * @param exitCode     Borg's, null when the daemon named none
     * @param repositoryId the Borg id the place holds now, null when it holds none or it could not be read
     * @param bytes        what the place holds on disk, null when it could not be read: unknown, never zero
     * @param wrote        what became of what it sent, null when it could not be read
     * @param added        what Borg wrote into the place over this connection, null when it could not be read
     */
    public record Received(int instanceId, @NonNull Instant since, @NonNull Instant until, boolean whole,
                           @Nullable Integer exitCode, @Nullable String repositoryId, @Nullable Long bytes,
                           @Nullable Wrote wrote, @Nullable Long added) {
    }

    @Override
    public int run(@NonNull SshChannel channel) throws IOException {
        Serving serving = new Serving(false);
        if (!this.opens(serving)) {
            return this.turnAway(channel, "refused_busy");
        }
        try {
            if (isLetGo(this.instanceId)) {
                return this.turnAway(channel, "refused_stopped");
            }
            return switch (this.admission.get()) {
                case Admission.Admitted admitted -> {
                    this.place = admitted.place();
                    yield serve(channel, serving);
                }
                case Admission.Refused refused -> this.turnAway(channel, refused.words());
            };
        } finally {
            OPEN.remove(this.instanceId, serving);
            serving.over.countDown();
        }
    }

    private int serve(@NonNull SshChannel channel, @NonNull Serving serving) throws IOException {
        String serverName = this.place.serverName();
        Row server = Models.get(HostModel.class).findByName(serverName);
        if (server == null) {
            return this.turnAway(channel, "refused_unready");
        }
        String name = handleOf(server, this.instanceId);
        DockerClient docker;
        String image;
        try {
            docker = BorgHelper.dockerOf(serverName);
            image = BorgImage.ensure(docker, serverName);
            endLeft(docker, this.instanceId);
        } catch (IOException unready) {
            Blast.log("BORG: the place of app", this.place.instanceId(), "is not served -", unready.getMessage());
            return this.turnAway(channel, "refused_unready");
        }
        Instant since = Now.instant();
        Received received = null;
        BorgHelper.keep(name);
        try {
            docker.createContainer(name, this.spec(image), ContainerHardening.SERVICE);
            // Attached before its start, so not one byte of it is missed.
            try (ContainerStream borg = docker.attach(name, false)) {
                serving.borg = borg;
                if (serving.cut) {
                    throw new IOException("the place was closed meanwhile");
                }
                docker.startContainer(name);
                boolean stayed = converse(borg, channel);
                Integer exit = exitOf(docker, name);
                received = this.received(docker, name, since, stayed && !serving.cut, exit);
            }
        } catch (IOException notStarted) {
            Blast.log("BORG: the place of app", this.place.instanceId(), "is not served -", notStarted.getMessage());
        } finally {
            try {
                docker.stopContainer(name, STOP_SECONDS);
                docker.removeHelperContainer(name);
            } catch (IOException | RuntimeException left) {
                Blast.log("BORG: could not remove helper", name, "-", left.getMessage());
            }
            BorgHelper.letGo(name);
        }
        if (received == null) {
            return this.turnAway(channel, "refused_unready");
        }
        if (ABSENT == Objects.requireNonNullElse(received.exitCode(), 0)) {
            return this.turnAway(channel, "refused_absent");
        }
        this.seen.accept(received);
        return !received.whole() || received.exitCode() == null ? LATER : received.exitCode();
    }

    /** @return a name for a new helper of the place */
    static @NonNull String handleOf(@NonNull Row server, int instanceId) {
        return ControllerScope.handle(ControllerScope.KIND_BORG, server.get(HostModel.ID) + "-in" + instanceId + "-"
            + UUID.randomUUID().toString().substring(0, 8));
    }

    /** Ends every helper of the place: asked while no conversation of this process has one, so they are an earlier one's. */
    static void endLeft(@NonNull DockerClient docker, int instanceId) throws IOException {
        for (Object entry : docker.listContainers(true)) {
            if (entry instanceof Map<?, ?> found && found.get("Labels") instanceof Map<?, ?> labels
                    && String.valueOf(instanceId).equals(labels.get(PLACE_LABEL))
                    && OwnerLabels.isOurs(OwnerLabels.parse(labels)) && found.get("Id") instanceof String id) {
                docker.stopContainer(id, STOP_SECONDS);
                docker.removeHelperContainer(id);
            }
        }
    }

    /**
     * Carries the client's bytes to Borg and Borg's back until Borg ended.
     *
     * AIDEV-NOTE: a client that vanished only ends Borg's input, and Borg's own end is waited for all the same: what
     * arrived until then is counted and recorded. A write to it that failed once ended this method, and that backup was
     * in no list (seen 2026-12-31).
     *
     * @return whether the client stayed until it had said everything
     */
    private static boolean converse(@NonNull ContainerStream borg, @NonNull SshChannel channel) {
        AtomicBoolean gone = new AtomicBoolean();
        FEEDS.get().startThread(() -> feed(channel, borg, gone));
        boolean heard = true;
        ConsoleStream.Chunk chunk;
        while ((chunk = borg.next()) != null) {
            if (!heard) {
                continue;
            }
            try {
                OutputStream to = chunk.stderr() ? channel.err() : channel.out();
                to.write(chunk.data());
                to.flush();
            } catch (IOException left) {
                heard = false;
                if (!channel.finished().getAsBoolean()) {
                    gone.set(true);
                }
            }
        }
        return !gone.get();
    }

    /** Hands on what the client sends, then its end, which a client that vanished has as well. */
    private static void feed(@NonNull SshChannel channel, @NonNull ContainerStream borg, @NonNull AtomicBoolean gone) {
        byte[] buffer = new byte[BUFFER];
        int read;
        while ((read = readFrom(channel.in(), buffer)) >= 0) {
            try {
                borg.writeStdin(Arrays.copyOf(buffer, read));
            } catch (IOException ended) {
                // Borg takes no more; its own words and exit status say why.
                return;
            }
        }
        if (!channel.finished().getAsBoolean()) {
            gone.set(true);
        }
        try {
            borg.endStdin();
        } catch (IOException unsaid) {
            // The end of the whole stream ends Borg's input too (StdinOnce).
            borg.close();
        }
    }

    /** @return how many bytes the client sent, -1 when nothing more comes, however that is */
    private static int readFrom(@NonNull InputStream client, byte @NonNull [] buffer) {
        try {
            return client.read(buffer);
        } catch (IOException gone) {
            return -1;
        }
    }

    /** @return the exit status of a helper that closed its streams, null when it could not be learned */
    private static @Nullable Integer exitOf(@NonNull DockerClient docker, @NonNull String name) {
        try {
            int exit = docker.waitContainer(name, END_WAIT_MS);
            return exit < 0 ? null : exit;
        } catch (IOException unknown) {
            Blast.log("BORG: how helper", name, "ended is not known -", unknown.getMessage());
            return null;
        }
    }

    /** @return what the script left of the place; what cannot be read stays unknown */
    private @NonNull Received received(@NonNull DockerClient docker, @NonNull String name, @NonNull Instant since,
                                       boolean whole, @Nullable Integer exit) {
        String id = null;
        Long bytes = null;
        Wrote wrote = null;
        Long added = null;
        try {
            String[] said = new String(docker.getArchiveFile(name, RECEIVED, 1024), StandardCharsets.UTF_8)
                .strip().split(" ");
            if (said.length == 4) {
                id = "-".equals(said[0]) ? null : said[0];
                bytes = "-".equals(said[1]) ? null : Long.valueOf(said[1]);
                wrote = Wrote.ofWord(said[2]);
                added = Long.valueOf(said[3]);
            }
        } catch (IOException | NumberFormatException unread) {
            Blast.log("BORG: what the place of app", this.place.instanceId(), "holds could not be read -",
                unread.getMessage());
        }
        return new Received(this.place.instanceId(), since, Now.instant(), whole, exit, id, bytes, wrote,
            added);
    }

    private @NonNull Map<String, Object> spec(@NonNull String image) {
        String id = this.place.repositoryId();
        return spec(image, this.place, List.of("hohenheim-receive", String.valueOf(this.place.limitMb()),
            id == null ? "new" : id));
    }

    /** @return the helper that runs one command of the image's script over the folder of a place, and nothing else */
    static @NonNull Map<String, Object> spec(@NonNull String image, @NonNull Place place,
                                             @NonNull List<String> command) {
        long memory = BorgHelper.memoryBytes();
        Map<String, String> labels = new LinkedHashMap<>(OwnerLabels.of(InstanceModel.MODEL_ID, place.instanceId()));
        labels.put(PLACE_LABEL, String.valueOf(place.instanceId()));
        return Map.of("Image", image,
            "Cmd", command,
            // A host id of its own per helper, as every one of BorgHelper's has.
            "Env", List.of("BORG_HOST_ID=" + UUID.randomUUID(), "BORG_EXIT_CODES=modern",
                "BORG_RELOCATED_REPO_ACCESS_IS_OK=yes", "BORG_UNKNOWN_UNENCRYPTED_REPO_ACCESS_IS_OK=yes"),
            "Labels", labels,
            // Where a computer's address "ssh://..././backups" starts from: it never names a path of the helper.
            "WorkingDir", "/place",
            "OpenStdin", true,
            // The end of the one attached stream is the end of Borg's input.
            "StdinOnce", true,
            "HostConfig", Map.of("NetworkMode", "none", "Memory", memory, "MemorySwap", memory,
                // A mount, not a bind string: the daemon refuses a folder that is not there instead of making it.
                "Mounts", List.of(Map.of("Type", "bind", "Source", place.folder(), "Target", "/place",
                    "ReadOnly", false))));
    }

    private int turnAway(@NonNull SshChannel channel, @NonNull String why) throws IOException {
        return this.turnAway(channel, HohenheimMicrocopy.COMPUTER_BACKUPS.of(why));
    }

    private int turnAway(@NonNull SshChannel channel, @NonNull Microcopy why) throws IOException {
        this.turnedAway.run();
        return later(channel, this.say.apply(why));
    }

    /** @return a program that serves nothing and says why, in words already in the reader's language */
    public static @NonNull SshProgram refusing(@NonNull String words) {
        return channel -> later(channel, words);
    }

    /**
     * Refuses in words the client's terminal shows.
     *
     * AIDEV-NOTE: the connection stays a moment after them: Borg stops at the end of its input before it reads what
     * stands on the error stream, and told only "Connection closed by remote host" (seen 2026-12-31).
     */
    private static int later(@NonNull SshChannel channel, @NonNull String words) throws IOException {
        channel.err().write((words + "\n").getBytes(StandardCharsets.UTF_8));
        channel.err().flush();
        try {
            Pace.sleep(HEARD);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
        return LATER;
    }
}
