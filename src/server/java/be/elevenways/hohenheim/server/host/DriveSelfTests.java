package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The scheduled SMART self-tests of a server's drives: a short one weekly and a long one monthly per drive, one drive
 * of a server at a time, started through the helper's {@code pool-health} and read back by the storage sweep from the
 * drive's own log ({@link DriveSmart}).
 *
 * AIDEV-NOTE: a self-test is never started while another runs on the server (the reading says so), on a drive whose
 * RAID set or pool part the reading has degraded or faulted (a long test slows a drive the rebuild needs), on a drive
 * missing, on one the reading does not judge by its counters (an NVMe drive, a virtual disk without SMART), on one out
 * of use (DrivesOutOfUse), or on one the last reading did not judge now (asleep: starting a test wakes it, and a drive
 * kept in its earlier judgement says nothing of whether it sleeps). The moment a test is started is the drive's row's;
 * its result is the drive's log, so a restart loses nothing.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DriveSelfTests {

    /** How often a drive runs its short self-test. */
    public static final Duration SHORT_EVERY = Duration.ofDays(7);

    /** How often a drive runs its long self-test. */
    public static final Duration LONG_EVERY = Duration.ofDays(30);

    /** The two self-tests: each with its token, how often it runs and the row's field of when it last started. */
    public enum Kind {

        /** A few minutes: the drive's electronics and a sample of its surface. */
        SHORT("short", SHORT_EVERY, HostDriveModel.SHORT_TEST_AT),

        /** Hours: every sector of the drive is read. */
        LONG("long", LONG_EVERY, HostDriveModel.LONG_TEST_AT);

        private final String token;
        private final Duration every;
        private final DateTimeField startedAt;

        Kind(@NonNull String token, @NonNull Duration every, @NonNull DateTimeField startedAt) {
            this.token = token;
            this.every = every;
            this.startedAt = startedAt;
        }

        /** @return what the helper is asked: {@code short} or {@code long} */
        public @NonNull String token() {
            return this.token;
        }

        /** @return whether a drive last started at {@code started} is due at {@code now} */
        boolean due(@Nullable Instant started, @NonNull Instant now) {
            return started == null || !started.plus(this.every).isAfter(now);
        }
    }

    /**
     * One self-test started.
     *
     * @param identity the drive's identity
     * @param kind     which test
     */
    public record Started(@NonNull String identity, @NonNull Kind kind) {
    }

    private DriveSelfTests() {
    }

    /**
     * Starts the one self-test of a server that is due, the long one first, through {@code shell}.
     *
     * @return what was started, null when nothing was due, one runs already, or the helper refused
     */
    public static @Nullable Started runDue(@NonNull Row server, @NonNull HostShell shell, @NonNull Instant now) {
        HostStorage.Reading reading = HostStorage.storedOf(server);
        if (reading == null) {
            return null;
        }
        Map<String, StorageDevice> drives = new HashMap<>();
        Set<String> degraded = new HashSet<>();
        for (StorageDevice device : reading.devices()) {
            if (device.name() == null) {
                continue;
            }
            if (device.source().equals(StorageHealthSources.SMART.id())) {
                if (device.smart() != null && device.smart().running() != null) {
                    return null;
                }
                drives.put(device.name(), device);
            } else if (device.source().equals(StorageHealthSources.MD.id())
                    && (device.state() == StorageHealth.DEGRADED || device.state() == StorageHealth.FAULTED)) {
                HostDrives.Holding holding = HostDrives.arrayHolding(device.name());
                degraded.add(holding.kind().token() + "/" + holding.name());
            }
        }
        List<Row> rows = Models.get(HostDriveModel.class).findByServerId(server.get(HostModel.ID));
        for (Kind kind : List.of(Kind.LONG, Kind.SHORT)) {
            for (Row row : rows) {
                StorageDevice device = drives.get(row.get(HostDriveModel.IDENTITY));
                String serial = row.get(HostDriveModel.SERIAL);
                if (device == null || device.smart() == null || !device.judgedNow() || serial == null
                        || row.get(HostDriveModel.MISSING_SINCE) != null
                        || row.get(HostDriveModel.OUT_OF_USE_SINCE) != null || inDegraded(row, degraded)
                        || !kind.due(row.get(kind.startedAt), now)) {
                    continue;
                }
                if (!shell.run(start(shell, serial, kind)).ok()) {
                    return null;
                }
                row.set(kind.startedAt, now);
                Models.get(HostDriveModel.class).save(row);
                return new Started(row.get(HostDriveModel.IDENTITY), kind);
            }
        }
        return null;
    }

    /** @return the script that starts one drive's self-test: the helper's arm, or its lines in a root shell */
    static @NonNull String start(@NonNull HostShell shell, @NonNull String serial, @NonNull Kind kind) {
        if (shell.elevated()) {
            return "serial=" + HostShell.quote(serial) + "; kind=" + kind.token() + "; "
                + PrivilegedHelper.POOL_HEALTH_LINES;
        }
        return PrivilegedHelper.snippet(PrivilegedHelper.Verb.POOL_HEALTH,
            "{ printf '%s\\n' " + HostShell.quote(PrivilegedHelper.MISSING) + " >&2; false; }", serial, kind.token());
    }

    /** @return whether the drive holds a part of a pool or a RAID set the reading has degraded or faulted */
    private static boolean inDegraded(@NonNull Row row, @NonNull Set<String> degraded) {
        String holds = row.get(HostDriveModel.HOLDS);
        if (holds == null || degraded.isEmpty()) {
            return false;
        }
        for (HostDrives.Holding holding : HostDrives.holdsOf(holds)) {
            if (degraded.contains(holding.kind().token() + "/" + holding.name())) {
                return true;
            }
        }
        return false;
    }
}
