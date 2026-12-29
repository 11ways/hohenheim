package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.GitProviderModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.instance.SiteMoveFacts;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.peer.PeerDifference;
import be.elevenways.zenit.server.peer.PeerRecords;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * What of this server's own points at the records a restored server no longer has, before this server forgets them: a
 * move between the two that has not ended refuses it, and what stays behind without its other half is named.
 *
 * AIDEV-NOTE: everything here finds this server's own record by the lost one's code, which a move and a handed-over
 * Git connection carry along. What needs no word: a move still waiting here (its settle asks that server and runs the
 * app here again), DNS records and forwards (public addresses, and the lost address is itself named), outside checks
 * and speed (read from the kept records each round), certificates handed over (they name this server's rows only).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class RestoredRecords {

    private final @NonNull Row server;
    private final @Nullable String token;
    private final @NonNull List<Row> apps;
    private final @NonNull List<Row> sites;
    private final @NonNull List<Row> connections;

    private RestoredRecords(@NonNull Row server, @NonNull PeerDifference difference) {
        this.server = server;
        this.token = server.get(LinkedServerModel.REMOTE_TOKEN);
        this.apps = ownOf(InstanceModel.MODEL_ID, InstanceModel.ID, difference);
        this.sites = ownOf(SiteModel.MODEL_ID, SiteModel.ID, difference);
        this.connections = ownOf(GitProviderModel.MODEL_ID, GitProviderModel.ID, difference);
    }

    /** @return this server's own records a difference with a restored server touches, read once */
    public static @NonNull RestoredRecords of(@NonNull Row server, @NonNull PeerDifference difference) {
        return new RestoredRecords(server, difference);
    }

    /** @throws DomainRefusal when a record that server lost is half of a move that has not ended */
    void refuseLoss() {
        Microcopy why = this.whyNot();
        if (why != null) {
            throw ClusterRecords.refused(why);
        }
    }

    /**
     * @return the words for the first app or site under way between the two servers that the restored one lost: what is
     *         here of it would be taken back or deleted as if that server still had the other half; null for none
     */
    public @Nullable Microcopy whyNot() {
        for (Row app : this.apps) {
            if (this.token != null && this.token.equals(app.get(InstanceModel.MOVE_FROM))) {
                return this.moving(app.get(InstanceModel.NAME));
            }
        }
        for (Row site : this.sites) {
            if (this.token != null && (this.token.equals(SiteMoveFacts.of(site, SiteMoveFacts.MOVE_FROM))
                    || (site.get(SiteModel.DELETED_AT) != null
                        && this.token.equals(SiteMoveFacts.of(site, SiteMoveFacts.MOVE_TO))))) {
                return this.moving(site.get(SiteModel.NAME));
            }
        }
        return null;
    }

    /** @return one sentence per thing of this server that loses its other half when the lost records are forgotten */
    public @NonNull List<Microcopy> leftBehind() {
        List<Microcopy> left = new ArrayList<>();
        if (this.token == null) {
            return left;
        }
        for (Row app : this.apps) {
            if (app.get(InstanceModel.DELETED_AT) != null && this.token.equals(app.get(InstanceModel.MOVE_TO))) {
                left.add(this.words("linked_server_go_on_moved", app.get(InstanceModel.NAME)));
            }
        }
        for (Row site : this.sites) {
            if (site.get(SiteModel.DELETED_AT) != null
                    && this.token.equals(SiteMoveFacts.of(site, SiteMoveFacts.MOVED_TO))) {
                left.add(this.words("linked_server_go_on_moved", site.get(SiteModel.NAME)));
            }
        }
        for (Row connection : this.connections) {
            if (this.token.equals(connection.get(GitProviderModel.HOME_TOKEN))) {
                left.add(this.words("linked_server_go_on_connection", connection.get(GitProviderModel.NAME)));
            }
        }
        return left;
    }

    /** @return this server's own records, trashed ones too, whose code is or was that of a lost record of the model */
    private static @NonNull List<Row> ownOf(@NonNull Identifier modelId, @NonNull IntegerField id,
                                            @NonNull PeerDifference difference) {
        List<String> codes = new ArrayList<>();
        for (PeerDifference.OfModel lost : difference.models()) {
            if (lost.model().equals(modelId)) {
                lost.onlyHere().stream().map(PeerRecords.KeptEntry::code).filter(Objects::nonNull)
                    .forEach(codes::add);
            }
        }
        List<Integer> keys = codes.isEmpty() ? List.of()
            : RecordCodes.keysOfCodes(modelId, codes).values().stream().map(Integer::valueOf).distinct().toList();
        return keys.isEmpty() ? List.of()
            : Models.get(modelId).find().withTrashed().noCache().where(id.in(keys)).all();
    }

    private @NonNull Microcopy moving(@Nullable String thing) {
        return this.words("linked_server_go_on_under_way", thing);
    }

    private @NonNull Microcopy words(@NonNull String key, @Nullable String thing) {
        return HohenheimMicrocopy.LINKED_SERVER.of(key).withArg("thing", Objects.requireNonNullElse(thing, ""))
            .withArg("name", String.valueOf((Object) this.server.get(LinkedServerModel.NAME)));
    }
}
