package be.elevenways.hohenheim.server.docker;

import be.elevenways.hohenheim.server.util.Watchdog;
import be.elevenways.protoblast.common.util.Closeables;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.SocketChannel;

/**
 * The default {@link DockerTransport}: HTTP/1.1 over the daemon's local unix socket.
 * Also the local {@link DockerStreamTransport}: a stream is the same channel WITHOUT
 * the read-to-EOF discipline, living until either side closes it.
 *
 * @author  Jelle De Loecker
 * @since   0.1.0
 */
public class UnixSocketDockerTransport implements DockerTransport, DockerStreamTransport {

    // AIDEV-NOTE: A blocking SocketChannel over AF_UNIX can't use Socket.setSoTimeout, so we bound
    // each request with a watchdog (the shared util.Watchdog) that closes the channel on expiry;
    // the blocked connect/read then throws ClosedChannelException, surfaced as a timeout.

    private final UnixDomainSocketAddress address;

    public UnixSocketDockerTransport(String socketPath) {
        this.address = UnixDomainSocketAddress.of(socketPath);
    }

    @Override
    public byte[] roundTrip(byte[] request, long timeoutMs) throws IOException {
        return roundTrip(request, timeoutMs, Long.MAX_VALUE);
    }

    @Override
    public byte[] roundTrip(byte[] request, long timeoutMs, long maxResponseBytes) throws IOException {
        SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX);
        Watchdog.Deadline watchdog = Watchdog.schedule(() -> Closeables.closeQuietly(channel), timeoutMs);
        try {
            channel.connect(address);
            try {
                writeFully(channel, ByteBuffer.wrap(request));
            } catch (ClosedChannelException timedOut) {
                throw timedOut;   // the watchdog fired: the outer catch names it a timeout
            } catch (IOException writeFailed) {
                // AIDEV-NOTE: the daemon ANSWERS AND CLOSES before it has read the whole
                // request body whenever it refuses one (an archive PUT into a container it
                // will not extract into is the common case here). Our write then dies with
                // EPIPE while the daemon's actual reason is already sitting in the receive
                // buffer -- reporting "Broken pipe" throws that reason away and names
                // nothing. Read the answer first; only a truly mute close is the write's
                // own failure.
                byte[] answered;
                try {
                    answered = readToEnd(channel, maxResponseBytes);
                } catch (IOException nothingToRead) {
                    throw writeFailed;
                }
                if (answered.length == 0) {
                    throw writeFailed;
                }
                return answered;
            }
            return readToEnd(channel, maxResponseBytes);
        } catch (ClosedChannelException e) {
            throw new SocketTimeoutException("Docker request timed out after " + timeoutMs + "ms");
        } finally {
            watchdog.cancel();
            Closeables.closeQuietly(channel);
        }
    }

    private static void writeFully(SocketChannel channel, ByteBuffer buf) throws IOException {
        while (buf.hasRemaining()) {
            channel.write(buf);
        }
    }

    private static byte[] readToEnd(SocketChannel channel, long maxResponseBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteBuffer buf = ByteBuffer.allocate(8192);
        try {
            int n;
            while ((n = channel.read(buf)) != -1) {
                buf.flip();
                out.write(buf.array(), buf.arrayOffset(), n);
                buf.clear();
                if (out.size() > maxResponseBytes) {
                    // Abort DURING the read: the cap protects the heap, so checking
                    // after readToEnd would be a check that cannot fire in time.
                    throw new IOException("Docker response exceeded the configured cap of "
                        + maxResponseBytes + " bytes");
                }
            }
        } catch (SocketException e) {
            // AIDEV-NOTE: Docker RSTs some Connection: close streams (notably /build) after sending
            // the full response, rather than a clean FIN. Keep what we read and let parsing validate
            // completeness; only a reset with nothing buffered is a real failure. (Watchdog timeouts
            // surface as ClosedChannelException, handled separately.)
            if (out.size() == 0) {
                throw e;
            }
        }
        return out.toByteArray();
    }

    @Override
    public DockerStreamConnection openStream(byte[] request, long connectTimeoutMs)
            throws IOException {
        SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX);
        // The watchdog covers connect + request write ONLY: once the stream is
        // handed over, its lifetime is the consumer's decision, not a deadline's.
        Watchdog.Deadline watchdog = Watchdog.schedule(() -> Closeables.closeQuietly(channel),
            connectTimeoutMs);
        try {
            channel.connect(address);
            writeFully(channel, ByteBuffer.wrap(request));
        } catch (ClosedChannelException e) {
            throw new IOException("Docker stream connect timed out after " + connectTimeoutMs + "ms");
        } catch (IOException e) {
            Closeables.closeQuietly(channel);
            throw e;
        } finally {
            watchdog.cancel();
        }
        return new SocketStreamConnection(channel);
    }

    /** Blocking channel pipe; close() from any thread unblocks a pending read. */
    private static final class SocketStreamConnection implements DockerStreamConnection {

        private final SocketChannel channel;

        SocketStreamConnection(SocketChannel channel) {
            this.channel = channel;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            ByteBuffer slice = ByteBuffer.wrap(buffer, offset, length);
            return this.channel.read(slice);
        }

        @Override
        public void write(byte[] data) throws IOException {
            writeFully(this.channel, ByteBuffer.wrap(data));
        }

        @Override
        public void endInput() throws IOException {
            this.channel.shutdownOutput();
        }

        @Override
        public void close() {
            Closeables.closeQuietly(this.channel);
        }

        @Override
        public boolean isReleased() {
            return !this.channel.isOpen();
        }

        @Override
        public String diagnostics() {
            return "";
        }
    }
}
