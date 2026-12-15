package be.elevenways.hohenheim.test;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.text.HtmlEscape;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What a page shows a person, and what no shown text may hold: a journey asserts the words it expects, and this the
 * words nobody would accept beside them (a Java object printed as itself, "None" for an empty cell, a stray dot).
 *
 * AIDEV-NOTE: the visible text is read from the served markup, not a browser: scripts, styles, templates, comments
 * and the head are left out, every tag but an inline phrase tag (a, b, em, strong, code...) and a microcopy wrapper
 * (Microcopy.WRAPPER_TAG: a list's items are each one, their commas between them) ends a line, so a cell's words
 * stand on their own line and a part that says nothing leaves a line of its own punctuation. Attribute values are
 * never shown text.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ShownText {

    private static final Pattern HIDDEN = Pattern.compile(
        "(?is)<(script|style|head|template)\\b.*?</\\1\\s*>|<!--.*?-->");
    private static final Pattern PHRASE_TAG = Pattern.compile("(?i)</?(a|abbr|b|bdi|bdo|code|em|i|kbd|mark|q|s|samp"
        + "|small|strong|sub|sup|time|u|var|" + Pattern.quote(Microcopy.WRAPPER_TAG) + ")(\\s[^>]*)?>");
    private static final Pattern TAG = Pattern.compile("<[^>]*>");

    /** What no shown text holds, by what it is. */
    private static final Map<String, Pattern> FLAWS = new LinkedHashMap<>();

    static {
        FLAWS.put("a Java object printed as itself", Pattern.compile(
            "@[0-9a-f]{6,}|CellSt|Optional\\[|\\b[A-Z][A-Za-z]+\\[[a-z][A-Za-z]*="));
        FLAWS.put("the word null", Pattern.compile("\\bnull\\b"));
        FLAWS.put("\"None\" as a whole cell", Pattern.compile("^None$"));
        FLAWS.put("empty parentheses", Pattern.compile("\\(\\s*\\)"));
        FLAWS.put("doubled or stray punctuation", Pattern.compile(
            "\\.\\s+\\.|,\\s*,|\\s,|\\s\\.(\\s|$)|(?<!\\.)\\.\\.(?!\\.)|^[.,;:]+$"));
        FLAWS.put("a microcopy key shown raw", Pattern.compile("\\bspeed_[a-z_]+"));
        FLAWS.put("no cores counted as zero", Pattern.compile("\\b0 (cores?|threads?|kernen|kern)\\b"));
        FLAWS.put("an unknown printed as a number", Pattern.compile("\\bNaN\\b|\\bInfinity\\b"));
    }

    private ShownText() {
    }

    /** @return the text a page shows, one line per block of it, blank lines left out */
    public static @NonNull String of(@NonNull String html) {
        String shown = HIDDEN.matcher(html).replaceAll("\n");
        shown = PHRASE_TAG.matcher(shown).replaceAll("");
        shown = TAG.matcher(shown).replaceAll("\n");
        StringBuilder decoded = new StringBuilder(shown.length());
        for (int at = 0; at < shown.length(); ) {
            HtmlEscape.Reference reference = HtmlEscape.reference(shown, at);
            if (reference == null) {
                decoded.append(shown.charAt(at++));
            } else {
                decoded.append(reference.characters());
                at = reference.end();
            }
        }
        List<String> lines = new ArrayList<>();
        for (String line : decoded.toString().split("\n")) {
            String words = line.replaceAll("\\s+", " ").strip();
            if (!words.isEmpty()) {
                lines.add(words);
            }
        }
        return String.join("\n", lines);
    }

    /** @return every shown line holding a flaw, as "what it is: the line" */
    public static @NonNull List<String> flaws(@NonNull String shown) {
        List<String> found = new ArrayList<>();
        for (String line : shown.split("\n")) {
            String words = line.strip();
            FLAWS.forEach((what, pattern) -> {
                if (pattern.matcher(words).find()) {
                    found.add(what + ": " + words);
                }
            });
        }
        return found;
    }

    /** Requires that the text a page or a read shows holds none of the flaws no person would accept. */
    public static void assertNothingBroken(@NonNull String what, @NonNull String shown) {
        assertThat(flaws(shown)).as(what + ": nothing shown that no person would accept").isEmpty();
    }
}
