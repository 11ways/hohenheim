package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * How far a computer is that is being connected by the line of its place's page.
 *
 * @param line     what is pasted on the computer, null once it was opened or its hour is over
 * @param lineNote until when the line works, or why there is none
 * @param steps    what happened so far, oldest first
 * @param waits    what is waited for, null once the first backup arrived
 * @param waitsFor more of that
 * @param finished whether the first backup arrived
 * @param next     when the next backup is made, null before the first
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record ComputerConnecting(@Nullable String line, @NonNull Microcopy lineNote, @NonNull List<Step> steps,
                                 @Nullable Microcopy waits, @Nullable Microcopy waitsFor, boolean finished,
                                 @Nullable Microcopy next) {

    /**
     * One thing that happened.
     *
     * @param detail when, and from where or by whom
     */
    @HawkeyeClass
    public record Step(@NonNull Microcopy title, @NonNull Microcopy detail) {
    }
}
