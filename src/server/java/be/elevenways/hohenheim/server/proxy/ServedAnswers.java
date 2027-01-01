package be.elevenways.hohenheim.server.proxy;

import be.elevenways.hohenheim.server.proxy.signal.RequestSignal.Answer;
import be.elevenways.hohenheim.server.proxy.signal.Asked;
import be.elevenways.hohenheim.server.proxy.signal.AskedBefore;
import be.elevenways.hohenheim.server.proxy.signal.RequestSignals;
import be.elevenways.hohenheim.server.security.AnsweredVisitors;
import be.elevenways.hohenheim.server.security.HohenheimSecurity;
import be.elevenways.hohenheim.server.security.SharedReports;
import be.elevenways.hohenheim.server.security.ThreatScorer;
import be.elevenways.hohenheim.server.traffic.StoppedVisitors;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.server.security.SecurityEvents;
import be.elevenways.zenit.server.security.SignedPathTokens;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.AttachmentKey;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * What a visitor's request earns once it is answered: what the site's app says of it itself ({@link AppWord}) and a
 * signal it set off are security events, a good answer the site gave to a request no signal watched forgives what a
 * good answer may forgive (never a signal's own points), and everything else counts for nothing.
 *
 * AIDEV-NOTE: judged at the exchange's completion, never at the route's choice. Forgiving there gave a password guesser
 * two points back for every guess, before the site had refused it. What each unusual answer is worth:
 * a HEAD counts as the GET it stands for; a WebSocket (101) forgives nothing; a stream forgives once, when it ends; a
 * request whose visitor left before any answer began counts for nothing (Undertow's status then reads 200 while nobody
 * answered); one broken off during the answer forgives nothing, while a signal stands, since the site's status is known.
 * Of Hohenheim's own answers, the not-found page and an access refusal feed the signals as the site's would, because
 * the visitor asked the same thing; a redirect, a sign-in page and an error page say nothing about the visitor; none of
 * them forgives.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class ServedAnswers {

    /** Set once the request passed every gate and went to the site, so the answer is the site's. */
    private static final AttachmentKey<Boolean> REACHED_SITE = AttachmentKey.create(Boolean.class);

    /** Set once the request was reported against its visitor, for the count that follows ({@link ProxyTraffic}). */
    private static final AttachmentKey<Boolean> ATTACK = AttachmentKey.create(Boolean.class);

    /** The answers that refuse what was asked, whoever gives them; a 401 only asks the visitor to sign in. */
    private static final Set<Integer> REFUSALS = Set.of(403, 404, 405, 410);

    private ServedAnswers() {
    }

    /** Marks that the request went to the site itself, so what it is answered from here on is the site's word. */
    static void reachedSite(@NonNull HttpServerExchange exchange) {
        exchange.putAttachment(REACHED_SITE, Boolean.TRUE);
    }

    /** @return whether the answered request was reported against its visitor: by a signal, or by the app itself */
    static boolean isAttack(@NonNull HttpServerExchange exchange) {
        return exchange.getAttachment(ATTACK) != null;
    }

    /**
     * Judges the exchange once it is answered; never asked for a visitor whose address is this installation's own, nor
     * at an address that counts nothing for now ({@link VisitorLimit#countsNothing}).
     *
     * @param served whether a site serves the hostname: an answer to a name nobody serves never forgives
     */
    static void judgeWhenAnswered(@NonNull HttpServerExchange exchange, @NonNull String hostname,
                                  @NonNull String clientIp, boolean served) {
        // Read now: strip_path rewrites the exchange's path before it completes.
        RequestPath asked = RequestPath.of(exchange);
        if (asked == null) {
            return;
        }
        Asked question = Asked.of(exchange, asked.canonical(), asked.raw(), clientIp);
        exchange.addExchangeCompleteListener((completed, next) -> {
            try {
                answered(completed, question, asked, hostname, clientIp, served);
            } catch (RuntimeException failure) {
                Blast.log("SiteDispatcher: judging an answer failed -", failure.getMessage());
            } finally {
                next.proceed();
            }
        });
    }

    private static void answered(@NonNull HttpServerExchange exchange, @NonNull Asked question,
                                 @NonNull RequestPath asked, @NonNull String hostname, @NonNull String clientIp,
                                 boolean served) {
        if (!exchange.isResponseStarted()) {
            return;
        }
        int status = exchange.getStatusCode();
        boolean bySite = exchange.getAttachment(REACHED_SITE) != null;
        boolean good = (status >= 200 && status < 300) || status == 304;
        boolean gaveIt = good && served && bySite && exchange.isResponseComplete() && exchange.getConnection().isOpen();
        // Before any signal: what it was answered is kept whatever our own rules make of the request.
        if (gaveIt) {
            AnsweredVisitors.INSTANCE.served(clientIp);
        } else if (!served || REFUSALS.contains(status)) {
            AnsweredVisitors.INSTANCE.refused(clientIp, hostname, asked.canonical());
        }
        String told = AppWord.eventType(exchange);
        if (told != null) {
            report(exchange, told, AppWord.SIGNAL.toString(), status, asked, hostname, clientIp);
            return;
        }
        Answer answer = new Answer(status, exchange.getResponseHeaders(),
            !bySite && (status == 401 || status == 403));
        RequestSignals.Judged judged = RequestSignals.judge(question, answer,
            HohenheimSecurity.scorer()::weightOf, AskedBefore.INSTANCE);
        if (judged == null) {
            if (gaveIt) {
                HohenheimSecurity.scorer().recordHit(clientIp);
            }
            return;
        }
        String type = judged.outcome().eventType();
        if (type != null) {
            report(exchange, type, judged.signal().id().toString(), status, asked, hostname, clientIp);
        }
    }

    private static void report(@NonNull HttpServerExchange exchange, @NonNull String type, @NonNull String signal,
                               int status, @NonNull RequestPath asked, @NonNull String hostname,
                               @NonNull String clientIp) {
        exchange.putAttachment(ATTACK, Boolean.TRUE);
        Map<String, String> detail = new LinkedHashMap<>();
        detail.put(ThreatScorer.SITE_DETAIL, hostname);
        detail.put("path", SignedPathTokens.redactAnyPath(asked.raw()));
        detail.put("status", String.valueOf(status));
        detail.put(SharedReports.SIGNAL_DETAIL, signal);
        SecurityEvents.report(type, clientIp, detail);
        StoppedVisitors.atSite(clientIp, exchange.getRequestMethod().toString(), detail.get("path"));
    }
}
