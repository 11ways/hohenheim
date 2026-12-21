package be.elevenways.hohenheim.server.proxy.signal;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import io.undertow.util.HttpString;
import io.undertow.util.Methods;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.regex.Pattern;

/**
 * Hunting for software this site does not run: the sign-in and admin pages of WordPress, phpMyAdmin, Outlook on the web
 * and the like, answered that there is no such page.
 *
 * AIDEV-NOTE: any other answer means the site does run it, so its own people's work there stays unwatched and forgives
 * as any page does: an administrator's pages at /wp-admin/ outweigh the one broken file among them. /xmlrpc.php counts
 * only as a POST: crawlers follow a page's link to it with a GET.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ForeignStackProbe implements RequestSignal {

    private static final Outcome PROBED = new Outcome(SecurityEventTypes.PROBE);

    private static final Pattern PATHS = Pattern.compile(
        "^/(wp-login\\.php$|wp-admin/|wp-includes/wlwmanifest\\.xml|phpmyadmin|pma/|adminer|owa/|solr/)",
        Pattern.CASE_INSENSITIVE);

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("foreign_stack_probe");
    }

    @Override
    public boolean watches(@NonNull HttpString method, @NonNull String path) {
        return PATHS.matcher(path).find()
            || (Methods.POST.equals(method) && WordPressXmlRpc.PATH.equalsIgnoreCase(path));
    }

    @Override
    public @Nullable Outcome judge(@NonNull HttpString method, @NonNull Answer answer) {
        return answer.missing() ? PROBED : null;
    }
}
