package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.zenit.cms.common.render.action.PageFormState;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * One server of the cluster on an app's Move tab: where the app could move to, or why it cannot now.
 *
 * @param state the resolved words of why this server cannot be chosen (the app runs there, it is silent, it runs
 *              another build), blank when it can
 * @param form  the move's form preset with this server, null when it cannot be chosen
 */
@HawkeyeClass
public record MoveServerView(
    @NonNull String name,
    @NonNull String token,
    @NonNull String state,
    @Nullable PageFormState form
) {
}
