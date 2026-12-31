package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.cluster.LinkFailure;
import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.model.GitProviderModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.lease.Lease;
import be.elevenways.zenit.common.orm.lease.LeaseKeys;
import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.text.Texts;
import be.elevenways.zenit.server.peer.PeerDifference;
import be.elevenways.zenit.server.peer.PeerRecords;
import be.elevenways.zenit.server.peer.PeerSync;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The master's own record of what every server it manages has: when each is synced, and what the master keeps of how
 * the last sync went.
 *
 * AIDEV-NOTE: the record itself is core's (PeerRecords, keyed by the linked server's id as text), invisible to every
 * model of this app by construction. A sync is asked right after a server is added, on each nudge it sends, and by
 * the minute check after a good status answer; it always runs in the background, outside any transaction, holding
 * the server's own lease ({@link #SYNC_LEASES}) so two processes over one database never sync one server at once, and
 * coalesced per server in this process ({@link Coalesced}): a nudge during a sync causes exactly one more after it.
 * A server that does not answer is not retried: the minute check heals it. A sync call it does not answer is the
 * link's state, stamped as the minute check stamps it and said once per run of failures, never an error of the sync.
 *
 * AIDEV-NOTE: what is kept of the outcome lives on the linked server's row: IN_STEP_SINCE (set when a sync leaves every
 * kind in step after none was, cleared once a kind went back), WENT_BACK (the kinds whose generation went below the
 * kept one: that server's database was restored; core applies nothing for them until a person goes on with what that
 * server has now, {@link #goOn}, or removes the link), RESTORED_AT (the one restored alert's compare-and-set mark,
 * cleared by going on, so a later restore alerts again) and SKIPPED (the kinds one build shares and the other does
 * not). A kind the far end kept changing during every transfer is left for the next round and changes none of
 * them. Nothing of a document is ever logged: a failed sync is logged by its exception's class and first frame here,
 * with its message only where its type says the words are its own (LinkWire's), once per cause (Coalesced).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ClusterRecords {

    /** The pool syncs run on: a runtime member, so a stopping runtime lets a running sync end. */
    private static final JobRunnerGroup.Member SYNCS =
        RuntimeJobs.GROUP.member("hh-cluster-syncs", JobRunnerGroup.StopMode.DRAIN, LinkedServers.CHECKS_AT_ONCE);

    /** How long a sync waits for another process's sync of the same server before it leaves it to the next ask. */
    private static final int LEASE_WAIT_SECONDS = 60;

    /** The family of the leases a sync holds, one per linked server, on every process over this database. */
    private static final LeaseKeys SYNC_LEASES = LeaseKeys.declare(HohenheimIds.id("cluster_sync"));

    private static final Map<UUID, Coalesced> ASKED = new ConcurrentHashMap<>();

    private ClusterRecords() {
    }

    /** Asks a sync of a server this server manages, in the background; a nudge during one causes exactly one more. */
    public static void request(@NonNull UUID server) {
        ASKED.computeIfAbsent(server, id -> new Coalesced(SYNCS, () -> sync(id))).ask();
    }

    /**
     * Waits for every sync asked in this process to end, for tests.
     *
     * @return false when one still ran after the timeout
     */
    public static boolean awaitIdle(@NonNull Duration timeout) {
        return SYNCS.awaitIdle(timeout);
    }

    /**
     * Waits until every sync asked so far in this process was followed by a sync of that server that STARTED after
     * the ask and ended, for tests: after a change was told here, the record holds it once this returns, whatever
     * sync was already under way when it was told.
     *
     * @return false when one was still unanswered at the timeout
     */
    public static boolean awaitAsked(@NonNull Duration timeout) {
        Now.Deadline deadline = Now.deadline(timeout);
        for (Coalesced syncs : List.copyOf(ASKED.values())) {
            if (!syncs.awaitAnswered(syncs.asked(), deadline.remaining())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Brings the record of a server this server manages in step on the calling thread, after a change this server
     * asked of it and before it answers: at once outside a transaction, else as soon as the caller's transaction
     * committed. A sync another process or a nudge holds is waited for (the server's lease), so the record holds at
     * least what that server had once it ran.
     *
     * AIDEV-NOTE: a sync opens its own transactions and is refused inside one (PeerRecords.sync), so a change carried
     * from inside one (a page's press runs in its operation's transaction) failed its sync every time and was only
     * caught up by a background one, which a later read then raced; it is deferred to the commit instead. A sync that
     * fails is logged by its class alone and asked again in the background; the change it follows was made, so the
     * caller's answer stands.
     */
    static void syncNow(@NonNull UUID server) {
        Models.get(LinkedServerModel.class).getResolvedDatasource().afterCommit(() -> {
            try {
                sync(server);
            } catch (RuntimeException failed) {
                Blast.log("CLUSTER: a sync after a carried change failed -", failed.getClass().getSimpleName());
                request(server);
            }
        });
    }

    /** @return the key the record of a linked server is kept under */
    public static @NonNull String peerKey(@NonNull Row server) {
        return String.valueOf((Object) server.get(LinkedServerModel.ID));
    }

    /** @return every kind this server keeps a record of for that server, with how many records it keeps of each */
    public static @NonNull Map<Identifier, Long> counts(@NonNull Row server) {
        return PeerRecords.counts(peerKey(server));
    }

    /**
     * Forgets everything kept of a linked server, and with it every right given here on its things; the step that
     * removes its row calls it.
     */
    static void forget(@NonNull UUID server) {
        PeerRecords.forget(server.toString());
        RecordGrants.revokeAllOnInstall(server.toString());
        ASKED.remove(server);
    }

    /** @return the model ids a stored comma list names, in order */
    public static @NonNull List<Identifier> kinds(@Nullable String stored) {
        List<Identifier> kinds = new ArrayList<>();
        String text = Texts.trimmedOrNull(stored);
        if (text == null) {
            return kinds;
        }
        for (String part : text.split(",")) {
            Identifier kind = Identifier.tryParse(part.trim());
            if (kind != null) {
                kinds.add(kind);
            }
        }
        return kinds;
    }

    /** @return whether that server's database was put back and nothing of it is taken in until a person decides */
    public static boolean wentBack(@NonNull Row server) {
        return !kinds(server.get(LinkedServerModel.WENT_BACK)).isEmpty();
    }

    /** @return why there is nothing of that server to go on with, null when its database was put back */
    public static @Nullable Microcopy whyNotGoOn(@NonNull Row server) {
        return wentBack(server) ? null : words("linked_server_go_on_not_restored",
            String.valueOf((Object) server.get(LinkedServerModel.NAME)));
    }

    /**
     * Asks a server whose database was put back what it has now, against what this server keeps of it; writes nothing.
     *
     * @return null when it does not answer, refuses or answers unreadably: nothing is known then
     */
    public static @Nullable PeerDifference compare(@NonNull Row server) {
        try {
            return PeerRecords.compare(peerKey(server), wireOf(server));
        } catch (LinkWire.Failed failed) {
            Blast.log("CLUSTER: what", server.get(LinkedServerModel.NAME), "has now is not known -",
                failed.getMessage());
            return null;
        }
    }

    /**
     * Goes on with what a server whose database was put back has now: this server's record of it becomes that, on the
     * calling thread, under the server's own lease. That server is only read. A sync is asked after it. Every refusal
     * is judged before the first write; the kinds are then taken in one by one, and the marks go last, so a call cut
     * short between two kinds leaves the server marked and pressing again finishes it.
     *
     * @param seen the {@link PeerDifference#mark} of the difference the person was shown
     * @throws DomainRefusal in words, nothing written, when that server lost other things than the person was shown,
     *                       one of them may not be forgotten, it cannot be read, or it kept changing
     */
    public static void goOn(@NonNull UUID id, @NonNull String seen) {
        Lease lease = Leases.of(Models.get(LinkedServerModel.class).getResolvedDatasource())
            .acquire(SYNC_LEASES.key(id), LEASE_WAIT_SECONDS);
        if (lease == null) {
            throw new DomainRefusal(ZenitRefusalReason.IN_PROGRESS, "Another sync of the linked server runs",
                HohenheimMicrocopy.LINKED_SERVER.of("linked_server_go_on_busy"));
        }
        try {
            Row server = LinkedServers.byId(id);
            if (server == null || LinkedServers.roleOf(server) != LinkRole.MANAGES) {
                throw new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "no such managed server");
            }
            String name = String.valueOf((Object) server.get(LinkedServerModel.NAME));
            Microcopy nothing = whyNotGoOn(server);
            if (nothing != null) {
                throw refused(nothing);
            }
            if (LinkedServers.stopsSending(server)) {
                throw unread(name, LinkFailure.byToken(server.get(LinkedServerModel.LAST_FAILURE)));
            }
            // Its mark goes with this, and nothing tells it after: it gives up the numbers it may have used first.
            LinkFailure untold = ClusterCodes.tellGranted(server);
            if (untold != null) {
                LinkedServers.failed(server, untold);
                throw unread(name, untold);
            }
            PeerSync taken;
            try {
                taken = PeerRecords.accept(peerKey(server), wireOf(server), difference -> {
                    if (!difference.unread().isEmpty()) {
                        throw refused("linked_server_go_on_moving", name);
                    }
                    if (!difference.mark().equals(seen)) {
                        throw refused("linked_server_go_on_changed", name);
                    }
                    RestoredRecords.of(server, difference).refuseLoss();
                });
            } catch (LinkWire.Failed failed) {
                Blast.log("CLUSTER: going on with", name, "was not possible -", failed.getMessage());
                LinkFailure why = failed instanceof LinkWire.Unanswered silent ? silent.failure() : null;
                if (why != null) {
                    LinkedServers.failed(server, why);
                }
                throw unread(name, why);
            }
            if (taken.models().stream().anyMatch(model -> model.outcome() != PeerSync.Outcome.TAKEN)) {
                throw refused("linked_server_go_on_moving", name);
            }
            Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(id))
                .assign(LinkedServerModel.WENT_BACK, null)
                .assign(LinkedServerModel.RESTORED_AT, null)
                .assign(LinkedServerModel.IN_STEP_SINCE, Now.instant())
                .updateAll();
            if (taken.of(GitProviderModel.MODEL_ID) != null) {
                ConnectionHandOvers.changed();
            }
        } finally {
            lease.release();
        }
        request(id);
    }

    /** @param why why the calls to that server fail, null when it answered one with something else than its rows */
    private static @NonNull DomainRefusal unread(@NonNull String name, @Nullable LinkFailure why) {
        Microcopy unread = words("linked_server_go_on_unread", name);
        return refused(why == null ? unread : Microcopy.sentences(List.of(unread, why.label())));
    }

    private static @NonNull DomainRefusal refused(@NonNull String key, @NonNull String name) {
        return refused(words(key, name));
    }

    /**
     * AIDEV-NOTE: a refusal, never Violations: the press is a button alone, and the words of a refused form value have
     * no field to stand at there.
     */
    static @NonNull DomainRefusal refused(@NonNull Microcopy why) {
        return new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE, "Not gone on with a restored linked server",
            why);
    }

    private static @NonNull Microcopy words(@NonNull String key, @NonNull String name) {
        return HohenheimMicrocopy.LINKED_SERVER.of(key).withArg("name", name);
    }

    private static @NonNull LinkWire wireOf(@NonNull Row server) {
        return new LinkWire(server.get(LinkedServerModel.BASE_URL), server.get(LinkedServerModel.LINK_KEY));
    }

    /** One sync of one server, holding its lease; a server gone or no longer managed from here is forgotten. */
    private static void sync(@NonNull UUID id) {
        Lease lease = Leases.of(Models.get(LinkedServerModel.class).getResolvedDatasource())
            .acquire(SYNC_LEASES.key(id), LEASE_WAIT_SECONDS);
        if (lease == null) {
            // Another process syncs this server: once it is done, one more sync here takes what it may have missed.
            request(id);
            return;
        }
        try {
            Row server = LinkedServers.byId(id);
            if (server == null || LinkedServers.roleOf(server) != LinkRole.MANAGES) {
                forget(id);
                return;
            }
            if (LinkedServers.stopsSending(server)) {
                return;
            }
            PeerSync outcome;
            try {
                outcome = PeerRecords.sync(peerKey(server), wireOf(server));
            } catch (LinkWire.Unanswered silent) {
                if (server.get(LinkedServerModel.FAILING_SINCE) == null) {
                    Blast.log("CLUSTER:", server.get(LinkedServerModel.NAME), "did not answer a sync -",
                        silent.getMessage(), "; its minute check takes it");
                }
                LinkedServers.failed(server, silent.failure());
                return;
            }
            if (LinkedServers.byId(id) == null) {
                // Removed while the sync transferred: what it applied goes with the row.
                forget(id);
                return;
            }
            kept(server, outcome);
            MovedGrants.arrived();
            Row marked = LinkedServers.byId(id);
            if (marked != null && wentBack(marked)) {
                LinkFailure untold = ClusterCodes.tellGranted(marked);
                if (untold != null) {
                    // The mark stays, so the next sync tells it again.
                    Blast.log("CLUSTER:", server.get(LinkedServerModel.NAME), "was put back and could not be told its"
                        + " used code numbers -", untold.token());
                }
            }
            // It answered every call of the sync, so a mark saying it does not answer is asked again now.
            LinkedServers.heard(server);
        } finally {
            lease.release();
        }
    }

    /** Stores what the master keeps of a sync's outcome, and alerts a restore once. */
    private static void kept(@NonNull Row server, @NonNull PeerSync outcome) {
        List<String> wentBack = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        boolean moving = false;
        boolean connections = false;
        for (PeerSync.ModelSync model : outcome.models()) {
            switch (model.outcome()) {
                case WENT_BACK -> wentBack.add(model.model().toString());
                case SKIPPED -> {
                    switch (Objects.requireNonNull(model.skipped(), "a skipped kind names why")) {
                        case NOT_DECLARED_HERE, NOT_DECLARED_THERE -> skipped.add(model.model().toString());
                        case KEPT_MOVING -> moving = true;
                    }
                }
                case TAKEN, UNCHANGED -> {
                }
            }
            // A changed Git connection of that server reaches every holder of it at once (ConnectionHandOvers).
            connections |= model.outcome() == PeerSync.Outcome.TAKEN
                && GitProviderModel.MODEL_ID.equals(model.model());
        }
        if (connections) {
            ConnectionHandOvers.changed();
        }
        Instant now = Now.instant();
        Instant inStepSince = server.get(LinkedServerModel.IN_STEP_SINCE);
        Instant since = !wentBack.isEmpty() ? null : moving || inStepSince != null ? inStepSince : now;
        Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(server.get(LinkedServerModel.ID)))
            .assign(LinkedServerModel.IN_STEP_SINCE, since)
            .assign(LinkedServerModel.WENT_BACK, wentBack.isEmpty() ? null : String.join(",", wentBack))
            .assign(LinkedServerModel.SKIPPED, skipped.isEmpty() ? null : String.join(",", skipped))
            .updateAll();
        if (wentBack.isEmpty()) {
            return;
        }
        int won = Models.get(LinkedServerModel.class).find()
            .where(LinkedServerModel.ID.eq(server.get(LinkedServerModel.ID)))
            .and(LinkedServerModel.RESTORED_AT.isNull())
            .assign(LinkedServerModel.RESTORED_AT, now)
            .updateAll();
        if (won == 0) {
            return;
        }
        String name = String.valueOf((Object) server.get(LinkedServerModel.NAME));
        Alerts.trySendOf(server, NotificationEvents.LINKED_SERVER_RESTORED,
            HohenheimMicrocopy.ALERT.of("linked_server_restored_subject").withArg("name", name),
            HohenheimMicrocopy.ALERT.of("linked_server_restored_body").withArg("name", name)
                .withArg("count", wentBack.size()));
    }
}
