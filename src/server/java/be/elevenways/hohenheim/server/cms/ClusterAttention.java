package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.cluster.LinkFailure;
import be.elevenways.hohenheim.cluster.LinkState;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.cluster.ServerSight;
import be.elevenways.hohenheim.server.outside.CheckRounds;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static be.elevenways.hohenheim.HohenheimSlugs.ADMIN;
import static be.elevenways.hohenheim.server.cms.AttentionItems.item;

/**
 * The linked servers' attention items: one per linked server that does not answer or refuses this server past the
 * outage grace (the moment its alert was sent), is another server than the one that joined, runs another version or
 * was restored to an earlier state; and one per asking server the last round of checks from outside found reaching
 * nothing outside itself.
 *
 * AIDEV-NOTE: role-free like the link itself; it reads the state the probe and the sync stored and calls nobody.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ClusterAttention {

    private ClusterAttention() {
    }

    /**
     * Adds one item per linked server whose state needs attention: an outage once its alert went, another link
     * protocol at once (naming which server to update); another build alone is none.
     */
    public static void linkedServers(@NonNull List<AttentionItem> items) {
        for (Row row : ServerSight.shown()) {
            LinkState state = LinkState.of(row);
            if (!state.needsAttention()) {
                continue;
            }
            LinkFailure failure = LinkFailure.byToken(row.get(LinkedServerModel.LAST_FAILURE));
            if (failure != null && failure.outage() && row.get(LinkedServerModel.FAILING_SINCE) != null
                    && row.get(LinkedServerModel.ALERTED_AT) == null) {
                // Inside the grace the Servers page says it; the item comes with the alert.
                continue;
            }
            items.add(item(state == LinkState.OTHER_SERVER ? AttentionSeverity.ERROR : AttentionSeverity.WARNING,
                "server",
                HohenheimMicrocopy.ATTENTION_TITLE.of("linked_server_" + state.token())
                    .withArg("name", String.valueOf((Object) row.get(LinkedServerModel.NAME)))
                    .withArg("since", Objects.requireNonNullElse(state == LinkState.NOT_ANSWERING
                        ? LinkState.silentSince(row) : row.get(LinkedServerModel.FAILING_SINCE), Instant.EPOCH)),
                failure == null ? null : failure.label(),
                CmsRoutes.list(ADMIN, HohenheimSlugs.SERVERS),
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_linked_servers")));
        }
    }

    /**
     * Adds one item per asking server the last round of checks from outside heard nothing back from, over every
     * family it asked: its asks count for nothing until it sees out again (CheckRounds).
     *
     * AIDEV-NOTE: the memory of the last round: on the server that leads (the master, or a server linked to nothing)
     * every blind asker, on a managed server itself alone as its master told it with the round's verdicts; gone a
     * minute after the asker sees out again, or after a restart until a round.
     */
    public static void blindAskers(@NonNull List<AttentionItem> items) {
        Set<String> hidden = CheckRounds.blindAskers().isEmpty() ? Set.of() : ServerSight.hiddenNames();
        for (String asker : CheckRounds.blindAskers()) {
            if (hidden.contains(asker)) {
                continue;
            }
            items.add(item(AttentionSeverity.WARNING, "server",
                HohenheimMicrocopy.ATTENTION_TITLE.of("outside_asker_blind").withArg("name", asker),
                HohenheimMicrocopy.ATTENTION_DETAIL.of("outside_asker_blind"),
                CmsRoutes.list(ADMIN, HohenheimSlugs.SERVERS),
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_linked_servers")));
        }
    }
}
