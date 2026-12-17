package be.elevenways.hohenheim.test.docker;

import be.elevenways.hohenheim.server.host.HostShell;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Removes a folder of this machine that containers of its own Docker wrote into, whoever owns what is in it.
 *
 * AIDEV-NOTE: a test whose folders a real container fills (FakeHostVolumes.realPaths: a Borg helper's extract, an app's
 * {@code chown}) leaves entries this process may not delete; left in a warm host's temp folder they end the tool's next
 * host start (EACCES, 2026-12-17). A short-lived container with only that folder bound empties it as root, and the
 * folder itself, this process's own, goes after. It runs through the Docker command line, never DockerClient:
 * ContainerHardening rightly binds nothing outside a storage area, and this is the test machine's own clean-up.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class ContainerFolderRemoval {

    /** The image the removal runs in: every Docker journey requires it already. */
    private static final String IMAGE = "alpine:latest";

    private ContainerFolderRemoval() {
    }

    /**
     * Removes the folder and everything in it; a folder that is not there is left so.
     *
     * @throws IOException when the container could not empty it or the folder could not be removed
     */
    public static void remove(@NonNull Path folder) throws IOException {
        if (!Files.exists(folder)) {
            return;
        }
        HostShell.Result emptied = HostShell.local().run("docker run --rm --network none -v "
            + HostShell.quote(folder.toAbsolutePath() + ":/gone") + " " + IMAGE
            + " sh -c 'rm -rf /gone/..?* /gone/.[!.]* /gone/*'", 120);
        if (!emptied.ok()) {
            throw new IOException("emptying " + folder + " exited " + emptied.exitCode() + ": " + emptied.text());
        }
        Files.delete(folder);
    }
}
