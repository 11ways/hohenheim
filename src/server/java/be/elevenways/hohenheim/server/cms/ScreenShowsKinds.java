package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.host.ServerGlassView;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.host.ScreenShows;
import be.elevenways.hohenheim.server.host.ServerScreens;
import be.elevenways.hohenheim.server.instance.VmKind;
import be.elevenways.hohenheim.server.traffic.HohenheimTraffic;
import be.elevenways.hohenheim.traffic.ActivityAsk;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.operation.OperationForms;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.ThemeField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.ColorThemes;
import be.elevenways.zenit.common.ui.ThemeLook;
import be.elevenways.zenit.common.ui.ThemeMode;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * The kinds of what a server's own screen shows, in the order its choice offers them: its console, the server itself,
 * Traffic, the screen of an app, a web address, nothing (board FO157 screen 6, FO163 screen 2). Each says how it is
 * chosen, said and drawn on the screen's page (board FO157 screen 7, FO163 screen 1).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public final class ScreenShowsKinds {

    /**
     * The choice's entry naming the site (an address, in the board's words) a Traffic picture shows; left out, every
     * site. Not "address": the web address kind's entry has that name in the same form.
     */
    public static final String TRAFFIC_ADDRESS = "traffic_address";

    /** The choice's entry naming the app whose screen shows. */
    public static final String APP = "app";

    /** The choice's entry holding a web address. */
    public static final String ADDRESS = "address";

    /** The choice's entry holding the look the server itself is drawn in on its screen. */
    public static final String LOOK = "look";

    /** The look a screen showing the server itself starts in: the standard theme, dark (ruling on board FO163). */
    public static final ThemeLook STARTING_LOOK = new ThemeLook(ColorThemes.LIGHT, ThemeMode.DARK);

    /**
     * What an outside address may be: http or https, without a quote, space or backslash, as the helper's screen-show
     * arm judges it again on its own ({@code plain_address}, bound by PrivilegedHelperDriftTest).
     */
    public static final String PLAIN_ADDRESS = "^https?://[A-Za-z0-9._~:/?#@!$&()*+,;=%-]{1,4080}$";

    private static final Pattern ADDRESS_RULE = Pattern.compile(PLAIN_ADDRESS);

    public static final ScreenShows CONSOLE = declare(new Console());
    public static final ScreenShows ITSELF = declare(new Itself());
    public static final ScreenShows TRAFFIC = declare(new Traffic());
    public static final ScreenShows APP_SCREEN = declare(new AppScreen());
    public static final ScreenShows WEB = declare(new Address());
    public static final ScreenShows NOTHING = declare(new Nothing());

    private ScreenShowsKinds() {
    }

    private static @NonNull ScreenShows declare(@NonNull ScreenShows shows) {
        ServerScreens.declare(shows);
        return shows;
    }

    /** @return the Traffic a choice shows, null for a choice of anything else */
    public static @Nullable ActivityAsk trafficOf(ServerScreens.@NonNull Chosen chosen) {
        if (chosen.shows() != TRAFFIC) {
            return null;
        }
        return chosen.value() == null ? ActivityAsk.every() : ActivityAsk.site(chosen.value());
    }

    /** @return the app whose screen a choice shows, null for a choice of anything else */
    public static @Nullable Integer appOf(ServerScreens.@NonNull Chosen chosen) {
        return chosen.shows() == APP_SCREEN ? RawValues.parsedInt(chosen.value()) : null;
    }

    /**
     * @return the look a choice of the server itself is drawn in, as a server's screen keeps it: its starting look for
     *         a value naming none, or a theme this build does not draw; a stored Follow device as Dark
     */
    public static @NonNull ThemeLook lookOf(@Nullable String value) {
        ThemeLook look = ThemeLook.parse(value);
        return look == null ? STARTING_LOOK : kept(look);
    }

    /**
     * AIDEV-NOTE: the picker's third mode, Follow device, has no device to follow on a server's glass (nobody's
     * screen): it is held as Dark, the ruling on board FO163, since pl-theme-selector offers no way to leave it out.
     *
     * @return the look as a server's screen keeps it
     */
    private static @NonNull ThemeLook kept(@NonNull ThemeLook look) {
        return look.mode() == ThemeMode.DEVICE ? look.in(ThemeMode.DARK) : look;
    }

    /**
     * @param holder the page's reader, whose language the words are in
     * @return the words a picture of Hohenheim draws on the glass: a heading, a line under it, the server's name
     */
    private static ScreenShows.@NonNull Picture glassWords(@NonNull AccessContext holder, @NonNull Row server,
                                                      @NonNull Microcopy heading, @NonNull Microcopy lead) {
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("heading", holder.text(heading));
        vars.put("lead", holder.text(lead));
        vars.put("server", ServerScreens.machineOf(server).name());
        return new ScreenShows.Picture(HohenheimTemplateIds.SCREEN_WORDS, vars);
    }

    /** Its console: what every server shows by itself; the unit stops. */
    private static final class Console implements ScreenShows {

        @Override public @NonNull String token() { return ServerScreens.CONSOLE; }
        @Override public @NonNull Helper helper() { return Helper.CONSOLE; }
        @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_console"); }

        @Override
        public @NonNull Microcopy lead() {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_console_lead");
        }

        @Override
        public @Nullable String takes(@NonNull String text, @NonNull AccessContext caller) {
            return this.token().equals(text) ? "" : null;
        }

        @Override
        public @NonNull Microcopy words(@NonNull String server, @Nullable String value) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_shows_console");
        }
    }

    /** Checks literal choices before a command claim; record codes still resolve as the caller. */
    static void checkScreenText(@Nullable Object given) {
        if (given == null) return;
        String text = String.valueOf(given).strip();
        for (ScreenShows choice : ServerScreens.kinds()) {
            if (choice instanceof Literal literal && literal.takes(text) != null) return;
        }
    }

    /** A literal has the same parser before admission to the command and at execution. */
    private interface Literal extends ScreenShows {
        @Nullable String takes(@NonNull String text);

        @Override
        default @Nullable String takes(@NonNull String text, @NonNull AccessContext caller) {
            return takes(text);
        }
    }

    /** The server itself: its name, address, apps, figures and what happened lately, in a look of its own. */
    private static final class Itself implements Literal {

        private static final FormEntry LOOK_ENTRY = Plain.of(ThemeField.builder(LOOK)
            .label(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_look"))
            .help(HohenheimMicrocopy.HELP.of("screen_look")).defaultValue(STARTING_LOOK.spelled()).build());

        @Override public @NonNull String token() { return "itself"; }
        @Override public @NonNull Helper helper() { return Helper.PAGE; }
        @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_itself"); }

        @Override
        public @NonNull Microcopy lead() {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_itself_lead");
        }

        @Override
        public @NonNull List<FormEntry> entries() {
            return List.of(LOOK_ENTRY);
        }

        @Override
        public @Nullable String valueFrom(OperationInput.@NonNull Values values, @NonNull AccessContext caller) {
            Object given = values.get(LOOK);
            if (given == null || String.valueOf(given).isBlank()) {
                return STARTING_LOOK.spelled();
            }
            ThemeLook look = ThemeLook.parse(String.valueOf(given));
            if (look == null) {
                throw Violations.ofField(LOOK, given, HohenheimMicrocopy.VIOLATIONS.of("screen_look_unknown"));
            }
            return kept(look).spelled();
        }

        @Override
        public @Nullable String takes(@NonNull String text) {
            if (this.token().equals(text)) {
                return STARTING_LOOK.spelled();
            }
            String named = ServerScreens.valueNamed(this, text);
            if (named == null) {
                return null;
            }
            ThemeLook look = ThemeLook.parse(named);
            if (look == null) {
                throw Violations.ofField("screen", text, HohenheimMicrocopy.VIOLATIONS.of("screen_look_unknown"));
            }
            return kept(look).spelled();
        }

        @Override
        public @NonNull Microcopy words(@NonNull String server, @Nullable String value) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_shows_itself").withArg("server", server);
        }

        @Override
        public boolean readsLocalNetwork() {
            return true;
        }

        @Override
        public @NonNull Drawn drawn(@NonNull Row server, @Nullable String value, ServerScreens.@NonNull Asked asked) {
            // The look is drawn on the page's own element: another look is drawn anew, a changed figure in place.
            return new Drawn(new ServerScreens.Chosen(this, lookOf(value).spelled()).spelled(), null);
        }

        @Override
        public @NonNull Picture picture(@NonNull Row server, @Nullable String value, @NonNull Drawn drawn,
                                        @NonNull AccessContext holder, @NonNull String token) {
            ThemeLook look = lookOf(value);
            Map<String, Object> vars = new LinkedHashMap<>();
            vars.put("theme", look.dataTheme());
            vars.put("mode", look.dataMode());
            vars.put("view", ServerGlass.of(server, holder));
            return new Picture(HohenheimTemplateIds.SCREEN_ITSELF, vars);
        }

        @Override
        public @NonNull ServerGlassView inPlace(@NonNull Row server, @Nullable String value,
                                                @NonNull AccessContext reader) {
            return ServerGlass.of(server, reader);
        }
    }

    /** Nothing: the compositor holds the display with every output switched off. */
    private static final class Nothing implements ScreenShows {

        @Override public @NonNull String token() { return "nothing"; }
        @Override public @NonNull Helper helper() { return Helper.NOTHING; }
        @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_nothing"); }

        @Override
        public @NonNull Microcopy lead() {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_nothing_lead");
        }

        @Override
        public @Nullable String takes(@NonNull String text, @NonNull AccessContext caller) {
            return this.token().equals(text) ? "" : null;
        }

        @Override
        public @NonNull Microcopy words(@NonNull String server, @Nullable String value) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_shows_nothing");
        }

        @Override
        public @NonNull Picture picture(@NonNull Row server, @Nullable String value, @NonNull Drawn drawn,
                                        @NonNull AccessContext holder, @NonNull String token) {
            // Drawn only where it takes turns with pages: its unit switches every output off on the page's answer.
            return glassWords(holder, server, HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_off_heading"),
                HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_off_lead"));
        }
    }

    /** Traffic, live, of every site or one: the TV page's picture. */
    private static final class Traffic implements ScreenShows {

        private static final FormEntry SITE_ENTRY = OperationForms.recordChoice(TRAFFIC_ADDRESS,
            HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_site"), HohenheimMicrocopy.HELP.of("screen_site"),
            SiteModel.MODEL_ID, OptionSource.dynamic(context -> TrafficTvLinks.sites()), false);

        @Override public @NonNull String token() { return "traffic"; }
        @Override public @NonNull Helper helper() { return Helper.PAGE; }
        @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_traffic"); }

        @Override
        public @NonNull Microcopy lead() {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_traffic_lead");
        }

        @Override
        public @NonNull List<FormEntry> entries() {
            return List.of(SITE_ENTRY);
        }

        @Override
        public @Nullable String valueFrom(OperationInput.@NonNull Values values, @NonNull AccessContext caller) {
            Integer site = RawValues.positiveInt(values.get(TRAFFIC_ADDRESS));
            return site == null ? null : HohenheimTraffic.sourceOf(site);
        }

        @Override
        public @Nullable String takes(@NonNull String text, @NonNull AccessContext caller) {
            if (this.token().equals(text)) {
                return "";
            }
            String key = RecordCodes.keyOfReadableCode(SiteModel.MODEL_ID, text, caller);
            Integer site = RawValues.parsedInt(key);
            return site == null ? null : HohenheimTraffic.sourceOf(site);
        }

        @Override
        public @NonNull Microcopy words(@NonNull String server, @Nullable String value) {
            if (value == null) {
                return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_shows_traffic_every");
            }
            Integer siteId = HohenheimTraffic.siteOf(value);
            Row site = siteId == null ? null : Models.get(SiteModel.class).findById(siteId);
            return site == null ? HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_shows_traffic_gone")
                : HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_shows_traffic_site")
                    .withArg("site", String.valueOf((Object) site.get(SiteModel.NAME)));
        }

        @Override
        public @NonNull Drawn drawn(@NonNull Row server, @Nullable String value, ServerScreens.@NonNull Asked asked) {
            return new Drawn(this.token() + ":" + Objects.toString(value, "every"), null);
        }

        @Override
        public @NonNull Picture picture(@NonNull Row server, @Nullable String value, @NonNull Drawn drawn,
                                        @NonNull AccessContext holder, @NonNull String token) {
            ActivityAsk shows = value == null ? ActivityAsk.every() : ActivityAsk.site(value);
            Map<String, Object> vars = new LinkedHashMap<>();
            vars.put("view", TrafficActivityPage.view(shows, ActivityAsk.tv(token).spelled(), false, true));
            vars.put("apps", AppsSendingReads.onTv(holder, holder, shows));
            return new Picture(HohenheimTemplateIds.SCREEN_TRAFFIC, vars);
        }
    }

    /** The screen of an app: a virtual machine's screen, watching only. */
    private static final class AppScreen implements ScreenShows {

        private static final FormEntry APP_ENTRY = OperationForms.recordChoice(APP,
            HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_app"), HohenheimMicrocopy.HELP.of("screen_app"),
            InstanceModel.MODEL_ID, OptionSource.dynamic(context -> machines()), false);

        @Override public @NonNull String token() { return "app"; }
        @Override public @NonNull Helper helper() { return Helper.PAGE; }
        @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_app_choice"); }

        @Override
        public @NonNull Microcopy lead() {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_app_lead");
        }

        @Override
        public @NonNull List<FormEntry> entries() {
            return List.of(APP_ENTRY);
        }

        @Override
        public @Nullable String valueFrom(OperationInput.@NonNull Values values, @NonNull AccessContext caller) {
            Integer app = RawValues.positiveInt(values.get(APP));
            if (app == null || machine(app) == null) {
                throw Violations.ofField(APP, values.get(APP), HohenheimMicrocopy.VIOLATIONS.of("screen_app_none"));
            }
            return String.valueOf(app);
        }

        @Override
        public @Nullable String takes(@NonNull String text, @NonNull AccessContext caller) {
            Integer app = RawValues.parsedInt(RecordCodes.keyOfReadableCode(InstanceModel.MODEL_ID, text, caller));
            if (app == null) {
                return null;
            }
            if (machine(app) == null) {
                throw Violations.ofField("screen", text, HohenheimMicrocopy.VIOLATIONS.of("screen_app_none"));
            }
            return String.valueOf(app);
        }

        @Override
        public @NonNull Microcopy words(@NonNull String server, @Nullable String value) {
            Row app = machine(RawValues.parsedInt(value));
            return app == null ? HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_shows_app_gone")
                : HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_shows_app")
                    .withArg("app", String.valueOf((Object) app.get(InstanceModel.NAME)));
        }

        @Override
        public @NonNull Drawn drawn(@NonNull Row server, @Nullable String value, ServerScreens.@NonNull Asked asked) {
            Row app = machine(RawValues.parsedInt(value));
            Object status = app == null ? null : app.get(InstanceModel.STATUS);
            boolean running = InstanceModel.STATUS_RUNNING.equals(status) || InstanceModel.STATUS_STARTING.equals(status);
            return new Drawn(this.token() + ":" + value + (running ? ":running" : ":stopped"), null);
        }

        @Override
        public @NonNull Picture picture(@NonNull Row server, @Nullable String value, @NonNull Drawn drawn,
                                        @NonNull AccessContext holder, @NonNull String token) {
            Integer appId = RawValues.parsedInt(value);
            Row app = machine(appId);
            String name = app == null ? "-" : String.valueOf((Object) app.get(InstanceModel.NAME));
            if (app == null || drawn.key().endsWith(":stopped")) {
                return glassWords(holder, server, HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_app_stopped")
                    .withArg("app", name),
                    HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_app_stopped_lead"));
            }
            Map<String, Object> vars = new LinkedHashMap<>();
            vars.put("endpoint", HohenheimEndpoints.SCREEN_FRAMEBUFFER.toUrl(Map.of(HohenheimEndpoints.SCREEN_TOKEN,
                token, HohenheimEndpoints.INSTANCE_ID, Objects.requireNonNull(appId))));
            vars.put("label", holder.text(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_shows_app")
                .withArg("app", name)));
            return new Picture(HohenheimTemplateIds.SCREEN_APP, vars);
        }

        /** @return the virtual machine of that id, null for none or another kind of app (no screen to show) */
        private static @Nullable Row machine(@Nullable Integer id) {
            Row app = id == null ? null : Models.get(InstanceModel.class).findById(id);
            return app != null && VmKind.ID.toString().equals(app.get(InstanceModel.KIND)) ? app : null;
        }

        /** @return every virtual machine, by name */
        private static @NonNull List<FieldOption<String>> machines() {
            List<FieldOption<String>> options = new ArrayList<>();
            for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.KIND.eq(VmKind.ID.toString()))
                    .orderBy(InstanceModel.NAME, SortOrder.ASC).all()) {
                options.add(FieldOption.of(String.valueOf((Object) app.get(InstanceModel.ID)),
                    Microcopy.literal(app.get(InstanceModel.NAME))));
            }
            return options;
        }
    }

    /** A web address: the browser opens it itself; a video is played in a loop, silent; one not answering is said. */
    private static final class Address implements Literal {

        private static final String PENDING = ":pending";
        private static final String VIDEO_SUFFIX = ":video";

        private static final FormEntry ADDRESS_ENTRY = Plain.of(StringField.builder(ADDRESS)
            .label(HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_address"))
            .help(HohenheimMicrocopy.HELP.of("screen_address")).build());

        @Override public @NonNull String token() { return "address"; }
        @Override public @NonNull Helper helper() { return Helper.PAGE; }
        @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_address"); }

        @Override
        public @NonNull Microcopy lead() {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_address_lead");
        }

        @Override
        public @NonNull List<FormEntry> entries() {
            return List.of(ADDRESS_ENTRY);
        }

        @Override
        public @Nullable String valueFrom(OperationInput.@NonNull Values values, @NonNull AccessContext caller) {
            String address = values.get(ADDRESS) == null ? "" : String.valueOf(values.get(ADDRESS)).strip();
            if (!ADDRESS_RULE.matcher(address).matches()) {
                throw Violations.ofField(ADDRESS, address, HohenheimMicrocopy.VIOLATIONS.of("screen_address_plain"));
            }
            return address;
        }

        @Override
        public @Nullable String takes(@NonNull String text) {
            if (!text.startsWith("http://") && !text.startsWith("https://")) {
                return null;
            }
            if (!ADDRESS_RULE.matcher(text).matches()) {
                throw Violations.ofField("screen", text, HohenheimMicrocopy.VIOLATIONS.of("screen_address_plain"));
            }
            return text;
        }

        @Override
        public @NonNull Microcopy words(@NonNull String server, @Nullable String value) {
            return Microcopy.literal(Objects.toString(value, ""));
        }

        @Override
        public @NonNull Drawn drawn(@NonNull Row server, @Nullable String value, ServerScreens.@NonNull Asked asked) {
            // The choice is visible to live readers before the server has finished asking the address.
            String key = this.token() + ":" + hostOf(Objects.toString(value, ""));
            return switch (asked.forAddress(value).answer()) {
                case null -> new Drawn(key + PENDING, null);
                case PAGE -> new Drawn(key + ":page", value);
                case VIDEO -> new Drawn(this.token() + ":" + value + VIDEO_SUFFIX, null);
                case NONE -> new Drawn(key + ":unreachable", null);
            };
        }

        @Override
        public @NonNull Picture picture(@NonNull Row server, @Nullable String value, @NonNull Drawn drawn,
                                        @NonNull AccessContext holder, @NonNull String token) {
            String address = Objects.toString(value, "");
            if (drawn.key().endsWith(PENDING)) {
                return glassWords(holder, server, HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_pending")
                    .withArg("address", hostOf(address)), HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_pending_lead"));
            }
            if (drawn.key().endsWith(VIDEO_SUFFIX)) {
                Map<String, Object> vars = new LinkedHashMap<>();
                vars.put("address", address);
                return new Picture(HohenheimTemplateIds.SCREEN_VIDEO, vars);
            }
            if (drawn.opens() != null) {
                // The browser leaves for the address at once; this is what shows for the moment that takes.
                return glassWords(holder, server, HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_opening")
                    .withArg("address", hostOf(address)), HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_opening_lead"));
            }
            ServerScreens.Asked asked = ServerScreens.askedOf(server).forAddress(value);
            String name = ServerScreens.machineOf(server).name();
            Microcopy lead = asked.answeredAt() == null
                ? HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_unreachable_never").withArg("server", name)
                : HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_unreachable_lead").withArg("server", name)
                    .withArg("at", asked.answeredAt());
            return glassWords(holder, server, HohenheimMicrocopy.SERVER_OVERVIEW.of("screen_unreachable")
                .withArg("address", hostOf(address)),
                lead);
        }

        /** @return the address's host, as the glass names what it cannot reach; the address itself when it has none */
        private static @NonNull String hostOf(@NonNull String address) {
            try {
                String host = URI.create(address).getHost();
                return host == null ? address : host;
            } catch (IllegalArgumentException unparsed) {
                return address;
            }
        }
    }
}
