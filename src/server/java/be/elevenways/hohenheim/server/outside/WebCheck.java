package be.elevenways.hohenheim.server.outside;

import be.elevenways.protoblast.common.http.HttpMethod;
import be.elevenways.hohenheim.server.proxy.AskProofs;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.server.net.BodySink;
import be.elevenways.zenit.server.net.FetchFailure;
import be.elevenways.zenit.server.net.FetchOutcome;
import be.elevenways.zenit.server.net.FetchRequest;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import be.elevenways.hohenheim.server.dns.DnsZoneSnapshot;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.xbill.DNS.AAAARecord;
import org.xbill.DNS.ARecord;
import org.xbill.DNS.Name;
import org.xbill.DNS.Record;
import org.xbill.DNS.TextParseException;
import org.xbill.DNS.Type;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A web address: the name resolved over one family, the certificate served for it checked, one request of its path,
 * redirects not followed; any status below 500 answers unless one status was asked for, and a word, when given, must
 * be in the start of the page.
 *
 * AIDEV-NOTE: the body is read up to {@link #WORD_WINDOW} and no further (the sink ends the fetch there), so a large
 * page costs that much; a word past it reads as missing. A family the name has no address of is not asked over. An
 * address whose server declares its public addresses POINTS ELSEWHERE when none of them is among the family's
 * answer: nothing is fetched then, since whatever answers there is not that server. A server asking itself only
 * needs the name to resolve: it dials its own listener, so where the name points is the outside askers' to say.
 * Where the asking server serves the name's zone itself, the zone's own records say where an own address points, so
 * a record just repointed is seen at once, never only once a resolver forgot the old answer. An ask of an own address
 * of the cluster carries the round's proof (AskProofs), so the proxy that serves it counts and logs no visit; someone
 * else's address never gets one.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class WebCheck implements CheckKind {

    /** How much of a page is read for its word. */
    static final int WORD_WINDOW = 64 * 1024;

    WebCheck() {
    }

    @Override
    public @NonNull String token() {
        return "web";
    }

    @Override
    public @NonNull Microcopy label() {
        return HohenheimMicrocopy.OUTSIDE_CHECK.of("kind_web");
    }

    @Override
    public boolean perFamily() {
        return true;
    }

    @Override
    public boolean askedByOwnerOnly() {
        return false;
    }

    @Override
    public @NonNull CheckAnswer ask(@NonNull CheckTarget target, @Nullable CheckFamily family,
                                    @NonNull CheckAsker asker) {
        String url = target.address();
        if (url == null) {
            return CheckAnswer.NOT_ASKED;
        }
        boolean self = asker.asksItself(target);
        CheckAnswer pointed = pointed(target, family, self);
        if (pointed != null) {
            return pointed;
        }
        OutboundUrlGuard guard = self ? asker.selfGuard() : asker.guard(family, "http", "https");
        FetchRequest request = new FetchRequest(methodOf(target), url, Map.of(), null);
        if (target.headerName() != null && target.headerValue() != null) {
            request = request.withHeader(target.headerName(), target.headerValue());
        }
        String proof = asker.proofFor(target);
        if (proof != null) {
            request = request.withHeader(AskProofs.HEADER, proof);
        }
        Start start = new Start(target.word() != null);
        Now.Stopwatch watch = Now.stopwatch();
        FetchOutcome outcome;
        try {
            outcome = asker.fetcher(guard, self).fetch(request, start);
        } catch (Enough enough) {
            outcome = null;
        } catch (IOException | IllegalArgumentException unsendable) {
            return new CheckAnswer.Failed(CheckFailure.NO_ANSWER, null);
        }
        long micros = watch.realNanos() / 1000;
        int status;
        Instant certificateEnds = null;
        switch (outcome) {
            case null -> status = start.status;
            case FetchOutcome.Fetched fetched -> {
                status = fetched.status();
                certificateEnds = fetched.certificateEnds();
            }
            case FetchOutcome.Redirected redirected -> status = redirected.status();
            case FetchOutcome.Refused refused -> {
                return OutboundUrlGuard.RefusalKind.of(refused.problem()) == OutboundUrlGuard.RefusalKind.POLICY
                    ? CheckAnswer.REFUSED : new CheckAnswer.Failed(CheckFailure.NO_NAME, null);
            }
            case FetchOutcome.Failed failed -> {
                return new CheckAnswer.Failed(failed.kind() == FetchFailure.TLS ? CheckFailure.CERTIFICATE
                    : failed.kind() == FetchFailure.DNS ? CheckFailure.NO_NAME : CheckFailure.NO_ANSWER, null);
            }
        }
        return judged(target, status, start.text(), micros, certificateEnds);
    }

    /** @return what the status and the start of the page say, as the target asked */
    private static @NonNull CheckAnswer judged(@NonNull CheckTarget target, int status, @NonNull String page,
                                               long micros, @Nullable Instant certificateEnds) {
        Integer expected = target.expectedStatus();
        if (expected != null && status != expected) {
            return new CheckAnswer.Failed(CheckFailure.WRONG_STATUS, String.valueOf(status));
        }
        if (expected == null && status >= 500) {
            return new CheckAnswer.Failed(CheckFailure.ERROR_STATUS, String.valueOf(status));
        }
        String word = target.word();
        if (word != null && !word.isBlank()
                && !page.toLowerCase(Locale.ROOT).contains(word.toLowerCase(Locale.ROOT))) {
            return new CheckAnswer.Failed(CheckFailure.WORD_MISSING, null);
        }
        return new CheckAnswer.Answered(status, micros, certificateEnds);
    }

    /**
     * @return "no name", "not asked" (no address of the family) or "points elsewhere" when the name says so before
     *         anything is fetched; null to fetch. A server asking itself resolves every family, as a visitor's
     *         resolver would.
     */
    private static @Nullable CheckAnswer pointed(@NonNull CheckTarget target, @Nullable CheckFamily family,
                                                 boolean self) {
        String host = hostOf(target.address());
        if (host == null) {
            return null;
        }
        CheckAsker.Named named = CheckAsker.named(host, self ? null : family);
        if (named.answer() != null || self) {
            return named.answer();
        }
        InetAddress[] served = target.siteId() == null ? null : served(host, family);
        InetAddress[] pointsTo = served != null ? served : named.addresses();
        // Compared as addresses, never as text: "2001:db8::20" and "2001:db8:0:0:0:0:0:20" are one address.
        List<InetAddress> declared = new ArrayList<>();
        for (String address : target.ownerAddresses()) {
            InetAddress owned = literal(address);
            if (family == null || family.admits(owned)) {
                declared.add(owned);
            }
        }
        if (declared.isEmpty()) {
            return null;
        }
        List<String> answered = new ArrayList<>();
        for (InetAddress address : pointsTo) {
            if (declared.contains(address)) {
                return null;
            }
            answered.add(address.getHostAddress());
        }
        return new CheckAnswer.Failed(CheckFailure.POINTS_ELSEWHERE, String.join(", ", answered));
    }

    /**
     * @return the addresses of the family (every family for none) the zone this server serves holds for the name, as
     *         the zone's own records say; null where this server serves no zone of it or the zone holds none of them
     */
    private static InetAddress @Nullable [] served(@NonNull String host, @Nullable CheckFamily family) {
        DnsZoneSnapshot zone = DnsZoneStore.INSTANCE.findServingZoneFor(host);
        if (zone == null) {
            return null;
        }
        Name name;
        try {
            name = Name.fromString(host.endsWith(".") ? host : host + ".");
        } catch (TextParseException unreadable) {
            return null;
        }
        List<InetAddress> held = new ArrayList<>();
        for (int type : new int[] {Type.A, Type.AAAA}) {
            List<Record> records = zone.getRrset(name, type);
            for (Record record : records == null ? List.<Record>of() : records) {
                InetAddress address = record instanceof ARecord a ? a.getAddress()
                    : record instanceof AAAARecord aaaa ? aaaa.getAddress() : null;
                if (address != null && (family == null || family.admits(address))) {
                    held.add(address);
                }
            }
        }
        return held.isEmpty() ? null : held.toArray(new InetAddress[0]);
    }

    /** @return the address of a literal this server's own host row declares */
    private static @NonNull InetAddress literal(@NonNull String address) {
        try {
            return InetAddress.ofLiteral(address);
        } catch (IllegalArgumentException unreadable) {
            return InetAddress.getLoopbackAddress();
        }
    }

    /** @return the host of a web address, null for one that has none */
    public static @Nullable String hostOf(@Nullable String url) {
        if (url == null) {
            return null;
        }
        try {
            String host = URI.create(url).getHost();
            return host == null ? null : host.startsWith("[") ? host.substring(1, host.length() - 1) : host;
        } catch (IllegalArgumentException unreadable) {
            return null;
        }
    }

    private static @NonNull HttpMethod methodOf(@NonNull CheckTarget target) {
        String method = target.method();
        if (method == null) {
            return HttpMethod.GET;
        }
        return switch (method.toUpperCase(Locale.ROOT)) {
            case "HEAD" -> HttpMethod.HEAD;
            case "POST" -> HttpMethod.POST;
            default -> HttpMethod.GET;
        };
    }

    /** Ends a fetch once the start of the page was read. */
    private static final class Enough extends IOException {
        Enough() {
            super("enough of the page was read");
        }
    }

    /** Keeps the status and the start of the page, and ends the fetch past it. */
    private static final class Start implements BodySink {

        private final boolean reads;
        private final ByteArrayOutputStream kept = new ByteArrayOutputStream();
        private int status;

        Start(boolean reads) {
            this.reads = reads;
        }

        @Override
        public boolean accepts(int status, @NonNull Map<String, List<String>> headers) {
            this.status = status;
            return this.reads;
        }

        @Override
        public void write(byte @NonNull [] bytes, int offset, int length) throws IOException {
            int room = WORD_WINDOW - this.kept.size();
            this.kept.write(bytes, offset, Math.min(room, length));
            if (length >= room) {
                throw new Enough();
            }
        }

        @NonNull String text() {
            return this.kept.toString(StandardCharsets.UTF_8);
        }
    }
}
