package be.elevenways.hohenheim.cluster;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * What a master shows of a linked server that was put back to an earlier state, on that server's page.
 *
 * @param lines what differs between what the master remembers and what that server has now, or why that is not known,
 *              one sentence each
 * @param goOn  the button taking in what it has now, null while that is not known or something may not be forgotten
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record RestoredServer(@NonNull List<Microcopy> lines, @Nullable InvokeActionState goOn) {

    public RestoredServer {
        lines = List.copyOf(lines);
    }
}
