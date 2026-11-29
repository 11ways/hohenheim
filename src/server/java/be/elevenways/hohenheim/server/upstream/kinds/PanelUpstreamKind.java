package be.elevenways.hohenheim.server.upstream.kinds;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.sitetype.SiteRequestHandler;
import be.elevenways.hohenheim.server.upstream.UpstreamKindHandler;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.ServerZenitRuntime;
import be.elevenways.zenit.server.http.ZenitHttpServer;
import be.elevenways.zenit.server.setting.ServerSettings;

import java.net.URI;
import java.util.Map;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * This Hohenheim's own panel, served on the site's addresses: owned by a project, each address is that project's door
 * (ProjectDoors), where people sign in and find only the project's things.
 *
 * AIDEV-NOTE: the proxy keeps the visitor's Host header (SiteDispatcher, setRewriteHostHeader false), so the panel sees
 * the address the visitor typed and resolves the door from it; the forward goes to the panel's own listener on this
 * machine. A site of this kind owned by nobody is the panel's main address behind the proxy. Its settings hold the
 * project's mark and the mark's colour, the frame of the project's addresses (no column: the site is the store).
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public class PanelUpstreamKind implements UpstreamKindHandler {

    public static final Identifier ID = HohenheimIds.id("panel");
    public static final Schema SETTINGS_SCHEMA = new Schema();

    /**
     * The project whose address this site is: a fact the operator's "Address and look" tab writes, never ownership.
     *
     * AIDEV-NOTE: an address site is the operator's, held by nobody, so no project member manages or even sees it;
     * a panel site somebody holds is no project's address whatever this says (ProjectDoors). Administrator-only like
     * every setting not declaring SiteManagerSettings.MANAGER_CHANGES.
     */
    public static final IntegerField PROJECT = SETTINGS_SCHEMA.addField(IntegerField.builder("project")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("project")).build());

    /** The letter or two drawn beside the project's name on its addresses. */
    public static final StringField MARK = SETTINGS_SCHEMA.addField(StringField.builder("mark")
        .label(HohenheimMicrocopy.PROJECT.of("project_mark"))
        .help(HohenheimMicrocopy.PROJECT.of("project_mark_help")).build());

    /** The colour the mark wears: a hue that rotates (ColorHue), stored by its token. */
    public static final EnumField MARK_HUE = SETTINGS_SCHEMA.addField(hueField());

    private static @NonNull EnumField hueField() {
        EnumField.Builder field = EnumField.builder("hue").label(HohenheimMicrocopy.PROJECT.of("project_mark_hue"))
            .help(HohenheimMicrocopy.PROJECT.of("project_mark_hue_help"));
        for (ColorHue hue : ColorHue.values()) {
            if (hue.rotates()) {
                field.value(hue.token(), hue.label());
            }
        }
        return field.build();
    }

    /** @return the id of the project whose address the site is, null for none */
    public static @Nullable Integer projectOf(@NonNull Row site) {
        Object project = settingsOf(site).get(PROJECT.getName());
        if (project instanceof Number number) {
            return number.intValue();
        }
        return project instanceof String text && !text.isBlank() && text.strip().chars().allMatch(Character::isDigit)
            ? Integer.valueOf(text.strip()) : null;
    }

    /** @return the mark a project's address site carries, null for none */
    public static @Nullable String markOf(@NonNull Row site) {
        Object mark = settingsOf(site).get(MARK.getName());
        return mark instanceof String text && !text.isBlank() ? text.strip() : null;
    }

    /** @return the colour of the mark a project's address site carries, null for an unset or unknown one */
    public static @Nullable ColorHue hueOf(@NonNull Row site) {
        Object token = settingsOf(site).get(MARK_HUE.getName());
        BadgeColor color = BadgeColor.find(token instanceof String text ? text : null);
        return color == null ? null : color.hue();
    }

    private static @NonNull Map<String, Object> settingsOf(@NonNull Row site) {
        return RawValues.map(site.get(SiteModel.SETTINGS));
    }

    @Override
    public Identifier typeId() { return ID; }

    @Override
    public String getDisplayName() { return "This panel"; }

    @Override
    public Icon getIcon() { return Icon.of("house"); }

    @Override
    public BadgeColor color() { return ColorHue.VIOLET; }

    @Override
    public Schema getSchema() { return SETTINGS_SCHEMA; }

    @Override
    public SiteRequestHandler createHandler(Row site, Map<String, Object> settings) {
        return (exchange, forwarder) -> forwarder.forwardTo(panelAddress());
    }

    /** @return the panel's own listener on this machine, the port it is bound to once running */
    static URI panelAddress() {
        ServerZenitRuntime runtime = ServerZenitRuntime.INSTANCE;
        ZenitHttpServer server = runtime == null ? null : runtime.getHttpServer();
        int port = server != null ? server.getPort() : ServerZenitRuntime.configuredPort();
        String bound = ServerSettings.VALUES.getValue(ServerSettings.Network.BIND_ADDRESS);
        String host = bound == null || bound.isBlank() || bound.equals("0.0.0.0") || bound.equals("::")
            ? "127.0.0.1" : bound.contains(":") ? "[" + bound + "]" : bound;
        return URI.create("http://" + host + ":" + port + "/");
    }
}
