package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.KeptFromAssistants;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.project.ProjectDoors;
import be.elevenways.hohenheim.server.tls.CertificateCoverage;
import be.elevenways.hohenheim.server.upstream.kinds.PanelUpstreamKind;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.CmsMicrocopy;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.CellMapper;
import be.elevenways.zenit.cms.common.resource.ChildList;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceParent;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.StorePages;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.cms.common.schema.TableView;
import be.elevenways.zenit.cms.server.page.ResourceWrites;
import be.elevenways.zenit.cms.server.panel.PartsReads;
import be.elevenways.zenit.common.data.RecordPage;
import be.elevenways.zenit.common.edit.FieldGroup;
import be.elevenways.zenit.common.edit.FormRow;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.live.LiveFeed;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.text.Texts;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The Address and look tab of a project's operator page (ProjectAddressPage): the project's addresses, where its
 * people sign in and find only its things (ProjectDoors), the field that gives it one in place, and the name and mark
 * they carry.
 *
 * AIDEV-NOTE: an address is a domain of the project's address site (a site of {@link PanelUpstreamKind} whose settings
 * name the project), so its certificate, DNS, route claims and quarantine are the site's and its domains', unchanged.
 * The operator never meets that site: the first address makes it (the site create, its first domain included) as the
 * operator's own, held by nobody, so the project's people neither see nor change it; a further one is that site's
 * next domain, the Domains tab's own minimal row. The name the addresses show is the project's own name; the mark and
 * its colour are that site's settings (no column), so they wait for a first address. A look (a theme) the addresses
 * wear is not drawn: a door carries no theme of its own (zenit core's Door).
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class ProjectAddressParts {

    /** One address of a project, keyed by its domain row, which its HTTPS cell reads. */
    public record Address(@NonNull String key, int projectId, @NonNull String hostname, @NonNull Row domain) {
    }

    private static final SubjectType<Address> ADDRESS = SubjectType.of(HohenheimIds.id("project_address_row"),
        Address.class, Address::key);

    /** What HTTPS gives the address, in the Domains list's own words (DomainParts.certificateCell). */
    private static final String HTTPS_COLUMN = "https";

    private static final StringField HOSTNAME = StringField.builder("hostname")
        .label(HohenheimMicrocopy.PROJECT.of("project_address")).build();

    /** Unparented, the list holds nothing: an address is only ever listed on its own project's page. */
    private static final StorePages<Address> PAGES = new StorePages<>() {
        @Override public @NonNull List<Field<?, ?>> fields() { return List.of(HOSTNAME); }
        @Override public @NonNull RecordPage<Address> page(TableView.@NonNull Applied<Address> applied,
                                                            @NonNull AccessContext access) {
            return inMemory(applied, List.of(), ProjectAddressParts::cell, access);
        }
    };

    private static final String REMOVE_ARGUMENT = "remove";

    /** The add form: on the tab its field stands in the Addresses card, which says what an address is. */
    private static final FormSpec ADD_FORM = FormSpec.builder()
        .add(Plain.of(StringField.builder("hostname").required().placeholder("feeny.example.com")
            .label(HohenheimMicrocopy.PROJECT.of("project_address"))
            .help(HohenheimMicrocopy.PROJECT.of("project_address_help")).build())
            .withHelp(ProjectAddressParts::saidByTheCard))
        .add(BooleanField.builder(REMOVE_ARGUMENT).defaultValue(false)
            .label(HohenheimMicrocopy.PROJECT.of("project_address_remove"))
            .help(HohenheimMicrocopy.PROJECT.of("project_address_remove_help")).build())
        .build();

    /** The add form, one component per form entry as the operation boot check requires. */
    public record AddInput(@Nullable String hostname, @Nullable Boolean remove) {
    }

    /** Gives a project an address: its people sign in there and find only its things. */
    public static final Operation<Row, AddInput, String> ADD = Operation.declare(HohenheimIds.id("project_address_add"))
        .happened(HohenheimActivityAction.PROJECT_ADDRESS_CHANGED.happened())
        .label(HohenheimMicrocopy.PROJECT.of("project_address_add"))
        .description(HohenheimMicrocopy.PROJECT.of("project_address_add_description"))
        .icon(Icon.of("globe"))
        .one(ProjectParts.SUBJECT)
        .gate(HohenheimSources.OPERATOR)
        .input(OperationInput.of(ADD_FORM, AddInput.class, values -> new AddInput(
            values.get("hostname") instanceof String hostname ? hostname : null,
            values.get(REMOVE_ARGUMENT) instanceof Boolean remove ? remove : null)))
        .result(String.class)
        // Outside a transaction, so the certificate the add orders is this act's change, never acts of its own (S5.6);
        // the address itself, or a removal, is still written in one transaction.
        .command(CmsCommands.EXTERNAL)
        .register();

    /** Takes an address from a project: the panel's row action, as the set's {@code remove} does by tool. */
    public static final Operation<Address, Void, String> REMOVE = Operation.declare(
            HohenheimIds.id("project_address_remove"))
        .happened(HohenheimActivityAction.PROJECT_ADDRESS_CHANGED.happened())
        .label(HohenheimMicrocopy.PROJECT.of("project_address_remove"))
        .icon(Icon.of("xmark"))
        .one(ADDRESS)
        .notForAssistants(KeptFromAssistants.PROJECT_ADDRESS)
        .gate(HohenheimSources.OPERATOR)
        .result(String.class)
        .command(CmsCommands.TRANSACTIONAL)
        .register();

    static {
        OperationHandlers.loader(ADDRESS, ProjectAddressParts::addressOf);
        OperationHandlers.attach(ADD).handle(call -> {
            AddInput input = Objects.requireNonNull(call.input(), "the add form is the input");
            String hostname = Objects.requireNonNull(input.hostname(), "the address is required");
            AccessContext caller = Objects.requireNonNull(call.access(), "an add has its caller");
            if (Boolean.TRUE.equals(input.remove())) {
                return Models.get(SiteDomainModel.class).getResolvedDatasource()
                    .inTransaction(() -> caller.text(remove(call.subject(), hostname, caller)));
            }
            add(call.subject(), hostname, caller);
            return hostname;
        });
        OperationHandlers.attach(REMOVE).handle(call -> {
            Address address = call.subject();
            Row project = Objects.requireNonNull(Models.get(ProjectModel.class).findById(address.projectId()),
                "an address belongs to its project");
            AccessContext caller = Objects.requireNonNull(call.access(), "a removal has its caller");
            return caller.text(remove(project, address.hostname(), caller));
        });
    }

    /** The card the name and mark form is drawn as on the tab. */
    private static final String LOOK_GROUP = "name_and_mark";

    /**
     * The name and mark form: a blank name keeps the project's, a blank mark draws none. On the tab it is the board's
     * card, its fields in one row and its line saying what each field's help says for the tool.
     */
    private static final FormSpec LOOK_FORM = FormSpec.builder()
        .group(FieldGroup.of(LOOK_GROUP, HohenheimMicrocopy.PROJECT.of("project_look"))
            .describe(HohenheimMicrocopy.PROJECT.of("project_look_lead")))
        .add(Plain.of(StringField.builder("name").label(HohenheimMicrocopy.PROJECT.of("project_look_name"))
            .help(HohenheimMicrocopy.PROJECT.of("project_look_name_help")).build())
            .inGroup(LOOK_GROUP).withHelp(ProjectAddressParts::saidByTheCard))
        .add(Plain.of(PanelUpstreamKind.MARK).inGroup(LOOK_GROUP).withHelp(ProjectAddressParts::saidByTheCard))
        .add(Plain.of(PanelUpstreamKind.MARK_HUE).inGroup(LOOK_GROUP).withHelp(ProjectAddressParts::saidByTheCard))
        .row(FormRow.of("name", PanelUpstreamKind.MARK.getName(), PanelUpstreamKind.MARK_HUE.getName())
            .weights(3, 1, 3))
        .build();

    /** The name and mark form, one component per form entry. */
    public record LookInput(@Nullable String name, @Nullable String mark, @Nullable String hue) {
    }

    /** Sets the name and mark a project's addresses carry. */
    public static final Operation<Row, LookInput, String> LOOK = Operation.declare(HohenheimIds.id("project_look"))
        .happened(OperationSentences.of("project_look"))
        .label(HohenheimMicrocopy.PROJECT.of("project_look"))
        .description(HohenheimMicrocopy.PROJECT.of("project_look_description"))
        .icon(Icon.of("pen-to-square"))
        .one(ProjectParts.SUBJECT)
        .gate(HohenheimSources.OPERATOR)
        .input(OperationInput.of(LOOK_FORM, LookInput.class, values -> new LookInput(
            values.get("name") instanceof String name ? name : null,
            values.get(PanelUpstreamKind.MARK.getName()) instanceof String mark ? mark : null,
            values.get(PanelUpstreamKind.MARK_HUE.getName()) instanceof String hue ? hue : null)))
        .result(String.class)
        .command(CmsCommands.TRANSACTIONAL)
        .register();

    static {
        OperationHandlers.attach(LOOK).handle(call -> look(call.subject(),
            Objects.requireNonNull(call.input(), "the look form is the input")));
    }

    /**
     * Writes the project's name (when one is given) and its address site's mark and colour.
     *
     * @return the name the addresses carry now
     * @throws Violations on the mark when the project has no address yet or the mark is longer than two letters
     */
    static @NonNull String look(@NonNull Row project, @NonNull LookInput input) {
        List<Row> sites = ProjectDoors.addressSitesOf(project);
        String mark = Texts.trimmedOrNull(input.mark());
        if (sites.isEmpty()) {
            throw Violations.ofField(PanelUpstreamKind.MARK.getName(), mark,
                HohenheimMicrocopy.PROJECT.of("project_look_needs_address"));
        }
        if (mark != null && mark.codePointCount(0, mark.length()) > 2) {
            throw Violations.ofField(PanelUpstreamKind.MARK.getName(), mark,
                HohenheimMicrocopy.PROJECT.of("project_mark_too_long"));
        }
        String name = Texts.trimmedOrNull(input.name());
        if (name != null) {
            project.set(ProjectModel.NAME, name);
            Models.get(ProjectModel.class).save(project);
        }
        Row site = sites.getFirst();
        Map<String, Object> settings = new LinkedHashMap<>(RawValues.map(site.get(SiteModel.SETTINGS)));
        settings.remove(PanelUpstreamKind.MARK.getName());
        settings.remove(PanelUpstreamKind.MARK_HUE.getName());
        if (mark != null) {
            settings.put(PanelUpstreamKind.MARK.getName(), mark);
        }
        String hue = Texts.trimmedOrNull(input.hue());
        if (hue != null) {
            settings.put(PanelUpstreamKind.MARK_HUE.getName(), hue);
        }
        site.set(SiteModel.SETTINGS, settings);
        Models.get(SiteModel.class).save(site);
        return String.valueOf((Object) project.get(ProjectModel.NAME));
    }

    /** The tab's name and mark card: the operation's form over the tab's project, saved from the page's heading. */
    static @NonNull PanelAction<Row> lookAction() {
        return PanelAction.<Row, String>places(LOOK, ActionPlacement.PAGE,
                (request, name) -> CmsActionResult.refreshWithToast(
                    HohenheimMicrocopy.PROJECT.of("project_look_saved").withArg("name", name)))
            .confirmation(ConfirmationSpec.builder().title(HohenheimMicrocopy.PROJECT.of("project_look"))
                .confirmLabel(CmsMicrocopy.of("save")).build())
            .selectedByRoute(project -> String.valueOf((Object) project.get(ProjectModel.ID)))
            .build();
    }

    /**
     * @return what the name and mark form opens with: the project's name, and its address site's mark and colour when
     *         it has them
     */
    static @NonNull Map<String, Object> lookValues(@NonNull Row project) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("name", String.valueOf((Object) project.get(ProjectModel.NAME)));
        List<Row> sites = ProjectDoors.addressSitesOf(project);
        if (!sites.isEmpty()) {
            String mark = PanelUpstreamKind.markOf(sites.getFirst());
            ColorHue hue = PanelUpstreamKind.hueOf(sites.getFirst());
            if (mark != null) {
                values.put(PanelUpstreamKind.MARK.getName(), mark);
            }
            if (hue != null) {
                values.put(PanelUpstreamKind.MARK_HUE.getName(), hue.token());
            }
        }
        return values;
    }

    /**
     * @return nothing on the project's tab, whose card says it once; null elsewhere, where the field's own help is
     *         what a tool reads
     */
    private static @Nullable Microcopy saidByTheCard(@Nullable Object record) {
        return record instanceof Row ? Microcopy.literal("") : null;
    }

    private ProjectAddressParts() {}

    /**
     * Adds the address to the project's address site, making that site with it, the operator's and naming the
     * project, when the project has none yet, in one transaction; then its certificate is ordered as any new address's
     * is ({@link AddressWrites#order}), in this act, so the address answers over HTTPS without a hand-made order and
     * the activity says one thing happened.
     */
    static void add(@NonNull Row project, @NonNull String hostname, @NonNull AccessContext caller) {
        int addressId = Models.get(SiteDomainModel.class).getResolvedDatasource().inTransaction(() -> {
            told(project, hostname.trim().toLowerCase(Locale.ROOT), false);
            List<Row> sites = ProjectDoors.addressSitesOf(project);
            int siteId;
            if (!sites.isEmpty()) {
                siteId = sites.getFirst().get(SiteModel.ID);
                SiteOperationHandlers.createFirstDomain(siteId, hostname);
            } else {
                String name = String.valueOf((Object) project.get(ProjectModel.NAME));
                siteId = SiteOperationHandlers.createSite(new SiteWrites.CreateInput(name, hostname,
                    PanelUpstreamKind.ID.toString(), null, Map.of(PanelUpstreamKind.PROJECT.getName(),
                        project.get(ProjectModel.ID)), null, true, null, null, null), caller);
            }
            // The site's newest address is the one just made, as its model canonicalized the hostname.
            Row address = Objects.requireNonNull(Models.get(SiteDomainModel.class).find()
                .where(SiteDomainModel.SITE_ID.eq(siteId))
                .orderBy(SiteDomainModel.ID, SortOrder.DESC).first(), "the address was just made");
            return (int) address.get(SiteDomainModel.ID);
        });
        AddressWrites.order(addressId, null, caller);
    }

    /**
     * Takes the address from the project: its domain goes through the Domains list's own delete (ResourceWrites), the
     * one writer of an address's removal, so its route and quarantine follow as for any address; the address site and
     * the look it carries stay for a next address. The certificate made for it alone (add orders one) goes with it
     * through the Certificates list's own delete, since nothing it covers is served any more; one covering other names
     * too stays, and the answer says which.
     *
     * @return what was removed, in words: the address, and its certificate deleted or kept
     * @throws Violations on the host name when the project has no such address
     */
    static @NonNull Microcopy remove(@NonNull Row project, @NonNull String hostname, @NonNull AccessContext caller) {
        String asked = hostname.trim().toLowerCase(Locale.ROOT);
        Row address = null;
        for (Row domain : ProjectDoors.addressesOf(project)) {
            if (asked.equals(String.valueOf((Object) domain.get(SiteDomainModel.HOSTNAME)).toLowerCase(Locale.ROOT))) {
                address = domain;
            }
        }
        String projectName = String.valueOf((Object) project.get(ProjectModel.NAME));
        if (address == null) {
            throw Violations.ofField("hostname", hostname, HohenheimMicrocopy.PROJECT.of("project_address_unknown")
                .withArg("address", hostname).withArg("project", projectName));
        }
        String name = String.valueOf((Object) address.get(SiteDomainModel.HOSTNAME));
        told(project, name, true);
        Panel admin = Objects.requireNonNull(PanelRegistry.getBySlug(HohenheimSlugs.ADMIN), "the operator's panel");
        ResourceWrites.delete(admin, Objects.requireNonNull(CmsSupport.declaredRowEntry(admin, HohenheimSlugs.DOMAINS),
            "the operator's Domains"), address, caller);
        Microcopy said = HohenheimMicrocopy.PROJECT.of("project_address_removed").withArg("address", name)
            .withArg("project", projectName);
        // One read of the certificates; those naming the address, each said once, deleted or kept.
        for (Row certificate : Models.get(CertificateModel.class).find().all()) {
            List<String> names = CertificateCoverage.namesOf(certificate);
            if (!names.contains(asked)) {
                continue;
            }
            String certificateName = String.valueOf((Object) certificate.get(CertificateModel.NICE_NAME));
            List<String> others = new ArrayList<>(names);
            others.remove(asked);
            if (others.isEmpty()) {
                ResourceWrites.delete(admin, Objects.requireNonNull(CmsSupport.declaredRowEntry(admin,
                    HohenheimSlugs.CERTIFICATES), "the operator's Certificates"), certificate, caller);
                said = HohenheimMicrocopy.PROJECT.of("project_address_removed_certificate_deleted")
                    .withArg("said", said).withArg("certificate", certificateName);
            } else {
                said = HohenheimMicrocopy.PROJECT.of("project_address_removed_certificate_kept").withArg("said", said)
                    .withArg("certificate", certificateName).withArg("names", String.join(", ", others));
            }
        }
        return said;
    }

    /**
     * Tells the project's history that it was given the address or had it taken, first in the act, so the activity
     * line names the project and the address and is marked as this act.
     */
    private static void told(@NonNull Row project, @NonNull String hostname, boolean taken) {
        History.event(Models.get(ProjectModel.class), project.get(ProjectModel.ID),
            Change.fact(HohenheimActivityAction.PROJECT_ADDRESS_CHANGED, Map.of(HohenheimActivityAction.HOSTNAME_KEY,
                hostname, HohenheimActivityAction.TAKEN_KEY, taken)));
    }

    /** The address tab's row action that takes an address from its project. */
    private static @NonNull PanelAction<Address> removeAction() {
        return PanelAction.<Address, String>places(REMOVE, ActionPlacement.ROW,
                (request, said) -> CmsActionResult.refreshWithToast(Microcopy.literal(said)))
            .label(HohenheimMicrocopy.PROJECT.of("project_address_remove"))
            .icon(Icon.of("xmark"))
            .style(ActionStyle.DESTRUCTIVE)
            .confirmation(ConfirmationSpec.verb(HohenheimMicrocopy.PROJECT.of("project_address_remove"),
                HohenheimMicrocopy.PROJECT.of("project_address_remove_confirm"), ActionStyle.DESTRUCTIVE))
            .build();
    }

    /** The tab's Addresses card: the child list of the project's addresses, embedded by ProjectAddressPage. */
    static final ChildList<Row> ADDRESSES = ChildList.sections(HohenheimSlugs.Tab.ADDRESS,
        HohenheimMicrocopy.PROJECT.of("project_address_and_look"), HohenheimSlugs.PROJECT_ADDRESSES);

    /**
     * The tab's add field under its addresses, in place: the add, never its removal (an address's Remove is its row's),
     * over the tab's project.
     */
    static @NonNull PanelAction<Row> addAction() {
        return PanelAction.<Row, String>places(ADD, ActionPlacement.PAGE,
                (request, hostname) -> CmsActionResult.refreshWithToast(
                    HohenheimMicrocopy.PROJECT.of("project_address_added").withArg("address", hostname)))
            .fixed((project, request) -> Map.<String, @Nullable Object>of(REMOVE_ARGUMENT, false))
            .confirmation(ConfirmationSpec.builder().title(HohenheimMicrocopy.PROJECT.of("project_address_add"))
                .confirmLabel(HohenheimMicrocopy.PROJECT.of("project_address_add_confirm")).build())
            .selectedByRoute(project -> String.valueOf((Object) project.get(ProjectModel.ID)))
            .build();
    }

    /** The feed the address lists hear: a site, an address or a grant written. */
    private static final LiveFeed ADDRESSES_FEED = LiveFeed.of(AccessContext::actsAsPerson, SiteModel.MODEL_ID,
        SiteDomainModel.MODEL_ID, ProjectModel.MODEL_ID);

    /** @return the operator's list of a project's addresses, listed on the project's page and never in the sidebar */
    public static @NonNull PanelResource<Address> admin() {
        // The certificate line stands under each address (board FO135 Project-Address-Look), the Domains list's very
        // HTTPS cell: the column is the address's second line, never a column of its own, and as a second line it is
        // never cut while two lines hold it and wraps whole in a card (S5.7: "Works B..." cut in a two-column table at
        // 390 when it was a column beside the address).
        TableSpec<Address> table = TableSpec.<Address>builder()
            .column(ColumnSpec.fromField(HOSTNAME).subtext(HTTPS_COLUMN).build())
            .column(ColumnSpec.virtual(HTTPS_COLUMN, HohenheimMicrocopy.SITE_DOMAINS.of("https_column"))
                .renderer(HohenheimTemplateIds.CELL_STATE_LINE).hidden().build())
            .build();
        return PanelResource.builder(HohenheimIds.id("project_address"), HohenheimSlugs.PROJECT_ADDRESSES, ADDRESS)
            .label(HohenheimMicrocopy.PROJECT.of("project_addresses"))
            .recordLabel(HohenheimMicrocopy.PROJECT.of("project_address"))
            .icon(Icon.of("globe"))
            .showInNav(false)
            .standsUnder(HohenheimSlugs.PROJECTS)
            .parent(ResourceParent.<Address>of(HohenheimSlugs.PROJECTS, Address::projectId)
                .tab(HohenheimSlugs.Tab.ADDRESS))
            .form(ResourceForm.<Address>of(FormSpec.builder().add(HOSTNAME).build()).build())
            // Its HTTPS cell is drawn by the reads' page batch, the Domains list's very cell over facts read once for
            // the page (S3.3: the store's own cells only searched and sorted, so the column stood empty).
            .list(ResourceList.store(table, PAGES,
                    (projectKey, applied, access) -> PAGES.inMemory(applied, addressesOf(projectKey),
                        httpsCells(access), access), ADDRESSES_FEED)
                .chrome(ListChrome.MINIMAL).rowLink(ProjectAddressParts::domainPage)
                .computed(Objects.requireNonNull(table.column(HTTPS_COLUMN)),
                    (address, request) -> httpsCells(request.access()).cell(address,
                        Objects.requireNonNull(table.column(HTTPS_COLUMN))))
                .build())
            .reads(ResourceReads.<Address>typed(Address::key)
                .load((key, access) -> addressOf(key))
                .values(ProjectAddressParts::values).build()
                .title(address -> Microcopy.literal(address.hostname()))
                .pageBatch((addresses, access) -> httpsCells(access)))
            .actions(List.of(removeAction()))
            .build();
    }

    /** @return the addresses of the project the key names, none for a key naming no project */
    private static @NonNull List<Address> addressesOf(@NonNull Object projectKey) {
        Row project = Models.get(ProjectModel.class).findById(Integer.valueOf(String.valueOf(projectKey)));
        if (project == null) {
            return List.of();
        }
        int projectId = project.get(ProjectModel.ID);
        List<Address> addresses = new ArrayList<>();
        for (Row domain : ProjectDoors.addressesOf(project)) {
            addresses.add(new Address(String.valueOf((Object) domain.get(SiteDomainModel.ID)), projectId,
                String.valueOf((Object) domain.get(SiteDomainModel.HOSTNAME)), domain));
        }
        return addresses;
    }

    /** @return the address its domain's key names, null when it is no project's address */
    private static @Nullable Address addressOf(@NonNull String key) {
        Integer id;
        try {
            id = Integer.valueOf(key);
        } catch (NumberFormatException notAnAddress) {
            return null;
        }
        Row domain = Models.get(SiteDomainModel.class).findById(id);
        Row site = domain == null ? null : Models.get(SiteModel.class).findById(domain.get(SiteDomainModel.SITE_ID));
        Integer project = site == null || !PanelUpstreamKind.ID.toString().equals(site.get(SiteModel.UPSTREAM_KIND))
            ? null : PanelUpstreamKind.projectOf(site);
        return project == null ? null : new Address(key, project,
            String.valueOf((Object) domain.get(SiteDomainModel.HOSTNAME)), domain);
    }

    /**
     * The cells of a page of addresses: the name, and what HTTPS gives it in the Domains list's words, the working
     * names and the certificates read once for the page (an address site is never a TLS passthrough).
     */
    private static @NonNull CellMapper<Address> httpsCells(@NonNull AccessContext access) {
        Set<String> working = AppHealth.workingNames();
        Supplier<List<Row>> certificates = AppHealth.certificateRows(access);
        String panelSlug = CmsSupport.panelSlug(access.conduit());
        return (address, column) -> HTTPS_COLUMN.equals(column.name())
            ? DomainParts.certificateCell(address.domain(), false, working, certificates, access, panelSlug)
            : cell(address, column);
    }

    private static @NonNull Map<String, Object> values(@NonNull Address row) {
        return Map.of(HOSTNAME.getName(), row.hostname());
    }

    private static @Nullable Object cell(@NonNull Address row, @NonNull ColumnSpec column) {
        return values(row).get(column.name());
    }

    /** The address's own page, where its certificate and the rest of its settings are. */
    private static @Nullable RouteTarget domainPage(@NonNull Address row, @NonNull PanelRequest request) {
        return PartsReads.openRoute(request.panel(), SiteDomainModel.MODEL_ID, Integer.valueOf(row.key()),
            request.access());
    }
}
