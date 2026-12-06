package be.elevenways.hohenheim.server.dns;

import be.elevenways.hohenheim.model.DnsPeerModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.xbill.DNS.DClass;
import org.xbill.DNS.Flags;
import org.xbill.DNS.Message;
import org.xbill.DNS.Name;
import org.xbill.DNS.Opcode;
import org.xbill.DNS.Rcode;
import org.xbill.DNS.Record;
import org.xbill.DNS.TSIG;
import org.xbill.DNS.Type;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;

/**
 * Sends DNS NOTIFY to a primary zone's secondaries after its serial changes, so
 * they pull the update within seconds instead of waiting for their refresh
 * timer. Best-effort over UDP; a missed NOTIFY is covered by the refresh poll.
 */
public final class DnsNotifier {

    public static final DnsNotifier INSTANCE = new DnsNotifier();

    /**
     * The NOTIFY lane: a runtime member, so the runtime's stop drains a NOTIFY still reading its zone before the
     * datasource closes.
     */
    private static final JobRunnerGroup.Member JOBS =
        RuntimeJobs.GROUP.member("dns-notify", JobRunnerGroup.StopMode.DRAIN);

    /**
     * Asynchronously NOTIFY every secondary linked to the zone about {@code serial}.
     *
     * AIDEV-NOTE: the serial is a PARAMETER, never re-read from the zone row here. This
     * runs on a JobRunner thread, so it holds none of the caller's transaction and would
     * read the pre-commit serial for every CMS edit; see DnsZoneStore.bumpSerialAndReload.
     */
    public void notifyZonePeers(int zoneId, long serial) {
        JOBS.get().fireAndForget(() -> notifyZonePeersBlocking(zoneId, serial));
    }

    public void notifyZonePeersBlocking(int zoneId, long serial) {
        Row zone = Models.get(DnsZoneModel.class).findById(zoneId);
        // A private zone is never notified: no secondary holds it (DnsZoneCascades refuses the link).
        if (zone == null || DnsZoneModel.ROLE_SECONDARY.equals(DnsZoneModel.roleOf(zone))
                || Boolean.TRUE.equals(zone.get(DnsZoneModel.INSIDE_ONLY))) {
            return;
        }
        String originString = zone.get(DnsZoneModel.ORIGIN);
        Name origin;
        try {
            origin = Name.fromString(originString + ".");
        }
        catch (Exception e) {
            return;
        }

        for (DnsZonePeers.Linked linked : DnsZonePeers.enabled(zoneId)) {
            Row link = linked.link();
            Row peer = linked.peer();
            String host = peer.get(DnsPeerModel.TRANSFER_HOST);
            if (host == null || host.isBlank()) {
                continue;
            }
            Integer port = peer.get(DnsPeerModel.TRANSFER_PORT);
            TSIG key;
            try {
                key = DnsTsig.forPeer(peer);
            }
            catch (IllegalArgumentException unusable) {
                // Never downgrade to an unsigned NOTIFY for a peer that asked for a key.
                DnsFederationTrace.notifySent(link, peer, originString, serial,
                    "tsig algorithm unsupported");
                continue;
            }
            String outcome = sendNotify(host.trim(), port != null ? port : 53, origin, key);
            DnsFederationTrace.notifySent(link, peer, originString, serial, outcome);
        }
    }

    /**
     * @return what came back: the ack's rcode, {@code timeout}, or the send error
     *
     * AIDEV-NOTE: the wire NOTIFY is question-section only. RFC 1996 makes the SOA in the
     * answer section an optional hint, and we send none, so no serial ever leaves this
     * machine in a NOTIFY -- the secondary always SOA-queries us and then AXFRs. That is
     * why the stale serial was a reporting defect and never a replication one.
     */
    private static @NonNull String sendNotify(@NonNull String host, int port, @NonNull Name origin,
                                              TSIG tsig) {
        try {
            Message notify = Message.newQuery(Record.newRecord(origin, Type.SOA, DClass.IN));
            notify.getHeader().setOpcode(Opcode.NOTIFY);
            notify.getHeader().setFlag(Flags.AA);
            if (tsig != null) {
                tsig.apply(notify, null);
            }
            byte[] wire = notify.toWire(Message.MAXLENGTH);

            try (DatagramSocket socket = new DatagramSocket()) {
                socket.setSoTimeout(5_000);
                socket.send(new DatagramPacket(wire, wire.length, new InetSocketAddress(host, port)));
                // Read the NOTIFY ack if it comes; a missed ack is fine (refresh covers it).
                try {
                    byte[] buffer = new byte[512];
                    DatagramPacket ack = new DatagramPacket(buffer, buffer.length);
                    socket.receive(ack);
                    byte[] data = new byte[ack.getLength()];
                    System.arraycopy(ack.getData(), 0, data, 0, ack.getLength());
                    return Rcode.string(new Message(data).getRcode()).toLowerCase(java.util.Locale.ROOT);
                }
                catch (java.net.SocketTimeoutException ignored) {
                    // Secondary may not ack promptly; the refresh poll is the backstop.
                    return "timeout";
                }
            }
        }
        catch (Exception e) {
            Blast.log("DNS: NOTIFY to", host + ":" + port, "for", origin.toString(true), "failed:", e.getMessage());
            return "error: " + e.getMessage();
        }
    }
}
