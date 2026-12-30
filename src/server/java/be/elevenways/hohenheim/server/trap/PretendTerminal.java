package be.elevenways.hohenheim.server.trap;

import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.sftp.server.SshChannel;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Duration;

/**
 * The pretend server's shell as somebody types in it: reads line by line, echoes to a terminal as a real one does,
 * and prints the answer.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class PretendTerminal {

    private static final int INTERRUPT = 3;
    private static final int END = 4;
    private static final int BACKSPACE = 8;
    private static final int KILL_LINE = 21;
    private static final int ESCAPE = 27;
    private static final int DELETE = 127;

    private final TrapSession session;
    private final SshChannel channel;
    private final byte[] buffer = new byte[4096];
    private int at;
    private int filled;
    private int pieces;
    private boolean afterReturn;

    /** One line that was sent. */
    private record Typed(@NonNull String text, @NonNull Duration time, int pieces) {
    }

    PretendTerminal(@NonNull TrapSession session, @NonNull SshChannel channel) {
        this.session = session;
        this.channel = channel;
    }

    /** @return the exit status, once the client leaves the shell */
    int talk() throws IOException {
        PretendShell shell = new PretendShell(this.session, new Keyboard());
        if (this.channel.terminal()) {
            this.print(PretendHost.GREETING);
        }
        while (true) {
            if (this.channel.terminal()) {
                this.print(shell.prompt());
            }
            Typed line = this.read();
            if (line == null) {
                if (this.channel.terminal()) {
                    this.print("logout\n");
                }
                return shell.status();
            }
            if (line.text().isBlank()) {
                this.session.count();
                continue;
            }
            PretendShell.Answer answer = shell.typed(line.text(), line.time(), line.pieces());
            this.print(answer.out() + answer.err());
            if (answer.left()) {
                return answer.status();
            }
        }
    }

    private void print(@NonNull String text) throws IOException {
        this.channel.out().write(PretendInput.raw(this.channel.terminal() ? text.replace("\n", "\r\n") : text));
        this.channel.out().flush();
    }

    /** @return the next byte, -1 once the client sends no more */
    private int next() throws IOException {
        if (this.at == this.filled) {
            this.at = 0;
            this.filled = Math.max(0, this.channel.in().read(this.buffer));
            if (this.filled == 0) {
                return -1;
            }
            this.pieces++;
        }
        return this.buffer[this.at++] & 0xFF;
    }

    /** @return the next line, null once the client leaves */
    private @Nullable Typed read() throws IOException {
        StringBuilder line = new StringBuilder();
        long first = 0;
        int before = 0;
        while (true) {
            int next = this.next();
            if (first == 0) {
                first = Now.monotonicNanos();
                before = this.pieces - 1;
            }
            if (next < 0) {
                return line.isEmpty() ? null : this.typed(line, first, before);
            }
            boolean feedOfReturn = next == '\n' && this.afterReturn;
            this.afterReturn = next == '\r';
            if (feedOfReturn) {
                first = 0;
                continue;
            }
            if (next == '\n' || next == '\r') {
                this.echo("\n");
                return this.typed(line, first, before);
            }
            if (!this.channel.terminal()) {
                line.append((char) next);
            } else if (next == END && line.isEmpty()) {
                return null;
            } else if (next == INTERRUPT) {
                this.echo("^C\n");
                return new Typed("", Duration.ZERO, 1);
            } else if (next == ESCAPE) {
                this.skipKey();
            } else if (next == BACKSPACE || next == DELETE) {
                if (!line.isEmpty()) {
                    line.setLength(line.length() - 1);
                    this.echo("\b \b");
                }
            } else if (next == KILL_LINE) {
                this.echo("\b \b".repeat(line.length()));
                line.setLength(0);
            } else if (next >= ' ') {
                line.append((char) next);
                this.echo(String.valueOf((char) next));
            }
            if (line.length() >= this.session.limits().lineBytes()) {
                this.session.count();
                this.session.line(PretendInput.text(line.toString()), true, "", 1, this.since(first),
                    this.pieces - before);
                throw new SessionOver(TrapEvent.End.LINE_LENGTH);
            }
        }
    }

    private @NonNull Typed typed(@NonNull StringBuilder line, long first, int before) {
        return new Typed(line.toString(), this.since(first), this.pieces - before);
    }

    private @NonNull Duration since(long first) {
        return Duration.ofNanos(Now.monotonicNanos() - first);
    }

    /** Skips the rest of a key that is sent as an escape sequence: an arrow, a paste's marks. */
    private void skipKey() throws IOException {
        int next = this.next();
        if (next != '[' && next != 'O') {
            return;
        }
        do {
            next = this.next();
        } while (next >= 0 && next < '@');
    }

    private void echo(@NonNull String text) throws IOException {
        if (this.channel.terminal()) {
            this.print(text);
        }
    }

    /** What a command reads that waits for the keyboard: lines, until the end is typed. */
    private final class Keyboard extends PretendInput {

        private boolean cut;

        @Override
        @NonNull String all() throws IOException {
            StringBuilder text = new StringBuilder();
            Typed line;
            while (!this.cut && (line = PretendTerminal.this.read()) != null) {
                PretendTerminal.this.session.count();
                PretendTerminal.this.session.line(PretendInput.text(line.text()), false, "", 0, line.time(),
                    line.pieces());
                text.append(line.text()).append('\n');
                this.cut = text.length() > PretendTerminal.this.session.limits().uploadBytes();
            }
            return text.toString();
        }

        @Override
        boolean cut() {
            return this.cut;
        }

        @Override
        boolean sent() {
            return true;
        }
    }
}
