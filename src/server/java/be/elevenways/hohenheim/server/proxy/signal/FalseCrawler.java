package be.elevenways.hohenheim.server.proxy.signal;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.server.security.VisitorFacts;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.spamservice.client.SiteProbes;
import java.util.regex.Pattern;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Calling itself Google's or Bing's crawler from an address the spam service knows is not theirs.
 *
 * AIDEV-NOTE: only these two, whose addresses are published: of others' crawlers no list says which addresses they lack.
 * Developers borrow the name to see their site as Google does, so it counts once and is never added up over days. Nothing
 * is said of an address not looked up yet, nor of an exit many people share.
 *
 * @author Jelle De Loecker
 * @since  0.14.0
 */
public final class FalseCrawler implements RequestSignal {

    private static final Outcome SUSPECT = new Outcome(SiteProbes.SUSPECT);

    private static final Pattern CLAIMED = Pattern.compile("googlebot/|bingbot/", Pattern.CASE_INSENSITIVE);

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("false_crawler");
    }

    @Override
    public boolean watches(@NonNull Asked asked) {
        return CLAIMED.matcher(asked.userAgent()).find();
    }

    @Override
    public @Nullable Outcome judge(@NonNull Asked asked, @NonNull Answer answer) {
        VisitorFacts.Facts facts = VisitorFacts.INSTANCE.of(asked.ip());
        return facts == null || facts.agent() != null || facts.risks().proxy() || facts.risks().vpn()
            || facts.risks().tor() ? null : SUSPECT;
    }

    @Override
    public @NonNull String countedOnce(@NonNull Asked asked) {
        return "";
    }
}
