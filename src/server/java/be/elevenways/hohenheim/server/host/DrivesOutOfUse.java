package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * A drive an operator took out of use: Hohenheim stops its motor through the privileged helper and never wakes it
 * again. The SMART read leaves it alone ({@link StorageHealthSources.SmartDrives#LEFT}), so its last readings are
 * held with when they were read; no self-test starts on it; the fans do not follow it; its leaving raises no alert.
 * Each minute the helper asks it whether it sleeps, which wakes none, and stops it again where it spins (a restart
 * or a bus reset spins a drive up), counted on its row.
 *
 * AIDEV-NOTE: the state is the drive row's {@link HostDriveModel#OUT_OF_USE_SINCE}, set on every record of the
 * machine that lists the drive, so each record's read says it; the minute's look runs per record and stops a drive
 * already asleep never twice. Only a drive with a serial can be taken out of use: the helper finds it by serial alone.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DrivesOutOfUse {

    /** server_set's argument: each drive by its serial, {@code <serial>=out_of_use|in_use}, comma separated. */
    public static final String DRIVES = "drives";

    /** server_set's entry for {@link #DRIVES}. */
    public static final FormEntry DRIVES_ENTRY = Plain.of(StringField.builder(DRIVES)
        .help(HohenheimMicrocopy.HELP.of("server_drives")).build());

    /** The state of {@link #DRIVES} that takes a drive out of use. */
    public static final String OUT_OF_USE = "out_of_use";

    /** The state of {@link #DRIVES} that puts a drive back in use. */
    public static final String IN_USE = "in_use";

    /** What the helper's drive-stop prints for a drive found asleep, which it left so. */
    public static final String ASLEEP = "asleep";

    /** What drive-stop prints for a drive found spinning, which it stopped. */
    public static final String STOPPED = "stopped";

    /** What drive-stop prints for a serial no single whole disk has. */
    public static final String ABSENT = "absent";

    /** A serial the helper takes: what its arms refuse otherwise. */
    private static final Pattern PLAIN = Pattern.compile("[A-Za-z0-9._-]+");

    private DrivesOutOfUse() {
    }

    /**
     * @return the serials of the server record's drives out of use, those not there included: a drive put back in its
     *         bay is left alone from the first sweep that finds it; one query
     */
    public static @NonNull List<String> serialsOf(@NonNull Row server) {
        List<String> serials = new ArrayList<>();
        for (Row row : rowsOf(server)) {
            serials.add(row.get(HostDriveModel.SERIAL));
        }
        return serials;
    }

    /** @return the server record's drives out of use, each with a serial the helper takes */
    private static @NonNull List<Row> rowsOf(@NonNull Row server) {
        List<Row> rows = new ArrayList<>();
        for (Row row : Models.get(HostDriveModel.class).find()
                .where(HostDriveModel.SERVER_ID.eq((Integer) server.get(HostModel.ID)))
                .where(HostDriveModel.OUT_OF_USE_SINCE.isNotNull()).all()) {
            String serial = row.get(HostDriveModel.SERIAL);
            if (serial != null && PLAIN.matcher(serial).matches()) {
                rows.add(row);
            }
        }
        return rows;
    }

    /**
     * server_set's {@code drives}: each named drive taken out of use (stopped at once) or put back in use, judged
     * before anything is written and written after the call's other settings.
     *
     * @throws Violations naming {@link #DRIVES} for text naming no drive and state, a drive the server does not list,
     *                    one without a serial or not there, one in a pool or set of drives, holding a mounted
     *                    filesystem or the system's own, or a helper too old to stop it
     */
    public static @NonNull Runnable fromTool(@NonNull Row server, @Nullable Object text) {
        if (text == null) {
            return () -> { };
        }
        List<Row> machine = ServerMachines.recordsOf(server);
        Map<String, Boolean> asked = new LinkedHashMap<>();
        for (String part : String.valueOf(text).split(",")) {
            String[] pair = part.trim().split("\\s*=\\s*", 2);
            if (pair.length != 2 || pair[0].isBlank() || !OUT_OF_USE.equals(pair[1].trim())
                    && !IN_USE.equals(pair[1].trim())) {
                throw Violations.ofField(DRIVES, text, HohenheimMicrocopy.VIOLATIONS.of("drives_unreadable")
                    .withArg("part", part.trim()));
            }
            String serial = pair[0].trim();
            Row row = Models.get(HostDriveModel.class).find()
                .where(HostDriveModel.SERVER_ID.eq((Integer) server.get(HostModel.ID)))
                .where(HostDriveModel.IDENTITY.eq(serial)).first();
            if (row == null) {
                throw Violations.ofField(DRIVES, text, HohenheimMicrocopy.VIOLATIONS.of("drives_unknown")
                    .withArg("server", String.valueOf((Object) server.get(HostModel.NAME))).withArg("drive", serial));
            }
            boolean out = OUT_OF_USE.equals(pair[1].trim());
            if (out) {
                Microcopy refused = refusal(server, row);
                if (refused != null) {
                    throw Violations.ofField(DRIVES, text, refused);
                }
            }
            asked.put(serial, out);
        }
        if (asked.containsValue(true)) {
            Row through = ServerMachines.shellRecord(machine);
            Microcopy older = PrivilegedHelperCheck.verbRefusal(through != null ? through : server,
                PrivilegedHelper.Verb.DRIVE_STOP);
            if (older != null) {
                throw Violations.ofField(DRIVES, text, older);
            }
        }
        List<Integer> ids = machine.stream().map(record -> (Integer) record.get(HostModel.ID)).toList();
        return () -> {
            HostDriveModel drives = Models.get(HostDriveModel.class);
            Instant now = Now.instant();
            asked.forEach((serial, out) -> {
                for (Row row : drives.find().where(HostDriveModel.SERVER_ID.in(ids))
                        .where(HostDriveModel.IDENTITY.eq(serial)).all()) {
                    if (out == (row.get(HostDriveModel.OUT_OF_USE_SINCE) != null)) {
                        continue;
                    }
                    row.set(HostDriveModel.OUT_OF_USE_SINCE, out ? now : null);
                    row.set(HostDriveModel.STOPPED_AT, null);
                    row.set(HostDriveModel.WOKEN_COUNT, null);
                    row.set(HostDriveModel.WOKEN_AT, null);
                    drives.save(row);
                }
            });
            if (asked.containsValue(true)) {
                // Stopped at once, not at the next minute: the motor is what the operator asked for.
                look(Objects.requireNonNull(Models.get(HostModel.class).findById(server.get(HostModel.ID))), now);
            }
        };
    }

    /**
     * @return why the drive cannot be taken out of use, null where it can: one without a serial, not there, in a pool
     *         or a set of drives, holding a mounted filesystem, or one the system runs from
     */
    public static @Nullable Microcopy refusal(@NonNull Row server, @NonNull Row row) {
        String drive = row.get(HostDriveModel.IDENTITY);
        if (row.get(HostDriveModel.SERIAL) == null || !drive.equals(row.get(HostDriveModel.SERIAL))
                || !PLAIN.matcher(drive).matches()) {
            return HohenheimMicrocopy.VIOLATIONS.of("drives_no_serial").withArg("drive", drive);
        }
        Instant missing = row.get(HostDriveModel.MISSING_SINCE);
        if (missing != null) {
            return HohenheimMicrocopy.VIOLATIONS.of("drives_missing").withArg("drive", drive).withArg("since", missing);
        }
        String stored = row.get(HostDriveModel.HOLDS);
        List<HostDrives.Holding> holds = stored == null ? List.of() : HostDrives.holdsOf(stored);
        for (HostDrives.Holding holding : holds) {
            if (holding.kind() == HostDrives.Holds.SYSTEM) {
                return HohenheimMicrocopy.VIOLATIONS.of("drives_system").withArg("drive", drive)
                    .withArg("server", String.valueOf((Object) server.get(HostModel.NAME)));
            }
        }
        for (HostDrives.Holding holding : holds) {
            if (holding.kind() == HostDrives.Holds.POOL || holding.kind() == HostDrives.Holds.ARRAY
                    || holding.kind() == HostDrives.Holds.GROUP) {
                return HohenheimMicrocopy.VIOLATIONS.of("drives_in_pool").withArg("drive", drive)
                    .withArg("name", Objects.toString(holding.name(), "-"));
            }
        }
        if (row.get(HostDriveModel.POOL_ID) != null) {
            return HohenheimMicrocopy.VIOLATIONS.of("drives_in_pool").withArg("drive", drive).withArg("name", "-");
        }
        for (HostDrives.Holding holding : holds) {
            if (holding.kind() == HostDrives.Holds.FILESYSTEM && holding.mount() != null) {
                return HohenheimMicrocopy.VIOLATIONS.of("drives_mounted").withArg("drive", drive)
                    .withArg("mount", holding.mount());
            }
        }
        return null;
    }

    /**
     * The minute's look at the server record's drives out of use: each asked whether it sleeps and stopped where it
     * spins, through the helper; no call at all for a record without one. A drive found spinning after it was known
     * stopped is counted; an answer this build cannot read leaves it not known to be stopped.
     */
    public static void look(@NonNull Row server, @NonNull Instant now) {
        List<Row> rows = rowsOf(server).stream().filter(row -> row.get(HostDriveModel.MISSING_SINCE) == null)
            .toList();
        if (rows.isEmpty()) {
            return;
        }
        List<String> serials = rows.stream().map(row -> (String) row.get(HostDriveModel.SERIAL)).toList();
        HostShell shell = HostShell.forHost(server);
        HostShell.Result result = shell.run(PrivilegedHelper.throughHelper(shell, PrivilegedHelper.Verb.DRIVE_STOP,
            serials.toArray(String[]::new)), 60);
        Map<String, String> found = new LinkedHashMap<>();
        for (String line : result.text().split("\n")) {
            String[] words = line.trim().split(" ");
            if (words.length >= 2) {
                found.put(words[1], words[0]);
            }
        }
        if (!result.ok()) {
            Blast.log("DRIVES OUT OF USE: the helper did not look at", serials, "-",
                PrivilegedHelper.saidBy(result.text()));
        }
        HostDriveModel drives = Models.get(HostDriveModel.class);
        for (Row row : rows) {
            String said = result.ok() ? found.get((String) row.get(HostDriveModel.SERIAL)) : null;
            Instant stopped = row.get(HostDriveModel.STOPPED_AT);
            boolean changed = false;
            if (ASLEEP.equals(said)) {
                if (stopped == null) {
                    row.set(HostDriveModel.STOPPED_AT, now);
                    changed = true;
                }
            } else if (STOPPED.equals(said)) {
                // Spinning: woken by something since it was known stopped, or not yet stopped once.
                if (stopped != null) {
                    Integer count = row.get(HostDriveModel.WOKEN_COUNT);
                    row.set(HostDriveModel.WOKEN_COUNT, count == null ? 1 : count + 1);
                    row.set(HostDriveModel.WOKEN_AT, now);
                }
                row.set(HostDriveModel.STOPPED_AT, now);
                changed = true;
            } else if (!ABSENT.equals(said) && stopped != null) {
                // Failed, refused or unreadable: not known to be stopped. Absent: the sweep says it is missing.
                row.set(HostDriveModel.STOPPED_AT, null);
                changed = true;
            }
            if (changed) {
                drives.save(row);
            }
        }
    }

    /**
     * @param last   its device in the last storage reading, null for a drive never read
     * @param readAt when that reading was made
     * @return what a drive out of use is said as: since when, its motor as last found, and its last reading with when
     *         it was read (board FO187 screen 8)
     */
    public static @NonNull Microcopy words(@NonNull Row row, @Nullable StorageDevice last, @Nullable Instant readAt) {
        Instant missing = row.get(HostDriveModel.MISSING_SINCE);
        Instant stopped = row.get(HostDriveModel.STOPPED_AT);
        Integer woken = row.get(HostDriveModel.WOKEN_COUNT);
        Microcopy motor = missing != null
            ? HohenheimMicrocopy.STORAGE_HEALTH.of("drive_motor_gone").withArg("at", missing)
            : stopped == null ? HohenheimMicrocopy.STORAGE_HEALTH.of("drive_motor_unknown")
            : woken == null || woken == 0 ? HohenheimMicrocopy.STORAGE_HEALTH.of("drive_motor_stopped")
            : HohenheimMicrocopy.STORAGE_HEALTH.of("drive_motor_woken").withArg("count", woken)
                .withArg("at", Objects.requireNonNull((Instant) row.get(HostDriveModel.WOKEN_AT)));
        Instant since = Objects.requireNonNull(row.get(HostDriveModel.OUT_OF_USE_SINCE));
        Microcopy state = last == null ? null : last.stateWords();
        Instant read = last == null ? null : last.heldFrom() != null ? last.heldFrom() : readAt;
        if (state == null || read == null) {
            return HohenheimMicrocopy.STORAGE_HEALTH.of("drive_out_of_use_unread").withArg("since", since)
                .withArg("motor", motor);
        }
        return HohenheimMicrocopy.STORAGE_HEALTH.of("drive_out_of_use_read").withArg("since", since)
            .withArg("motor", motor).withArg("read", read).withArg("last", state);
    }
}
