package be.elevenways.hohenheim.server.host.system;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a server's record keeps of its updates (HostModel.SYSTEM): what the Servers list, the dashboard and, over a
 * link, the master read without asking the server.
 *
 * @param system        its system in words, null when not said
 * @param counted       whether its package manager was read: false counts nothing
 * @param security      the security updates that wait
 * @param others        the other updates that wait
 * @param securitySince since when at least one security update waits, null while none does
 * @param restart       whether it needs a restart, never claimed while one of the last two is so
 * @param kernel        the newer kernel that waits for that restart, null when it is no kernel's
 * @param healthy       whether its package database is whole
 * @param outcome       what came of its newest install, null when it never had one
 * @param rereading     whether it started after its last reading and is being read again
 * @param restarting    when the restart under way was ordered, null when none is
 * @param stays         its services that run now and that no start brings back, null when not known
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record SystemSummary(@Nullable String system, boolean counted, int security, int others,
                            @Nullable Instant securitySince, boolean restart, @Nullable String kernel, boolean healthy,
                            @Nullable SystemOutcome outcome, boolean rereading, @Nullable Instant restarting,
                            @Nullable List<MachineServices.Stays> stays) {

    /** How long a security update may wait before somebody is told: three nights. */
    static final Duration PATIENCE = Duration.ofDays(3);

    /** @return the summary on a server's record, a kept one of another install included; null when never read */
    public static @Nullable SystemSummary of(@NonNull Row server) {
        String stored = server.get(HostModel.SYSTEM);
        if (stored == null || stored.isBlank() || !(Zenit.DRY.parseJsonTree(stored) instanceof Map<?, ?> map)) {
            return null;
        }
        Long since = RawValues.parsedLong(map.get("securitySince"));
        Long restarting = RawValues.parsedLong(map.get("restarting"));
        Instant ordered = restarting == null ? null : Instant.ofEpochSecond(restarting);
        return new SystemSummary(text(map.get("system")), Boolean.TRUE.equals(map.get("counted")),
            RawValues.intOr(map.get("security"), 0), RawValues.intOr(map.get("others"), 0),
            since == null ? null : Instant.ofEpochSecond(since), Boolean.TRUE.equals(map.get("restart")),
            text(map.get("kernel")), !Boolean.FALSE.equals(map.get("healthy")),
            map.get("outcome") == null ? null : SystemOutcome.ofKey(text(map.get("outcome"))),
            Boolean.TRUE.equals(map.get("rereading")), ordered != null && SystemStarts.within(ordered) ? ordered : null,
            MachineServices.ofWire(text(map.get("stays"))));
    }

    /** @return whether no package manager here speaks for the system it named; one that named none is not known */
    public boolean foreign() {
        return !this.counted && this.system != null;
    }

    /** @return the summary of a reading, the wait of its security updates carried on from the one before */
    static @NonNull SystemSummary of(@NonNull SystemState state, @Nullable SystemOutcome outcome,
                                     @Nullable SystemSummary before, boolean rereading, @Nullable Instant restarting,
                                     @Nullable List<MachineServices.Stays> stays) {
        SystemState.Packages packages = state.packages();
        int security = packages == null ? 0 : packages.security().size();
        Instant since = security == 0 ? null
            : before != null && before.securitySince() != null ? before.securitySince() : Now.instant();
        boolean told = !rereading && restarting == null;
        return new SystemSummary(state.os(), packages != null, security,
            packages == null ? 0 : packages.others().size(), since, told && state.restartNeeded(),
            told && state.kernelWaits() ? state.newest() : null, packages == null || packages.broken().isEmpty(),
            outcome, rereading, restarting, stays);
    }

    @NonNull String json() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("system", this.system);
        map.put("counted", this.counted);
        map.put("security", this.security);
        map.put("others", this.others);
        map.put("securitySince", this.securitySince == null ? null : this.securitySince.getEpochSecond());
        map.put("restart", this.restart);
        map.put("kernel", this.kernel);
        map.put("healthy", this.healthy);
        map.put("outcome", this.outcome == null ? null : this.outcome.key());
        map.put("rereading", this.rereading);
        map.put("restarting", this.restarting == null ? null : this.restarting.getEpochSecond());
        map.put("stays", this.stays == null ? null : MachineServices.wire(this.stays));
        return Zenit.DRY.toJson(map);
    }

    /** @return whether its security updates wait longer than the nights should need */
    public boolean securityOverdue() {
        return this.security > 0 && this.securitySince != null
            && this.securitySince.isBefore(Now.instant().minus(PATIENCE));
    }

    /** @return whether its last install went wrong or its package database is not whole */
    public boolean unwell() {
        return !this.healthy || this.outcome != null && this.outcome.trouble();
    }

    private static @Nullable String text(@Nullable Object value) {
        return value instanceof String text ? text : null;
    }
}
