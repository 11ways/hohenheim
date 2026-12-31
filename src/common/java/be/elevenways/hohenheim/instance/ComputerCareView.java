package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * What Hohenheim keeps watch of in the place one computer backs up into, and what this reader can do about it; each
 * press is null for one who may not, and each sentence while it is not so.
 *
 * @param keeps         how many backups its computer keeps
 * @param heldBack      what the computer removed and can still be put back
 * @param full          that it is nearly full, or takes no new backup
 * @param refuses       whether it is the latter
 * @param removed       that more than a third of it was removed, until somebody answers that
 * @param removedDetail when and from where, beside {@code removed}
 * @param damaged       that a check found damage
 * @param putBackNote   what the computer does, or somebody has to do on it, after the place was put back
 * @param forget        the lines for that of a computer whose Borg is its owner's own
 * @param copies        what it can be put back to, the newest first
 * @param newest        the id of the first of them, empty for none
 * @param putBack       puts it back to one of them
 * @param makeRoom      gives those up and frees the room
 * @param leave         leaves a removal as it is
 * @param settings      where the limit and what it keeps are changed
 * @param filesLine     makes the line for a computer that only gets files back
 * @param takeOver      makes the line for a computer that takes over
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record ComputerCareView(@NonNull Microcopy keeps, @Nullable Microcopy heldBack, @Nullable Microcopy full,
                               boolean refuses, @Nullable Microcopy removed, @Nullable Microcopy removedDetail,
                               @Nullable Microcopy damaged, @Nullable Microcopy putBackNote, @Nullable String forget,
                               @NonNull List<Copy> copies, @NonNull String newest, @Nullable InvokeActionState putBack,
                               @Nullable InvokeActionState makeRoom, @Nullable InvokeActionState leave,
                               @Nullable String settings, @Nullable InvokeActionState filesLine,
                               @Nullable InvokeActionState takeOver) {

    /** One copy: its id, and when it was taken with what it holds. */
    @HawkeyeClass
    public record Copy(@NonNull String id, @NonNull Microcopy words) {
    }
}
