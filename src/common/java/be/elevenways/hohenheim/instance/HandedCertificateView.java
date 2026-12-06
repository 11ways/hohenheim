package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.common.routing.RouteTarget;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * One certificate handed to an app, as its Network tab says it (board FO154 screen 7), every word in the reader's
 * language.
 *
 * @param name     the name the certificate is for, its link's words
 * @param target   the certificate's own page, null where the reader may not open it
 * @param folder   the folder in the app its files are in
 * @param renewal  what a renewal does, as a sentence
 * @param failure  why its order, or the files or the restart or signal after the last renewal, failed and when;
 *                 null when nothing did
 * @param ordering that its certificate is being ordered now, null when it is not
 * @param takeBack the take back as this reader is offered it, null for none
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record HandedCertificateView(String name, @Nullable RouteTarget target, String folder, String renewal,
                                    @Nullable String failure, @Nullable String ordering,
                                    @Nullable InvokeActionState takeBack) {
}
