package be.elevenways.hohenheim.server.dns;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.model.DnsDyndnsCredentialModel;
import be.elevenways.hohenheim.model.DnsPeerModel;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.security.SecretShapes;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.Map;

/**
 * Dynamic DNS over the de-facto dyndns2 protocol: an A/AAAA record carries a
 * per-record update token, and a client (router, ddclient, ...) rewrites the
 * record's address by presenting the token. The record row is the single
 * source of truth, so an update flows through the normal serial bump ->
 * re-sign -> NOTIFY path and reaches secondaries within seconds.
 *
 * The credential lives in {@link DnsDyndnsCredentialModel} (its own table): a
 * credential row existing IS the record being dynamic, and only the digest is
 * at rest. Minting and revoking go through {@link #mintFor}/{@link #revokeFor},
 * the one write funnel.
 *
 * AIDEV-NOTE: {@code update} deliberately asks NO hostname-liveness question. A
 * per-update "the FQDN must be covered by a live site" predicate would break the
 * feature's primary use -- operator dyndns names (a home router) are not sites and
 * are covered by nothing. The token-outlives-the-claim problem is closed one tier
 * over instead: {@link DnsClaimReleases} deletes the credential row (and disables
 * the record) the moment a hostname's last covering domain row is released, so a
 * released name's token answers badauth here without this method ever asking
 * whose name it is.
 */
public final class DynamicDnsService {

    /** Wire token prefix, so a presented credential is recognizably ours. */
    public static final String TOKEN_MARKER = "hdyn_";

    /**
     * Marks a STORED value as a SHA-256 digest. The token is a live HTTP-Basic
     * password that drives DNS updates, so only its digest is ever at rest (the
     * hashed-bearer shape). The client presents the plaintext {@code hdyn_}
     * token; the service hashes what it is handed and looks the credential up BY
     * DIGEST.
     */
    private static final String DIGEST_PREFIX = "sha256:";

    /**
     * The dyndns2 answers, as Dyn's update API documents its return codes (help.dyn.com/remote-access-api/return-codes)
     * and the dyndns2 update addresses of others (afraid.org) answer them: THE closed set of the protocol, this
     * server answering with some of them and its own client (DynamicDnsClient) judging every one.
     *
     * AIDEV-NOTE: a closed set on purpose, fixed by the protocol; an answer none of these words is UNKNOWN (no
     * member), never one of them.
     */
    public enum Status {
        GOOD("good"), NOCHG("nochg"), BADAUTH("badauth"), NOHOST("nohost"), NOTFQDN("notfqdn"), DNSERR("dnserr"),
        NOTPRIMARY("!yours"), DONATOR("!donator"), NUMHOST("numhost"), ABUSE("abuse"), BADAGENT("badagent"),
        SERVER_TROUBLE("911");

        private final @NonNull String word;

        Status(@NonNull String word) {
            this.word = word;
        }

        /** @return its word on the wire */
        public @NonNull String word() {
            return this.word;
        }

        /**
         * @return what a client does after it, as the return codes page rules: a confirmed name reports again at its
         *         interval, a server error waits at least half an hour, and every other answer stops the name until a
         *         person changes what it names ("retrying automatically is abuse")
         */
        public @NonNull Then then() {
            return switch (this) {
                case GOOD, NOCHG -> Then.CONFIRMED;
                case DNSERR, SERVER_TROUBLE -> Then.WAIT;
                case BADAUTH, NOHOST, NOTFQDN, NOTPRIMARY, DONATOR, NUMHOST, ABUSE, BADAGENT -> Then.STOP;
            };
        }

        /** @return the member a word names, null for a word none of them is */
        public static @Nullable Status forWord(@Nullable String word) {
            for (Status status : values()) {
                if (status.word.equals(word)) {
                    return status;
                }
            }
            return null;
        }
    }

    /** What a client does after an answer. */
    public enum Then {
        CONFIRMED, WAIT, STOP
    }

    /** A dyndns2 result: the status plus the resolved IP for good/nochg replies. */
    public record UpdateResult(@NonNull Status status, @Nullable String ip) {
        /** The bare dyndns2 response line, e.g. {@code good 1.2.3.4} / {@code nochg 1.2.3.4} / {@code badauth}. */
        public @NonNull String wire() {
            return this.status.then() == Then.CONFIRMED ? this.status.word() + " " + this.ip : this.status.word();
        }

        /** @return the result a dyndns2 answer line says, null for a line that is none of them */
        public static @Nullable UpdateResult parse(@Nullable String wire) {
            String[] parts = wire == null ? new String[0] : wire.trim().split("\\s+", 2);
            Status status = parts.length == 0 ? null : Status.forWord(parts[0]);
            return status == null ? null : new UpdateResult(status, parts.length > 1 ? parts[1].trim() : null);
        }
    }

    private final DnsZoneStore store;

    public DynamicDnsService(@NonNull DnsZoneStore store) {
        this.store = store;
    }

    /** @return a fresh plaintext update token; only the mint action's one-shot toast ever sees it */
    public static @NonNull String mintToken() {
        return TOKEN_MARKER + SecureTokens.randomToken();
    }

    /** @return the stored form (digest) of a plaintext dyndns token */
    public static @NonNull String digest(@NonNull String plaintext) {
        return DIGEST_PREFIX + SecureTokens.sha256Hex(plaintext);
    }

    /**
     * @return true when the stored value is already a digest, not a legacy plaintext token
     *
     * AIDEV-NOTE: the COMPLETE shape is validated ({@code sha256:} + exactly 64
     * lowercase hex chars), never just the prefix -- a legacy plaintext token that
     * happens to start with "sha256:" must be hashed like any other plaintext,
     * not misclassified as a digest and silently invalidated (M091 relies on this
     * during the credential copy).
     */
    public static boolean isDigest(@Nullable String stored) {
        return SecretShapes.isSha256Digest(stored, DIGEST_PREFIX);
    }

    /** @return the credential row for a record, or null when the record is not dynamic */
    public static @Nullable Row credentialFor(@Nullable Integer recordId) {
        return recordId == null ? null
            : Models.get(DnsDyndnsCredentialModel.class).findFirst(DnsDyndnsCredentialModel.RECORD_ID, recordId);
    }

    /**
     * Arm (or re-key) a record's dyndns credential and return the plaintext token,
     * which the caller must disclose exactly once.
     */
    public static @NonNull String mintFor(int recordId) {
        String token = mintToken();
        DnsDyndnsCredentialModel credentials = Models.get(DnsDyndnsCredentialModel.class);
        Row credential = credentialFor(recordId);
        if (credential == null) {
            credential = credentials.createEmptyRow();
            credential.set(DnsDyndnsCredentialModel.RECORD_ID, recordId);
        }
        credential.set(DnsDyndnsCredentialModel.TOKEN_DIGEST, digest(token));
        credentials.save(credential);
        return token;
    }

    private static volatile boolean cascadeInstalled;

    /**
     * A credential dies WITH its record, whatever deletes it (resource, peer API,
     * zone-file import replace): otherwise a token would keep resolving to whatever
     * row id gets recycled. Installed AFTER TenantWrites so an unauthorized record
     * delete refuses before this ever runs; the cascade itself runs authorized (the
     * record delete already passed its own gate).
     */
    public static synchronized void installCredentialCascade() {
        if (cascadeInstalled) {
            return;
        }
        cascadeInstalled = true;
        DnsRecordModel.SCHEMA.addBeforeRemoveHook(context -> {
            for (Object key : context.doomedPrimaryKeys()) {
                if (key instanceof Integer recordId) {
                    TenantWrites.inAuthorizedOperation(() -> revokeFor(recordId));
                }
            }
        });
    }

    /** @return true when a credential existed and was deleted (the record stops being dynamic) */
    public static boolean revokeFor(int recordId) {
        DnsDyndnsCredentialModel credentials = Models.get(DnsDyndnsCredentialModel.class);
        boolean revoked = false;
        Row credential;
        while ((credential = credentialFor(recordId)) != null) {
            credentials.delete(credential);
            revoked = true;
        }
        return revoked;
    }

    /**
     * Applies a dyndns2 update.
     *
     * @param presentedToken the token from HTTP Basic auth, the ONLY lane that carries one
     * @param hostname       the optional dyndns2 {@code hostname} param; when present it must match the record's FQDN
     * @param myip           the optional dyndns2 {@code myip} param; when absent the caller IP is used
     * @param callerIp       the trusted-proxy-resolved client IP
     */
    public @NonNull UpdateResult update(@Nullable String presentedToken, @Nullable String hostname,
                                        @Nullable String myip, @Nullable String callerIp) {
        Row record = authenticate(presentedToken);
        if (record == null) {
            UpdateResult forwarded = forward(presentedToken, hostname, myip, callerIp);
            return forwarded != null ? forwarded : new UpdateResult(Status.BADAUTH, null);
        }

        DnsRecordModel model = Models.get(DnsRecordModel.class);
        Row zone = Models.get(DnsZoneModel.class).find()
            .where(DnsZoneModel.ID.eq(record.get(DnsRecordModel.ZONE_ID))).first();
        if (zone == null) {
            return new UpdateResult(Status.NOHOST, null);
        }
        // Only the owning primary may apply the write; a replica points at its owner.
        if (DnsZoneModel.ROLE_SECONDARY.equals(DnsZoneModel.roleOf(zone))) {
            return new UpdateResult(Status.NOTPRIMARY, null);
        }

        String origin = zone.get(DnsZoneModel.ORIGIN);
        String fqdn = DnsNames.absolute(origin, record.get(DnsRecordModel.NAME));
        if (hostname != null && !hostname.isBlank()
                && !DnsNames.canonicalName(hostname).equals(DnsNames.canonicalName(fqdn))) {
            return new UpdateResult(Status.NOHOST, null);
        }

        String type = record.get(DnsRecordModel.TYPE);
        // dyndns2 writes an ADDRESS, so only an address record can be dynamic. The mint
        // action's type predicate refuses arming anything else, but a credential row
        // could still point at a row whose type was edited afterwards; refusing HERE
        // turns the 500 the write pipeline's refusal would be into the protocol's own
        // dnserr answer.
        if (!DnsRecordModel.isAddressType(type)) {
            return new UpdateResult(Status.DNSERR, null);
        }
        String newIp = resolveIp(type, myip, callerIp);
        if (newIp == null) {
            // A caller behind a v4-only path can't set an AAAA (and vice versa); not an error the
            // client can fix by retrying, so report notfqdn/dnserr rather than looping.
            return new UpdateResult(Status.DNSERR, null);
        }

        String current = record.get(DnsRecordModel.VALUE);
        if (newIp.equals(current)) {
            return new UpdateResult(Status.NOCHG, newIp);
        }

        record.set(DnsRecordModel.VALUE, newIp);
        model.save(record);
        History.event(model, record.get(DnsRecordModel.ID), Change.fact(HohenheimActivityAction.DYNDNS_UPDATE,
            Map.of(HohenheimActivityAction.ADDRESS_KEY, newIp)));
        this.store.bumpSerialAndReload(zone.get(DnsZoneModel.ID));
        Blast.log("DNS: dyndns update", fqdn, type, "->", newIp);
        return new UpdateResult(Status.GOOD, newIp);
    }

    /**
     * Sends an update whose token no record here holds on to the Hohenheim keeping the records of the zone this server
     * only copies that covers the hostname: after a zone moved away, the clients still calling here keep working
     * without being told.
     *
     * AIDEV-NOTE: only a token of the right shape travels, only with a hostname (dyndns2 clients send one), and only
     * to the one owner of the most specific secondary zone covering it that this server holds an API key of: an
     * unknown token costs at most one call, and the route's own rate limit bounds those. The client's own address goes
     * as myip, or the owner would read this server's.
     *
     * @return the owner's answer, dnserr when it could not be asked, null when nothing was sent
     */
    private static @Nullable UpdateResult forward(@Nullable String token, @Nullable String hostname,
                                                  @Nullable String myip, @Nullable String callerIp) {
        String address = myip != null && !myip.isBlank() ? myip.trim() : callerIp;
        if (token == null || !token.startsWith(TOKEN_MARKER) || token.length() < 16 || hostname == null
                || hostname.isBlank() || address == null || address.isBlank()) {
            return null;
        }
        String name = DnsNames.canonicalName(hostname);
        Row covering = null;
        for (Row zone : Models.get(DnsZoneModel.class).findSecondaries()) {
            String origin = zone.get(DnsZoneModel.ORIGIN);
            if (origin != null && DnsNames.zoneContains(origin, name) && (covering == null
                    || origin.length() > String.valueOf((Object) covering.get(DnsZoneModel.ORIGIN)).length())) {
                covering = zone;
            }
        }
        Row owner = covering == null ? null
            : Models.get(DnsPeerModel.class).findById(covering.get(DnsZoneModel.PRIMARY_PEER_ID));
        DnsPeerApi api = DnsPeerApi.forPeer(owner);
        if (owner == null || api == null) {
            return null;
        }
        try {
            UpdateResult answered = UpdateResult.parse(api.forwardDynamicUpdate(token, hostname, address));
            Blast.log("DNS: dyndns update for", name, "forwarded to", owner.get(DnsPeerModel.NAME), "->",
                answered == null ? "an answer that is none" : answered.wire());
            return answered != null ? answered : new UpdateResult(Status.DNSERR, null);
        } catch (DnsPeerApi.PeerApiException failed) {
            Blast.log("DNS: could not forward a dyndns update to", owner.get(DnsPeerModel.NAME), "-",
                failed.getMessage());
            return new UpdateResult(Status.DNSERR, null);
        }
    }

    /** @return the dynamic record the token unlocks, or null when it does not verify */
    public @Nullable Row authenticate(@Nullable String presented) {
        if (presented == null || !presented.startsWith(TOKEN_MARKER) || presented.length() < 16) {
            return null;
        }
        // The table holds the DIGEST, so hash the presented plaintext and look up
        // by that. token_digest carries an index (M091) because this runs on every
        // router poll.
        String digest = digest(presented);
        Row credential = Models.get(DnsDyndnsCredentialModel.class).find()
            .where(DnsDyndnsCredentialModel.TOKEN_DIGEST.eq(digest)).first();
        if (credential == null) {
            return null;
        }
        // The lookup above compares DIGESTS, which the caller already knows (it is a
        // pure function of what they presented), so its timing leaks nothing about the
        // secret. The decisive comparison is still made constant-time here so no future
        // change to the lookup can turn it into an oracle.
        if (!SecureTokens.constantTimeEquals(digest,
                credential.get(DnsDyndnsCredentialModel.TOKEN_DIGEST))) {
            return null;
        }
        return Models.get(DnsRecordModel.class)
            .findById(credential.get(DnsDyndnsCredentialModel.RECORD_ID));
    }

    /** Picks the address matching the record type from an explicit myip (possibly comma-separated) or the caller IP. */
    private static @Nullable String resolveIp(@NonNull String recordType, @Nullable String myip,
                                              @Nullable String callerIp) {
        boolean wantV6 = DnsRecordModel.TYPE_AAAA.equals(recordType);
        if (myip != null && !myip.isBlank()) {
            for (String candidate : myip.split(",")) {
                String match = matchFamily(candidate.trim(), wantV6);
                if (match != null) {
                    return match;
                }
            }
            return null; // an explicit myip that carries no address of the record's family is a hard error
        }
        return matchFamily(callerIp, wantV6);
    }

    /** @return the address in canonical form when it parses AND matches the wanted family, else null */
    private static @Nullable String matchFamily(@Nullable String ip, boolean wantV6) {
        if (ip == null || ip.isBlank()) {
            return null;
        }
        InetAddress parsed = parseNumeric(ip.trim());
        if (parsed == null) {
            return null;
        }
        boolean isV6 = parsed instanceof Inet6Address;
        if (isV6 != wantV6) {
            return null;
        }
        return parsed.getHostAddress();
    }

    /** Parses a numeric IP literal WITHOUT triggering a DNS lookup (guards against hostname inputs). */
    private static @Nullable InetAddress parseNumeric(@NonNull String ip) {
        if (ip.isEmpty() || (!ip.contains(":") && !isDottedQuad(ip))) {
            return null;
        }
        try {
            InetAddress parsed = InetAddress.getByName(ip);
            // getByName resolves hostnames; only accept literals we recognize as such.
            if (parsed instanceof Inet4Address && !isDottedQuad(ip)) {
                return null;
            }
            return parsed;
        }
        catch (Exception e) {
            return null;
        }
    }

    private static boolean isDottedQuad(@NonNull String ip) {
        String[] parts = ip.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) {
                return false;
            }
            for (int i = 0; i < part.length(); i++) {
                if (!Character.isDigit(part.charAt(i))) {
                    return false;
                }
            }
            if (Integer.parseInt(part) > 255) {
                return false;
            }
        }
        return true;
    }
}
