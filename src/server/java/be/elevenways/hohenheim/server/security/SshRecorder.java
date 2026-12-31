package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.host.SshPasswords;
import be.elevenways.hohenheim.server.host.SshRecording;
import be.elevenways.hohenheim.server.security.AuditTrail.Happening;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Follows the files in memory the recorder writes ({@link #FOLDER}) and hands what happened in SSH sign-ins to
 * {@link SshRecords}, several times a second. Where it was is stored with what it read, in one transaction, so a restart
 * of Hohenheim neither misses nor counts twice.
 *
 * AIDEV-NOTE: the kernel gives a login uid to cron's jobs and to systemd's own user manager too. Only a session sshd
 * opened counts; one that began before the recorder did is looked up at systemd, and one nobody can name is kept as
 * unknown, never dropped.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SshRecorder {

    /** The PAM services sshd signs in by, Hohenheim's own that takes no passwords included. */
    private static final Set<String> SSHD = Set.of("sshd", SshPasswords.SERVICE);

    public static final SshRecorder INSTANCE = new SshRecorder(Path.of("/run/hohenheim-ssh"), new Systemd());

    private static final Duration LOOK = Duration.ofMillis(200);
    private static final long STOP_MS = 5_000;
    private static final int MOST_AT_ONCE = 1024 * 1024;

    /** What the recorder writes where it had no room for what came before. */
    static final String NO_ROOM = "lost";

    /** Who a session is that began before the recorder did. */
    interface Sessions {

        /** @return its opening where sshd opened it, null where something else did; never answers for one it does not know */
        AuditTrail.@Nullable Opened of(long session, @NonNull Instant seen);

        /** @return the sessions that are open now */
        default @NonNull List<Long> open() {
            return List.of();
        }
    }

    private final Path folder;
    private final Sessions sessions;
    private @Nullable JobRunner thread;
    private volatile boolean running;

    // What follows is the following thread's alone.
    private final Set<Long> entering = new HashSet<>();
    private final Set<Long> others = new HashSet<>();
    private final Set<Long> known = new HashSet<>();
    private AuditTrail trail = new AuditTrail();
    private boolean learned;
    private int idle;

    SshRecorder(@NonNull Path folder, @NonNull Sessions sessions) {
        this.folder = folder;
        this.sessions = sessions;
    }

    /** Follows from where it was; idempotent. */
    public synchronized void start() {
        if (this.running) {
            return;
        }
        this.running = true;
        JobRunner runner = JobRunner.create("ssh-recorder", JobRunner.CallerContext.DETACHED);
        this.thread = runner;
        runner.startBlockingThread(() -> ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.SSH_RECORDING,
            this::follow));
    }

    public synchronized void stop() {
        this.running = false;
        JobRunner runner = this.thread;
        this.thread = null;
        if (runner != null && !runner.stop(JobRunnerGroup.StopMode.CANCEL, STOP_MS)) {
            Blast.log("SSH RECORDER: still reading", STOP_MS, "ms after the stop");
        }
    }

    private void follow() {
        while (this.running) {
            boolean more = false;
            try {
                more = this.readOnce();
            } catch (IOException | RuntimeException failed) {
                Blast.log("SSH RECORDER: what was written could not be read or kept, and is tried again -", failed);
            }
            if (!more) {
                try {
                    Pace.sleep(LOOK);
                } catch (InterruptedException stopping) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /**
     * Reads on from where the last one stopped.
     *
     * @return whether there is more to read at once
     */
    boolean readOnce() throws IOException {
        String told = SshRecords.INSTANCE.readTo();
        String start = SshRecords.startOfMachine() + "/";
        boolean anew = told != null && !told.startsWith(start);
        String stored = told == null || anew ? null : told.substring(start.length());
        int colon = stored == null ? -1 : stored.lastIndexOf(':');
        String file = colon < 0 ? null : stored.substring(0, colon);
        long from = colon < 0 ? 0 : Long.parseLong(stored.substring(colon + 1));
        List<String> files;
        try (Stream<Path> all = Files.list(this.folder)) {
            files = all.map(each -> each.getFileName().toString()).filter(name -> name.matches("\\d+-\\d+")).sorted().toList();
        } catch (NoSuchFileException none) {
            return false;
        }
        if (files.isEmpty()) {
            return false;
        }
        boolean gone = file != null && !files.contains(file);
        if (!this.learned) {
            this.learned = true;
            Instant now = Now.instant();
            for (long session : this.sessions.open()) {
                if (this.sessions.of(session, now) == null) {
                    this.others.add(session);
                }
            }
            if (file != null && !gone) {
                this.learn(files.subList(0, files.indexOf(file) + 1), from);
            }
        }
        if (file == null || gone) {
            // The machine started anew, or more was written than is held.
            this.forget();
            this.known.clear();
            file = files.getFirst();
            from = 0;
        }
        byte[] read;
        long length;
        try (RandomAccessFile open = new RandomAccessFile(this.folder.resolve(file).toFile(), "r")) {
            length = open.length();
            read = new byte[(int) Math.min(MOST_AT_ONCE, Math.max(0, length - from))];
            open.seek(from);
            open.readFully(read);
        }
        int end = read.length;
        while (end > 0 && read[end - 1] != '\n') {
            end--;
        }
        if (end == 0 && read.length == MOST_AT_ONCE) {
            end = read.length;   // no line is this long: passed over rather than waited for
        }
        List<Happening> happened = new ArrayList<>();
        boolean noRoom = false;
        if (end > 0) {
            this.idle = 0;
            for (String line : new String(read, 0, end, StandardCharsets.UTF_8).lines().toList()) {
                noRoom |= line.equals(NO_ROOM);
                happened.addAll(this.trail.read(line));
            }
        } else if (++this.idle == 3) {
            happened.addAll(this.trail.flush());
        }
        int next = files.indexOf(file) + 1;
        String to = file + ":" + (from + end);
        boolean onward = end == 0 && from >= length && next < files.size();
        if (onward) {
            if (!files.get(next).split("-")[0].equals(file.split("-")[0])) {
                happened.addAll(this.trail.flush());
            }
            to = files.get(next) + ":0";
        }
        List<Happening> ofSsh = happened.stream().filter(this::isOfSsh).toList();
        if (!ofSsh.isEmpty() || !to.equals(stored)) {
            try {
                SshRecords.INSTANCE.take(ofSsh, start + to);
            } catch (RuntimeException unkept) {
                this.forget();   // what was half read is read again from where the store stands
                throw unkept;
            }
        }
        // A start of the machine ends every sign-in, and what they did was read as they did it: no loss to tell of.
        SshRecording.Standing stands = gone || noRoom ? SshRecords.INSTANCE.standing() : null;
        if (stands != null && stands != SshRecording.Standing.OFF) {
            SshRecords.INSTANCE.stands(SshRecording.Standing.LOST);
        }
        return onward || from + end < length && end > 0;
    }

    /**
     * Learns at the start which sessions sshd did not open, from what was read before the stop: cron's jobs and the
     * user managers go on starting programs, and a session that ended is one systemd does not know any more.
     */
    private void learn(@NonNull List<String> files, long to) throws IOException {
        AuditTrail before = new AuditTrail();
        for (String file : files) {
            long left = file.equals(files.getLast()) ? to : Long.MAX_VALUE;
            try (BufferedReader lines = Files.newBufferedReader(this.folder.resolve(file), StandardCharsets.ISO_8859_1)) {
                for (String line = lines.readLine(); line != null && left > 0; line = lines.readLine()) {
                    left -= line.length() + 1;
                    if (line.startsWith("type=LOGIN ") || line.startsWith("type=USER_START ")) {
                        before.read(line).forEach(this::isOfSsh);
                    }
                }
            }
        }
    }

    private void forget() {
        this.trail = new AuditTrail();
        this.entering.clear();
        this.learned = false;
    }

    private boolean isOfSsh(@NonNull Happening happening) {
        long session = happening.session();
        switch (happening) {
            case AuditTrail.Entering entering -> {
                this.entering.add(session);
                this.others.remove(session);
                return false;
            }
            case AuditTrail.Opened opened -> {
                this.entering.remove(session);
                this.known.add(session);
                return true;
            }
            default -> {
                if (this.known.contains(session)) {
                    return true;
                }
                if (this.entering.contains(session) || this.others.contains(session)) {
                    // sshd's own work before anybody is in, or cron's job, which nobody opens as sshd does.
                    return false;
                }
            }
        }
        if (!SshRecords.INSTANCE.knows(session)) {
            AuditTrail.Opened before = this.sessions.of(session, happening.at());
            if (before == null) {
                this.others.add(session);
                return false;
            }
            SshRecords.INSTANCE.take(List.of(before), null);
        }
        this.known.add(session);
        return true;
    }

    /** What systemd says of a session; one it does not know either is somebody's we cannot name. */
    private static final class Systemd implements Sessions {

        @Override
        public AuditTrail.@Nullable Opened of(long session, @NonNull Instant seen) {
            return askedOfSystemd(session, seen);
        }

        @Override
        public @NonNull List<Long> open() {
            try {
                ProcessOutcome outcome = Subprocess.of(List.of(ServerPrograms.LOGINCTL.command(), "list-sessions", "--no-legend", "--no-pager")).run();
                return outcome.stdout().text().lines().map(line -> line.trim().split("\\s+")[0])
                    .filter(id -> id.matches("\\d{1,10}")).map(Long::parseLong).toList();
            } catch (RuntimeException unasked) {
                Blast.log("SSH RECORDER: systemd did not say which sessions are open -", unasked.getMessage());
                return List.of();
            }
        }
    }

    private static AuditTrail.@Nullable Opened askedOfSystemd(long session, @NonNull Instant seen) {
        Map<String, String> said = new HashMap<>();
        try {
            ProcessOutcome outcome = Subprocess.of(List.of(ServerPrograms.LOGINCTL.command(), "show-session", String.valueOf(session), "-p", "Name",
                "-p", "Service", "-p", "RemoteHost", "-p", "Leader", "-p", "TimestampMonotonic")).run();
            if (outcome.exitCode() == 0) {
                outcome.stdout().text().lines().forEach(line -> {
                    int is = line.indexOf('=');
                    if (is > 0) {
                        said.put(line.substring(0, is), line.substring(is + 1).trim());
                    }
                });
            }
        } catch (RuntimeException unasked) {
            Blast.log("SSH RECORDER: systemd did not say who session", session, "is -", unasked.getMessage());
        }
        if (said.isEmpty()) {
            return new AuditTrail.Opened(session, seen, 0, "", "");
        }
        if (!SSHD.contains(said.getOrDefault("Service", ""))) {
            return null;
        }
        Instant since = seen;
        try {
            // Both count from the start of the machine, so its clock and zone say nothing here.
            double up = Double.parseDouble(Files.readString(Path.of("/proc/uptime")).split(" ")[0]);
            long began = Long.parseLong(said.getOrDefault("TimestampMonotonic", ""));
            since = Now.instant().minusMillis((long) (up * 1000) - began / 1000);
        } catch (IOException | RuntimeException unreadable) {
            Blast.log("SSH RECORDER: systemd's moment of session", session, "could not be read");
        }
        String leader = said.getOrDefault("Leader", "0");
        return new AuditTrail.Opened(session, since, leader.matches("\\d{1,10}") ? Long.parseLong(leader) : 0,
            said.getOrDefault("Name", ""), said.getOrDefault("RemoteHost", ""));
    }
}
