package be.elevenways.hohenheim.traffic.map;

import be.elevenways.domino.common.DominoElement;
import be.elevenways.hawkeye.common.annotation.Arg;
import be.elevenways.hawkeye.common.annotation.HawkeyeFunction;
import be.elevenways.hawkeye.common.customelement.CustomElement;
import be.elevenways.hawkeye.common.lambda.LambdaReference1;
import be.elevenways.hawkeye.common.render.RenderContext;
import be.elevenways.hohenheim.HohenheimChannels;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.key.IdentityKey;
import be.elevenways.zenit.common.channel.ChannelLinks;
import be.elevenways.zenit.common.channel.ClientChannelLink;
import be.elevenways.zenit.traffic.common.LiveHits;
import be.elevenways.zenit3d.common.shape.Rgba;
import be.elevenways.zenit3d.common.shape.ThemeColors;
import be.elevenways.zenit3d.common.surface.SurfaceOptions;
import be.elevenways.zenit3d.common.surface.Surfaces;
import be.elevenways.zenit3d.common.text.TextStyle;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.HashMap;
import java.util.Map;

/**
 * Template bridge of the world map (namespace {@code WorldMap}): opens the live traffic link its view asks for, mounts
 * the picture on its surface and hands the page the second and the figures each draw showed, so the page's words and
 * the picture are one count.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class WorldMapFunctions {

    /** The driver a world map element draws with. */
    private static final IdentityKey<WorldMapDriver> DRIVER = IdentityKey.create("hohenheim.traffic.world_map");

    /** The surface's property holding how many marks flew at the last draw. */
    public static final String FLYING_PROPERTY = "flyingMarks3d";

    /** The custom property the surface's height reads in its place: the height the picture takes at its width. */
    public static final String FIT_PROPERTY = "--hh-map-fit";

    private WorldMapFunctions() {
    }

    /**
     * Opens the link and mounts the picture for as long as {@code owner} is connected.
     */
    @HawkeyeFunction(
        name = "watch",
        namespace = "WorldMap",
        description = "Open the live world map the view asks for, for as long as the owner is connected",
        returnType = Void.class,
        returnsReference = false,
        arguments = {
            @Arg(name = "owner", required = true, type = CustomElement.class, expectsReference = false,
                 description = "The element that owns the link and the picture, in the font of the servers' names"),
            @Arg(name = "surface", required = true, type = DominoElement.class, expectsReference = false,
                 description = "The z3d-surface the picture draws on, on the night tone, in the font of its figures"),
            @Arg(name = "view", required = true, type = WorldMapView.class, expectsReference = false,
                 description = "What the picture asks for, its servers and the map"),
            @Arg(name = "wall", required = true, type = Boolean.class, expectsReference = false,
                 description = "Whether the picture fills a wall screen's room"),
            @Arg(name = "onSummary", required = true, type = LambdaReference1.class, expectsReference = false,
                 description = "Called with a WorldMapSummary after every draw that shows a new second"),
            @Arg(name = "onFigures", required = true, type = LambdaReference1.class, expectsReference = false,
                 description = "Called with the WorldMapFigures after every draw they rolled in")
        }
    )
    public static void watch(RenderContext context, @Nullable CustomElement owner, @Nullable DominoElement surface,
                             @Nullable WorldMapView view, @Nullable Boolean wall,
                             @Nullable LambdaReference1<Object, ?> onSummary,
                             @Nullable LambdaReference1<Object, ?> onFigures) {
        if (!Blast.IS_TEAVM || owner == null || surface == null || view == null || onSummary == null
                || onFigures == null) {
            return;
        }
        WorldMapModel model = new WorldMapModel(view.openings());
        Watch watch = new Watch(context, model, view, surface, onSummary, onFigures);
        WorldMapDriver driver = new WorldMapDriver(model, view, copy -> copy.resolve(context), colours(surface),
            TextStyle.of(owner), TextStyle.of(surface), Boolean.TRUE.equals(wall), watch);
        owner.setAttachment(DRIVER, driver);
        watch.driver = driver;
        Surfaces.mount(surface, driver, SurfaceOptions.TRANSPARENT);
        // The link carries this installation's own traffic: the first plate's.
        String server = view.openings().getFirst().server().key();
        ClientChannelLink<Object, LiveHits> link = ChannelLinks.openWhileConnected(owner,
            HohenheimChannels.TRAFFIC_LIVE, view.open(), frame -> driver.offer(server, frame));
        if (view.linked()) {
            // The other plates' traffic: whether a server is shown is judged there every second, so it may go or come.
            ChannelLinks.openWhileConnected(owner, HohenheimChannels.TRAFFIC_LINKED, view.open(), driver::offer);
        }
        if (link != null) {
            // Refused at its open or cut later (a revoked TV link): nothing more arrives, and the page says so.
            link.onClose(refusal -> {
                if (refusal != null) {
                    watch.end();
                }
            });
            link.ready().whenComplete((ready, refused) -> {
                if (refused != null) {
                    watch.end();
                }
            });
        }
    }

    /** What one picture tells its page. */
    private static final class Watch implements WorldMapDriver.Shown {

        private final @NonNull RenderContext context;
        private final @NonNull WorldMapModel model;
        private final @NonNull WorldMapView view;
        private @Nullable WorldMapDriver driver;
        private final Map<String, String> names = new HashMap<>();
        private final @NonNull DominoElement surface;
        private final @NonNull LambdaReference1<Object, ?> onSummary;
        private final @NonNull LambdaReference1<Object, ?> onFigures;
        private @Nullable String picture;
        private boolean ended;

        Watch(@NonNull RenderContext context, @NonNull WorldMapModel model, @NonNull WorldMapView view,
              @NonNull DominoElement surface, @NonNull LambdaReference1<Object, ?> onSummary,
              @NonNull LambdaReference1<Object, ?> onFigures) {
            this.context = context;
            this.model = model;
            this.view = view;
            this.surface = surface;
            this.onSummary = onSummary;
            this.onFigures = onFigures;
            for (WorldMapView.Place place : view.places()) {
                this.names.put(place.code(), place.name());
            }
        }

        @Override
        public void minute(@NonNull String picture) {
            this.picture = picture.isEmpty() ? this.picture : picture;
            this.tell();
        }

        private void tell() {
            this.onSummary.invoke(this.context, WorldMapSummary.of(this.model, this.view, this.names, this.picture,
                this.ended, this.driver == null ? WorldMapPick.NONE : this.driver.picked()));
        }

        @Override
        public void figures(@NonNull WorldMapFigures figures) {
            this.onFigures.invoke(this.context, figures);
        }

        @Override
        public void flying(int marks) {
            this.surface.setPropertyData(FLYING_PROPERTY, marks);
        }

        @Override
        public void fits(float heightPx) {
            this.surface.getStyle().setProperty(FIT_PROPERTY, Math.round(heightPx) + "px");
        }

        @Override
        public void pointing(boolean pressable) {
            if (pressable) {
                this.surface.setAttribute("data-pressable", "");
            } else {
                this.surface.removeAttribute("data-pressable");
            }
        }

        void end() {
            if (!this.ended) {
                this.ended = true;
                this.tell();
            }
        }
    }

    /** Freezes the owner's picture as it stands, or lets it move again. */
    @HawkeyeFunction(
        name = "pause",
        namespace = "WorldMap",
        description = "Freeze the world map as it stands, or let it move again",
        returnType = Void.class,
        returnsReference = false,
        arguments = {
            @Arg(name = "owner", required = true, type = CustomElement.class, expectsReference = false,
                 description = "The element that watches"),
            @Arg(name = "paused", required = true, type = Boolean.class, expectsReference = false,
                 description = "True to freeze the picture, false to let it move")
        }
    )
    public static void pause(@Nullable CustomElement owner, @Nullable Boolean paused) {
        WorldMapDriver driver = owner == null ? null : owner.getAttachment(DRIVER);
        if (driver != null) {
            driver.pause(Boolean.TRUE.equals(paused));
        }
    }

    /** Presses a country or a server from outside the picture, or lets go of what is pressed. */
    @HawkeyeFunction(
        name = "pick",
        namespace = "WorldMap",
        description = "Press a country or a server of the world map, or, with neither, let go of what is pressed",
        returnType = Void.class,
        returnsReference = false,
        arguments = {
            @Arg(name = "owner", required = true, type = CustomElement.class, expectsReference = false,
                 description = "The element that watches"),
            @Arg(name = "surface", required = true, type = DominoElement.class, expectsReference = false,
                 description = "The surface the picture draws on"),
            @Arg(name = "country", required = false, type = String.class, expectsReference = false,
                 description = "The country's code"),
            @Arg(name = "server", required = false, type = String.class, expectsReference = false,
                 description = "The server's key")
        }
    )
    public static void pick(@Nullable CustomElement owner, @Nullable DominoElement surface, @Nullable String country,
                            @Nullable String server) {
        pick(owner, surface, country != null ? WorldMapPick.country(country)
            : server != null ? WorldMapPick.server(server) : WorldMapPick.NONE);
    }

    /** Has the sheet that is open list everything that was stopped, or the latest few again. */
    @HawkeyeFunction(
        name = "listEvery",
        namespace = "WorldMap",
        description = "Have the open sheet list everything that was stopped, or the latest few again",
        returnType = Void.class,
        returnsReference = false,
        arguments = {
            @Arg(name = "owner", required = true, type = CustomElement.class, expectsReference = false,
                 description = "The element that watches"),
            @Arg(name = "surface", required = true, type = DominoElement.class, expectsReference = false,
                 description = "The surface the picture draws on"),
            @Arg(name = "every", required = true, type = Boolean.class, expectsReference = false,
                 description = "True to list everything")
        }
    )
    public static void listEvery(@Nullable CustomElement owner, @Nullable DominoElement surface,
                                 @Nullable Boolean every) {
        WorldMapDriver driver = owner == null ? null : owner.getAttachment(DRIVER);
        if (driver != null) {
            pick(owner, surface, driver.picked().listing(Boolean.TRUE.equals(every)));
        }
    }

    private static void pick(@Nullable CustomElement owner, @Nullable DominoElement surface, @NonNull WorldMapPick pick) {
        WorldMapDriver driver = owner == null ? null : owner.getAttachment(DRIVER);
        if (driver != null && surface != null) {
            driver.pick(pick);
            Surfaces.wake(surface);
        }
    }

    /** Has the owner's picture fill a wall screen's room, or stand in its page again. */
    @HawkeyeFunction(
        name = "wall",
        namespace = "WorldMap",
        description = "Have the world map fill a wall screen's room, or stand in its page again",
        returnType = Void.class,
        returnsReference = false,
        arguments = {
            @Arg(name = "owner", required = true, type = CustomElement.class, expectsReference = false,
                 description = "The element that watches"),
            @Arg(name = "wall", required = true, type = Boolean.class, expectsReference = false,
                 description = "True while the picture fills the screen")
        }
    )
    public static void wall(@Nullable CustomElement owner, @Nullable Boolean wall) {
        WorldMapDriver driver = owner == null ? null : owner.getAttachment(DRIVER);
        if (driver != null) {
            driver.wall(Boolean.TRUE.equals(wall));
        }
    }

    /** @return the night tone's colours as they stand on the surface now */
    private static WorldMapDriver.@NonNull Colours colours(@NonNull DominoElement surface) {
        int attack = ThemeColors.resolve(surface, "var(--pl-color-destructive)");
        // An attack's words keep its red as far as they stay readable on the night ground.
        int attackText = Rgba.mix(attack, ThemeColors.resolve(surface, "var(--pl-color-destructive-strong)"), 0.4f);
        return new WorldMapDriver.Colours(ThemeColors.resolve(surface, "var(--pl-color-text)"),
            ThemeColors.resolve(surface, "var(--pl-color-text-muted)"),
            ThemeColors.resolve(surface, "var(--pl-night-signal)"),
            ThemeColors.resolve(surface, "var(--pl-night-own)"),
            attack, attackText,
            ThemeColors.resolve(surface, "var(--pl-night-ground)"),
            ThemeColors.resolve(surface, "var(--pl-night-plate)"),
            ThemeColors.resolve(surface, "var(--pl-color-primary)"));
    }
}
