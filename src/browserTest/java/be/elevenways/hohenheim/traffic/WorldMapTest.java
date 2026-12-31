package be.elevenways.hohenheim.traffic;

import be.elevenways.hohenheim.traffic.map.StoppedAt;
import be.elevenways.hohenheim.traffic.map.WorldGrid;
import be.elevenways.hohenheim.traffic.map.WorldMapDriver;
import be.elevenways.hohenheim.traffic.map.WorldMapFigures;
import be.elevenways.hohenheim.traffic.map.LinkedTraffic;
import be.elevenways.hohenheim.traffic.map.PlateState;
import be.elevenways.hohenheim.traffic.map.WorldMapModel;
import be.elevenways.hohenheim.traffic.map.WorldMapPick;
import be.elevenways.hohenheim.traffic.map.WorldMapSummary;
import be.elevenways.hohenheim.traffic.map.WorldMapView;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.traffic.common.HitFacts;
import be.elevenways.zenit.traffic.common.LiveHit;
import be.elevenways.zenit.traffic.common.LiveHits;
import be.elevenways.zenit.traffic.common.LiveSource;
import be.elevenways.zenit.traffic.common.LiveTally;
import be.elevenways.zenit.traffic.common.StatusClass;
import be.elevenways.zenit3d.common.input.InputEvent;
import be.elevenways.zenit3d.common.surface.SurfaceOptions;
import be.elevenways.zenit3d.common.text.TextStyle;
import be.elevenways.zenit3d.server.OffscreenSurface;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The world map's picture on the server's surface, fed frames of two servers: what flies, what it counts where it
 * lands, what the page is told, and what stands still under reduced motion.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class WorldMapTest {

    private static final long SECOND = 1_800_000_000L;
    private static final HitFacts BELGIUM = new HitFacts("BE", null);
    private static final HitFacts OWN = new HitFacts(null, "own");
    private static final HitFacts ATTACK = new HitFacts("US", "attack");

    private final List<Integer> flown = new ArrayList<>();
    private WorldMapFigures figures;
    private String said;
    private boolean pointing;
    private WorldMapModel model;
    private WorldMapDriver driver;
    private OffscreenSurface surface;

    @BeforeEach
    void open() {
        Blast.ensureAutoLoaded();
        WorldMapView view = view();
        // Nothing counted what was stopped before this page opened; the journey of what no site answered has that.
        this.model = new WorldMapModel(view.openings().stream().map(opening -> new WorldMapView.Opening(opening.server(),
            opening.refused(), null, List.of(), null)).toList());
        this.driver = new WorldMapDriver(this.model, view, WorldMapTest::worded, new WorldMapDriver.Colours(
            0xFFFFFFFF, 0x999999FF, 0x5EE7FFFF, 0xC8F65AFF, 0xFF5C6CFF, 0xFF8C9CFF, 0x070B16FF, 0x0D1424FF, 0x7AA6FFFF),
            TextStyle.DEFAULT, TextStyle.DEFAULT, false, new WorldMapDriver.Shown() {
                @Override
                public void minute(String picture) {
                    WorldMapTest.this.said = picture;
                }

                @Override
                public void figures(WorldMapFigures rolled) {
                    WorldMapTest.this.figures = rolled;
                }

                @Override
                public void flying(int marks) {
                    WorldMapTest.this.flown.add(marks);
                }

                @Override
                public void fits(float heightPx) {
                }

                @Override
                public void pointing(boolean pressable) {
                    WorldMapTest.this.pointing = pressable;
                }
            });
        this.surface = new OffscreenSurface(720, 520, SurfaceOptions.TRANSPARENT);
        this.driver.attach(this.surface);
    }

    @AfterEach
    void close() {
        this.driver.detach();
        this.surface.dispose();
    }

    @Test
    void requestsFlyAsDotsAndAnAttackIsCountedWhereItLands() {
        // 1. Before anything was heard each server shows its minute before the page opened, and nothing flies.
        this.draw(0);
        assertEquals(72, this.figures.rate(), "step 1: the rate is the minute the totals knew");
        assertEquals(1_000L, this.figures.today().requests(), "step 1: today over both servers");
        assertNull(this.figures.today().kernel(), "step 1: what nothing counts has no figure");
        assertEquals(0, this.last(), "step 1: nothing flies");

        // 2. Three requests and an attack of one second set off: four marks, the attack counted nowhere yet.
        this.driver.offer("a", frame(SECOND, 4, List.of(hit(SECOND, 100, "/.env", ATTACK)),
            new LiveTally(BELGIUM, 3), new LiveTally(ATTACK, 1)));
        this.draw(1_000);
        this.draw(2_100);
        assertEquals(4, this.last(), "step 2: a dot for each request and a mark for the attack");
        assertEquals(1_004L, Math.round(this.model.today().requests()), "step 2: counted at once");
        assertEquals(0, this.summary().minuteAttacks(), "step 2: the attack has not landed");
        assertTrue(this.summary().events().isEmpty(), "step 2: nor is it told");

        // 3. Landed: the plate, the country's list and the ticker say it at one moment.
        this.draw(4_400);
        assertEquals(0, this.last(), "step 3: every mark arrived");
        WorldMapSummary summary = this.summary();
        assertEquals(1, summary.minuteAttacks(), "step 3: counted where it landed");
        assertEquals(List.of("US"), summary.attacks().stream().map(WorldMapSummary.Country::code).toList(),
            "step 3: listed by its country");
        assertEquals("GET /.env", summary.events().getFirst().asked(), "step 3: told by what it asked");
        assertEquals("attack", summary.events().getFirst().verdict(), "step 3: and what it was judged");
        assertTrue(this.said.contains("wmap_picture"), "step 3: the picture is put in words: " + this.said);

        // 4. A crowded minute flies no more: a dot stands for ten requests, then for a hundred; every figure is whole.
        this.driver.offer("b", frame(SECOND + 3, 600, List.of(), new LiveTally(BELGIUM, 600)));
        this.draw(4_410);
        this.draw(5_420);
        assertEquals(6, this.last(), "step 4: six dots of a hundred");
        assertEquals(1_604L, Math.round(this.model.today().requests()), "step 4: the count is every request");

        // 5. Attacks past the frame's room are counted though they have no mark, a verdict nobody knows is a request
        //    alone, and a frame of a server without a plate is nobody's.
        this.driver.offer("b", frame(SECOND + 4, 9, List.of(), new LiveTally(ATTACK, 7),
            new LiveTally(new HitFacts("FR", "from-the-future"), 2)));
        this.driver.offer("hidden", frame(SECOND + 4, 500, List.of(), new LiveTally(BELGIUM, 500)));
        assertEquals(8, this.summary().minuteAttacks(), "step 5: all seven counted");
        assertEquals(1_613L, Math.round(this.model.today().requests()), "step 5: the hidden server's in no total");

        // 5b. A call of one of our own servers that has no plate loops over the one it reached, and is a request too.
        this.draw(8_500);
        this.driver.offer("a", frame(SECOND + 8, 1, List.of(hit(SECOND + 8, 1, "/", OWN)), new LiveTally(OWN, 1)));
        this.draw(8_510);
        this.draw(8_700);
        assertEquals(1, this.last(), "step 5b: it flies");
        assertEquals(8, this.summary().minuteAttacks(), "step 5b: and is no attack");

        // 6. A minute later a quiet country's line and its attacks of the minute are gone, the ten minutes' are not.
        this.driver.offer("a", frame(SECOND + 70, 0, List.of()));
        assertEquals(0, this.summary().minuteAttacks(), "step 6: the minute is the last one only");
        assertEquals(8, this.summary().attacks().getFirst().count(), "step 6: the ten minutes keep them");
    }

    @Test
    void whatIsNoRequestOfASiteIsToldBesideTheRequestsAndCountedInNoneOfThem() {
        WorldMapView view = view();
        WorldMapModel model = new WorldMapModel(view.openings());
        HitFacts door = new HitFacts("US", "door");
        HitFacts banned = new HitFacts("US", "banned");

        // 1. A failed login, a stop at the door, a ban and the kernel's minute arrive as sources of their own.
        model.accept("a", new LiveHits(SECOND, List.of(
            told("ssh", 0, new LiveHit(SECOND * 1_000, "", "unknown_name", 403, 0, "", 1, "203.0.113.7", ATTACK)),
            told("door", 0, new LiveHit(SECOND * 1_000 + 1, "GET", "/x", 403, 0, "", 1, "203.0.113.8", door)),
            told("ban", 0, new LiveHit(SECOND * 1_000 + 2, "24", "", 403, 0, "", 1,
                new StoppedAt.Banned("203.0.113.7", "Tried 3 names").spelled(), banned)),
            told("kernel/listed", 60, new LiveHit(SECOND * 1_000, "", "", 403, 60, "", 1, "", HitFacts.NONE)),
            told("kernel/banned", 30, new LiveHit(SECOND * 1_000, "", "", 403, 30, "", 1, "", HitFacts.NONE)))));
        // Nothing is drawn, so what flies lands as on a page that is paused.
        this.land(model);
        WorldMapView.Today today = model.today();
        assertEquals(1_000L, today.requests(), "step 1: none of them is a request");
        assertEquals(1L, today.attacks(), "step 1: the login is an attack, the ban it earned is not one more");
        assertEquals(90L, today.kernel(), "step 1: packets, from the first reading on");

        // 2. The ticker tells each in its own words, the ban by its reason and its length.
        List<WorldMapSummary.Event> events = model.summary().events();
        assertEquals("Tried 3 names", events.get(0).asked(), "step 2: why");
        assertEquals(24L, events.get(0).banHours(), "step 2: for how long");
        assertEquals("GET /x", events.get(1).asked(), "step 2: what the door refused");
        assertEquals("unknown_name", events.get(2).login(), "step 2: a login asked nothing of a site");

        // 3. The list holds the ten minutes of before the page opened too.
        WorldMapSummary.Country before = model.summary().attacks().getFirst();
        assertEquals("BE 5 1", before.code() + " " + before.count() + " " + before.banned(), "step 3: counted before");
        assertNull(model.summary().attacksSince(), "step 3: so it is the whole ten minutes");

        // 4. The server's sheet keeps them apart: what was refused, banned and stopped at the door, and each rule.
        WorldMapSummary.ServerSheet sheet = model.summary(WorldMapPick.server("a")).server();
        assertEquals("6 2 1", sheet.stopped().refused() + " " + sheet.stopped().banned() + " " + sheet.stopped().door(),
            "step 4: over ten minutes, before the page opened too");
        assertEquals("[listed 60, banned 30]", sheet.packets().stream().map(read -> read.rule() + " " + read.count())
            .toList().toString(), "step 4: by rule");
        assertEquals(3, sheet.stopped().told(), "step 4: one by one, what was told so");
        assertFalse(sheet.stopped().whole(), "step 4: which is not all that was counted");
        assertEquals("203.0.113.7", sheet.stopped().events().getFirst().visitor(), "step 4: the ban's address");

        // 5. A rule that is not read in the next minute is gone; nothing of a ban's reason goes where no visitor does.
        model.accept("a", new LiveHits(SECOND + 60, List.of(
            told("kernel/listed", 5, new LiveHit(SECOND * 1_000, "", "", 403, 5, "", 1, "", HitFacts.NONE)))));
        assertEquals(5L, model.summary(WorldMapPick.server("a")).server().kernel(), "step 5: the latest reading alone");
        assertEquals(95L, model.today().kernel(), "step 5: today adds up");
        assertEquals("", new LiveHit(SECOND * 1_000, "24", "", 403, 0, "", 1, "1.2.3.4 why", banned).withoutVisitor()
            .path(), "step 5: a wall screen's frame holds no reason");
    }

    @Test
    void aPressOpensTheSheetOfWhatStandsThere() {
        this.driver.offer("a", frame(SECOND, 6, List.of(hit(SECOND, 100, "/.env", ATTACK)), new LiveTally(BELGIUM, 5),
            new LiveTally(ATTACK, 1)));
        this.draw(1_000);
        this.draw(4_000);

        // 1. The land of the first third is Belgium's: the pointer says it can be pressed, the press opens its sheet.
        this.driver.input(new InputEvent.PointerMove(1, 60, 480));
        assertTrue(this.pointing, "step 1: over land");
        this.press(60, 480);
        this.draw(4_100);
        assertEquals("BE", this.driver.picked().country(), "step 1: pressed");
        WorldMapSummary.CountrySheet sheet = this.model.summary(this.driver.picked()).country();
        assertEquals("5 a", sheet.requests() + " " + sheet.servers().getFirst().key(), "step 1: what it asked, of whom");

        // 2. The sea lets go of it; a drag presses nothing.
        this.press(300, 480);
        assertTrue(this.driver.picked().isNone(), "step 2: nothing stands there");
        this.driver.input(new InputEvent.PointerDown(1, 60, 480, 0));
        this.driver.input(new InputEvent.PointerUp(1, 90, 480));
        assertTrue(this.driver.picked().isNone(), "step 2: a drag");

        // 3. A plate opens its server's; it stands while paused too, and a wall screen has nothing to press.
        this.driver.pause(true);
        this.draw(4_200);
        int drawn = this.driver.frames();
        this.press(300, 60);
        this.draw(4_300);
        assertEquals("a", this.driver.picked().server(), "step 3: the first plate");
        assertEquals(drawn + 1, this.driver.frames(), "step 3: drawn though paused");
        assertEquals("BE 5", this.model.summary(this.driver.picked()).server().from().getFirst().key() + " "
            + this.model.summary(this.driver.picked()).server().from().getFirst().count(), "step 3: who asks it most");
        this.driver.wall(true);
        this.press(300, 60);
        assertTrue(this.driver.picked().isNone(), "step 3: not on a wall screen");
    }

    @Test
    void aLinkedServerIsDrawnWhileItTellsAndLeavesNoTraceOnceItGoes() {
        WorldMapView.Today today = new WorldMapView.Today(1_000L, 2L, null, null, null);
        this.driver.offer("a", frame(SECOND, 5, List.of(), new LiveTally(BELGIUM, 5)));

        // 1. A plate that waits has no rate, and the total says what is known.
        this.driver.offer(new LinkedTraffic("c", "waiting",
            WorldMapView.Opening.unheard("c", "Gamma", null, PlateState.WAITING), null));
        this.draw(1_000);
        assertEquals("2 of 3", this.summary().live() + " of " + this.summary().servers().size(), "step 1: two tell");
        assertNull(this.summary().servers().getLast().requests(), "step 1: its rate is not known, never 0");

        // 2. It opens with what it counted, and its second counts with the others'.
        this.driver.offer(new LinkedTraffic("c", "live", new WorldMapView.Opening(new WorldMapView.Server("c", "Gamma",
            "BE", "live", 120L, null, today, null), List.of(), List.of(new WorldMapView.Before(SECOND - 60, "BE", 7, 0,
            0)), List.of(), List.of(new WorldMapView.SignedIn("BE", 3L))), null));
        this.driver.offer(new LinkedTraffic("c", "live", null, frame(SECOND, 14, List.of(), new LiveTally(BELGIUM, 10),
            new LiveTally(new HitFacts("US", null), 4))));
        this.draw(1_100);
        assertEquals(2, this.lines(), "step 2: a line of the country it alone hears from too");
        assertEquals(2_019, this.model.today().requests(), "step 2: today over all three");
        WorldMapSummary.CountrySheet sheet = this.model.summary(WorldMapPick.country("BE")).country();
        assertEquals("c 10, a 5", sheet.servers().get(0).key() + " " + sheet.servers().get(0).count() + ", "
            + sheet.servers().get(1).key() + " " + sheet.servers().get(1).count(), "step 2: who was asked");
        assertEquals(7, sheet.stopped().refused(), "step 2: the attacks it had refused before the page opened");
        assertEquals("c 3", sheet.signedIn().getFirst().key() + " " + sheet.signedIn().getFirst().count(),
            "step 2: signed in from there, at which server");
        WorldMapSummary.CountrySheet refused = this.model.summary(WorldMapPick.country("US")).country();
        assertFalse(refused.gone(), "step 2: one server lets it in");
        assertEquals(List.of("Alpha", "Beta"), refused.goneAt(), "step 2: and these refuse it");

        // 3. It falls silent: a name, no figure, and the refused country is refused everywhere that answers.
        this.driver.offer(new LinkedTraffic("c", "away", null, null));
        this.draw(1_200);
        assertNull(this.model.summary(WorldMapPick.server("c")).server().requests(), "step 3: no guess");
        assertTrue(this.model.summary(WorldMapPick.country("US")).country().gone(), "step 3: by all that answer");

        // 4. Taken away, nothing it told is in any figure, and its sheet closes.
        this.driver.pick(WorldMapPick.server("c"));
        this.driver.offer(new LinkedTraffic("c", null, null, null));
        this.draw(1_300);
        assertTrue(this.driver.picked().isNone(), "step 4: its sheet is closed");
        assertEquals(2, this.summary().servers().size(), "step 4: not counted");
        assertEquals(1_005, this.model.today().requests(), "step 4: nor in today");
        assertEquals(1, this.lines(), "step 4: nor the line of the country it alone heard from");
        sheet = this.model.summary(WorldMapPick.country("BE")).country();
        assertEquals("5 0", sheet.requests() + " " + sheet.stopped().refused(), "step 4: nor of the country");

        // 5. Where nothing counted the minute before, the rate is unknown until a minute was heard.
        this.driver.offer(new LinkedTraffic("d", "live", new WorldMapView.Opening(new WorldMapView.Server("d", "Delta",
            null, "live", null, null, today, null), List.of(), null, List.of(), null), null));
        assertNull(this.summary().servers().getLast().requests(), "step 5: not 0");
    }

    /** @return how many countries the picture in words names, which are those with a line */
    private int lines() {
        return this.said.split("wmap_picture_country", -1).length - 1;
    }

    private void press(double x, double y) {
        this.driver.input(new InputEvent.PointerDown(1, x, y, 0));
        this.driver.input(new InputEvent.PointerUp(1, x, y));
    }

    private void land(WorldMapModel model) {
        WorldMapDriver paused = new WorldMapDriver(model, view(), WorldMapTest::worded, new WorldMapDriver.Colours(
            0, 0, 0, 0, 0, 0, 0, 0, 0), TextStyle.DEFAULT, TextStyle.DEFAULT, false, new WorldMapDriver.Shown() {
                @Override public void minute(String picture) { }
                @Override public void figures(WorldMapFigures rolled) { }
                @Override public void flying(int marks) { }
                @Override public void fits(float heightPx) { }
                @Override public void pointing(boolean pressable) { }
            });
        paused.pause(true);
    }

    private static LiveSource told(String source, long bytes, LiveHit hit) {
        List<Long> classes = new ArrayList<>();
        for (StatusClass statusClass : StatusClass.values()) {
            classes.add(statusClass == StatusClass.CLIENT_ERROR ? 1L : 0L);
        }
        return new LiveSource(source, 1, bytes, classes, List.of(hit), List.of(), 0,
            hit.facts().equals(HitFacts.NONE) ? List.of() : List.of(new LiveTally(hit.facts(), 1)));
    }

    @Test
    void underReducedMotionNothingFliesAndThePictureStands() {
        this.surface.setReducedMotion(true);
        this.driver.offer("a", frame(SECOND, 4, List.of(hit(SECOND, 100, "/.env", ATTACK)),
            new LiveTally(BELGIUM, 3), new LiveTally(ATTACK, 1)));
        this.draw(1_000);
        this.draw(1_100);
        int drawn = this.driver.frames();
        assertEquals(0, this.last(), "step 1: nothing flies");
        assertEquals(1, this.summary().minuteAttacks(), "step 1: the attack is counted all the same");

        // 2. It stands until five seconds have passed, then is drawn again.
        this.draw(3_000);
        assertEquals(drawn, this.driver.frames(), "step 2: the picture stands");
        this.draw(6_200);
        assertEquals(drawn + 1, this.driver.frames(), "step 2: drawn again after five seconds");
    }

    /** @return a copy by its key, a run of sentences by each one's */
    private static String worded(Microcopy copy) {
        return copy.isComposed() ? copy.parts().stream().map(WorldMapTest::worded).collect(Collectors.joining())
            : "w" + copy.key();
    }

    private void draw(double ms) {
        this.surface.setFrameMs(ms);
        this.driver.frame(this.surface);
    }

    private int last() {
        return this.flown.getLast();
    }

    private WorldMapSummary summary() {
        return this.model.summary();
    }

    private static WorldMapView view() {
        WorldMapView.Today none = new WorldMapView.Today(400L, 0L, null, null, null);
        return new WorldMapView("every", false, List.of(
                new WorldMapView.Opening(new WorldMapView.Server("a", "Alpha", "BE", "live", 60L, null, none, null),
                    List.of("US"), List.of(new WorldMapView.Before(SECOND - 120, "BE", 5, 0, 1)), List.of(), null),
                new WorldMapView.Opening(new WorldMapView.Server("b", "Beta", null, "live", 12L, null,
                    new WorldMapView.Today(600L, null, null, null, null), null), List.of("US"), List.of(), List.of(),
                    null)),
            true, List.of(new WorldMapView.Place("BE", 50.8f, 4.4f, "Belgium"),
                new WorldMapView.Place("US", 38f, -97f, "United States"),
                new WorldMapView.Place("??", -38f, -128f, "Unknown country")), null, null,
            thirds());
    }

    /** @return a world whose left third is Belgium and its right third the United States, sea between them */
    private static String thirds() {
        byte[] runs = new byte[WorldGrid.ROWS * 6];
        for (int i = 0; i < runs.length; i += 6) {
            System.arraycopy(new byte[] {1, 120, 0, 120, 2, 120}, 0, runs, i, 6);
        }
        return Base64.getEncoder().encodeToString(runs);
    }

    private static LiveHit hit(long second, long offset, String path, HitFacts facts) {
        return new LiveHit(second * 1_000 + offset, "GET", path, 404, 10, "curl", 7, "203.0.113.7", facts);
    }

    private static LiveHits frame(long second, long requests, List<LiveHit> hits, LiveTally... tallies) {
        List<Long> classes = new ArrayList<>();
        for (StatusClass statusClass : StatusClass.values()) {
            classes.add(statusClass == StatusClass.SUCCESS ? requests : 0L);
        }
        return new LiveHits(second, List.of(new LiveSource("1", requests, 0, classes, hits, List.of(), 0,
            List.of(tallies))));
    }
}
