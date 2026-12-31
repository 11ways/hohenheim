package be.elevenways.hohenheim.server.tls;

import be.elevenways.protoblast.common.cache.Cache;
import javax.net.ssl.*;
import java.net.Socket;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.function.Predicate;

/**
 * SNI-aware key manager that selects certificates based on the hostname
 * in the TLS ClientHello. Delegates to CertificateStore for hostname resolution
 * and to a wrapped X509ExtendedKeyManager for actual key/cert retrieval.
 *
 * Includes a domain-level resolution cache with TTL and negative-result backoff
 * to avoid repeated lookups on the TLS handshake hot path.
 *
 * AIDEV-NOTE: every cached alias carries the {@link CertificateStore#generation()} it was
 * resolved under and is stale the moment the store swaps a snapshot. The cache used to be
 * cleared only by a clearCache() nobody called, so a replaced or deleted certificate kept
 * being served (or kept failing) for up to the five-minute TTL after the store reloaded.
 *
 * AIDEV-NOTE: the handshake-stage ban check below is defense-in-depth, NOT the live enforcer.
 * In the shipped topology HTTPS terminates on 127.0.0.1 behind {@code PublicTcpListener}, so
 * {@code engine.getPeerHost()} here is always the loopback hop and the check never fires on a
 * real client. The ban is actually enforced at {@code PublicTcpListener.handle}, on the real
 * (or PROXY-v2-declared) source, before any TLS byte reaches this listener. The check is kept
 * for a hypothetical direct-bind path; do not delete it as "unused" without confirming that
 * path stays impossible, and do not describe it as THE enforcer.
 */
public class SniKeyManager extends X509ExtendedKeyManager {

    private final CertificateStore store;
    private final Predicate<String> bannedIpCheck;

    private static final long POSITIVE_CACHE_TTL_MS = 5 * 60 * 1000;
    private static final long NEGATIVE_CACHE_TTL_MS = 30 * 1000;
    private static final int CACHE_MAX_SIZE = 10_000;

    private record CachedAlias(String alias, long generation) {}

    private final Cache<String, CachedAlias> aliasCache = new Cache<>(CACHE_MAX_SIZE, POSITIVE_CACHE_TTL_MS);

    public SniKeyManager(CertificateStore store) {
        this(store, ip -> false);
    }

    public SniKeyManager(CertificateStore store, Predicate<String> bannedIpCheck) {
        this.store = store;
        this.bannedIpCheck = bannedIpCheck;
    }

    @Override
    public String chooseEngineServerAlias(String keyType, Principal[] issuers, SSLEngine engine) {
        if (engine == null) return fallback(keyType, issuers);

        // Defense-in-depth only (see class docblock): in the shipped loopback topology peerIp is
        // the internal hop, so the live ban enforcement is at PublicTcpListener.handle instead.
        String peerIp = engine.getPeerHost();
        if (peerIp != null && bannedIpCheck.test(peerIp)) {
            return null;
        }

        return aliasFor(engine.getHandshakeSession(), keyType, issuers);
    }

    @Override
    public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
        return aliasFor(socket instanceof SSLSocket tls ? tls.getHandshakeSession() : null, keyType, issuers);
    }

    /** @return the certificate for the name the client asked for, any for a client that named none; null for neither */
    private String aliasFor(SSLSession session, String keyType, Principal[] issuers) {
        if (session instanceof ExtendedSSLSession extSession) {
            var serverNames = extSession.getRequestedServerNames();
            if (serverNames != null && !serverNames.isEmpty()) {
                for (SNIServerName name : serverNames) {
                    if (name instanceof SNIHostName hostName) {
                        return resolve(hostName.getAsciiName(), keyType);
                    }
                }
                return null;
            }
        }

        return fallback(keyType, issuers);
    }

    String resolve(String hostname, String keyType) {
        String key = hostname + "|" + keyType;
        CachedAlias cached = aliasCache.get(key);
        long generation = store.generation();
        if (cached != null && cached.generation() == generation) {
            return cached.alias();
        }

        // A reload during either lookup must not bless the old answer with the new generation.
        String alias = store.resolvePreferredAlias(hostname);
        if (alias == null) alias = store.resolveAlias(hostname);
        if (alias != null && !isKeyTypeCompatible(alias, keyType)) alias = null;
        aliasCache.set(key, new CachedAlias(alias, generation),
            alias == null ? NEGATIVE_CACHE_TTL_MS : POSITIVE_CACHE_TTL_MS);
        return alias;
    }

    private boolean isKeyTypeCompatible(String alias, String keyType) {
        X509ExtendedKeyManager delegate = store.getDelegateKeyManager();
        if (delegate == null || keyType == null) return true;

        PrivateKey pk = delegate.getPrivateKey(alias);
        if (pk == null) return true;

        return pk.getAlgorithm().equalsIgnoreCase(keyType);
    }

    private String fallback(String keyType, Principal[] issuers) {
        X509ExtendedKeyManager delegate = store.getDelegateKeyManager();
        if (delegate == null) return null;
        return delegate.chooseServerAlias(keyType, issuers, null);
    }

    @Override
    public X509Certificate[] getCertificateChain(String alias) {
        X509ExtendedKeyManager delegate = store.getDelegateKeyManager();
        return delegate != null ? delegate.getCertificateChain(alias) : null;
    }

    @Override
    public PrivateKey getPrivateKey(String alias) {
        X509ExtendedKeyManager delegate = store.getDelegateKeyManager();
        return delegate != null ? delegate.getPrivateKey(alias) : null;
    }

    @Override
    public String[] getServerAliases(String keyType, Principal[] issuers) {
        X509ExtendedKeyManager delegate = store.getDelegateKeyManager();
        return delegate != null ? delegate.getServerAliases(keyType, issuers) : new String[0];
    }

    @Override
    public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
        return null; // Server only
    }

    @Override
    public String[] getClientAliases(String keyType, Principal[] issuers) {
        return new String[0]; // Server only
    }
}
