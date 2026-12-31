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
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * One connection of a computer that backs up into a place here: {@code borg serve} in a helper container of its own on
 * the server that holds the place, adding only, up to the place's size limit.
 *
 * AIDEV-NOTE: what the client asked to run is never read: whatever its command line says, this runs, over the one
 * folder of the place its key opens. The helper has no network at all and binds that folder alone.
 *
 * AIDEV-NOTE: one connection per place at a time ({@link #OPEN}). The place's lock is broken before Borg starts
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

    /** The places served by this process now. */
    private static final Set<Integer> OPEN = ConcurrentHashMap.newKeySet();

    /** What carries each client's bytes; a stop of Hohenheim ends them, and with them each helper's input. */
    private static final JobRunnerGroup.Member FEEDS =
        RuntimeJobs.GROUP.member("borg-place", JobRunnerGroup.StopMode.CANCEL);

    private final Place place;
    private final Function<Microcopy, String> say;
    private final Consumer<Received> seen;
    private final Runnable turnedAway;

    /**
     * @param say        words a refusal in the language of whoever the computer is
     * @param seen       told once per connection Borg answered, after its helper is gone
     * @param turnedAway told of a connection that did not reach Borg
     */
    public BorgPlaceServe(@NonNull Place place, @NonNull Function<Microcopy, String> say,
                          @NonNull Consumer<Received> seen, @NonNull Runnable turnedAway) {
        this.place = Objects.requireNonNull(place, "place cannot be null");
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

    /**
     * What Hohenheim itself saw of one connection.
     *
     * @param exitCode     Borg's, null when the daemon named none or the computer was gone before it had finished
     * @param repositoryId the Borg id the place holds now, null when it holds none or it could not be read
     * @param bytes        what the place holds on disk, null when it could not be read: unknown, never zero
     */
    public record Received(int instanceId, @NonNull Instant since, @NonNull Instant until,
                           @Nullable Integer exitCode, @Nullable String repositoryId, @Nullable Long bytes) {
    }

    @Override
    public int run(@NonNull SshChannel channel) throws IOException {
        if (!OPEN.add(this.place.instanceId())) {
            return this.turnAway(channel, "refused_busy");
        }
        try {
            return serve(channel);
        } finally {
            OPEN.remove(this.place.instanceId());
        }
    }

    private int serve(@NonNull SshChannel channel) throws IOException {
        String serverName = this.place.serverName();
        Row server = Models.get(HostModel.class).findByName(serverName);
        if (server == null) {
            return this.turnAway(channel, "refused_unready");
        }
        String name = ControllerScope.handle(ControllerScope.KIND_BORG, server.get(HostModel.ID) + "-in"
            + this.place.instanceId() + "-" + UUID.randomUUID().toString().substring(0, 8));
        DockerClient docker;
        String image;
        try {
            docker = BorgHelper.dockerOf(serverName);
            image = BorgImage.ensure(docker, serverName);
            this.endLeft(docker);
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
                docker.startContainer(name);
                boolean whole = converse(borg, channel);
                Integer exit = exitOf(docker, name);
                received = this.received(docker, name, since, whole ? exit : null);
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
        return received.exitCode() == null ? LATER : received.exitCode();
    }

    /** Ends every helper of this place an earlier process left: this one serves none now ({@link #OPEN}). */
    private void endLeft(@NonNull DockerClient docker) throws IOException {
        for (Object entry : docker.listContainers(true)) {
            if (entry instanceof Map<?, ?> found && found.get("Labels") instanceof Map<?, ?> labels
                    && String.valueOf(this.place.instanceId()).equals(labels.get(PLACE_LABEL))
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
                                       @Nullable Integer exit) {
        String id = null;
        Long bytes = null;
        try {
            String[] said = new String(docker.getArchiveFile(name, RECEIVED, 1024), StandardCharsets.UTF_8)
                .strip().split(" ");
            if (said.length == 2) {
                id = said[0];
                bytes = Long.valueOf(said[1]);
            }
        } catch (IOException | NumberFormatException unread) {
            Blast.log("BORG: what the place of app", this.place.instanceId(), "holds could not be read -",
                unread.getMessage());
        }
        return new Received(this.place.instanceId(), since, Now.instant(), exit, id, bytes);
    }

    private @NonNull Map<String, Object> spec(@NonNull String image) {
        long memory = BorgHelper.memoryBytes();
        Map<String, String> labels = new LinkedHashMap<>(
            OwnerLabels.of(InstanceModel.MODEL_ID, this.place.instanceId()));
        labels.put(PLACE_LABEL, String.valueOf(this.place.instanceId()));
        String id = this.place.repositoryId();
        return Map.of("Image", image,
            "Cmd", List.of("hohenheim-receive", String.valueOf(this.place.limitMb()), id == null ? "new" : id),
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
                "Mounts", List.of(Map.of("Type", "bind", "Source", this.place.folder(), "Target", "/place",
                    "ReadOnly", false))));
    }

    private int turnAway(@NonNull SshChannel channel, @NonNull String why) throws IOException {
        this.turnedAway.run();
        return later(channel, this.say.apply(HohenheimMicrocopy.COMPUTER_BACKUPS.of(why)));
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
