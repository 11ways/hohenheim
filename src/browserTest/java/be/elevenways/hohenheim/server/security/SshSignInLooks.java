package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.model.SshProgramModel;
import be.elevenways.hohenheim.model.SshSignInModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import com.microsoft.playwright.Page;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * How the journeys of the SSH sign-ins look at them: their rows as they are stored now, and the pictures of their pages.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class SshSignInLooks {

    private SshSignInLooks() {
    }

    /** @return the sign-in as it is stored now */
    static Row stored(Row signIn) {
        return Models.get(SshSignInModel.class).find().noCache().where(SshSignInModel.ID.eq(signIn.get(SshSignInModel.ID))).first();
    }

    /** @return what was started in it, in its order */
    static List<Row> programs(Row signIn) {
        return Models.get(SshProgramModel.class).find().noCache().where(SshProgramModel.SIGN_IN_ID.eq(signIn.get(SshSignInModel.ID)))
            .orderBy(SshProgramModel.FIRST_AT, SortOrder.ASC).all();
    }

    /** Pictures a page in both languages at both widths. */
    static void draw(Page page, Consumer<String> open, Path folder, String path, String name) {
        for (String language : List.of("en", "nl")) {
            for (int width : List.of(1440, 390)) {
                page.context().setExtraHTTPHeaders(Map.of("Accept-Language", language));
                page.setViewportSize(width, 900);
                open.accept(path);
                page.screenshot(new Page.ScreenshotOptions().setPath(folder.resolve(name + "-" + language + "-" + width + ".png"))
                    .setFullPage(true));
            }
        }
        page.setViewportSize(1440, 900);
    }
}
