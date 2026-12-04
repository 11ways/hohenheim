package be.elevenways.hohenheim.server.incus;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.HostTrustSlot;
import be.elevenways.hohenheim.server.host.HostIdentities;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.host.HostPins;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.validation.Violations;
import java.time.Duration;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import be.elevenways.zenit.common.orm.model.Models;

import java.io.IOException;
import java.security.cert.X509Certificate;
import java.util.Map;

/**
 * The TLS trust ceremony of an Incus host, the exact twin of {@link HostKeys}: a scan
 * captures the certificate the daemon OFFERS (trusting nothing), pinning is
 * unverified until an operator compares the fingerprint against
 * {@code incus info}'s own {@code certificate_fingerprint}, a mismatch quarantines,
 * and the per-host client identity is a self-signed certificate the daemon is taught
 * to trust -- by an operator installing it, or by {@link #enrollWithToken}.
 *
 * AIDEV-NOTE: this enrollment IS the node-identity story (see HostModel.RUNTIME).
 * The client certificate is minted per HOST record, mirroring the per-host ssh
 * identity: revoking one host's trust entry touches nothing else.
 *
 * AIDEV-NOTE: every read and write here goes through {@link HostTrustSlot#INCUS_TLS}.
 * Before M074 this ceremony wrote the SAME columns as the ssh one, which is why an Incus
 * host could not also hold an ssh admin lane and why the backup lane needed a runtime
 * check to keep a PEM out of the known_hosts writer.
 */
public final class IncusTrust {

    private static final long OPENSSL_TIMEOUT_MILLIS = 20_000;
    private static final int OPENSSL_OUTPUT_CAP_CHARS = 64 * 1024;

    private IncusTrust() {
    }

    // -- the ceremony ---------------------------------------------------------

    /**
     * Capture the certificate the daemon currently offers and run the shared pin state
     * machine ({@link HostPins}): first scan pins UNVERIFIED, a different offer
     * quarantines and re-pins nothing.
     *
     * @throws Violations {@code host_key_scan_failed} when no TLS endpoint answered
     */
    public static HostKeys.@NonNull ScanResult scanAndPin(@NonNull Row server) {
        IncusEndpoint endpoint = IncusEndpoint.of(server);
        if (!endpoint.https()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("host_key_scan_failed")
                .withArg("target", endpoint.describe())
                .withArg("detail", "a unix-socket Incus host has no certificate to pin"));
        }
        X509Certificate offered;
        String pem;
        try {
            offered = IncusTls.scanServerCertificate(endpoint.host(), endpoint.port(), 10_000);
            pem = IncusTls.toPem(offered);
        } catch (IOException e) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("host_key_scan_failed")
                .withArg("target", endpoint.describe())
                .withArg("detail", String.valueOf(e.getMessage())));
        }
        return HostPins.apply(server, HostTrustSlot.INCUS_TLS, pem,
            IncusTls.fingerprintOf(offered));
    }

    /** The digest of a pinned/offered certificate PEM ({@code incus info}'s hex spelling). */
    public static @NonNull String fingerprintOf(@NonNull String pem) {
        try {
            return IncusTls.fingerprintOf(IncusTls.parseCertificate(pem));
        } catch (IOException e) {
            throw new IllegalArgumentException("not a certificate PEM: " + e.getMessage(), e);
        }
    }

    /**
     * Record the operator's out-of-band comparison of the pinned certificate fingerprint
     * against what {@code incus info} reports ON the host.
     */
    public static void confirm(@NonNull Row server) {
        HostPins.confirm(server, HostTrustSlot.INCUS_TLS);
    }

    /** Adopt the offered certificate; lands unverified, unpreflighted (see HostPins). */
    public static void repin(@NonNull Row server) {
        HostPins.repin(server, HostTrustSlot.INCUS_TLS, IncusTrust::fingerprintOf);
    }

    // -- the per-host client identity -----------------------------------------

    /** Mint the host's client certificate if it has none; returns true when one was made. */
    public static boolean ensureIdentity(@NonNull Row server) {
        return HostIdentities.ensure(server, HostTrustSlot.INCUS_TLS, () -> rotateIdentity(server));
    }

    /**
     * Mint a FRESH client certificate + key for this host (openssl, EC P-256,
     * self-signed, 10 years). The daemon stops trusting the old one only when its
     * trust entry is removed there -- rotation here is the client half.
     */
    public static void rotateIdentity(@NonNull Row server) {
        ServerPrograms.requireOnController(ServerPrograms.OPENSSL,
            HohenheimMicrocopy.HOST_PROGRAM.of("so_incus_certificate"));
        HostIdentities.rotate(server, HostTrustSlot.INCUS_TLS, "hohenheim-incus-identity", "client.key", "client.crt",
            false, (privateHalf, publicHalf, name) -> Subprocess.of(ServerPrograms.OPENSSL.command(), "req",
                    "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1",
                    "-sha384", "-days", "3650", "-nodes",
                    "-subj", "/CN=" + ControllerScope.scoped(name),
                    "-keyout", privateHalf.toString(), "-out", publicHalf.toString())
                .collectStdout(OPENSSL_OUTPUT_CAP_CHARS)
                .stderrLimit(OPENSSL_OUTPUT_CAP_CHARS)
                .timeout(Duration.ofMillis(OPENSSL_TIMEOUT_MILLIS))
                .stopGrace(Duration.ZERO));
    }

    /**
     * Enroll this host's client certificate on the daemon with an operator-minted
     * trust token ({@code incus config trust add}), then PROVE it took: the daemon
     * must answer {@code auth: trusted} on the freshly-identified connection.
     *
     * @throws Violations {@code incus_enroll_failed} naming the daemon's refusal, or
     *         when the daemon still reports the connection untrusted afterwards
     */
    public static void enrollWithToken(@NonNull Row server, @NonNull String token) {
        IncusClient client = IncusClients.forHost(server);
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        try {
            client.enrollWithToken(token.trim());
            if (!client.trusted()) {
                throw new IOException("the daemon accepted the token but still reports"
                    + " this client untrusted");
            }
        } catch (IOException e) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("incus_enroll_failed")
                .withArg("name", name)
                .withArg("detail", String.valueOf(e.getMessage())));
        }
        Blast.slog("hohenheim.host.incus_enrolled", Map.of("server", name));
    }

    // -- giving the trust back ------------------------------------------------

    /**
     * The fingerprint of the trust entry this controller holds on the host's daemon: its own client certificate's,
     * or null for a host that holds none (a unix-socket daemon, or no identity minted yet).
     */
    public static @Nullable String ownEntryOf(@NonNull Row server) {
        if (!HostModel.isIncus(server) || !IncusEndpoint.of(server).https()) {
            return null;
        }
        String certificate = server.get(HostTrustSlot.INCUS_TLS.clientPublic());
        return certificate == null || certificate.isBlank() ? null : fingerprintOf(certificate);
    }

    /**
     * Remove exactly one trust entry, the controller's own, from the daemon; an entry already gone is no error.
     *
     * @return true when the daemon held it and removed it, false when it held none
     * @throws IOException when the daemon could not be asked or refused
     */
    public static boolean releaseOwnEntry(@NonNull IncusClient client, @NonNull String fingerprint)
            throws IOException {
        try {
            client.deleteCertificate(fingerprint);
            return true;
        } catch (IncusClient.ApiException e) {
            if (e.isNotFound()) {
                return false;
            }
            throw e;
        }
    }

    /**
     * Give the controller's trust entry back once the host's removal commits: the row holds the identity the daemon
     * knows, so the client is built now and spent after the commit.
     *
     * AIDEV-NOTE: never a reason to refuse the removal. A host that cannot be reached keeps the entry, which the
     * delete dialog names with the command that removes it (HostParts.deleteBody), and the failure is logged.
     */
    public static void releaseAfterRemoval(@NonNull Row server) {
        String fingerprint = ownEntryOf(server);
        if (fingerprint == null) {
            return;
        }
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        IncusClient client;
        try {
            client = IncusClients.forHost(server);
        } catch (RuntimeException unusable) {
            trustLeft(name, fingerprint, unusable);
            return;
        }
        Models.get(HostModel.class).getResolvedDatasource().afterCommit(() -> {
            try {
                boolean removed = releaseOwnEntry(client, fingerprint);
                Blast.slog("hohenheim.host.incus_trust_released", Map.of("server", name,
                    "fingerprint", fingerprint, "removed", removed));
            } catch (IOException | RuntimeException unreachable) {
                trustLeft(name, fingerprint, unreachable);
            }
        });
    }

    private static void trustLeft(@NonNull String name, @NonNull String fingerprint, @NonNull Exception cause) {
        Blast.slog("hohenheim.host.incus_trust_left", Map.of("server", name, "fingerprint", fingerprint,
            "detail", String.valueOf(cause.getMessage())));
    }
}
