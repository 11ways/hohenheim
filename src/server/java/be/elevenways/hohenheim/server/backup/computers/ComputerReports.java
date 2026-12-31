package be.elevenways.hohenheim.server.backup.computers;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupConnectionModel.Told;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.backup.borg.BorgPlaceServe;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.sftp.server.SshChannel;
import be.elevenways.zenit.sftp.server.SshProgram;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * What a computer that backs up here tells of itself, over the connection its backups come by and with the same key:
 * {@code hohenheim-tell WHAT}, a line {@code NAME=VALUE} for each figure as its input.
 *
 * AIDEV-NOTE: what it tells is never proof. A backup it calls finished counts only where Hohenheim saw one arrive, and
 * it is told so: then it makes the backup again. No name of a file is asked, and none is kept.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class ComputerReports implements SshProgram {

    private static final String COMMAND = "hohenheim-tell ";

    /**
     * May a backup be made now. A yes carries what the computer is to know: how many backups it keeps, and the word
     * of the last time its place was put back.
     */
    private static final String ASK = "ask";

    /** May its backups be read now: a full place still gives them back. */
    private static final String LOOK = "look";

    /** It removed old backups by its keep rules, over the connection before this one. */
    private static final String THINNED = "thinned";

    /** It read the list of files of its newest backup back. */
    private static final String OPENED = "opened";

    /** Somebody saved the passphrase. */
    private static final String SAVED = "saved";

    /** The answers the program on the computer knows beside 0 (hohenheim-backup.sh). */
    private static final int UNSEEN = 1;
    private static final int LATER = 75;
    private static final int FULL = 76;
    private static final int ENDED = 77;

    /** Far more than the few figures of a report. */
    private static final int MOST_BYTES = 4096;

    private final int instanceId;
    private final String what;
    private final boolean onlyFiles;
    private final Supplier<BorgPlaceServe.Admission> admission;
    private final Function<Microcopy, String> say;
    private final @Nullable String address;

    /**
     * @param onlyFiles whether it only gets files back: it has nothing to tell of the place's backups
     * @param admission whether the place takes a backup now, asked when the computer asks
     */
    ComputerReports(int instanceId, @NonNull String command, boolean onlyFiles, @NonNull Supplier<BorgPlaceServe.Admission> admission,
                    @NonNull Function<Microcopy, String> say, @Nullable String address) {
        this.instanceId = instanceId;
        this.what = command.substring(COMMAND.length()).strip();
        this.onlyFiles = onlyFiles;
        this.admission = admission;
        this.say = say;
        this.address = address;
    }

    /** @return whether a command is such a report, and not Borg's */
    static boolean isReport(@NonNull String command) {
        return command.startsWith(COMMAND);
    }

    /** @return what answers a computer whose key was ended: it stops asking */
    static @NonNull SshProgram ended(@NonNull String words) {
        return channel -> answer(channel, words, ENDED);
    }

    @Override
    public int run(@NonNull SshChannel channel) throws IOException {
        Map<String, String> figures = new HashMap<>();
        for (String line : new String(channel.in().readNBytes(MOST_BYTES), StandardCharsets.UTF_8).split("\n")) {
            int equals = line.indexOf('=');
            if (equals > 0) {
                figures.put(line.substring(0, equals), line.substring(equals + 1).strip());
            }
        }
        if (ASK.equals(this.what) || LOOK.equals(this.what)) {
            if (this.admission.get() instanceof BorgPlaceServe.Admission.Refused refused) {
                return answer(channel, this.say.apply(refused.words()), LATER);
            }
            String[] told = new String[1];
            boolean[] full = new boolean[1];
            asSystem(() -> {
                full[0] = ASK.equals(this.what) && ComputerBackups.refusedAsFull(this.instanceId, this.address);
                told[0] = ComputerBackups.toldOfPlace(this.instanceId);
            });
            return full[0] ? answer(channel, told[0] + "\n" + this.say.apply(ComputerBackups.words("refused_full")), FULL)
                : answer(channel, told[0], 0);
        }
        if (SAVED.equals(this.what)) {
            asSystem(() -> ComputerConnectLinks.saved(this.instanceId));
            return 0;
        }
        if (this.onlyFiles) {
            return UNSEEN;
        }
        if (THINNED.equals(this.what)) {
            asSystem(() -> ComputerBackups.thinned(this.instanceId, RawValues.parsedInt(figures.get("removed"))));
            return 0;
        }
        if (OPENED.equals(this.what)) {
            asSystem(() -> ComputerBackups.opened(this.instanceId));
            return 0;
        }
        Told told = Told.ofToken(this.what);
        if (told == null) {
            return UNSEEN;
        }
        Integer seconds = RawValues.parsedInt(figures.get("seconds"));
        boolean[] seen = new boolean[1];
        asSystem(() -> seen[0] = ComputerBackups.told(this.instanceId, told, RawValues.parsedInt(figures.get("files")),
            Duration.ofSeconds(seconds == null ? 0 : Math.max(0, seconds)), this.address));
        return seen[0] ? 0 : UNSEEN;
    }

    private static int answer(@NonNull SshChannel channel, @NonNull String words, int status) throws IOException {
        channel.out().write((words + "\n").getBytes(StandardCharsets.UTF_8));
        channel.out().flush();
        return status;
    }

    private static void asSystem(@NonNull Runnable body) {
        ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.COMPUTER_BACKUPS, body);
    }
}
