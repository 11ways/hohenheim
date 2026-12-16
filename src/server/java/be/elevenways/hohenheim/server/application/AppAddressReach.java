package be.elevenways.hohenheim.server.application;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.proxy.SiteDispatcher;
import be.elevenways.hohenheim.server.upstream.kinds.InstanceUpstreamKind;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What an address serving an app reaches, from {@link ApplicationUpstreams}' one resolution: the line its read gets
 * when the app's connection is a network of one's own, and the answer of its test, which dials the resolved upstream
 * once as the proxy's probe round does.
 *
 * AIDEV-NOTE: an app reached on its own network has no published port a 503 could be blamed on, so an address to one
 * without an app port says so in its read and its test, never only as the visitor's "not running" page.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class AppAddressReach {

    private AppAddressReach() {
    }

    /** @return whether a site serves an app through the instance upstream */
    public static boolean servesApp(@NonNull Row site) {
        return site.get(SiteModel.INSTANCE_ID) != null
            && InstanceUpstreamKind.ID.toString().equals(site.get(SiteModel.UPSTREAM_KIND));
    }

    /**
     * A read's lines of sites: for each serving an app whose connection is a network of one's own, where it reaches
     * that app, or why it reaches nothing; a site of any other app gets none.
     *
     * @return per site key it says something of, its line
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext reader) {
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) ids.add(id);
        }
        Map<String, List<RecordReadLines.Line>> lines = new HashMap<>();
        if (ids.isEmpty()) return lines;
        for (Row site : Models.get(SiteModel.class).find().where(SiteModel.ID.in(ids)).all()) {
            int siteId = site.get(SiteModel.ID);
            if (!servesApp(site) || !HohenheimAccess.canManageSite(reader, siteId)) continue;
            int appId = site.get(SiteModel.INSTANCE_ID);
            Integer servingId = ApplicationReleases.consumerInstanceOf(appId);
            ApplicationUpstreams.OnItsNetwork network = servingId == null ? null
                : ApplicationUpstreams.onItsNetwork(servingId);
            if (network == null) continue;
            Microcopy said = network.port() == null
                ? HohenheimMicrocopy.OWN_NETWORK.of("app_address_reaches_nothing").withArg("why",
                    noAppPort(appId, network))
                : HohenheimMicrocopy.OWN_NETWORK.of("app_address_reaches_on_network")
                    .withArg("upstream", network.address() + ":" + network.port())
                    .withArg("network", network.network());
            lines.put(String.valueOf(siteId), new ArrayList<>(List.of(new RecordReadLines.Line(
                reader.text(HohenheimMicrocopy.OWN_NETWORK.of("app_address_reaches")), reader.text(said)))));
        }
        return lines;
    }

    /**
     * Dials what the site's app resolves to now, once, as the proxy's probe round does.
     *
     * @return whether it accepted a connection at the upstream it names, or why there is none to dial
     */
    public static @NonNull Microcopy test(@NonNull Row site) {
        int appId = site.get(SiteModel.INSTANCE_ID);
        String app = nameOf(appId);
        Integer servingId = ApplicationReleases.consumerInstanceOf(appId);
        ApplicationUpstreams.OnItsNetwork network = servingId == null ? null
            : ApplicationUpstreams.onItsNetwork(servingId);
        if (network != null && network.port() == null) {
            return HohenheimMicrocopy.SITE.of("test_app_address_nothing_there").withArg("why", noAppPort(appId,
                network));
        }
        URI upstream = ApplicationUpstreams.resolve(appId, InstanceUpstreamKind.schemeOf(site)).upstream();
        if (upstream == null || upstream.getHost() == null || upstream.getPort() <= 0) {
            return HohenheimMicrocopy.SITE.of("test_app_address_nothing").withArg("app", app);
        }
        boolean answered = SiteDispatcher.accepts(upstream.getHost(), upstream.getPort());
        return HohenheimMicrocopy.SITE.of(answered ? "test_app_address_answered" : "test_app_address_silent")
            .withArg("app", app).withArg("upstream", upstream.toString())
            .withArg("seconds", SiteDispatcher.UPSTREAM_PROBE_TIMEOUT_MS / 1000);
    }

    /** @return why an app reached on its own network is reached nowhere: it has no app port */
    private static @NonNull Microcopy noAppPort(int appId, ApplicationUpstreams.@NonNull OnItsNetwork network) {
        return HohenheimMicrocopy.OWN_NETWORK.of("app_address_no_app_port").withArg("app", nameOf(appId))
            .withArg("network", network.network());
    }

    /** @return an app's name as its network's screens say it */
    private static @NonNull String nameOf(int appId) {
        Row app = Models.get(InstanceModel.class).findById(appId);
        return app == null ? String.valueOf(appId) : OwnNetworks.shownNameOf(app);
    }
}
