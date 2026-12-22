package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.instance.ConsoleRedaction;
import be.elevenways.hohenheim.server.instance.DeployFailure;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.text.Texts;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The typed replacement for "swallow every exception to null": a probe either
 * REACHED the daemon (info in hand) or failed with a NAMED class, and both outcomes
 * land on the host record ({@code last_seen_at} / {@code last_error_kind} /
 * {@code last_error}) so an allocator reads state, never a zeroed guess.
 *
 * AIDEV-NOTE: classification is message-based because the SSH transport surfaces
 * everything as an IOException whose text is ssh/docker stderr; that is the only
 * evidence there is. An unmatched message is UNREACHABLE, never a silent success.
 */
public final class HostProbe {

    /** The distinguishable failure classes a probe can report. */
    public enum FailureKind {
        UNREACHABLE("unreachable", false),
        DNS("dns", false),
        SSH_AUTH("ssh_auth", true),
        HOST_KEY_CHANGED("host_key_changed", true),
        NOT_PINNED("not_pinned", true),
        NO_IDENTITY("no_identity", true),
        DOCKER_ABSENT("docker_absent", false),
        /** The Incus daemon answered but does not trust this client's certificate. */
        UNTRUSTED("untrusted", true),
        TIMEOUT("timeout", false);

        public final String token;

        /** Whether Hohenheim cannot get into the server, which may well answer, rather than meets no answer. */
        private final boolean keepsOut;

        FailureKind(String token, boolean keepsOut) {
            this.token = token;
            this.keepsOut = keepsOut;
        }

        /**
         * Whether the failure stored as this token kept Hohenheim out of a server, rather than met no answer. True for
         * a token this build does not know: that Hohenheim is not in holds for every failure, a silence does not.
         */
        public static boolean keepsOut(@Nullable String token) {
            FailureKind kind = ofToken(token);
            return kind == null ? Texts.trimmedOrNull(token) != null : kind.keepsOut;
        }

        /** @return this failure in an operator's words, as the host list and the probe refusal say it */
        public @NonNull Microcopy label() {
            return HohenheimMicrocopy.HOST_PROBE.of("probe_failure_" + this.token);
        }

        /** @return the member stored as this token, or null for a token this build does not know */
        public static @Nullable FailureKind ofToken(@Nullable String token) {
            for (FailureKind kind : values()) {
                if (kind.token.equals(token)) {
                    return kind;
                }
            }
            return null;
        }

        /**
         * A stored failure token in words; a token this build does not know (a later version's) keeps its stored
         * spelling rather than reading as a different failure.
         */
        public static @NonNull Microcopy labelOf(@Nullable String token) {
            FailureKind kind = ofToken(token);
            return kind != null ? kind.label() : Microcopy.literal(token != null ? token : "");
        }
    }

    /** Exactly one of {@code info} or {@code kind} is set. */
    public record Outcome(@Nullable Map<String, Object> info,
                          @Nullable FailureKind kind, @Nullable String detail) {

        public boolean reachable() {
            return this.info != null;
        }

        public static @NonNull Outcome success(@NonNull Map<String, Object> info) {
            return new Outcome(info, null, null);
        }

        public static @NonNull Outcome failure(@NonNull FailureKind kind, @NonNull String detail) {
            return new Outcome(null, kind, detail);
        }
    }

    private HostProbe() {
    }

    /** Classify a probe failure by its message evidence. */
    public static @NonNull Outcome classify(@NonNull Exception error) {
        String message = HohenheimViolations.reasonOf(error);
        // A refusal we RAISED carries its own class; never re-derive it from prose.
        if (error instanceof HostKeys.HostTrustException refusal) {
            return Outcome.failure(refusal.kind, message);
        }
        String folded = BlastString.lower(message);
        FailureKind kind = FailureKind.UNREACHABLE;
        if (folded.contains("timed out") || folded.contains("timeout")) {
            kind = FailureKind.TIMEOUT;
        } else if (folded.contains("could not resolve hostname")
            || folded.contains("name or service not known")
            || folded.contains("temporary failure in name resolution")) {
            kind = FailureKind.DNS;
        } else if (folded.contains("host key verification failed")
            || folded.contains("remote host identification has changed")
            // The Incus lane's pin refusal (IncusTls' own words wrapped by the handshake).
            || folded.contains("does not match the pinned certificate")) {
            kind = FailureKind.HOST_KEY_CHANGED;
        } else if (folded.contains("permission denied")
            || folded.contains("authentication failed")
            || folded.contains("too many authentication failures")) {
            kind = FailureKind.SSH_AUTH;
        } else if (folded.contains("no such file or directory")
            || folded.contains("cannot connect to the docker daemon")
            || folded.contains("command not found")
            || folded.contains("docker: not found")) {
            kind = FailureKind.DOCKER_ABSENT;
        }
        return Outcome.failure(kind, message);
    }

    /**
     * Sets why a server cannot be asked, and since when. A trouble that goes on keeps the moment it began; one that
     * only kept Hohenheim out says nothing of a silence, so a server that does not answer after it is silent from now.
     */
    public static void stampFailure(@NonNull Row server, @NonNull FailureKind kind, @Nullable String detail) {
        boolean keptOut = FailureKind.keepsOut(server.get(HostModel.LAST_ERROR_KIND));
        server.set(HostModel.LAST_ERROR_KIND, kind.token);
        server.set(HostModel.LAST_ERROR, detail);
        if (server.get(HostModel.UNANSWERED_SINCE) == null || keptOut && !kind.keepsOut) {
            server.set(HostModel.UNANSWERED_SINCE, Now.instant());
        }
    }

    /** Clears what the last failed probe left. */
    static void clearFailure(@NonNull Row server) {
        server.set(HostModel.LAST_ERROR_KIND, null);
        server.set(HostModel.LAST_ERROR, null);
        server.set(HostModel.UNANSWERED_SINCE, null);
    }

    /**
     * Persist a successful daemon contact on the host record.
     *
     * AIDEV-NOTE: this clears the TRANSIENT probe verdict and nothing else. It used to
     * clear the quarantine too, because {@code last_error_kind} carried both: a host whose
     * certificate contradicted its pin was un-quarantined by the next probe that happened
     * to reach it, with no operator act anywhere. Reaching a daemon is not evidence about
     * WHICH machine answered -- that is exactly what the pin decides -- so it may not
     * clear a pin verdict. See {@link HostModel#QUARANTINED_AT}.
     */
    public static void recordSuccess(@NonNull String serverName) {
        recordSuccess(serverName, null);
    }

    /**
     * {@link #recordSuccess(String)} with what the daemon answered: its memory total is the host's memory reading
     * ({@link HostPreflight#recordMemoryReading}), so every heartbeat keeps the reading placement rations against
     * fresh.
     *
     * AIDEV-NOTE: formerly only a full preflight (Check again) wrote the reading, so a host whose hourly sweep
     * answered for weeks still refused every new app once its last preflight passed the freshness bound: Starfleet's
     * local host, seen 50 minutes ago, last measured 2026-08-29. The heartbeat records the same docker-info
     * MemTotal the preflight records, nothing else of the report: no check, no probed_at, no verdict.
     *
     * @param info the daemon's {@code /info} answer, null when the contact carried none
     */
    public static void recordSuccess(@NonNull String serverName, @Nullable Map<String, Object> info) {
        recordSuccess(serverName, info, null);
    }

    /**
     * {@link #recordSuccess(String, Map)} with the host's disk measured on the same contact ({@link HostDisk}).
     *
     * @param disk the instance-data filesystem as the caller measured it, outside any transaction; null records none
     */
    public static void recordSuccess(@NonNull String serverName, @Nullable Map<String, Object> info,
                                     @Nullable DiskSpace disk) {
        recordSuccess(serverName, info, disk, null);
    }

    /**
     * {@link #recordSuccess(String, Map, DiskSpace)} with how many more networks fit in the host's address range,
     * counted on the same contact ({@link HostFact#NETWORKS_FREE}).
     *
     * @param freeNetworks the count as the caller read it, outside any transaction; null records none
     */
    public static void recordSuccess(@NonNull String serverName, @Nullable Map<String, Object> info,
                                     @Nullable DiskSpace disk, @Nullable Integer freeNetworks) {
        recordSuccess(serverName, info, disk, freeNetworks, null);
    }

    /**
     * {@link #recordSuccess(String, Map, DiskSpace, Integer)} with the host's storage health read on the same contact
     * ({@link HostStorage}); a disk that passes the full threshold, and a pool, array or drive that enters or leaves
     * trouble or is no longer listed, alerts once, after the reading is saved ({@link HostAlerts}).
     * The programs the same read asked for are recorded with it ({@link ServerProgramCheck}).
     *
     * @param storage every storage source's answer as the caller read it, outside any transaction; null records none
     */
    public static void recordSuccess(@NonNull String serverName, @Nullable Map<String, Object> info,
                                     @Nullable DiskSpace disk, @Nullable Integer freeNetworks,
                                     HostStorage.@Nullable Read storage) {
        Row known = Models.get(HostModel.class).findByName(serverName);
        if (known == null) {
            return;
        }
        Instant now = Now.instant();
        // A quarantined host's answer proves nothing about which machine answered (its pin decides): no reading.
        boolean reads = known.get(HostModel.QUARANTINED_AT) == null;
        AtomicReference<HostStorage.Reading> storedBefore = new AtomicReference<>();
        AtomicReference<List<StorageDevice>> merged = new AtomicReference<>();
        // A heartbeat is bookkeeping, never activity: HostModel captures none of the fields it writes.
        Row server = ServerRecords.change(known.get(HostModel.ID), stored -> {
            stored.set(HostModel.LAST_SEEN_AT, now);
            clearFailure(stored);
            if (!reads) {
                return;
            }
            if (info != null) {
                HostPreflight.recordMemoryReading(stored, info, now);
            }
            if (disk != null) {
                HostDisk.record(stored, disk, now);
            }
            if (freeNetworks != null) {
                HostPreflight.recordReadings(stored, Map.of(HostFact.NETWORKS_FREE, freeNetworks), now);
            }
            if (storage != null) {
                storedBefore.set(HostStorage.storedOf(stored));
                merged.set(HostStorage.merged(storedBefore.get(), storage));
                if (merged.get() != null) {
                    HostStorage.record(stored, merged.get(), now);
                }
                if (storage.programs() != null) {
                    ServerProgramCheck.record(stored, storage.programs(), now);
                }
                if (storage.mirror() != null) {
                    SystemMirror.record(stored, storage.mirror(), now);
                }
            }
        });
        if (server == null) {
            return;
        }
        HostStorage.Reading storageBefore = storedBefore.get();
        List<StorageDevice> devices = merged.get();
        if (reads && storage != null) {
            HostDrives.record(server, storage, now);
            // A pool an operation left in its middle is finished or taken apart now that the server answers again,
            // and every pool's state is read back from the machine.
            DiskPools.observe(server);
        }
        HostAlerts.Latches latches = HostAlerts.of(server);
        latches.judge(HostAlerts.REACH, Reach.ANSWERING, Reach::ofToken,
            Alerts.about(HostModel.MODEL_ID, server.get(HostModel.ID)), null, null);
        if (reads && disk != null) {
            HostDisk.alertFill(latches, server, disk);
        }
        if (devices != null) {
            HostStorage.alertChanges(latches, server, storage, storageBefore, devices);
        }
        SystemMirror.Layout mirror = reads && storage != null && storage.mirror() != null
            ? SystemMirror.parse(storage.mirror()) : null;
        if (mirror != null) {
            SystemMirror.alertChange(latches, server, mirror);
        }
    }

    /** Whether a host answers, as its alerts' latch stores it ({@link HostAlerts#REACH}). */
    private enum Reach implements HostAlerts.Judged {

        /** It answered its last probe. */
        ANSWERING,

        /** Its last probe failed. */
        UNREACHABLE;

        @Override
        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }

        @Override
        public @Nullable AttentionSeverity severity() {
            return switch (this) {
                case ANSWERING -> null;
                case UNREACHABLE -> AttentionSeverity.ERROR;
            };
        }

        /** @return the member a stored token names; a token this build does not know fails closed as unreachable */
        static @NonNull Reach ofToken(@NonNull String token) {
            return ANSWERING.token().equals(token) ? ANSWERING : UNREACHABLE;
        }
    }

    /**
     * Persist a typed probe failure on the host record; {@code last_seen_at} keeps its
     * value. A {@link FailureKind#HOST_KEY_CHANGED} additionally QUARANTINES the host --
     * see {@link #quarantine}.
     *
     * AIDEV-NOTE: the ALERT fires on the TRANSITION only -- the sweeps run every 15 minutes
     * and hourly, so alerting on every failure would turn one dead host into a channel full
     * of identical messages an operator learns to ignore. Before this, a host that stopped
     * answering raised nothing at all: the failure landed in a column
     * ({@code last_error_kind}) whose only reader was an admin list nobody had open. The
     * transition is the {@link HostAlerts#REACH} latch's, so two sweeps failing at once alert once.
     */
    public static void recordFailure(@NonNull String serverName, @NonNull Outcome outcome) {
        Row server = Models.get(HostModel.class).findByName(serverName);
        if (server == null || outcome.kind() == null) {
            return;
        }
        stampFailure(server, outcome.kind(), outcome.detail());
        boolean quarantines = outcome.kind() == FailureKind.HOST_KEY_CHANGED
            && server.get(HostModel.QUARANTINED_AT) == null;
        if (outcome.kind() == FailureKind.HOST_KEY_CHANGED) {
            quarantine(server, outcome.detail());
        }
        // The failure itself is no change (its fields are not captured) and reaches operators through the transition
        // alert and the attention list; a quarantine it stamps is a security event, recorded as the system's.
        if (quarantines) {
            // Its connection's own text is kept only as a literal argument, redacted by pattern: a host has no secret
            // of its own a known-value redaction could read (ConsoleRedaction.secretsOfOwner has no rule for it).
            Map<String, Object> reason = outcome.detail() == null ? Map.of()
                : Map.of(HohenheimActivityAction.REASON_KEY, ConsoleRedaction.storedLine(
                    HohenheimMicrocopy.VIOLATIONS.of("probe_answered").withArg("reason",
                        Microcopy.literal(outcome.detail())), ConsoleRedaction.Secrets.NONE,
                    HohenheimMicrocopy.VIOLATIONS.of("probe_answered").withArg("reason",
                        DeployFailure.UNKNOWN.said(Map.of()))));
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.HOST_PROBE, () -> ServerRecords.saveSet(server,
                Change.fact(HohenheimActivityAction.QUARANTINED, reason)));
        } else {
            ServerRecords.saveSet(server);
        }
        HostAlerts.of(server).judge(HostAlerts.REACH, Reach.UNREACHABLE, Reach::ofToken,
            Alerts.about(HostModel.MODEL_ID, server.get(HostModel.ID)),
            () -> new HostAlerts.Alarm(NotificationEvents.HOST_UNREACHABLE,
                HohenheimMicrocopy.ALERT.of("host_unreachable_subject").withArg("name", serverName),
                HohenheimMicrocopy.ALERT.of("host_unreachable_body").withArg("failure", outcome.kind().label())
                    .withArg("detail", outcome.detail() != null ? outcome.detail() : "-")), null);
    }

    /**
     * A host whose identity we can no longer verify stops receiving tenant workloads:
     * the verdict is STAMPED in its own column, the preflight verdict is dropped (so the
     * admit gate refuses) and an ADMITTED host falls back to blocked. Running workloads
     * are left alone -- cleanup must stay possible -- but nothing new lands here until an
     * operator re-pins deliberately.
     *
     * AIDEV-NOTE: this is the only automatic admission DOWNgrade in the product. There is
     * deliberately no matching automatic upgrade: recovery is HostPins.repin plus a fresh
     * preflight plus a fresh admit, three explicit operator acts.
     *
     * AIDEV-NOTE: the FIRST contradiction's timestamp and reason are kept -- a later
     * contradiction is the same unbroken quarantine, and moving the stamp forward would
     * hide how long the host has been in it.
     */
    private static void quarantine(@NonNull Row server, @Nullable String reason) {
        if (server.get(HostModel.QUARANTINED_AT) == null) {
            server.set(HostModel.QUARANTINED_AT, Now.instant());
            server.set(HostModel.QUARANTINE_REASON, reason);
        }
        server.set(HostModel.PREFLIGHT_OK, false);
        if (HostModel.ADMISSION_ADMITTED.equals(server.get(HostModel.ADMISSION))) {
            server.set(HostModel.ADMISSION, HostModel.ADMISSION_BLOCKED);
        }
        Blast.slog("hohenheim.host.quarantined", Map.of(
            "server", String.valueOf((Object) server.get(HostModel.NAME)),
            "reason", FailureKind.HOST_KEY_CHANGED.token));
    }
}
