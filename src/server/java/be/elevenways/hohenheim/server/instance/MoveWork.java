package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.AccessListModel;
import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.ProtectedPathModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.cluster.ServerSight;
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
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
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

    /**
     * Whether a record of this server may be in a move, leaving or arriving: false once the boot's look found none
     * ({@link #noneFound}) and no move marked one since, so a person's save of an access list, a rule or a protected
     * path reads nothing a move would refuse it for.
     *
     * AIDEV-NOTE: {@link #marking} sets it true BEFORE a move marks a record; only {@link #noneFound} sets it false,
     * and only in a process that has seen no mark at all: a move that marked before the boot's look may not have
     * written its record yet, so no look can overrule a mark. A move that ended leaves it true until the next boot,
     * which costs reads, never a move unseen.
     */
    private static volatile boolean anyInMove = true;

    /** How many marks {@link #marking} has seen; once one was seen, no look says none is in a move. */
    private static final AtomicLong MARKS = new AtomicLong();

    /**
     * The apps this process holds for a move between the moment their travelling set is stored and the stamp of their
     * record (InstanceService.markMovingAway), by key: the name of the server they go to.
     */
    private static final Map<Integer, String> HELD = new ConcurrentHashMap<>();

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
        Integer appId = app.get(InstanceModel.ID);
        if (own != null && own.contains(appId)) {
            return null;
        }
        String held = appId == null ? null : HELD.get(appId);
        return inMove(String.valueOf((Object) app.get(InstanceModel.NAME)),
            app.get(InstanceModel.MOVE_TO) != null ? movedTo(app) : held == null ? null : ServerSight.told(null, held),
            APP_MOVING,
            app.get(InstanceModel.MOVE_FROM) != null);
    }

    /** @return the server an app moves or moved to, as whom the work is done for is told its name */
    public static @NonNull Microcopy movedTo(@NonNull Row app) {
        return ServerSight.told(app.get(InstanceModel.MOVE_TO), app.get(InstanceModel.MOVE_TO_NAME));
    }

    /** @return the words an app that moved to another server of the cluster stays in the trash in, null for another */
    private static @Nullable Microcopy movedAway(@NonNull Row app) {
        return app.get(InstanceModel.MOVE_TO) == null ? null
            : inMove(String.valueOf((Object) app.get(InstanceModel.NAME)), movedTo(app), "move_server_moved_away",
                false);
    }

    /** The words key of an app refused because it moves away ({@link #refusal}). */
    private static final String APP_MOVING = "move_server_moving";

    /** The words key of a record refused because it still arrives ({@link #inMove}). */
    private static final String ARRIVING = "move_server_arriving";

    /**
     * @return whether stored words are an app's refusal for its move ({@link #refusal}), read from the words alone so a
     *         reader long after the move judges them the same
     */
    public static boolean saysAppMove(@Nullable Microcopy words) {
        return words != null && (HohenheimMicrocopy.INSTANCE_MIGRATE.of(APP_MOVING).key().equals(words.key())
            || HohenheimMicrocopy.INSTANCE_MIGRATE.of(ARRIVING).key().equals(words.key()));
    }

    /**
     * Holds the app for its move to {@code server} before its record is stamped, until the hold is closed: a person's
     * change of it, its sites and what guards them is refused in the move's words, as once it is stamped.
     *
     * AIDEV-NOTE: the hold of an app whose capture still has to run: InstanceOperationGuard.requireOperable refuses a
     * migrating app, so its stamp can only follow its capture, and its carry must be made under a hold. The hold lives
     * in this process alone, as the move does until its stamp: a stop before it leaves nothing to settle.
     */
    public static @NonNull Held hold(int appId, @NonNull String server) {
        marking();
        HELD.put(appId, server);
        return new Held(appId);
    }

    /** The hold {@link #hold} took, let go on close. */
    public record Held(int appId) implements AutoCloseable {

        @Override
        public void close() {
            HELD.remove(this.appId);
        }
    }

    /** Says, before a move marks a record of this server leaving or arriving, that one may be in a move. */
    public static void marking() {
        synchronized (MARKS) {
            MARKS.incrementAndGet();
            anyInMove = true;
        }
    }

    /** Says the boot's look found no record in a move; it counts only while this process has seen no mark at all. */
    public static void noneFound() {
        synchronized (MARKS) {
            if (MARKS.get() == 0) {
                anyInMove = false;
            }
        }
    }

    /** @return whether a record of this server may be in a move ({@link #anyInMove}) */
    static boolean anyInMove() {
        return anyInMove;
    }

    /**
     * THE words of a record in a move, an app's and an address's alike.
     *
     * @param movingTo  the server it moves to as its reader is told it ({@link ServerSight#told}), null when
     *                  it does not
     * @param movingKey the words said of one that moves away, given its name and that server's
     * @param arriving  whether it still arrives here
     * @return null for a record in no move
     */
    static @Nullable Microcopy inMove(@NonNull String name, @Nullable Microcopy movingTo, @NonNull String movingKey,
                                      boolean arriving) {
        if (movingTo != null) {
            return HohenheimMicrocopy.INSTANCE_MIGRATE.of(movingKey).withArg("name", name).withArg("server", movingTo);
        }
        return arriving ? HohenheimMicrocopy.INSTANCE_MIGRATE.of(ARRIVING).withArg("name", name) : null;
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
     * AIDEV-NOTE: the leftover is named as the lender also when it held the code only as its earlier spelling, as a
     * finished move away leaves it: the adopt makes the arrival the record that spelling names, so a landing taken back
     * that did not give it back ({@link #giveBackCode}) left the code naming a gone record, and the app's next move
     * here met its own leftover's sites as a stranger's (hht2, 2026-12-21).
     *
     * @param server this server's name, as the refusal says it
     * @return the record the code was taken from and how it held it, as its current code or as this app's leftover's
     *         earlier spelling; null when nothing here lent it
     * @throws DomainRefusal (IN_USE) naming the record that holds it here, and whether it is in the trash
     */
    @SuppressWarnings("unchecked")
    public static @Nullable Lent adoptCode(@NonNull Coded kind, int id, @NonNull String code,
                                             @NonNull Predicate<Row> leftover, @NonNull String server) {
        Model model = kind.model();
        String holder = RecordCodes.keyOfCode(model.getModelId(), code);
        Lent taken = null;
        if (holder != null && !holder.equals(String.valueOf(id))) {
            boolean current = code.equalsIgnoreCase(RecordCodes.codeUnjudged(model.getModelId(), holder));
            Row held = model.find().withTrashed().noCache()
                .where(((Field<Object, ?>) model.getPrimaryKeyField()).eq(Integer.valueOf(holder))).first();
            boolean trashed = held != null && kind.inTrash().test(held);
            boolean lent = trashed && leftover.test(held);
            if (current && held != null && !lent) {
                throw new DomainRefusal(ZenitRefusalReason.IN_USE, "code " + code + " is held here by " + holder,
                    HohenheimMicrocopy.INSTANCE_MIGRATE.of(trashed ? "move_server_code_held_trashed"
                        : "move_server_code_held").withArg("code", code).withArg("holder", kind.named().apply(held))
                        .withArg("server", server));
            }
            if (current) {
                kind.codes().forget(model, model.getResolvedDatasource(), List.of(holder));
            }
            taken = current || lent ? new Lent(holder, current) : null;
        }
        kind.codes().adopt(model, String.valueOf(id), code);
        return taken;
    }

    /**
     * The record a moved record's code was taken from here, and whether it held it as its current code or only as an
     * earlier spelling.
     */
    public record Lent(@NonNull String key, boolean current) {
    }

    /**
     * Gives the code a record taken back held to the record it was taken from ({@link #adoptCode}'s answer), as that
     * record held it before: its current code again, or its earlier spelling, naming it with no live code, as a
     * finished move away left it. Call it after the taken-back record gave the code up.
     *
     * AIDEV-NOTE: an earlier spelling is given back as one: adopted and given up again, as the spelling given up last
     * names it (RecordCodes.keyOfCode); the lender's give-up is written after the taken-back record's, the adopt's
     * statements between them.
     */
    public static void giveBackCode(RecordCodeBehaviour.@NonNull Allocated codes, @NonNull Model model,
                                    @NonNull Lent lender, @NonNull String code) {
        model.getResolvedDatasource().withTransaction(transaction -> {
            codes.adopt(model, lender.key(), code);
            if (!lender.current()) {
                codes.forget(model, model.getResolvedDatasource(), List.of(lender.key()));
            }
        });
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
            // No new holder of an access list a move carries: a site or stream pointed at it.
            if (row.changes(SiteModel.ACCESS_LIST_ID, stored)) {
                requireListFree(row.get(SiteModel.ACCESS_LIST_ID));
            }
        });
        // A record whose app moved to another server of the cluster is never untrashed here: its code lives there.
        InstanceModel.SCHEMA.addBeforeValidateHook(context -> StoredRows.refuseRestore(context,
            Models.get(InstanceModel.class), InstanceModel.DELETED_AT, MoveWork::movedAway));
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
        // A trashed site's delete for good is the trash's, a move away's leftover's too: never refused here.
        SiteModel.SCHEMA.addBeforeRemoveHook(context -> {
            if (byPerson()) {
                context.eachDoomedRow(doomed -> {
                    requireAppFree(doomed);
                    requireSiteFree(SiteModel.SOFT_DELETE.isTrashed(doomed) ? null : doomed);
                });
            }
        });
        SiteDomainModel.SCHEMA.addBeforeRemoveHook(context -> {
            if (byPerson()) {
                context.eachDoomedRow(doomed -> {
                    Row site = Models.get(SiteModel.class).find().withTrashed().noCache()
                        .where(SiteModel.ID.eq(doomed.get(SiteDomainModel.SITE_ID))).first();
                    requireAppFree(site);
                    requireSiteFree(site == null || SiteModel.SOFT_DELETE.isTrashed(site) ? null : site);
                });
            }
        });
        // A protected path of a site in a move, or of a move away's leftover, is the move's, its delete too; and no new
        // one is pointed at an access list a move carries. Like the list and rule hooks below, they read nothing while
        // no record here is in a move ({@link #anyInMove}): a plain save costs what it did before moves held them.
        ProtectedPathModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row == null || !gated()) {
                return;
            }
            Row stored = StoredRows.of(Models.get(ProtectedPathModel.class), row);
            Row site = siteOf(row.afterWrite(ProtectedPathModel.SITE_ID, stored));
            requireAppFree(site);
            requireSiteFree(site);
            if (stored == null || row.changes(ProtectedPathModel.ACCESS_LIST_ID, stored)) {
                requireListFree(row.afterWrite(ProtectedPathModel.ACCESS_LIST_ID, stored));
            }
        });
        // As a site's delete for good from the trash, a path's delete with it is never refused here.
        ProtectedPathModel.SCHEMA.addBeforeRemoveHook(context -> {
            if (gated()) {
                context.eachDoomedRow(doomed -> {
                    Row site = siteOf(doomed.get(ProtectedPathModel.SITE_ID));
                    requireAppFree(site);
                    requireSiteFree(site == null || SiteModel.SOFT_DELETE.isTrashed(site) ? null : site);
                });
            }
        });
        // An access list a move carries, and its rules, are held still until that move ended here.
        AccessListModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row != null && gated()) {
                requireListFree(row.get(AccessListModel.ID));
            }
        });
        AccessListModel.SCHEMA.addBeforeRemoveHook(context -> {
            if (gated()) {
                context.eachDoomedRow(doomed -> requireListFree(doomed.get(AccessListModel.ID)));
            }
        });
        AccessRuleModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row == null || !gated()) {
                return;
            }
            Row stored = StoredRows.of(Models.get(AccessRuleModel.class), row);
            requireListFree(row.afterWrite(AccessRuleModel.ACCESS_LIST_ID, stored));
            requireListFree(stored == null ? null : stored.get(AccessRuleModel.ACCESS_LIST_ID));
        });
        AccessRuleModel.SCHEMA.addBeforeRemoveHook(context -> {
            if (gated()) {
                context.eachDoomedRow(doomed -> requireListFree(doomed.get(AccessRuleModel.ACCESS_LIST_ID)));
            }
        });
    }

    /** @return the site {@code siteId}, trashed or not; null for none */
    private static @Nullable Row siteOf(@Nullable Object siteId) {
        return siteId instanceof Integer id
            ? Models.get(SiteModel.class).find().withTrashed().noCache().where(SiteModel.ID.eq(id)).first() : null;
    }

    /** @return whether a person writes while a record here may be in a move: the gates of what it carries ask */
    private static boolean gated() {
        return anyInMove && byPerson();
    }

    /** @throws Violations when a move carries the access list (SiteMoveFacts.listRefusal) */
    private static void requireListFree(@Nullable Object listId) {
        Microcopy refused = anyInMove ? SiteMoveFacts.listRefusal(listId) : null;
        if (refused != null) {
            throw Violations.ofForm(refused);
        }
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
