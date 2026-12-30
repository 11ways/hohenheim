package be.elevenways.hohenheim.server.host.system;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Whether a machine that started anew had been shut down before, by what its own journal holds of the start before:
 * one that was not (its power went, it froze, it was reset) is told to the administrators, once per start.
 *
 * AIDEV-NOTE: systemd writes the target it goes down to as its last words, which reach the disk of a machine that is
 * shut down (seen on Gobelijn, 2026-12-16 beside the power cut of 2026-12-30). Its last lines are what is judged, and
 * only when there are any: a journal that is not kept, or not readable for this account, says nothing of how the
 * machine stopped, and then nothing is told.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class MachineStops {

    /** What the question holds and no other does. */
    static final String READ = "_BOOT_ID=";

    private static final int READ_SECONDS = 30;

    /** A line of systemd itself that only a machine being shut down writes. */
    private static final Pattern GOES_DOWN = Pattern.compile("^one \\S+ \\S+ (systemd|systemd-shutdown)\\[1]: "
        + "(Reached target (shutdown|reboot|poweroff|halt|kexec|soft-reboot|final)\\.target"
        + "|Reached target (System )?(Shutdown|Reboot|Power-Off|Power Off|Halt|Final Step)|Shutting down\\.).*");

    private static final Pattern LAST = Pattern.compile("^last (\\d+(\\.\\d+)?) .*");
    private static final Pattern UP = Pattern.compile("^up (\\d+)$");

    private MachineStops() {
    }

    /** How a start of a machine ended: its last sign of life, and when the machine was up again. */
    record Cut(@NonNull Instant last, @NonNull Instant up) {
    }

    /**
     * Tells the administrators of a machine that stopped without being shut down.
     *
     * @param before the id of the start that ended
     * @param reason why the machine says it reset
     */
    static void judge(@NonNull Row server, @NonNull String before, @NonNull Microcopy reason) {
        String name = server.get(HostModel.NAME);
        try {
            HostShell.Result answer = HostShell.forHost(server).run(question(before), READ_SECONDS);
            if (!answer.ok()) {
                Blast.log("SERVER: how the start before of", name, "ended is not known: its journal was not read");
                return;
            }
            Cut cut = cutOf(answer.text());
            if (cut != null) {
                Blast.log("SERVER:", name, "went down at", cut.last(), "without being shut down, and was back at",
                    cut.up());
                Alerts.trySend(NotificationEvents.SERVER_CUT_OFF,
                    Alerts.about(HostModel.MODEL_ID, server.get(HostModel.ID) + "/" + before),
                    HohenheimMicrocopy.ALERT.of("server_cut_off_subject").withArg("host", name),
                    HohenheimMicrocopy.ALERT.of("server_cut_off_body").withArg("last", cut.last())
                        .withArg("up", cut.up()).withArg("reason", reason));
            }
        } catch (RuntimeException unread) {
            Blast.log("SERVER: how the start before of", name, "ended could not be read -", unread.getMessage());
        }
    }

    /** The last lines of systemd in that start, its very last line, and the moment of the present start. */
    private static @NonNull String question(@NonNull String before) {
        String journal = "journalctl -q --no-pager -o short-unix " + READ + before.replace("-", "");
        return journal + " _PID=1 -n 50 2>/dev/null | sed 's/^/one /'; " + journal
            + " -n 1 2>/dev/null | sed 's/^/last /'; sed -n 's/^btime /up /p' /proc/stat";
    }

    /** @return the end the answer establishes to be no shutdown; null for a shutdown, and where it is not known */
    static @Nullable Cut cutOf(@NonNull String answer) {
        boolean heard = false;
        Instant last = null;
        Instant up = null;
        for (String line : answer.lines().toList()) {
            if (GOES_DOWN.matcher(line).matches()) {
                return null;
            }
            heard |= line.startsWith("one ");
            Matcher sign = LAST.matcher(line);
            Matcher start = UP.matcher(line);
            if (sign.matches()) {
                last = Instant.ofEpochMilli(new BigDecimal(sign.group(1)).movePointRight(3).longValue());
            } else if (start.matches()) {
                up = Instant.ofEpochSecond(Long.parseLong(start.group(1)));
            }
        }
        return heard && last != null && up != null && !up.isBefore(last) ? new Cut(last, up) : null;
    }
}
