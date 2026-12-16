package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.StorageDevice.NotKnown;
import be.elevenways.hohenheim.server.host.StorageHealthSource.Answer;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A host's storage health: every registered {@link StorageHealthSource} read in one round trip on the heartbeat,
 * stored on the host record under {@link #KEY} beside its disk reading, and an alert for every device that changes into
 * or out of trouble, or that a source answering no longer lists.
 *
 * AIDEV-NOTE: the sources run side by side, each under its own {@code timeout} of {@link #SOURCE_SECONDS}, and the
 * script waits for their answers no longer than that and a little: a {@code zpool status} hung on a suspended pool
 * (uninterruptible, so even the kill does not end it) costs the other sources nothing and the heartbeat a few seconds,
 * and is itself the reading "did not answer in time". The latch of each device's alerts is {@link HostAlerts}: only a
 * state a source judged now moves it, so not known never re-alerts and never swallows a recovery.
 *
 * AIDEV-NOTE: this read is the heartbeat's one round trip to a server's own machine, so the drive inventory and the
 * programs check ({@link ServerProgramCheck}) ride it as parts of their own rather than as a second process per beat.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class HostStorage {

    /** The capabilities key the reading is stored under; its stamp is the facts' own ({@code facts_at}). */
    public static final String KEY = "storage_health";

    /** How long one source may take before it reads as not answering in time. */
    public static final int SOURCE_SECONDS = 8;

    /** What starts each source's part of the read's output, followed by its id, and ends the whole. */
    public static final String MARK = "@@hohenheim-storage ";

    /** What ends each source's part: the exit status of its lines, 124 or 137 for a {@code timeout}. */
    public static final String STATUS = "@@hohenheim-status ";

    /** The id after {@link #MARK} that ends the whole output: a read without it did not run to its end. */
    public static final String END = "end";

    /** The exit statuses {@code timeout} ends a command it stopped with: the TERM, then the KILL after the grace. */
    private static final Set<Integer> TIMED_OUT = Set.of(124, 137);

    /** How many fifths of a second the script waits for every source: the timeout, its kill grace and a margin. */
    private static final int WAIT_TICKS = (SOURCE_SECONDS + 3) * 5;

    /**
     * A stored reading.
     *
     * @param devices    every device, in the order read
     * @param measuredAt when it was read, null for a reading without its stamp
     * @param fresh      whether it is inside the host facts' freshness bound
     */
    public record Reading(@NonNull List<StorageDevice> devices, @Nullable Instant measuredAt, boolean fresh) {

        /**
         * @return the devices as they may be shown: a reading that grew old keeps its trouble, held with when it was
         *         read, and claims no health
         */
        public @NonNull List<StorageDevice> shown() {
            if (this.fresh) {
                return this.devices;
            }
            List<StorageDevice> shown = new ArrayList<>();
            for (StorageDevice device : this.devices) {
                shown.add(device.heldFrom() == null && device.state() != StorageHealth.NOT_KNOWN
                    ? device.keptFor(NotKnown.STALE, null, this.measuredAt) : device);
            }
            return shown;
        }
    }

    /**
     * One read of every source.
     *
     * @param answers  each registered source's answer, by its id
     * @param drives   every whole disk the inventory read ({@link HostDrives}), null when it could not be read
     * @param programs per command asked ({@link ServerProgramCheck}) whether the server has it, null when none was
     *                 asked or the check did not answer
     * @param mirror   the text of what the server runs from ({@link SystemMirror}), null when it was not read
     */
    public record Read(@NonNull Map<Identifier, Answer> answers, @Nullable List<HostDrives.Listed> drives,
                       @Nullable Map<String, Boolean> programs, @Nullable String mirror) {

        /** A read that asked for no program (a drive inventory read on its own). */
        public Read(@NonNull Map<Identifier, Answer> answers, @Nullable List<HostDrives.Listed> drives) {
            this(answers, drives, null, null);
        }
    }

    private HostStorage() {
    }

    /**
     * Reads the named host's storage health and its programs now, outside any transaction, never asking a drive an
     * operator took out of use (DrivesOutOfUse).
     *
     * @return the read, null when the host is unknown, has no shell on its own machine ({@link HostReadings#measurable})
     *         or the read did not run to its end
     */
    public static @Nullable Read read(@NonNull String serverName) {
        Row server = Models.get(HostModel.class).findByName(serverName);
        return server == null || !HostReadings.measurable(server) ? null
            : read(HostShell.forHost(server), ServerPrograms.checkedOn(server), DrivesOutOfUse.serialsOf(server));
    }

    /** @return every source's answer read through {@code shell}, null when the read did not run to its end */
    public static @Nullable Read read(@NonNull HostShell shell) {
        return read(shell, List.of());
    }

    /**
     * @param programs the programs to ask the server for in the same round trip ({@link ServerProgramCheck}), none
     *                 for no such part
     * @return every source's answer and the programs' read through {@code shell}, null when the read did not run to
     *         its end
     */
    public static @Nullable Read read(@NonNull HostShell shell, @NonNull List<ServerProgram> programs) {
        return read(shell, programs, List.of());
    }

    /**
     * @param outOfUse the serials of the drives out of use, which no source's lines may ask
     * @return {@link #read(HostShell, List)}, leaving those drives alone
     */
    public static @Nullable Read read(@NonNull HostShell shell, @NonNull List<ServerProgram> programs,
                                      @NonNull List<String> outOfUse) {
        List<StorageHealthSource> sources = new ArrayList<>();
        for (StorageHealthSource source : StorageHealthSources.REGISTRY) {
            sources.add(source);
        }
        // The parts: every source's lines, then the drive inventory's and the programs' check, each run on its own in
        // the background.
        List<String> ids = new ArrayList<>();
        List<String> lines = new ArrayList<>();
        for (StorageHealthSource source : sources) {
            ids.add(source.id().toString());
            lines.add(source.lines(shell, outOfUse));
        }
        ids.add(HostDrives.PART);
        lines.add(HostDrives.lines(shell));
        ids.add(SystemMirror.PART);
        lines.add(SystemMirror.lines());
        if (!programs.isEmpty()) {
            ids.add(ServerProgramCheck.PART);
            lines.add(ServerProgramCheck.lines(programs));
        }
        StringBuilder script = new StringBuilder("d=$(mktemp -d) || exit 1; ");
        StringBuilder answered = new StringBuilder();
        for (int index = 0; index < lines.size(); index++) {
            String part = "\"$d/" + index + "\"";
            String status = "\"$d/" + index + ".s\"";
            // Each source in the background, its stdio away from the shell's: one stuck in the kernel holds no pipe.
            script.append("( timeout -k 2 ").append(SOURCE_SECONDS).append(" sh -c ")
                .append(HostShell.quote(lines.get(index))).append(" >").append(part)
                .append(" 2>&1; echo $? >").append(status).append(" ) </dev/null >/dev/null 2>&1 & ");
            answered.append(index == 0 ? "" : " && ").append("[ -e ").append(status).append(" ]");
        }
        script.append("w=0; while [ $w -lt ").append(WAIT_TICKS).append(" ] && ! { ").append(answered)
            .append("; }; do sleep 0.2; w=$((w+1)); done; ");
        for (int index = 0; index < lines.size(); index++) {
            script.append("echo ").append(HostShell.quote(MARK + ids.get(index))).append("; cat \"$d/")
                .append(index).append("\" 2>/dev/null; echo; echo \"").append(STATUS).append("$(cat \"$d/")
                .append(index).append(".s\" 2>/dev/null || echo 124)\"; ");
        }
        script.append("rm -rf \"$d\"; echo ").append(HostShell.quote(MARK + END));
        return parse(shell.run(script.toString()).text());
    }

    /** @return every source's answer in the output of {@link #read(HostShell)}'s script, null when it did not end */
    static @Nullable Read parse(@NonNull String output) {
        Map<String, StringBuilder> parts = new HashMap<>();
        Map<String, Integer> statuses = new HashMap<>();
        String id = null;
        boolean ended = false;
        for (String line : output.split("\n")) {
            if (line.startsWith(MARK)) {
                id = line.substring(MARK.length()).trim();
                ended = END.equals(id);
                parts.computeIfAbsent(id, unused -> new StringBuilder());
            } else if (id != null && line.startsWith(STATUS)) {
                String status = line.substring(STATUS.length()).trim();
                statuses.put(id, status.matches("\\d{1,3}") ? Integer.parseInt(status) : -1);
            } else if (id != null) {
                parts.get(id).append(line).append('\n');
            }
        }
        if (!ended) {
            return null;
        }
        Map<Identifier, Answer> answers = new LinkedHashMap<>();
        for (StorageHealthSource source : StorageHealthSources.REGISTRY) {
            StringBuilder printed = parts.get(source.id().toString());
            Integer status = statuses.get(source.id().toString());
            answers.put(source.id(), printed == null || status == null ? Answer.unread(NotKnown.UNREADABLE, null)
                : TIMED_OUT.contains(status) ? Answer.unread(NotKnown.TIMEOUT, null)
                : source.answer(printed.toString(), status));
        }
        StringBuilder drives = parts.get(HostDrives.PART);
        Integer drivesStatus = statuses.get(HostDrives.PART);
        StringBuilder programs = parts.get(ServerProgramCheck.PART);
        Integer programsStatus = statuses.get(ServerProgramCheck.PART);
        Map<String, Boolean> answered = programs == null || programsStatus == null || programsStatus != 0 ? Map.of()
            : ServerProgramCheck.parse(programs.toString());
        StringBuilder mirror = parts.get(SystemMirror.PART);
        Integer mirrorStatus = statuses.get(SystemMirror.PART);
        return new Read(answers, drives == null || drivesStatus == null ? null
            : HostDrives.parse(drives.toString(), drivesStatus), answered.isEmpty() ? null : answered,
            mirror == null || mirrorStatus == null || mirrorStatus != 0 ? null : mirror.toString());
    }

    /**
     * The devices a read leaves stored: each a source judged now; each a source answered with as not known, held in
     * the trouble it was last judged in (or kept, for a drive asleep); and each of a source that could not be read
     * kept the same way, with the source as a whole degraded when a pool source that had pools did not answer in
     * time. A device a source that answered no longer lists is gone.
     *
     * @param before the reading stored before, null for a host never read
     */
    public static @NonNull List<StorageDevice> merged(@Nullable Reading before, @NonNull Read read) {
        Map<String, StorageDevice> stored = new LinkedHashMap<>();
        if (before != null) {
            for (StorageDevice device : before.devices()) {
                stored.put(device.key(), device);
            }
        }
        Instant readAt = before == null ? null : before.measuredAt();
        List<StorageDevice> devices = new ArrayList<>();
        for (StorageHealthSource source : StorageHealthSources.REGISTRY) {
            Answer answer = read.answers().getOrDefault(source.id(), Answer.unread(NotKnown.UNREADABLE, null));
            if (answer.devices() != null) {
                for (StorageDevice device : answer.devices()) {
                    StorageDevice was = before(stored, device);
                    devices.add(device.state() == StorageHealth.NOT_KNOWN && was != null && device.reason() != null
                        ? was.keptFor(device.reason(), device.tool(), readAt).at(device.node())
                        : device.state() == StorageHealth.NOT_KNOWN ? device : source.since(device, was));
                }
                continue;
            }
            NotKnown why = answer.reason() != null ? answer.reason() : NotKnown.UNREADABLE;
            List<StorageDevice> kept = new ArrayList<>();
            for (StorageDevice device : stored.values()) {
                if (device.source().equals(source.id()) && device.name() != null) {
                    kept.add(device.keptFor(why, answer.tool(), readAt));
                }
            }
            if (why == NotKnown.TIMEOUT && source.whenSilent() != null && !kept.isEmpty()) {
                devices.add(StorageDevice.sourceWide(source.id(), source.whenSilent(), why));
            } else if (kept.isEmpty()) {
                devices.add(StorageDevice.notKnown(source.id(), null, why, answer.tool()));
            }
            devices.addAll(kept);
        }
        return devices;
    }

    /**
     * @return what was stored of a device read now: under its key, or, at the first reading that names it by what it
     *         is, under the kernel name it stands at now, stored by a build that named it so (no {@code node})
     *
     * AIDEV-NOTE: this carries a drive's state, accepted counters and latch from its kernel name ({@code sda}) to its
     * serial once, at the upgrade's first reading: a drive the controller renumbered across that very restart is
     * carried to the drive that stands there now, which no reading can tell apart.
     */
    static @Nullable StorageDevice before(@NonNull Map<String, StorageDevice> stored, @NonNull StorageDevice device) {
        StorageDevice was = stored.get(device.key());
        if (was != null || device.node() == null || device.node().equals(device.name())) {
            return was;
        }
        StorageDevice legacy = stored.get(device.source() + "/" + device.node());
        return legacy != null && legacy.node() == null ? legacy : null;
    }

    /** Records a reading on the row, stamped {@code at}, without saving it. */
    public static void record(@NonNull Row server, @NonNull List<StorageDevice> devices, @NonNull Instant at) {
        List<Map<String, Object>> stored = new ArrayList<>();
        for (StorageDevice device : devices) {
            stored.add(device.toMap());
        }
        HostPreflight.recordKeyed(server, Map.of(KEY, stored), at);
    }

    /** @return the host's stored reading, null when it was never read */
    public static @Nullable Reading storedOf(@NonNull Row server) {
        if (!(server.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities)
                || !(capabilities.get(KEY) instanceof List<?> stored)) {
            return null;
        }
        List<StorageDevice> devices = new ArrayList<>();
        for (Object entry : stored) {
            StorageDevice device = entry instanceof Map<?, ?> map ? StorageDevice.fromMap(map) : null;
            if (device != null) {
                devices.add(device);
            }
        }
        Instant measuredAt = HostPreflight.factMeasuredAt(server, KEY);
        return new Reading(devices, measuredAt, HostPreflight.measuredRecently(measuredAt));
    }

    /**
     * Moves each device's latch by the state a source judged now, alerting a move into or out of trouble once, and
     * alerts once for each device a source that answered no longer lists; a source-wide state (a pool source gone
     * silent) clears when its source answers again.
     *
     * @param before  the reading stored before this one, which names a device that is gone
     * @param devices the devices {@link #merged} left stored
     */
    public static void alertChanges(HostAlerts.@NonNull Latches latches, @NonNull Row server, @NonNull Read read,
                                    @Nullable Reading before, @NonNull List<StorageDevice> devices) {
        String host = String.valueOf((Object) server.get(HostModel.NAME));
        Object id = server.get(HostModel.ID);
        Set<String> listed = new HashSet<>();
        // A recorded disk pool alerts for its parts, its drives' filesystems and the drives it loses itself, once
        // (DiskPools.observeOne); the system mirror for its arrays (SystemMirror).
        DiskPools.Spoken spoken = DiskPools.spokenFor((Integer) id);
        SystemMirror.Layout mirror = SystemMirror.storedOf(server);
        Map<String, StorageDevice> named = new HashMap<>();
        if (before != null) {
            for (StorageDevice device : before.devices()) {
                named.put(device.key(), device);
            }
        }
        for (StorageDevice device : devices) {
            listed.add(device.key());
            StorageDevice was = before(named, device);
            if (was != null && !was.key().equals(device.key())) {
                // Named by its kernel name before this build: its latch moves to what it is, with no alert.
                latches.rename(was.key(), device.key());
            }
            if (device.judgedNow() && !spoken.covers(device) && !SystemMirror.covers(mirror, device)) {
                judge(latches, host, id, device, was);
            }
        }
        for (StorageHealthSource source : StorageHealthSources.REGISTRY) {
            Answer answer = read.answers().get(source.id());
            if (answer == null || !answer.answered()) {
                continue;
            }
            for (String subject : latches.subjects(source.id() + "/")) {
                if (listed.contains(subject)) {
                    continue;
                }
                if (subject.endsWith("/")) {
                    // The source as a whole, degraded while it did not answer in time, answers again.
                    latches.judge(subject, StorageHealth.HEALTHY, StorageHealth::ofToken,
                        Alerts.about(HostModel.MODEL_ID, id + "/" + subject), null,
                        () -> new HostAlerts.Alarm(source.recovered(),
                            HohenheimMicrocopy.ALERT.of("storage_answers_subject").withArg("source", source.label())
                                .withArg("host", host),
                            HohenheimMicrocopy.ALERT.of("storage_answers_body").withArg("source", source.label())
                                .withArg("host", host)));
                    continue;
                }
                StorageDevice gone = named.get(subject);
                Microcopy label = gone != null ? gone.label() : Microcopy.literal(subject);
                // A drive of a disk pool, a part of one or a drive's filesystem, that goes: its pool's own alert names
                // it, once. A drive out of use that goes was expected to: nothing is said.
                boolean pooled = gone != null && (spoken.covers(gone) || spoken.driveOf(gone)
                    || SystemMirror.covers(mirror, gone) || gone.reason() == NotKnown.OUT_OF_USE);
                latches.forget(subject, Alerts.about(HostModel.MODEL_ID, id + "/" + subject), pooled ? null
                    : () -> new HostAlerts.Alarm(source.vanished(),
                        HohenheimMicrocopy.ALERT.of("storage_vanished_subject").withArg("device", label)
                            .withArg("host", host),
                        HohenheimMicrocopy.ALERT.of("storage_vanished_body").withArg("source", source.label())
                            .withArg("host", host)));
            }
        }
    }

    /**
     * Moves one device's latch to the state judged now; leaving trouble judged by another rule than the trouble was
     * ({@link StorageHealthSource#recovers}) is stored and announces nothing.
     */
    private static void judge(HostAlerts.@NonNull Latches latches, @NonNull String host, @NonNull Object id,
                              @NonNull StorageDevice device, @Nullable StorageDevice before) {
        StorageHealthSource source = StorageHealthSources.REGISTRY.get(device.source());
        if (source == null) {
            return;
        }
        Microcopy body = HohenheimMicrocopy.ALERT.of("storage_change_body").withArg("words", device.words())
            .withArg("host", host);
        latches.judge(device.key(), device.state(), StorageHealth::ofToken,
            Alerts.about(HostModel.MODEL_ID, id + "/" + device.key()),
            () -> new HostAlerts.Alarm(source.troubled(), HohenheimMicrocopy.ALERT.of("storage_trouble_subject")
                .withArg("device", device.label()).withArg("host", host).withArg("state", device.state().label()),
                body),
            !source.recovers(device, before) ? null : () -> new HostAlerts.Alarm(source.recovered(),
                HohenheimMicrocopy.ALERT.of("storage_recovered_subject").withArg("device", device.label())
                    .withArg("host", host), body));
    }
}
