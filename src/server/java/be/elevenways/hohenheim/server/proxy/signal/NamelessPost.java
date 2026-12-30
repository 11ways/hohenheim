package be.elevenways.hohenheim.server.proxy.signal;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.server.security.AnsweredVisitors;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.spamservice.client.SiteProbes;
import io.undertow.util.Methods;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Something sent to a front page without the name of any browser, by an address no site here ever gave anything, and
 * refused.
 *
 * AIDEV-NOTE: a webhook somebody set up wrong does the same, again and again. So it counts once and is never added up over
 * days ({@link SiteProbes#SUSPECT}): alone it can never ban.
 *
 * @author Jelle De Loecker
 * @since  0.14.0
 */
public final class NamelessPost implements RequestSignal {

    private static final Outcome SUSPECT = new Outcome(SiteProbes.SUSPECT);

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("nameless_post");
    }

    @Override
    public boolean watches(@NonNull Asked asked) {
        return Methods.POST.equals(asked.method()) && "/".equals(asked.path()) && asked.userAgent().isBlank();
    }

    @Override
    public @Nullable Outcome judge(@NonNull Asked asked, @NonNull Answer answer) {
        return answer.status() >= 400 && answer.status() < 500 && answer.status() != 429
            && !AnsweredVisitors.INSTANCE.everServed(asked.ip()) ? SUSPECT : null;
    }

    @Override
    public @NonNull String countedOnce(@NonNull Asked asked) {
        return "";
    }
}
