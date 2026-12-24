package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.protoblast.common.key.IdentifierKey;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.routing.RouteScope;
import be.elevenways.zenit.server.peer.KeptRow;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The row whose stored status speaks for an app's runtime, as the panel's pages and power verbs ask it: this server's
 * app through its own releases, a linked server's app through the releases this server keeps of that server.
 *
 * AIDEV-NOTE: a linked server's app is never looked up under its id here, which names another record of this server.
 * AIDEV-NOTE: read once per drawn row object for the whole request, so Stop, Restart and the console line of one page
 * share one read; a row loaded again (after a verb changed it) is read again.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class AppRuntimes {

    private static final IdentifierKey<Map<Row, Row>> READ = IdentifierKey.of("hohenheim", "app_runtimes");

    private AppRuntimes() {
    }

    /** @return the runtime row of one app: an application's serving release, else the app's own row */
    static @NonNull Row of(@NonNull Row app) {
        return among(List.of(app)).apply(app);
    }

    /**
     * {@link #of} for a page of apps, in one read of this server's releases and one of the kept ones, neither made for
     * a page without an application.
     *
     * @return per app of the page, its runtime row
     */
    static @NonNull Function<Row, Row> among(@NonNull List<Row> apps) {
        Map<Row, Row> read = RouteScope.memo(READ, IdentityHashMap::new);
        List<Row> own = new ArrayList<>();
        for (Row app : apps) {
            if (read.containsKey(app)) {
                continue;
            }
            if (app instanceof KeptRow kept) {
                read.put(app, keptRuntimeOf(kept));
            } else {
                own.add(app);
            }
        }
        if (!own.isEmpty()) {
            Map<Integer, Row> runtimes = ApplicationReleases.runtimeRows(own);
            for (Row app : own) {
                read.put(app, runtimes.getOrDefault((Integer) app.get(InstanceModel.ID), app));
            }
        }
        return app -> read.getOrDefault(app, app);
    }

    /** @return the kept serving release of a linked server's application, else its own kept row */
    private static @NonNull Row keptRuntimeOf(@NonNull KeptRow app) {
        if (!InstanceKinds.isReleaseManaged(app.get(InstanceModel.KIND))) {
            return app;
        }
        Row serving = ApplicationReleases.servingAmong(ClusterLists.grouped(Models.get(InstanceModel.class),
            InstanceModel.MODEL_ID, InstanceModel.GENERATED_FOR_ID.getName())
            .getOrDefault(ClusterLists.sibling(app, app.key()), List.of()));
        return serving == null ? app : serving;
    }
}
