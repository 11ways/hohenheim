package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.security.ListedNetworks;
import be.elevenways.hohenheim.server.security.StoppedPackets;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.widget.common.WidgetInstance;
import be.elevenways.zenit.widget.common.WidgetTree;
import be.elevenways.zenit.widget.common.builtin.CardWidget;
import be.elevenways.zenit.widget.common.builtin.FactListWidget;
import be.elevenways.zenit.widget.common.data.WidgetFact;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What the panel and the assistants' tools say of the networks run by criminals ({@link ListedNetworks}): of the list,
 * and of one address in it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ListedWords {

    private ListedWords() {
    }

    /** @return that the address lies in a listed network and whether it is refused, null for an address in none */
    public static @Nullable Microcopy of(@Nullable String ip) {
        ListedNetworks.Found found = ip == null ? null : ListedNetworks.INSTANCE.find(ip);
        if (found == null) {
            return null;
        }
        Microcopy said = HohenheimMicrocopy.BAN.of(found.spared() == null ? "listed_found" : "listed_found_spared")
            .withArg("ip", ip.strip()).withArg("network", found.network()).withArg("record", found.record());
        return found.spared() == null ? said : said.withArg("cause", found.spared());
    }

    /** @return how the list stands, at its setting; null while it is switched off */
    static @Nullable Microcopy status() {
        ListedNetworks.State state = ListedNetworks.INSTANCE.state();
        if (state == null) {
            return ListedNetworks.INSTANCE.isOn() ? HohenheimMicrocopy.BAN.of("listed_lead_none") : null;
        }
        return HohenheimMicrocopy.BAN.of("listed_status").withArg("count", state.networks())
            .withArg("taken", state.takenAt());
    }

    /**
     * The card under the ban list: from when the list is, how many networks it refuses, what the kernel stopped and
     * which networks are let in all the same, after what it says of the address the list is searched for.
     *
     * @return null while the list is switched off
     */
    static @Nullable WidgetInstance card(@NonNull Conduit conduit, @Nullable String searched) {
        if (!ListedNetworks.INSTANCE.isOn()) {
            return null;
        }
        ListedNetworks.State state = ListedNetworks.INSTANCE.state();
        List<WidgetFact> facts = new ArrayList<>();
        Microcopy found = of(searched);
        if (found != null) {
            facts.add(WidgetFact.of(searched.strip(), found.asString(conduit)));
        }
        Microcopy lead = HohenheimMicrocopy.BAN.of("listed_lead_none");
        if (state != null) {
            lead = HohenheimMicrocopy.BAN.of(state.old() ? "listed_lead_old" : "listed_lead")
                .withArg("published", state.publishedAt()).withArg("taken", state.takenAt())
                .withArg("copyright", state.copyright());
            facts.add(fact(conduit, "listed_count_label",
                HohenheimMicrocopy.BAN.of("listed_count").withArg("count", state.networks())));
            facts.add(fact(conduit, "listed_stopped_label", stopped(state)));
            state.leftOut().forEach((network, why) -> facts.add(WidgetFact.of(network, why.asString(conduit))));
        }
        WidgetInstance card = new WidgetInstance(CardWidget.ID,
            Map.of("title", HohenheimMicrocopy.BAN.of("listed_title"), "lead", lead),
            facts.isEmpty() ? WidgetTree.empty() : new WidgetTree(List.of(FactListWidget.of(facts))));
        return CardWidget.withLink(card, HohenheimMicrocopy.BAN.of("listed_change"),
            AttentionCollector.securitySettingsTarget().toUrl(), "gear");
    }

    private static @NonNull Microcopy stopped(ListedNetworks.@NonNull State state) {
        StoppedPackets stopped = state.stopped();
        if (stopped == null) {
            return HohenheimMicrocopy.BAN.of(state.kernel() ? "listed_not_counted_yet" : "listed_not_counted");
        }
        return HohenheimMicrocopy.BAN.of("listed_stopped").withArg("count", stopped.packets())
            .withArg("since", stopped.since());
    }

    private static @NonNull WidgetFact fact(@NonNull Conduit conduit, @NonNull String label, @NonNull Microcopy value) {
        return WidgetFact.of(HohenheimMicrocopy.BAN.of(label).asString(conduit), value.asString(conduit));
    }
}
