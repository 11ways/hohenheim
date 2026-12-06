package be.elevenways.hohenheim.server.dns;

import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.net.Hostnames;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.DatasourceDerived;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.xbill.DNS.DClass;
import org.xbill.DNS.NSRecord;
import org.xbill.DNS.Name;
import org.xbill.DNS.Record;
import org.xbill.DNS.SOARecord;
import org.xbill.DNS.TextParseException;
import org.xbill.DNS.Type;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Builds immutable zone snapshots and swaps the serving view atomically. Primary
 * zones are rebuilt from the database; secondary zones are supplied as compiled
 * snapshots by the transfer layer. The serving view is the merge of both, so a
 * primary edit or an incoming AXFR each just rebuild their half.
 *
 * AIDEV-NOTE: the serving singleton's view is DERIVED from the datasource DnsZoneModel resolves to, so it belongs to
 * that datasource instance, never to the JVM: every read and write first follows the resolved datasource and
 * rebuilds through {@link DatasourceDerived} when it is another one than the view was read from.
 * Before this, a suite that swaps the default datasource per class kept serving -- and raising
 * attention items for -- the zones of whichever class reloaded last. A detached store reads no database and
 * follows nothing.
 */
public final class DnsZoneStore {

    public static final DnsZoneStore INSTANCE = new DnsZoneStore(true);

    private volatile Map<String, DnsZoneSnapshot> primaryByOrigin = Map.of();
    private final Map<String, DnsZoneSnapshot> secondaryByOrigin = new ConcurrentHashMap<>();
    private volatile Map<String, DnsZoneSnapshot> serving = Map.of();
    /** The inside-only zones, answered by the inside listener alone and never part of {@link #serving}. */
    private volatile Map<String, DnsZoneSnapshot> insideByOrigin = Map.of();
    /**
     * The inside-only zones cut to the VPN devices' names, what the listener on the VPN address answers: each taken
     * from its zone's one compiled view, never built a second time.
     */
    private volatile Map<String, DnsZoneSnapshot> devicesByOrigin = Map.of();
    /**
     * The private ending handed over unsigned by a signed real zone, answered to the world as an empty zone holding
     * only what the real zone keeps under it (a certificate's proof): served, never written to, never a primary.
     */
    private volatile Map<String, DnsZoneSnapshot> handedByOrigin = Map.of();
    /** The private ending each enabled copy carries from its primary, by origin: no wildcard answers under it. */
    private volatile Map<String, Name> copiedEndings = Map.of();
    private volatile @Nullable ZonePublishListener onZoneChanged;

    /** Whether this store's view is derived from the resolved datasource (the serving singleton) or injected. */
    private final boolean followsDatasource;

    private record View(Map<String, DnsZoneSnapshot> primary, Map<String, DnsZoneSnapshot> serving,
                        Map<String, DnsZoneSnapshot> inside, Map<String, DnsZoneSnapshot> devices) {}

    private final DatasourceDerived<View> views = new DatasourceDerived<>(this);

    /** Datasources whose current transaction already has this store's reload queued. */
    private final ThreadLocal<Set<Datasource>> pendingReload = ThreadLocal.withInitial(
        () -> Collections.newSetFromMap(new IdentityHashMap<>()));

    private DnsZoneStore(boolean followsDatasource) {
        this.followsDatasource = followsDatasource;
    }

    /** A detached store (not the serving singleton) for tests that stand up a second nameserver. */
    public static @NonNull DnsZoneStore createDetached() {
        return new DnsZoneStore(false);
    }

    /** For tests: install a primary snapshot directly, bypassing the database. */
    public synchronized void injectPrimarySnapshot(@NonNull DnsZoneSnapshot snapshot) {
        this.currentView();
        Map<String, DnsZoneSnapshot> next = new HashMap<>(this.primaryByOrigin);
        next.put(snapshot.getOriginString(), snapshot);
        this.primaryByOrigin = Map.copyOf(next);
        rebuildServing();
    }

    /**
     * Registers a callback fired after a primary zone's serial bumps, so the transfer
     * layer can NOTIFY that zone's secondaries about the serial now being served.
     */
    public void setOnZoneChanged(@Nullable ZonePublishListener onZoneChanged) {
        this.onZoneChanged = onZoneChanged;
    }

    /** Told which zone republished and which serial the serving view now carries for it. */
    @FunctionalInterface
    public interface ZonePublishListener {
        void zonePublished(int zoneId, long serial);
    }

    /**
     * Rebuilds every enabled PRIMARY zone from the database and re-merges the serving
     * view, deferred to after the commit when a transaction is active on this thread.
     *
     * AIDEV-NOTE: rebuilding here on the request thread INSIDE a zenit-cms mutation
     * transaction (Resource.inMutationTransaction -> Datasource.withTransaction) read the
     * uncommitted rows through the transaction's own connection and PUBLISHED them. When
     * that transaction then rolled back -- the scoped re-load check in zenit-cms
     * ResourcePageEndpoints throws on an out-of-scope result, and any validation failure
     * after the write does the same -- the primary kept serving a serial and a record set
     * that never landed in the database, until something unrelated reloaded. The NOTIFY
     * already waits for the commit (see bumpSerialAndReload); the serving view has to
     * follow it. Coalesced per datasource transaction like ProxyReloadHooks.maybeReload:
     * reload() rebuilds every zone, so several bumps in one transaction need one rebuild.
     */
    public void reload() {
        Datasource datasource = Models.get(DnsZoneModel.class).getResolvedDatasource();
        if (!datasource.hasActiveTransaction()) {
            Db.run(datasource, this::reloadNow);
            return;
        }
        Set<Datasource> pending = this.pendingReload.get();
        if (!pending.add(datasource)) {
            return;
        }
        datasource.afterCommit(() -> Db.run(datasource, this::reloadNow));
        datasource.afterTransaction(() -> {
            pending.remove(datasource);
            if (pending.isEmpty()) {
                this.pendingReload.remove();
            }
        });
    }

    /**
     * Rebuilds every enabled PRIMARY zone from the database and re-merges the
     * serving view. Also prunes secondary snapshots whose zone row was deleted,
     * disabled, or flipped to primary, so those stop being answered immediately.
     */
    private synchronized void reloadNow() {
        Map<String, DnsZoneSnapshot> rebuilt = new HashMap<>();
        Map<String, DnsZoneSnapshot> handed = new HashMap<>();
        java.util.Set<String> activeSecondaryOrigins = new java.util.HashSet<>();
        Map<String, Name> copiedEndings = new HashMap<>();
        DnsZoneModel zoneModel = Models.get(DnsZoneModel.class);
        DnsRecordModel recordModel = Models.get(DnsRecordModel.class);
        Datasource source = zoneModel.getResolvedDatasource();

        for (Row zone : zoneModel.findEnabled()) {
            if (DnsZoneModel.ROLE_SECONDARY.equals(DnsZoneModel.roleOf(zone))) {
                String origin = zone.get(DnsZoneModel.ORIGIN);
                if (origin != null) {
                    activeSecondaryOrigins.add(origin);
                    String ending = DnsZoneModel.privateEndingOf(zone);
                    if (ending != null) {
                        try {
                            copiedEndings.put(origin, Name.fromString(ending + "."));
                        } catch (TextParseException unreadable) {
                            Blast.log("DNS: the private names of copy", origin, "read as no name:", ending);
                        }
                    }
                }
                continue; // secondary content is supplied by the transfer layer
            }
            try {
                DnsZoneSnapshot snapshot = buildSnapshot(zone, recordModel, null, handed);
                rebuilt.put(snapshot.getOriginString(), snapshot);
            }
            catch (Exception e) {
                Blast.log("DNS: skipping zone", zone.get(DnsZoneModel.ORIGIN), "-", e.getMessage());
            }
        }
        // The inside-only zones are built the same way into a map of their own, which no public lookup reads; the
        // listener on the VPN address answers the cut of each holding the devices' names alone.
        Map<String, DnsZoneSnapshot> inside = new HashMap<>();
        Map<String, DnsZoneSnapshot> devices = new HashMap<>();
        for (Row zone : zoneModel.findEnabledInside()) {
            try {
                Set<Name> deviceOwners = new HashSet<>();
                DnsZoneSnapshot snapshot = buildSnapshot(zone, recordModel, deviceOwners, null);
                inside.put(snapshot.getOriginString(), snapshot);
                devices.put(snapshot.getOriginString(), snapshot.keeping(deviceOwners));
            }
            catch (Exception e) {
                Blast.log("DNS: skipping inside zone", zone.get(DnsZoneModel.ORIGIN), "-", e.getMessage());
            }
        }

        this.primaryByOrigin = Map.copyOf(rebuilt);
        this.handedByOrigin = Map.copyOf(handed);
        this.insideByOrigin = Map.copyOf(inside);
        this.devicesByOrigin = Map.copyOf(devices);
        this.secondaryByOrigin.keySet().retainAll(activeSecondaryOrigins);
        this.copiedEndings = Map.copyOf(copiedEndings);
        rebuildServing(source);
    }

    /**
     * Rebuilds the view when DnsZoneModel now resolves to another datasource than the one it was read from.
     *
     * AIDEV-NOTE: a rebuild inside a transaction reads through its connection (uncommitted rows included, which is
     * what that transaction's own writers must see), so it is read again once the transaction ends, committed or
     * rolled back; see reload() for why a published view must never outlive a rollback.
     */
    private View currentView() {
        if (!this.followsDatasource) {
            return this.view();
        }
        DnsZoneModel zoneModel = Models.get(DnsZoneModel.class);
        if (!zoneModel.resolvesDatasource()) {
            return this.view();
        }
        return this.views.get(zoneModel.getResolvedDatasource(), source -> {
            Db.run(source, this::reloadNow);
            if (source.hasActiveTransaction()) {
                source.afterTransaction(() -> Db.run(source, this::reloadNow));
            }
            return this.view();
        });
    }

    private View view() {
        return new View(this.primaryByOrigin, this.serving, this.insideByOrigin, this.devicesByOrigin);
    }

    /**
     * Atomically bumps the zone's SOA serial, rebuilds, and notifies its secondaries.
     *
     * AIDEV-NOTE: the listener is handed the serial off the snapshot this call just
     * published, never a zone id to look the serial up by. A CMS create/update runs
     * inside a THREAD-BOUND transaction (zenit-cms Resource.inMutationTransaction), so
     * the increment is still uncommitted here: the async NOTIFY job, on its own thread
     * and therefore its own connection, read the PRE-bump serial and journalled it,
     * while the AXFR it triggered was served from this in-memory snapshot and carried
     * the new one. Deletes run outside a transaction, which is why only edits looked
     * stale. Observed live on starfleet 2026-08-29 (notify 34, AXFR 35). The hook also
     * waits for the commit: its trace stamp is a WRITE, and on the single-writer
     * backends that write cannot land while the mutation still holds the connection.
     *
     * AIDEV-NOTE: the serial is read INSIDE the hook, never captured before it. reload()
     * is itself deferred to after the commit inside a transaction, so a serial read here
     * would be the PREVIOUS snapshot's -- the very staleness the note above describes.
     * Registration order carries this: reload()'s afterCommit is queued first.
     */
    public void bumpSerialAndReload(int zoneId) {
        Models.get(DnsZoneModel.class).find()
            .where(DnsZoneModel.ID.eq(zoneId))
            .increment(DnsZoneModel.SERIAL)
            .updateAll();
        this.reload();
        ZonePublishListener hook = this.onZoneChanged;
        if (hook != null) {
            Models.get(DnsZoneModel.class).getResolvedDatasource()
                .afterCommit(() -> hook.zonePublished(zoneId, publishedSerial(zoneId)));
        }
    }

    /** @return the serial the serving view publishes for the primary zone, or 0 when it serves none */
    public long publishedSerial(int zoneId) {
        for (DnsZoneSnapshot zone : this.currentView().primary().values()) {
            if (zone.getZoneId() == zoneId) {
                return zone.getSerial();
            }
        }
        return 0;
    }

    /** Installs (or replaces) a secondary zone's compiled snapshot in the serving view. */
    public synchronized void putSecondarySnapshot(@NonNull DnsZoneSnapshot snapshot) {
        this.currentView();
        this.secondaryByOrigin.put(snapshot.getOriginString(), snapshot);
        rebuildServing();
    }

    /** Removes a secondary zone from the serving view (expired or deleted). */
    public synchronized void removeSecondarySnapshot(@NonNull String origin) {
        this.currentView();
        if (this.secondaryByOrigin.remove(origin) != null) {
            rebuildServing();
        }
    }

    /** @return the copy a secondary zone serves, null when it serves none (never transferred, or expired) */
    public @Nullable DnsZoneSnapshot secondarySnapshot(@NonNull String origin) {
        this.currentView();
        return this.secondaryByOrigin.get(origin);
    }

    private void rebuildServing() {
        DnsZoneModel zoneModel = this.followsDatasource ? Models.get(DnsZoneModel.class) : null;
        rebuildServing(zoneModel != null && zoneModel.resolvesDatasource() ? zoneModel.getResolvedDatasource() : null);
    }

    private void rebuildServing(@Nullable Datasource source) {
        // A handed-over ending stands below its real zone; a zone of that origin of its own (a primary or a replica)
        // wins over it.
        Map<String, DnsZoneSnapshot> merged = new HashMap<>(this.handedByOrigin);
        merged.putAll(this.primaryByOrigin);
        // A copy answers its primary's private ending as the primary does: never from a wildcard (DnsPeerMirrors
        // carries the label).
        Map<String, Name> endings = this.copiedEndings;
        for (Map.Entry<String, DnsZoneSnapshot> copy : this.secondaryByOrigin.entrySet()) {
            merged.put(copy.getKey(), copy.getValue().withPrivateEnding(endings.get(copy.getKey())));
        }
        this.serving = Map.copyOf(merged);
        if (this.followsDatasource && source != null) {
            this.views.set(source, this.view());
        }
    }

    public @NonNull Collection<DnsZoneSnapshot> zones() {
        return this.currentView().serving().values();
    }

    public @Nullable DnsZoneSnapshot getZone(@NonNull String origin) {
        return this.currentView().serving().get(origin);
    }

    /** @return the most specific enabled zone containing the name, or null */
    public @Nullable DnsZoneSnapshot findZoneFor(@NonNull Name qname) {
        return deepest(this.currentView().serving(), qname);
    }

    /** @return the most specific enabled inside-only zone containing the name, or null; the inside listener's lookup */
    public @Nullable DnsZoneSnapshot findInsideZoneFor(@NonNull Name qname) {
        return deepest(this.currentView().inside(), qname);
    }

    /** @return the most specific enabled inside-only zone holding the name, with the VPN devices' names alone */
    public @Nullable DnsZoneSnapshot findDeviceZoneFor(@NonNull Name qname) {
        return deepest(this.currentView().devices(), qname);
    }

    /** @return the zone of the map whose origin holds the name with the most labels, or null */
    private static @Nullable DnsZoneSnapshot deepest(@NonNull Map<String, DnsZoneSnapshot> zones, @NonNull Name qname) {
        DnsZoneSnapshot best = null;
        for (DnsZoneSnapshot zone : zones.values()) {
            if (qname.subdomain(zone.getOrigin())
                    && (best == null || zone.getOrigin().labels() > best.getOrigin().labels())) {
                best = zone;
            }
        }
        return best;
    }

    /**
     * @return the most specific SERVED zone (primary or replica) containing the fqdn (no
     *         trailing dot needed), or null
     *
     * AIDEV-NOTE: this answers over the SERVING view, which merges primaries AND
     * secondaries, so it is a READ-path lookup only (deciding whether a name is hosted at
     * all, and whose replica it is). A WRITE path must use {@link #findPrimaryZoneFor}:
     * writing a record row against a secondary's zone id publishes nothing (reloadNow skips
     * secondaries, the next AXFR overwrites it) while inflating the replica's stored
     * serial, which then suppresses genuine transfers. Renamed from {@code findZoneFor} on
     * 2026-09-23 so the two faces can no longer be mistaken for each other; the record
     * model itself now refuses a row in a secondary zone (DnsZoneCascades).
     */
    public @Nullable DnsZoneSnapshot findServingZoneFor(@NonNull String fqdn) {
        return mostSpecific(this.currentView().serving(), fqdn);
    }

    /**
     * THE write-path zone lookup: the most specific enabled zone this controller is PRIMARY
     * for containing the fqdn, or null. Every writer of a record row finds its zone here.
     */
    public @Nullable DnsZoneSnapshot findPrimaryZoneFor(@NonNull String fqdn) {
        return mostSpecific(this.currentView().primary(), fqdn);
    }

    /** @return true when this controller owns the origin, rather than replicating it */
    public boolean isPrimary(@NonNull String origin) {
        return this.currentView().primary().containsKey(origin);
    }

    private static @Nullable DnsZoneSnapshot mostSpecific(@NonNull Map<String, DnsZoneSnapshot> zones,
                                                          @NonNull String fqdn) {
        String best = null;
        for (DnsZoneSnapshot zone : zones.values()) {
            String origin = zone.getOriginString();
            if (DnsNames.zoneContains(origin, fqdn) && (best == null || origin.length() > best.length())) {
                best = origin;
            }
        }
        return best != null ? zones.get(best) : null;
    }

    /**
     * @param devices where the owners of the VPN devices' names are gathered, null when the zone's are not asked
     * @param handed  where a signed real zone puts the private ending it hands over, null to hand nothing over
     */
    private static @NonNull DnsZoneSnapshot buildSnapshot(@NonNull Row zone, @NonNull DnsRecordModel recordModel,
                                                          @Nullable Set<Name> devices,
                                                          @Nullable Map<String, DnsZoneSnapshot> handed)
            throws Exception {

        int zoneId = zone.get(DnsZoneModel.ID);
        String originString = zone.get(DnsZoneModel.ORIGIN);
        Name origin = Name.fromString(originString + ".");

        int serial = Objects.requireNonNullElse(zone.get(DnsZoneModel.SERIAL), 1);
        int defaultTtl = DnsZoneModel.defaultTtlOf(zone);
        int negativeTtl = Objects.requireNonNullElse(zone.get(DnsZoneModel.NEGATIVE_TTL), 300);
        int refresh = Objects.requireNonNullElse(zone.get(DnsZoneModel.SOA_REFRESH), 7200);
        int retry = Objects.requireNonNullElse(zone.get(DnsZoneModel.SOA_RETRY), 3600);
        int expire = Objects.requireNonNullElse(zone.get(DnsZoneModel.SOA_EXPIRE), 1209600);

        Name primaryNs = absoluteName(zone.get(DnsZoneModel.SOA_PRIMARY_NS), origin);
        Name contact = contactName(zone.get(DnsZoneModel.SOA_CONTACT), originString);

        SOARecord soa = new SOARecord(origin, DClass.IN, defaultTtl,
            primaryNs, contact, serial, refresh, retry, expire, negativeTtl);

        Map<Name, Map<Integer, List<Record>>> nodes = new HashMap<>();
        addRecord(nodes, origin, soa, origin);

        for (Row row : recordModel.findEnabledByZoneId(zoneId)) {
            try {
                String owner = row.get(DnsRecordModel.NAME);
                String type = row.get(DnsRecordModel.TYPE);
                long ttl = DnsRecordCodec.resolveTtl(row.get(DnsRecordModel.TTL), defaultTtl);
                Record record = DnsRecordCodec.toRecord(origin, owner, type, ttl,
                    Objects.requireNonNullElse(row.get(DnsRecordModel.VALUE), ""),
                    DnsRecordModel.priorityOf(row),
                    DnsRecordModel.weightOf(row),
                    DnsRecordModel.portOf(row));
                addRecord(nodes, record.getName(), record, origin);
                if (devices != null && GeneratedDnsRecords.SOURCE_VPN_DEVICE.equals(
                        row.get(DnsRecordModel.GENERATED_BY))) {
                    devices.add(record.getName());
                }
            }
            catch (Exception e) {
                // AIDEV-NOTE: deliberately Exception, not just DnsValueException, as
                // defense-in-depth: this loop turns a per-record failure into a one-row
                // skip, but an uncaught throwable escaping it aborts buildSnapshot, which
                // reload() answers by SKIPPING THE WHOLE ZONE -- one bad row would take
                // every other name dark. The codec today wraps its TextParseExceptions into
                // DnsValueException (DnsRecordCodec.ownerName), so no non-DnsValueException
                // is reachable through it right now; this widening guards the day a codec
                // path or a dnsjava record constructor throws an unchecked one. One bad row
                // loses one row, never a zone. (Zone-level parse failures -- the SOA NS and
                // contact -- stay outside this loop and legitimately skip the zone.)
                Blast.log("DNS: skipping record", row.get(DnsRecordModel.ID), "in zone", originString,
                    "-", e.getMessage());
            }
        }

        String privateEnding = Boolean.TRUE.equals(zone.get(DnsZoneModel.INSIDE_ONLY)) ? null
            : DnsZoneModel.privateEndingOf(zone);
        Name ending = privateEnding == null ? null : Name.fromString(privateEnding + ".");
        if (handed != null && ending != null && Boolean.TRUE.equals(zone.get(DnsZoneModel.DNSSEC_ENABLED))) {
            DnsZoneSnapshot handedOver = handOver(zoneId, ending, soa, negativeTtl, nodes);
            handed.put(handedOver.getOriginString(), handedOver);
        }

        // DNSSEC: sign in place before freezing (primary zones only; a secondary
        // serves its primary's already-signed records verbatim).
        if (Boolean.TRUE.equals(zone.get(DnsZoneModel.DNSSEC_ENABLED))) {
            DnsSecKeys keys = DnsSecMaterial.ensure(zone);
            if (keys != null) {
                DnsSecSigner.sign(origin, defaultTtl, negativeTtl, nodes, keys, Now.instant());
            }
        }

        return freeze(zoneId, originString, origin, serial, soa, negativeTtl, nodes, ending);
    }

    /**
     * The private ending under a SIGNED real zone, handed over unsigned (design section 5): the real zone gets NS at
     * the ending naming its own primary and no DS, and the primary answers the ending to the world as an empty zone
     * holding only what the real zone keeps under it, a certificate's proof while it is fetched.
     *
     * AIDEV-NOTE: the signed parent proves the hand-over unsigned (RFC 4035 5.2: NS without DS is "no authentication
     * path"), so a validating resolver accepts the private answers the inside listeners give, where a signed denial of
     * the ending would call them bogus. The NS names the zone's SOA primary alone: only this server holds the handed
     * zone, so a secondary of the real zone carries the referral to it and never answers the ending itself. The
     * records under the cut stay in the real zone's nodes, occluded (the signer neither signs nor chains them), which
     * is where the ACME publisher writes them (findPrimaryZoneFor never returns a handed zone).
     */
    private static @NonNull DnsZoneSnapshot handOver(int zoneId, @NonNull Name cut,
                                                     @NonNull SOARecord soa, int negativeTtl,
                                                     @NonNull Map<Name, Map<Integer, List<Record>>> nodes) {
        Map<Name, Map<Integer, List<Record>>> under = new HashMap<>();
        SOARecord handedSoa = new SOARecord(cut, DClass.IN, soa.getTTL(), soa.getHost(), soa.getAdmin(),
            soa.getSerial(), soa.getRefresh(), soa.getRetry(), soa.getExpire(), soa.getMinimum());
        NSRecord ns = new NSRecord(cut, DClass.IN, soa.getTTL(), soa.getHost());
        addRecord(under, cut, handedSoa, cut);
        addRecord(under, cut, ns, cut);
        for (Map.Entry<Name, Map<Integer, List<Record>>> node : nodes.entrySet()) {
            if (!node.getKey().subdomain(cut)) {
                continue;
            }
            for (List<Record> rrset : node.getValue().values()) {
                for (Record record : rrset) {
                    if (!(node.getKey().equals(cut) && (record.getType() == Type.NS || record.getType() == Type.SOA))) {
                        addRecord(under, record.getName(), record, cut);
                    }
                }
            }
        }
        Map<Integer, List<Record>> atCut = nodes.computeIfAbsent(cut, key -> new HashMap<>());
        atCut.put(Type.NS, new ArrayList<>(List.of(ns)));
        atCut.remove(Type.DS);
        return freeze(zoneId, cut.toString(true).toLowerCase(Locale.ROOT), cut, soa.getSerial(), handedSoa,
            negativeTtl, under, cut);
    }

    /**
     * Compiles a secondary zone snapshot directly from transferred records; the
     * apex SOA in the list supplies the zone's authority data and serial.
     *
     * @throws IllegalArgumentException when the record set has no apex SOA
     */
    public static @NonNull DnsZoneSnapshot snapshotFromTransfer(int zoneId,
                                                                @NonNull String originString,
                                                                @NonNull List<Record> records) throws Exception {
        Name origin = Name.fromString(originString + ".");
        SOARecord soa = null;
        for (Record record : records) {
            if (record.getType() == Type.SOA && record.getName().equals(origin)) {
                soa = (SOARecord) record;
                break;
            }
        }
        if (soa == null) {
            throw new IllegalArgumentException("Transferred zone " + originString + " has no apex SOA");
        }

        Map<Name, Map<Integer, List<Record>>> nodes = new HashMap<>();
        addRecord(nodes, origin, soa, origin);
        for (Record record : records) {
            if (record.getType() == Type.SOA) {
                continue; // the apex SOA is added once above; AXFR brackets with two SOAs
            }
            if (!record.getName().subdomain(origin)) {
                continue; // out-of-zone glue: ignore
            }
            addRecord(nodes, record.getName(), record, origin);
        }

        return freeze(zoneId, originString, origin, soa.getSerial(), soa, (int) soa.getMinimum(), nodes, null);
    }

    private static @NonNull DnsZoneSnapshot freeze(int zoneId, @NonNull String originString, @NonNull Name origin,
                                                   long serial, @NonNull SOARecord soa, int negativeTtl,
                                                   @NonNull Map<Name, Map<Integer, List<Record>>> nodes,
                                                   @Nullable Name privateEnding) {
        SOARecord negativeSoa = new SOARecord(origin, DClass.IN, negativeTtl,
            soa.getHost(), soa.getAdmin(), soa.getSerial(), soa.getRefresh(), soa.getRetry(),
            soa.getExpire(), soa.getMinimum());

        Map<Name, Map<Integer, List<Record>>> frozen = new HashMap<>();
        for (Map.Entry<Name, Map<Integer, List<Record>>> node : nodes.entrySet()) {
            Map<Integer, List<Record>> types = new HashMap<>();
            for (Map.Entry<Integer, List<Record>> rrset : node.getValue().entrySet()) {
                types.put(rrset.getKey(), List.copyOf(rrset.getValue()));
            }
            frozen.put(node.getKey(), Map.copyOf(types));
        }
        return new DnsZoneSnapshot(zoneId, originString, origin, serial, soa, negativeSoa, Map.copyOf(frozen),
            privateEnding);
    }

    /** Registers the record and materializes empty non-terminal nodes up to the apex. */
    private static void addRecord(@NonNull Map<Name, Map<Integer, List<Record>>> nodes,
                                  @NonNull Name owner,
                                  @NonNull Record record,
                                  @NonNull Name origin) {
        nodes.computeIfAbsent(owner, k -> new HashMap<>())
            .computeIfAbsent(record.getType(), k -> new ArrayList<>())
            .add(record);

        Name current = DnsZoneSnapshot.parent(owner);
        while (current.labels() > origin.labels() && current.subdomain(origin)) {
            nodes.computeIfAbsent(current, k -> new HashMap<>());
            current = DnsZoneSnapshot.parent(current);
        }
    }

    private static @NonNull Name absoluteName(@Nullable String value, @NonNull Name origin) throws TextParseException {
        if (value == null || value.isBlank()) {
            return new Name("ns1", origin);
        }
        return Name.fromString(DnsNames.canonicalName(value) + ".");
    }

    /** Turns an email contact into SOA RNAME form (dots in the local part escaped). */
    private static @NonNull Name contactName(@Nullable String value, @NonNull String origin) throws TextParseException {
        String contact = value != null ? value.trim().toLowerCase(Locale.ROOT) : "";
        if (contact.isEmpty()) {
            contact = "hostmaster@" + origin;
        }
        int at = contact.indexOf('@');
        if (at > 0) {
            String local = contact.substring(0, at).replace(".", "\\.");
            contact = local + "." + contact.substring(at + 1);
        }
        return Name.fromString(Hostnames.stripTrailingDots(contact) + ".");
    }
}
