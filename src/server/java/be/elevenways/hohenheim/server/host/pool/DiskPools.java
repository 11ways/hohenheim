package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.host.pool.DiskPoolPlanner;
import be.elevenways.hohenheim.model.DiskPoolJournalModel;
import be.elevenways.hohenheim.model.DiskPoolMemberModel;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.DiskPoolPartModel;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.server.host.DriveTemperature;
import be.elevenways.hohenheim.server.host.HostAlerts;
import be.elevenways.hohenheim.server.host.HostDrives;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.HostStorage;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.ProgramUse;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.ServerProgram;
import be.elevenways.hohenheim.server.host.ServerProgramCheck;
import be.elevenways.hohenheim.server.host.ServerProgramInstall;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.host.StorageDevice;
import be.elevenways.hohenheim.server.host.StorageHealthSources;
import be.elevenways.hohenheim.server.host.StorageHealth;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.RemoteFolders;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.task.ServerHeartbeats;
import be.elevenways.hohenheim.server.traffic.UsageTrouble;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolver;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StoredEnum;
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
 * AIDEV-NOTE: this is the shell every type of pool shares (lease, journal, settle, forward, alert latch, record, the
 * verbs the tool and operations call); what a pool IS comes from its type (DiskPoolType, by its stored token), and a
 * token this build does not know holds the pool at every verb, observe, settle and check. The RAID 6 type's helpers
 * that still live here (healthOf, healthWords, moreWords, missingOf, the reserve's and damage records, read and
 * PoolMachine, planned) are reached only through Raid6PoolType, its works and step kinds.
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
    static final long ARM_SECONDS = 600;

    /** The read line of a server's pool, followed by its name. */
    public static final String READ_LINE = "pool ";

    /**
     * The name a read asks the helper of when the request names no valid pool: what the fast volume group holds is
     * read the same, and a pool of this name, if one exists, is only read.
     */
    static final String PROBE = "probe";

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
            return StoredEnum.fromStored(values(), State::token, token, "disk pool state", "a disk pool");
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
     * @param type      the token of the type a making asks for; an addition names none
     * @param reading   the reading a making is confirmed against: the kept reading of a pool of drives as they are
     *                  (JoinedPoolReadings), the preview's of a pool of one drive; null to read the drives whole now
     * @param failing   the drives whose SMART says failing which the caller names to have them taken all the same
     */
    public record Request(@NonNull String name, @NonNull List<String> drives, @NonNull List<String> confirmed,
                          @NonNull String type, @Nullable String reading, @NonNull List<String> failing) {

        /** A request of the default type ({@link DiskPoolTypes#DEFAULT}). */
        public Request(@NonNull String name, @NonNull List<String> drives, @NonNull List<String> confirmed) {
            this(name, drives, confirmed, DiskPoolTypes.DEFAULT.getPath());
        }

        /** A request of a type, its drives read whole. */
        public Request(@NonNull String name, @NonNull List<String> drives, @NonNull List<String> confirmed,
                       @NonNull String type) {
            this(name, drives, confirmed, type, null);
        }

        /** A request of a type confirmed against a reading, no failing drive named. */
        public Request(@NonNull String name, @NonNull List<String> drives, @NonNull List<String> confirmed,
                       @NonNull String type, @Nullable String reading) {
            this(name, drives, confirmed, type, reading, List.of());
        }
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

        /** One stage the operation declares is passed over: its pool's type has no such stage. */
        default void stepSkipped(@NonNull String stage) {
        }

        /** @return whether the caller asked the operation to stop */
        boolean stopRequested();
    }

    /**
     * @return every type's making stages in one order that keeps each type's own: the stages the making operation
     *         declares, of which a run walks its type's alone ({@link #makingStagesOf})
     */
    public static @NonNull List<String> makingStages() {
        List<String> merged = new ArrayList<>();
        for (DiskPoolType type : DiskPoolTypes.REGISTRY) {
            int after = -1;
            for (String stage : type.making().stages()) {
                int at = merged.indexOf(stage);
                if (at < 0) {
                    at = after + 1;
                    merged.add(at, stage);
                }
                after = at;
            }
        }
        return List.copyOf(merged);
    }

    /**
     * @param type the token of the type a making asks for, null or blank for the default type
     * @return the stages a making of that type walks, its own alone (a run never names another type's stage); null for
     *         a type this build does not know, whose making is refused before any stage
     */
    public static @Nullable List<String> makingStagesOf(@Nullable String type) {
        DiskPoolType asked = DiskPoolTypes.ofToken(type == null || type.isBlank() ? DiskPoolTypes.DEFAULT.getPath()
            : type.trim());
        return asked == null ? null : asked.making().stages();
    }

    /**
     * A making's progress over its type's stages ({@link #makingStagesOf}), as its run walks them: a stage of them the
     * making did not reach is said passed over when the run goes beyond it, and every one left once the making ended.
     */
    private static final class Making implements Progress {

        private final @NonNull Progress progress;
        private final @NonNull List<String> stages;
        private int next;

        Making(@NonNull Progress progress, @NonNull List<String> stages) {
            this.progress = progress;
            this.stages = stages;
        }

        @Override
        public void stepDone(@NonNull String stage, @NonNull Microcopy words) {
            int at = this.stages.indexOf(stage);
            while (this.next < at) {
                this.progress.stepSkipped(this.stages.get(this.next++));
            }
            this.progress.stepDone(stage, words);
            this.next = Math.max(this.next, at + 1);
        }

        @Override
        public boolean stopRequested() {
            return this.progress.stopRequested();
        }

        /** Passes over every stage left. */
        void ended() {
            while (this.next < this.stages.size()) {
                this.progress.stepSkipped(this.stages.get(this.next++));
            }
        }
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

    /** @return the part and journal sizes a pool made here is laid out with */
    @NonNull Sizing sizing() {
        return this.sizing;
    }

    // -- types ----------------------------------------------------------------------------------------------------

    /** @return a pool's type, null for a stored token this build does not know: such a pool is held at every verb */
    static @Nullable DiskPoolType typeOf(@NonNull Row pool) {
        return DiskPoolTypes.of(pool);
    }

    /** @return that a pool is of a type this build does not know, in words: it is left as it is */
    static @NonNull Microcopy unknownTypeWords(@NonNull Row pool) {
        return words("pool_type_unknown").withArg("name", pool.get(DiskPoolModel.NAME))
            .withArg("type", Objects.toString(pool.get(DiskPoolModel.TYPE), "-"));
    }

    /** @return that a making asks for a type this build does not know, naming the types it knows */
    static @NonNull Microcopy unknownTypeAsked(@NonNull String type) {
        return words("pool_type_unknown_asked").withArg("type", type).withArg("known", DiskPoolTypes.known());
    }

    /**
     * @return why {@code verb} is not asked of the server's pool {@code name}: there is no such pool, it is of a type
     *         this build does not know, or its type does not offer the verb; null when it may be asked
     */
    static @Nullable Microcopy refusalOf(@NonNull Row server, @NonNull String name,
                                         DiskPoolVerbs.@NonNull Verb verb) {
        Row pool = NAME.matcher(name).matches()
            ? Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), name) : null;
        if (pool == null) {
            return words("pool_unknown").withArg("name", name).withArg("server", nameOf(server));
        }
        DiskPoolType type = typeOf(pool);
        if (type == null) {
            return unknownTypeWords(pool);
        }
        return type.verbs().contains(verb) ? null : words("pool_verb_not_offered").withArg("name", name)
            .withArg("type", type.words()).withArg("verb", words("pool_verb_" + verb.token()));
    }

    /**
     * @return the server's pool {@code name}, of a known type that offers {@code verb}
     * @throws Violations why it is not, in words ({@link #refusalOf})
     */
    static @NonNull Row offering(@NonNull Row server, @NonNull String name, DiskPoolVerbs.@NonNull Verb verb) {
        Microcopy refused = refusalOf(server, name, verb);
        if (refused != null) {
            throw Violations.ofForm(refused);
        }
        return Objects.requireNonNull(Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), name));
    }

    /**
     * {@link #offering}, its refusal said as sentences, as a judgement's refusals are.
     *
     * @throws Violations why it is not, in words
     */
    private static @NonNull Row offeringJudged(@NonNull Row server, @NonNull String name,
                                               DiskPoolVerbs.@NonNull Verb verb) {
        Microcopy refused = refusalOf(server, name, verb);
        if (refused != null) {
            throw Violations.ofForm(sentences(List.of(refused)));
        }
        return offering(server, name, verb);
    }

    /** @return a preview's refusal said in its verb's words */
    static @NonNull Microcopy refusedWords(DiskPoolVerbs.@NonNull Verb verb, @NonNull String name,
                                           @NonNull Microcopy refused) {
        return words(Objects.requireNonNull(verb.refusedKey(), verb.token())).withArg("name", name)
            .withArg("refusals", sentences(List.of(refused)));
    }

    /**
     * @return why a making's type may not make a pool: it is unknown (naming those known), or it offers no making;
     *         null when it may
     */
    private static @Nullable Microcopy makingRefused(@NonNull Request request) {
        DiskPoolType type = DiskPoolTypes.ofToken(request.type());
        if (type == null) {
            return unknownTypeAsked(request.type());
        }
        return type.verbs().contains(DiskPoolVerbs.MAKE) ? null : words("pool_verb_not_offered")
            .withArg("name", request.name()).withArg("type", type.words())
            .withArg("verb", words("pool_verb_" + DiskPoolVerbs.MAKE.token()));
    }

    // -- the verbs ------------------------------------------------------------------------------------------------

    /**
     * Previews a pool: the request judged by the type it asks for against the server's machine read now, nothing
     * touched; a type this build does not know is refused naming those it knows.
     *
     * @return what the plan screen and the tool say: the plan, or every reason it is refused
     */
    public @NonNull Microcopy preview(@NonNull Row server, @NonNull Request request, @NonNull HostShell shell) {
        Microcopy refused = makingRefused(request);
        if (refused != null) {
            return refusedWords(DiskPoolVerbs.MAKE, request.name(), refused);
        }
        return Objects.requireNonNull(DiskPoolTypes.ofToken(request.type())).preview(this, server, request, shell);
    }

    /**
     * Makes a pool of the type it asks for: judged first, every refusal said before anything is touched; then its rows
     * and journal written and its steps run, each recorded before it acts.
     *
     * @throws Violations every refusal, the pool being busy, or the making's failure: taken apart when the server
     *                    answered, left to the journal when it stopped answering
     */
    public @NonNull Made make(@NonNull Row server, @NonNull Request request, @NonNull HostShell shell,
                              @NonNull Progress progress) {
        if (!NAME.matcher(request.name()).matches()) {
            throw Violations.ofForm(words("pool_name_invalid").withArg("name", request.name()));
        }
        Microcopy refused = makingRefused(request);
        if (refused != null) {
            throw Violations.ofForm(sentences(List.of(refused)));
        }
        DiskPoolType type = Objects.requireNonNull(DiskPoolTypes.ofToken(request.type()));
        Lease lease = leases().acquireReentrant(keyOf(server, request.name()), 0);
        if (lease == null) {
            throw Violations.ofForm(words("pool_busy").withArg("name", request.name()));
        }
        try {
            Making making = new Making(progress, type.making().stages());
            Made made = type.make(this, server, request, shell, making);
            making.ended();
            return made;
        } finally {
            lease.release();
        }
    }

    /**
     * Previews replacing a drive of a pool: judged by its type against the machine read now, nothing touched.
     *
     * @return how it runs and what the pool has afterwards, or every reason it is refused
     */
    public @NonNull Microcopy preview(@NonNull Row server, @NonNull Replacement asked, @NonNull HostShell shell) {
        Microcopy refused = refusalOf(server, asked.name(), DiskPoolVerbs.REPLACE);
        if (refused != null) {
            return refusedWords(DiskPoolVerbs.REPLACE, asked.name(), refused);
        }
        return Objects.requireNonNull(typeOf(offering(server, asked.name(), DiskPoolVerbs.REPLACE)))
            .previewReplace(this, server, asked, shell);
    }

    /**
     * Replaces a drive of a pool through its type, under the lease of its name.
     *
     * @throws Violations every refusal, the pool being busy, a stop, or a failure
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
            Row pool = offeringJudged(server, asked.name(), DiskPoolVerbs.REPLACE);
            return Objects.requireNonNull(typeOf(pool)).replace(this, server, asked, shell, progress);
        } finally {
            lease.release();
        }
    }

    /**
     * Previews adding drives to a pool: judged by its type against the machine read now, nothing touched.
     *
     * @return what it gains now and once grown, and how it grows; or every reason it is refused
     */
    public @NonNull Microcopy previewAdd(@NonNull Row server, @NonNull Request asked, @NonNull HostShell shell) {
        Microcopy refused = refusalOf(server, asked.name(), DiskPoolVerbs.ADD);
        if (refused != null) {
            return refusedWords(DiskPoolVerbs.ADD, asked.name(), refused);
        }
        return Objects.requireNonNull(typeOf(offering(server, asked.name(), DiskPoolVerbs.ADD)))
            .previewAdd(this, server, asked, shell);
    }

    /**
     * Adds drives to a pool through its type, under the lease of its name.
     *
     * @throws Violations every refusal, the pool being busy, a stop, or a failure
     */
    public @NonNull Microcopy add(@NonNull Row server, @NonNull Request asked, @NonNull HostShell shell,
                                  @NonNull Progress progress) {
        if (!NAME.matcher(asked.name()).matches()) {
            throw Violations.ofForm(words("pool_name_invalid").withArg("name", asked.name()));
        }
        Lease lease = leases().acquireReentrant(keyOf(server, asked.name()), 0);
        if (lease == null) {
            throw Violations.ofForm(words("pool_busy").withArg("name", asked.name()));
        }
        try {
            Row pool = offeringJudged(server, asked.name(), DiskPoolVerbs.ADD);
            return Objects.requireNonNull(typeOf(pool)).add(this, server, asked, shell, progress);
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
     * Takes a pool apart on request: refused unless it is of a type this build knows, the name is typed again and
     * nothing uses its storage area (an app's folder, a kept thing in the trash, a move: the area's own rules say
     * what); then its type takes apart everything it made.
     *
     * @throws Violations every refusal, said before anything on the machine is touched
     */
    public @NonNull Microcopy takeApart(@NonNull Row server, @NonNull String name, @Nullable String typed,
                                        @NonNull HostShell shell) {
        Row pool = offering(server, name, DiskPoolVerbs.TAKE_APART);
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
            requirePrograms(server, Objects.requireNonNull(typeOf(pool)).programs(), shell);
            String mount = pool.get(DiskPoolModel.MOUNT_POINT);
            boolean keeps = !Objects.requireNonNull(typeOf(pool)).erasesDrives();
            for (StorageAreas.Area area : StorageAreas.of(server)) {
                if (!area.root().equals(mount)) {
                    continue;
                }
                if (keeps) {
                    // Its folders hold the drives' own files and go with it (JoinedPoolType.takeApart): refused while
                    // an app uses one, and for whatever else uses the area, before anything on the machine is touched.
                    for (Row folder : SharedFolders.onAreaRows(server, area)) {
                        SharedFolders.requireUnused(folder);
                    }
                }
                // Refused naming what uses it, before anything on the machine is touched; the area itself is given up
                // only once the machine let go of the mount.
                StorageAreas.requireUnused(server, mount, keeps);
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
            // A type that keeps what its drives hold leaves every file there: said so, never "empty".
            return words(Objects.requireNonNull(typeOf(pool)).erasesDrives() ? "pool_taken_apart"
                : "pool_taken_apart_kept").withArg("name", name).withArg("server", nameOf(server));
        } finally {
            lease.release();
        }
    }

    /**
     * Takes apart what a pool's operations made through its type, then forgets the pool and its latch. A pool of a
     * type this build does not know is never touched.
     *
     * @param journal the operation's journal, null for a pool no operation works on: one going back is written first,
     *                so a power cut in its middle is settled the same way
     * @param work    the work a journal written here names
     * @throws IllegalStateException for a pool of a type this build does not know, before anything is touched
     */
    void takeApart(@NonNull Row server, @NonNull Row pool, @Nullable Row journal, @NonNull HostShell shell,
                   DiskPoolSteps.@NonNull Work work) {
        DiskPoolType type = typeOf(pool);
        if (type == null) {
            throw new IllegalStateException("pool " + pool.get(DiskPoolModel.NAME) + " is of a type this build does"
                + " not know: " + pool.get(DiskPoolModel.TYPE));
        }
        String name = pool.get(DiskPoolModel.NAME);
        type.takeApart(this, server, pool, journal, shell, work);
        forget(pool);
        HostAlerts.of(server).forget(LATCH + name, alertAbout(server, name), null);
        Blast.log("POOLS: took apart", name, "on", nameOf(server));
    }

    /** Gives up the storage area at a pool's mount, once the machine let go of it. */
    static void giveUpArea(@NonNull Row server, @NonNull String mount) {
        for (StorageAreas.Area area : StorageAreas.of(server)) {
            if (area.root().equals(mount)) {
                StorageAreas.unregister(server, mount);
            }
        }
    }

    /** @return the first program of {@code use} that the server lacks now, null when it has each (or is silent) */
    static @Nullable ServerProgram missingProgram(@NonNull ProgramUse use, @NonNull HostShell shell) {
        List<ServerProgram> lacking = missingPrograms(use, shell);
        return lacking.isEmpty() ? null : lacking.getFirst();
    }

    /** @return every program of {@code use} that the server lacks now, in its order; none when it is silent */
    static @NonNull List<ServerProgram> missingPrograms(@NonNull ProgramUse use, @NonNull HostShell shell) {
        List<ServerProgram> programs = use.programs();
        Map<String, Boolean> asked = ServerProgramCheck.ask(shell, programs);
        List<ServerProgram> lacking = new ArrayList<>();
        for (ServerProgram program : programs) {
            if (Boolean.FALSE.equals(asked.get(program.command()))) {
                lacking.add(program);
            }
        }
        return lacking;
    }

    /**
     * Installs the programs of {@code use} the server lacks through its helper before the work that runs them, as a
     * folder's mount on another machine does (RemoteFolders.installFirst); a program the helper does not install
     * refuses the work. Where every one is there but the server's stored check still says one is missing (installed
     * by hand since its last heartbeat), the heartbeat is asked to read it again.
     *
     * @return the words of what was installed, null when every one was there
     * @throws Violations {@code host_programs_not_installed} in the install's own words; nothing else was done
     * @throws be.elevenways.zenit.common.refusal.DomainRefusal {@code HOST_PROGRAM_MISSING} for a program the helper
     *         does not install
     */
    static @Nullable Microcopy programsFirst(@NonNull Row server, @NonNull ProgramUse use, @NonNull HostShell shell) {
        List<ServerProgram> lacking = missingPrograms(use, shell);
        List<String> commands = new ArrayList<>();
        for (ServerProgram program : lacking) {
            if (!program.installedBy().installs()) {
                throw ServerPrograms.refusal(program, ServerPrograms.nameOf(server), words("pool_program_consequence"));
            }
            commands.add(program.command());
        }
        if (commands.isEmpty()) {
            ServerProgramCheck.Stored stored = ServerProgramCheck.storedOf(server);
            if (stored != null && use.programs().stream().anyMatch(program -> stored.missing().contains(
                    program.command()))) {
                ServerHeartbeats.askNow(server);
            }
            return null;
        }
        return ServerProgramInstall.before(server, ServerProgramInstall.run(shell, commands), ServerHeartbeats::askNow);
    }

    /**
     * Refuses pool work on a server that lacks one of the programs it runs, before anything is touched.
     *
     * @throws be.elevenways.zenit.common.refusal.DomainRefusal {@code HOST_PROGRAM_MISSING}, in the program home's
     *         words
     */
    static void requirePrograms(@NonNull Row server, @NonNull ProgramUse use, @NonNull HostShell shell) {
        ServerProgram lacking = missingProgram(use, shell);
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
     * Previews or switches a pool's spare reserve through its type, under the lease of its name.
     *
     * @param keep    whether it keeps one
     * @param preview only judged and said, nothing touched
     * @throws Violations every refusal, before anything is touched
     */
    public @NonNull Microcopy reserve(@NonNull Row server, @NonNull String name, boolean keep, boolean preview,
                                      @NonNull HostShell shell) {
        Row pool = offering(server, name, DiskPoolVerbs.RESERVE);
        Lease lease = leases().acquireReentrant(keyOf(server, name), 0);
        if (lease == null) {
            throw Violations.ofForm(words("pool_busy").withArg("name", name));
        }
        try {
            return Objects.requireNonNull(typeOf(pool)).reserve(this, server, pool, keep, preview, shell);
        } finally {
            lease.release();
        }
    }

    /**
     * Previews or opens a closed pool without one of its drives through its type, under the lease of its name.
     *
     * @param drive   the drive it opens without, by serial
     * @param typed   the drive's label typed again, or its serial when it has none
     * @param preview only judged and said, nothing touched
     * @throws Violations every refusal, before anything is touched
     */
    public @NonNull Microcopy openWithout(@NonNull Row server, @NonNull String name, @NonNull String drive,
                                          @Nullable String typed, boolean preview, @NonNull HostShell shell) {
        Row pool = offering(server, name, DiskPoolVerbs.OPEN_WITHOUT);
        Lease lease = leases().acquireReentrant(keyOf(server, name), 0);
        if (lease == null) {
            throw Violations.ofForm(words("pool_busy").withArg("name", name));
        }
        try {
            return Objects.requireNonNull(typeOf(pool)).openWithout(this, server, pool, drive, typed, preview, shell);
        } finally {
            lease.release();
        }
    }

    /**
     * Starts the check of one drive of a pool now through its type, under the lease of its name.
     *
     * @param drive the drive, by serial
     * @throws Violations every refusal, before anything starts
     */
    public @NonNull Microcopy check(@NonNull Row server, @NonNull String name, @NonNull String drive,
                                    @NonNull HostShell shell) {
        Row pool = offering(server, name, DiskPoolVerbs.CHECK);
        Lease lease = leases().acquireReentrant(keyOf(server, name), 0);
        if (lease == null) {
            throw Violations.ofForm(words("pool_busy").withArg("name", name));
        }
        try {
            return Objects.requireNonNull(typeOf(pool)).check(this, server, pool, drive, shell);
        } finally {
            lease.release();
        }
    }

    /**
     * Stops the running check of one drive of a pool through its type, under the lease of its name.
     *
     * @param drive the drive, by serial
     * @throws Violations when none runs
     */
    public @NonNull Microcopy stopCheck(@NonNull Row server, @NonNull String name, @NonNull String drive,
                                        @NonNull HostShell shell) {
        Row pool = offering(server, name, DiskPoolVerbs.STOP_CHECK);
        Lease lease = leases().acquireReentrant(keyOf(server, name), 0);
        if (lease == null) {
            throw Violations.ofForm(words("pool_busy").withArg("name", name));
        }
        try {
            return Objects.requireNonNull(typeOf(pool)).stopCheck(this, server, pool, drive, shell);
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
            DiskPoolType type = typeOf(pool);
            if (type == null) {
                // A type this build does not know: its journal is never read, let alone settled.
                settled.add(unknownTypeWords(pool));
                continue;
            }
            Lease lease = leases().acquireReentrant(keyOf(server, name), 0);
            if (lease == null) {
                continue;
            }
            try {
                Collection<String> present = type.present(server, pool, shell);
                if (present == null) {
                    continue;
                }
                String operation = journal.get(DiskPoolJournalModel.OPERATION);
                DiskPoolSteps.Decision decision = DiskPoolSteps.decide(journal.get(DiskPoolJournalModel.PHASE),
                    operation, journal.get(DiskPoolJournalModel.STEP), planOf(journal), present);
                Blast.log("POOLS: settling", operation, "on", name, "on", nameOf(server), "at",
                    journal.get(DiskPoolJournalModel.STEP), "->", decision);
                DiskPoolSteps.Work work = DiskPoolWorks.ofToken(operation);
                if (work != null && !type.works().contains(work) && decision != DiskPoolSteps.Decision.TAKE_APART) {
                    // A work its type does not declare is not this pool's to finish or drop: held for a person.
                    decision = DiskPoolSteps.Decision.HOLD;
                }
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
                this.lookAt(server, pool, shell);
            }
        } catch (RuntimeException unread) {
            Blast.log("POOLS: could not read the pools of", nameOf(server), "-", unread.getMessage());
        }
    }

    /**
     * Looks at one pool now, as every contact does: read back through its type under its lease, then tended while it
     * is ready; a pool of a type this build does not know, one with a journal or one another holder works on waits
     * for the next look.
     */
    void lookAt(@NonNull Row server, @NonNull Row pool, @NonNull HostShell shell) {
        DiskPoolType type = typeOf(pool);
        if (type == null || Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID)) != null
                || !leases().canAcquireHere()) {
            return;
        }
        Lease lease = leases().acquireReentrant(keyOf(server, pool.get(DiskPoolModel.NAME)), 0);
        if (lease == null) {
            return;
        }
        try {
            Row seen = this.observeOne(server, pool, shell);
            if (State.ofToken(seen.get(DiskPoolModel.STATE)) == State.READY && Models.get(
                    DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID)) == null) {
                type.tend(this, server, seen, shell);
            }
        } finally {
            lease.release();
        }
    }

    /**
     * Starts what is due of a server's pools, and follows what runs, each through its type; a pool of a type this
     * build does not know is never checked.
     *
     * @return what was started or ended, as each type says it
     */
    public static @NonNull List<String> runDue(@NonNull Row server, @NonNull HostShell shell, @NonNull Instant now) {
        List<String> started = new ArrayList<>();
        DiskPools pools = new DiskPools();
        for (Row pool : Models.get(DiskPoolModel.class).findByServerId(server.get(HostModel.ID))) {
            DiskPoolType type = typeOf(pool);
            if (type != null) {
                started.addAll(type.startDue(pools, server, pool, shell, now));
            }
        }
        return started;
    }

    /**
     * Reads one pool back from its machine through its type and records what it holds; a pool of a type this build
     * does not know is not read and stays as recorded.
     *
     * @return the pool as recorded now
     */
    @NonNull Row observeOne(@NonNull Row server, @NonNull Row pool, @NonNull HostShell shell) {
        DiskPoolType type = typeOf(pool);
        return type == null ? pool : type.observe(this, server, pool, shell);
    }

    /** Judges a pool's health on its latch ({@link HostAlerts}): a change is alerted once, in {@code said}. */
    static void alert(@NonNull Row server, @NonNull String name, @NonNull StorageHealth health,
                      @NonNull Microcopy said) {
        HostAlerts.of(server).judge(LATCH + name, health, StorageHealth::ofToken, alertAbout(server, name),
            () -> new HostAlerts.Alarm(NotificationEvents.STORAGE_DEGRADED, words("pool_alert_subject")
                .withArg("name", name).withArg("server", nameOf(server)).withArg("state", health.label()), said),
            () -> new HostAlerts.Alarm(NotificationEvents.STORAGE_RECOVERED, words("pool_alert_recovered")
                .withArg("name", name).withArg("server", nameOf(server)), said));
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
            Microcopy bay = HostDrives.placeOf(drives.get(serial));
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
    static @NonNull List<String> stateOf(@NonNull Row part, @NonNull String key) {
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
     * What a pool's rows hold, as its read and its attention item say it.
     *
     * @param parts   its parts as recorded (a RAID 6 pool's)
     * @param members its members as recorded (a pool of drives as they are)
     * @param folders the shared folders on its place
     * @param journal its open operation's journal, null for none
     * @param drives  its server's drives by serial
     * @param hot     its server's drives too hot to be checked now, by serial (UsageTrouble's drive heat); empty
     *                where only its health is said, which their heat is no part of
     */
    public record Recorded(@NonNull List<Row> parts, @NonNull List<Row> members, @NonNull List<Row> folders,
                           @Nullable Row journal, @NonNull Map<String, Row> drives,
                           @NonNull Map<String, DriveTemperature> hot) {

        /** What a pool's rows hold where its health is said, without its drives' heat. */
        public Recorded(@NonNull List<Row> parts, @NonNull List<Row> members, @NonNull List<Row> folders,
                        @Nullable Row journal, @NonNull Map<String, Row> drives) {
            this(parts, members, folders, journal, drives, Map.of());
        }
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
            boolean old = PrivilegedHelper.lacks(text);
            return new Read(null, null, old
                ? words("pool_helper_needed").withArg("version", PrivilegedHelper.poolNeeded())
                : words("pool_helper_unanswered").withArg("detail", Microcopy.literal(text)));
        }
        return new Read(PoolMachine.parse(result.text()), result.text(), null);
    }

    /**
     * @return what the machine holds of the server's pool {@code name} now, read by its own arrays; nothing read (no
     *         machine and no refusal) when the server has no such pool, which its judgement then says
     */
    static @NonNull Read readNamed(@NonNull Row server, @NonNull String name, @NonNull HostShell shell) {
        Row pool = NAME.matcher(name).matches()
            ? Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), name) : null;
        return pool == null ? new Read(null, null, null) : read(shell, name, arraysOf(partsOf(pool)));
    }

    /**
     * The read lines of servers' pools: one per pool, where it is mounted, its state and health, built and planned
     * size, its parts and the work running on it with its progress; four queries however many pools and parts. A
     * server whose drives were read for a pool of drives as they are has one more line naming that reading, which a
     * preview or making of server_pool_set names as its reading.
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
        for (int id : ids) {
            JoinedPoolReadings.Kept kept = JoinedPoolReadings.of(id);
            if (kept != null) {
                lines.computeIfAbsent(String.valueOf(id), unused -> new ArrayList<>()).add(new RecordReadLines.Line(
                    JoinedPoolReadings.READ_LINE, words("pool_read_kept").withArg("at", kept.readAt())
                        .withArg("drives", String.join(" ", kept.serials())).withArg("reading", kept.token())
                        .resolve(access.getLocales(), access.getMessageResolver())));
            }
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
        // The drives too hot to be checked now, as each server's drive heat names them: one query.
        Map<String, DriveTemperature> hot = new HashMap<>();
        for (Row server : Models.get(HostModel.class).find().where(HostModel.ID.in(ids)).all()) {
            hot.putAll(UsageTrouble.hotDrives(server));
        }
        Map<Integer, List<Row>> membersOf = new LinkedHashMap<>();
        for (Row member : Models.get(DiskPoolMemberModel.class).find().noCache()
                .where(DiskPoolMemberModel.POOL_ID.in(poolIds)).orderBy(DiskPoolMemberModel.NUMBER, SortOrder.ASC)
                .all()) {
            membersOf.computeIfAbsent(member.get(DiskPoolMemberModel.POOL_ID), unused -> new ArrayList<>())
                .add(member);
        }
        Map<Integer, List<StorageAreas.Area>> areas = StorageAreas.ofServers(ids);
        Map<Integer, List<Row>> foldersOn = new HashMap<>();
        for (Row folder : Models.get(SharedFolderModel.class).find().noCache()
                .where(SharedFolderModel.SERVER_ID.in(ids)).orderBy(SharedFolderModel.NAME, SortOrder.ASC).all()) {
            Integer areaId = folder.get(SharedFolderModel.AREA_ID);
            if (areaId != null) {
                foldersOn.computeIfAbsent(areaId, unused -> new ArrayList<>()).add(folder);
            }
        }
        LocaleChain locales = access.getLocales();
        MessageResolver resolver = access.getMessageResolver();
        for (Row pool : pools) {
            int id = pool.get(DiskPoolModel.ID);
            DiskPoolType type = typeOf(pool);
            Microcopy said = type == null ? words("pool_read_type_unknown")
                .withArg("mount", pool.get(DiskPoolModel.MOUNT_POINT)).withArg("said", unknownTypeWords(pool))
                : type.read(pool, new Recorded(partsOf.getOrDefault(id, List.of()),
                    membersOf.getOrDefault(id, List.of()), foldersOnPlace(pool, areas, foldersOn), journals.get(id),
                    drives, hot));
            lines.computeIfAbsent(String.valueOf((Object) pool.get(DiskPoolModel.SERVER_ID)),
                unused -> new ArrayList<>()).add(new RecordReadLines.Line(READ_LINE + pool.get(DiskPoolModel.NAME),
                    said.resolve(locales, resolver)));
        }
        return lines;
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

    /** @return every pool in trouble, as last recorded: two queries, then one per server that has one */
    public static @NonNull List<Trouble> troubled(@NonNull Map<Integer, Row> servers) {
        List<Trouble> troubled = new ArrayList<>();
        List<Row> pools = Models.get(DiskPoolModel.class).find().where(DiskPoolModel.HEALTH.isNotNull()).all();
        Map<Integer, List<Row>> membersOf = membersOf(pools);
        for (Row pool : pools) {
            StorageHealth health = StorageHealth.ofToken(pool.get(DiskPoolModel.HEALTH));
            Row server = servers.get((Integer) pool.get(DiskPoolModel.SERVER_ID));
            DiskPoolType type = typeOf(pool);
            if (type == null) {
                // Its health as last recorded says nothing while this build cannot read it: the item says why.
                if (server != null) {
                    troubled.add(new Trouble(server, pool.get(DiskPoolModel.NAME), AttentionSeverity.WARNING,
                        unknownTypeWords(pool)));
                }
                continue;
            }
            // One item per pool: its health's, or a week's mended blocks (a warning) and damaged files (an error).
            AttentionSeverity severity = health.severity();
            List<Row> members = membersOf.getOrDefault((Integer) pool.get(DiskPoolModel.ID), List.of());
            if (type.holdsDamage(pool, members)) {
                severity = AttentionSeverity.ERROR;
            } else if (severity == null && !damageOf(pool).isEmpty()) {
                severity = AttentionSeverity.WARNING;
            }
            if (severity == null || server == null) {
                continue;
            }
            Row journal = Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID));
            troubled.add(new Trouble(server, pool.get(DiskPoolModel.NAME), severity, type.health(health, pool,
                new Recorded(partsOf(pool), members, List.of(), journal, driveRows(server.get(HostModel.ID))))));
        }
        return troubled;
    }

    /** @return the members of these pools by pool id, in each join's order: one query */
    static @NonNull Map<Integer, List<Row>> membersOf(@NonNull List<Row> pools) {
        Map<Integer, List<Row>> membersOf = new LinkedHashMap<>();
        if (pools.isEmpty()) {
            return membersOf;
        }
        List<Integer> ids = new ArrayList<>();
        pools.forEach(pool -> ids.add(pool.get(DiskPoolModel.ID)));
        for (Row member : Models.get(DiskPoolMemberModel.class).find().noCache()
                .where(DiskPoolMemberModel.POOL_ID.in(ids)).orderBy(DiskPoolMemberModel.NUMBER, SortOrder.ASC).all()) {
            membersOf.computeIfAbsent(member.get(DiskPoolMemberModel.POOL_ID), unused -> new ArrayList<>())
                .add(member);
        }
        return membersOf;
    }

    /** @return the folders that live on the pool's place, of those read for the servers at once */
    private static @NonNull List<Row> foldersOnPlace(@NonNull Row pool, @NonNull Map<Integer, List<StorageAreas.Area>>
                                                     areas, @NonNull Map<Integer, List<Row>> foldersOn) {
        for (StorageAreas.Area area : areas.getOrDefault((Integer) pool.get(DiskPoolModel.SERVER_ID), List.of())) {
            if (area.root().equals(pool.get(DiskPoolModel.MOUNT_POINT))) {
                return foldersOn.getOrDefault(area.id(), List.of());
            }
        }
        return List.of();
    }

    /**
     * Why an app may not start on a folder at {@code root} of the server now: that root is the place of a pool that
     * is not open (closed, being made or taken apart, or of a type this build does not know); null when it is open or
     * no pool's place.
     */
    public static @Nullable Microcopy placeAway(@NonNull Row server, @NonNull String root) {
        for (Row pool : Models.get(DiskPoolModel.class).findByServerId(server.get(HostModel.ID))) {
            if (root.equals(pool.get(DiskPoolModel.MOUNT_POINT))
                    && (typeOf(pool) == null || State.ofToken(pool.get(DiskPoolModel.STATE)) != State.READY)) {
                return words("pool_place_away").withArg("name", pool.get(DiskPoolModel.NAME));
            }
        }
        return null;
    }

    /**
     * @return the pool whose place {@code root} of the server is when its folders hold the drives' own files (its type
     *         keeps what they hold, or is one this build does not know): such a folder goes only with its pool; null
     *         for any other root
     */
    public static @Nullable Row keepingPoolAt(@NonNull Row server, @NonNull String root) {
        for (Row pool : Models.get(DiskPoolModel.class).findByServerId(server.get(HostModel.ID))) {
            DiskPoolType type = typeOf(pool);
            if (root.equals(pool.get(DiskPoolModel.MOUNT_POINT)) && (type == null || !type.erasesDrives())) {
                return pool;
            }
        }
        return null;
    }

    /** @return whether {@code root} of the server is the place of one of its pools, which may close */
    public static boolean isPlace(@NonNull Row server, @NonNull String root) {
        for (Row pool : Models.get(DiskPoolModel.class).findByServerId(server.get(HostModel.ID))) {
            if (root.equals(pool.get(DiskPoolModel.MOUNT_POINT))) {
                return true;
            }
        }
        return false;
    }

    /**
     * @return what the pool whose place {@code root} of the server is protects against, as the choice of its kind
     *         says it; null for no pool's place or a pool of a type this build does not know
     */
    public static @Nullable Microcopy placeProtects(@NonNull Row server, @NonNull String root) {
        for (Row pool : Models.get(DiskPoolModel.class).findByServerId(server.get(HostModel.ID))) {
            if (root.equals(pool.get(DiskPoolModel.MOUNT_POINT))) {
                DiskPoolType type = typeOf(pool);
                return type == null ? null : type.protects();
            }
        }
        return null;
    }

    /**
     * @return the apps of the server that use the pool's place, by id, each once: those its shared folders are given
     *         to, and those whose own folders (an app's, a database server's) lie on its area; not one whose folder
     *         stands on one drive beside the join, which goes by that drive alone
     */
    static @NonNull List<Integer> usersOf(@NonNull Row server, @NonNull Row pool) {
        Set<Integer> apps = new LinkedHashSet<>();
        for (Row folder : DiskPoolState.foldersOf(server, pool)) {
            for (Row use : Models.get(SharedFolderUseModel.class).findOf(folder.get(SharedFolderModel.ID))) {
                if (use.get(SharedFolderUseModel.TAKEN_AWAY_AT) == null) {
                    apps.add(use.get(SharedFolderUseModel.INSTANCE_ID));
                }
            }
        }
        List<Integer> owners = new ArrayList<>();
        for (StorageAreas.Area area : StorageAreas.of(server)) {
            if (area.root().equals(pool.get(DiskPoolModel.MOUNT_POINT))) {
                for (Row volume : Models.get(InstanceVolumeModel.class).find()
                        .where(InstanceVolumeModel.AREA_ID.eq(area.id()))
                        .where(InstanceVolumeModel.POOL_MEMBER_ID.isNull()).all()) {
                    owners.add(volume.get(InstanceVolumeModel.INSTANCE_ID));
                }
            }
        }
        if (!owners.isEmpty()) {
            // A folder whose app moved to another server since names this area no more: only those here use it.
            for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(owners))
                    .where(InstanceModel.onServer(server.get(HostModel.ID))).all()) {
                apps.add(app.get(InstanceModel.ID));
            }
        }
        return List.copyOf(apps);
    }

    /**
     * Stops every running app that uses the pool's place ({@link #usersOf}), as its place closes under it; one that
     * cannot be stopped is logged and the place closes all the same (its files are gone from it either way).
     */
    static void stopUsers(@NonNull Row server, @NonNull Row pool) {
        InstanceService instances = new InstanceService();
        for (int appId : usersOf(server, pool)) {
            try {
                if (instances.stopAsItsPlaceCloses(appId)) {
                    Blast.log("POOLS: stopped app", appId, "on", nameOf(server), "- a drive of",
                        pool.get(DiskPoolModel.NAME), "went away");
                }
            } catch (RuntimeException failed) {
                Blast.log("POOLS: app", appId, "on", nameOf(server), "was not stopped -",
                    HohenheimViolations.reasonOf(failed));
            }
        }
    }

    /**
     * Starts the apps using the pool's place whose start was refused, or which its closing stopped, since
     * {@code since}, as a folder that came back starts them.
     */
    static void startWaiting(@NonNull Row server, @NonNull Row pool, @NonNull Instant since) {
        RemoteFolders.startWaiting(usersOf(server, pool), pool.get(DiskPoolModel.NAME), server, since);
    }

    /**
     * What a server's recorded pools speak for in its storage reading: the devices their types name (a RAID 6 pool's
     * part arrays, the Btrfs filesystems of the drives of a pool of drives as they are), which raise no alert or
     * attention item of their own (the pool raises one), and the going of their drives. A pool of a type this build
     * does not know speaks for no device: each says its own.
     *
     * @param parts       the name prefixes of the devices they speak for, {@code hoh-<pool>-p} for a RAID 6 pool's arrays
     * @param drives      the identities of the drives they hold
     * @param filesystems the UUIDs of the Btrfs filesystems they speak for
     */
    public record Spoken(@NonNull Set<String> parts, @NonNull Set<String> drives, @NonNull Set<String> filesystems) {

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

        /** @return whether {@code device} is the filesystem of a drive a recorded pool holds, by the UUID it stands at */
        public boolean filesystemOf(@NonNull StorageDevice device) {
            return device.node() != null && device.source().equals(StorageHealthSources.BTRFS.id())
                && this.filesystems.contains(device.node());
        }

        /** @return whether a recorded pool says {@code device}'s health in its stead: a part or a drive's filesystem */
        public boolean covers(@NonNull StorageDevice device) {
            return this.partOf(device) || this.filesystemOf(device);
        }

        /** @return whether {@code device} is a drive a recorded pool holds, as its SMART source names it */
        public boolean driveOf(@NonNull StorageDevice device) {
            return device.name() != null && device.source().equals(StorageHealthSources.SMART.id())
                && this.drives.contains(device.name());
        }
    }

    /** @return what the server's recorded pools speak for: one query, three when it has a pool */
    public static @NonNull Spoken spokenFor(int serverId) {
        Set<String> parts = new LinkedHashSet<>();
        Set<String> filesystems = new LinkedHashSet<>();
        List<Row> pools = Models.get(DiskPoolModel.class).findByServerId(serverId);
        if (pools.isEmpty()) {
            return new Spoken(Set.of(), Set.of(), Set.of());
        }
        Map<Integer, List<Row>> membersOf = membersOf(pools);
        for (Row pool : pools) {
            DiskPoolType type = typeOf(pool);
            if (type != null) {
                parts.addAll(type.speaksFor(pool));
                filesystems.addAll(type.filesystemsOf(pool, membersOf.getOrDefault((Integer) pool.get(
                    DiskPoolModel.ID), List.of())));
            }
        }
        Set<String> drives = new LinkedHashSet<>();
        for (Row drive : Models.get(HostDriveModel.class).find().where(HostDriveModel.SERVER_ID.eq(serverId))
                .where(HostDriveModel.POOL_ID.isNotNull()).all()) {
            drives.add(drive.get(HostDriveModel.IDENTITY));
        }
        return new Spoken(Set.copyOf(parts), Set.copyOf(drives), Set.copyOf(filesystems));
    }

    // -- the pool's records ---------------------------------------------------------------------------------------

    /** @return a new pool's row, not saved yet: its server, name, mount, type and state, nothing built */
    static @NonNull Row newPool(@NonNull Row server, @NonNull String name, @NonNull DiskPoolType type) {
        Row pool = Models.get(DiskPoolModel.class).createEmptyRow();
        pool.set(DiskPoolModel.SERVER_ID, server.get(HostModel.ID));
        pool.set(DiskPoolModel.NAME, name);
        pool.set(DiskPoolModel.MOUNT_POINT, mountOf(name));
        pool.set(DiskPoolModel.TYPE, type.token());
        pool.set(DiskPoolModel.STATE, State.MAKING.token());
        pool.set(DiskPoolModel.BUILT_BYTES, 0L);
        pool.set(DiskPoolModel.READ_AT, Now.instant());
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
            Models.get(DiskPoolMemberModel.class).find().where(DiskPoolMemberModel.POOL_ID.eq(poolId)).delete();
            Models.get(DiskPoolPartModel.class).find().where(DiskPoolPartModel.POOL_ID.eq(poolId)).delete();
            Models.get(DiskPoolModel.class).find().where(DiskPoolModel.ID.eq(poolId)).delete();
            return null;
        });
    }

    /**
     * @return why the name {@code name} cannot be a new pool's on the server: not a name the helper takes, another
     *         pool's, or another storage area's place; empty when it can
     */
    static @NonNull List<Microcopy> nameRefusals(@NonNull Row server, @NonNull String name) {
        if (!NAME.matcher(name).matches()) {
            return List.of(words("pool_name_invalid").withArg("name", name));
        }
        if (Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), name) != null) {
            return List.of(words("pool_name_in_use").withArg("name", name));
        }
        for (StorageAreas.Area area : StorageAreas.of(server)) {
            if (area.root().equals(mountOf(name))) {
                return List.of(words("pool_name_in_use").withArg("name", name));
            }
        }
        return List.of();
    }

    /** @return the serials of the whole disks the server's drive inventory lists now, null when it was not read */
    static @Nullable Set<String> presentSerials(@NonNull HostShell shell) {
        HostShell.Result result = shell.run(HostDrives.lines(shell));
        List<HostDrives.Listed> listed = HostDrives.parse(result.text(), result.exitCode());
        if (listed == null) {
            return null;
        }
        Set<String> serials = new LinkedHashSet<>();
        for (HostDrives.Listed drive : listed) {
            if (drive.serial() != null) {
                serials.add(drive.serial());
            }
        }
        return serials;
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
        return Microcopy.sentences(said);
    }

    /** @return clauses said as sentences, each closed with its stop, one after another */
    static @NonNull Microcopy sentences(@NonNull List<Microcopy> clauses) {
        List<Microcopy> said = new ArrayList<>();
        for (Microcopy clause : clauses) {
            said.add(words("pool_sentence").withArg("words", clause));
        }
        return Microcopy.sentences(said);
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

    /** @return a pool's members in the join's order */
    static @NonNull List<Row> poolMembers(@NonNull Row pool) {
        return Models.get(DiskPoolMemberModel.class).findByPoolId(pool.get(DiskPoolModel.ID));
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
        return arm(shell, ARM_SECONDS, verb, args);
    }

    /** {@link #arm(HostShell, PrivilegedHelper.Verb, String...)} given {@code seconds} to answer. */
    static @NonNull String arm(@NonNull HostShell shell, long seconds, PrivilegedHelper.@NonNull Verb verb,
                               @NonNull String... args) {
        HostShell.Result result = shell.run(PrivilegedHelper.pool(shell, verb, args), seconds);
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

    /** @return where a drive of a pool of drives as they are is mounted by itself, by its file system's UUID */
    public static @NonNull String memberMountOf(@NonNull String name, @NonNull String filesystem) {
        return MOUNTS + "/." + name + "/" + filesystem;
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
