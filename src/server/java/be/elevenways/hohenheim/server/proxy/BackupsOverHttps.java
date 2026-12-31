package be.elevenways.hohenheim.server.proxy;

import be.elevenways.hohenheim.server.backup.computers.ComputerBackups;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.hohenheim.server.security.BanService;
import be.elevenways.hohenheim.server.tls.CertificateStore;
import be.elevenways.hohenheim.server.tls.SniKeyManager;
import be.elevenways.hohenheim.server.traffic.StoppedVisitors;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.thread.ScheduledJob;
import be.elevenways.protoblast.common.util.Closeables;
import org.checkerframework.checker.nullness.qual.NonNull;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.List;

/**
 * The way in for a computer that backs up here and reaches no port but HTTPS: its SSH comes inside a TLS connection
 * that names {@link ComputerBackups#PROTOCOL} as what it speaks, is taken out of it here and carried to Hohenheim's
 * own SSH server, where it finds the door of the backups and nothing else.
 *
 * AIDEV-NOTE: the client's ssh checks Hohenheim's host key inside, so nothing rests on it checking the certificate
 * (openssl s_client does not by itself). A rule that opens SSH to some countries only does not hold here, on purpose:
 * a laptop abroad comes in. What refuses everything, and a ban of SSH, does.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class BackupsOverHttps implements ConnectionRouter.Door {

    private static final Duration HANDSHAKE_WITHIN = Duration.ofSeconds(15);

    /** What the SSH server said last may still be on its way to a client when the server ended the connection. */
    private static final Duration LAST_WORDS_WITHIN = Duration.ofSeconds(10);

    /**
     * AIDEV-NOTE: TLS 1.2 alone. In 1.3 Java changes the keys after 137 GB, which one first backup reaches, and the
     * openssl of macOS (LibreSSL) ends the connection there (measured 2026-12-31 with 3.4.3; 1.2 changes none). What
     * is inside is SSH, whole by itself.
     */
    private static final String[] SPOKEN = {"TLSv1.2"};

    private final CertificateStore certificates;
    private final SSLContext tls;

    BackupsOverHttps(@NonNull CertificateStore certificates) {
        this.certificates = certificates;
        try {
            this.tls = SSLContext.getInstance("TLS");
            this.tls.init(new KeyManager[]{new SniKeyManager(certificates)}, null, null);
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException("This Java has no TLS", impossible);
        }
    }

    /** @return whether a client that offers these protocols is a computer that backs up here, while that is possible */
    boolean asksFor(@NonNull List<String> protocols) {
        return protocols.contains(ComputerBackups.PROTOCOL) && !this.certificates.isEmpty()
            && HohenheimSftp.takesComputers();
    }

    @Override
    public void take(@NonNull Socket client, @NonNull InputStream consumed, @NonNull InetSocketAddress source,
                     @NonNull JobRunner runner) throws IOException {
        String visitor = source.getAddress().getHostAddress();
        if (BanService.INSTANCE.isBannedFromSsh(visitor)) {
            StoppedVisitors.atDoor(visitor, "", "");
            return;
        }
        SSLSocket inside = this.open(client, consumed, runner);
        // A client that stands still leaves a write to it waiting for ever: closed under it, that write ends.
        Socket ssh = HohenheimSftp.carryComputer(source,
            () -> runner.schedule(() -> Closeables.closeQuietly(client), LAST_WORDS_WITHIN.toMillis()));
        if (ssh == null) {
            return;
        }
        try (ssh) {
            runner.startThread(() -> says(inside, ssh));
            ssh.getInputStream().transferTo(inside.getOutputStream());
            inside.close();
        }
    }

    private @NonNull SSLSocket open(@NonNull Socket client, @NonNull InputStream consumed, @NonNull JobRunner runner)
            throws IOException {
        SSLSocket inside = (SSLSocket) this.tls.getSocketFactory().createSocket(client, consumed, true);
        SSLParameters asked = inside.getSSLParameters();
        asked.setApplicationProtocols(new String[]{ComputerBackups.PROTOCOL});
        asked.setProtocols(SPOKEN);
        inside.setSSLParameters(asked);
        ScheduledJob late = runner.schedule(() -> Closeables.closeQuietly(client), HANDSHAKE_WITHIN.toMillis());
        try {
            inside.startHandshake();
        } finally {
            late.cancel();
        }
        return inside;
    }

    /** Carries what the client says until it ends, however it does; the SSH server then ends its side. */
    private static void says(@NonNull SSLSocket inside, @NonNull Socket ssh) {
        try {
            inside.getInputStream().transferTo(ssh.getOutputStream());
            ssh.shutdownOutput();
        } catch (IOException gone) {
            Closeables.closeQuietly(ssh);
        }
    }
}
