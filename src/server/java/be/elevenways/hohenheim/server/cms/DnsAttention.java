package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.AttentionSubject;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.dns.DelegationVerdict;
import be.elevenways.hohenheim.model.DnsPeerModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.DnsZonePeerModel;
import be.elevenways.hohenheim.server.ServerMain;
import be.elevenways.hohenheim.server.dns.DnsSecondaryFreshness;
import be.elevenways.hohenheim.server.dns.DnsServer;
import be.elevenways.hohenheim.server.dns.DnsZoneSnapshot;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.hohenheim.server.vpn.VpnDnsListener;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.server.page.SettingsPage;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.xbill.DNS.Type;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static be.elevenways.hohenheim.server.cms.AttentionItems.item;
import static be.elevenways.hohenheim.HohenheimSlugs.ADMIN;

/**
 * The DNS role's attention items: the listener, zones without NS, stale secondaries and broken delegations.
 *
 * Reads the in-memory zone store and the rows the probe tasks write; nothing is resolved per render.
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
public final class DnsAttention {

    private DnsAttention() {
    }

    /** DNS listeners that failed to bind, and enabled zones a resolver cannot delegate to. */
    static void dnsIssues(List<AttentionItem> items) {
        items.addAll(listener());
        for (DnsZoneSnapshot zone : DnsZoneStore.INSTANCE.zones()) {
            if (zone.getRrset(zone.getOrigin(), Type.NS) == null) {
                items.add(item(AttentionSeverity.WARNING, "sitemap",
                    HohenheimMicrocopy.ATTENTION_TITLE.of("dns_zone_no_ns").withArg("origin", zone.getOriginString()),
                    HohenheimMicrocopy.ATTENTION_DETAIL.of("dns_zone_no_ns"),
                    CmsRoutes.subpage(ADMIN, HohenheimSlugs.DNS_ZONES, zone.getZoneId(),
                        HohenheimSlugs.Tab.RECORDS),
                    HohenheimMicrocopy.ATTENTION_ACTION.of("act_add_ns")));
            }
        }
        staleDnsSecondaries(items);
        brokenDnsDelegations(items);
    }

    /**
     * The name server listeners that should listen but do not, each in the words of why and what to change: the
     * public ones switched on, the inside one the networks' forwarders ask, and the one on the server's VPN address.
     * The dashboard's items and the band of the DNS zones list alike.
     *
     * @return one item per listener down; none while they listen or are not asked for
     */
    public static @NonNull List<AttentionItem> listener() {
        List<AttentionItem> items = new ArrayList<>();
        Boolean enabled = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Dns.ENABLED);
        DnsServer dnsServer = ServerMain.getDnsServer();
        if (Boolean.TRUE.equals(enabled) && (dnsServer == null || !dnsServer.isRunning())) {
            items.add(listenerDown("dns_listener", dnsServer != null ? dnsServer.getStartupFailure() : null));
        }
        items.addAll(insideListener());
        Microcopy vpn = VpnDnsListener.startupFailure();
        if (vpn != null) {
            items.add(listenerDown("dns_vpn_listener", vpn));
        }
        return items;
    }

    /**
     * The inside listener the networks' forwarders ask, when it should listen and does not; a node keeping networks
     * without the DNS role says it too.
     *
     * @return its item, none while it listens or is not asked for
     */
    public static @NonNull List<AttentionItem> insideListener() {
        DnsServer inside = ServerMain.getInsideDnsServer();
        if (inside != null && !inside.isRunning() && inside.getStartupFailure() != null) {
            return List.of(listenerDown("dns_inside_listener", inside.getStartupFailure()));
        }
        return List.of();
    }

    private static @NonNull AttentionItem listenerDown(@NonNull String title, @Nullable Microcopy why) {
        return item(AttentionSeverity.ERROR, "sitemap", HohenheimMicrocopy.ATTENTION_TITLE.of(title), why,
            CmsRoutes.list(ADMIN, SettingsPage.DEFAULT_SLUG),
            HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_settings"));
    }

    /**
     * The zones whose linked secondaries have served an old serial, or nothing, for longer than the stale window: ONE
     * item per zone, its root, naming every stale secondary -- read off the link rows the probe task writes, never
     * probed here.
     *
     * AIDEV-NOTE: the headline and each secondary's words are {@link DnsSecondaryFreshness}'s, the same the
     * DNS_SECONDARY_STALE alert says, so the inbox and the dashboard name one lag alike; what the probe saw (no
     * authoritative answer from host:port) is the detail after the words. The item lasts as long as the lag: a
     * secondary that catches up clears its link's behind_since and the item with it (Starfleet's kuifje, 2026-10-07:
     * stale for 39 minutes, its alert still unread a day later).
     */
    public static void staleDnsSecondaries(List<AttentionItem> items) {
        DnsZoneModel zones = Models.get(DnsZoneModel.class);
        DnsPeerModel peers = Models.get(DnsPeerModel.class);
        Map<Integer, List<Row[]>> staleByZone = new LinkedHashMap<>();
        for (Row link : Models.get(DnsZonePeerModel.class).find().all()) {
            if (!DnsSecondaryFreshness.isStale(link)) {
                continue;
            }
            Integer zoneId = link.get(DnsZonePeerModel.ZONE_ID);
            Integer peerId = link.get(DnsZonePeerModel.PEER_ID);
            Row peer = peers.findById(peerId);
            if (zoneId != null && peer != null) {
                staleByZone.computeIfAbsent(zoneId, id -> new ArrayList<>()).add(new Row[] {link, peer});
            }
        }
        staleByZone.forEach((zoneId, stale) -> {
            Row zone = zones.findById(zoneId);
            if (zone == null || !Boolean.TRUE.equals(zone.get(DnsZoneModel.ENABLED))) {
                return;
            }
            Integer serial = zone.get(DnsZoneModel.SERIAL);
            List<String> names = new ArrayList<>();
            List<Microcopy> lags = new ArrayList<>();
            for (Row[] pair : stale) {
                names.add(String.valueOf((Object) pair[1].get(DnsPeerModel.NAME)));
                lags.add(DnsSecondaryFreshness.lagOf(pair[1], pair[0], serial != null ? serial : 0));
            }
            Microcopy detail = HohenheimMicrocopy.ATTENTION_DETAIL.of("dns_secondaries_lag").withArg("lags", lags);
            items.add(item(AttentionSeverity.WARNING, "handshake",
                DnsSecondaryFreshness.staleTitle(names, String.valueOf((Object) zone.get(DnsZoneModel.ORIGIN))),
                detail,
                CmsRoutes.subpage(ADMIN, HohenheimSlugs.DNS_ZONES, zoneId, HohenheimSlugs.Tab.SECONDARIES),
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_secondaries"))
                .about(AttentionSubject.zone(zoneId), null));
        });
    }

    /**
     * A primary zone whose last delegation check ended in a verdict that carries a
     * severity; the verdict's own label is the detail.
     */
    public static void brokenDnsDelegations(List<AttentionItem> items) {
        for (Row zone : Models.get(DnsZoneModel.class).findEnabled()) {
            DelegationVerdict verdict = DelegationVerdict.forToken(zone.get(DnsZoneModel.DELEGATION_STATUS));
            if (verdict == null || verdict.severity() == null) {
                continue;
            }
            items.add(item(verdict.severity(), verdict.icon(),
                HohenheimMicrocopy.ATTENTION_TITLE.of("dns_delegation_broken")
                    .withArg("origin", String.valueOf(zone.get(DnsZoneModel.ORIGIN))),
                verdict.label(),
                CmsRoutes.detail(ADMIN, HohenheimSlugs.DNS_ZONES, zone.get(DnsZoneModel.ID)),
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_zone")));
        }
    }
}
