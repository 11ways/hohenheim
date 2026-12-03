package be.elevenways.hohenheim.server.dns;

import be.elevenways.hohenheim.dns.DelegationVerdict;
import be.elevenways.protoblast.common.time.Now;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.xbill.DNS.AAAARecord;
import org.xbill.DNS.ARecord;
import org.xbill.DNS.DClass;
import org.xbill.DNS.Flags;
import org.xbill.DNS.Message;
import org.xbill.DNS.NSRecord;
import org.xbill.DNS.Name;
import org.xbill.DNS.Rcode;
import org.xbill.DNS.Record;
import org.xbill.DNS.SOARecord;
import org.xbill.DNS.Section;
import org.xbill.DNS.SimpleResolver;
import org.xbill.DNS.Type;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

/**
 * Judges one primary zone's delegation the way a resolver experiences it: the parent's NS
 * RRset and glue (recursion off), compared with the apex NS names we serve, then every
 * delegated server asked for the zone SOA and its serial compared with ours.
 */
public final class DelegationCheck {

    private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(5);

    /**
     * The time one question about a name has in all (the walk from the root servers, every level tried and every
     * nameserver asked): a host whose DNS is blocked answers within it, naming the level that did not answer.
     */
    public static final Duration ASK_BUDGET = Duration.ofSeconds(6);

    /** The time one zone's health check has in all: long enough that each of its servers is asked once. */
    private static final Duration CHECK_BUDGET = Duration.ofSeconds(60);

    private final DelegationLookup lookup;

    public DelegationCheck(@NonNull DelegationLookup lookup) {
        this.lookup = lookup;
    }

    /** One observation: a verdict about one subject (a nameserver name, or the zone itself). */
    public record Finding(@NonNull DelegationVerdict verdict, @NonNull String subject) {

        /** The stored line shape: {@code token subject}. */
        public @NonNull String line() {
            return this.verdict.token() + " " + this.subject;
        }

        /**
         * The reader of {@link #line()}, beside its writer so the two cannot drift.
         *
         * @return the finding a stored detail line carries, or null for a line whose first
         *         word this build does not declare (never a guess about what it meant)
         */
        public static @Nullable Finding parse(@NonNull String line) {
            String trimmed = line.trim();
            int space = trimmed.indexOf(' ');
            String token = space < 0 ? trimmed : trimmed.substring(0, space);
            DelegationVerdict verdict = DelegationVerdict.forToken(token);
            if (verdict == null) {
                return null;
            }
            return new Finding(verdict, space < 0 ? "" : trimmed.substring(space + 1).trim());
        }
    }

    /** The worst verdict plus every finding behind it; a clean check carries no findings. */
    public record Report(@NonNull DelegationVerdict verdict, @NonNull List<Finding> findings) {

        /** @return the findings as lines, or null when there are none */
        public @Nullable String detail() {
            if (this.findings.isEmpty()) {
                return null;
            }
            StringBuilder text = new StringBuilder();
            for (Finding finding : this.findings) {
                if (!text.isEmpty()) {
                    text.append('\n');
                }
                text.append(finding.line());
            }
            return text.toString();
        }

        /** @return this report plus the extra findings, the verdict re-derived as the worst of all */
        public @NonNull Report with(@NonNull List<Finding> extra) {
            if (extra.isEmpty()) {
                return this;
            }
            List<Finding> all = new ArrayList<>(this.findings);
            all.addAll(extra);
            return report(all);
        }
    }

    /**
     * @param origin     the zone
     * @param ourNs      the apex NS names this primary serves, lowercase without trailing dot
     * @param ourSerial  the serial this primary serves
     */
    public @NonNull Report check(@NonNull Name origin, @NonNull List<String> ourNs, long ourSerial) {
        List<Finding> findings = new ArrayList<>();
        Now.Deadline within = Now.deadline(CHECK_BUDGET);

        Map<String, List<InetSocketAddress>> delegated = delegationOf(origin, new ArrayList<>(), within);
        if (delegated == null) {
            return report(findings, new Finding(DelegationVerdict.PARENT_UNREACHABLE, plain(origin)));
        }
        if (delegated.isEmpty()) {
            return report(findings, new Finding(DelegationVerdict.NOT_DELEGATED, plain(origin)));
        }

        TreeSet<String> ours = new TreeSet<>();
        for (String name : ourNs) {
            ours.add(name.toLowerCase(Locale.ROOT));
        }
        for (String name : ours) {
            if (!delegated.containsKey(name)) {
                findings.add(new Finding(DelegationVerdict.LISTED_NOT_DELEGATED, name));
            }
        }
        for (Map.Entry<String, List<InetSocketAddress>> entry : delegated.entrySet()) {
            String name = entry.getKey();
            if (!ours.contains(name)) {
                findings.add(new Finding(DelegationVerdict.DELEGATED_NOT_LISTED, name));
            }
            List<InetSocketAddress> addresses = entry.getValue();
            boolean inBailiwick = isInBailiwick(name, origin);
            if (addresses.isEmpty()) {
                if (inBailiwick) {
                    findings.add(new Finding(DelegationVerdict.MISSING_GLUE, name));
                }
                addresses = addressesOf(name, within);
            }
            Long served = null;
            for (InetSocketAddress address : addresses) {
                served = authoritativeSerial(address, origin, within);
                if (served != null) {
                    break;
                }
            }
            if (served == null) {
                findings.add(new Finding(DelegationVerdict.NS_UNREACHABLE, name));
            }
            else if (!DnsSoaProbe.serialReached(served, ourSerial)) {
                findings.add(new Finding(DelegationVerdict.NS_STALE_SERIAL,
                    name + " serial " + served + " < " + ourSerial));
            }
        }
        return report(findings);
    }

    private static @NonNull Report report(@NonNull List<Finding> findings, Finding... extra) {
        for (Finding finding : extra) {
            findings.add(finding);
        }
        DelegationVerdict worst = DelegationVerdict.MATCHES;
        for (Finding finding : findings) {
            worst = worst.worseOf(finding.verdict());
        }
        return new Report(worst, List.copyOf(findings));
    }

    /**
     * The zone's delegation as its PARENT's servers hand it out, recursion off: each delegated nameserver by its name,
     * with the glue addresses the referral carried (empty for a name that came without glue).
     *
     * @param unanswered receives a line naming what did not answer, when nothing did
     * @param within     the time the whole question has left; no server is asked once it is spent
     * @return the delegated servers, empty when the parent delegates nothing at that name, or null when no parent
     *         server answered
     */
    @Nullable Map<String, List<InetSocketAddress>> delegationOf(@NonNull Name origin, @NonNull List<String> unanswered,
                                                                Now.@NonNull Deadline within) {
        List<InetSocketAddress> parents;
        try {
            parents = this.lookup.parentNameservers(origin, within);
        }
        catch (Exception e) {
            unanswered.add(plain(origin) + ": "
                + Objects.requireNonNullElse(e.getMessage(), e.getClass().getSimpleName()));
            return null;
        }
        Message referral = null;
        List<String> silent = new ArrayList<>();
        for (InetSocketAddress parent : parents) {
            if (within.passed()) {
                break;
            }
            referral = query(parent, origin, Type.NS, within);
            if (referral != null) {
                break;
            }
            silent.add(parent.getAddress().getHostAddress());
        }
        if (referral == null) {
            unanswered.add(plain(origin) + ": " + (parents.isEmpty() ? "no server above it was found"
                : "the servers above it did not answer" + (within.passed() ? " in time" : "")
                    + (silent.isEmpty() ? "" : " (" + String.join(", ", silent) + ")")));
            return null;
        }
        // The parent answers a delegation as a referral (AUTHORITY) or, when it also hosts
        // the child, authoritatively (ANSWER); glue rides ADDITIONAL either way.
        Map<String, List<InetSocketAddress>> delegated = new LinkedHashMap<>();
        for (int section : new int[] {Section.ANSWER, Section.AUTHORITY}) {
            for (Record record : referral.getSection(section)) {
                if (record instanceof NSRecord ns && record.getName().equals(origin)) {
                    delegated.computeIfAbsent(plain(ns.getTarget()), k -> new ArrayList<>());
                }
            }
        }
        for (Record record : referral.getSection(Section.ADDITIONAL)) {
            List<InetSocketAddress> glue = delegated.get(plain(record.getName()));
            if (glue == null) {
                continue;
            }
            if (record instanceof ARecord a) {
                glue.add(new InetSocketAddress(a.getAddress(), this.lookup.nameserverPort()));
            }
            else if (record instanceof AAAARecord aaaa) {
                glue.add(new InetSocketAddress(aaaa.getAddress(), this.lookup.nameserverPort()));
            }
        }
        return delegated;
    }

    /** @return the addresses a delegated nameserver without glue resolves to, empty when it resolves to none */
    @NonNull List<InetSocketAddress> addressesOf(@NonNull String nameserver, Now.@NonNull Deadline within) {
        if (within.passed()) {
            return List.of();
        }
        try {
            return this.lookup.addressesOf(Name.fromString(nameserver + "."), within);
        }
        catch (Exception e) {
            return List.of();
        }
    }

    /** @return the SOA serial the server answers AUTHORITATIVELY, or null for anything else */
    private static @Nullable Long authoritativeSerial(@NonNull InetSocketAddress server, @NonNull Name origin,
                                                      Now.@NonNull Deadline within) {
        Message response = query(server, origin, Type.SOA, within);
        if (response == null || !response.getHeader().getFlag(Flags.AA)) {
            return null;
        }
        for (Record record : response.getSection(Section.ANSWER)) {
            if (record instanceof SOARecord soa && soa.getName().equals(origin)) {
                return soa.getSerial();
            }
        }
        return null;
    }

    /**
     * A non-recursive query, waiting at most what the question has left.
     *
     * @return the response; null on transport failure, a server error rcode, or a question whose time is spent
     */
    static @Nullable Message query(@NonNull InetSocketAddress server, @NonNull Name name, int type,
                                   Now.@NonNull Deadline within) {
        if (within.passed()) {
            return null;
        }
        try {
            SimpleResolver resolver = new SimpleResolver(server);
            Duration left = within.callBudget();
            resolver.setTimeout(left.compareTo(QUERY_TIMEOUT) < 0 ? left : QUERY_TIMEOUT);
            Message query = Message.newQuery(Record.newRecord(name, type, DClass.IN));
            query.getHeader().unsetFlag(Flags.RD);
            Message response = resolver.send(query);
            int rcode = response.getRcode();
            if (rcode != Rcode.NOERROR && rcode != Rcode.NXDOMAIN) {
                return null;
            }
            return response;
        }
        catch (Exception e) {
            return null;
        }
    }

    private static boolean isInBailiwick(@NonNull String nameserver, @NonNull Name origin) {
        try {
            return Name.fromString(nameserver + ".").subdomain(origin);
        }
        catch (Exception e) {
            return false;
        }
    }

    private static @NonNull String plain(@NonNull Name name) {
        return name.toString(true).toLowerCase(Locale.ROOT);
    }
}
