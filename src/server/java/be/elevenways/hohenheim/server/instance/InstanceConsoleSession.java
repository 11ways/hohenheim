package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.runtime.ConsoleStream;
import be.elevenways.hohenheim.server.runtime.ConsoleText;
import be.elevenways.hohenheim.server.runtime.ConsoleStreamSupport;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.security.KnownValueRedactor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * ONE live console attachment of one instance: pumps the driver's {@link ConsoleStream}
 * on a virtual thread, keeps a bounded replay ring, fans chunks out to listeners (the
 * admin WebSocket), assembles lines for the readiness matcher, and records the stop
 * observations that suppress crash detection. Lifecycle is owned by
 * {@link InstanceConsoles}. The only database write it performs is flushing its own ring
 * through the {@link InstanceConsoleLogs.Sink} the hub hands it -- status writes stay with
 * the hub, which owns the fence.
 *
 * AIDEV-NOTE: REDACTION IS AT INGEST. Every byte the driver produces passes through the
 * session's {@link KnownValueRedactor} before it touches the ring, the line matcher,
 * a viewer or the persisted log -- so raw output exists in exactly one place (a local
 * variable in {@link #pump()}) and no copy of a secret survives behind it. Redacting per
 * consumer instead would mean keeping the raw text and trusting every future reader, which
 * is the leak rather than the fix.
 */
final class InstanceConsoleSession {

    /** Replay ring cap: recent console text kept for a subscribing viewer. */
    private static final int RING_CAP = 64 * 1024;

    /** A console line longer than this is matched in slices; nothing accumulates past it. */
    private static final int LINE_CAP = 8 * 1024;

    /** How often the ring is written down; the proclog cadence, for the same reason. */
    private static final long FLUSH_INTERVAL_MS = 30_000;

    interface ExitListener {
        /** Runs once, on the pump thread, after the stream terminated. */
        void onStreamEnd(@NonNull InstanceConsoleSession session,
                         ConsoleStream.@NonNull Termination termination, @NonNull String detail);
    }

    /** The driver's geometry setter for an INTERACTIVE console (a bound resizeConsole). */
    interface Resizer {
        void resize(int cols, int rows) throws IOException;
    }

    private final int instanceId;
    private final @NonNull String handle;
    private final ConsoleStreamSupport.@NonNull Console console;
    private final @NonNull Resizer resizer;
    private final @Nullable String stopCommand;
    private final @NonNull ExitListener exitListener;
    private final @NonNull KnownValueRedactor redactor;
    private final InstanceConsoleLogs.@Nullable Sink logSink;

    private volatile long lastFlushAt;

    private final StringBuilder ring = new StringBuilder();
    private final StringBuilder currentLine = new StringBuilder();
    private final List<Consumer<String>> listeners = new CopyOnWriteArrayList<>();
    private final CountDownLatch ended = new CountDownLatch(1);

    private final InstanceConsoles.Generation generation;

    private volatile boolean stopObserved;
    private volatile boolean settledByOperation;
    private final @NonNull String scopeKey;
    private volatile boolean closedByHub;
    private final boolean exclusive;

    // Readiness matcher state, guarded by `this` (armed after the STARTING stamp so the
    // async RUNNING flip can never race the deploy thread's own stamp; arming scans the
    // ring first, so a line that arrived before arming still matches).
    private @Nullable String readinessLine;
    private @Nullable Runnable readinessAction;
    private boolean readinessMatched;

    // Boot prompt state, guarded by `this`: armed on a start with install media in a drive (BootPrompt), let go once
    // answered or given up on; while armed it holds an exclusive console, as an awaited readiness line does.
    private @Nullable BootPrompt bootPrompt;
    private @Nullable Runnable bootPromptAnswered;

    InstanceConsoleSession(int instanceId, @NonNull String scopeKey, @NonNull String handle,
                           ConsoleStreamSupport.@NonNull Console console,
                           boolean exclusive,
                           @NonNull Resizer resizer,
                           @Nullable String stopCommand,
                           @NonNull KnownValueRedactor redactor,
                           InstanceConsoleLogs.@Nullable Sink logSink,
                           InstanceConsoles.Generation generation,
                           @NonNull ExitListener exitListener) {
        this.instanceId = instanceId;
        this.scopeKey = scopeKey;
        this.handle = handle;
        this.generation = generation;
        this.console = console;
        this.exclusive = exclusive;
        this.resizer = resizer;
        this.stopCommand = stopCommand == null || stopCommand.isBlank()
            ? null : stopCommand.trim();
        this.redactor = redactor;
        this.logSink = logSink;
        this.lastFlushAt = Now.millis();
        this.exitListener = exitListener;
    }

    /**
     * Starts the pump on {@code pumps}, a thread of the hub's runtime member.
     *
     * AIDEV-NOTE: the pump is the SYSTEM's watch of the workload, never the continuation of
     * whoever opened the session. It outlives that request, and everything it does is a
     * system reaction: the readiness stamp, the episode log and the exit policy (status,
     * port release, crash-loop alert, crash restart). Carrying the opener made a
     * CONSOLE-only viewer's session restart a crashed workload as that viewer, which the
     * POWER gate refused, leaving it down. Viewer reads stay gated where they happen: the
     * attach and the socket's revalidate, both on the viewer's own thread.
     *
     * @throws IllegalStateException when the runtime stopped
     */
    void start(@NonNull JobRunner pumps) {
        pumps.startThread(() -> ExecutionIdentity.runDetachedAsSystem(
            HohenheimSystemPurposes.INSTANCE_CONSOLE, this::pump));
    }

    /**
     * Teach the live redactor a value declared secret after this session opened.
     *
     * @return false when the value is too short to be redacted (see {@link KnownValueRedactor#addSecret(String)})
     */
    boolean addSecret(@NonNull String secret) {
        return this.redactor.addSecret(secret);
    }

    int instanceId() {
        return this.instanceId;
    }

    /** The controller-scoped name of the workload this session watches: THE key of the console registries. */
    @NonNull String scopeKey() {
        return this.scopeKey;
    }

    @NonNull String handle() {
        return this.handle;
    }

    boolean stdinDelivered() {
        return this.console.stdinDelivered();
    }

    /** Whether the workload sits behind a pseudo-terminal (keystrokes and resize apply). */
    boolean interactive() {
        return this.console.interactive();
    }

    /**
     * Raw keystrokes toward an INTERACTIVE workload's pseudo-terminal: no newline is
     * appended and no stop command is matched, because a terminal echoes what is typed and
     * a keystroke stream has no line to match.
     *
     * @throws IOException when the console is not interactive, stdin does not reach the
     *         workload, or the stream is over
     */
    void writeRaw(@NonNull String keystrokes) throws IOException {
        if (!this.interactive()) {
            throw new IOException("Container '" + this.handle + "' has a plain console;"
                + " keystrokes need a pseudo-terminal (console_kind=tty)");
        }
        if (!this.console.stdinDelivered()) {
            throw new IOException("Container '" + this.handle + "' was created without"
                + " OpenStdin; keystrokes cannot reach it (redeploy to fix)");
        }
        this.console.stream().writeStdin(keystrokes.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Tell an INTERACTIVE workload's pseudo-terminal its viewer's geometry.
     *
     * @throws IOException when the console is not interactive or the driver refuses
     */
    void resize(int cols, int rows) throws IOException {
        if (!this.interactive()) {
            throw new IOException("Container '" + this.handle + "' has a plain console;"
                + " there is no terminal geometry to set");
        }
        this.resizer.resize(cols, rows);
    }

    /** The stream is over (any termination). */
    boolean isEnded() {
        return this.ended.getCount() == 0;
    }

    /** Whether the hub closed this session itself (released, replaced), so its end was nobody else's. */
    boolean closedByHub() {
        return this.closedByHub;
    }

    private void pump() {
        ConsoleStream stream = this.console.stream();
        ConsoleText text = new ConsoleText();
        ConsoleStream.Chunk chunk;
        while ((chunk = stream.next()) != null) {
            this.deliver(this.redactor.feed(text.decode(chunk)));
        }
        this.deliver(this.redactor.feed(text.finish()));
        // Whatever the redactor was still holding back is released; a held secret prefix (the
        // stream ended mid-secret) comes out masked, never swallowed and never in the clear.
        this.deliver(this.redactor.flush());
        // The episode is over: write it down once more, unthrottled, so the last output
        // before an exit is in the history rather than only in a ring about to be dropped.
        this.persistLog();
        this.ended.countDown();
        ConsoleStream.Termination termination = stream.termination();
        try {
            this.exitListener.onStreamEnd(this, this.closedByHub
                ? ConsoleStream.Termination.CONSUMER_CLOSED : termination, stream.detail());
        } catch (RuntimeException e) {
            Blast.log("CONSOLE: exit handling for instance", this.instanceId,
                "failed:", e.getMessage());
        }
    }

    /** Fan out ALREADY-REDACTED text; every caller passes it through the redactor first. */
    private void deliver(@NonNull String text) {
        if (text.isEmpty()) {
            return;
        }
        Runnable matched = null;
        Runnable answer = null;
        synchronized (this) {
            this.ring.append(text);
            if (this.ring.length() > RING_CAP) {
                this.ring.delete(0, this.ring.length() - RING_CAP);
            }
            matched = this.feedLines(text);
            answer = this.bootPromptStanding();
        }
        for (Consumer<String> listener : this.listeners) {
            try {
                listener.accept(text);
            } catch (RuntimeException ignored) {
                // one dead viewer must not kill the pump
            }
        }
        if (matched != null) {
            matched.run();
        }
        if (answer != null) {
            answer.run();
        }
        if (Now.millis() - this.lastFlushAt >= FLUSH_INTERVAL_MS) {
            this.persistLog();
        }
    }

    /** Write the (already redacted) ring into this episode's row; no-op without a sink. */
    private void persistLog() {
        InstanceConsoleLogs.Sink sink = this.logSink;
        if (sink == null) {
            return;
        }
        this.lastFlushAt = Now.millis();
        String text;
        synchronized (this) {
            text = this.ring.toString();
        }
        sink.flush(text);
    }

    /** Test seam: write the episode down right now instead of waiting for the interval. */
    void flushLogNow() {
        this.persistLog();
    }

    /** Assemble lines and run the readiness matcher; returns the action to fire, once. */
    private @Nullable Runnable feedLines(@NonNull String text) {
        Runnable fire = null;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n' || this.currentLine.length() >= LINE_CAP) {
                if (fire == null) {
                    fire = this.matchLine(this.currentLine.toString());
                }
                this.currentLine.setLength(0);
                if (c != '\n') {
                    this.currentLine.append(c);
                }
            } else if (c != '\r') {
                this.currentLine.append(c);
            }
        }
        return fire;
    }

    private @Nullable Runnable matchLine(@NonNull String line) {
        if (this.readinessMatched || this.readinessLine == null || this.readinessAction == null) {
            return null;
        }
        if (!line.contains(this.readinessLine)) {
            return null;
        }
        this.readinessMatched = true;
        Runnable action = this.readinessAction;
        this.readinessAction = null;
        return action;
    }

    /**
     * Seed the ring with console output the daemon buffered BEFORE this attach (the
     * deferred-attach shape: Incus only opens a console on a running workload). Runs
     * before {@link #armReadiness}, whose backlog scan then covers the seeded text.
     * The live stream may repeat some of it -- harmless for matching, and a viewer
     * merely sees the boot text; line-splitting deliberately does not run over the
     * seed, so a partial live chunk cannot fuse with backlog text into a false line.
     */
    void seedBacklog(@NonNull String text) {
        if (text.isEmpty()) {
            return;
        }
        // The backlog is a WHOLE text of its own, so it is redacted as its own stream (a fresh redactor fed all of it,
        // then flushed), never line by line and never through the live redactor, whose held-back tail belongs to the
        // running stream. Read on the attaching caller's thread, under its Db scope, like the live redactor at open.
        String safe = ConsoleRedaction.redactWhole(text, this.instanceId);
        synchronized (this) {
            this.ring.insert(0, safe);
            if (this.ring.length() > RING_CAP) {
                this.ring.delete(0, this.ring.length() - RING_CAP);
            }
        }
    }

    /**
     * Arm the readiness matcher AFTER the caller stamped {@code starting}: scans the
     * output already seen (so a line that raced the arm still counts), then watches
     * live lines. The action runs at most once, off the arming or pump thread.
     */
    void armReadiness(@NonNull String line, @NonNull Runnable action) {
        Runnable fire = null;
        synchronized (this) {
            this.readinessLine = line;
            this.readinessAction = action;
            if (this.ring.indexOf(line) >= 0) {
                this.readinessMatched = true;
                this.readinessAction = null;
                fire = action;
            }
        }
        if (fire != null) {
            fire.run();
        }
    }

    /** The instance's console generation this session was opened in (see InstanceConsoles#isCurrent). */
    InstanceConsoles.Generation generation() {
        return this.generation;
    }

    synchronized boolean readinessMatched() {
        return this.readinessMatched;
    }

    /**
     * Arms the boot prompt's answer: scans the output already seen, then every chunk after it; the key goes to the
     * console at most once, while the prompt stands, and {@code answered} runs after it, off the arming or pump thread.
     */
    void armBootPrompt(@NonNull BootPrompt prompt, @NonNull Runnable answered) {
        Runnable answer;
        synchronized (this) {
            this.bootPrompt = prompt;
            this.bootPromptAnswered = answered;
            answer = this.bootPromptStanding();
        }
        if (answer != null) {
            answer.run();
        }
    }

    /** @return the armed prompt's answer when the prompt stands at the end of the ring, once; null otherwise */
    private @Nullable Runnable bootPromptStanding() {
        BootPrompt prompt = this.bootPrompt;
        Runnable answered = this.bootPromptAnswered;
        if (prompt == null || answered == null || !prompt.standsAtEndOf(this.ring)) {
            return null;
        }
        this.bootPrompt = null;
        this.bootPromptAnswered = null;
        return () -> {
            try {
                this.console.stream().writeStdin(prompt.answer().getBytes(StandardCharsets.UTF_8));
            } catch (IOException | RuntimeException unwritten) {
                Blast.log("CONSOLE: the boot prompt of instance", this.instanceId, "could not be answered:",
                    unwritten.getMessage());
            }
            answered.run();
        };
    }

    /** @return whether a boot prompt was still awaited, which it no longer is */
    synchronized boolean stopAwaitingBootPrompt() {
        boolean awaited = this.bootPrompt != null;
        this.bootPrompt = null;
        this.bootPromptAnswered = null;
        return awaited;
    }

    /**
     * Subscribe a viewer: replays the ring, then live chunks -- under the ring lock, so
     * no chunk is lost or doubled between replay and subscription.
     *
     * @return false when the hub already closed this session, so the viewer follows nothing here
     */
    boolean subscribe(@NonNull Consumer<String> listener) {
        synchronized (this) {
            if (this.closedByHub) {
                return false;
            }
            if (this.ring.length() > 0) {
                listener.accept(this.ring.toString());
            }
            this.listeners.add(listener);
            return true;
        }
    }

    void unsubscribe(@NonNull Consumer<String> listener) {
        this.listeners.remove(listener);
    }

    /**
     * Closes this session when its console is exclusive and nothing needs it: no viewer follows it, no readiness
     * line and no boot prompt is still awaited. A stop command does not hold it: the stop opens the console for itself.
     * Atomic with {@link #subscribe}.
     *
     * @return whether it closed
     */
    synchronized boolean releaseIfIdle() {
        if (!this.exclusive || this.closedByHub || !this.listeners.isEmpty() || this.bootPrompt != null
                || this.awaitsReadiness()) {
            return false;
        }
        this.close();
        return true;
    }

    /** @return whether a readiness line is still waited for here */
    synchronized boolean awaitsReadiness() {
        return this.readinessLine != null && !this.readinessMatched;
    }

    /** Stops awaiting the readiness line once its deadline gave up on it; a late line then fires nothing. */
    synchronized void stopAwaitingReadiness() {
        this.readinessLine = null;
        this.readinessAction = null;
    }

    /**
     * Send one console line to the workload's stdin. A line equal to the template's
     * stop command marks the coming exit as OBSERVED, which suppresses crash detection
     * -- whether it was typed by an operator or sent by the graceful-stop path.
     *
     * @throws IOException when stdin does not reach the workload or the stream is over
     */
    void sendCommand(@NonNull String command) throws IOException {
        if (!this.console.stdinDelivered()) {
            throw new IOException("Container '" + this.handle + "' was created without"
                + " OpenStdin; console input cannot reach it (redeploy to fix)");
        }
        String line = command.stripTrailing();
        if (this.stopCommand != null && line.trim().equals(this.stopCommand)) {
            this.stopObserved = true;
        }
        this.console.stream().writeStdin((line + "\n").getBytes(StandardCharsets.UTF_8));
    }

    /** The template's stop command, or null when it declares none. */
    @Nullable String stopCommand() {
        return this.stopCommand;
    }

    /**
     * Mark the coming exit as the work of an operation holding the record's claim (stop, destroy, a move): that
     * operation stamps the outcome and keeps or releases the ports itself, so the exit policy leaves it alone.
     */
    void markSettledByOperation() {
        this.stopObserved = true;
        this.settledByOperation = true;
    }

    boolean settledByOperation() {
        return this.settledByOperation;
    }

    boolean stopObserved() {
        return this.stopObserved;
    }

    /** Wait for the stream to end (graceful-stop path). */
    boolean awaitEnd(long timeoutMs) {
        try {
            return this.ended.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Hub-side close: the exit listener sees CONSUMER_CLOSED regardless of race. */
    void close() {
        this.closedByHub = true;
        this.console.stream().close();
    }
}
