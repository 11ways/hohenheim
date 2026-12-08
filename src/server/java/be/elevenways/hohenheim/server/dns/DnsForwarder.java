package be.elevenways.hohenheim.server.dns;

import be.elevenways.protoblast.common.util.BlastLog;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.xbill.DNS.CNAMERecord;
import org.xbill.DNS.Cache;
import org.xbill.DNS.Credibility;
import org.xbill.DNS.DClass;
import org.xbill.DNS.ExtendedResolver;
import org.xbill.DNS.Flags;
import org.xbill.DNS.Message;
import org.xbill.DNS.Name;
import org.xbill.DNS.OPTRecord;
import org.xbill.DNS.RRset;
import org.xbill.DNS.Rcode;
import org.xbill.DNS.Record;
import org.xbill.DNS.Resolver;
import org.xbill.DNS.Section;
import org.xbill.DNS.SetResponse;
import org.xbill.DNS.SimpleResolver;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;

/**
 * Passes a question on to name servers in order and hands their answer back as a recursive one, keeping what they
 * answered in a bounded cache so the same question is answered from it until its records expire.
 *
 * AIDEV-NOTE: dnsjava's own {@link ExtendedResolver} (no load balancing: in order) over one {@link SimpleResolver} per
 * name server, each with its own timeout, and its {@link Cache}. A whole positive answer is served from the cache (a
 * chain of names included), and so is a negative one for as long as its SOA allows, never past
 * {@link #NEGATIVE_FOR}; anything else is asked again. Every server down answers SERVFAIL within the timeouts summed,
 * never a hang, and a question past the shared limit of forwards in flight answers SERVFAIL at once.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DnsForwarder {

    /** How long one name server may take to answer before the next is asked. */
    public static final Duration TIMEOUT_PER_SERVER = Duration.ofSeconds(2);

    /** The most records sets the cache keeps. */
    static final int CACHE_ENTRIES = 10_000;

    /** The longest a name that does not exist (or holds no record of the type) is answered from the cache. */
    static final Duration NEGATIVE_FOR = Duration.ofMinutes(5);

    private static final int MAX_CHAIN = 8;

    private final List<InetSocketAddress> servers;
    private final ExtendedResolver resolver;
    private final Cache cache = new Cache(DClass.IN);
    private final Semaphore inFlight;

    /**
     * @param servers  the name servers asked, in order
     * @param inFlight the forwards that may wait on a name server at once, shared by every forwarder of one listener
     */
    public DnsForwarder(@NonNull List<InetSocketAddress> servers, @NonNull Duration timeoutPerServer,
                        @NonNull Semaphore inFlight) {
        this.servers = List.copyOf(servers);
        this.inFlight = inFlight;
        List<Resolver> each = new ArrayList<>();
        for (InetSocketAddress server : this.servers) {
            SimpleResolver one = new SimpleResolver(server);
            one.setTimeout(timeoutPerServer);
            each.add(one);
        }
        this.resolver = new ExtendedResolver(each);
        this.resolver.setLoadBalance(false);
        this.resolver.setRetries(1);
        this.resolver.setTimeout(timeoutPerServer.multipliedBy(Math.max(1, this.servers.size())));
        this.cache.setMaxEntries(CACHE_ENTRIES);
        this.cache.setMaxNCache((int) NEGATIVE_FOR.toSeconds());
    }

    /** @return the name servers it asks, in order */
    public @NonNull List<InetSocketAddress> servers() {
        return this.servers;
    }

    /** @return the answer to the question: from the cache when it holds all of it, else from the servers */
    public @NonNull Message answer(@NonNull Message query) {
        Record question = query.getQuestion();
        Message cached = question == null ? null : this.fromCache(query, question);
        if (cached != null) {
            return cached;
        }
        if (question == null || this.servers.isEmpty()) {
            return failed(query);
        }
        Message asked = Message.newQuery(Record.newRecord(question.getName(), question.getType(), DClass.IN));
        if (!this.inFlight.tryAcquire()) {
            BlastLog.distinctProblem("dns-forwards-full", 60_000L, new Object[] {"DNS: every forward of the local"
                + " networks waits on a name server; further questions answer SERVFAIL until one returns"});
            return failed(query);
        }
        Message answered;
        try {
            answered = this.resolver.send(asked);
        } catch (IOException silent) {
            BlastLog.distinctProblem("dns-forward-" + this.servers, 60_000L, new Object[] {"DNS: no name server of",
                this.servers, "answered -", silent.getMessage()});
            return failed(query);
        } finally {
            this.inFlight.release();
        }
        int rcode = answered.getRcode();
        if (rcode == Rcode.NOERROR || rcode == Rcode.NXDOMAIN) {
            this.cache.addMessage(answered);
        }
        Message reply = base(query);
        reply.getHeader().setRcode(rcode);
        for (int section : new int[] {Section.ANSWER, Section.AUTHORITY, Section.ADDITIONAL}) {
            for (Record record : answered.getSection(section)) {
                if (!(record instanceof OPTRecord)) {
                    reply.addRecord(record, section);
                }
            }
        }
        return finish(query, reply);
    }

    /** @return the whole answer the cache holds, positive or negative, following a chain of names; null when less */
    private @Nullable Message fromCache(@NonNull Message query, @NonNull Record question) {
        List<Record> answers = new ArrayList<>();
        Name name = question.getName();
        for (int step = 0; step < MAX_CHAIN; step++) {
            SetResponse found = this.cache.lookupRecords(name, question.getType(), Credibility.NORMAL);
            if (found.isSuccessful()) {
                for (RRset set : found.answers()) {
                    answers.addAll(set.rrs());
                }
                Message reply = base(query);
                for (Record record : answers) {
                    reply.addRecord(record, Section.ANSWER);
                }
                return finish(query, reply);
            }
            if (found.isNXDOMAIN() || found.isNXRRSET()) {
                Message reply = base(query);
                reply.getHeader().setRcode(found.isNXDOMAIN() ? Rcode.NXDOMAIN : Rcode.NOERROR);
                for (Record record : answers) {
                    reply.addRecord(record, Section.ANSWER);
                }
                return finish(query, reply);
            }
            if (!found.isCNAME()) {
                return null;
            }
            CNAMERecord alias = found.getCNAME();
            answers.add(alias);
            name = alias.getTarget();
        }
        return null;
    }

    /** @return the reply's head: the query's id and question, a recursive answer that is not authoritative */
    private static @NonNull Message base(@NonNull Message query) {
        Message reply = new Message(query.getHeader().getID());
        reply.getHeader().setFlag(Flags.QR);
        reply.getHeader().setFlag(Flags.RA);
        if (query.getHeader().getFlag(Flags.RD)) {
            reply.getHeader().setFlag(Flags.RD);
        }
        Record question = query.getQuestion();
        if (question != null) {
            reply.addRecord(question, Section.QUESTION);
        }
        return reply;
    }

    private static @NonNull Message failed(@NonNull Message query) {
        Message reply = base(query);
        reply.getHeader().setRcode(Rcode.SERVFAIL);
        return finish(query, reply);
    }

    private static @NonNull Message finish(@NonNull Message query, @NonNull Message reply) {
        if (query.getOPT() != null) {
            reply.addRecord(new OPTRecord(DnsResponder.EDNS_PAYLOAD, 0, 0), Section.ADDITIONAL);
        }
        return reply;
    }
}
