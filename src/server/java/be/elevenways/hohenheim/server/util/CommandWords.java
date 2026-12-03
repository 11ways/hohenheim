package be.elevenways.hohenheim.server.util;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.validation.ValidationContext;
import be.elevenways.zenit.common.validation.ValidationResult;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * THE reading of a command line an operator types (a container's command, a pre-deploy command, an exec) into the
 * argument list Docker runs: words split on whitespace outside single and double quotes, the quotes dropped.
 *
 * AIDEV-NOTE: deliberately NOT a shell: no expansion, no escapes, no pipes or redirection; an operator who wants one
 * asks for it ({@code /bin/sh -c "..."}). A quote opened and never closed is refused, never read as running to the end.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class CommandWords {

    private CommandWords() {
    }

    /**
     * Splits a command line into the words Docker runs, a quoted word whole and its quotes dropped.
     *
     * @param field the field the line was given in, which a refusal names
     * @return the line's words; empty for a blank line
     * @throws Violations {@code command_unbalanced_quote} for a quote the line never closes
     */
    public static @NonNull List<String> split(@NonNull String line, @NonNull String field) {
        List<String> words = new ArrayList<>();
        char open = read(line, words);
        if (open != 0) throw Violations.ofField(field, line, unbalanced(open));
        return words;
    }

    /** A field validator refusing a command whose quote is never closed, so no write stores one. */
    public static @NonNull ValidationResult refuseUnbalanced(@Nullable String line,
                                                             @NonNull ValidationContext context) {
        if (line == null) return ValidationResult.valid();
        char open = read(line, new ArrayList<>());
        return open == 0 ? ValidationResult.valid() : ValidationResult.invalid(unbalanced(open));
    }

    /**
     * Reads the line's words into {@code words}.
     *
     * @return the quote still open at the line's end, 0 when none is
     */
    private static char read(@NonNull String line, @NonNull List<String> words) {
        StringBuilder current = new StringBuilder();
        char quote = 0;
        boolean started = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
                else current.append(c);
            } else if (c == '\'' || c == '"') {
                quote = c;
                started = true;
            } else if (Character.isWhitespace(c)) {
                if (started) {
                    words.add(current.toString());
                    current.setLength(0);
                    started = false;
                }
            } else {
                current.append(c);
                started = true;
            }
        }
        if (started) words.add(current.toString());
        return quote;
    }

    private static @NonNull Microcopy unbalanced(char quote) {
        return HohenheimMicrocopy.VIOLATIONS.of("command_unbalanced_quote").withArg("quote", String.valueOf(quote));
    }
}
