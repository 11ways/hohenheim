package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.app.PutOnlineReach;
import be.elevenways.hohenheim.model.AccessListModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.model.SiteAuthProviderModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.api.ApiConduits;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cluster.MasterReach;
import be.elevenways.hohenheim.server.cms.KindSettingsWrites.Kind;
import be.elevenways.hohenheim.server.mcp.ToolArgumentWord;
import be.elevenways.hohenheim.server.project.ProjectMoves;
import be.elevenways.hohenheim.server.upstream.kinds.AddressUpstreamKind;
import be.elevenways.hohenheim.server.upstream.kinds.DevNamespaceUpstreamKind;
import be.elevenways.hohenheim.server.upstream.kinds.InstanceUpstreamKind;
import be.elevenways.hohenheim.server.upstream.kinds.RedirectUpstreamKind;
import be.elevenways.hohenheim.server.upstream.kinds.SiteManagerSettings;
import be.elevenways.hohenheim.server.upstream.kinds.StaticUpstreamKind;
import be.elevenways.hohenheim.server.upstream.kinds.StreamUpstreamKind;
import be.elevenways.hohenheim.server.upstream.kinds.TlsPassthroughUpstreamKind;
import be.elevenways.hohenheim.site.SiteOperations;
import be.elevenways.hohenheim.upstream.UpstreamKindInfo;
import be.elevenways.hohenheim.upstream.UpstreamKinds;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.server.page.ResourceWrites;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationForms;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.peer.SpokenForPrincipal;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationTold;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * A site of one kind created or changed by its settings as an assistant names them, a {@link KindSettingsWrites}
 * family run through the site panel resource's own create and save, so its gates, the route claims and the enable
 * invariant decide as they do for the panel's form.
 *
 * AIDEV-NOTE: someone who is no administrator changes only the name, the switch, the description and the settings
 * the kind gives the site's manager (SiteManagerSettings), through the delegated save the /manage form posts. The
 * panel's create and save decide who may (SiteOperationHandlers), so both operations are open.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class SiteKindWrites {

    /** The argument naming the app a site of the app kind serves. */
    public static final String APP = "app";

    /** The argument naming the access list every request of the site must pass. */
    public static final String ACCESS_LIST = "access_list";

    /** The argument naming the sign-in provider every visitor of the site must pass. */
    public static final String SIGN_IN_PROVIDER = "sign_in_provider";

    /**
     * The argument naming the server a new site is made on, by the code of a host of it (SR1), as every creating tool
     * names its server: a host of a server this one manages carries the create there (McpCarriedCalls, the road an
     * app's create takes); here only the host Hohenheim itself runs on names this server. Never stored: a site has no
     * host.
     */
    public static final String SERVER = ToolArgumentWord.SERVER.word();

    /**
     * The records a site links to, each by the argument naming it and the site's own column it is written into: its app
     * where its kind serves one, its access list and its sign-in provider where its kind reads HTTP (a passthrough site
     * never sees a request; a stream relays bytes, so it takes an access list of networks but no sign-in).
     */
    private static final KindSettingsWrites.Links LINKS = KindSettingsWrites.links(
        KindSettingsWrites.link(APP, HohenheimMicrocopy.HELP.of("site_app"), InstanceModel.MODEL_ID,
            SiteModel.INSTANCE_ID).onlyFor(InstanceUpstreamKind.ID::equals),
        KindSettingsWrites.link(ACCESS_LIST, HohenheimMicrocopy.HELP.of("site_access_list"), AccessListModel.MODEL_ID,
            SiteModel.ACCESS_LIST_ID).onlyFor(kind -> !TlsPassthroughUpstreamKind.ID.equals(kind)),
        KindSettingsWrites.link(SIGN_IN_PROVIDER, HohenheimMicrocopy.HELP.of("site_sign_in_provider"),
            SiteAuthProviderModel.MODEL_ID, SiteModel.AUTH_PROVIDER_ID)
            .onlyFor(kind -> !TlsPassthroughUpstreamKind.ID.equals(kind) && !reachedOnItsPorts(kind)));

    /** What the delegated save writes: the name, the switch and the description. */
    private static final Set<String> DELEGATED = Set.of(SiteModel.NAME.getName(), SiteModel.ENABLED.getName(),
        SiteModel.DESCRIPTION.getName());

    /**
     * A create has no subject to key its command by: the request id alone answers the first result. It runs outside a
     * transaction, as an address's create does (AddressWrites), so the panel's create it posts commits on its own and
     * the first address's certificate is ordered (SiteOperationHandlers) before its answer says what HTTPS gives it.
     */
    private static final OperationCommand CREATES = OperationCommand.perVerb().onDatasource("default")
        .execution(CommandExecution.OUTSIDE_TRANSACTION);

    /** The site kinds: a site's name, switch, note and upstream trust besides its kind's settings. */
    private static final KindSettingsWrites.Family SITES = KindSettingsWrites.family("site", SiteModel.MODEL_ID,
            SiteOperations.SITE, SiteModel.ID, SiteModel.UPSTREAM_KIND, SiteModel.SETTINGS)
        .common(List.of(SiteModel.NAME, SiteModel.ENABLED, SiteModel.DESCRIPTION, SiteModel.TRUSTED_UPSTREAM))
        .createEntries(kind -> {
            // A site reached on ports of its own (a stream) has no address, so its create takes none.
            List<FormEntry> entries = new ArrayList<>(reachedOnItsPorts(kind) ? List.of()
                : List.of(Plain.of(SiteWrites.CREATE_HOSTNAME)));
            entries.addAll(LINKS.entries(kind, true));
            entries.add(OperationForms.recordId(SERVER, HohenheimMicrocopy.HELP.of("site_create_server"),
                HostModel.MODEL_ID, false));
            return entries;
        })
        .settings(SiteKindWrites::settings)
        .changeEntries(kind -> {
            // The project an address is put into, or null taken out of (ProjectMoves): no column, so no link.
            List<FormEntry> entries = new ArrayList<>(LINKS.entries(kind, false));
            entries.add(OperationForms.recordId(ProjectMoves.PROJECT, HohenheimMicrocopy.HELP.of("site_project"),
                ProjectModel.MODEL_ID, false));
            return entries;
        })
        .commands(CREATES, CmsCommands.TRANSACTIONAL)
        .writers(SiteKindWrites::created, SiteKindWrites::changed);

    public static final Kind APP_SITE = declare(InstanceUpstreamKind.ID, InstanceUpstreamKind.SETTINGS_SCHEMA, "app",
        APP);
    public static final Kind STATIC_FILES = declare(StaticUpstreamKind.ID, StaticUpstreamKind.SETTINGS_SCHEMA,
        "static_files");
    public static final Kind PROXY = declare(AddressUpstreamKind.ID, AddressUpstreamKind.SETTINGS_SCHEMA, "proxy");
    // The panel lets a redirect be made without its target, which answers 502: the tool asks for it (the spec's rule).
    public static final Kind REDIRECT = declare(RedirectUpstreamKind.ID, RedirectUpstreamKind.SETTINGS_SCHEMA,
        "redirect", RedirectUpstreamKind.TARGET_URL.getInputName());
    // One site forwards every public port of one service, a list of ports (StreamPort); each create names at least one.
    public static final Kind STREAM = declare(StreamUpstreamKind.ID, StreamUpstreamKind.SETTINGS_SCHEMA,
        "stream", StreamUpstreamKind.FORWARD_HOST.getInputName(), StreamUpstreamKind.PORTS.getInputName());
    // TLS passes through untouched to its backend, which presents its own certificate: no access list, no sign-in.
    public static final Kind PASSTHROUGH = declare(TlsPassthroughUpstreamKind.ID,
        TlsPassthroughUpstreamKind.SETTINGS_SCHEMA, "passthrough",
        TlsPassthroughUpstreamKind.FORWARD_HOST.getInputName());
    public static final Kind DEV_NAMESPACE = declare(DevNamespaceUpstreamKind.ID,
        DevNamespaceUpstreamKind.SETTINGS_SCHEMA, "dev_namespace");

    private SiteKindWrites() {
    }

    /** @return every kind's writes, in the order their tools are offered */
    public static @NonNull List<Kind> all() {
        return SITES.kinds();
    }

    /**
     * Declares a site kind's writes: operations {@code create_site_<kind>} and {@code change_site_<kind>} (stored ids,
     * never renamed), and a tool named by the site's assistant noun, {@code address_<kind>_set}, whose former name
     * {@code site_<kind>_set} keeps answering.
     */
    private static @NonNull Kind declare(@NonNull Identifier kind, @NonNull Schema schema, @NonNull String suffix,
                                         @NonNull String @NonNull ... needs) {
        return SITES.kind(kind, schema, "site_" + suffix, suffix,
            HohenheimMicrocopy.HOHENHEIM.of("site_thing_site_" + suffix), needs);
    }

    /** @return whether a site of the kind is reached on public ports of its own, never at an address */
    private static boolean reachedOnItsPorts(@NonNull Identifier kind) {
        UpstreamKindInfo info = UpstreamKinds.registry().get(kind);
        return info != null && info.putOnlineReach() == PutOnlineReach.PORTS;
    }

    /**
     * Creates the site, with its first address when the call gives one, through the panel's own create, and tells
     * what HTTPS gives that address once its order was placed.
     */
    private static @NonNull Integer created(@NonNull Kind kind, OperationInput.@NonNull Values input,
                                            @NonNull AccessContext caller) {
        requireThisServer(input.get(SERVER), caller);
        Map<String, Object> raw = SITES.created(kind, input);
        // A map setting (a stream's ports) is posted as the panel's key/value editor posts it, as the app writes do.
        raw.put(SiteModel.SETTINGS.getName(), KindSettingsWrites.posted(kind.settings(),
            RawValues.map(raw.get(SiteModel.SETTINGS.getName()))));
        Object hostname = input.get(SiteWrites.CREATE_HOSTNAME.getName());
        if (hostname != null) raw.put(SiteWrites.CREATE_HOSTNAME.getName(), hostname);
        for (KindSettingsWrites.Link link : LINKS.takenBy(kind.id())) {
            Object given = input.get(link.argument());
            if (given != null) raw.put(link.column().getName(), String.valueOf(given));
        }
        Panel panel = ApiConduits.adminPanel();
        Object key = KindSettingsWrites.speaking(LINKS.columns(),
            () -> ResourceWrites.create(panel, sites(panel), raw, caller));
        // Made here for a person this server's master speaks for: the answer the master relays names this server.
        if (caller.principal() instanceof SpokenForPrincipal) {
            OperationTold.tell(Microcopy.literal(SERVER + ": " + LinkedServers.ownName()));
        }
        int siteId = Integer.parseInt(String.valueOf(key));
        Row first = Models.get(SiteDomainModel.class).find().where(SiteDomainModel.SITE_ID.eq(siteId)).first();
        if (first != null) {
            AddressWrites.httpsAnswered(first, caller).forEach(OperationTold::tell);
        }
        return siteId;
    }

    /**
     * Refuses a host that is not the machine Hohenheim runs on: a site is served here, by this server's own proxy. A
     * code naming no host was refused before, in the words every unknown record gets.
     *
     * AIDEV-NOTE: on a server a master manages only the master's carried call names a server: the master routed it
     * by the code the whole cluster shares. Named here by anyone else, a code may be the old spelling of a host here
     * that is a host of the master now (codes renumber at a join and old spellings keep naming their things), so the
     * site would be made here while the master was meant. A master that may only look is never meant: no call of it makes
     * anything here. Hosts have no trash: findById reads a live row.
     *
     * @param host the host's id, as the pipeline turned its code into it; null when the call named none
     */
    private static void requireThisServer(@Nullable Object host, @NonNull AccessContext caller) {
        if (host == null) {
            return;
        }
        if (!(caller.principal() instanceof SpokenForPrincipal) && LinkedServers.hasMaster()
                && !MasterReach.onlyLooks()) {
            throw Violations.ofField(SERVER, host, HohenheimMicrocopy.VIOLATIONS.of("site_server_through_master"));
        }
        Integer id = RawValues.parsedInt(String.valueOf(host));
        Row named = id == null ? null : Models.get(HostModel.class).findById(id);
        if (named == null || !HostModel.MODE_LOCAL.equals(named.get(HostModel.MODE))) {
            throw Violations.ofField(SERVER, host, HohenheimMicrocopy.VIOLATIONS.of("site_server_not_here")
                .withArg("host", named == null ? String.valueOf(host) : String.valueOf((Object) named.get(
                    HostModel.NAME))));
        }
    }

    /**
     * Writes what the call sent over the site as it stands ({@link #formChanged}), and puts it into or out of a project
     * when the call names one ({@link ProjectMoves}).
     *
     * @return the names of the settings written, and where the site stands when it was moved
     * @throws Violations for a setting only an administrator changes, on its argument
     */
    private static @NonNull String changed(@NonNull Kind kind, @NonNull Row site, OperationInput.@NonNull Values input,
                                           @NonNull Set<String> given, boolean turned,
                                           @NonNull AccessContext caller) {
        // Its project is its manage grant's, never its form's: judged first, moved once the form's write is done.
        int siteId = Objects.requireNonNull(site.get(SiteModel.ID));
        Runnable move = given.contains(ProjectMoves.PROJECT)
            ? ProjectMoves.judged(caller, SiteModel.MODEL_ID, siteId, input.get(ProjectMoves.PROJECT)) : null;
        Set<String> sent = new LinkedHashSet<>(given);
        sent.remove(ProjectMoves.PROJECT);
        String written = sent.isEmpty() && !turned ? "" : formChanged(kind, site, input, sent, turned, caller);
        if (move == null) return written;
        move.run();
        return (written.isEmpty() ? "" : written + ", ") + ProjectMoves.PROJECT + "\n"
            + caller.text(ProjectMoves.said(SiteModel.MODEL_ID, siteId));
    }

    /**
     * Writes what the call sent of the site's own form: an administrator's through the operator's save (a site turned
     * into this kind keeping the settings this kind declares, its app link cleared when it serves no app), anyone
     * else's through the delegated save, which takes the name, the switch, the description and the settings the kind
     * gives the site's manager.
     */
    private static @NonNull String formChanged(@NonNull Kind kind, @NonNull Row site,
                                               OperationInput.@NonNull Values input, @NonNull Set<String> sent,
                                               boolean turned, @NonNull AccessContext caller) {
        List<String> written = new ArrayList<>(sent);
        if (!HohenheimAccess.isAdmin(caller)) {
            if (turned) throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("tenant_field_frozen"));
            List<Field<?, ?>> managed = new ArrayList<>(SiteManagerSettings.of(kind.schema()));
            managed.retainAll(kind.settings());
            Set<String> delegated = new LinkedHashSet<>(DELEGATED);
            for (Field<?, ?> field : managed) delegated.add(field.getInputName());
            for (String name : sent) {
                if (!delegated.contains(name)) {
                    throw Violations.ofField(name, input.get(name),
                        HohenheimMicrocopy.VIOLATIONS.of("tenant_field_frozen"));
                }
            }
            if (sent.isEmpty()) return "";
            // The delegated save takes its whole form: what the call left out is posted as it is stored (the patch
            // base), the kind is the site's own, and every other setting keeps its stored value there.
            Map<String, Object> raw = new LinkedHashMap<>();
            for (String name : DELEGATED) raw.put(name, input.get(name));
            Map<String, Object> settings = new LinkedHashMap<>();
            for (Field<?, ?> field : managed) {
                // What the call left out stays as stored (its default where none is), so the delegated save posts it
                // back unchanged: a switch left out of a post would otherwise read as off.
                Object kept = RawValues.map(site.get(SiteModel.SETTINGS)).get(field.getName());
                Object value = sent.contains(field.getInputName()) ? input.get(field.getInputName())
                    : kept != null ? kept : field.getDefaultValue();
                if (value != null) settings.put(field.getInputName(), value);
            }
            // Settings go only when the call changes one, so a rename leaves the settings exactly as stored.
            boolean changesSettings = managed.stream().anyMatch(field -> sent.contains(field.getInputName()));
            if (changesSettings) raw.put(SiteModel.SETTINGS.getName(), KindSettingsWrites.posted(managed, settings));
            Panel panel = ApiConduits.managePanel();
            ResourceWrites.update(panel, sites(panel), Objects.requireNonNull(site.get(SiteModel.ID)), site, raw,
                caller);
            return String.join(", ", written);
        }
        // The operator's save takes its whole form: what the call left out is posted as it is stored.
        Map<String, Object> raw = new LinkedHashMap<>();
        for (Field<?, ?> field : SITES.commonFields()) {
            raw.put(field.getInputName(), input.get(field.getInputName()));
        }
        raw.put(SiteModel.UPSTREAM_KIND.getName(), kind.id().toString());
        // A link the kind takes keeps what is stored unless the call sent it; one it does not take is cleared, or the
        // site's rules refuse the save (a site turned from an app keeps no app, a passthrough no access list).
        for (KindSettingsWrites.Link link : LINKS.changeable()) {
            Object value = !link.takenBy(kind.id()) ? null : sent.contains(link.argument())
                ? input.get(link.argument()) : site.get(link.column().getName());
            raw.put(link.column().getName(), idText(value));
        }
        // Only what the call sent changes: a setting it left out stays as stored (absent stays absent, so its kind's
        // default keeps applying), and null clears one by taking its key away. A setting the tool does not offer (an
        // app site's port, which nothing honours) stays as it is stored too, except on a site turned from another kind.
        Map<String, Object> kept = RawValues.map(site.get(SiteModel.SETTINGS));
        Map<String, Object> settings = new LinkedHashMap<>();
        for (Field<?, ?> field : kind.schema().getFields().values()) {
            boolean given = kind.settings().contains(field) && sent.contains(field.getInputName());
            Object value = given ? input.get(field.getInputName())
                : turned && !kind.settings().contains(field) ? null : kept.get(field.getName());
            if (value != null) settings.put(field.getInputName(), value);
        }
        raw.put(SiteModel.SETTINGS.getName(), KindSettingsWrites.posted(kind.schema().getFields().values(), settings));
        if (turned) written.add(0, SiteModel.UPSTREAM_KIND.getName());
        Panel panel = ApiConduits.adminPanel();
        KindSettingsWrites.speaking(LINKS.columns(), () -> ResourceWrites.update(panel, sites(panel),
            Objects.requireNonNull(site.get(SiteModel.ID)), site, raw, caller));
        return String.join(", ", written);
    }

    /**
     * @return the kind's settings an assistant gives by name: all but an app site's port, which the runtime never
     *     honours (InstanceUpstreamKind.PORT: a site serves its app's single publication)
     */
    private static @NonNull List<Field<?, ?>> settings(@NonNull Schema schema) {
        List<Field<?, ?>> settings = new ArrayList<>(schema.getFields().values());
        settings.remove(InstanceUpstreamKind.PORT);
        return settings;
    }

    private static @Nullable String idText(@Nullable Object id) {
        return id == null ? null : String.valueOf(id);
    }

    /** @return the panel's site resource, the one whose form the panel posts */
    private static @NonNull PanelResource<Row> sites(@NonNull Panel panel) {
        return Objects.requireNonNull(CmsSupport.declaredRowEntry(panel, HohenheimSlugs.SITES),
            "the panel declares its sites");
    }
}
