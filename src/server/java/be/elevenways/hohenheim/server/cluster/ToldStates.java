package be.elevenways.hohenheim.server.cluster;

import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelChanges;
import be.elevenways.zenit.server.peer.SharedStates;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * What makes this server tell its master of a state kind at once: the committed writes of the models it is read from.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ToldStates {

    private ToldStates() {
    }

    /** Tells the master of the kinds at every committed write of the model; called once per process and model. */
    public static void movedBy(@NonNull Model model, @NonNull Identifier... kinds) {
        ModelChanges.listenRows(model, rows -> {
            for (Identifier kind : kinds) {
                SharedStates.changed(kind, model.getResolvedDatasource());
            }
        });
    }
}
