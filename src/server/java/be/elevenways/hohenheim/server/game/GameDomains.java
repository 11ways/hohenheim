package be.elevenways.hohenheim.server.game;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.GameDomainModel;
import be.elevenways.hohenheim.model.GameProxyBackendModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.PortAllocationModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.dns.DnsNames;
import be.elevenways.hohenheim.server.dns.DnsZoneSnapshot;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.hohenheim.server.dns.GeneratedDnsRecords;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.instance.InstanceConsoles;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.orm.GeneratedRows;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.LinkNetworkSupport;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.text.TomlTables;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import be.elevenways.protoblast.common.registry.Identifier;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * THE write funnel for game-domain mappings, and their materializer: the proxy's servers and forced hosts written
 * into its config file (an {@code instance_files} row that is otherwise the operator's, pushed into a present
 * container), a generated SRV row in the DNS tier, the proxy-to-backend link network and the forwarding-secret
 * hand-off -- all reconciled on every change.
 *
 * SECURITY CORE: creating or changing a mapping requires authority over BOTH records --
 * manage on the domain's parent site AND manage on both instances -- so a tenant who
 * controls an instance cannot aim someone else's domain at it, and a tenant who controls
 * a domain cannot aim it at someone else's instance. Enforced HERE, the one funnel every
 * surface routes through, never in a resource.
 *
 * AIDEV-NOTE: control-plane rows (mapping, generated file, DNS) are the source of truth
 * and always materialize; DAEMON-side convergence (link network, file push) happens
 * immediately when the containers are present, and otherwise at deploy -- which REFUSES
 * when the policy cannot be enforced, so deferral is never a bypass. An UNREACHABLE
 * daemon defers the same way, loudly logged.
 */
public final class GameDomains {

    /** {@code generated_by} token for everything this materializer writes. */
    public static final String SOURCE = GeneratedDnsRecords.SOURCE_GAME_DOMAIN;

    /** The proxy-side secret variable a Velocity template declares (auto-generated). */
    public static final String PROXY_SECRET_KEY = "FORWARDING_SECRET";

    /** The backend-side secret variable this materializer fills from the proxy's. */
    public static final String BACKEND_SECRET_KEY = "VELOCITY_FORWARDING_SECRET";

    /** SRV service prefix; Minecraft clients look up {@code _minecraft._tcp.<host>}. */
    static final String SRV_PREFIX = "_minecraft._tcp";

    private static volatile boolean installed;

    private GameDomains() {
    }

    /** Link-network handle of one proxy/backend pair (shared by all their mappings). */
    public static @NonNull String linkHandle(int proxyId, int backendId) {
        return ControllerScope.handle(ControllerScope.KIND_GAMELINK, proxyId + "-" + backendId);
    }

    /**
     * Per-server link-network handles of every proxy backend whose proxy app is live: the isolation sweep's inventory
     * of game link networks whose kernel chains must exist (a host reboot erases them while the containers restart).
     */
    public static @NonNull Map<Integer, List<String>> liveLinkHandles() {
        Map<Integer, List<String>> byServer = new LinkedHashMap<>();
        List<Row> backends = Models.get(GameProxyBackendModel.class).find().all();
        Set<Integer> proxyIds = new LinkedHashSet<>();
        for (Row backend : backends) {
            proxyIds.add(backend.get(GameProxyBackendModel.PROXY_INSTANCE_ID));
        }
        Map<Integer, Row> proxies = new HashMap<>();
        if (!proxyIds.isEmpty()) {
            for (Row proxy : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(proxyIds)).all()) {
                proxies.put(proxy.get(InstanceModel.ID), proxy);
            }
        }
        for (Row backend : backends) {
            Row proxy = proxies.get(backend.get(GameProxyBackendModel.PROXY_INSTANCE_ID));
            if (proxy == null) {
                continue;
            }
            byServer.computeIfAbsent(
                    HostModel.canonicalHostId(proxy.get(InstanceModel.HOST_ID)),
                    key -> new ArrayList<>())
                .add(linkHandle(backend.get(GameProxyBackendModel.PROXY_INSTANCE_ID),
                    backend.get(GameProxyBackendModel.BACKEND_INSTANCE_ID)));
        }
        return byServer;
    }

    /**
     * Install the domain-row cascade: a mapping dies with its domain row, taking its
     * generated output along -- the domain delete path never fires ORM remove hooks on
     * the mapping otherwise.
     */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        GameProxyBackends.install();
        SiteDomainModel.SCHEMA.addBeforeRemoveHook(context -> {
            for (Object key : context.doomedPrimaryKeys()) {
                if (!(key instanceof Integer domainId)) {
                    continue;
                }
                for (Row mapping : Models.get(GameDomainModel.class)
                        .findBySiteDomainId(domainId)) {
                    deleteMapping(mapping, true);
                }
            }
        });
        // A changed host address re-reconciles every mapping whose proxy runs on that
        // host: a stale A record pointing at an address the host no longer owns is a
        // dangling pointer (the class the release-quarantine ledger exists to prevent).
        // Before/after pairing because only beforeWrite can still see the STORED values;
        // reconciling on every save would bump zone serials on each host probe.
        HostModel.SCHEMA.addBeforeWriteHook(context -> {
            Row row = context.getRow();
            if (row == null) {
                return;
            }
            Row stored = StoredRows.of(Models.get(HostModel.class), row);
            boolean changed = row.changes(HostModel.PUBLIC_IPV4, stored)
                || row.changes(HostModel.PUBLIC_IPV6, stored);
            if (changed) {
                context.setAttribute(SERVER_ADDRESS_CHANGED, Boolean.TRUE);
            }
        });
        HostModel.SCHEMA.addAfterSaveHook(context -> {
            if (!Boolean.TRUE.equals(context.getAttribute(SERVER_ADDRESS_CHANGED))) {
                return;
            }
            Row row = context.getRow();
            Object id = row != null ? row.get(HostModel.ID.getName()) : null;
            if (id instanceof Integer serverId) {
                afterHostAddressChange(serverId);
            }
        });
        // The proxy's config file is the operator's; while the proxy has a backend or an address every save of it is
        // written with Hohenheim's tables, so an edit through the Provisioning tab or config_file_set never drops them.
        InstanceFileModel.SCHEMA.addBeforeWriteHook(context -> {
            Row row = context.getRow();
            if (row == null || !(row.isWritten(InstanceFileModel.CONTENT)
                    || row.isWritten(InstanceFileModel.CONTAINER_PATH))) {
                return;
            }
            Row stored = StoredRows.of(Models.get(InstanceFileModel.class), row);
            Object instance = row.afterWrite(InstanceFileModel.INSTANCE_ID, stored);
            if (!VelocityConfigs.FILE.path().equals(row.afterWrite(InstanceFileModel.CONTAINER_PATH, stored))
                    || !(instance instanceof Integer proxyId)) {
                return;
            }
            ProxyParts parts = partsOf(proxyId);
            if (parts.isEmpty() && Models.get(GameDomainModel.class).findByProxyId(proxyId).isEmpty()) {
                return;
            }
            Object content = row.afterWrite(InstanceFileModel.CONTENT, stored);
            row.set(InstanceFileModel.CONTENT, spliced(parts, content == null ? "" : String.valueOf(content),
                "content"));
        });
    }

    /** Context key the address-change before/after pairing hands its verdict over. */
    private static final String SERVER_ADDRESS_CHANGED = "hohenheim.game.server-address-changed";

    /**
     * Re-reconcile the generated DNS of every mapping whose PROXY runs on this host --
     * the A/AAAA values are the host's declared addresses, so they move (or come down)
     * with the declaration.
     */
    public static void afterHostAddressChange(int serverId) {
        for (Row mapping : Models.get(GameDomainModel.class).find().all()) {
            Integer proxyId = mapping.get(GameDomainModel.PROXY_INSTANCE_ID);
            if (proxyId == null) {
                continue;
            }
            Row server = proxyServer(proxyId);
            if (server != null && Objects.equals(server.get(HostModel.ID), serverId)) {
                reconcileDns(mapping);
            }
        }
        GameAddresses.afterHostAddressChange(serverId);
    }

    // -- the authorized write funnel ------------------------------------------

    /**
     * Validate, authorize and save a new or changed mapping, then materialize its output
     * (and the PREVIOUS proxy's, when the mapping moved).
     *
     * @throws Violations naming the missing authority or the structural refusal
     */
    public static @NonNull Row applyAuthorized(@NonNull AccessContext ctx, @NonNull Row row) {
        GameDomainModel model = Models.get(GameDomainModel.class);
        Integer id = row.get(GameDomainModel.ID);
        Row stored = StoredRows.of(model, row);

        int siteDomainId = requireInt(row.afterWrite(GameDomainModel.SITE_DOMAIN_ID, stored),
            "site_domain_id");
        int backendId = requireInt(row.afterWrite(GameDomainModel.BACKEND_INSTANCE_ID, stored),
            "backend_instance_id");
        int proxyId = requireInt(row.afterWrite(GameDomainModel.PROXY_INSTANCE_ID, stored),
            "proxy_instance_id");

        Row domain = requireDomain(siteDomainId);
        Row backend = requireInstance(backendId, "backend_instance_id");
        Row proxy = requireInstance(proxyId, "proxy_instance_id");

        if (backendId == proxyId) {
            throw Violations.ofField("proxy_instance_id", proxyId,
                HohenheimMicrocopy.VIOLATIONS.of("game_domain_same_instance"));
        }
        // Docker networks are per-host: a proxy cannot reach a backend on another server.
        if (HostModel.canonicalHostId(backend.get(InstanceModel.HOST_ID))
                != HostModel.canonicalHostId(proxy.get(InstanceModel.HOST_ID))) {
            throw Violations.ofField("backend_instance_id", backendId,
                HohenheimMicrocopy.VIOLATIONS.of("game_domain_cross_host"));
        }
        // Named duplicate refusal before the unique index turns it into an anonymous one.
        Row duplicate = model.find()
            .where(GameDomainModel.SITE_DOMAIN_ID.eq(siteDomainId))
            .and(GameDomainModel.PROXY_INSTANCE_ID.eq(proxyId))
            .first();
        if (duplicate != null && !Objects.equals(duplicate.get(GameDomainModel.ID), id)) {
            throw Violations.ofField("site_domain_id", siteDomainId,
                HohenheimMicrocopy.VIOLATIONS.of("game_domain_duplicate"));
        }

        requireAuthority(ctx, domain, backendId, proxyId);
        if (stored != null) {
            // Changing a side away also needs authority over the side being LEFT: a
            // principal must not detach a mapping from a domain or instance it cannot
            // speak for.
            Integer oldDomainId = stored.get(GameDomainModel.SITE_DOMAIN_ID);
            Integer oldBackend = stored.get(GameDomainModel.BACKEND_INSTANCE_ID);
            Integer oldProxy = stored.get(GameDomainModel.PROXY_INSTANCE_ID);
            if (oldDomainId != null && oldDomainId != siteDomainId) {
                Row oldDomain = Models.get(SiteDomainModel.class).findById(oldDomainId);
                if (oldDomain != null) {
                    requireDomainAuthority(ctx, oldDomain);
                }
            }
            if (oldBackend != null && oldBackend != backendId) {
                requireInstanceAuthority(ctx, oldBackend, "backend_instance_id");
            }
            if (oldProxy != null && oldProxy != proxyId) {
                requireInstanceAuthority(ctx, oldProxy, "proxy_instance_id");
            }
        }

        requireFallbacks(row.afterWrite(GameDomainModel.FALLBACKS, stored), proxyId, backendId);
        Integer oldProxyId = stored != null ? stored.get(GameDomainModel.PROXY_INSTANCE_ID) : null;

        // AIDEV-NOTE: ONE transaction around the save and every step that can refuse after
        // it (game_link_failed, game_push_failed, game_materialize_failed). Saved first and
        // materialized outside a transaction, a refused materialization left the mapping
        // stored, and the operator's retry was then refused as game_domain_duplicate. The
        // zenit-cms mutation transaction already wrapped the resource path; this makes the
        // funnel atomic for EVERY caller (a nested call joins the caller's transaction).
        // Daemon-side effects cannot roll back: a link network created before a later
        // refusal is harmless and reused by the retry. The backend a mapping leaves stays on
        // its proxy (a backend exists in its own right), and so does its link.
        model.getResolvedDatasource().withTransaction(transaction -> {
            model.save(row);

            materializeMapping(row);
            if (oldProxyId != null && oldProxyId != proxyId) {
                materializeProxyConfig(oldProxyId, false);
            }
        });
        return row;
    }

    /**
     * The fallbacks name backends of the address's own proxy, each once, never the address's own backend.
     *
     * @throws Violations on {@code fallbacks} naming the first name that is none of those
     */
    private static void requireFallbacks(@Nullable List<String> fallbacks, int proxyId, int backendId) {
        if (fallbacks == null || fallbacks.isEmpty()) {
            return;
        }
        Map<String, Integer> appOf = new HashMap<>();
        for (Row backend : Models.get(GameProxyBackendModel.class).findByProxyId(proxyId)) {
            appOf.put(backend.get(GameProxyBackendModel.NAME), backend.get(GameProxyBackendModel.BACKEND_INSTANCE_ID));
        }
        Set<String> seen = new HashSet<>();
        String field = GameDomainModel.FALLBACKS.getName();
        for (String name : fallbacks) {
            Integer app = appOf.get(name);
            String key = app == null ? "game_address_fallback_unknown"
                : app == backendId ? "game_address_fallback_own"
                : !seen.add(name) ? "game_address_fallback_twice" : null;
            if (key != null) {
                throw Violations.ofField(field, fallbacks, HohenheimMicrocopy.VIOLATIONS.of(key)
                    .withArg("name", name));
            }
        }
    }

    /**
     * Delete one mapping and its generated output. Any single-side authority suffices:
     * severing a mapping only REDUCES exposure, and each stakeholder must be able to
     * cut a link that involves their record.
     */
    public static void deleteAuthorized(@NonNull AccessContext ctx, int mappingId) {
        GameDomainModel model = Models.get(GameDomainModel.class);
        Row mapping = model.findById(mappingId);
        if (mapping == null) {
            return;
        }
        boolean allowed = HohenheimAccess.isAdmin(ctx);
        if (!allowed) {
            Integer domainId = mapping.get(GameDomainModel.SITE_DOMAIN_ID);
            Row domain = domainId != null
                ? Models.get(SiteDomainModel.class).findById(domainId) : null;
            Integer siteId = domain != null ? domain.get(SiteDomainModel.SITE_ID) : null;
            allowed = (siteId != null && HohenheimAccess.canManageSite(ctx, siteId))
                || HohenheimAccess.hasInstanceCapability(ctx, mapping.get(GameDomainModel.BACKEND_INSTANCE_ID),
                    HohenheimCapabilities.CONFIG)
                || HohenheimAccess.hasInstanceCapability(ctx, mapping.get(GameDomainModel.PROXY_INSTANCE_ID),
                    HohenheimCapabilities.CONFIG);
        }
        if (!allowed) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("game_domain_authority_none"));
        }
        deleteMapping(mapping, false);
    }

    // -- lifecycle wiring (instance tier) -------------------------------------

    /**
     * Whether the app is a proxy: it has backends, its proxy file, or the forwarding secret a proxy hands its
     * backends (a fresh proxy made from its template, before anything was routed through it).
     */
    public static boolean isProxy(@Nullable Integer instanceId) {
        if (instanceId == null) {
            return false;
        }
        if (Models.get(GameProxyBackendModel.class).find()
                .where(GameProxyBackendModel.PROXY_INSTANCE_ID.eq(instanceId)).first() != null
                || proxyFile(instanceId) != null) {
            return true;
        }
        return Models.get(InstanceVariableModel.class).find()
            .where(InstanceVariableModel.INSTANCE_ID.eq(instanceId))
            .and(InstanceVariableModel.KEY.eq(PROXY_SECRET_KEY)).first() != null;
    }

    /**
     * Whether any mapping or proxy backend names this instance as backend OR proxy -- the pair lock the
     * migration lane asks: a pair rides a HOST-LOCAL link network (see the cross-host refusals), so moving either
     * side alone would break the invariant the create path refuses.
     */
    public static boolean isPaired(int instanceId) {
        return !Models.get(GameDomainModel.class).findByInstanceId(instanceId).isEmpty()
            || !Models.get(GameProxyBackendModel.class).findByInstanceId(instanceId).isEmpty();
    }

    /**
     * Explicit cleanup for {@code InstanceService.destroy}: destroy SOFT-deletes through
     * save(), so remove hooks never fire and nothing else would take the mappings, their
     * DNS rows, the proxy backends (and every fallback naming them) or the link networks
     * down with the instance. The mappings go first, so no backend is still routed when it goes.
     */
    public static void deleteForInstance(int instanceId) {
        for (Row mapping : Models.get(GameDomainModel.class).findByInstanceId(instanceId)) {
            deleteMapping(mapping, true);
        }
        GameProxyBackends.deleteFor(instanceId);
        GameAddresses.removeFor(instanceId);
    }

    /**
     * Attach the instance's link networks between container CREATE and START: deploy
     * recreates the container, which drops every non-primary network attachment.
     *
     * @throws IOException when a link network or attachment cannot be enforced
     * @throws Violations when backends exist but the driver cannot do link networks
     */
    public static void attachLinksBeforeStart(InstanceService.Resolved resolved,
                                              int instanceId) throws IOException {
        List<Row> backends = Models.get(GameProxyBackendModel.class).findByInstanceId(instanceId);
        if (backends.isEmpty()) {
            return;
        }
        LinkNetworkSupport links = requireLinkSupport(resolved, instanceId);
        for (Row backend : backends) {
            int proxyId = backend.get(GameProxyBackendModel.PROXY_INSTANCE_ID);
            int backendId = backend.get(GameProxyBackendModel.BACKEND_INSTANCE_ID);
            String handle = linkHandle(proxyId, backendId);
            links.ensureLinkNetwork(handle, OwnerLabels.of(InstanceModel.MODEL_ID, backendId),
                Egress.OPEN);
            links.connectToLinkNetwork(handle, resolved.spec().handle(), List.of());
        }
    }

    /**
     * After a successful deploy: the published proxy port may have changed (loopback
     * publications are ephemeral), so every SRV row riding this proxy re-reconciles.
     */
    public static void afterInstanceDeploy(int instanceId) {
        for (Row mapping : Models.get(GameDomainModel.class).findByProxyId(instanceId)) {
            reconcileDns(mapping);
        }
        GameAddresses.reconcile(instanceId);
    }

    // -- materialization ------------------------------------------------------

    /**
     * Full materialization of one mapping: its backend on the proxy (made when it has none, whose save materializes
     * the link, the secret and the proxy's file), else the link, secret hand-off and proxy file again; then DNS.
     */
    private static void materializeMapping(@NonNull Row mapping) {
        int proxyId = mapping.get(GameDomainModel.PROXY_INSTANCE_ID);
        int backendId = mapping.get(GameDomainModel.BACKEND_INSTANCE_ID);
        if (!GameProxyBackends.ensureFor(proxyId, backendId)) {
            backendChanged(proxyId, backendId, false);
        }
        reconcileDns(mapping);
    }

    /** A backend of the proxy was made or changed: its link, the secret hand-off and the proxy's file follow. */
    static void backendChanged(int proxyId, int backendId, boolean tolerateDaemonFailure) {
        ensureLink(proxyId, backendId);
        syncBackendSecret(proxyId, backendId);
        materializeProxyConfig(proxyId, tolerateDaemonFailure);
    }

    /** A backend left the proxy: the proxy's file without it, and its link down. */
    static void backendRemoved(int proxyId, int backendId, boolean tolerateDaemonFailure) {
        try {
            materializeProxyConfig(proxyId, tolerateDaemonFailure);
        } catch (Violations refused) {
            if (!tolerateDaemonFailure) {
                throw refused;
            }
            Blast.log("GAME: proxy", proxyId, "config re-render after backend removal failed:",
                refused.getMessage());
        }
        maybeRemoveLink(proxyId, backendId);
    }

    /** System-path delete: generated DNS rows, the row, the proxy re-render. */
    private static void deleteMapping(@NonNull Row mapping, boolean tolerateDaemonFailure) {
        Integer mappingId = mapping.get(GameDomainModel.ID);
        int proxyId = mapping.get(GameDomainModel.PROXY_INSTANCE_ID);
        if (mappingId != null) {
            removeDnsFor(mappingId);
        }
        Models.get(GameDomainModel.class).delete(mapping);
        try {
            materializeProxyConfig(proxyId, tolerateDaemonFailure);
        } catch (Violations refused) {
            if (!tolerateDaemonFailure) {
                throw refused;
            }
            Blast.log("GAME: proxy", proxyId, "config re-render after mapping delete"
                + " failed:", refused.getMessage());
        }
    }

    /**
     * Write the proxy's backends (its try list among them) and its addresses' forced hosts into its config file,
     * creating the file from the starting document when it has none (and a backend or address needs it), and push it
     * into a present container. The last backend gone, the two tables are emptied and the operator's file stays.
     */
    static void materializeProxyConfig(int proxyId, boolean tolerateDaemonFailure) {
        Model files = Models.get(InstanceFileModel.class);
        try {
            ProxyParts parts = partsOf(proxyId);
            Row existing = proxyFile(proxyId);
            if (existing != null && SOURCE.equals(existing.get(InstanceFileModel.GENERATED_BY))) {
                existing = adopt(existing, proxyId);
            }
            if (existing == null && parts.isEmpty()) {
                return;
            }
            Row target = existing != null ? existing : files.createEmptyRow();
            String document = existing != null ? contentOf(existing)
                : VelocityConfigs.FILE.starting(proxyBindPort(proxyId));
            if (existing == null) {
                target.set(InstanceFileModel.INSTANCE_ID, proxyId);
                target.set(InstanceFileModel.CONTAINER_PATH, VelocityConfigs.FILE.path());
                target.set(InstanceFileModel.MODE, "0644");
            }
            if (target.setIfChanged(InstanceFileModel.CONTENT, spliced(parts, document, null)) || existing == null) {
                files.save(target);
            }
        } catch (Violations refused) {
            throw refused;
        } catch (Exception e) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("game_materialize_failed")
                .withArg("reason", HohenheimViolations.reasonOf(e)));
        }

        pushFiles(proxyId, tolerateDaemonFailure);
    }

    /**
     * What Hohenheim writes into one proxy's file.
     *
     * @param backends    the proxy's backends, in its order
     * @param forcedHosts its enabled addresses with a hostname, in address order
     */
    private record ProxyParts(@NonNull List<ProxyConfigFile.Backend> backends,
                              @NonNull List<ProxyConfigFile.ForcedHost> forcedHosts) {

        boolean isEmpty() {
            return this.backends.isEmpty() && this.forcedHosts.isEmpty();
        }
    }

    /**
     * Reads the proxy's backends, its addresses and their hostnames in three queries whatever their number.
     *
     * AIDEV-NOTE: an enabled address whose pair has no backend (one a direct save enabled, never the funnel) routes
     * nothing until its next save makes one: fail closed, and said in the log. A fallback naming no backend of the
     * proxy (only a raw write leaves one) is left out the same way.
     *
     * @return the proxy's parts, in the proxy's order and address order
     */
    private static @NonNull ProxyParts partsOf(int proxyId) {
        List<ProxyConfigFile.Backend> backends = new ArrayList<>();
        Map<Integer, String> nameOf = new HashMap<>();
        for (Row backend : Models.get(GameProxyBackendModel.class).findByProxyId(proxyId)) {
            int app = backend.get(GameProxyBackendModel.BACKEND_INSTANCE_ID);
            String name = backend.get(GameProxyBackendModel.NAME);
            Integer port = backend.get(GameProxyBackendModel.PORT);
            nameOf.put(app, name);
            backends.add(new ProxyConfigFile.Backend(name, ControllerScope.handle(ControllerScope.KIND_INSTANCE, app),
                port != null ? port : GameProxyBackendModel.DEFAULT_PORT,
                !Boolean.FALSE.equals(backend.get(GameProxyBackendModel.TRIED))));
        }
        List<Row> mappings = new ArrayList<>();
        Set<Integer> domainIds = new LinkedHashSet<>();
        for (Row mapping : Models.get(GameDomainModel.class).findByProxyId(proxyId)) {
            if (Boolean.TRUE.equals(mapping.get(GameDomainModel.ENABLED))) {
                mappings.add(mapping);
                domainIds.add(mapping.get(GameDomainModel.SITE_DOMAIN_ID));
            }
        }
        Map<Integer, String> hostnames = new HashMap<>();
        if (!domainIds.isEmpty()) {
            for (Row domain : Models.get(SiteDomainModel.class).find().where(SiteDomainModel.ID.in(domainIds))
                    .all()) {
                hostnames.put(domain.get(SiteDomainModel.ID), domain.get(SiteDomainModel.HOSTNAME));
            }
        }
        List<ProxyConfigFile.ForcedHost> forcedHosts = new ArrayList<>();
        for (Row mapping : mappings) {
            String hostname = hostnames.get(mapping.get(GameDomainModel.SITE_DOMAIN_ID));
            if (hostname == null || hostname.isBlank()) {
                continue;
            }
            String own = nameOf.get(mapping.get(GameDomainModel.BACKEND_INSTANCE_ID));
            if (own == null) {
                Blast.log("GAME: address", mapping.get(GameDomainModel.ID), "has no backend on proxy", proxyId,
                    "and routes nothing until it is saved");
                continue;
            }
            List<String> names = new ArrayList<>(List.of(own));
            List<String> fallbacks = mapping.get(GameDomainModel.FALLBACKS);
            if (fallbacks != null) {
                for (String fallback : fallbacks) {
                    if (nameOf.containsValue(fallback) && !names.contains(fallback)) {
                        names.add(fallback);
                    }
                }
            }
            forcedHosts.add(new ProxyConfigFile.ForcedHost(hostname, names));
        }
        return new ProxyParts(backends, forcedHosts);
    }

    /**
     * @param field the input a refusal is anchored on, or null for a refusal of the whole write
     * @throws Violations {@code game_file_unreadable} naming the line Hohenheim cannot read past
     */
    private static @NonNull String spliced(@NonNull ProxyParts parts, @NonNull String document,
                                           @Nullable String field) {
        try {
            return VelocityConfigs.FILE.withBackends(document, parts.backends(), parts.forcedHosts());
        } catch (TomlTables.FormatException unreadable) {
            var words = HohenheimMicrocopy.VIOLATIONS.of("game_file_unreadable")
                .withArg("path", VelocityConfigs.FILE.path())
                .withArg("line", unreadable.line())
                .withArg("column", unreadable.column());
            throw field == null ? Violations.ofForm(words) : Violations.ofField(field, null, words);
        }
    }

    private static @Nullable Row proxyFile(int proxyId) {
        return Models.get(InstanceFileModel.class).find()
            .where(InstanceFileModel.INSTANCE_ID.eq(proxyId))
            .and(InstanceFileModel.CONTAINER_PATH.eq(VelocityConfigs.FILE.path()))
            .first();
    }

    private static @NonNull String contentOf(@NonNull Row file) {
        String content = file.get(InstanceFileModel.CONTENT);
        return content == null ? "" : content;
    }

    /**
     * Give every proxy file an earlier version wrote wholly (attributed {@code game_domain}) to its operator, once at
     * boot ({@link ProxyConfigFileAdoption}); the materializer adopts any it still meets.
     */
    public static void adoptGeneratedProxyFiles() {
        for (Row file : Models.get(InstanceFileModel.class).find()
                .where(InstanceFileModel.CONTAINER_PATH.eq(VelocityConfigs.FILE.path()))
                .and(InstanceFileModel.GENERATED_BY.eq(SOURCE)).all()) {
            Integer proxyId = file.get(InstanceFileModel.INSTANCE_ID);
            if (proxyId != null) {
                adopt(file, proxyId);
            }
        }
    }

    /**
     * Replace a wholly generated proxy file with the operator's: the starting document with the current routes.
     *
     * AIDEV-NOTE: an attributed row's columns can be neither cleared nor edited outside its scope
     * (GeneratedRows.installGuards), so the old row is swept and a new one made. Nothing is lost: an earlier version
     * wrote every line of it, the same server and forced-host lines it gets again here; only its "manual edits are
     * overwritten" header goes. The proxy's history shows the file removed and added.
     *
     * @return the new row
     */
    private static @NonNull Row adopt(@NonNull Row generated, int proxyId) {
        Model files = Models.get(InstanceFileModel.class);
        GeneratedRows.sweeping(() -> files.delete(generated));
        Row adopted = files.createEmptyRow();
        adopted.set(InstanceFileModel.INSTANCE_ID, proxyId);
        adopted.set(InstanceFileModel.CONTAINER_PATH, VelocityConfigs.FILE.path());
        String mode = generated.get(InstanceFileModel.MODE);
        adopted.set(InstanceFileModel.MODE, mode == null || mode.isBlank() ? "0644" : mode);
        adopted.set(InstanceFileModel.CONTENT, spliced(partsOf(proxyId),
            VelocityConfigs.FILE.starting(proxyBindPort(proxyId)), null));
        files.save(adopted);
        return adopted;
    }

    /**
     * Push the proxy's (or backend's) config files into its container when one is
     * present, and ask a live Velocity console to reload. ABSENT defers to deploy;
     * UNREACHABLE defers loudly (deploy re-stages unconditionally).
     */
    private static void pushFiles(int instanceId, boolean tolerateDaemonFailure) {
        try {
            new InstanceService().restageConfigFiles(instanceId);
        } catch (IOException | RuntimeException e) {
            if (!tolerateDaemonFailure) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("game_push_failed")
                    .withArg("reason", HohenheimViolations.reasonOf(e)));
            }
            Blast.log("GAME: could not push config files into instance", instanceId,
                "-- they will land at the next deploy:", e.getMessage());
            return;
        }
        try {
            if (InstanceConsoles.peek(instanceId) != null) {
                InstanceConsoles.sendCommand(instanceId, "velocity reload");
            }
        } catch (RuntimeException e) {
            // The file is in place; a failed reload only delays pickup to the next start.
            Blast.log("GAME: velocity reload on instance", instanceId, "failed:",
                e.getMessage());
        }
    }

    /**
     * Hand the proxy's forwarding secret to the backend as an ENCRYPTED instance
     * variable, so the backend's config renders it at stage time and it is never
     * persisted plaintext.
     */
    static void syncBackendSecret(int proxyId, int backendId) {
        InstanceVariables variables = new InstanceVariables();
        String secret = variables.valuesFor(proxyId).get(PROXY_SECRET_KEY);
        if (secret == null || secret.isBlank()) {
            return;   // the proxy declares no forwarding secret; nothing to hand off
        }
        if (secret.equals(variables.valuesFor(backendId).get(BACKEND_SECRET_KEY))) {
            return;
        }
        Model model = Models.get(InstanceVariableModel.class);
        Row existing = model.find()
            .where(InstanceVariableModel.INSTANCE_ID.eq(backendId))
            .and(InstanceVariableModel.KEY.eq(BACKEND_SECRET_KEY))
            .first();
        Row row = existing != null ? existing : model.createEmptyRow();
        if (existing == null) {
            row.set(InstanceVariableModel.INSTANCE_ID, backendId);
            row.set(InstanceVariableModel.KEY, BACKEND_SECRET_KEY);
        }
        row.set(InstanceVariableModel.KIND, InstanceVariableModel.KIND_SECRET);
        row.set(InstanceVariableModel.PLAIN_VALUE, null);
        row.set(InstanceVariableModel.SECRET_VALUE, secret);
        model.save(row);
        pushFiles(backendId, true);
    }

    /** One desired generated row: type + owner name + the type-specific payload. */
    private record DesiredRecord(@NonNull String type, @NonNull String owner,
                                 @NonNull String value, @Nullable Integer port) {
    }

    /**
     * Reconcile the mapping's generated DNS output: an SRV row aimed at the mapped hostname on the proxy's PUBLIC
     * pre-allocated port, plus its A/AAAA rows ({@link #reconcileRecords}).
     */
    static void reconcileDns(@NonNull Row mapping) {
        Integer mappingId = mapping.get(GameDomainModel.ID);
        if (mappingId == null) {
            return;
        }
        Row domain = mappingDomain(mapping);
        String hostname = Boolean.TRUE.equals(mapping.get(GameDomainModel.ENABLED)) && domain != null
            ? domain.get(SiteDomainModel.HOSTNAME) : null;
        Integer proxyId = mapping.get(GameDomainModel.PROXY_INSTANCE_ID);
        reconcileRecords(GameDomainModel.MODEL_ID, mappingId, hostname, SRV_PREFIX,
            proxyId == null ? null : publicProxyPort(proxyId), proxyId == null ? null : proxyServer(proxyId));
    }

    /**
     * Reconcile one owner's generated game records: an SRV row at {@code <srvPrefix>.<hostname>} aimed at the
     * hostname on its PUBLIC host port, plus an A (and AAAA) row at that hostname carrying the host's DECLARED public
     * address, so the SRV target resolves off our own zone. Updates or removes ONLY rows carrying this owner's exact
     * attribution; a foreign or hand-authored row is never touched. A game mapping and a game server's own game
     * address both write through here.
     *
     * AIDEV-NOTE: DNS materializes ONLY off a PUBLIC publication. A loopback-published
     * workload is unreachable from outside by design, so an SRV/A pair pointing at it would
     * be exactly the dangling-pointer shape this class exists to kill -- the rows come
     * down (or never appear) instead. A rows additionally need the server-address
     * authority (servers.public_ipv4/6); a public port on a host with no declared
     * address generates the SRV only, for operators whose A records live elsewhere.
     *
     * @param hostname   the name, or null when the owner wants no records (they come down)
     * @param srvPrefix  the SRV owner label ({@code _minecraft._tcp}), or null for the address records alone
     * @param publicPort the public host port, or null when there is none (the records come down)
     * @param server     the host's row, whose declared addresses the A/AAAA rows carry
     */
    public static void reconcileRecords(@NonNull Identifier ownerModel, int ownerId, @Nullable String hostname,
                                        @Nullable String srvPrefix, @Nullable Integer publicPort,
                                        @Nullable Row server) {
        Model records = Models.get(DnsRecordModel.class);
        List<Row> owned = ownedDnsRows(ownerModel, ownerId);

        Row desiredZone = null;
        List<DesiredRecord> desired = new ArrayList<>();
        if (hostname != null && !hostname.isBlank()) {
            desiredZone = zoneFor(hostname);
            if (desiredZone != null && publicPort != null) {
                String origin = desiredZone.get(DnsZoneModel.ORIGIN);
                String relative = DnsNames.relative(origin, hostname);
                if (srvPrefix != null) {
                    String srvOwner = DnsNames.APEX.equals(relative) ? srvPrefix : srvPrefix + "." + relative;
                    desired.add(new DesiredRecord(DnsRecordModel.TYPE_SRV, srvOwner, hostname, publicPort));
                }
                String v4 = server != null ? server.get(HostModel.PUBLIC_IPV4) : null;
                String v6 = server != null ? server.get(HostModel.PUBLIC_IPV6) : null;
                if (v4 != null && !v4.isBlank()) {
                    desired.add(new DesiredRecord(DnsRecordModel.TYPE_A, relative, v4, null));
                }
                if (v6 != null && !v6.isBlank()) {
                    desired.add(new DesiredRecord(DnsRecordModel.TYPE_AAAA, relative, v6, null));
                }
            }
        }
        Set<Integer> touchedZones = new LinkedHashSet<>();
        for (Row row : owned) {
            touchedZones.add(row.get(DnsRecordModel.ZONE_ID));
        }
        try {
            if (desiredZone == null || desired.isEmpty()) {
                // Nothing to serve (disabled, no covering zone, proxy not publicly
                // published): generated rows come down rather than dangle.
                GeneratedRows.sweeping(() -> {
                    for (Row row : owned) {
                        records.delete(row);
                    }
                });
            } else {
                int zoneId = desiredZone.get(DnsZoneModel.ID);
                // Pair each desired type with the owned row of that type; leftovers die.
                Map<String, Row> reusable = new LinkedHashMap<>();
                List<Row> extra = new ArrayList<>();
                for (Row row : owned) {
                    String type = row.get(DnsRecordModel.TYPE);
                    if (type != null && reusable.putIfAbsent(type, row) == null) {
                        continue;
                    }
                    extra.add(row);
                }
                List<Row> writes = new ArrayList<>();
                for (DesiredRecord want : desired) {
                    Row target = reusable.remove(want.type());
                    if (target == null) {
                        target = records.createEmptyRow();
                    }
                    target.set(DnsRecordModel.ZONE_ID, zoneId);
                    target.set(DnsRecordModel.NAME, want.owner());
                    target.set(DnsRecordModel.TYPE, want.type());
                    target.set(DnsRecordModel.DATA,
                        DnsRecordModel.TYPE_SRV.equals(want.type())
                            ? DnsRecordModel.dataFor(want.type(), 0, 5, want.port())
                            : null);
                    target.set(DnsRecordModel.VALUE, want.value());
                    target.set(DnsRecordModel.ENABLED, true);
                    writes.add(target);
                }
                extra.addAll(reusable.values());
                GeneratedRows.as(new GeneratedRows.Attribution(SOURCE,
                    ownerModel.toString(), ownerId), () -> {
                        for (Row target : writes) {
                            records.save(target);
                        }
                        for (Row row : extra) {
                            records.delete(row);
                        }
                    });
                touchedZones.add(zoneId);
            }
        } catch (Violations refused) {
            throw refused;
        } catch (Exception e) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("game_materialize_failed")
                .withArg("reason", HohenheimViolations.reasonOf(e)));
        }
        bumpZones(touchedZones);
    }

    /** Remove every DNS row carrying this mapping's attribution. */
    static void removeDnsFor(int mappingId) {
        removeRecordsFor(GameDomainModel.MODEL_ID, mappingId);
    }

    /** Remove every game DNS row carrying this owner's attribution. */
    public static void removeRecordsFor(@NonNull Identifier ownerModel, int ownerId) {
        List<Row> owned = ownedDnsRows(ownerModel, ownerId);
        if (owned.isEmpty()) {
            return;
        }
        Model records = Models.get(DnsRecordModel.class);
        GeneratedRows.sweeping(() -> {
            for (Row row : owned) {
                records.delete(row);
            }
        });
        Set<Integer> zones = new LinkedHashSet<>();
        for (Row row : owned) {
            zones.add(row.get(DnsRecordModel.ZONE_ID));
        }
        bumpZones(zones);
    }

    // -- link networks --------------------------------------------------------

    /** Ensure the pair's link network exists and present containers are attached. */
    private static void ensureLink(int proxyId, int backendId) {
        InstanceService service = new InstanceService();
        InstanceService.Resolved proxy = service.resolve(proxyId);
        InstanceService.Resolved backend = service.resolve(backendId);
        ContainerState proxyState = proxy.liveStatus().state();
        ContainerState backendState = backend.liveStatus().state();
        if (proxyState == ContainerState.UNREACHABLE || backendState == ContainerState.UNREACHABLE) {
            Blast.log("GAME: daemon unreachable; link network for mapping pair", proxyId,
                "->", backendId, "will be enforced at the next deploy");
            return;
        }
        if (proxyState == ContainerState.ABSENT && backendState == ContainerState.ABSENT) {
            return;   // nothing to link yet; deploy attaches with the policy enforced
        }
        LinkNetworkSupport links = requireLinkSupport(proxy, proxyId);
        String handle = linkHandle(proxyId, backendId);
        try {
            links.ensureLinkNetwork(handle, OwnerLabels.of(InstanceModel.MODEL_ID, backendId),
                Egress.OPEN);
            if (proxyState != ContainerState.ABSENT) {
                links.connectToLinkNetwork(handle, proxy.spec().handle(), List.of());
            }
            if (backendState != ContainerState.ABSENT) {
                links.connectToLinkNetwork(handle, backend.spec().handle(), List.of());
            }
        } catch (IOException e) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("game_link_failed")
                .withArg("reason", HohenheimViolations.reasonOf(e)));
        }
        // AIDEV-NOTE: connecting a RUNNING container to another network makes Docker
        // re-allocate its ephemeral published host port (observed live: same PID, new
        // HostPort). The ledger and every SRV row riding it would silently go stale, so
        // the port is re-observed here, after the connects.
        refreshProxyPort(proxy, proxyId);
    }

    /** Re-observe the proxy's published port after a link change and refresh the ledger. */
    private static void refreshProxyPort(InstanceService.Resolved proxy, int proxyId) {
        var status = proxy.liveStatus();
        Integer fresh = status.publishedPort();
        if (!status.running() || fresh == null) {
            return;
        }
        Integer recorded = publishedProxyPort(proxyId);
        if (Objects.equals(recorded, fresh)) {
            return;
        }
        PortLedger.releaseOwnerObserved(InstanceModel.MODEL_ID, proxyId);
        PortLedger.recordObserved(proxy.serverId(), "127.0.0.1", fresh, "tcp",
            InstanceModel.MODEL_ID, proxyId, null);
    }

    /** Remove the pair's link network when the proxy no longer has the app as a backend. */
    private static void maybeRemoveLink(int proxyId, int backendId) {
        if (Models.get(GameProxyBackendModel.class).findPair(proxyId, backendId) != null) {
            return;   // still in use
        }
        // Resolve a runtime through whichever side still exists; both gone means the
        // instances' own destroy path already tore their networks down.
        InstanceService service = new InstanceService();
        InstanceService.Resolved resolved = tryResolve(service, proxyId);
        if (resolved == null) {
            resolved = tryResolve(service, backendId);
        }
        if (resolved == null || !(resolved.runtime() instanceof LinkNetworkSupport links)) {
            return;
        }
        try {
            links.removeLinkNetwork(linkHandle(proxyId, backendId));
        } catch (IOException e) {
            Blast.log("GAME: could not remove link network", linkHandle(proxyId, backendId),
                ":", e.getMessage());
        }
        // A disconnect re-allocates the proxy's ephemeral published port just like a
        // connect does; refresh it and re-reconcile the SRV rows of surviving mappings.
        InstanceService.Resolved proxy = tryResolve(new InstanceService(), proxyId);
        if (proxy != null) {
            refreshProxyPort(proxy, proxyId);
            for (Row survivor : Models.get(GameDomainModel.class).findByProxyId(proxyId)) {
                reconcileDns(survivor);
            }
        }
    }

    // -- authority ------------------------------------------------------------

    private static void requireAuthority(@NonNull AccessContext ctx, @NonNull Row domain,
                                         int backendId, int proxyId) {
        requireDomainAuthority(ctx, domain);
        requireInstanceAuthority(ctx, backendId, "backend_instance_id");
        requireInstanceAuthority(ctx, proxyId, "proxy_instance_id");
    }

    private static void requireDomainAuthority(@NonNull AccessContext ctx, @NonNull Row domain) {
        Integer siteId = domain.get(SiteDomainModel.SITE_ID);
        if (siteId == null || !HohenheimAccess.canManageSite(ctx, siteId)) {
            throw Violations.ofField("site_domain_id", domain.get(SiteDomainModel.ID),
                HohenheimMicrocopy.VIOLATIONS.of("game_domain_authority_domain"));
        }
    }

    private static void requireInstanceAuthority(@NonNull AccessContext ctx, int instanceId,
                                                 @NonNull String fieldName) {
        if (!HohenheimAccess.hasInstanceCapability(ctx, instanceId, HohenheimCapabilities.CONFIG)) {
            throw Violations.ofField(fieldName, instanceId,
                HohenheimMicrocopy.VIOLATIONS.of("game_domain_authority_instance"));
        }
    }

    // -- helpers --------------------------------------------------------------

    private static @NonNull List<Row> ownedDnsRows(@NonNull Identifier ownerModel, int ownerId) {
        return Models.get(DnsRecordModel.class).find()
            .where(DnsRecordModel.GENERATED_BY.eq(SOURCE))
            .and(DnsRecordModel.GENERATED_FOR_MODEL.eq(ownerModel.toString()))
            .and(DnsRecordModel.GENERATED_FOR_ID.eq(ownerId))
            .all();
    }

    private static @NonNull LinkNetworkSupport requireLinkSupport(
            InstanceService.Resolved resolved, int instanceId) {
        if (resolved.runtime() instanceof LinkNetworkSupport links) {
            return links;
        }
        throw HohenheimViolations.instanceRefusal("game_link_unsupported", resolved.row(), null);
    }

    private static InstanceService.Resolved tryResolve(
            @NonNull InstanceService service, int instanceId) {
        try {
            return service.resolve(instanceId);
        } catch (Violations gone) {
            return null;
        }
    }

    private static @Nullable Row mappingDomain(@NonNull Row mapping) {
        Integer domainId = mapping.get(GameDomainModel.SITE_DOMAIN_ID);
        return Models.get(SiteDomainModel.class).findById(domainId);
    }

    /**
     * The most specific enabled zone this controller is PRIMARY for containing
     * {@code hostname}, or null; the zone a generated record row may be written into.
     *
     * AIDEV-NOTE: a write path, so it asks {@link DnsZoneStore#findPrimaryZoneFor}, never
     * the enabled-zone list: that list includes SECONDARY (replica) zones, and a row written
     * there publishes nothing (the next AXFR overwrites it) while the serial bump inflates
     * the replica's stored serial and suppresses genuine transfers. The snapshot's row is
     * re-read so a zone disabled or flipped to secondary since the last reload fails closed.
     */
    public static @Nullable Row zoneFor(@NonNull String hostname) {
        DnsZoneSnapshot primary = DnsZoneStore.INSTANCE.findPrimaryZoneFor(hostname);
        if (primary == null) {
            return null;
        }
        Row zone = Models.get(DnsZoneModel.class).findById(primary.getZoneId());
        return zone != null && isEnabledPrimary(zone) ? zone : null;
    }

    private static boolean isEnabledPrimary(@NonNull Row zone) {
        return Boolean.TRUE.equals(zone.get(DnsZoneModel.ENABLED))
            && DnsZoneModel.ROLE_PRIMARY.equals(DnsZoneModel.roleOf(zone));
    }

    /** The proxy's observed published host port, or null when it is not deployed. */
    static @Nullable Integer publishedProxyPort(int proxyId) {
        for (Row claim : PortLedger.claimsOf(InstanceModel.MODEL_ID, proxyId)) {
            if (!PortLedger.isReleasing(claim)) {
                return claim.get(PortAllocationModel.PORT);
            }
        }
        return null;
    }

    /**
     * The proxy's PUBLIC host port -- a held whole-host claim -- or null. THE gate DNS
     * generation rides: a loopback claim never produces DNS rows, because nothing
     * outside this host could connect to what they would point at.
     */
    static @Nullable Integer publicProxyPort(int proxyId) {
        for (Row claim : PortLedger.claimsOf(InstanceModel.MODEL_ID, proxyId)) {
            if (!PortLedger.isReleasing(claim)
                    && "".equals(claim.get(PortAllocationModel.HOST_IP))) {
                return claim.get(PortAllocationModel.PORT);
            }
        }
        return null;
    }

    /** The servers row of the proxy's host, or null when it cannot be resolved. */
    static @Nullable Row proxyServer(int proxyId) {
        Row proxy = Models.get(InstanceModel.class).findById(proxyId);
        if (proxy == null) {
            return null;
        }
        try {
            int serverId = HostModel.canonicalHostId(proxy.get(InstanceModel.HOST_ID));
            return Models.get(HostModel.class).findById(serverId);
        } catch (IllegalArgumentException unknown) {
            return null;
        }
    }

    /**
     * The port Velocity listens on inside its container: its published game port, else (a proxy made before the
     * Velocity template published one) the routing tier's single port, else Velocity's default.
     */
    private static int proxyBindPort(int proxyId) {
        // Trashed included: destroy re-renders a dying proxy's config while it deletes the
        // proxy's mappings, and its own setting is still the port that config binds.
        Row proxy = StoredRows.byId(Models.get(InstanceModel.class), proxyId);
        Map<String, Object> settings = proxy == null ? Map.of() : InstanceModel.settingsOf(proxy);
        for (PublishedPort port : PublishedPort.of(settings)) {
            if (port.purpose().carriesSrv()) {
                return port.containerPort();
            }
        }
        if (settings.get("container_port") instanceof Number port && port.intValue() > 0) {
            return port.intValue();
        }
        return VelocityConfigs.DEFAULT_BIND_PORT;
    }

    private static @NonNull Row requireDomain(int siteDomainId) {
        Row domain = Models.get(SiteDomainModel.class).findById(siteDomainId);
        if (domain == null) {
            throw Violations.ofField("site_domain_id", siteDomainId,
                HohenheimMicrocopy.VIOLATIONS.of("game_domain_missing"));
        }
        Object matchType = domain.get(SiteDomainModel.MATCH_TYPE);
        if (matchType != null && !SiteDomainModel.MATCH_EXACT.equals(matchType)) {
            throw Violations.ofField("site_domain_id", siteDomainId,
                HohenheimMicrocopy.VIOLATIONS.of("game_domain_match_type"));
        }
        return domain;
    }

    private static @NonNull Row requireInstance(int instanceId, @NonNull String fieldName) {
        Row instance = Models.get(InstanceModel.class).find()
            .where(InstanceModel.ID.eq(instanceId))
            .first();
        if (instance == null) {
            throw Violations.ofField(fieldName, instanceId,
                HohenheimMicrocopy.VIOLATIONS.of("game_instance_missing"));
        }
        return instance;
    }

    private static int requireInt(@Nullable Object value, @NonNull String fieldName) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        throw Violations.ofField(fieldName, value,
            HohenheimMicrocopy.VIOLATIONS.of("game_domain_field_required"));
    }

    /**
     * Bump and reload every touched zone this controller is primary for.
     *
     * AIDEV-NOTE: a secondary is skipped even when a row was just swept out of it -- the
     * rows an older version wrongly wrote into a replica come down on the next reconcile,
     * and bumping the replica's serial for that would suppress its genuine transfers.
     */
    private static void bumpZones(@NonNull Set<Integer> zoneIds) {
        DnsZoneModel zones = Models.get(DnsZoneModel.class);
        for (Integer zoneId : zoneIds) {
            if (zoneId == null) {
                continue;
            }
            Row zone = zones.findById(zoneId);
            if (zone != null && DnsZoneModel.ROLE_PRIMARY.equals(DnsZoneModel.roleOf(zone))) {
                DnsZoneStore.INSTANCE.bumpSerialAndReload(zoneId);
            }
        }
    }
}
