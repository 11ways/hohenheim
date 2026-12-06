package be.elevenways.hohenheim.server.task;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.host.HostDevices;
import be.elevenways.hohenheim.server.host.HostDisk;
import be.elevenways.hohenheim.server.host.HostStorage;
import be.elevenways.hohenheim.server.host.HostProbe;
import be.elevenways.hohenheim.server.host.ServerScreens;
import be.elevenways.hohenheim.server.incus.ControllerPresence;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusClients;
import be.elevenways.hohenheim.server.incus.IncusReaper;
import be.elevenways.hohenheim.server.runtime.IncusReleasingClaims;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The sweep that keeps a shared Incus daemon from accumulating one isolation ACL and one
 * bridge per controller that ever touched it: it REFRESHES this controller's presence
 * stamp, classifies every per-controller shared object on the host, REPORTS the whole
 * classification, and removes only the departed ones.
 *
 * AIDEV-NOTE: the stamp is written before anything is removed, and that order is the point.
 * This sweep is the only thing that keeps a quiet controller's own objects alive in every
 * peer's eyes, so a run that reaped before it stamped could let our own liveness lapse while
 * we reasoned about someone else's. It is written only where we still hold a shared object:
 * the marker protects those objects and nothing else (IncusReaper.releaseOwn hands all three
 * back when our last instance leaves a daemon).
 *
 * AIDEV-NOTE: this sweeps EVERY inventoried Incus host, not only hosts carrying running
 * instances (which is what {@link VerifyIncusIsolation} does, correctly, for its own
 * question). An idle controller whose ACL is still on a daemon is exactly the controller
 * whose stamp must not lapse there.
 *
 * The operator's preview: every candidate is logged with its verdict and the reason, on
 * every run, and the default grace is a week -- so an object is named in ~168 reports
 * before it is ever eligible. Removals are recorded on the HOST record's activity log.
 */
public class ReapIncusControllers extends ScheduledTask {

    /** One host's outcome; every list names objects, never a bare count. */
    public record HostOutcome(@NonNull String server, boolean reachable,
                              @NonNull List<IncusReaper.Candidate> plan,
                              @NonNull List<String> removed, @NonNull List<String> refused,
                              @NonNull List<String> errors) {
    }

    /** The task's catalog id: the Incus servers' heartbeat ({@link ServerHeartbeats}). */
    public static final Identifier ID = HohenheimIds.id("reap_incus_controllers");

    @Override
    public @NonNull Identifier id() {
        return ID;
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull ReapIncusControllers newTask() {
        return new ReapIncusControllers();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        // Every 15 minutes: the cadence is what keeps our own stamp inside
        // ControllerPresence.REFRESH_AFTER (30 minutes) with a missed run to spare. A controller that was down
        // re-announces itself before it is judged, not on the hour: its first run after a start is asked by the boot
        // once its recovery settled (ServerMain's "first heartbeat" step), never as a boot fire, which ran before that
        // recovery: this sweep is the Incus servers' heartbeat, and a heartbeat settles their disk pools (S2).
        return HohenheimRoles.schedulesWhen(
            List.of(ScheduleDeclaration.fallback("*/15 * * * *")),
            HohenheimRoles.Role.INSTANCES);
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public void executor(TaskContext ctx) {
        for (HostOutcome outcome : sweep()) {
            if (!outcome.reachable()) {
                Blast.log("INCUS REAP:", outcome.server(), "unreachable -", outcome.errors());
                continue;
            }
            Blast.log("INCUS REAP:", outcome.server(), "-", IncusReaper.tally(outcome.plan()));
            for (IncusReaper.Candidate candidate : outcome.plan()) {
                if (candidate.verdict() != IncusReaper.Verdict.OURS) {
                    Blast.log("INCUS REAP:", outcome.server(), candidate.verdict(),
                        candidate.kind(), candidate.name(), "-", candidate.reason());
                }
            }
            if (!outcome.removed().isEmpty() || !outcome.refused().isEmpty()) {
                Blast.log("INCUS REAP:", outcome.server(), "removed", outcome.removed(),
                    ", refused", outcome.refused());
            }
        }
    }

    /** Sweep every inventoried Incus host; the executor only reports. */
    public static @NonNull List<HostOutcome> sweep() {
        List<HostOutcome> outcomes = new ArrayList<>();
        for (Row server : Models.get(HostModel.class).find().all()) {
            if (HostModel.isIncus(server)) {
                outcomes.add(sweepHost(server));
            }
        }
        return List.copyOf(outcomes);
    }

    /** Stamp, classify and (when allowed) reap one host. */
    public static @NonNull HostOutcome sweepHost(@NonNull Row server) {
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        IncusClient incus;
        try {
            incus = IncusClients.forHost(server);
        } catch (RuntimeException unreachable) {
            return unreachable(name, "could not address the daemon", unreachable);
        }
        return sweepHost(server, incus);
    }

    /** {@link #sweepHost(Row)} through a client already addressing the host's daemon. */
    public static @NonNull HostOutcome sweepHost(@NonNull Row server, @NonNull IncusClient incus) {
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        List<IncusReaper.Candidate> plan;
        try {
            plan = IncusReaper.plan(incus.networkAcls(), incus.networks(),
                ControllerIdentity.token(), Now.instant(), graceDuration());
        } catch (Exception unlistable) {
            return unreachable(name, "could not list shared objects", unlistable);
        }
        // AIDEV-NOTE: the stamp is written only where this controller still holds a shared object, and BEFORE any
        // removal. It exists to keep those objects ours in every peer's eyes; a daemon where we hold nothing has
        // nothing for it to protect, and stamping it anyway put the marker back every 15 minutes after the last
        // destroy there had handed it back (IncusReaper.releaseOwn). A deploy stamps on its own as it mints the ACL.
        if (IncusReaper.holdsOwnObjects(plan)) {
            try {
                ControllerPresence.stamp(incus);
            } catch (Exception unstamped) {
                // A host we cannot stamp is a host we may not judge: our own liveness there is
                // now as unprovable as anyone else's, and reaping on that footing would be
                // reaping on evidence we just failed to produce ourselves.
                return unreachable(name, "presence stamp failed", unstamped);
            }
        }
        // A successful listing IS a daemon contact, so this sweep doubles as
        // the Incus host heartbeat -- the Docker tier's reconcile has done exactly this
        // for Docker hosts all along, and an Incus host had no positive signal at all.
        // Recorded only after the daemon actually ANSWERED (objects listed, stamp written
        // where one is due), never off a client object that merely constructed.
        // AIDEV-NOTE: the heartbeat carries the host's memory reading, as the Docker reconcile's does. Without it an
        // Incus host was measured only by a full preflight, so a host this sweep reached every 15 minutes still aged
        // past the freshness bound and silently stopped taking new apps (nightstrom on daystrom, 2026-10-12).
        HostProbe.recordSuccess(name, memoryReadingOf(name, incus), HostDisk.measure(name), null,
            HostStorage.read(name));
        // Its devices with the same contact, as its drives are (HostDevices).
        HostDevices.observe(server, incus);
        // And what its own screen shows, through its helper (ServerScreens).
        ServerScreens.observe(server);
        // The releasing port claims of its apps, observed as the Docker reconcile observes a Docker server's; a host
        // row not stored yet holds no claim.
        Integer serverId = server.get(HostModel.ID);
        if (serverId != null) {
            IncusReleasingClaims.sweep(serverId, incus);
        }

        if (!reapingEnabled()) {
            return new HostOutcome(name, true, plan, List.of(), List.of(), List.of());
        }
        IncusReaper.Reaped reaped = IncusReaper.reap(incus, plan, false);
        recordReaped(server, reaped);
        return new HostOutcome(name, true, plan, reaped.removed(), reaped.refused(), List.of());
    }

    /** One event per host and act naming every object the reap removed; a reap that removed nothing records none. */
    private static void recordReaped(@NonNull Row server, IncusReaper.@NonNull Reaped reaped) {
        if (!reaped.removed().isEmpty()) {
            History.event(Models.get(HostModel.class), server.get(HostModel.ID),
                Change.fact(HohenheimActivityAction.REAPED_CONTROLLER_OBJECTS,
                    Map.of(HohenheimActivityAction.OBJECTS_KEY, List.copyOf(reaped.removed()))));
        }
    }

    /**
     * The daemon's resource totals as the heartbeat records them.
     *
     * @return the totals, or null when the daemon would not tell: the reading then ages, visibly, on the host page
     */
    private static @Nullable Map<String, Object> memoryReadingOf(@NonNull String name, @NonNull IncusClient incus) {
        try {
            return incus.resourceTotals().asInfo();
        } catch (IOException | RuntimeException unreadable) {
            Blast.log("INCUS REAP:", name, "resources unreadable, memory reading not refreshed -",
                unreadable.getMessage());
            return null;
        }
    }

    /**
     * The OPERATOR's reap of one named host: the same classification, but unstamped
     * objects go too.
     *
     * AIDEV-NOTE: this is the only caller that passes {@code unstamped = true}, and it is
     * deliberately not reachable from any schedule. An unstamped object cannot be PROVEN
     * abandoned -- its controller may simply be running a build older than the presence
     * mechanism -- so removing it is a human judgement about one host a human named, never
     * a timer's conclusion. The removal is still re-verified at the daemon per object.
     *
     * @throws IllegalStateException naming the host when it cannot be listed, so the
     *                               operator never reads "nothing to reap" off a failure
     */
    public static IncusReaper.@NonNull Reaped reapIncludingUnstamped(@NonNull Row server) {
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        try {
            IncusClient incus = IncusClients.forHost(server);
            List<IncusReaper.Candidate> plan = IncusReaper.plan(incus.networkAcls(),
                incus.networks(), ControllerIdentity.token(), Now.instant(), operatorGrace());
            if (IncusReaper.holdsOwnObjects(plan)) {
                ControllerPresence.stamp(incus);
            }
            IncusReaper.Reaped reaped = IncusReaper.reap(incus, plan, true);
            recordReaped(server, reaped);
            return reaped;
        } catch (Exception failed) {
            throw new IllegalStateException("Could not reap controller objects on '" + name
                + "': " + failed.getMessage(), failed);
        }
    }

    /**
     * The grace an OPERATOR-driven reap judges by.
     *
     * AIDEV-NOTE: it falls back to the DEFAULT grace rather than to zero when the setting
     * disables automatic reaping. Zero would make every peer's stamp read as expired and
     * turn "also take the unstamped ones" into "take everyone's", which is not what the
     * operator asked for -- switching the sweep off is a statement about the timer, not a
     * licence to widen what a click means.
     */
    private static @NonNull Duration operatorGrace() {
        Duration configured = graceDuration();
        return configured.isZero()
            ? Duration.ofHours(HohenheimSettings.Incus.CONTROLLER_PRESENCE_GRACE_HOURS
                .getDefaultValue())
            : configured;
    }

    /**
     * The configured grace, as a duration.
     *
     * @return {@link Duration#ZERO} when the setting disables expiry, which
     *         {@link #reapingEnabled()} already refuses on -- expiry that cannot be proven
     *         is never assumed
     */
    public static @NonNull Duration graceDuration() {
        Integer hours = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Incus.CONTROLLER_PRESENCE_GRACE_HOURS);
        return hours == null || hours <= 0 ? Duration.ZERO : Duration.ofHours(hours);
    }

    /** Whether an automatic sweep may remove anything at all. */
    public static boolean reapingEnabled() {
        return HohenheimSettings.isOn(HohenheimSettings.Incus.REAP_DEPARTED_CONTROLLERS)
            && !graceDuration().isZero();
    }

    /**
     * A host this sweep could not reach: the typed verdict lands on the host record, so
     * an Incus host that stops answering is visible in the admin surface rather than only
     * in a log line.
     *
     * AIDEV-NOTE: scoped to Incus hosts by the caller ({@code HostModel.isIncus}), and
     * it must stay that way. The hourly Docker reconcile once iterated EVERY host row and
     * stamped every Incus host UNREACHABLE because its client factory refuses an Incus
     * host by construction -- a structural non-answer recorded as a probe verdict. Never
     * widen either sweep to hosts of the other runtime.
     */
    private static HostOutcome unreachable(String name, String context, Exception error) {
        HostProbe.recordFailure(name, HostProbe.classify(error));
        return new HostOutcome(name, false, List.of(), List.of(), List.of(),
            List.of(context + ": " + error.getMessage()));
    }
}
