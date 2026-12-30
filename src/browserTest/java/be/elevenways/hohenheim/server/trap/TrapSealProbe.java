package be.elevenways.hohenheim.server.trap;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;

/**
 * Stands in for two mains of {@link SshTrapSealLiveTest}'s jar. Asked {@code --ssh-trap-door} it answers as
 * Hohenheim's offline command would, from a file of the test. Started in the trap's own unit in the trap's place it
 * tries everything the unit forbids, and writes what came of each try to the spool.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class TrapSealProbe {

    private static final int PATIENCE = 1500;

    private TrapSealProbe() {
    }

    /** One try. */
    @FunctionalInterface
    private interface Try {
        void run() throws Exception;
    }

    public static void main(String[] args) throws Exception {
        if (args[0].equals("--ssh-trap-door")) {
            Path answer = Path.of("/opt/hohenheim/answer");
            if (!Files.exists(answer)) {
                System.err.println("this server is no trap");
                System.exit(1);
            }
            System.out.print("a line of a log\n" + Files.readString(answer));
            return;
        }
        // The trap's own three arguments, then the machine outside and a port that listens there.
        Path spool = Path.of(args[2]);
        String outside = args[3];
        int port = Integer.parseInt(args[4]);
        Path report = spool.resolve("probe.txt");
        Files.deleteIfExists(report);

        tries(report, "write its own spool", () -> Files.writeString(spool.resolve("own"), "x"));
        for (String program : new String[] {"/bin/sh", "/usr/bin/id", System.getProperty("java.home") + "/bin/java"}) {
            tries(report, "start " + program, () -> starts(program));
        }
        Path own = spool.resolve("program");
        Files.writeString(own, "#!/bin/sh\necho hi\n");
        own.toFile().setExecutable(true);
        tries(report, "start its own file", () -> starts(own.toString()));
        tries(report, "connect outside", () -> connects(outside, port));
        tries(report, "connect here", () -> connects("127.0.0.1", port));
        tries(report, "send a datagram", () -> {
            try (DatagramSocket socket = new DatagramSocket()) {
                socket.send(new DatagramPacket(new byte[1], 1, InetAddress.getByName(outside), port));
            }
        });
        for (String place : new String[] {"/x", "/etc/x", "/usr/x", "/dev/x", "/trap.jar", "/door"}) {
            tries(report, "write " + place, () -> Files.writeString(Path.of(place), "x", StandardOpenOption.CREATE));
        }
        for (String place : new String[] {"/etc/passwd", "/opt/hohenheim", "/home", "/var/lib/hohenheim-trap",
            "/usr/bin"}) {
            tries(report, "read " + place, () -> {
                if (!Files.exists(Path.of(place))) {
                    throw new IOException("nothing there");
                }
            });
        }
        Files.writeString(report, "done\n", StandardOpenOption.APPEND);
        // The unit stays up, as the trap does.
        TimeUnit.HOURS.sleep(1);
    }

    private static void starts(@NonNull String program) throws Exception {
        new ProcessBuilder(program, "-version").start().waitFor();
    }

    private static void connects(@NonNull String host, int port) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), PATIENCE);
        }
    }

    private static void tries(@NonNull Path report, @NonNull String what, @NonNull Try each) throws IOException {
        String came;
        try {
            each.run();
            came = "DONE";
        } catch (Exception refused) {
            came = "refused: " + refused;
        }
        Files.write(report, (what + ": " + came.replace('\n', ' ') + "\n").getBytes(StandardCharsets.UTF_8),
            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
}
