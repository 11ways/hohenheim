package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.host.DiskPoolPageView;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.pool.DiskPoolType;
import be.elevenways.hohenheim.server.host.pool.DiskPoolTypes;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.RecordLead;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceParent;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.List;

/**
 * A server's disk pools as pages (board FO184): each opened from its server's drives, read only; what changes a pool is
 * the server's operations (DiskPoolActions), which the page places.
 *
 * AIDEV-NOTE: an operator surface, as shared folders are (SharedFolderParts): a pool holds every app's files on its
 * drives, so it has no /manage twin.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DiskPoolParts {

    private DiskPoolParts() {
    }

    /** @return the admin entry: a pool's own page under its server */
    public static @NonNull PanelResource<Row> admin() {
        return PanelResource.builder(HohenheimIds.id("disk_pool"), HohenheimSlugs.DISK_POOLS,
                SubjectType.record(DiskPoolModel.REF))
            .label(HohenheimMicrocopy.DISK_POOL.of("pool_page_plural"))
            .recordLabel(HohenheimMicrocopy.DISK_POOL.of("pool_page_tab"))
            .icon(Icon.of("hard-drive"))
            .navGroup(HohenheimPanel.DEPLOY_GROUP)
            .showInNav(false)
            .parent(ResourceParent.of(HohenheimSlugs.HOSTS, DiskPoolModel.SERVER_ID).tab(RecordOverview.SLUG).fixed())
            .reads(ResourceReads.rows())
            .form(ResourceForm.<Row>of(FormSpec.builder().add(DiskPoolModel.NAME).build())
                .lead((pool, access) -> {
                    Microcopy lead = DiskPoolPage.lead(pool);
                    return lead == null ? null : new RecordLead(lead, null);
                })
                .landingTab(HohenheimSlugs.Tab.SUMMARY)
                .build())
            .withoutList()
            .tabs(ResourceTabs.<Row>of(List.<RecordTab<Row>>of(new DiskPoolPage())))
            .build();
    }

    /**
     * @return the server's pools that have a page (or are of a kind this build does not know, whose page says so),
     *         each by its name opening it: the one way in from the server's drives; one query
     */
    public static @NonNull List<DiskPoolPageView.PoolLink> links(@NonNull Row server, @NonNull String panelSlug) {
        List<DiskPoolPageView.PoolLink> links = new ArrayList<>();
        for (Row pool : Models.get(DiskPoolModel.class).findByServerId(server.get(HostModel.ID))) {
            DiskPoolType type = DiskPoolTypes.of(pool);
            if (type == null || type.hasPage()) {
                links.add(new DiskPoolPageView.PoolLink(String.valueOf((Object) pool.get(DiskPoolModel.NAME)),
                    CmsRoutes.subpage(panelSlug, HohenheimSlugs.DISK_POOLS, pool.get(DiskPoolModel.ID),
                        HohenheimSlugs.Tab.SUMMARY).toUrl()));
            }
        }
        return links;
    }
}
