package be.elevenways.hohenheim.server.backup.borg;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * A Borg repository's address as its server gives it, {@code ssh://user@host[:port]/path}, split into what ssh and
 * Borg each take.
 *
 * AIDEV-NOTE: the path is kept exactly as written: {@code /./feeny} is Borg's spelling of a folder relative to the
 * login's home, {@code /srv/backups/feeny} an absolute one, and both reach Borg unchanged. Only ssh's own form is
 * taken; Borg's {@code user@host:path} form is refused, so one address has one spelling everywhere it is shown.
 *
 * @param user the login on the repository's server
 * @param host its host name or IPv4 address
 * @param port its ssh port
 * @param path the repository's path, starting with a slash
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public record BorgAddress(@NonNull String user, @NonNull String host, int port, @NonNull String path) {

    /** The port ssh takes when an address names none. */
    public static final int DEFAULT_PORT = 22;

    /** What a login, a host and a path may hold: nothing a shell, ssh or Borg reads as more than a name. */
    private static final Pattern USER = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9.-]{1,253}");
    private static final Pattern PATH = Pattern.compile("/[A-Za-z0-9._/~-]{1,1023}");

    /** An address naming its server by an IPv6 address, in brackets or not. */
    private static final Pattern IPV6 = Pattern.compile("ssh://[^/@]*@(?:\\[|[0-9a-f]*:[0-9a-f.]*:).*",
        Pattern.CASE_INSENSITIVE);

    public BorgAddress {
        Objects.requireNonNull(user, "user cannot be null");
        Objects.requireNonNull(host, "host cannot be null");
        Objects.requireNonNull(path, "path cannot be null");
    }

    /**
     * @return the address the text spells
     * @throws IllegalArgumentException when it is not {@code ssh://user@host[:port]/path} with a plain login, host
     *                                  and path; the message never repeats the text
     */
    public static @NonNull BorgAddress parse(@NonNull String text) {
        URI uri;
        try {
            uri = new URI(text.strip());
        } catch (URISyntaxException unreadable) {
            throw new IllegalArgumentException("A repository address is ssh://user@host[:port]/path");
        }
        String user = uri.getRawUserInfo();
        String host = uri.getHost();
        String path = uri.getRawPath();
        if (!"ssh".equals(uri.getScheme()) || user == null || host == null || path == null
                || uri.getRawQuery() != null || uri.getRawFragment() != null || !USER.matcher(user).matches()
                || !HOST.matcher(host).matches() || !PATH.matcher(path).matches() || path.contains("..")) {
            throw new IllegalArgumentException("A repository address is ssh://user@host[:port]/path");
        }
        int port = uri.getPort() < 0 ? DEFAULT_PORT : uri.getPort();
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("A repository address names a port from 1 to 65535");
        }
        return new BorgAddress(user, host, port, path);
    }

    /**
     * @return whether {@link #parse} refuses the text for naming its server by an IPv6 address: a repository is
     *         reached over IPv4 alone ({@link BorgRepository#pinned})
     */
    static boolean namesIpv6(@NonNull String text) {
        return IPV6.matcher(text.strip()).matches();
    }

    /** @return the address as a person writes it, the port left out when it is ssh's own */
    public @NonNull String spelled() {
        return "ssh://" + this.user + "@" + this.host + (this.port == DEFAULT_PORT ? "" : ":" + this.port) + this.path;
    }

    /** @return {@code ssh://host:port}, the one address a storage of this repository dials */
    public @NonNull URI dialled() {
        try {
            return new URI("ssh", null, this.host, this.port, null, null, null);
        } catch (URISyntaxException judged) {
            throw new IllegalStateException("The host was judged a host name", judged);
        }
    }

    /**
     * @param alias the ssh host name the helper's own ssh configuration maps to this address
     * @return the repository as the helper's Borg names it: the alias, then the path as written
     */
    @NonNull String throughAlias(@NonNull String alias) {
        return "ssh://" + alias + this.path;
    }
}
