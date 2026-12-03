package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.zenit.common.routing.RouteTarget;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * An app's live console as {@code hohenheim:cms/live-console} draws it on every page that shows it (its Console tab, a
 * game server's Play tab, and a linked server's app's page on its master): the output terminal fed by the console
 * channel and, for a plain console, its command line.
 *
 * @param running      whether the workload runs (or starts), the only time there is output to follow
 * @param interactive  whether the console is a pseudo-terminal taking keystrokes ({@link ConsoleKind#interactive()})
 * @param stopCommand  the console line that stops it, empty for none
 * @param lastLines    while it does not run, the last lines its console printed, empty for none kept
 * @param channel      the console channel's id ({@code HohenheimChannels.INSTANCE_CONSOLE}), which the terminal opens
 * @param subject      the app's key the channel is opened with: its id here, a linked server's app's key among every
 *                     server's, whose console that server streams through this one
 * @param target       the placed console operation's invoke the command line posts to
 * @param confirmParam the confirmation proof's field name
 * @param confirmProof the proof the operation's dialog would post
 * @param returnParam  the return target's field name, which a common template cannot read from the server
 * @param returnUrl    the page the command line lands back on
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record LiveConsoleView(
    boolean running,
    boolean interactive,
    @NonNull String stopCommand,
    @NonNull String lastLines,
    @NonNull String channel,
    @NonNull String subject,
    @NonNull RouteTarget target,
    @NonNull String confirmParam,
    @NonNull String confirmProof,
    @NonNull String returnParam,
    @NonNull String returnUrl
) {
}
