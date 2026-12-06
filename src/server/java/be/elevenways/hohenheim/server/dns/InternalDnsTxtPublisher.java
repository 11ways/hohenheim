package be.elevenways.hohenheim.server.dns;

import be.elevenways.hohenheim.dns.DnsRecordDto;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.DnsPeerModel;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.server.tls.DnsTxtPublisher;
import be.elevenways.hohenheim.server.tls.DnsTxtRecord;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import java.time.Duration;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.xbill.DNS.Name;
import org.xbill.DNS.Record;
import org.xbill.DNS.TXTRecord;
import org.xbill.DNS.TextParseException;
import org.xbill.DNS.Type;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * First-party ACME DNS-01 publisher: writes the TXT value into a zone this
 * controller is PRIMARY for, forwards it to the owning primary over the peer
 * admin channel when the zone is replicated here, or has a server this one is
 * linked with write it into a zone that server is primary for ({@link LinkedZones}).
 * Only the exact published value is removed on cleanup, so concurrent orders for
 * the same name coexist.
 *
 * AIDEV-NOTE: the order is fixed: a zone of this server's own first, then a replica's primary over its peer
 * channel, then the linked servers. A linked server is asked over the network, so it is asked only for a name no zone
 * here can carry; a replica without a peer channel still says so in its own words when no linked server takes it.
 */
public final class InternalDnsTxtPublisher implements DnsTxtPublisher {

    /** No enabled zone here contains the name at all. */
    public static final String REFUSAL_NOT_HOSTED = "zone_not_hosted";

    /** The zone is replicated here and no admin channel to its primary is configured. */
    public static final String REFUSAL_NOT_PRIMARY = "zone_not_primary";

    /** TXT values live only for the duration of one ACME order; keep caches short. */
    private static final int ACME_TXT_TTL = 60;

    /** Bounded wait for secondaries to serve a freshly published challenge. */
    private static final long PROPAGATION_TIMEOUT_MS = 60_000;
    private static final long PROPAGATION_POLL_MS = 2_000;

    private final DnsZoneStore store;
    private final @Nullable SecondaryZoneService replication;

    public InternalDnsTxtPublisher() {
        this(DnsZoneStore.INSTANCE, null);
    }

    public InternalDnsTxtPublisher(@NonNull DnsZoneStore store) {
        this(store, null);
    }

    public InternalDnsTxtPublisher(@NonNull DnsZoneStore store,
                                   @Nullable SecondaryZoneService replication) {
        this.store = store;
        this.replication = replication;
    }

    /** Why a name cannot be published here; {@code peer} names the owning primary. */
    public record Refusal(@NonNull String key, @Nullable String peer) {}

    @Override
    public @NonNull String id() {
        return CertificateModel.DNS_PUBLISHER_INTERNAL;
    }

    /** The record serves before publish() returns: locally by snapshot swap, remotely by transfer. */
    @Override
    public boolean servesImmediately() {
        return true;
    }

    /** @return true when the name lands in a zone this controller may write */
    public boolean canPublishFor(@NonNull String fqdn) {
        return refusalFor(fqdn) == null;
    }

    /**
     * @return why this name cannot be published, or null when it can; a linked server's refusal carries its words'
     *         key ({@link LinkedZones}) and the servers it names
     *
     * AIDEV-NOTE: this used to be a bare {@code findZoneFor != null}, which merges
     * primaries AND secondaries: a DNS-01 order on a zone this controller only
     * REPLICATES passed the form check, wrote a record row against the replica's zone
     * id (published by nothing, overwritten by the next AXFR) and inflated the replica's
     * stored serial, after which SecondaryZoneService treated it as current and skipped
     * genuine transfers. A replicated zone is publishable only by FORWARDING to its
     * primary, so the peer's admin channel is part of the answer, not an afterthought.
     */
    public @Nullable Refusal refusalFor(@NonNull String fqdn) {
        String name = DnsNames.canonicalName(fqdn);
        if (this.ownTarget(name) != null) {
            return null;
        }
        LinkedZones.Reach linked = LinkedZones.SEAM.require().reach(name);
        if (linked instanceof LinkedZones.Held) {
            return null;
        }
        DnsZoneSnapshot zone = this.store.findServingZoneFor(name);
        if (zone != null) {
            return new Refusal(REFUSAL_NOT_PRIMARY, peerLabel(zone, owningPeer(zone)));
        }
        if (linked instanceof LinkedZones.Missed missed) {
            return new Refusal(missed.key(), missed.servers());
        }
        return new Refusal(REFUSAL_NOT_HOSTED, null);
    }

    /**
     * @return whether the name's challenge is written in a zone of this server's own or of a replica's primary, which
     *         needs this server's own DNS server running; false for one a linked server writes, or none
     */
    public boolean writtenFromHere(@NonNull String fqdn) {
        return this.ownTarget(DnsNames.canonicalName(fqdn)) != null;
    }

    /** @return whether a zone this server is the primary of holds the name */
    public boolean holdsHere(@NonNull String fqdn) {
        return this.store.findPrimaryZoneFor(DnsNames.canonicalName(fqdn)) != null;
    }

    /** @return true when at least one zone here can carry a challenge */
    public boolean hasZones() {
        for (DnsZoneSnapshot zone : this.store.zones()) {
            if (this.store.isPrimary(zone.getOriginString())
                    || DnsPeerApi.forPeer(owningPeer(zone)) != null) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void publish(@NonNull DnsTxtRecord record) throws Exception {
        Target target = requireTarget(record.name());
        if (target.linked() != null) {
            if (!LinkedZones.SEAM.require().publish(target.linked(), record)) {
                Blast.log("ACME: linked server", target.linked().name(), "did not serve the challenge for",
                    record.name(), "within the propagation window");
            }
            return;
        }
        DnsZoneSnapshot zone = Objects.requireNonNull(target.zone(), "a zone of this server or a peer");
        String owner = this.relativeOwner(zone, record.name());

        DnsPeerApi api = target.api();
        if (api != null) {
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put(DnsRecordModel.NAME.getName(), owner);
            fields.put(DnsRecordModel.TYPE.getName(), DnsRecordModel.TYPE_TXT);
            fields.put(DnsRecordModel.TTL.getName(), String.valueOf(ACME_TXT_TTL));
            fields.put(DnsRecordModel.VALUE.getName(), record.value());
            fields.put(DnsRecordModel.ENABLED.getName(), "true");
            // The same stamp the local write below applies. Without it the row landed on
            // the primary looking hand-authored: a zone-file import there replaces exactly
            // the unstamped rows, so the challenge the CA is about to read could be deleted
            // by an unrelated import, and nothing on the primary could tell whose row it was.
            fields.put(DnsRecordModel.MANAGED_BY.getName(), DnsRecordModel.MANAGED_BY_ACME);
            api.createRecord(zone.getOriginString(), fields);
            awaitReplica(zone, record);
            return;
        }
        this.writeHere(zone, record);
    }

    /**
     * Writes the challenge into the zone this server is the primary of that holds its name, for a server linked with
     * this one, under the attribution the caller's scope stamps; waits for the zone's secondaries as a local challenge
     * does.
     *
     * @return whether this server's own name server serves the value now
     * @throws IllegalStateException when no zone this server is the primary of holds the name; nothing was written
     */
    public boolean publishHere(@NonNull DnsTxtRecord record) throws TextParseException {
        String name = DnsNames.canonicalName(record.name());
        DnsZoneSnapshot zone = this.store.findPrimaryZoneFor(name);
        if (zone == null) {
            throw new IllegalStateException("No zone this server is the primary of contains " + name);
        }
        this.writeHere(zone, record);
        return this.servesTxt(zone.getOriginString(), Name.fromString(name + "."), record.value());
    }

    /** Writes the challenge row into a zone of this server's own, bumps it and waits for its secondaries. */
    private void writeHere(@NonNull DnsZoneSnapshot zone, @NonNull DnsTxtRecord record) {
        String owner = this.relativeOwner(zone, record.name());
        DnsRecordModel model = Models.get(DnsRecordModel.class);
        Row row = model.createEmptyRow();
        row.set(DnsRecordModel.ZONE_ID, zone.getZoneId());
        row.set(DnsRecordModel.NAME, owner);
        row.set(DnsRecordModel.TYPE, DnsRecordModel.TYPE_TXT);
        row.set(DnsRecordModel.TTL, ACME_TXT_TTL);
        row.set(DnsRecordModel.VALUE, record.value());
        row.set(DnsRecordModel.ENABLED, true);
        row.set(DnsRecordModel.MANAGED_BY, DnsRecordModel.MANAGED_BY_ACME);
        model.save(row);

        this.store.bumpSerialAndReload(zone.getZoneId());
        awaitSecondaries(zone.getOriginString());
    }

    @Override
    public void cleanup(@NonNull DnsTxtRecord record) throws Exception {
        Target target = requireTarget(record.name());
        if (target.linked() != null) {
            LinkedZones.SEAM.require().cleanup(target.linked(), record);
            return;
        }
        DnsZoneSnapshot zone = Objects.requireNonNull(target.zone(), "a zone of this server or a peer");
        String owner = this.relativeOwner(zone, record.name());

        DnsPeerApi api = target.api();
        if (api != null) {
            String origin = zone.getOriginString();
            for (DnsRecordDto remote : api.listRecords(origin)) {
                if (owner.equals(remote.name())
                        && DnsRecordModel.TYPE_TXT.equalsIgnoreCase(remote.type())
                        && record.value().equals(remote.value())) {
                    api.deleteRecord(origin, remote.id());
                }
            }
            refreshReplica(zone);
            return;
        }
        this.cleanupIn(zone, record);
    }

    /**
     * Removes exactly this challenge value from the zone this server is the primary of that holds its name, for a
     * server linked with this one.
     *
     * @return how many rows went; 0 when no zone here holds the name
     */
    public int cleanupHere(@NonNull DnsTxtRecord record) {
        DnsZoneSnapshot zone = this.store.findPrimaryZoneFor(DnsNames.canonicalName(record.name()));
        return zone == null ? 0 : this.cleanupIn(zone, record);
    }

    private int cleanupIn(@NonNull DnsZoneSnapshot zone, @NonNull DnsTxtRecord record) {
        int removed = Models.get(DnsRecordModel.class).find()
            .where(DnsRecordModel.ZONE_ID.eq(zone.getZoneId()))
            .and(DnsRecordModel.NAME.eq(this.relativeOwner(zone, record.name())))
            .and(DnsRecordModel.TYPE.eq(DnsRecordModel.TYPE_TXT))
            .and(DnsRecordModel.VALUE.eq(record.value()))
            .and(DnsRecordModel.MANAGED_BY.eq(DnsRecordModel.MANAGED_BY_ACME))
            .delete();

        this.store.bumpSerialAndReload(zone.getZoneId());
        return removed;
    }

    /**
     * Where a challenge is written: this controller's own zone, a peer's over the admin channel, or a linked server's
     * over the cluster link ({@code zone} null then).
     */
    private record Target(@Nullable DnsZoneSnapshot zone, @Nullable DnsPeerApi api,
                          LinkedZones.@Nullable Held linked) {}

    /** @return the target in a zone of this server's own or of a replica's primary, null for none */
    private @Nullable Target ownTarget(@NonNull String fqdn) {
        DnsZoneSnapshot primary = this.store.findPrimaryZoneFor(fqdn);
        if (primary != null) {
            return new Target(primary, null, null);
        }
        DnsZoneSnapshot zone = this.store.findServingZoneFor(fqdn);
        DnsPeerApi api = zone != null ? DnsPeerApi.forPeer(owningPeer(zone)) : null;
        return api != null ? new Target(zone, api, null) : null;
    }

    private @NonNull Target requireTarget(@NonNull String recordName) {
        String fqdn = DnsNames.canonicalName(recordName);
        Target own = this.ownTarget(fqdn);
        if (own != null) {
            return own;
        }
        if (LinkedZones.SEAM.require().reach(fqdn) instanceof LinkedZones.Held held) {
            return new Target(null, null, held);
        }
        Refusal refusal = refusalFor(fqdn);
        throw new IllegalStateException(refusal != null && REFUSAL_NOT_PRIMARY.equals(refusal.key())
            ? "Zone containing " + fqdn + " is replicated from " + refusal.peer()
                + "; no admin channel to that primary is configured"
            : refusal != null && refusal.peer() != null
                ? "No zone of this server or of " + refusal.peer() + " takes " + fqdn + " (" + refusal.key() + ")"
                : "No enabled hosted DNS zone contains " + fqdn);
    }

    /**
     * Blocks until this controller's own replica of a forwarded zone serves the challenge
     * value, transferring it out of the primary rather than waiting for a NOTIFY; the
     * transfer is what proves the record left the primary and will reach the CA. The local
     * serial is never bumped from this path -- a replica's serial belongs to its primary.
     */
    private void awaitReplica(@NonNull DnsZoneSnapshot zone, @NonNull DnsTxtRecord record)
            throws Exception {
        String origin = zone.getOriginString();
        Name name = Name.fromString(DnsNames.canonicalName(record.name()) + ".");
        long deadline = Now.millis() + PROPAGATION_TIMEOUT_MS;
        while (true) {
            refreshReplica(zone);
            if (servesTxt(origin, name, record.value())) {
                return;
            }
            if (Now.millis() >= deadline) {
                break;
            }
            Pace.sleep(Duration.ofMillis(PROPAGATION_POLL_MS), JobRunner::currentThreadStopping);
            if (JobRunner.currentThreadStopping()) {
                // The order gives up at its next step and removes what it published (AcmeService).
                return;
            }
        }
        Blast.log("ACME: replica of", origin, "did not serve the challenge for",
            record.name(), "within the propagation window");
    }

    /** Pulls the forwarded zone again so the local replica reflects the edit just made. */
    private void refreshReplica(@NonNull DnsZoneSnapshot zone) {
        SecondaryZoneService service = replication();
        if (service != null) {
            service.transfer(zone.getZoneId(), true);
        }
    }

    /** @return true when the serving snapshot of the origin carries the exact TXT value */
    private boolean servesTxt(@NonNull String origin, @NonNull Name name, @NonNull String value) {
        DnsZoneSnapshot serving = this.store.getZone(origin);
        List<Record> rrset = serving != null ? serving.getRrset(name, Type.TXT) : null;
        if (rrset == null) {
            return false;
        }
        for (Record entry : rrset) {
            StringBuilder text = new StringBuilder();
            for (Object part : ((TXTRecord) entry).getStrings()) {
                text.append(part);
            }
            if (value.equals(text.toString())) {
                return true;
            }
        }
        return false;
    }

    private @Nullable SecondaryZoneService replication() {
        if (this.replication != null) {
            return this.replication;
        }
        return SecondaryZoneService.running();
    }

    /** @return the peer row a replicated zone pulls from, or null (a primary has none) */
    private static @Nullable Row owningPeer(@NonNull DnsZoneSnapshot zone) {
        Row row = Models.get(DnsZoneModel.class).findById(zone.getZoneId());
        Integer peerId = row != null ? row.get(DnsZoneModel.PRIMARY_PEER_ID) : null;
        return Models.get(DnsPeerModel.class).findById(peerId);
    }

    /** Names the owning primary for an operator: the peer's name, else the zone's SOA host. */
    private static @NonNull String peerLabel(@NonNull DnsZoneSnapshot zone, @Nullable Row peer) {
        String name = peer != null ? peer.get(DnsPeerModel.NAME) : null;
        return name != null && !name.isBlank() ? name : zone.getSoa().getHost().toString(true);
    }

    /**
     * Blocks until every secondary of the zone serves the bumped serial, so the
     * CA (which queries the delegated secondaries, not this primary) sees the TXT
     * before validation. Best-effort with a bounded wait; a lagging secondary
     * just means the CA may retry.
     */
    private void awaitSecondaries(@NonNull String originString) {
        DnsZoneSnapshot current = this.store.getZone(originString);
        if (current == null) {
            return;
        }
        List<DnsZonePeers.Linked> links = DnsZonePeers.enabled(current.getZoneId());
        if (links.isEmpty()) {
            return; // no (enabled) secondaries: the local snapshot already serves it
        }

        long requiredSerial = current.getSerial();
        Name origin;
        try {
            origin = Name.fromString(originString + ".");
        }
        catch (Exception e) {
            return;
        }

        long deadline = Now.millis() + PROPAGATION_TIMEOUT_MS;
        for (DnsZonePeers.Linked linked : links) {
            if (JobRunner.currentThreadStopping()) {
                return;
            }
            Row peer = linked.peer();
            String host = peer.get(DnsPeerModel.TRANSFER_HOST);
            if (host == null || host.isBlank()) {
                continue;
            }
            Integer port = peer.get(DnsPeerModel.TRANSFER_PORT);
            awaitPeerSerial(host.trim(), port != null ? port : 53, origin, requiredSerial, deadline);
        }
    }

    private static void awaitPeerSerial(@NonNull String host, int port, @NonNull Name origin,
                                        long requiredSerial, long deadline) {
        while (Now.millis() < deadline) {
            Long serial = DnsSoaProbe.serial(host, port, origin);
            if (serial != null && DnsSoaProbe.serialReached(serial, requiredSerial)) {
                return;
            }
            try {
                Pace.sleep(Duration.ofMillis(PROPAGATION_POLL_MS), JobRunner::currentThreadStopping);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (JobRunner.currentThreadStopping()) {
                return;
            }
        }
        Blast.log("ACME: secondary", host + ":" + port, "did not reach serial", requiredSerial,
            "for", origin.toString(true), "within the propagation window");
    }

    private @NonNull String relativeOwner(@NonNull DnsZoneSnapshot zone, @NonNull String recordName) {
        String owner = DnsNames.relative(zone.getOriginString(), DnsNames.canonicalName(recordName));
        if (owner == null) {
            throw new IllegalStateException("Record name " + recordName
                + " left zone " + zone.getOriginString());
        }
        return owner;
    }

}
