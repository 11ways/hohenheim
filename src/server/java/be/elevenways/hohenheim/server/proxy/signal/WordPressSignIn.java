package be.elevenways.hohenheim.server.proxy.signal;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import io.undertow.util.HeaderMap;
import io.undertow.util.HeaderValues;
import io.undertow.util.Headers;
import io.undertow.util.HttpString;
import io.undertow.util.Methods;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * A sign-in sent to a WordPress site: refused when the form comes back, established when the answer sets the signed-in
 * cookie, untold when the address's own access rule refused it before WordPress saw it.
 *
 * AIDEV-NOTE: loading the sign-in form is watched too and says nothing: forgiving it paid a guesser two of the three
 * points each guess costs, for loading the form before every one.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class WordPressSignIn implements RequestSignal {

    static final String PATH = "/wp-login.php";

    private static final String SIGNED_IN_COOKIE = "wordpress_logged_in";

    private static final Outcome REFUSED = new Outcome(SecurityEventTypes.SITE_LOGIN_FAILED);
    private static final Outcome SIGNED_IN = new Outcome(SecurityEventTypes.AUTH_LOGIN_SUCCEEDED);
    private static final Outcome ATTEMPTED = new Outcome(SecurityEventTypes.SITE_LOGIN_ATTEMPT);

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("wordpress_sign_in");
    }

    @Override
    public boolean watches(@NonNull HttpString method, @NonNull String path) {
        return PATH.equals(path);
    }

    @Override
    public @NonNull Outcome judge(@NonNull HttpString method, @NonNull Answer answer) {
        if (!Methods.POST.equals(method)) {
            return Outcome.UNKNOWN;
        }
        if (answer.refusedHere()) {
            return ATTEMPTED;
        }
        return switch (answer.status()) {
            case 200 -> REFUSED;
            case 302 -> signsIn(answer.headers()) ? SIGNED_IN : Outcome.UNKNOWN;
            default -> Outcome.UNKNOWN;
        };
    }

    private static boolean signsIn(@NonNull HeaderMap headers) {
        HeaderValues cookies = headers.get(Headers.SET_COOKIE);
        return cookies != null && cookies.stream().anyMatch(cookie -> cookie.startsWith(SIGNED_IN_COOKIE));
    }
}
