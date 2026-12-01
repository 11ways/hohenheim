package be.elevenways.hohenheim.server.devtunnel;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The in-memory registry of live dev-site leases, keyed by namespace site id
 * plus claimed name. Registration replaces an existing lease for the same name
 * (the newest dev server wins); the replaced connection is told and closed.
 */
public final class DevLeases {

    private static final Map<String, DevLease> LEASES = new ConcurrentHashMap<>();

    private DevLeases() {}

    private static String key(int siteId, String name) {
        return siteId + "|" + name;
    }

    public static @Nullable DevLease find(int siteId, String name) {
        return LEASES.get(key(siteId, name));
    }

    /**
     * Install a new lease, returning the lease it replaced (already removed
     * from the registry) or null. The caller notifies and closes the loser.
     */
    static @Nullable DevLease claim(DevLease lease) {
        return LEASES.put(key(lease.getSiteId(), lease.getName()), lease);
    }

    /**
     * {@link #claim} under a cap on the namespace's live names: a name already live is replaced as ever, a new one
     * only while fewer than {@code cap} names of the namespace are live. Atomic with the other capped claims, so two
     * registrations racing for the last free name never both win.
     *
     * @return the claim's outcome
     */
    static synchronized @NonNull Capped claimWithin(@NonNull DevLease lease, int cap) {
        if (!LEASES.containsKey(key(lease.getSiteId(), lease.getName()))
                && forSite(lease.getSiteId()).size() >= cap) {
            return new Capped(false, null);
        }
        return new Capped(true, claim(lease));
    }

    /** A capped claim: whether it was taken, and the lease it replaced. */
    record Capped(boolean taken, @Nullable DevLease replaced) {
    }

    /** Remove the lease, but only when this exact lease still owns the name. */
    static void release(DevLease lease) {
        LEASES.remove(key(lease.getSiteId(), lease.getName()), lease);
    }

    public static List<DevLease> forSite(int siteId) {
        List<DevLease> result = new ArrayList<>();
        for (DevLease lease : LEASES.values()) {
            if (lease.getSiteId() == siteId) {
                result.add(lease);
            }
        }
        result.sort(Comparator.comparing(DevLease::getName));
        return result;
    }

    /** @return the namespace sites under which a person's key registered a live lease */
    static Set<Integer> personalSites() {
        Set<Integer> sites = new LinkedHashSet<>();
        for (DevLease lease : LEASES.values()) {
            if (lease.getAccountId() != null) {
                sites.add(lease.getSiteId());
            }
        }
        return sites;
    }

    public static int count() {
        return LEASES.size();
    }
}
