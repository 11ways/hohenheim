package be.elevenways.hohenheim.server.backup.borg;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;

/**
 * The one queue of Hohenheim's own Borg commands per repository (ruling B2): readers together, a writer alone, each
 * waiting for its turn without a deadline.
 *
 * AIDEV-NOTE: this orders Hohenheim's own commands only, by the repository's address in one process. Against every
 * other writer (another Hohenheim, a person's own Borg) the repository's lock decides, which a helper meets with its
 * own random host id: refused, never shared, and never broken by Hohenheim.
 *
 * AIDEV-NOTE: the queue is fair, so a writer that waits keeps every reader asked after it waiting too: a download
 * started while a nightly backup waits never lets that backup miss its night. A reader that a person may end (a
 * download, a backup's list being read) is named with its stop, so the waiting writer's run says what it waits for
 * and the person can end it ({@link #stop}).
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class BorgRuns {

    /** One Borg command that may fail. */
    @FunctionalInterface
    public interface Command<T, E extends Exception> {
        T run() throws E;
    }

    /**
     * One reader holding the repository's turn now.
     *
     * @param id    its number in this process, what a stop names
     * @param what     what it reads, in words; null for Hohenheim's own short reads
     * @param backupId the backup it reads, whose app's rights a stop asks; null for none
     * @param since    when it got its turn
     * @param stop     ends it; null for a reader nobody ends
     */
    public record Reader(long id, @Nullable Microcopy what, @Nullable Integer backupId, @NonNull Instant since,
                         @Nullable Runnable stop) {
    }

    private static final Map<String, ReadWriteLock> QUEUES = new ConcurrentHashMap<>();

    private static final Map<String, Map<Long, Reader>> READERS = new ConcurrentHashMap<>();

    private static final AtomicLong SEQUENCE = new AtomicLong();

    private BorgRuns() {
    }

    /** Runs a command that only reads the repository, beside other readers. */
    public static <T, E extends Exception> T reading(@NonNull BorgAddress repository, @NonNull Command<T, E> command)
            throws E {
        return reading(repository, null, null, null, command);
    }

    /**
     * Runs a command that only reads the repository, beside other readers, named while it holds its turn.
     *
     * @param what     what it reads, in words, for the run of a writer that waits for it
     * @param backupId the backup it reads
     * @param stop     ends the command, for a person who would rather the writer went first
     */
    public static <T, E extends Exception> T reading(@NonNull BorgAddress repository, @Nullable Microcopy what,
                                                     @Nullable Integer backupId,
                                                     @Nullable Runnable stop, @NonNull Command<T, E> command)
            throws E {
        ReadWriteLock queue = queueOf(repository);
        Map<Long, Reader> held = READERS.computeIfAbsent(repository.spelled(), address -> new ConcurrentHashMap<>());
        queue.readLock().lock();
        Reader reader = new Reader(SEQUENCE.incrementAndGet(), what, backupId, Now.instant(), stop);
        try {
            held.put(reader.id(), reader);
            return command.run();
        } finally {
            held.remove(reader.id());
            queue.readLock().unlock();
        }
    }

    /**
     * The stop of a reader whose helper starts after it got its turn: a stop asked before the helper runs is kept and
     * ends the helper the moment it is handed over ({@link BorgHelper#drain}'s {@code stoppable}).
     */
    public static final class Stopper implements Runnable, Consumer<Runnable> {

        private final AtomicReference<Runnable> helper = new AtomicReference<>();
        private volatile boolean asked;

        @Override
        public void run() {
            this.asked = true;
            Runnable stop = this.helper.get();
            if (stop != null) {
                stop.run();
            }
        }

        @Override
        public void accept(@NonNull Runnable stop) {
            this.helper.set(stop);
            if (this.asked) {
                stop.run();
            }
        }
    }

    /** Runs a command that writes the repository, once every reader and writer before it ended. */
    public static <T, E extends Exception> T writing(@NonNull BorgAddress repository, @NonNull Command<T, E> command)
            throws E {
        return writing(repository, readers -> { }, command);
    }

    /**
     * {@link #writing(BorgAddress, Command)}, telling {@code waits} the readers holding the repository when its turn
     * does not come at once.
     */
    public static <T, E extends Exception> T writing(@NonNull BorgAddress repository,
                                                     @NonNull Consumer<List<Reader>> waits,
                                                     @NonNull Command<T, E> command) throws E {
        ReadWriteLock queue = queueOf(repository);
        if (!queue.writeLock().tryLock()) {
            // Another writer alone holding the turn names no read: the run says only what it does itself.
            List<Reader> holding = readers(repository);
            if (!holding.isEmpty()) {
                waits.accept(holding);
            }
            queue.writeLock().lock();
        }
        try {
            return command.run();
        } finally {
            queue.writeLock().unlock();
        }
    }

    /** @return the readers holding the repository's turn now, the oldest first */
    public static @NonNull List<Reader> readers(@NonNull BorgAddress repository) {
        Map<Long, Reader> held = READERS.get(repository.spelled());
        List<Reader> readers = new ArrayList<>(held == null ? List.of() : held.values());
        readers.sort((one, other) -> Long.compare(one.id(), other.id()));
        return readers;
    }

    /** @return the reader of that number holding a turn at any repository now, null when none does */
    public static @Nullable Reader reader(long readerId) {
        for (Map<Long, Reader> held : READERS.values()) {
            Reader reader = held.get(readerId);
            if (reader != null) {
                return reader;
            }
        }
        return null;
    }

    /**
     * Ends a named reader of any repository: its stop runs, and its turn ends with its command.
     *
     * @return whether a reader of that number held a turn and could be ended
     */
    public static boolean stop(long readerId) {
        Reader reader = reader(readerId);
        if (reader == null || reader.stop() == null) {
            return false;
        }
        reader.stop().run();
        return true;
    }

    /**
     * @return what a writer's run says while it waits for {@code readers}: the first one a person may end by its
     *         words and how many others read beside it, else that Hohenheim's own reads hold the repository
     */
    public static @NonNull Microcopy waitsFor(@NonNull List<Reader> readers) {
        for (Reader reader : readers) {
            if (reader.what() != null) {
                return HohenheimMicrocopy.INSTANCE_BACKUP.of("borg_waits_for_reader").withArg("what", reader.what())
                    .withArg("since", reader.since()).withArg("others", readers.size() - 1);
            }
        }
        return HohenheimMicrocopy.INSTANCE_BACKUP.of("borg_waits_for_reads").withArg("count", readers.size());
    }

    /** @return how many of Hohenheim's commands wait for their turn at the repository now */
    public static int waiting(@NonNull BorgAddress repository) {
        ReadWriteLock queue = QUEUES.get(repository.spelled());
        return queue instanceof ReentrantReadWriteLock fair ? fair.getQueueLength() : 0;
    }

    private static @NonNull ReadWriteLock queueOf(@NonNull BorgAddress repository) {
        return QUEUES.computeIfAbsent(repository.spelled(), address -> new ReentrantReadWriteLock(true));
    }
}
