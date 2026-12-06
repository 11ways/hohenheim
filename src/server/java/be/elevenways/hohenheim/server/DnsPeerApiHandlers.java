package be.elevenways.hohenheim.server;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.server.api.ApiConduits;
import be.elevenways.hohenheim.dns.DnsApiErrorResponse;
import be.elevenways.hohenheim.dns.DnsPeerKeyResponse;
import be.elevenways.hohenheim.dns.DnsPeerMirrorResponse;
import be.elevenways.hohenheim.dns.DnsValidationErrorResponse;
import be.elevenways.hohenheim.model.DnsPeerModel;
import be.elevenways.hohenheim.server.dns.DnsFederationKeys;
import be.elevenways.hohenheim.server.dns.DnsPeerMirrors;
import be.elevenways.hohenheim.server.dns.DnsTsig;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.JsonResult;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.xbill.DNS.TSIG;

import java.util.List;
import java.util.Map;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * The receiving half of the peer API: transfer-key negotiation, where a peer that minted a shared TSIG key installs
 * its half here, and mirroring, where a primary names every zone this side should keep. API-key principals only.
 *
 * AIDEV-NOTE: nothing in this file logs, echoes or toasts the secret. Both sides STORE
 * the key, so there is no human who needs to read it -- which is why there is no
 * disclosure lane here at all, not even a one-time reveal.
 */
final class DnsPeerApiHandlers {

    private DnsPeerApiHandlers() {
    }

    static void init() {
        HohenheimEndpoints.API_DNS_PEER_KEY.setHandler(conduit -> {
            // Same gate as the record API: the endpoint permission decides WHO may call,
            // this decides that it is a key and not an ambient browser session.
            if (ApiConduits.requireKey(conduit) == null) {
                return null;
            }

            Map<String, String> form = HandlerSupport.formMap(conduit);
            String peerName = trimmed(form.get("peer"));
            String keyName = trimmed(form.get("key_name"));
            String algorithm = trimmed(form.get("algorithm"));
            String secret = trimmed(form.get("secret"));

            if (peerName.isEmpty() || keyName.isEmpty() || secret.isEmpty()
                || !DnsTsig.isSupportedAlgorithm(algorithm)) {
                return refusal(conduit, "validation");
            }
            try {
                // Proves the material is a usable key before it is stored: a secret that
                // is not valid base64 would only fail at the first transfer, hours later.
                DnsTsig.canonicalKeyName(keyName);
                new TSIG(DnsTsig.algorithmName(algorithm),
                    DnsTsig.canonicalKeyName(keyName), secret);
            }
            catch (RuntimeException unusable) {
                return refusal(conduit, "validation");
            }

            DnsFederationKeys.Installation installed = DnsFederationKeys.install(peerName,
                keyName, algorithm, secret,
                announcedHost(trimmed(form.get("transfer_host")), conduit),
                port(form.get("transfer_port")));
            Row peer = installed.peer();
            Blast.log("DNS: transfer key", keyName, "installed for peer",
                peer.get(DnsPeerModel.NAME), "transferring from", installed.transferHost());
            return new JsonResult<Object>(new DnsPeerKeyResponse("ok", keyName,
                peer.get(DnsPeerModel.NAME), installed.transferHost(),
                installed.transferPort(), installed.transferKept()));
        });

        HohenheimEndpoints.API_DNS_PEER_MIRROR.setHandler(conduit -> {
            if (ApiConduits.requireKey(conduit) == null) {
                return null;
            }
            Map<String, String> form = HandlerSupport.formMap(conduit);
            String keyName = trimmed(form.get("key_name"));
            Long signedAt = RawValues.parsedLong(form.get("signed_at"));
            String signature = trimmed(form.get("signature"));
            // The list is required, even empty: a request that lost it must never read as "keep nothing".
            if (keyName.isEmpty() || signedAt == null || signature.isEmpty() || !form.containsKey("origins")) {
                return refusal(conduit, "validation");
            }
            List<String> origins = form.get("origins").lines().map(String::trim)
                .filter(origin -> !origin.isEmpty()).toList();
            DnsPeerMirrorResponse adopted = DnsPeerMirrors.adopt(keyName, signedAt, signature, origins,
                DnsPeerMirrors.labelsOf(form.get("private_names")));
            if (adopted == null) {
                // One answer for an unknown key, a wrong signature and a stale one: none of them is an oracle.
                return refusal(conduit, "unauthenticated");
            }
            return new JsonResult<Object>(adopted);
        });

        HohenheimEndpoints.API_DNS_PEER_MIRROR_ADD.setHandler(conduit -> {
            if (ApiConduits.requireKey(conduit) == null) {
                return null;
            }
            Map<String, String> form = HandlerSupport.formMap(conduit);
            String keyName = trimmed(form.get("key_name"));
            Long signedAt = RawValues.parsedLong(form.get("signed_at"));
            String signature = trimmed(form.get("signature"));
            String origin = trimmed(form.get("origin"));
            String check = trimmed(form.get("check"));
            String label = trimmed(form.get("private_names"));
            // Whether it only checks is signed too, so it is read as sent: anything but the two words is refused.
            if (keyName.isEmpty() || signedAt == null || signature.isEmpty() || origin.isEmpty()
                    || !(check.equals("true") || check.equals("false"))) {
                return refusal(conduit, "validation");
            }
            DnsPeerMirrorResponse adopted;
            try {
                adopted = DnsPeerMirrors.adoptOne(keyName, signedAt, signature, origin, check.equals("true"),
                    label.isEmpty() ? null : label);
            } catch (IllegalStateException unfillable) {
                conduit.setResponseStatus(422);
                return new JsonResult<Object>(new DnsValidationErrorResponse("refused", null, null,
                    unfillable.getMessage()));
            }
            if (adopted == null) {
                return refusal(conduit, "unauthenticated");
            }
            return new JsonResult<Object>(adopted);
        });
    }

    /**
     * The address the caller transfers from: what it announced, else the address its own
     * connection arrived from.
     *
     * AIDEV-NOTE: the connection peer is the HONEST fallback, and it is the only workable
     * one for an announcer behind NAT -- its own listen address is then a private address
     * this side can never reach. An announced host with whitespace in it is not a host, so
     * it degrades to the connection peer rather than being stored.
     */
    private static @Nullable String announcedHost(@NonNull String announced, @NonNull Conduit conduit) {
        if (!announced.isEmpty() && announced.indexOf(' ') < 0 && announced.length() <= 253) {
            return announced;
        }
        String remote = trimmed(conduit.getRemoteIp());
        return remote.isEmpty() ? null : remote;
    }

    /** @return the announced transfer port, or null when absent or out of range */
    private static @Nullable Integer port(@Nullable String raw) {
        Integer parsed = RawValues.parsedInt(raw);
        return parsed != null && parsed > 0 && parsed < 65536 ? parsed : null;
    }

    private static ActionResult<Object> refusal(Conduit conduit, String error) {
        conduit.setResponseStatus(422);
        return new JsonResult<Object>(new DnsApiErrorResponse(error));
    }
}
