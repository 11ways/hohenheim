package be.elevenways.hohenheim.server.proxy.signal;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import java.util.regex.Pattern;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Asking a WordPress site who its users are, one number after the other or as a list: the first step of guessing passwords.
 *
 * AIDEV-NOTE: WordPress's own editor asks for the same list, and a site without tidy addresses links its writers by
 * number. So what a page asked for says nothing, and a number counts only where the site does not show it as a page. The
 * same question counts once a day: three different ones ban.
 *
 * @author Jelle De Loecker
 * @since  0.14.0
 */
public final class WordPressUserNames implements RequestSignal {

    private static final Outcome PROBED = new Outcome(SecurityEventTypes.PROBE);

    private static final Pattern LIST = Pattern.compile("wp/v2/users(?!/me)", Pattern.CASE_INSENSITIVE);
    private static final Pattern NUMBER = Pattern.compile("(^|&)author=\\d+");

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("wordpress_user_names");
    }

    @Override
    public boolean watches(@NonNull Asked asked) {
        return !asked.byAPage() && (isList(asked) || NUMBER.matcher(asked.query()).find());
    }

    @Override
    public @Nullable Outcome judge(@NonNull Asked asked, @NonNull Answer answer) {
        return isList(asked) || !answer.given() ? PROBED : null;
    }

    @Override
    public @NonNull String countedOnce(@NonNull Asked asked) {
        return asked.path() + "?" + asked.query();
    }

    private static boolean isList(@NonNull Asked asked) {
        return LIST.matcher(asked.path()).find()
            || asked.query().contains("rest_route") && LIST.matcher(asked.query().replace("%2F", "/")).find();
    }
}
