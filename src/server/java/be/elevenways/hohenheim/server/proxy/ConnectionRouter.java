package be.elevenways.hohenheim.server.proxy;

import be.elevenways.protoblast.common.thread.JobRunner;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

/** Chooses the backend for one accepted public connection, after any trusted PROXY v2 prologue. */
interface ConnectionRouter {

    byte[] NOTHING_CONSUMED = new byte[0];

    /**
     * Every byte the router consumed is replayed verbatim; with neither a backend nor a door the connection is closed.
     *
     * @param door a part of Hohenheim that takes the connection itself, instead of a backend
     */
    record Decision(@Nullable BackendChoice backend, @Nullable Door door, byte[] replayBytes) {

        public Decision {
            if (replayBytes == null) {
                throw new IllegalArgumentException("replayBytes is required");
            }
            if (backend != null && door != null) {
                throw new IllegalArgumentException("a connection goes to a backend or a door, not both");
            }
        }

        Decision(@Nullable BackendChoice backend, byte[] replayBytes) {
            this(backend, null, replayBytes);
        }

        static Decision reject() {
            return new Decision(null, NOTHING_CONSUMED);
        }
    }

    /** Takes a public connection to its end, on the thread it is handed on. */
    @FunctionalInterface
    interface Door {

        /**
         * @param client   the connection; whoever hands it on closes it once this returns
         * @param consumed what was read of it already, to be read before the rest
         * @param source   the client's public address
         * @param runner   carries what the door does beside this thread
         */
        void take(Socket client, InputStream consumed, InetSocketAddress source, JobRunner runner) throws IOException;
    }

    /**
     * @param source      the public client address, already resolved through any trusted PROXY header
     * @param destination the public listener address the client aimed at
     */
    Decision route(BufferedInputStream input, InetSocketAddress source, InetSocketAddress destination)
        throws IOException;
}
