package be.elevenways.hohenheim.server.proxy.signal;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import io.undertow.util.HttpString;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.regex.Pattern;

/**
 * Asking for a file no visitor asks for (a password file, a repository's own files, a database dump, a server's
 * inside pages), when the site does not give it. A site that serves such a file gives it to its visitors.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SecretFileProbe implements RequestSignal {

    private static final Outcome PROBED = new Outcome(SecurityEventTypes.PROBE);

    private static final Pattern PATHS = Pattern.compile(String.join("|",
        "(^|/)(\\.env[^/]*|\\.git/|\\.svn/|\\.aws/|\\.ssh/)",
        "(id_rsa|\\.pem|\\.key|\\.sql|\\.sql\\.gz|\\.bak|\\.old|\\.swp)$",
        "/appsettings[^/]*\\.json$",
        "/wp-config\\.php",
        "phpinfo",
        "/vendor/phpunit/",
        "/actuator(/|$)",
        "/_profiler",
        "/_ignition",
        "/boaform/",
        "/HNAP1",
        "/cgi-bin/"), Pattern.CASE_INSENSITIVE);

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("secret_file_probe");
    }

    @Override
    public boolean watches(@NonNull HttpString method, @NonNull String path) {
        return PATHS.matcher(path).find();
    }

    @Override
    public @NonNull Outcome judge(@NonNull HttpString method, @NonNull Answer answer) {
        return answer.missing() || answer.status() == 403 ? PROBED : Outcome.UNKNOWN;
    }
}
