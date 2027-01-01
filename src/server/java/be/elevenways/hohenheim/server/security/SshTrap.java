package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.model.SshTrapModel;
import be.elevenways.hohenheim.server.DataDirectory;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.trap.TrapDoor;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.BlastCollection;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Keeps this server's SSH trap as {@link SshTrapPlace} has it: makes its machine, leads the blocked addresses there,
 * reads what it wrote, makes it anew when it is old or Hohenheim is newer, and takes all of it away when it is switched off.
 *
 * AIDEV-NOTE: the way in the kernel stands only while the machine was just seen to answer. Whatever fails closes it
 * first, and a closed way is a blocked address dropped whole, as on a server without a trap. Every step runs on one
 * lane: a minute that finds it busy waits for the next.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SshTrap {

    /** How the trap of this server stands. */
    public enum Standing {
        OFF, MAKING, ON, FAILED, REFUSED;

        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }

        /** @return the standing of this token; one nobody knows is no trap that is off, so it is brought in order again */
        public static @NonNull Standing of(@Nullable String token) {
            Standing known = BlastCollection.first(values(), standing -> standing.token().equals(token));
            return known == null ? FAILED : known;
        }
    }

    /** What makes, asks and removes the machine: {@link SshTrapMachine}, or a stand-in in a test. */
    interface Machine {

        /** @return why none can stand on this server, as a key of the trap's words; null when one can */
        @Nullable String refusal();

        /** Makes the machine anew, whatever stands there. @return its address on its own network */
        @NonNull String make(@NonNull TrapDoor door) throws IOException, InterruptedException;

        /** @return whether the trap in it runs, starting the machine where it stopped */
        boolean answers() throws IOException, InterruptedException;

        /** Tells it of other addresses of ours. */
        void tell(@NonNull TrapDoor door) throws IOException;

        /** Copies what its spool has more than the folder. */
        void copy(@NonNull Path folder) throws IOException;

        /** Lets the spool go of the files before this one, which were read whole. */
        void forget(@NonNull Path folder, @NonNull String before) throws IOException;

        /** Removes the machine and its network, and what an earlier try left. */
        void remove() throws IOException;

        /** @return the name of the machine's bridge */
        @NonNull String bridge();

        /** @return what names the program it is made with */
        @NonNull String program();
    }

    /** A machine of this age is made anew, with the updates of its system. */
    private static final Duration MADE_ANEW_AFTER = Duration.ofDays(30);
    private static final Duration TRIED_AGAIN_AFTER = Duration.ofHours(1);

    public static final SshTrap INSTANCE = new SshTrap(new SshTrapMachine(), BanService.INSTANCE.nft(),
        () -> DataDirectory.resolve("ssh-trap"));

    private final Machine machine;
    private final NftService nft;
    private final Supplier<Path> folder;
    private final SshTrapBook book = new SshTrapBook();
    private final JobRunner lane = JobRunner.createDaemonSerial("ssh-trap");
    private final AtomicBoolean busy = new AtomicBoolean();
    private volatile @Nullable String why;
    private Instant failedAt = Instant.EPOCH;

    SshTrap(@NonNull Machine machine, @NonNull NftService nft, @NonNull Supplier<Path> folder) {
        this.machine = machine;
        this.nft = nft;
        this.folder = folder;
    }

    /**
     * Brings it where its switch has it now, or right after the turn under way, and not at the next minute; a server that
     * blocks no address leaves it to the minute.
     */
    void switched() {
        if (this.nft.isEnabled()) {
            this.lane.runAsync(() -> ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.SSH_TRAP, this::keep));
        }
    }

    /** Brings it where it should be, on its own lane; returns at once. */
    public void minute() {
        if (!this.busy.compareAndSet(false, true)) {
            return;
        }
        this.lane.runAsync(() -> ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.SSH_TRAP, () -> {
            try {
                this.keep();
            } finally {
                this.busy.set(false);
            }
        }));
    }

    public static @NonNull Standing standing() {
        return Standing.of(SshTrapBook.trap().get(SshTrapModel.STANDING));
    }

    /** @return since when it stands as it does, null while there never was one */
    public static @Nullable Instant standingSince() {
        Row trap = SshTrapBook.trap();
        return trap.get(SshTrapModel.ID) == null ? null : trap.get(SshTrapModel.SINCE);
    }

    /** @return when the machine that stands was made, null while there is none */
    public static @Nullable Instant madeAt() {
        return SshTrapBook.trap().get(SshTrapModel.MADE_AT);
    }

    /** @return the key of why it does not stand, null while it does or nobody knows more */
    public @Nullable String why() {
        return this.why;
    }

    /** One turn. Never throws: a failure closes the way and is said where an administrator sees it. */
    void keep() {
        try {
            if (SshTrapPlace.refusal() != null) {
                this.takeAway();
            } else {
                this.stand();
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            this.nft.closedToTrap();
        } catch (IOException | RuntimeException failure) {
            boolean closed = this.nft.closedToTrap();
            this.failedAt = Now.instant();
            this.why = "why_failed";
            Blast.log("SSH TRAP: it does not stand,", closed ? "blocked addresses are dropped whole -"
                : "and the kernel kept the way there, closed again next minute -", failure);
            this.stands(Standing.FAILED);
        }
        this.book.sweep(Now.instant());
    }

    /** The way first, always: nobody is led to a machine that goes, is made anew or cannot stand. */
    private void close() throws IOException {
        if (!this.nft.closedToTrap()) {
            throw new IOException("the kernel kept the way into the trap");
        }
    }

    private void takeAway() throws IOException {
        if (standing() == Standing.OFF) {
            return;   // said only once all of it was gone; what was seen is still forgotten in its time
        }
        this.close();
        this.machine.remove();
        Path mirror = this.folder.get();
        if (Files.isDirectory(mirror)) {
            for (Path file : files(mirror)) {
                Files.delete(file);
            }
            Files.delete(mirror);
        }
        Row trap = SshTrapBook.trap();
        trap.set(SshTrapModel.MADE_AT, null);
        trap.set(SshTrapModel.PROGRAM, null);
        trap.set(SshTrapModel.DOOR, null);
        trap.set(SshTrapModel.ADDRESS, null);
        trap.set(SshTrapModel.READ_FILE, null);
        trap.set(SshTrapModel.READ_OFFSET, 0L);
        Models.get(SshTrapModel.class).save(trap);
        this.stands(Standing.OFF);
        this.why = null;
        this.failedAt = Instant.EPOCH;   // switched on again, it is tried at once
    }

    private void stand() throws IOException, InterruptedException {
        String refused = !this.nft.isEnabled() || !HohenheimRoles.enabled(HohenheimRoles.Role.FIREWALL) ? "why_no_firewall"
            : this.machine.refusal();
        if (refused != null) {
            this.close();
            this.why = refused;
            this.stands(Standing.REFUSED);
            return;
        }
        Row trap = SshTrapBook.trap();
        TrapDoor door = SshTrapPlace.machineDoor();
        String told = DigestAlgorithm.SHA_256.hex(String.join("\n", door.lines()).getBytes(StandardCharsets.UTF_8));
        Instant made = trap.get(SshTrapModel.MADE_AT);
        boolean stale = made == null || !made.plus(MADE_ANEW_AFTER).isAfter(Now.instant())
            || !this.machine.program().equals(trap.get(SshTrapModel.PROGRAM));
        boolean answers = made != null && this.machine.answers();
        if (this.switchedOff()) {
            return;
        }
        if (answers) {
            this.collect();
        }
        if (stale || !answers) {
            this.close();
            if (Now.instant().isBefore(this.failedAt.plus(TRIED_AGAIN_AFTER))) {
                this.why = "why_failed";
                this.stands(Standing.FAILED);
                return;   // it just failed, and is not made again and again
            }
            this.make(door, told);
            if (this.switchedOff()) {
                return;
            }
        } else if (!told.equals(trap.get(SshTrapModel.DOOR))) {
            this.close();
            this.machine.tell(door);
            Row now = SshTrapBook.trap();
            now.set(SshTrapModel.DOOR, told);
            Models.get(SshTrapModel.class).save(now);
        }
        String address = Objects.requireNonNull(SshTrapBook.trap().get(SshTrapModel.ADDRESS), "a machine has its address");
        if (!this.nft.leadsToTrap(address) && !this.nft.ledToTrap(this.machine.bridge(), address)) {
            throw new IOException("the kernel refused the way into the trap");
        }
        this.why = null;
        this.failedAt = Instant.EPOCH;
        this.stands(Standing.ON);
    }

    /** Takes it away where it was switched off in the minutes its machine was waited for. @return whether it was */
    private boolean switchedOff() throws IOException {
        if (SshTrapPlace.refusal() == null) {
            return false;
        }
        this.takeAway();
        return true;
    }

    private void make(@NonNull TrapDoor door, @NonNull String told) throws IOException, InterruptedException {
        this.why = null;
        this.stands(Standing.MAKING);
        Row gone = SshTrapBook.trap();
        gone.set(SshTrapModel.MADE_AT, null);
        gone.set(SshTrapModel.READ_FILE, null);
        gone.set(SshTrapModel.READ_OFFSET, 0L);
        Models.get(SshTrapModel.class).save(gone);
        Path mirror = this.folder.get();
        Files.createDirectories(mirror);
        for (Path file : files(mirror)) {
            Files.delete(file);
        }
        String address = this.machine.make(door);
        Row trap = SshTrapBook.trap();
        trap.set(SshTrapModel.ADDRESS, address);
        trap.set(SshTrapModel.PROGRAM, this.machine.program());
        trap.set(SshTrapModel.DOOR, told);
        trap.set(SshTrapModel.MADE_AT, Now.instant());
        Models.get(SshTrapModel.class).save(trap);
    }

    private void collect() throws IOException {
        Path mirror = this.folder.get();
        Files.createDirectories(mirror);
        this.machine.copy(mirror);
        String file = this.book.read(mirror);
        if (file != null) {
            this.machine.forget(mirror, file);
        }
    }

    private static @NonNull List<Path> files(@NonNull Path folder) throws IOException {
        try (var found = Files.list(folder)) {
            return found.toList();
        }
    }

    private void stands(@NonNull Standing standing) {
        Row trap = SshTrapBook.trap();
        if (!standing.token().equals(trap.get(SshTrapModel.STANDING)) || trap.get(SshTrapModel.ID) == null) {
            trap.set(SshTrapModel.STANDING, standing.token());
            trap.set(SshTrapModel.SINCE, Now.instant());
            Models.get(SshTrapModel.class).save(trap);
        }
    }
}
