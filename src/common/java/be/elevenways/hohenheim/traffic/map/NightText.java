package be.elevenways.hohenheim.traffic.map;

import be.elevenways.zenit3d.common.shape.TextBatch;
import be.elevenways.zenit3d.common.surface.Surface;
import be.elevenways.zenit3d.common.text.TextAnchor;
import be.elevenways.zenit3d.common.text.TextLabel;
import be.elevenways.zenit3d.common.text.TextSheet;
import be.elevenways.zenit3d.common.text.TextStyle;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.HashMap;
import java.util.Map;

/**
 * The world map's words: one sheet of pictures drawn by two layers, one under what lands on a plate and one over it.
 * Each word keeps a label by its place's name, so a figure that rolls shows its last picture until the next is painted.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class NightText {

    private final TextSheet sheet = new TextSheet(1);
    final TextBatch under = new TextBatch(this.sheet);
    final TextBatch over = new TextBatch(this.sheet);
    private final Map<String, TextLabel> labels = new HashMap<>();

    void attach(@NonNull Surface surface) {
        this.sheet.attach(surface);
    }

    void detach() {
        this.sheet.detach();
    }

    /** @return whether a word waits to be painted */
    boolean painting() {
        return this.sheet.pending() > 0;
    }

    /** @return the width of the place's word as it is shown now, 0 before it was ever painted */
    float width(@NonNull String place, @NonNull String text, @NonNull TextStyle style) {
        return this.label(place, text, style).width();
    }

    void write(@NonNull TextBatch layer, @NonNull String place, @NonNull String text, @NonNull TextStyle style,
               float x, float baseline, @NonNull TextAnchor anchor, int rgba) {
        layer.text(this.label(place, text, style), x, baseline, anchor, rgba);
    }

    private @NonNull TextLabel label(@NonNull String place, @NonNull String text, @NonNull TextStyle style) {
        TextLabel label = this.labels.get(place);
        if (label == null || !label.style().equals(style)) {
            if (label != null) {
                this.sheet.release(label);
            }
            label = this.sheet.label(style);
            this.labels.put(place, label);
        }
        label.set(text);
        return label;
    }
}
