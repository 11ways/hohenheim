package be.elevenways.hohenheim.server.network;

import be.elevenways.hohenheim.server.dns.DnsForwarder;
import be.elevenways.hohenheim.server.dns.DnsNames;
import be.elevenways.hohenheim.server.dns.DnsResponder;
import be.elevenways.hohenheim.server.dns.DnsView;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.protoblast.common.net.IpRanges;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.xbill.DNS.AAAARecord;
import org.xbill.DNS.ARecord;
import org.xbill.DNS.DClass;
import org.xbill.DNS.Flags;
import org.xbill.DNS.Header;
import org.xbill.DNS.Message;
import org.xbill.DNS.Name;
import org.xbill.DNS.OPTRecord;
import org.xbill.DNS.Opcode;
import org.xbill.DNS.Rcode;
import org.xbill.DNS.Record;
import org.xbill.DNS.Section;
import org.xbill.DNS.Type;

import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * What a local network is answered when Hohenheim answers names on it: the names of its one read
 * ({@link LocalNetworkNames}) itself, a name under the private ending as no such name, a name of a zone this server
 * serves as the world gets it, and every other name passed on to the network's name servers.
 *
 * AIDEV-NOTE: a name of a public zone held here is answered from that zone, not passed on: the same answer the world
 * gets, without the round trip and without a resolver's stale copy of a serial a linked server on this network polls.
 * No name under the private ending and no zone transfer is ever passed on, and nothing a network's own name server
 * asks ({@link #unforwarded}): two servers naming each other as name servers would otherwise pass a name between them
 * for ever.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class LocalNetworkAnswers implements DnsView {

    /** How long a name answered here may be kept by who asked. */
    static final int TTL = 60;

    private final LocalNetworkNames.Read read;
    private final @Nullable DnsForwarder forwarder;
    private final String server;
    private final DnsResponder world = new DnsResponder(DnsZoneStore.INSTANCE);

    /**
     * @param forwarder where every other name is passed on, null to pass nothing on (SERVFAIL)
     * @param server    the name of the server whose network it answers
     */
    public LocalNetworkAnswers(LocalNetworkNames.@NonNull Read read, @Nullable DnsForwarder forwarder,
                               @NonNull String server) {
        this.read = read;
        this.forwarder = forwarder;
        this.server = server;
    }

    /** @return the same answers that pass nothing on: what one of the network's own name servers is answered */
    public @NonNull LocalNetworkAnswers unforwarded() {
        return new LocalNetworkAnswers(this.read, null, this.server);
    }

    /** @return the name of the server whose network it answers */
    public @NonNull String server() {
        return this.server;
    }

    /** @return the read it answers from */
    public LocalNetworkNames.@NonNull Read read() {
        return this.read;
    }

    @Override
    public DnsResponder.@Nullable Answer answer(@NonNull Message query) {
        Header header = query.getHeader();
        if (header.getFlag(Flags.QR)) {
            return null;
        }
        Record question = query.getQuestion();
        if (header.getOpcode() != Opcode.QUERY) {
            return new DnsResponder.Answer(reply(query, Rcode.NOTIMP, false), null);
        }
        if (question == null) {
            return new DnsResponder.Answer(reply(query, Rcode.FORMERR, false), null);
        }
        int type = question.getType();
        if (question.getDClass() != DClass.IN || type == Type.AXFR || type == Type.IXFR) {
            return new DnsResponder.Answer(reply(query, Rcode.REFUSED, false), null);
        }
        Name qname = question.getName();
        String fqdn = DnsNames.canonicalName(qname.toString(true));
        LocalNetworkNames.Answered named = this.read.answered(fqdn);
        boolean privateName = PrivateNames.isPrivate(fqdn);
        if (named != null && (type == Type.A || type == Type.AAAA || type == Type.ANY || privateName)) {
            Message answer = reply(query, Rcode.NOERROR, true);
            Record record = recordOf(qname, named.address(), type);
            if (record != null) {
                answer.addRecord(record, Section.ANSWER);
            }
            return new DnsResponder.Answer(finish(query, answer), qname);
        }
        if (privateName) {
            return new DnsResponder.Answer(finish(query, reply(query, Rcode.NXDOMAIN, true)), null);
        }
        if (DnsZoneStore.INSTANCE.findZoneFor(qname) != null) {
            DnsResponder.Answer world = this.world.answer(query);
            if (world != null) {
                world.response().getHeader().setFlag(Flags.RA);
            }
            return world;
        }
        return new DnsResponder.Answer(this.forwarder != null ? this.forwarder.answer(query)
            : finish(query, reply(query, Rcode.SERVFAIL, false)), null);
    }

    /** @return the address record of that type for the address, null when the address is of the other family */
    private static @Nullable Record recordOf(@NonNull Name qname, @NonNull String address, int type) {
        byte[] parsed = IpRanges.parseLiteral(address);
        if (parsed == null) {
            return null;
        }
        InetAddress inet;
        try {
            inet = InetAddress.getByAddress(parsed);
        } catch (UnknownHostException unreadable) {
            return null;
        }
        if (parsed.length == 4 && type != Type.AAAA) {
            return new ARecord(qname, DClass.IN, TTL, inet);
        }
        if (parsed.length == 16 && type != Type.A) {
            return new AAAARecord(qname, DClass.IN, TTL, inet);
        }
        return null;
    }

    private static @NonNull Message reply(@NonNull Message query, int rcode, boolean authoritative) {
        Message reply = new Message(query.getHeader().getID());
        reply.getHeader().setFlag(Flags.QR);
        reply.getHeader().setFlag(Flags.RA);
        if (authoritative) {
            reply.getHeader().setFlag(Flags.AA);
        }
        if (query.getHeader().getFlag(Flags.RD)) {
            reply.getHeader().setFlag(Flags.RD);
        }
        reply.getHeader().setRcode(rcode);
        Record question = query.getQuestion();
        if (question != null) {
            reply.addRecord(question, Section.QUESTION);
        }
        return reply;
    }

    private static @NonNull Message finish(@NonNull Message query, @NonNull Message reply) {
        if (query.getOPT() != null) {
            reply.addRecord(new OPTRecord(1232, 0, 0), Section.ADDITIONAL);
        }
        return reply;
    }
}
