package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimWidgets;
import be.elevenways.hohenheim.cluster.ServerPeopleCard;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cluster.ServerPeople;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.auth.access.SubjectLookupProvider;
import be.elevenways.zenit.auth.access.SubjectLookupScope;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelEntry;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.widget.common.WidgetInstance;
import be.elevenways.zenit.widget.common.WidgetTree;
import be.elevenways.zenit.widget.common.builtin.CardWidget;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * "Who sees this server" on a linked server's page: whom it is kept to, and the way to change that.
 *
 * AIDEV-NOTE: the card posts {@link #CHANGE} from its own forms and asks its own questions, as these count and name the
 * people picked on the screen; adding to a kept server and taking off ask none and say yes themselves.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class PeopleCard {

    /** Drawn by {@link #of} alone, under forms of its own. */
    static final PanelAction<LinkedServerParts.ServerRow> CHANGE =
        PanelAction.<LinkedServerParts.ServerRow, Boolean>places(LinkedServerParts.PEOPLE, ActionPlacement.ROW,
                (request, changed) -> CmsActionResult.refreshWithToast(
                    words(Boolean.TRUE.equals(changed) ? "linked_server_people_saved" : "linked_server_people_same")))
            .confirmation(ConfirmationSpec.verb(words("linked_server_people"), words("linked_server_people_told"),
                ActionStyle.PRIMARY))
            .build();

    private PeopleCard() {
    }

    /** @return the card, null for a reader who is offered no change */
    static @Nullable WidgetInstance of(@NonNull Row linked, LinkedServerParts.@NonNull ServerRow row,
                                       @Nullable Conduit conduit, @NonNull AccessContext access) {
        UUID reader = access.accountId();
        Panel panel = conduit == null ? null : PanelRegistry.getBySlug(CmsSupport.panelSlug(conduit));
        PanelEntry servers = panel == null ? null : panel.entryBySlug(HohenheimSlugs.SERVERS);
        if (reader == null || servers == null) {
            return null;
        }
        String page = CmsRoutes.subpage(panel.slug(), HohenheimSlugs.SERVERS, row.key(), RecordOverview.SLUG).toUrl();
        InvokeActionState change = CmsSupport.tabOffer(new PanelRequest(panel, conduit, access, null), CHANGE, servers,
            row, LinkedServerPage.Remembered.SLUG, null, page);
        if (change == null) {
            return null;
        }
        ServerPeople.Sight sight = ServerPeople.sightOf(linked, reader);
        Instant since = linked.get(LinkedServerModel.KEPT_SINCE);
        ServerPeopleCard card = new ServerPeopleCard(String.valueOf((Object) linked.get(LinkedServerModel.NAME)),
            LinkedServers.ownName(), since != null, since == null ? null : words("linked_server_kept_since")
                .withArg("count", sight.people().size()).withArg("since", since),
            sight.people(), sight.others(), change, new SubjectLookupProvider(new SubjectLookupScope.People(),
                SubjectLookupProvider.Reach.DIRECTORY));
        return new WidgetInstance(CardWidget.ID, Map.of("title", words("linked_server_who_sees_title")),
            new WidgetTree(List.of(new WidgetInstance(HohenheimWidgets.SERVER_PEOPLE.id(), Map.of()).withData(card))));
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.LINKED_SERVER.of(key);
    }
}
