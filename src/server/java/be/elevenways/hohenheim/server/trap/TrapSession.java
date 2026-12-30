package be.elevenways.hohenheim.server.trap;

import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import be.elevenways.zenit.sftp.server.SshChannel;
import be.elevenways.zenit.sftp.server.SshPeer;
import be.elevenways.zenit.sftp.server.SshProgram;
import be.elevenways.zenit.sftp.server.SshRequest;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;

/**
 * One connection to the trap, from its first try: what it did goes to the spool, and its limits end it.
 *
 * AIDEV-NOTE: nothing is done for a connection that is not kept: when the spool does not take an event the connection
 * ends there.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class TrapSession {

    /** How much of an answer is kept: the trap gave it, so the beginning is enough to follow what happened. */
    private static final int ANSWER_KEPT = 4096;
    /** The longest name, path or address kept. */
    private static final int WORD_KEPT = 2048;

    private final String id = UUID.randomUUID().toString();
    private final SshPeer peer;
    private final String address;
    private final TrapSpool spool;
    private final TrapLimits limits;
    private final long started = Now.monotonicNanos();
    private volatile @Nullable PretendFiles files;
    private volatile String name = "";
    private TrapEvent.@Nullable End why;
    private int lines;
    private volatile boolean over;

    TrapSession(@NonNull SshPeer peer, @NonNull String address, @NonNull TrapSpool spool,
                @NonNull TrapLimits limits) {
        this.peer = peer;
        this.address = address;
        this.spool = spool;
        this.limits = limits;
    }

    @NonNull TrapLimits limits() {
        return this.limits;
    }

    /** @return the name the client signs in with */
    @NonNull String name() {
        return this.name;
    }

    void name(@NonNull String name) {
        this.name = name;
    }

    /** @return the files this session sees, every channel of it the same */
    synchronized @NonNull PretendFiles files() {
        PretendFiles files = this.files;
        if (files == null) {
            files = new PretendFiles(this.name);
            this.files = files;
        }
        return files;
    }

    /** Keeps what happened. */
    void record(@NonNull TrapEvent event) throws IOException {
        try {
            this.spool.write(this.id, this.address, event);
        } catch (IOException notKept) {
            TrapMain.say("something that happened could not be kept; its connection ends");
            this.end(TrapEvent.End.SPOOL);
            throw notKept;
        }
    }

    /** @return whether the session ended: whatever still answers it stops */
    boolean over() {
        return this.over;
    }

    /** @throws IOException once the session ended, for what would otherwise go on without anybody listening */
    void goesOn() throws IOException {
        if (this.over) {
            throw new IOException("the session ended");
        }
    }

    /** Counts one more thing asked of this session. */
    synchronized void count() throws SessionOver {
        if (this.lines >= this.limits.linesPerSession()) {
            throw new SessionOver(TrapEvent.End.LINES);
        }
        this.lines++;
    }

    void line(@NonNull String text, boolean cut, @NonNull String answer, int status, @NonNull Duration typed,
              int pieces) throws IOException {
        this.record(new TrapEvent.Line(text, cut, cut(answer, ANSWER_KEPT), status, typed.toMillis(), pieces));
    }

    void wanted(TrapEvent.@NonNull Want want, @NonNull String target) throws IOException {
        this.record(new TrapEvent.Wanted(want, word(target)));
    }

    void planted(@NonNull String place, @NonNull String key) throws IOException {
        this.record(new TrapEvent.Planted(word(place), cut(key, 4 * WORD_KEPT)));
    }

    void upload(TrapEvent.@NonNull Way way, @NonNull String file, byte @NonNull [] bytes, boolean whole)
            throws IOException {
        this.upload(way, file, bytes.length, DigestAlgorithm.SHA_256.digest().digest(bytes), whole);
    }

    void upload(TrapEvent.@NonNull Way way, @NonNull String file, long bytes, byte @NonNull [] sha256, boolean whole)
            throws IOException {
        this.record(new TrapEvent.Upload(way, word(file), bytes, HexFormat.of().formatHex(sha256), whole));
    }

    static @NonNull String word(@NonNull String text) {
        return cut(text, WORD_KEPT);
    }

    static @NonNull String cut(@NonNull String text, int most) {
        return text.length() <= most ? text : text.substring(0, most);
    }

    /** @return what answers the request; a limit met while it does ends the session */
    @Nullable SshProgram answer(@NonNull SshRequest request) {
        SshProgram program = switch (request) {
            case SshRequest.Shell shell -> channel -> new PretendTerminal(this, channel).talk();
            case SshRequest.Command command -> channel -> this.run(command.line(), channel);
            case SshRequest.Subsystem subsystem -> channel -> new PretendSftp(this, channel).serve();
        };
        return channel -> {
            try {
                return program.run(channel);
            } catch (SessionOver over) {
                this.end(over.why());
                throw over;
            }
        };
    }

    /** Answers one command line sent without a shell. */
    private int run(@NonNull String line, @NonNull SshChannel channel) throws IOException {
        PretendShell shell = new PretendShell(this, PretendInput.of(channel, this.limits.uploadBytes()));
        PretendShell.Answer answer = shell.typed(PretendInput.bytes(line), Duration.ZERO, 1);
        channel.out().write(PretendInput.raw(answer.out()));
        channel.err().write(PretendInput.raw(answer.err()));
        return answer.status();
    }

    /** Ends the session, for the first reason given. */
    void end(TrapEvent.@NonNull End why) {
        synchronized (this) {
            if (this.why == null) {
                this.why = why;
            }
        }
        this.over = true;
        this.peer.close();
    }

    /** The connection closed. */
    void closed() {
        this.over = true;
        TrapEvent.End why;
        int lines;
        synchronized (this) {
            why = this.why == null ? TrapEvent.End.LEFT : this.why;
            lines = this.lines;
        }
        long seconds = Duration.ofNanos(Now.monotonicNanos() - this.started).toSeconds();
        try {
            this.spool.write(this.id, this.address, new TrapEvent.Ended(why, lines, seconds));
        } catch (IOException notKept) {
            TrapMain.say("the end of a session could not be kept");
        }
    }
}
