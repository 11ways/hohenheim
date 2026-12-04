package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Supplier;

/**
 * What an app in a move between servers of the cluster refuses: it is moving away ({@link InstanceModel#MOVE_TO}) or
 * still arriving ({@link InstanceModel#MOVE_FROM}), so every verb on it and every change of its sites' addresses is
 * refused in words, but the move's own steps, which run inside {@link #run} for that app.
 *
 * AIDEV-NOTE: the scope is per thread and per app: a move's steps (the source's take-out-of-service, the landing's
 * first start, a settle's take-back) run on the thread that holds the scope for that app alone, so a rival person's
 * delete on another thread is refused, and so is a move of another app this thread happens to run. A trashed record
 * that moved away is out of every move: its delete for good is the trash's.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class MoveWork {

    private static final ThreadLocal<Set<Integer>> OWN = new ThreadLocal<>();

    private static volatile boolean installed;

    private MoveWork() {
    }

    /** Runs a step of the move of the app {@code appId}, which its refusals do not stop. */
    public static void run(int appId, @NonNull Runnable step) {
        supply(appId, () -> {
            step.run();
            return null;
        });
    }

    /** {@link #run} with a result. */
    public static <T> T supply(int appId, @NonNull Supplier<T> step) {
        Set<Integer> own = OWN.get();
        boolean outer = own == null;
        if (outer) {
            own = new HashSet<>();
            OWN.set(own);
        }
        boolean added = own.add(appId);
        try {
            return step.get();
        } finally {
            if (added) {
                own.remove(appId);
            }
            if (outer) {
                OWN.remove();
            }
        }
    }

    /** @return why the app cannot be changed now, in a move, outside that move's own steps; null when it can */
    public static @Nullable Microcopy refusal(@Nullable Row app) {
        if (app == null || app.get(InstanceModel.DELETED_AT) != null) {
            return null;
        }
        Set<Integer> own = OWN.get();
        if (own != null && own.contains(app.get(InstanceModel.ID))) {
            return null;
        }
        String name = String.valueOf((Object) app.get(InstanceModel.NAME));
        if (app.get(InstanceModel.MOVE_TO) != null) {
            return HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_moving").withArg("name", name)
                .withArg("server", InstanceModel.movedToName(app));
        }
        if (app.get(InstanceModel.MOVE_FROM) != null) {
            return HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_arriving").withArg("name", name);
        }
        return null;
    }

    /** @throws Violations in the words of {@link #refusal} */
    public static void require(@Nullable Row app) {
        Microcopy refused = refusal(app);
        if (refused != null) {
            throw Violations.ofForm(refused);
        }
    }

    /**
     * Installs the refusal of a person's change to an app in a move, its sites and their addresses: what the move
     * carried is what lands, so a site or address changed after it would be lost there or left behind here, and an
     * app changed or removed meanwhile could end on no server. Idempotent, called at the MODULES boot stage.
     *
     * AIDEV-NOTE: only a person's writes (a caller's identity) are refused: the system's own bookkeeping of a site
     * (its health, its certificate's renewal) goes on through a move, and the move's own writes run in {@link #run}.
     */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        InstanceModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row != null && row.get(InstanceModel.ID) != null && byPerson()) {
                require(StoredRows.of(Models.get(InstanceModel.class), row));
            }
        });
        InstanceModel.SCHEMA.addBeforeRemoveHook(context -> {
            if (byPerson()) {
                context.eachDoomedRow(MoveWork::require);
            }
        });
        SiteModel.SCHEMA.addBeforeValidateHook(context -> {
            if (byPerson()) {
                requireAppFree(siteRow(context));
            }
        });
        SiteDomainModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row == null || !byPerson()) {
                return;
            }
            Row stored = StoredRows.of(Models.get(SiteDomainModel.class), row);
            Object siteId = row.afterWrite(SiteDomainModel.SITE_ID, stored);
            requireAppFree(siteId == null ? null : Models.get(SiteModel.class).findById(siteId));
        });
        SiteModel.SCHEMA.addBeforeRemoveHook(context -> {
            if (byPerson()) {
                context.eachDoomedRow(MoveWork::requireAppFree);
            }
        });
        SiteDomainModel.SCHEMA.addBeforeRemoveHook(context -> {
            if (byPerson()) {
                context.eachDoomedRow(doomed -> requireAppFree(Models.get(SiteModel.class)
                    .findById(doomed.get(SiteDomainModel.SITE_ID))));
            }
        });
    }

    private static @Nullable Row siteRow(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null) {
            return null;
        }
        Row stored = StoredRows.of(Models.get(SiteModel.class), row);
        Row judged = new Row(row);
        judged.set(SiteModel.INSTANCE_ID, row.afterWrite(SiteModel.INSTANCE_ID, stored));
        return judged;
    }

    /** @throws Violations when the site serves an app in a move */
    private static void requireAppFree(@Nullable Row site) {
        Integer appId = site == null ? null : site.get(SiteModel.INSTANCE_ID);
        if (appId != null) {
            require(Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(appId)).first());
        }
    }

    private static boolean byPerson() {
        ExecutionIdentity identity = ExecutionIdentity.current();
        return identity != null && identity.kind() == ExecutionIdentity.Kind.CALLER;
    }
}
