package be.elevenways.hohenheim.ports;

import be.elevenways.zenit.common.orm.model.DoomedRows;
import be.elevenways.hohenheim.model.PortAllocationModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.platform.PlatformSeam;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.util.BlastCollection;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.zenit.common.orm.OrmConstants;
import be.elevenways.zenit.common.orm.datasource.DuplicateKeyException;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.RemoveFromDatasource;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * THE single port authority: every persisted host-port claim goes through here, one row
 * per (server, bind address, port, protocol) in {@code port_allocations}, refused by the
 * UNIQUE claim-key index when contested (the RouteClaims shape: catch the
 * {@link DuplicateKeyException} and rethrow a NAMED conflict that can say who holds it).
 *
 * AIDEV-NOTE: concurrency posture. The unique index covers only the EXACT claim key, so
 * it cannot see a whole-host bind racing an address-specific bind of the same port (two
 * different keys, one impossible pair of kernel binds). Every write therefore runs its
 * overlap check and its write inside core's fenced subject ({@link #EXCLUSION}, a Commands
 * fence on the host's own row): the fence pin is a guarded UPDATE of that row in the
 * claim's transaction, so a rival claim of the same host waits on it through the actual
 * commit, a joined outer transaction's included, and a holder that lost its lease cannot
 * commit after its successor. A lease alone could not do this: it expires while its
 * holder stalls, and a joined claim used to release it before the outer commit. The
 * unique index stays the storage-level backstop. The OS probe
 * ({@code PortProbe}) stays a SEPARATE, later check: kernel-ephemeral consumers
 * (testcontainers, orphans) will never have ledger rows, so the ledger can never replace
 * the probe.
 */
public final class PortLedger {

    /** RouteClaims' separator convention: no part of a claim tuple can contain a newline. */
    private static final String SEPARATOR = "\n";

    private PortLedger() {
    }

    /**
     * A claim the ledger refused, naming the current holder -- the driver exception
     * names only the column, and a refusal that cannot say who owns the port is not a
     * refusal an operator can act on.
     */
    public static final class PortConflict extends RuntimeException {

        private final @NonNull String claimKey;
        private final @NonNull String holder;
        private final @Nullable Row holderClaim;

        PortConflict(@NonNull String claimKey, @Nullable Row holderClaim, @NonNull String holder,
                     @Nullable Throwable cause) {
            super("Port " + claimKey.replace(SEPARATOR, " | ") + " is already claimed by " + holder,
                cause);
            this.claimKey = claimKey;
            this.holder = holder;
            this.holderClaim = holderClaim;
        }

        public @NonNull String getClaimKey() {
            return this.claimKey;
        }

        /**
         * Human description of the owning record: a privileged diagnostic (logs, the operator), never shown to a
         * caller who may not read that owner; the presentation boundary decides from {@link #getHolderClaim}.
         */
        public @NonNull String getHolder() {
            return this.holder;
        }

        /** @return the ledger row that holds the port, null when no row could be named (a busy claim) */
        public @Nullable Row getHolderClaim() {
            return this.holderClaim;
        }
    }

    /**
     * One claim's check-and-write; it blocks (it reads and writes rows).
     *
     * AIDEV-NOTE: a standalone SAM on purpose, never a java.util.function type: on the browser it suspends, and a
     * suspending JDK callback lets every call through that JDK interface in the bundle suspend (protoblast's
     * SyncFamilyVerifierPlugin fails such a bundle).
     */
    @FunctionalInterface
    public interface ClaimWrite {
        void write();
    }

    /** Runs one claim's check-and-write exclusively among every claim of the same host. */
    public interface ClaimExclusion {

        /**
         * @throws DomainRefusal {@code IN_PROGRESS} when a rival claim of the host holds it past the wait
         */
        void exclusively(int serverId, @NonNull ClaimWrite body);
    }

    /** The host-wide claim exclusion: core Commands' fenced subject, installed by the server (PortClaimFence). */
    public static final PlatformSeam<ClaimExclusion> EXCLUSION = PlatformSeam.required(ClaimExclusion.class);

    /**
     * The canonical per-host claim string, VERBATIM the spelling
     * StackParts' service port check established: trims both sides, folds a blank bind
     * address and {@code 0.0.0.0} into one whole-host bind, defaults {@code tcp}.
     */
    public static @NonNull String portClaim(@Nullable Object hostIp, int port,
                                            @Nullable Object protocol) {
        return portClaim(hostIp, port, port, protocol);
    }

    /** {@link #portClaim(Object, int, Object)} of a run of ports: {@code first-last} in the port's place. */
    private static @NonNull String portClaim(@Nullable Object hostIp, int first, int last,
                                             @Nullable Object protocol) {
        String address = trimmed(hostIp);
        if (address.equals("0.0.0.0")) {
            address = "";
        }
        // BlastString, never toLowerCase: this class is COMMON, and java.util.Locale is
        // banned there (its clinit would be anchored into the TeaVM bundle).
        String proto = BlastString.lower(trimmed(protocol));
        if (proto.isEmpty()) {
            proto = "tcp";
        }
        return address + "|" + (last == first ? String.valueOf(first) : first + "-" + last) + "|" + proto;
    }

    /** THE claim key: the canonical host key plus the canonical per-host claim. */
    public static @NonNull String claimKeyOf(int serverId, @Nullable Object hostIp, int port,
                                             @Nullable Object protocol) {
        return claimKeyOf(serverId, hostIp, port, port, protocol);
    }

    /** THE claim key of a run of ports, {@code first} to {@code last}; one port when they are equal. */
    public static @NonNull String claimKeyOf(int serverId, @Nullable Object hostIp, int first, int last,
                                             @Nullable Object protocol) {
        return serverId + SEPARATOR + portClaim(hostIp, first, last, protocol);
    }

    /** @return the last port a claim row holds: its run's last, else its one port */
    public static int lastPortOf(@NonNull Row claim) {
        Integer last = claim.get(PortAllocationModel.LAST_PORT);
        Integer port = claim.get(PortAllocationModel.PORT);
        return last != null ? last : port == null ? 0 : port;
    }

    /** @return the ports a claim row holds as text: its one port, or its run's {@code first-last} */
    public static @NonNull String portsText(@NonNull Row claim) {
        Integer port = claim.get(PortAllocationModel.PORT);
        int last = lastPortOf(claim);
        return port == null || last == port ? String.valueOf(port) : port + "-" + last;
    }

    /** The ledger row currently holding a claim key, or null when the port is unclaimed. */
    public static @Nullable Row holderOf(@NonNull String claimKey) {
        return Models.get(PortAllocationModel.class).findFirst(PortAllocationModel.CLAIM_KEY, claimKey);
    }

    /**
     * The row that would make this claim impossible AT THE KERNEL, not merely the row
     * with the same key: a whole-host bind and a specific-address bind of the same
     * (server, port, protocol) exclude each other, and only the unique index on the
     * exact key can see the first kind of clash.
     *
     * AIDEV-NOTE: this pre-write overlap read is REQUIRED, not a convenience. Until C4
     * every claim was whole-host (stacks declare {@code 0.0.0.0}), so key equality and
     * kernel exclusivity coincided; the two Docker cases publish on {@code 127.0.0.1},
     * so without this a docker site's 127.0.0.1:8080 and a stack's 0.0.0.0:8080 are two
     * happily co-existing rows for one impossible pair of binds -- a conflict check that
     * cannot catch the conflict it exists for. Two DIFFERENT specific addresses do not
     * exclude each other and are deliberately allowed. The unique index stays the
     * storage-level backstop for the exact-key race.
     *
     * AIDEV-NOTE: an ADVISORY read for callers choosing a port. It answers with the first
     * overlapping row whoever owns it, so a caller that must tell its own row from a rival
     * asks {@link #rivalHolder}; the claim itself re-checks inside its exclusion.
     */
    public static @Nullable Row conflictingHolder(int serverId, @Nullable Object hostIp, int port,
                                                  @Nullable Object protocol) {
        List<Row> overlapping = overlappingClaims(serverId, hostIp, port, port, protocol);
        return overlapping.isEmpty() ? null : overlapping.get(0);
    }

    /**
     * The first overlapping row NOT owned by this (model, record) tuple: the holder that
     * makes the owner's claim impossible, found even when one of the owner's own rows
     * overlaps too (a first-row read would answer with the owner and let the rival pass).
     *
     * @param ownerModel null means an ownerless claim, for which every overlap is a rival
     */
    public static @Nullable Row rivalHolder(int serverId, @Nullable Object hostIp, int port,
                                            @Nullable Object protocol,
                                            @Nullable Identifier ownerModel,
                                            @Nullable Integer ownerId) {
        return rivalHolder(serverId, hostIp, port, port, protocol, ownerModel, ownerId);
    }

    /** {@link #rivalHolder(int, Object, int, Object, Identifier, Integer)} of a run of ports. */
    public static @Nullable Row rivalHolder(int serverId, @Nullable Object hostIp, int first, int last,
                                            @Nullable Object protocol,
                                            @Nullable Identifier ownerModel,
                                            @Nullable Integer ownerId) {
        for (Row claim : overlappingClaims(serverId, hostIp, first, last, protocol)) {
            if (ownerModel == null || !isOwnedBy(claim, ownerModel, ownerId)) {
                return claim;
            }
        }
        return null;
    }

    /**
     * EVERY row whose bind excludes this claim at the kernel, oldest first: a row of one port inside the run, and a
     * run reaching into it.
     *
     * AIDEV-NOTE: two reads, never one OR: a one-port row is found by its own port in the run, a run row by its two
     * ends; runs are few, so the second read stays small on a host of many claims.
     */
    private static @NonNull List<Row> overlappingClaims(int serverId, @Nullable Object hostIp,
                                                        int first, int last, @Nullable Object protocol) {
        String key = claimKeyOf(serverId, hostIp, first, last, protocol);
        String address = canonicalAddressOf(key);
        String proto = canonicalProtocolOf(key);
        Model ledger = Models.get(PortAllocationModel.class);
        List<Row> candidates = new ArrayList<>(ledger.find()
            .where(PortAllocationModel.HOST_ID.eq(serverId))
            .and(PortAllocationModel.PROTOCOL.eq(proto))
            .and(PortAllocationModel.LAST_PORT.isNull())
            .and(first == last ? PortAllocationModel.PORT.eq(first) : PortAllocationModel.PORT.between(first, last))
            .all());
        candidates.addAll(ledger.find()
            .where(PortAllocationModel.HOST_ID.eq(serverId))
            .and(PortAllocationModel.PROTOCOL.eq(proto))
            .and(PortAllocationModel.LAST_PORT.isNotNull())
            .and(PortAllocationModel.PORT.lte(last))
            .and(PortAllocationModel.LAST_PORT.gte(first))
            .all());
        candidates.sort((one, other) -> Integer.compare(one.get(PortAllocationModel.ID),
            other.get(PortAllocationModel.ID)));
        List<Row> overlapping = new ArrayList<>();
        for (Row claim : candidates) {
            // A row production wrote with a null host_ip is the whole-host bind: the
            // canonical spelling of "every address" has always been the empty string.
            Object stored = claim.get(PortAllocationModel.HOST_IP);
            String held = stored == null ? "" : String.valueOf(stored);
            if (address.isEmpty() || held.isEmpty() || held.equals(address)) {
                overlapping.add(claim);
            }
        }
        return overlapping;
    }

    /** Whether a ledger row is owned by this (model, record) tuple. */
    public static boolean isOwnedBy(@NonNull Row claim, @NonNull Identifier ownerModel,
                                    @Nullable Integer ownerId) {
        return ownerId != null
            && ownerModel.toString().equals(claim.get(PortAllocationModel.OWNER_MODEL))
            && ownerId.equals(claim.get(PortAllocationModel.OWNER_ID));
    }

    /**
     * Human description of a claim row's owner, resolved through the owning model's
     * display title so the refusal names something an operator recognizes.
     */
    public static @NonNull String describeHolder(@NonNull Row claim) {
        String ownerModel = claim.get(PortAllocationModel.OWNER_MODEL);
        Integer ownerId = claim.get(PortAllocationModel.OWNER_ID);
        if (ownerModel == null || ownerId == null) {
            String note = claim.get(PortAllocationModel.NOTE);
            return note != null && !note.isBlank() ? note : "an unrecorded owner";
        }
        Identifier modelId = Identifier.tryParse(ownerModel);
        Model model = modelId != null ? Models.get(modelId) : null;
        if (model == null) {
            return ownerModel + " #" + ownerId;
        }
        // A trashed owner (a destroyed instance still releasing) is named like a live one.
        Row owner = StoredRows.byId(model, ownerId);
        if (owner == null) {
            return model.getModelName() + " #" + ownerId;
        }
        return model.getModelName() + " '" + model.getDisplayTitle(owner) + "'";
    }

    /**
     * Claim one port exclusively (state {@code held}).
     *
     * AIDEV-NOTE: a {@code releasing} row blocks a rival claim exactly like a held one --
     * a port that might still be bound is not available. Only the OWNER re-claiming a
     * tuple it already holds (typically one of its own releasing rows, e.g. a restored
     * site landing on the same ephemeral port) updates its old row in place instead of
     * conflicting: one owner cannot contest itself over one kernel resource.
     *
     * @throws PortConflict when another owner already holds (or is still releasing) the tuple
     */
    public static void claim(int serverId, @Nullable Object hostIp, int port,
                             @Nullable Object protocol, @Nullable Identifier ownerModel,
                             @Nullable Integer ownerId, @Nullable String note) {
        claimCore(serverId, hostIp, port, port, protocol, ownerModel, ownerId, note, null, null);
    }

    /**
     * The DECLARED pre-allocation strategy of the same claim primitive: identical
     * refusal semantics, but the row is stamped {@code preallocated} -- the owner's
     * stable reservation, written BEFORE the workload exists and released only by a
     * verified destroy (a stop keeps it: the kernel port is free, the NUMBER is not).
     *
     * @throws PortConflict when another owner already holds (or is still releasing) the tuple
     */
    public static void claimPreallocated(int serverId, @Nullable Object hostIp, int port,
                                         @Nullable Object protocol,
                                         @NonNull Identifier ownerModel, int ownerId,
                                         @Nullable String note) {
        claimCore(serverId, hostIp, port, port, protocol, ownerModel, ownerId, note,
            PortAllocationModel.MODE_PREALLOCATED, null);
    }

    /**
     * {@link #claimPreallocated} of a run of ports, {@code first} to {@code last}, as ONE row: refused when any port of
     * it is held by another owner, one port or a run alike.
     *
     * @throws PortConflict when another owner already holds (or is still releasing) a port of the run
     */
    public static void claimPreallocatedRun(int serverId, @Nullable Object hostIp, int first, int last,
                                            @Nullable Object protocol,
                                            @NonNull Identifier ownerModel, int ownerId,
                                            @Nullable String note) {
        claimCore(serverId, hostIp, first, last, protocol, ownerModel, ownerId, note,
            PortAllocationModel.MODE_PREALLOCATED, null);
    }

    /**
     * {@link #claimPreallocatedRun} for the published port of an owner's settings named {@code portName}, which the
     * claim records, so the owner's next deploy gives that port back this number ({@link PortAllocationModel#PORT_NAME}).
     *
     * @param last {@code first} for one port
     * @throws PortConflict when another owner already holds (or is still releasing) a port of it
     */
    public static void claimNamedPort(int serverId, @Nullable Object hostIp, int first, int last,
                                      @Nullable Object protocol, @NonNull Identifier ownerModel, int ownerId,
                                      @Nullable String portName) {
        claimCore(serverId, hostIp, first, last, protocol, ownerModel, ownerId, null,
            PortAllocationModel.MODE_PREALLOCATED, portName);
    }

    private static void claimCore(int serverId, @Nullable Object hostIp, int first, int last,
                                  @Nullable Object protocol, @Nullable Identifier ownerModel,
                                  @Nullable Integer ownerId, @Nullable String note,
                                  @Nullable String mode, @Nullable String portName) {
        String key = claimKeyOf(serverId, hostIp, first, last, protocol);
        claimExclusively(serverId, key, () -> writeClaim(serverId, hostIp, first, last, protocol,
            key, ownerModel, ownerId, note, mode, portName));
    }

    /**
     * The decide-then-write body of every claim, run exclusively among the host's claims.
     *
     * AIDEV-NOTE: the owner's own overlapping row is UPDATED IN PLACE, never deleted and
     * re-inserted: between a delete and an insert the tuple is momentarily unclaimed, and
     * an insert that then fails leaves the owner holding nothing for a port its workload is
     * bound to. The exact-key row is preferred; any further own row overlapping the same
     * kernel resource is superseded by this claim and removed.
     */
    private static void writeClaim(int serverId, @Nullable Object hostIp, int first, int last,
                                   @Nullable Object protocol, @NonNull String key,
                                   @Nullable Identifier ownerModel, @Nullable Integer ownerId,
                                   @Nullable String note, @Nullable String mode, @Nullable String portName) {
        Row rival = rivalHolder(serverId, hostIp, first, last, protocol, ownerModel, ownerId);
        if (rival != null) {
            throw new PortConflict(key, rival, describeHolder(rival), null);
        }
        // No rival: every overlapping row left is the owner's own.
        List<Row> own = overlappingClaims(serverId, hostIp, first, last, protocol);
        Model ledger = Models.get(PortAllocationModel.class);
        Row row = null;
        for (Row claim : own) {
            if (key.equals(claim.get(PortAllocationModel.CLAIM_KEY))) {
                row = claim;
                break;
            }
        }
        if (row == null && !own.isEmpty()) {
            row = own.get(0);
        }
        for (Row claim : own) {
            if (claim != row) {
                ledger.delete(claim.get(PortAllocationModel.ID));
            }
        }
        if (row == null) {
            row = ledger.createEmptyRow();
        }
        row.set(PortAllocationModel.HOST_ID, serverId);
        row.set(PortAllocationModel.HOST_IP, canonicalAddressOf(key));
        row.set(PortAllocationModel.PORT, first);
        row.set(PortAllocationModel.LAST_PORT, last == first ? null : last);
        row.set(PortAllocationModel.PROTOCOL, canonicalProtocolOf(key));
        row.set(PortAllocationModel.CLAIM_KEY, key);
        row.set(PortAllocationModel.OWNER_MODEL, ownerModel != null ? ownerModel.toString() : null);
        row.set(PortAllocationModel.OWNER_ID, ownerId);
        row.set(PortAllocationModel.NOTE, note);
        row.set(PortAllocationModel.STATUS, PortAllocationModel.STATUS_HELD);
        row.set(PortAllocationModel.ALLOCATION_MODE, mode);
        row.set(PortAllocationModel.PORT_NAME, portName);
        try {
            ledger.save(row);
        } catch (DuplicateKeyException conflict) {
            throw conflictFor(key, conflict);
        }
    }

    /**
     * Run one claim's check-and-write exclusively among every claim of the same host ({@link #EXCLUSION}).
     *
     * @throws PortConflict when a concurrent claim of the same host holds the exclusion past the wait
     */
    private static void claimExclusively(int serverId, @NonNull String key, @NonNull ClaimWrite body) {
        try {
            EXCLUSION.require().exclusively(serverId, body);
        } catch (DomainRefusal refused) {
            if (!refused.is(ZenitRefusalReason.IN_PROGRESS)) {
                throw refused;
            }
            throw new PortConflict(key, null, "a concurrent claim of the same host", refused);
        }
    }

    /**
     * The UNVERIFIED release: park every claim of one (model, record) owner in
     * {@code releasing}. This is what a teardown that swallowed (or never attempted)
     * its Docker calls may do -- the rows keep blocking rival claims until an observer
     * ({@link #releaseObserved}, the reconciler sweep, or the boot sweep) sees the port
     * actually free and deletes them.
     */
    public static void releaseOwner(@NonNull Identifier ownerModel, int ownerId) {
        // Pre-allocated claims are deliberately NOT parked by a failed operation: the
        // reservation of the NUMBER is the point of the mode, a retry re-uses it, and a
        // parked row would be reaped by the reconciler the moment the (stopped) port
        // probes free -- losing the stable number DNS points at.
        List<Row> parking = new ArrayList<>();
        for (Row claim : claimsOf(ownerModel, ownerId)) {
            if (!isPreallocated(claim)) {
                parking.add(claim);
            }
        }
        markReleasing(parking);
    }

    /**
     * The VERIFIED release: delete every OBSERVED (record-after) claim of one owner
     * because the caller OBSERVED the teardown succeed (the daemon confirmed container
     * removal, or answered 404). Never call this from a path that swallowed the
     * teardown's failure. Pre-allocated claims survive -- a stop frees the kernel port
     * but never the reservation; {@link #releaseOwnerFully} is the destroy-path release.
     */
    public static void releaseOwnerObserved(@NonNull Identifier ownerModel, int ownerId) {
        Model ledger = Models.get(PortAllocationModel.class);
        for (Row claim : claimsOf(ownerModel, ownerId)) {
            if (!isPreallocated(claim)) {
                ledger.delete(claim.get(PortAllocationModel.ID));
            }
        }
    }

    /**
     * The verified END-OF-LIFE release: delete every claim of one owner, pre-allocated
     * reservations included. Only a path that OBSERVED the owner's workload gone for
     * good (a verified destroy) may call this.
     */
    public static void releaseOwnerFully(@NonNull Identifier ownerModel, int ownerId) {
        Models.get(PortAllocationModel.class).find()
            .where(PortAllocationModel.OWNER_MODEL.eq(ownerModel.toString()))
            .and(PortAllocationModel.OWNER_ID.eq(ownerId))
            .delete();
    }

    /**
     * The verified release of one host: delete every claim of one owner on {@code serverId}, pre-allocated
     * reservations included. Only a path that OBSERVED the owner's workload gone from that host for good may call this
     * (a move that removed the source's copy, or rolled the destination's back).
     */
    public static void releaseOwnerOnHost(@NonNull Identifier ownerModel, int ownerId, int serverId) {
        Models.get(PortAllocationModel.class).find()
            .where(PortAllocationModel.OWNER_MODEL.eq(ownerModel.toString()))
            .and(PortAllocationModel.OWNER_ID.eq(ownerId))
            .and(PortAllocationModel.HOST_ID.eq(serverId))
            .delete();
    }

    /** Whether a claim row was written by the declared pre-allocation strategy. */
    public static boolean isPreallocated(@NonNull Row claim) {
        return PortAllocationModel.MODE_PREALLOCATED.equals(
            claim.get(PortAllocationModel.ALLOCATION_MODE));
    }

    /** Every pre-allocated claim of one owner, held or releasing. */
    public static @NonNull List<Row> preallocatedClaimsOf(@NonNull Identifier ownerModel,
                                                          int ownerId) {
        List<Row> result = new ArrayList<>();
        for (Row claim : claimsOf(ownerModel, ownerId)) {
            if (isPreallocated(claim)) {
                result.add(claim);
            }
        }
        return result;
    }

    /**
     * Park an owner's pre-allocated claims in {@code releasing}: the owner's declaration
     * no longer wants them (the publication changed shape), so the reservation ends the
     * observed way -- the reconciler deletes each row once it has seen the port free.
     */
    public static void parkPreallocatedClaims(@NonNull Identifier ownerModel, int ownerId) {
        markReleasing(preallocatedClaimsOf(ownerModel, ownerId));
    }

    /** Park one claim row in {@code releasing} (the selective form of the owner parks). */
    public static void parkClaim(@NonNull Row claim) {
        markReleasing(List.of(claim));
    }

    /** Delete one claim row after its port was observed free (the reconciler's authority). */
    public static void releaseObserved(@NonNull Row claim) {
        Models.get(PortAllocationModel.class).delete(claim.get(PortAllocationModel.ID));
    }

    /**
     * Settles one owner's claims on one host to the host ports its running workload publishes there, as its daemon
     * just reported them, each by {@link #settleObserved}.
     *
     * AIDEV-NOTE: what an in-place port update leaves, refused or not: the declaration's new ports were claimed and
     * its dropped ones parked before the daemon was asked, so a parked claim stayed releasing for good and a claim of
     * a port the daemon refused stayed held. Only a caller that read the workload RUNNING, and read what it publishes,
     * may call this: a stopped one publishes nothing, and settling from that would drop the claims a start needs; an
     * unread publication is no observation at all.
     *
     * @param published each published host port as {@link #publishedPort} spells it
     * @return how many claims changed
     */
    public static int settleToPublished(@NonNull Identifier ownerModel, int ownerId, int serverId,
                                        @NonNull Set<String> published) {
        int settled = 0;
        for (Row claim : claimsOf(ownerModel, ownerId)) {
            if (Integer.valueOf(serverId).equals(claim.get(PortAllocationModel.HOST_ID))
                    && settleObserved(claim, published)) {
                settled++;
            }
        }
        return settled;
    }

    /**
     * THE settle rule of one claim against the host ports its owner's workload was observed publishing: a claim with
     * a port published is held (a park is undone), one with none is released as observed.
     *
     * @param published each published host port as {@link #publishedPort} spells it; none for a workload observed
     *                  stopped or gone
     * @return whether the claim changed
     */
    public static boolean settleObserved(@NonNull Row claim, @NonNull Set<String> published) {
        Integer first = claim.get(PortAllocationModel.PORT);
        if (first == null) {
            return false;
        }
        boolean any = false;
        for (int port = first; port <= lastPortOf(claim) && !any; port++) {
            any = published.contains(publishedPort(port, claim.get(PortAllocationModel.PROTOCOL)));
        }
        if (!any) {
            releaseObserved(claim);
            return true;
        }
        if (isReleasing(claim)) {
            claim.set(PortAllocationModel.STATUS, PortAllocationModel.STATUS_HELD);
            Models.get(PortAllocationModel.class).save(claim);
            return true;
        }
        return false;
    }

    /** @return one published host port as {@link #settleObserved} matches it: its number and protocol */
    public static @NonNull String publishedPort(int port, @Nullable Object protocol) {
        return portClaim(null, port, port, protocol);
    }

    /** Whether a claim row is parked in {@code releasing}. */
    public static boolean isReleasing(@NonNull Row claim) {
        return PortAllocationModel.STATUS_RELEASING.equals(claim.get(PortAllocationModel.STATUS));
    }

    /** Every {@code releasing} claim on one host. */
    public static @NonNull List<Row> releasingClaimsOf(int serverId) {
        return Models.get(PortAllocationModel.class).find()
            .where(PortAllocationModel.HOST_ID.eq(serverId))
            .and(PortAllocationModel.STATUS.eq(PortAllocationModel.STATUS_RELEASING))
            .all();
    }

    // Idempotent park: an already-releasing row is NOT re-saved, so its updated_at keeps
    // marking when releasing STARTED -- a crash-looping teardown retrying every start must
    // not reset the stuck-age clock the attention item runs on.
    private static void markReleasing(@NonNull List<Row> claims) {
        Model ledger = Models.get(PortAllocationModel.class);
        for (Row claim : claims) {
            if (!isReleasing(claim)) {
                claim.set(PortAllocationModel.STATUS, PortAllocationModel.STATUS_RELEASING);
                ledger.save(claim);
            }
        }
    }

    /** Every claim held by one (model, record) owner. */
    public static @NonNull List<Row> claimsOf(@NonNull Identifier ownerModel, int ownerId) {
        return claimsOfAll(ownerModel, List.of(ownerId)).getOrDefault(ownerId, List.of());
    }

    /** @return every claim held by each of these owners of one model, by owner, in one read per key chunk */
    public static @NonNull Map<Integer, List<Row>> claimsOfAll(@NonNull Identifier ownerModel,
                                                              @NonNull Collection<Integer> ownerIds) {
        Map<Integer, List<Row>> claims = new LinkedHashMap<>();
        for (List<Integer> chunk : BlastCollection.batches(new ArrayList<>(new LinkedHashSet<>(ownerIds)),
                OrmConstants.KEY_CHUNK)) {
            for (Row claim : Models.get(PortAllocationModel.class).find()
                    .where(PortAllocationModel.OWNER_MODEL.eq(ownerModel.toString()))
                    .and(PortAllocationModel.OWNER_ID.in(chunk))
                    .all()) {
                claims.computeIfAbsent(claim.get(PortAllocationModel.OWNER_ID), ignored -> new ArrayList<>())
                    .add(claim);
            }
        }
        return claims;
    }

    /**
     * Hands every claim one record holds to another record of the same model, in place: the port is never free between
     * the two, so no rival can take it and the kernel probe a new claim runs never meets the listener still serving it.
     *
     * @return the claims handed over
     */
    public static int handOver(@NonNull Identifier ownerModel, int fromId, int toId) {
        Model ledger = Models.get(PortAllocationModel.class);
        List<Row> claims = claimsOf(ownerModel, fromId);
        for (Row claim : claims) {
            claim.set(PortAllocationModel.OWNER_ID, toId);
            ledger.save(claim);
        }
        return claims.size();
    }

    /**
     * THE record-after primitive for a single publication: {@link #recordObservedAll} with
     * one port.
     *
     * @return whether the claim was recorded; false means a stale/rival row holds the tuple
     */
    public static boolean recordObserved(int serverId, @Nullable Object hostIp, int port,
                                         @Nullable Object protocol, @NonNull Identifier ownerModel,
                                         int ownerId, @Nullable String note) {
        return recordObservedAll(serverId, hostIp, List.of(port), protocol, ownerModel, ownerId,
            note);
    }

    /**
     * THE record-after primitive: write the claims for EVERY port the KERNEL has already
     * handed this owner, superseding whatever observed claims it held before.
     *
     * AIDEV-NOTE: record-after is the decided default --
     * pre-allocating does not remove the TOCTOU, it adds a second one seconds wide (an
     * image pull sits inside it) and, on a REMOTE host, is an unevidenced guess, because
     * isPortFree binds a LOCAL socket. Two consequences are deliberate. (1) A conflict is
     * REPORTED, never thrown: the container is already bound to this port, so a ledger row
     * that disagrees is the stale one, and failing the caller here would tear down a
     * working workload on the word of a row we know to be wrong. (2) The table lags reality
     * by the width of create -> start -> inspect; a controller death inside that window
     * leaves a port held by a container with NO row. That is survivable only because the
     * OwnerLabels land at container-CREATE, before the port exists, so DockerReconciler can
     * still attribute the container. Never move the labels after the readback.
     *
     * AIDEV-NOTE: ONE call per owner carries ALL its observed ports. The supersession
     * below removes every observed claim the owner holds that is NOT in this set, so a
     * caller recording its publications one call at a time kept only the LAST one -- a
     * multi-publication workload silently lost every other claim. The supersession is
     * legitimate for all three callers, on two distinct arguments: the record-after DEPLOY
     * flows reach this point strictly after OwnerLabels.removeIfOwnedBy verified (via the
     * daemon) that the owner's previous container is gone, so its old ports are
     * observed-free facts; DatabaseLinkNetworks.refreshInstancePort runs against a
     * still-RUNNING container, and its argument is SUPERSESSION -- the daemon was just asked
     * and reported the ports the container holds NOW. Pre-allocated claims are never
     * touched here: they are reservations, not observations.
     *
     * @return whether every port was recorded; false means a stale/rival row holds a tuple
     */
    public static boolean recordObservedAll(int serverId, @Nullable Object hostIp,
                                            @NonNull List<Integer> ports,
                                            @Nullable Object protocol,
                                            @NonNull Identifier ownerModel, int ownerId,
                                            @Nullable String note) {
        Map<Integer, String> unnamed = new LinkedHashMap<>();
        ports.forEach(port -> unnamed.put(port, null));
        return recordObserved(serverId, hostIp, unnamed, protocol, ownerModel, ownerId, note);
    }

    /**
     * {@link #recordObservedAll} of an owner's published ports, each observed port recording the name of the published
     * port it is for ({@link PortAllocationModel#PORT_NAME}), so the owner's next deploy asks each port's own number.
     *
     * @param namedPorts each observed host port to the name of its published port, null for an unnamed one
     * @return whether every port was recorded; false means a stale/rival row holds a tuple
     */
    public static boolean recordObservedNamed(int serverId, @Nullable Object hostIp,
                                              @NonNull Map<Integer, @Nullable String> namedPorts,
                                              @Nullable Object protocol,
                                              @NonNull Identifier ownerModel, int ownerId) {
        return recordObserved(serverId, hostIp, namedPorts, protocol, ownerModel, ownerId, null);
    }

    private static boolean recordObserved(int serverId, @Nullable Object hostIp,
                                          @NonNull Map<Integer, @Nullable String> namedPorts,
                                          @Nullable Object protocol,
                                          @NonNull Identifier ownerModel, int ownerId,
                                          @Nullable String note) {
        Set<String> observed = new LinkedHashSet<>();
        for (int port : namedPorts.keySet()) {
            observed.add(claimKeyOf(serverId, hostIp, port, protocol));
        }
        Model ledger = Models.get(PortAllocationModel.class);
        for (Row claim : claimsOf(ownerModel, ownerId)) {
            if (!isPreallocated(claim)
                    && !observed.contains(String.valueOf((Object) claim.get(PortAllocationModel.CLAIM_KEY)))) {
                ledger.delete(claim.get(PortAllocationModel.ID));
            }
        }
        boolean recorded = true;
        for (Map.Entry<Integer, @Nullable String> named : namedPorts.entrySet()) {
            int port = named.getKey();
            try {
                claimObserved(serverId, hostIp, port, protocol, ownerModel, ownerId, note, named.getValue());
            } catch (PortConflict conflict) {
                Blast.log("PORTS: observed port", port, "of", ownerModel + " #" + ownerId,
                    "could not be recorded -", conflict.getMessage(),
                    "- the container holds the port regardless; the ledger row is stale");
                recorded = false;
            }
        }
        return recorded;
    }

    /**
     * One observed claim, superseding another RECORD's observed row on the same tuple: the kernel just bound the port
     * for this owner, so that record does not hold it (a stopped workload's remembered number the daemon handed on).
     * A pre-allocated reservation or an ownerless row is never superseded; it stays the reported conflict.
     */
    private static void claimObserved(int serverId, @Nullable Object hostIp, int port, @Nullable Object protocol,
                                      @NonNull Identifier ownerModel, int ownerId, @Nullable String note,
                                      @Nullable String portName) {
        try {
            claimCore(serverId, hostIp, port, port, protocol, ownerModel, ownerId, note, null, portName);
        } catch (PortConflict conflict) {
            Row stale = conflict.getHolderClaim();
            if (stale == null || isPreallocated(stale) || stale.get(PortAllocationModel.OWNER_ID) == null) {
                throw conflict;
            }
            Blast.log("PORTS: observed port", port, "of", ownerModel + " #" + ownerId, "supersedes the stale row of",
                describeHolder(stale));
            Models.get(PortAllocationModel.class).delete(stale.get(PortAllocationModel.ID));
            claimCore(serverId, hostIp, port, port, protocol, ownerModel, ownerId, note, null, portName);
        }
    }

    /**
     * Delete one claim row by its key. An OBSERVED release: the only caller is the
     * managed-process teardown, which runs after the child process was reaped (and the
     * boot sweep's OS probe backstops the lingering-socket edge).
     *
     * @return the row that was removed, or null when nothing held the key
     */
    public static @Nullable Row releaseKey(@NonNull String claimKey) {
        Row held = holderOf(claimKey);
        if (held != null) {
            Models.get(PortAllocationModel.class).delete(held.get(PortAllocationModel.ID));
        }
        return held;
    }

    /**
     * Park every claim of the records a delete removes, on every delete lane of
     * {@code ownerSchema}: stack services, managed databases and instances are the same "the
     * owning record is going away" case, so they share this one registration.
     *
     * AIDEV-NOTE: a record delete is not an observation of the port being free -- the
     * container (or process) it described may outlive it -- so the claims are parked in
     * {@code releasing} and survive their owner, still blocking rival claims, until an
     * observer deletes them. Verified teardown paths (DatabaseService.destroy) call
     * {@link #releaseOwnerObserved} BEFORE deleting the record, so this only ever parks what
     * no observer vouched for. The doomed ids are read BEFORE the delete and the claims
     * parked AFTER it ({@link DoomedRows}): an after-remove-only hook reading
     * {@code context.getRow()} silently parked NOTHING, and the ports stayed permanently
     * unclaimable. Both halves run in the delete's own datasource: a delete aimed at another
     * database parks that database's claims, never the ambient one's colliding ids.
     */
    public static void parkClaimsOnRemove(@NonNull Schema ownerSchema) {
        DoomedRows.handOverInDeletesDatasource(ownerSchema, PortLedger::doomedOwnerIds, PortLedger::parkClaimsOf);
    }

    /** The integer ids of the owners a pending delete removes, or null when there are none. */
    private static @Nullable List<Integer> doomedOwnerIds(@NonNull RemoveFromDatasource context) {
        List<Integer> ids = new ArrayList<>();
        for (Object key : context.doomedPrimaryKeys()) {
            if (key instanceof Integer ownerId) {
                ids.add(ownerId);
            }
        }
        return ids.isEmpty() ? null : ids;
    }

    /** Park every claim the removed owners of the context's model held. */
    private static void parkClaimsOf(@NonNull RemoveFromDatasource context, @NonNull List<Integer> ownerIds) {
        Model model = context.getModel();
        if (model == null) {
            return;
        }
        markReleasing(Models.get(PortAllocationModel.class).find()
            .where(PortAllocationModel.OWNER_MODEL.eq(model.getModelId().toString()))
            .and(PortAllocationModel.OWNER_ID.in(ownerIds))
            .all());
    }

    private static @NonNull PortConflict conflictFor(@NonNull String key,
                                                     @NonNull Throwable cause) {
        Row holder = holderOf(key);
        String description = holder != null ? describeHolder(holder) : "an unknown owner";
        return new PortConflict(key, holder, description, cause);
    }

    private static @NonNull String canonicalAddressOf(@NonNull String claimKey) {
        String claim = claimKey.substring(claimKey.indexOf(SEPARATOR) + 1);
        return claim.substring(0, claim.indexOf('|'));
    }

    private static @NonNull String canonicalProtocolOf(@NonNull String claimKey) {
        return claimKey.substring(claimKey.lastIndexOf('|') + 1);
    }
}
