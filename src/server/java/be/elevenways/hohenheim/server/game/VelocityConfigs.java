package be.elevenways.hohenheim.server.game;

import java.util.regex.Pattern;

/**
 * The Velocity proxy's config file, declared as {@link ProxyConfigFile} data: Hohenheim writes {@code [servers]}
 * (with its {@code try} list) and {@code [forced-hosts]} into {@code velocity.toml}; every other line is the
 * operator's, edited as the app's config file (Provisioning tab, {@code config_file_set}, a template's file).
 *
 * AIDEV-NOTE: the forwarding secret deliberately does NOT appear here: it rides the separate forwarding.secret
 * template file ({@code {{FORWARDING_SECRET}}}), so the stored file is safe to persist and diff. Backend addresses
 * use the Docker container NAME on the shared link network (user-defined networks resolve member names). A backend's
 * name is a letter or digit, then letters, digits, dashes and underscores, 64 at most: what Velocity's server list,
 * its /server command and a plugin's config all take as one word.
 */
public final class VelocityConfigs {

    /** Container path of the proxy config (the image's workdir is /data). */
    public static final String CONFIG_PATH = "/data/velocity.toml";

    /** Default Velocity listen port when the proxy's settings declare none. */
    public static final int DEFAULT_BIND_PORT = 25577;

    /** The part of velocity.toml Hohenheim writes, and the document a proxy without one starts from. */
    public static final ProxyConfigFile FILE = new ProxyConfigFile(CONFIG_PATH, "servers", "try", "forced-hosts",
        Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}"),
        """
            # Velocity proxy configuration. Hohenheim writes [servers] (with try) and [forced-hosts] from the
            # game addresses; every other setting here is yours and is kept as written.
            config-version = "2.6"
            bind = "0.0.0.0:{{BIND_PORT}}"
            motd = "A hohenheim-managed Velocity proxy"
            online-mode = true
            player-info-forwarding-mode = "modern"
            forwarding-secret-file = "forwarding.secret"

            [servers]

            [forced-hosts]

            [advanced]
            """);

    private VelocityConfigs() {
    }
}
