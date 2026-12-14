package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.operation.Availability;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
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

    /** The addresses of their own whose move's steps this thread runs ({@link #supplySite}). */
    private static final ThreadLocal<Set<Integer>> OWN_SITES = new ThreadLocal<>();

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
        return scoped(OWN, appId, step);
    }

    /** {@link #supply} for a step of the move of the address of its own {@code siteId} (SiteMoveFacts). */
    public static <T> T supplySite(int siteId, @NonNull Supplier<T> step) {
        return scoped(OWN_SITES, siteId, step);
    }

    /** {@link #supplySite} without a result. */
    public static void runSite(int siteId, @NonNull Runnable step) {
        supplySite(siteId, () -> {
            step.run();
            return null;
        });
    }

    /** @return whether this thread runs a step of the move of the address {@code siteId} */
    static boolean ownSite(@Nullable Integer siteId) {
        Set<Integer> own = OWN_SITES.get();
        return own != null && siteId != null && own.contains(siteId);
    }

    private static <T> T scoped(@NonNull ThreadLocal<Set<Integer>> scope, int id, @NonNull Supplier<T> step) {
        Set<Integer> own = scope.get();
        boolean outer = own == null;
        if (outer) {
            own = new HashSet<>();
            scope.set(own);
        }
        boolean added = own.add(id);
        try {
            return step.get();
        } finally {
            if (added) {
                own.remove(id);
            }
            if (outer) {
                scope.remove();
            }
        }
    }

    /**
     * THE availability of a verb on an app that a move refuses ({@link #refusal}): asked before the verb waits for
     * the record the move holds, so it is refused in the move's words at once.
     */
    public static final Availability<Row> NOT_MOVING = (app, access) -> refusal(app);

    /** @return why the app cannot be changed now, in a move, outside that move's own steps; null when it can */
    public static @Nullable Microcopy refusal(@Nullable Row app) {
        if (app == null || app.get(InstanceModel.DELETED_AT) != null) {
            return null;
        }
        Set<Integer> own = OWN.get();
        if (own != null && own.contains(app.get(InstanceModel.ID))) {
            return null;
        }
        return inMove(String.valueOf((Object) app.get(InstanceModel.NAME)),
            app.get(InstanceModel.MOVE_TO) != null ? InstanceModel.movedToName(app) : null, "move_server_moving",
            app.get(InstanceModel.MOVE_FROM) != null);
    }

    /**
     * THE words of a record in a move, an app's and an address's alike.
     *
     * @param movingTo  the name of the server it moves to, null when it does not
     * @param movingKey the words said of one that moves away, given its name and that server's
     * @param arriving  whether it still arrives here
     * @return null for a record in no move
     */
    static @Nullable Microcopy inMove(@NonNull String name, @Nullable String movingTo, @NonNull String movingKey,
                                      boolean arriving) {
        if (movingTo != null) {
            return HohenheimMicrocopy.INSTANCE_MIGRATE.of(movingKey).withArg("name", name).withArg("server", movingTo);
        }
        return arriving ? HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_arriving").withArg("name", name) : null;
    }

    /** @throws Violations in the words of {@link #refusal} */
    public static void require(@Nullable Row app) {
        Microcopy refused = refusal(app);
        if (refused != null) {
            throw Violations.ofForm(refused);
        }
    }

    /**
     * Whether the system's own trigger skips the app now: it is in a move outside that move's own steps, and the
     * trigger waits a move out ({@link DeployTrigger#waitsOutMove}); said once in the log, nothing stamped on the app.
     *
     * AIDEV-NOTE: a skipped trigger runs again by its own schedule (a sweep, the next poll) after the move; a person's
     * trigger and a schedule's step are refused in words instead ({@link #require}). Asked before the operation's
     * claim on purpose: a move that starts after this check holds that claim, so the work then meets the claim (refused
     * as any rival operation is) or, once the move stamped the app, the move's own refusal; it never runs on the app.
     */
    public static boolean waitsOut(@Nullable Row app, @NonNull DeployTrigger trigger) {
        if (!trigger.waitsOutMove() || refusal(app) == null) {
            return false;
        }
        Blast.log("MOVE: the", trigger.word(), "work on", app.get(InstanceModel.NAME), "waits until its move ended");
        return true;
    }

    /**
     * One kind of record whose code a move carries: its codes, its model, whether a record of it is in the trash
     * (a kind without a trash answers false) and how a record of it is named in a refusal.
     */
    public record Coded(RecordCodeBehaviour.@NonNull Allocated codes, @NonNull Model model,
                        @NonNull Predicate<Row> inTrash, @NonNull Function<Row, Microcopy> named) {
    }

    /**
     * Makes {@code code} the current code of the moved record {@code id} here, in the caller's transaction, first
     * taking it from what holds it when that is a record gone, or one in the trash that is the leftover of the same
     * app ({@code leftover}).
     *
     * AIDEV-NOTE: a move away gives its codes up (AppMoves.forgetCode, MovedSites.retire); one whose give-up never ran
     * (a stop or a failure between its retire and that) leaves them current on its leftover, and the app coming back
     * was refused its own code ("C215 already names another record here", live 2026-12-04). A living holder is never
     * taken from, whatever else it shares with the app: it may still serve another site.
     *
     * @param server this server's name, as the refusal says it
     * @return the key the code was taken from, null when nothing here held it
     * @throws DomainRefusal (IN_USE) naming the record that holds it here, and whether it is in the trash
     */
    @SuppressWarnings("unchecked")
    public static @Nullable String adoptCode(@NonNull Coded kind, int id, @NonNull String code,
                                             @NonNull Predicate<Row> leftover, @NonNull String server) {
        Model model = kind.model();
        String holder = RecordCodes.keyOfCode(model.getModelId(), code);
        String taken = null;
        if (holder != null && !holder.equals(String.valueOf(id))
                && code.equalsIgnoreCase(RecordCodes.codeUnjudged(model.getModelId(), holder))) {
            Row held = model.find().withTrashed().noCache()
                .where(((Field<Object, ?>) model.getPrimaryKeyField()).eq(Integer.valueOf(holder))).first();
            boolean trashed = held != null && kind.inTrash().test(held);
            if (held != null && !(trashed && leftover.test(held))) {
                throw new DomainRefusal(ZenitRefusalReason.IN_USE, "code " + code + " is held here by " + holder,
                    HohenheimMicrocopy.INSTANCE_MIGRATE.of(trashed ? "move_server_code_held_trashed"
                        : "move_server_code_held").withArg("code", code).withArg("holder", kind.named().apply(held))
                        .withArg("server", server));
            }
            kind.codes().forget(model, model.getResolvedDatasource(), List.of(holder));
            taken = holder;
        }
        kind.codes().adopt(model, String.valueOf(id), code);
        return taken;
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
            Row row = context.getRow();
            if (row == null || !byPerson()) {
                return;
            }
            // One read of the stored site judges both: the app it serves, and its own move.
            Row stored = StoredRows.of(Models.get(SiteModel.class), row);
            Row judged = new Row(row);
            judged.set(SiteModel.INSTANCE_ID, row.afterWrite(SiteModel.INSTANCE_ID, stored));
            requireAppFree(judged);
            requireSiteFree(row.get(SiteModel.ID) == null ? null : stored);
        });
        // An address of its own that moved away is never untrashed here: its code and files live there.
        SiteModel.SCHEMA.addBeforeValidateHook(context -> StoredRows.refuseRestore(context,
            Models.get(SiteModel.class), SiteModel.DELETED_AT, SiteMoveFacts::movedAway));
        // A site's move facts are the move's alone: every other write keeps them as stored.
        SiteModel.SCHEMA.addBeforeValidateHook(SiteMoveFacts::keepFacts);
        SiteDomainModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row == null || !byPerson()) {
                return;
            }
            Row stored = StoredRows.of(Models.get(SiteDomainModel.class), row);
            Object siteId = row.afterWrite(SiteDomainModel.SITE_ID, stored);
            Row site = siteId == null ? null : Models.get(SiteModel.class).findById(siteId);
            requireAppFree(site);
            requireSiteFree(site);
        });
        SiteModel.SCHEMA.addBeforeRemoveHook(context -> {
            if (byPerson()) {
                context.eachDoomedRow(doomed -> {
                    requireAppFree(doomed);
                    requireSiteFree(doomed);
                });
            }
        });
        SiteDomainModel.SCHEMA.addBeforeRemoveHook(context -> {
            if (byPerson()) {
                context.eachDoomedRow(doomed -> {
                    Row site = Models.get(SiteModel.class).findById(doomed.get(SiteDomainModel.SITE_ID));
                    requireAppFree(site);
                    requireSiteFree(site);
                });
            }
        });
    }

    /** @throws Violations when the site serves an app in a move */
    private static void requireAppFree(@Nullable Row site) {
        Integer appId = site == null ? null : site.get(SiteModel.INSTANCE_ID);
        if (appId != null) {
            require(Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(appId)).first());
        }
    }

    /** @throws Violations when the site is an address of its own in a move */
    private static void requireSiteFree(@Nullable Row site) {
        Microcopy refused = SiteMoveFacts.refusal(site);
        if (refused != null) {
            throw Violations.ofForm(refused);
        }
    }

    private static boolean byPerson() {
        ExecutionIdentity identity = ExecutionIdentity.current();
        return identity != null && identity.kind() == ExecutionIdentity.Kind.CALLER;
    }
}
