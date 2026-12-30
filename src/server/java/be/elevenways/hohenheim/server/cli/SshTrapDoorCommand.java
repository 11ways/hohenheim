package be.elevenways.hohenheim.server.cli;

import be.elevenways.hohenheim.server.security.SshTrapPlace;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.setting.ContentLocales;
import be.elevenways.zenit.server.cli.OfflineCommand;
import be.elevenways.zenit.server.cli.OfflineCommandContext;
import be.elevenways.zenit.server.cli.OfflineCommandException;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * Says whether this server is an SSH trap and, when it is, what the trap is told ({@code --ssh-trap-door}): the lines
 * of its door file ({@code TrapDoor}); a refusal says why not.
 *
 * AIDEV-NOTE: the door program tools/install-host.sh writes asks this before every start of the trap and starts none
 * without the whole answer, so nothing but {@link SshTrapPlace} opens the trap. It only reads.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SshTrapDoorCommand implements OfflineCommand {

    public static final String FLAG = "--ssh-trap-door";

    @Override
    public @NonNull String flag() {
        return FLAG;
    }

    @Override
    public @NonNull String describe() {
        return "print what the SSH trap of this server is told before it starts (its port and the addresses it takes no"
            + " connection from), or refuse when this server is no trap (read only)";
    }

    @Override
    public void run(@NonNull OfflineCommandContext context) {
        Microcopy refusal = SshTrapPlace.refusal();
        if (refusal != null) {
            throw new OfflineCommandException(ContentLocales.forSender(refusal, null));
        }
        SshTrapPlace.door().lines().forEach(context::print);
    }
}
