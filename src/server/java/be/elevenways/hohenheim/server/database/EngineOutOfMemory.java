package be.elevenways.hohenheim.server.database;

import be.elevenways.protoblast.common.async.AsyncFailures;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.Map;

/**
 * A load into a database stopped because its engine's container ran out of memory: the client was killed (exit 137)
 * and the container says the kernel killed for memory (OOMKilled).
 *
 * AIDEV-NOTE: typed so the restore's refusal names it as what it is and the memory limit to raise, never only as a
 * load that failed part way (the Kumulus rehearsal, 2026-12-06: "may hold a mix" for mongod OOM-killed at 512 MB).
 * Docker sets OOMKilled whether the engine or the client in it was killed, so the exit code and the flag together
 * are the proof; either alone is not.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class EngineOutOfMemory extends IOException {

    /** The exit code of a process killed by SIGKILL, which the kernel's OOM killer sends. */
    static final int KILLED_EXIT = 137;

    private final long capBytes;

    private EngineOutOfMemory(@NonNull String handle, int exitCode, long capBytes) {
        super("Database restore of '" + handle + "' failed (exit " + exitCode + "): its engine's container ran out"
            + " of memory at its limit and was killed (OOMKilled)");
        this.capBytes = capBytes;
    }

    /** @return the memory limit the container ran with, in bytes; 0 when it has none */
    public long capBytes() {
        return this.capBytes;
    }

    /**
     * @param inspected the container's inspection, read after the client exited
     * @return the failure an exit was, when it is the kernel's kill for memory; null for any other exit
     */
    public static @Nullable EngineOutOfMemory of(@NonNull String handle, int exitCode,
                                                 @Nullable Map<String, Object> inspected) {
        if (exitCode != KILLED_EXIT || inspected == null) {
            return null;
        }
        boolean killed = inspected.get("State") instanceof Map<?, ?> state
            && Boolean.TRUE.equals(state.get("OOMKilled"));
        if (!killed) {
            return null;
        }
        long cap = inspected.get("HostConfig") instanceof Map<?, ?> host
            && host.get("Memory") instanceof Number memory ? memory.longValue() : 0;
        return new EngineOutOfMemory(handle, exitCode, cap);
    }

    /** @return the kill for memory a failure is, or was caused by, null for any other failure */
    public static @Nullable EngineOutOfMemory in(@Nullable Throwable failure) {
        return failure == null ? null : AsyncFailures.first(failure, EngineOutOfMemory.class);
    }
}
