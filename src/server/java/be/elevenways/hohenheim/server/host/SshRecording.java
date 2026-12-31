package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.HohenheimRoles.Role;
import be.elevenways.hohenheim.server.cluster.SshRecordLink;
import be.elevenways.hohenheim.server.security.SshRecorder;
import be.elevenways.hohenheim.server.security.SshRecords;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.util.BlastCollection;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * The recorder of what is started after an SSH sign-in on the machine this Hohenheim runs on: asked for each minute as
 * the setting has it, through the helper, which runs Debian's auditd in a unit of ours. {@link SshRecorder} reads what
 * it writes.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SshRecording {

    private static final PrivilegedHelper.Verb VERB = PrivilegedHelper.Verb.SSH_RECORDING;
    private static final int ASK_SECONDS = 60;

    /** How long an install that failed is let be. */
    private static final Duration INSTALL_AGAIN = Duration.ofHours(1);

    /** How the recording of a server stands; stored and sent by its token. */
    public enum Standing {
        ON(false),
        OFF(false),
        /** It should run and does not. */
        STOPPED(true),
        /** It was found stopped or without its rules, and runs again: what happened meanwhile is not known. */
        AGAIN(true),
        /** The kernel dropped records, or a file went before it was read. */
        LOST(true),
        /** It runs, yet said nothing of somebody whom sshd's own log says signed in. */
        BLIND(true),
        /** No SSH server here. */
        NONE(false),
        /** The machine is a container, whose programs only its host's kernel tells. */
        CONTAINED(true),
        /** auditd is not there and could not be installed. */
        MISSING(true),
        /** Another audit daemon runs here, which is let be. */
        TAKEN(true),
        /** A copy alone: its server says nothing more, while its link answers. */
        SILENT(true);

        private final boolean trouble;

        Standing(boolean trouble) {
            this.trouble = trouble;
        }

        /** @return whether what is started is not, or not all, known because of it */
        public boolean trouble() {
            return this.trouble;
        }

        /** @return whether it is over by the time it is said: the recorder runs, and a gap is behind it */
        public boolean passed() {
            return this == AGAIN || this == LOST;
        }

        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }

        public static @Nullable Standing of(@Nullable Object token) {
            return BlastCollection.first(values(), standing -> standing.token().equals(token));
        }
    }

    private static @Nullable Instant installedAt;

    private SshRecording() {
    }

    /** @return whether what is started after a sign-in here is to be recorded */
    public static boolean wanted() {
        return HohenheimSettings.isOn(HohenheimSettings.Security.SSH_RECORDING)
            && HohenheimSettings.isOn(HohenheimSettings.Security.SSH_WATCH_ENABLED)
            && HohenheimRoles.enabled(Role.FIREWALL);
    }

    /** Makes the recorder as it was chosen, on the record this machine is driven through and no other. */
    public static synchronized void settle(@NonNull Row server, @NonNull Instant at) {
        if (!ServerPrograms.isController(server) || !MemoryGuard.watches(server)) {
            return;
        }
        SshRecords.INSTANCE.settle(at);
        boolean wanted = wanted();
        Standing before = SshRecords.INSTANCE.standing();
        if (!wanted && (before == null || before == Standing.OFF)) {
            SshRecordLink.INSTANCE.wakeWhereOwed();
            return;
        }
        HostShell shell = HostShell.forHost(server);
        boolean ran = before != null && before != Standing.OFF;
        Standing now = answered(server, shell, wanted ? "on" : "off", ran);
        if (now == Standing.MISSING && (installedAt == null || !at.isBefore(installedAt.plus(INSTALL_AGAIN)))) {
            installedAt = at;
            ServerProgramInstall.Done done = ServerProgramInstall.run(shell, List.of(ServerPrograms.AUDITD.command()));
            now = done.complete() ? answered(server, shell, "on", ran) : now;
        }
        if (now == null || Thread.currentThread().isInterrupted()) {
            return;   // the helper did not answer: how it stands is not known, and what is written is read on
        }
        if (now == Standing.ON || now == Standing.AGAIN || now == Standing.LOST) {
            SshRecorder.INSTANCE.start();
        } else {
            SshRecorder.INSTANCE.stop();
        }
        SshRecords.INSTANCE.stands(now);
    }

    /** @return how it stands, asked once more where the change itself was not answered; null for not known */
    private static @Nullable Standing answered(@NonNull Row server, @NonNull HostShell shell, @NonNull String verb,
                                               boolean ran) {
        Standing said = asked(server, shell, verb, ran);
        Standing left = said == null ? asked(server, shell, "state", ran) : said;
        return said == null && verb.equals("on") && left == Standing.OFF ? Standing.STOPPED : left;
    }

    private static @Nullable Standing asked(@NonNull Row server, @NonNull HostShell shell, @NonNull String verb,
                                           boolean ran) {
        HostShell.Result result = shell.run(PrivilegedHelper.throughHelper(shell, VERB, verb), ASK_SECONDS);
        HelperRefusals.heard(server, VERB, result.ok() ? null : result.text());
        Standing said = result.ok() ? standingIn(result.text()) : null;
        if (said == null) {
            Blast.log("SSH RECORDING:", PrivilegedHelper.saidBy(result.text()));
            return null;
        }
        boolean dropped = SshRecords.INSTANCE.dropped(droppedIn(result.text()), ran);
        return dropped && said == Standing.ON ? Standing.LOST : said;
    }

    static @Nullable Standing standingIn(@NonNull String text) {
        Standing said = null;
        boolean again = false;
        for (String line : text.lines().map(String::trim).toList()) {
            again |= line.equals("again");
            if (line.startsWith("recording ")) {
                said = Standing.of(line.split(" ")[1]);
            }
        }
        return again && said == Standing.ON ? Standing.AGAIN : said;
    }

    static long droppedIn(@NonNull String text) {
        return text.lines().map(String::trim).filter(line -> line.matches("lost \\d{1,15}"))
            .mapToLong(line -> Long.parseLong(line.substring(5))).findFirst().orElse(0);
    }
}
