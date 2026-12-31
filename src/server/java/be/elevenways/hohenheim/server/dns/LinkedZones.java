package be.elevenways.hohenheim.server.dns;

import be.elevenways.hohenheim.server.tls.DnsTxtRecord;
import be.elevenways.protoblast.common.platform.PlatformSeam;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The zones the servers this one is linked with answer as their primary, where the internal publisher writes a
 * challenge record of a name no zone of this server holds: over the cluster link, the cluster's LinkedChallenges
 * installs it; a server linked with nothing answers none.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface LinkedZones {

    /** Every server linked with this one was asked and none answers a zone holding the name as its primary. */
    String REFUSAL_NOT_HOSTED = "zone_not_hosted_linked";

    /** A linked server refused the asking server: it does not know this server's link (any more). */
    String REFUSAL_REFUSED = "zone_linked_refused";

    /** A linked server lets this one only look, so it takes no challenge record and does not say what it holds. */
    String REFUSAL_ONLY_LOOKS = "zone_linked_only_looks";

    /** A linked server could not be asked or gave no answer, so whether its zones hold the name is unknown. */
    String REFUSAL_SILENT = "zone_linked_silent";

    /** The seam; its default is a server linked with nothing. */
    PlatformSeam<LinkedZones> SEAM = PlatformSeam.withDefault(LinkedZones.class, new LinkedZones() {
        @Override
        public @Nullable Reach reach(@NonNull String fqdn) {
            return null;
        }

        @Override
        public boolean publish(@NonNull Held held, @NonNull DnsTxtRecord record) {
            throw new IllegalStateException("This server is linked with no other server");
        }

        @Override
        public void cleanup(@NonNull Held held, @NonNull DnsTxtRecord record) {
            throw new IllegalStateException("This server is linked with no other server");
        }
    });

    /** What the linked servers answered for a name. */
    sealed interface Reach permits Held, Missed {
    }

    /**
     * A linked server answers a zone holding the name as its primary.
     *
     * @param server the linked server's id
     * @param name   its name, as the link names it
     */
    record Held(@NonNull String server, @NonNull String name) implements Reach {
    }

    /**
     * No linked server takes the name.
     *
     * @param key     one of this interface's REFUSAL keys, the words' key
     * @param servers the servers the key is about, named and joined
     */
    record Missed(@NonNull String key, @NonNull String servers) implements Reach {
    }

    /**
     * Asks the linked servers, in their order, which answers a zone holding the name as its primary.
     *
     * @return the first that does, why none does, or null when this server is linked with no other
     */
    @Nullable Reach reach(@NonNull String fqdn);

    /**
     * Has the holding server write the challenge record and answer once its own name server serves it, its zone's
     * secondaries waited for as a local challenge waits for them.
     *
     * @return whether the holding server serves the value now
     * @throws Exception naming the server, when it refused or gave no answer
     */
    boolean publish(@NonNull Held held, @NonNull DnsTxtRecord record) throws Exception;

    /**
     * Has the holding server remove exactly this challenge value again.
     *
     * @throws Exception naming the server, when it refused or gave no answer
     */
    void cleanup(@NonNull Held held, @NonNull DnsTxtRecord record) throws Exception;
}
