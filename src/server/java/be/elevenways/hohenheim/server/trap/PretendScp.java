package be.elevenways.hohenheim.server.trap;

import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * The receiving end of an old {@code scp}: every file sent is counted, hashed and dropped.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class PretendScp {

    private static final int LONGEST_WORD = 4096;

    private final TrapSession session;
    private final InputStream in;
    private final OutputStream out;

    PretendScp(@NonNull TrapSession session, PretendInput.@NonNull Sent channel) {
        this.session = session;
        this.in = channel.in();
        this.out = channel.out();
    }

    int receive() throws IOException {
        this.taken();
        while (true) {
            int kind = this.in.read();
            if (kind < 0) {
                return 0;
            }
            String word = this.word();
            // A folder begins or ends, or a time: nothing to take.
            this.session.count();
            if (kind != 'C') {
                this.taken();
                continue;
            }
            // C0644 <size> <name>
            String[] parts = word.split(" ", 3);
            long size;
            try {
                size = Long.parseLong(parts.length == 3 ? parts[1] : "");
            } catch (NumberFormatException none) {
                return 1;
            }
            if (size < 0) {
                return 1;
            }
            this.taken();
            this.file(parts[2], size);
            this.in.read();
            this.taken();
        }
    }

    private void file(@NonNull String name, long size) throws IOException {
        MessageDigest digest = DigestAlgorithm.SHA_256.digest();
        long most = Math.min(size, this.session.limits().uploadBytes());
        byte[] buffer = new byte[8192];
        long got = 0;
        while (got < most) {
            int read = this.in.read(buffer, 0, (int) Math.min(buffer.length, most - got));
            if (read < 0) {
                break;
            }
            digest.update(buffer, 0, read);
            got += read;
        }
        this.session.upload(TrapEvent.Way.SCP, name, got, digest.digest(), got == size);
        if (size > most) {
            throw new SessionOver(TrapEvent.End.UPLOAD_SIZE);
        }
    }

    private void taken() throws IOException {
        this.out.write(0);
        this.out.flush();
    }

    private @NonNull String word() throws IOException {
        byte[] word = new byte[LONGEST_WORD];
        int length = 0;
        int next;
        while ((next = this.in.read()) >= 0 && next != '\n') {
            if (length == LONGEST_WORD) {
                throw new SessionOver(TrapEvent.End.LINE_LENGTH);
            }
            word[length++] = (byte) next;
        }
        return new String(word, 0, length, StandardCharsets.UTF_8);
    }
}
