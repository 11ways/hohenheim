package be.elevenways.hohenheim;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.resource.TextedCell;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.BadgeVariant;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * THE state cell: a badge that answers in a word, and the lines that explain it underneath.
 *
 * AIDEV-NOTE: build it through {@link #of(WordedState, Microcopy)} (or {@link #of(StateBadge, Microcopy, Microcopy)}
 * for a badge reading a measured value), so the token, variant and word come from the state's enum member; it
 * replaced five hand-rolled cell styles (string branches, {@code default} switches, a near-copy for an address's
 * HTTPS) onto this one record and {@code cell/state-line.hwk}.
 * AIDEV-NOTE: a list floors a cell at its words ({@link TextedCell}, zenit-cms's words floor), and a cell without them
 * is cut to nothing before its row turns into a card (S5.7: "Works B..." at 390). A cell built with its reader
 * carries them ({@link #withWords}): the line a list row draws, in the reader's words.
 *
 * @param state   the state's token, rendered as {@code data-state}
 * @param variant the state's badge variant
 * @param label   the short answer on the badge, null for a state with no answer of its own, said in its note alone
 * @param detail  the line under it, null when the answer needs none
 * @param link    a line linking to what stands behind the state (an address's certificate), null when there is none
 * @param url     where {@code link} leads, null when {@code link} is
 * @param note    the last line (a certificate's last renewal error, its expiry), null when there is none
 * @param words   the line a list row draws, in its reader's words, null for a cell built without its reader
 * @author Jelle De Loecker
 * @since  0.2.0
 */
@HawkeyeClass
public record StateLineCell(
    @NonNull String state,
    @NonNull BadgeVariant variant,
    @Nullable Microcopy label,
    @Nullable Microcopy detail,
    @Nullable String link,
    @Nullable String url,
    @Nullable Microcopy note,
    @Nullable String words
) implements TextedCell {

    /** A cell without its words yet. */
    public StateLineCell(@NonNull String state, @NonNull BadgeVariant variant, @Nullable Microcopy label,
                         @Nullable Microcopy detail, @Nullable String link, @Nullable String url,
                         @Nullable Microcopy note) {
        this(state, variant, label, detail, link, url, note, null);
    }

    /** @return the cell of a state that words itself, with {@code detail} under its badge */
    public static @NonNull StateLineCell of(@NonNull WordedState state, @Nullable Microcopy detail) {
        return of(state, state.label(), detail);
    }

    /** @return the cell of a state whose badge reads {@code label} (a measured value) in the state's colour */
    public static @NonNull StateLineCell of(@NonNull StateBadge state, @NonNull Microcopy label,
                                            @Nullable Microcopy detail) {
        return new StateLineCell(state.token(), state.variant(), label, detail, null, null, null);
    }

    /**
     * @return the cell of a state with no answer of its own, said as one plain line and no badge (a silent server's
     *         app: "Last seen 14:02")
     */
    public static @NonNull StateLineCell line(@NonNull String state, @NonNull Microcopy line) {
        return new StateLineCell(state, BadgeVariant.SECONDARY, null, null, null, null, line);
    }

    /** @return whether this cell shows {@code state}, so a reader of the cell compares members, never tokens */
    public boolean is(@NonNull StateBadge state) {
        return this.state.equals(state.token());
    }

    /** @return this cell with {@code note} as its last line */
    public @NonNull StateLineCell withNote(@Nullable Microcopy note) {
        return new StateLineCell(this.state, this.variant, this.label, this.detail, this.link, this.url, note,
            this.words);
    }

    /** @return this cell with a line reading {@code link} that leads to {@code url} */
    public @NonNull StateLineCell withLink(@NonNull String link, @NonNull String url) {
        return new StateLineCell(this.state, this.variant, this.label, this.detail, link, url, this.note, this.words);
    }

    /**
     * @return this cell with the words a list row draws of it: the badge, then its link and its note set apart by a
     *         middle dot as the row draws them; the reason a row keeps unseen (its detail) is no part of them
     */
    public @NonNull StateLineCell withWords(@NonNull AccessContext reader) {
        StringBuilder said = new StringBuilder();
        String lines = this.link;
        if (this.note != null) {
            String note = reader.text(this.note);
            lines = lines == null ? note : lines + " \u00B7 " + note;
        }
        if (this.label != null) {
            said.append(reader.text(this.label));
        }
        if (lines != null) {
            said.append(said.isEmpty() ? "" : " ").append(lines);
        }
        return new StateLineCell(this.state, this.variant, this.label, this.detail, this.link, this.url, this.note,
            said.toString());
    }

    /** @return the line a list row draws; without it, the badge's word or the note, which the reader resolves */
    @Override
    public @NonNull Object text() {
        return this.words != null ? this.words : this.label != null ? this.label : this.note != null ? this.note : "";
    }
}
