package be.elevenways.hohenheim.server.backup.files;

import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.thread.JobRunner;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * The files of one run worked on several at once, their results taken by the thread that hands them out: what a run
 * keeps of its files needs no lock. A small file costs a storage's answers, not its bytes, so one at a time waits.
 *
 * AIDEV-NOTE: bounded twice. {@link #MOST_FILES} is what the storage is asked at once: one that slows down answers
 * later and so is asked less, and its adapter's own waits hold a file's place. {@link #MOST_BYTES} is what lies in
 * memory, each file some four times over (plain, sealed, sent, read back) beside an app of 1 GB. A larger file is
 * worked on alone.
 *
 * AIDEV-NOTE: {@link #close} waits for every file handed out, so nothing of a run touches a storage once the turn it
 * runs in is let go.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class SeveralFiles<T> implements AutoCloseable {

    static final int MOST_FILES = 16;
    static final long MOST_BYTES = 16L << 20;

    private static final JobRunner THREADS = JobRunner.createProcessGlobal("file-sets");

    /** Takes what the work on one file gave. */
    @FunctionalInterface
    public interface Taker<T> {

        void take(T result) throws IOException;
    }

    private record Handed<T>(@NonNull CompletableFuture<T> work, long bytes, @NonNull Taker<T> taker) {
    }

    private final boolean inOrder;
    private final ArrayDeque<Handed<T>> handed = new ArrayDeque<>();
    private long bytes;

    private SeveralFiles(boolean inOrder) {
        this.inOrder = inOrder;
    }

    /** @return one whose results are taken as they come; those of files done before a failure are still taken */
    public static <T> @NonNull SeveralFiles<T> asTheyCome() {
        return new SeveralFiles<>(false);
    }

    /** @return one whose results are taken in the order handed out, none after a failure */
    public static <T> @NonNull SeveralFiles<T> inOrder() {
        return new SeveralFiles<>(true);
    }

    /**
     * Has a file worked on once there is room for it, after taking what is done.
     *
     * @param bytes how large the file is
     * @throws IOException the failure of a file handed out before, as its work or its taker threw it
     */
    public void hand(long bytes, @NonNull Callable<T> work, @NonNull Taker<T> taker) throws IOException {
        this.takeDone();
        while (!this.handed.isEmpty()
                && (this.handed.size() >= MOST_FILES || this.bytes + bytes > MOST_BYTES)) {
            this.awaitOne();
            this.takeDone();
        }
        this.handed.add(new Handed<>(THREADS.callAsync(work), bytes, taker));
        this.bytes += bytes;
    }

    /** Waits for every file handed out and takes its result; {@link #hand}'s failures. */
    public void finish() throws IOException {
        this.takeDone();
        while (!this.handed.isEmpty()) {
            this.awaitOne();
            this.takeDone();
        }
    }

    private void awaitOne() {
        CompletableFuture<?> next = this.inOrder ? this.handed.element().work() : CompletableFuture.anyOf(
            this.handed.stream().map(Handed::work).toArray(CompletableFuture[]::new));
        next.handle((done, failed) -> null).join();
    }

    private void takeDone() throws IOException {
        for (Handed<T> file : List.copyOf(this.handed)) {
            if (file.work().isDone()) {
                this.handed.remove(file);
                this.bytes -= file.bytes();
                file.taker().take(resultOf(file.work()));
            } else if (this.inOrder) {
                return;
            }
        }
    }

    /** @return what the work gave, waited for; its failure as it threw it */
    static <T> T resultOf(@NonNull CompletableFuture<T> work) throws IOException {
        try {
            return work.join();
        } catch (CompletionException failed) {
            switch (failed.getCause()) {
                case IOException told -> throw told;
                case RuntimeException told -> throw told;
                case Error told -> throw told;
                case null, default -> throw failed;
            }
        }
    }

    /** Waits for what is still worked on after a failure. */
    @Override
    public void close() {
        List<Handed<T>> left = new ArrayList<>(this.handed);
        this.handed.clear();
        for (Handed<T> file : left) {
            try {
                T result = resultOf(file.work());
                if (!this.inOrder) file.taker().take(result);
            } catch (IOException | RuntimeException | Error failed) {
                // The run failed already, and that failure is the one told.
                Blast.log("FILE SETS: a file worked on beside the one that failed is lost too -", failed.getMessage());
            }
        }
    }
}
