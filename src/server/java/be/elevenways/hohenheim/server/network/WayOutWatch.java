package be.elevenways.hohenheim.server.network;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.network.NetworkWayOut;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.QueryBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.IntPredicate;

/**
 * Whether anything leaves a network through its way out through an app, established on the isolation sweep's cadence,
 * and what Hohenheim does when nothing does: it says so on the reads, restarts the app once, and tells the owner.
 *
 * AIDEV-NOTE: the probe walks the members' own path for names, not the inside of the app: a question to the network's
 * resolvers sent from the bridge's own address to port 53, which the way out's route table sends through the gateway
 * app exactly as the network's name forwarder asks for every member (OwnNetworkState.dnsmasqLines and routeScript). So
 * it needs no program of the app's image, no entry into its namespace and no new helper arm, and a tunnel that died
 * while its container and its own healthcheck stay up (NW1 on 2026-12-18) is found. A resolver inside the network's own
 * block is reached without the way out and is never asked; a network naming only such resolvers cannot be probed.
 *
 * AIDEV-NOTE: three states, never inferred. UNKNOWN (the app does not run, the machine cannot be asked, the probe could
 * not be sent) changes nothing stored, restarts nothing and tells nothing. Telling is at most once per outage: the
 * told_at compare-and-set commits before the alert is queued, as SiteOutages does.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class WayOutWatch {

    /** What one probe of a way out established. */
    public enum Probe {
        /** A resolver answered through the way out. */
        ANSWERED,
        /** Every resolver asked was asked and none answered. */
        SILENT,
        /** The probe could not be made. */
        UNKNOWN
    }

    /**
     * One network's watch in one sweep.
     *
     * @param passesNothing whether Hohenheim holds, after this probe, that nothing leaves through its way out
     * @param restarted     whether this sweep restarted the way out's app
     * @param told          whether this sweep told the owner that nothing leaves
     * @param back          whether this sweep told the owner that something leaves again
     */
    public record Watched(@NonNull String network, @NonNull Probe probe, boolean passesNothing, boolean restarted,
                          boolean told, boolean back) {
    }

    /** Probes in a row without an answer before Hohenheim holds that nothing leaves: two sweeps, five minutes apart. */
    public static final int SILENT_AFTER = 2;

    /** The least time between two restarts Hohenheim makes of one way out. */
    public static final Duration RESTART_EVERY = Duration.ofHours(1);

    /** How long one resolver is waited for, in seconds. */
    public static final int ANSWER_SECONDS = 3;

    /** dig's exit status when no server replied. */
    private static final int NO_REPLY = 9;

    /** The probe's own exit status when the bridge does not hold its address, so nothing was asked. */
    private static final int NOT_PROBED = 3;

    private WayOutWatch() {
    }

    /**
     * Probes the way out of every network leaving through an app and acts on what it established.
     *
     * @param restart the restart of one app by its id, the one a person's restart runs; false when it ran nothing
     * @return each network's watch; one network's failure is logged and never ends the sweep
     */
    public static @NonNull List<Watched> sweep(@NonNull IntPredicate restart) {
        List<Watched> watched = new ArrayList<>();
        Set<Integer> restartedNow = new HashSet<>();
        for (Row network : Models.get(NetworkModel.class).find().where(NetworkModel.GATEWAY_INSTANCE_ID.isNotNull())
                .all()) {
            if (NetworkModel.wayOutOf(network) != NetworkWayOut.APP) {
                continue;
            }
            try {
                watched.add(watch(network, restart, restartedNow));
            } catch (RuntimeException failed) {
                Blast.log("WAY OUT: the watch of network", network.get(NetworkModel.NAME), "failed -",
                    failed.getMessage());
            }
        }
        return List.copyOf(watched);
    }

    /**
     * @return since when nothing has left through the network's way out while its app ran, as last established; null
     *         while Hohenheim does not hold that
     */
    public static @Nullable Instant passesNothingSince(@NonNull Row network) {
        Integer unanswered = network.get(NetworkModel.WAY_OUT_UNANSWERED);
        return unanswered != null && unanswered >= SILENT_AFTER ? network.get(NetworkModel.WAY_OUT_UNANSWERED_SINCE)
            : null;
    }

    /**
     * @return the network read's words that nothing has left through its way out since then, saying the restart
     *         Hohenheim made of it since
     */
    public static @NonNull Microcopy networkWords(@NonNull Row network, @NonNull String app, @NonNull Instant since) {
        Instant restarted = network.get(NetworkModel.WAY_OUT_RESTARTED_AT);
        Microcopy words = HohenheimMicrocopy.OWN_NETWORK.of(restarted != null && !restarted.isBefore(since)
            ? "net_gateway_passes_nothing_restarted" : "net_gateway_passes_nothing")
            .withArg("app", app).withArg("since", since);
        return restarted != null ? words.withArg("restarted", restarted) : words;
    }

    /**
     * @return the probe asking each resolver outside the block in turn from the bridge's own address, ending 0 at the
     *         first answer, 9 when every one was asked and none replied, and otherwise the status of a probe that could
     *         not be made; null when no resolver lies outside the block
     */
    static @Nullable String probeScript(@NonNull OwnNetworkState state) {
        StringBuilder resolvers = new StringBuilder();
        for (String resolver : state.resolvers()) {
            byte[] address = IpRanges.parseLiteral(resolver);
            if (address == null || address.length != 4 || state.block().matches(address)) {
                continue;
            }
            resolvers.append(' ').append(IpRanges.format(address));
        }
        if (resolvers.isEmpty()) {
            return null;
        }
        // A bridge that does not hold its address is no probe: dig would wait for nothing and say no reply.
        return "ip -4 -o addr show dev " + state.bridge() + " 2>/dev/null | grep -qF ' inet " + state.gateway()
            + "/' || exit " + NOT_PROBED + "; r=" + NO_REPLY + "; for s in" + resolvers + "; do dig -b "
            + state.gateway() + " @\"$s\" . NS +time="
            + ANSWER_SECONDS + " +tries=1 >/dev/null 2>&1; c=$?; [ \"$c\" -eq 0 ] && exit 0; [ \"$c\" -eq "
            + NO_REPLY + " ] || r=$c; done; exit $r";
    }

    /** @return what a probe script's exit status established */
    static @NonNull Probe probeOf(int exitCode) {
        return exitCode == 0 ? Probe.ANSWERED : exitCode == NO_REPLY ? Probe.SILENT : Probe.UNKNOWN;
    }

    /** @return how long a probe of the network may take, every resolver waited for in turn */
    static long probeSeconds(@NonNull OwnNetworkState state) {
        return (long) state.resolvers().size() * (ANSWER_SECONDS + 1) + 5;
    }

    private static @NonNull Watched watch(@NonNull Row network, @NonNull IntPredicate restart,
                                         @NonNull Set<Integer> restartedNow) {
        OwnNetworkState state = OwnNetworks.stateOf(network);
        OwnNetworkState.Member gateway = state.gatewayMember();
        Row app = gateway == null ? null : Models.get(InstanceModel.class).findById(gateway.instanceId());
        Row server = Models.get(HostModel.class).findById(network.get(NetworkModel.SERVER_ID));
        Probe probe = app == null || server == null
            || !InstanceModel.STATUS_RUNNING.equals(app.get(InstanceModel.STATUS)) ? Probe.UNKNOWN
            : OwnNetworks.probeWayOut(state, OwnNetworkMachine.of(server));
        return switch (probe) {
            case UNKNOWN -> new Watched(state.name(), probe, passesNothingSince(network) != null, false, false, false);
            case ANSWERED -> answered(network, state, app);
            case SILENT -> silent(network, state, app, restart, restartedNow);
        };
    }

    /** A way out that let a question out: what was held of it goes, and an owner who was told hears it is back. */
    private static @NonNull Watched answered(@NonNull Row network, @NonNull OwnNetworkState state, @NonNull Row app) {
        Instant since = network.get(NetworkModel.WAY_OUT_UNANSWERED_SINCE);
        boolean back = network.get(NetworkModel.WAY_OUT_TOLD_AT) != null
            && one(network).and(NetworkModel.WAY_OUT_TOLD_AT.isNotNull()).assign(NetworkModel.WAY_OUT_TOLD_AT, null)
                .updateAll() == 1;
        if (since == null && network.get(NetworkModel.WAY_OUT_UNANSWERED) == null) {
            return new Watched(state.name(), Probe.ANSWERED, false, false, false, back);
        }
        one(network).assign(NetworkModel.WAY_OUT_UNANSWERED, null).assign(NetworkModel.WAY_OUT_UNANSWERED_SINCE, null)
            .updateAll();
        Instant restarted = network.get(NetworkModel.WAY_OUT_RESTARTED_AT);
        if (restarted != null && since != null && !restarted.isBefore(since)) {
            Blast.log("WAY OUT: something leaves network", state.name(), "again after Hohenheim restarted",
                InstanceModel.nameOf(app), "at", restarted);
        }
        if (back) {
            Alerts.trySend(NotificationEvents.WAY_OUT_SILENT, Alerts.about(NetworkModel.MODEL_ID, state.networkId()),
                HohenheimMicrocopy.ALERT.of("way_out_back_subject").withArg("network", state.name())
                    .withArg("app", InstanceModel.nameOf(app)),
                HohenheimMicrocopy.ALERT.of("way_out_back_body").withArg("duration",
                    Duration.between(since == null ? Now.instant() : since, Now.instant())));
        }
        return new Watched(state.name(), Probe.ANSWERED, false, false, false, back);
    }

    /**
     * A way out no resolver answered through: counted, and once Hohenheim holds that nothing leaves, restarted once
     * where its network allows and no restart was made within the hour, else its owner told once. A restart that ran
     * nothing (the app's move holds it) is made again at the next sweep; one that failed tells the owner at once.
     *
     * @param restartedNow the apps this sweep restarted already: an app that is the way out of two networks once
     */
    private static @NonNull Watched silent(@NonNull Row network, @NonNull OwnNetworkState state, @NonNull Row app,
                                           @NonNull IntPredicate restart, @NonNull Set<Integer> restartedNow) {
        Instant now = Now.instant();
        Integer before = network.get(NetworkModel.WAY_OUT_UNANSWERED);
        int unanswered = (before == null ? 0 : before) + 1;
        Instant stored = network.get(NetworkModel.WAY_OUT_UNANSWERED_SINCE);
        Instant since = stored == null ? now : stored;
        one(network).assign(NetworkModel.WAY_OUT_UNANSWERED, unanswered)
            .assign(NetworkModel.WAY_OUT_UNANSWERED_SINCE, since).updateAll();
        if (unanswered < SILENT_AFTER) {
            return new Watched(state.name(), Probe.SILENT, false, false, false, false);
        }
        int appId = app.get(InstanceModel.ID);
        Instant restarted = network.get(NetworkModel.WAY_OUT_RESTARTED_AT);
        boolean restarts = !Boolean.FALSE.equals(network.get(NetworkModel.WAY_OUT_RESTARTS));
        String failure = null;
        if (restarts && (restarted == null || !restarted.plus(RESTART_EVERY).isAfter(now))) {
            try {
                if (!restartedNow.contains(appId) && !restart.test(appId)) {
                    return new Watched(state.name(), Probe.SILENT, true, false, false, false);
                }
                restartedNow.add(appId);
                one(network).assign(NetworkModel.WAY_OUT_RESTARTED_AT, now).updateAll();
                Blast.log("WAY OUT: nothing left network", state.name(), "through", InstanceModel.nameOf(app),
                    "since", since, "- restarted it");
                return new Watched(state.name(), Probe.SILENT, true, true, false, false);
            } catch (RuntimeException refused) {
                failure = refused.getMessage();
                Blast.log("WAY OUT: could not restart", InstanceModel.nameOf(app), "-", failure);
            }
        }
        boolean told = one(network).and(NetworkModel.WAY_OUT_TOLD_AT.isNull())
            .assign(NetworkModel.WAY_OUT_TOLD_AT, now).updateAll() == 1;
        if (told) {
            String name = InstanceModel.nameOf(app);
            Microcopy body = HohenheimMicrocopy.ALERT.of(!restarts ? "way_out_silent_body_kept"
                    : failure != null ? "way_out_silent_body_unrestarted" : "way_out_silent_body_restarted")
                .withArg("network", state.name()).withArg("app", name).withArg("since", since);
            if (restarts && failure == null && restarted != null) {
                body = body.withArg("restarted", restarted);
            }
            Alerts.trySend(NotificationEvents.WAY_OUT_SILENT, Alerts.about(NetworkModel.MODEL_ID, state.networkId()),
                HohenheimMicrocopy.ALERT.of("way_out_silent_subject").withArg("network", state.name())
                    .withArg("app", name), body);
        }
        return new Watched(state.name(), Probe.SILENT, true, false, told, false);
    }

    /** @return an update of this network's row alone, past its save hooks: what the watch holds is no change of it */
    private static @NonNull QueryBuilder<Row> one(@NonNull Row network) {
        return Models.get(NetworkModel.class).find().where(NetworkModel.ID.eq(network.get(NetworkModel.ID)));
    }
}
