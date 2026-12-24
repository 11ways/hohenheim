package be.elevenways.hohenheim;

import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.protoblast.common.async.AsyncFailures;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolvers;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.setting.ContentLocales;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * THE home of Hohenheim's refusals: every message Hohenheim raises is a {@link HohenheimMicrocopy#VIOLATIONS} key.
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
public final class HohenheimViolations {

    private HohenheimViolations() {
    }

    /**
     * An operation on an instance refused: the message names the instance and, when a failure caused the refusal,
     * its reason.
     */
    public static @NonNull Microcopy instanceRefusalText(@NonNull String key, @NonNull Row instance,
                                                         @Nullable Throwable cause) {
        Microcopy text = HohenheimMicrocopy.VIOLATIONS.of(key)
            .withArg("name", String.valueOf((Object) instance.get(InstanceModel.NAME)));
        return cause == null ? text : text.withArg("reason", reasonOf(cause));
    }

    /** @return {@link #instanceRefusalText} as a form-level refusal */
    public static @NonNull Violations instanceRefusal(@NonNull String key, @NonNull Row instance,
                                                      @Nullable Throwable cause) {
        return Violations.ofForm(instanceRefusalText(key, instance, cause));
    }

    /**
     * A refusal raised after the request, as the words of the background run it ends: the first violation's words and
     * entry, so the run reads why instead of a bare failure.
     *
     * @param what what was refused, for the diagnostic alone
     * @return the refusal the run ends with
     */
    public static @NonNull DomainRefusal runRefusal(@NonNull String what, @NonNull Violations refused) {
        return new DomainRefusal(ZenitRefusalReason.INVALID, what + " refused: " + refused.getMessage(),
            refused.all().isEmpty() ? null : refused.all().getFirst().fieldName(),
            refused.all().isEmpty() ? null : refused.all().getFirst().message());
    }

    /**
     * The refusal of a managed database the caller may not act on.
     *
     * AIDEV-NOTE: a missing, hidden and denied database all get this same answer, naming neither the database nor the
     * missing capability: a refusal that tells them apart is an oracle for which databases exist.
     *
     * @return the form-level {@code database_not_permitted} refusal
     */
    public static @NonNull Violations databaseNotPermitted() {
        return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("database_not_permitted"));
    }

    /**
     * A failure as text for a record a person reads later: an operation's stored reason, a log line.
     *
     * AIDEV-NOTE: a refusal reads as its own messages, never as {@code Violations.getMessage()}, which is a debug
     * rendering by its own contract ("1 violation(s): -> workspace_build_failed {reason=...}") and reached the
     * Deploys tab verbatim. Where a reason is stored there is no reader to localize for, so it is the installation's
     * default content locale, the choice {@code Violations.describedIn} makes for the same reason.
     *
     * AIDEV-NOTE: a {@code DomainRefusal} that carries its own words reads as those; its message is the diagnostic
     * ("device refused"), which reached the Deploys tab of an app whose device was gone.
     *
     * @return the refusal's messages, else the failure's message, else its type
     */
    public static @NonNull String reasonOf(@NonNull Throwable cause) {
        if (cause instanceof Violations refused && !refused.isEmpty()) {
            StringBuilder text = new StringBuilder();
            for (Violation violation : refused) {
                if (text.length() > 0) {
                    text.append(' ');
                }
                text.append(textOf(violation.message()));
            }
            return text.toString();
        }
        if (cause instanceof DomainRefusal refused && refused.words() != null) {
            return textOf(refused.words());
        }
        return cause.getMessage() != null ? cause.getMessage() : cause.toString();
    }

    /**
     * A failure as words to store: the words of the first refusal in its chain, else its text ({@link #reasonOf}) as a
     * literal, which a stored line redacts by known value and by pattern (ConsoleRedaction.storedLine).
     *
     * @return the words, unresolved
     */
    public static @NonNull Microcopy wordsOf(@NonNull Throwable failure) {
        Violations refused = AsyncFailures.first(failure, Violations.class);
        Microcopy words = StoredRefusalWords.wordsOf(refused != null ? refused : failure);
        return words != null ? words : Microcopy.literal(reasonOf(failure));
    }

    /**
     * {@link #storedMessage} resolved in the installation's default content locale, for a reader with no locale.
     *
     * @return the stored text, or the one refusal it renders
     */
    public static @NonNull String storedText(@NonNull String stored) {
        return textOf(storedMessage(stored));
    }

    /**
     * A stored reason as a message for its reader: words stored unresolved ({@link StoredRefusalWords}), what
     * {@link #reasonOf} stores, or, for a reason stored before it existed (and a task run's refusal stored before
     * core's {@code TaskRunErrors} kept a refusal's words), the refusal it debug-rendered ("1 violation(s):  ->
     * workspace_build_failed {reason=...}") as that refusal, which each reader resolves in its own locale.
     *
     * AIDEV-NOTE: only ONE violation is read back, because a list of them joins entries AND args with ", " and cannot
     * be split without guessing. A key this catalog does not hold, or any other shape, keeps the stored text: an old
     * row reads as it was stored rather than as a different message. A message that changed its arguments since (the
     * build failure took {@code code} where it stored {@code reason}) cannot be filled from the row: it reads as the
     * row's one stored argument when there is exactly one, else as stored.
     *
     * @return the one refusal the stored text renders, else the stored text as a literal
     */
    public static @NonNull Microcopy storedMessage(@NonNull String stored) {
        Microcopy words = StoredRefusalWords.read(stored);
        if (words != null) {
            return words;
        }
        String prefix = "1 violation(s): ";
        int arrow = stored.indexOf(" -> ");
        if (!stored.startsWith(prefix) || arrow < prefix.length() - 1) {
            return Microcopy.literal(stored);
        }
        String entry = stored.substring(arrow + 4);
        int space = entry.indexOf(' ');
        String key = space < 0 ? entry : entry.substring(0, space);
        if (!isToken(key)) {
            return Microcopy.literal(stored);
        }
        Microcopy message = HohenheimMicrocopy.VIOLATIONS.of(key);
        if (space >= 0) {
            String args = entry.substring(space + 1);
            if (!args.startsWith("{") || !args.endsWith("}")) {
                return Microcopy.literal(stored);
            }
            message = withStoredArgs(message, args.substring(1, args.length() - 1));
            if (message == null) {
                return Microcopy.literal(stored);
            }
        }
        LocaleChain locales = LocaleChain.of(ContentLocales.getDefault());
        if (message.tryResolve(locales, MessageResolvers.getDefault()) == null) {
            return Microcopy.literal(stored);
        }
        String source = message.resolveSource(locales, MessageResolvers.getDefault());
        int open = source.indexOf("{$");
        while (open >= 0) {
            int end = open + 2;
            while (end < source.length() && isToken(source.substring(end, end + 1))) {
                end++;
            }
            if (!message.args().asMap().containsKey(source.substring(open + 2, end))) {
                return Microcopy.literal(message.args().asMap().size() == 1
                    ? String.valueOf(message.args().asMap().values().iterator().next()) : stored);
            }
            open = source.indexOf("{$", end);
        }
        return message;
    }

    /** @return the message with each "name=value" of a debug-rendered args map, or null when one is malformed */
    private static @Nullable Microcopy withStoredArgs(@NonNull Microcopy message, @NonNull String body) {
        Microcopy result = message;
        int start = 0;
        while (start < body.length()) {
            int equals = body.indexOf('=', start);
            if (equals < 0 || !isToken(body.substring(start, equals))) {
                return null;
            }
            int end = nextArgument(body, equals + 1);
            result = result.withArg(body.substring(start, equals), body.substring(equals + 1, end));
            start = end < body.length() ? end + 2 : end;
        }
        return result;
    }

    /** @return where the next ", name=" begins after {@code from}, else the end: a value may itself hold ", " */
    private static int nextArgument(@NonNull String body, int from) {
        int comma = body.indexOf(", ", from);
        while (comma >= 0) {
            int equals = body.indexOf('=', comma + 2);
            if (equals > comma + 2 && isToken(body.substring(comma + 2, equals))) {
                return comma;
            }
            comma = body.indexOf(", ", comma + 2);
        }
        return body.length();
    }

    private static boolean isToken(@NonNull String text) {
        if (text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '_')) {
                return false;
            }
        }
        return true;
    }

    /** @return the message resolved in the installation's default content locale */
    public static @NonNull String textOf(@NonNull Microcopy message) {
        return message.resolve(LocaleChain.of(ContentLocales.getDefault()), MessageResolvers.getDefault());
    }
}
