package be.elevenways.hohenheim;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.util.TokenVocabulary;
import be.elevenways.zenit.common.microcopy.CopyCase;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * The cards of what a project may use, each one part of it: the declaring home of their tokens (the form's groups)
 * and of their titles.
 *
 * AIDEV-NOTE: an activity fact stores the parts a save changed as their tokens joined by a space
 * ({@link #stored}), and reads them back in the reader's words ({@link #listed}), never as stored labels.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum ProjectAllowancePart implements TokenVocabulary {

    TEMPLATES("templates", HohenheimMicrocopy.PROJECT.of("allowance_templates")),
    HOSTS("hosts", HohenheimMicrocopy.PROJECT.of("allowance_hosts")),
    DATABASES("databases", HohenheimMicrocopy.PROJECT.of("allowance_databases")),
    QUOTA("quota", HohenheimMicrocopy.PROJECT.of("allowance_quota"));

    private final @NonNull String token;
    private final @NonNull Microcopy title;

    ProjectAllowancePart(@NonNull String token, @NonNull Microcopy title) {
        this.token = token;
        this.title = title;
    }

    @Override
    public @NonNull String token() {
        return this.token;
    }

    /** @return the card's title */
    public @NonNull Microcopy title() {
        return this.title;
    }

    /** @return the parts as an activity fact stores them */
    public static @NonNull String stored(@NonNull List<ProjectAllowancePart> parts) {
        List<String> tokens = new ArrayList<>(parts.size());
        for (ProjectAllowancePart part : parts) {
            tokens.add(part.token);
        }
        return String.join(" ", tokens);
    }

    /** @return the stored parts in running words ("templates and servers"); null when a token names no part */
    public static @Nullable Microcopy listed(@NonNull String stored) {
        List<Microcopy> words = new ArrayList<>();
        for (String token : stored.trim().split("\\s+")) {
            ProjectAllowancePart part = TokenVocabulary.find(values(), token);
            if (part == null) {
                return null;
            }
            words.add(CopyCase.SENTENCE.of(part.title));
        }
        return words.isEmpty() ? null : Microcopy.list(words);
    }
}
