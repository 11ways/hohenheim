package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.dns.DnsNames;
import be.elevenways.hohenheim.server.dns.GeneratedDnsRecords;
import be.elevenways.hohenheim.server.dns.InternalDnsTxtPublisher;
import be.elevenways.hohenheim.server.dns.LinkedZones;
import be.elevenways.hohenheim.server.tls.DnsTxtRecord;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The ACME DNS-01 challenge records of a server written in a zone a server it is linked with answers as its primary,
 * over the link: the asking side's {@link LinkedZones}, and the answering side's {@link #answer}.
 *
 * AIDEV-NOTE: the answering side writes nothing but an {@code _acme-challenge} TXT row carrying an ACME digest, only
 * in a zone it is the primary of, only for a server it manages or is managed by (ClusterHandlers judges the key),
 * stamped as the internal publisher stamps its own (managed by ACME) and attributed as a generated ACME row declared
 * by the linked-server kind. A linked server's id is no integer, so the row names no declaring id: a row the asking
 * server never removed (it stopped mid-order, or the link went) is swept by its age alone ({@link #sweep}), never by
 * an id that is not there.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class LinkedChallenges implements LinkedZones {

    /** The one asking side of this process. */
    static final LinkedChallenges INSTANCE = new LinkedChallenges();

    /** The owner label every challenge name starts with (RFC 8555 section 8.4). */
    private static final String CHALLENGE_LABEL = "_acme-challenge.";

    /** An ACME DNS-01 value: the unpadded base64url SHA-256 digest of the key authorization. */
    private static final Pattern DIGEST = Pattern.compile("[A-Za-z0-9_-]{43}");

    /** How long a challenge row written for a linked server may stay: far past any order's validation. */
    static final Duration LEFT_AFTER = Duration.ofHours(1);

    /** The call's operations, as the wire names them. */
    static final String OP_HOLDS = "holds";
    static final String OP_PUBLISH = "publish";
    static final String OP_CLEANUP = "cleanup";

    /** What a challenge row written for a linked server is attributed to. */
    private static final GeneratedDnsRecords.Attribution ATTRIBUTION = new GeneratedDnsRecords.Attribution(
        GeneratedDnsRecords.SOURCE_ACME, LinkedServerModel.MODEL_ID.toString(), null);

    private LinkedChallenges() {
    }

    /** Lets the internal publisher write through the link; idempotent. */
    static void install() {
        LinkedZones.SEAM.installSole(INSTANCE);
    }

    // -- the asking side --------------------------------------------------------------------------------------------

    @Override
    public @Nullable Reach reach(@NonNull String fqdn) {
        List<Row> servers = new ArrayList<>();
        for (Row server : LinkedServers.all()) {
            if (!LinkedServers.stopsSending(server)) {
                servers.add(server);
            }
        }
        if (servers.isEmpty()) {
            return null;
        }
        List<String> silent = new ArrayList<>();
        List<String> refused = new ArrayList<>();
        List<String> looked = new ArrayList<>();
        List<String> without = new ArrayList<>();
        for (Row server : servers) {
            String name = nameOf(server);
            LinkCalls.Answer answer = call(server, OP_HOLDS, fqdn, null);
            if (answer instanceof LinkCalls.Answered answered && answered.status() == 200) {
                if (Boolean.TRUE.equals(answered.body().get("holds"))) {
                    return new Held(String.valueOf((Object) server.get(LinkedServerModel.ID)), name);
                }
                without.add(name);
            } else if (MasterReach.refusedBy(server, answer)) {
                looked.add(name);
            } else if (answer instanceof LinkCalls.Answered answered
                    && (answered.status() == 401 || answered.status() == 403)) {
                refused.add(name);
            } else {
                silent.add(name);
            }
        }
        // A silent server may hold the zone; a refusing one is told before a plain "none holds it".
        if (!silent.isEmpty()) {
            return new Missed(REFUSAL_SILENT, String.join(", ", silent));
        }
        if (!refused.isEmpty()) {
            return new Missed(REFUSAL_REFUSED, String.join(", ", refused));
        }
        // Whether one that lets this server only look holds the zone is not known: it writes no challenge for it.
        if (!looked.isEmpty()) {
            return new Missed(REFUSAL_ONLY_LOOKS, String.join(", ", looked));
        }
        return new Missed(REFUSAL_NOT_HOSTED, String.join(", ", without));
    }

    @Override
    public boolean publish(@NonNull Held held, @NonNull DnsTxtRecord record) {
        Map<String, Object> body = answered(held, OP_PUBLISH, record);
        if (!Boolean.TRUE.equals(body.get("holds"))) {
            throw new IllegalStateException(held.name() + " no longer answers a zone holding " + record.name());
        }
        return Boolean.TRUE.equals(body.get("served"));
    }

    @Override
    public void cleanup(@NonNull Held held, @NonNull DnsTxtRecord record) {
        answered(held, OP_CLEANUP, record);
    }

    /**
     * @return the holding server's answer to one write
     * @throws IllegalStateException naming the server and what came back, when it did not answer the write
     */
    private static @NonNull Map<String, Object> answered(@NonNull Held held, @NonNull String op,
                                                         @NonNull DnsTxtRecord record) {
        UUID id = Uuids.canonical(held.server());
        Row server = id == null ? null : LinkedServers.byId(id);
        if (server == null) {
            throw new IllegalStateException("The link with " + held.name() + " is gone; its zone takes no challenge");
        }
        LinkCalls.Answer answer = call(server, op, record.name(), record.value());
        if (answer instanceof LinkCalls.Answered answered && answered.status() == 200) {
            return answered.body();
        }
        throw new IllegalStateException(held.name() + " did not take the challenge's " + op + " for " + record.name()
            + ": " + (answer instanceof LinkCalls.Answered answered ? "HTTP " + answered.status()
                : ((LinkCalls.Failed) answer).failure().token()));
    }

    private static LinkCalls.@NonNull Answer call(@NonNull Row server, @NonNull String op, @NonNull String name,
                                                  @Nullable String value) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("op", op);
        body.put("name", DnsNames.canonicalName(name));
        if (value != null) {
            body.put("value", value);
        }
        return LinkCalls.challenge(server.get(LinkedServerModel.BASE_URL), server.get(LinkedServerModel.LINK_KEY),
            body);
    }

    /** @return its name for whoever reads an order's refusal, which is kept with the certificate: never a kept one's */
    private static @NonNull String nameOf(@NonNull Row server) {
        return ServerSight.nameToOthers(server);
    }

    // -- the answering side -----------------------------------------------------------------------------------------

    /**
     * Answers a linked server's challenge call, the key already judged: {@code holds} answers whether a zone this
     * server is the primary of holds the name, {@code publish} writes the value and answers {@code served} once this
     * server's own name server serves it, {@code cleanup} removes exactly that value and answers {@code removed}.
     *
     * @return the answer; null for a body that is no challenge call (a name that is no challenge name, a value that is
     *         no ACME digest, an unknown op)
     */
    static @Nullable Map<String, Object> answer(@NonNull Map<String, Object> body) {
        String name = body.get("name") instanceof String given ? DnsNames.canonicalName(given) : null;
        if (name == null || !name.startsWith(CHALLENGE_LABEL) || name.length() <= CHALLENGE_LABEL.length()
                || !name.equals(DnsNames.normalizeOwner(name)) || name.length() > 253) {
            return null;
        }
        InternalDnsTxtPublisher here = new InternalDnsTxtPublisher();
        Object op = body.get("op");
        if (OP_HOLDS.equals(op)) {
            return Map.of("holds", here.holdsHere(name));
        }
        if (!(body.get("value") instanceof String value) || !DIGEST.matcher(value).matches()) {
            return null;
        }
        DnsTxtRecord record = new DnsTxtRecord(name, value);
        if (OP_PUBLISH.equals(op)) {
            if (!here.holdsHere(name)) {
                return Map.of("holds", false, "served", false);
            }
            boolean served = written(() -> here.publishHere(record));
            return Map.of("holds", true, "served", served);
        }
        if (OP_CLEANUP.equals(op)) {
            return Map.of("removed", written(() -> here.cleanupHere(record)));
        }
        return null;
    }

    /** One write of the answering side, as ACME's own system work, under the attribution of a linked server's row. */
    private static <T> T written(@NonNull Written<T> write) {
        return ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.ACME, () -> {
            List<T> done = new ArrayList<>(1);
            try {
                GeneratedDnsRecords.as(ATTRIBUTION, () -> done.add(write.run()));
            } catch (RuntimeException failed) {
                throw failed;
            } catch (Exception failed) {
                throw new IllegalStateException(failed);
            }
            return done.get(0);
        });
    }

    @FunctionalInterface
    private interface Written<T> {
        T run() throws Exception;
    }

    /**
     * Removes the challenge rows written here for a linked server that are older than {@link #LEFT_AFTER}: an order
     * removes its own at once, so one this old was left by an order that never got to.
     *
     * @return how many rows went
     */
    public static int sweep() {
        List<Row> left = Models.get(DnsRecordModel.class).find().noCache()
            .where(DnsRecordModel.GENERATED_BY.eq(GeneratedDnsRecords.SOURCE_ACME))
            .and(DnsRecordModel.GENERATED_FOR_MODEL.eq(LinkedServerModel.MODEL_ID.toString()))
            .and(DnsRecordModel.GENERATED_AT.lt(Now.instant().minus(LEFT_AFTER))).all();
        if (!left.isEmpty()) {
            GeneratedDnsRecords.removeAll(left);
            Blast.log("ACME: swept", left.size(), "challenge records left by linked servers");
        }
        return left.size();
    }
}
