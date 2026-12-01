package be.elevenways.hohenheim.server.game;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.GameDomainModel;
import be.elevenways.hohenheim.model.GameProxyBackendModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateFileModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceTemplateVolumeModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.PortAllocationModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.files.FileRoot;
import be.elevenways.hohenheim.server.files.InstanceFiles;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.dns.DnsNames;
import be.elevenways.hohenheim.server.dns.DnsZoneSnapshot;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.hohenheim.server.dns.GeneratedDnsRecords;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.instance.FileFormat;
import be.elevenways.hohenheim.server.instance.InstanceConsoles;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceTemplates;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.OwnedFileParts;
import be.elevenways.hohenheim.server.orm.GeneratedRows;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.LinkNetworkSupport;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.text.TomlTables;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.server.operation.RecordCodes;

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
import java.util.function.Predicate;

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
 * AIDEV-NOTE: where the proxy's file is, its tables, its secret's key and its reload are the proxy's GAME PACKAGE's
 * ({@link ProxyConfigFile}): Hohenheim knows no proxy product. The file is the proxy's own: a config-file row at that
 * path when the app holds one, else the file in its volume, adopted once into a row (every byte kept but the two
 * tables); a proxy holding neither is refused, never given a default beside its real one (a real import wrote a
 * fresh velocity.toml into a container layer while the proxy read the one in its volume). The secret a backend gets
 * is the one the proxy's own file names, handed in the variable the BACKEND's package declares for how it runs.
 */
public final class GameDomains {

    /** {@code generated_by} token for everything this materializer writes. */
    public static final String SOURCE = GeneratedDnsRecords.SOURCE_GAME_DOMAIN;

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
        return InstanceModel.groupedLive(Models.get(GameProxyBackendModel.class).find().all(),
            GameProxyBackendModel.PROXY_INSTANCE_ID,
            (backend, proxy) -> HostModel.canonicalHostId(proxy.get(InstanceModel.HOST_ID)),
            (backend, proxy) -> linkHandle(backend.get(GameProxyBackendModel.PROXY_INSTANCE_ID),
                backend.get(GameProxyBackendModel.BACKEND_INSTANCE_ID)));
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
                if (key instanceof Integer domainId) {
                    requireProxiesAnswer(domainId, null);
                }
            }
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
        // A renamed address withdraws its old forced host from every proxy it is mapped on, as a mapping moved to
        // another domain does: the old hostname leaves the file, the new one is written.
        SiteDomainModel.SCHEMA.addBeforeWriteHook(context -> {
            Row row = context.getRow();
            Row stored = row == null ? null : StoredRows.of(Models.get(SiteDomainModel.class), row);
            if (stored != null && row.changes(SiteDomainModel.HOSTNAME, stored)
                    && stored.get(SiteDomainModel.HOSTNAME) instanceof String old && !old.isBlank()) {
                requireProxiesAnswer(stored.get(SiteDomainModel.ID), row.afterWrite(SiteDomainModel.HOSTNAME, stored));
                context.setAttribute(DOMAIN_RENAMED_FROM, old);
            }
        });
        SiteDomainModel.SCHEMA.addAfterSaveHook(context -> {
            Row row = context.getRow();
            if (!(context.getAttribute(DOMAIN_RENAMED_FROM) instanceof String old) || row == null
                    || !(row.get(SiteDomainModel.ID.getName()) instanceof Integer domainId)) {
                return;
            }
            Set<Integer> proxies = new LinkedHashSet<>();
            for (Row mapping : Models.get(GameDomainModel.class).findBySiteDomainId(domainId)) {
                proxies.add(mapping.get(GameDomainModel.PROXY_INSTANCE_ID));
                reconcileDns(mapping);
            }
            for (int proxyId : proxies) {
                materializeProxyConfig(proxyId, true, Set.of(old));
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
            ProxyPlace place = instance instanceof Integer proxyId ? placeOf(proxyId, false) : null;
            if (place == null || !place.path().equals(row.afterWrite(InstanceFileModel.CONTAINER_PATH, stored))) {
                return;
            }
            int proxyId = (Integer) instance;
            ProxyParts parts = partsOf(proxyId);
            if (parts.isEmpty() && Models.get(GameDomainModel.class).findByProxyId(proxyId).isEmpty()) {
                return;
            }
            Object content = row.afterWrite(InstanceFileModel.CONTENT, stored);
            row.set(InstanceFileModel.CONTENT, spliced(place, parts, content == null ? "" : String.valueOf(content),
                Set.of(), null, "content", null));
        });
        // An app's config files follow the volume they are in when its mount moves; the proxy's own file is adopted
        // from the volume instead (OwnedFileParts.followVolumes).
        InstanceVolumeModel.SCHEMA.addBeforeWriteHook(context -> {
            Row row = context.getRow();
            if (row == null || !row.isWritten(InstanceVolumeModel.CONTAINER_PATH)) {
                return;
            }
            Row stored = StoredRows.of(Models.get(InstanceVolumeModel.class), row);
            if (stored == null || !(stored.get(InstanceVolumeModel.INSTANCE_ID) instanceof Integer appId)
                    || !(stored.get(InstanceVolumeModel.NAME) instanceof String name)) {
                return;
            }
            Object before = stored.get(InstanceVolumeModel.CONTAINER_PATH);
            Object after = row.afterWrite(InstanceVolumeModel.CONTAINER_PATH, stored);
            Row app = Models.get(InstanceModel.class).findById(appId);
            if (app == null || before == null || Objects.equals(before, after)) {
                return;
            }
            Map<String, String> mounts = new LinkedHashMap<>(OwnedFileParts.mountsOf(app));
            mounts.put(name, after == null ? "" : String.valueOf(after));
            OwnedFileParts.followVolumes(appId, Map.of(name, before), mounts, adoptedUnder(app, mounts));
        });
    }

    /** @return the container paths, under the given mounts, of the files Hohenheim adopts from the app's volume */
    private static @NonNull Set<String> adoptedUnder(@NonNull Row app, @NonNull Map<String, String> mounts) {
        GamePackage declared = GamePackages.of(app);
        ProxyConfigFile config = declared == null ? null : declared.proxy();
        String mounted = config == null ? null : OwnedFileParts.volumeRoot(mounts, config.volume());
        return mounted != null ? Set.of(config.pathUnder(mounted)) : Set.of();
    }

    /**
     * Once at boot ({@link ProxyConfigFileAdoption}): the config-file rows an app took from its template follow the
     * app's volumes where the app mounts one elsewhere than its template, as {@link OwnedFileParts#followVolumes}
     * moves them when a mount changes.
     *
     * AIDEV-NOTE: found 2026-11-30 on Daystrom: an imported proxy's mount moved to /home/container before the
     * mount-change hook existed, so its template's /data/velocity.toml and /data/forwarding.secret rows stayed and
     * were written into the container's layer at every write. The template's mounts are where those rows were made.
     */
    public static void followTemplateVolumes() {
        List<Row> apps = Models.get(InstanceModel.class).find().all();
        Set<Integer> templateIds = new LinkedHashSet<>();
        for (Row app : apps) {
            if (app.get(InstanceModel.TEMPLATE_ID) instanceof Integer templateId) {
                templateIds.add(templateId);
            }
        }
        if (templateIds.isEmpty()) {
            return;
        }
        // One read per table, whatever the number of apps: their template's volumes, then their own.
        Map<Integer, Map<String, String>> templateMounts = new HashMap<>();
        for (Row volume : Models.get(InstanceTemplateVolumeModel.class).find()
                .where(InstanceTemplateVolumeModel.TEMPLATE_ID.in(templateIds)).all()) {
            templateMounts.computeIfAbsent(volume.get(InstanceTemplateVolumeModel.TEMPLATE_ID),
                    id -> new LinkedHashMap<>())
                .put(volume.get(InstanceTemplateVolumeModel.NAME),
                    volume.get(InstanceTemplateVolumeModel.CONTAINER_PATH));
        }
        Map<Integer, Map<String, String>> appMounts = new HashMap<>();
        for (Row volume : Models.get(InstanceVolumeModel.class).find().all()) {
            appMounts.computeIfAbsent(volume.get(InstanceVolumeModel.INSTANCE_ID), id -> new LinkedHashMap<>())
                .put(volume.get(InstanceVolumeModel.NAME), volume.get(InstanceVolumeModel.CONTAINER_PATH));
        }
        for (Row app : apps) {
            Map<String, String> before = templateMounts.get(app.get(InstanceModel.TEMPLATE_ID));
            Map<String, String> after = appMounts.getOrDefault(app.get(InstanceModel.ID), Map.of());
            if (before != null && !before.isEmpty() && !after.isEmpty() && !before.equals(after)) {
                OwnedFileParts.followVolumes(app.get(InstanceModel.ID), before, after, adoptedUnder(app, after));
            }
        }
    }

    /**
     * The forwarding-secret file a proxy app took from its template, and whether the proxy reads it.
     *
     * @param path         the file's container path in the app
     * @param templateFile the template's config-file row it is made from
     * @param named        whether the proxy's own config, as the proxy reads it now, names this file as its secret's
     */
    public record StarterSecret(@NonNull String path, @NonNull Row templateFile, boolean named) {
    }

    /**
     * The secret file the app's template ships beside its proxy config (the file the template's config names under
     * the package's secret key), at the app's own mount of that volume, and whether the proxy's config names it now:
     * its file in the volume, else Hohenheim's copy.
     *
     * AIDEV-NOTE: rehearsal R4's K4: an operator's own velocity.toml names forwardingsecret.txt, and Hohenheim wrote
     * its template's 43-byte forwarding.secret beside it at every writing call, read by nothing. A proxy whose own
     * file names its secret file needs no second secret from Hohenheim, so the starter's row applies only while the
     * proxy's config names it ({@link OwnedFileParts#applicable}); the secret handed to backends is always the file
     * the proxy names ({@link #syncBackendSecret}).
     *
     * @return null for an app that is no proxy, has no template, whose template ships no secret file its config names,
     *         or whose own config cannot be read without guessing (nothing is then judged); a proxy whose config is
     *         neither in its volume nor recorded reads as naming it (nothing contradicts the template)
     */
    public static @Nullable StarterSecret starterSecret(@NonNull Row app) {
        Integer appId = app.get(InstanceModel.ID);
        ProxyPlace place = appId == null ? null : placeOf(appId, false);
        Row template = app.get(InstanceModel.TEMPLATE_ID) instanceof Integer templateId
            ? Models.get(InstanceTemplateModel.class).findById(templateId) : null;
        if (place == null || template == null || place.config().secretKey() == null) {
            return null;
        }
        String templateRoot = OwnedFileParts.volumeRoot(InstanceTemplates.declaredPaths(
            template.get(InstanceTemplateModel.ID)), place.config().volume());
        String appRoot = OwnedFileParts.volumeRoot(app, place.config().volume());
        if (templateRoot == null || appRoot == null) {
            return null;
        }
        Map<String, Row> shipped = OwnedFileParts.templateFiles(template);
        String templateConfigPath = place.config().pathUnder(templateRoot);
        Row templateConfig = shipped.get(templateConfigPath.replaceAll("/+", "/"));
        if (templateConfig == null) {
            return null;
        }
        String folder = templateRoot.replaceAll("/+$", "") + "/";
        try {
            String content = templateConfig.get(InstanceTemplateFileModel.CONTENT);
            String starter = place.config().secretPathIn(content == null ? "" : content, templateConfigPath);
            Row templateSecret = starter == null ? null : shipped.get(starter.replaceAll("/+", "/"));
            if (templateSecret == null || !starter.startsWith(folder)) {
                return null;
            }
            String path = (appRoot.replaceAll("/+$", "") + "/" + starter.substring(folder.length()))
                .replaceAll("/+", "/");
            String held = volumeText(appId, place.path());
            Row own = held != null ? null : proxyFile(appId, place);
            String document = held != null ? held : own != null ? contentOf(own) : null;
            return new StarterSecret(path, templateSecret,
                document == null || path.equals(place.config().secretPathIn(document, place.path())));
        } catch (TomlTables.FormatException unreadable) {
            return null;
        }
    }

    /** Context key the address-change before/after pairing hands its verdict over. */
    private static final String SERVER_ADDRESS_CHANGED = "hohenheim.game.server-address-changed";

    /** Context key a renamed address's before/after pairing hands its old hostname over by. */
    private static final String DOMAIN_RENAMED_FROM = "hohenheim.game.domain-renamed-from";

    /**
     * Refuses to delete or rename an address while a proxy it is a forced host of cannot take its file now: that
     * proxy's daemon does not answer, so the forced host would stay in the file under a name no record holds any more,
     * and nothing could withdraw it later. A proxy without a container takes its file at its next deploy from the
     * records, so nothing is lost there (coordinator's ruling 2026-11-30).
     *
     * @param renamedTo the address's new host name, null when it is deleted
     * @throws Violations naming the address, the proxy and the server that does not answer
     */
    private static void requireProxiesAnswer(int domainId, @Nullable String renamedTo) {
        Set<Integer> proxies = new LinkedHashSet<>();
        for (Row mapping : Models.get(GameDomainModel.class).findBySiteDomainId(domainId)) {
            if (Boolean.TRUE.equals(mapping.get(GameDomainModel.ENABLED))) {
                proxies.add(mapping.get(GameDomainModel.PROXY_INSTANCE_ID));
            }
        }
        for (int proxyId : proxies) {
            ContainerState state;
            try {
                state = new InstanceService().resolve(proxyId).liveStatus().state();
            } catch (RuntimeException unasked) {
                // A proxy whose state cannot be asked is one whose file cannot be written now: fail closed.
                state = ContainerState.UNREACHABLE;
            }
            if (state != ContainerState.UNREACHABLE) {
                continue;
            }
            Row domain = Models.get(SiteDomainModel.class).findById(domainId);
            Row proxy = Models.get(InstanceModel.class).findById(proxyId);
            Row server = proxyServer(proxyId);
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of(renamedTo == null
                    ? "game_address_delete_unanswered" : "game_address_rename_unanswered")
                .withArg("hostname", domain == null ? "" : String.valueOf((Object) domain.get(SiteDomainModel.HOSTNAME)))
                .withArg("proxy", proxy == null ? "" : String.valueOf((Object) proxy.get(InstanceModel.NAME)))
                .withArg("server", server == null ? "" : String.valueOf((Object) server.get(HostModel.NAME))));
        }
    }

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
        // The hostname this mapping declared a forced host for until now, when the write stops declaring it there.
        String oldHost = stored == null ? null : hostnameOf(stored);
        String newHost = Boolean.TRUE.equals(row.afterWrite(GameDomainModel.ENABLED, stored))
            ? domain.get(SiteDomainModel.HOSTNAME) : null;
        boolean moved = oldProxyId != null && oldProxyId != proxyId;
        Set<String> withdrawn = oldHost != null && (moved || !oldHost.equals(newHost)) ? Set.of(oldHost) : Set.of();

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

            materializeMapping(row, moved ? Set.of() : withdrawn);
            if (moved) {
                materializeProxyConfig(oldProxyId, false, withdrawn);
            }
        });
        return row;
    }

    /** @return the hostname the mapping as stored declares a forced host for, null while it is disabled */
    private static @Nullable String hostnameOf(@NonNull Row mapping) {
        Row domain = Boolean.TRUE.equals(mapping.get(GameDomainModel.ENABLED)) ? mappingDomain(mapping) : null;
        String hostname = domain == null ? null : domain.get(SiteDomainModel.HOSTNAME);
        return hostname == null || hostname.isBlank() ? null : hostname;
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

    /** Whether the app is a proxy: its game package declares the config file it takes backends in. */
    public static boolean isProxy(@Nullable Integer instanceId) {
        if (instanceId == null) {
            return false;
        }
        Row app = Models.get(InstanceModel.class).findById(instanceId);
        GamePackage declared = app == null ? null : GamePackages.of(app);
        return declared != null && declared.proxy() != null;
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
     *
     * @param withdrawn the hostnames of the proxy's file this write stops declaring a forced host for
     */
    private static void materializeMapping(@NonNull Row mapping, @NonNull Set<String> withdrawn) {
        int proxyId = mapping.get(GameDomainModel.PROXY_INSTANCE_ID);
        int backendId = mapping.get(GameDomainModel.BACKEND_INSTANCE_ID);
        if (!GameProxyBackends.ensureFor(proxyId, backendId)) {
            // The file is judged before the link: a refused write leaves the daemon as it was.
            ProxyWrite write = writeProxyConfig(proxyId, withdrawn, backendId, null);
            ensureLink(proxyId, backendId);
            if (write != null) {
                write.push(false);
            }
            syncBackendSecret(proxyId, backendId);
        } else if (!withdrawn.isEmpty()) {
            // The new backend's save wrote the file before this write's old hostname could leave it.
            materializeProxyConfig(proxyId, false, withdrawn);
        }
        reconcileDns(mapping);
    }

    /**
     * A backend of the proxy was made or changed: the proxy's file is written and judged against the file the proxy
     * holds first, so a refusal changes nothing outside the database (found 2026-11-30: a refused write had already
     * made the link network and attached the running proxy); then its link, the push and the secret hand-off.
     *
     * @param placed the backend placed at a position of the whole try line by this change, null for none
     */
    static void backendChanged(int proxyId, int backendId, boolean tolerateDaemonFailure,
                               ProxyConfigFile.@Nullable Placed placed) {
        ProxyWrite write = writeProxyConfig(proxyId, Set.of(), backendId, placed);
        ensureLink(proxyId, backendId);
        if (write != null) {
            write.push(tolerateDaemonFailure);
        }
        syncBackendSecret(proxyId, backendId);
    }

    /** A backend left the proxy: the proxy's file without it, and its link down. */
    static void backendRemoved(int proxyId, int backendId, boolean tolerateDaemonFailure) {
        try {
            materializeProxyConfig(proxyId, tolerateDaemonFailure, Set.of());
        } catch (Violations refused) {
            if (!tolerateDaemonFailure) {
                throw refused;
            }
            Blast.log("GAME: proxy", proxyId, "config re-render after backend removal failed:",
                refused.getMessage());
        }
        maybeRemoveLink(proxyId, backendId);
    }

    /** System-path delete: generated DNS rows, the row, the proxy re-render without its forced host. */
    private static void deleteMapping(@NonNull Row mapping, boolean tolerateDaemonFailure) {
        Integer mappingId = mapping.get(GameDomainModel.ID);
        int proxyId = mapping.get(GameDomainModel.PROXY_INSTANCE_ID);
        String hostname = hostnameOf(mapping);
        if (mappingId != null) {
            removeDnsFor(mappingId);
        }
        Models.get(GameDomainModel.class).delete(mapping);
        try {
            materializeProxyConfig(proxyId, tolerateDaemonFailure, hostname == null ? Set.of() : Set.of(hostname));
        } catch (Violations refused) {
            if (!tolerateDaemonFailure) {
                throw refused;
            }
            Blast.log("GAME: proxy", proxyId, "config re-render after mapping delete"
                + " failed:", refused.getMessage());
        }
    }

    /**
     * Write the proxy's backends (its try list among them) and its addresses' forced hosts into its own config file,
     * adopting the file in its volume into a config-file row the first time, and push it into a present container.
     * The last backend gone, Hohenheim's entries leave and the operator's file stays.
     *
     * @param withdrawn the hostnames this write stops declaring a forced host for, whose entries leave the file
     * @throws Violations naming a proxy whose package declares no file, the volume it lacks, or a file not there
     */
    static void materializeProxyConfig(int proxyId, boolean tolerateDaemonFailure, @NonNull Set<String> withdrawn) {
        ProxyWrite write = writeProxyConfig(proxyId, withdrawn, null, null);
        if (write != null) {
            write.push(tolerateDaemonFailure);
        }
    }

    /**
     * One write of a proxy's file, stored and judged against the file the proxy holds, its push still to come.
     *
     * @param withdrawing whether Hohenheim's copy was made from the file the proxy holds now
     */
    private record ProxyWrite(int proxyId, @NonNull ProxyPlace place, boolean withdrawing) {

        /** Pushes the file into a present container and asks a running proxy to read it again. */
        void push(boolean tolerateDaemonFailure) {
            pushFiles(this.proxyId, this.place, tolerateDaemonFailure, this.withdrawing);
        }
    }

    /**
     * The database half of {@link #materializeProxyConfig}: the proxy's config-file row written, then judged as its
     * push will carry it into the file the proxy holds, so a name or host that is the operator's there is refused
     * before any daemon is touched; the try line as written is told.
     *
     * @param writing the app whose backend this write is for, null for none: a clash with its own name is the
     *                caller's to rename, one with another backend's names that backend
     * @return the write to push, null when there is nothing to push (no file and nothing of Hohenheim's to write)
     */
    private static @Nullable ProxyWrite writeProxyConfig(int proxyId, @NonNull Set<String> withdrawn,
                                                         @Nullable Integer writing,
                                                         ProxyConfigFile.@Nullable Placed placed) {
        ProxyParts parts = partsOf(proxyId);
        ProxyPlace place = placeOf(proxyId, !parts.isEmpty());
        if (place == null) {
            return null;
        }
        Model files = Models.get(InstanceFileModel.class);
        // The file as the proxy holds it, when it can be read now, is what the write splices: every byte but
        // Hohenheim's is his there (one content, the file in the volume; brief F13), and the forced hosts Hohenheim
        // withdrew while the file could not take them leave with this write's own withdrawals.
        String held = volumeText(proxyId, place.path());
        try {
            Row existing = proxyFile(proxyId, place);
            if (existing != null && SOURCE.equals(existing.get(InstanceFileModel.GENERATED_BY))) {
                existing = adopt(existing, place, proxyId);
            }
            if (existing == null) {
                if (parts.isEmpty()) {
                    return null;
                }
                adoptFromVolume(proxyId, place, parts, withdrawn, writing, placed);
            } else {
                Set<String> withdrawing = withdrawn;
                if (held != null) {
                    try {
                        withdrawing = new LinkedHashSet<>(withdrawn);
                        withdrawing.addAll(place.config().unstagedIn(held, parts.declared()));
                    } catch (TomlTables.FormatException unreadable) {
                        throw unreadable(place, unreadable, null);
                    }
                }
                String spliced = spliced(place, parts, held != null ? held : contentOf(existing), withdrawing,
                    writing, null, placed);
                if (existing.setIfChanged(InstanceFileModel.CONTENT, spliced)) {
                    Row changed = existing;
                    OwnedFileParts.byHohenheim(() -> files.save(changed));
                }
            }
        } catch (Violations refused) {
            throw refused;
        } catch (FileFormat.Taken taken) {
            throw taken(place, taken.key(), writing, null);
        } catch (Exception e) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("game_materialize_failed")
                .withArg("reason", HohenheimViolations.reasonOf(e)));
        }
        Row stored = proxyFile(proxyId, place);
        String written = stored == null ? null : contentOf(stored);
        if (written != null && held != null) {
            try {
                // As the push will carry it: Hohenheim's entries into the file the proxy holds.
                written = place.config().carry(written, held, true, parts.declared());
            } catch (TomlTables.FormatException unreadable) {
                throw unreadable(place, unreadable, null);
            } catch (FileFormat.Taken taken) {
                throw taken(place, taken.key(), writing, null);
            }
        }
        if (written != null && !parts.backends().isEmpty()) {
            tellTryLine(place, written);
        }
        return new ProxyWrite(proxyId, place, held != null);
    }

    /** Tells the write's caller the try line of the file as written: where its tried backends stand among his. */
    private static void tellTryLine(@NonNull ProxyPlace place, @NonNull String written) {
        List<String> tried = List.of();
        try {
            for (TomlTables.Entry entry : TomlTables.entries(written, place.config().serversTable())) {
                if (entry.key().equals(place.config().tryKey()) && entry.strings() != null) {
                    tried = entry.strings();
                }
            }
        } catch (TomlTables.FormatException unreadable) {
            return;
        }
        tell(HohenheimMicrocopy.GAME_PROXY_BACKEND.of("told_try_line").withArg("proxy", place.name())
            .withArg("line", place.config().tryKey() + " = " + TomlTables.stringArray(tried)));
    }

    /**
     * The refusal of a write whose name or hostname is the operator's own entry in the proxy's file: when another
     * backend of Hohenheim's on this proxy carries that name (one made before the operator's file came back), that
     * backend is named by its code, to be renamed; otherwise the caller picks another name.
     *
     * @param writing the app whose backend this write is for, null for none
     * @param field   the input a refusal is anchored on, or null for a refusal of the whole write
     */
    private static @NonNull Violations taken(@NonNull ProxyPlace place, @NonNull String key,
                                             @Nullable Integer writing, @Nullable String field) {
        Microcopy words = takenWords(place, key, writing);
        return field == null ? Violations.ofForm(words) : Violations.ofField(field, null, words);
    }

    /**
     * @return the words of a write of the proxy's file meeting its owner's entry under {@code key}, as {@link #taken}
     *         says them; null for an app that is no proxy
     */
    static @Nullable Microcopy takenWords(int proxyId, @NonNull String key) {
        ProxyPlace place = placeOf(proxyId, false);
        return place == null ? null : takenWords(place, key, null);
    }

    private static @NonNull Microcopy takenWords(@NonNull ProxyPlace place, @NonNull String key,
                                                 @Nullable Integer writing) {
        Row holder = Models.get(GameProxyBackendModel.class).find()
            .where(GameProxyBackendModel.PROXY_INSTANCE_ID.eq(place.proxyId()))
            .and(GameProxyBackendModel.NAME.eq(key)).first();
        String code = holder == null || Objects.equals(holder.get(GameProxyBackendModel.BACKEND_INSTANCE_ID), writing)
            ? null : RecordCodes.codeUnjudged(GameProxyBackendModel.MODEL_ID,
                String.valueOf((Object) holder.get(GameProxyBackendModel.ID)));
        return (code == null ? HohenheimMicrocopy.VIOLATIONS.of("game_proxy_entry_taken")
            : HohenheimMicrocopy.VIOLATIONS.of("game_proxy_entry_also_ours").withArg("code", code))
            .withArg("key", key).withArg("proxy", place.name()).withArg("path", place.path());
    }

    /**
     * Where one proxy keeps the file it takes backends in.
     *
     * @param proxyId the proxy app's id
     * @param config  what its package declares of the file
     * @param path   the file's container path, in the app's volume
     * @param name   the proxy app's name
     */
    record ProxyPlace(int proxyId, @NonNull ProxyConfigFile config, @NonNull String path, @NonNull String name) {
    }

    /**
     * @param refuse whether an app that is no proxy, or lacks the volume its package names, is refused instead of
     *               answered with null
     * @return where the proxy's file is; null for an app whose package declares none or, not refusing, whose volume
     *         is not declared
     * @throws Violations {@code game_proxy_not_proxy} or {@code game_proxy_volume_missing} when refusing
     */
    static @Nullable ProxyPlace placeOf(int proxyId, boolean refuse) {
        // Trashed included: destroy re-renders a dying proxy's file while it deletes the proxy's mappings.
        Row proxy = StoredRows.byId(Models.get(InstanceModel.class), proxyId);
        GamePackage declared = proxy == null ? null : GamePackages.of(proxy);
        ProxyConfigFile config = declared == null ? null : declared.proxy();
        String name = proxy == null ? String.valueOf(proxyId) : String.valueOf((Object) proxy.get(InstanceModel.NAME));
        if (config == null) {
            if (refuse) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("game_proxy_not_proxy")
                    .withArg("proxy", name));
            }
            return null;
        }
        String root = OwnedFileParts.volumeRoot(proxy, config.volume());
        if (root == null) {
            if (refuse) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("game_proxy_volume_missing")
                    .withArg("proxy", name).withArg("volume", config.volume()).withArg("file", config.file()));
            }
            return null;
        }
        return new ProxyPlace(proxyId, config, config.pathUnder(root), name);
    }

    /** @return the container path of the proxy's file, null for an app that is no proxy or lacks its volume */
    static @Nullable String proxyFilePath(int proxyId) {
        ProxyPlace place = placeOf(proxyId, false);
        return place == null ? null : place.path();
    }

    /**
     * One read of the proxy's file as it holds it now, for a read of ONE backend: whether its owner's own entries name
     * that backend's name too, the clash every write to that proxy is refused for ({@link #taken}).
     *
     * @return the words saying so, null when the file holds no such entry or cannot be read now
     */
    static @Nullable Microcopy ownersEntry(int proxyId, @NonNull String name) {
        ProxyPlace place = placeOf(proxyId, false);
        if (place == null) {
            return null;
        }
        String held = volumeText(proxyId, place.path());
        if (held == null) {
            return null;
        }
        try {
            if (!place.config().holdsOwnersEntry(held, name)) {
                return null;
            }
        } catch (TomlTables.FormatException unreadable) {
            return null;
        }
        return HohenheimMicrocopy.GAME_PROXY_BACKEND.of("read_owners_entry").withArg("path", place.path())
            .withArg("name", name).withArg("proxy", place.name());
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

        /** @return the hostnames the proxy's addresses declare a forced host for: Hohenheim's, and only those */
        @NonNull Set<String> declared() {
            Set<String> declared = new LinkedHashSet<>();
            this.forcedHosts.forEach(host -> declared.add(host.hostname()));
            return declared;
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
     * @return the hostnames the proxy's game addresses declare a forced host for in its file: the forced hosts that
     *         are Hohenheim's, every other one being its operator's
     */
    static @NonNull Set<String> declaredHostnames(int proxyId) {
        return partsOf(proxyId).declared();
    }

    /** @return those of the hostnames an address of this install holds (a site domain), in one query */
    static @NonNull Set<String> recordedHostnames(@NonNull Set<String> hostnames) {
        Set<String> recorded = new LinkedHashSet<>();
        for (Row domain : Models.get(SiteDomainModel.class).find().where(SiteDomainModel.HOSTNAME.in(hostnames))
                .all()) {
            recorded.add(domain.get(SiteDomainModel.HOSTNAME));
        }
        return recorded;
    }

    /**
     * @param withdrawn the hostnames this write stops declaring a forced host for
     * @param writing   the app whose backend this write is for, null for none ({@link #taken})
     * @param field     the input a refusal is anchored on, or null for a refusal of the whole write
     * @param placed    the backend this write places at a position of the whole try line, null for none
     * @return the document with Hohenheim's entries written; each forced host of the operator's that went with its
     *         backend, or lost a gone backend's name, is told to the write's caller
     * @throws Violations {@code game_file_unreadable} naming the line Hohenheim cannot read past,
     *                    {@code game_proxy_entry_taken} naming the operator's entry a name or hostname would replace
     */
    private static @NonNull String spliced(@NonNull ProxyPlace place, @NonNull ProxyParts parts,
                                           @NonNull String document, @NonNull Set<String> withdrawn,
                                           @Nullable Integer writing, @Nullable String field,
                                           ProxyConfigFile.@Nullable Placed placed) {
        ProxyConfigFile.Written written;
        try {
            written = place.config().withBackends(document, parts.backends(), parts.forcedHosts(), withdrawn, placed);
        } catch (TomlTables.FormatException unreadable) {
            throw unreadable(place, unreadable, field);
        } catch (FileFormat.Taken taken) {
            throw taken(place, taken.key(), writing, field);
        }
        for (String host : written.droppedHosts()) {
            tell(HohenheimMicrocopy.GAME_PROXY_BACKEND.of("told_forced_host_dropped").withArg("host", host)
                .withArg("proxy", place.name()).withArg("path", place.path()));
        }
        for (String host : written.trimmedHosts()) {
            tell(HohenheimMicrocopy.GAME_PROXY_BACKEND.of("told_forced_host_trimmed").withArg("host", host)
                .withArg("proxy", place.name()).withArg("path", place.path()));
        }
        return written.document();
    }

    /**
     * The proxy's file as it is now (the one in its volume, else Hohenheim's copy): what a change of one backend asks
     * about before it is written.
     *
     * @return the document and its place, null for an app that is no proxy, lacks its volume or has no file yet
     */
    static @Nullable ProxyFileNow fileNow(int proxyId) {
        ProxyPlace place = placeOf(proxyId, false);
        if (place == null) {
            return null;
        }
        String held = volumeText(proxyId, place.path());
        Row row = held == null ? proxyFile(proxyId, place) : null;
        String document = held != null ? held : row == null ? null : contentOf(row);
        return document == null ? null : new ProxyFileNow(place, document);
    }

    /** One proxy's file as it is now, and where it is. */
    record ProxyFileNow(@NonNull ProxyPlace place, @NonNull String document) {

        /**
         * @return the operator's forced hosts naming nothing but the backend {@code name}
         * @throws Violations {@code game_file_unreadable} naming the line Hohenheim cannot read past
         */
        @NonNull List<String> hostsOnlyTo(@NonNull String name) {
            Set<String> declared = partsOf(this.place.proxyId()).declared();
            try {
                return this.place.config().hostsOnlyTo(this.document, name, declared);
            } catch (TomlTables.FormatException unreadable) {
                throw unreadable(this.place, unreadable, null);
            }
        }

        /** @return the try line the file holds, empty when it holds none or cannot be read */
        @NonNull List<String> tryLine() {
            try {
                for (TomlTables.Entry entry : TomlTables.entries(this.document, this.place.config().serversTable())) {
                    if (entry.key().equals(this.place.config().tryKey()) && entry.strings() != null) {
                        return entry.strings();
                    }
                }
            } catch (TomlTables.FormatException unreadable) {
                return List.of();
            }
            return List.of();
        }
    }

    private static @NonNull Violations unreadable(@NonNull ProxyPlace place,
                                                  TomlTables.@NonNull FormatException unreadable,
                                                  @Nullable String field) {
        var words = HohenheimMicrocopy.VIOLATIONS.of("game_file_unreadable")
            .withArg("path", place.path())
            .withArg("line", unreadable.line())
            .withArg("column", unreadable.column());
        return field == null ? Violations.ofForm(words) : Violations.ofField(field, null, words);
    }

    private static @Nullable Row proxyFile(int proxyId, @NonNull ProxyPlace place) {
        return fileAt(proxyId, place.path());
    }

    private static @Nullable Row fileAt(int instanceId, @NonNull String path) {
        return Models.get(InstanceFileModel.class).findAt(instanceId, path);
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
                .where(InstanceFileModel.GENERATED_BY.eq(SOURCE)).all()) {
            Integer proxyId = file.get(InstanceFileModel.INSTANCE_ID);
            ProxyPlace place = proxyId == null ? null : placeOf(proxyId, false);
            if (place != null && place.path().equals(file.get(InstanceFileModel.CONTAINER_PATH))) {
                adopt(file, place, proxyId);
            }
        }
    }

    /**
     * Replace a wholly generated proxy file with the operator's: its own lines with the current routes.
     *
     * AIDEV-NOTE: an attributed row's columns can be neither cleared nor edited outside its scope
     * (GeneratedRows.installGuards), so the old row is swept and a new one made. Nothing is lost: an earlier version
     * wrote every line of it, and the operator's row keeps them all, its tables written again. The proxy's history
     * shows the file removed and added.
     *
     * @return the new row
     */
    private static @NonNull Row adopt(@NonNull Row generated, @NonNull ProxyPlace place, int proxyId) {
        Model files = Models.get(InstanceFileModel.class);
        String own;
        try {
            // Every entry of its tables was Hohenheim's: the splice below writes them again from the records.
            own = place.config().withoutEntries(contentOf(generated));
        } catch (TomlTables.FormatException unreadable) {
            throw unreadable(place, unreadable, null);
        }
        GeneratedRows.sweeping(() -> files.delete(generated));
        Row adopted = files.createEmptyRow();
        adopted.set(InstanceFileModel.INSTANCE_ID, proxyId);
        adopted.set(InstanceFileModel.CONTAINER_PATH, place.path());
        String mode = generated.get(InstanceFileModel.MODE);
        adopted.set(InstanceFileModel.MODE, mode == null || mode.isBlank() ? "0644" : mode);
        adopted.set(InstanceFileModel.CONTENT, spliced(place, partsOf(proxyId), own, Set.of(), null, null, null));
        OwnedFileParts.byHohenheim(() -> files.save(adopted));
        return adopted;
    }

    /**
     * The proxy's own file, read from its volume, becomes its config-file row with Hohenheim's tables written into it,
     * every other byte as the proxy had it; the row is Hohenheim's copy, whose entries every staging carries into the
     * file the volume holds.
     *
     * @throws Violations {@code game_proxy_file_missing} when the volume holds no such file; the file manager's
     *         refusal when it cannot be read now
     */
    private static void adoptFromVolume(int proxyId, @NonNull ProxyPlace place, @NonNull ProxyParts parts,
                                        @NonNull Set<String> withdrawn, @Nullable Integer writing,
                                        ProxyConfigFile.@Nullable Placed placed) {
        InstanceFiles volume = new InstanceFiles();
        FileRoot root = FileRoot.app(proxyId);
        InstanceFiles.Entry found = volume.stat(root, place.path());
        if (found == null || !"FILE".equals(found.kind())) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("game_proxy_file_missing")
                .withArg("proxy", place.name()).withArg("path", place.path()));
        }
        String real = volume.readText(root, place.path());
        Model files = Models.get(InstanceFileModel.class);
        Row adopted = files.createEmptyRow();
        adopted.set(InstanceFileModel.INSTANCE_ID, proxyId);
        adopted.set(InstanceFileModel.CONTAINER_PATH, place.path());
        adopted.set(InstanceFileModel.MODE, found.mode().matches("0?[0-7]{3}") ? found.mode() : "0644");
        adopted.set(InstanceFileModel.CONTENT, spliced(place, parts, real, withdrawn, writing, null, placed));
        OwnedFileParts.byHohenheim(() -> files.save(adopted));
    }

    /**
     * Push the proxy's config files into its container when one is present, and ask a running proxy to read them
     * again when its package declares how; what happened is told to the write's caller ({@link #tell}).
     * ABSENT defers to deploy; UNREACHABLE defers loudly (deploy re-stages unconditionally).
     *
     * @param withdrawing whether Hohenheim's copy was made from the file the proxy holds now, so the push withdraws
     *                    what the write withdrew ({@link ProxyConfigFile#carry})
     */
    private static void pushFiles(int proxyId, @NonNull ProxyPlace place, boolean tolerateDaemonFailure,
                                  boolean withdrawing) {
        ContainerState state = restage(proxyId, tolerateDaemonFailure, withdrawing);
        if (state == null) {
            tell(HohenheimMicrocopy.GAME_PROXY_BACKEND.of("told_written_later").withArg("proxy", place.name())
                .withArg("path", place.path()));
            return;
        }
        readAgain(proxyId, place, state);
    }

    /**
     * An owner's own write of a proxy's file landed in its volume (file_write, the Files tab, SFTP, config_file_set):
     * the running proxy is asked to read it again by its package's reload, as a write of its backends asks it, or the
     * caller is told in words when it reads the file only when it starts (rehearsal R5's P5: the owner's motd showed
     * only after a restart, and no answer said so). Any other file is left alone; for a proxy whose daemon cannot be
     * asked now nothing is said here (its caller says the plain write), and the write that landed is never failed.
     *
     * @return whether the caller was told of the write here: false for any other file, or a proxy not asked now
     */
    public static boolean ownersFileWritten(int appId, @NonNull String path) {
        try {
            ProxyPlace place = placeOf(appId, false);
            if (place == null || !place.path().equals(path.replaceAll("/+", "/"))) {
                return false;
            }
            ContainerState state = new InstanceService().resolve(appId).liveStatus().state();
            if (state == ContainerState.UNREACHABLE) {
                Blast.log("GAME: the daemon of proxy", appId, "did not answer after its owner's write of", path);
                return false;
            }
            readAgain(appId, place, state);
            return true;
        } catch (RuntimeException unasked) {
            Blast.log("GAME: after its owner's write of", path, "proxy", appId, "could not be asked:",
                unasked.getMessage());
            return false;
        }
    }

    /**
     * The proxy's file is in place in its container in {@code state}: a running proxy is asked to read it again when
     * its package declares how, and what happened is told to the write's caller.
     */
    private static void readAgain(int proxyId, @NonNull ProxyPlace place, @NonNull ContainerState state) {
        String reload = place.config().reload();
        // The container's own state, never whether a console is open now: none is while nobody watches it.
        if (state != ContainerState.RUNNING) {
            tell(HohenheimMicrocopy.GAME_PROXY_BACKEND.of("told_written_at_start").withArg("proxy", place.name())
                .withArg("path", place.path()));
            return;
        }
        if (reload == null) {
            tell(HohenheimMicrocopy.GAME_PROXY_BACKEND.of("told_written_no_reload").withArg("proxy", place.name())
                .withArg("path", place.path()));
            return;
        }
        try {
            InstanceConsoles.sendCommand(proxyId, reload);
            tell(HohenheimMicrocopy.GAME_PROXY_BACKEND.of("told_written_reloaded").withArg("proxy", place.name())
                .withArg("path", place.path()).withArg("command", reload));
        } catch (RuntimeException e) {
            // The file is in place; a failed reload only delays pickup to the next start.
            Blast.log("GAME: reload of proxy", proxyId, "failed:", e.getMessage());
            tell(HohenheimMicrocopy.GAME_PROXY_BACKEND.of("told_written_reload_failed")
                .withArg("proxy", place.name()).withArg("path", place.path()).withArg("command", reload)
                .withArg("reason", HohenheimViolations.reasonOf(e)));
        }
    }

    /**
     * Re-stage an app's config files into its present container.
     *
     * @return the container's state when it took them now; null when it gets them at its next deploy
     */
    private static @Nullable ContainerState restage(int instanceId, boolean tolerateDaemonFailure,
                                                    boolean withdrawing) {
        InstanceService service = new InstanceService();
        try {
            ContainerState state = service.resolve(instanceId).liveStatus().state();
            if (state == ContainerState.ABSENT || state == ContainerState.UNREACHABLE) {
                // Deploy stages every config file again, so nothing is lost; an unreachable daemon says so in the log.
                if (state == ContainerState.UNREACHABLE) {
                    Blast.log("GAME: daemon unreachable; config files of", instanceId, "land at the next deploy");
                }
                return null;
            }
            service.restageConfigFiles(instanceId, withdrawing);
            return state;
        } catch (IOException | RuntimeException e) {
            if (!tolerateDaemonFailure) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("game_push_failed")
                    .withArg("reason", HohenheimViolations.reasonOf(e)));
            }
            Blast.log("GAME: could not push config files into instance", instanceId,
                "-- they will land at the next deploy:", e.getMessage());
            return null;
        }
    }

    /**
     * Hand the proxy's forwarding secret, the one its own file names, to the backend as an ENCRYPTED variable: the
     * variable the backend's game package names for how it runs now, which its template's file or environment reads.
     * A backend whose package declares no way gets nothing, and its caller is told what its server must add; a proxy
     * whose file names no secret, or names one that is not there, hands nothing and says so.
     */
    static void syncBackendSecret(int proxyId, int backendId) {
        ProxyPlace place = placeOf(proxyId, false);
        Row file = place == null ? null : proxyFile(proxyId, place);
        if (place == null || file == null) {
            return;
        }
        Row backend = Models.get(InstanceModel.class).findById(backendId);
        if (backend == null) {
            return;
        }
        String backendName = String.valueOf((Object) backend.get(InstanceModel.NAME));
        String onProxy = Models.get(GameProxyBackendModel.class).findByProxyId(proxyId).stream()
            .filter(row -> Integer.valueOf(backendId).equals(row.get(GameProxyBackendModel.BACKEND_INSTANCE_ID)))
            .map(row -> String.valueOf((Object) row.get(GameProxyBackendModel.NAME))).findFirst().orElse(backendName);
        String secretPath;
        try {
            // The key as the proxy reads it now: its file in the volume, else Hohenheim's copy of it.
            String held = volumeText(proxyId, place.path());
            secretPath = place.config().secretPathIn(held != null ? held : contentOf(file), place.path());
        } catch (TomlTables.FormatException spelled) {
            throw unreadable(place, spelled, null);
        }
        if (secretPath == null) {
            // A package naming no secret key hands no secret: nothing to tell. One naming a key the file lacks says so.
            if (place.config().secretKey() != null) {
                tell(HohenheimMicrocopy.GAME_PROXY_BACKEND.of("told_secret_unnamed").withArg("proxy", place.name())
                    .withArg("path", place.path()).withArg("key", place.config().secretKey()));
            }
            return;
        }
        String secret = secretIn(proxyId, secretPath);
        if (secret == null || secret.isBlank()) {
            tell(HohenheimMicrocopy.GAME_PROXY_BACKEND.of("told_secret_missing").withArg("proxy", place.name())
                .withArg("path", place.path()).withArg("file", secretPath));
            return;
        }
        InstanceVariables variables = new InstanceVariables();
        GamePackage declared = GamePackages.of(backend);
        GamePackage.SecretWay way = declared == null ? null : declared.secretWayFor(environmentOf(backend));
        if (way == null) {
            tell(HohenheimMicrocopy.GAME_PROXY_BACKEND.of("told_secret_no_way").withArg("backend", backendName)
                .withArg("name", onProxy).withArg("proxy", place.name()).withArg("file", secretPath));
            return;
        }
        tell(HohenheimMicrocopy.GAME_PROXY_BACKEND.of("told_secret_handed").withArg("backend", backendName)
            .withArg("name", onProxy).withArg("proxy", place.name()).withArg("file", secretPath)
            .withArg("variable", way.variable()).withArg("way", way.label()));
        if (secret.equals(variables.valuesFor(backendId).get(way.variable()))) {
            return;
        }
        Model model = Models.get(InstanceVariableModel.class);
        Row existing = model.find()
            .where(InstanceVariableModel.INSTANCE_ID.eq(backendId))
            .and(InstanceVariableModel.KEY.eq(way.variable()))
            .first();
        Row row = existing != null ? existing : model.createEmptyRow();
        if (existing == null) {
            row.set(InstanceVariableModel.INSTANCE_ID, backendId);
            row.set(InstanceVariableModel.KEY, way.variable());
        }
        row.set(InstanceVariableModel.KIND, InstanceVariableModel.KIND_SECRET);
        row.set(InstanceVariableModel.PLAIN_VALUE, null);
        row.set(InstanceVariableModel.SECRET_VALUE, secret);
        model.save(row);
        InstanceVariables.recordSet(backendId, way.variable());
        restage(backendId, true, false);
    }

    /**
     * @return the proxy's secret file as the proxy reads it: the file in its volume, else its config-file row rendered
     *         with its variables (staged at the next deploy); null when neither is there
     */
    private static @Nullable String secretIn(int proxyId, @NonNull String path) {
        String held = volumeText(proxyId, path);
        if (held != null) {
            return held.strip();
        }
        Row row = fileAt(proxyId, path);
        if (row == null) {
            return null;
        }
        String rendered = InstanceVariables.substitute(contentOf(row), new InstanceVariables().valuesFor(proxyId));
        return rendered.contains("{{") ? null : rendered.strip();
    }

    /** @return the text of the file at the path of the app's volume, null when none is there or it cannot be read now */
    private static @Nullable String volumeText(int appId, @NonNull String path) {
        try {
            InstanceFiles volume = new InstanceFiles();
            FileRoot root = FileRoot.app(appId);
            InstanceFiles.Entry found = volume.stat(root, path);
            return found == null || !"FILE".equals(found.kind()) ? null : volume.readText(root, path);
        } catch (RuntimeException unreachable) {
            Blast.log("GAME: the file", path, "of app", appId, "could not be read:", unreachable.getMessage());
            return null;
        }
    }

    /** @return the environment the app starts with: its settings' environment under its variables */
    private static @NonNull Map<String, String> environmentOf(@NonNull Row app) {
        return new InstanceVariables().startEnvironment(app);
    }

    /**
     * Tells the running call's caller what a write of a proxy's backend did beside it: where the proxy's file was
     * written, when the proxy reads it, and how the backend takes the forwarding secret ({@link OperationTold}).
     */
    private static void tell(@NonNull Microcopy words) {
        OperationTold.tell(words);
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
        return heldProxyPort(proxyId, claim -> true);
    }

    /**
     * The proxy's PUBLIC host port -- a held whole-host claim -- or null. THE gate DNS
     * generation rides: a loopback claim never produces DNS rows, because nothing
     * outside this host could connect to what they would point at.
     */
    static @Nullable Integer publicProxyPort(int proxyId) {
        return heldProxyPort(proxyId, claim -> "".equals(claim.get(PortAllocationModel.HOST_IP)));
    }

    /** @return the port of the proxy's first held (not releasing) ledger claim that {@code which} takes, or null */
    private static @Nullable Integer heldProxyPort(int proxyId, @NonNull Predicate<Row> which) {
        for (Row claim : PortLedger.claimsOf(InstanceModel.MODEL_ID, proxyId)) {
            if (!PortLedger.isReleasing(claim) && which.test(claim)) {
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
