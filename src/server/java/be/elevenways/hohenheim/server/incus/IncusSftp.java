package be.elevenways.hohenheim.server.incus;

import be.elevenways.hohenheim.server.util.Watchdog;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.server.io.FilesystemNodeKind;
import org.apache.sshd.common.util.buffer.Buffer;
import org.apache.sshd.common.util.buffer.ByteArrayBuffer;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.apache.sshd.sftp.common.SftpConstants.SSH_FILEXFER_ATTR_ACMODTIME;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FILEXFER_ATTR_EXTENDED;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FILEXFER_ATTR_PERMISSIONS;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FILEXFER_ATTR_SIZE;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FILEXFER_ATTR_UIDGID;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXF_CREAT;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXF_READ;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXF_TRUNC;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXF_WRITE;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_ATTRS;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_CLOSE;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_DATA;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_FSETSTAT;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_EXTENDED;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_EXTENDED_REPLY;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_HANDLE;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_INIT;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_LSTAT;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_MKDIR;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_NAME;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_OPEN;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_OPENDIR;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_READ;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_READDIR;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_READLINK;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_REMOVE;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_RENAME;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_SETSTAT;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_RMDIR;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_STATUS;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_SYMLINK;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_VERSION;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_WRITE;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FX_EOF;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FX_NO_SUCH_FILE;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FX_OK;
import static org.apache.sshd.sftp.common.SftpConstants.S_IFDIR;
import static org.apache.sshd.sftp.common.SftpConstants.S_IFLNK;
import static org.apache.sshd.sftp.common.SftpConstants.S_IFMT;
import static org.apache.sshd.sftp.common.SftpConstants.S_IFREG;

/**
 * One SFTP (version 3) session onto an Incus instance's own filesystem, over the connection
 * {@link IncusClient#openSftp} switched: the protocol Incus itself moves an instance's files with, on a running or
 * stopped container and through a virtual machine's agent.
 *
 * AIDEV-NOTE: a client of exactly the requests the file manager needs, one at a time; the wire vocabulary (packet
 * types, flags, status codes, mode bits) is Apache MINA's {@code SftpConstants}, never a copy. Incus's server is
 * pkg/sftp, whose RENAME overwrites and whose MKDIR ignores attributes: the caller checks a destination is free, and
 * owner and mode are set by a SETSTAT after the create (FSETSTAT on the open handle for a file, so no link swapped in
 * between redirects it).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class IncusSftp implements AutoCloseable {

    /** The one protocol version this client speaks. */
    private static final int VERSION = 3;

    /** The most one READ asks and one WRITE carries: pkg/sftp's own largest transfer packet. */
    static final int CHUNK = 32 * 1024;

    /** The largest answer read into memory; a READ answer is one {@link #CHUNK} plus its framing. */
    private static final int MAX_PACKET = 256 * 1024;

    /** How long one request may wait for its answer before the session is closed under it. */
    private static final long REQUEST_TIMEOUT_MS = 60_000;

    /** How long a room question may take, its session's opening included: an unread room never holds a write long. */
    private static final long ROOM_TIMEOUT_MS = 10_000;

    private final IncusTransport.@NonNull RawStream stream;
    private final @NonNull DataInputStream in;
    private final @NonNull OutputStream out;
    private final @NonNull String instance;
    private final long requestTimeoutMs;
    /** The bound the whole session ends by, null for none beyond each request's own. */
    private final Now.@Nullable Deadline within;
    private int nextId = 1;

    /**
     * One entry's attributes as the server answered them.
     *
     * @param mode     the whole {@code st_mode}, type bits included; 0 when the server named none
     * @param modified epoch seconds, 0 when the server named none
     */
    public record Attributes(long size, @Nullable Integer uid, @Nullable Integer gid, int mode, long modified) {

        /** @return what the mode's type bits say the entry is */
        public @NonNull FilesystemNodeKind kind() {
            return switch (this.mode & S_IFMT) {
                case S_IFREG -> FilesystemNodeKind.FILE;
                case S_IFDIR -> FilesystemNodeKind.DIRECTORY;
                case S_IFLNK -> FilesystemNodeKind.SYMLINK;
                default -> FilesystemNodeKind.OTHER;
            };
        }
    }

    /** One child of a listed directory. */
    public record Named(@NonNull String name, @NonNull Attributes attributes) {}

    /** What a create or a SETSTAT sets: each part only when given. */
    public record Change(@Nullable Integer uid, @Nullable Integer gid, @Nullable Integer permissions,
                         @Nullable Long modified) {

        /** @return a change of owner and permission bits */
        public static @NonNull Change owned(int uid, int gid, int permissions) {
            return new Change(uid, gid, permissions, null);
        }
    }

    /**
     * The server's refusal of one request, with its status code and its own words.
     *
     * AIDEV-NOTE: the words are the kernel's as pkg/sftp passes them on ({@code no space left on device}), which is
     * what {@code FileFailure} tells a full guest by.
     */
    public static final class Refused extends IOException {

        private final int status;

        Refused(int status, @NonNull String message) {
            super(message);
            this.status = status;
        }

        public int status() {
            return this.status;
        }
    }

    private IncusSftp(IncusTransport.@NonNull RawStream stream, @NonNull String instance, long requestTimeoutMs,
                      Now.@Nullable Deadline within) {
        this.stream = stream;
        this.in = new DataInputStream(stream.in());
        this.out = stream.out();
        this.instance = instance;
        this.requestTimeoutMs = requestTimeoutMs;
        this.within = within;
    }

    /**
     * Opens and initialises one session.
     *
     * @throws IncusClient.ApiException carrying the daemon's refusal of the switch
     */
    public static @NonNull IncusSftp open(@NonNull IncusClient incus, @NonNull String instance) throws IOException {
        return open(incus, instance, REQUEST_TIMEOUT_MS);
    }

    /**
     * {@link #open(IncusClient, String)} whose switch, requests, and READs answering no bytes end at the given bound.
     */
    public static @NonNull IncusSftp open(@NonNull IncusClient incus, @NonNull String instance, long requestTimeoutMs)
            throws IOException {
        return open(incus, instance, requestTimeoutMs, null);
    }

    /**
     * {@link #open(IncusClient, String)} ending by {@code within}: its switch, its INIT and every later request each
     * wait at most what is left of it when they start, so the whole session ends by it.
     */
    public static @NonNull IncusSftp open(@NonNull IncusClient incus, @NonNull String instance,
                                          Now.@NonNull Deadline within) throws IOException {
        return open(incus, instance, REQUEST_TIMEOUT_MS, within);
    }

    private static @NonNull IncusSftp open(@NonNull IncusClient incus, @NonNull String instance,
                                           long requestTimeoutMs, Now.@Nullable Deadline within) throws IOException {
        long switchMs = Math.min(requestTimeoutMs, IncusClient.DEFAULT_TIMEOUT_MS);
        if (within != null) {
            switchMs = Math.min(switchMs, within.callBudget().toMillis());
        }
        IncusSftp session = new IncusSftp(incus.openSftp(instance, switchMs), instance, requestTimeoutMs, within);
        try {
            session.init();
        } catch (IOException | RuntimeException failed) {
            session.close();
            throw failed;
        }
        return session;
    }

    /** @return how long a request starting now may wait: its own bound, or what is left of the session's */
    private long waitMs() {
        return this.within == null ? this.requestTimeoutMs
            : Math.min(this.requestTimeoutMs, this.within.callBudget().toMillis());
    }

    private void init() throws IOException {
        ByteArrayBuffer init = new ByteArrayBuffer();
        init.putInt(0);
        init.putByte((byte) SSH_FXP_INIT);
        init.putInt(VERSION);
        Buffer answer = this.exchange(init, null);
        int type = answer.getUByte();
        if (type != SSH_FXP_VERSION) {
            throw new IOException("The sftp server of '" + this.instance + "' answered INIT with packet " + type);
        }
        int version = answer.getInt();
        if (version < VERSION) {
            throw new IOException("The sftp server of '" + this.instance + "' speaks version " + version);
        }
    }

    /**
     * lstat one path.
     *
     * @throws FileNotFoundException when nothing is there
     */
    public @NonNull Attributes lstat(@NonNull String path) throws IOException {
        Buffer answer = this.request(SSH_FXP_LSTAT, request -> request.putString(path), path);
        return attributesOf(expect(answer, SSH_FXP_ATTRS, path));
    }

    /**
     * The immediate children of a directory, {@code .} and {@code ..} left out.
     *
     * @param maxEntries more children than this THROWS rather than answering a part
     */
    public @NonNull List<Named> list(@NonNull String path, int maxEntries) throws IOException {
        Directory directory = this.openDirectory(path);
        return closing(directory::close, () -> {
            List<Named> children = new ArrayList<>();
            for (List<Named> batch = directory.next(); batch != null; batch = directory.next()) {
                children.addAll(batch);
                if (children.size() > maxEntries) {
                    throw new IOException("The directory " + path + " holds more than " + maxEntries + " entries");
                }
            }
            return children;
        });
    }

    /**
     * An open directory read one answer at a time, so a walk holds one batch of a folder however many it holds.
     *
     * @throws FileNotFoundException when nothing is there
     */
    public @NonNull Directory openDirectory(@NonNull String path) throws IOException {
        return new Directory(this.openHandle(SSH_FXP_OPENDIR, request -> request.putString(path), path), path);
    }

    /** One open directory of this session; closing it closes its handle. */
    public final class Directory implements AutoCloseable {

        private final byte @NonNull [] handle;
        private final @NonNull String path;
        private boolean ended;
        private boolean closed;

        private Directory(byte @NonNull [] handle, @NonNull String path) {
            this.handle = handle;
            this.path = path;
        }

        /** @return the next children the server answered ({@code .} and {@code ..} left out), null once all were */
        public @Nullable List<Named> next() throws IOException {
            while (!this.ended) {
                Buffer answer = IncusSftp.this.request(SSH_FXP_READDIR, request -> request.putBytes(this.handle),
                    this.path);
                int type = answer.getUByte();
                answer.getInt();
                if (type == SSH_FXP_STATUS) {
                    int status = answer.getInt();
                    if (status == SSH_FX_EOF) {
                        this.ended = true;
                        return null;
                    }
                    throw refusal(status, answer, "list", this.path);
                }
                if (type != SSH_FXP_NAME) {
                    throw new IOException("The sftp server answered READDIR of " + this.path + " with packet " + type);
                }
                int count = answer.getInt();
                List<Named> children = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    String name = answer.getString();
                    answer.getString();
                    Attributes attributes = attributesOf(answer);
                    if (!name.equals(".") && !name.equals("..")) {
                        children.add(new Named(name, attributes));
                    }
                }
                if (!children.isEmpty()) {
                    return children;
                }
            }
            return null;
        }

        @Override
        public void close() throws IOException {
            if (!this.closed) {
                this.closed = true;
                IncusSftp.this.closeHandle(this.handle, this.path);
            }
        }
    }

    /** @return the target a symbolic link stores, as stored */
    public @NonNull String readLink(@NonNull String path) throws IOException {
        Buffer answer = expect(this.request(SSH_FXP_READLINK, request -> request.putString(path), path),
            SSH_FXP_NAME, path);
        if (answer.getInt() < 1) {
            throw new IOException("The sftp server named no target for the link " + path);
        }
        return answer.getString();
    }

    /**
     * The file's bytes as a stream read off the server as its reader asks; closing it closes the file.
     *
     * @throws FileNotFoundException when nothing is there
     */
    public @NonNull InputStream openRead(@NonNull String path) throws IOException {
        byte[] handle = this.openHandle(SSH_FXP_OPEN, request -> {
            request.putString(path);
            request.putInt(SSH_FXF_READ);
            request.putInt(0);
        }, path);
        return new InputStream() {
            private long offset;
            private byte @Nullable [] chunk;
            private int at;
            private boolean ended;
            private boolean closed;

            @Override
            public int read() throws IOException {
                byte[] one = new byte[1];
                int read = this.read(one, 0, 1);
                return read < 0 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(byte @NonNull [] target, int offset, int length) throws IOException {
                if (length == 0) {
                    return 0;
                }
                if (this.chunk == null || this.at >= this.chunk.length) {
                    if (this.ended || !this.fill()) {
                        return -1;
                    }
                }
                byte[] current = this.chunk;
                int copied = Math.min(length, current.length - this.at);
                System.arraycopy(current, this.at, target, offset, copied);
                this.at += copied;
                return copied;
            }

            /**
             * AIDEV-NOTE: a server may answer a READ with no bytes; the next READ asks again, until bytes or the end
             * come, for as long as one request may wait: a server answering empty forever is a refusal, never a spin.
             */
            private boolean fill() throws IOException {
                long waiting = IncusSftp.this.waitMs();
                Now.Deadline answered = Now.deadline(Duration.ofMillis(waiting));
                while (true) {
                    long from = this.offset;
                    Buffer answer = IncusSftp.this.request(SSH_FXP_READ, request -> {
                        request.putBytes(handle);
                        request.putLong(from);
                        request.putInt(CHUNK);
                    }, path);
                    int type = answer.getUByte();
                    answer.getInt();
                    if (type == SSH_FXP_STATUS) {
                        int status = answer.getInt();
                        if (status == SSH_FX_EOF) {
                            this.ended = true;
                            return false;
                        }
                        throw refusal(status, answer, "read", path);
                    }
                    if (type != SSH_FXP_DATA) {
                        throw new IOException("The sftp server answered READ of " + path + " with packet " + type);
                    }
                    byte[] bytes = answer.getBytes();
                    if (bytes.length > 0) {
                        this.chunk = bytes;
                        this.at = 0;
                        this.offset += bytes.length;
                        return true;
                    }
                    if (answered.passed()) {
                        throw new IOException("The sftp server of '" + IncusSftp.this.instance + "' answered READ of "
                            + path + " with no bytes for " + waiting + "ms");
                    }
                }
            }

            @Override
            public void close() throws IOException {
                if (!this.closed) {
                    this.closed = true;
                    IncusSftp.this.closeHandle(handle, path);
                }
            }
        };
    }

    /**
     * Creates or truncates one file and writes {@code source} into it to its end.
     *
     * @param owned the owner and permission bits the file is given before its first byte, null to keep what it has
     * @return the bytes written
     */
    public long write(@NonNull String path, @NonNull InputStream source, @Nullable Change owned) throws IOException {
        byte[] handle = this.openHandle(SSH_FXP_OPEN, request -> {
            request.putString(path);
            request.putInt(SSH_FXF_WRITE | SSH_FXF_CREAT | SSH_FXF_TRUNC);
            request.putInt(0);
        }, path);
        return closing(() -> this.closeHandle(handle, path), () -> {
            if (owned != null) {
                this.requireOk(this.request(SSH_FXP_FSETSTAT, request -> {
                    request.putBytes(handle);
                    putChange(request, owned);
                }, path), "set the owner of", path);
            }
            long offset = 0;
            byte[] chunk = new byte[CHUNK];
            int read;
            while ((read = source.readNBytes(chunk, 0, CHUNK)) > 0) {
                long at = offset;
                int length = read;
                this.requireOk(this.request(SSH_FXP_WRITE, request -> {
                    request.putBytes(handle);
                    request.putLong(at);
                    request.putBytes(chunk, 0, length);
                }, path), "write", path);
                offset += read;
            }
            return offset;
        });
    }

    /** Creates one directory, then gives it {@code owned}; an existing path is the server's refusal. */
    public void makeDirectory(@NonNull String path, @NonNull Change owned) throws IOException {
        this.requireOk(this.request(SSH_FXP_MKDIR, request -> {
            request.putString(path);
            request.putInt(0);
        }, path), "make the directory", path);
        this.setAttributes(path, owned);
    }

    /** Sets what {@code change} names on one path (pkg/sftp follows a link here: the caller refused a link leaf). */
    public void setAttributes(@NonNull String path, @NonNull Change change) throws IOException {
        this.requireOk(this.request(SSH_FXP_SETSTAT, request -> {
            request.putString(path);
            putChange(request, change);
        }, path), "change", path);
    }

    /** Renames one entry; pkg/sftp replaces an existing destination, so the caller checks it is free. */
    public void rename(@NonNull String from, @NonNull String to) throws IOException {
        this.requireOk(this.request(SSH_FXP_RENAME, request -> {
            request.putString(from);
            request.putString(to);
        }, from), "rename", from);
    }

    /**
     * Renames one entry over whatever is at {@code to} in one rename(2), never a removal first: the
     * {@code posix-rename@openssh.com} extension, which pkg/sftp serves; Incus 7.3 replaces with it, running and
     * stopped (IncusGuestAccessLiveTest).
     */
    public void posixRename(@NonNull String from, @NonNull String to) throws IOException {
        this.requireOk(this.request(SSH_FXP_EXTENDED, request -> {
            request.putString("posix-rename@openssh.com");
            request.putString(from);
            request.putString(to);
        }, from), "rename over", to);
    }

    /**
     * The bytes free to an unprivileged writer on the filesystem holding {@code path} of {@code instance}, asked on a
     * session of its own within {@link #ROOM_TIMEOUT_MS}.
     *
     * AIDEV-NOTE: never asked on the session a write goes on: a request that does not answer in time has its session
     * closed under it ({@link #exchange}), so a slow room question there would turn an unread room into a failed
     * write. Every failure here (no session, a refused or unserved extension, no answer in time) is the unread room.
     *
     * @return null when the room could not be read
     */
    public static @Nullable Long roomAt(@NonNull IncusClient incus, @NonNull String instance, @NonNull String path) {
        return roomAt(incus, instance, path, ROOM_TIMEOUT_MS);
    }

    /** {@link #roomAt(IncusClient, String, String)} within {@code timeoutMs}. */
    static @Nullable Long roomAt(@NonNull IncusClient incus, @NonNull String instance, @NonNull String path,
                                 long timeoutMs) {
        try (IncusSftp sftp = open(incus, instance, timeoutMs, Now.deadline(Duration.ofMillis(timeoutMs)))) {
            return sftp.freeBytes(path);
        } catch (IOException | RuntimeException unread) {
            return null;
        }
    }

    /**
     * The bytes free to an unprivileged writer on the filesystem holding {@code path}: the
     * {@code statvfs@openssh.com} extension (f_bavail times f_frsize), which Incus 7.3's sftp serves.
     *
     * AIDEV-NOTE: it reads the guest's own view, which on a btrfs pool is the POOL's free room, never a root disk
     * size's quota (Daystrom 2026-12-19: a container with a 1 GiB root read the 40 GiB pool's 19 GiB free).
     *
     * @return null when the filesystem reports no size (a fragment size or block count of zero), a figure past a
     *         long, or an answer too short for the five figures read
     * @throws Refused when the server does not serve the extension or refuses the path
     */
    private @Nullable Long freeBytes(@NonNull String path) throws IOException {
        Buffer answer = expect(this.request(SSH_FXP_EXTENDED, request -> {
            request.putString("statvfs@openssh.com");
            request.putString(path);
        }, path), SSH_FXP_EXTENDED_REPLY, path);
        if (answer.available() < 5 * Long.BYTES) {
            return null;
        }
        answer.getLong();
        long fragment = answer.getLong();
        long blocks = answer.getLong();
        answer.getLong();
        long available = answer.getLong();
        if (fragment <= 0 || blocks <= 0 || available < 0 || available > Long.MAX_VALUE / fragment) {
            return null;
        }
        return available * fragment;
    }

    /** Removes one file or link (never what it points to). */
    public void remove(@NonNull String path) throws IOException {
        this.requireOk(this.request(SSH_FXP_REMOVE, request -> request.putString(path), path), "remove", path);
    }

    /** Removes one empty directory. */
    public void removeDirectory(@NonNull String path) throws IOException {
        this.requireOk(this.request(SSH_FXP_RMDIR, request -> request.putString(path), path), "remove the directory",
            path);
    }

    /**
     * Makes {@code link} a symbolic link storing {@code target}.
     *
     * AIDEV-NOTE: the target goes first, as OpenSSH and pkg/sftp both order it, the reverse of the draft's order.
     */
    public void symlink(@NonNull String target, @NonNull String link) throws IOException {
        this.requireOk(this.request(SSH_FXP_SYMLINK, request -> {
            request.putString(target);
            request.putString(link);
        }, link), "link", link);
    }

    @Override
    public void close() {
        this.stream.close();
    }

    // -- the wire -------------------------------------------------------------

    private byte @NonNull [] openHandle(int type, @NonNull Consumer<Buffer> body, @NonNull String path)
            throws IOException {
        return expect(this.request(type, body, path), SSH_FXP_HANDLE, path).getBytes();
    }

    private void closeHandle(byte @NonNull [] handle, @NonNull String path) throws IOException {
        this.requireOk(this.request(SSH_FXP_CLOSE, request -> request.putBytes(handle), path), "close", path);
    }

    /** Work on an open handle. */
    @FunctionalInterface
    private interface HandleWork<T> {
        T run() throws IOException;
    }

    /** The close of an open handle. */
    @FunctionalInterface
    private interface HandleClose {
        void run() throws IOException;
    }

    /**
     * Runs {@code work}, then {@code close}, whatever the work did.
     *
     * AIDEV-NOTE: the work's failure is the one thrown, the close's suppressed onto it: after a deadline closed the
     * session the close can only fail with "stream closed", which must not hide the request that did not answer.
     */
    private static <T> T closing(@NonNull HandleClose close, @NonNull HandleWork<T> work) throws IOException {
        T result;
        try {
            result = work.run();
        } catch (IOException | RuntimeException failed) {
            try {
                close.run();
            } catch (IOException | RuntimeException closing) {
                failed.addSuppressed(closing);
            }
            throw failed;
        }
        close.run();
        return result;
    }

    /** One request with the next id, its answer read back positioned at its type. */
    private synchronized @NonNull Buffer request(int type, @NonNull Consumer<Buffer> body, @NonNull String path)
            throws IOException {
        int id = this.nextId++;
        ByteArrayBuffer packet = new ByteArrayBuffer();
        packet.putInt(0);
        packet.putByte((byte) type);
        packet.putInt(id);
        body.accept(packet);
        Buffer answer = this.exchange(packet, path);
        int at = answer.rpos();
        answer.getUByte();
        int answered = answer.getInt();
        if (answered != id) {
            throw new IOException("The sftp server of '" + this.instance + "' answered request " + id + " as "
                + answered);
        }
        answer.rpos(at);
        return answer;
    }

    /** Writes one framed packet (its first four bytes left for the length) and reads the one answer. */
    private @NonNull Buffer exchange(@NonNull ByteArrayBuffer packet, @Nullable String path) throws IOException {
        int length = packet.wpos() - 4;
        byte[] bytes = packet.array();
        bytes[0] = (byte) (length >>> 24);
        bytes[1] = (byte) (length >>> 16);
        bytes[2] = (byte) (length >>> 8);
        bytes[3] = (byte) length;
        long waiting = this.waitMs();
        Watchdog.Deadline deadline = Watchdog.schedule(this.stream::close, waiting);
        try {
            this.out.write(bytes, 0, packet.wpos());
            this.out.flush();
            int answerLength = this.in.readInt();
            if (answerLength <= 0 || answerLength > MAX_PACKET) {
                throw new IOException("The sftp server of '" + this.instance + "' framed an answer of "
                    + answerLength + " bytes");
            }
            byte[] answer = new byte[answerLength];
            this.in.readFully(answer);
            return new ByteArrayBuffer(answer);
        } catch (EOFException ended) {
            throw new IOException("The sftp session of '" + this.instance + "' ended"
                + (path == null ? "" : " at " + path), ended);
        } catch (IOException failed) {
            if (deadline.expired()) {
                throw new IOException("The sftp server of '" + this.instance + "' did not answer within "
                    + waiting + "ms" + (path == null ? "" : " at " + path), failed);
            }
            throw failed;
        } finally {
            deadline.cancel();
        }
    }

    /** @return the answer past its type and id, which must be {@code type}; a STATUS answer is its refusal */
    private static @NonNull Buffer expect(@NonNull Buffer answer, int type, @NonNull String path) throws IOException {
        int answered = answer.getUByte();
        answer.getInt();
        if (answered == SSH_FXP_STATUS) {
            int status = answer.getInt();
            throw refusal(status, answer, "reach", path);
        }
        if (answered != type) {
            throw new IOException("The sftp server answered for " + path + " with packet " + answered
                + " where " + type + " was due");
        }
        return answer;
    }

    private void requireOk(@NonNull Buffer answer, @NonNull String what, @NonNull String path) throws IOException {
        int type = answer.getUByte();
        answer.getInt();
        if (type != SSH_FXP_STATUS) {
            throw new IOException("The sftp server answered '" + what + "' of " + path + " with packet " + type);
        }
        int status = answer.getInt();
        if (status != SSH_FX_OK) {
            throw refusal(status, answer, what, path);
        }
    }

    /** @return the refusal a STATUS answer (positioned past its code) states; nothing there is a missing file */
    private static @NonNull IOException refusal(int status, @NonNull Buffer answer, @NonNull String what,
                                               @NonNull String path) {
        String words = answer.available() >= 4 ? answer.getString() : "";
        if (status == SSH_FX_NO_SUCH_FILE) {
            return new FileNotFoundException(path);
        }
        return new Refused(status, "sftp could not " + what + " " + path + ": " + words + " (status " + status
            + ")");
    }

    private static @NonNull Attributes attributesOf(@NonNull Buffer answer) {
        int flags = answer.getInt();
        long size = (flags & SSH_FILEXFER_ATTR_SIZE) != 0 ? answer.getLong() : 0;
        Integer uid = null;
        Integer gid = null;
        if ((flags & SSH_FILEXFER_ATTR_UIDGID) != 0) {
            uid = answer.getInt();
            gid = answer.getInt();
        }
        int mode = (flags & SSH_FILEXFER_ATTR_PERMISSIONS) != 0 ? answer.getInt() : 0;
        long modified = 0;
        if ((flags & SSH_FILEXFER_ATTR_ACMODTIME) != 0) {
            answer.getUInt();
            modified = answer.getUInt();
        }
        if ((flags & SSH_FILEXFER_ATTR_EXTENDED) != 0) {
            int count = answer.getInt();
            for (int i = 0; i < count; i++) {
                answer.getString();
                answer.getString();
            }
        }
        return new Attributes(size, uid, gid, mode, modified);
    }

    /**
     * AIDEV-NOTE: version 3 sets access and modification time together, so a time change names the same instant for
     * both; the file manager has no access time to keep.
     */
    private static void putChange(@NonNull Buffer request, @NonNull Change change) {
        int flags = 0;
        if (change.uid() != null && change.gid() != null) {
            flags |= SSH_FILEXFER_ATTR_UIDGID;
        }
        if (change.permissions() != null) {
            flags |= SSH_FILEXFER_ATTR_PERMISSIONS;
        }
        if (change.modified() != null) {
            flags |= SSH_FILEXFER_ATTR_ACMODTIME;
        }
        request.putInt(flags);
        if (change.uid() != null && change.gid() != null) {
            request.putInt(change.uid());
            request.putInt(change.gid());
        }
        if (change.permissions() != null) {
            request.putInt(change.permissions());
        }
        if (change.modified() != null) {
            request.putUInt(change.modified());
            request.putUInt(change.modified());
        }
    }
}
