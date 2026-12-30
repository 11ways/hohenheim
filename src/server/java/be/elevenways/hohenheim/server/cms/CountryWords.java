package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.security.CountryRules;
import be.elevenways.hohenheim.server.security.CountryGate;
import be.elevenways.hohenheim.server.security.StoppedPackets;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * What the settings, the dashboard and the assistants' tools say of the rules about countries ({@link CountryGate}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class CountryWords {

    private CountryWords() {
    }

    private static @NonNull String name(CountryRules.@NonNull Rule rule) {
        return switch (rule) {
            case SSH -> "ssh";
            case REFUSED -> "refused";
        };
    }

    /** @return why a rule that is set closes nothing now, null for one that is not set or does its work */
    static @Nullable Microcopy notInForce(CountryGate.@NonNull State state, CountryRules.@NonNull Rule rule) {
        CountryGate.Problem problem = Objects.requireNonNull(state.rules().get(rule)).problem();
        return problem == null ? null : switch (problem) {
            case BLOCKING_OFF -> HohenheimMicrocopy.BAN.of("countries_blocking_off");
            case NOT_TAKEN -> HohenheimMicrocopy.BAN.of("countries_not_taken");
            case NO_FIREWALL -> HohenheimMicrocopy.BAN.of("countries_no_firewall");
            case NO_NETWORKS -> HohenheimMicrocopy.BAN.of("countries_" + name(rule) + "_no_networks");
            case TOO_OLD -> HohenheimMicrocopy.BAN.of("countries_" + name(rule) + "_too_old")
                .withArg("made", state.madeAt());
        };
    }

    /** @return how a rule stands, at its setting; null for one that is not set */
    static @Nullable Microcopy status(CountryRules.@NonNull Rule rule) {
        CountryGate.State state = CountryGate.INSTANCE.state();
        CountryGate.Standing standing = Objects.requireNonNull(state.rules().get(rule));
        Microcopy open = notInForce(state, rule);
        if (standing.countries() == 0 || open != null) {
            return open;
        }
        StoppedPackets stopped = standing.stopped();
        Microcopy said = HohenheimMicrocopy.BAN.of("countries_" + name(rule) + "_status"
                + (stopped == null ? "" : "_counted"))
            .withArg("networks", standing.networks()).withArg("made", state.madeAt());
        if (stopped != null) {
            said = said.withArg("packets", stopped.packets()).withArg("since", stopped.since());
        }
        if (rule == CountryRules.Rule.REFUSED && !state.kernel()) {
            return Microcopy.sentences(List.of(said, HohenheimMicrocopy.BAN.of("countries_refused_websites")));
        }
        return rule == CountryRules.Rule.REFUSED && CountryGate.answersDns()
            ? Microcopy.sentences(List.of(said, HohenheimMicrocopy.BAN.of("countries_refused_dns"))) : said;
    }
}
