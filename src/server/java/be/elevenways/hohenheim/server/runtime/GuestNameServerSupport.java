package be.elevenways.hohenheim.server.runtime;

import be.elevenways.protoblast.common.time.Now;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

/**
 * Optional driver capability (the {@link GuestAddressSupport} shape): where a guest asks for names, read from inside
 * it, and that name server written there, running or stopped, never restarting it.
 */
public interface GuestNameServerSupport {

    /** How long one read of a guest may take when its caller holds no bound of its own. */
    Duration ONE_READ = Duration.ofSeconds(30);

    /**
     * Where a guest asks for names.
     *
     * @param asks the addresses it asks, in its order; empty when it names none or was not read
     */
    record NameServer(@NonNull GuestResolver resolver, @NonNull List<String> asks) {

        public NameServer {
            asks = List.copyOf(asks);
        }
    }

    /** The name server was written into the guest, and the read after it failed: the guest is set, its read unknown. */
    final class WrittenUnread extends IOException {

        public WrittenUnread(@NonNull Throwable cause) {
            super("The name server was written, but could not be read back: " + cause.getMessage(), cause);
        }
    }

    /** {@link #nameServer(String, Now.Deadline)} within {@link #ONE_READ}. */
    default @NonNull NameServer nameServer(@NonNull String handle) throws IOException {
        return nameServer(handle, Now.deadline(ONE_READ));
    }

    /**
     * Where a guest asks for names, every call to its daemon and its files ending by {@code within}.
     *
     * @return where the guest asks for names now, {@link GuestResolver#UNREAD} when its files cannot be read
     * @throws IOException when the daemon or the guest's files cannot be asked, or {@code within} passed first
     */
    @NonNull NameServer nameServer(@NonNull String handle, Now.@NonNull Deadline within) throws IOException;

    /**
     * Writes {@code address} as the guest's one name server through the resolver it runs, then reads it again; a
     * running guest's resolver takes it at once, the guest itself is never restarted.
     *
     * @return the read after the write; a resolver Hohenheim does not write is returned unchanged
     * @throws WrittenUnread when the write took and only the read after it failed
     * @throws IOException   when the guest's files cannot be written (nothing is left half written)
     */
    @NonNull NameServer setNameServer(@NonNull String handle, @NonNull String address) throws IOException;
}
