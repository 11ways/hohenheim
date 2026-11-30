package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.StackModel;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cms.AppDirectory.Source;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.resource.HeldRecords.Holder;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.peer.SharedModels;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.peer.KeptRow;
import be.elevenways.zenit.server.peer.PeerRecords;
import be.elevenways.zenit.widget.common.data.WidgetFact;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A read of a silent server's things, answered from what this server remembers of them: each record by its code and
 * the name it is kept by, an app with the facts its page's "What this server remembers" card says
 * ({@link AppOverview#rememberedFacts}), under one line saying since when its server does not answer, so the answer is
 * never taken for that server's own.
 *
 * AIDEV-NOTE: localized content: the record names and told facts are content; every sentence is HELD_APP copy.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class RememberedReads {

    private RememberedReads() {
    }

    /**
     * @param peer  the key the silent server's records are kept under
     * @param codes the codes the read names
     * @return the read's text, as remembered; null when this server keeps none of the codes
     */
    public static @Nullable String text(@NonNull String peer, @NonNull List<String> codes,
                                        @NonNull AccessContext caller) {
        Holder server = ClusterLists.servers().get(peer);
        List<PeerRecords.KeptRecord> kept = PeerRecords.byCodes(peer, codes);
        if (server == null || kept.isEmpty()) {
            return null;
        }
        Map<String, PeerRecords.KeptRecord> byCode = new HashMap<>();
        for (PeerRecords.KeptRecord record : kept) {
            byCode.putIfAbsent(record.code(), record);
        }
        List<String> lines = new ArrayList<>();
        lines.add(caller.text(HohenheimMicrocopy.HELD_APP.of("held_read_remembered")
            .withArg("since", LinkedServers.silentSince(server.name(), server.lastSeen(), caller.getReader()))
            .withArg("master", LinkedServers.ownName())));
        for (String code : codes) {
            PeerRecords.KeptRecord record = byCode.get(code);
            if (record == null) {
                lines.add("- " + code + " " + caller.text(HohenheimMicrocopy.HELD_APP.of("held_read_not_kept")));
                continue;
            }
            lines.add("- " + code + " " + record.title());
            for (WidgetFact fact : facts(peer, record, caller)) {
                lines.add("  " + fact.label() + ": " + fact.value());
            }
        }
        return String.join("\n", lines);
    }

    /** @return what the card of the app the record makes says; none for a record that makes no app */
    private static @NonNull List<WidgetFact> facts(@NonNull String peer, PeerRecords.@NonNull KeptRecord record,
                                                   @NonNull AccessContext caller) {
        Source source = sourceOf(record.model());
        Model model = SharedModels.model(record.model());
        if (source == null || model == null) {
            return List.of();
        }
        KeptRow row = PeerRecords.row(model, peer, record);
        return row.readable() ? AppOverview.rememberedFacts(row, source, caller) : List.of();
    }

    /** @return the kind of app a model's record makes, null for a model whose records make none */
    private static @Nullable Source sourceOf(@NonNull Identifier model) {
        if (InstanceModel.MODEL_ID.equals(model)) {
            return Source.WORKLOAD;
        }
        if (SiteModel.MODEL_ID.equals(model)) {
            return Source.WEBSITE;
        }
        return StackModel.MODEL_ID.equals(model) ? Source.STACK : null;
    }
}
