package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.CertCoverage;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimWidgets;
import be.elevenways.hohenheim.app.AppAddress;
import be.elevenways.hohenheim.app.AppProtection;
import be.elevenways.hohenheim.model.*;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.cluster.ClusterSftp;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cluster.MasterReach;
import be.elevenways.hohenheim.server.cluster.ServerSight;
import be.elevenways.hohenheim.server.cms.AppDirectory.Source;
import be.elevenways.hohenheim.server.cms.AppDirectory.Wording;
import be.elevenways.hohenheim.server.cms.AppDirectory.Cells;
import be.elevenways.hohenheim.server.cms.AppDirectory.HeldApp;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.runtime.WorkloadLane;
import be.elevenways.zenit.cms.common.resource.HeldRecords;
import be.elevenways.zenit.cms.common.resource.RecordHealth;
import be.elevenways.zenit.server.peer.KeptRow;
import be.elevenways.hohenheim.server.tls.CertificateCoverage;
import be.elevenways.hohenheim.StateLineCell;
import be.elevenways.hohenheim.server.tls.CertificateExpiry;
import be.elevenways.hohenheim.server.upstream.kinds.StreamUpstreamKind;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolver;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.common.resource.ActivitySources;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.cms.common.resource.ResourceVerb;
import be.elevenways.zenit.cms.server.panel.PartsForms;
import be.elevenways.zenit.cms.server.panel.ResourceVerbs;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.widget.common.WidgetInstance;
import be.elevenways.zenit.widget.common.WidgetTree;
import be.elevenways.zenit.widget.common.builtin.AlertVariant;
import be.elevenways.zenit.widget.common.builtin.AlertWidget;
import be.elevenways.zenit.widget.common.builtin.CardWidget;
import be.elevenways.zenit.widget.common.builtin.ItemListWidget;
import be.elevenways.zenit.widget.common.builtin.SectionWidget;
import be.elevenways.zenit.widget.common.builtin.TextBlockWidget;
import be.elevenways.zenit.widget.common.builtin.UsageBarWidget;
import be.elevenways.zenit.widget.common.data.NoticeData;
import be.elevenways.zenit.widget.common.data.UsageData;
import be.elevenways.zenit.widget.common.data.WidgetBadge;
import be.elevenways.zenit.widget.common.data.WidgetFact;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.ports.StreamPort;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static be.elevenways.hohenheim.server.cms.CmsSupport.opens;

/**
 * The ONE composition of an app's overview, drawn by each of its pages (an instance's, a site's when it serves no
 * workload of its own, and the Apps list's page of a linked server's app): Addresses, Protection and what the workload
 * uses in the wide column, Details and Recent in the narrow one, each a framework card ({@link CardWidget}). The
 * record's actions are the record heading's (zenitcms:record-head) and the verdict is the resource's health part
 * ({@link AppHealth}), the page's first band.
 *
 * AIDEV-NOTE: every card READS the facts other surfaces own (certificate coverage, the protected-path invariant, the
 * activity source), so the overview, the list columns and the health band say the same thing. The Details card leads
 * with the app's facts ({@link #identity}): for this server's record read through the one facts source
 * ({@link AppDirectory#cellsOf}), for a linked server's app what that server told, never this process's fact for its
 * id. A card only this server's own record can fill (Resources, Recent, the record's own lines) is not drawn for a
 * linked server's app. The delegated panel draws the same composition; the host and the audit log are never added
 * there (see InstanceOverview).
 * AIDEV-NOTE: localized content: the copy is the reader's (a told kind, verdict and HTTPS words revive as copy); the
 * name, host, server and addresses are content.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
final class AppOverview {

    /** The word of the Files tab, which a person without an account on a linked server is told another way to. */
    private static final Microcopy FILES_TAB = HohenheimMicrocopy.INSTANCE.of("files");

    private AppOverview() {
    }

    /**
     * The site's front door: the app composition over the site alone; a linked server's website opens it too, drawn
     * from what that server told ({@link #heldWidgets}).
     */
    static @NonNull RecordOverview<Row> siteTab() {
        return RecordOverview.<Row>fields(RecordOverview.SLUG, HohenheimMicrocopy.INSTANCE.of("overview"))
            .withoutFields()
            .widgets(AppOverview::siteWidgets)
            .servesHeld((site, access) -> heldWidgets(site, Source.WEBSITE, access));
    }

    private static @NonNull WidgetTree siteWidgets(@NonNull Row site, @NonNull AccessContext access) {
        Conduit conduit = access.conduit();
        boolean delegated = CmsSupport.isDelegatedPanel(conduit);
        List<WidgetInstance> main = new ArrayList<>();
        // A stream is reached on public ports of its own: where clients connect, never addresses or paths. Each port's
        // row names where it forwards (host:port), as one site may forward many ports to as many ports upstream.
        if (SiteParts.reachOf(site).asksAddress()) {
            main.add(addresses(List.of(site), access));
            addIfPresent(main, protection(List.of(site), access));
        } else {
            Map<String, Object> settings = RawValues.map(site.get(SiteModel.SETTINGS));
            Object host = settings.get(StreamUpstreamKind.FORWARD_HOST.getName());
            List<PublishedPort> forwards = new ArrayList<>();
            for (StreamPort port : StreamUpstreamKind.portsOf(settings)) {
                for (String transport : port.protocol().protocols()) {
                    forwards.add(new PublishedPort(host + ":" + port.forwardPort(), port.listenPort(),
                        port.forwardPort(), transport, false));
                }
            }
            main.add(InstanceOverview.portsCard(HohenheimMicrocopy.INSTANCE_OVERVIEW.of("connect"),
                HohenheimMicrocopy.APP_OVERVIEW.of("stream_connect_hint"),
                InstanceOverview.endpointsOf(SiteModel.MODEL_ID, site.get(SiteModel.ID), forwards,
                    AppHealth.forwarding(site), delegated)));
        }

        List<WidgetInstance> side = new ArrayList<>();
        side.add(details(siteFacts(site, access)));
        if (!delegated) {
            side.add(recent(Models.get(SiteModel.class), site.get(SiteModel.ID), access));
        }
        return compose(List.of(), main, side);
    }

    /**
     * A stack's overview, the app composition over the stack: its Details (the facts every app page leads with) and
     * its Recent activity; a linked server's stack opens it too, drawn from what that server told ({@link
     * #heldWidgets}). Its Services tab stays the landing tab of this server's own stack.
     */
    static @NonNull RecordOverview<Row> stackTab() {
        return RecordOverview.<Row>fields(RecordOverview.SLUG, HohenheimMicrocopy.INSTANCE.of("overview"))
            .withoutFields()
            .widgets(AppOverview::stackWidgets)
            .servesHeld((stack, access) -> heldWidgets(stack, Source.STACK, access));
    }

    private static @NonNull WidgetTree stackWidgets(@NonNull Row stack, @NonNull AccessContext access) {
        Integer hostId = stack.get(StackModel.HOST_ID);
        boolean delegated = CmsSupport.isDelegatedPanel(access.conduit());
        String hostUrl = delegated || hostId == null ? null : CmsRoutes.subpage(CmsSupport.panelSlug(access.conduit()),
            HohenheimSlugs.HOSTS, HostModel.canonicalHostId(hostId), RecordOverview.SLUG).toUrl();
        List<WidgetInstance> side = new ArrayList<>();
        if (!delegated) {
            side.add(recent(Models.get(StackModel.class), stack.get(StackModel.ID), access));
        }
        return compose(List.of(), List.of(details(identity(AppDirectory.cellsOf(Source.STACK, stack, access), hostUrl,
            null, access))), side);
    }

    // -- composition ------------------------------------------------------------------

    /**
     * The overview's grid: an optional full-width row on top, a wide column and a narrow one below it; the wide one
     * alone, at the page's width, where there is nothing for the narrow one.
     */
    static @NonNull WidgetTree compose(@NonNull List<WidgetInstance> top, @NonNull List<WidgetInstance> main,
                                       @NonNull List<WidgetInstance> side) {
        List<WidgetInstance> regions = new ArrayList<>();
        if (!top.isEmpty()) {
            regions.add(section("hh-app-top", top));
        }
        regions.add(section("hh-app-main", main));
        if (!side.isEmpty()) {
            regions.add(section("hh-app-side", side));
        }
        return new WidgetTree(List.of(section("hh-app-overview", regions)));
    }

    // -- cards ------------------------------------------------------------------------

    /** Every name these sites answer on, each with whether HTTPS works for it. */
    static @NonNull WidgetInstance addresses(@NonNull List<Row> sites, @NonNull AccessContext access) {
        Conduit conduit = access.conduit();
        String panelSlug = CmsSupport.panelSlug(conduit);
        Set<String> working = AppHealth.workingNames();
        List<AppAddress> rows = new ArrayList<>();
        for (Row site : sites) {
            boolean passthrough = SiteParts.tlsPassthrough(site);
            boolean first = true;
            for (Row domain : SiteParts.domainsOf(site)) {
                rows.add(address(domain, passthrough, first, working, access));
                first = false;
            }
        }
        Integer siteId = sites.size() == 1 ? sites.get(0).get(SiteModel.ID) : null;
        String addUrl = siteId != null && opens(access, HohenheimSlugs.SITES, siteId, SiteParts.DOMAINS_TAB)
            ? CmsRoutes.subpage(panelSlug, HohenheimSlugs.SITES, siteId, SiteParts.DOMAINS_TAB).toUrl()
            : null;
        return card(HohenheimMicrocopy.APP_OVERVIEW.of("addresses"),
            new WidgetInstance(HohenheimWidgets.APP_ADDRESSES.id(), Map.of()).withData(rows),
            HohenheimMicrocopy.APP_OVERVIEW.of("add_address"), addUrl, "plus");
    }

    private static @NonNull AppAddress address(@NonNull Row domain, boolean passthrough, boolean main,
                                               @NonNull Set<String> working, @NonNull AccessContext access) {
        Conduit conduit = access.conduit();
        LocaleChain locales = conduit.getLocales();
        MessageResolver resolver = conduit.getMessageResolver();
        String hostname = String.valueOf((Object) domain.get(SiteDomainModel.HOSTNAME));
        Integer domainId = domain.get(SiteDomainModel.ID);
        String url = opens(access, HohenheimSlugs.DOMAINS, domainId, null)
            ? CmsRoutes.detail(CmsSupport.panelSlug(conduit), HohenheimSlugs.DOMAINS, domainId).toUrl() : null;
        List<String> notes = new ArrayList<>();
        if (main) {
            notes.add(text("main_address", locales, resolver));
        }
        if (passthrough) {
            CertCoverage notUsed = CertCoverage.NOT_USED;
            return new AppAddress(hostname, url, notUsed.label(), notUsed.variant(), String.join(" · ", notes));
        }
        if (!AppHealth.exact(domain)) {
            notes.add(text("pattern_note", locales, resolver));
            return new AppAddress(hostname, url, CertCoverage.PATTERN.label(), CertCoverage.PATTERN.variant(),
                String.join(" · ", notes));
        }
        boolean forced = Boolean.TRUE.equals(domain.get(SiteDomainModel.FORCE_SSL));
        if (forced) {
            notes.add(text("https_forced", locales, resolver));
        }
        CertCoverage coverage = AppHealth.httpsOf(domain, false, working);
        Row certificate = coverage == CertCoverage.ACTIVE ? CertificateCoverage.coveringCertificate(hostname) : null;
        Instant expires = certificate == null ? null : certificate.get(CertificateModel.EXPIRES_ON);
        if (expires != null) {
            // "Certificate valid until ...", in the one expiry wording the HTTPS cells and the tile use.
            notes.add(HohenheimMicrocopy.APP_OVERVIEW.of("certificate_note")
                .withArg("expiry", CertificateExpiry.inSentence(expires))
                .resolve(locales, resolver));
        }
        return new AppAddress(hostname, url, coverage.label(), coverage.variant(), String.join(" · ", notes));
    }

    /**
     * The protected paths of these sites, and each site's line for the rest of it ({@link #wholeApp}): "Whole app"
     * while the site protects no path, "Everything else" beside the paths that carry their own; null when no site
     * terminates HTTP here (a TLS passthrough site protects nothing).
     */
    static @Nullable WidgetInstance protection(@NonNull List<Row> sites, @NonNull AccessContext access) {
        List<Row> served = servingHttp(sites);
        if (served.isEmpty()) {
            return null;
        }
        List<Integer> siteIds = new ArrayList<>();
        for (Row site : served) {
            siteIds.add(site.get(SiteModel.ID));
        }
        // Every served site's paths, their lists and rules: the same reads for one path as for many.
        List<Row> allPaths = Models.get(ProtectedPathModel.class).find()
            .where(ProtectedPathModel.SITE_ID.in(siteIds)).all();
        return protectionCard(served, allPaths, AccessListRules.of(listIds(served, allPaths)), true, access);
    }

    /**
     * {@link #protection} of a linked server's app: its kept sites' kept paths, read against the lists and rules
     * kept of that server, linking nowhere here (those records' pages are that server's).
     *
     * @param sites the sites that server keeps of the app
     */
    static @Nullable WidgetInstance heldProtection(@NonNull String peer, @NonNull List<KeptRow> sites,
                                                   @NonNull AccessContext access) {
        List<Row> served = servingHttp(sites);
        if (served.isEmpty()) {
            return null;
        }
        Map<String, List<KeptRow>> kept = ClusterLists.grouped(Models.get(ProtectedPathModel.class),
            ProtectedPathModel.MODEL_ID, ProtectedPathModel.SITE_ID.getName());
        List<Row> allPaths = new ArrayList<>();
        for (Row site : served) {
            allPaths.addAll(kept.getOrDefault(peer + "-" + site.get(SiteModel.ID), List.of()));
        }
        allPaths.sort(Comparator.comparing((Row path) -> path.get(ProtectedPathModel.ID),
            Comparator.nullsLast(Comparator.<Integer>naturalOrder())));
        return protectionCard(served, allPaths, AccessListRules.held(peer, listIds(served, allPaths)), false, access);
    }

    private static @NonNull List<Row> servingHttp(@NonNull List<? extends Row> sites) {
        List<Row> served = new ArrayList<>();
        for (Row site : sites) {
            if (SiteParts.servesHttp(site)) {
                served.add(site);
            }
        }
        return served;
    }

    /** @return the lists the sites and their paths follow */
    private static @NonNull List<Integer> listIds(@NonNull List<Row> sites, @NonNull List<Row> paths) {
        List<Integer> ids = new ArrayList<>();
        for (Row site : sites) {
            ids.add(site.get(SiteModel.ACCESS_LIST_ID));
        }
        for (Row path : paths) {
            ids.add(path.get(ProtectedPathModel.ACCESS_LIST_ID));
        }
        return ids;
    }

    /**
     * THE Protection card ("Who reaches it" on board FO119) of served sites and their paths, read against {@code read}.
     *
     * @param linksHere whether its rows and its Protect a path door lead to this server's pages of those records
     */
    private static @NonNull WidgetInstance protectionCard(@NonNull List<Row> served, @NonNull List<Row> allPaths,
                                                          @NonNull AccessListRules read, boolean linksHere,
                                                          @NonNull AccessContext access) {
        Conduit conduit = access.conduit();
        String panelSlug = CmsSupport.panelSlug(conduit);
        LocaleChain locales = conduit.getLocales();
        MessageResolver resolver = conduit.getMessageResolver();
        boolean prefix = served.size() > 1;
        Set<String> openPaths = linksHere ? CmsSupport.openable(access, HohenheimSlugs.PROTECTED_PATHS,
            allPaths.stream().map(path -> path.get(ProtectedPathModel.ID)).toList(), null) : Set.of();
        List<AppProtection> rows = new ArrayList<>();
        for (Row site : served) {
            String lead = prefix ? site.get(SiteModel.NAME) + " " : "";
            List<Row> paths = allPaths.stream()
                .filter(path -> Objects.equals(path.get(ProtectedPathModel.SITE_ID), site.get(SiteModel.ID)))
                .toList();
            for (Row path : paths) {
                boolean open = read.isOpen(path);
                Integer listId = path.get(ProtectedPathModel.ACCESS_LIST_ID);
                // How visitors get in, in words, when the list is plain; otherwise the list it follows, by name.
                Microcopy how = open ? null
                    : AccessRuleSummaries.protectionOf(AccessRuleSummaries.wayOf(read.rulesOf(listId)), read);
                Integer pathId = path.get(ProtectedPathModel.ID);
                rows.add(new AppProtection(lead + path.get(ProtectedPathModel.PATH),
                    openPaths.contains(String.valueOf(pathId))
                        ? CmsRoutes.detail(panelSlug, HohenheimSlugs.PROTECTED_PATHS, pathId).toUrl() : null,
                    (how != null ? how : HohenheimMicrocopy.APP_OVERVIEW.of(open ? "list_admits_everyone" : "by_list")
                        .withArg("list", read.nameOf(listId)))
                        .resolve(locales, resolver),
                    open, true));
            }
            rows.add(wholeApp(site, lead + text(paths.isEmpty() ? "whole_app" : "everything_else", locales,
                resolver), read, linksHere, access));
        }
        Integer siteId = served.size() == 1 ? served.get(0).get(SiteModel.ID) : null;
        String protectUrl = linksHere && siteId != null && opens(access, HohenheimSlugs.SITES, siteId,
            HohenheimSlugs.PROTECTED_PATHS)
            ? CmsRoutes.subpage(panelSlug, HohenheimSlugs.SITES, siteId, HohenheimSlugs.PROTECTED_PATHS).toUrl()
            : null;
        return card(HohenheimMicrocopy.APP_OVERVIEW.of("protection"), protectionRows(rows),
            HohenheimMicrocopy.APP_OVERVIEW.of("protect_path"), protectUrl, "lock");
    }

    /**
     * The Protection tab's band ({@code ChildList.widgets}): the Whole app card over the site's {@link #wholeApp}
     * line, above the paths that carry their own protection.
     *
     * AIDEV-NOTE: the board draws two header doors, "Edit who gets in" and "Change"; a framework card carries one
     * ({@link CardWidget#withLink}). While a list guards the app, the header's door is its rules (for a viewer who may
     * open them, else none) and "Change" is a quiet link on the row beside its badge; without one, "Change" is the
     * header's door. Change is offered to a viewer
     * who may change which list it is ({@link #changesWholeApp}) and leads to the site's form, the one writer of that
     * field: zenit-cms has no plain-link address that opens a placed operation's input in a dialog, so a one-field
     * dialog cannot be linked from a widget yet.
     */
    static @NonNull WidgetTree protectionBand(@NonNull Row site, @NonNull AccessContext access) {
        Integer listId = site.get(SiteModel.ACCESS_LIST_ID);
        String rules = listId == null ? null : rulesUrl(access, listId);
        String change = changesWholeApp(site, access)
            ? CmsRoutes.detail(CmsSupport.panelSlug(access.conduit()), HohenheimSlugs.SITES, site.get(SiteModel.ID))
                .toUrl()
            : null;
        AppProtection line = wholeApp(site, null, access);
        // CardWidget.ofFacts' title-and-lead shape, around the overview's own protection rows.
        WidgetInstance card = new WidgetInstance(CardWidget.ID, Map.of(
                "title", HohenheimMicrocopy.APP_OVERVIEW.of("whole_app"),
                "lead", HohenheimMicrocopy.APP_OVERVIEW.of("whole_app_lead")),
            new WidgetTree(List.of(protectionRows(List.of(listId != null ? line.withChange(change) : line)))));
        if (rules != null) {
            card = CardWidget.withLink(card, HohenheimMicrocopy.APP_OVERVIEW.of("edit_who_gets_in"), rules, "key");
        } else if (listId == null && change != null) {
            card = CardWidget.withLink(card, HohenheimMicrocopy.APP_OVERVIEW.of("change_whole_app"), change, "sliders");
        }
        return new WidgetTree(List.of(card));
    }

    /**
     * THE whole-app line of one site, on its overview's Protection card and atop its Protection tab: the access list
     * every visitor passes on every address, linked to that list's rules for a viewer who may open them, with how it
     * lets visitors in; "Open to everyone" without one. A list that lets everyone through reads as open, never as
     * protected, by the gate's own reading ({@link AccessListRules#admitsEveryone}).
     *
     * @param label the line's own words ("Whole app" on the overview), null to lead with the list's name (the tab)
     */
    static @NonNull AppProtection wholeApp(@NonNull Row site, @Nullable String label, @NonNull AccessContext access) {
        Integer listId = site.get(SiteModel.ACCESS_LIST_ID);
        return wholeApp(site, label, AccessListRules.of(listId == null ? List.of() : List.of(listId)), true, access);
    }

    /**
     * @param read      the lists and rules the site's own list is read from
     * @param linksHere whether the line leads to this server's page of its list
     */
    private static @NonNull AppProtection wholeApp(@NonNull Row site, @Nullable String label,
                                                   @NonNull AccessListRules read, boolean linksHere,
                                                   @NonNull AccessContext access) {
        Conduit conduit = access.conduit();
        LocaleChain locales = conduit.getLocales();
        MessageResolver resolver = conduit.getMessageResolver();
        Integer listId = site.get(SiteModel.ACCESS_LIST_ID);
        if (listId == null) {
            return new AppProtection(label != null ? label
                : HohenheimMicrocopy.PROTECTED_PATH.of("open_to_everyone").resolve(locales, resolver), null,
                text("whole_app_anyone", locales, resolver), false, false);
        }
        boolean open = read.admitsEveryone(listId);
        Microcopy list = HohenheimMicrocopy.APP_OVERVIEW.of("by_list").withArg("list", read.nameOf(listId));
        Microcopy letsIn = AccessRuleSummaries.letsInOf(listId, read);
        String url = linksHere ? rulesUrl(access, listId) : null;
        if (label == null) {
            return new AppProtection(list.resolve(locales, resolver), url, letsIn.resolve(locales, resolver), open,
                true);
        }
        Microcopy summary = open
            ? HohenheimMicrocopy.APP_OVERVIEW.of("list_admits_everyone").withArg("list", read.nameOf(listId))
            : HohenheimMicrocopy.APP_OVERVIEW.of("whole_app_list").withArg("list", list).withArg("lets_in", letsIn);
        return new AppProtection(label, url, summary.resolve(locales, resolver), open, true);
    }

    /** The protection rows as the overview's Protection widget draws them. */
    private static @NonNull WidgetInstance protectionRows(@NonNull List<AppProtection> rows) {
        return new WidgetInstance(HohenheimWidgets.APP_PROTECTION.id(), Map.of()).withData(rows);
    }

    /** @return the list's Rules tab in this panel, null for a viewer who may not open it ({@link CmsSupport#opens}) */
    private static @Nullable String rulesUrl(@NonNull AccessContext access, @NonNull Integer listId) {
        return opens(access, HohenheimSlugs.ACCESS_LISTS, listId, HohenheimSlugs.Tab.RULES)
            ? CmsRoutes.subpage(CmsSupport.panelSlug(access.conduit()), HohenheimSlugs.ACCESS_LISTS, listId,
                HohenheimSlugs.Tab.RULES).toUrl()
            : null;
    }

    /**
     * Whether this viewer may change which list guards the whole site: this panel's site form edits that field for
     * them and they may update the site. The delegated form carries no such field, so /manage never offers it.
     */
    private static boolean changesWholeApp(@NonNull Row site, @NonNull AccessContext access) {
        Conduit conduit = access.conduit();
        Panel panel = conduit == null ? null : PanelRegistry.getBySlug(CmsSupport.panelSlug(conduit));
        PanelResource<Row> entry = panel == null ? null : CmsSupport.declaredRowEntry(panel, HohenheimSlugs.SITES);
        String field = SiteModel.ACCESS_LIST_ID.getName();
        return entry != null && panel.admits(entry, access)
            && PartsForms.formSpec(entry).findEntry(field) != null
            && PartsForms.editableAlong(entry, field, access, site)
            && ResourceVerbs.allows(panel, entry, ResourceVerb.UPDATE, site, access);
    }

    /** The workload's measured resources, each the framework's usage gauge, so NOT MEASURED stays an answer. */
    static @NonNull WidgetInstance resources(@NonNull List<WidgetInstance> gauges) {
        return CardWidget.of(HohenheimMicrocopy.APP_OVERVIEW.of("resources"), new WidgetTree(gauges));
    }

    /** One resource under its label, for {@link #resources}; without usage it is a gauge a live element fills. */
    static @NonNull WidgetInstance gauge(@NonNull Microcopy label, @Nullable UsageData usage) {
        return gauge(label, usage, false);
    }

    /** @param compact whether it draws as one line over its bar, a strip of gauges side by side (UsageBarWidget) */
    static @NonNull WidgetInstance gauge(@NonNull Microcopy label, @Nullable UsageData usage, boolean compact) {
        WidgetInstance gauge = new WidgetInstance(UsageBarWidget.ID, compact
            ? Map.of("label", label, UsageBarWidget.COMPACT, true) : Map.of("label", label));
        return usage == null ? gauge : gauge.withData(usage);
    }

    static @NonNull WidgetInstance details(@NonNull List<WidgetFact> facts) {
        return CardWidget.ofFacts(HohenheimMicrocopy.APP_OVERVIEW.of("details"), facts);
    }

    /**
     * The record's latest activity: what people did to it or filed on it ({@link AdminActivityResource#recentFor});
     * operator-only by omission (see InstanceOverview's note on the audit log's audience).
     */
    static @NonNull WidgetInstance recent(@NonNull Model model, @NonNull Integer id, @NonNull AccessContext access) {
        return CardWidget.of(HohenheimMicrocopy.APP_OVERVIEW.of("recent"), new WidgetTree(List.of(ItemListWidget.of(
            AdminActivityResource.recentFor(model, id, ActivitySources.recent(), access, 6), null))));
    }

    /**
     * A titled framework card around one widget, with its header link (Add address, Protect a path) only when the
     * caller resolved a url: a reader who may not follow it ({@link CmsSupport#opens}) is not shown a door that
     * refuses.
     */
    private static @NonNull WidgetInstance card(@NonNull Microcopy title, @NonNull WidgetInstance body,
                                                @NonNull Microcopy linkLabel, @Nullable String linkUrl,
                                                @NonNull String linkIcon) {
        return CardWidget.withLink(CardWidget.of(title, new WidgetTree(List.of(body))), linkLabel, linkUrl,
            linkIcon);
    }

    /** The lead line under a site's heading: the app it serves, as the board names it, else what it serves. */
    static @NonNull String siteLead(@NonNull Row site, @NonNull Conduit conduit) {
        Integer instanceId = site.get(SiteModel.INSTANCE_ID);
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        if (instance == null) {
            return SiteParts.upstreamLabel(site).asString(conduit);
        }
        return HohenheimMicrocopy.APP_OVERVIEW.of("serves_app")
            .withArg("app", Models.get(InstanceModel.class).getDisplayTitle(instance)).asString(conduit);
    }

    /**
     * The lead line under an instance's heading: what it is, in its own words when it has them, else as the template
     * it was made from describes it; else what it runs and (for the operator) where, which its Details card says too.
     */
    static @NonNull String instanceLead(@NonNull Row instance, @NonNull Conduit conduit) {
        String own = instance.get(InstanceModel.DESCRIPTION);
        if (own != null && !own.isBlank()) {
            return own.strip();
        }
        Object templateId = instance.get(InstanceModel.TEMPLATE_ID);
        Row template = templateId instanceof Integer id ? Models.get(InstanceTemplateModel.class).findById(id) : null;
        String described = template == null ? null : template.get(InstanceTemplateModel.DESCRIPTION);
        if (described != null && !described.isBlank()) {
            return described.strip();
        }
        Object kind = instance.get(InstanceModel.KIND);
        String what = kind == null ? ""
            : WidgetBadge.of(InstanceModel.KIND, kind, conduit.getLocales(), conduit.getMessageResolver()).label();
        InstanceKindHandler handler = InstanceKinds.handlerOf(instance);
        Microcopy note = handler == null ? null : handler.leadNote(instance);
        String said = note == null ? "" : note.asString(conduit);
        if (CmsSupport.isDelegatedPanel(conduit)) {
            return joined(what, said);
        }
        String where = HohenheimMicrocopy.APP_OVERVIEW.of("on_host").withArg("host",
                HostModel.canonicalNameOf(instance.get(InstanceModel.HOST_ID)))
            .asString(conduit);
        return joined(what, where, said);
    }

    private static @NonNull String joined(@NonNull String... parts) {
        return Stream.of(parts).filter(part -> !part.isEmpty()).collect(Collectors.joining(" · "));
    }

    // -- site facts -------------------------------------------------------------------

    private static @NonNull List<WidgetFact> siteFacts(@NonNull Row site, @NonNull AccessContext access) {
        Conduit conduit = access.conduit();
        LocaleChain locales = conduit.getLocales();
        MessageResolver resolver = conduit.getMessageResolver();
        String panelSlug = CmsSupport.panelSlug(conduit);
        List<WidgetFact> facts = new ArrayList<>(identity(AppDirectory.cellsOf(AppDirectory.Source.WEBSITE, site,
            access), null, null, access));
        Integer instanceId = site.get(SiteModel.INSTANCE_ID);
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        if (instance != null) {
            String workload = Models.get(InstanceModel.class).getDisplayTitle(instance);
            facts.add(opens(access, HohenheimSlugs.INSTANCES, instanceId, null)
                ? WidgetFact.link(text("workload", locales, resolver), workload,
                    InstanceParts.recordRoute(panelSlug, instance, null).toUrl())
                : WidgetFact.of(text("workload", locales, resolver), workload));
        }
        Instant created = site.get(SiteModel.CREATED_AT);
        if (created != null) {
            facts.add(WidgetFact.instant(text("created", locales, resolver), created.toString()));
        }
        return facts;
    }

    // -- the facts every app page leads with ------------------------------------------

    /**
     * The Details lines every app page leads with, drawn from the app's facts alone: its kind, the host it runs on, the
     * linked server it lives on, and since when what runs started.
     *
     * AIDEV-NOTE: no state line: the app's state is its verdict's headline, said once on its page (the band, and on a
     * workload's every tab the pill beside its title, ResourceHealth.besideTitle). A second word here ("Working"
     * under a band saying "Running") was a second vocabulary for the same fact.
     *
     * @param hostUrl the host's page, null where the reader opens none here (a linked server's host, a tenant)
     * @param server  the name of the linked server it lives on, null for this server's own
     */
    static @NonNull List<WidgetFact> identity(AppDirectory.@NonNull Cells cells, @Nullable String hostUrl,
                                              @Nullable String server, @NonNull AccessContext access) {
        List<WidgetFact> facts = new ArrayList<>();
        if (!cells.kind().isEmpty()) {
            facts.add(WidgetFact.of(access.text(HohenheimMicrocopy.APP_OVERVIEW.of("kind")), cells.kind()));
        }
        if (cells.host() != null) {
            String label = access.text(HohenheimMicrocopy.INSTANCE_OVERVIEW.of("host"));
            facts.add(hostUrl != null ? WidgetFact.link(label, cells.host(), hostUrl)
                : WidgetFact.of(label, cells.host()));
        }
        if (server != null) {
            facts.add(WidgetFact.of(access.text(HohenheimMicrocopy.APP_LIST.of("server_column")), server));
        }
        // How long it has run ("Running for 2 hours"): since the last start of what runs, null while it does not.
        if (cells.started() != null) {
            facts.add(WidgetFact.instant(access.text(HohenheimMicrocopy.INSTANCE_OVERVIEW.of("started")),
                cells.started().toString()));
        }
        return facts;
    }

    /**
     * What a linked server's app made of a record the master keeps of it draws on that record's own page: the same
     * composition as a local app's, drawn from what that server told alone ({@link AppStates}), never this server's
     * process read under the kept record's id, which names another server's record.
     *
     * @param kept   the kept row of the app's record (a workload's instance, a website's site)
     * @param source the kind of record it is
     */
    static @NonNull WidgetTree heldWidgets(@NonNull Row kept, @NonNull Source source, @NonNull AccessContext access) {
        KeptRow row = (KeptRow) kept;
        HeldRecords.Holder server = Objects.requireNonNull(ClusterLists.holderOf(row), "a held app's server");
        AppFacts facts = AppStates.told(server, source.token() + "-" + row.key());
        List<KeptRow> domains = keptDomains(row, source);
        if (server.silent()) {
            return remembered(facts, domains, server, access);
        }
        Wording words = Wording.of(access);
        HeldApp app = facts == null ? HeldApp.unreadable(row.key(), row.title(), server, words)
            : HeldApp.of(facts, server, words);
        LocaleChain locales = access.conduit().getLocales();
        MessageResolver resolver = access.conduit().getMessageResolver();
        boolean workload = source == Source.WORKLOAD;
        // Judged of the server, never of what this reader is shown of it: a delegate is shown no linked server at all.
        Row link = LinkedServers.byId(UUID.fromString(server.key()));
        boolean onlyLooks = link != null && MasterReach.onlyLooksAt(link);
        // Its gauges ask that server for a live view, which it refuses a server that may only look.
        List<WidgetInstance> resources = workload && !onlyLooks
            ? List.of(resources(InstanceOverview.heldResourceGauges(row,
            ClusterLists.grouped(Models.get(InstanceVolumeModel.class), InstanceVolumeModel.MODEL_ID,
                InstanceVolumeModel.INSTANCE_ID.getName()).getOrDefault(ClusterLists.sibling(row, row.key()),
                List.of()), locales, resolver))) : List.of();
        List<Microcopy> waiting = RecordTab.withheldTabs(access.conduit());
        List<Microcopy> ways = workload && !onlyLooks && !HohenheimAccess.isAdmin(access)
            ? waysInto(row, server, access) : List.of();
        WidgetTree page = heldWidgets(app, waiting, ways, domains,
            heldProtection(row.peer(), keptSites(row, source), access),
            workload ? InstanceOverview.heldDetailFacts(row, locales, resolver) : List.of(),
            facts == null ? null : facts.open(),
            facts == null || facts.address() == null ? null : facts.address().primary(), resources, access);
        if (!onlyLooks) {
            return page;
        }
        List<WidgetInstance> told = new ArrayList<>(page.widgets());
        told.add(AdminDashboard.section(TextBlockWidget.of(HohenheimMicrocopy.LINKED_SERVER
            .of("linked_server_only_looked").withArg("name", server.name()))));
        return new WidgetTree(told);
    }

    /** @return the sites a linked server keeps of its app: a website itself, every site serving a workload, none */
    private static @NonNull List<KeptRow> keptSites(@NonNull KeptRow row, @NonNull Source source) {
        return switch (source) {
            case WEBSITE -> List.of(row);
            case WORKLOAD -> ClusterLists.grouped(Models.get(SiteModel.class), SiteModel.MODEL_ID,
                SiteModel.INSTANCE_ID.getName()).getOrDefault(ClusterLists.sibling(row, row.key()), List.of());
            case STACK -> List.of();
        };
    }

    /**
     * @return the addresses a linked server keeps of its app, as its record shows them: a website's own, the ones of
     *         every site serving a workload, none of a stack; read with the kept rows of the request
     */
    private static @NonNull List<KeptRow> keptDomains(@NonNull KeptRow row, @NonNull Source source) {
        List<KeptRow> domains = new ArrayList<>();
        for (KeptRow site : keptSites(row, source)) {
            for (Row domain : SiteParts.keptDomainsOf(site)) {
                domains.add((KeptRow) domain);
            }
        }
        return domains;
    }

    /**
     * @return the verdict a linked server's app made of a kept record leads its page with, as that server told it;
     *         while that server does not answer, the page's one saying so ({@link #silentBand})
     */
    static @NonNull RecordHealth heldHealth(@NonNull Row kept, @NonNull Source source) {
        HeldRecords.Holder server = ClusterLists.holderOf(kept);
        return server != null && server.silent() ? silentBand(server)
            : toldApp(kept, source, Wording.of(AccessContext.anonymous())).cells().health();
    }

    /**
     * The band of a silent server's thing's page, the one place it says so (board FO119, "App page while its server
     * does not answer"): since when it does not answer and that nothing can be changed, with Try again, the Servers
     * list's own re-check of that server's link (LinkedServerParts.CHECK) offered here.
     */
    static @NonNull RecordHealth silentBand(HeldRecords.@NonNull Holder server) {
        Microcopy since = LinkedServers.silentSince(server.name(), server.lastSeen(),
            AccessContext.anonymous().getReader());
        return RecordHealth.silent(since)
            .detail(HohenheimMicrocopy.HELD_APP.of("held_app_silent_body").withArg("server", server.name())
                .withArg("master", LinkedServers.ownName()))
            .fixedBy(LinkedServerParts.CHECK.id()).on(HohenheimSlugs.SERVERS, server.key());
    }

    /**
     * What this server remembers of a silent server's app, as one card (board FO119): what it is, its addresses, its
     * host and its state when its server last answered, all as that server last told them.
     */
    private static @NonNull WidgetTree remembered(@Nullable AppFacts facts, @NonNull List<KeptRow> domains,
                                                  HeldRecords.@NonNull Holder server, @NonNull AccessContext access) {
        return compose(List.of(), List.of(CardWidget.ofFacts(HohenheimMicrocopy.HELD_APP.of("held_app_remembers")
            .withArg("master", LinkedServers.ownName()), rememberedFacts(facts, domains, server, access))), List.of());
    }

    /**
     * THE facts this server remembers of a linked server's app, as its "What this server remembers" card and a read
     * of the app while its server does not answer both say them ({@link RememberedReads}).
     *
     * @param facts what its server last told of the app, null when it told nothing this build reads
     */
    static @NonNull List<WidgetFact> rememberedFacts(@Nullable AppFacts facts, @NonNull List<KeptRow> domains,
                                                     HeldRecords.@NonNull Holder server,
                                                     @NonNull AccessContext access) {
        List<WidgetFact> lines = new ArrayList<>();
        if (facts != null) {
            lines.add(WidgetFact.of(access.text(HohenheimMicrocopy.APP_OVERVIEW.of("kind")),
                access.text(facts.kind())));
            List<String> names = new ArrayList<>();
            for (KeptRow domain : domains) {
                names.add(String.valueOf((Object) domain.get(SiteDomainModel.HOSTNAME)));
            }
            if (names.isEmpty() && facts.address() != null && facts.address().primary() != null) {
                names.add(facts.address().primary());
            }
            if (!names.isEmpty()) {
                lines.add(WidgetFact.of(access.text(HohenheimMicrocopy.APP_OVERVIEW.of("addresses")),
                    String.join(", ", names)));
            }
            if (facts.host() != null) {
                lines.add(WidgetFact.of(access.text(HohenheimMicrocopy.INSTANCE_OVERVIEW.of("host")), facts.host()));
            }
            if (server.lastSeen() != null) {
                lines.add(WidgetFact.of(access.text(HohenheimMicrocopy.HELD_APP.of("held_app_last_state")),
                    access.text(HohenheimMicrocopy.HELD_APP.of("held_app_state_at")
                        .withArg("state", AppParts.stateWord(facts.health())).withArg("at", server.lastSeen())
                        .withArg("day", AppDirectory.recentDay(access.getReader(), server.lastSeen())))));
            }
        }
        return lines;
    }

    /** @return {@link #rememberedFacts} of the app a kept record makes, read with the kept rows of the request */
    static @NonNull List<WidgetFact> rememberedFacts(@NonNull KeptRow row, @NonNull Source source,
                                                     @NonNull AccessContext access) {
        HeldRecords.Holder server = Objects.requireNonNull(ClusterLists.holderOf(row), "a held app's server");
        return rememberedFacts(AppStates.told(server, source.token() + "-" + row.key()), keptDomains(row, source),
            server, access);
    }

    /**
     * @return the app a kept record makes, as its server last told it; one whose state that server did not tell (not
     *         an app of its own, or not told yet) or this build cannot read is the unreadable app under its kept name
     */
    private static @NonNull HeldApp toldApp(@NonNull Row kept, @NonNull Source source, @NonNull Wording words) {
        KeptRow row = (KeptRow) kept;
        HeldRecords.Holder server = Objects.requireNonNull(ClusterLists.holderOf(row), "a held app's server");
        HeldApp told = AppStates.held(row.peer() + "-" + source.token() + "-" + row.key(), words);
        return told != null ? told : HeldApp.unreadable(row.key(), row.title(), server, words);
    }

    /**
     * @return the band naming the tabs of a linked server's app's page that still wait (they show only what runs on
     *         its server and are not brought here yet), from the tabs the page does not open (RecordTab.withheldTabs);
     *         null when none waits
     */
    private static @Nullable WidgetInstance waitingBand(@NonNull List<Microcopy> waiting, @NonNull String server,
                                                        @NonNull AccessContext access) {
        return waiting.isEmpty() ? null : notice(AlertVariant.INFO,
            access.text(HohenheimMicrocopy.HELD_APP.of("held_waiting_tabs_title").withArg("tabs", waiting)
                .withArg("count", waiting.size())),
            access.text(HohenheimMicrocopy.HELD_APP.of("held_app_waiting_tabs").withArg("server", server)));
    }

    /**
     * How a person who has no account on a linked server reaches the files and the command line of an app of theirs
     * there, which its page here does not open: each way a link does carry, said for the rights they hold.
     *
     * @return nothing for an app whose files and shell they hold no right on
     */
    private static @NonNull List<Microcopy> waysInto(@NonNull KeptRow app, HeldRecords.@NonNull Holder server,
                                                     @NonNull AccessContext access) {
        String code = app.code();
        if (code == null) {
            return List.of();
        }
        List<Microcopy> ways = new ArrayList<>();
        if (InstanceKinds.offers(app, WorkloadLane.FILES) && holds(access, app, HohenheimCapabilities.FILES_READ)) {
            String address = ClusterSftp.addressOn(UUID.fromString(server.key()));
            String user = HohenheimSftp.loginOf(access, code);
            ways.add(address == null || user == null
                ? HohenheimMicrocopy.HELD_APP.of("held_app_files_by_assistant").withArg("code", code)
                : HohenheimMicrocopy.HELD_APP.of("held_app_files_by_sftp").withArg("code", code)
                    .withArg("address", address).withArg("user", user).withArg("master", LinkedServers.ownName()));
        }
        if (holds(access, app, HohenheimCapabilities.EXEC)) {
            ways.add(HohenheimMicrocopy.HELD_APP.of("held_app_commands_by_assistant").withArg("code", code));
        }
        if (holds(access, app, HohenheimCapabilities.SHELL)) {
            ways.add(HohenheimMicrocopy.HELD_APP.of("held_app_shell_there").withArg("server", server.name()));
        }
        return ways;
    }

    private static boolean holds(@NonNull AccessContext access, @NonNull KeptRow app, @NonNull String capability) {
        return access.hasCapability(InstanceModel.MODEL_ID, app.subjectKey(), capability);
    }

    /**
     * A linked server's app's composition: the waiting tabs said in words, its Addresses card as its server keeps its
     * addresses (with what HTTPS gives each, as told, and its main one where that server's own page marks it) and Open
     * site where that server says visitors reach it, and its Details. An app its server keeps no address of (a stack,
     * an app not online yet) draws no Addresses card: its empty card here could only ask for an address this server
     * cannot add. Its Details then take the wide column, as a local stack's do, unless its live Resources card does.
     *
     * @param waiting    the names of the tabs its page does not open yet ({@link #waitingBand}), in strip order
     * @param ways       how the reader reaches its files and command line instead ({@link #waysInto}); none to say
     * @param protection its Protection card (who reaches it), from the paths and lists that server keeps; null for an
     *                   app none of whose sites serves HTTP
     * @param open       where its Open site goes, as its server told it; null for none
     * @param main       the address its server's own page marks as its main one (the told primary), null for none
     * @param resources  its live Resources card, a workload's: the gauges whose link that server streams, the disk
     *                   and volumes it measured, none else
     * @param more       the Details lines its kind adds after the facts every app page leads with
     */
    private static @NonNull WidgetTree heldWidgets(@NonNull HeldApp app, @NonNull List<Microcopy> waiting,
                                                   @NonNull List<Microcopy> ways,
                                                   @NonNull List<KeptRow> domains,
                                                   @Nullable WidgetInstance protection,
                                                   @NonNull List<WidgetFact> more, @Nullable String open,
                                                   @Nullable String main, @NonNull List<WidgetInstance> resources,
                                                   @NonNull AccessContext access) {
        Cells cells = app.cells();
        String server = app.held().name();
        List<WidgetInstance> top = new ArrayList<>();
        // The files of a person told how to open them are no tab to open on that server, where they have no account.
        addIfPresent(top, waitingBand(ways.isEmpty() ? waiting : waiting.stream()
            .filter(tab -> !FILES_TAB.key().equals(tab.key())).toList(), server, access));
        if (!ways.isEmpty()) {
            top.add(notice(AlertVariant.INFO, access.text(HohenheimMicrocopy.HELD_APP.of("held_app_ways_title")
                .withArg("server", server)), ways.stream().map(access::text).collect(Collectors.joining(" "))));
        }
        List<WidgetFact> facts = new ArrayList<>(identity(cells, null, server, access));
        facts.addAll(more);
        WidgetInstance details = details(facts);
        if (domains.isEmpty()) {
            List<WidgetInstance> wide = new ArrayList<>();
            addIfPresent(wide, protection);
            wide.addAll(resources);
            return wide.isEmpty() ? compose(top, List.of(details), List.of()) : compose(top, wide, List.of(details));
        }
        List<AppAddress> rows = new ArrayList<>();
        for (KeptRow domain : domains) {
            rows.add(heldAddress(domain, String.valueOf((Object) domain.get(SiteDomainModel.HOSTNAME)).equals(main),
                app.held(), access));
        }
        List<WidgetInstance> wide = new ArrayList<>();
        wide.add(card(HohenheimMicrocopy.APP_OVERVIEW.of("addresses"),
            new WidgetInstance(HohenheimWidgets.APP_ADDRESSES.id(), Map.of()).withData(rows),
            HohenheimMicrocopy.APP_OVERVIEW.of("open_site"), open, "up-right-from-square"));
        addIfPresent(wide, protection);
        wide.addAll(resources);
        return compose(top, wide, List.of(details));
    }

    /**
     * One address a linked server keeps of its app, as {@link #address} draws one of this server's: its HTTPS state as
     * that server told it (an exact name that told none reads as not used), a pattern as a pattern, its notes; no
     * link, since the address's own page is that server's.
     */
    private static @NonNull AppAddress heldAddress(@NonNull KeptRow domain, boolean main,
                                                   HeldRecords.@NonNull Holder server, @NonNull AccessContext access) {
        LocaleChain locales = access.conduit().getLocales();
        MessageResolver resolver = access.conduit().getMessageResolver();
        String hostname = String.valueOf((Object) domain.get(SiteDomainModel.HOSTNAME));
        List<String> notes = new ArrayList<>();
        if (main) {
            notes.add(text("main_address", locales, resolver));
        }
        if (!AppHealth.exact(domain)) {
            notes.add(text("pattern_note", locales, resolver));
            return new AppAddress(hostname, null, CertCoverage.PATTERN.label(), CertCoverage.PATTERN.variant(),
                String.join(" · ", notes));
        }
        if (Boolean.TRUE.equals(domain.get(SiteDomainModel.FORCE_SSL))) {
            notes.add(text("https_forced", locales, resolver));
        }
        StateLineCell https = DomainParts.told(domain, server, "https");
        return https == null || https.label() == null
            ? new AppAddress(hostname, null, CertCoverage.NOT_USED.label(), CertCoverage.NOT_USED.variant(),
                String.join(" · ", notes))
            : new AppAddress(hostname, null, https.label(), https.variant(), String.join(" · ", notes));
    }

    private static @NonNull WidgetInstance notice(@NonNull AlertVariant variant, @NonNull String title,
                                                  @NonNull String body) {
        return new WidgetInstance(AlertWidget.ID, Map.of("variant", variant.token())).withData(NoticeData.of(title,
            body));
    }

    // -- helpers ----------------------------------------------------------------------

    private static void addIfPresent(@NonNull List<WidgetInstance> widgets, @Nullable WidgetInstance widget) {
        if (widget != null) {
            widgets.add(widget);
        }
    }

    private static @NonNull WidgetInstance section(@NonNull String cssClass, @NonNull List<WidgetInstance> children) {
        return new WidgetInstance(SectionWidget.ID, Map.of("css_class", cssClass), new WidgetTree(children));
    }

    static @NonNull String text(@NonNull String key, @NonNull LocaleChain locales,
                                @Nullable MessageResolver resolver) {
        return HohenheimMicrocopy.APP_OVERVIEW.of(key).resolve(locales, resolver);
    }
}
