package be.elevenways.hohenheim.server.project;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.upstream.kinds.PanelUpstreamKind;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.auth.model.RecordGrantModel;
import be.elevenways.zenit.auth.server.GroupDoors;
import be.elevenways.zenit.auth.server.AccountFrame;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.common.render.CmsShellFunctions;
import be.elevenways.zenit.cms.common.render.CmsTemplateIds;
import be.elevenways.zenit.cms.server.page.CmsErrorPageProvider;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.routing.Door;
import be.elevenways.zenit.common.brand.BrandEndpoints;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.ErrorResponse;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.routing.Endpoint;
import be.elevenways.zenit.server.http.Doors;
import be.elevenways.zenit.server.http.ErrorPageProviders;
import be.elevenways.zenit.server.http.Middleware;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A project's addresses as doors of its permission group (zenit-auth {@link GroupDoors}): the exact hostnames of an
 * enabled site of {@link PanelUpstreamKind} whose settings name the project ({@link PanelUpstreamKind#PROJECT}) and
 * that nobody holds. There a person signs in, holds of the project what its role carries, and finds the delegated
 * panel ({@code /manage}) narrowed to the project's things, under the project's name and the mark its address site
 * carries.
 *
 * AIDEV-NOTE: the address is a SITE, so its certificate, DNS, unknown-host answer and proxy route are the site's,
 * unchanged. Giving a project an address is the operator's act, so the site is the operator's: the project is a
 * fact on the site's kind settings, never its ownership (an adopted site would be a thing of the project, which its
 * people manage and see as an app). A panel site anybody holds a manage grant on is no door, so a tenant's own site
 * naming a project in its settings never becomes that project's address. The door serves the landing, the delegated
 * panel and the brand's stylesheet and icon; zenit-auth adds its sign-in pages, sign-out, the account page and the
 * channel socket; every other route (the operator panel, the API, the assistant tools) is not found there. Core keeps
 * each host's answer until one of the models it is read from is written ({@link #READS}).
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class ProjectDoors {

    /** The panels' own error page, which draws a refusal in the shell of the panel pinned on the request. */
    private static final CmsErrorPageProvider PANEL_ERRORS = new CmsErrorPageProvider();

    /** The installed pin of the address's panel, once per JVM. */
    private static final AtomicReference<Middleware> DOOR_PANEL = new AtomicReference<>();

    /** What a host's door is read from: its domain, its site, the site's holders, the project's name. */
    private static final Set<Identifier> READS = Set.of(
        SiteDomainModel.MODEL_ID, SiteModel.MODEL_ID, RecordGrantModel.MODEL_ID, ProjectModel.MODEL_ID);

    private static boolean installed;

    private ProjectDoors() {
    }

    /** Idempotent: a test host boots the wiring more than once in one JVM. */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        GroupDoors.install(ProjectDoors::holderOf, READS, ProjectDoors::serves);
        // At its address a person invited into the project is led to the invitation instead of only out.
        GroupDoors.INVITATIONS.install(ProjectPeople::invitationAtDoor);
        // On the main address the person's own account lists his projects' addresses, a way to each.
        GroupDoors.ADDRESSES.install(new GroupDoors.Addresses() {
            @Override
            public @NonNull Microcopy title() {
                return HohenheimMicrocopy.PROJECT.of("account_projects");
            }

            @Override
            public @NonNull List<GroupDoors.Address> of(@NonNull Set<UUID> groups) {
                return addressesOfGroups(groups);
            }
        });
        // At its address the person's own account stands in the address's shell, its rail beside it like every other
        // page there (board FO135); elsewhere it keeps zenit-auth's card.
        AccountFrame.SEAM.install(new AccountFrame(ProjectDoors::accountFrame));
        // A refusal at the address is drawn in the address's own shell, as one of its own pages' is: one not-found
        // there for everyone. A route naming another panel (/admin) is that panel's no more there, so the panels' own
        // error page, asked first, draws its refusal in the address's shell even for an operator who may open the
        // other panel; a route naming no panel is drawn there by this module's error page.
        Middleware.installOnce(DOOR_PANEL, HohenheimIds.id("project_door_panel"), Doors.WEIGHT - 1,
            (middlePath, conduit) -> pinDoorPanel(conduit));
        ErrorPageProviders.register(ProjectDoors::errorPage);
    }

    /**
     * Pins the address's panel on a request at a project's address whose route names another panel: the door's gate
     * refuses that route, and its refusal is the address's.
     *
     * @return null, so the request goes on to the door's gate
     */
    private static @Nullable ActionResult<?> pinDoorPanel(@NonNull Conduit conduit) {
        Panel named = CmsShellFunctions.currentPanel(conduit);
        Panel manage = named == null ? null : doorPanel(conduit);
        if (manage != null && named != manage) {
            CmsShellFunctions.pinPanel(conduit, manage);
        }
        return null;
    }

    /**
     * @return the frame of an account page: at a project's address the manage panel's shell, pinned on the request (an
     *         account URL names no panel), else zenit-auth's own card
     */
    private static @NonNull Identifier accountFrame(@NonNull Conduit conduit) {
        Panel manage = doorPanel(conduit);
        if (manage == null) {
            return AccountFrame.CARD.frame(conduit);
        }
        CmsShellFunctions.pinPanel(conduit, manage);
        return CmsTemplateIds.PAGE_FRAMED;
    }

    /**
     * @return a refusal at a project's address on a route naming no panel, drawn as the address panel's own refusals
     *         are, in its shell for whoever may open it; null elsewhere and on a route naming a panel, which the
     *         panels' error page draws itself (another panel's in the address's shell, {@link #pinDoorPanel})
     */
    private static @Nullable RenderTemplateResult errorPage(@NonNull Conduit conduit, @NonNull ErrorResponse error) {
        Panel manage = doorPanel(conduit);
        if (manage == null || CmsShellFunctions.currentPanel(conduit) != null) {
            return null;
        }
        CmsShellFunctions.pinPanel(conduit, manage);
        return PANEL_ERRORS.errorPage(conduit, error);
    }

    /** @return the panel a project's address serves when the request came through one, else null */
    private static @Nullable Panel doorPanel(@NonNull Conduit conduit) {
        return GroupDoors.groupOf(Door.of(conduit)) == null ? null : PanelRegistry.getBySlug(HohenheimSlugs.MANAGE);
    }

    /** @return the project group whose door the host is, with the project's name and mark; null when it is none */
    static GroupDoors.@Nullable Holder holderOf(@NonNull String host) {
        for (Row domain : Models.get(SiteDomainModel.class).find()
                .where(SiteDomainModel.HOSTNAME.eq(host))
                .where(SiteDomainModel.MATCH_TYPE.eq(SiteDomainModel.MATCH_EXACT))
                .all()) {
            Integer siteId = domain.get(SiteDomainModel.SITE_ID);
            Row site = siteId == null ? null : Models.get(SiteModel.class).find()
                .where(SiteModel.ID.eq(siteId))
                .where(SiteModel.UPSTREAM_KIND.eq(PanelUpstreamKind.ID.toString()))
                .where(SiteModel.ENABLED.eq(true))
                .first();
            Integer projectId = site == null ? null : PanelUpstreamKind.projectOf(site);
            Set<String> holders = projectId == null ? null
                : HohenheimAccess.manageSubjectsOf(SiteModel.MODEL_ID, siteId);
            if (holders == null || !holders.isEmpty()) {
                continue;
            }
            Row project = Models.get(ProjectModel.class).findById(projectId);
            UUID group = project == null ? null : project.get(ProjectModel.GROUP_ID);
            if (group != null) {
                return new GroupDoors.Holder(group, project.get(ProjectModel.NAME), PanelUpstreamKind.markOf(site),
                    PanelUpstreamKind.hueOf(site));
            }
        }
        return null;
    }

    /**
     * The project's address sites: the sites of {@link PanelUpstreamKind} whose settings name it, enabled or not,
     * oldest first; one read of the panel sites (an installation keeps a handful) whatever the project holds.
     */
    public static @NonNull List<Row> addressSitesOf(@NonNull Row project) {
        Integer projectId = project.get(ProjectModel.ID);
        List<Row> sites = new ArrayList<>();
        for (Row site : Models.get(SiteModel.class).find()
                .where(SiteModel.UPSTREAM_KIND.eq(PanelUpstreamKind.ID.toString()))
                .orderBy(SiteModel.ID, SortOrder.ASC)
                .all()) {
            if (projectId != null && projectId.equals(PanelUpstreamKind.projectOf(site))) {
                sites.add(site);
            }
        }
        return sites;
    }

    /** @return the addresses of the project's address sites, their names in the order they were added */
    public static @NonNull List<Row> addressesOf(@NonNull Row project) {
        List<Integer> sites = new ArrayList<>();
        for (Row site : addressSitesOf(project)) {
            sites.add(site.get(SiteModel.ID));
        }
        return sites.isEmpty() ? List.of() : Models.get(SiteDomainModel.class).find()
            .where(SiteDomainModel.SITE_ID.in(sites))
            .orderBy(SiteDomainModel.ID, SortOrder.ASC)
            .all();
    }

    /**
     * @return the addresses of the projects whose groups these are, each by its project's name, oldest first: the
     *         doors {@link #holderOf} answers for, read in a fixed number of reads whatever the projects number
     */
    static @NonNull List<GroupDoors.Address> addressesOfGroups(@NonNull Set<UUID> groups) {
        Map<UUID, Row> projects = groups.isEmpty() ? Map.of() : Projects.byGroup(groups);
        if (projects.isEmpty()) {
            return List.of();
        }
        Map<Integer, Row> byId = new HashMap<>();
        for (Row project : projects.values()) {
            byId.put(project.get(ProjectModel.ID), project);
        }
        Map<Integer, Row> sites = new LinkedHashMap<>();
        for (Row site : Models.get(SiteModel.class).find()
                .where(SiteModel.UPSTREAM_KIND.eq(PanelUpstreamKind.ID.toString()))
                .where(SiteModel.ENABLED.eq(true))
                .orderBy(SiteModel.ID, SortOrder.ASC)
                .all()) {
            Integer project = PanelUpstreamKind.projectOf(site);
            if (project != null && byId.containsKey(project)) {
                sites.put(site.get(SiteModel.ID), byId.get(project));
            }
        }
        // A site anybody holds is no door (holderOf), and unreadable grants make none (fail closed).
        Map<String, Set<String>> holders = sites.isEmpty() ? Map.of()
            : HohenheimAccess.manageSubjectsOfAll(SiteModel.MODEL_ID, sites.keySet());
        if (holders == null) {
            return List.of();
        }
        sites.keySet().removeIf(site -> !holders.getOrDefault(String.valueOf(site), Set.of("unread")).isEmpty());
        if (sites.isEmpty()) {
            return List.of();
        }
        List<GroupDoors.Address> addresses = new ArrayList<>();
        for (Row domain : Models.get(SiteDomainModel.class).find()
                .where(SiteDomainModel.SITE_ID.in(new ArrayList<>(sites.keySet())))
                .where(SiteDomainModel.MATCH_TYPE.eq(SiteDomainModel.MATCH_EXACT))
                .orderBy(SiteDomainModel.ID, SortOrder.ASC)
                .all()) {
            Row project = sites.get(domain.get(SiteDomainModel.SITE_ID));
            addresses.add(new GroupDoors.Address(String.valueOf((Object) project.get(ProjectModel.NAME)),
                "https://" + domain.get(SiteDomainModel.HOSTNAME) + "/"));
        }
        return addresses;
    }

    /** @return whether a project's door serves the route: its landing, the delegated panel, the brand's files */
    static boolean serves(@Nullable Endpoint<?> endpoint, @NonNull String path) {
        String panel = "/" + HohenheimSlugs.MANAGE;
        return path.equals("/") || path.equals(panel) || path.startsWith(panel + "/")
            || endpoint == BrandEndpoints.BRAND_CSS || endpoint == BrandEndpoints.FAVICON;
    }
}
