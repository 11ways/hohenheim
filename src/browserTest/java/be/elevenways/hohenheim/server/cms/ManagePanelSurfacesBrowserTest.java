package be.elevenways.hohenheim.server.cms;

import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimParams;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.instance.ReadinessKind;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.task.UpdateSystemIpAddresses;
import be.elevenways.hohenheim.site.SiteOperations;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.cms.common.render.table.SynthesizedRowActions;
import be.elevenways.zenit.cms.common.resource.ListLane;
import be.elevenways.zenit.cms.test.support.PanelSurfaceComparer;
import be.elevenways.zenit.cms.test.support.PanelSurfaces;
import be.elevenways.zenit.cms.test.support.PlacedOperationMoves;
import be.elevenways.zenit.cms.test.support.SurfaceBaselines;
import be.elevenways.zenit.cms.test.support.SurfaceCase;
import be.elevenways.zenit.cms.test.support.TwinCorrespondence;
import be.elevenways.zenit.cms.test.support.SurfaceFact;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.microcopy.RegionChoices;
import be.elevenways.zenit.server.microcopy.ShippedCatalogs;
import be.elevenways.zenit.test.support.TestAccessContexts;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static be.elevenways.hohenheim.HohenheimSlugs.ADMIN;
import static be.elevenways.hohenheim.HohenheimSlugs.MANAGE;

/**
 * The slice-three entries' surfaces, admin and tenant twins, stored before the move and compared exactly after it;
 * each tenant twin against its admin twin through its explicit difference table: the
 * tenant panel offers exactly what it offers today.
 *
 * AIDEV-NOTE: the stored set ({@code /panel-surfaces/manage-slice-three.txt}) is today's behaviour, captured on the
 * stage 4 branch before SiteResource, SiteDomainResource and the template resources move onto parts (recaptured once
 * with the complete control, confirmation and destination facts, still before the move; re-pinned on 2026-11-26 for
 * the Files tab an own-files site offers and the static kind's own_files and storage settings, and on 2026-11-27 for
 * the Private paths a site's Sharing section lists and the settings a site's manager changes on /manage, nothing
 * else; the release kind's recorded facts struck from it on 2026-12-18 when they left the template forms); what
 * landed after it is declared, never stored ({@link #declareAdditions}); a failing
 * comparison is a changed /manage or /admin surface, never a file to refresh. A twin table entry states one
 * deliberate tenant difference; an unlisted difference fails closed.
 *
 * AIDEV-NOTE: the admin site cases carry no {@code instance_id} control although the page renders it: the site form
 * shows its instance pick only for the instance kind (SiteWrites.ADMIN_FORM's showWhen), as a conditional entry the
 * browser toggles, and the surface capture does not descend into conditional entries.
 */
class ManagePanelSurfacesBrowserTest extends HohenheimTestBase {

    private static final String PREFIX = "surfaces-";
    private static final String SITES = HohenheimSlugs.SITES;
    private static final String DOMAINS = "domains";
    private static final String TEMPLATES = HohenheimSlugs.INSTANCE_TEMPLATES;
    private static final String DEVICES = "instance-devices";
    /** The plain Select binding the device type control carries on both twins. */
    private static final String SELECT_BINDING = " binding=searchable:false,clearable:true,presentation:DEFAULT";
    /** The legacy state-dependent site switch the stored set carries, split into enable_site and disable_site. */
    private static final Identifier TOGGLE_SITE = Identifier.of("hohenheim", "toggle_site");

    private static String siteId;
    private static String disabledSiteId;
    private static String trashedSiteId;
    private static String domainId;
    private static String trashedDomainId;
    private static String approvedTemplateId;
    private static String unapprovedTemplateId;
    private static String instanceId;
    private static String diskId;
    private static String cdromId;
    private static String unknownDeviceId;
    private static AccessContext tenantView;
    private static AccessContext tenantConfig;
    private static AccessContext operator;
    private static AccessContext tenantOne;
    private static AccessContext tenantEmpty;

    @BeforeAll
    static void seed() throws Exception {
        freshSeededDatabase();
        UUID oneId = ApiSupport.user(PREFIX + "one@hohenheim.local", "Surfaces Tenant One");
        UUID emptyId = ApiSupport.user(PREFIX + "empty@hohenheim.local", "Surfaces Tenant Empty");
        int site = site(PREFIX + "site", true);
        siteId = String.valueOf(site);
        domainId = String.valueOf(domain(site, PREFIX + "site.surfaces.test"));
        int disabled = site(PREFIX + "disabled", false);
        disabledSiteId = String.valueOf(disabled);
        int trashed = site(PREFIX + "trashed", true);
        trashedSiteId = String.valueOf(trashed);
        trashedDomainId = String.valueOf(domain(trashed, PREFIX + "trashed.surfaces.test"));
        Row trashedRow = Models.get(SiteModel.class).findById(trashed);
        trashedRow.set(SiteModel.DELETED_AT, Now.instant());
        Models.get(SiteModel.class).save(trashedRow);
        approvedTemplateId = String.valueOf(template(PREFIX + "approved", true));
        unapprovedTemplateId = String.valueOf(template(PREFIX + "unapproved", false));
        RecordGrants.grant(GrantSubjectType.USER, oneId, SiteModel.MODEL_ID, site, HohenheimCapabilities.MANAGE, true);
        RecordGrants.grant(GrantSubjectType.USER, oneId, SiteModel.MODEL_ID, disabled, HohenheimCapabilities.MANAGE,
            true);
        UUID viewId = ApiSupport.user(PREFIX + "view@hohenheim.local", "Surfaces Instance Viewer");
        UUID configId = ApiSupport.user(PREFIX + "config@hohenheim.local", "Surfaces Instance Configurer");
        int instance = instance(PREFIX + "instance");
        instanceId = String.valueOf(instance);
        diskId = String.valueOf(device(instance, InstanceDeviceModel.TYPE_DISK, "data"));
        cdromId = String.valueOf(device(instance, InstanceDeviceModel.TYPE_CDROM, "install"));
        unknownDeviceId = String.valueOf(unknownDevice(instance));
        RecordGrants.grant(GrantSubjectType.USER, viewId, InstanceModel.MODEL_ID, instance, HohenheimCapabilities.VIEW,
            true);
        RecordGrants.grant(GrantSubjectType.USER, configId, InstanceModel.MODEL_ID, instance,
            HohenheimCapabilities.CONFIG, true);
        tenantView = access(new UserPrincipal(viewId, "Surfaces Instance Viewer"));
        tenantConfig = access(new UserPrincipal(configId, "Surfaces Instance Configurer"));
        operator = access(operatorPrincipal());
        tenantOne = access(new UserPrincipal(oneId, "Surfaces Tenant One"));
        tenantEmpty = access(new UserPrincipal(emptyId, "Surfaces Tenant Empty"));
    }

    @Test
    void theSliceThreeEntriesOfferWhatTheyOfferedBeforeTheMove() {
        // 0. Legacy row actions that became placed operations compare on the shared invoke route, every other fact of
        //    theirs exactly: the template approve and unapprove and the site clone keep their identities, and the one
        //    state-dependent site toggle became enable_site on the disabled fixture and disable_site on the enabled
        //    one. The site rollback applies to no fixture (a static site), so no stored case carries it. The
        //    site's synthesized delete is now its delete_site operation and its Trash's restore and purge core's
        //    archive operations, ONE on a row and MANY in the bulk bar (SiteParts), and a template's delete its
        //    canonical row delete operation (InstanceTemplateParts.DELETE), every fact but their identity and route
        //    compared exactly.
        assertThat((Boolean) Models.get(SiteModel.class).findById(Integer.parseInt(siteId)).get(SiteModel.ENABLED))
            .as("step 0: the site fixture is enabled").isTrue();
        assertThat((Boolean) Models.get(SiteModel.class).findById(Integer.parseInt(disabledSiteId))
            .get(SiteModel.ENABLED)).as("step 0: the disabled fixture is not").isFalse();
        SurfaceBaselines stored = SurfaceBaselines.load(ManagePanelSurfacesBrowserTest.class,
            "/panel-surfaces/manage-slice-three.txt").placedOperations(PlacedOperationMoves.of(
                HohenheimIds.id("approve_template"), HohenheimIds.id("unapprove_template"),
                SiteOperations.CLONE.id()).split(TOGGLE_SITE, Map.of(
                    ADMIN + "." + SITES + ".operator.site", SiteOperations.DISABLE.id(),
                    ADMIN + "." + SITES + ".operator.disabled", SiteOperations.ENABLE.id(),
                    MANAGE + "." + SITES + ".tenant-one.site", SiteOperations.DISABLE.id(),
                    MANAGE + "." + SITES + ".tenant-one.disabled", SiteOperations.ENABLE.id()))
                .synthesized(SITES, SynthesizedRowActions.DELETE, SiteWrites.DELETE.id())
                .synthesized(SITES, SynthesizedRowActions.RESTORE, SiteWrites.RESTORE.id(),
                    SiteWrites.RESTORE_MANY.id())
                .synthesized(SITES, SynthesizedRowActions.PURGE, SiteWrites.PURGE.id(), SiteWrites.PURGE_MANY.id())
                .synthesized(TEMPLATES, SynthesizedRowActions.DELETE, InstanceTemplateParts.DELETE.id()));
        declareAdditions(stored);

        // 1. The admin entries for the operator, record-less and on each record; a tenant is refused the panel.
        for (String entry : List.of(SITES, DOMAINS, TEMPLATES)) {
            stored.check(capture(SurfaceCase.of(ADMIN, entry, "operator", operator)));
            stored.check(capture(SurfaceCase.of(ADMIN, entry, "tenant-one", tenantOne)
                .refusedFor(ZenitRefusalReason.FORBIDDEN)));
        }
        stored.check(capture(SurfaceCase.of(ADMIN, SITES, "operator", operator)
            .onRecord(siteId, "site")));
        stored.check(capture(SurfaceCase.of(ADMIN, DOMAINS, "operator", operator)
            .onRecord(domainId, "domain")));
        stored.check(capture(SurfaceCase.of(ADMIN, TEMPLATES, "operator", operator)
            .onRecord(approvedTemplateId, "approved")));
        stored.check(capture(SurfaceCase.of(ADMIN, TEMPLATES, "operator", operator)
            .onRecord(unapprovedTemplateId, "unapproved")));
        // An enabled and a disabled site (the toggle's two states), the trash lane on a trashed site, a domain under
        // that trashed parent, the domain create form prefilled with its parent, and bulk selections per lane.
        stored.check(capture(SurfaceCase.of(ADMIN, SITES, "operator", operator)
            .onRecord(disabledSiteId, "disabled")));
        stored.check(capture(SurfaceCase.of(ADMIN, SITES, "operator", operator).inLane(ListLane.TRASH)));
        stored.check(capture(SurfaceCase.of(ADMIN, SITES, "operator", operator).inLane(ListLane.TRASH)
            .onRecord(trashedSiteId, "trashed").selecting(List.of(trashedSiteId), "sel")));
        stored.check(capture(SurfaceCase.of(ADMIN, SITES, "operator", operator)
            .selecting(List.of(siteId, disabledSiteId), "sel")));
        stored.check(capture(SurfaceCase.of(ADMIN, DOMAINS, "operator", operator)
            .onRecord(trashedDomainId, "trashed-parent")));
        stored.check(capture(SurfaceCase.of(ADMIN, DOMAINS, "operator", operator).named(ADMIN + "." + DOMAINS
            + ".operator.prefill").withParameter(HohenheimParams.SITE_ID_PREFILL.getName(), siteId)));
        stored.check(capture(SurfaceCase.of(ADMIN, DOMAINS, "operator", operator)
            .selecting(List.of(domainId, trashedDomainId), "sel")));
        stored.check(capture(SurfaceCase.of(ADMIN, TEMPLATES, "operator", operator)
            .selecting(List.of(approvedTemplateId, unapprovedTemplateId), "sel")));

        // 2. The /manage twins for a one-site tenant, record-less and on each record; the panel refuses a tenant
        //    holding nothing.
        for (String entry : List.of(SITES, DOMAINS, TEMPLATES)) {
            stored.check(capture(SurfaceCase.of(MANAGE, entry, "tenant-one", tenantOne)));
            stored.check(capture(SurfaceCase.of(MANAGE, entry, "tenant-empty", tenantEmpty)
                .refusedFor(ZenitRefusalReason.FORBIDDEN)));
        }
        stored.check(capture(SurfaceCase.of(MANAGE, SITES, "tenant-one", tenantOne)
            .onRecord(siteId, "site")));
        stored.check(capture(SurfaceCase.of(MANAGE, DOMAINS, "tenant-one", tenantOne)
            .onRecord(domainId, "domain")));
        stored.check(capture(SurfaceCase.of(MANAGE, TEMPLATES, "tenant-one", tenantOne)
            .onRecord(approvedTemplateId, "approved")));
        stored.check(capture(SurfaceCase.of(MANAGE, TEMPLATES, "tenant-one", tenantOne)
            .onRecord(unapprovedTemplateId, "unapproved")));
        stored.check(capture(SurfaceCase.of(MANAGE, SITES, "tenant-one", tenantOne)
            .onRecord(disabledSiteId, "disabled")));
        stored.check(capture(SurfaceCase.of(MANAGE, SITES, "tenant-one", tenantOne)
            .onRecord(trashedSiteId, "trashed")));
        stored.check(capture(SurfaceCase.of(MANAGE, SITES, "tenant-one", tenantOne)
            .selecting(List.of(siteId, disabledSiteId, trashedSiteId), "sel")));
        stored.check(capture(SurfaceCase.of(MANAGE, DOMAINS, "tenant-one", tenantOne).named(MANAGE + "." + DOMAINS
            + ".tenant-one.prefill").withParameter(HohenheimParams.SITE_ID_PREFILL.getName(), siteId)));
        stored.check(capture(SurfaceCase.of(MANAGE, DOMAINS, "tenant-one", tenantOne)
            .selecting(List.of(domainId, trashedDomainId), "sel")));
        stored.check(capture(SurfaceCase.of(MANAGE, TEMPLATES, "tenant-one", tenantOne)
            .selecting(List.of(approvedTemplateId, unapprovedTemplateId), "sel")));

        // 3. Each tenant twin against its admin twin on the same record, through its explicit difference table.
        List<AssertionError> twins = new ArrayList<>();
        twin(twins, stored, MANAGE + "." + SITES + ".tenant-one.site", ADMIN + "." + SITES + ".operator.site",
            () -> sitesTable());
        twin(twins, stored, MANAGE + "." + SITES + ".tenant-one.disabled", ADMIN + "." + SITES + ".operator.disabled",
            () -> sitesTable());
        twin(twins, stored, MANAGE + "." + DOMAINS + ".tenant-one.domain", ADMIN + "." + DOMAINS + ".operator.domain",
            () -> domainsTable());
        twin(twins, stored, MANAGE + "." + TEMPLATES + ".tenant-one.approved",
            ADMIN + "." + TEMPLATES + ".operator.approved", () -> templatesTable());

        // 4. Every stored case matched exactly, and every twin difference is listed.
        List<String> failures = new ArrayList<>();
        try {
            stored.finish();
        } catch (AssertionError mismatch) {
            failures.add(mismatch.getMessage());
        }
        twins.forEach(twin -> failures.add(twin.getMessage()));
        if (!failures.isEmpty()) {
            throw new AssertionError(String.join("\n\n", failures));
        }
    }

    /** The domain list's check columns, in the order the Addresses list shows them (board FO147 screen 1). */
    private static final List<String> OUTSIDE_COLUMNS = List.of("outside_recent", "outside_answer", "outside_share");

    /** The rest of a number setting's control line. */
    private static final String NUMBER = " kind=zenitforms:control/number input=number required=false readonly=false"
        + " options= binding=";

    /** The rest of a duration setting's control line. */
    private static final String DURATION = " kind=zenitforms:control/duration input=number required=false"
        + " readonly=false options= binding=";

    /** The rest of a switch setting's control line. */
    private static final String SWITCH = " kind=zenitforms:control/boolean input=toggle required=false"
        + " readonly=false options= binding=";

    /** The limits on one visitor an address's settings offer, in their order, each at its place in the form. */
    private static final List<String> VISITOR_LIMITS = List.of("limit_at_once at=%d" + NUMBER,
        "limit_per_minute at=%d" + NUMBER, "crawler_limit_at_once at=%d" + NUMBER,
        "crawler_limit_per_minute at=%d" + NUMBER, "stricter_countries at=%d" + countries(),
        "refused_countries at=%d" + countries(), "uncounted_until at=%d kind=zenitforms:control/datetime input=datetime"
            + " required=false readonly=false options= binding=");

    /** The rest of the control line of a list of countries: every one a reader may pick, by name in his language. */
    private static String countries() {
        return " kind=zenitforms:form/array input=text required=false readonly=false options="
            + String.join(",", RegionChoices.offered(TestAccessContexts.allAllowedReading(
                LocaleChain.ofTags("en"), ShippedCatalogs.shared())).stream()
                .map(FieldOption::value).toList()) + " binding=min:0,max:-1,tags:false,closed:true";
    }

    /** Where {@link #VISITOR_LIMITS} start in the make form of each kind of address that has them. */
    private static final Map<String, Integer> VISITOR_LIMITS_AT = Map.of("hohenheim:address", 14,
        "hohenheim:dev_namespace", 1, "hohenheim:instance", 7, "hohenheim:static", 14);

    /**
     * The settings other waves added to the template forms' kinds, by variant: guest options, pools, imports, the
     * start order (start_order, start_wait_seconds), a container's swap limit and declared capabilities, a machine's
     * TPM and its guest drivers, a system container's published ports, who may reach a machine (only_listed,
     * listed_ports), an app's task sandboxes with the operator's allowance, its computers and shared folders with
     * theirs, a system container's bounded command (process_limit, isolated_ids), an application run as its own user
     * (runs_as_own_user; its release's run_user is a recorded fact, in no form) and the shared memory and the process
     * limit of a container, an application, its release and a workspace, and whether those three's backups copy them
     * while they run (backup_while_running, never a release's). The VPN's way in is a new kind with no stored
     * sibling, so its controls are stored facts.
     */
    private static final Map<String, List<String>> KIND_SETTINGS = Map.of(
        "hohenheim:application", List.of("runs_as_own_user at=22" + SWITCH, "start_order at=32" + NUMBER,
            "start_wait_seconds at=33" + DURATION, "sandboxes at=34" + NUMBER, "sandbox_memory_mb at=35" + NUMBER,
            "sandbox_images at=36 kind=zenitforms:control/string input=text required=false readonly=false options="
                + " binding=",
            "sandboxes_allowed at=37" + NUMBER, "sandbox_memory_allowed_mb at=38" + NUMBER,
            "computers_allowed at=39" + NUMBER, "computer_memory_allowed_mb at=40" + NUMBER,
            "computer_disk_allowed_gb at=41" + NUMBER, "computer_disk_largest_gb at=42" + NUMBER,
            "computer_images_allowed at=43 kind=zenitforms:control/string input=text required=false readonly=false"
                + " options= binding=",
            "sandbox_networks_allowed at=44 kind=zenitforms:control/string input=text required=false readonly=false"
                + " options= binding=",
            "folder_allowed_mb at=45" + NUMBER, "folder_largest_mb at=46" + NUMBER, "shm_size_mb at=47" + NUMBER,
            "process_limit at=48" + NUMBER,
            "backup_while_running at=49" + SWITCH),
        "hohenheim:database_container", List.of("connection_limit at=8" + NUMBER, "cache_mb at=9" + NUMBER),
        "hohenheim:release", List.of("shm_size_mb at=14" + NUMBER, "process_limit at=15" + NUMBER),
        "hohenheim:docker_container", List.of("swap_limit_mb at=18" + NUMBER, "start_order at=19" + NUMBER,
            "start_wait_seconds at=20" + DURATION, "capabilities at=21 kind=zenitforms:form/array input=text"
                + " required=false readonly=false options=" + String.join(",", ContainerHardening.DECLARABLE.keySet())
                + " binding=min:0,max:-1,tags:true,closed:false", "shm_size_mb at=22" + NUMBER,
            "process_limit at=23" + NUMBER, "backup_while_running at=24" + SWITCH),
        "hohenheim:static_site", List.of("start_order at=18" + NUMBER, "start_wait_seconds at=19" + DURATION),
        "hohenheim:system_container", List.of(
            "nesting at=9" + SWITCH,
            "network_mode at=10 kind=zenitforms:form/select input=select required=false readonly=false"
                + " options=hidden,local_network binding=searchable:false,clearable:false,presentation:DEFAULT",
            "mac_address at=11 kind=zenitforms:control/string input=text required=false readonly=false options="
                + " binding=",
            "only_listed at=12" + SWITCH,
            "listed_ports at=13 kind=zenitforms:form/key-value input=text required=false readonly=false options="
                + " binding=",
            "storage_pool at=14 kind=zenitforms:control/string input=text required=false readonly=false options="
                + " binding=",
            "swap_limit_mb at=15" + NUMBER, "start_order at=16" + NUMBER, "start_wait_seconds at=17" + DURATION,
            "published_ports at=18 kind=zenitforms:form/key-value input=text required=false readonly=false options="
                + " binding=",
            "srv_service at=19 kind=zenitforms:control/string input=text required=false readonly=false options="
                + " binding=",
            "game_package at=20 kind=zenitforms:control/text input=multiline required=false readonly=false options="
                + " binding=",
            "process_limit at=21" + NUMBER, "isolated_ids at=22" + SWITCH),
        "hohenheim:vm", List.of(
            "mac_address at=14 kind=zenitforms:control/string input=text required=false readonly=false options="
                + " binding=",
            "only_listed at=15" + SWITCH,
            "listed_ports at=16 kind=zenitforms:form/key-value input=text required=false readonly=false options="
                + " binding=",
            "storage_pool at=17 kind=zenitforms:control/string input=text required=false readonly=false options="
                + " binding=",
            "legacy_bios at=18" + SWITCH,
            "tpm at=19" + SWITCH,
            "guest_drivers at=20 kind=zenitforms:form/select input=select required=false readonly=false"
                + " options=virtio,standard binding=searchable:false,clearable:false,presentation:DEFAULT",
            "guest_system at=21 kind=zenitforms:form/select input=select required=false readonly=false"
                + " options=unstated,windows binding=searchable:false,clearable:false,presentation:DEFAULT",
            "start_order at=22" + NUMBER, "start_wait_seconds at=23" + DURATION),
        "hohenheim:workspace", List.of(
            "storage_pool at=21 kind=zenitforms:control/string input=text required=false readonly=false options="
                + " binding=",
            "start_order at=22" + NUMBER, "start_wait_seconds at=23" + DURATION, "shm_size_mb at=24" + NUMBER,
            "process_limit at=25" + NUMBER, "backup_while_running at=26" + SWITCH));

    /**
     * Declares what the slice-three entries gained since the set was stored, each for what it is.
     *
     * AIDEV-NOTE: never a recapture: the Addresses list's three check columns, its Uptime tab and Watch something
     * elsewhere (waves K5 to K7, board FO147), an own address's slow limit (K6), and the settings and the imported
     * image origin the guest-option, pool, import and capability waves gave the machine kinds' template forms.
     * Changed controls no addition declares are edited in place in the stored set: the stack service kind's
     * capabilities (chips over the allow-list, CapabilitiesField), every boolean drawn as a switch since zenit-forms
     * made that the default, the kind choice that gained the VPN's way in and the place other computers back up to,
     * and those two kinds' own controls. A control that
     * left a form is struck from the stored set in place, its later siblings one position up: the release kind's
     * recorded facts (built_image_id, image_ref, source_fingerprint) are its read, in no form. The test kind
     * FakeDeviceDaemon.Kind once leaked into the kind choice here; it is package-private again, so no declaration
     * covers it and a leak fails this test.
     */
    private static void declareAdditions(SurfaceBaselines stored) {
        List<String> adminDomains = List.of(ADMIN + "." + DOMAINS + ".operator", ADMIN + "." + DOMAINS
            + ".operator.domain", ADMIN + "." + DOMAINS + ".operator.prefill", ADMIN + "." + DOMAINS + ".operator.sel",
            ADMIN + "." + DOMAINS + ".operator.trashed-parent");
        List<String> manageDomains = List.of(MANAGE + "." + DOMAINS + ".tenant-one", MANAGE + "." + DOMAINS
            + ".tenant-one.domain", MANAGE + "." + DOMAINS + ".tenant-one.prefill", MANAGE + "." + DOMAINS
            + ".tenant-one.sel");
        for (String domains : adminDomains) {
            stored.addedTab(domains, SurfaceFact.parse("tab uptime at=0 landing=false view=false"))
                .addedControl(domains, SurfaceFact.parse("control CREATE%20slow_millis at=6"
                    + " kind=zenitforms:control/number input=number required=false readonly=false options= binding="));
        }
        stored.addedControl(ADMIN + "." + DOMAINS + ".operator.domain", SurfaceFact.parse("control EDIT%20slow_millis"
            + " at=6 kind=zenitforms:control/number input=number required=false readonly=false options= binding="));
        for (String domains : List.of(ADMIN + "." + DOMAINS + ".operator", ADMIN + "." + DOMAINS + ".operator.prefill",
                ADMIN + "." + DOMAINS + ".operator.sel", ADMIN + "." + DOMAINS + ".operator.domain",
                ADMIN + "." + DOMAINS + ".operator.trashed-parent")) {
            stored.addedHeader(domains, SurfaceFact.parse("header hohenheim:create_watched_thing at=0 verb=invoke"
                + " band=inline style=DEFAULT disabled= confirm=style:PRIMARY,title:create_watched_thing%252Cscope%3D"
                + "hohenheim,body:,confirm:watch_confirm%252Cscope%3Doutside_check,cancel:cancel%252Cscope%3Dcms"
                + "%25252Ctarget%3Daction,typed:,input:true target=/{panel}/{entry}/invoke/"
                + "hohenheim.create_watched_thing"));
        }
        for (String domains : concat(adminDomains, manageDomains)) {
            for (int at = 0; at < OUTSIDE_COLUMNS.size(); at++) {
                stored.addedColumn(domains, SurfaceFact.parse("column " + OUTSIDE_COLUMNS.get(at) + " at=" + (6 + at)
                    + " shown=true hidden=false sortable=false filterable=false copyable=false subtext="
                    + " relation=false"));
            }
        }
        // An address of its own moves to another server, as an app does: its Move tab before Versions. And its own
        // files are backed up: a Backups tab after the hostnames, which a record shows once it has own files.
        String sites = ADMIN + "." + SITES + ".operator";
        for (String site : List.of(sites, sites + ".sel", sites + ".trash")) {
            stored.addedTab(site, SurfaceFact.parse("tab backups at=3 landing=false view=false"))
                .addedTab(site, SurfaceFact.parse("tab migrate at=9 landing=false view=false"));
        }
        for (String site : List.of(sites + ".site", sites + ".disabled", sites + ".trash.trashed.sel")) {
            stored.addedTab(site, SurfaceFact.parse("tab migrate at=6 landing=false view=false"));
        }
        // An address limits what one visitor asks of it, and may count nothing for a while: the same settings of every
        // kind that answers requests.
        String trashed = sites + ".trash.trashed.sel";
        for (String form : List.of(sites, sites + ".sel", sites + ".trash", sites + ".site", sites + ".disabled",
                trashed)) {
            boolean edited = List.of(sites + ".site", sites + ".disabled", trashed).contains(form);
            for (String view : edited ? List.of("CREATE", "EDIT") : List.of("CREATE")) {
                // Where a static address's own files are backed up to, before its folder.
                String backups = "control " + view + "%20settings[hohenheim:static]/settings.";
                String writable = " readonly=" + (view.equals("EDIT") && form.equals(trashed));
                stored.addedControl(form, SurfaceFact.parse(backups + "backup_storage at=3 kind=zenitforms:form/select"
                        + " input=text required=false" + writable + " options=hohenheim-site-files"
                        + " binding=searchable:false,clearable:true,presentation:DEFAULT"))
                    .addedControl(form, SurfaceFact.parse(backups + "backup_not_needed at=4"
                        + SWITCH.replace(" readonly=false", writable)));
                VISITOR_LIMITS_AT.forEach((kind, from) -> {
                    // The edit form of a kind with fields of its own before them has one field more there.
                    int first = view.equals("EDIT") && from > 1 ? from + 1 : from;
                    // A trashed address is read only.
                    boolean closed = view.equals("EDIT") && form.equals(trashed);
                    for (int at = 0; at < VISITOR_LIMITS.size(); at++) {
                        String limit = VISITOR_LIMITS.get(at).formatted(first + at);
                        stored.addedControl(form, SurfaceFact.parse("control " + view + "%20settings[" + kind
                            + "]/settings." + (closed ? limit.replace("readonly=false", "readonly=true") : limit)));
                    }
                });
            }
        }
        String templates = ADMIN + "." + TEMPLATES + ".operator";
        for (String form : List.of(templates, templates + ".approved", templates + ".unapproved",
                templates + ".sel")) {
            List<String> views = form.equals(templates) || form.endsWith(".sel") ? List.of("CREATE")
                : List.of("CREATE", "EDIT");
            for (String view : views) {
                for (String kind : List.of("hohenheim:system_container", "hohenheim:vm")) {
                    stored.addedOption(form, view + " settings[" + kind + "]/settings.image_origin", "imported");
                }
                KIND_SETTINGS.forEach((kind, settings) -> settings.forEach(setting -> stored.addedControl(form,
                    SurfaceFact.parse("control " + view + "%20settings[" + kind + "]/settings." + setting))));
            }
        }
    }

    private static List<String> concat(List<String> first, List<String> second) {
        List<String> both = new ArrayList<>(first);
        both.addAll(second);
        return both;
    }

    /**
     * A capture whose domain listen_on Select writes the host's own addresses as one element: no stored set can pin
     * them, while any other choice it offers stays compared.
     */
    private static PanelSurfaces capture(SurfaceCase fixture) {
        SurfaceCase keyed = fixture.hostOptions("listen_on", UpdateSystemIpAddresses.getLocalAddresses());
        // Every generated fixture id at the bindings a destination carries it (an entry's key segment, a query
        // parameter), so a stored capture pins it across runs while every other value stays literal.
        if (DEVICES.equals(fixture.entrySlug())) {
            keyed = keyed.key(DEVICES, "disk", diskId).key(DEVICES, "cdrom", cdromId)
                .key(DEVICES, "unknown_device", unknownDeviceId).key(HohenheimSlugs.INSTANCES, "instance", instanceId)
                .key("parent", "instance", instanceId).key("instance_id", "instance", instanceId);
        } else {
            keyed = keyed.key(SITES, "site", siteId).key(SITES, "disabled_site", disabledSiteId)
                .key(SITES, "trashed_site", trashedSiteId).key(DOMAINS, "domain", domainId)
                .key(DOMAINS, "trashed_domain", trashedDomainId).key(TEMPLATES, "approved_template", approvedTemplateId)
                .key(TEMPLATES, "unapproved_template", unapprovedTemplateId)
                .key("site_id", "site", siteId).key("parent", "site", siteId)
                .key("template", "approved_template", approvedTemplateId)
                .key("template", "unapproved_template", unapprovedTemplateId);
        }
        return PanelSurfaces.capture(keyed);
    }

    @Test
    void theInstanceDeviceTwinsOfferWhatTheyOfferedBeforeTheMove() {
        // The stored surfaces are the twins as they stand since a server's devices are given to apps: the detach is
        // the device funnel's own detach_device row on both, and the operator's type Select offers the given kinds.
        SurfaceBaselines stored = SurfaceBaselines.load(ManagePanelSurfacesBrowserTest.class,
                "/panel-surfaces/manage-instance-devices.txt");
        Map<String, String> devices = Map.of("disk", diskId, "cdrom", cdromId, "unknown", unknownDeviceId);

        // 1. The admin device entry and its tenant twin, for a VIEW-only and a CONFIG delegate of the instance, on a
        //    known, an operator-only and an unknown device type.
        stored.check(capture(SurfaceCase.of(ADMIN, DEVICES, "operator", operator)));
        stored.check(capture(SurfaceCase.of(MANAGE, DEVICES, "tenant-view", tenantView)));
        stored.check(capture(SurfaceCase.of(MANAGE, DEVICES, "tenant-config", tenantConfig)));
        for (String type : List.of("disk", "cdrom", "unknown")) {
            stored.check(capture(SurfaceCase.of(ADMIN, DEVICES, "operator", operator)
                .onRecord(devices.get(type), type)));
            stored.check(capture(SurfaceCase.of(MANAGE, DEVICES, "tenant-view", tenantView)
                .onRecord(devices.get(type), type)));
            stored.check(capture(SurfaceCase.of(MANAGE, DEVICES, "tenant-config", tenantConfig)
                .onRecord(devices.get(type), type)));
        }

        // 2. The CONFIG delegate's twin against the admin's, per device type, through the one difference table.
        List<AssertionError> twins = new ArrayList<>();
        for (String type : List.of("disk", "cdrom", "unknown")) {
            twin(twins, stored, MANAGE + "." + DEVICES + ".tenant-config." + type,
                ADMIN + "." + DEVICES + ".operator." + type, () -> devicesTable(type));
        }

        // 3. Every stored case matched exactly, and every twin difference is listed.
        List<String> failures = new ArrayList<>();
        try {
            stored.finish();
        } catch (AssertionError mismatch) {
            failures.add(mismatch.getMessage());
        }
        twins.forEach(twin -> failures.add(twin.getMessage()));
        if (!failures.isEmpty()) {
            throw new AssertionError(String.join("\n\n", failures));
        }
    }

    /**
     * The /manage device twin's deliberate differences from the admin device resource on one device's record.
     *
     * AIDEV-NOTE: install media is operator-only, so the tenant's type Select never offers cdrom, except as the
     * stored value of a device already carrying it; an unknown stored type stays offered as itself on both sides.
     * A server's own devices (graphics card, card, USB device, drive, device file) are given by an operator only,
     * so the tenant's type Select never offers those kinds either: its Select is its own on every record.
     */
    private static TwinCorrespondence devicesTable(String type) {
        TwinCorrespondence table = TwinCorrespondence.between(MANAGE + "/" + DEVICES, ADMIN + "/" + DEVICES)
            .own("control CREATE%20type kind=zenitforms:form/select input=select required=false readonly=false"
                + " options=disk,nic" + SELECT_BINDING);
        return switch (type) {
            case "disk" -> table
                .own("control EDIT%20type kind=zenitforms:form/select input=select required=false readonly=false"
                    + " options=disk,nic" + SELECT_BINDING);
            case "unknown" -> table.own("control EDIT%20type kind=zenitforms:form/select input=select"
                + " required=false readonly=false options=disk,nic,floppy" + SELECT_BINDING);
            case "cdrom" -> table.own("control EDIT%20type kind=zenitforms:form/select input=select"
                + " required=false readonly=false options=disk,nic,cdrom" + SELECT_BINDING);
            default -> throw new IllegalArgumentException("No device fixture " + type);
        };
    }

    /** A twin comparison whose failure, or whose table refusing a stale line, joins the run's failures. */
    private static void twin(List<AssertionError> twins, SurfaceBaselines stored, String tenantCase,
                             String adminCase, Supplier<TwinCorrespondence> table) {
        try {
            PanelSurfaceComparer.assertNarrower(stored.captured(tenantCase), stored.captured(adminCase), table.get());
        } catch (AssertionError difference) {
            twins.add(difference);
        } catch (IllegalArgumentException stale) {
            twins.add(new AssertionError("Twin " + tenantCase + " table: " + stale.getMessage(), stale));
        }
    }

    /** The /manage site twin's deliberate differences from the admin site resource. */
    private static TwinCorrespondence sitesTable() {
        return TwinCorrespondence.between(MANAGE + "/" + SITES, ADMIN + "/" + SITES)
            // ListChrome.MINIMAL, no trash on /manage.
            .own("chrome - views=false advanced=false search=true columns=false rail=false selection=false"
                + " export=false trash=false tree=false searchable=true")
            // Its own plain name column (no slug subtext, no filter) and a shown enabled column.
            .own("column name shown=true hidden=false sortable=false filterable=false copyable=false subtext="
                + " relation=false")
            .own("column enabled shown=true hidden=false sortable=false filterable=false copyable=false subtext="
                + " relation=false")
            // The kind is the operator's: read on /manage, so the settings drawn are the site's own kind's.
            .own("control EDIT%20upstream_kind kind=zenitforms:form/select input=select required=false readonly=true"
                + " options=hohenheim:address,hohenheim:dev_namespace,hohenheim:instance,hohenheim:panel,"
                + "hohenheim:redirect,"
                + "hohenheim:static,hohenheim:stream,hohenheim:tls_passthrough"
                + " binding=searchable:false,clearable:false,presentation:CARDS");
    }

    /** The /manage domain twin's deliberate differences from the admin domain resource. */
    private static TwinCorrespondence domainsTable() {
        return TwinCorrespondence.between(MANAGE + "/" + DOMAINS, ADMIN + "/" + DOMAINS);
    }

    /** The /manage template twin's deliberate differences from the admin template resource. */
    private static TwinCorrespondence templatesTable() {
        return TwinCorrespondence.between(MANAGE + "/" + TEMPLATES, ADMIN + "/" + TEMPLATES)
            // Its own list: name with a description subtext, a hidden description source and a shown version.
            .own("column name shown=true hidden=false sortable=false filterable=false copyable=false"
                + " subtext=description relation=false")
            .own("column description shown=false hidden=true sortable=false filterable=false copyable=false subtext="
                + " relation=false")
            .own("column version shown=true hidden=false sortable=false filterable=false copyable=false subtext="
                + " relation=false")
            // A tenant reads an approved template's form; it never edits it.
            .own("control EDIT%20name kind=zenitforms:control/string input=text required=true readonly=true options="
                + " binding=")
            .own("control EDIT%20description kind=zenitforms:control/text input=multiline required=false"
                + " readonly=true options= binding=")
            .own("control EDIT%20version kind=zenitforms:control/number input=number required=false readonly=true"
                + " options= binding=");
    }

    private static AccessContext access(UserPrincipal principal) {
        return AccessContext.of(TenantConduits.stubFor(principal));
    }

    private static UserPrincipal operatorPrincipal() {
        Row admin = Models.get(UserModel.class).find().where(UserModel.EMAIL.eq("test@hohenheim.local")).first();
        return new UserPrincipal(admin.get(UserModel.ID), "Test Admin");
    }

    private static int site(String slug, boolean enabled) {
        Model sites = Models.get(SiteModel.class);
        Row row = sites.createEmptyRow();
        row.set(SiteModel.NAME, slug);
        row.set(SiteModel.SLUG, slug);
        row.set(SiteModel.UPSTREAM_KIND, "hohenheim:static");
        row.set(SiteModel.SETTINGS, Map.of("root_path", "/tmp"));
        row.set(SiteModel.STATUS, "active");
        row.set(SiteModel.ENABLED, enabled);
        sites.save(row);
        return row.get(SiteModel.ID);
    }

    private static int domain(int site, String hostname) {
        Model domains = Models.get(SiteDomainModel.class);
        Row row = domains.createEmptyRow();
        row.set(SiteDomainModel.SITE_ID, site);
        row.set(SiteDomainModel.HOSTNAME, hostname);
        row.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
        row.set(SiteDomainModel.FORCE_SSL, false);
        domains.save(row);
        return row.get(SiteDomainModel.ID);
    }

    private static int instance(String name) {
        Model instances = Models.get(InstanceModel.class);
        Row row = instances.createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(
            Map.of("image", "alpine", "tag", "latest", "command", "sleep 300")));
        row.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
        instances.save(row);
        return row.get(InstanceModel.ID);
    }

    private static int device(int instance, String type, String name) {
        Model devices = Models.get(InstanceDeviceModel.class);
        Row row = devices.createEmptyRow();
        row.set(InstanceDeviceModel.INSTANCE_ID, instance);
        row.set(InstanceDeviceModel.TYPE, type);
        row.set(InstanceDeviceModel.NAME, name);
        if (InstanceDeviceModel.TYPE_CDROM.equals(type)) {
            row.set(InstanceDeviceModel.SOURCE_MEDIA, "install-media.iso");
        } else {
            row.set(InstanceDeviceModel.SIZE_GB, 1);
        }
        devices.save(row);
        return row.get(InstanceDeviceModel.ID);
    }

    /** A device row whose stored type no DeviceType declares: the write path refuses one, so it is stored raw. */
    private static int unknownDevice(int instance) {
        int id = device(instance, InstanceDeviceModel.TYPE_NIC, "legacy");
        Models.get(InstanceDeviceModel.class).find().where(InstanceDeviceModel.ID.eq(id))
            .assign(InstanceDeviceModel.TYPE, "floppy").updateAll();
        return id;
    }

    private static int template(String name, boolean approved) {
        Model templates = Models.get(InstanceTemplateModel.class);
        Row row = templates.createEmptyRow();
        row.set(InstanceTemplateModel.NAME, name);
        row.set(InstanceTemplateModel.DESCRIPTION, "surfaces fixture");
        row.set(InstanceTemplateModel.KIND, "hohenheim:docker_container");
        row.set(InstanceTemplateModel.VERSION, 1);
        row.set(InstanceTemplateModel.READINESS_KIND, ReadinessKind.CONSOLE_LINE.token());
        row.set(InstanceTemplateModel.READINESS_LINE, "ready");
        row.set(InstanceTemplateModel.STOP_COMMAND, "stop");
        if (approved) {
            row.set(InstanceTemplateModel.APPROVED_AT, Now.instant());
        }
        templates.save(row);
        return row.get(InstanceTemplateModel.ID);
    }
}
