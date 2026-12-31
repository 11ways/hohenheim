package be.elevenways.hohenheim.server.backup.computers;

import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.ComputerConnecting;
import be.elevenways.hohenheim.model.BackupConnectLinkModel;
import be.elevenways.hohenheim.model.BackupConnectionModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.api.ApiConduits;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.model.SshKeyModel;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.http.ExternalUrls;
import be.elevenways.zenit.server.security.SecureTokens;
import be.elevenways.zenit.sftp.server.SftpCredentials;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * The line a place's page gives to connect its computer: made by a person, opened once within the hour by whoever
 * pastes it, and what came of it step by step.
 *
 * AIDEV-NOTE: the code is spent by the first request that names it, whoever makes it. What it answers with holds a
 * claim, which hands over one key and nothing else, so a line somebody else read off a screen later opens nothing.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ComputerConnectLinks {

    /** How long a line works, and then how long whoever opened it has to hand over its key: Borg is installed between. */
    private static final Duration WORKS_FOR = Duration.ofHours(1);

    /** Twelve letters of 21: 52 bits, for an hour, behind a limit per address. */
    private static final int CODE_LETTERS = 12;

    /** How long a line is remembered: its page tells of the last one alone. */
    private static final Duration REMEMBERED = Duration.ofDays(30);

    private static final String SHELL_SCRIPT = "text/x-shellscript; charset=utf-8";

    private ComputerConnectLinks() {
    }

    /** Answers the two requests of a line; called once by HohenheimHandlers. */
    public static void init() {
        HohenheimEndpoints.CONNECT_SCRIPT.setHandler(conduit -> {
            // A line that opens nothing is answered with a script that says so: of an error status curl shows a number.
            conduit.setResponseHeader("Cache-Control", "no-store");
            conduit.endWithContentType(SHELL_SCRIPT, asSystem(() -> open(
                conduit.getParameter(HohenheimEndpoints.CONNECT_CODE), conduit)));
            return null;
        });
        HohenheimEndpoints.CONNECT_KEY.setHandler(conduit -> {
            boolean taken = asSystem(() -> claim(ApiConduits.formValue(conduit, "claim"),
                ApiConduits.formValue(conduit, "public_key")));
            if (!taken) {
                conduit.setResponseStatus(403);
            }
            conduit.endWithContentType("text/plain; charset=utf-8", taken ? "ok\n" : "");
            return null;
        });
    }

    /** @return whether this Hohenheim has an address a line can name */
    public static boolean isPossible() {
        return ExternalUrls.configuredBase() != null;
    }

    /**
     * Makes a new line for a place; the one it had stops working.
     *
     * @param account whose key the computer's becomes
     * @return what to paste
     */
    public static @NonNull String make(@NonNull Row place, @NonNull UUID account) {
        return make(place, account, false);
    }

    /**
     * @param onlyFiles whether the computer it is pasted on only gets files back, for {@link ComputerBackups#FILES_FOR},
     *                  beside the place's own computer, or becomes that one
     */
    public static @NonNull String make(@NonNull Row place, @NonNull UUID account, boolean onlyFiles) {
        if (!isPossible()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("computer_line_no_address"));
        }
        int instanceId = place.get(InstanceModel.ID);
        Instant now = Now.instant();
        String code = SecureTokens.shortCode(CODE_LETTERS);
        BackupConnectLinkModel links = Models.get(BackupConnectLinkModel.class);
        links.getResolvedDatasource().withTransaction(tx -> {
            links.find().where(BackupConnectLinkModel.INSTANCE_ID.eq(instanceId))
                .where(BackupConnectLinkModel.KEY_AT.isNull()).delete();
            links.find().where(BackupConnectLinkModel.MADE_AT.lt(now.minus(REMEMBERED))).delete();
            Row link = links.createEmptyRow();
            link.set(BackupConnectLinkModel.INSTANCE_ID, instanceId);
            link.set(BackupConnectLinkModel.CODE, code);
            link.set(BackupConnectLinkModel.CODE_HASH, SecureTokens.sha256Hex(code));
            link.set(BackupConnectLinkModel.MADE_BY, account);
            link.set(BackupConnectLinkModel.ONLY_FILES, onlyFiles);
            link.set(BackupConnectLinkModel.MADE_AT, now);
            link.set(BackupConnectLinkModel.EXPIRES_AT, now.plus(WORKS_FOR));
            links.save(link);
        });
        return lineOf(code);
    }

    /** @return the line of a code, its letters in fours */
    private static @NonNull String lineOf(@NonNull String code) {
        String spelled = code.substring(0, 4) + "-" + code.substring(4, 8) + "-" + code.substring(8);
        return "curl -fsS " + ExternalUrls.requireBase() + HohenheimEndpoints.CONNECT_SCRIPT
            .with(HohenheimEndpoints.CONNECT_CODE, spelled).toUrl() + " | sh";
    }

    /** Spends a code. @return the script it answers with */
    private static @NonNull String open(@Nullable String typed, @NonNull Conduit conduit) {
        String code = SecureTokens.readShortCode(typed, CODE_LETTERS);
        BackupConnectLinkModel links = Models.get(BackupConnectLinkModel.class);
        Row link = code == null ? null : links.find()
            .where(BackupConnectLinkModel.CODE_HASH.eq(SecureTokens.sha256Hex(code))).first();
        Instant now = Now.instant();
        String panel = ExternalUrls.configuredBase();
        Row place = link == null ? null
            : Models.get(InstanceModel.class).findById(link.get(BackupConnectLinkModel.INSTANCE_ID));
        if (place == null || panel == null || !ComputerBackupsKind.isPlace(place)) {
            return ComputerScript.refusal(ComputerBackups.words("line_dead"), conduit.getLocales());
        }
        LocaleChain locales = localesOf(link.get(BackupConnectLinkModel.MADE_BY));
        if (!HohenheimSftp.takesComputers()) {
            return ComputerScript.refusal(ComputerBackups.words("refused_server_off"), locales);
        }
        String claim = SecureTokens.randomToken();
        // Two that come at once: the row says who was first.
        int opened = links.find().where(BackupConnectLinkModel.ID.eq(link.get(BackupConnectLinkModel.ID)))
            .where(BackupConnectLinkModel.OPENED_AT.isNull()).where(BackupConnectLinkModel.EXPIRES_AT.gt(now))
            .assign(BackupConnectLinkModel.OPENED_AT, now)
            .assign(BackupConnectLinkModel.OPENED_FROM, conduit.getRemoteIp())
            .assign(BackupConnectLinkModel.CODE, null)
            .assign(BackupConnectLinkModel.CLAIM_HASH, SecureTokens.sha256Hex(claim)).updateAll();
        if (opened != 1) {
            return ComputerScript.refusal(ComputerBackups.words("line_dead"), locales);
        }
        return ComputerScript.of(place, claim, panel, ComputerBackups.begun(place.get(InstanceModel.ID)),
            onlyFiles(link), locales);
    }

    /** Spends a claim. @return whether the place has the key now */
    private static boolean claim(@NonNull String claim, @NonNull String publicKey) {
        BackupConnectLinkModel links = Models.get(BackupConnectLinkModel.class);
        Row link = claim.isBlank() ? null : links.find()
            .where(BackupConnectLinkModel.CLAIM_HASH.eq(SecureTokens.sha256Hex(claim)))
            .where(BackupConnectLinkModel.OPENED_AT.gt(Now.instant().minus(WORKS_FOR))).first();
        Row place = link == null ? null
            : Models.get(InstanceModel.class).findById(link.get(BackupConnectLinkModel.INSTANCE_ID));
        if (place == null) {
            return false;
        }
        AtomicBoolean taken = new AtomicBoolean();
        try {
            // In one: a new line made meanwhile removes this one before its key is there, or not at all.
            links.getResolvedDatasource().withTransaction(tx -> {
                if (links.find().where(BackupConnectLinkModel.ID.eq(link.get(BackupConnectLinkModel.ID)))
                        .where(BackupConnectLinkModel.CLAIM_HASH.isNotNull())
                        .assign(BackupConnectLinkModel.CLAIM_HASH, null)
                        .assign(BackupConnectLinkModel.KEY_AT, Now.instant()).updateAll() == 1) {
                    if (onlyFiles(link)) {
                        ComputerBackups.letIn(place, link.get(BackupConnectLinkModel.MADE_BY), publicKey);
                    } else {
                        ComputerBackups.connect(place, link.get(BackupConnectLinkModel.MADE_BY), publicKey, true);
                    }
                    taken.set(true);
                }
            });
        } catch (Violations refused) {
            return false;
        }
        return taken.get();
    }

    /** Records that the computer of a place said its passphrase was saved. */
    static void saved(int instanceId) {
        Row link = latestOf(instanceId);
        if (link != null && link.get(BackupConnectLinkModel.KEY_AT) != null
                && link.get(BackupConnectLinkModel.SAVED_AT) == null) {
            link.set(BackupConnectLinkModel.SAVED_AT, Now.instant());
            Models.get(BackupConnectLinkModel.class).save(link);
        }
    }

    /** Forgets the lines of a place that is gone. */
    static void forget(int instanceId) {
        Models.get(BackupConnectLinkModel.class).find().where(BackupConnectLinkModel.INSTANCE_ID.eq(instanceId)).delete();
    }

    private static boolean onlyFiles(@NonNull Row link) {
        return Boolean.TRUE.equals(link.get(BackupConnectLinkModel.ONLY_FILES));
    }

    private static @Nullable Row latestOf(int instanceId) {
        return Models.get(BackupConnectLinkModel.class).find()
            .where(BackupConnectLinkModel.INSTANCE_ID.eq(instanceId))
            .orderBy(BackupConnectLinkModel.ID, SortOrder.DESC).first();
    }

    /** @return the first backup both sides call finished since a line's key came, null while there is none */
    private static @Nullable Row firstSince(int instanceId, @NonNull Instant keyAt) {
        return Models.get(BackupConnectionModel.class).find().where(BackupConnectionModel.INSTANCE_ID.eq(instanceId))
            .where(BackupConnectionModel.BEGAN_AT.gte(keyAt))
            .where(BackupConnectionModel.OUTCOME.eq(BackupConnectionModel.Outcome.SERVED.token()))
            .where(BackupConnectionModel.TOLD.in(List.of(BackupConnectionModel.Told.FINISHED.token(),
                BackupConnectionModel.Told.UNREAD.token())))
            .orderBy(BackupConnectionModel.ID, SortOrder.ASC).first();
    }

    /** @return whether the page of a place still follows how its computer is being connected */
    static boolean runs(int instanceId) {
        Row link = latestOf(instanceId);
        Instant keyAt = link == null ? null : link.get(BackupConnectLinkModel.KEY_AT);
        return link != null && (keyAt == null ? !over(link) : onlyFiles(link)
            ? link.get(BackupConnectLinkModel.SAVED_AT) == null : firstSince(instanceId, keyAt) == null);
    }

    /** @return whether nothing more can come of a line whose key never came */
    private static boolean over(@NonNull Row link) {
        Instant opened = link.get(BackupConnectLinkModel.OPENED_AT);
        return (opened == null ? (Instant) link.get(BackupConnectLinkModel.EXPIRES_AT) : opened.plus(WORKS_FOR))
            .isBefore(Now.instant());
    }

    /**
     * @param mayConnect whether the reader may connect a computer: nobody else is shown the line
     * @return how far the computer of a place is
     */
    public static @NonNull ComputerConnecting stateOf(int instanceId, boolean mayConnect) {
        List<ComputerConnecting.Step> steps = new ArrayList<>();
        Row link = latestOf(instanceId);
        if (link == null) {
            return new ComputerConnecting(null, ComputerBackups.words("line_none"), steps, null, null, false, null);
        }
        Row maker = Models.get(UserModel.class).findById(link.get(BackupConnectLinkModel.MADE_BY));
        steps.add(step("line_made", ComputerBackups.words("at_by").withArg("at", link.get(BackupConnectLinkModel.MADE_AT))
            .withArg("name", maker == null ? "?" : UserModel.personName(maker))));
        Instant opened = link.get(BackupConnectLinkModel.OPENED_AT);
        Instant keyAt = link.get(BackupConnectLinkModel.KEY_AT);
        String code = link.get(BackupConnectLinkModel.CODE);
        boolean over = keyAt == null && over(link);
        if (opened == null) {
            String line = over || code == null || !mayConnect ? null : lineOf(code);
            return new ComputerConnecting(line, over ? ComputerBackups.words("line_over")
                : ComputerBackups.words("line_until").withArg("at", link.get(BackupConnectLinkModel.EXPIRES_AT)), steps,
                over ? null : ComputerBackups.words("waits_computer"), over ? null
                : ComputerBackups.words("waits_follows"), false, null);
        }
        Microcopy spent = ComputerBackups.words("line_opened_note");
        String from = link.get(BackupConnectLinkModel.OPENED_FROM);
        steps.add(step("line_opened", ComputerBackups.words("at_from").withArg("at", opened)
            .withArg("address", from == null ? "?" : from)));
        if (keyAt == null) {
            return new ComputerConnecting(null, over ? ComputerBackups.words("line_over") : spent, steps,
                over ? null : ComputerBackups.words("waits_key"), over ? null : ComputerBackups.words("waits_terminal"),
                false, null);
        }
        Instant savedAt = link.get(BackupConnectLinkModel.SAVED_AT);
        if (onlyFiles(link)) {
            Microcopy until = ComputerBackups.words("files_until")
                .withArg("at", keyAt.plus(ComputerBackups.FILES_FOR));
            steps.add(step("files_key_received", until));
            if (savedAt != null) {
                steps.add(step("files_opened", ComputerBackups.words("at_only").withArg("at", savedAt)));
            }
            return new ComputerConnecting(null, spent, steps, savedAt == null ? ComputerBackups.words("waits_passphrase")
                : null, savedAt == null ? ComputerBackups.words("waits_terminal") : null, savedAt != null,
                savedAt == null ? null : until);
        }
        Row key = ComputerBackups.keyOf(instanceId);
        steps.add(step("key_received", ComputerBackups.words("at_key").withArg("at", keyAt)
            .withArg("key", key == null ? "?" : key.get(SshKeyModel.FINGERPRINT))));
        if (savedAt == null) {
            return new ComputerConnecting(null, spent, steps, ComputerBackups.words("waits_saved"),
                ComputerBackups.words("waits_terminal"), false, null);
        }
        steps.add(step("passphrase_saved", ComputerBackups.words("at_only").withArg("at", savedAt)));
        Row first = firstSince(instanceId, keyAt);
        if (first == null) {
            return new ComputerConnecting(null, spent, steps, ComputerBackups.words("waits_first"),
                ComputerBackups.words("waits_follows"), false, null);
        }
        Long added = first.get(BackupConnectionModel.ADDED_BYTES);
        steps.add(new ComputerConnecting.Step(ComputerBackups.words("first_arrived")
            .withArg("bytes", added == null ? 0L : added), ComputerBackups.words("first_arrived_detail")
                .withArg("from", first.get(BackupConnectionModel.BEGAN_AT))
                .withArg("until", first.get(BackupConnectionModel.ENDED_AT))
                .withArg("said", ComputerBackups.saidOf(first))));
        return new ComputerConnecting(null, spent, steps, null, null, true,
            ComputerBackups.words("next_daily").withArg("time", ComputerScript.DAILY_AT.toString()));
    }

    private static ComputerConnecting.@NonNull Step step(@NonNull String title, @NonNull Microcopy detail) {
        return new ComputerConnecting.Step(ComputerBackups.words(title), detail);
    }

    private static @NonNull LocaleChain localesOf(@NonNull UUID account) {
        Row row = Models.get(UserModel.class).findById(account);
        return SftpCredentials.localesOf(row == null ? null : row.get(UserModel.LOCALE));
    }

    /** Whoever pastes a line has no account here: what it does is what its maker asked for. */
    private static <T> T asSystem(@NonNull Supplier<T> body) {
        AtomicReference<T> answer = new AtomicReference<>();
        ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.COMPUTER_BACKUPS, () -> answer.set(body.get()));
        return answer.get();
    }
}
