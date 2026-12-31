package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The dialog that says how the files of a computer's backups are got back.
 *
 * @param asked what the page was asked it with, new at each press that opens it; empty while nobody asked
 * @param other whether it opens at the part for another computer, where its presses come back to
 * @param files makes the line for a computer that only gets files back
 * @param takes makes the line for a computer that takes over, null for a reader who may not
 * @param lost  ends the key of the computer itself, null while it has none or the reader may not
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record ComputerRestoreView(@NonNull String asked, boolean other, @NonNull InvokeActionState files,
                                  @Nullable InvokeActionState takes, @Nullable InvokeActionState lost) {
}
