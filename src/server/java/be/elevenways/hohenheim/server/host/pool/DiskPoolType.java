package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.ProgramUse;
import be.elevenways.hohenheim.server.host.StorageHealth;
import be.elevenways.protoblast.common.annotation.BlastDiscoverable;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * A type of disk pool: what it takes and survives, the verbs and works it offers, and the mechanics the shell asks of
 * it (its judgement, its machine read back, its health and the checks due).
 *
 * AIDEV-NOTE: the shell (DiskPools: lease, journal, settle, forward, alert latch, record, the tool) resolves a pool's
 * type from its stored token ({@code disk_pools.type}) and calls it, never assuming one; a token no registered type
 * carries fails closed there (DiskPools.typeOf): such a pool is not observed, opened, changed or taken apart. Types
 * are discovered at compile time and register themselves (DiskPoolTypes#register): a type is one class. The shell
 * calls a verb's method only when {@link #verbs()} lists the verb, so a verb's default here is never reached by a
 * type that does not offer it; reached anyway, it refuses as a defect.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastDiscoverable(registrar = "be.elevenways.hohenheim.server.host.pool.DiskPoolTypes#register")
public interface DiskPoolType {

    /** @return its id; the stored token is its path */
    @NonNull Identifier id();

    /** @return the stored token: its id's path */
    default @NonNull String token() {
        return this.id().getPath();
    }

    /** @return its name in words ({@code pool_type_<token>}) */
    default @NonNull Microcopy words() {
        return DiskPools.words("pool_type_" + this.token());
    }

    /** @return what it protects against, as the choice of a kind says it: read off how many drives may fail */
    default @NonNull Microcopy protects() {
        return this.mayFail() == 0 ? DiskPools.words("pool_kind_protects_nothing")
            : DiskPools.words("pool_kind_protects").withArg("fail", this.mayFail());
    }

    /** @return what it does with the drives it takes, the choice's quiet line: read off whether it erases them */
    default @NonNull Microcopy takes() {
        return this.erasesDrives() ? DiskPools.words("pool_kind_takes_erased").withArg("least", this.leastDrives())
            : DiskPools.words("pool_kind_takes_kept");
    }

    /** @return the fewest drives a pool of it is made of */
    int leastDrives();

    /** @return how many of its drives may fail with no file lost */
    int mayFail();

    /** @return whether it erases the drives it takes, rather than keeping what they hold */
    boolean erasesDrives();

    /**
     * @return the lowest privileged helper version doing all a pool of it asks of its server, every arm it calls as it
     *         answers now: what a server holding one needs ({@code StorageAreas.helperNeeded})
     */
    int helperNeeded();

    /**
     * @return whether its pool has a page of its own (board FO184), listed from its server; with {@link #onKindChoice}
     *         its kind is made on a page of its own too. One without is listed nowhere and its kind is not made in the
     *         panel
     */
    boolean hasPage();

    /**
     * @return whether its kind is a card of the panel's kind choice (board FO184 screen 1), made there or not; one that
     *         is not is made through the tool alone until a board draws its card
     */
    boolean onKindChoice();

    /**
     * @return the helper arm whose {@code watch} waits on the machine for a pool of it changing (its drives leaving or
     *         coming back), so JoinedPoolWatch looks at it at once; null for a pool nothing watches between looks
     */
    PrivilegedHelper.@Nullable Verb watchedThrough();

    /** @return the programs a pool of it runs on its server */
    @NonNull ProgramUse programs();

    /** @return the verbs a pool of it offers */
    @NonNull List<DiskPoolVerbs.Verb> verbs();

    /** @return the works its journals may name; a settle holds a journal naming any other */
    @NonNull List<DiskPoolSteps.Work> works();

    /** @return the work that makes a pool of it, one of {@link #works()}: its stages are a making's steps */
    DiskPoolSteps.@NonNull Work making();

    /**
     * Previews a pool of this type: the request judged against the machine read now, nothing touched.
     *
     * @return the plan, or every reason it is refused
     */
    @NonNull Microcopy preview(@NonNull DiskPools pools, @NonNull Row server, DiskPools.@NonNull Request request,
                               @NonNull HostShell shell);

    /**
     * Makes a pool of this type, under the lease of its name the shell holds: judged first, then its rows and journal
     * written and its work run through {@link DiskPools#forward}.
     *
     * @throws be.elevenways.zenit.common.validation.Violations every refusal, or the making's failure
     */
    DiskPools.@NonNull Made make(@NonNull DiskPools pools, @NonNull Row server, DiskPools.@NonNull Request request,
                                 @NonNull HostShell shell, DiskPools.@NonNull Progress progress);

    /** @return how replacing a drive runs and what the pool has afterwards, or every reason it is refused */
    default @NonNull Microcopy previewReplace(@NonNull DiskPools pools, @NonNull Row server,
                                              DiskPools.@NonNull Replacement asked, @NonNull HostShell shell) {
        throw unoffered(DiskPoolVerbs.REPLACE);
    }

    /** Replaces a drive of a pool, under the lease of its name the shell holds. */
    default @NonNull Microcopy replace(@NonNull DiskPools pools, @NonNull Row server,
                                       DiskPools.@NonNull Replacement asked, @NonNull HostShell shell,
                                       DiskPools.@NonNull Progress progress) {
        throw unoffered(DiskPoolVerbs.REPLACE);
    }

    /** @return what adding drives gains and how it runs, or every reason it is refused */
    default @NonNull Microcopy previewAdd(@NonNull DiskPools pools, @NonNull Row server,
                                          DiskPools.@NonNull Request asked, @NonNull HostShell shell) {
        throw unoffered(DiskPoolVerbs.ADD);
    }

    /** Adds drives to a pool, under the lease of its name the shell holds. */
    default @NonNull Microcopy add(@NonNull DiskPools pools, @NonNull Row server, DiskPools.@NonNull Request asked,
                                   @NonNull HostShell shell, DiskPools.@NonNull Progress progress) {
        throw unoffered(DiskPoolVerbs.ADD);
    }

    /** Previews or switches a pool's spare reserve, under the lease of its name the shell holds. */
    default @NonNull Microcopy reserve(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool, boolean keep,
                                       boolean preview, @NonNull HostShell shell) {
        throw unoffered(DiskPoolVerbs.RESERVE);
    }

    /**
     * Previews or opens a closed pool without one of its drives, which is away, under the lease of its name the shell
     * holds.
     *
     * @param drive   the drive it opens without, by serial
     * @param typed   what the caller typed to confirm it: the drive's label, or its serial when it has none
     * @param preview only judged and said, nothing touched
     */
    default @NonNull Microcopy openWithout(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool,
                                           @NonNull String drive, @Nullable String typed, boolean preview,
                                           @NonNull HostShell shell) {
        throw unoffered(DiskPoolVerbs.OPEN_WITHOUT);
    }

    /**
     * Starts the check of one drive of a pool now, beside its schedule, under the lease of its name the shell holds.
     *
     * @param drive the drive, by serial
     * @throws be.elevenways.zenit.common.validation.Violations every refusal, before anything starts
     */
    default @NonNull Microcopy check(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool,
                                     @NonNull String drive, @NonNull HostShell shell) {
        throw unoffered(DiskPoolVerbs.CHECK);
    }

    /**
     * Stops the running check of one drive of a pool, under the lease of its name the shell holds.
     *
     * @param drive the drive, by serial
     * @throws be.elevenways.zenit.common.validation.Violations when none runs
     */
    default @NonNull Microcopy stopCheck(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool,
                                         @NonNull String drive, @NonNull HostShell shell) {
        throw unoffered(DiskPoolVerbs.STOP_CHECK);
    }

    /**
     * Takes apart what a pool's operations made on the machine, its undo journal written first, and gives up its
     * storage area once the machine let go of its mount ({@link DiskPools#giveUpArea}); the shell forgets the pool.
     *
     * @param journal the operation's journal, null for a pool no operation works on
     * @param work    the work a journal written here names
     */
    void takeApart(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool, @Nullable Row journal,
                   @NonNull HostShell shell, DiskPoolSteps.@NonNull Work work);

    /**
     * Reads one pool back from its machine and records its state and health, the change of health alerted once
     * through the shell's latch ({@link DiskPools#alert}).
     *
     * @return the pool as recorded now
     */
    @NonNull Row observe(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool, @NonNull HostShell shell);

    /** What a look does beside reading a pool that is ready and idle: its own upkeep, each failure only logged. */
    void tend(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool, @NonNull HostShell shell);

    /**
     * @return the serials of the drives the server holds now, as a settle judges an interrupted work by them; null
     *         when the server could not be read, so nothing is decided
     */
    @Nullable Collection<String> present(@NonNull Row server, @NonNull Row pool, @NonNull HostShell shell);

    /**
     * Starts what is due of the checks of a pool, and follows those that run, as the hourly task asks.
     *
     * @return what was started or ended, nothing on a pool not ready
     */
    @NonNull List<String> startDue(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool,
                                   @NonNull HostShell shell, @NonNull Instant now);

    /**
     * @param recorded what the pool's rows hold, read for every pool of the read at once
     * @return the pool as the server's read says it: where, its state and health, its size and its running work
     */
    @NonNull Microcopy read(@NonNull Row pool, DiskPools.@NonNull Recorded recorded);

    /** @return the pool's recorded health in words, as its attention item says it */
    @NonNull Microcopy health(@NonNull StorageHealth health, @NonNull Row pool, DiskPools.@NonNull Recorded recorded);

    /** @return the name prefixes of the storage devices the pool speaks for, which raise nothing of their own */
    @NonNull Set<String> speaksFor(@NonNull Row pool);

    /**
     * @param members the pool's members as recorded, read for every pool of its server at once
     * @return the UUIDs of the Btrfs filesystems the pool speaks for, whose counters raise nothing of their own
     */
    default @NonNull Set<String> filesystemsOf(@NonNull Row pool, @NonNull List<Row> members) {
        return Set.of();
    }

    /**
     * @param members the pool's members as recorded, read for every pool at once
     * @return whether the pool holds a damaged file its checks found, which its attention item says as an error
     */
    default boolean holdsDamage(@NonNull Row pool, @NonNull List<Row> members) {
        return DiskPools.holdsDamage(pool);
    }

    /** @return the defect of a verb asked of a type that does not offer it, past the shell's refusal */
    static @NonNull IllegalStateException unoffered(DiskPoolVerbs.@NonNull Verb verb) {
        return new IllegalStateException("this pool type offers no " + verb.token());
    }
}
