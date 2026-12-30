package be.elevenways.hohenheim.server.proxy.signal;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.http.ScannedPaths;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.spamservice.client.SiteProbes;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * Asking for a file no visitor asks for (a password file, a repository's own files, a database dump, a server's
 * inside pages), when it is not given: refused, missing, failed or sent elsewhere for. A site that serves such a file
 * gives it to its visitors.
 *
 * AIDEV-NOTE: sent elsewhere it is only a probe: the same question may be counted again where it leads, at another
 * server too, and one question may not be the two that ban.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SecretFileProbe implements RequestSignal {

    private static final Outcome PROBED = new Outcome(SecurityEventTypes.PROBE);
    private static final Outcome SECRET = new Outcome(SiteProbes.SECRET_FILE);

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("secret_file_probe");
    }

    @Override
    public boolean watches(@NonNull Asked asked) {
        return ScannedPaths.secretFile(asked.path());
    }

    @Override
    public @NonNull Outcome judge(@NonNull Asked asked, @NonNull Answer answer) {
        if (answer.given()) {
            return Outcome.UNKNOWN;
        }
        return !answer.elsewhere() && !asked.byAPage() && ScannedPaths.passwordFile(asked.path()) ? SECRET : PROBED;
    }
}
