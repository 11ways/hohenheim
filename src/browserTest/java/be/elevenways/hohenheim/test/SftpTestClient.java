package be.elevenways.hohenheim.test;

import be.elevenways.protoblast.common.async.AsyncFailures;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.keyprovider.KeyIdentityProvider;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.apache.sshd.sftp.client.SftpVersionSelector;
import org.apache.sshd.sftp.common.SftpException;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.setting.SettingDefinition;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Objects;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MINA's own SFTP client as the journeys sign in with it: to Hohenheim's server on the loopback, by password or by key,
 * trusting whatever host key the test server answers with.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public final class SftpTestClient implements AutoCloseable {

    private static final Duration WAIT = Duration.ofSeconds(20);
    private static final String LOOPBACK = "127.0.0.1";

    private final SshClient client;

    private SftpTestClient(@NonNull SshClient client) {
        this.client = client;
    }

    /** @return a started client offering no key of its own */
    public static @NonNull SftpTestClient start() {
        SshClient client = SshClient.setUpDefaultClient();
        client.setKeyIdentityProvider(KeyIdentityProvider.EMPTY_KEYS_PROVIDER);
        client.setServerKeyVerifier((session, address, key) -> true);
        client.start();
        return new SftpTestClient(client);
    }

    /**
     * Starts Hohenheim's own SFTP server from its settings, on a loopback port of the kernel's choosing and a fresh
     * data folder; the caller stops it ({@code HohenheimSftp.stop()}) and runs {@code restore}.
     *
     * @param restore gathers what puts each setting changed back
     * @return the port it listens on
     */
    public static int startServer(@NonNull List<Runnable> restore) throws IOException {
        remember(restore, HohenheimSettings.Sftp.ENABLED);
        remember(restore, HohenheimSettings.Sftp.PORT);
        remember(restore, HohenheimSettings.Sftp.BIND_ADDRESS);
        remember(restore, HohenheimSettings.Storage.DATA_PATH);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.ENABLED, true);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.PORT, 0);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.BIND_ADDRESS, LOOPBACK);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH,
            Files.createTempDirectory("hh-sftp").toString());
        HohenheimSftp.startIfEnabled();
        assertThat(HohenheimSftp.failure()).as("the SFTP server started").isNull();
        return Objects.requireNonNull(HohenheimSftp.server()).port();
    }

    /** Adds to {@code restore} what puts the setting back to the value it holds now. */
    public static <T> void remember(@NonNull List<Runnable> restore, @NonNull SettingDefinition<T> setting) {
        T before = Zenit.SETTINGS_VALUES.getValue(setting);
        restore.add(() -> Zenit.SETTINGS_VALUES.setValue(setting, before));
    }

    /** @return a session signed in with the password */
    public @NonNull Connection signIn(int port, @NonNull String username, @NonNull String password) throws IOException {
        return this.connect(port, username, session -> session.addPasswordIdentity(password));
    }

    /** @return a session signed in with the key */
    public @NonNull Connection signIn(int port, @NonNull String username, @NonNull KeyPair key) throws IOException {
        return this.connect(port, username, session -> session.addPublicKeyIdentity(key));
    }

    private @NonNull Connection connect(int port, @NonNull String username, @NonNull Consumer<ClientSession> identity)
        throws IOException {
        ClientSession session = this.client.connect(username, LOOPBACK, port).verify(WAIT).getSession();
        try {
            identity.accept(session);
            session.auth().verify(WAIT);
            List<String> said = new CopyOnWriteArrayList<>();
            SftpClient sftp = SftpClientFactory.instance().createSftpClient(session, SftpVersionSelector.CURRENT,
                (bytes, offset, length) -> new String(bytes, offset, length, StandardCharsets.UTF_8).lines()
                    .forEach(said::add));
            return new Connection(session, sftp, said);
        } catch (IOException | RuntimeException failure) {
            session.close(true);
            throw failure;
        }
    }

    @Override
    public void close() {
        this.client.stop();
    }

    /** @return the SFTP status a client call failed with; a listing reports it wrapped in an unchecked exception */
    public static @NonNull SftpException refusal(@Nullable Throwable thrown) {
        SftpException refusal = thrown == null ? null : AsyncFailures.first(thrown, SftpException.class);
        assertThat(refusal).as("the call failed with an SFTP status").isNotNull();
        return refusal;
    }

    /** Asserts a sign-in was refused with the one answer SFTP gives every refused login, whatever refused it. */
    public static void refusedAtSignIn(@Nullable Throwable thrown, @NonNull String step) {
        assertThat(thrown).as(step + ": refused").isNotNull();
        List<String> messages = new ArrayList<>();
        for (Throwable cause = thrown; cause != null; cause = cause.getCause()) {
            messages.add(String.valueOf(cause.getMessage()));
        }
        assertThat(messages).as(step + ": with the uniform refusal")
            .anyMatch(message -> message.contains("No more authentication methods available"));
    }

    /** @return the entry names of a directory, without "." and ".." */
    public static @NonNull List<String> names(@NonNull SftpClient sftp, @NonNull String path) throws IOException {
        List<String> names = new ArrayList<>();
        for (SftpClient.DirEntry entry : sftp.readDir(path)) {
            if (!".".equals(entry.getFilename()) && !"..".equals(entry.getFilename())) {
                names.add(entry.getFilename());
            }
        }
        return names;
    }

    public static @NonNull String readText(@NonNull SftpClient sftp, @NonNull String path) throws IOException {
        return new String(readBytes(sftp, path), StandardCharsets.UTF_8);
    }

    public static byte @NonNull [] readBytes(@NonNull SftpClient sftp, @NonNull String path) throws IOException {
        try (InputStream in = sftp.read(path)) {
            return in.readAllBytes();
        }
    }

    public static void writeBytes(@NonNull SftpClient sftp, @NonNull String path, byte @NonNull [] content)
        throws IOException {
        try (OutputStream out = sftp.write(path)) {
            out.write(content);
        }
    }

    /** One signed-in client connection with its SFTP channel, and the lines the server said on its stderr. */
    public record Connection(@NonNull ClientSession session, @NonNull SftpClient sftp, @NonNull List<String> said)
        implements AutoCloseable {
        @Override
        public void close() throws IOException {
            try {
                this.sftp.close();
            } catch (IOException ended) {
                // The server already ended the session.
            }
            this.session.close(true);
        }
    }
}
