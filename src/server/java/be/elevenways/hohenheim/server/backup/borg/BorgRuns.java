package be.elevenways.hohenheim.server.backup.borg;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * The one queue of Hohenheim's own Borg commands per repository (ruling B2): readers together, a writer alone, each
 * waiting for its turn without a deadline.
 *
 * AIDEV-NOTE: this orders Hohenheim's own commands only, by the repository's address in one process. Against every
 * other writer (another Hohenheim, a person's own Borg) the repository's lock decides, which a helper meets with its
 * own random host id: refused, never shared, and never broken by Hohenheim.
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

    private static final Map<String, ReadWriteLock> QUEUES = new ConcurrentHashMap<>();

    private BorgRuns() {
    }

    /** Runs a command that only reads the repository, beside other readers. */
    public static <T, E extends Exception> T reading(@NonNull BorgAddress repository, @NonNull Command<T, E> command)
            throws E {
        ReadWriteLock queue = queueOf(repository);
        queue.readLock().lock();
        try {
            return command.run();
        } finally {
            queue.readLock().unlock();
        }
    }

    /** Runs a command that writes the repository, once every reader and writer before it ended. */
    public static <T, E extends Exception> T writing(@NonNull BorgAddress repository, @NonNull Command<T, E> command)
            throws E {
        ReadWriteLock queue = queueOf(repository);
        queue.writeLock().lock();
        try {
            return command.run();
        } finally {
            queue.writeLock().unlock();
        }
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
