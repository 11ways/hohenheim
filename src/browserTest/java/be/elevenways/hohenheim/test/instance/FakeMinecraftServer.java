package be.elevenways.hohenheim.test.instance;

import be.elevenways.protoblast.common.thread.JobRunner;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A Minecraft Java edition server as far as its server-list ping and its RCON go, each on its own loopback port: the
 * ping reads the handshake and the status request and answers with a status JSON naming the players it is told are
 * online; RCON signs in with its password and answers {@code list} with those players' names and any other command
 * with what it was told to, recording every command it was sent.
 *
 * AIDEV-NOTE: like a real server it keeps the connection open after answering (waiting for the ping a client may
 * send, or more commands), so a reader that waits for the peer to close instead of the answer's declared length is
 * caught by its bound. Its RCON reads as vanilla's RconClient does: one read of at most 1,460 bytes per packet, and a
 * read whose length is not the packet's own ends the connection unanswered, so a sign-in and a command sent in one
 * write are answered with nothing (rehearsal R5, 2026-12-01). Both protocols are written out here on their own, never
 * through the production codecs, so the two cannot agree on a bug.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class FakeMinecraftServer implements AutoCloseable {

    private final ServerSocket socket;
    private final AtomicInteger answered = new AtomicInteger();
    private final AtomicInteger signIns = new AtomicInteger();
    private final List<String> commands = new CopyOnWriteArrayList<>();
    private final Map<String, String> answers = new ConcurrentHashMap<>();
    private final Set<String> silent = ConcurrentHashMap.newKeySet();
    private volatile int online;
    private volatile int capacity;
    private volatile byte @Nullable [] raw;
    private volatile @Nullable ServerSocket rcon;
    private volatile @Nullable String password;
    private volatile List<String> names = List.of();

    private FakeMinecraftServer(@NonNull ServerSocket socket, int online, int capacity) {
        this.socket = socket;
        this.online = online;
        this.capacity = capacity;
    }

    /** @return a server answering on a free loopback port */
    public static @NonNull FakeMinecraftServer start(int online, int capacity) throws IOException {
        FakeMinecraftServer server = new FakeMinecraftServer(
            new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")), online, capacity);
        JobRunner.startVirtualThread(server::accept);
        return server;
    }

    /** Also answers RCON, signed in with {@code password}, on a free loopback port of its own. */
    public @NonNull FakeMinecraftServer withRcon(@NonNull String password) throws IOException {
        ServerSocket listening = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        this.password = password;
        this.rcon = listening;
        JobRunner.startVirtualThread(() -> this.acceptRcon(listening));
        return this;
    }

    /** @return the RCON port, after {@link #withRcon} */
    public int rconPort() {
        ServerSocket listening = this.rcon;
        return listening == null ? -1 : listening.getLocalPort();
    }

    /** The players online by name, from the next answer on: the count follows them. */
    public void playing(@NonNull String... names) {
        this.names = List.of(names);
        this.online = names.length;
    }

    /** Answers {@code command} over RCON with {@code text} from now on. */
    public void answer(@NonNull String command, @NonNull String text) {
        this.answers.put(command, text);
    }

    /** Receives {@code command} over RCON from now on and answers nothing, as a server stalled mid-command does. */
    public void silent(@NonNull String command) {
        this.silent.add(command);
    }

    /** @return every command RCON was sent, in order */
    public @NonNull List<String> commands() {
        return List.copyOf(this.commands);
    }

    /** @return how many RCON sign-ins it accepted */
    public int signIns() {
        return this.signIns.get();
    }

    public int port() {
        return this.socket.getLocalPort();
    }

    /** Players online from the next answer on. */
    public void players(int online) {
        this.online = online;
    }

    /** Answer with exactly these bytes from the next request on (a hostile or broken server); null answers honestly. */
    public void rawAnswer(byte @Nullable [] bytes) {
        this.raw = bytes;
    }

    /** @return how many status requests it answered */
    public int answered() {
        return this.answered.get();
    }

    /** Stops answering: both ports refuse from now on. */
    @Override
    public void close() throws IOException {
        this.socket.close();
        ServerSocket listening = this.rcon;
        if (listening != null) {
            listening.close();
        }
    }

    private void acceptRcon(@NonNull ServerSocket listening) {
        while (!listening.isClosed()) {
            Socket client;
            try {
                client = listening.accept();
            } catch (IOException closed) {
                return;
            }
            JobRunner.startVirtualThread(() -> this.serveRcon(client));
        }
    }

    /**
     * RCON as vanilla's RconClient serves it: each read is one packet (little-endian length, id, type, text and two
     * zero bytes), and a read holding less or more than its packet hangs up; a wrong password answers id -1 and hangs
     * up.
     */
    private void serveRcon(@NonNull Socket client) {
        try (client) {
            client.setSoTimeout(10_000);
            InputStream in = client.getInputStream();
            OutputStream out = client.getOutputStream();
            byte[] read = new byte[1460];
            boolean signedIn = false;
            while (true) {
                int got = in.read(read, 0, read.length);
                if (got < 10) {
                    return;
                }
                ByteBuffer packet = ByteBuffer.wrap(read, 0, got).order(ByteOrder.LITTLE_ENDIAN);
                int length = packet.getInt();
                if (length != got - 4) {
                    return;
                }
                int id = packet.getInt();
                int type = packet.getInt();
                String body = new String(read, 12, length - 10, StandardCharsets.UTF_8);
                if (type == 3) {
                    signedIn = body.equals(this.password);
                    out.write(rconPacket(signedIn ? id : -1, 2, ""));
                    out.flush();
                    if (!signedIn) {
                        return;
                    }
                    this.signIns.incrementAndGet();
                } else if (type == 2 && signedIn) {
                    this.commands.add(body);
                    if (this.silent.contains(body)) {
                        continue;
                    }
                    String answer = "list".equals(body) ? "There are " + this.names.size() + " of a max of "
                        + this.capacity + " players online: " + String.join(", ", this.names)
                        : this.answers.getOrDefault(body, "");
                    // As Minecraft's own RCON answers: a long answer in packets of 4,096 bytes, its last one shorter.
                    byte[] whole = answer.getBytes(StandardCharsets.UTF_8);
                    int from = 0;
                    do {
                        int to = Math.min(whole.length, from + 4096);
                        out.write(rconPacket(id, 0, new String(whole, from, to - from, StandardCharsets.UTF_8)));
                        from = to;
                    } while (from < whole.length);
                    out.flush();
                }
            }
        } catch (IOException gone) {
            // the client hung up
        }
    }

    private static byte @NonNull [] rconPacket(int id, int type, @NonNull String text) {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        ByteBuffer packet = ByteBuffer.allocate(body.length + 14).order(ByteOrder.LITTLE_ENDIAN);
        packet.putInt(body.length + 10).putInt(id).putInt(type).put(body).put((byte) 0).put((byte) 0);
        return packet.array();
    }

    private void accept() {
        while (!this.socket.isClosed()) {
            Socket client;
            try {
                client = this.socket.accept();
            } catch (IOException closed) {
                return;
            }
            JobRunner.startVirtualThread(() -> this.serve(client));
        }
    }

    private void serve(@NonNull Socket client) {
        try (client) {
            client.setSoTimeout(10_000);
            DataInputStream in = new DataInputStream(client.getInputStream());
            byte[] handshake = packet(in);
            byte[] request = packet(in);
            // The handshake asks for the status state (its last byte), and the request is the bare status packet.
            if (handshake.length < 2 || handshake[0] != 0x00 || handshake[handshake.length - 1] != 0x01
                    || request.length != 1 || request[0] != 0x00) {
                return;
            }
            byte[] hostile = this.raw;
            OutputStream out = client.getOutputStream();
            if (hostile != null) {
                out.write(hostile);
            } else {
                String json = "{\"version\":{\"name\":\"Paper 1.21.4\",\"protocol\":769},\"players\":{\"max\":"
                    + this.capacity + ",\"online\":" + this.online + ",\"sample\":[]},\"description\":{\"text\":\"fake\"}}";
                out.write(frame(json.getBytes(StandardCharsets.UTF_8)));
            }
            out.flush();
            this.answered.incrementAndGet();
            // Held open for the ping a client may send, as a real server does.
            InputStream rest = client.getInputStream();
            while (rest.read() >= 0) {
                // drained until the client hangs up or the timeout ends it
            }
        } catch (IOException gone) {
            // the client hung up
        }
    }

    /** @return {@code text} framed as a status answer: packet id 0 and the length-prefixed text, length-prefixed */
    public static byte @NonNull [] frame(byte @NonNull [] text) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        varInt(body, 0x00);
        varInt(body, text.length);
        body.writeBytes(text);
        ByteArrayOutputStream framed = new ByteArrayOutputStream();
        varInt(framed, body.size());
        framed.writeBytes(body.toByteArray());
        return framed.toByteArray();
    }

    private static byte @NonNull [] packet(@NonNull DataInputStream in) throws IOException {
        byte[] bytes = new byte[readVarInt(in)];
        in.readFully(bytes);
        return bytes;
    }

    private static int readVarInt(@NonNull DataInputStream in) throws IOException {
        int value = 0;
        for (int shift = 0; shift < 35; shift += 7) {
            int part = in.readUnsignedByte();
            value |= (part & 0x7F) << shift;
            if ((part & 0x80) == 0) {
                return value;
            }
        }
        throw new IOException("varint too long");
    }

    private static void varInt(@NonNull ByteArrayOutputStream out, int value) {
        int rest = value;
        while ((rest & ~0x7F) != 0) {
            out.write((rest & 0x7F) | 0x80);
            rest >>>= 7;
        }
        out.write(rest);
    }
}
