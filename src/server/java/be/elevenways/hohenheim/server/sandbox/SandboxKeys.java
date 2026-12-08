package be.elevenways.hohenheim.server.sandbox;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.VariableDelivery;
import be.elevenways.hohenheim.instance.VariableKind;
import be.elevenways.hohenheim.model.HohenheimPrincipalKind;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.SandboxAccessModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.sandbox.SandboxPermissions;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.SystemVariables;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.auth.model.KeyedPrincipal;
import be.elevenways.zenit.auth.server.ApiKeyService;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.lease.Lease;
import be.elevenways.zenit.common.orm.lease.LeaseKeys;
import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.security.Principal;
import be.elevenways.zenit.common.security.PrincipalRef;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.http.ExternalUrls;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * THE sandbox key of an app: minted the moment the app has a sandbox budget and handed to it as a file secret beside
 * Hohenheim's address, revoked with its sandboxes the moment the budget is gone or the app is trashed, and the
 * admission of every sandbox route.
 *
 * AIDEV-NOTE: the key reaches the app as the file-delivered secret {@link #KEY_VARIABLE} and Hohenheim's address as
 * the plain variable {@link #ADDRESS_VARIABLE}, both in the app's release from its next deploy on
 * (InstanceService.stageSecretFiles); both are in the release's fingerprint (ReleaseEngine.sourceFingerprint), so the
 * app's health says its changes are not live until that deploy (AppHealth CHANGES_NOT_LIVE). A key holds
 * {@link SandboxPermissions#USE} alone (HohenheimPrincipalKind.APPLICATION's ceiling) and is no account key, so every
 * route but the sandbox routes refuses it by its type (ApiConduits.isApiKey), and the sandbox routes refuse every
 * other principal.
 *
 * AIDEV-NOTE: an app's write that grants it, or that touches the settings or the trash of an app holding an access
 * row, reconciles its key once it committed ({@link #install}); any other app's write costs nothing here. The sweep
 * reconciles each minute only the apps granted, holding an access row or holding a row Hohenheim wrote, one sweep at
 * a time, and an installation listing no sandbox image and holding no access row pays one read. Both take the app's
 * lease (Sandboxes.holdingApp), so a make, a reconcile and a destroy of one app never interleave.
 *
 * AIDEV-NOTE: the key is a BEARER token: a request cannot prove which release or process of the app sent it, so
 * whoever reads the file (any process of any release of the app, anybody holding the app's CONFIG who stages a
 * release that prints it) holds the app's sandboxes. Both rows are marked as Hohenheim's own ({@link SystemVariables}):
 * no person edits them, no backup, copy or move carries them, and the reconcile takes them from an app with no key
 * due; a row the app authored under either name before Hohenheim handed them out stays its own, and a grant to such
 * an app is refused until it is renamed.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SandboxKeys {

    /** The app's file secret holding its sandbox key: {@code /run/secrets/HOHENHEIM_SANDBOX_KEY}. */
    public static final String KEY_VARIABLE = SystemVariables.SANDBOX_KEY;

    /** The app's plain variable holding Hohenheim's address: the sandbox door's on this server, else the main URL. */
    public static final String ADDRESS_VARIABLE = SystemVariables.URL;

    private static final String LABEL = "sandboxes";

    /** How long a reconcile of one app waits for a make of it. */
    private static final int RECONCILE_WAIT_SECONDS = 30;

    private static final LeaseKeys RECONCILES = LeaseKeys.declare(HohenheimIds.id("sandbox_keys"),
        "hohenheim_sandbox_keys_");

    private static boolean installed;

    private SandboxKeys() {
    }

    /**
     * Refuses a grant an app's own variable of a handed-out name would shadow, and reconciles an app's key after a
     * write that concerns it commits (MODULES stage); idempotent.
     */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        InstanceModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row != null && row.has(InstanceModel.SETTINGS.getName())) {
                refuseShadowedGrant(row);
            }
        });
        InstanceModel.SCHEMA.addAfterSaveHook(context -> {
            Row row = context.getRow();
            Integer appId = row == null ? null : row.get(InstanceModel.ID);
            if (appId != null && concerns(appId, row)) {
                Models.get(InstanceModel.class).getResolvedDatasource().afterCommit(() -> follow(appId));
            }
        });
    }

    /**
     * Whether a committed write of an app may change its key: a write of settings that grant sandboxes, or one of its
     * settings or its trash while it holds an access row. With no sandbox image listed a write of a live app never
     * grants one and costs no read; an access row left then is the sweep's.
     */
    private static boolean concerns(int appId, @NonNull Row row) {
        if (row.has(InstanceModel.SETTINGS.getName()) && SandboxBudget.anyTierListed()) {
            return ApplicationKind.grantsOperatorSettings(RawValues.map(row.get(InstanceModel.SETTINGS)))
                || accessOf(appId) != null;
        }
        // AIDEV-NOTE: a loaded row carries every column, deleted_at included, so only its value tells a trash.
        return row.get(InstanceModel.DELETED_AT) != null && accessOf(appId) != null;
    }

    /**
     * Refuses a write that newly grants an app sandboxes while it holds a variable of its own, a row or a settings
     * entry, under a name Hohenheim would hand it: Hohenheim never writes over a value the app authored.
     *
     * @throws Violations {@code sandbox_grant_shadowed} on {@code settings.sandboxes_allowed}, naming the variable
     */
    private static void refuseShadowedGrant(@NonNull Row row) {
        Map<String, Object> settings = RawValues.map(row.get(InstanceModel.SETTINGS));
        if (!ApplicationKind.grantsOperatorSettings(settings)) {
            return;
        }
        Row stored = StoredRows.of(Models.get(InstanceModel.class), row);
        if (stored != null && ApplicationKind.grantsOperatorSettings(InstanceModel.settingsOf(stored))) {
            return;
        }
        Integer appId = row.get(InstanceModel.ID);
        String shadowing = SystemVariables.authoredName(appId, settings);
        if (shadowing != null) {
            String allowance = ApplicationKind.SANDBOXES_ALLOWED.getName();
            throw Violations.ofField(InstanceModel.SETTINGS.getName() + "." + allowance, settings.get(allowance),
                HohenheimMicrocopy.VIOLATIONS.of("sandbox_grant_shadowed").withArg("key", shadowing));
        }
    }

    /**
     * THE admission of a sandbox route: the request's principal is an app's sandbox key presented as a key (never a
     * session), holding the sandbox permission, its access row naming a live app that still has a sandbox budget.
     *
     * @return the app's row, null for anybody else
     */
    public static @Nullable Row appOf(@Nullable Principal principal) {
        if (!(principal instanceof KeyedPrincipal keyed) || keyed.reference().kind() != HohenheimPrincipalKind.APPLICATION
                || !AccessContext.detached(principal).hasPermission(SandboxPermissions.USE)) {
            return null;
        }
        Row access = Models.get(SandboxAccessModel.class).findById(keyed.reference().id());
        Integer appId = access == null ? null : access.get(SandboxAccessModel.INSTANCE_ID);
        // Read as stored now: a trashed app is no row here, and one whose allowance went is refused at once, both
        // before anything withdrew the key.
        Row app = appId == null ? null : Sandboxes.liveApp(appId);
        return app != null && SandboxBudget.of(app).any() ? app : null;
    }

    /**
     * Gives every live application with a sandbox budget its key, and takes the key and the sandboxes of every app
     * that has none any more; one reconcile at a time, a second one leaving it to the first.
     *
     * AIDEV-NOTE: a row Hohenheim wrote is only ever written after its app's access row (ensure) and removed before it
     * (withdraw), and an access row stays while a sandbox of the app does; so with no image listed (no app can be
     * granted) and no access row there is nothing to reconcile, and that one read decides it.
     *
     * @return how many keys it minted, refreshed or withdrew
     */
    public static int reconcile() {
        boolean imagesListed = SandboxBudget.anyTierListed();
        // The door publishes what this read saw only if no reconcile that read later published first.
        long ticket = SandboxDoor.ticket();
        List<Row> accesses = allAccesses();
        if (!imagesListed && accesses.isEmpty()) {
            SandboxDoor.reconcile(ticket, accesses);
            return 0;
        }
        Lease sole = Leases.of(Models.get(SandboxAccessModel.class).getResolvedDatasource())
            .tryAcquire(RECONCILES.key("all"));
        if (sole == null) {
            return 0;
        }
        try (sole) {
            Set<Integer> apps = new LinkedHashSet<>();
            if (imagesListed) {
                for (Row app : Models.get(InstanceModel.class).find().noCache()
                        .where(InstanceModel.KIND.eq(ApplicationKind.ID.toString())).all()) {
                    if (SandboxBudget.of(app).any()) {
                        apps.add(app.get(InstanceModel.ID));
                    }
                }
            }
            // The rest name an app whose grant went, or that is trashed or gone.
            for (Row access : accesses) {
                apps.add(access.get(SandboxAccessModel.INSTANCE_ID));
            }
            // One read for every app still holding a row Hohenheim wrote, so an app with none costs no query.
            Set<Integer> holding = holdersOf(null);
            apps.addAll(holding);
            int changed = 0;
            for (int appId : apps) {
                try {
                    changed += reconcileApp(appId, holding.contains(appId)) ? 1 : 0;
                } catch (RuntimeException failed) {
                    Blast.log("SANDBOX: the sandbox key of app", appId, "could not be reconciled:",
                        failed.getMessage());
                }
            }
            if (changed > 0) {
                SandboxDoor.reconcile();
            } else {
                SandboxDoor.reconcile(ticket, accesses);
            }
            return changed;
        }
    }

    /**
     * Revokes the app's sandbox key and destroys its sandboxes, then closes the door to it: its delete or move does
     * this first. An app without an access row holds neither, so it takes no lease and waits for nothing.
     *
     * @return whether no sandbox of it is left (one its server keeps stays being removed, for the sweep)
     */
    public static boolean withdrawFrom(int appId) {
        // As the system: its caller (an operator's destroy, a move) holds no authority over keys it never sees.
        return ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.SANDBOXES, () -> {
            if (!holdsAccess(appId)) {
                return true;
            }
            boolean gone = Sandboxes.holdingApp(appId, RECONCILE_WAIT_SECONDS, () -> {
                Row access = accessOf(appId);
                return access != null ? withdraw(access) : Sandboxes.destroyAllOf(appId);
            });
            SandboxDoor.reconcile();
            return gone;
        });
    }

    /** Reconciles one app after its write committed, then the door; a failure waits for the sweep. */
    private static void follow(int appId) {
        try {
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.SANDBOXES, () -> {
                reconcileApp(appId, !holdersOf(appId).isEmpty());
                SandboxDoor.reconcile();
            });
        } catch (RuntimeException failed) {
            Blast.log("SANDBOX: the sandbox key of app", appId, "waits for the sweep:", failed.getMessage());
        }
    }

    /** @return every access row, read now */
    static @NonNull List<Row> allAccesses() {
        return Models.get(SandboxAccessModel.class).find().noCache().all();
    }

    /** @return whether the app may use sandboxes now: a live application with a sandbox budget */
    static boolean allowed(@Nullable Row app) {
        return app != null && ApplicationKind.ID.toString().equals(app.get(InstanceModel.KIND))
            && SandboxBudget.of(app).any();
    }

    /**
     * Reconciles one app's key with its allowance, under the app's lease.
     *
     * AIDEV-NOTE: an app with no key due that still holds a row Hohenheim wrote (one whose access row a failed
     * withdraw left behind) has it removed, so the bearer key cannot outlive its access row; a row the app authored is
     * never touched.
     *
     * @param holding whether the app holds a row Hohenheim wrote
     * @return whether its key was minted, refreshed or withdrawn
     */
    private static boolean reconcileApp(int appId, boolean holding) {
        return Sandboxes.holdingApp(appId, RECONCILE_WAIT_SECONDS, () -> {
            Row access = accessOf(appId);
            Row app = Sandboxes.liveApp(appId);
            if (app != null && allowed(app)) {
                return ensure(appId, access, app);
            }
            if (access != null) {
                withdraw(access);
                return true;
            }
            if (holding) {
                InstanceVariables.removeSystemOwned(appId);
                return true;
            }
            return false;
        });
    }

    /** @return the apps holding a row Hohenheim wrote: one app's when {@code appId} names it, else all */
    private static @NonNull Set<Integer> holdersOf(@Nullable Integer appId) {
        var rows = Models.get(InstanceVariableModel.class).find().noCache()
            .where(InstanceVariableModel.SYSTEM_OWNED.eq(true)).where(InstanceVariableModel.INSTANCE_ID.isNotNull());
        if (appId != null) {
            rows.where(InstanceVariableModel.INSTANCE_ID.eq(appId));
        }
        Set<Integer> holding = new LinkedHashSet<>();
        for (Row row : rows.all()) {
            holding.add(row.get(InstanceVariableModel.INSTANCE_ID));
        }
        return holding;
    }

    /**
     * Makes the app's files hold a live key of its own and Hohenheim's address as it stands now: the sandbox door's
     * for an app of this server (SandboxDoor), the configured main URL otherwise.
     *
     * AIDEV-NOTE: the file's key is checked by presenting it, as the routes do: a file whose token is no live key of
     * this app (none, revoked, another's) is replaced by a new key, which revokes every other. A presentation stamps
     * the key used, at most once per the key service's touch interval.
     *
     * AIDEV-NOTE: an app holding a name Hohenheim hands out as its own (a row or a settings entry it authored before)
     * gets nothing and nothing is said: its grant is refused naming that variable (refuseShadowedGrant), so only a
     * grant written around that refusal lands here, and Hohenheim never writes over an authored value nor fails on it
     * every minute.
     *
     * AIDEV-NOTE: a new access row is written BEFORE the app is read live again and only then is a key minted: a delete
     * takes no lease while the app has no access row (withdrawFrom), so a trash committed before that read is seen here
     * and withdrawn at once, and one committed after it finds the access row in its own after-save hook (concerns) and
     * withdraws it then.
     *
     * @return whether anything was written
     */
    private static boolean ensure(int appId, @Nullable Row access, @NonNull Row app) {
        if (SystemVariables.authoredName(appId, InstanceModel.settingsOf(app)) != null) {
            return false;
        }
        Row held = access;
        if (held == null) {
            Row row = new Row();
            row.set(SandboxAccessModel.INSTANCE_ID, appId);
            held = Models.get(SandboxAccessModel.class).save(row);
            if (Sandboxes.liveApp(appId) == null) {
                withdraw(held);
                return true;
            }
        }
        PrincipalRef owner = ownerOf(held);
        InstanceVariables variables = new InstanceVariables();
        boolean changed = false;
        String file = variables.systemValue(appId, KEY_VARIABLE);
        boolean live = file != null && ApiKeyService.presented(file) instanceof KeyedPrincipal keyed
            && keyed.reference().equals(owner);
        if (!live) {
            ApiKeyService.CreatedKey created = ApiKeyService.replaceFor(owner, LABEL,
                List.of(SandboxPermissions.USE.value()));
            variables.handSystemValue(appId, KEY_VARIABLE, VariableKind.SECRET, created.plaintext(),
                VariableDelivery.FILE);
            changed = true;
        }
        String address = addressFor(appId, app, variables);
        if (address != null && !address.equals(variables.systemValue(appId, ADDRESS_VARIABLE))) {
            variables.handSystemValue(appId, ADDRESS_VARIABLE, VariableKind.PLAIN, address,
                VariableDelivery.ENVIRONMENT);
            changed = true;
        }
        return changed;
    }

    /**
     * The address the app is handed, which never flaps: an app on another server gets the main URL; an app of this
     * server the door's, and while the local daemon cannot be read or has no default bridge, what it holds stays if it
     * holds a door's URL, so only an app that never had one is handed the main URL then (AttentionCollector says the
     * door has no address meanwhile).
     */
    private static @Nullable String addressFor(int appId, @NonNull Row app, @NonNull InstanceVariables variables) {
        String main = ExternalUrls.configuredBase();
        if (!SandboxDoor.isLocal(app)) {
            return main;
        }
        String held = variables.systemValue(appId, ADDRESS_VARIABLE);
        try {
            String door = SandboxDoor.url();
            if (door != null) {
                return door;
            }
        } catch (IOException unread) {
            Blast.log("SANDBOX: the door's address for app", appId, "could not be read, its address stays:",
                unread.getMessage());
            return held != null ? held : main;
        }
        return held != null && SandboxDoor.isDoorUrl(held) ? held : main;
    }

    /**
     * Revokes the key, ends the app's sandboxes (a task is destroyed, a computer stopped: it keeps its disk) and
     * removes the rows Hohenheim wrote on it; the access row goes once no sandbox row of it is left, so a sandbox row
     * always has its app's access row and the sweep finds it again.
     *
     * AIDEV-NOTE: a computer outlives its app's allowance and its trash, stopped, its key refused: only the app's
     * delete or purge removes it (Computers.removeAllOf), or an operator. Its access row stays while it does.
     *
     * @return whether nothing of the app's sandboxes runs any more (a task its server keeps stays being removed)
     */
    private static boolean withdraw(@NonNull Row access) {
        int appId = access.get(SandboxAccessModel.INSTANCE_ID);
        ApiKeyService.revokeAllFor(ownerOf(access));
        boolean gone = Sandboxes.destroyAllOf(appId);
        // Trashed or live, the app keeps no file of a revoked key nor the address that went with it.
        InstanceVariables.removeSystemOwned(appId);
        if (gone && Sandboxes.of(appId).isEmpty()) {
            Models.get(SandboxAccessModel.class).delete(access);
        }
        return gone;
    }

    private static @Nullable Row accessOf(int appId) {
        return Models.get(SandboxAccessModel.class).find().noCache()
            .where(SandboxAccessModel.INSTANCE_ID.eq(appId)).first();
    }

    /**
     * Whether the app has an access row, one cheap read deciding whether it has anything of sandboxes at all.
     *
     * AIDEV-NOTE: a sandbox row always has its app's access row: a make needs the app's key, and withdraw deletes the
     * access row only once no sandbox of the app is left. So an app without one has no sandbox and no key.
     */
    static boolean holdsAccess(int appId) {
        return accessOf(appId) != null;
    }

    private static @NonNull PrincipalRef ownerOf(@NonNull Row access) {
        UUID id = access.get(SandboxAccessModel.ID);
        return new PrincipalRef(HohenheimPrincipalKind.APPLICATION, id);
    }
}
