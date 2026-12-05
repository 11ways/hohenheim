package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.host.pool.DiskPoolPlanner;
import be.elevenways.hohenheim.model.DiskPoolJournalModel;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.DiskPoolPartModel;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostAlerts;
import be.elevenways.hohenheim.server.host.HostDrives;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.HostStorage;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.ProgramUses;
import be.elevenways.hohenheim.server.host.ServerProgram;
import be.elevenways.hohenheim.server.host.ServerProgramCheck;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.host.StorageDevice;
import be.elevenways.hohenheim.server.host.StorageHealthSources;
import be.elevenways.hohenheim.server.host.StorageHealth;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolver;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.zenit.cms.common.CmsMicrocopy;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.lease.Lease;
import be.elevenways.zenit.common.orm.lease.LeaseKeys;
import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * THE disk pools of a server (design 2.3): a pool judged and previewed before anything is touched; made, a drive of it
 * replaced or the pool taken apart as ordered, re-entrant steps over the privileged helper's pool arms with its
 * journal written before each step; an interrupted operation finished, dropped or taken apart by that journal and the
 * machine; and its state and health read back from the machine, a change of health alerted once.
 *
 * AIDEV-NOTE: the truth is the machine's: every step's arm asks it whether the step is done already, a settle decides
 * by DiskPoolSteps.decide over what the machine holds now, and a pool's state, health and its parts' are what pool-read
 * last said (observe), never what an operation assumed it made. The helper knows the pool's arrays by the UUIDs its
 * part rows hold, written before an array is made, never by their name alone. One lease per pool: an operation, a
 * settle and an observe of the same pool never interleave here or on a rival controller; the helper's own lock keeps
 * two arms of one pool apart on the machine when a lease ran out.
 *
 * AIDEV-NOTE: seams for the next wave: adding a drive and growing are further works (DiskPoolWorks) with their own
 * step kinds (DiskPoolKinds); the watcher builds part {@code n} with the making's PART and EXTEND kinds; the stored
 * parts carry every planned part, built or not, each with its array UUID.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DiskPools {

    /** The sizes of a real pool: parts of {@link DiskPoolPlanner#PART_GIB}, journals of 1 GiB, drives counted in GiB. */
    public static final Sizing STANDARD = new Sizing(DiskPoolPlanner.PART_GIB * 1024, 1024);

    /** How many parts a new pool builds before its files arrive; the watcher keeps as many ahead later. */
    public static final int BUILT_AHEAD = 2;

    /** Where a pool's filesystem is mounted: {@code /srv/pool/<name>}, as the helper's {@code POOL_MOUNTS} says. */
    public static final String MOUNTS = "/srv/pool";

    /** What every array, volume group and journal of a pool is named with, as the helper names them. */
    public static final String PREFIX = "hoh-";

    /**
     * What a pool may be called, as the helper's {@code pool_name} spells it: the {@code hoh-<name>-p<part>} of its
     * arrays and the {@code hoh_<name>} of its volume group stay unambiguous.
     */
    public static final String NAME_RULE = "^[a-z][a-z0-9]{0,15}$";

    /** The latch subject of a pool's health is this, followed by its name ({@link HostAlerts}). */
    public static final String LATCH = "disk_pool/";

    static final Pattern NAME = Pattern.compile(NAME_RULE);

    private static final Pattern SYNC_DONE = Pattern.compile("(\\d{1,19})\\s*/\\s*(\\d{1,19})");

    private static final LeaseKeys KEYS = LeaseKeys.declare(HohenheimIds.id("disk_pool"), "hohenheim_disk_pool_");

    static final long MIB = 1024L * 1024;

    static final long GIB = 1024L * MIB;

    /** How long one helper arm may take: a claim cuts a disk, a volume's making formats it. */
    private static final long ARM_SECONDS = 600;

    /** The read line of a server's pool, followed by its name. */
    public static final String READ_LINE = "pool ";

    /**
     * The name a read asks the helper of when the request names no valid pool: what the fast volume group holds is
     * read the same, and a pool of this name, if one exists, is only read.
     */
    private static final String PROBE = "probe";

    /** A pool's state. */
    public enum State {

        /** An operation makes it; its journal says how far. */
        MAKING,

        /** Its filesystem is mounted where it belongs. */
        READY,

        /** It exists and its filesystem is not mounted: its arrays did not come up, or its mount failed. */
        NOT_MOUNTED,

        /** What an operation made of it is being taken apart. */
        TAKING_APART;

        /** @return the stored token */
        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }

        /** @return the state a stored token names, null for one this build does not know */
        public static @Nullable State ofToken(@Nullable String token) {
            for (State state : values()) {
                if (state.token().equals(token)) {
                    return state;
                }
            }
            return null;
        }
    }

    /** A drive's role in a pool. */
    public enum Role {

        /** A member of the pool's parts. */
        MEMBER;

        /** @return the stored token */
        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * The sizes a pool is laid out with, declared when it is made and kept for its life.
     *
     * @param partMib    the height of a part at most, on each member
     * @param journalMib the size of each part's write journal
     * @param unitMib    the unit the planner counts a drive's usable size in: a GiB, smaller only for a drill
     */
    public record Sizing(long partMib, long journalMib, long unitMib) {

        /** Drives counted in GiB, as every real pool's are. */
        public Sizing(long partMib, long journalMib) {
            this(partMib, journalMib, DiskPoolPlanner.UNIT_MIB);
        }
    }

    /**
     * What a caller asks for.
     *
     * @param name      the pool's name
     * @param drives    its drives, by serial
     * @param confirmed the drives that hold something which the caller names to have them erased
     */
    public record Request(@NonNull String name, @NonNull List<String> drives, @NonNull List<String> confirmed) {
    }

    /**
     * A drive of a pool to be replaced.
     *
     * @param name      the pool's name
     * @param old       the drive that goes, by serial; it may be gone already
     * @param with      the drive that takes its place, by serial
     * @param confirmed the drives that hold something which the caller names to have them erased
     */
    public record Replacement(@NonNull String name, @NonNull String old, @NonNull String with,
                              @NonNull List<String> confirmed) {
    }

    /** What an operation reports between its steps, and whether its caller asked it to stop. */
    public interface Progress {

        /** A progress that reports nowhere and is never stopped: a settle's. */
        Progress NONE = new Progress() {
            @Override
            public void stepDone(@NonNull String stage, @NonNull Microcopy words) {
            }

            @Override
            public boolean stopRequested() {
                return false;
            }
        };

        /** One stage of the run is done, in words: called once per stage, in their order. */
        void stepDone(@NonNull String stage, @NonNull Microcopy words);

        /** @return whether the caller asked the operation to stop */
        boolean stopRequested();
    }

    /**
     * A request judged before anything is touched: the plan the preview shows and every reason it is refused.
     *
     * @param plan         the planner's layout of the drives
     * @param drives       the drives it was laid out from, by serial and size
     * @param refusals     every reason the pool is not made, empty when it is
     * @param built        how many parts the making builds
     * @param journalBytes what the built parts' journals take of the fast volume group now
     * @param fastFree     what is free there, null when it was not read
     */
    public record Judged(DiskPoolPlanner.@NonNull Plan plan, @NonNull List<DiskPoolPlanner.Drive> drives,
                         @NonNull List<Microcopy> refusals, int built, long journalBytes, @Nullable Long fastFree) {

        /** @return whether the pool is not made */
        public boolean refused() {
            return !this.refusals.isEmpty();
        }
    }

    /**
     * A replacement judged before anything is touched.
     *
     * @param refusals every reason it is refused, empty when it is made
     * @param pool     the pool's row, null when there is no such pool
     * @param after    the plan of the pool's drives afterwards, null when refused
     * @param swap     whether the old drive serves on while it is copied (it is a member of every built part)
     * @param order    the built parts it carries, the least protected first
     * @param carries  every part it carries, built or not
     */
    public record Judgement(@NonNull List<Microcopy> refusals, @Nullable Row pool,
                            DiskPoolPlanner.@Nullable Plan after, boolean swap, @NonNull List<Integer> order,
                            @NonNull List<Integer> carries) {

        /** @return whether the replacement is not made */
        public boolean refused() {
            return !this.refusals.isEmpty();
        }
    }

    /**
     * A pool made.
     *
     * @param pool  its row
     * @param words what the making says
     */
    public record Made(@NonNull Row pool, @NonNull Microcopy words) {
    }

    private final @NonNull Sizing sizing;

    public DiskPools() {
        this(STANDARD);
    }

    /** @param sizing the part and journal sizes: {@link #STANDARD}, or smaller for a drill on small virtual disks */
    public DiskPools(@NonNull Sizing sizing) {
        this.sizing = sizing;
    }

    // -- judging --------------------------------------------------------------------------------------------------

    /**
     * Judges a request from what the server's rows and its machine say, touching nothing.
     *
     * @param machine what the helper's {@code pool-read} said now, null when it could not be read
     * @param helper  why it could not be read, in words; null when it was
     */
    public @NonNull Judged judge(@NonNull Row server, @NonNull Request request, @Nullable PoolMachine machine,
                                 @Nullable Microcopy helper) {
        int serverId = server.get(HostModel.ID);
        List<Microcopy> refusals = new ArrayList<>();
        if (machine == null) {
            refusals.add(helper != null ? helper : words("pool_helper_unanswered").withArg("detail", "-"));
        }
        String name = request.name();
        if (!NAME.matcher(name).matches()) {
            refusals.add(words("pool_name_invalid").withArg("name", name));
        } else if (Models.get(DiskPoolModel.class).findNamed(serverId, name) != null) {
            refusals.add(words("pool_name_in_use").withArg("name", name));
        } else {
            for (StorageAreas.Area area : StorageAreas.of(server)) {
                if (area.root().equals(mountOf(name))) {
                    refusals.add(words("pool_name_in_use").withArg("name", name));
                }
            }
        }
        if (machine != null && !machine.foreign().isEmpty()) {
            refusals.add(words("pool_name_clash").withArg("name", name)
                .withArg("found", String.join(", ", machine.foreign())));
        }
        Map<String, Row> rows = driveRows(serverId);
        Set<String> seen = new LinkedHashSet<>();
        List<DiskPoolPlanner.Drive> drives = new ArrayList<>();
        for (String serial : request.drives()) {
            if (!seen.add(serial)) {
                refusals.add(words("pool_drive_twice").withArg("serial", serial));
                continue;
            }
            Long size = this.usableDrive(server, rows.get(serial), serial, machine, request.confirmed(), refusals);
            if (size != null) {
                drives.add(new DiskPoolPlanner.Drive(serial, size));
            }
        }
        DiskPoolPlanner.Plan plan = DiskPoolPlanner.plan(drives, this.sizing.partMib(), this.sizing.unitMib());
        if (plan.refusal() != null) {
            refusals.add(plan.refusal());
        }
        int built = Math.min(BUILT_AHEAD, plan.parts().size());
        long journalBytes = built * this.sizing.journalMib() * MIB;
        Long fastFree = machine == null ? null : machine.fastFree();
        if (machine != null && machine.fastSize() == null) {
            refusals.add(words("pool_fast_missing").withArg("server", nameOf(server)));
        } else if (fastFree != null && fastFree < journalBytes) {
            refusals.add(words("pool_fast_short").withArg("needed", journalBytes).withArg("free", fastFree));
        }
        return new Judged(plan, List.copyOf(drives), List.copyOf(refusals), built, journalBytes, fastFree);
    }

    /**
     * Judges one drive a pool is to take: known on the server and present, allowed at install, in no pool, and empty
     * or named to be erased; each reason it may not is added to {@code refusals}.
     *
     * @return its size, null for a drive the server does not have
     */
    @Nullable Long usableDrive(@NonNull Row server, @Nullable Row row, @NonNull String serial,
                               @Nullable PoolMachine machine, @NonNull List<String> confirmed,
                               @NonNull List<Microcopy> refusals) {
        PoolMachine.Disk disk = machine == null ? null : machine.disks().get(serial);
        if (row == null || row.get(HostDriveModel.MISSING_SINCE) != null || machine != null && disk == null) {
            refusals.add(words("pool_drive_unknown").withArg("serial", serial).withArg("server", nameOf(server)));
            return null;
        }
        if (!Boolean.TRUE.equals(row.get(HostDriveModel.POOL_ALLOWED))) {
            refusals.add(words("pool_drive_not_allowed").withArg("serial", serial));
        }
        refusals.addAll(holdings(server, row, serial, confirmed));
        return disk != null ? disk.sizeBytes() : Objects.requireNonNullElse(row.get(HostDriveModel.SIZE_BYTES), 0L);
    }

    /**
     * Previews a pool: the request judged against the server's machine read now, nothing touched.
     *
     * @return what the plan screen and the tool say: the plan, or every reason it is refused
     */
    public @NonNull Microcopy preview(@NonNull Row server, @NonNull Request request, @NonNull HostShell shell) {
        refreshDrives(server, shell);
        ServerProgram lacking = missingProgram(shell);
        if (lacking != null) {
            return words("pool_preview_refused").withArg("name", request.name())
                .withArg("refusals", programWords(server, lacking));
        }
        Read read = read(shell, NAME.matcher(request.name()).matches() ? request.name() : null, List.of());
        Judged judged = judge(server, request, read.machine(), read.refusal());
        return judged.refused() ? words("pool_preview_refused").withArg("name", request.name())
            .withArg("refusals", sentences(judged.refusals())) : previewWords(request.name(), judged);
    }

    /** @return what a plan that is made says: usable, protection, what waits and why, and the fast drives' share */
    @NonNull Microcopy previewWords(@NonNull String name, @NonNull Judged judged) {
        long protection = 0;
        for (DiskPoolPlanner.Slice slice : judged.plan().planned()) {
            protection += slice.heightMib() * DiskPoolPlanner.PROTECTION;
        }
        return words("pool_preview").withArg("name", name).withArg("usable", judged.plan().usableMib() * MIB)
            .withArg("protection", protection * MIB).withArg("waiting", waitingWords(judged.plan()))
            .withArg("now", judged.journalBytes())
            .withArg("all", judged.plan().parts().size() * this.sizing.journalMib() * MIB)
            .withArg("parts", judged.plan().parts().size()).withArg("built", judged.built());
    }

    /**
     * Judges a replacement from the pool's rows and what its machine holds now, touching nothing: the pool ready and
     * free, the old drive one of its members, the new one allowed, present, in no pool, empty or named, and large
     * enough for every part the old one carries (the planner's rule), no built part stopped.
     *
     * @param machine what pool-read said now, null when it could not be read
     * @param helper  why it could not be read, in words
     */
    public @NonNull Judgement judge(@NonNull Row server, @NonNull Replacement asked, @Nullable PoolMachine machine,
                                    @Nullable Microcopy helper) {
        List<Microcopy> refusals = new ArrayList<>();
        int serverId = server.get(HostModel.ID);
        Row pool = NAME.matcher(asked.name()).matches()
            ? Models.get(DiskPoolModel.class).findNamed(serverId, asked.name()) : null;
        if (pool == null) {
            refusals.add(words("pool_unknown").withArg("name", asked.name()).withArg("server", nameOf(server)));
            return new Judgement(List.copyOf(refusals), null, null, false, List.of(), List.of());
        }
        if (machine == null) {
            refusals.add(helper != null ? helper : words("pool_helper_unanswered").withArg("detail", "-"));
        }
        Row journal = Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID));
        if (journal != null) {
            refusals.add(words("pool_busy").withArg("name", asked.name()));
        } else if (State.ofToken(pool.get(DiskPoolModel.STATE)) != State.READY) {
            refusals.add(words("pool_not_ready").withArg("name", asked.name())
                .withArg("state", words("pool_state_" + Objects.toString(pool.get(DiskPoolModel.STATE), "unknown"))));
        }
        List<Row> parts = Models.get(DiskPoolPartModel.class).findByPoolId(pool.get(DiskPoolModel.ID));
        List<Integer> carries = new ArrayList<>();
        Set<String> members = new LinkedHashSet<>();
        for (Row part : parts) {
            members.addAll(membersOf(part));
            if (membersOf(part).contains(asked.old())) {
                carries.add(part.get(DiskPoolPartModel.NUMBER));
            }
        }
        if (carries.isEmpty()) {
            refusals.add(words("pool_drive_no_member").withArg("serial", asked.old()).withArg("name", asked.name()));
        }
        Map<String, Row> rows = driveRows(serverId);
        Long size = null;
        if (asked.with().equals(asked.old())) {
            refusals.add(words("pool_drive_twice").withArg("serial", asked.with()));
        } else if (members.contains(asked.with()) || rows.get(asked.with()) != null
                && rows.get(asked.with()).get(HostDriveModel.POOL_ID) != null) {
            refusals.add(words("pool_drive_in_pool").withArg("serial", asked.with()));
        } else {
            size = this.usableDrive(server, rows.get(asked.with()), asked.with(), machine, asked.confirmed(), refusals);
        }
        // The built parts it carries, the least protected first; one that has stopped refuses everything.
        Map<Integer, Integer> missing = new HashMap<>();
        boolean swap = machine != null && machine.disks().containsKey(asked.old());
        List<Integer> order = new ArrayList<>();
        for (Row part : parts) {
            int number = part.get(DiskPoolPartModel.NUMBER);
            if (!Boolean.TRUE.equals(part.get(DiskPoolPartModel.BUILT)) || !carries.contains(number)) {
                continue;
            }
            PoolMachine.Array array = machine == null ? null : machine.arrays().get(number);
            if (machine != null && (array == null || "inactive".equals(array.state()))) {
                refusals.add(words("pool_part_stopped").withArg("number", number).withArg("name", asked.name()));
                continue;
            }
            order.add(number);
            if (array != null) {
                missing.put(number, Math.max(array.degraded(), missingOf(part, array).size()));
                swap &= array.members().contains(asked.old());
            }
        }
        order.sort(Comparator.comparing((Integer number) -> -missing.getOrDefault(number, 0))
            .thenComparing(number -> number));
        DiskPoolPlanner.Plan after = null;
        if (size != null && !carries.isEmpty()) {
            List<DiskPoolPlanner.Drive> drives = new ArrayList<>();
            for (String serial : members) {
                PoolMachine.Disk disk = machine == null ? null : machine.disks().get(serial);
                Row row = rows.get(serial);
                drives.add(new DiskPoolPlanner.Drive(serial, disk != null ? disk.sizeBytes()
                    : row == null ? 0L : Objects.requireNonNullElse(row.get(HostDriveModel.SIZE_BYTES), 0L)));
            }
            long partMib = pool.get(DiskPoolModel.PART_MIB);
            long unitMib = unitOf(pool);
            DiskPoolPlanner.Change change = DiskPoolPlanner.replace(DiskPoolPlanner.plan(drives, partMib, unitMib),
                drives, order.size(), asked.old(), new DiskPoolPlanner.Drive(asked.with(), size), !swap, partMib,
                unitMib);
            if (change.refusal() != null) {
                refusals.add(change.refusal());
            }
            after = change.after();
        }
        return new Judgement(List.copyOf(refusals), pool, after, swap, List.copyOf(order), List.copyOf(carries));
    }

    /**
     * Previews a replacement: judged against the machine read now, nothing touched.
     *
     * @return how it runs and what the pool has afterwards, or every reason it is refused
     */
    public @NonNull Microcopy preview(@NonNull Row server, @NonNull Replacement asked, @NonNull HostShell shell) {
        refreshDrives(server, shell);
        ServerProgram lacking = missingProgram(shell);
        if (lacking != null) {
            return words("pool_replace_refused").withArg("name", asked.name())
                .withArg("refusals", programWords(server, lacking));
        }
        Judgement judged = this.judgeNow(server, asked, shell);
        if (judged.refused()) {
            return words("pool_replace_refused").withArg("name", asked.name())
                .withArg("refusals", sentences(judged.refusals()));
        }
        return words(judged.swap() ? "pool_replace_preview_swap" : "pool_replace_preview_rebuild")
            .withArg("name", asked.name()).withArg("old", asked.old()).withArg("with", asked.with())
            .withArg("parts", judged.order().size())
            .withArg("usable", Objects.requireNonNull(judged.after()).usableMib() * MIB)
            .withArg("waiting", waitingWords(judged.after()));
    }

    /** @return a replacement judged against what the machine holds of its pool now */
    private @NonNull Judgement judgeNow(@NonNull Row server, @NonNull Replacement asked, @NonNull HostShell shell) {
        Row pool = NAME.matcher(asked.name()).matches()
            ? Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), asked.name()) : null;
        if (pool == null) {
            return this.judge(server, asked, null, null);
        }
        Read read = read(shell, asked.name(), arraysOf(partsOf(pool)));
        return this.judge(server, asked, read.machine(), read.refusal());
    }

    // -- making ---------------------------------------------------------------------------------------------------

    /**
     * Makes a pool: judged first, every refusal said before anything is touched; then its rows and journal written and
     * its steps run, each recorded before it acts.
     *
     * @throws Violations every refusal, the pool being busy, or the making's failure: taken apart when the server
     *                    answered, left to the journal when it stopped answering
     */
    public @NonNull Made make(@NonNull Row server, @NonNull Request request, @NonNull HostShell shell,
                              @NonNull Progress progress) {
        if (!NAME.matcher(request.name()).matches()) {
            throw Violations.ofForm(words("pool_name_invalid").withArg("name", request.name()));
        }
        Lease lease = leases().acquireReentrant(keyOf(server, request.name()), 0);
        if (lease == null) {
            throw Violations.ofForm(words("pool_busy").withArg("name", request.name()));
        }
        try {
            requirePrograms(server, shell);
            refreshDrives(server, shell);
            Read read = read(shell, request.name(), List.of());
            Judged judged = judge(server, request, read.machine(), read.refusal());
            if (judged.refused()) {
                throw Violations.ofForm(sentences(judged.refusals()));
            }
            PoolMachine machine = Objects.requireNonNull(read.machine());
            // The pool's rows and its journal in one transaction: a pool without its journal would read as made.
            Row[] written = Models.get(DiskPoolModel.class).getResolvedDatasource().inTransaction(() -> {
                Row pool = record(server, request, judged);
                Row journal = Models.get(DiskPoolJournalModel.class).createEmptyRow();
                journal.set(DiskPoolJournalModel.POOL_ID, pool.get(DiskPoolModel.ID));
                journal.set(DiskPoolJournalModel.OPERATION, DiskPoolWorks.MAKE.token());
                journal.set(DiskPoolJournalModel.PHASE, DiskPoolSteps.Phase.FORWARD.token());
                journal.set(DiskPoolJournalModel.STEP, DiskPoolWorks.making(judged.built()).get(0).token());
                journal.set(DiskPoolJournalModel.PLAN, this.planText(request, judged));
                journal.set(DiskPoolJournalModel.BEFORE, before(machine, request.drives()));
                Models.get(DiskPoolJournalModel.class).save(journal);
                return new Row[] {pool, journal};
            });
            DiskPoolRun run = new DiskPoolRun(this, server, written[0], written[1], shell, progress, true);
            Microcopy words = this.forward(run, DiskPoolWorks.MAKE);
            return new Made(Objects.requireNonNull(Models.get(DiskPoolModel.class)
                .findById(written[0].get(DiskPoolModel.ID))), words);
        } finally {
            lease.release();
        }
    }

    /**
     * Replaces a drive of a pool: judged first, every refusal said before anything is touched; then its journal
     * written and its steps run, each recorded before it acts: the new drive cut, each built part rebuilt onto it (or
     * copied while the old one serves), the least protected first, and the old drive released.
     *
     * @throws Violations every refusal, the pool being busy, a stop, or a failure; a replacement is never undone, and
     *                    one that failed while its new drive is there goes on at the server's next contact
     */
    public @NonNull Microcopy replace(@NonNull Row server, @NonNull Replacement asked, @NonNull HostShell shell,
                                      @NonNull Progress progress) {
        if (!NAME.matcher(asked.name()).matches()) {
            throw Violations.ofForm(words("pool_name_invalid").withArg("name", asked.name()));
        }
        Lease lease = leases().acquireReentrant(keyOf(server, asked.name()), 0);
        if (lease == null) {
            throw Violations.ofForm(words("pool_busy").withArg("name", asked.name()));
        }
        try {
            requirePrograms(server, shell);
            refreshDrives(server, shell);
            Judgement judged = this.judgeNow(server, asked, shell);
            if (judged.refused()) {
                throw Violations.ofForm(sentences(judged.refusals()));
            }
            Row pool = Objects.requireNonNull(judged.pool());
            Map<String, Object> plan = new LinkedHashMap<>();
            plan.put("old", asked.old());
            plan.put("with", asked.with());
            plan.put("swap", judged.swap());
            plan.put("order", judged.order());
            plan.put("carries", judged.carries());
            plan.put("confirmed", asked.confirmed());
            Row journal = Models.get(DiskPoolJournalModel.class).createEmptyRow();
            journal.set(DiskPoolJournalModel.POOL_ID, pool.get(DiskPoolModel.ID));
            journal.set(DiskPoolJournalModel.OPERATION, DiskPoolWorks.REPLACE.token());
            journal.set(DiskPoolJournalModel.PHASE, DiskPoolSteps.Phase.FORWARD.token());
            journal.set(DiskPoolJournalModel.STEP, DiskPoolKinds.CLAIM_DRIVE.token());
            journal.set(DiskPoolJournalModel.PLAN, Zenit.DRY.toJson(plan));
            journal.set(DiskPoolJournalModel.BEFORE, before(read(shell, asked.name(), List.of()).machine(),
                List.of(asked.old(), asked.with())));
            Models.get(DiskPoolJournalModel.class).save(journal);
            return this.forward(new DiskPoolRun(this, server, pool, journal, shell, progress, true),
                DiskPoolWorks.REPLACE);
        } finally {
            lease.release();
        }
    }

    /**
     * Runs a work's steps in order, the journal written before each acts. A making that fails while the server answers
     * is taken apart; any other work keeps its journal for the next settle; a stop of a work that is never undone ends
     * it where it stands.
     *
     * @return what the work says once done
     * @throws Violations what stopped it, in words
     */
    @NonNull Microcopy forward(@NonNull DiskPoolRun run, DiskPoolSteps.@NonNull Work work) {
        Row journal = run.journal();
        String name = run.name();
        List<DiskPoolSteps.Step> steps = work.steps(run);
        try {
            for (DiskPoolSteps.Step step : steps) {
                if (run.progress().stopRequested()) {
                    throw new DiskPoolRun.Stopped();
                }
                journal.set(DiskPoolJournalModel.STEP, step.token());
                journal.set(DiskPoolJournalModel.ABOUT, step.kind().about(run, step.part()));
                Models.get(DiskPoolJournalModel.class).save(journal);
                Microcopy done = step.kind().act(run, step.part());
                if (DiskPoolSteps.closesStage(steps, step)) {
                    run.progress().stepDone(step.kind().stage(), done);
                }
            }
        } catch (DiskPoolRun.NotYet waiting) {
            throw waiting;
        } catch (RuntimeException failed) {
            String reached = journal.get(DiskPoolJournalModel.STEP);
            if (!answers(run.shell())) {
                Blast.log("POOLS:", work.token(), "of", name, "on", run.serverName(), "stopped at", reached,
                    "while the server stopped answering; its journal settles it -", failed.getMessage());
                throw Violations.ofForm(words(work.undoneOnFailure() ? "pool_failed_waiting" : "pool_work_waiting")
                    .withArg("name", name).withArg("server", run.serverName()));
            }
            if (!work.undoneOnFailure()) {
                if (failed instanceof DiskPoolRun.Stopped) {
                    Models.get(DiskPoolJournalModel.class).delete(journal);
                    this.observeOne(run.server(), run.pool(), run.shell());
                    throw Violations.ofForm(words("pool_work_stopped").withArg("name", name)
                        .withArg("step", reached));
                }
                Blast.log("POOLS:", work.token(), "of", name, "on", run.serverName(), "failed at", reached,
                    "; its journal goes on at the next contact -", failed.getMessage());
                throw Violations.ofForm(words("pool_work_failed").withArg("name", name)
                    .withArg("error", errorOf(failed)));
            }
            Blast.log("POOLS:", work.token(), "of", name, "on", run.serverName(), "failed at", reached,
                "; taking it apart -", failed.getMessage());
            try {
                this.takeApart(run.server(), run.pool(), journal, run.shell(), work);
            } catch (RuntimeException stuck) {
                Blast.log("POOLS: could not take apart", name, "on", run.serverName(), "; its journal settles it -",
                    stuck.getMessage());
                throw Violations.ofForm(words("pool_failed_stuck").withArg("name", name)
                    .withArg("server", run.serverName()).withArg("error", errorOf(failed)));
            }
            throw Violations.ofForm(words("pool_failed_undone").withArg("name", name).withArg("error", errorOf(failed)));
        }
        Models.get(DiskPoolJournalModel.class).delete(journal);
        this.observeOne(run.server(), Objects.requireNonNull(Models.get(DiskPoolModel.class)
            .findById(run.pool().get(DiskPoolModel.ID))), run.shell());
        return work.finished(run);
    }

    /**
     * Takes a pool apart on request: refused unless the name is typed again and nothing uses its storage area (an
     * app's folder, a kept thing in the trash, a move: the area's own rules say what); then everything it made is
     * taken apart, its drives given back empty, and they stay allowed for a pool.
     *
     * @throws Violations every refusal, said before anything on the machine is touched
     */
    public @NonNull Microcopy takeApart(@NonNull Row server, @NonNull String name, @Nullable String typed,
                                        @NonNull HostShell shell) {
        Row pool = NAME.matcher(name).matches()
            ? Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), name) : null;
        if (pool == null) {
            throw Violations.ofForm(words("pool_unknown").withArg("name", name).withArg("server", nameOf(server)));
        }
        if (!name.equals(typed)) {
            throw Violations.ofForm(words("pool_confirm_name").withArg("name", name));
        }
        Lease lease = leases().acquireReentrant(keyOf(server, name), 0);
        if (lease == null) {
            throw Violations.ofForm(words("pool_busy").withArg("name", name));
        }
        try {
            if (Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID)) != null) {
                throw Violations.ofForm(words("pool_busy").withArg("name", name));
            }
            requirePrograms(server, shell);
            String mount = pool.get(DiskPoolModel.MOUNT_POINT);
            for (StorageAreas.Area area : StorageAreas.of(server)) {
                if (area.root().equals(mount)) {
                    // Refused naming what uses it, before anything on the machine is touched; the area itself is given
                    // up only once the machine let go of the mount.
                    StorageAreas.requireUnused(server, mount);
                }
            }
            try {
                this.takeApart(server, pool, null, shell, DiskPoolWorks.TAKE_APART);
            } catch (Violations refused) {
                throw refused;
            } catch (RuntimeException failed) {
                // A refusal of the machine (the pool held open, so it stays mounted with its unit): said in its words;
                // the journal going back stays and the next contact tries again.
                Blast.log("POOLS: taking apart", name, "on", nameOf(server), "stopped -", failed.getMessage());
                throw Violations.ofForm(words("pool_work_failed").withArg("name", name)
                    .withArg("error", errorOf(failed)));
            }
            return words("pool_taken_apart").withArg("name", name).withArg("server", nameOf(server));
        } finally {
            lease.release();
        }
    }

    /**
     * Takes apart what a pool's operation made, last made first, and forgets the pool: its area given up, its volume,
     * arrays and journals removed, and every drive it cut given back empty; a drive it never cut keeps what it holds.
     * The layout is the pool's stored parts, every planned one with its array UUID, so it is the same however far the
     * making came, and only the pool's own arrays are touched.
     *
     * @param journal the operation's journal, null for a pool no operation works on: one going back is written first,
     *                so a power cut in its middle is settled the same way
     * @param work    the work a journal written here names
     */
    void takeApart(@NonNull Row server, @NonNull Row pool, @Nullable Row journal, @NonNull HostShell shell,
                   DiskPoolSteps.@NonNull Work work) {
        String name = pool.get(DiskPoolModel.NAME);
        String mount = pool.get(DiskPoolModel.MOUNT_POINT);
        Row undo = journal;
        if (undo == null) {
            undo = Models.get(DiskPoolJournalModel.class).createEmptyRow();
            undo.set(DiskPoolJournalModel.POOL_ID, pool.get(DiskPoolModel.ID));
            undo.set(DiskPoolJournalModel.OPERATION, work.token());
            undo.set(DiskPoolJournalModel.STEP, DiskPoolKinds.CLAIM.token());
            undo.set(DiskPoolJournalModel.PLAN, "{}");
        }
        undo.set(DiskPoolJournalModel.PHASE, DiskPoolSteps.Phase.UNDO.token());
        undo.set(DiskPoolJournalModel.ABOUT, "take apart hoh_" + name + " and the arrays " + String.join(" ",
            arraysOf(partsOf(pool))));
        Models.get(DiskPoolJournalModel.class).save(undo);
        pool.set(DiskPoolModel.STATE, State.TAKING_APART.token());
        Models.get(DiskPoolModel.class).save(pool);
        List<Row> parts = new ArrayList<>(partsOf(pool));
        List<String> volume = new ArrayList<>(List.of(name, "remove"));
        volume.addAll(arraysOf(parts));
        // AIDEV-NOTE: the area is given up only after the arm unmounted the pool: a mount the machine keeps (something
        // holds it open) refuses here and the area stays registered with its folders' rules intact.
        arm(shell, PrivilegedHelper.Verb.POOL_VOLUME, volume.toArray(String[]::new));
        for (StorageAreas.Area area : StorageAreas.of(server)) {
            if (area.root().equals(mount)) {
                StorageAreas.unregister(server, mount);
            }
        }
        PoolMachine machine = Objects.requireNonNull(read(shell, name, arraysOf(parts)).machine(),
            "the server stopped answering");
        Collections.reverse(parts);
        Set<String> drives = new LinkedHashSet<>();
        for (Row part : parts) {
            int number = part.get(DiskPoolPartModel.NUMBER);
            List<String> args = new ArrayList<>(List.of(name, "remove", String.valueOf(number),
                part.get(DiskPoolPartModel.ARRAY_UUID)));
            for (String serial : membersOf(part)) {
                drives.add(serial);
                PoolMachine.Disk disk = machine.disks().get(serial);
                if (disk != null && disk.partitions().containsValue(PREFIX + name + "-p" + number)) {
                    args.add(serial);
                }
            }
            arm(shell, PrivilegedHelper.Verb.POOL_PART, args.toArray(String[]::new));
            if (machine.fastSize() != null) {
                arm(shell, PrivilegedHelper.Verb.POOL_JOURNAL, name, "remove", String.valueOf(number));
            }
        }
        // A drive that left the pool while it was gone (a replaced one plugged in again) still carries the pool's
        // partitions under its own UUIDs: given back empty too. One with a partition of another array of the same
        // name (foreign) is never touched.
        for (PoolMachine.Disk disk : machine.disks().values()) {
            boolean ours = disk.partitions().values().stream().anyMatch(label -> label.startsWith(PREFIX + name + "-p"));
            boolean foreign = machine.foreign().stream()
                .anyMatch(found -> disk.partitions().containsKey(found.substring(found.lastIndexOf(' ') + 1)));
            if (ours && !foreign) {
                drives.add(disk.serial());
            }
        }
        List<String> released = new ArrayList<>(drives);
        Collections.sort(released);
        for (String serial : released) {
            if (machine.disks().containsKey(serial)) {
                arm(shell, PrivilegedHelper.Verb.POOL_CLAIM, name, serial, "release");
            }
        }
        forget(pool);
        HostAlerts.of(server).forget(LATCH + name, alertAbout(server, name), null);
        Blast.log("POOLS: took apart", name, "on", nameOf(server));
    }

    /** @return the first program a disk pool runs that the server lacks now, null when it has each (or is silent) */
    static @Nullable ServerProgram missingProgram(@NonNull HostShell shell) {
        List<ServerProgram> programs = ProgramUses.DISK_POOLS.programs();
        Map<String, Boolean> asked = ServerProgramCheck.ask(shell, programs);
        for (ServerProgram program : programs) {
            if (Boolean.FALSE.equals(asked.get(program.command()))) {
                return program;
            }
        }
        return null;
    }

    /**
     * Refuses pool work on a server that lacks one of the programs it runs, before anything is touched.
     *
     * @throws be.elevenways.zenit.common.refusal.DomainRefusal {@code HOST_PROGRAM_MISSING}, in the program home's
     *         words
     */
    static void requirePrograms(@NonNull Row server, @NonNull HostShell shell) {
        ServerProgram lacking = missingProgram(shell);
        if (lacking != null) {
            throw ServerPrograms.refusal(lacking, ServerPrograms.nameOf(server), words("pool_program_consequence"));
        }
    }

    /** @return the words of pool work refused for a missing program */
    static @NonNull Microcopy programWords(@NonNull Row server, @NonNull ServerProgram lacking) {
        return ServerPrograms.missingWords(lacking, ServerPrograms.nameOf(server), words("pool_program_consequence"));
    }

    /** Records the server's drives as its helper's inventory reads them now, so a judgement stands on fresh facts. */
    static void refreshDrives(@NonNull Row server, @NonNull HostShell shell) {
        HostShell.Result result = shell.run(HostDrives.lines(shell));
        List<HostDrives.Listed> listed = HostDrives.parse(result.text(), result.exitCode());
        if (listed != null) {
            HostDrives.record(server, new HostStorage.Read(Map.of(), listed), Now.instant());
        }
    }

    // -- the spare reserve ----------------------------------------------------------------------------------------

    /** A pool's spare reserve as its row and journal say it. */
    public enum Spare {

        /** It keeps none: a failed drive waits for a person. */
        OFF,

        /** It keeps one: a failed drive is rebuilt onto it by itself. */
        KEPT,

        /** It wants one and its volume holds more than one failure would leave: used up, or never freed. */
        SHORT,

        /** A failed drive is being rebuilt onto it now. */
        REBUILDING,

        /** More drives are gone than it takes: one failed drive only, so it waits for a person to replace one. */
        WAITING
    }

    /** @return the pool's spare reserve as its row and its open journal say it */
    static @NonNull Spare spareOf(@NonNull Row pool, @Nullable Row journal) {
        if (!Boolean.TRUE.equals(pool.get(DiskPoolModel.RESERVE))) {
            return Spare.OFF;
        }
        if (journal != null && DiskPoolWorks.ONTO_RESERVE.token().equals(journal.get(DiskPoolJournalModel.OPERATION))) {
            return Spare.REBUILDING;
        }
        StorageHealth health = StorageHealth.ofToken(pool.get(DiskPoolModel.HEALTH));
        if (health == StorageHealth.UNPROTECTED || health == StorageHealth.FAULTED) {
            return Spare.WAITING;
        }
        Long missing = pool.get(DiskPoolModel.RESERVE_MISSING);
        return missing != null && missing > 0 ? Spare.SHORT : Spare.KEPT;
    }

    /** @return the stored parts as the planner's parts: numbers, ranges and members as recorded now */
    static @NonNull List<DiskPoolPlanner.Part> plannedParts(@NonNull List<Row> parts) {
        List<DiskPoolPlanner.Part> planned = new ArrayList<>();
        for (Row part : parts) {
            planned.add(new DiskPoolPlanner.Part(part.get(DiskPoolPartModel.NUMBER), part.get(DiskPoolPartModel.LO_MIB),
                part.get(DiskPoolPartModel.HI_MIB), membersOf(part)));
        }
        return planned;
    }

    /**
     * The most the pool's volume may hold while it keeps a reserve: the planner's figure scaled by what md and LVM
     * really give of a built part once it is made anew one narrower, whole extents.
     *
     * AIDEV-NOTE: the planner counts parts by their height; a built part offers its members less md's data offset
     * and LVM's metadata, and its narrowed remake keeps LVM's share whole on fewer data members. The drill showed a
     * share taken from the parts as built overshoots: the move of the last narrowed part lacked 8 MiB. So the share
     * is that of the worst built part as it will be narrowed: its real bytes per data member, one data member fewer,
     * one extent less.
     */
    static long capBytes(@NonNull List<Row> parts, @NonNull PoolMachine machine) {
        DiskPoolPlanner.Reserve reserve = DiskPoolPlanner.reserve(plannedParts(parts));
        double share = 1;
        for (DiskPoolPlanner.Part part : plannedParts(parts)) {
            PoolMachine.Array array = machine.arrays().get(part.number());
            int narrowed = part.members().size() - 1 - DiskPoolPlanner.PROTECTION;
            if (array == null || array.pvSize() == null || part.members().size() - 1 < DiskPoolPlanner.LEAST_DRIVES) {
                continue;
            }
            double real = (double) array.pvSize() / (narrowed + 1) * narrowed - DiskPoolGrowth.EXTENT;
            share = Math.min(share, real / ((double) part.heightMib() * MIB * narrowed));
        }
        long cap = (long) (reserve.keptMib() * MIB * share);
        return cap / DiskPoolGrowth.EXTENT * DiskPoolGrowth.EXTENT;
    }

    /** @return what the pool's volume holds beyond its reserve's cap, 0 when the reserve is kept, null unread */
    static @Nullable Long reserveMissing(@NonNull List<Row> parts, @NonNull PoolMachine machine) {
        if (machine.groupSize() == null || machine.groupFree() == null) {
            return null;
        }
        return Math.max(0, machine.groupSize() - machine.groupFree() - capBytes(parts, machine));
    }

    /**
     * Previews or switches a pool's spare reserve: on, the volume is shrunk to what one failure leaves (refused, with
     * what is missing, when its filesystem holds more); off, the volume grows over every built part again.
     *
     * @param keep    whether it keeps one
     * @param preview only judged and said, nothing touched
     * @throws Violations every refusal, before anything is touched
     */
    public @NonNull Microcopy reserve(@NonNull Row server, @NonNull String name, boolean keep, boolean preview,
                                      @NonNull HostShell shell) {
        Row pool = NAME.matcher(name).matches()
            ? Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), name) : null;
        if (pool == null) {
            throw Violations.ofForm(words("pool_unknown").withArg("name", name).withArg("server", nameOf(server)));
        }
        Lease lease = leases().acquireReentrant(keyOf(server, name), 0);
        if (lease == null) {
            throw Violations.ofForm(words("pool_busy").withArg("name", name));
        }
        try {
            if (Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID)) != null) {
                throw Violations.ofForm(words("pool_busy").withArg("name", name));
            }
            if (State.ofToken(pool.get(DiskPoolModel.STATE)) != State.READY) {
                throw Violations.ofForm(words("pool_not_ready").withArg("name", name).withArg("state",
                    words("pool_state_" + Objects.toString(pool.get(DiskPoolModel.STATE), "unknown"))));
            }
            requirePrograms(server, shell);
            List<Row> parts = partsOf(pool);
            Read read = read(shell, name, arraysOf(parts));
            if (read.machine() == null) {
                throw Violations.ofForm(Objects.requireNonNull(read.refusal()));
            }
            PoolMachine machine = read.machine();
            DiskPoolPlanner.Reserve planned = DiskPoolPlanner.reserve(plannedParts(parts));
            long cap = capBytes(parts, machine);
            long volume = Objects.requireNonNullElse(machine.groupSize(), 0L)
                - Objects.requireNonNullElse(machine.groupFree(), 0L);
            if (!keep) {
                Microcopy off = words("pool_reserve_off").withArg("name", name)
                    .withArg("usable", planned.usableMib() * MIB);
                if (!preview) {
                    Row last = null;
                    for (Row part : parts) {
                        if (machine.arrays().get((int) part.get(DiskPoolPartModel.NUMBER)) != null) {
                            last = part;
                        }
                    }
                    // The volume grows first and the record follows: a refused growth leaves the reserve as it was.
                    if (last != null) {
                        arm(shell, PrivilegedHelper.Verb.POOL_VOLUME, name, "extend",
                            String.valueOf((int) last.get(DiskPoolPartModel.NUMBER)),
                            last.get(DiskPoolPartModel.ARRAY_UUID));
                    }
                    pool.set(DiskPoolModel.RESERVE, false);
                    pool.set(DiskPoolModel.RESERVE_MISSING, null);
                    Models.get(DiskPoolModel.class).save(pool);
                    this.observeOne(server, pool, shell);
                }
                return off;
            }
            if (planned.keptMib() <= 0) {
                throw Violations.ofForm(words("pool_reserve_none").withArg("name", name));
            }
            long shrink = Math.max(0, volume - cap);
            Long least = machine.filesystemMin();
            if (shrink > 0 && (least == null || least > cap)) {
                throw Violations.ofForm(words("pool_reserve_short").withArg("name", name)
                    .withArg("missing", least == null ? shrink : least - cap));
            }
            Microcopy on = words("pool_reserve_on").withArg("name", name)
                .withArg("reserve", planned.reserveMib() * MIB).withArg("kept", planned.keptMib() * MIB)
                .withArg("usable", planned.usableMib() * MIB);
            Microcopy said = shrink <= 0 ? on : sentences(List.of(on,
                words("pool_reserve_shrinks").withArg("bytes", shrink)));
            if (!preview) {
                if (shrink > 0) {
                    arm(shell, PrivilegedHelper.Verb.POOL_VOLUME, name, "shrink", String.valueOf(cap));
                }
                pool.set(DiskPoolModel.RESERVE, true);
                pool.set(DiskPoolModel.RESERVE_MISSING, 0L);
                Models.get(DiskPoolModel.class).save(pool);
                this.observeOne(server, pool, shell);
            }
            return said;
        } finally {
            lease.release();
        }
    }

    /**
     * @return the one drive whose failure the reserve takes now, null when none should start: the reserve kept, the
     *         pool degraded by exactly one drive gone or thrown out, and no operation open on it
     */
    static @Nullable String failedOntoReserve(@NonNull Row pool, @NonNull List<Row> parts,
                                              @NonNull PoolMachine machine, @NonNull StorageHealth health) {
        if (health != StorageHealth.DEGRADED || spareOf(pool, null) != Spare.KEPT
                || Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID)) != null) {
            return null;
        }
        Set<String> failed = new LinkedHashSet<>();
        for (Row part : parts) {
            PoolMachine.Array array = machine.arrays().get((int) part.get(DiskPoolPartModel.NUMBER));
            if (Boolean.TRUE.equals(part.get(DiskPoolPartModel.BUILT)) && array != null) {
                failed.addAll(missingOf(part, array));
            }
        }
        return failed.size() == 1 ? failed.iterator().next() : null;
    }

    /**
     * Writes the rebuild onto the reserve before any command: the parts not built yet narrowed and listed to be
     * built, each built part the failed drive was in to be moved aside and made anew one narrower (or given back when
     * fewer than four drives are left), the emptiest first, and its journal.
     *
     * @return the journal
     */
    @NonNull Row recordOntoReserve(@NonNull Row pool, @NonNull List<Row> parts, @NonNull PoolMachine machine,
                                   @NonNull String failed) {
        return Models.get(DiskPoolModel.class).getResolvedDatasource().inTransaction(() -> {
            List<Integer> build = new ArrayList<>();
            List<Map<String, Object>> widen = new ArrayList<>();
            Map<Integer, Long> used = new HashMap<>();
            Set<String> survivors = new LinkedHashSet<>();
            for (Row part : parts) {
                int number = part.get(DiskPoolPartModel.NUMBER);
                List<String> members = membersOf(part);
                List<String> left = new ArrayList<>(members);
                left.remove(failed);
                PoolMachine.Array array = machine.arrays().get(number);
                if (array == null) {
                    if (members.contains(failed)) {
                        part.set(DiskPoolPartModel.MEMBERS, Zenit.DRY.toJson(left));
                        Models.get(DiskPoolPartModel.class).save(part);
                    }
                    if (left.size() >= DiskPoolPlanner.LEAST_DRIVES) {
                        build.add(number);
                        survivors.addAll(left);
                    }
                    continue;
                }
                if (!members.contains(failed)) {
                    survivors.addAll(members);
                    continue;
                }
                List<String> narrowed = DiskPoolPlanner.narrowed(members, failed);
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("part", number);
                entry.put("was_uuid", part.get(DiskPoolPartModel.ARRAY_UUID));
                entry.put("was_members", members);
                entry.put("uuid", newArrayUuid());
                entry.put("members", narrowed != null ? narrowed : left);
                entry.put("retire", narrowed == null);
                widen.add(entry);
                used.put(number, Objects.requireNonNullElse(array.pvUsed(), 0L));
                if (narrowed != null) {
                    survivors.addAll(narrowed);
                }
            }
            widen.sort(Comparator.comparing((Map<String, Object> entry) -> used.get((Integer) entry.get("part")))
                .thenComparing(entry -> (Integer) entry.get("part")));
            Map<String, Object> plan = new LinkedHashMap<>();
            plan.put("failed", failed);
            plan.put("survivors", List.copyOf(survivors));
            plan.put("build", build);
            plan.put("widen", widen);
            Row journal = Models.get(DiskPoolJournalModel.class).createEmptyRow();
            journal.set(DiskPoolJournalModel.POOL_ID, pool.get(DiskPoolModel.ID));
            journal.set(DiskPoolJournalModel.OPERATION, DiskPoolWorks.ONTO_RESERVE.token());
            journal.set(DiskPoolJournalModel.PHASE, DiskPoolSteps.Phase.FORWARD.token());
            journal.set(DiskPoolJournalModel.STEP, DiskPoolKinds.LET_GO.token());
            journal.set(DiskPoolJournalModel.PLAN, Zenit.DRY.toJson(plan));
            journal.set(DiskPoolJournalModel.BEFORE, before(machine, List.of(failed)));
            Models.get(DiskPoolJournalModel.class).save(journal);
            return journal;
        });
    }

    // -- what the watcher found -----------------------------------------------------------------------------------

    /** How long a mended or damaged block is said: a week, the scrub's rhythm, which finds a damage still there. */
    static final Duration DAMAGE_KEPT = Duration.ofDays(7);

    /** The most blocks a pool's row keeps. */
    static final int DAMAGE_MOST = 32;

    /**
     * Records a block the watcher mended or could not, newest last, dropping those older than {@link #DAMAGE_KEPT}.
     *
     * @param file    the file it belongs to, as a path below the pool's mount
     * @param member  the serial of the drive that held it wrong, null when it could not be told
     * @param refused why the helper refused to write the mended page, in its own words; null when it was not asked
     */
    static void recordDamage(@NonNull Row pool, @NonNull String file, int part, @Nullable String member,
                             boolean mended, @Nullable String refused) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("file", file);
        entry.put("part", part);
        entry.put("member", member);
        entry.put("mended", mended);
        if (refused != null) {
            entry.put("refused", refused);
        }
        remember(pool, entry);
    }

    /** Records what a part's finished array check counted that does not match its parity, in sectors. */
    static void recordMismatch(@NonNull Row pool, int part, long sectors) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("part", part);
        entry.put("mismatch", sectors);
        entry.put("mended", false);
        remember(pool, entry);
    }

    private static void remember(@NonNull Row pool, @NonNull Map<String, Object> entry) {
        List<Map<String, Object>> kept = new ArrayList<>(damageOf(pool));
        entry.put("at", Now.instant().getEpochSecond());
        kept.add(entry);
        while (kept.size() > DAMAGE_MOST) {
            kept.remove(0);
        }
        pool.set(DiskPoolModel.DAMAGE, Zenit.DRY.toJson(kept));
        Models.get(DiskPoolModel.class).save(pool);
    }

    /** @return the blocks the pool's row holds from the last {@link #DAMAGE_KEPT}, oldest first */
    static @NonNull List<Map<String, Object>> damageOf(@NonNull Row pool) {
        List<Map<String, Object>> damage = new ArrayList<>();
        String stored = pool.get(DiskPoolModel.DAMAGE);
        if (stored == null || !(Zenit.DRY.parseJsonTree(stored) instanceof List<?> listed)) {
            return damage;
        }
        long since = Now.instant().minus(DAMAGE_KEPT).getEpochSecond();
        for (Object entry : listed) {
            if (entry instanceof Map<?, ?> block && block.get("at") instanceof Number at && at.longValue() >= since) {
                Map<String, Object> copy = new LinkedHashMap<>();
                block.forEach((key, value) -> copy.put(String.valueOf(key), value));
                damage.add(copy);
            }
        }
        return damage;
    }

    /**
     * @param parts the pool's parts as recorded, whose missing drives the reserve's words count
     * @return what a pool says beside its health: its reserve, and per file the blocks mended ("1 block of film
     *         repaired") or the file named damaged
     */
    static @NonNull List<Microcopy> moreWords(@NonNull Row pool, @Nullable Row journal, @NonNull List<Row> parts) {
        List<Microcopy> more = new ArrayList<>();
        switch (spareOf(pool, journal)) {
            case OFF -> {
            }
            case KEPT -> more.add(words("pool_reserve_kept"));
            case SHORT -> more.add(words("pool_reserve_used").withArg("missing",
                Objects.requireNonNullElse(pool.get(DiskPoolModel.RESERVE_MISSING), 0L)));
            case REBUILDING -> more.add(words("pool_reserve_rebuilding"));
            case WAITING -> more.add(words("pool_reserve_waits").withArg("missing", missingDrives(parts).size()));
        }
        Map<String, Integer> mended = new LinkedHashMap<>();
        Map<String, String> damaged = new LinkedHashMap<>();
        for (Map<String, Object> block : damageOf(pool)) {
            if (block.get("mismatch") instanceof Number sectors) {
                more.add(words("pool_part_mismatch").withArg("number", ((Number) block.get("part")).intValue())
                    .withArg("count", sectors.longValue()));
                continue;
            }
            String file = String.valueOf(block.get("file"));
            if (Boolean.TRUE.equals(block.get("mended"))) {
                mended.merge(file, 1, Integer::sum);
                // A file mended after it was named damaged (a refused write, its block complained of again) is whole.
                damaged.remove(file);
            } else {
                damaged.put(file, block.get("refused") == null ? "" : String.valueOf(block.get("refused")));
            }
        }
        mended.forEach((file, count) -> more.add(words("pool_blocks_mended").withArg("count", count)
            .withArg("file", file)));
        damaged.forEach((file, refused) -> more.add(refused.isEmpty() ? words("pool_file_damaged")
            .withArg("file", file) : words("pool_file_damaged_refused").withArg("file", file)
            .withArg("reason", refused)));
        return more;
    }

    /** @return whether the pool's row holds a damaged file of the last week that was not mended */
    static boolean holdsDamage(@NonNull Row pool) {
        return damageOf(pool).stream().anyMatch(block -> block.get("file") != null
            && !Boolean.TRUE.equals(block.get("mended")));
    }

    // -- coming back ----------------------------------------------------------------------------------------------

    /**
     * Settles every pool of a server an operation left in its middle (a restart of Hohenheim or of the server, a power
     * cut): by its journal and what the machine holds now, each is finished, dropped, held or taken apart; a pool
     * another holder works on, or a server that does not answer, waits for the next call. A step that waits on the
     * kernel (a rebuild) is not waited for: its journal stays, saying how far it is.
     *
     * AIDEV-NOTE: a work that is finished runs ALL its steps again, never only those from the journal's step on: every
     * step asks the machine first, so a done step changes nothing, and a part built before the cut may not have been
     * assembled by the boot (its journal volume came after its members), which only its own step assembles again.
     *
     * @return what each settled pool says
     */
    public @NonNull List<Microcopy> settle(@NonNull Row server, @NonNull HostShell shell) {
        List<Microcopy> settled = new ArrayList<>();
        int serverId = server.get(HostModel.ID);
        for (Row pool : Models.get(DiskPoolModel.class).findByServerId(serverId)) {
            Row journal = Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID));
            if (journal == null || !leases().canAcquireHere()) {
                continue;
            }
            String name = pool.get(DiskPoolModel.NAME);
            Lease lease = leases().acquireReentrant(keyOf(server, name), 0);
            if (lease == null) {
                continue;
            }
            try {
                PoolMachine machine = read(shell, name, arraysOf(partsOf(pool))).machine();
                if (machine == null) {
                    continue;
                }
                String operation = journal.get(DiskPoolJournalModel.OPERATION);
                DiskPoolSteps.Decision decision = DiskPoolSteps.decide(journal.get(DiskPoolJournalModel.PHASE),
                    operation, journal.get(DiskPoolJournalModel.STEP), planOf(journal), machine.disks().keySet());
                Blast.log("POOLS: settling", operation, "on", name, "on", nameOf(server), "at",
                    journal.get(DiskPoolJournalModel.STEP), "->", decision);
                DiskPoolSteps.Work work = DiskPoolWorks.ofToken(operation);
                switch (decision) {
                    case FINISH -> settled.add(this.forward(new DiskPoolRun(this, server, pool, journal, shell,
                        Progress.NONE, false), Objects.requireNonNull(work)));
                    case TAKE_APART -> {
                        this.takeApart(server, pool, journal, shell, work != null ? work : DiskPoolWorks.MAKE);
                        settled.add(words("pool_settled_taken_apart").withArg("name", name)
                            .withArg("server", nameOf(server)));
                    }
                    case DROP -> {
                        // Only a known work decides DROP (DiskPoolSteps.decide holds an unknown one); it tidies first.
                        Microcopy dropped = Objects.requireNonNull(work).dropped(new DiskPoolRun(this, server, pool,
                            journal, shell, Progress.NONE, false));
                        Models.get(DiskPoolJournalModel.class).delete(journal);
                        this.observeOne(server, pool, shell);
                        settled.add(dropped);
                    }
                    case HOLD -> settled.add(words("pool_settled_held").withArg("name", name)
                        .withArg("operation", Objects.toString(operation, "-"))
                        .withArg("step", Objects.toString(journal.get(DiskPoolJournalModel.STEP), "-")));
                }
            } catch (DiskPoolRun.NotYet waiting) {
                settled.add(waiting.words());
            } catch (Violations failed) {
                settled.add(wordsOf(failed));
            } catch (RuntimeException stuck) {
                // One pool that could not be settled (its helper failed while the server answers) leaves the others
                // to be settled; its journal stays for the next contact.
                Blast.log("POOLS: could not settle", name, "on", nameOf(server), "-", stuck.getMessage());
                settled.add(words("pool_failed_stuck").withArg("name", name).withArg("server", nameOf(server))
                    .withArg("error", errorOf(stuck)));
            } finally {
                lease.release();
            }
        }
        return settled;
    }

    /**
     * What the storage sweep asks of a server on every contact: its interrupted pools settled, then every pool's
     * state, health and parts read back from the machine; a server without pools is asked nothing.
     */
    public static void observe(@NonNull Row server) {
        if (Models.get(DiskPoolModel.class).findByServerId(server.get(HostModel.ID)).isEmpty()) {
            return;
        }
        new DiskPools().observe(server, HostShell.forHost(server));
    }

    /** {@link #observe(Row)} through {@code shell}. */
    void observe(@NonNull Row server, @NonNull HostShell shell) {
        try {
            this.settle(server, shell);
            for (Row pool : Models.get(DiskPoolModel.class).findByServerId(server.get(HostModel.ID))) {
                if (Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID)) != null
                        || !leases().canAcquireHere()) {
                    continue;
                }
                Lease lease = leases().acquireReentrant(keyOf(server, pool.get(DiskPoolModel.NAME)), 0);
                if (lease == null) {
                    continue;
                }
                try {
                    Row seen = this.observeOne(server, pool, shell);
                    if (State.ofToken(seen.get(DiskPoolModel.STATE)) == State.READY && Models.get(
                            DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID)) == null) {
                        try {
                            DiskPoolMending.mend(seen, shell);
                        } catch (RuntimeException unread) {
                            Blast.log("POOLS: the watcher of", pool.get(DiskPoolModel.NAME), "did not read -",
                                unread.getMessage());
                        }
                        try {
                            this.buildAhead(server, seen, shell);
                        } catch (RuntimeException unbuilt) {
                            Blast.log("POOLS: the next part of", pool.get(DiskPoolModel.NAME), "was not built ahead -",
                                unbuilt.getMessage());
                        }
                    }
                } finally {
                    lease.release();
                }
            }
        } catch (RuntimeException unread) {
            Blast.log("POOLS: could not read the pools of", nameOf(server), "-", unread.getMessage());
        }
    }

    /**
     * Builds the next part of a pool its data reaches: two built parts are kept beyond the last one that holds a Btrfs
     * chunk (design 2.3 B), one part per look, through its own journalled work.
     *
     * AIDEV-NOTE: Btrfs's least size (min-dev-size) is where its last chunk ends on the volume, so the volume beyond
     * it is what the built parts still hold for new chunks. A pool is made with two parts built; without this look it
     * never offers more than those two, whatever its plan promised.
     *
     * @return the part built, null when none was due
     */
    @Nullable Integer buildAhead(@NonNull Row server, @NonNull Row pool, @NonNull HostShell shell) {
        List<Row> parts = partsOf(pool);
        if (healthOf(parts) != StorageHealth.HEALTHY) {
            return null;
        }
        Row next = null;
        for (Row part : parts) {
            if (!Boolean.TRUE.equals(part.get(DiskPoolPartModel.BUILT))) {
                next = part;
                break;
            }
        }
        if (next == null) {
            return null;
        }
        PoolMachine machine = read(shell, pool.get(DiskPoolModel.NAME), arraysOf(parts)).machine();
        if (machine == null || machine.groupSize() == null || machine.filesystemMin() == null) {
            return null;
        }
        long volume = machine.groupSize() - Objects.requireNonNullElse(machine.groupFree(), 0L);
        List<String> members = membersOf(next);
        if (!machine.disks().keySet().containsAll(members)) {
            // A part is never built short of a member from its birth: it waits until its drives are all there.
            return null;
        }
        long partBytes = ((long) next.get(DiskPoolPartModel.HI_MIB) - (long) next.get(DiskPoolPartModel.LO_MIB))
            * (members.size() - DiskPoolPlanner.PROTECTION) * MIB;
        if (volume - machine.filesystemMin() >= BUILT_AHEAD * partBytes) {
            return null;
        }
        int number = next.get(DiskPoolPartModel.NUMBER);
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("part", number);
        plan.put("members", members);
        Row journal = Models.get(DiskPoolJournalModel.class).createEmptyRow();
        journal.set(DiskPoolJournalModel.POOL_ID, pool.get(DiskPoolModel.ID));
        journal.set(DiskPoolJournalModel.OPERATION, DiskPoolWorks.AHEAD.token());
        journal.set(DiskPoolJournalModel.PHASE, DiskPoolSteps.Phase.FORWARD.token());
        journal.set(DiskPoolJournalModel.STEP, DiskPoolKinds.BUILD.token() + ":" + number);
        journal.set(DiskPoolJournalModel.PLAN, Zenit.DRY.toJson(plan));
        journal.set(DiskPoolJournalModel.BEFORE, before(machine, members));
        Models.get(DiskPoolJournalModel.class).save(journal);
        Blast.log("POOLS: the data of", pool.get(DiskPoolModel.NAME), "on", nameOf(server), "reaches its built parts;"
            + " building part", number, "ahead");
        this.forward(new DiskPoolRun(this, server, pool, journal, shell, Progress.NONE, false), DiskPoolWorks.AHEAD);
        return number;
    }

    /**
     * Reads one pool back from the machine and records what it holds: the pool's state, health and size, each part's.
     * A member whose drive is gone is taken out of every part that still lists it (an idle part notices nothing by
     * itself); a member whose drive came back is put in again and rebuilt, said as such, never as a replacement.
     * The health's change is alerted once ({@link HostAlerts}).
     *
     * @return the pool as recorded now
     */
    @NonNull Row observeOne(@NonNull Row server, @NonNull Row pool, @NonNull HostShell shell) {
        String name = pool.get(DiskPoolModel.NAME);
        List<Row> parts = partsOf(pool);
        PoolMachine machine = read(shell, name, arraysOf(parts)).machine();
        if (machine == null) {
            return pool;
        }
        Map<Integer, List<String>> back = new HashMap<>();
        boolean acted = false;
        for (Row part : parts) {
            int number = part.get(DiskPoolPartModel.NUMBER);
            PoolMachine.Array array = machine.arrays().get(number);
            if (array == null || "inactive".equals(array.state())) {
                continue;
            }
            String uuid = part.get(DiskPoolPartModel.ARRAY_UUID);
            List<String> came = new ArrayList<>(stateOf(part, "back"));
            List<String> missing = missingOf(part, array);
            if (!missing.isEmpty() && (!array.faulty().isEmpty()
                    || !machine.disks().keySet().containsAll(array.members()))) {
                // A member md marked faulty, or whose drive is gone while md still lists it, is taken out; the arm
                // takes out every member md calls failed or detached, whichever missing serial names the part.
                arm(shell, PrivilegedHelper.Verb.POOL_PART, name, "fail", String.valueOf(number), uuid,
                    missing.get(0));
                acted = true;
            }
            for (String serial : missing) {
                PoolMachine.Disk disk = machine.disks().get(serial);
                // Only a drive the last look found GONE and that is here again came back; one md threw out where it
                // stands (errors) never left the machine, and only a person replaces it.
                if (disk != null && stateOf(part, "gone").contains(serial) && !array.faulty().contains(serial)
                        && disk.partitions().containsValue(PREFIX + name + "-p" + number)) {
                    arm(shell, PrivilegedHelper.Verb.POOL_PART, name, "add", String.valueOf(number), uuid, serial);
                    Blast.log("POOLS:", serial, "came back to part", number, "of", name, "on", nameOf(server),
                        "and is rebuilt");
                    came.add(serial);
                    acted = true;
                }
            }
            back.put(number, came);
        }
        if (acted) {
            machine = Objects.requireNonNull(read(shell, name, arraysOf(parts)).machine(),
                "the server stopped answering");
        }
        DiskPoolPartModel partModel = Models.get(DiskPoolPartModel.class);
        for (Row part : parts) {
            int number = part.get(DiskPoolPartModel.NUMBER);
            PoolMachine.Array array = machine.arrays().get(number);
            String journal = PREFIX + name + "-j" + number;
            part.set(DiskPoolPartModel.BUILT, Boolean.TRUE.equals(part.get(DiskPoolPartModel.BUILT)) || array != null);
            part.set(DiskPoolPartModel.STATE, array == null ? null : array.state());
            part.set(DiskPoolPartModel.SYNC, array == null ? null : array.sync());
            part.set(DiskPoolPartModel.JOURNAL_VOLUME, machine.journals().containsKey(journal) ? journal : null);
            if (array == null) {
                part.set(DiskPoolPartModel.MEMBER_STATE, null);
            } else {
                List<String> rebuilt = new ArrayList<>();
                for (String serial : back.getOrDefault(number, List.of())) {
                    if (array.sync() != null && array.members().contains(serial)) {
                        rebuilt.add(serial);
                    }
                }
                Map<String, Object> state = new LinkedHashMap<>();
                state.put("missing", missingOf(part, array));
                state.put("back", rebuilt);
                List<String> gone = new ArrayList<>();
                for (String serial : missingOf(part, array)) {
                    if (!machine.disks().containsKey(serial)) {
                        gone.add(serial);
                    }
                }
                state.put("gone", gone);
                state.put("degraded", array.degraded());
                part.set(DiskPoolPartModel.MEMBER_STATE, Zenit.DRY.toJson(state));
            }
            partModel.save(part);
        }
        DiskPoolMending.recordMismatches(pool, parts, machine);
        StorageHealth health = healthOf(parts);
        pool.set(DiskPoolModel.STATE, (machine.mounted() && Objects.equals(machine.mount(),
            pool.get(DiskPoolModel.MOUNT_POINT)) ? State.READY : State.NOT_MOUNTED).token());
        pool.set(DiskPoolModel.HEALTH, health.token());
        pool.set(DiskPoolModel.BUILT_BYTES, machine.groupSize());
        pool.set(DiskPoolModel.READ_AT, Now.instant());
        if (Boolean.TRUE.equals(pool.get(DiskPoolModel.RESERVE))) {
            pool.set(DiskPoolModel.RESERVE_MISSING, reserveMissing(parts, machine));
        }
        Models.get(DiskPoolModel.class).save(pool);
        // A drive lost with the reserve kept: its rebuild onto the reserve is written now, so the one alert of this
        // look already says so, and it starts at once.
        String failed = failedOntoReserve(pool, parts, machine, health);
        Row ontoReserve = failed == null ? null : this.recordOntoReserve(pool, parts, machine, failed);
        if (ontoReserve != null) {
            Blast.log("POOLS:", failed, "of", name, "on", nameOf(server), "failed; rebuilding onto the reserve");
        }
        Microcopy said = healthWords(health, parts, driveRows(server.get(HostModel.ID)), moreWords(pool,
            ontoReserve, parts));
        HostAlerts.of(server).judge(LATCH + name, health, StorageHealth::ofToken, alertAbout(server, name),
            () -> new HostAlerts.Alarm(NotificationEvents.STORAGE_DEGRADED, words("pool_alert_subject")
                .withArg("name", name).withArg("server", nameOf(server)).withArg("state", health.label()), said),
            () -> new HostAlerts.Alarm(NotificationEvents.STORAGE_RECOVERED, words("pool_alert_recovered")
                .withArg("name", name).withArg("server", nameOf(server)), said));
        if (ontoReserve != null) {
            try {
                this.forward(new DiskPoolRun(this, server, pool, ontoReserve, shell, Progress.NONE, false),
                    DiskPoolWorks.ONTO_RESERVE);
            } catch (DiskPoolRun.NotYet waiting) {
                // The kernel works on a step: the next contact goes on from its journal.
            } catch (Violations stopped) {
                Blast.log("POOLS: the rebuild of", name, "onto its reserve waits for the next contact -",
                    stopped.getMessage());
            }
            return Objects.requireNonNull(Models.get(DiskPoolModel.class).findById(pool.get(DiskPoolModel.ID)));
        }
        return pool;
    }

    /**
     * @return how a pool stands by its parts as last recorded: faulted when a built part does not run or is short of
     *         more members than its protection, else by the fewest drives any built part may still lose: two healthy,
     *         one degraded, none unprotected
     */
    static @NonNull StorageHealth healthOf(@NonNull List<Row> parts) {
        int lost = 0;
        for (Row part : parts) {
            if (!Boolean.TRUE.equals(part.get(DiskPoolPartModel.BUILT))) {
                continue;
            }
            String state = part.get(DiskPoolPartModel.STATE);
            if (state == null || "inactive".equals(state)) {
                return StorageHealth.FAULTED;
            }
            int shortBy = Math.max(stateOf(part, "missing").size(), degradedOf(part));
            // A part short of more members than its protection serves nothing: its data is gone with them.
            if (shortBy > DiskPoolPlanner.PROTECTION) {
                return StorageHealth.FAULTED;
            }
            lost = Math.max(lost, shortBy);
        }
        return lost == 0 ? StorageHealth.HEALTHY : lost < DiskPoolPlanner.PROTECTION ? StorageHealth.DEGRADED
            : StorageHealth.UNPROTECTED;
    }

    /**
     * @return a pool's health in words: how many more drives may fail, and each drive that is missing by serial and
     *         bay, each that came back and is rebuilt, the parts being rebuilt or stopped
     */
    static @NonNull Microcopy healthWords(@NonNull StorageHealth health, @NonNull List<Row> parts,
                                          @NonNull Map<String, Row> drives) {
        return healthWords(health, parts, drives, List.of());
    }

    /** {@link #healthWords(StorageHealth, List, Map)}, followed by {@code more}: the reserve, mended blocks. */
    static @NonNull Microcopy healthWords(@NonNull StorageHealth health, @NonNull List<Row> parts,
                                          @NonNull Map<String, Row> drives, @NonNull List<Microcopy> more) {
        Set<String> missing = missingDrives(parts);
        Set<String> back = new LinkedHashSet<>();
        int rebuilding = 0;
        List<Integer> stopped = new ArrayList<>();
        for (Row part : parts) {
            if (!Boolean.TRUE.equals(part.get(DiskPoolPartModel.BUILT))) {
                continue;
            }
            String state = part.get(DiskPoolPartModel.STATE);
            if (state == null || "inactive".equals(state)) {
                stopped.add(part.get(DiskPoolPartModel.NUMBER));
                continue;
            }
            if (Math.max(stateOf(part, "missing").size(), degradedOf(part)) > DiskPoolPlanner.PROTECTION) {
                stopped.add(part.get(DiskPoolPartModel.NUMBER));
            }
            back.addAll(stateOf(part, "back"));
            if (part.get(DiskPoolPartModel.SYNC) != null && degradedOf(part) > 0) {
                rebuilding++;
            }
        }
        List<Microcopy> why = new ArrayList<>();
        for (String serial : missing) {
            Row drive = drives.get(serial);
            String slot = drive == null ? null : drive.get(HostDriveModel.BAY_SLOT);
            String bay = slot != null ? slot : drive == null ? null : drive.get(HostDriveModel.BAY_PATH);
            why.add(bay == null ? words("pool_drive_gone_unplaced").withArg("serial", serial)
                : words("pool_drive_gone").withArg("serial", serial).withArg("bay", bay));
        }
        for (String serial : back) {
            why.add(words("pool_drive_back").withArg("serial", serial));
        }
        if (rebuilding > 0) {
            why.add(words("pool_parts_rebuilding").withArg("count", rebuilding));
        }
        why.addAll(more);
        return switch (health) {
            case HEALTHY, NOT_KNOWN, WATCH, FAILING, REPLACE_SOON -> more.isEmpty() ? words("pool_health_healthy")
                : words("pool_health_healthy_more").withArg("more", sentences(more));
            case DEGRADED -> words("pool_health_degraded").withArg("why", sentences(why));
            case UNPROTECTED -> words("pool_health_unprotected").withArg("why", sentences(why));
            case FAULTED -> words("pool_health_faulted").withArg("count", stopped.size())
                .withArg("parts", String.join(", ", stopped.stream().map(String::valueOf).toList()))
                .withArg("why", sentences(why));
        };
    }

    /** @return the drives the pool's running parts lack by their records, by serial: those its health names missing */
    static @NonNull Set<String> missingDrives(@NonNull List<Row> parts) {
        Set<String> missing = new LinkedHashSet<>();
        for (Row part : parts) {
            String state = part.get(DiskPoolPartModel.STATE);
            if (Boolean.TRUE.equals(part.get(DiskPoolPartModel.BUILT)) && state != null && !"inactive".equals(state)) {
                missing.addAll(stateOf(part, "missing"));
            }
        }
        return missing;
    }

    /** @return a part's members its array lacks now, by serial: in the records, not active in the machine */
    static @NonNull List<String> missingOf(@NonNull Row part, PoolMachine.@NonNull Array array) {
        List<String> missing = new ArrayList<>();
        for (String serial : membersOf(part)) {
            if (!array.members().contains(serial)) {
                missing.add(serial);
            }
        }
        return missing;
    }

    /** @return the serials a part's recorded member state lists under {@code key} */
    private static @NonNull List<String> stateOf(@NonNull Row part, @NonNull String key) {
        List<String> listed = new ArrayList<>();
        if (memberState(part).get(key) instanceof List<?> values) {
            for (Object value : values) {
                listed.add(String.valueOf(value));
            }
        }
        return listed;
    }

    /** @return how many members md counts its part's array short of, as last recorded */
    private static int degradedOf(@NonNull Row part) {
        return memberState(part).get("degraded") instanceof Number number ? number.intValue() : 0;
    }

    /** @return a part's recorded member state, empty while it was never read built */
    private static @NonNull Map<?, ?> memberState(@NonNull Row part) {
        String stored = part.get(DiskPoolPartModel.MEMBER_STATE);
        return stored != null && Zenit.DRY.parseJsonTree(stored) instanceof Map<?, ?> state ? state : Map.of();
    }

    /**
     * @return null once a rebuild of {@code with} into part {@code number} is done (it is an active member and md
     *         counts no slot short but those of {@code after} still missing), else how far it is
     * @throws IllegalStateException when the part stopped or md threw the new drive out
     */
    static @Nullable Microcopy rebuildLeft(@NonNull PoolMachine machine, int number, @NonNull List<String> after,
                                           @NonNull String with) {
        PoolMachine.Array array = machine.arrays().get(number);
        if (array == null || "inactive".equals(array.state())) {
            throw new IllegalStateException("part " + number + " is not running");
        }
        if (array.faulty().contains(with)) {
            throw new IllegalStateException(with + " failed while part " + number + " was rebuilt onto it");
        }
        long missing = after.stream().filter(serial -> !array.members().contains(serial)).count();
        if (array.members().contains(with) && array.degraded() <= missing && array.sync() == null) {
            return null;
        }
        return progressWords(number, array.sync());
    }

    /**
     * @return null once the copy onto {@code with} in part {@code number} is done (no sync runs and it is an active
     *         member), else how far it is
     */
    static @Nullable Microcopy copyLeft(@NonNull PoolMachine machine, int number, @NonNull String with) {
        PoolMachine.Array array = machine.arrays().get(number);
        if (array == null || "inactive".equals(array.state())) {
            throw new IllegalStateException("part " + number + " is not running");
        }
        if (array.faulty().contains(with)) {
            throw new IllegalStateException(with + " failed while part " + number + " was copied onto it");
        }
        return array.sync() == null && array.members().contains(with) ? null : progressWords(number, array.sync());
    }

    static @NonNull Microcopy progressWords(int number, @Nullable String sync) {
        Double done = fraction(sync);
        return done == null ? words("pool_step_waiting").withArg("number", number)
            : words("pool_step_waiting_done").withArg("number", number)
                .withArg("percent", Percent.share(Math.round(done * 1000), 1000, 0));
    }

    /** @return how far md's sync is, from its {@code done / total} sectors, null when it says none */
    static @Nullable Double fraction(@Nullable String sync) {
        if (sync == null) {
            return null;
        }
        Matcher done = SYNC_DONE.matcher(sync);
        if (!done.find()) {
            return null;
        }
        long total = Long.parseLong(done.group(2));
        return total == 0 ? null : (double) Long.parseLong(done.group(1)) / total;
    }

    // -- reading --------------------------------------------------------------------------------------------------

    /**
     * What the helper's pool-read said.
     *
     * @param machine what it holds of the pool, null when it could not be read
     * @param output  the printed text, null when it could not be read
     * @param refusal why it could not be read, in words; null when it was
     */
    public record Read(@Nullable PoolMachine machine, @Nullable String output, @Nullable Microcopy refusal) {
    }

    /**
     * @param name   the pool's name, null for one that has none yet a read can name (an invalid one)
     * @param arrays the pool's own arrays as {@code <part>:<uuid>}; every other array of its name is foreign
     */
    public static @NonNull Read read(@NonNull HostShell shell, @Nullable String name, @NonNull List<String> arrays) {
        List<String> args = new ArrayList<>(List.of(name == null ? PROBE : name));
        args.addAll(arrays);
        HostShell.Result result = shell.run(PrivilegedHelper.pool(shell, PrivilegedHelper.Verb.POOL_READ,
            args.toArray(String[]::new)), ARM_SECONDS);
        if (!result.ok()) {
            String text = result.text();
            boolean old = text.contains(PrivilegedHelper.TOO_OLD) || text.contains(PrivilegedHelper.MISSING);
            return new Read(null, null, old
                ? words("pool_helper_needed").withArg("version", PrivilegedHelper.poolNeeded())
                : words("pool_helper_unanswered").withArg("detail", Microcopy.literal(text)));
        }
        return new Read(PoolMachine.parse(result.text()), result.text(), null);
    }

    /**
     * The read lines of servers' pools: one per pool, where it is mounted, its state and health, built and planned
     * size, its parts and the work running on it with its progress; four queries however many pools and parts.
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) {
                ids.add(id);
            }
        }
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return lines;
        }
        List<Row> pools = Models.get(DiskPoolModel.class).find().where(DiskPoolModel.SERVER_ID.in(ids)).all();
        if (pools.isEmpty()) {
            return lines;
        }
        List<Integer> poolIds = new ArrayList<>();
        for (Row pool : pools) {
            poolIds.add(pool.get(DiskPoolModel.ID));
        }
        Map<Integer, List<Row>> partsOf = new LinkedHashMap<>();
        for (Row part : Models.get(DiskPoolPartModel.class).find().where(DiskPoolPartModel.POOL_ID.in(poolIds))
                .orderBy(DiskPoolPartModel.NUMBER, SortOrder.ASC).all()) {
            partsOf.computeIfAbsent(part.get(DiskPoolPartModel.POOL_ID), unused -> new ArrayList<>()).add(part);
        }
        Map<Integer, Row> journals = new HashMap<>();
        for (Row journal : Models.get(DiskPoolJournalModel.class).find().noCache()
                .where(DiskPoolJournalModel.POOL_ID.in(poolIds)).all()) {
            journals.put(journal.get(DiskPoolJournalModel.POOL_ID), journal);
        }
        Map<String, Row> drives = new HashMap<>();
        for (Row drive : Models.get(HostDriveModel.class).find().where(HostDriveModel.SERVER_ID.in(ids)).all()) {
            if (drive.get(HostDriveModel.SERIAL) instanceof String serial) {
                drives.put(serial, drive);
            }
        }
        LocaleChain locales = access.getLocales();
        MessageResolver resolver = access.getMessageResolver();
        for (Row pool : pools) {
            int id = pool.get(DiskPoolModel.ID);
            lines.computeIfAbsent(String.valueOf((Object) pool.get(DiskPoolModel.SERVER_ID)),
                unused -> new ArrayList<>()).add(new RecordReadLines.Line(READ_LINE + pool.get(DiskPoolModel.NAME),
                    words(pool, partsOf.getOrDefault(id, List.of()), journals.get(id), drives).resolve(locales,
                        resolver)));
        }
        return lines;
    }

    /** @return one pool as a read says it: where, its state and health, its size, its parts and its running work */
    public static @NonNull Microcopy words(@NonNull Row pool, @NonNull List<Row> parts, @Nullable Row journal,
                                           @NonNull Map<String, Row> drives) {
        List<Microcopy> built = new ArrayList<>();
        int waiting = 0;
        for (Row part : parts) {
            if (Boolean.TRUE.equals(part.get(DiskPoolPartModel.BUILT))) {
                String sync = part.get(DiskPoolPartModel.SYNC);
                built.add(words(sync == null ? "pool_read_part" : "pool_read_part_sync")
                    .withArg("number", (int) part.get(DiskPoolPartModel.NUMBER))
                    .withArg("state", Objects.toString(part.get(DiskPoolPartModel.STATE), "-"))
                    .withArg("sync", Objects.toString(sync, "")));
            } else {
                waiting++;
            }
        }
        State state = State.ofToken(pool.get(DiskPoolModel.STATE));
        String health = pool.get(DiskPoolModel.HEALTH);
        Long size = pool.get(DiskPoolModel.BUILT_BYTES);
        Long planned = pool.get(DiskPoolModel.PLANNED_BYTES);
        Microcopy line = words(journal == null ? "pool_read_line" : "pool_read_line_work")
            .withArg("mount", pool.get(DiskPoolModel.MOUNT_POINT))
            .withArg("state", words("pool_state_" + (state == null ? "unknown" : state.token())))
            .withArg("health", health == null ? words("pool_health_unread")
                : healthWords(StorageHealth.ofToken(health), parts, drives, moreWords(pool, journal, parts)))
            .withArg("built", size == null ? 0L : size).withArg("planned", planned == null ? 0L : planned)
            .withArg("parts", built.isEmpty() ? words("pool_read_no_parts") : Microcopy.list(built))
            .withArg("waiting", waiting);
        return journal == null ? line : line.withArg("work", workWords(journal, parts));
    }

    /**
     * @return the work a journal runs in words, with how far it is: the step it reached of how many, and for a step
     *         the kernel works on its share done and the time left at the rate measured since the step began
     */
    static @NonNull Microcopy workWords(@NonNull Row journal, @NonNull List<Row> parts) {
        String operation = Objects.toString(journal.get(DiskPoolJournalModel.OPERATION), "-");
        DiskPoolSteps.Step step = DiskPoolSteps.Step.ofToken(journal.get(DiskPoolJournalModel.STEP));
        Map<?, ?> plan = planOf(journal);
        List<String> order = new ArrayList<>();
        if (plan.get("order") instanceof List<?> listed) {
            for (Object part : listed) {
                order.add(String.valueOf(part instanceof Number number ? number.longValue() : part));
            }
        }
        if (step == null || step.part() == 0 || !order.contains(String.valueOf(step.part()))) {
            return words("pool_read_work").withArg("operation", words("pool_work_" + operation))
                .withArg("step", Objects.toString(journal.get(DiskPoolJournalModel.STEP), "-"));
        }
        Double done = null;
        for (Row part : parts) {
            if ((int) part.get(DiskPoolPartModel.NUMBER) == step.part()) {
                done = fraction(part.get(DiskPoolPartModel.SYNC));
            }
        }
        Microcopy at = words("pool_read_work_part").withArg("operation", words("pool_work_" + operation))
            .withArg("at", order.indexOf(String.valueOf(step.part())) + 1).withArg("of", order.size());
        Instant started = journal.get(DiskPoolJournalModel.UPDATED_AT);
        if (done == null || done <= 0 || started == null) {
            return at;
        }
        long spent = Math.max(1, Duration.between(started, Now.instant()).toSeconds());
        return words("pool_read_work_left").withArg("work", at)
            .withArg("percent", Percent.share(Math.round(done * 1000), 1000, 0))
            .withArg("left", Duration.ofSeconds(Math.round(spent * (1 - done) / done)));
    }

    /**
     * Every pool of every server whose health raises an attention item: the item's subject and words.
     *
     * @param server   the pool's server row
     * @param name     the pool's name
     * @param severity how serious it is
     * @param words    its health in words
     */
    public record Trouble(@NonNull Row server, @NonNull String name, @NonNull AttentionSeverity severity,
                          @NonNull Microcopy words) {
    }

    /** @return every pool in trouble, as last recorded: one query, then one per server that has one */
    public static @NonNull List<Trouble> troubled(@NonNull Map<Integer, Row> servers) {
        List<Trouble> troubled = new ArrayList<>();
        for (Row pool : Models.get(DiskPoolModel.class).find().where(DiskPoolModel.HEALTH.isNotNull()).all()) {
            StorageHealth health = StorageHealth.ofToken(pool.get(DiskPoolModel.HEALTH));
            Row server = servers.get((Integer) pool.get(DiskPoolModel.SERVER_ID));
            // One item per pool: its health's, or a week's mended blocks (a warning) and damaged files (an error).
            AttentionSeverity severity = health.severity();
            if (holdsDamage(pool)) {
                severity = AttentionSeverity.ERROR;
            } else if (severity == null && !damageOf(pool).isEmpty()) {
                severity = AttentionSeverity.WARNING;
            }
            if (severity == null || server == null) {
                continue;
            }
            Row journal = Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID));
            List<Row> parts = partsOf(pool);
            troubled.add(new Trouble(server, pool.get(DiskPoolModel.NAME), severity, healthWords(health,
                parts, driveRows(server.get(HostModel.ID)), moreWords(pool, journal, parts))));
        }
        return troubled;
    }

    /**
     * What a server's recorded pools speak for in its storage reading: the arrays of their parts, which raise no alert
     * or attention item of their own (the pool raises one), and the going of their drives.
     *
     * @param parts  the name prefixes of their parts' arrays, {@code hoh-<pool>-p}
     * @param drives the identities of the drives they hold
     */
    public record Spoken(@NonNull Set<String> parts, @NonNull Set<String> drives) {

        /** @return whether {@code device} is the array of a recorded pool's part */
        public boolean partOf(@NonNull StorageDevice device) {
            String name = device.name();
            if (name == null || !device.source().equals(StorageHealthSources.MD.id())) {
                return false;
            }
            for (String prefix : this.parts) {
                if (name.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }

        /** @return whether {@code device} is a drive a recorded pool holds, as its SMART source names it */
        public boolean driveOf(@NonNull StorageDevice device) {
            return device.name() != null && device.source().equals(StorageHealthSources.SMART.id())
                && this.drives.contains(device.name());
        }
    }

    /** @return what the server's recorded pools speak for: one query, two when it has a pool */
    public static @NonNull Spoken spokenFor(int serverId) {
        Set<String> parts = new LinkedHashSet<>();
        for (Row pool : Models.get(DiskPoolModel.class).findByServerId(serverId)) {
            parts.add(PREFIX + pool.get(DiskPoolModel.NAME) + "-p");
        }
        if (parts.isEmpty()) {
            return new Spoken(Set.of(), Set.of());
        }
        Set<String> drives = new LinkedHashSet<>();
        for (Row drive : Models.get(HostDriveModel.class).find().where(HostDriveModel.SERVER_ID.eq(serverId))
                .where(HostDriveModel.POOL_ID.isNotNull()).all()) {
            drives.add(drive.get(HostDriveModel.IDENTITY));
        }
        return new Spoken(Set.copyOf(parts), Set.copyOf(drives));
    }

    // -- the pool's records ---------------------------------------------------------------------------------------

    /** Writes a pool about to be made: its row, every planned part with the UUID its array gets, its drives' role. */
    private @NonNull Row record(@NonNull Row server, @NonNull Request request, @NonNull Judged judged) {
        Instant now = Now.instant();
        DiskPoolModel pools = Models.get(DiskPoolModel.class);
        Row pool = pools.createEmptyRow();
        pool.set(DiskPoolModel.SERVER_ID, server.get(HostModel.ID));
        pool.set(DiskPoolModel.NAME, request.name());
        pool.set(DiskPoolModel.MOUNT_POINT, mountOf(request.name()));
        pool.set(DiskPoolModel.STATE, State.MAKING.token());
        pool.set(DiskPoolModel.PLANNED_BYTES, judged.plan().usableMib() * MIB);
        pool.set(DiskPoolModel.BUILT_BYTES, 0L);
        pool.set(DiskPoolModel.PART_MIB, this.sizing.partMib());
        pool.set(DiskPoolModel.JOURNAL_MIB, this.sizing.journalMib());
        pool.set(DiskPoolModel.UNIT_MIB, this.sizing.unitMib());
        pool.set(DiskPoolModel.READ_AT, now);
        pools.save(pool);
        int poolId = pool.get(DiskPoolModel.ID);
        DiskPoolPartModel parts = Models.get(DiskPoolPartModel.class);
        for (DiskPoolPlanner.Part part : judged.plan().parts()) {
            DiskPoolPlanner.Slice slice = sliceOf(judged.plan(), part);
            Row row = parts.createEmptyRow();
            row.set(DiskPoolPartModel.POOL_ID, poolId);
            row.set(DiskPoolPartModel.NUMBER, part.number());
            row.set(DiskPoolPartModel.SLICE_LO_MIB, slice.loMib());
            row.set(DiskPoolPartModel.SLICE_HI_MIB, slice.hiMib());
            row.set(DiskPoolPartModel.LO_MIB, part.loMib());
            row.set(DiskPoolPartModel.HI_MIB, part.hiMib());
            row.set(DiskPoolPartModel.MEMBERS, Zenit.DRY.toJson(part.members()));
            row.set(DiskPoolPartModel.BUILT, false);
            row.set(DiskPoolPartModel.ARRAY_UUID, newArrayUuid());
            parts.save(row);
        }
        Models.get(HostDriveModel.class).find().where(HostDriveModel.SERVER_ID.eq(server.get(HostModel.ID)))
            .where(HostDriveModel.SERIAL.in(request.drives())).assign(HostDriveModel.POOL_ID, poolId)
            .assign(HostDriveModel.POOL_ROLE, Role.MEMBER.token()).updateAll();
        return pool;
    }

    /** @return a new array UUID in mdadm's spelling: four groups of eight lowercase hex digits */
    static @NonNull String newArrayUuid() {
        String hex = UUID.randomUUID().toString().replace("-", "");
        return hex.substring(0, 8) + ":" + hex.substring(8, 16) + ":" + hex.substring(16, 24) + ":"
            + hex.substring(24, 32);
    }

    /** Forgets a pool taken apart, in one transaction: its drives' role, its parts and journal with its row. */
    private static void forget(@NonNull Row pool) {
        int poolId = pool.get(DiskPoolModel.ID);
        Models.get(DiskPoolModel.class).getResolvedDatasource().inTransaction(() -> {
            Models.get(HostDriveModel.class).find().where(HostDriveModel.POOL_ID.eq(poolId))
                .assign(HostDriveModel.POOL_ID, null).assign(HostDriveModel.POOL_ROLE, null).updateAll();
            Models.get(DiskPoolJournalModel.class).find().where(DiskPoolJournalModel.POOL_ID.eq(poolId)).delete();
            Models.get(DiskPoolPartModel.class).find().where(DiskPoolPartModel.POOL_ID.eq(poolId)).delete();
            Models.get(DiskPoolModel.class).find().where(DiskPoolModel.ID.eq(poolId)).delete();
            return null;
        });
    }

    /**
     * A making's plan read back: the planner asked again with the drives and sizes it was written with, the one rule,
     * so the layout a settle follows is the one the making followed.
     *
     * @param plan       the layout
     * @param serials    the plan's drives
     * @param built      how many parts the making builds
     * @param journalMib each part's journal size
     */
    record Planned(DiskPoolPlanner.@NonNull Plan plan, @NonNull List<String> serials, int built, long journalMib) {
    }

    /** @return the whole plan as the journal keeps it: the drives by serial and size, the names confirmed, the sizes */
    private @NonNull String planText(@NonNull Request request, @NonNull Judged judged) {
        List<Map<String, Object>> drives = new ArrayList<>();
        for (DiskPoolPlanner.Drive drive : judged.drives()) {
            drives.add(Map.of("serial", drive.id(), "size", drive.sizeBytes()));
        }
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("drives", drives);
        plan.put("confirmed", request.confirmed());
        plan.put("part_mib", this.sizing.partMib());
        plan.put("journal_mib", this.sizing.journalMib());
        plan.put("unit_mib", this.sizing.unitMib());
        plan.put("built", judged.built());
        return Zenit.DRY.toJson(plan);
    }

    /**
     * @return what the named drives held before the operation's first command, bounded: per drive its kernel name,
     *         size and its partitions' labels (at most 128 each), never the whole inventory
     */
    static @NonNull String before(@Nullable PoolMachine machine, @NonNull List<String> serials) {
        List<Map<String, Object>> held = new ArrayList<>();
        for (String serial : serials) {
            PoolMachine.Disk disk = machine == null ? null : machine.disks().get(serial);
            Map<String, Object> drive = new LinkedHashMap<>();
            drive.put("serial", serial);
            if (disk != null) {
                drive.put("node", disk.node());
                drive.put("size", disk.sizeBytes());
                drive.put("partitions", disk.partitions().values().stream().sorted().limit(128).toList());
            }
            held.add(drive);
        }
        return Zenit.DRY.toJson(held);
    }

    /** @return a journal's plan, as JSON read back; empty for one that holds none */
    static @NonNull Map<?, ?> planOf(@NonNull Row journal) {
        Object parsed = Zenit.DRY.parseJsonTree(journal.get(DiskPoolJournalModel.PLAN));
        return parsed instanceof Map<?, ?> plan ? plan : Map.of();
    }

    /** @return what refused, as sentences */
    private static @NonNull Microcopy wordsOf(@NonNull Violations violations) {
        List<Microcopy> said = new ArrayList<>();
        for (Violation violation : violations.all()) {
            said.add(violation.message());
        }
        return CmsMicrocopy.sentences(said);
    }

    /** @return clauses said as sentences, each closed with its stop, one after another */
    static @NonNull Microcopy sentences(@NonNull List<Microcopy> clauses) {
        List<Microcopy> said = new ArrayList<>();
        for (Microcopy clause : clauses) {
            said.add(words("pool_sentence").withArg("words", clause));
        }
        return CmsMicrocopy.sentences(said);
    }

    /** @return why a plan's waiting space waits, or that nothing does */
    static @NonNull Microcopy waitingWords(DiskPoolPlanner.@NonNull Plan plan) {
        return plan.waiting().isEmpty() ? words("pool_preview_nothing_waits") : sentences(plan.waiting());
    }

    /** @return what failed, in words: a refusal's own, else its message */
    private static @NonNull Microcopy errorOf(@NonNull RuntimeException failed) {
        return failed instanceof Violations refused ? wordsOf(refused)
            : Microcopy.literal(Objects.toString(failed.getMessage(), failed.getClass().getSimpleName()));
    }

    static @NonNull Planned planned(@NonNull Row journal) {
        Map<?, ?> plan = planOf(journal);
        if (!(plan.get("drives") instanceof List<?> drives)) {
            throw new IllegalStateException("the journal's plan cannot be read: " + journal.get(
                DiskPoolJournalModel.PLAN));
        }
        List<DiskPoolPlanner.Drive> listed = new ArrayList<>();
        List<String> serials = new ArrayList<>();
        for (Object entry : drives) {
            if (entry instanceof Map<?, ?> drive) {
                String serial = String.valueOf(drive.get("serial"));
                listed.add(new DiskPoolPlanner.Drive(serial, ((Number) drive.get("size")).longValue()));
                serials.add(serial);
            }
        }
        long unitMib = plan.get("unit_mib") instanceof Number unit ? unit.longValue() : DiskPoolPlanner.UNIT_MIB;
        return new Planned(DiskPoolPlanner.plan(listed, ((Number) plan.get("part_mib")).longValue(), unitMib),
            List.copyOf(serials), ((Number) plan.get("built")).intValue(),
            ((Number) plan.get("journal_mib")).longValue());
    }

    /** @return the unit pool {@code pool}'s drives are counted in: a GiB for one made before units were declared */
    static long unitOf(@NonNull Row pool) {
        Long unit = pool.get(DiskPoolModel.UNIT_MIB);
        return unit == null ? DiskPoolPlanner.UNIT_MIB : unit;
    }

    static DiskPoolPlanner.@NonNull Slice sliceOf(DiskPoolPlanner.@NonNull Plan plan,
                                                  DiskPoolPlanner.@NonNull Part part) {
        for (DiskPoolPlanner.Slice slice : plan.planned()) {
            if (slice.loMib() <= part.loMib() && part.hiMib() <= slice.hiMib()) {
                return slice;
            }
        }
        throw new IllegalStateException("part " + part.number() + " lies in no planned slice");
    }

    /** @return the refusals of a drive that holds something: never its system or another pool, else unless named */
    private static @NonNull List<Microcopy> holdings(@NonNull Row server, @NonNull Row drive, @NonNull String serial,
                                                     @NonNull List<String> confirmed) {
        String stored = drive.get(HostDriveModel.HOLDS);
        if (stored == null) {
            return List.of(words("pool_drive_unread").withArg("serial", serial));
        }
        List<HostDrives.Holding> holds = HostDrives.holdsOf(stored);
        if (holds.isEmpty()) {
            return List.of();
        }
        Microcopy said = HostDrives.holds(server, drive, StorageAreas.of(server));
        for (HostDrives.Holding holding : holds) {
            if (holding.kind() == HostDrives.Holds.SYSTEM || holding.kind() == HostDrives.Holds.POOL) {
                return List.of(words("pool_drive_in_use").withArg("serial", serial).withArg("holds", said));
            }
        }
        return confirmed.contains(serial) ? List.of()
            : List.of(words("pool_drive_holds").withArg("serial", serial).withArg("holds", said));
    }

    /** @return a server's drives by serial */
    static @NonNull Map<String, Row> driveRows(int serverId) {
        Map<String, Row> rows = new LinkedHashMap<>();
        for (Row drive : Models.get(HostDriveModel.class).findByServerId(serverId)) {
            if (drive.get(HostDriveModel.SERIAL) instanceof String serial) {
                rows.put(serial, drive);
            }
        }
        return rows;
    }

    /** @return a pool's parts in the volume's order */
    static @NonNull List<Row> partsOf(@NonNull Row pool) {
        return Models.get(DiskPoolPartModel.class).findByPoolId(pool.get(DiskPoolModel.ID));
    }

    /** @return a stored part's members, by serial */
    static @NonNull List<String> membersOf(@NonNull Row part) {
        List<String> members = new ArrayList<>();
        if (Zenit.DRY.parseJsonTree(part.get(DiskPoolPartModel.MEMBERS)) instanceof List<?> listed) {
            for (Object serial : listed) {
                members.add(String.valueOf(serial));
            }
        }
        return members;
    }

    /** @return a part as the helper names its array: {@code <part>:<uuid>} */
    static @NonNull String arrayOf(@NonNull Row part) {
        return part.get(DiskPoolPartModel.NUMBER) + ":" + part.get(DiskPoolPartModel.ARRAY_UUID);
    }

    /** @return every part's {@code <part>:<uuid>} */
    static @NonNull List<String> arraysOf(@NonNull List<Row> parts) {
        List<String> arrays = new ArrayList<>();
        for (Row part : parts) {
            arrays.add(arrayOf(part));
        }
        return arrays;
    }

    /** Runs one pool arm on the server. */
    static @NonNull String arm(@NonNull HostShell shell, PrivilegedHelper.@NonNull Verb verb,
                               @NonNull String... args) {
        HostShell.Result result = shell.run(PrivilegedHelper.pool(shell, verb, args), ARM_SECONDS);
        if (!result.ok()) {
            throw new IllegalStateException(verb.token() + " " + String.join(" ", args) + ": " + result.text());
        }
        return result.text();
    }

    /** @return whether the server answers at all: a failure it answered is the pool's, one it did not is the power's */
    private static boolean answers(@NonNull HostShell shell) {
        return shell.run("true").ok();
    }

    private static @NonNull String alertAbout(@NonNull Row server, @NonNull String name) {
        return Alerts.about(HostModel.MODEL_ID, server.get(HostModel.ID) + "/" + LATCH + name);
    }

    static @NonNull String keyOf(@NonNull Row server, @NonNull String name) {
        return KEYS.key(server.get(HostModel.ID) + "_" + name);
    }

    /** @return where a pool of that name is mounted */
    public static @NonNull String mountOf(@NonNull String name) {
        return MOUNTS + "/" + name;
    }

    static @NonNull Leases leases() {
        return Leases.of(Models.get(DiskPoolModel.class).getResolvedDatasource());
    }

    static @NonNull String nameOf(@NonNull Row server) {
        return String.valueOf((Object) server.get(HostModel.NAME));
    }

    static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.DISK_POOL.of(key);
    }
}
