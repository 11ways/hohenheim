package be.elevenways.hohenheim.traffic.map;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.traffic.TrafficLabels;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.zenit.traffic.common.LiveHits;
import be.elevenways.zenit3d.common.backend.Pass;
import be.elevenways.zenit3d.common.input.InputEvent;
import be.elevenways.zenit3d.common.shape.BeamBatch;
import be.elevenways.zenit3d.common.shape.Flights;
import be.elevenways.zenit3d.common.shape.MarkBatch;
import be.elevenways.zenit3d.common.shape.MarkShape;
import be.elevenways.zenit3d.common.shape.Picture;
import be.elevenways.zenit3d.common.shape.RectBatch;
import be.elevenways.zenit3d.common.shape.Rgba;
import be.elevenways.zenit3d.common.shape.Route;
import be.elevenways.zenit3d.common.shape.TextBatch;
import be.elevenways.zenit3d.common.surface.FrameRest;
import be.elevenways.zenit3d.common.surface.Surface;
import be.elevenways.zenit3d.common.surface.SurfaceDriver;
import be.elevenways.zenit3d.common.text.TextAnchor;
import be.elevenways.zenit3d.common.text.TextStyle;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Draws the world map of the traffic (board FO309): a night map of points, a line of light from every country that
 * sent something in the last minute to one hub, and from the hub a trunk and a bus to the doors of the servers' plates
 * above the map. Requests are dots along the lines, attacks diamonds along a higher dashed one; a skull lands where one
 * was refused, a ban stamps the plate, a banned address meets a cross at the door.
 *
 * AIDEV-NOTE: shape carries every meaning beside colour (dashed, diamond, hollow, cross, hatch, skull), so nothing is
 * told by hue alone. At most three flashes a second anywhere, the third kept for a ban (WCAG 2.3.1): what lands beyond
 * is counted and listed and appears without ring or tear. The land and the countries' lines are kept on the GPU and
 * written again only when a brightness moved a step or a new second was heard; everything else is a few hundred quads
 * a frame. Under reduced motion nothing flies, beats or tears: the same lines, figures and counts, drawn every
 * {@link #STILL_MS}. What the frames do not carry is not drawn.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class WorldMapDriver implements SurfaceDriver {

    /** How long a request flies from its country to its server, whatever it stands for, and one between our servers. */
    static final double TRAVEL_MS = 2_300;
    static final double OWN_TRAVEL_MS = 1_100;

    /** The share of its travel a request takes over the map; the rest is the trunk, the bus and the door. */
    static final float ARC_SHARE = 0.7f;

    /** How long a skull stands, a ban's stamp, a door that closed, and the cross on a banned address's country. */
    static final double SKULL_MS = 1_500;
    static final double BAN_MS = 3_200;
    static final double DOOR_MS = 1_100;
    static final double BANNED_MS = 90_000;

    /** The flashes a second allowed anywhere, and how many of them anything but a ban may take. */
    static final int FLASHES = 3;
    static final int PLAIN_FLASHES = 2;

    /** How often the still picture is drawn again. */
    static final double STILL_MS = 5_000;

    /** How often the land's brightness is looked at again. */
    private static final double LAND_MS = 10_000;

    /** Where every line ends on the map: Western Europe, where our servers stand within one spot of this scale. */
    private static final double HUB_LATITUDE = 50.2;
    private static final double HUB_LONGITUDE = 6.0;

    /** How wide a picture is drawn as a phone's, in CSS pixels. */
    static final float PHONE_WIDTH = 560f;

    private static final int ARC_STEPS = 28;
    private static final int FLYING = 600;

    /** How near the point where a line starts a press still means its country, and how far a press may slip. */
    private static final float NEAR = 14f;
    private static final double SLIP = 6;

    /** The look of the picture by the room it has. */
    private enum Form {
        PANEL, PHONE, WALL
    }

    private enum Effect {
        SKULL, BAN, DOOR
    }

    private static final Microcopy PER_MINUTE = copy("map_per_minute");
    private static final Microcopy BANNED = copy("map_banned");
    private static final Microcopy REFUSED_THERE = copy("map_refused_country");
    private static final Microcopy PICTURE = copy("map_picture");
    private static final Microcopy PICTURE_COUNTRY = copy("map_picture_country");
    private static final Microcopy PICTURE_ATTACKS = copy("map_picture_attacks");
    private static final Microcopy PICTURE_SERVER = copy("map_picture_server");
    private static final Microcopy PICTURE_AWAY = copy("map_picture_away");
    private static final Microcopy PICTURE_OLDER = copy("map_picture_older");
    private static final Microcopy AWAY = copy("map_away");
    private static final Microcopy OLDER = copy("map_older");

    /** What the page hears of the picture as it is drawn. */
    public interface Shown {

        /** After a draw that showed a second the picture had not shown yet, or a judged request land. */
        void minute(@NonNull String picture);

        /** After a draw whose figures moved. */
        void figures(@NonNull WorldMapFigures figures);

        /** After every draw: the marks on their way. */
        void flying(int marks);

        /** When the height the picture takes at its width changes. */
        void fits(float heightPx);

        /** When the pointer comes over something that can be pressed, or leaves it. */
        void pointing(boolean pressable);
    }

    /**
     * The night picture's colours, packed Rgba, resolved once at mount.
     *
     * @param attack     what an attack is drawn in
     * @param attackText the same for words, which need more contrast than a shape
     * @param primary    what is pressed
     */
    public record Colours(int text, int muted, int signal, int own, int attack, int attackText, int ground,
                          int plate, int primary) {
    }

    /** Something standing on a plate for a while. */
    private record Landed(@NonNull Effect effect, double atMs, boolean quiet) {
    }

    /** A plate's place, and what stands on it. */
    private static final class Deck {
        final WorldMapModel.@NonNull Plate plate;
        final List<Landed> landed = new ArrayList<>();
        final @NonNull String at;
        float x;
        float y;
        float width;
        float height;
        double shown = -1;

        Deck(WorldMapModel.@NonNull Plate plate) {
            this.plate = plate;
            this.at = "plate." + plate.server.key();
        }

        float doorX() {
            return this.x + this.width / 2f;
        }
    }

    /** A figure that rolls to its value. */
    private static final class Rolling {
        double at;
        boolean set;

        long to(@Nullable Long value, boolean still) {
            long asked = value == null ? 0 : value;
            this.at = still || !this.set || Math.abs(asked - this.at) < 0.5 ? asked : this.at + (asked - this.at) * 0.14;
            this.set = this.set || value != null;
            return Math.round(this.at);
        }
    }

    private final @NonNull WorldMapModel model;
    private final @NonNull WorldMapView view;
    private final @NonNull WorldGrid grid;
    private final TrafficLabels.@NonNull Words words;
    private final @NonNull Colours ink;
    private final @NonNull TextStyle sans;
    private final @NonNull TextStyle mono;
    private boolean wall;
    private final @NonNull Shown shown;

    private final RectBatch lattice = new RectBatch();
    private final MarkBatch land = new MarkBatch(Pass.ADDED).kept();
    private final BeamBatch lines = new BeamBatch().kept();
    private final BeamBatch trunk = new BeamBatch();
    private final MarkBatch lights = new MarkBatch(Pass.ADDED);
    private final MarkBatch points = new MarkBatch(Pass.BLENDED);
    private final RectBatch boxes = new RectBatch();
    private final MarkBatch marks = new MarkBatch(Pass.BLENDED);
    private final RectBatch covers = new RectBatch();
    private final MarkBatch rings = new MarkBatch(Pass.ADDED);
    private final MarkBatch stamps = new MarkBatch(Pass.BLENDED);
    private final NightText text = new NightText();
    private final Picture picture = new Picture(this.lattice, this.land, this.lines, this.trunk, this.lights,
        this.points, this.boxes, this.marks, this.text.under, this.covers, this.rings, this.stamps, this.text.over);
    private final FrameRest rest = new FrameRest();

    private final Map<String, WorldMapView.Place> places = new HashMap<>();
    private final List<Deck> decks = new ArrayList<>();
    private final Flights<WorldMapModel.Birth> flights = new Flights<>(FLYING);
    private final Map<String, Route> routes = new HashMap<>();
    private final Map<String, Double> bannedFrom = new HashMap<>();
    private final Map<String, String> worded = new HashMap<>();
    private final List<Double> flashes = new ArrayList<>();
    private final List<float[]> taken = new ArrayList<>();
    private final Rolling[] rolling = {new Rolling(), new Rolling(), new Rolling(), new Rolling(), new Rolling(),
        new Rolling()};

    private @NonNull Form form = Form.PANEL;
    private float scale = 1f;
    /** The model's deal the plates were laid out by. */
    private int dealt;
    private float width;
    private float height;
    private float mapX;
    private float mapY;
    private float mapWidth;
    private float mapHeight;
    private float busY;
    /** What the names are drawn at of their full size, and whether the country stands beside them: one for all plates. */
    private float nameShare = 1f;
    private boolean countries;
    private float hubX;
    private float hubY;
    private double landAt;
    private @NonNull String landWas = "";
    private double nowMs;
    private boolean still;
    private boolean paused;
    private boolean drawnPaused;
    private boolean drawnStill;
    private double drawnMs = Double.NEGATIVE_INFINITY;
    private long drawnSecond = Long.MIN_VALUE;
    private long takenSecond = Long.MIN_VALUE;
    private boolean landedNow;
    private boolean wordsPending;
    private int frames;
    private float fit = -1f;
    private @Nullable WorldMapFigures figures;
    private @NonNull WorldMapPick pick = WorldMapPick.NONE;
    private boolean pickedNow;
    private boolean pointing;
    private InputEvent.@Nullable PointerDown press;

    /**
     * @param sans  the font of names
     * @param mono  the font of figures and labels
     * @param wall  whether the picture fills a wall screen's room instead of taking the height its width asks
     */
    public WorldMapDriver(@NonNull WorldMapModel model, @NonNull WorldMapView view,
                          TrafficLabels.@NonNull Words words, @NonNull Colours colours, @NonNull TextStyle sans,
                          @NonNull TextStyle mono, boolean wall, @NonNull Shown shown) {
        this.model = Objects.requireNonNull(model, "model cannot be null");
        this.view = Objects.requireNonNull(view, "view cannot be null");
        this.grid = new WorldGrid(view.cells());
        this.words = Objects.requireNonNull(words, "words cannot be null");
        this.ink = Objects.requireNonNull(colours, "colours cannot be null");
        this.sans = sans;
        this.mono = mono;
        this.wall = wall;
        this.shown = Objects.requireNonNull(shown, "shown cannot be null");
        for (WorldMapView.Place place : view.places()) {
            this.places.put(place.code(), place);
        }
        this.deal();
    }

    /** Lays the plates out anew, each keeping what stands on it: servers came, went or started again. */
    private void deal() {
        Map<String, Deck> before = new HashMap<>();
        this.decks.forEach(deck -> before.put(deck.plate.server.key(), deck));
        this.decks.clear();
        for (WorldMapModel.Plate plate : this.model.plates()) {
            Deck deck = new Deck(plate);
            Deck was = before.get(plate.server.key());
            if (was != null) {
                deck.landed.addAll(was.landed);
            }
            this.decks.add(deck);
        }
        Comparator<WorldMapView.Server> order = this.view.westToEast();
        this.decks.sort((one, other) -> order.compare(one.plate.server, other.plate.server));
        this.dealt = this.model.dealt();
        this.width = 0f;
        if (this.pick.server() != null && this.decks.stream()
                .noneMatch(deck -> deck.plate.server.key().equals(this.pick.server()))) {
            this.pick(WorldMapPick.NONE);
        }
    }

    private static @NonNull Microcopy copy(@NonNull String key) {
        return HohenheimMicrocopy.TRAFFIC_SCREEN.of(key);
    }

    /** Takes a server's frame at once; the picture and the page show it at the next draw. */
    public void offer(@NonNull String server, @NonNull LiveHits frame) {
        this.model.accept(server, frame);
        if (this.paused) {
            this.model.landBirths();
        }
    }

    /** Takes what a linked server told: its opening, a second, or how it stands; it goes when it is not shown any more. */
    public void offer(@NonNull LinkedTraffic told) {
        PlateState was = this.model.stateOf(told.server());
        if (told.state() == null) {
            this.model.take(told.server());
        } else {
            if (told.opening() != null) {
                this.model.open(told.opening());
            }
            this.model.stands(told.server(), PlateState.of(told.state()));
            if (told.second() != null) {
                this.offer(told.server(), told.second());
            }
        }
        if (this.dealt != this.model.dealt()) {
            this.deal();
            this.pickedNow = true;
        } else if (was != this.model.stateOf(told.server())) {
            // Another set of servers decides which countries are refused everywhere.
            this.pickedNow = true;
        }
    }

    /** Freezes the picture and its figures as they stand, or lets them move; what arrives meanwhile is counted. */
    public void pause(boolean paused) {
        this.paused = paused;
        this.model.landBirths();
    }

    public boolean paused() {
        return this.paused;
    }

    /** Has the picture fill a wall screen's room, or take the height its width asks. */
    public void wall(boolean wall) {
        this.wall = wall;
        this.width = 0f;
        if (wall) {
            this.pick(WorldMapPick.NONE);
        }
    }

    /** Marks what is pressed, or nothing, and hands the page its sheet at the next draw, paused or not. */
    public void pick(@NonNull WorldMapPick pick) {
        if (!pick.equals(this.pick)) {
            this.pick = pick;
            this.pickedNow = true;
        }
    }

    public @NonNull WorldMapPick picked() {
        return this.pick;
    }

    /** @return how many frames this driver drew */
    public int frames() {
        return this.frames;
    }

    @Override
    public void attach(@NonNull Surface surface) {
        this.picture.attach(surface);
        this.text.attach(surface);
    }

    @Override
    public void frame(@NonNull Surface surface) {
        this.nowMs = surface.frameMs();
        this.still = surface.reducedMotion();
        boolean changed;
        if (this.paused && this.drawnPaused && this.frames > 0) {
            changed = false;
        } else if (this.still) {
            changed = !this.drawnStill || this.wordsPending || this.text.painting()
                || this.nowMs - this.drawnMs >= STILL_MS;
        } else {
            changed = true;
        }
        changed |= this.pickedNow;
        if (!this.rest.drawOrRest(surface, !this.paused && !this.still, changed)) {
            return;
        }
        this.picture.begin(surface);
        this.land.at(surface);
        this.wordsPending = false;
        this.layout();
        if (!this.paused) {
            this.depart(surface);
        }
        boolean second = this.model.latest() != this.drawnSecond || !this.drawnStill && this.still;
        if (this.pickedNow) {
            this.landWas = "";
        }
        this.paintLand();
        this.lattice();
        if (second || this.landWas.isEmpty()) {
            this.paintLines();
        }
        this.paintTrunk();
        this.paintPoints();
        if (!this.still) {
            this.flights.draw(surface, this.lights);
        }
        this.paintLabels();
        for (Deck deck : this.decks) {
            this.paintPlate(deck);
        }
        if (this.landWas.isEmpty()) {
            this.landWas = this.landKey();
        }
        this.picture.render(surface);
        this.frames++;
        this.wordsPending |= this.text.painting();
        this.drawnMs = this.nowMs;
        this.drawnPaused = this.paused;
        this.drawnStill = this.still;
        this.rest.drawn(surface, true);
        this.tell(second);
        this.drawnSecond = this.model.latest();
    }

    /** Hands the page the second and the figures this draw showed. */
    private void tell(boolean second) {
        WorldMapView.Today today = this.model.today();
        WorldMapFigures rolled = new WorldMapFigures(this.rolled(0, this.model.perMinute()),
            new WorldMapView.Today(this.rolled(1, today.requests()), this.rolled(2, today.attacks()),
                this.rolled(3, today.banned()), this.rolled(4, today.door()), this.rolled(5, today.kernel())));
        if (!rolled.equals(this.figures)) {
            this.figures = rolled;
            this.shown.figures(rolled);
        }
        if (second || this.landedNow || this.pickedNow || this.frames == 1) {
            this.landedNow = false;
            this.pickedNow = false;
            this.shown.minute(this.described());
        }
        this.shown.flying(this.still ? 0 : this.flights.flying());
    }

    private @Nullable Long rolled(int figure, @Nullable Long value) {
        return value == null ? null : Long.valueOf(this.rolling[figure].to(value, this.still));
    }

    @Override
    public void input(@NonNull InputEvent event) {
        switch (event) {
            case InputEvent.PointerDown down -> this.press = down.button() == 0 ? down : null;
            case InputEvent.PointerMove move -> this.point(!this.at(move.x(), move.y()).isNone());
            case InputEvent.PointerUp up -> {
                InputEvent.PointerDown down = this.press;
                this.press = null;
                if (!this.wall && down != null && down.pointerId() == up.pointerId()
                        && Math.hypot(up.x() - down.x(), up.y() - down.y()) <= SLIP) {
                    this.pick(this.at(up.x(), up.y()));
                }
            }
            case InputEvent.PointerCancel cancel -> this.press = null;
            case InputEvent.Wheel wheel -> { }
            case InputEvent.Resize resize -> { }
        }
    }

    private void point(boolean pressable) {
        if (pressable != this.pointing) {
            this.pointing = pressable;
            this.shown.pointing(pressable);
        }
    }

    /** @return what stands at a point: a plate, the country whose line starts near it, the country whose land it is */
    private @NonNull WorldMapPick at(double x, double y) {
        if (this.wall || this.mapWidth <= 0f) {
            return WorldMapPick.NONE;
        }
        for (Deck deck : this.decks) {
            if (x >= deck.x && x <= deck.x + deck.width && y >= deck.y && y <= deck.y + deck.height) {
                return WorldMapPick.server(deck.plate.server.key());
            }
        }
        double nearest = NEAR * this.scale;
        String near = null;
        for (WorldMapModel.Lane lane : this.model.lanes()) {
            double away = Math.hypot(this.placeX(lane.code) - x, this.placeY(lane.code) - y);
            if (away < nearest && this.alive(lane) > 0f) {
                nearest = away;
                near = this.place(lane.code).code();
            }
        }
        if (near != null) {
            return WorldMapPick.country(near);
        }
        int land = this.grid.at((x - this.mapX) / this.mapWidth, (y - this.mapY) / this.mapHeight);
        // Past the last country stands land of none, and the unknown one's station has no land.
        return land == 0 || land > this.view.places().size() - 1 ? WorldMapPick.NONE
            : WorldMapPick.country(this.view.places().get(land - 1).code());
    }

    @Override
    public void detach() {
        this.text.detach();
        this.picture.detach();
    }

    /** Places the plates, the bus and the map in the room there is; a new size drops every route and the land. */
    private void layout() {
        float wide = this.picture.width();
        float high = this.picture.height();
        if (wide == this.width && high == this.height) {
            return;
        }
        this.width = wide;
        this.height = high;
        this.form = this.wall ? Form.WALL : wide < PHONE_WIDTH ? Form.PHONE : Form.PANEL;
        this.scale = switch (this.form) {
            // The board's wall is 1383 by 840 of a 1080p screen; any other room is that one grown or shrunk.
            case WALL -> 1.9f * Math.max(0.35f, Math.min(wide / 1_383f, high / 840f));
            case PHONE -> 0.86f;
            case PANEL -> 1.12f;
        };
        float s = this.scale;
        int count = this.decks.size();
        float head = Math.round(30 * s);
        float plateHeight = Math.round((this.form == Form.PHONE ? 44 : 62) * s);
        float gap = Math.round(30 * s);
        float above = head + plateHeight + gap;
        float natural = above + Math.round(wide / WorldGrid.ASPECT);
        if (!this.wall && natural != this.fit) {
            this.fit = natural;
            this.shown.fits(natural);
        }
        this.mapHeight = Math.max(1f, Math.min(high, natural) - above);
        this.mapWidth = Math.min(wide, this.mapHeight * WorldGrid.ASPECT);
        this.mapX = Math.round((wide - this.mapWidth) / 2f);
        this.mapY = above;
        float apart = Math.round((this.form == Form.PHONE ? 4 : 8) * s);
        this.hubX = this.mapX + WorldGrid.across(HUB_LONGITUDE) * this.mapWidth;
        this.hubY = this.mapY + WorldGrid.down(HUB_LATITUDE) * this.mapHeight;
        float plateWidth = Math.min(Math.round((count > 1 ? 230 : 176) * s), (wide - apart * (count - 1)) / count);
        // One server stands right over the hub, its trunk going straight up; several share the picture's middle.
        float left = count == 1 ? this.hubX - plateWidth / 2f
            : (wide - (plateWidth * count + apart * (count - 1))) / 2f;
        for (int i = 0; i < count; i++) {
            Deck deck = this.decks.get(i);
            deck.x = left + i * (plateWidth + apart);
            deck.y = head;
            deck.width = plateWidth;
            deck.height = plateHeight;
        }
        this.nameShare = 1f;
        this.countries = this.form != Form.PHONE;
        this.busY = head + plateHeight + Math.round(gap * 0.62f);
        this.routes.clear();
        this.flights.reroute(this::route);
        this.landWas = "";
        this.drawnSecond = Long.MIN_VALUE;
    }

    /** Lands what arrived and sends off what this frame's seconds hold. */
    private void depart(@NonNull Surface surface) {
        this.flights.land(surface, this::arrive);
        List<WorldMapModel.Birth> births = this.model.takeBirths();
        boolean unseen = this.takenSecond != Long.MIN_VALUE && this.nowMs - this.drawnMs > 2_000;
        this.takenSecond = this.model.latest();
        for (WorldMapModel.Birth birth : births) {
            if (this.still || unseen && birth.verdict() == null) {
                // Nothing flies, or it left while nobody looked: it is counted where it lands.
                this.arrive(birth);
                continue;
            }
            Route route = this.route(birth);
            double leaves = this.nowMs + birth.offsetMs();
            this.flights.add(route, this.look(birth), leaves, birth.verdict() == HitVerdict.OWN ? OWN_TRAVEL_MS
                : TRAVEL_MS, birth);
        }
    }

    private Flights.@NonNull Look look(WorldMapModel.@NonNull Birth birth) {
        float s = this.form == Form.PANEL ? 1.4f : this.scale;
        HitVerdict verdict = birth.verdict();
        if (verdict == null || verdict == HitVerdict.OWN) {
            float radius = (birth.weight() >= 100 ? 4.4f : birth.weight() >= 10 ? 3f : 1.9f) * s;
            return new Flights.Look(MarkShape.DOT, radius * 0.62f, this.ink.text,
                verdict == null ? this.ink.signal : this.ink.own, radius * 3.2f, radius * 2.3f);
        }
        float reach = 5.2f * s;
        return new Flights.Look(verdict == HitVerdict.DOOR ? MarkShape.OPEN_DIAMOND : MarkShape.DIAMOND, reach,
            this.ink.attack, this.ink.attack, reach * 3f, 4.2f * s * 2.3f);
    }

    /** A request reaches its server, or its door. */
    private void arrive(WorldMapModel.@NonNull Birth birth) {
        this.model.land(birth);
        HitVerdict verdict = birth.verdict();
        if (verdict == null || verdict == HitVerdict.OWN || this.still) {
            this.landedNow |= verdict != null;
            return;
        }
        this.landedNow = true;
        this.flashes.removeIf(at -> this.nowMs - at >= 1_000);
        boolean ban = verdict == HitVerdict.BANNED;
        boolean quiet = this.flashes.size() >= (ban ? FLASHES : PLAIN_FLASHES);
        if (!quiet) {
            this.flashes.add(this.nowMs);
        }
        for (Deck deck : this.decks) {
            if (deck.plate.server.key().equals(birth.to().server.key())) {
                if (verdict == HitVerdict.DOOR) {
                    if (!quiet) {
                        deck.landed.add(new Landed(Effect.DOOR, this.nowMs, false));
                    }
                } else {
                    deck.landed.add(new Landed(ban && !quiet ? Effect.BAN : Effect.SKULL, this.nowMs, quiet));
                }
            }
        }
        if (ban && birth.lane() != null) {
            this.bannedFrom.put(birth.lane().code, this.nowMs);
        }
    }

    /** @return the way of what sets off, one for each country, server and height of its arc */
    private @NonNull Route route(WorldMapModel.@NonNull Birth birth) {
        Deck to = this.deck(birth.to());
        WorldMapModel.Lane lane = birth.lane();
        if (lane == null) {
            Deck from = this.deck(Objects.requireNonNull(birth.from(), "a call of ours names both"));
            return to == null || from == null ? this.nowhere() : this.between(from, to);
        }
        if (to == null) {
            return this.line(lane.code, birth.verdict() != null);
        }
        boolean high = birth.verdict() != null;
        boolean door = birth.verdict() == HitVerdict.DOOR;
        String key = lane.code + (door ? "|door|" : high ? "|high|" : "|low|") + to.at;
        Route known = this.routes.get(key);
        if (known == null) {
            float end = to.y + to.height + (door ? 3f * this.scale : -0.34f * to.height);
            known = this.arc(lane.code, high).lines(1f - ARC_SHARE, Route.Pace.EVEN, this.hubX, this.busY, to.doorX(),
                this.busY, to.doorX(), end);
            this.routes.put(key, known);
        }
        return known;
    }

    /** @return the plate's place, null when its server went while something flew to it */
    private @Nullable Deck deck(WorldMapModel.@NonNull Plate plate) {
        for (Deck deck : this.decks) {
            if (deck.plate.server.key().equals(plate.server.key())) {
                return deck;
            }
        }
        return null;
    }

    /** @return the way of a call whose server went while it flew: it ends at the hub, unseen */
    private @NonNull Route nowhere() {
        return new Route(this.hubX, this.hubY).lines(1f, Route.Pace.EVEN, this.hubX, this.hubY);
    }

    /** @return the kept line of a country to the hub */
    private @NonNull Route line(@NonNull String country, boolean high) {
        String key = country + (high ? "|line high" : "|line low");
        Route known = this.routes.get(key);
        if (known == null) {
            known = this.arc(country, high);
            this.routes.put(key, known);
        }
        return known;
    }

    private @NonNull Route arc(@NonNull String country, boolean high) {
        float x = this.placeX(country);
        float y = this.placeY(country);
        float far = (float) Math.hypot(this.hubX - x, this.hubY - y);
        float lift = Math.min(far * 0.3f, this.mapHeight * 0.3f) * (high ? 1.32f : 1f) + (high ? 6f : 0f);
        return new Route(x, y).arc((x + this.hubX) / 2f, Math.max(this.mapY + 4f, (y + this.hubY) / 2f - lift),
            this.hubX, this.hubY, ARC_STEPS, ARC_SHARE, Route.Pace.GENTLE);
    }

    private @NonNull Route between(@NonNull Deck from, @NonNull Deck to) {
        String key = from.at + "|own|" + to.at;
        Route known = this.routes.get(key);
        if (known == null) {
            // A call from none of the plates loops over the one it reached.
            float aside = from == to ? to.width * 0.32f : 0f;
            float across = Math.abs(to.doorX() - from.doorX()) + aside * 2f;
            float lift = Math.min(from.y - 5f * this.scale, (7f + across * 0.035f) * this.scale);
            known = new Route(from.doorX() - aside, from.y).arc((from.doorX() + to.doorX()) / 2f, from.y - lift * 2f,
                to.doorX() + aside, to.y, ARC_STEPS, 1f, Route.Pace.GENTLE);
            this.routes.put(key, known);
        }
        return known;
    }

    private WorldMapView.@NonNull Place place(@NonNull String country) {
        WorldMapView.Place place = this.places.get(country);
        return place != null ? place : Objects.requireNonNull(this.places.get(WorldMapView.Place.UNKNOWN),
            "the map names the unknown country's station");
    }

    private float placeX(@NonNull String country) {
        return this.mapX + WorldGrid.across(this.place(country).longitude()) * this.mapWidth;
    }

    private float placeY(@NonNull String country) {
        return this.mapY + WorldGrid.down(this.place(country).latitude()) * this.mapHeight;
    }

    /** @return how brightly a country's land shines by what it sends, 0 to 1 */
    private float shine(WorldMapModel.@NonNull Lane lane) {
        long second = this.model.latest();
        return clamp(tens(lane.ordinary(second) + lane.judged(second) * 5.0) / 3f, 0f, 1f);
    }

    private @NonNull String landKey() {
        List<String> steps = new ArrayList<>();
        for (WorldMapModel.Lane lane : this.model.lanes()) {
            steps.add(lane.code + Math.round(this.shine(lane) * 4));
        }
        steps.sort(null);
        return this.width + "x" + this.height + steps;
    }

    /** The map's points and the grid's crosses, written again only when a country's brightness moved a step. */
    private void paintLand() {
        if (!this.landWas.isEmpty()) {
            if (this.nowMs - this.landAt < LAND_MS) {
                return;
            }
            this.landAt = this.nowMs;
            String now = this.landKey();
            if (now.equals(this.landWas)) {
                return;
            }
            this.landWas = now;
        } else {
            this.landAt = this.nowMs;
        }
        float s = this.scale;
        float[] shines = new float[256];
        for (WorldMapModel.Lane lane : this.model.lanes()) {
            int number = WorldGrid.numberOf(this.view.places(), lane.code);
            if (number < shines.length) {
                shines[number] = this.shine(lane);
            }
        }
        shines[0] = 0f;
        boolean[] refused = new boolean[256];
        for (String country : this.model.refused()) {
            int number = WorldGrid.numberOf(this.view.places(), country);
            if (number > 0 && number < refused.length) {
                refused[number] = true;
            }
        }
        int picked = this.pick.country() == null ? 0 : WorldGrid.numberOf(this.view.places(), this.pick.country());
        this.land.renew();
        float pitch = switch (this.form) {
            case WALL -> 8.4f * s / 1.9f;
            case PHONE -> 4.2f;
            case PANEL -> clamp(this.mapWidth / 150f, 4.6f, 7f);
        };
        float radius = pitch * 0.27f;
        float square = pitch * 6f;
        float top = this.busY + 10f * s;
        this.land.line(1f);
        int cross = Rgba.withAlpha(this.ink.signal, 0.26f);
        for (float x = this.hubX % square; x < this.width; x += square) {
            for (float y = top + square; y < this.height; y += square) {
                this.land.mark(MarkShape.PLUS, Math.round(x) + 0.5f, Math.round(y) + 0.5f, 2.5f * s, cross);
            }
        }
        int row = 0;
        for (float y = this.mapY + pitch / 2f; y < this.mapY + this.mapHeight; y += pitch * 0.866f, row++) {
            int column = 0;
            for (float x = this.mapX + (row % 2 == 1 ? pitch : pitch / 2f); x < this.mapX + this.mapWidth;
                 x += pitch, column++) {
                int number = this.grid.at((x - this.mapX) / this.mapWidth, (y - this.mapY) / this.mapHeight);
                if (number == 0) {
                    continue;
                }
                if (refused[number]) {
                    // Hollow: nothing arrives from there.
                    this.land.shimmer(0).line(Math.max(0.8f, radius * 0.45f)).mark(MarkShape.RING, x, y, radius * 1.05f,
                        number == picked ? this.ink.primary : Rgba.withAlpha(this.ink.muted, 0.6f));
                    continue;
                }
                if (number == picked) {
                    this.land.shimmer(0).mark(MarkShape.DOT, x, y, radius * 1.2f, this.ink.primary);
                    continue;
                }
                float shine = shines[number];
                float grain = noise(row, column);
                this.land.shimmer(0).mark(MarkShape.DOT, x, y, radius * (1f + 0.2f * shine),
                    Rgba.withAlpha(this.ink.signal, 0.2f + 0.1f * grain + 0.5f * shine));
                if (grain < 0.3f) {
                    this.land.shimmer(1 + (int) (noise(column, row) * MarkBatch.SHIMMERS))
                        .mark(MarkShape.DOT, x, y, radius * 1.1f, Rgba.withAlpha(this.ink.signal, 0.5f));
                }
            }
        }
    }

    /** The faint grid, the brackets round the map and the scan line going slowly down it. */
    private void lattice() {
        float s = this.scale;
        float pitch = switch (this.form) {
            case WALL -> 8.4f * s / 1.9f;
            case PHONE -> 4.2f;
            case PANEL -> clamp(this.mapWidth / 150f, 4.6f, 7f);
        };
        float square = pitch * 6f;
        float top = this.busY + 10f * s;
        int faint = Rgba.withAlpha(this.ink.signal, 0.06f);
        for (float x = this.hubX % square; x < this.width; x += square) {
            this.lattice.rect(Math.round(x), top, 1f, this.height - top, 0f, faint);
        }
        for (float y = top + square; y < this.height; y += square) {
            this.lattice.rect(0f, Math.round(y), this.width, 1f, 0f, faint);
        }
        int bracket = Rgba.withAlpha(this.ink.signal, 0.6f);
        float line = Math.max(1f, s);
        float reach = 12f * s;
        float left = this.mapX;
        float right = this.mapX + this.mapWidth;
        for (int side = 0; side < 2; side++) {
            float arm = side == 0 ? left : right - reach;
            float post = side == 0 ? left : right - line;
            this.lattice.rect(arm, top, reach, line, 0f, bracket).rect(post, top, line, reach, 0f, bracket)
                .rect(arm, this.height - line, reach, line, 0f, bracket)
                .rect(post, this.height - reach, line, reach, 0f, bracket);
        }
        if (!this.still) {
            float scan = top + (float) (this.nowMs / 9_000 % 1) * (this.height - top);
            float tail = Math.min(60f * s, scan);
            this.lattice.gradientRect(0f, scan - tail, this.width, tail, 0f, Rgba.withAlpha(this.ink.signal, 0f),
                    Rgba.withAlpha(this.ink.signal, 0.09f))
                .rect(0f, scan, this.width, Math.max(1f, s * 0.8f), 0f, Rgba.withAlpha(this.ink.signal, 0.3f));
        }
    }

    /** One line for each country heard of in the last minute, brighter the more it sends; an attack's is dashed. */
    private void paintLines() {
        this.lines.renew();
        float s = this.scale;
        long second = this.model.latest();
        for (WorldMapModel.Lane lane : this.model.lanes()) {
            float alive = this.alive(lane);
            if (alive <= 0f) {
                continue;
            }
            long ordinary = lane.ordinary(second);
            if (lane.code.equals(this.pick.country())) {
                float line = 2.6f * s;
                this.lines.style(line, Rgba.withAlpha(this.ink.primary, 0.95f)).glow(line * 3f, 0.2f, line * 7f, 0.08f)
                    .core(Math.max(0.6f, line * 0.3f), Rgba.withAlpha(this.ink.text, 0.95f), 0.28f)
                    .leg(this.line(lane.code, false), 0);
            } else if (ordinary > 0) {
                float strength = clamp(0.3f + 0.22f * tens(ordinary), 0.3f, 0.95f) * alive;
                float line = (1f + 0.65f * tens(ordinary)) * s;
                this.lines.style(line, Rgba.withAlpha(this.ink.signal, strength))
                    .glow(line * 4.2f, 0.14f, line * 11f, 0.05f)
                    .core(Math.max(0.6f, line * 0.3f), Rgba.withAlpha(this.ink.text, strength), 0.28f)
                    .leg(this.line(lane.code, false), 0);
            }
            float hot = this.hot(lane);
            if (hot > 0.02f) {
                this.lines.style(1.9f * s, Rgba.withAlpha(this.ink.attack, hot)).glow(5f * s, 0.22f, 11f * s, 0.1f)
                    .dashed(6f * s, 5f * s, 0f).leg(this.line(lane.code, true), 0);
            }
        }
    }

    /** @return how much of a country's line is left: whole while it keeps sending, gone a minute after its last */
    private float alive(WorldMapModel.@NonNull Lane lane) {
        long second = this.model.latest();
        if (lane.ordinary(second) + lane.judged(second) >= 4) {
            return 1f;
        }
        long last = lane.lastSecond();
        return last == Long.MIN_VALUE ? 0f : clamp(1f - (float) (second - last) / WorldMapModel.MINUTE, 0f, 1f);
    }

    /** @return how strongly the line of a country's attacks shows */
    private float hot(WorldMapModel.@NonNull Lane lane) {
        long second = this.model.latest();
        long attacks = lane.judged(second);
        float steady = attacks >= 3 ? clamp(0.45f + 0.35f * tens(attacks), 0.45f, 0.95f) : 0f;
        long last = lane.lastJudged();
        float fading = last == Long.MIN_VALUE ? 0f
            : clamp(1f - (float) (second - last) / WorldMapModel.MINUTE, 0f, 1f) * 0.85f;
        return Math.max(steady, fading);
    }

    /** @return the requests a minute the picture's light follows, 0 while they are not known */
    private long rate() {
        Long rate = this.model.perMinute();
        return rate == null ? 0 : rate;
    }

    private float load() {
        return clamp(tens(this.rate()) / 4.2f, 0f, 1f);
    }

    /** The trunk from the hub, breathing with the load, and the bus to each door; the calls between our servers. */
    private void paintTrunk() {
        float s = this.scale;
        float load = this.load();
        float breath = this.still ? 0.85f : 0.72f + 0.28f * (float) Math.sin(this.nowMs / (900 - 560 * load));
        for (Deck deck : this.decks) {
            Long rate = this.model.perMinute(deck.plate);
            if (deck.plate.state != PlateState.LIVE) {
                continue;
            }
            float sent = rate == null ? 0f : tens(rate);
            float strength = clamp(0.25f + 0.2f * sent, 0.25f, 0.9f);
            float line = (1f + 0.5f * sent) * s;
            this.trunk.style(line, Rgba.withAlpha(this.ink.signal, strength)).glow(0f, 0f, line * 5f, 0.2f * breath)
                .leg(this.bus(deck), 0);
        }
        float strength = 0.45f + 0.5f * load;
        Route up = this.routes.computeIfAbsent("trunk", key -> new Route(this.hubX, this.hubY)
            .lines(1f, Route.Pace.EVEN, this.hubX, this.busY));
        this.trunk.style(2.6f * s, Rgba.withAlpha(this.ink.signal, strength))
            .glow(7f * s, (0.12f + 0.3f * load) * breath / strength, 16f * s,
                (0.05f + 0.16f * load) * breath / strength)
            .leg(up, 0);
        if (!this.still && this.rate() > 0) {
            this.trunk.style(1.2f * s, Rgba.withAlpha(this.ink.text, 0.3f + 0.5f * load))
                .dashed(3f * s, 12f * s, (float) (0 - this.nowMs / 24 % 3_600) * s).leg(up, 0);
        }
        this.model.own().forEach((pair, sent) -> {
            long calls = sent.sum(this.model.latest());
            Deck from = this.deck(this.model.plate(pair.get(0)));
            Deck to = this.deck(this.model.plate(pair.get(1)));
            if (calls > 0 && from != null && to != null) {
                float own = clamp(0.3f + 0.16f * tens(calls), 0.3f, 0.75f);
                this.trunk.style(1.3f * s, Rgba.withAlpha(this.ink.own, own * 0.85f)).dashed(1.5f * s, 4f * s, 0f)
                    .glow(0f, 0f, 3.4f * s, 0.12f)
                    .leg(this.between(from, to), 0);
            }
        });
    }

    private @NonNull Route bus(@NonNull Deck deck) {
        return this.routes.computeIfAbsent("bus|" + deck.at, key -> new Route(this.hubX, this.busY)
            .lines(1f, Route.Pace.EVEN, deck.doorX(), this.busY, deck.doorX(), deck.y + deck.height + 4f * this.scale));
    }

    /** Where each line starts, the hub they end at, and a cross on the country a ban came from. */
    private void paintPoints() {
        float s = this.scale;
        long second = this.model.latest();
        for (WorldMapModel.Lane lane : this.model.lanes()) {
            float alive = this.alive(lane);
            if (alive <= 0f) {
                continue;
            }
            float x = this.placeX(lane.code);
            float y = this.placeY(lane.code);
            long ordinary = lane.ordinary(second);
            boolean red = lane.judged(second) > ordinary;
            int colour = red ? this.ink.attack : this.ink.signal;
            float strength = clamp(0.3f + 0.22f * tens(ordinary), 0.3f, 0.95f) * alive;
            if (Math.hypot(x - this.hubX, y - this.hubY) > 40f * s) {
                this.lights.mark(MarkShape.GLOW, x, y, (red ? 11f : 8f) * s, Rgba.withAlpha(colour, strength * 0.7f));
            }
            this.points.mark(MarkShape.DOT, x, y, (red ? 3f : 2.2f) * s,
                Rgba.withAlpha(colour, Math.min(1f, strength + 0.3f) * Math.min(1f, alive * 2f)));
        }
        float load = this.load();
        float breath = this.still ? 0.85f : 0.72f + 0.28f * (float) Math.sin(this.nowMs / (900 - 560 * load));
        this.lights.mark(MarkShape.GLOW, this.hubX, this.hubY, (11f + 8f * load) * s * (0.9f + 0.1f * breath),
            Rgba.withAlpha(this.ink.signal, 0.9f));
        this.lights.line(1.4f * s);
        double period = 1_700 - 1_000 * load;
        for (int i = 0; i < 2; i++) {
            float beat = this.still ? 0.35f + 0.4f * i : (float) ((this.nowMs / period + i * 0.5) % 1);
            this.lights.mark(MarkShape.RING, this.hubX, this.hubY, (4f + (12f + 8f * load) * beat) * s,
                Rgba.withAlpha(this.ink.signal, 0.8f * (1f - beat)));
        }
        this.points.mark(MarkShape.DOT, this.hubX, this.hubY, 3f * s, this.ink.text);
        this.bannedFrom.values().removeIf(at -> this.nowMs - at >= BANNED_MS);
        this.points.line(2f * s);
        this.bannedFrom.forEach((country, at) -> this.points.mark(MarkShape.CROSS, this.placeX(country),
            this.placeY(country), 5f * s, Rgba.withAlpha(this.ink.attack,
                0.35f + 0.65f * (1f - (float) ((this.nowMs - at) / BANNED_MS)))));
    }

    /** The countries that matter most now by name, never one over another: attacked from first, then by what they sent. */
    private void paintLabels() {
        int most = switch (this.form) {
            case WALL -> 9;
            case PHONE -> 3;
            case PANEL -> 6;
        };
        float s = this.scale;
        float size = Math.round((this.form == Form.PHONE ? 10 : 11) * s);
        TextStyle style = this.mono.sized(size).weighted(600);
        long second = this.model.latest();
        List<WorldMapModel.Lane> ranked = new ArrayList<>();
        Map<String, Double> scores = new HashMap<>();
        for (WorldMapModel.Lane lane : this.model.lanes()) {
            if (this.alive(lane) > 0f) {
                long judged = lane.lastJudged();
                boolean fresh = judged != Long.MIN_VALUE && second - judged < 6;
                scores.put(lane.code, (lane.code.equals(this.pick.country()) ? 1e7 : 0) + (fresh ? 1e6 : 0)
                    + lane.ordinary(second) + lane.judged(second) * 20.0);
                ranked.add(lane);
            }
        }
        ranked.sort((one, other) -> {
            int byScore = Double.compare(scores.get(other.code), scores.get(one.code));
            return byScore != 0 ? byScore : one.code.compareTo(other.code);
        });
        this.taken.clear();
        this.taken.add(new float[] {this.hubX - 16f * s, this.hubY - 14f * s, 32f * s, 28f * s});
        this.paintRefused(style, size);
        int shown = 0;
        for (WorldMapModel.Lane lane : ranked) {
            long ordinary = lane.ordinary(second);
            long judged = lane.judged(second);
            boolean hot = judged > ordinary;
            if (shown >= most + 3 || !hot && shown >= most) {
                break;
            }
            WorldMapView.Place place = this.place(lane.code);
            String name = this.form != Form.PHONE ? place.name()
                : place.code().equals(WorldMapView.Place.UNKNOWN) ? "?" : place.code();
            String at = "country." + lane.code;
            String sent = ordinary > 0 ? this.number(at, ordinary) : "";
            String attacked = judged > 0 ? this.number(at + ".attacks", judged) : "";
            float nameWidth = this.text.width(at, name, style);
            float sentWidth = sent.isEmpty() ? 0f : this.text.width(at + ".sent", sent, style);
            float attackedWidth = attacked.isEmpty() ? 0f : this.text.width(at + ".attacks", attacked, style);
            if (nameWidth <= 0f) {
                // Its first picture is painted this frame and measured by the next.
                this.wordsPending = true;
                this.text.write(this.text.under, at, name, style, 0, 0, TextAnchor.LEFT, Rgba.TRANSPARENT);
                continue;
            }
            float space = size * 0.6f;
            float wide = nameWidth + (sentWidth > 0f ? space + sentWidth : 0f)
                + (attacked.isEmpty() ? 0f : size * 1.4f + attackedWidth);
            float high = size * 1.5f;
            float from = this.placeX(lane.code);
            float x = from + 8f * s + wide < this.mapX + this.mapWidth ? from + 8f * s : from - 8f * s - wide;
            float y = clamp(this.placeY(lane.code), this.mapY + high, this.mapY + this.mapHeight - high);
            float[] box = {x - 3f, y - high / 2f, wide + 6f, high};
            if (this.taken.stream().anyMatch(other -> overlap(box, other))) {
                continue;
            }
            this.taken.add(box);
            shown++;
            this.boxes.rect(box[0], box[1], box[2], box[3], 0f, Rgba.withAlpha(this.ink.ground, 0.86f));
            float baseline = y + size * 0.36f;
            this.text.write(this.text.under, at, name, style, x, baseline, TextAnchor.LEFT,
                hot ? this.ink.attackText : this.ink.text);
            x += nameWidth;
            if (!sent.isEmpty()) {
                this.text.write(this.text.under, at + ".sent", sent, style, x + space, baseline, TextAnchor.LEFT,
                    this.ink.muted);
                x += space + sentWidth;
            }
            if (!attacked.isEmpty()) {
                this.marks.mark(MarkShape.DIAMOND, x + size * 0.75f, y, size * 0.34f, this.ink.attack);
                this.text.write(this.text.under, at + ".attacks", attacked, style, x + size * 1.35f, baseline,
                    TextAnchor.LEFT, this.ink.attackText);
            }
        }
    }

    /** The countries the kernel refuses, by name on their own land. */
    private void paintRefused(@NonNull TextStyle style, float size) {
        String why = this.word(REFUSED_THERE);
        for (String country : this.model.refused()) {
            WorldMapView.Place place = this.places.get(country);
            if (place == null || why.isEmpty()) {
                continue;
            }
            String said = (this.form == Form.PHONE ? place.code() : place.name()) + " · " + why;
            String at = "refused." + country;
            float wide = this.text.width(at, said, style);
            float left = clamp(this.placeX(country) - wide / 2f, this.mapX + 4f, this.mapX + this.mapWidth - wide - 4f);
            float y = this.placeY(country);
            this.wordsPending |= wide <= 0f;
            if (wide > 0f) {
                this.boxes.rect(left - 4f * this.scale, y - size * 0.8f, wide + 8f * this.scale, size * 1.6f, 0f,
                    Rgba.withAlpha(this.ink.ground, 0.85f));
                this.taken.add(new float[] {left - 4f, y - size, wide + 8f, size * 2f});
            }
            this.text.write(this.text.under, at, said, style, left, y + size * 0.36f, TextAnchor.LEFT,
                wide > 0f ? this.ink.muted : Rgba.TRANSPARENT);
        }
    }

    private static boolean overlap(float @NonNull [] one, float @NonNull [] other) {
        return one[0] < other[0] + other[2] && one[0] + one[2] > other[0] && one[1] < other[1] + other[3]
            && one[1] + one[3] > other[1];
    }

    /** A server: its name, its requests a minute, what was stopped there in the last minute, and what lands on it. */
    private void paintPlate(@NonNull Deck deck) {
        float s = this.scale;
        boolean phone = this.form == Form.PHONE;
        float cut = (phone ? 5f : 9f) * s;
        Landed skull = null;
        Landed ban = null;
        Landed door = null;
        for (int i = deck.landed.size() - 1; i >= 0; i--) {
            Landed landed = deck.landed.get(i);
            double lasts = switch (landed.effect()) {
                case SKULL -> SKULL_MS;
                case BAN -> BAN_MS;
                case DOOR -> DOOR_MS;
            };
            if (this.nowMs - landed.atMs() >= lasts) {
                deck.landed.remove(i);
                continue;
            }
            switch (landed.effect()) {
                case SKULL -> skull = skull == null ? landed : skull;
                case BAN -> ban = ban == null ? landed : ban;
                case DOOR -> door = door == null ? landed : door;
            }
        }
        float hot = ban != null ? 1f : skull != null && !skull.quiet() ? 1f - this.share(skull, SKULL_MS) : 0f;
        boolean pressed = deck.plate.server.key().equals(this.pick.server());
        int edge = hot > 0.05f ? Rgba.withAlpha(this.ink.attack, 0.4f + 0.6f * hot)
            : pressed ? this.ink.primary : Rgba.withAlpha(this.ink.signal, 0.36f);
        this.boxes.cutRect(deck.x, deck.y, deck.width, deck.height, cut,
            Rgba.withAlpha(Rgba.mix(this.ink.plate, this.ink.attack, 0.16f * hot), 0.92f), edge, pressed ? 2f * s : s);
        this.paintDoor(deck, door);

        Long known = this.model.perMinute(deck.plate);
        long rate = known == null ? 0 : known;
        deck.shown = known == null ? -1 : deck.shown < 0 || this.still || Math.abs(rate - deck.shown) < 0.5 ? rate
            : deck.shown + (rate - deck.shown) * 0.05;
        String figure = this.number(deck.at, Math.round(deck.shown));
        float pad = (phone ? 5f : 9f) * s;
        String name = phone && this.decks.size() > 1 ? this.shortName(deck.plate.server.name())
            : deck.plate.server.name();
        boolean silent = deck.plate.state == PlateState.AWAY || deck.plate.state == PlateState.OLDER;
        float room = deck.width - 2f * pad - (this.countries ? 17f * s : 0f);
        float nameSize = Math.round((phone ? 10f : 12.5f) * s * this.nameShare);
        TextStyle nameStyle = (phone ? this.mono : this.sans).weighted(600).sized(nameSize);
        this.fitNames(this.text.width(deck.at + ".name", name, nameStyle), room);
        TextBatch words = this.text.under;
        words.clip(deck.x, deck.y, pad + room, deck.height);
        this.text.write(words, deck.at + ".name", name, nameStyle, deck.x + pad, deck.y + pad + nameSize * 0.82f,
            TextAnchor.LEFT, phone && silent ? this.ink.muted : this.ink.text);
        words.unclipped();
        TextStyle small = this.mono.sized(Math.round(10f * s)).weighted(500);
        if (this.countries && deck.plate.server.country() != null) {
            this.text.write(words, deck.at + ".country", deck.plate.server.country(), small,
                deck.x + deck.width - pad, deck.y + pad + nameSize * 0.8f, TextAnchor.RIGHT, this.ink.muted);
        }
        if (deck.plate.state != PlateState.LIVE) {
            if (!phone) {
                this.paintSilence(deck, small, deck.y + pad + nameSize + 16f * s, pad);
            }
            return;
        }
        if (known == null) {
            return;
        }
        float figureSize = Math.round((phone ? 13f : 19f) * s);
        TextStyle figureStyle = this.mono.sized(figureSize).weighted(700);
        float baseline = phone ? deck.y + deck.height - pad : deck.y + pad + nameSize + figureSize * 0.95f + 2f * s;
        this.text.write(words, deck.at + ".rate", figure, figureStyle, deck.x + pad, baseline, TextAnchor.LEFT,
            this.ink.text);
        if (!phone) {
            float figureWidth = this.text.width(deck.at + ".rate", figure, figureStyle);
            String per = this.word(PER_MINUTE);
            if (figureWidth + 3f * s + this.text.width(deck.at + ".per", per, small) <= deck.width - 2f * pad) {
                this.text.write(words, deck.at + ".per", per, small, deck.x + pad + figureWidth + 3f * s, baseline,
                    TextAnchor.LEFT, this.ink.muted);
            }
            this.paintStopped(deck, pad);
        }
        if (ban != null) {
            this.paintBan(deck, ban, cut, pad);
        } else if (skull != null) {
            this.paintSkull(deck, skull);
        }
    }

    /**
     * Has the names of every plate drawn at one size the widest of them fits its plate at, down to three fifths, then
     * cut. Where the country beside them would cost them more than three tenths, the names keep that room.
     */
    private void fitNames(float asWide, float room) {
        if (asWide <= room || this.nameShare <= 0.6f) {
            return;
        }
        float share = this.nameShare * room / asWide * 0.99f;
        if (this.countries && share < 0.7f) {
            this.countries = false;
            this.nameShare = 1f;
        } else {
            this.nameShare = Math.max(0.6f, share);
        }
        this.wordsPending = true;
    }

    /**
     * Why a plate has no figures: its server does not answer, or its version cannot tell; nothing while it is asked. A
     * phone's plate has no room for it: its name is drawn faint, and the list under the picture says why.
     */
    private void paintSilence(@NonNull Deck deck, @NonNull TextStyle style, float baseline, float pad) {
        Microcopy why = switch (deck.plate.state) {
            case LIVE, WAITING -> null;
            case AWAY -> AWAY;
            case OLDER -> OLDER;
        };
        if (why != null) {
            TextBatch words = this.text.under;
            String said = this.word(why);
            boolean whole = this.text.width(deck.at + ".silence", said, style) <= deck.width - 2f * pad;
            // Two words that do not fit beside each other stand under each other.
            String[] lines = whole ? new String[] {said} : said.split(" ");
            words.clip(deck.x, deck.y, deck.width - pad, deck.height);
            for (int i = 0; i < lines.length; i++) {
                this.text.write(words, deck.at + ".silence" + (whole ? "" : "." + i), lines[i], style, deck.x + pad,
                    baseline + i * style.sizePx() * 1.3f, TextAnchor.LEFT, this.ink.muted);
            }
            words.unclipped();
        }
    }

    /** What was stopped at a server in the last minute: refused, at the door, in the kernel; nothing where nothing was. */
    private void paintStopped(@NonNull Deck deck, float pad) {
        float s = this.scale;
        float size = Math.round(10.5f * s);
        TextStyle style = this.mono.sized(size).weighted(600);
        long second = this.model.latest();
        float x = deck.x + pad;
        float baseline = deck.y + deck.height - pad + 1f;
        long attacks = deck.plate.attacks.sum(second);
        long door = deck.plate.door.sum(second);
        if (attacks > 0) {
            String count = this.number(deck.at + ".attacks", attacks);
            this.marks.mark(MarkShape.SKULL, x + size * 0.55f, baseline - size * 0.36f, size * 0.625f, this.ink.attack);
            this.text.write(this.text.under, deck.at + ".attacks", count, style, x + size * 1.35f, baseline,
                TextAnchor.LEFT, this.ink.attackText);
            x += size * 1.5f + this.text.width(deck.at + ".attacks", count, style) + 7f * s;
        }
        if (door > 0) {
            String count = this.number(deck.at + ".door", door);
            this.marks.line(1.7f * s).mark(MarkShape.CROSS, x + size * 0.34f, baseline - size * 0.36f, size * 0.34f,
                this.ink.attack);
            this.text.write(this.text.under, deck.at + ".door", count, style, x + size * 0.95f, baseline,
                TextAnchor.LEFT, this.ink.attackText);
            x += size * 1.1f + this.text.width(deck.at + ".door", count, style) + 7f * s;
        }
        Long kernel = deck.plate.packets();
        if (kernel != null && kernel > 0 && deck.x + deck.width - x > size * 4.2f) {
            String count = this.number(deck.at + ".kernel", kernel);
            this.marks.line(1f).mark(MarkShape.HATCHED_SQUARE, x + size * 0.4f, baseline - size * 0.38f, size * 0.4f,
                this.ink.muted);
            this.text.write(this.text.under, deck.at + ".kernel", count, style, x + size * 1.05f, baseline,
                TextAnchor.LEFT, this.ink.muted);
        }
    }

    /** The door under a plate: two posts; it closes and flares when it stops somebody. */
    private void paintDoor(@NonNull Deck deck, @Nullable Landed stopped) {
        float s = this.scale;
        float half = 9f * s;
        float y = deck.y + deck.height + 3f * s;
        float flare = stopped == null ? 0f : 1f - this.share(stopped, DOOR_MS);
        float thick = (2f + 2f * flare) * s;
        int colour = flare > 0f ? this.ink.attack : this.ink.muted;
        if (flare > 0.25f) {
            this.boxes.rect(deck.doorX() - half, y - thick / 2f, half * 2f, thick, 0f, colour);
        } else {
            this.boxes.rect(deck.doorX() - half, y - thick / 2f, half * 0.62f, thick, 0f, colour)
                .rect(deck.doorX() + half * 0.38f, y - thick / 2f, half * 0.62f, thick, 0f, colour);
        }
        if (flare > 0f) {
            this.stamps.line(2.2f * s).mark(MarkShape.CROSS, deck.doorX(), y + 9f * s, (5f + 9f * (1f - flare)) * s,
                Rgba.withAlpha(this.ink.attack, flare));
        }
    }

    /** An attack refused where it landed: the skull snaps in torn, a ring runs out from it, it stands and fades. */
    private void paintSkull(@NonNull Deck deck, @NonNull Landed skull) {
        float s = this.scale;
        boolean phone = this.form == Form.PHONE;
        float since = (float) (this.nowMs - skull.atMs());
        float share = this.share(skull, SKULL_MS);
        boolean loud = !skull.quiet() && !this.still;
        float size = (phone ? 19f : 27f) * s * (loud && since < 90f ? 1.4f - 0.4f * since / 90f : 1f);
        float x = deck.x + deck.width - (phone ? 8f : 15f) * s;
        float y = deck.y + (phone ? 2f : 3f) * s;
        float fade = share > 0.7f ? (1f - share) / 0.3f : 1f;
        if (loud && since < 480f) {
            float run = since / 480f;
            this.rings.line((2.6f - 1.8f * run) * s).mark(MarkShape.RING, x, y, (8f + 30f * run) * s,
                Rgba.withAlpha(this.ink.attack, (1f - run) * 0.9f));
        }
        this.stamps.unclipped().mark(MarkShape.DOT, x, y + size * 0.02f, size * 0.62f,
            Rgba.withAlpha(this.ink.ground, fade));
        float tear = loud && since < 220f ? (1f - since / 220f) * 9f * s : 0f;
        this.torn(x - size, y - size, size * 2f, size * 2f, tear, 0f, skull.atMs(), (aside, pale) ->
            this.stamps.mark(MarkShape.SKULL_AND_BONES, x + aside, y, size / 2f,
                Rgba.withAlpha(pale ? this.ink.text : this.ink.attack, fade * (pale ? 0.45f : 1f))));
    }

    /** A ban, louder: the plate covered, two rings, the stamp snapping in torn and breaking up as it goes. */
    private void paintBan(@NonNull Deck deck, @NonNull Landed ban, float cut, float pad) {
        float s = this.scale;
        boolean phone = this.form == Form.PHONE;
        float since = (float) (this.nowMs - ban.atMs());
        float share = this.share(ban, BAN_MS);
        float out = share > 0.92f ? (1f - share) / 0.08f : 1f;
        float middleX = deck.x + deck.width / 2f;
        float middleY = deck.y + deck.height / 2f;
        this.covers.cutRect(deck.x, deck.y, deck.width, deck.height, cut, Rgba.withAlpha(this.ink.plate, 0.94f * out),
            Rgba.withAlpha(this.ink.attack, out), 2f * s);
        if (!this.still && since < 900f) {
            for (int i = 0; i < 2; i++) {
                float run = (since - i * 160f) / 740f;
                if (run > 0f && run < 1f) {
                    this.rings.line((3f - 2.2f * run) * s).mark(MarkShape.RING, middleX, middleY,
                        (12f + 80f * run) * s, Rgba.withAlpha(this.ink.attack, (1f - run) * 0.9f));
                }
            }
        }
        float size = (phone ? 26f : 34f) * s * (!this.still && since < 110f ? 1.3f - 0.3f * since / 110f : 1f);
        float leaving = share > 0.66f ? (share - 0.66f) / 0.34f : 0f;
        float tear = this.still ? 0f : since < 320f ? (1f - since / 320f) * 14f * s : leaving * 18f * s;
        String said = BlastString.upper(this.word(BANNED));
        boolean narrow = deck.width < 150f * s;
        TextStyle style = this.mono.sized(Math.round((narrow ? 9.5f : 15f) * s)).weighted(800);
        this.torn(deck.x, deck.y - 4f * s, deck.width, deck.height + 8f * s, tear, this.still ? 0f : leaving * 0.9f,
            ban.atMs(), (aside, pale) -> {
                int colour = Rgba.withAlpha(pale ? this.ink.text : this.ink.attack, out * (pale ? 0.45f : 1f));
                if (phone || narrow) {
                    this.stamps.mark(MarkShape.SKULL_AND_BONES, middleX + aside, middleY - (phone ? 0f : 7f * s),
                        size / 2f, colour);
                    if (!phone) {
                        this.text.write(this.text.over, "banned", said, style, middleX + aside,
                            deck.y + deck.height - 6f * s, TextAnchor.CENTER, colour);
                    }
                } else {
                    this.stamps.mark(MarkShape.SKULL_AND_BONES, deck.x + pad + size / 2f + aside, middleY, size / 2f,
                        colour);
                    this.text.write(this.text.over, "banned", said, style, deck.x + pad + size + 8f * s + aside,
                        middleY + 5f * s, TextAnchor.LEFT, colour);
                }
            });
    }

    /** Draws a mark at a step aside, or its pale copy. */
    private interface Stamp {
        void at(float aside, boolean pale);
    }

    /**
     * Draws something torn into bands that jump sideways, a pale copy beside each, some missing as it breaks up.
     *
     * @param tear how far a band jumps at most; under half a pixel and with nothing missing it is drawn whole
     * @param gone the share of the bands that go missing
     */
    private void torn(float x, float y, float width, float height, float tear, float gone, double seed,
                      @NonNull Stamp stamp) {
        this.stamps.unclipped();
        this.text.over.unclipped();
        if (tear <= 0.5f && gone <= 0f) {
            stamp.at(0f, false);
            return;
        }
        int bands = 6;
        float high = height / bands;
        int tick = (int) (this.nowMs / 55 % 100_000);
        float grain = (float) (seed % 977);
        for (int i = 0; i < bands; i++) {
            if (gone > 0f && noise(grain + i * 3.1f, tick + 9) < gone) {
                continue;
            }
            float aside = (noise(grain + i * 7.3f, tick) - 0.5f) * 2f * tear;
            this.stamps.clip(x - tear - 2f, y + i * high, width + 2f * tear + 4f, high);
            this.text.over.clip(x - tear - 2f, y + i * high, width + 2f * tear + 4f, high);
            if (tear > 1f) {
                stamp.at(aside - tear * 0.6f, true);
            }
            stamp.at(aside, false);
        }
        this.stamps.unclipped();
        this.text.over.unclipped();
    }

    private float share(@NonNull Landed landed, double lasts) {
        return (float) Math.min(1, (this.nowMs - landed.atMs()) / lasts);
    }

    /** @return a name in three characters: its first ones, or the first and the number it ends in */
    private @NonNull String shortName(@NonNull String name) {
        int number = name.length();
        while (number > 0 && Character.isDigit(name.charAt(number - 1))) {
            number--;
        }
        String digits = name.substring(number);
        return BlastString.upper(name.length() <= 3 ? name : number > 0 && !digits.isEmpty() && digits.length() < 3
            ? name.charAt(0) + digits : name.substring(0, 3));
    }

    /** @return the number in the reader's writing, worded once for each value a place shows */
    private @NonNull String number(@NonNull String place, long value) {
        String key = String.valueOf(value);
        String known = this.worded.get(key);
        if (known == null) {
            known = this.words.word(copy("activity_count").withArg("count", value));
            if (known.isEmpty()) {
                this.wordsPending = true;
                return key;
            }
            if (this.worded.size() > 2_000) {
                this.worded.clear();
            }
            this.worded.put(key, known);
        }
        return known;
    }

    private @NonNull String word(@NonNull Microcopy copy) {
        String said = this.worded.get(copy.key());
        if (said == null) {
            said = this.words.word(copy);
            if (said.isEmpty()) {
                this.wordsPending = true;
                return said;
            }
            this.worded.put(copy.key(), said);
        }
        return said;
    }

    /** @return the picture in words, for a reader who cannot see it; empty while its catalog is on its way */
    private @NonNull String described() {
        long second = this.model.latest();
        List<Microcopy> said = new ArrayList<>();
        Long rate = this.model.perMinute();
        if (rate != null) {
            said.add(PICTURE.withArg("count", rate));
        }
        for (Deck deck : this.decks) {
            Long its = this.model.perMinute(deck.plate);
            if (its == null) {
                if (deck.plate.state == PlateState.AWAY || deck.plate.state == PlateState.OLDER) {
                    said.add((deck.plate.state == PlateState.AWAY ? PICTURE_AWAY : PICTURE_OLDER)
                        .withArg("name", deck.plate.server.name()));
                }
                continue;
            }
            said.add(PICTURE_SERVER.withArg("name", deck.plate.server.name())
                .withArg("count", its).withArg("attacks", deck.plate.attacks.sum(second)));
        }
        List<WorldMapModel.Lane> lanes = new ArrayList<>(this.model.lanes());
        lanes.removeIf(lane -> this.alive(lane) <= 0f);
        lanes.sort((one, other) -> {
            int byCount = Long.compare(other.ordinary(second) + other.judged(second),
                one.ordinary(second) + one.judged(second));
            return byCount != 0 ? byCount : one.code.compareTo(other.code);
        });
        for (WorldMapModel.Lane lane : lanes.subList(0, Math.min(6, lanes.size()))) {
            long judged = lane.judged(second);
            said.add((judged > 0 ? PICTURE_ATTACKS.withArg("attacks", judged) : PICTURE_COUNTRY)
                .withArg("country", this.place(lane.code).name()).withArg("count", lane.ordinary(second)));
        }
        return this.words.word(Microcopy.sentences(said));
    }

    /** @return the power of ten a count is, 0 for none */
    private static float tens(double count) {
        return (float) Math.log10(1 + count);
    }

    /** @return a steady grain between 0 and 1 of two numbers */
    private static float noise(float one, float other) {
        double wave = Math.sin(one * 127.1 + other * 311.7) * 43_758.5453;
        return (float) (wave - Math.floor(wave));
    }

    private static float clamp(float value, float least, float most) {
        return Math.max(least, Math.min(most, value));
    }
}
