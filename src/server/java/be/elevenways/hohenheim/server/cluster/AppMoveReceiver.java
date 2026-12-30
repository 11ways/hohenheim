package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.AccessListModel;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.BootSettle;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.auth.OperatorTrustedWrites;
import be.elevenways.hohenheim.server.backup.BackupArchive;
import be.elevenways.hohenheim.server.backup.BackupKeys;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.cms.SiteOperationHandlers;
import be.elevenways.hohenheim.server.docker.ReleaseKind;
import be.elevenways.hohenheim.server.database.CarriedDatabases;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.dns.DnsClaimReleases;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.ConsoleRedaction;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.MoveWork;
import be.elevenways.hohenheim.server.instance.SiteMoveFacts;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.typed.Tree;
import be.elevenways.protoblast.common.typed.TypedFormatException;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.JsonResult;
import be.elevenways.zenit.common.routing.RequestBodyTooLargeException;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.CallerChannel;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.peer.PeerCalls;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * The side of a move between servers on the server the app moves to: it checks the app may land here and mints the
 * move's ticket at its master's order, then takes the archive straight from the server the app leaves, lands it,
 * starts it and answers what landed; asked by its master, it says how a move stands and removes what never landed.
 *
 * AIDEV-NOTE: the ticket is the transfer's only credential, minted here and held in memory alone (as its digest): it
 * opens one transfer once, for the app and the source server it was minted for, within {@link #LIFE}, and only with
 * a proof made of the move's keys (MoveKeys). The master relays the ticket and both public halves of the keys and
 * stores none of them; it could read a move it relays only by keeping what it relays and the archive as well, and the
 * archive never passes through it: it goes from the server the app leaves straight to this one. The archive's
 * exact size cannot be known at the mint (it is written under keys the ticket's answer completes), so the mint judges
 * the room for the folders the source measured, and the open declares the exact size under the proof; every part
 * and the landing are held to it. A restarted server forgets every ticket; what a landing left half done is told by
 * the record's {@link InstanceModel#MOVE_FROM} and taken back at boot ({@link #recoverInterrupted}).
 *
 * AIDEV-NOTE: the landing is ORDERED, never one request lasting as long as it ({@link #land}): a server's panel is
 * reached through its own proxy, which ends a request that says nothing for its timeout
 * (RouteEntry.DEFAULT_REQUEST_TIMEOUT_MS; until 2026-12-17 it ended it then however much it moved), and a landing says
 * nothing while it unpacks. On 2026-12-04 that cut every landing with a real payload on the live servers, leaving its
 * source to find the end
 * by its settle's growing waits, all of it downtime. The landing runs on its own thread, says the step it is at on
 * its transfer, and keeps its end there for {@link #LIFE}; the source follows it by short asks ({@link #landing}).
 * A restart forgets the transfer: the source's next ask then hears nothing of it and settles from the record.
 *
 * AIDEV-NOTE: a landing that hangs takes itself back. Its source tells at its order how long it waits ({@code
 * patience_ms}, AppMoves.patienceFor) and, past it, tells it to ({@link #abort} on an ordered landing): the landing
 * stops at its next step ({@link Transfer#at}, {@link Transfer#pass}), takes back what it made as a failure does, and
 * says {@code abandoned} only once nothing of the app is left here that could start; a take-back that left something
 * ends saying neither, and the record settles it. Every ask of how it stands judges the same patience on this
 * server's own clock: its source's own asks ({@link #landing}) and, from a source that restarted meanwhile, its
 * master's ({@link #settled}). Past the step that ends it landed, an abandon is refused: landed is landed.
 *
 * AIDEV-NOTE: every transfer call names its ticket or transfer as the request's bearer, where a link call names its
 * link key: a server's panel is reached through its own proxy, which takes Hohenheim's own header family off every
 * request (proxy.OwnHeaders), so the credential is never one of that family. It is judged BEFORE a byte of the body
 * is read, and the body is then read no further than its step needs. A refusal answers 401 for a credential
 * this server does not hold (none, unknown, expired), 403 for one held but not for this ask (spent, another app,
 * another source, a wrong proof), 409 for a step out of its order, 413 past the declared size or a body too large,
 * 507 for an archive the staging disk cannot hold, 400 for a body it cannot read; the token in the answer names
 * which, and nothing about the move.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class AppMoveReceiver {

    /** The surface the master carries a move's order on, as the person it speaks for. */
    static final Identifier SURFACE = HohenheimIds.id("app_move");

    /** How long a minted ticket waits for its transfer, and an open transfer for its landing. */
    static final Duration LIFE = Duration.ofMinutes(30);

    /** The largest part of an archive one call carries, before its base64. */
    static final int PART_BYTES = 4 * 1024 * 1024;

    static final String RECEIVED = "received";
    static final String ABORTED = "aborted";

    /** The plan's key of the archive format the source writes the app as (BackupManifest). */
    static final String MANIFEST = "manifest";

    /** The ticket answer's key of the newest archive format this server reads. */
    static final String READS = "reads";

    /** The op of a master ordering this server to check a move may land here and mint its ticket. */
    static final String OP_RECEIVE = "receive";

    /**
     * The key the master tells either server of a move by that the other is not told its name: in the target's plan,
     * and in the ticket's answer to the source.
     */
    static final String UNNAMED = "unnamed";

    /** What an answer of a transfer says in words, stored as {@link StoredRefusalWords#line} gives them. */
    private static final List<String> SAID = List.of("step", "refusal", "finding", "pool");

    /**
     * The op of a master ordering this server to check the move of an address of its own may land here and mint its
     * ticket: its own op, so a server on a build before it refuses that one call ("does not know this call yet").
     */
    static final String OP_RECEIVE_ADDRESS = "receive_address";

    /**
     * What a move's staging folders here and on the server it leaves are named after, which the sweeps match; a
     * received transfer's folder adds the app's code ({@link #stagingPrefixOf}).
     */
    static final String STAGING_PREFIX = "move-";

    /** @return the start of the name of every folder a transfer of the app {@code code} is received in here */
    static @NonNull String stagingPrefixOf(@NonNull String code) {
        return STAGING_PREFIX + "in-" + code + "-";
    }

    /**
     * The largest body a part comes in: its base64 and its JSON framing.
     *
     * AIDEV-NOTE: twice the base64, as the DRY JSON writer escapes every base64 slash with a backslash
     * (SerializationContext); the base64 alone as bound refused an honest sender's part as too large.
     */
    private static final long PART_BODY_BYTES = (PART_BYTES / 3L + 1) * 4 * 2 + 4096;

    /** The largest body any other step comes in. */
    private static final long STEP_BODY_BYTES = 16 * 1024;

    private static final JobRunnerGroup.Member EXPIRY =
        RuntimeJobs.GROUP.member("hh-app-move-expiry", JobRunnerGroup.StopMode.DRAIN);

    private static final JobRunnerGroup.Member LANDINGS =
        RuntimeJobs.GROUP.member("hh-app-move-landing", JobRunnerGroup.StopMode.DRAIN);

    private static final Map<String, Ticket> TICKETS = new ConcurrentHashMap<>();

    private static final Map<String, Transfer> TRANSFERS = new ConcurrentHashMap<>();

    /** Test seam: told of a transfer before each part of it is written. */
    static volatile Consumer<Transfer> checkpointPart = transfer -> {
    };

    /** Test seam: told before the archive's checksum is judged. */
    static volatile Consumer<Path> checkpointReceived = file -> {
    };
    /** Test seam: told whether a landing asked to take itself back does so (false: it ended, or passed its landing). */
    static volatile Consumer<Boolean> checkpointAbandon = taken -> {
    };

    /** Test seam: told once a landing passed the step from which it ends landed. */
    static volatile Consumer<Transfer> checkpointPast = transfer -> {
    };

    /** Test seam: told of a transfer whose landing is ordered, before its lock is taken. */
    static volatile Consumer<Transfer> checkpointLandOrder = transfer -> {
    };

    /** Test seam: told once a landing's transaction committed: from there on the app has landed. */
    static volatile Consumer<Transfer> checkpointLanded = transfer -> {
    };
    /** Test seam: false answers a master's address ticket ({@link #OP_RECEIVE_ADDRESS}) as a build before it did. */
    static volatile boolean knowsAddressReceive = true;

    /**
     * Test seam: false reads a plan as if its master did not pass on the access lists it names (a master of a build
     * before them), so the ticket answers none of them.
     */
    static volatile boolean relaysAccessLists = true;

    /**
     * Test seam: false answers a ticket's {@code carries} without access lists, as a build before they moved with a
     * site did, so its source sends none and refuses a site guarded by its own.
     */
    static volatile boolean landsAccessLists = true;

    /** Test seam: told of an arriving address a take-back put in the trash, before it is deleted for good. */
    static volatile IntConsumer checkpointTakenBack = siteId -> {
    };

    /** Test seam: told of an arriving address once its records landed (disabled), before its files are put. */
    static volatile IntConsumer checkpointArriving = siteId -> {
    };

    private AppMoveReceiver() {
    }

    /** A minted ticket: what it was minted for and this server's half of the move's keys. */
    static final class Ticket {

        final String code;
        final String source;
        final Instant until;
        final MoveKeys.Half half;
        final String sourceHalf;
        final AccessContext person;
        final int serverId;
        /** Whether it moves an address of its own, with the files the source named; false for an app. */
        final boolean address;
        final long fileCount;
        final long fileBytes;
        /** Whether the source is not told this server's name. */
        final boolean unnamed;
        boolean spent;

        private Ticket(String code, String source, Instant until, MoveKeys.Half half, String sourceHalf,
                       AccessContext person, int serverId, boolean address, long fileCount, long fileBytes,
                       boolean unnamed) {
            this.code = code;
            this.source = source;
            this.until = until;
            this.half = half;
            this.sourceHalf = sourceHalf;
            this.person = person;
            this.serverId = serverId;
            this.address = address;
            this.fileCount = fileCount;
            this.fileBytes = fileBytes;
            this.unnamed = unnamed;
        }

        /** @return an answer as the move's source is told it: without this server's name when its master says so */
        @NonNull Map<String, Object> told(@NonNull Map<String, Object> answer) {
            if (!this.unnamed) {
                return answer;
            }
            Map<String, Object> told = new LinkedHashMap<>(answer);
            told.computeIfPresent("host", (key, host) -> ServerSight.UNNAMED);
            for (String key : SAID) {
                Microcopy said = told.get(key) instanceof String line ? StoredRefusalWords.read(line) : null;
                if (said != null) {
                    told.put(key, StoredRefusalWords.line(ServerSight.withoutOwnName(said)));
                }
            }
            return told;
        }
    }

    /** An open transfer: the archive received so far, the exact size declared at its open, the keys it opens with. */
    static final class Transfer {

        final Ticket ticket;
        final String ticketText;
        final MoveKeys.Derived keys;
        final Path folder;
        final Path file;
        final long size;
        long received;
        boolean landing;

        /** The step the landing is at, said to the source while it lands; null before it was ordered. */
        @Nullable Microcopy step;

        /** Since when the landing is at its step, on this server's monotonic reading; null before it was ordered. */
        Now.@Nullable Stopwatch stepSince;

        /** How long the step is expected to take at most ({@link AppMoves#expectedFor}); null before it was ordered. */
        @Nullable Duration stepExpected;

        /** What the landing ended with: its answer ({@code landed}) or {@code refusal}; null until it ended. */
        volatile @Nullable Map<String, Object> ended;

        /** When the landing ended, from which its end is kept for {@link #LIFE}. */
        volatile @Nullable Instant endedAt;
        /** How long its source waits for the landing, as its order told it; null from a source of an earlier build. */
        @Nullable Duration patience;

        /** Since when the landing is ordered, on this server's monotonic reading; null before it was ordered. */
        Now.@Nullable Stopwatch orderedSince;

        /** Whether the landing was told to take itself back: it does so at its next step. */
        boolean abandoning;

        /** Whether the landing passed the step from which it ends landed: no abandon reaches it from then on. */
        boolean past;


        private Transfer(Ticket ticket, String ticketText, MoveKeys.Derived keys, Path folder, long size) {
            this.ticket = ticket;
            this.ticketText = ticketText;
            this.keys = keys;
            this.folder = folder;
            this.file = folder.resolve("archive.hib");
            this.size = size;
        }

        /** Ends the landing with its answer, which the source's asks read from now on. */
        synchronized void end(@NonNull Map<String, Object> answer) {
            this.ended = Collections.unmodifiableMap(new LinkedHashMap<>(answer));
            this.endedAt = Now.instant();
        }

        /**
         * @return how the landing stands, as {@link #landing} answers it: {@code open} (never ordered),
         *         {@code landing} with its {@code step}, {@code landed} with the landing's answer, or {@code failed}
         *         with its {@code refusal}; {@code unsettled} for one that ended saying neither, which the record
         *         then settles
         */
        synchronized @NonNull Map<String, Object> state() {
            Map<String, Object> state = new LinkedHashMap<>();
            if (!this.landing) {
                state.put("state", "open");
            } else if (this.ended == null) {
                state.put("state", "landing");
                state.put("step", this.step == null ? null : StoredRefusalWords.line(this.step));
                // How long it stands at its step, as a span, so the source reads it on its own clock.
                state.put("step_for_ms", this.stepSince == null ? null
                    : Duration.ofNanos(this.stepSince.elapsedNanos()).toMillis());
                state.put("step_expected_ms", this.stepExpected == null ? null : this.stepExpected.toMillis());
                if (this.abandoning) {
                    state.put("abandoning", true);
                }
            } else if (Boolean.TRUE.equals(this.ended.get("abandoned"))) {
                state.put("state", "abandoned");
            } else if (Boolean.TRUE.equals(this.ended.get("landed"))) {
                state.putAll(this.ended);
                state.put("state", "landed");
            } else if (this.ended.containsKey("refusal")) {
                state.putAll(this.ended);
                state.put("state", "failed");
            } else {
                // It ended saying neither (an Error cut it): the record says how it stands, as after a restart.
                state.put("state", "unsettled");
            }
            return this.ticket.told(state);
        }

        /**
         * Says the step the landing is at now, from now on, and how long it is expected to take at most.
         *
         * @throws Abandoned when the landing was told to take itself back: it ends here, taken back as a failure is
         */
        synchronized void at(@NonNull Microcopy step, @NonNull Duration expected) {
            if (this.abandoning) {
                throw new Abandoned();
            }
            this.step = step;
            this.stepSince = Now.stopwatch();
            this.stepExpected = expected;
        }

        /** Orders the landing now, its source waiting for it {@code patience} (null: not told). */
        synchronized void ordered(@Nullable Duration patience) {
            this.landing = true;
            this.patience = patience;
            this.orderedSince = Now.stopwatch();
        }

        /**
         * Passes the step from which the landing ends landed: an abandon told from now on is refused.
         *
         * @throws Abandoned when it was told to take itself back before
         */
        synchronized void pass() {
            if (this.abandoning) {
                throw new Abandoned();
            }
            this.past = true;
        }

        /** @return whether it was told to take itself back */
        synchronized boolean abandoned() {
            return this.abandoning;
        }

        /** @return whether it still lands longer than its source said it waits for it, by this server's clock */
        synchronized boolean outlasted() {
            return this.landing && this.ended == null && this.patience != null
                && this.orderedSince != null
                && Duration.ofNanos(this.orderedSince.elapsedNanos()).compareTo(this.patience) > 0;
        }

        /**
         * Tells a landing that still runs to take itself back at its next step, unless it passed its landing.
         *
         * @return how it stands now, as {@link #state} says it
         */
        @NonNull Map<String, Object> abandon() {
            boolean taken;
            Map<String, Object> state;
            synchronized (this) {
                if (this.landing && this.ended == null && !this.past) {
                    this.abandoning = true;
                }
                taken = this.abandoning;
                state = state();
            }
            checkpointAbandon.accept(taken);
            return state;
        }
    }

    /** A landing told to take itself back, ended at its next step: what it made is taken back as a failure's is. */
    static final class Abandoned extends RuntimeException {

        private Abandoned() {
            super("the landing was told to take itself back", null, false, false);
        }
    }

    /** Serves the master's calls of a move on this server. */
    static void serve() {
        PeerCalls.serve(SURFACE, AppMoveReceiver.class, AppMoveReceiver::carried);
    }

    /** The surface's answer: the receive check and ticket of an app, or of an address of its own. */
    private static @Nullable Map<String, Object> carried(@NonNull Map<String, Object> body,
                                                         @NonNull AccessContext person) {
        if (OP_RECEIVE_ADDRESS.equals(body.get("op")) && knowsAddressReceive) {
            return receiveAddress(body, person);
        }
        return OP_RECEIVE.equals(body.get("op")) ? receive(body, person) : null;
    }

    /** {@link #receive} of an address of its own: its names free here, room for its files, the numbers in the words. */
    static @NonNull Map<String, Object> receiveAddress(@NonNull Map<String, Object> plan,
                                                       @NonNull AccessContext person) {
        return receive(plan, person, true);
    }

    /**
     * Checks the app the plan names may land here and mints its ticket, as the person the master speaks for.
     *
     * @param plan what the master orders of the app (its code, name, kind, addresses and the server it leaves) and
     *             what only that server knows (its settings, folders and their measured size, runtime image, half of
     *             the keys)
     * @return the ticket, this server's half of the keys, the host it lands on and that host's addresses; or
     *         {@code refusal}: the words
     */
    static @NonNull Map<String, Object> receive(@NonNull Map<String, Object> plan, @NonNull AccessContext person) {
        return receive(plan, person, false);
    }

    /** What a subject's own checks of a receive left: the host it lands on, or the answer that ends it now. */
    private record Landable(@Nullable Map<String, Object> notYet, int serverId, @NonNull Object prepared,
                            long fileCount, long fileBytes) {

        /** @return the receive ended now, answering {@code value} under {@code key} alone */
        static @NonNull Landable ends(@NonNull String key, @Nullable Object value) {
            Map<String, Object> answer = new LinkedHashMap<>();
            answer.put(key, value);
            return new Landable(answer, 0, List.of(), 0, 0);
        }
    }

    /**
     * The one receive of a move: the person's rank, the plan's shape (an app's name, kind and archive format with it),
     * then, every failure answered as a refusal, the moved names free here (what a move away left of this very subject
     * here aside), what only the subject checks, and the ticket minted and answered.
     *
     * @param address whether it receives an address of its own (its files' count and bytes in the plan) or an app
     */
    private static @NonNull Map<String, Object> receive(@NonNull Map<String, Object> plan,
                                                        @NonNull AccessContext person, boolean address) {
        Map<String, Object> answer = new LinkedHashMap<>();
        if (!HohenheimAccess.isAdmin(person)) {
            answer.put("refusal", StoredRefusalWords.line(HohenheimMicrocopy.INSTANCE_MIGRATE.of(
                "move_server_not_administrator")));
            return answer;
        }
        if (!(plan.get("code") instanceof String code) || !(plan.get("source") instanceof String source)
                || !(plan.get("half") instanceof String sourceHalf)
                || !address && (!(plan.get("name") instanceof String) || !(plan.get("kind") instanceof String))) {
            answer.put("refusal", StoredRefusalWords.line(HohenheimMicrocopy.INSTANCE_MIGRATE.of(
                "move_server_other_build")));
            return answer;
        }
        // An archive this build does not read is refused before anything is made here or stops there.
        Microcopy unread = address ? null : archiveUnread(LinkedServers.ownName(), plan.get(MANIFEST),
            BackupManifest.FORMAT_VERSION);
        if (unread != null) {
            answer.put("refusal", StoredRefusalWords.line(unread));
            return answer;
        }
        try {
            Landable landable = ExecutionIdentity.supply(ExecutionIdentity.caller(person, CallerChannel.of(person)),
                () -> {
                    MoveSubject left = MoveSubject.byCode(code);
                    Integer leftover = left == null || left.leftover() == null ? null : left.id();
                    Set<Integer> leftSites = new HashSet<>();
                    if (address) {
                        List<String> codes = new ArrayList<>(List.of(code));
                        codes.addAll(Tree.stringList(plan, MovedSites.SHARERS, "receive"));
                        leftoversOf(codes).forEach(own -> leftSites.add(own.id()));
                    }
                    AppMoveRepoints.Routes routes = AppMoveRepoints.Routes.of(plan);
                    for (String hostname : Tree.stringList(plan, "hostnames", "receive")) {
                        AppMoveRepoints.requireAddressFree(hostname, address ? null : leftover, leftSites, routes);
                    }
                    MovedSites.requireSlugs(plan, AppMoveRepoints.ownSites(address ? null : leftover, leftSites));
                    return address ? landableAddress(plan) : landableApp(code, source, plan, person, leftover);
                });
            if (landable.notYet() != null) {
                answer.putAll(landable.notYet());
                return answer;
            }
            // Before a ticket: a name a carried guard would land on here, held here more than once, is refused.
            Microcopy ambiguous = relaysAccessLists ? MovedSites.namesakesAmbiguous(plan.get(MovedSites.ACCESS_LISTS),
                plan.get(MovedSites.ACCESS_LISTS_MOVING), plan.get(MovedSites.AUTH_PROVIDERS)) : null;
            if (ambiguous != null) {
                throw Violations.ofForm(ambiguous);
            }
            String ticket = SecureTokens.randomToken(32);
            MoveKeys.Half half = MoveKeys.half();
            Instant until = Now.instant().plus(LIFE);
            TICKETS.put(SecureTokens.sha256Hex(ticket), new Ticket(code, source, until, half, sourceHalf,
                person.detach(), landable.serverId(), address, landable.fileCount(), landable.fileBytes(),
                Boolean.TRUE.equals(plan.get(UNNAMED))));
            prune();
            // The ticket's end, and its transfer's after it, sweep what they left without waiting for a next move.
            EXPIRY.get().scheduleAt(AppMoveReceiver::prune, until.plus(LIFE).plusSeconds(1));
            Map<String, Object> host = hostOf(landable.serverId());
            answer.putAll(ticketAnswer(ticket, half.wire(), (String) host.get("host"), (String) host.get("ipv4"),
                (String) host.get("ipv6"), landable.prepared(), relaysAccessLists ? plan.get(MovedSites.ACCESS_LISTS)
                    : null, relaysAccessLists ? plan.get(MovedSites.AUTH_PROVIDERS) : null));
            return answer;
        } catch (RuntimeException refused) {
            answer.put("refusal", wordsLine(refused));
            return answer;
        }
    }

    /** The checks of an address of its own: the plan names its files, and room for them and their archive is here. */
    private static @NonNull Landable landableAddress(@NonNull Map<String, Object> plan) {
        if (!(plan.get(MovedAddress.FILE_COUNT) instanceof Number count)
                || !(plan.get(MovedAddress.FILE_BYTES) instanceof Number bytes)) {
            return Landable.ends("refusal", StoredRefusalWords.line(HohenheimMicrocopy.INSTANCE_MIGRATE.of(
                "move_server_other_build")));
        }
        MovedAddress.requireRoom(bytes.longValue());
        return new Landable(null, HostModel.localHostId(), List.of(), count.longValue(), bytes.longValue());
    }

    /**
     * The checks of an app: the host it lands on, its databases and backup targets, the staging room; what it lands on
     * that the host does not hold yet is made there now, the app still running where it is, and the next asks say how
     * that stands.
     *
     * @param plan     its plan, whose name and kind {@link #receive} read already
     * @param leftover what a move away left of this very app here, null for none
     */
    private static @NonNull Landable landableApp(@NonNull String code, @NonNull String source,
                                                 @NonNull Map<String, Object> plan, @NonNull AccessContext person,
                                                 @Nullable Integer leftover) {
        String name = (String) plan.get("name");
        String kind = (String) plan.get("kind");
        @SuppressWarnings("unchecked")
        Map<String, Object> settings = plan.get("settings") instanceof Map<?, ?> map ? (Map<String, Object>) map
            : Map.of();
        @SuppressWarnings("unchecked")
        Map<String, Object> image = plan.get("runtime_image") instanceof Map<?, ?> map ? (Map<String, Object>) map
            : null;
        long folderBytes = plan.get("folder_bytes") instanceof Number number ? number.longValue() : 0L;
        Row leftoverApp = leftover == null ? null : Models.get(InstanceModel.class).find().withTrashed().noCache()
            .where(InstanceModel.ID.eq(leftover)).first();
        int chosen = InstanceBackups.requireMovable(kind, name, settings,
            Boolean.TRUE.equals(plan.get("declares_volumes")), folderBytes, image);
        requireRuntimeAnswers(kind, chosen);
        List<Map<String, Object>> databases = CarriedDatabases.listed(plan.get(CarriedDatabases.DATABASES));
        CarriedDatabases.requireReceivable(databases, chosen, text(plan.get(CarriedDatabases.DATABASE_SERVER)),
            leftoverApp, name);
        requireStagingRoom(Math.addExact(folderBytes, CarriedDatabases.bytesOf(databases)));
        // The backup targets it and its databases back up to, by name: refused now when not held here.
        MoveLosses.requireBackupTargets(name, plan.get("backup_target"), databases);
        AppMovePreparations.Standing standing = AppMovePreparations.stand(code, source, chosen,
            () -> AppMovePreparations.missingOn(kind, chosen, settings, image, databases), person);
        if (!standing.ready()) {
            return Landable.ends(standing.refusal() != null ? "refusal" : "preparing",
                standing.refusal() != null ? standing.refusal() : standing.preparing());
        }
        return new Landable(null, chosen, standing.prepared(), 0, 0);
    }

    /**
     * Refuses a landing on a host whose runtime does not answer now, asked as the app runs there (a release-managed
     * app through the runtime of its releases): an unknown host is never one that takes it, and learning it at the
     * start there came after the app was packed and sent.
     *
     * @throws Violations {@code move_server_runtime_silent}, naming the runtime, the host, this server and why
     */
    private static void requireRuntimeAnswers(@NonNull String kind, int serverId) {
        InstanceKindHandler handler = InstanceKinds.getHandler(kind);
        if (handler != null && handler.releaseManaged()) {
            handler = InstanceKinds.getHandler(ReleaseKind.ID.toString());
        }
        String reason;
        try {
            if (handler == null) {
                throw new IOException("no kind " + kind + " here");
            }
            handler.runtimeFor(HostModel.nameOf(serverId)).requireAnswers();
            return;
        } catch (IOException | RuntimeException unanswered) {
            reason = HohenheimViolations.reasonOf(unanswered);
        }
        Row host = Models.get(HostModel.class).findById(serverId);
        throw Violations.ofForm(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_runtime_silent")
            .withArg("runtime", HostModel.runtimeLabel(host == null ? null : HostModel.runtimeOf(host)))
            .withArg("host", HostModel.labelOf(serverId)).withArg("server", LinkedServers.ownName())
            .withArg("reason", ConsoleRedaction.withoutUrlCredentials(reason)));
    }

    /**
     * Refuses an archive the staging disk here cannot hold twice beside the backups' reserve: once as it arrives,
     * once opened.
     *
     * @throws Violations {@code move_server_staging_room}
     */
    static void requireStagingRoom(long size) {
        requireStagingRoom(size, 2);
    }

    /**
     * {@link #requireStagingRoom(long)} for an archive staged {@code copies} times: an address's archive is never
     * opened into a plain copy beside it (MovedAddress), so it is held once.
     */
    static void requireStagingRoom(long size, int copies) {
        Path root = InstanceBackups.stagingRoot();
        long free;
        try {
            Files.createDirectories(root);
            free = Files.getFileStore(root).getUsableSpace();
        } catch (IOException unreadable) {
            free = 0;
        }
        long needed = Math.addExact(Math.multiplyExact(size, copies), DatabaseBackups.DUMP_FREE_RESERVE_BYTES);
        if (needed > free) {
            throw Violations.ofForm(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_staging_room")
                .withArg("server", LinkedServers.ownName()).withArg("free", Math.max(free, 0))
                .withArg("needed", needed));
        }
    }

    /** Opens the transfer of a minted ticket, once, for the app and source it was minted for. */
    static @NonNull ActionResult<Object> open(@NonNull Conduit conduit) {
        String ticketText = credential(conduit);
        Ticket ticket = ticketText == null ? null : TICKETS.get(SecureTokens.sha256Hex(ticketText));
        if (ticket == null) {
            return refused(conduit, 401, "unknown");
        }
        if (Now.instant().isAfter(ticket.until)) {
            TICKETS.remove(SecureTokens.sha256Hex(ticketText));
            return refused(conduit, 401, "expired");
        }
        Body body = bodyOf(conduit, STEP_BODY_BYTES);
        if (body.refused() != null) {
            return body.refused();
        }
        MoveKeys.Derived keys = MoveKeys.derive(ticket.half.own(), ticket.sourceHalf, ticketText);
        String code = text(body.map().get("code"));
        String source = text(body.map().get("source"));
        long size = body.map().get("size") instanceof Number number ? number.longValue() : -1L;
        if (size <= 0) {
            return refused(conduit, 400, "body");
        }
        synchronized (ticket) {
            if (ticket.spent) {
                return refused(conduit, 403, "spent");
            }
            if (!ticket.code.equals(code)) {
                return refused(conduit, 403, "other_app");
            }
            if (!ticket.source.equals(source)) {
                return refused(conduit, 403, "other_source");
            }
            if (keys == null || !SecureTokens.constantTimeEquals(keys.proof(openProof(ticketText, code, source,
                    size)), text(body.map().get("proof")))) {
                return refused(conduit, 403, "proof");
            }
            try {
                requireStagingRoom(size, ticket.address ? 1 : 2);
            } catch (RuntimeException noRoom) {
                return refused(conduit, 507, "room");
            }
            ticket.spent = true;
        }
        String transfer = SecureTokens.randomToken(32);
        Path folder;
        try {
            folder = DatabaseBackups.ownerOnlyDirectory(InstanceBackups.stagingRoot(), stagingPrefixOf(code));
            Files.createFile(folder.resolve("archive.hib"));
        } catch (IOException | RuntimeException unwritable) {
            return refused(conduit, 503, "staging");
        }
        TRANSFERS.put(SecureTokens.sha256Hex(transfer), new Transfer(ticket, ticketText, keys, folder, size));
        return new JsonResult<>(Map.of("transfer", transfer));
    }

    /** Appends one part of the archive to its open transfer: at the offset received so far, within its size. */
    static @NonNull ActionResult<Object> part(@NonNull Conduit conduit) {
        Transfer transfer = transferOf(credential(conduit));
        if (transfer == null) {
            return refused(conduit, 401, "unknown");
        }
        Body body = bodyOf(conduit, PART_BODY_BYTES);
        if (body.refused() != null) {
            return body.refused();
        }
        synchronized (transfer) {
            long offset = body.map().get("offset") instanceof Number number ? number.longValue() : -1L;
            byte[] data;
            try {
                data = Base64.getDecoder().decode(String.valueOf(body.map().get("data")));
            } catch (IllegalArgumentException unreadable) {
                return refused(conduit, 400, "part");
            }
            if (transfer.landing || offset != transfer.received) {
                return refused(conduit, 409, "offset");
            }
            if (data.length > PART_BYTES || transfer.received + data.length > transfer.size) {
                return refused(conduit, 413, "past_size");
            }
            try (OutputStream out = Files.newOutputStream(transfer.file, StandardOpenOption.APPEND)) {
                checkpointPart.accept(transfer);
                out.write(data);
            } catch (IOException | RuntimeException unwritable) {
                return refused(conduit, 503, "staging");
            }
            transfer.received += data.length;
            return new JsonResult<>(Map.of(RECEIVED, transfer.received));
        }
    }

    /**
     * Orders the landing of the archive its transfer received, exactly its declared size, and answers at once; the
     * landing (checksum, decryption, the app restored under its name and code and started, its sites, addresses and
     * certificates; anything failing takes all of it back) runs on its own thread, and {@link #landing} says how it
     * stands.
     */
    static @NonNull ActionResult<Object> land(@NonNull Conduit conduit) {
        Transfer transfer = transferOf(credential(conduit));
        if (transfer == null) {
            return refused(conduit, 401, "unknown");
        }
        Body body = bodyOf(conduit, STEP_BODY_BYTES);
        if (body.refused() != null) {
            return body.refused();
        }
        Duration patience = body.map().get("patience_ms") instanceof Number millis && millis.longValue() > 0
            ? Duration.ofMillis(millis.longValue()) : null;
        checkpointLandOrder.accept(transfer);
        synchronized (transfer) {
            // A transfer an abort or a settle removed meanwhile ended: a landing ordered on it would run untracked.
            if (!TRANSFERS.containsValue(transfer)) {
                return new JsonResult<>(transfer.ticket.told(Map.of("refusal", StoredRefusalWords.line(
                    HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_transfer_ended")
                        .withArg("server", LinkedServers.ownName())))));
            }
            if (transfer.landing) {
                return refused(conduit, 409, "landing");
            }
            if (transfer.received != transfer.size) {
                return refused(conduit, 409, "size");
            }
            transfer.ordered(patience);
            transfer.at(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_landing_checking")
                .withArg("server", LinkedServers.ownName()).withArg("size", transfer.size),
                AppMoves.expectedFor(transfer.size));
        }
        String sha = text(body.map().get("sha256"));
        try {
            // AIDEV-NOTE: declared over this link call, which no one signed in to: the landing job carries the
            // attribution its scheduler had (Accountability's carrier), which would otherwise be this call's, an
            // anonymous visitor's ("Someone not signed in changed ..." in Activity). Its saves are the mover's.
            AccessContext person = transfer.ticket.person;
            ExecutionIdentity.run(ExecutionIdentity.caller(person, CallerChannel.of(person)),
                () -> LANDINGS.get().fireAndForget(() -> landOrdered(transfer, sha)));
        } catch (RuntimeException unstarted) {
            synchronized (transfer) {
                transfer.landing = false;
            }
            Blast.log("MOVE: a landing could not start here -", HohenheimViolations.reasonOf(unstarted));
            return refused(conduit, 503, "landing");
        }
        return new JsonResult<>(Map.of("landing", true));
    }

    /** How the landing a transfer was ordered stands; its credential alone says which, no body is read. */
    static @NonNull ActionResult<Object> landing(@NonNull Conduit conduit) {
        Transfer transfer = transferOf(credential(conduit));
        if (transfer == null) {
            return refused(conduit, 401, "unknown");
        }
        // Past the patience its source told, it takes itself back, as that source orders it once it counted it.
        if (transfer.outlasted()) {
            transfer.abandon();
        }
        return new JsonResult<>(transfer.state());
    }

    /** {@link #land}'s landing, on its own thread: its end is kept on the transfer, its staging removed. */
    private static void landOrdered(@NonNull Transfer transfer, @Nullable String sha) {
        Map<String, Object> answer = new LinkedHashMap<>();
        try {
            checkpointReceived.accept(transfer.file);
            // AIDEV-NOTE: the sha256 is the sender's own word for what it sent, never the master's guarantee: it
            // tells a transfer that lost or mangled bytes in words before the archive opens. The archive is AES-GCM
            // under the move's keys, so a tampered byte fails its tag in openVerified whatever the sha says.
            if (!SecureTokens.sha256Hex(transfer.file).equals(sha)) {
                answer.put("refusal", StoredRefusalWords.line(HohenheimMicrocopy.INSTANCE_MIGRATE.of(
                    "move_server_checksum")));
                return;
            }
            transfer.at(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_landing_opening")
                .withArg("server", LinkedServers.ownName()), AppMoves.expectedFor(transfer.size));
            AccessContext person = transfer.ticket.person;
            answer.putAll(ExecutionIdentity.supply(ExecutionIdentity.caller(person, CallerChannel.of(person)), () ->
                // What it creates keeps the reach its home gave it, never the rank of the person moving it.
                OperatorTrustedWrites.landing(() -> {
                    try {
                        return transfer.ticket.address ? landAddress(transfer) : landHere(transfer);
                    } catch (IOException unreadable) {
                        throw new UncheckedIOException(unreadable);
                    }
                })));
        } catch (IOException | RuntimeException failed) {
            Blast.log("CLUSTER: a move's landing failed -", HohenheimViolations.reasonOf(failed));
            MoveSubject subject = MoveSubject.byCode(transfer.ticket.code);
            Row landed = landedOf(transfer.ticket.code, transfer.ticket.source);
            if (landed != null && subject != null) {
                // Its landing's transaction committed: it IS landed, and what failed after it is a finding on the
                // landed app, never a failed landing its source would start the app again for.
                answer.put("landed", true);
                answer.put("code", transfer.ticket.code);
                answer.putAll(hostOf(subject.hostId(landed)));
                answer.put("finding", StoredRefusalWords.line(HohenheimMicrocopy.INSTANCE_MIGRATE
                    .of("move_server_landed_finding").withArg("server", LinkedServers.ownName())
                    .withArg("reason", HohenheimViolations.reasonOf(failed))));
            } else if (MoveSubject.arrival(transfer.ticket.code, transfer.ticket.source) != null) {
                // What it made here was not all taken back: said neither failed nor abandoned, so its source never
                // starts the app beside it; the record stays arriving and the settle takes it back (settled).
                Blast.log("MOVE: the landing that failed here left its record; it is taken back when its source"
                    + " settles the move");
            } else if (transfer.abandoned()) {
                answer.put("abandoned", true);
            } else {
                answer.put("refusal", wordsLine(failed));
            }
        } finally {
            FileTrees.deleteQuietly(transfer.folder);
            transfer.end(answer);
            Blast.log("MOVE: a landing here ended,", answer.containsKey("refusal") ? "not landed"
                : Boolean.TRUE.equals(answer.get("abandoned")) ? "taken back as its source asked"
                : answer.containsKey("landed") ? "landed" : "unsettled");
        }
    }

    /**
     * Throws away an open transfer and what it received; told of a landing ordered here, has it take itself back
     * ({@link Transfer#abandon}) and answers how it stands. Its credential alone says which, no body is read.
     */
    static @NonNull ActionResult<Object> abort(@NonNull Conduit conduit) {
        Transfer transfer = transferOf(credential(conduit));
        if (transfer == null) {
            return refused(conduit, 401, "unknown");
        }
        boolean ordered;
        synchronized (transfer) {
            ordered = transfer.landing;
            if (!ordered) {
                TRANSFERS.values().remove(transfer);
            }
        }
        if (ordered) {
            return new JsonResult<>(transfer.abandon());
        }
        FileTrees.deleteQuietly(transfer.folder);
        return new JsonResult<>(Map.of(ABORTED, Files.notExists(transfer.folder)));
    }

    /**
     * Says how the move of the app {@code code} from {@code source} stands here, settling it: {@code landed} (it
     * runs here, with its host and addresses), {@code landing} (its landing runs now: ask again), else what it left
     * here is taken back and the answer is {@code none} (nothing of it stays) or {@code pending} (a take-back that
     * failed: ask again). Asking again changes nothing more.
     *
     * AIDEV-NOTE: only what came from {@code source} is touched, and only {@code source} hears where the app landed
     * (the record keeps it, {@link InstanceModel#MOVED_FROM}): the master names the source by the link that asked it
     * to settle (AppMoveOrders.settle reads that link's identity, never a body), and passes it in its own call, whose
     * body this server reads only from its master (ClusterHandlers), so a server can settle its own moves alone. After
     * a restart the open tickets and transfers are gone, so the stored {@link InstanceModel#MOVE_FROM} is what tells
     * an arrival that never finished, in the trash or not (MoveSubject.arrival).
     */
    static @NonNull Map<String, Object> settled(@NonNull String code, @NonNull String source) {
        for (Transfer transfer : List.copyOf(TRANSFERS.values())) {
            if (!transfer.ticket.code.equals(code) || !transfer.ticket.source.equals(source)) {
                continue;
            }
            // Past the patience its source told, it takes itself back: a source that restarted meanwhile settles
            // through here.
            if (transfer.outlasted()) {
                transfer.abandon();
            }
            synchronized (transfer) {
                if (transfer.landing && transfer.ended == null) {
                    return transfer.state();
                }
                TRANSFERS.values().remove(transfer);
            }
            FileTrees.deleteQuietly(transfer.folder);
        }
        TICKETS.values().removeIf(ticket -> ticket.code.equals(code) && ticket.source.equals(source));
        Row landed = landedOf(code, source);
        MoveSubject subject = MoveSubject.byCode(code);
        if (landed != null && subject != null) {
            Map<String, Object> answer = new LinkedHashMap<>();
            answer.put("state", "landed");
            answer.putAll(hostOf(subject.hostId(landed)));
            answer.put(MovedSites.LANDED_SLUGS, MovedSites.landedSlugs(subject.sites()));
            return answer;
        }
        MoveSubject arrival = MoveSubject.arrival(code, source);
        if (arrival == null) {
            return Map.of("state", "none");
        }
        boolean removed = ExecutionIdentity.supplyDetachedAsSystem(HohenheimSystemPurposes.APP_MOVE_SETTLE,
            () -> arrival.takeBack(null));
        return Map.of("state", removed ? "none" : "pending");
    }

    /**
     * Boot recovery: sweeps the move staging an earlier process left and takes back every arrival it left half
     * landed, as a failed landing does.
     */
    static void recoverInterrupted() {
        DatabaseBackups.sweepLeftovers(InstanceBackups.stagingRoot(), STAGING_PREFIX);
        for (MoveSubject arrival : MoveSubject.arrivals()) {
            Row row = arrival.row();
            if (row == null || BootSettle.writtenByThisProcess(arrival.createdAt(row))) {
                continue;
            }
            boolean removed = ExecutionIdentity.supplyDetachedAsSystem(HohenheimSystemPurposes.APP_MOVE_SETTLE,
                () -> arrival.takeBack(null));
            Blast.log("MOVE: an arrival an earlier process left half landed,", arrival.name(row),
                removed ? "was taken back" : "could not be taken back yet; its source settles it again");
        }
    }

    /**
     * Takes back an arrival and then the databases and Git connection copies it landed with: what a failed landing
     * would have removed.
     */
    static boolean abandonWithDatabases(int arrivalId) {
        List<Integer> databases = CarriedDatabases.arrivedWith(arrivalId);
        boolean removed = new InstanceBackups().abandonArrival(arrivalId);
        if (removed) {
            CarriedDatabases.takeBack(databases);
            // Only the copies this arrival noted it made, never a row its unfinished settings name by a number.
            MovedConnections.takeBackMadeBy(arrivalId);
        }
        return removed;
    }

    /** @return the record here of the app or address {@code code} that landed from {@code source}, null for none */
    private static @Nullable Row landedOf(@NonNull String code, @NonNull String source) {
        MoveSubject subject = MoveSubject.byCode(code);
        return subject == null ? null : subject.landedFrom(source);
    }

    /** {@link #land}'s body, as the person the master spoke for. */
    private static @NonNull Map<String, Object> landHere(@NonNull Transfer transfer) throws IOException {
        Path work = transfer.folder.resolve("open");
        BackupArchive.Opened opened = BackupArchive.openVerified(transfer.file, work,
            transfer.keys.archive(transfer.ticketText));
        try {
            Map<String, Object> moved = opened.manifest().moved();
            if (moved == null || !transfer.ticket.code.equals(moved.get("code"))) {
                throw new IOException("The archive carries another app than its ticket");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> sites = moved.get("sites") instanceof Map<?, ?> map ? (Map<String, Object>) map
                : Map.of();
            Map<String, Object> answer = new LinkedHashMap<>();
            // A site an earlier build sent without its own guard is refused before anything of it lands here.
            MovedSites.refuseUnguarded(sites);
            // What a move away left of this very app here, read before the landing adopts its code again.
            MoveSubject left = leftoverOf(transfer.ticket.code);
            Row leftover = left == null ? null : left.row();
            CarriedDatabases.Landing databases = new CarriedDatabases.Landing();
            MovedConnections.Landing connections = new MovedConnections.Landing();
            List<Map<String, Object>> carried = CarriedDatabases.listed(moved.get(CarriedDatabases.DATABASES));
            List<String> loaded = carried.stream().map(database -> String.valueOf(database.get("name"))).toList();
            Microcopy restoring = HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_landing_restoring")
                .withArg("server", LinkedServers.ownName()).withArg("name", opened.manifest().instanceName());
            // Its files are restored and it is started: the floor every landing is given beside its bytes.
            Duration restoringExpected = AppMoves.patienceFor(transfer.size);
            transfer.at(restoring, restoringExpected);
            InstanceBackups.Restored restored;
            try {
                restored = new InstanceBackups().restoreMoved(opened, work, transfer.ticket.serverId,
                    transfer.ticket.code, transfer.ticket.source,
                    leftover == null ? null : leftover.get(InstanceModel.ID), LinkedServers.ownName(), appId -> {
                        // Its Git connection lands and its settings name it here before anything builds from them.
                        MovedConnections.land(moved, appId, connections);
                        // Its databases land and attach before its first start reads its environment.
                        if (!loaded.isEmpty()) {
                            transfer.at(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_landing_databases")
                                .withArg("server", LinkedServers.ownName()).withArg("count", loaded.size())
                                .withArg("databases", String.join(", ", loaded)),
                                AppMoves.expectedFor(CarriedDatabases.bytesOf(carried)));
                        }
                        try {
                            CarriedDatabases.land(moved, CarriedDatabases.inArchive(opened, work),
                                transfer.keys.archive(transfer.ticketText), appId, transfer.ticket.serverId, leftover,
                                work.resolve("aside"), databases);
                        } catch (IOException failed) {
                            throw new UncheckedIOException(failed);
                        }
                        if (!loaded.isEmpty()) {
                            transfer.at(restoring, restoringExpected);
                        }
                    }, appId -> {
                        // A release-managed app runs as its serving release; any other app runs as itself.
                        Row app = Models.get(InstanceModel.class).findById(appId);
                        Integer runs = app == null ? null : ApplicationReleases.consumerInstanceOf(appId);
                        Row running = runs == null ? null : Models.get(InstanceModel.class).findById(runs);
                        if (running == null || !InstanceModel.STATUS_RUNNING.equals(running.get(InstanceModel.STATUS))
                                || !new InstanceService().resolve(runs).liveStatus().running()) {
                            throw new IllegalStateException("The moved app does not run here");
                        }
                        // The containers that run its image land beside it, following it; one that fails takes the
                        // whole landing back (MovedFollowers).
                        List<MovedFollowers.Landed> followers = MovedFollowers.land(opened, work, moved,
                            transfer.keys.archive(transfer.ticketText), transfer.ticket.serverId,
                            transfer.ticket.source, appId);
                        try {
                            // Read before the landing's transaction, which must be the last thing here that can
                            // fail: once it committed the app has landed, and a failure after it would take a landed
                            // app back.
                            Map<String, Object> host = hostOf(transfer.ticket.serverId);
                            // From here it ends landed: an abandon told before ends it now, one told after is
                            // refused.
                            transfer.pass();
                            checkpointPast.accept(transfer);
                            // Its sites and the end of its arrival in one transaction: from here on it has landed.
                            Models.get(InstanceModel.class).getResolvedDatasource().withTransaction(transaction -> {
                                MovedSites.land(sites, appId, leftover == null ? null
                                    : leftover.get(InstanceModel.ID));
                                MovedFollowers.landed(followers);
                                // An earlier source reads the sites that landed unguarded: none, this build refuses
                                // them.
                                answer.put("left_behind", List.of());
                                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(appId))
                                    .assign(InstanceModel.MOVE_FROM, (Object) null).updateAll();
                                MovedConnections.landedHere(appId);
                            });
                            checkpointLanded.accept(transfer);
                            answer.put("landed", true);
                            answer.put("code", transfer.ticket.code);
                            answer.putAll(host);
                            answer.put(MovedSites.LANDED_SLUGS, MovedSites.landedSlugs(
                                new MoveSubject.App(appId).sites()));
                        } catch (RuntimeException failed) {
                            if (landedOf(transfer.ticket.code, transfer.ticket.source) == null) {
                                MovedFollowers.takeBack(followers);
                            }
                            throw failed;
                        }
                    });
            } catch (RuntimeException failed) {
                // The app was taken back as the landing failed; the databases it landed with follow it, and the
                // leftover's databases it set aside come back, and so do the copies of its Git connections. A landing
                // whose transaction committed is landed: its databases and copies stay with it (landOrdered says what
                // failed after it).
                if (landedOf(transfer.ticket.code, transfer.ticket.source) == null) {
                    CarriedDatabases.takeBack(databases);
                    MovedConnections.takeBack(connections);
                }
                throw failed;
            }
            if (leftover != null) {
                answer.put("replaced", replaceLeftover(Objects.requireNonNull(left), leftover,
                    transfer.ticket.person));
            }
            // The pool it landed on when this server lacks the one it had there (InstancePlacement.poolOnArrival).
            if (restored.poolMoved() != null) {
                answer.put("pool", StoredRefusalWords.line(restored.poolMoved()));
            }
            // Whether its template link held here: a template binds to one server's catalog (MoveLosses).
            Row landedApp = Models.get(InstanceModel.class).findById(restored.instanceId());
            answer.put("template_bound", landedApp != null && landedApp.get(InstanceModel.TEMPLATE_ID) != null);
            return answer;
        } finally {
            // The transfer's folder holding it goes after the landing anyway: failing here fails no landing.
            FileTrees.deleteQuietly(opened.zip());
        }
    }

    /**
     * @return what a move away left of the app or address {@code code} in this server's trash, null for none: its
     *         code's earlier spelling still names it until it lands here again
     */
    static @Nullable MoveSubject leftoverOf(@NonNull String code) {
        MoveSubject subject = MoveSubject.byCode(code);
        return subject != null && subject.leftover() != null ? subject : null;
    }

    /** @return what moves away left here of the addresses of their own of those codes, for each that left one */
    private static @NonNull List<MoveSubject> leftoversOf(@NonNull List<String> codes) {
        return codes.stream().filter(MovedAddress::namesAddress).map(AppMoveReceiver::leftoverOf)
            .filter(Objects::nonNull).toList();
    }

    /**
     * {@link #land}'s body for an address of its own and those that go along with it (MovedSharers), as the person the
     * master spoke for: the archive read to its end first, so nothing is made of one that does not hold what was named,
     * and the room for their files judged again; their records land arriving (not served), their files land in this
     * server's own site-files place, are counted, and only then do they end arriving, all at once, their codes adopted
     * in that same last transaction: landed.
     *
     * AIDEV-NOTE: two transactions, never one lasting as long as the files take: the records, then the codes and the
     * end of the arrival (MovedSites.landAddress). Anything failing between takes every arriving address back, their
     * files with them (its purge, SiteFiles.removeAllOf), and each leftover here keeps its codes and gets its slug
     * back.
     */
    private static @NonNull Map<String, Object> landAddress(@NonNull Transfer transfer) throws IOException {
        BackupKeys keys = transfer.keys.archive(transfer.ticketText);
        String code = transfer.ticket.code;
        String source = transfer.ticket.source;
        // The count and bytes its source named in the archive; those at the ticket were its room, judged then.
        MovedAddress.Verified verified = MovedAddress.verify(transfer.file, keys, code);
        // An upload its source admitted after the ticket is in the archive and was in no count then: judged now.
        MovedAddress.requireRoomForFiles(verified.bytes());
        @SuppressWarnings("unchecked")
        Map<String, Object> carried = verified.moved().get("sites") instanceof Map<?, ?> map
            ? new LinkedHashMap<>((Map<String, Object>) map) : new LinkedHashMap<>();
        List<Map<String, Object>> sites = new ArrayList<>();
        for (Object wire : carried.get("sites") instanceof List<?> listed ? listed : List.of()) {
            if (wire instanceof Map<?, ?> site) {
                @SuppressWarnings("unchecked")
                Map<String, Object> landed = new LinkedHashMap<>((Map<String, Object>) site);
                landed.put(SiteModel.SETTINGS.getName(), MovedAddress.landedSettings(landed.get(
                    SiteModel.SETTINGS.getName())));
                sites.add(landed);
            }
        }
        carried.put("sites", sites);
        // A site an earlier build sent without its own guard is refused before anything of it lands here.
        MovedSites.refuseUnguarded(carried);
        List<String> codes = new ArrayList<>(List.of(code));
        codes.addAll(Tree.stringList(carried, MovedSites.SHARERS, "sites"));
        List<MoveSubject> left = leftoversOf(codes);
        List<Row> leftovers = left.stream().map(own -> Objects.requireNonNull(own.row(), "a leftover")).toList();
        transfer.at(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_landing_files")
            .withArg("server", LinkedServers.ownName()).withArg("count", verified.sizes().size())
            .withArg("size", verified.bytes()), AppMoves.patienceFor(verified.bytes()));
        Map<String, Object> arriving = new LinkedHashMap<>();
        arriving.put(SiteMoveFacts.MOVE_FROM, source);
        arriving.put(SiteMoveFacts.MOVE_CODE, code);
        if (codes.size() > 1) {
            arriving.put(SiteMoveFacts.MOVE_CODES, codes);
        }
        MovedSites.AddressLanding[] landing = new MovedSites.AddressLanding[1];
        Models.get(SiteModel.class).getResolvedDatasource().withTransaction(transaction ->
            landing[0] = MovedSites.landAddress(carried, codes, leftovers, arriving));
        Map<String, Integer> siteIds = landing[0].siteIds();
        int siteId = siteIds.get(code);
        Map<String, Object> answer = new LinkedHashMap<>();
        // An earlier source reads the sites that landed unguarded: none, this build refuses them.
        answer.put("left_behind", List.of());
        // Its records are here, not served (disabled) and arriving: a write to its files is refused in the move's words.
        checkpointArriving.accept(siteId);
        try {
            MovedAddress.land(transfer.file, keys, verified, code, siteIds, path -> {
                if (transfer.abandoned()) {
                    throw new Abandoned();
                }
            });
            transfer.pass();
            checkpointPast.accept(transfer);
            Map<String, Object> landed = new LinkedHashMap<>();
            landed.put(SiteMoveFacts.MOVE_FROM, null);
            landed.put(SiteMoveFacts.MOVE_CODE, null);
            landed.put(SiteMoveFacts.MOVE_CODES, null);
            landed.put(SiteMoveFacts.MOVE_CERTIFICATES, null);
            landed.put(SiteMoveFacts.MOVE_ACCESS_LISTS, null);
            landed.put(SiteMoveFacts.MOVED_FROM, source);
            // Their codes, their leftovers' forwards and the end of their arrival together: from here on it has landed.
            Models.get(SiteModel.class).getResolvedDatasource().withTransaction(transaction ->
                SiteMoveFacts.byMove(() -> {
                    landing[0].finish().forEach(Runnable::run);
                    siteIds.values().forEach(landedId -> SiteMoveFacts.write(landedId, landed));
                    return null;
                }));
            checkpointLanded.accept(transfer);
        } catch (IOException | RuntimeException failed) {
            if (landedOf(code, source) == null) {
                takeBackAddress(siteId, transfer.ticket.person);
            }
            throw failed;
        }
        answer.put("landed", true);
        answer.put("code", code);
        answer.putAll(hostOf(HostModel.localHostId()));
        answer.put(MovedSites.LANDED_SLUGS, MovedSites.landedSlugs(Set.copyOf(siteIds.values())));
        if (!leftovers.isEmpty()) {
            boolean replaced = true;
            for (int index = 0; index < left.size(); index++) {
                replaced &= replaceLeftover(left.get(index), leftovers.get(index), transfer.ticket.person);
            }
            answer.put("replaced", replaced);
        }
        return answer;
    }

    /**
     * Takes back an address that never finished arriving, with those that arrive in the same move (MovedSharers):
     * exactly what their landing made here (the records with their addresses, redirects and protected paths, the
     * certificates it noted it made, their files) and nothing that was here before it; the leftover of an earlier move
     * away of each gets its slug back, whoever takes it back.
     *
     * AIDEV-NOTE: always as the system, whoever asks: it is the move's own work, which its gate authorized when the
     * move was asked, and the person a landing runs for (on a managed server, the master's operator spoken for) may
     * not reach by its scoped reads a record still arriving; read so, the take-back found nothing and said it was done.
     *
     * @param person the person the move runs for, null for the system's settle and the boot
     * @return whether all of them are gone
     */
    static boolean takeBackAddress(int siteId, @Nullable AccessContext person) {
        return ExecutionIdentity.supplyDetachedAsSystem(HohenheimSystemPurposes.APP_MOVE_SETTLE,
            () -> takeBackArriving(siteId, person));
    }

    /** {@link #takeBackAddress}'s body, as the system. */
    private static boolean takeBackArriving(int siteId, @Nullable AccessContext person) {
        List<Row> arriving = arrivingWith(siteId);
        if (arriving.isEmpty()) {
            return true;
        }
        List<String> codes = new ArrayList<>();
        Set<Integer> certificates = new LinkedHashSet<>();
        Set<Integer> lists = new LinkedHashSet<>();
        try {
            // Every one out of the routes and the lists first, then all of them gone in one transaction: a boot or a
            // settle that finds some of them left finds them arriving still, and takes back the rest.
            for (Row site : arriving) {
                SiteMoveFacts.codesArriving(site).stream().filter(code -> !codes.contains(code)).forEach(codes::add);
                certificates.addAll(SiteMoveFacts.certificatesMade(site));
                lists.addAll(SiteMoveFacts.accessListsOf(site));
                // Its names still serve on the server it came from: its take-back releases none of them here.
                if (!SiteModel.SOFT_DELETE.isTrashed(site)) {
                    MoveWork.runSite(site.get(SiteModel.ID),
                        () -> DnsClaimReleases.handingOn(() -> SiteOperationHandlers.deleteSite(site)));
                }
            }
            checkpointTakenBack.accept(siteId);
            Models.get(SiteModel.class).getResolvedDatasource().withTransaction(transaction -> {
                for (Row site : arriving) {
                    Row trashed = StoredRows.byId(Models.get(SiteModel.class), site.get(SiteModel.ID));
                    // Its addresses, redirects and protected paths go with it (SiteModel.cascadeDomainRows).
                    if (trashed != null) {
                        MoveWork.runSite(site.get(SiteModel.ID), () -> SiteModel.SOFT_DELETE.forceDelete(trashed));
                    }
                }
                for (Row certificate : certificates.isEmpty() ? List.<Row>of() : Models.get(CertificateModel.class)
                        .find().noCache().where(CertificateModel.ID.in(List.copyOf(certificates))).all()) {
                    Models.get(CertificateModel.class).delete(certificate);
                }
                // The access lists they landed with go with their rules (AccessRuleCascades), but one a live record
                // here was pointed at meanwhile (only a build without their gate lets that happen): it stays.
                Set<Integer> unheld = MovedSites.namedOnlyBy(lists, Set.of());
                for (Row list : unheld.isEmpty() ? List.<Row>of() : Models.get(AccessListModel.class).find()
                        .noCache().where(AccessListModel.ID.in(List.copyOf(unheld))).all()) {
                    Models.get(AccessListModel.class).delete(list);
                }
                if (unheld.size() < lists.size()) {
                    Blast.log("MOVE: the take-back of an arriving address kept the access lists here that a"
                        + " record here was pointed at meanwhile -", lists, "less", unheld);
                }
            });
        } catch (RuntimeException refused) {
            Blast.log("MOVE: an arriving address could not be taken back -", HohenheimViolations.reasonOf(refused),
                person == null ? "" : "(as the person the move runs for)");
            return false;
        }
        for (Row site : arriving) {
            if (StoredRows.byId(Models.get(SiteModel.class), site.get(SiteModel.ID)) != null) {
                return false;
            }
        }
        for (MoveSubject left : leftoversOf(codes)) {
            Row leftover = Objects.requireNonNull(left.row(), "a leftover");
            try {
                MovedSites.restoreSlug(leftover);
            } catch (RuntimeException kept) {
                Blast.log("MOVE: the leftover", leftover.get(SiteModel.NAME), "keeps the slug the landing gave it -",
                    HohenheimViolations.reasonOf(kept));
            }
        }
        return true;
    }

    /** @return the arriving address {@code siteId} and those its move lands with it, trashed or not; none once gone */
    private static @NonNull List<Row> arrivingWith(int siteId) {
        Row site = StoredRows.byId(Models.get(SiteModel.class), siteId);
        if (site == null) {
            return List.of();
        }
        String source = SiteMoveFacts.of(site, SiteMoveFacts.MOVE_FROM);
        String code = SiteMoveFacts.of(site, SiteMoveFacts.MOVE_CODE);
        if (source == null || code == null) {
            return List.of(site);
        }
        return Models.get(SiteModel.class).find().withTrashed().noCache().where(SiteModel.INSTANCE_ID.isNull()).all()
            .stream().filter(other -> source.equals(SiteMoveFacts.of(other, SiteMoveFacts.MOVE_FROM))
                && code.equals(SiteMoveFacts.of(other, SiteMoveFacts.MOVE_CODE))).toList();
    }

    /**
     * Deletes for good what a move away left of the app or address that just landed here again: what it left of the
     * containers that went along with an app first, each as the app, then the app's trashed sites with their
     * addresses, then its record with its folders and snapshots, its backups kept; an address's record with its own;
     * as the trash's own delete for good.
     *
     * AIDEV-NOTE: only once the landing succeeded, so a landing that fails leaves the leftover as it was; as the
     * person the move runs for, whose operator gate the trash's delete asks. A refused delete leaves it in the trash,
     * said in the outcome, and never undoes the landing.
     *
     * @param left what the leftover is, read before the landing took its code
     * @return whether the leftover is gone
     */
    private static boolean replaceLeftover(@NonNull MoveSubject left, @NonNull Row leftover,
                                           @NonNull AccessContext person) {
        try {
            left.purge(leftover, person);
            return true;
        } catch (RuntimeException refused) {
            Blast.log("MOVE: the leftover", left.name(leftover), "stays in the trash -",
                HohenheimViolations.reasonOf(refused));
            return false;
        }
    }

    /** @return the host's name and public addresses, as an answer carries them */
    private static @NonNull Map<String, Object> hostOf(@Nullable Integer serverId) {
        Map<String, Object> host = new LinkedHashMap<>();
        Row row = serverId == null ? null : Models.get(HostModel.class).findById(serverId);
        host.put("host", serverId == null ? null : HostModel.nameOf(serverId));
        host.put("ipv4", row == null ? null : row.get(HostModel.PUBLIC_IPV4));
        host.put("ipv6", row == null ? null : row.get(HostModel.PUBLIC_IPV6));
        return host;
    }

    /** @return what the source proves it holds the move's keys over, at the open */
    static @NonNull String openProof(@NonNull String ticket, @Nullable String code, @Nullable String source,
                                     long size) {
        return "open\n" + ticket + "\n" + code + "\n" + source + "\n" + size;
    }

    /** @return the credential the call names as its bearer, null without one */
    private static @Nullable String credential(@NonNull Conduit conduit) {
        return text(ClusterHandlers.keyOf(conduit));
    }

    /** @return the open transfer the credential names, null for none open */
    private static @Nullable Transfer transferOf(@Nullable String token) {
        Transfer transfer = token == null ? null : TRANSFERS.get(SecureTokens.sha256Hex(token));
        if (transfer != null && expired(transfer)) {
            prune();
            return null;
        }
        return transfer;
    }

    /** A call's body: its JSON object, or the refusal that answers it. */
    private record Body(@NonNull Map<String, Object> map, @Nullable ActionResult<Object> refused) {
    }

    /** @return the call's JSON object, read no further than {@code maxBytes}; a named refusal for any other */
    @SuppressWarnings("unchecked")
    private static @NonNull Body bodyOf(@NonNull Conduit conduit, long maxBytes) {
        try {
            String text = conduit.getBodyAsString(maxBytes);
            Object parsed = text == null || text.isBlank() ? null : Zenit.DRY.parseJsonTree(text);
            if (parsed instanceof Map<?, ?> map) {
                return new Body((Map<String, Object>) map, null);
            }
            return new Body(Map.of(), refused(conduit, 400, "body"));
        } catch (RequestBodyTooLargeException tooLarge) {
            return new Body(Map.of(), refused(conduit, 413, "too_large"));
        } catch (RuntimeException unreadable) {
            return new Body(Map.of(), refused(conduit, 400, "body"));
        }
    }

    /**
     * @return whether the transfer is past its life: never while its landing runs, an ended landing {@link #LIFE}
     *         after its end, else its ticket's
     */
    private static boolean expired(@NonNull Transfer transfer) {
        Instant ended = transfer.endedAt;
        if (transfer.landing && ended == null) {
            return false;
        }
        return Now.instant().isAfter((ended != null ? ended : transfer.ticket.until).plus(LIFE));
    }

    /**
     * Forgets the tickets past their life and throws away the transfers past theirs with what they received: at each
     * mint, at each look-up of an expired one, and when a ticket's life and its transfer's after it ended.
     */
    private static void prune() {
        Instant now = Now.instant();
        TICKETS.values().removeIf(ticket -> now.isAfter(ticket.until));
        for (Transfer transfer : List.copyOf(TRANSFERS.values())) {
            synchronized (transfer) {
                if (transfer.landing && transfer.ended == null || !expired(transfer)) {
                    continue;
                }
                TRANSFERS.values().remove(transfer);
            }
            FileTrees.deleteQuietly(transfer.folder);
        }
    }

    /**
     * @return the failure's words as the wire carries them: unresolved, so the master's reader reads them; a body
     *         this build does not read is refused as one of another build
     */
    static @NonNull String wordsLine(@NonNull Throwable failure) {
        String line = failure instanceof TypedFormatException
            ? StoredRefusalWords.line(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_other_build"))
            : StoredRefusalWords.store(failure);
        if (line != null) {
            return line;
        }
        String wrapped = StoredRefusalWords.line(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_failed")
            .withArg("reason", HohenheimViolations.reasonOf(failure)));
        return wrapped == null ? "" : wrapped;
    }

    private static @NonNull ActionResult<Object> refused(@NonNull Conduit conduit, int status, @NonNull String why) {
        conduit.setResponseStatus(status);
        return new JsonResult<>(Map.of("refusal", why));
    }

    private static @Nullable String text(@Nullable Object value) {
        return value instanceof String text && !text.isBlank() ? text : null;
    }

    /** Forgets every ticket and transfer, for tests. */
    static void forgetAll() {
        TICKETS.clear();
        for (Transfer transfer : List.copyOf(TRANSFERS.values())) {
            FileTrees.deleteQuietly(transfer.folder);
        }
        TRANSFERS.clear();
    }

    /**
     * @return a target's ticket: the ticket, this server's half of the keys, the newest archive format it reads, the
     *         host the app lands on with its addresses, what was made ready for it, and which of the access lists and
     *         sign-in providers the plan named it lacks
     */
    static @NonNull Map<String, Object> ticketAnswer(@NonNull String ticket, @NonNull String half,
                                                     @Nullable String host, @Nullable String ipv4,
                                                     @Nullable String ipv6, @NonNull Object prepared,
                                                     @Nullable Object accessListsNamed,
                                                     @Nullable Object authProvidersNamed) {
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("ticket", ticket);
        answer.put("half", half);
        answer.put(READS, BackupManifest.FORMAT_VERSION);
        answer.put("host", host);
        answer.put("ipv4", ipv4);
        answer.put("ipv6", ipv6);
        answer.put("prepared", prepared);
        answer.put(MovedSites.CARRIES, landsAccessLists ? MovedSites.CARRIED : MovedSites.CARRIED.stream()
            .filter(part -> !part.equals(MovedSites.LISTS)).toList());
        answer.put(MovedSites.ACCESS_LISTS_LACKING, MovedSites.accessListsLacking(accessListsNamed));
        answer.put(MovedSites.AUTH_PROVIDERS_LACKING, MovedSites.authProvidersLacking(authProvidersNamed));
        return answer;
    }

    /**
     * The one rule of an archive a server does not read: its format above the newest one that server reads.
     *
     * @param manifest the format the source announced; none (a source before announcing) is judged by the archive's
     *                 own manifest where it lands
     * @param reads    the newest format the server reads; none (a build before saying it) reads up to
     *                 {@link BackupManifest#VERSION_WITHOUT_FOLDERS}
     * @return the words of a move refused before it starts, null when {@code server} reads the archive
     */
    static @Nullable Microcopy archiveUnread(@NonNull String server, @Nullable Object manifest, @Nullable Object reads) {
        if (!(manifest instanceof Number format)) {
            return null;
        }
        int read = reads instanceof Number number ? number.intValue() : BackupManifest.VERSION_WITHOUT_FOLDERS;
        if (format.intValue() <= read) {
            return null;
        }
        return HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_archive_unread").withArg("server", server)
            .withArg("format", format.intValue()).withArg("reads", read);
    }
}
