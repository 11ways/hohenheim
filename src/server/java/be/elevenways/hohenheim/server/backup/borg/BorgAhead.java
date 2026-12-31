package be.elevenways.hohenheim.server.backup.borg;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Makes Hohenheim's Borg ready on the servers that take backups of computers before a computer asks for it: when that
 * is switched on, and after an update, whose Borg may be another. A first connection waited 43 seconds for it
 * (Daystrom 2026-12-31).
 *
 * AIDEV-NOTE: no run of an operation as a storage's Test starts (cms BorgPreparation): the system's own run on a server
 * is listed to nobody. How it stands is said on the server's card instead ({@link #words}), and a connection that comes
 * meanwhile waits for this same build (BorgImage's lock).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class BorgAhead {

    /** How long one that failed is left before it is tried again by itself. */
    private static final Duration AGAIN = Duration.ofHours(6);

    /** What was last tried in this process, by server; one that succeeded leaves none. */
    private static final Map<Integer, Try> TRIES = new ConcurrentHashMap<>();

    /** @param failure why it failed, null while it runs */
    private record Try(@NonNull String image, @NonNull Instant at, @Nullable String failure) {
    }

    private BorgAhead() {
    }

    /** Makes it ready on every server that takes backups of computers, in the background: at a boot, then every sweep. */
    public static void everywhere() {
        for (Row server : Models.get(HostModel.class).find().where(HostModel.TAKES_BACKUPS.eq(true)).all()) {
            Try last = TRIES.get((Integer) server.get(HostModel.ID));
            if (last == null || !last.image().equals(BorgImage.reference())
                    || last.at().isBefore(Now.instant().minus(AGAIN))) {
                on(server);
            }
        }
    }

    /** Makes it ready on this server now, in the background; nothing where it is, or while its Docker does not answer. */
    public static void on(@NonNull Row server) {
        int serverId = server.get(HostModel.ID);
        String serverName = String.valueOf((Object) server.get(HostModel.NAME));
        HandlerSupport.inBackgroundLogged("BORG: ready for computers on " + serverName, () ->
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.COMPUTER_BACKUPS, () -> {
                try {
                    if (BorgImage.present(serverName)) {
                        TRIES.remove(serverId);
                        return;
                    }
                } catch (IOException silent) {
                    // Whether it is there is not known: the next sweep asks again.
                    return;
                }
                Try running = new Try(BorgImage.reference(), Now.instant(), null);
                TRIES.put(serverId, running);
                try {
                    BorgImage.prepare(serverName);
                    TRIES.remove(serverId, running);
                } catch (IOException | RuntimeException failed) {
                    Blast.log("BORG: could not be made ready on", serverName, "-", failed.getMessage());
                    TRIES.replace(serverId, running, new Try(running.image(), running.at(),
                        String.valueOf(failed.getMessage())));
                }
            }));
    }

    /** @return that it is being made ready on the server, or why it could not be; null when there is nothing to say */
    public static @Nullable Microcopy words(@NonNull Row server) {
        Try last = TRIES.get((Integer) server.get(HostModel.ID));
        return last == null ? null : last.failure() == null
            ? HohenheimMicrocopy.COMPUTER_BACKUPS.of("server_preparing").withArg("minutes", BorgImage.minutes())
            : HohenheimMicrocopy.COMPUTER_BACKUPS.of("server_not_prepared").withArg("reason", last.failure());
    }
}
