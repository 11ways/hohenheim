package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.common.data.RecordSource;
import be.elevenways.zenit.common.data.RecordSourceRegistry;
import be.elevenways.zenit.common.data.RowScope;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.QueryBuilder;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.security.AccessContext;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The /manage list and the record source over the same model read ONE scope
 * ({@link TenantScopes}), so a picker can never name a row the list hides.
 *
 * AIDEV-NOTE: the two used to be spelled separately and had drifted -- the instance source
 * offered product-tier GENERATED instances the /manage list hid, and the domain source listed
 * the domains of soft-deleted sites. This compares the two READS row for row, for a tenant
 * and for an operator, over every model the panel projects through both faces.
 *
 * AIDEV-NOTE: a model whose list READS wider than its pickers may USE declares that as a correspondence here
 * ({@link Projection#picking}): the picker then reads exactly the declared scope, and never a row the list hides.
 * Addresses are the one such model (decision 2026-10-15): the list reads what the tenant may view, the picker offers
 * only the addresses of the sites it manages.
 */
class ManageScopeParityTest extends HohenheimTestBase {

    private static final String PREFIX = "scope-parity-";

    private static UUID tenantId;
    private static int authoredInstanceId;
    private static int generatedInstanceId;
    private static int deletedSiteDomainId;
    private static int liveSiteDomainId;
    private static int servingSiteId;
    private static int servedDomainId;

    @BeforeAll
    static void seed() {
        tenantId = ApiSupport.user(PREFIX + "tenant@hohenheim.local", "Scope Parity Tenant");

        authoredInstanceId = instance(PREFIX + "authored");
        int[] generated = new int[1];
        OwnedInstances.inScopeUnchecked("site", SiteModel.MODEL_ID, 434343,
            () -> generated[0] = instance(PREFIX + "generated"));
        generatedInstanceId = generated[0];
        // The tenant holds view on BOTH, so the only thing that can keep the generated row
        // out of either read is the scope's own base -- which is the claim.
        RecordGrants.grant(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID,
            authoredInstanceId, HohenheimCapabilities.VIEW, true);
        RecordGrants.grant(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID,
            generatedInstanceId, HohenheimCapabilities.VIEW, true);

        int liveSite = site(PREFIX + "live", false);
        int deletedSite = site(PREFIX + "deleted", true);
        liveSiteDomainId = domain(liveSite, PREFIX + "live.parity.test");
        deletedSiteDomainId = domain(deletedSite, PREFIX + "deleted.parity.test");
        RecordGrants.grant(GrantSubjectType.USER, tenantId, SiteModel.MODEL_ID, liveSite,
            HohenheimCapabilities.MANAGE, true);

        // The site serving the authored instance, on which the tenant holds NOTHING (the Starfleet shape: a grant on
        // the instance alone).
        servingSiteId = site(PREFIX + "serving", false);
        Model sites = Models.get(SiteModel.class);
        Row serving = sites.findById(servingSiteId);
        serving.set(SiteModel.UPSTREAM_KIND, "hohenheim:instance");
        serving.set(SiteModel.SETTINGS, Map.of());
        serving.set(SiteModel.INSTANCE_ID, authoredInstanceId);
        sites.save(serving);
        servedDomainId = domain(servingSiteId, PREFIX + "served.parity.test");
    }

    @Test
    void theManageListAndItsPickerSourceReadTheSameRows() {
        AccessContext tenant = AccessContext.of(TenantConduits.stubFor(
            new UserPrincipal(tenantId, "Scope Parity Tenant")));
        AccessContext operator = AccessContext.of(TenantConduits.stubFor(operatorPrincipal()));

        // 1. The instance pair, as the tenant: the authored instance is in both reads and the
        //    generated one -- granted just the same -- is in neither.
        Projection instances = Projection.of(InstanceParts.manage());
        Set<Object> listed = resourceIds(instances, tenant);
        Set<Object> picked = sourceIds(instances, tenant);
        assertThat(listed)
            .as("step 1: the /manage instance list shows the authored instance")
            .contains(authoredInstanceId)
            .doesNotContain(generatedInstanceId);
        assertThat(picked)
            .as("step 1: the instance picker source no longer offers a generated instance")
            .contains(authoredInstanceId)
            .doesNotContain(generatedInstanceId);

        // 2. The domain pair, as the operator (whose walk is unconstrained, so only the
        //    scope's BASE can drop a row): a soft-deleted site's domain is in neither read.
        Projection domains = Projection.of(DomainParts.manage()).picking(TenantScopes.MANAGED_DOMAINS);
        assertThat(resourceIds(domains, operator))
            .as("step 2: the /manage domain list hides a soft-deleted site's domain")
            .contains(liveSiteDomainId)
            .doesNotContain(deletedSiteDomainId);
        assertThat(sourceIds(domains, operator))
            .as("step 2: and the domain source now hides it too")
            .contains(liveSiteDomainId)
            .doesNotContain(deletedSiteDomainId);

        // 2b. The address pair, as the tenant: the list reads the address of the site serving the app it views, the
        //     picker offers only the address of the site it manages.
        assertThat(resourceIds(domains, tenant))
            .as("step 2b: the tenant's Addresses list reads its app's address and its own site's")
            .contains(liveSiteDomainId, servedDomainId)
            .doesNotContain(deletedSiteDomainId);
        assertThat(sourceIds(domains, tenant))
            .as("step 2b: the address picker offers only the address of the site the tenant manages")
            .contains(liveSiteDomainId)
            .doesNotContain(servedDomainId, deletedSiteDomainId);

        // 3. Every model the panel projects through BOTH a list and a source: the source reads the declared picker
        //    scope (the list's own unless a correspondence says otherwise) and never a row the list hides, for the
        //    tenant and for the operator.
        List<Projection> paired = List.of(Projection.of(SiteParts.manage()), domains,
            Projection.of(InstanceParts.manage()), Projection.of(CertificateParts.manage()),
            Projection.of(ProtectedPathParts.manage()), Projection.of(ManageDnsRecordParts.manage()),
            Projection.of(InstanceTemplateParts.manage()), Projection.of(InstanceScheduleParts.manage()),
            Projection.of(ProjectParts.manage()), Projection.of(DatabaseParts.manage()),
            Projection.of(InstanceAttachmentParts.devicesManage()),
            Projection.of(InstanceAttachmentParts.databasesManage()), Projection.of(PreviewParts.manage()));
        for (Projection resource : paired) {
            for (AccessContext ctx : List.of(tenant, operator)) {
                Set<Object> offered = sourceIds(resource, ctx);
                assertThat(offered)
                    .as("step 3: %s's record source reads its declared picker scope for %s",
                        resource.id(), ctx.accountId())
                    .isEqualTo(scopedIds(resource.model(), resource.picker(), ctx));
                assertThat(resourceIds(resource, ctx))
                    .as("step 3: %s's list holds every row its picker offers for %s", resource.id(), ctx.accountId())
                    .containsAll(offered);
            }
        }

        // 4. The /manage Apps list is read from the Instances list: the tenant's authored instance, never the
        //    generated instance it was granted too; its live site is an address, read from the Sites list beside it
        //    (its dashboard's attention reads its verdict), never the soft-deleted one.
        Panel manage = Objects.requireNonNull(PanelRegistry.getBySlug(HohenheimSlugs.MANAGE));
        Set<String> apps = new LinkedHashSet<>();
        for (AppDirectory.App app : AppDirectory.read(manage, tenant)) {
            if (app.cells().name().startsWith(PREFIX)) {
                apps.add(app.cells().key());
            }
        }
        Set<Object> liveSites = resourceIds(Projection.of(SiteParts.manage()), tenant);
        assertThat(apps)
            .as("step 4: the tenant's one app is its authored instance")
            .containsExactly("workload-" + authoredInstanceId);
        Set<String> websites = new LinkedHashSet<>();
        for (AppDirectory.App site : AppDirectory.websites(manage, tenant)) {
            if (site.cells().name().startsWith(PREFIX)) {
                websites.add(site.cells().key());
            }
        }
        assertThat(websites).as("step 4: its live site is an address of its own, read from its Sites list")
            .containsExactly("website-" + liveSites.iterator().next());
        for (AppDirectory.App app : AppDirectory.read(manage, tenant)) {
            assertThat(app.cells().host()).as("step 4: the delegated panel names no host").isNull();
        }

        // 5. The tenant's workload is reached through a site the tenant holds no grant on: its row still names that
        //    site's address (what its visitors type), while the site record itself stays out of the tenant's lists.
        AppDirectory.App workload = AppDirectory.read(manage, tenant).stream()
            .filter(app -> app.cells().key().equals("workload-" + authoredInstanceId)).findFirst().orElseThrow();
        assertThat(workload.cells().addressText())
            .as("step 5: the workload row names the address of the site serving it")
            .isEqualTo(PREFIX + "served.parity.test");
        assertThat(resourceIds(Projection.of(SiteParts.manage()), tenant))
            .as("step 5: showing the address grants nothing: the serving site is not in the tenant's Sites list")
            .doesNotContain(servingSiteId);
    }

    /**
     * A /manage list's declared row scope, the entry whose admission guards that read, and the scope its pickers
     * read: the list's own unless {@link #picking} declares the narrower one.
     */
    private record Projection(Identifier id, Model model, RowScope scope, PanelResource<Row> entry, RowScope picker) {

        static Projection of(PanelResource<Row> resource) {
            RowScope scope = Objects.requireNonNull(resource.rowScope());
            return new Projection(resource.id(), Models.get(Objects.requireNonNull(resource.subject().modelId())),
                scope, resource, scope);
        }

        /** @return this projection whose pickers read {@code narrower}, a declared correspondence */
        Projection picking(RowScope narrower) {
            return new Projection(this.id, this.model, this.scope, this.entry, narrower);
        }
    }

    /** The ids the admitted entry's own row scope lets this context list. */
    private static Set<Object> resourceIds(Projection resource, AccessContext ctx) {
        Panel panel = Objects.requireNonNull(PanelRegistry.getBySlug(HohenheimSlugs.MANAGE));
        assertThat(panel.admits(resource.entry(), ctx)).as("%s must not deny outright", resource.id()).isTrue();
        return scopedIds(resource.model(), resource.scope(), ctx);
    }

    /** The ids {@code scope} lets this context read of {@code model}. */
    private static Set<Object> scopedIds(Model model, RowScope scope, AccessContext ctx) {
        Criteria criteria = scope.criteria(ctx);
        QueryBuilder<Row> query = model.find();
        if (criteria != null) {
            query.where(criteria);
        }
        return idsOf(model, query.all());
    }

    /** The ids the model's registered default source serves this context. */
    private static Set<Object> sourceIds(Projection resource, AccessContext ctx) {
        RecordSource<?> source = RecordSourceRegistry.INSTANCE
            .requireDefaultFor(resource.model().getModelId());
        return idsOf(resource.model(),
            source.buildQuery(null, null, null, SortOrder.ASC, null, ctx).all());
    }

    private static Set<Object> idsOf(Model model, List<Row> rows) {
        String primaryKey = model.getPrimaryKeyField().getName();
        Set<Object> ids = new LinkedHashSet<>();
        for (Row row : rows) {
            ids.add(row.get(primaryKey));
        }
        return ids;
    }

    private static UserPrincipal operatorPrincipal() {
        Row admin = Models.get(UserModel.class).find()
            .where(UserModel.EMAIL.eq("test@hohenheim.local")).first();
        return new UserPrincipal(admin.get(UserModel.ID), "Test Admin");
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

    private static int site(String slug, boolean deleted) {
        Model sites = Models.get(SiteModel.class);
        Row row = sites.createEmptyRow();
        row.set(SiteModel.NAME, slug);
        row.set(SiteModel.SLUG, slug);
        row.set(SiteModel.UPSTREAM_KIND, "hohenheim:static");
        row.set(SiteModel.SETTINGS, Map.of("root_path", "/tmp"));
        row.set(SiteModel.STATUS, "active");
        row.set(SiteModel.ENABLED, !deleted);
        sites.save(row);
        if (deleted) {
            row.set(SiteModel.DELETED_AT, Now.instant());
            sites.save(row);
        }
        return row.get(SiteModel.ID);
    }

    private static int domain(int siteId, String hostname) {
        Model domains = Models.get(SiteDomainModel.class);
        Row row = domains.createEmptyRow();
        row.set(SiteDomainModel.SITE_ID, siteId);
        row.set(SiteDomainModel.HOSTNAME, hostname);
        row.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
        row.set(SiteDomainModel.FORCE_SSL, false);
        domains.save(row);
        return row.get(SiteDomainModel.ID);
    }
}
