package be.elevenways.hohenheim.server.backup.borg;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * What Hohenheim itself does to a place a computer backs up into, while that computer has it closed: it frees what was
 * removed, reads the stored blocks and measures. None of it opens a backup, which only the computer can.
 *
 * AIDEV-NOTE: held as one of the place's conversations (BorgPlaceServe): nothing writes meanwhile, and a computer that
 * comes goes before a read of the blocks, whose slice is then lost and read again.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class BorgPlaceKeeper implements AutoCloseable {

    /** Where the script leaves what came of it (images/borg/hohenheim-borg, hohenheim-keep). */
    private static final String KEPT = "/run/hohenheim-borg/out/kept";

    /** The script's exit status when others read the drive now. */
    private static final int BUSY = 75;

    /** The most that freeing room or measuring may take: Borg writes every block again that it keeps of a segment. */
    private static final Duration AT_MOST = Duration.ofHours(6);

    private static final int STOP_SECONDS = 20;

    private final BorgPlaceServe.Place place;
    private final BorgPlaceServe.Serving held;

    private BorgPlaceKeeper(BorgPlaceServe.@NonNull Place place, BorgPlaceServe.@NonNull Serving held) {
        this.place = place;
        this.held = held;
    }

    /** @return the place while nobody else has it open, null when somebody does or it was let go of */
    public static @Nullable BorgPlaceKeeper take(BorgPlaceServe.@NonNull Place place) {
        Objects.requireNonNull(place.repositoryId(), "a place nobody began needs no care");
        BorgPlaceServe.Serving held = BorgPlaceServe.takeForCare(place.instanceId());
        return held == null ? null : new BorgPlaceKeeper(place, held);
    }

    @Override
    public void close() {
        BorgPlaceServe.giveBack(this.place.instanceId(), this.held);
    }

    /**
     * What one round came to.
     *
     * @param before what the place held, null when it could not be read
     * @param after  what it holds now, null when it could not be read
     */
    public record Kept(@Nullable Long before, @Nullable Long after) {

        /** @return what was freed, null when it is not known */
        public @Nullable Long freed() {
            return this.before == null || this.after == null ? null : Math.max(0, this.before - this.after);
        }
    }

    /** What a slice of the check of the stored blocks found. */
    public enum Checked {

        /** What was read is sound, and there is more to read. */
        PART,

        /** The last of the blocks was read, and all of them are sound. */
        SOUND,

        /** Borg found blocks that are not what was stored. */
        DAMAGED,

        /** Nothing was learned: others read the drive, a computer came, or it could not run. */
        NOTHING
    }

    /** Frees the room of what the computer removed. */
    public @NonNull Kept makeRoom() throws IOException {
        Ran ran = this.run(List.of("room"), AT_MOST, false);
        if (ran.exit() != 0) {
            throw new IOException("Borg ended with " + ran.exit());
        }
        return ran.kept();
    }

    /** @return what the place holds now, null when it could not be read */
    public @Nullable Long measure() throws IOException {
        return this.run(List.of("size"), AT_MOST, false).kept().after();
    }

    /**
     * Reads the stored blocks for about that long, from where the slice before it ended.
     *
     * @param givesWay whether it reads nothing now while others read the drive
     */
    public @NonNull Checked check(@NonNull Duration slice, boolean givesWay) throws IOException {
        Ran ran = this.run(List.of("check", String.valueOf(slice.toSeconds()), givesWay ? "" : "regardless"), slice.plus(Duration.ofMinutes(30)), true);
        if (this.held.isCut() || ran.exit() == BUSY || ran.whole() == null) {
            return Checked.NOTHING;
        }
        // Borg says 1 of blocks that are not what they were; any other number is a check that did not run.
        return ran.exit() == 1 ? Checked.DAMAGED : ran.exit() != 0 ? Checked.NOTHING
            : ran.whole() ? Checked.SOUND : Checked.PART;
    }

    private record Ran(int exit, @NonNull Kept kept, @Nullable Boolean whole) {
    }

    private @NonNull Ran run(@NonNull List<String> what, @NonNull Duration atMost, boolean makesWay)
            throws IOException {
        String serverName = this.place.serverName();
        Row server = Models.get(HostModel.class).findByName(serverName);
        if (server == null) {
            throw new IOException("No server named '" + serverName + "'");
        }
        DockerClient docker = BorgHelper.dockerOf(serverName);
        String image = BorgImage.ensure(docker, serverName);
        BorgPlaceServe.endLeft(docker, this.place.instanceId());
        String name = BorgPlaceServe.handleOf(server, this.place.instanceId());
        List<String> command = new ArrayList<>(List.of("hohenheim-keep",
            Objects.requireNonNull(this.place.repositoryId())));
        command.addAll(what);
        BorgHelper.keep(name);
        try {
            docker.createContainer(name, BorgPlaceServe.spec(image, this.place, command), ContainerHardening.SERVICE);
            if (makesWay) {
                this.held.makesWay = () -> stop(docker, name);
            }
            if (makesWay && this.held.isCut()) {
                return new Ran(BUSY, new Kept(null, null), null);
            }
            docker.startContainer(name);
            if (makesWay && this.held.isCut()) {
                // Asked between the two: what was stopped then had not begun.
                stop(docker, name);
            }
            int exit = docker.waitContainer(name, atMost.toMillis());
            String[] said = exit == BUSY ? new String[0]
                : new String(docker.getArchiveFile(name, KEPT, 1024), StandardCharsets.UTF_8).strip().split(" ");
            return said.length != 3 ? new Ran(exit, new Kept(null, null), null)
                : new Ran(exit, new Kept(bytes(said[0]), bytes(said[1])),
                    "-".equals(said[2]) ? null : "whole".equals(said[2]));
        } finally {
            this.held.makesWay = null;
            stop(docker, name);
            try {
                docker.removeHelperContainer(name);
            } catch (IOException | RuntimeException left) {
                Blast.log("BORG: could not remove helper", name, "-", left.getMessage());
            }
            BorgHelper.letGo(name);
        }
    }

    private static void stop(@NonNull DockerClient docker, @NonNull String name) {
        try {
            docker.stopContainer(name, STOP_SECONDS);
        } catch (IOException | RuntimeException left) {
            Blast.log("BORG: could not stop helper", name, "-", left.getMessage());
        }
    }

    private static @Nullable Long bytes(@NonNull String said) {
        return "-".equals(said) ? null : Long.valueOf(said);
    }
}
