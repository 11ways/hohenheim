package be.elevenways.hohenheim.server.proxy.signal;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.http.ScannedPaths;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import io.undertow.util.HttpString;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * Asking for a file no visitor asks for (a password file, a repository's own files, a database dump, a server's
 * inside pages), when the site does not give it. A site that serves such a file gives it to its visitors.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SecretFileProbe implements RequestSignal {

    private static final Outcome PROBED = new Outcome(SecurityEventTypes.PROBE);

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("secret_file_probe");
    }

    @Override
    public boolean watches(@NonNull HttpString method, @NonNull String path) {
        return ScannedPaths.secretFile(path);
    }

    @Override
    public @NonNull Outcome judge(@NonNull HttpString method, @NonNull Answer answer) {
        return answer.missing() || answer.status() == 403 ? PROBED : Outcome.UNKNOWN;
    }
}
