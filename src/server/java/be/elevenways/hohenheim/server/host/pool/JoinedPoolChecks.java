package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.model.DiskPoolJournalModel;
import be.elevenways.hohenheim.model.DiskPoolMemberModel;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.StorageDevice;
import be.elevenways.hohenheim.server.host.StorageHealthSource;
import be.elevenways.hohenheim.server.host.StorageHealthSources;
import be.elevenways.hohenheim.server.traffic.UsageTrouble;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.lease.Lease;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The checks of a pool of drives as they are (design D1 section 4 HEALTH, board FO184 screens 3 and 10): each drive's
 * Btrfs scrub, monthly and one drive at a time per pool, started, followed and stopped through the helper; a finished
 * check names the files it found damaged, which have no copy to be repaired from. Nothing here repairs, moves or
 * deletes a file.
 *
 * AIDEV-NOTE: the scrub is the kernel's and runs in a systemd unit of its own on the machine (pool-check scrub
 * {@code <uuid>}), so Hohenheim only follows it: a restart of Hohenheim finds it running and keeps following it, and a
 * restart of the machine leaves it "interrupted", which is resumed where it stopped, never started from zero. What a
 * drive's check found replaces what its last one found: a damaged file stands until a check of its drive no longer
 * finds it. A drive's filesystem counters (the Btrfs health source's, read through its own lines) are taken when its
 * check ends, so the errors that check counted are not said again as errors counted since.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class JoinedPoolChecks {

    /** How long after a drive's check started its next one is due: once a month. */
    public static final Duration EVERY = Duration.ofDays(30);

    /**
     * How far btrfs's own start of a scrub may lie before the start recorded and still be that check's: the machine's
     * clock and the controller's are not the same clock.
     */
    static final Duration CLOCKS = Duration.ofMinutes(5);

    /** The most files a sentence names before it counts the rest. */
    static final int NAMED = 5;

    /** How long one call of a check's arm may take. */
    private static final long ARM_SECONDS = 60;

    /** The kernel's line naming one damaged block of a file and one of its names, below the drive's root. */
    static final Pattern FOUND = Pattern.compile(" error at logical (\\d{1,19}) on dev .*? root (\\d{1,19}), inode"
        + " (\\d{1,19}), offset (\\d{1,19}),.*?\\(path: (.*)\\)\\s*$");

    private static final Pattern PERCENT = Pattern.compile("^Bytes scrubbed:.*\\((\\d{1,3})(?:\\.\\d+)?%\\)");

    private static final Pattern UNCORRECTABLE = Pattern.compile("^uncorrectable_errors: (\\d{1,19})$");

    /**
     * A drive's scrub as the helper's status read it.
     *
     * @param active        whether its unit runs
     * @param state         btrfs's word for it ({@code running}, {@code finished}, {@code aborted},
     *                      {@code interrupted}), null where btrfs holds none
     * @param started       when btrfs started or last resumed it, null where it says not
     * @param percent       how much of the drive it has read, null where btrfs says not
     * @param uncorrectable the blocks it found and could not repair
     */
    record Status(boolean active, @Nullable String state, @Nullable Instant started, @Nullable Integer percent,
                  long uncorrectable) {
    }

    /**
     * What a drive's finished check found.
     *
     * @param blocks  the blocks the kernel could not repair
     * @param files   each damaged file as the names it has below the drive's root, hard links together, in the order
     *                the kernel named them
     * @param unnamed the blocks no file was named for (metadata, or lines the kernel's rate limit dropped)
     */
    public record Found(long blocks, @NonNull List<List<String>> files, long unnamed) {

        /** @return whether it found anything damaged */
        public boolean damage() {
            return this.blocks > 0 || !this.files.isEmpty();
        }

        /** @return how it is stored */
        @NonNull String json() {
            Map<String, Object> stored = new LinkedHashMap<>();
            stored.put("blocks", this.blocks);
            stored.put("files", this.files);
            stored.put("unnamed", this.unnamed);
            return Zenit.DRY.toJson(stored);
        }

        /** @return what a stored text holds, null for none or a text this build cannot read */
        public static @Nullable Found of(@Nullable String json) {
            Object read;
            try {
                read = json == null ? null : Zenit.DRY.parseJsonTree(json);
            } catch (RuntimeException unreadable) {
                read = null;
            }
            if (!(read instanceof Map<?, ?> stored)
                    || !(stored.get("files") instanceof List<?> listed)) {
                return null;
            }
            List<List<String>> files = new ArrayList<>();
            for (Object file : listed) {
                if (file instanceof List<?> names && !names.isEmpty()) {
                    files.add(names.stream().map(String::valueOf).toList());
                }
            }
            return new Found(stored.get("blocks") instanceof Number blocks ? blocks.longValue() : 0, List.copyOf(files),
                stored.get("unnamed") instanceof Number unnamed ? unnamed.longValue() : 0);
        }
    }

    private JoinedPoolChecks() {
    }

    // -- reading the machine ----------------------------------------------------------------------------------------

    /** @return what the helper's status of a drive's scrub printed */
    static @NonNull Status parseStatus(@NonNull String text) {
        boolean active = false;
        String state = null;
        Instant started = null;
        Integer percent = null;
        long uncorrectable = 0;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if ("@@unit active".equals(line)) {
                active = true;
            } else if (line.startsWith("Scrub started:") || line.startsWith("Scrub resumed:")) {
                started = StorageHealthSources.ctimeOf(line.substring(line.indexOf(':') + 1));
            } else if (line.startsWith("Status:")) {
                state = line.substring("Status:".length()).trim();
            } else {
                Matcher done = PERCENT.matcher(line);
                Matcher bad = UNCORRECTABLE.matcher(line);
                if (done.find()) {
                    percent = Math.min(100, Integer.parseInt(done.group(1)));
                } else if (bad.find()) {
                    uncorrectable = Long.parseLong(bad.group(1));
                }
            }
        }
        return new Status(active, state, started, percent, uncorrectable);
    }

    /**
     * @param uncorrectable the blocks the scrub itself counted as not repaired: none means it found nothing, whatever
     *                      the log holds (a line of an earlier check)
     * @return the files the kernel's lines name, each with all its names, and the blocks named for none
     */
    static @NonNull Found parseFindings(@NonNull String log, long uncorrectable) {
        Map<String, Set<String>> files = new LinkedHashMap<>();
        Set<String> blocks = new LinkedHashSet<>();
        if (uncorrectable <= 0) {
            return new Found(0, List.of(), 0);
        }
        for (String line : log.split("\n")) {
            Matcher found = FOUND.matcher(line);
            if (line.contains("fixed up error")) {
                // A block the kernel repaired from a copy of its own (metadata kept twice) is no damaged file.
                continue;
            }
            if (found.find()) {
                String file = found.group(2) + "/" + found.group(3);
                files.computeIfAbsent(file, unused -> new LinkedHashSet<>()).add(found.group(5));
                blocks.add(file + "/" + found.group(4));
            }
        }
        List<List<String>> named = new ArrayList<>();
        files.values().forEach(names -> named.add(List.copyOf(names)));
        return new Found(Math.max(uncorrectable, blocks.size()), List.copyOf(named),
            Math.max(0, uncorrectable - blocks.size()));
    }

    /**
     * @return the errors the counters of the filesystem {@code uuid} hold now, as the Btrfs health source reads them;
     *         null when the read did not say
     */
    static @Nullable Long countersOf(@NonNull HostShell shell, @NonNull String uuid) {
        StorageHealthSource source = StorageHealthSources.BTRFS;
        HostShell.Result read = shell.run(source.lines(shell), ARM_SECONDS);
        StorageHealthSource.Answer answer = source.answer(read.text(), read.exitCode());
        if (!answer.answered()) {
            return null;
        }
        for (StorageDevice device : Objects.requireNonNull(answer.devices())) {
            if (uuid.equals(device.node())) {
                return device.errors();
            }
        }
        return null;
    }

    /** Runs one form of the check's arm for a drive of the pool. */
    private static @NonNull String arm(@NonNull HostShell shell, @NonNull String pool, @NonNull String uuid,
                                       @NonNull String... more) {
        List<String> args = new ArrayList<>(List.of(pool, "scrub", uuid));
        args.addAll(List.of(more));
        HostShell.Result result = shell.run(PrivilegedHelper.throughHelper(shell, PrivilegedHelper.MEMBER_CHECK_SINCE,
            PrivilegedHelper.Verb.POOL_CHECK, args.toArray(String[]::new)), ARM_SECONDS);
        if (!result.ok()) {
            throw new IllegalStateException("pool-check " + String.join(" ", args) + ": " + result.text());
        }
        return result.text();
    }

    // -- the schedule -----------------------------------------------------------------------------------------------

    /**
     * Follows the pool's running check and starts the next drive's when none runs, under the pool's lease: one drive
     * at a time, each a month after its last check started, never while the pool is closed or an operation works on
     * it. A check that ended is recorded with what it found, and the pool is looked at again so its health and its
     * one alert say it.
     *
     * @return what changed, as {@code <pool> checked <serial>}, {@code <pool> check <serial>} and the like
     */
    static @NonNull List<String> runDue(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool,
                                        @NonNull HostShell shell, @NonNull Instant now) {
        List<String> said = new ArrayList<>();
        String name = pool.get(DiskPoolModel.NAME);
        if (!DiskPools.leases().canAcquireHere()) {
            return said;
        }
        Lease lease = DiskPools.leases().acquireReentrant(DiskPools.keyOf(server, name), 0);
        if (lease == null) {
            return said;
        }
        boolean ended = false;
        try {
            List<Row> members = DiskPools.poolMembers(pool);
            boolean running = false;
            for (Row member : members) {
                if (!DiskPoolMemberModel.CHECK_RUNNING.equals(member.get(DiskPoolMemberModel.CHECK_STATE))) {
                    continue;
                }
                try {
                    String after = follow(shell, name, member);
                    said.add(name + " " + after + " " + member.get(DiskPoolMemberModel.SERIAL));
                    running |= "checking".equals(after) || "resumed".equals(after);
                    ended |= "checked".equals(after);
                } catch (IllegalStateException unread) {
                    // Not read now (an older helper, a filesystem not mounted this moment): still running for all
                    // that is known, so no other drive starts beside it.
                    running = true;
                    Blast.log("POOLS: the check of", member.get(DiskPoolMemberModel.SERIAL), "of", name,
                        "was not read -", unread.getMessage());
                }
            }
            if (!running && open(pool)) {
                // A drive at or near its temperature limit waits until it cooled down (UsageTrouble's drive heat); a
                // check already running on a drive that grew hot is left to run: stopping it would only delay it.
                Row next = due(members, now, UsageTrouble.hotDrives(server).keySet());
                if (next != null) {
                    try {
                        begin(shell, name, next, "start", now);
                        said.add(name + " check " + next.get(DiskPoolMemberModel.SERIAL));
                    } catch (IllegalStateException refused) {
                        Blast.log("POOLS: the check of", next.get(DiskPoolMemberModel.SERIAL), "of", name,
                            "did not start -", refused.getMessage());
                    }
                }
            }
            if (ended) {
                pools.lookAt(server, pool, shell);
            }
        } finally {
            lease.release();
        }
        return said;
    }

    /**
     * Follows one drive's running check: still running (its share read kept), resumed where a restart of the machine
     * cut it, ended with what it found, or ended unfinished.
     *
     * @return {@code checking}, {@code resumed}, {@code checked} or {@code unfinished}
     */
    private static @NonNull String follow(@NonNull HostShell shell, @NonNull String name, @NonNull Row member) {
        if (!there(member)) {
            // Its drive went: the kernel's scrub ended with it.
            end(member, DiskPoolMemberModel.CHECK_UNFINISHED);
            return "unfinished";
        }
        String uuid = member.get(DiskPoolMemberModel.FS_UUID);
        Instant since = Objects.requireNonNull(member.get(DiskPoolMemberModel.CHECK_STARTED_AT));
        Status status = parseStatus(arm(shell, name, uuid, "status"));
        boolean ours = status.started() != null && !status.started().isBefore(since.minus(CLOCKS));
        if (status.active() || ours && "running".equals(status.state())) {
            if (status.percent() != null) {
                member.set(DiskPoolMemberModel.CHECK_PERCENT, status.percent());
                Models.get(DiskPoolMemberModel.class).save(member);
            }
            return "checking";
        }
        if (ours && "finished".equals(status.state())) {
            // The kernel's lines from this check's start on, never one of the drive's last check (its end is recorded
            // on this controller's clock, its start on the machine's, so the later of the two bounds them).
            Instant previous = member.get(DiskPoolMemberModel.CHECKED_AT);
            Instant from = since.minus(CLOCKS);
            if (previous != null && previous.isAfter(from)) {
                from = previous;
            }
            Found found = parseFindings(arm(shell, name, uuid, "findings", String.valueOf(from.getEpochSecond())),
                status.uncorrectable());
            member.set(DiskPoolMemberModel.CHECK_FOUND, found.json());
            member.set(DiskPoolMemberModel.ERRORS_COUNTED, countersOf(shell, uuid));
            member.set(DiskPoolMemberModel.CHECKED_AT, Now.instant());
            end(member, DiskPoolMemberModel.CHECK_DONE);
            Blast.log("POOLS: the check of", member.get(DiskPoolMemberModel.SERIAL), "of", name, "ended:",
                found.files().size(), "damaged file(s),", found.blocks(), "block(s)");
            return "checked";
        }
        if (ours && "interrupted".equals(status.state())) {
            // A restart of the machine cut it: btrfs goes on from where it was, never from the start.
            arm(shell, name, uuid, "resume");
            return "resumed";
        }
        // Cancelled on the machine, or never started: nothing of what it read is known.
        end(member, DiskPoolMemberModel.CHECK_UNFINISHED);
        return "unfinished";
    }

    /** @return the drive whose check is due first and is not too hot: never checked, else the longest ago */
    private static @Nullable Row due(@NonNull List<Row> members, @NonNull Instant now, @NonNull Set<String> hot) {
        return members.stream().filter(JoinedPoolChecks::there)
            .filter(member -> dueAt(member.get(DiskPoolMemberModel.CHECK_STARTED_AT), now))
            .filter(member -> !hot.contains((String) member.get(DiskPoolMemberModel.SERIAL)))
            .min(Comparator.comparing((Row member) -> (Instant) member.get(DiskPoolMemberModel.CHECK_STARTED_AT),
                Comparator.nullsFirst(Comparator.naturalOrder())))
            .orElse(null);
    }

    /** @return whether a drive whose last check started at {@code started} (null for never) is due at {@code now} */
    static boolean dueAt(@Nullable Instant started, @NonNull Instant now) {
        return started == null || !started.plus(EVERY).isAfter(now);
    }

    /** @return whether the pool is open and no operation works on it */
    private static boolean open(@NonNull Row pool) {
        return DiskPools.State.ofToken(pool.get(DiskPoolModel.STATE)) == DiskPools.State.READY
            && Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID)) == null;
    }

    /** @return whether a member is in the pool and its drive there */
    private static boolean there(@NonNull Row member) {
        return DiskPoolMemberModel.STATE_IN.equals(member.get(DiskPoolMemberModel.STATE))
            && member.get(DiskPoolMemberModel.AWAY_SINCE) == null;
    }

    /** Starts a drive's check on the machine, then records it running since {@code now}. */
    private static void begin(@NonNull HostShell shell, @NonNull String name, @NonNull Row member,
                              @NonNull String how, @NonNull Instant now) {
        arm(shell, name, member.get(DiskPoolMemberModel.FS_UUID), how);
        member.set(DiskPoolMemberModel.CHECK_STATE, DiskPoolMemberModel.CHECK_RUNNING);
        member.set(DiskPoolMemberModel.CHECK_STARTED_AT, now);
        member.set(DiskPoolMemberModel.CHECK_PERCENT, 0);
        Models.get(DiskPoolMemberModel.class).save(member);
    }

    private static void end(@NonNull Row member, @NonNull String state) {
        member.set(DiskPoolMemberModel.CHECK_STATE, state);
        member.set(DiskPoolMemberModel.CHECK_PERCENT, null);
        Models.get(DiskPoolMemberModel.class).save(member);
    }

    // -- an operator's check ----------------------------------------------------------------------------------------

    /**
     * Starts the check of one drive now, as an operator asks, under the pool's lease the shell holds: refused in
     * words while the pool is closed or busy, the drive is not there, or another drive's check runs.
     *
     * @param drive the drive, by serial
     * @throws Violations every refusal, before anything starts
     */
    static @NonNull Microcopy start(@NonNull Row server, @NonNull Row pool, @NonNull String drive,
                                    @NonNull HostShell shell) {
        String name = pool.get(DiskPoolModel.NAME);
        List<Row> members = DiskPools.poolMembers(pool);
        Row member = memberOf(members, name, drive);
        Map<String, Row> drives = DiskPools.driveRows(server.get(HostModel.ID));
        Microcopy named = JoinedPoolType.driveWords(member, drives);
        if (DiskPoolMemberModel.CHECK_RUNNING.equals(member.get(DiskPoolMemberModel.CHECK_STATE))) {
            return DiskPools.words("pool_check_running_already").withArg("drive", named)
                .withArg("since", Objects.requireNonNull(member.get(DiskPoolMemberModel.CHECK_STARTED_AT)));
        }
        List<Microcopy> refusals = new ArrayList<>();
        if (DiskPools.State.ofToken(pool.get(DiskPoolModel.STATE)) != DiskPools.State.READY) {
            refusals.add(DiskPools.words("pool_check_closed").withArg("name", name));
        } else if (!open(pool)) {
            refusals.add(DiskPools.words("pool_busy").withArg("name", name));
        }
        if (!there(member)) {
            refusals.add(DiskPools.words("pool_check_not_there").withArg("drive", named));
        }
        for (Row other : members) {
            if (other != member && DiskPoolMemberModel.CHECK_RUNNING.equals(other.get(
                    DiskPoolMemberModel.CHECK_STATE))) {
                refusals.add(DiskPools.words("pool_check_one_at_a_time")
                    .withArg("drive", JoinedPoolType.driveWords(other, drives))
                    .withArg("since", Objects.requireNonNull(other.get(DiskPoolMemberModel.CHECK_STARTED_AT))));
            }
        }
        if (!refusals.isEmpty()) {
            throw Violations.ofForm(DiskPools.sentences(refusals));
        }
        try {
            begin(shell, name, member, "start", Now.instant());
        } catch (IllegalStateException refused) {
            throw Violations.ofForm(DiskPools.words("pool_check_not_started").withArg("drive", named)
                .withArg("reason", DiskPoolMending.refusalOf(refused)));
        }
        Blast.log("POOLS: the check of", drive, "of", name, "on", DiskPools.nameOf(server), "started on request");
        return DiskPools.words("pool_check_started").withArg("drive", named).withArg("name", name);
    }

    /**
     * Stops the running check of one drive, as an operator asks, under the pool's lease the shell holds: what it read
     * is kept by nobody, and its next turn comes a month after it started.
     *
     * @param drive the drive, by serial
     * @throws Violations when no check of it runs
     */
    static @NonNull Microcopy stop(@NonNull Row server, @NonNull Row pool, @NonNull String drive,
                                   @NonNull HostShell shell) {
        String name = pool.get(DiskPoolModel.NAME);
        Row member = memberOf(DiskPools.poolMembers(pool), name, drive);
        Microcopy named = JoinedPoolType.driveWords(member, DiskPools.driveRows(server.get(HostModel.ID)));
        if (!DiskPoolMemberModel.CHECK_RUNNING.equals(member.get(DiskPoolMemberModel.CHECK_STATE))) {
            throw Violations.ofForm(DiskPools.words("pool_check_not_running").withArg("drive", named));
        }
        if (there(member)) {
            try {
                // Followed first: a check that ended meanwhile keeps what it found and has nothing left to stop.
                String after = follow(shell, name, member);
                if ("checked".equals(after) || "unfinished".equals(after)) {
                    throw Violations.ofForm(DiskPools.words("pool_check_not_running").withArg("drive", named));
                }
                arm(shell, name, member.get(DiskPoolMemberModel.FS_UUID), "stop");
            } catch (IllegalStateException refused) {
                throw Violations.ofForm(DiskPools.words("pool_check_not_stopped").withArg("drive", named)
                    .withArg("reason", DiskPoolMending.refusalOf(refused)));
            }
        }
        end(member, DiskPoolMemberModel.CHECK_STOPPED);
        Blast.log("POOLS: the check of", drive, "of", name, "on", DiskPools.nameOf(server), "stopped on request");
        return DiskPools.words("pool_check_stopped").withArg("drive", named).withArg("next",
            Objects.requireNonNull((Instant) member.get(DiskPoolMemberModel.CHECK_STARTED_AT)).plus(EVERY));
    }

    private static @NonNull Row memberOf(@NonNull List<Row> members, @NonNull String name, @NonNull String drive) {
        for (Row member : members) {
            if (drive.equals(member.get(DiskPoolMemberModel.SERIAL))) {
                return member;
            }
        }
        throw Violations.ofForm(DiskPools.words("pool_join_not_member").withArg("name", name).withArg("serial", drive));
    }

    // -- words ------------------------------------------------------------------------------------------------------

    /**
     * @param pool the pool's name, which its one folder carries by default
     * @return a damaged file's name as an operator finds it: inside the folder named after the pool without that
     *         folder, inside another of its folders with that folder's name first, anything else as it lies on the drive
     */
    public static @NonNull String shown(@NonNull String path, @NonNull String pool) {
        String inside = path.startsWith("shared/") ? path.substring("shared/".length()) : path;
        return inside.startsWith(pool + "/") ? inside.substring(pool.length() + 1) : inside;
    }

    /** @return the files a check found, the first few by name and how many more, each by its first name */
    static @NonNull Microcopy filesWords(@NonNull Found found, @NonNull String pool) {
        List<Microcopy> named = new ArrayList<>();
        found.files().stream().limit(NAMED).forEach(names -> named.add(Microcopy.literal(shown(names.getFirst(),
            pool))));
        if (found.files().size() > NAMED) {
            named.add(DiskPools.words("pool_check_more_files").withArg("count", found.files().size() - NAMED));
        }
        return Microcopy.list(named);
    }
}
