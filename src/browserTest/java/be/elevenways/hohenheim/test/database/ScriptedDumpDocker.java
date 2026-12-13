package be.elevenways.hohenheim.test.database;

import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.DockerTransport;

import be.elevenways.hohenheim.server.util.StreamRead;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * A docker whose exec "succeeds", answers {@code stat} with the scripted dump's size, records every command with its
 * env, and serves the scripted bytes from any path: a managed-database dump's capture lanes without a daemon.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class ScriptedDumpDocker extends DockerClient {

    final List<List<String>> commands = new ArrayList<>();
    final List<List<String>> envs = new ArrayList<>();
    final List<String> fetched = new ArrayList<>();
    private final byte[] dumpBytes;
    ExecResult restoreResult = new ExecResult(0, "", "");

    ScriptedDumpDocker(byte[] dumpBytes) {
        super((DockerTransport) null);
        this.dumpBytes = dumpBytes;
    }

    @Override
    public ExecResult execWithStdin(String containerId, List<String> command, List<String> env,
                                    InputStream in) throws IOException {
        this.commands.add(List.copyOf(command));
        this.envs.add(List.copyOf(env));
        in.transferTo(OutputStream.nullOutputStream());
        return this.restoreResult;
    }

    /** The terminal overload: every shorter one, whatever deadline it passes, lands here. */
    @Override
    public ExecResult exec(String containerId, List<String> command, List<String> env,
                           @Nullable String user, @Nullable String workdir, long timeoutMs) throws IOException {
        this.commands.add(List.copyOf(command));
        this.envs.add(List.copyOf(env));
        if (!command.isEmpty() && command.get(0).equals("stat")) {
            return new ExecResult(0, this.dumpBytes.length + "\n", "");
        }
        return new ExecResult(0, "", "");
    }

    @Override
    public <T> T readArchiveFile(String containerId, String path, long maxBytes, @NonNull StreamRead<T> reading)
            throws IOException {
        this.fetched.add(path);
        return reading.read(new ByteArrayInputStream(this.dumpBytes));
    }

    /** Streams the scripted bytes as the dump's stdout, recording the command like {@link #exec}. */
    @Override
    public ExecStreamResult execStreamed(String containerId, List<String> command, List<String> env,
                                         OutputStream out, long maxStdoutBytes) throws IOException {
        this.commands.add(List.copyOf(command));
        this.envs.add(List.copyOf(env));
        out.write(this.dumpBytes);
        return new ExecStreamResult(0, "", this.dumpBytes.length);
    }

    /** The directory argument of the {@code mkdir -m 700 <dir>} this capture ran. */
    String privateDirectory() {
        for (List<String> command : this.commands) {
            if (command.size() == 4 && command.get(0).equals("mkdir")) {
                return command.get(3);
            }
        }
        return null;
    }

    /** Whether an {@code rm -rf} removed the directory (and the legacy fixed dump paths). */
    boolean removed(String directory) {
        for (List<String> command : this.commands) {
            if (command.size() > 2 && command.get(0).equals("rm") && command.contains(directory)
                    && command.contains("/tmp/hohenheim-dump.rdb")
                    && command.contains("/tmp/hohenheim-dump.archive")) {
                return true;
            }
        }
        return false;
    }
}
