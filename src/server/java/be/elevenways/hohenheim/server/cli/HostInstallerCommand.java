package be.elevenways.hohenheim.server.cli;

import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.zenit.server.cli.OfflineCommand;
import be.elevenways.zenit.server.cli.OfflineCommandContext;
import be.elevenways.zenit.server.cli.OfflineCommandException;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Prints the host installer this jar was built with ({@code --host-installer}), so a server's helper is brought level
 * from the deployed jar alone ({@link PrivilegedHelper#levelCommand}), never from a source checkout.
 *
 * AIDEV-NOTE: the jar carries {@code tools/install-host.sh} itself (build.gradle, processServerResources): the
 * installer stays the ONE home of the helper's text, and this command only hands it out. It writes nothing; the
 * operator runs what it printed as root, so the service never replaces a root-owned file of its own accord.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class HostInstallerCommand implements OfflineCommand {

    public static final String FLAG = "--host-installer";

    /** Where the jar carries the installer. */
    public static final String RESOURCE = "hohenheim-host/install-host.sh";

    @Override
    public @NonNull String flag() {
        return FLAG;
    }

    @Override
    public @NonNull String describe() {
        return "print the host installer this jar was built with; its --helper-only installs or updates the"
            + " privileged helper and its sudoers grant";
    }

    @Override
    public @NonNull Needs needs() {
        return Needs.NOTHING;
    }

    @Override
    public void run(@NonNull OfflineCommandContext context) {
        context.print(installer());
    }

    /** @return the installer's text as this jar carries it */
    public static @NonNull String installer() {
        try (InputStream in = HostInstallerCommand.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new OfflineCommandException("This jar carries no host installer (" + RESOURCE + ")");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException unreadable) {
            throw new OfflineCommandException("The host installer in this jar could not be read: "
                + unreadable.getMessage());
        }
    }
}
