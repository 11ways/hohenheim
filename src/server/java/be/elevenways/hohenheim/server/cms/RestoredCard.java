package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.cluster.LinkState;
import be.elevenways.hohenheim.cluster.RestoredServer;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.cluster.ClusterRecords;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cluster.RestoredRecords;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolver;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelEntry;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.action.ActionState;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.peer.SharedModels;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.peer.PeerDifference;
import be.elevenways.zenit.server.peer.PeerRecords;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * What a linked server's page says once that server was put back to an earlier state: what this server remembers that
 * it no longer has, asked of it as the page is opened, and the button that goes on with what it has now.
 *
 * AIDEV-NOTE: the button carries the mark of exactly the difference its dialog names (PanelAction perItem), so a press
 * after that server lost something else is refused instead of forgetting what nobody was shown.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class RestoredCard {

    /** How many lost things of one kind a sentence names before it counts the rest. */
    private static final int NAMED = 5;

    /** Drawn by {@link #of} alone, under a dialog naming what is forgotten. */
    static final PanelAction<LinkedServerParts.ServerRow> GO_ON =
        PanelAction.<LinkedServerParts.ServerRow, String>places(LinkedServerParts.GO_ON, ActionPlacement.ROW,
                (request, name) -> CmsActionResult.refreshWithToast(words("linked_server_gone_on")
                    .withArg("name", name)))
            .perItem(LinkedServerParts.SEEN)
            .style(ActionStyle.OUTLINE)
            .confirmation(ConfirmationSpec.verb(words("linked_server_go_on"), words("linked_server_go_on_generic"),
                ActionStyle.DESTRUCTIVE))
            .build();

    private RestoredCard() {
    }

    /** @return what differs and the button, or why neither is known */
    static @NonNull RestoredServer of(@NonNull Row linked, LinkedServerParts.@NonNull ServerRow row,
                                      @Nullable Panel panel, @Nullable Conduit conduit, @NonNull AccessContext access,
                                      @NonNull LocaleChain locales, @Nullable MessageResolver resolver) {
        String name = String.valueOf((Object) linked.get(LinkedServerModel.NAME));
        PeerDifference difference = LinkState.of(linked) == LinkState.RESTORED ? ClusterRecords.compare(linked) : null;
        if (difference == null) {
            return new RestoredServer(List.of(words("linked_server_differs_unknown").withArg("name", name)), null);
        }
        if (!difference.unread().isEmpty()) {
            return new RestoredServer(List.of(words("linked_server_go_on_moving").withArg("name", name)), null);
        }
        List<Microcopy> lines = new ArrayList<>();
        List<Microcopy> forgotten = new ArrayList<>();
        int added = 0;
        int changed = 0;
        for (PeerDifference.OfModel kind : difference.models()) {
            added += kind.onlyThere();
            changed += kind.different();
            Model model = SharedModels.model(kind.model());
            if (kind.onlyHere().isEmpty() || model == null) {
                continue;
            }
            String what = words("linked_server_kind_count").withArg("count", kind.onlyHere().size())
                .withArg("kind", model.noun()).resolve(locales, resolver);
            String names = names(kind.onlyHere());
            int more = kind.onlyHere().size() - NAMED;
            lines.add(words("linked_server_lost").withArg("own", LinkedServers.ownName()).withArg("name", name)
                .withArg("what", what).withArg("names", names).withArg("more", Math.max(0, more)));
            forgotten.add(words("linked_server_forgets").withArg("what", what).withArg("names", names)
                .withArg("more", Math.max(0, more)));
        }
        if (added > 0) {
            lines.add(words("linked_server_differs_new").withArg("name", name).withArg("count", added));
        }
        if (changed > 0) {
            lines.add(words("linked_server_differs_changed").withArg("name", name).withArg("count", changed));
        }
        if (lines.isEmpty()) {
            lines.add(words("linked_server_differs_none").withArg("name", name));
        }
        RestoredRecords own = RestoredRecords.of(linked, difference);
        Microcopy whyNot = own.whyNot();
        if (whyNot != null) {
            lines.add(whyNot);
            return new RestoredServer(lines, null);
        }
        List<Microcopy> left = own.leftBehind();
        lines.addAll(left);
        forgotten.addAll(left);
        return new RestoredServer(lines, button(row, panel, conduit, access, name, difference.mark(), forgotten));
    }

    /** @return the press under the dialog naming what is forgotten, null when the viewer is offered none */
    private static @Nullable InvokeActionState button(LinkedServerParts.@NonNull ServerRow row, @Nullable Panel panel,
                                                      @Nullable Conduit conduit, @NonNull AccessContext access,
                                                      @NonNull String name, @NonNull String mark,
                                                      @NonNull List<Microcopy> forgotten) {
        PanelEntry servers = panel == null ? null : panel.entryBySlug(HohenheimSlugs.SERVERS);
        if (conduit == null || servers == null) {
            return null;
        }
        String page = CmsRoutes.subpage(panel.slug(), HohenheimSlugs.SERVERS, row.key(), RecordOverview.SLUG).toUrl();
        InvokeActionState offered = CmsSupport.tabOffer(new PanelRequest(panel, conduit, access, null), GO_ON, servers,
            row, LinkedServerPage.Remembered.SLUG, mark, page);
        if (offered == null) {
            return null;
        }
        ActionState.ConfirmationState declared = Objects.requireNonNull(offered.confirmation(), "declared above");
        Microcopy label = words("linked_server_go_on_with").withArg("name", name);
        InvokeActionState named = new InvokeActionState(offered.id(), label, offered.icon(), offered.style(),
            offered.target(), offered.confirmation(), offered.description(), offered.disabledReason(),
            offered.menuGroup(), offered.repeats());
        return named.withConfirmation(new ActionState.ConfirmationState(label,
            words("linked_server_go_on_body").withArg("own", LinkedServers.ownName()).withArg("name", name),
            declared.confirmLabel(), declared.cancelLabel(), declared.style(), null, declared.input(),
            declared.confirmIcon(), forgotten));
    }

    private static @NonNull String names(@NonNull List<PeerRecords.KeptEntry> lost) {
        List<String> names = new ArrayList<>();
        for (PeerRecords.KeptEntry entry : lost.subList(0, Math.min(NAMED, lost.size()))) {
            names.add(!entry.title().isBlank() ? entry.title() : entry.code() != null ? entry.code() : entry.key());
        }
        return String.join(", ", names);
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.LINKED_SERVER.of(key);
    }
}
