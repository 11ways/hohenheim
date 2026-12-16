package be.elevenways.hohenheim.server;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.InetAddress;

/**
 * The host name of the machine this Hohenheim runs on, read once per process.
 *
 * AIDEV-NOTE: THE one read of the machine's own name: a DNS peer's federation name and a linked server's own name
 * both fall back to it. A machine that cannot name itself reads as {@link #FALLBACK}, so neither is ever blank.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class MachineName {

    /** The name of a machine that cannot name itself. */
    static final String FALLBACK = "hohenheim";

    private MachineName() {
    }

    /** @return the machine's host name as the system reports it, or {@link #FALLBACK} */
    public static @NonNull String hostName() {
        return Read.NAME;
    }

    /** @return the host name up to its first dot ("robbedoes" of "robbedoes.example.com"); an address stays whole */
    public static @NonNull String firstLabel() {
        String name = hostName();
        int dot = name.indexOf('.');
        return isAddress(name) || dot <= 0 ? name : name.substring(0, dot);
    }

    /**
     * @return {@link #firstLabel} where the system reported a name, null where the machine could not name itself or
     *         reported only an address (no reverse name for it): an address is no name
     */
    public static @Nullable String reportedFirstLabel() {
        String name = firstLabel();
        return Read.REPORTED && !isAddress(name) ? name : null;
    }

    /** @return whether a reported name is an IPv4 or IPv6 address rather than a name */
    private static boolean isAddress(@NonNull String name) {
        return name.indexOf(':') >= 0 || name.chars().allMatch(c -> Character.isDigit(c) || c == '.');
    }

    /** The read, done at first use: a resolver that is slow to answer is waited for once. */
    private static final class Read {

        static final @Nullable String REPORTED_NAME = read();
        static final boolean REPORTED = REPORTED_NAME != null;
        static final String NAME = REPORTED_NAME != null ? REPORTED_NAME : FALLBACK;

        private static @Nullable String read() {
            try {
                String hostname = InetAddress.getLocalHost().getHostName();
                if (hostname != null && !hostname.isBlank()) {
                    return hostname.trim();
                }
            } catch (Exception unresolvable) {
                // A machine that cannot name itself still gets a name, but it reports none.
            }
            return null;
        }
    }
}
