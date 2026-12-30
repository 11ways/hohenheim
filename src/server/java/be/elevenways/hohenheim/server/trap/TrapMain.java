package be.elevenways.hohenheim.server.trap;

import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.net.IpRangeSet;
import be.elevenways.zenit.sftp.server.SshHost;
import be.elevenways.zenit.sftp.server.SshHostConfig;
import be.elevenways.zenit.sftp.server.SshHostKey;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;

/**
 * The trap's own process: a pretend SSH server that writes down what guessers do. It has no settings, no database
 * and no word with Hohenheim but three folders: the door file it reads ({@link TrapDoor}), its state and the spool
 * it writes ({@link TrapSpool}).
 *
 * AIDEV-NOTE: run by the unit tools/install-host.sh writes, as its own user in a root of its own, from the same jar
 * as Hohenheim. It prints only fixed words of its own: never a name, address or line of whoever connected.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class TrapMain {

    /** What a client is told runs here: the version of the made-up machine, never one of ours. */
    private static final String SERVER_VERSION = "OpenSSH_9.2p1 Debian-2+deb12u3";

    /** Open connections, signed in or not. */
    private static final int CONNECTIONS = 200;
    private static final int CHANNELS = 4;
    private static final int CHANNEL_BUFFER = 256 * 1024;
    private static final int TRIES = 6;
    private static final Duration SIGN_IN_WITHIN = Duration.ofSeconds(60);
    private static final long AN_HOUR = Duration.ofHours(1).toMillis();

    private static final PrintStream OUT = System.out;

    private TrapMain() {
    }

    /** @param args the door file, the state folder and the spool folder */
    public static void main(String[] args) throws Exception {
        if (args.length != 3) {
            say("needs the door file, the state folder and the spool folder");
            System.exit(2);
        }
        Running running;
        try {
            TrapDoor door = TrapDoor.read(Path.of(args[0]));
            running = start(null, door.port(), door.ranges(), Path.of(args[1]), Path.of(args[2]),
                TrapLimits.DESIGNED);
        } catch (IOException | GeneralSecurityException | RuntimeException failure) {
            say("does not start: " + failure);
            System.exit(1);
            return;
        }
        say("listens on port " + running.port());
        new CountDownLatch(1).await();
    }

    /** Says a line of the trap's own words, for the unit's journal. */
    static void say(@NonNull String words) {
        OUT.println("trap: " + words);
    }

    /** A listening trap. */
    record Running(@NonNull SshHost host, @NonNull TrapSpool spool, @NonNull JobRunner clock) {

        int port() {
            return this.host.port();
        }

        void stop() throws IOException {
            this.host.stop();
            this.clock.shutdownNow();
            this.spool.close();
        }
    }

    /**
     * @param bind the address to listen on, null for every address
     * @param port the port, 0 for an ephemeral one
     * @param own  the addresses no connection is taken from
     */
    static @NonNull Running start(@Nullable String bind, int port, @NonNull IpRangeSet own, @NonNull Path state,
                                  @NonNull Path spoolFolder, @NonNull TrapLimits limits)
            throws IOException, GeneralSecurityException {
        if (!Files.isDirectory(state) || !Files.isDirectory(spoolFolder)) {
            throw new IOException("the state or the spool folder is missing");
        }
        TrapSpool spool = new TrapSpool(spoolFolder, limits);
        JobRunner clock = JobRunner.create("trap-clock", JobRunner.CallerContext.DETACHED);
        TrapService service = new TrapService(new TrapVisitors(state, limits), spool, limits, own, clock);
        SshHost host = SshHost.on(new SshHostConfig(bind, port, SERVER_VERSION, CONNECTIONS, CHANNELS,
                CHANNEL_BUFFER, TRIES, SIGN_IN_WITHIN, limits.sessionLasts()))
            .hostKey(SshHostKey.ofFile(state.resolve("host-key")))
            .service(service)
            .start();
        clock.scheduleRepeating(() -> {
            try {
                spool.forget();
            } catch (IOException failure) {
                say("what is too old could not be removed");
            }
        }, AN_HOUR);
        return new Running(host, spool, clock);
    }
}
