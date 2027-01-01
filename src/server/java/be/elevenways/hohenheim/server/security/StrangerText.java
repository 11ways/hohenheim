package be.elevenways.hohenheim.server.security;

import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * Text a stranger typed, made fit to store and show: every character that does something instead of being read is drawn.
 *
 * AIDEV-NOTE: done once, before the text is stored, so no page, tool, search or log has to remember it. It is still
 * text from a stranger: escaped by whatever shows it, never made a link, never an instruction.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class StrangerText {

    private static final int CONTROL_PICTURES = 0x2400;
    private static final int PICTURE_OF_DELETE = 0x2421;
    private static final int DELETE = 0x7f;

    private StrangerText() {
    }

    /**
     * @param text what was typed
     * @param most the most characters kept, an ellipsis after a text that had more
     * @return the text with its control characters as their pictures, and what has no picture or turns or hides text
     *         (bidirectional marks, zero-width characters, halves of a pair, unassigned ones) as its number
     */
    public static @NonNull String shown(@NonNull String text, int most) {
        StringBuilder shown = new StringBuilder(Math.min(text.length(), most) + 1);
        for (int i = 0; i < text.length(); ) {
            int c = text.codePointAt(i);
            i += Character.charCount(c);
            String drawn = drawn(c);
            if (shown.length() + drawn.length() > most) {
                return shown.append('\u2026').toString();
            }
            shown.append(drawn);
        }
        return shown.toString();
    }

    private static @NonNull String drawn(int c) {
        if (c < ' ') {
            return Character.toString(CONTROL_PICTURES + c);
        }
        if (c == DELETE) {
            return Character.toString(PICTURE_OF_DELETE);
        }
        return switch (Character.getType(c)) {
            case Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED,
                Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> "\\u{" + Integer.toHexString(c) + '}';
            default -> Character.toString(c);
        };
    }
}
