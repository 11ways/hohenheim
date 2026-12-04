package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.protoblast.common.async.AsyncFailures;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;

/**
 * Nothing inside a guest can be reached right now: it is stopped, it declares no agent, or its agent does not answer.
 *
 * AIDEV-NOTE: THE one wording of that refusal for every lane that works inside a guest (a command, a shell, its files),
 * so an operator and an assistant read the same reason whichever they used. The message stays the technical English
 * the log and the tests key on; {@link #words} is what a reader gets.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class GuestUnreachable extends IOException {

    /** What Incus answers for a virtual machine whose agent does not answer, on the sftp switch and on an exec. */
    private static final String AGENT_SILENT_WORDS = "VM agent isn't currently running";

    /** What Incus answers for a stopped guest, on the sftp switch and on an exec. */
    private static final String NOT_RUNNING_WORDS = "Instance is not running";

    /** Why the guest cannot be reached; each names its words. */
    public enum Reason {

        /** The guest is stopped. */
        NOT_RUNNING("guest_not_running"),

        /** The guest declares no agent ({@code guest_agent=false}), so no lane reaches inside it at all. */
        NO_AGENT("guest_agent_absent"),

        /** The virtual machine runs, but its agent does not answer (still starting, or not installed). */
        AGENT_SILENT("guest_agent_silent");

        private final @NonNull String key;

        Reason(@NonNull String key) {
            this.key = key;
        }
    }

    private final @NonNull Reason reason;

    public GuestUnreachable(@NonNull Reason reason, @NonNull String message, @Nullable Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public @NonNull Reason reason() {
        return this.reason;
    }

    /** One call to the daemon about a guest. */
    @FunctionalInterface
    public interface DaemonCall<T> {
        T call() throws IOException;
    }

    /**
     * Runs one call to the daemon about the guest {@code handle}: THE place a daemon's refusal of a lane into a guest
     * is read as this refusal.
     *
     * @throws IOException the call's own failure; a daemon refusal whose words name a guest out of reach as this
     */
    public static <T> T asking(@NonNull String handle, @NonNull DaemonCall<T> call) throws IOException {
        try {
            return call.call();
        } catch (IncusClient.ApiException refused) {
            GuestUnreachable named = named(handle, String.valueOf(refused.getMessage()), refused);
            throw named == null ? refused : named;
        }
    }

    /**
     * The refusal the daemon's {@code words} name, matched on exactly what Incus says for these states.
     *
     * AIDEV-NOTE: Incus 7.3 says {@code VM agent isn't currently running} for a virtual machine whose agent does not
     * answer and {@code Instance is not running} for a stopped guest, both on the sftp switch and on an exec's
     * operation (observed on Daystrom 2026-12-04, IncusGuestAccessLiveTest steps 1 and 2). Any other words, an exec
     * or files error that merely mentions an agent included, stay the plain failure they are.
     *
     * @return the refusal, null when the words name none of these states
     */
    static @Nullable GuestUnreachable named(@NonNull String handle, @NonNull String words, @Nullable Throwable cause) {
        if (words.contains(AGENT_SILENT_WORDS)) {
            return new GuestUnreachable(Reason.AGENT_SILENT, "The agent inside '" + handle + "' does not answer: "
                + words, cause);
        }
        if (words.contains(NOT_RUNNING_WORDS)) {
            return new GuestUnreachable(Reason.NOT_RUNNING, "Instance '" + handle + "' is not running: " + words,
                cause);
        }
        return null;
    }

    /** @return the refusal in the reader's words, a sentence of its own on the app it was asked of */
    public @NonNull Microcopy words() {
        return HohenheimMicrocopy.VIOLATIONS.of(this.reason.key);
    }

    /**
     * THE reading of a failure for a person, in every lane into a guest (a command, a shell, its files).
     *
     * @return the refusal in its own words when the failure is or was caused by one, null for any other failure
     */
    public static @Nullable Violations refusalOf(@Nullable Throwable failure) {
        GuestUnreachable refusal = failure == null ? null : AsyncFailures.first(failure, GuestUnreachable.class);
        return refusal == null ? null : Violations.ofForm(refusal.words());
    }
}
