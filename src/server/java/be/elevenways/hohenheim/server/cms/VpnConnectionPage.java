package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.VpnConnectionModel;
import be.elevenways.hohenheim.server.vpn.VpnConnections;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.PanelPage;
import be.elevenways.zenit.cms.server.page.PageActions;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.Permission;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Settings, VPN (board FO154 frame 6): the one VPN connection as the operator's page, its Save and its Test the
 * connection operations' PAGE forms, and what the last asking found.
 *
 * AIDEV-NOTE: one form, never a list: there is one connection per installation. The token field is always empty (a
 * secret is never drawn); left empty, the stored token stays for the same address.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class VpnConnectionPage extends PanelPage {

    /** Save: the address and the token, asked of the VPN before anything is stored. */
    static final PanelAction<Object> SAVE = PanelAction.<Object, Microcopy>places(VpnOperations.CONNECTION_SET,
            ActionPlacement.PAGE, (request, said) -> CmsActionResult.refreshWithToast(said))
        .transport(VpnOperations.REVISION.getName())
        .confirmation(ConfirmationSpec.builder().title(HohenheimMicrocopy.VPN.of("vpn_page_title"))
            .confirmLabel(HohenheimMicrocopy.VPN.of("vpn_save")).build())
        .build();

    /** Test the connection: how many devices the VPN knows, said in a toast and kept for the page's line. */
    static final PanelAction<Object> TEST = PanelAction.<Object, Microcopy>places(VpnOperations.CONNECTION_TEST,
            ActionPlacement.PAGE, (request, said) -> CmsActionResult.refreshWithToast(said))
        .confirmation(ConfirmationSpec.of(HohenheimMicrocopy.VPN.of("vpn_test"), HohenheimMicrocopy.VPN.of("vpn_test"),
            HohenheimMicrocopy.VPN.of("vpn_test_description"), ActionStyle.DEFAULT))
        .build();

    @Override public @NonNull Identifier id() { return HohenheimIds.id("vpn_connection"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.VPN.of("vpn_page_title"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.VPN; }
    @Override public @NonNull Icon icon() { return Icon.of("network-wired"); }
    @Override public @NonNull List<PanelAction<Object>> actions() { return List.of(SAVE, TEST); }

    @Override
    public @Nullable Microcopy description() {
        return HohenheimMicrocopy.VPN.of("vpn_lead");
    }

    /** An operator's: the token reaches every device's access rules. */
    @Override
    public @Nullable Permission requiredPermission() {
        return HohenheimSources.ADMIN_ACCESS;
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request) {
        Row row = VpnConnections.stored();
        String address = row == null ? null : row.get(VpnConnectionModel.ADDRESS);
        Map<String, Object> vars = new HashMap<>();
        vars.put("title", HohenheimMicrocopy.VPN.of("vpn_page_title").asString(request.conduit()));
        vars.put("pageLead", HohenheimMicrocopy.VPN.of("vpn_lead"));
        Microcopy refusal = VpnOperations.refusal(row);
        vars.put("refusal", refusal);
        if (refusal != null) vars.put("refusalText", VpnOperations.refusalText());
        Map<String, Object> presets = new HashMap<>();
        if (address != null) presets.put(VpnOperations.ADDRESS.getName(), address);
        // A refused form keeps its original revision, never fresh consent beside the posted switches.
        Map<String, Object> posted = PageActions.refusedValues(request, SAVE.id());
        String revision = VpnOperations.REVISION.getName();
        presets.put(revision, posted == null ? VpnConnections.revision(row) : posted.getOrDefault(revision, ""));
        presets.put(VpnOperations.SEND_PRIVATE_NAMES.getName(),
            row != null && Boolean.TRUE.equals(row.get(VpnConnectionModel.SEND_PRIVATE_NAMES)));
        presets.put(VpnOperations.OPEN_NETWORKS.getName(),
            row != null && Boolean.TRUE.equals(row.get(VpnConnectionModel.OPEN_NETWORKS)));
        presets.put(VpnOperations.SEND_SITE_NAMES.getName(),
            row != null && Boolean.TRUE.equals(row.get(VpnConnectionModel.SEND_SITE_NAMES)));
        presets.put(VpnOperations.LAN_ROUTE.getName(), row != null && row.get(VpnConnectionModel.LAN_SERVER) != null);
        if (row != null) {
            Integer routing = row.get(VpnConnectionModel.LAN_SERVER);
            Row server = routing == null ? null : Models.get(HostModel.class).findById(routing);
            if (server != null) presets.put(VpnOperations.LAN_SERVER.getName(), server.get(HostModel.NAME));
            String ranges = row.get(VpnConnectionModel.LAN_RANGES);
            if (ranges != null) presets.put(VpnOperations.LAN_RANGES.getName(), ranges);
            String groups = row.get(VpnConnectionModel.LAN_GROUPS);
            if (groups != null) presets.put(VpnOperations.LAN_GROUPS.getName(), groups);
            String lanName = row.get(VpnConnectionModel.LAN_NAME);
            if (lanName != null) presets.put(VpnOperations.LAN_NAME.getName(), lanName);
        }
        if (PageActions.open(request, this, SAVE.id(), presets) instanceof PageActions.Form save) {
            vars.put("save", save.state());
        }
        if (address != null && PageActions.open(request, this, TEST.id()) instanceof PageActions.Form test) {
            vars.put("test", test.state());
        }
        vars.put("lines", VpnOperations.stateLines(row));
        vars.put("panelUrl", address == null ? "" : address);
        return new RenderTemplateResult(HohenheimTemplateIds.VPN_CONNECTION, vars);
    }
}
