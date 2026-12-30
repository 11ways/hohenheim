package be.elevenways.hohenheim.server.trap;

import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import be.elevenways.zenit.sftp.server.SshChannel;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;

/**
 * As much of the SFTP protocol, version 3, as a client needs to look around the pretend files and send some: every
 * file sent is counted, hashed and dropped.
 *
 * AIDEV-NOTE: written here, not over zenit-sftp's own SFTP service, because that one spools every upload to a disk;
 * the trap keeps none and may write nowhere but its spool.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class PretendSftp {

    private static final int VERSION = 3;
    private static final int LONGEST_PACKET = 256 * 1024;
    private static final int HANDLES = 32;

    private static final int INIT = 1;
    private static final int OPEN = 3;
    private static final int CLOSE = 4;
    private static final int READ = 5;
    private static final int WRITE = 6;
    private static final int LSTAT = 7;
    private static final int FSTAT = 8;
    private static final int SETSTAT = 9;
    private static final int FSETSTAT = 10;
    private static final int OPENDIR = 11;
    private static final int READDIR = 12;
    private static final int REMOVE = 13;
    private static final int MKDIR = 14;
    private static final int RMDIR = 15;
    private static final int REALPATH = 16;
    private static final int STAT = 17;

    private static final int ANSWER_VERSION = 2;
    private static final int ANSWER_STATUS = 101;
    private static final int ANSWER_HANDLE = 102;
    private static final int ANSWER_DATA = 103;
    private static final int ANSWER_NAMES = 104;
    private static final int ANSWER_ATTRIBUTES = 105;

    private static final int OK = 0;
    private static final int END_OF_FILE = 1;
    private static final int NO_SUCH_FILE = 2;
    private static final int FAILURE = 4;
    private static final int UNSUPPORTED = 8;

    private static final int OPEN_TO_WRITE = 2;
    private static final int HAS_SIZE_AND_MODE = 1 | 4;

    /** An open file or folder. */
    private static final class Handle {

        private final String path;
        private final boolean writes;
        private final MessageDigest digest = DigestAlgorithm.SHA_256.digest();
        private long bytes;
        private boolean inOrder = true;
        private boolean listed;

        Handle(@NonNull String path, boolean writes) {
            this.path = path;
            this.writes = writes;
        }
    }

    private final TrapSession session;
    private final DataInputStream in;
    private final DataOutputStream out;
    private final Map<String, Handle> handles = new HashMap<>();
    private int made;

    PretendSftp(@NonNull TrapSession session, @NonNull SshChannel channel) {
        this.session = session;
        this.in = new DataInputStream(channel.in());
        this.out = new DataOutputStream(channel.out());
    }

    int serve() throws IOException {
        try {
            while (true) {
                int length;
                try {
                    length = this.in.readInt();
                } catch (EOFException left) {
                    return 0;
                }
                if (length < 1 || length > LONGEST_PACKET) {
                    return 1;
                }
                byte[] packet = this.in.readNBytes(length);
                if (packet.length < length) {
                    return 0;
                }
                try {
                    this.answer(ByteBuffer.wrap(packet));
                } catch (BufferUnderflowException broken) {
                    return 1;
                }
            }
        } finally {
            // What was still being sent when the client left arrived all the same.
            for (Handle handle : this.handles.values()) {
                if (handle.writes) {
                    this.sent(handle, false);
                }
            }
        }
    }

    private void answer(@NonNull ByteBuffer packet) throws IOException {
        int type = packet.get();
        int id = packet.getInt();
        if (type == INIT) {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            new DataOutputStream(body).writeInt(VERSION);
            this.send(ANSWER_VERSION, body);
            return;
        }
        switch (type) {
            case REALPATH -> this.names(id, Map.of(this.path(packet), new PretendFiles.Node(null, 4096, true)));
            case STAT, LSTAT -> this.attributes(id, this.session.files().at(this.path(packet)));
            case FSTAT -> {
                Handle handle = this.handles.get(string(packet));
                this.attributes(id, handle == null ? null : handle.writes
                    ? new PretendFiles.Node("", handle.bytes, false) : this.session.files().at(handle.path));
            }
            case OPEN -> this.open(id, packet);
            case OPENDIR -> {
                String path = this.path(packet);
                PretendFiles.Node node = this.session.files().at(path);
                this.handle(id, node == null || !node.folder() ? null : new Handle(path, false));
            }
            case READDIR -> {
                Handle handle = this.handles.get(string(packet));
                if (handle == null || handle.listed) {
                    this.status(id, handle == null ? FAILURE : END_OF_FILE);
                } else {
                    handle.listed = true;
                    this.names(id, this.session.files().in(handle.path));
                }
            }
            case READ -> this.read(id, packet);
            case WRITE -> this.write(id, packet);
            case CLOSE -> {
                Handle handle = this.handles.remove(string(packet));
                if (handle != null && handle.writes) {
                    this.sent(handle, handle.inOrder);
                }
                this.status(id, handle == null ? FAILURE : OK);
            }
            case MKDIR -> {
                this.session.count();
                this.session.files().folder(this.path(packet));
                this.status(id, OK);
            }
            case REMOVE, RMDIR -> {
                this.session.count();
                this.session.files().remove(this.path(packet));
                this.status(id, OK);
            }
            case SETSTAT -> {
                this.session.files().runnable(this.path(packet));
                this.status(id, OK);
            }
            case FSETSTAT -> this.status(id, OK);
            default -> this.status(id, UNSUPPORTED);
        }
    }

    private void open(int id, @NonNull ByteBuffer packet) throws IOException {
        this.session.count();
        String path = this.path(packet);
        boolean writes = (packet.getInt() & OPEN_TO_WRITE) != 0;
        PretendFiles.Node node = this.session.files().at(path);
        boolean opens = writes ? (node == null || !node.folder()) && this.session.files().canHold(path)
            : node != null && !node.folder();
        this.handle(id, opens ? new Handle(path, writes) : null);
    }

    private void read(int id, @NonNull ByteBuffer packet) throws IOException {
        Handle handle = this.handles.get(string(packet));
        long offset = packet.getLong();
        int length = Math.min(packet.getInt(), 32 * 1024);
        PretendFiles.Node node = handle == null ? null : this.session.files().at(handle.path);
        String content = node == null || node.folder() ? "" : node.content();
        if (offset < 0 || offset >= content.length() || length <= 0) {
            this.status(id, handle == null ? FAILURE : END_OF_FILE);
            return;
        }
        int from = (int) offset;
        byte[] data = PretendInput.raw(content.substring(from, Math.min(content.length(), from + length)));
        ByteArrayOutputStream body = body(id);
        DataOutputStream to = new DataOutputStream(body);
        to.writeInt(data.length);
        to.write(data);
        this.send(ANSWER_DATA, body);
    }

    private void write(int id, @NonNull ByteBuffer packet) throws IOException {
        Handle handle = this.handles.get(string(packet));
        long offset = packet.getLong();
        byte[] data = bytes(packet);
        if (handle == null || !handle.writes) {
            this.status(id, FAILURE);
            return;
        }
        handle.inOrder &= offset == handle.bytes;
        int room = (int) Math.min(data.length, this.session.limits().uploadBytes() - handle.bytes);
        handle.digest.update(data, 0, room);
        handle.bytes += room;
        if (room < data.length) {
            handle.inOrder = false;
            throw new SessionOver(TrapEvent.End.UPLOAD_SIZE);
        }
        this.status(id, OK);
    }

    /** Keeps what is known of a file that was sent, and shows it to the session with its size. */
    private void sent(@NonNull Handle handle, boolean whole) throws IOException {
        this.session.upload(TrapEvent.Way.SFTP, PretendInput.text(handle.path), handle.bytes, handle.digest.digest(),
            whole);
        this.session.files().write(handle.path, "", handle.bytes);
    }

    private @NonNull String path(@NonNull ByteBuffer packet) {
        return this.session.files().resolve(this.session.files().home(), string(packet));
    }

    /** @return the next string, its bytes as characters */
    private static @NonNull String string(@NonNull ByteBuffer packet) {
        return new String(bytes(packet), StandardCharsets.ISO_8859_1);
    }

    private static byte @NonNull [] bytes(@NonNull ByteBuffer packet) {
        int length = packet.getInt();
        if (length < 0 || length > packet.remaining()) {
            throw new BufferUnderflowException();
        }
        byte[] bytes = new byte[length];
        packet.get(bytes);
        return bytes;
    }

    private void handle(int id, @Nullable Handle handle) throws IOException {
        if (handle == null || this.handles.size() >= HANDLES) {
            this.status(id, handle == null ? NO_SUCH_FILE : FAILURE);
            return;
        }
        String name = "h" + ++this.made;
        this.handles.put(name, handle);
        ByteArrayOutputStream body = body(id);
        string(new DataOutputStream(body), name);
        this.send(ANSWER_HANDLE, body);
    }

    private void status(int id, int status) throws IOException {
        ByteArrayOutputStream body = body(id);
        DataOutputStream to = new DataOutputStream(body);
        to.writeInt(status);
        string(to, switch (status) {
            case OK -> "Success";
            case END_OF_FILE -> "End of file";
            case NO_SUCH_FILE -> "No such file";
            case UNSUPPORTED -> "Operation unsupported";
            default -> "Failure";
        });
        string(to, "");
        this.send(ANSWER_STATUS, body);
    }

    private void attributes(int id, PretendFiles.@Nullable Node node) throws IOException {
        if (node == null) {
            this.status(id, NO_SUCH_FILE);
            return;
        }
        ByteArrayOutputStream body = body(id);
        attributes(new DataOutputStream(body), node);
        this.send(ANSWER_ATTRIBUTES, body);
    }

    private void names(int id, @NonNull Map<String, PretendFiles.Node> names) throws IOException {
        ByteArrayOutputStream body = body(id);
        DataOutputStream to = new DataOutputStream(body);
        to.writeInt(names.size());
        for (Map.Entry<String, PretendFiles.Node> entry : names.entrySet()) {
            string(to, entry.getKey());
            string(to, (entry.getValue().folder() ? "drwxr-xr-x" : "-rw-r--r--") + "    1 root     root     "
                + entry.getValue().size() + " Nov 22  2024 " + entry.getKey());
            attributes(to, entry.getValue());
        }
        this.send(ANSWER_NAMES, body);
    }

    private static void attributes(@NonNull DataOutputStream to, PretendFiles.@NonNull Node node) throws IOException {
        to.writeInt(HAS_SIZE_AND_MODE);
        to.writeLong(node.size());
        to.writeInt(node.folder() ? 0040755 : node.runs() ? 0100755 : 0100644);
    }

    private static @NonNull ByteArrayOutputStream body(int id) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        new DataOutputStream(body).writeInt(id);
        return body;
    }

    private static void string(@NonNull DataOutputStream to, @NonNull String bytes) throws IOException {
        to.writeInt(bytes.length());
        to.write(PretendInput.raw(bytes));
    }

    private void send(int type, @NonNull ByteArrayOutputStream body) throws IOException {
        this.out.writeInt(body.size() + 1);
        this.out.writeByte(type);
        body.writeTo(this.out);
        this.out.flush();
    }
}
