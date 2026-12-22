package be.elevenways.hohenheim.server.proxy;

import io.undertow.client.ClientConnection;
import io.undertow.server.ExchangeCompletionListener;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.AttachmentKey;
import io.undertow.util.Protocols;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.xnio.IoUtils;
import org.xnio.XnioExecutor;
import org.xnio.conduits.StreamSinkConduit;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Ends an HTTP/2 exchange whose stream is gone.
 *
 * AIDEV-NOTE: Undertow (2.3.27) completes an exchange whose stream was reset, or whose connection closed, only at the
 * next write to it. Nothing writes once the answer began and the app is silent or gone too, so the exchange never
 * completed: measured for an app that stopped halfway an answer, a visitor who reset the stream or closed the
 * connection halfway a silent one, and a connection closed before any answer. Everything given back at completion
 * stayed held: the route generation, the visitor's place (VisitorLimit), the access log line and the traffic count.
 * HTTP/1.1 needs none of this: its connection's close ends its exchange. The stream tells nobody that it closed, so
 * it is asked once a second. It reads as closed only once its last byte left or it broke, never while a slow visitor
 * still takes the answer in; of a finished one the empty write changes nothing.
 *
 * AIDEV-NOTE: a stopping listener takes the threads that ask along, and Undertow asks an app again whose connection
 * the stop closed, which fails on those same threads: every HTTP/2 request at an app then stayed held for good. So
 * whoever stops a listener ends what it left ({@link #endLeftBehind}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class BrokenStreams {

    private static final AttachmentKey<Watch> WATCH = AttachmentKey.create(Watch.class);

    private static final long CHECK_MILLIS = 1000;

    /** The HTTP/2 exchanges not completed yet. */
    private static final Set<Watch> OPEN = ConcurrentHashMap.newKeySet();

    private BrokenStreams() {
    }

    /**
     * Watches an exchange until it completes; a no-op for HTTP/1.1.
     *
     * Must run before any other response wrapper is added (the content encoding's included): the first one added is the
     * innermost, and only that one reads the stream itself.
     */
    static void watch(@NonNull HttpServerExchange exchange) {
        if (!Protocols.HTTP_2_0.equals(exchange.getProtocol())) {
            return;
        }
        Watch watch = new Watch(exchange);
        exchange.putAttachment(WATCH, watch);
        exchange.addResponseWrapper((factory, ex) -> {
            StreamSinkConduit stream = factory.create();
            watch.stream = stream;
            return stream;
        });
        exchange.addExchangeCompleteListener(watch);
        OPEN.add(watch);
        watch.arm();
    }

    /** Ends the exchanges of every listener that stopped, whose own threads are gone. */
    static void endLeftBehind() {
        for (Watch watch : OPEN) {
            if (watch.exchange.getConnection().getWorker().isTerminated()) {
                watch.endWhenGone();
            }
        }
    }

    /** Remembers the upstream connection of an exchange, so it closes with a stream that broke. */
    static void upstreamOpened(@NonNull HttpServerExchange exchange, @NonNull ClientConnection connection) {
        Watch watch = exchange.getAttachment(WATCH);
        if (watch != null) {
            watch.upstream = connection;
        }
    }

    /** One exchange's stream, asked on the exchange's IO thread. */
    private static final class Watch implements ExchangeCompletionListener {

        private final HttpServerExchange exchange;
        private volatile @Nullable StreamSinkConduit stream;
        private volatile @Nullable ClientConnection upstream;
        private XnioExecutor.@Nullable Key key;
        private boolean over;

        Watch(HttpServerExchange exchange) {
            this.exchange = exchange;
        }

        synchronized void arm() {
            if (!this.over) {
                this.key = this.exchange.getIoThread().executeAfter(this::check, CHECK_MILLIS, TimeUnit.MILLISECONDS);
            }
        }

        private void check() {
            endWhenGone();
            arm();
        }

        private void endWhenGone() {
            StreamSinkConduit answer = this.stream;
            boolean gone = answer != null ? answer.isWriteShutdown() : !this.exchange.getConnection().isOpen();
            if (gone && !this.exchange.isComplete()) {
                end(answer);
            }
        }

        private void end(@Nullable StreamSinkConduit answer) {
            ClientConnection silent = this.upstream;
            if (answer == null) {
                this.exchange.endExchange();
            } else {
                try {
                    answer.write(ByteBuffer.allocate(0));
                } catch (IOException gone) {
                    // The write is what tells Undertow that the stream is gone; its refusal is the answer expected.
                }
            }
            if (this.exchange.isComplete()) {
                IoUtils.safeClose(silent);
            }
        }

        @Override
        public void exchangeEvent(HttpServerExchange completed, NextListener next) {
            OPEN.remove(this);
            XnioExecutor.Key armed;
            synchronized (this) {
                this.over = true;
                armed = this.key;
                this.key = null;
            }
            if (armed != null) {
                armed.remove();
            }
            this.upstream = null;
            next.proceed();
        }
    }
}
