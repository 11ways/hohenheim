package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.traffic.HohenheimTraffic;
import be.elevenways.hohenheim.server.traffic.MapOpenings;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.hohenheim.traffic.ActivityAsk;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.server.http.EventStreamResult;
import be.elevenways.zenit.server.stream.StreamEvent;
import be.elevenways.zenit.traffic.common.LiveHits;
import be.elevenways.zenit.traffic.server.TrafficLive;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * What this server tells its master of its traffic while somebody looks at the master's world map: what its plate
 * starts from, then a second at a time over one answer that stays open.
 *
 * AIDEV-NOTE: the count is made here, a number a country a second ({@link TrafficWire#second}), so ten times the traffic
 * is hardly more to send. Nothing is counted for it while no answer is open: the master ends it when its last viewer
 * left, which the next second finds. A master that stops reading loses seconds, never this server's memory.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class ToldTraffic {

    /** Seconds that may wait for a slow master. */
    private static final int WAITING = 5;

    /** After how many seconds an open answer looks again whether the link still stands. */
    private static final int LOOK_AGAIN = 15;

    /** The event a second is told as; anything else on the answer is a sign of life. */
    static final String SECOND = "second";

    private ToldTraffic() {
    }

    /** @return what this server's plate starts from now */
    static @NonNull Map<String, Object> opening() {
        return ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.LINKED_TRAFFIC, () -> TrafficWire.opening(
            MapOpenings.here(MapOpenings.key(), LinkedServers.ownName(), ActivityAsk.every(), true, null), Now.instant()));
    }

    /** @return the answer that tells each second of this server's traffic for as long as the master listens */
    static @NonNull EventStreamResult watch(@NonNull UUID master) {
        return EventStreamResult.of(stream -> {
            // A store opens at its first hit or read, and its clock is what makes the seconds.
            HohenheimTraffic.store(HohenheimTraffic.Counted.WEB);
            BlockingQueue<LiveHits> seconds = new ArrayBlockingQueue<>(WAITING);
            try (TrafficLive.Hearing hearing = HohenheimTraffic.live().hear(seconds::offer)) {
                int told = 0;
                while (stream.isOpen()) {
                    LiveHits second = seconds.poll(5, TimeUnit.SECONDS);
                    String said = second == null ? "{}" : Json.stringify(TrafficWire.second(second));
                    if (!stream.send(StreamEvent.of(second == null ? "still" : SECOND, said))
                            || ++told % LOOK_AGAIN == 0 && !stillMaster(master)) {
                        return;
                    }
                }
            }
        }).writeBound(Duration.ofSeconds(10));
    }

    private static boolean stillMaster(@NonNull UUID master) {
        Row now = LinkedServers.master();
        return now != null && master.equals(now.get(LinkedServerModel.ID));
    }
}
