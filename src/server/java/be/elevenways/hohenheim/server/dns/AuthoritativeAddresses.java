package be.elevenways.hohenheim.server.dns;

import be.elevenways.protoblast.common.time.Now;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.xbill.DNS.AAAARecord;
import org.xbill.DNS.ARecord;
import org.xbill.DNS.CNAMERecord;
import org.xbill.DNS.Flags;
import org.xbill.DNS.Message;
import org.xbill.DNS.Name;
import org.xbill.DNS.Rcode;
import org.xbill.DNS.Record;
import org.xbill.DNS.Section;
import org.xbill.DNS.TextParseException;
import org.xbill.DNS.Type;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

/**
 * What a name's OWN nameservers answer for its addresses: the zone holding it found by its parent's delegation
 * ({@link DelegationCheck#delegationOf}), then every delegated server asked with recursion off, an answer counted only
 * when it is authoritative.
 *
 * AIDEV-NOTE: never a cache. A recursive resolver keeps an old record for its TTL (the Feeny move of 2026-12-02: two
 * minutes after both nameservers answered the new address, the host's resolver still held the old one for 7200 s), so
 * a decision about where a name points NOW asks the servers that make that answer. The parent's servers are found by
 * walking down from the root servers (SystemDelegationLookup), never through the host's resolver. A CNAME is followed
 * to its target, at most {@link #MAX_ALIASES} times.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class AuthoritativeAddresses {

    /** The most aliases followed before a chain is taken as unsettled. */
    private static final int MAX_ALIASES = 8;

    /**
     * One nameserver's answer.
     *
     * @param server    the nameserver's name
     * @param addresses the name's addresses as it answers them, sorted (empty: it holds none, or the name is absent),
     *                  null when it gave no authoritative answer
     * @param alias     the name it answers is an alias of, null for none
     * @param absent    whether it answered that no such name exists (NXDOMAIN), rather than a name holding no address
     */
    public record Answer(@NonNull String server, @Nullable List<String> addresses, @Nullable String alias,
                         boolean absent) {

        /** @return the answer in words: the server, then what it answered */
        public @NonNull String line() {
            String said = this.addresses == null ? "no answer"
                : this.alias != null ? "an alias of " + this.alias
                : this.absent ? "no such name"
                : this.addresses.isEmpty() ? "no address" : String.join(", ", this.addresses);
            return this.server + ": " + said;
        }
    }

    /**
     * What the name's nameservers answered.
     *
     * @param zone       the zone holding the name, null when no delegation for it was found
     * @param answers    every delegated server's answer, in the parent's order
     * @param unanswered when no zone was found, what did not answer on the way, one line per level
     */
    public record Asked(@Nullable String zone, @NonNull List<Answer> answers, @NonNull List<String> unanswered) {

        /**
         * @return the one answer every delegated server gave, null when they differ or any of them gave none: what a
         *         caller may act on. A silent server settles nothing, since the CA may ask exactly that one.
         */
        public @Nullable Answer agreed() {
            Answer agreed = null;
            for (Answer answer : this.answers) {
                if (answer.addresses() == null) return null;
                if (agreed == null) {
                    agreed = answer;
                } else if (!agreed.addresses().equals(answer.addresses())
                        || !Objects.equals(agreed.alias(), answer.alias())) {
                    return null;
                }
            }
            return agreed;
        }

        /**
         * @return whether every delegated server answered that no such name exists: one fact, said once, never a line
         *         per server (rehearsal R17B N3: thirteen "no address" lines for a domain that does not exist)
         */
        public boolean absent() {
            return !this.answers.isEmpty() && this.answers.stream().allMatch(Answer::absent);
        }

        /** @return every server's answer in one line, what a refusal shows; without a zone, what did not answer */
        public @NonNull String said() {
            List<String> lines = new ArrayList<>();
            for (Answer answer : this.answers) lines.add(answer.line());
            if (!lines.isEmpty()) return String.join("; ", lines);
            return this.unanswered.isEmpty() ? "no zone holding it is delegated from the root servers"
                : "no nameserver of it could be asked: " + String.join("; ", this.unanswered);
        }
    }

    private AuthoritativeAddresses() {
    }

    /**
     * Asks the name's own nameservers where it points, following an alias every server agrees on, all of it within
     * {@link DelegationCheck#ASK_BUDGET}: a host whose DNS does not answer hears so in seconds, naming the level.
     *
     * @return the answers; for an alias, the answers about the name it ends at
     */
    public static @NonNull Asked of(@NonNull String hostname) {
        DelegationCheck delegations = new DelegationCheck(DelegationLookup.SEAM.require());
        Now.Deadline within = Now.deadline(DelegationCheck.ASK_BUDGET);
        Name name = nameOf(hostname);
        Asked asked = new Asked(null, List.of(), List.of());
        for (int hop = 0; name != null && hop <= MAX_ALIASES; hop++) {
            asked = askAbout(delegations, name, within);
            Answer agreed = asked.agreed();
            if (agreed == null || agreed.alias() == null) {
                return asked;
            }
            name = nameOf(agreed.alias());
        }
        return asked;
    }

    /**
     * Finds the zone holding the name (the nearest delegation at or above it) and asks each of its servers.
     *
     * AIDEV-NOTE: a level whose parent servers did not answer is passed over like one that delegates nothing: the
     * next level up has other parents. A name no level delegates (its parents silent or answering no such name) holds
     * no zone, which the pre-check reads as a name that does not resolve. Once the question's time is spent no level
     * above is tried: the unanswered lines say which level ran out.
     */
    private static @NonNull Asked askAbout(@NonNull DelegationCheck delegations, @NonNull Name name,
                                           Now.@NonNull Deadline within) {
        Name candidate = name;
        List<String> unanswered = new ArrayList<>();
        while (candidate.labels() > 1 && !within.passed()) {
            Map<String, List<InetSocketAddress>> servers = delegations.delegationOf(candidate, unanswered, within);
            if (servers != null && !servers.isEmpty()) {
                List<Answer> answers = new ArrayList<>();
                for (Map.Entry<String, List<InetSocketAddress>> server : servers.entrySet()) {
                    List<InetSocketAddress> addresses = server.getValue().isEmpty()
                        ? delegations.addressesOf(server.getKey(), within) : server.getValue();
                    answers.add(answerOf(server.getKey(), addresses, name, within));
                }
                return new Asked(plain(candidate), List.copyOf(answers), List.of());
            }
            candidate = new Name(candidate, 1);
        }
        if (unanswered.isEmpty() && within.passed()) {
            unanswered.add(plain(candidate) + ": not asked in time");
        }
        return new Asked(null, List.of(), List.copyOf(unanswered));
    }

    /** @return the first authoritative answer one of the server's addresses gives for the name's A and AAAA */
    private static @NonNull Answer answerOf(@NonNull String server, @NonNull List<InetSocketAddress> addresses,
                                            @NonNull Name name, Now.@NonNull Deadline within) {
        for (InetSocketAddress address : addresses) {
            Message v4 = DelegationCheck.query(address, name, Type.A, within);
            Message v6 = v4 == null || !authoritative(v4) ? null
                : DelegationCheck.query(address, name, Type.AAAA, within);
            if (v6 == null || !authoritative(v6)) {
                continue;
            }
            TreeSet<String> found = new TreeSet<>();
            String alias = null;
            for (Message response : List.of(v4, v6)) {
                for (Record record : response.getSection(Section.ANSWER)) {
                    if (record instanceof CNAMERecord cname && record.getName().equals(name)) {
                        alias = plain(cname.getTarget());
                    } else if (record instanceof ARecord a && record.getName().equals(name)) {
                        found.add(a.getAddress().getHostAddress());
                    } else if (record instanceof AAAARecord aaaa && record.getName().equals(name)) {
                        found.add(aaaa.getAddress().getHostAddress());
                    }
                }
            }
            boolean absent = found.isEmpty() && alias == null && v4.getRcode() == Rcode.NXDOMAIN;
            return new Answer(server, List.copyOf(found), alias, absent);
        }
        return new Answer(server, null, null, false);
    }

    private static boolean authoritative(@NonNull Message response) {
        return response.getHeader().getFlag(Flags.AA);
    }

    private static @Nullable Name nameOf(@NonNull String hostname) {
        String trimmed = hostname.trim().toLowerCase(Locale.ROOT);
        try {
            return Name.fromString(trimmed.endsWith(".") ? trimmed : trimmed + ".");
        } catch (TextParseException invalid) {
            return null;
        }
    }

    private static @NonNull String plain(@NonNull Name name) {
        return name.toString(true).toLowerCase(Locale.ROOT);
    }
}
