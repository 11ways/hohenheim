package be.elevenways.hohenheim.traffic;

import be.elevenways.hohenheim.traffic.map.WorldMapDriver;
import be.elevenways.hohenheim.traffic.map.WorldMapFigures;
import be.elevenways.hohenheim.traffic.map.WorldMapModel;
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
    private WorldMapModel model;
    private WorldMapDriver driver;
    private OffscreenSurface surface;

    @BeforeEach
    void open() {
        Blast.ensureAutoLoaded();
        WorldMapView view = view();
        this.model = new WorldMapModel(view.servers());
        this.driver = new WorldMapDriver(this.model, view, WorldMapTest::worded, new WorldMapDriver.Colours(
            0xFFFFFFFF, 0x999999FF, 0x5EE7FFFF, 0xC8F65AFF, 0xFF5C6CFF, 0xFF8C9CFF, 0x070B16FF, 0x0D1424FF),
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
        WorldMapModel model = new WorldMapModel(view.servers(), view.before());
        HitFacts door = new HitFacts("US", "door");
        HitFacts banned = new HitFacts("US", "banned");

        // 1. A failed login, a stop at the door, a ban and the kernel's minute arrive as sources of their own.
        model.accept("a", new LiveHits(SECOND, List.of(
            told("ssh", 0, new LiveHit(SECOND * 1_000, "", "unknown_name", 403, 0, "", 1, "203.0.113.7", ATTACK)),
            told("door", 0, new LiveHit(SECOND * 1_000 + 1, "GET", "/x", 403, 0, "", 1, "203.0.113.8", door)),
            told("ban", 0, new LiveHit(SECOND * 1_000 + 2, "24", "Tried 3 names", 403, 0, "", 1, "203.0.113.7", banned)),
            told("kernel", 90, new LiveHit(SECOND * 1_000, "", "", 403, 90, "", 1, "", HitFacts.NONE)))));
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
    }

    private void land(WorldMapModel model) {
        WorldMapDriver paused = new WorldMapDriver(model, view(), WorldMapTest::worded, new WorldMapDriver.Colours(
            0, 0, 0, 0, 0, 0, 0, 0), TextStyle.DEFAULT, TextStyle.DEFAULT, false, new WorldMapDriver.Shown() {
                @Override public void minute(String picture) { }
                @Override public void figures(WorldMapFigures rolled) { }
                @Override public void flying(int marks) { }
                @Override public void fits(float heightPx) { }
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
        return new WorldMapView("every", List.of(new WorldMapView.Server("a", "Alpha", "BE", 60, null, none),
            new WorldMapView.Server("b", "Beta", null, 12, null, new WorldMapView.Today(600L, null, null, null, null))),
            true, List.of(new WorldMapView.Place("BE", 50.8f, 4.4f, "Belgium"),
                new WorldMapView.Place("US", 38f, -97f, "United States"),
                new WorldMapView.Place("??", -38f, -128f, "Unknown country")),
            List.of("US"), List.of(new WorldMapView.Before(SECOND - 120, "BE", 5, 1)),
            Base64.getEncoder().encodeToString(new byte[] {1, 120, 0, 120, 2, 120}));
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
