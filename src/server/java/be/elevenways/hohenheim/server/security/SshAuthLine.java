package be.elevenways.hohenheim.server.security;

import be.elevenways.zenit.common.security.SecurityEventTypes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The sshd journal line grammar: one message in, one weighted security event out, or
 * nothing.
 *
 * AIDEV-NOTE: a PURE function on purpose (no I/O, no state, no settings), because the
 * half of an SSH ban tier that can actually be wrong is the parsing -- a family that
 * silently stops matching after an sshd upgrade bans nobody and reports success.
 * {@link SshAuthWatcher} owns the process, this owns the words. Unmatched lines are
 * ignored SILENTLY: sshd's journal is mostly ordinary session chatter, and a log line
 * per unmatched line is a log flood, not a diagnosis.
 *
 * @author Jelle De Loecker
 * @since  0.3.0
 */
public final class SshAuthLine {

    /**
     * One recognized authentication signal: the core event type plus its source address.
     *
     * @param unknownName whether the login asked for a user name this server does not have
     */
    public record Signal(@NonNull String eventType, @NonNull Connection connection, boolean unknownName) {

        public @NonNull String ip() {
            return this.connection.ip();
        }
    }

    /** One client's connection, which its address and port name while it lasts. */
    public record Connection(@NonNull String ip, @NonNull String port) {}

    private SshAuthLine() {
    }

    /**
     * @return the signal this line reports, or null when it is not an authentication
     *         failure this build recognizes or carries no literal source address
     */
    public static @Nullable Signal parse(@Nullable String line) {
        if (line == null || line.isBlank()) {
            return null;
        }
        String type = classify(line);
        if (type == null) {
            return null;
        }
        Connection connection = connectionIn(line);
        // Whoever types these words as a user name says no more than that it is none.
        return connection == null ? null : new Signal(type, connection,
            line.contains("nvalid user "));
    }

    /**
     * @return the connection a line says somebody signed in over, null for every other line
     *
     * AIDEV-NOTE: sshd's own word opens the line; anywhere later it may be a user name somebody typed.
     */
    public static @Nullable Connection accepted(@Nullable String line) {
        return line != null && line.startsWith("Accepted ") && line.contains(" for ") ? connectionIn(line) : null;
    }

    /**
     * Somebody who signed in.
     *
     * @param account the account of this server it was
     * @param key     what opened it: a key's fingerprint, a certificate's by the authority that signed it, else the way
     *                sshd names, such as "password"
     * @param process the process of sshd that let it in, 0 where the log did not say
     */
    public record SignIn(@NonNull Connection connection, @NonNull String account, @NonNull String key, long process) {

        public boolean byKey() {
            return this.key.startsWith(FINGERPRINT);
        }
    }

    private static final String FINGERPRINT = "SHA256:";

    /** @return who a line says signed in and by what, null for every line {@link #accepted} answers null for */
    public static @Nullable SignIn signIn(@Nullable String line, long process) {
        Connection connection = accepted(line);
        if (connection == null) {
            return null;
        }
        // An account that exists has no space in its name, so sshd's own words stand where they always do.
        String[] tokens = line.trim().split("\\s+");
        if (tokens.length < 4) {
            return null;
        }
        String key = tokens[1];
        for (int i = sourceIn(tokens) + 3; i < tokens.length; i++) {
            key = tokens[i].startsWith(FINGERPRINT) ? tokens[i] : key;
        }
        return new SignIn(connection, tokens[3], key, process);
    }

    /**
     * @return the connection a line says left politely before it signed in under a name that exists, null for every
     *         other line. No signal by itself: it may only have looked, or had its failures written already
     */
    public static @Nullable Connection leftUnsigned(@Nullable String line) {
        return line != null && line.startsWith("Disconnected from authenticating user ") ? connectionIn(line) : null;
    }

    private static @Nullable Connection connectionIn(@NonNull String line) {
        String[] tokens = line.trim().split("\\s+");
        int source = sourceIn(tokens);
        return source < 0 ? null : new Connection(clean(tokens[source]), clean(tokens[source + 2]));
    }

    /**
     * The family ladder, most specific first: a "Failed password for invalid user" line is
     * a password failure, and sshd emits its own "Invalid user" line for the same attempt,
     * so a username sweep honestly scores twice.
     */
    private static @Nullable String classify(@NonNull String line) {
        if (line.contains("maximum authentication attempts exceeded")) {
            return SecurityEventTypes.SSH_MAX_ATTEMPTS;
        }
        if (line.contains("Failed password")) {
            return SecurityEventTypes.SSH_PASSWORD_FAILED;
        }
        if (line.contains("Failed publickey")) {
            return SecurityEventTypes.SSH_PUBLICKEY_FAILED;
        }
        if (line.contains("Invalid user ") || line.contains("Connection closed by invalid user")
                || line.contains("Connection reset by invalid user")) {
            return SecurityEventTypes.SSH_INVALID_USER;
        }
        if (line.contains("Connection closed by authenticating user")
                || line.contains("Connection reset by authenticating user")) {
            return SecurityEventTypes.SSH_PREAUTH_ABORT;
        }
        if (line.contains("banner exchange") && line.contains("invalid format")) {
            return SecurityEventTypes.SSH_PROTOCOL_ABUSE;
        }
        return null;
    }

    /**
     * The source address of a recognized line: the LAST {@code <literal> port <digits>}
     * triple on it, which covers both spellings sshd uses ("from IP port N" and the bare
     * "IP port N" of the connection-closed families).
     *
     * AIDEV-NOTE: anchored at the END on purpose. The username is attacker-controlled and
     * sshd logs it BEFORE the source ("Invalid user x from 1.2.3.4 port 1 from <real> port
     * N"), so the first literal, or the first "from" literal, is whatever the attacker typed
     * -- which turned the ban tier into a way to ban any address, including the operator's.
     * Everything sshd appends after the real source ("ssh2", "[preauth]", a key
     * fingerprint, ": invalid format") is its own text, so the last triple is the source.
     * There is deliberately no fallback to a bare literal: a line without the triple is
     * not trusted to name anyone.
     *
     * @return the literal v4 or v6 address, or null when the line carries no source triple
     */
    static @Nullable String extractIp(@NonNull String line) {
        Connection connection = connectionIn(line);
        return connection == null ? null : connection.ip();
    }

    /** @return where the source address of {@link #extractIp} stands, -1 for none */
    private static int sourceIn(@NonNull String[] tokens) {
        for (int i = tokens.length - 3; i >= 0; i--) {
            if (!"port".equals(tokens[i + 1]) || !isPortNumber(clean(tokens[i + 2]))) {
                continue;
            }
            String candidate = clean(tokens[i]);
            return candidate.isEmpty() || !IpLiterals.isLiteral(candidate) ? -1 : i;
        }
        return -1;
    }

    /** Whether a token is a TCP port number as sshd prints one ("40222" or "40222:"). */
    private static boolean isPortNumber(@NonNull String raw) {
        String token = raw.endsWith(":") ? raw.substring(0, raw.length() - 1) : raw;
        if (token.isEmpty() || token.length() > 5) {
            return false;
        }
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return Integer.parseInt(token) <= 65535;
    }

    /** Strip the punctuation sshd puts around a token ("from 1.2.3.4:" / "[1.2.3.4]"). */
    private static @NonNull String clean(@NonNull String token) {
        int start = 0;
        int end = token.length();
        while (start < end && isTrim(token.charAt(start))) {
            start++;
        }
        while (end > start && isTrim(token.charAt(end - 1))) {
            end--;
        }
        return token.substring(start, end);
    }

    private static boolean isTrim(char c) {
        return c == ',' || c == ';' || c == '[' || c == ']' || c == '(' || c == ')' || c == '.';
    }
}
