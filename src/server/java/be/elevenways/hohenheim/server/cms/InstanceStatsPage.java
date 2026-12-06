package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.runtime.WorkloadLane;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.peer.HeldRow;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.HashMap;
import java.util.Map;

/**
 * Stats tab on an instance: the same part as a server's page (UsageScreens), its processor, memory and network now
 * and over a chosen span, read from the apps' kept figures and kept live by the instance-stats channel.
 *
 * AIDEV-NOTE: the disk card under it is the disk sweeper's stored observation, which exists only on a runtime that
 * enforces a root quota; it stays beside the part.
 */
public final class InstanceStatsPage implements RecordTab.Rendered<Row> {

    @Override public @NonNull Identifier id() { return HohenheimIds.id("instance_stats"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.INSTANCE.of("stats"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.STATS; }
    @Override public @NonNull Icon icon() { return Icon.of("chart-line"); }

    /**
     * Only where the workload's driver streams live samples (WorkloadLane.LIVE_STATS): a tab that can only ever say
     * "waiting for the first reading" is a promise the driver cannot keep.
     */
    @Override
    public boolean visibleFor(@NonNull Row record, @NonNull AccessContext access) {
        return InstanceKinds.offers(record, WorkloadLane.LIVE_STATS);
    }

    /**
     * A linked server's app opens it too: its samples are that server's hub's, relayed over the same channel by the
     * app's key among every server's (core RelayedChannels), which hands the link the readings that hub holds; its
     * limits and disk are the kept record's, its kept figures that server's.
     */
    @Override
    public boolean servesHeld() {
        return true;
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row instance) {
        Conduit conduit = request.conduit();
        TrafficScreens.declareOn(conduit);
        HeldRow held = instance instanceof HeldRow kept ? kept : null;
        Row runtime = held != null ? instance : ApplicationReleases.runtimeRowOf(instance);
        String key = held != null ? held.listKey() : String.valueOf((Object) instance.get(InstanceModel.ID));
        Map<String, Object> vars = new HashMap<>();
        vars.put("title", instance.get(InstanceModel.NAME));
        vars.put("view", UsageScreens.app(instance, key, held != null, AccessContext.of(conduit),
            CmsRoutes.subpage(request.panelSlug(), HohenheimSlugs.INSTANCES, key, HohenheimSlugs.Tab.STATS),
            TrafficScreens.Asked.of(conduit)));
        vars.put("disk", InstanceOverview.diskViewOf(runtime));
        vars.put("head", recordHead(conduit));
        return new RenderTemplateResult(HohenheimTemplateIds.INSTANCE_STATS, vars);
    }
}
