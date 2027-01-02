package be.elevenways.hohenheim.server.traffic;

import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.CardSpeed;
import be.elevenways.hohenheim.server.host.DiskFill;
import be.elevenways.hohenheim.server.host.DiskSpace;
import be.elevenways.hohenheim.server.host.DrivesOutOfUse;
import be.elevenways.hohenheim.server.host.DriveTemperature;
import be.elevenways.hohenheim.server.host.HostAlerts;
import be.elevenways.hohenheim.server.host.HostDisk;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.HostStorage;
import be.elevenways.hohenheim.server.host.LoopDirectIo;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.ProcessorBoost;
import be.elevenways.hohenheim.server.host.ServerCooling;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.host.ServerRecords;
import be.elevenways.hohenheim.server.host.MemoryGuard;
import be.elevenways.hohenheim.server.host.SshKeys;
import be.elevenways.hohenheim.server.host.SshPasswords;
import be.elevenways.hohenheim.server.host.SshPenalties;
import be.elevenways.hohenheim.server.host.SshRecording;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.StorageDevice;
import be.elevenways.hohenheim.server.host.StorageHealthSources;
import be.elevenways.hohenheim.server.host.ThermalSources;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import be.elevenways.zenit.common.text.Texts;
import be.elevenways.zenit.traffic.common.TrafficGranularity;
import be.elevenways.zenit.traffic.server.LevelTotals;
import be.elevenways.zenit.traffic.server.TrafficQuery;
import be.elevenways.zenit.traffic.server.TrafficStore;
import be.elevenways.zenit.traffic.server.TrafficEvidence;
import be.elevenways.zenit.traffic.server.TrafficTotals;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * THE rules of a server in trouble (board FO158, section D, and its drives' heat beside them), judged at each minute's
 * reading, stored beside it and alerted once on entering and once on leaving through the server's latches
 * ({@link HostAlerts}).
 *
 * AIDEV-NOTE: a sustained rule ENTERS on the kept minute levels (UsageCounting), never on one reading: each of the
 * window's minutes up to the reading's own must hold a level over the line, so a missed sweep is a gap that starts the
 * window again. It STAYS while the readings follow each other without a gap and the reading is not under its leaving
 * line, which lies a margin under the entering one so a value hovering at a line does not alert at every crossing.
 * Between the two lines with nothing to continue (after a gap, or before a window filled), the rule is undecided: its
 * latch is left as it is, so an answer after a silence neither leaves nor enters again. A part of the reading that is
 * missing (df timed out, no sensor, no processor delta yet) keeps its rule's finding and latches as they are.
 *
 * AIDEV-NOTE: the app a sentence names is the one on the server the store kept using most in the minute before the
 * reading's; the sweep reads hosts first, so this minute's app readings come after.
 *
 * AIDEV-NOTE: the stored judgement is shown only while the reading it came with is one of now
 * (HostReadings.freshUsageOf): a server that stopped answering shows no old trouble as now.
 *
 * AIDEV-NOTE: a drive's heat is the storage reading's (HostStorage, SMART, read hourly by the reconcile sweep and at
 * each Check again), judged at each minute against the drive's own limit (DriveTemperature) into one finding per
 * server, as loud as its hottest drive. A drive enters the warning at DriveTemperature.NEAR (5) degrees under its
 * limit and the error at its limit; an error stays until the drive is under the warning line (limit minus 5) and then
 * stays a warning, and a warning stays until it is more than HEAT_MARGIN (5) under the warning line (under limit minus
 * 10):
 * a drive with a limit of 70 warns from 65, errs from 70, falls back to a warning at 64 and is clear at 59. The
 * latches alert when the finding enters and when it rises to an error, never when it falls back, and once when it
 * clears. A drive not read now (asleep, unread) keeps its heat and level as last read, and a stale or missing storage
 * reading keeps the finding as it is. A drive whose temperature was never read raises nothing. A scheduled check of a
 * pool's drive does not start on a drive this finding names, at either level (JoinedPoolChecks). Where the machine has
 * fans Hohenheim may set and none of them cools the drives, the finding says so instead of its advice to check the
 * case fans (board FO187 screen 2).
 * AIDEV-NOTE: a graphics card (a ThermalSources.Thing that is a device) is judged in the same finding by the same
 * lines, against its own limit, by its HELD figure (ServerCooling.ThingHeat#held): the farther under its limit of this
 * minute's reading and the one before, so one sample over its limit is no alert and minutes near it are. Its entry
 * names its thing and its device; the drives a pool check avoids are the entries without a thing.
 * AIDEV-NOTE: a machine's fans (ServerCooling) are settled before the judgement, so its two rules judge this minute:
 * a fan that turned and stands still is an error, and fans Hohenheim was told to set and could not are a warning
 * (they turn at full meanwhile where the machine's own unit took over). Both are judged on the record the machine is
 * driven through, and leave by themselves. So is its sshd (SshPenalties): a machine whose sshd may penalise an address
 * Hohenheim never bans (its helper refused, or sshd exempts another list) is a warning until it exempts them. So is
 * its memory guard (MemoryGuard) where it should run and cannot, and an sshd that should refuse every password and is
 * not known to (SshPasswords).
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class UsageTrouble {

    /** The capabilities key the findings are stored under, beside the reading ({@link HostReadings#USAGE_KEY}). */
    public static final String KEY = "trouble";

    /** How long memory must stay short before it is said. */
    public static final Duration MEMORY_WINDOW = Duration.ofMinutes(15);

    /** Points of free memory over its line memory must reach again to leave: 15% free. */
    static final int MEMORY_MARGIN = 5;

    /**
     * The share of the last minute in which some work stood waiting for memory ({@code /proc/pressure/memory}, some
     * avg60) at or above which a server short of available memory is short of it: a tenth of every minute lost to
     * reclaim and swap-in is work slowed, while a passing reclaim averages far below it.
     */
    static final int MEMORY_PRESSURE_PERCENT = 10;

    /** The share of waiting for memory under which a server said short of it has memory to spare again. */
    static final int MEMORY_PRESSURE_CALM_PERCENT = 5;

    /**
     * The share of the last minute work waited for memory at or above which a short server is said at once, without
     * {@link #MEMORY_WINDOW}: Kumulus stood still at 68% and more on 2026-12-29, an ordinary busy minute is under 10%.
     */
    static final int MEMORY_STANDSTILL_PERCENT = 50;

    /** How long the processor must stay busy before it is said. */
    public static final Duration PROCESSOR_WINDOW = Duration.ofMinutes(30);

    /** The share of every core busy above which the processor counts as busy. */
    public static final int PROCESSOR_PERCENT = 90;

    /** The share of every core busy below which a busy processor is calm again. */
    public static final int PROCESSOR_CALM_PERCENT = 80;

    /** How long a sensor must stay at its own limit before it is said; its critical limit is said at once. */
    public static final Duration HEAT_WINDOW = Duration.ofMinutes(10);

    /** Degrees under the limit it was said at a sensor must fall to have cooled down. */
    static final double HEAT_MARGIN = 5;

    /** What a disk's growth is measured over. */
    static final Duration GROWTH_SPAN = Duration.ofDays(7);

    /** How far a disk's full date may lie at its growth's pace to be said; further is no date. */
    static final Duration FULL_HORIZON = Duration.ofDays(365);

    /** The judged state of a rule other than a disk's ({@link DiskFill}): a severity, or none. */
    public enum Strain implements HostAlerts.Judged {

        CLEAR(null),
        WARNING(AttentionSeverity.WARNING),
        ERROR(AttentionSeverity.ERROR);

        private final @Nullable AttentionSeverity severity;

        Strain(@Nullable AttentionSeverity severity) {
            this.severity = severity;
        }

        @Override
        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }

        @Override
        public @Nullable AttentionSeverity severity() {
            return this.severity;
        }

        /** @return the member a stored token names; one this build does not know fails closed as an error */
        public static @NonNull Strain ofToken(@NonNull String token) {
            Strain known = StoredEnum.fromStored(values(), Strain::token, token, "strain", "a server's alert");
            return known != null ? known : ERROR;
        }
    }

    /**
     * What one reading was judged in.
     *
     * @param found     what the server is in trouble by now
     * @param kept      the rules whose latches stay as they are: undecided, or their part of the reading missing
     * @param elsewhere the latch subjects this reading leaves to the machine's own record ({@link #judge}): a mount or
     *                  the drives that record reads now, neither in trouble nor clear here, their latch here forgotten
     *                  without a word
     */
    public record Judgement(@NonNull List<Finding> found, @NonNull Set<Rule> kept, @NonNull Set<String> elsewhere) {

        public Judgement {
            found = List.copyOf(found);
            kept = Set.copyOf(kept);
            elsewhere = Set.copyOf(elsewhere);
        }
    }
    /** The rules, each with its latch subject, its glyph and the events it alerts by. */
    public enum Rule {

        DISK(HostAlerts.DISK, "hard-drive", NotificationEvents.DISK_FULL, NotificationEvents.DISK_ROOM),
        MEMORY("memory", "memory", NotificationEvents.MEMORY_SHORT, NotificationEvents.MEMORY_ROOM),
        PROCESSOR("processor", "microchip", NotificationEvents.PROCESSOR_BUSY, NotificationEvents.PROCESSOR_CALM),
        TEMPERATURE("temperature", "gauge-high", NotificationEvents.TOO_HOT, NotificationEvents.COOLED),
        DRIVE_HEAT("drive_heat", "gauge-high", NotificationEvents.TOO_HOT, NotificationEvents.COOLED),
        FAN_STILL("fan_still", "gauge-high", NotificationEvents.FAN_STILL, NotificationEvents.FAN_TURNS),
        FANS_UNSET("fans_unset", "gauge-high", NotificationEvents.FANS_UNSET, NotificationEvents.FANS_SET),
        SSH_PENALTIES("ssh_penalties", "shield-halved", NotificationEvents.SSH_PENALTIES_UNSET,
            NotificationEvents.SSH_PENALTIES_SET),
        SSH_PASSWORDS("ssh_passwords", "key", NotificationEvents.SSH_PASSWORDS_OPEN,
            NotificationEvents.SSH_PASSWORDS_CLOSED),
        MEMORY_GUARD("memory_guard", "shield-halved", NotificationEvents.MEMORY_GUARD_FAILED,
            NotificationEvents.MEMORY_GUARD_RUNS);

        private final @NonNull String token;
        private final @NonNull String icon;
        private final @NonNull NotificationEvents entered;
        private final @NonNull NotificationEvents cleared;

        Rule(@NonNull String token, @NonNull String icon, @NonNull NotificationEvents entered,
             @NonNull NotificationEvents cleared) {
            this.token = token;
            this.icon = icon;
            this.entered = entered;
            this.cleared = cleared;
        }

        /** @return the stored token */
        public @NonNull String token() {
            return this.token;
        }

        /** @return the glyph its attention line wears */
        public @NonNull String icon() {
            return this.icon;
        }

        /** @return the latch subject: a disk's is {@code disk:<mount>}, every other the rule's token */
        public @NonNull String subject(@NonNull String mount) {
            return this == DISK ? this.token + ":" + mount : this.token;
        }

        /** @return the state a stored token names under this rule */
        public HostAlerts.@NonNull Judged state(@NonNull String token) {
            return this == DISK ? DiskFill.ofToken(token) : Strain.ofToken(token);
        }

        /** @return the rule a stored token names, null for one this build does not know */
        static @Nullable Rule ofToken(@Nullable Object token) {
            return StoredEnum.fromStored(values(), rule -> rule.token, Texts.stringOrNull(token),
                "usage alert rule", "a usage alert");
        }
    }

    /**
     * One rule a server is in trouble by.
     *
     * @param mount   the filesystem's mount for a disk, empty for every other rule
     * @param state   the stored token of its state ({@link Rule#state})
     * @param since   when it started: the first minute of its window, or the reading that crossed a line at once
     * @param figures what its sentence says, as stored
     */
    public record Finding(@NonNull Rule rule, @NonNull String mount, @NonNull String state, @NonNull Instant since,
                          @NonNull Map<String, Object> figures) {

        public Finding {
            figures = Map.copyOf(figures);
        }

        /** @return how loud it is */
        public @NonNull AttentionSeverity severity() {
            return Objects.requireNonNullElse(this.rule.state(this.state).severity(), AttentionSeverity.WARNING);
        }

        /** @return its latch subject */
        public @NonNull String subject() {
            return this.rule.subject(this.mount);
        }

        @NonNull Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("rule", this.rule.token());
            map.put("mount", this.mount);
            map.put("state", this.state);
            map.put("since", this.since.toString());
            map.put("figures", this.figures);
            return map;
        }

        static @Nullable Finding fromMap(@NonNull Map<?, ?> map) {
            Rule rule = Rule.ofToken(map.get("rule"));
            Instant since = instant(map.get("since"));
            if (rule == null || since == null || !(map.get("state") instanceof String state)) {
                return null;
            }
            Map<String, Object> figures = new HashMap<>();
            if (map.get("figures") instanceof Map<?, ?> stored) {
                stored.forEach((key, value) -> {
                    if (value != null) {
                        figures.put(String.valueOf(key), value);
                    }
                });
            }
            return new Finding(rule, Objects.toString(map.get("mount"), ""), state, since, figures);
        }

        long whole(@NonNull String key) {
            return this.figures.get(key) instanceof Number number ? number.longValue() : 0;
        }

        double decimal(@NonNull String key) {
            return this.figures.get(key) instanceof Number number ? number.doubleValue() : 0;
        }

        @Nullable Long wholeOrNull(@NonNull String key) {
            return this.figures.get(key) instanceof Number number ? number.longValue() : null;
        }

        @Nullable String text(@NonNull String key) {
            return this.figures.get(key) instanceof String text ? text : null;
        }
    }

    private UsageTrouble() {
    }

    /**
     * Keeps the server's minute reading (UsageCounting), records it on the server as stored now, judges it, records the
     * judgement, saves the row and moves its latches, alerting once each way.
     *
     * AIDEV-NOTE: settling asks the machine again (its drives, fans, boost, cards and sshd), seconds to a minute in
     * all, so it settles on a copy of its own and only what it found goes on the record as it stands afterwards
     * (ServerRecords.Pass): a check or a setting stored during those asks stays.
     *
     * @return the reading as kept, null when the server went meanwhile
     */
    public static HostReadings.@Nullable Usage settle(int serverId, HostReadings.@NonNull Reading reading,
                                                      @NonNull Instant at) {
        HostReadings.Usage usage = UsageCounting.observe(serverId, reading, at);
        ServerRecords.Pass found = ServerRecords.Pass.over(serverId);
        ServerRecords.Pass pass = found != null && PrivilegedHelperCheck.seen(found.copy(), reading.helper())
            ? ServerRecords.Pass.over(serverId) : found;
        if (pass == null) {
            return null;
        }
        Row server = pass.copy();
        // The drives out of use: asked whether they sleep, which wakes none, and stopped where they spin. One server's
        // look that fails never stops its minute.
        try {
            DrivesOutOfUse.look(server, at);
        } catch (RuntimeException unlooked) {
            Blast.log("DRIVES OUT OF USE: could not look at the drives of", server.get(HostModel.NAME), "-", unlooked);
        }
        ServerCooling.settle(server, reading, at);
        ProcessorBoost.settle(server, reading, at);
        CardSpeed.settle(server, reading, at);
        // Its storage roots in a loop file put on direct I/O where this minute found one cached; never stops the minute.
        try {
            LoopDirectIo.settle(server, reading, at);
        } catch (RuntimeException unsettled) {
            Blast.log("LOOP FILES: could not settle those of", server.get(HostModel.NAME), "-", unsettled);
        }
        settlePenalties(server, at);
        // Its sshd made to refuse every password it asks for, where due; never stops the minute.
        settlePasswords(server, at);
        settleKeys(server, at);
        settleRecording(server, at);
        settleGuard(server, at);
        AtomicReference<Judgement> judged = new AtomicReference<>();
        List<Finding> before = new ArrayList<>();
        Row saved = ServerRecords.change(serverId, stored -> {
            pass.putOn(stored, at);
            judged.set(judge(stored, usage));
            before.addAll(storedOf(stored));
            HostReadings.record(stored, reading.memory(), at);
            HostReadings.record(stored, usage);
            record(stored, judged.get().found(), at);
        });
        if (saved == null) {
            return null;
        }
        alert(saved, judged.get(), usage, before);
        return usage;
    }

    /**
     * What {@link #settle} does that needs no reading (sshd's penalties and passwords, the memory guard), for a
     * Hohenheim that reads no server every minute (KeepSshPenalties): told where due, its answer recorded, judged and
     * alerted; every other finding stays as stored.
     *
     * AIDEV-NOTE: an ask is a shell call of up to minutes, so its answer goes on the record as it stands after it.
     */
    public static void settleUnread(int serverId, @NonNull Instant at) {
        ServerRecords.Pass pass = ServerRecords.Pass.over(serverId);
        if (pass == null) {
            return;
        }
        SshPenalties.State penalties = SshPenalties.stateOf(pass.copy());
        SshPasswords.State passwords = SshPasswords.stateOf(pass.copy());
        MemoryGuard.State guard = MemoryGuard.stateOf(pass.copy());
        settlePenalties(pass.copy(), at);
        settlePasswords(pass.copy(), at);
        settleGuard(pass.copy(), at);
        Object keys = SshKeys.stateOf(pass.copy());
        settleKeys(pass.copy(), at);
        settleRecording(pass.copy(), at);
        if (Objects.equals(penalties, SshPenalties.stateOf(pass.copy()))
                && Objects.equals(passwords, SshPasswords.stateOf(pass.copy()))
                && Objects.equals(guard, MemoryGuard.stateOf(pass.copy()))
                && Objects.equals(keys, SshKeys.stateOf(pass.copy()))) {
            return;
        }
        List<Finding> before = new ArrayList<>();
        List<Finding> unread = new ArrayList<>();
        Row saved = ServerRecords.change(serverId, stored -> {
            pass.putOn(stored, at);
            before.addAll(storedOf(stored));
            judgeSsh(stored, unread);
            judgePasswords(stored, unread);
            judgeGuard(stored, at, unread);
            List<Finding> found = new ArrayList<>(unread);
            before.stream().filter(other -> !UNREAD_RULES.contains(other.rule())).forEach(found::add);
            record(stored, found, at);
        });
        if (saved != null) {
            for (Rule rule : UNREAD_RULES) {
                moveLatch(HostAlerts.of(saved), rule, unread.stream().filter(one -> one.rule() == rule).findFirst()
                    .orElse(null), before, saved, at);
            }
        }
    }

    /** What no reading measures, so it is settled and said under every Hohenheim: a server's own sshd, its memory guard. */
    private static final List<Rule> UNREAD_RULES = List.of(Rule.SSH_PENALTIES, Rule.SSH_PASSWORDS, Rule.MEMORY_GUARD);

    /** Tells its sshd the addresses never banned, where due; one that cannot be told never stops the minute. */
    private static void settlePenalties(@NonNull Row server, @NonNull Instant at) {
        try {
            SshPenalties.settle(server, at);
        } catch (RuntimeException untold) {
            Blast.log("SSH PENALTIES: could not settle the sshd of", server.get(HostModel.NAME), "-", untold);
        }
    }

    /** Tells its memory guard the apps, and tells on what it did; one that cannot be asked never stops the minute. */
    private static void settleGuard(@NonNull Row server, @NonNull Instant at) {
        try {
            MemoryGuard.settle(server, at);
        } catch (RuntimeException unasked) {
            Blast.log("MEMORY GUARD: could not settle", server.get(HostModel.NAME), "-", unasked);
        }
    }

    /** Reads which keys open which account, where due; a machine that does not say never stops the minute. */
    private static void settleKeys(@NonNull Row server, @NonNull Instant at) {
        try {
            SshKeys.settle(server, at);
        } catch (RuntimeException unread) {
            Blast.log("SSH KEYS: could not read those of", server.get(HostModel.NAME), "-", unread);
        }
    }

    /** Keeps the recording of what is started after an SSH sign-in as it was chosen; its trouble never stops the minute. */
    private static void settleRecording(@NonNull Row server, @NonNull Instant at) {
        try {
            SshRecording.settle(server, at);
        } catch (RuntimeException unasked) {
            Blast.log("SSH RECORDING: could not settle", server.get(HostModel.NAME), "-", unasked);
        }
    }

    private static void settlePasswords(@NonNull Row server, @NonNull Instant at) {
        try {
            SshPasswords.settle(server, at);
        } catch (RuntimeException untold) {
            Blast.log("SSH PASSWORDS: could not settle the sshd of", server.get(HostModel.NAME), "-", untold);
        }
    }

    /** @return what the server is in trouble by now, judged from its reading, its kept levels and its last judgement */
    public static @NonNull Judgement judge(@NonNull Row server, HostReadings.@NonNull Usage usage) {
        Instant at = usage.measuredAt();
        Instant minute = at.truncatedTo(ChronoUnit.MINUTES);
        int serverId = server.get(HostModel.ID);
        // A reading continues the one before it when that one was of this minute or the one before: a minute without
        // a reading is a gap, as it is in the kept levels a window is judged on.
        HostReadings.Usage previous = HostReadings.usageOf(server);
        boolean continuing = previous != null && previous.measuredAt().isBefore(at)
            && !previous.measuredAt().truncatedTo(ChronoUnit.MINUTES).isBefore(minute.minus(Duration.ofMinutes(1)));
        Map<String, Finding> stored = new LinkedHashMap<>();
        for (Finding finding : storedOf(server)) {
            stored.put(finding.subject(), finding);
        }
        Map<String, Finding> before = continuing ? stored : Map.of();
        List<Finding> found = new ArrayList<>();
        Set<Rule> kept = EnumSet.noneOf(Rule.class);
        Map<Boolean, NavigableMap<Instant, TrafficTotals>> read = new HashMap<>(1);
        Supplier<NavigableMap<Instant, TrafficTotals>> minutes =
            () -> read.computeIfAbsent(true, ignored -> minutes(serverId, at));

        // AIDEV-NOTE: memory, the processor and its heat are the MACHINE's, read alike through each of its records
        // (its Docker and its Incus record): judged only on the record it is driven through
        // (ServerMachines#shellRecord), so one machine never tells one shortage twice. Another record of it holds none
        // of these findings. Its filesystems and drives are read through every record too: another record leaves a
        // mount or a drive to the machine's own record where that record's reading of now holds it, and judges it
        // itself where that reading is old or missing, so what nobody reads now is never dropped.
        Row through = ServerMachines.shellRecord(ServerMachines.recordsOf(server));
        boolean machine = through == null || Objects.equals(through.get(HostModel.ID), server.get(HostModel.ID));
        Row own = machine ? null : through;
        Set<String> elsewhere = new HashSet<>();
        Set<String> ownMounts = own == null ? Set.of() : mountsReadNow(own, at);

        if (usage.filesystems().isEmpty()) {
            keep(Rule.DISK, stored, found, kept);
        }
        for (HostReadings.Filesystem filesystem : usage.filesystems()) {
            if (ownMounts.contains(filesystem.mount())) {
                elsewhere.add(Rule.DISK.subject(filesystem.mount()));
                continue;
            }
            String subject = Rule.DISK.subject(filesystem.mount());
            Finding was = stored.get(subject);
            DiskFill fill = DiskFill.of(filesystem.usedBytes(), filesystem.sizeBytes(),
                was == null ? null : DiskFill.ofToken(was.state()));
            if (fill.severity() == null) {
                continue;
            }
            Map<String, Object> figures = new HashMap<>();
            figures.put("used", filesystem.usedBytes());
            figures.put("size", filesystem.sizeBytes());
            growth(figures, serverId, filesystem, at);
            found.add(new Finding(Rule.DISK, filesystem.mount(), fill.token(), since(before, subject, at), figures));
        }

        if (machine) {
            judgeMemory(server, usage, before, stored, found, kept, minutes);
        }

        Double cores = usage.processorCores();
        if (machine && (cores == null || usage.cores() <= 0)) {
            keep(Rule.PROCESSOR, stored, found, kept);
        } else if (machine) {
            Predicate<Double> busy = busyCores -> busyCores * 100 > (double) usage.cores() * PROCESSOR_PERCENT;
            Instant since = course(Rule.PROCESSOR, before.get(Rule.PROCESSOR.subject("")), busy.test(cores),
                cores * 100 < (double) usage.cores() * PROCESSOR_CALM_PERCENT,
                () -> sustained(minutes.get(), at, PROCESSOR_WINDOW, UsageLevel.PROCESSOR, busy),
                minute.minus(PROCESSOR_WINDOW), kept);
            if (since != null) {
                Map<String, Object> figures = new HashMap<>();
                figures.put("busy", cores);
                figures.put("cores", usage.cores());
                busiest(figures, serverId, at, true);
                found.add(new Finding(Rule.PROCESSOR, "", Strain.WARNING.token(), since, figures));
            }
        }

        Double celsius = usage.temperature();
        Double highest = usage.temperatureHighest();
        Double critical = usage.temperatureCritical();
        if (machine && (celsius == null || highest == null && critical == null)) {
            keep(Rule.TEMPERATURE, stored, found, kept);
        } else if (machine) {
            Finding was = before.get(Rule.TEMPERATURE.subject(""));
            boolean criticalNow = critical != null && celsius >= critical;
            boolean errorStays = was != null && Strain.ofToken(was.state()) == Strain.ERROR && critical != null
                && celsius >= critical - HEAT_MARGIN;
            Double line = highest != null ? highest : critical;
            Instant since = criticalNow ? (was != null ? was.since() : at)
                : course(Rule.TEMPERATURE, was, highest != null && celsius >= highest, celsius < line - HEAT_MARGIN,
                    () -> sustained(minutes.get(), at, HEAT_WINDOW, UsageLevel.TEMPERATURE, level -> level >= line),
                    minute.minus(HEAT_WINDOW), kept);
            if (since != null) {
                boolean error = criticalNow || errorStays;
                found.add(new Finding(Rule.TEMPERATURE, "", (error ? Strain.ERROR : Strain.WARNING).token(), since,
                    Map.of("celsius", celsius, "limit", error ? critical : line)));
            }
        }
        judgeDrives(server, own, at, stored, found, kept, elsewhere);
        judgeCooling(server, at, found);
        judgeSsh(server, found);
        judgePasswords(server, found);
        if (machine) {
            judgeGuard(server, at, found);
        }
        return new Judgement(found, kept, elsewhere);
    }

    /**
     * @param at the moment of the reading being judged
     * @return the mounts the record's reading of {@code at} holds (one younger than {@link HostReadings#LAST_READ});
     *         none for an older reading or none
     */
    private static @NonNull Set<String> mountsReadNow(@NonNull Row record, @NonNull Instant at) {
        HostReadings.Usage usage = HostReadings.usageOf(record);
        Set<String> mounts = new HashSet<>();
        if (usage != null && usage.measuredAt().isAfter(at.minus(HostReadings.LAST_READ))) {
            usage.filesystems().forEach(filesystem -> mounts.add(filesystem.mount()));
        }
        return mounts;
    }

    /**
     * Judges the machine's memory: short when less than the low share is available AND, where the kernel says it
     * ({@code /proc/pressure/memory}), work waits for memory ({@link #MEMORY_PRESSURE_PERCENT}), both over the whole
     * window; where it does not say it, available memory alone, as that is all that is established. A server that is
     * short is said at once when it stood still for half of the last minute, or when work waits and its swap is full.
     *
     * AIDEV-NOTE: swap's fill is never a shortage by itself: pages put out in a peak stay in swap while nothing needs
     * them back (Gobelijn 2026-12-20: swap 9 of 15 GB full after a night's reindex, 41 GB available, no waiting). The
     * pressure the kernel counts is the whole machine's, an app stalling at its own memory limit included: with plenty
     * available that app is short, not the machine.
     */
    private static void judgeMemory(@NonNull Row server, HostReadings.@NonNull Usage usage,
                                    @NonNull Map<String, Finding> before, @NonNull Map<String, Finding> stored,
                                    @NonNull List<Finding> found, @NonNull Set<Rule> kept,
                                    @NonNull Supplier<NavigableMap<Instant, TrafficTotals>> minutes) {
        long total = usage.totalBytes();
        if (total <= 0) {
            keep(Rule.MEMORY, stored, found, kept);
            return;
        }
        Instant at = usage.measuredAt();
        int low = HohenheimSettings.positiveOrDefault(HohenheimSettings.Capacity.HOST_MEMORY_LOW_PERCENT);
        Double waiting = usage.waitingMemory();
        Predicate<Double> availableShort = used -> (total - used) * 100 < (double) total * low;
        Predicate<Double> pressed = share -> share * 100 >= MEMORY_PRESSURE_PERCENT;
        boolean availableNow = availableShort.test((double) usage.usedBytes());
        boolean availableNear = (total - usage.usedBytes()) * 100 < (double) total * (low + MEMORY_MARGIN);
        boolean pressedNow = waiting == null || pressed.test(waiting);
        boolean pressedNear = waiting == null || waiting * 100 >= MEMORY_PRESSURE_CALM_PERCENT;
        Finding was = before.get(Rule.MEMORY.subject(""));
        int swapShare = HohenheimSettings.positiveOrDefault(HohenheimSettings.Capacity.HOST_SWAP_FULL_PERCENT);
        long swapTotal = usage.swapTotalBytes();
        boolean swapFull = swapTotal > 0 && usage.swapUsedBytes() * 100 >= (double) swapTotal * swapShare;
        Instant since = null;
        if (was != null && availableNear && pressedNear) {
            since = was.since();
        } else if (availableNow && waiting != null
                && (waiting * 100 >= MEMORY_STANDSTILL_PERCENT || pressedNow && swapFull)) {
            // The kernel's share is of the minute before the reading.
            since = at.minus(Duration.ofMinutes(1));
        } else if (availableNow && pressedNow
                && sustained(minutes.get(), at, MEMORY_WINDOW, UsageLevel.MEMORY_USED, availableShort)
                && (waiting == null
                    || sustained(minutes.get(), at, MEMORY_WINDOW, UsageLevel.WAITING_MEMORY, pressed))) {
            since = at.truncatedTo(ChronoUnit.MINUTES).minus(MEMORY_WINDOW);
        }
        if (since == null) {
            if (was == null && availableNear && pressedNear) {
                kept.add(Rule.MEMORY);
            }
            return;
        }
        Map<String, Object> figures = new HashMap<>();
        figures.put("low", availableNow ? low : low + MEMORY_MARGIN);
        figures.put("available", usage.availableBytes());
        figures.put("total", total);
        figures.put("swap_used", usage.swapUsedBytes());
        figures.put("swap_total", swapTotal);
        figures.put("swap_full", swapFull);
        if (waiting != null) {
            figures.put("waiting", waiting);
        }
        busiest(figures, server.get(HostModel.ID), at, false);
        found.add(new Finding(Rule.MEMORY, "", Strain.WARNING.token(), since, figures));
    }

    /**
     * Judges the server's drives against their own limits, from its storage reading, and its graphics cards by their
     * held figures, from the cooling state this minute settled on it, into one finding. What this minute did not read
     * (the drives of a stale storage reading, the cards of a record no minute settled) is kept as it was said; a drive
     * the machine's own record judges from its fresh storage reading is that record's to say.
     *
     * AIDEV-NOTE: a storage reading's freshness is HostStorage's own bound on the wall clock (the hourly reading), the
     * same that decides whether this record's drives are read at all, never the minute reading's time.
     *
     * @param own       the record the server's machine is driven through, null where that is the server or none
     * @param elsewhere gains the drives' subject when every drive this record said hot is now the own record's
     */
    private static void judgeDrives(@NonNull Row server, @Nullable Row own, @NonNull Instant at,
                                    @NonNull Map<String, Finding> stored, @NonNull List<Finding> found,
                                    @NonNull Set<Rule> kept, @NonNull Set<String> elsewhere) {
        HostStorage.Reading storage = HostStorage.storedOf(server);
        boolean drivesRead = storage != null && storage.fresh();
        ServerCooling.State cooling = ServerCooling.stateOf(server);
        boolean cardsRead = cooling != null && !cooling.at().isBefore(at);
        if (!drivesRead && !cardsRead) {
            keep(Rule.DRIVE_HEAT, stored, found, kept);
            return;
        }
        Finding was = stored.get(Rule.DRIVE_HEAT.subject(""));
        Map<String, Map<?, ?>> said = new LinkedHashMap<>();
        for (Map<?, ?> entry : drivesOf(was)) {
            said.put(heatKey(entry.get("thing"), entry.get("name")), entry);
        }
        List<Map<String, Object>> hot = new ArrayList<>();
        boolean handedOver = false;
        if (drivesRead) {
            HostStorage.Reading ownStorage = own == null ? null : HostStorage.storedOf(own);
            Set<String> ownDrives = new HashSet<>();
            if (ownStorage != null && ownStorage.fresh()) {
                for (StorageDevice device : ownStorage.devices()) {
                    if (judgesHeat(device)) {
                        ownDrives.add(device.name());
                    }
                }
            }
            for (StorageDevice device : storage.devices()) {
                if (!judgesHeat(device)) {
                    // A drive out of use is left alone: its heat as last read is no trouble of the server's.
                    continue;
                }
                Map<?, ?> wasSaid = said.remove(heatKey(null, device.name()));
                if (ownDrives.contains(device.name())) {
                    // The machine's own record reads it now and says it there.
                    handedOver |= wasSaid != null;
                    continue;
                }
                judgeHeat(hot, null, device.name(), device.temperature(), wasSaid);
            }
        }
        if (cardsRead) {
            for (ServerCooling.ThingHeat thing : cooling.things()) {
                if (!thing.thing().device()) {
                    continue;
                }
                String name = Objects.requireNonNullElse(thing.device(), thing.thing().token());
                if (thing.asleep()) {
                    // It makes no heat: what was said of it is over, and nothing of it is judged until it wakes.
                    said.remove(heatKey(thing.thing().token(), name));
                    continue;
                }
                if (thing.limit() == null) {
                    continue;
                }
                ServerCooling.Followed held = thing.held();
                judgeHeat(hot, thing.thing().token(), name, held == null ? null
                    : new DriveTemperature(held.celsius(), held.limit(), true, false),
                    said.remove(heatKey(thing.thing().token(), name)));
            }
        }
        for (Map<?, ?> entry : said.values()) {
            boolean card = entry.get("thing") != null;
            if (card && cardsRead) {
                // A card this minute read no figure of (its sensor gone, its limit unstated) is as last said: absence
                // never cools it.
                judgeHeat(hot, String.valueOf(entry.get("thing")), String.valueOf(entry.get("name")), null, entry);
            } else if (card ? !cardsRead : !drivesRead) {
                Map<String, Object> as = new LinkedHashMap<>();
                entry.forEach((key, value) -> as.put(String.valueOf(key), value));
                hot.add(as);
            }
        }
        if (hot.isEmpty() && handedOver) {
            elsewhere.add(Rule.DRIVE_HEAT.subject(""));
        }
        if (!hot.isEmpty()) {
            Strain loudest = hot.stream().anyMatch(entry -> levelOf(entry) == Strain.ERROR) ? Strain.ERROR
                : Strain.WARNING;
            Map<String, Object> figures = new HashMap<>();
            figures.put("drives", hot);
            Integer unfollowed = ServerCooling.unfollowedFans(server);
            if (unfollowed != null) {
                figures.put("unfollowed", unfollowed);
            }
            boolean drive = hot.stream().anyMatch(entry -> entry.get("thing") == null);
            found.add(new Finding(Rule.DRIVE_HEAT, "", loudest.token(), was != null ? was.since()
                : drive && drivesRead ? Objects.requireNonNullElse(storage.measuredAt(), at) : at, figures));
        }
    }

    /** @return whether a drive's heat is judged: one SMART reads by its name, not out of use */
    private static boolean judgesHeat(@NonNull StorageDevice device) {
        return device.source().equals(StorageHealthSources.SMART.id()) && device.name() != null
            && device.reason() != StorageDevice.NotKnown.OUT_OF_USE;
    }

    /**
     * Judges one drive or card against its own limit into {@code hot}: at its limit an error, which stays until it is
     * under the warning line; within {@link DriveTemperature#NEAR} a warning, which stays until it is
     * {@link #HEAT_MARGIN} under that line; not read now (null), as it was last said, never cooled by absence.
     *
     * @param thing  the thing's token of a card, null for a drive
     * @param before its entry as the finding said it, null for none
     */
    private static void judgeHeat(@NonNull List<Map<String, Object>> hot, @Nullable String thing, @NonNull String name,
                                  @Nullable DriveTemperature now, @Nullable Map<?, ?> before) {
        DriveTemperature temperature = now;
        Strain level;
        if (temperature == null) {
            temperature = before == null ? null : DriveTemperature.fromStored(before);
            level = temperature == null ? Strain.CLEAR : levelOf(before);
        } else {
            Strain previous = before == null ? Strain.CLEAR : levelOf(before);
            level = temperature.atLimit() || previous == Strain.ERROR && !temperature.cooled(DriveTemperature.NEAR)
                ? Strain.ERROR
                : temperature.near(DriveTemperature.NEAR) || previous != Strain.CLEAR
                    && !temperature.cooled(DriveTemperature.NEAR + HEAT_MARGIN) ? Strain.WARNING : Strain.CLEAR;
        }
        if (temperature != null && level != Strain.CLEAR) {
            hot.add(heatEntry(thing, name, temperature, now == null, level));
        }
    }

    /** @return the key a drive's or a card's entry is known by in the finding */
    private static @NonNull String heatKey(@Nullable Object thing, @Nullable Object name) {
        return (thing == null ? "" : thing) + " " + name;
    }

    /**
     * Judges the fans of the machine the server is driven through, from the state ServerCooling settled this minute:
     * each fan that turned and stands still, and the fans Hohenheim could not set. A record the machine is not
     * driven through holds no state of this minute and is judged in neither.
     */
    private static void judgeCooling(@NonNull Row server, @NonNull Instant at, @NonNull List<Finding> found) {
        ServerCooling.State state = ServerCooling.stateOf(server);
        if (state == null || state.at().isBefore(at)) {
            return;
        }
        Map<Integer, ServerCooling.FanCools> chosen = ServerCooling.chosenOf(server);
        List<Map<String, Object>> still = new ArrayList<>();
        Instant stillSince = null;
        for (ServerCooling.Connector connector : state.fans()) {
            if (!connector.still()) {
                continue;
            }
            Instant until = Objects.requireNonNull(connector.turnedAt());
            Map<String, Object> fan = new LinkedHashMap<>();
            fan.put("connector", connector.number());
            fan.put("rpm", connector.turnedRpm());
            fan.put("until", until.toString());
            fan.put("cools", chosen.getOrDefault(connector.number(), ServerCooling.MAINBOARD).token());
            still.add(fan);
            stillSince = stillSince == null || until.isBefore(stillSince) ? until : stillSince;
        }
        if (stillSince != null) {
            found.add(new Finding(Rule.FAN_STILL, "", Strain.ERROR.token(), stillSince, Map.of("fans", still)));
        }
        ServerCooling.Refusal refusal = state.refusal();
        if (refusal != null) {
            List<Integer> rpm = new ArrayList<>();
            boolean full = true;
            Set<String> cools = new LinkedHashSet<>();
            for (Integer number : refusal.connectors()) {
                ServerCooling.Connector connector = state.connector(number);
                rpm.add(connector == null || connector.rpm() == null ? 0 : connector.rpm());
                full &= connector != null && connector.full();
                cools.add(chosen.getOrDefault(number, ServerCooling.MAINBOARD).token());
            }
            Map<String, Object> figures = new HashMap<>();
            figures.put("connectors", refusal.connectors());
            figures.put("rpm", rpm);
            figures.put("full", full);
            figures.put("cools", cools.size() == 1 ? cools.iterator().next() : "both");
            if (refusal.words() != null) {
                figures.put("words", refusal.words());
            }
            if (state.chip() != null) {
                figures.put("chip", state.chip());
            }
            found.add(new Finding(Rule.FANS_UNSET, "", Strain.WARNING.token(), refusal.since(), figures));
        }
    }

    /** Judges the sshd of the machine the server is driven through, from the state SshPenalties keeps of it. */
    private static void judgeSsh(@NonNull Row server, @NonNull List<Finding> found) {
        SshPenalties.State state = SshPenalties.stateOf(server);
        if (state == null || !state.troubled()) {
            return;
        }
        Map<String, Object> figures = new HashMap<>();
        figures.put("exempt", state.exempt());
        figures.put("foreign", state.foreign());
        figures.put("count", state.wanted().size());
        if (state.refusal() != null) {
            figures.put("words", state.refusal().words());
        }
        found.add(new Finding(Rule.SSH_PENALTIES, "", Strain.WARNING.token(),
            Objects.requireNonNullElse(state.troubleSince(), state.at()), figures));
    }

    /** Judges whether sshd refuses every password where it should, from the state SshPasswords keeps of it. */
    private static void judgePasswords(@NonNull Row server, @NonNull List<Finding> found) {
        Instant since = SshPasswords.troubleOf(server);
        if (since == null) {
            return;
        }
        SshPasswords.State state = Objects.requireNonNull(SshPasswords.stateOf(server));
        found.add(new Finding(Rule.SSH_PASSWORDS, "", Strain.WARNING.token(), since, state.refusal() != null
            ? Map.of("words", state.refusal()) : Map.of("names", String.join(", ", state.people()))));
    }

    /** Judges the memory guard of the machine the server is driven through, from the state MemoryGuard keeps of it. */
    private static void judgeGuard(@NonNull Row server, @NonNull Instant at, @NonNull List<Finding> found) {
        MemoryGuard.State state = MemoryGuard.stateOf(server);
        // Switched off it need not run, also where the machine could not be told so yet.
        if (state != null && MemoryGuard.SWITCH.chosenOf(server).on() && state.troubled(at)
                && !PrivilegedHelperCheck.runsNone(server)) {
            found.add(new Finding(Rule.MEMORY_GUARD, "", Strain.WARNING.token(), Objects.requireNonNull(state.since()),
                state.refusal() == null ? Map.of() : Map.of("words", state.refusal())));
        }
    }

    /** @return the level a stored drive was said at; one stored before drives had levels fails closed as an error */
    private static @NonNull Strain levelOf(@NonNull Map<?, ?> drive) {
        return drive.get("level") instanceof String token ? Strain.ofToken(token) : Strain.ERROR;
    }

    /**
     * @return one hot drive or card as its finding stores it: its name (a drive's serial, a card's device), heat and
     *         level, whether it was not read now, and a card's thing
     */
    private static @NonNull Map<String, Object> heatEntry(@Nullable String thing, @NonNull String name,
                                                          @NonNull DriveTemperature heat, boolean unread,
                                                          @NonNull Strain level) {
        Map<String, Object> entry = new LinkedHashMap<>(heat.toMap());
        entry.put("name", name);
        entry.put("unread", unread);
        entry.put("level", level.token());
        if (thing != null) {
            entry.put("thing", thing);
        }
        return entry;
    }

    /** @return the drives a drive-heat finding names, as stored; none for no finding */
    private static @NonNull List<Map<?, ?>> drivesOf(@Nullable Finding finding) {
        List<Map<?, ?>> drives = new ArrayList<>();
        if (finding != null && finding.figures().get("drives") instanceof List<?> stored) {
            for (Object drive : stored) {
                if (drive instanceof Map<?, ?> entry && entry.get("name") != null) {
                    drives.add(entry);
                }
            }
        }
        return drives;
    }

    /**
     * @return the drives of the server at or close to their limit now, by name (a drive's serial), with their heat as
     *         last read: those its drive-heat finding names while its reading is one of now; none for cool drives
     */
    public static @NonNull Map<String, DriveTemperature> hotDrives(@NonNull Row server) {
        Map<String, DriveTemperature> hot = new LinkedHashMap<>();
        for (Finding finding : of(server, Rule.DRIVE_HEAT)) {
            for (Map<?, ?> drive : drivesOf(finding)) {
                if (drive.get("thing") != null) {
                    continue;
                }
                DriveTemperature heat = DriveTemperature.fromStored(drive);
                if (heat != null) {
                    hot.put(String.valueOf(drive.get("name")), heat);
                }
            }
        }
        return hot;
    }

    /** Records the findings on the row, stamped {@code at}, without saving it. */
    public static void record(@NonNull Row server, @NonNull List<Finding> found, @NonNull Instant at) {
        List<Map<String, Object>> stored = new ArrayList<>();
        for (Finding finding : found) {
            stored.add(finding.toMap());
        }
        HostPreflight.recordKeyed(server, Map.of(KEY, stored), at);
    }

    /**
     * @return what the server is in trouble by now: its stored findings while its reading is one of now, and its
     *         sshd's and memory guard's, which no reading measures, until the machine answers otherwise
     */
    public static @NonNull List<Finding> of(@NonNull Row server) {
        List<Finding> stored = storedOf(server);
        if (stored.isEmpty() || HostReadings.freshUsageOf(server) != null) {
            return stored;
        }
        return stored.stream()
            .filter(finding -> UNREAD_RULES.contains(finding.rule()) && SshPenalties.drives(server)).toList();
    }

    /** @return the server's findings of one rule now */
    public static @NonNull List<Finding> of(@NonNull Row server, @NonNull Rule rule) {
        List<Finding> found = new ArrayList<>();
        for (Finding finding : of(server)) {
            if (finding.rule() == rule) {
                found.add(finding);
            }
        }
        return found;
    }

    /**
     * Moves the server's latches to what it was judged in: one subject per filesystem read, memory, processor and
     * temperature; a rule the judgement kept stays as it is, and a filesystem no longer read is forgotten without a
     * word.
     *
     * @param before the findings the server held before this judgement, which a rule's leaving names
     */
    public static void alert(@NonNull Row server, @NonNull Judgement judgement, HostReadings.@NonNull Usage usage,
                             @NonNull List<Finding> before) {
        HostAlerts.Latches latches = HostAlerts.of(server);
        String about = Alerts.about(HostModel.MODEL_ID, server.get(HostModel.ID));
        Map<String, Finding> bySubject = new HashMap<>();
        for (Finding finding : judgement.found()) {
            bySubject.put(finding.subject(), finding);
        }
        Instant at = usage.measuredAt();
        if (!judgement.kept().contains(Rule.DISK)) {
            carryInstanceDisk(latches, server, usage, about);
            Map<Boolean, Map<String, Microcopy>> read = new HashMap<>(1);
            Supplier<Map<String, Microcopy>> names = () -> read.computeIfAbsent(true, ignored -> diskNames(server));
            Set<String> judged = new HashSet<>();
            for (HostReadings.Filesystem filesystem : usage.filesystems()) {
                if (judgement.elsewhere().contains(Rule.DISK.subject(filesystem.mount()))) {
                    // The machine's own record says it: a latch this record held of it goes without a word.
                    continue;
                }
                String subject = Rule.DISK.subject(filesystem.mount());
                judged.add(subject);
                Finding finding = bySubject.get(subject);
                DiskFill fill = finding == null ? DiskFill.ROOMY : DiskFill.ofToken(finding.state());
                latches.judge(subject, fill, DiskFill::ofToken, about,
                    finding == null ? null : () -> alarm(finding, server, names.get(), at),
                    () -> new HostAlerts.Alarm(Rule.DISK.cleared, HohenheimMicrocopy.ALERT.of("server_disk_room_subject")
                        .withArg("disk", diskWords(names.get(), filesystem.mount())).withArg("name", nameOf(server))
                        .withArg("percent", DiskFill.percentUsed(filesystem.usedBytes(), filesystem.sizeBytes())),
                        null));
            }
            for (String subject : latches.subjects(Rule.DISK.subject(""))) {
                if (!judged.contains(subject)) {
                    latches.forget(subject, about, null);
                }
            }
        }
        for (Rule rule : List.of(Rule.MEMORY, Rule.PROCESSOR, Rule.TEMPERATURE, Rule.DRIVE_HEAT, Rule.FAN_STILL,
                Rule.FANS_UNSET, Rule.SSH_PENALTIES, Rule.SSH_PASSWORDS, Rule.MEMORY_GUARD)) {
            if (judgement.kept().contains(rule)) {
                continue;
            }
            if (judgement.elsewhere().contains(rule.subject(""))) {
                // The machine's own record says it now: the latch this record held goes without a word.
                latches.forget(rule.subject(""), about, null);
                continue;
            }
            moveLatch(latches, rule, bySubject.get(rule.subject("")), before, server, at);
        }
    }

    /**
     * Moves the latch of a rule with one subject to its finding, alerting a real move.
     *
     * @param finding the rule's finding now, null for none
     * @param before  the findings the server held before, which the rule's leaving names
     */
    private static void moveLatch(HostAlerts.@NonNull Latches latches, @NonNull Rule rule, @Nullable Finding finding,
                                  @NonNull List<Finding> before, @NonNull Row server, @NonNull Instant at) {
        Finding held = before.stream().filter(was -> was.subject().equals(rule.subject(""))).findFirst().orElse(null);
        Strain strain = finding == null ? Strain.CLEAR : Strain.ofToken(finding.state());
        latches.judge(rule.subject(""), strain, Strain::ofToken, Alerts.about(HostModel.MODEL_ID,
                server.get(HostModel.ID)),
            finding == null ? null : () -> alarm(finding, server, Map.of(), at),
            () -> new HostAlerts.Alarm(rule.cleared, cleared(rule, server, held), null));
    }

    /**
     * Carries the latch HostDisk keeps of the instance-data disk ({@link HostAlerts#DISK}) to the fullest filesystem
     * the reading judges, once the reading judges it ({@link HostDisk#judgedByReading}): its state moves without a
     * word, so the judgement after it alerts only a real move. Where that filesystem is latched already the old latch
     * goes, saying its leave when it held trouble the filesystem's latch does not.
     */
    private static void carryInstanceDisk(HostAlerts.@NonNull Latches latches, @NonNull Row server,
                                          HostReadings.@NonNull Usage usage, @NonNull String about) {
        String carried = latches.judged(HostAlerts.DISK);
        if (carried == null || !HostDisk.judgedByReading(server)) {
            return;
        }
        HostReadings.Filesystem fullest = usage.fullest();
        if (fullest == null) {
            return;
        }
        String subject = Rule.DISK.subject(fullest.mount());
        String there = latches.judged(subject);
        if (there == null) {
            latches.rename(HostAlerts.DISK, subject);
            return;
        }
        DiskSpace space = new DiskSpace(fullest.sizeBytes(), Math.max(0, fullest.sizeBytes() - fullest.usedBytes()));
        boolean leaves = DiskFill.ofToken(carried).severity() != null && DiskFill.ofToken(there).severity() == null;
        latches.forget(HostAlerts.DISK, about, leaves ? () -> HostDisk.roomAlarm(server, space) : null);
    }

    /** Keeps a rule whose part of the reading is missing: its latches as they are, its stored findings with them. */
    private static void keep(@NonNull Rule rule, @NonNull Map<String, Finding> stored, @NonNull List<Finding> found,
                             @NonNull Set<Rule> kept) {
        kept.add(rule);
        for (Finding finding : stored.values()) {
            if (finding.rule() == rule) {
                found.add(finding);
            }
        }
    }

    /**
     * @return when a sustained rule's trouble started if it holds now, null when it does not: a continuing finding
     *         stays until the reading is under its leaving line, a new one enters once its window held over the line;
     *         between the lines with nothing to continue the rule is undecided and kept
     */
    private static @Nullable Instant course(@NonNull Rule rule, @Nullable Finding was, boolean over, boolean under,
                                            @NonNull BooleanSupplier held, @NonNull Instant from,
                                            @NonNull Set<Rule> kept) {
        if (was != null && !under) {
            return was.since();
        }
        if (over && held.getAsBoolean()) {
            return from;
        }
        if (!under) {
            kept.add(rule);
        }
        return null;
    }

    /**
     * @return the title of a finding: the server's name, and for a disk its name in a sentence
     * @param names the server's disk names ({@link #diskNamesFor}), read once for all its findings
     */
    public static @NonNull Microcopy title(@NonNull Finding finding, @NonNull Row server,
                                           @NonNull Map<String, Microcopy> names, @NonNull Instant now) {
        String name = nameOf(server);
        return switch (finding.rule()) {
            case DISK -> HohenheimMicrocopy.ATTENTION_TITLE.of("server_disk_full")
                .withArg("disk", diskWords(names, finding.mount())).withArg("name", name)
                .withArg("percent", DiskFill.percentUsed(finding.whole("used"), finding.whole("size")));
            case MEMORY -> HohenheimMicrocopy.ATTENTION_TITLE.of("host_memory_low").withArg("name", name);
            case PROCESSOR -> HohenheimMicrocopy.ATTENTION_TITLE.of("server_processor_busy").withArg("name", name)
                .withArg("percent", Percent.of(PROCESSOR_PERCENT)).withArg("for", lasting(finding, now));
            case TEMPERATURE -> HohenheimMicrocopy.ATTENTION_TITLE.of("server_too_hot").withArg("name", name);
            case DRIVE_HEAT -> {
                boolean over = Strain.ofToken(finding.state()) == Strain.ERROR;
                List<Map<?, ?>> said = drivesOf(finding).stream()
                    .filter(drive -> !over || levelOf(drive) == Strain.ERROR).toList();
                yield HohenheimMicrocopy.ATTENTION_TITLE.of("server_" + heatKind(said)
                    + (over ? "_too_hot" : "_near_limit")).withArg("name", name).withArg("count", said.size());
            }
            case FAN_STILL -> HohenheimMicrocopy.ATTENTION_TITLE.of("server_fan_still").withArg("name", name)
                .withArg("count", stillFans(finding).size());
            case FANS_UNSET -> HohenheimMicrocopy.ATTENTION_TITLE.of("server_fans_unset").withArg("name", name);
            case SSH_PENALTIES -> HohenheimMicrocopy.ATTENTION_TITLE.of("server_ssh_penalties").withArg("name", name);
            case SSH_PASSWORDS -> HohenheimMicrocopy.ATTENTION_TITLE.of("server_ssh_passwords").withArg("name", name);
            case MEMORY_GUARD -> HohenheimMicrocopy.ATTENTION_TITLE.of("server_memory_guard_down").withArg("name", name);
        };
    }

    /** @return {@link #title} as the server's own page leads with it: a disk's without the server's name */
    public static @NonNull Microcopy titleOnItsPage(@NonNull Finding finding, @NonNull Row server,
                                                    @NonNull Map<String, Microcopy> names, @NonNull Instant now) {
        return finding.rule() != Rule.DISK ? title(finding, server, names, now)
            : HohenheimMicrocopy.ATTENTION_TITLE.of("server_disk_full_here")
                .withArg("disk", diskWords(names, finding.mount()))
                .withArg("percent", DiskFill.percentUsed(finding.whole("used"), finding.whole("size")));
    }

    /** @return what a finding means, with its figures and the app that holds or uses the most where there is one */
    public static @NonNull Microcopy detail(@NonNull Finding finding, @NonNull Row server, @NonNull Instant now) {
        return detail(finding, server, now, false);
    }

    /**
     * @return {@link #detail} as the server's own page says it: drives near their limit that no fan follows end on
     *         what the mainboard does, the way to a fan being the page's link ({@link #noFanFollows}), not a sentence
     */
    public static @NonNull Microcopy detailOnItsPage(@NonNull Finding finding, @NonNull Row server,
                                                     @NonNull Instant now) {
        return detail(finding, server, now, true);
    }

    /** @return whether the finding is drives near or over their limit while no fan of their machine follows them */
    public static boolean noFanFollows(@NonNull Finding finding) {
        return finding.rule() == Rule.DRIVE_HEAT && finding.wholeOrNull("unfollowed") != null;
    }

    private static @NonNull Microcopy detail(@NonNull Finding finding, @NonNull Row server, @NonNull Instant now,
                                             boolean onItsPage) {
        return switch (finding.rule()) {
            case DISK -> {
                long used = finding.whole("used");
                long size = finding.whole("size");
                Long added = finding.wholeOrNull("added");
                Instant full = instant(finding.figures().get("full"));
                Microcopy growth = added == null ? Microcopy.literal("")
                    : added <= 0 ? HohenheimMicrocopy.ATTENTION_DETAIL.of("server_disk_did_not_grow")
                    : full != null ? HohenheimMicrocopy.ATTENTION_DETAIL.of("server_disk_grew_until")
                        .withArg("added", added).withArg("full", full)
                    : HohenheimMicrocopy.ATTENTION_DETAIL.of("server_disk_grew").withArg("added", added);
                yield HohenheimMicrocopy.ATTENTION_DETAIL.of("server_disk_left")
                    .withArg("free", Math.max(0, size - used)).withArg("total", size).withArg("growth", growth);
            }
            case MEMORY -> {
                long swapUsed = finding.whole("swap_used");
                long swapTotal = finding.whole("swap_total");
                Microcopy swap = Boolean.TRUE.equals(finding.figures().get("swap_full"))
                    ? HohenheimMicrocopy.ATTENTION_DETAIL.of("server_memory_swap_also")
                        .withArg("percent", Percent.share(swapUsed, swapTotal, 0))
                    : Microcopy.literal("");
                Double waiting = finding.figures().get("waiting") instanceof Number share ? share.doubleValue() : null;
                Microcopy waited = waiting == null ? Microcopy.literal("")
                    : HohenheimMicrocopy.ATTENTION_DETAIL.of("server_memory_waited")
                        .withArg("share", Percent.of(Math.round(waiting * 100)));
                yield HohenheimMicrocopy.ATTENTION_DETAIL.of("server_memory_short")
                    .withArg("percent", Percent.of(finding.whole("low"))).withArg("for", lasting(finding, now))
                    .withArg("available", finding.whole("available")).withArg("total", finding.whole("total"))
                    .withArg("swap", swap).withArg("waited", waited).withArg("app", memoryApp(finding));
            }
            case PROCESSOR -> {
                String app = finding.text("app");
                int cores = (int) finding.whole("cores");
                Microcopy said = app == null ? HohenheimMicrocopy.ATTENTION_DETAIL.of("server_processor_itself")
                    : HohenheimMicrocopy.ATTENTION_DETAIL.of("server_processor_app").withArg("app", app);
                yield said.withArg("share", Percent.of(Objects.requireNonNull(HostReadings.shareOf(
                    finding.decimal(app == null ? "busy" : "app_cores"), cores)))).withArg("cores", cores);
            }
            case TEMPERATURE -> HohenheimMicrocopy.ATTENTION_DETAIL.of(
                    Strain.ofToken(finding.state()) == Strain.ERROR ? "server_too_hot_critical" : "server_too_hot_limit")
                .withArg("celsius", Math.round(finding.decimal("celsius")))
                .withArg("limit", Math.round(finding.decimal("limit"))).withArg("for", lasting(finding, now));
            case DRIVE_HEAT -> {
                List<Microcopy> drives = new ArrayList<>();
                // A drive is named as the server's page names it (its filesystem's label, else its bay), never by the
                // serial its finding keeps; a card as the temperatures name it, never by its device.
                Map<String, Microcopy> names = ServerCooling.driveNames(server);
                for (Map<?, ?> drive : drivesOf(finding)) {
                    DriveTemperature heat = DriveTemperature.fromStored(drive);
                    if (heat == null) {
                        continue;
                    }
                    String identity = String.valueOf(drive.get("name"));
                    ThermalSources.Thing thing = ThermalSources.thing(drive.get("thing"));
                    Microcopy named = drive.get("thing") == null
                        ? names.getOrDefault(identity, Microcopy.literal(identity))
                        : thing == null ? Microcopy.literal(identity)
                        : ServerCooling.thingWords(server, thing, identity);
                    Microcopy line = heat.hotWords(named, levelOf(drive) == Strain.ERROR);
                    drives.add(Boolean.TRUE.equals(drive.get("unread"))
                        ? HohenheimMicrocopy.STORAGE_HEALTH.of("drive_heat_unread").withArg("line", line) : line);
                }
                // Any drive among them: the drives' words, which suit a card beside them; cards alone: a card's.
                String of = heatKind(drivesOf(finding)).equals("cards") ? "card_heat_" : "drive_heat_";
                Microcopy advice = !noFanFollows(finding)
                    ? HohenheimMicrocopy.ATTENTION_DETAIL.of(of + "advice")
                    : HohenheimMicrocopy.ATTENTION_DETAIL.of(of + (onItsPage ? "no_fan_here" : "no_fan"))
                        .withArg("count", finding.whole("unfollowed"));
                yield HohenheimMicrocopy.ATTENTION_DETAIL.of("server_drives_too_hot_detail")
                    .withArg("drives", Microcopy.list(drives))
                    .withArg("risk", HohenheimMicrocopy.ATTENTION_DETAIL.of(of + (Strain.ofToken(finding.state())
                        == Strain.ERROR ? "risk_over" : "risk_near")))
                    .withArg("advice", advice);
            }
            case FAN_STILL -> {
                List<Microcopy> fans = new ArrayList<>();
                for (Map<?, ?> fan : stillFans(finding)) {
                    ServerCooling.FanCools cools = Objects.requireNonNullElse(ServerCooling.coolsOf(fan.get("cools")),
                        ServerCooling.MAINBOARD);
                    fans.add(HohenheimMicrocopy.ATTENTION_DETAIL.of("server_fan_still_one")
                        .withArg("connector", fan.get("connector") instanceof Number number ? number.intValue() : 0)
                        .withArg("rpm", fan.get("rpm") instanceof Number number ? number.intValue() : 0)
                        .withArg("until", Objects.requireNonNullElse(instant(fan.get("until")), finding.since()))
                        .withArg("cools", HohenheimMicrocopy.ATTENTION_DETAIL.of("server_fan_cools_" + cools.token())));
                }
                yield HohenheimMicrocopy.ATTENTION_DETAIL.of("server_fan_still_detail")
                    .withArg("fans", Microcopy.list(fans));
            }
            case FANS_UNSET -> {
                List<Microcopy> connectors = new ArrayList<>();
                List<Microcopy> speeds = new ArrayList<>();
                if (finding.figures().get("connectors") instanceof List<?> list) {
                    list.forEach(number -> connectors.add(Microcopy.literal(String.valueOf(number))));
                }
                if (finding.figures().get("rpm") instanceof List<?> list) {
                    list.forEach(rpm -> speeds.add(HohenheimMicrocopy.ATTENTION_DETAIL.of("server_fans_rpm")
                        .withArg("rpm", rpm instanceof Number number ? number.intValue() : 0)));
                }
                String words = finding.text("words");
                Microcopy reason = words != null
                    ? HohenheimMicrocopy.ATTENTION_DETAIL.of("server_fans_unset_helper").withArg("words", words)
                    : HohenheimMicrocopy.ATTENTION_DETAIL.of("server_fans_unset_no_chip");
                String cools = Objects.requireNonNullElse(finding.text("cools"), "both");
                yield HohenheimMicrocopy.ATTENTION_DETAIL.of("server_fans_unset_detail")
                    .withArg("cools", HohenheimMicrocopy.ATTENTION_DETAIL.of("server_fans_cool_" + cools)
                        .withArg("count", connectors.size()).withArg("connectors", Microcopy.list(connectors)))
                    .withArg("since", finding.since())
                    .withArg("state", HohenheimMicrocopy.ATTENTION_DETAIL.of(Boolean.TRUE.equals(
                        finding.figures().get("full")) ? "server_fans_unset_full" : "server_fans_unset_not_full")
                        .withArg("count", connectors.size()).withArg("rpm", Microcopy.list(speeds)))
                    .withArg("reason", reason);
            }
            case SSH_PENALTIES -> {
                String words = finding.text("words");
                if (words != null) {
                    yield HohenheimMicrocopy.ATTENTION_DETAIL.of("server_ssh_penalties_refused")
                        .withArg("since", finding.since()).withArg("words", words)
                        .withArg("minutes", SshPenalties.RETRY.toMinutes());
                }
                List<String> foreign = texts(finding.figures().get("foreign"));
                yield HohenheimMicrocopy.ATTENTION_DETAIL.of("server_ssh_penalties_other")
                    .withArg("since", finding.since())
                    .withArg("exempt", SshPenalties.exemptWords(texts(finding.figures().get("exempt"))))
                    .withArg("count", finding.whole("count"))
                    .withArg("foreign", foreign.isEmpty() ? Microcopy.literal("")
                        : HohenheimMicrocopy.ATTENTION_DETAIL.of("server_ssh_penalties_foreign")
                            .withArg("files", String.join(", ", foreign)));
            }
            case SSH_PASSWORDS -> {
                String words = finding.text("words");
                yield HohenheimMicrocopy.ATTENTION_DETAIL.of(words == null ? "server_ssh_passwords_people"
                    : "server_ssh_passwords_refused").withArg("since", finding.since())
                    .withArg("words", Objects.requireNonNullElse(words, ""))
                    .withArg("names", SshPasswords.namesOf(finding.text("names") == null ? List.of()
                        : List.of(finding.text("names").split(", "))))
                    .withArg("minutes", SshPasswords.RETRY.toMinutes());
            }
            case MEMORY_GUARD -> {
                String words = finding.text("words");
                yield HohenheimMicrocopy.ATTENTION_DETAIL.of(words == null ? "server_memory_guard_rests"
                    : "server_memory_guard_refused").withArg("since", finding.since())
                    .withArg("words", Objects.requireNonNullElse(words, ""))
                    .withArg("minutes", MemoryGuard.RETRY.toMinutes());
            }
        };
    }

    /** @return the fans a stands-still finding names, as stored */
    private static @NonNull List<Map<?, ?>> stillFans(@NonNull Finding finding) {
        List<Map<?, ?>> fans = new ArrayList<>();
        if (finding.figures().get("fans") instanceof List<?> stored) {
            for (Object fan : stored) {
                if (fan instanceof Map<?, ?> entry) {
                    fans.add(entry);
                }
            }
        }
        return fans;
    }

    /** @return the texts a figure stores as a list, none for another value */
    private static @NonNull List<String> texts(@Nullable Object stored) {
        List<String> texts = new ArrayList<>();
        if (stored instanceof List<?> list) {
            for (Object each : list) {
                if (each instanceof String text) {
                    texts.add(text);
                }
            }
        }
        return texts;
    }

    /**
     * @return each filesystem's name as a card or a list cell says it: the system disk's, a storage area's by its
     *         root; a mount absent here is said by itself
     */
    public static @NonNull Map<String, Microcopy> diskNames(@NonNull Row server) {
        return diskNames(StorageAreas.of(server));
    }

    /** @return {@link #diskNames(Row)} when one of the findings is a disk's, else none: the areas are read only then */
    public static @NonNull Map<String, Microcopy> diskNamesFor(@NonNull Row server, @NonNull List<Finding> findings) {
        for (Finding finding : findings) {
            if (finding.rule() == Rule.DISK) {
                return diskNames(server);
            }
        }
        return Map.of();
    }

    /** @return {@link #diskNames(Row)} of a server whose areas were read already ({@link StorageAreas#ofAll}) */
    public static @NonNull Map<String, Microcopy> diskNames(@NonNull List<StorageAreas.Area> areas) {
        Map<String, Microcopy> names = new HashMap<>();
        for (StorageAreas.Area area : areas) {
            names.putIfAbsent(area.root(), area.name());
        }
        names.put("/", HohenheimMicrocopy.USAGE.of("disk_system"));
        return names;
    }

    /** @return a filesystem named as a card or a list cell says it */
    public static @NonNull Microcopy diskName(@NonNull Map<String, Microcopy> names, @NonNull String mount) {
        return names.getOrDefault(mount, Microcopy.literal(mount));
    }

    /** @return a filesystem named as a sentence about it starts: the system disk, else its name as a card says it */
    public static @NonNull Microcopy diskWords(@NonNull Map<String, Microcopy> names, @NonNull String mount) {
        return "/".equals(mount) ? HohenheimMicrocopy.ATTENTION_TITLE.of("server_system_disk")
            : diskName(names, mount);
    }

    /** @return the server's findings as stored, whatever their age */
    static @NonNull List<Finding> storedOf(@NonNull Row server) {
        List<Finding> found = new ArrayList<>();
        if (server.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities
                && capabilities.get(KEY) instanceof List<?> stored) {
            for (Object each : stored) {
                Finding finding = each instanceof Map<?, ?> map ? Finding.fromMap(map) : null;
                if (finding != null) {
                    found.add(finding);
                }
            }
        }
        return found;
    }

    private static HostAlerts.@NonNull Alarm alarm(@NonNull Finding finding, @NonNull Row server,
                                                   @NonNull Map<String, Microcopy> names, @NonNull Instant at) {
        return new HostAlerts.Alarm(finding.rule().entered, title(finding, server, names, at),
            detail(finding, server, at));
    }

    /** @return what a hot-drive finding's entries are: {@code drives}, {@code cards} or both, {@code things} */
    private static @NonNull String heatKind(@NonNull List<Map<?, ?>> entries) {
        long cards = entries.stream().filter(entry -> entry.get("thing") != null).count();
        return cards == 0 ? "drives" : cards == entries.size() ? "cards" : "things";
    }

    /** @param before the finding the rule held before it left, null for none kept */
    private static @NonNull Microcopy cleared(@NonNull Rule rule, @NonNull Row server, @Nullable Finding before) {
        String name = nameOf(server);
        return switch (rule) {
            case DISK -> throw new IllegalArgumentException("a disk clears with its own name and fill");
            case MEMORY -> HohenheimMicrocopy.ALERT.of("server_memory_room_subject").withArg("name", name);
            case PROCESSOR -> HohenheimMicrocopy.ALERT.of("server_processor_calm_subject").withArg("name", name)
                .withArg("percent", Percent.of(PROCESSOR_CALM_PERCENT));
            case TEMPERATURE -> HohenheimMicrocopy.ALERT.of("server_cooled_subject").withArg("name", name);
            case DRIVE_HEAT -> {
                List<Map<?, ?>> said = drivesOf(before);
                yield HohenheimMicrocopy.ALERT.of("server_" + heatKind(said) + "_cooled_subject").withArg("name", name)
                    .withArg("count", said.size());
            }
            case FAN_STILL -> HohenheimMicrocopy.ALERT.of("server_fans_turn_subject").withArg("name", name);
            case FANS_UNSET -> HohenheimMicrocopy.ALERT.of("server_fans_set_subject").withArg("name", name);
            case SSH_PENALTIES -> HohenheimMicrocopy.ALERT.of("server_ssh_penalties_set_subject").withArg("name", name);
            case SSH_PASSWORDS -> HohenheimMicrocopy.ALERT.of(SshPasswords.SWITCH.chosenOf(server).on()
                ? "server_ssh_passwords_closed_subject" : "server_ssh_passwords_off_subject").withArg("name", name);
            // Its trouble also ends where it need not run any more.
            case MEMORY_GUARD -> HohenheimMicrocopy.ALERT.of(MemoryGuard.SWITCH.chosenOf(server).on()
                ? "server_memory_guard_runs_subject" : "server_memory_guard_off_subject").withArg("name", name);
        };
    }

    private static @NonNull Microcopy memoryApp(@NonNull Finding finding) {
        String app = finding.text("app");
        if (app == null) {
            return Microcopy.literal("");
        }
        Long more = finding.wholeOrNull("more");
        return more != null && more > 0
            ? HohenheimMicrocopy.ATTENTION_DETAIL.of("server_memory_app_grew").withArg("app", app)
                .withArg("held", finding.whole("held")).withArg("more", more)
            : HohenheimMicrocopy.ATTENTION_DETAIL.of("server_memory_app").withArg("app", app)
                .withArg("held", finding.whole("held"));
    }

    /** @return how long a finding has lasted at {@code now}, never below a minute's nothing */
    private static @NonNull Duration lasting(@NonNull Finding finding, @NonNull Instant now) {
        Duration lasted = Duration.between(finding.since(), now).truncatedTo(ChronoUnit.MINUTES);
        return lasted.isNegative() ? Duration.ZERO : lasted;
    }

    /** @return when a finding of {@code subject} started: the stored one's start while it lasts, else {@code from} */
    private static @NonNull Instant since(@NonNull Map<String, Finding> before, @NonNull String subject,
                                          @NonNull Instant from) {
        Finding was = before.get(subject);
        return was != null ? was.since() : from;
    }

    /** @return the server's kept minutes from the longest window before {@code at} up to its own minute */
    private static @NonNull NavigableMap<Instant, TrafficTotals> minutes(int serverId, @NonNull Instant at) {
        TrafficStore store = HohenheimTraffic.store(HohenheimTraffic.Counted.SERVERS);
        if (store == null) {
            return new TreeMap<>();
        }
        Instant minute = at.truncatedTo(ChronoUnit.MINUTES);
        String source = HohenheimTraffic.serverSource(serverId);
        var report = store.reader().collected(TrafficQuery.of(source,
            minute.minus(PROCESSOR_WINDOW), minute.plus(Duration.ofMinutes(1)), TrafficGranularity.MINUTE), false)
            .periodsBySourceReport();
        NavigableMap<Instant, TrafficTotals> kept = new TrafficEvidence().sources(report).get(source);
        return kept == null ? new TreeMap<>() : kept;
    }

    /** @return whether each of the window's minutes up to the reading's own kept the level, each one over the line */
    private static boolean sustained(@NonNull NavigableMap<Instant, TrafficTotals> minutes, @NonNull Instant at,
                                     @NonNull Duration window, @NonNull UsageLevel level,
                                     @NonNull Predicate<Double> over) {
        Instant minute = at.truncatedTo(ChronoUnit.MINUTES);
        for (long back = 0; back < window.toMinutes(); back++) {
            TrafficTotals step = minutes.get(minute.minus(Duration.ofMinutes(back)));
            LevelTotals kept = step == null ? null : step.level(level.storageKey());
            if (kept == null || !over.test(kept.average())) {
                return false;
            }
        }
        return true;
    }

    /** @return what a filesystem's use grew by from its first kept step to its last, null for fewer than two */
    public static @Nullable Long added(@Nullable NavigableMap<Instant, TrafficTotals> steps) {
        if (steps == null || steps.size() < 2) {
            return null;
        }
        LevelTotals first = steps.firstEntry().getValue().level(UsageLevel.DISK_USED.storageKey());
        LevelTotals last = steps.lastEntry().getValue().level(UsageLevel.DISK_USED.storageKey());
        return first == null || last == null ? null : Math.round(last.average() - first.average());
    }

    /**
     * Adds what the filesystem's use grew by over the kept week, and when it is full at that pace, to its figures.
     */
    private static void growth(@NonNull Map<String, Object> figures, int serverId,
                               HostReadings.@NonNull Filesystem filesystem, @NonNull Instant at) {
        TrafficStore store = HohenheimTraffic.store(HohenheimTraffic.Counted.SERVERS);
        if (store == null) {
            return;
        }
        String source = HohenheimTraffic.diskSource(serverId, filesystem.mount());
        var report = store.reader().collected(TrafficQuery.of(source,
            at.minus(GROWTH_SPAN), at.plusSeconds(1), TrafficGranularity.HOUR), false).periodsBySourceReport();
        NavigableMap<Instant, TrafficTotals> hours = new TrafficEvidence().sources(report).get(source);
        Long added = added(hours);
        if (added == null) {
            return;
        }
        figures.put("added", added);
        long seconds = Duration.between(hours.firstKey(), hours.lastKey()).toSeconds();
        long free = filesystem.sizeBytes() - filesystem.usedBytes();
        // A disk that grows slowly is full past any date worth saying (and past what an Instant holds): no date.
        double untilFull = added > 0 && seconds > 0 ? (double) free / added * seconds : Double.POSITIVE_INFINITY;
        if (untilFull <= FULL_HORIZON.toSeconds()) {
            figures.put("full", at.plusSeconds(Math.round(untilFull)).toString());
        }
    }

    /**
     * Adds the app on the server that used the most processor (or held the most memory) in its latest kept minute
     * before the reading's to the figures, and for memory how much more it holds than a day ago.
     *
     * AIDEV-NOTE: the minute sampler reads the servers before the apps, so the apps' minute of this reading is not
     * kept yet when it is judged: the minute before is the apps' latest.
     */
    private static void busiest(@NonNull Map<String, Object> figures, int serverId, @NonNull Instant at,
                                boolean processor) {
        TrafficStore store = HohenheimTraffic.store(HohenheimTraffic.Counted.APPS);
        Map<Integer, String> apps = appsOn(serverId);
        if (store == null || apps.isEmpty()) {
            return;
        }
        Map<String, Integer> bySource = new HashMap<>();
        for (Integer appId : apps.keySet()) {
            bySource.put(HohenheimTraffic.appSource(appId), appId);
        }
        Instant minute = at.truncatedTo(ChronoUnit.MINUTES);
        UsageLevel level = processor ? UsageLevel.PROCESSOR : UsageLevel.MEMORY_USED;
        Integer most = null;
        double highest = 0;
        var report = store.reader().collected(new TrafficQuery(bySource.keySet(),
            minute.minus(Duration.ofMinutes(1)), minute, TrafficGranularity.MINUTE), false).periodsBySourceReport();
        var sources = new TrafficEvidence().sources(report);
        if (!sources.keySet().containsAll(bySource.keySet())) return;
        for (var kept : sources.entrySet()) {
            LevelTotals latest = kept.getValue().isEmpty() ? null
                : kept.getValue().lastEntry().getValue().level(level.storageKey());
            if (latest == null) return;
            if (latest.average() > highest) {
                highest = latest.average();
                most = bySource.get(kept.getKey());
            }
        }
        if (most == null) {
            return;
        }
        figures.put("app", apps.get(most));
        if (processor) {
            figures.put("app_cores", highest);
            return;
        }
        long held = Math.round(highest);
        figures.put("held", held);
        Instant hour = at.minus(Duration.ofDays(1)).truncatedTo(ChronoUnit.HOURS);
        TrafficTotals previous = store.reader().totals(TrafficQuery.of(HohenheimTraffic.appSource(most), hour,
            hour.plus(Duration.ofHours(1)), TrafficGranularity.HOUR));
        if (!previous.coverage().periodsComplete()) return;
        LevelTotals dayAgo = previous.level(UsageLevel.MEMORY_USED.storageKey());
        if (dayAgo != null) {
            figures.put("more", held - Math.round(dayAgo.average()));
        }
    }

    /** @return the apps running on the server by id, each workload counted under its owner app, with its name */
    private static @NonNull Map<Integer, String> appsOn(int serverId) {
        return UsageApps.namesOf(UsageApps.ownersOn(List.of(serverId)).getOrDefault(serverId, Set.of()));
    }

    private static @NonNull String nameOf(@NonNull Row server) {
        return String.valueOf((Object) server.get(HostModel.NAME));
    }

    private static @Nullable Instant instant(@Nullable Object stored) {
        if (stored == null) {
            return null;
        }
        try {
            return Instant.parse(String.valueOf(stored));
        } catch (RuntimeException unreadable) {
            return null;
        }
    }
}
