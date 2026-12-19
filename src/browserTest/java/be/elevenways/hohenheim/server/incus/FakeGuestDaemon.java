package be.elevenways.hohenheim.server.incus;

import be.elevenways.hohenheim.server.util.Http11;
import be.elevenways.hohenheim.server.util.Json;
import org.apache.sshd.common.util.buffer.Buffer;
import org.apache.sshd.common.util.buffer.ByteArrayBuffer;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.apache.sshd.sftp.common.SftpConstants.SSH_FILEXFER_ATTR_ACMODTIME;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FILEXFER_ATTR_PERMISSIONS;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FILEXFER_ATTR_SIZE;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FILEXFER_ATTR_UIDGID;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXF_WRITE;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_ATTRS;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_CLOSE;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_DATA;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_EXTENDED;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_EXTENDED_REPLY;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_FSETSTAT;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_HANDLE;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_INIT;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_LSTAT;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_NAME;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_OPEN;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_OPENDIR;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_READ;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_READDIR;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_STATUS;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_VERSION;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_WRITE;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FX_FAILURE;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FX_OK;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FX_OP_UNSUPPORTED;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FX_PERMISSION_DENIED;
import static org.apache.sshd.sftp.common.SftpConstants.S_IFDIR;
import static org.apache.sshd.sftp.common.SftpConstants.S_IFREG;

/**
 * An Incus daemon holding one guest the way the shell and file lanes reach it: the guest's state, an interactive
 * exec whose operation runs until it is failed or cancelled (its terminal and control websockets in memory), and the
 * guest's sftp endpoint, whose "/" is a folder that never ends, "/locked" one the server refuses to list (and to
 * close), every file one whose READ answers no bytes, and whose writes, renames over and free room are held in
 * memory ({@link #files}, {@link #ROOM_BYTES}); its room question can be left unanswered ({@link #roomSilent}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class FakeGuestDaemon implements IncusTransport {

    /** The folder whose listing never ends: every READDIR answers this many more files. */
    public static final String ENDLESS = "/";

    /** The folder the server refuses to list, and refuses to close. */
    public static final String LOCKED = "/locked";

    /** How many files one READDIR answer of {@link #ENDLESS} holds. */
    public static final int BATCH = 100;

    /** The fragment size a statvfs@openssh.com answer names. */
    private static final long FRAGMENT = 4_096;

    /** The bytes free a statvfs@openssh.com answer names: f_bavail fragments of {@link #FRAGMENT}. */
    public static final long ROOM_BYTES = 1_000 * FRAGMENT;

    /** Whether a statvfs@openssh.com question goes unanswered, as a guest whose filesystem hangs leaves it. */
    public volatile boolean roomSilent;

    /** Every file written over sftp, by path, as it stands. */
    public final Map<String, byte[]> files = new ConcurrentHashMap<>();

    /** What {@code GET /1.0/instances/<name>/state} answers. */
    public volatile String instanceStatus = "Running";

    /** Every REST request and upgrade, as {@code METHOD path}. */
    public final List<String> requests = new CopyOnWriteArrayList<>();

    /** The sftp requests answered, by packet type. */
    public final Map<Integer, AtomicInteger> sftpRequests = new ConcurrentHashMap<>();

    private final Map<String, Operation> operations = new ConcurrentHashMap<>();
    private final AtomicInteger started = new AtomicInteger();

    /** One interactive exec: its secrets, its state and its terminal's messages. */
    private static final class Operation {
        final String id;
        final String data;
        final String control;
        final BlockingQueue<byte[]> terminal = new LinkedBlockingQueue<>();
        volatile int statusCode = 103;
        volatile String err = "";

        Operation(String id) {
            this.id = id;
            this.data = "data-" + id;
            this.control = "control-" + id;
        }
    }

    /** The terminal socket's closing, queued behind what it carried. */
    private static final byte[] CLOSED = new byte[0];

    /** @return how many sftp requests of {@code type} were answered */
    public int sftpRequests(int type) {
        AtomicInteger count = this.sftpRequests.get(type);
        return count == null ? 0 : count.get();
    }

    /** @return the path of the newest exec operation */
    public @NonNull String newestOperation() {
        return "/1.0/operations/op-exec-" + this.started.get();
    }

    /** Fails an exec operation with the daemon's {@code err} and closes its terminal socket, as Incus does. */
    public void fail(@NonNull String operationPath, @NonNull String err) {
        Operation operation = this.operations.get(operationPath);
        operation.err = err;
        operation.statusCode = 400;
        operation.terminal.add(CLOSED);
    }

    @Override
    public Http11.@NonNull Raw exchange(@NonNull String method, @NonNull String pathAndQuery,
                                        @Nullable String jsonBody, long timeoutMs) throws IOException {
        this.requests.add(method + " " + pathAndQuery);
        if ("GET".equals(method) && pathAndQuery.matches("/1\\.0/instances/[^/]+/state")) {
            return sync(Map.of("status", this.instanceStatus));
        }
        if ("GET".equals(method) && pathAndQuery.matches("/1\\.0/instances/[^/?]+")) {
            return sync(Map.of("name", pathAndQuery.substring("/1.0/instances/".length()), "config", Map.of(),
                "devices", Map.of()));
        }
        if ("POST".equals(method) && pathAndQuery.matches("/1\\.0/instances/[^/]+/exec")) {
            Operation operation = new Operation("op-exec-" + this.started.incrementAndGet());
            this.operations.put("/1.0/operations/" + operation.id, operation);
            return envelope(202, Map.of("type", "async", "operation", "/1.0/operations/" + operation.id,
                "metadata", Map.of("id", operation.id, "metadata", Map.of("fds", Map.of(
                    IncusClient.OperationSocket.DATA, operation.data,
                    IncusClient.OperationSocket.CONTROL, operation.control)))));
        }
        Operation operation = this.operations.get(pathAndQuery);
        if (operation != null && "GET".equals(method)) {
            return sync(Map.of("id", operation.id, "status_code", operation.statusCode, "err", operation.err,
                "metadata", Map.of()));
        }
        if (operation != null && "DELETE".equals(method)) {
            if (operation.statusCode != 103) {
                return error(400, "Only running operations can be cancelled");
            }
            operation.statusCode = 401;
            operation.terminal.add(CLOSED);
            return sync(Map.of());
        }
        throw new IOException("not exercised: " + method + " " + pathAndQuery);
    }

    @Override
    public @NonNull IncusWebSocket openWebSocket(@NonNull String pathAndQuery, long connectTimeoutMs)
            throws IOException {
        this.requests.add("WEBSOCKET " + pathAndQuery);
        int query = pathAndQuery.indexOf("/websocket?secret=");
        Operation operation = query < 0 ? null : this.operations.get(pathAndQuery.substring(0, query));
        if (operation == null) {
            throw new IOException("Incus API error 404: Operation not found");
        }
        String secret = pathAndQuery.substring(query + "/websocket?secret=".length());
        if (secret.equals(operation.control)) {
            return socket(new LinkedBlockingQueue<>());
        }
        if (secret.equals(operation.data)) {
            return socket(operation.terminal);
        }
        throw new IOException("Incus API error 403: bad secret");
    }

    /** A socket whose receive hands out {@code inbound} until its closing; what is sent goes nowhere. */
    private static @NonNull IncusWebSocket socket(@NonNull BlockingQueue<byte[]> inbound) {
        return new IncusWebSocket() {
            private volatile boolean closed;

            @Override
            public byte @Nullable [] receive() throws IOException {
                if (this.closed) {
                    return null;
                }
                try {
                    byte[] message = inbound.take();
                    return message == CLOSED ? null : message;
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted", interrupted);
                }
            }

            @Override
            public void send(byte @NonNull [] data) throws IOException {
                if (this.closed) {
                    throw new IOException("the socket is closed");
                }
            }

            @Override
            public void close() {
                this.closed = true;
                inbound.add(CLOSED);
            }
        };
    }

    @Override
    public @NonNull Upgrade openUpgraded(@NonNull String pathAndQuery, @NonNull String protocol,
                                         long connectTimeoutMs) {
        this.requests.add("UPGRADE " + pathAndQuery);
        return new Upgrade(new Sftp(), null);
    }

    /** One sftp session, answered in memory as each request is flushed. */
    private final class Sftp implements RawStream {

        private final Deque<Byte> answers = new ArrayDeque<>();
        private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
        private final AtomicInteger listed = new AtomicInteger();
        private volatile boolean closed;

        private final InputStream in = new InputStream() {
            @Override
            public int read() throws IOException {
                synchronized (Sftp.this) {
                    try {
                        while (!Sftp.this.closed && Sftp.this.answers.isEmpty()) {
                            Sftp.this.wait();
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted", interrupted);
                    }
                    Byte next = Sftp.this.closed ? null : Sftp.this.answers.poll();
                    return next == null ? -1 : next & 0xff;
                }
            }
        };

        private final OutputStream out = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                if (Sftp.this.closed) {
                    throw new IOException("the sftp stream is closed");
                }
                Sftp.this.pending.write(b);
            }

            @Override
            public void write(byte @NonNull [] bytes, int offset, int length) throws IOException {
                if (Sftp.this.closed) {
                    throw new IOException("the sftp stream is closed");
                }
                Sftp.this.pending.write(bytes, offset, length);
            }

            @Override
            public void flush() {
                Sftp.this.answerPending();
            }
        };

        @Override
        public @NonNull InputStream in() {
            return this.in;
        }

        @Override
        public @NonNull OutputStream out() {
            return this.out;
        }

        @Override
        public synchronized void close() {
            this.closed = true;
            this.notifyAll();
        }

        private synchronized void answerPending() {
            ByteArrayBuffer request = new ByteArrayBuffer(this.pending.toByteArray());
            this.pending.reset();
            while (request.available() >= 4) {
                int length = request.getInt();
                int end = request.rpos() + length;
                int type = request.getUByte();
                FakeGuestDaemon.this.sftpRequests.computeIfAbsent(type, key -> new AtomicInteger()).incrementAndGet();
                ByteArrayBuffer answer = type == SSH_FXP_INIT ? version() : this.answer(type, request);
                request.rpos(end);
                if (answer == null) {
                    continue;
                }
                byte[] bytes = answer.array();
                int size = answer.wpos() - 4;
                bytes[0] = (byte) (size >>> 24);
                bytes[1] = (byte) (size >>> 16);
                bytes[2] = (byte) (size >>> 8);
                bytes[3] = (byte) size;
                for (int i = 0; i < answer.wpos(); i++) {
                    this.answers.add(bytes[i]);
                }
            }
            this.notifyAll();
        }

        /** @return the answer to one request, null for one left unanswered */
        private @Nullable ByteArrayBuffer answer(int type, @NonNull Buffer request) {
            int id = request.getInt();
            return switch (type) {
                case SSH_FXP_LSTAT -> {
                    byte[] file = FakeGuestDaemon.this.files.get(request.getString());
                    ByteArrayBuffer attrs = packet(SSH_FXP_ATTRS, id);
                    if (file == null) {
                        putAttributes(attrs, S_IFDIR | 0755, 0);
                    } else {
                        putAttributes(attrs, S_IFREG | 0644, file.length);
                    }
                    yield attrs;
                }
                case SSH_FXP_OPENDIR, SSH_FXP_OPEN -> {
                    String path = request.getString();
                    if (type == SSH_FXP_OPEN && (request.getInt() & SSH_FXF_WRITE) != 0) {
                        FakeGuestDaemon.this.files.put(path, new byte[0]);
                    }
                    ByteArrayBuffer handle = packet(SSH_FXP_HANDLE, id);
                    handle.putString((type == SSH_FXP_OPENDIR ? "dir:" : "file:") + path);
                    yield handle;
                }
                case SSH_FXP_WRITE -> {
                    String path = request.getString().substring("file:".length());
                    long offset = request.getLong();
                    byte[] data = request.getBytes();
                    FakeGuestDaemon.this.files.compute(path, (key, held) -> {
                        byte[] grown = Arrays.copyOf(held, (int) Math.max(held.length, offset + data.length));
                        System.arraycopy(data, 0, grown, (int) offset, data.length);
                        return grown;
                    });
                    yield status(id, SSH_FX_OK, "");
                }
                case SSH_FXP_FSETSTAT -> status(id, SSH_FX_OK, "");
                case SSH_FXP_EXTENDED -> this.extended(id, request);
                case SSH_FXP_READDIR -> {
                    String handle = request.getString();
                    if (handle.equals("dir:" + LOCKED)) {
                        yield status(id, SSH_FX_PERMISSION_DENIED, "permission denied");
                    }
                    ByteArrayBuffer names = packet(SSH_FXP_NAME, id);
                    names.putInt(BATCH);
                    for (int i = 0; i < BATCH; i++) {
                        String name = "file-" + this.listed.incrementAndGet();
                        names.putString(name);
                        names.putString(name);
                        putAttributes(names, S_IFREG | 0644, 0);
                    }
                    yield names;
                }
                case SSH_FXP_READ -> {
                    ByteArrayBuffer data = packet(SSH_FXP_DATA, id);
                    data.putBytes(new byte[0]);
                    yield data;
                }
                case SSH_FXP_CLOSE -> request.getString().equals("dir:" + LOCKED)
                    ? status(id, SSH_FX_FAILURE, "the handle would not close")
                    : status(id, SSH_FX_OK, "");
                default -> status(id, SSH_FX_OP_UNSUPPORTED, "not exercised");
            };
        }

        /** @return the answer to an extension request: the room question and the rename over, held in memory */
        private @Nullable ByteArrayBuffer extended(int id, @NonNull Buffer request) {
            String name = request.getString();
            if ("statvfs@openssh.com".equals(name)) {
                if (FakeGuestDaemon.this.roomSilent) {
                    return null;
                }
                ByteArrayBuffer room = packet(SSH_FXP_EXTENDED_REPLY, id);
                long fragments = ROOM_BYTES / FRAGMENT;
                for (long figure : new long[] {FRAGMENT, FRAGMENT, 10 * fragments, fragments, fragments, 0, 0, 0, 0,
                    0, 255}) {
                    room.putLong(figure);
                }
                return room;
            }
            if ("posix-rename@openssh.com".equals(name)) {
                String from = request.getString();
                String to = request.getString();
                byte[] moved = FakeGuestDaemon.this.files.remove(from);
                if (moved == null) {
                    return status(id, SSH_FX_FAILURE, "no such file");
                }
                FakeGuestDaemon.this.files.put(to, moved);
                return status(id, SSH_FX_OK, "");
            }
            return status(id, SSH_FX_OP_UNSUPPORTED, "not exercised");
        }
    }

    private static @NonNull ByteArrayBuffer version() {
        ByteArrayBuffer version = new ByteArrayBuffer();
        version.putInt(0);
        version.putByte((byte) SSH_FXP_VERSION);
        version.putInt(3);
        return version;
    }

    private static @NonNull ByteArrayBuffer packet(int type, int id) {
        ByteArrayBuffer packet = new ByteArrayBuffer();
        packet.putInt(0);
        packet.putByte((byte) type);
        packet.putInt(id);
        return packet;
    }

    private static @NonNull ByteArrayBuffer status(int id, int code, @NonNull String words) {
        ByteArrayBuffer status = packet(SSH_FXP_STATUS, id);
        status.putInt(code);
        status.putString(words);
        status.putString("");
        return status;
    }

    private static void putAttributes(@NonNull Buffer packet, int mode, long size) {
        packet.putInt(SSH_FILEXFER_ATTR_SIZE | SSH_FILEXFER_ATTR_UIDGID | SSH_FILEXFER_ATTR_PERMISSIONS
            | SSH_FILEXFER_ATTR_ACMODTIME);
        packet.putLong(size);
        packet.putInt(1000);
        packet.putInt(1000);
        packet.putInt(mode);
        packet.putUInt(1_700_000_000L);
        packet.putUInt(1_700_000_000L);
    }

    private static Http11.@NonNull Raw sync(@NonNull Object metadata) {
        return envelope(200, Map.of("type", "sync", "metadata", metadata));
    }

    private static Http11.@NonNull Raw error(int status, @NonNull String message) {
        return envelope(status, Map.of("type", "error", "error_code", status, "error", message));
    }

    private static Http11.@NonNull Raw envelope(int status, @NonNull Map<String, Object> body) {
        return new Http11.Raw(status, Map.of(), Json.stringify(body).getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public Http11.@NonNull Raw exchangeUpload(@NonNull String method, @NonNull String pathAndQuery,
                                              @NonNull Path bodyFile, @NonNull String contentType,
                                              @Nullable Map<String, String> extraHeaders, long timeoutMs)
            throws IOException {
        throw new IOException("not exercised");
    }

    @Override
    public Http11.@NonNull Raw exchangeDownload(@NonNull String method, @NonNull String pathAndQuery,
                                                @NonNull Path destination, long maxBytes, long timeoutMs)
            throws IOException {
        throw new IOException("not exercised");
    }

    @Override
    public @NonNull String describe() {
        return "fake-guest-daemon";
    }
}
