package be.elevenways.hohenheim.server.proxy.signal;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.http.AttackTexts;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.spamservice.client.SiteProbes;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Text that attacks the software behind a site, in the address asked: a database command, a way out of the site's folder, a
 * command for the server's shell. What visitors type themselves (searches, tags) is never read.
 *
 * AIDEV-NOTE: whatever the site answers, since the answer does not tell whether it was hurt. A link to such an address may
 * stand on any page, so what a page asked for is a probe, of which three are needed.
 *
 * @author Jelle De Loecker
 * @since  0.14.0
 */
public final class AttackText implements RequestSignal {

    private static final Outcome ATTACKED = new Outcome(SiteProbes.ATTACK);
    private static final Outcome PROBED = new Outcome(SecurityEventTypes.PROBE);

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("attack_text");
    }

    @Override
    public boolean watches(@NonNull Asked asked) {
        return AttackTexts.isIn(asked.rawPath(), asked.query());
    }

    @Override
    public @Nullable Outcome judge(@NonNull Asked asked, @NonNull Answer answer) {
        return asked.byAPage() ? PROBED : ATTACKED;
    }
}
