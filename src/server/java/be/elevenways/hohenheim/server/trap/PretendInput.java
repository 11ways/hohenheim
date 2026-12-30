package be.elevenways.hohenheim.server.trap;

import be.elevenways.zenit.sftp.server.SshChannel;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * What a pretend command reads: the text of the command before it, a file, or what the client sends.
 *
 * The pretend shell works on bytes held as characters 0 to 255, so a program sent through it is counted and hashed
 * exactly; {@link #bytes} and {@link #text} go between that and ordinary text.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
abstract class PretendInput {

    /** Nothing to read. */
    static final PretendInput NONE = of("");

    /** @return everything there is to read, as far as an upload is counted */
    abstract @NonNull String all() throws IOException;

    /** @return whether there was more than {@link #all} answered */
    boolean cut() {
        return false;
    }

    /** @return whether this is what the client sends, so a file made of it is an upload */
    boolean sent() {
        return false;
    }

    static @NonNull PretendInput of(@NonNull String text) {
        return new PretendInput() {
            @Override
            @NonNull String all() {
                return text;
            }
        };
    }

    static @NonNull PretendInput of(@NonNull SshChannel channel, int most) {
        return new Sent(channel, most);
    }

    static @NonNull String bytes(@NonNull String text) {
        return new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
    }

    static @NonNull String text(@NonNull String bytes) {
        return new String(raw(bytes), StandardCharsets.UTF_8);
    }

    static byte @NonNull [] raw(@NonNull String bytes) {
        return bytes.getBytes(StandardCharsets.ISO_8859_1);
    }

    /** What the client sends on a channel without a terminal. */
    static final class Sent extends PretendInput {

        private final SshChannel channel;
        private final int most;
        private boolean cut;

        private Sent(@NonNull SshChannel channel, int most) {
            this.channel = channel;
            this.most = most;
        }

        /** @return the channel itself, for a command that speaks a protocol of its own over it */
        @NonNull InputStream in() {
            return this.channel.in();
        }

        @NonNull OutputStream out() {
            return this.channel.out();
        }

        @Override
        @NonNull String all() throws IOException {
            byte[] read = this.channel.in().readNBytes(this.most + 1);
            this.cut = read.length > this.most;
            return new String(read, 0, Math.min(read.length, this.most), StandardCharsets.ISO_8859_1);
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
