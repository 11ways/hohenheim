package be.elevenways.hohenheim.server.trap;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Splits a line into the words and signs a shell sees; a word keeps its quotes for {@link PretendShell}.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class PretendSyntax {

    /** A word as written, or one of the shell's signs. */
    record Token(@NonNull String text, boolean sign) {

        boolean is(@NonNull String sign) {
            return this.sign && this.text.equals(sign);
        }
    }

    private PretendSyntax() {
    }

    /** @return the tokens, null for a quote or bracket that is never closed */
    static @Nullable List<Token> split(@NonNull String line) {
        List<Token> tokens = new ArrayList<>();
        int at = 0;
        while (at < line.length()) {
            char c = line.charAt(at);
            if (c == ' ' || c == '\t' || c == '\r') {
                at++;
            } else if (c == '#') {
                int end = line.indexOf('\n', at);
                at = end < 0 ? line.length() : end;
            } else if (isSign(c)) {
                String sign = sign(line, at);
                tokens.add(new Token(sign, true));
                at += sign.length();
            } else if ((c == '1' || c == '2') && at + 1 < line.length() && line.charAt(at + 1) == '>') {
                String sign = sign(line, at + 1);
                tokens.add(new Token(c == '1' ? sign : c + sign, true));
                at += 1 + sign.length();
            } else {
                int end = wordEnd(line, at);
                if (end < 0) {
                    return null;
                }
                tokens.add(new Token(line.substring(at, end), false));
                at = end;
            }
        }
        return tokens;
    }

    private static boolean isSign(char c) {
        return c == ';' || c == '&' || c == '|' || c == '<' || c == '>' || c == '(' || c == ')' || c == '\n';
    }

    private static @NonNull String sign(@NonNull String line, int at) {
        for (String sign : new String[] {">&1", ">&2", "&>>", "&&", "||", ">>", "<<<", "<<", "&>"}) {
            if (line.startsWith(sign, at)) {
                return sign;
            }
        }
        return line.substring(at, at + 1);
    }

    /** @return where the word ends, -1 when a quote or bracket in it is never closed */
    private static int wordEnd(@NonNull String line, int from) {
        int at = from;
        while (at < line.length()) {
            char c = line.charAt(at);
            if (c == '\\') {
                at += 2;
            } else if (c == '\'' || c == '"' || c == '`') {
                at = closing(line, at);
            } else if (c == '$' && at + 1 < line.length() && line.charAt(at + 1) == '(') {
                at = bracket(line, at + 1);
            } else if (c == ' ' || c == '\t' || c == '\r' || isSign(c)) {
                return at;
            } else {
                at++;
            }
            if (at < 0) {
                return -1;
            }
        }
        return Math.min(at, line.length());
    }

    /** @return the place after the quote that closes the one at {@code from}, -1 without one */
    static int closing(@NonNull String line, int from) {
        char quote = line.charAt(from);
        int at = from + 1;
        while (at < line.length()) {
            char c = line.charAt(at);
            if (c == quote) {
                return at + 1;
            }
            at += c == '\\' && quote != '\'' ? 2 : 1;
        }
        return -1;
    }

    /** @return the place after the bracket that closes the one at {@code from}, -1 without one */
    static int bracket(@NonNull String line, int from) {
        int depth = 0;
        int at = from;
        while (at < line.length()) {
            char c = line.charAt(at);
            if (c == '\'' || c == '"') {
                at = closing(line, at);
                if (at < 0) {
                    return -1;
                }
                continue;
            }
            if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return at + 1;
            }
            at++;
        }
        return -1;
    }
}
