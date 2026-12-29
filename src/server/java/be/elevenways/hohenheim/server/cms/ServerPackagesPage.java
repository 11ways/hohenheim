package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.host.InstalledPackageLine;
import be.elevenways.hohenheim.server.host.system.SystemHeld;
import be.elevenways.hohenheim.server.host.system.SystemState;
import be.elevenways.hohenheim.server.host.system.SystemUpdates;
import be.elevenways.hohenheim.server.host.system.SystemWords;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.peer.KeptRow;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Every package installed on a server, behind a search: read from the server when this page is opened and never before.
 *
 * AIDEV-NOTE: a page of its own under the System tab, so its thousand-odd rows travel with no other page, and at most
 * {@link #SHOWN} of them with this one.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ServerPackagesPage implements RecordTab.Rendered<Row> {

    static final String SLUG = "packages";
    private static final String SEARCH = "q";
    private static final int SHOWN = 100;

    @Override public @NonNull Identifier id() { return HohenheimIds.id("server_packages"); }
    @Override public @NonNull Microcopy label() { return SystemTab.words("packages_page"); }
    @Override public @NonNull String slug() { return SLUG; }
    @Override public @NonNull Icon icon() { return Icon.of("cubes"); }
    @Override public boolean inTabs() { return false; }
    @Override public @Nullable String standsUnder() { return HohenheimSlugs.Tab.SYSTEM; }
    @Override public boolean servesHeld() { return true; }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row server) {
        String asked = request.address().queryParam(SEARCH);
        String search = asked == null ? "" : asked.strip();
        String trouble = null;
        List<SystemState.Installed> all = List.of();
        try {
            all = server instanceof KeptRow held ? SystemHeld.installed(held, request.access())
                : SystemUpdates.installed(server);
        } catch (SystemUpdates.NotAnswered silent) {
            trouble = request.access().text(SystemWords.reason(String.valueOf(silent.getMessage())));
        } catch (DomainRefusal | Violations silent) {
            trouble = request.access().text(SystemTab.words("why_no_answer"));
        }
        String wanted = search.toLowerCase(Locale.ROOT);
        List<SystemState.Installed> found = all.stream().filter(each -> each.name().toLowerCase(Locale.ROOT)
            .contains(wanted) || each.what().toLowerCase(Locale.ROOT).contains(wanted)).toList();
        Map<String, Object> vars = new HashMap<>();
        vars.put("title", CmsSupport.pageTitle(request.conduit(), HohenheimMicrocopy.SYSTEM_UPDATES,
            SystemTab.nameOf(server)));
        vars.put("head", recordHead(request.conduit()));
        vars.put("search", search);
        vars.put("trouble", trouble);
        vars.put("counted", request.access().text(SystemTab.words(found.size() > SHOWN ? "packages_first"
            : "packages_found").withArg("shown", Math.min(SHOWN, found.size())).withArg("count", found.size())));
        vars.put("packages", found.stream().limit(SHOWN).map(each -> new InstalledPackageLine(each.name(), each.what(),
            each.version())).toList());
        return new RenderTemplateResult(HohenheimTemplateIds.SERVER_PACKAGES, vars);
    }
}
