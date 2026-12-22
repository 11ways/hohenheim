package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.server.security.VisitorFacts;
import be.elevenways.spamservice.client.Reputation;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Puts what a spam service would say of a visitor's address in place, as its answer does.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class KnownVisitors {

    private KnownVisitors() {
    }

    /** A crawler its operator's addresses verify, in the hosting network crawlers sit in. */
    static void verified(String ip, String name) {
        VisitorFacts.INSTANCE.learn(ip, answer(ip, name, true, "US", true));
    }

    static void hosting(String ip) {
        VisitorFacts.INSTANCE.learn(ip, answer(ip, null, true, "US", true));
    }

    /** Somebody at home in a country. */
    static void living(String ip, String country) {
        VisitorFacts.INSTANCE.learn(ip, answer(ip, null, false, country, true));
    }

    /** What a spam service from before verified crawlers says of a hosting network. */
    static void hostingToldByAnOldService(String ip) {
        VisitorFacts.INSTANCE.learn(ip, answer(ip, null, true, "US", false));
    }

    static void forget() {
        VisitorFacts.INSTANCE.forgetAll();
    }

    private static Reputation answer(String ip, @Nullable String agent, boolean hosting, String country,
                                     boolean verifiesCrawlers) {
        Map<String, Object> datasets = new LinkedHashMap<>();
        datasets.put("location", Map.of("iso", country));
        if (verifiesCrawlers) {
            datasets.put("agent", agent == null ? null : Map.of("key", agent.toLowerCase(), "name", agent));
        }
        return new Reputation(ip, new Reputation.RiskFlags(false, false, false, hosting, false, false, false), datasets,
            Map.of(), Map.of(), 7);
    }
}
