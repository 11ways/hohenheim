package be.elevenways.hohenheim.server.outside;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One thing a round asks: an own address of an enabled site or a watched thing, with what counts as its answer.
 *
 * @param key             its key among every server's targets: its open outage key and its asks source
 * @param kind            its CheckKinds token
 * @param name            what a person calls it: its app's name, the thing's name, else its address
 * @param address         a web address (an URL) for a web ask, a host for the others; null for a report
 * @param headerValue     the one header's value, held only by the server that owns the thing; never sent
 * @param owner           the name of the server that serves it or holds it
 * @param ownerAddresses  that server's declared public addresses, to tell "points elsewhere"; empty when unknown
 * @param siteId          the site an own address belongs to, on its own server; null for a watched thing
 * @param thingId         the watched thing; null for an own address
 * @param reportedAt      when a report-in thing last reported, read by the server that holds it; null elsewhere
 * @param askedFrom       the one server that asks it, by name; null for every server that can
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record CheckTarget(@NonNull String key, @NonNull String kind, @NonNull String name, @Nullable String address,
                          @Nullable Integer port, @Nullable Integer expectedStatus, @Nullable String word,
                          @Nullable String method, @Nullable String headerName, @Nullable String headerValue,
                          @Nullable String expectedAddress, @Nullable Integer rhythmMinutes,
                          @Nullable Integer slowMillis, @NonNull String owner, @NonNull List<String> ownerAddresses,
                          @Nullable Integer siteId, @Nullable UUID thingId, @Nullable Instant reportedAt,
                          @Nullable String askedFrom) {

    /** The prefix of an own address's key. */
    private static final String ADDRESS = "address:";

    public CheckTarget {
        ownerAddresses = List.copyOf(ownerAddresses);
    }

    /** A target every server that can asks. */
    public CheckTarget(@NonNull String key, @NonNull String kind, @NonNull String name, @Nullable String address,
                       @Nullable Integer port, @Nullable Integer expectedStatus, @Nullable String word,
                       @Nullable String method, @Nullable String headerName, @Nullable String headerValue,
                       @Nullable String expectedAddress, @Nullable Integer rhythmMinutes,
                       @Nullable Integer slowMillis, @NonNull String owner, @NonNull List<String> ownerAddresses,
                       @Nullable Integer siteId, @Nullable UUID thingId, @Nullable Instant reportedAt) {
        this(key, kind, name, address, port, expectedStatus, word, method, headerName, headerValue, expectedAddress,
            rhythmMinutes, slowMillis, owner, ownerAddresses, siteId, thingId, reportedAt, null);
    }

    /** @return whether the asker of this name asks it: every one where none is named */
    public boolean askedBy(@NonNull String asker) {
        return this.askedFrom == null || this.askedFrom.equals(asker);
    }

    /** @return the key of an own address ("films.example.be" and its path) */
    public static @NonNull String addressKey(@NonNull String address) {
        return ADDRESS + address;
    }

    /**
     * @return whether it is an own address of a site of the cluster, whose ask proves itself to the proxy that serves
     *         it (AskProofs); never a watched thing, which may be anyone's
     */
    public boolean clusterAddress() {
        return this.key.startsWith(ADDRESS);
    }

    /** @return the key of a watched thing */
    public static @NonNull String thingKey(@NonNull UUID thing) {
        return "thing:" + thing;
    }

    /** @return the key of a stream site's public TCP port: a port is its server's, so the key names the server */
    public static @NonNull String portKey(@NonNull String server, int port) {
        return "port:" + server + ":" + port;
    }

    /**
     * @return the address it is told by in words: the host and path of a web address (no lone "/" after the host),
     *         the host and port of a port, the host of the others, the server's first declared address and the port
     *         of a stream site's port
     */
    public @NonNull String shownAddress() {
        if (this.address == null) {
            return this.port != null && !this.ownerAddresses.isEmpty()
                ? PortCheck.bracketed(this.ownerAddresses.getFirst()) + ":" + this.port : this.name;
        }
        int scheme = this.address.indexOf("://");
        if (scheme < 0 && this.port != null) {
            return PortCheck.bracketed(this.address) + ":" + this.port;
        }
        String shown = scheme < 0 ? this.address : this.address.substring(scheme + 3);
        return shown.indexOf('/') == shown.length() - 1 ? shown.substring(0, shown.length() - 1) : shown;
    }

    /**
     * @return whether a person gave it a name of its own (an app's, a site's, a thing's name), so words about it say
     *         that name alone; false while it is called by its address or its kind
     */
    public boolean named() {
        return !this.name.equals(this.address) && !this.name.equals(this.kind);
    }

    /** @return whether only the server that holds it asks it: what it needs is there alone (a secret, a network) */
    public boolean askedByOwnerOnly() {
        CheckKind checkKind = CheckKinds.get(this.kind);
        return this.headerName != null || checkKind == null || checkKind.askedByOwnerOnly();
    }
}
