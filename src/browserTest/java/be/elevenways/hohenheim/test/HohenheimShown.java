package be.elevenways.hohenheim.test;

import be.elevenways.zenit.bench.ShownModels;
import be.elevenways.zenit.browsertest.ShownText;

/**
 * Hohenheim's judge of what a page shows: the framework's flaws, a Speed or program word's key shown raw, and a
 * placeholder the firmware left shown as a model.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class HohenheimShown {

    public static final ShownText TEXT = ShownText.judge().rawKeys("speed", "bench")
        .parts(ShownModels.FLAW, ShownModels::firmwarePlaceholder);

    private HohenheimShown() {
    }
}
