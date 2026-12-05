package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.model.GitProviderModel;
import be.elevenways.hohenheim.server.source.GitProviders;
import be.elevenways.hohenheim.source.GitConnectionPicks;
import be.elevenways.hohenheim.source.GitPickerFormEntries;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.peer.HeldWhereUsed;
import be.elevenways.zenit.server.peer.KeptRecords;
import be.elevenways.zenit.server.peer.KeptRow;
import be.elevenways.zenit.server.peer.PeerCalls;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The cluster's part of a Git connection pick on this server: on a master, the connections of the servers it manages
 * that the person may be carried to, each by its code and under its server's name; a picked code brought here from
 * its home through the same hand-over as an assistant's tool (ConnectionHandOvers.bring).
 *
 * AIDEV-NOTE: a managed server offers its own connections and copies alone: what other servers hold is its master's
 * to know, and a write on its own panel cannot bring one (it has no master's order). On the master, only a person the
 * master carries to that server (an administrator, PeerCalls.installs) is offered its connections, and the home judges
 * that person again when it hands one over. Cost: one read of the codes held here and one of each managed server's
 * kept connections, whatever their number.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class GitPicks implements GitConnectionPicks {

    /** The one instance this server installs (ConnectionHandOvers.serve). */
    static final GitPicks INSTANCE = new GitPicks();

    private GitPicks() {
    }

    @Override
    public @NonNull List<FieldOption<Object>> elsewhere(@NonNull EditContext context, @NonNull Set<Integer> heldHere) {
        AccessContext caller = context.accessContext();
        if (caller == null || LinkedServers.master() != null) {
            return List.of();
        }
        List<PeerCalls.Install> installs = PeerCalls.installs(caller);
        if (installs.isEmpty()) {
            return List.of();
        }
        Model model = Models.get(GitProviderModel.class);
        Set<String> heldCodes = new HashSet<>(GitProviderModel.CODE.keptFor(model, model.getResolvedDatasource(),
            heldHere.stream().map(String::valueOf).toList()).values());
        List<FieldOption<Object>> options = new ArrayList<>();
        for (PeerCalls.Install install : installs) {
            for (KeptRow kept : KeptRecords.ofPeer(install.key()).of(model)) {
                String code = kept.code();
                if (code == null || !kept.readable() || !heldCodes.add(code)) {
                    continue;
                }
                FieldOption<Object> option = FieldOption.<Object>of(code, Microcopy.literal(kept.title()))
                    .inGroup(install.name());
                options.add(GitPickerFormEntries.withKindIcon(option, kept.get(GitProviderModel.KIND)));
            }
        }
        return options;
    }

    @Override
    public @Nullable Integer resolve(@NonNull String code, @Nullable EditContext context) {
        Long number = GitProviderModel.CODE.number(code);
        if (number == null) {
            return null;
        }
        String spelled = GitProviderModel.CODE.spell(number);
        AccessContext caller = context == null ? null : context.accessContext();
        if (caller != null) {
            // The one question of every write that may bring one: no row here under the code, a removed copy's too.
            HeldWhereUsed.bringMissing(GitProviderModel.MODEL_ID, Set.of(spelled), caller);
        }
        String key = RecordCodes.keyOfCode(GitProviderModel.MODEL_ID, spelled);
        return key == null || !RecordCodes.namingNoRecord(GitProviderModel.MODEL_ID, Set.of(spelled)).isEmpty() ? null
            : Integer.valueOf(key);
    }

    @Override
    public @Nullable Microcopy note(@NonNull Object record) {
        if (!(record instanceof Row app)) {
            return null;
        }
        Set<Integer> named = new HashSet<>(GitProviders.connectionsOf(app).values());
        if (named.isEmpty()) {
            return null;
        }
        for (Row copy : Models.get(GitProviderModel.class).find().where(GitProviderModel.ID.in(List.copyOf(named)))
                .and(GitProviderModel.HOME_DELETED_AT.isNotNull()).all()) {
            Microcopy deleted = GitProviders.deletedAtHome(copy);
            if (deleted != null) {
                return deleted;
            }
        }
        return null;
    }
}
