package be.elevenways.hohenheim.server.proxy.signal;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import io.undertow.util.HttpString;
import io.undertow.util.Methods;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * A call to WordPress's remote interface, where most passwords are guessed. WordPress answers 200 to a wrong and a
 * right password alike, so one call says only that a sign-in was tried; many in a short time are a guesser.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class WordPressXmlRpc implements RequestSignal {

    static final String PATH = "/xmlrpc.php";

    private static final Outcome ATTEMPTED = new Outcome(SecurityEventTypes.SITE_LOGIN_ATTEMPT);

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("wordpress_xml_rpc");
    }

    @Override
    public boolean watches(@NonNull HttpString method, @NonNull String path) {
        return Methods.POST.equals(method) && PATH.equals(path);
    }

    @Override
    public @NonNull Outcome judge(@NonNull HttpString method, @NonNull Answer answer) {
        return answer.status() == 200 || answer.refusedHere() ? ATTEMPTED : Outcome.UNKNOWN;
    }
}
