package be.elevenways.hohenheim.server.sandbox;

import be.elevenways.hohenheim.server.docker.DockerClient;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * One sandbox command's output as the app is given it: text up to the installation's output limit, standard output
 * and error apart, every byte past the limit counted and dropped.
 *
 * AIDEV-NOTE: the limit is on both streams together and it is the whole of what the heap holds: kept text, or for a
 * streamed answer nothing at all beyond the piece being sent. Text is decoded as UTF-8 across frame borders (a
 * character split between two frames is whole in the piece after), and bytes that are no UTF-8 read as U+FFFD.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class CommandOutput implements DockerClient.ExecFrames {

    /** Takes each piece of text as it is decoded, for an answer streamed while the command runs. */
    @FunctionalInterface
    public interface Pieces {

        void accept(boolean stderr, @NonNull String text) throws IOException;
    }

    private final long limit;
    private final @Nullable Pieces pieces;
    private final Stream stdout = new Stream();
    private final Stream stderr = new Stream();
    private long given;
    private boolean truncated;

    /**
     * @param limit  the most bytes of both streams together the app is given
     * @param pieces where each decoded piece goes as it arrives; null keeps the text for {@link #stdout()} and
     *               {@link #stderr()}
     */
    public CommandOutput(long limit, @Nullable Pieces pieces) {
        this.limit = limit;
        this.pieces = pieces;
    }

    @Override
    public void accept(boolean fromStderr, byte @NonNull [] data) throws IOException {
        Stream stream = fromStderr ? this.stderr : this.stdout;
        stream.bytes += data.length;
        long room = Math.max(0, this.limit - this.given);
        int taken = (int) Math.min(room, data.length);
        if (taken < data.length) {
            this.truncated = true;
        }
        if (taken == 0) {
            return;
        }
        this.given += taken;
        String text = stream.decode(data, taken, false);
        this.hand(fromStderr, stream, text);
    }

    /** Decodes what each stream still holds of a split character; called once, after the command ended. */
    public void finish() throws IOException {
        this.hand(false, this.stdout, this.stdout.decode(new byte[0], 0, true));
        this.hand(true, this.stderr, this.stderr.decode(new byte[0], 0, true));
    }

    private void hand(boolean fromStderr, @NonNull Stream stream, @NonNull String text) throws IOException {
        if (text.isEmpty()) {
            return;
        }
        if (this.pieces != null) {
            this.pieces.accept(fromStderr, text);
        } else {
            stream.kept.append(text);
        }
    }

    /** @return the standard output kept; empty for a streamed answer */
    public @NonNull String stdout() {
        return this.stdout.kept.toString();
    }

    /** @return the standard error kept; empty for a streamed answer */
    public @NonNull String stderr() {
        return this.stderr.kept.toString();
    }

    /** @return every byte the command wrote to its standard output, given or not */
    public long stdoutBytes() {
        return this.stdout.bytes;
    }

    /** @return every byte the command wrote to its standard error, given or not */
    public long stderrBytes() {
        return this.stderr.bytes;
    }

    /** @return whether output past the limit was dropped */
    public boolean truncated() {
        return this.truncated;
    }

    /** One stream's decoder, the bytes of a character it still waits the rest of, and its count. */
    private static final class Stream {

        private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE);
        private final StringBuilder kept = new StringBuilder();
        private byte[] pending = new byte[0];
        private long bytes;

        private @NonNull String decode(byte @NonNull [] data, int length, boolean last) {
            ByteBuffer in = ByteBuffer.allocate(this.pending.length + length);
            in.put(this.pending).put(data, 0, length).flip();
            CharBuffer out = CharBuffer.allocate(in.remaining() + 2);
            this.decoder.decode(in, out, last);
            if (last) {
                this.decoder.flush(out);
            }
            this.pending = new byte[in.remaining()];
            in.get(this.pending);
            return out.flip().toString();
        }
    }
}
