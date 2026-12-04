package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusConsoleOperation;
import be.elevenways.hohenheim.server.incus.IncusWebSocket;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.hohenheim.server.util.Watchdog;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * One interactive Incus exec behind a pseudo-terminal: its terminal socket is the byte pipe, its control socket
 * carries the window size and the hang-up.
 *
 * AIDEV-NOTE: when the program exits the daemon sends an EMPTY message on the terminal socket and keeps the socket
 * and the operation open until its client closes them ({@link IncusConsoleStream#ofProgram} reads that message as the
 * end). Closing only the sockets leaves the program running (both observed on Incus 7.3, 2026-12-04), so a close first
 * sends SIGHUP on the control socket (what a terminal that goes away sends its shell; the shell and its foreground
 * job end), then releases both sockets and cancels the operation.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class IncusPtySession implements PtySupport.PtySession {

    private static final Logger LOG = Logger.getLogger(IncusPtySession.class.getName());

    /** The hang-up signal's number, the same on every Linux architecture Incus runs. */
    private static final int SIGHUP = 1;

    /** The exit codes a POSIX shell gives a program that could not run (126) or was not found (127). */
    private static final int NOT_EXECUTABLE = 126;
    private static final int NOT_FOUND = 127;

    /** The status code Incus gives an operation that failed. */
    private static final int FAILED = 400;

    private final @NonNull IncusClient incus;
    private final @NonNull String handle;
    private final @NonNull IncusConsoleOperation operation;
    private final @NonNull IncusConsoleStream stream;
    private final AtomicBoolean closed = new AtomicBoolean();

    IncusPtySession(@NonNull IncusClient incus, @NonNull String handle, @NonNull IncusConsoleOperation operation,
                    @NonNull IncusWebSocket terminal) {
        this.incus = incus;
        this.handle = handle;
        this.operation = operation;
        this.stream = IncusConsoleStream.ofProgram(terminal, operation);
    }

    @Override
    public @NonNull ConsoleStream stream() {
        return this.stream;
    }

    @Override
    public void resize(int cols, int rows) throws IOException {
        this.control(Map.of("command", "window-resize",
            "args", Map.of("width", String.valueOf(cols), "height", String.valueOf(rows))));
    }

    @Override
    public boolean failedToStart() throws IOException {
        Map<String, Object> current = this.incus.operation(this.operation.data().operationPath());
        if (current.get("metadata") instanceof Map<?, ?> metadata && metadata.get("return") instanceof Number code) {
            return code.intValue() == NOT_EXECUTABLE || code.intValue() == NOT_FOUND;
        }
        IOException failed = this.failureOf(current);
        if (failed != null) {
            throw failed;
        }
        return false;
    }

    @Override
    public @Nullable IOException failure() throws IOException {
        return this.failureOf(this.incus.operation(this.operation.data().operationPath()));
    }

    /**
     * The failure an operation object of this exec ended in.
     *
     * AIDEV-NOTE: a virtual machine whose agent does not answer still ACCEPTS the exec and fails its operation once the
     * sockets link ({@code VM agent isn't currently running}, Incus 7.3), which can be before or after the start's
     * settle; a failed operation that carries no exit code is the guest's refusal either way.
     *
     * @return the failure the operation ended in, null while it runs or when it did not fail
     */
    private @Nullable IOException failureOf(@NonNull Map<String, Object> current) {
        if (!(current.get("status_code") instanceof Number status) || status.intValue() != FAILED) {
            return null;
        }
        String words = String.valueOf(current.get("err"));
        GuestUnreachable refusal = GuestUnreachable.named(this.handle, words, null);
        return refusal != null ? refusal : new IOException("The shell of '" + this.handle + "' failed: " + words);
    }

    /**
     * Hangs the shell up, then releases both sockets and the operation.
     *
     * AIDEV-NOTE: a daemon that stops reading the control socket must not keep the terminal open. The hang-up is sent
     * under the client's own request deadline, whose expiry closes the stream (and with it the control socket a
     * blocked send waits on), and the stream closes whatever the send did.
     */
    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        Watchdog.Deadline deadline = Watchdog.schedule(this.stream::close, IncusClient.DEFAULT_TIMEOUT_MS);
        try {
            this.control(Map.of("command", "signal", "signal", SIGHUP));
        } catch (IOException ended) {
            LOG.log(Level.FINE, "the shell's operation took no hang-up; it ended already", ended);
        } finally {
            deadline.cancel();
            this.stream.close();
        }
    }

    private void control(@NonNull Map<String, Object> message) throws IOException {
        this.operation.control(Json.stringify(message).getBytes(StandardCharsets.UTF_8));
    }
}
