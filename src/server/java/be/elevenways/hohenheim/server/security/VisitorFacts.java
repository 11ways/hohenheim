package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.spamservice.client.Reputation;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * What the spam service's public lists say of the visitors seen lately, by actor (an IPv4 address or an IPv6 /64): the
 * crawler one is verified as, its network's kind and its country. Read with one map read, written by the background
 * look-up ({@link ReputationBanPolicy}).
 *
 * AIDEV-NOTE: a fact only ever changes a limit or spares a verified crawler; none is a reason to refuse or ban. An
 * actor without one (not looked up yet, no answer, no spam service) is an ordinary visitor.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class VisitorFacts {

    public static final VisitorFacts INSTANCE = new VisitorFacts();

    static final int MAX_ACTORS = 20_000;

    /**
     * What is known of one actor.
     *
     * @param agent   the crawler its operator's own published addresses or network verify it as
     * @param country its two-letter country code in upper case
     */
    public record Facts(Reputation.@Nullable Agent agent, Reputation.@NonNull RiskFlags risks,
                        @Nullable String country) {

        /** @return whether its network is one that programs run in: hosting, VPN, Tor, a proxy or a listed one */
        public boolean watched() {
            return this.risks.hosting() || this.risks.colocation() || this.risks.vpn() || this.risks.tor()
                || this.risks.proxy() || this.risks.riskyAsn() || this.risks.bot();
        }

        /**
         * AIDEV-NOTE: a network that is only on a list of risky ones is told as nothing: whole consumer providers are on
         * it, so "hosting" would be said of people at home.
         *
         * @return the one thing worth saying of the visitor, in words; null for a visitor there is nothing to say of
         */
        public @Nullable Microcopy inWords() {
            if (this.agent != null) {
                return HohenheimMicrocopy.TRAFFIC_SCREEN.of("visitor_verified").withArg("name", this.agent.name());
            }
            String key = this.risks.tor() ? "visitor_tor" : this.risks.vpn() ? "visitor_vpn"
                : this.risks.hosting() || this.risks.colocation() || this.risks.bot() ? "visitor_hosting"
                : this.risks.proxy() ? "visitor_proxy" : null;
            return key == null ? null : HohenheimMicrocopy.TRAFFIC_SCREEN.of(key);
        }
    }

    private final ConcurrentHashMap<String, Facts> known = new ConcurrentHashMap<>();
    /** The actors in the order they were first seen: the oldest goes when the map is full. */
    private final Queue<String> order = new ConcurrentLinkedQueue<>();

    VisitorFacts() {
    }

    /**
     * @param ip an address, or an IPv6 /64 as a ban stores it
     * @return what is known of its actor, null for nothing
     */
    public @Nullable Facts of(@Nullable String ip) {
        String actor = ip == null ? null : BanService.normalizeBanTarget(ip);
        return actor == null ? null : this.known.get(actor);
    }

    /** @return whether the address is a verified crawler's; false while that is not known */
    public boolean isVerifiedAgent(@Nullable String ip) {
        Facts facts = this.of(ip);
        return facts != null && facts.agent() != null;
    }

    /**
     * Keeps what an answered look-up said. A service that verifies no crawlers (one from before that) teaches nothing:
     * a search engine it calls a hosting network would meet a limit it must not.
     */
    public void learn(@NonNull String ip, @NonNull Reputation answer) {
        String actor = ProtectedVisitors.keyOf(ip);
        if (actor == null || !answer.tellsAgents()) {
            return;
        }
        String country = answer.country();
        if (this.known.put(actor, new Facts(answer.agent(), answer.risks(),
                country == null ? null : BlastString.upper(country))) == null) {
            this.order.add(actor);
            while (this.known.size() > MAX_ACTORS) {
                String oldest = this.order.poll();
                if (oldest == null) {
                    return;
                }
                this.known.remove(oldest);
            }
        }
    }

    /** Forgets every actor, so a test leaves nothing known behind. */
    public void forgetAll() {
        this.known.clear();
        this.order.clear();
    }
}
