package be.elevenways.hohenheim.server.game;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.GameDomainModel;
import be.elevenways.hohenheim.model.GameProxyBackendModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.text.SlugText;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.RemoveFromDatasource;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The rules of a proxy's backends ({@link GameProxyBackendModel}), installed on its schema so the panel, the tool and
 * the game-address funnel all answer to them, and what follows a change: the proxy's file, the link network and the
 * secret hand-off.
 *
 * AIDEV-NOTE: a backend's proxy and app are its identity and never change; its name is the operator's, unique per
 * proxy and in the grammar the proxy's game package declares (ProxyConfigFile.admitsName), refused naming the clash;
 * an app whose package declares no proxy file takes no backend. A create without a name
 * takes the app's name folded to the grammar, numbered when taken. A rename rewrites the fallbacks of the proxy's
 * addresses; a removal is refused while an address routes to the backend and otherwise leaves no fallback naming it.
 * The system sweep of a removed app (GameDomains.deleteForInstance) removes the addresses first, so it never meets
 * that refusal, and tolerates a daemon it cannot reach.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class GameProxyBackends {

    private static final String RENAMED = "hohenheim.game.backend-renamed";
    private static final String DOOMED = "hohenheim.game.backends-doomed";
    private static final String PLACED = "hohenheim.game.backend-placed";

    /** Set while an app's teardown removes its backends: a daemon it cannot reach is logged, not refused. */
    private static final ThreadLocal<Boolean> SWEEPING = ThreadLocal.withInitial(() -> false);

    /** Set while a removal takes the operator's forced hosts that name nothing but the leaving backend along. */
    private static final ThreadLocal<Boolean> TAKING_HOSTS = ThreadLocal.withInitial(() -> false);

    /** Set while a change runs whose caller GAVE a position: placed even when it equals the stored one. */
    private static final ThreadLocal<Boolean> POSITION_GIVEN = ThreadLocal.withInitial(() -> false);

    private static volatile boolean installed;

    private GameProxyBackends() {
    }

    /** Installs the rules on the backend schema; idempotent. */
    static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        GameProxyBackendModel.SCHEMA.addBeforeValidateHook(GameProxyBackends::placeInTryLine);
        GameProxyBackendModel.SCHEMA.addBeforeWriteHook(GameProxyBackends::beforeWrite);
        GameProxyBackendModel.SCHEMA.addAfterSaveHook(GameProxyBackends::afterSave);
        GameProxyBackendModel.SCHEMA.addBeforeRemoveHook(GameProxyBackends::beforeRemove);
        GameProxyBackendModel.SCHEMA.addAfterRemoveHook(GameProxyBackends::afterRemove);
        // A read of ONE backend reads its proxy's file once and says when the owner's file holds its name too; a list
        // reads no file per row.
        RecordReadLines.register(GameProxyBackendModel.MODEL_ID, GameProxyBackends.class, (keys, access) -> {
            if (keys.size() != 1) {
                return Map.of();
            }
            String key = keys.iterator().next();
            Row backend = Models.get(GameProxyBackendModel.class).findById(Integer.valueOf(key));
            Microcopy clash = backend == null ? null : GameDomains.ownersEntry(
                backend.get(GameProxyBackendModel.PROXY_INSTANCE_ID), backend.get(GameProxyBackendModel.NAME));
            return clash == null ? Map.of() : Map.of(key, List.of(new RecordReadLines.Line("clash",
                access.text(clash))));
        });
    }

    /**
     * The app's backend on the proxy, made with the default name, port and a place last in the order when it has none.
     *
     * @return whether it was made (its save already wrote the proxy's file, link and secret)
     */
    static boolean ensureFor(int proxyId, int backendId) {
        GameProxyBackendModel model = Models.get(GameProxyBackendModel.class);
        if (model.findPair(proxyId, backendId) != null) {
            return false;
        }
        Row row = model.createEmptyRow();
        row.set(GameProxyBackendModel.PROXY_INSTANCE_ID, proxyId);
        row.set(GameProxyBackendModel.BACKEND_INSTANCE_ID, backendId);
        model.save(row);
        return true;
    }

    /** Removes every backend whose proxy or app is the instance, as the app's teardown does. */
    static void deleteFor(int instanceId) {
        GameProxyBackendModel model = Models.get(GameProxyBackendModel.class);
        SWEEPING.set(true);
        try {
            for (Row backend : model.findByInstanceId(instanceId)) {
                model.delete(backend);
            }
        } finally {
            SWEEPING.remove();
        }
    }

    /**
     * Runs a removal of backends that takes the operator's forced hosts naming nothing but a leaving backend along,
     * each named in the answer, instead of being refused for them.
     *
     * @param taking whether the removal asked for that
     */
    public static void removing(boolean taking, @NonNull Runnable removal) {
        boolean before = TAKING_HOSTS.get();
        TAKING_HOSTS.set(taking);
        try {
            removal.run();
        } finally {
            TAKING_HOSTS.set(before);
        }
    }

    /**
     * Runs a change of a backend whose caller gave its position or did not: a given whole-line place is applied even
     * when it equals the stored rank, which the form re-sends with every change.
     *
     * @param given whether the call gave a position
     */
    public static void changing(boolean given, @NonNull Runnable change) {
        boolean before = POSITION_GIVEN.get();
        POSITION_GIVEN.set(given);
        try {
            change.run();
        } finally {
            POSITION_GIVEN.set(before);
        }
    }

    /**
     * A position written by a backend's form or its keyed write is a place in the WHOLE try line of the proxy's file,
     * the operator's names counted (coordinator's ruling 2026-11-30): it is kept for the write that places the
     * backend there, and the stored position becomes the place among Hohenheim's own backends that keeps it there,
     * before the tree order reads it. A move up or down (core's tree move writes the parent too) is a place among
     * Hohenheim's backends and passes untouched.
     *
     * AIDEV-NOTE: a change posts the whole form, the stored position among it, so only a position other than the
     * stored one is a place asked for, unless the call GAVE it ({@link #changing}): a tool's whole-line place equal to
     * the stored rank moves the backend there too (found after brief F13: it moved nothing).
     */
    private static void placeInTryLine(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null || !row.isWritten(GameProxyBackendModel.POSITION)
                || row.isWritten(GameProxyBackendModel.PARENT_ID)
                || !(row.get(GameProxyBackendModel.POSITION) instanceof Integer index) || index < 0) {
            return;
        }
        GameProxyBackendModel model = Models.get(GameProxyBackendModel.class);
        Row stored = StoredRows.of(model, row);
        if (stored != null && !row.changes(GameProxyBackendModel.POSITION, stored) && !POSITION_GIVEN.get()) {
            return;
        }
        Integer proxyId = row.afterWrite(GameProxyBackendModel.PROXY_INSTANCE_ID, stored);
        String name = row.afterWrite(GameProxyBackendModel.NAME, stored);
        GameDomains.ProxyFileNow file = proxyId == null ? null : GameDomains.fileNow(proxyId);
        if (file == null || name == null) {
            return;
        }
        Object id = row.get(GameProxyBackendModel.ID);
        String old = stored == null ? null : stored.get(GameProxyBackendModel.NAME);
        List<String> others = new ArrayList<>();
        for (Row other : model.findByProxyId(proxyId)) {
            if (!Objects.equals(other.get(GameProxyBackendModel.ID), id)) {
                others.add(other.get(GameProxyBackendModel.NAME));
            }
        }
        List<String> line = new ArrayList<>(file.tryLine());
        line.remove(name);
        if (old != null) {
            line.remove(old);
        }
        // The first of Hohenheim's names at or after the place stands right after this backend in the proxy's order;
        // none there, it follows the last of them that the line holds.
        int rank = -1;
        for (int at = Math.min(index, line.size()); at < line.size() && rank < 0; at++) {
            rank = others.indexOf(line.get(at));
        }
        if (rank < 0) {
            for (int at = Math.min(index, line.size()) - 1; at >= 0 && rank < 0; at--) {
                int before = others.indexOf(line.get(at));
                rank = before < 0 ? -1 : before + 1;
            }
        }
        row.set(GameProxyBackendModel.POSITION, rank < 0 ? (line.isEmpty() ? index : others.size()) : rank);
        context.setAttribute(PLACED, index);
    }

    // -- the rules ------------------------------------------------------------

    private static void beforeWrite(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null) {
            return;
        }
        GameProxyBackendModel model = Models.get(GameProxyBackendModel.class);
        Row stored = StoredRows.of(model, row);
        if (row.afterWrite(GameProxyBackendModel.PARENT_ID, stored) != null) {
            throw Violations.ofField(GameProxyBackendModel.PARENT_ID.getName(), null,
                HohenheimMicrocopy.VIOLATIONS.of("proxy_backend_parent"));
        }
        Integer proxyId = row.afterWrite(GameProxyBackendModel.PROXY_INSTANCE_ID, stored);
        Integer backendId = row.afterWrite(GameProxyBackendModel.BACKEND_INSTANCE_ID, stored);
        if (proxyId == null || backendId == null) {
            throw Violations.ofField(proxyId == null ? GameProxyBackendModel.PROXY_INSTANCE_ID.getName()
                : GameProxyBackendModel.BACKEND_INSTANCE_ID.getName(), null,
                HohenheimMicrocopy.VIOLATIONS.of("proxy_backend_apps_required"));
        }
        if (stored != null) {
            if (row.changes(GameProxyBackendModel.PROXY_INSTANCE_ID, stored)
                    || row.changes(GameProxyBackendModel.BACKEND_INSTANCE_ID, stored)) {
                throw Violations.ofField(GameProxyBackendModel.BACKEND_INSTANCE_ID.getName(), backendId,
                    HohenheimMicrocopy.VIOLATIONS.of("proxy_backend_pair_fixed"));
            }
        } else {
            requirePlaceable(model, proxyId, backendId);
        }
        ProxyConfigFile config = Objects.requireNonNull(GameDomains.placeOf(proxyId, true)).config();
        String name = row.afterWrite(GameProxyBackendModel.NAME, stored);
        if ((name == null || name.isBlank()) && stored == null) {
            name = defaultName(model, config, proxyId, backendId);
            row.set(GameProxyBackendModel.NAME, name);
        }
        requireName(model, config, proxyId, row.get(GameProxyBackendModel.ID), name);
        Integer port = row.afterWrite(GameProxyBackendModel.PORT, stored);
        if (port != null && (port < 1 || port > 65535)) {
            throw Violations.ofField(GameProxyBackendModel.PORT.getName(), port,
                HohenheimMicrocopy.VIOLATIONS.of("proxy_backend_port_range"));
        }
        String old = stored == null ? null : stored.get(GameProxyBackendModel.NAME);
        if (old != null && !old.equals(name)) {
            context.setAttribute(RENAMED, old);
        }
    }

    /** A new backend's two apps: both exist, they differ, they share a host, and the app is not on the proxy yet. */
    private static void requirePlaceable(@NonNull GameProxyBackendModel model, int proxyId, int backendId) {
        String backendField = GameProxyBackendModel.BACKEND_INSTANCE_ID.getName();
        if (proxyId == backendId) {
            throw Violations.ofField(backendField, backendId,
                HohenheimMicrocopy.VIOLATIONS.of("game_domain_same_instance"));
        }
        InstanceModel instances = Models.get(InstanceModel.class);
        Row proxy = instances.findById(proxyId);
        Row backend = instances.findById(backendId);
        if (proxy == null || backend == null) {
            throw Violations.ofField(proxy == null ? GameProxyBackendModel.PROXY_INSTANCE_ID.getName() : backendField,
                proxy == null ? proxyId : backendId, HohenheimMicrocopy.VIOLATIONS.of("game_instance_missing"));
        }
        // Docker networks are per host: a proxy cannot reach a backend on another one.
        if (HostModel.canonicalHostId(backend.get(InstanceModel.HOST_ID))
                != HostModel.canonicalHostId(proxy.get(InstanceModel.HOST_ID))) {
            throw Violations.ofField(backendField, backendId,
                HohenheimMicrocopy.VIOLATIONS.of("game_domain_cross_host"));
        }
        Row taken = model.findPair(proxyId, backendId);
        if (taken != null) {
            throw Violations.ofField(backendField, backendId, HohenheimMicrocopy.VIOLATIONS.of(
                "proxy_backend_pair_taken").withArg("name", String.valueOf((Object) taken.get(
                    GameProxyBackendModel.NAME))));
        }
    }

    /** The name is the proxy's grammar's and no other backend of the proxy carries it. */
    private static void requireName(@NonNull GameProxyBackendModel model, @NonNull ProxyConfigFile config,
                                    int proxyId, @Nullable Integer id, @Nullable String name) {
        String field = GameProxyBackendModel.NAME.getName();
        if (name == null || !config.admitsName(name)) {
            throw Violations.ofField(field, name, HohenheimMicrocopy.VIOLATIONS.of("proxy_backend_name_invalid")
                .withArg("name", String.valueOf(name)));
        }
        Row holder = model.find().where(GameProxyBackendModel.PROXY_INSTANCE_ID.eq(proxyId))
            .and(GameProxyBackendModel.NAME.eq(name)).first();
        if (holder != null && !Objects.equals(holder.get(GameProxyBackendModel.ID), id)) {
            throw Violations.ofField(field, name, HohenheimMicrocopy.VIOLATIONS.of("proxy_backend_name_taken")
                .withArg("name", name));
        }
    }

    /** @return the app's name folded to the grammar, numbered after the first that is free on the proxy */
    private static @NonNull String defaultName(@NonNull GameProxyBackendModel model, @NonNull ProxyConfigFile config,
                                               int proxyId, int backendId) {
        Row app = Models.get(InstanceModel.class).findById(backendId);
        String named = app == null ? null : app.get(InstanceModel.NAME);
        String base = named == null ? "" : SlugText.slugify(named).replaceAll("[^A-Za-z0-9_-]", "");
        base = base.replaceAll("^[_-]+", "");
        if (base.length() > 56) base = base.substring(0, 56);
        if (base.isEmpty() || !config.admitsName(base)) base = "backend";
        List<String> taken = new ArrayList<>();
        for (Row other : model.findByProxyId(proxyId)) {
            taken.add(other.get(GameProxyBackendModel.NAME));
        }
        String candidate = base;
        for (int number = 2; taken.contains(candidate); number++) {
            candidate = base + "-" + number;
        }
        return candidate;
    }

    // -- what follows a change ------------------------------------------------

    private static void afterSave(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null) {
            return;
        }
        int proxyId = row.get(GameProxyBackendModel.PROXY_INSTANCE_ID);
        int backendId = row.get(GameProxyBackendModel.BACKEND_INSTANCE_ID);
        if (context.getAttribute(RENAMED) instanceof String old) {
            rewriteFallbacks(proxyId, old, row.get(GameProxyBackendModel.NAME));
        }
        ProxyConfigFile.Placed placed = context.getAttribute(PLACED) instanceof Integer index
            ? new ProxyConfigFile.Placed(row.get(GameProxyBackendModel.NAME), index) : null;
        GameDomains.backendChanged(proxyId, backendId, false, placed);
        Row app = Models.get(InstanceModel.class).findById(backendId);
        Integer port = row.get(GameProxyBackendModel.PORT);
        History.event(Models.get(InstanceModel.class), proxyId, Change.fact(HohenheimActivityAction.PROXY_BACKEND_WRITTEN,
            Map.of(HohenheimActivityAction.NAME_KEY, String.valueOf((Object) row.get(GameProxyBackendModel.NAME)),
                HohenheimActivityAction.APP_KEY, app == null ? String.valueOf(backendId)
                    : String.valueOf((Object) app.get(InstanceModel.NAME)),
                HohenheimActivityAction.PORT_KEY, port != null ? port : GameProxyBackendModel.DEFAULT_PORT,
                HohenheimActivityAction.TRIED_KEY, !Boolean.FALSE.equals(row.get(GameProxyBackendModel.TRIED)),
                HohenheimActivityAction.PATH_KEY, Objects.requireNonNullElse(GameDomains.proxyFilePath(proxyId), ""))));
    }

    private static void beforeRemove(@NonNull RemoveFromDatasource context) {
        List<Gone> doomed = new ArrayList<>();
        GameDomainModel mappings = Models.get(GameDomainModel.class);
        context.eachDoomedRow(row -> {
            Integer proxyId = row.get(GameProxyBackendModel.PROXY_INSTANCE_ID);
            Integer backendId = row.get(GameProxyBackendModel.BACKEND_INSTANCE_ID);
            String name = row.get(GameProxyBackendModel.NAME);
            if (proxyId == null || backendId == null || name == null) {
                return;
            }
            for (Row mapping : mappings.findByProxyId(proxyId)) {
                if (Objects.equals(mapping.get(GameDomainModel.BACKEND_INSTANCE_ID), backendId)) {
                    // The address by its code and hostname, so the caller can remove or move that one.
                    Row domain = Models.get(SiteDomainModel.class)
                        .findById(mapping.get(GameDomainModel.SITE_DOMAIN_ID));
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("proxy_backend_routed")
                        .withArg("name", name)
                        .withArg("address", String.valueOf(RecordCodes.codeUnjudged(GameDomainModel.MODEL_ID,
                            String.valueOf((Object) mapping.get(GameDomainModel.ID)))))
                        .withArg("hostname", domain == null ? "" : String.valueOf((Object) domain.get(
                            SiteDomainModel.HOSTNAME))));
                }
            }
            refuseLeavingHosts(proxyId, name);
            doomed.add(new Gone(proxyId, backendId, name));
        });
        context.setAttribute(DOOMED, List.copyOf(doomed));
    }

    /**
     * Refuses a backend's removal while the operator's own forced hosts name nothing but it, each one named, unless
     * the removal takes them along or an app's teardown sweeps it; a forced host naming another backend beside it
     * only loses that name at the write.
     *
     * @throws Violations {@code proxy_backend_hosts_only}, naming the hosts and the proxy's file
     */
    private static void refuseLeavingHosts(int proxyId, @NonNull String name) {
        if (SWEEPING.get() || TAKING_HOSTS.get()) {
            return;
        }
        GameDomains.ProxyFileNow file = GameDomains.fileNow(proxyId);
        if (file == null) {
            return;
        }
        List<String> hosts = file.hostsOnlyTo(name);
        if (!hosts.isEmpty()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("proxy_backend_hosts_only")
                .withArg("name", name).withArg("hosts", String.join(", ", hosts))
                .withArg("path", file.place().path()).withArg("proxy", file.place().name()));
        }
    }

    /** One backend a removal takes, kept from before its statement to after it. */
    private record Gone(int proxyId, int backendId, @NonNull String name) {
    }

    private static void afterRemove(@NonNull RemoveFromDatasource context) {
        if (!(context.getAttribute(DOOMED) instanceof List<?> doomed)) {
            return;
        }
        boolean sweeping = SWEEPING.get();
        for (Object each : doomed) {
            if (each instanceof Gone gone) {
                rewriteFallbacks(gone.proxyId(), gone.name(), null);
                GameDomains.backendRemoved(gone.proxyId(), gone.backendId(), sweeping);
                History.event(Models.get(InstanceModel.class), gone.proxyId(), Change.fact(
                    HohenheimActivityAction.PROXY_BACKEND_REMOVED, Map.of(HohenheimActivityAction.NAME_KEY,
                        gone.name(), HohenheimActivityAction.PATH_KEY,
                        Objects.requireNonNullElse(GameDomains.proxyFilePath(gone.proxyId()), ""))));
            }
        }
    }

    /** Renames or drops one backend name in the fallbacks of every address of the proxy. */
    private static void rewriteFallbacks(int proxyId, @NonNull String name, @Nullable String renamed) {
        GameDomainModel mappings = Models.get(GameDomainModel.class);
        for (Row mapping : mappings.findByProxyId(proxyId)) {
            List<String> fallbacks = mapping.get(GameDomainModel.FALLBACKS);
            if (fallbacks == null || !fallbacks.contains(name)) {
                continue;
            }
            List<String> written = new ArrayList<>();
            for (String each : fallbacks) {
                if (!each.equals(name)) {
                    written.add(each);
                } else if (renamed != null) {
                    written.add(renamed);
                }
            }
            mapping.set(GameDomainModel.FALLBACKS, written);
            mappings.save(mapping);
            Blast.log("GAME: address", mapping.get(GameDomainModel.ID), "fallbacks follow backend", name, "->",
                renamed);
        }
    }
}
