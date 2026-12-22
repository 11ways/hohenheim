package be.elevenways.hohenheim.server.security;

import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.time.Now;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The addresses behind a changing list of hostnames, resolved (A + AAAA) in the BACKGROUND only: the request and ban
 * paths read the last answer and never touch DNS. A failed resolution keeps the last successfully resolved addresses
 * (fail-safe for a dynamic address), and a resolved v6 address stands for its whole /64, as a ban of it would.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
abstract class ResolvedHostnames {

    private static final Resolver DEFAULT_RESOLVER = hostname -> {
        List<String> addresses = new ArrayList<>();
        for (InetAddress address : InetAddress.getAllByName(hostname)) {
            addresses.add(address.getHostAddress());
        }
        return addresses;
    };

    /** How long resolved addresses count as today's: the security sweep's hour. */
    static final Duration RESOLVED_FOR = Duration.ofHours(1);

    /** DNS seam so tests never hit real DNS. */
    interface Resolver {
        /** @throws Exception when resolution fails (previous addresses stay protected) */
        @NonNull List<String> resolve(@NonNull String hostname) throws Exception;
    }

    private volatile Resolver resolver = DEFAULT_RESOLVER;

    // Last successfully resolved protection keys (v4 address or v6 /64) per hostname.
    private final ConcurrentHashMap<String, Set<String>> keysByHost = new ConcurrentHashMap<>();
    // Flat snapshot the request and ban paths read; swapped atomically after a refresh.
    private volatile Set<String> resolvedKeys = Set.of();

    // When this process last resolved them: before that, an empty snapshot is not known to be empty.
    private volatile @Nullable Instant refreshedAt;

    /**
     * The hostnames to keep resolved, read from their own home.
     *
     * @throws RuntimeException when they cannot be read, which leaves every resolved address as it was
     */
    abstract @NonNull Set<String> hostnames();

    /** What these hostnames are, for the log line of one that does not resolve. */
    abstract @NonNull String kind();

    /** The keys (v4 address or v6 {@code <network>/64}) as last resolved; never resolves anything itself. */
    final @NonNull Set<String> resolved() {
        return this.resolvedKeys;
    }

    /**
     * The resolved protection keys (v4 address or v6 {@code <network>/64}) of every hostname, resolving first where
     * this process did not within {@link #RESOLVED_FOR} (no sweep runs without the firewall role): never from a
     * request or ban path, only from background work.
     */
    public final @NonNull Set<String> keys() {
        Instant at = this.refreshedAt;
        if (at == null || !Now.instant().isBefore(at.plus(RESOLVED_FOR))) {
            this.refresh();
        }
        return this.resolvedKeys;
    }

    /** Resolves again only when the hostnames are no longer the resolved ones. */
    final synchronized void refreshIfChanged() {
        if (!this.keysByHost.keySet().equals(this.hostnames())) {
            this.refresh();
        }
    }

    /**
     * Re-resolve every hostname; called by the SecuritySweep task (boot + hourly) and when the
     * list changes, NEVER from a request/ban path.
     */
    public final synchronized void refresh() {
        Set<String> hostnames = this.hostnames();

        // A hostname taken off the list loses its protection.
        this.keysByHost.keySet().retainAll(hostnames);

        for (String hostname : hostnames) {
            try {
                Set<String> keys = new HashSet<>();
                List<String> addresses = IpLiterals.isLiteral(hostname) ? List.of(hostname)
                    : this.resolver.resolve(hostname);
                for (String address : addresses) {
                    String key = IpLiterals.subnetKey(address);
                    if (key != null) {
                        keys.add(key);
                    }
                }
                if (keys.isEmpty()) {
                    throw new IllegalStateException("resolved to no usable addresses");
                }
                this.keysByHost.put(hostname, Set.copyOf(keys));
            } catch (Exception e) {
                // Fail-safe: the previously resolved addresses stay protected.
                Blast.log("SECURITY:", this.kind(), "hostname", hostname,
                    "did not resolve -", e.getMessage(),
                    this.keysByHost.containsKey(hostname)
                        ? "(keeping the previously resolved addresses)"
                        : "(no previous resolution, entry currently protects nothing)");
            }
        }

        Set<String> snapshot = new HashSet<>();
        for (Map.Entry<String, Set<String>> entry : this.keysByHost.entrySet()) {
            snapshot.addAll(entry.getValue());
        }
        this.resolvedKeys = Set.copyOf(snapshot);
        this.refreshedAt = Now.instant();
    }

    /** Test seam: replace the DNS resolver (null restores the real one). */
    final void setResolver(@Nullable Resolver replacement) {
        this.resolver = Objects.requireNonNullElse(replacement, DEFAULT_RESOLVER);
    }

    /** Test seam: forget every resolved address. */
    final void resetForTests() {
        this.keysByHost.clear();
        this.resolvedKeys = Set.of();
        this.refreshedAt = null;
    }
}
