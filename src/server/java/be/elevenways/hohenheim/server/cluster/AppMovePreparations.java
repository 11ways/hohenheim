package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.server.database.CarriedDatabases;
import be.elevenways.hohenheim.server.instance.HostPreparation;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.security.CallerChannel;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * What the server an app moves to makes ready while the app still runs where it is: what its workload and its
 * dedicated databases are made from here and this server does not hold yet, built or pulled ({@link HostPreparation}),
 * ordered by the move's receive check and followed by the source's next checks.
 *
 * AIDEV-NOTE: a build takes minutes, so no check waits for it. The first check that finds something missing orders it
 * on this server's own pool and answers "preparing" in its words; every later check of the same move answers how it
 * stands, and the first one after it ended either goes on to the ticket (made) or refuses in its words (failed):
 * either way before anything stopped where the app runs. Kept in this process alone, as the tickets are, for at most
 * {@link AppMoveReceiver#LIFE}: a restarted server forgets it, and the source's next check orders it again.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class AppMovePreparations {

    /** One build or pull at a time per move; a stopping server ends them (a build is killed, never left running). */
    private static final JobRunnerGroup.Member PREPARES =
        RuntimeJobs.GROUP.member("hh-app-move-prepare", JobRunnerGroup.StopMode.CANCEL);

    private static final Map<String, Preparing> PREPARING = new ConcurrentHashMap<>();

    private AppMovePreparations() {
    }

    /** One move's preparation here: what it makes, which one it makes now, and how it ended. */
    private static final class Preparing {

        final int serverId;
        final List<HostPreparation> items;
        final Instant until;
        volatile int at;
        volatile boolean ended;
        volatile @Nullable String refusal;

        private Preparing(int serverId, List<HostPreparation> items, Instant until) {
            this.serverId = serverId;
            this.items = items;
            this.until = until;
        }
    }

    /**
     * How a move's preparation here stands, as its receive check answers it.
     *
     * @param preparing the words of what is being made now, null when nothing is
     * @param refusal   the words it failed in, null when it did not
     * @param prepared  the words of what was made for this move, once it is ready
     */
    record Standing(@Nullable String preparing, @Nullable String refusal, @NonNull List<String> prepared) {

        /** @return whether the move may be ticketed now */
        boolean ready() {
            return this.preparing == null && this.refusal == null;
        }
    }

    /**
     * Says how the preparation of the move of the app {@code code} from {@code source} stands here, ordering it when
     * something it needs is missing on the host it lands on.
     *
     * @param serverId the host it lands on; a preparation for another host is forgotten
     * @param missing  what that host does not hold yet, asked only when no preparation of the move runs
     * @param person   who the preparation runs as
     */
    static @NonNull Standing stand(@NonNull String code, @NonNull String source, int serverId,
                                   @NonNull Supplier<List<HostPreparation>> missing, @NonNull AccessContext person) {
        prune();
        String key = code + "\n" + source;
        Preparing held = PREPARING.get(key);
        if (held != null && held.serverId == serverId) {
            if (!held.ended) {
                return preparing(held);
            }
            PREPARING.remove(key, held);
            if (held.refusal != null) {
                return new Standing(null, held.refusal, List.of());
            }
            List<String> prepared = new ArrayList<>();
            for (HostPreparation item : held.items) {
                prepared.add(StoredRefusalWords.line(item.done()));
            }
            return new Standing(null, null, prepared);
        }
        List<HostPreparation> items = List.copyOf(missing.get());
        if (items.isEmpty()) {
            if (held != null) {
                PREPARING.remove(key, held);
            }
            return new Standing(null, null, List.of());
        }
        Preparing started = new Preparing(serverId, items, Now.instant().plus(AppMoveReceiver.LIFE));
        Preparing raced = held == null ? PREPARING.putIfAbsent(key, started)
            : PREPARING.replace(key, held, started) ? null : PREPARING.get(key);
        if (raced != null) {
            return preparing(raced);
        }
        AccessContext detached = person.detach();
        PREPARES.get().runAsync(() -> ExecutionIdentity.supply(ExecutionIdentity.caller(detached,
            CallerChannel.of(detached)), () -> {
                make(started);
                return null;
            }));
        return preparing(started);
    }

    /**
     * @return what the host {@code serverId} does not hold yet that an arriving app and its dedicated databases are
     *         made from there: the kind's own answer for the app (its runtime image built, its image pulled), then each
     *         dedicated engine's image pulled, as their first deploys there would
     * @param runtimeImage the runtime image the app runs inside, as the source names it; null for none
     */
    static @NonNull List<HostPreparation> missingOn(@NonNull String kind, int serverId,
                                                    @NonNull Map<String, Object> settings,
                                                    @Nullable Map<String, Object> runtimeImage,
                                                    @NonNull List<Map<String, Object>> databases) {
        String host = HostModel.nameOf(serverId);
        Row image = runtimeImage == null ? null
            : Models.get(RuntimeImageModel.class).findByName(String.valueOf(runtimeImage.get("name")));
        List<HostPreparation> missing = new ArrayList<>();
        HostPreparation own = Objects.requireNonNull(InstanceKinds.getHandler(kind), "a kind this server runs")
            .missingImageOn(host, settings, image);
        if (own != null) {
            missing.add(own);
        }
        for (String engine : new LinkedHashSet<>(CarriedDatabases.dedicatedImages(databases))) {
            HostPreparation pulled = HostPreparation.dockerImage(host, engine);
            if (pulled != null) {
                missing.add(pulled);
            }
        }
        return missing;
    }

    /** Makes each thing in turn, the first failure ending it in words naming this server and why. */
    private static void make(@NonNull Preparing preparing) {
        try {
            for (int at = 0; at < preparing.items.size(); at++) {
                preparing.at = at;
                preparing.items.get(at).make();
            }
        } catch (RuntimeException failed) {
            Microcopy reason = StoredRefusalWords.wordsOf(failed);
            Blast.log("MOVE: getting ready for an arriving app failed -", HohenheimViolations.reasonOf(failed));
            Microcopy words = HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_prepare_failed")
                .withArg("server", LinkedServers.ownName());
            preparing.refusal = StoredRefusalWords.line(reason != null ? words.withArg("reason", reason)
                : words.withArg("reason", HohenheimViolations.reasonOf(failed)));
        } finally {
            preparing.ended = true;
        }
    }

    private static @NonNull Standing preparing(@NonNull Preparing preparing) {
        HostPreparation now = preparing.items.get(Math.min(preparing.at, preparing.items.size() - 1));
        return new Standing(StoredRefusalWords.line(now.doing()), null, List.of());
    }

    /** Forgets the preparations past their life; one still running ends on its own and is forgotten then. */
    private static void prune() {
        Instant now = Now.instant();
        PREPARING.values().removeIf(preparing -> preparing.ended && now.isAfter(preparing.until));
    }

    /** Forgets every preparation, for tests. */
    static void forgetAll() {
        PREPARING.clear();
    }
}
