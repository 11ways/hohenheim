package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.cluster.ClusterEndpoints;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.files.InstanceSftpRealm;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.zenit.auth.EmailAddresses;
import be.elevenways.zenit.auth.model.ApiKeyPrincipal;
import be.elevenways.zenit.auth.model.ScopedPrincipal;
import be.elevenways.zenit.auth.model.SshKeyPrincipal;
import be.elevenways.zenit.auth.model.StoredAccountPrincipal;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.ApiKeyService;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.peer.MasterWord;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.security.Principal;
import be.elevenways.zenit.sftp.server.SftpCredentials;
import be.elevenways.zenit.server.http.FailureBudget;
import be.elevenways.zenit.sftp.server.SftpVoucher;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * An SFTP login on a server a master manages, of a person of that master: the managed server's voucher asks its
 * master over the link ({@link #vouch}), and the master answers with its word for that person or a no ({@link #answer}).
 *
 * AIDEV-NOTE: what travels. For a key login the offered key's fingerprint (MINA verifies its signature on the managed
 * server afterwards, as for a local key); for a password login the password itself, an API key of the master that is
 * the master's secret already, inside the link's authenticated HTTPS call alone: never logged, stored, put in an event
 * or a refusal. A yes names how to ask again without it: the key's fingerprint, or the API key's id on the master.
 * The master never hears whether the signature held, so its yes to a key marks no use of it.
 * AIDEV-NOTE: the master answers only a server it manages, only for an enabled account whose address is the login's
 * and whose credential it is (SftpCredentials, the judgement of every local login), only for a person it carries to
 * that server (ClusterCalls.refusal, the judgement of every carried call, asked of the account itself: a key login is
 * narrowed to file scopes, which carry no administration), and its word is the credential's: a key's narrowed to this
 * build's SFTP key scopes as a local key login is, an API key's by its own scopes. Each password it says no to spends a
 * failure budget of the asking server's ({@link ClusterEndpoints#SFTP_PASSWORD_FAILURES}), given back by a yes; a
 * spent budget answers 429 unverified, which the managed server reads as an unreachable master: doubt, never a yes.
 * AIDEV-NOTE: an answer the managed server cannot read, a refusal of its key, another link protocol and an old master
 * that does not know the call are a no; silence, no connection, an answer that is no answer (LinkFailure.outage) and
 * a master too busy or failing are doubt.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class ClusterSftp implements SftpVoucher {

    /** The voucher of this server: its master, while it has one it still sends to. */
    public static final @NonNull SftpVoucher VOUCHER = new ClusterSftp();

    private static final String ADDRESS = "address";
    private static final String CREDENTIAL = "credential";
    private static final String KEY = "key";
    private static final String PASSWORD = "password";
    private static final String API_KEY = "api_key";
    private static final String VOUCHED = "vouched";
    private static final String PERSON = "person";
    private static final String NAME = "name";
    private static final String LOCALE = "locale";
    private static final String AGAIN = "again";

    /** How often this process asked its master, for tests proving an install with no master asks nobody. */
    private static final AtomicLong ASKED = new AtomicLong();

    /** The key of the status answer that tells a master where SFTP answers here; null while it does not run. */
    static final String STATUS_KEY = "sftp";

    /** Where the servers this one manages said their SFTP answers, in their last answer; a restart forgets it. */
    private static final Map<UUID, String> TOLD = new ConcurrentHashMap<>();

    private ClusterSftp() {
    }

    /** Takes what a server this one manages says of its SFTP in its status answer; an older build says nothing. */
    static void heard(@NonNull Row server, @NonNull Map<String, Object> status) {
        UUID id = server.get(LinkedServerModel.ID);
        if (status.get(STATUS_KEY) instanceof String address && address.startsWith("sftp://") && address.length() < 300) {
            TOLD.put(id, address);
        } else {
            TOLD.remove(id);
        }
    }

    /**
     * @return where SFTP answers on a server this one manages, as it last said; null while it runs none, or none is
     *         known yet
     */
    public static @Nullable String addressOn(@NonNull UUID server) {
        return TOLD.get(server);
    }

    /** What a yes needs to be asked again: the login's address and how its credential is named without a secret. */
    private record Again(@NonNull String address, @NonNull Map<String, Object> credential) {
    }

    @Override
    public boolean asks() {
        return LinkedServers.hasMaster() && !MasterReach.onlyLooks();
    }

    @Override
    public @NonNull Vouch vouch(@NonNull String address, @NonNull Credential credential) {
        return ask(address, switch (credential) {
            case SftpVoucher.Key key -> Map.of(KEY, key.fingerprint());
            case SftpVoucher.Password password -> Map.of(PASSWORD, password.secret());
        });
    }

    @Override
    public @NonNull Vouch again(@NonNull Yes yes) {
        return yes.again() instanceof Again again ? ask(again.address(), again.credential()) : new No();
    }

    /** @return how often this process asked its master */
    static long asked() {
        return ASKED.get();
    }

    private static @NonNull Vouch ask(@NonNull String address, @NonNull Map<String, Object> credential) {
        Row master = LinkedServers.master();
        // A master that may only look lets nobody in, and who came in on its word earlier is out at the next asking.
        if (master == null || LinkedServers.stopsSending(master) || MasterReach.onlyLooks()) {
            return new No();
        }
        ASKED.incrementAndGet();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(ADDRESS, address);
        body.put(CREDENTIAL, credential);
        return read(master, address, LinkCalls.sftp(master.get(LinkedServerModel.BASE_URL),
            master.get(LinkedServerModel.LINK_KEY), body));
    }

    /** @return the master's answer as a word: see the class note for which answers are a no and which are doubt */
    static @NonNull Vouch read(@NonNull Row master, @NonNull String address, LinkCalls.@NonNull Answer answer) {
        return switch (answer) {
            case LinkCalls.Answered answered when answered.status() == 200 -> yesOf(master, address, answered.body());
            case LinkCalls.Answered answered when answered.status() == 429 || answered.status() >= 500 ->
                new Doubt();
            case LinkCalls.Answered answered -> new No();
            case LinkCalls.Failed failed -> failed.failure().outage() ? new Doubt() : new No();
        };
    }

    /** @return the yes an answer holds, a no for one that says no or cannot be read */
    @SuppressWarnings("unchecked")
    private static @NonNull Vouch yesOf(@NonNull Row master, @NonNull String address,
                                        @NonNull Map<String, Object> body) {
        MasterWord word = MasterWord.read(body);
        UUID person = body.get(PERSON) instanceof String id ? Uuids.canonical(id) : null;
        if (!Boolean.TRUE.equals(body.get(VOUCHED)) || word == null || person == null
                || !(body.get(NAME) instanceof String name) || name.isBlank()
                || !(body.get(AGAIN) instanceof Map<?, ?> again) || again.isEmpty()) {
            return new No();
        }
        Principal spoken = ClusterHandlers.spokenFor(master, person, name, word);
        String locale = body.get(LOCALE) instanceof String tag ? tag : null;
        return new Yes(spoken, SftpCredentials.localesOf(locale), new Again(address,
            new LinkedHashMap<>((Map<String, Object>) again)));
    }

    /**
     * The master's side: its word for the person an SFTP login on {@code server} names, or a no.
     *
     * @param server the server this one manages that asked
     * @return the answer, null for a body that is no such ask
     * @throws DomainRefusal RATE_LIMITED, unverified, for a password ask of a server whose failure budget is spent
     */
    static @Nullable Map<String, Object> answer(@NonNull Conduit conduit, @NonNull Row server,
                                                @NonNull Map<String, Object> body) {
        String address = body.get(ADDRESS) instanceof String typed ? EmailAddresses.typed(typed) : null;
        if (address == null || !(body.get(CREDENTIAL) instanceof Map<?, ?> credential) || credential.size() != 1) {
            return null;
        }
        Principal principal;
        FailureBudget.Attempt attempt = null;
        if (credential.get(KEY) instanceof String fingerprint) {
            principal = SftpCredentials.signIn(new SftpVoucher.Key(fingerprint), InstanceSftpRealm.FILE_SCOPES);
        } else if (credential.get(PASSWORD) instanceof String secret) {
            attempt = FailureBudget.begin(conduit, ClusterEndpoints.SFTP_PASSWORD_FAILURES,
                String.valueOf((Object) server.get(LinkedServerModel.ID))).orRefuse(conduit);
            principal = SftpCredentials.signIn(new SftpVoucher.Password(secret), InstanceSftpRealm.FILE_SCOPES);
        } else if (credential.get(API_KEY) instanceof String id && Uuids.canonical(id) != null) {
            principal = ApiKeyService.principal(Uuids.canonical(id));
        } else {
            return null;
        }
        Map<String, Object> answer = word(server, address, principal, credential);
        if (attempt != null && Boolean.TRUE.equals(answer.get(VOUCHED))) {
            attempt.succeeded();
        }
        return answer;
    }

    /** @return the master's word for the account the credential signed in as, or a no */
    private static @NonNull Map<String, Object> word(@NonNull Row server, @NonNull String address,
                                                     @Nullable Principal principal, @NonNull Map<?, ?> credential) {
        Row account = principal == null ? null : SftpCredentials.accountNamed(principal, address);
        if (account == null) {
            return Map.of(VOUCHED, false);
        }
        UUID accountId = account.get(UserModel.ID);
        String name = UserModel.personName(account);
        AccessContext person = AccessContext.detached(new StoredAccountPrincipal(accountId, name));
        if (ClusterCalls.refusal(server, person) != null) {
            return Map.of(VOUCHED, false);
        }
        Map<String, Object> again = switch (principal) {
            case SshKeyPrincipal key -> Map.of(KEY, String.valueOf(credential.get(KEY)));
            case ApiKeyPrincipal key -> Map.of(API_KEY, key.keyId().toString());
            default -> null;
        };
        if (again == null) {
            return Map.of(VOUCHED, false);
        }
        List<String> scopes = principal instanceof ScopedPrincipal scoped ? scoped.scopes() : List.of();
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put(VOUCHED, true);
        answer.put(PERSON, accountId.toString());
        answer.put(NAME, name);
        String locale = account.get(UserModel.LOCALE);
        if (locale != null && !locale.isBlank()) {
            answer.put(LOCALE, locale.strip());
        }
        answer.putAll(ClusterCalls.wordOf(AccessContext.detached(principal), HohenheimAccess.isAdmin(person),
            ClusterRecords.peerKey(server), scopes).wire());
        answer.put(AGAIN, again);
        return answer;
    }

    /** @return the shapes this ask and its answer travel in, for the link protocol's pin */
    static @NonNull List<String> shapes() {
        return List.of("sftp body " + String.join(" ", List.of(ADDRESS, CREDENTIAL)),
            "sftp credential " + String.join(" ", List.of(API_KEY, KEY, PASSWORD)),
            "sftp answer " + String.join(" ", List.of(AGAIN, LOCALE, NAME, PERSON, VOUCHED)) + " +word");
    }
}
