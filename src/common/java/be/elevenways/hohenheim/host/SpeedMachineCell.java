package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ListStyle;
import be.elevenways.zenit.cms.common.resource.TextedCell;
import be.elevenways.zenit.common.ui.BadgeVariant;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * A machine's cell in the speed view (board FO178 screen 2): its name, which Hohenheim holds it when another one does,
 * its quiet hardware line after a space, and its marks ("Uneven", "On battery") as badges after it.
 *
 * @param name  the machine's or computer's name, content
 * @param where "on daystrom" for a machine a managed Hohenheim holds, null for this one's own and a computer's
 * @param line  "AMD Ryzen 9 5950X, 16 cores, a real machine", "added by hand", or null when nothing is known of it
 * @param marks its badges, in the board's order
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record SpeedMachineCell(@NonNull String name, @Nullable Microcopy where, @Nullable Microcopy line,
                               @NonNull List<Mark> marks) implements TextedCell {

    /**
     * One badge of a machine.
     *
     * @param label   its word
     * @param variant its badge's variant
     */
    @HawkeyeClass
    public record Mark(@NonNull Microcopy label, @NonNull BadgeVariant variant) {
    }

    /** @return the cell as one run of words: the name, where it is held, its line and its marks, as an export reads it */
    @Override
    public @NonNull Object text() {
        List<Microcopy> parts = new ArrayList<>();
        parts.add(Microcopy.literal(this.name));
        if (this.where != null) {
            parts.add(this.where);
        }
        if (this.line != null) {
            parts.add(this.line);
        }
        for (Mark mark : this.marks) {
            parts.add(mark.label());
        }
        return Microcopy.list(parts, ListStyle.UNITS);
    }

    /** @return the name alone: the line and the badges wrap after it */
    @Override
    public @NonNull Object floorText() {
        return this.name;
    }
}
