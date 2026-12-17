package be.elevenways.hohenheim.server.incus;

import be.elevenways.hohenheim.test.TlsCertificateTest;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.hohenheim.server.util.Http11;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * An Incus exchange ends at its own bound over the remote TLS lane: an answer the daemon starts and never finishes at
 * the exchange's deadline (a wedged {@code /wait} once held a controller's migration for the whole of a run), a
 * payload (a backup's export or import) only once it stalls, however long it keeps moving.
 *
 * AIDEV-NOTE: the daemon here sends the head of a chunked answer and then nothing, the shape a live daemon left a
 * stop's operation wait in (IncusColdMigrationLiveTest, 2026-10-22). Both protocols run: a TLS 1.2 close waits for the
 * peer's close_notify, so a deadline that closes the TLS layer from another thread can block behind the very read it
 * is meant to end.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class HttpsIncusTransportDeadlineTest {

    private static final long DEADLINE_MS = 1_500;

    @Test
    void anAnswerTheDaemonNeverFinishesEndsAtTheExchangeDeadlineJourney() throws Exception {
        KeyPair serverKeys = TlsCertificateTest.generateKeyPair();
        X509Certificate serverCertificate = TlsCertificateTest.generateSelfSignedCert(serverKeys, "wedged-incus");
        KeyPair clientKeys = TlsCertificateTest.generateKeyPair();
        X509Certificate clientCertificate = TlsCertificateTest.generateSelfSignedCert(clientKeys, "hohenheim-client");
        JobRunner jobs = JobRunner.create("wedged-incus");
        try {
            Map<String, Long> took = new LinkedHashMap<>();
            for (String protocol : new String[] {"TLSv1.3", "TLSv1.2"}) {
                CountDownLatch release = new CountDownLatch(1);
                try (SSLServerSocket listener = listener(serverKeys, serverCertificate, protocol)) {
                    jobs.runOnThread(() -> serveHeadThenNothing(listener, release));
                    HttpsIncusTransport transport = new HttpsIncusTransport("127.0.0.1", listener.getLocalPort(),
                        TlsCertificateTest.certToPem(clientCertificate), TlsCertificateTest.keyToPem(clientKeys),
                        TlsCertificateTest.certToPem(serverCertificate));

                    // 1. An operation wait whose answer starts and never ends: the exchange gives up at its deadline.
                    AtomicReference<Throwable> failure = new AtomicReference<>();
                    long started = Now.millis();
                    CompletableFuture<?> exchange = jobs.runOnThread(() -> failure.set(catchThrowable(() ->
                        transport.exchange("GET", "/1.0/operations/op-1/wait?timeout=1", null, DEADLINE_MS))));
                    exchange.get(DEADLINE_MS + 10_000, TimeUnit.MILLISECONDS);
                    took.put(protocol, Now.millis() - started);
                    assertThat(failure.get())
                        .as("step 1 (" + protocol + "): the wedged answer is a named deadline, not a hang")
                        .isInstanceOf(IOException.class)
                        .hasMessageContaining("timed out after " + DEADLINE_MS + "ms");
                } finally {
                    release.countDown();
                }
            }
            assertThat(took.values())
                .as("step 2: each exchange ended near its deadline, on both protocols: " + took)
                .allSatisfy(ms -> assertThat(ms).isLessThan(DEADLINE_MS + 3_000));
        } finally {
            jobs.shutdownNow();
        }
    }

    /** The bound of a payload exchange in the journey below. */
    private static final long STALL_MS = 1_500;

    /** The gap between two trickled pieces of a payload: well inside {@link #STALL_MS}. */
    private static final Duration GAP = Duration.ofMillis(400);

    @Test
    void aPayloadMovingPastItsBoundArrivesWholeAndOneThatStallsEndsJourney(@TempDir Path folder) throws Exception {
        KeyPair serverKeys = TlsCertificateTest.generateKeyPair();
        X509Certificate serverCertificate = TlsCertificateTest.generateSelfSignedCert(serverKeys, "trickling-incus");
        KeyPair clientKeys = TlsCertificateTest.generateKeyPair();
        X509Certificate clientCertificate = TlsCertificateTest.generateSelfSignedCert(clientKeys, "hohenheim-client");
        JobRunner jobs = JobRunner.create("trickling-incus");
        CountDownLatch release = new CountDownLatch(1);
        try (SSLServerSocket listener = listener(serverKeys, serverCertificate, "TLSv1.3")) {
            HttpsIncusTransport transport = new HttpsIncusTransport("127.0.0.1", listener.getLocalPort(),
                TlsCertificateTest.certToPem(clientCertificate), TlsCertificateTest.keyToPem(clientKeys),
                TlsCertificateTest.certToPem(serverCertificate));

            // 1. A backup export whose eight pieces arrive one per GAP, 2.8 s in all: past its bound, whole.
            jobs.runOnThread(() -> serveOne(listener, (head, in, out) -> {
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n"
                    + "Transfer-Encoding: chunked\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                for (int index = 1; index <= 8; index++) {
                    if (index > 1) {
                        Pace.sleep(GAP);
                    }
                    out.write(("5\r\npart" + index + "\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                }
                out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
            }));
            Path exported = folder.resolve("exported.tar");
            long started = Now.millis();
            Http11.Raw downloaded = transport.exchangeDownload("GET", "/1.0/instances/a/backups/b/export", exported,
                1 << 20, STALL_MS);
            assertThat(downloaded.status()).as("step 1: answered").isEqualTo(200);
            assertThat(Files.readString(exported)).as("step 1: every piece landed")
                .isEqualTo("part1part2part3part4part5part6part7part8");
            assertThat(Now.millis() - started).as("step 1: past the bound").isGreaterThan(STALL_MS);

            // 2. A backup import whose eight bytes leave one per GAP, the daemon silent until it has them all.
            jobs.runOnThread(() -> serveOne(listener, (head, in, out) -> {
                String length = head.toLowerCase(Locale.ROOT).split("content-length:")[1].split("\r\n")[0].trim();
                byte[] body = in.readNBytes(Integer.parseInt(length));
                byte[] answer = ("{\"got\":" + body.length + "}").getBytes(StandardCharsets.US_ASCII);
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + answer.length
                    + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.write(answer);
                out.flush();
            }));
            IncusTransport.UploadBody trickled = new IncusTransport.UploadBody() {
                @Override
                public long length() {
                    return 8;
                }

                @Override
                public void writeTo(OutputStream out) throws IOException {
                    for (int index = 0; index < 8; index++) {
                        if (index > 0) {
                            try {
                                Pace.sleep(GAP);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new InterruptedIOException("the upload was interrupted");
                            }
                        }
                        out.write('x');
                        out.flush();
                    }
                }
            };
            Http11.Raw imported = transport.exchangeUpload("POST", "/1.0/instances", trickled,
                "application/octet-stream", null, STALL_MS);
            assertThat(new String(imported.body(), StandardCharsets.US_ASCII)).as("step 2: the whole body arrived")
                .isEqualTo("{\"got\":8}");

            // 3. An export that stops after its first piece ends once nothing moved for its bound, as a stall.
            jobs.runOnThread(() -> serveOne(listener, (head, in, out) -> {
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n"
                    + "Transfer-Encoding: chunked\r\n\r\n5\r\npart1\r\n").getBytes(StandardCharsets.US_ASCII));
                out.flush();
                release.await(30, TimeUnit.SECONDS);
            }));
            long stallStarted = Now.millis();
            Throwable stalled = catchThrowable(() -> transport.exchangeDownload("GET",
                "/1.0/instances/a/backups/c/export", folder.resolve("stalled.tar"), 1 << 20, STALL_MS));
            assertThat(stalled).as("step 3: a named stall").isInstanceOf(IOException.class)
                .hasMessageContaining("nothing moved for " + STALL_MS + "ms");
            assertThat(Now.millis() - stallStarted).as("step 3: ended near its bound")
                .isLessThan(STALL_MS + 3_000);
        } finally {
            release.countDown();
            jobs.shutdownNow();
        }
    }

    /** A pinned-certificate daemon on loopback speaking only {@code protocol}, taking any client certificate. */
    private static SSLServerSocket listener(KeyPair keys, X509Certificate certificate, String protocol)
            throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        char[] password = "wedged".toCharArray();
        store.setKeyEntry("daemon", keys.getPrivate(), password, new Certificate[] {certificate});
        KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(store, password);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keyManagers.getKeyManagers(), new TrustManager[] {new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        }}, null);
        SSLServerSocket listener = (SSLServerSocket) context.getServerSocketFactory()
            .createServerSocket(0, 4, InetAddress.getLoopbackAddress());
        listener.setEnabledProtocols(new String[] {protocol});
        listener.setWantClientAuth(true);
        return listener;
    }

    /** What a fake daemon does with one request: its head (as text), the rest of its input and the answer's output. */
    @FunctionalInterface
    private interface Answer {
        void answer(String head, InputStream in, OutputStream out) throws Exception;
    }

    /** Accept one connection, read its request head and let {@code answer} serve it. */
    private static void serveOne(SSLServerSocket listener, Answer answer) {
        try (SSLSocket connection = (SSLSocket) listener.accept()) {
            connection.startHandshake();
            InputStream in = connection.getInputStream();
            StringBuilder head = new StringBuilder();
            while (!head.toString().endsWith("\r\n\r\n")) {
                int read = in.read();
                if (read < 0) {
                    return;
                }
                head.append((char) read);
            }
            answer.answer(head.toString(), in, connection.getOutputStream());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception ended) {
            // the client gave up: the point of the test
        }
    }

    /** Answer one request with a chunked head and then hold the connection silent until released. */
    private static void serveHeadThenNothing(SSLServerSocket listener, CountDownLatch release) {
        serveOne(listener, (head, in, out) -> {
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nTransfer-Encoding: chunked\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            release.await(30, TimeUnit.SECONDS);
        });
    }
}
