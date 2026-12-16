package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.DiskPoolPartModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * One run of an operation on a disk pool: the pool, its journal and plan, the server's shell, and the helpers its
 * steps act through; a settle's run does not wait for the kernel, an operation's does.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DiskPoolRun {

    /** How often a waiting step asks the machine again. */
    static final Duration ASK_EVERY = Duration.ofSeconds(2);

    /** A step that waits on the kernel, in a run that does not wait: the journal stays at it, saying how far. */
    public static final class NotYet extends RuntimeException {

        private final transient Microcopy words;

        NotYet(@NonNull Microcopy words) {
            super("not yet", null, false, false);
            this.words = words;
        }

        /** @return how far the kernel is, in words */
        public @NonNull Microcopy words() {
            return this.words;
        }
    }

    /** The caller asked the run to stop between two of its steps or while it waited on the kernel. */
    public static final class Stopped extends RuntimeException {

        Stopped() {
            super("its caller asked it to stop", null, false, false);
        }
    }

    private final DiskPools pools;
    private final Row server;
    private final Row pool;
    private final Row journal;
    private final Map<?, ?> plan;
    private final HostShell shell;
    private final DiskPools.Progress progress;
    private final boolean waits;

    DiskPoolRun(@NonNull DiskPools pools, @NonNull Row server, @NonNull Row pool, @NonNull Row journal,
                @NonNull HostShell shell, DiskPools.@NonNull Progress progress, boolean waits) {
        this.pools = pools;
        this.server = server;
        this.pool = pool;
        this.journal = journal;
        this.plan = DiskPools.planOf(journal);
        this.shell = shell;
        this.progress = progress;
        this.waits = waits;
    }

    /** @return the pools' sizing this run was started with */
    @NonNull DiskPools pools() {
        return this.pools;
    }

    /** @return the server */
    public @NonNull Row server() {
        return this.server;
    }

    /** @return the pool's row */
    public @NonNull Row pool() {
        return this.pool;
    }

    /** @return the journal's row */
    public @NonNull Row journal() {
        return this.journal;
    }

    /** @return what the run reports to and whether its caller asked it to stop */
    DiskPools.@NonNull Progress progress() {
        return this.progress;
    }

    /** @return the journal's plan, as JSON read back */
    public @NonNull Map<?, ?> plan() {
        return this.plan;
    }

    /** @return the plan's value of {@code key} as text, null when it holds none */
    public @Nullable String planned(@NonNull String key) {
        Object value = this.plan.get(key);
        return value == null ? null : String.valueOf(value);
    }

    /** @return the plan's list under {@code key}, as text, empty when it holds none */
    public @NonNull List<String> plannedList(@NonNull String key) {
        List<String> listed = new ArrayList<>();
        if (this.plan.get(key) instanceof List<?> values) {
            for (Object value : values) {
                listed.add(value instanceof Number number ? String.valueOf(number.longValue()) : String.valueOf(value));
            }
        }
        return listed;
    }

    /** @return the server's shell */
    public @NonNull HostShell shell() {
        return this.shell;
    }

    /** @return the pool's name */
    public @NonNull String name() {
        return this.pool.get(DiskPoolModel.NAME);
    }

    /** @return where the pool is mounted */
    public @NonNull String mount() {
        return this.pool.get(DiskPoolModel.MOUNT_POINT);
    }

    /** @return the server's name */
    public @NonNull String serverName() {
        return String.valueOf((Object) this.server.get(HostModel.NAME));
    }

    /** @return the pool's parts, every planned one, in the volume's order, read now */
    public @NonNull List<Row> parts() {
        return Models.get(DiskPoolPartModel.class).findByPoolId(this.pool.get(DiskPoolModel.ID));
    }

    /** @return part {@code number}'s row, read now */
    public @NonNull Row part(int number) {
        for (Row part : this.parts()) {
            if ((int) part.get(DiskPoolPartModel.NUMBER) == number) {
                return part;
            }
        }
        throw new IllegalStateException("pool " + this.name() + " has no part " + number);
    }

    /** @return {@code <part>:<uuid>}, how the helper names part {@code number}'s array */
    public @NonNull String array(int number) {
        return DiskPools.arrayOf(this.part(number));
    }

    /** @return every part's {@code <part>:<uuid>}, as the helper's pool-read and volume removal take them */
    public @NonNull List<String> arrays() {
        return DiskPools.arraysOf(this.parts());
    }

    /** @return part {@code number}'s members, by serial */
    public @NonNull List<String> members(int number) {
        return DiskPools.membersOf(this.part(number));
    }

    /** Runs one pool arm on the server. */
    public @NonNull String arm(PrivilegedHelper.@NonNull Verb verb, @NonNull String... args) {
        return DiskPools.arm(this.shell, verb, args);
    }

    /** {@link #arm(PrivilegedHelper.Verb, String...)} given {@code seconds} to answer. */
    public @NonNull String arm(long seconds, PrivilegedHelper.@NonNull Verb verb, @NonNull String... args) {
        return DiskPools.arm(this.shell, seconds, verb, args);
    }

    /** @return what the machine holds of the pool now */
    public @NonNull PoolMachine machine() {
        return Objects.requireNonNull(DiskPools.read(this.shell, this.name(), this.arrays()).machine(),
            "the server stopped answering");
    }

    /**
     * Waits until the kernel is done: {@code left} answers null once it is, else how far it is in words; a run that
     * does not wait ends the step there ({@link NotYet}), its journal kept.
     *
     * @throws Stopped when the caller asked the run to stop meanwhile
     */
    public void await(@NonNull Function<PoolMachine, @Nullable Microcopy> left) {
        while (true) {
            Microcopy how = left.apply(this.machine());
            if (how == null) {
                return;
            }
            if (!this.waits) {
                throw new NotYet(how);
            }
            if (this.progress.stopRequested()) {
                throw new Stopped();
            }
            try {
                Pace.sleep(ASK_EVERY, this.progress::stopRequested);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while the kernel worked", interrupted);
            }
        }
    }

    /** Writes part {@code number}'s members, {@code old} replaced by {@code with}. */
    public void replaceMember(int number, @NonNull String old, @NonNull String with) {
        Row part = this.part(number);
        List<String> members = new ArrayList<>();
        for (String member : DiskPools.membersOf(part)) {
            members.add(member.equals(old) ? with : member);
        }
        part.set(DiskPoolPartModel.MEMBERS, Zenit.DRY.toJson(members));
        Models.get(DiskPoolPartModel.class).save(part);
    }

    /** @return the words of {@code key} in the disk pool's scope */
    public static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.DISK_POOL.of(key);
    }
}
