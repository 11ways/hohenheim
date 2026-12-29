package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Objects;
import java.util.function.Function;

/**
 * A tab of a server whose content another entry's page of that same server draws: a linked server is a link in the
 * Servers list and a kept machine under Hosts, and with these in both strips its two pages read as one.
 *
 * AIDEV-NOTE: it draws nothing and holds no fact: its address answers with the other page's, which judges the reader
 * itself. Localized content: none.
 *
 * @param name  its name among this app's tabs
 * @param slug  its own slug in the strip it stands in
 * @param entry the entry whose page draws it
 * @param tab   that page's tab
 * @param key   the server's key there, null for one without such a page, whose strip then lacks this tab
 * @author Jelle De Loecker
 * @since  0.10.0
 */
record SameServerTab<T>(@NonNull String name, @NonNull Microcopy label, @NonNull String slug, @NonNull Icon icon,
                        @NonNull String entry, @NonNull String tab, @NonNull Function<T, @Nullable String> key)
        implements RecordTab.Rendered<T> {

    @Override public @NonNull Identifier id() { return HohenheimIds.id(this.name); }
    @Override public boolean servesHeld() { return true; }
    @Override public boolean servesSilentHeld() { return true; }

    @Override
    public boolean visibleFor(@NonNull T server, @NonNull AccessContext access) {
        return this.key.apply(server) != null;
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull T server) {
        return request.conduit().softRedirect(CmsRoutes.subpage(request.panelSlug(), this.entry,
            Objects.requireNonNull(this.key.apply(server), "a tab without its page is not visible"), this.tab));
    }
}
