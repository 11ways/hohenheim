package be.elevenways.hohenheim.server.cli;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.cli.OfflineCommand;
import be.elevenways.zenit.server.cli.OfflineCommandContext;
import be.elevenways.zenit.server.cli.OfflineCommandException;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;

/**
 * Prints what levels the privileged helper of this install's own server ({@code --helper-level}): the version this
 * jar ships, the one installed, each {@code --helper-only} argument of the installer, and the page's command.
 *
 * AIDEV-NOTE: the deploy (tools/deploy-host.sh) asks the NEW jar this after its first healthy start and runs the
 * installer with exactly these arguments as root, so a deploy never leaves the helper behind. The arguments come from
 * the one builder the server's page uses ({@link PrivilegedHelperCheck#levelArguments}), read from the database the
 * server's own settings name; the command only reads (the local row is looked up, never created as
 * {@link HostModel#localHostId} would). Its lines are a contract with that script: one fact per line, {@code
 * <key> <value>}.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class HelperLevelCommand implements OfflineCommand {

    public static final String FLAG = "--helper-level";

    @Override
    public @NonNull String flag() {
        return FLAG;
    }

    @Override
    public @NonNull String describe() {
        return "print the privileged helper version this jar ships, the one installed and the installer's"
            + " --helper-only arguments that level this install's own server (read only)";
    }

    @Override
    public void run(@NonNull OfflineCommandContext context) {
        Row local;
        PrivilegedHelper.LevelArguments arguments;
        String command;
        try {
            local = Models.get(HostModel.class).findByName(HostModel.LOCAL_HOST_NAME);
            if (local == null) {
                throw new OfflineCommandException("This install's database holds no record of its own server ('"
                    + HostModel.LOCAL_HOST_NAME + "'): start the server once, then ask again.");
            }
            arguments = PrivilegedHelperCheck.levelArguments(local);
            command = PrivilegedHelperCheck.levelCommand(local);
        } catch (OfflineCommandException refused) {
            throw refused;
        } catch (RuntimeException unreadable) {
            throw new OfflineCommandException("This install's database could not be read for its own server's"
                + " record, volume root and storage areas: " + unreadable.getMessage());
        }
        int installed;
        try {
            installed = PrivilegedHelper.installedHere();
        } catch (IOException unreadable) {
            throw new OfflineCommandException("The installed helper " + PrivilegedHelper.PATH
                + " could not be read: " + unreadable.getMessage());
        }
        context.print("shipped " + PrivilegedHelper.VERSION);
        context.print("installed " + installed);
        for (String argument : arguments.argv()) {
            context.print("argument " + argument);
        }
        context.print("command " + command);
    }
}
