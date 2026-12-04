package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.server.incus.IncusConsoleOperation;
import be.elevenways.hohenheim.server.incus.IncusWebSocket;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link ConsoleStream} over an Incus console websocket. A console is one merged TTY
 * stream, so every chunk reports as stdout; the daemon closing the socket in order is
 * ENDED (console detached / workload gone), and so is, for the terminal of a program,
 * its empty end message (the program exited); a mid-stream transport failure is
 * DAEMON_LOST. However it ends, its console operation is released with it: a running one
 * holds the instance's only console.
 */
final class IncusConsoleStream implements ConsoleStream {

    private final @NonNull IncusWebSocket socket;
    private final @NonNull IncusConsoleOperation operation;
    private final boolean emptyMessageEnds;
    private final AtomicBoolean consumerClosed = new AtomicBoolean();
    private volatile @Nullable Termination termination;
    private volatile @NonNull String detail = "";

    private IncusConsoleStream(@NonNull IncusWebSocket socket, @NonNull IncusConsoleOperation operation,
                               boolean emptyMessageEnds) {
        this.socket = socket;
        this.operation = operation;
        this.emptyMessageEnds = emptyMessageEnds;
    }

    /** @return the stream of an instance's console, which only the socket's close ends */
    static @NonNull IncusConsoleStream ofConsole(@NonNull IncusWebSocket socket,
                                                 @NonNull IncusConsoleOperation operation) {
        return new IncusConsoleStream(socket, operation, false);
    }

    /**
     * The terminal of a program an interactive exec runs, which its empty end message ends too.
     *
     * AIDEV-NOTE: the empty message is the exec's alone. When the program exits Incus sends one EMPTY binary message
     * on the terminal socket and keeps the socket open until its client closes it: observed on Incus 7.3 on Daystrom
     * 2026-12-04 by the shell's live journey (IncusGuestAccessLiveTest step 4: "exit" ends the session, which nothing
     * else would end). No recorded exchange shows the boot console sending one, so a console keeps the socket's close
     * as its only end.
     */
    static @NonNull IncusConsoleStream ofProgram(@NonNull IncusWebSocket socket,
                                                 @NonNull IncusConsoleOperation operation) {
        return new IncusConsoleStream(socket, operation, true);
    }

    @Override
    public @Nullable Chunk next() {
        if (this.termination != null) {
            return null;
        }
        byte[] message;
        try {
            message = this.socket.receive();
        } catch (IOException lost) {
            settle(this.consumerClosed.get() ? Termination.CONSUMER_CLOSED
                : Termination.DAEMON_LOST, String.valueOf(lost.getMessage()));
            return null;
        }
        if (message == null || (this.emptyMessageEnds && message.length == 0)) {
            settle(this.consumerClosed.get() ? Termination.CONSUMER_CLOSED
                : Termination.ENDED, "");
            return null;
        }
        return new Chunk(false, message);
    }

    @Override
    public void writeStdin(byte @NonNull [] data) throws IOException {
        if (this.termination != null) {
            throw new IOException("console stream is over (" + this.termination + ")");
        }
        this.socket.send(data);
    }

    @Override
    public @NonNull Termination termination() {
        Termination settled = this.termination;
        if (settled == null) {
            throw new IllegalStateException("the console stream is still live");
        }
        return settled;
    }

    @Override
    public @NonNull String detail() {
        return this.detail;
    }

    @Override
    public void close() {
        this.consumerClosed.set(true);
        this.socket.close();
        this.operation.close();
    }

    private void settle(@NonNull Termination termination, @NonNull String detail) {
        if (this.termination == null) {
            this.termination = termination;
            this.detail = detail;
        }
        this.operation.close();
    }
}
