package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.instance.InstanceTemplateOperations;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackupsKind;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackups;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimParams;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.app.PutOnlineGroup;
import be.elevenways.hohenheim.app.PutOnlineReach;
import be.elevenways.hohenheim.instance.InstanceKindInfo;
import be.elevenways.hohenheim.instance.InstanceKindRegistry;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.InstanceTemplates;
import be.elevenways.hohenheim.server.project.ProjectAllowances;
import be.elevenways.hohenheim.server.project.Projects;
import be.elevenways.hohenheim.upstream.UpstreamKindInfo;
import be.elevenways.hohenheim.upstream.UpstreamKinds;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.protoblast.common.http.Uri;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.auth.server.GroupDoors;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.PanelPage;
import be.elevenways.zenit.cms.common.resource.PlacedCreates;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.server.page.PageActions;
import be.elevenways.zenit.cms.server.panel.PlacedCreateWrites;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.routing.Endpoint;
import be.elevenways.zenit.common.routing.MalformedQuery;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.peer.HeldRow;
import be.elevenways.zenit.server.operation.CarriedOperations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.peer.KeptRow;
import be.elevenways.zenit.server.peer.PeerCalls;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * "Put something online": first what, then the wizard for it, then its run page.
 *
 * AIDEV-NOTE: the chooser is the step "What". A template opens {@link PutOnline#PUT_ONLINE} over that template
 * ({@code ?template=}); an address kind opens {@link PutOnline#PUT_ADDRESS_ONLINE} with the kind preset
 * ({@code ?kind=}); for an operator, an instance kind opens the flow its declarations put it online by
 * ({@code ?workload=}, the kind preset): {@link PutOnline#PUT_WORKLOAD_ONLINE} for one that serves a website (a Git
 * app, a container image), {@link PutOnline#PUT_WORKLOAD_SERVICE_ONLINE} for one reached on ports it publishes (a
 * container image of a game server, {@code &reach=ports}), {@link PutOnline#PUT_MACHINE_ONLINE} for one that does not
 * (a virtual machine, a Linux container). A kind offered more than one way ({@code InstanceKindHandler
 * .putOnlineReaches}) gets one card per way. All are the framework's stepped PAGE document, and all run in the
 * background, so a submit lands on the run page ("Going live"). Every kind for a tenant still opens the instance
 * create form.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public final class PutOnlinePage extends PanelPage {

    /** The chooser's "Point an address somewhere else" group, as a fragment a link can scroll to. */
    public static final String ADDRESSES_ANCHOR = "put-online-" + PutOnlineGroup.ADDRESS.token();

    /** Every put-online run's page also offers starting over at the chooser (board Online-4). */
    private static final Microcopy PUT_SOMETHING_ELSE = HohenheimMicrocopy.PUT_ONLINE.of("put_something_else");

    /** A template, put online with its address and certificate. */
    public static final PanelAction<Row> FROM_TEMPLATE = PanelAction.<Row, Integer>placesRun(PutOnline.PUT_ONLINE,
            ActionPlacement.PAGE)
        .confirmation(ConfirmationSpec.generic(HohenheimMicrocopy.PUT_ONLINE.of("finish"), false))
        .selectedBy(HohenheimParams.FROM_TEMPLATE_TEMPLATE.getName())
        .fixed((template, request) -> fixed(request.access()))
        .offersAnotherRun(PUT_SOMETHING_ELSE, PutOnlinePage::chooser)
        .build();

    /** A template reached on its ports (a game server), put online with its ports and its game address. */
    public static final PanelAction<Row> FROM_SERVICE_TEMPLATE = PanelAction.<Row, Integer>placesRun(
            PutOnline.PUT_SERVICE_ONLINE, ActionPlacement.PAGE)
        .confirmation(ConfirmationSpec.generic(HohenheimMicrocopy.PUT_ONLINE.of("finish"), false))
        .selectedBy(HohenheimParams.FROM_TEMPLATE_TEMPLATE.getName())
        .fixed((template, request) -> serviceFixed(request.access()))
        .offersAnotherRun(PUT_SOMETHING_ELSE, PutOnlinePage::chooser)
        .build();

    /** An address that needs no workload: a redirect, an existing service, static files, TLS passthrough. */
    public static final PanelAction<Object> ADDRESS = PanelAction.<Object, Integer>placesRun(
            PutOnline.PUT_ADDRESS_ONLINE, ActionPlacement.PAGE)
        .confirmation(ConfirmationSpec.generic(HohenheimMicrocopy.PUT_ONLINE.of("finish"), false))
        // The chooser already answered what it serves: the kind rides the form as transport, never asked again.
        .transport(SiteModel.UPSTREAM_KIND.getName())
        .offersAnotherRun(PUT_SOMETHING_ELSE, PutOnlinePage::chooser)
        .build();

    /** A TCP/UDP stream: a public port of its own on the proxy's host, forwarded to an address; nothing runs for it. */
    public static final PanelAction<Object> STREAM = PanelAction.<Object, Integer>placesRun(
            PutOnline.PUT_STREAM_ONLINE, ActionPlacement.PAGE)
        .confirmation(ConfirmationSpec.generic(HohenheimMicrocopy.PUT_ONLINE.of("finish"), false))
        .offersAnotherRun(PUT_SOMETHING_ELSE, PutOnlinePage::chooser)
        .build();

    /** A workload of one kind, put online from that kind's own settings with its address and certificate. */
    public static final PanelAction<Object> WORKLOAD = PanelAction.<Object, Integer>placesRun(
            PutOnline.PUT_WORKLOAD_ONLINE, ActionPlacement.PAGE)
        .confirmation(ConfirmationSpec.generic(HohenheimMicrocopy.PUT_ONLINE.of("finish"), false))
        // The chooser already answered which kind: it rides the form as transport, never asked again.
        .transport(InstanceModel.KIND.getName())
        .offersAnotherRun(PUT_SOMETHING_ELSE, PutOnlinePage::chooser)
        .build();

    /** A service of one kind, put online from that kind's own settings and reached on the ports it publishes. */
    public static final PanelAction<Object> WORKLOAD_SERVICE = PanelAction.<Object, Integer>placesRun(
            PutOnline.PUT_WORKLOAD_SERVICE_ONLINE, ActionPlacement.PAGE)
        .confirmation(ConfirmationSpec.generic(HohenheimMicrocopy.PUT_ONLINE.of("finish"), false))
        .transport(InstanceModel.KIND.getName())
        .offersAnotherRun(PUT_SOMETHING_ELSE, PutOnlinePage::chooser)
        .build();

    /**
     * A machine of one kind, put online from that kind's own settings, with no address to give. A machine created
     * with install media opens on its screen once its run finished, where its installer is waiting; any other on its
     * front door, the overview.
     */
    public static final PanelAction<Object> MACHINE = PanelAction.<Object, Integer>placesRun(
            PutOnline.PUT_MACHINE_ONLINE, ActionPlacement.PAGE)
        .finishedRunOpens(Row.class, machine -> InstanceDevices.hasInstallMedia(machine.get(InstanceModel.ID))
            ? HohenheimSlugs.Tab.FRAMEBUFFER : null)
        .confirmation(ConfirmationSpec.generic(HohenheimMicrocopy.PUT_ONLINE.of("finish"), false))
        .transport(InstanceModel.KIND.getName())
        .offersAnotherRun(PUT_SOMETHING_ELSE, PutOnlinePage::chooser)
        .build();

    /** A place one computer backs up into: made in the call, so its own page, which connects the computer, follows. */
    public static final PanelAction<Object> COMPUTER = PanelAction.<Object, Integer>places(
            PutOnline.PUT_COMPUTER_ONLINE, ActionPlacement.PAGE,
            (request, placeId) -> CmsActionResult.redirect(new Uri(CmsRoutes.subpage(request.request().panelSlug(),
                HohenheimSlugs.INSTANCES, placeId, RecordOverview.SLUG).toUrl())))
        .confirmation(ConfirmationSpec.builder().title(HohenheimMicrocopy.PUT_ONLINE.of("continue"))
            .confirmLabel(HohenheimMicrocopy.PUT_ONLINE.of("continue")).build())
        .build();

    /** The journey's steps on other pages: the chooser before the wizard, the run page after it. */
    private static final List<Microcopy> BEFORE_WIZARD = PutOnline.BEFORE_FORM;
    private static final List<Microcopy> AFTER_WIZARD = List.of(PutOnline.STEP_LIVE);

    /** The chooser's "On which server" (board FO136 Put-Online): this server first, then each linked one. */
    private static final PlacedCreates PLACED = new PlacedCreates(
        HohenheimMicrocopy.PUT_ONLINE.of("on_which_server"), null, LinkedServers::ownName,
        HohenheimMicrocopy.APP_LIST.of("place_own_line"));

    @Override public @NonNull Identifier id() { return HohenheimIds.id("put_online"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.PUT_ONLINE.of("put_online"); }
    /** At a project's address the flow is that project's "New server" (board FO135 New-Server). */
    @Override public @Nullable Microcopy doorLabel(@NonNull Identifier doorKind) {
        return GroupDoors.KIND.equals(doorKind) ? HohenheimMicrocopy.APP_LIST.of("new_server") : null;
    }
    @Override public @NonNull String slug() { return HohenheimSlugs.PUT_ONLINE; }
    @Override public @NonNull Icon icon() { return Icon.of("rocket"); }
    @Override public boolean showInNav() { return false; }
    @Override public @NonNull String standsUnder() { return HohenheimSlugs.APPS; }

    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    public @NonNull List<PanelAction<Row>> actions() {
        return List.of(FROM_TEMPLATE, FROM_SERVICE_TEMPLATE, (PanelAction) ADDRESS, (PanelAction) WORKLOAD,
            (PanelAction) WORKLOAD_SERVICE, (PanelAction) MACHINE, (PanelAction) COMPUTER,
            (PanelAction) STREAM);
    }

    /** @return the chooser, where putting something else online starts */
    private static @NonNull RouteTarget chooser(@NonNull PanelRequest request) {
        return CmsRoutes.list(request.panelSlug(), HohenheimSlugs.PUT_ONLINE);
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request) {
        // Every step choice only steers what the page shows: a stale or edited one redraws the chooser.
        Endpoint.declareQueryOn(request.conduit(), MalformedQuery.ABSENT, List.of(HohenheimParams.PUT_ONLINE_KIND,
            HohenheimParams.FROM_TEMPLATE_TEMPLATE, HohenheimParams.PUT_ONLINE_WORKLOAD,
            HohenheimParams.PUT_ONLINE_REACH, HohenheimParams.PUT_ONLINE_CHOICE));
        Map<String, Object> vars = new HashMap<>();
        // At a project's address it is that project's "New server" (board FO135 New-Server, its doorLabel): the same
        // flow, named as the button that opens it, without the app flow's lead.
        boolean atDoor = Projects.doorProjectId(request.access()) != null;
        // A linked server's things are put online from its own templates, carried there by the template's own
        // operation; a project's door is this server's, so it asks no server.
        PeerCalls.Install place = atDoor ? null : PlacedCreateWrites.place(request.access());
        vars.put("title", resolve(labelFor(request.access()), request));
        if (!atDoor) {
            vars.put("lead", HohenheimMicrocopy.PUT_ONLINE.of("lead"));
        }
        vars.put("cancelTarget", CmsRoutes.list(request.panelSlug(), HohenheimSlugs.APPS));
        String kind = request.conduit().getParameter(HohenheimParams.PUT_ONLINE_KIND);
        Integer template = request.conduit().getParameter(HohenheimParams.FROM_TEMPLATE_TEMPLATE);
        String heldTemplate = place == null ? null
            : request.address().queryParam(HohenheimParams.FROM_TEMPLATE_KEY.getName());
        String workload = request.conduit().getParameter(HohenheimParams.PUT_ONLINE_WORKLOAD);
        PutOnlineReach reach = askedReach(workload,
            request.conduit().getParameter(HohenheimParams.PUT_ONLINE_REACH));
        PanelAction<Object> workloadAction = reach == null ? null : kindAction(workload, reach);
        if (place != null ? heldTemplate != null : template != null) {
            PanelAction<Row> templateAction = templateAction(place != null ? heldTemplate(place, heldTemplate)
                : Models.get(InstanceTemplateModel.class).findById(template));
            PageActions.Opened opened = PageActions.open(request, this, templateAction.id());
            if (opened instanceof PageActions.Form form) {
                Row chosen = (Row) form.subject();
                if (templateAction == FROM_SERVICE_TEMPLATE) {
                    vars.put("lead", HohenheimMicrocopy.PUT_ONLINE.of("service_lead"));
                }
                vars.put("document", form.state().withJourney(BEFORE_WIZARD, AFTER_WIZARD));
                vars.put("whatIcon", TemplateFamily.iconOf(chosen).name());
                vars.put("what", String.valueOf((Object) chosen.get(InstanceTemplateModel.NAME)));
                Object description = chosen.get(InstanceTemplateModel.DESCRIPTION);
                vars.put("whatDescription", description == null ? "" : String.valueOf(description));
                vars.put("versions", otherVersions(request, chosen, place));
                // At a project's address its "New server" says once what memory the project has left: beside the
                // template's memory question where it asks one (InstanceTemplates.memoryQuestion), else as the lead.
                Integer doorProject = Projects.doorProjectId(request.access());
                Row project = doorProject == null
                    || new InstanceTemplates().memoryQuestion(chosen.get(InstanceTemplateModel.ID)) != null ? null
                    : Models.get(ProjectModel.class).findById(doorProject);
                Microcopy memory = project == null ? null : ProjectAllowanceParts.memoryLead(project);
                if (memory != null) {
                    vars.put("lead", memory);
                }
            }
        } else if (place == null && kind != null && addressAction(kind) != null
                && HohenheimAccess.isAdmin(request.access())) {
            PanelAction<Object> addressAction = Objects.requireNonNull(addressAction(kind));
            // The chooser already answered what an address serves; a stream's flow is that kind's alone.
            PageActions.Opened opened = addressAction == ADDRESS
                ? PageActions.open(request, this, ADDRESS.id(), Map.of(SiteModel.UPSTREAM_KIND.getName(), kind))
                : PageActions.open(request, this, addressAction.id());
            if (opened instanceof PageActions.Form form) {
                UpstreamKindInfo info = UpstreamKinds.registry().get(Identifier.tryParse(kind));
                vars.put("document", form.state().withJourney(BEFORE_WIZARD, AFTER_WIZARD));
                if (addressAction == STREAM) {
                    vars.put("lead", HohenheimMicrocopy.PUT_ONLINE.of("stream_lead"));
                }
                vars.put("whatIcon", info == null ? "globe" : info.getIcon().name());
                vars.put("what", info == null ? kind : resolve(info.getLabel(), request));
                vars.put("whatDescription", info == null ? "" : resolve(info.getDescription(), request));
            }
        } else if (place == null && workload != null && workloadAction != null
                && HohenheimAccess.isAdmin(request.access())) {
            boolean computer = workloadAction == COMPUTER;
            List<FieldOption<Integer>> servers = computer ? ComputerBackups.servers() : List.of();
            PageActions.Opened opened = PageActions.open(request, this, workloadAction.id(), !computer
                ? Map.of(InstanceModel.KIND.getName(), workload) : servers.isEmpty() ? Map.of()
                : Map.of(InstanceTemplateOperations.HOST_ID.getName(), servers.getFirst().value()));
            InstanceKindInfo info = InstanceKindRegistry.registry().get(Identifier.tryParse(workload));
            if (opened instanceof PageActions.Form form && info != null) {
                vars.put("document", form.state().withJourney(BEFORE_WIZARD,
                    computer ? List.of(PutOnline.STEP_CONNECT) : AFTER_WIZARD));
                vars.put("passphraseNote", computer);
                // Only a website is led in by the app flow's promise of an address and a certificate.
                switch (reach) {
                    case WEBSITE -> { }
                    case PORTS -> vars.put("lead", HohenheimMicrocopy.PUT_ONLINE.of("service_lead"));
                    case NONE -> vars.put("lead", HohenheimMicrocopy.PUT_ONLINE.of(computer ? "computer_lead"
                        : "machine_lead"));
                }
                vars.put("whatIcon", info.getIcon().name());
                // A kind put online another way than its own card's is named as the chooser's card for that way.
                boolean ownWay = reach == PutOnline.reachesOf(workload).getFirst();
                vars.put("what", resolve(PutOnline.namedAs(workload, info.getLabel(), reach), request));
                vars.put("whatDescription", resolve(ownWay ? info.getDescription() : reach.cardDescription(),
                    request));
            }
        }
        if (!vars.containsKey("document")) {
            Map<String, RouteTarget> targets = new LinkedHashMap<>();
            List<Map<String, Object>> groups = groups(request, targets, place);
            // The chooser posts its pick back here as ?choice=: a known value opens its flow, anything else redraws.
            String choice = request.conduit().getParameter(HohenheimParams.PUT_ONLINE_CHOICE);
            RouteTarget chosen = choice == null ? null : targets.get(choice);
            if (chosen != null) {
                return request.conduit().softRedirect(chosen);
            }
            vars.put("groups", groups);
            // At a project's address with nothing it may make from, it says so instead of an empty choice.
            Integer doorProject = groups.isEmpty() ? Projects.doorProjectId(request.access()) : null;
            Row project = doorProject == null ? null : Models.get(ProjectModel.class).findById(doorProject);
            if (project != null) {
                vars.put("lead", HohenheimMicrocopy.PROJECT.of("new_server_nothing")
                    .withArg("project", String.valueOf((Object) project.get(ProjectModel.NAME))));
            }
            List<String> steps = new ArrayList<>();
            PutOnline.sharedSteps().forEach(step -> steps.add(resolve(step, request)));
            vars.put("steps", steps);
            vars.put("chooseAction", CmsRoutes.list(request.panelSlug(), HohenheimSlugs.PUT_ONLINE).toUrl());
            // The chooser asks where first, and its pick names that server again (a GET form drops its action's
            // query).
            vars.put("placeChoice", atDoor ? null : PlacedCreateWrites.choice(PLACED, request.access(), place,
                install -> offeredTemplates().containsKey(install.key())));
            vars.put("placeParam", PlacedCreateWrites.PLACE.getName());
            vars.put("place", place == null ? "" : place.key());
        }
        return new RenderTemplateResult(HohenheimTemplateIds.PUT_ONLINE, vars);
    }

    /**
     * The chooser's groups in {@link PutOnlineGroup} order, each with its cards; every card's flow is recorded in
     * {@code targets} under the card's value, so the pick is resolved from the same list it was drawn from.
     *
     * AIDEV-NOTE: on a linked server only its templates are offered, the ones it told it offers to put online
     * ({@link #offeredTemplates}): a template's operation runs where its template lives (RUNS_WHERE_SUBJECT_LIVES),
     * carried there by the one carrier. Those cards are every template that server offers, so its catalogue is no way
     * on (the master's catalogue opens and uses no template of another server). Every other card puts a thing online
     * with no subject (an address, a stream, a workload or machine of a kind): nothing carries an operation without a
     * subject to another server yet, so those cards are not offered there.
     * @param place the linked server the chooser is drawn for, null for this one
     */
    private static @NonNull List<Map<String, Object>> groups(@NonNull PanelRequest request,
                                                             @NonNull Map<String, RouteTarget> targets,
                                                             PeerCalls.@Nullable Install place) {
        Map<PutOnlineGroup, List<Map<String, Object>>> cards = new EnumMap<>(PutOnlineGroup.class);
        for (TemplateFamily family : place == null ? TemplateFamily.of(request)
                : TemplateFamily.heldOf(offeredTemplates().getOrDefault(place.key(), List.of()))) {
            card(cards, targets, PutOnlineGroup.TEMPLATE, "template:" + family.name(), family.icon().name(),
                family.name(), resolve(family.cardLine(), request), templateTarget(request, family.current(), place));
        }
        // At a project's address a person the project's allowance binds chooses among its templates alone: the
        // catalog and the kinds' own forms are no way in there. A linked server's cards are every template it offers.
        if (place != null || ProjectAllowances.templatesAtDoor(request.access()) != null) {
            return groupsOf(request, cards);
        }
        card(cards, targets, PutOnlineGroup.TEMPLATE, "catalog", "folder-open",
            resolve(HohenheimMicrocopy.PUT_ONLINE.of("catalog"), request),
                resolve(HohenheimMicrocopy.PUT_ONLINE.of("catalog_help"), request),
            CmsRoutes.list(request.panelSlug(), HohenheimSlugs.INSTANCE_TEMPLATES));
        boolean admin = HohenheimAccess.isAdmin(request.access());
        for (InstanceKindInfo info : InstanceKindRegistry.registry()) {
            PutOnlineGroup group = info.putOnlineGroup();
            if (group == null) {
                continue;
            }
            String kind = info.typeId().toString();
            List<PutOnlineReach> reaches = PutOnline.reachesOf(kind);
            String label = resolve(info.getLabel(), request);
            RouteTarget workload = CmsRoutes.list(request.panelSlug(), HohenheimSlugs.PUT_ONLINE)
                .with(HohenheimParams.PUT_ONLINE_WORKLOAD, kind);
            card(cards, targets, group, "instance:" + info.typeId(), info.getIcon().name(), label,
                resolve(info.getDescription(), request),
                admin && !reaches.isEmpty() ? workload
                    : CmsRoutes.create(request.panelSlug(), HohenheimSlugs.INSTANCES)
                        .with(HohenheimParams.PUT_ONLINE_KIND, kind));
            // The kind's other ways are operator flows of their own; a tenant has the create form behind its card.
            for (PutOnlineReach reach : reaches) {
                if (admin && reach != reaches.getFirst()) {
                    card(cards, targets, group, "instance:" + info.typeId() + "@" + reach.token(),
                        info.getIcon().name(), resolve(reach.cardLabel().withArg("kind", label), request),
                        resolve(reach.cardDescription(), request),
                        workload.with(HohenheimParams.PUT_ONLINE_REACH, reach.token()));
                }
            }
        }
        if (admin) {
            // Apps put online together, each of them an app (board FO137): a stack is made on its own list, where a
            // stack never deployed yet stands, its services owning no app until they run.
            if (request.panel().entryBySlug(HohenheimSlugs.STACKS) != null) {
                card(cards, targets, PutOnlineGroup.OWN_CODE, "stacks", "layer-group",
                    resolve(HohenheimMicrocopy.PUT_ONLINE.of("stack_card"), request),
                    resolve(HohenheimMicrocopy.PUT_ONLINE.of("stack_card_help"), request),
                    CmsRoutes.list(request.panelSlug(), HohenheimSlugs.STACKS));
            }
            for (UpstreamKindInfo info : UpstreamKinds.registry()) {
                PutOnlineGroup group = info.putOnlineGroup();
                if (group != null) {
                    card(cards, targets, group, "kind:" + info.typeId(), info.getIcon().name(),
                        resolve(info.getLabel(), request), resolve(info.getDescription(), request),
                        CmsRoutes.list(request.panelSlug(), HohenheimSlugs.PUT_ONLINE)
                            .with(HohenheimParams.PUT_ONLINE_KIND, info.typeId().toString()));
                }
            }
        }
        return groupsOf(request, cards);
    }

    /** @return the chooser's groups in {@link PutOnlineGroup} order, each with its cards */
    private static @NonNull List<Map<String, Object>> groupsOf(@NonNull PanelRequest request,
                                                               @NonNull Map<PutOnlineGroup, List<Map<String, Object>>>
                                                                   cards) {
        List<Map<String, Object>> groups = new ArrayList<>();
        for (Map.Entry<PutOnlineGroup, List<Map<String, Object>>> entry : cards.entrySet()) {
            Map<String, Object> group = new HashMap<>();
            group.put("token", entry.getKey().token());
            group.put("anchor", "put-online-" + entry.getKey().token());
            group.put("heading", resolve(entry.getKey().label(), request));
            group.put("choices", entry.getValue());
            groups.add(group);
        }
        return groups;
    }

    private static void card(@NonNull Map<PutOnlineGroup, List<Map<String, Object>>> cards,
                             @NonNull Map<String, RouteTarget> targets, @NonNull PutOnlineGroup group,
                             @NonNull String value, @NonNull String icon, @NonNull String label,
                             @NonNull String description, @NonNull RouteTarget target) {
        Map<String, Object> card = new HashMap<>();
        card.put("value", value);
        card.put("icon", icon);
        card.put("label", label);
        card.put("description", description);
        cards.computeIfAbsent(group, ignored -> new ArrayList<>()).add(card);
        targets.put(value, target);
    }

    /**
     * @return the way a kind is asked to be put online: the route's reach, else the kind's own card's; null for a
     *         reach the vocabulary does not know or a kind not offered
     */
    private static @Nullable PutOnlineReach askedReach(@Nullable String kind, @Nullable String reach) {
        if (reach != null) {
            return PutOnlineReach.ofToken(reach);
        }
        List<PutOnlineReach> reaches = PutOnline.reachesOf(kind);
        return reaches.isEmpty() ? null : reaches.getFirst();
    }

    /** @return the flow an address of the upstream kind with this stored id is put online by, null when none is */
    private static @Nullable PanelAction<Object> addressAction(@NonNull String kind) {
        PutOnlineReach reach = PutOnline.offeredAsApp(kind) ? PutOnline.addressReachOf(kind) : null;
        if (reach == null) {
            return null;
        }
        return switch (reach) {
            case WEBSITE -> ADDRESS;
            case PORTS -> STREAM;
            case NONE -> null;
        };
    }

    /**
     * @return the flow an instance kind with this stored id is put online by when reached this way, or null when the
     *         kind is not offered that way (it opens the create form)
     */
    private static @Nullable PanelAction<Object> kindAction(@Nullable String kind, @NonNull PutOnlineReach reach) {
        if (!PutOnline.offeredWith(kind, reach)) {
            return null;
        }
        return switch (reach) {
            case WEBSITE -> WORKLOAD;
            case PORTS -> WORKLOAD_SERVICE;
            case NONE -> ComputerBackupsKind.ID.toString().equals(kind) ? COMPUTER : MACHINE;
        };
    }

    /**
     * The flow a template is put online by, from how its workload is reached ({@link PutOnline#reachOf}): a service
     * gets its Ports step; a website, and a machine whose address the operator may still give, the address flow.
     */
    private static @NonNull PanelAction<Row> templateAction(@Nullable Row template) {
        if (template == null) {
            return FROM_TEMPLATE;
        }
        return switch (PutOnline.reachOf(template)) {
            case PORTS -> FROM_SERVICE_TEMPLATE;
            case WEBSITE, NONE -> FROM_TEMPLATE;
        };
    }

    /** @return the linked server's template kept under that key, null for none it keeps readable */
    private static @Nullable Row heldTemplate(PeerCalls.@NonNull Install place, @NonNull String key) {
        KeptRow kept = ClusterLists.byKey(Models.get(InstanceTemplateModel.class), InstanceTemplateModel.MODEL_ID)
            .get(key);
        return kept != null && kept.readable() && kept.peer().equals(place.key()) ? kept : null;
    }

    /**
     * The linked servers' templates the chooser offers, per server: the readable templates it keeps whose holder told
     * it offers the flow that puts each online ({@link CarriedOperations#toldOffers}, available or not). A server
     * with none is not offered at all, so one told state decides both the server choice and its cards.
     *
     * @return per linked server's key, its offered templates; one read of the kept templates and one of the told
     *         offers per flow, once per request whatever the servers
     */
    private static @NonNull Map<String, List<Row>> offeredTemplates() {
        return ClusterLists.perRequest("put_online_templates", InstanceTemplateModel.MODEL_ID, () -> {
            Map<PanelAction<Row>, List<HeldRow>> byFlow = new LinkedHashMap<>();
            for (KeptRow template : ClusterLists.rows(Models.get(InstanceTemplateModel.class),
                    InstanceTemplateModel.MODEL_ID)) {
                if (template.readable()) {
                    byFlow.computeIfAbsent(templateAction(template), flow -> new ArrayList<>()).add(template);
                }
            }
            Map<String, List<Row>> offered = new HashMap<>();
            byFlow.forEach((flow, templates) -> {
                List<OperationPipeline.Offer> told = CarriedOperations.toldOffers(Objects.requireNonNull(
                    flow.operation(), "a template's flow runs an operation"), templates);
                for (int at = 0; at < templates.size(); at++) {
                    if (!(told.get(at) instanceof OperationPipeline.Offer.Hidden)) {
                        KeptRow template = (KeptRow) templates.get(at);
                        offered.computeIfAbsent(template.peer(), server -> new ArrayList<>()).add(template);
                    }
                }
            });
            return offered;
        });
    }

    /**
     * @param place the linked server the template lives on, null for this one
     * @return the wizard over the template: by its id here, by the key this server keeps it under for a linked one
     */
    private static @NonNull RouteTarget templateTarget(@NonNull PanelRequest request, @NonNull Row template,
                                                       PeerCalls.@Nullable Install place) {
        return place == null
            ? chooser(request).with(HohenheimParams.FROM_TEMPLATE_TEMPLATE, template.get(InstanceTemplateModel.ID))
            : chooser(request).with(PlacedCreateWrites.PLACE, place.key())
                .with(HohenheimParams.FROM_TEMPLATE_KEY, ((KeptRow) template).listKey());
    }

    /**
     * The chosen template's other versions (its family's other members, on the server it lives on), each opening its
     * own document.
     */
    private static @NonNull List<Map<String, Object>> otherVersions(@NonNull PanelRequest request,
            @NonNull Row chosen, PeerCalls.@Nullable Install place) {
        List<Map<String, Object>> versions = new ArrayList<>();
        Object chosenId = chosen.get(InstanceTemplateModel.ID);
        for (TemplateFamily family : place == null ? TemplateFamily.of(request)
                : TemplateFamily.heldOf(offeredTemplates().getOrDefault(place.key(), List.of()))) {
            if (!family.contains(chosenId)) {
                continue;
            }
            for (Row member : family.members()) {
                if (!member.get(InstanceTemplateModel.ID).equals(chosenId)) {
                    Map<String, Object> version = new HashMap<>();
                    version.put("name", String.valueOf((Object) member.get(InstanceTemplateModel.NAME)));
                    version.put("target", templateTarget(request, member, place));
                    versions.add(version);
                }
            }
        }
        return versions;
    }

    /**
     * The template form's own fixed entries ({@link InstanceFromTemplatePage#fixed}), plus the address, its HTTPS and
     * its access list for everyone but an operator, since claiming an address is an operator act.
     */
    private static @NonNull Map<String, @Nullable Object> fixed(@NonNull AccessContext access) {
        Map<String, @Nullable Object> fixed = new LinkedHashMap<>(InstanceFromTemplatePage.fixed(access));
        if (!HohenheimAccess.isAdmin(access)) {
            fixed.put(PutOnline.HOSTNAME.getName(), null);
            fixed.put(PutOnline.HTTPS.getName(), PutOnline.HTTPS_LATER);
            fixed.put(SiteModel.ACCESS_LIST_ID.getName(), null);
        }
        return fixed;
    }

    /** The template form's own fixed entries, plus the game address for everyone but an operator. */
    private static @NonNull Map<String, @Nullable Object> serviceFixed(@NonNull AccessContext access) {
        Map<String, @Nullable Object> fixed = new LinkedHashMap<>(InstanceFromTemplatePage.fixed(access));
        if (!HohenheimAccess.isAdmin(access)) {
            fixed.put(PutOnline.GAME_ADDRESS.getName(), null);
        }
        return fixed;
    }

    private static @NonNull String resolve(@NonNull Microcopy copy, @NonNull PanelRequest request) {
        return copy.asString(request.conduit());
    }
}
